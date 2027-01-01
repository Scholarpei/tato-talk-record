package tato

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.Closeable
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/** Seek preview window sizes. The popup height follows the setting; the width follows the video. */
enum class PreviewSize(val label: String, val key: String, val heightDp: Int) {
    SMALL("小", "S", 88),
    MEDIUM("中", "M", 128),
    LARGE("大", "L", 176);

    companion object {
        fun from(key: String?): PreviewSize = entries.firstOrNull { it.key == key } ?: MEDIUM
    }
}

/**
 * Serves a lease URL to MediaMetadataRetriever in 256 KiB blocks. The retriever's own HTTP stack
 * refuses localhost URLs on some devices; range requests through the bridge keep lane limits and the
 * shared playback cache in the path.
 */
internal data class RangeSourceStats(
    val blocksFetched: Int,
    val loopbackBytes: Long,
    val peakInflight: Int,
    val lastFetchMs: Long,
    val maxFetchMs: Long
)

internal class RangeDataSource(
    address: String,
    size: Long,
    private val prefetchBlocks: Int = DEFAULT_PREFETCH_BLOCKS,
    private val reserveHeadroom: Long = 0L
) : MediaDataSource() {
    private val url = URL(address)
    @Volatile private var length = size
    // `this.size` is required: the constructor parameter `size` shadows the map's size inside this
    // object, and the bare name made every insert evict at once, so no block was ever reused.
    private val cacheLock = Any()
    private val blocks = object : LinkedHashMap<Long, ByteArray>(CACHED_BLOCKS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>) =
            this@RangeDataSource.sizeOfCache() > CACHED_BLOCKS
    }
    private val inflight = HashMap<Long, CompletableFuture<ByteArray>>()
    private val connections = ConcurrentHashMap.newKeySet<HttpURLConnection>()
    private val fetchPool = Executors.newFixedThreadPool(prefetchBlocks.coerceIn(1, 6)) { task ->
        Thread(task, "tato-range-source").apply { isDaemon = true }
    }
    private val blocksFetched = AtomicInteger()
    private val loopbackBytes = AtomicLong()
    private val peakInflight = AtomicInteger()
    private val lastFetchMs = AtomicLong()
    private val maxFetchMs = AtomicLong()
    @Volatile private var closed = false

    private fun sizeOfCache(): Int = synchronized(cacheLock) { blocks.size }

    /**
     * An unknown size is learned from the first range response. Without it the retriever cannot use
     * this data source, and the caller would fall back to a content resolver that cannot open a
     * localhost lease URL.
     */
    fun ensureLength(): Long {
        if (length > 0) return length
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT
            connection.readTimeout = TIMEOUT
            connection.setRequestProperty("Range", "bytes=0-0")
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (connection.responseCode !in setOf(200, 206)) throw IOException("length probe: HTTP ${connection.responseCode}")
            val total = connection.getHeaderField("Content-Range")
                ?.let { CONTENT_RANGE.matchEntire(it)?.groupValues?.get(1)?.toLongOrNull() }
                ?: connection.contentLengthLong.takeIf { it > 0 }
                ?: throw IOException("length probe: no total length")
            length = total
            return total
        } finally {
            connection.disconnect()
        }
    }

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed || position < 0 || position >= length) return -1
        if (size <= 0) return 0
        var copied = 0
        var cursor = position
        while (copied < size && cursor < length) {
            val start = cursor / BLOCK * BLOCK
            val block = blockAt(start)
            val inner = (cursor - start).toInt()
            val count = min(min(size - copied, block.size - inner), (length - cursor).toInt())
            if (count <= 0) break
            System.arraycopy(block, inner, buffer, offset + copied, count)
            copied += count
            cursor += count
            if (copied == size) scheduleAhead(start)
        }
        return if (copied == 0) -1 else copied
    }

    fun stats(): RangeSourceStats = RangeSourceStats(
        blocksFetched.get(), loopbackBytes.get(), peakInflight.get(),
        lastFetchMs.get(), maxFetchMs.get()
    )

    override fun getSize() = length

    override fun close() {
        closed = true
        connections.forEach { runCatching { it.disconnect() } }
        connections.clear()
        synchronized(cacheLock) {
            inflight.values.forEach { it.cancel(true) }
            inflight.clear()
            blocks.clear()
        }
        fetchPool.shutdownNow()
    }

    private fun cached(start: Long): ByteArray? = synchronized(cacheLock) {
        if (closed) null else blocks[start]
    }

    /** Reuses an in-flight block fetch and triggers a small sequential prefetch window. */
    private fun blockAt(start: Long): ByteArray {
        cached(start)?.let { return it }
        val future = futureFor(start)
        scheduleAhead(start)
        try {
            while (true) {
                if (closed || Thread.currentThread().isInterrupted) throw IOException("range source closed")
                try {
                    return future.get(200, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    continue
                }
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("range read interrupted", interrupted)
        } catch (failure: Exception) {
            val cause = failure.cause ?: failure
            if (closed || Thread.currentThread().isInterrupted) throw IOException("range read cancelled")
            throw IOException("block $start failed: ${cause.javaClass.simpleName}", cause)
        }
    }

    private var lastDemandStart = -1L

    private fun scheduleAhead(firstStart: Long) {
        if (closed) return
        val previous = lastDemandStart
        lastDemandStart = firstStart
        val contiguous = previous >= 0 && firstStart > previous && firstStart - previous <= 2L * BLOCK
        // Covers only consume ~3-5 blocks each. Prefetching 12 blocks downloaded 3x more bytes than
        // needed and slowed every block from ~10ms to ~2700ms. Keep lookahead tight (2-3 blocks)
        // and only widen when the parser is actually reading sequentially.
        val lookahead = (if (contiguous) prefetchBlocks else 2).coerceIn(0, 4)
        for (index in 1..lookahead) {
            val start = firstStart + index.toLong() * BLOCK
            if (start >= length) break
            if (cached(start) != null) continue
            // Leave headroom in the caller's budget for real demand blocks so speculative
            // prefetches never starve MediaMetadataRetriever into an immediate HTTP 502.
            if (reserveHeadroom > 0 && !futureInFlightOrCached(start) && !canPrefetchAhead()) break
            runCatching { prefetchFuture(start) }
        }
    }

    @Volatile var budgetAllowsPrefetch: () -> Boolean = { true }

    private fun canPrefetchAhead(): Boolean = runCatching { budgetAllowsPrefetch() }.getOrDefault(false)
    private fun futureInFlightOrCached(start: Long): Boolean = synchronized(cacheLock) {
        blocks.containsKey(start) || inflight.containsKey(start)
    }

    private fun prefetchFuture(start: Long): CompletableFuture<ByteArray> {
        val future = futureFor(start)
        // Speculative prefetches must not log HTTP 502 budget rejections as errors or fail a
        // later real read if the budget ran out before the block finished.
        future.exceptionally { null }
        return future
    }

    private fun futureFor(start: Long): CompletableFuture<ByteArray> {
        synchronized(cacheLock) {
            if (closed) throw IOException("range source closed")
            blocks[start]?.let { return CompletableFuture.completedFuture(it) }
            inflight[start]?.let { return it }
            val created = CompletableFuture<ByteArray>()
            inflight[start] = created
            val activeNow = inflight.size
            peakInflight.updateAndGet { maxOf(it, activeNow) }
            try {
                fetchPool.execute {
                    try {
                        if (closed || Thread.currentThread().isInterrupted) throw IOException("cancelled")
                        val bytes = fetch(start)
                        synchronized(cacheLock) {
                            if (!closed) blocks[start] = bytes
                        }
                        created.complete(bytes)
                    } catch (error: Throwable) {
                        created.completeExceptionally(error)
                    } finally {
                        synchronized(cacheLock) { inflight.remove(start) }
                    }
                }
            } catch (rejected: Throwable) {
                inflight.remove(start)
                throw rejected
            }
            return created
        }
    }

    private fun fetch(start: Long): ByteArray {
        val end = min(start + BLOCK, length) - 1
        val began = SystemClock.elapsedRealtime()
        val connection = url.openConnection() as HttpURLConnection
        connections.add(connection)
        try {
            if (closed) throw IOException("range source closed")
            connection.connectTimeout = TIMEOUT
            connection.readTimeout = READ_TIMEOUT
            connection.setRequestProperty("Range", "bytes=$start-$end")
            connection.setRequestProperty("Accept-Encoding", "identity")
            val code = connection.responseCode
            // The bridge answers a range with 206. A 200 means a sequential-only source is sending
            // the whole file, which must not be pulled into memory for a single block.
            if (code != 206) throw IOException("block $start-$end unavailable: HTTP $code")
            val bytes = connection.inputStream.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(chunk)
                    if (read < 0) break
                    total += read
                    if (total > BLOCK) throw IOException("block $start-$end response too large")
                    output.write(chunk, 0, read)
                }
                output.toByteArray()
            }
            if (bytes.size.toLong() != end - start + 1) {
                throw IOException("block $start-$end unavailable: ${bytes.size} of ${end - start + 1} bytes")
            }
            val elapsed = SystemClock.elapsedRealtime() - began
            blocksFetched.incrementAndGet()
            loopbackBytes.addAndGet(bytes.size.toLong())
            lastFetchMs.set(elapsed)
            maxFetchMs.updateAndGet { maxOf(it, elapsed) }
            return bytes
        } catch (error: Exception) {
            if (!closed) {
                TatoDiagnostics.error("preview",
                    "block $start unavailable after ${SystemClock.elapsedRealtime() - began}ms: " +
                        "${error.javaClass.simpleName}: ${error.message}")
            }
            throw error
        } finally {
            connections.remove(connection)
            connection.disconnect()
        }
    }

    private companion object {
        const val DEFAULT_PREFETCH_BLOCKS = 12
        const val TIMEOUT = 15_000
        const val READ_TIMEOUT = 12_000
        const val CACHED_BLOCKS = 32
        val CONTENT_RANGE = Regex("""bytes \d+-\d+/(\d+)""")
    }
}

/**
 * Keyframe thumbnails for the seek bar. One worker keeps a retriever open for the current video so
 * only the first drag pays for the index; later positions reuse the playback range cache.
 */
internal class FramePreview(private val context: Context) : Closeable {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "tato-frame-preview").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())
    private val frames = HashMap<Long, Bitmap>()
    private val order = ArrayDeque<Long>()
    @Volatile private var retriever: MediaMetadataRetriever? = null
    @Volatile private var source: RangeDataSource? = null
    @Volatile private var closed = false
    private var uri: Uri? = null
    private var address: String? = null
    private var pending: Long? = null
    private var busy = false
    private var generation = 0
    private var attempts = 0
    private var step = 0L
    private var announced = false
    private var firstFrame = false
    private var lastOption = "?"
    // This device's decoder HAL stalls a second video decoder for 10-40 s when it is created
    // while the player is still starting its own. The first decode therefore waits for playback
    // to render a frame, and for any wall preview to release its decoder, within a bound.
    @Volatile private var settled = false
    @Volatile private var settleDeadline = 0L
    private var decoded = false
    var durationMs: Long = 0
    var onFrame: ((Long, Bitmap) -> Unit)? = null
    private var size = 0L

    fun open(address: String, bytes: Long) {
        if (closed) return
        uri = Uri.parse(address)
        this.address = address
        size = bytes
        settled = false
        decoded = false
        settleDeadline = SystemClock.elapsedRealtime() + SETTLE_LIMIT_MS
        // Opening the retriever and reading the index costs more than a frame. Pay it in the
        // background while the video starts, so the first drag only waits for the frame itself.
        executor.execute {
            runCatching { openRetriever() }
                .onFailure { TatoDiagnostics.error("preview", "retriever open failed", it) }
        }
        drain()
    }

    /** Playback rendered its first frame, or gave up starting, so no decoder is mid-setup. */
    fun playbackSettled() {
        settled = true
    }

    // Roughly 150 preview slots per video, never finer than one second. The step is fixed the
    // first time a position is bucketed, so a later duration update cannot orphan a frame that is
    // already in flight or cached.
    fun bucket(positionMs: Long): Long {
        if (step == 0L) step = (durationMs / 150).coerceIn(1000, 10_000)
        return positionMs / step * step
    }

    private var requested: Long? = null
    private var neighbour: Long? = null
    private val warmNeighbour = Runnable {
        val next = neighbour ?: return@Runnable
        if (!busy && pending == null && !closed && !synchronized(frames) { next in frames }) {
            drain(next)
        }
    }

    fun request(positionMs: Long) {
        val target = bucket(positionMs)
        val previous = requested
        if (target != previous) {
            main.removeCallbacks(warmNeighbour)
            neighbour = previous?.let { target + if (target > it) step else -step }
                ?.takeIf { it in 0 until durationMs }
            requested = target
        }
        synchronized(frames) { frames[target] }?.let {
            pending = null
            onFrame?.invoke(target, it)
            if (target != previous && neighbour != null) main.postDelayed(warmNeighbour, 150)
            return
        }
        pending = target
        attempts = 0
        drain()
    }

    private fun drain(prefetch: Long? = null) {
        if (busy || closed) return
        val target = prefetch ?: pending ?: return
        if (address == null) return
        pending = null
        busy = true
        val gen = generation
        val started = SystemClock.elapsedRealtime()
        executor.execute {
            if (!decoded) awaitSettled()
            val bitmap = runCatching {
                val retriever = openRetriever()
                if (closed) null else frame(retriever, target).also { if (it != null) decoded = true }
            }.onFailure { TatoDiagnostics.error("preview", "keyframe at ${target}ms unavailable", it) }.getOrNull()
            val elapsed = SystemClock.elapsedRealtime() - started
            if (bitmap != null) synchronized(frames) {
                frames.getOrPut(target) { bitmap }
                order.remove(target)
                order.addLast(target)
                while (order.size > 16) frames.remove(order.removeFirst())
            }
            main.post {
                busy = false
                if (gen != generation) return@post
                if (requested != target || (prefetch != null && pending == null)) {
                    drain()
                    return@post
                }
                if (pending == target) pending = null
                if (bitmap != null) {
                    if (!firstFrame || elapsed >= SLOW_FRAME_MS) {
                        TatoDiagnostics.info("preview",
                            "frame ${target}ms via $lastOption in ${elapsed}ms ${bitmap.width}x${bitmap.height}")
                    }
                    firstFrame = true
                    onFrame?.invoke(target, bitmap)
                    if (neighbour != null) main.postDelayed(warmNeighbour, 150)
                }
                // A failed open or decode gets a few backing-off retries instead of leaving the
                // popup empty until the finger moves again.
                if (bitmap == null && attempts < RETRY_DELAYS_MS.size) {
                    attempts++
                    if (pending == null) pending = target
                    main.postDelayed({ if (gen == generation) drain() }, RETRY_DELAYS_MS[attempts - 1])
                } else {
                    if (bitmap == null) TatoDiagnostics.error("preview", "gave up at ${target}ms after ${attempts} retries")
                    drain()
                }
            }
        }
    }

    // Executor thread only. Sleeping here holds no lock: later requests queue behind this one.
    private fun awaitSettled() {
        val wallIdle = { previewDecoders.availablePermits == WALL_DECODERS }
        while (!closed && SystemClock.elapsedRealtime() < settleDeadline && (!settled || !wallIdle())) {
            Thread.sleep(40)
        }
    }

    // Executor thread only. A failed open leaves retriever null so a later request can retry.
    private fun openRetriever(): MediaMetadataRetriever {
        retriever?.let { return it }
        val address = checkNotNull(address) { "preview opened without an address" }
        val created = MediaMetadataRetriever()
        var createdSource: RangeDataSource? = null
        try {
            if (address.startsWith("http")) {
                // A lease URL points at the local bridge, which the platform resolver cannot open.
                // Serve the bytes through the bridge and learn the length when the catalog lacks it.
                createdSource = RangeDataSource(address, size)
                createdSource.ensureLength()
                created.setDataSource(createdSource)
            } else created.setDataSource(context, checkNotNull(uri))
        } catch (error: Exception) {
            created.release()
            createdSource?.close()
            throw error
        }
        source = createdSource
        retriever = created
        if (!announced) {
            announced = true
            val mime = runCatching { created.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE) }.getOrNull()
            val reported = runCatching { created.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION) }
                .getOrNull()?.toLongOrNull()
            TatoDiagnostics.info("preview",
                "retriever ready mime=$mime duration=${reported ?: "?"}ms size=$size bytes " +
                    (if (createdSource != null) "served by the bridge" else "opened by the platform resolver"))
        }
        return created
    }

    private fun frame(retriever: MediaMetadataRetriever, positionMs: Long): Bitmap? {
        // A sync frame is cheapest. Some containers report no sync sample at the requested time;
        // fall back to the neighbours before paying for an exact decode.
        val failures = ArrayList<String>(OPTIONS.size)
        for (index in OPTIONS.indices) {
            val result = runCatching { retriever.getFrameAtTime(positionMs * 1000, OPTIONS[index]) }
            val bitmap = result.getOrNull()
            if (bitmap != null) {
                lastOption = OPTION_NAMES[index]
                return scaled(bitmap)
            }
            failures += OPTION_NAMES[index] + "=" + (result.exceptionOrNull()?.javaClass?.simpleName ?: "null")
        }
        TatoDiagnostics.error("preview", "no frame at ${positionMs}ms: ${failures.joinToString(" ")}")
        return null
    }

    private fun scaled(bitmap: Bitmap): Bitmap {
        val largest = max(bitmap.width, bitmap.height)
        if (largest <= TARGET) return bitmap
        val scale = TARGET.toFloat() / largest
        return Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1), true)
    }

    private companion object {
        const val TARGET = 540
        const val SLOW_FRAME_MS = 800
        const val SETTLE_LIMIT_MS = 2_500
        val RETRY_DELAYS_MS = longArrayOf(300, 600, 1200)
        val OPTIONS = intArrayOf(MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            MediaMetadataRetriever.OPTION_PREVIOUS_SYNC, MediaMetadataRetriever.OPTION_NEXT_SYNC,
            MediaMetadataRetriever.OPTION_CLOSEST)
        val OPTION_NAMES = arrayOf("closest-sync", "previous-sync", "next-sync", "closest")
    }

    override fun close() {
        if (closed) return
        closed = true
        generation++
        pending = null
        main.removeCallbacksAndMessages(null)
        executor.execute {
            retriever?.release()
            retriever = null
            source?.close()
            source = null
        }
        executor.shutdown()
        synchronized(frames) { frames.clear(); order.clear() }
    }
}
