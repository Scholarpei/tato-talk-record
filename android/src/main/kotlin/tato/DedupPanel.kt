package tato

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun DedupPanel(
    vm: LibraryViewModel,
    source: TatoSourceViewModel,
    close: () -> Unit,
    openSimilar: () -> Unit
) {
    val status = vm.dedup.state
    var detail by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<Set<String>?>(null) }
    LaunchedEffect(Unit) { vm.dedup.refresh() }
    val scope = selected ?: status.dialogs.map { it.dialogId }.toSet()

    Panel("主动去重", close) {
        if (detail != null) {
            DedupDetail(vm, detail!!, status) { detail = null }
        } else {
            Description("只读取同账号、同大小视频的五处字节样本；已有 sample-v3 的视频不会重复读取。")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "网络：" + when (vm.previewNetwork) {
                        "all" -> "所有网络"
                        "wifi" -> "仅 Wi-Fi"
                        else -> "仅本机缓存"
                    },
                    Modifier.weight(1f), color = Hint, style = MaterialTheme.typography.bodySmall
                )
                if (vm.previewNetwork == "wifi") {
                    Checkbox(
                        checked = status.allowMetered,
                        onCheckedChange = { vm.dedup.allowMetered(it) },
                        modifier = Modifier.size(28.dp)
                    )
                    Text("本次允许移动数据", style = MaterialTheme.typography.bodySmall)
                }
            }
            Text(
                "预计最多读取 ${bytesLabel(status.bytesEstimate)} · 已采样约 ${bytesLabel(status.bytesRead)}" +
                    (if (status.bytesPerSecond > 0) " · 约 ${bytesLabel(status.bytesPerSecond)}/s" else ""),
                color = Hint, style = MaterialTheme.typography.bodySmall
            )
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("并发", color = Hint, style = MaterialTheme.typography.bodySmall)
                val running = status.phase == DedupPhase.RUNNING || status.phase == DedupPhase.PAUSED
                for (option in listOf(4, 8, 16, 32)) {
                    FilterChip(
                        selected = status.lanes == option,
                        onClick = { vm.dedup.chooseLanes(option) },
                        label = { Text("$option 路") },
                        enabled = !running
                    )
                }
            }
            if (status.loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(
                progress = { if (status.total > 0) status.checked.toFloat() / status.total else 0f },
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                if (status.loading) "正在统计各对话…"
                else "已检查 ${status.checked} / ${status.total} · 合并 ${status.merged} · " +
                    "失败 ${status.failed} · 待联网 ${status.waiting} · 跳过 ${status.skipped}",
                color = Ink, style = MaterialTheme.typography.bodyMedium
            )
            if (status.activeFiles > 0 && status.phase == DedupPhase.RUNNING) {
                Text(
                    "正在并行检查 ${status.activeFiles} 个文件" +
                        (if (status.effectiveLanes < status.lanes) "（来源变慢，已降至 ${status.effectiveLanes} 路）" else "") +
                        " · ${status.currentFileLabel}",
                    color = Hint, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (status.summary.isNotBlank()) {
                Text(status.summary, color = Hint, style = MaterialTheme.typography.bodySmall)
            }
            if (status.failed > 0 && status.lastFailure.isNotBlank()) {
                Text("最近失败：${status.lastFailure}", color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val running = status.phase == DedupPhase.RUNNING || status.phase == DedupPhase.PAUSED
                val scanning = source.busy
                Button(
                    onClick = { vm.dedup.start(scope, { source.busy }, sourceStatus = { source.status }) },
                    enabled = !running && !scanning && scope.isNotEmpty()
                ) { Text("开始") }
                if (status.phase == DedupPhase.RUNNING) {
                    TextButton(onClick = { vm.dedup.pause() }) { Text("暂停") }
                } else if (status.phase == DedupPhase.PAUSED) {
                    TextButton(onClick = { vm.dedup.resume() }) { Text("继续") }
                }
                if (running) {
                    TextButton(onClick = { vm.dedup.cancel() }) { Text("取消") }
                }
                if (status.failed > 0) {
                    TextButton(
                        onClick = { vm.dedup.retryFailed({ source.busy }, { source.status }) },
                        enabled = !running
                    ) { Text("只重试失败项") }
                }
            }
            if (source.busy && status.phase == DedupPhase.IDLE) {
                Text("目录正在更新，完成后即可开始去重" +
                    (if (source.status.isBlank()) "" else " · ${source.status}"),
                    color = Hint, style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = scope.isNotEmpty() && scope.containsAll(status.dialogs.map { it.dialogId }),
                    onCheckedChange = { checked ->
                        selected = if (checked) status.dialogs.map { it.dialogId }.toSet() else emptySet()
                    },
                    modifier = Modifier.size(28.dp)
                )
                Text("全选", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.weight(1f))
                Text("已选 ${scope.size} / ${status.dialogs.size}", color = Hint, style = MaterialTheme.typography.bodySmall)
            }
            if (status.phase == DedupPhase.DONE && status.pending == 0) {
                TextButton(onClick = openSimilar) { Text("查看剩余候选") }
            }
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 460.dp)) {
                items(status.dialogs, key = { it.dialogId }) { dialog ->
                    DedupDialogRow(
                        dialog = dialog,
                        selected = dialog.dialogId in scope,
                        running = status.phase == DedupPhase.RUNNING || status.phase == DedupPhase.PAUSED,
                        current = dialog.dialogId in status.activeDialogs,
                        onChecked = { checked ->
                            selected = if (checked) scope + dialog.dialogId else scope - dialog.dialogId
                        },
                        onOpen = { detail = dialog.dialogId }
                    )
                    HorizontalDivider(color = Layer)
                }
            }
        }
    }
}

@Composable
private fun DedupDialogRow(
    dialog: DedupDialog,
    selected: Boolean,
    running: Boolean,
    current: Boolean,
    onChecked: (Boolean) -> Unit,
    onOpen: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onOpen).heightIn(min = 62.dp).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = selected, onCheckedChange = onChecked, enabled = !running, modifier = Modifier.size(28.dp))
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Text(dialog.title.ifBlank { "对话" }, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val extra = buildList {
                if (dialog.merged > 0) add("合并 ${dialog.merged}")
                if (dialog.failed > 0) add("失败 ${dialog.failed}")
                if (dialog.waiting > 0) add("待联网 ${dialog.waiting}")
                if (dialog.skipped > 0) add("跳过 ${dialog.skipped}")
            }
            Text(
                "已检查 ${dialog.done}/${dialog.total}" +
                    (if (extra.isEmpty()) "" else " · " + extra.joinToString(" · ")),
                color = Hint, style = MaterialTheme.typography.bodySmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Text(
                if (dialog.lastChecked > 0) "最近检查 " + dateLabel(dialog.lastChecked) else "尚未检查",
                color = Hint, style = MaterialTheme.typography.bodySmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        val (label, color) = when {
            current && running -> "检查中" to Aqua
            dialog.failed > 0 -> "有失败" to MaterialTheme.colorScheme.error
            dialog.waiting > 0 -> "待联网" to Hint
            dialog.pending == 0 -> "已完成" to Aqua
            else -> "待处理" to Hint
        }
        Text(label, color = color, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun DedupDetail(vm: LibraryViewModel, dialogId: String, status: DedupRunState, back: () -> Unit) {
    val dialog = status.dialogs.firstOrNull { it.dialogId == dialogId }
    var expanded by remember(dialogId) { mutableStateOf(setOf("待处理")) }
    val files by backgroundValue(emptyList<DedupFile>(), dialogId, status.detailRevision) {
        vm.library.dedupFiles(dialogId)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = back) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回") }
        Heading(dialog?.title?.ifBlank { "对话" } ?: "对话", Modifier.weight(1f))
    }
    Text(
        "已检查 ${dialog?.done ?: 0}/${dialog?.total ?: 0} · 合并 ${dialog?.merged ?: 0} · " +
            "失败 ${dialog?.failed ?: 0} · 待联网 ${dialog?.waiting ?: 0} · 跳过 ${dialog?.skipped ?: 0}",
        color = Hint, style = MaterialTheme.typography.bodySmall
    )
    val groups = remember(files) {
        listOf(
            "待处理" to files.filter {
                it.state == DedupFileState.PENDING || it.state == DedupFileState.FAILED ||
                    it.state == DedupFileState.WAITING_NETWORK || it.state == DedupFileState.INTERRUPTED
            },
            "已完成" to files.filter { it.state == DedupFileState.CHECKED || it.state == DedupFileState.MERGED },
            "无需检查" to files.filter { it.state == DedupFileState.NO_PEERS },
            "已跳过" to files.filter { it.state == DedupFileState.SKIPPED }
        ).filter { it.second.isNotEmpty() }
    }
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
        for ((name, rows) in groups) {
            item(key = "$name-header") {
                Row(
                    Modifier.fillMaxWidth().clickable {
                        expanded = if (name in expanded) expanded - name else expanded + name
                    }.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("$name · ${rows.size}", Modifier.weight(1f), color = Ink)
                    Icon(
                        if (name in expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        null, tint = Hint
                    )
                }
                HorizontalDivider(color = Layer)
            }
            if (name in expanded) {
                items(rows, key = { name + it.fileId }) { file -> DedupFileRow(file) }
            }
        }
    }
}

@Composable
private fun DedupFileRow(file: DedupFile) {
    Column(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                file.video.caption.ifBlank {
                    file.video.fileName.ifBlank { file.video.chatName }
                },
                Modifier.weight(1f), color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Text(fileStateLabel(file.state), color = fileStateColor(file.state),
                style = MaterialTheme.typography.labelMedium)
        }
        Text(
            bytesLabel(file.video.size) + " · " + file.reason +
                (if (file.checkedAt > 0) " · " + dateLabel(file.checkedAt) else " · 未检查"),
            color = Hint, style = MaterialTheme.typography.bodySmall,
            maxLines = 2, overflow = TextOverflow.Ellipsis
        )
    }
    HorizontalDivider(color = Layer)
}

private fun fileStateLabel(state: DedupFileState) = when (state) {
    DedupFileState.PENDING -> "待处理"
    DedupFileState.CHECKED -> "已检查"
    DedupFileState.MERGED -> "已合并"
    DedupFileState.NO_PEERS -> "无需检查"
    DedupFileState.WAITING_NETWORK -> "待联网"
    DedupFileState.FAILED -> "读取失败"
    DedupFileState.INTERRUPTED -> "已中断"
    DedupFileState.SKIPPED -> "已跳过"
}

@Composable
private fun fileStateColor(state: DedupFileState): Color = when (state) {
    DedupFileState.MERGED -> Aqua
    DedupFileState.FAILED -> MaterialTheme.colorScheme.error
    else -> Hint
}

private fun bytesLabel(bytes: Long) = when {
    bytes >= 1024L * 1024 -> "%.1f MiB".format(bytes / 1048576.0)
    bytes >= 1024 -> "%.0f KiB".format(bytes / 1024.0)
    else -> "$bytes B"
}
