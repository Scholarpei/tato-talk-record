package tato

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.*
import android.provider.MediaStore.Images.Media
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import kotlin.coroutines.resume
import kotlin.math.roundToInt

private const val FRAME_MS = 125L

private fun OutputStream.little(value: Int, count: Int) {
    repeat(count) { write(value ushr (8 * it)) }
}

// Encoders may add VP8X and colour profile chunks. ANMF only accepts the image payload.
private fun ByteArray.imageChunk(): IntRange {
    val buffer = java.nio.ByteBuffer.wrap(this).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    var offset = 12
    while (offset <= size - 8) {
        val tag = String(this, offset, 4, Charsets.US_ASCII)
        val length = buffer.getInt(offset + 4)
        require(length in 0..(size - offset - 8))
        val end = offset + 8 + length + length % 2
        require(end <= size)
        if (tag == "VP8 " || tag == "VP8L") return offset until end
        offset = end
    }
    error("Missing WebP image chunk")
}
internal class Capture(val width: Int, val height: Int, val frames: List<ByteArray>) {
    val animated = frames.size > 1
    val mime = if (animated) "image/webp" else "image/png"
    val name = "IMG_${System.currentTimeMillis()}." + if (animated) "webp" else "png"

    fun writeTo(out: OutputStream) = with(out) {
        if (!animated) return@with write(frames.single())
        fun tag(text: String) = write(text.toByteArray())
        fun dimensions() {
            little(width - 1, 3)
            little(height - 1, 3)
        }
        tag("RIFF")
        val chunks = frames.map { it.imageChunk() }
        little(36 + chunks.sumOf { 24 + it.count() }, 4)
        tag("WEBPVP8X")
        little(10, 4)
        little(2, 4)
        dimensions()
        tag("ANIM")
        little(6, 4)
        little(0, 4)
        little(0, 2)
        frames.forEachIndexed { index, frame ->
            val chunk = chunks[index]
            tag("ANMF")
            little(16 + chunk.count(), 4)
            little(0, 3)
            little(0, 3)
            dimensions()
            little(FRAME_MS.toInt(), 3)
            write(2)
            write(frame, chunk.first, chunk.count())
        }
    }

    fun save(context: Context): android.net.Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(Media.DISPLAY_NAME, name)
            put(Media.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= 29) {
                put(Media.RELATIVE_PATH, "Pictures/${context.mediaAlbum}")
                put(Media.IS_PENDING, 1)
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), context.mediaAlbum)
                dir.mkdirs()
                put(Media.DATA, File(dir, name).absolutePath)
            }
        }
        val uri = checkNotNull(resolver.insert(Media.EXTERNAL_CONTENT_URI, values))
        try {
            checkNotNull(resolver.openOutputStream(uri)).buffered().use(::writeTo)
            if (Build.VERSION.SDK_INT >= 29) {
                check(resolver.update(uri, ContentValues().apply { put(Media.IS_PENDING, 0) }, null, null) == 1)
            }
        } catch (failure: Exception) {
            resolver.delete(uri, null, null)
            throw failure
        }
        TatoDiagnostics.info("player", "capture saved mime=$mime frames=${frames.size}")
        return uri
    }

    fun share(context: Context): Intent {
        val dir = File(context.cacheDir, "captures").apply { mkdirs() }
        dir.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 86400000L }?.forEach { it.delete() }
        val file = File(dir, name)
        file.outputStream().buffered().use(::writeTo)
        val uri = FileProvider.getUriForFile(context, context.packageName + ".captures", file)
        return Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "分享截图")
    }
}

@Suppress("DEPRECATION")
internal suspend fun copyFrames(surface: SurfaceView, width: Int, height: Int, animated: Boolean): Capture {
    val scale = minOf(1f, (if (animated) 640f else 3840f) / maxOf(width, height))
    val bitmap = Bitmap.createBitmap((width * scale).roundToInt().coerceAtLeast(1),
        (height * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    bitmap.setHasAlpha(false)
    val start = SystemClock.elapsedRealtime()
    val frames = List(if (animated) 40 else 1) { index ->
        delay(start + index * FRAME_MS - SystemClock.elapsedRealtime())
        val status = suspendCancellableCoroutine { continuation ->
            PixelCopy.request(surface, bitmap, { continuation.resume(it) }, Handler(Looper.getMainLooper()))
        }
        check(status == PixelCopy.SUCCESS) { "PixelCopy $status" }
        withContext(Dispatchers.Default) {
            val bytes = ByteArrayOutputStream()
            val format = if (animated) Bitmap.CompressFormat.WEBP else Bitmap.CompressFormat.PNG
            check(bitmap.compress(format, 82, bytes))
            bytes.toByteArray()
        }
    }
    return Capture(bitmap.width, bitmap.height, frames)
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun CaptureButton(surface: SurfaceView?, width: Int, height: Int, playing: Boolean,
    hold: (Boolean) -> Unit, notice: (String) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var shot by remember { mutableStateOf<Capture?>(null) }
    val isPlaying by rememberUpdatedState(playing)
    DisposableEffect(busy, shot) {
        hold(busy || shot != null)
        onDispose { hold(false) }
    }
    fun runAction(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                TatoDiagnostics.error("player", "capture failed", error)
                notice("截图操作失败，请重试")
            } finally {
                busy = false
            }
        }
    }
    fun capture(animated: Boolean) {
        if (surface == null || width <= 0 || height <= 0 || !surface.holder.surface.isValid) return notice("请等待画面加载")
        if (animated && !isPlaying) return notice("请播放后长按录制 5 秒动图")
        runAction { shot = copyFrames(surface, width, height, animated) }
    }
    Box(Modifier.size(48.dp).combinedClickable(onClick = { capture(false) }, onLongClickLabel = "动态截图",
        onLongClick = { capture(true) }), contentAlignment = Alignment.Center) {
        if (busy) CircularProgressIndicator(Modifier.size(24.dp))
        else Icon(Icons.Outlined.PhotoCamera, "截图", tint = Ink)
    }
    val image = shot ?: return
    fun save() = runAction {
        withContext(Dispatchers.IO) { image.save(context) }
        shot = null
        notice("已保存到 Pictures/${context.mediaAlbum}")
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) save() else notice("需要存储权限才能保存到相册")
    }
    var preview by remember(image) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(image) {
        do {
            for (frame in image.frames) {
                preview = withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(frame, 0, frame.size) }
                if (image.animated) delay(FRAME_MS)
            }
        } while (image.animated)
    }
    AlertDialog(onDismissRequest = { if (!busy) shot = null }, text = {
        preview?.let { Image(it.asImageBitmap(), "截图预览", Modifier.fillMaxWidth().heightIn(max = 280.dp)) }
    }, confirmButton = {
        TextButton(enabled = !busy, onClick = {
            if (needsStoragePermission(context)) permission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) else save()
        }) { Text("保存") }
    }, dismissButton = {
        TextButton(enabled = !busy, onClick = {
            runAction { context.startActivity(withContext(Dispatchers.IO) { image.share(context) }) }
        }) { Text("分享") }
    })
}
