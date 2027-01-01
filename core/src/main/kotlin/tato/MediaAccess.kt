package tato

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future

class MediaAccess(
    private val library: Library,
    val cache: RangeCache,
    private val bot: (String) -> TatoBot?,
    private val personalPoster: (Video) -> String? = { null },
    private val personalSource: (Video) -> String? = { null },
    private val personalReader: ((Video, Long, Int, ReadTicket) -> ByteArray)? = null,
    private val retainedSource: (Video) -> String? = { null }
) : Closeable {
    private val prefetch = Executors.newFixedThreadPool(2)
    private val urls = ConcurrentHashMap<String, Pair<Long, String>>()
    private val tasks = mutableMapOf<String, Pair<ReadTicket, Future<*>>>()
    private val activePreviews = ConcurrentHashMap.newKeySet<ReadTicket>()

    @Volatile var onPrioritizePlayback: (() -> Unit)? = null

    fun address(video: Video, poster: Boolean = false): String? {
        val item = library.item(video.rowId) ?: return null
        if (video.unavailable || item.video.unavailable) {
            if (!poster) return null
            return item.poster.takeIf { it.isNotBlank() && !it.startsWith("https:") }
                ?: personalPoster(item.video.copy(unavailable = true))
        }
        val local = if (poster) item.poster else item.url
        if (local.isNotEmpty()) return local
        if (poster) personalPoster(video)?.let { return it }
        else personalSource(video)?.let { return it }
        if (!video.account.startsWith("bot:")) return null
        val reference = if (poster) video.thumbId else video.mediaId
        if (reference.isBlank()) return null
        val accountBot = bot(video.account) ?: return null
        val key = digest(video.account, reference)
        val now = System.currentTimeMillis()
        urls[key]?.let { if (it.first > now) return it.second }
        return accountBot.file(reference).also { urls[key] = now + 300_000L to it }
    }

    fun locate(video: Video, failed: Set<String> = emptySet(), allowRetained: Boolean = false): Pair<Video, String>? {
        val alternatives = library.fileSources(video.fileId).filter { it.rowId !in failed }
        for (candidate in alternatives.sortedByDescending { it.rowId == video.rowId }) {
            val address = try {
                address(candidate)
            } catch (_: IOException) {
                continue
            }
            if (address != null) return candidate to address
        }
        // Only an explicit playback can probe a retained reference. Never
        // reactivate the message, schedule a preview or extend a partial cache.
        if (!allowRetained || !video.account.isTatoAccount) return null
        val retired = library.fileSources(video.fileId, unavailable = true)
            .filter { it.rowId !in failed }.sortedByDescending { it.rowId == video.rowId }
        for (candidate in retired.distinctBy { it.fileId }) {
            if (cache.covers(candidate)) return candidate to "cache:"
        }
        for (candidate in retired) {
            // Even identical files can have different source authorizations.
            val address = try {
                retainedSource(candidate)
            } catch (_: IOException) {
                null
            } ?: continue
            return candidate to address
        }
        return null
    }

    fun previewTicket(online: Boolean, networkBudget: Long = 2L * 1024 * 1024,
                      kind: TrafficKind = TrafficKind.PREVIEW): ReadTicket {
        val ticket = ReadTicket(if (online) networkBudget else 0, kind)
        activePreviews.add(ticket)
        return ticket
    }

    fun finishPreview(ticket: ReadTicket) {
        ticket.cancel()
        activePreviews.remove(ticket)
    }

    /** Each sample is one cache block. Only those five blocks may trigger transfers. */
    fun sample(
        video: Video, online: Boolean, onTicket: ((ReadTicket) -> Unit)? = null,
        canContinue: () -> Boolean = { true }
    ): List<Fingerprint> {
        if (!online || video.unavailable) return cache.collectFingerprints(video, SAMPLE, canContinue, null)
        val ticket = ReadTicket(5L * BLOCK, TrafficKind.SIMILARITY)
        onTicket?.invoke(ticket)
        activePreviews.add(ticket)
        try {
            val url by lazy { address(video) }
            return cache.collectFingerprints(video, SAMPLE, { !ticket.cancelled && canContinue() }) { offset ->
                val source = url ?: return@collectFingerprints null
                when {
                    source.startsWith("tato:") -> {
                        val reader = personalReader ?: return@collectFingerprints null
                        cache.readDirect(video, source, offset, ticket) { start, amount, task ->
                            reader(video, start, amount, task)
                        }
                    }
                    source.startsWith("https://") -> cache.read(video, source, offset, ticket)
                    else -> null
                }
            }
        } finally {
            finishPreview(ticket)
        }
    }

    @Synchronized
    fun preload(queue: List<Video>, plan: List<Preload>) {
        val requested = plan.mapNotNull { spec ->
            val media = queue.getOrNull(spec.distance - 1) ?: return@mapNotNull null
            if (media.account.isTatoAccount) {
                if (spec.distance != 1) return@mapNotNull null
                media.fileId to (spec.copy(byteLimit = PERSONAL_BLOCK) to media)
            } else media.fileId to (spec to media)
        }.toMap()
        for (file in tasks.keys.toList()) {
            val task = tasks.getValue(file)
            val desired = requested[file]?.first?.byteLimit?.coerceAtLeast(BLOCK)?.toLong()
            if (file !in requested || task.first.budget != desired) {
                task.first.cancel()
                task.second.cancel(true)
                tasks.remove(file)
            }
        }
        for ((file, request) in requested) {
            if (file in tasks) continue
            val (spec, video) = request
            val ticket = ReadTicket(maxOf(BLOCK, spec.byteLimit).toLong(), TrafficKind.PREFETCH)
            tasks[file] = ticket to prefetch.submit {
                try {
                    val (target, url) = locate(video) ?: return@submit
                    if (url.startsWith("tato:")) {
                        val reader = personalReader ?: return@submit
                        ticket.checkActive()
                        personalPoster(target)
                        ticket.checkActive()
                        if (target.size <= PERSONAL_BLOCK) return@submit
                        cache.readDirect(target, url, 0, ticket) { start, amount, task ->
                            reader(target, start, amount, task)
                        }
                        return@submit
                    }
                    if (!url.startsWith("https://")) return@submit
                    val bytes = if (target.duration > 0 && target.size > 0)
                        (target.size.toDouble() * spec.milliseconds / target.duration).toLong()
                    else spec.byteLimit.toLong()
                    val end = maxOf(BLOCK.toLong(), bytes).coerceAtMost(spec.byteLimit.toLong())
                    var offset = 0L
                    while (offset < end) {
                        val chunk = cache.read(target, url, offset, ticket)
                        offset = chunk.start + chunk.bytes.size
                        if (offset >= chunk.total) break
                    }
                } catch (_: IOException) {
                    // The player will retry on demand. A failed speculative read is never a playback error.
                }
            }
        }
    }

    @Synchronized
    fun prioritizePlayback() {
        onPrioritizePlayback?.invoke()
        activePreviews.forEach { finishPreview(it) }
        preload(emptyList(), emptyList())
    }

    fun forgetAddresses() {
        prioritizePlayback()
        urls.clear()
    }

    override fun close() {
        forgetAddresses()
        prefetch.shutdownNow()
        cache.close()
    }
}

data class Span(val start: Long, val end: Long?)

fun parseRange(header: String?): Span {
    if (header == null) return Span(0, null)
    val match = Regex("""bytes=(\d+)-(\d*)""").matchEntire(header.trim()) ?: throw IOException("无效范围")
    val start = match.groupValues[1].toLongOrNull() ?: throw IOException("起始位置无效")
    val end = match.groupValues[2].ifEmpty { null }?.let {
        it.toLongOrNull() ?: throw IOException("结束位置无效")
    }
    if (end != null && end < start) throw IOException("区间倒置")
    return Span(start, end)
}
