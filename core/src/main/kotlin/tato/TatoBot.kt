package tato

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

val network: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(12, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .retryOnConnectionFailure(true)
    .build()

/** Resolve again when the socket is opened. A hostname that passed import-time
 * validation must not be able to rebind to a loopback or private address before
 * the media request connects. */
private object PublicDns : Dns {
    private val literalV4 = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")

    override fun lookup(hostname: String): List<InetAddress> {
        // Literal IPs were already checked when the catalog URL was imported.
        // Re-resolving them here would only add latency and break local tests.
        if (literalV4.matches(hostname) || hostname.contains(':')) {
            return Dns.SYSTEM.lookup(hostname)
        }
        val addresses = Dns.SYSTEM.lookup(hostname)
        if (addresses.isEmpty() || addresses.any { !isPublicAddress(it) }) {
            throw UnknownHostException("blocked non-public address for $hostname")
        }
        return addresses
    }
}

/** Media requests never follow redirects: a catalog URL must not be able to
 * bounce the player to a loopback or private-network address. */
val mediaNetwork: OkHttpClient = network.newBuilder()
    .dns(PublicDns)
    .followRedirects(false)
    .followSslRedirects(false)
    .build()

data class BotIdentity(val account: String, val title: String)
data class BotBatch(val items: List<Item>, val count: Int)
private const val MAX_BOT_BODY = 16L * 1024 * 1024

/** Only the public Bot API. Each installation uses its own explicitly configured bot. */
class TatoBot internal constructor(
    private val token: String,
    private val base: HttpUrl,
    http: OkHttpClient
) {
    constructor(token: String) : this(token, "https://api.rct2008.com:8443/".toHttpUrl(), network)

    private val api = http.newBuilder().followRedirects(false).callTimeout(45, TimeUnit.SECONDS).build()

    init {
        require(token.length in 6..512 && token.none { it.isWhitespace() || it in "/?#" }) {
            "请检查机器人令牌"
        }
    }

    private fun request(method: String, fileId: String? = null): JsonObject {
        val endpoint = base.newBuilder().addPathSegment(token).addPathSegment(method).build()
        val request = Request.Builder().url(endpoint)
        if (fileId != null) {
            val body = JsonObject().apply { addProperty("file_id", fileId) }
            request.post(body.toString().toRequestBody("application/json".toMediaType()))
        }
        // The provider puts the token in the URL. Never forward network exceptions to UI or logs.
        return try {
            api.newCall(request.build()).execute().use { response ->
                if (!response.isSuccessful) throw BotFailure("来源请求失败（HTTP " + response.code + "）")
                val body = response.body ?: throw BotFailure("来源没有返回响应体")
                if (body.contentLength() > MAX_BOT_BODY) throw BotFailure("来源响应过大")
                val source = body.source()
                if (source.request(MAX_BOT_BODY + 1)) throw BotFailure("来源响应过大")
                val json = JsonParser.parseReader(source.inputStream().reader()).asJsonObject
                if (json.field("ok") != "true") throw BotFailure("机器人未获授权或暂不可用")
                json
            }
        } catch (failure: BotFailure) {
            throw failure
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw BotFailure("机器人请求已取消")
        } catch (_: Exception) {
            throw BotFailure("无法读取 Tato 机器人响应，请检查连接")
        }
    }

    fun identity(): BotIdentity {
        val data = request("getMe").obj("result") ?: throw BotFailure("来源没有返回身份")
        val id = data.field("id")
        if (id.isEmpty()) throw BotFailure("机器人标识缺失")
        return BotIdentity("bot:" + id, data.field("username").ifBlank { data.field("first_name") })
    }

    fun updates(account: String): BotBatch {
        check(identity().account == account) { "当前机器人与所选目录不一致" }
        val rows = request("getUpdates").getAsJsonArray("result") ?: throw BotFailure("增量格式异常")
        val items = rows.mapNotNull { row ->
            val update = row.asJsonObject
            val msg = update.obj("edited_message") ?: update.obj("message") ?: return@mapNotNull null
            CatalogImport.parse(msg, msg, JsonObject(), account, "机器人消息", 0)
        }
        return BotBatch(items, rows.size())
    }

    fun file(id: String): String {
        require(id.isNotBlank())
        val raw = request("getFile", id).obj("result")?.field("url").orEmpty()
        val url = base.resolve(raw) ?: throw BotFailure("文件地址失效")
        if (raw.isBlank() || url.host != base.host || url.port != base.port || url.scheme != base.scheme ||
            url.username.isNotEmpty() || url.password.isNotEmpty()) throw BotFailure("文件地址与来源不符")
        return url.toString()
    }
}

class BotFailure(message: String) : IOException(message)
