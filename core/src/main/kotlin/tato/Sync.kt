package tato

import java.io.IOException
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CancellationException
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
    val restoredFrom: String = "", val restoredHead: Long = 0, val escrowed: Boolean = false
) {
    override fun toString(): String = "Pairing([private])"
}

@Serializable
internal data class Envelope(
    val id: String,
    val kind: String,
    val blob: String,
    val seq: Long = 0,
    val digest: String = ""
)

@Serializable
internal data class SyncPage(val generation: String, val head: Long, val records: List<Envelope>)

@Serializable
data class Device(val id: String, val name: String, val admin: Boolean)

@Serializable
data class ServerStatus(
    val generation: String, val head: Long, val last_backup: String, val backup_status: String,
    val escrowed: Boolean = false
) {
    val backupLabel: String get() = when (backup_status) {
        "verified" -> "最近校验通过 " + last_backup.take(15)
        "uploaded" -> "最近备份已上传（未做恢复演练） " + last_backup.take(15)
        "failed" -> "最近备份失败，请检查服务器配置"
        "running" -> "备份正在进行"
        else -> "尚无已校验的备份"
    }
}

private val encoder = Base64.getUrlEncoder().withoutPadding()
private val decoder = Base64.getUrlDecoder()
private val rng = SecureRandom()
private const val MAX_SYNC_BODY = 8L * 1024 * 1024
private const val MAX_SYNC_PAGES = 256

fun newLibraryKey(): String = encoder.encodeToString(ByteArray(32).also(rng::nextBytes))

internal class LibraryCipher(key: String) {
    private val aes = SecretKeySpec(decoder.decode(key).also { require(it.size == 32) }, "AES")

    fun seal(change: Change): Envelope {
        val kind = if (change.type in setOf("catalog", "link", "fingerprint", "scope")) "catalog" else "user"
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aes)
        cipher.updateAAD((kind + ":" + change.id).toByteArray())
        val plain = format.encodeToString(change)
        val data = plain.toByteArray()
        return Envelope(
            change.id,
            kind,
            encoder.encodeToString(cipher.iv + cipher.doFinal(data)),
            digest = digest(plain)
        )
    }

    fun open(item: Envelope): Confirmed {
        val bytes = try {
            decoder.decode(item.blob)
        } catch (failure: IllegalArgumentException) {
            throw IOException("同步记录编码无效", failure)
        }
        if (bytes.size < 12 + 16) throw IOException("同步记录损坏")
        val clear = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, aes, GCMParameterSpec(128, bytes, 0, 12))
            cipher.updateAAD((item.kind + ":" + item.id).toByteArray())
            cipher.doFinal(bytes, 12, bytes.size - 12)
        } catch (failure: GeneralSecurityException) {
            throw IOException("同步记录认证失败", failure)
        }
        val change = try {
            format.decodeFromString<Change>(clear.decodeToString())
        } catch (failure: Exception) {
            throw IOException("同步记录格式无效", failure)
        }
        if (change.id != item.id) throw IOException("同步记录标识不符")
        if (item.digest.isNotBlank() && digest(format.encodeToString(change)) != item.digest) {
            throw IOException("同步记录摘要不符")
        }
        return Confirmed(item.seq, change)
    }
}

class SyncClient(private val library: Library, private val credentials: Pairing) {
    private val cipher = LibraryCipher(credentials.libraryKey)
    private var escrowAttempted = false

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
                val body = response.body ?: throw IOException("同步服务返回了空响应")
                val source = body.source()
                if (source.request(MAX_SYNC_BODY + 1)) throw IOException("同步响应过大")
                return source.readUtf8()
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
            val token = data.getValue("token").jsonPrimitive.content
            // Best effort: let the server escrow the library key under its age
            // recipient so a GitHub backup can be restored onto a fresh device.
            // Older servers or servers without a backup recipient simply decline.
            val escrowed = try {
                call(base, "library-key", token, buildJsonObject { put("key", key) }.toString())
                true
            } catch (_: Exception) {
                false
            }
            return Pairing(base, token, key, generation,
                data.getValue("admin").jsonPrimitive.boolean, previous,
                data["restoredHead"]?.jsonPrimitive?.long ?: 0L, escrowed)
        }
    }

    private fun api(route: String, payload: String? = null, delete: Boolean = false) =
        call(credentials.base, route, credentials.token, payload, delete)

    /** Pairing uploads the key once. Older pairings get a second chance on the
     * first sync after the server gains a backup recipient. */
    private fun ensureEscrow() {
        if (credentials.escrowed || escrowAttempted) return
        escrowAttempted = true
        runCatching {
            api("library-key", buildJsonObject { put("key", credentials.libraryKey) }.toString())
        }
    }

    fun status(): ServerStatus = format.decodeFromString(api("status"))
    fun devices(): List<Device> = format.decodeFromString(api("devices"))
    fun revoke(id: String) {
        require(id.matches(Regex("[A-Za-z0-9-]+")))
        api("devices/$id", delete = true)
    }
    fun backup() { api("backups", "{}") }

    fun needsReconciliation() = library.setting("recoveryRequired") == "1" ||
        library.generation().let { it.isNotBlank() && it != credentials.generation }

    /** Verify the restored prefix before returning later local operations to the outbox. */
    fun reconcile() = synchronized(library.syncLock) {
        if (library.setting("recoveryRequired") == "1" &&
            credentials.restoredFrom != library.generation()) {
            throw IOException("服务器已回滚到较早状态，请重新配对或从备份恢复本地库")
        }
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
        library.set("recoveryRequired", "0")
        sync()
    }

    private fun pull(): Long {
        var target: Long? = null
        var pages = 0
        while (true) {
            if (++pages > MAX_SYNC_PAGES) throw IOException("同步分页过多")
            val before = library.cursor()
            val generation = credentials.generation
            require(generation.matches(Regex("[a-zA-Z0-9_-]+")))
            val fixed = target?.let { "&through=$it" }.orEmpty()
            val page = format.decodeFromString<SyncPage>(
                api("changes?generation=$generation&after=$before&limit=128$fixed")
            )
            if (page.generation != generation) throw IOException("远端已恢复，请先对账")
            if (page.head < before) {
                library.set("recoveryRequired", "1")
                throw IOException("服务器已回滚到较早状态，请从备份恢复或重新配对")
            }
            if (target == null) target = page.head
            val records = mutableListOf<Confirmed>()
            val skipped = mutableListOf<SkippedRecord>()
            for (envelope in page.records) {
                try {
                    records += cipher.open(envelope)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    // A malformed or foreign record must not stall every replica
                    // forever. Persist it, advance past its sequence and keep
                    // applying the rest of the page.
                    skipped += SkippedRecord(
                        envelope.seq, envelope.id, envelope.kind, failure.javaClass.simpleName
                    )
                }
            }
            library.accept(generation, records, skipped, page.head)
            if (library.cursor() >= target) return library.cursor()
            check(library.cursor() > before) { "同步服务缺少中间记录" }
        }
    }

    /** Limit one round to items present at start. New local actions stay in the next outbox batch. */
    fun sync(): Long = synchronized(library.syncLock) {
        check(!needsReconciliation()) { "请核对恢复点再继续同步" }
        ensureEscrow()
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
