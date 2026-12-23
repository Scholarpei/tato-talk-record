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
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun DeskLists(vm: DesktopLibrary) {
    val targets = vm.saving
    val choosing = targets.isNotEmpty()
    val existing = remember(targets) { targets.map { vm.library.savedIn(it.video.fileId) } }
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
                if (editing == null && choosing) edits[id] = true
                editing = null
                name = ""
                error = ""
                vm.overview = vm.library.favorites()
                vm.synchronize()
            } catch (e: IllegalArgumentException) { error = e.message.orEmpty() }
            catch (_: Exception) { error = "收藏夹保存失败，请重试" }
        }) { Text(if (editing == null) "新建" else "保存") }
        if (editing != null) DeskIcon(Icons.Outlined.Close, "取消编辑") {
            editing = null
            name = ""
            error = ""
        }
    }
    if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
    LazyColumn(Modifier.heightIn(max = 216.dp)) {
        items(vm.lists, key = { it.id }) { list ->
            val initial = existing.count { list.id in it }
            val state = edits[list.id]?.let { if (it) ToggleableState.On else ToggleableState.Off }
                ?: when (initial) {
                    0 -> ToggleableState.Off
                    targets.size -> ToggleableState.On
                    else -> ToggleableState.Indeterminate
                }
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable {
                if (choosing) edits[list.id] = state != ToggleableState.On
                else {
                    vm.load(Browse(Filter.FAVORITE, listId = list.id))
                    vm.prompt = ""
                }
            }, verticalAlignment = Alignment.CenterVertically) {
                if (choosing) TriStateCheckbox(state, onClick = null, modifier = Modifier.padding(end = 14.dp))
                else Icon(Icons.Outlined.Folder, null, Modifier.padding(end = 12.dp), tint = Cyan)
                Text(list.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(list.count.toString(), color = Muted)
                if (!choosing && list.id != DEFAULT_LIST) {
                    DeskIcon(Icons.Outlined.Edit, "重命名") { editing = list; name = list.title }
                    DeskIcon(Icons.Outlined.DeleteOutline, "删除收藏夹") { deleting = list }
                }
            }
        }
    }
    if (choosing) Button(onClick = {
        try { vm.saveMemberships(targets, edits.toMap()) }
        catch (e: IllegalArgumentException) {
            vm.overview = vm.library.favorites()
            edits.keys.retainAll(vm.lists.map { it.id }.toSet())
            error = e.message.orEmpty()
        } catch (_: Exception) { error = "收藏保存失败，请重试" }
    }) { Text("完成") }
    deleting?.let { list ->
        Text("删除「" + list.title + "」？仅在这里收藏的视频会移到默认收藏。", fontSize = 13.sp)
        Row {
            TextButton(onClick = {
                try {
                    vm.library.deleteList(list.id)
                    vm.overview = vm.library.favorites()
                    if (editing?.id == list.id) { editing = null; name = "" }
                    vm.load(if (vm.filter.listId == list.id) vm.filter.copy(listId = "") else vm.filter)
                    vm.synchronize()
                } catch (_: Exception) { error = "删除收藏夹失败，请重试" }
                deleting = null
            }) { Text("确认删除") }
            TextButton(onClick = { deleting = null }) { Text("取消") }
        }
    }
}
