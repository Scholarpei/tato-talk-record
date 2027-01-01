package tato

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.SystemClock
import android.text.format.DateFormat
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.core.app.PictureInPictureModeChangedInfo
import androidx.core.util.Consumer
import kotlinx.coroutines.delay
import java.util.Date

internal class PlaybackOptions(context: Context) {
    private val prefs = context.getSharedPreferences("player-display", 0)
    val supportsPip = context.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    var pip by mutableStateOf(false)
    var background by mutableStateOf(prefs.getBoolean("background", false))
        private set
    var autoPip by mutableStateOf(supportsPip && prefs.getBoolean("autoPip", false))
        private set
    var firstUse by mutableStateOf(!prefs.getBoolean("gesturesSeen", false))
        private set
    var guide by mutableStateOf(false)
    var menu by mutableStateOf(false)
    var deadline by mutableLongStateOf(0L)
        private set
    var stopAtEnd by mutableStateOf(false)
        private set

    fun toggleBackground() {
        background = !background
        prefs.edit().putBoolean("background", background).apply()
    }

    fun toggleAutoPip() {
        autoPip = !autoPip
        prefs.edit().putBoolean("autoPip", autoPip).apply()
    }

    fun dismissGuide() {
        guide = false
        firstUse = false
        prefs.edit().putBoolean("gesturesSeen", true).apply()
    }

    fun timer(minutes: Int = 0, end: Boolean = false) {
        stopAtEnd = end
        deadline = if (minutes > 0) SystemClock.elapsedRealtime() + minutes * 60_000L else 0L
        TatoDiagnostics.info("player", "sleep minutes=$minutes end=$end")
    }
}

internal fun Activity.enterPlayerPip(width: Int, height: Int): Boolean {
    if (isInPictureInPictureMode || isFinishing) return false
    val params = PictureInPictureParams.Builder()
    if (width > 0 && height > 0) {
        val ratio = (width.toFloat() / height).coerceIn(0.42f, 2.38f)
        params.setAspectRatio(Rational((ratio * 1000).toInt(), 1000))
    }
    return runCatching { enterPictureInPictureMode(params.build()) }.getOrDefault(false)
}

@Composable
internal fun PlayerPip(activity: ComponentActivity?, options: PlaybackOptions, enter: () -> Unit) {
    val latestEnter by rememberUpdatedState(enter)
    DisposableEffect(activity) {
        val leave = Runnable { if (options.autoPip) latestEnter() }
        val mode = Consumer<PictureInPictureModeChangedInfo> {
            options.pip = it.isInPictureInPictureMode
            TatoDiagnostics.info("player", "pip=${options.pip}")
        }
        activity?.addOnUserLeaveHintListener(leave)
        activity?.addOnPictureInPictureModeChangedListener(mode)
        onDispose {
            activity?.removeOnUserLeaveHintListener(leave)
            activity?.removeOnPictureInPictureModeChangedListener(mode)
        }
    }
}

@Composable
internal fun FullscreenStatus() {
    val context = LocalContext.current
    var status by remember { mutableStateOf("") }
    LaunchedEffect(context) {
        val battery = context.getSystemService(BatteryManager::class.java)
        val format = DateFormat.getTimeFormat(context)
        while (true) {
            val percent = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            status = format.format(Date()) + if (percent in 0..100) "   电量 $percent%" else ""
            delay(60_000 - System.currentTimeMillis() % 60_000)
        }
    }
    Text(status, Modifier.padding(horizontal = 14.dp, vertical = 3.dp), style = MaterialTheme.typography.labelMedium)
}

@Composable
private fun PlaybackSwitch(label: String, checked: Boolean, toggle: () -> Unit) {
    DropdownMenuItem(
        modifier = Modifier.semantics {
            role = Role.Switch
            toggleableState = ToggleableState(checked)
        },
        text = { Text(label) },
        onClick = toggle,
        trailingIcon = { Switch(checked, null) }
    )
}

@Composable
private fun TimerLabel(options: PlaybackOptions) {
    val deadline = options.deadline
    var minutes by remember(deadline) { mutableLongStateOf(0) }
    LaunchedEffect(deadline) {
        while (deadline > SystemClock.elapsedRealtime()) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            minutes = (remaining + 59_999) / 60_000
            delay(remaining - (minutes - 1) * 60_000)
        }
    }
    val label = when {
        options.stopAtEnd -> " · 播完本条"
        deadline > 0 -> " · 剩余 $minutes 分钟"
        else -> ""
    }
    Text("定时关闭$label")
}

@Composable
internal fun PlaybackOptionsButton(options: PlaybackOptions, pip: () -> Unit) {
    var timers by remember { mutableStateOf(false) }
    val active = options.deadline > 0 || options.stopAtEnd
    Box {
        Tool(Icons.Outlined.Tune, "播放选项", if (active) Aqua else Ink) {
            timers = false
            options.menu = true
        }
        DropdownMenu(options.menu, { options.menu = false }) {
            if (timers) {
                listOf(15, 30, 60).forEach { minutes ->
                    DropdownMenuItem(text = { Text("$minutes 分钟") }, onClick = {
                        options.timer(minutes)
                        options.menu = false
                    })
                }
                DropdownMenuItem(text = { Text("播完本条") }, onClick = {
                    options.timer(end = true)
                    options.menu = false
                })
                if (active) DropdownMenuItem(text = { Text("取消定时") }, onClick = {
                    options.timer()
                    options.menu = false
                })
                return@DropdownMenu
            }
            if (options.supportsPip) {
                DropdownMenuItem(text = { Text("画中画") }, leadingIcon = { Icon(Icons.Outlined.PictureInPictureAlt, null) },
                    onClick = { options.menu = false; pip() })
                PlaybackSwitch("返回或切后台自动画中画", options.autoPip, options::toggleAutoPip)
            }
            PlaybackSwitch("后台音频播放", options.background, options::toggleBackground)
            DropdownMenuItem(text = { TimerLabel(options) }, leadingIcon = { Icon(Icons.Outlined.Timer, null) }, onClick = { timers = true })
            DropdownMenuItem(text = { Text("手势说明") }, leadingIcon = { Icon(Icons.Outlined.TouchApp, null) },
                onClick = { options.menu = false; options.guide = true })
        }
    }
}

@Composable
internal fun GestureGuide(options: PlaybackOptions, slideFullscreen: Boolean) {
    AlertDialog(onDismissRequest = options::dismissGuide, title = { Text("播放手势") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("轻点显示或隐藏控制栏。双击中间播放或暂停，双击左右边缘快退或快进 10 秒。")
            Text("左右拖动调整进度，移到顶部角落松手可取消。长按临时加速。")
            Text("竖屏上滑切到下一条，下滑回到上一条。")
            Text("横屏上下滑，左侧调亮度，右侧调音量。" + if (slideFullscreen) "中间上下滑切换全屏。" else "")
            Text("全屏时双指缩放，点锁定可防误触。使用读屏时，可在视频画面的操作菜单中选择播放、跳转和切换。")
        }
    }, confirmButton = { TextButton(onClick = options::dismissGuide) { Text("知道了") } })
}
