package tato

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal const val POSTER_PRIORITY = 1
internal const val FILMSTRIP_PRIORITY = 2

/** Cancels blocking bridge/range work in place when a card leaves the visible window. */
internal class PreviewCancelToken {
    private val lock = Any()
    private val hooks = mutableListOf<() -> Unit>()
    @Volatile var cancelled = false
        private set

    fun onCancel(hook: () -> Unit) {
        val runNow = synchronized(lock) {
            if (cancelled) true else {
                hooks += hook
                false
            }
        }
        if (runNow) runCatching(hook)
    }

    fun cancel() {
        val toRun = synchronized(lock) {
            if (cancelled) return
            cancelled = true
            hooks.toList().also { hooks.clear() }
        }
        toRun.forEach { runCatching(it) }
    }

    fun throwIfCancelled() {
        if (cancelled) throw CancellationException("preview cancelled")
    }
}

/**
 * Visible-window work scheduler for wall decoders (high-quality posters and filmstrips).
 *
 * At most [permits] decodes run concurrently. Tasks with [priority] > 0 run only while their key is
 * inside an active visible window; queued tasks that scroll out are dropped immediately, and running
 * ones have their [PreviewCancelToken] cancelled so blocking range reads unwind promptly.
 */
internal class PreviewWorkQueue(
    workers: Int = WALL_DECODERS,
    private val permits: Semaphore = previewDecoders,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private class Entry(
        val rowId: String,
        val key: String,
        var priority: Int,
        val sequence: Long,
        val token: PreviewCancelToken,
        val work: suspend (PreviewCancelToken) -> Any?
    ) {
        val result = CompletableDeferred<Any?>()
        var job: Job? = null
        var running = false
        var done = false
        var cancelled = false
        var waiters = 0
    }

    private val lock = ReentrantLock()
    private val signal = lock.newCondition()
    private val pending = ArrayList<Entry>()
    private val runningByKey = HashMap<String, Entry>()
    private var sequence = 0L
    private var windowOrder = emptyMap<String, Int>()
    private var motionKeys = emptySet<String>()
    private var windowActive = false
    private var closed = false
    private var runningCount = 0

    val activeCount: Int get() = lock.withLock { runningCount }
    val queuedCount: Int get() = lock.withLock { pending.size }

    /** True when a static high-quality cover is waiting for a decoder slot behind motion work. */
    val hasQueuedPosters: Boolean get() = lock.withLock {
        pending.any { it.priority <= POSTER_PRIORITY && !it.cancelled && !it.done }
    }

    init {
        repeat(workers) {
            scope.launch(Dispatchers.IO) { workerLoop() }
        }
    }

    fun updateWindow(visibleKeys: List<String>, active: Boolean, motionVisibleKeys: Collection<String> = visibleKeys) {
        lock.withLock {
            windowOrder = visibleKeys.withIndex().associate { it.value to it.index }
            motionKeys = motionVisibleKeys.toSet()
            windowActive = active
            val stale = pending.filter {
                it.priority > 0 && (it.rowId !in windowOrder || (it.priority == FILMSTRIP_PRIORITY && it.rowId !in motionKeys))
            }
            if (stale.isNotEmpty()) {
                pending.removeAll(stale.toSet())
                stale.forEach { finishLocked(it, null) }
            }
            runningByKey.values.toList().forEach { entry ->
                if (entry.priority > 0 && (entry.rowId !in windowOrder ||
                        (entry.priority == FILMSTRIP_PRIORITY && entry.rowId !in motionKeys))) cancelLocked(entry)
            }
            signal.signalAll()
        }
    }

    fun cancelAll() {
        lock.withLock {
            val queued = pending.toList()
            pending.clear()
            queued.forEach { finishLocked(it, null) }
            runningByKey.values.toList().forEach { cancelLocked(it) }
            signal.signalAll()
        }
    }

    fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            val queued = pending.toList()
            pending.clear()
            queued.forEach { finishLocked(it, null) }
            runningByKey.values.toList().forEach { cancelLocked(it) }
            signal.signalAll()
        }
        scope.cancel()
    }

    @Suppress("UNCHECKED_CAST")
    suspend fun <T> submit(
        key: String,
        priority: Int = POSTER_PRIORITY,
        rowId: String = key,
        work: suspend (PreviewCancelToken) -> T
    ): T? {
        val entry = lock.withLock {
            if (closed) return null
            val existing = runningByKey[key]?.takeIf { !it.cancelled && !it.done }
                ?: pending.firstOrNull { it.key == key && !it.done && !it.cancelled }
            if (existing != null) {
                existing.waiters++
                if (priority < existing.priority) {
                    existing.priority = priority
                    signal.signalAll()
                }
                existing
            } else {
                Entry(rowId, key, priority, sequence++, PreviewCancelToken(), { work(it) }).also {
                    it.waiters = 1
                    pending.add(it)
                    if (it.priority == 0 && runningCount > 0) {
                        runningByKey.values.filter { running -> running.priority > 0 }.forEach(::cancelLocked)
                    }
                    signal.signalAll()
                }
            }
        }
        try {
            return entry.result.await() as T?
        } finally {
            lock.withLock {
                entry.waiters--
                if (!entry.done && entry.waiters <= 0) {
                    pending.remove(entry)
                    // Already-running tasks finish in the queue's own scope and write their disk
                    // cache (or get cancelled by updateWindow when scrolled off screen), instead
                    // of restarting on every transient card recomposition.
                    if (!entry.running) finishLocked(entry, null)
                    signal.signalAll()
                }
            }
        }
    }

    private suspend fun workerLoop() {
        while (currentCoroutineContext().isActive) {
            val running = currentCoroutineContext().isActive
            val next = lock.withLock {
                var picked = pickNextLocked()
                while (picked == null && !closed && running) {
                    signal.await()
                    picked = pickNextLocked()
                }
                picked
            } ?: break
            runEntry(next)
        }
    }

    private fun pickNextLocked(): Entry? {
        if (closed) return null
        val ready = pending.filter { entry ->
            entry.priority == 0 || (
                windowActive && windowOrder.containsKey(entry.rowId) &&
                    (entry.priority != FILMSTRIP_PRIORITY || motionKeys.contains(entry.rowId))
                )
        }
        val chosen = ready.minWithOrNull(
            compareBy<Entry> { it.priority }
                .thenBy { windowOrder[it.rowId] ?: Int.MAX_VALUE }
                .thenBy { it.sequence }
        ) ?: return null
        pending.remove(chosen)
        chosen.running = true
        runningByKey[chosen.key] = chosen
        runningCount++
        return chosen
    }

    private suspend fun runEntry(entry: Entry) {
        try {
            val outcome: Result<Any?> = coroutineScope {
                val child = async(Dispatchers.IO) {
                    runCatching { permits.withPermit { entry.work(entry.token) } }
                }
                val abortNow = lock.withLock {
                    entry.job = child
                    entry.cancelled || closed
                }
                if (abortNow) child.cancel(CancellationException("preview cancelled"))
                child.await()
            }
            val value = outcome.getOrElse { null }
            lock.withLock {
                val suppressed = entry.cancelled || outcome.exceptionOrNull() is CancellationException
                val failure = outcome.exceptionOrNull()?.takeIf { it !is CancellationException }
                if (!suppressed && failure != null) {
                    entry.done = true
                    entry.result.completeExceptionally(failure)
                } else {
                    finishLocked(entry, if (suppressed) null else value)
                }
            }
        } catch (_: CancellationException) {
            lock.withLock { finishLocked(entry, null) }
        } finally {
            lock.withLock {
                runningByKey.remove(entry.key, entry)
                runningCount = (runningCount - 1).coerceAtLeast(0)
                signal.signalAll()
            }
        }
    }

    private fun finishLocked(entry: Entry, value: Any?) {
        if (entry.done) return
        entry.done = true
        entry.result.complete(value)
    }

    private fun cancelLocked(entry: Entry) {
        if (entry.done || entry.cancelled) return
        entry.cancelled = true
        pending.remove(entry)
        entry.token.cancel()
        entry.job?.cancel(CancellationException("preview cancelled"))
        if (!entry.running) finishLocked(entry, null)
        else entry.result.complete(null)
    }
}

internal fun isThumbnailSharpEnough(width: Int, height: Int): Boolean {
    if (width <= 0 || height <= 0) return false
    val shorter = minOf(width, height)
    val longer = maxOf(width, height)
    // Columns are adjustable (3-5): cards are ~248px wide at 5 columns on a 1260px screen and ~415px
    // at 3 columns. Short edge >=224 (or >=192 at 360+ width) avoids upscaling 400x225 / 300x300 covers.
    return shorter >= 224 || (longer >= 360 && shorter >= 192)
}
