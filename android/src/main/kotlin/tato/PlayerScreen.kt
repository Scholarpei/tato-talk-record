package tato

import android.Manifest
import android.app.Activity
import android.graphics.Bitmap
import android.media.AudioManager
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import android.view.SurfaceView
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.abs
import kotlin.math.roundToInt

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
    val renderers = DefaultRenderersFactory(this).setMediaCodecSelector(playbackCodecs).setEnableDecoderFallback(true)
    return ExoPlayer.Builder(this, renderers)
        // Music stream with audio focus: a call pauses playback and resumes afterwards, and
        // unplugging headphones pauses instead of blasting the speaker.
        .setAudioAttributes(AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .setLoadControl(buffer)
        .build()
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

private const val SKIP_SECONDS = 10
private const val SWITCH_DISTANCE_DP = 65
private const val FULLSCREEN_SWIPE_DP = 48

// Text sits on arbitrary video frames, so both control bars carry a gradient scrim. The darkest
// stops stay above 0.6 alpha, which keeps white text above WCAG AA even over a white frame.
private val TopScrim = Brush.verticalGradient(
    0f to Color.Black.copy(alpha = 0.90f),
    0.7f to Color.Black.copy(alpha = 0.74f),
    1f to Color.Black.copy(alpha = 0.58f)
)
private val BottomScrim = Brush.verticalGradient(
    0f to Color.Black.copy(alpha = 0.74f),
    1f to Color.Black.copy(alpha = 0.95f)
)

/** A transient pill above the picture. Sticky ones stay until the gesture ends. */
private data class Hud(val icon: ImageVector?, val text: String, val sticky: Boolean = false)
private data class SkipHint(val forward: Boolean, val seconds: Int)
private data class TapMark(val at: Long, val position: Offset)
private enum class DragMode { SEEK, SWITCH, BRIGHTNESS, VOLUME, FULLSCREEN }
private sealed interface Touch
private class TapUp(val position: Offset, val at: Long) : Touch
private class DragStart(val position: Offset) : Touch
private data object Cancelled : Touch

// Brightness is scoped to this window; the system setting is only read as the starting value.
private fun windowBrightness(activity: Activity?): Float {
    activity ?: return 0.5f
    activity.window.attributes.screenBrightness.takeIf { it >= 0f }?.let { return it }
    return runCatching { Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f }
        .getOrDefault(0.5f).coerceIn(0f, 1f)
}
private fun setWindowBrightness(activity: Activity?, value: Float) {
    activity?.window?.let { window -> window.attributes = window.attributes.also { it.screenBrightness = value } }
}
private fun resetWindowBrightness(activity: Activity?) = setWindowBrightness(activity, WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
private fun musicVolume(activity: Activity?): Float {
    val audio = activity?.getSystemService(AudioManager::class.java) ?: return 0.5f
    return audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
}
private fun setMusicVolume(activity: Activity?, value: Float) {
    val audio = activity?.getSystemService(AudioManager::class.java) ?: return
    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    audio.setStreamVolume(AudioManager.STREAM_MUSIC, (value * max).roundToInt().coerceIn(0, max), 0)
}

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(vm: LibraryViewModel, queue: QueueState) {
    val context = LocalContext.current
    val activity = context as? Activity
    val owner = LocalLifecycleOwner.current
    val media = vm.app.media
    val options = remember { PlaybackOptions(context) }
    var stopped by remember { mutableStateOf(false) }
    var sleepExpired by remember { mutableStateOf(false) }
    var index by remember { mutableIntStateOf(queue.index) }
    var attempt by remember { mutableIntStateOf(0) }
    var help by remember { mutableStateOf<String?>(null) }
    var changing by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var subtitleMenu by remember { mutableStateOf(false) }
    var editingStyle by remember { mutableStateOf(false) }
    val subtitlePrefs = remember { context.getSharedPreferences("player-subtitles", 0) }
    var subtitleStyle by remember { mutableStateOf(SubtitleStyle.from(subtitlePrefs.getString("style", null))) }
    var subtitles by remember { mutableStateOf(emptyList<SubtitleTrack>()) }
    // The wall's 连续播放 entry starts a sequential session; every change here is remembered.
    var order by remember { mutableStateOf(if (queue.continuous) PlayRepeat.ORDER else vm.playOrder) }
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
    var speed by remember { mutableFloatStateOf(vm.speed) }
    var fullscreen by remember { mutableStateOf(false) }
    var chrome by remember { mutableStateOf(true) }
    val display = remember { context.getSharedPreferences("player-display", 0) }
    var aspect by remember { mutableStateOf(VideoAspect.entries.firstOrNull { it.name == display.getString("aspect", null) } ?: VideoAspect.FIT) }
    var direction by remember { mutableStateOf(FullDirection.entries.firstOrNull { it.name == display.getString("direction", null) } ?: FullDirection.VIDEO) }
    var autoEnter by remember { mutableStateOf(display.getBoolean("enter", false)) }
    var autoExit by remember { mutableStateOf(display.getBoolean("exit", false)) }
    var locked by remember { mutableStateOf(false) }
    var displayMenu by remember { mutableStateOf(false) }
    var capturing by remember { mutableStateOf(false) }
    var surface by remember { mutableStateOf<SurfaceView?>(null) }
    var videoWidth by remember { mutableIntStateOf(0) }
    var videoHeight by remember { mutableIntStateOf(0) }
    var seekOrigin by remember { mutableLongStateOf(0) }
    var seekCancel by remember { mutableStateOf(false) }
    var hud by remember { mutableStateOf<Hud?>(null) }
    var skipHint by remember { mutableStateOf<SkipHint?>(null) }
    var lastTap by remember { mutableStateOf<TapMark?>(null) }
    var countdown by remember { mutableStateOf<Int?>(null) }
    var cancelAdvance by remember { mutableStateOf(false) }
    var resumeHint by remember { mutableStateOf<Long?>(null) }
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val viewConfiguration = LocalViewConfiguration.current
    var pendingDownload by remember { mutableStateOf<Pair<Video, String>?>(null) }
    val downloadPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val target = pendingDownload
        pendingDownload = null
        if (target != null) {
            if (granted) vm.downloads.start(target.first, target.second)
            else vm.notice("需要存储权限才能保存到相册")
        }
    }
    val cards = queue.review?.let { listOf(it) } ?: vm.cards
    val card = cards.getOrNull(index)
    if (card == null) {
        LaunchedEffect(Unit) { vm.leavePlayer() }
        return
    }
    val player = remember { vm.app.createPlayer() }
    var selectedVersion by remember { mutableStateOf<Video?>(null) }
    val video = selectedVersion ?: card.video
    var zoom by remember(video.rowId, fullscreen, aspect) { mutableFloatStateOf(1f) }
    var compatibility by remember { mutableStateOf<PlatformPlayback?>(null) }
    fun seekPlayer(position: Long) {
        compatibility?.restart(position) ?: player.seekTo(position)
    }
    LaunchedEffect(video.rowId) { vm.downloads.refreshExisting(video) }
    val failedSources = remember { mutableSetOf<String>() }
    var retryAt by remember { mutableStateOf<Long?>(null) }
    var downloadTarget by remember { mutableStateOf<Pair<Video, String>?>(null) }
    fun startDownload() {
        val target = downloadTarget
        TatoDiagnostics.info(
            "player",
            "downloadTap hasTarget=${target != null} status=${vm.downloads.state(video.fileId)?.status}"
        )
        if (target == null) {
            vm.notice("当前视频没有可下载的来源")
            return
        }
        if (needsStoragePermission(context)) {
            pendingDownload = target
            downloadPermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else vm.downloads.toggle(target.first, target.second)
    }
    // Keyed per video so the first drag on the next clip cannot show the previous clip's picture.
    var previewFrame by remember { mutableStateOf<Pair<Long, Bitmap>?>(null) }
    var preview by remember { mutableStateOf<FramePreview?>(null) }

    fun save(end: Boolean = false) {
        current?.checkpoint(end)?.let(vm::progress)
    }
    fun leave() {
        save()
        current = null
        TatoDiagnostics.info("player", "leave")
        vm.leavePlayer()
    }
    fun advance(direction: Int, skipDisliked: Boolean = true, automatic: Boolean = false, wrap: Boolean = false) {
        if (changing) return
        var target = index + direction
        if (wrap && cards.isNotEmpty() && target !in cards.indices) target = if (direction > 0) 0 else cards.lastIndex
        while (target in cards.indices && skipDisliked && cards[target].disliked && target != index) target += direction
        if (target !in cards.indices || target == index) {
            vm.notice(if (direction > 0) "已到末尾" else "已是第一条")
            if (direction > 0 && cards.getOrNull(index)?.disliked == true) leave()
            return
        }
        changing = true
        save()
        current = null
        player.stop()
        lease?.close()
        media.prioritizePlayback()
        if (!automatic) sleepExpired = false
        explicitPlay = !automatic
        selectedVersion = null
        if (options.stopAtEnd) options.timer()
        index = target
    }
    LaunchedEffect(Unit) {
        if (queue.continuous && vm.playOrder != PlayRepeat.ORDER) {
            vm.playOrder = PlayRepeat.ORDER
            vm.save("repeat", PlayRepeat.ORDER.name)
        }
    }

    // The centre button owns play and pause, the bottom button owns fullscreen. Tapping the picture
    // only shows or hides the controls, so a paused video stays paused whatever the user taps.
    fun applyDirection() {
        val portraitVideo = when {
            videoWidth > 0 && videoHeight > 0 -> videoHeight > videoWidth
            video.width > 0 && video.height > 0 -> video.height > video.width
            else -> false
        }
        val requested = direction.orientation(portraitVideo)
        if (activity?.requestedOrientation == requested) return
        activity?.requestedOrientation = requested
        TatoDiagnostics.info("player", "fullscreen direction=$direction portrait=$portraitVideo")
    }
    fun enterFullscreen() {
        if (fullscreen) return
        fullscreen = true
        applyDirection()
        activity?.let { setSystemBarsHidden(it, true) }
    }
    LaunchedEffect(direction, videoWidth, videoHeight, video.rowId, options.pip) {
        if (fullscreen && !options.pip) applyDirection()
    }
    fun exitFullscreen() {
        if (!fullscreen) return
        fullscreen = false
        displayMenu = false
        chrome = true
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        activity?.let { setSystemBarsHidden(it, false) }
    }

    fun enterPip(): Boolean {
        if (player.currentMediaItem == null || player.playbackState == Player.STATE_IDLE) return false
        return activity?.enterPlayerPip(videoWidth, videoHeight) == true
    }
    PlayerPip(activity as? ComponentActivity, options) {
        if (player.isPlaying && !capturing && !expanded && !options.guide) enterPip()
    }
    fun back() {
        if (options.autoPip && player.isPlaying && enterPip()) return
        leave()
    }
    fun stopForSleep() {
        options.timer()
        sleepExpired = true
        player.pause()
        save()
        chrome = true
        countdown = null
        TatoDiagnostics.info("player", "sleep expired posMs=${player.currentPosition}")
    }
    LaunchedEffect(player) {
        // A deadline survives clip changes. Recalculate on return from deep sleep,
        // where Handler delays use uptime but the timer uses elapsed realtime.
        snapshotFlow { options.deadline to stopped }.collectLatest { (deadline, _) ->
            if (deadline > 0) {
                delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                if (options.deadline == deadline) stopForSleep()
            }
        }
    }
    DisposableEffect(player, owner) {
        val connection = PlaybackConnection(vm.app, player, { step ->
            TatoDiagnostics.info("player", "media skip=$step index=$index")
            advance(step, skipDisliked = step > 0)
        }, ::seekPlayer)
        // A previous fullscreen session left the wall locked to portrait; let this one follow the device.
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> save()
                Lifecycle.Event.ON_STOP -> {
                    stopped = true
                    if (!options.background || options.pip) player.pause()
                    media.prioritizePlayback()
                    save()
                    TatoDiagnostics.info("player", "background playing=${player.isPlaying} posMs=${player.currentPosition}")
                }
                Lifecycle.Event.ON_START -> stopped = false
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            connection.close()
            preview?.close()
            player.release()
            lease?.close()
            media.prioritizePlayback()
            resetWindowBrightness(activity)
            // The wall is a portrait screen; a landscape player session must not leak into it.
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            activity?.let { setSystemBarsHidden(it, false) }
        }
    }
    fun setLock(value: Boolean) {
        locked = value
        chrome = true
        lastTap = null
        skipHint = null
        seek = null
        hud = null
        TatoDiagnostics.info("player", "locked=$value")
    }
    AutoFullscreen(!options.pip && (autoEnter || autoExit)) { horizontal ->
        if (!locked && !capturing) {
            if (horizontal && autoEnter) enterFullscreen()
            if (!horizontal && autoExit) exitFullscreen()
        }
    }
    BackHandler {
        when {
            locked -> setLock(false)
            fullscreen -> exitFullscreen()
            else -> back()
        }
    }

    var speedMenu by remember { mutableStateOf(false) }
    val accessibility = LocalAccessibilityManager.current
    val holdControls = options.menu || options.guide || displayMenu || speedMenu || capturing || locked
    LaunchedEffect(chrome, playing, seek, waiting, expanded, subtitleMenu, holdControls) {
        if (holdControls) return@LaunchedEffect
        // Bilibili-style: controls fade while the video plays in either orientation, and stay
        // while paused, buffering, scrubbing or with a sheet open.
        if (chrome && playing && seek == null && !waiting && !expanded && !subtitleMenu) {
            delay(accessibility?.calculateRecommendedTimeoutMillis(4000, containsControls = true) ?: 4000)
            chrome = false
        }
    }
    LaunchedEffect(hud) {
        if (hud != null && !hud!!.sticky) {
            delay(700)
            hud = null
        }
    }
    LaunchedEffect(skipHint) {
        val hint = skipHint ?: return@LaunchedEffect
        // Rapid taps keep adding to the same hint; the seek runs once the tapping stops.
        delay(400)
        val limit = if (duration > 0) duration else Long.MAX_VALUE
        val target = (player.currentPosition + if (hint.forward) hint.seconds * 1000L else -hint.seconds * 1000L).coerceIn(0L, limit)
        current?.sample(SystemClock.elapsedRealtime(), target, false, discontinuity = true)
        seekPlayer(target)
        skipHint = null
    }
    LaunchedEffect(resumeHint) {
        if (resumeHint != null) {
            delay(2500)
            resumeHint = null
        }
    }

    suspend fun CoroutineScope.playClip(card: Card, video: Video) {
        compatibility = null
        preview?.close()
        preview = null
        if (queue.review == null) vm.playingWallCard(card)
        changing = false
        cancelAdvance = false
        countdown = null
        resumeHint = null
        skipHint = null
        hud = null
        seekCancel = false
        media.prioritizePlayback()
        lease?.close()
        lease = null
        activeLanes = 0
        peakLanes = 0
        throughput = "0.0"
        player.stop()
        playing = false
        subtitles = emptyList()
        subtitleMenu = false
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setPreferredTextLanguage("zh")
            .build()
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
        downloadTarget = null
        duration = video.duration
        var reportedWidth = 0
        var reportedHeight = 0
        var reportedDuration = 0L
        fun reportObservedMedia() {
            if (videoWidth <= 0 || videoHeight <= 0) return
            val observedDuration = if (duration > 0) duration else video.duration
            if (videoWidth == reportedWidth && videoHeight == reportedHeight &&
                observedDuration == reportedDuration) return
            reportedWidth = videoWidth
            reportedHeight = videoHeight
            reportedDuration = observedDuration
            vm.observeMedia(video, videoWidth, videoHeight, observedDuration)
        }
        if (queue.review == null && index + 12 >= cards.size) vm.more()
        val excluded = failedSources.toSet()
        val retained = explicitPlay
        val target = withContext(Dispatchers.IO) {
            runCatching { media.locate(video, excluded, allowRetained = retained) }.getOrNull()
        }
        if (target == null) {
            player.clearMediaItems()
            waiting = false
            help = when {
                excluded.isNotEmpty() -> "同一文件的可用来源均读取失败"
                video.unavailable && !retained -> "原消息已失效，点按重试可尝试播放保留的文件"
                video.unavailable -> "原消息已失效，当前无法读取文件。本地记录已保留。"
                else -> "此设备缺少该视频的播放来源"
            }
            return
        }
        val (source, address) = target
        downloadTarget = source to address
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
        val frames = FramePreview(context.applicationContext)
        preview = frames
        frames.onFrame = { bucket, bitmap -> if (preview === frames) previewFrame = bucket to bitmap }
        var previewOpened = false
        fun warmPreview(position: Long) {
            if (previewOpened || stopped) return
            previewOpened = true
            frames.open(playable, source.size)
            frames.durationMs = duration
            frames.request(position)
        }
        val (watch, resume) = withContext(Dispatchers.IO) {
            vm.library.session(source, vm.seconds * 1000L) to vm.library.playhead(source.fileId)
        }
        current = watch
        val metadata = MediaMetadata.Builder()
            .setTitle(video.caption.ifBlank { video.fileName.ifBlank { "映迹" } })
            .setArtist(video.chatName).build()
        val item = MediaItem.Builder().setUri(playable).setMediaId(video.fileId).setMediaMetadata(metadata).build()
        val namedMkv = source.fileName.endsWith(".mkv", true) || video.fileName.endsWith(".mkv", true)
        var platformVideo = false
        var initialSubtitles = true
        var loggedCues = 0
        val listener = object : Player.Listener {
            override fun onCues(cueGroup: CueGroup) {
                if (watch !== current || cueGroup.cues.isEmpty() || loggedCues >= 3) return
                loggedCues++
                val bitmaps = cueGroup.cues.count { it.bitmap != null }
                TatoDiagnostics.info("player", "cue file=${source.fileId.take(8)} posMs=${player.currentPosition} " +
                    "cueUs=${cueGroup.presentationTimeUs} text=${cueGroup.cues.size - bitmaps} bitmaps=$bitmaps")
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (watch !== current || tracks.isEmpty) return
                loggedCues = 0
                val hasVideo = tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
                val options = subtitleTracks(tracks)
                val formats = tracks.groups.map { it.getTrackFormat(0) }
                TatoDiagnostics.info("player", "file=${source.fileId.take(8)} platform=$platformVideo video=$hasVideo " +
                    "formats=${tracks.groups.map { it.getTrackFormat(0).sampleMimeType to it.getTrackSupport(0) }} " +
                    "subtitles=${options.size} active=${options.indexOfFirst { it.selected } + 1}")
                if (!hasVideo && (namedMkv || formats.any { it.containerMimeType == "video/x-matroska" })) {
                    if (platformVideo) {
                        player.pause()
                        waiting = false
                        help = "设备无法解码该 MKV 的视频轨"
                        return
                    }
                    platformVideo = true
                    compatibility = PlatformPlayback(vm.app, player, item, source.size)
                    seekPlayer(player.currentPosition)
                    return
                }
                subtitles = options
                if (options.isEmpty()) subtitleMenu = false
                if (initialSubtitles && options.isNotEmpty()) {
                    initialSubtitles = false
                    if (options.none { it.selected }) player.selectSubtitle(options.first())
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (watch !== current) return
                playing = isPlaying
                if (isPlaying) sleepExpired = false
                TatoDiagnostics.info("player", "playing=$isPlaying index=$index posMs=${player.currentPosition} background=$stopped")
                watch.sample(SystemClock.elapsedRealtime(), player.currentPosition, isPlaying, player.duration, player.playbackParameters.speed)
                if (!isPlaying && stopped) save()
            }
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (watch !== current) return
                TatoDiagnostics.info("player", "video size file=${source.fileId.take(8)} ${videoSize.width}x${videoSize.height}")
                val dimensions = orientedDimensions(
                    videoSize.width, videoSize.height, videoSize.unappliedRotationDegrees
                )
                videoWidth = dimensions.first
                videoHeight = dimensions.second
                reportObservedMedia()
            }
            override fun onRenderedFirstFrame() {
                if (watch !== current) return
                TatoDiagnostics.info("player", "first frame file=${source.fileId.take(8)} platform=$platformVideo " +
                    "posMs=${player.currentPosition} mime=${player.videoFormat?.sampleMimeType}")
                frames.playbackSettled()
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (watch !== current) return
                waiting = state == Player.STATE_BUFFERING
                if (waiting) media.prioritizePlayback()
                if (state == Player.STATE_READY || state == Player.STATE_ENDED) frames.playbackSettled()
                if (state == Player.STATE_ENDED && !changing) {
                    save(true)
                    when {
                        options.stopAtEnd -> stopForSleep()
                        sleepExpired || cancelAdvance -> Unit
                        order == PlayRepeat.SINGLE -> seekPlayer(0)
                        order.advances -> advance(1, automatic = true, wrap = order == PlayRepeat.LOOP)
                    }
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                if (watch !== current) return
                TatoDiagnostics.error("player", "media3 playback error code=${error.errorCode}", generateSequence<Throwable>(error) { it.cause }.last())
                media.prioritizePlayback()
                frames.playbackSettled()
                if (error.errorCode in 2000..2999 && card.sources > 1 && failedSources.add(source.rowId)) {
                    retryAt = player.currentPosition.coerceAtLeast(0)
                    save()
                    current = null
                    attempt++
                } else {
                    waiting = false
                    help = if (platformVideo) "兼容播放失败，无法读取或解码视频轨" else "播放失败，检查网络或重新选择来源"
                }
            }
        }
        player.addListener(listener)
        try {
            val ticket = lease?.ticket
            var sampleStart = SystemClock.elapsedRealtime()
            var sampleBytes = 0L
            var lastReport = 0L
            val start = retryAt ?: if (resume.second) 0L else resume.first
            if (retryAt == null && !resume.second && resume.first > 5000) resumeHint = resume.first
            retryAt = null
            player.setMediaItem(item, start)
            player.prepare()
            player.setPlaybackSpeed(speed)
            player.playWhenReady = !sleepExpired && (!stopped || options.background)
            // Warm the frame at the opening position so the first drag has something to show while
            // the requested keyframe is still being decoded.
            warmPreview(start)
            var lastWrite = 0L
            var lastCacheScan = 0L
            var marked = card.watched
            while (isActive && current === watch) {
                delay(if (stopped) 1000 else 250)
                if (current !== watch) break
                if (options.deadline > 0 && SystemClock.elapsedRealtime() >= options.deadline) stopForSleep()
                if (stopped && !player.isPlaying) continue
                time = player.currentPosition
                bufferedUntil = player.bufferedPosition
                if (player.duration > 0) duration = player.duration
                reportObservedMedia()
                watch.sample(SystemClock.elapsedRealtime(), time, player.isPlaying && seek == null, duration, player.playbackParameters.speed)
                if (watch.elapsed - lastWrite >= 5000 || (!marked && watch.reached)) {
                    lastWrite = watch.elapsed
                    save()
                    if (watch.reached) marked = true
                }
                if (stopped) continue
                warmPreview(time)
                compatibility?.checkFrames()
                frames.durationMs = duration
                countdown = if (!options.stopAtEnd && !cancelAdvance && order.advances && player.isPlaying && seek == null && duration > 0)
                    ((duration - time + 999) / 1000).toInt().takeIf { it in 1..5 } else null
                val clock = SystemClock.elapsedRealtime()
                if (ticket != null) {
                    activeLanes = ticket.activeLanes
                    peakLanes = ticket.peakLanes
                    val elapsed = clock - sampleStart
                    if (elapsed >= 1000) {
                        val bytes = ticket.networkBytes
                        if (waiting || clock - lastReport >= 5000) {
                            lastReport = clock
                            TatoDiagnostics.info("player.net", "file=${source.fileId.take(8)} waiting=$waiting posMs=$time " +
                                "aheadMs=${bufferedUntil - time} active=$activeLanes peak=$peakLanes window=${lease?.lanes} " +
                                "limit=${vm.app.bridge.parallelism} bytes=${bytes - sampleBytes} elapsedMs=$elapsed " +
                                "requests=${lease?.sockets?.size} cached=${cachedSpans.sumOf { it.end - it.start }} " +
                                "frames=${player.videoDecoderCounters?.renderedOutputBufferCount}")
                        }
                        throughput = String.format(java.util.Locale.ROOT, "%.1f", (bytes - sampleBytes) / (elapsed * 1000.0))
                        sampleStart = clock
                        sampleBytes = bytes
                    }
                }
                if (clock - lastCacheScan >= 750) {
                    lastCacheScan = clock
                    cachedSpans = withContext(Dispatchers.IO) { vm.app.media.cache.cachedSpans(source) }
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

    // A stopped Activity has no Compose frames. React to queue mutations directly
    // so headset skips, automatic advance and source retries also work screen-off.
    LaunchedEffect(player) {
        var lastRow: String? = null
        snapshotFlow { Triple(index, selectedVersion?.rowId, attempt) }.collectLatest { (position) ->
            val next = cards.getOrNull(position) ?: return@collectLatest
            val selected = selectedVersion ?: next.video
            if (lastRow != selected.rowId) {
                failedSources.clear()
                retryAt = null
                lastRow = selected.rowId
            }
            // Source lookup suspends on IO. Resume all player access on its application thread.
            withContext(Dispatchers.Main.immediate) { playClip(next, selected) }
        }
    }

    fun toggle() {
        sleepExpired = false
        if (player.isPlaying) {
            player.pause()
            save()
        } else if (player.playbackState == Player.STATE_ENDED) {
            attempt++
        } else player.play()
    }

    fun skip(forward: Boolean) {
        val existing = skipHint
        skipHint = if (existing != null && existing.forward == forward) existing.copy(seconds = existing.seconds + SKIP_SECONDS)
            else SkipHint(forward, SKIP_SECONDS)
    }
    fun pictureTap(position: Offset, width: Float, at: Long) {
        val previous = lastTap
        val config = viewConfiguration
        if (previous != null && at - previous.at <= config.doubleTapTimeoutMillis &&
            (position - previous.position).getDistance() <= with(density) { 48.dp.toPx() }) {
            // The first tap of the pair already toggled the controls; put them back so a double
            // tap only seeks or toggles playback.
            lastTap = null
            chrome = !chrome
            when {
                position.x < width / 4f -> skip(false)
                position.x > width * 3 / 4f -> skip(true)
                else -> toggle()
            }
        } else {
            lastTap = TapMark(at, position)
            chrome = !chrome
        }
    }
    fun longPressStart() {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        val boost = vm.longPressSpeed.toFloatOrNull() ?: speed * 2f
        player.setPlaybackSpeed(boost)
        hud = Hud(Icons.Outlined.FastForward, boost.toString() + "× 倍速中", sticky = true)
    }
    fun longPressEnd() {
        player.setPlaybackSpeed(speed)
        hud = null
    }
    fun seekStart() {
        chrome = true
        seekOrigin = player.currentPosition.coerceIn(0, duration)
        seekCancel = false
        media.prioritizePlayback()
    }
    fun seekMove(position: Offset, totalX: Float, width: Float, height: Float) {
        if (duration <= 0) return
        // Dragging into a top corner cancels: releasing there leaves the playhead untouched.
        val cancel = position.y < height * 0.125f && (position.x < width * 0.125f || position.x > width * 0.875f)
        if (cancel != seekCancel) {
            seekCancel = cancel
            hud = if (cancel) Hud(Icons.Outlined.Close, "松开取消跳转", sticky = true) else null
        }
        if (seekCancel) return
        val span = if (vm.seekSpan == SEEK_SPAN_WHOLE) duration else vm.seekSpan * 1000L
        seek = (seekOrigin + totalX / width * span).coerceIn(0f, duration.toFloat())
        preview?.request(seek!!.toLong())
    }
    fun seekEnd() {
        hud = null
        if (!seekCancel) seek?.toLong()?.let { target ->
            current?.sample(SystemClock.elapsedRealtime(), target, false, discontinuity = true)
            seekPlayer(target)
        }
        seek = null
        seekCancel = false
    }
    fun switchMove(totalY: Float) {
        val limit = with(density) { SWITCH_DISTANCE_DP.dp.toPx() }
        hud = when {
            totalY < -limit -> Hud(Icons.Outlined.KeyboardArrowUp, "松开切到下一条", sticky = true)
            totalY > limit -> Hud(Icons.Outlined.KeyboardArrowDown, "松开回到上一条", sticky = true)
            else -> null
        }
    }
    fun switchEnd(totalY: Float) {
        hud = null
        if (abs(totalY) > with(density) { SWITCH_DISTANCE_DP.dp.toPx() }) advance(if (totalY < 0) 1 else -1, totalY < 0)
    }
    fun brightnessMove(start: Float, totalY: Float, height: Float) {
        val value = (start - totalY / (height * 1.5f)).coerceIn(0f, 1f)
        setWindowBrightness(activity, value)
        hud = Hud(Icons.Outlined.BrightnessMedium, "亮度 " + (value * 100).roundToInt() + "%")
    }
    fun volumeMove(start: Float, totalY: Float, height: Float) {
        val value = (start - totalY / (height * 0.7f)).coerceIn(0f, 1f)
        setMusicVolume(activity, value)
        hud = Hud(if (value <= 0f) Icons.Outlined.VolumeOff else Icons.Outlined.VolumeUp, "音量 " + (value * 100).roundToInt() + "%")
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
                if (index == cards.lastIndex && order != PlayRepeat.LOOP) leave() else advance(1, wrap = true)
            })
        }) { Text("不感兴趣") }
    }
    val transport: @Composable RowScope.() -> Unit = {
        Tool(Icons.Outlined.SkipPrevious, "上一条") { advance(-1, false) }
        Tool(if (playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, "播放或暂停") { toggle() }
        Tool(Icons.Outlined.SkipNext, "下一条") { advance(1) }
    }
    val speedButton: @Composable () -> Unit = {
        Box {
            TextButton(onClick = { speedMenu = true }, modifier = Modifier.semantics { contentDescription = "倍速" }) {
                Text(speed.toString() + "×")
            }
            DropdownMenu(expanded = speedMenu, onDismissRequest = { speedMenu = false }) {
                PLAY_SPEEDS.forEach { option ->
                    DropdownMenuItem(text = { Text(option.toString() + "×") }, onClick = {
                        speed = option
                        player.setPlaybackSpeed(option)
                        vm.speed = option
                        vm.save("speed", option.toString())
                        speedMenu = false
                    }, trailingIcon = if (option == speed) ({ Icon(Icons.Outlined.Check, null) }) else null)
                }
            }
        }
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
            modifier = Modifier.weight(1f),
            onValueChange = {
                if (seek == null) seekOrigin = time
                seek = it; media.prioritizePlayback(); preview?.request(it.toLong())
            },
            onValueChangeFinished = {
                seek?.toLong()?.let { target ->
                    current?.sample(SystemClock.elapsedRealtime(), target, false, discontinuity = true)
                    seekPlayer(target)
                }
                seek = null
            }
        )
        Text(durationText(duration), style = MaterialTheme.typography.labelSmall, color = Hint)
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(factory = { PlayerView(it).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
            surface = videoSurfaceView as? SurfaceView
            subtitleView?.setApplyEmbeddedStyles(false)
            this.player = player
            keepScreenOn = playing
        } }, update = {
            it.keepScreenOn = playing
            it.subtitleView?.let { view -> subtitleStyle.applyTo(view, !options.pip && chrome && landscape) }
        }, modifier = if (options.pip) Modifier.videoBounds(VideoAspect.FIT, videoWidth, videoHeight, 1f)
            else Modifier.videoBounds(aspect, videoWidth, videoHeight, zoom))
        if (options.pip) return@Box
        if (locked) {
            Box(Modifier.align(Alignment.CenterStart).padding(16.dp).background(Color.Black.copy(alpha = .6f), CircleShape)) {
                Tool(Icons.Outlined.Lock, "解锁") { setLock(false) }
            }
            return@Box
        }
        // One recognizer owns the picture so a tap never waits for the double-tap timeout and
        // drags are classified once by direction and zone: portrait swipes switch clips, landscape
        // side swipes adjust brightness and volume, the middle toggles fullscreen.
        Box(Modifier.fillMaxSize().semantics {
            contentDescription = "视频画面"
            onClick(if (chrome) "隐藏控制栏" else "显示控制栏") { chrome = !chrome; true }
            customActions = listOf(
                CustomAccessibilityAction(if (playing) "暂停" else "播放") { toggle(); true },
                CustomAccessibilityAction("快退 10 秒") { skip(false); true },
                CustomAccessibilityAction("快进 10 秒") { skip(true); true },
                CustomAccessibilityAction("上一条") { advance(-1, false); true },
                CustomAccessibilityAction("下一条") { advance(1); true },
                CustomAccessibilityAction(if (fullscreen) "退出全屏" else "全屏") { toggleFullscreen(); true },
                CustomAccessibilityAction("手势说明") { options.guide = true; true }
            )
        }.pointerInput(video.rowId, attempt, landscape, fullscreen, aspect) {
            fun pinch(event: PointerEvent): Boolean {
                if (!fullscreen || event.changes.size < 2) return false
                lastTap = null
                seek = null
                hud = null
                zoom = (zoom * event.calculateZoom()).coerceIn(.5f, 4f)
                event.changes.forEach { it.consume() }
                chrome = true
                return true
            }
            awaitEachGesture {
                // Controls sit above this layer; a press they already consumed is theirs alone.
                val down = awaitFirstDown()
                if (capturing) return@awaitEachGesture
                down.consume()
                val width = size.width.toFloat()
                val height = size.height.toFloat()
                // Decide between a tap, a drag and a long press before anything else runs, so a
                // single tap never waits for the double-tap timeout.
                val touch = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (pinch(event)) return@withTimeoutOrNull Cancelled
                        val change = event.changes.firstOrNull { it.id == down.id }
                            ?: return@withTimeoutOrNull Cancelled
                        if (change.isConsumed) return@withTimeoutOrNull Cancelled
                        if (!change.pressed) return@withTimeoutOrNull TapUp(change.position, change.uptimeMillis)
                        if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                            return@withTimeoutOrNull DragStart(change.position)
                        }
                    }
                }
                when (touch) {
                    is TapUp -> pictureTap(touch.position, width, touch.at)
                    is DragStart -> {
                        val delta = touch.position - down.position
                        val mode = when {
                            abs(delta.x) > abs(delta.y) -> DragMode.SEEK
                            !landscape -> DragMode.SWITCH
                            down.position.x < width / 3f -> DragMode.BRIGHTNESS
                            down.position.x > width * 2 / 3f -> DragMode.VOLUME
                            else -> DragMode.FULLSCREEN
                        }
                        var level = 0f
                        when (mode) {
                            DragMode.SEEK -> seekStart()
                            DragMode.BRIGHTNESS -> level = windowBrightness(activity)
                            DragMode.VOLUME -> level = musicVolume(activity)
                            DragMode.SWITCH, DragMode.FULLSCREEN -> Unit
                        }
                        var toggled = false
                        fun apply(position: Offset) {
                            val total = position - down.position
                            when (mode) {
                                DragMode.SEEK -> seekMove(position, total.x, width, height)
                                DragMode.BRIGHTNESS -> brightnessMove(level, total.y, height)
                                DragMode.VOLUME -> volumeMove(level, total.y, height)
                                DragMode.SWITCH -> switchMove(total.y)
                                DragMode.FULLSCREEN -> if (vm.slideFullscreen && !toggled &&
                                    abs(total.y) > FULLSCREEN_SWIPE_DP.dp.toPx()) {
                                    toggled = true
                                    toggleFullscreen()
                                }
                            }
                        }
                        // The slop-crossing event already carries distance; count it too.
                        apply(touch.position)
                        while (true) {
                            val event = awaitPointerEvent()
                            if (pinch(event)) break
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                when (mode) {
                                    DragMode.SEEK -> seekEnd()
                                    DragMode.SWITCH -> switchEnd((change.position - down.position).y)
                                    else -> hud = hud?.copy(sticky = false)
                                }
                                break
                            }
                            change.consume()
                            apply(change.position)
                        }
                    }
                    Cancelled -> Unit
                    // Fingertip held still: boost until it lifts.
                    null -> {
                        longPressStart()
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                if (pinch(event) || event.changes.none { it.id == down.id && it.pressed }) break
                            }
                        } finally {
                            longPressEnd()
                        }
                    }
                }
                while (currentEvent.changes.count { it.pressed } >= 2) pinch(awaitPointerEvent())
            }
        })
        AnimatedVisibility(visible = skipHint != null, enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.align(if (skipHint?.forward == true) Alignment.CenterEnd else Alignment.CenterStart)
                .padding(horizontal = 20.dp)) {
            skipHint?.let { hint ->
                Row(Modifier.clip(RoundedCornerShape(14.dp)).background(Color.Black.copy(alpha = .62f))
                    .border(1.dp, Color.White.copy(alpha = .16f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 18.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(if (hint.forward) Icons.Outlined.FastForward else Icons.Outlined.FastRewind, null, tint = Aqua)
                    Text((if (hint.forward) "快进 " else "快退 ") + hint.seconds + " 秒",
                        color = Ink, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        Column(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = if (chrome) 56.dp else 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            countdown?.let { left ->
                Pill {
                    Text(if (order == PlayRepeat.LOOP && index == cards.lastIndex) "即将回到第一条 · " else "即将播放下一条 · ",
                        color = Ink)
                    Text(left.toString(), color = Aqua, fontWeight = FontWeight.Bold)
                    TextButton(onClick = { cancelAdvance = true }) { Text("取消") }
                    TextButton(onClick = { seekPlayer(0) }) { Text("重播") }
                }
            }
            resumeHint?.let { resumed ->
                Pill {
                    Text("已从 " + clock(resumed) + " 继续", color = Ink)
                    TextButton(onClick = { seekPlayer(0); resumeHint = null }) { Text("从头播放") }
                }
            }
            hud?.let { current ->
                Pill {
                    current.icon?.let { Icon(it, null, Modifier.size(18.dp), tint = Aqua); Spacer(Modifier.width(8.dp)) }
                    Text(current.text, color = Ink)
                }
            }
        }
        if (waiting) Column(Modifier.align(Alignment.Center)
            .clip(RoundedCornerShape(16.dp)).background(Color.Black.copy(alpha = .62f)).padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            val ahead = (bufferedUntil - time).coerceAtLeast(0) / 1000
            Text(if (time > 0 || ahead > 0) "缓冲中 · ${ahead}s" else "加载中…",
                Modifier.padding(top = 12.dp), color = Ink, style = MaterialTheme.typography.labelMedium)
        }
        else if (help != null) {
            Column(Modifier.align(Alignment.Center).padding(24.dp)
                .clip(RoundedCornerShape(16.dp)).background(Color.Black.copy(alpha = .72f)).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text(help.orEmpty(), color = Ink)
                Row {
                    TextButton(onClick = { explicitPlay = true; failedSources.clear(); attempt++ }) { Text("重试") }
                    TextButton(onClick = { expanded = true }) { Text("查看来源") }
                    TextButton(onClick = { advance(1) }) { Text("下一条") }
                }
            }
        } else AnimatedVisibility(visible = chrome && seek == null, enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.align(Alignment.Center)) {
            Box(Modifier.size(72.dp).clip(CircleShape).background(Color.Black.copy(alpha = .55f))
                .border(1.dp, Color.White.copy(alpha = .28f), CircleShape)
                .clickable(role = Role.Button, onClick = ::toggle), contentAlignment = Alignment.Center) {
                Icon(if (playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                    if (playing) "暂停" else "继续播放", Modifier.size(38.dp), tint = Color.White)
            }
        }
        AnimatedVisibility(visible = chrome, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxWidth().background(TopScrim).statusBarsPadding()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Tool(Icons.AutoMirrored.Outlined.ArrowBack, "返回") { back() }
                        Text("${index + 1} / ${cards.size}", color = Ink)
                        if (landscape) Text(
                            listOf(video.chatName, video.caption.ifBlank { video.fileName }).filter { it.isNotBlank() }.joinToString(" · "),
                            Modifier.weight(1f).padding(horizontal = 12.dp), color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        else Spacer(Modifier.weight(1f))
                        if (subtitles.isNotEmpty()) {
                            Box {
                                Tool(Icons.Outlined.Subtitles, "字幕", if (subtitles.any { it.selected }) Aqua else Ink) {
                                    editingStyle = false
                                    subtitleMenu = true
                                }
                                DropdownMenu(expanded = subtitleMenu, onDismissRequest = { subtitleMenu = false }) {
                                    if (editingStyle) {
                                        SubtitleStyleMenu(subtitleStyle, change = { style ->
                                            subtitleStyle = style
                                            subtitlePrefs.edit().putString("style", style.encode()).apply()
                                            TatoDiagnostics.info("player", "subtitle style=${style.encode()}")
                                        }, done = { subtitleMenu = false })
                                        return@DropdownMenu
                                    }
                                    DropdownMenuItem(text = { Text("字幕样式") }, onClick = { editingStyle = true },
                                        trailingIcon = { Icon(Icons.Outlined.Tune, null) })
                                    HorizontalDivider()
                                    DropdownMenuItem(text = { Text("关闭字幕") }, onClick = {
                                        player.selectSubtitle(null)
                                        subtitleMenu = false
                                    }, trailingIcon = if (subtitles.none { it.selected }) ({ Icon(Icons.Outlined.Check, null) }) else null)
                                    subtitles.forEach { track ->
                                        DropdownMenuItem(text = { Text(track.title) }, onClick = {
                                            player.selectSubtitle(track)
                                            subtitleMenu = false
                                        }, trailingIcon = if (track.selected) ({ Icon(Icons.Outlined.Check, null) }) else null)
                                    }
                                }
                            }
                        }
                        var orderMenu by remember { mutableStateOf(false) }
                        Box {
                            TextButton(onClick = { orderMenu = true },
                                modifier = Modifier.semantics { contentDescription = "播放顺序" }) { Text(order.label) }
                            DropdownMenu(expanded = orderMenu, onDismissRequest = { orderMenu = false }) {
                                PlayRepeat.entries.forEach { mode ->
                                    DropdownMenuItem(text = {
                                        Column {
                                            Text(mode.label)
                                            Text(mode.hint, style = MaterialTheme.typography.bodySmall, color = Hint)
                                        }
                                    }, onClick = {
                                        order = mode
                                        vm.playOrder = mode
                                        vm.save("repeat", mode.name)
                                        orderMenu = false
                                    }, trailingIcon = if (mode == order) ({ Icon(Icons.Outlined.Check, null) }) else null)
                                }
                            }
                        }
                        DownloadControl(
                            vm.downloads.state(video.fileId),
                            onDownload = ::startDownload,
                            onCancel = { vm.downloads.cancel(video.fileId) }
                        )
                        PlaybackOptionsButton(options) {
                            if (!enterPip()) vm.notice("无法进入画中画，请检查播放状态和系统权限")
                        }
                        Tool(Icons.Outlined.MoreVert, "更多") { expanded = true }
                    }
                    if (fullscreen) FullscreenStatus()
                    if (lease != null && vm.diagnostics) {
                        val ahead = (bufferedUntil - time).coerceAtLeast(0) / 1000
                        Text("实际 $activeLanes/${vm.app.bridge.parallelism} 路 · 峰值 $peakLanes 路 · $throughput MB/s · 缓冲 ${ahead}s",
                            Modifier.padding(horizontal = 14.dp).padding(bottom = 8.dp),
                            style = MaterialTheme.typography.labelMedium, color = Ink)
                    }
                }
                Spacer(Modifier.weight(1f))
                Column(Modifier.fillMaxWidth().navigationBarsPadding()
                    .background(BottomScrim).padding(horizontal = 12.dp)) {
                    if (landscape) {
                        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically, content = seekRow)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            transport()
                            speedButton()
                            fullscreenButton()
                            Tool(Icons.Outlined.Replay10, "快退10秒") { skip(false) }
                            Tool(Icons.Outlined.Forward10, "快进10秒") { skip(true) }
                            Spacer(Modifier.weight(1f))
                            bookmark()
                            dislike()
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(video.chatName, color = Ink,
                                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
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
        if (fullscreen && chrome && seek == null) {
            Box(Modifier.align(Alignment.CenterStart).padding(16.dp).background(Color.Black.copy(alpha = .6f), CircleShape)) {
                if (!capturing) Tool(Icons.Outlined.LockOpen, "锁定") { setLock(true) }
            }
            Column(Modifier.align(Alignment.CenterEnd).padding(16.dp)
                .background(Color.Black.copy(alpha = .6f), RoundedCornerShape(24.dp)),
                horizontalAlignment = Alignment.CenterHorizontally) {
                DisplayMenu(displayMenu, { displayMenu = it },
                    aspect, { aspect = it; display.edit().putString("aspect", it.name).apply() },
                    direction, { direction = it; display.edit().putString("direction", it.name).apply() },
                    autoEnter, { autoEnter = it; display.edit().putBoolean("enter", it).apply() },
                    autoExit, { autoExit = it; display.edit().putBoolean("exit", it).apply() })
                key(video.rowId) {
                    CaptureButton(surface, videoWidth, videoHeight, playing, { capturing = it }, vm::notice)
                }
                if (zoom != 1f) TextButton(onClick = { zoom = 1f }) { Text("还原") }
            }
        }
        // PiliPlus-style: the preview sits in the middle of the picture, its height follows the
        // setting and its width follows the frame, so a portrait clip gets a portrait window.
        seek?.let { dragging ->
            val target = dragging.toLong()
            val configuration = LocalConfiguration.current
            val maxWidth = configuration.screenWidthDp.dp - 32.dp
            val maxHeight = (configuration.screenHeightDp.dp - 160.dp).coerceAtLeast(120.dp)
            val aspect = previewFrame?.second?.let { it.width.toFloat() / it.height }
                ?: if (video.width > 0 && video.height > 0) video.width.toFloat() / video.height
                else if (videoWidth > 0 && videoHeight > 0) videoWidth.toFloat() / videoHeight else 16f / 9f
            val height = minOf(vm.previewSize.heightDp.dp, maxHeight, maxWidth / aspect)
            val width = height * aspect
            val ready = previewFrame?.first == preview?.bucket(target)
            // The last frame stays at full brightness while the next one decodes. Dimming it on
            // every bucket made fast scrubs flicker, so only a slow frame gets the corner spinner.
            var slowFrame by remember { mutableStateOf(false) }
            LaunchedEffect(target, ready) {
                slowFrame = false
                if (!ready) {
                    delay(300)
                    slowFrame = true
                }
            }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.width(width).height(height).clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = .62f))
                        .border(1.dp, Color.White.copy(alpha = .18f), RoundedCornerShape(12.dp))
                        .semantics { contentDescription = "关键帧预览" }, contentAlignment = Alignment.Center) {
                        if (seekCancel) Text("已取消", color = Ink, style = MaterialTheme.typography.labelLarge)
                        else previewFrame?.second?.let {
                            Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                        } ?: CircularProgressIndicator(Modifier.size(18.dp), color = Hint, strokeWidth = 2.dp)
                        if (!seekCancel && slowFrame) CircularProgressIndicator(
                            Modifier.size(18.dp).align(Alignment.BottomEnd).padding(6.dp), color = Hint, strokeWidth = 2.dp)
                    }
                    if (!seekCancel) {
                        val delta = (target - seekOrigin) / 1000
                        Row(Modifier.clip(RoundedCornerShape(10.dp))
                            .background(Color.Black.copy(alpha = .72f))
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(clock(target), color = Ink, style = MaterialTheme.typography.labelMedium)
                            if (abs(delta) >= 1) Text("  " + (if (delta < 0) "−" else "+") + abs(delta) + "s",
                                color = Hint, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }

    LaunchedEffect(playing, options.pip) {
        if (options.firstUse && playing && !options.pip) options.guide = true
    }
    if (options.guide && !options.pip) GestureGuide(options, vm.slideFullscreen)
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
            sleepExpired = false
            selectedVersion = target
        })
}

@Composable
private fun Pill(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(22.dp)).background(Color.Black.copy(alpha = .72f))
        .border(1.dp, Color.White.copy(alpha = .18f), RoundedCornerShape(22.dp))
        .padding(horizontal = 14.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically, content = content)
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
