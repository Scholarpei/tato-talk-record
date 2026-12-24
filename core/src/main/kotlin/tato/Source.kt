package tato

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.InputStream
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun JsonObject.field(name: String): String =
    get(name)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

internal fun JsonObject.number(name: String) = field(name).toLongOrNull() ?: 0L
internal fun JsonObject.obj(name: String) = get(name)?.takeIf { it.isJsonObject }?.asJsonObject

fun safeHttps(address: String): String {
    val url = address.toHttpUrlOrNull() ?: return ""
    return if (url.isHttps && url.username.isEmpty() && url.password.isEmpty()) url.toString() else ""
}

fun safePost(link: String): String {
    if (link.matches(Regex("""pt://resolve/?\?domain=[a-zA-Z0-9_]+&post=[0-9]+"""))) return link
    val url = safeHttps(link).toHttpUrlOrNull() ?: return ""
    return if (url.host in setOf("tato.im", "tatotalk.cc", "potato.im", "pt.im") && url.query == null)
        url.toString() else ""
}

private fun timestamp(raw: String): Long {
    raw.toLongOrNull()?.let { return if (it in 0..9_999_999_999L) it * 1000 else it }
    if (raw.isBlank()) return 0
    return runCatching { Instant.parse(raw).toEpochMilli() }.getOrElse {
        runCatching {
            LocalDateTime.parse(raw.replace(' ', 'T')).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrDefault(0)
    }
}

private val videoFile = Regex("""(?i)\.(mp4|m4v|avi|mkv|webm|mov|3gp|ts|flv|mpg|mpeg|wmv)$""")

private fun caption(parts: JsonArray): String = buildString {
    for (part in parts) {
        if (part.isJsonPrimitive) append(part.asString)
        if (part.isJsonObject) append(part.asJsonObject.field("text"))
    }
}

data class ImportReport(val messages: Int, val videos: Int, val skipped: Int)

data class SourceSummary(
    val dialogs: List<Dialog>,
    val report: ImportReport,
    val digest: String
)

data class IndexStatus(val scanned: Int, val total: Int, val updated: Int)

object CatalogImport {
    /** Fingerprint the actual stream before using a saved page boundary. A replaced
     * export at the same URI must be scanned from the beginning. */
    fun inspect(input: InputStream, account: String, cancelled: () -> Boolean = { false }): SourceSummary {
        val sha = java.security.MessageDigest.getInstance("SHA-256")
        val counts = linkedMapOf<String, Dialog>()
        val report = read(java.security.DigestInputStream(input, sha), account, cancelled = cancelled) { page ->
            for ((video) in page) {
                val previous = counts[video.dialogId]
                counts[video.dialogId] = Dialog(video.dialogId, video.chatName, (previous?.total ?: 0) + 1, 0,
                    latest = maxOf(previous?.latest ?: 0L, video.sent))
            }
        }
        return SourceSummary(counts.values.toList(), report, sha.digest().hex())
    }

    fun index(
        library: Library,
        input: InputStream,
        account: String,
        summary: SourceSummary,
        dialogs: Set<String>,
        since: Long,
        cancelled: () -> Boolean = { false },
        progress: (IndexStatus) -> Unit = {}
    ): Int {
        val scope = digest("import-v1", account, summary.digest, dialogs.sorted().joinToString(), since.toString())
        val saved = library.boundary(scope)
        val resume = if (saved?.second == false) saved.first.toIntOrNull() ?: 0 else 0
        var scanned = 0
        var updated = 0
        val sha = java.security.MessageDigest.getInstance("SHA-256")
        read(java.security.DigestInputStream(input, sha), account, cancelled = cancelled) { page ->
            scanned += page.size
            if (scanned > resume) {
                val items = page.filter { it.video.dialogId in dialogs && it.video.sent >= since }
                updated += library.ingest(items, scope, HistoryPage(items, scanned.toString(), false))
            }
            progress(IndexStatus(scanned, summary.report.videos, updated))
        }
        if (sha.digest().hex() != summary.digest) {
            library.ingest(emptyList(), scope, HistoryPage(emptyList(), null, false))
            throw IllegalArgumentException("导入期间目录发生变化，请重新选择文件")
        }
        library.ingest(emptyList(), scope, HistoryPage(emptyList(), null, true))
        return updated
    }

    /** Stream large exports one message at a time. The callback commits bounded batches. */
    fun read(
        input: InputStream,
        account: String,
        fallbackTitle: String = "导入记录",
        cancelled: () -> Boolean = { false },
        onPage: (List<Item>) -> Unit
    ): ImportReport {
        require(account.isNotBlank())
        var messages = 0
        var videos = 0
        var rejected = 0
        val batch = ArrayList<Item>(128)
        fun flush() {
            if (batch.isEmpty()) return
            onPage(batch.toList())
            batch.clear()
        }
        fun accept(raw: JsonObject, parent: JsonObject) {
            messages++
            val record = raw.obj("message") ?: raw.obj("edited_message") ?: raw
            val parts = record.get("attachments")?.takeIf { it.isJsonArray }?.asJsonArray
            val attachments = parts?.filter { it.isJsonObject }?.map { it.asJsonObject } ?: listOf(record)
            attachments.forEachIndexed { index, media ->
                val item = try {
                    parse(record, media, parent, account, fallbackTitle, index)
                } catch (_: IllegalArgumentException) {
                    rejected++
                    null
                }
                if (item != null) {
                    batch.add(item)
                    videos++
                    if (batch.size >= 128) flush()
                }
            }
        }
        JsonReader(input.bufferedReader()).use { reader ->
            // Multiple top-level objects (JSONL) and arrays are both supported.
            reader.strictness = Strictness.LENIENT
            fun visit(depth: Int, parent: JsonObject) {
                if (cancelled()) throw java.util.concurrent.CancellationException()
                require(depth <= 8) { "目录嵌套过深" }
                when (reader.peek()) {
                    JsonToken.BEGIN_ARRAY -> {
                        reader.beginArray()
                        while (reader.hasNext()) visit(depth + 1, parent)
                        reader.endArray()
                    }
                    JsonToken.BEGIN_OBJECT -> {
                        reader.beginObject()
                        val obj = JsonObject()
                        var wrapper = false
                        while (reader.hasNext()) {
                            val key = reader.nextName()
                            if (key in setOf("messages", "list", "chats", "result", "items") &&
                                reader.peek() in setOf(JsonToken.BEGIN_ARRAY, JsonToken.BEGIN_OBJECT)
                            ) {
                                wrapper = true
                                visit(depth + 1, obj)
                            } else {
                                obj.add(key, JsonParser.parseReader(reader))
                            }
                        }
                        reader.endObject()
                        if (!wrapper) accept(obj, parent)
                    }
                    else -> reader.skipValue()
                }
            }
            while (reader.peek() != JsonToken.END_DOCUMENT) visit(0, JsonObject())
        }
        flush()
        return ImportReport(messages, videos, rejected)
    }

    internal fun parse(
        msg: JsonObject, part: JsonObject, parent: JsonObject, account: String, fallback: String, slot: Int
    ): Item? {
        val media = part.obj("video") ?: part.obj("document") ?: part
        val desc = part.field("media")
        val file = media.field("file_name").ifBlank { media.field("file").substringAfterLast('/') }
        val url = safeHttps(media.field("url").ifBlank { media.field("video_url") })
        val isVideo = part.obj("video") != null || media.field("mime_type").startsWith("video/") ||
            media.field("media_type") in setOf("video", "video_file", "video_message") ||
            media.field("type") == "video" || videoFile.containsMatchIn(file) ||
            desc.startsWith("[视频]") || desc.startsWith("[video]", true) ||
            videoFile.containsMatchIn(url.substringBefore('?')) || media.has("video_url")
        if (!isVideo) return null

        val chat = msg.obj("chat")
        val chatId = chat?.field("id").orEmpty().ifBlank {
            msg.field("chat_id").ifBlank { msg.field("peer").ifBlank { parent.field("id") } }
        }
        val chatTitle = chat?.field("title").orEmpty().ifBlank {
            msg.field("chat_name").ifBlank { parent.field("name").ifBlank { chatId.ifBlank { fallback } } }
        }
        val chatType = chat?.field("type").orEmpty().ifBlank { parent.field("type") }
        val message = msg.field("message_id").ifBlank {
            msg.field("real_id").takeUnless { it == "0" }.orEmpty().ifBlank { msg.field("id") }
        }
        require(message.isNotBlank())
        val date = timestamp(msg.field("date_unixtime").ifBlank { msg.field("date") })
        val title = msg.field("caption").ifBlank {
            msg.get("text")?.takeIf { it.isJsonArray }?.let { caption(it.asJsonArray) } ?: msg.field("text")
        }
        val from = msg.obj("from")
        val duration = media.number("duration_ms").takeIf { it > 0 }
            ?: media.number("duration_seconds").coerceAtLeast(media.number("duration")) * 1000
        val fileId = media.field("media_id").ifBlank { media.field("file_id") }
        val video = Video(
            account = account, chat = chatType + ":" + chatId.ifBlank { digest(fallback, chatTitle) },
            chatName = chatTitle.take(512), message = message, sent = date, slot = slot,
            version = media.number("revision"),
            edited = maxOf(date, timestamp(msg.field("edit_date")), timestamp(msg.field("edited_unixtime"))),
            caption = title.take(16384),
            fileName = file.ifBlank { desc.removePrefix("[视频]").trim() }.take(512),
            sender = msg.field("from_name").ifBlank { msg.field("from").ifBlank { from?.field("first_name").orEmpty() } },
            width = media.number("width").toInt(), height = media.number("height").toInt(),
            duration = duration, size = media.number("file_size").coerceAtLeast(media.number("size")),
            mediaId = fileId.takeIf { "://" !in it }?.take(512).orEmpty(),
            thumbId = media.obj("thumb")?.field("file_id").orEmpty(),
            post = safePost(msg.field("post_url").ifBlank { msg.field("link") }),
            unavailable = msg.field("deleted") == "true"
        )
        val poster = safeHttps(media.field("thumbnail").ifBlank { media.field("poster") })
        return Item(video, url, poster)
    }
}

data class HistoryPage(val records: List<Item>, val next: String?, val complete: Boolean)

fun scanPages(
    from: String?,
    cancelled: () -> Boolean,
    fetch: (String?) -> HistoryPage,
    commit: (HistoryPage) -> Unit
) {
    val seen = mutableSetOf<String?>()
    var cursor = from
    while (!cancelled()) {
        seen.add(cursor)
        val page = fetch(cursor)
        if (cancelled()) return
        check(page.complete || (!page.next.isNullOrBlank() && page.next !in seen)) { "来源分页没有前进" }
        commit(page)
        if (page.complete) return
        cursor = page.next
    }
}
