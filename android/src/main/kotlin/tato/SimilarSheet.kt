package tato

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import coil.compose.AsyncImage
import java.io.File
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun SimilarSheet(vm: LibraryViewModel, close: () -> Unit) {
    var revision by remember { mutableIntStateOf(0) }
    var rejected by remember { mutableStateOf(false) }
    var ask by remember { mutableStateOf<Pair<Candidate, Boolean>?>(null) }
    val matches by backgroundValue<List<Candidate>?>(null, revision, rejected) {
        vm.library.candidates(rejected = rejected)
    }
    val conflicts by backgroundValue(emptyList<IdentityConflict>(), revision) { vm.library.identityConflicts() }
    Panel("相似视频", close) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!rejected, { rejected = false }, label = { Text("候选与已合并") })
            FilterChip(rejected, { rejected = true }, label = { Text("已排除") })
        }
        if (conflicts.isNotEmpty()) {
            Text("有 ${conflicts.size} 个身份冲突", color = MaterialTheme.colorScheme.error)
            Description(conflicts.first().description)
        }
        if (matches == null) LinearProgressIndicator()
        else if (matches.isNullOrEmpty()) Text(if (rejected) "没有已排除的关联" else "当前没有需要确认的重复候选")
        else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 540.dp)) {
            items(matches.orEmpty(), key = { it.first.fileId + it.second.fileId }) { pair ->
                val label = when {
                    pair.rejected -> "已排除"
                    pair.combined && pair.kind == RelationKind.FILE -> "同一文件"
                    pair.combined -> "同一内容"
                    else -> "待确认"
                }
                Column(Modifier.fillMaxWidth().padding(vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("$label · ${pair.sourceCount} 个来源", color = Aqua, style = MaterialTheme.typography.titleMedium)
                    Text("命中依据 · " + pair.reason, style = MaterialTheme.typography.bodyMedium)
                    if (pair.conflict.isNotEmpty()) Text(pair.conflict, color = MaterialTheme.colorScheme.error)
                    pair.exclusion?.let { (a, b) ->
                        fun label(v: Video) = v.chatName + " · " + v.caption.ifBlank {
                            v.fileName.ifBlank { dateLabel(v.sent) }
                        }.take(40)
                        Description("已标为不同视频的两条出处\n" + label(a) + "\n" + label(b))
                    }
                    if (pair.recordedAt > 0) Description(dateLabel(pair.recordedAt) + " · " + pair.algorithm)
                    CompareSource(vm, pair.first, pair.firstReplaced)
                    CompareSource(vm, pair.second, pair.secondReplaced)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        if (!pair.rejected) TextButton(onClick = { ask = pair to false }) {
                            Text(if (pair.combined) "拆分" else "不同视频")
                        }
                        if (!pair.combined) {
                            if (pair.blocked) TextButton(onClick = { rejected = true }) { Text("核对排除关系") }
                            else FilledTonalButton(onClick = { ask = pair to true }) {
                                Text(if (pair.rejected) "重新确认同一内容" else "同一内容")
                            }
                        }
                    }
                }
                HorizontalDivider()
            }
        }
    }
    ask?.let { (pair, same) ->
        val title = when {
            same -> "合并为同一内容？"
            pair.combined -> "拆分并排除这组关联？"
            else -> "标记为不同视频？"
        }
        val effect = if (same) {
            "合并后共享已看、收藏、稍后看、标签和不感兴趣。不同编码各自续播。"
        } else {
            "按原文件恢复观看历史，合并期间的批量操作保留。以后可在「已排除」中重新确认。"
        }
        AlertDialog(onDismissRequest = { ask = null }, containerColor = Layer,
            titleContentColor = Ink, textContentColor = Ink,
            title = { Text(title) },
            text = { Text("${pair.first.chatName} · ${pair.second.chatName}\n涉及 ${pair.sourceCount} 个来源。$effect") },
            confirmButton = { TextButton(onClick = {
                ask = null
                vm.launchTask("更新关联") {
                    withContext(Dispatchers.IO) {
                        val reason = when {
                            same -> "手动确认同一内容"
                            pair.combined -> "手动拆分"
                            else -> "手动标记不同视频"
                        }
                        vm.library.relate(pair.first.fileId, pair.second.fileId, same, reason,
                            evidenceRows = listOf(pair.first.rowId, pair.second.rowId))
                        vm.app.enqueueSync()
                    }
                    revision++
                    vm.reload(restore = true)
                }
            }) { Text("确认") } },
            dismissButton = { TextButton(onClick = { ask = null }) { Text("取消") } })
    }
}

@Composable
private fun CompareSource(vm: LibraryViewModel, video: Video, replaced: Boolean) {
    val poster by backgroundValue<File?>(null, video.rowId) {
        vm.app.tatoMedia.cachedPoster(video)?.let(::File)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (poster != null) AsyncImage(poster, null, Modifier.size(52.dp), contentScale = ContentScale.Crop)
        Column(Modifier.weight(1f)) {
            Text(video.chatName, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val label = video.caption.ifBlank { video.fileName }
            if (label.isNotBlank()) Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall)
            Description(listOfNotNull(dateLabel(video.sent), durationText(video.duration),
                if (video.width > 0 && video.height > 0) "${video.width} × ${video.height}" else null,
                if (video.size > 0) "%.2f MiB".format(video.size / 1048576.0) else null).joinToString(" · "))
        }
        TextButton(enabled = !replaced && (!video.unavailable || video.account.isTatoAccount),
            onClick = { vm.review(video) }) {
            Text(when {
                replaced -> "已替换"
                video.unavailable && video.account.isTatoAccount -> "尝试播放"
                video.unavailable -> "失效"
                else -> "播放"
            })
        }
    }
}
