package tato

import java.nio.file.Files
import kotlin.test.*

class LibraryTest {
    private val x = Video("export:user", "group:A", "原群", "101", 300, caption = "海岸 100%", mediaId = "X")
    private val transfer = x.copy(message = "102", sent = 200, caption = "转发")
    private val forward = x.copy(chat = "group:B", chatName = "新群", message = "202", sent = 100, caption = "风景")
    private val y = forward.copy(message = "101", sent = 100, mediaId = "Y", caption = "海的女儿")
    private val items = listOf(x, transfer, forward, y).map { Item(it, "https://source.invalid/private?local=1") }

    @Test fun tatoAttachmentConflictsSurviveBothPageOrders() {
        val old = x.copy(account = "tato", version = 1)
        val next = old.copy(mediaId = "replacement", version = 2)
        for (order in listOf(listOf(old, next), listOf(next, old))) {
            Library(":memory:").use { lib ->
                val page = order.map { Item(it) }
                lib.ingest(page)
                assertEquals(0, lib.ingest(page.reversed()))
                assertEquals(next, lib.activeTato(old.chat).single())
                val candidate = lib.candidates().single()
                assertEquals(setOf(old, next), setOf(candidate.first, candidate.second))
                assertFalse(candidate.combined)
                lib.relate(old.fileId, next.fileId, false)
                assertTrue(lib.candidates().isEmpty())
                lib.ingest(listOf(Item(old.copy(slot = 1))))
                assertEquals(2, lib.activeTato(old.chat).size)
            }
        }
    }

    @Test fun deduplicatedWallAndOriginalGroup() = Library(":memory:").use { lib ->
        assertEquals(4, lib.ingest(items))
        assertEquals(0, lib.ingest(items))
        assertEquals(2, lib.page().items.size)
        val card = lib.page().items.first()
        assertEquals(3, card.sources)
        assertTrue(card.playable)
        assertEquals(x, card.video)
        assertEquals(2, lib.page(Browse(dialogs = setOf(x.dialogId), originalMessages = true)).items.size)
        val undo = lib.act(listOf(x.fileId), Action.DISLIKE)
        assertEquals(y, lib.page(Browse(Filter.FRESH)).items.single().video)
        assertEquals(listOf(0, 1), lib.dialogs().map { it.fresh })
        assertEquals(listOf(300L, 100L), lib.dialogs().map { it.latest })
        assertEquals(forward, lib.page(Browse(text = "景")).items.single().video)
        assertEquals(x, lib.page(Browse(text = "海 100%")).items.single().video)
        assertTrue(lib.pending().none { it.data.contains("private?") })
        lib.undoDislike(undo)
        assertEquals(2, lib.page(Browse(Filter.FRESH)).items.size)
    }

    @Test fun editingAndRemovalRetainHistory() = Library(":memory:").use { lib ->
        lib.ingest(items.take(1))
        lib.act(listOf(x.fileId), Action.WATCH)
        lib.ingest(listOf(Item(x.copy(edited = 301, caption = "更新"))))
        assertTrue(lib.page().items.single().watched)
        lib.ingest(listOf(Item(x.copy(edited = 302, unavailable = true))))
        assertEquals(0, lib.ingest(items.take(1)))
        assertFalse(lib.page().items.single().playable)
        lib.ingest(listOf(Item(x.copy(edited = 303, mediaId = "replacement"))))
        assertFalse(lib.page().items.single().watched)
        assertEquals(x.fileId, lib.page(Browse(Filter.HISTORY)).items.single().video.fileId)
        lib.ingest(listOf(Item(forward)))
        assertEquals(1, lib.page(Browse(Filter.SEEN)).items.size)
    }

    @Test fun hasShaReflectsStoredProof() = Library(":memory:").use { lib ->
        val a = Video("source", "A", "素材 A", "1", 5000, size = 6500000, duration = 19000)
        lib.ingest(listOf(Item(a)))
        assertFalse(lib.hasSha(a.fileId))
        lib.storeFingerprints(listOf(Fingerprint(a.fileId, "sha256", digest("complete"))))
        assertTrue(lib.hasSha(a.fileId))
    }

    @Test fun stableBoundaryAndOriginalRows() = Library(":memory:").use { lib ->
        lib.ingest(items)
        for (oldest in listOf(false, true)) {
            val query = Browse(originalMessages = true, oldest = oldest)
            var cursor: PageKey? = null
            val seen = mutableSetOf<String>()
            do {
                val result = lib.page(query, cursor, 1)
                assertTrue(seen.add(result.items.single().video.rowId))
                cursor = result.next
            } while (cursor != null)
            assertEquals(4, seen.size)
        }
        assertEquals(2, lib.page(Browse(until = 200L)).items.size)
        assertEquals(1, lib.page(Browse(since = 200L)).items.size)
    }

    @Test fun savedAnchorIncludesTheExactRowEvenInTimestampTies() = Library(":memory:").use { lib ->
        lib.ingest((1..125).map { Item(x.copy(message = it.toString(), mediaId = it.toString())) })
        for (oldest in listOf(true, false)) {
            val query = Browse(oldest = oldest)
            val row = lib.page(query, count = 125).items[103]
            lib.rememberView(query, PageKey(row.video.sent, row.video.rowId))
            val marker = lib.savedAnchor(lib.lastView())!!
            assertEquals(row, lib.page(query, marker.inclusiveBoundary(oldest)).items.first())
        }
    }

    @Test fun sessionsAccumulateAcrossRestartAndReset() {
        val path = Files.createTempFile("tato", ".sqlite")
        try {
            Library(path.toString()).use { lib ->
                lib.ingest(items)
                lib.record(progress("one", 2000))
                assertFalse(lib.page().items.first().watched)
            }
            Library(path.toString()).use { lib ->
                lib.record(progress("two", 3000))
                assertTrue(lib.page().items.first().watched)
                lib.act(listOf(x.fileId), Action.RESET)
                lib.record(progress("late", 60000))
                assertFalse(lib.page().items.first().watched)
                assertEquals(0, lib.page().items.first().position)
                assertTrue(lib.page(Browse(Filter.HISTORY)).items.isNotEmpty())
            }
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test fun sameFileDifferentSourceAndReversibleMerge() = Library(":memory:").use { lib ->
        lib.ingest(items)
        lib.act(listOf(x.fileId), Action.FAVORITE)
        lib.relate(x.fileId, y.fileId, true)
        assertEquals(1, lib.page().items.size)
        assertTrue(lib.page().items.single().favorite)
        lib.act(listOf(y.fileId), Action.LATER)
        lib.relate(x.fileId, y.fileId, false)
        assertEquals(2, lib.page(Browse(Filter.LATER)).items.size)
        assertEquals(x.fileId, lib.page(Browse(Filter.FAVORITE)).items.single().video.fileId)
    }

    @Test fun monthlyCountsHonorLocalMidnightAndGroupDuplicates() = Library(":memory:").use { db ->
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        val day = java.time.LocalDate.of(2026, 12, 20)
        val midnight = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val month = java.time.YearMonth.from(day)
        db.ingest(listOf(x.copy(sent = midnight - 1), transfer.copy(sent = midnight),
            forward.copy(sent = midnight), y.copy(sent = midnight + 1)).map { Item(it) })
        db.act(listOf(x.fileId), Action.WATCH)
        val days = db.calendar(Browse(), month, zone)
        assertEquals(DayCount(1,0), days[19])
        assertEquals(DayCount(2,1), days[20])
        assertEquals(DayCount(3,1), db.calendar(Browse(originalMessages = true), month, zone)[20])
    }

    private fun progress(session: String, ms: Long) =
        Event(Action.PROGRESS, x.fileId, 100, session = session, position = ms, elapsed = ms, threshold = 5000)

    @Test fun twoOfflineDevicesConvergeAndIgnoreLateCheckpoints() {
        Library(":memory:").use { a ->
            Library(":memory:").use { b ->
                a.ingest(items)
                a.act(listOf(x.fileId), Action.WATCH)
                val records = a.pending().mapIndexed { i, op -> Confirmed(i + 1L, op) }
                b.accept("first", records)
                a.accept("first", records)
                assertEquals(0, a.backlog())
                assertFalse(b.page().items.first().playable)
                b.record(progress("offline", 50000))
                a.act(listOf(x.fileId), Action.RESET)
                a.act(listOf(y.fileId), Action.FAVORITE)
                val tail = (a.pending() + b.pending()).mapIndexed { i, op -> Confirmed(3L + i, op) }
                assertFails { a.accept("first", tail.drop(1)) }
                assertEquals(2, a.cursor())
                for (lib in listOf(a, b)) {
                    lib.accept("first", tail)
                    lib.accept("first", tail)
                    assertEquals(0, lib.backlog())
                    assertFalse(lib.page().items.first().watched)
                    assertTrue(lib.page().items.last().favorite)
                    assertFails { lib.accept("old", tail) }
                }
            }
        }
    }

    @Test fun quarantinedRecordDoesNotStallSync() = Library(":memory:").use { lib ->
        lib.ingest(listOf(Item(x)))
        lib.act(listOf(x.fileId), Action.WATCH)
        val baseline = lib.pending().mapIndexed { index, operation -> Confirmed(index + 1L, operation) }
        lib.accept("server", baseline)
        val cursor = lib.cursor()
        lib.act(listOf(x.fileId), Action.DISLIKE)
        val later = lib.pending().single()
        lib.accept(
            "server", listOf(Confirmed(cursor + 2, later)),
            listOf(SkippedRecord(cursor + 1, "poison", "user", "AEADBadTagException")),
            through = cursor + 2
        )
        assertEquals(cursor + 2, lib.cursor())
        assertEquals(0, lib.backlog())
        assertEquals("poison", lib.quarantined().single().id)
    }

    @Test fun addressUpdateKeepsKnownValues() = Library(":memory:").use { lib ->
        lib.ingest(listOf(Item(x, "https://example.com/a.mp4", "")))
        lib.ingest(listOf(Item(x, "", "https://example.com/p.jpg")))
        val item = lib.item(x.rowId)!!
        assertEquals("https://example.com/a.mp4", item.url)
        assertEquals("https://example.com/p.jpg", item.poster)
    }

    @Test fun observedDimensionsSurviveRestartAndStaleCatalogPages() {
        val path = Files.createTempFile("tato-observed", ".sqlite")
        val old = Video(
            "tato:scope", "channel_1", "群", "42", 1_000,
            width = 0, height = 0, duration = 0, size = 66_270_622,
            mediaId = "tato-doc-42", thumbId = "tato-doc-42"
        )
        try {
            val fileId = old.fileId
            Library(path.toString()).use { lib ->
                lib.ingest(listOf(Item(old)))
                val baseline = lib.pending().size
                val observed = lib.observeMedia(old, 1920, 1080, 510_676)!!
                assertEquals(1920, observed.width)
                assertEquals(1080, observed.height)
                assertEquals(0L, observed.duration)
                assertEquals(fileId, observed.fileId)
                assertEquals(baseline, lib.pending().size)
                assertEquals(0, lib.ingest(listOf(Item(old))))
                assertEquals(1920, lib.item(old.rowId)!!.video.width)
            }
            Library(path.toString()).use { lib ->
                val restored = lib.item(old.rowId)!!.video
                assertEquals(1920, restored.width)
                assertEquals(1080, restored.height)
                assertEquals(fileId, restored.fileId)
            }
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test fun observedDurationIsRetainedOnlyWhenFileIdentityIsStable() {
        val local = Video("share", "device", "本机", "abc", 1_000, size = 9_000, duration = 0)
        Library(":memory:").use { lib ->
            lib.ingest(listOf(Item(local)))
            val observed = lib.observeMedia(local, 1280, 720, 12_345)!!
            assertEquals(12_345, observed.duration)
            assertEquals(local.fileId, observed.fileId)
            assertEquals(12_345, lib.item(local.rowId)!!.video.duration)
        }
    }

    @Test fun decoderOrientationSwapsQuarterTurns() {
        assertEquals(1920 to 1080, orientedDimensions(1080, 1920, 90))
        assertEquals(1920 to 1080, orientedDimensions(1080, 1920, 270))
        assertEquals(1080 to 1920, orientedDimensions(1080, 1920, 180))
        assertEquals(0 to 0, orientedDimensions(0, 1920, 90))
    }
}
