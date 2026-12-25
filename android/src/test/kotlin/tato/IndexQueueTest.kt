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
        val short = CatalogPage(listOf(row(group, 10)), 10, 10, 10, 3, 10000)
        val requests = mutableListOf<Pair<Long, Int>>()
        val result = checkedHistory(group, 0, 200) { offset, width ->
            requests += offset to width
            if (width == 200) short else CatalogPage(listOf(row(group, 20)), 20, 20, 20, 1, 20000)
        }
        assertEquals(listOf(0L to 200, 0L to 1), requests)
        assertEquals(20, result.newestId)
        assertFailsWith<SourceFailure> { checkedHistory(group, 0, 200) { _, _ -> short } }
        assertEquals(short, checkedHistory(group, 20, 200) { _, _ -> short })

        // A channel whose history is empty for this account still has a high
        // pts (topMessage) in the dialog list. Its empty vector is final.
        val offsets = mutableListOf<Long>()
        val recovered = checkedHistory(group, 0, 200) { offset, _ ->
            offsets += offset
            offsets.let { end }
        }
        assertEquals(listOf(0L), offsets)
        assertTrue(recovered.ended)
    }

    private fun row(group: TatoDialog, id: Long) = Item(Video(group.account, "chat_${group.peerId}",
        group.title, id.toString(), id * 1000))

    @Test fun idx01FirstPageBrowsableRetryOnlyFailedPeerAndPreemptBetweenPages() = runBlocking {
        Library(":memory:").use { db ->
            val calls = mutableListOf<Long>()
            var fail = true
            var playing = true
            val queue = IndexQueue(db, { group, offset, _ ->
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
            val queue = IndexQueue(db, { group, offset, _ ->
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

    private fun backfillPage(group: TatoDialog, vararg ids: Long, filtered: Boolean = false) =
        CatalogPage(ids.map { row(group, it) }, ids.min(), ids.min(), 19, ids.size, ids.min() * 1000, filtered = filtered)

    @Test fun filteredBackfillIsReplacedWhenTheControlPageFindsAMissingVideo() = runBlocking {
        Library(":memory:").use { db ->
            val group = groups.first()
            val calls = mutableListOf<Pair<Long, Boolean>>()
            var disabled = 0
            val queue = IndexQueue(db, { dialog, offset, raw ->
                calls += offset to raw
                when {
                    offset == 0L -> CatalogPage(listOf(row(dialog, 20)), 20, 20, 20, 1, 20000)
                    offset == 10L -> end
                    raw -> backfillPage(dialog, 10, 12)
                    else -> backfillPage(dialog, 10, filtered = true)
                }
            }, { _, _ -> false }, { 30000L }, { disabled++ })
            queue.add(group, db.startCatalog(CatalogTask(group.dialogId, group.account, TimeRange(0, 30000)), 30000))
            val stats = queue.run({ Browse() }, { false }) { _, _ -> }
            assertEquals(listOf(0L to false, 20L to false, 20L to true, 20L to true, 10L to true), calls)
            assertEquals(1, disabled)
            assertEquals(3, stats.pages)
            assertEquals(0, stats.filtered)
            assertEquals(setOf(10L, 12L, 20L), db.page().items.map { it.video.message.toLong() }.toSet())
            assertTrue(db.catalogTask(group.dialogId)!!.gaps.isEmpty())
        }
    }

    @Test fun oneControlPageTrustsLaterFilteredPages() = runBlocking {
        Library(":memory:").use { db ->
            val group = groups.first()
            val calls = mutableListOf<Pair<Long, Boolean>>()
            val queue = IndexQueue(db, { dialog, offset, raw ->
                calls += offset to raw
                when {
                    offset == 0L -> CatalogPage(listOf(row(dialog, 20)), 20, 20, 20, 1, 20000)
                    offset == 10L -> end
                    raw -> backfillPage(dialog, 10, 12)
                    else -> backfillPage(dialog, 10, 12, filtered = true)
                }
            }, { _, _ -> false }, { 30000L }, { fail("fast history must stay enabled") })
            queue.add(group, db.startCatalog(CatalogTask(group.dialogId, group.account, TimeRange(0, 30000)), 30000))
            val stats = queue.run({ Browse() }, { false }) { _, _ -> }
            assertEquals(listOf(0L to false, 20L to false, 20L to true, 10L to false), calls)
            assertEquals(3, stats.pages)
            assertEquals(1, stats.filtered)
            assertEquals(setOf(10L, 12L, 20L), db.page().items.map { it.video.message.toLong() }.toSet())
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

            for (code in listOf("CHANNEL_PRIVATE", "CHAT_FORBIDDEN", "USER_BANNED_IN_CHANNEL")) {
                val gone = scanFailure(db, db.startCatalog(task, 100), code, 100)
                assertEquals(ScanState.GONE, gone.state)
                assertEquals(ScanError.GONE, gone.error)
                assertFalse(gone.runnable)
                assertFalse(gone.needsLogin)
                // Round-trip through SQLite keeps the GONE state.
                assertEquals(gone, db.catalogTask(group.dialogId))
            }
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
