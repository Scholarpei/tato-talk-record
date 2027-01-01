package tato

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.staggeredgrid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil.compose.AsyncImage
import java.time.*
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.abs

fun dateLabel(time: Long): String = if (time == 0L) "未知日期" else
    Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy 年 M 月 d 日"))

fun updateTimeLabel(time: Long): String = if (time == 0L) "尚未索引" else {
    val zoned = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())
    val pattern = if (zoned.year == LocalDate.now().year) "M 月 d 日 HH:mm" else "yyyy 年 M 月 d 日 HH:mm"
    zoned.format(DateTimeFormatter.ofPattern(pattern))
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun Wall(vm: LibraryViewModel, grid: LazyStaggeredGridState, saved: Boolean, covered: Boolean, open: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val query = vm.query
    val source = androidx.lifecycle.viewmodel.compose.viewModel<TatoSourceViewModel>()
    val dateRange = query.dateRange()
    val pending = dateRange?.let { range ->
        source.tasks.values.toList().inScope(query).firstOrNull { it.pending(range, System.currentTimeMillis()) }
    }
    val cards = vm.cards
    var menu by remember { mutableStateOf<Card?>(null) }
    var filterSheet by remember { mutableStateOf(false) }
    var calendar by remember { mutableStateOf(false) }
    var sourceMenu by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf(query.text) }
    val chosen = remember { mutableStateMapOf<String, Card>() }
    var editingTags by remember { mutableStateOf(false) }
    var active by remember { mutableStateOf(emptySet<Int>()) }
    var visibleRows by remember { mutableStateOf(emptySet<String>()) }
    var menuMode by remember { mutableStateOf(false) }
    val inFront = !covered && chosen.isEmpty() && menu == null && !filterSheet && !sourceMenu &&
        vm.saving == null && !vm.manageLists && !calendar
    val isScrolling = grid.isScrollInProgress
    val previewClock = rememberPreviewClock(inFront && !isScrolling && active.isNotEmpty() && vm.playback == null)
    val owner = LocalLifecycleOwner.current
    val first by remember(grid) { derivedStateOf { grid.firstVisibleItemIndex } }
    val latestGrid by rememberUpdatedState(grid)
    DisposableEffect(owner, vm) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                vm.cancelPosterPrefetch()
                vm.app.previewQueue.updateWindow(emptyList(), false)
            }
                Lifecycle.Event.ON_RESUME -> vm.resumePosterPrefetch()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            vm.cancelPosterPrefetch()
            vm.app.previewQueue.updateWindow(emptyList(), false)
        }
    }
    DisposableEffect(saved, query) {
        onDispose {
            if (!saved && vm.query == query) vm.rememberPosition(latestGrid.firstVisibleItemIndex)
        }
    }
    LaunchedEffect(first, vm.wallReady, isScrolling, query) {
        if (!saved && !isScrolling && vm.wallReady) {
            delay(650)
            vm.rememberPosition(first)
        }
    }
    LaunchedEffect(query.text) { if (!searching) search = query.text }
    LaunchedEffect(search) {
        if (searching && search != query.text) {
            delay(250)
            vm.reload(vm.query.copy(text = search), true)
        }
    }
    DisposableEffect(grid, vm) {
        onDispose {
            vm.app.previewQueue.updateWindow(emptyList(), false)
        }
    }
    LaunchedEffect(grid, inFront, vm.playback) {
        snapshotFlow {
            val layout = grid.layoutInfo
            val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
            val ordered = layout.visibleItemsInfo.sortedBy { abs(it.offset.y + it.size.height / 2 - center) }
                .mapNotNull { item -> (item.key as? String) }
            ordered to grid.isScrollInProgress
        }.distinctUntilChanged().collect { (rowIds, scrollingNow) ->
            vm.visibleWallRows(rowIds)
            val windowReady = inFront && !scrollingNow && vm.playback == null
            // Always report the real visible keys, even mid-scroll, so visible work is queued now
            // and starts as soon as the scroll settles instead of being treated as off-screen.
            vm.app.previewQueue.updateWindow(rowIds, windowReady)
            visibleRows = if (windowReady) rowIds.toSet() else emptySet()
        }
    }
    LaunchedEffect(grid) {
        snapshotFlow {
            val index = grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            index to cards.size
        }.distinctUntilChanged().collect { (index, size) ->
            if (size > 0 && index >= size - 18) vm.more()
        }
    }
    LaunchedEffect(inFront, isScrolling, vm.mode, vm.dynamicPreviewCount, cards.size, vm.columns, vm.refreshId,
        vm.previewNetwork, vm.playback) {
        active = emptySet()
        vm.cancelPosterPrefetch()
        if (!inFront || isScrolling) {
            val visibleKeys = grid.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? String }
            vm.app.previewQueue.updateWindow(visibleKeys, false, emptyList())
            return@LaunchedEffect
        }
        delay(300)
        val info = grid.layoutInfo
        val center = (info.viewportStartOffset + info.viewportEndOffset) / 2
        val visible = info.visibleItemsInfo.sortedBy { abs(it.offset.y + it.size.height / 2 - center) }
        val allKeys = visible.mapNotNull { it.key as? String }
        val activeIndices = when (vm.mode) {
            ViewMode.SMART -> visible.take(vm.dynamicPreviewCount).map { it.index }
            ViewMode.MOTION -> visible.map { it.index }
            ViewMode.OFF -> emptyList()
        }
        val motionKeys = visible.filter { it.index in activeIndices }.mapNotNull { it.key as? String }
        vm.app.previewQueue.updateWindow(allKeys, vm.playback == null, motionKeys)
        active = activeIndices.toSet()
        info.visibleItemsInfo.maxOfOrNull { it.index }?.let { vm.prefetchPosters(it + 1) }
    }
    // Finish the current comparison across scroll events. Keep only the newest
    // visible and prefetched poster window while a transfer is in progress.
    LaunchedEffect(grid, owner, inFront, query, vm.previewNetwork, vm.catalogVersion, vm.columns) {
        if (!inFront) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow {
                if (grid.isScrollInProgress) return@snapshotFlow emptyList<Video>()
                val visible = grid.layoutInfo.visibleItemsInfo.map { it.index }
                val next = (visible.maxOrNull() ?: -1) + 1
                if (!vm.wallReady || next == 0) emptyList()
                else visible.mapNotNull { cards.getOrNull(it)?.video } + vm.posterWindow(next).map { it.video }
            }.conflate().collect { vm.comparePosterSamples(it) }
        }
    }
    BackHandler(chosen.isNotEmpty() || searching) {
        if (chosen.isNotEmpty()) chosen.clear() else {
            searching = false
            search = ""
            vm.reload(query.copy(text = ""), true)
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (chosen.isNotEmpty()) {
                Tool(Icons.Outlined.Close, "取消") { chosen.clear() }
                Text("已选 " + chosen.values.distinctBy { it.groupId }.size + " 个内容",
                    Modifier.weight(1f), color = Ink)
                Tool(Icons.Outlined.DoneAll, "标为已看") { vm.act(chosen.values.toList(), Action.WATCH); chosen.clear() }
                Tool(Icons.Outlined.VisibilityOff, "不感兴趣") { vm.act(chosen.values.toList(), Action.DISLIKE); chosen.clear() }
                Tool(Icons.Outlined.BookmarkAdd, "收藏到…") { vm.saving = chosen.values.toList(); chosen.clear() }
                Tool(Icons.AutoMirrored.Outlined.Label, "批量编辑标签") { editingTags = true }
            } else {
                if (searching) {
                    OutlinedTextField(search, { search = it }, singleLine = true,
                        placeholder = { Text("说明、文件名、对话、发送者") }, modifier = Modifier.weight(1f),
                        trailingIcon = { Tool(Icons.Outlined.Close, "关闭搜索") {
                            searching = false; search = ""; vm.reload(query.copy(text = ""), true)
                        } })
                } else {
                    val label = when {
                        saved -> "我的收藏"
                        query.dialogs.isEmpty() -> "全部对话"
                        query.byDialog && query.dialogs.size == 1 -> vm.dialogs.find { it.id in query.dialogs }?.title ?: "当前对话"
                        else -> vm.groups.find { it.dialogs == query.dialogs }?.title ?: "分组"
                    }
                    Row(Modifier.weight(1f).clickable { if (saved) vm.manageLists = true else sourceMenu = true }, verticalAlignment = Alignment.CenterVertically) {
                        Text(label, fontSize = 21.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, color = Ink,
                            modifier = Modifier.weight(1f, fill = false))
                        Icon(Icons.Outlined.ExpandMore, if (saved) "切换收藏夹" else "切换对话", tint = Hint)
                    }
                    Tool(Icons.Outlined.Search, "搜索") { searching = true }
                    Tool(Icons.Outlined.CalendarMonth, "日期", if (query.since > 0) Aqua else Ink) {
                        calendar = true
                    }
                }
                Tool(Icons.Outlined.Tune, "筛选", if (query.watched != null || query.tag.isNotBlank()) Aqua else Ink) { filterSheet = true }
                if (saved) Tool(Icons.Outlined.CreateNewFolder, "管理收藏夹", Aqua) { vm.manageLists = true }
                else Tool(Icons.Outlined.Add, "添加 Tato 对话", Aqua) { open("add") }
            }
        }

        val filters = if (saved) listOf(Filter.FAVORITE, Filter.LATER) else
            listOf(Filter.ALL, Filter.FRESH, Filter.SEEN, Filter.RESUME, Filter.HISTORY, Filter.SKIPPED)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            if (query.tag.isNotBlank()) {
                Text("#" + query.tag + " ×", color = Aqua, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 160.dp).clickable { vm.reload(query.copy(tag = ""), true) }
                        .padding(vertical = 6.dp))
            }
            filters.forEach { f ->
                    Column(Modifier.clickable { vm.reload(query.copy(filter = f, listId = "", watched = null), true) }.padding(top = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(f.label, color = if (f == query.filter) Aqua else Hint,
                        fontWeight = if (f == query.filter) FontWeight.Bold else FontWeight.Normal)
                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.width(24.dp).height(3.dp).background(if (f == query.filter) Aqua else Color.Transparent))
                }
            }
        }
        HorizontalDivider(color = Layer)
        vm.indexing?.let { status ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("索引 " + status.scanned + " / " + status.total + " · 更新 " + status.updated,
                    Modifier.weight(1f), color = Hint, fontSize = 12.sp)
                TextButton(onClick = { vm.cancelTask() }) { Text("暂停") }
            }
            LinearProgressIndicator(progress = { status.scanned.toFloat() / status.total.coerceAtLeast(1) },
                modifier = Modifier.fillMaxWidth())
        }
        if (saved && query.filter == Filter.FAVORITE) FavoriteTabs(vm)
        Row(Modifier.fillMaxWidth().heightIn(min = 45.dp).padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val whenSent = cards.getOrNull(first)?.video?.sent ?: 0L
            val dateText = when {
                vm.anchor != null -> "↑ 回到开头"
                query.since > 0 && dateLabel(query.since) != dateLabel(query.until - 1) -> "日期范围 ×"
                query.since > 0 -> dateLabel(query.since) + " ×"
                whenSent == 0L -> "视频库"
                else -> dateLabel(whenSent)
            }
            Text(dateText,
                Modifier.weight(1f).clickable(enabled = query.since > 0 || vm.anchor != null) {
                    if (vm.anchor != null) vm.reload(query, true) else vm.date(null)
                },
                color = Hint, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Box {
                TextButton(onClick = { menuMode = true }) {
                    Text(when (vm.mode) {
                        ViewMode.SMART -> "智能预览"
                        ViewMode.MOTION -> "动态封面墙"
                        ViewMode.OFF -> "关闭预览"
                    }, fontSize = 13.sp)
                    Icon(Icons.Outlined.ExpandMore, null, Modifier.size(16.dp))
                }
                DropdownMenu(menuMode, { menuMode = false }) {
                    DropdownMenuItem(text = { Text("智能预览") }, onClick = { vm.switchMode(ViewMode.SMART); menuMode = false })
                    DropdownMenuItem(text = { Text("动态封面墙") }, onClick = { vm.switchMode(ViewMode.MOTION); menuMode = false })
                    DropdownMenuItem(text = { Text("关闭预览") }, onClick = { vm.switchMode(ViewMode.OFF); menuMode = false })
                }
            }
            Tool(Icons.Outlined.PlayCircleOutline, "连续播放") {
                if (cards.isNotEmpty()) vm.playback = QueueState(first, true)
            }
            Tool(Icons.Outlined.Refresh, "刷新") { vm.reload() }
        }

        if (vm.newVideos) TextButton(onClick = { vm.reload(query, true) }) { Text("有新视频，点击刷新") }
        if (pending != null) Text("待索引 · " + pending.summary(),
            Modifier.padding(horizontal = 14.dp), color = Hint, fontSize = 12.sp)
        if (!vm.loaded || vm.loading && cards.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        } else if (cards.isEmpty()) {
            val initial = vm.dialogs.isEmpty() && !saved && dateRange == null
            val filtered = query != query.clearFilters()
            val later = query.filter == Filter.LATER
            Column(Modifier.fillMaxSize().padding(horizontal = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Icon(if (initial) Icons.Outlined.VideoLibrary else Icons.Outlined.FilterAltOff, null,
                    Modifier.size(52.dp), tint = Aqua)
                Spacer(Modifier.height(18.dp))
                Heading(when {
                    pending != null -> "待索引"
                    dateRange != null -> "所选日期没有匹配的视频"
                    initial -> "添加你的第一组视频"
                    filtered -> "没有匹配的视频"
                    later -> "还没有稍后看的视频"
                    saved && query.listId.isNotBlank() -> "这个收藏夹还是空的"
                    saved -> "还没有收藏"
                    else -> "没有匹配的视频"
                })
                Text(when {
                    pending != null -> "可在 Tato 对话中查看进度或重试。"
                    initial -> "从聊天导出目录、系统分享或机器人开始。"
                    filtered -> "试试更换日期、关键词或观看状态。"
                    later -> "长按视频，选择「稍后看」。"
                    saved -> "播放时点收藏，或长按视频选择收藏夹。"
                    else -> "可以更换日期、对话或观看状态。"
                },
                    color = Hint, modifier = Modifier.padding(vertical = 12.dp), fontSize = 14.sp)
                when {
                    initial -> Button(onClick = { open("source") }) { Text("选择来源") }
                    filtered -> Button(onClick = {
                        searching = false
                        search = ""
                        vm.reload(query.clearFilters(), true)
                    }) { Text("清除筛选") }
                    saved && !later -> Button(onClick = { vm.manageLists = true }) { Text("管理收藏夹") }
                    !saved -> Button(onClick = { vm.reload(Browse(), true) }) { Text("全部视频") }
                }
                if (initial) TextButton(onClick = { open("sync") }) { Text("从同步服务器恢复") }
            }
        } else {
            LazyVerticalStaggeredGrid(
                columns = StaggeredGridCells.Fixed(vm.columns), state = grid,
                modifier = Modifier.fillMaxSize().pointerInput(vm.columns, grid) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        var scale = 1f
                        do {
                            val event = awaitPointerEvent()
                            if (event.changes.count { it.pressed } >= 2) {
                                scale *= event.calculateZoom()
                                event.changes.forEach { it.consume() }
                                if (scale > 1.20f || scale < 0.83f) {
                                    val anchor = grid.firstVisibleItemIndex
                                    vm.changeColumns(vm.columns + if (scale > 1f) -1 else 1)
                                    scope.launch { grid.scrollToItem(anchor) }
                                    break
                                }
                            }
                        } while (event.changes.any { it.pressed })
                    }
                }, contentPadding = PaddingValues(horizontal = 5.dp, vertical = 3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp), verticalItemSpacing = 3.dp
            ) {
                itemsIndexed(cards, key = { _, c -> c.video.rowId }) { index, card ->
                    val selected = card.video.rowId in chosen
                    val animate = inFront && !isScrolling && index in active && card.video.rowId in visibleRows
                    VideoCard(vm, card, animate, vm.mode == ViewMode.SMART && index in active, selected,
                        animate && vm.mode == ViewMode.MOTION && active.size > 12, previewClock,
                        Modifier.combinedClickable(
                            onClick = {
                                if (chosen.isNotEmpty()) {
                                    if (selected) chosen.remove(card.video.rowId) else chosen[card.video.rowId] = card
                                } else vm.playback = QueueState(index, false)
                            },
                            onDoubleClick = { vm.bookmark(card) },
                            onLongClick = { menu = card }
                        )) { menu = card }
                }
            }
        }
    }
    if (sourceMenu) ModalBottomSheet(onDismissRequest = { sourceMenu = false },
        containerColor = Layer, contentColor = Ink) {
        DialogsScreen(vm, { vm.reload(it, true); sourceMenu = false },
            { sourceMenu = false; open("source") }) { sourceMenu = false; open("dedup") }
    }
    if (filterSheet) FilterSheet(vm) { filterSheet = false }
    if (editingTags) BatchTags(vm, chosen.values.toList(), { editingTags = false }) {
        editingTags = false
        chosen.clear()
    }
    if (calendar) CalendarSheet(vm) { calendar = false }
    menu?.let { current ->
        CardActions(vm, current, { menu = null }) { chosen[current.video.rowId] = current }
    }
}

@Composable
private fun VideoCard(vm: LibraryViewModel, card: Card, animate: Boolean, previewTarget: Boolean, selected: Boolean,
                      denseMotion: Boolean, previewClock: State<Int>, modifier: Modifier, sources: () -> Unit) {
    val video = card.video
    val poster by backgroundValue<Any?>(null, video, vm.botAccount, vm.refreshId) {
        val address = runCatching { vm.app.media.address(video, true) }.getOrNull()
        when {
            address == null -> null
            address.startsWith("https://") -> address
            else -> java.io.File(address).takeIf { it.isFile }
        }
    }
    var highQualityPoster by remember(video.rowId, video.fileId, video.version) { mutableStateOf<java.io.File?>(null) }
    LaunchedEffect(video.rowId, video.fileId, video.version, poster, vm.refreshId, vm.previewNetwork) {
        if (!video.account.isTatoAccount) return@LaunchedEffect
        vm.app.tatoMedia.cachedHighQualityPoster(video)?.let { frame ->
            highQualityPoster = java.io.File(frame.path)
            return@LaunchedEffect
        }
        if (vm.previewNetwork != "all" && withContext(Dispatchers.IO) {
                vm.app.metered && !vm.app.media.cache.covers(video)
            }) {
            return@LaunchedEffect
        }
        // poster() resolves on Dispatchers.IO. Wait briefly for the real thumbnail instead of
        // treating its initial null as "no thumbnail" and launching an unneeded video decode.
        var resolved = poster
        if (resolved == null) {
            resolved = kotlinx.coroutines.withTimeoutOrNull(1_500L) {
                snapshotFlow { poster }.filterNotNull().first()
            }
        }
        val cached = resolved as? java.io.File
        if (cached != null) {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(cached.path, bounds)
            if (isThumbnailSharpEnough(bounds.outWidth, bounds.outHeight)) return@LaunchedEffect
        }
        // Let base thumbnails finish loading in priority; HQ frame is only a progressive upgrade.
        kotlinx.coroutines.delay(150)
        vm.app.tatoMedia.highQualityPoster(video)?.let { frame ->
            highQualityPoster = java.io.File(frame.path)
            vm.observeMedia(video, frame.width, frame.height, frame.duration)
        }
    }
    val visiblePoster = highQualityPoster ?: poster
    val shape = RoundedCornerShape(4.dp)
    val border = when {
        selected -> Modifier.border(3.dp, Aqua, shape)
        previewTarget -> Modifier.shadow(9.dp, shape, clip = false).border(2.dp, Aqua.copy(alpha = .45f), shape)
        else -> Modifier
    }
    Box(modifier.fillMaxWidth().aspectRatio(video.ratio).then(border).clip(shape).background(Layer)) {
        if (visiblePoster != null) AsyncImage(visiblePoster, video.caption, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Column(Modifier.align(Alignment.Center).padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Outlined.PlayCircle, null, tint = Hint)
            Text(video.caption.ifBlank { video.fileName.ifBlank { video.chatName } }, color = Ink, fontSize = 11.sp,
                maxLines = 2, lineHeight = 14.sp, overflow = TextOverflow.Ellipsis)
        }
        if (card.playable && animate) LoopPreview(vm, video, denseMotion, previewClock)
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
            listOf(Color.Black.copy(alpha = .30f), Color.Transparent, Color.Black.copy(alpha = .70f)))))
        if (vm.query.text.isNotBlank()) {
            val terms = searchTerms(vm.query.text)
            val match = listOf("说明" to video.caption, "文件名" to video.fileName,
                "对话" to video.chatName, "发送者" to video.sender)
                .filter { (_, value) -> terms.any { value.contains(it, ignoreCase = true) } }
                .joinToString("、") { it.first }
            Text("${video.chatName} · $match\n${dateLabel(video.sent)}", Modifier.align(Alignment.BottomStart)
                .padding(start = 4.dp, bottom = 21.dp).background(Color.Black.copy(alpha = .62f)),
                fontSize = 10.sp, lineHeight = 13.sp, color = Color.White, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        if (card.sources > 1) Text(card.sources.toString() + " 来源",
            Modifier.align(Alignment.TopStart).padding(5.dp)
                .clip(RoundedCornerShape(4.dp)).background(Color.Black.copy(alpha = .62f))
                .clickable(onClick = sources).padding(horizontal = 5.dp, vertical = 2.dp),
            fontSize = 10.sp, color = Color.White)
        if (card.watched || selected) Box(Modifier.align(Alignment.TopEnd).padding(4.dp)
            .size(22.dp).background(Color.Black.copy(alpha = .62f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(if (card.disliked) Icons.Outlined.VisibilityOff else Icons.Outlined.CheckCircle,
                if (selected) "选中" else "已看", Modifier.size(16.dp), tint = Aqua)
        }
        if (card.favorite) Box(Modifier.align(Alignment.BottomStart).padding(5.dp)
            .size(20.dp).background(Color.Black.copy(alpha = .62f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Bookmark, "已收藏", Modifier.size(15.dp), tint = Color.White)
        }
        val label = when {
            video.unavailable && !card.playable -> "原消息失效"
            !card.playable -> "仅目录"
            video.duration > 0 -> durationText(video.duration)
            else -> ""
        }
        Text(label, Modifier.align(Alignment.BottomEnd).padding(4.dp)
            .background(Color.Black.copy(alpha = .62f), RoundedCornerShape(3.dp))
            .padding(horizontal = 5.dp, vertical = 2.dp),
            fontSize = 11.sp, lineHeight = 13.sp, fontWeight = FontWeight.Medium, color = Color.White)
        if (card.progress > 0) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth(card.progress).height(2.dp).background(Aqua))
    }
}
