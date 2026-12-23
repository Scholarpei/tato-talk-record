package tato

import androidx.compose.runtime.*
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*

class DesktopLibrary(val store: DesktopStore, val scope: CoroutineScope) {
    val library = store.library
    val cards = mutableStateListOf<Card>()
    var dialogs by mutableStateOf(emptyList<Dialog>())
    var groups by mutableStateOf(emptyList<Folder>())
    var lists by mutableStateOf(library.lists())
    var filter by mutableStateOf(Browse())
    var status by mutableStateOf("")
    var prompt by mutableStateOf("")
    var selected by mutableStateOf<Card?>(null)
    var playerIndex by mutableIntStateOf(-1)
    var mpv by mutableStateOf<Mpv?>(null)
    var fullscreen by mutableStateOf(false)
    var previewMode by mutableStateOf(library.setting("previews") == "all")
    var continuous by mutableStateOf(true)
    var cellSize by mutableFloatStateOf(library.setting("cell")?.toFloatOrNull() ?: 198f)
    var elapsed by mutableLongStateOf(0)
    var duration by mutableLongStateOf(0)
    var playbackError by mutableStateOf("")
    var incoming by mutableStateOf<List<Item>>(emptyList())
    var pendingSource by mutableStateOf<File?>(null)
    private val syncing = AtomicBoolean()
    private var loading: Job? = null
    private var next: PageKey? = null
    private var skipAt = 0L

    fun work(label: String, task: suspend () -> String) {
        status = label
        scope.launch {
            status = try { task() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: BotFailure) { error.message.orEmpty() }
            catch (_: Exception) { "操作失败，请检查来源与授权后重试" }
        }
    }

    fun load(query: Browse = filter, append: Boolean = false) {
        if (append && (loading?.isActive == true || next == null)) return
        val anchor = if (append) next else null
        filter = query
        loading?.cancel()
        loading = scope.launch {
            val page = withContext(Dispatchers.IO) { library.page(query, anchor) }
            if (anchor == null) {
                cards.clear()
            }
            val existing = cards.mapTo(hashSetOf()) { it.video.rowId }
            cards.addAll(page.items.filter { it.video.rowId !in existing })
            next = page.next
            if (anchor == null) scope.launch {
                val extra = withContext(Dispatchers.IO) { Triple(library.dialogs(), library.folders(), library.lists()) }
                dialogs = extra.first
                groups = extra.second
                lists = extra.third
            }
        }
    }

    fun pick(window: Frame?, title: String, use: (File) -> Unit) {
        val picker = FileDialog(window, title, FileDialog.LOAD)
        picker.isVisible = true
        val file = picker.files.firstOrNull()
        picker.dispose()
        if (file != null) use(file)
    }

    fun file(file: File, account: String = "personal") {
        if (file.extension.lowercase() in setOf("mp4", "webm", "avi", "mov", "mkv", "m4v")) {
            val video = Video("share", "device", "本机分享", library.deviceMessage(file.absolutePath), file.lastModified(),
                size = file.length(), fileName = file.name)
            library.ingest(listOf(Item(video, file.absolutePath)))
            load(Browse())
            return
        }
        pendingSource = file
        work("正在读取目录") {
            val descriptors = withContext(Dispatchers.IO) {
                val items = linkedMapOf<String, Item>()
                CatalogImport.read(file.inputStream(), "import:" + account.ifBlank { "personal" }) { page ->
                    page.forEach { items.putIfAbsent(it.video.dialogId, it) }
                }
                items.values.toList()
            }
            incoming = descriptors
            prompt = if (descriptors.isNotEmpty()) "import" else ""
            if (descriptors.isEmpty()) "没有识别到视频" else "选择要加入的对话"
        }
    }

    fun import(dialogIds: Set<String>) {
        val file = pendingSource
        val items = incoming
        prompt = ""
        work("正在建立索引") {
            val count = withContext(Dispatchers.IO) {
                var updated = 0
                val ingest = { batch: List<Item> ->
                    updated += library.ingest(batch.filter { it.video.dialogId in dialogIds })
                }
                if (file == null) ingest(items)
                else CatalogImport.read(file.inputStream(), items.first().video.account, onPage = ingest)
                updated
            }
            incoming = emptyList()
            pendingSource = null
            load(Browse())
            "本次更新 " + count + " 条"
        }
    }

    fun synchronize(force: Boolean = false) {
        if (!syncing.compareAndSet(false, true)) return
        scope.launch {
            try {
                val before = library.cursor()
                val seq = withContext(Dispatchers.IO) {
                    val key = store.pairing() ?: return@withContext null
                    SyncClient(library, key).sync()
                }
                if (seq != null) {
                    if ((force || before != seq) && playerIndex < 0) load()
                    status = "已同步 · 版本 " + seq
                } else if (force) prompt = "sync"
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                status = "本地已保存，等待同步"
            } finally { syncing.set(false) }
        }
    }

    fun action(card: Card, action: Action, value: Boolean = true, text: String = "") {
        val index = playerIndex
        if (action == Action.DISLIKE && index >= 0) {
            val now = System.nanoTime() / 1_000_000
            if (now - skipAt < 450) return
            skipAt = now
        }
        try {
            library.act(listOf(card.video.fileId), action, value, text)
        } catch (_: Exception) {
            status = "保存失败，当前视频已保留"
            return
        }
        for (i in cards.indices) {
            val old = cards[i]
            if (old.groupId != card.groupId) continue
            cards[i] = when (action) {
                Action.WATCH -> old.copy(watched = true)
                Action.DISLIKE -> old.copy(watched = true, disliked = true)
                Action.RESET -> old.copy(watched = false, disliked = false, position = 0, completed = false)
                Action.FAVORITE -> old.copy(favorite = value)
                Action.LATER -> old.copy(later = value)
                Action.TAGS -> old.copy(tags = text)
                else -> old
            }
        }
        if (index >= 0 && playerIndex == index && action == Action.DISLIKE) advance(1)
    }

    fun favorites(card: Card? = null) {
        selected = card
        lists = library.lists()
        prompt = "lists"
    }

    fun saveMemberships(card: Card, edits: Map<String, Boolean>) {
        library.changeLists(listOf(card.video.fileId), edits)
        lists = library.lists()
        val favorite = library.savedIn(card.video.fileId).isNotEmpty()
        for (i in cards.indices) if (cards[i].groupId == card.groupId) {
            cards[i] = cards[i].copy(favorite = favorite)
        }
        prompt = ""
        if (playerIndex < 0 && filter.filter == Filter.FAVORITE) load()
        synchronize()
    }

    fun play(index: Int) {
        if (index !in cards.indices) return
        if (store.mpvPath() == null) {
            prompt = "mpv"
            return
        }
        store.media.prioritizePlayback()
        playbackError = ""
        elapsed = 0
        duration = cards[index].video.duration
        playerIndex = index
        if (index >= cards.size - 10) load(append = true)
    }

    fun advance(direction: Int) {
        var target = playerIndex + direction
        while (direction > 0 && target in cards.indices && cards[target].disliked) target++
        if (target in cards.indices) play(target)
        else if (direction > 0) {
            status = "已到末尾"
            leavePlayer()
        }
    }

    fun leavePlayer() {
        playerIndex = -1
        fullscreen = false
        store.media.prioritizePlayback()
    }
}
