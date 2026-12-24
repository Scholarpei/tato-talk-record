package tato

import android.app.Activity
import android.graphics.Bitmap
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.Image
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*
import kotlin.math.abs

@OptIn(UnstableApi::class)
internal fun RecordApp.createPlayer(): ExoPlayer {
    val buffer = DefaultLoadControl.Builder().apply {
        if (metered) {
            setBufferDurationsMs(7000, 35000, 800, 1800)
            setPrioritizeTimeOverSizeThresholds(true)
        } else {
            setBufferDurationsMs(15000, 90000, 800, 1800)
            setTargetBufferBytes(48 * 1024 * 1024)
            setPrioritizeTimeOverSizeThresholds(false)
        }
    }.build()
    return ExoPlayer.Builder(this).setLoadControl(buffer).build()
}

internal fun RecordApp.startupLanes(video: Video) =
    if (!metered && video.size >= 64L * 1024 * 1024) 32 else 8

private fun setSystemBarsHidden(activity: Activity, hidden: Boolean) {
    val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
    controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    if (hidden) controller.hide(WindowInsetsCompat.Type.systemBars())
    else controller.show(WindowInsetsCompat.Type.systemBars())
}

private fun clock(ms: Long) = if (ms <= 0) "0:00" else durationText(ms)

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(vm: LibraryViewModel, queue: QueueState) {
    val context = LocalContext.current
    val activity = context as? Activity
    val owner = LocalLifecycleOwner.current
    val media = vm.app.media
    val player = remember { vm.app.createPlayer() }
    var index by remember { mutableIntStateOf(queue.index) }
    var attempt by remember { mutableIntStateOf(0) }
    var help by remember { mutableStateOf<String?>(null) }
    var changing by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var continuous by remember { mutableStateOf(queue.continuous) }
    var explicitPlay by remember { mutableStateOf(!queue.continuous) }
    var playing by remember { mutableStateOf(false) }
    var waiting by remember { mutableStateOf(true) }
    var time by remember { mutableLongStateOf(0) }
    var duration by remember { mutableLongStateOf(0) }
    var bufferedUntil by remember { mutableLongStateOf(0) }
    var cachedSpans by remember { mutableStateOf<List<CachedSpan>>(emptyList()) }
    var seek by remember { mutableStateOf<Float?>(null) }
    var current by remember { mutableStateOf<WatchSession?>(null) }
    var lease by remember { mutableStateOf<Bridge.Lease?>(null) }
    var activeLanes by remember { mutableIntStateOf(0) }
    var peakLanes by remember { mutableIntStateOf(0) }
    var throughput by remember { mutableStateOf("0.0") }
    var speed by remember { mutableFloatStateOf(1f) }
    var fullscreen by remember { mutableStateOf(false) }
    var chrome by remember { mutableStateOf(true) }
    var videoWidth by remember { mutableIntStateOf(0) }
    var videoHeight by remember { mutableIntStateOf(0) }
    var barLeft by remember { mutableFloatStateOf(0f) }
    var barTop by remember { mutableFloatStateOf(0f) }
    var barWidth by remember { mutableFloatStateOf(0f) }
    var previewFrame by remember { mutableStateOf<Pair<Long, Bitmap>?>(null) }
    var seekOrigin by remember { mutableLongStateOf(0) }
    val cards = queue.review?.let { listOf(it) } ?: vm.cards
    val card = cards.getOrNull(index)
    if (card == null) {
        LaunchedEffect(Unit) { vm.leavePlayer() }
        return
    }
    var selectedVersion by remember(card.video.rowId) { mutableStateOf<Video?>(null) }
    val video = selectedVersion ?: card.video
    val failedSources = remember(video.rowId) { mutableSetOf<String>() }
    var retryAt by remember(video.rowId) { mutableStateOf<Long?>(null) }
    val preview = remember(video.rowId, attempt) {
        FramePreview(context.applicationContext).also { created ->
            created.onFrame = { bucket, bitmap -> previewFrame = bucket to bitmap }
        }
    }
    DisposableEffect(preview) { onDispose { preview.close() } }

    fun save(end: Boolean = false) {
        current?.checkpoint(end)?.let(vm::progress)
    }
    fun leave() {
        save()
        current = null
        vm.leavePlayer()
    }
    fun advance(direction: Int, skipDisliked: Boolean = true, automatic: Boolean = false) {
        if (changing) return
        var target = index + direction
        while (target in cards.indices && skipDisliked && cards[target].disliked) target += direction
        if (target !in cards.indices) {
            vm.notice(if (direction > 0) "已到末尾" else "已是第一条")
            if (direction > 0 && card.disliked) leave()
            return
        }
        changing = true
        save()
        current = null
        player.stop()
        lease?.close()
        media.prioritizePlayback()
        explicitPlay = !automatic
        index = target
    }

    // The centre button owns play and pause, the bottom button owns fullscreen. Tapping the picture
    // only shows or hides the controls, so a paused video stays paused whatever the user taps.
    fun enterFullscreen() {
        if (fullscreen) return
        fullscreen = true
        val portraitVideo = when {
            videoWidth > 0 && videoHeight > 0 -> videoHeight > videoWidth
            video.width > 0 && video.height > 0 -> video.height > video.width
            else -> false
        }
        activity?.requestedOrientation = if (portraitVideo) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        activity?.let { setSystemBarsHidden(it, true) }
    }
    fun exitFullscreen() {
        if (!fullscreen) return
        fullscreen = false
        chrome = true
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        activity?.let { setSystemBarsHidden(it, false) }
    }

    DisposableEffect(player, owner) {
        // A previous fullscreen session left the wall locked to portrait; let this one follow the device.
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                player.pause()
                media.prioritizePlayback()
                save()
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            player.release()
            lease?.close()
            media.prioritizePlayback()
            // The wall is a portrait screen; a landscape player session must not leak into it.
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            activity?.let { setSystemBarsHidden(it, false) }
        }
    }
    BackHandler { if (fullscreen) exitFullscreen() else leave() }

    LaunchedEffect(chrome, playing, seek, waiting) {
        // Bilibili-style: controls fade while the video plays in either orientation, and stay
        // while paused, buffering or scrubbing.
        if (chrome && playing && seek == null && !waiting) {
            delay(4000)
            chrome = false
        }
    }

    LaunchedEffect(video.rowId, attempt) {
        changing = false
        media.prioritizePlayback()
        lease?.close()
        lease = null
        activeLanes = 0
        peakLanes = 0
        throughput = "0.0"
        player.stop()
        current = null
        waiting = true
        help = null
        time = 0
        bufferedUntil = 0
        videoWidth = 0
        videoHeight = 0
        previewFrame = null
        cachedSpans = emptyList()
        seek = null
        duration = video.duration
        if (queue.review == null && index + 12 >= cards.size) vm.more()
        val excluded = failedSources.toSet()
        val retained = explicitPlay
        val target = withContext(Dispatchers.IO) {
            runCatching { media.locate(video, excluded, allowRetained = retained) }.getOrNull()
        }
        if (target == null) {
            waiting = false
            help = when {
                excluded.isNotEmpty() -> "同一文件的可用来源均读取失败"
                video.unavailable && !retained -> "原消息已失效，点按重试可尝试播放保留的文件"
                video.unavailable -> "原消息已失效，当前无法读取文件。本地记录已保留。"
                else -> "此设备缺少该视频的播放来源"
            }
            return@LaunchedEffect
        }
        val (source, address) = target
        when {
            address == "cache:" -> vm.notice("原消息已失效，正在播放本机缓存")
            source.unavailable -> vm.notice("原消息已失效，原视频仍可读取")
            source.rowId != video.rowId -> vm.notice("已切换到同一文件的其他来源")
        }
        cachedSpans = withContext(Dispatchers.IO) { media.cache.cachedSpans(source) }
        val playable = if (address.startsWith("content:")) address else {
            // Bound the first batch to 8 MiB on large clips, 2 MiB otherwise.
            val startup = vm.app.startupLanes(source)
            vm.app.bridge.lease(source, address, startupLanes = startup).also { lease = it }.url
        }
        preview.open(playable, source.size)
        val (watch, resume) = withContext(Dispatchers.IO) {
            vm.library.session(source, vm.seconds * 1000L) to vm.library.playhead(source.fileId)
        }
        current = watch
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (watch !== current) return
                playing = isPlaying
                watch.sample(SystemClock.elapsedRealtime(), player.currentPosition, isPlaying, player.duration, player.playbackParameters.speed)
            }
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (watch !== current) return
                videoWidth = videoSize.width
                videoHeight = videoSize.height
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (watch !== current) return
                waiting = state == Player.STATE_BUFFERING
                if (waiting) media.prioritizePlayback()
                if (state == Player.STATE_ENDED && !changing) {
                    save(true)
                    if (continuous) advance(1, automatic = true)
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                if (watch !== current) return
                TatoDiagnostics.error("player", "media3 playback error code=${error.errorCode}", error)
                media.prioritizePlayback()
                if (error.errorCode in 2000..2999 && card.sources > 1 && failedSources.add(source.rowId)) {
                    retryAt = player.currentPosition.coerceAtLeast(0)
                    save()
                    current = null
                    attempt++
                } else {
                    waiting = false
                    help = "播放失败，检查网络或重新选择来源"
                }
            }
        }
        player.addListener(listener)
        try {
            val ticket = lease?.ticket
            var sampleStart = SystemClock.elapsedRealtime()
            var sampleBytes = 0L
            val start = retryAt ?: if (resume.second) 0L else resume.first
            retryAt = null
            player.setMediaItem(MediaItem.fromUri(playable), start)
            player.prepare()
            player.setPlaybackSpeed(speed)
            player.playWhenReady = true
            var lastWrite = 0L
            var lastCacheScan = 0L
            var marked = card.watched
            while (isActive && current === watch) {
                delay(250)
                time = player.currentPosition
                bufferedUntil = player.bufferedPosition
                if (player.duration > 0) duration = player.duration
                preview.durationMs = duration
                val clock = SystemClock.elapsedRealtime()
                if (ticket != null) {
                    activeLanes = ticket.activeLanes
                    peakLanes = ticket.peakLanes
                    val elapsed = clock - sampleStart
                    if (elapsed >= 1000) {
                        val bytes = ticket.networkBytes
                        throughput = String.format(java.util.Locale.ROOT, "%.1f", (bytes - sampleBytes) / (elapsed * 1000.0))
                        sampleStart = clock
                        sampleBytes = bytes
                    }
                }
                if (clock - lastCacheScan >= 750) {
                    lastCacheScan = clock
                    cachedSpans = withContext(Dispatchers.IO) { vm.app.media.cache.cachedSpans(source) }
                }
                watch.sample(SystemClock.elapsedRealtime(), time, player.isPlaying && seek == null, duration, player.playbackParameters.speed)
                if (watch.elapsed - lastWrite >= 5000 || (!marked && watch.reached)) {
                    lastWrite = watch.elapsed
                    save()
                    if (watch.reached) marked = true
                }
                val plan = PlaybackBudget.next(player.bufferedPosition - time, player.isPlaying,
                    seek != null, duration > 0 && player.bufferedPosition >= duration, vm.app.metered)
                val upcoming = cards.asSequence().drop(index + 1).filterNot { it.disliked }
                    .take(3).map { it.video }.toList()
                media.preload(upcoming, plan)
            }
        } finally {
            player.removeListener(listener)
            vm.fingerprint(source)
        }
    }

    fun toggle() {
        if (player.isPlaying) {
            player.pause()
            save()
        } else if (player.playbackState == Player.STATE_ENDED) {
            attempt++
        } else player.play()
    }

    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val toggleFullscreen: () -> Unit = { if (fullscreen) exitFullscreen() else enterFullscreen() }
    val bookmark: @Composable () -> Unit = {
        Tool(if (card.favorite) Icons.Outlined.Bookmark else Icons.Outlined.BookmarkBorder, "收藏",
            if (card.favorite) Aqua else Ink) { vm.saving = listOf(card) }
    }
    val dislike: @Composable () -> Unit = {
        FilledTonalButton(enabled = !changing, onClick = {
            if (changing) return@FilledTonalButton
            changing = true
            player.pause()
            save()
            vm.act(listOf(card), Action.DISLIKE, onFailure = { changing = false }, onDone = {
                changing = false
                if (index == cards.lastIndex) leave() else advance(1)
            })
        }) { Text("不感兴趣") }
    }
    val transport: @Composable RowScope.() -> Unit = {
        Tool(Icons.Outlined.SkipPrevious, "上一条") { advance(-1, false) }
        Tool(if (playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, "播放或暂停") { toggle() }
        Tool(Icons.Outlined.SkipNext, "下一条") { advance(1) }
    }
    val speedButton: @Composable () -> Unit = {
        TextButton(onClick = {
            speed = when (speed) { 1f -> 1.25f; 1.25f -> 1.5f; 1.5f -> 2f; else -> 1f }
            player.setPlaybackSpeed(speed)
        }) { Text(speed.toString() + "×") }
    }
    val fullscreenButton: @Composable () -> Unit = {
        Tool(if (fullscreen) Icons.Outlined.FullscreenExit else Icons.Outlined.Fullscreen,
            if (fullscreen) "退出全屏" else "全屏", onClick = toggleFullscreen)
    }
    val seekRow: @Composable RowScope.() -> Unit = {
        Text(clock((seek?.toLong() ?: time)) + " / " + durationText(duration),
            style = MaterialTheme.typography.labelSmall, color = Hint, modifier = Modifier.padding(end = 8.dp))
        BufferedSeekBar(
            value = seek ?: time.toFloat(),
            duration = duration,
            bufferedUntil = bufferedUntil,
            cached = cachedSpans,
            fileSize = video.size,
            enabled = duration > 0,
            modifier = Modifier.weight(1f).onGloballyPositioned { bounds ->
                val rect = bounds.boundsInRoot()
                barLeft = rect.left
                barTop = rect.top
                barWidth = rect.width
            },
            onValueChange = {
                if (seek == null) seekOrigin = time
                seek = it; media.prioritizePlayback(); preview.request(it.toLong())
            },
            onValueChangeFinished = {
                seek?.toLong()?.let { target ->
                    current?.sample(SystemClock.elapsedRealtime(), target, false, discontinuity = true)
                    player.seekTo(target)
                }
                seek = null
            }
        )
        Text(durationText(duration), style = MaterialTheme.typography.labelSmall)
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(factory = { PlayerView(it).apply {
            useController = false
            this.player = player
            keepScreenOn = true
        } }, modifier = Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().pointerInput(video.rowId, card.favorite) {
            detectTapGestures(
                onTap = { chrome = !chrome },
                onDoubleTap = { vm.bookmark(card) },
                onLongPress = { player.setPlaybackSpeed(2f) },
                onPress = { tryAwaitRelease(); player.setPlaybackSpeed(speed) }
            )
        }.pointerInput(video.rowId) {
            var drag = 0f
            detectVerticalDragGestures(
                onDragStart = { drag = 0f },
                onDragEnd = { if (abs(drag) > 65.dp.toPx()) advance(if (drag < 0) 1 else -1, drag < 0) }
            ) { _, delta -> drag += delta }
        }.pointerInput(video.rowId) {
            // Horizontal swipes scrub relative to the seek bar width; the release performs the seek.
            var total = 0f
            detectHorizontalDragGestures(
                onDragStart = {
                    chrome = true
                    seekOrigin = player.currentPosition.coerceIn(0, duration)
                    total = 0f
                    media.prioritizePlayback()
                },
                onDragEnd = {
                    seek?.toLong()?.let { target ->
                        current?.sample(SystemClock.elapsedRealtime(), target, false, discontinuity = true)
                        player.seekTo(target)
                    }
                    seek = null
                },
                onDragCancel = { seek = null }
            ) { change, delta ->
                change.consume()
                total += delta
                if (duration > 0) {
                    val span = if (barWidth > 0f) barWidth else size.width.toFloat()
                    seek = (seekOrigin + total / span * duration).coerceIn(0f, duration.toFloat())
                    preview.request(seek!!.toLong())
                }
            }
        })
        if (waiting) CircularProgressIndicator(Modifier.align(Alignment.Center))
        else if (help != null) {
            Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(help.orEmpty())
                Row {
                    TextButton(onClick = { explicitPlay = true; failedSources.clear(); attempt++ }) { Text("重试") }
                    TextButton(onClick = { expanded = true }) { Text("查看来源") }
                    TextButton(onClick = { advance(1) }) { Text("下一条") }
                }
            }
        } else AnimatedVisibility(visible = chrome, enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.align(Alignment.Center)) {
            Box(Modifier.size(72.dp).clip(CircleShape).background(Color.Black.copy(alpha = .35f))
                .border(1.dp, Color.White.copy(alpha = .28f), CircleShape)
                .clickable(role = Role.Button, onClick = ::toggle), contentAlignment = Alignment.Center) {
                Icon(if (playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                    if (playing) "暂停" else "继续播放", Modifier.size(38.dp), tint = Color.White)
            }
        }
        AnimatedVisibility(visible = chrome, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxWidth().background(Color.Black.copy(alpha = .6f)).statusBarsPadding()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Tool(Icons.AutoMirrored.Outlined.ArrowBack, "返回") { leave() }
                        Text("${index + 1} / ${cards.size}", color = Ink)
                        if (landscape) Text(
                            listOf(video.chatName, video.caption.ifBlank { video.fileName }).filter { it.isNotBlank() }.joinToString(" · "),
                            Modifier.weight(1f).padding(horizontal = 12.dp), color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        else Spacer(Modifier.weight(1f))
                        TextButton(onClick = { continuous = !continuous }) { Text(if (continuous) "连续播放中" else "连续播放") }
                        Tool(Icons.Outlined.MoreVert, "更多") { expanded = true }
                    }
                    if (lease != null) {
                        val ahead = (bufferedUntil - time).coerceAtLeast(0) / 1000
                        Text("实际 $activeLanes/${vm.app.bridge.parallelism} 路 · 峰值 $peakLanes 路 · $throughput MB/s · 缓冲 ${ahead}s",
                            Modifier.padding(horizontal = 14.dp).padding(bottom = 8.dp),
                            style = MaterialTheme.typography.labelMedium, color = Aqua)
                    }
                }
                Spacer(Modifier.weight(1f))
                Column(Modifier.fillMaxWidth().navigationBarsPadding()
                    .background(Color.Black.copy(alpha = .48f)).padding(horizontal = 12.dp)) {
                    if (landscape) {
                        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically, content = seekRow)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            transport()
                            speedButton()
                            fullscreenButton()
                            Spacer(Modifier.weight(1f))
                            bookmark()
                            dislike()
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(video.chatName, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(video.caption.ifBlank { video.fileName.ifBlank { dateLabel(video.sent) } },
                                    style = MaterialTheme.typography.bodySmall, color = Hint, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            bookmark()
                            dislike()
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, content = seekRow)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            transport()
                            speedButton()
                            fullscreenButton()
                        }
                    }
                }
            }
        }
        seek?.let { dragging ->
            val target = dragging.toLong()
            val popupWidth = 132.dp
            val popupHeight = 100.dp
            val density = LocalDensity.current
            val inset = with(density) { 10.dp.toPx() }
            val barPx = barWidth - 2 * inset
            val thumb = barLeft + inset + (dragging / duration.coerceAtLeast(1).toFloat()) * barPx
            val x = (with(density) { thumb.toDp() } - popupWidth / 2).coerceIn(
                with(density) { barLeft.toDp() }, with(density) { (barLeft + barWidth).toDp() } - popupWidth)
            val y = with(density) { barTop.toDp() } - popupHeight - 6.dp
            Box(Modifier.offset { IntOffset(x.roundToPx(), y.roundToPx()) }.size(popupWidth, popupHeight),
                contentAlignment = Alignment.BottomCenter) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.fillMaxWidth().height(74.dp).clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = .55f)).border(1.dp, Color.White.copy(alpha = .18f), RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center) {
                        previewFrame?.takeIf { it.first == preview.bucket(target) }?.second?.let {
                            Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                        } ?: CircularProgressIndicator(Modifier.size(18.dp), color = Hint, strokeWidth = 2.dp)
                    }
                    val delta = (target - seekOrigin) / 1000
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(clock(target), color = Ink, style = MaterialTheme.typography.labelMedium)
                        if (abs(delta) >= 1) Text("  " + (if (delta < 0) "−" else "+") + abs(delta) + "s",
                            color = Hint, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
    if (expanded) CardActions(vm, card.copy(video = video), { expanded = false }, choose = null,
        playVersion = { target ->
            save()
            current = null
            player.stop()
            lease?.close()
            media.prioritizePlayback()
            explicitPlay = true
            if (target.rowId == video.rowId) {
                failedSources.clear()
                attempt++
            }
            selectedVersion = target
        })
}

@Composable
private fun BufferedSeekBar(
    value: Float,
    duration: Long,
    bufferedUntil: Long,
    cached: List<CachedSpan>,
    fileSize: Long,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit
) {
    val maximum = duration.coerceAtLeast(1).toFloat()
    val shown = value.coerceIn(0f, maximum)
    Box(modifier.height(48.dp)) {
        Canvas(Modifier.matchParentSize().padding(horizontal = 10.dp)) {
            val center = size.height / 2f
            val width = size.width
            if (width <= 0f) return@Canvas
            fun x(time: Long): Float = (time.coerceIn(0, duration).toFloat() / maximum * width)
            fun segment(start: Long, end: Long, color: Color, stroke: Float) {
                if (end <= start) return
                drawLine(color, Offset(x(start), center), Offset(x(end), center), stroke, StrokeCap.Round)
            }
            drawLine(Hint.copy(alpha = .28f), Offset(0f, center), Offset(width, center), 4.dp.toPx(), StrokeCap.Round)
            if (fileSize > 0 && duration > 0) {
                for (span in cached) {
                    val start = (span.start.toDouble() / fileSize * duration).toLong()
                    val end = (span.end.toDouble() / fileSize * duration).toLong()
                    segment(start, end, Aqua.copy(alpha = .28f), 9.dp.toPx())
                }
            }
            if (bufferedUntil > 0 && duration > 0) {
                segment(
                    value.toLong().coerceAtLeast(0),
                    bufferedUntil,
                    Aqua.copy(alpha = .68f),
                    9.dp.toPx()
                )
            }
            drawLine(Aqua, Offset(0f, center), Offset(shown / maximum * width, center), 4.dp.toPx(), StrokeCap.Round)
        }
        Slider(
            value = shown,
            onValueChange = onValueChange,
            valueRange = 0f..maximum,
            onValueChangeFinished = onValueChangeFinished,
            enabled = enabled,
            colors = SliderDefaults.colors(
                thumbColor = Aqua,
                activeTrackColor = Color.Transparent,
                inactiveTrackColor = Color.Transparent,
                disabledActiveTrackColor = Color.Transparent,
                disabledInactiveTrackColor = Color.Transparent,
                disabledThumbColor = Hint
            ),
            modifier = Modifier.matchParentSize()
        )
    }
}
