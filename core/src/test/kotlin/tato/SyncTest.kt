package tato

import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.*
import org.junit.Assume.assumeTrue

class SyncTest {
    @Test fun encryptedPayloadIsBoundToOperationAndKey() {
        Library(":memory:").use { library ->
            library.ingest(listOf(Item(Video("user", "a", "敏感标题", "1", 3), "https://invalid.local/?local-only")))
            val change = library.pending().single()
            val cipher = LibraryCipher(newLibraryKey())
            val envelope = library.sealed(change, cipher)
            assertEquals(envelope, library.sealed(change, cipher))
            assertFalse(envelope.blob.contains("敏感标题"))
            assertEquals(change, cipher.open(envelope).change)
            assertFails { cipher.open(envelope.copy(kind = "user")) }
            assertFails { LibraryCipher(newLibraryKey()).open(envelope) }
        }
    }

    @Test fun twoRealClientsAndServer() {
        val ext = if (System.getProperty("os.name").startsWith("Windows")) ".exe" else ""
        val exe = File("../server/target/debug/tato-sync$ext").absoluteFile
        assumeTrue("Build server first", exe.isFile)
        val base = Files.createTempDirectory("sync-e2e").toFile()
        val port = ServerSocket(0).use { it.localPort }
        val host = "127.0.0.1:$port"
        fun start(vararg args: String): Process = ProcessBuilder(
            exe.absolutePath, "--data", base.path, *args
        ).apply {
            environment().keys.removeAll { it.startsWith("TATO_") }
            redirectError(ProcessBuilder.Redirect.INHERIT)
        }.start()
        fun code(): String {
            val child = start("pair", "--admin")
            val code = child.inputStream.bufferedReader().readLine()
            check(child.waitFor(10, TimeUnit.SECONDS) && child.exitValue() == 0)
            return code
        }
        val server = start("serve", "--bind", host)
        try {
            check(server.inputStream.bufferedReader().readLine().contains("Listening"))
            val key = newLibraryKey()
            val endpoint = "http://$host"
            Library(":memory:").use { a ->
                Library(":memory:").use { b ->
                    val phonePairing = SyncClient.pair(a, endpoint, code(), key, "Android")
                    val winPairing = SyncClient.pair(b, endpoint, code(), key, "Windows")
                    val phone = SyncClient(a, phonePairing)
                    val win = SyncClient(b, winPairing)
                    val items = (1..150).map { i ->
                        Item(Video("personal", "A", "示例对话", i.toString(), i.toLong(),
                            mediaId = "media$i", caption = "本地目录 $i"), "https://example.invalid/not-synced")
                    }
                    a.ingest(items)
                    repeat(140) { i -> a.act(listOf(items[i].video.fileId), Action.WATCH) }
                    assertEquals(143L, phone.sync())
                    assertEquals(143L, win.sync())
                    val night = a.saveList("Night", include = listOf(items.first().video.fileId))
                    val travel = b.saveList("Travel", include = listOf(items.first().video.fileId))
                    phone.sync()
                    win.sync()
                    phone.sync()
                    assertEquals(setOf(night, travel), b.savedIn(items.first().video.fileId))
                    assertEquals(1, a.page(Browse(Filter.FAVORITE)).items.size)
                    a.changeLists(listOf(items.first().video.fileId), mapOf(night to false, travel to false))
                    phone.sync()
                    win.sync()
                    assertEquals(10, b.page(Browse(Filter.FRESH)).items.size)
                    assertFalse(b.page().items.first().playable)
                    val video = items[3].video
                    val stale = a.session(video)
                    b.act(listOf(video.fileId), Action.RESET)
                    b.act(listOf(video.fileId), Action.FAVORITE)
                    win.sync()
                    a.record(Event(Action.PROGRESS, video.fileId, 300, stale.epoch, true, session = stale.id,
                        elapsed = 25000, position = 25000))
                    phone.sync()
                    win.sync()
                    assertFalse(b.watched(video.fileId))
                    assertEquals(video.fileId, a.page(Browse(Filter.FAVORITE)).items.single().video.fileId)
                    // ID-05: both clients discover the same origin offline.
                    val origin = Video("tato:test", "chat_1", "共享", "1", 500, mediaId = "doc-A",
                        size = 500_000, duration = 16_000)
                    val copy = origin.copy(chat = "chat_2", chatName = "重传", mediaId = "doc-B")
                    a.ingest(listOf(Item(origin, "content://local")))
                    a.act(listOf(origin.fileId), Action.WATCH)
                    b.ingest(listOf(Item(origin)))
                    b.act(listOf(origin.fileId), Action.FAVORITE)
                    b.ingest(listOf(Item(copy)))
                    b.record(Event(Action.PROGRESS, copy.fileId, 1001, session = "desktop", position = 3500,
                        elapsed = 3500, origin = copy.rowId))
                    a.storeFingerprints(listOf(Fingerprint(origin.fileId, "sha256", digest("bytes"),
                        origin.rowId, origin.size, "0+500000")))
                    b.storeFingerprints(listOf(Fingerprint(copy.fileId, "sha256", digest("bytes"),
                        copy.rowId, copy.size, "0+500000")))
                    phone.sync()
                    win.sync()
                    phone.sync()
                    val fixture = Browse(dialogs = setOf(origin.dialogId, copy.dialogId))
                    for (client in listOf(a, b)) {
                        val merged = client.page(fixture).items.single()
                        assertEquals(2, merged.sources)
                        assertTrue(merged.favorite && merged.watched)
                        assertEquals(3500L, merged.position)
                        assertEquals(1, client.sources(origin.fileId).count { it.origin == origin.origin })
                    }
                    assertTrue(b.item(origin.rowId)?.url.isNullOrBlank())
                    // ID-06: a group operation and a concurrent split both
                    // survive server sequencing and repeated empty sync rounds.
                    a.act(listOf(origin.fileId), Action.LATER)
                    b.relate(origin.fileId, copy.fileId, false)
                    win.sync()
                    phone.sync()
                    win.sync()
                    val head = phone.sync()
                    assertEquals(head, win.sync())
                    assertEquals(0L, b.backlog())
                    assertEquals(a.relationEvidence(), b.relationEvidence())
                    for (client in listOf(a, b)) {
                        val split = client.page(fixture).items.associateBy { it.video.fileId }
                        assertEquals(2, split.size)
                        assertTrue(split.values.all { it.later })
                        val first = split.getValue(origin.fileId)
                        val second = split.getValue(copy.fileId)
                        assertTrue(first.favorite && first.watched)
                        assertFalse(second.favorite || second.watched)
                        assertEquals(0L, first.position)
                        assertEquals(3500L, second.position)
                        assertTrue(client.candidates().none { it.first.account == origin.account })
                    }
                    assertEquals(2, phone.devices().size)
                    // A paired device can persist a well-formed base64 blob that
                    // no client can decrypt. The server accepts it; the client
                    // must quarantine it and keep syncing later operations.
                    val poison = """{"generation":"${phonePairing.generation}","records":""" +
                        """[{"id":"poison","kind":"user","blob":"${"A".repeat(64)}","seq":0}]}"""
                    val connection = URL("$endpoint/v1/operations").openConnection() as HttpURLConnection
                    connection.requestMethod = "POST"
                    connection.setRequestProperty("Authorization", "Bearer ${phonePairing.token}")
                    connection.setRequestProperty("Content-Type", "application/json")
                    connection.doOutput = true
                    connection.outputStream.use { it.write(poison.toByteArray()) }
                    assertEquals(200, connection.responseCode)
                    connection.inputStream.use { it.readBytes() }
                    val laterVideo = items[5].video
                    a.act(listOf(laterVideo.fileId), Action.WATCH)
                    phone.sync()
                    win.sync()
                    assertEquals(1, b.quarantined().size)
                    assertEquals(0L, b.backlog())
                    assertTrue(b.watched(laterVideo.fileId))
                    phone.revoke(b.device)
                    assertFails { win.sync() }
                    assertEquals(0L, a.backlog())
                }
            }
        } finally {
            server.destroyForcibly()
            server.waitFor(5, TimeUnit.SECONDS)
            for (file in listOf("directory.sqlite", "directory.sqlite-shm", "directory.sqlite-wal")) {
                base.resolve(file).delete()
            }
            base.resolve("local").listFiles().orEmpty().forEach { it.delete() }
            base.resolve("local").delete()
            base.delete()
        }
    }
}
