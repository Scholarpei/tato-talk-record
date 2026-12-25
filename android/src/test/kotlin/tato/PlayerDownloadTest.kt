package tato

import android.os.Looper
import androidx.compose.ui.test.SemanticsNodeInteraction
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

/** Player download entry point and missing-source handling. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class PlayerDownloadTest {
    @get:Rule
    val ui = createAndroidComposeRule<MainActivity>()

    private val app get() = ui.activity.application as RecordApp
    private val model get() = ViewModelProvider(ui.activity)[LibraryViewModel::class.java]
    private val coast = Video("test", "A", "甲群", "101", 400, caption = "海岸", mediaId = "X", duration = 60_000)

    private fun visible(text: String): SemanticsNodeInteraction {
        val node = ui.onNodeWithText(text)
        ui.waitUntil(5_000) { node.isDisplayed() }
        return node.assertIsDisplayed()
    }

    @Before
    fun awaitEmptyLibrary() {
        assertTrue(model.app === app, "ViewModel retained an earlier Application")
        visible("添加你的第一组视频")
    }

    @After
    fun closeLibrary() {
        val library = app.library
        val store = ui.activity.viewModelStore
        ui.activityRule.scenario.close()
        store.clear()
        shadowOf(Looper.getMainLooper()).idle()
        library.close()
    }

    private fun loadCatalog() {
        assertEquals(1, app.library.ingest(listOf(Item(coast))))
        ui.onNodeWithContentDescription("刷新").performClick()
        visible("海岸")
    }

    @Test
    fun playerOffersDownloadAndExplainsWhenNoSourceIsAvailable() {
        loadCatalog()
        visible("海岸").performTouchInput { click() }
        ui.mainClock.advanceTimeBy(400)
        visible("此设备缺少该视频的播放来源")
        ui.onNodeWithContentDescription("下载").assertIsDisplayed().performClick()
        visible("当前视频没有可下载的来源")
    }
}
