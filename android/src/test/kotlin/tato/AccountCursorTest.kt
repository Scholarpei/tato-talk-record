package tato

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AccountCursorTest {
    @Test fun interruptedUpdateResumesBeforePublishingNewHighWatermark() {
        val before = ScanCursor(highWatermark = 100, deepOffset = 43)
        val interrupted = before.afterUpdate(NativeHistory(emptyList(), 201, 201, 400, 200))
        assertEquals(100L, interrupted.highWatermark)
        assertEquals(201L, interrupted.updateOffset)
        assertEquals(400L, interrupted.pendingHigh)
        assertFailsWith<IllegalStateException> {
            interrupted.afterUpdate(NativeHistory(emptyList(), 201, 201, 400, 200))
        }
        val complete = interrupted.afterUpdate(NativeHistory(emptyList(), 85, 85, 200, 116))
        assertEquals(before.copy(highWatermark = 400), complete)
    }

    @Test fun endOfHistoryCommitsPendingHighEvenWhenOldBoundaryWasRemoved() {
        val saved = ScanCursor(highWatermark = 5, pendingHigh = 13, updateOffset = 9)
        assertEquals(ScanCursor(highWatermark = 13), saved.afterUpdate(NativeHistory(emptyList(), 0, 0, 0, 0)))
    }

    @Test fun onlyConfirmedGapsRetireAndAWithdrawnFirstMessageSurvivesShortPages() {
        val dialog = TatoDialog("chat", 8, "测试对话", 99, 0, "", "tato:test")
        val first = Video(dialog.account, "chat_8", "测试对话", "10", 100, mediaId = "first")
        val control = first.copy(message = "11", sent = 200, mediaId = "other")
        val newer = first.copy(message = "12", sent = 300, mediaId = "last")
        val foreign = first.copy(account = "tato:other")
        Library(":memory:").use { db ->
            db.ingest(listOf(first, control, newer, foreign).map(::Item))
            val full = NativeHistory(listOf(Item(control)), 11, 11, 210, 200)
            val checks = mutableListOf<String>()
            assertEquals(0, reconcileTato(db, dialog, full) { video, witness ->
                checks.add(video.message)
                assertEquals(control, witness)
                false
            })
            assertEquals(listOf("12"), checks)
            val short = full.copy(scanned = 1, newestId = 11)
            assertEquals(1, reconcileTato(db, dialog, short) { video, witness ->
                video == first && witness == control
            })
            assertEquals(first.copy(unavailable = true), db.item(first.rowId)?.video)
            assertEquals(foreign, db.item(foreign.rowId)?.video)
            assertEquals(0, db.ingest(listOf(Item(first))))
            assertEquals(2, db.activeTato(first.chat, first.account).size)
            assertEquals(1, reconcileTato(db, dialog, observed = setOf("11")) { video, witness ->
                video == newer && witness == control
            })
            assertEquals(listOf(control), db.activeTato(first.chat, first.account))
        }
    }
}
