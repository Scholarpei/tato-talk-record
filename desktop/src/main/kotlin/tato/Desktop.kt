package tato

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.*
import java.awt.Frame
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*

val Back = Color(0xFF10151F)
val Side = Color(0xFF161E2B)
val Panel = Color(0xFF212D40)
val Cyan = Color(0xFF70D6E5)
val MainText = Color(0xFFF4F7FB)
val Muted = Color(0xFFADBDCF)

fun main(arguments: Array<String>) {
    val base = System.getenv("TATO_RECORD_DIR")?.let(::File)
        ?: File(System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"), "TatoRecord")
    require(base.isAbsolute && !base.path.startsWith("\\\\")) {
        "TATO_RECORD_DIR 必须是本地绝对路径，不能指向网络共享"
    }
    val store = DesktopStore(base.canonicalFile)
    try {
        application {
            val scope = rememberCoroutineScope()
            val vm = remember { DesktopLibrary(store, scope) }
            val state = rememberWindowState(width = 1280.dp, height = 820.dp)
            val searchFocus = remember { FocusRequester() }
            var editing by remember { mutableStateOf(false) }
            val down = remember { mutableSetOf<Key>() }
            LaunchedEffect(vm.fullscreen) {
                if (vm.fullscreen) state.placement = WindowPlacement.Fullscreen
                else if (state.placement == WindowPlacement.Fullscreen) state.placement = WindowPlacement.Floating
            }
            Window(title = "映迹  ·  Tato Talk Record", state = state, onCloseRequest = ::exitApplication,
                onPreviewKeyEvent = { event ->
                    val key = event.key
                    if (event.type == KeyEventType.KeyUp) {
                        down.remove(key)
                        false
                    } else if (editing || vm.prompt.isNotEmpty()) false
                    else if (key == Key.Escape && vm.chosen.isNotEmpty() && vm.playerIndex < 0) {
                        vm.chosen.clear()
                        true
                    }
                    else if (event.isCtrlPressed && key == Key.F && vm.playerIndex < 0) {
                        searchFocus.requestFocus()
                        true
                    } else if (vm.playerIndex >= 0 && !event.isCtrlPressed && !event.isAltPressed &&
                        !event.isMetaPressed && !event.isShiftPressed) {
                        if (down.add(key)) shortcut(vm, key) else true
                    } else false
                }) {
                LaunchedEffect(Unit) {
                    vm.load()
                    arguments.firstOrNull()?.let(::File)?.takeIf { it.isFile }?.let { vm.file(it) }
                    while (isActive) {
                        vm.synchronize()
                        delay(30000)
                    }
                }
                MaterialTheme(colorScheme = darkColorScheme(
                    primary = Cyan, onPrimary = Back, background = Back, onBackground = MainText,
                    surface = Side, surfaceVariant = Panel, onSurface = MainText, onSurfaceVariant = Muted,
                    secondaryContainer = Panel, onSecondaryContainer = Cyan, surfaceContainerHigh = Panel
                )) {
                    CompositionLocalProvider(LocalContentColor provides MainText) {
                        Box(Modifier.fillMaxSize().background(Back)) {
                            DesktopWall(vm, window, searchFocus) { editing = it }
                            if (vm.playerIndex >= 0) DesktopPlayer(vm)
                            if (vm.prompt.isNotEmpty()) DeskDialog(vm, window)
                        }
                    }
                }
            }
        }
    } finally { store.close() }
}

private fun shortcut(vm: DesktopLibrary, key: Key): Boolean {
    val card = vm.cards.getOrNull(vm.playerIndex) ?: return false
    when (key) {
        Key.Escape -> if (vm.fullscreen) vm.fullscreen = false else vm.leavePlayer()
        Key.Spacebar -> vm.mpv?.toggle()
        Key.A -> vm.advance(-1)
        Key.D -> vm.advance(1)
        Key.S -> vm.action(card, Action.DISLIKE)
        Key.W -> vm.action(card, Action.WATCH)
        Key.U -> vm.action(card, Action.RESET)
        Key.F -> vm.fullscreen = !vm.fullscreen
        Key.DirectionLeft -> vm.mpv?.seek((vm.elapsed - 5000).coerceAtLeast(0))
        Key.DirectionRight -> vm.mpv?.seek(vm.elapsed + 5000)
        Key.DirectionUp -> vm.mpv?.command("add", "volume", "5")
        Key.DirectionDown -> vm.mpv?.command("add", "volume", "-5")
        else -> return false
    }
    return true
}

@Composable
fun DeskButton(icon: ImageVector, title: String, selected: Boolean = false, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
        .background(if (selected) Panel else Color.Transparent)
        .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(19.dp), tint = if (selected) Cyan else Muted)
        Spacer(Modifier.width(12.dp))
        Text(title, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (selected) Cyan else MainText)
    }
}

@Composable
fun DeskIcon(icon: ImageVector, label: String, onClick: () -> Unit) {
    IconButton(onClick) { Icon(icon, label, tint = Muted, modifier = Modifier.size(21.dp)) }
}

private val sidebar = listOf(
    Filter.ALL to Icons.Outlined.VideoLibrary, Filter.RESUME to Icons.Outlined.History,
    Filter.FAVORITE to Icons.Outlined.BookmarkBorder, Filter.LATER to Icons.Outlined.Schedule,
    Filter.HISTORY to Icons.Outlined.PlayCircleOutline, Filter.SKIPPED to Icons.Outlined.VisibilityOff
)

@Composable
private fun Navigation(vm: DesktopLibrary, window: Frame?) {
    Column(Modifier.width(218.dp).fillMaxHeight().background(Side).padding(12.dp)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.VideoLibrary, null, Modifier.size(32.dp), tint = Cyan)
            Spacer(Modifier.width(10.dp))
            Text("映迹", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(14.dp))
        LazyColumn(Modifier.weight(1f)) {
            items(sidebar) { (filter, icon) ->
                val selected = vm.filter.dialogs.isEmpty() && vm.filter.filter == filter && vm.filter.listId.isEmpty()
                val label = when (filter) {
                    Filter.ALL -> "全部视频"
                    Filter.FAVORITE -> "全部收藏  " + vm.overview.total
                    else -> filter.label
                }
                DeskButton(icon, label, selected) {
                    vm.load(Browse(filter))
                }
            }
            item { HorizontalDivider(Modifier.padding(vertical = 10.dp), color = Panel) }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("收藏夹", Modifier.weight(1f).padding(start = 14.dp), color = Muted, fontSize = 12.sp)
                    DeskIcon(Icons.Outlined.CreateNewFolder, "新建或管理收藏夹") { vm.favorites() }
                }
            }
            items(vm.lists, key = { it.id }) { list ->
                DeskButton(Icons.Outlined.Folder, list.title + "  " + list.count, vm.filter.listId == list.id) {
                    vm.load(Browse(Filter.FAVORITE, listId = list.id))
                }
            }
            item { Text("对话和分组", Modifier.padding(start = 14.dp, top = 12.dp, bottom = 8.dp), color = Muted, fontSize = 12.sp) }
            items(vm.groups) { group ->
                DeskButton(Icons.Outlined.Folder, group.title, group.dialogs == vm.filter.dialogs && !vm.filter.byDialog) {
                    vm.load(Browse(dialogs = group.dialogs))
                }
            }
            items(vm.dialogs) { dialog ->
                DeskButton(Icons.Outlined.Forum, dialog.title + "  " + dialog.fresh,
                    vm.filter.byDialog && dialog.id in vm.filter.dialogs) {
                    vm.load(Browse.dialog(dialog.id))
                }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp), color = Panel)
        DeskButton(Icons.Outlined.Add, "导入目录或视频") {
            vm.pick(window, "选择 JSON、JSONL 或视频文件") { vm.file(it) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            DeskIcon(Icons.Outlined.SmartToy, "Tato 机器人") { vm.prompt = "bot" }
            DeskIcon(Icons.Outlined.CloudSync, "同步与备份") { vm.prompt = "sync" }
            DeskIcon(Icons.Outlined.Settings, "播放器和缓存") { vm.prompt = "mpv" }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun DesktopWall(vm: DesktopLibrary, window: Frame?, focus: FocusRequester, editing: (Boolean) -> Unit) {
    val grid = rememberLazyStaggeredGridState()
    val query = vm.filter
    var search by remember { mutableStateOf("") }
    var context by remember { mutableStateOf<Card?>(null) }
    val queueActive = vm.playerIndex >= 0
    LaunchedEffect(search) {
        delay(220)
        if (search != vm.filter.text) vm.load(vm.filter.copy(text = search.trim()))
    }
    LaunchedEffect(query.text) { search = query.text }
    LaunchedEffect(query) { if (vm.cards.isNotEmpty()) grid.scrollToItem(0) }
    LaunchedEffect(grid) {
        snapshotFlow { (grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) to vm.cards.size }
            .collect { (last, size) -> if (size > 0 && last >= size - 20) vm.load(append = true) }
    }
    Row(Modifier.fillMaxSize()) {
        Navigation(vm, window)
        Column(Modifier.weight(1f).fillMaxHeight().padding(horizontal = 26.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 18.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(search, { search = it }, Modifier.weight(1f).focusRequester(focus)
                    .onFocusChanged { editing(it.isFocused) }, singleLine = true,
                    placeholder = { Text("搜索文件名、视频说明或对话") },
                    leadingIcon = { Icon(Icons.Outlined.Search, null) },
                    trailingIcon = { if (search.isNotBlank()) DeskIcon(Icons.Outlined.Clear, "清空搜索") { search = "" } })
                DeskIcon(Icons.Outlined.CalendarMonth, "日期与筛选") { vm.prompt = "filters" }
                DeskIcon(Icons.Outlined.Refresh, "刷新") { vm.load() }
                FilledTonalButton(onClick = { vm.synchronize(true) }) { Text("同步") }
            }
            val title = when {
                query.listId.isNotEmpty() -> vm.lists.find { it.id == query.listId }?.title ?: "收藏夹"
                query.byDialog -> vm.dialogs.find { it.id in query.dialogs }?.title ?: "对话"
                query.dialogs.isNotEmpty() -> vm.groups.find { it.dialogs == query.dialogs }?.title ?: "分组"
                query.filter == Filter.ALL -> "全部视频"
                else -> query.filter.label
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontSize = 25.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(vm.status, color = Muted, fontSize = 12.sp, maxLines = 1)
                vm.indexJob?.let { job -> TextButton(onClick = { job.cancel() }) { Text("暂停") } }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                if (vm.chosen.isNotEmpty()) {
                    DeskIcon(Icons.Outlined.Close, "取消多选") { vm.chosen.clear() }
                    Text("已选 " + vm.chosen.size + " 个视频", Modifier.weight(1f))
                    Button(onClick = { vm.favorites(vm.chosen.values) }) { Text("收藏到…") }
                } else {
                    listOf(Filter.ALL, Filter.FRESH, Filter.SEEN).forEach { filter ->
                        FilterChip(selected = query.watchFilter == filter, onClick = { vm.load(query.byWatch(filter)) },
                            label = { Text(filter.label) })
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = {
                        vm.previewMode = !vm.previewMode
                        vm.library.set("previews", if (vm.previewMode) "all" else "hover")
                    }) { Text(if (vm.previewMode) "动态封面墙" else "悬停预览") }
                    DeskIcon(Icons.Outlined.GridView, "切换密度") {
                        vm.cellSize = if (vm.cellSize >= 248) 148f else vm.cellSize + 50
                        vm.library.set("cell", vm.cellSize.toString())
                    }
                    Button(enabled = vm.cards.isNotEmpty(), onClick = {
                        vm.continuous = true
                        vm.play(grid.firstVisibleItemIndex)
                    }) { Text("连续播放") }
                }
            }
            Spacer(Modifier.height(14.dp))
            if (vm.cards.isEmpty()) {
                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Icon(Icons.Outlined.VideoLibrary, null, Modifier.size(58.dp), tint = Cyan)
                    Spacer(Modifier.height(18.dp))
                    Text(if (vm.dialogs.isEmpty()) "添加你的第一组视频" else "没有匹配的视频", fontSize = 21.sp)
                    Spacer(Modifier.height(20.dp))
                    when {
                        vm.dialogs.isEmpty() -> Button(onClick = {
                            vm.pick(window, "导入视频库") { vm.file(it) }
                        }) { Text("导入目录或视频") }
                        query != query.clearFilters() -> Button(onClick = { vm.load(query.clearFilters()) }) { Text("清除筛选") }
                        query.filter == Filter.FAVORITE -> Button(onClick = { vm.favorites() }) { Text("管理收藏夹") }
                        else -> Button(onClick = { vm.load(Browse()) }) { Text("全部视频") }
                    }
                }
            } else {
                LazyVerticalStaggeredGrid(StaggeredGridCells.Adaptive(vm.cellSize.dp), state = grid,
                    verticalItemSpacing = 16.dp, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    itemsIndexed(vm.cards, key = { _, card -> card.video.rowId }) { i, card ->
                        val selected = card.groupId in vm.chosen
                        val outline = if (selected) Modifier.border(2.dp, Cyan, RoundedCornerShape(8.dp)) else Modifier
                        Column(outline.pointerInput(card.video.rowId) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) context = card
                                }
                            }
                        }.clickable {
                            when {
                                selected -> vm.chosen.remove(card.groupId)
                                vm.chosen.isNotEmpty() -> vm.chosen[card.groupId] = card
                                else -> { vm.continuous = false; vm.play(i) }
                            }
                        }) {
                            DeskPoster(vm, card, !queueActive && vm.chosen.isEmpty() && !grid.isScrollInProgress)
                            Text(card.video.caption.ifBlank { card.video.fileName.ifBlank { card.video.chatName } },
                                modifier = Modifier.padding(top = 6.dp), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(card.video.chatName + " · " + desktopDate(card.video.sent),
                                color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            DropdownMenu(context?.video?.rowId == card.video.rowId, { context = null }) {
                                DropdownMenuItem(text = { Text(if (card.favorite) "编辑收藏夹" else "收藏到…") }, onClick = {
                                    context = null
                                    vm.favorites(listOf(card))
                                })
                                DropdownMenuItem(text = { Text(if (selected) "取消选择" else "多选") }, onClick = {
                                    context = null
                                    if (selected) vm.chosen.remove(card.groupId) else vm.chosen[card.groupId] = card
                                })
                                for ((label, action) in listOf("标为已看" to Action.WATCH, "标为未看" to Action.RESET,
                                    "不感兴趣" to Action.DISLIKE,
                                    (if (card.later) "移出稍后看" else "稍后看") to Action.LATER)) {
                                    DropdownMenuItem(text = { Text(label) }, onClick = {
                                        vm.action(card, action, when (action) {
                                            Action.LATER -> !card.later
                                            else -> true
                                        })
                                        context = null
                                    })
                                }
                                DropdownMenuItem(text = { Text("查看来源") }, onClick = {
                                    vm.selected = card; vm.prompt = "sources"; context = null
                                })
                            }
                        }
                    }
                }
            }
        }
    }
}

fun desktopDate(time: Long): String = if (time == 0L) "未知日期"
    else Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ISO_LOCAL_DATE)
