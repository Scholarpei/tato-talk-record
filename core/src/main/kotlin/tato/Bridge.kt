package tato

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ExecutionException
import kotlin.concurrent.thread
import okhttp3.Request

/**
 * Per-play local origin shared by Media3, preview decoders and mpv.
 * A random path grants access to exactly one active item for the lifetime of the lease.
 */
internal class AdaptiveWindow(limit: Int) {
    private var maximum = limit.coerceIn(1, MAX_DOWNLOAD_LANES)
    private var threshold = maximum
    private var acknowledged = 0

    @Volatile var current: Int = 1
        private set

    @Synchronized
    fun maximum(value: Int) {
        maximum = value.coerceIn(1, MAX_DOWNLOAD_LANES)
        threshold = maximum
        acknowledged = 0
        if (current > maximum) current = maximum
    }

    @Synchronized
    fun reset() {
        current = 1
        threshold = maximum
        acknowledged = 0
    }

    /**
     * Grow once per window, following TCP slow start followed by AIMD
     * congestion avoidance (RFC 5681). A chunk is the acknowledgement.
     */
    @Synchronized
    fun succeeded() {
        if (current >= maximum) {
            acknowledged = 0
            return
        }
        acknowledged++
        if (acknowledged < current) return
        acknowledged = 0
        current = if (current < threshold) {
            minOf(maximum, current * 2)
        } else {
            minOf(maximum, current + 1)
        }
    }

    /** A failed range is a congestion signal; drop multiplicatively to at most half. */
    @Synchronized
    fun failed() {
        current = (current / 2).coerceAtLeast(1)
        threshold = current
        acknowledged = 0
    }
}

class Bridge(
    private val cache: RangeCache,
    private val personalReader: ((Video, String, Long, Int, ReadTicket) -> ByteArray)? = null
) : Closeable {
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val clients = Executors.newFixedThreadPool(6)
    private val segments = Executors.newFixedThreadPool(MAX_DOWNLOAD_LANES)
    private val window = AdaptiveWindow(MAX_DOWNLOAD_LANES)
    @Volatile var parallelism: Int = 1
        set(value) {
            require(value in 1..MAX_DOWNLOAD_LANES)
            field = value
            window.maximum(value)
        }
    val activeParallelism: Int get() = window.current
    private val open = ConcurrentHashMap<String, Lease>()

    inner class Lease internal constructor(
        private val key: String, val video: Video, val source: String,
        val ticket: ReadTicket, val allowSequential: Boolean
    ) : Closeable {
        val url = "http://127.0.0.1:" + server.localPort + "/" + key
        val sockets = ConcurrentHashMap.newKeySet<Socket>()
        override fun close() {
            open.remove(key)
            ticket.cancel()
            sockets.forEach { runCatching { it.close() } }
        }
    }

    init {
        thread(isDaemon = true, name = "tato-local-media") {
            while (!server.isClosed) {
                val client = try { server.accept() } catch (_: IOException) { break }
                if (server.isClosed) {
                    client.close()
                    break
                }
                clients.execute {
                    client.use {
                        it.soTimeout = 8000
                        try { handle(it) } catch (_: IOException) { /* Player seek or stream cancellation. */ }
                    }
                }
            }
        }
    }

    fun lease(video: Video, source: String, ticket: ReadTicket = ReadTicket(), sequential: Boolean = true): Lease {
        if (sequential) window.reset()
        val key = newId() + "/" + video.fileId + ".mp4"
        return Lease(key, video, source, ticket, sequential).also { open[key] = it }
    }

    private fun read(lease: Lease, offset: Long): Chunk {
        if (!lease.source.startsWith("tato:")) {
            return cache.read(lease.video, lease.source, offset, lease.ticket)
        }
        val reader = personalReader ?: throw IOException("未配置个人来源读取器")
        return cache.readDirect(lease.video, lease.source, offset, lease.ticket) { start, amount, ticket ->
            reader(lease.video, lease.source, start, amount, ticket)
        }
    }

    private fun blockSize(lease: Lease): Long =
        if (lease.source.startsWith("tato:")) PERSONAL_BLOCK.toLong() else BLOCK.toLong()

    private fun trackedRead(lease: Lease, offset: Long): Chunk = try {
        read(lease, offset).also {
            if (lease.allowSequential) window.succeeded()
        }
    } catch (error: IOException) {
        if (lease.allowSequential && !lease.ticket.cancelled) window.failed()
        throw error
    }

    private fun handle(socket: Socket) {
        val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
        val output = socket.getOutputStream()
        fun header(code: String, extra: String = "") {
            output.write(("HTTP/1.1 $code\r\nConnection: close\r\nCache-Control: no-store\r\n" +
                extra + "\r\n").toByteArray(Charsets.US_ASCII))
        }
        val fields = input.readLine()?.split(' ') ?: return
        if (fields.size != 3 || fields[0] !in setOf("GET", "HEAD")) return header("405 Method Not Allowed")
        val lease = open[fields[1].removePrefix("/")] ?: return header("404 Not Found")
        var range: String? = null
        var headerBytes = 0
        while (true) {
            val line = input.readLine() ?: return
            if (line.isEmpty()) break
            headerBytes += line.length
            if (headerBytes > 16384) return header("431 Headers Too Large")
            if (line.startsWith("Range:", true)) range = line.substringAfter(':').trim()
        }
        val span = try { parseRange(range) } catch (_: IOException) { return header("416 Invalid Range") }
        if (lease.video.size > 0 && span.start >= lease.video.size) return header("416 Range Not Satisfiable")
        lease.sockets.add(socket)
        val pending = ArrayDeque<Future<Chunk>>()
        try {
            lease.ticket.checkActive()
            var chunk = try {
                trackedRead(lease, span.start)
            } catch (_: SequentialOnly) {
                if (span.start != 0L || !lease.allowSequential) return header("416 Range Not Satisfiable")
                return sequential(socket, lease, fields[0] == "HEAD")
            } catch (_: IOException) {
                return header("502 Source Unavailable")
            }
            val total = chunk.total
            val validator = chunk.validator
            val end = minOf(span.end ?: total - 1, total - 1)
            if (span.start > end) return header("416 Range Not Satisfiable")
            val type = if (lease.video.fileName.endsWith(".webm", true)) "video/webm" else "video/mp4"
            val extra = "Accept-Ranges: bytes\r\nContent-Type: $type\r\nContent-Length: " +
                (end - span.start + 1) + "\r\n"
            if (range == null) header("200 OK", extra)
            else header("206 Partial Content", extra + "Content-Range: bytes " + span.start + "-$end/$total\r\n")
            if (fields[0] == "HEAD") return
            var cursor = span.start
            var upcoming = chunk.start + chunk.bytes.size
            while (cursor <= end) {
                lease.ticket.checkActive()
                // Only pipeline an established ranged stream. A preview never expands its budget.
                val lanes = if (lease.allowSequential) window.current else 1
                while (lanes > 1 && upcoming <= end && pending.size < lanes) {
                    val offset = upcoming
                    pending.addLast(segments.submit<Chunk> {
                        trackedRead(lease, offset)
                    })
                    // Tato's transport maximum is slightly below 256 KiB. Scheduling
                    // with the wrong stride overlaps adjacent cached blocks.
                    upcoming += minOf(blockSize(lease), total - offset)
                }
                val innerOffset = (cursor - chunk.start).toInt()
                val length = minOf((chunk.bytes.size - innerOffset).toLong(), end - cursor + 1).toInt()
                if (length <= 0 || chunk.total != total || chunk.validator != validator) throw SourceChanged()
                output.write(chunk.bytes, innerOffset, length)
                cursor += length
                if (cursor <= end) {
                    if (pending.isEmpty()) {
                        chunk = trackedRead(lease, cursor)
                        upcoming = chunk.start + chunk.bytes.size
                    } else {
                        try {
                            chunk = pending.removeFirst().get()
                        } catch (error: ExecutionException) {
                            throw IOException("视频分块获取失败", error.cause)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return
                        }
                    }
                }
            }
        } finally {
            pending.forEach { it.cancel(true) }
            lease.sockets.remove(socket)
        }
    }

    private fun sequential(socket: Socket, lease: Lease, head: Boolean) {
        val request = Request.Builder().url(lease.source).header("Accept-Encoding", "identity").build()
        network.newCall(request).execute().use { response ->
            val body = response.body ?: return
            if (!response.isSuccessful) return
            val output = socket.getOutputStream()
            val size = if (body.contentLength() >= 0) "Content-Length: " + body.contentLength() + "\r\n" else ""
            output.write(("HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\nConnection: close\r\n" + size + "\r\n").toByteArray())
            if (head) return
            val bytes = ByteArray(32768)
            val input = body.byteStream()
            while (true) {
                lease.ticket.checkActive()
                val count = input.read(bytes)
                if (count < 0) break
                cache.received.addAndGet(count.toLong())
                output.write(bytes, 0, count)
            }
        }
    }

    override fun close() {
        server.close()
        open.values.toList().forEach { it.close() }
        clients.shutdownNow()
        segments.shutdownNow()
    }
}
