package tato

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.BitmapFactory
import android.widget.TextView
import android.view.Gravity
import android.view.WindowManager
import java.security.MessageDigest
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import java.io.File
import kotlinx.coroutines.cancel

/** Explicit device-only runs. Report counts, never dialog contents, identifiers or native errors. */
class AccountAcceptance : Instrumentation() {
    private lateinit var mode: String
    private var seekLanes: Int? = null
    private var group = ""
    private var otherGroup = ""
    private val app get() = targetContext.applicationContext as RecordApp
    private val root get() = File(app.cacheDir, "account-acceptance")
    private val source by lazy { TatoSourceViewModel(app) }
    private val native = NativeTatoSource()
    private val config get() = File(app.noBackupFilesDir, "tato-source")
    private val scans by lazy { ScanStore(app, "account-acceptance") }
    private val results = Bundle()
    private var stage = "start"
    private val foreground = java.util.concurrent.CountDownLatch(1)
    private lateinit var host: Activity

    // Keep only the test host in the foreground. Loading the production wall
    // here would start previews and contaminate the network measurements.
    override fun newActivity(cl: ClassLoader, className: String, intent: Intent): Activity {
        if (className != MainActivity::class.java.name || intent.action != "tato.ACCEPTANCE") {
            return super.newActivity(cl, className, intent)
        }
        return object : androidx.activity.ComponentActivity() {
            override fun onCreate(savedInstanceState: Bundle?) {
                super.onCreate(savedInstanceState)
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                setContentView(TextView(this).apply {
                    gravity = Gravity.CENTER
                    text = "映迹 · 正在验证视频来源\n测试记录保存在隔离目录"
                    textSize = 18f
                })
                host = this
                foreground.countDown()
            }
        }
    }

    override fun onCreate(arguments: Bundle?) {
        mode = arguments?.getString("mode").orEmpty()
        seekLanes = arguments?.getString("lanes")?.toIntOrNull()
        group = arguments?.getString("group").orEmpty()
        otherGroup = arguments?.getString("other").orEmpty()
        start()
    }

    override fun onStart() {
        try {
            if (mode == "catalogBench" || mode == "mediaBench") {
                stage = mode
                check(foreground.await(25, java.util.concurrent.TimeUnit.SECONDS))
                DeviceBench(host as androidx.activity.ComponentActivity, this).run(mode)
                results.putString("passed", mode)
                finish(Activity.RESULT_OK, results)
                return
            }
            if (mode == "capture") {
                stage = "capture"
                sendStatus(1, Bundle().apply { putString("host", "ready") })
                check(foreground.await(25, java.util.concurrent.TimeUnit.SECONDS))
                verifyCapture()
                finish(Activity.RESULT_OK, results)
                return
            }
            if (mode == "mkv") {
                stage = "mkv"
                sendStatus(1, Bundle().apply { putString("host", "ready") })
                check(foreground.await(25, java.util.concurrent.TimeUnit.SECONDS))
                verifyMkv(host, group)
                finish(Activity.RESULT_OK, results)
                return
            }
            if (mode == "index") {
                stage = "indexHost"
                sendStatus(1, Bundle().apply { putString("host", "ready") })
                check(foreground.await(15, java.util.concurrent.TimeUnit.SECONDS))
            } else if (mode.startsWith("cross") || mode in setOf("identity", "album", "identityPlayback", "play", "seek", "preview")) {
                stage = "foreground"
                startActivitySync(Intent(app, MainActivity::class.java).setAction("tato.ACCEPTANCE")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            val online = app.getSystemService(ConnectivityManager::class.java).activeNetwork != null
            results.putBoolean("online", online)
            if (mode == "index") {
                index()
            } else if (mode == "baseline" || mode == "upgrade") {
                verifyUpgrade(app, results, mode == "baseline") { stage = it }
            } else if (mode in setOf("cross", "crossEdit", "crossRecall", "crossPlayback",
                    "crossRetained", "crossCapture", "crossUniqueRecall")) {
                cross()
            } else if (mode == "identityPlayback") {
                stage = "identityGroup"
                check(group.isNotBlank() && app.tatoMedia.ensureAccount() != null)
                val dialog = source.parseDialogs(native.dialogs(config)).single {
                    it.peerType != "user" && it.title.trim() == group
                }
                val rows = page(dialog, 0).videos.map { it.video }.sortedBy { it.message.toLong() }
                check(rows.size == 8)
                verifyIdentityPlayback(app, rows, results) { stage = it }
            } else if (mode == "album" || mode == "identity") {
                album()
            } else if (mode in listOf("seed", "signedOut", "relogin", "replay")) {
                check(app.packageName == "com.scholarpei.tatorecord.acceptance")
                check(app.library.setting("linked") != "1")
                if (mode == "seed") seed() else verifySaved()
            } else if (mode == "cleanup") {
                check(root.deleteRecursively())
                app.deleteSharedPreferences("account-acceptance")
            } else if (mode == "download") {
                download()
            } else {
                check(mode in listOf("history", "offline", "resume", "play", "seek", "preview"))
                check(online == (mode != "offline"))
                root.mkdirs()
                Library(File(root, "test.sqlite").path).use { library ->
                    when (mode) {
                        "history" -> history(library)
                        "offline" -> offline(library)
                        "resume" -> resume(library)
                        "play", "seek" -> play()
                        "preview" -> preview()
                    }
                }
            }
            results.putString("passed", mode)
            finish(Activity.RESULT_OK, results)
        } catch (failure: Throwable) {
            results.putString("failed", stage)
            results.putString("type", failure.javaClass.simpleName)
            if (stage == "self" && failure.message in setOf("SELF_VECTOR", "SELF_FLAGS", "SELF_CONSTRUCTOR",
                    "SESSION_MISSING", "NETWORK_OR_PROTOCOL", "SELF_UNAVAILABLE")) {
                results.putString("category", failure.message)
            }
            results.putInt("line", failure.stackTrace.firstOrNull {
                it.className.startsWith("tato.AccountAcceptance")
            }?.lineNumber ?: 0)
            finish(Activity.RESULT_CANCELED, results)
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    // Fixture: a moving 960x540 test pattern of at least 8 seconds in cache/verify-player-b.mp4.
    private fun verifyCapture() = kotlinx.coroutines.runBlocking {
        val fixture = File(app.cacheDir, "verify-player-b.mp4")
        check(fixture.isFile && android.os.Build.VERSION.SDK_INT >= 29)
        lateinit var player: ExoPlayer
        lateinit var surface: android.view.SurfaceView
        val ready = java.util.concurrent.CountDownLatch(1)
        runOnMainSync {
            val view = androidx.media3.ui.PlayerView(host)
            host.setContentView(view)
            surface = view.videoSurfaceView as android.view.SurfaceView
            player = app.createPlayer()
            view.player = player
            player.addListener(object : androidx.media3.common.Player.Listener {
                override fun onRenderedFirstFrame() = ready.countDown()
            })
            player.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(fixture)))
            player.prepare()
            player.play()
        }
        try {
            check(ready.await(10, java.util.concurrent.TimeUnit.SECONDS))
            for (animated in listOf(false, true)) {
                stage = if (animated) "webp" else "png"
                val shot = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    copyFrames(surface, 960, 540, animated)
                }
                if (animated) check(!shot.frames.first().contentEquals(shot.frames.last()))
                if (animated) results.putString("firstChunk", String(shot.frames.first(), 12, 4, Charsets.US_ASCII))
                val uri = shot.save(app)
                try {
                    val source = android.graphics.ImageDecoder.createSource(app.contentResolver, uri)
                    val drawable = android.graphics.ImageDecoder.decodeDrawable(source)
                    check((drawable is android.graphics.drawable.AnimatedImageDrawable) == animated)
                    check(drawable.intrinsicWidth == shot.width && drawable.intrinsicHeight == shot.height)
                    results.putInt(stage + "Frames", shot.frames.size)
                    check(shot.share(app).action == Intent.ACTION_CHOOSER)
                } finally {
                    app.contentResolver.delete(uri, null, null)
                    File(app.cacheDir, "captures/" + shot.name).delete()
                }
            }
        } finally {
            runOnMainSync { player.release() }
        }
    }

    private fun verifyMkv(activity: Activity, address: String) {
        require(address.startsWith("content://"))
        val descriptor = app.contentResolver.openAssetFileDescriptor(android.net.Uri.parse(address), "r")!!
        val input = descriptor.createInputStream().channel
        val video = Video("test", "local", "mkv", "1", 1, size = input.size(), fileName = "video.mkv")
        val cache = RangeCache(File(root, "mkv-${SystemClock.elapsedRealtime()}"))
        val bridge = Bridge(cache) { _, _, offset, size, _ ->
            SystemClock.sleep(180)
            val data = java.nio.ByteBuffer.allocate(size)
            while (data.hasRemaining()) check(input.read(data, offset + data.position()) > 0)
            data.array()
        }
        bridge.parallelism = 32
        val lease = bridge.lease(video, "tato:local", startupLanes = 32)
        val preview = FramePreview(app)
        val item = MediaItem.fromUri(lease.url)
        lateinit var player: ExoPlayer
        lateinit var playback: PlatformPlayback
        runOnMainSync {
            val view = androidx.media3.ui.PlayerView(activity)
            view.useController = false
            activity.setContentView(view)
            player = app.createPlayer()
            playback = PlatformPlayback(app, player, item, video.size)
            view.player = player
            player.volume = 0f
            preview.open(lease.url, video.size)
            preview.durationMs = 389320
            preview.request(281332)
            player.addListener(object : androidx.media3.common.Player.Listener {
                override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                    if (tracks.isEmpty) return
                    player.removeListener(this)
                    playback.restart(player.currentPosition)
                }
            })
            player.setMediaItem(item, 281332L)
            player.prepare()
            player.playWhenReady = true
        }
        try {
            SystemClock.sleep(1550)
            for (target in listOf(0L, 137512L, 209323L, 154000L, 184500L, 41000L, 290000L)) {
                runOnMainSync {
                    preview.playbackSettled()
                    preview.request(target)
                    playback.restart(target)
                }
                SystemClock.sleep(280)
            }
            for (target in listOf(137512L, 209323L, 155000L, 78000L)) {
                stage = "seek-$target"
                runOnMainSync { playback.restart(target) }
                repeat(12) {
                    SystemClock.sleep(250)
                    runOnMainSync { playback.checkFrames() }
                }
                fun sample(): Int {
                    var count = 0
                    runOnMainSync {
                        val counters = player.videoDecoderCounters
                        counters?.ensureUpdated()
                        count = counters?.renderedOutputBufferCount ?: 0
                        sendStatus(1, Bundle().apply {
                            putString("frames", "target=$target pos=${player.currentPosition} rendered=$count " +
                                "input=${counters?.queuedInputBufferCount} dropped=${counters?.droppedBufferCount} " +
                                "skipped=${counters?.skippedOutputBufferCount} error=${player.playerError?.cause}")
                        })
                    }
                    return count
                }
                val before = sample()
                SystemClock.sleep(1500)
                if (sample() - before < 15) {
                    SystemClock.sleep(5000)
                    val after = sample()
                    SystemClock.sleep(1500)
                    check(sample() - after >= 15)
                }
            }
        } finally {
            runOnMainSync {
                preview.close()
                player.release()
            }
            lease.close()
            bridge.close()
            cache.clear()
            cache.close()
            input.close()
            descriptor.close()
        }
    }

    private fun dialogs(): List<TatoDialog> {
        stage = "login"
        check(TatoLoginViewModel(app).authorized)
        stage = "dialogs"
        check(app.tatoMedia.ensureAccount() != null)
        val rows = source.parseDialogs(native.dialogs(config))
        results.putInt("dialogs", rows.size)
        val indexed = app.library.dialogs().associate { it.id to it.origins }
        results.putInt("indexed", indexed.values.sum())
        return rows.filter { it.dialogId in indexed }.sortedByDescending { indexed[it.dialogId] }
    }

    private fun index() = kotlinx.coroutines.runBlocking {
        stage = "indexAccount"
        val account = checkNotNull(app.tatoMedia.ensureAccount())
        val uid = android.os.Process.myUid()
        fun received() = android.net.TrafficStats.getUidRxBytes(uid)
        val before = received()
        val media = app.media.cache.received.get()
        stage = "indexDialogs"
        val available = source.parseDialogs(native.dialogs(config))
        val selected = listOf("test_message", "test_message_2").map { name ->
            available.single { it.account == account && it.peerType != "user" && it.title.trim() == name }
        }
        Library(":memory:").use { db ->
            var retries = 0
            val queue = IndexQueue(db, { dialog, offset, _ ->
                checkedHistory(dialog, offset, 3) { reqOffset, limit ->
                    if (limit != 3) retries++
                    page(dialog, reqOffset, limit)
                }
            }, app.tatoMedia::confirmedMissing)
            for (round in 1..2) {
                stage = "indexRound$round"
                val now = System.currentTimeMillis()
                val totals = selected.associateWith { IntArray(3) }
                selected.forEach {
                    queue.add(it, db.startCatalog(CatalogTask(it.dialogId, account, TimeRange(0, now),
                        rollingDays = 0), now))
                }
                queue.run({ Browse() }, { false }) { dialog, commit ->
                    val counts = totals.getValue(dialog)
                    if (commit.task.state == ScanState.RUNNING) counts[0]++
                    counts[1] += commit.added
                    counts[2] += commit.retired
                    if (commit.added > 0) check(db.page(Browse.dialog(dialog.dialogId)).items.isNotEmpty())
                }
                selected.forEachIndexed { index, dialog ->
                    val prefix = "r${round}g${index + 1}"
                    val task = requireNotNull(db.catalogTask(dialog.dialogId))
                    val counts = totals.getValue(dialog)
                    results.putInt("${prefix}Pages", counts[0])
                    results.putString("${prefix}High", digest(db.device, task.high.toString()).take(8))
                    results.putInt("${prefix}Added", counts[1])
                    results.putInt("${prefix}Retired", counts[2])
                    results.putInt("${prefix}Spans", task.coverage.size)
                    results.putInt("${prefix}Gaps", task.gaps.size)
                    results.putString("${prefix}Error", task.error?.name ?: "NONE")
                    results.putString("${prefix}Cursor", if (task.offset == 0L) "0"
                        else digest(db.device, task.offset.toString()).take(8))
                }
                val tasks = db.catalogTasks(account)
                check(tasks.size == 2 && tasks.all { it.state == ScanState.COMPLETE && it.gaps.isEmpty() })
                val added = totals.values.sumOf { it[1] }
                if (round == 1) check(totals.values.all { it[1] > 0 })
                else {
                    results.putInt("replayAdded", added)
                    check(added == 0)
                }
            }
            results.putInt("headRetries", retries)
            stage = "indexSearch"
            val bytes = received()
            selected.forEach { dialog ->
                check(db.page(Browse.dialog(dialog.dialogId).copy(text = dialog.title)).items.isNotEmpty())
            }
            if (before >= 0) {
                results.putLong("uidRxBytes", bytes - before)
                results.putLong("searchRxBytes", received() - bytes)
            }
            results.putLong("extraBytes", app.media.cache.received.get() - media)
            check(results.getLong("extraBytes") == 0L)
        }
    }

    private fun cross() {
        stage = "crossDialogs"
        check(group.isNotBlank() && otherGroup.isNotBlank() && group != otherGroup)
        val account = checkNotNull(app.tatoMedia.ensureAccount())
        val dialogs = source.parseDialogs(native.dialogs(config))
        fun named(name: String): TatoDialog {
            val matches = dialogs.filter { it.account == account && it.title.trim() == name && it.peerType != "user" }
            results.putInt(if (name == group) "firstGroups" else "secondGroups", matches.size)
            return matches.single()
        }
        val first = named(group)
        val second = named(otherGroup)
        stage = "crossPages"
        val originals = page(first, 0).videos.map { it.video }.sortedBy { it.message.toLong() }
        val latest = page(second, 0)
        val target = latest.videos.map { it.video }.sortedBy { it.message.toLong() }
        results.putInt("firstCount", originals.size)
        results.putInt("secondCount", target.size)
        check(originals.size == 8 && first.dialogId != second.dialogId)
        val selected = originals.first()
        val videoTwo = originals[1]
        val firstThree = listOf(selected) + target.take(if (mode == "cross") 2 else 1)
        results.putInt("forwardDocs", firstThree.distinctBy { it.mediaId }.size)
        results.putInt("forwardDates", firstThree.distinctBy { it.version }.size)
        results.putInt("forwardReadVersions", firstThree.distinctBy { it.referenceVersion }.size)
        results.putInt("forwardFiles", firstThree.distinctBy { it.fileId }.size)
        results.putInt("resolvable", target.count { app.tatoMedia.source(it) != null })
        val key = digest("identity-acceptance", first.dialogId, second.dialogId)
        val folder = File(root, "identity")
        folder.mkdirs()
        val saved = File(folder, "$key.sqlite")
        if (mode != "cross") check(saved.isFile)
        val before = app.library.backlog()
        Library(saved.path).use { db ->
            fun sanitized(v: Video): Video = v.copy(chatName = if (v.dialogId == first.dialogId) "A" else "B",
                caption = digest("acceptance", v.caption), fileName = "", sender = "", post = "")
            val originalRows = originals.map { Item(sanitized(it)) }
            val secondRows = target.map { Item(sanitized(it)) }
            val wall = Browse.dialog(second.dialogId)
            val raw = Browse(originalMessages = true, dialogs = setOf(second.dialogId))
            val existing = db.page(raw).items.map { it.video }.sortedBy { it.message.toLong() }
            fun reconcile(library: Library): Int = reconcileTato(library, second,
                latest, verify = app.tatoMedia::confirmedMissing)
            when (mode) {
                "cross" -> {
                    stage = "crossSample"
                    check(target.size >= 3 && target.take(3).all { it.dialogId == second.dialogId })
                    val reupload = target[2]
                    results.putBoolean("reuploadSameDoc", reupload.mediaId == videoTwo.mediaId)
                    results.putBoolean("reuploadSameFile", reupload.fileId == videoTwo.fileId)
                    results.putBoolean("reuploadSameMeta", reupload.size == videoTwo.size && reupload.duration == videoTwo.duration)
                    results.putBoolean("hasCaption", reupload.caption.isNotBlank())
                    results.putBoolean("captionA", reupload.caption.trim() == "ID03-A")
                    results.putLong("reuploadEstimate", reupload.size)
                    results.putLong("forwardEstimate", firstThree.distinctBy { it.fileId }.sumOf { it.size })
                    results.putLong("comparisonEstimate", videoTwo.size + reupload.size)
                    stage = "crossCapture"
                    if (existing.isEmpty()) {
                        db.ingest(originalRows + secondRows)
                        db.set("editedRow", reupload.rowId)
                        db.set("firstForward", target[0].rowId)
                        db.set("secondForward", target[1].rowId)
                        db.record(Event(Action.PROGRESS, reupload.fileId, System.currentTimeMillis(), position = 1200,
                            elapsed = 1200, session = "caption", origin = reupload.rowId))
                        db.act(listOf(selected.fileId), Action.WATCH)
                        db.act(listOf(selected.fileId), Action.FAVORITE)
                    }
                    results.putInt("replayed", db.ingest(originalRows + secondRows))
                    results.putInt("allCards", db.page().items.size)
                    results.putInt("firstCards", db.page(Browse.dialog(first.dialogId)).items.size)
                    results.putInt("secondCards", db.page(wall).items.size)
                    results.putInt("secondOrigins", db.page(raw).items.size)
                    results.putInt("firstVideoSources", db.sources(selected.fileId).size)
                    results.putInt("forwardShared", db.page(raw).items.count { it.watched && it.favorite })
                    results.putInt("forwardEdited", target.take(2).count { it.edited != it.sent })
                    stage = "crossSingleLookup"
                    results.putString("messageStatus", native.messageStatus(config, target[0]))
                    check(db.page(raw).items.size == target.size && db.playhead(reupload.fileId).first == 1200L)
                    check(db.ingest(originalRows + secondRows) == 0)
                    if (firstThree.distinctBy { it.fileId }.size == 1) {
                        Library(":memory:").use { isolated ->
                            isolated.ingest(firstThree.map { Item(sanitized(it)) })
                            val a = Browse.dialog(first.dialogId)
                            val b = Browse.dialog(second.dialogId)
                            check(isolated.page().items.single().sources == 3)
                            check(isolated.page(a).items.size == 1 && isolated.page(b).items.size == 1)
                            check(isolated.page(Browse(byDialog = true)).items.size == 2)
                            check(isolated.sources(selected.fileId).size == 3)
                            check(isolated.dialogs().map { it.origins }.sorted() == listOf(1, 2))
                            isolated.act(listOf(selected.fileId), Action.FAVORITE)
                            isolated.act(listOf(target[0].fileId), Action.WATCH)
                            val undo = isolated.act(listOf(target[1].fileId), Action.DISLIKE)
                            check(listOf(a, b, Browse()).all {
                                val card = isolated.page(it).items.single()
                                card.watched && card.disliked && card.favorite
                            })
                            isolated.undoDislike(undo)
                            check(isolated.dialogs().all { it.fresh == 0 })
                            results.putBoolean("id01", true)
                        }
                    }
                }
                "crossPlayback" -> {
                    stage = "reupload"
                    val again = target.single { it.rowId == db.setting("editedRow") }
                    val files = listOf(videoTwo, again)
                    check(files.all { it.size in 1..1_048_576 })
                    verifyReupload(app, files, results) { stage = it }
                }
                "crossEdit" -> {
                    stage = "captionEdit"
                    val baseline = checkNotNull(db.item(checkNotNull(db.setting("editedRow")))).video
                    val edited = secondRows.single { it.video.origin == baseline.origin }.video
                    results.putBoolean("captionChanged", baseline.caption != edited.caption)
                    results.putBoolean("captionB", edited.caption == digest("acceptance", "ID03-B"))
                    results.putBoolean("editNewer", edited.edited > baseline.edited)
                    results.putBoolean("sameFile", edited.fileId == baseline.fileId)
                    results.putBoolean("sameRow", edited.rowId == baseline.rowId)
                    results.putBoolean("sameSent", edited.sent == baseline.sent)
                    results.putBoolean("sameDocumentDate", edited.version == baseline.version)
                    check(edited.caption != baseline.caption || results.getBoolean("captionB"))
                    db.ingest(secondRows)
                    check(db.item(edited.rowId)?.video?.caption == edited.caption)
                    check(db.playhead(edited.fileId).first == 1200L)
                    check(db.ingest(listOf(Item(baseline))) == 0)
                    results.putBoolean("progressKept", true)
                }
                "crossRecall" -> {
                    stage = "withdrawal"
                    val prior = checkNotNull(db.item(checkNotNull(db.setting("firstForward")))).video
                    val other = checkNotNull(db.item(checkNotNull(db.setting("secondForward")))).video
                    val missing = target.none { it.origin == prior.origin && !it.unavailable }
                    results.putBoolean("absent", missing)
                    check(missing && target.any { it.rowId == other.rowId && !it.unavailable })
                    val status = native.messageStatus(config, prior)
                    results.putString("messageStatus", status)
                    results.putString("controlStatus", native.messageStatus(config, other))
                    results.putBoolean("cachedPoster", app.tatoMedia.cachedPoster(prior) != null)
                    results.putInt("existingSpans", app.media.cache.cachedSpans(prior).size)
                    stage = "documentAccess"
                    // Use the current signed-in source directly. No MediaAccess
                    // fallback or cached bytes can turn a denial into success.
                    val original = native.range(config, prior, 0, 65536)
                    results.putInt("originalBytes", original?.size ?: 0)
                    if (original != null) {
                        val middle = prior.size / 2 / 4096 * 4096
                        val sample = native.range(config, prior, middle, 65536)
                        results.putInt("originalMiddle", sample?.size ?: 0)
                    }
                    stage = "withdrawalFallback"
                    check(app.tatoMedia.confirmedMissing(prior, other))
                    check(!app.tatoMedia.confirmedMissing(other, prior))
                    Library(":memory:").use { fresh ->
                        fresh.ingest(existing.map { Item(it.copy(unavailable = false)) } +
                            listOf(Item(prior.copy(unavailable = false))))
                        results.putInt("checkedPage", latest.scanned)
                        results.putInt("localBefore", fresh.activeTato(prior.chat, prior.account).size)
                        results.putBoolean("outsidePage", prior.message.toLong() < latest.oldestId)
                        val reconciled = reconcile(fresh)
                        results.putInt("reconciled", reconciled)
                        check(reconciled >= 1)
                        check(fresh.item(prior.rowId)?.video?.unavailable == true)
                        check(reconcile(fresh) == 0)
                        results.putBoolean("incremental", true)
                    }
                    reconcile(db)
                    check(db.ingest(listOf(Item(prior.copy(unavailable = false)))) == 0)
                    val fallback = db.fileSources(prior.fileId).firstOrNull { it.rowId == other.rowId }
                    check(fallback != null && app.tatoMedia.source(fallback) != null)
                    check(db.watched(prior.fileId) && db.savedIn(prior.fileId).isNotEmpty())
                    val bytes = app.tatoMedia.readBlock(fallback, 0, minOf(65536L, fallback.size).toInt(), ReadTicket())
                    results.putInt("fallbackBytes", bytes.size)
                    results.putBoolean("sameHead", original?.contentEquals(bytes) == true)
                    val persisted = checkNotNull(db.item(prior.rowId)).video
                    check(persisted == prior.copy(unavailable = true) && db.page(raw).items.size == 3)
                    check(db.page(wall).items.size == 2)
                    check(db.playhead(checkNotNull(db.item(checkNotNull(db.setting("editedRow")))).video.fileId).first == 1200L)
                    results.putBoolean("kept", true)
                    results.putInt("retainedSources", db.sources(prior.fileId).size)
                    results.putInt("unavailable", db.sources(prior.fileId).count { it.unavailable })
                }
                "crossRetained" -> {
                    val prior = checkNotNull(db.item(checkNotNull(db.setting("firstForward")))).video
                    check(prior.unavailable && target.none { it.origin == prior.origin })
                    val cold = File(folder, "cold-" + prior.rowId)
                    check(!cold.exists() || cold.deleteRecursively())
                    try {
                        verifyRetainedPlayback(app, prior, cold, results, offline = false) { stage = it }
                        check(results.getBoolean("onlineEnded"))
                        verifyRetainedPlayback(app, prior, cold, results, offline = true) { stage = it }
                    } finally {
                        check(cold.deleteRecursively())
                    }
                }
                "crossCapture", "crossUniqueRecall" -> {
                    val savedRow = checkNotNull(db.item(checkNotNull(db.setting("editedRow")))).video
                    val other = checkNotNull(db.item(checkNotNull(db.setting("secondForward")))).video
                    val cache = File(folder, "kept-" + savedRow.rowId)
                    val count = (originals + target).count { it.mediaId == savedRow.mediaId }
                    results.putInt("matchingDocuments", count)
                    check(savedRow.caption == digest("acceptance", "ID03-B"))
                    check(db.playhead(savedRow.fileId).first == 1200L)
                    check(db.sources(savedRow.fileId).size == 1)
                    val status = native.messageStatus(config, savedRow)
                    results.putString("messageStatus", status)
                    if (mode == "crossCapture") {
                        stage = "beforeUniqueRecall"
                        check(count == 1 && status == "present" && !savedRow.unavailable)
                        check(target.single { it.rowId == savedRow.rowId }.caption.trim() == "ID03-B")
                        check(app.tatoMedia.poster(savedRow) != null)
                        if (db.savedIn(savedRow.fileId).isEmpty()) db.act(listOf(savedRow.fileId), Action.FAVORITE)
                        verifyRetainedPlayback(app, savedRow, cache, results, offline = false) { stage = it }
                        check(results.getBoolean("onlineEnded"))
                    } else {
                        stage = "afterUniqueRecall"
                        check(count == 0 && target.any { it.rowId == other.rowId })
                        check(app.tatoMedia.confirmedMissing(savedRow, other))
                        check(reconcile(db) == if (savedRow.unavailable) 0 else 1)
                        val retired = checkNotNull(db.item(savedRow.rowId)).video
                        check(retired == savedRow.copy(unavailable = true))
                        check(db.fileSources(retired.fileId).isEmpty())
                        check(db.page(wall).items.size == 2 && db.page(raw).items.size == 3)
                        check(db.page(Browse(Filter.HISTORY)).items.any { it.video.rowId == retired.rowId })
                        results.putBoolean("incremental", true)
                        val offlineProof = verifyRetainedPlayback(app, retired, cache, results, offline = true) { stage = it }
                        stage = "rawOriginal"
                        val head = native.range(config, retired, 0, 65536)
                        val offset = retired.size / 2 / 4096 * 4096
                        val middle = native.range(config, retired, offset, 65536)
                        results.putInt("originalBytes", head?.size ?: 0)
                        results.putInt("originalMiddle", middle?.size ?: 0)
                        val cold = File(folder, "cold-" + retired.rowId)
                        check(!cold.exists() || cold.deleteRecursively())
                        try {
                            val onlineProof = verifyRetainedPlayback(app, retired, cold, results, offline = false) { stage = it }
                            if (onlineProof != null) {
                                check(onlineProof == offlineProof)
                                results.putBoolean("cacheMatch", true)
                            }
                        } finally {
                            if (cold.exists()) check(cold.deleteRecursively())
                        }
                    }
                    check(app.tatoMedia.cachedPoster(savedRow) != null && db.savedIn(savedRow.fileId).isNotEmpty())
                    check(db.playhead(savedRow.fileId).first == 1200L)
                    results.putBoolean("posterKept", true)
                    results.putBoolean("favoriteKept", true)
                    results.putBoolean("progressKept", true)
                }
            }
        }
        check(app.library.backlog() == before)
        results.putBoolean("dailyUnchanged", true)
    }

    private fun download() = kotlinx.coroutines.runBlocking {
        stage = "downloadSetup"
        val block = BLOCK
        val total = block * 4
        val payload = ByteArray(total) { (it % 251).toByte() }
        val stamp = System.currentTimeMillis()
        val fileName = "tato-dl-check-$stamp.mp4"
        val video = Video("test", "download", "下载测试", stamp.toString(), stamp, fileName = fileName, size = total.toLong())
        val failMiddle = java.util.concurrent.atomic.AtomicBoolean(true)
        val server = java.net.ServerSocket(0, 32, java.net.InetAddress.getByName("127.0.0.1"))
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val serverThread = Thread {
            while (running.get()) {
                val socket = try { server.accept() } catch (_: java.io.IOException) { break }
                Thread {
                    socket.use { client ->
                        try {
                            client.soTimeout = 5_000
                            val reader = java.io.BufferedReader(java.io.InputStreamReader(client.getInputStream(), Charsets.US_ASCII))
                            reader.readLine() ?: return@Thread
                            var range: String? = null
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                if (line.startsWith("Range:", true)) range = line.substringAfter(':').trim()
                            }
                            val match = Regex("""bytes=(\d+)-(\d*)""").find(range.orEmpty()) ?: return@Thread
                            val start = match.groupValues[1].toInt()
                            val end = (match.groupValues[2].toIntOrNull() ?: (total - 1)).coerceAtMost(total - 1)
                            val expectedLength = end - start + 1
                            val cutShort = failMiddle.get() && start >= block
                            val sendLength = if (cutShort) 4096 else expectedLength
                            val output = client.getOutputStream()
                            output.write(
                                ("HTTP/1.1 206 Partial Content\r\nContent-Type: video/mp4\r\n" +
                                    "Content-Range: bytes $start-$end/$total\r\nContent-Length: $expectedLength\r\n" +
                                    "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
                            )
                            output.write(payload, start, sendLength)
                            output.flush()
                        } catch (_: Exception) {
                            // Expected socket resets when cancellation or a truncated response closes.
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val cacheDir = File(root, "download-cache")
        cacheDir.deleteRecursively()
        cacheDir.mkdirs()
        val cache = RangeCache(cacheDir, capacity = 32L * 1024 * 1024)
        val bridge = Bridge(cache)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
        val downloads = VideoDownloads(app, { bridge }, scope, notify = {})
        val address = "http://127.0.0.1:${server.localPort}/clip.mp4"

        fun rowsWithIds(): List<Triple<android.net.Uri, Int, Long>> {
            val found = mutableListOf<Triple<android.net.Uri, Int, Long>>()
            val projection = arrayOf(
                android.provider.MediaStore.Video.Media._ID,
                android.provider.MediaStore.Video.Media.IS_PENDING,
                android.provider.MediaStore.Video.Media.SIZE
            )
            val cursor = app.contentResolver.query(
                android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${android.provider.MediaStore.Video.Media.DISPLAY_NAME}=?",
                arrayOf(fileName),
                null
            ) ?: error("MediaStore query returned null")
            cursor.use {
                while (it.moveToNext()) {
                    val uri = android.content.ContentUris.withAppendedId(
                        android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, it.getLong(0)
                    )
                    found += Triple(uri, it.getInt(1), it.getLong(2))
                }
            }
            return found
        }

        try {
            stage = "downloadFail"
            downloads.start(video, address)
            var deadline = SystemClock.elapsedRealtime() + 20_000
            while (downloads.state(video.fileId)?.status != DownloadStatus.FAILED &&
                SystemClock.elapsedRealtime() < deadline
            ) SystemClock.sleep(100)
            check(downloads.state(video.fileId)?.status == DownloadStatus.FAILED) {
                "expected FAILED, got ${downloads.state(video.fileId)}"
            }
            check(rowsWithIds().isEmpty()) { "failed download left MediaStore rows: ${rowsWithIds()}" }
            results.putBoolean("failureCleaned", true)

            stage = "downloadRetry"
            failMiddle.set(false)
            downloads.start(video, address)
            deadline = SystemClock.elapsedRealtime() + 20_000
            while (downloads.state(video.fileId)?.status != DownloadStatus.DONE &&
                SystemClock.elapsedRealtime() < deadline
            ) SystemClock.sleep(100)
            check(downloads.state(video.fileId)?.status == DownloadStatus.DONE) {
                "expected DONE on retry, got ${downloads.state(video.fileId)}"
            }
            val rows = rowsWithIds()
            check(rows.size == 1 && rows[0].second == 0 && rows[0].third == total.toLong()) {
                "unexpected published rows: $rows"
            }
            val saved = app.contentResolver.openInputStream(rows[0].first)?.use { it.readBytes() }
                ?: error("cannot reopen saved video")
            check(saved.contentEquals(payload)) { "saved bytes differ: ${saved.size} vs $total" }
            results.putBoolean("retryPublished", true)
            results.putBoolean("bytesMatch", true)
            results.putLong("downloadBytes", saved.size.toLong())

            stage = "downloadPersisted"
            val restarted = VideoDownloads(app, { bridge }, scope, notify = {})
            restarted.refreshExisting(video)
            deadline = SystemClock.elapsedRealtime() + 10_000
            while (restarted.state(video.fileId)?.status != DownloadStatus.DONE &&
                SystemClock.elapsedRealtime() < deadline
            ) SystemClock.sleep(100)
            check(restarted.state(video.fileId)?.status == DownloadStatus.DONE) {
                "persisted record was not recognized after simulated restart"
            }
            results.putBoolean("persistedRecognized", true)

            stage = "downloadAdoptExisting"
            app.getSharedPreferences("video-downloads", android.content.Context.MODE_PRIVATE)
                .edit().remove(video.fileId).commit()
            val adopter = VideoDownloads(app, { bridge }, scope, notify = {})
            adopter.refreshExisting(video)
            deadline = SystemClock.elapsedRealtime() + 10_000
            while (adopter.state(video.fileId)?.status != DownloadStatus.DONE &&
                SystemClock.elapsedRealtime() < deadline
            ) SystemClock.sleep(100)
            val adoptedPref = app.getSharedPreferences("video-downloads", android.content.Context.MODE_PRIVATE)
                .getString(video.fileId, null)
            check(adopter.state(video.fileId)?.status == DownloadStatus.DONE &&
                adoptedPref?.substringBefore('\n') == rows[0].first.toString()
            ) { "unrecorded album file was not adopted: state=${adopter.state(video.fileId)} pref=$adoptedPref" }
            results.putBoolean("adoptRecognized", true)

            stage = "downloadAfterAlbumDelete"
            app.contentResolver.delete(rows[0].first, null, null)
            restarted.toggle(video, address)
            deadline = SystemClock.elapsedRealtime() + 20_000
            while (SystemClock.elapsedRealtime() < deadline) {
                val currentRows = rowsWithIds()
                if (restarted.state(video.fileId)?.status == DownloadStatus.DONE &&
                    currentRows.size == 1 && currentRows[0].second == 0 &&
                    currentRows[0].first != rows[0].first
                ) break
                SystemClock.sleep(100)
            }
            val replaced = rowsWithIds()
            check(replaced.size == 1 && replaced[0].second == 0 && replaced[0].first != rows[0].first) {
                "expected a new MediaStore row after album delete, got $replaced"
            }
            val savedAgain = app.contentResolver.openInputStream(replaced[0].first)?.use { it.readBytes() }
                ?: error("cannot reopen re-downloaded video")
            check(savedAgain.contentEquals(payload)) { "re-downloaded bytes differ" }
            results.putBoolean("redownloadAfterDelete", true)
            stage = "done"
        } finally {
            downloads.cancel(video.fileId)
            scope.cancel()
            bridge.close()
            cache.close()
            running.set(false)
            server.close()
            serverThread.join(3000)
            for (row in rowsWithIds()) {
                runCatching { app.contentResolver.delete(row.first, null, null) }
            }
            app.getSharedPreferences("video-downloads", android.content.Context.MODE_PRIVATE)
                .edit().remove(video.fileId).commit()
            cacheDir.deleteRecursively()
        }
    }

    private fun album() {
        stage = "group"
        check(group.isNotBlank())
        val scope = app.tatoMedia.ensureAccount() ?: error("No account")
        val dialog = source.parseDialogs(native.dialogs(config)).single {
            it.peerType != "user" && it.title.trim() == group
        }
        stage = "groupHistory"
        val history = page(dialog, 0, 100)
        val videos = history.videos.map { it.video }.sortedBy { it.message.toLong() }
        results.putInt("scanned", history.scanned)
        results.putInt("videos", videos.size)
        results.putInt("messages", videos.distinctBy { it.message }.size)
        results.putInt("thumbs", videos.count { it.thumbId.isNotBlank() })
        val chat = "${dialog.peerType}_${dialog.peerId}"
        check(dialog.account == scope && videos.all { it.account == scope && it.dialogId == dialog.dialogId })
        results.putInt("indexedBefore", app.library.activeTato(chat, scope).size)
        results.putInt("edited", videos.count { it.edited > it.sent })
        results.putInt("documentEqualsSent", videos.count { it.version * 1000 == it.sent })
        results.putInt("readVersionZero", videos.count { it.referenceVersion == 0 })
        results.putLong("sampleBudget", videos.sumOf { minOf(it.size, PERSONAL_BLOCK.toLong()) +
            minOf(it.size - (it.size / 2 / 4096) * 4096, PERSONAL_BLOCK.toLong()) })
        results.putLong("distinctFileBytes", videos.distinctBy { it.fileId }.sumOf { it.size })
        results.putLong("largestFile", videos.maxOf { it.size })
        fun pattern(key: (Video) -> Any): String {
            val keys = videos.map(key).distinct()
            return videos.joinToString(",") { (keys.indexOf(key(it)) + 1).toString() }
        }
        results.putString("documents", pattern { it.mediaId })
        results.putString("versions", pattern { it.version })
        results.putString("metadata", pattern { listOf(it.size, it.duration, it.width, it.height) })
        results.putString("times", pattern { it.sent })
        results.putString("slots", videos.joinToString(",") { it.slot.toString() })
        results.putString("resolved", videos.joinToString(",") {
            if (app.tatoMedia.source(it) != null) "yes" else "no"
        })
        check(videos.size == 8)
        stage = "overlap"
        val recent = page(dialog, 0, 5)
        val prior = page(dialog, videos[videos.size - 3].message.toLong(), 100)
        Library(":memory:").use { scratch ->
            val added = scratch.ingest(recent.videos) + scratch.ingest(prior.videos)
            val original = Browse(originalMessages = true, dialogs = setOf(dialog.dialogId))
            results.putInt("overlap", recent.videos.size + prior.videos.size - added)
            results.putInt("origins", scratch.page(original).items.size)
            results.putInt("cards", scratch.page().items.size)
            results.putInt("dialogCards", scratch.page(Browse.dialog(dialog.dialogId)).items.size)
            val candidates = scratch.candidates()
            results.putInt("candidates", candidates.size)
            check(candidates.any {
                !it.combined && it.first.mediaId == it.second.mediaId && it.first.version != it.second.version
            })
            results.putInt("replayed", scratch.ingest(history.videos))
            check(scratch.ingest(history.videos) == 0)
            check(scratch.page(original).items.size == videos.size)
        }
        stage = "scopeGuard"
        val wrong = videos.first().copy(account = "tato:" + digest("other account"))
        check(!native.resolve(config, wrong) && native.range(config, wrong, 0, 4096) == null)
        check(app.tatoMedia.source(wrong) == null && app.tatoMedia.poster(wrong) == null)
        results.putBoolean("foreignRejected", true)
        if (mode == "identity") return
        val samples = mutableMapOf<String, String>()
        var readBytes = 0L
        for ((index, video) in videos.withIndex()) {
            stage = "readSample${index + 1}"
            check(app.tatoMedia.source(video) != null)
            val amount = minOf(PERSONAL_BLOCK.toLong(), video.size).toInt()
            val start = app.tatoMedia.readBlock(video, 0, amount, ReadTicket())
            val middle = (video.size / 2 / 4096) * 4096
            val length = minOf(PERSONAL_BLOCK.toLong(), video.size - middle).toInt()
            val second = app.tatoMedia.readBlock(video, middle, length, ReadTicket())
            val hash = MessageDigest.getInstance("SHA-256")
            hash.update(start)
            val signature = hash.digest(second)
            samples[video.rowId] = android.util.Base64.encodeToString(signature, android.util.Base64.NO_WRAP)
            readBytes += start.size + second.size
            results.putLong("sampleBytes", readBytes)
            results.putInt("readable", samples.size)
        }
        results.putString("samples", pattern { samples.getValue(it.rowId) })
        stage = "thumbnails"
        results.putInt("posters", videos.count { app.tatoMedia.poster(it) != null })
        check(videos.distinctBy { it.message }.size == videos.size)
        check(samples.values.groupingBy { it }.eachCount().values.sorted() == listOf(4, 4))
        check(results.getString("samples") == "1,2,2,2,1,1,1,2")
        check(results.getInt("indexedBefore") == app.library.activeTato(chat, scope).size)
        check(results.getInt("posters") == videos.size)
        check(results.getInt("photos") == 0 && results.getInt("gifImages") == 1)
        check(results.getInt("animatedVideos") == 1 && results.getInt("animationMessages") == 2)
        check(results.getInt("replayed") == 0 && results.getInt("overlap") > 0)
    }

    private fun page(dialog: TatoDialog, offset: Long, limit: Int = 100): NativeHistory {
        val raw = native.history(config, dialog, offset, limit, false)
        val response = org.json.JSONObject(raw)
        if (mode in setOf("album", "identity") && limit == 100 && offset == 0L) {
            val videoRows = response.optJSONArray("videos")
            results.putInt("parsedVersions", (0 until (videoRows?.length() ?: 0)).count {
                !videoRows!!.getJSONObject(it).isNull("reference_version")
            })
            results.putInt("photos", response.optInt("photos", -1))
            results.putInt("gifImages", response.optInt("gif_images", -1))
            results.putInt("animatedVideos", response.optInt("animated_videos", -1))
            results.putInt("animationMessages", response.optInt("animation_messages", -1))
        }
        if (!response.optBoolean("ok")) {
            val code = response.optString("code")
            val category = when {
                code == "INCOMPLETE_PAGE" -> "incomplete_page"
                code.startsWith("FLOOD_WAIT") -> "rate_limit"
                code.startsWith("NETWORK") -> "network"
                code.startsWith("MEDIA_IO") -> "storage"
                code in setOf("DIALOG_NOT_LOADED", "SESSION_MISSING", "LOGIN_FAILED") -> code
                else -> "other"
            }
            results.putString("sourceError", category)
        }
        return source.parseHistory(raw, dialog.account)
    }

    private fun seed() {
        stage = "freshLogin"
        check(TatoLoginViewModel(app).authorized)
        val rows = source.parseDialogs(native.dialogs(config))
        results.putInt("dialogs", rows.size)
        stage = "seed"
        val library = app.library
        check(library.dialogs().isEmpty())
        for (dialog in rows.filter { it.peerType != "user" }.sortedByDescending { it.topMessage }.take(5)) {
            val first = page(dialog, 0)
            val sample = first.videos.map { it.video }.firstOrNull {
                it.size > PERSONAL_BLOCK && it.thumbId.isNotBlank() && app.tatoMedia.poster(it) != null
            } ?: continue
            check(first.nextOffset > 0)
            library.ingest(first.videos)
            library.set("sample", sample.rowId)
            library.set("dialog", dialog.key)
            library.act(listOf(sample.fileId), Action.WATCH)
            library.set("list", library.saveList("验收", include = listOf(sample.fileId)))
            ScanStore(app).save(dialog.key, ScanCursor(highWatermark = first.newestId,
                deepOffset = first.nextOffset, deepVideoMessages = first.videos.map { it.video.message }.toSet()))
            results.putInt("saved", first.videos.size)
            return
        }
        error("No sample")
    }

    private fun verifySaved() {
        stage = "savedState"
        val library = app.library
        val sample = library.item(library.setting("sample")!!)!!.video
        val key = library.setting("dialog")!!
        val cursor = ScanStore(app).get(key)!!
        check(cursor.deepOffset > 0 && sample.message in cursor.deepVideoMessages)
        check(library.page().items.isNotEmpty() && library.watched(sample.fileId))
        check(library.setting("list")!! in library.savedIn(sample.fileId))
        check(BitmapFactory.decodeFile(app.tatoMedia.poster(sample)) != null)
        results.putInt("retained", library.activeTato(sample.chat, sample.account).size)
        if (mode == "signedOut") {
            check(!TatoLoginViewModel(app).authorized && !config.exists())
            check(app.tatoMedia.source(sample) == null)
            return
        }
        val dialog = dialogs().single { it.key == key }
        if (mode == "replay") {
            stage = "replay"
            val previous = library.setting("previousOffset")!!.toLong()
            val replay = page(dialog, previous)
            check(replay.nextOffset == cursor.deepOffset && replay.videos.isNotEmpty())
            results.putInt("replayed", library.ingest(replay.videos))
            check(results.getInt("replayed") == 0)
            return
        }
        stage = "resolveOldAttachment"
        check(app.tatoMedia.source(sample) != null)
        val bytes = app.tatoMedia.readBlock(sample, 0, PERSONAL_BLOCK, ReadTicket())
        results.putInt("restoredBytes", bytes.size)
        stage = "resumeHistory"
        val next = page(dialog, cursor.deepOffset)
        check(next.scanned > 0 && next.nextOffset in 1 until cursor.deepOffset)
        results.putInt("new", library.ingest(next.videos))
        results.putInt("replayed", library.ingest(next.videos))
        check(results.getInt("replayed") == 0)
        library.set("previousOffset", cursor.deepOffset.toString())
        ScanStore(app).save(key, cursor.copy(deepOffset = next.nextOffset,
            deepVideoMessages = cursor.deepVideoMessages + next.videos.map { it.video.message }))
        stage = "repeatRequest"
        val replay = page(dialog, cursor.deepOffset)
        check(replay.nextOffset == next.nextOffset)
        results.putInt("refetched", library.ingest(replay.videos))
        check(results.getInt("refetched") == 0)
    }

    private fun history(library: Library) {
        val dialog = dialogs().first()
        stage = "first"
        val first = page(dialog, 0)
        val ids = first.videos.map { it.video.message.toLong() }.sorted()
        results.putInt("page1", ids.size)
        check(ids.size >= 2)
        stage = "overlap"
        val second = page(dialog, ids[ids.size / 2])
        val all = first.videos + second.videos
        val origins = all.map { it.video.origin }.toSet()
        val overlap = all.size - origins.size
        results.putInt("page2", second.videos.size)
        results.putInt("overlap", overlap)
        results.putInt("unique", origins.size)
        check(overlap > 0 && second.oldestId < first.oldestId)
        check(all.all { it.video.version > 0 && it.video.message.toLong() > 0 })
        library.ingest(first.videos)
        library.ingest(second.videos)
        check(library.ingest(all) == 0)
        check(library.activeTato(first.videos.first().video.chat, dialog.account).map { it.origin }.toSet() == origins)
        results.putInt("realConflicts", all.groupBy { it.video.origin }.count {
            it.value.map { item -> item.video.fileId }.distinct().size > 1
        })
        stage = "conflict"
        val video = first.videos.first().video
        Library(":memory:").use { scratch ->
            val newer = video.copy(version = video.version + 1)
            scratch.ingest(listOf(Item(newer), Item(video), Item(video.copy(slot = video.slot + 1))))
            check(scratch.activeTato(video.chat, video.account).size == 2)
            check(scratch.candidates().any { it.reason.contains("附件位置") })
            check(scratch.ingest(listOf(Item(video))) == 0)
        }
        stage = "poster"
        val poster = all.first { it.video.thumbId.isNotBlank() && app.tatoMedia.poster(it.video) != null }.video
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(app.tatoMedia.poster(poster), bounds)
        check(bounds.outWidth > 0 && bounds.outHeight > 0)
        results.putString("poster", "${bounds.outWidth}x${bounds.outHeight}")
        library.set("sample", poster.rowId)
        library.set("dialog", dialog.key)
        scans.save(dialog.key, ScanCursor(highWatermark = second.oldestId).afterUpdate(first))
        check(scans.get(dialog.key)!!.updateOffset > 0)
    }

    private fun offline(library: Library) {
        stage = "offline"
        val sample = library.item(library.setting("sample")!!)!!.video
        check(app.library.page().items.isNotEmpty())
        check(library.page().items.isNotEmpty())
        val cached = app.tatoMedia.poster(sample)
        check(cached != null && BitmapFactory.decodeFile(cached) != null)
        library.act(listOf(sample.fileId), Action.WATCH)
        val list = library.saveList("offline", include = listOf(sample.fileId))
        library.set("list", list)
        check(library.watched(sample.fileId) && list in library.savedIn(sample.fileId))
        check(scans.get(library.setting("dialog")!!)!!.updateOffset > 0)
    }

    private fun resume(library: Library) {
        val dialog = dialogs().single { it.key == library.setting("dialog") }
        stage = "resume"
        val sample = library.item(library.setting("sample")!!)!!.video
        check(library.watched(sample.fileId) && library.setting("list")!! in library.savedIn(sample.fileId))
        val saved = scans.get(dialog.key)!!
        check(saved.updateOffset > 0 && saved.pendingHigh > saved.highWatermark)
        val next = page(dialog, saved.updateOffset)
        check(next.scanned > 0 && next.oldestId <= saved.highWatermark)
        val confirmed = saved.afterUpdate(next)
        check(confirmed.highWatermark == saved.pendingHigh && confirmed.updateOffset == 0L)
        results.putInt("resumedPage", next.videos.size)
        results.putInt("newOnResume", library.ingest(next.videos))
        check(library.ingest(next.videos) == 0)
        scans.save(dialog.key, confirmed)
    }

    private fun play() {
        stage = "queue"
        val queue = app.library.page(count = 200).items.map { it.video }.filter {
            it.account.isTatoAccount && !it.unavailable && it.size > PERSONAL_BLOCK && it.thumbId.isNotBlank()
        }
        val current = queue.first { it.size > 100L * 1024 * 1024 && it.duration > 90000 }
        val upcoming = queue.filter { it.fileId != current.fileId }.distinctBy { it.fileId }.take(3)
        check(upcoming.size == 3)
        val ranges = File(root, "ranges")
        ranges.deleteRecursively()
        MediaAccess(app.library, RangeCache(ranges), { null }, app.tatoMedia::poster,
            app.tatoMedia::source, app.tatoMedia::readBlock).use { media ->
            Bridge(media.cache) { video, _, offset, amount, ticket ->
                app.tatoMedia.readBlock(video, offset, amount, ticket)
            }.use { bridge ->
                val lanes = seekLanes ?: 8
                require(lanes in setOf(8, 32, 64))
                bridge.parallelism = if (mode == "seek") lanes else app.bridge.parallelism
                results.putInt("lanes", bridge.parallelism)
                media.prioritizePlayback()
                bridge.lease(current, media.locate(current)!!.second, startupLanes = app.startupLanes(current)).use {
                    stream(it, media, upcoming)
                    results.putLong("receivedBytes", media.cache.received.get())
                    check(media.cache.received.get() < current.size)
                }
            }
        }
    }

    // Seek-bar thumbnails: a keyframe per quarter read through the same bridge the player uses.
    private fun preview() {
        stage = "preview"
        val queue = app.library.page(count = 200).items.map { it.video }.filter {
            it.account.isTatoAccount && !it.unavailable && it.size in (512L * 1024)..(64L * 1024 * 1024) && it.duration > 10000
        }
        check(queue.isNotEmpty())
        val current = queue.minBy { it.size }
        val ranges = File(root, "ranges")
        ranges.deleteRecursively()
        MediaAccess(app.library, RangeCache(ranges), { null }, app.tatoMedia::poster,
            app.tatoMedia::source, app.tatoMedia::readBlock).use { media ->
            Bridge(media.cache) { video, _, offset, amount, ticket ->
                app.tatoMedia.readBlock(video, offset, amount, ticket)
            }.use { bridge ->
                bridge.lease(current, media.locate(current)!!.second, startupLanes = app.startupLanes(current)).use { lease ->
                    val frames = ArrayList<Pair<Long, Int>>()
                    val done = java.util.concurrent.atomic.AtomicReference(java.util.concurrent.CountDownLatch(1))
                    val preview = FramePreview(app)
                    preview.durationMs = current.duration
                    preview.onFrame = { bucket, bitmap -> frames += bucket to bitmap.width; done.get().countDown() }
                    preview.open(lease.url, current.size)
                    try {
                        val start = SystemClock.elapsedRealtime()
                        for (target in listOf(current.duration / 4, current.duration / 2, current.duration * 3 / 4)) {
                            done.set(java.util.concurrent.CountDownLatch(1))
                            val requested = SystemClock.elapsedRealtime()
                            runOnMainSync { preview.request(target) }
                            check(done.get().await(30, java.util.concurrent.TimeUnit.SECONDS)) { "frame at $target ms" }
                            results.putLong("frame${frames.size}Ms", SystemClock.elapsedRealtime() - requested)
                        }
                        done.set(java.util.concurrent.CountDownLatch(1))
                        runOnMainSync { preview.request(current.duration / 4) }
                        results.putBoolean("cacheHit", done.get().await(5, java.util.concurrent.TimeUnit.SECONDS))
                        check(results.getBoolean("cacheHit")) { "cached frame" }
                        results.putLong("previewMs", SystemClock.elapsedRealtime() - start)
                        results.putInt("previewFrames", frames.size)
                        results.putInt("previewWidth", frames.first().second)
                        results.putLong("previewVideoBytes", current.size)
                    } finally {
                        results.putInt("previewFrames", frames.size)
                        runOnMainSync { preview.close() }
                    }
                }
            }
        }
    }

    private fun stream(lease: Bridge.Lease, media: MediaAccess, upcoming: List<Video>) {
        stage = "play"
        lateinit var player: ExoPlayer
        runOnMainSync {
            player = app.createPlayer()
            player.volume = 0f
            player.setMediaItem(MediaItem.fromUri(lease.url))
            player.prepare()
            player.playWhenReady = true
        }
        val start = SystemClock.elapsedRealtime()
        try {
            var position = 0L
            var buffered = 0L
            var ready = false
            var failed = false
            fun seekToMiddle() {
                stage = "seek"
                media.prioritizePlayback()
                val target = lease.video.duration / 2
                runOnMainSync { player.seekTo(target) }
                val seekStart = SystemClock.elapsedRealtime()
                while (SystemClock.elapsedRealtime() - seekStart < 30000) {
                    SystemClock.sleep(200)
                    runOnMainSync {
                        position = player.currentPosition
                        ready = player.isPlaying
                        failed = player.playerError != null
                    }
                    check(!failed)
                    if (ready && position > target + 500) break
                }
                check(ready && position > target + 500)
                results.putLong("seekPositionMs", position)
                results.putInt("currentSpans", media.cache.cachedSpans(lease.video).size)
                check(media.cache.cachedSpans(lease.video).size > 1)
                results.putLong("seekMs", SystemClock.elapsedRealtime() - seekStart)
            }
            val measureSeek = mode == "seek" && seekLanes != null
            while (SystemClock.elapsedRealtime() - start < 60000) {
                SystemClock.sleep(250)
                runOnMainSync {
                    position = player.currentPosition
                    buffered = player.bufferedPosition
                    ready = player.isPlaying
                    failed = player.playerError != null
                }
                check(!failed)
                if (measureSeek && ready && position >= 3000) break
                val plan = PlaybackBudget.next(buffered - position, ready, metered = app.metered)
                if (plan.isEmpty() && position == 0L) {
                    check(media.cache.cached(upcoming.first(), 0) == null)
                }
                media.preload(upcoming, plan)
                if (position >= 3000 && media.cache.cached(upcoming.first(), 0) != null) break
            }
            results.putLong("positionMs", position)
            results.putLong("bufferedMs", buffered)
            results.putLong("totalBytes", lease.video.size)
            results.putLong("currentBytes", lease.ticket.networkBytes)
            results.putInt("peak", lease.ticket.peakLanes)
            check(position >= 3000 && lease.ticket.networkBytes in 1 until lease.video.size)
            // Explicit lane runs exercise a user seek even when the network is too slow to preload.
            if (measureSeek) return seekToMiddle()
            stage = "preload"
            val spans = media.cache.cachedSpans(upcoming.first())
            check(spans == listOf(CachedSpan(0, PERSONAL_BLOCK.toLong())))
            check(upcoming.drop(1).all { media.cache.cachedSpans(it).isEmpty() })
            results.putLong("nextBytes", spans.single().end)
            val next = upcoming.first()
            check(app.tatoMedia.poster(next) != null)
            val address = media.locate(next)!!.second
            val cached = media.cache.readDirect(next, address, 0) { _, _, _ ->
                error("Expected cache hit")
            }
            check(cached.bytes.size == PERSONAL_BLOCK)
            results.putBoolean("reused", true)
            if (mode == "seek") {
                seekToMiddle()
                check(media.cache.cachedSpans(next) == spans)
            }
        } finally {
            runOnMainSync { player.release() }
            media.prioritizePlayback()
        }
    }
}
