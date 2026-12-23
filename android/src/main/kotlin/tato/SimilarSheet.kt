package tato

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun SimilarSheet(vm: LibraryViewModel, close: () -> Unit) {
    var revision by remember { mutableIntStateOf(0) }
    var ask by remember { mutableStateOf<Pair<Candidate, Boolean>?>(null) }
    val matches by produceState<List<Candidate>?>(null, revision) {
        value = withContext(Dispatchers.IO) { vm.library.candidates() }
    }
    Panel("相似视频", close) {
        Description("合并后共享已看、收藏和稍后看，各个文件保留自己的播放位置。")
        if (matches == null) LinearProgressIndicator()
        else if (matches.isNullOrEmpty()) Text("当前没有需要确认的重复候选")
        else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 560.dp)) {
            items(matches.orEmpty()) { candidate ->
                HorizontalDivider()
                Text(candidate.reason, Modifier.padding(vertical = 8.dp), color = Aqua)
                for (video in listOf(candidate.first, candidate.second)) {
                    Text(video.chatName + " · " + video.caption.ifBlank { video.fileName }, maxLines = 2)
                    Description(dateLabel(video.sent) + " · " + durationText(video.duration) + " · " +
                        video.width + " × " + video.height)
                }
                Row {
                    if (!candidate.combined) TextButton(onClick = { ask = candidate to true }) { Text("同一内容") }
                    TextButton(onClick = { ask = candidate to false }) {
                        Text(if (candidate.combined) "拆分" else "不同视频")
                    }
                }
            }
        }
    }
    ask?.let { (pair, same) ->
        AlertDialog(onDismissRequest = { ask = null },
            title = { Text(if (same) "合并两条内容？" else "分别保留并停止提示？") },
            text = { Text(pair.first.chatName + " · " + pair.second.chatName) },
            confirmButton = { TextButton(onClick = {
                ask = null
                vm.launchTask("更新关联") {
                    withContext(Dispatchers.IO) {
                        vm.library.relate(pair.first.fileId, pair.second.fileId, same)
                        vm.app.enqueueSync()
                    }
                    revision++
                    vm.reload()
                }
            }) { Text("确认") } },
            dismissButton = { TextButton(onClick = { ask = null }) { Text("取消") } })
    }
}
