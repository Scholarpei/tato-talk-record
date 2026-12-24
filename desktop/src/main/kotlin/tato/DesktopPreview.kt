package tato

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Request
import org.jetbrains.skia.Image as SkiaImage

private val previewSlots = Semaphore(2)
private val posterSlots = Semaphore(6)

private fun image(bytes: ByteArray): ImageBitmap = SkiaImage.makeFromEncoded(bytes).toComposeImageBitmap()

private suspend fun preview(store: DesktopStore, video: Video): List<ImageBitmap> {
    val source = store.media.locate(video) ?: return emptyList()
    val ticket = store.media.previewTicket(true)
    val lease = if (source.second.startsWith("https://")) store.bridge.lease(video, source.second, ticket, false) else null
    val target = File(store.thumbs, video.fileId + ".jpg")
    val temp = File(store.thumbs, video.fileId + ".tiles.jpg")
    try {
        val input = lease?.url ?: source.second
        val ffmpeg = store.ffmpegPath() ?: return emptyList()
        val builder = ProcessBuilder(ffmpeg, "-nostdin", "-loglevel", "error", "-i", input, "-an",
            "-vf", "fps=4,scale=240:160:force_original_aspect_ratio=increase,crop=240:160,tile=4x3",
            "-frames:v", "1", "-q:v", "4", "-y", temp.path).redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment().remove("FFREPORT")
        builder.environment().remove("FFMPEG_DATADIR")
        val process = builder.start()
        try {
            repeat(80) {
                currentCoroutineContext().ensureActive()
                ticket.checkActive()
                if (process.waitFor(100, TimeUnit.MILLISECONDS)) {
                    if (process.exitValue() != 0) return emptyList()
                    val grid = javax.imageio.ImageIO.read(temp) ?: return emptyList()
                    return (0 until 12).map { n ->
                        val frame = grid.getSubimage(n % 4 * 240, n / 4 * 160, 240, 160)
                        if (n == 0 && !target.isFile) javax.imageio.ImageIO.write(frame, "jpg", target)
                        frame.toComposeImageBitmap()
                    }
                }
            }
            return emptyList()
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    } finally {
        temp.delete()
        lease?.close()
        store.media.finishPreview(ticket)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun DeskPoster(vm: DesktopLibrary, card: Card, visible: Boolean) {
    val v = card.video
    var hover by remember { mutableStateOf(false) }
    var frame by remember(v.fileId) { mutableStateOf<ImageBitmap?>(null) }
    val still by produceState<ImageBitmap?>(null, v.rowId) {
        value = withContext(Dispatchers.IO) {
            posterSlots.withPermit {
                runCatching {
                    val saved = File(vm.store.thumbs, v.fileId + ".jpg")
                    if (saved.isFile) return@runCatching image(saved.readBytes())
                    val url = vm.store.media.address(v, true) ?: return@runCatching null
                    network.newCall(Request.Builder().url(url).build()).execute().use {
                        if (!it.isSuccessful) return@use null
                        val bytes = it.body!!.byteStream().readNBytes(3145729)
                        if (bytes.size > 3145728) return@use null
                        image(bytes).also { saved.writeBytes(bytes) }
                    }
                }.getOrNull()
            }
        }
    }
    LaunchedEffect(visible, hover, vm.previewMode, v.rowId) {
        frame = null
        if (!visible || !card.playable || (!hover && !vm.previewMode)) return@LaunchedEffect
        delay(350)
        val frames = withContext(Dispatchers.IO) {
            previewSlots.withPermit {
                try { preview(vm.store, v) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { emptyList() }
            }
        }
        if (frames.isNotEmpty()) while (isActive) for (item in frames) {
            frame = item
            delay(250)
        }
    }
    Box(Modifier.fillMaxWidth().aspectRatio(if (v.width > 0) v.ratio.coerceAtLeast(.65f) else 1.45f)
        .clip(RoundedCornerShape(7.dp)).background(Panel)
        .onPointerEvent(PointerEventType.Enter) { hover = true }
        .onPointerEvent(PointerEventType.Exit) { hover = false }) {
        val shown = frame ?: still
        if (shown != null) Image(shown, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(Icons.Outlined.PlayCircleOutline, null, Modifier.align(Alignment.Center).size(38.dp), tint = Muted)
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .45f)))))
        if (card.watched) Icon(Icons.Outlined.CheckCircle, "已看",
            Modifier.align(Alignment.TopEnd).padding(7.dp).size(18.dp), tint = Cyan)
        if (card.favorite) Icon(Icons.Outlined.Bookmark, "已收藏",
            Modifier.align(Alignment.BottomStart).padding(7.dp).size(17.dp), tint = Color.White)
        if (card.sources > 1) Text(card.sources.toString() + " 来源",
            Modifier.align(Alignment.TopStart).padding(7.dp), fontSize = 12.sp)
        val label = if (v.unavailable) "来源失效" else if (!card.playable) "仅目录" else durationText(v.duration)
        Text(label, Modifier.align(Alignment.BottomEnd).padding(7.dp), fontSize = 12.sp)
        if (card.progress > 0) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth(card.progress).height(3.dp).background(Cyan))
    }
}
