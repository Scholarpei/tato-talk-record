package tato

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class TatoDialog(
    val peerType: String,
    val peerId: Long,
    val title: String,
    val topMessage: Long,
    val unread: Int
) {
    val key: String get() = "$peerType:$peerId"
    val typeLabel: String
        get() = when (peerType) {
            "channel" -> "频道或超级群"
            "chat" -> "群聊"
            "user" -> "私聊"
            else -> peerType
        }
}

private data class NativeHistory(
    val videos: List<Item>,
    val nextOffset: Long,
    val scanned: Int
)

private class SourceFailure(val code: String) : Exception(code)

class TatoSourceViewModel(application: Application) : AndroidViewModel(application) {
    private val native = NativeTatoSource()
    private val configDir = File(application.noBackupFilesDir, "tato-source")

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
    private var cursors by mutableStateOf<Map<String, Long>>(emptyMap())

    fun loadDialogs() {
        if (busy || loaded) return
        busy = true
        error = ""
        viewModelScope.launch {
            try {
                dialogs = withContext(Dispatchers.IO) {
                    parseDialogs(native.dialogs(configDir))
                }.sortedByDescending { it.topMessage }
                loaded = true
            } catch (failure: SourceFailure) {
                error = message(failure.code)
            } catch (_: UnsatisfiedLinkError) {
                error = "当前安装包不含 Tato 来源库"
            } catch (_: Exception) {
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

    fun read(owner: LibraryViewModel, more: Boolean) {
        if (busy || selected.isEmpty()) return
        val chosen = dialogs.filter { it.key in selected }
        if (chosen.isEmpty()) return
        busy = true
        error = ""
        status = if (more) "正在继续向前读取" else "正在读取最近消息"
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    var added = 0
                    var scanned = 0
                    val next = cursors.toMutableMap()
                    for (dialog in chosen) {
                        val offset = if (more) cursors[dialog.key] ?: 0L else 0L
                        val page = parseHistory(native.history(configDir, dialog, offset, 100))
                        scanned += page.scanned
                        added += getApplication<RecordApp>().library.ingest(page.videos)
                        if (page.nextOffset > 0L) next[dialog.key] = page.nextOffset
                        else next.remove(dialog.key)
                    }
                    getApplication<RecordApp>().enqueueSync()
                    Triple(added, scanned, next)
                }
                cursors = result.third
                hasRead = true
                status = "已扫描 ${result.second} 条消息，更新 ${result.first} 个视频"
                if (result.first > 0) owner.reload(Browse(), true)
                owner.notice(status)
            } catch (failure: SourceFailure) {
                error = message(failure.code)
                status = ""
            } catch (_: UnsatisfiedLinkError) {
                error = "当前安装包不含 Tato 来源库"
                status = ""
            } catch (_: Exception) {
                error = "历史读取中断，已经保存的条目不会丢失"
                status = ""
            } finally {
                busy = false
            }
        }
    }

    private fun parseDialogs(raw: String): List<TatoDialog> {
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
                    unread = row.optInt("unread")
                ))
            }
        }
    }

    private fun parseHistory(raw: String): NativeHistory {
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
                    edited = row.optLong("edited"),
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
                add(Item(video))
            }
        }
        return NativeHistory(
            videos = videos,
            nextOffset = root.optLong("next_offset"),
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
    LaunchedEffect(Unit) { source.loadDialogs() }
    Panel("Tato 对话与视频", close) {
        Description("选择要加入目录的对话。首次读取最近 100 条消息，之后可以继续向前读取。只保存消息和附件信息。")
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
            onClick = { source.read(owner, false) },
            enabled = !source.busy && source.selected.isNotEmpty(),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("读取最近 100 条消息")
        }
        if (source.hasRead) {
            OutlinedButton(
                onClick = { source.read(owner, true) },
                enabled = !source.busy && source.selected.isNotEmpty(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("继续向前读取 100 条")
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
