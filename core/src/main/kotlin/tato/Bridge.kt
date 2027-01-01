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
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import okhttp3.Request

internal class AdaptiveWindow(limit: Int, initial: Int = 1) {
    private var maximum = limit.coerceIn(1, MAX_DOWNLOAD_LANES)
    // A seek can open a new HTTP request before the previous one unwinds.
    // Limit real transfers across both pipelines, including requests in JNI.
    // Semaphore.reducePermits is explicitly not thread-safe, so keep a small
    // condition-based window whose resize and acquire/release share one lock.
    private val lock = ReentrantLock()
    private val available = lock.newCondition()
    private var free = maximum
    private var threshold = maximum
    private var acknowledged = 0

    @Volatile var current: Int = initial.coerceIn(1, maximum)
        private set

    @Synchronized
    fun maximum(value: Int) {
        val next = value.coerceIn(1, MAX_DOWNLOAD_LANES)
        val delta = next - maximum
        maximum = next
        threshold = maximum
        acknowledged = 0
        if (current > maximum) current = maximum
        if (delta != 0) {
            lock.lock()
            try {
                free = (free + delta).coerceAtLeast(0)
                available.signalAll()
            } finally {
                lock.unlock()
            }
        }
    }

    fun acquire() {
        lock.lock()
        try {
            while (free <= 0) {
                try {
                    available.await()
                } catch (failure: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw failure
                }
            }
            free--
        } finally {
            lock.unlock()
        }
    }

    fun release() {
        lock.lock()
        try {
            free++
            available.signalAll()
        } finally {
            lock.unlock()
        }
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

/** Each URL grants access to one video for the lifetime of its lease. */
class Bridge(
    private val cache: RangeCache,
    clientThreads: Int = DEFAULT_CLIENT_THREADS,
    private val personalReader: ((Video, String, Long, Int, ReadTicket) -> ByteArray)? = null
) : Closeable {
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val clients = Executors.newFixedThreadPool(clientThreads.coerceIn(4, 32))
    private val segments = Executors.newFixedThreadPool(MAX_DOWNLOAD_LANES)
    @Volatile var parallelism: Int = 1
        set(value) {
            require(value in 1..MAX_DOWNLOAD_LANES)
            field = value
            open.values.forEach { it.ticket.window?.maximum(value) }
        }
    private val open = ConcurrentHashMap<String, Lease>()

    inner class Lease internal constructor(
        private val key: String, val video: Video, val source: String,
        val ticket: ReadTicket, val allowSequential: Boolean, val startupLanes: Int
    ) : Closeable {
        val url = "http://127.0.0.1:" + server.localPort + "/" + key
        val sockets = ConcurrentHashMap.newKeySet<Socket>()
        val personal = source.startsWith("tato:")
        val lanes: Int get() = ticket.window?.current ?: 1

        init {
            if (allowSequential) ticket.window = AdaptiveWindow(parallelism, if (personal) startupLanes else 1)
        }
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
                        try {
                            handle(it)
                        } catch (_: Exception) {
                            // Player seek, malformed range or source cancellation.
                        }
                    }
                }
            }
        }
    }

    fun lease(
        video: Video, source: String, ticket: ReadTicket = ReadTicket(),
        sequential: Boolean = true, startupLanes: Int = 8
    ): Lease {
        val key = newId() + "/" + video.fileId + ".mp4"
        return Lease(key, video, source, ticket, sequential, startupLanes.coerceIn(1, MAX_DOWNLOAD_LANES))
            .also { open[key] = it }
    }

    private fun read(lease: Lease, offset: Long): Chunk {
        if (lease.source == "cache:") {
            lease.ticket.checkActive()
            return cache.cached(lease.video, offset)?.takeIf { it.total == lease.video.size }
                ?: throw IOException("本地视频缓存已失效")
        }
        if (!lease.personal) {
            return cache.read(lease.video, lease.source, offset, lease.ticket)
        }
        val reader = personalReader ?: throw IOException("未配置个人来源读取器")
        return cache.readDirect(lease.video, lease.source, offset, lease.ticket) { start, amount, ticket ->
            reader(lease.video, lease.source, start, amount, ticket)
        }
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
        val stride = if (lease.personal) PERSONAL_BLOCK else BLOCK
        var upcoming = span.start / stride * stride + stride
        fun fill(end: Long, count: Int) {
            while (upcoming <= end && pending.size < count) {
                val offset = upcoming
                pending.addLast(segments.submit<Chunk> { read(lease, offset) })
                upcoming += stride
            }
        }
        try {
            lease.ticket.checkActive()
            // Tato already supplies the file size. Start adjacent blocks with
            // the first one, even after a seek. Bound speculative index reads.
            if (lease.personal && lease.allowSequential && fields[0] == "GET") {
                val last = lease.video.size - 1
                fill(minOf(span.end ?: last, last), minOf(lease.startupLanes, lease.lanes) - 1)
            }
            var chunk = try {
                read(lease, span.start)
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
            while (cursor <= end) {
                lease.ticket.checkActive()
                val lanes = lease.lanes
                if (lanes > 1) fill(end, lanes)
                val innerOffset = (cursor - chunk.start).toInt()
                val length = minOf((chunk.bytes.size - innerOffset).toLong(), end - cursor + 1).toInt()
                if (length <= 0 || chunk.total != total || chunk.validator != validator) throw SourceChanged()
                output.write(chunk.bytes, innerOffset, length)
                cursor += length
                if (cursor <= end) {
                    if (pending.isEmpty()) {
                        chunk = read(lease, cursor)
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
        mediaNetwork.newCall(request).execute().use { response ->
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
                cache.traffic.record(lease.ticket.kind, count.toLong())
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

    private companion object {
        // RangeDataSource prefetch opens a few concurrent loopback connections per decoder. Six
        // threads could be pinned by two previews alone and starve the player lease.
        const val DEFAULT_CLIENT_THREADS = 16
    }
}
