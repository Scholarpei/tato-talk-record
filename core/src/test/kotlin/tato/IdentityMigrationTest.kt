package tato

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.nio.file.Files
import kotlin.test.*

class IdentityMigrationTest {
    private val old = Video("tato", "chat_10", "旧群", "11", 100, version = 77, size = 40,
        duration = 17500, mediaId = "tato-doc-1", thumbId = "tato-doc-1")
    private val other = old.copy(message = "12", mediaId = "tato-doc-2")
    private val scope = "tato:" + digest("owner")

    private fun exec(path: String, vararg statements: String) {
        BundledSQLiteDriver().open(path).use { db ->
            for (statement in statements) db.prepare(statement).use { it.step() }
        }
    }

    // Recreate the actual v4 table shapes and legacy JSON, including a sealed
    // operation that was already offered for upload and must not be rewritten.
    private fun makeVersionFour(path: String) {
        Library(path).use { db ->
            val items = listOf(Item(old, "content://local-a"), Item(other, "content://local-b"))
            db.ingest(items, "old-scan", HistoryPage(items, "31", false))
            db.set("tatoSource", "1")
            db.record(Event(Action.PROGRESS, old.fileId, 1000, origin = old.rowId, position = 7700,
                elapsed = 7700, session = "original", threshold = 5000))
            db.act(listOf(old.fileId), Action.FAVORITE)
            db.rememberView(Browse(dialogs = setOf(old.dialogId)), PageKey(old.sent, old.rowId))
            db.saveFolder(Folder("group", "分组", setOf(old.dialogId)))
            db.relate(old.fileId, other.fileId, true)
            db.storeFingerprints(listOf(Fingerprint(old.fileId, "sample-v1", "test")))
        }
        exec(path, "DROP VIEW saved", "DROP VIEW visible_files", "DROP TABLE aliases", "DROP TABLE identity_conflicts",
            "DROP INDEX file_reference", "DROP INDEX file_metadata", "DROP INDEX file_encoding", "DROP INDEX file_size",
            "DROP INDEX replaced_clips", "DROP INDEX proof_matches", "DROP INDEX relations_second",
            "ALTER TABLE files DROP COLUMN encoding", "ALTER TABLE files DROP COLUMN playhead",
            "ALTER TABLE files DROP COLUMN account", "ALTER TABLE files DROP COLUMN media_id",
            "ALTER TABLE files DROP COLUMN bytes", "ALTER TABLE files DROP COLUMN duration",
            "ALTER TABLE state DROP COLUMN session_order",
            "ALTER TABLE relations DROP COLUMN kind", "ALTER TABLE relations DROP COLUMN operation",
            "ALTER TABLE relations DROP COLUMN recorded_at", "ALTER TABLE relations DROP COLUMN algorithm",
            "ALTER TABLE relations DROP COLUMN blocked_by",
            "ALTER TABLE fingerprints DROP COLUMN operation", "ALTER TABLE fingerprints DROP COLUMN observed",
            "ALTER TABLE fingerprints DROP COLUMN origin",
            "CREATE INDEX fingerprint_value ON fingerprints(type,value)",
            """CREATE VIEW saved AS SELECT f.cluster AS cluster,s.list AS list FROM saves s
                JOIN lists l ON s.list=l.id JOIN files f ON s.file=f.id WHERE l.deleted=0""",
            """UPDATE log SET data=json_remove(data,'$.relation','$.algorithm','$.batch','$.evidenceRows')
                WHERE type IN ('link','event')""",
            """UPDATE log SET data=json_remove(data,'$.observed','$.origin','$.coverage','$.length')
                WHERE type='fingerprint'""",
            "PRAGMA user_version=4")
    }

    @Test fun versionSevenReplaysExistingFivePointSamplesWithoutNewOperations() {
        val root = Files.createTempDirectory("sample-upgrade").toFile()
        val path = root.resolve("v7.sqlite").path
        try {
            val before = Library(path).use { db ->
                db.ingest(listOf(Item(old), Item(other)))
                db.storeFingerprints(listOf(old, other).map {
                    Fingerprint(it.fileId, LEGACY_SAMPLE, digest("same"), it.rowId, it.size, "0+40")
                })
                db.pending()
            }
            exec(path, "DELETE FROM relations", "UPDATE files SET cluster=id", "PRAGMA user_version=7")
            repeat(2) {
                Library(path).use { db ->
                    assertEquals(2, db.page().items.single().sources)
                    assertEquals(LEGACY_SAMPLE, db.relationEvidence().single().algorithm)
                    assertEquals(before, db.pending())
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun failedUpgradeRollsBackDdlAndProjectionThenRetryIsIdempotent() {
        val root = Files.createTempDirectory("tato-upgrade").toFile()
        val path = root.resolve("v4.sqlite").path
        try {
            makeVersionFour(path)
            exec(path, """CREATE TRIGGER stop_upgrade BEFORE INSERT ON relations
                BEGIN SELECT RAISE(ABORT,'injected migration failure'); END""")
            assertFails { Library(path).close() }
            BundledSQLiteDriver().open(path).use { raw ->
                fun scalar(sql: String) = raw.prepare(sql).use { check(it.step()); it.getLong(0) }
                assertEquals(4L, scalar("PRAGMA user_version"))
                assertEquals(2L, scalar("SELECT COUNT(*) FROM pragma_table_info('files')"))
                assertEquals(1L, scalar("SELECT COUNT(*) FROM relations WHERE linked=1"))
                assertEquals(2L, scalar("SELECT COUNT(*) FROM clips"))
                assertEquals(1L, scalar("SELECT COUNT(*) FROM saves"))
            }
            exec(path, "DROP TRIGGER stop_upgrade")
            lateinit var before: List<Change>
            val cipher = LibraryCipher(newLibraryKey())
            lateinit var sealed: Envelope
            Library(path).use { db ->
                assertEquals(8L, db.db.number("PRAGMA user_version"))
                assertEquals(7700L, db.playhead(old.fileId).first)
                assertEquals("manual-v1", db.relationEvidence().single().algorithm)
                assertTrue(db.page().items.single().favorite)
                before = db.pending()
                sealed = db.sealed(before.first(), cipher)
                exec(path, """CREATE TRIGGER stop_binding BEFORE DELETE ON clips
                    BEGIN SELECT RAISE(ABORT,'injected binding failure'); END""")
                assertFails { db.selectTatoAccount(scope, upgrade = true) }
                assertEquals(before, db.pending())
                assertEquals(2, db.activeTato(old.chat).size)
                assertNull(db.setting("tatoAccount"))
                exec(path, "DROP TRIGGER stop_binding")
                db.selectTatoAccount(scope, upgrade = true)
            }
            repeat(2) {
                Library(path).use { db ->
                    db.selectTatoAccount(scope, upgrade = true)
                    assertEquals("ok", db.db.string("PRAGMA integrity_check"))
                    val updated = old.copy(account = scope)
                    assertEquals(2, db.activeTato(old.chat, scope).size)
                    assertEquals(updated, db.item(old.rowId)?.video)
                    assertEquals("content://local-a", db.item(updated.rowId)?.url)
                    assertEquals(setOf(updated.dialogId), db.folders().single().dialogs)
                    assertEquals(setOf(updated.dialogId), db.lastView().dialogs)
                    assertEquals(PageKey(updated.sent, updated.rowId), db.savedAnchor(db.lastView()))
                    assertTrue(db.hasLegacyThumbnail(updated))
                    assertTrue(db.watched(old.fileId) && db.watched(updated.fileId))
                    assertEquals(setOf(DEFAULT_LIST), db.savedIn(old.fileId))
                    assertEquals(7700L, db.playhead(updated.fileId).first)
                    assertEquals("31" to false, db.boundary("old-scan"))
                    assertEquals("1", db.setting("tatoSource"))
                    assertEquals(0, db.ingest(listOf(Item(old), Item(updated))))
                    assertEquals(before, db.pending().dropLast(1))
                    assertEquals("scope", db.pending().last().type)
                    assertEquals(sealed, db.sealed(before.first(), cipher))
                    assertEquals(before.first(), cipher.open(sealed).change)
                    assertEquals(1, db.relationEvidence().size)
                    assertEquals("test", db.db.string("SELECT value FROM fingerprints WHERE file=?", updated.fileId))
                }
            }
            Library(path).use { phone ->
                val records = phone.pending().mapIndexed { i, op -> Confirmed(i + 1L, op) }
                Library(":memory:").use { remote ->
                    remote.ingest(listOf(Item(old.copy(account = scope))))
                    for (client in listOf(remote, phone)) {
                        records.chunked(2).forEach { client.accept("migration", it) }
                        client.accept("migration", records)
                        assertEquals(1, client.page().items.size)
                        assertEquals(2, client.page(Browse(originalMessages = true)).items.size)
                        assertTrue(client.page().items.single().favorite)
                        assertTrue(client.watched(old.fileId))
                    }
                    assertEquals(phone.relationEvidence(), remote.relationEvidence())
                    assertEquals(0L, phone.backlog())
                    assertEquals(1L, remote.backlog())
                    assertEquals("", remote.item(old.rowId)?.url)
                }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun unrelatedFreshLoginNeverClaimsLegacyData() = Library(":memory:").use { db ->
        db.ingest(listOf(Item(old, "content://old")))
        db.act(listOf(old.fileId), Action.FAVORITE)
        db.beginTatoLogin()
        db.selectTatoAccount(scope)
        val user = old.copy(account = scope)
        db.ingest(listOf(Item(user)))
        assertNull(db.item(old.rowId))
        assertEquals(0, db.favorites().total)
        assertFalse(db.page().items.single().favorite)
        assertEquals(1, db.dialogs().single().total)
        assertTrue(db.candidates().isEmpty())
        assertTrue(db.pending().none { it.type == "scope" })
    }

    @Test fun onlyTheVerifiedLegacyAccountCanAdoptItsRangeBlocksAcrossRestart() {
        val dir = Files.createTempDirectory("identity-cache").toFile()
        val current = old.copy(account = scope)
        val foreign = old.copy(account = "tato:other")
        try {
            Library(":memory:").use { db ->
                db.ingest(listOf(Item(old)))
                RangeCache(dir).use { cache ->
                    cache.readDirect(old, "tato:" + old.mediaId, 0) { _, n, _ -> ByteArray(n) { 77 } }
                    db.selectTatoAccount(scope, upgrade = true)
                    db.selectTatoAccount(foreign.account)
                    db.bindLegacyRanges(foreign.account, cache)
                    assertTrue(cache.covers(old))
                    assertFalse(cache.covers(foreign))
                    db.selectTatoAccount(scope)
                    db.bindLegacyRanges(scope, cache)
                    assertFalse(cache.covers(old))
                }
                RangeCache(dir).use { reopened ->
                    db.bindLegacyRanges(scope, reopened)
                    val bytes = reopened.readDirect(current, "tato:" + current.mediaId, 0) { _, _, _ ->
                        error("unexpected network read")
                    }.bytes
                    assertContentEquals(ByteArray(old.size.toInt()) { 77 }, bytes)
                    assertFalse(reopened.covers(current.copy(version = 12)))
                    assertFalse(reopened.covers(foreign))
                    assertEquals(0L, reopened.received.get())
                }
            }
        } finally { dir.deleteRecursively() }
    }
}
