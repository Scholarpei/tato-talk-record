package tato

import java.io.File
import kotlin.test.*
import org.junit.Assume.assumeTrue

class MpvTest {
    @Test fun nativePlaybackCanSeekAndPause() {
        val binary = System.getenv("TATO_TEST_MPV")?.let { File(it) }
        val clip = System.getenv("TATO_TEST_CLIP")?.let { File(it) }
        assumeTrue("Supply a libmpv binary and a local test clip", binary?.isFile == true && clip?.isFile == true)
        Mpv(binary!!, null).use { player ->
            player.open(clip!!.absolutePath, 0)
            waitUntil { player.ms("time-pos") >= 500 }
            assertTrue(player.ms("duration") >= 4000)
            player.set("pause", "yes")
            waitUntil { player.get("pause") == "yes" }
            player.seek(3000)
            waitUntil { player.ms("time-pos") in 2800..3300 }
            player.toggle()
            waitUntil { player.ms("time-pos") > 3350 }
        }
    }

    private fun waitUntil(ready: () -> Boolean) {
        val until = System.nanoTime() + 10_000_000_000
        while (System.nanoTime() < until) {
            if (ready()) return
            Thread.sleep(50)
        }
        fail("libmpv did not reach the requested playback state")
    }
}
