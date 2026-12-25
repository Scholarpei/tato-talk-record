package tato

import kotlinx.serialization.decodeFromString

internal data class FilePair(val first: String, val second: String) {
    companion object {
        fun of(a: String, b: String) = if (a < b) FilePair(a, b) else FilePair(b, a)
    }
}

internal fun Sql.relations(pair: FilePair? = null): List<RelationEvidence> {
    val where = if (pair == null) "" else "WHERE r.first=? AND r.second=?"
    val args = if (pair == null) emptyArray() else arrayOf(pair.first, pair.second)
    return rows("""SELECT r.first,r.second,r.linked,r.evidence,r.kind,r.operation,r.recorded_at,
        r.algorithm,f.account,r.blocked_by FROM relations r JOIN visible_files f ON f.id=r.first
        $where ORDER BY r.first,r.second""", *args) {
        RelationEvidence(getText(0), getText(1), getBoolean(2), getText(3),
            RelationKind.valueOf(getText(4).uppercase()), getText(5), getLong(6), getText(7), getText(8), getText(9))
    }
}

internal fun Sql.relation(pair: FilePair) = relations(pair).firstOrNull()

// A different replica can publish a decision or checkpoint before this
// replica sees the catalog page it refers to. Keep the dependency on disk.
internal fun Sql.awaitCatalog(file: String) = save("await-catalog:$file", file)

private data class Decision(
    val operation: String,
    val device: String,
    val known: Long,
    val seq: Long?,
    val event: Event
)

private data class Link(
    val kind: RelationKind,
    val linked: Boolean,
    val reason: String,
    val operation: String,
    val time: Long,
    val algorithm: String
)

private fun Sql.conflict(pair: FilePair, reason: String, operation: String, blockedBy: String = "") {
    exec("INSERT OR REPLACE INTO identity_conflicts VALUES(?,?,?,?,?,?)",
        digest(pair.first, pair.second, reason), pair.first, pair.second, reason, operation, blockedBy)
}

// Compare causal frontiers, not wall clocks. Concurrent rejection takes priority
// until a user has seen both changes and explicitly resolves the disagreement.
private fun Sql.manualLinks(): MutableMap<FilePair, Link> {
    val frontier = mutableMapOf<FilePair, MutableList<Decision>>()
    val changes = rows("SELECT id,device,known,seq,data FROM log WHERE type='link' $REPLAY_ORDER") {
        Decision(getText(0), getText(1), getLong(2), if (isNull(3)) null else getLong(3),
            format.decodeFromString(getText(4)))
    }
    for (change in changes) {
        val event = change.event
        // Version 1 emitted a synthetic MERGE on the device that saw the second
        // digest. Rebuild such edges from the two proofs, just like new clients.
        if (event.action == Action.MERGE && event.algorithm.isEmpty() && event.origin == "完整文件相同") continue
        val pair = FilePair.of(canonical(event.file), canonical(event.text))
        if (pair.first == pair.second) continue
        val active = frontier.getOrPut(pair) { mutableListOf() }
        active.removeAll { it.device == change.device || (it.seq != null && it.seq <= change.known) }
        active.add(change)
    }
    val result = mutableMapOf<FilePair, Link>()
    for ((pair, changesForPair) in frontier) {
        val rejected = changesForPair.filter { it.event.action == Action.SEPARATE }.minByOrNull { it.operation }
        val accepted = changesForPair.filter { it.event.action == Action.MERGE }.minByOrNull { it.operation }
        val selected = rejected ?: accepted ?: continue
        val firstAccount = string("SELECT account FROM files WHERE id=?", pair.first)
        val secondAccount = string("SELECT account FROM files WHERE id=?", pair.second)
        if (firstAccount == null) awaitCatalog(pair.first)
        if (secondAccount == null) awaitCatalog(pair.second)
        if (firstAccount == null || firstAccount != secondAccount) continue
        if (rejected != null && accepted != null) {
            conflict(pair, "两台设备分别选择了合并和拆分，暂时分开。请核对两条出处。", accepted.operation, rejected.operation)
        }
        val event = selected.event
        // An explicit file confirmation clears a previous veto but still
        // requires the proofs in addMatchingFiles on every replay.
        if (rejected == null && event.relation == RelationKind.FILE) continue
        result[pair] = Link(RelationKind.CONTENT, rejected == null, event.origin, selected.operation,
            event.time, event.algorithm.ifEmpty { "manual-v1" })
    }
    return result
}

private data class Proof(val file: String, val account: String, val bytes: Long, val value: String,
                         val operation: String, val time: Long)

private fun Sql.addMatchingFiles(links: MutableMap<FilePair, Link>, type: String) {
    // One star per proof group. A run of n reuploads requires n-1 edges.
    var anchor: Proof? = null
    scan(
        """SELECT p.file,f.account,f.bytes,p.value,p.operation,p.observed
           FROM fingerprints p JOIN files f ON f.id=p.file
           WHERE p.type=? AND f.bytes>0 AND length(p.value)=64
             AND p.value NOT GLOB '*[^0-9a-f]*'
             AND EXISTS(SELECT 1 FROM fingerprints peer
                        WHERE peer.type=p.type AND peer.value=p.value AND peer.file<>p.file)
           ORDER BY f.account,f.bytes,p.value,p.file""", type
    ) {
        val proof = Proof(getText(0), getText(1), getLong(2), getText(3), getText(4), getLong(5))
        val first = anchor
        if (first == null || first.account != proof.account || first.bytes != proof.bytes || first.value != proof.value) {
            anchor = proof
        } else {
            val pair = FilePair(first.file, proof.file)
            val time = maxOf(first.time, proof.time)
            if (type in sampleTypes) {
                links.putIfAbsent(pair, Link(RelationKind.CONTENT, true, "文件长度和五处字节采样一致",
                    proof.operation, time, type))
            } else if (links[pair]?.linked != false) {
                links[pair] = Link(RelationKind.FILE, true, "完整文件长度和 SHA-256 一致",
                    proof.operation, time, type)
            }
        }
        true
    }
}

// Check whole sample components: an unhashed copy can otherwise bridge two
// different full hashes, including via a mixture of v2 and v3 matches.
private fun Sql.removeConflictingSamples(links: MutableMap<FilePair, Link>) {
    val pairs = links.filterValues { it.algorithm in sampleTypes }.keys
    if (pairs.isEmpty()) return
    val nodes = pairs.flatMapTo(mutableSetOf()) { listOf(it.first, it.second) }
    val groups = Components(nodes, emptyMap())
    pairs.forEach(groups::join)
    val blocked = mutableSetOf<String>()
    val known = mutableMapOf<Pair<String, String>, Pair<String, String>>()
    for (file in nodes.sorted()) {
        val group = groups.key(file)
        if (group in blocked) continue
        scan("""SELECT type,value,operation FROM fingerprints
            WHERE file=? AND type IN ('sha256',?,?) ORDER BY type DESC""", file, SAMPLE, LEGACY_SAMPLE) {
            val type = getText(0)
            val value = getText(1)
            val other = known.putIfAbsent(group to type, file to value)
            if (value.isEmpty() || (other != null && value != other.second)) {
                val reason = if (type == "sha256") "完整哈希冲突" else "不同采样结果冲突"
                conflict(FilePair.of(other?.first ?: file, file), "$reason，已暂停这组自动归并。", getText(2))
                blocked.add(group)
            }
            group !in blocked
        }
    }
    for (pair in pairs) if (groups.key(pair.first) in blocked) links.remove(pair)
}

/** Union by size. Check only exclusions incident to the smaller component. */
private class Components(nodes: Set<String>, links: Map<FilePair, Link>) {
    private class Group(val members: MutableSet<String>, var key: String)
    private val groups = nodes.associateWith { Group(mutableSetOf(it), it) }.toMutableMap()
    private val denied = mutableMapOf<String, MutableMap<String, String>>()

    init {
        for ((pair, link) in links) if (!link.linked) {
            denied.getOrPut(pair.first) { mutableMapOf() }[pair.second] = link.operation
            denied.getOrPut(pair.second) { mutableMapOf() }[pair.first] = link.operation
        }
    }

    fun key(file: String): String = groups.getValue(file).key

    fun join(pair: FilePair): String {
        val a = groups.getValue(pair.first)
        val b = groups.getValue(pair.second)
        if (a === b) return ""
        val small = if (a.members.size <= b.members.size) a else b
        val large = if (small === a) b else a
        for (file in small.members) {
            for ((other, operation) in denied[file].orEmpty()) {
                if (other in large.members) return operation
            }
        }
        large.key = minOf(small.key, large.key)
        for (file in small.members) {
            large.members.add(file)
            groups[file] = large
        }
        return ""
    }
}

internal fun Sql.refreshRelations() {
    val nodes = rows("SELECT first FROM relations UNION SELECT second FROM relations") { getText(0) }.toMutableSet()
    exec("DELETE FROM relations")
    exec("DELETE FROM identity_conflicts")
    val links = manualLinks()
    addMatchingFiles(links, "sha256")
    addMatchingFiles(links, SAMPLE)
    addMatchingFiles(links, LEGACY_SAMPLE)
    removeConflictingSamples(links)
    for (pair in links.keys) {
        nodes.add(pair.first)
        nodes.add(pair.second)
    }
    // Resolve byte identities first, then content. Both passes respect the same
    // exclusions and use stable keys independent of import and page order.
    val groups = Components(nodes, links)
    val sorted = links.entries.sortedWith(compareBy({ it.value.algorithm in sampleTypes }, { it.key.first }, { it.key.second }))
    fun apply(kind: RelationKind) {
        for ((pair, link) in sorted) {
            if (link.kind != kind) continue
            val blocker = if (link.linked) groups.join(pair) else ""
            if (blocker.isNotEmpty()) {
                conflict(pair, "合并这两组会把已标记为不同的视频放在一起。请先核对排除关系。", link.operation, blocker)
            }
            exec("""INSERT INTO relations(first,second,linked,evidence,kind,operation,recorded_at,algorithm,blocked_by)
                VALUES(?,?,?,?,?,?,?,?,?)""", pair.first, pair.second, link.linked, link.reason,
                link.kind.name.lowercase(), link.operation, link.time, link.algorithm, blocker)
        }
    }
    apply(RelationKind.FILE)
    val encodings = nodes.associateWith(groups::key)
    apply(RelationKind.CONTENT)
    for (file in nodes) {
        exec("DELETE FROM shared WHERE cluster=?", file)
        exec("UPDATE files SET cluster=?,encoding=? WHERE id=?", groups.key(file), encodings.getValue(file), file)
    }
    encodings.values.toSet().forEach(::refreshPlayhead)
    nodes.mapTo(mutableSetOf(), groups::key).forEach(::refreshCluster)
    for ((file, operation) in rows(
        "SELECT file,operation FROM fingerprints WHERE type='sha256' AND value=''"
    ) { getText(0) to getText(1) }) {
        conflict(FilePair(file, file), "同一文件引用出现互斥的完整哈希，已暂停自动归并。", operation)
    }
}
