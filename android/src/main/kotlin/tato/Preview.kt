package tato

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.foundation.Canvas as FrameCanvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

// Six samples still cover the whole clip while keeping a long video from occupying one of the
// two wall decoders for tens of seconds before the first visible animation can be shown.
private const val FRAMES = 6
private const val PREVIEW_VERSION = "v5"
private const val INTERVAL_MS = 150
private const val PREVIEW_LONG_EDGE = 480
private const val COVER_HASH_LIMIT = 8L * 1024 * 1024
private const val SMART_PREVIEW_BUDGET = 8L * 1024 * 1024
internal const val WALL_DECODERS = 2
internal val previewDecoders = Semaphore(WALL_DECODERS)
private val generating = mutableSetOf<String>()

private data class Filmstrip(
    val bitmap: Bitmap,
    val width: Int,
    val height: Int,
    val duration: Long
)

/** A short filmstrip lets the visible wall animate without one live player per tile. */
@Composable
fun LoopPreview(vm: LibraryViewModel, video: Video, animate: Boolean) {
    val app = vm.app
    var strip by remember(video) { mutableStateOf<Bitmap?>(null) }
    var frame by remember(video) { mutableIntStateOf(0) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(animate, video, vm.previewNetwork, owner) {
        if (!animate) {
            strip = null
            frame = 0
            return@LaunchedEffect
        }
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val online = vm.previewNetwork != "cache" &&
                (vm.mode == ViewMode.SMART || vm.previewNetwork == "all" ||
                    (vm.previewNetwork == "wifi" && !app.metered))
            var coverHash = false
            val made = withContext(Dispatchers.IO) {
                fun coverHashReady() = video.size > 0 && video.size <= COVER_HASH_LIMIT &&
                    app.media.cache.covers(video)
                val target = File(app.previewDir, PREVIEW_VERSION + "-" + video.fileId + "-" + video.width + "x" + video.height + ".jpg")
                if (target.isFile) {
                    target.setLastModified(System.currentTimeMillis())
                    BitmapFactory.decodeFile(target.path)?.let { bitmap ->
                        return@withContext Filmstrip(
                            bitmap,
                            video.width.takeIf { it > 0 } ?: bitmap.width,
                            video.height.takeIf { it > 0 } ?: bitmap.height,
                            video.duration
                        )
                    }
                    target.delete()
                }
                // A watched video can be fully present in the range cache even when the
                // current network is metered or unavailable.  Do not reject that local
                // source before locate() gets a chance to serve it through the bridge.
                val local = app.media.cache.covers(video)
                val contentUri = app.library.item(video.rowId)?.url?.startsWith("content:") == true
                if (!online && !local && !contentUri) {
                    TatoDiagnostics.info("preview", "skip ${video.fileId.take(8)}: offline and no local source")
                    return@withContext null
                }
                if (!local && !contentUri && app.tatoMedia.previewUnavailable(video)) {
                    TatoDiagnostics.info("preview", "skip ${video.fileId.take(8)}: source unavailable")
                    return@withContext null
                }
                previewDecoders.withPermit {
                    ensureActive()
                    if (!synchronized(generating) { generating.add(video.fileId) }) return@withPermit null
                    val started = android.os.SystemClock.elapsedRealtime()
                    TatoDiagnostics.info("preview", "filmstrip start file=${video.fileId.take(8)}")
                    try {
                        val budget = if (vm.mode == ViewMode.SMART) SMART_PREVIEW_BUDGET else 2L * 1024 * 1024
                        val ticket = app.media.previewTicket(online, budget)
                        try {
                            makeStrip(app, video, target, ticket).also { film ->
                                coverHash = film != null && coverHashReady()
                                val size = film?.let { " size=${it.bitmap.width}x${it.bitmap.height / FRAMES}" }.orEmpty()
                                TatoDiagnostics.info("preview", "filmstrip ${if (film == null) "failed" else "ready"} " +
                                    "file=${video.fileId.take(8)} elapsed=${android.os.SystemClock.elapsedRealtime() - started}ms$size")
                            }
                        } finally {
                            app.media.finishPreview(ticket)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (failure: Exception) {
                        TatoDiagnostics.error("preview", "filmstrip failed file=${video.fileId.take(8)}", failure)
                        null
                    } finally {
                        synchronized(generating) { generating.remove(video.fileId) }
                    }
                }
            }
            strip = made?.bitmap
            if (coverHash) vm.fingerprint(video)
            made?.let { vm.observeMedia(video, it.width, it.height, it.duration) }
            if (strip != null) while (isActive) {
                delay(INTERVAL_MS.toLong())
                frame = (frame + 1) % FRAMES
            }
        }
    }
    val sheet = strip ?: return
    val tileHeight = sheet.height / FRAMES
    val image = remember(sheet) { sheet.asImageBitmap() }
    FrameCanvas(Modifier.fillMaxSize()) {
        drawImage(image, srcOffset = IntOffset(0, frame * tileHeight), srcSize = IntSize(sheet.width, tileHeight),
            dstSize = IntSize(size.width.toInt(), size.height.toInt()))
    }
}

private suspend fun makeStrip(app: RecordApp, video: Video, file: File, ticket: ReadTicket): Filmstrip? {
    val (source, url) = app.media.locate(video) ?: return null
    val retriever = MediaMetadataRetriever()
    var lease: Bridge.Lease? = null
    val temp = File(file.parentFile, file.name + ".tmp")
    try {
        if (url.startsWith("content:")) retriever.setDataSource(app, Uri.parse(url))
        else {
            lease = app.bridge.lease(source, url, ticket, sequential = false)
            retriever.setDataSource(lease.url, emptyMap())
        }
        val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            ?: video.duration
        val rawWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            ?.toIntOrNull()?.takeIf { it > 0 } ?: video.width
        val rawHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            ?.toIntOrNull()?.takeIf { it > 0 } ?: video.height
        val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            ?.toIntOrNull() ?: 0
        val displaySize = orientedDimensions(rawWidth, rawHeight, rotation)
        val ratio = if (displaySize.first > 0 && displaySize.second > 0) {
            displaySize.first.toFloat() / displaySize.second
        } else video.ratio
        // Sample the whole clip. Fixed early timestamps only described the intro
        // and could not distinguish videos that later diverged.
        val step = if (duration > 0) (duration / FRAMES).coerceAtLeast(1) else INTERVAL_MS.toLong()
        val (width, height) = previewDimensions(ratio)
        val sheet = Bitmap.createBitmap(width, height * FRAMES, Bitmap.Config.RGB_565)
        val canvas = Canvas(sheet)
        val hashes = mutableListOf<String>()
        for (index in 0 until FRAMES) {
            currentCoroutineContext().ensureActive()
            ticket.checkActive()
            val timestamp = index * step * 1000
            // Keyframes make the wall responsive on long clips. Exact-frame decoding at every
            // sample forces the retriever to decode from the previous keyframe repeatedly.
            val bitmap = retriever.frame(timestamp, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                width, height) ?: retriever.frame(timestamp, MediaMetadataRetriever.OPTION_CLOSEST,
                width, height) ?: return null
            canvas.drawBitmap(bitmap, null, Rect(0, index * height, width, (index + 1) * height), null)
            if (index in listOf(2, 6, 10, 13)) {
                val tiny = Bitmap.createScaledBitmap(bitmap, 9, 8, true)
                val pixels = IntArray(72)
                tiny.getPixels(pixels, 0, 9, 0, 0, 9, 8)
                visualHash(pixels)?.let { hashes.add(index.toString() + ":" + it) }
                if (tiny !== bitmap) tiny.recycle()
            }
            bitmap.recycle()
        }
        if (hashes.size >= 2) app.library.storeFingerprints(
            listOf(Fingerprint(source.fileId, "frames-v2", hashes.joinToString("|"), source.rowId, source.size))
        )
        if (video.size > 0 && video.size <= COVER_HASH_LIMIT) TatoDiagnostics.info("identity",
            "cover file=${video.fileId.take(8)} cache=" +
                app.media.cache.cachedSpans(video).joinToString("|") { "${it.start}+${it.end - it.start}" })
        temp.outputStream().buffered().use { sheet.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        if (temp.renameTo(file)) trimPreviews(app.previewDir)
        return Filmstrip(sheet, displaySize.first, displaySize.second, duration)
    } finally {
        lease?.close()
        retriever.release()
        temp.delete()
    }
}

internal fun previewDimensions(ratio: Float, longEdge: Int = PREVIEW_LONG_EDGE): Pair<Int, Int> {
    val safeEdge = longEdge.coerceAtLeast(1)
    val safeRatio = ratio.takeIf { it.isFinite() && it > 0f } ?: 1f
    return if (safeRatio >= 1f) safeEdge to (safeEdge / safeRatio).toInt().coerceAtLeast(1)
    else (safeEdge * safeRatio).toInt().coerceAtLeast(1) to safeEdge
}

internal fun MediaMetadataRetriever.frame(us: Long, option: Int, width: Int, height: Int): Bitmap? {
    if (android.os.Build.VERSION.SDK_INT >= 27) return getScaledFrameAtTime(us, option, width, height)
    val full = getFrameAtTime(us, option) ?: return null
    val ratio = minOf(width.toDouble() / full.width, height.toDouble() / full.height, 1.0)
    val small = Bitmap.createScaledBitmap(full, (full.width * ratio).toInt().coerceAtLeast(1),
        (full.height * ratio).toInt().coerceAtLeast(1), true)
    if (small !== full) full.recycle()
    return small
}

private fun trimPreviews(dir: File) {
    val files = dir.listFiles { file ->
        file.name.startsWith("v") && file.extension == "jpg"
    }.orEmpty()
    val currentPrefix = PREVIEW_VERSION + "-"
    files.filterNot { it.name.startsWith(currentPrefix) }.forEach { it.delete() }
    val current = files.filter { it.name.startsWith(currentPrefix) && it.exists() }
    var total = current.sumOf { it.length() }
    if (total < 256L * 1024 * 1024) return
    for (file in current.sortedBy { it.lastModified() }) {
        val size = file.length()
        if (file.delete()) total -= size
        if (total < 230L * 1024 * 1024) break
    }
}
