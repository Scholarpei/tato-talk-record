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
}
