package tato

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import okhttp3.Call
import okhttp3.EventListener

enum class TrafficKind { PLAYBACK, PREFETCH, POSTER, PREVIEW, SIMILARITY, SYNC, DOWNLOAD }

/** Network payloads for this process. Local bridge traffic and cache hits are excluded. */
class TrafficMeter {
    val cacheHits = AtomicLong()
    private val bytes = AtomicLongArray(TrafficKind.entries.size)

    fun record(kind: TrafficKind, count: Long) {
        if (count > 0) bytes.addAndGet(kind.ordinal, count)
    }

    fun snapshot() = TrafficKind.entries.associateWith { bytes.get(it.ordinal) }

    // OkHttp reports the encoded body size, including each actual retry, before gzip decoding.
    fun listener(kind: TrafficKind) = object : EventListener() {
        override fun responseBodyEnd(call: Call, byteCount: Long) = record(kind, byteCount)

        override fun requestBodyEnd(call: Call, byteCount: Long) {
            if (kind == TrafficKind.SYNC) record(kind, byteCount)
        }
    }
}
