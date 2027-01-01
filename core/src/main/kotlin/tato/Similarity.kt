package tato

import java.security.MessageDigest
import kotlinx.serialization.Serializable

@Serializable
data class Fingerprint(
    val file: String, val type: String, val value: String,
    val origin: String = "", val length: Long = 0, val coverage: String = "", val observed: Long = 0
)

data class Candidate(
    val first: Video,
    val second: Video,
    val reason: String,
    val combined: Boolean,
    val kind: RelationKind = RelationKind.CONTENT,
    val sourceCount: Int = 0,
    val conflict: String = "",
    val rejected: Boolean = false,
    val algorithm: String = "",
    val recordedAt: Long = 0,
    val blocked: Boolean = false,
    val exclusion: Pair<Video, Video>? = null,
    val firstReplaced: Boolean = false,
    val secondReplaced: Boolean = false
)

private data class Evidence(val reason: String, val score: Int, val algorithm: String)

internal const val SAMPLE = "sample-v3"
internal const val LEGACY_SAMPLE = "sample-v2"
internal val sampleTypes = setOf(SAMPLE, LEGACY_SAMPLE)

private fun sampleSpans(length: Long, type: String): List<CachedSpan> {
    if (type == SAMPLE) {
        // Select block indices first so no window crosses a 256 KiB transfer boundary.
        val last = (length - 1) / BLOCK
        return (0..4).map { last * it / 4 }.distinct().map { index ->
            val start = index * BLOCK
            CachedSpan(start, start + minOf(BLOCK.toLong(), length - start))
        }
    }
    val sample = minOf(128 * 1024L, length)
    val spans = mutableListOf<CachedSpan>()
    for (index in 0..4) {
        val start = if (index == 4) length - sample else (length - sample) / 4 * index
        val previous = spans.lastOrNull()
        if (previous == null || previous.end < start) spans.add(CachedSpan(start, start + sample))
        else spans[spans.lastIndex] = CachedSpan(previous.start, start + sample)
    }
    return spans
}

private fun List<CachedSpan>.coverage() = joinToString("|") { "${it.start}+${it.end - it.start}" }

/** Cache-only entry point for playback and preview completion. */
fun RangeCache.fingerprints(video: Video, canContinue: () -> Boolean = { true }): List<Fingerprint> =
    collectFingerprints(video, LEGACY_SAMPLE, canContinue, null)

internal fun RangeCache.collectFingerprints(
    video: Video, type: String, canContinue: () -> Boolean, missingSample: ((Long) -> Chunk?)?
): List<Fingerprint> {
    val length = video.size
    if (length <= 0 || !canContinue()) return emptyList()
    val result = mutableListOf<Fingerprint>()
    var validator: String? = null
    fun block(offset: Long, fetch: ((Long) -> Chunk?)? = null): Chunk? {
        if (!canContinue()) return null
        val chunk = cached(video, offset) ?: fetch?.invoke(offset) ?: return null
        if (chunk.total != length || chunk.bytes.isEmpty()) return null
        if (length > BLOCK && chunk.validator.isBlank()) return null
        if (validator != null && validator != chunk.validator) return null
        validator = chunk.validator
        return chunk
    }
    val spans = sampleSpans(length, type)
    val partial = MessageDigest.getInstance("SHA-256")
    val covered = spans.all { span ->
        var cursor = span.start
        while (cursor < span.end) {
            val chunk = block(cursor, missingSample) ?: return@all false
            val start = (cursor - chunk.start).toInt()
            if (start !in chunk.bytes.indices) return@all false
            val count = minOf(span.end - cursor, (chunk.bytes.size - start).toLong()).toInt()
            partial.update(chunk.bytes, start, count)
            cursor += count
        }
        true
    }
    if (!covered || !canContinue()) return emptyList()
    result += Fingerprint(video.fileId, type, partial.digest().hex(), video.rowId, length, spans.coverage())
    if (type == SAMPLE) {
        // Keep poster work bounded even when playback has cached a long file.
        if (length <= 5L * BLOCK) {
            result += Fingerprint(video.fileId, "sha256", result.single().value, video.rowId, length, "0+$length")
        }
        return result
    }
    // Never walk a long cached prefix looking for the first hole, or fetch for SHA.
    if (!covers(video)) return result
    val hash = MessageDigest.getInstance("SHA-256")
    var offset = 0L
    while (offset < length) {
        val chunk = block(offset) ?: return result
        if (chunk.start != offset || chunk.bytes.size > length - offset) return result
        hash.update(chunk.bytes)
        offset += chunk.bytes.size
    }
    if (offset == length && canContinue()) {
        result += Fingerprint(video.fileId, "sha256", hash.digest().hex(), video.rowId, length, "0+$length")
    }
    return result
}

private val sha256Pattern = Regex("[0-9a-f]{64}")

/** The same log replay handles local capture, pull, receipt, upgrade and restore. */
internal fun Sql.replayFingerprints(file: String): Boolean {
    val saved = rows("SELECT id,data FROM log WHERE type='fingerprint' AND entity=? $REPLAY_ORDER", file) {
        getText(0) to format.decodeFromString<Fingerprint>(getText(1))
    }
    if (saved.isEmpty()) return false
    if (number("SELECT 1 FROM files WHERE id=?", file) == 0L) {
        awaitCatalog(file)
        return false
    }
    val bytes = number("SELECT bytes FROM files WHERE id=?", file)
    var regroup = false
    for ((type, changes) in saved.groupBy { it.second.type }) {
        val (operation, fp) = changes.last()
        var value = fp.value
        if (type == "sha256" || type in sampleTypes) {
            val sampleCoverage = if (type in sampleTypes) sampleSpans(bytes, type).coverage() else ""
            val verified = changes.all { (_, proof) ->
                val source = if (proof.origin.isEmpty()) file
                    else string("SELECT file FROM clips WHERE id=?", canonical(proof.origin))
                if (source == null) awaitCatalog(file)
                val validRange = if (type in sampleTypes) {
                    proof.origin.isNotBlank() && proof.length == bytes && proof.coverage == sampleCoverage
                } else {
                    (proof.length == 0L || proof.length == bytes) &&
                        (proof.coverage.isEmpty() || proof.coverage == "0+$bytes")
                }
                bytes > 0 && validRange && source == file && sha256Pattern.matches(proof.value) && proof.value == value
            }
            if (!verified) value = ""
            regroup = regroup || !verified || number(
                """SELECT EXISTS(SELECT 1 FROM fingerprints
                   WHERE type=? AND value=? AND file<>?)""", type, value, file
            ) != 0L || clusterOf(file) != file
        }
        exec("""INSERT OR REPLACE INTO fingerprints(file,type,value,operation,observed,origin)
            VALUES(?,?,?,?,?,?)""", file, type, value, operation, fp.observed, canonical(fp.origin))
    }
    return regroup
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

internal fun Sql.candidates(limit: Int, rejected: Boolean): List<Candidate> {
    if (limit <= 0) return emptyList()
    val evidence = linkedMapOf<FilePair, Evidence>()
    val budget = limit.coerceAtMost(1000) * 4
    fun add(a: String, b: String, reason: String, score: Int, algorithm: String) {
        if (a == b) return
        val pair = FilePair.of(a, b)
        val previous = evidence[pair]
        val proof = Evidence(reason, score, algorithm)
        evidence[pair] = when {
            previous == null -> proof
            score > previous.score -> proof.copy(reason = reason + " · " + previous.reason)
            previous.reason.contains(reason) -> previous
            else -> previous.copy(reason = previous.reason + " · " + reason)
        }
    }

    // Bound every input separately. Load video JSON only for the shortlisted rows.
    scan("""SELECT r.first,r.second,r.evidence,r.algorithm,r.blocked_by FROM relations r
        JOIN visible_files f ON f.id=r.first WHERE r.linked=? ORDER BY r.blocked_by<>'' DESC,r.first,r.second LIMIT ?""",
        !rejected, budget) {
        add(getText(0), getText(1), getText(2), if (getText(4).isNotEmpty()) 120 else 100, getText(3))
        true
    }
    if (!rejected) {
        scan("""SELECT c.file,p.file FROM clips p JOIN clips c ON c.origin=p.origin AND c.active=1
            JOIN visible_files f ON f.id=p.file WHERE p.active=0 AND p.file<>c.file
            AND (f.account='tato' OR f.account LIKE 'tato:%') LIMIT ?""", budget) {
            add(getText(0), getText(1), "同一消息和附件位置出现不同版本", 95, "origin-v1")
            true
        }
        // Adjacent index entries replace a quadratic self-join for popular references.
        fun adjacent(source: String, reason: String, score: Int, algorithm: String) {
            scan("""WITH pairs AS ($source)
                SELECT a,b FROM pairs WHERE b IS NOT NULL
                AND NOT EXISTS(SELECT 1 FROM relations WHERE first=a AND second=b AND linked=0)
                LIMIT ?""", budget) {
                add(getText(0), getText(1), reason, score, algorithm)
                true
            }
        }
        adjacent("""SELECT id a,lead(id) OVER(PARTITION BY account,media_id ORDER BY id) b
            FROM visible_files WHERE media_id<>''""", "同一来源媒体 ID，引用版本或元数据有差异", 90, "reference-v1")
        for ((type, reason) in listOf(SAMPLE to "五处字节采样一致", LEGACY_SAMPLE to "局部采样内容一致",
            "sample-v1" to "旧版采样内容一致",
            "frames-v1" to "旧版预览帧序列相同")) {
            adjacent("""SELECT p.file a,lead(p.file) OVER(PARTITION BY f.account,p.value,f.bytes ORDER BY p.file) b
                FROM fingerprints p JOIN visible_files f ON f.id=p.file
                WHERE p.type='$type' AND p.value<>''""", reason, if (type == "frames-v1") 50 else 70, type)
        }
        visualCandidates(budget) { a, b, matches, count, cropped ->
            val reason = if (cropped) "中心裁剪后关键帧相似" else "关键帧相似"
            add(a, b, "$reason $matches/$count", 60 + matches * 5, "frames-v2")
        }
        adjacent("""SELECT id a,lead(id) OVER(PARTITION BY account,bytes,duration ORDER BY id) b
            FROM visible_files WHERE bytes>0 AND duration>0""", "大小和时长相同", 20, "metadata-v1")
    }

    val representatives = mutableMapOf<String, Video>()
    val replaced = mutableSetOf<String>()
    fun video(file: String): Video? {
        representatives[file]?.let { return it }
        val selected = rows("""SELECT video,active FROM clips WHERE file=?
            ORDER BY active DESC,unavailable,sent DESC,id DESC LIMIT 1""", file) {
            if (!getBoolean(1)) replaced.add(file)
            format.decodeFromString<Video>(getText(0))
        }.firstOrNull() ?: return null
        representatives[file] = selected
        return selected
    }
    fun sha(file: String) = string("SELECT value FROM fingerprints WHERE file=? AND type='sha256'", file)
    val ordered = evidence.entries.sortedWith(compareByDescending<Map.Entry<FilePair, Evidence>> { it.value.score }
        .thenBy { it.key.first }.thenBy { it.key.second })
    val result = mutableListOf<Candidate>()
    for ((pair, proof) in ordered) {
        val first = video(pair.first) ?: continue
        val second = video(pair.second) ?: continue
        if (first.account != second.account) continue
        val relation = relation(pair)
        if (rejected != (relation?.linked == false)) continue
        val a = clusterOf(pair.first)
        val b = clusterOf(pair.second)
        if (a == b && relation == null) continue
        val sameMeta = first.size > 0 && first.size == second.size &&
            first.duration > 0 && first.duration == second.duration
        if (proof.algorithm == "metadata-v1" && !(first.fileName.isNotBlank() && first.fileName == second.fileName ||
            first.width > 0 && first.height > 0 && first.width == second.width && first.height == second.height)) continue
        val firstHash = sha(pair.first)
        val secondHash = sha(pair.second)
        val conflict = string("SELECT description FROM identity_conflicts WHERE first=? AND second=?",
            pair.first, pair.second) ?: when {
            first.mediaId.isBlank() || first.mediaId != second.mediaId -> ""
            first.size > 0 && second.size > 0 && first.size != second.size -> "同一媒体引用的文件长度不同"
            firstHash != null && secondHash != null && firstHash != secondHash -> "同一媒体引用的完整哈希不同"
            else -> ""
        }
        val suffix = if (sameMeta && proof.algorithm == "frames-v2") " · 大小、时长也一致" else ""
        val count = number("""SELECT COUNT(*) FROM files f JOIN clips c ON c.file=f.id
            WHERE f.cluster IN (?,?) AND c.active=1""", a, b).toInt()
        val exclusion = relation?.blockedBy?.takeIf { it.isNotEmpty() }?.let { operation ->
            val raw = string("SELECT data FROM log WHERE id=? AND type='link'", operation) ?: return@let null
            val event = format.decodeFromString<Event>(raw)
            val left = video(canonical(event.file)) ?: return@let null
            val right = video(canonical(event.text)) ?: return@let null
            left to right
        }
        result.add(Candidate(first, second, proof.reason + suffix, a == b,
            relation?.kind ?: RelationKind.CONTENT, count, conflict, rejected, proof.algorithm,
            relation?.recordedAt ?: 0, !relation?.blockedBy.isNullOrEmpty(), exclusion,
            first.fileId in replaced, second.fileId in replaced))
        if (result.size == limit) break
    }
    return result
}

// Compare a bounded neighbourhood per frame band. Only the complete positional
// Hamming check can promote a visual hit, and it always remains a suggestion.
private data class VisualSequence(val duration: Long, val full: Map<Int, Long>, val center: Map<Int, Long>)

private fun Sql.visualCandidates(limit: Int, match: (String, String, Int, Int, Boolean) -> Unit) {
    val buckets = linkedMapOf<Pair<Int, Long>, ArrayDeque<String>>()
    val recent = linkedMapOf<String, VisualSequence>()
    var account = ""
    var count = 0
    scan("""SELECT f.account,p.file,p.value,f.duration,coalesce(c.value,'')
        FROM fingerprints p JOIN visible_files f ON p.file=f.id
        LEFT JOIN fingerprints c ON c.file=p.file AND c.type='frames-center-v1'
        WHERE p.type='frames-v2' ORDER BY f.account,f.duration,f.id""") {
        if (account != getText(0)) {
            buckets.clear()
            recent.clear()
            account = getText(0)
        }
        val file = getText(1)
        val frames = frameSignature(getText(2))
        if (frames.size < 2) return@scan true
        val sequence = VisualSequence(getLong(3), frames, frameSignature(getText(4)))
        val nearby = mutableSetOf<String>()
        for ((index, hash) in frames.asSequence() + sequence.center.asSequence()) for (band in 0..3) {
            val key = (index * 4 + band) to ((hash ushr (band * 16)) and 65535L)
            val entries = buckets.getOrPut(key) { ArrayDeque() }
            if (entries.lastOrNull() == file) continue
            nearby.addAll(entries)
            if (entries.size >= 4) entries.removeFirst()
            entries.add(file)
            if (buckets.size > 8192) buckets.remove(buckets.keys.first())
        }
        for (other in nearby) {
            val previous = recent[other] ?: continue
            // Previews cover only the opening. A matching intro is weak evidence for a compilation.
            val shorter = minOf(sequence.duration, previous.duration)
            if (shorter > 0 && maxOf(sequence.duration, previous.duration) - shorter > maxOf(1000L, shorter / 10)) continue
            // Use one framing for the whole sequence. Two views of a single frame count once.
            fun compare(left: Map<Int, Long>, right: Map<Int, Long>, cropped: Boolean): Boolean {
                if (left.size < 2 || right.size < 2) return false
                var shared = 0
                var matches = 0
                for ((index, hash) in left) {
                    val peer = right[index] ?: continue
                    shared++
                    if (java.lang.Long.bitCount(hash xor peer) <= 12) matches++
                }
                if (matches < 2 || matches * 4 < shared * 3) return false
                match(other, file, matches, shared, cropped)
                return true
            }
            if (compare(frames, previous.full, false) || compare(frames, previous.center, true) ||
                compare(sequence.center, previous.full, true)) count++
            if (count >= limit) break
        }
        recent[file] = sequence
        if (recent.size > 1024) recent.remove(recent.keys.first())
        count < limit
    }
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
