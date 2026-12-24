package tato

import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

class DesktopStore(val folder: File) : AutoCloseable {
    init { check(folder.isDirectory || folder.mkdirs()) }
    val library = Library(File(folder,"library.sqlite").path)
    val cache = RangeCache(File(folder, "media"), 2L * 1024 * 1024 * 1024)
    val media = MediaAccess(library, cache, bot = { account ->
        if (account == library.setting("bot")) read("bot")?.let { TatoBot(it) } else null
    })
    val bridge = Bridge(cache).apply { parallelism = library.setting("lanes")?.toIntOrNull() ?: 1 }
    val thumbs = File(folder,"posters").also { it.mkdirs() }

    private fun file(name: String) = File(folder, name + ".dpapi")

    private fun read(name: String): String? {
        val path = file(name)
        if (!path.exists()) return null
        return Crypt32Util.cryptUnprotectData(path.readBytes()).decodeToString()
    }

    private fun save(name: String, secret: String) {
        val temp = File(folder, name + ".tmp")
        temp.writeBytes(Crypt32Util.cryptProtectData(secret.toByteArray()))
        Files.move(temp.toPath(), file(name).toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    fun pairing() = read("sync")?.let { format.decodeFromString<Pairing>(it) }
    fun connect(credentials: Pairing) = save("sync", format.encodeToString(credentials))
    fun disconnect(): Boolean = runCatching {
        Files.deleteIfExists(file("sync").toPath())
        true
    }.getOrDefault(false)

    fun pollBot(token: String): BotBatch {
        val bot = TatoBot(token.ifBlank { read("bot") ?: error("请填写令牌") })
        val identity = bot.identity()
        val batch = bot.updates(identity.account)
        if (token.isNotBlank()) {
            save("bot", token)
            library.set("bot", identity.account)
        }
        return batch
    }

    fun disconnectBot(): Boolean {
        val removed = runCatching { Files.deleteIfExists(file("bot").toPath()); true }.getOrDefault(false)
        library.set("bot", "")
        media.forgetAddresses()
        cache.clear()
        return removed
    }

    fun mpvPath(): File? {
        val install = System.getProperty("compose.application.resources.dir")
        val dataRoot = runCatching { folder.canonicalPath + File.separator }.getOrNull()
        val candidate = listOfNotNull(library.setting("libmpv"), System.getenv("TATO_LIBMPV"),
            install?.let { File(it, "libmpv-2.dll").path })
            .map { File(it) }
            .firstOrNull {
                val canonical = runCatching { it.canonicalPath }.getOrNull() ?: return@firstOrNull false
                it.isAbsolute && it.isFile &&
                    it.name.lowercase() in setOf("libmpv-2.dll", "mpv-2.dll") &&
                    !it.path.startsWith("\\\\") &&
                    (dataRoot == null || !canonical.startsWith(dataRoot))
            } ?: return null
        val expected = library.setting("libmpv.sha256")
        return if (expected.isNullOrBlank() || hash(candidate).equals(expected, true)) candidate else null
    }

    fun hash(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    /** Resolve an absolute ffmpeg executable. Never let CreateProcess search
     * the current directory or a writable PATH entry implicitly. */
    fun ffmpegPath(): String? {
        val executable = if (System.getProperty("os.name").lowercase().contains("win")) "ffmpeg.exe" else "ffmpeg"
        val candidates = buildList {
            library.setting("ffmpeg")?.takeIf { it.isNotBlank() }?.let(::add)
            System.getenv("TATO_FFMPEG")?.takeIf { it.isNotBlank() }?.let(::add)
            System.getenv("PATH").orEmpty().split(File.pathSeparator).forEach { directory ->
                if (directory.isBlank() || directory == ".") return@forEach
                add(File(directory, executable).absolutePath)
            }
        }
        return candidates.map(::File).firstOrNull {
            it.isAbsolute && it.isFile && !it.path.startsWith("\\\\")
        }?.absolutePath
    }

    override fun close() {
        bridge.close()
        media.close()
        library.close()
    }
}
