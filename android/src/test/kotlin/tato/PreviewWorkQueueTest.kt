package tato

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PreviewWorkQueueTest {
    private fun queue(workers: Int = WALL_DECODERS): Pair<PreviewWorkQueue, CoroutineScope> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return PreviewWorkQueue(workers = workers, scope = scope) to scope
    }

    @Test
    fun concurrencyNeverExceedsTwoDecoders() = runBlocking {
        val (queue, scope) = queue()
        try {
            val current = AtomicInteger()
            val peak = AtomicInteger()
            queue.updateWindow(emptyList(), active = false)
            val gatedRuns = AtomicInteger()
            val results = (0 until 10).map { index ->
                async(Dispatchers.IO) {
                    queue.submit("video-$index", priority = POSTER_PRIORITY) {
                        gatedRuns.incrementAndGet()
                        1
                    }
                }
            }
            delay(100)
            assertEquals(0, queue.activeCount)
            assertEquals(0, gatedRuns.get(), "window tasks must wait while the wall is inactive")
            queue.updateWindow(emptyList(), active = true)
            val tasks = (0 until 10).map { index ->
                async {
                    queue.submit("run-$index", priority = 0) {
                        val now = current.incrementAndGet()
                        peak.updateAndGet { maxOf(it, now) }
                        delay(60)
                        current.decrementAndGet()
                        index
                    }
                }
            }
            val values = tasks.map { it.await() }
            assertEquals(10, values.toSet().size)
            assertTrue(peak.get() <= WALL_DECODERS, "peak decodes was ${peak.get()}")
            assertEquals(WALL_DECODERS, peak.get(), "expected parallel wall decodes")
            results.forEach { it.cancel() }
        } finally {
            queue.close()
            scope.cancel()
        }
    }

    @Test
    fun outOfWindowQueuedTasksAreDroppedAndRunningTaskIsCancelled() = runBlocking {
        val (queue, scope) = queue(workers = 1)
        val started = CountDownLatch(1)
        val hookCalled = CountDownLatch(1)
        val finishedSecond = AtomicInteger(0)
        try {
            queue.updateWindow(listOf("a", "b", "c"), active = true)
            val running = async(Dispatchers.IO) {
                queue.submit("a", priority = POSTER_PRIORITY) { token ->
                    token.onCancel { hookCalled.countDown() }
                    started.countDown()
                    try {
                        while (!token.cancelled) Thread.sleep(20)
                    } catch (_: InterruptedException) {
                    }
                    token.throwIfCancelled()
                    1
                }
            }
            assertTrue(started.await(2, TimeUnit.SECONDS), "first task must start inside active window")
            val dropped = async(Dispatchers.IO) { queue.submit("b", priority = POSTER_PRIORITY) { finishedSecond.incrementAndGet() } }
            val kept = async(Dispatchers.IO) { queue.submit("c", priority = POSTER_PRIORITY) { 3 } }
            delay(80)
            queue.updateWindow(listOf("c"), active = true)
            assertEquals(null, running.await())
            assertTrue(hookCalled.await(1, TimeUnit.SECONDS), "cancel hook (lease close) must run")
            assertEquals(0, finishedSecond.get(), "queued out-of-window task must never run")
            assertEquals(3, kept.await())
            assertTrue(dropped.isCompleted)
            dropped.cancel()
        } finally {
            queue.close()
            scope.cancel()
        }
    }

    @Test
    fun sameKeySubmissionsShareOneDecodeAndCancelAllAbortsForPlayback() = runBlocking {
        val (queue, scope) = queue()
        try {
            val executions = AtomicInteger()
            queue.updateWindow(listOf("same"), active = true)
            val first = async { queue.submit("same", priority = POSTER_PRIORITY) { delay(120); executions.incrementAndGet() } }
            delay(30)
            val second = async { queue.submit("same", priority = POSTER_PRIORITY) { delay(120); executions.incrementAndGet() } }
            first.await()
            second.await()
            assertEquals(1, executions.get())

            val latch = CountDownLatch(1)
            val longJob = async(Dispatchers.IO) {
                queue.submit("playing", priority = 0) { token ->
                    token.onCancel { latch.countDown() }
                    while (!token.cancelled) Thread.sleep(20)
                    1
                }
            }
            delay(40)
            queue.cancelAll()
            assertTrue(latch.await(1, TimeUnit.SECONDS))
            assertEquals(null, longJob.await())
        } finally {
            queue.close()
            scope.cancel()
        }
    }

    @Test
    fun smartPreviewOnlyRunsMotionForCenterTargets() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val queue = PreviewWorkQueue(scope = scope)
        try {
            val centerRan = AtomicInteger()
            val edgeRan = AtomicInteger()
            queue.updateWindow(
                listOf("edge", "c1", "c2", "c3"),
                active = true,
                motionVisibleKeys = listOf("c1", "c2", "c3")
            )
            val edgeJob = async(Dispatchers.IO) {
                queue.submit("s-edge", priority = FILMSTRIP_PRIORITY, rowId = "edge") {
                    edgeRan.incrementAndGet(); 1
                }
            }
            val c1Job = async(Dispatchers.IO) {
                queue.submit("s-c1", priority = FILMSTRIP_PRIORITY, rowId = "c1") {
                    centerRan.incrementAndGet(); 1
                }
            }
            assertEquals(1, c1Job.await())
            delay(150)
            assertEquals(0, edgeRan.get(), "non-center card must not decode filmstrip in smart preview")
            edgeJob.cancel()
        } finally {
            queue.close()
            scope.cancel()
        }
    }

    @Test
    fun sharpThumbnailGateOnlySkipsAdequateCovers() {
        assertFalse(isThumbnailSharpEnough(140, 250))
        assertFalse(isThumbnailSharpEnough(168, 300))
        assertFalse(isThumbnailSharpEnough(250, 140))
        assertFalse(isThumbnailSharpEnough(0, 300))
        assertFalse(isThumbnailSharpEnough(256, 143))
        assertFalse(isThumbnailSharpEnough(192, 359))
        assertTrue(isThumbnailSharpEnough(360, 192))
        assertTrue(isThumbnailSharpEnough(224, 224))
        assertTrue(isThumbnailSharpEnough(400, 225))
        assertTrue(isThumbnailSharpEnough(300, 300))
    }

    @Test
    fun latencyMetricsReportWindowPercentiles() {
        val metrics = PreviewLatencyMetrics(window = 30)
        var summary: String? = null
        for (i in 1..10) summary = metrics.record(i.toLong())
        assertEquals("n=10 total=10 p50=5ms p95=10ms", summary)
    }
}
