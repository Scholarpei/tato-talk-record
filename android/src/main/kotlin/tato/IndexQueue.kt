package tato

import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class SourceFailure(val code: String) : Exception(code)

// Tato can return a short head page beginning below the dialog's top
// message. Retry at a different width before accepting any coverage.
internal fun checkedHistory(dialog: TatoDialog, offset: Long, size: Int,
                            fetch: (Int) -> CatalogPage): CatalogPage {
    val page = fetch(size)
    if (offset != 0L || page.newestId >= dialog.topMessage) return page
    val retry = fetch(if (size == 200) 1 else 200)
    if (retry.newestId < dialog.topMessage) throw SourceFailure("INCOMPLETE_PAGE")
    return retry
}

internal fun scanFailure(library: Library, task: CatalogTask, code: String, now: Long): CatalogTask {
    val error = when {
        code.startsWith("NETWORK") -> ScanError.NETWORK
        code.startsWith("SESSION") || code.startsWith("AUTH") ||
            code in setOf("LOGIN_FAILED", "ACCOUNT_MISMATCH") -> ScanError.LOGIN
        code in setOf("CHANNEL_PRIVATE", "CHAT_FORBIDDEN", "USER_BANNED_IN_CHANNEL") -> ScanError.PERMISSION
        code.startsWith("FLOOD_WAIT") -> ScanError.RATE_LIMIT
        code.startsWith("INCOMPLETE_PAGE") || code == "INVALID_PAGE" -> ScanError.INVALID_PAGE
        else -> ScanError.SOURCE
    }
    val state = when (error) {
        ScanError.NETWORK -> ScanState.OFFLINE
        ScanError.LOGIN, ScanError.PERMISSION -> ScanState.AUTH
        else -> ScanState.FAILED
    }
    val delay = when (error) {
        ScanError.RATE_LIMIT -> code.substringAfterLast('_').toLongOrNull()?.coerceIn(1, 604800) ?: 60
        ScanError.NETWORK -> 30L
        else -> 0L
    }
    return library.scanState(task, state, error, now, if (delay > 0) now + delay * 1000 else 0)
}

internal fun scanTarget(days: Int, now: Long, zone: ZoneId = ZoneId.systemDefault()): TimeRange {
    val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val start = if (days == 0) 0L else today.minusDays(days - 1L).atStartOfDay(zone).toInstant().toEpochMilli()
    return TimeRange(start, now)
}

internal fun updateDays(latest: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): Int {
    if (latest <= 0L) return 30
    val lastDay = java.time.Instant.ofEpochMilli(latest).atZone(zone).toLocalDate()
    val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    return (java.time.temporal.ChronoUnit.DAYS.between(lastDay, today) + 1).toInt().coerceAtLeast(1)
}

internal fun Browse.dateRange(): TimeRange? =
    if (until == Long.MAX_VALUE) null else TimeRange(since, until)

internal fun List<CatalogTask>.inScope(query: Browse) =
    filter { query.dialogs.isEmpty() || it.dialog in query.dialogs }

internal fun CatalogTask.pending(range: TimeRange, now: Long): Boolean {
    if (range.start >= now) return true
    // A live day is complete as of the latest head read, never into the future.
    val end = if (range.end > now && (coverage.lastOrNull()?.end ?: 0) in (range.start + 1)..now)
        coverage.last().end else minOf(range.end, now)
    return TimeRange(range.start, end).gaps(coverage).isNotEmpty()
}

internal class IndexQueue(
    private val library: Library,
    private val fetch: (TatoDialog, Long) -> CatalogPage,
    private val verify: (Video, Video?) -> Boolean,
    private val now: () -> Long = System::currentTimeMillis
) {
    // The UI coroutine owns the queue. Removing and reinserting a dialog
    // gives equal-priority peers one page each before taking another turn.
    private val queued = linkedMapOf<TatoDialog, CatalogTask>()
    fun clear() = queued.clear()

    fun add(dialog: TatoDialog, task: CatalogTask) {
        if (task.runnable) queued[dialog] = task else queued.remove(dialog)
    }

    suspend fun run(
        query: () -> Browse,
        yieldNetwork: () -> Boolean,
        publish: (TatoDialog, PageCommit) -> Unit
    ) {
        val started = now()
        while (queued.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            if (yieldNetwork()) {
                delay(200)
                continue
            }
            val view = query()
            val time = now()
            val dialog = queued.minBy { (_, task) ->
                val focused = view.dialogs.isEmpty() || task.dialog in view.dialogs
                task.priority(time, view.dateRange()?.takeIf { focused }, task.dialog in view.dialogs)
            }.key
            val previous = queued.remove(dialog)!!
            val task = withContext(Dispatchers.IO) { library.scanState(previous, ScanState.RUNNING) }
            if (task.state != ScanState.RUNNING) continue
            publish(dialog, PageCommit(task))
            val page = try {
                withContext(Dispatchers.IO) { fetch(dialog, task.offset) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val failed = withContext(Dispatchers.IO) {
                    scanFailure(library, task, (failure as? SourceFailure)?.code.orEmpty(), now())
                }
                publish(dialog, PageCommit(failed))
                continue
            }
            val result = withContext(Dispatchers.IO) {
                try {
                    library.commitCatalogPage(task, page, time)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: Exception) {
                    PageCommit(library.scanState(task, ScanState.FAILED, ScanError.STORAGE, now()))
                }
            }
            publish(dialog, result)
            if (result.task.state == ScanState.WAITING) add(dialog, result.task)
            if (result.task.state !in setOf(ScanState.COMPLETE, ScanState.WAITING) || yieldNetwork()) continue
            val checks = withContext(Dispatchers.IO) { library.reviewCandidates(task.dialog, started) }
            if (checks.isEmpty()) continue
            val witness = page.videos.firstOrNull { !it.video.unavailable }?.video
                ?: withContext(Dispatchers.IO) {
                    library.activeTato("${dialog.peerType}_${dialog.peerId}", dialog.account, 1).firstOrNull()
                }
            for (video in checks) {
                if (yieldNetwork()) break
                val retired = withContext(Dispatchers.IO) {
                    val missing = verify(video, witness)
                    library.reviewResult(video, missing, now())
                }
                if (retired > 0) publish(dialog, PageCommit(result.task, retired = retired))
            }
        }
    }
}
