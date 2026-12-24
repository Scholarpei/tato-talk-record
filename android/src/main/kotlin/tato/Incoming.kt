package tato

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.media.MediaMetadataRetriever
import android.graphics.Bitmap
import java.io.File
import android.provider.OpenableColumns

data class Incoming(val title: String, val items: List<Item> = emptyList(), val json: Uri? = null)

@Suppress("DEPRECATION")
fun receive(context: Context, intent: Intent): Incoming? {
    if (intent.action !in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) return null
    val stream = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
    val uris = if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
        intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
    } else listOfNotNull(stream)
    if (intent.type == "application/json" && stream?.scheme == "content") {
        return Incoming("导入分享的目录", json = stream)
    }
    if (intent.type?.startsWith("video/") == true && uris.isNotEmpty()) {
        return Incoming("接收 " + uris.size + " 个视频", uris.take(100).mapNotNull { localVideo(context, it) })
    }
    val message = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
    val address = Regex("""(?:https://|pt://)[^\s<>"'，。]+""").find(message)?.value ?: return null
    val post = safePost(address)
    val media = safeHttps(address).takeIf { it.substringBefore('?').matches(Regex("""(?i).*\.(mp4|m4v|mov|webm|mkv)""")) }.orEmpty()
    if (post.isBlank() && media.isBlank()) return null
    val video = Video("share", "links", "收到的分享", digest(address), System.currentTimeMillis(),
        caption = if (post.isNotBlank()) "原消息" else "分享的视频", post = post)
    return Incoming("将链接加入视频库？", listOf(Item(video, media)))
}

fun localVideo(context: Context, uri: Uri): Item? {
    if (uri.scheme != "content") return null
    val resolver = context.contentResolver
    if (context.checkUriPermission(uri, android.os.Process.myPid(), android.os.Process.myUid(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION) != android.content.pm.PackageManager.PERMISSION_GRANTED) return null
    if (resolver.getType(uri)?.startsWith("video/") != true) return null
    // Android caps persisted URI grants. Retain the most recent 400 so a new
    // share does not silently fail after the limit is reached.
    val persisted = resolver.persistedUriPermissions
    if (persisted.size >= 400) {
        persisted.sortedBy { it.persistedTime }.take(persisted.size - 399).forEach { grant ->
            val flags = (if (grant.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                (if (grant.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            runCatching { resolver.releasePersistableUriPermission(grant.uri, flags) }
        }
    }
    runCatching { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    var label = "分享的视频"
    var size = 0L
    runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) {
                label = it.getString(0) ?: label
                size = it.getLong(1).coerceAtLeast(0)
            }
        }
    }
    val id = digest(uri.toString())
    val poster = File(context.cacheDir, "shared-posters/poster-$id.jpg")
    var width = 0
    var height = 0
    var duration = 0L
    if (uri.authority in setOf("com.android.providers.media.documents", "media",
            "com.android.externalstorage.documents")) {
        runCatching {
            val reader = MediaMetadataRetriever()
            try {
                reader.setDataSource(context, uri)
                width = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                height = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rotation = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()
                if (rotation == 90 || rotation == 270) {
                    val previousHeight = height
                    height = width
                    width = previousHeight
                }
                duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                val frame = reader.frame(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 480)
                if (frame != null) {
                    poster.parentFile?.mkdirs()
                    poster.outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 86, it) }
                    frame.recycle()
                }
            } finally {
                reader.release()
            }
        }
    }
    val localId = (context.applicationContext as RecordApp).library.deviceMessage(uri.toString())
    val v = Video("share", "device", "本机分享", localId, System.currentTimeMillis(),
        fileName = label, size = size, width = width, height = height, duration = duration)
    return Item(v, uri.toString(), if (poster.isFile) poster.path else "")
}
