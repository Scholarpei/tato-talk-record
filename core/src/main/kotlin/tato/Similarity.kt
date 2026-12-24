package tato

import java.security.MessageDigest
import kotlinx.serialization.Serializable

@Serializable
data class Fingerprint(val file: String, val type: String, val value: String)

data class Candidate(val first: Video, val second: Video, val reason: String, val combined: Boolean)
private data class PairKey(val first: String, val second: String)
private data class Evidence(val reason: String, val score: Int)
private data class StoredRelation(
    val first: String,
    val second: String,
    val linked: Boolean,
    val reason: String
)

/** Reuse existing cache only. A gap or mixed version can never yield a full digest. */
fun RangeCache.fingerprints(video: Video): List<Fingerprint> {
    if (video.size <= 0) return emptyList()
    val length = video.size
    val result = mutableListOf<Fingerprint>()
    val partial = MessageDigest.getInstance("SHA-256")
    val sample = minOf(128 * 1024L, length)
    val positions = (0..4).map { (length - sample) / 4 * it }.distinct()
    val covered = positions.all { position ->
        var cursor = position
        while (cursor < position + sample) {
            val chunk = cached(video, cursor) ?: return@all false
            if (chunk.total != length) return@all false
            val start = (cursor - chunk.start).toInt()
            val count = minOf(position + sample - cursor, (chunk.bytes.size - start).toLong()).toInt()
            if (count <= 0) return@all false
            partial.update(chunk.bytes, start, count)
            cursor += count
        }
        true
    }
    if (covered) result.add(Fingerprint(video.fileId, "sample-v1", partial.digest().hex()))
    val hash = MessageDigest.getInstance("SHA-256")
    var offset = 0L
    while (offset < length) {
        val chunk = cached(video, offset) ?: return result
        if (chunk.total != length || chunk.start != offset || chunk.bytes.isEmpty()) return result
        hash.update(chunk.bytes)
        offset += chunk.bytes.size
    }
    if (offset == length) result.add(Fingerprint(video.fileId, "sha256", hash.digest().hex()))
    return result
}

/** Adjacent luma differences for a 9 by 8 image. Near-uniform frames carry little evidence. */
fun visualHash(pixels: IntArray): String? {
    require(pixels.size == 72)
    fun luma(pixel: Int) = ((pixel shr 16 and 255) * 299 + (pixel shr 8 and 255) * 587 + (pixel and 255) * 114) / 1000
    val levels = pixels.map(::luma)
    if (levels.max() - levels.min() < 18) return null
    var bits = 0L
    for (row in 0 until 8) for (column in 0 until 8) {
        val index = row * 9 + column
        bits = bits shl 1
        if (levels[index] > levels[index + 1]) bits = bits or 1L
    }
    return bits.toULong().toString(16).padStart(16, '0')
}

internal fun Sql.candidates(limit: Int): List<Candidate> {
    val videos = linkedMapOf<String, Video>()
    val clusters = mutableMapOf<String, String>()
    for (video in rows(
        """SELECT f.id,f.cluster,c.video FROM files f
           JOIN clips c ON c.file=f.id AND c.active=1 ORDER BY c.edited,c.id"""
    ) {
        Triple(getText(0), getText(1), format.decodeFromString<Video>(getText(2)))
    }) {
        videos[video.first] = video.third
        clusters[video.first] = video.second
    }

    val evidence = linkedMapOf<PairKey, Evidence>()
    fun add(first: String, second: String, reason: String, score: Int) {
        if (first == second) return
        val key = if (first < second) PairKey(first, second) else PairKey(second, first)
        val previous = evidence[key]
        evidence[key] = when {
            previous == null -> Evidence(reason, score)
            score > previous.score -> Evidence(reason, score)
            previous.reason.contains(reason) -> previous
            else -> Evidence(previous.reason + " / " + reason, previous.score)
        }
    }

    val suppressed = mutableSetOf<PairKey>()
    for (relation in rows(
        "SELECT first,second,linked,evidence FROM relations ORDER BY first,second"
    ) {
        StoredRelation(getText(0), getText(1), getBoolean(2), getText(3))
    }) {
        val key = PairKey(relation.first, relation.second)
        if (relation.linked) {
            add(key.first, key.second, relation.reason, 100)
        } else {
            suppressed.add(key)
        }
    }

    val fingerprints = mutableMapOf<String, MutableMap<String, String>>()
    for ((file, type, value) in rows("SELECT file,type,value FROM fingerprints") {
        Triple(getText(0), getText(1), getText(2))
    }) {
        fingerprints.getOrPut(file) { mutableMapOf() }[type] = value
    }

    fun matching(type: String, reason: String, score: Int) {
        val groups = fingerprints.entries.mapNotNull { (file, values) ->
            values[type]?.let { file to it }
        }.groupBy({ it.second }, { it.first })
        for (files in groups.values) {
            for (left in files.indices) for (right in left + 1 until files.size) {
                add(files[left], files[right], reason, score)
            }
        }
    }
    matching("sha256", "完整文件哈希相同", 100)
    matching("sample-v1", "5 段采样内容哈希相同", 70)
    matching("frames-v1", "旧版预览帧序列完全相同", 50)

    // A provider-scoped document ID survives a changed presentation size or
    // version. It remains reviewable because providers may reuse references.
    val providerIds = videos.entries.groupBy { (_, video) ->
        if (video.mediaId.isBlank()) "" else video.account + "\u0000" + video.mediaId
    }
    for ((identity, files) in providerIds) {
        if (identity.isEmpty()) continue
        for (left in files.indices) for (right in left + 1 until files.size) {
            add(files[left].key, files[right].key, "同一来源媒体 ID 一致", 90)
        }
    }

    val visual = videos.entries.mapNotNull { (file, video) ->
        fingerprints[file]?.get("frames-v2")?.let { value ->
            val signature = frameSignature(value)
            if (signature.size >= 2) Pair(file, signature) else null
        }
    }
    for (left in visual.indices) for (right in left + 1 until visual.size) {
        val first = visual[left]
        val second = visual[right]
        val shared = first.second.keys.intersect(second.second.keys)
        if (shared.size < 2) continue
        val matches = shared.count { index ->
            java.lang.Long.bitCount(first.second.getValue(index) xor second.second.getValue(index)) <= 12
        }
        if (matches < 2 || matches * 4 < shared.size * 3) continue
        val a = videos.getValue(first.first)
        val b = videos.getValue(second.first)
        val corroboration = a.size > 0 && a.size == b.size &&
            a.duration > 0 && a.duration == b.duration
        val suffix = if (corroboration) "；大小、时长也一致" else ""
        add(first.first, second.first, "关键帧相似 $matches/${shared.size}$suffix", 60 + matches * 5)
    }

    // Show the original attachment even if it no longer has an active wall card.
    for ((current, previous, cluster) in rows(
        """SELECT c.file,p.video,f.cluster FROM clips p
           JOIN clips c ON c.origin=p.origin AND c.active=1
           JOIN files f ON f.id=p.file
           WHERE p.active=0 AND p.file<>c.file AND json_extract(p.video,'$.account')='tato'"""
    ) { Triple(getText(0), format.decodeFromString<Video>(getText(1)), getText(2)) }) {
        videos.putIfAbsent(previous.fileId, previous)
        clusters[previous.fileId] = cluster
        add(current, previous.fileId, "同一消息和附件位置出现不同版本", 95)
    }

    return evidence.entries
        .filter { it.key !in suppressed }
        .mapNotNull { (key, proof) ->
            val first = videos[key.first] ?: return@mapNotNull null
            val second = videos[key.second] ?: return@mapNotNull null
            Triple(
                Candidate(
                    first,
                    second,
                    proof.reason,
                    clusters[key.first] == clusters[key.second]
                ),
                proof.score,
                key
            )
        }
        .sortedWith(compareByDescending<Triple<Candidate, Int, PairKey>> { it.second }
            .thenBy { it.first.first.rowId }.thenBy { it.first.second.rowId })
        .take(limit.coerceAtLeast(0))
        .map { it.first }
}

private fun frameSignature(value: String): Map<Int, Long> = buildMap {
    for (entry in value.split('|')) {
        val separator = entry.indexOf(':')
        if (separator <= 0) continue
        val index = entry.substring(0, separator).toIntOrNull() ?: continue
        val hash = runCatching {
            java.lang.Long.parseUnsignedLong(entry.substring(separator + 1), 16)
        }.getOrNull() ?: continue
        put(index, hash)
    }
}
