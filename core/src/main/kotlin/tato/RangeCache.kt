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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

const val BLOCK = 256 * 1024
/** Tato media offsets must stay on the 4096-byte upload.getFile boundary. */
const val PERSONAL_BLOCK = BLOCK
const val MAX_DOWNLOAD_LANES = 64
private const val FORMAT = 0x54415434

data class Chunk(val start: Long, val total: Long, val bytes: ByteArray, val validator: String = "")
data class CachedSpan(val start: Long, val end: Long)

class SequentialOnly : IOException("此来源只支持顺序播放")
class SourceChanged : IOException("媒体已更换，请刷新目录")

class ReadTicket(val budget: Long = Long.MAX_VALUE, val kind: TrafficKind = TrafficKind.PLAYBACK) {
    private val used = AtomicLong()
    internal var window: AdaptiveWindow? = null
    private val active = AtomicInteger()
    private val peak = AtomicInteger()
    private val bytes = AtomicLong()
    val activeLanes get() = active.get()
    val peakLanes get() = peak.get()
    val networkBytes get() = bytes.get()

    // Account only for the worker doing I/O. Cache hits and consumers of
    // another worker's transfer must not grow the window or inflate speed.
    internal fun transfer(task: ReadTicket, fetch: () -> Chunk): Chunk {
        task.checkActive()
        val limiter = window
        limiter?.acquire()
        val lanes = active.incrementAndGet()
        try {
            task.checkActive()
            peak.updateAndGet { maxOf(it, lanes) }
            val chunk = fetch()
            bytes.addAndGet(chunk.bytes.size.toLong())
            if (!task.cancelled && !cancelled) limiter?.succeeded()
            return chunk
        } catch (error: IOException) {
            if (!task.cancelled && !cancelled) limiter?.failed()
            throw error
        } finally {
            active.decrementAndGet()
            limiter?.release()
        }
    }
    @Volatile var cancelled = false
        private set

    internal fun reserve(bytes: Long) {
        if (used.addAndGet(bytes) > budget) throw InterruptedIOException("达到预览流量上限")
    }

    fun budgetRemaining(): Long = (budget - used.get()).coerceAtLeast(0L)

    fun cancel() { cancelled = true }

    fun checkActive() {
        if (cancelled || Thread.currentThread().isInterrupted) throw InterruptedIOException("已取消")
    }
}

class RangeCache(
    private val folder: File,
    private val capacity: Long = 512L * 1024 * 1024,
    http: OkHttpClient = mediaNetwork,
    val traffic: TrafficMeter = TrafficMeter()
) : Closeable {
    private val http = http.newBuilder().eventListenerFactory { call ->
        traffic.listener(requireNotNull(call.request().tag(TrafficKind::class.java)))
    }.build()

    private class Transfer(kind: TrafficKind) {
        val ticket = ReadTicket(kind = kind)
        val result = CompletableFuture<Chunk>()
        var readers = 0
        var call: Call? = null
    }

    private val pool = Executors.newFixedThreadPool(MAX_DOWNLOAD_LANES)
    private val inflight = mutableMapOf<String, Transfer>()
    private val validators = ConcurrentHashMap<String, String>()
    private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+)""")
    private val disk = Any()
    // Oldest first. Only real reads and successful writes refresh recency.
    private val blocks = LinkedHashMap<File, Long>()
    private var diskBytes = 0L
    private var cacheEpoch = 0
    val received = AtomicLong()
    val reused = traffic.cacheHits

    init {
        folder.mkdirs()
        synchronized(disk) {
            cleanParts()
            indexBlocks()
            trim()
        }
    }

    private fun files() = folder.listFiles { f -> f.extension == "block" }?.toList().orEmpty()

    private fun indexBlocks() {
        blocks.clear()
        diskBytes = 0L
        // Stat each timestamp once, never inside the sort comparator.
        files().map { it to it.lastModified() }.sortedBy { it.second }.forEach { (file, _) ->
            recordBlock(file, file.length())
        }
    }

    private fun recordBlock(file: File, size: Long) {
        diskBytes += size - (blocks.remove(file) ?: 0L)
        blocks[file] = size
    }

    private fun cleanParts() {
        val cutoff = System.currentTimeMillis() - 86_400_000L
        folder.listFiles { file -> file.extension == "part" }?.forEach { part ->
            if (part.lastModified() < cutoff) part.delete()
        }
    }

    private fun trim() {
        val oldest = blocks.entries.iterator()
        while (diskBytes > capacity && oldest.hasNext()) {
            val (file, size) = oldest.next()
            if (file.delete() || !file.exists()) {
                diskBytes -= size
                oldest.remove()
            }
        }
    }

    fun size(): Long = synchronized(disk) { diskBytes }

    // Only rename indexed private blocks for the verified legacy account.
    // Moves are per block and idempotent across a crash between disk and DB.
    internal fun renamePersonal(resolve: (String) -> String?): Boolean = synchronized(disk) {
        val direct = Regex("""direct-([0-9a-f]{64})-([0-9]+)\.block""")
        val aliases = mutableMapOf<String, String?>()
        var complete = true
        for (block in files()) {
            val (old, offset) = direct.matchEntire(block.name)?.destructured ?: continue
            if (old !in aliases) aliases[old] = resolve(old)
            val current = aliases[old] ?: continue
            val target = File(folder, "direct-$current-$offset.block")
            if (target.exists()) continue
            try {
                Files.move(block.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (_: IOException) {
                complete = false
            }
        }
        indexBlocks()
        complete
    }

    // Cheap admission check. Each block still goes through header, length,
    // version and CRC checks at the moment it is served.
    fun covers(video: Video): Boolean =
        video.size > 0 && cachedSpans(video) == listOf(CachedSpan(0L, video.size))

    /** Byte spans backed by durable blocks, used to draw the seek bar cache. */
    fun cachedSpans(video: Video): List<CachedSpan> {
        if (video.size <= 0) return emptyList()
        val normal = video.fileId + "-"
        val direct = "direct-" + video.fileId + "-"
        val spans = synchronized(disk) {
            blocks.keys.mapNotNull { file ->
                val choice = when {
                    file.name.startsWith(direct) -> direct to PERSONAL_BLOCK.toLong()
                    file.name.startsWith(normal) -> normal to BLOCK.toLong()
                    else -> return@mapNotNull null
                }
                if (file.length() <= 32) return@mapNotNull null
                val start = file.name.removePrefix(choice.first).removeSuffix(".block").toLongOrNull()
                    ?: return@mapNotNull null
                if (start < 0 || start >= video.size) return@mapNotNull null
                CachedSpan(start, minOf(video.size, start + choice.second))
            }.sortedBy { it.start }
        }
        if (spans.size < 2) return spans
        val merged = mutableListOf<CachedSpan>()
        for (span in spans) {
            val last = merged.lastOrNull()
            if (last != null && span.start <= last.end) {
                merged[merged.lastIndex] = CachedSpan(last.start, maxOf(last.end, span.end))
            } else {
                merged.add(span)
            }
        }
        return merged
    }

    fun cached(video: Video, offset: Long): Chunk? {
        val directStart = offset / PERSONAL_BLOCK * PERSONAL_BLOCK
        load(
            File(folder, "direct-" + video.fileId + "-" + directStart + ".block"),
            directStart,
            PERSONAL_BLOCK
        )?.let { return it }
        val start = offset / BLOCK * BLOCK
        return load(File(folder, video.fileId + "-" + start + ".block"), start)
    }

    fun clear() = synchronized(disk) {
        cacheEpoch++
        files().forEach { it.delete() }
        cleanParts()
        indexBlocks()
        validators.clear()
    }

    fun clearPersonal() = synchronized(disk) {
        cacheEpoch++
        files().filter { it.name.startsWith("direct-") }.forEach { it.delete() }
        cleanParts()
        indexBlocks()
    }

    private fun load(file: File, start: Long, expectedLimit: Int = BLOCK): Chunk? = synchronized(disk) {
        if (!file.isFile) {
            diskBytes -= blocks.remove(file) ?: 0L
            return null
        }
        try {
            DataInputStream(file.inputStream().buffered()).use { input ->
                val magic = input.readInt()
                val length = input.readLong()
                val size = input.readInt()
                if (magic != FORMAT || size !in 1..expectedLimit ||
                    size.toLong() != minOf(expectedLimit.toLong(), length - start)) {
                    throw IOException("缓存头无效")
                }
                val etag = input.readUTF()
                val checksum = input.readLong()
                val data = ByteArray(size)
                input.readFully(data)
                if (java.util.zip.CRC32().apply { update(data) }.value != checksum) throw IOException("缓存块损坏")
                val name = file.name.removeSuffix(".block")
                val id = if (name.startsWith("direct-")) {
                    name.removePrefix("direct-").substringBefore('-')
                } else {
                    name.substringBefore('-')
                }
                val previous = validators.putIfAbsent(id, etag)
                if (previous != null && previous != etag) throw IOException("缓存版本变化")
                file.setLastModified(System.currentTimeMillis())
                recordBlock(file, blocks[file] ?: file.length())
                reused.addAndGet(size.toLong())
                Chunk(start, length, data, etag)
            }
        } catch (_: IOException) {
            if (file.delete()) diskBytes -= blocks.remove(file) ?: 0L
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
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            recordBlock(file, file.length())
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
                val created = Transfer(ticket.kind)
                val amount = if (video.size > start) minOf(BLOCK.toLong(), video.size - start) else BLOCK.toLong()
                ticket.reserve(amount)
                created.readers = 1
                inflight[key] = created
                try {
                    pool.execute {
                        try {
                            val chunk = ticket.transfer(created.ticket) { download(video, address, start, amount, created) }
                            save(file, chunk, epoch)
                            created.result.complete(chunk)
                        } catch (error: Exception) {
                            created.result.completeExceptionally(error)
                        } finally {
                            synchronized(inflight) { inflight.remove(key, created) }
                        }
                    }
                } catch (error: RuntimeException) {
                    // close() may shut the pool down between publishing the
                    // in-flight entry and submitting the worker. Do not leave a
                    // transfer that no reader can ever complete.
                    inflight.remove(key, created)
                    created.result.completeExceptionally(error)
                    throw error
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
                    task.ticket.cancel()
                    task.call?.cancel()
                }
            }
        }
    }

    /**
     * Cache a source that does not expose HTTP ranges (currently Tato documents).
     * Blocks are persistent, shared across reopenings, deduplicated while in flight,
     * and aligned to the source's actual maximum response size.
     */
    fun readDirect(
        video: Video,
        address: String,
        offset: Long,
        ticket: ReadTicket = ReadTicket(),
        fetch: (start: Long, amount: Int, ticket: ReadTicket) -> ByteArray
    ): Chunk {
        require(offset >= 0 && offset < Long.MAX_VALUE - PERSONAL_BLOCK)
        require(video.size > 0)
        ticket.checkActive()
        val start = offset / PERSONAL_BLOCK * PERSONAL_BLOCK
        val key = "direct-" + video.fileId + "-" + start
        val file = File(folder, "$key.block")
        val task = synchronized(inflight) {
            val existing = inflight[key]
            if (existing != null) {
                existing.readers++
                existing
            } else {
                val cached = load(file, start, PERSONAL_BLOCK)
                if (cached != null) return cached
                val epoch = synchronized(disk) { cacheEpoch }
                val created = Transfer(ticket.kind)
                val amount = minOf(PERSONAL_BLOCK.toLong(), video.size - start)
                require(amount > 0)
                ticket.reserve(amount)
                created.readers = 1
                inflight[key] = created
                try {
                    pool.execute {
                        try {
                            val chunk = ticket.transfer(created.ticket) {
                                val bytes = fetch(start, amount.toInt(), created.ticket)
                                traffic.record(ticket.kind, bytes.size.toLong())
                                if (bytes.size.toLong() != amount) throw IOException("个人来源返回的视频块长度不符")
                                received.addAndGet(amount)
                                Chunk(start, video.size, bytes, "direct:" + address + ":" + video.version)
                            }
                            created.ticket.checkActive()
                            save(file, chunk, epoch)
                            created.result.complete(chunk)
                        } catch (error: Exception) {
                            created.result.completeExceptionally(error)
                        } finally {
                            synchronized(inflight) { inflight.remove(key, created) }
                        }
                    }
                } catch (error: RuntimeException) {
                    inflight.remove(key, created)
                    created.result.completeExceptionally(error)
                    throw error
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
            throw error.cause as? IOException ?: IOException("读取个人来源视频片段失败")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("已取消")
        } finally {
            synchronized(inflight) {
                task.readers--
                if (task.readers == 0 && !task.result.isDone) {
                    inflight.remove(key, task)
                    task.ticket.cancel()
                }
            }
        }
    }

    private fun download(video: Video, url: String, start: Long, amount: Long, task: Transfer): Chunk {
        val builder = Request.Builder().url(url).header("Accept-Encoding", "identity")
            .tag(TrafficKind::class.java, task.ticket.kind)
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
                it.ticket.cancel()
                it.call?.cancel()
                it.result.completeExceptionally(InterruptedIOException())
            }
            inflight.clear()
        }
        pool.shutdownNow()
    }
}
