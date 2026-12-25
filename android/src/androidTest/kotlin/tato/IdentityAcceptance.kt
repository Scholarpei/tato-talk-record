package tato

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File

/** Only scalar counts leave the process. The optional copy stays in private
 * cache and is disposed of before the signed-in directory can be upgraded. */
internal fun verifyUpgrade(app: RecordApp, results: Bundle, inspectOnly: Boolean, stage: (String) -> Unit) {
    val directory = File(app.noBackupFilesDir, "library.sqlite")
    check(directory.isFile)
    val driver = BundledSQLiteDriver()
    fun counts(file: File): Map<String, Long> = driver.open(file.path).use { db ->
        val queries = mapOf(
            "origins" to "COUNT(*) FROM clips WHERE active=1",
            "allRows" to "COUNT(*) FROM clips",
            "watchFiles" to "COUNT(*) FROM state WHERE watched=1",
            "positions" to "COALESCE(SUM(position),0) FROM state",
            "favorites" to "COUNT(*) FROM saves",
            "lists" to "COUNT(*) FROM lists",
            "addresses" to "COUNT(*) FROM addresses",
            "checkpoints" to "COUNT(*) FROM progress",
            "actions" to "COUNT(*) FROM log WHERE type<>'scope'",
            "pending" to "COUNT(*) FROM log WHERE type<>'scope' AND seq IS NULL",
            "scope" to "COUNT(*) FROM log WHERE type='scope'",
            "signedIn" to "COUNT(*) FROM settings WHERE key='pref:tatoSource' AND value='1'"
        )
        db.prepare("PRAGMA quick_check").use { check(it.step() && it.getText(0) == "ok") }
        queries.mapValues { (_, query) ->
            db.prepare("SELECT $query").use { check(it.step()); it.getLong(0) }
        }
    }
    stage("baseline")
    driver.open(directory.path).use { raw ->
        raw.prepare("PRAGMA user_version").use { check(it.step()); results.putInt("before", it.getInt(0)) }
    }
    val before = counts(directory)
    val store = ScanStore(app)
    val oldKeys = store.keys().filter { it.matches(Regex("(chat|channel|user):[0-9]+")) }
    val oldCursors = oldKeys.associateWith(store::get)
    results.putInt("legacyCursors", oldKeys.size)
    for (key in listOf("origins", "allRows", "watchFiles", "favorites", "lists", "actions", "pending", "signedIn")) {
        results.putLong(key, before.getValue(key))
    }
    if (inspectOnly) return
    check(before["signedIn"] == 1L)
    val config = File(app.noBackupFilesDir, "tato-source")
    stage("self")
    val account = NativeTatoSource().scope(config)
    check(account == NativeTatoSource().scope(config))
    val scratch = File(app.cacheDir, "identity-upgrade")
    check(scratch.mkdirs() || scratch.isDirectory)
    val copy = File(scratch, "check.sqlite")
    stage("isolatedUpgrade")
    try {
        check(!copy.exists() || copy.delete())
        driver.open(directory.path).use { db ->
            db.prepare("VACUUM INTO ?").use { it.bindText(1, copy.path); it.step() }
        }
        repeat(2) {
            Library(copy.path).use { test ->
                test.selectTatoAccount(account, upgrade = true)
                check(test.dialogs().sumOf { it.origins }.toLong() == before["origins"])
                check(test.page().items.isNotEmpty())
            }
            check(counts(copy) - "scope" == before - "scope")
        }
        results.putInt("isolatedPasses", 2)
    } finally {
        check(scratch.deleteRecursively())
    }
    stage("upgrade")
    check(app.tatoMedia.ensureAccount() == account)
    check(TatoLoginViewModel(app).authorized)
    check(app.library.dialogs().sumOf { it.origins }.toLong() == before["origins"])
    val after = counts(directory)
    check(after - "scope" == before - "scope")
    if (results.getInt("before") < 6) {
        check(oldCursors.all { (key, value) -> store.get("$account:$key") == value })
    }
    results.putInt("scopedCursors", store.keys().count { it.startsWith("$account:") })
    results.putLong("scopeOperations", after.getValue("scope"))
    results.putBoolean("preserved", true)
    driver.open(directory.path).use { db ->
        db.prepare("PRAGMA user_version").use { check(it.step()); results.putInt("after", it.getInt(0)) }
    }
    check(results.getInt("after") == 8)
}

// Exercise normal Media3 requests, never fill holes for a hash. This explicit
// mode is restricted to the short, preflighted album and its measured budget.
internal fun Instrumentation.verifyIdentityPlayback(
    app: RecordApp, videos: List<Video>, results: Bundle, stage: (String) -> Unit
) {
    val files = videos.distinctBy { it.fileId }
    val estimate = files.sumOf { it.size }
    results.putLong("estimatedBytes", estimate)
    check(files.size == 4 && files.all { it.size in 1..1_048_576 } && estimate <= 4L * 1024 * 1024)
    val before = app.library.backlog()
    val folder = File(app.cacheDir, "identity-play-" + SystemClock.elapsedRealtime())
    try {
        Library(":memory:").use { db ->
            db.ingest(videos.map(::Item))
            check(db.page().items.size == 4)
            MediaAccess(db, RangeCache(folder), { null }, app.tatoMedia::poster,
                app.tatoMedia::source, app.tatoMedia::readBlock).use { media ->
                val proofs = playbackProofs(app, media, files, results, stage)
                val playbackBytes = media.cache.received.get()
                val full = proofs.filter { it.type == "sha256" }
                db.storeFingerprints(proofs.filterNot { it.type == "sha256" })
                results.putInt("sampleOnly", db.page().items.size)
                check(results.getInt("sampleOnly") == 2)
                check(db.page().items.all { it.sources == 4 })
                check(files.map { db.encodingOf(it.fileId) }.distinct().size == 4)
                db.storeFingerprints(full)
                val after = db.page().items
                results.putInt("after", after.size)
                val dialog = videos.first().dialogId
                results.putInt("dialogCards", db.page(Browse.dialog(dialog)).items.size)
                check(db.dialogs().single().total == after.size)
                check(db.dialogs().single().origins == 8)
                check(db.page(Browse.dialog(dialog)).items.size == after.size)
                results.putString("sources", after.map { it.sources }.sorted().joinToString(","))
                results.putLong("extraBytes", media.cache.received.get() - playbackBytes)
                check(results.getLong("extraBytes") == 0L)
                check(db.page(Browse(originalMessages = true)).items.size == 8)
                check(db.ingest(videos.map(::Item)) == 0)
                if (full.size == files.size) {
                    val keys = full.associate { it.file to it.value }
                    val classes = videos.map { keys.getValue(it.fileId) }.distinct()
                    val pattern = videos.joinToString(",") { (classes.indexOf(keys.getValue(it.fileId)) + 1).toString() }
                    results.putString("shaPattern", pattern)
                    check(after.size == classes.size)
                }
                stage("shared")
                for (card in after) {
                    val sources = db.sources(card.video.fileId)
                    check(sources.size == card.sources)
                    for (source in sources) {
                        check(app.tatoMedia.source(source) != null)
                        check(media.locate(source)?.first == source)
                    }
                    db.act(listOf(card.video.fileId), Action.WATCH)
                    db.act(listOf(card.video.fileId), Action.FAVORITE)
                    val undo = db.act(listOf(card.video.fileId), Action.DISLIKE)
                    val originals = db.page(Browse(originalMessages = true)).items.filter { it.groupId == card.groupId }
                    check(originals.all { it.watched && it.favorite && it.disliked })
                    db.undoDislike(undo)
                    db.record(Event(Action.PROGRESS, card.video.fileId, 1234, session = "test-" + card.groupId,
                        origin = card.video.rowId, position = 1500, elapsed = 1500))
                    check(sources.all { db.playhead(it.fileId).first == 1500L })
                    db.retire(listOf(card.video))
                    check(media.locate(card.video)?.first?.let { it.rowId != card.video.rowId } == true)
                    db.retire(sources)
                    check(media.locate(card.video) == null)
                    check(db.watched(card.video.fileId) && db.savedIn(card.video.fileId).isNotEmpty())
                }
                results.putInt("shared", after.size)
                results.putBoolean("fallback", true)
                check(db.page(Browse(Filter.HISTORY)).items.size == after.size)
                stage("replica")
                Library(":memory:").use { second ->
                    val records = db.pending(1000).mapIndexed { index, change -> Confirmed(index + 1L, change) }
                    for (client in listOf(second, db)) {
                        records.chunked(3).forEach { client.accept("album", it) }
                        client.accept("album", records)
                        check(client.backlog() == 0L)
                    }
                    check(second.page() == db.page())
                    check(second.page(Browse(originalMessages = true)) == db.page(Browse(originalMessages = true)))
                    check(second.relationEvidence() == db.relationEvidence())
                    results.putBoolean("converged", true)
                }
            }
        }
    } finally {
        check(folder.deleteRecursively())
    }
    check(before == app.library.backlog())
    results.putBoolean("dailyUnchanged", true)
}

private fun Instrumentation.playUntilEnd(app: RecordApp, lease: Bridge.Lease) {
    lateinit var player: ExoPlayer
    runOnMainSync {
        player = app.createPlayer()
        player.volume = 0f
        player.setMediaItem(MediaItem.fromUri(lease.url))
        player.prepare()
        player.playWhenReady = true
    }
    try {
        val deadline = SystemClock.elapsedRealtime() + lease.video.duration + 45000
        var ended = false
        var failed = false
        while (SystemClock.elapsedRealtime() < deadline && !ended) {
            SystemClock.sleep(100)
            runOnMainSync {
                ended = player.playbackState == Player.STATE_ENDED && player.currentPosition > 0
                failed = player.playerError != null
            }
            check(!failed)
        }
        check(ended)
    } finally {
        runOnMainSync { player.release() }
    }
}

/** Exactly one origin. In offline mode both transport and resolution are
 * disabled, including the 4 KiB authorization check on a retained reference. */
internal fun Instrumentation.verifyRetainedPlayback(
    app: RecordApp, video: Video, folder: File, results: Bundle, offline: Boolean, stage: (String) -> Unit
): String? {
    check(video.size in 1..1_048_576)
    results.putLong("estimatedBytes", video.size)
    stage(if (offline) "retainedOffline" else "retainedOnline")
    Library(":memory:").use { db ->
        db.ingest(listOf(Item(video)))
        val card = db.page().items.single()
        check(card.video == video && card.sources == 1)
        if (video.unavailable) check(db.fileSources(video.fileId).isEmpty())
        var probes = 0
        MediaAccess(db, RangeCache(folder), { null }, app.tatoMedia::poster,
            personalSource = { check(!offline); app.tatoMedia.source(it) },
            retainedSource = {
                check(!offline && it.rowId == video.rowId)
                probes++
                app.tatoMedia.retainedSource(it)
            }).use { media ->
            if (video.unavailable) check(media.locate(video) == null && probes == 0)
            if (offline) {
                check(media.cache.covers(video))
                check(media.address(video, poster = true) == app.tatoMedia.cachedPoster(video))
            }
            val pair = media.locate(video, allowRetained = true)
            if (!offline) results.putInt("probes", probes)
            if (pair == null) {
                check(!offline && video.unavailable)
                results.putBoolean("onlineEnded", false)
                return null
            }
            val (actual, address) = pair
            check(actual.rowId == video.rowId && (address == "cache:") == offline)
            Bridge(media.cache) { source, _, offset, amount, ticket ->
                check(!offline && video.rowId == source.rowId)
                app.tatoMedia.readBlock(source, offset, amount, ticket)
            }.use { bridge ->
                bridge.parallelism = app.bridge.parallelism
                bridge.lease(actual, address, startupLanes = app.startupLanes(actual)).use {
                    playUntilEnd(app, it)
                    if (offline) check(it.ticket.networkBytes == 0L)
                }
            }
            val bytes = media.cache.received.get()
            if (offline) check(probes == 0 && bytes == 0L)
            results.putLong(if (offline) "offlineBytes" else "onlineBytes", bytes)
            results.putBoolean(if (offline) "offlineEnded" else "onlineEnded", true)
            check(media.cache.covers(video))
            val proof = media.cache.fingerprints(video).single { it.type == "sha256" }
            check(bytes == media.cache.received.get())
            return proof.value
        }
    }
}

private fun Instrumentation.playbackProofs(
    app: RecordApp, media: MediaAccess, files: List<Video>, results: Bundle, stage: (String) -> Unit
): List<Fingerprint> {
    Bridge(media.cache) { video, _, offset, amount, ticket ->
        app.tatoMedia.readBlock(video, offset, amount, ticket)
    }.use { bridge ->
        bridge.parallelism = app.bridge.parallelism
        for ((index, file) in files.withIndex()) {
            stage("media3-" + (index + 1))
            val (source, url) = checkNotNull(media.locate(file))
            check(source.rowId == file.rowId)
            bridge.lease(source, url, startupLanes = app.startupLanes(file)).use { lease ->
                playUntilEnd(app, lease)
            }
            results.putInt("finished", index + 1)
        }
    }
    val playbackBytes = media.cache.received.get()
    results.putLong("mediaBytes", playbackBytes)
    stage("cacheProofs")
    val proofs = files.flatMap { media.cache.fingerprints(it) }
    val full = proofs.filter { it.type == "sha256" }
    results.putInt("hashes", full.size)
    results.putInt("hashClasses", full.map { it.value }.distinct().size)
    results.putInt("partial", proofs.count { it.type.startsWith("sample-") })
    check(playbackBytes == media.cache.received.get())
    return proofs
}

internal fun Instrumentation.verifyReupload(
    app: RecordApp, files: List<Video>, results: Bundle, stage: (String) -> Unit
) {
    val dir = File(app.cacheDir, "identity-compare-" + SystemClock.elapsedRealtime())
    try {
        Library(":memory:").use { db ->
            db.ingest(files.map(::Item))
            val first = files.first()
            val other = files.last()
            db.record(Event(Action.PROGRESS, first.fileId, 100, origin = first.rowId, session = "played",
                elapsed = 1500, position = 1500))
            db.act(listOf(other.fileId), Action.FAVORITE)
            MediaAccess(db, RangeCache(dir), { null }, app.tatoMedia::poster, app.tatoMedia::source,
                app.tatoMedia::readBlock).use { media ->
                results.putInt("before", db.page().items.size)
                val proofs = playbackProofs(app, media, files.distinctBy { it.fileId }, results, stage)
                val received = media.cache.received.get()
                stage("reuploadProofs")
                db.storeFingerprints(proofs.filter { it.type != "sha256" })
                results.putInt("sampleOnly", db.page().items.size)
                val full = proofs.filter { it.type == "sha256" }
                db.storeFingerprints(full)
                results.putInt("after", db.page().items.size)
                results.putLong("extraBytes", media.cache.received.get() - received)
                check(db.page(Browse(byDialog = true)).items.size == 2)
                check(db.page(Browse(originalMessages = true)).items.size == 2)
                val identical = full.size == 2 && full.first().value == full.last().value && first.size == other.size
                results.putBoolean("completeMatch", identical)
                if (identical) {
                    val card = db.page().items.single()
                    check(card.sources == 2 && card.favorite && card.position == 1500L)
                    check(db.fileSources(first.fileId).size == 2)
                    check(db.playhead(other.fileId).first == 1500L)
                    db.retire(listOf(first))
                    check(media.locate(first)?.first == other)
                    results.putBoolean("fallback", true)
                    db.relate(first.fileId, other.fileId, false)
                    check(db.page().items.size == 2 && db.playhead(other.fileId).first == 0L)
                    check(db.savedIn(first.fileId).isEmpty() && db.savedIn(other.fileId).isNotEmpty())
                    db.storeFingerprints(proofs)
                    check(db.candidates().isEmpty())
                    results.putBoolean("split", true)
                }
            }
        }
    } finally { check(dir.deleteRecursively()) }
}
