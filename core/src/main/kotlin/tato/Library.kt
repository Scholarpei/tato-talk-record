package tato

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.time.YearMonth
import java.time.ZoneId

class Library(private val path: String) : AutoCloseable {
    internal val db = Sql(path)
    internal val syncLock = Any()
    val device: String = db.setting("device") ?: newId().also { db.save("device", it) }

    @Synchronized
    fun setting(name: String): String? = db.setting("pref:$name")

    @Synchronized
    fun set(name: String, value: String) = db.save("pref:$name", value)

    @Synchronized
    fun rememberView(query: Browse, anchor: PageKey?) = db.transaction {
        db.save("last_view", format.encodeToString(query))
        val key = "anchor:" + digest(format.encodeToString(query))
        if (anchor == null) db.exec("DELETE FROM settings WHERE key=?", key)
        else db.save(key, format.encodeToString(anchor))
    }

    @Synchronized
    fun lastView(): Browse = db.setting("last_view")?.let {
        runCatching { format.decodeFromString<Browse>(it) }.getOrNull()
    } ?: Browse()

    @Synchronized
    fun savedAnchor(query: Browse): PageKey? = db.setting("anchor:" + digest(format.encodeToString(query)))?.let {
        runCatching { format.decodeFromString<PageKey>(it) }.getOrNull()
    }

    @Synchronized
    fun cursor() = db.setting("cursor")?.toLong() ?: 0L

    @Synchronized
    fun generation() = db.setting("generation").orEmpty()

    @Synchronized
    internal fun verifyBaseline(items: List<Confirmed>) {
        for ((sequence, change) in items) {
            check(db.number(
                "SELECT COUNT(*) FROM log WHERE seq=? AND id=? AND data=? AND type=? AND device=? AND serial=?",
                sequence, change.id, change.data, change.type, change.device, change.serial
            ) == 1L) { "本机和恢复点的历史存在冲突" }
        }
    }

    @Synchronized
    internal fun adoptRestore(pair: Pairing, verified: Long) {
        check(generation().isNotBlank() && generation() == pair.restoredFrom)
        check(verified == minOf(cursor(), pair.restoredHead))
        if (path != ":memory:") db.exec("VACUUM INTO ?", path + ".before-restore-" + newId())
        db.transaction {
            db.exec("UPDATE log SET seq=NULL WHERE seq>?", verified)
            db.save("cursor", verified.toString())
            db.save("generation", pair.generation)
        }
    }

    @Synchronized
    fun backlog() = db.number("SELECT COUNT(*) FROM log WHERE seq IS NULL")

    @Synchronized
    fun pending(limit: Int = 64): List<Change> = db.rows(
        "SELECT id,device,serial,known,type,data FROM log WHERE seq IS NULL ORDER BY local_id LIMIT ?", limit
    ) { Change(getText(0), getText(1), getLong(2), getLong(3), getText(4), getText(5)) }

    @Synchronized
    internal fun sealed(change: Change, cipher: LibraryCipher): Envelope {
        // Keep the very same authenticated ciphertext for retries after an interrupted upload.
        val key = "sealed:" + change.id
        db.setting(key)?.let { return format.decodeFromString(it) }
        return cipher.seal(change).also { db.save(key, format.encodeToString(it)) }
    }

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
        var bytes = 0
        val batch = mutableListOf<Video>()
        for (item in updated) {
            val length = format.encodeToString(item).toByteArray().size
            require(length <= 1_000_000) { "条目超出同步限制" }
            if (batch.size >= 64 || bytes + length > 1_000_000) {
                add("catalog", format.encodeToString(batch))
                batch.clear()
                bytes = 0
            }
            batch.add(item)
            bytes += length
        }
        if (batch.isNotEmpty()) add("catalog", format.encodeToString(batch))
        if (page != null) {
            db.exec("INSERT OR REPLACE INTO progress VALUES(?,?,?)", scope, page.next.orEmpty(), page.complete)
        }
        updated.size
    }

    @Synchronized
    fun boundary(scope: String) = db.rows("SELECT boundary,finished FROM progress WHERE scope=?", scope) {
        getText(0) to getBoolean(1)
    }.firstOrNull()

    @Synchronized
    fun deviceMessage(address: String): String {
        val existing = db.string(
            """SELECT json_extract(c.video,'$.message') FROM addresses a JOIN clips c ON c.id=a.id
               WHERE a.url=? AND c.active=1 AND json_extract(c.video,'$.account')='share'
               AND json_extract(c.video,'$.chat')='device' LIMIT 1""", address
        )
        return existing ?: digest(device, address)
    }

    private fun applyVideo(v: Video): Boolean {
        val raw = format.encodeToString(v)
        val current = db.string("SELECT video FROM clips WHERE origin=? AND active=1", v.origin)
        if (current == raw) return false
        var active = true
        if (current != null) {
            val old = format.decodeFromString<Video>(current)
            active = old.edited < v.edited || old.edited == v.edited && old.version <= v.version
            // A same-version stale page cannot resurrect a tombstone. Tie-break same-second edits.
            if (old.edited == v.edited && old.version == v.version) {
                if (old.unavailable && !v.unavailable) return false
                if (old.unavailable == v.unavailable && raw <= current) active = false
            }
            if (active) {
                db.exec("UPDATE clips SET active=0 WHERE origin=? AND active=1", v.origin)
            } else {
                // An older attachment can arrive after its replacement on an overlapping page.
                if (v.account != "tato" || v.unavailable || old.fileId == v.fileId ||
                    db.number("SELECT 1 FROM clips WHERE id=?", v.rowId) != 0L) return false
            }
        }
        if (active) db.exec(
            """INSERT INTO dialogs VALUES(?,?,?) ON CONFLICT(id) DO UPDATE
               SET title=excluded.title, updated=excluded.updated WHERE excluded.updated>=updated""",
            v.dialogId, v.chatName, v.edited
        )
        db.exec("INSERT OR IGNORE INTO files VALUES(?,?)", v.fileId, v.fileId)
        val text = listOf(v.caption, v.fileName, v.chatName, v.sender).joinToString(" ").lowercase()
        db.exec(
            "INSERT OR REPLACE INTO clips VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
            v.rowId, v.origin, v.fileId, v.dialogId, v.sent, v.edited, v.version,
            v.duration, v.size, v.unavailable, active, text, raw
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
    fun activeTato(chat: String): List<Video> = db.rows(
        """SELECT video FROM clips WHERE active=1 AND unavailable=0
           AND json_extract(video,'$.account')='tato' AND json_extract(video,'$.chat')=?""",
        chat
    ) { format.decodeFromString(getText(0)) }

    @Synchronized
    fun retire(videos: Collection<Video>): Int =
        ingest(videos.map { Item(it.copy(unavailable = true)) })

    @Synchronized
    fun page(query: Browse = Browse(), key: PageKey? = null, count: Int = 80) =
        db.selectCards(query, key, count.coerceIn(1, 500))

    @Synchronized
    fun calendar(query: Browse, month: YearMonth, zone: ZoneId = ZoneId.systemDefault()): Map<Int, DayCount> =
        db.monthCounts(query, month, zone)

    @Synchronized
    fun currentEpoch(file: String) = db.string("SELECT epoch FROM state WHERE file=?", file).orEmpty()

    @Synchronized
    fun watched(file: String): Boolean =
        db.number("SELECT watched FROM shared WHERE cluster=?", db.clusterOf(file)) == 1L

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
    fun lists(): List<FavoriteList> = db.rows(
        """SELECT l.id,l.title,COUNT(DISTINCT s.cluster) FROM lists l LEFT JOIN saved s ON s.list=l.id
           WHERE l.deleted=0 GROUP BY l.id ORDER BY l.id='default' DESC,l.title COLLATE NOCASE,l.id"""
    ) { FavoriteList(getText(0), getText(1), count = getInt(2)) }

    @Synchronized
    fun favorites() = FavoriteOverview(lists(), db.number("SELECT COUNT(DISTINCT cluster) FROM saved").toInt())

    @Synchronized
    fun savedIn(file: String): Set<String> = db.rows(
        "SELECT DISTINCT list FROM saved WHERE cluster=?", db.clusterOf(file)
    ) { getText(0) }.toSet()

    private fun replayList(id: String) {
        require(id != DEFAULT_LIST && id.isNotBlank())
        val changes = db.rows("SELECT data FROM log WHERE type='list' AND entity=? $REPLAY_ORDER", id) {
            format.decodeFromString<FavoriteList>(getText(0))
        }
        val latest = changes.last()
        val deleted = changes.any { it.deleted }
        db.exec("INSERT OR REPLACE INTO lists VALUES(?,?,?)", id, latest.title, deleted)
        if (deleted) db.reconcileDeletedList(id)
    }

    @Synchronized
    fun saveList(title: String, id: String? = null, include: Collection<String> = emptyList()): String = db.transaction {
        val name = title.trim()
        require(name.length in 1..50 && name.none(Char::isISOControl)) { "名称请填写 1 至 50 个字符" }
        val all = db.rows("SELECT id,title FROM lists WHERE deleted=0") { getText(0) to getText(1) }
        require(id == null || (id != DEFAULT_LIST && all.any { it.first == id })) { "收藏夹已被删除" }
        require(all.none { it.first != id && it.second.equals(name, ignoreCase = true) }) { "已有同名收藏夹" }
        val key = id ?: newId()
        add("list", format.encodeToString(FavoriteList(key, name)), key)
        replayList(key)
        if (include.isNotEmpty()) changeLists(include, mapOf(key to true))
        key
    }

    @Synchronized
    fun changeLists(files: Collection<String>, edits: Map<String, Boolean>) = db.transaction {
        val active = db.rows("SELECT id FROM lists WHERE deleted=0") { getText(0) }.toSet()
        require(active.containsAll(edits.keys)) { "收藏夹已被删除，请刷新" }
        val groups = files.mapTo(linkedSetOf(), db::clusterOf)
        val current = groups.associateWith(::savedIn)
        for ((listId, target) in edits) {
            val affected = groups.filter { (listId in current.getValue(it)) != target }
            if (affected.isNotEmpty()) act(affected, Action.FAVORITE, target, listId)
        }
        groups.associateWith(::savedIn)
    }

    @Synchronized
    fun deleteList(id: String) = db.transaction {
        require(id != DEFAULT_LIST) { "保留默认收藏夹" }
        val list = lists().find { it.id == id } ?: return@transaction
        val unique = db.rows(
            """SELECT DISTINCT cluster FROM saved WHERE list=?
               AND cluster NOT IN (SELECT cluster FROM saved WHERE list<>?)""", id, id
        ) { getText(0) }
        if (unique.isNotEmpty()) act(unique, Action.FAVORITE, true, DEFAULT_LIST)
        add("list", format.encodeToString(list.copy(deleted = true, count = 0)), id)
        replayList(id)
    }

    @Synchronized
    fun conflicts() = db.rows("SELECT id,file,description FROM conflicts") {
        Triple(getText(0), getText(1), getText(2))
    }

    @Synchronized
    fun candidates(limit: Int = 100) = db.candidates(limit)

    private fun applyFingerprint(fp: Fingerprint) {
        db.exec("INSERT OR REPLACE INTO fingerprints VALUES(?,?,?)", fp.file, fp.type, fp.value)
    }

    @Synchronized
    fun storeFingerprints(fingerprints: List<Fingerprint>) = db.transaction {
        for (fp in fingerprints) {
            if (db.string("SELECT value FROM fingerprints WHERE file=? AND type=?", fp.file, fp.type) == fp.value) continue
            applyFingerprint(fp)
            add("fingerprint", format.encodeToString(fp), fp.file)
            if (fp.type != "sha256") continue
            val matches = db.rows(
                """SELECT DISTINCT other.file FROM fingerprints other
                   JOIN clips a ON a.file=other.file JOIN clips b ON a.size=b.size AND b.file=?
                   WHERE other.type='sha256' AND other.value=? AND other.file<>? AND a.size>0
                     AND NOT EXISTS(SELECT 1 FROM relations WHERE first=min(other.file,?)
                         AND second=max(other.file,?) AND linked=0)""",
                fp.file, fp.value, fp.file, fp.file, fp.file
            ) { getText(0) }
            for (other in matches) if (db.clusterOf(other) != db.clusterOf(fp.file)) {
                relate(fp.file, other, true, "完整文件相同")
            }
        }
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
                "list" -> format.decodeFromString<FavoriteList>(change.data).id
                "fingerprint" -> format.decodeFromString<Fingerprint>(change.data).file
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
                db.exec("DELETE FROM settings WHERE key=?", "sealed:" + change.id)
            }
            when (change.type) {
                "catalog" -> if (existing == null) format.decodeFromString<List<Video>>(change.data).forEach(::applyVideo)
                "event" -> touched.add(entity)
                "link" -> regroup = true
                "folder" -> updateFolder(entity)
                "list" -> replayList(entity)
                "fingerprint" -> applyFingerprint(format.decodeFromString(change.data))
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
