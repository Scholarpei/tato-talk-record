package tato

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.rememberDialogState
import java.awt.Desktop
import java.awt.Frame
import java.net.URI
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun DeskDialog(vm: DesktopLibrary, frame: Frame) {
    val title = when (vm.prompt) {
        "sync" -> "数据与同步"
        "bot" -> "Tato 机器人"
        "mpv" -> "播放器和缓存"
        "import" -> "选择需要建立索引的对话"
        "lists" -> if (vm.saving.isEmpty()) "管理收藏夹" else "收藏到 · " + vm.saving.size + " 个视频"
        "filters" -> "日期与筛选"
        else -> "消息来源"
    }
    val close = { vm.prompt = "" }
    DialogWindow(onCloseRequest = close, title = title, resizable = true,
        state = rememberDialogState(width = 550.dp, height = 540.dp)) {
        Surface(Modifier.fillMaxSize(), color = Side) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(title, fontSize = 22.sp)
                when (vm.prompt) {
                    "mpv" -> Settings(vm, frame)
                    "bot" -> Bot(vm)
                    "filters" -> FilterDialog(vm)
                    "sync" -> Column(Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) { SyncPanel(vm) }
                    "import" -> Sources(vm)
                    "lists" -> DeskLists(vm)
                    "sources" -> {
                        val card = vm.selected ?: return@Column
                        Text(card.video.caption)
                        val items = remember { vm.library.sources(card.video.fileId) }
                        LazyColumn(Modifier.heightIn(max = 275.dp)) {
                            items(items) { item ->
                                DeskButton(Icons.Outlined.Link,
                                    item.chatName + " · " + desktopDate(item.sent) + if (item.unavailable) " · 已失效" else "") {
                                    if (item.post.isNotBlank()) {
                                        runCatching { Desktop.getDesktop().browse(URI(item.post)) }
                                            .onFailure { vm.status = "没有可用的原消息入口" }
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(vm.status, Modifier.weight(1f), color = Muted, fontSize = 13.sp)
                    TextButton(onClick = close) { Text("关闭") }
                }
            }
        }
    }
}

@Composable
private fun Settings(vm: DesktopLibrary, frame: Frame) {
    var path by remember { mutableStateOf(vm.store.mpvPath()?.absolutePath) }
    var seconds by remember { mutableStateOf(vm.library.setting("seconds") ?: "5") }
    var lanes by remember { mutableIntStateOf(vm.store.bridge.parallelism) }
    Text(path ?: "选择本机已安装的 64 位 libmpv-2.dll，之后即可播放。", color = Muted)
    Button(onClick = {
        vm.pick(frame, "选择已安装的 libmpv-2.dll") { file ->
            if (file.name.equals("libmpv-2.dll", true) || file.name.equals("mpv-2.dll", true)) {
                vm.library.set("libmpv", file.absolutePath)
                vm.library.set("libmpv.sha256", vm.store.hash(file))
                path = file.absolutePath
            } else vm.status = "请选择 libmpv-2.dll"
        }
    }) { Text("选择播放器组件") }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("分块并发")
        for (n in listOf(1, 2, 4)) FilterChip(lanes == n, {
            lanes = n
            vm.store.bridge.parallelism = n
            vm.library.set("lanes", n.toString())
        }, label = { Text(n.toString() + " 路") })
    }
    OutlinedTextField(seconds, { seconds = it.filter(Char::isDigit).take(3) }, label = { Text("自动标为已看的秒数") })
    Button(enabled = (seconds.toIntOrNull() ?: 0) in 1..300,
        onClick = { vm.library.set("seconds", seconds); vm.status = "已保存" }) { Text("保存门槛") }
    Text("视频片段缓存 " + vm.store.cache.size() / 1048576 + " MiB", color = Muted)
    TextButton(onClick = {
        vm.store.cache.clear()
        vm.store.thumbs.listFiles()?.forEach { it.delete() }
        vm.status = "缓存已清除"
    }) { Text("清除媒体缓存") }
}

@Composable
private fun Sources(vm: DesktopLibrary) {
    val dialogs = remember { vm.incoming }
    var selection by remember { mutableStateOf(dialogs.map { it.id }.toSet()) }
    LazyColumn(Modifier.heightIn(max = 280.dp)) {
        items(dialogs) { item ->
            val key = item.id
            DeskButton(Icons.Outlined.Forum, item.title + " · " + item.total, key in selection) {
                selection = if (key in selection) selection - key else selection + key
            }
        }
    }
    Button(enabled = selection.isNotEmpty(), onClick = { vm.import(selection) }) { Text("导入所选对话") }
}

@Composable
private fun Bot(vm: DesktopLibrary) {
    var token by remember { mutableStateOf("") }
    var linked by remember { mutableStateOf(!vm.library.setting("bot").isNullOrBlank()) }
    Text("接收机器人可见的新视频。令牌仅在当前 Windows 账号下加密保存。", color = Muted)
    if (!linked) OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(), label = { Text("Bot Token") },
        visualTransformation = PasswordVisualTransformation(), singleLine = true)
    Button(enabled = linked || token.isNotBlank(), onClick = {
        vm.work("正在读取") {
            val batch = withContext(Dispatchers.IO) { vm.store.pollBot(token.trim()) }
            token = ""
            linked = true
            vm.botItems = batch.items
            vm.incoming = batch.items.groupBy { it.video.dialogId }.map { (id, items) ->
                Dialog(id, items.first().video.chatName, items.size, 0)
            }
            vm.pendingSource = null
            if (batch.items.isNotEmpty()) vm.prompt = "import"
            "收到 " + batch.items.size + " 个视频"
        }
    }) { Text(if (linked) "检查新消息" else "连接机器人") }
    if (linked) TextButton(onClick = {
        if (vm.store.disconnectBot()) linked = false
        else vm.status = "机器人会话删除失败，请检查文件权限"
    }) { Text("断开此设备的机器人") }
}

@Composable
private fun PairingHelp(addDevice: Boolean) {
    var expanded by remember(addDevice) { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) "收起说明" else if (addDevice) "如何添加设备？" else "如何生成一次性配对码？")
    }
    if (expanded) SelectionContainer { Text(pairingInstructions(addDevice)) }
}

@Composable
private fun SyncPanel(vm: DesktopLibrary) {
    var paired by remember { mutableStateOf(vm.store.pairing()) }
    var base by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }
    Text("目录版本 " + vm.library.cursor() + " · 待同步 " + vm.library.backlog(), color = Muted)
    if (paired != null) {
        val client = remember(paired) { SyncClient(vm.library, paired!!) }
        var server by remember { mutableStateOf<ServerStatus?>(null) }
        var confirm by remember { mutableStateOf(false) }
        var replacement by remember { mutableStateOf<Replacement?>(null) }
        var refresh by remember { mutableStateOf(0) }
        LaunchedEffect(vm.status, paired, refresh) {
            server = withContext(Dispatchers.IO) { runCatching { client.status() }.getOrNull() }
        }
        Text(paired!!.base)
        PairingHelp(true)
        Text(
            if (server?.escrowed == true) "目录恢复密钥已托管到服务器备份"
            else if (server == null) "目录恢复密钥托管状态待确认"
            else "目录恢复密钥未托管：服务器尚未配置备份公钥",
            color = Muted
        )
        Text(server?.backupLabel ?: "等待服务器状态", color = Muted)
        val changed = server?.let { it.generation != paired!!.generation } == true
        if (changed) {
            Text("服务器已切换版本。请先保存需要保留的修改，再用服务器覆盖本机。")
        } else if (client.needsReconciliation()) {
            Text("服务器恢复点 " + paired!!.restoredHead + "，校验后保存本机副本并补传本地变化。")
            Button(onClick = {
                if (!confirm) confirm = true else vm.work("正在核对版本") {
                    val version = withContext(Dispatchers.IO) { client.reconcile() }
                    vm.load()
                    "已同步至版本 " + version
                }
            }) { Text(if (confirm) "确认并开始核对" else "核对恢复点") }
        } else {
            Text("双向同步先拉取再上传。仅拉取保留本机修改，自动同步仍会上传。", color = Muted)
            Row {
                Button(onClick = { vm.synchronize(true) }) { Text("立即双向同步") }
                TextButton(onClick = {
                    vm.work("正在拉取") {
                        val version = withContext(Dispatchers.IO) { client.download() }
                        vm.load()
                        "已拉取至版本 $version"
                    }
                }) { Text("仅拉取更新") }
            }
        }
        TextButton(onClick = { refresh++ }) { Text("刷新服务器状态") }
        server?.let {
            val plan = client.plan(it)
            Text("服务器版本 " + plan.head + " · 本机待上传 " + plan.pending)
            if (plan.head > 0) TextButton(onClick = {
                replacement = Replacement(ReplaceTarget.LOCAL, plan)
            }) { Text(ReplaceTarget.LOCAL.label) }
            if (paired!!.admin && !changed && !client.needsReconciliation() && plan.head > plan.cursor &&
                plan.cursor + plan.pending > 0) TextButton(onClick = {
                replacement = Replacement(ReplaceTarget.SERVER, plan)
            }) { Text(ReplaceTarget.SERVER.label) }
        }
        replacement?.let { request ->
            AlertDialog(onDismissRequest = { replacement = null }, title = { Text(request.target.label + "？") },
                text = { Text(request.description) }, dismissButton = {
                    TextButton(onClick = { replacement = null }) { Text("取消") }
                }, confirmButton = {
                    TextButton(onClick = {
                        replacement = null
                        vm.work("正在覆盖") {
                            val version = withContext(Dispatchers.IO) {
                                client.replace(request) { vm.store.connect(it) }
                            }
                            paired = vm.store.pairing()
                            vm.load()
                            "覆盖完成 · 版本 $version"
                        }
                    }) { Text("确认覆盖") }
                })
        }
        Text("服务器备份只保存已上传的数据。如有本机修改，请先双向同步。", color = Muted)
        if (paired!!.admin) TextButton(onClick = {
            val credentials = paired ?: return@TextButton
            vm.work("正在提交") {
                withContext(Dispatchers.IO) { SyncClient(vm.library, credentials).backup() }
                "已提交备份请求"
            }
        }) { Text("立即备份") }
        TextButton(onClick = {
            if (vm.store.disconnect()) paired = null
            else vm.status = "配对信息删除失败，请检查文件权限"
        }) { Text("断开配对") }
        return
    }
    OutlinedTextField(base, { base = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("服务器 HTTPS 地址") })
    OutlinedTextField(code, { code = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("一次性配对码") },
        visualTransformation = PasswordVisualTransformation())
    Text("配对码由同步服务器生成，10 分钟内可用一次。", color = Muted)
    PairingHelp(false)
    OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("恢复密钥（加入已有库请使用原密钥）") },
        visualTransformation = PasswordVisualTransformation())
    Row {
        TextButton(onClick = { key = newLibraryKey(); show = true }) { Text("首次使用生成密钥") }
        Button(enabled = key.isNotBlank() && base.isNotBlank() && code.isNotBlank(), onClick = {
            vm.work("正在配对") {
                val auth = withContext(Dispatchers.IO) {
                    SyncClient.pair(vm.library, base.trim(), code.trim(), key.trim(), "Windows")
                }
                vm.store.connect(auth)
                paired = auth
                vm.synchronize(true)
                "已配对"
            }
        }) { Text("配对并同步") }
    }
    if (show) SelectionContainer { Text(key, color = Cyan) }
}

@Composable
private fun FilterDialog(vm: DesktopLibrary) {
    var day by remember { mutableStateOf(if (vm.filter.since > 0) desktopDate(vm.filter.since) else "") }
    var minutes by remember { mutableStateOf((vm.filter.minDuration / 60000).toString()) }
    var oldest by remember { mutableStateOf(vm.filter.oldest) }
    var available by remember { mutableStateOf(vm.filter.availableOnly) }
    var tag by remember { mutableStateOf(vm.filter.tag) }
    OutlinedTextField(day, { day = it }, Modifier.fillMaxWidth(), label = { Text("指定日期 YYYY-MM-DD") })
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(minutes, { minutes = it.filter(Char::isDigit).take(5) }, Modifier.weight(1f), label = { Text("最短时长 · 分钟") })
        OutlinedTextField(tag, { tag = it }, Modifier.weight(1f), label = { Text("标签") })
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(oldest, { oldest = it }); Text("最早优先")
        Checkbox(available, { available = it }); Text("隐藏已失效来源")
    }
    Row {
        Button(onClick = {
            val date = runCatching { LocalDate.parse(day.trim()) }.getOrNull()
            if (day.isNotBlank() && date == null) {
                vm.status = "请检查日期"
                return@Button
            }
            val zone = ZoneId.systemDefault()
            vm.load(vm.filter.copy(oldest = oldest, availableOnly = available, tag = tag,
                minDuration = (minutes.toLongOrNull() ?: 0L) * 60000L,
                since = date?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() ?: 0L,
                until = date?.plusDays(1)?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() ?: Long.MAX_VALUE))
            vm.prompt = ""
        }) { Text("应用筛选") }
        TextButton(onClick = { vm.load(vm.filter.clearFilters()); vm.prompt = "" }) { Text("清除筛选") }
    }
}
