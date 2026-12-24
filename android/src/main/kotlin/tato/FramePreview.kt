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

/**
 * Serves a lease URL to MediaMetadataRetriever in 256 KiB blocks. The retriever's own HTTP stack
 * refuses localhost URLs on some devices; range requests through the bridge keep lane limits and the
 * shared playback cache in the path.
 */
internal class RangeDataSource(address: String, private val length: Long) : MediaDataSource() {
    private val url = URL(address)
    private val blocks = object : LinkedHashMap<Long, ByteArray>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>) = size > 8
    }
    private var closed = false

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int = synchronized(blocks) {
        if (closed || position >= length) return -1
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
            connection.connectTimeout = 15000
            connection.readTimeout = 15000
            connection.setRequestProperty("Range", "bytes=$start-$end")
            if (connection.responseCode !in setOf(200, 206)) throw IOException("range $start-$end: HTTP ${connection.responseCode}")
            val bytes = connection.inputStream.use { it.readBytes() }
            if (bytes.size.toLong() != end - start + 1) throw IOException("range $start-$end: ${bytes.size} bytes")
            return bytes
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val BLOCK = 256L * 1024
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
    @Volatile private var closed = false
    private var uri: Uri? = null
    private var address: String? = null
    private var pending: Long? = null
    private var busy = false
    private var generation = 0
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
        executor.execute { runCatching { openRetriever() } }
    }

    // Roughly 150 preview slots per video, never finer than one second.
    fun bucket(positionMs: Long): Long {
        val step = (durationMs / 150).coerceAtLeast(1000)
        return positionMs / step * step
    }

    fun request(positionMs: Long) {
        val target = bucket(positionMs)
        synchronized(frames) { frames[target] }?.let { onFrame?.invoke(target, it); return }
        pending = target
        drain()
    }

    private fun drain() {
        if (busy || closed) return
        val target = pending ?: return
        val address = this.address ?: return
        pending = null
        busy = true
        val gen = generation
        executor.execute {
            val bitmap = runCatching {
                val source = openRetriever()
                if (closed) null else frame(source, target)
            }.onFailure { TatoDiagnostics.error("preview", "keyframe at ${target}ms unavailable", it) }.getOrNull()
            if (bitmap != null) synchronized(frames) {
                frames.getOrPut(target) { bitmap }
                order.remove(target)
                order.addLast(target)
                while (order.size > 16) frames.remove(order.removeFirst())
            }
            main.post {
                busy = false
                if (gen == generation && bitmap != null) onFrame?.invoke(target, bitmap)
                drain()
            }
        }
    }

    // Executor thread only. A failed open leaves retriever null so a later request can retry.
    private fun openRetriever(): MediaMetadataRetriever {
        retriever?.let { return it }
        val address = checkNotNull(address) { "preview opened without an address" }
        val created = MediaMetadataRetriever()
        try {
            if (size > 0 && address.startsWith("http")) created.setDataSource(RangeDataSource(address, size))
            else created.setDataSource(context, checkNotNull(uri))
        } catch (error: Exception) { created.release(); throw error }
        retriever = created
        return created
    }

    private fun frame(source: MediaMetadataRetriever, positionMs: Long): Bitmap? {
        val bitmap = source.getFrameAtTime(positionMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
        val largest = max(bitmap.width, bitmap.height)
        if (largest <= TARGET) return bitmap
        val scale = TARGET.toFloat() / largest
        return Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1), true)
    }

    private companion object {
        const val TARGET = 480
    }

    override fun close() {
        if (closed) return
        closed = true
        generation++
        pending = null
        main.removeCallbacksAndMessages(null)
        executor.execute { retriever?.release(); retriever = null }
        executor.shutdown()
        synchronized(frames) { frames.clear(); order.clear() }
    }
}
