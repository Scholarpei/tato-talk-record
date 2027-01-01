package tato

import kotlin.test.*

class SimilarityTest {
    @Test fun samplesRequireExactCoverageAndCannotBridgeConflictingFiles() = Library(":memory:").use { db ->
        val a = Video("test", "a", "A", "1", 1, size = BLOCK * 9L)
        val b = a.copy(message = "2")
        val c = a.copy(message = "3")
        val foreign = a.copy(account = "other")
        val short = a.copy(message = "4")
        val wrongOrigin = a.copy(message = "5")
        val files = listOf(a, b, c, foreign, short, wrongOrigin)
        db.ingest(files.map(::Item))
        val coverage = (0..8 step 2).joinToString("|") { "${it * BLOCK}+$BLOCK" }
        fun proof(v: Video) = Fingerprint(v.fileId, SAMPLE, digest("same"), v.rowId, v.size, coverage)
        db.storeFingerprints(listOf(proof(a), proof(b), proof(c), proof(foreign),
            proof(short).copy(coverage = coverage.substringBeforeLast('|')), proof(wrongOrigin).copy(origin = a.rowId)))
        assertEquals(4, db.page().items.size)
        assertEquals(3, db.sources(a.fileId).size)
        val records = db.pending().sortedBy { it.type == "catalog" }.mapIndexed { i, change ->
            Confirmed(i + 1L, change.copy(device = change.type))
        }
        Library(":memory:").use { other ->
            records.forEach { other.accept("test", listOf(it)) }
            other.accept("test", records)
            assertEquals(db.relationEvidence(), other.relationEvidence())
        }
        db.storeFingerprints(listOf(Fingerprint(a.fileId, "sha256", digest("a")),
            Fingerprint(b.fileId, "sha256", digest("b"))))
        assertEquals(files.size, db.page().items.size)
        assertTrue(db.identityConflicts().any { it.description.contains("哈希冲突") })
    }

    @Test fun metadataAloneIsNotEvidenceButContentHashesAre() = Library(":memory:").use { lib ->
        val a = Video("source", "A", "素材 A", "1", 5000, size = 6500000, duration = 19000)
        val b = a.copy(chat = "B", chatName = "素材 B")
        lib.ingest(listOf(Item(a), Item(b)))
        assertTrue(lib.candidates().isEmpty())
        lib.storeFingerprints(listOf(a, b).map { Fingerprint(it.fileId, "sample-v1", "sample") })
        assertEquals(2, lib.page().items.size)
        assertContains(lib.candidates().single().reason, "采样")
        assertFalse(lib.candidates().single().combined)
        lib.storeFingerprints(listOf(a, b).map { Fingerprint(it.fileId, "sha256", digest("complete")) })
        assertEquals(1, lib.page().items.size)
        assertTrue(lib.candidates().single().combined)
        lib.relate(a.fileId, b.fileId, false)
        assertEquals(2, lib.page().items.size)
        assertTrue(lib.candidates().isEmpty())
    }

    @Test fun visualSequenceUsesTolerantHammingDistanceAndCorroboration() = Library(":memory:").use { lib ->
        val a = Video("source", "A", "素材 A", "1", 5000, size = 6500000, duration = 19000)
        val b = a.copy(chat = "B", chatName = "素材 B")
        lib.ingest(listOf(Item(a), Item(b)))
        lib.storeFingerprints(
            listOf(
                Fingerprint(a.fileId, "frames-v2", "2:00000000000000ff|6:ffffffffffffff00|10:1234567890abcdef"),
                Fingerprint(b.fileId, "frames-v2", "2:00000000000000f3|6:ffffffffffffff01|10:1234567890abcded")
            )
        )
        val match = lib.candidates().single()
        assertFalse(match.combined)
        assertContains(match.reason, "关键帧相似 3/3")
        assertContains(match.reason, "大小、时长也一致")
    }

    @Test fun centerCropIsSymmetricAndDoesNotMergeOrMatchLongerCompilations() {
        for (delta in listOf(-200L, 200L)) Library(":memory:").use { db ->
            val base = Video("source", "A", "A", "1", 5000, size = 10000, duration = 19000)
            val crop = base.copy(message = "2", size = 9000, duration = base.duration + delta)
            val collection = base.copy(message = "3", size = 22000, duration = 41000)
            val mixed = base.copy(message = "4", size = 11000)
            db.ingest(listOf(base, crop, collection, mixed).map { Item(it) })
            val full = "0:000000000000aaaa|2:ffffffffffff5555"
            val center = "0:ffffffffffff5555|2:000000000000aaaa"
            db.storeFingerprints(listOf(
                Fingerprint(base.fileId, "frames-v2", full),
                Fingerprint(base.fileId, "frames-center-v1", center),
                Fingerprint(crop.fileId, "frames-v2", center),
                Fingerprint(collection.fileId, "frames-v2", full),
                Fingerprint(mixed.fileId, "frames-v2", "0:000000000000aaaa|2:000000000000aaaa")
            ))
            val candidate = db.candidates().single()
            assertEquals(setOf(base.fileId, crop.fileId), setOf(candidate.first.fileId, candidate.second.fileId))
            assertContains(candidate.reason, "中心裁剪")
            assertFalse(candidate.combined)
        }
    }

    @Test fun visualComparisonExcludesBlankFrames() {
        assertNull(visualHash(IntArray(72)))
        assertNotNull(visualHash(IntArray(72) { if (it % 2 == 0) 0 else 0xffffff }))
    }
}
