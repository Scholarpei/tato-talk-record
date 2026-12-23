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
class Bridge(
    private val cache: RangeCache,
    private val personalReader: ((Video, String, Long, ReadTicket) -> Chunk)? = null
) : Closeable {
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val clients = Executors.newFixedThreadPool(6)
    private val segments = Executors.newFixedThreadPool(4)
    @Volatile var parallelism: Int = 1
        set(value) {
            require(value == 1 || value == 2 || value == 4)
            field = value
        }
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
        val key = newId() + "/" + video.fileId + ".mp4"
        return Lease(key, video, source, ticket, sequential).also { open[key] = it }
    }

    private fun read(lease: Lease, offset: Long): Chunk {
        if (!lease.source.startsWith("tato:")) {
            return cache.read(lease.video, lease.source, offset, lease.ticket)
        }
        val reader = personalReader ?: throw IOException("未配置个人来源读取器")
        val amount = minOf(BLOCK.toLong(), lease.video.size - offset).coerceAtLeast(1)
        lease.ticket.reserve(amount)
        return reader(lease.video, lease.source, offset, lease.ticket)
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
            var upcoming = chunk.start + chunk.bytes.size
            while (cursor <= end) {
                lease.ticket.checkActive()
                // Only pipeline an established ranged stream. A preview never expands its budget.
                val lanes = if (lease.allowSequential) parallelism else 1
                while (lanes > 1 && upcoming <= end && pending.size < lanes) {
                    val offset = upcoming
                    pending.addLast(segments.submit<Chunk> {
                        read(lease, offset)
                    })
                    upcoming += minOf(BLOCK.toLong(), total - offset)
                }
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
