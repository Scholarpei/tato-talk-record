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

    @Test fun bridgeReadsPersonalSourceRangesWithoutDownloadingWholeVideo() {
        val bytes = ByteArray(200_000) { (it % 251).toByte() }
        val source = video.copy(account = "tato", mediaId = "tato-doc-1", size = bytes.size.toLong())
        Bridge(cache) { target, _, offset, _ ->
            Chunk(offset, target.size, bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + 4096)), "v1")
        }.use { bridge ->
            bridge.lease(source, "tato:tato-doc-1").use { lease ->
                val request = Request.Builder().url(lease.url).header("Range", "bytes=1000-1499").build()
                network.newCall(request).execute().use { response ->
                    assertEquals(206, response.code)
                    assertEquals(500, response.body!!.bytes().size)
                }
            }
        }
    }

    @Test fun parallelPipelinesReturnOrderedBytesAndStopAtRequestedEnd() {
        Bridge(cache).use { bridge ->
            for (lanes in listOf(1, 2, 4)) {
                bridge.parallelism = lanes
                cache.clear()
                val before = server.requestCount
                bridge.lease(video, server.url("/clip").toString()).use { lease ->
                    val end = BLOCK * 7 + 421
                    val request = Request.Builder().url(lease.url).header("Range", "bytes=271-" + end).build()
                    network.newCall(request).execute().use { response ->
                        assertEquals(206, response.code)
                        val bytes = response.body!!.bytes()
                        assertEquals(end - 270, bytes.size)
                        assertTrue(bytes.indices.all { bytes[it] == ((it + 271) % 251).toByte() })
                        assertEquals(8, server.requestCount - before)
                    }
                }
            }
        }
    }

    @Test fun persistedBlocksCannotMixWithAChangedEntity() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val first = parseRange(request.getHeader("Range")).start
                return MockResponse().setResponseCode(206)
                    .setHeader("ETag", if (first == 0L) "\"v1\"" else "\"v2\"")
                    .setHeader("Content-Range", "bytes " + first + "-" + (first + BLOCK - 1) + "/" + length)
                    .setBody(Buffer().write(ByteArray(BLOCK)))
            }
        }
        val url = server.url("/file").toString()
        cache.read(video, url, 0)
        RangeCache(dir).use { reopened ->
            reopened.read(video, url, 0)
            assertFailsWith<SourceChanged> { reopened.read(video, url, BLOCK.toLong()) }
            assertEquals(2, server.requestCount)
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
