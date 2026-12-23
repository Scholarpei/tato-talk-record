package tato

import kotlin.test.*

class SimilarityTest {
    @Test fun samplingDoesNotAutoMergeButWholeFileDoes() = Library(":memory:").use { lib ->
        val a = Video("source", "A", "素材 A", "1", 5000, size = 6500000, duration = 19000)
        val b = a.copy(chat = "B", chatName = "素材 B")
        lib.ingest(listOf(Item(a), Item(b)))
        assertEquals("大小、时长一致", lib.candidates().single().reason)
        lib.storeFingerprints(listOf(a, b).map { Fingerprint(it.fileId, "sample-v1", "sample") })
        assertEquals(2, lib.page().items.size)
        assertFalse(lib.candidates().single().combined)
        lib.storeFingerprints(listOf(a, b).map { Fingerprint(it.fileId, "sha256", digest("complete")) })
        assertEquals(1, lib.page().items.size)
        assertTrue(lib.candidates().single().combined)
        lib.relate(a.fileId, b.fileId, false)
        assertEquals(2, lib.page().items.size)
        assertTrue(lib.candidates().isEmpty())
    }

    @Test fun visualComparisonExcludesBlankFrames() {
        assertNull(visualHash(IntArray(72)))
        assertNotNull(visualHash(IntArray(72) { if (it % 2 == 0) 0 else 0xffffff }))
    }
}
