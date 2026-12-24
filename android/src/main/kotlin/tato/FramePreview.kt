package tato

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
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
    private val blocks = object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>) = size > 16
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

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int = synchronized(blocks) {
        if (closed || position >= length) return -1
        if (size <= 0) return 0
        var copied = 0
        var cursor = position
        while (copied < size && cursor < length) {
            val start = cursor / BLOCK * BLOCK
            val block = blocks.getOrPut(start) { fetch(start) }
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
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT
            connection.readTimeout = TIMEOUT
            connection.setRequestProperty("Range", "bytes=$start-$end")
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (connection.responseCode !in setOf(200, 206)) throw IOException("range $start-$end: HTTP ${connection.responseCode}")
            val bytes = connection.inputStream.use { it.readBytes() }
            if (bytes.size.toLong() != end - start + 1) throw IOException("range $start-$end: ${bytes.size} bytes")
            return bytes
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val TIMEOUT = 15_000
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
    var durationMs: Long = 0
    var onFrame: ((Long, Bitmap) -> Unit)? = null
    private var size = 0L

    fun open(address: String, bytes: Long) {
        if (closed) return
        uri = Uri.parse(address)
        this.address = address
        size = bytes
        // Opening the retriever and reading the index costs more than a frame. Pay it in the
        // background while the video starts, so the first drag only waits for the frame itself.
        executor.execute {
            runCatching { openRetriever() }
                .onFailure { TatoDiagnostics.error("preview", "retriever open failed", it) }
        }
        drain()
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
        executor.execute {
            val bitmap = runCatching {
                val retriever = openRetriever()
                if (closed) null else frame(retriever, target)
            }.onFailure { TatoDiagnostics.error("preview", "keyframe at ${target}ms unavailable", it) }.getOrNull()
            if (bitmap != null) synchronized(frames) {
                frames.getOrPut(target) { bitmap }
                order.remove(target)
                order.addLast(target)
                while (order.size > 16) frames.remove(order.removeFirst())
            }
            main.post {
                busy = false
                if (gen != generation) return@post
                if (bitmap != null) onFrame?.invoke(target, bitmap)
                // A failed open or decode gets a few quiet retries instead of leaving the popup
                // empty until the finger moves again.
                if (bitmap == null && attempts < 3) {
                    attempts++
                    if (pending == null) pending = target
                    main.postDelayed({ if (gen == generation) drain() }, 250)
                } else drain()
            }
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
        return created
    }

    private fun frame(source: MediaMetadataRetriever, positionMs: Long): Bitmap? {
        // A sync frame is cheapest. Some containers report no sync sample at the requested time;
        // fall back to the neighbours before paying for an exact decode.
        for (option in intArrayOf(MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            MediaMetadataRetriever.OPTION_PREVIOUS_SYNC, MediaMetadataRetriever.OPTION_NEXT_SYNC,
            MediaMetadataRetriever.OPTION_CLOSEST)) {
            val bitmap = runCatching { source.getFrameAtTime(positionMs * 1000, option) }.getOrNull() ?: continue
            return scaled(bitmap)
        }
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
