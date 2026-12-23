package tato

import kotlinx.serialization.decodeFromString

private data class LoggedEvent(val id: String, val device: String, val event: Event)

internal const val REPLAY_ORDER = "ORDER BY seq IS NULL,seq,local_id"

internal fun Sql.refreshFile(file: String) {
    val events = rows(
        "SELECT id,device,data FROM log WHERE type='event' AND entity=? $REPLAY_ORDER", file
    ) { LoggedEvent(getText(0), getText(1), format.decodeFromString(getText(2))) }

    val undone = events.filter { it.event.action == Action.UNDO_DISLIKE }.mapTo(hashSetOf()) { it.event.text }
    var epoch = ""
    var watched = false
    var disliked = false
    val favoriteLists = mutableSetOf<String>()
    var later = false
    var position = 0L
    var completed = false
    var played = 0L
    var tags = ""
    val elapsedBySession = mutableMapOf<Pair<String, String>, Long>()
    val deviceTotals = mutableMapOf<String, Long>()
    var activeSession = ""

    exec("DELETE FROM conflicts WHERE file=?", file)
    for ((id, device, event) in events) {
        when (event.action) {
            Action.FAVORITE -> {
                val list = event.text.ifBlank { DEFAULT_LIST }
                if (event.value) favoriteLists.add(list) else favoriteLists.remove(list)
            }
            Action.LATER -> later = event.value
            Action.TAGS -> tags = event.text
            Action.RESET -> {
                if (event.value) exec("DELETE FROM conflicts WHERE file=?", file)
                if (event.epoch != epoch) {
                    exec("INSERT OR IGNORE INTO conflicts VALUES(?,?,?)", id, file, "另一台设备也重置了观看记录")
                    continue
                }
                epoch = id
                watched = false
                disliked = false
                position = 0
                completed = false
                activeSession = ""
                deviceTotals.clear()
                elapsedBySession.clear()
            }
            Action.DISLIKE -> if (event.epoch == epoch && id !in undone) {
                watched = true
                disliked = true
                played = event.time
            }
            Action.WATCH -> if (event.epoch == epoch) {
                watched = true
                played = event.time
            }
            Action.PROGRESS -> {
                if (event.epoch != epoch) continue
                val session = device to event.session
                val last = elapsedBySession[session]
                if (last == null) activeSession = event.session
                if (last != null && last > event.elapsed) continue
                elapsedBySession[session] = event.elapsed
                val total = deviceTotals.getOrDefault(device, 0) + event.elapsed - (last ?: 0)
                deviceTotals[device] = total
                if (event.value || (event.threshold > 0 && total >= event.threshold)) watched = true
                if (activeSession == event.session) {
                    played = event.time
                    position = event.position
                    completed = event.completed
                }
            }
            Action.UNDO_DISLIKE, Action.MERGE, Action.SEPARATE -> Unit
        }
    }
    exec("DELETE FROM saves WHERE file=?", file)
    for (list in favoriteLists) exec("INSERT INTO saves VALUES(?,?)", file, list)
    if (favoriteLists.isNotEmpty() && DEFAULT_LIST !in favoriteLists) recoverOrphan(file)
    exec(
        "INSERT OR REPLACE INTO state VALUES(?,?,?,?,?,?,?,?,?,?)",
        file, epoch, watched, disliked, DEFAULT_LIST in favoriteLists, later, position, completed, played, tags
    )
    refreshCluster(clusterOf(file))
}

// A second device can save into a list without knowing it was deleted. Rebuild the
// fallback from the ordered log, including a later explicit removal from Default.
// A derived membership must not enqueue a new operation on every receiving device.
private fun Sql.recoverOrphan(file: String) {
    if (number("""SELECT EXISTS(SELECT 1 FROM saves s JOIN lists l ON s.list=l.id
        WHERE s.file=? AND l.deleted=0)""", file) == 1L) return
    val keep = number(
        """SELECT CASE WHEN type='list' THEN 1 ELSE json_extract(data,'$.value') END FROM log
           WHERE (type='event' AND entity=? AND json_extract(data,'$.action')='FAVORITE')
              OR (type='list' AND entity IN (SELECT list FROM saves WHERE file=?)
                  AND json_extract(data,'$.deleted')=1)
           ORDER BY seq IS NULL DESC,seq DESC,local_id DESC LIMIT 1""", file, file
    )
    if (keep == 1L) exec("INSERT INTO saves VALUES(?,?)", file, DEFAULT_LIST)
}

internal fun Sql.reconcileDeletedList(id: String) {
    val affected = rows("SELECT file FROM saves WHERE list=?", id) { getText(0) }
    for (file in affected) {
        // Explicit default memberships come from the event log. Only recompute
        // fallbacks, which may change when a pending delete receives its sequence.
        if (number("SELECT favorite FROM state WHERE file=?", file) != 0L) continue
        exec("DELETE FROM saves WHERE file=? AND list=?", file, DEFAULT_LIST)
        recoverOrphan(file)
    }
}

internal fun Sql.clusterOf(file: String): String =
    string("SELECT cluster FROM files WHERE id=?", file) ?: file

internal fun Sql.members(file: String): List<String> =
    rows("SELECT id FROM files WHERE cluster=? ORDER BY id", clusterOf(file)) { getText(0) }.ifEmpty { listOf(file) }

internal fun Sql.refreshCluster(cluster: String) {
    exec(
        """INSERT OR REPLACE INTO shared
           SELECT f.cluster,MAX(watched),MAX(disliked),MAX(favorite),MAX(later),MAX(played),
                  COALESCE(GROUP_CONCAT(DISTINCT NULLIF(tags,'')),'')
           FROM files f JOIN state s ON f.id=s.file WHERE f.cluster=? GROUP BY f.cluster""", cluster
    )
}

internal fun Sql.refreshRelations() {
    exec("DELETE FROM relations")
    val events = rows("SELECT data FROM log WHERE type='link' $REPLAY_ORDER") {
        format.decodeFromString<Event>(getText(0))
    }
    for (event in events) {
        val left = minOf(event.file, event.text)
        val right = maxOf(event.file, event.text)
        exec(
            "INSERT OR REPLACE INTO relations VALUES(?,?,?,?)",
            left, right, event.action == Action.MERGE, event.origin
        )
    }
    // Recompute only explicitly related nodes. A negative edge blocks a transitive merge.
    val connected = mutableMapOf<String, MutableSet<String>>()
    val denied = mutableSetOf<Pair<String, String>>()
    val links = rows("SELECT first,second,linked FROM relations ORDER BY first,second") {
        Triple(getText(0), getText(1), getInt(2) == 1)
    }
    for ((left, right, linked) in links) {
        if (!linked) denied.add(left to right)
        connected.putIfAbsent(left, mutableSetOf(left))
        connected.putIfAbsent(right, mutableSetOf(right))
    }
    for ((left, right, linked) in links) {
        if (!linked) continue
        val a = connected.getValue(left)
        val b = connected.getValue(right)
        if (a === b || a.any { x -> b.any { y -> (minOf(x, y) to maxOf(x, y)) in denied } }) continue
        a.addAll(b)
        b.forEach { connected[it] = a }
    }
    val groups = mutableSetOf<String>()
    for ((file, group) in connected) {
        val cluster = group.min()
        exec("UPDATE files SET cluster=? WHERE id=?", cluster, file)
        groups.add(cluster)
    }
    for (group in groups) refreshCluster(group)
}
