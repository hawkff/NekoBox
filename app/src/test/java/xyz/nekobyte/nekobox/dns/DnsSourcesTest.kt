package xyz.nekobyte.nekobox.dns

import android.app.Application
import android.net.Network
import android.net.NetworkCapabilities
import androidx.work.Configuration
import androidx.work.WorkManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.app
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DnsSourcesTest {
    private val url = "https://lists.example/path?key=private"
    private val source get() = DnsSources.read().single()

    @Before
    fun setup() {
        ConfigBuilderTestEnv.reset()
        if (!WorkManager.isInitialized()) WorkManager.initialize(RuntimeEnvironment.getApplication(), Configuration.Builder().build())
    }

    private suspend fun install(
        id: String? = null,
        content: String = "first",
        count: Int = 100,
        scheduled: Boolean = false,
        fetch: suspend (String, File, String?, String?, Network?) -> DnsDownload = { _, file, _, _, _ ->
            file.writeText(content)
            DnsDownload(false, "etag", "modified")
        },
    ) = DnsSources.install(
        id = id,
        name = "Example",
        url = url,
        scheduled = scheduled,
        fetch = fetch,
        compile = { input, output ->
            File(output).writeText(File(input).readText())
            """{"accepted":$count,"ignored":2}"""
        },
    )

    @Test
    fun conditionalRefreshKeepsTheVersionAndDropsValidatorsIfItGoesMissing() = runBlocking {
        install()
        val first = source
        val path = DnsSources.file(first.id)
        assertEquals(100, first.accepted)
        assertEquals(2, first.ignored)
        assertFalse(first.toString().contains("private"))
        install(first.id) { _, _, etag, modified, vpn ->
            assertEquals("etag", etag)
            assertEquals("modified", modified)
            assertNull(vpn)
            DnsDownload(true, "next", null)
        }
        assertEquals(path, DnsSources.file(first.id))
        assertEquals("next", source.etag)
        assertEquals("modified", source.lastModified)
        assertTrue(path.delete())
        install(first.id) { _, file, etag, modified, _ ->
            assertNull(etag)
            assertNull(modified)
            file.writeText("restored")
            DnsDownload(false, null, null)
        }
        assertEquals("restored", DnsSources.file(first.id).readText())
        assertNull(source.etag)
    }

    @Test
    fun invalidUpdatesPreserveMetadataAndOfflineContent() {
        runBlocking { install() }
        val first = source
        for (count in listOf(0, 49)) {
            assertThrows(IOException::class.java) { runBlocking { install(first.id, "depleted", count) } }
        }
        val error = assertThrows(IOException::class.java) {
            runBlocking { install(first.id) { _, _, _, _, _ -> throw IOException(url) } }
        }
        assertNull(error.cause)
        assertFalse(error.toString().contains("private"))
        assertThrows(CancellationException::class.java) {
            runBlocking { install(first.id) { _, _, _, _, _ -> throw CancellationException() } }
        }
        assertEquals(first, source)
        assertEquals("first", DnsSources.file(first.id).readText())
        runBlocking { install(first.id, "second", 50) }
        val path = DnsSources.file(first.id)
        assertEquals("second", path.readText())
        path.writeText("corrupt")
        assertEquals("first", DnsSources.file(first.id).readText())
    }

    @Test
    fun lateDownloadCannotUndoDisableOrRemoval() {
        runBlocking { install() }
        val id = source.id
        suspend fun race(action: suspend () -> Unit) = install(id) { _, file, _, _, _ ->
            action()
            file.writeText("stale")
            DnsDownload(false, null, null)
        }
        assertThrows(IOException::class.java) { runBlocking { race { DnsSources.setEnabled(id, false) } } }
        assertFalse(source.enabled)
        assertEquals("first", DnsSources.file(id).readText())
        assertThrows(IOException::class.java) { runBlocking { race { DnsSources.remove(id) } } }
        assertTrue(DnsSources.read().isEmpty())
        assertFalse(DnsSources.file(id).exists())
        assertTrue(File(app.noBackupFilesDir, "dns-lists").listFiles()!!.isEmpty())
    }

    @Test
    fun onlyAChangedEnabledListNeedsApply() = runBlocking {
        install()
        val saved = source
        val revision = DnsSources.revision(listOf(saved))
        assertEquals(revision, DnsSources.revision(listOf(saved.copy(updatedAt = saved.updatedAt + 1))))
        assertFalse(revision == DnsSources.revision(listOf(saved.copy(digest = "another"))))
        assertEquals("", DnsSources.revision(listOf(saved.copy(enabled = false))))
    }

    @Test
    fun aVpnMarkedUnmeteredCannotOverrideMobileData() {
        val vpn = ShadowNetworkCapabilities.newInstance()
        shadowOf(vpn).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(vpn).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadowOf(vpn).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val underlying = ShadowNetworkCapabilities.newInstance()
        shadowOf(underlying).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowOf(underlying).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        assertFalse(permitsListUpdate(vpn, null))
        assertFalse(permitsListUpdate(vpn, vpn))
        assertFalse(permitsListUpdate(vpn, underlying))
        shadowOf(underlying).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        assertTrue(permitsListUpdate(vpn, underlying))
    }

    @Test
    fun scheduledRefreshNeverFallsThroughToManualFetch() = runBlocking {
        install()
        val id = source.id
        suspend fun skip() = install(id, scheduled = true) { _, _, _, _, _ -> throw AssertionError("unexpected request") }
        skip() // Proxy only
        DataStore.serviceMode = Key.MODE_VPN
        skip() // Profile filtering off
        DnsSettings.enabled = true
        skip() // No VPN
        DnsSources.setEnabled(id, false)
        skip()
    }

    @Test
    fun rejectsInvalidUrlsFirst304AndTooManySources() {
        for (bad in listOf("http://lists.example", "https://private@lists.example", "", "file:///private")) {
            val error = assertThrows(IOException::class.java) { runBlocking { DnsSources.addUrl("Bad", bad) } }
            assertFalse(error.toString().contains("private"))
        }
        assertThrows(IOException::class.java) { runBlocking { install { _, _, _, _, _ -> DnsDownload(true, null, null) } } }
        assertTrue(DnsSources.read().isEmpty())
        runBlocking { repeat(12) { install() } }
        assertThrows(IOException::class.java) { runBlocking { install { _, _, _, _, _ -> throw AssertionError("over limit") } } }
        assertEquals(12, DnsSources.read().size)
    }

    @Test
    fun aggregateLimitCountsDisabledSourcesAndRollsBackTheNewFile() {
        fun largeList() = runBlocking {
            DnsSources.install(
                name = "Example",
                url = url,
                fetch = { _, file, _, _, _ ->
                    RandomAccessFile(file, "rw").use { it.setLength(24L * 1024 * 1024) }
                    DnsDownload(false, null, null)
                },
                compile = { _, output ->
                    File(output).writeText("compiled")
                    """{"accepted":1,"ignored":0}"""
                },
            )
        }
        largeList()
        runBlocking { DnsSources.setEnabled(source.id, false) }
        largeList()
        val before = DnsSources.read()
        assertThrows(IOException::class.java) { runBlocking { install() } }
        assertEquals(before, DnsSources.read())
        assertEquals(2, File(app.noBackupFilesDir, "dns-lists").listFiles()!!.size)
    }

    @Test
    fun importStopsReadingWhenTheProviderExceedsTheLimit() {
        val file = File(app.cacheDir, "dns-input")
        val endless = object : InputStream() {
            override fun read(): Int = 0
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = length
        }
        try {
            assertThrows(IOException::class.java) { runBlocking { copyDnsList(endless, file) } }
            assertEquals(24L * 1024 * 1024, file.length())
        } finally {
            file.delete()
        }
    }
}
