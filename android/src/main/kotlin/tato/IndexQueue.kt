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
                            onMismatch: (Int, Long, Long, Int, Int) -> Unit = { _, _, _, _, _ -> },
                            fetch: (Long, Int) -> CatalogPage): CatalogPage {
    val page = fetch(offset, size)
    // topMessage is the peer's last allocated message id (pts), which stays
    // high after deletions or for members without access to pre-join history.
    // An explicit empty vector is authoritative, never a truncated page.
    if (offset != 0L || page.scanned == 0 || page.newestId >= dialog.topMessage) return page
    onMismatch(size, page.newestId, page.oldestId, page.scanned, page.videos.size)
    val retrySize = if (size == 200) 1 else 200
    val retry = fetch(offset, retrySize)
    if (retry.scanned > 0 && retry.newestId < dialog.topMessage) {
        onMismatch(retrySize, retry.newestId, retry.oldestId, retry.scanned, retry.videos.size)
        throw SourceFailure("INCOMPLETE_PAGE")
    }
    return retry
}

internal fun scanFailure(library: Library, task: CatalogTask, code: String, now: Long): CatalogTask {
    val error = when {
        code.startsWith("NETWORK") -> ScanError.NETWORK
        code.startsWith("SESSION") || code.startsWith("AUTH") ||
            code in setOf("LOGIN_FAILED", "ACCOUNT_MISMATCH") -> ScanError.LOGIN
        code in setOf("CHANNEL_PRIVATE", "CHAT_FORBIDDEN", "USER_BANNED_IN_CHANNEL") -> ScanError.GONE
        code.startsWith("FLOOD_WAIT") -> ScanError.RATE_LIMIT
        code.startsWith("INCOMPLETE_PAGE") || code == "INVALID_PAGE" -> ScanError.INVALID_PAGE
        else -> ScanError.SOURCE
    }
    val state = when (error) {
        ScanError.NETWORK -> ScanState.OFFLINE
        ScanError.LOGIN, ScanError.PERMISSION -> ScanState.AUTH
        ScanError.GONE -> ScanState.GONE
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

internal data class RunStats(
    val pages: Int = 0, val filtered: Int = 0, val fetchMs: Long = 0, val connectMs: Long = 0,
    val requestMs: Long = 0, val mediaMs: Long = 0, val commitMs: Long = 0, val controlMs: Long = 0,
    val verifyMs: Long = 0
)

internal class IndexQueue(
    private val library: Library,
    private val fetch: (TatoDialog, Long, Boolean) -> CatalogPage,
    private val verify: (Video, Video?) -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    private val disableFast: () -> Unit = {}
) {
    // The UI coroutine owns the queue. Removing and reinserting a dialog
    // gives equal-priority peers one page each before taking another turn.
    private val queued = linkedMapOf<TatoDialog, CatalogTask>()
    // The source may pre-filter backfill pages to attachments. One unfiltered
    // control page per process must confirm that it hides no video.
    private var fast = true
    private var controlled = false
    var stats = RunStats()
        private set

    fun clear() = queued.clear()

    fun add(dialog: TatoDialog, task: CatalogTask) {
        if (task.runnable) queued[dialog] = task else queued.remove(dialog)
    }

    suspend fun run(
        query: () -> Browse,
        yieldNetwork: () -> Boolean,
        publish: (TatoDialog, PageCommit) -> Unit
    ): RunStats {
        val started = now()
        stats = RunStats()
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
            val fetching = System.nanoTime()
            var fetchMs = 0L
            val page = try {
                var page = withContext(Dispatchers.IO) { fetch(dialog, task.offset, !fast) }
                if (page.filtered && !controlled) {
                    val checking = System.nanoTime()
                    val control = withContext(Dispatchers.IO) { fetch(dialog, task.offset, true) }
                    val controlMs = (System.nanoTime() - checking) / 1_000_000
                    val seen = page.videos.mapTo(hashSetOf()) { it.video.message }
                    val missing = control.videos.count { it.video.message !in seen }
                    controlled = true
                    TatoDiagnostics.info("scan", "control dialog=${task.dialog.take(8)} offset=${task.offset} " +
                        "filtered=${page.videos.size} control=${control.videos.size} missing=$missing " +
                        "controlMs=$controlMs probe=${page.probe}")
                    if (missing > 0) {
                        fast = false
                        disableFast()
                        page = withContext(Dispatchers.IO) { fetch(dialog, task.offset, true) }
                    }
                    stats = stats.copy(controlMs = stats.controlMs + controlMs)
                }
                fetchMs = (System.nanoTime() - fetching) / 1_000_000
                stats = stats.copy(
                    pages = stats.pages + 1,
                    filtered = stats.filtered + if (page.filtered) 1 else 0,
                    fetchMs = stats.fetchMs + fetchMs,
                    connectMs = stats.connectMs + page.connectMs,
                    requestMs = stats.requestMs + page.requestMs,
                    mediaMs = stats.mediaMs + page.mediaMs)
                page
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                TatoDiagnostics.info("scan", "fetch failed dialog=${task.dialog.take(8)} " +
                    "offset=${task.offset} topMessage=${dialog.topMessage} peer=${dialog.peerType}_${dialog.peerId} " +
                    "error=${(failure as? SourceFailure)?.code ?: failure.javaClass.simpleName}")
                val failed = withContext(Dispatchers.IO) {
                    scanFailure(library, task, (failure as? SourceFailure)?.code.orEmpty(), now())
                }
                publish(dialog, PageCommit(failed))
                continue
            }
            val committing = System.nanoTime()
            val result = withContext(Dispatchers.IO) {
                try {
                    library.commitCatalogPage(task, page, time)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: Exception) {
                    PageCommit(library.scanState(task, ScanState.FAILED, ScanError.STORAGE, now()))
                }
            }
            val commitMs = (System.nanoTime() - committing) / 1_000_000
            stats = stats.copy(commitMs = stats.commitMs + commitMs)
            publish(dialog, result)
            if (result.task.state == ScanState.FAILED) {
                TatoDiagnostics.info("scan", "commit rejected dialog=${task.dialog.take(8)} " +
                    "error=${result.task.error} offset=${task.offset} next=${page.nextOffset} " +
                    "scanned=${page.scanned} oldestId=${page.oldestId} newestId=${page.newestId} " +
                    "oldestSent=${page.oldestSent} ended=${page.ended} videos=${page.videos.size} " +
                    "foreignVideos=${page.videos.count { it.video.dialogId != task.dialog }} " +
                    "topMessage=${dialog.topMessage}")
            }
            TatoDiagnostics.info("scan", "page dialog=${task.dialog.take(8)} offset=${task.offset} " +
                "fetch=${fetchMs}ms connect=${page.connectMs}ms request=${page.requestMs}ms media=${page.mediaMs}ms " +
                "scanned=${page.scanned} videos=${page.videos.size} filtered=${page.filtered} " +
                "commit=${commitMs}ms added=${result.added} state=${result.task.state}" +
                if (page.probe.isNotBlank()) " probe=${page.probe}" else "")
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
                val verifying = System.nanoTime()
                val retired = withContext(Dispatchers.IO) {
                    val missing = verify(video, witness)
                    library.reviewResult(video, missing, now())
                }
                stats = stats.copy(verifyMs = stats.verifyMs + (System.nanoTime() - verifying) / 1_000_000)
                if (retired > 0) publish(dialog, PageCommit(result.task, retired = retired))
            }
        }
        return stats
    }
}
