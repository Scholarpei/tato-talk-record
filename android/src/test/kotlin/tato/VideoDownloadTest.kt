package tato

import android.content.ContentValues
import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VideoDownloadTest {
    private class FileSink(private val file: File) : DownloadSink {
        override fun open(total: Long): OutputStream = file.outputStream()
        override fun commit() = Unit
        override fun abandon() {
            file.delete()
        }
    }

    /** Minimal range server used by the shared cache under the loopback bridge. */
    private class RangeServer(private val bytes: ByteArray, private val delayMs: Long = 0) : Closeable {
        private val server = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        private val gate = Semaphore(1)
        val url: String get() = "http://127.0.0.1:${server.localPort}/clip.mp4"

        init {
            thread(isDaemon = true, name = "download-range-server") {
                while (running.get()) {
                    val socket = try {
                        server.accept()
                    } catch (_: IOException) {
                        break
                    }
                    thread(isDaemon = true) { serve(socket) }
                }
            }
        }

        private fun serve(socket: Socket) {
            socket.use {
                it.soTimeout = 10_000
                val reader = BufferedReader(InputStreamReader(it.getInputStream(), Charsets.US_ASCII))
                reader.readLine() ?: return
                var range: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", true)) range = line.substringAfter(':').trim()
                }
                val output = it.getOutputStream()
                val match = Regex("""bytes=(\d+)-(\d*)""").find(range.orEmpty())
                gate.acquire()
                try {
                    if (delayMs > 0) Thread.sleep(delayMs)
                    if (match == null) {
                        output.write(
                            ("HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\nContent-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
                        )
                        output.write(bytes)
                    } else {
                        val start = match.groupValues[1].toLong()
                        val end = match.groupValues[2].toLongOrNull() ?: (bytes.size - 1L)
                        val last = end.coerceAtMost(bytes.size - 1L)
                        val length = (last - start + 1).toInt()
                        output.write(
                            ("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$last/${bytes.size}\r\n" +
                                "Content-Type: video/mp4\r\nContent-Length: $length\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
                        )
                        output.write(bytes, start.toInt(), length)
                    }
                    output.flush()
                } finally {
                    gate.release()
                }
            }
        }

        override fun close() {
            running.set(false)
            server.close()
        }
    }

    @Test
    fun downloadNameSanitizesCharactersAndFallsBackToMp4() {
        val hostile = Video(
            "test", "A", "甲群", "1", 1,
            fileName = "a:b*c?d\"e<f>g|h/i\\j.mp4", size = 10
        )
        assertEquals("a_b_c_d_e_f_g_h_i_j.mp4", downloadName(hostile))

        val noExtension = Video("test", "A", "甲群", "2", 1, fileName = "  海边 视频  ", size = 10)
        assertEquals("海边 视频.mp4", downloadName(noExtension))

        val blank = Video("test", "A", "甲群", "3", 1, size = 10)
        assertTrue(downloadName(blank).endsWith(".mp4"))

        val webm = Video("test", "A", "甲群", "4", 1, fileName = "clip.WEBM", size = 10)
        assertEquals("clip.webm", downloadName(webm))

        val flv = Video("test", "A", "甲群", "5", 1, fileName = "source.flv", size = 10)
        assertEquals("source.flv", downloadName(flv))
        assertEquals("video/x-flv", downloadMimeType(downloadName(flv)))
        assertEquals("video/x-matroska", downloadMimeType("clip.mkv"))
    }

    @Test
    fun downloadsThroughTheSharedBlockCacheAndReportsCompletion() {
        val bytes = ByteArray(BLOCK * 3 + 1234) { (it % 251).toByte() }
        val server = RangeServer(bytes)
        val cacheDir = createTempDirectory("tato-download-cache").toFile()
        val cache = RangeCache(cacheDir, capacity = 64L * 1024 * 1024)
        val bridge = Bridge(cache)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val output = File(createTempDirectory("tato-download-out").toFile(), "clip.mp4")
        val downloads = VideoDownloads(
            RuntimeEnvironment.getApplication(),
            { bridge },
            scope,
            notify = {}
        ).apply { sinkFactory = { FileSink(output) } }
        val video = Video(
            "test", "A", "甲群", "1", 1,
            fileName = "clip.mp4", size = bytes.size.toLong()
        )
        try {
            downloads.start(video, server.url)
            val deadline = System.currentTimeMillis() + 15_000
            while (downloads.state(video.fileId)?.status.let { it != DownloadStatus.DONE && it != DownloadStatus.FAILED } &&
                System.currentTimeMillis() < deadline
            ) Thread.sleep(25)
            val state = downloads.state(video.fileId)
            assertEquals(DownloadStatus.DONE, state?.status, "state=$state")
            assertEquals(bytes.size.toLong(), state?.received)
            assertContentEquals(bytes, output.readBytes())
            assertTrue(cache.covers(video), "downloaded blocks must remain available to playback")
        } finally {
            scope.cancel()
            bridge.close()
            cache.close()
            server.close()
            cacheDir.deleteRecursively()
            output.delete()
        }
    }

    @Test
    fun cancelRemovesThePendingDestination() {
        val bytes = ByteArray(BLOCK * 4) { (it % 251).toByte() }
        val server = RangeServer(bytes, delayMs = 400)
        val cacheDir = createTempDirectory("tato-download-cancel").toFile()
        val cache = RangeCache(cacheDir, capacity = 64L * 1024 * 1024)
        val bridge = Bridge(cache)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val output = File(createTempDirectory("tato-download-cancel-out").toFile(), "clip.mp4")
        val downloads = VideoDownloads(
            RuntimeEnvironment.getApplication(),
            { bridge },
            scope,
            notify = {}
        ).apply { sinkFactory = { FileSink(output) } }
        val video = Video(
            "test", "A", "甲群", "1", 1,
            fileName = "clip.mp4", size = bytes.size.toLong()
        )
        try {
            downloads.start(video, server.url)
            val deadline = System.currentTimeMillis() + 5_000
            while ((downloads.state(video.fileId)?.received ?: 0) <= 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            assertTrue((downloads.state(video.fileId)?.received ?: 0) > 0, "download must start writing")
            downloads.cancel(video.fileId)
            val cancelDeadline = System.currentTimeMillis() + 5_000
            while (downloads.state(video.fileId) != null && System.currentTimeMillis() < cancelDeadline) {
                Thread.sleep(20)
            }
            assertNull(downloads.state(video.fileId))
            assertFalse(output.exists(), "cancelled download must remove its pending destination")
        } finally {
            scope.cancel()
            bridge.close()
            cache.close()
            server.close()
            cacheDir.deleteRecursively()
            output.delete()
        }
    }

    @Test
    fun togglingCompletedDownloadDoesNotDownloadAgain() {
        val bytes = ByteArray(4096) { (it % 251).toByte() }
        val server = RangeServer(bytes)
        val cacheDir = createTempDirectory("tato-download-repeat").toFile()
        val cache = RangeCache(cacheDir, capacity = 64L * 1024 * 1024)
        val bridge = Bridge(cache)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val output = File(createTempDirectory("tato-download-repeat-out").toFile(), "clip.mp4")
        var opens = 0
        var saved = true
        val notices = mutableListOf<String>()
        val downloads = VideoDownloads(
            RuntimeEnvironment.getApplication(),
            { bridge },
            scope,
            notify = { notices.add(it) }
        ).apply {
            sinkFactory = {
                opens++
                FileSink(output)
            }
            savedChecker = { saved }
        }
        val video = Video("test", "A", "甲群", "1", 1, fileName = "clip.mp4", size = bytes.size.toLong())
        try {
            downloads.toggle(video, server.url)
            val deadline = System.currentTimeMillis() + 15_000
            while (downloads.state(video.fileId)?.status == DownloadStatus.RUNNING &&
                System.currentTimeMillis() < deadline
            ) Thread.sleep(25)
            assertEquals(DownloadStatus.DONE, downloads.state(video.fileId)?.status)
            downloads.toggle(video, server.url)
            Thread.sleep(100)
            assertEquals(1, opens)
            val album = RuntimeEnvironment.getApplication().mediaAlbum
            assertEquals("已在相册「$album」中", notices.last())

            saved = false
            downloads.toggle(video, server.url)
            val redownloadDeadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < redownloadDeadline) {
                if (opens >= 2 && downloads.state(video.fileId)?.status == DownloadStatus.DONE) break
                Thread.sleep(25)
            }
            assertEquals(2, opens)
        } finally {
            scope.cancel()
            bridge.close()
            cache.close()
            server.close()
            cacheDir.deleteRecursively()
            output.delete()
        }
    }

    @Test
    fun refreshExistingMarksSavedFilesAndClearsStaleDoneState() {
        val bytes = ByteArray(4096) { (it % 251).toByte() }
        val cacheDir = createTempDirectory("tato-download-existing").toFile()
        val cache = RangeCache(cacheDir, capacity = 64L * 1024 * 1024)
        val bridge = Bridge(cache)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val output = File(createTempDirectory("tato-download-existing-out").toFile(), "clip.mp4")
        var saved = true
        var opens = 0
        val downloads = VideoDownloads(
            RuntimeEnvironment.getApplication(),
            { bridge },
            scope,
            notify = {}
        ).apply {
            sinkFactory = { opens++; FileSink(output) }
            savedChecker = { saved }
        }
        val video = Video("test", "A", "甲群", "1", 1, fileName = "clip.mp4", size = bytes.size.toLong())
        try {
            downloads.refreshExisting(video)
            val deadline = System.currentTimeMillis() + 5_000
            while (downloads.state(video.fileId)?.status != DownloadStatus.DONE &&
                System.currentTimeMillis() < deadline
            ) Thread.sleep(20)
            assertEquals(DownloadStatus.DONE, downloads.state(video.fileId)?.status)
            downloads.toggle(video, "http://127.0.0.1:1/unused.mp4")
            Thread.sleep(100)
            assertEquals(0, opens)

            saved = false
            downloads.refreshExisting(video)
            val clearDeadline = System.currentTimeMillis() + 5_000
            while (downloads.state(video.fileId) != null && System.currentTimeMillis() < clearDeadline) {
                Thread.sleep(20)
            }
            assertNull(downloads.state(video.fileId))
        } finally {
            scope.cancel()
            bridge.close()
            cache.close()
            cacheDir.deleteRecursively()
            output.delete()
        }
    }

    @Test
    fun mediaStoreRecordsPersistAcrossInstancesAndAdoptUnrecordedAlbumFiles() {
        val context = RuntimeEnvironment.getApplication()
        val bytes = ByteArray(8192) { (it % 251).toByte() }
        val server = RangeServer(bytes)
        val cacheDir = createTempDirectory("tato-download-persist").toFile()
        val cache = RangeCache(cacheDir, capacity = 64L * 1024 * 1024)
        val bridge = Bridge(cache)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val video = Video(
            "test", "persist", "下载测试", "persist-1", 1,
            fileName = "persisted-sample.mp4", size = bytes.size.toLong()
        )
        val provider = InMemoryMediaStore()
        ShadowContentResolver.registerProviderInternal("media", provider)
        val prefs = context.getSharedPreferences("video-downloads", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val first = VideoDownloads(context, { bridge }, scope, notify = {})
        var savedUri: Uri? = null
        try {
            first.start(video, server.url)
            val downloadDeadline = System.currentTimeMillis() + 15_000
            while (first.state(video.fileId)?.status != DownloadStatus.DONE &&
                first.state(video.fileId)?.status != DownloadStatus.FAILED &&
                System.currentTimeMillis() < downloadDeadline
            ) Thread.sleep(20)
            assertEquals(DownloadStatus.DONE, first.state(video.fileId)?.status)
            assertEquals(null, first.state(video.fileId)?.message)
            val stored = prefs.getString(video.fileId, null)
            assertTrue(stored != null && stored.endsWith("\n${video.size}"), "stored=$stored")
            val uri = Uri.parse(stored!!.substringBefore('\n'))
            savedUri = uri
            val row = provider.valuesOf(uri)
            assertEquals(0, row?.getAsInteger(MediaStore.Video.Media.IS_PENDING))
            assertEquals(bytes.size.toLong(), row?.getAsLong(MediaStore.Video.Media.SIZE))

            val restarted = VideoDownloads(context, { bridge }, scope, notify = {})
            restarted.refreshExisting(video)
            val restartDeadline = System.currentTimeMillis() + 5_000
            while (restarted.state(video.fileId)?.status != DownloadStatus.DONE &&
                System.currentTimeMillis() < restartDeadline
            ) Thread.sleep(20)
            assertEquals(DownloadStatus.DONE, restarted.state(video.fileId)?.status)

            prefs.edit().remove(video.fileId).commit()
            restarted.refreshExisting(video)
            val adoptDeadline = System.currentTimeMillis() + 5_000
            while (prefs.getString(video.fileId, null) == null &&
                System.currentTimeMillis() < adoptDeadline
            ) Thread.sleep(20)
            assertEquals(DownloadStatus.DONE, restarted.state(video.fileId)?.status)
            assertEquals("$uri\n${video.size}", prefs.getString(video.fileId, null))

            context.contentResolver.delete(uri, null, null)
            restarted.refreshExisting(video)
            val deleteDeadline = System.currentTimeMillis() + 5_000
            while (restarted.state(video.fileId) != null && System.currentTimeMillis() < deleteDeadline) {
                Thread.sleep(20)
            }
            assertNull(restarted.state(video.fileId))
            assertNull(prefs.getString(video.fileId, null))
        } finally {
            savedUri?.let { context.contentResolver.delete(it, null, null) }
            prefs.edit().clear().commit()
            scope.cancel()
            bridge.close()
            cache.close()
            server.close()
            cacheDir.deleteRecursively()
            provider.cleanup()
        }
    }

    private class InMemoryMediaStore : android.content.ContentProvider() {
        private val nextId = java.util.concurrent.atomic.AtomicLong(5000)
        private val rows = java.util.concurrent.ConcurrentHashMap<Long, ContentValues>()
        private val dir = createTempDirectory("tato-fake-mediastore").toFile()

        fun cleanup() {
            dir.deleteRecursively()
        }

        override fun onCreate(): Boolean = true
        override fun getType(uri: Uri): String = "video/mp4"

        fun valuesOf(uri: Uri): ContentValues? = rows[ContentUris.parseId(uri)]?.let { row ->
            ContentValues(row).apply {
                put(MediaStore.Video.Media.SIZE, backingFile(ContentUris.parseId(uri)).length())
            }
        }

        private fun backingFile(id: Long) = File(dir, "$id.bin")

        override fun insert(uri: Uri, values: ContentValues?): Uri {
            val id = nextId.getAndIncrement()
            rows[id] = ContentValues(values)
            val inserted = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
            backingFile(id).createNewFile()
            org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication().contentResolver)
                .registerOutputStreamSupplier(inserted) { backingFile(id).outputStream() }
            return inserted
        }

        override fun update(
            uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
        ): Int {
            if (values == null) return 0
            val id = runCatching { ContentUris.parseId(uri) }.getOrNull() ?: return 0
            val row = rows[id] ?: return 0
            row.putAll(values)
            return 1
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            val id = runCatching { ContentUris.parseId(uri) }.getOrNull() ?: return 0
            backingFile(id).delete()
            return if (rows.remove(id) != null) 1 else 0
        }

        override fun openFile(uri: Uri, mode: String): android.os.ParcelFileDescriptor {
            val file = backingFile(ContentUris.parseId(uri))
            return android.os.ParcelFileDescriptor.open(
                file, android.os.ParcelFileDescriptor.parseMode(mode)
            )
        }

        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?
        ): Cursor {
            val itemId = runCatching { ContentUris.parseId(uri) }.getOrNull()
            val matches = rows.entries.filter { (id, row) ->
                val idOk = itemId == null || itemId == id
                val nameOk = selection?.contains("${MediaStore.Video.Media.DISPLAY_NAME}=?") != true ||
                    row.getAsString(MediaStore.Video.Media.DISPLAY_NAME) == selectionArgs?.firstOrNull()
                val pendingOk = selection?.contains("${MediaStore.Video.Media.IS_PENDING}=0") != true ||
                    (row.getAsInteger(MediaStore.Video.Media.IS_PENDING) ?: 0) == 0
                idOk && nameOk && pendingOk
            }.sortedByDescending { it.key }
            val columns = projection ?: arrayOf(MediaStore.Video.Media._ID)
            val cursor = MatrixCursor(columns)
            for ((id, row) in matches) {
                cursor.addRow(Array<Any?>(columns.size) { index ->
                    when (columns[index]) {
                        MediaStore.Video.Media._ID -> id
                        MediaStore.Video.Media.SIZE -> backingFile(id).length()
                        MediaStore.Video.Media.IS_PENDING -> row.getAsInteger(MediaStore.Video.Media.IS_PENDING) ?: 0
                        else -> row.getAsString(columns[index])
                    }
                })
            }
            return cursor
        }
    }
}
