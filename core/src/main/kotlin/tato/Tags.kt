package tato

fun parseTags(text: String): Set<String> = text.split(',', '，').mapNotNullTo(linkedSetOf()) {
    it.trim().takeIf(String::isNotEmpty)
}

fun String.replaceTag(old: String, next: String?): String {
    if (isEmpty()) return this
    val tags = parseTags(this)
    if (old !in tags) return this
    return tags.mapNotNull { if (it == old) next else it }.joinToString(",")
}

private fun Sql.tagKey() = "tag_names:" + setting("visible_tato").orEmpty()

// Empty labels created in the manager are local presets. Content assignments use TAGS events.
private fun Sql.presets() = parseTags(setting(tagKey()).orEmpty())

fun Library.tagCounts(): Map<String, Int> = synchronized(this) {
    val counts = db.presets().associateWithTo(mutableMapOf()) { 0 }
    db.scan("""SELECT tags FROM shared s WHERE tags<>'' AND
               EXISTS(SELECT 1 FROM visible_files f WHERE f.cluster=s.cluster)""") {
        for (tag in parseTags(getText(0))) counts[tag] = (counts[tag] ?: 0) + 1
        true
    }
    counts.toSortedMap()
}

/** Create (old == null), rename, or remove (name == null) in the visible library. */
fun Library.manageTag(old: String?, name: String?): Int = synchronized(this) {
    db.transaction {
        val next = name?.trim()
        require(next == null || (next.isNotEmpty() && next.none { it == ',' || it == '，' || it.isISOControl() })) {
            "请填写单个标签名，不能包含逗号或换行"
        }
        val counts = tagCounts()
        require(old != null || next != null)
        require(old == null || old in counts) { "标签已移除，请刷新" }
        require(next == null || next !in counts) { "已有同名标签" }
        val names = db.presets().toMutableSet()
        if (old != null) {
            names.remove(old)
            val changes = mutableMapOf<String, String>()
            db.scan("""SELECT s.file,s.tags FROM state s JOIN visible_files f ON f.id=s.file
                       WHERE s.tags<>''""") {
                val original = getText(1)
                val edited = original.replaceTag(old, next)
                if (edited != original) changes[getText(0)] = edited
                true
            }
            writeTags(changes, emptyMap())
            val saved = lastView()
            if (saved.tag.trim() == old) {
                val updated = saved.copy(tag = next.orEmpty())
                rememberView(updated, if (next == null) savedAnchor(updated) else savedAnchor(saved))
            }
        }
        if (next != null) names.add(next)
        db.save(db.tagKey(), names.joinToString(","))
        if (old == null) 0 else counts.getValue(old)
    }
}

/** Resolve current clusters under the same lock as the read-modify-write. */
fun Library.changeTags(origins: Map<String, String>, text: String, add: Boolean): Map<String, String> = synchronized(this) {
    db.transaction {
        val edits = parseTags(text)
        require(edits.isNotEmpty()) { "请填写标签" }
        val groups = origins.keys.mapTo(linkedSetOf()) { file ->
            requireNotNull(db.string("SELECT cluster FROM visible_files WHERE id=?", db.canonical(file))) {
                "视频已不可用，请刷新"
            }
        }
        val changes = mutableMapOf<String, String>()
        val result = groups.associateWith { group ->
            val merged = linkedSetOf<String>()
            for (member in db.members(group)) {
                val original = parseTags(db.string("SELECT tags FROM state WHERE file=?", member).orEmpty())
                val edited = if (add) original + edits else original - edits
                if (original != edited) changes[member] = edited.joinToString(",")
                merged.addAll(edited)
            }
            merged.joinToString(",")
        }
        writeTags(changes, origins)
        result
    }
}
