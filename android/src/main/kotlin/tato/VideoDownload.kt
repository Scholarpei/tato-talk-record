package tato

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

enum class DownloadStatus { RUNNING, DONE, FAILED }

data class DownloadState(
    val status: DownloadStatus,
    val received: Long = 0,
    val total: Long = 0,
    val message: String? = null
) {
    val progress: Float?
        get() = if (status == DownloadStatus.RUNNING && total > 0)
            (received.toFloat() / total).coerceIn(0f, 1f) else null
}

/** Destination abstraction keeps the transfer testable without a real MediaStore. */
internal interface DownloadSink {
    fun open(total: Long): OutputStream
    fun commit()
    fun abandon()
}

internal val Context.mediaAlbum: String
    get() = if (packageName.endsWith(".acceptance")) "映迹·调试" else "映迹"
private const val DOWNLOAD_PREFS = "video-downloads"
private const val DOWNLOAD_LANES = 32
private const val DOWNLOAD_BUFFER = 64 * 1024
private val VIDEO_EXTENSIONS = setOf(
    "mp4", "m4v", "mov", "webm", "mkv", "avi", "3gp", "flv", "f4v",
    "ts", "mts", "m2ts", "wmv", "ogv", "mpg", "mpeg"
)

/**
 * Reuses the playback bridge and its shared block cache. A download is one long loopback
 * GET, so missing blocks are fetched through the same version checks, lane window and
 * in-flight de-duplication that playback uses, and completed blocks stay available to
 * the player.
 */
internal class VideoDownloads(
    private val context: Context,
    private val bridge: () -> Bridge,
    private val scope: CoroutineScope,
    private val notify: (String) -> Unit,
    private val client: OkHttpClient = mediaNetwork
) {
    internal var sinkFactory: (Video) -> DownloadSink = { MediaStoreSink(context, it) }
    internal var savedChecker: (Video) -> Boolean = { isSavedInMediaStore(it) }

    private val states = mutableStateMapOf<String, DownloadState>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val calls = ConcurrentHashMap<String, Call>()
    private val permits = Semaphore(2)

    fun state(fileId: String): DownloadState? = states[fileId]

    fun toggle(video: Video, address: String) {
        when {
            jobs[video.fileId]?.isActive == true -> cancel(video.fileId)
            states[video.fileId]?.status == DownloadStatus.DONE -> {
                val key = video.fileId
                scope.launch(Dispatchers.IO) {
                    if (jobs[key]?.isActive == true) return@launch
                    if (savedChecker(video)) {
                        TatoDiagnostics.info("download", "exists file=${key.take(8)} action=alreadySaved")
                        notify("已在相册「${context.mediaAlbum}」中")
                    } else if (jobs[key]?.isActive != true) {
                        start(video, address)
                    }
                }
            }
            else -> start(video, address)
        }
    }

    fun refreshExisting(video: Video) {
        val key = video.fileId
        scope.launch(Dispatchers.IO) {
            if (jobs[key]?.isActive == true) return@launch
            val saved = savedChecker(video)
            if (jobs[key]?.isActive == true) return@launch
            val current = states[key]
            if (saved) {
                if (current?.status != DownloadStatus.DONE || current.total != video.size) {
                    states[key] = DownloadState(DownloadStatus.DONE, video.size, video.size)
                    TatoDiagnostics.info("download", "recognized file=${key.take(8)} size=${video.size}")
                }
            } else if (current?.status == DownloadStatus.DONE) {
                states.remove(key)
            }
        }
    }

    private fun isSavedInMediaStore(video: Video): Boolean {
        val prefs = context.getSharedPreferences(DOWNLOAD_PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getString(video.fileId, null)
        if (stored == null) return adoptAlbumMatch(video, prefs)
        val uri = stored.substringBefore('\n')
        val recordedSize = stored.substringAfter('\n', "").toLongOrNull() ?: -1L
        val projection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            arrayOf(MediaStore.Video.Media.SIZE, MediaStore.Video.Media.IS_PENDING)
        } else {
            arrayOf(MediaStore.Video.Media.SIZE)
        }
        val found = runCatching {
            resolver().query(Uri.parse(uri), projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use false
                val size = cursor.getLong(0)
                val pending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) cursor.getInt(1) else 0
                pending == 0 && (recordedSize <= 0L || size == recordedSize) &&
                    (video.size <= 0L || size == video.size)
            } ?: false
        }.getOrDefault(false)
        if (!found && prefs.getString(video.fileId, null) == stored) {
            prefs.edit().remove(video.fileId).commit()
        }
        return found
    }

    private fun adoptAlbumMatch(
        video: Video,
        prefs: android.content.SharedPreferences
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.RELATIVE_PATH
        )
        val found = runCatching {
            resolver().query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Video.Media.DISPLAY_NAME}=? AND ${MediaStore.Video.Media.IS_PENDING}=0",
                arrayOf(downloadName(video)),
                "${MediaStore.Video.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val size = cursor.getLong(1)
                    val folder = cursor.getString(2).orEmpty().trimEnd('/')
                    if (folder == "Movies/${context.mediaAlbum}" && (video.size <= 0L || size == video.size)) {
                        return@use ContentUris.withAppendedId(
                            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cursor.getLong(0)
                        )
                    }
                }
                null
            }
        }.getOrNull() ?: return false
        TatoDiagnostics.info("download", "adopt file=${video.fileId.take(8)} uri=$found")
        prefs.edit().putString(video.fileId, "$found\n${video.size}").commit()
        return true
    }

    fun start(video: Video, address: String) {
        cancel(video.fileId)
        val key = video.fileId
        val startedAt = System.currentTimeMillis()
        states[key] = DownloadState(DownloadStatus.RUNNING, 0, video.size)
        TatoDiagnostics.info(
            "download",
            "start file=${key.take(8)} size=${video.size} kind=${sourceKind(address)}"
        )
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val token = coroutineContext[Job]
            fun current() = jobs[key] === token
            try {
                val written = permits.withPermit { transfer(video, address, key) }
                if (current()) {
                    states[key] = DownloadState(DownloadStatus.DONE, written, written)
                    TatoDiagnostics.info(
                        "download",
                        "done file=${key.take(8)} bytes=$written ms=${System.currentTimeMillis() - startedAt}"
                    )
                    notify("已保存到相册")
                }
            } catch (cancelled: CancellationException) {
                if (current()) {
                    states.remove(key)
                    notify("已取消下载")
                }
                throw cancelled
            } catch (failure: Exception) {
                if (!isActive) {
                    if (current()) {
                        states.remove(key)
                        notify("已取消下载")
                    }
                } else if (current()) {
                    TatoDiagnostics.error("download", "failed file=${key.take(8)}", failure)
                    states[key] = DownloadState(DownloadStatus.FAILED, message = failure.message)
                    notify(if (address.startsWith("content:") || address.startsWith("file:"))
                        "保存到相册失败，请检查存储空间" else "下载失败，请重试")
                }
            } finally {
                jobs.remove(key, token)
                calls.remove(key)
            }
        }
        jobs[key] = job
        job.start()
    }

    fun cancel(fileId: String) {
        if (jobs[fileId]?.isActive == true || calls.containsKey(fileId)) {
            TatoDiagnostics.info("download", "cancel file=${fileId.take(8)}")
        }
        jobs[fileId]?.cancel()
        calls[fileId]?.cancel()
    }

    private suspend fun transfer(video: Video, address: String, key: String): Long {
        val sink = sinkFactory(video)
        var committed = false
        try {
            var written = 0L
            var expected = 0L
            when {
                address.startsWith("content:") -> {
                    val uri = Uri.parse(address)
                    val total = video.size.takeIf { it > 0 } ?: localSize(uri)
                    expected = total
                    resolver().openInputStream(uri)?.use { input ->
                        sink.open(total).use { output -> written = copy(input, output, total, key) }
                    } ?: throw IOException("无法读取本地视频")
                }
                address.startsWith("file:") || address.startsWith("/") -> {
                    val file = File(Uri.parse(address).path ?: address)
                    val total = video.size.takeIf { it > 0 } ?: file.length()
                    expected = total
                    file.inputStream().use { input ->
                        sink.open(total).use { output -> written = copy(input, output, total, key) }
                    }
                }
                else -> {
                    val lease = bridge().lease(video, address, ReadTicket(kind = TrafficKind.DOWNLOAD),
                        startupLanes = DOWNLOAD_LANES)
                    TatoDiagnostics.info(
                        "download",
                        "lease file=${key.take(8)} lanes=${lease.lanes} kind=${sourceKind(address)}"
                    )
                    try {
                        val call = client.newCall(
                            Request.Builder().url(lease.url).header("Accept-Encoding", "identity").build()
                        )
                        calls[key] = call
                        call.execute().use { response ->
                            if (!response.isSuccessful) throw IOException("下载来源 HTTP ${response.code}")
                            val body = response.body ?: throw IOException("来源未提供视频")
                            val total = body.contentLength()
                            expected = total
                            sink.open(total).use { output ->
                                written = copy(body.byteStream(), output, total, key)
                            }
                        }
                    } finally {
                        lease.close()
                    }
                }
            }
            if (expected > 0 && written != expected) throw IOException("视频下载数量不符")
            if (written <= 0) throw IOException("下载内容为空")
            sink.commit()
            committed = true
            return written
        } finally {
            if (!committed) sink.abandon()
            calls.remove(key)
        }
    }

    private fun copy(input: InputStream, output: OutputStream, total: Long, key: String): Long {
        val buffer = ByteArray(DOWNLOAD_BUFFER)
        var received = 0L
        var last = System.nanoTime()
        var lastBucket = -1
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
            received += count
            val now = System.nanoTime()
            val percent = if (total > 0) (received * 100 / total).toInt() else -1
            if (percent >= 0 && percent / 10 != lastBucket) {
                lastBucket = percent / 10
                TatoDiagnostics.info(
                    "download",
                    "progress file=${key.take(8)} percent=$percent received=$received total=$total"
                )
            }
            if (now - last >= 250_000_000L || (total > 0 && received >= total)) {
                last = now
                states[key] = DownloadState(DownloadStatus.RUNNING, received, total)
            }
        }
        output.flush()
        states[key] = DownloadState(DownloadStatus.RUNNING, received, total)
        return received
    }

    private fun resolver() = context.contentResolver

    private fun localSize(uri: Uri): Long = runCatching {
        resolver().query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0).coerceAtLeast(0L) else 0L
        } ?: 0L
    }.getOrDefault(0L)

    private fun sourceKind(address: String): String = when {
        address.startsWith("content:") -> "content"
        address.startsWith("file:") || address.startsWith("/") -> "file"
        address.startsWith("tato:") -> "tato"
        address == "cache:" -> "cache"
        else -> "http"
    }
}

internal fun needsStoragePermission(context: Context): Boolean =
    Build.VERSION.SDK_INT <= Build.VERSION_CODES.P && ContextCompat.checkSelfPermission(
        context, Manifest.permission.WRITE_EXTERNAL_STORAGE
    ) != PackageManager.PERMISSION_GRANTED

internal fun downloadName(video: Video): String {
    val raw = video.fileName.trim().ifBlank { "tato-" + video.fileId.take(8) }
    val dot = raw.lastIndexOf('.')
    val stem = (if (dot > 0) raw.substring(0, dot) else raw)
        .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
        .trim(' ', '.')
        .take(80)
        .ifBlank { "tato-video" }
    val extension = if (dot > 0) raw.substring(dot + 1).lowercase(Locale.ROOT) else ""
    val safeExtension = if (extension in VIDEO_EXTENSIONS) extension else "mp4"
    return "$stem.$safeExtension"
}

internal class MediaStoreSink(private val context: Context, private val video: Video) : DownloadSink {
    private val resolver = context.contentResolver
    private var uri: Uri? = null
    private var path: String? = null
    private var mime = "video/mp4"

    override fun open(total: Long): OutputStream {
        val name = downloadName(video)
        mime = mimeType(name)
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/${context.mediaAlbum}")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            } else {
                @Suppress("DEPRECATION")
                val directory = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), context.mediaAlbum
                )
                if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建相册目录")
                val target = uniqueFile(directory, name)
                path = target.absolutePath
                @Suppress("DEPRECATION")
                put(MediaStore.Video.Media.DATA, target.absolutePath)
            }
        }
        val inserted = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("无法创建相册条目")
        uri = inserted
        TatoDiagnostics.info(
            "download",
            "open file=${video.fileId.take(8)} name=$name total=$total mime=$mime"
        )
        val stream = resolver.openOutputStream(inserted)
        if (stream == null) {
            abandon()
            throw IOException("无法写入相册")
        }
        return stream
    }

    override fun commit() {
        val target = uri ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val updated = resolver.update(
                target, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null
            )
            if (updated == 0) throw IOException("无法发布到相册")
            TatoDiagnostics.info("download", "commit file=${video.fileId.take(8)} uri=$target")
        } else {
            path?.let { MediaScannerConnection.scanFile(context, arrayOf(it), arrayOf(mime), null) }
            TatoDiagnostics.info("download", "commit file=${video.fileId.take(8)} path=$path")
        }
        context.getSharedPreferences(DOWNLOAD_PREFS, Context.MODE_PRIVATE)
            .edit().putString(video.fileId, "$target\n${video.size}").commit()
    }

    override fun abandon() {
        uri?.let {
            runCatching { resolver.delete(it, null, null) }
            TatoDiagnostics.info("download", "abandon file=${video.fileId.take(8)} uri=$it")
            val prefs = context.getSharedPreferences(DOWNLOAD_PREFS, Context.MODE_PRIVATE)
            if (prefs.getString(video.fileId, null)?.substringBefore('\n') == it.toString()) {
                prefs.edit().remove(video.fileId).commit()
            }
        }
        path?.let {
            runCatching { File(it).delete() }
            TatoDiagnostics.info("download", "abandon file=${video.fileId.take(8)} path=$it")
        }
        uri = null
        path = null
    }

    private fun mimeType(name: String): String =
        downloadMimeType(name)

    private fun uniqueFile(directory: File, name: String): File {
        return synchronized(NAME_LOCK) {
            var candidate = File(directory, name)
            if (!candidate.exists()) return@synchronized candidate
            val dot = name.lastIndexOf('.')
            val stem = if (dot > 0) name.substring(0, dot) else name
            val extension = if (dot > 0) name.substring(dot) else ""
            var index = 1
            while (candidate.exists()) {
                candidate = File(directory, "$stem ($index)$extension")
                index++
            }
            candidate
        }
    }
}

private val NAME_LOCK = Any()

internal fun downloadMimeType(name: String): String {
    val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: when (extension) {
        "flv", "f4v" -> "video/x-flv"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "ts", "mts", "m2ts" -> "video/mp2t"
        "wmv" -> "video/x-ms-wmv"
        "ogv" -> "video/ogg"
        "mpg", "mpeg" -> "video/mpeg"
        else -> "video/mp4"
    }
}

@Composable
internal fun DownloadControl(state: DownloadState?, onDownload: () -> Unit, onCancel: () -> Unit) {
    val running = state?.status == DownloadStatus.RUNNING
    Row(verticalAlignment = Alignment.CenterVertically) {
        val progress = state?.progress
        if (running && progress != null) {
            Text(
                "${(progress * 100).roundToInt()}%",
                style = MaterialTheme.typography.labelSmall,
                color = Aqua,
                modifier = Modifier.padding(start = 6.dp)
            )
        }
        IconButton(
            onClick = if (running) onCancel else onDownload,
            modifier = Modifier.semantics {
                contentDescription = when {
                    running -> "取消下载"
                    state?.status == DownloadStatus.DONE -> "已保存到相册"
                    state?.status == DownloadStatus.FAILED -> "下载失败，点按重试"
                    else -> "下载"
                }
            }
        ) {
            if (running) {
                if (progress == null) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(23.dp), strokeWidth = 2.dp, color = Aqua
                    )
                } else {
                    CircularProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.size(23.dp),
                        strokeWidth = 2.dp,
                        color = Aqua,
                        trackColor = Color.White.copy(alpha = .24f)
                    )
                }
            } else {
                val failed = state?.status == DownloadStatus.FAILED
                Icon(
                    when (state?.status) {
                        DownloadStatus.DONE -> Icons.Outlined.Check
                        DownloadStatus.FAILED -> Icons.Outlined.ErrorOutline
                        else -> Icons.Outlined.FileDownload
                    },
                    null,
                    tint = if (failed) Color(0xFFFFB4AB) else Ink,
                    modifier = Modifier.size(23.dp)
                )
            }
        }
    }
}
