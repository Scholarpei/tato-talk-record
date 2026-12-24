package tato

import java.nio.file.Files
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.*

class CatalogTest {
    private val sample = Video("tato:test", "chat_1", "图书馆", "8", 8000, mediaId = "file")
    private val seed = CatalogTask(sample.dialogId, sample.account, TimeRange(0, 10000))
    private val page = CatalogPage(listOf(Item(sample)), 8, 8, 8, 1, 8000)
    private val end = CatalogPage(emptyList(), 0, 0, 0, 0)

    @Test fun idx02InterruptedDeepScanBridgesRollingHeadAndDefersHighUntilOverlap() {
        Library(":memory:").use { db ->
            val first = db.commitCatalogPage(db.startCatalog(seed, 10000), page, 10000).task
            val paused = db.scanState(first, ScanState.PAUSED)
            assertEquals(paused, db.commitCatalogPage(first, end, 11000).task)
            val resume = db.startCatalog(paused.copy(target = TimeRange(0, 14000)), 14000)
            assertEquals(8, resume.offset)
            val refresh = db.commitCatalogPage(resume, end, 14000).task
            assertTrue(refresh.updating)
            assertEquals(listOf(TimeRange(10000, 14000)), refresh.gaps)
            val recent = CatalogPage(emptyList(), 12, 12, 14, 3, 12000)
            val pending = db.commitCatalogPage(refresh, recent, 15000).task
            assertEquals(8, pending.high)
            assertEquals(14, pending.pending)
            assertEquals(12, pending.updateOffset)
            val overlap = db.commitCatalogPage(pending, page, 16000).task
            assertEquals(14, overlap.high)
            assertEquals(0, overlap.pending)
            assertEquals(ScanState.COMPLETE, overlap.state)
            val week = 7 * 86400000L
            val audit = db.startCatalog(overlap, week + 16000)
            val deeper = db.commitCatalogPage(audit, recent, week + 16000).task
            assertTrue(deeper.runnable)
            assertEquals(12, deeper.offset)
            assertEquals(ScanState.COMPLETE, db.commitCatalogPage(deeper, end, week + 17000).task.state)
        }
    }

    @Test fun idx05VersionSixRowsAreSearchableAfterMigrationWithoutExtraOperations() {
        val root = Files.createTempDirectory("catalog-v6").toFile()
        val path = root.resolve("library.sqlite").path
        try {
            Library(path).use { db ->
                db.ingest(listOf(Item(sample)))
                db.db.exec("DROP TRIGGER drop_document")
                db.db.exec("DROP TABLE clip_search")
                db.db.exec("DROP INDEX clips_doc")
                db.db.exec("ALTER TABLE clips DROP COLUMN doc")
                db.db.exec("PRAGMA user_version=6")
            }
            Library(path).use { db ->
                assertEquals(sample, db.page(Browse(text = "图书")).items.single().video)
                assertEquals(1, db.backlog())
                assertEquals(0, db.ingest(listOf(Item(sample))))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun idx02PageAndCheckpointRollbackAndRestartTogether() {
        val root = Files.createTempDirectory("catalog").toFile()
        val path = root.resolve("index.sqlite").path
        try {
            Library(path).use { db ->
                val task = db.startCatalog(seed, 10000)
                db.db.exec("""CREATE TRIGGER interrupt BEFORE INSERT ON scan_tasks
                    BEGIN SELECT RAISE(ABORT,'after ingest'); END""")
                assertFails { db.commitCatalogPage(task, page, 10000) }
                db.db.exec("DROP TRIGGER interrupt")
            }
            Library(path).use { db ->
                val task = db.catalogTask(seed.dialog)!!
                assertEquals(seed, task)
                assertEquals(0, db.backlog())
                assertTrue(db.page(Browse(text = "图")).items.isEmpty())
                assertEquals(1, db.commitCatalogPage(task, page, 10000).added)
            }
            Library(path).use { db ->
                val task = db.catalogTask(seed.dialog)!!
                assertEquals(8L, task.deepOffset)
                assertEquals(listOf(TimeRange(0,8001)), task.gaps)
                assertEquals(1, task.pages)
                assertEquals(task, db.commitCatalogPage(seed, page, 10000).task)
                assertEquals(1, db.backlog())
                val earlier = sample.copy(message = "7", mediaId = "other")
                db.ingest(listOf(Item(earlier), Item(sample)))
                val overlap = db.commitCatalogPage(task, page.copy(videos = listOf(Item(earlier)),
                    nextOffset = 7, oldestId = 7, newestId = 7), 11000)
                assertEquals(0, overlap.added)
                assertEquals(2, db.page().items.size)
                assertEquals(ScanState.COMPLETE, db.commitCatalogPage(overlap.task, end, 12000).task.state)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun idx03DisjointCoverageAndTiedPageEdges() {
        assertEquals(listOf(TimeRange(2,4), TimeRange(6,7)), TimeRange(1,9).gaps(
            listOf(TimeRange(0,2), TimeRange(4,6), TimeRange(7,10))))
        Library(":memory:").use { db ->
            val task = db.startCatalog(seed.copy(target = TimeRange(8001,10000)), 10000)
            val done = db.commitCatalogPage(task, page, 10000).task
            assertEquals(ScanState.COMPLETE, done.state)
            val extended = db.startCatalog(seed.copy(target = TimeRange(1000,11000)), 11000)
            val overlap = db.commitCatalogPage(extended, page, 11000).task
            assertEquals(8L, overlap.offset)
            assertEquals(listOf(TimeRange(1000,8001)), overlap.gaps)
            val missing = db.commitCatalogPage(overlap, end, 12000).task
            assertEquals(listOf(TimeRange(0,11000)), missing.coverage)
            assertTrue(missing.gaps.isEmpty())
        }
    }

    @Test fun idx01InvalidCursorsPauseWithoutChangingBoundaries() {
        Library(":memory:").use { db ->
            val first = db.commitCatalogPage(db.startCatalog(seed, 10000), page, 10000).task
            val second = db.commitCatalogPage(first, CatalogPage(emptyList(), 5, 5, 7, 3, 5000), 11000).task
            for ((id, reason) in listOf(5L to ScanError.STALLED, 6L to ScanError.REVERSED, 8L to ScanError.LOOP)) {
                val task = db.startCatalog(second, 12000)
                val invalid = db.commitCatalogPage(task, CatalogPage(emptyList(), id, id, id, 1, 5000), 12000).task
                assertEquals(ScanState.FAILED, invalid.state)
                assertEquals(reason, invalid.error)
                assertEquals(second.offset, invalid.offset)
                assertEquals(second.coverage, invalid.coverage)
            }
        }
    }

    @Test fun idx04GapsNeedPositiveVerificationAndRediscoveryPreservesWatch() {
        Library(":memory:").use { db ->
            db.ingest(listOf(Item(sample)))
            db.act(listOf(sample.fileId), Action.WATCH)
            val task = db.startCatalog(seed, 10000)
            db.commitCatalogPage(task, end, 10000)
            assertEquals(listOf(sample), db.reviewCandidates(seed.dialog, 11000))
            assertEquals(0, db.reviewResult(sample, false, 11000))
            assertEquals(sample, db.item(sample.rowId)?.video)
            assertEquals(1, db.reviewResult(sample, true, 12000))
            assertTrue(db.item(sample.rowId)!!.video.unavailable)
            db.ingest(listOf(Item(sample.copy(message = "12", sent = 13000))))
            assertTrue(db.page(Browse(availableOnly = true)).items.single().watched)
        }
    }

    @Test fun idx05LocalMidnightSameSecondPagingAndLiteralSearch() {
        val day = LocalDate.of(2026,3,8)
        val zone = ZoneId.of("America/New_York")
        val span = TimeRange.days(day, zone = zone)
        assertEquals(23 * 3600000L, span.end - span.start)
        val query = Browse(since = span.start, until = span.end, dateZone = zone.id)
        Library(":memory:").use { db ->
            val timestamps = listOf(span.start - 1, span.start, span.start, span.end)
            db.ingest(timestamps.mapIndexed { i, sent ->
                Item(sample.copy(message = "$i", mediaId = "f$i", sent = sent, edited = sent,
                    caption = "森林A2 海边", sender = "小蓝", fileName = "a\"%*_.mp4"))
            })
            for (text in listOf("森", "森林", "林a2", "小蓝", "图书", "\"%", "*_", "森林 小蓝")) {
                assertEquals(2, db.page(query.copy(text = text)).items.size)
            }
            assertTrue(db.page(query.copy(text = "\" OR *")).items.isEmpty())
            val first = db.page(query, count = 1)
            db.ingest(listOf(Item(sample.copy(message = "17", sent = span.start, edited = span.start))))
            val more = db.page(query, first.next, 10)
            assertEquals(1, more.items.size)
            assertNotEquals(first.items.single().video.rowId, more.items.single().video.rowId)
            assertEquals(3, db.page(query).items.size)
            val month = YearMonth.from(day)
            assertEquals(3, db.calendar(query, month, zone)[8]?.total)
            val utc = query.inZone(ZoneOffset.UTC)
            assertEquals(4, db.page(utc).items.size)
            assertEquals(4, db.calendar(utc, month, ZoneOffset.UTC)[8]?.total)
        }
    }

    @Test fun idx06EditedOriginWinsBeforeGroupingAndOldTokensDisappear() {
        Library(":memory:").use { db ->
            val other = sample.copy(chat = "chat_2", chatName = "乙群", sent = 1000, edited = 1000, caption = "旧说明")
            db.ingest(listOf(Item(sample), Item(other)))
            val edited = other.copy(caption = "新说明", edited = 9000)
            db.ingest(listOf(Item(edited)))
            assertTrue(db.page(Browse(text = "旧说明")).items.isEmpty())
            val hit = db.page(Browse(text = "新说明")).items.single()
            assertEquals(edited, hit.video)
            assertEquals(2, db.sources(hit.video.fileId).size)
            assertTrue(db.page(Browse.dialog(sample.dialogId).copy(text = "新说明")).items.isEmpty())
        }
    }
}
