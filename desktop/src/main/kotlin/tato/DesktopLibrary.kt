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
    var overview by mutableStateOf(library.favorites())
    val lists get() = overview.lists
    val chosen = mutableStateMapOf<String, Card>()
    var saving by mutableStateOf<List<Card>>(emptyList())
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
    var incoming by mutableStateOf<List<Dialog>>(emptyList())
    var botItems by mutableStateOf<List<Item>>(emptyList())
    var pendingSource by mutableStateOf<File?>(null)
    private var pendingSummary: SourceSummary? = null
    private var importAccount = "import:personal"
    var indexJob by mutableStateOf<Job?>(null)
    private val syncing = AtomicBoolean()
    private var loading: Job? = null
    private var counts: Job? = null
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
        if (query != filter) chosen.clear()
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
            if (anchor == null) {
                refreshDialogs()
                val extra = withContext(Dispatchers.IO) { library.folders() to library.favorites() }
                groups = extra.first
                overview = extra.second
                if (query.listId.isNotBlank() && lists.none { it.id == query.listId }) load(query.copy(listId = ""))
            }
        }
    }

    fun refreshDialogs() {
        counts?.cancel()
        counts = scope.launch {
            dialogs = withContext(Dispatchers.IO) { library.dialogs() }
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
        if (indexJob != null) { status = "请先暂停当前的目录更新"; return }
        if (file.extension.lowercase() in setOf("mp4", "webm", "avi", "mov", "mkv", "m4v")) {
            val video = Video("share", "device", "本机分享", library.deviceMessage(file.absolutePath), file.lastModified(),
                size = file.length(), fileName = file.name)
            library.ingest(listOf(Item(video, file.absolutePath)))
            load(Browse())
            return
        }
        pendingSource = file
        importAccount = "import:" + account.trim().ifBlank { "personal" }
        work("正在读取目录") {
            val summary = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                CatalogImport.inspect(file.inputStream(), importAccount) { !job.isActive }
            }
            pendingSummary = summary
            incoming = summary.dialogs
            prompt = if (incoming.isNotEmpty()) "import" else ""
            if (incoming.isEmpty()) "没有识别到视频" else "选择要加入的对话"
        }
    }

    fun import(dialogIds: Set<String>) {
        val file = pendingSource
        val summary = pendingSummary
        val account = importAccount
        val items = botItems
        prompt = ""
        if (indexJob != null) return
        indexJob = scope.launch {
            try {
                val count = withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    if (file == null) library.ingest(items.filter { it.video.dialogId in dialogIds })
                    else CatalogImport.index(library, file.inputStream(), account, requireNotNull(summary),
                        dialogIds, 0, cancelled = { !job.isActive }) {
                        status = "索引 " + it.scanned + " / " + it.total
                    }
                }
                status = "本次更新 " + count + " 条"
            } catch (_: CancellationException) {
                status = "索引已暂停，重新选择相同目录可继续"
            } catch (_: Exception) {
                status = "导入中断，可重新选择目录"
            } finally {
                incoming = emptyList()
                botItems = emptyList()
                pendingSource = null
                pendingSummary = null
                indexJob = null
                if (playerIndex < 0) load(Browse())
            }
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
                Action.LATER -> old.copy(later = value)
                Action.TAGS -> old.copy(tags = text)
                else -> old
            }
        }
        if (action == Action.WATCH || action == Action.RESET || action == Action.DISLIKE) refreshDialogs()
        reconcileWall()
        if (index >= 0 && playerIndex == index && action == Action.DISLIKE) advance(1)
    }

    fun favorites(targets: Collection<Card> = emptyList()) {
        saving = targets.distinctBy { it.groupId }
        overview = library.favorites()
        prompt = "lists"
    }

    fun saveMemberships(targets: List<Card>, edits: Map<String, Boolean>) {
        val states = library.changeLists(targets.map { it.video.fileId }, edits)
        overview = library.favorites()
        for (i in cards.indices) {
            val updated = states[cards[i].groupId] ?: continue
            cards[i] = cards[i].copy(listIds = updated)
        }
        chosen.clear()
        saving = emptyList()
        prompt = ""
        reconcileWall()
        synchronize()
    }

    private fun reconcileWall() {
        if (playerIndex >= 0) return
        val removed = cards.filterNot(filter::matchesState).toSet()
        if (removed.isNotEmpty()) {
            cards.removeAll(removed)
            if (cards.size < 24) load(append = true)
        }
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
        reconcileWall()
    }
}
