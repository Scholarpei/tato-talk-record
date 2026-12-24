package tato

import androidx.compose.foundation.*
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
import kotlinx.coroutines.*

@Composable
fun FavoriteTabs(vm: LibraryViewModel) {
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(vm.query.listId.isEmpty(), { vm.reload(vm.query.copy(listId = ""), true) },
            label = { Text("全部收藏  " + vm.favorites.total) })
        for (list in vm.favorites.lists) {
            FilterChip(vm.query.listId == list.id, { vm.reload(vm.query.copy(listId = list.id), true) },
                label = { Text(list.title + "  " + list.count, maxLines = 1) })
        }
        TextButton(onClick = { vm.manageLists = true }) { Text("＋ 新建") }
    }
}

@Composable
fun FavoriteSheet(vm: LibraryViewModel) {
    val targets = remember { vm.saving.orEmpty().distinctBy { it.groupId } }
    val choosing = targets.isNotEmpty()
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<FavoriteList?>(null) }
    var deleting by remember { mutableStateOf<FavoriteList?>(null) }
    var title by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var ready by remember { mutableStateOf(false) }
    val edits = remember { mutableStateMapOf<String, Boolean>() }
    var memberships by remember { mutableStateOf(emptyList<Set<String>>()) }
    suspend fun refresh() {
        val snapshot = withContext(Dispatchers.IO) {
            vm.library.favorites() to targets.map { vm.library.savedIn(it.video.fileId) }
        }
        vm.favorites = snapshot.first
        memberships = snapshot.second
        ready = true
    }
    fun close() { vm.saving = null; vm.manageLists = false }
    fun save() {
        if (!ready) return
        ready = false
        val old = editing
        scope.launch {
            try {
                val id = withContext(Dispatchers.IO) {
                    vm.library.saveList(title, old?.id).also { vm.app.enqueueSync() }
                }
                if (choosing && old == null) edits[id] = true
                title = ""
                error = ""
                editing = null
                refresh()
            } catch (e: IllegalArgumentException) {
                error = e.message.orEmpty()
                ready = true
            }
        }
    }

    LaunchedEffect(Unit) { refresh() }
    Panel(if (choosing) "收藏到" else "管理收藏夹", ::close) {
        if (choosing) Description("可同时选择多个收藏夹。双击视频可快速加入默认收藏。")
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(title, { title = it.take(50); error = "" }, modifier = Modifier.weight(1f),
                label = { Text(if (editing == null) "新收藏夹名称" else "修改名称") }, singleLine = true)
            TextButton(enabled = title.isNotBlank() && ready, onClick = ::save) {
                Text(if (editing == null) "新建" else "保存")
            }
            if (editing != null) Tool(Icons.Outlined.Close, "取消编辑") { editing = null; title = ""; error = "" }
        }
        if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
        LazyColumn(Modifier.heightIn(max = 390.dp)) {
            items(vm.favorites.lists, key = { it.id }) { list ->
                val initial = memberships.count { list.id in it }
                val state = edits[list.id]?.let { if (it) ToggleableState.On else ToggleableState.Off }
                    ?: when (initial) {
                        0 -> ToggleableState.Off
                        targets.size -> ToggleableState.On
                        else -> ToggleableState.Indeterminate
                    }
                Row(Modifier.fillMaxWidth().clickable(enabled = ready) {
                    if (choosing) edits[list.id] = state != ToggleableState.On
                    else {
                        vm.reload(Browse(Filter.FAVORITE, listId = list.id), true)
                        close()
                    }
                }.heightIn(min = 58.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (choosing) TriStateCheckbox(state, onClick = null, modifier = Modifier.padding(end = 16.dp))
                    else Icon(Icons.Outlined.Folder, null, Modifier.padding(end = 12.dp), tint = Aqua)
                    Column(Modifier.weight(1f)) {
                        Text(list.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Description(list.count.toString() + " 个视频")
                    }
                    if (!choosing && list.id != DEFAULT_LIST) {
                        Tool(Icons.Outlined.Edit, "重命名 " + list.title) { editing = list; title = list.title }
                        Tool(Icons.Outlined.DeleteOutline, "删除 " + list.title) { deleting = list }
                    }
                }
            }
        }
        if (choosing) {
            Button(onClick = {
                vm.updateLists(targets, edits.toMap())
                ready = false
            }, enabled = ready, modifier = Modifier.fillMaxWidth()) { Text("完成") }
        } else TextButton(onClick = ::close) { Text("完成") }
    }

    deleting?.let { list ->
        AlertDialog(onDismissRequest = { deleting = null }, containerColor = Layer,
            titleContentColor = Ink, textContentColor = Ink,
            title = { Text("删除「" + list.title + "」？") },
            text = { Text("只收藏在这里的视频将移入默认收藏，其他收藏夹中的视频会保留。") },
            confirmButton = { TextButton(onClick = {
                deleting = null
                scope.launch {
                    withContext(Dispatchers.IO) { vm.library.deleteList(list.id); vm.app.enqueueSync() }
                    if (editing?.id == list.id) { editing = null; title = "" }
                    refresh()
                    vm.reload(if (vm.query.listId == list.id) vm.query.copy(listId = "") else vm.query)
                }
            }) { Text("删除") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } })
    }
}
