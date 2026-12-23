package tato

import android.content.Context
import android.net.Uri
import java.io.File

class TatoPersonalMedia(context: Context) {
    private val application = context.applicationContext
    private val native = NativeTatoSource()
    private val configDir = File(application.noBackupFilesDir, "tato-source")
    private val thumbnailDir = File(application.cacheDir, "tato-thumbnails").also { it.mkdirs() }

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
}
