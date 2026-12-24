package tato

import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Serializable
data class Pairing(
    val base: String, val token: String, val libraryKey: String, val generation: String, val admin: Boolean,
    val restoredFrom: String = "", val restoredHead: Long = 0
) {
    override fun toString(): String = "Pairing([private])"
}

@Serializable
internal data class Envelope(val id: String, val kind: String, val blob: String, val seq: Long = 0)

@Serializable
internal data class SyncPage(val generation: String, val head: Long, val records: List<Envelope>)

@Serializable
data class Device(val id: String, val name: String, val admin: Boolean)

@Serializable
data class ServerStatus(val generation: String, val head: Long, val last_backup: String, val backup_status: String) {
    val backupLabel: String get() = when (backup_status) {
        "verified" -> "最近校验通过 " + last_backup.take(15)
        "failed" -> "最近备份失败，请检查服务器配置"
        "running" -> "备份正在进行"
        else -> "尚无已校验的备份"
    }
}

private val encoder = Base64.getUrlEncoder().withoutPadding()
private val decoder = Base64.getUrlDecoder()
private val rng = SecureRandom()

fun newLibraryKey(): String = encoder.encodeToString(ByteArray(32).also(rng::nextBytes))

internal class LibraryCipher(key: String) {
    private val aes = SecretKeySpec(decoder.decode(key).also { require(it.size == 32) }, "AES")

    fun seal(change: Change): Envelope {
        val kind = if (change.type in setOf("catalog", "link", "fingerprint", "scope")) "catalog" else "user"
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aes)
        cipher.updateAAD((kind + ":" + change.id).toByteArray())
        val data = format.encodeToString(change).toByteArray()
        return Envelope(change.id, kind, encoder.encodeToString(cipher.iv + cipher.doFinal(data)))
    }

    fun open(item: Envelope): Confirmed {
        val bytes = decoder.decode(item.blob)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, aes, GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD((item.kind + ":" + item.id).toByteArray())
        val change = format.decodeFromString<Change>(cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString())
        check(change.id == item.id)
        return Confirmed(item.seq, change)
    }
}

class SyncClient(private val library: Library, private val credentials: Pairing) {
    private val cipher = LibraryCipher(credentials.libraryKey)

    companion object {
        private val transport = network.newBuilder().followRedirects(false).callTimeout(60, TimeUnit.SECONDS).build()

        private fun call(base: String, route: String, token: String = "", payload: String? = null, delete: Boolean = false): String {
            val root = base.trimEnd('/').toHttpUrl()
            require(root.isHttps || root.host in setOf("127.0.0.1", "localhost")) { "远程服务必须使用 HTTPS" }
            require(root.username.isEmpty() && root.password.isEmpty() && root.query == null && root.fragment == null)
            val request = Request.Builder().url(root.toString().trimEnd('/') + "/v1/" + route)
            if (token.isNotEmpty()) request.header("Authorization", "Bearer " + token)
            if (payload != null) request.post(payload.toRequestBody("application/json".toMediaType()))
            if (delete) request.delete()
            transport.newCall(request.build()).execute().use { response ->
                when (response.code) {
                    401, 403 -> throw IOException("配对码失效或设备未获授权")
                    409 -> throw IOException("同步世代、恢复密钥或操作冲突，请先核对设备")
                    429 -> throw IOException("同步请求过多，请稍后重试")
                }
                if (!response.isSuccessful) throw IOException("同步失败（HTTP " + response.code + "）")
                return response.body!!.string()
            }
        }

        fun pair(library: Library, base: String, code: String, key: String, name: String): Pairing {
            require(decoder.decode(key).size == 32) { "恢复密钥格式不正确" }
            val body = buildJsonObject {
                put("code", code)
                put("device", library.device)
                put("name", name.take(64))
                put("key_id", digest("library", key))
                put("generation", library.generation())
            }
            val data = format.parseToJsonElement(call(base, "devices/pair", payload = body.toString())).jsonObject
            val generation = data.getValue("generation").jsonPrimitive.content
            val previous = data["restoredFrom"]?.jsonPrimitive?.content.orEmpty()
            check(library.generation() in setOf("", generation, previous)) { "本地目录属于其他同步世代，请先对账" }
            return Pairing(base, data.getValue("token").jsonPrimitive.content, key, generation,
                data.getValue("admin").jsonPrimitive.boolean, previous, data["restoredHead"]?.jsonPrimitive?.long ?: 0L)
        }
    }

    private fun api(route: String, payload: String? = null, delete: Boolean = false) =
        call(credentials.base, route, credentials.token, payload, delete)

    fun status(): ServerStatus = format.decodeFromString(api("status"))
    fun devices(): List<Device> = format.decodeFromString(api("devices"))
    fun revoke(id: String) {
        require(id.matches(Regex("[A-Za-z0-9-]+")))
        api("devices/$id", delete = true)
    }
    fun backup() { api("backups", "{}") }

    fun needsReconciliation() = library.generation().let { it.isNotBlank() && it != credentials.generation }

    /** Verify the restored prefix before returning later local operations to the outbox. */
    fun reconcile() = synchronized(library.syncLock) {
        check(needsReconciliation() && credentials.restoredFrom == library.generation())
        val through = minOf(library.cursor(), credentials.restoredHead)
        var after = 0L
        while (after < through) {
            val page = format.decodeFromString<SyncPage>(
                api("snapshot?generation=" + credentials.generation + "&after=$after&through=$through")
            )
            check(page.generation == credentials.generation && page.head == through && page.records.isNotEmpty())
            val records = page.records.map(cipher::open)
            for (record in records) {
                check(record.seq == after + 1)
                after = record.seq
            }
            library.verifyBaseline(records)
        }
        library.adoptRestore(credentials, after)
        sync()
    }

    private fun pull(): Long {
        var target: Long? = null
        while (true) {
            val before = library.cursor()
            val generation = credentials.generation
            require(generation.matches(Regex("[a-zA-Z0-9_-]+")))
            val fixed = target?.let { "&through=$it" }.orEmpty()
            val page = format.decodeFromString<SyncPage>(
                api("changes?generation=$generation&after=$before&limit=128$fixed")
            )
            check(page.generation == generation && page.head >= before) { "远端已恢复，请先对账" }
            if (target == null) target = page.head
            library.accept(generation, page.records.map(cipher::open))
            if (library.cursor() >= target) return library.cursor()
            check(library.cursor() > before) { "同步服务缺少中间记录" }
        }
    }

    /** Limit one round to items present at start. New local actions stay in the next outbox batch. */
    fun sync(): Long = synchronized(library.syncLock) {
        check(!needsReconciliation()) { "请核对恢复点再继续同步" }
        pull()
        var pending = library.backlog()
        while (pending > 0) {
            val page = library.pending(minOf(32L, pending).toInt())
            if (page.isEmpty()) break
            val envelopes = mutableListOf<Envelope>()
            var bytes = 0
            for (change in page) {
                val envelope = library.sealed(change, cipher)
                if (bytes > 0 && bytes + envelope.blob.length > 3_000_000) break
                bytes += envelope.blob.length
                envelopes.add(envelope)
            }
            val body = buildJsonObject {
                put("generation", credentials.generation)
                put("records", format.encodeToJsonElement(envelopes))
            }
            api("operations", body.toString())
            pull()
            check(library.pending(1).firstOrNull()?.id != envelopes.first().id) { "同步确认尚未到达" }
            pending -= envelopes.size
        }
        library.cursor()
    }
}
