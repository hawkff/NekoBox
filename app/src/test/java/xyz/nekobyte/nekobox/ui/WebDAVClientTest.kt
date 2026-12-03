package xyz.nekobyte.nekobox.ui

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.preference.KeyValuePair
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.ImportTooLargeException
import xyz.nekobyte.nekobox.ktx.MAX_BACKUP_BYTES
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WebDAVClientTest {

    private class Seen(val method: String, val url: String, val authorization: String?, val ifNoneMatch: String?, val body: ByteArray)

    /** A WebDAV server in an interceptor: answers by method and path, records every request, opens no socket. */
    private class FakeServer(val answer: (Request) -> Pair<Int, ByteArray>) : Interceptor {
        val seen = CopyOnWriteArrayList<Seen>()
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val body = Buffer().also { request.body?.writeTo(it) }.readByteArray()
            seen += Seen(request.method, request.url.toString(), request.header("Authorization"), request.header("If-None-Match"), body)
            val (code, content) = answer(request)
            return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("fake")
                .body(content.toResponseBody()).build()
        }
    }

    private fun client(server: FakeServer) = WebDAVClient(OkHttpClient.Builder().addInterceptor(server).build())

    private fun <T> io(block: suspend () -> T): T = runBlocking { withContext(Dispatchers.IO) { block() } }

    @Before
    fun setup() {
        ConfigBuilderTestEnv.reset()
        DataStore.webdavServer = "https://dav.example/remote"
        DataStore.webdavPath = "NekoBox/backups"
        DataStore.webdavUsername = "fixture-user"
        DataStore.webdavPassword = "fixture-password"
    }

    @Test
    fun aMissingFolderIsCreatedOnFirstUseAndAnExistingFileIsNeverReplaced() {
        var created = false
        val server = FakeServer { request ->
            when (request.method) {
                "PROPFIND" -> (if (created) 207 else 404) to ByteArray(0)
                "MKCOL" -> 201.also { created = true } to ByteArray(0)
                else -> 201 to ByteArray(0)
            }
        }
        val endpoint = io { WebDAVEndpoint.fromSettings() }
        io { client(server).upload(endpoint, "nekobox_backup_20261204_101010.json", byteArrayOf(1, 2, 3)) }
        assertEquals(listOf("PROPFIND", "MKCOL", "PUT"), server.seen.map { it.method })
        assertTrue(server.seen.all { it.url.startsWith("https://dav.example/remote/NekoBox/backups") })
        assertEquals("https://dav.example/remote/NekoBox/backups/nekobox_backup_20261204_101010.json", server.seen.last().url)
        assertEquals("*", server.seen.last().ifNoneMatch)
        assertArrayEquals(byteArrayOf(1, 2, 3), server.seen.last().body)
        // Second upload: the folder is there.
        server.seen.clear()
        io { client(server).upload(endpoint, "nekobox_backup_20261204_101011.json", byteArrayOf(4)) }
        assertEquals(listOf("PROPFIND", "PUT"), server.seen.map { it.method })
    }

    @Test
    fun anOperationKeepsTheEndpointItBeganWith() {
        val server = FakeServer { request -> (if (request.method == "PROPFIND") 207 else 201) to ByteArray(0) }
        val endpoint = io { WebDAVEndpoint.fromSettings() }
        DataStore.webdavServer = "https://other.example/dav"
        DataStore.webdavPassword = "new-password"
        io { client(server).upload(endpoint, "nekobox_backup_20261204_101010.zip", byteArrayOf(1)) }
        assertTrue(server.seen.all { it.url.startsWith("https://dav.example/remote/NekoBox/backups") })
        assertEquals(1, server.seen.map { it.authorization }.toSet().size)
        assertEquals(endpoint.authorization, server.seen.first().authorization)
    }

    @Test
    fun anEndpointAndTheSettingsItUploadsComeFromOneRead() {
        // Only the rows given count: the saved settings may already say something else.
        val rows = listOf(
            KeyValuePair(Key.WEBDAV_SERVER).put("https://first.example/dav"),
            KeyValuePair(Key.WEBDAV_USERNAME).put("first-user"),
            KeyValuePair(Key.WEBDAV_PASSWORD).put("first-password"),
        )
        val endpoint = WebDAVEndpoint.of(rows)
        assertEquals("https://first.example/dav/NekoBox", endpoint.folder.toString())
        assertEquals(Credentials.basic("first-user", "first-password"), endpoint.authorization)

        val (uploadTo, document) = io { webdavBackup() }
        val uploaded = BackupFormatV2.decodeSettings(document.getJSONArray("settings")).associate { it.key to it.string }
        assertEquals(uploadTo.server.toString().trimEnd('/'), uploaded[Key.WEBDAV_SERVER]!!.trimEnd('/'))
        assertEquals(Credentials.basic(uploaded[Key.WEBDAV_USERNAME]!!, uploaded[Key.WEBDAV_PASSWORD]!!), uploadTo.authorization)
        assertEquals("https://dav.example/remote/NekoBox/backups", uploadTo.folder.toString())
    }

    @Test
    fun theListIsNewestFirstByTheTimeInTheName() {
        val listing = """
            <D:multistatus xmlns:D="DAV:">
              <D:response><D:href>/remote/NekoBox/backups/nekobox_backup_20261201_000000.zip</D:href></D:response>
              <D:response><D:href>/remote/NekoBox/backups/nekobox_backup_2.0.1_20261203_090000.zip</D:href></D:response>
              <D:response><D:href>/remote/NekoBox/backups/nekobox_backup_20261204_101010.json</D:href></D:response>
              <D:response><D:href>/remote/NekoBox/backups/notes.txt</D:href></D:response>
            </D:multistatus>
        """.trimIndent().toByteArray()
        val server = FakeServer { 207 to listing }
        assertEquals(
            listOf("nekobox_backup_20261204_101010.json", "nekobox_backup_2.0.1_20261203_090000.zip", "nekobox_backup_20261201_000000.zip"),
            io { client(server).list(WebDAVEndpoint.fromSettings()) },
        )
        assertEquals("PROPFIND https://dav.example/remote/NekoBox/backups", server.seen.single().let { "${it.method} ${it.url}" })
    }

    @Test
    fun failuresAreReadableAndCarryTheApiCode() {
        for ((code, contains) in listOf(401 to "Authentication", 403 to "Permission", 302 to "302", 500 to "Server error")) {
            val server = FakeServer { code to ByteArray(0) }
            val failure = assertThrows(WebDAVException::class.java) { io { client(server).list(WebDAVEndpoint.fromSettings()) } }
            assertEquals("remote_error", failure.code)
            assertTrue("$code: ${failure.message}", failure.message!!.contains(contains))
            assertEquals(1, server.seen.size)
        }
    }

    @Test
    fun downloadsAreBoundedAndOnlyOfBackupNames() {
        val server = FakeServer { 200 to ByteArray(MAX_BACKUP_BYTES.toInt() + 1) }
        val endpoint = io { WebDAVEndpoint.fromSettings() }
        assertThrows(ImportTooLargeException::class.java) { io { client(server).download(endpoint, "nekobox_backup_20261204_101010.zip") } }
        // A JSON name may be an encrypted backup, which is larger.
        assertEquals(MAX_BACKUP_BYTES.toInt() + 1, io { client(server).download(endpoint, "nekobox_backup_20261204_101010.json") }.size)
        server.seen.clear()
        for (name in listOf("../nekobox_backup_a.json", "secrets.json", "nekobox_backup_a/b.zip")) {
            assertEquals("invalid_parameters", assertThrows(WebDAVException::class.java) { io { client(server).download(endpoint, name) } }.code)
        }
        assertTrue(server.seen.isEmpty())
    }

    @Test
    fun cancellingTheCallerCancelsTheRequest() {
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        var sawCancel = false
        // A slow server: holds the request until its call is cancelled, or 5 s.
        val okhttp = OkHttpClient.Builder().addInterceptor { chain ->
            entered.countDown()
            repeat(100) {
                if (chain.call().isCanceled()) sawCancel = true
                if (sawCancel) return@repeat
                Thread.sleep(50)
            }
            finished.countDown()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(500).message("fake").body(ByteArray(0).toResponseBody()).build()
        }.build()
        runBlocking {
            val job = async(Dispatchers.IO) { WebDAVClient(okhttp).list(WebDAVEndpoint.fromSettings()) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            job.cancel()
        }
        assertTrue(finished.await(10, TimeUnit.SECONDS))
        assertTrue(sawCancel)
    }

    @Test
    fun cancellingWhileTheBodyIsReadCancelsTheCall() {
        val reading = CountDownLatch(1)
        val finished = CountDownLatch(1)
        var sawCancel = false
        // The headers come at once; the listing's body stalls like a slow server until its call is cancelled, or 5 s.
        val okhttp = OkHttpClient.Builder().addInterceptor { chain ->
            val stalled = object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    reading.countDown()
                    repeat(100) {
                        if (chain.call().isCanceled()) {
                            sawCancel = true
                            finished.countDown()
                            throw IOException("Canceled")
                        }
                        Thread.sleep(50)
                    }
                    finished.countDown()
                    return -1
                }

                override fun timeout() = Timeout.NONE

                override fun close() = Unit
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(207).message("fake")
                .body(stalled.buffer().asResponseBody()).build()
        }.build()
        val endpoint = io { WebDAVEndpoint.fromSettings() }
        runBlocking {
            val job = async(Dispatchers.IO) { WebDAVClient(okhttp).list(endpoint) }
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            job.cancel()
        }
        assertTrue(finished.await(10, TimeUnit.SECONDS))
        assertTrue(sawCancel)
    }

    @Test
    fun theSavedServerHasToBeAnHttpsAddressWithoutLoginOrQuery() {
        DataStore.webdavServer = ""
        assertEquals("not_configured", assertThrows(WebDAVException::class.java) { io { WebDAVEndpoint.fromSettings() } }.code)
        for (url in listOf("http://dav.example/remote", "https://user:pass@dav.example/remote", "https://dav.example/remote?token=x", "https://dav.example/remote#x")) {
            DataStore.webdavServer = url
            assertEquals(url, "invalid_parameters", assertThrows(WebDAVException::class.java) { io { WebDAVEndpoint.fromSettings() } }.code)
        }
    }
}
