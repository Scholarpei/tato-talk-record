package tato

import android.content.Context
import android.graphics.BitmapFactory
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

class TatoPersonalMedia(context: Context) {
    private val application = context.applicationContext as RecordApp
    private val native = NativeTatoSource()
    private val configDir = File(application.noBackupFilesDir, "tato-source")
    private val thumbnailDir = File(application.noBackupFilesDir, "media/thumbnails").also { it.mkdirs() }
    private val posterLocks = ConcurrentHashMap<String, Any>()

    @Volatile private var active: String? = null

    @Synchronized
    fun ensureAccount(): String? {
        active?.let { return it }
        val library = application.library
        if (library.setting("tatoSource") != "1" || File(configDir, "authkey.bin").length() != 256L) return null
        val account = runCatching { native.scope(configDir) }.getOrElse {
            TatoDiagnostics.error("source.account", "account scope failed", it)
            throw it
        }
        val upgrade = library.setting("tatoAccount") == null && library.setting("tatoFreshLogin") != "1"
        if (upgrade) {
            // Idempotent copy first. Once SQLite publishes the binding a crash
            // cannot strand an account with an empty scan checkpoint.
            ScanStore(application).upgrade(account)
            TatoAvatarCache.upgrade(application, account)
        }
        library.selectTatoAccount(account, upgrade)
        library.bindLegacyRanges(account, application.media.cache)
        active = account
        return account
    }

    @Synchronized
    fun disconnect() {
        active = null
        application.library.set("tatoSource", "0")
    }

    fun source(video: Video): String? {
        if (!video.account.isTatoAccount || video.mediaId.isBlank() || video.unavailable) return null
        if (ensureAccount() != video.account) return null
        return if (native.resolve(configDir, video)) "tato:${video.mediaId}" else null
    }

    private fun thumbnailFile(video: Video): File =
        File(thumbnailDir, digest("thumbnail-v3", video.account, video.rowId, video.thumbId) + ".jpg")

    fun cachedPoster(video: Video): String? {
        if (!video.account.isTatoAccount || video.thumbId.isBlank()) return null
        if (video.account != (application.library.setting("tatoAccount") ?: "tato")) return null
        if (video.account == "tato" || application.library.hasLegacyThumbnail(video)) {
            val old = File(thumbnailDir, digest("thumbnail-v2", video.mediaId, video.version.toString()) + ".jpg")
            if (old.length() > 0) return old.path
        }
        return thumbnailFile(video).takeIf { it.length() > 0 }?.path
    }

    fun poster(video: Video): String? {
        if (!video.account.isTatoAccount || video.thumbId.isBlank()) return null
        cachedPoster(video)?.let { return it }
        val output = thumbnailFile(video)
        val name = output.name
        if (video.unavailable || ensureAccount() != video.account) return null
        synchronized(posterLocks.computeIfAbsent(name) { Any() }) {
            if (output.length() == 0L) {
                val temporary = File(thumbnailDir, name + ".part")
                val saved = runCatching {
                    if (!native.thumbnail(configDir, video, temporary).ok) return@runCatching false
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

    fun retainedSource(video: Video): String? {
        if (!video.unavailable || video.mediaId.isBlank() || video.account != ensureAccount()) return null
        if (!native.probe(configDir, video).ok) return null
        return "tato:${video.mediaId}"
    }

    fun confirmedMissing(video: Video, witness: Video? = null): Boolean {
        if (!video.account.isTatoAccount || video.mediaId.isBlank() || ensureAccount() != video.account) return false
        return runCatching {
            when (native.messageStatus(configDir, video)) {
                "missing" -> true
                // Some chats return an empty vector on withdrawal. Only trust
                // that observation after a successful same-dialog control lookup.
                "empty" -> witness != null && witness.dialogId == video.dialogId &&
                    witness.message != video.message && !witness.unavailable &&
                    native.messageStatus(configDir, witness) == "present"
                else -> false
            }
        }.getOrDefault(false)
    }

    fun readBlock(video: Video, offset: Long, amount: Int, ticket: ReadTicket): ByteArray {
        ticket.checkActive()
        if (ensureAccount() != video.account) throw IOException("当前账号无法读取该来源")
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
                native.range(configDir, video, next, missing)
            }.getOrNull() ?: throw IOException("Tato 视频范围读取失败")
            if (bytes.isEmpty() || bytes.size > missing) throw IOException("Tato 返回了无效的视频范围")
            bytes.copyInto(output, filled)
            filled += bytes.size
        }
        return output
    }
}
