package tato

import android.content.Context
import android.content.Intent
import android.net.Uri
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
    val v = Video("share", "device", "本机分享", digest(uri.toString()), System.currentTimeMillis(),
        fileName = label, size = size)
    return Item(v, uri.toString())
}
