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
    val filters = sourceFilters(query, args, includeDates = false)
    filters.addAll(stateFilters(query, args))
    val resumeJoin = if (query.filter == Filter.RESUME) "JOIN state p ON p.file=c.file" else ""
    val identity = if (query.originalMessages) "c.id" else "f.cluster"
    return rows("""
        WITH calendar(day,start,finish) AS (VALUES $ranges)
        SELECT day,COUNT(DISTINCT $identity),COUNT(DISTINCT CASE WHEN COALESCE(s.watched,0)=0 THEN $identity END)
        FROM calendar CROSS JOIN clips c INDEXED BY clips_date
        JOIN files f ON f.id=c.file LEFT JOIN shared s ON s.cluster=f.cluster
        $resumeJoin
        WHERE c.sent>=calendar.start AND c.sent<calendar.finish AND ${filters.joinToString(" AND ")}
        GROUP BY calendar.day
    """, *args.toTypedArray()) { getInt(0) to DayCount(getInt(1), getInt(2)) }.toMap()
}

private fun sourceFilters(query: Browse, args: MutableList<Any?>, includeDates: Boolean): MutableList<String> {
    val predicates = mutableListOf<String>()
    val saved = query.filter == Filter.FAVORITE || query.listId.isNotBlank()
    when {
        query.availableOnly -> predicates.add("c.active=1 AND c.unavailable=0")
        saved -> {
            // If the original message was edited to a different video, keep the old
            // favorite as unavailable until another active source for it appears.
            predicates.add("""c.active IN (0,1) AND (c.active=1 OR NOT EXISTS (
                SELECT 1 FROM clips live WHERE live.file=c.file AND live.active=1
            ))""")
        }
        query.filter != Filter.HISTORY -> predicates.add("c.active=1")
        else -> predicates.add("c.active IN (0,1)")
    }
    if (query.dialogs.isNotEmpty()) {
        predicates.add("c.dialog IN (" + query.dialogs.joinToString { "?" } + ")")
        args.addAll(query.dialogs)
    }
    if (includeDates && (query.since != 0L || query.until != Long.MAX_VALUE)) {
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
    return predicates
}

private fun stateFilters(query: Browse, args: MutableList<Any?>): List<String> {
    val predicates = mutableListOf<String>()
    if (query.tag.isNotBlank()) {
        predicates.add("instr(','||s.tags||',',?)>0")
        args.add("," + query.tag.trim() + ",")
    }
    if (query.listId.isNotBlank()) {
        predicates.add("f.cluster IN (SELECT cluster FROM saved WHERE list=?)")
        args.add(query.listId)
    } else if (query.filter == Filter.FAVORITE) {
        predicates.add("f.cluster IN (SELECT cluster FROM saved)")
    }
    when (query.watchFilter) {
        Filter.FRESH -> predicates.add("COALESCE(s.watched,0)=0")
        Filter.SEEN -> predicates.add("s.watched=1")
        else -> Unit
    }
    when (query.filter) {
        Filter.LATER -> predicates.add("s.later=1")
        Filter.SKIPPED -> predicates.add("s.disliked=1")
        Filter.HISTORY -> predicates.add("s.played>0")
        Filter.RESUME -> predicates.add("p.position>0 AND p.completed=0 AND s.disliked=0")
        else -> Unit
    }
    return predicates
}

internal fun Sql.selectCards(query: Browse, cursor: PageKey?, count: Int): CardPage {
    val args = mutableListOf<Any?>()
    val history = query.filter == Filter.HISTORY
    val predicates = sourceFilters(query, args, includeDates = true)
    val sourceConditions = predicates.joinToString(" AND ")
    val sourceArgs = args.toList()
    predicates.addAll(stateFilters(query, args))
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
        SELECT c.video,COALESCE(s.watched,0),COALESCE(s.disliked,0),
            (SELECT json_group_array(DISTINCT list) FROM saved WHERE cluster=f.cluster),
            COALESCE(s.later,0),COALESCE(p.position,0),COALESCE(p.completed,0),
            (SELECT COUNT(*) FROM files m JOIN clips x ON m.id=x.file WHERE m.cluster=f.cluster AND x.active=1),
            COALESCE(s.tags,''),f.cluster,w.stamp,
            (c.active=1 AND c.unavailable=0 AND (COALESCE(a.url,'')<>'' OR
                (json_extract(c.video,'$.account') LIKE 'bot:%' AND json_extract(c.video,'$.mediaId')<>''))),
            c.active
        FROM window w JOIN clips c ON c.id=w.id JOIN files f ON f.id=c.file
        LEFT JOIN shared s ON s.cluster=f.cluster LEFT JOIN state p ON p.file=c.file
        LEFT JOIN addresses a ON a.id=c.id ORDER BY w.stamp $direction,w.id $direction
    """
    val results = rows(sql, *args.toTypedArray()) {
        val original = format.decodeFromString<Video>(getText(0))
        val video = if (getBoolean(12)) original else original.copy(unavailable = true)
        val lists = getText(3)
        val listIds = if (lists == "[]") emptySet() else format.decodeFromString<Set<String>>(lists)
        Card(video, getBoolean(1), getBoolean(2), listIds, getBoolean(4), getLong(5),
            getBoolean(6), getInt(7), getText(8), getText(9), getBoolean(11)) to PageKey(getLong(10), video.rowId)
    }
    return CardPage(results.take(count).map { it.first }, if (results.size > count) results[count - 1].second else null)
}
