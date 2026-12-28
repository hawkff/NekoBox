package xyz.nekobyte.nekobox.dns

import android.app.Application
import android.net.Network
import android.net.NetworkCapabilities
import androidx.work.Configuration
import androidx.work.WorkManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertArrayEquals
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
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.app
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.lang.reflect.Proxy
import kotlin.io.encoding.Base64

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
        fetch = { address, file, etag, modified, vpn, limit ->
            assertEquals(MAX_INPUT, limit)
            fetch(address, file, etag, modified, vpn)
        },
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
    fun retryNetworkFailuresConditionallyButRecompileAfterAnUpgrade() = runBlocking {
        install()
        val id = source.id
        assertTrue(runCatching { install(id) { _, _, _, _, _ -> throw IOException() } }.isFailure)
        assertEquals(DnsUpdateFailure.FETCH, source.failure)
        install(id) { _, _, etag, _, _ ->
            assertEquals("etag", etag)
            DnsDownload(true, null, null)
        }
        assertNull(source.failure)
        val store = DataStore.configurationStore
        val old = JSONArray(store.getString(DnsSettings.SOURCES)!!)
        old.getJSONObject(0).remove("compiler")
        store.putString(DnsSettings.SOURCES, old.toString())
        install(id) { _, file, etag, modified, _ ->
            assertNull(etag)
            assertNull(modified)
            file.writeText("recompiled")
            DnsDownload(false, "new", null)
        }
        assertEquals("recompiled", DnsSources.file(id).readText())
        assertTrue(source.compiler > 0)
    }

    @Test
    fun legacyListsRequireFreshCompilationBeforeGrantingRewrites() = runBlocking {
        install()
        val store = DataStore.configurationStore
        val metadata = JSONArray(store.getString(DnsSettings.SOURCES)!!)
        val row = metadata.getJSONObject(0)
        row.put("compiler", 2).remove("rewrites")
        store.putString(DnsSettings.SOURCES, metadata.toString())
        assertFalse(source.rewrites)
        assertFalse(source.supportsRewrites)
        assertTrue(runCatching { DnsSources.setRewrites(source, true) }.isFailure)
        assertTrue(runCatching { install(source.id) { _, _, _, _, _ -> DnsDownload(true, null, null) } }.isFailure)
        assertFalse(source.rewrites)
        assertEquals("first", DnsSources.file(source).readText())
        install(source.id) { _, file, etag, modified, _ ->
            assertNull(etag)
            assertNull(modified)
            file.writeText("first")
            DnsDownload(false, null, null)
        }
        assertTrue(source.supportsRewrites)
        assertNull(source.rewriteCount)
        assertFalse(source.rewrites)
        DnsSources.setRewrites(source, true)
        assertTrue(source.rewrites)
    }

    @Test
    fun fileRewritesRequireACurrentCopyButRevocationWorksEvenIfMissing() = runBlocking {
        install()
        val store = DataStore.configurationStore
        val metadata = JSONArray(store.getString(DnsSettings.SOURCES)!!)
        val row = metadata.getJSONObject(0)
        row.put("url", "").put("compiler", 2).put("rewrites", true)
        store.putString(DnsSettings.SOURCES, metadata.toString())
        assertFalse(source.rewrites)
        assertTrue(runCatching { DnsSources.setRewrites(source, true) }.isFailure)
        row.put("compiler", 3).put("rewrites", "true")
        store.putString(DnsSettings.SOURCES, metadata.toString())
        assertFalse(source.rewrites)
        DnsSources.setRewrites(source, true)
        assertTrue(source.rewrites)
        assertTrue(DnsSources.file(source).delete())
        DnsSources.setRewrites(source, false)
        assertFalse(source.rewrites)
        assertTrue(runCatching { DnsSources.setRewrites(source, true) }.isFailure)
    }

    @Test
    fun rewriteConfirmationIsBoundToOneSavedCopy() = runBlocking {
        install()
        val shown = source
        install(shown.id, "second")
        assertTrue(runCatching { DnsSources.setRewrites(shown, true) }.isFailure)
        assertFalse(source.rewrites)
        DnsSources.setRewrites(source, true)
        val allowed = source
        install(content = "second")
        val copy = DnsSources.read().single { it.id != shown.id }
        assertFalse(copy.rewrites)
        assertTrue(DnsSources.read().single { it.id == shown.id }.rewrites)
        DnsSources.remove(copy.id)
        install(allowed.id, "refreshed")
        val refreshed = source
        DnsSources.setRewrites(allowed, false)
        assertEquals(refreshed.copy(rewrites = false), source)
        DnsSources.remove(allowed.id)
        install(content = "second")
        assertFalse(source.rewrites)
    }

    @Test
    fun invalidUpdatesPreserveMetadataAndOfflineContent() {
        runBlocking { install() }
        val first = source
        for (count in listOf(0, 49)) {
            assertThrows(IOException::class.java) { runBlocking { install(first.id, "depleted", count) } }
            assertEquals(first.copy(failure = DnsUpdateFailure.DEPLETED), source)
        }
        val error = assertThrows(IOException::class.java) {
            runBlocking { install(first.id) { _, _, _, _, _ -> throw IOException(url) } }
        }
        assertNull(error.cause)
        assertFalse(error.toString().contains("private"))
        assertThrows(CancellationException::class.java) {
            runBlocking { install(first.id) { _, _, _, _, _ -> throw CancellationException() } }
        }
        assertEquals(first.copy(failure = DnsUpdateFailure.UPDATE), source)
        assertEquals("first", DnsSources.file(first.id).readText())
        runBlocking { install(first.id, "second", 50) }
        assertNull(source.failure)
        val path = DnsSources.file(first.id)
        assertEquals("second", path.readText())
        assertEquals(DnsSnapshot.CURRENT, runBlocking { DnsSources.snapshotStatus(source) })
        path.writeText("corrupt")
        assertEquals(DnsSnapshot.PREVIOUS, runBlocking { DnsSources.snapshotStatus(source) })
        assertEquals("first", DnsSources.file(first.id).readText())
        assertTrue(DnsSources.file(first.id).delete())
        assertEquals(DnsSnapshot.MISSING, runBlocking { DnsSources.snapshotStatus(source) })
        assertFalse(DnsSources.file(source).exists())
    }

    @Test
    fun pinVerifiesExactBytesOnTheSameNetworkAndRejectsBadReplacementsBeforeCompile() {
        val network = ShadowNetwork.newInstance(42)
        val key = ByteArray(32) { it.toByte() }
        val pin = Base64.encode(key)
        val signature = ByteArray(64) { it.toByte() }
        var compiled = 0
        fun update(id: String?, content: String, detached: ByteArray?) = runBlocking {
            var verified = false
            DnsSources.install(
                id = id,
                url = url,
                publicKey = if (id == null) pin else null,
                scheduled = id != null,
                scheduledNetwork = { network },
                fetch = { address, file, etag, modified, vpn, limit ->
                    if (address == url) {
                        if (id == null) assertNull(vpn) else assertEquals(network, vpn)
                        assertEquals(MAX_INPUT, limit)
                        file.writeText(content)
                        DnsDownload(false, "etag", null, network)
                    } else {
                        assertEquals("https://lists.example/path.sig?key=private", address)
                        assertEquals(network, vpn)
                        assertNull(etag)
                        assertNull(modified)
                        assertEquals(64L, limit)
                        file.writeBytes(detached ?: throw IOException(address))
                        DnsDownload(false, null, null, network)
                    }
                },
                verify = { path, actualKey, bytes ->
                    assertArrayEquals(key, actualKey)
                    assertEquals(content, File(path).readText())
                    verified = bytes.contentEquals(signature)
                    verified
                },
                compile = { input, output ->
                    assertTrue(verified)
                    compiled++
                    File(input).copyTo(File(output))
                    """{"accepted":3,"ignored":4,"rewrites":1,"reasons":{"exception":1,"modifier":3,"syntax":0,"length":-1,"private.example":9}}"""
                },
            )
        }
        val content = "\uFEFFexample.org\r\n"
        assertThrows(IOException::class.java) { update(null, content, ByteArray(64)) }
        assertTrue(DnsSources.read().isEmpty())
        update(null, content, signature)
        val id = source.id
        assertEquals(pin, source.verifiedKey)
        assertEquals(1, source.rewriteCount)
        assertFalse(source.rewrites)
        runBlocking { DnsSources.setRewrites(source, true) }
        assertEquals(mapOf("exception" to 1, "modifier" to 3), source.reasons)
        assertFalse(DataStore.configurationStore.getString(DnsSettings.SOURCES)!!.contains("private.example"))
        runBlocking {
            install(id) { address, _, etag, _, _ ->
                assertEquals(url, address)
                assertEquals("etag", etag)
                DnsDownload(true, null, null)
            }
        }
        val checked = source
        assertTrue(checked.rewrites)
        assertEquals(1, checked.rewriteCount)
        for (bad in listOf(null, ByteArray(63), ByteArray(65), ByteArray(64))) {
            val error = assertThrows(IOException::class.java) { update(id, "unverified", bad) }
            assertFalse(error.toString().contains("private"))
            assertEquals(checked.copy(failure = DnsUpdateFailure.SIGNATURE), source)
            assertEquals(content, DnsSources.file(source).readText())
        }
        assertEquals(1, compiled)
        assertThrows(IOException::class.java) {
            runBlocking {
                install(id) { _, _, etag, modified, _ ->
                    assertNull(etag)
                    assertNull(modified)
                    DnsDownload(true, null, null)
                }
            }
        }
        update(id, "replacement", signature)
        assertEquals(2, compiled)
        assertNull(source.failure)
        assertEquals(pin, source.verifiedKey)
        assertTrue(source.rewrites)
        DnsSources.file(source).writeText("damaged")
        assertEquals(content, DnsSources.file(source).readText())
        assertEquals(2, File(app.noBackupFilesDir, "dns-lists").listFiles()!!.size)
    }

    @Test
    fun legacyMetadataIsUnsignedAndMalformedPinsNeverDowngradeToHttps() {
        runBlocking { install() }
        assertNull(source.verifiedKey)
        assertNull(source.failure)
        assertTrue(source.reasons.isEmpty())
        val metadata = JSONArray(DataStore.configurationStore.getString(DnsSettings.SOURCES)!!)
        for (bad in listOf("", "A".repeat(44), "!".repeat(43) + "=", Base64.encode(ByteArray(31)))) {
            metadata.getJSONObject(0).put("verifiedKey", bad)
            assertThrows(IllegalArgumentException::class.java) { DnsSources.policySources(metadata.toString()) }
            assertThrows(IOException::class.java) {
                runBlocking {
                    DnsSources.install(url = url, publicKey = bad, fetch = { _, _, _, _, _, _ -> throw AssertionError("unexpected request") })
                }
            }
        }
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
        runBlocking { DnsSources.setRewrites(source, true) }
        assertThrows(IOException::class.java) { runBlocking { race { DnsSources.setRewrites(source, false) } } }
        assertFalse(source.rewrites)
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
        assertFalse(revision == DnsSources.revision(listOf(saved.copy(rewrites = true))))
        assertEquals(revision, DnsSources.revision(listOf(saved.copy(rewriteCount = 1))))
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

    private fun connectedVpn(profileId: Long, revision: () -> String? = { error("Unexpected filter lookup") }) = Proxy.newProxyInstance(INekoBoxService::class.java.classLoader, arrayOf(INekoBoxService::class.java)) { _, method, _ ->
        when (method.name) {
            "getRevoked" -> false
            "getState" -> BaseService.State.Connected.ordinal
            "getRunningProfileId" -> profileId
            "getDnsListRevision" -> revision()
            else -> error(method.name)
        }
    } as INekoBoxService

    @Test
    fun scheduledRuleSetsFollowTheRunningProfileNotCachedProtection() {
        DnsSettings.protectingLocally = true
        try {
            assertTrue(connectedVpn(47L).permitsScheduledDownload(dnsList = false))
        } finally {
            DnsSettings.protectingLocally = false
        }
        assertFalse(connectedVpn(-1L).permitsScheduledDownload(dnsList = false))
    }

    @Test
    fun coldListWorkerRecognizesALocalFilterWithProfileFilteringOff() {
        assertFalse(DnsSettings.local)
        assertFalse(DnsSettings.enabled)
        val local = connectedVpn(-1L) { "" }
        assertFalse(local.permitsScheduledDownload(dnsList = true))
        DnsSettings.endpoint = DnsEndpoint("https://resolver.example", "192.0.2.1")
        assertTrue(local.permitsScheduledDownload(dnsList = true))
        assertFalse(connectedVpn(-1L) { null }.permitsScheduledDownload(dnsList = true))
        val profile = connectedVpn(47L) { "" }
        assertFalse(profile.permitsScheduledDownload(dnsList = true))
        DnsSettings.endpoint = null
        DnsSettings.enabled = true
        assertTrue(profile.permitsScheduledDownload(dnsList = true))
        assertFalse(connectedVpn(47L) { null }.permitsScheduledDownload(dnsList = true))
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

    // Each connect asks for every list's file: its up to 24 MB are read once in a process, until the file changes.
    @Test
    fun aListFoundWholeIsNotHashedAgainUntilItsFileChanges() = runBlocking {
        install(content = "first")
        val path = DnsSources.file(source)
        assertTrue(path.setLastModified(1_000_000_000_000L))
        assertEquals(path, DnsSources.file(source))
        path.writeText("other")
        assertTrue(path.setLastModified(1_000_000_000_000L))
        assertEquals(path, DnsSources.file(source))
        assertTrue(path.setLastModified(1_000_000_001_000L))
        assertFalse(DnsSources.file(source).exists())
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
                fetch = { _, file, _, _, _, _ ->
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
