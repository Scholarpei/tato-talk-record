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
        exec("PRAGMA busy_timeout=5000")
        exec("PRAGMA journal_mode=WAL")
        exec("PRAGMA foreign_keys=ON")
        val version = number("PRAGMA user_version").toInt()
        require(version in 0..4) { "请更新客户端后再打开此版本的目录" }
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
    "CREATE TABLE progress(scope TEXT PRIMARY KEY, boundary TEXT NOT NULL, finished INTEGER NOT NULL)"
)
