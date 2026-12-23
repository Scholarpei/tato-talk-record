package tato

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

const val BLOCK = 256 * 1024
private const val FORMAT = 0x54415434

data class Chunk(val start: Long, val total: Long, val bytes: ByteArray, val validator: String = "")

class SequentialOnly : IOException("此来源只支持顺序播放")
class SourceChanged : IOException("媒体已更换，请刷新目录")

class ReadTicket(val budget: Long = Long.MAX_VALUE) {
    private val used = AtomicLong()
    @Volatile var cancelled = false
        private set

    internal fun reserve(bytes: Long) {
        if (used.addAndGet(bytes) > budget) throw InterruptedIOException("达到预览流量上限")
    }

    fun cancel() { cancelled = true }

    fun checkActive() {
        if (cancelled || Thread.currentThread().isInterrupted) throw InterruptedIOException("已取消")
    }
}

class RangeCache(
    private val folder: File,
    private val capacity: Long = 512L * 1024 * 1024,
    private val http: OkHttpClient = network
) : Closeable {
    private class Transfer {
        val result = CompletableFuture<Chunk>()
        var readers = 0
        var call: Call? = null
    }

    private val pool = Executors.newFixedThreadPool(5)
    private val inflight = mutableMapOf<String, Transfer>()
    private val validators = ConcurrentHashMap<String, String>()
    private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+)""")
    private val disk = Any()
    private var diskBytes = 0L
    private var cacheEpoch = 0
    val received = AtomicLong()
    val reused = AtomicLong()

    init {
        folder.mkdirs()
        synchronized(disk) {
            files().forEach { diskBytes += it.length() }
            trim()
        }
    }

    private fun files() = folder.listFiles { f -> f.extension == "block" }?.toList().orEmpty()

    private fun trim() {
        if (diskBytes <= capacity) return
        for (file in files().sortedBy { it.lastModified() }) {
            if (diskBytes <= capacity) break
            val size = file.length()
            if (file.delete()) diskBytes -= size
        }
    }

    fun size(): Long = synchronized(disk) { diskBytes }

    fun cached(video: Video, offset: Long): Chunk? {
        val start = offset / BLOCK * BLOCK
        return load(File(folder, video.fileId + "-" + start + ".block"), start)
    }

    fun clear() = synchronized(disk) {
        cacheEpoch++
        files().forEach { it.delete() }
        diskBytes = files().sumOf { it.length() }
        validators.clear()
    }

    private fun load(file: File, start: Long): Chunk? = synchronized(disk) {
        if (!file.isFile) return null
        try {
            DataInputStream(file.inputStream().buffered()).use { input ->
                val magic = input.readInt()
                val length = input.readLong()
                val size = input.readInt()
                if (magic != FORMAT || size !in 1..BLOCK || size.toLong() != minOf(BLOCK.toLong(), length - start)) {
                    throw IOException("缓存头无效")
                }
                val etag = input.readUTF()
                val checksum = input.readLong()
                val data = ByteArray(size)
                input.readFully(data)
                if (java.util.zip.CRC32().apply { update(data) }.value != checksum) throw IOException("缓存块损坏")
                val id = file.name.substringBefore('-')
                val previous = validators.putIfAbsent(id, etag)
                if (previous != null && previous != etag) throw IOException("缓存版本变化")
                file.setLastModified(System.currentTimeMillis())
                reused.addAndGet(size.toLong())
                Chunk(start, length, data, etag)
            }
        } catch (_: IOException) {
            val size = file.length()
            if (file.delete()) diskBytes -= size
            null
        }
    }

    private fun save(file: File, chunk: Chunk, epoch: Int) = synchronized(disk) {
        if (cacheEpoch != epoch || chunk.bytes.size > capacity) return@synchronized
        val temp = File(folder, file.name + "." + newId() + ".part")
        try {
            DataOutputStream(temp.outputStream().buffered()).use {
                it.writeInt(FORMAT)
                it.writeLong(chunk.total)
                it.writeInt(chunk.bytes.size)
                it.writeUTF(chunk.validator)
                it.writeLong(java.util.zip.CRC32().apply { update(chunk.bytes) }.value)
                it.write(chunk.bytes)
            }
            val old = file.length()
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            diskBytes += file.length() - old
            trim()
        } catch (_: IOException) {
            // A full disk must not interrupt an already downloaded playback chunk.
        } finally {
            temp.delete()
        }
    }

    fun read(
        video: Video, address: String, offset: Long,
        ticket: ReadTicket = ReadTicket()
    ): Chunk {
        require(offset >= 0 && offset < Long.MAX_VALUE - BLOCK)
        ticket.checkActive()
        val start = offset / BLOCK * BLOCK
        val key = video.fileId + "-" + start
        val file = File(folder, "$key.block")
        val task = synchronized(inflight) {
            val existing = inflight[key]
            if (existing != null) {
                existing.readers++
                existing
            } else {
                val cached = load(file, start)
                if (cached != null) return cached
                val epoch = synchronized(disk) { cacheEpoch }
                val created = Transfer()
                val amount = if (video.size > start) minOf(BLOCK.toLong(), video.size - start) else BLOCK.toLong()
                ticket.reserve(amount)
                created.readers = 1
                inflight[key] = created
                pool.execute {
                    try {
                        val chunk = download(video, address, start, amount, created)
                        save(file, chunk, epoch)
                        created.result.complete(chunk)
                    } catch (error: Exception) {
                        created.result.completeExceptionally(error)
                    } finally {
                        synchronized(inflight) { inflight.remove(key, created) }
                    }
                }
                created
            }
        }
        try {
            while (true) {
                ticket.checkActive()
                try {
                    return task.result.get(60, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    continue
                }
            }
        } catch (error: ExecutionException) {
            throw error.cause as? IOException ?: IOException("读取视频片段失败")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("已取消")
        } finally {
            synchronized(inflight) {
                task.readers--
                if (task.readers == 0 && !task.result.isDone) {
                    inflight.remove(key, task)
                    task.call?.cancel()
                }
            }
        }
    }

    private fun download(video: Video, url: String, start: Long, amount: Long, task: Transfer): Chunk {
        val builder = Request.Builder().url(url).header("Accept-Encoding", "identity")
            .header("Range", "bytes=$start-" + (start + amount - 1))
        validators[video.fileId]?.takeIf { it.isNotBlank() }?.let { builder.header("If-Range", it) }
        val call = http.newCall(builder.build())
        synchronized(inflight) {
            if (task.readers == 0) throw InterruptedIOException()
            task.call = call
        }
        call.execute().use { response ->
            val body = response.body ?: throw IOException("来源未提供视频")
            val total: Long
            val size: Long
            if (response.code == 206) {
                val fields = contentRange.matchEntire(response.header("Content-Range").orEmpty())?.groupValues
                    ?: throw IOException("缺少有效的读取区间")
                val first = fields[1].toLong()
                val last = fields[2].toLong()
                total = fields[3].toLong()
                if (first != start || total <= start || last != minOf(total, start + amount) - 1) {
                    throw IOException("返回的视频区间不符")
                }
                size = last - first + 1
            } else if (response.code == 200) {
                if (builder.build().header("If-Range") != null) throw SourceChanged()
                if (start != 0L || body.contentLength() !in 1..amount) throw SequentialOnly()
                total = body.contentLength()
                size = total
            } else {
                throw IOException("媒体来源 HTTP " + response.code)
            }
            if (video.size > 0 && video.size != total) throw SourceChanged()
            val etag = response.header("ETag")?.takeIf { it.startsWith('"') }
                ?: response.header("Last-Modified").orEmpty()
            val previous = validators.putIfAbsent(video.fileId, etag)
            if (previous != null && previous != etag) throw SourceChanged()
            if (body.contentLength() >= 0 && body.contentLength() != size) throw IOException("视频块长度不符")
            val bytes = body.source().readByteArray(size)
            received.addAndGet(size)
            return Chunk(start, total, bytes, etag)
        }
    }

    override fun close() {
        synchronized(inflight) {
            inflight.values.forEach {
                it.call?.cancel()
                it.result.completeExceptionally(InterruptedIOException())
            }
            inflight.clear()
        }
        pool.shutdownNow()
    }
}
