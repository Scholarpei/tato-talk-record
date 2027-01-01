package tato

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DataUsage
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

private fun byteLabel(bytes: Long) = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1048576 -> "%.1f KiB".format(bytes / 1024.0)
    else -> "%.2f MiB".format(bytes / 1048576.0)
}

private val labels = mapOf(
    TrafficKind.PLAYBACK to "正式播放",
    TrafficKind.PREFETCH to "后续视频预取",
    TrafficKind.POSTER to "静态封面",
    TrafficKind.PREVIEW to "动态预览",
    TrafficKind.SIMILARITY to "相似检查",
    TrafficKind.SYNC to "同步",
    TrafficKind.DOWNLOAD to "视频下载"
)

@Composable
internal fun TrafficStats(app: RecordApp) {
    val owner = LocalLifecycleOwner.current
    var detail by remember { mutableStateOf(false) }
    var network by remember { mutableStateOf(app.library.traffic.snapshot()) }
    var hits by remember { mutableLongStateOf(app.library.traffic.cacheHits.get()) }
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                network = app.library.traffic.snapshot()
                hits = app.library.traffic.cacheHits.get()
                delay(1000)
            }
        }
    }
    val total = byteLabel(network.values.sum())
    Option(Icons.Outlined.DataUsage, "流量统计", "本次网络传输 $total · 缓存命中 " + byteLabel(hits)) { detail = true }
    if (!detail) return
    LaunchedEffect(Unit) {
        TatoDiagnostics.info("traffic", "bytes=$network reused=$hits")
    }
    Panel("流量统计", { detail = false }) {
        Description("本次启动以来的媒体和同步数据量，同步包含上传与下载。")
        Row(Modifier.fillMaxWidth()) {
            Text("网络传输合计", Modifier.weight(1f))
            Text(total, color = Aqua)
        }
        HorizontalDivider()
        for ((kind, label) in labels) {
            val bytes = network.getValue(kind)
            if (kind == TrafficKind.DOWNLOAD && bytes == 0L) continue
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Text(label, Modifier.weight(1f))
                Text(byteLabel(bytes))
            }
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth()) {
            Text("缓存命中", Modifier.weight(1f))
            Text(byteLabel(hits), color = Aqua)
        }
        Description("按从本机缓存读取的视频分块大小累计，单独统计。")
    }
}
