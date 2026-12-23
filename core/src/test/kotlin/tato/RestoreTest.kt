package tato

import java.nio.file.Files
import kotlin.test.*

class RestoreTest {
    @Test fun restoreRequeuesOnlyLaterEventsPreservesFavoritesAndCreatesLocalBackup() {
        val temp = Files.createTempDirectory("restore-test")
        try {
            val path = temp.resolve("updates.sqlite")
            val video = Video("one", "a", "A", "1", 4)
            Library(path.toString()).use { db ->
                db.ingest(listOf(Item(video)))
                db.act(listOf(video.fileId), Action.FAVORITE)
                db.act(listOf(video.fileId), Action.WATCH)
                val old = db.pending().mapIndexed { i, change -> Confirmed(i + 1L, change) }
                db.accept("old", old)
                db.saveList("Travel", include = listOf(video.fileId))
                val restored = Pairing("https://example.invalid", "test", newLibraryKey(), "new", true, "old", 2)
                assertFails { db.verifyBaseline(listOf(old.first().copy(seq = 2))) }
                assertEquals("old", db.generation())
                db.verifyBaseline(old.take(2))
                db.adoptRestore(restored, 2L)
                assertEquals("new", db.generation())
                assertEquals(3L, db.backlog())
                assertEquals(old.last().change.id, db.pending().first().id)
                assertEquals(2, db.savedIn(video.fileId).size)
                db.accept("new", db.pending().mapIndexed { i, c -> Confirmed(i + 3L, c) })
                assertEquals(0L, db.backlog())
                assertTrue(db.watched(video.fileId))
            }
            val before = temp.toFile().listFiles().orEmpty().single { it.name.contains(".before-restore-") }
            Library(before.path).use {
                assertEquals("old", it.generation())
                assertEquals(2L, it.backlog())
            }
        } finally {
            temp.toFile().listFiles().orEmpty().forEach { it.delete() }
            temp.toFile().delete()
        }
    }
}
