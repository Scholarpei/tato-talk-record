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

    @Test fun offlineSaveToADeletedListRemainsRemovableInDefault() {
        for (deleteFirst in listOf(true, false)) {
            Library(":memory:").use { phone ->
                Library(":memory:").use { pc ->
                    phone.ingest(items)
                    val trip = phone.saveList("旅途")
                    val other = phone.saveList("待整理", include = listOf(second.fileId))
                    val initial = phone.pending().mapIndexed { i, c -> Confirmed(i + 1L, c) }
                    for (db in listOf(phone, pc)) db.accept("sync", initial)
                    phone.deleteList(trip)
                    pc.changeLists(listOf(first.fileId, second.fileId), mapOf(trip to true))
                    val batch = if (deleteFirst) phone.pending() + pc.pending() else pc.pending() + phone.pending()
                    val records = batch.mapIndexed { i, c -> Confirmed(initial.size + i + 1L, c) }
                    for (db in listOf(phone, pc)) {
                        for (record in records) db.accept("sync", listOf(record))
                        db.accept("sync", records)
                        assertEquals(setOf(DEFAULT_LIST), db.savedIn(first.fileId))
                        assertEquals(setOf(other), db.savedIn(second.fileId))
                        assertEquals(2, db.page(Browse(Filter.FAVORITE)).items.size)
                        db.changeLists(listOf(first.fileId), mapOf(DEFAULT_LIST to false))
                        db.changeLists(listOf(second.fileId), mapOf(other to false))
                        db.act(listOf(first.fileId, second.fileId), Action.WATCH)
                        assertTrue(db.page(Browse(Filter.FAVORITE)).items.isEmpty())
                    }
                }
            }
        }
    }

    @Test fun replacingTheLastSourceKeepsTheOriginalFavoriteVisible() = Library(":memory:").use { db ->
        db.ingest(listOf(Item(first)))
        val trip = db.saveList("旅途", include = listOf(first.fileId))
        db.ingest(listOf(Item(first.copy(edited = 2, mediaId = "new"))))
        assertFalse(db.page().items.single().favorite)
        val query = Browse(Filter.FAVORITE, listId = trip)
        val archived = db.page(query).items.single()
        assertEquals(first.fileId, archived.video.fileId)
        assertTrue(archived.video.unavailable)
        assertFalse(archived.playable)
        assertTrue(db.page(query.copy(availableOnly = true)).items.isEmpty())
        assertEquals(1, db.lists().single { it.id == trip }.count)
        db.ingest(listOf(Item(copy)))
        assertEquals(copy, db.page(query).items.single().video)
    }

    @Test fun listFiltersCalendarAndPlaybackPositionStayConsistent() = Library(":memory:").use { db ->
        db.ingest(items)
        val files = listOf(first.fileId, copy.fileId, second.fileId)
        val trip = db.saveList("旅行", include = files)
        val other = db.saveList("夜景", include = listOf(first.fileId))
        val selected = Browse(Filter.FAVORITE, listId = trip)
        db.record(Event(Action.PROGRESS, first.fileId, 3, value = true, position = 7800, elapsed = 5100, session = "a"))
        db.saveList("假期", trip)
        db.changeLists(files, mapOf(other to true))
        db.changeLists(listOf(first.fileId), mapOf(other to false))
        assertEquals(2, db.favorites().total)
        assertEquals(1, db.lists().single { it.id == other }.count)
        val seen = selected.byWatch(Filter.SEEN)
        val fresh = selected.byWatch(Filter.FRESH)
        assertEquals(selected, seen.clearFilters())
        assertEquals(7800L, db.page(seen).items.single().position)
        assertEquals(second.fileId, db.page(fresh).items.single().video.fileId)
        assertEquals(DayCount(1, 1), db.calendar(fresh, java.time.YearMonth.of(1970, 1), java.time.ZoneOffset.UTC)[1])
        db.deleteList(trip)
        val prior = db.page(Browse(Filter.FAVORITE, listId = DEFAULT_LIST)).items.single()
        assertTrue(prior.watched)
        assertEquals(7800L, prior.position)
        assertEquals(setOf(other), db.savedIn(second.fileId))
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
