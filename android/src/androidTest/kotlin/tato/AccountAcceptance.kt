package tato

import android.app.Activity
import android.app.Instrumentation
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import java.io.File

/** Explicit device-only runs. Report counts, never dialog contents, identifiers or native errors. */
class AccountAcceptance : Instrumentation() {
    private lateinit var mode: String
    private val app get() = targetContext.applicationContext as RecordApp
    private val root get() = File(app.cacheDir, "account-acceptance")
    private val source by lazy { TatoSourceViewModel(app) }
    private val native = NativeTatoSource()
    private val config get() = File(app.noBackupFilesDir, "tato-source")
    private val scans by lazy { ScanStore(app, "account-acceptance") }
    private val results = Bundle()
    private var stage = "start"

    override fun onCreate(arguments: Bundle?) {
        mode = arguments?.getString("mode").orEmpty()
        start()
    }

    override fun onStart() {
        try {
            val online = app.getSystemService(ConnectivityManager::class.java).activeNetwork != null
            results.putBoolean("online", online)
            if (mode == "cleanup") {
                check(root.deleteRecursively())
                app.deleteSharedPreferences("account-acceptance")
            } else {
                check(mode in listOf("history", "offline", "resume", "play", "seek"))
                check(online == (mode != "offline"))
                root.mkdirs()
                Library(File(root, "test.sqlite").path).use { library ->
                    when (mode) {
                        "history" -> history(library)
                        "offline" -> offline(library)
                        "resume" -> resume(library)
                        "play", "seek" -> play()
                    }
                }
            }
            results.putString("passed", mode)
            finish(Activity.RESULT_OK, results)
        } catch (failure: Throwable) {
            results.putString("failed", stage)
            results.putString("type", failure.javaClass.simpleName)
            results.putInt("line", failure.stackTrace.firstOrNull {
                it.className.startsWith("tato.AccountAcceptance")
            }?.lineNumber ?: 0)
            finish(Activity.RESULT_CANCELED, results)
        }
    }

    private fun dialogs(): List<TatoDialog> {
        stage = "login"
        check(TatoLoginViewModel(app).authorized)
        stage = "dialogs"
        val rows = source.parseDialogs(native.dialogs(config))
        results.putInt("dialogs", rows.size)
        val indexed = app.library.dialogs().associate { it.id to it.total }
        results.putInt("indexed", indexed.values.sum())
        return rows.filter { it.dialogId in indexed }.sortedByDescending { indexed[it.dialogId] }
    }

    private fun page(dialog: TatoDialog, offset: Long) =
        source.parseHistory(native.history(config, dialog, offset, 100))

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
        check(library.activeTato(first.videos.first().video.chat).map { it.origin }.toSet() == origins)
        results.putInt("realConflicts", all.groupBy { it.video.origin }.count {
            it.value.map { item -> item.video.fileId }.distinct().size > 1
        })
        stage = "conflict"
        val video = first.videos.first().video
        Library(":memory:").use { scratch ->
            val newer = video.copy(version = video.version + 1)
            scratch.ingest(listOf(Item(newer), Item(video), Item(video.copy(slot = video.slot + 1))))
            check(scratch.activeTato(video.chat).size == 2)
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
            it.account == "tato" && !it.unavailable && it.size > PERSONAL_BLOCK && it.thumbId.isNotBlank()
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
                bridge.parallelism = if (mode == "seek") 8 else app.bridge.parallelism
                media.prioritizePlayback()
                bridge.lease(current, media.locate(current)!!.second, startupLanes = app.startupLanes(current)).use {
                    stream(it, media, upcoming)
                    results.putLong("receivedBytes", media.cache.received.get())
                    check(media.cache.received.get() < current.size)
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
            while (SystemClock.elapsedRealtime() - start < 60000) {
                SystemClock.sleep(250)
                runOnMainSync {
                    position = player.currentPosition
                    buffered = player.bufferedPosition
                    ready = player.isPlaying
                    failed = player.playerError != null
                }
                check(!failed)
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
                check(media.cache.cachedSpans(next) == spans)
            }
        } finally {
            runOnMainSync { player.release() }
            media.prioritizePlayback()
        }
    }
}
