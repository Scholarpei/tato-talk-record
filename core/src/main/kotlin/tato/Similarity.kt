package tato

import java.security.MessageDigest
import kotlinx.serialization.Serializable

@Serializable
data class Fingerprint(val file: String, val type: String, val value: String)

data class Candidate(val first: Video, val second: Video, val reason: String, val combined: Boolean)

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
    val sql = """
        WITH one AS (
            SELECT f.id AS file,f.cluster,MAX(c.id) AS row FROM files f
            JOIN clips c ON c.file=f.id AND c.active=1 GROUP BY f.id
        ), matches AS (
            SELECT a.file AS x,b.file AS y,'大小、时长一致' AS reason,1 AS score FROM clips a
              JOIN clips b ON a.size=b.size AND a.duration=b.duration AND a.file<b.file AND b.active=1
              WHERE a.active=1 AND a.size>0 AND a.duration>0 LIMIT 500
        ), all_pairs AS (
            SELECT * FROM matches
            UNION ALL
            SELECT a.file,b.file,CASE a.type WHEN 'sha256' THEN '完整文件相同'
              WHEN 'sample-v1' THEN '局部指纹相同' ELSE '预览画面相似' END,
              CASE a.type WHEN 'sha256' THEN 4 WHEN 'sample-v1' THEN 3 ELSE 2 END
              FROM fingerprints a JOIN fingerprints b
              ON a.type=b.type AND a.value=b.value AND a.file<b.file
            UNION ALL
            SELECT first,second,evidence,5 FROM relations WHERE linked=1
        )
        SELECT a.video,b.video,p.reason,l.cluster=r.cluster,MAX(p.score) FROM all_pairs p
        JOIN one l ON l.file=p.x JOIN one r ON r.file=p.y
        JOIN clips a ON a.id=l.row JOIN clips b ON b.id=r.row
        WHERE NOT EXISTS (SELECT 1 FROM relations n WHERE n.first=p.x AND n.second=p.y AND n.linked=0)
        GROUP BY p.x,p.y ORDER BY 5 DESC,p.x,p.y LIMIT ?
    """
    return rows(sql, limit) {
        Candidate(format.decodeFromString(getText(0)), format.decodeFromString(getText(1)), getText(2), getBoolean(3))
    }
}
