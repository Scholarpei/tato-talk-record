package tato

import java.nio.file.Files
import kotlin.test.*

class IdentityTest {
    private fun video(
        account: String = "tato:test-account",
        chat: String,
        message: String,
        media: String,
        sent: Long = 1L,
        edited: Long = sent,
        unavailable: Boolean = false
    ) = Video(
        account = account,
        chat = chat,
        chatName = chat,
        message = message,
        sent = sent,
        edited = edited,
        mediaId = media,
        fileName = "same.mp4",
        width = 1280,
        height = 720,
        duration = 12_000,
        size = 900_000,
        unavailable = unavailable
    )

    private fun progress(v: Video, position: Long, session: String = v.rowId) =
        Event(Action.PROGRESS, v.fileId, 100, session = session, position = position, elapsed = position,
            origin = v.rowId, threshold = 5000)

    @Test
    fun id01SameEncodingAcrossThreeOriginsSharesStateAndKeepsSources() = Library(":memory:").use { lib ->
        val rows = listOf(
            video(chat = "group:a", message = "101", media = "doc-x"),
            video(chat = "group:a", message = "102", media = "doc-x", sent = 2),
            video(chat = "group:b", message = "202", media = "doc-x", sent = 3)
        )
        assertEquals(3, lib.ingest(rows.map(::Item)))
        assertEquals(1, lib.page().items.size)
        assertEquals(3, lib.page().items.single().sources)
        assertEquals(3, lib.sources(rows.first().fileId).size)
        fun group(index: Int) = lib.page(Browse.dialog(rows[index].dialogId)).items
        assertEquals(1, group(0).size)
        assertEquals(1, group(2).size)
        assertEquals(setOf(2, 1), lib.dialogs().map { it.origins }.toSet())
        assertTrue(lib.dialogs().all { it.total == 1 && it.fresh == 1 })
        assertEquals(3, lib.page(Browse(originalMessages = true)).items.size)
        val byDialog = Browse(byDialog = true)
        val page = lib.page(byDialog, count = 1)
        val next = lib.page(byDialog, page.next, 1)
        assertNull(next.next)
        assertEquals(rows.map { it.dialogId }.toSet(), (page.items + next.items).map { it.video.dialogId }.toSet())
        val counts = lib.calendar(byDialog, java.time.YearMonth.of(1970, 1), java.time.ZoneOffset.UTC)
        assertEquals(DayCount(2, 2), counts[1])
        lib.act(listOf(rows[2].fileId), Action.WATCH)
        lib.changeLists(listOf(rows[1].fileId), mapOf(DEFAULT_LIST to true))
        lib.act(listOf(rows[0].fileId), Action.LATER)
        assertTrue((group(0) + group(2) + lib.page().items).all { it.watched && it.favorite && it.later })
        val undo = lib.act(listOf(rows[0].fileId), Action.DISLIKE)
        assertTrue(group(2).single().disliked)
        lib.undoDislike(undo)
        assertTrue(group(0).all { it.watched && !it.disliked && it.favorite })
        assertTrue(lib.dialogs().all { it.total == 1 && it.fresh == 0 })
        assertEquals(2, lib.page(byDialog.copy(filter = Filter.FAVORITE)).items.size)
        assertEquals(0, lib.ingest(rows.reversed().map(::Item)))
    }

    @Test
    fun id02SameMetadataWithoutStableIdentityStaysIndependent() = Library(":memory:").use { lib ->
        val first = video(chat = "group:a", message = "101", media = "doc-y")
        val second = video(chat = "group:b", message = "101", media = "doc-z")
        lib.ingest(listOf(Item(first), Item(second)))
        assertEquals(2, lib.page().items.size)
        assertNotEquals(first.fileId, second.fileId)
    }

    @Test
    fun id03EditRetainsProgressAndReplacementStartsFresh() = Library(":memory:").use { lib ->
        val original = video(chat = "group:a", message = "101", media = "doc-a")
        lib.ingest(listOf(Item(original)))
        lib.record(progress(original, 6800))
        val edited = original.copy(edited = 2, caption = "edited")
        assertEquals(1, lib.ingest(listOf(Item(edited))))
        assertEquals(6800L, lib.page().items.single().position)
        assertEquals("edited", lib.page().items.single().video.caption)
        assertTrue(lib.page().items.single().watched)
        val replacement = original.copy(edited = 3, mediaId = "doc-b")
        lib.ingest(listOf(Item(replacement)))
        assertEquals(replacement.fileId, lib.page().items.single().video.fileId)
        assertEquals(0L, lib.page().items.single().position)
        assertFalse(lib.page().items.single().watched)
        val history = lib.page(Browse(Filter.HISTORY)).items.single()
        assertTrue(history.watched && history.video.unavailable)
        assertEquals(original.fileId, history.video.fileId)
        assertEquals(6800L, history.position)
        assertEquals(0, lib.ingest(listOf(Item(original))))
        lib.ingest(listOf(Item(replacement.copy(slot = 1, mediaId = "doc-c"))))
        assertEquals(2, lib.activeTato(original.chat, original.account).size)
    }

    @Test
    fun id04UnavailableSourceDoesNotEraseHistoryAndReliableReturnRestoresIt() = Library(":memory:").use { lib ->
        val first = video(chat = "group:a", message = "101", media = "doc-a")
        val second = video(chat = "group:b", message = "202", media = "doc-a", sent = 2)
        lib.ingest(listOf(Item(first, "https://source.invalid/a"), Item(second, "https://source.invalid/b")))
        lib.act(listOf(first.fileId), Action.WATCH)
        lib.record(progress(second, 6200))
        lib.act(listOf(second.fileId), Action.FAVORITE)
        val folder = Files.createTempDirectory("identity-ranges").toFile()
        try {
            MediaAccess(lib, RangeCache(folder), { null }).use { media ->
                assertEquals(second, media.locate(second)?.first)
                lib.retire(listOf(second))
                assertTrue(lib.page().items.single().playable)
                assertEquals(first, media.locate(second)?.first)
                lib.retire(listOf(first))
                assertEquals(0, lib.ingest(listOf(Item(second))))
                assertNull(media.locate(second))
                assertFalse(lib.page().items.single().playable)
                assertTrue(lib.page(Browse(Filter.HISTORY)).items.single().watched)
                val later = first.copy(message = "303", sent = 31L * 86400000, edited = 31L * 86400000)
                lib.ingest(listOf(Item(later, "https://source.invalid/c")))
                assertEquals(later, media.locate(second)?.first)
                val card = lib.page().items.single()
                assertTrue(card.playable && card.watched && card.favorite)
                assertEquals(6200L, card.position)
                assertEquals(3, card.sources)
            }
        } finally { folder.deleteRecursively() }
    }

    @Test
    fun id05OfflineDuplicateOriginIsIdempotentAndOperationsConverge() = Library(":memory:").use { left ->
        Library(":memory:").use { right ->
            val row = video(chat = "group:a", message = "101", media = "doc-a")
            left.ingest(listOf(Item(row)))
            right.ingest(listOf(Item(row)))
            left.act(listOf(row.fileId), Action.WATCH)
            right.act(listOf(row.fileId), Action.FAVORITE)
            val records = (left.pending() + right.pending()).mapIndexed { index, change ->
                Confirmed(index + 1L, change)
            }
            left.accept("identity", records)
            right.accept("identity", records)
            for (lib in listOf(left, right)) {
                lib.accept("identity", records)
                assertEquals(1, lib.page(Browse(originalMessages = true)).items.size)
                assertEquals(1, lib.sources(row.fileId).size)
                val card = lib.page().items.single()
                assertTrue(card.watched && card.favorite)
                assertEquals(0L, lib.backlog())
            }
        }
    }

    @Test
    fun id06MergeSplitIsReversibleAndContradictionsRemainVisible() = Library(":memory:").use { lib ->
        val a = video(chat = "group:a", message = "101", media = "doc-a")
        val b = video(chat = "group:b", message = "202", media = "doc-b", sent = 2)
        val c = video(chat = "group:c", message = "303", media = "doc-c", sent = 3)
        lib.ingest(listOf(Item(a), Item(b), Item(c)))
        lib.act(listOf(a.fileId), Action.WATCH)
        lib.relate(a.fileId, b.fileId, true, "用户确认同一内容", RelationKind.CONTENT)
        lib.relate(b.fileId, c.fileId, true, "用户确认同一内容", RelationKind.CONTENT)
        lib.relate(a.fileId, c.fileId, false, "用户确认不同视频")
        assertEquals(1, lib.identityConflicts().size)
        assertEquals(2, lib.page().items.size)
        assertTrue(lib.relationEvidence().any { it.kind == RelationKind.CONTENT && it.linked })
        lib.relate(a.fileId, b.fileId, false, "撤销误合并")
        assertEquals(2, lib.page().items.size)
        assertFalse(lib.page().items.any { it.watched && it.video.fileId == b.fileId })
        lib.relate(b.fileId, c.fileId, false, "撤销误合并")
        assertTrue(lib.identityConflicts().isEmpty())
    }

    private fun synchronize(left: Library, right: Library, reverse: Boolean = false) {
        assertEquals(left.cursor(), right.cursor())
        val start = left.cursor()
        val changes = if (reverse) right.pending() + left.pending() else left.pending() + right.pending()
        val records = changes.mapIndexed { index, op -> Confirmed(start + index + 1L, op) }
        for (db in listOf(left, right)) {
            records.chunked(2).forEach { db.accept("identity", it) }
            db.accept("identity", records)
            assertEquals(0L, db.backlog())
        }
        assertEquals(left.page().items, right.page().items)
        assertEquals(left.page(Browse(originalMessages = true)).items, right.page(Browse(originalMessages = true)).items)
        assertEquals(left.identityConflicts(), right.identityConflicts())
        assertEquals(left.relationEvidence(), right.relationEvidence())
    }

    @Test fun tagEditsDeduplicateClustersAndPreservePerFileTagsOnSplitAndReplay() {
        val a = video(chat = "a", message = "1", media = "a")
        val b = video(chat = "b", message = "2", media = "b")
        Library(":memory:").use { left ->
            Library(":memory:").use { right ->
                left.ingest(listOf(Item(a), Item(b)))
                left.act(listOf(a.fileId), Action.TAGS, text = "旧,旧版")
                left.act(listOf(b.fileId), Action.TAGS, text = "旧,其他")
                left.relate(a.fileId, b.fileId, true)
                left.manageTag(null, " 待选 ")
                assertEquals(mapOf("旧" to 1, "旧版" to 1, "其他" to 1, "待选" to 0), left.tagCounts())
                val origins = mapOf(a.fileId to a.rowId, b.fileId to b.rowId)
                val before = left.backlog()
                assertEquals(1, left.changeTags(origins, "待选， 待选,临时", true).size)
                left.changeTags(origins, "待选", true)
                assertEquals(before + 2, left.backlog())
                left.changeTags(origins, "临时", false)
                left.rememberView(Browse(tag = "旧"), PageKey(a.sent, a.rowId))
                assertFailsWith<IllegalArgumentException> { left.manageTag("旧", "待选") }
                assertEquals(1, left.manageTag("旧", "新"))
                assertEquals("新", left.lastView().tag)
                assertEquals(a.rowId, left.savedAnchor(left.lastView())?.id)
                assertTrue(left.page(Browse(tag = "旧")).items.isEmpty())
                assertEquals(1, left.page(Browse(tag = "新")).items.size)
                left.manageTag("待选", null)
                left.relate(a.fileId, b.fileId, false)
                synchronize(left, right, false)
                assertEquals("新,旧版", right.card(a.rowId)!!.tags)
                assertEquals("新,其他", right.card(b.rowId)!!.tags)
                assertEquals(2, right.tagCounts()["新"])
            }
        }
    }

    @Test fun tagManagerOnlyTouchesVisibleAccounts() {
        val a = video(chat = "a", message = "1", media = "a")
        val b = a.copy(account = "tato:second")
        Library(":memory:").use { library ->
            library.ingest(listOf(Item(a), Item(b)))
            library.act(listOf(a.fileId, b.fileId), Action.TAGS, text = "共享名")
            library.selectTatoAccount(a.account)
            library.manageTag("共享名", null)
            library.manageTag(null, "空标签")
            library.selectTatoAccount(b.account)
            assertEquals(mapOf("共享名" to 1), library.tagCounts())
        }
    }

    @Test fun id06FullTimelineBeforeDuringAndAfterSplitSurvivesReplay() {
        val a = video(chat = "group:a", message = "1", media = "a")
        val b = video(chat = "group:b", message = "2", media = "b").copy(width = 1920, height = 1080, size = 2000000)
        val original = Browse(originalMessages = true)
        for (reverse in listOf(false, true)) Library(":memory:").use { left ->
            Library(":memory:").use { right ->
                left.ingest(listOf(Item(a), Item(b)))
                left.record(progress(a, 6800))
                left.record(progress(b, 1000))
                val folder = left.saveList("合并前", include = listOf(a.fileId))
                synchronize(left, right, reverse)
                left.relate(a.fileId, b.fileId, true)
                assertEquals(1, left.page().items.size)
                assertEquals(1, left.favorites().total)
                assertTrue(left.page(original).items.all { it.watched && folder in it.listIds })
                assertNotEquals(left.encodingOf(a.fileId), left.encodingOf(b.fileId))
                assertEquals(listOf(a), left.fileSources(a.fileId))
                assertEquals(6800L, left.playhead(a.fileId).first)
                assertEquals(1000L, left.playhead(b.fileId).first)
                val changes = left.act(listOf(b.fileId, a.fileId), Action.LATER)
                assertEquals(setOf(a.fileId, b.fileId), changes.keys)
                val ops = left.pending().filter { it.id in changes.values }.map { format.decodeFromString<Event>(it.data) }
                assertEquals(1, ops.map { it.batch }.distinct().size)
                assertEquals(setOf(a.rowId, b.rowId), ops.map { it.origin }.toSet())
                left.act(listOf(a.fileId), Action.TAGS, text = "合并期间")
                left.act(listOf(a.fileId), Action.FAVORITE)
                left.record(progress(b, 2400, "during"))
                synchronize(left, right, reverse)
                right.relate(b.fileId, a.fileId, false)
                synchronize(left, right, reverse)
                val rows = left.page().items.associateBy { it.video.fileId }
                assertTrue(rows.getValue(a.fileId).watched)
                assertFalse(rows.getValue(b.fileId).watched)
                assertTrue(rows.values.all { it.later && it.tags == "合并期间" })
                assertEquals(setOf(DEFAULT_LIST, folder), left.savedIn(a.fileId))
                assertEquals(setOf(DEFAULT_LIST), left.savedIn(b.fileId))
                assertEquals(6800L, rows.getValue(a.fileId).position)
                assertEquals(2400L, rows.getValue(b.fileId).position)
                left.act(listOf(a.fileId), Action.RESET)
                right.record(progress(b, 8200, "after"))
                right.act(listOf(b.fileId), Action.LATER, false)
                synchronize(left, right, reverse)
                assertFalse(left.watched(a.fileId))
                assertTrue(left.watched(b.fileId))
                assertEquals(0L, right.playhead(a.fileId).first)
                assertEquals(8200L, left.playhead(b.fileId).first)
                assertEquals(a, right.page(Browse(Filter.LATER)).items.single().video)
                assertTrue(left.candidates().isEmpty())
                assertTrue(right.candidates(rejected = true).single().rejected)
                assertEquals(2, left.page(Browse(Filter.HISTORY)).items.size)
            }
        }
    }

    @Test fun identicalBytesAcrossOfflineDevicesShareOneResumeAndCanBeSplit() {
        val a = video(chat = "group:a", message = "1", media = "a")
        val b = video(chat = "group:b", message = "2", media = "b")
        for (reverse in listOf(false, true)) Library(":memory:").use { left ->
            Library(":memory:").use { right ->
                left.ingest(listOf(Item(a)))
                right.ingest(listOf(Item(b)))
                left.record(progress(a, 6500))
                right.record(progress(b, 1250))
                val first = Fingerprint(a.fileId, "sha256", digest("same"), a.rowId, a.size)
                val second = first.copy(file = b.fileId, origin = b.rowId)
                left.storeFingerprints(listOf(first))
                right.storeFingerprints(listOf(second))
                synchronize(left, right, reverse)
                val winner = if (reverse) 6500L else 1250L
                assertEquals(1, left.page().items.size)
                assertEquals(1, left.favorites().lists.size)
                assertTrue(right.page(Browse(originalMessages = true)).items.all { it.watched && it.position == winner })
                assertEquals(2, left.fileSources(a.fileId).size)
                assertEquals(RelationKind.FILE, right.relationEvidence().single().kind)
                assertEquals("sha256", left.relationEvidence().single().algorithm)
                left.record(progress(a, 4900, "new"))
                right.record(progress(b, 9500))
                synchronize(left, right)
                assertEquals(4900L, right.playhead(b.fileId).first)
                left.relate(a.fileId, b.fileId, false)
                right.storeFingerprints(listOf(second))
                synchronize(left, right, reverse)
                assertEquals(2, left.page().items.size)
                assertEquals(4900L, right.playhead(a.fileId).first)
                assertEquals(9500L, right.playhead(b.fileId).first)
                assertEquals(1, left.fileSources(a.fileId).size)
                assertTrue(right.candidates().isEmpty())
            }
        }
    }

    @Test fun concurrentRejectionWinsRegardlessOfUploadOrderAndRequiresAnExplicitNewDecision() {
        val a = video(chat = "group:a", message = "1", media = "a")
        val b = a.copy(message = "2", mediaId = "b")
        for (reverse in listOf(false, true)) Library(":memory:").use { left ->
            Library(":memory:").use { right ->
                left.ingest(listOf(Item(a), Item(b)))
                synchronize(left, right)
                left.relate(a.fileId, b.fileId, true)
                right.relate(a.fileId, b.fileId, false)
                synchronize(left, right, reverse)
                assertEquals(2, left.page().items.size)
                assertEquals(1, right.identityConflicts().size)
                left.storeFingerprints(listOf(a, b).map { Fingerprint(it.fileId, "sha256", digest("same")) })
                synchronize(left, right)
                assertEquals(2, right.page().items.size)
                right.relate(b.fileId, a.fileId, true)
                synchronize(left, right)
                assertEquals(1, left.page().items.size)
                assertTrue(left.identityConflicts().isEmpty())
            }
        }
    }

    @Test fun transitiveConflictHasSameBlockedEdgeAcrossDeviceOrders() {
        val a = video(chat = "group:a", message = "1", media = "a")
        val b = a.copy(message = "2", mediaId = "b")
        val c = a.copy(message = "3", mediaId = "c")
        val arrangements = mutableSetOf<List<String>>()
        for (reverse in listOf(false, true)) Library(":memory:").use { left ->
            Library(":memory:").use { right ->
                left.ingest(listOf(Item(a), Item(b), Item(c)))
                left.relate(a.fileId, c.fileId, false)
                synchronize(left, right)
                left.relate(a.fileId, b.fileId, true)
                right.relate(b.fileId, c.fileId, true)
                synchronize(left, right, reverse)
                val conflict = left.identityConflicts().single()
                assertEquals(2, left.page().items.size)
                val blocker = left.relationEvidence().single { !it.linked }
                assertEquals(blocker.operation, conflict.blockedBy)
                assertEquals(conflict.operation, right.relationEvidence().single { it.blockedBy.isNotEmpty() }.operation)
                assertNotEquals(left.contentOf(a.fileId), left.contentOf(c.fileId))
                assertTrue(left.candidates().any { it.conflict.isNotEmpty() })
                val blocked = right.candidates().single { it.blocked }
                assertEquals(setOf(a, c), blocked.exclusion?.toList()?.toSet())
                arrangements.add(listOf(a, b, c).map { left.contentOf(it.fileId) })
            }
        }
        assertEquals(1, arrangements.size)
    }

    @Test fun conflictingLengthsHashesAndUntrustedFileClaimsStaySeparate() = Library(":memory:").use { db ->
        val a = video(chat = "group:a", message = "1", media = "doc")
        val b = a.copy(message = "2", version = 2)
        val c = a.copy(message = "3", size = 71)
        db.ingest(listOf(a, b, c).map(::Item))
        assertFailsWith<IllegalArgumentException> { db.relate(a.fileId, b.fileId, true, kind = RelationKind.FILE) }
        db.storeFingerprints(listOf(a, b, c).map { Fingerprint(it.fileId, "sha256", digest("identical")) })
        assertEquals(2, db.page().items.size)
        assertNotEquals(db.encodingOf(a.fileId), db.encodingOf(c.fileId))
        assertTrue(db.candidates().any { it.conflict.contains("长度") })
        db.storeFingerprints(listOf(Fingerprint(a.fileId, "sha256", digest("contradiction"))))
        assertEquals(3, db.page().items.size)
        assertTrue(db.identityConflicts().any { it.description.contains("哈希") })
        assertEquals(3, db.page().items.map { it.encodingId }.toSet().size)
        val unexpected = a.copy(message = "4", mediaId = "other")
        db.ingest(listOf(Item(unexpected)))
        db.storeFingerprints(listOf(Fingerprint(unexpected.fileId, "sha256", digest("identical"),
            unexpected.rowId, unexpected.size, "0+1")))
        assertEquals(4, db.page().items.size)
    }

    @Test fun accountDialogAndReferenceBoundariesProtectStateAddressesAndMatches() = Library(":memory:").use { db ->
        val a = video(account = "tato:accountA", chat = "chat_1", message = "101", media = "media")
        val other = a.copy(account = "tato:accountB")
        val channel = a.copy(chat = "channel_1")
        val version = a.copy(message = "102", referenceVersion = 1)
        assertEquals(3, listOf(a, other, channel).map { it.messageId }.distinct().size)
        assertNotEquals(a.fileId, version.fileId)
        db.ingest(listOf(Item(a, "content://first"), Item(other, "content://other"), Item(channel), Item(version)))
        db.act(listOf(a.fileId), Action.WATCH)
        db.act(listOf(a.fileId), Action.FAVORITE)
        db.storeFingerprints(listOf(a, other).map { Fingerprint(it.fileId, "sha256", digest("same")) })
        assertFailsWith<IllegalArgumentException> { db.relate(a.fileId, other.fileId, true) }
        assertTrue(db.candidates().all { it.first.account == it.second.account })
        assertFalse(db.watched(other.fileId))
        db.selectTatoAccount(other.account)
        assertNull(db.item(a.rowId))
        assertTrue(db.sources(a.fileId).isEmpty())
        assertEquals(0, db.favorites().total)
        assertEquals("content://other", db.item(other.rowId)?.url)
        assertFalse(db.page().items.single().watched)
        db.selectTatoAccount(a.account)
        assertTrue(db.page().items.any { it.watched && it.favorite })
        assertEquals(2, db.dialogs().size)
        assertEquals(1, db.favorites().total)
    }

    @Test fun earlyDecisionsAndProofsResolveWhenTheLastCatalogPageArrives() {
        val a = video(chat = "chat_1", message = "101", media = "doc-a")
        val b = a.copy(message = "102", mediaId = "doc-b")
        val c = a.copy(message = "103", mediaId = "doc-c", size = 2_000_000)
        Library(":memory:").use { source ->
            for (v in listOf(a, b, c)) source.ingest(listOf(Item(v)))
            source.act(listOf(a.fileId), Action.FAVORITE)
            source.record(progress(b, 6700))
            source.relate(c.fileId, b.fileId, true)
            source.storeFingerprints(listOf(a, b).map {
                Fingerprint(it.fileId, "sha256", digest("same"), it.rowId, it.size, "0+" + it.size)
            })
            val records = source.pending().sortedBy { it.type == "catalog" }.mapIndexed { index, op ->
                Confirmed(index + 1L, op.copy(device = op.type))
            }
            for (localLast in listOf(false, true)) Library(":memory:").use { target ->
                records.dropLast(1).forEach { target.accept("test", listOf(it)) }
                assertEquals(2, target.page().items.single().sources)
                if (localLast) target.ingest(listOf(Item(c)))
                else target.accept("test", listOf(records.last()))
                assertEquals(source.page(), target.page())
                assertEquals(source.relationEvidence(), target.relationEvidence())
                assertTrue(target.identityConflicts().isEmpty())
                target.accept("test", records)
                assertEquals(source.page(), target.page())
            }
        }
    }

    @Test fun withdrawnOriginKeepsKnownMetadataEvenWhenADeviceReceivesTheTombstoneFirst() {
        val v = video(chat = "chat_1", message = "101", media = "doc-a").copy(
            thumbId = "cover-a", caption = "原说明", sender = "原作者")
        val redacted = v.copy(edited = 99, unavailable = true, caption = "", thumbId = "", fileName = "", sender = "")
        for (order in listOf(listOf(v, redacted), listOf(redacted, v))) Library(":memory:").use { db ->
            db.ingest(order.map(::Item))
            assertEquals(v.copy(edited = 99, unavailable = true), db.item(v.rowId)?.video)
            assertEquals(0, db.ingest(order.reversed().map(::Item)))
            assertEquals(1, db.page(Browse(text = "原说明")).items.size)
            assertTrue(db.page(Browse(availableOnly = true)).items.isEmpty())
        }
    }
}
