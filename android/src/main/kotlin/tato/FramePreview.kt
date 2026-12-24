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
import java.util.concurrent.Executors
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
internal class RangeDataSource(address: String, size: Long) : MediaDataSource() {
    private val url = URL(address)
    @Volatile private var length = size
    // `this.size` is required: the constructor parameter `size` shadows the map's size inside this
    // object, and the bare name made every insert evict at once, so no block was ever reused.
    private val blocks = object : LinkedHashMap<Long, ByteArray>(CACHED_BLOCKS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>) =
            this.size > CACHED_BLOCKS
    }
    @Volatile private var closed = false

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
        if (closed || position >= length) return -1
        if (size <= 0) return 0
        var copied = 0
        var cursor = position
        while (copied < size && cursor < length) {
            val start = cursor / BLOCK * BLOCK
            val cached = synchronized(blocks) { blocks[start] }
            // Network I/O must not run while holding the cache lock: close()
            // and a second reader would otherwise wait for the full 15 s timeout.
            val block = cached ?: fetch(start).also { bytes ->
                synchronized(blocks) { if (!closed) blocks[start] = bytes }
            }
            val inner = (cursor - start).toInt()
            val count = min(min(size - copied, block.size - inner), (length - cursor).toInt())
            if (count <= 0) break
            System.arraycopy(block, inner, buffer, offset + copied, count)
            copied += count
            cursor += count
        }
        return if (copied == 0) -1 else copied
    }

    override fun getSize() = length

    override fun close() {
        closed = true
        synchronized(blocks) { blocks.clear() }
    }

    private fun fetch(start: Long): ByteArray {
        val end = min(start + BLOCK, length) - 1
        val began = SystemClock.elapsedRealtime()
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT
            connection.readTimeout = TIMEOUT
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
            return bytes
        } catch (error: Exception) {
            // The retriever turns a failed read into a null frame without a Java exception, so
            // this line is the only trace of a popup that never shows a picture.
            TatoDiagnostics.error("preview",
                "block $start unavailable after ${SystemClock.elapsedRealtime() - began}ms: " +
                    "${error.javaClass.simpleName}: ${error.message}")
            throw error
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val TIMEOUT = 15_000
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

    fun request(positionMs: Long) {
        val target = bucket(positionMs)
        synchronized(frames) { frames[target] }?.let { onFrame?.invoke(target, it); return }
        pending = target
        attempts = 0
        drain()
    }

    private fun drain() {
        if (busy || closed) return
        val target = pending ?: return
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
                if (bitmap != null) {
                    if (!firstFrame || elapsed >= SLOW_FRAME_MS) {
                        TatoDiagnostics.info("preview",
                            "frame ${target}ms via $lastOption in ${elapsed}ms ${bitmap.width}x${bitmap.height}")
                    }
                    firstFrame = true
                    onFrame?.invoke(target, bitmap)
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
