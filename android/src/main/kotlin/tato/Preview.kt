package tato

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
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

// Six samples from the opening keep a long clip from monopolizing a wall decoder.
private const val FRAMES = 6
private const val PREVIEW_VERSION = "v6"
private const val INTERVAL_MS = 150
private const val PREVIEW_LONG_EDGE = 480
private const val COVER_HASH_LIMIT = 8L * 1024 * 1024
private const val SMART_PREVIEW_BUDGET = 8L * 1024 * 1024
private const val MOTION_PREVIEW_BUDGET = 6L * 1024 * 1024
internal const val WALL_DECODERS = 2
internal val previewDecoders = Semaphore(WALL_DECODERS)
private val generating = mutableSetOf<String>()
private val diskDecodes = Semaphore(2)

internal class Filmstrip(
    val bitmap: Bitmap,
    val width: Int,
    val height: Int,
    val duration: Long,
    var blocks: Int = 0
)

/** Awaiting static covers take priority over the remaining motion frames. */
private class PosterPriorityYield : Exception()

@Composable
internal fun rememberPreviewClock(active: Boolean): State<Int> {
    val owner = LocalLifecycleOwner.current
    val tick = remember { mutableIntStateOf(0) }
    LaunchedEffect(owner, active) {
        if (!active) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                delay(INTERVAL_MS.toLong())
                tick.intValue = (tick.intValue + 1) % FRAMES
            }
        }
    }
    return tick
}

/** All tiles invalidate in one draw pass but start at their own first frame. */
@Composable
internal fun LoopPreview(vm: LibraryViewModel, video: Video, denseMotion: Boolean, clock: State<Int>) {
    val app = vm.app
    var strip by remember(video.fileId, video.version) { mutableStateOf<Bitmap?>(null) }
    var yieldedOnce by remember(video.rowId, video.fileId) { mutableStateOf(false) }
    var startTick by remember(video.fileId, video.version) { mutableIntStateOf(0) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(video.fileId, video.version, vm.previewNetwork, owner, denseMotion, yieldedOnce) {
        if (yieldedOnce) {
            strip = null
            return@LaunchedEffect
        }
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var coverHash = false
            var yieldedFlag = false
            val made = withContext(Dispatchers.IO) {
                fun coverHashReady() = video.size > 0 && video.size <= COVER_HASH_LIMIT &&
                    app.media.cache.covers(video)
                val target = File(app.previewDir, PREVIEW_VERSION + "-" + video.fileId + "-" + video.width + "x" + video.height + ".jpg")
                if (target.isFile) {
                    target.setLastModified(System.currentTimeMillis())
                    val cached = diskDecodes.withPermit {
                        BitmapFactory.decodeFile(target.path, BitmapFactory.Options().apply {
                            inPreferredConfig = Bitmap.Config.RGB_565
                            inSampleSize = if (denseMotion) 2 else 1
                        })
                    }
                    cached?.let { bitmap ->
                        if (!app.library.hasCenterFrames(video.fileId)) {
                            storeVisualFrames(app.library, video, bitmap)
                        }
                        return@withContext Filmstrip(
                            bitmap,
                            video.width.takeIf { it > 0 } ?: bitmap.width,
                            video.height.takeIf { it > 0 } ?: bitmap.height,
                            video.duration
                        )
                    }
                    target.delete()
                }
                val online = vm.previewNetwork != "cache" &&
                    (vm.mode == ViewMode.SMART || vm.previewNetwork == "all" ||
                        (vm.previewNetwork == "wifi" && !app.metered))
                val local = app.media.cache.covers(video)
                val contentUri = app.library.item(video.rowId)?.url?.startsWith("content:") == true
                if (!online && !local && !contentUri) {
                    TatoDiagnostics.info("preview", "filmstrip skip ${video.fileId.take(8)}: offline and no local source")
                    return@withContext null
                }
                if (!local && !contentUri && app.tatoMedia.previewUnavailable(video)) {
                    TatoDiagnostics.info("preview", "filmstrip skip ${video.fileId.take(8)}: source unavailable")
                    return@withContext null
                }
                val queuedAt = android.os.SystemClock.elapsedRealtime()
                app.previewQueue.submit(
                    key = "strip:" + video.rowId,
                    priority = FILMSTRIP_PRIORITY,
                    rowId = video.rowId
                ) { token ->
                    withContext(Dispatchers.IO) {
                        if (!synchronized(generating) { generating.add(video.fileId) }) return@withContext null
                        val started = android.os.SystemClock.elapsedRealtime()
                        TatoDiagnostics.info("preview", "filmstrip start file=${video.fileId.take(8)}")
                        var madeStrip: Filmstrip? = null
                        try {
                            token.throwIfCancelled()
                            val budget = if (vm.mode == ViewMode.SMART) SMART_PREVIEW_BUDGET else MOTION_PREVIEW_BUDGET
                            val ticket = app.media.previewTicket(online, budget)
                            try {
                                madeStrip = makeStrip(app, video, target, ticket, token, denseMotion)
                                val size = madeStrip?.let { " size=${it.bitmap.width}x${it.bitmap.height / FRAMES}" }.orEmpty()
                                val blocks = madeStrip?.blocks ?: 0
                                TatoDiagnostics.info("preview", "filmstrip ${if (madeStrip == null) "failed" else "ready"} " +
                                    "file=${video.fileId.take(8)} " +
                                    "elapsed=${android.os.SystemClock.elapsedRealtime() - started}ms " +
                                    "visibleMs=${android.os.SystemClock.elapsedRealtime() - queuedAt}ms " +
                                    "blocks=$blocks$size")
                            } finally {
                                app.media.finishPreview(ticket)
                            }
                            madeStrip?.also { coverHash = coverHashReady() }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: PosterPriorityYield) {
                            TatoDiagnostics.info("preview",
                                "filmstrip yielded to cover file=${video.fileId.take(8)} " +
                                    "elapsed=${android.os.SystemClock.elapsedRealtime() - started}ms")
                            yieldedFlag = true
                            null
                        } catch (failure: Exception) {
                            if (token.cancelled) {
                                TatoDiagnostics.info("preview",
                                    "filmstrip cancelled file=${video.fileId.take(8)} elapsed=${android.os.SystemClock.elapsedRealtime() - started}ms")
                            } else {
                                TatoDiagnostics.error("preview", "filmstrip failed file=${video.fileId.take(8)}", failure)
                            }
                            null
                        } finally {
                            synchronized(generating) { generating.remove(video.fileId) }
                        }
                    }
                }
            }
            try {
                startTick = clock.value
                strip = made?.bitmap
                if (yieldedFlag) yieldedOnce = true
                if (coverHash) vm.fingerprint(video)
                made?.let { vm.observeMedia(video, it.width, it.height, it.duration) }
                if (strip != null) awaitCancellation()
            } finally {
                strip = null
            }
        }
    }
    val sheet = strip ?: return
    val image = remember(sheet) { sheet.asImageBitmap() }
    FrameCanvas(Modifier.fillMaxSize()) {
        val frame = (clock.value - startTick + FRAMES) % FRAMES
        val top = frame * sheet.height / FRAMES
        val bottom = (frame + 1) * sheet.height / FRAMES
        drawImage(image, srcOffset = IntOffset(0, top), srcSize = IntSize(sheet.width, bottom - top),
            dstSize = IntSize(size.width.toInt(), size.height.toInt()))
    }
}

// Derive both signatures from the same decoded frames. An existing JPEG can be
// upgraded on first use even if its source is offline or no longer available.
private fun storeVisualFrames(library: Library, video: Video, sheet: Bitmap) {
    val tiny = Bitmap.createBitmap(9, 8, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(tiny)
    val pixels = IntArray(72)
    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    val destination = Rect(0, 0, 9, 8)
    fun signature(type: String, center: Boolean): Fingerprint? {
        val hashes = mutableListOf<String>()
        for (index in 0 until FRAMES step 2) {
            val rect = Rect(0, index * sheet.height / FRAMES, sheet.width, (index + 1) * sheet.height / FRAMES)
            if (center) rect.inset(rect.width() / 20, rect.height() / 20)
            canvas.drawBitmap(sheet, rect, destination, paint)
            tiny.getPixels(pixels, 0, 9, 0, 0, 9, 8)
            visualHash(pixels)?.let { hashes.add("$index:$it") }
        }
        if (hashes.size < 2) return null
        return Fingerprint(video.fileId, type, hashes.joinToString("|"), video.rowId, video.size)
    }
    try {
        val full = signature("frames-v2", false) ?: return
        library.storeFingerprints(listOfNotNull(full, signature("frames-center-v1", true)))
    } finally {
        tiny.recycle()
    }
}

internal suspend fun makeStrip(
    app: RecordApp,
    video: Video,
    file: File,
    ticket: ReadTicket,
    token: PreviewCancelToken,
    denseMotion: Boolean = false
): Filmstrip? {
    val (source, url) = app.media.locate(video) ?: return null
    token.throwIfCancelled()
    ticket.checkActive()
    val retriever = MediaMetadataRetriever()
    var lease: Bridge.Lease? = null
    var rangeSource: RangeDataSource? = null
    token.onCancel {
        ticket.cancel()
        rangeSource?.close()
        lease?.close()
    }
    val temp = File(file.parentFile, file.name + ".tmp")
    try {
        file.parentFile?.mkdirs()
        if (url.startsWith("content:")) retriever.setDataSource(app, Uri.parse(url))
        else {
            val createdLease = app.bridge.lease(source, url, ticket, sequential = false)
            lease = createdLease
            val createdSource = RangeDataSource(createdLease.url, source.size, prefetchBlocks = 4)
            createdSource.budgetAllowsPrefetch = { ticket.budgetRemaining() >= BLOCK.toLong() + BLOCK }
            rangeSource = createdSource
            token.throwIfCancelled()
            createdSource.ensureLength()
            token.throwIfCancelled()
            retriever.setDataSource(createdSource)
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
        // Keep all samples within the first ~12s (or third of short clips) so the six keyframes
        // sit near the file head where sequential prefetch works and 6 MiB budget never aborts.
        val span = if (duration > 0) minOf(duration / 3, 12_000L).coerceAtLeast(INTERVAL_MS.toLong() * FRAMES)
            else INTERVAL_MS.toLong() * FRAMES
        val step = (span / FRAMES).coerceAtLeast(1)
        val (width, height) = previewDimensions(ratio)
        val sheet = Bitmap.createBitmap(width, height * FRAMES, Bitmap.Config.RGB_565)
        val canvas = Canvas(sheet)
        for (index in 0 until FRAMES) {
            token.throwIfCancelled()
            currentCoroutineContext().ensureActive()
            if (index == 2 && app.previewQueue.hasQueuedPosters) throw PosterPriorityYield()
            ticket.checkActive()
            val timestamp = index * step * 1000
            val bitmap = retriever.frame(timestamp, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                width, height) ?: retriever.frame(timestamp, MediaMetadataRetriever.OPTION_CLOSEST,
                width, height) ?: run {
                    sheet.recycle()
                    return null
                }
            canvas.drawBitmap(bitmap, null, Rect(0, index * height, width, (index + 1) * height), null)
            bitmap.recycle()
        }
        token.throwIfCancelled()
        storeVisualFrames(app.library, source, sheet)
        temp.outputStream().buffered().use { sheet.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        token.throwIfCancelled()
        if (!temp.renameTo(file)) {
            sheet.recycle()
            return null
        }
        trimPreviews(app.previewDir)
        val blocks = rangeSource?.stats()?.blocksFetched ?: 0
        // Keep full detail on disk for SMART and larger cards. Only the visible dense wall
        // needs the smaller texture. The original sheet has not been handed to Compose.
        val texture = if (denseMotion) {
            Bitmap.createScaledBitmap(sheet, maxOf(1, width / 2), maxOf(1, height / 2) * FRAMES, true)
                .also { if (it !== sheet) sheet.recycle() }
        } else sheet
        return Filmstrip(texture, displaySize.first, displaySize.second, duration, blocks)
    } finally {
        rangeSource?.close()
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
