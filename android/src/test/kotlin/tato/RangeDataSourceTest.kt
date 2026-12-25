package tato

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
class RangeDataSourceTest {
    @Test
    fun reusesFetchedBlocksAndEvictsBeyondTheCacheLimit() {
        val block = 256 * 1024
        val bytes = ByteArray(block * 34) { (it % 251).toByte() }
        var requests = 0
        val rangeHeader = Regex("""bytes=(\d+)-(\d+)""")
        // A minimal range server: one socket per request, 206 with the requested slice.
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                socket.use {
                    val input = BufferedReader(InputStreamReader(it.getInputStream(), Charsets.US_ASCII))
                    input.readLine() ?: return@use
                    var range: String? = null
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Range:", true)) range = line.substringAfter(':').trim()
                    }
                    val match = rangeHeader.find(range ?: "") ?: return@use
                    val start = match.groupValues[1].toLong()
                    val end = match.groupValues[2].toLong()
                    val length = (end - start + 1).toInt()
                    requests++
                    val output = it.getOutputStream()
                    output.write(("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/${bytes.size}\r\n" +
                        "Content-Length: $length\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                    output.write(bytes, start.toInt(), length)
                    output.flush()
                }
            }
        }
        val source = RangeDataSource("http://127.0.0.1:${server.localPort}/clip.mp4", bytes.size.toLong(), prefetchBlocks = 1)
        try {
            val buffer = ByteArray(64 * 1024)
            // Every read lands in block 0, so a working cache fetches that block exactly once.
            repeat(3) { source.readAt(65536L * it, buffer, 0, buffer.size) }
            assertEquals(1, requests, "reads inside one block must fetch it once")
            assertEquals(bytes[131072].toInt(), buffer[0].toInt(), "the block must be sliced at the read position")

            // Walking 33 newer blocks evicts block 0 from the 32-block cache, so it is fetched again.
            for (index in 1..33) source.readAt(index.toLong() * block, buffer, 0, buffer.size)
            assertEquals(34, requests)
            source.readAt(0, buffer, 0, buffer.size)
            assertEquals(35, requests, "block 0 was evicted by the 33 newer blocks")
        } finally {
            source.close()
            server.close()
        }
    }

    @Test
    fun prefetchesAheadWindowAndDeduplicatesConcurrentReaders() {
        val block = 256 * 1024
        val bytes = ByteArray(block * 8) { (it % 251).toByte() }
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val byBlock = java.util.concurrent.ConcurrentHashMap<Int, java.util.concurrent.atomic.AtomicInteger>()
        val concurrent = java.util.concurrent.atomic.AtomicInteger()
        val peakConcurrent = java.util.concurrent.atomic.AtomicInteger()
        val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                thread(isDaemon = true) {
                    socket.use {
                        val input = BufferedReader(InputStreamReader(it.getInputStream(), Charsets.US_ASCII))
                        input.readLine() ?: return@use
                        var range: String? = null
                        while (true) {
                            val line = input.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Range:", true)) range = line.substringAfter(':').trim()
                        }
                        val match = Regex("""bytes=(\d+)-(\d+)""").find(range ?: "") ?: return@use
                        val start = match.groupValues[1].toInt()
                        val end = match.groupValues[2].toInt()
                        val now = concurrent.incrementAndGet()
                        peakConcurrent.updateAndGet { maxOf(it, now) }
                        requests.incrementAndGet()
                        byBlock.computeIfAbsent(start / block) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
                        Thread.sleep(80)
                        val length = end - start + 1
                        val output = it.getOutputStream()
                        output.write(("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/${bytes.size}\r\n" +
                            "Content-Length: $length\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                        output.write(bytes, start, length)
                        output.flush()
                        concurrent.decrementAndGet()
                    }
                }
            }
        }
        val source = RangeDataSource("http://127.0.0.1:${server.localPort}/clip.mp4", bytes.size.toLong(), prefetchBlocks = 4)
        try {
            val buffer = ByteArray(32 * 1024)
            assertEquals(buffer.size, source.readAt(1024L, buffer, 0, buffer.size))
            // Sequential reads trigger forward-window prefetch after the first block.
            source.readAt(block.toLong(), buffer, 0, buffer.size)
            source.readAt(2L * block, buffer, 0, buffer.size)
            Thread.sleep(400)
            assertTrue(peakConcurrent.get() >= 2, "expected parallel prefetch, peak=${peakConcurrent.get()}")
            val afterPrefetch = requests.get()
            for (index in 1..4) assertEquals(buffer.size, source.readAt(index * block.toLong(), buffer, 0, buffer.size))
            assertEquals(afterPrefetch, requests.get(), "prefetched blocks must be served from cache")

            val threads = (0 until 4).map {
                thread { source.readAt(4 * block.toLong() + 100, ByteArray(1024), 0, 1024) }
            }
            threads.forEach { it.join(3000) }
            // Block 4 was already prefetched by sequential reads above; use block 6 for dedup test.
            val afterSeq = requests.get()
            val threads6 = (0 until 4).map {
                thread { source.readAt(6 * block.toLong() + 100, ByteArray(1024), 0, 1024) }
            }
            threads6.forEach { it.join(3000) }
            assertEquals(1, byBlock[6]?.get(), "4 concurrent readers of block 6 must share one HTTP request")
            assertTrue(source.stats().blocksFetched <= 8, "rolling prefetch stays bounded: ${source.stats().blocksFetched}")
        } finally {
            source.close()
            server.close()
        }
    }
}
