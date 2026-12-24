package tato

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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

    @Test fun adaptiveWindowStartsSlowAndBacksOffOnFailure() {
        val window = AdaptiveWindow(4)
        assertEquals(1, window.current)
        window.succeeded()
        assertEquals(2, window.current)
        window.succeeded()
        assertEquals(2, window.current)
        window.succeeded()
        assertEquals(4, window.current)
        window.failed()
        assertEquals(2, window.current)
        repeat(2) { window.succeeded() }
        assertEquals(3, window.current)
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
        val fetches = AtomicInteger()
        Bridge(cache) { _, _, offset, amount, _ ->
            assertEquals(0, offset % 4096, "Tato upload offsets must be 4096-byte aligned")
            fetches.incrementAndGet()
            bytes.copyOfRange(offset.toInt(), offset.toInt() + amount)
        }.use { bridge ->
            bridge.lease(source, "tato:tato-doc-1").use { lease ->
                val request = Request.Builder().url(lease.url).header("Range", "bytes=1000-1499").build()
                repeat(2) { network.newCall(request).execute().use { response ->
                    assertEquals(206, response.code)
                    assertEquals(500, response.body!!.bytes().size)
                } }
                assertEquals(1, lease.ticket.peakLanes)
                assertEquals(bytes.size.toLong(), lease.ticket.networkBytes)
            }
        }
        assertEquals(1, fetches.get())
        assertEquals(listOf(CachedSpan(0, bytes.size.toLong())), cache.cachedSpans(source))
        RangeCache(dir).use { reopened ->
            assertEquals(listOf(CachedSpan(0, bytes.size.toLong())), reopened.cachedSpans(source))
            Bridge(reopened) { _, _, _, _, _ ->
                fail("关闭并重新打开后不应再次读取网络")
            }.use { bridge ->
                bridge.lease(source, "tato:tato-doc-1").use { lease ->
                    val request = Request.Builder().url(lease.url).header("Range", "bytes=1000-1499").build()
                    network.newCall(request).execute().use { response ->
                        assertEquals(206, response.code)
                        assertEquals(500, response.body!!.bytes().size)
                    }
                    assertEquals(0, lease.ticket.peakLanes)
                    assertEquals(0L, lease.ticket.networkBytes)
                }
            }
        }
    }

    @Test fun personalPipelineUsesItsOwnBlockBoundary() {
        val bytes = ByteArray(PERSONAL_BLOCK * 3 + 123) { (it % 251).toByte() }
        val source = video.copy(account = "tato", mediaId = "tato-doc-2", size = bytes.size.toLong())
        val fetches = AtomicInteger()
        Bridge(cache) { _, _, offset, amount, _ ->
            assertEquals(0, offset % 4096, "Tato upload offsets must be 4096-byte aligned")
            fetches.incrementAndGet()
            bytes.copyOfRange(offset.toInt(), offset.toInt() + amount)
        }.use { bridge ->
            bridge.parallelism = 4
            bridge.lease(source, "tato:tato-doc-2").use { lease ->
                val request = Request.Builder().url(lease.url).header("Range", "bytes=0-").build()
                network.newCall(request).execute().use { response ->
                    assertEquals(206, response.code)
                    assertContentEquals(bytes, response.body!!.bytes())
                }
            }
        }
        assertEquals(4, fetches.get())
    }

    @Test fun personalBlockOffsetsStayUploadAligned() {
        assertEquals(0, PERSONAL_BLOCK % 4096)
        assertEquals(BLOCK, PERSONAL_BLOCK)
    }

    @Test fun personalSeekStartsInParallelAndCountsOnlyNetworkBytes() {
        val source = video.copy(account = "tato", mediaId = "tato-doc-3")
        val start = PERSONAL_BLOCK * 2400L
        val started = CountDownLatch(3)
        val fetches = AtomicInteger()
        Bridge(cache) { _, _, offset, amount, _ ->
            fetches.incrementAndGet()
            started.countDown()
            if (!started.await(2, TimeUnit.SECONDS)) throw IOException("Serialized startup")
            ByteArray(amount) { ((offset + it) % 251).toByte() }
        }.use { bridge ->
            bridge.parallelism = 3
            bridge.lease(source, "tato:tato-doc-3").use { lease ->
                val end = start + 2 * PERSONAL_BLOCK + 37
                val request = Request.Builder().url(lease.url).header("Range", "bytes=${start + 7}-$end").build()
                network.newCall(request).execute().use { response ->
                    assertEquals(206, response.code)
                    val data = response.body!!.bytes()
                    assertEquals(2 * PERSONAL_BLOCK + 31, data.size)
                    assertTrue(data.indices.all { data[it] == ((start + 7 + it) % 251).toByte() })
                }
                assertEquals(3, fetches.get())
                assertEquals(3, lease.ticket.peakLanes)
                assertEquals(0, lease.ticket.activeLanes)
                assertEquals(3L * PERSONAL_BLOCK, cache.received.get())
            }
        }
    }

    @Test fun persistedPersonalBlocksKeepPerVideoValidatorIdentity() {
        val first = video.copy(account = "tato", mediaId = "tato-doc-10", size = 1000)
        val second = video.copy(account = "tato", mediaId = "tato-doc-11", size = 1000)
        Bridge(cache) { target, _, _, _, _ ->
            ByteArray(1000) { if (target.mediaId.endsWith("10")) 11 else 22 }
        }.use { bridge ->
            for (source in listOf(first, second)) {
                bridge.lease(source, "tato:" + source.mediaId).use { lease ->
                    val request = Request.Builder().url(lease.url).header("Range", "bytes=0-999").build()
                    network.newCall(request).execute().use { response ->
                        assertEquals(206, response.code)
                        val expected = if (source == first) 11.toByte() else 22.toByte()
                        assertEquals(expected, response.body!!.bytes().first())
                    }
                }
            }
        }
        RangeCache(dir).use { reopened ->
            assertEquals(11.toByte(), reopened.cached(first, 0)?.bytes?.first())
            assertEquals(22.toByte(), reopened.cached(second, 0)?.bytes?.first())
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
