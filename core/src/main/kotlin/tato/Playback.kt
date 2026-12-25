package tato

import kotlin.math.min

/** One instance per foreground play. Previews never create a watch session. */
class WatchSession(
    val video: Video,
    val epoch: String,
    private val threshold: Long = 5000,
    val id: String = newId()
) {
    private var lastTick: Long? = null
    private var lastPosition = 0L
    private var lastPlaying = false
    private var lastSpeed = 1f
    private var finished = false
    private var started = false
    private var knownDuration = video.duration

    var elapsed = 0L
        private set

    init { require(threshold > 0) }

    fun sample(
        clockMs: Long,
        positionMs: Long,
        isPlaying: Boolean,
        durationMs: Long = 0,
        speed: Float = 1f,
        discontinuity: Boolean = false
    ) {
        if (finished) return
        if (durationMs > 0) knownDuration = durationMs
        val wall = clockMs - (lastTick ?: clockMs)
        val moved = positionMs - lastPosition
        // Ignore seek jumps, missing ticks after sleep, and frozen video time.
        if (!discontinuity && lastPlaying && wall in 1..2000 && moved > 0 &&
            moved <= wall * lastSpeed + 180
        ) {
            elapsed += min(wall, (moved / lastSpeed).toLong())
        }
        lastPosition = positionMs.coerceAtLeast(0)
        lastPlaying = isPlaying
        lastSpeed = speed.coerceIn(0.1f, 10f)
        lastTick = clockMs
        if (isPlaying) started = true
    }

    private val target: Long get() =
        if (knownDuration in 1 until threshold) (knownDuration * 4 + 4) / 5 else threshold
    val reached: Boolean get() = elapsed >= target

    fun checkpoint(end: Boolean = false, now: Long = System.currentTimeMillis()): Event? {
        if (!started || finished) return null
        if (end) finished = true
        return Event(
            Action.PROGRESS, video.fileId, now, epoch, reached,
            session = id, position = lastPosition, elapsed = elapsed, completed = end,
            origin = video.rowId, threshold = target
        )
    }
}

data class Preload(val distance: Int, val milliseconds: Long, val byteLimit: Int)

object PlaybackBudget {
    private const val MIB = 1024 * 1024

    fun next(
        bufferedMs: Long,
        ready: Boolean,
        seeking: Boolean = false,
        currentComplete: Boolean = false,
        metered: Boolean = false
    ): List<Preload> {
        if (!ready || seeking || (!currentComplete && bufferedMs < 3000)) return emptyList()
        val buffer = if (currentComplete) Long.MAX_VALUE else bufferedMs
        if (metered) return listOf(Preload(1, 1000, 512 * 1024))
        return buildList {
            when {
                buffer < 8000 -> add(Preload(1, 0, 128 * 1024))
                buffer < 20000 -> add(Preload(1, 3000, 2 * MIB))
                else -> {
                    add(Preload(1, 5000, 3 * MIB))
                    add(Preload(2, 2000, MIB))
                    if (buffer >= 40000) add(Preload(3, 0, 128 * 1024))
                }
            }
        }
    }

    fun previews(
        cardsByDistance: List<String>,
        mode: ViewMode,
        rolling: Boolean,
        active: Boolean,
        constrained: Boolean = false
    ): List<String> {
        if (rolling || !active) return emptyList()
        val distinct = cardsByDistance.distinct()
        return when {
            mode == ViewMode.OFF -> emptyList()
            constrained -> distinct.take(1)
            mode == ViewMode.SMART -> distinct.take(3)
            else -> distinct
        }
    }
}

fun durationText(ms: Long): String {
    if (ms <= 0) return "—"
    val seconds = ms / 1000
    return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
    else "%d:%02d".format(seconds / 60, seconds % 60)
}
