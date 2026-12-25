package tato

import java.time.LocalDate
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.encodeToString

data class TimeRange(val start: Long, val end: Long) {
    init { require(start <= end) }

    companion object {
        fun days(first: LocalDate, last: LocalDate = first, zone: ZoneId = ZoneId.systemDefault()) =
            TimeRange(first.atStartOfDay(zone).toInstant().toEpochMilli(),
                last.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
    }

    // Coverage is stored sorted, disjoint and coalesced.
    fun gaps(coverage: List<TimeRange>): List<TimeRange> = buildList {
        var at = start
        for (span in coverage) {
            if (at >= end || span.start >= end) break
            if (span.start > at) add(TimeRange(at, span.start))
            at = maxOf(at, span.end)
        }
        if (at < end) add(TimeRange(at, end))
    }
}

fun Browse.inZone(zone: ZoneId): Browse {
    if (until == Long.MAX_VALUE || dateZone == zone.id) return this
    val original = if (dateZone.isBlank()) zone else ZoneId.of(dateZone)
    fun date(time: Long) = Instant.ofEpochMilli(time).atZone(original).toLocalDate()
    val span = TimeRange.days(date(since), date(until - 1), zone)
    return copy(since = span.start, until = span.end, dateZone = zone.id)
}

enum class ScanState { WAITING, RUNNING, PAUSED, STOPPED, OFFLINE, AUTH, GONE, FAILED, COMPLETE }
enum class ScanError { NETWORK, LOGIN, PERMISSION, GONE, RATE_LIMIT, STALLED, REVERSED, LOOP, INVALID_PAGE, STORAGE, SOURCE }

data class CatalogTask(
    val dialog: String,
    val account: String,
    val target: TimeRange,
    val state: ScanState = ScanState.WAITING,
    val high: Long = 0,
    val pending: Long = 0,
    val updateOffset: Long = 0,
    val deepOffset: Long = 0,
    val updating: Boolean = true,
    val updateEdge: Long = 0,
    val deepEdge: Long = 0,
    val pages: Int = 0,
    val lastPage: Long = 0,
    val lastAudit: Long = 0,
    val error: ScanError? = null,
    val failedAt: Long = 0,
    val retryAt: Long = 0,
    val coverage: List<TimeRange> = emptyList(),
    val rollingDays: Int = 30
) {
    val offset get() = if (state == ScanState.COMPLETE) 0L else if (updating) updateOffset else deepOffset
    val oldest get() = coverage.firstOrNull()?.start
    val gaps get() = target.gaps(coverage)
    val needsLogin get() = state == ScanState.AUTH
    val runnable get() = state == ScanState.WAITING || state == ScanState.RUNNING

    fun priority(now: Long, requested: TimeRange?, opened: Boolean): Int = when {
        updating && updateOffset == 0L -> 0
        requested != null && requested.gaps(coverage).isNotEmpty() -> 1
        opened -> 2
        updating || deepEdge > now - 7 * DAY_MS -> 3
        deepEdge > now - 30 * DAY_MS -> 4
        else -> 5
    }
}

private const val DAY_MS = 86_400_000L

data class CatalogPage(
    val videos: List<Item>, val nextOffset: Long, val oldestId: Long, val newestId: Long,
    val scanned: Int, val oldestSent: Long = 0, val ended: Boolean = scanned == 0,
    // The source pre-filtered this page to attachments, so an unfiltered
    // control page must confirm it before its coverage is trusted.
    val filtered: Boolean = false,
    val connectMs: Long = 0, val requestMs: Long = 0, val mediaMs: Long = 0, val probe: String = ""
)

data class PageCommit(val task: CatalogTask, val added: Int = 0, val changed: Int = 0, val retired: Int = 0)

internal fun Sql.createCatalogTables() {
    exec("""CREATE TABLE IF NOT EXISTS scan_tasks(
        dialog TEXT PRIMARY KEY, account TEXT NOT NULL, start INTEGER NOT NULL, finish INTEGER NOT NULL,
        state TEXT NOT NULL, high INTEGER NOT NULL, pending INTEGER NOT NULL,
        update_offset INTEGER NOT NULL, deep_offset INTEGER NOT NULL, updating INTEGER NOT NULL,
        update_edge INTEGER NOT NULL, deep_edge INTEGER NOT NULL, pages INTEGER NOT NULL,
        last_page INTEGER NOT NULL, last_audit INTEGER NOT NULL, error TEXT, failed_at INTEGER NOT NULL,
        retry_at INTEGER NOT NULL, rolling_days INTEGER NOT NULL)""")
    exec("""CREATE TABLE IF NOT EXISTS scan_coverage(
        dialog TEXT NOT NULL, start INTEGER NOT NULL, finish INTEGER NOT NULL,
        PRIMARY KEY(dialog,start), CHECK(start<finish)) WITHOUT ROWID""")
    exec("""CREATE TABLE IF NOT EXISTS scan_offsets(
        dialog TEXT NOT NULL, updating INTEGER NOT NULL, position INTEGER NOT NULL,
        PRIMARY KEY(dialog,updating,position)) WITHOUT ROWID""")
    exec("""CREATE INDEX IF NOT EXISTS scan_by_message ON clips(
        dialog,CAST(json_extract(video,'$.message') AS INTEGER)) WHERE active=1 AND unavailable=0""")
    exec("""CREATE TABLE IF NOT EXISTS scan_review(
        dialog TEXT NOT NULL, id TEXT NOT NULL REFERENCES clips(id) ON DELETE CASCADE,
        checked INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(dialog,id)) WITHOUT ROWID""")
}

private fun Sql.storeTask(task: CatalogTask): CatalogTask = with(task) {
    exec("""INSERT OR REPLACE INTO scan_tasks VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
        dialog, account, target.start, target.end, state.name, high, pending, updateOffset, deepOffset,
        updating, updateEdge, deepEdge, pages, lastPage, lastAudit, error?.name, failedAt, retryAt, rollingDays)
    task
}

private fun Sql.coverage(dialog: String) =
    rows("SELECT start,finish FROM scan_coverage WHERE dialog=? ORDER BY start", dialog) {
        TimeRange(getLong(0), getLong(1))
    }

private fun Sql.readTasks(field: String, value: String) =
    rows(
        "SELECT * FROM scan_tasks WHERE " + when (field) {
            "account" -> "account=?"
            "dialog" -> "dialog=?"
            else -> error("unsupported task field")
        },
        value
    ) {
        CatalogTask(getText(0), getText(1), TimeRange(getLong(2), getLong(3)), ScanState.valueOf(getText(4)),
            getLong(5), getLong(6), getLong(7), getLong(8), getBoolean(9), getLong(10), getLong(11),
            getInt(12), getLong(13), getLong(14), if (isNull(15)) null else ScanError.valueOf(getText(15)),
            getLong(16), getLong(17), coverage(getText(0)), getInt(18))
    }

fun Library.catalogTasks(account: String): List<CatalogTask> = synchronized(this) {
    db.readTasks("account", account)
}

fun Library.catalogTask(dialog: String): CatalogTask? = synchronized(this) {
    db.readTasks("dialog", dialog).singleOrNull()
}

fun Library.startCatalog(task: CatalogTask, now: Long): CatalogTask = synchronized(this) {
    db.transaction {
        val saved = catalogTask(task.dialog)
        val prior = saved ?: task
        require(prior.account == task.account)
        val audit = prior.state == ScanState.COMPLETE && prior.lastAudit > 0 && now - prior.lastAudit >= 7 * DAY_MS
        val restart = prior.state == ScanState.COMPLETE || prior.deepOffset == 0L
        if (audit) db.exec("DELETE FROM scan_offsets WHERE dialog=?", task.dialog)
        db.storeTask(prior.copy(target = task.target, rollingDays = task.rollingDays,
            state = ScanState.WAITING, updating = restart || prior.updating,
            deepOffset = if (audit) 0 else prior.deepOffset, deepEdge = if (audit) 0 else prior.deepEdge,
            lastAudit = if (audit) -1 else prior.lastAudit))
    }
}

fun Library.scanState(task: CatalogTask, state: ScanState, error: ScanError? = null,
                      now: Long = 0, retryAt: Long = 0): CatalogTask = synchronized(this) {
    val current = requireNotNull(catalogTask(task.dialog))
    if (current != task) return@synchronized current
    db.storeTask(if (error == null) task.copy(state = state)
        else task.copy(state = state, error = error, failedAt = now, retryAt = retryAt))
}

private fun Sql.validate(task: CatalogTask, page: CatalogPage): ScanError? {
    if (page.ended) return if (page.scanned == 0 && page.nextOffset == 0L && page.videos.isEmpty())
        null else ScanError.INVALID_PAGE
    val next = page.nextOffset
    if (page.scanned <= 0 || next <= 0 || page.oldestId != next || page.newestId < next ||
        page.oldestSent <= 0 || page.videos.any { it.video.dialogId != task.dialog }) return ScanError.INVALID_PAGE
    if (next == task.offset) return ScanError.STALLED
    if (task.offset > 0 && next > task.offset) {
        val visited = number("SELECT 1 FROM scan_offsets WHERE dialog=? AND updating=? AND position=?",
            task.dialog, task.updating, next)
        return if (visited == 1L) ScanError.LOOP else ScanError.REVERSED
    }
    return null
}

private fun Sql.extend(dialog: String, start: Long, end: Long) {
    if (end <= start) return
    val overlaps = coverage(dialog).filter { it.start <= end && it.end >= start }
    exec("DELETE FROM scan_coverage WHERE dialog=? AND start<=? AND finish>=?", dialog, end, start)
    exec("INSERT INTO scan_coverage VALUES(?,?,?)", dialog,
        minOf(start, overlaps.firstOrNull()?.start ?: start), maxOf(end, overlaps.lastOrNull()?.end ?: end))
}

private fun Sql.advance(task: CatalogTask, page: CatalogPage, now: Long): CatalogTask {
    // The oldest timestamp may still have siblings on the following page.
    // Only an explicit empty raw vector closes the entire remaining prefix.
    val edge = if (task.updating) task.updateEdge else task.deepEdge
    val end = if (task.offset == 0L) now else edge
    val start = if (page.ended) 0L else page.oldestSent + 1
    extend(task.dialog, start, end)
    val spans = coverage(task.dialog)
    val high = maxOf(task.high, task.pending, page.newestId)
    val updating = task.updating && task.high > 0 && !page.ended && page.oldestId > task.high
    val auditing = task.lastAudit == -1L && start > task.target.start
    val gaps = task.target.gaps(spans)
    val done = !updating && !auditing && gaps.isEmpty()
    val deep = !task.updating || page.ended ||
        (task.deepOffset == 0L && !updating && (!done || task.oldest != 0L))
    // A resumed scan finishes its committed page first. If the rolling
    // interval has moved forward, bridge the new head before continuing.
    val refreshHead = !updating && task.offset != 0L && gaps.lastOrNull()?.end == task.target.end &&
        task.target.end > (spans.lastOrNull()?.end ?: 0L)
    val incomplete = page.ended && !done && !refreshHead
    if (task.updating && !updating || page.ended) {
        exec("DELETE FROM scan_offsets WHERE dialog=? AND updating=1", task.dialog)
    }
    if (page.ended) exec("DELETE FROM scan_offsets WHERE dialog=?", task.dialog)
    else if (deep || updating) exec("INSERT OR IGNORE INTO scan_offsets VALUES(?,?,?)",
        task.dialog, updating, page.nextOffset)
    return task.copy(
        high = if (updating) task.high else high, pending = if (updating) high else 0,
        updating = updating || refreshHead, updateOffset = if (updating) page.nextOffset else 0,
        updateEdge = if (updating) start else 0,
        deepOffset = if (deep) page.nextOffset else task.deepOffset,
        deepEdge = if (deep) start else task.deepEdge,
        state = when {
            done -> ScanState.COMPLETE
            incomplete -> ScanState.FAILED
            else -> ScanState.WAITING
        },
        error = if (incomplete) ScanError.INVALID_PAGE else null,
        failedAt = if (incomplete) now else 0, retryAt = 0,
        pages = task.pages + 1, lastPage = now,
        lastAudit = if (done && task.lastAudit <= 0L) now else task.lastAudit, coverage = spans)
}

fun Library.commitCatalogPage(task: CatalogTask, page: CatalogPage, now: Long): PageCommit = synchronized(this) {
    db.transaction {
        val saved = requireNotNull(catalogTask(task.dialog))
        if (saved != task || !task.runnable) return@transaction PageCommit(saved)
        val invalid = db.validate(task, page)
        if (invalid != null) return@transaction PageCommit(scanState(task, ScanState.FAILED, invalid, now))
        val existing = page.videos.map { it.video.origin }.distinct().count {
            db.number("SELECT 1 FROM clips WHERE origin=? AND active=1", it) != 0L
        }
        val retired = page.videos.count { it.video.unavailable && item(it.video.rowId)?.video?.unavailable == false }
        val changed = ingest(page.videos)
        // Absence creates a point-lookup candidate only. Include the tail below
        // the oldest known ID when the source explicitly ends pagination.
        val observed = format.encodeToString(page.videos.map { it.video.rowId })
        db.exec("DELETE FROM scan_review WHERE dialog=? AND id IN (SELECT value FROM json_each(?))",
            task.dialog, observed)
        db.exec("""INSERT OR IGNORE INTO scan_review(dialog,id)
            SELECT dialog,id FROM clips WHERE dialog=? AND active=1 AND unavailable=0
            AND CAST(json_extract(video,'$.message') AS INTEGER) BETWEEN ? AND ?
            AND id NOT IN (SELECT value FROM json_each(?))""",
            task.dialog, page.oldestId, if (task.offset == 0L) Long.MAX_VALUE else task.offset - 1,
            observed)
        val next = db.storeTask(db.advance(task, page, now))
        PageCommit(next, page.videos.distinctBy { it.video.origin }.size - existing, changed, retired)
    }
}

fun Library.reviewCandidates(dialog: String, before: Long): List<Video> = synchronized(this) {
    db.rows("""SELECT c.video FROM scan_review r JOIN clips c ON c.id=r.id
        WHERE r.dialog=? AND r.checked<? AND c.active=1 AND c.unavailable=0
        ORDER BY r.checked LIMIT 8""", dialog, before) { format.decodeFromString<Video>(getText(0)) }
}

fun Library.reviewResult(video: Video, missing: Boolean, now: Long): Int = synchronized(this) {
    db.transaction {
        db.exec("UPDATE scan_review SET checked=? WHERE dialog=? AND id=?", now, video.dialogId, video.rowId)
        if (missing && card(video.rowId)?.video == video) retire(listOf(video)) else 0
    }
}
