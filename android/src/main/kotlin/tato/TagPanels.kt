package tato

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun TagChoices(vm: LibraryViewModel, text: String, single: Boolean = false, change: (String) -> Unit) {
    val names by backgroundValue(emptyList<String>(), vm.tagRevision) { vm.library.tagCounts().keys.toList() }
    if (names.isEmpty()) return
    val selected = remember(text) { parseTags(text) }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(names, key = { it }) { name ->
            FilterChip(name in selected, {
                val next = when {
                    name in selected -> selected - name
                    single -> setOf(name)
                    else -> selected + name
                }
                change(next.joinToString(","))
            }, label = { Text(name) })
        }
    }
}

@Composable
internal fun BatchTags(vm: LibraryViewModel, selected: List<Card>, close: () -> Unit, done: () -> Unit) {
    var text by remember { mutableStateOf("") }
    val enabled = !vm.savingTags && parseTags(text).isNotEmpty()
    Panel("批量编辑标签", close) {
        Description("已选 ${selected.distinctBy { it.groupId }.size} 个内容，其他标签会保留。")
        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("标签，用逗号分隔") })
        TagChoices(vm, text) { text = it }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button({ vm.changeTags(selected, text, true, done) }, enabled = enabled) { Text("批量添加") }
            OutlinedButton({ vm.changeTags(selected, text, false, done) }, enabled = enabled) { Text("批量移除") }
        }
    }
}

@Composable
internal fun TagManager(vm: LibraryViewModel, close: () -> Unit, browse: (String) -> Unit) {
    val counts by backgroundValue<Map<String, Int>?>(null, vm.tagRevision) { vm.library.tagCounts() }
    var editing by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<String?>(null) }
    var text by remember { mutableStateOf("") }
    val name = text.trim()
    val error = when {
        name.any { it == ',' || it == '，' || it.isISOControl() } -> "请输入单个标签名"
        name != editing && name in counts.orEmpty() -> "已有同名标签"
        else -> null
    }
    fun edit(tag: String?) {
        editing = tag
        text = tag.orEmpty()
    }
    Panel("标签管理", close) {
        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(if (editing == null) "新标签" else "重命名「$editing」") }, isError = error != null)
        if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.manageTag(editing, name) { edit(null) } },
                enabled = counts != null && !vm.savingTags && name.isNotEmpty() && name != editing && error == null) {
                Text(if (editing == null) "创建标签" else "保存名称")
            }
            if (editing != null) TextButton({ edit(null) }) { Text("取消") }
        }
        when {
            counts == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            counts.isNullOrEmpty() -> Description("创建后，可在视频长按菜单或多选工具栏中添加标签。")
            else -> {
                Description("点按标签查看对应视频，数量按内容去重。")
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(counts.orEmpty().toList(), key = { it.first }) { (tag, count) ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).clickable(enabled = count > 0) { browse(tag) }
                                .padding(vertical = 8.dp)) {
                                Text(tag, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Description("$count 个内容")
                            }
                            Tool(Icons.Outlined.Edit, "重命名标签 $tag") { edit(tag) }
                            Tool(Icons.Outlined.DeleteOutline, "移除标签 $tag") { removing = tag }
                        }
                    }
                }
            }
        }
    }
    removing?.let { tag ->
        AlertDialog(onDismissRequest = { removing = null }, containerColor = Layer,
            title = { Text("移除「$tag」？") },
            text = { Text("将从 ${counts?.get(tag) ?: 0} 个内容中移除此标签，视频和其他标签会保留。") },
            confirmButton = {
                TextButton(onClick = {
                    vm.manageTag(tag, null) {
                        removing = null
                        if (editing == tag) edit(null)
                    }
                }, enabled = !vm.savingTags) { Text("确认移除") }
            },
            dismissButton = { TextButton({ removing = null }) { Text("取消") } })
    }
}
