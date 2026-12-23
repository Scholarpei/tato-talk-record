package tato

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer

class RangeTest {
    private val dir = Files.createTempDirectory("range").toFile()
    private val server = MockWebServer()
    private val length = 3L * 1024 * 1024 * 1024 + 21
    private val video = Video("id", "a", "title", "1", 10, size = length)
    private val cache = RangeCache(dir, capacity = BLOCK * 3L)

    @BeforeTest fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val span = parseRange(request.getHeader("Range"))
                val end = minOf(length - 1, span.end!!)
                return MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes " + span.start + "-" + end + "/" + length)
                    .setBody(Buffer().write(ByteArray((end - span.start + 1).toInt()) {
                        ((it + span.start) % 251).toByte()
                    }))
                    .setBodyDelay(90, TimeUnit.MILLISECONDS)
            }
        }
        server.start()
    }

    @AfterTest fun stop() {
        cache.close()
        server.shutdown()
        dir.listFiles().orEmpty().forEach(File::delete)
        dir.delete()
    }

    @Test fun randomAccessAndIndependentCancellation() {
        val url = server.url("/video").toString()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = ReadTicket()
            val second = ReadTicket()
            val one = pool.submit<Chunk> { cache.read(video, url, 9, first) }
            val two = pool.submit<Chunk> { cache.read(video, url, 10, second) }
            server.takeRequest(2, TimeUnit.SECONDS)
            first.cancel()
            val data = two.get(4, TimeUnit.SECONDS)
            assertEquals(1, server.requestCount)
            assertEquals(BLOCK, data.bytes.size)
            assertTrue(one.isDone || first.cancelled)
            assertEquals(21, cache.read(video, url, length - 3).bytes.size)
            assertEquals(2, server.requestCount)
            assertEquals(21, cache.read(video, url, length - 1).bytes.size)
            assertEquals(2, server.requestCount)
            assertFailsWith<IOException> { cache.read(video, url, BLOCK.toLong(), ReadTicket(0)) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun bridgeEnforcesExactRangesAndRevokesPlayback() {
        Bridge(cache).use { bridge ->
            val lease = bridge.lease(video, server.url("/clip").toString())
            val request = Request.Builder().url(lease.url)
                .header("Range", "bytes=262140-262162").build()
            network.newCall(request).execute().use { response ->
                assertEquals(206, response.code)
                assertEquals("bytes 262140-262162/$length", response.header("Content-Range"))
                assertContentEquals(ByteArray(23) { ((262140 + it) % 251).toByte() }, response.body!!.bytes())
            }
            assertEquals(2, server.requestCount)
            lease.close()
            network.newCall(request).execute().use { response -> assertEquals(404, response.code) }
        }
    }

    @Test fun badRangeAndUnboundedPreviewNeverBecomeValidBlocks() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/bad") MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 1-4/5").setBody("1234")
                else MockResponse().setBody("x".repeat(1000))
        }
        assertFailsWith<IOException> { cache.read(video, server.url("/bad").toString(), 0) }
        assertFailsWith<SequentialOnly> { cache.read(video, server.url("/none").toString(), BLOCK.toLong()) }
        assertEquals(0L, cache.size())
    }
}
