package tato

import android.app.Application
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class TatoDialog(
    val peerType: String,
    val peerId: Long,
    val title: String,
    val topMessage: Long,
    val unread: Int,
    val avatarKey: String,
    val account: String = "tato",
    val username: String = ""
) {
    val key: String get() = if (account == "tato") "$peerType:$peerId" else "$account:$peerType:$peerId"
    val dialogId: String by lazy { digest(account, "${peerType}_$peerId") }
    val typeLabel: String
        get() = when (peerType) {
            "channel" -> "频道或超级群"
            "chat" -> "群聊"
            "user" -> "私聊"
            else -> peerType
        }
}

object TatoAvatarCache {
    private const val PREFS = "tato-avatar-index-v1"

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun directory(context: Context) =
        File(context.cacheDir, "tato-avatars").also { it.mkdirs() }

    fun upgrade(context: Context, account: String) {
        val prefs = preferences(context)
        val editor = prefs.edit()
        for ((_, raw) in prefs.all) {
            val fields = (raw as? String)?.split('|') ?: continue
            if (fields.size != 3 || fields.last().isBlank()) continue
            val key = digest(account, fields[0] + "_" + fields[1])
            if (!prefs.contains(key)) editor.putString(key, "$account|$raw")
            val from = File(directory(context), fields.last() + ".img")
            val to = File(directory(context), digest(account, fields.last()) + ".img")
            if (from.isFile && !to.exists()) runCatching { from.copyTo(to) }
        }
        check(editor.commit())
    }

    fun remember(context: Context, dialog: TatoDialog) {
        val dialogId = dialog.dialogId
        val value = listOf(dialog.account, dialog.peerType, dialog.peerId.toString(), dialog.avatarKey)
            .joinToString("|")
        preferences(context).edit().putString(dialogId, value).apply()
    }

    private fun descriptor(context: Context, dialogId: String): List<String>? {
        val value = preferences(context).getString(dialogId, null) ?: return null
        val parts = value.split('|', limit = 4)
        if (parts.size == 3 && parts[2].isNotBlank()) return listOf("tato") + parts
        if (parts.size != 4 || parts[3].isBlank()) return null
        return parts
    }

    fun cached(context: Context, dialogId: String): File? {
        val parts = descriptor(context, dialogId) ?: return null
        // avatar_key comes from the server. Never use it as a path component.
        val key = digest(parts[0], parts[3])
        return File(directory(context), "$key.img").takeIf { it.length() > 0L }
    }

    suspend fun ensure(context: Context, dialogId: String): File? = withContext(Dispatchers.IO) {
        cached(context, dialogId)?.let { return@withContext it }
        val parts = descriptor(context, dialogId) ?: return@withContext null
        val peerId = parts[2].toLongOrNull() ?: return@withContext null
        val app = context.applicationContext as RecordApp
        val account = runCatching { app.tatoMedia.ensureAccount() }.getOrNull()
            ?: return@withContext null
        if (parts[0] != account) return@withContext null
        val output = File(directory(context), digest(parts[0], parts[3]) + ".img")
        runCatching {
            NativeTatoSource().avatar(
                File(context.noBackupFilesDir, "tato-source"),
                parts[0], parts[1],
                peerId,
                output
            ).ok
        }.getOrDefault(false).let { saved ->
            output.takeIf { saved && it.length() > 0L }
        }
    }
}

@Composable
fun TatoAvatar(context: Context, dialogId: String, title: String) {
    var file by remember(dialogId) { mutableStateOf(TatoAvatarCache.cached(context, dialogId)) }
    LaunchedEffect(dialogId) {
        if (file == null) file = TatoAvatarCache.ensure(context, dialogId)
    }
    Box(
        Modifier.size(44.dp).clip(CircleShape).background(Layer),
        contentAlignment = Alignment.Center
    ) {
        if (file != null) {
            AsyncImage(
                model = file,
                contentDescription = null,
                modifier = Modifier.size(44.dp).clip(CircleShape),
                contentScale = ContentScale.Crop
            )
        } else {
            Text(title.trim().take(1).uppercase().ifBlank { "T" }, color = Ink, fontSize = 16.sp)
        }
    }
}

internal typealias NativeHistory = CatalogPage

/** Page boundaries only identify candidates. Retirement always requires an
 * authoritative lookup, including a live same-dialog control for empty replies. */
private const val PAGE_SIZE = 200

internal fun reconcileTato(
    library: Library,
    dialog: TatoDialog,
    firstPage: NativeHistory? = null,
    observed: Set<String> = requireNotNull(firstPage).videos.mapTo(hashSetOf()) { it.video.message },
    verify: (Video, Video?) -> Boolean
): Int {
    val rows = library.activeTato(
        "${dialog.peerType}_${dialog.peerId}", dialog.account,
        limit = if (firstPage == null) -1 else PAGE_SIZE
    )
    val witness = rows.firstOrNull { it.message in observed }
    // Deleting the very first message in a small group moves the oldest id
    // forward. A short page can also be truncated, so verify each gap, with a
    // bounded number of point requests on the incremental path.
    val candidates = rows.asSequence().filter { video ->
        video.message !in observed && (firstPage == null || firstPage.scanned < PAGE_SIZE ||
            (video.message.toLongOrNull() ?: 0) >= firstPage.oldestId)
    }
    val checks = if (firstPage != null) candidates.take(8) else candidates
    val missing = checks.filter { verify(it, witness) }.toList()
    return if (missing.isEmpty()) 0 else library.retire(missing)
}

internal data class ScanCursor(
    val highWatermark: Long = 0,
    val pendingHigh: Long = 0,
    val updateOffset: Long = 0,
    val deepOffset: Long = 0,
    val deepComplete: Boolean = false,
    val lastSyncAt: Long = 0,
    val lastDeepAt: Long = 0,
    val deepVideoMessages: Set<String> = emptySet()
)

// Publish a new high watermark only after reaching the last confirmed page.
internal fun ScanCursor.afterUpdate(page: NativeHistory): ScanCursor {
    val high = maxOf(highWatermark, pendingHigh, page.newestId)
    if (page.scanned == 0 || page.oldestId in 1..highWatermark) {
        return copy(highWatermark = high, pendingHigh = 0, updateOffset = 0)
    }
    check(page.nextOffset > 0 && (updateOffset == 0L || page.nextOffset < updateOffset))
    return copy(pendingHigh = high, updateOffset = page.nextOffset)
}

internal class ScanStore(context: Context, name: String = "tato-scan-state-v1") {
    private val preferences =
        context.getSharedPreferences(name, Context.MODE_PRIVATE)

    fun upgrade(account: String) {
        val editor = preferences.edit()
        val legacyKey = Regex("(chat|channel|user):[0-9]+")
        for ((key, value) in preferences.all) {
            if (legacyKey.matches(key) && value is String && !preferences.contains("$account:$key")) {
                editor.putString("$account:$key", value)
            }
        }
        check(editor.commit())
    }

    fun keys(): Set<String> = preferences.all.keys.toSet()

    fun get(key: String): ScanCursor? {
        val raw = preferences.getString(key, null) ?: return null
        return runCatching {
            val json = JSONObject(raw)
            val seen = json.optJSONArray("seen")
            ScanCursor(
                highWatermark = json.optLong("high"),
                pendingHigh = json.optLong("pending_high"),
                updateOffset = json.optLong("update_offset"),
                deepOffset = json.optLong("deep_offset"),
                deepComplete = json.optBoolean("deep_complete"),
                lastSyncAt = json.optLong("last_sync"),
                lastDeepAt = json.optLong("last_deep"),
                deepVideoMessages = buildSet {
                    for (index in 0 until (seen?.length() ?: 0)) add(seen!!.getString(index))
                }
            )
        }.getOrNull()
    }

    fun save(key: String, cursor: ScanCursor) {
        val seen = JSONArray()
        cursor.deepVideoMessages.forEach(seen::put)
        val json = JSONObject()
            .put("high", cursor.highWatermark)
            .put("pending_high", cursor.pendingHigh)
            .put("update_offset", cursor.updateOffset)
            .put("deep_offset", cursor.deepOffset)
            .put("deep_complete", cursor.deepComplete)
            .put("last_sync", cursor.lastSyncAt)
            .put("last_deep", cursor.lastDeepAt)
            .put("seen", seen)
        check(preferences.edit().putString(key, json.toString()).commit())
    }
}

class TatoSourceViewModel(application: Application) : AndroidViewModel(application) {
    private val native = NativeTatoSource()
    private val configDir = File(application.noBackupFilesDir, "tato-source")
    private val scanStore = ScanStore(application)
    private var scanJob: Job? = null
    private var dialogsJob: Job? = null

    var dialogs by mutableStateOf<List<TatoDialog>>(emptyList())
        private set
    var selected by mutableStateOf<Set<String>>(emptySet())
        private set
    var busy by mutableStateOf(false)
        private set
    var loaded by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
        private set
    var status by mutableStateOf("")
        private set
    var updating by mutableStateOf<String?>(null)
        private set

    var tasks by mutableStateOf<Map<String, CatalogTask>>(emptyMap())
        private set
    private val app get() = getApplication<RecordApp>()
    private val queue = IndexQueue(app.library, { dialog, offset, raw ->
        checkedHistory(dialog, offset, PAGE_SIZE, onMismatch = { width, newest, oldest, scanned, videos ->
            TatoDiagnostics.info("scan", "head mismatch dialog=${dialog.dialogId.take(8)} " +
                "limit=$width newestId=$newest oldestId=$oldest scanned=$scanned videos=$videos topMessage=${dialog.topMessage}")
        }) { requestOffset, limit ->
            val rawJson = native.history(configDir, dialog, requestOffset, limit, !raw)
            val obj = JSONObject(rawJson)
            if (!obj.optBoolean("ok")) {
                TatoDiagnostics.info("scan", "native history failed dialog=${dialog.dialogId.take(8)} " +
                    "offset=$offset limit=$limit code=${obj.optString("code")}")
            }
            parseHistory(rawJson, dialog.account)
        }
    }, app.tatoMedia::confirmedMissing, disableFast = { native.fastHistory(false) })
    private var requested: Browse? = null
    private var pendingUpdate: Pair<String, Long>? = null

    fun loadDialogs(owner: LibraryViewModel, automatic: Boolean = false) {
        if (dialogsJob?.isActive == true || loaded) return
        busy = true
        error = ""
        dialogsJob = viewModelScope.launch {
            try {
                val account = withContext(Dispatchers.IO) { app.tatoMedia.ensureAccount() }
                    ?: throw SourceFailure("SESSION_MISSING")
                val saved = withContext(Dispatchers.IO) { app.library.catalogTasks(account) }
                tasks = saved.associateBy { it.dialog }
                val legacy = scanStore.keys().filter { it.startsWith("$account:") }.toSet()
                if (automatic && pendingUpdate == null &&
                    saved.none { it.state != ScanState.STOPPED } && legacy.isEmpty()) return@launch
                val rows = withContext(Dispatchers.IO) {
                    parseDialogs(native.dialogs(configDir)).also { list -> check(list.all { it.account == account }) }
                }.sortedByDescending { it.topMessage }
                rows.forEach { TatoAvatarCache.remember(app, it) }
                TatoDiagnostics.info("source.dialogs", "loaded dialogs=${rows.size} tasks=${tasks.size}")
                dialogs = rows
                selected = rows.filter { dialog ->
                    tasks[dialog.dialogId]?.let { it.state != ScanState.STOPPED } ?: (dialog.key in legacy)
                }.mapTo(linkedSetOf()) { it.key }
                loaded = true
                val now = System.currentTimeMillis()
                val resume = rows.filter { dialog ->
                    val savedTask = tasks[dialog.dialogId]
                    dialog.key in selected && (savedTask == null || savedTask.runnable ||
                        savedTask.state == ScanState.COMPLETE ||
                        savedTask.state == ScanState.OFFLINE && now >= savedTask.retryAt ||
                        savedTask.error == ScanError.LOGIN)
                }
                if (resume.isNotEmpty()) sync(owner, resume)
                requested?.let { prioritize(owner, it) }
                pendingUpdate?.let { (id, latest) ->
                    pendingUpdate = null
                    val target = rows.firstOrNull { it.dialogId == id }
                    if (target == null) owner.notice("这个对话不是 Tato 对话，无法在线更新")
                    else startUpdate(owner, target, latest)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: SourceFailure) {
                error = message(failure.code)
                TatoDiagnostics.error("source.dialogs", "load failed code=${failure.code}")
                if (pendingUpdate != null) {
                    pendingUpdate = null
                    owner.notice(error)
                }
                tasks.values.filter { it.runnable || it.state == ScanState.COMPLETE }.forEach {
                    update(withContext(Dispatchers.IO) {
                        scanFailure(app.library, it, failure.code, System.currentTimeMillis())
                    })
                }
            } catch (_: UnsatisfiedLinkError) {
                error = "当前安装包不含 Tato 来源库"
                if (pendingUpdate != null) {
                    pendingUpdate = null
                    owner.notice(error)
                }
            } catch (_: Exception) {
                error = "无法读取 Tato 对话，请检查网络后重试"
                TatoDiagnostics.error("source.dialogs", "load failed")
                if (pendingUpdate != null) {
                    pendingUpdate = null
                    owner.notice(error)
                }
            } finally {
                busy = scanJob?.isActive == true
            }
        }
    }

    fun updateDialog(owner: LibraryViewModel, dialog: Dialog) {
        val target = dialogs.firstOrNull { it.dialogId == dialog.id }
        if (target == null) {
            if (loaded) owner.notice("这个对话不是 Tato 对话，无法在线更新")
            else {
                pendingUpdate = dialog.id to dialog.latest
                loadDialogs(owner)
            }
            return
        }
        startUpdate(owner, target, dialog.latest)
    }

    private fun startUpdate(owner: LibraryViewModel, dialog: TatoDialog, latest: Long) {
        updating = dialog.dialogId
        sync(owner, listOf(dialog), days = updateDays(latest, System.currentTimeMillis()))
    }

    private fun update(task: CatalogTask) {
        tasks = tasks + (task.dialog to task)
    }

    fun toggle(dialog: TatoDialog) {
        if (dialog.key in selected) {
            selected = selected - dialog.key
            changeState(dialog, ScanState.STOPPED)
        } else selected = selected + dialog.key
    }

    fun changeState(dialog: TatoDialog, state: ScanState) {
        val task = tasks[dialog.dialogId] ?: return
        queue.add(dialog, task.copy(state = state))
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) {
                synchronized(app.library) {
                    app.library.catalogTask(task.dialog)?.let { current ->
                        app.library.scanState(current, state)
                    }
                }
            } ?: return@launch
            update(saved)
        }
    }

    fun prioritize(owner: LibraryViewModel, view: Browse) {
        requested = view
        val range = view.dateRange() ?: return
        if (!loaded) return
        val now = System.currentTimeMillis()
        if (range.start >= now) return
        val chosen = dialogs.filter { dialog ->
            val task = tasks[dialog.dialogId] ?: return@filter false
            dialog.key in selected && (view.dialogs.isEmpty() || task.dialog in view.dialogs) &&
                (task.runnable || task.state == ScanState.COMPLETE) && task.pending(range, now)
        }
        if (chosen.isNotEmpty()) sync(owner, chosen, requestedRange = range)
    }

    fun sync(owner: LibraryViewModel, chosen: List<TatoDialog> = dialogs.filter { it.key in selected },
             days: Int? = null, custom: TimeRange? = null, requestedRange: TimeRange? = null) {
        if (chosen.isEmpty()) return
        busy = true
        error = ""
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            for (dialog in chosen) {
                val before = tasks[dialog.dialogId]
                if (before?.error == ScanError.RATE_LIMIT && before.retryAt > now) {
                    error = "请求过于频繁，请稍后重试"
                    continue
                }
                val rolling = if (custom != null) -1 else days ?: before?.rollingDays ?: 30
                val base = custom ?: if (rolling < 0) requireNotNull(before).target else scanTarget(rolling, now)
                val target = if (requestedRange == null) base else TimeRange(
                    minOf(base.start, requestedRange.start), maxOf(base.end, minOf(now, requestedRange.end)))
                // Legacy checkpoints carried no raw timestamps. Re-read from
                // the head to establish proof while retaining the known high ID.
                val seed = before ?: CatalogTask(dialog.dialogId, dialog.account, target,
                    high = scanStore.get(dialog.key)?.highWatermark ?: 0)
                val task = withContext(Dispatchers.IO) {
                    app.library.startCatalog(seed.copy(target = target, rollingDays = rolling), now)
                }
                update(task)
                queue.add(dialog, task)
            }
            if (scanJob?.isActive != true) runQueue(owner)
        }
    }

    private fun runQueue(owner: LibraryViewModel) {
        // loadDialogs clears its own busy flag before this coroutine starts;
        // the queue must own the flag for its whole lifetime.
        busy = true
        scanJob = viewModelScope.launch {
            var added = 0
            var retired = 0
            val started = System.nanoTime()
            try {
                val stats = queue.run({ owner.query }, { owner.playback != null }) { dialog, commit ->
                    val task = commit.task
                    update(task)
                    added += commit.added
                    retired += commit.retired
                    status = "${dialog.title} · ${task.summary()}"
                    if (commit.changed > 0 || commit.retired > 0) owner.catalogChanged()
                }
                TatoDiagnostics.info("scan", "run pages=${stats.pages} filtered=${stats.filtered} " +
                    "fetch=${stats.fetchMs}ms connect=${stats.connectMs}ms request=${stats.requestMs}ms " +
                    "media=${stats.mediaMs}ms commit=${stats.commitMs}ms control=${stats.controlMs}ms " +
                    "verify=${stats.verifyMs}ms added=$added retired=$retired " +
                    "total=${(System.nanoTime() - started) / 1_000_000}ms")
                status = "本轮新增 $added 条出处，确认失效 $retired 条"
                app.enqueueSync()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "本地保存中断，请重试"
                TatoDiagnostics.info("scan", "run interrupted pages=${queue.stats.pages} added=$added")
            } finally {
                runCatching { withContext(Dispatchers.IO) { native.flushMediaRegistry(configDir) } }
                val quick = updating
                busy = false
                updating = null
                if (quick != null) {
                    owner.notice(if (error.isNotBlank()) error else when (tasks[quick]?.state) {
                        ScanState.OFFLINE -> "网络不可用，稍后可重试"
                        ScanState.AUTH -> "需要重新登录 Tato"
                        ScanState.GONE -> "已退出该群或群已被限制，本地记录与已缓存视频已保留"
                        ScanState.FAILED -> "更新未完成，请稍后重试"
                        ScanState.PAUSED, ScanState.STOPPED -> "更新已暂停"
                        else -> if (added > 0) "对话已更新，新增 $added 条出处" else "对话已是最新"
                    })
                }
            }
        }
    }

    fun stop() {
        dialogs.forEach { dialog ->
            if (tasks[dialog.dialogId]?.runnable == true) changeState(dialog, ScanState.PAUSED)
        }
    }

    fun reset() {
        dialogsJob?.cancel()
        scanJob?.cancel()
        queue.clear()
        dialogs = emptyList()
        selected = emptySet()
        tasks = emptyMap()
        requested = null
        loaded = false
        busy = false
        error = ""
        status = ""
        updating = null
        pendingUpdate = null
    }

    internal fun parseDialogs(raw: String): List<TatoDialog> {
        val root = JSONObject(raw)
        if (!root.optBoolean("ok")) throw SourceFailure(root.optString("code"))
        val rows = root.optJSONArray("dialogs") ?: return emptyList()
        return buildList(rows.length()) {
            for (index in 0 until rows.length()) {
                val row = rows.getJSONObject(index)
                add(TatoDialog(
                    peerType = row.getString("peer_type"),
                    peerId = row.getLong("peer_id"),
                    title = row.optString("title"),
                    username = row.optString("username"),
                    topMessage = row.optLong("top_message"),
                    unread = row.optInt("unread"),
                    avatarKey = row.optString("avatar_key"),
                    account = row.getString("account")
                ))
            }
        }
    }

    internal fun parseHistory(raw: String, account: String? = null): NativeHistory {
        val root = JSONObject(raw)
        if (!root.optBoolean("ok")) throw SourceFailure(root.optString("code"))
        val rows = root.optJSONArray("videos")
        val videos = buildList(rows?.length() ?: 0) {
            for (index in 0 until (rows?.length() ?: 0)) {
                val row = rows!!.getJSONObject(index)
                val video = Video(
                    account = row.getString("account"),
                    chat = row.getString("chat"),
                    chatName = row.optString("chat_name"),
                    post = safePost(row.optString("post")),
                    message = row.getString("message"),
                    sent = row.optLong("sent"),
                    slot = row.optInt("slot"),
                    version = row.optLong("version"),
                    edited = row.optLong("edited", row.optLong("sent")),
                    referenceVersion = row.optInt("reference_version"),
                    unavailable = row.optBoolean("unavailable"),
                    caption = row.optString("caption"),
                    fileName = row.optString("file_name"),
                    sender = row.optString("sender"),
                    width = row.optInt("width").coerceIn(0, 100_000),
                    height = row.optInt("height").coerceIn(0, 100_000),
                    duration = row.optLong("duration").coerceAtLeast(0),
                    size = row.optLong("size").coerceAtLeast(0),
                    mediaId = row.optString("media_id"),
                    thumbId = row.optString("thumb_id")
                )
                check(account == null || account == video.account)
                add(Item(video))
            }
        }
        return NativeHistory(
            videos = videos,
            nextOffset = root.optLong("next_offset"),
            oldestId = root.optLong("oldest_id"),
            newestId = root.optLong("newest_id"),
            scanned = root.getInt("scanned"),
            oldestSent = root.getLong("oldest_sent"),
            ended = root.getBoolean("ended"),
            filtered = root.optBoolean("filtered"),
            connectMs = root.optLong("connect_ms"),
            requestMs = root.optLong("request_ms"),
            mediaMs = root.optLong("media_ms"),
            probe = root.optString("probe")
        )
    }

    private fun message(code: String): String = when {
        code.startsWith("FLOOD_WAIT") -> "请求过于频繁，请稍后再试"
        code == "SESSION_MISSING" -> "Tato 登录已不可用，请重新登录"
        code == "DIALOG_NOT_LOADED" -> "对话列表已刷新，请重新打开本页"
        code == "UPGRADE_NEEDED" -> "Tato 要求更新客户端协议"
        code.startsWith("NETWORK") -> "无法连接 Tato，请检查网络"
        else -> "Tato 来源返回错误 · " + code.ifBlank { "未知错误" }
    }
}

internal fun CatalogTask.summary(): String {
    val label = when (state) {
        ScanState.WAITING -> "等待"
        ScanState.RUNNING -> "索引中"
        ScanState.PAUSED -> "已暂停"
        ScanState.STOPPED -> "已停止更新"
        ScanState.COMPLETE -> "目标已覆盖"
        ScanState.OFFLINE -> "等待联网"
        ScanState.AUTH -> if (error == ScanError.LOGIN) "需重新登录" else "需对话授权"
        ScanState.GONE -> "已退出或群不可用（本地记录保留）"
        ScanState.FAILED -> when (error) {
            ScanError.STALLED -> "游标停滞"
            ScanError.REVERSED -> "游标回退"
            ScanError.LOOP -> "游标循环"
            ScanError.INVALID_PAGE -> "分页边界异常"
            ScanError.STORAGE -> "本地保存中断"
            ScanError.RATE_LIMIT -> "请求受限"
            else -> "读取失败"
        }
    }
    val boundary = when (val at = oldest) {
        null -> "待索引"
        0L -> "已到最早"
        else -> "到 " + dateLabel(at)
    }
    return "$label · $pages 页 · $boundary · ${gaps.size} 段待补"
}

@Composable
fun TatoSourceSheet(owner: LibraryViewModel, close: () -> Unit) {
    val source = viewModel<TatoSourceViewModel>()
    val context = LocalContext.current
    var search by remember { mutableStateOf("") }
    var days by remember { mutableStateOf<Int?>(null) }
    var from by remember { mutableStateOf("") }
    var until by remember { mutableStateOf("") }
    val custom = if (days == -1) runCatching {
        val start = LocalDate.parse(from)
        val end = LocalDate.parse(until)
        require(!end.isBefore(start) && !end.isAfter(LocalDate.now()))
        val span = TimeRange.days(start, end)
        span.copy(end = minOf(span.end, System.currentTimeMillis()))
    }.getOrNull() else null
    LaunchedEffect(Unit) { source.loadDialogs(owner) }
    Panel("Tato 对话与视频", close) {
        OutlinedTextField(search, { search = it }, singleLine = true, label = { Text("搜索对话") },
            modifier = Modifier.fillMaxWidth())
        Description(if (days == null) "新对话默认最近 30 天，已有对话沿用各自范围。" else "应用到本次同步的对话")
        Row(Modifier.fillMaxWidth()) {
            listOf(7, 30, 90, 0, -1).forEach { value ->
                val title = when (value) {
                    0 -> "全部"
                    -1 -> "自定义"
                    else -> "${value}天"
                }
                Text(title, color = if (days == value) Aqua else Ink, fontSize = 14.sp,
                    modifier = Modifier.weight(1f).clickable { days = if (days == value) null else value }
                        .padding(vertical = 12.dp))
            }
        }
        if (days == -1) {
            Row {
                OutlinedTextField(from, { from = it }, Modifier.weight(1f), label = { Text("起始日期") }, singleLine = true)
                OutlinedTextField(until, { until = it }, Modifier.weight(1f), label = { Text("结束日期") }, singleLine = true)
            }
            if (custom == null) Description("填写起止日期，如 2026-12-01，截止到今天。")
        }
        if (source.busy && source.dialogs.isEmpty()) CircularProgressIndicator()
        if (source.error.isNotBlank()) {
            Text(source.error, color = androidx.compose.material3.MaterialTheme.colorScheme.error)
            if (!source.loaded) TextButton(onClick = { source.loadDialogs(owner) }) { Text("重新加载") }
        }
        val valid = days != -1 || custom != null
        Button(onClick = { source.sync(owner, days = days, custom = custom) },
            enabled = !source.busy && source.selected.isNotEmpty() && valid, modifier = Modifier.fillMaxWidth()) {
            Text("同步所选对话")
        }
        if (source.busy && source.dialogs.isNotEmpty()) {
            OutlinedButton(onClick = { source.stop() }, modifier = Modifier.fillMaxWidth()) { Text("全部暂停") }
        }
        if (source.status.isNotBlank()) Text(source.status, color = Aqua)
        source.dialogs.filter { it.title.contains(search.trim(), ignoreCase = true) }.forEach { dialog ->
            val checked = dialog.key in source.selected
            val task = source.tasks[dialog.dialogId]
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = checked, onCheckedChange = { source.toggle(dialog) })
                TatoAvatar(context, dialog.dialogId, dialog.title)
                Column(Modifier.weight(1f).padding(start = 6.dp).clickable { source.toggle(dialog) }) {
                    Text(dialog.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Description(task?.summary() ?: dialog.typeLabel)
                    if (task != null) {
                        val start = if (task.target.start == 0L) "全部" else dateLabel(task.target.start)
                        Description("$start 至 ${dateLabel(task.target.end - 1)}")
                        if (task.retryAt > 0) Description("重试时间 " +
                            java.time.Instant.ofEpochMilli(task.retryAt).atZone(java.time.ZoneId.systemDefault())
                                .toLocalDateTime().withNano(0).toString().replace('T', ' '))
                    }
                }
                if (checked) {
                    if (task?.runnable == true) {
                        TextButton(onClick = { source.changeState(dialog, ScanState.PAUSED) }) { Text("暂停") }
                    } else {
                        TextButton(enabled = valid, onClick = { source.sync(owner, listOf(dialog), days, custom) }) {
                            Text(when (task?.state) {
                                ScanState.FAILED, ScanState.OFFLINE, ScanState.AUTH, ScanState.GONE -> "重试"
                                ScanState.PAUSED, ScanState.STOPPED -> "继续"
                                else -> "同步"
                            })
                        }
                    }
                }
            }
        }
        if (source.loaded && source.dialogs.isEmpty()) Description("这个账号没有返回可见对话")
    }
}
