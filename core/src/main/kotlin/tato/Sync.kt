package tato

import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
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
internal data class Receipt(val id: String, val seq: Long)

@Serializable
private data class UploadResponse(val receipts: List<Receipt> = emptyList())

@Serializable
internal data class SyncPage(
    val generation: String, val head: Long, val records: List<Envelope>,
    val escrowRequested: Boolean = false
)

@Serializable
data class Device(val id: String, val name: String, val admin: Boolean)

@Serializable
data class ServerStatus(
    val generation: String, val head: Long, val last_backup: String, val backup_status: String,
    val escrowed: Boolean = false, val last_local: String = ""
) {
    val backupLabel: String get() = when (backup_status) {
        "local" -> "VPS 本地快照已保存（北京时间 $last_local）· 未启用异地备份"
        "exported" -> "加密备份已保存到 VPS · 未上传 GitHub " + last_backup.take(15)
        "verified" -> "最近校验通过 " + last_backup.take(15)
        "uploaded" -> "最近备份已上传（未做恢复演练） " + last_backup.take(15)
        "failed" -> if (last_local.isBlank()) "最近备份失败，请检查服务器配置"
            else "最近备份任务失败。上次 VPS 本地快照：北京时间 $last_local"
        "running" -> "备份正在进行"
        else -> "尚无已校验的备份"
    }
}

private val encoder = Base64.getUrlEncoder().withoutPadding()
private val decoder = Base64.getUrlDecoder()
private val rng = SecureRandom()
private const val MAX_SYNC_BODY = 8L * 1024 * 1024

fun newLibraryKey(): String = encoder.encodeToString(ByteArray(32).also(rng::nextBytes))

fun pairingInstructions(addDevice: Boolean): String {
    val option = if (addDevice) "" else " --admin"
    return "用 SSH 登录同步服务器，以 root 身份按部署方式运行一条命令。\n\n" +
        "systemd（默认目录）\nrunuser -u tato-sync -- /usr/local/bin/tato-sync --data /var/lib/tato-sync pair$option\n\n" +
        "Docker Compose（在 server 目录）\ndocker compose exec sync tato-sync pair$option\n\n" +
        "将终端输出的配对码填到新设备，10 分钟内有效，只能使用一次。过期后重新运行命令。\n" +
        if (addDevice) "新设备填写相同的服务地址和原来的恢复密钥。"
        else "首次建库用 --admin 授予管理员权限。加入已有库时去掉 --admin，并使用原来的恢复密钥。"
}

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
        val plain = clear.decodeToString()
        val change = try {
            format.decodeFromString<Change>(plain)
        } catch (failure: IllegalArgumentException) {
            throw IllegalStateException("无法读取同步记录，请升级客户端", failure)
        }
        check(change.schema == 1) { "同步记录版本不兼容，请升级客户端" }
        if (change.id != item.id) throw IOException("同步记录标识不符")
        if (item.digest.isNotBlank() && digest(plain) != item.digest) {
            throw IOException("同步记录摘要不符")
        }
        return Confirmed(item.seq, change)
    }
}

data class SyncPlan(val generation: String, val head: Long, val cursor: Long, val pending: Long) {
    internal fun checkLocal(library: Library) {
        check(cursor == library.cursor() && pending == library.backlog()) { "本机数据已变化，请刷新后重新确认" }
    }
}

enum class ReplaceTarget(val label: String) {
    LOCAL("用服务器覆盖本机"), SERVER("用本机覆盖服务器")
}

data class Replacement(val target: ReplaceTarget, val plan: SyncPlan) {
    val description: String get() = when (target) {
        ReplaceTarget.LOCAL -> "先保存本机副本，再用服务器版本 "+ plan.head +
            " 重建本机目录和观看记录。本机待上传的 " + plan.pending + " 条操作将从当前库移除。"
        ReplaceTarget.SERVER -> "先保存服务器快照，再移除服务器上本机尚未接收的 " +
            (plan.head - plan.cursor) + " 条操作，写入本机待上传的 " + plan.pending +
            " 条操作。其他设备需用服务器覆盖本机后才能继续同步。"
    }
}

class SyncClient(private val library: Library, private val credentials: Pairing) {
    private val cipher = LibraryCipher(credentials.libraryKey)
    private var escrowAttempted = false

    companion object {
        private val transport = network.newBuilder().followRedirects(false)
            .eventListenerFactory { call ->
                requireNotNull(call.request().tag(TrafficMeter::class.java)).listener(TrafficKind.SYNC)
            }
            .writeTimeout(25, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS).build()

        private fun call(meter: TrafficMeter, base: String, route: String, token: String = "",
                         payload: String? = null, delete: Boolean = false): String {
            val root = base.trimEnd('/').toHttpUrl()
            require(root.isHttps || root.host in setOf("127.0.0.1", "localhost")) { "远程服务必须使用 HTTPS" }
            require(root.username.isEmpty() && root.password.isEmpty() && root.query == null && root.fragment == null)
            val request = Request.Builder().url(root.toString().trimEnd('/') + "/v1/" + route)
                .tag(TrafficMeter::class.java, meter)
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
            val data = format.parseToJsonElement(call(library.traffic, base, "devices/pair", payload = body.toString())).jsonObject
            val generation = data.getValue("generation").jsonPrimitive.content
            val previous = data["restoredFrom"]?.jsonPrimitive?.content.orEmpty()
            check(library.generation() in setOf("", generation, previous)) { "本地目录属于其他同步世代，请先对账" }
            val token = data.getValue("token").jsonPrimitive.content
            val escrowed = data["escrowRequested"]?.jsonPrimitive?.booleanOrNull == true &&
                escrow(library.traffic, base, token, key)
            return Pairing(base, token, key, generation,
                data.getValue("admin").jsonPrimitive.boolean, previous,
                data["restoredHead"]?.jsonPrimitive?.long ?: 0L, escrowed)
        }

        private fun escrow(meter: TrafficMeter, base: String, token: String, key: String): Boolean = try {
            call(meter, base, "library-key", token, buildJsonObject { put("key", key) }.toString())
            true
        } catch (_: IOException) {
            false
        }
    }

    private fun api(route: String, payload: String? = null, delete: Boolean = false) =
        call(library.traffic, credentials.base, route, credentials.token, payload, delete)

    /** Pairing uploads the key once. Older pairings get a second chance on the
     * first sync after the server gains a backup recipient. */
    private fun ensureEscrow() {
        if (credentials.escrowed || escrowAttempted) return
        escrowAttempted = true
        escrow(library.traffic, credentials.base, credentials.token, credentials.libraryKey)
    }

    fun status(): ServerStatus = format.decodeFromString(api("status"))
    fun devices(): List<Device> = format.decodeFromString(api("devices"))
    fun revoke(id: String) {
        require(id.matches(Regex("[A-Za-z0-9-]+")))
        api("devices/$id", delete = true)
    }
    fun backup() { api("backups", "{}") }

    fun plan(server: ServerStatus) = synchronized(library) {
        SyncPlan(server.generation, server.head, library.cursor(), library.backlog())
    }

    fun download(): Long = synchronized(library.syncLock) {
        check(!needsReconciliation()) { "请先核对恢复点" }
        pull()
    }

    fun replace(request: Replacement, save: (Pairing) -> Unit): Long = synchronized(library.syncLock) {
        val updated = when (request.target) {
            ReplaceTarget.LOCAL -> replaceLocal(request.plan)
            ReplaceTarget.SERVER -> replaceServer(request.plan)
        }
        save(updated)
        if (request.target == ReplaceTarget.SERVER) SyncClient(library, updated).download() else library.cursor()
    }

    fun replaceLocal(expected: SyncPlan): Pairing = synchronized(library.syncLock) {
        check(expected.head > 0 && expected.generation.matches(Regex("[a-zA-Z0-9_-]+")))
        check(plan(status()) == expected) { "数据已变化，请刷新后重新确认" }
        val file = File.createTempFile("tato-restore-", ".sqlite")
        try {
            Library(file.absolutePath).use { target ->
                while (target.cursor() < expected.head) {
                    val before = target.cursor()
                    val route = "snapshot?generation=" + expected.generation + "&after=$before&through=" + expected.head
                    val page = format.decodeFromString<SyncPage>(api("$route&limit=128"))
                    check(page.generation == expected.generation && page.head == expected.head && page.records.isNotEmpty())
                    val records = page.records.mapIndexed { index, item ->
                        check(item.seq == before + index + 1 && item.seq <= expected.head)
                        cipher.open(item)
                    }
                    target.accept(expected.generation, records)
                }
            }
            check(plan(status()) == expected) { "数据已变化，请刷新后重新确认" }
            library.installSnapshot(file, expected)
            credentials.copy(generation = expected.generation, restoredFrom = "", restoredHead = 0)
        } finally {
            file.delete()
            File(file.path + "-wal").delete()
            File(file.path + "-shm").delete()
        }
    }

    /** Keep the shared prefix and replace the unseen server tail with this device's outbox. */
    fun replaceServer(expected: SyncPlan): Pairing = synchronized(library.syncLock) {
        check(credentials.admin && !needsReconciliation() && expected.generation == credentials.generation)
        check(expected.head > expected.cursor && expected.cursor + expected.pending > 0 && library.quarantined().isEmpty())
        check(plan(status()) == expected) { "数据已变化，请刷新后重新确认" }
        val prefixId = synchronized(library) {
            library.db.string("SELECT id FROM log WHERE seq=?", expected.cursor).orEmpty()
        }
        val batch = newId()
        var offset = 0L
        var generation: String
        do {
            val records = mutableListOf<Envelope>()
            var bytes = 0
            for (change in library.pending(minOf(128L, expected.pending - offset).toInt(), offset)) {
                val item = cipher.seal(change)
                if (bytes > 0 && bytes + item.blob.length > 512 * 1024) break
                records.add(item)
                bytes += item.blob.length
            }
            check(records.isNotEmpty() || expected.pending == 0L)
            val request = buildJsonObject {
                put("generation", expected.generation)
                put("head", expected.head)
                put("prefix", expected.cursor)
                put("prefix_id", prefixId)
                put("batch", batch)
                put("offset", offset)
                put("total", expected.pending)
                put("records", format.encodeToJsonElement(records))
            }
            val response = format.parseToJsonElement(api("replace", request.toString())).jsonObject
            offset += records.size
            check(response.getValue("received").jsonPrimitive.long == offset)
            generation = response["generation"]?.jsonPrimitive?.content.orEmpty()
        } while (offset < expected.pending)
        check(generation.isNotBlank() && generation != expected.generation)
        synchronized(library) { library.db.save("generation", generation) }
        credentials.copy(generation = generation, restoredFrom = "", restoredHead = 0)
    }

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
        while (true) {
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
            // Pin the first head and require progress on each page, even for large restores.
            if (target == null) target = page.head
            check(page.head == target) { "同步分页版本发生变化" }
            if (page.escrowRequested) ensureEscrow()
            val records = mutableListOf<Confirmed>()
            val skipped = mutableListOf<SkippedRecord>()
            for ((index, envelope) in page.records.withIndex()) {
                check(envelope.seq == before + index + 1 && envelope.seq <= page.head) { "同步分页序号异常" }
                try {
                    records += cipher.open(envelope)
                } catch (failure: IOException) {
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
        pull()
        var pending = library.backlog()
        while (pending > 0) {
            val batch = library.uploadBatch(minOf(128L, pending).toInt(), cipher)
            if (batch.isEmpty()) break
            val (changes, envelopes) = batch.unzip()
            val body = buildJsonObject {
                put("generation", credentials.generation)
                put("records", format.encodeToJsonElement(envelopes))
            }
            val response = format.decodeFromString<UploadResponse>(api("operations", body.toString()))
            if (!library.acceptUpload(credentials.generation, changes, response.receipts)) {
                pull()
                check(library.pending(1).firstOrNull()?.id != envelopes.first().id) { "同步确认尚未到达" }
            }
            pending -= envelopes.size
        }
        library.cursor()
    }
}
