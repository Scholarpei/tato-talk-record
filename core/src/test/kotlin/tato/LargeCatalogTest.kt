package tato

import kotlin.test.*
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.time.YearMonth
import java.time.ZoneOffset

class LargeCatalogTest {
    @Test fun manyDialogsStablePagingAndTiming() {
        assumeTrue("Optional benchmark", System.getenv("TATO_BENCH") == "1")
        val path = Files.createTempFile("large-library", ".sqlite")
        try {
            Library(path.toString()).use { db ->
                val start = System.nanoTime()
                for (group in 0 until 1000) {
                    db.ingest(List(100) { i ->
                        val n = group * 100 + i
                        Item(Video("bench", "group-$i", "资料 $i", n.toString(), 1700000000000 + n * 100000L,
                            caption = if (n % 57 == 0) "日落 海边 风景 $n" else "测试资料 $n",
                            size = 10_000_000, duration = 60_000, width = 1920, height = 1080,
                            fileName = "same.mp4",
                            mediaId = (if (n % 100 == 99) n - 1 else n).toString()))
                    })
                }
                println("Import ms " + (System.nanoTime() - start) / 1_000_000)
                fun timed(label: String, action: () -> Unit) {
                    val before = System.nanoTime()
                    action()
                    println("$label ms " + (System.nanoTime() - before) / 1_000_000)
                }
                timed("Dialogs") {
                    val dialogs = db.dialogs()
                    assertEquals(100, dialogs.size)
                    assertEquals(100000, dialogs.sumOf { it.total })
                }
                timed("Dedup dialogs") {
                    val rows = db.dedupDialogs()
                    assertEquals(100, rows.size)
                    assertEquals(100000, rows.sumOf { it.total })
                }
                timed("Dedup one dialog") {
                    val group = db.dialogs().first()
                    val row = db.dedupDialog(group.id)!!
                    assertEquals(group.total, row.total)
                    assertTrue(db.dedupPending(group.id).size <= group.total)
                }
                timed("Candidates") {
                    val candidates = db.candidates()
                    assertEquals(100, candidates.size)
                    assertTrue(candidates.all { !it.combined && it.algorithm == "metadata-v1" })
                }
                val visible = db.page().items.take(20)
                timed("Poster candidates") {
                    for (card in visible) assertEquals(4, db.sampleTargets(card.video).size)
                }
                timed("Calendar") {
                    val days = db.calendar(Browse(), YearMonth.of(2023, 12), ZoneOffset.UTC)
                    assertEquals(31, days.size)
                }
                val group = Browse.dialog(digest("bench", "group-23"))
                for (query in listOf(Browse(), group, Browse(text = "海边"), Browse(since = 1708000000000L))) {
                    val timing = (0..29).map {
                        val before = System.nanoTime()
                        val page = db.page(query)
                        assertEquals(80, page.items.size)
                        (System.nanoTime() - before) / 1_000_000
                    }.sorted()
                    println("Query " + query.text + " byDialog " + query.byDialog + " since " + query.since +
                        " p50 " + timing[14] + "ms p95 " + timing[28] + "ms")
                }
                val first = db.page()
                val next = db.page(key = first.next)
                assertTrue(first.items.map { it.groupId }.intersect(next.items.map { it.groupId }.toSet()).isEmpty())
            }
        } finally { Files.deleteIfExists(path) }
    }
}
