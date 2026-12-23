package tato

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

class Library(path: String) : AutoCloseable {
    internal val db = Sql(path)
    val device: String = db.setting("device") ?: newId().also { db.save("device", it) }

    @Synchronized
    fun setting(name: String): String? = db.setting("pref:$name")

    @Synchronized
    fun set(name: String, value: String) = db.save("pref:$name", value)

    @Synchronized
    fun cursor() = db.setting("cursor")?.toLong() ?: 0L

    @Synchronized
    fun generation() = db.setting("generation").orEmpty()

    @Synchronized
    fun backlog() = db.number("SELECT COUNT(*) FROM log WHERE seq IS NULL")

    @Synchronized
    fun pending(limit: Int = 64): List<Change> = db.rows(
        "SELECT id,device,serial,known,type,data FROM log WHERE seq IS NULL ORDER BY local_id LIMIT ?", limit
    ) { Change(getText(0), getText(1), getLong(2), getLong(3), getText(4), getText(5)) }

    private fun add(type: String, data: String, entity: String = ""): String {
        val serial = (db.setting("serial")?.toLong() ?: 0L) + 1
        db.save("serial", serial.toString())
        val change = Change(newId(), device, serial, cursor(), type, data)
        insertChange(change, entity, null)
        return change.id
    }

    private fun insertChange(change: Change, entity: String, seq: Long?) {
        db.exec(
            "INSERT INTO log(id,device,serial,known,type,entity,data,seq) VALUES(?,?,?,?,?,?,?,?)",
            change.id, change.device, change.serial, change.known, change.type, entity, change.data, seq
        )
    }

    @Synchronized
    fun ingest(items: List<Item>, scope: String = "", page: HistoryPage? = null): Int = db.transaction {
        val updated = mutableListOf<Video>()
        for (item in items) {
            val v = item.video
            if (applyVideo(v)) updated.add(v)
            if (item.url.isNotBlank() || item.poster.isNotBlank()) {
                db.exec("INSERT OR REPLACE INTO addresses VALUES(?,?,?)", v.rowId, item.url, item.poster)
            }
        }
        updated.chunked(64).forEach { add("catalog", format.encodeToString(it)) }
        if (page != null) {
            db.exec("INSERT OR REPLACE INTO progress VALUES(?,?,?)", scope, page.next.orEmpty(), page.complete)
        }
        updated.size
    }

    @Synchronized
    fun boundary(scope: String) = db.rows("SELECT boundary,finished FROM progress WHERE scope=?", scope) {
        getText(0) to getBoolean(1)
    }.firstOrNull()

    private fun applyVideo(v: Video): Boolean {
        val raw = format.encodeToString(v)
        val current = db.string("SELECT video FROM clips WHERE origin=? AND active=1", v.origin)
        if (current == raw) return false
        if (current != null) {
            val old = format.decodeFromString<Video>(current)
            if (old.edited > v.edited || old.edited == v.edited && old.version > v.version) return false
            // A same-version stale page cannot resurrect a tombstone. Tie-break same-second edits.
            if (old.edited == v.edited && old.version == v.version) {
                if (old.unavailable && !v.unavailable) return false
                if (old.unavailable == v.unavailable && raw <= current) return false
            }
            db.exec("UPDATE clips SET active=0 WHERE origin=? AND active=1", v.origin)
        }
        db.exec(
            """INSERT INTO dialogs VALUES(?,?,?) ON CONFLICT(id) DO UPDATE
               SET title=excluded.title, updated=excluded.updated WHERE excluded.updated>=updated""",
            v.dialogId, v.chatName, v.edited
        )
        db.exec("INSERT OR IGNORE INTO files VALUES(?,?)", v.fileId, v.fileId)
        val text = listOf(v.caption, v.fileName, v.chatName, v.sender).joinToString(" ").lowercase()
        db.exec(
            "INSERT OR REPLACE INTO clips VALUES(?,?,?,?,?,?,?,?,?,?,1,?,?)",
            v.rowId, v.origin, v.fileId, v.dialogId, v.sent, v.edited, v.version,
            v.duration, v.size, v.unavailable, text, raw
        )
        return true
    }

    @Synchronized
    fun item(row: String) = db.rows(
        """SELECT c.video,COALESCE(a.url,''),COALESCE(a.poster,'') FROM clips c
           LEFT JOIN addresses a ON c.id=a.id WHERE c.id=?""", row
    ) { Item(format.decodeFromString(getText(0)), getText(1), getText(2)) }.firstOrNull()

    @Synchronized
    fun sources(file: String): List<Video> = db.rows(
        """SELECT c.video FROM clips c JOIN files f ON c.file=f.id WHERE f.cluster=? AND c.active=1
           ORDER BY c.unavailable,c.sent DESC,c.id""", db.clusterOf(file)
    ) { format.decodeFromString(getText(0)) }

    @Synchronized
    fun dialogs(): List<Dialog> = db.rows(
        """SELECT d.id,d.title,COUNT(*),SUM(CASE WHEN COALESCE(s.watched,0)=0 THEN 1 ELSE 0 END)
           FROM clips c JOIN dialogs d ON c.dialog=d.id JOIN files f ON f.id=c.file
           LEFT JOIN shared s ON s.cluster=f.cluster WHERE c.active=1 GROUP BY d.id ORDER BY MAX(c.sent) DESC"""
    ) { Dialog(getText(0), getText(1), getInt(2), getInt(3)) }

    @Synchronized
    fun page(query: Browse = Browse(), key: PageKey? = null, count: Int = 80) =
        db.selectCards(query, key, count.coerceIn(1, 500))

    @Synchronized
    fun currentEpoch(file: String) = db.string("SELECT epoch FROM state WHERE file=?", file).orEmpty()

    @Synchronized
    fun session(v: Video, threshold: Long = 5000) = WatchSession(v, currentEpoch(v.fileId), threshold)

    @Synchronized
    fun record(event: Event): String = db.transaction {
        require(event.action == Action.PROGRESS && event.session.isNotBlank())
        val id = add("event", format.encodeToString(event), event.file)
        db.refreshFile(event.file)
        id
    }

    @Synchronized
    fun act(
        files: Collection<String>, action: Action, value: Boolean = true, text: String = ""
    ): Map<String, String> = db.transaction {
        require(action !in setOf(Action.PROGRESS, Action.MERGE, Action.SEPARATE, Action.UNDO_DISLIKE))
        val targets = files.flatMap(db::members).distinct()
        targets.associateWith { file ->
            val event = Event(action, file, System.currentTimeMillis(), currentEpoch(file), value, text)
            val id = add("event", format.encodeToString(event), file)
            db.refreshFile(file)
            id
        }
    }

    @Synchronized
    fun undoDislike(changes: Map<String, String>) = db.transaction {
        for ((file, operation) in changes) {
            val event = Event(Action.UNDO_DISLIKE, file, System.currentTimeMillis(), text = operation)
            add("event", format.encodeToString(event), file)
            db.refreshFile(file)
        }
    }

    @Synchronized
    fun relate(first: String, second: String, same: Boolean, reason: String = "手动确认") = db.transaction {
        require(first != second)
        val action = if (same) Action.MERGE else Action.SEPARATE
        val event = Event(action, first, System.currentTimeMillis(), text = second, origin = reason)
        add("link", format.encodeToString(event), first)
        db.refreshRelations()
    }

    @Synchronized
    fun saveFolder(folder: Folder) = db.transaction {
        add("folder", format.encodeToString(folder), folder.id)
        updateFolder(folder.id)
    }

    private fun updateFolder(id: String) {
        val raw = db.string(
            """SELECT data FROM log WHERE type='folder' AND entity=?
               ORDER BY seq IS NULL DESC,seq DESC,local_id DESC LIMIT 1""", id
        ) ?: return
        val folder = format.decodeFromString<Folder>(raw)
        if (folder.deleted) db.exec("DELETE FROM folders WHERE id=?", id)
        else db.exec("INSERT OR REPLACE INTO folders VALUES(?,?)", id, raw)
    }

    @Synchronized
    fun folders() = db.rows("SELECT payload FROM folders ORDER BY id") {
        format.decodeFromString<Folder>(getText(0))
    }

    @Synchronized
    fun conflicts() = db.rows("SELECT id,file,description FROM conflicts") {
        Triple(getText(0), getText(1), getText(2))
    }

    /** A receipt never advances the pull cursor. Only contiguous server records may do so. */
    @Synchronized
    fun accept(generation: String, records: List<Confirmed>) = db.transaction {
        require(generation.isNotBlank())
        check(generation() in setOf("", generation)) { "服务器已恢复，请先对账本地备份" }
        var last = cursor()
        val touched = mutableSetOf<String>()
        var regroup = false
        for ((seq, change) in records) {
            if (seq <= last) {
                check(db.string("SELECT id FROM log WHERE seq=?", seq) == change.id) { "历史版本冲突" }
                continue
            }
            require(seq == last + 1 && change.schema == 1) { "增量缺页或格式过新" }
            val existing = db.string("SELECT data FROM log WHERE id=?", change.id)
            val entity = when (change.type) {
                "catalog" -> ""
                "event", "link" -> format.decodeFromString<Event>(change.data).file
                "folder" -> format.decodeFromString<Folder>(change.data).id
                else -> error("未知增量类型，请升级客户端")
            }
            if (existing == null) {
                insertChange(change, entity, seq)
            } else {
                check(existing == change.data && db.number(
                    "SELECT COUNT(*) FROM log WHERE id=? AND type=? AND device=? AND serial=? AND seq IS NULL",
                    change.id, change.type, change.device, change.serial
                ) == 1L) { "操作标识冲突" }
                db.exec("UPDATE log SET seq=? WHERE id=?", seq, change.id)
            }
            when (change.type) {
                "catalog" -> if (existing == null) format.decodeFromString<List<Video>>(change.data).forEach(::applyVideo)
                "event" -> touched.add(entity)
                "link" -> regroup = true
                "folder" -> updateFolder(entity)
            }
            last = seq
        }
        if (regroup) db.refreshRelations()
        touched.forEach(db::refreshFile)
        db.save("cursor", last.toString())
        db.save("generation", generation)
    }

    @Synchronized
    override fun close() = db.close()
}
