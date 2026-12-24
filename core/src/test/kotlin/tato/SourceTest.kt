package tato

import java.io.ByteArrayInputStream
import java.net.InetAddress
import kotlin.test.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

class SourceTest {
    @Test fun publicAddressCheckRejectsPrivateAndLoopback() {
        for (address in listOf("127.0.0.1", "10.0.0.1", "192.168.1.1", "169.254.169.254",
                "::1", "fc00::1", "fe80::1")) {
            assertFalse(isPublicAddress(InetAddress.getByName(address)), address)
        }
        assertTrue(isPublicAddress(InetAddress.getByName("1.1.1.1")))
        assertTrue(isPublicAddress(InetAddress.getByName("2606:4700:4700::1111")))
    }

    @Test fun exportHandlesLargeIdsCaptionsAndAttachments() {
        val rows = mutableListOf<Item>()
        val input = """
          {"chats":{"list":[{"name":"风景","id":4123456789,"messages":[
             {"id":11,"text":"ignored","date":1730000000},
             {"id":12,"date_unixtime":"1730000000","text":["海",{"text":"岸"}],
              "attachments":[{"file":"a.mp4","file_size":3400000000,"duration_seconds":6},
                             {"file":"b.webm","width":600,"height":800}]},
             {"id":13,"video_url":"http://insecure.invalid/video.mp4","thumbnail":"file:///tmp/example.jpg"}
          ]}]}}
        """.trimIndent()
        val result = CatalogImport.read(input.byteInputStream(), "personal") { rows.addAll(it) }
        assertEquals(3, result.messages)
        assertEquals(3, result.videos)
        assertEquals(3400000000L, rows[0].video.size)
        assertEquals("海岸", rows[0].video.caption)
        assertEquals("风景", rows[0].video.chatName)
        assertEquals(6000L, rows[0].video.duration)
        assertNotEquals(rows[0].video.rowId, rows[1].video.rowId)
        assertEquals("", rows[2].url)
        assertEquals("", rows[2].poster)
    }

    @Test fun jsonLinesAndCliTextDoNotInventIdentity() {
        val input = """
          {"id":1,"real_id":35,"peer":"group_8","date":"2026-12-22 19:12:01","media":"[视频] same.mp4"}
          {"id":1,"real_id":35,"peer":"group_9","date":"2026-12-22 19:12:01","media":"[视频] same.mp4"}
          {"id":2,"real_id":36,"peer":"group_9","date":1730000000,"text":"not a video"}
        """.trimIndent()
        val pages = mutableListOf<List<Item>>()
        CatalogImport.read(ByteArrayInputStream(input.toByteArray()), "import") { pages.add(it) }
        val rows = pages.single()
        assertEquals(2, rows.size)
        assertNotEquals(rows[0].video.fileId, rows[1].video.fileId)
        assertEquals("35", rows[0].video.message)
        assertTrue(rows[0].video.sent > 0)
        assertEquals("", rows[0].url)
    }

    @Test fun pagesAdvanceThroughEmptyVideoPagesAndStopAtLoop() {
        val saved = mutableListOf<String?>()
        scanPages(null, { false }, { cursor ->
            HistoryPage(emptyList(), if (cursor == null) "2" else null, cursor == "2")
        }) { saved.add(it.next) }
        assertEquals(listOf("2", null), saved)
        assertFailsWith<IllegalStateException> {
            scanPages("4", { false }, { HistoryPage(emptyList(), "4", false) }) { error("invalid commit") }
        }
    }

    @Test fun interruptedImportResumesAtCommittedPagesAndNewExportReplacesCheckpoint() {
        val payload = (1..320).joinToString("\n") { n ->
            """{"id":$n,"peer":"group_a","media":"[视频] $n.mp4","date":1730000000}"""
        }
        val stats = CatalogImport.inspect(payload.byteInputStream(), "test")
        val selection = setOf(stats.dialogs.single().id)
        Library(":memory:").use { db ->
            var stop = false
            assertFailsWith<java.util.concurrent.CancellationException> {
                CatalogImport.index(db, payload.byteInputStream(), "test", stats, selection, 0,
                    cancelled = { stop }) { status -> stop = status.scanned >= 128 }
            }
            assertEquals(128, db.dialogs().single().total)
            assertEquals(192, CatalogImport.index(db, payload.byteInputStream(), "test", stats, selection, 0))
            assertEquals(320, db.dialogs().single().total)
            assertEquals(0, CatalogImport.index(db, payload.byteInputStream(), "test", stats, selection, 0))
            val replacement = payload.replace("\"id\":1,", "\"id\":321,")
            val updated = CatalogImport.inspect(replacement.byteInputStream(), "test")
            assertNotEquals(stats.digest, updated.digest)
            assertEquals(1, CatalogImport.index(db, replacement.byteInputStream(), "test", updated, selection, 0))
        }
    }

    @Test fun officialBotShapesAndScopedMedia() {
        MockWebServer().use { server ->
            server.start()
            val client = TatoBot("testbot", server.url("/"), OkHttpClient())
            server.enqueue(MockResponse().setBody("""{"ok":true,"result":{"id":77,"first_name":"Library"}}"""))
            server.enqueue(MockResponse().setBody("""
              {"ok":true,"result":[
                {"update_id":11,"message":{"message_id":1,"date":1730000000,"chat":{"id":1,"type":2,"title":"风景"},"video":{"duration":22,"file_id":"a","thumb":{"file_id":"p"}}}},
                {"update_id":12,"message":{"message_id":2,"date":1730000001,"chat":{"id":2,"type":3},"document":{"file_name":"a.mp4","file_id":"a","duration":22}}},
                {"update_id":13,"message":{"message_id":3,"text":"private text"}}
              ]}
            """.trimIndent()))
            val batch = client.updates("bot:77")
            assertEquals(3, batch.count)
            assertEquals(2, batch.items.size)
            assertEquals(batch.items.first().video.fileId, batch.items.last().video.fileId)
            assertEquals("p", batch.items.first().video.thumbId)
            server.enqueue(MockResponse().setBody("""{"ok":true,"result":{"url":"/files/a"}}"""))
            assertEquals(server.url("/files/a").toString(), client.file("a"))
            server.enqueue(MockResponse().setBody("""{"ok":true,"result":{"url":"https://wrong.invalid/testbot"}}"""))
            val failure = assertFailsWith<BotFailure> { client.file("a") }
            assertFalse(failure.message!!.contains("testbot"))
        }
    }
}
