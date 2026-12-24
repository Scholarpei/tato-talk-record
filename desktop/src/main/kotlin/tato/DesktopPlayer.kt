package tato

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sun.jna.Native
import java.awt.Canvas
import java.awt.BorderLayout
import javax.swing.JPanel
import kotlinx.coroutines.*

@Composable
fun DesktopPlayer(vm: DesktopLibrary) {
    val card = vm.cards.getOrNull(vm.playerIndex) ?: return
    val video = card.video
    val canvas = remember { Canvas().apply { background = java.awt.Color.BLACK; isFocusable = false } }
    var playing by remember { mutableStateOf(false) }
    var seek by remember { mutableStateOf<Float?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var speed by remember { mutableFloatStateOf(1f) }

    LaunchedEffect(video.rowId, retry) {
        var session: WatchSession? = null
        var player: Mpv? = null
        var resource: Bridge.Lease? = null
        var lastSaved = 0L
        var seen = card.watched
        fun save(end: Boolean = false) {
            val event = session?.checkpoint(end) ?: return
            vm.library.record(event)
            seen = vm.library.watched(event.file)
            val resume = vm.library.playhead(event.file)
            if (card.watched != seen) vm.refreshDialogs()
            for (i in vm.cards.indices) {
                val existing = vm.cards[i]
                if (existing.encodingId == card.encodingId) {
                    vm.cards[i] = existing.copy(watched = seen, position = resume.first, completed = resume.second)
                } else if (existing.groupId == card.groupId) vm.cards[i] = existing.copy(watched = seen)
            }
            lastSaved = event.elapsed
        }
        try {
            vm.playbackError = ""
            while (!canvas.isDisplayable || canvas.width <= 1) delay(30)
            val source = withContext(Dispatchers.IO) { vm.store.media.locate(video) }
            if (source == null) {
                vm.playbackError = "此设备没有可用的播放来源"
                return@LaunchedEffect
            }
            session = vm.library.session(source.first, (vm.library.setting("seconds")?.toLongOrNull() ?: 5) * 1000)
            val path = if (source.second.startsWith("https://")) {
                vm.store.bridge.lease(source.first, source.second).also { resource = it }.url
            } else source.second
            val dll = vm.store.mpvPath() ?: error("请选择 libmpv")
            val native = Mpv(dll, Native.getComponentID(canvas))
            player = native
            vm.mpv = native
            native.open(path, if (card.completed) 0 else card.position)
            native.set("speed", speed.toString())
            var idleTicks = 0
            while (isActive) {
                delay(220)
                val idle = native.get("idle-active") == "yes"
                idleTicks = if (idle) idleTicks + 1 else 0
                if (idleTicks > 12) { vm.playbackError = "视频未能打开，请检查文件或来源"; break }
                val waiting = native.get("paused-for-cache") == "yes"
                playing = !idle && !waiting && native.get("pause") == "no"
                vm.elapsed = native.ms("time-pos")
                vm.duration = native.ms("duration").takeIf { it > 0 } ?: video.duration
                session.sample(System.nanoTime() / 1_000_000, vm.elapsed, playing && seek == null, vm.duration, speed)
                if (session.elapsed - lastSaved > 5000 || (session.reached && !seen)) save()
                val preload = PlaybackBudget.next(native.ms("demuxer-cache-duration"), playing, seek != null,
                    native.get("demuxer-cache-state/eof") == "yes")
                val upcoming = vm.cards.asSequence().drop(vm.playerIndex + 1).filterNot { it.disliked }
                    .take(3).map { it.video }.toList()
                vm.store.media.preload(upcoming, preload)
                if (native.get("eof-reached") == "yes") {
                    save(true)
                    playing = false
                    if (vm.continuous) vm.advance(1)
                    break
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LinkageError) {
            vm.playbackError = "libmpv 加载失败，请检查 64 位 DLL 和依赖"
        } catch (_: Exception) {
            vm.playbackError = "无法播放该视频"
        } finally {
            save()
            if (vm.mpv === player) vm.mpv = null
            vm.store.media.prioritizePlayback()
            resource?.close()
            player?.close()
            vm.synchronize()
        }
    }

    Column(Modifier.fillMaxSize().background(Back)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            DeskIcon(Icons.AutoMirrored.Outlined.ArrowBack, "返回") { vm.leavePlayer() }
            Text(video.caption.ifBlank { video.fileName.ifBlank { video.chatName } },
                Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(vm.status, color = Muted, fontSize = 12.sp)
            TextButton(onClick = { vm.continuous = !vm.continuous }) { Text(if (vm.continuous) "连续播放中" else "连续播放") }
            DeskIcon(Icons.Outlined.Fullscreen, "全屏") { vm.fullscreen = !vm.fullscreen }
        }
        Row(Modifier.weight(1f).fillMaxWidth()) {
            Box(Modifier.weight(1f).fillMaxHeight().background(Color.Black), contentAlignment = Alignment.Center) {
                if (vm.playbackError.isEmpty()) {
                    SwingPanel(factory = {
                        JPanel(BorderLayout()).apply { isFocusable = false; add(canvas, BorderLayout.CENTER) }
                    }, modifier = Modifier.fillMaxSize(), background = Color.Black)
                } else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(vm.playbackError)
                    TextButton(onClick = { vm.playbackError = ""; retry++ }) { Text("重试") }
                }
            }
            if (!vm.fullscreen) {
                Column(Modifier.width(270.dp).fillMaxHeight().padding(14.dp)) {
                    Text("播放队列", fontSize = 19.sp)
                    Text(video.chatName + " · " + desktopDate(video.sent), color = Muted, fontSize = 12.sp)
                    Spacer(Modifier.height(12.dp))
                    LazyColumn {
                        items(vm.cards.size) { n ->
                            val row = vm.cards[n]
                            DeskButton(if (row.watched) Icons.Outlined.CheckCircle else Icons.Outlined.PlayArrow,
                                row.video.caption.ifBlank { row.video.fileName.ifBlank { row.video.chatName } },
                                selected = vm.playerIndex == n) { vm.play(n) }
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(durationText((seek?.toLong() ?: vm.elapsed).coerceAtLeast(1)))
            Slider(value = (seek ?: vm.elapsed.toFloat()).coerceIn(0f, vm.duration.coerceAtLeast(1).toFloat()),
                valueRange = 0f..vm.duration.coerceAtLeast(1).toFloat(), onValueChange = {
                    seek = it; vm.store.media.prioritizePlayback()
                }, onValueChangeFinished = {
                    seek?.let { vm.mpv?.seek(it.toLong()) }
                    seek = null
                }, modifier = Modifier.weight(1f).padding(horizontal = 16.dp))
            Text(durationText(vm.duration))
        }
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 20.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            DeskIcon(Icons.Outlined.SkipPrevious, "上一条") { vm.advance(-1) }
            DeskIcon(if (playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, "播放或暂停") {
                if (vm.mpv != null) vm.mpv?.toggle() else retry++
            }
            DeskIcon(Icons.Outlined.SkipNext, "下一条") { vm.advance(1) }
            TextButton(onClick = {
                speed = if (speed >= 2f) 1f else speed + .25f
                vm.mpv?.set("speed", speed.toString())
            }) { Text(speed.toString() + "×") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { vm.action(card, if (card.watched) Action.RESET else Action.WATCH) }) {
                Text(if (card.watched) "标为未看" else "标为已看")
            }
            TextButton(onClick = { vm.favorites(listOf(card)) }) {
                Text(if (card.favorite) "编辑收藏夹" else "收藏到…")
            }
            Button(onClick = { vm.action(card, Action.DISLIKE) }) { Text("不感兴趣 · S") }
        }
    }
}
