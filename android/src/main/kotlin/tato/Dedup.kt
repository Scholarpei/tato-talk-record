package tato

import androidx.compose.runtime.*
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class DedupPhase { IDLE, RUNNING, PAUSED, DONE, CANCELLED }

data class DedupRunState(
    val phase: DedupPhase = DedupPhase.IDLE,
    val dialogs: List<DedupDialog> = emptyList(),
    val activeDialogs: Set<String> = emptySet(),
    val currentFile: String? = null,
    val currentFileLabel: String = "",
    val activeFiles: Int = 0,
    val total: Int = 0,
    val checked: Int = 0,
    val pending: Int = 0,
    val merged: Int = 0,
    val failed: Int = 0,
    val waiting: Int = 0,
    val skipped: Int = 0,
    val bytesRead: Long = 0,
    val bytesPerSecond: Long = 0,
    val bytesEstimate: Long = 0,
    val allowMetered: Boolean = false,
    val summary: String = "",
    val detailRevision: Int = 0,
    val loading: Boolean = false,
    val lanes: Int = 8,
    val effectiveLanes: Int = 8,
    val lastFailure: String = ""
)

private data class FileOutcome(val state: DedupFileState, val reason: String)

private data class DedupWork(val dialogId: String, val fileId: String)

private data class SampleResult(
    val regrouped: Boolean = false,
    val failure: FileOutcome? = null,
    val readBytes: Long = 0,
    val networkBytes: Long = 0,
    val proofs: List<Fingerprint> = emptyList(),
    val sampleMs: Long = 0
)

/** Explicit batch dedup for the dialog page. It reuses the wall's target
 * selection, sampling and merge path without changing their semantics. */
class DedupController(
    private val scope: CoroutineScope,
    private val vm: LibraryViewModel
) {
    var state by mutableStateOf(DedupRunState())
        private set

    var lanes by mutableIntStateOf(8)
        private set

    private var job: Job? = null
    private var regroupJob: Job? = null
    private var regroupPending = false
    private var lastRegroupAt = 0L
    private var pausedByUser = false
    private var cancelled = false
    private var sourceBusy: () -> Boolean = { false }
    private var sourceStatus: () -> String = { "" }
    private var account: String? = null
    private var merged = false
    private var consecutiveFailures = 0
    private var lastFailure = ""
    private var rateWindowAt = 0L
    private var rateWindowBytes = 0L
    private var effectiveLanes = 8
    private var sampleEmaMs = 0L
    private var lanesChangedAt = 0L
    private var runningWorkers = 0
    private var retryFiles: Set<String> = emptySet()
    private var failedFiles: Set<String> = emptySet()
    private val runFailures = mutableSetOf<String>()
    private val inFlight = hashMapOf<String, Int>()
    private val activeCounts = hashMapOf<String, Int>()
    // Proofs are committed in batches so one merge rebuild serves many samples.
    private val buffered = linkedMapOf<String, MutableList<Fingerprint>>()
    // Work items that contributed samples into the current uncommitted batch.
    private val pendingWork = linkedMapOf<String, String>()
    private val sampledThisRun = mutableSetOf<String>()
    private var flushAt = 0L

    val blocksWall: Boolean get() = state.phase == DedupPhase.RUNNING || state.phase == DedupPhase.PAUSED

    fun allowMetered(value: Boolean) {
        state = state.copy(allowMetered = value)
    }

    fun chooseLanes(value: Int) {
        lanes = value.coerceIn(1, 32)
        state = state.copy(lanes = lanes)
        vm.save("dedupLanes", lanes.toString())
    }

    fun refresh() {
        scope.launch { refreshAll(null) }
    }

    fun start(
        scopeIds: Set<String>, sourceBusy: () -> Boolean, onlyFailed: Boolean = false,
        sourceStatus: () -> String = { "" }
    ) {
        if (state.phase == DedupPhase.RUNNING || state.phase == DedupPhase.PAUSED) return
        if (vm.indexing != null || vm.busy.isNotEmpty() || sourceBusy()) {
            vm.notice("目录更新中，稍后再试")
            return
        }
        this.sourceBusy = sourceBusy
        this.sourceStatus = sourceStatus
        this.retryFiles = if (onlyFailed) failedFiles else emptySet()
        this.pausedByUser = false
        this.cancelled = false
        this.merged = false
        this.consecutiveFailures = 0
        this.lastFailure = ""
        rateWindowAt = 0
        rateWindowBytes = 0
        effectiveLanes = lanes
        sampleEmaMs = 0
        lanesChangedAt = 0
        runningWorkers = 0
        this.runFailures.clear()
        buffered.clear()
        pendingWork.clear()
        sampledThisRun.clear()
        flushAt = 0
        state = state.copy(
            phase = DedupPhase.RUNNING,
            activeDialogs = emptySet(),
            currentFile = null,
            currentFileLabel = "",
            activeFiles = 0,
            failed = 0,
            waiting = 0,
            bytesRead = 0,
            bytesPerSecond = 0,
            summary = "",
            detailRevision = state.detailRevision + 1,
            lanes = lanes,
            effectiveLanes = lanes,
            lastFailure = "",
            dialogs = state.dialogs.map { it.copy(failed = 0, waiting = 0) }
        )
        job = scope.launch {
            try {
                val selected = scopeIds.ifEmpty { state.dialogs.map { it.dialogId }.toSet() }
                account = withContext(Dispatchers.IO) { vm.library.setting("visible_tato") }
                refreshAll(selected)
                TatoDiagnostics.info("dedup", "start dialogs=${selected.size} pending=${state.pending} " +
                    "estimate=${state.bytesEstimate} lanes=$lanes allowMetered=${state.allowMetered}")
                if (selected.isEmpty()) {
                    state = state.copy(phase = DedupPhase.DONE, summary = "没有可去重的对话")
                    return@launch
                }
                run(selected)
                refreshAll(selected)
                state = state.copy(
                    phase = DedupPhase.DONE,
                    summary = summaryText(),
                    detailRevision = state.detailRevision + 1
                )
                TatoDiagnostics.info("dedup", "done checked=${state.checked} total=${state.total} " +
                    "pending=${state.pending} merged=${state.merged} failed=${state.failed} " +
                    "waiting=${state.waiting} skipped=${state.skipped} read=${state.bytesRead}")
                vm.refreshDialogs()
                if (merged) vm.reload(regroup = true)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { flush() }
                TatoDiagnostics.info("dedup", "cancelled checked=${state.checked} total=${state.total}")
                state = state.copy(
                    phase = DedupPhase.CANCELLED,
                    summary = "已取消，" + summaryText(),
                    detailRevision = state.detailRevision + 1
                )
                throw cancelled
            } catch (failure: Exception) {
                TatoDiagnostics.error("dedup", "run failed", failure)
                TatoDiagnostics.info("dedup", "failed checked=${state.checked} total=${state.total}")
                state = state.copy(
                    phase = DedupPhase.DONE,
                    summary = "去重中断，请重试",
                    detailRevision = state.detailRevision + 1
                )
            } finally {
                failedFiles = runFailures.toSet()
            }
        }
    }

    fun pause() {
        if (state.phase != DedupPhase.RUNNING) return
        pausedByUser = true
        TatoDiagnostics.info("dedup", "pause")
        state = state.copy(phase = DedupPhase.PAUSED, summary = "已暂停")
        scope.launch { flush() }
    }

    fun resume() {
        if (state.phase != DedupPhase.PAUSED) return
        pausedByUser = false
        TatoDiagnostics.info("dedup", "resume")
        state = state.copy(phase = DedupPhase.RUNNING, summary = "")
    }

    fun cancel() {
        if (state.phase != DedupPhase.RUNNING && state.phase != DedupPhase.PAUSED) return
        cancelled = true
        TatoDiagnostics.info("dedup", "cancel")
        job?.cancel()
        state = state.copy(
            phase = DedupPhase.CANCELLED,
            summary = "已取消，" + summaryText(),
            detailRevision = state.detailRevision + 1
        )
    }

    fun retryFailed(sourceBusy: () -> Boolean, sourceStatus: () -> String = { "" }) {
        if (failedFiles.isEmpty()) {
            vm.notice("没有需要重试的失败项")
            return
        }
        val dialogs = state.dialogs.filter { it.failed > 0 }.map { it.dialogId }.toSet()
        start(dialogs, sourceBusy, onlyFailed = true, sourceStatus = sourceStatus)
    }

    private suspend fun run(selected: Set<String>) {
        // A bounded queue keeps one dialog's pending list in front of the
        // workers without letting the producer hold the library lock for the
        // whole run. Each worker samples one file at a time; the personal
        // reader already multiplexes concurrent blocks over its own pool.
        val queue = Channel<DedupWork>(lanes.coerceAtLeast(1) * 2)
        coroutineScope {
            launch {
                for (dialogId in selected) {
                    currentCoroutineContext().ensureActive()
                    if (cancelled) break
                    val pending = withContext(Dispatchers.IO) { vm.library.dedupPending(dialogId) }
                        .filter { retryFiles.isEmpty() || it.fileId in retryFiles }
                    TatoDiagnostics.info("dedup", "dialog=${dialogId.take(8)} pending=${pending.size}")
                    if (pending.isEmpty()) continue
                    updateDialog(dialogId) { it.copy(failed = 0, waiting = 0) }
                    for (item in pending) queue.send(DedupWork(dialogId, item.fileId))
                }
                queue.close()
            }
            repeat(lanes.coerceAtLeast(1)) {
                launch {
                    for (work in queue) {
                        currentCoroutineContext().ensureActive()
                        if (cancelled) break
                        // A peer may already be reading this queued file. Let its proof
                        // become visible before taking ownership of the primary work.
                        while (runningWorkers >= effectiveLanes || work.fileId in inFlight) {
                            delay(if (runningWorkers >= effectiveLanes) 300 else 20)
                        }
                        hold(work.fileId)
                        runningWorkers++
                        try {
                            waitForResume()
                            if (account != withContext(Dispatchers.IO) { vm.library.setting("visible_tato") }) {
                                cancel()
                                break
                            }
                            processWork(work)
                        } finally {
                            runningWorkers--
                            release(work.fileId)
                        }
                    }
                }
            }
        }
        flush()
    }

    private suspend fun processWork(work: DedupWork) {
        setActive(work.dialogId, 1)
        try {
            processWorkInner(work)
        } finally {
            setActive(work.dialogId, -1)
        }
    }

    private suspend fun processWorkInner(work: DedupWork) {
        if (work.fileId in sampledThisRun) {
            // Buffered proofs from another worker are not in SQLite yet.
            val regrouped = flush()
            if (withContext(Dispatchers.IO) { vm.library.hasSample(work.fileId) }) {
                applyOutcome(work.dialogId, work.fileId, FileOutcome(DedupFileState.CHECKED, "同伴采样已覆盖"))
                return
            }
        }
        val video = withContext(Dispatchers.IO) {
            vm.library.fileSources(work.fileId).firstOrNull { !it.unavailable }
        }
        pendingWork[work.fileId] = work.dialogId
        val outcome = if (video == null) FileOutcome(DedupFileState.SKIPPED, "来源不可用")
        else processFile(video)
        flush()
        pendingWork.remove(work.fileId)
        val finalOutcome = if (outcome.state in setOf(
            DedupFileState.CHECKED, DedupFileState.MERGED) &&
            withContext(Dispatchers.IO) { vm.library.mergedCountFor(work.fileId) } > 1
        ) FileOutcome(DedupFileState.MERGED, "已合并") else outcome
        applyOutcome(work.dialogId, work.fileId, finalOutcome)
        TatoDiagnostics.info("dedup", "file=${work.fileId.take(8)} state=${finalOutcome.state} " +
            "reason=${finalOutcome.reason} sampled=${state.bytesRead} active=${state.activeFiles}")
        state = state.copy(detailRevision = state.detailRevision + 1)
    }

    private suspend fun processFile(video: Video): FileOutcome {
        val attempted = mutableSetOf<String>()
        var failure: FileOutcome? = null
        var mergedHere = false
        while (true) {
            currentCoroutineContext().ensureActive()
            val targetsStarted = System.nanoTime()
            val targets = withContext(Dispatchers.IO) { vm.library.sampleTargets(video) }
                // The worker already holds its own file; only peers held by
                // another worker are off limits, as is anything sampled but
                // not yet committed by the current batch.
                .filter { it.fileId !in attempted && it.fileId !in sampledThisRun &&
                    (it.fileId == video.fileId || it.fileId !in inFlight) }
            val targetsMs = (System.nanoTime() - targetsStarted) / 1_000_000
            if (targetsMs > 150) TatoDiagnostics.info("dedup", "targets file=${video.fileId.take(8)} ms=$targetsMs")
            if (targets.isEmpty()) break
            for (target in targets) {
                // Earlier reads and flushes suspend, so this snapshot can be stale.
                if (target.fileId in sampledThisRun ||
                    (target.fileId != video.fileId && target.fileId in inFlight)) continue
                attempted += target.fileId
                hold(target.fileId)
                val result = try {
                    waitForResume()
                    waitForPreviewQueue()
                    state = state.copy(currentFile = target.fileId, currentFileLabel = fileLabel(target))
                    withContext(Dispatchers.IO) { sampleAndStore(target, online()) }
                } finally {
                    release(target.fileId)
                }
                state = state.copy(bytesRead = state.bytesRead + result.readBytes)
                recordRate(result.networkBytes)
                if (result.proofs.isNotEmpty()) {
                    sampledThisRun += target.fileId
                    buffered.getOrPut(target.fileId) { mutableListOf() }.addAll(result.proofs)
                    adaptLanes(result.sampleMs)
                    if (target.fileId == video.fileId || buffered.size >= 32 ||
                        System.currentTimeMillis() - flushAt >= 2_000) {
                        if (flush()) mergedHere = true
                    }
                }
                result.failure?.let { failure = it }
                if (result.failure?.state == DedupFileState.INTERRUPTED) attempted -= target.fileId
                // A real read failure usually means the source or the network
                // is unhealthy; stop spending requests on this item's peers.
                if (result.failure?.state == DedupFileState.FAILED) break
            }
            if (failure?.state == DedupFileState.FAILED) break
        }
        return failure ?: if (attempted.isEmpty()) {
            // Another worker sampled this file as a peer, or every peer is
            // still held by another worker.
            val covered = withContext(Dispatchers.IO) { vm.library.hasSample(video.fileId) }
            if (covered || video.fileId in sampledThisRun) FileOutcome(DedupFileState.CHECKED, "同伴采样已覆盖")
            else FileOutcome(DedupFileState.INTERRUPTED, "同伴正在检查中")
        } else FileOutcome(
            if (mergedHere) DedupFileState.MERGED else DedupFileState.CHECKED,
            if (mergedHere) "已合并" else "采样完成"
        )
    }

    private suspend fun sampleAndStore(video: Video, online: Boolean): SampleResult {
        val context = currentCoroutineContext()
        var ticket: ReadTicket? = null
        val started = System.nanoTime()
        return try {
            val proofs = vm.app.media.sample(video, online, { ticket = it }) {
                context.isActive && !pausedByUser && !cancelled && vm.playback == null &&
                    (!online || online())
            }
            if (proofs.isEmpty()) {
                // Only an incomplete read pays for the address lookup, so a
                // healthy sample resolves each reference exactly once.
                val readable = runCatching { vm.app.media.address(video) != null }.getOrDefault(true)
                SampleResult(failure = when {
                    !readable -> FileOutcome(DedupFileState.SKIPPED, "没有可读取的来源")
                    !online -> FileOutcome(DedupFileState.WAITING_NETWORK, "当前网络策略不允许读取")
                    vm.playback != null || pausedByUser || cancelled ->
                        FileOutcome(DedupFileState.INTERRUPTED, "播放或暂停中断")
                    else -> FileOutcome(DedupFileState.FAILED, "采样未完成")
                })
            } else {
                val sampledMs = (System.nanoTime() - started) / 1_000_000
                val network = ticket?.networkBytes ?: 0L
                TatoDiagnostics.info("dedup", "sample file=${video.fileId.take(8)} net=$network " +
                    "read=${sampledMs}ms buffered=${buffered.size}")
                SampleResult(readBytes = minOf(video.size, 5L * BLOCK),
                    networkBytes = network, proofs = proofs, sampleMs = sampledMs)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            val detail = failure.javaClass.simpleName + (failure.message?.let { ":$it" } ?: "")
            TatoDiagnostics.info("dedup", "read failed file=${video.fileId.take(8)} online=$online $detail")
            val reason = "读取失败（" + (failure.message?.take(40) ?: failure.javaClass.simpleName) + "）"
            val gone = (failure as? MediaRangeFailure)?.probeCode == "NOT_FOUND"
            SampleResult(failure = when {
                vm.playback != null || pausedByUser || cancelled ->
                    FileOutcome(DedupFileState.INTERRUPTED, "播放或暂停中断")
                !online -> FileOutcome(DedupFileState.WAITING_NETWORK, "当前网络策略不允许读取")
                // Source no longer authorizes the file. Skipping avoids
                // retrying a permanent condition and tripping the backoff.
                gone -> FileOutcome(DedupFileState.SKIPPED, "服务端已不可读（NOT_FOUND）")
                else -> FileOutcome(DedupFileState.FAILED, reason)
            })
        } catch (failure: Exception) {
            TatoDiagnostics.error("dedup", "sample failed file=${video.fileId.take(8)}", failure)
            SampleResult(failure = FileOutcome(DedupFileState.FAILED,
                "读取失败（" + failure.javaClass.simpleName + "）"))
        }
    }

    /** The source throttles per session rather than per connection. Back off
     * while samples are slow and climb back toward the chosen lane count. */
    private fun adaptLanes(sampleMs: Long) {
        if (sampleMs <= 0) return
        sampleEmaMs = if (sampleEmaMs == 0L) sampleMs else (sampleEmaMs * 3 + sampleMs) / 4
        val now = System.currentTimeMillis()
        if (now - lanesChangedAt < 15_000) return
        val next = when {
            sampleEmaMs > 10_000 && effectiveLanes > 4 -> maxOf(4, effectiveLanes * 2 / 3)
            sampleEmaMs < 2_500 && effectiveLanes < lanes -> minOf(lanes, effectiveLanes + 2)
            else -> effectiveLanes
        }
        if (next != effectiveLanes) {
            effectiveLanes = next
            lanesChangedAt = now
            TatoDiagnostics.info("dedup", "lanes=$effectiveLanes ema=${sampleEmaMs}ms")
            state = state.copy(effectiveLanes = effectiveLanes)
        }
    }

    /** Commit buffered proofs in one transaction so the relation projection is
     * rebuilt once per batch instead of once per sample. */
    private suspend fun flush(): Boolean {
        val batch = buffered.values.flatten()
        if (batch.isEmpty()) return false
        buffered.clear()
        flushAt = System.currentTimeMillis()
        val started = System.nanoTime()
        val (regrouped, mergedCount) = withContext(Dispatchers.IO) {
            val changed = vm.library.storeFingerprints(batch)
            changed to if (changed) vm.library.mergedFiles() else -1
        }
        TatoDiagnostics.info("dedup", "flush proofs=${batch.size} regrouped=$regrouped " +
            "ms=${(System.nanoTime() - started) / 1_000_000}")
        vm.app.enqueueSync()
        if (regrouped) {
            merged = true
            scheduleRegroup()
            if (mergedCount >= 0) state = state.copy(merged = mergedCount)
        }
        return regrouped
    }

    private suspend fun waitForResume() {
        var announced = false
        while (true) {
            currentCoroutineContext().ensureActive()
            if (cancelled) throw CancellationException("dedup cancelled")
            val blocked = vm.playback != null || vm.indexing != null ||
                vm.busy.isNotEmpty() || sourceBusy()
            if (pausedByUser || blocked) {
                if (blocked && !announced) {
                    announced = true
                state = state.copy(summary = blockedText())
            } else if (blocked) {
                val text = blockedText()
                if (state.summary != text) state = state.copy(summary = text)
                }
                delay(500)
                continue
            }
            if (announced) state = state.copy(summary = "")
            break
        }
    }

    private fun blockedText(): String {
        val status = sourceStatus()
        return if (vm.playback != null) "播放中，等待继续"
        else "目录更新中，等待继续" + (if (status.isBlank()) "" else " · $status")
    }

    private suspend fun waitForPreviewQueue() {
        // Wall covers yield to nothing once the wall is off screen, and a slow
        // source can park them indefinitely. Give them a bounded head start.
        val deadline = System.currentTimeMillis() + 2_000
        while (vm.app.previewQueue.queuedCount > 0 && System.currentTimeMillis() < deadline) delay(200)
    }

    private fun online() = vm.previewNetwork == "all" ||
        (vm.previewNetwork == "wifi" && (!vm.app.metered || state.allowMetered))

    private fun applyOutcome(dialogId: String, fileId: String, outcome: FileOutcome) {
        when (outcome.state) {
            DedupFileState.FAILED -> {
                runFailures += fileId
                consecutiveFailures++
                lastFailure = outcome.reason
            }
            DedupFileState.WAITING_NETWORK, DedupFileState.INTERRUPTED, DedupFileState.SKIPPED -> Unit
            else -> {
                runFailures -= fileId
                consecutiveFailures = 0
            }
        }
        updateDialog(dialogId) { row ->
            when (outcome.state) {
                DedupFileState.CHECKED ->
                    row.copy(done = row.done + 1, pending = (row.pending - 1).coerceAtLeast(0))
                DedupFileState.MERGED -> row.copy(
                    done = row.done + 1, pending = (row.pending - 1).coerceAtLeast(0),
                    merged = row.merged + 1
                )
                DedupFileState.FAILED -> row.copy(failed = row.failed + 1)
                DedupFileState.WAITING_NETWORK -> row.copy(waiting = row.waiting + 1)
                else -> row
            }
        }
        state = state.copy(
            checked = state.checked + if (outcome.state in setOf(
                DedupFileState.CHECKED, DedupFileState.MERGED)) 1 else 0,
            pending = (state.pending - if (outcome.state in setOf(
                DedupFileState.CHECKED, DedupFileState.MERGED)) 1 else 0).coerceAtLeast(0),
            merged = state.merged + if (outcome.state == DedupFileState.MERGED) 1 else 0,
            failed = state.failed + if (outcome.state == DedupFileState.FAILED) 1 else 0,
            waiting = state.waiting + if (outcome.state == DedupFileState.WAITING_NETWORK) 1 else 0,
            lastFailure = lastFailure
        )
        // A burst of real read failures usually means rate limiting or a dead
        // source. Stop spending requests and let the user resume deliberately.
        if (consecutiveFailures >= maxOf(lanes, 8) && state.phase == DedupPhase.RUNNING) {
            pausedByUser = true
            val reason = "连续 ${consecutiveFailures} 次读取失败，已暂停；检查网络后点「继续」"
            TatoDiagnostics.info("dedup", "auto-pause failures=$consecutiveFailures")
            state = state.copy(phase = DedupPhase.PAUSED, summary = reason)
        }
    }

    private fun recordRate(bytes: Long) {
        val now = System.currentTimeMillis()
        if (rateWindowAt == 0L) rateWindowAt = now
        rateWindowBytes += bytes
        val elapsed = now - rateWindowAt
        if (elapsed >= 1_000) {
            val measured = rateWindowBytes * 1_000 / elapsed
            rateWindowAt = now
            rateWindowBytes = 0
            state = state.copy(bytesPerSecond = if (state.bytesPerSecond == 0L) measured
                else (state.bytesPerSecond + measured) / 2)
        }
    }

    private fun setActive(dialogId: String, delta: Int) {
        val next = (activeCounts[dialogId] ?: 0) + delta
        if (next <= 0) activeCounts.remove(dialogId) else activeCounts[dialogId] = next
        state = state.copy(
            activeDialogs = activeCounts.keys.toSet(),
            activeFiles = activeCounts.values.sum()
        )
    }

    private fun hold(fileId: String) {
        inFlight[fileId] = (inFlight[fileId] ?: 0) + 1
    }

    private fun release(fileId: String) {
        val next = (inFlight[fileId] ?: 0) - 1
        if (next <= 0) inFlight.remove(fileId) else inFlight[fileId] = next
    }

    private fun updateDialog(dialogId: String, change: (DedupDialog) -> DedupDialog) {
        state = state.copy(dialogs = state.dialogs.map {
            if (it.dialogId == dialogId) change(it) else it
        })
    }

    private suspend fun refreshAll(selected: Set<String>?) {
        state = state.copy(loading = true)
        val (rows, savedLanes) = withContext(Dispatchers.IO) {
            vm.library.dedupDialogs() to (vm.library.setting("dedupLanes")?.toIntOrNull()?.coerceIn(1, 32) ?: 8)
        }
        if (state.phase == DedupPhase.IDLE) {
            lanes = savedLanes
            state = state.copy(lanes = lanes)
        }
        val runtime = state.dialogs.associateBy { it.dialogId }
        val mergedRows = rows.map { row ->
            runtime[row.dialogId]?.let { row.copy(failed = it.failed, waiting = it.waiting) } ?: row
        }
        val focused = if (selected == null) mergedRows else mergedRows.filter { it.dialogId in selected }
        state = state.copy(
            dialogs = mergedRows,
            total = focused.sumOf { it.total },
            checked = focused.sumOf { it.done },
            pending = focused.sumOf { it.pending },
            merged = focused.sumOf { it.merged },
            failed = focused.sumOf { it.failed },
            waiting = focused.sumOf { it.waiting },
            skipped = focused.sumOf { it.skipped },
            bytesEstimate = focused.sumOf { it.pending } * 5L * BLOCK,
            loading = false
        )
    }

    private fun scheduleRegroup() {
        regroupPending = true
        if (regroupJob?.isActive == true) return
        regroupJob = scope.launch {
            while (regroupPending) {
                delay(500)
                val now = System.currentTimeMillis()
                // Merges arrive continuously during a batch. Rebuilding the
                // wall more often than this only competes with the workers
                // for the library lock; dialog counts refresh when the run ends.
                if (now - lastRegroupAt < 3_000) continue
                regroupPending = false
                lastRegroupAt = now
                while (vm.playback != null) delay(500)
                vm.reload(regroup = true)
            }
        }
    }

    private fun summaryText(): String {
        if (state.total == 0) return "没有需要检查的文件"
        return "已检查 ${state.checked} / ${state.total} · 合并 ${state.merged} · " +
            "失败 ${state.failed} · 待联网 ${state.waiting} · 跳过 ${state.skipped}"
    }

    private fun fileLabel(video: Video) =
        video.caption.ifBlank { video.fileName.ifBlank { video.chatName } }.take(48)
}
