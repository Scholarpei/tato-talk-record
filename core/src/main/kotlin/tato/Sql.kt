package tato

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver

internal class Sql(path: String) : AutoCloseable {
    private val connection: SQLiteConnection = BundledSQLiteDriver().open(path)
    private var inTransaction = false
    private val statements = linkedMapOf<String, SQLiteStatement>()

    private inline fun <T> prepared(sql: String, args: Array<out Any?>, read: (SQLiteStatement) -> T): T {
        val statement = statements.remove(sql) ?: connection.prepare(sql)
        try {
            bind(statement, args)
            val result = read(statement)
            statement.reset()
            statement.clearBindings()
            if (statements.size >= 48) statements.remove(statements.keys.first())?.close()
            statements.put(sql, statement)?.close()
            return result
        } catch (error: Throwable) {
            statement.close()
            throw error
        }
    }

    private fun bind(statement: SQLiteStatement, params: Array<out Any?>) {
        params.forEachIndexed { index, value ->
            when (value) {
                null -> statement.bindNull(index + 1)
                is Long -> statement.bindLong(index + 1, value)
                is Int -> statement.bindInt(index + 1, value)
                is Boolean -> statement.bindInt(index + 1, if (value) 1 else 0)
                is String -> statement.bindText(index + 1, value)
                else -> error("不支持的查询参数类型")
            }
        }
    }

    fun exec(sql: String, vararg args: Any?) {
        prepared(sql, args) { it.step() }
    }

    fun <T> rows(sql: String, vararg args: Any?, read: SQLiteStatement.() -> T): List<T> {
        return prepared(sql, args) { statement ->
            buildList {
                while (statement.step()) add(statement.read())
            }
        }
    }

    fun scan(sql: String, vararg args: Any?, visit: SQLiteStatement.() -> Boolean) {
        prepared(sql, args) { statement ->
            while (statement.step() && statement.visit()) { /* stream until the limit */ }
        }
    }

    fun string(sql: String, vararg args: Any?): String? =
        rows(sql, *args) { if (isNull(0)) null else getText(0) }.firstOrNull()

    fun number(sql: String, vararg args: Any?): Long =
        rows(sql, *args) { if (isNull(0)) 0L else getLong(0) }.firstOrNull() ?: 0L

    fun <T> transaction(work: () -> T): T {
        if (inTransaction) return work()
        exec("BEGIN IMMEDIATE")
        inTransaction = true
        try {
            val result = work()
            exec("COMMIT")
            return result
        } catch (failure: Throwable) {
            exec("ROLLBACK")
            throw failure
        } finally {
            inTransaction = false
        }
    }

    fun setting(key: String) = string("SELECT value FROM settings WHERE key=?", key)
    fun save(key: String, value: String) {
        exec("INSERT OR REPLACE INTO settings(key,value) VALUES(?,?)", key, value)
    }

    init {
        try {
            migrate()
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    private fun migrate() {
        exec("PRAGMA busy_timeout=5000")
        exec("PRAGMA journal_mode=WAL")
        exec("PRAGMA foreign_keys=ON")
        val version = number("PRAGMA user_version").toInt()
        require(version in 0..8) { "请更新客户端后再打开此版本的目录" }
        if (version < 2) transaction {
            if (version == 0) for (statement in schema) exec(statement)
            exec("CREATE TABLE lists(id TEXT PRIMARY KEY,title TEXT NOT NULL,deleted INTEGER NOT NULL)")
            exec("INSERT INTO lists VALUES('default','默认收藏',0)")
            exec("CREATE TABLE saves(file TEXT NOT NULL,list TEXT NOT NULL,PRIMARY KEY(file,list))")
            exec("CREATE INDEX by_list ON saves(list,file)")
            exec("INSERT INTO saves SELECT file,'default' FROM state WHERE favorite=1")
            exec("""CREATE VIEW saved AS
                SELECT f.cluster AS cluster,s.list AS list FROM saves s
                JOIN lists l ON s.list=l.id JOIN files f ON s.file=f.id WHERE l.deleted=0""")
            exec("PRAGMA user_version=2")
        }
        if (version < 3) transaction {
            exec("CREATE INDEX IF NOT EXISTS file_order ON clips(file,active,sent,id)")
            exec("DROP INDEX IF EXISTS clips_file")
            exec("PRAGMA user_version=3")
        }
        if (version < 4) transaction {
            rows("SELECT id FROM lists WHERE deleted=1") { getText(0) }.forEach(::reconcileDeletedList)
            exec("PRAGMA user_version=4")
        }
        if (version < 6) transaction {
            migrateIdentity()
            exec("PRAGMA user_version=6")
        }
        if (version < 7) transaction {
            addColumns("clips", "doc INTEGER")
            exec("CREATE UNIQUE INDEX IF NOT EXISTS clips_doc ON clips(doc)")
            exec("CREATE VIRTUAL TABLE IF NOT EXISTS clip_search USING fts5(terms, tokenize='ascii')")
            exec("""CREATE TRIGGER IF NOT EXISTS drop_document AFTER DELETE ON clips BEGIN
                DELETE FROM clip_search WHERE rowid=old.doc;
            END""")
            while (true) {
                val batch = rows("SELECT id,haystack FROM clips WHERE doc IS NULL LIMIT 256") {
                    getText(0) to getText(1)
                }
                if (batch.isEmpty()) break
                for ((id, text) in batch) exec("UPDATE clips SET doc=? WHERE id=?", indexText(id, text), id)
            }
            createCatalogTables()
            exec("PRAGMA user_version=7")
        }
        if (version < 8) transaction {
            exec("CREATE INDEX IF NOT EXISTS file_size ON files(account,bytes,id) WHERE bytes>0")
            // Revalidate historical samples against their logged origin and exact coverage.
            val sampled = rows("SELECT file FROM fingerprints WHERE type=?", LEGACY_SAMPLE) { getText(0) }
            if (sampled.isNotEmpty()) {
                exec("DELETE FROM fingerprints WHERE type=?", LEGACY_SAMPLE)
                sampled.forEach(::replayFingerprints)
                refreshRelations()
            }
            exec("PRAGMA user_version=8")
        }
        exec("""CREATE TABLE IF NOT EXISTS quarantine(
            seq INTEGER PRIMARY KEY,id TEXT NOT NULL,kind TEXT NOT NULL,
            reason TEXT NOT NULL,at INTEGER NOT NULL)""")
    }

    private fun addColumns(table: String, vararg declarations: String) {
        val columns = rows("PRAGMA table_info($table)") { getText(1) }.toSet()
        for (column in declarations) {
            if (column.substringBefore(' ') !in columns) exec("ALTER TABLE $table ADD COLUMN $column")
        }
    }

    private fun migrateIdentity() {
        addColumns("files",
            "account TEXT NOT NULL DEFAULT ''", "media_id TEXT NOT NULL DEFAULT ''",
            "bytes INTEGER NOT NULL DEFAULT 0", "duration INTEGER NOT NULL DEFAULT 0",
            "encoding TEXT NOT NULL DEFAULT ''", "playhead TEXT NOT NULL DEFAULT ''")
        exec("""UPDATE files SET encoding=id,playhead=id,
            (account,media_id,bytes,duration) = (
                SELECT json_extract(video,'$.account'),COALESCE(json_extract(video,'$.mediaId'),''),size,duration
                FROM clips WHERE file=files.id ORDER BY active DESC,sent DESC,id DESC LIMIT 1
            ) WHERE EXISTS(SELECT 1 FROM clips WHERE file=files.id)""")
        exec("CREATE INDEX IF NOT EXISTS file_encoding ON files(encoding,id)")
        exec("CREATE INDEX IF NOT EXISTS file_reference ON files(account,media_id,id) WHERE media_id<>''")
        exec("CREATE INDEX IF NOT EXISTS file_metadata ON files(account,bytes,duration,id) WHERE bytes>0 AND duration>0")
        exec("CREATE INDEX IF NOT EXISTS replaced_clips ON clips(origin,file) WHERE active=0")
        addColumns("state", "session_order INTEGER NOT NULL DEFAULT 0")
        addColumns("relations",
            "kind TEXT NOT NULL DEFAULT 'content'", "operation TEXT NOT NULL DEFAULT ''",
            "recorded_at INTEGER NOT NULL DEFAULT 0", "algorithm TEXT NOT NULL DEFAULT ''",
            "blocked_by TEXT NOT NULL DEFAULT ''")
        exec("""CREATE TABLE IF NOT EXISTS identity_conflicts(
            id TEXT PRIMARY KEY, first TEXT NOT NULL, second TEXT NOT NULL, description TEXT NOT NULL
        )""")
        addColumns("identity_conflicts", "operation TEXT NOT NULL DEFAULT ''", "blocked_by TEXT NOT NULL DEFAULT ''")
        exec("CREATE INDEX IF NOT EXISTS relations_second ON relations(second,first)")
        exec("CREATE TABLE IF NOT EXISTS aliases(legacy TEXT PRIMARY KEY,canonical TEXT NOT NULL)")
        addColumns("fingerprints",
            "operation TEXT NOT NULL DEFAULT ''", "observed INTEGER NOT NULL DEFAULT 0",
            "origin TEXT NOT NULL DEFAULT ''")
        exec("CREATE INDEX IF NOT EXISTS proof_matches ON fingerprints(type,value,file)")
        exec("DROP INDEX IF EXISTS fingerprint_value")
        exec("""CREATE VIEW IF NOT EXISTS visible_files AS
            SELECT * FROM files WHERE (account<>'tato' AND account NOT LIKE 'tato:%')
                OR account=COALESCE((SELECT value FROM settings WHERE key='visible_tato'),account)""")
        exec("DROP VIEW saved")
        exec("""CREATE VIEW saved AS
            SELECT f.cluster AS cluster,s.list AS list FROM saves s
            JOIN lists l ON s.list=l.id JOIN visible_files f ON s.file=f.id WHERE l.deleted=0""")
        // Backfill the projections, never re-encode old envelopes or create new operations.
        rows("SELECT DISTINCT entity FROM log WHERE type='fingerprint'") { getText(0) }
            .forEach(::replayFingerprints)
        rows("""SELECT DISTINCT entity FROM log WHERE type='event'
            AND json_extract(data,'$.action')='PROGRESS'""") { getText(0) }.forEach(::refreshFile)
        refreshRelations()
    }

    override fun close() {
        statements.values.forEach { it.close() }
        statements.clear()
        connection.close()
    }
}

private val schema = listOf(
    "CREATE TABLE settings(key TEXT PRIMARY KEY, value TEXT NOT NULL)",
    """CREATE TABLE clips(
        id TEXT PRIMARY KEY, origin TEXT NOT NULL, file TEXT NOT NULL, dialog TEXT NOT NULL,
        sent INTEGER NOT NULL, edited INTEGER NOT NULL, version INTEGER NOT NULL,
        duration INTEGER NOT NULL, size INTEGER NOT NULL, unavailable INTEGER NOT NULL,
        active INTEGER NOT NULL, haystack TEXT NOT NULL, video TEXT NOT NULL
    )""",
    "CREATE UNIQUE INDEX active_origin ON clips(origin) WHERE active=1",
    "CREATE INDEX clips_dialog ON clips(dialog,active,sent,id)",
    "CREATE INDEX clips_date ON clips(active,sent,id)",
    "CREATE INDEX clips_file ON clips(file,active)",
    "CREATE INDEX clips_size ON clips(size,duration) WHERE active=1",
    "CREATE TABLE dialogs(id TEXT PRIMARY KEY, title TEXT NOT NULL, updated INTEGER NOT NULL)",
    "CREATE TABLE folders(id TEXT PRIMARY KEY, payload TEXT NOT NULL)",
    "CREATE TABLE addresses(id TEXT PRIMARY KEY, url TEXT NOT NULL, poster TEXT NOT NULL)",
    "CREATE TABLE files(id TEXT PRIMARY KEY, cluster TEXT NOT NULL)",
    "CREATE INDEX cluster_members ON files(cluster,id)",
    """CREATE TABLE relations(
        first TEXT NOT NULL, second TEXT NOT NULL, linked INTEGER NOT NULL, evidence TEXT NOT NULL,
        PRIMARY KEY(first,second)
    )""",
    """CREATE TABLE state(
        file TEXT PRIMARY KEY, epoch TEXT NOT NULL, watched INTEGER NOT NULL, disliked INTEGER NOT NULL,
        favorite INTEGER NOT NULL, later INTEGER NOT NULL, position INTEGER NOT NULL, completed INTEGER NOT NULL,
        played INTEGER NOT NULL, tags TEXT NOT NULL
    )""",
    """CREATE TABLE shared(
        cluster TEXT PRIMARY KEY, watched INTEGER NOT NULL, disliked INTEGER NOT NULL, favorite INTEGER NOT NULL,
        later INTEGER NOT NULL, played INTEGER NOT NULL, tags TEXT NOT NULL
    )""",
    """CREATE TABLE log(
        local_id INTEGER PRIMARY KEY AUTOINCREMENT, id TEXT NOT NULL UNIQUE, device TEXT NOT NULL,
        serial INTEGER NOT NULL, known INTEGER NOT NULL, type TEXT NOT NULL, entity TEXT NOT NULL,
        data TEXT NOT NULL, seq INTEGER UNIQUE
    )""",
    "CREATE INDEX pending_ops ON log(local_id) WHERE seq IS NULL",
    "CREATE INDEX entity_ops ON log(type,entity,seq)",
    "CREATE TABLE conflicts(id TEXT PRIMARY KEY, file TEXT NOT NULL, description TEXT NOT NULL)",
    "CREATE TABLE fingerprints(file TEXT NOT NULL, type TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY(file,type))",
    "CREATE INDEX fingerprint_value ON fingerprints(type,value)",
    "CREATE TABLE progress(scope TEXT PRIMARY KEY, boundary TEXT NOT NULL, finished INTEGER NOT NULL)",
    "CREATE TABLE quarantine(seq INTEGER PRIMARY KEY,id TEXT NOT NULL,kind TEXT NOT NULL,reason TEXT NOT NULL,at INTEGER NOT NULL)"
)
