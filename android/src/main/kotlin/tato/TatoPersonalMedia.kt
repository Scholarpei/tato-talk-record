package tato

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class PosterFrame(val path: String, val width: Int, val height: Int, val duration: Long)

/** Rolling wall-decoder metrics so real-device runs can read p50/p95 directly from diagnostics. */
internal class PreviewLatencyMetrics(private val window: Int = 30) {
    private val lock = Any()
    private val samples = ArrayList<Long>()
    private var completed = 0

    fun record(latencyMs: Long): String? = synchronized(lock) {
        samples.add(latencyMs)
        if (samples.size > window) samples.removeAt(0)
        completed++
        if (completed % 10 != 0) return null
        val sorted = samples.sorted()
        fun pct(p: Double) = sorted[(kotlin.math.ceil(sorted.size * p).toInt() - 1).coerceIn(0, sorted.lastIndex)]
        "n=${sorted.size} total=$completed p50=${pct(0.5)}ms p95=${pct(0.95)}ms"
    }
}

internal class PreviewFailureCache(
    private val ttlMillis: Long,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private val unavailable = ConcurrentHashMap<String, Long>()

    fun isUnavailable(key: String): Boolean {
        val expires = unavailable[key] ?: return false
        if (now() < expires) return true
        unavailable.remove(key, expires)
        return false
    }

    fun markUnavailable(key: String) {
        unavailable[key] = now() + ttlMillis
    }

    fun clear() {
        unavailable.clear()
    }
}

class TatoPersonalMedia(context: Context) {
    private val application = context.applicationContext as RecordApp
    private val native = NativeTatoSource()
    private val configDir = File(application.noBackupFilesDir, "tato-source")
    private val thumbnailDir = File(application.noBackupFilesDir, "media/thumbnails").also { it.mkdirs() }
    private val posterFrameDir = File(application.cacheDir, "tato-posters").also { it.mkdirs() }
    private val posterLocks = ConcurrentHashMap<String, Any>()
    private val previewFailures = PreviewFailureCache(60_000L)
    private val posterLatencies = PreviewLatencyMetrics()

    @Volatile private var active: String? = null

    @Synchronized
    fun ensureAccount(): String? {
        active?.let { return it }
        val library = application.library
        if (library.setting("tatoSource") != "1" || File(configDir, "authkey.bin").length() != 256L) return null
        val account = runCatching { native.scope(configDir) }.getOrElse {
            TatoDiagnostics.error("source.account", "account scope failed", it)
            throw it
        }
        val upgrade = library.setting("tatoAccount") == null && library.setting("tatoFreshLogin") != "1"
        if (upgrade) {
            // Idempotent copy first. Once SQLite publishes the binding a crash
            // cannot strand an account with an empty scan checkpoint.
            ScanStore(application).upgrade(account)
            TatoAvatarCache.upgrade(application, account)
        }
        library.selectTatoAccount(account, upgrade)
        library.bindLegacyRanges(account, application.media.cache)
        active = account
        return account
    }

    @Synchronized
    fun disconnect() {
        active = null
        previewFailures.clear()
        application.library.set("tatoSource", "0")
    }

    private fun previewKey(video: Video): String = digest(
        "preview-source-v1",
        video.account,
        video.rowId,
        video.fileId,
        video.mediaId,
        video.version.toString(),
        video.size.toString()
    )

    fun previewUnavailable(video: Video): Boolean = previewFailures.isUnavailable(previewKey(video))

    fun source(video: Video): String? {
        if (!video.account.isTatoAccount || video.mediaId.isBlank() || video.unavailable) return null
        if (ensureAccount() != video.account) return null
        return if (native.resolve(configDir, video)) "tato:${video.mediaId}" else null
    }

    internal fun speedSample(): Video? {
        val account = ensureAccount() ?: return null
        return application.library.speedTestVideos(account, 3L * 1024 * 1024)
            .firstOrNull { source(it) != null }
    }

    internal suspend fun downloadSpeed(video: Video, address: String): Double? {
        val block = 256 * 1024
        // Four playback lanes, first MiB for connection setup, then two timed MiB.
        suspend fun download(first: Int, perLane: Int) = coroutineScope {
            (0 until 4).map { lane ->
                async(Dispatchers.IO) {
                    var received = 0
                    for (part in 0 until perLane) {
                        currentCoroutineContext().ensureActive()
                        val offset = (first + lane + part * 4).toLong() * block
                        val bytes = native.range(configDir, video, offset, block, address) ?: break
                        application.library.traffic.record(TrafficKind.DOWNLOAD, bytes.size.toLong())
                        received += bytes.size
                        if (bytes.size != block) break
                    }
                    received
                }
            }.awaitAll().sum()
        }
        if (download(0, 1) != 4 * block) return null
        val start = System.nanoTime()
        val bytes = download(4, 2)
        val elapsed = System.nanoTime() - start
        TatoDiagnostics.info("routes", "address=$address bytes=$bytes elapsedMs=${elapsed / 1_000_000}")
        if (bytes != 8 * block || elapsed <= 0) return null
        return bytes * 1000.0 / elapsed
    }

    private fun thumbnailFile(video: Video): File =
        File(thumbnailDir, digest("thumbnail-v3", video.account, video.rowId, video.thumbId) + ".jpg")

    fun cachedPoster(video: Video): String? {
        if (!video.account.isTatoAccount || video.thumbId.isBlank()) return null
        if (video.account != (application.library.setting("tatoAccount") ?: "tato")) return null
        if (video.account == "tato" || application.library.hasLegacyThumbnail(video)) {
            val old = File(thumbnailDir, digest("thumbnail-v2", video.mediaId, video.version.toString()) + ".jpg")
            if (old.length() > 0) return old.path
        }
        return thumbnailFile(video).takeIf { it.length() > 0 }?.path
    }

    fun poster(video: Video): String? {
        if (!video.account.isTatoAccount || video.thumbId.isBlank()) return null
        cachedPoster(video)?.let { return it }
        val output = thumbnailFile(video)
        val name = output.name
        if (video.unavailable || ensureAccount() != video.account) return null
        synchronized(posterLocks.computeIfAbsent(name) { Any() }) {
            if (output.length() == 0L) {
                val temporary = File(thumbnailDir, name + ".part")
                val saved = runCatching {
                    if (!native.thumbnail(configDir, video, temporary).ok) return@runCatching false
                    application.library.traffic.record(TrafficKind.POSTER, temporary.length())
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(temporary.path, bounds)
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching false
                    Files.move(
                        temporary.toPath(),
                        output.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                    true
                }.getOrDefault(false)
                if (!saved) temporary.delete()
            }
        }
        return output.takeIf { it.length() > 0L }?.path
    }

    private fun posterFacts(output: File): File = File(output.parentFile, output.name + ".meta")

    private fun cachedPosterFrame(output: File, video: Video): PosterFrame? {
        if (!output.isFile || output.length() <= 0L) return null
        val facts = runCatching {
            posterFacts(output).readText().trim().split(',').map(String::toLong)
        }.getOrNull()
        if (facts != null && facts.size == 3 && facts[0] in 1L..100_000L && facts[1] in 1L..100_000L) {
            return PosterFrame(output.path, facts[0].toInt(), facts[1].toInt(), facts[2].coerceAtLeast(0))
        }
        if (video.width > 0 && video.height > 0) {
            return PosterFrame(output.path, video.width, video.height, video.duration)
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(output.path, bounds)
        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            return PosterFrame(output.path, bounds.outWidth, bounds.outHeight, video.duration)
        }
        return null
    }

    private fun savePosterFacts(output: File, width: Int, height: Int, duration: Long) {
        runCatching { posterFacts(output).writeText("$width,$height,${duration.coerceAtLeast(0)}") }
            .onFailure { TatoDiagnostics.error("preview", "poster metadata save failed file=${output.name.take(8)}", it) }
    }

    fun cachedHighQualityPoster(video: Video): PosterFrame? {
        val output = File(posterFrameDir, digest("poster-frame-v1", video.account, video.rowId, video.fileId) + ".jpg")
        return cachedPosterFrame(output, video)
    }

    suspend fun highQualityPoster(video: Video, priority: Boolean = false): PosterFrame? {
        if (!video.account.isTatoAccount || video.unavailable) return null
        cachedHighQualityPoster(video)?.let { return it }
        val requestedAt = android.os.SystemClock.elapsedRealtime()
        return application.previewQueue.submit(
            key = "hq:" + video.rowId,
            rowId = video.rowId,
            priority = if (priority) 0 else POSTER_PRIORITY
        ) { token ->
            withContext(Dispatchers.IO) { extractHighQualityPoster(video, token, requestedAt) }
        }
    }

    private suspend fun extractHighQualityPoster(
        video: Video,
        token: PreviewCancelToken,
        requestedAt: Long
    ): PosterFrame? {
        token.throwIfCancelled()
        cachedHighQualityPoster(video)?.let { return it }
        val network = application.library.setting("network") ?: "wifi"
        val online = network == "all" || (network == "wifi" && !application.metered)
        val local = application.media.cache.covers(video)
        if (!online && !local) {
            TatoDiagnostics.info("preview", "high-quality poster skip file=${video.fileId.take(8)} network=$network")
            return null
        }
        if (!local && previewUnavailable(video)) {
            TatoDiagnostics.info("preview", "high-quality poster skip file=${video.fileId.take(8)} source=missing")
            return null
        }
        val located = application.media.locate(video)
        if (located == null) {
            TatoDiagnostics.info("preview", "high-quality poster skip file=${video.fileId.take(8)} no source")
            return null
        }
        val output = File(posterFrameDir, digest("poster-frame-v1", video.account, video.rowId, video.fileId) + ".jpg")
        cachedHighQualityPoster(video)?.let { return it }
        val started = android.os.SystemClock.elapsedRealtime()
        val ticket = application.media.previewTicket(online, POSTER_NETWORK_BUDGET, TrafficKind.POSTER)
        val retriever = MediaMetadataRetriever()
        val leaseRef = AtomicReference<Bridge.Lease?>(null)
        val rangeRef = AtomicReference<RangeDataSource?>(null)
        token.onCancel {
            ticket.cancel()
            rangeRef.get()?.close()
            leaseRef.get()?.close()
        }
        val temporary = File(posterFrameDir, output.name + ".part-" + System.nanoTime())
        try {
            posterFrameDir.mkdirs()
            token.throwIfCancelled()
            ticket.checkActive()
            val (source, url) = located
            if (url.startsWith("content:")) {
                retriever.setDataSource(application, android.net.Uri.parse(url))
            } else {
                val lease = application.bridge.lease(source, url, ticket, sequential = false)
                leaseRef.set(lease)
                val sourceData = RangeDataSource(lease.url, source.size, reserveHeadroom = BLOCK.toLong())
                sourceData.budgetAllowsPrefetch = { ticket.budgetRemaining() >= BLOCK.toLong() + BLOCK }
                rangeRef.set(sourceData)
                token.throwIfCancelled()
                sourceData.ensureLength()
                token.throwIfCancelled()
                retriever.setDataSource(sourceData)
            }
            token.throwIfCancelled()
            val rawWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull()?.takeIf { it > 0 } ?: video.width
            val rawHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull()?.takeIf { it > 0 } ?: video.height
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            val dimensions = orientedDimensions(rawWidth, rawHeight, rotation)
            val sourceWidth = dimensions.first
            val sourceHeight = dimensions.second
            val sourceDuration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.coerceAtLeast(0) ?: video.duration
            if (sourceWidth <= 0 || sourceHeight <= 0) return null
            val scale = minOf(1280f / sourceWidth, 1280f / sourceHeight, 1f)
            val width = (sourceWidth * scale).toInt().coerceAtLeast(1)
            val height = (sourceHeight * scale).toInt().coerceAtLeast(1)
            token.throwIfCancelled()
            val bitmap = retriever.frame(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, width, height)
                ?: retriever.frame(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST, width, height)
                ?: return null
            try {
                token.throwIfCancelled()
                temporary.outputStream().buffered().use {
                    check(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it))
                }
                Files.move(temporary.toPath(), output.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE)
                savePosterFacts(output, sourceWidth, sourceHeight, sourceDuration)
                val stats = rangeRef.get()?.stats()
                val summary = posterLatencies.record(android.os.SystemClock.elapsedRealtime() - requestedAt)
                TatoDiagnostics.info(
                    "preview",
                    "high-quality poster ready file=${video.fileId.take(8)} " +
                        "size=${sourceWidth}x$sourceHeight duration=${sourceDuration}ms " +
                        "elapsed=${android.os.SystemClock.elapsedRealtime() - started}ms " +
                        "visibleMs=${android.os.SystemClock.elapsedRealtime() - requestedAt}ms " +
                        "blocks=${stats?.blocksFetched ?: 0} " +
                        "netBytes=${ticket.networkBytes} " +
                        "peakFetch=${stats?.peakInflight ?: 0} " +
                        "fetchMs=${stats?.lastFetchMs ?: 0}/${stats?.maxFetchMs ?: 0}" +
                        (summary?.let { " | window $it" } ?: "")
                )
                return PosterFrame(output.path, sourceWidth, sourceHeight, sourceDuration)
            } finally {
                bitmap.recycle()
            }
        } catch (cancelled: CancellationException) {
            if (token.cancelled || ticket.cancelled) return null
            throw cancelled
        } catch (failure: Exception) {
            if (token.cancelled || ticket.cancelled) {
                TatoDiagnostics.info(
                    "preview",
                    "high-quality poster cancelled file=${video.fileId.take(8)} " +
                        "elapsed=${android.os.SystemClock.elapsedRealtime() - started}ms " +
                        "blocks=${rangeRef.get()?.stats()?.blocksFetched ?: 0}"
                )
            } else {
                TatoDiagnostics.error(
                    "preview",
                    "high-quality poster failed file=${video.fileId.take(8)} " +
                        "elapsed=${android.os.SystemClock.elapsedRealtime() - started}ms",
                    failure
                )
            }
            return null
        } finally {
            rangeRef.get()?.close()
            leaseRef.get()?.close()
            retriever.release()
            temporary.delete()
            application.media.finishPreview(ticket)
        }
    }

    private companion object {
        // 16 blocks of budget prevents false 502s from lookahead while typical covers read 3-5.
        const val POSTER_NETWORK_BUDGET = 4L * 1024 * 1024
    }

    fun retainedSource(video: Video): String? {
        if (!video.unavailable || video.mediaId.isBlank() || video.account != ensureAccount()) return null
        if (!native.probe(configDir, video).ok) return null
        return "tato:${video.mediaId}"
    }

    fun confirmedMissing(video: Video, witness: Video? = null): Boolean {
        if (!video.account.isTatoAccount || video.mediaId.isBlank() || ensureAccount() != video.account) return false
        return runCatching {
            when (native.messageStatus(configDir, video)) {
                "missing" -> true
                // Some chats return an empty vector on withdrawal. Only trust
                // that observation after a successful same-dialog control lookup.
                "empty" -> witness != null && witness.dialogId == video.dialogId &&
                    witness.message != video.message && !witness.unavailable &&
                    native.messageStatus(configDir, witness) == "present"
                else -> false
            }
        }.getOrDefault(false)
    }

    fun readBlock(video: Video, offset: Long, amount: Int, ticket: ReadTicket): ByteArray {
        ticket.checkActive()
        if (ensureAccount() != video.account) throw IOException("当前账号无法读取该来源")
        if (video.size <= 0 || offset < 0 || offset >= video.size || amount <= 0) {
            throw IOException("视频范围无效")
        }
        val output = ByteArray(amount)
        var filled = 0
        while (filled < amount) {
            ticket.checkActive()
            val next = offset + filled
            val missing = minOf(amount - filled, PERSONAL_BLOCK)
            val bytes = runCatching {
                native.range(configDir, video, next, missing)
            }.getOrNull() ?: run {
                val probe = runCatching { native.probe(configDir, video) }
                    .getOrNull()
                if (probe?.code == "NOT_FOUND") previewFailures.markUnavailable(previewKey(video))
                TatoDiagnostics.error(
                    "preview",
                    "Tato range failed file=${video.fileId.take(8)} offset=$next length=$missing " +
                        "probe=${probe?.code ?: "UNKNOWN"}"
                )
                throw MediaRangeFailure(probe?.code ?: "UNKNOWN", "Tato 视频范围读取失败（${probe?.code ?: "UNKNOWN"}）")
            }
            if (bytes.isEmpty() || bytes.size > missing) throw IOException("Tato 返回了无效的视频范围")
            bytes.copyInto(output, filled)
            filled += bytes.size
        }
        return output
    }
}

class MediaRangeFailure(val probeCode: String, message: String) : java.io.IOException(message)
