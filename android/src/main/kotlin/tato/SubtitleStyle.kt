package tato

import android.graphics.Color
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView

private val sizes = listOf(0.036f, 0.048f, 0.060f, 0.072f)
private val colors = listOf(Color.WHITE, 0xffffdf60.toInt(), 0xff75eaff.toInt())
private val backgrounds = listOf(Color.TRANSPARENT, 0x80000000.toInt(), Color.BLACK)
private val margins = listOf(0.04f, 0.08f, 0.16f, 0.24f)

data class SubtitleStyle(
    val size: Int = 1,
    val color: Int = 0,
    val edge: Int = 1,
    val background: Int = 1,
    val position: Int = 1
) {
    fun encode() = listOf(size, color, edge, background, position).joinToString(",")

    companion object {
        fun from(value: String?): SubtitleStyle {
            val parts = value?.split(',')?.map { it.toIntOrNull() ?: return SubtitleStyle() }
                ?: return SubtitleStyle()
            if (parts.size != 5 || parts[0] !in sizes.indices || parts[1] !in colors.indices ||
                parts[2] !in 0..2 || parts[3] !in backgrounds.indices || parts[4] !in margins.indices
            ) return SubtitleStyle()
            return SubtitleStyle(parts[0], parts[1], parts[2], parts[3], parts[4])
        }
    }

    @OptIn(UnstableApi::class)
    fun applyTo(view: SubtitleView, controls: Boolean, sample: Boolean = false) {
        val edgeType = when (edge) {
            1 -> CaptionStyleCompat.EDGE_TYPE_OUTLINE
            2 -> CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW
            else -> CaptionStyleCompat.EDGE_TYPE_NONE
        }
        view.setStyle(CaptionStyleCompat(colors[color], backgrounds[background], Color.TRANSPARENT,
            edgeType, Color.BLACK, null))
        view.setFractionalTextSize(sizes[size] * if (sample) 4f else 1f)
        view.setBottomPaddingFraction(if (controls) 0.28f else margins[position])
    }
}

@Composable
private fun StyleRow(title: String, labels: List<String>, selected: Int, change: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(44.dp))
        labels.forEachIndexed { index, label ->
            val colors = if (selected == index) ButtonDefaults.filledTonalButtonColors()
                else ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = { change(index) }, modifier = Modifier.weight(1f),
                colors = colors, contentPadding = PaddingValues(0.dp)) {
                Text(label, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
internal fun SubtitleStyleMenu(style: SubtitleStyle, change: (SubtitleStyle) -> Unit, done: () -> Unit) {
    Column(Modifier.width(280.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { change(SubtitleStyle()) }) { Text("恢复默认") }
            TextButton(onClick = done) { Text("完成") }
        }
        AndroidView(factory = { context ->
            SubtitleView(context).apply {
                setBackgroundColor(0xff414b5b.toInt())
                setCues(listOf(Cue.Builder().setText("字幕预览").build()))
            }
        }, update = { style.applyTo(it, controls = false, sample = true) },
            modifier = Modifier.fillMaxWidth().height(82.dp))
        StyleRow("字号", listOf("小", "中", "大", "特大"), style.size) { change(style.copy(size = it)) }
        StyleRow("颜色", listOf("白色", "黄色", "青色"), style.color) { change(style.copy(color = it)) }
        StyleRow("边缘", listOf("无", "描边", "阴影"), style.edge) { change(style.copy(edge = it)) }
        StyleRow("背景", listOf("透明", "半透", "黑色"), style.background) { change(style.copy(background = it)) }
        StyleRow("位置", listOf("低", "默认", "偏高", "高"), style.position) { change(style.copy(position = it)) }
    }
}
