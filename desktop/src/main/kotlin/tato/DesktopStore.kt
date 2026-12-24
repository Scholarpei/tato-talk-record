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
    fun disconnect() { file("sync").delete() }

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

    fun disconnectBot() {
        file("bot").delete()
        library.set("bot", "")
        media.forgetAddresses()
        cache.clear()
    }

    fun mpvPath(): File? {
        val install = System.getProperty("compose.application.resources.dir")
        return listOfNotNull(library.setting("libmpv"), System.getenv("TATO_LIBMPV"),
            install?.let { File(it, "libmpv-2.dll").path })
            .map { File(it) }.firstOrNull { it.isFile }
    }

    override fun close() {
        bridge.close()
        media.close()
        library.close()
    }
}
