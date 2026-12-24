package tato

import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class IndexQueueTest {
    private val groups = (1L..3L).map { TatoDialog("chat", it, "组$it", 20, 0, "", "tato:test") }
    private val end = CatalogPage(emptyList(), 0, 0, 0, 0)

    @Test fun idx01TruncatedHeadMustRecoverOrFailBeforeCommittingCoverage() {
        val group = groups.first()
        val widths = mutableListOf<Int>()
        val result = checkedHistory(group, 0, 3) { width ->
            widths += width
            if (width == 3) end else CatalogPage(listOf(row(group, 20)), 20, 20, 20, 1, 20000)
        }
        assertEquals(listOf(3,200), widths)
        assertEquals(20, result.newestId)
        assertFailsWith<SourceFailure> { checkedHistory(group, 0, 200) { end } }
        assertEquals(end, checkedHistory(group, 20, 200) { end })
    }

    private fun row(group: TatoDialog, id: Long) = Item(Video(group.account, "chat_${group.peerId}",
        group.title, id.toString(), id * 1000))

    @Test fun idx01FirstPageBrowsableRetryOnlyFailedPeerAndPreemptBetweenPages() = runBlocking {
        Library(":memory:").use { db ->
            val calls = mutableListOf<Long>()
            var fail = true
            var playing = true
            val queue = IndexQueue(db, { group, offset ->
                check(!playing)
                calls.add(group.peerId)
                if (group == groups[1] && fail) throw SourceFailure("NETWORK_OR_PROTOCOL")
                when (offset) {
                    0L -> CatalogPage(listOf(row(group, 20)), 20, 20, 20, 1, 20000)
                    20L -> CatalogPage(emptyList(), 18, 18, 19, 2, 18000)
                    18L -> CatalogPage(emptyList(), 16, 16, 17, 2, 16000)
                    16L -> CatalogPage(listOf(row(group, 10)), 10, 10, 15, 6, 10000)
                    else -> end
                }
            }, { _, _ -> false }, { 30000L })
            for (group in groups) {
                queue.add(group, db.startCatalog(CatalogTask(group.dialogId, group.account,
                    TimeRange(0,30000)), 30000))
            }
            var yields = 0
            queue.run({ Browse() }, {
                if (playing) { yields++; playing = false; true } else false
            }) { dialog, result ->
                if (result.added > 0 && calls.size == 1) {
                    assertEquals(row(dialog, 20).video, db.page().items.single().video)
                    playing = true
                }
            }
            assertEquals(2, yields)
            assertEquals(listOf(1L,2L,3L), calls.take(3))
            assertEquals(4, db.page().items.size)
            val failed = db.catalogTask(groups[1].dialogId)!!
            assertEquals(ScanState.OFFLINE, failed.state)
            assertEquals(60000L, failed.retryAt)
            fail = false
            calls.clear()
            queue.add(groups[1], db.startCatalog(failed, 60000))
            queue.run({ Browse() }, { false }) { _, _ -> }
            assertEquals(setOf(2L), calls.toSet())
            assertEquals(6, db.page().items.size)
            assertTrue(db.catalogTasks(groups[0].account).all { it.gaps.isEmpty() })
        }
    }

    @Test fun idx03RequestedDialogGetsNextBackfillAndEmptyDaysWaitForCoverage() = runBlocking {
        Library(":memory:").use { db ->
            val calls = mutableListOf<Long>()
            val queue = IndexQueue(db, { group, offset ->
                calls += group.peerId
                if (offset == 0L) CatalogPage(emptyList(), 20, 20, 20, 1, 20000) else end
            }, { _, _ -> false }, { 30000 })
            val date = TimeRange(1000, 2000)
            for (group in groups) {
                val task = db.startCatalog(CatalogTask(group.dialogId, group.account, TimeRange(0,30000)), 30000)
                assertTrue(task.pending(date, 30000))
                queue.add(group, task)
            }
            val query = Browse.dialog(groups.last().dialogId).copy(since = date.start, until = date.end)
            queue.run({ query }, { false }) { _, _ -> }
            assertEquals(listOf(1L,2L,3L,3L), calls.take(4))
            assertFalse(db.catalogTask(groups.last().dialogId)!!.pending(date, 30000))
            assertTrue(db.page(query).items.isEmpty())
        }
    }

    @Test fun failedAuthorizationAndFloodWaitHaveDistinctRecoveryStates() {
        Library(":memory:").use { db ->
            val group = groups.first()
            val task = db.startCatalog(CatalogTask(group.dialogId, group.account, TimeRange(0,10)), 10)
            val login = scanFailure(db, task, "SESSION_MISSING", 10)
            assertTrue(login.needsLogin)
            val limited = scanFailure(db, db.startCatalog(login, 30), "FLOOD_WAIT_42", 30)
            assertFalse(limited.needsLogin)
            assertEquals(42030, limited.retryAt)
        }
    }

    @Test fun updateDaysRoundsUpAcrossLocalMidnight() {
        val zone = ZoneId.of("Asia/Shanghai")
        val latest = LocalDate.of(2026, 12, 23).atTime(23, 0).atZone(zone).toInstant().toEpochMilli()
        val now = LocalDate.of(2026, 12, 24).atTime(1, 0).atZone(zone).toInstant().toEpochMilli()
        assertEquals(2, updateDays(latest, now, zone))
        assertEquals(1, updateDays(now, now, zone))
        assertEquals(30, updateDays(0L, now, zone))
    }
}
