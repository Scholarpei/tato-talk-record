package tato

import java.io.File
import java.io.IOException
import java.net.InetAddress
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
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    private fun mediaUrl(path: String) = server.url(path).newBuilder().host("127.0.0.1").build().toString()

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

    @Test fun fiveCachedSpansNeverSubstituteForMissingBytesOrAnotherVersion() {
        val data = ByteArray(BLOCK * 16 + 3) { (it % 239).toByte() }
        val a = video.copy(account = "tato:a", mediaId = "tato-doc-1", version = 100, size = data.size.toLong())
        val b = a.copy(message = "2", version = 200)
        val c = a.copy(account = "tato:b")
        val otherVersion = a.copy(referenceVersion = 1)
        val folder = File(dir, "proofs")
        RangeCache(folder, capacity = data.size.toLong() * 3).use { ranges ->
            fun fill(v: Video, block: Int) {
                ranges.readDirect(v, "tato:" + v.mediaId, block.toLong() * BLOCK) { start, amount, _ ->
                    data.copyOfRange(start.toInt(), start.toInt() + amount)
                }
            }
            for (i in 16 downTo 0) if (i == 2) fill(b, i) else fill(a, i)
            val partial = ranges.fingerprints(a).single()
            assertEquals("sample-v2", partial.type)
            assertEquals(5, partial.coverage.split('|').size)
            assertEquals(a.size, partial.length)
            assertEquals(a.rowId, partial.origin)
            assertTrue(ranges.fingerprints(b).isEmpty())
            assertNull(ranges.cached(c, 0))
            assertNull(ranges.cached(otherVersion, 0))
            fill(a, 2)
            val before = ranges.received.get()
            val full = ranges.fingerprints(a).single { it.type == "sha256" }
            assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(data).hex(), full.value)
            assertEquals("0+" + a.size, full.coverage)
            assertEquals(before, ranges.received.get())
            var checks = 0
            assertTrue(ranges.fingerprints(a) { ++checks < 13 }.none { it.type == "sha256" })
            assertTrue(checks >= 13)
            val tail = File(folder, "direct-" + a.fileId + "-" + 16L * BLOCK + ".block")
            java.io.RandomAccessFile(tail, "rw").use { it.setLength(it.length() - 1) }
            assertTrue(ranges.fingerprints(a).none { it.type == "sha256" })
            assertEquals(before, ranges.received.get())
        }
    }

    @Test fun sparseSamplesMergeLargeVersionsEvenWhenCacheHoldsOnlyThreeBlocks() {
        val a = video.copy(account = "tato:scope", mediaId = "doc", version = 100, duration = 90000)
        val b = a.copy(chat = "b", version = 101)
        val different = b.copy(message = "3", mediaId = "other")
        val requests = mutableListOf<Pair<String, Long>>()
        Library(":memory:").use { db ->
            db.ingest(listOf(a, b, different, b.copy(account = "tato:other"), b.copy(size = length - 1)).map(::Item))
            db.act(listOf(a.fileId), Action.FAVORITE)
            val media = MediaAccess(db, cache, { null }, personalSource = { "tato:" + it.mediaId },
                personalReader = { v, offset, amount, _ ->
                    requests.add(v.fileId to offset)
                    ByteArray(amount) { i -> ((offset + i) % 251).toByte() }.also {
                        if (v == different && offset == length / 2 / BLOCK * BLOCK) it[0]++
                    }
                })
            assertEquals(listOf(a, b, different), db.sampleTargets(a))
            assertTrue(media.sample(a, online = false).isEmpty())
            assertTrue(requests.isEmpty())
            val proofs = db.sampleTargets(a).map { media.sample(it, online = true).single() }
            assertTrue(proofs.all { it.type == SAMPLE && it.coverage.split('|').size == 5 })
            assertEquals(listOf(5, 5, 5), requests.groupBy { it.first }.values.map { it.size })
            assertTrue(requests.any { it.second > Int.MAX_VALUE })
            assertTrue(cache.received.get() <= 15L * BLOCK)
            assertFalse(cache.covers(a))
            db.storeFingerprints(proofs)
            assertEquals(db.contentOf(a.fileId), db.contentOf(b.fileId))
            assertNotEquals(db.encodingOf(a.fileId), db.encodingOf(b.fileId))
            assertNotEquals(db.contentOf(a.fileId), db.contentOf(different.fileId))
            assertTrue(db.card(b.rowId)!!.favorite)
            assertEquals(SAMPLE, db.relationEvidence().single().algorithm)
            assertTrue(db.sampleTargets(a).isEmpty())
            db.relate(a.fileId, b.fileId, false)
            db.storeFingerprints(proofs)
            assertFalse(db.card(b.rowId)!!.favorite)
            assertNotEquals(db.contentOf(a.fileId), db.contentOf(b.fileId))
        }
    }

    @Test fun posterSamplesUseByteOffsetsForNineteenSecondsAndCoalesceTinyFiles() {
        val clip = video.copy(account = "tato:test", mediaId = "doc", duration = 19_000, size = 5_747_880)
        val tiny = clip.copy(message = "2", size = 19_000)
        Library(":memory:").use { db ->
            db.ingest(listOf(Item(clip), Item(tiny)))
            val offsets = mutableListOf<Long>()
            val media = MediaAccess(db, cache, { null }, personalSource = { "tato:doc" },
                personalReader = { _, start, amount, _ ->
                    offsets.add(start / BLOCK)
                    ByteArray(amount) { (start + it).toByte() }
                })
            assertEquals(SAMPLE, media.sample(clip, online = true).single().type)
            assertEquals(listOf(0L, 5L, 10L, 15L, 21L), offsets)
            assertEquals(1_291_432L, cache.received.get())
            assertEquals(1_291_432L, cache.traffic.snapshot().getValue(TrafficKind.SIMILARITY))
            offsets.clear()
            val full = media.sample(tiny, online = true)
            assertEquals(listOf(0L), offsets)
            assertEquals(listOf(SAMPLE, "sha256"), full.map { it.type })
            assertEquals(full.first().value, full.last().value)
        }
    }

    @Test fun posterSamplesYieldToPlaybackAndResumeFromCache() {
        val target = video.copy(account = "tato:scope", mediaId = "doc")
        Library(":memory:").use { db ->
            db.ingest(listOf(Item(target)))
            val offsets = mutableListOf<Long>()
            val media = MediaAccess(db, cache, { null }, personalSource = { "tato:doc" },
                personalReader = { _, start, amount, _ ->
                    offsets.add(start)
                    ByteArray(amount)
                })
            var interrupted = false
            assertTrue(media.sample(target, online = true) {
                if (!interrupted && offsets.size == 2) {
                    interrupted = true
                    media.prioritizePlayback()
                }
                !interrupted
            }.isEmpty())
            assertEquals(2, offsets.size)
            assertEquals(SAMPLE, media.sample(target, online = true).single().type)
            assertEquals((0L..4L).map { it * (length - 1) / BLOCK / 4 * BLOCK }, offsets)
        }
    }

    @Test fun equalSamplesWithDifferentInteriorStayCandidatesAndSmallSpansAreCoalesced() {
        val bytes = ByteArray(14 * BLOCK) { 17 }
        val a = video.copy(account = "tato:scope", size = bytes.size.toLong(), mediaId = "tato-doc-a")
        val b = a.copy(message = "2", mediaId = "tato-doc-b")
        RangeCache(File(dir, "proofs"), 10L * 1024 * 1024).use { ranges ->
            for (v in listOf(a, b)) {
                if (v == b) bytes[BLOCK * 2] = 84
                for (i in 0..13) ranges.readDirect(v, "tato:" + v.mediaId, i.toLong() * BLOCK) { start, size, _ ->
                    bytes.copyOfRange(start.toInt(), start.toInt() + size)
                }
            }
            val before = ranges.received.get()
            val proofs = listOf(a, b).flatMap { ranges.fingerprints(it) }
            assertEquals(1, proofs.filter { it.type == "sample-v2" }.map { it.value }.distinct().size)
            assertEquals(2, proofs.filter { it.type == "sha256" }.map { it.value }.distinct().size)
            Library(":memory:").use { db ->
                db.ingest(listOf(Item(a), Item(b)))
                db.storeFingerprints(proofs.filter { it.type == LEGACY_SAMPLE })
                assertEquals(1, db.page().items.size)
                db.storeFingerprints(proofs.filter { it.type == "sha256" })
                assertEquals(2, db.page().items.size)
                assertFalse(db.candidates().single().combined)
                assertContains(db.candidates().single().conflict, "哈希冲突")
            }
            assertEquals(before, ranges.received.get())
            val small = a.copy(size = 190001)
            ranges.readDirect(small, "tato:" + a.mediaId, 0) { _, amount, _ -> ByteArray(amount) }
            val compact = ranges.fingerprints(small)
            assertTrue(compact.all { it.coverage == "0+190001" })
            assertEquals(2, compact.size)
        }
    }

    @AfterTest fun stop() {
        cache.close()
        server.shutdown()
        dir.listFiles().orEmpty().forEach(File::delete)
        dir.delete()
    }

    @Test fun randomAccessAndIndependentCancellation() {
        val url = mediaUrl("/video")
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
            assertEquals(BLOCK + 21L, cache.traffic.snapshot().values.sum())
            assertFailsWith<IOException> { cache.read(video, url, BLOCK.toLong(), ReadTicket(0)) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun playbackPosterAndPreviewCountOnlyTheOriginalReader() {
        Library(":memory:").use { library ->
            val media = MediaAccess(library, cache, { null })
            val poster = media.previewTicket(true, kind = TrafficKind.POSTER)
            val preview = media.previewTicket(true)
            val url = mediaUrl("/clip")
            cache.read(video, url, length - 1, poster)
            cache.read(video, url, length - 1, preview)
            cache.read(video, url, 0, preview)
            cache.read(video, url, BLOCK.toLong())
            val totals = cache.traffic.snapshot()
            assertEquals(21L, totals.getValue(TrafficKind.POSTER))
            assertEquals(BLOCK.toLong(), totals.getValue(TrafficKind.PREVIEW))
            assertEquals(BLOCK.toLong(), totals.getValue(TrafficKind.PLAYBACK))
            assertEquals(21L, cache.traffic.cacheHits.get())
            assertEquals(cache.received.get(), totals.values.sum())
            media.finishPreview(poster)
            media.finishPreview(preview)
        }
    }

    @Test fun nextVideoPrefetchChargesItsOwnTransferAndPlaybackReusesIt() {
        val clip = video.copy(account = "tato:scope", mediaId = "doc")
        Library(":memory:").use { library ->
            library.ingest(listOf(Item(clip)))
            val started = CountDownLatch(1)
            MediaAccess(library, cache, { null }, personalSource = { "tato:doc" },
                personalReader = { _, _, amount, _ -> started.countDown(); ByteArray(amount) }).use { media ->
                media.preload(listOf(clip), listOf(Preload(1, 1000, BLOCK)))
                assertTrue(started.await(3, TimeUnit.SECONDS))
                cache.readDirect(clip, "tato:doc", 0) { _, _, _ -> error("重复下载") }
                val totals = cache.traffic.snapshot()
                assertEquals(BLOCK.toLong(), totals.getValue(TrafficKind.PREFETCH))
                assertEquals(0L, totals.getValue(TrafficKind.PLAYBACK))
            }
        }
    }

    @Test fun syncCountsActualRequestAndResponsePayloads() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("成功")
        }
        Library(":memory:").use { library ->
            val client = SyncClient(library, Pairing(mediaUrl("/"), "token", newLibraryKey(), "gen", true))
            client.backup()
            assertEquals(8L, library.traffic.snapshot().getValue(TrafficKind.SYNC))
        }
    }

    @Test fun bridgeEnforcesExactRangesAndRevokesPlayback() {
        Bridge(cache).use { bridge ->
            val lease = bridge.lease(video, mediaUrl("/clip"))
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

    @Test fun bridgeAbortClosesPendingPersonalSocketsAndUnblocksConsumers() {
        val entered = java.util.concurrent.CountDownLatch(8)
        val blockers = java.util.concurrent.CountDownLatch(1)
        val source = video.copy(account = "tato", mediaId = "tato-doc-abort", size = BLOCK * 16L)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        Bridge(cache) { _, _, offset, amount, _ ->
            entered.countDown()
            blockers.await(2, java.util.concurrent.TimeUnit.SECONDS)
            ByteArray(amount) { ((offset + it) % 251).toByte() }
        }.use { bridge ->
            val lease = bridge.lease(source, "tato:tato-doc-abort", sequential = false)
            val futures = (0 until 8).map { index ->
                pool.submit<ByteArray> {
                    val request = Request.Builder().url(lease.url).header("Range", "bytes=${index * BLOCK}-").build()
                    runCatching { network.newCall(request).execute().use { it.body!!.bytes() } }.getOrElse { byteArrayOf() }
                }
            }
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS), "16-client bridge pool must serve >6 concurrent preview requests")
            lease.close()
            blockers.countDown()
            futures.forEach { it.get(2, java.util.concurrent.TimeUnit.SECONDS) }
            assertTrue(lease.ticket.cancelled)
            pool.shutdownNow()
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

    @Test fun withdrawnOriginsPreferLiveAndOnlyExplicitPlaybackProbesEachRetainedReference() {
        val a = video.copy(account = "tato:one", mediaId = "doc", size = 1000, caption = "original")
        val b = a.copy(chat = "b", sent = 11)
        val calls = mutableListOf<String>()
        Library(":memory:").use { db ->
            db.selectTatoAccount(a.account)
            db.ingest(listOf(Item(a, poster = "local.jpg"), Item(b)))
            db.retire(listOf(a))
            db.act(listOf(a.fileId), Action.FAVORITE)
            MediaAccess(db, cache, { null }, personalSource = { "tato:doc" }, retainedSource = {
                calls += it.rowId
                if (it.rowId == b.rowId) "tato:doc" else null
            }).use { media ->
                assertEquals(b, media.locate(a, allowRetained = true)?.first)
                assertEquals("local.jpg", media.address(a, poster = true))
                assertNull(media.address(a))
                db.retire(listOf(b))
                assertNull(media.locate(a))
                assertTrue(calls.isEmpty())
                assertEquals(b.rowId, media.locate(a, allowRetained = true)?.first?.rowId)
                assertEquals(listOf(a.rowId, b.rowId), calls)
                assertNull(media.locate(a, setOf(b.rowId), allowRetained = true))
                assertEquals(2, db.sources(a.fileId).count { it.unavailable })
                assertEquals(a.caption, db.item(a.rowId)?.video?.caption)
                assertTrue(db.page().items.single().favorite)
                db.selectTatoAccount("tato:two")
                assertNull(media.locate(a, allowRetained = true))
                assertNull(media.address(a, poster = true))
                assertEquals(3, calls.size)
            }
        }
    }

    @Test fun withdrawnCacheNeedsEveryBlockAndChecksIntegrityBeforeServingRanges() {
        val source = video.copy(account = "tato:one", mediaId = "doc", size = BLOCK + 97L)
        Library(":memory:").use { db ->
            db.selectTatoAccount(source.account)
            db.ingest(listOf(Item(source)))
            db.retire(listOf(source))
            MediaAccess(db, cache, { null }).use { media ->
                fun fill(offset: Long) = cache.readDirect(source, "tato:doc", offset) { start, size, _ ->
                    ByteArray(size) { ((start + it) % 251).toByte() }
                }
                fill(0)
                assertNull(media.locate(source, allowRetained = true))
                fill(BLOCK.toLong())
                val total = cache.received.get()
                assertNull(media.locate(source))
                assertFalse(cache.covers(source.copy(account = "tato:two")))
                assertFalse(cache.covers(source.copy(referenceVersion = 3)))
                val (actual, address) = checkNotNull(media.locate(source, allowRetained = true))
                assertTrue(actual.unavailable)
                assertEquals("cache:", address)
                Bridge(cache).use { bridge ->
                    bridge.lease(actual, address).use { lease ->
                        val start = BLOCK - 19
                        val request = Request.Builder().url(lease.url).header("Range", "bytes=$start-").build()
                        network.newCall(request).execute().use { response ->
                            assertEquals(206, response.code)
                            assertContentEquals(ByteArray(116) { ((start + it) % 251).toByte() }, response.body!!.bytes())
                        }
                        val first = File(dir, "direct-" + source.fileId + "-0.block")
                        first.writeBytes(first.readBytes().apply { this[lastIndex] = 42 })
                        network.newCall(request).execute().use { assertEquals(502, it.code) }
                        assertNull(media.locate(source, allowRetained = true))
                        assertEquals(0L, lease.ticket.networkBytes)
                    }
                }
                assertEquals(total, cache.received.get())
                cache.clearPersonal()
                assertTrue(cache.cachedSpans(source).isEmpty())
            }
        }
    }

    @Test fun fullCacheEvictsLeastRecentlyReadBlockEvenAfterSpanQueries() {
        fun fill(index: Int) = cache.readDirect(video, "tato:doc", index * BLOCK.toLong()) { _, size, _ ->
            ByteArray(size)
        }
        fill(0)
        fill(1)
        assertNotNull(cache.cached(video, 0))
        assertEquals(listOf(CachedSpan(0, 2L * BLOCK)), cache.cachedSpans(video))
        fill(2)
        assertNull(cache.cached(video, BLOCK.toLong()))
        assertNotNull(cache.cached(video, 0))
        assertNotNull(cache.cached(video, 2L * BLOCK))
        assertEquals(dir.listFiles()!!.filter { it.extension == "block" }.sumOf { it.length() }, cache.size())
        assertTrue(cache.size() <= BLOCK * 3L)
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
                bridge.lease(video, mediaUrl("/clip")).use { lease ->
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
        val url = mediaUrl("/file")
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
        assertFailsWith<IOException> { cache.read(video, mediaUrl("/bad"), 0) }
        assertFailsWith<SequentialOnly> { cache.read(video, mediaUrl("/none"), BLOCK.toLong()) }
        assertEquals(0L, cache.size())
    }
}
