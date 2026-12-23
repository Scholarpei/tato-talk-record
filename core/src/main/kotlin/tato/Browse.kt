package tato

import kotlinx.serialization.decodeFromString
import java.time.YearMonth
import java.time.ZoneId

data class DayCount(val total: Int, val fresh: Int)

fun PageKey.inclusiveBoundary(oldest: Boolean): PageKey {
    // Row IDs are fixed-length hexadecimal. Choose the adjacent lexical edge so
    // even thousands of messages at the same timestamp resume on the right item.
    return copy(id = if (oldest) id.dropLast(1) else id + "~")
}

internal fun Sql.monthCounts(query: Browse, month: YearMonth, zone: ZoneId): Map<Int, DayCount> {
    val boundaries = (1..month.lengthOfMonth()).map { day ->
        val local = month.atDay(day)
        Triple(day, local.atStartOfDay(zone).toInstant().toEpochMilli(),
            local.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
    }
    val ranges = boundaries.joinToString { "(?,?,?)" }
    val args = mutableListOf<Any?>()
    for ((day, from, until) in boundaries) {
        args.add(day)
        args.add(from)
        args.add(until)
    }
    val filters = mutableListOf("c.active=1")
    if (query.dialogs.isNotEmpty()) {
        filters.add("c.dialog IN (" + query.dialogs.joinToString { "?" } + ")")
        args.addAll(query.dialogs)
    }
    if (query.listId.isNotEmpty()) {
        filters.add("f.cluster IN (SELECT cluster FROM saved WHERE list=?)")
        args.add(query.listId)
    }
    if (query.filter == Filter.FAVORITE) filters.add("f.cluster IN (SELECT cluster FROM saved)")
    if (query.filter == Filter.LATER) filters.add("s.later=1")
    if (query.availableOnly) filters.add("c.unavailable=0")
    val identity = if (query.originalMessages) "c.id" else "f.cluster"
    return rows("""
        WITH calendar(day,start,finish) AS (VALUES $ranges)
        SELECT day,COUNT(DISTINCT $identity),COUNT(DISTINCT CASE WHEN COALESCE(s.watched,0)=0 THEN $identity END)
        FROM calendar CROSS JOIN clips c INDEXED BY clips_date
        JOIN files f ON f.id=c.file LEFT JOIN shared s ON s.cluster=f.cluster
        WHERE c.sent>=calendar.start AND c.sent<calendar.finish AND ${filters.joinToString(" AND ")}
        GROUP BY calendar.day
    """, *args.toTypedArray()) { getInt(0) to DayCount(getInt(1), getInt(2)) }.toMap()
}

internal fun Sql.selectCards(query: Browse, cursor: PageKey?, count: Int): CardPage {
    val args = mutableListOf<Any?>()
    val predicates = mutableListOf<String>()
    val history = query.filter == Filter.HISTORY
    if (!history) predicates.add("c.active=1")
    if (query.dialogs.isNotEmpty()) {
        predicates.add("c.dialog IN (" + query.dialogs.joinToString { "?" } + ")")
        args.addAll(query.dialogs)
    }
    if (query.availableOnly) predicates.add("c.unavailable=0")
    if (query.since != 0L || query.until != Long.MAX_VALUE) {
        predicates.add("c.sent>=? AND c.sent<?")
        args.add(query.since)
        args.add(query.until)
    }
    if (query.minDuration != 0L || query.maxDuration != Long.MAX_VALUE) {
        predicates.add("c.duration BETWEEN ? AND ?")
        args.add(query.minDuration)
        args.add(query.maxDuration)
    }
    for (term in query.text.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }.take(20)) {
        predicates.add("instr(c.haystack,?)>0")
        args.add(term)
    }
    val sourceConditions = predicates.joinToString(" AND ")
    val sourceArgs = args.toList()
    if (query.tag.isNotBlank()) {
        predicates.add("instr(','||s.tags||',',?)>0")
        args.add("," + query.tag.trim() + ",")
    }
    if (query.listId.isNotBlank()) {
        predicates.add("f.cluster IN (SELECT cluster FROM saved WHERE list=?)")
        args.add(query.listId)
    }
    predicates.add(when (query.filter) {
        Filter.FRESH -> "COALESCE(s.watched,0)=0"
        Filter.SEEN -> "s.watched=1"
        Filter.FAVORITE -> "f.cluster IN (SELECT cluster FROM saved)"
        Filter.LATER -> "s.later=1"
        Filter.SKIPPED -> "s.disliked=1"
        Filter.HISTORY -> "s.played>0"
        Filter.RESUME -> "p.position>0 AND p.completed=0 AND s.disliked=0"
        Filter.ALL -> "1"
    })
    val time = if (history || query.filter == Filter.RESUME) "s.played" else "c.sent"
    val direction = if (query.oldest) "ASC" else "DESC"
    val comparator = if (query.oldest) ">" else "<"
    val aggregate = if (query.oldest) "MIN" else "MAX"
    val byPlayback = history || query.filter == Filter.RESUME
    val groupPlayback = byPlayback && !query.originalMessages
    if (!byPlayback && !query.originalMessages) {
        // Scan the ordered date index only until the requested page is full.
        // A later page must still check competing origins outside its own cursor.
        val better = if (query.oldest) "<" else ">"
        predicates.add("""NOT EXISTS (
            SELECT 1 FROM files alt JOIN clips other ON other.file=alt.id
            WHERE alt.cluster=f.cluster AND ${sourceConditions.replace("c.", "other.")}
              AND (other.sent,other.id) $better (c.sent,c.id)
        )""")
        args.addAll(sourceArgs)
    }
    val winner = if (!groupPlayback) {
        "SELECT c.id,$time AS stamp"
    } else {
        // One max/min aggregate with a unique key picks a stable matching representative in SQLite.
        "SELECT c.id,$time AS stamp,$aggregate(printf('%020lld',$time)||c.id) AS chosen"
    }
    val after = if (cursor != null) {
        args.add(cursor.sortValue)
        args.add(cursor.id)
        "WHERE (stamp,id) $comparator (?,?)"
    } else ""
    args.add(count + 1)
    val groupBy = if (groupPlayback) "GROUP BY f.cluster" else ""
    val resumeJoin = if (query.filter == Filter.RESUME) "JOIN state p ON p.file=c.file" else ""
    val sql = """
        WITH matches AS (
            $winner FROM clips c JOIN files f ON f.id=c.file
            LEFT JOIN shared s ON s.cluster=f.cluster
            $resumeJoin
            WHERE ${predicates.joinToString(" AND ")} $groupBy
        ), window AS (
            SELECT id,stamp FROM matches $after ORDER BY stamp $direction,id $direction LIMIT ?
        )
        SELECT c.video,COALESCE(s.watched,0),COALESCE(s.disliked,0),f.cluster IN (SELECT cluster FROM saved),
            COALESCE(s.later,0),COALESCE(p.position,0),COALESCE(p.completed,0),
            (SELECT COUNT(*) FROM files m JOIN clips x ON m.id=x.file WHERE m.cluster=f.cluster AND x.active=1),
            COALESCE(s.tags,''),f.cluster,w.stamp,
            (c.active=1 AND c.unavailable=0 AND (COALESCE(a.url,'')<>'' OR
                (json_extract(c.video,'$.account') LIKE 'bot:%' AND json_extract(c.video,'$.mediaId')<>'')))
        FROM window w JOIN clips c ON c.id=w.id JOIN files f ON f.id=c.file
        LEFT JOIN shared s ON s.cluster=f.cluster LEFT JOIN state p ON p.file=c.file
        LEFT JOIN addresses a ON a.id=c.id ORDER BY w.stamp $direction,w.id $direction
    """
    val results = rows(sql, *args.toTypedArray()) {
        val video = format.decodeFromString<Video>(getText(0))
        Card(video, getBoolean(1), getBoolean(2), getBoolean(3), getBoolean(4), getLong(5),
            getBoolean(6), getInt(7), getText(8), getText(9), getBoolean(11)) to PageKey(getLong(10), video.rowId)
    }
    return CardPage(results.take(count).map { it.first }, if (results.size > count) results[count - 1].second else null)
}
