package tato

import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class RecordUiTest {
    @get:Rule
    val ui = createAndroidComposeRule<MainActivity>()

    private val app get() = ui.activity.application as RecordApp
    private val model get() = ViewModelProvider(ui.activity)[LibraryViewModel::class.java]
    private val coast = Video("test", "A", "甲群", "101", 400, caption = "海岸", mediaId = "X", duration = 60_000)
    private val forest = Video("test", "B", "乙群", "101", 100, caption = "森林", mediaId = "Y", duration = 60_001)

    private fun visible(text: String): SemanticsNodeInteraction {
        val node = ui.onNodeWithText(text)
        ui.waitUntil(5_000) { node.isDisplayed() }
        return node.assertIsDisplayed()
    }

    // Modal sheets are separate windows. Dispatch to their own accessibility nodes.
    private fun choose(label: String) = ui.onNodeWithText(label)
        .performScrollTo().assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)

    private fun assertTextColor(node: SemanticsNodeInteraction, expected: Color) {
        val results = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        assertTrue(results.isNotEmpty(), "text layout result missing")
        assertEquals(expected, results.single().layoutInput.style.color)
    }

    @Before
    fun awaitEmptyLibrary() {
        assertTrue(model.app === app, "ViewModel retained an earlier Application")
        visible("添加你的第一组视频")
    }

    @After
    fun closeLibrary() {
        val app = app
        val library = app.library
        val store = ui.activity.viewModelStore
        ui.activityRule.scenario.close()
        store.clear()
        // Parked preview workers occupy Dispatchers.IO threads; without closing
        // the queue each test leaks them until later tests cannot run IO work.
        app.previewQueue.close()
        shadowOf(Looper.getMainLooper()).idle()
        library.close()
    }

    // F1: four messages across two chats, two distinct videos. No media URLs.
    private fun loadCatalog() {
        val messages = listOf(
            coast,
            coast.copy(message = "102", sent = 300, caption = "海岸转发"),
            coast.copy(chat = "B", chatName = "乙群", message = "202", sent = 200, caption = "海岸转载"),
            forest
        )
        assertEquals(4, app.library.ingest(messages.map { Item(it) }))
        ui.onNodeWithContentDescription("刷新").performClick()
        visible("海岸")
        visible("森林")
    }

    @Test
    fun emptyLibraryOpensSourcePicker() {
        ui.onNodeWithText("选择来源").performClick()
        visible("选择历史目录")
        visible("选择设备上的视频")
        ui.onNodeWithText("验证并连接").assertIsNotEnabled()
    }

    @Test
    fun plusOpensTatoLoginWhenNoSession() {
        ui.onNodeWithContentDescription("添加 Tato 对话").performClick()
        visible("Tato 邮箱登录")
    }

    @Test
    fun loginFromPlusOpensDialogsAfterAuthorization() {
        ui.onNodeWithContentDescription("添加 Tato 对话").performClick()
        visible("Tato 邮箱登录")
        ViewModelProvider(ui.activity)[TatoLoginViewModel::class.java].authorized = true
        visible("Tato 对话与视频")
    }

    @Test
    fun plusOpensTatoDialogsWhenSessionExists() {
        val key = java.io.File(app.noBackupFilesDir, "tato-source/authkey.bin")
        key.parentFile?.mkdirs()
        key.writeBytes(ByteArray(256))
        app.library.set("tatoSource", "1")
        try {
            ui.onNodeWithContentDescription("添加 Tato 对话").performClick()
            visible("Tato 对话与视频")
        } finally {
            key.delete()
            app.library.set("tatoSource", "0")
        }
    }

    @Test
    fun sheetTextUsesLightInkOnDarkSurface() {
        ui.onNodeWithText("选择来源").performClick()
        assertTextColor(visible("选择历史目录"), Ink)
    }

    @Test
    fun chatGroupsWithinDialogAndPreservesCrossDialogEntriesAndSources() {
        loadCatalog()
        visible("海岸转载")
        ui.onAllNodesWithText("3 来源").assertCountEquals(2)
        ui.onNodeWithText("海岸转发").assertDoesNotExist()
        visible("对话").performClick()
        visible("甲群").performClick()
        visible("海岸")
        ui.onNodeWithText("海岸转发").assertDoesNotExist()
        assertEquals(1, model.cards.size)
        assertEquals(3, model.cards.single().sources)
        ui.onNodeWithText("森林").assertDoesNotExist()
        visible("对话").performClick()
        visible("乙群").performClick()
        visible("海岸转载")
        visible("森林")
        assertEquals(2, model.cards.size)
    }

    @Test
    fun chatRowsShowSeenOverTotalLatestTimeAndUpdateAction() {
        loadCatalog()
        visible("对话").performClick()
        ui.waitUntil(5_000) {
            ui.onAllNodesWithText("已看 0/", substring = true).fetchSemanticsNodes().size == 2
        }
        ui.onAllNodesWithText("已看 0/1", substring = true).assertCountEquals(1)
        ui.onAllNodesWithText("已看 0/2", substring = true).assertCountEquals(1)
        ui.onAllNodesWithContentDescription("更新 ", substring = true).assertCountEquals(2)
    }

    @Test
    fun activeDedupListsDialogsAndCompletesWithoutSamplingUniqueFiles() {
        val coast = Video("test", "A", "甲群", "101", 400, caption = "海岸", mediaId = "X", size = 8_000, duration = 60_000)
        val forest = Video("test", "B", "乙群", "102", 300, caption = "森林", mediaId = "Y", size = 9_000, duration = 60_001)
        assertEquals(2, app.library.ingest(listOf(Item(coast), Item(forest))))
        ui.onNodeWithContentDescription("刷新").performClick()
        visible("海岸")
        visible("对话").performClick()
        ui.onNodeWithContentDescription("主动去重").performClick()
        visible("主动去重")
        ui.waitUntil(5_000) {
            ui.onAllNodesWithText("已检查 1/1", substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().size == 2 &&
                ui.onAllNodesWithText("尚未检查", substring = true, useUnmergedTree = true)
                    .fetchSemanticsNodes().size == 2
        }
        choose("开始")
        ui.waitUntil(10_000) { model.dedup.state.phase == DedupPhase.DONE }
        assertEquals(0, model.dedup.state.pending)
        assertEquals(0, model.dedup.state.failed)
        assertEquals(0, model.dedup.state.bytesRead)
        ui.waitUntil(5_000) { model.dedup.state.summary.contains("已检查 2 / 2") }
        assertEquals(1, model.dedup.state.dialogs.first { it.title == "甲群" }.done)
        assertEquals(DedupFileState.NO_PEERS, app.library.dedupFiles(coast.dialogId).single().state)
    }

    @Test
    fun activeDedupKeepsSourcelessPeersPendingWithoutRecordingFailure() {
        val first = Video("test", "A", "甲群", "1", 100, caption = "同一视频", size = 8_000)
        val second = Video("test", "B", "乙群", "2", 200, caption = "同一视频", size = 8_000)
        assertEquals(2, app.library.ingest(listOf(Item(first), Item(second))))
        ui.onNodeWithContentDescription("刷新").performClick()
        visible("对话").performClick()
        ui.onNodeWithContentDescription("主动去重").performClick()
        visible("主动去重")
        ui.waitUntil(5_000) {
            ui.onAllNodesWithText("已检查 0/1", substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().size == 2
        }
        choose("开始")
        ui.waitUntil(10_000) { model.dedup.state.phase == DedupPhase.DONE }
        assertEquals(2, model.dedup.state.pending)
        assertEquals(0, model.dedup.state.failed)
        assertEquals(0, model.dedup.state.bytesRead)
        assertEquals(2, app.library.dedupPending(first.dialogId).size +
            app.library.dedupPending(second.dialogId).size)
        assertEquals(DedupFileState.PENDING, app.library.dedupFiles(first.dialogId).single().state)
    }

    @Test
    fun activeDedupMergesSameBytesInParallelAndTheSecondRunReadsNothing() {
        val data = ByteArray(BLOCK * 9 + 7) { (it % 251).toByte() }
        val first = Video("test", "A", "甲群", "1", 100, caption = "同一视频",
            size = data.size.toLong(), duration = 1000)
        val second = first.copy(chat = "B", chatName = "乙群", message = "2", sent = 200)
        assertEquals(2, app.library.ingest(listOf(Item(first), Item(second))))
        ui.runOnIdle { model.previewNetwork = "off" }
        ui.onNodeWithContentDescription("刷新").performClick()
        visible("对话").performClick()
        ui.waitForIdle()
        // Pre-populate both files' blocks so the cache-only network policy can
        // sample them; the real HTTP path is covered by RangeTest. Do it after
        // leaving the wall so its own scroll sampling does not merge them first.
        for (video in listOf(first, second)) {
            var start = 0L
            while (start < video.size) {
                app.media.cache.readDirect(video, "test:cache", start) { offset, amount, _ ->
                    data.copyOfRange(offset.toInt(), offset.toInt() + amount)
                }
                start += BLOCK
            }
        }
        ui.onNodeWithContentDescription("主动去重").performClick()
        visible("主动去重")
        ui.waitUntil(5_000) {
            val ok = model.dedup.state.pending == 2 && !model.dedup.state.loading
            if (!ok) println("DEDUP5 phase=" + model.dedup.state.phase + " pending=" + model.dedup.state.pending +
                " loading=" + model.dedup.state.loading + " proofs=" + app.library.relationEvidence() +
                " files=" + app.library.dedupFiles(first.dialogId).map { it.state } +
                app.library.dedupFiles(second.dialogId).map { it.state })
            ok
        }
        choose("开始")
        ui.waitUntil(15_000) { model.dedup.state.phase == DedupPhase.DONE }
        assertEquals(0, model.dedup.state.pending)
        assertEquals(0, model.dedup.state.failed)
        assertEquals(2, model.dedup.state.merged)
        // Exactly one five-block sample per file: workers never sample a peer
        // that another worker already claimed.
        assertEquals(2 * 5L * BLOCK, model.dedup.state.bytesRead)
        assertEquals(1, app.library.page().items.size)
        assertEquals(2, app.library.page().items.single().sources)
        assertEquals(DedupFileState.MERGED, app.library.dedupFiles(first.dialogId).single().state)
        assertEquals(DedupFileState.MERGED, app.library.dedupFiles(second.dialogId).single().state)

        choose("开始")
        ui.waitUntil(15_000) { model.dedup.state.phase == DedupPhase.DONE }
        assertEquals(0, model.dedup.state.pending)
        assertEquals(0, model.dedup.state.bytesRead)
        assertEquals(1, app.library.page().items.size)
    }
    @Test
    fun searchAndCloseRestoreBothCards() {
        loadCatalog()
        ui.onNodeWithContentDescription("搜索").performClick()
        ui.onNode(hasSetTextAction()).performTextInput("森")
        ui.mainClock.advanceTimeBy(300)
        ui.waitUntil(5_000) { !ui.onNodeWithText("海岸").isDisplayed() }
        visible("森林")
        ui.onNodeWithContentDescription("关闭搜索").performClick()
        visible("海岸")
        visible("森林")
    }

    @Test
    fun durationFilterIncludesExactlyOneMinuteAndClears() {
        loadCatalog()
        ui.onNodeWithContentDescription("筛选").performClick()
        choose("1 分钟内").assertIsSelected()
        choose("应用筛选")
        ui.waitUntil(5_000) { !ui.onNodeWithText("森林").isDisplayed() }
        visible("海岸")
        ui.onNodeWithContentDescription("筛选").performClick()
        choose("清除筛选")
        visible("森林")
    }

    @Test
    fun batchTagsManagerAndFilterShareTheSameContents() {
        loadCatalog()
        visible("海岸").performTouchInput { longClick() }
        choose("多选")
        visible("海岸转载").performTouchInput { click() }
        visible("森林").performTouchInput { click() }
        visible("已选 2 个内容")
        ui.onNodeWithContentDescription("批量编辑标签").performClick()
        ui.onNode(hasSetTextAction()).performTextInput("风景，风景")
        choose("批量添加")
        ui.waitUntil(5_000) { app.library.tagCounts()["风景"] == 2 }
        visible("我的").performClick()
        choose("标签管理")
        visible("2 个内容")
        ui.onNodeWithContentDescription("重命名标签 风景").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNode(hasSetTextAction()).performTextReplacement("自然")
        choose("保存名称")
        ui.waitUntil(5_000) { ui.onNodeWithContentDescription("重命名标签 自然").isDisplayed() }
        visible("自然").performSemanticsAction(SemanticsActions.OnClick)
        ui.waitUntil(5_000) { model.query.tag == "自然" && model.cards.all { it.tags == "自然" } }
        visible("森林")
        visible("我的").performClick()
        choose("标签管理")
        visible("自然")
        ui.onNodeWithContentDescription("移除标签 自然").performSemanticsAction(SemanticsActions.OnClick)
        visible("确认移除").performSemanticsAction(SemanticsActions.OnClick)
        ui.waitUntil(5_000) { model.query.tag.isEmpty() && app.library.tagCounts().isEmpty() }
    }

    @Test
    @Config(qualifiers = "w360dp-h740dp")
    fun createdTagIsSelectableAndBatchRemovalReconcilesTheFilteredWall() {
        loadCatalog()
        visible("我的").performClick()
        choose("标签管理")
        ui.onNode(hasSetTextAction()).performTextInput("旅行")
        ui.waitUntil(5_000) { ui.onNode(hasText("创建标签") and isEnabled()).isDisplayed() }
        choose("创建标签")
        visible("0 个内容")
        ui.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        ui.waitUntil(5_000) { !ui.onNodeWithText("创建标签").isDisplayed() }
        visible("视频库").performClick()
        visible("海岸").performTouchInput { longClick() }
        visible("旅行").performSemanticsAction(SemanticsActions.OnClick)
        choose("保存")
        ui.waitUntil(5_000) { app.library.tagCounts()["旅行"] == 1 }
        ui.onNodeWithContentDescription("筛选").performClick()
        visible("旅行").performSemanticsAction(SemanticsActions.OnClick)
        choose("应用筛选")
        ui.waitUntil(5_000) { model.query.tag == "旅行" && model.cards.size == 2 }
        visible("海岸").performTouchInput { longClick() }
        choose("多选")
        ui.onNodeWithContentDescription("批量编辑标签").performClick()
        visible("旅行").performSemanticsAction(SemanticsActions.OnClick)
        choose("批量移除")
        visible("没有匹配的视频")
        assertEquals(0, app.library.tagCounts()["旅行"])
    }

    @Test
    fun trafficPanelShowsSeparateCategoriesAndCacheHits() {
        app.library.traffic.record(TrafficKind.POSTER, 123)
        app.library.traffic.cacheHits.addAndGet(456)
        visible("我的").performClick()
        choose("流量统计")
        visible("正式播放")
        visible("后续视频预取")
        visible("静态封面")
        visible("动态预览")
        visible("相似检查")
        visible("同步")
        visible("缓存命中")
        visible("456 B")
        assertEquals(2, ui.onAllNodesWithText("123 B").fetchSemanticsNodes().size)
    }

    @Test
    fun longPressMarksAllCopiesWatched() {
        loadCatalog()
        visible("海岸").performTouchInput { longClick() }
        choose("标为已看")
        ui.waitUntil(5_000) { ui.onAllNodesWithContentDescription("已看").fetchSemanticsNodes().size == 2 }
        visible("未看").performClick()
        ui.waitUntil(5_000) { !ui.onNodeWithText("海岸").isDisplayed() }
        visible("森林")
        assertEquals(listOf(0, 1), app.library.dialogs().map { it.fresh })
    }

    @Test
    fun doubleTapSavesCardAndLeavingFavoritesRestoresFilter() {
        loadCatalog()
        visible("森林").performTouchInput { doubleClick() }
        ui.waitUntil(5_000) { ui.onNodeWithContentDescription("已收藏").isDisplayed() }
        visible("已看").performClick()
        visible("没有匹配的视频")
        visible("收藏").performClick()
        visible("森林")
        ui.onNodeWithText("海岸").assertDoesNotExist()
        visible("视频库").performClick()
        visible("没有匹配的视频")
    }

    @Test
    fun wallMergesFiveCachedBlocksBeforePlayback() {
        val first = coast.copy(size = 12_289L * BLOCK, version = 100)
        val second = first.copy(chat = "B", message = "102", version = 101, caption = "转发")
        app.library.ingest(listOf(Item(first), Item(second)))
        for (file in listOf(first, second)) {
            for (index in 0L..4L) {
                app.media.cache.readDirect(file, "tato:X", index * 3072 * BLOCK) { offset, amount, _ ->
                    ByteArray(amount) { (offset / BLOCK + it).toByte() }
                }
            }
        }
        ui.runOnUiThread { model.previewNetwork = "cache" }
        ui.onNodeWithContentDescription("刷新").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithText("2 来源").fetchSemanticsNodes().size == 2 }
        assertEquals(2, model.cards.size)
        assertEquals(1, app.library.page().items.size)
        assertEquals("sample-v3", app.library.relationEvidence().single().algorithm)
        assertTrue(model.playback == null && !app.library.hasSha(first.fileId))
    }

    @Test
    fun shortReuploadStaysOnFreshWallUntilRefreshWhenItInheritsSeenStatus() {
        val latest = coast.copy(size = 5_747_880, duration = 19_000, version = 2)
        val repeat = latest.copy(message = "100", sent = 200, caption = "旧版")
        val seen = latest.copy(chat = "B", message = "103", mediaId = "Z", sent = 100)
        app.library.ingest(listOf(latest, repeat, seen, forest.copy(chat = "A", message = "105", sent = 300)).map(::Item))
        app.library.act(listOf(seen.fileId), Action.WATCH)
        for (video in listOf(latest, seen)) {
            for (index in listOf(0, 5, 10, 15, 21)) {
                app.media.cache.readDirect(video, "tato:" + video.mediaId, index.toLong() * BLOCK) { _, size, _ ->
                    ByteArray(size) { index.toByte() }
                }
            }
        }
        ui.runOnUiThread {
            model.previewNetwork = "cache"
            model.reload(Browse.dialog(latest.dialogId).copy(filter = Filter.FRESH))
        }
        visible("已合并到当前位置，刷新后可在「已看」中找到")
        visible("森林")
        visible("海岸")
        assertTrue(model.cards.first().watched)
        ui.runOnIdle { model.reload(regroup = true) }
        ui.waitUntil(5_000) { model.wallReady }
        visible("海岸")
        ui.onNodeWithContentDescription("刷新").performClick()
        ui.waitUntil(5_000) { model.wallReady && model.cards.size == 1 }
        ui.onNodeWithText("海岸").assertDoesNotExist()
        visible("已看").performClick()
        visible("海岸")
        assertEquals(latest.rowId, model.cards.single().video.rowId)
        visible("全部").performClick()
        visible("森林")
        assertEquals(listOf("海岸", "森林"), model.cards.map { it.video.caption })
        assertEquals("sample-v3", app.library.relationEvidence().single().algorithm)
        assertTrue(!app.library.hasSha(latest.fileId) && model.playback == null)
    }

    @Test
    fun mergingKeepsTheVisibleRepostWhenTheNewestIsAboveTheRestoredWindow() {
        val older = coast.copy(message = "103", mediaId = "Z", caption = "浏览位置", sent = 150)
        val view = Browse.dialog(older.dialogId)
        app.library.ingest(listOf(coast, older, forest.copy(chat = "A", message = "104")).map(::Item))
        app.library.rememberView(view, PageKey(older.sent, older.rowId))
        ui.runOnIdle { model.reload(view, restore = true) }
        visible("浏览位置")
        ui.onNodeWithText("海岸").assertDoesNotExist()
        val grid = model.refreshId
        app.library.relate(coast.fileId, older.fileId, true)
        ui.runOnIdle { model.reload(regroup = true) }
        visible("2 来源")
        visible("浏览位置")
        assertEquals(grid, model.refreshId)
        assertEquals(older.rowId, model.cards.first().video.rowId)
        assertEquals(older.rowId, model.anchor?.id)
        ui.onNodeWithContentDescription("刷新").performClick()
        visible("海岸")
        ui.onNodeWithText("浏览位置").assertDoesNotExist()
    }

    @Test
    fun mergingUsesThePlayedRowInsteadOfJumpingToANewerRepost() {
        val older = coast.copy(message = "103", mediaId = "Z", caption = "正在看", sent = 150)
        val between = forest.copy(chat = "A", message = "105", sent = 300)
        val otherChat = coast.copy(chat = "B", message = "201", caption = "其他对话", sent = 100)
        app.library.ingest(listOf(coast, between, older, otherChat).map(::Item))
        ui.onNodeWithContentDescription("刷新").performClick()
        visible("正在看").performTouchInput { click() }
        ui.mainClock.advanceTimeBy(400)
        visible("此设备缺少该视频的播放来源")
        ui.onNodeWithContentDescription("返回").performClick()
        visible("正在看")
        app.library.relate(coast.fileId, older.fileId, true)
        ui.runOnIdle { model.reload(regroup = true) }
        ui.waitUntil(5_000) { model.wallReady && model.cards.size == 3 }
        assertEquals(listOf("森林", "正在看", "其他对话"), model.cards.map { it.video.caption })
        assertEquals(3, model.cards[1].sources)
        assertEquals(older.rowId, model.cards[1].video.rowId)
        ui.runOnIdle { model.reload(regroup = true) }
        ui.waitUntil(5_000) { model.wallReady }
        visible("正在看")
        app.library.relate(coast.fileId, older.fileId, false)
        ui.runOnIdle { model.reload(regroup = true) }
        ui.waitUntil(5_000) { model.wallReady && model.cards.size == 4 }
        assertEquals(listOf("海岸", "森林", "正在看", "其他对话"), model.cards.map { it.video.caption })
    }

    @Test
    fun similarSheetMergesSplitsAndRestoresAnExcludedPair() {
        val other = forest.copy(mediaId = coast.mediaId, version = 2)
        app.library.ingest(listOf(Item(coast), Item(other)))
        visible("我的").performClick()
        choose("相似视频")
        visible("待确认 · 2 个来源")
        visible("同一内容").performSemanticsAction(SemanticsActions.OnClick)
        visible("合并为同一内容？")
        visible("确认").performSemanticsAction(SemanticsActions.OnClick)
        visible("同一内容 · 2 个来源")
        assertEquals(1, app.library.page().items.size)
        visible("拆分").performSemanticsAction(SemanticsActions.OnClick)
        visible("拆分并排除这组关联？")
        visible("确认").performSemanticsAction(SemanticsActions.OnClick)
        visible("当前没有需要确认的重复候选")
        assertEquals(2, app.library.page().items.size)
        visible("已排除").performSemanticsAction(SemanticsActions.OnClick)
        visible("已排除 · 2 个来源")
        visible("重新确认同一内容").performSemanticsAction(SemanticsActions.OnClick)
        visible("确认").performSemanticsAction(SemanticsActions.OnClick)
        visible("没有已排除的关联")
        assertEquals(1, app.library.page().items.size)
    }

    @Test
    fun retainedVideoWithoutAccessKeepsTheCardAndExplainsWhyPlaybackStopped() {
        val prior = coast.copy(account = "tato:scope", unavailable = true)
        app.library.ingest(listOf(Item(prior)))
        ui.onNodeWithContentDescription("刷新").performClick()
        visible("原消息失效")
        visible("海岸").performTouchInput { click() }
        ui.mainClock.advanceTimeBy(400)
        visible("原消息已失效，当前无法读取文件。本地记录已保留。")
        visible("查看来源").performClick()
        visible("消息来源 · 1")
        assertEquals(prior, app.library.item(prior.rowId)?.video)
        assertTrue(app.library.page(Browse(Filter.HISTORY)).items.isEmpty())
    }

    @Test
    fun missingSourceCanSkipToNextCardAndReturnToWall() {
        loadCatalog()
        visible("海岸").performTouchInput { click() }
        ui.mainClock.advanceTimeBy(400)
        visible("此设备缺少该视频的播放来源")
        visible("1 / 3")
        visible("下一条").performClick()
        visible("2 / 3")
        visible("乙群")
        visible("下一条").performClick()
        visible("3 / 3")
        ui.onNodeWithContentDescription("返回").performClick()
        visible("海岸")
        visible("森林")
        assertTrue(app.library.page().items.none { it.watched })
    }

    @Test
    fun playerOverlayTextStaysLightOnDarkScrims() {
        loadCatalog()
        visible("海岸").performTouchInput { click() }
        ui.mainClock.advanceTimeBy(400)
        val help = visible("此设备缺少该视频的播放来源")
        assertTextColor(help, Ink)
        val title = visible("甲群")
        assertTextColor(title, Ink)
    }

    @Test
    fun pictureTapsToggleControlsFullscreenStaysOnItsButtonAndLeavingReturnsToPortrait() {
        loadCatalog()
        visible("海岸").performTouchInput { click() }
        ui.mainClock.advanceTimeBy(400)
        visible("此设备缺少该视频的播放来源")
        visible("0:00 / 1:00")
        ui.onNodeWithContentDescription("返回").assertIsDisplayed()
        ui.onRoot().performTouchInput { click(Offset(8f, height / 2f)) }
        ui.mainClock.advanceTimeBy(400)
        ui.onNodeWithContentDescription("返回").assertDoesNotExist()
        ui.onNodeWithText("0:00 / 1:00").assertDoesNotExist()
        visible("重试")
        ui.activityRule.scenario.onActivity {
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, it.requestedOrientation)
        }
        ui.onRoot().performTouchInput { click(Offset(8f, height / 2f)) }
        ui.mainClock.advanceTimeBy(400)
        ui.onNodeWithContentDescription("返回").assertIsDisplayed()
        ui.onNodeWithContentDescription("全屏").performClick()
        ui.activityRule.scenario.onActivity {
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, it.requestedOrientation)
        }
        ui.onNodeWithContentDescription("退出全屏").assertIsDisplayed()
        ui.onRoot().performTouchInput { click(Offset(8f, height / 2f)) }
        ui.mainClock.advanceTimeBy(400)
        ui.onNodeWithContentDescription("退出全屏").assertDoesNotExist()
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        ui.activityRule.scenario.onActivity {
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, it.requestedOrientation)
        }
        ui.onNodeWithContentDescription("全屏").assertIsDisplayed()
        ui.onNodeWithContentDescription("全屏").performClick()
        ui.onNodeWithContentDescription("返回").performClick()
        visible("海岸")
        ui.activityRule.scenario.onActivity {
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, it.requestedOrientation)
        }
        ui.onNodeWithContentDescription("退出全屏").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "w891dp-h411dp-land")
    fun fullscreenPinchResetsAndLockBlocksGesturesUntilBack() {
        loadCatalog()
        visible("海岸").performTouchInput { click() }
        visible("此设备缺少该视频的播放来源")
        ui.onNodeWithContentDescription("全屏").performClick()
        ui.onNodeWithContentDescription("截图").assertIsDisplayed()
        ui.onNodeWithContentDescription("快进10秒").performClick()
        ui.onNodeWithText("快进 10 秒").assertExists()
        ui.onRoot().performTouchInput {
            val y = height * .28f
            down(0, Offset(width * .35f, y))
            down(1, Offset(width * .65f, y))
            moveTo(1, Offset(width * .8f, y))
            up(1)
            up(0)
        }
        visible("还原").performClick()
        ui.onNodeWithText("还原").assertDoesNotExist()
        ui.onNodeWithContentDescription("锁定").performClick()
        repeat(20) { i ->
            ui.onRoot().performTouchInput {
                swipe(Offset(width * .2f, height * .3f), Offset(width * .8f, height * (.1f + i * .04f)))
            }
        }
        ui.onNodeWithContentDescription("关键帧预览").assertDoesNotExist()
        ui.onNodeWithContentDescription("退出全屏").assertDoesNotExist()
        ui.onNodeWithContentDescription("解锁").assertIsDisplayed()
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithContentDescription("退出全屏").assertIsDisplayed()
        ui.onNodeWithContentDescription("画面与方向").performClick()
        choose("强制竖屏")
        ui.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, ui.activity.requestedOrientation)
    }

    @Test
    @Config(qualifiers = "w891dp-h411dp-land")
    fun landscapePlayerKeepsTransportTogetherAndShowsEverySheetActionWithoutScrolling() {
        loadCatalog()
        visible("海岸").performTouchInput { click() }
        ui.mainClock.advanceTimeBy(400)
        visible("此设备缺少该视频的播放来源")
        visible("0:00 / 1:00")
        ui.onNodeWithContentDescription("画面适应").assertDoesNotExist()
        val isButton = SemanticsMatcher("Role is Button") {
            it.config.contains(SemanticsProperties.Role) && it.config[SemanticsProperties.Role] == Role.Button
        }
        val dislikeButton = ui.onNode(hasText("不感兴趣") and isButton).assertIsDisplayed()
        val previous = ui.onNodeWithContentDescription("上一条").fetchSemanticsNode().boundsInRoot
        val play = ui.onNodeWithContentDescription("播放或暂停").fetchSemanticsNode().boundsInRoot
        val next = ui.onNodeWithContentDescription("下一条").fetchSemanticsNode().boundsInRoot
        val speed = ui.onNodeWithText("1.0×").fetchSemanticsNode().boundsInRoot
        assertTrue(play.left - previous.right < 12 && next.left - play.right < 12,
            "transport buttons stay grouped instead of spreading across the width")
        assertTrue(speed.left - next.right < 12, "speed button sits beside transport")
        val fullscreen = ui.onNodeWithContentDescription("全屏").fetchSemanticsNode().boundsInRoot
        val bookmark = ui.onNodeWithContentDescription("收藏").fetchSemanticsNode().boundsInRoot
        val dislike = dislikeButton.fetchSemanticsNode().boundsInRoot
        assertTrue(kotlin.math.abs(dislike.center.y - play.center.y) < 2, "收藏 and 不感兴趣 share the control row")
        assertTrue(dislike.left - bookmark.right < 8 && bookmark.left > fullscreen.right, "收藏 and 不感兴趣 stay together at the right end")
        ui.onNodeWithContentDescription("更多").performClick()
        ui.onNodeWithText("标为已看").assertIsDisplayed()
        ui.onNodeWithText("稍后看").assertIsDisplayed()
        ui.onNode(hasText("消息来源 · ", substring = true)).assertIsDisplayed()
        ui.onNode(hasText("海岸转发", substring = true)).assertIsDisplayed()
        val tags = ui.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        val watch = ui.onNodeWithText("标为已看").fetchSemanticsNode().boundsInRoot
        assertTrue(tags.right <= watch.left, "tags and actions share one row in landscape")
    }

    @Test
    fun sleepTimerReplacementSurvivesOriginalDeadlineAndExpiresOnce() {
        loadCatalog()
        visible("海岸").performTouchInput { click() }
        visible("此设备缺少该视频的播放来源")
        fun options() = ui.onNodeWithContentDescription("播放选项").performClick()
        options()
        choose("定时关闭")
        choose("15 分钟")
        options()
        choose("定时关闭 · 剩余 15 分钟")
        choose("60 分钟")
        ui.waitForIdle()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(15))
        ui.mainClock.advanceTimeBy(15 * 60_000L + 1000)
        options()
        ui.onNodeWithText("定时关闭 · 剩余", substring = true).assertIsDisplayed()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(45))
        ui.mainClock.advanceTimeBy(45 * 60_000L)
        ui.onNodeWithText("定时关闭").assertIsDisplayed()
        ui.onNodeWithText("定时关闭 · 剩余", substring = true).assertDoesNotExist()
    }

    @Test
    fun playbackOptionsRememberBackgroundAndExposeAccessibleQueueControls() {
        loadCatalog()
        visible("海岸").performTouchInput { click() }
        visible("此设备缺少该视频的播放来源")
        fun options() = ui.onNodeWithContentDescription("播放选项").performClick()
        options()
        choose("后台音频播放")
        assertTrue(PlaybackOptions(app).background)
        choose("定时关闭")
        listOf(15, 30, 60).forEach { visible("$it 分钟") }
        choose("播完本条")
        options()
        choose("定时关闭 · 播完本条")
        choose("取消定时")
        options()
        choose("定时关闭")
        choose("30 分钟")
        options()
        choose("定时关闭 · 剩余 30 分钟")
        choose("取消定时")
        options()
        choose("手势说明")
        visible("播放手势")
        visible("知道了").performClick()
        ui.waitForIdle()
        assertTrue(!PlaybackOptions(app).firstUse)
        val actions = ui.onNodeWithContentDescription("视频画面").fetchSemanticsNode()
            .config[SemanticsActions.CustomActions]
        ui.runOnIdle { actions.single { it.label == "下一条" }.action() }
        visible("2 / 3")
    }

    @Test
    fun horizontalSwipeUsesScreenSpanWithCornerCancelWhilePortraitVerticalSwipeAdvances() {
        loadCatalog()
        visible("海岸").performTouchInput { click() }
        ui.mainClock.advanceTimeBy(400)
        visible("此设备缺少该视频的播放来源")
        ui.onRoot().performTouchInput {
            swipe(Offset(width * 0.2f, height * 0.7f), Offset(width * 0.2f, height * 0.3f), 400)
        }
        ui.mainClock.advanceTimeBy(400)
        visible("2 / 3")
        val seekBar = SemanticsMatcher("seek bar range") {
            it.config.contains(SemanticsProperties.ProgressBarRangeInfo) &&
                it.config[SemanticsProperties.ProgressBarRangeInfo].range.endInclusive > 0
        }
        // Default span is 90 s per screen width: a quarter-screen drag on a 60 s clip is +22 s,
        // and the popup sits above the bar with the target and the offset.
        ui.onRoot().performTouchInput {
            down(Offset(width * 0.05f, height * 0.35f))
            moveBy(Offset(width * 0.25f, 0f))
        }
        ui.mainClock.advanceTimeBy(200)
        ui.onNodeWithText("+22s", substring = true).assertIsDisplayed()
        visible("0:22 / 1:00")
        ui.onRoot().performTouchInput { up() }
        ui.mainClock.advanceTimeBy(200)
        // The whole-duration option maps one screen to the clip: a quarter screen is now +15 s.
        ui.runOnIdle { model.seekSpan = SEEK_SPAN_WHOLE }
        ui.onRoot().performTouchInput {
            down(Offset(width * 0.05f, height * 0.35f))
            moveBy(Offset(width * 0.25f, 0f))
        }
        ui.mainClock.advanceTimeBy(200)
        ui.onNodeWithText("+15s", substring = true).assertIsDisplayed()
        // Dragging into a top corner cancels the jump; releasing there keeps the playhead.
        ui.onRoot().performTouchInput { moveTo(Offset(width * 0.04f, height * 0.05f)) }
        ui.mainClock.advanceTimeBy(200)
        visible("松开取消跳转")
        visible("已取消")
        ui.onRoot().performTouchInput { up() }
        ui.mainClock.advanceTimeBy(200)
        ui.onNodeWithText("松开取消跳转").assertDoesNotExist()
        ui.onNodeWithText("已取消").assertDoesNotExist()
        ui.onNodeWithText("+15s", substring = true).assertDoesNotExist()
        ui.runOnIdle { model.seekSpan = SEEK_SPAN_DEFAULT }
        // A full-width drag clamps at the end: the popup shows the clamped target and the offset
        // from the kept 22.5 s position, and sits above the bar.
        ui.onRoot().performTouchInput {
            down(Offset(width * 0.05f, height * 0.35f))
            moveBy(Offset(width * 0.4f, 0f))
            moveBy(Offset(width * 0.4f, 0f))
            moveBy(Offset(width * 0.4f, 0f))
        }
        ui.mainClock.advanceTimeBy(200)
        ui.onNodeWithText("+37s", substring = true).assertIsDisplayed()
        val popup = ui.onNodeWithContentDescription("关键帧预览").fetchSemanticsNode().boundsInRoot
        val bar = ui.onNode(seekBar).fetchSemanticsNode().boundsInRoot
        val root = ui.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue(popup.bottom <= bar.top, "preview popup $popup stays above the seek bar $bar")
        assertTrue(kotlin.math.abs(popup.center.x - root.center.x) < 2, "preview popup $popup is centred in $root")
        visible("1:00 / 1:00")
        ui.onRoot().performTouchInput { up() }
        ui.mainClock.advanceTimeBy(400)
        ui.onNodeWithText("+60s", substring = true).assertDoesNotExist()
        // From the end, a leftward swipe clamps at the start.
        ui.onRoot().performTouchInput {
            down(Offset(width * 0.95f, height * 0.35f))
            moveBy(Offset(-width * 0.4f, 0f))
            moveBy(Offset(-width * 0.4f, 0f))
            moveBy(Offset(-width * 0.4f, 0f))
        }
        ui.mainClock.advanceTimeBy(200)
        ui.onNodeWithText("−60s", substring = true).assertIsDisplayed()
        visible("0:00 / 1:00")
        ui.onRoot().performTouchInput { up() }
        ui.mainClock.advanceTimeBy(200)
        ui.onNodeWithText("−60s", substring = true).assertDoesNotExist()
        visible("2 / 3")
    }

    @Test
    fun seekPreviewFollowsVideoAspectAndSizeSetting() {
        // A portrait clip must get a portrait preview window instead of a fixed landscape box.
        val portrait = coast.copy(width = 720, height = 1280)
        assertEquals(1, app.library.ingest(listOf(Item(portrait))))
        ui.onNodeWithContentDescription("刷新").performClick()
        visible("海岸").performTouchInput { click() }
        ui.mainClock.advanceTimeBy(400)
        visible("此设备缺少该视频的播放来源")
        fun previewBounds(): androidx.compose.ui.geometry.Rect {
            ui.onRoot().performTouchInput {
                down(Offset(width * 0.1f, height * 0.35f))
                moveBy(Offset(width * 0.2f, 0f))
            }
            ui.mainClock.advanceTimeBy(200)
            val bounds = ui.onNodeWithContentDescription("关键帧预览").fetchSemanticsNode().boundsInRoot
            ui.onRoot().performTouchInput { up() }
            ui.mainClock.advanceTimeBy(200)
            return bounds
        }
        val medium = previewBounds()
        assertTrue(medium.height > medium.width, "portrait preview stays portrait: $medium")
        ui.runOnIdle { model.previewSize = PreviewSize.LARGE }
        val large = previewBounds()
        assertTrue(large.height > medium.height && large.width > medium.width,
            "large preview grows from $medium to $large")
    }

    @Test
    fun pictureDoubleTapSeeksByZoneWithoutFavoritingAndSpeedOrderPersist() {
        loadCatalog()
        visible("海岸").performTouchInput { click() }
        ui.mainClock.advanceTimeBy(400)
        visible("此设备缺少该视频的播放来源")
        // Right quarter: +10 s. Rapid taps keep adding before a single seek runs.
        ui.mainClock.autoAdvance = false
        try {
        ui.onRoot().performTouchInput {
            doubleClick(Offset(width * 0.9f, height / 2f))
            doubleClick(Offset(width * 0.9f, height / 2f))
        }
        ui.mainClock.advanceTimeByFrame()
        visible("快进 20 秒")
        ui.mainClock.advanceTimeBy(1000)
        ui.onNodeWithText("快进 20 秒").assertDoesNotExist()
        // Left quarter: -10 s; the middle toggles playback. Neither opens the favorite sheet.
        ui.onRoot().performTouchInput { doubleClick(Offset(width * 0.1f, height / 2f)) }
        ui.mainClock.advanceTimeByFrame()
        visible("快退 10 秒")
        ui.mainClock.advanceTimeBy(1000)
        ui.onRoot().performTouchInput { doubleClick(Offset(width * 0.5f, height / 2f)) }
        ui.mainClock.advanceTimeBy(400)
        ui.onNodeWithText("完成").assertDoesNotExist()
        assertTrue(app.library.page(Browse(Filter.FAVORITE)).items.isEmpty(), "double tap must not favorite")
        // Speed and play order are menus, and both survive leaving and reopening the player.
        ui.mainClock.autoAdvance = true
        ui.onNodeWithContentDescription("倍速").performClick()
        ui.onNodeWithText("1.5×").performClick()
        ui.waitUntil(5_000) { app.library.setting("speed") == "1.5" }
        visible("1.5×")
        ui.onNodeWithContentDescription("播放顺序").performClick()
        ui.onNodeWithText("列表循环").performClick()
        ui.waitUntil(5_000) { app.library.setting("repeat") == "LOOP" }
        visible("列表循环")
        assertEquals(PlayRepeat.LOOP, model.playOrder)
        ui.onNodeWithContentDescription("返回").performClick()
        visible("海岸")
        visible("海岸").performTouchInput { click() }
        ui.mainClock.advanceTimeBy(400)
        visible("1.5×")
        visible("列表循环")
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test
    @Config(qualifiers = "w891dp-h411dp-land")
    fun landscapeSideSwipesAdjustVolumeAndBrightnessWhileTheMiddleTogglesFullscreen() {
        loadCatalog()
        visible("海岸").performTouchInput { click() }
        ui.mainClock.advanceTimeBy(400)
        visible("此设备缺少该视频的播放来源")
        // Right third, swipe up: volume. Landscape swipes never change the clip.
        ui.onRoot().performTouchInput {
            swipe(Offset(width * 0.85f, height * 0.75f), Offset(width * 0.85f, height * 0.25f), 400)
        }
        ui.mainClock.advanceTimeBy(100)
        ui.onNode(hasText("音量 ", substring = true)).assertIsDisplayed()
        ui.mainClock.advanceTimeBy(1200)
        ui.onNode(hasText("音量 ", substring = true)).assertDoesNotExist()
        visible("1 / 3")
        // Left third, swipe up: brightness, scoped to this window.
        ui.onRoot().performTouchInput {
            swipe(Offset(width * 0.15f, height * 0.75f), Offset(width * 0.15f, height * 0.25f), 400)
        }
        ui.mainClock.advanceTimeBy(100)
        ui.onNode(hasText("亮度 ", substring = true)).assertIsDisplayed()
        ui.activityRule.scenario.onActivity { assertTrue(it.window.attributes.screenBrightness > 0f) }
        ui.mainClock.advanceTimeBy(1200)
        visible("1 / 3")
        // Middle, swipe down: fullscreen; swipe up: back out.
        ui.onRoot().performTouchInput {
            swipe(Offset(width * 0.5f, height * 0.3f), Offset(width * 0.5f, height * 0.7f), 400)
        }
        ui.mainClock.advanceTimeBy(400)
        ui.onNodeWithContentDescription("退出全屏").assertIsDisplayed()
        ui.onRoot().performTouchInput {
            swipe(Offset(width * 0.5f, height * 0.7f), Offset(width * 0.5f, height * 0.3f), 400)
        }
        ui.mainClock.advanceTimeBy(400)
        ui.onNodeWithContentDescription("全屏").assertIsDisplayed()
        visible("1 / 3")
    }

    @Test
    fun playbackSettingsPersistSeekSpanLongPressOrderSlideAndDiagnostics() {
        visible("我的").performClick()
        visible("浏览与播放").performClick()
        try {
            choose("整条时长")
            ui.waitUntil(5_000) { app.library.setting("seekSpan") == "0" }
            choose("3.0×")
            ui.waitUntil(5_000) { app.library.setting("longPressSpeed") == "3" }
            choose("列表循环")
            ui.waitUntil(5_000) { app.library.setting("repeat") == "LOOP" }
            choose("播放诊断")
            ui.waitUntil(5_000) { app.library.setting("diagnostics") == "1" }
            choose("横屏中间上下滑切换全屏")
            ui.waitUntil(5_000) { app.library.setting("slideFullscreen") == "0" }
            assertEquals(SEEK_SPAN_WHOLE, model.seekSpan)
            assertEquals("3", model.longPressSpeed)
            assertEquals(PlayRepeat.LOOP, model.playOrder)
            assertTrue(model.diagnostics)
            assertTrue(!model.slideFullscreen)
            choose("完成")
            ui.waitUntil(5_000) { ui.onAllNodesWithText("有效播放秒数 · 1 到 300").fetchSemanticsNodes().isEmpty() }
        } finally {
            app.bridge.close()
        }
    }

    @Test
    fun undoDislikeRestoresUnwatchedCard() {
        loadCatalog()
        visible("未看").performClick()
        visible("森林").performTouchInput { longClick() }
        ui.onNode(hasText("不感兴趣") and hasAnySibling(hasText("标为已看")))
            .performScrollTo().assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        visible("撤销")
        ui.onNodeWithText("森林").assertDoesNotExist()
        visible("撤销").performClick()
        visible("森林")
        assertTrue(app.library.page().items.none { it.watched || it.disliked })
    }

    @Test
    fun previewModePersistsAndKeepsWallContent() {
        loadCatalog()
        visible("智能预览").performClick()
        visible("动态封面墙").performClick()
        ui.waitUntil(5_000) { app.library.setting("preview") == "MOTION" }
        ui.onNodeWithText("智能预览").assertDoesNotExist()
        visible("动态封面墙")
        visible("森林")
        visible("动态封面墙").performClick()
        visible("关闭预览").performClick()
        ui.waitUntil(5_000) { app.library.setting("preview") == "OFF" }
        ui.onNodeWithText("动态封面墙").assertDoesNotExist()
        visible("关闭预览")
        visible("森林")
    }

    @Test
    fun appearanceSettingsPersistPreviewSize() {
        visible("我的").performClick()
        visible("外观设置").performClick()
        choose("小")
        ui.waitUntil(5_000) { app.library.setting("previewSize") == "S" }
        assertEquals(PreviewSize.SMALL, model.previewSize)
    }

    @Test
    fun playbackSettingsValidateThresholdAndApplyConcurrency() {
        visible("我的").performClick()
        visible("浏览与播放").performClick()
        try {
            choose("4 列").assertIsSelected()
            for (lanes in listOf(8, 32, 64)) {
                choose("最高 $lanes 路").assertIsSelected()
                visible("当前视频最高并发 · $lanes 路")
                assertEquals(lanes, app.bridge.parallelism)
                ui.waitUntil(5_000) { app.library.setting("lanes") == lanes.toString() }
            }
            val seconds = ui.onNode(hasSetTextAction()).performScrollTo()
            val save = ui.onNodeWithText("完成")
            for (invalid in listOf("", "0", "301")) {
                seconds.performTextReplacement(invalid)
                save.assertIsNotEnabled()
            }
            seconds.performTextReplacement("300")
            save.assertIsEnabled()
            choose("完成")
            visible("4 列 · 有效播放 300 秒标记已看")
            ui.waitUntil(5_000) { app.library.setting("seconds") == "300" }
        } finally {
            app.bridge.close()
        }
    }

    @Test
    fun sharedPostRequiresConfirmationBeforeIngest() {
        ui.mainClock.autoAdvance = false
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "pt://resolve?domain=sample&post=101")
        }
        fun send() {
            ui.runOnIdle { model.share(share) }
            waitForImport()
            visible("将链接加入视频库？")
        }
        send()
        visible("取消").performClick()
        ui.mainClock.advanceTimeByFrame()
        assertTrue(app.library.page().items.isEmpty())
        send()
        visible("加入视频库").performClick()
        waitForImport()
        ui.mainClock.autoAdvance = true
        visible("原消息")
        assertEquals("收到的分享", app.library.page().items.single().video.chatName)
    }

    private fun waitForImport() {
        // Let IO complete before Compose tries to idle the animated progress dialog.
        val vm = model
        ui.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.busy.isEmpty()
        }
        ui.mainClock.advanceTimeBy(100)
    }
}
