package tato

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException

class TatoPersonalMedia(context: Context) {
    private val application = context.applicationContext
    private val native = NativeTatoSource()
    private val configDir = File(application.noBackupFilesDir, "tato-source")
    private val thumbnailDir = File(application.cacheDir, "tato-thumbnails").also { it.mkdirs() }

    fun source(video: Video): String? =
        if (video.account == "tato" && video.mediaId.isNotBlank()) "tato:${video.mediaId}" else null

    fun poster(video: Video): String? {
        if (video.account != "tato" || video.thumbId.isBlank()) return null
        val name = digest("thumbnail-v1", video.mediaId, video.version.toString()) + ".img"
        val output = File(thumbnailDir, name)
        if (output.length() == 0L) {
            val saved = runCatching {
                native.thumbnail(configDir, video.mediaId, output).ok
            }.getOrDefault(false)
            if (!saved) output.delete()
        }
        return output.takeIf { it.length() > 0L }?.let { Uri.fromFile(it).toString() }
    }

    fun stillAccessible(video: Video): Boolean {
        if (video.account != "tato" || video.mediaId.isBlank()) return false
        return runCatching {
            native.probe(configDir, video.mediaId).ok
        }.getOrDefault(false)
    }

    fun read(video: Video, offset: Long, ticket: ReadTicket): Chunk {
        ticket.checkActive()
        if (video.size <= 0 || offset < 0 || offset >= video.size) {
            throw IOException("视频范围无效")
        }
        val amount = minOf(BLOCK.toLong(), video.size - offset).coerceAtMost(262_144).toInt()
        val bytes = runCatching {
            native.range(configDir, video.mediaId, offset, amount)
        }.getOrNull() ?: throw IOException("Tato 视频范围读取失败")
        if (bytes.isEmpty()) throw IOException("Tato 返回了空视频范围")
        return Chunk(offset, video.size, bytes, "tato:${video.mediaId}:${video.version}")
    }
}
