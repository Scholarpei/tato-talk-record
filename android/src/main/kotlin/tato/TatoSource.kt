package tato

import android.app.Application
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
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
    val account: String = "tato"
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
        val key = if (parts[0] == "tato") parts[3] else digest(parts[0], parts[3])
        return File(directory(context), "$key.img").takeIf { it.length() > 0L }
    }

    suspend fun ensure(context: Context, dialogId: String): File? = withContext(Dispatchers.IO) {
        cached(context, dialogId)?.let { return@withContext it }
        val parts = descriptor(context, dialogId) ?: return@withContext null
        val peerId = parts[2].toLongOrNull() ?: return@withContext null
        val app = context.applicationContext as RecordApp
        if (parts[0] != app.tatoMedia.ensureAccount()) return@withContext null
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

internal data class NativeHistory(
    val videos: List<Item>,
    val nextOffset: Long,
    val oldestId: Long,
    val newestId: Long,
    val scanned: Int
)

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

private class SourceFailure(val code: String) : Exception(code)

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
    var hasRead by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
        private set
    var status by mutableStateOf("")
        private set

    fun loadDialogs() {
        if (busy || loaded) return
        busy = true
        error = ""
        dialogsJob = viewModelScope.launch {
            try {
                val loadedDialogs = withContext(Dispatchers.IO) {
                    val account = getApplication<RecordApp>().tatoMedia.ensureAccount() ?: throw SourceFailure("SESSION_MISSING")
                    parseDialogs(native.dialogs(configDir)).also { rows -> check(rows.all { it.account == account }) }
                }.sortedByDescending { it.topMessage }
                loadedDialogs.forEach { dialog ->
                    TatoAvatarCache.remember(getApplication(), dialog)
                }
                dialogs = loadedDialogs
                val available = loadedDialogs.mapTo(hashSetOf()) { it.key }
                selected = scanStore.keys().filterTo(linkedSetOf()) { it in available }
                hasRead = selected.isNotEmpty()
                loaded = true
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: SourceFailure) {
                TatoDiagnostics.error("source.load", "source failure code=${failure.code}", failure)
                error = message(failure.code)
            } catch (failure: UnsatisfiedLinkError) {
                TatoDiagnostics.error("source.load", "native library unavailable", failure)
                error = "当前安装包不含 Tato 来源库"
            } catch (failure: Exception) {
                TatoDiagnostics.error("source.load", "dialog loading failed", failure)
                error = "无法读取 Tato 对话，请检查网络后重试"
            } finally {
                busy = false
            }
        }
    }

    fun toggle(dialog: TatoDialog) {
        selected = if (dialog.key in selected) selected - dialog.key else selected + dialog.key
        error = ""
        status = ""
    }

    fun sync(owner: LibraryViewModel) {
        if (busy || selected.isEmpty()) return
        val chosen = dialogs.filter { it.key in selected }
        if (chosen.isEmpty()) return
        busy = true
        error = ""
        status = "准备同步"
        scanJob = viewModelScope.launch {
            val app = getApplication<RecordApp>()
            var scanned = 0
            var added = 0
            var retired = 0
            var incomplete = false
            try {
                val now = System.currentTimeMillis()
                for (dialog in chosen) {
                    currentCoroutineContext().ensureActive()
                    var cursor = scanStore.get(dialog.key) ?: ScanCursor()
                    val previousHigh = cursor.highWatermark
                    val deepDue = !cursor.deepComplete || now - cursor.lastDeepAt >= DEEP_SCAN_INTERVAL

                    if (previousHigh > 0L) {
                        var offset = cursor.updateOffset
                        var pages = 0
                        while (currentCoroutineContext().isActive && pages < MAX_PAGES_PER_RUN) {
                            status = "正在更新 ${dialog.title} · 新消息"
                            val page = withContext(Dispatchers.IO) {
                                parseHistory(native.history(configDir, dialog, offset, PAGE_SIZE), dialog.account)
                            }
                            currentCoroutineContext().ensureActive()
                            val next = cursor.afterUpdate(page)
                            scanned += page.scanned
                            added += withContext(Dispatchers.IO) { app.library.ingest(page.videos) }
                            if (offset == 0L) {
                                retired += withContext(Dispatchers.IO) {
                                    reconcileTato(app.library, dialog, page, verify = app.tatoMedia::confirmedMissing)
                                }
                            }
                            cursor = next.copy(lastSyncAt = now)
                            scanStore.save(dialog.key, cursor)
                            pages++
                            offset = cursor.updateOffset
                            if (offset == 0L) break
                        }
                        if (cursor.updateOffset != 0L) {
                            incomplete = true
                            continue
                        }
                    }

                    if (deepDue) {
                        if (cursor.deepComplete) {
                            cursor = cursor.copy(
                                deepOffset = 0,
                                deepComplete = false,
                                deepVideoMessages = emptySet()
                            )
                            scanStore.save(dialog.key, cursor)
                        }
                        var offset = cursor.deepOffset
                        var pages = 0
                        var complete = false
                        val seen = cursor.deepVideoMessages.toMutableSet()
                        while (currentCoroutineContext().isActive && pages < MAX_PAGES_PER_RUN) {
                            status = "正在校验 ${dialog.title} · 已扫描 $scanned 条"
                            val page = withContext(Dispatchers.IO) {
                                parseHistory(native.history(configDir, dialog, offset, PAGE_SIZE), dialog.account)
                            }
                            currentCoroutineContext().ensureActive()
                            if (page.scanned == 0) {
                                complete = true
                                break
                            }
                            check(page.nextOffset > 0 && (offset == 0L || page.nextOffset < offset))
                            scanned += page.scanned
                            added += withContext(Dispatchers.IO) { app.library.ingest(page.videos) }
                            page.videos.forEach { seen += it.video.message }
                            cursor = cursor.copy(
                                highWatermark = maxOf(cursor.highWatermark, page.newestId),
                                deepOffset = page.nextOffset,
                                lastSyncAt = now,
                                deepVideoMessages = seen.toSet()
                            )
                            scanStore.save(dialog.key, cursor)
                            pages++
                            offset = page.nextOffset
                        }
                        if (complete) {
                            cursor = cursor.copy(
                                deepOffset = 0,
                                deepComplete = true,
                                lastDeepAt = now
                            )
                            scanStore.save(dialog.key, cursor)
                            retired += withContext(Dispatchers.IO) {
                                reconcileTato(app.library, dialog, observed = seen, verify = app.tatoMedia::confirmedMissing)
                            }
                        } else if (pages >= MAX_PAGES_PER_RUN) {
                            incomplete = true
                            status = "已读取较深历史，当前进度已保存"
                        }
                    }
                }
                hasRead = true
                app.enqueueSync()
                status = if (incomplete) "本轮同步暂停：扫描 $scanned 条，新增或更新 $added 个视频"
                else "同步完成：扫描 $scanned 条，新增或更新 $added 个视频" +
                    if (retired > 0) "，已保留 $retired 条失效消息的记录" else ""
                if (added > 0 || retired > 0) owner.reload(Browse(), true)
                owner.notice(status)
            } catch (_: CancellationException) {
                status = "同步已停止，当前进度已保存"
            } catch (failure: SourceFailure) {
                TatoDiagnostics.error("source.sync", "source failure code=${failure.code}", failure)
                error = message(failure.code)
                status = "同步已暂停，当前进度已保存"
            } catch (failure: UnsatisfiedLinkError) {
                TatoDiagnostics.error("source.sync", "native library unavailable", failure)
                error = "当前安装包不含 Tato 来源库"
                status = "同步已暂停"
            } catch (failure: Exception) {
                TatoDiagnostics.error("source.sync", "history sync failed", failure)
                error = "历史读取中断，已经保存的条目不会丢失"
                status = "同步已暂停，当前进度已保存"
            } finally {
                busy = false
                scanJob = null
            }
        }
    }

    fun stop() {
        scanJob?.cancel()
    }

    fun reset() {
        dialogsJob?.cancel()
        stop()
        dialogs = emptyList()
        selected = emptySet()
        loaded = false
        hasRead = false
        error = ""
        status = ""
    }

    companion object {
        // messages.getHistory has used 200-message pages throughout the upstream
        // client. The native source clamps to the same protocol-verified limit.
        private const val MAX_PAGES_PER_RUN = 1000
        private const val DEEP_SCAN_INTERVAL = 7L * 24 * 60 * 60 * 1000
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
            scanned = root.optInt("scanned")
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

@Composable
fun TatoSourceSheet(owner: LibraryViewModel, close: () -> Unit) {
    val source = viewModel<TatoSourceViewModel>()
    val context = LocalContext.current
    LaunchedEffect(Unit) { source.loadDialogs() }
    LaunchedEffect(source.loaded) {
        if (source.loaded && source.hasRead && !source.busy) source.sync(owner)
    }
    Panel("Tato 对话与视频", close) {
        Description("选择要持续索引的对话。首次会连续读取全部可见历史；以后只补新消息，并定期校验已删除视频。进度会保存，可以随时停止。")
        if (source.busy && source.dialogs.isEmpty()) {
            CircularProgressIndicator()
        }
        if (source.error.isNotBlank()) {
            Text(source.error, color = androidx.compose.material3.MaterialTheme.colorScheme.error)
        }
        source.dialogs.forEach { dialog ->
            val checked = dialog.key in source.selected
            Row(
                Modifier.fillMaxWidth().clickable(enabled = !source.busy) { source.toggle(dialog) }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(checked = checked, onCheckedChange = { source.toggle(dialog) }, enabled = !source.busy)
                TatoAvatar(context, dialog.dialogId, dialog.title)
                Column(Modifier.weight(1f).padding(start = 6.dp)) {
                    Text(dialog.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        dialog.typeLabel + if (dialog.unread > 0) " · ${dialog.unread} 条未读" else "",
                        color = Hint,
                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
        if (source.loaded && source.dialogs.isEmpty()) {
            Description("这个账号没有返回可见对话")
        }
        Spacer(Modifier.height(4.dp))
        Button(
            onClick = { source.sync(owner) },
            enabled = !source.busy && source.selected.isNotEmpty(),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("同步所选对话")
        }
        if (source.busy) {
            OutlinedButton(
                onClick = { source.stop() },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("停止同步")
            }
        }
        if (source.busy && source.dialogs.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.height(22.dp))
                Text(source.status.ifBlank { "正在读取" }, Modifier.padding(start = 10.dp), color = Hint)
            }
        } else if (source.status.isNotBlank()) {
            Text(source.status, color = Aqua)
        }
    }
}
