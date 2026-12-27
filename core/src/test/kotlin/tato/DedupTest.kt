package tato

import kotlin.test.*

class DedupTest {
    private fun video(
        chat: String, message: String, mediaId: String,
        size: Long = BLOCK * 9L, account: String = "test"
    ) = Video(account, chat, chat, message, 1, mediaId = mediaId, size = size, duration = 1000)

    @Test fun sampledUniqueAndSkippedFilesAreCountedOnce() = Library(":memory:").use { lib ->
        val first = video("A", "1", "a")
        val second = video("B", "2", "b")
        val unique = video("C", "3", "c", size = 123)
        val unknown = video("D", "4", "d", size = 0)
        lib.ingest(listOf(Item(first), Item(second), Item(unique), Item(unknown)))

        val before = lib.dedupDialogs().associateBy { it.dialogId }
        assertEquals(1, before.getValue(first.dialogId).total)
        assertEquals(1, before.getValue(first.dialogId).pending)
        assertEquals(0, before.getValue(first.dialogId).done)
        assertEquals(1, before.getValue(second.dialogId).pending)
        assertEquals(1, before.getValue(unique.dialogId).done)
        assertEquals(0, before.getValue(unknown.dialogId).total)
        assertEquals(1, before.getValue(unknown.dialogId).skipped)
        assertEquals(DedupFileState.NO_PEERS, lib.dedupFiles(unique.dialogId).single().state)
        assertEquals(DedupFileState.SKIPPED, lib.dedupFiles(unknown.dialogId).single().state)
        assertEquals(setOf(first.fileId), lib.dedupPending(first.dialogId).map { it.fileId }.toSet())

        lib.storeFingerprints(listOf(
            Fingerprint(first.fileId, SAMPLE, digest("same"), first.rowId, first.size, "0+1")
        ))

        val after = lib.dedupDialogs().associateBy { it.dialogId }
        assertEquals(1, after.getValue(first.dialogId).done)
        assertEquals(0, after.getValue(first.dialogId).pending)
        assertEquals(1, after.getValue(second.dialogId).pending)
        assertEquals(DedupFileState.CHECKED, lib.dedupFiles(first.dialogId).single().state)
        assertEquals(DedupFileState.PENDING, lib.dedupFiles(second.dialogId).single().state)
    }

    @Test fun clusterMembersAreRepresentedByOneSample() = Library(":memory:").use { lib ->
        val first = video("A", "1", "a")
        val second = video("B", "2", "b")
        lib.ingest(listOf(Item(first), Item(second)))
        lib.relate(first.fileId, second.fileId, true)

        val row = lib.dedupDialogs().associateBy { it.dialogId }.getValue(first.dialogId)
        assertEquals(1, row.done)
        assertEquals(0, row.pending)
        assertEquals(1, row.merged)
        assertEquals(DedupFileState.MERGED, lib.dedupFiles(first.dialogId).single().state)
    }

    @Test fun shaOnlyFilesStillNeedOneSampleUnlessEveryPeerHasSha() = Library(":memory:").use { lib ->
        val first = video("A", "1", "a")
        val second = video("B", "2", "b")
        lib.ingest(listOf(Item(first), Item(second)))
        lib.storeFingerprints(listOf(
            Fingerprint(first.fileId, "sha256", digest("a"), first.rowId, first.size, "0+${first.size}")
        ))

        assertEquals(setOf(first.fileId), lib.dedupPending(first.dialogId).map { it.fileId }.toSet())
        assertEquals(DedupFileState.PENDING, lib.dedupFiles(first.dialogId).single().state)

        lib.storeFingerprints(listOf(
            Fingerprint(second.fileId, "sha256", digest("b"), second.rowId, second.size, "0+${second.size}")
        ))

        assertEquals(0, lib.dedupPending(first.dialogId).size)
        assertEquals(DedupFileState.CHECKED, lib.dedupFiles(first.dialogId).single().state)
        assertEquals(DedupFileState.CHECKED, lib.dedupFiles(second.dialogId).single().state)
    }

    @Test fun legacySampleDoesNotCountAsV3() = Library(":memory:").use { lib ->
        val first = video("A", "1", "a")
        val second = video("B", "2", "b")
        lib.ingest(listOf(Item(first), Item(second)))
        lib.storeFingerprints(listOf(
            Fingerprint(first.fileId, LEGACY_SAMPLE, digest("old"), first.rowId, first.size, "0+1")
        ))

        assertEquals(setOf(first.fileId), lib.dedupPending(first.dialogId).map { it.fileId }.toSet())
        assertEquals(DedupFileState.PENDING, lib.dedupFiles(first.dialogId).single().state)
    }

    @Test fun differentAccountsAndExistingSeparationsDoNotCreateWork() = Library(":memory:").use { lib ->
        val first = video("A", "1", "a", size = BLOCK * 8L)
        val foreign = video("B", "2", "b", size = BLOCK * 8L, account = "other")
        val separatedA = video("C", "3", "c")
        val separatedB = video("D", "4", "d")
        lib.ingest(listOf(Item(first), Item(foreign), Item(separatedA), Item(separatedB)))
        lib.relate(separatedA.fileId, separatedB.fileId, false)

        assertEquals(DedupFileState.NO_PEERS, lib.dedupFiles(first.dialogId).single().state)
        assertEquals(DedupFileState.CHECKED, lib.dedupFiles(separatedA.dialogId).single().state)
        assertEquals(0, lib.dedupPending(separatedA.dialogId).size)
    }

    @Test fun retiredSourcesAreSkippedInsteadOfSampled() = Library(":memory:").use { lib ->
        val first = video("A", "1", "a")
        val second = video("B", "2", "b")
        lib.ingest(listOf(Item(first), Item(second)))
        lib.retire(listOf(first))

        assertEquals(DedupFileState.SKIPPED, lib.dedupFiles(first.dialogId).single().state)
        assertEquals(0, lib.dedupPending(first.dialogId).size)
        val row = lib.dedupDialogs().associateBy { it.dialogId }.getValue(first.dialogId)
        assertEquals(0, row.total)
        assertEquals(1, row.skipped)
    }
}
