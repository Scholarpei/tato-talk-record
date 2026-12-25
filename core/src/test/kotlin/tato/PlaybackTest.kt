package tato

import kotlin.test.*

class PlaybackTest {
    private fun session(duration: Long = 100000) =
        WatchSession(Video("a", "b", "测试", "c", 0, duration = duration), "")

    @Test fun countsOnlyForegroundPlayAndIgnoresJumps() {
        val watch = session()
        watch.sample(0, 0, false)
        watch.sample(6000, 0, true)
        watch.sample(7000, 1000, true)
        watch.sample(8000, 2000, false)
        watch.sample(9000, 95000, true, discontinuity = true)
        watch.sample(10000, 95000, false)
        assertEquals(2000L, watch.elapsed)
        assertFalse(watch.reached)
        watch.sample(16000, 95000, true)
        for (i in 1..3) watch.sample(16000L + i * 1000, 95000L + i * 1000, true)
        assertTrue(watch.checkpoint(true)!!.value)
        assertNull(watch.checkpoint(true))
    }

    @Test fun shortClipAndFastPlayback() {
        val short = session(4000)
        for (i in 0..4) short.sample(i * 800L, i * 800L, true)
        assertTrue(short.reached)
        val fast = session()
        for (i in 0..3) fast.sample(i * 1000L, i * 2000L, true, speed = 2f)
        assertFalse(fast.reached)
        assertEquals(3000, fast.elapsed)
    }

    @Test fun prioritizesCurrentAndLimitsWall() {
        assertTrue(PlaybackBudget.next(2700, true).isEmpty())
        assertTrue(PlaybackBudget.next(50000, true, seeking = true).isEmpty())
        assertEquals(listOf(1, 2), PlaybackBudget.next(26000, true).map { it.distance })
        assertEquals(3, PlaybackBudget.next(1000, true, currentComplete = true).size)
        val cards = (1..9).map { it.toString() }
        assertEquals(3, PlaybackBudget.previews(cards, ViewMode.SMART, false, true).size)
        assertEquals(9, PlaybackBudget.previews(cards, ViewMode.MOTION, false, true).size)
        assertTrue(PlaybackBudget.previews(cards, ViewMode.OFF, false, true).isEmpty())
        assertTrue(PlaybackBudget.previews(cards, ViewMode.MOTION, true, true).isEmpty())
    }
}
