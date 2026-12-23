package tato

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.LocalContentColor
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.Density
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class DesktopRenderTest {
    @Test fun leavingPlayerReconcilesSavedQueueWithoutLosingOtherLists() = runBlocking {
        val work = Files.createTempDirectory("tato-queue").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            DesktopStore(work).use { store ->
                val db = store.library
                val first = Video("test", "a", "群", "1", 2)
                val second = first.copy(message = "2", sent = 1)
                db.ingest(listOf(Item(first), Item(second)))
                val trip = db.saveList("旅行", include = listOf(first.fileId, second.fileId))
                val night = db.saveList("夜晚", include = listOf(first.fileId))
                val vm = DesktopLibrary(store, scope)
                vm.filter = Browse(Filter.FAVORITE, listId = trip)
                vm.cards.addAll(db.page(vm.filter).items)
                vm.playerIndex = 0
                vm.saveMemberships(listOf(vm.cards.first()), mapOf(trip to false))
                assertEquals(2, vm.cards.size)
                assertTrue(vm.cards.first().favorite)
                vm.leavePlayer()
                assertEquals(listOf(second.fileId), vm.cards.map { it.video.fileId })
                assertEquals(setOf(night), db.savedIn(first.fileId))
                assertEquals(2, db.page(Browse(Filter.FAVORITE)).items.size)
                scope.coroutineContext.job.cancelAndJoin()
            }
        } finally {
            scope.cancel()
            work.listFiles().orEmpty().forEach { it.delete() }
            work.delete()
        }
    }

    @Test fun renderLibraryAtTwoDensities() {
        val work = Files.createTempDirectory("tato-render").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopStore(work).use { store ->
                val vm = DesktopLibrary(store, scope)
                store.library.ingest((1..12).map { n ->
                    Item(Video("demo", "test", "城市摄影", n.toString(), 1700000000000 - n * 300000L,
                        caption = "城市印象 · " + n, duration = 9000 + n * 4000L, width = 1280, height = if (n % 3 == 0) 1600 else 720))
                })
                val list = store.library.saveList("周末", include = listOf(store.library.page().items.first().video.fileId))
                vm.overview = store.library.favorites()
                vm.dialogs = store.library.dialogs()
                vm.cards.addAll(store.library.page().items)
                val focus = FocusRequester()
                for ((width,height) in listOf(1024 to 720,1366 to 768)) {
                    val scene = ImageComposeScene(width, height, Density(1f)) {
                        MaterialTheme(colorScheme = darkColorScheme(primary = Cyan, background = Back, surface = Side,
                            secondaryContainer = Panel, onSurface = MainText)) {
                            CompositionLocalProvider(LocalContentColor provides MainText) {
                                DesktopWall(vm, null, focus) {}
                            }
                        }
                    }
                    try {
                        val bitmap = scene.render(0L)
                        val png = bitmap.encodeToData()!!.bytes
                        assertTrue(png.size > 8000)
                        val output = File("build/reports/desktop-wall-" + width + ".png")
                        output.parentFile.mkdirs()
                        output.writeBytes(png)
                    } finally { scene.close() }
                }
                assertTrue(vm.lists.any { it.id == list && it.count == 1 })
            }
        } finally {
            scope.cancel()
            work.listFiles().orEmpty().forEach { it.delete() }
            work.delete()
        }
    }
}
