package tato

import kotlin.test.*

class SimilarityTest {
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

    @Test fun visualComparisonExcludesBlankFrames() {
        assertNull(visualHash(IntArray(72)))
        assertNotNull(visualHash(IntArray(72) { if (it % 2 == 0) 0 else 0xffffff }))
    }
}
