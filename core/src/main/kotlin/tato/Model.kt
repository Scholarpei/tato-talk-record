package tato

import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

val format = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal fun newId(): String = UUID.randomUUID().toString()

fun digest(vararg parts: String): String {
    val hash = MessageDigest.getInstance("SHA-256")
    for (part in parts) {
        val bytes = part.toByteArray()
        hash.update(bytes.size.toString().toByteArray())
        hash.update(':'.code.toByte())
        hash.update(bytes)
    }
    return hash.digest().hex()
}

fun orientedDimensions(width: Int, height: Int, rotation: Int): Pair<Int, Int> {
    if (width <= 0 || height <= 0) return 0 to 0
    val normalized = ((rotation % 360) + 360) % 360
    return if (normalized == 90 || normalized == 270) height to width else width to height
}

internal fun ByteArray.hex(): String = buildString(size * 2) {
    val digits = "0123456789abcdef"
    for (byte in this@hex) {
        val value = byte.toInt() and 255
        append(digits[value ushr 4])
        append(digits[value and 15])
    }
}

val String.isTatoAccount: Boolean get() = this == "tato" || startsWith("tato:")

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class Video(
    val account: String,
    val chat: String,
    val chatName: String,
    val message: String,
    val sent: Long,
    val slot: Int = 0,
    val version: Long = 0,
    val edited: Long = sent,
    val caption: String = "",
    val fileName: String = "",
    val sender: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val duration: Long = 0,
    val size: Long = 0,
    val mediaId: String = "",
    val thumbId: String = "",
    val post: String = "",
    val unavailable: Boolean = false,
    // Tato's document date remains in version for v1 keys. The native reader
    // separately supplies the version used by inputDocumentFileLocation.
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val referenceVersion: Int = 0
) {
    init {
        require(account.isNotBlank() && chat.isNotBlank() && message.isNotBlank())
        require(size >= 0 && duration >= 0 && sent >= 0 && slot >= 0 && version >= 0)
        require(width in 0..100_000 && height in 0..100_000)
    }

    val dialogId by lazy { digest(account, chat) }
    val messageId by lazy { digest(account, chat, message) }
    val origin by lazy { digest(account, chat, message, slot.toString()) }
    val fileId by lazy {
        // Only a provider-scoped stable reference may identify a cross-chat file.
        val reference = mediaId.ifBlank { origin }
        // Device pickers may report duration only after the first local probe.
        val lengthHint = if (account == "share" && chat == "device") 0 else duration
        val base = digest(account, reference, version.toString(), size.toString(), lengthHint.toString())
        if (referenceVersion == 0) base else digest("reference-v2", base, referenceVersion.toString())
    }
    val rowId by lazy { digest(origin, fileId) }
    val ratio: Float
        get() = if (width > 0 && height > 0) (width.toFloat() / height).coerceIn(0.52f, 1.8f) else 0.76f
}

// Local addresses are deliberately excluded from the serializable directory.
data class Item(val video: Video, val url: String = "", val poster: String = "")

data class Card(
    val video: Video,
    val watched: Boolean,
    val disliked: Boolean,
    val listIds: Set<String>,
    val later: Boolean,
    val position: Long,
    val completed: Boolean,
    val sources: Int,
    val tags: String,
    val groupId: String,
    val playable: Boolean,
    val encodingId: String = video.fileId
) {
    val favorite: Boolean get() = listIds.isNotEmpty()
    val progress: Float get() = when {
        completed -> 1f
        video.duration == 0L -> 0f
        else -> (position.toFloat() / video.duration).coerceIn(0f, 1f)
    }
}

enum class Filter(val label: String) {
    ALL("全部"), FRESH("未看"), SEEN("已看"), RESUME("观看中"),
    FAVORITE("收藏"), LATER("稍后看"), HISTORY("历史"), SKIPPED("不感兴趣")
}

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class Browse(
    val filter: Filter = Filter.ALL,
    val dialogs: Set<String> = emptySet(),
    val originalMessages: Boolean = false,
    val text: String = "",
    val since: Long = 0,
    val until: Long = Long.MAX_VALUE,
    val minDuration: Long = 0,
    val maxDuration: Long = Long.MAX_VALUE,
    val oldest: Boolean = false,
    val availableOnly: Boolean = false,
    val tag: String = "",
    val listId: String = "",
    // Keep the serialized key of existing date anchors when no extra filter is set.
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val watched: Boolean? = null,
    // Source diagnostics can still request raw rows. Dialog walls group each
    // content separately in each dialog, including when multiple are selected.
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val byDialog: Boolean = false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val dateZone: String = ""
) {
    companion object {
        fun dialog(id: String) = Browse(dialogs = setOf(id), byDialog = true)
    }

    fun cardKey(card: Card): String = when {
        originalMessages -> card.video.rowId
        byDialog -> card.video.dialogId + card.groupId
        else -> card.groupId
    }

    val watchFilter: Filter get() = when (filter) {
        Filter.SEEN, Filter.FRESH -> filter
        else -> when (watched) {
            true -> Filter.SEEN
            false -> Filter.FRESH
            null -> Filter.ALL
        }
    }

    fun byWatch(state: Filter): Browse {
        require(state == Filter.ALL || state == Filter.FRESH || state == Filter.SEEN)
        return when (filter) {
            Filter.ALL, Filter.FRESH, Filter.SEEN -> copy(filter = state, watched = null)
            else -> copy(watched = if (state == Filter.ALL) null else state == Filter.SEEN)
        }
    }

    fun clearFilters() = Browse(
        filter = if (filter == Filter.FRESH || filter == Filter.SEEN) Filter.ALL else filter,
        dialogs = dialogs, originalMessages = originalMessages, listId = listId, byDialog = byDialog
    )

    /** Reconcile membership only when returning to the wall, keeping the playing queue stable. */
    fun matchesState(card: Card): Boolean {
        if (tag.isNotBlank() && tag.trim() !in parseTags(card.tags)) return false
        if (listId.isNotEmpty() && listId !in card.listIds) return false
        if (watched != null && watched != card.watched) return false
        return when (filter) {
            Filter.FAVORITE -> card.favorite
            Filter.LATER -> card.later
            Filter.FRESH -> !card.watched
            Filter.SEEN -> card.watched
            Filter.SKIPPED -> card.disliked
            Filter.RESUME -> card.position > 0 && !card.completed && !card.disliked
            else -> true
        }
    }
}

data class Dialog(
    val id: String,
    val title: String,
    val total: Int,
    val fresh: Int,
    val origins: Int = total,
    val latest: Long = 0
)

enum class DedupFileState {
    PENDING, CHECKED, MERGED, NO_PEERS, WAITING_NETWORK, FAILED, INTERRUPTED, SKIPPED
}

data class DedupFile(
    val fileId: String,
    val video: Video,
    val state: DedupFileState,
    val reason: String,
    val mergedSources: Int,
    val checkedAt: Long
)

data class DedupPending(val fileId: String, val bytes: Long)

data class DedupDialog(
    val dialogId: String,
    val title: String,
    val total: Int,
    val done: Int,
    val pending: Int,
    val merged: Int,
    val failed: Int = 0,
    val waiting: Int = 0,
    val skipped: Int = 0,
    val lastChecked: Long = 0
)

@Serializable
data class PageKey(val sortValue: Long, val id: String, val snapshot: Long? = null)
data class CardPage(val items: List<Card>, val next: PageKey?)

enum class ViewMode { SMART, MOTION, OFF }
enum class Action {
    WATCH, RESET, DISLIKE, UNDO_DISLIKE, FAVORITE, LATER, TAGS, PROGRESS, MERGE, SEPARATE
}

/** The relation's sharing scope. FILE means one encoding can be played from
 * either side. CONTENT means different encodings share content-level state. */
@Serializable
enum class RelationKind { FILE, CONTENT }

data class RelationEvidence(
    val first: String,
    val second: String,
    val linked: Boolean,
    val reason: String,
    val kind: RelationKind,
    val operation: String,
    val recordedAt: Long,
    val algorithm: String,
    val account: String,
    val blockedBy: String = ""
)

data class IdentityConflict(
    val id: String,
    val first: String,
    val second: String,
    val description: String,
    val operation: String,
    val blockedBy: String
)

@Serializable
data class Event(
    val action: Action,
    val file: String,
    val time: Long,
    val epoch: String = "",
    val value: Boolean = false,
    val text: String = "",
    val session: String = "",
    val position: Long = 0,
    val elapsed: Long = 0,
    val completed: Boolean = false,
    val origin: String = "",
    val threshold: Long = 0,
    val relation: RelationKind = RelationKind.CONTENT,
    val algorithm: String = "",
    val batch: String = "",
    val evidenceRows: List<String> = emptyList()
)

@Serializable
data class Folder(val id: String, val title: String, val dialogs: Set<String>, val deleted: Boolean = false)

const val DEFAULT_LIST = "default"

@Serializable
data class FavoriteList(val id: String, val title: String, val deleted: Boolean = false, val count: Int = 0)

data class FavoriteOverview(val lists: List<FavoriteList> = emptyList(), val total: Int = 0)

@Serializable
data class Change(
    val id: String,
    val device: String,
    val serial: Long,
    val known: Long,
    val type: String,
    val data: String,
    val schema: Int = 1
)

data class Confirmed(val seq: Long, val change: Change)

/** A server record that could not be authenticated or decoded. It is retained
 * for diagnostics and skipped so one poisoned row cannot stall every replica. */
data class SkippedRecord(
    val seq: Long,
    val id: String,
    val kind: String,
    val reason: String
)
