package uz.plugin.audio_player.sources

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AudioCacheTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    private val directory by lazy { File(folder.root, "cache") }
    private val store by lazy { AudioCacheStore(directory, maxTotalBytes = 100) }
    private var respond: (Socket) -> Unit = {}

    @Before
    fun startServer() {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader()
                        while (!reader.readLine().isNullOrEmpty()) { /* skip the request */ }
                        respond(socket)
                    }
                } catch (_: IOException) {
                    // The client hung up, or the test closed the server.
                }
            }
        }
    }

    @After
    fun stopServer() = server.close()

    private fun reply(headers: String, body: ByteArray = ByteArray(10) { 1 }, status: String = "200 OK") {
        respond = {
            it.getOutputStream().write("HTTP/1.1 $status\r\nConnection: close\r\n$headers\r\n".toByteArray() + body)
        }
    }

    private fun download(maxFileBytes: Long = 50) = AudioDownload(
        "http://127.0.0.1:${server.localPort}/a?token=secret", null, "key", store, maxFileBytes,
    )

    private fun assertNothingCached(download: AudioDownload) {
        val error = assertThrows(AudioCacheException::class.java) { download.run() }
        assertFalse(error.message!!.contains("secret"))
        assertEquals(emptyList<String>(), directory.list().orEmpty().toList())
    }

    private fun put(key: String, size: Int, ageMs: Long = 0): File {
        val part = store.createPart(key).apply { writeBytes(ByteArray(size)) }
        return store.commit(part, key) { false }.apply { setLastModified(System.currentTimeMillis() - ageMs) }
    }

    @Test
    fun keySeparatesCredentialsButNotUserAgent() {
        val key = AudioCacheStore.key("https://a/b", mapOf("Authorization" to "one", "X" to "1"))
        assertNotEquals(key, AudioCacheStore.key("https://a/b", mapOf("Authorization" to "two", "X" to "1")))
        assertNotEquals(key, AudioCacheStore.key("https://a/b", null))
        assertEquals(
            key,
            AudioCacheStore.key("https://a/b", mapOf("x" to "1", "authorization" to "one", "User-Agent" to "app")),
        )
    }

    @Test
    fun storesACompleteDownload() {
        reply("Content-Type: audio/mpeg\r\nContent-Length: 10\r\n")
        assertArrayEquals(ByteArray(10) { 1 }, download().run().readBytes())
        assertNotNull(store.freshFile("key", 60_000))
        assertNull(store.freshFile("key", 0))
    }

    @Test
    fun rejectsErrorsAndNonAudio() {
        reply("Content-Length: 10\r\n", status = "403 Forbidden")
        assertNothingCached(download())
        reply("Content-Type: text/html\r\nContent-Length: 10\r\n")
        assertNothingCached(download())
        reply("Content-Length: 0\r\n", ByteArray(0))
        assertNothingCached(download())
    }

    @Test
    fun rejectsTooLargeAndLiveResponses() {
        reply("Content-Length: 60\r\n", ByteArray(60))
        assertNothingCached(download())
        reply("Content-Type: audio/mpeg\r\n", ByteArray(60))
        assertNothingCached(download())
        reply("Content-Type: audio/mpeg\r\nicy-name: radio\r\n")
        assertNothingCached(download())
    }

    @Test
    fun aDownloadCancelledMidwayStoresNothing() {
        lateinit var download: AudioDownload
        respond = {
            it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n12345".toByteArray())
            it.getOutputStream().flush()
            download.cancel()
            assertTrue(store.clear())
            it.getOutputStream().write("67890".toByteArray())
        }
        download = download()
        assertNothingCached(download)
    }

    @Test
    fun evictsTheOldestFileThatIsNotInUse() {
        val playing = put("playing", 40, ageMs = 3000)
        store.acquireFresh("playing", 60_000)
        val old = put("old", 40, ageMs = 2000)
        val new = put("new", 40)
        assertTrue(playing.exists())
        assertFalse(old.exists())
        assertTrue(new.exists())
    }

    @Test
    fun aFullCacheKeepsItsFilesAndRecoversWhenThePlayerReleasesThem() {
        val playing = put("playing", 80)
        val idle = put("idle", 10)
        repeat(2) { store.acquireFresh("playing", 60_000) }
        assertThrows(AudioCacheException::class.java) { put("new", 40) }
        assertTrue(playing.exists())
        assertTrue(idle.exists())

        store.release("playing")
        assertThrows(AudioCacheException::class.java) { put("new", 40) }
        store.release("playing")
        assertTrue(put("new", 40).exists())
        assertFalse(playing.exists())
    }

    @Test
    fun aDownloadThatCannotFitIsRefusedBeforeItsBody() {
        put("playing", 80)
        store.acquireFresh("playing", 60_000)
        // The body never comes: reading it would block until the timeout.
        respond = {
            it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 40\r\n\r\n".toByteArray())
            it.getOutputStream().flush()
            Thread.sleep(500)
        }
        val error = assertThrows(AudioCacheException::class.java) { download().run() }
        assertEquals(AudioCacheStore.FULL, error.message)
    }

    @Test
    fun clearEmptiesTheCacheAtOnceAndKeepsLaterFiles() {
        put("old", 10)
        assertTrue(store.clear())
        assertNull(store.freshFile("old", 60_000))
        val later = put("later", 10)
        assertTrue(store.deleteTrash())
        assertEquals(listOf("cache"), folder.root.list().orEmpty().toList())
        assertTrue(later.exists())
    }
}
