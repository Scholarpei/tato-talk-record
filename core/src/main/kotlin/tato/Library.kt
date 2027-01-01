package tato

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.io.File
import java.time.YearMonth
import java.time.ZoneId

class Library(private val path: String) : AutoCloseable {
    internal val db = Sql(path)
    internal val syncLock = Any()
    val traffic = TrafficMeter()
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
        runCatching { format.decodeFromString<Browse>(it) }.getOrNull()?.let { view ->
            if (view.originalMessages && view.dialogs.isNotEmpty()) view.copy(originalMessages = false, byDialog = true)
            else view
        }
    } ?: Browse()

    @Synchronized
    fun savedAnchor(query: Browse): PageKey? {
        fun lookup(view: Browse) = db.setting("anchor:" + digest(format.encodeToString(view)))
        val raw = lookup(query) ?: if (query.byDialog) lookup(query.copy(originalMessages = true, byDialog = false)) else null
        return raw?.let { runCatching { format.decodeFromString<PageKey>(it) }.getOrNull() }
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
        saveRestoreCopy()
        db.transaction {
            db.exec("UPDATE log SET seq=NULL WHERE seq>?", verified)
            db.save("cursor", verified.toString())
            db.save("generation", pair.generation)
        }
    }

    private fun saveRestoreCopy() {
        if (path == ":memory:") return
        db.exec("VACUUM INTO ?", path + ".before-restore-" + newId())
        val database = File(path)
        val parent = database.parentFile ?: return
        val prefix = database.name + ".before-restore-"
        val copies = parent.listFiles { file -> file.name.startsWith(prefix) }
            ?.sortedBy { it.lastModified() } ?: return
        copies.dropLast(2).forEach { it.delete() }
    }

    @Synchronized
    internal fun installSnapshot(snapshot: File, plan: SyncPlan) {
        plan.checkLocal(this)
        saveRestoreCopy()
        db.exec("ATTACH DATABASE ? AS incoming", snapshot.absolutePath)
        try {
            db.transaction {
                check(db.number("SELECT count(*) FROM incoming.log") == plan.head)
                // Preserve device settings and local media locators. Scan checkpoints refer to the old catalog.
                for (table in listOf("scan_tasks", "scan_offsets", "scan_coverage", "scan_review", "progress")) {
                    db.exec("DELETE FROM main.$table")
                }
                for (table in listOf("clips", "dialogs", "folders", "files", "relations", "state", "shared",
                    "log", "conflicts", "fingerprints", "quarantine", "lists", "saves", "identity_conflicts", "aliases")) {
                    val columns = db.rows("PRAGMA main.table_info($table)") { getText(1) }.joinToString(",")
                    db.exec("DELETE FROM main.$table")
                    db.exec("INSERT INTO main.$table($columns) SELECT $columns FROM incoming.$table")
                }
                db.exec("DELETE FROM main.clip_search")
                db.exec("INSERT INTO main.clip_search(rowid,terms) SELECT rowid,terms FROM incoming.clip_search")
                db.exec("DELETE FROM main.addresses WHERE id NOT IN (SELECT id FROM main.clips)")
                val projected = "key IN ('legacy_tato','scope_conflict','cursor','generation') OR key LIKE 'await-catalog:%'"
                db.exec("DELETE FROM main.settings WHERE $projected OR key LIKE 'sealed:%'")
                db.exec("INSERT INTO main.settings SELECT * FROM incoming.settings WHERE $projected")
                set("recoveryRequired", "0")
            }
        } finally {
            db.exec("DETACH DATABASE incoming")
        }
    }

    @Synchronized
    fun backlog() = db.number("SELECT COUNT(*) FROM log WHERE seq IS NULL")

    @Synchronized
    fun pending(limit: Int = 64, offset: Long = 0): List<Change> = db.rows(
        "SELECT id,device,serial,known,type,data FROM log WHERE seq IS NULL ORDER BY local_id LIMIT ? OFFSET ?", limit, offset
    ) { Change(getText(0), getText(1), getLong(2), getLong(3), getText(4), getText(5)) }

    @Synchronized
    internal fun uploadBatch(limit: Int, cipher: LibraryCipher) = db.transaction {
        val batch = mutableListOf<Pair<Change, Envelope>>()
        var bytes = 0
        for (change in pending(limit)) {
            val envelope = sealed(change, cipher)
            // Bound upload time on mobile links, allowing a single larger catalog operation.
            if (bytes > 0 && bytes + envelope.blob.length > 512 * 1024) break
            bytes += envelope.blob.length
            batch.add(change to envelope)
        }
        batch
    }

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
    fun beginTatoLogin() = db.transaction {
        db.save("pref:tatoFreshLogin", "1")
        db.save("pref:tatoSource", "1")
        db.save("visible_tato", "pending")
    }

    /** Called only for the still-authorized pre-upgrade session, or from its
     * authenticated sync operation. A fresh login cannot claim an old directory. */
    @Synchronized
    fun selectTatoAccount(account: String, upgrade: Boolean = false) = db.transaction {
        require(account.startsWith("tato:") && account.length > 5)
        if (upgrade && db.setting("legacy_tato") == null &&
            db.number("SELECT EXISTS(SELECT 1 FROM files WHERE account='tato')") == 1L) {
            if (bindLegacy(account)) add("scope", format.encodeToString(account))
        }
        if (db.setting("visible_tato") != account) {
            db.save("visible_tato", account)
            db.save("pref:tatoAccount", account)
        }
    }

    private fun scoped(video: Video): Video {
        if (video.account != "tato") return video
        val account = db.setting("legacy_tato") ?: return video
        val current = video.copy(account = account)
        for ((old, key) in listOf(video.fileId to current.fileId, video.dialogId to current.dialogId,
            video.rowId to current.rowId, video.origin to current.origin)) {
            db.exec("INSERT OR IGNORE INTO aliases VALUES(?,?)", old, key)
        }
        return current
    }

    private fun bindLegacy(account: String): Boolean {
        require(account.startsWith("tato:") && account.length > 5)
        val bound = db.setting("legacy_tato")
        if (bound != null && bound != account) {
            // Two devices can independently bind the pre-upgrade directory to
            // different accounts. Keep this device's binding and surface the
            // disagreement instead of aborting the whole sync transaction.
            db.save("scope_conflict", "当前绑定 $bound，已忽略其他设备的 $account")
            return false
        }
        if (bound == account) return true
        db.save("legacy_tato", account)
        val legacy = db.rows("""SELECT c.video FROM clips c JOIN files f ON c.file=f.id
            WHERE f.account='tato' ORDER BY c.active DESC,c.edited DESC,c.id""") {
            format.decodeFromString<Video>(getText(0))
        }
        val moved = mutableMapOf<String, String>()
        for (old in legacy) {
            val video = scoped(old)
            applyVideo(video)
            moved[old.fileId] = video.fileId
            db.exec("INSERT OR IGNORE INTO addresses SELECT ?,url,poster FROM addresses WHERE id=?", video.rowId, old.rowId)
            db.exec("DELETE FROM addresses WHERE id=?", old.rowId)
            db.exec("DELETE FROM clips WHERE id=?", old.rowId)
        }
        // entity is a local lookup index. Operation IDs, data, sequence numbers
        // and already sealed ciphertext must remain byte-for-byte retryable.
        for ((old, file) in moved) {
            for (type in listOf("event", "link", "fingerprint")) {
                db.exec("UPDATE log SET entity=? WHERE type=? AND entity=?", file, type, old)
            }
            db.exec("UPDATE OR IGNORE state SET file=? WHERE file=?", file, old)
            db.exec("DELETE FROM state WHERE file=?", old)
            db.exec("UPDATE OR IGNORE saves SET file=? WHERE file=?", file, old)
            db.exec("DELETE FROM saves WHERE file=?", old)
            db.exec("UPDATE OR IGNORE fingerprints SET file=? WHERE file=?", file, old)
            db.exec("DELETE FROM fingerprints WHERE file=?", old)
            db.exec("DELETE FROM shared WHERE cluster=?", old)
            db.exec("DELETE FROM conflicts WHERE file=?", old)
            db.exec("DELETE FROM files WHERE id=?", old)
            if (db.number("SELECT EXISTS(SELECT 1 FROM log WHERE type='event' AND entity=?)", file) != 0L) {
                db.refreshFile(file)
            } else db.refreshCluster(file)
            db.replayFingerprints(file)
        }
        for (dialog in legacy.map { it.dialogId }.distinct()) db.exec("DELETE FROM dialogs WHERE id=?", dialog)
        for (folder in folders()) updateFolder(folder.id)
        val view = lastView()
        val marker = savedAnchor(view)
        if (db.setting("last_view") != null) {
            rememberView(view.copy(dialogs = view.dialogs.mapTo(linkedSetOf(), db::canonical)),
                marker?.copy(id = db.canonical(marker.id)))
        }
        db.refreshRelations()
        return true
    }

    @Synchronized
    fun ingest(items: List<Item>, scope: String = "", page: HistoryPage? = null): Int = db.transaction {
        val updated = mutableListOf<Video>()
        for (item in items) {
            val v = scoped(item.video)
            applyVideo(v)?.let(updated::add)
            if (item.url.isNotBlank() || item.poster.isNotBlank()) {
                db.exec(
                    """INSERT INTO addresses(id,url,poster) VALUES(?,?,?)
                       ON CONFLICT(id) DO UPDATE SET
                         url=CASE WHEN excluded.url<>'' THEN excluded.url ELSE addresses.url END,
                         poster=CASE WHEN excluded.poster<>'' THEN excluded.poster ELSE addresses.poster END""",
                    v.rowId, item.url, item.poster
                )
            }
        }
        if (updated.isNotEmpty() && resumeCatalog()) db.refreshRelations()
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

    private fun applyVideo(incoming: Video): Video? {
        val current = db.string("SELECT video FROM clips WHERE origin=? AND active=1", incoming.origin)
        val old = current?.let { format.decodeFromString<Video>(it) }
        if (old == incoming) return null
        // A source may redact its fields on withdrawal. The last known
        // details also survive when the tombstone arrives before the metadata.
        val latest = if (old != null && old.fileId == incoming.fileId &&
            (incoming.unavailable || old.unavailable)) {
            val latest = if (old.edited > incoming.edited ||
                (old.edited == incoming.edited && old.unavailable && !incoming.unavailable)) old else incoming
            val prior = if (latest === old) incoming else old
            if (!latest.unavailable) latest else latest.copy(
                caption = latest.caption.ifBlank { prior.caption },
                fileName = latest.fileName.ifBlank { prior.fileName },
                sender = latest.sender.ifBlank { prior.sender },
                thumbId = latest.thumbId.ifBlank { prior.thumbId },
                post = latest.post.ifBlank { prior.post },
                width = latest.width.takeIf { it > 0 } ?: prior.width,
                height = latest.height.takeIf { it > 0 } ?: prior.height
            )
        } else incoming
        // Width and height do not participate in file identity. Keep dimensions
        // observed by the decoder when an older catalog page arrives with zeros.
        val v = if (old != null && old.fileId == latest.fileId) latest.copy(
            width = latest.width.takeIf { it > 0 } ?: old.width,
            height = latest.height.takeIf { it > 0 } ?: old.height
        ) else latest
        if (old == v) return null
        val raw = format.encodeToString(v)
        var active = true
        if (old != null) {
            active = compareValuesBy(v, old, Video::edited, Video::version, Video::referenceVersion) >= 0
            // A same-version stale page cannot resurrect a tombstone. Tie-break same-second edits.
            if (old.edited == v.edited && old.version == v.version && old.referenceVersion == v.referenceVersion) {
                if (old.unavailable && !v.unavailable) return null
                if (old.unavailable == v.unavailable && raw <= current) active = false
            }
            if (active) {
                db.exec("UPDATE clips SET active=0 WHERE origin=? AND active=1", v.origin)
            } else {
                // An older attachment can arrive after its replacement on an overlapping page.
                if (old.fileId == v.fileId ||
                    db.number("SELECT 1 FROM clips WHERE id=?", v.rowId) != 0L) return null
            }
        }
        if (active) db.exec(
            """INSERT INTO dialogs VALUES(?,?,?) ON CONFLICT(id) DO UPDATE
               SET title=excluded.title, updated=excluded.updated WHERE excluded.updated>=updated""",
            v.dialogId, v.chatName, v.edited
        )
        db.exec("""INSERT OR IGNORE INTO files(id,cluster,account,media_id,bytes,duration,encoding,playhead)
            VALUES(?,?,?,?,?,?,?,?)""", v.fileId, v.fileId, v.account, v.mediaId, v.size, v.duration, v.fileId, v.fileId)
        val text = listOf(v.caption, v.fileName, v.chatName, v.sender).joinToString(" ").lowercase()
        db.exec(
            "INSERT OR REPLACE INTO clips VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            v.rowId, v.origin, v.fileId, v.dialogId, v.sent, v.edited, v.version,
            v.duration, v.size, v.unavailable, active, text, raw, db.indexText(v.rowId, text)
        )
        return v
    }

    @Synchronized
    fun observeMedia(video: Video, width: Int, height: Int, duration: Long): Video? {
        if (width !in 1..100_000 || height !in 1..100_000) return null
        val current = db.string("SELECT video FROM clips WHERE id=? AND active=1", db.canonical(video.rowId))
            ?.let { format.decodeFromString<Video>(it) } ?: return null
        // Changing duration normally changes fileId because it is part of the
        // identity. Only retain a playback duration when the identity stays put.
        val observedDuration = duration.takeIf {
            it > 0 && current.copy(duration = it).fileId == current.fileId
        } ?: current.duration
        val next = current.copy(width = width, height = height, duration = observedDuration)
        if (next == current) return null
        val raw = format.encodeToString(next)
        db.transaction {
            db.exec("UPDATE clips SET video=?,duration=? WHERE id=?", raw, next.duration, next.rowId)
            if (next.duration != current.duration) {
                db.exec("UPDATE files SET duration=? WHERE id=?", next.duration, next.fileId)
            }
        }
        return next
    }

    private fun resumeCatalog(): Boolean {
        val deferred = db.rows("SELECT value FROM settings WHERE key GLOB 'await-catalog:*'") { getText(0) }
        var changed = false
        for (original in deferred) {
            val file = db.canonical(original)
            if (db.number("SELECT 1 FROM files WHERE id=?", file) == 0L) continue
            db.exec("DELETE FROM settings WHERE key=?", "await-catalog:$original")
            if (original != file) {
                db.exec("UPDATE log SET entity=? WHERE type IN ('event','link','fingerprint') AND entity=?", file, original)
            }
            if (db.number("SELECT 1 FROM log WHERE type='event' AND entity=? LIMIT 1", file) == 1L) {
                db.refreshFile(file)
            }
            db.replayFingerprints(file)
            changed = true
        }
        return changed
    }

    @Synchronized
    fun item(row: String) = db.rows(
        """SELECT c.video,COALESCE(a.url,''),COALESCE(a.poster,'') FROM clips c
           JOIN visible_files f ON f.id=c.file LEFT JOIN addresses a ON c.id=a.id WHERE c.id=?""", db.canonical(row)
    ) { Item(format.decodeFromString(getText(0)), getText(1), getText(2)) }.firstOrNull()

    @Synchronized
    fun sources(file: String): List<Video> = db.rows(
        """SELECT c.video FROM clips c JOIN visible_files f ON c.file=f.id WHERE f.cluster=? AND c.active=1
           ORDER BY c.unavailable,c.sent DESC,c.id""", db.clusterOf(file)
    ) { format.decodeFromString(getText(0)) }

    @Synchronized
    fun bindLegacyRanges(account: String, cache: RangeCache) {
        if (db.setting("legacy_tato") != account || db.setting("visible_tato") != account ||
            db.setting("range_scope") == account) return
        val complete = cache.renamePersonal { old ->
            db.string("""SELECT a.canonical FROM aliases a JOIN files f ON f.id=a.canonical
                         WHERE a.legacy=? AND f.account=?""", old, account)
        }
        if (complete) db.save("range_scope", account)
    }

    @Synchronized
    fun hasLegacyThumbnail(video: Video): Boolean {
        if (db.setting("legacy_tato") != video.account || video.referenceVersion != 0) return false
        val old = video.copy(account = "tato")
        return db.canonical(old.rowId) == video.rowId && db.number(
            """SELECT EXISTS(SELECT 1 FROM files f JOIN clips c ON c.file=f.id
               WHERE f.account=? AND f.media_id=? AND c.version=? AND c.size<>?)""",
            video.account, video.mediaId, video.version, video.size
        ) == 0L
    }

    @Synchronized
    fun fileSources(file: String, unavailable: Boolean = false): List<Video> = db.rows(
        """SELECT c.video FROM visible_files f CROSS JOIN clips c INDEXED BY file_order ON c.file=f.id
           WHERE f.encoding=? AND c.active=1 AND c.unavailable=? ORDER BY c.sent DESC,c.id""",
        db.encodingOf(file), unavailable
    ) { format.decodeFromString(getText(0)) }

    @Synchronized
    fun encodingOf(file: String) = db.encodingOf(file)

    @Synchronized
    fun hasSha(file: String) = !db.string(
        "SELECT value FROM fingerprints WHERE file=? AND type='sha256'", db.canonical(file)
    ).isNullOrEmpty()

    @Synchronized
    fun hasCenterFrames(file: String) = db.number(
        "SELECT 1 FROM fingerprints WHERE file=? AND type='frames-center-v1'", db.canonical(file)
    ) == 1L

    @Synchronized
    fun hasSample(file: String) = db.number(
        "SELECT 1 FROM fingerprints WHERE file=? AND type=? AND value<>''", db.canonical(file), SAMPLE
    ) == 1L

    @Synchronized
    fun mergedCountFor(file: String): Int = db.number(
        "SELECT COUNT(*) FROM files WHERE cluster=(SELECT cluster FROM files WHERE id=?)",
        db.canonical(file)
    ).toInt()

    /** Files that currently share a cluster; cheap enough to poll during a batch. */
    @Synchronized
    fun mergedFiles(): Int = db.number(
        "SELECT COALESCE(SUM(n),0) FROM (SELECT COUNT(*) AS n FROM files GROUP BY cluster HAVING COUNT(*)>1)"
    ).toInt()

    @Synchronized
    fun contentOf(file: String) = db.clusterOf(file)

    @Synchronized
    fun playhead(file: String): Pair<Long, Boolean> = db.rows(
        """SELECT s.position,s.completed FROM visible_files f JOIN state s ON s.file=f.playhead
           WHERE f.id=?""", db.canonical(file)
    ) { getLong(0) to getBoolean(1) }.firstOrNull() ?: (0L to false)

    @Synchronized
    fun dialogs(): List<Dialog> = db.rows(
        """SELECT d.id,d.title,COUNT(DISTINCT f.cluster),
                  COUNT(DISTINCT CASE WHEN COALESCE(s.watched,0)=0 THEN f.cluster END),COUNT(*),
                  COALESCE(MAX(c.sent),0)
           FROM clips c JOIN dialogs d ON c.dialog=d.id JOIN visible_files f ON f.id=c.file
           LEFT JOIN shared s ON s.cluster=f.cluster WHERE c.active=1 GROUP BY d.id ORDER BY MAX(c.sent) DESC"""
    ) { Dialog(getText(0), getText(1), getInt(2), getInt(3), getInt(4), getLong(5)) }

    @Synchronized
    fun speedTestVideos(account: String, minBytes: Long): List<Video> = db.rows(
        """SELECT c.video FROM clips c JOIN files f ON f.id=c.file
           WHERE f.account=? AND c.active=1 AND c.unavailable=0 AND c.size>=?
           AND f.media_id LIKE 'tato-doc-%' ORDER BY c.sent DESC LIMIT 5""",
        account, minBytes
    ) { format.decodeFromString(getText(0)) }

    @Synchronized
    fun activeTato(chat: String, account: String = "tato", limit: Int = -1): List<Video> = db.rows(
        """SELECT video FROM clips c JOIN visible_files f ON f.id=c.file
           WHERE c.active=1 AND c.unavailable=0 AND c.dialog=? ORDER BY c.sent DESC,c.id DESC LIMIT ?""",
        db.canonical(digest(account, chat)), limit
    ) { format.decodeFromString(getText(0)) }

    @Synchronized
    fun retire(videos: Collection<Video>): Int =
        ingest(videos.map { Item(it.copy(unavailable = true)) })

    @Synchronized
    fun page(query: Browse = Browse(), key: PageKey? = null, count: Int = 80) =
        db.selectCards(query, key, count.coerceIn(1, 500))

    @Synchronized
    fun card(row: String): Card? =
        db.selectCards(Browse(originalMessages = true), null, 1, db.canonical(row)).items.singleOrNull()

    @Synchronized
    fun calendar(query: Browse, month: YearMonth, zone: ZoneId = ZoneId.systemDefault()): Map<Int, DayCount> =
        db.monthCounts(query, month, zone)

    @Synchronized
    fun currentEpoch(file: String) = db.string("SELECT epoch FROM state WHERE file=?", db.canonical(file)).orEmpty()

    @Synchronized
    fun watched(file: String): Boolean =
        db.number("SELECT watched FROM shared WHERE cluster=?", db.clusterOf(file)) == 1L

    @Synchronized
    fun session(v: Video, threshold: Long = 5000) = WatchSession(v, currentEpoch(v.fileId), threshold)

    @Synchronized
    fun record(event: Event): String = db.transaction {
        require(event.action == Action.PROGRESS && event.session.isNotBlank())
        val file = db.canonical(event.file)
        val id = add("event", format.encodeToString(event), file)
        db.refreshFile(file)
        id
    }

    @Synchronized
    fun act(
        files: Collection<String>, action: Action, value: Boolean = true, text: String = "",
        origins: Map<String, String> = emptyMap()
    ): Map<String, String> = db.transaction {
        require(action !in setOf(Action.PROGRESS, Action.MERGE, Action.SEPARATE, Action.UNDO_DISLIKE))
        val targets = files.distinctBy(db::clusterOf).flatMap(db::members)
        writeActions(targets, action, value, origins) { text }
    }

    private fun writeActions(
        targets: Collection<String>, action: Action, value: Boolean, origins: Map<String, String>,
        text: (String) -> String
    ): Map<String, String> {
        val batch = newId()
        val time = System.currentTimeMillis()
        val ids = targets.associateWith { file ->
            val event = Event(action, file, time, currentEpoch(file), value, text(file),
                origin = origins[file] ?: representative(file)?.rowId.orEmpty(), batch = batch)
            val id = add("event", format.encodeToString(event), file)
            id
        }
        targets.forEach(db::refreshFile)
        return ids
    }

    // Called inside the tag edit transaction. Preserve each member's other tags across splits.
    internal fun writeTags(changes: Map<String, String>, origins: Map<String, String>) {
        writeActions(changes.keys, Action.TAGS, true, origins, changes::getValue)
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
    fun relate(
        first: String,
        second: String,
        same: Boolean,
        reason: String = "手动确认",
        kind: RelationKind = RelationKind.CONTENT,
        evidenceRows: List<String> = emptyList()
    ) = db.transaction {
        val a = db.canonical(first)
        val b = db.canonical(second)
        require(a != b)
        val account = db.string("SELECT account FROM files WHERE id=?", a)
        require(account != null && account == db.string("SELECT account FROM files WHERE id=?", b)) {
            "合并仅限同一账号下的文件"
        }
        if (same && kind == RelationKind.FILE) {
            require(db.number("""SELECT EXISTS(SELECT 1 FROM fingerprints p JOIN fingerprints q ON q.value=p.value
                JOIN files f ON f.id=p.file JOIN files g ON g.id=q.file
                WHERE p.type='sha256' AND q.type=p.type AND length(p.value)=64
                AND p.file=? AND q.file=? AND f.bytes>0 AND f.bytes=g.bytes)""", a, b) == 1L) {
                "请先核对两份完整文件"
            }
        }
        val action = if (same) Action.MERGE else Action.SEPARATE
        val rows = evidenceRows.ifEmpty {
            listOfNotNull(representative(a)?.rowId, representative(b)?.rowId)
        }
        val event = Event(action, a, System.currentTimeMillis(), text = b, origin = reason,
            relation = kind, algorithm = "manual-v2", evidenceRows = rows)
        add("link", format.encodeToString(event), a)
        db.refreshRelations()
    }

    private fun representative(file: String): Video? = db.string(
        "SELECT video FROM clips WHERE file=? ORDER BY active DESC,sent DESC,id DESC LIMIT 1", file
    )?.let { format.decodeFromString(it) }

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
        else db.exec("INSERT OR REPLACE INTO folders VALUES(?,?)", id,
            format.encodeToString(folder.copy(dialogs = folder.dialogs.mapTo(linkedSetOf(), db::canonical))))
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
    fun changeLists(
        files: Collection<String>, edits: Map<String, Boolean>, origins: Map<String, String> = emptyMap()
    ) = db.transaction {
        val active = db.rows("SELECT id FROM lists WHERE deleted=0") { getText(0) }.toSet()
        require(active.containsAll(edits.keys)) { "收藏夹已被删除，请刷新" }
        val groups = files.mapTo(linkedSetOf(), db::clusterOf)
        val current = groups.associateWith(::savedIn)
        for ((listId, target) in edits) {
            val affected = groups.filter { (listId in current.getValue(it)) != target }
            if (affected.isNotEmpty()) act(affected, Action.FAVORITE, target, listId, origins)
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
    fun identityConflicts(): List<IdentityConflict> = db.rows(
        """SELECT i.id,i.first,i.second,i.description,i.operation,i.blocked_by
           FROM identity_conflicts i JOIN visible_files f ON f.id=i.first ORDER BY i.id"""
    ) { IdentityConflict(getText(0), getText(1), getText(2), getText(3), getText(4), getText(5)) }

    @Synchronized
    fun relationEvidence(): List<RelationEvidence> = db.relations()

    @Synchronized
    fun candidates(limit: Int = 100, rejected: Boolean = false) = db.candidates(limit, rejected)

    /** Per-dialog file flags for the active dedup panel. Every CTE is a single
     * index pass; the pairwise checks only run for files that could be pending. */
    private fun dedupFlags(one: Boolean): String = """
        WITH active AS MATERIALIZED (
            SELECT c.dialog,c.file,MAX(c.sent) AS sent,
                   MAX(CASE WHEN c.unavailable=0 THEN 1 ELSE 0 END) AS readable
            FROM clips c
            JOIN visible_files vf ON vf.id=c.file
            WHERE c.active=1 ${if (one) "AND c.dialog=?" else ""}
            GROUP BY c.dialog,c.file
        ), proofs AS MATERIALIZED (
            SELECT file,
                   MAX(CASE WHEN type='$SAMPLE' THEN 1 ELSE 0 END) AS v3,
                   MAX(CASE WHEN type='sha256' THEN 1 ELSE 0 END) AS sha,
                   MAX(CASE WHEN type IN ('sha256','$SAMPLE') THEN 1 ELSE 0 END) AS comparable,
                   MAX(observed) AS observed
            FROM fingerprints GROUP BY file
        ), ${if (one) """scope_clusters AS MATERIALIZED (
            SELECT DISTINCT f2.cluster AS cluster FROM active b CROSS JOIN files f2 ON f2.id=b.file
        ), scope_sizes AS MATERIALIZED (
            SELECT DISTINCT f2.account AS account,f2.bytes AS bytes
            FROM active b CROSS JOIN files f2 ON f2.id=b.file WHERE f2.bytes>0
        ), """ else ""}clusters AS MATERIALIZED (
            SELECT fl.cluster AS cluster,COUNT(*) AS members,COALESCE(MAX(p.v3),0) AS v3
            FROM ${if (one) "scope_clusters s CROSS JOIN files fl INDEXED BY cluster_members ON fl.cluster=s.cluster" else "files fl"}
            LEFT JOIN proofs p ON p.file=fl.id
            GROUP BY fl.cluster
        ), sizes AS MATERIALIZED (
            SELECT fl.account AS account,fl.bytes AS bytes,COUNT(DISTINCT fl.cluster) AS clusters
            FROM ${if (one) "scope_sizes s CROSS JOIN files fl INDEXED BY file_size ON fl.account=s.account AND fl.bytes=s.bytes" else "files fl"}
            JOIN visible_files v ON v.id=fl.id
            WHERE fl.bytes>0 AND EXISTS(SELECT 1 FROM clips pc INDEXED BY file_order
                WHERE pc.file=fl.id AND pc.active=1 AND pc.unavailable=0)
            GROUP BY fl.account,fl.bytes
        ), flags AS MATERIALIZED (
            SELECT b.dialog,b.file,b.sent,b.readable,fl.bytes,fl.cluster,fl.account,
                   COALESCE(p.v3,0) AS has_v3,
                   cl.v3 AS cluster_v3,
                   COALESCE(p.sha,0) AS has_sha,
                   cl.members AS cluster_size,
                   EXISTS(SELECT 1 FROM relations r
                          WHERE (r.first=b.file OR r.second=b.file) AND r.linked=1) AS linked,
                   sz.clusters>1 AS same_size,
                   CASE WHEN b.readable=1 AND fl.bytes>0 AND COALESCE(p.v3,0)=0 AND cl.v3=0
                             AND sz.clusters>1 THEN
                       CASE WHEN COALESCE(p.comparable,0)=0 AND NOT EXISTS(SELECT 1 FROM relations r
                                 WHERE r.first=b.file OR r.second=b.file) THEN 1
                       ELSE EXISTS(SELECT 1 FROM files b2 INDEXED BY file_size
                           JOIN visible_files v ON v.id=b2.id
                           WHERE b2.account=fl.account AND b2.bytes=fl.bytes AND b2.bytes>0
                             AND b2.cluster<>fl.cluster
                             AND NOT EXISTS(SELECT 1 FROM relations r
                                 WHERE (r.first=fl.id AND r.second=b2.id)
                                    OR (r.first=b2.id AND r.second=fl.id))
                             AND NOT EXISTS(SELECT 1 FROM fingerprints q JOIN fingerprints s ON s.type=q.type
                                 WHERE q.file=fl.id AND s.file=b2.id
                                   AND q.type IN ('sha256','$SAMPLE'))
                             AND EXISTS(SELECT 1 FROM clips pc INDEXED BY file_order WHERE pc.file=b2.id
                                 AND pc.active=1 AND pc.unavailable=0)) END
                   ELSE 0 END AS has_peer,
                   CASE WHEN COALESCE(p.sha,0)=1 THEN NOT EXISTS(SELECT 1 FROM files b2 INDEXED BY file_size
                          JOIN visible_files v ON v.id=b2.id
                          WHERE b2.account=fl.account AND b2.bytes=fl.bytes AND b2.bytes>0
                            AND b2.cluster<>fl.cluster
                            AND NOT EXISTS(SELECT 1 FROM relations r
                                WHERE (r.first=fl.id AND r.second=b2.id)
                                   OR (r.first=b2.id AND r.second=fl.id))
                            AND NOT EXISTS(SELECT 1 FROM fingerprints q JOIN fingerprints s ON s.type=q.type
                                WHERE q.file=fl.id AND s.file=b2.id
                                  AND q.type IN ('sha256','$SAMPLE'))
                            AND EXISTS(SELECT 1 FROM clips pc INDEXED BY file_order WHERE pc.file=b2.id
                                AND pc.active=1 AND pc.unavailable=0)
                            AND NOT EXISTS(SELECT 1 FROM fingerprints s
                                WHERE s.file=b2.id AND s.type='sha256')) ELSE 0 END AS all_peers_sha,
                   COALESCE(p.observed,0) AS checked_at
            FROM active b
            JOIN files fl ON fl.id=b.file
            LEFT JOIN proofs p ON p.file=b.file
            LEFT JOIN clusters cl ON cl.cluster=fl.cluster
            LEFT JOIN sizes sz ON sz.account=fl.account AND sz.bytes=fl.bytes
        )
    """
    private fun dedupDialogsSql() = dedupFlags(false) + """
        SELECT d.id,d.title,
               COALESCE(SUM(CASE WHEN f.readable=1 AND f.bytes>0 THEN 1 ELSE 0 END),0) AS total,
               COALESCE(SUM(CASE WHEN f.readable=1 AND f.bytes>0 AND f.has_v3=0 AND f.cluster_v3=0
                                  AND f.same_size=1 AND f.has_peer=1
                                  AND NOT (f.has_sha=1 AND f.all_peers_sha=1) THEN 1 ELSE 0 END),0) AS pending,
               COALESCE(SUM(CASE WHEN f.readable=1 AND f.bytes>0 AND f.cluster_size>1
                                  THEN 1 ELSE 0 END),0) AS merged,
               COALESCE(SUM(CASE WHEN f.readable=0 OR f.bytes<=0 THEN 1 ELSE 0 END),0) AS skipped,
               COALESCE(MAX(f.checked_at),0) AS checked_at
        FROM dialogs d LEFT JOIN flags f ON f.dialog=d.id
        GROUP BY d.id,d.title
        ORDER BY d.title COLLATE NOCASE
    """

    private fun dedupFilesSql() = dedupFlags(true) + """
        SELECT f.dialog,f.file,
               (SELECT c.video FROM clips c INDEXED BY clips_dialog
                WHERE c.dialog=f.dialog AND c.file=f.file AND c.active=1
                ORDER BY c.unavailable,c.sent DESC,c.id DESC LIMIT 1) AS video,
               bytes,has_v3,cluster_v3,has_sha,cluster_size,linked,
               readable,same_size,has_peer,all_peers_sha,checked_at
        FROM flags f ORDER BY sent DESC,file
    """

    private fun dedupDialogSql() = dedupFlags(true) + """
        SELECT d.id,d.title,
               COALESCE(SUM(CASE WHEN f.readable=1 AND f.bytes>0 THEN 1 ELSE 0 END),0) AS total,
               COALESCE(SUM(CASE WHEN f.readable=1 AND f.bytes>0 AND f.has_v3=0 AND f.cluster_v3=0
                                  AND f.same_size=1 AND f.has_peer=1
                                  AND NOT (f.has_sha=1 AND f.all_peers_sha=1) THEN 1 ELSE 0 END),0) AS pending,
               COALESCE(SUM(CASE WHEN f.readable=1 AND f.bytes>0 AND f.cluster_size>1
                                  THEN 1 ELSE 0 END),0) AS merged,
               COALESCE(SUM(CASE WHEN f.readable=0 OR f.bytes<=0 THEN 1 ELSE 0 END),0) AS skipped,
               COALESCE(MAX(f.checked_at),0) AS checked_at
        FROM dialogs d JOIN flags f ON f.dialog=d.id
        GROUP BY d.id,d.title
    """

    private fun dedupPendingSql() = dedupFlags(true) + """
        SELECT file,bytes FROM flags
        WHERE readable=1 AND bytes>0 AND has_v3=0 AND cluster_v3=0
          AND same_size=1 AND has_peer=1 AND NOT (has_sha=1 AND all_peers_sha=1)
        ORDER BY sent DESC,file
    """

    private fun dedupState(
        bytes: Long, readable: Boolean, sampled: Boolean, merged: Boolean,
        sameSize: Boolean, hasPeer: Boolean, hasSha: Boolean, allPeersSha: Boolean
    ): DedupFileState = when {
        !readable || bytes <= 0 -> DedupFileState.SKIPPED
        merged -> DedupFileState.MERGED
        sampled -> DedupFileState.CHECKED
        !sameSize -> DedupFileState.NO_PEERS
        !hasPeer -> DedupFileState.CHECKED
        hasSha && allPeersSha -> DedupFileState.CHECKED
        else -> DedupFileState.PENDING
    }

    private fun dedupReason(
        state: DedupFileState, bytes: Long, sampled: Boolean, hasSha: Boolean,
        allPeersSha: Boolean, clusterSize: Int
    ) = when (state) {
        DedupFileState.SKIPPED -> if (bytes <= 0) "文件大小未知" else "来源已失效或已替换"
        DedupFileState.MERGED -> "已合并 $clusterSize 个来源"
        DedupFileState.CHECKED -> when {
            sampled -> "已有采样指纹"
            hasSha && allPeersSha -> "完整哈希可比"
            else -> "已有合并或排除结论"
        }
        DedupFileState.NO_PEERS -> "没有同大小同伴"
        DedupFileState.PENDING -> if (hasSha) "等待补采 sample-v3" else "等待采样"
        DedupFileState.WAITING_NETWORK -> "等待联网"
        DedupFileState.FAILED -> "读取失败"
        DedupFileState.INTERRUPTED -> "已中断"
    }

    @Synchronized
    fun dedupDialogs(): List<DedupDialog> = db.rows(dedupDialogsSql()) {
        val total = getLong(2).toInt()
        val pending = getLong(3).toInt()
        DedupDialog(
            dialogId = getText(0), title = getText(1), total = total,
            done = (total - pending).coerceAtLeast(0), pending = pending,
            merged = getLong(4).toInt(), skipped = getLong(5).toInt(),
            lastChecked = getLong(6)
        )
    }

    @Synchronized
    fun dedupDialog(dialog: String): DedupDialog? = db.rows(dedupDialogSql(), dialog) {
        val total = getLong(2).toInt()
        val pending = getLong(3).toInt()
        DedupDialog(
            dialogId = getText(0), title = getText(1), total = total,
            done = (total - pending).coerceAtLeast(0), pending = pending,
            merged = getLong(4).toInt(), skipped = getLong(5).toInt(),
            lastChecked = getLong(6)
        )
    }.firstOrNull()

    @Synchronized
    fun dedupFiles(dialog: String): List<DedupFile> = db.rows(dedupFilesSql(), dialog) {
        val bytes = getLong(3)
        val readable = getLong(9) == 1L
        val sampled = getLong(4) == 1L || getLong(5) == 1L
        val clusterSize = getLong(7).toInt()
        val merged = clusterSize > 1 || getLong(8) == 1L
        val hasSha = getLong(6) == 1L
        val allPeersSha = getLong(12) == 1L
        val state = dedupState(
            bytes, readable, sampled, merged,
            getLong(10) == 1L, getLong(11) == 1L, hasSha, allPeersSha
        )
        DedupFile(
            fileId = getText(1), video = format.decodeFromString(getText(2)),
            state = state, reason = dedupReason(state, bytes, sampled, hasSha, allPeersSha, clusterSize),
            mergedSources = clusterSize, checkedAt = getLong(13)
        )
    }

    @Synchronized
    fun dedupPending(dialog: String): List<DedupPending> = db.rows(dedupPendingSql(), dialog) {
        DedupPending(getText(0), getLong(1))
    }

    /** Find same-size peers across dialogs, including versions that differ only in document date. */
    @Synchronized
    fun sampleTargets(video: Video): List<Video> {
        if (video.size <= 0) return emptyList()
        // Walk each index in file order. Sorting by a computed priority would scan
        // every equal-sized file before applying the limit on a busy wall.
        fun peers(sameReference: Boolean, limit: Int): List<String> {
            val index = if (sameReference) "file_reference" else "file_size"
            val reference = if (sameReference) "b.media_id<>'' AND b.media_id=a.media_id"
                else "(a.media_id='' OR b.media_id<>a.media_id)"
            return db.rows("""SELECT b.id FROM visible_files a JOIN files b INDEXED BY $index
                ON b.account=a.account AND b.bytes=a.bytes AND b.bytes>0 AND b.cluster<>a.cluster
                WHERE a.id=? AND $reference AND NOT EXISTS(SELECT 1 FROM relations r
                    WHERE (r.first=a.id AND r.second=b.id) OR (r.first=b.id AND r.second=a.id))
                AND EXISTS(SELECT 1 FROM clips c WHERE c.file=b.id AND c.active=1 AND c.unavailable=0)
                AND NOT EXISTS(SELECT 1 FROM fingerprints p JOIN fingerprints q ON q.type=p.type
                    WHERE p.file=a.id AND q.file=b.id AND p.type IN ('sha256',?))
                ORDER BY b.id LIMIT ?""", video.fileId, SAMPLE, limit) { getText(0) }
        }
        val versions = if (video.mediaId.isEmpty()) emptyList() else peers(true, 3)
        val files = versions + peers(false, 3 - versions.size)
        if (files.isEmpty()) return emptyList()
        fun available(file: String) = db.string("""SELECT video FROM clips
            WHERE file=? AND active=1 AND unavailable=0 ORDER BY sent DESC,id DESC LIMIT 1""", file)
            ?.let { format.decodeFromString<Video>(it) }
        val source = available(video.fileId) ?: return emptyList()
        return (listOf(source) + files.mapNotNull(::available)).filter { target ->
            db.number("SELECT 1 FROM fingerprints WHERE file=? AND type=?", target.fileId, SAMPLE) == 0L
        }
    }

    @Synchronized
    fun storeFingerprints(fingerprints: List<Fingerprint>) = db.transaction {
        val changed = linkedSetOf<String>()
        for (proof in fingerprints.distinct()) {
            val file = db.canonical(proof.file)
            require(db.number("SELECT EXISTS(SELECT 1 FROM files WHERE id=?)", file) == 1L)
            val previous = db.string("SELECT value FROM fingerprints WHERE file=? AND type=?", file, proof.type)
            if (previous == proof.value || (previous == "" && (proof.type == "sha256" || proof.type in sampleTypes))) continue
            val fp = proof.copy(file = file, origin = db.canonical(proof.origin),
                observed = proof.observed.takeIf { it > 0 } ?: System.currentTimeMillis())
            add("fingerprint", format.encodeToString(fp), file)
            changed.add(file)
        }
        var regroup = false
        for (file in changed) if (db.replayFingerprints(file)) regroup = true
        if (regroup) db.refreshRelations()
        regroup
    }

    /** Only a complete, contiguous echo of the outbox prefix can replace a pull. */
    @Synchronized
    internal fun acceptUpload(generation: String, sent: List<Change>, receipts: List<Receipt>): Boolean {
        val before = cursor()
        if (sent.isEmpty() || receipts.size != sent.size) return false
        if (receipts.indices.any { receipts[it].seq != before + it + 1 || receipts[it].id != sent[it].id }) {
            return false
        }
        if (pending(sent.size) != sent) return false
        val records = sent.mapIndexed { index, change -> Confirmed(receipts[index].seq, change) }
        applyRecords(generation, records, emptyList(), null, localPrefix = true)
        return true
    }

    @Synchronized
    fun accept(
        generation: String,
        records: List<Confirmed>,
        skipped: List<SkippedRecord> = emptyList(),
        through: Long? = null
    ) = applyRecords(generation, records, skipped, through, localPrefix = false)

    private fun applyRecords(
        generation: String, records: List<Confirmed>, skipped: List<SkippedRecord>,
        through: Long?, localPrefix: Boolean
    ) = db.transaction {
        require(generation.isNotBlank())
        check(generation() in setOf("", generation)) { "服务器已恢复，请先对账本地备份" }
        var last = cursor()
        val touched = mutableSetOf<String>()
        val proofs = mutableSetOf<String>()
        var regroup = false
        var catalogChanged = false
        for (record in skipped) {
            db.exec(
                "INSERT OR IGNORE INTO quarantine(seq,id,kind,reason,at) VALUES(?,?,?,?,?)",
                record.seq, record.id, record.kind, record.reason, System.currentTimeMillis()
            )
        }
        for ((seq, change) in records) {
            // A record that failed authentication is persisted above. Advance
            // over its sequence without applying it, and keep the rest of the
            // page moving.
            while (last + 1 < seq &&
                db.number("SELECT 1 FROM quarantine WHERE seq=?", last + 1) == 1L
            ) {
                last++
            }
            if (seq <= last) {
                check(db.string("SELECT id FROM log WHERE seq=?", seq) == change.id) { "历史版本冲突" }
                continue
            }
            require(seq == last + 1 && change.schema == 1) { "增量缺页或格式过新" }
            val existing = db.string("SELECT data FROM log WHERE id=?", change.id)
            val entity = when (change.type) {
                "catalog", "scope" -> ""
                "event", "link" -> db.canonical(format.decodeFromString<Event>(change.data).file)
                "folder" -> format.decodeFromString<Folder>(change.data).id
                "list" -> format.decodeFromString<FavoriteList>(change.data).id
                "fingerprint" -> db.canonical(format.decodeFromString<Fingerprint>(change.data).file)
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
                "scope" -> {
                    if (bindLegacy(format.decodeFromString(change.data))) catalogChanged = true
                }
                "catalog" -> if (existing == null) {
                    for (raw in format.decodeFromString<List<Video>>(change.data)) {
                        val video = scoped(raw)
                        if (applyVideo(video) != null) catalogChanged = true
                    }
                }
                "event" -> touched.add(entity)
                "link" -> regroup = true
                "folder" -> updateFolder(entity)
                "list" -> replayList(entity)
                // Local proofs are already projected. Confirming the prefix preserves replay order.
                "fingerprint" -> if (!localPrefix) proofs.add(entity)
            }
            last = seq
        }
        if (through != null) {
            while (last < through &&
                db.number("SELECT 1 FROM quarantine WHERE seq=?", last + 1) == 1L
            ) {
                last++
            }
        }
        if (catalogChanged && resumeCatalog()) regroup = true
        for (file in proofs) if (db.replayFingerprints(db.canonical(file))) regroup = true
        if (regroup) db.refreshRelations()
        for (file in touched.map(db::canonical).distinct()) {
            if (db.number("SELECT 1 FROM files WHERE id=?", file) == 0L) db.awaitCatalog(file)
            else db.refreshFile(file)
        }
        db.save("cursor", last.toString())
        db.save("generation", generation)
    }

    @Synchronized
    fun quarantined(): List<SkippedRecord> = db.rows(
        "SELECT seq,id,kind,reason FROM quarantine ORDER BY seq"
    ) { SkippedRecord(getLong(0), getText(1), getText(2), getText(3)) }

    @Synchronized
    override fun close() = db.close()
}
