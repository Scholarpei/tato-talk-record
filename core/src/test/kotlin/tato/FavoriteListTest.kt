package tato

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.nio.file.Files
import kotlin.test.*

class FavoriteListTest {
    private val first = Video("personal", "A", "风景", "1", 1, mediaId = "file1")
    private val copy = first.copy(chat = "B")
    private val second = first.copy(message = "2", mediaId = "file2")
    private val items = listOf(first, copy, second).map { Item(it) }

    @Test fun manyListsAndDeletionPreserveOtherChoices() = Library(":memory:").use { db ->
        db.ingest(items)
        val a = db.saveList("旅行", include = listOf(first.fileId, copy.fileId))
        val b = db.saveList("周末", include = listOf(second.fileId, first.fileId))
        assertEquals(2, db.page(Browse(Filter.FAVORITE)).items.size)
        assertEquals(1, db.page(Browse(listId = a)).items.size)
        assertEquals(2, db.lists().single { it.id == b }.count)
        db.saveList("周五", b)
        assertEquals(setOf(a, b), db.savedIn(copy.fileId))
        db.changeLists(listOf(first.fileId), mapOf(a to false))
        assertEquals(setOf(b), db.savedIn(first.fileId))
        db.changeLists(listOf(copy.fileId), mapOf(a to true))
        db.deleteList(b)
        assertEquals(setOf(a), db.savedIn(first.fileId))
        assertEquals(setOf(DEFAULT_LIST), db.savedIn(second.fileId))
        assertEquals(2, db.page(Browse(Filter.FAVORITE)).items.size)
        assertFalse(db.watched(first.fileId))
        assertFailsWith<IllegalArgumentException> { db.saveList(" 旅行 ") }
        assertFailsWith<IllegalArgumentException> { db.deleteList(DEFAULT_LIST) }
        assertFailsWith<IllegalArgumentException> { db.changeLists(listOf(first.fileId), mapOf(b to true)) }
        assertEquals(2, db.lists().size)
    }

    @Test fun twoOfflineClientsDoNotOverwriteUnrelatedMemberships() {
        Library(":memory:").use { a ->
            Library(":memory:").use { b ->
                a.ingest(items)
                val folder = a.saveList("合集")
                val baseline = a.pending().mapIndexed { i, change -> Confirmed(i + 1L, change) }
                a.accept("server", baseline)
                b.accept("server", baseline)
                a.changeLists(listOf(first.fileId), mapOf(DEFAULT_LIST to true))
                b.changeLists(listOf(copy.fileId), mapOf(folder to true))
                val tail = (b.pending() + a.pending()).mapIndexed { i, change -> Confirmed(i + 3L, change) }
                listOf(a, b).forEach { it.accept("server", tail) }
                assertEquals(a.savedIn(first.fileId), b.savedIn(copy.fileId))
                assertEquals(setOf(DEFAULT_LIST, folder), b.savedIn(copy.fileId))
            }
        }
    }

    @Test fun versionOneFavoritesMigrateWithoutReimport() {
        val path = Files.createTempFile("tato-list", ".db")
        try {
            Library(path.toString()).use {
                it.ingest(items)
                it.act(listOf(first.fileId), Action.FAVORITE)
            }
            BundledSQLiteDriver().open(path.toString()).use { raw ->
                for (stmt in listOf("DROP VIEW saved", "DROP TABLE saves", "DROP TABLE lists", "PRAGMA user_version=1")) {
                    raw.prepare(stmt).use { it.step() }
                }
            }
            Library(path.toString()).use {
                assertEquals(setOf(DEFAULT_LIST), it.savedIn(first.fileId))
                assertEquals(1, it.lists().first().count)
                assertEquals(first.fileId, it.page(Browse(Filter.FAVORITE)).items.single().video.fileId)
            }
        } finally { Files.deleteIfExists(path) }
    }
}
