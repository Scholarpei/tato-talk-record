package tato

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import coil.Coil
import coil.request.ImageRequest
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

data class ImportPreview(
    val dialogs: List<Dialog>,
    val uri: Uri? = null,
    val scope: String = "",
    val summary: SourceSummary? = null,
    val items: List<Item> = emptyList()
)

data class Notice(val text: String, val undo: (() -> Unit)? = null)

class LibraryViewModel(application: Application) : AndroidViewModel(application) {
    val app = application as RecordApp
    val library get() = app.library
    // The loopback bridge is only needed once a download starts; do not open its
    // server socket during every ViewModel construction.
    internal val downloads by lazy { VideoDownloads(app, { app.bridge }, viewModelScope, ::notice) }
    private fun importSize(uri: Uri): Long = runCatching {
        app.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0).coerceAtLeast(0L) else -1L
        } ?: -1L
    }.getOrDefault(-1L)
    val cards = mutableStateListOf<Card>()
    var query by mutableStateOf(Browse())
        private set
    var dialogs by mutableStateOf<List<Dialog>>(emptyList())
    var groups by mutableStateOf<List<Folder>>(emptyList())
    var favorites by mutableStateOf(FavoriteOverview())
    var saving by mutableStateOf<List<Card>?>(null)
    var manageLists by mutableStateOf(false)
    var savingTags by mutableStateOf(false)
        private set
    var tagRevision by mutableIntStateOf(0)
        private set
    var preview by mutableStateOf<ImportPreview?>(null)
    var incoming by mutableStateOf<Incoming?>(null)
    var indexing by mutableStateOf<IndexStatus?>(null)
    var busy by mutableStateOf("")
    var loading by mutableStateOf(true)
    var loaded by mutableStateOf(false)
    var zone by mutableStateOf(ZoneId.systemDefault())
        private set
    var newVideos by mutableStateOf(false)
        private set
    var catalogVersion by mutableIntStateOf(0)
        private set
    var mode by mutableStateOf(ViewMode.SMART)
    var columns by mutableIntStateOf(3)
    var seconds by mutableIntStateOf(5)
    var previewNetwork by mutableStateOf("wifi")
    var speed by mutableFloatStateOf(1f)
    var seekSpan by mutableIntStateOf(SEEK_SPAN_DEFAULT)
    var longPressSpeed by mutableStateOf("auto")
    var playOrder by mutableStateOf(PlayRepeat.PAUSE)
    var diagnostics by mutableStateOf(false)
    var slideFullscreen by mutableStateOf(true)
    var previewSize by mutableStateOf(PreviewSize.MEDIUM)
    var dynamicPreviewCount by mutableIntStateOf(3)
    var botAccount by mutableStateOf("")
    var paired by mutableStateOf(false)
    var status by mutableStateOf("")
    var playback by mutableStateOf<QueueState?>(null)
    var refreshId by mutableIntStateOf(0)
    var anchor by mutableStateOf<PageKey?>(null)
    var wallReady by mutableStateOf(false)
    val dedup by lazy { DedupController(viewModelScope, this) }
    val tatoAuthorized: Boolean get() = app.tatoAuthorized()
    private var refreshDetails: Job? = null
    private var dialogCounts: Job? = null
    val notices = Channel<Notice>(Channel.UNLIMITED)
    val messages = notices.receiveAsFlow()
    private var boundary: PageKey? = null
    private var task: Job? = null
    private var importing: Job? = null
    // Keep the latest wall anchor in memory so a tab switch can restore it
    // immediately while the durable preference write finishes in the background.
    private var rememberedQuery: Browse? = null
    private var rememberedAnchor: PageKey? = null
    private var visibleRows = emptyList<String>()
    private var lastPlayedCard: Card? = null
    private val retainedRows = mutableSetOf<String>()
    private var posterPrefetch: Job? = null
    private var posterPrefetchFrom = -1
    private val posterPrefetchSlots = Semaphore(2)
    private val prefetchedPosters = object : LinkedHashMap<String, Boolean>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>) = size > 256
    }

    init {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                if (library.setting("tatoSource") == "1") {
                    runCatching { app.tatoMedia.ensureAccount() }.onFailure {
                        notice("目录已保留，联网后打开 Tato 来源核实账号")
                    }
                }
                library.setting("columns")?.toIntOrNull()?.let { columns = it.coerceIn(2, 4) }
                library.setting("seconds")?.toIntOrNull()?.let { seconds = it.coerceIn(1, 300) }
                library.setting("speed")?.toFloatOrNull()?.let { saved ->
                    speed = PLAY_SPEEDS.minByOrNull { option -> kotlin.math.abs(option - saved) } ?: 1f
                }
                library.setting("seekSpan")?.toIntOrNull()?.let { saved ->
                    seekSpan = if (saved == SEEK_SPAN_WHOLE) SEEK_SPAN_WHOLE else saved.coerceIn(10, 600)
                }
                longPressSpeed = library.setting("longPressSpeed")?.takeIf { it in LONG_PRESS_SPEEDS.keys } ?: "auto"
                playOrder = PlayRepeat.from(library.setting("repeat"))
                diagnostics = library.setting("diagnostics") == "1"
                slideFullscreen = library.setting("slideFullscreen") != "0"
                previewSize = PreviewSize.from(library.setting("previewSize"))
                dynamicPreviewCount = library.setting("dynamicPreviewCount")?.toIntOrNull()?.coerceIn(1, 6) ?: 3
                mode = when (library.setting("preview")) {
                    "MOTION" -> ViewMode.MOTION
                    "OFF" -> ViewMode.OFF
                    else -> ViewMode.SMART
                }
                previewNetwork = library.setting("network") ?: "wifi"
                botAccount = library.setting("bot").orEmpty()
                paired = runCatching { app.pairing() != null }.getOrDefault(false)
                app.enqueueSync()
            }
            val saved = withContext(Dispatchers.IO) { library.lastView() }
            reload(saved.inZone(zone), restore = true)
        }
    }

    fun notice(text: String, undo: (() -> Unit)? = null) {
        notices.trySend(Notice(text, undo))
    }

    fun refreshDialogs() {
        dialogCounts?.cancel()
        dialogCounts = viewModelScope.launch {
            dialogs = try {
                withContext(Dispatchers.IO) { library.dialogs() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                TatoDiagnostics.error("library.dialogs", "dialog counts failed", failure)
                emptyList()
            }
        }
    }

    fun save(key: String, value: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                library.set(key, value)
            } catch (failure: Exception) {
                TatoDiagnostics.error("library.settings", "setting write failed key=$key", failure)
            }
        }
    }

    fun changeColumns(count: Int) {
        columns = count.coerceIn(2, 4)
        save("columns", columns.toString())
    }

    fun switchMode(next: ViewMode) {
        mode = next
        save("preview", next.name)
    }

    fun cancelPosterPrefetch() {
        posterPrefetch?.cancel()
        posterPrefetch = null
    }

    fun resumePosterPrefetch() {
        if (posterPrefetchFrom >= 0) prefetchPosters(posterPrefetchFrom)
    }

    private fun onlinePreview() = previewNetwork == "all" || (previewNetwork == "wifi" && !app.metered)

    fun posterWindow(from: Int): List<Card> {
        if (from !in cards.indices) return emptyList()
        return cards.subList(from, minOf(cards.size, from + maxOf(12, columns * 6))).toList()
    }

    fun prefetchPosters(from: Int) {
        posterPrefetchFrom = from
        posterPrefetch?.cancel()
        if (playback != null || from < 0) return
        val online = onlinePreview()
        val window = posterWindow(from)
        if (window.isEmpty()) return
        posterPrefetch = viewModelScope.launch {
            for (card in window) {
                val video = card.video
                if (!card.playable || video.thumbId.isBlank()) continue
                if (prefetchedPosters[video.rowId] == true) continue
                prefetchedPosters[video.rowId] = true
                posterPrefetchSlots.withPermit {
                    if (playback != null || !isActive) return@withPermit
                    val address = try {
                        withContext(Dispatchers.IO) {
                            if (online) app.media.address(video, true)
                            else app.tatoMedia.cachedPoster(video)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (address != null) {
                        try {
                            Coil.imageLoader(app).execute(
                                ImageRequest.Builder(app).data(address).build()
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
    }

    fun rememberPosition(first: Int) {
        if (!wallReady || loading || query.filter in setOf(Filter.HISTORY, Filter.RESUME, Filter.FAVORITE, Filter.LATER)) return
        val visible = cards.getOrNull(first) ?: return
        val view = query
        val marker = if (first > 0 || anchor != null) PageKey(visible.video.sent, visible.video.rowId) else null
        rememberedQuery = view
        rememberedAnchor = marker
        viewModelScope.launch(Dispatchers.IO) { library.rememberView(view, marker) }
    }

    fun visibleWallRows(rows: List<String>) {
        visibleRows = rows
    }

    fun playingWallCard(card: Card) {
        lastPlayedCard = card
    }

    fun observeMedia(video: Video, width: Int, height: Int, duration: Long) {
        if (width <= 0 || height <= 0) return
        viewModelScope.launch {
            val updated = withContext(Dispatchers.IO) {
                runCatching { library.observeMedia(video, width, height, duration) }
                    .onFailure { TatoDiagnostics.error("library.media", "media metadata update failed", it) }
                    .getOrNull()
            } ?: return@launch
            TatoDiagnostics.info(
                "library.media",
                "observed file=${video.fileId.take(8)} size=${updated.width}x${updated.height}"
            )
            for (index in cards.indices) {
                val card = cards[index]
                if (card.video.rowId == updated.rowId && card.video != updated) {
                    cards[index] = card.copy(video = updated)
                }
            }
            lastPlayedCard?.takeIf { it.video.rowId == updated.rowId }?.let {
                lastPlayedCard = it.copy(video = updated)
            }
            playback?.review?.takeIf { it.video.rowId == updated.rowId }?.let { review ->
                playback = playback?.copy(review = review.copy(video = updated))
            }
        }
    }

    // The current wall owns its representative rows. The library still owns
    // membership, source counts and shared state, including after a split.
    private fun mergePreferences(): List<Card> {
        val rows = cards.associateBy { it.video.rowId }
        // A progress event can remove the played row from Fresh just before
        // the player's fingerprint arrives. Keep that original row available.
        val played = lastPlayedCard?.let { old ->
            val id = old.video.rowId
            when {
                id in visibleRows -> rows[id] ?: old
                id !in rows -> old
                else -> null
            }
        }
        return (listOfNotNull(played) + visibleRows.mapNotNull(rows::get) +
            retainedRows.mapNotNull(rows::get)).distinctBy { it.video.rowId }
    }

    fun reload(request: Browse = query, resetPosition: Boolean = false, restore: Boolean = false,
               regroup: Boolean = false) {
        val next = when (request.filter) {
            Filter.ALL, Filter.SEEN, Filter.FRESH -> request.copy(byDialog = true)
            else -> request
        }
        val windowStart = anchor
        val windowSize = if (regroup) maxOf(80, cards.size) else 80
        val preferred = if (regroup && next.filter in setOf(Filter.ALL, Filter.SEEN, Filter.FRESH)) {
            mergePreferences()
        } else emptyList()
        val previous = retainedRows.toSet()
        if (!regroup) {
            retainedRows.clear()
            lastPlayedCard = null
        }
        newVideos = false
        task?.cancel()
        refreshDetails?.cancel()
        wallReady = false
        query = next
        boundary = null
        loading = true
        task = viewModelScope.launch {
            try {
                val (page, marker, retained) = withContext(Dispatchers.IO) {
                    val marker = if (regroup) windowStart else if (restore && rememberedQuery == next) {
                        rememberedAnchor
                    } else if (restore) {
                        library.savedAnchor(next)
                    } else null
                    // Include the anchor itself and resume in the existing ordering.
                    val before = marker?.inclusiveBoundary(next.oldest)
                    var partial = library.page(next, before, windowSize)
                    while (partial.next != null && partial.items.size < windowSize) {
                        val more = library.page(next, partial.next, windowSize - partial.items.size)
                        partial = CardPage(partial.items + more.items, more.next)
                    }
                    val keep = preferred.mapNotNull { old ->
                        val current = library.card(old.video.rowId) ?: return@mapNotNull null
                        current.takeIf { it.sources > old.sources ||
                            (old.video.rowId in previous && it.sources == old.sources) }
                    }.distinctBy(next::cardKey)
                    if (keep.isNotEmpty()) {
                        val keys = keep.mapTo(hashSetOf(), next::cardKey)
                        val rows = partial.items.filterNot { next.cardKey(it) in keys } + keep
                        val order = compareBy<Card>({ it.video.sent }, { it.video.rowId })
                        partial = partial.copy(items = rows.sortedWith(if (next.oldest) order else order.reversed()))
                    }
                    if (marker != null && partial.items.isEmpty()) Triple(library.page(next), null, keep)
                    else Triple(partial, marker, keep)
                }
                retainedRows.clear()
                retained.mapTo(retainedRows) { it.video.rowId }
                if (next.watchFilter == Filter.FRESH && retained.any { it.watched && it.video.rowId !in previous }) {
                    notice("已合并到当前位置，刷新后可在「已看」中找到")
                }
                anchor = marker
                cards.clear()
                cards.addAll(page.items)
                boundary = page.next
                loaded = true
                if (resetPosition || restore) refreshId++
                loading = false
                wallReady = true
                refreshDialogs()
                refreshDetails = viewModelScope.launch {
                    try {
                        val extra = withContext(Dispatchers.IO) { library.folders() to library.favorites() }
                        groups = extra.first
                        favorites = extra.second
                        if (query.listId.isNotBlank() && favorites.lists.none { it.id == query.listId }) {
                            reload(query.copy(listId = ""), true)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        TatoDiagnostics.error("library.details", "folder and favorite load failed", failure)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                TatoDiagnostics.error("library.reload", "wall reload failed", failure)
                notice("视频库读取失败，请重试")
            } finally {
                if (isActive && task == coroutineContext[Job]) loading = false
            }
        }
    }

    fun more() {
        if (loading) return
        val key = boundary ?: return
        loading = true
        task = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { library.page(query, key) }
                val existing = cards.mapTo(hashSetOf(), query::cardKey)
                cards.addAll(result.items.filter { query.cardKey(it) !in existing })
                boundary = result.next
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                TatoDiagnostics.error("library.more", "wall page failed", failure)
                notice("视频库读取失败，请重试")
            } finally {
                if (isActive) loading = false
            }
        }
    }

    fun leavePlayer() {
        val played = lastPlayedCard?.video ?: playback?.review?.video
        playback = null
        reconcileWall()
        warmPoster(played)
    }

    private fun warmPoster(video: Video?) {
        if (video == null || !video.account.isTatoAccount || video.unavailable) return
        viewModelScope.launch {
            val frame = withContext(Dispatchers.IO) {
                runCatching { app.tatoMedia.highQualityPoster(video, priority = true) }
                    .onFailure { TatoDiagnostics.error("preview", "played poster failed", it) }
                    .getOrNull()
            } ?: return@launch
            observeMedia(video, frame.width, frame.height, frame.duration)
        }
    }

    fun review(video: Video) {
        viewModelScope.launch {
            val target = try {
                withContext(Dispatchers.IO) { library.card(video.rowId) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                TatoDiagnostics.error("library.review", "card lookup failed", failure)
                null
            }
            if (target != null) playback = QueueState(0, false, target)
            else notice("该附件已被替换，可在历史中核对")
        }
    }

    private fun reconcileWall() {
        if (playback != null || !wallReady) return
        val removed = cards.filterNot { query.matchesState(it) ||
            (query.watchFilter == Filter.FRESH && it.video.rowId in retainedRows && !it.disliked &&
                query.matchesState(it.copy(watched = false))) }.toSet()
        if (removed.isNotEmpty()) {
            cards.removeAll(removed)
            if (cards.size < 24) more()
        }
    }

    fun catalogChanged() {
        catalogVersion++
        if (playback == null && cards.isEmpty()) reload()
        else {
            newVideos = true
            refreshDialogs()
        }
    }

    fun updateZone() {
        val current = ZoneId.systemDefault()
        if (current == zone) return
        zone = current
        if (loaded && query.dateRange() != null && playback == null) reload(query.inZone(zone), true)
    }

    fun date(day: LocalDate?, end: LocalDate? = day) {
        val span = day?.let { TimeRange.days(it, end ?: it, zone) }
        reload(query.copy(since = span?.start ?: 0L, until = span?.end ?: Long.MAX_VALUE,
            dateZone = if (span == null) "" else zone.id), true)
    }

    fun share(intent: Intent) {
        launchTask("正在检查分享") {
            val data = withContext(Dispatchers.IO) { receive(app, intent) }
            if (data == null || (data.json == null && data.items.isEmpty())) notice("请选择视频、目录或 Tato 原消息链接")
            else incoming = data
        }
    }

    fun inspect(uri: Uri, scope: String) {
        launchTask("正在读取目录") {
            val account = "import:" + scope.trim().ifBlank { "personal" }
            val summary = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                if (importSize(uri) > MAX_IMPORT_BYTES) throw IOException("目录文件超过 64 MB")
                val input = app.contentResolver.openInputStream(uri) ?: throw IOException()
                CatalogImport.inspect(input, account) { !job.isActive }
            }
            if (summary.dialogs.isEmpty()) notice("文件中没有识别到视频记录")
            else preview = ImportPreview(summary.dialogs, uri, account, summary)
        }
    }

    fun addItems(items: List<Item>) {
        launchTask("正在保存") {
            val added = withContext(Dispatchers.IO) {
                library.ingest(items).also { app.enqueueSync() }
            }
            notice("已更新 " + added + " 个视频")
            reload(Browse(), true)
        }
    }

    fun importDialogs(source: ImportPreview, selected: Set<String>, since: Long) {
        preview = null
        if (indexing != null) return
        indexing = IndexStatus(0, source.summary?.report?.videos ?: source.items.size, 0)
        importing = viewModelScope.launch {
            try {
                val added = withContext(Dispatchers.IO) {
                    val context = currentCoroutineContext()
                    if (source.uri == null || source.summary == null) {
                        library.ingest(source.items.filter { it.video.dialogId in selected && it.video.sent >= since })
                    } else {
                        if (importSize(source.uri) > MAX_IMPORT_BYTES) throw IOException("目录文件超过 64 MB")
                        val input = app.contentResolver.openInputStream(source.uri) ?: throw IOException()
                        var firstPage = true
                        CatalogImport.index(library, input, source.scope, source.summary, selected, since,
                            cancelled = { !context.isActive }) { status ->
                            indexing = status
                            if (firstPage && status.updated > 0) {
                                firstPage = false
                                viewModelScope.launch { if (playback == null) reload() }
                            }
                        }
                    }
                }
                notice("本次更新 " + added + " 个视频")
            } catch (cancelled: CancellationException) {
                notice("索引已暂停，重新选择同一目录和范围可继续")
                throw cancelled
            } catch (failure: Exception) {
                TatoDiagnostics.error("library.import", "catalog import failed", failure)
                notice("导入中断，已完成的部分已保存，可重新选择目录")
            } finally {
                indexing = null
                app.enqueueSync()
                if (playback == null) reload()
            }
        }
    }

    fun bot(token: String? = null) {
        launchTask("正在读取机器人可见的新消息") {
            val batch = withContext(Dispatchers.IO) {
                val access = token ?: app.secrets.read(botAccount) ?: throw IOException()
                val bot = TatoBot(access.trim())
                val identity = bot.identity()
                if (token != null) {
                    app.secrets.save(identity.account, access.trim())
                    if (botAccount.isNotBlank() && botAccount != identity.account) app.secrets.save(botAccount, null)
                    library.set("bot", identity.account)
                    botAccount = identity.account
                }
                bot.updates(identity.account)
            }
            val stats = batch.items.groupBy { it.video.dialogId }.map { (id, rows) ->
                Dialog(id, rows.first().video.chatName, rows.size, 0,
                    latest = rows.maxOf { it.video.sent })
            }
            if (stats.isEmpty()) notice("本次没有机器人可见的视频")
            else preview = ImportPreview(stats, items = batch.items)
        }
    }

    fun forgetBot() = launchTask("正在断开") {
        withContext(Dispatchers.IO) {
            app.secrets.save(botAccount, null)
            library.set("bot", "")
            app.media.forgetAddresses()
            app.media.cache.clear()
            app.previewDir.listFiles()?.forEach { it.delete() }
        }
        botAccount = ""
        notice("已断开机器人")
    }

    fun sync(base: String = "", code: String = "", key: String = "", backup: Boolean = false,
             reconcile: Boolean = false, downloadOnly: Boolean = false, replacement: Replacement? = null) {
        launchTask(if (backup) "正在提交备份" else "正在同步") {
            val result = withContext(Dispatchers.IO) {
                val credentials = if (base.isNotBlank()) {
                    SyncClient.pair(library, base.trim(), code.trim(), key.trim(), android.os.Build.MODEL).also {
                        library.set("linked", "1")
                        app.connect(it)
                        paired = true
                    }
                } else app.pairing() ?: error("请先配对")
                val client = SyncClient(library, credentials)
                if (backup) {
                    client.backup()
                    "备份请求已提交"
                } else if (replacement != null) {
                    val version = client.replace(replacement, app::connect)
                    library.set("syncError", "")
                    replacement.target.label + "完成 · 版本 " + version
                } else if (client.needsReconciliation() && !reconcile) {
                    "检测到服务器恢复，请进入数据与同步核对"
                } else {
                    val version = when {
                        reconcile -> client.reconcile()
                        downloadOnly -> client.download()
                        else -> client.sync()
                    }
                    library.set("lastSync", System.currentTimeMillis().toString())
                    library.set("syncError", "")
                    if (downloadOnly) "已拉取至版本 $version · 待上传 " + library.backlog() else "已同步至版本 $version"
                }
            }
            status = result
            notice(result)
            reload()
        }
    }

    fun group(title: String, members: Set<String>, existing: Folder? = null) {
        val folder = Folder(existing?.id ?: UUID.randomUUID().toString(), title.trim(), members, members.isEmpty())
        launchTask("正在保存分组") {
            groups = withContext(Dispatchers.IO) {
                library.saveFolder(folder)
                app.enqueueSync()
                library.folders()
            }
        }
    }

    fun act(items: Collection<Card>, action: Action, value: Boolean = true, text: String = "",
            onFailure: () -> Unit = {}, onDone: () -> Unit = {}) {
        val ids = items.mapTo(hashSetOf()) { it.groupId }
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    val origins = items.associate { it.video.fileId to it.video.rowId }
                    library.act(origins.keys, action, value, text, origins).also { app.enqueueSync() }
                }
            } catch (failure: Exception) {
                TatoDiagnostics.error("library.action", "state action failed action=$action", failure)
                notice("未能保存，请重试")
                onFailure()
                return@launch
            }
            fun transform(c: Card): Card = when (action) {
                Action.WATCH -> c.copy(watched = true)
                Action.RESET -> c.copy(watched = false, disliked = false, position = 0, completed = false)
                Action.DISLIKE -> c.copy(watched = true, disliked = true)
                Action.LATER -> c.copy(later = value)
                Action.TAGS -> c.copy(tags = text)
                else -> c
            }
            for (i in cards.indices) if (cards[i].groupId in ids) cards[i] = transform(cards[i])
            playback?.review?.takeIf { it.groupId in ids }?.let {
                playback = playback?.copy(review = transform(it))
            }
            if (action == Action.WATCH || action == Action.RESET || action == Action.DISLIKE) {
                if (lastPlayedCard?.groupId in ids) lastPlayedCard = null
                for (card in cards) if (card.groupId in ids) retainedRows.remove(card.video.rowId)
                refreshDialogs()
            }
            reconcileWall()
            onDone()
            if (action == Action.DISLIKE) notice("已标记看过并跳过") {
                viewModelScope.launch {
                    withContext(Dispatchers.IO) { library.undoDislike(result); app.enqueueSync() }
                    if (playback == null) reload() else {
                        playback?.review?.let { active ->
                            val original = items.firstOrNull { it.groupId == active.groupId }
                            if (original != null) playback = playback?.copy(review = original)
                        }
                        for (i in cards.indices) {
                            val original = items.firstOrNull { it.groupId == cards[i].groupId } ?: continue
                            cards[i] = cards[i].copy(watched = original.watched, disliked = original.disliked)
                        }
                        refreshDialogs()
                    }
                }
            }
        }
    }

    private fun saveTags(work: suspend () -> Unit) {
        if (savingTags) return
        savingTags = true
        viewModelScope.launch {
            try {
                work()
                tagRevision++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IllegalArgumentException) {
                notice(failure.message ?: "请检查标签名称")
            } catch (failure: Exception) {
                TatoDiagnostics.error("tags", "save failed", failure)
                notice("标签未能保存，请重试")
            } finally {
                savingTags = false
            }
        }
    }

    fun manageTag(old: String?, name: String?, done: () -> Unit) = saveTags {
        val next = name?.trim()
        val count = withContext(Dispatchers.IO) {
            library.manageTag(old, next).also { if (it > 0) app.enqueueSync() }
        }
        if (old != null && query.tag.trim() == old) {
            reload(query.copy(tag = next.orEmpty()), resetPosition = true)
        } else if (old != null && count > 0) {
            for (index in cards.indices) {
                val card = cards[index]
                val tags = card.tags.replaceTag(old, next)
                if (tags != card.tags) cards[index] = card.copy(tags = tags)
            }
        }
        TatoDiagnostics.info("tags", "manage create=${old == null} remove=${next == null} groups=$count")
        done()
    }

    fun changeTags(selected: List<Card>, text: String, add: Boolean, done: () -> Unit) = saveTags {
        val states = withContext(Dispatchers.IO) {
            val origins = selected.associate { it.video.fileId to it.video.rowId }
            library.changeTags(origins, text, add).also { app.enqueueSync() }
        }
        for (index in cards.indices) {
            val card = cards[index]
            states[card.groupId]?.let { cards[index] = card.copy(tags = it) }
        }
        reconcileWall()
        TatoDiagnostics.info("tags", "batch add=$add rows=${selected.size} groups=${states.size}")
        notice("已处理 ${states.size} 个内容")
        done()
    }

    fun progress(event: Event) {
        viewModelScope.launch {
            val (watched, encoding, resume) = withContext(Dispatchers.IO) {
                library.record(event)
                app.enqueueSync()
                Triple(library.watched(event.file), library.encodingOf(event.file), library.playhead(event.file))
            }
            val groupId = cards.find { it.encodingId == encoding }?.groupId
                ?: withContext(Dispatchers.IO) { library.contentOf(event.file) }
            if (cards.none { it.groupId == groupId && it.watched == watched }) refreshDialogs()
            for (i in cards.indices) {
                val card = cards[i]
                if (card.encodingId == encoding) {
                    cards[i] = card.copy(watched = watched, position = resume.first, completed = resume.second)
                } else if (card.groupId == groupId) cards[i] = card.copy(watched = watched)
            }
            reconcileWall()
        }
    }

    fun bookmark(card: Card) {
        if (card.favorite) saving = listOf(card)
        else updateLists(listOf(card), mapOf(DEFAULT_LIST to true))
    }

    fun updateLists(selected: List<Card>, edits: Map<String, Boolean>) {
        if (edits.isEmpty()) {
            saving = null
            return
        }
        val targets = selected.distinctBy { it.groupId }
        viewModelScope.launch {
            try {
                val (states, overview) = withContext(Dispatchers.IO) {
                    val origins = targets.associate { it.video.fileId to it.video.rowId }
                    val states = library.changeLists(origins.keys, edits, origins)
                    app.enqueueSync()
                    states to library.favorites()
                }
                for (index in cards.indices) {
                    val old = cards[index]
                    val saved = states[old.groupId] ?: continue
                    cards[index] = old.copy(listIds = saved)
                }
                playback?.review?.let { old ->
                    states[old.groupId]?.let { playback = playback?.copy(review = old.copy(listIds = it)) }
                }
                favorites = overview
                saving = null
                reconcileWall()
                notice(when {
                    states.values.all { it.isEmpty() } -> "已取消收藏"
                    edits == mapOf(DEFAULT_LIST to true) -> "已加入默认收藏"
                    else -> "收藏夹已更新"
                })
            } catch (failure: IllegalArgumentException) {
                TatoDiagnostics.error("library.favorites", "favorite selection changed", failure)
                notice("收藏夹已更改，请重新选择")
                saving = null
                if (playback == null) reload()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                TatoDiagnostics.error("library.favorites", "favorite update failed", failure)
                saving = null
                notice("收藏保存失败，请重试")
            }
        }
    }

    suspend fun comparePosterSamples(videos: List<Video>) {
        if (playback != null || videos.isEmpty()) return
        if (dedup.blocksWall) return
        try {
            withContext(Dispatchers.IO) {
                val checked = mutableSetOf<String>()
                for (visible in videos.distinctBy { it.fileId }) {
                    ensureActive()
                    if (playback != null) break
                    if (dedup.blocksWall) break
                    for (target in library.sampleTargets(visible)) {
                        ensureActive()
                        if (playback != null) break
                        if (dedup.blocksWall) break
                        // Background dedup sampling reads five scattered video blocks per file and
                        // competes with thumbnails and visible covers. Yield while wall covers are
                        // actively queued so scrolling and cover loading stay responsive.
                        while (playback == null && app.previewQueue.queuedCount > 0 && currentCoroutineContext().isActive) {
                            kotlinx.coroutines.delay(400)
                        }
                        if (playback != null) break
                        if (dedup.blocksWall) break
                        if (!checked.add(target.fileId)) continue
                        val fetch = onlinePreview()
                        val id = target.fileId.take(8)
                        TatoDiagnostics.info("identity", "poster start file=$id size=${target.size} online=$fetch")
                        val proofs = try {
                            app.media.sample(target, fetch) {
                                isActive && playback == null && (!fetch || onlinePreview())
                            }
                        } catch (failure: IOException) {
                            TatoDiagnostics.info("identity", "poster interrupted file=$id error=${failure.javaClass.simpleName}")
                            continue
                        }
                        if (proofs.isEmpty()) {
                            TatoDiagnostics.info("identity", "poster incomplete file=$id active=$isActive playing=${playback != null}")
                            continue
                        }
                        // A completed proof survives scrolling or a playback interrupt on its peer.
                        val changed = library.storeFingerprints(proofs)
                        TatoDiagnostics.info("identity", "poster proof file=$id ${proofs.first().type}@${proofs.first().coverage} " +
                            "regrouped=$changed watched=${library.watched(target.fileId)}")
                        app.enqueueSync()
                        if (changed) {
                            viewModelScope.launch {
                                while (playback != null) delay(500)
                                reload(regroup = true)
                            }
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            TatoDiagnostics.error("identity", "poster sampling failed", failure)
        }
    }

    private val pendingProofs = linkedMapOf<String, Video>()
    private val hashedFiles = mutableSetOf<String>()
    private var fingerprintJob: Job? = null

    fun fingerprint(video: Video) {
        if (video.fileId in hashedFiles) return
        pendingProofs[video.fileId] = video
        if (fingerprintJob?.isActive == true) return
        fingerprintJob = viewModelScope.launch {
            var merged = false
            try {
            while (pendingProofs.isNotEmpty()) {
                // Neither the current clip nor a seek competes for the disk lock.
                if (playback != null) {
                    delay(500)
                    continue
                }
                val (file, target) = pendingProofs.entries.first()
                val alreadyHashed = withContext(Dispatchers.IO) { library.hasSha(file) }
                if (file in hashedFiles || alreadyHashed) {
                    pendingProofs.remove(file)
                    if (alreadyHashed) hashedFiles.add(file)
                    continue
                }
                val job = currentCoroutineContext()
                val proofs = withContext(Dispatchers.IO) {
                    val spans = app.media.cache.cachedSpans(target)
                    TatoDiagnostics.info("identity",
                        "fingerprint file=${file.take(8)} cache=${spans.joinToString("|") { "${it.start}+${it.end - it.start}" }}")
                    app.media.cache.fingerprints(target) { playback == null && job.isActive }
                }
                if (playback != null) continue
                pendingProofs.remove(file)
                if (proofs.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        val regrouped = library.storeFingerprints(proofs)
                        TatoDiagnostics.info("identity",
                            "proof file=${file.take(8)} ${proofs.joinToString { it.type + "@" + it.coverage }} " +
                                "regrouped=$regrouped")
                        if (regrouped) merged = true
                        app.enqueueSync()
                    }
                    if (proofs.any { it.type == "sha256" }) hashedFiles.add(file)
                }
            }
                if (merged && playback == null) reload(regroup = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                TatoDiagnostics.error("identity", "fingerprint job failed", failure)
            }
        }
    }

    fun launchTask(title: String, work: suspend () -> Unit) {
        if (indexing != null) {
            notice("目录正在更新，可在视频库暂停后再试")
            return
        }
        if (busy.isNotEmpty()) return
        busy = title
        importing = viewModelScope.launch {
            try {
                work()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                TatoDiagnostics.error("library.task", "task failed title=$title", failure)
                notice(when (failure) {
                    is BotFailure -> failure.message.orEmpty()
                    is SecurityException -> "读取权限已过期，请重新选择来源"
                    is IOException -> "连接或读取失败，请检查来源和授权"
                    else -> "操作未完成，请检查文件格式、设备配对和密钥"
                })
            } finally {
                busy = ""
            }
        }
    }

    fun cancelTask() {
        importing?.cancel()
        reload()
    }
}

data class QueueState(val index: Int, val continuous: Boolean, val review: Card? = null)

enum class PlayRepeat(val label: String, val hint: String) {
    PAUSE("播完暂停", "自然结束后停在当前片"),
    ORDER("顺序播放", "结束后播放下一条，最后一条停在末尾"),
    SINGLE("单条循环", "结束后从头播放当前片"),
    LOOP("列表循环", "到最后一条后回到第一条");

    val advances: Boolean get() = this == ORDER || this == LOOP

    companion object {
        fun from(name: String?) = entries.firstOrNull { it.name == name } ?: PAUSE
    }
}

val PLAY_SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f)
const val SEEK_SPAN_DEFAULT = 90
const val SEEK_SPAN_WHOLE = 0
private const val MAX_IMPORT_BYTES = 64L * 1024 * 1024
// "auto" doubles the current speed; the other keys are fixed multipliers.
val LONG_PRESS_SPEEDS = linkedMapOf("auto" to "跟随当前 ×2", "1.5" to "1.5×", "2" to "2.0×", "3" to "3.0×")
