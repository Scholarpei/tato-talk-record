package tato

import android.content.pm.ActivityInfo
import android.view.OrientationEventListener
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Constraints
import kotlin.math.roundToInt

internal enum class VideoAspect(val label: String) {
    FIT("适应"), FILL("填充"), CROP("裁剪"), WIDE("16:9"), STANDARD("4:3"), ORIGINAL("原始")
}

internal enum class FullDirection(val label: String) {
    VIDEO("按视频"), LANDSCAPE("强制横屏"), PORTRAIT("强制竖屏"), SENSOR("跟随重力");

    fun orientation(portrait: Boolean) = when (this) {
        SENSOR -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        VIDEO -> if (portrait) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }
}

// Measure only the video layer. Controls keep the viewport's bounds at every zoom level.
internal fun Modifier.videoBounds(aspect: VideoAspect, width: Int, height: Int, zoom: Float) = layout { measurable, bounds ->
    val w = bounds.maxWidth
    val h = bounds.maxHeight
    val ratio = when (aspect) {
        VideoAspect.WIDE -> 16f / 9
        VideoAspect.STANDARD -> 4f / 3
        else -> if (width > 0 && height > 0) width.toFloat() / height else w.toFloat() / h.coerceAtLeast(1)
    }
    val baseWidth = when (aspect) {
        VideoAspect.FILL -> w.toFloat()
        VideoAspect.ORIGINAL -> if (width > 0) width.toFloat() else w.toFloat()
        VideoAspect.CROP -> maxOf(w.toFloat(), h * ratio)
        else -> minOf(w.toFloat(), h * ratio)
    }
    val baseHeight = if (aspect == VideoAspect.FILL) h.toFloat() else baseWidth / ratio.coerceAtLeast(.001f)
    val view = measurable.measure(Constraints.fixed(baseWidth.roundToInt().coerceIn(1, 16383), baseHeight.roundToInt().coerceIn(1, 16383)))
    layout(w, h) {
        view.placeWithLayer((w - view.width) / 2, (h - view.height) / 2) {
            scaleX = zoom
            scaleY = zoom
        }
    }
}

@Composable
internal fun AutoFullscreen(enabled: Boolean, onRotation: (Boolean) -> Unit) {
    val context = LocalContext.current
    val rotate by rememberUpdatedState(onRotation)
    DisposableEffect(context, enabled) {
        val listener = object : OrientationEventListener(context) {
            private var previous: Boolean? = null
            override fun onOrientationChanged(angle: Int) {
                val landscape = when (angle) {
                    in 65..115, in 245..295 -> true
                    in 0..25, in 155..205, in 335..359 -> false
                    else -> return
                }
                if (previous != landscape) rotate(landscape)
                previous = landscape
            }
        }
        if (enabled) listener.enable()
        onDispose { listener.disable() }
    }
}

@Composable
internal fun DisplayMenu(
    open: Boolean, show: (Boolean) -> Unit,
    aspect: VideoAspect, setAspect: (VideoAspect) -> Unit,
    direction: FullDirection, setDirection: (FullDirection) -> Unit,
    autoEnter: Boolean, setAutoEnter: (Boolean) -> Unit,
    autoExit: Boolean, setAutoExit: (Boolean) -> Unit
) {
    Box {
        Tool(Icons.Outlined.AspectRatio, "画面与方向") { show(true) }
        DropdownMenu(expanded = open, onDismissRequest = { show(false) }) {
            VideoAspect.entries.forEach { option ->
                DropdownMenuItem(text = { Text(option.label) }, onClick = { setAspect(option); show(false) },
                    trailingIcon = { if (aspect == option) Icon(Icons.Outlined.Check, null) })
            }
            HorizontalDivider()
            FullDirection.entries.forEach { option ->
                DropdownMenuItem(text = { Text(option.label) }, onClick = { setDirection(option); show(false) },
                    trailingIcon = { if (direction == option) Icon(Icons.Outlined.Check, null) })
            }
            HorizontalDivider()
            DropdownMenuItem(text = { Text("横置自动进入全屏") }, onClick = { setAutoEnter(!autoEnter) },
                trailingIcon = { Switch(autoEnter, null) })
            DropdownMenuItem(text = { Text("竖置自动退出全屏") }, onClick = { setAutoExit(!autoExit) },
                trailingIcon = { Switch(autoExit, null) })
        }
    }
}
