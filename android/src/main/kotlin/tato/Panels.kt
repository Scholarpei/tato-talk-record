package tato

import android.content.res.Configuration
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Label
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun <T> backgroundValue(initial: T, vararg keys: Any?, fetch: () -> T): State<T> {
    val result = remember(*keys) { mutableStateOf(initial) }
    LaunchedEffect(*keys) {
        result.value = try {
            withContext(Dispatchers.IO) { fetch() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            TatoDiagnostics.error("ui.background", "background value failed", failure)
            initial
        }
    }
    return result
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Panel(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(
        onDismissRequest = close,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Layer,
        contentColor = Ink
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding()
            .padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Heading(title)
            content()
        }
    }
}

@Composable
fun Option(icon: ImageVector, label: String, note: String = "", selected: Boolean = false, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = click).heightIn(min = 54.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(24.dp), tint = if (selected) Aqua else Hint)
        Spacer(Modifier.width(15.dp))
        Column(Modifier.weight(1f)) {
            Text(label, color = if (selected) Aqua else Ink)
            if (note.isNotBlank()) Text(note, style = MaterialTheme.typography.bodySmall, color = Hint, maxLines = 3,
                overflow = TextOverflow.Ellipsis)
        }
        if (selected) Icon(Icons.Outlined.Check, null, tint = Aqua)
    }
}

@Composable
fun Description(text: String) = Text(text, color = Hint, style = MaterialTheme.typography.bodySmall)

@Composable
fun SourceSheet(vm: LibraryViewModel, openLogin: () -> Unit, openTato: () -> Unit, close: () -> Unit) {
    var scope by remember { mutableStateOf("personal") }
    var token by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { close(); vm.inspect(uri, scope) }
    }
    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.share(Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "video/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
        close()
    }
    Panel("添加来源", close) {
        Text("Tato 账号", color = Aqua)
        Option(Icons.Outlined.AccountCircle,
            if (vm.tatoAuthorized) "选择 Tato 对话" else "Tato 邮箱登录",
            if (vm.tatoAuthorized) "本机会话已保存，直接选择要读取的对话" else "在手机内登录并保存会话，不依赖电脑") {
            close()
            if (vm.tatoAuthorized) openTato() else openLogin()
        }
        HorizontalDivider(color = Layer)
        Spacer(Modifier.height(8.dp))
        Text("离线与其它来源", color = Aqua)
        Option(Icons.Outlined.FileOpen, "选择历史目录", "JSON、JSONL · 先选对话和时间范围") {
            picker.launch(arrayOf("*/*"))
        }
        OutlinedTextField(scope, { scope = it }, Modifier.fillMaxWidth(), label = { Text("导入账号标识") }, singleLine = true)
        Description("同一账号在不同设备使用相同标识。只有描述的记录可手动标记，有媒体地址的可按需播放。")
        Option(Icons.Outlined.VideoFile, "选择设备上的视频", "也可以从 Tato 的系统分享菜单发送视频或原消息链接") {
            videoPicker.launch(arrayOf("video/*"))
        }
        HorizontalDivider()
        Text("Tato 机器人", color = Aqua)
        Description("仅接收机器人可见的新消息。使用专用机器人，已有 webhook 的机器人需在来源侧处理接收方式。")
        if (vm.botAccount.isNotBlank()) {
            Option(Icons.Outlined.Sync, "更新机器人消息", vm.botAccount) { close(); vm.bot() }
            TextButton(onClick = { close(); vm.forgetBot() }) { Text("断开并清理媒体缓存") }
        } else {
            OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("Bot Token") }, visualTransformation = PasswordVisualTransformation())
            Button(onClick = { close(); vm.bot(token) }, enabled = token.isNotBlank()) { Text("验证并连接") }
        }
    }
}

@Composable
fun ImportSheet(vm: LibraryViewModel, preview: ImportPreview, done: () -> Unit) {
    var days by remember { mutableIntStateOf(30) }
    var selection by remember { mutableStateOf(preview.dialogs.map { it.id }.toSet()) }
    Panel("选择要加入的对话", { vm.preview = null }) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (n in listOf(7, 30, 90, 0)) FilterChip(selected = days == n, onClick = { days = n },
                label = { Text(if (n == 0) "全部历史" else "近 " + n + " 天") })
        }
        Description("以下数量为目录中的视频消息数。没有日期的条目请选择全部历史。")
        TextButton(onClick = {
            selection = if (selection.isEmpty()) preview.dialogs.map { it.id }.toSet() else emptySet()
        }) { Text(if (selection.isEmpty()) "全选" else "清空选择") }
        LazyColumn(Modifier.heightIn(max = 320.dp)) {
            items(preview.dialogs, key = { it.id }) { dialog ->
                Option(Icons.Outlined.Forum, dialog.title, dialog.total.toString() + " 条", dialog.id in selection) {
                    selection = if (dialog.id in selection) selection - dialog.id else selection + dialog.id
                }
            }
        }
        Button(enabled = selection.isNotEmpty(), onClick = {
            val since = if (days == 0) 0L else java.time.LocalDate.now().minusDays(days.toLong() - 1)
                .atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            vm.importDialogs(preview, selection, since)
            done()
        }, modifier = Modifier.fillMaxWidth()) { Text("建立索引 · " + selection.size + " 个对话") }
    }
}

@Composable
fun DialogsScreen(vm: LibraryViewModel, open: (Browse) -> Unit, add: () -> Unit, dedup: () -> Unit) {
    LaunchedEffect(Unit) { vm.refreshDialogs() }
    val context = LocalContext.current
    val source = viewModel<TatoSourceViewModel>()
    var search by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<Folder?>(null) }
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Heading("对话", Modifier.weight(1f))
            Tool(Icons.Outlined.CreateNewFolder, "新建分组") {
                editing = Folder(UUID.randomUUID().toString(), "", emptySet())
            }
            Tool(Icons.Outlined.AutoAwesome, "主动去重", Aqua, dedup)
            Tool(Icons.Outlined.Add, "添加 Tato 对话", Aqua, add)
        }
        if (vm.dedup.blocksWall) {
            val status = vm.dedup.state
            Column(
                Modifier.fillMaxWidth().clickable(onClick = dedup).padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    (if (status.phase == DedupPhase.PAUSED) "去重已暂停" else "去重中") +
                        " · 已检查 ${status.checked}/${status.total} · 合并 ${status.merged}",
                    color = Hint, style = MaterialTheme.typography.bodySmall
                )
                LinearProgressIndicator(
                    progress = { if (status.total > 0) status.checked.toFloat() / status.total else 0f },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
        OutlinedTextField(search, { search = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("搜索对话或分组") }, leadingIcon = { Icon(Icons.Outlined.Search, null, tint = Hint) })
        LazyColumn {
            item { Option(Icons.Outlined.Dashboard, "全部对话", "同一对话内合并重复视频") { open(Browse()) } }
            items(vm.groups.filter { it.title.contains(search, true) }, key = { "folder" + it.id }) { folder ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        Option(Icons.Outlined.Folder, folder.title, folder.dialogs.size.toString() + " 个对话") {
                            open(Browse(dialogs = folder.dialogs))
                        }
                    }
                    Tool(Icons.Outlined.Edit, "编辑") { editing = folder }
                }
            }
            items(vm.dialogs.filter { it.title.contains(search, true) }, key = { it.id }) { dialog ->
                Row(
                    Modifier.fillMaxWidth().clickable {
                        open(Browse.dialog(dialog.id))
                    }.heightIn(min = 62.dp).padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TatoAvatar(context, dialog.id, dialog.title)
                    Column(Modifier.weight(1f).padding(start = 15.dp)) {
                        Text(dialog.title, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val seen = (dialog.total - dialog.fresh).coerceAtLeast(0)
                        Text(
                            "已看 $seen/${dialog.total} · " +
                                if (dialog.latest > 0L) "更新至 " + updateTimeLabel(dialog.latest) else "尚未索引",
                            color = Hint,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = { source.updateDialog(vm, dialog) }, enabled = source.updating == null) {
                        if (source.updating == dialog.id) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Outlined.Refresh, "更新 " + dialog.title.ifBlank { "对话" },
                                tint = Hint, modifier = Modifier.size(21.dp))
                        }
                    }
                }
            }
        }
    }
    editing?.let { folder ->
        var title by remember { mutableStateOf(folder.title) }
        var selection by remember { mutableStateOf(folder.dialogs) }
        Panel("对话分组", { editing = null }) {
            OutlinedTextField(title, { title = it }, label = { Text("分组名称") })
            LazyColumn(Modifier.heightIn(max = 300.dp)) {
                items(vm.dialogs, key = { it.id }) { d ->
                    Option(Icons.Outlined.Forum, d.title, selected = d.id in selection) {
                        selection = if (d.id in selection) selection - d.id else selection + d.id
                    }
                }
            }
            Row {
                Button(enabled = title.isNotBlank() && selection.isNotEmpty(), onClick = {
                    vm.group(title, selection, folder); editing = null
                }) { Text("保存") }
                if (folder.title.isNotBlank()) TextButton(onClick = {
                    vm.group(title, emptySet(), folder); editing = null
                }) { Text("删除分组") }
            }
        }
    }
}

@Composable
fun CardActions(vm: LibraryViewModel, card: Card, close: () -> Unit,
                playVersion: ((Video) -> Unit)? = null, choose: (() -> Unit)?) {
    val context = LocalContext.current
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val sources by backgroundValue<List<Video>>(emptyList(), card.groupId) {
        vm.library.sources(card.video.fileId)
    }
    var switchTo by remember { mutableStateOf<Video?>(null) }
    var tags by remember { mutableStateOf(card.tags) }
    fun perform(action: Action, value: Boolean = true, text: String = "") {
        vm.act(listOf(card), action, value, text)
        close()
    }
    val actions = mutableListOf<@Composable () -> Unit>()
    actions += {
        Option(Icons.Outlined.DoneAll, if (card.watched) "标为未看" else "标为已看") {
            perform(if (card.watched) Action.RESET else Action.WATCH)
        }
    }
    actions += {
        Option(Icons.Outlined.BookmarkBorder, if (card.favorite) "编辑收藏夹" else "收藏到…") {
            close()
            vm.saving = listOf(card)
        }
    }
    actions += { Option(Icons.Outlined.Schedule, if (card.later) "移出稍后看" else "稍后看") { perform(Action.LATER, !card.later) } }
    if (choose != null) {
        actions += { Option(Icons.Outlined.VisibilityOff, "不感兴趣") { perform(Action.DISLIKE) } }
        actions += { Option(Icons.Outlined.Checklist, "多选") { choose(); close() } }
    }
    val details: @Composable () -> Unit = {
        Text(card.video.caption.ifBlank { card.video.fileName }, maxLines = if (landscape) 3 else 5, overflow = TextOverflow.Ellipsis)
        Description(dateLabel(card.video.sent) + " · " + durationText(card.video.duration) +
            if (card.video.size > 0) " · %.1f MiB".format(card.video.size / 1048576.0) else "")
    }
    val tagEditor: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(tags, { tags = it }, Modifier.weight(1f), singleLine = true, label = { Text("标签，用逗号分隔") })
            TextButton(onClick = { perform(Action.TAGS, true, parseTags(tags).joinToString(",")) }) { Text("保存") }
        }
        TagChoices(vm, tags) { tags = it }
    }
    val actionList: @Composable () -> Unit = { if (landscape) ActionGrid(actions) else actions.forEach { it() } }
    val sourceList: @Composable () -> Unit = {
        HorizontalDivider()
        Text("消息来源 · " + sources.size)
        sources.forEach { source ->
            val details = listOf(dateLabel(source.sent), durationText(source.duration),
                source.caption.ifBlank { source.fileName }).filter { it.isNotBlank() }.joinToString(" · ")
            Option(Icons.Outlined.Link, source.chatName, details + when {
                source.unavailable && source.account.isTatoAccount -> " · 原消息失效，点按尝试播放"
                source.unavailable -> " · 已失效"
                playVersion != null && source.rowId != card.video.rowId && source.post.isBlank() -> " · 切换到此来源"
                source.post.isBlank() -> " · 无原消息链接"
                else -> " · 查看原消息"
            }) {
                if (source.unavailable && source.account.isTatoAccount) {
                    when {
                        playVersion == null -> { close(); vm.review(source) }
                        source.rowId == card.video.rowId -> { close(); playVersion(source) }
                        else -> switchTo = source
                    }
                } else if (playVersion != null && !source.unavailable && source.rowId != card.video.rowId && source.post.isBlank()) {
                    switchTo = source
                } else if (source.post.isNotBlank()) {
                    // The catalog already stores only a validated public HTTPS URL.
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(source.post))) }
                        .onFailure { vm.notice("此设备没有可用的原消息入口") }
                }
            }
        }
    }
    Panel(card.video.chatName, close) {
        if (landscape) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            // Landscape has width but little height: keep actions and sources beside the text.
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) { details(); tagEditor() }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) { actionList(); sourceList() }
        } else {
            details()
            actionList()
            tagEditor()
            sourceList()
        }
    }
    switchTo?.let { target ->
        AlertDialog(
            onDismissRequest = { switchTo = null },
            containerColor = Layer,
            titleContentColor = Ink,
            textContentColor = Ink,
            title = { Text("切换到" + target.chatName + "？") },
            text = { Text("当前 " + durationText(card.video.duration) + "，目标 " + durationText(target.duration) +
                "。将从目标文件自己的播放位置继续。") },
            confirmButton = { TextButton(onClick = { close(); playVersion?.invoke(target) }) { Text("切换来源") } },
            dismissButton = { TextButton(onClick = { switchTo = null }) { Text("取消") } }
        )
    }
}

@Composable
private fun ActionGrid(actions: List<@Composable () -> Unit>) {
    Column(Modifier.fillMaxWidth()) {
        actions.chunked(2).forEach { row ->
            Row(Modifier.fillMaxWidth()) {
                row.forEach { action -> Box(Modifier.weight(1f)) { action() } }
                repeat(2 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
fun FilterSheet(vm: LibraryViewModel, close: () -> Unit) {
    var filter by remember { mutableStateOf(vm.query) }
    Panel("筛选与排序", close) {
        if (filter.filter == Filter.FAVORITE || filter.filter == Filter.LATER) {
            Text("观看状态")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (state in listOf(Filter.ALL, Filter.FRESH, Filter.SEEN)) {
                    FilterChip(filter.watchFilter == state, { filter = filter.byWatch(state) },
                        label = { Text(state.label) })
                }
            }
        }
        Option(Icons.Outlined.ArrowDownward, "最新优先", selected = !filter.oldest) { filter = filter.copy(oldest = false) }
        Option(Icons.Outlined.ArrowUpward, "最早优先", selected = filter.oldest) { filter = filter.copy(oldest = true) }
        Text("视频时长")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("全部" to (0L to Long.MAX_VALUE), "1 分钟内" to (1L to 60000L),
                "1 至 10 分钟" to (60001L to 600000L), "10 分钟以上" to (600001L to Long.MAX_VALUE)).forEach { (name, range) ->
                FilterChip(filter.minDuration == range.first, {
                    filter = filter.copy(minDuration = range.first, maxDuration = range.second)
                }, label = { Text(name) })
            }
        }
        OutlinedTextField(filter.tag, { filter = filter.copy(tag = it) }, Modifier.fillMaxWidth(),
            singleLine = true, label = { Text("标签") })
        TagChoices(vm, filter.tag, single = true) { filter = filter.copy(tag = it) }
        Option(Icons.Outlined.VideoLibrary, "隐藏已失效来源", selected = filter.availableOnly) {
            filter = filter.copy(availableOnly = !filter.availableOnly)
        }
        Row {
            Button(onClick = { vm.reload(filter, true); close() }) { Text("应用筛选") }
            TextButton(onClick = { vm.reload(filter.clearFilters(), true); close() }) { Text("清除筛选") }
        }
    }
}

@OptIn(coil.annotation.ExperimentalCoilApi::class)
@Composable
fun SettingsScreen(vm: LibraryViewModel, browse: (Browse) -> Unit, open: (String) -> Unit) {
    var revision by remember { mutableIntStateOf(0) }
    val stats by backgroundValue("", revision, vm.status) {
        val media = vm.app.media
        val short = vm.app.previewDir.listFiles().orEmpty().sumOf { it.length() }
        "片段 " + media.cache.size() / 1048576 + " MiB · 动态封面 " + short / 1048576 + " MiB"
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp)) {
        Heading("我的")
        Spacer(Modifier.height(12.dp))
        Option(Icons.Outlined.AddCircleOutline, "添加来源", "目录导入、设备视频和机器人") { open("source") }
        Option(Icons.Outlined.AccountCircle, "Tato 账号", "使用邮箱登录并读取个人对话") { open("tato-login") }
        Option(Icons.Outlined.Speed, "Tato 线路", "自动优选、手动切换和测速") { open("tato-routes") }
        Option(Icons.Outlined.CloudSync, "数据与同步", if (vm.paired) vm.status.ifBlank { "已配对" } else "连接个人服务器") {
            open("sync")
        }
        Option(Icons.Outlined.SettingsSuggest, "浏览与播放",
            vm.columns.toString() + " 列 · 有效播放 " + vm.seconds + " 秒标记已看") { open("settings") }
        Option(Icons.Outlined.Palette, "外观设置",
            "进度条预览 " + vm.previewSize.label + " · 画面中央关键帧预览") { open("appearance") }
        HorizontalDivider(color = Layer)
        Option(Icons.Outlined.History, "观看历史") { browse(Browse(Filter.HISTORY)) }
        Option(Icons.Outlined.VisibilityOff, "不感兴趣") { browse(Browse(Filter.SKIPPED)) }
        Option(Icons.Outlined.ContentCopy, "相似视频") { open("similar") }
        Option(Icons.AutoMirrored.Outlined.Label, "标签管理") { open("tags") }
        HorizontalDivider(color = Layer)
        TrafficStats(vm.app)
        Option(Icons.Outlined.Cached, "媒体缓存", stats) { revision++ }
        TextButton(onClick = { vm.launchTask("清理缓存") {
            withContext(Dispatchers.IO) {
                vm.app.media.cache.clear()
                vm.app.previewDir.listFiles()?.forEach { it.delete() }
                coil.Coil.imageLoader(vm.app).diskCache?.clear()
                coil.Coil.imageLoader(vm.app).memoryCache?.clear()
            }
            revision++
        } }) { Text("清除临时缓存") }
    }
}

@Composable
internal fun TatoRoutes(app: RecordApp, close: () -> Unit) {
    var selected by remember { mutableStateOf(NativeTatoSource.endpoint) }
    var active by remember { mutableStateOf("") }
    var results by remember { mutableStateOf(emptyList<Pair<String, Long>>()) }
    var speeds by remember { mutableStateOf(emptyMap<String, Double?>()) }
    var testing by remember { mutableStateOf("") }
    var missingSample by remember { mutableStateOf(false) }
    var round by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf(false) }
    LaunchedEffect(round) {
        busy = true
        error = false
        try {
            speeds = emptyMap()
            missingSample = false
            val native = NativeTatoSource()
            val info = withContext(Dispatchers.IO) { native.routes(round > 0) }
            active = if (info.isNull("active")) "" else info.getString("active")
            val addresses = info.getJSONArray("addresses")
            val times = info.getJSONArray("times")
            results = List(addresses.length()) { addresses.getString(it) to times.optLong(it, -1L) }
                .sortedBy { (_, ms) -> if (ms < 0) Long.MAX_VALUE else ms }
            val reachable = results.filter { it.second >= 0 }
            if (reachable.isEmpty()) return@LaunchedEffect
            val sample = withContext(Dispatchers.IO) { app.tatoMedia.speedSample() }
            if (sample == null) {
                missingSample = true
                return@LaunchedEffect
            }
            for ((address, _) in reachable) {
                testing = address
                val speed = app.tatoMedia.downloadSpeed(sample, address)
                speeds = speeds + (address to speed)
            }
            results = results.sortedByDescending { speeds[it.first] ?: -1.0 }
            val best = results.first().first
            if (selected == "auto" && speeds[best] != null) {
                withContext(Dispatchers.IO) { native.preferRoute(best) }
                active = best
                TatoDiagnostics.info("routes", "selected=$best")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = true
        } catch (_: UnsatisfiedLinkError) {
            error = true
        } finally {
            testing = ""
            busy = false
        }
    }
    fun choose(address: String) {
        if (busy) return
        NativeTatoSource.selectRoute(app, address)
        selected = address
        if (address == "auto") round++
    }
    Panel("Tato 线路", close) {
        Option(Icons.Outlined.Speed, "自动优选", "测速后优先用下载最快的线路，首次连接和断线时按握手响应选线",
            selected == "auto") { choose("auto") }
        val current = if (selected == "auto") active else selected
        if (current.isNotEmpty()) Text("当前线路  $current", color = Aqua)
        Button(onClick = { round++ }, enabled = !busy) {
            Text(when {
                testing.isNotEmpty() -> "下载测速中…"
                busy -> "检测中…"
                else -> "全部测速"
            })
        }
        Description(when {
            error -> "线路检测失败，请重试"
            missingSample -> "仅测得延迟。请登录 Tato 并添加至少一个 3 MiB 以上的视频后重试。"
            !busy && round > 0 && results.none { it.second >= 0 } -> "所有线路均未响应，请检查网络后重试"
            else -> "每条可用线路下载同一视频的 3 MiB，预热后测量四路并发速度。点选地址可固定线路。"
        })
        results.forEach { (address, ms) ->
            Row(Modifier.fillMaxWidth().clickable(enabled = !busy) { choose(address) }
                .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected == address, onClick = null, enabled = !busy)
                Spacer(Modifier.width(12.dp))
                Text(address, Modifier.weight(1f), color = Ink)
                val speed = speeds[address]
                Column(horizontalAlignment = Alignment.End) {
                    Text(when {
                        speed != null -> java.lang.String.format(java.util.Locale.ROOT, "%.2f MB/s", speed)
                        address in speeds -> "下载失败"
                        address == testing -> "下载中…"
                        busy && testing.isEmpty() -> "检测中"
                        round == 0 -> "未测速"
                        ms < 0 -> "未响应"
                        busy -> "等待中"
                        else -> "仅延迟"
                    }, color = if (speed != null) Aqua else Hint)
                    if (ms >= 0) Description("$ms ms")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlaybackSettings(vm: LibraryViewModel, close: () -> Unit) {
    var seconds by remember { mutableStateOf(vm.seconds.toString()) }
    var lanes by remember { mutableIntStateOf(vm.app.bridge.parallelism) }
    Panel("浏览与播放", close) {
        Text("瀑布墙列数")
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            for (n in 2..4) FilterChip(vm.columns == n, { vm.changeColumns(n) }, label = { Text(n.toString() + " 列") })
        }
        Text("预览网络")
        Description("瀑布流加载封面时会比对同大小的视频。每个文件最多补读 5 块（1.25 MiB），采样一致时自动合并。")
        listOf("wifi" to "非计量网络自动预览", "all" to "所有网络自动预览", "cache" to "仅用本机资源").forEach { (key, label) ->
            Option(Icons.Outlined.NetworkCheck, label, selected = vm.previewNetwork == key) {
                vm.previewNetwork = key; vm.save("network", key)
            }
        }
        Text("当前视频最高并发 · " + lanes + " 路")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (n in listOf(1, 4, 8, 16, 32, 64)) FilterChip(lanes == n, {
                lanes = n
                vm.app.bridge.parallelism = n
                vm.save("lanes", n.toString())
            }, label = { Text("最高 " + n + " 路") })
        }
        Slider(
            value = lanes.toFloat(),
            onValueChange = {
                lanes = it.roundToInt().coerceIn(1, MAX_DOWNLOAD_LANES)
                vm.app.bridge.parallelism = lanes
            },
            valueRange = 1f..MAX_DOWNLOAD_LANES.toFloat(),
            steps = MAX_DOWNLOAD_LANES - 2,
            onValueChangeFinished = { vm.save("lanes", lanes.toString()) },
            modifier = Modifier.fillMaxWidth()
        )
        Description("非计量网络播放大视频时，首批最多 32 路，随后按下载结果调整。打开播放诊断后，播放器顶部显示实时路数和网速；缓冲充足时会暂停下载。")
        OutlinedTextField(seconds, { seconds = it.filter(Char::isDigit).take(3) }, label = { Text("有效播放秒数 · 1 到 300") },
            modifier = Modifier.fillMaxWidth(), singleLine = true)
        Description("短于门槛的视频观看 80% 后记为已看。瀑布墙预览不计时。")
        HorizontalDivider(color = Layer)
        Text("左右滑动快进/快退")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((value, label) in listOf(30 to "30 秒/屏", 60 to "60 秒/屏", SEEK_SPAN_DEFAULT to "90 秒/屏",
                120 to "120 秒/屏", SEEK_SPAN_WHOLE to "整条时长")) {
                FilterChip(vm.seekSpan == value, { vm.seekSpan = value; vm.save("seekSpan", value.toString()) },
                    label = { Text(label) })
            }
        }
        Description("按整屏宽度换算。拖到画面顶部两角再松手可取消跳转。")
        Text("长按倍速")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LONG_PRESS_SPEEDS.forEach { (key, label) ->
                FilterChip(vm.longPressSpeed == key, { vm.longPressSpeed = key; vm.save("longPressSpeed", key) },
                    label = { Text(label) })
            }
        }
        Text("播放顺序")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PlayRepeat.entries.forEach { mode ->
                FilterChip(vm.playOrder == mode, { vm.playOrder = mode; vm.save("repeat", mode.name) },
                    label = { Text(mode.label) })
            }
        }
        Description("播放器顶栏也能随时切换。从视频库「连续播放」进入会按顺序播放并记住。")
        Option(Icons.Outlined.SwapVert, "横屏中间上下滑切换全屏", selected = vm.slideFullscreen) {
            vm.slideFullscreen = !vm.slideFullscreen
            vm.save("slideFullscreen", if (vm.slideFullscreen) "1" else "0")
        }
        Option(Icons.Outlined.Troubleshoot, "播放诊断", "播放器顶部显示路数、峰值、网速和缓冲秒数", selected = vm.diagnostics) {
            vm.diagnostics = !vm.diagnostics
            vm.save("diagnostics", if (vm.diagnostics) "1" else "0")
        }
        Button(onClick = { vm.seconds = seconds.toInt(); vm.save("seconds", seconds); close() },
            enabled = (seconds.toIntOrNull() ?: 0) in 1..300) { Text("完成") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppearanceSettings(vm: LibraryViewModel, close: () -> Unit) {
    Panel("外观设置", close) {
        Text("进度条预览大小")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PreviewSize.entries.forEach { size ->
                FilterChip(vm.previewSize == size, { vm.previewSize = size; vm.save("previewSize", size.key) },
                    label = { Text(size.label) })
            }
        }
        Description("拖动进度条时在画面中央显示关键帧预览，窗口高度按此设置，宽度随视频比例。")
        if (vm.mode != ViewMode.OFF) {
            HorizontalDivider(color = Layer)
            Text("智能预览卡片数")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (count in 1..6) {
                    FilterChip(vm.dynamicPreviewCount == count, {
                        vm.dynamicPreviewCount = count
                        vm.save("dynamicPreviewCount", count.toString())
                    }, label = { Text(count.toString() + " 张") })
                }
            }
            Description("智能预览会优先为视口中心附近的这些卡片直接请求短片段生成动态封面。")
        }
    }
}

@Composable
private fun PairingHelp(addDevice: Boolean) {
    var expanded by remember(addDevice) { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) "收起说明" else if (addDevice) "如何添加设备？" else "如何生成一次性配对码？")
    }
    if (expanded) SelectionContainer { Text(pairingInstructions(addDevice), color = Ink, fontSize = 14.sp) }
}

@Composable
fun SyncSheet(vm: LibraryViewModel, close: () -> Unit) {
    var base by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var reveal by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    val auth by backgroundValue<Pairing?>(null, vm.paired) { vm.app.pairing() }
    val online by backgroundValue<Pair<ServerStatus, List<Device>>?>(null, auth, refresh) {
        auth?.let { credentials ->
            runCatching {
                val service = SyncClient(vm.library, credentials)
                service.status() to service.devices()
            }.getOrNull()
        }
    }
    var revoke by remember { mutableStateOf<Device?>(null) }
    var restore by remember { mutableStateOf(false) }
    var replacement by remember { mutableStateOf<Replacement?>(null) }
    val info by backgroundValue("", vm.paired, vm.status, refresh) {
        val quarantined = vm.library.quarantined()
        val scopeConflict = vm.library.setting("scope_conflict")
        "本地版本 " + vm.library.cursor() + " · 待同步 " + vm.library.backlog() +
            (if (quarantined.isEmpty()) "" else " · 已隔离 " + quarantined.size + " 条损坏记录") +
            (if (scopeConflict.isNullOrBlank()) "" else "\n账号绑定：" + scopeConflict) +
            "\n" + vm.library.setting("syncError").orEmpty()
    }
    Panel("数据与同步", close) {
        Description(info)
        if (vm.paired) {
            Text(vm.status.ifBlank { "已配对" })
            auth?.let { credentials ->
                val client = remember(credentials) { SyncClient(vm.library, credentials) }
                Description(credentials.base)
                val escrowed = online?.first?.escrowed ?: credentials.escrowed
                Text(
                    if (escrowed) "目录恢复密钥已托管到服务器备份"
                    else if (online == null) "目录恢复密钥托管状态待确认"
                    else "目录恢复密钥未托管：服务器尚未配置备份公钥",
                    color = Hint
                )
                val server = online?.first
                val changed = server != null && server.generation != credentials.generation
                if (changed) {
                    Description("服务器已切换版本。请先保存需要保留的本机更改，再用服务器覆盖本机。")
                } else if (client.needsReconciliation()) {
                    Text("服务器已从版本 " + credentials.restoredHead + " 恢复")
                    Button(onClick = { restore = true }) { Text("核对恢复点") }
                } else {
                    Description("双向同步先拉取服务器更新，再上传本机修改。收藏、观看和进度分别合并。")
                    Row {
                        Button(onClick = { close(); vm.sync() }) { Text("立即双向同步") }
                        TextButton(onClick = { close(); vm.sync(downloadOnly = true) }) { Text("仅拉取更新") }
                    }
                    Description("仅拉取会保留本机修改，后续自动同步仍会上传。")
                }
                server?.let {
                    val plan = client.plan(it)
                    Description("服务器版本 " + plan.head + " · 本机待上传 " + plan.pending)
                    if (plan.head > 0) TextButton(onClick = {
                        replacement = Replacement(ReplaceTarget.LOCAL, plan)
                    }) { Text(ReplaceTarget.LOCAL.label) }
                    if (credentials.admin && !changed && !client.needsReconciliation() && plan.head > plan.cursor &&
                        plan.cursor + plan.pending > 0) TextButton(onClick = {
                        replacement = Replacement(ReplaceTarget.SERVER, plan)
                    }) { Text(ReplaceTarget.SERVER.label) }
                }
                replacement?.let { request ->
                    AlertDialog(onDismissRequest = { replacement = null }, containerColor = Layer,
                        title = { Text(request.target.label + "？") }, text = { Text(request.description) },
                        confirmButton = { TextButton(onClick = {
                            replacement = null
                            close()
                            vm.sync(replacement = request)
                        }) { Text("确认覆盖") } },
                        dismissButton = { TextButton(onClick = { replacement = null }) { Text("取消") } })
                }
                Description("服务器备份只保存已上传的数据。如有本机修改，请先双向同步。")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(online?.first?.backupLabel ?: "等待服务器状态", Modifier.weight(1f), color = Hint)
                    Tool(Icons.Outlined.Refresh, "刷新状态") { refresh++ }
                }
                if (credentials.admin) TextButton(onClick = { close(); vm.sync(backup = true) }) { Text("请求服务器备份") }
                PairingHelp(true)
                for (device in online?.second.orEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val own = vm.library.device == device.id
                        Text(device.name + (if (own) " · 本机" else ""), Modifier.weight(1f))
                        if (!own && credentials.admin) TextButton(onClick = { revoke = device }) { Text("撤销授权") }
                    }
                }
                revoke?.let { target ->
                    AlertDialog(onDismissRequest = { revoke = null }, containerColor = Layer,
                        titleContentColor = Ink, textContentColor = Ink,
                        title = { Text("撤销「" + target.name + "」的同步权限？") },
                        confirmButton = { TextButton(onClick = {
                            revoke = null
                            vm.launchTask("撤销授权") {
                                withContext(Dispatchers.IO) { client.revoke(target.id) }
                                refresh++
                            }
                        }) { Text("撤销") } },
                        dismissButton = { TextButton(onClick = { revoke = null }) { Text("取消") } })
                }
                if (restore) AlertDialog(onDismissRequest = { restore = false },
                    containerColor = Layer, titleContentColor = Ink, textContentColor = Ink,
                    title = { Text("核对并重新同步？") },
                    text = { Text("将校验两端共有的历史，保存本机副本，并补传恢复点之后保留在本机的操作。") },
                    confirmButton = { TextButton(onClick = { close(); vm.sync(reconcile = true) }) { Text("开始核对") } },
                    dismissButton = { TextButton(onClick = { restore = false }) { Text("取消") } })
            }
            TextButton(onClick = { vm.app.disconnect(); vm.paired = false; close() }) { Text("断开此设备") }
        } else {
            OutlinedTextField(base, { base = it }, Modifier.fillMaxWidth(), label = { Text("服务器 HTTPS 地址") }, singleLine = true)
            OutlinedTextField(code, { code = it }, Modifier.fillMaxWidth(), label = { Text("一次性配对码") },
                singleLine = true, visualTransformation = PasswordVisualTransformation())
            Description("配对码由同步服务器生成，10 分钟内可用一次。")
            PairingHelp(false)
            Description("恢复密钥用于解密目录。首次建库时生成并保存，加入已有库请填写原密钥。")
            OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), label = { Text("恢复密钥") },
                visualTransformation = PasswordVisualTransformation(), singleLine = true)
            Row {
                TextButton(onClick = { key = newLibraryKey(); reveal = true }) { Text("生成新密钥") }
                TextButton(onClick = { reveal = !reveal }) { Text(if (reveal) "隐藏" else "查看以便保存") }
            }
            if (reveal) SelectionContainer { Text(key, color = Aqua, fontSize = 14.sp) }
            Button(enabled = key.isNotBlank() && code.isNotBlank() && base.isNotBlank(),
                onClick = { close(); vm.sync(base, code, key) }) { Text("配对并同步") }
        }
    }
}
