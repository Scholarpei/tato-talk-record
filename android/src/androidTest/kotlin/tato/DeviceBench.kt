package tato

import android.os.Debug
import android.os.Handler
import android.os.SystemClock.elapsedRealtime as now
import android.util.Log
import android.view.Choreographer
import android.view.FrameMetrics
import android.view.SurfaceView
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridState
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*

internal class DeviceBench(
    private val host: ComponentActivity,
    private val instrumentation: android.app.Instrumentation
) {
    private val root = File(host.cacheDir, "device-bench")
    private val app = object : RecordApp() {
        init { attachBaseContext(host.application) }
        override fun getNoBackupFilesDir() = root
        override fun getCacheDir() = root
        override fun pairing(): Pairing? = null
        override val media by lazy {
            MediaAccess(library, RangeCache(File(root, "blocks")), { null }, personalReader = ::readBlock)
                .apply { onPrioritizePlayback = { previewQueue.cancelAll() } }
        }
        override val bridge by lazy {
            Bridge(media.cache) { video, _, offset, amount, ticket -> readBlock(video, offset, amount, ticket) }
        }
    }

    private fun log(message: String) {
        File(root, "metrics.txt").appendText(message + "\n")
        Log.i("DeviceBench", message)
    }

    fun run(mode: String) = runBlocking {
        check(host.packageName == "com.scholarpei.tatorecord.acceptance")
        check(root.deleteRecursively() && root.mkdirs())
        try {
            if (mode == "catalogBench") catalog() else mediaBench()
        } catch (failure: Throwable) {
            Log.e("DeviceBench", "failed", failure)
            throw failure
        }
    }

    private suspend fun catalog() {
        val db = app.library
        val length = fixture("base").length()
        check(length > 0)
        val start = now()
        repeat(100) { batch ->
            db.ingest(List(1000) { i ->
                val n = batch * 1000 + i
                Item(Video("bench", "group-${i % 100}", "资料", n.toString(), 1700000000000L + n * 100000L,
                    caption = if (n % 57 == 0) "日落 海边 风景 $n" else "测试资料 $n",
                    size = length + 100000 - n, duration = 5055, width = 1280, height = 720,
                    mediaId = n.toString()), "tato:$n")
            })
            if (batch % 5 == 0) log("import=$batch elapsed=${now() - start}")
        }
        check(db.dialogs().sumOf { it.total } == 100000)
        log("imported ms=${now() - start} pssKiB=${Debug.getPss()}")
        repeat(30) {
            val first = now()
            check(db.page().items.isNotEmpty())
            val month = now()
            check(db.page(Browse(since = 1708000000000L)).items.isNotEmpty())
            val before = now()
            check(db.page(Browse(text = "海边")).items.isNotEmpty())
            log("search ms=${now() - before} first=${month - first} date=${before - month}")
        }
        log("catalog sourceBytes=${bytes.get()}")
        db.set("preview", "OFF")
        db.set("network", "all")
        val grid = LazyStaggeredGridState()
        val vm = withContext(Dispatchers.Main) { LibraryViewModel(app) }
        withTimeout(60000) { while (!vm.loaded || vm.loading) delay(100) }
        withContext(Dispatchers.Main) {
            vm.mode = ViewMode.OFF
            host.setContent { Wall(vm, grid, false, false) {} }
        }
        delay(2000)
        for (mode in listOf(ViewMode.OFF, ViewMode.SMART, ViewMode.MOTION)) {
            repeat(3) { round ->
                withContext(Dispatchers.Main) {
                    grid.scrollToItem(0)
                    vm.mode = mode
                }
                val before = bytes.get()
                val count = strips()
                scroll(grid)
                val memory = Debug.MemoryInfo()
                Debug.getMemoryInfo(memory)
                log("endKiB=${memory.totalPss} native=${memory.nativePss} graphics=${memory.getMemoryStat("summary.graphics")} " +
                    "java=${memory.getMemoryStat("summary.java-heap")} other=${memory.getMemoryStat("summary.private-other")}")
                log("mode=$mode round=$round bytes=${bytes.get() - before} strips=${strips() - count}")
            }
        }
    }

    private suspend fun scroll(grid: LazyStaggeredGridState) {
        val frames = mutableListOf<Long>()
        val timestamps = mutableListOf<Long>()
        val callback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                timestamps.add(frameTimeNanos)
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
        var lost = 0
        var deadlines = 0
        var overdue = 0
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
            val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            frames.add(duration)
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                val deadline = metrics.getMetric(FrameMetrics.DEADLINE)
                if (deadline > 0) {
                    deadlines++
                    if (duration >= deadline) overdue++
                }
            }
            lost += dropped
        }
        var peak = 0L
        val scroll = host.lifecycleScope.launch(androidx.compose.ui.platform.AndroidUiDispatcher.Main) {
            host.window.addOnFrameMetricsAvailableListener(listener, Handler(host.mainLooper))
            Choreographer.getInstance().postFrameCallback(callback)
            try {
                val start = now()
                repeat(6) { step ->
                    grid.animateScrollBy(if (step < 4) 2400f else -2400f, androidx.compose.animation.core.tween(2000))
                    delay((start + (step + 1) * 5000 - now()).coerceAtLeast(0))
                }
            } finally {
                Choreographer.getInstance().removeFrameCallback(callback)
                host.window.removeOnFrameMetricsAvailableListener(listener)
            }
        }
        while (scroll.isActive) {
            peak = maxOf(peak, Debug.getPss())
            delay(500)
        }
        check(!scroll.isCancelled && frames.isNotEmpty() && grid.firstVisibleItemIndex > 0)
        val hz = host.window.decorView.display.refreshRate
        val missed = timestamps.zipWithNext().sumOf { (a, b) ->
            (Math.round((b - a) * hz / 1e9) - 1).coerceAtLeast(0)
        }
        val spanMs = (timestamps.last() - timestamps.first()) / 1000000
        val slow = frames.count { it > 1e9 / hz }
        log("callbacks=${timestamps.size} missedEstimate=$missed spanMs=$spanMs")
        log("scroll index=${grid.firstVisibleItemIndex} hz=$hz frames=${frames.size} " +
            "slow=$slow lost=$lost peakKiB=$peak overdue=$overdue deadlines=$deadlines")
    }

    private val fixtures = File(host.cacheDir, "device-media")
    private val bytes = AtomicLong()
    private val background = AtomicLong()
    private val sampled = AtomicLong()
    private val started = AtomicLong()
    @Volatile private var rate = 0L
    private val link = Any()
    private var nextNs = 0L

    private fun fixture(name: String) = File(fixtures, "$name.mp4")

    private fun readBlock(video: Video, offset: Long, amount: Int, ticket: ReadTicket): ByteArray {
        if (ticket.kind == TrafficKind.PREFETCH) started.incrementAndGet()
        Thread.sleep(35)
        val data = ByteArray(amount)
        val name = if (video.account == "bench") "base" else video.caption
        RandomAccessFile(fixture(name), "r").use {
            it.seek(offset)
            it.readFully(data, 0, minOf(amount.toLong(), it.length() - offset).coerceAtLeast(0).toInt())
        }
        var sent = 0
        while (sent < amount) {
            ticket.checkActive()
            val chunk = minOf(amount - sent, 8192)
            val speed = rate
            if (speed > 0) {
                val deadline = synchronized(link) {
                    nextNs = maxOf(nextNs, System.nanoTime()) + chunk * 1000000000L / speed
                    nextNs
                }
                java.util.concurrent.locks.LockSupport.parkNanos(deadline - System.nanoTime())
            }
            bytes.addAndGet(chunk.toLong())
            if (ticket.kind == TrafficKind.SIMILARITY) sampled.addAndGet(chunk.toLong())
            if (ticket.kind == TrafficKind.PREFETCH) background.addAndGet(chunk.toLong())
            sent += chunk
        }
        return data
    }

    private fun item(group: String, id: Int, name: String = "movie"): Item {
        val key = "$group-$id"
        return Item(Video("bench-$group", group, group, key, 1700000000000L + id, caption = name,
            fileName = if (name == "different") "base.mp4" else "$name.mp4",
            duration = when (name) {
                "movie" -> 32000L
                "collection" -> 10000L
                else -> 5000L
            }, size = fixture(name).length(), mediaId = key, width = 640, height = 360), "tato:$key")
    }

    private suspend fun mediaBench() {
        check(fixture("movie").length() > 0)
        val db = app.library
        db.set("network", "all")
        val vm = withContext(Dispatchers.Main) { LibraryViewModel(app) }
        withTimeout(10000) { while (!vm.loaded || vm.loading) delay(50) }
        for (mode in listOf(ViewMode.SMART, ViewMode.MOTION)) {
            // Distinct lengths keep automatic same-size sampling out of preview traffic.
            val rows = List(40) { index ->
                val row = item(mode.name, index, "base")
                row.copy(video = row.video.copy(size = row.video.size + mode.ordinal * 100 + index + 1))
            }
            db.ingest(rows)
            val grid = LazyStaggeredGridState()
            val before = bytes.get()
            val count = strips()
            withContext(Dispatchers.Main) {
                vm.mode = mode
                vm.reload(Browse.dialog(rows.first().video.dialogId), true)
                host.setContent { Wall(vm, grid, false, false) {} }
            }
            var peak = 0L
            var decoders = 0
            var hardware = 0
            var samples = 0
            val start = now()
            while (now() - start < 6000) {
                decoders = maxOf(decoders, WALL_DECODERS - previewDecoders.availablePermits)
                hardware = maxOf(hardware, avcDecoders())
                samples++
                peak = maxOf(peak, Debug.getPss())
                delay(25)
            }
            log("mode=$mode avcPeak=$hardware samples=$samples")
            log("preview mode=$mode strips=${strips() - count} slots=$decoders peakKiB=$peak bytes=${bytes.get() - before}")
            check(strips() > count && decoders in 1..WALL_DECODERS)
            withContext(Dispatchers.Main) { host.setContent {} }
            delay(500)
        }
        val surface = withContext(Dispatchers.Main) { SurfaceView(host).also { host.setContentView(it) } }
        delay(300)
        repeat(20) { play(surface, "cold-$it", true) }
        for (speed in listOf(125000L, 1000000L)) weak(surface, speed)
        for (lanes in listOf(4, 8, 16)) dedup(vm, surface, lanes)
        accuracy()
    }

    private fun avcDecoders(): Int {
        val fd = instrumentation.uiAutomation.executeShellCommand("dumpsys media.resource_manager")
        val pid = android.os.Process.myPid()
        var own = false
        return android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().useLines { lines ->
            lines.count { line ->
                val field = line.trim()
                if (field.startsWith("Pid:")) own = field == "Pid: $pid"
                own && field.startsWith("Name:") && field.endsWith(".avc.decoder")
            }
        }
    }

    private fun strips() = app.previewDir.listFiles().orEmpty().count { it.extension == "jpg" }

    private suspend fun accuracy() {
        val names = listOf("base", "recode", "watermark", "crop", "collection", "different")
        val rows = names.mapIndexed { i, name -> item("accuracy", i, name) }
        val db = app.library
        db.ingest(rows)
        for ((video) in rows) {
            val ticket = app.media.previewTicket(true, 6L * 1024 * 1024)
            try {
                val output = File(root, "${video.caption}.jpg")
                val strip = makeStrip(app, video, output, ticket, PreviewCancelToken())
                checkNotNull(strip).bitmap.recycle()
            } finally {
                app.media.finishPreview(ticket)
            }
        }
        val base = rows.first().video
        val candidates = db.candidates(1000)
        val misses = mutableListOf<String>()
        for ((video) in rows.drop(1)) {
            val hit = candidates.find { setOf(it.first.fileId, it.second.fileId) == setOf(base.fileId, video.fileId) }
            val cluster = db.mergedCountFor(video.fileId)
            log("pair=${video.caption} algorithm=${hit?.algorithm} merged=$cluster reason=${hit?.reason}")
            val expected = if (video.caption in setOf("recode", "watermark", "crop")) "frames-v2" else null
            if (cluster != 1 || hit?.algorithm != expected) misses.add(video.caption)
        }
        check(misses.isEmpty()) { "Unexpected candidates: $misses" }
    }

    private suspend fun play(surface: SurfaceView, label: String, seek: Boolean = false) {
        val row = item(label, 0)
        val start = now()
        val lease = app.bridge.lease(row.video, row.url)
        var frame = CompletableDeferred<Long>()
        val player = withContext(Dispatchers.Main) {
            (host.application as RecordApp).createPlayer().apply {
                volume = 0f
                setVideoSurfaceView(surface)
                addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() { frame.complete(now()) }
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        frame.completeExceptionally(error)
                    }
                })
            }
        }
        try {
            for (point in if (seek) listOf(0, 50, 90) else listOf(0)) {
                val began = if (point == 0) start else now()
                val target = row.video.duration * point / 100
                withContext(Dispatchers.Main) {
                    frame = CompletableDeferred()
                    if (point == 0) {
                        player.setMediaItem(MediaItem.fromUri(lease.url))
                        player.prepare()
                        player.play()
                    } else player.seekTo(target)
                }
                withTimeout(20000) {
                    val rendered = frame.await()
                    withContext(Dispatchers.Main) {
                        while (!player.isPlaying || player.currentPosition < target + 100) delay(10)
                    }
                    log("play=$label point=$point frame=${rendered - began} advancing=${now() - began}")
                }
            }
        } finally {
            withContext(Dispatchers.Main) { player.release() }
            lease.close()
        }
    }

    private suspend fun weak(surface: SurfaceView, speed: Long) = coroutineScope {
        val next = item("next-$speed", 1)
        app.library.ingest(listOf(next))
        val queue = listOf(next.video)
        val before = background.get()
        rate = 4000000L
        app.media.preload(queue, PlaybackBudget.next(9000, true))
        withTimeout(5000) { while (background.get() == before) delay(5) }
        rate = speed
        val atDrop = background.get()
        withTimeout(5000) { while (background.get() < atDrop + 32768) delay(5) }
        val requests = started.get()
        val low = PlaybackBudget.next(2900, true)
        app.media.preload(queue, low)
        val atCancel = background.get()
        val recovery = launch {
            delay(3000)
            rate = 0
        }
        play(surface, "weak-$speed")
        recovery.join()
        log("weak=$speed preloadBytes=${atCancel - before} " +
            "tail=${background.get() - atCancel} new=${started.get() - requests}")
        check(low.isEmpty() && requests == started.get())
        play(surface, "switch-$speed")
    }

    private suspend fun dedup(vm: LibraryViewModel, surface: SurfaceView, lanes: Int) = coroutineScope {
        val rows = List(64) { item("batch-$lanes", it) }
        app.library.ingest(rows)
        val controller = vm.dedup
        val before = sampled.get()
        val start = now()
        withContext(Dispatchers.Main) {
            controller.chooseLanes(lanes)
            controller.start(setOf(rows.first().video.dialogId), { false })
        }
        var peak = 0L
        var active = 0
        var pause = 0L
        withTimeout(90000) {
            while (controller.state.phase == DedupPhase.RUNNING) {
                peak = maxOf(peak, Debug.getPss())
                active = maxOf(active, controller.state.activeFiles)
                if (pause == 0L && controller.state.bytesRead > 0) {
                    val began = now()
                    withContext(Dispatchers.Main) {
                        vm.playback = QueueState(0, false)
                        app.media.prioritizePlayback()
                    }
                    try {
                        play(surface, "interrupt-$lanes")
                    } finally {
                        withContext(Dispatchers.Main) { vm.playback = null }
                    }
                    pause = now() - began
                }
                delay(35)
            }
        }
        val state = controller.state
        log("batch=$lanes sourceBytes=${sampled.get() - before}")
        log("lanes=$lanes active=$active phase=${state.phase} done=${state.checked} " +
            "failed=${state.failed} pending=${state.pending} ms=${now() - start} " +
            "pause=$pause bytes=${state.bytesRead} peakKiB=$peak")
        check(state.phase == DedupPhase.DONE && state.checked == rows.size && state.failed == 0)
        check(pause > 0 && state.bytesRead == rows.size * 5L * BLOCK)
    }
}
