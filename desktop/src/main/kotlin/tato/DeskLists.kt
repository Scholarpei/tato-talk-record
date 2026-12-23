package tato

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun DeskLists(vm: DesktopLibrary) {
    val card = vm.selected
    val existing = remember(card) { card?.let { vm.library.savedIn(it.video.fileId) }.orEmpty() }
    val edits = remember { mutableStateMapOf<String, Boolean>() }
    var name by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<FavoriteList?>(null) }
    var deleting by remember { mutableStateOf<FavoriteList?>(null) }
    var error by remember { mutableStateOf("") }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(name, { name = it.take(50); error = "" }, Modifier.weight(1f), singleLine = true,
            label = { Text(if (editing == null) "新收藏夹名称" else "修改名称") })
        TextButton(enabled = name.isNotBlank(), onClick = {
            try {
                val id = vm.library.saveList(name, editing?.id)
                if (editing == null && card != null) edits[id] = true
                editing = null
                name = ""
                error = ""
                vm.lists = vm.library.lists()
            } catch (e: IllegalArgumentException) { error = e.message.orEmpty() }
        }) { Text(if (editing == null) "新建" else "保存") }
    }
    if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
    LazyColumn(Modifier.heightIn(max = 216.dp)) {
        items(vm.lists, key = { it.id }) { list ->
            val checked = edits[list.id] ?: (list.id in existing)
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable {
                if (card != null) edits[list.id] = !checked
                else {
                    vm.load(Browse(Filter.FAVORITE, listId = list.id))
                    vm.prompt = ""
                }
            }, verticalAlignment = Alignment.CenterVertically) {
                if (card != null) Checkbox(checked, onCheckedChange = { edits[list.id] = it })
                else Icon(Icons.Outlined.Folder, null, Modifier.padding(end = 12.dp), tint = Cyan)
                Text(list.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(list.count.toString(), color = Muted)
                if (card == null && list.id != DEFAULT_LIST) {
                    DeskIcon(Icons.Outlined.Edit, "重命名") { editing = list; name = list.title }
                    DeskIcon(Icons.Outlined.DeleteOutline, "删除收藏夹") { deleting = list }
                }
            }
        }
    }
    if (card != null) Button(onClick = {
        try { vm.saveMemberships(card, edits) }
        catch (e: IllegalArgumentException) { error = e.message.orEmpty() }
    }) { Text("完成") }
    deleting?.let { list ->
        Text("删除「" + list.title + "」？仅在这里收藏的视频会移到默认收藏。", fontSize = 13.sp)
        Row {
            TextButton(onClick = {
                vm.library.deleteList(list.id)
                vm.lists = vm.library.lists()
                if (editing == list) { editing = null; name = "" }
                if (vm.filter.listId == list.id) vm.load(Browse(Filter.FAVORITE))
                deleting = null
            }) { Text("确认删除") }
            TextButton(onClick = { deleting = null }) { Text("取消") }
        }
    }
}
