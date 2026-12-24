package tato

import android.content.Context
import android.graphics.BitmapFactory
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

class TatoPersonalMedia(context: Context) {
    private val application = context.applicationContext
    private val native = NativeTatoSource()
    private val configDir = File(application.noBackupFilesDir, "tato-source")
    private val thumbnailDir = File(application.noBackupFilesDir, "media/thumbnails").also { it.mkdirs() }
    private val posterLocks = ConcurrentHashMap<String, Any>()

    fun source(video: Video): String? {
        if (video.account != "tato" || video.mediaId.isBlank()) return null
        if ((application as RecordApp).library.setting("tatoSource") != "1") return null
        return if (native.resolve(configDir, video)) "tato:${video.mediaId}" else null
    }

    fun poster(video: Video): String? {
        if (video.account != "tato" || video.thumbId.isBlank()) return null
        // v2 invalidates the old 320px-first cache after selecting the sharper
        // Tato document thumbnail sizes.
        val name = digest("thumbnail-v2", video.mediaId, video.version.toString()) + ".jpg"
        val output = File(thumbnailDir, name)
        if (output.length() == 0L) synchronized(posterLocks.computeIfAbsent(name) { Any() }) {
            if (output.length() == 0L) {
                val temporary = File(thumbnailDir, name + ".part")
                val saved = runCatching {
                    if (!native.thumbnail(configDir, video.mediaId, temporary).ok) return@runCatching false
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(temporary.path, bounds)
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching false
                    Files.move(
                        temporary.toPath(),
                        output.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                    true
                }.getOrDefault(false)
                if (!saved) temporary.delete()
            }
        }
        return output.takeIf { it.length() > 0L }?.path
    }

    fun confirmedMissing(video: Video): Boolean {
        if (video.account != "tato" || video.mediaId.isBlank()) return false
        return runCatching {
            val result = native.probe(configDir, video.mediaId)
            !result.ok && result.code in setOf("FILE_DELETED", "DOCUMENT_DELETED")
        }.getOrDefault(false)
    }

    fun readBlock(video: Video, offset: Long, amount: Int, ticket: ReadTicket): ByteArray {
        ticket.checkActive()
        if (video.size <= 0 || offset < 0 || offset >= video.size || amount <= 0) {
            throw IOException("视频范围无效")
        }
        val output = ByteArray(amount)
        var filled = 0
        while (filled < amount) {
            ticket.checkActive()
            val next = offset + filled
            val missing = minOf(amount - filled, PERSONAL_BLOCK)
            val bytes = runCatching {
                native.range(configDir, video.mediaId, next, missing)
            }.getOrNull() ?: throw IOException("Tato 视频范围读取失败")
            if (bytes.isEmpty() || bytes.size > missing) throw IOException("Tato 返回了无效的视频范围")
            bytes.copyInto(output, filled)
            filled += bytes.size
        }
        return output
    }
}
