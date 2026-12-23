package tato

import kotlin.test.*
import org.junit.Assume.assumeTrue
import java.nio.file.Files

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
                            mediaId = (if (n % 100 == 99) n - 1 else n).toString()))
                    })
                }
                println("Import ms " + (System.nanoTime() - start) / 1_000_000)
                assertEquals(100, db.dialogs().size)
                for (query in listOf(Browse(), Browse(text = "海边"), Browse(since = 1708000000000L))) {
                    val timing = (0..29).map {
                        val before = System.nanoTime()
                        val page = db.page(query)
                        assertEquals(80, page.items.size)
                        (System.nanoTime() - before) / 1_000_000
                    }.sorted()
                    println("Query " + query.text + " since " + query.since + " p50 " + timing[14] + "ms p95 " + timing[28] + "ms")
                }
                val first = db.page()
                val next = db.page(key = first.next)
                assertTrue(first.items.map { it.groupId }.intersect(next.items.map { it.groupId }.toSet()).isEmpty())
            }
        } finally { Files.deleteIfExists(path) }
    }
}
