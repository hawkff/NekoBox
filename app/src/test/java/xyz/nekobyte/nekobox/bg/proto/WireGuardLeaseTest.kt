package xyz.nekobyte.nekobox.bg.proto

import android.app.Application
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.buildConfig
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardBean
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardIdentities
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.utils.PackageCache
import java.io.File
import java.util.Base64

/** A WireGuard session is held by one core at a time, whichever of a test and the VPN takes it first. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WireGuardLeaseTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val originalDirectory = WireGuardLease.directory
    private lateinit var directory: File
    private val session = setOf("aa-bb")

    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
        directory = temporary.newFolder()
        WireGuardLease.directory = { directory }
    }

    @After
    fun tearDown() {
        WireGuardLease.directory = originalDirectory
    }

    @Test
    fun aVpnStartedWhileATestHoldsTheSessionWaitsForTheTestsCoreToClose() = runTest {
        // The test saw the VPN stopped and took the session; then the VPN starts.
        val test = WireGuardLease.tryAcquire(session)!!
        val vpn = async { WireGuardLease.acquire(session, 60_000) }
        advanceTimeBy(1_000)
        runCurrent()
        assertFalse(vpn.isCompleted)
        test.close()
        advanceTimeBy(200)
        runCurrent()
        assertTrue(vpn.isCompleted)
        // Now the VPN's: a test finds the session held.
        vpn.await().use { assertNull(WireGuardLease.tryAcquire(session)) }
    }

    @Test
    fun aRestartThatStoppedFirstStillWaitsForATestThatTookTheGap() = runTest {
        val old = WireGuardLease.tryAcquire(session)!!
        assertNull(WireGuardLease.tryAcquire(session))
        // The old core closed and the service published Stopped; a test takes the session before the new start.
        old.close()
        val test = WireGuardLease.tryAcquire(session)!!
        val restart = async { WireGuardLease.acquire(session, 60_000) }
        advanceTimeBy(5_000)
        runCurrent()
        assertFalse(restart.isCompleted)
        test.close()
        advanceTimeBy(200)
        runCurrent()
        restart.await().close()
    }

    @Test
    fun aVpnStartGivesUpOnATestThatOutlivesItsBound() = runTest {
        WireGuardLease.tryAcquire(session)!!.use {
            val failure = runCatching { WireGuardLease.acquire(session, 0) }.exceptionOrNull()
            assertTrue(failure is LeaseBusyException)
        }
    }

    @Test
    fun aVpnStartDoesNotTakeASessionFreedAfterItsBound() = runTest {
        // The test's clock, which a late wake-up moves past the bound.
        var late = 0L
        WireGuardLease.clock = { (testScheduler.currentTime + late) * 1_000_000 }
        try {
            val test = WireGuardLease.tryAcquire(session)!!
            // The test's core closes while the VPN start waits out its 20 ms, and the start wakes only 30 ms past
            // that, as on a busy device.
            launch {
                delay(10)
                test.close()
                late = 30
            }
            val outcome = runCatching { WireGuardLease.acquire(session, 20) }
            outcome.getOrNull()?.close()
            assertTrue(outcome.exceptionOrNull() is LeaseBusyException)
        } finally {
            WireGuardLease.clock = System::nanoTime
        }
    }

    @Test
    fun aVpnWhoseSessionsCannotAllBeReadDoesNotStart() = runTest {
        val vpn = ProxyInstance(ProxyEntity(id = 1).putBean(WireGuardBean().apply { initializeDefaultValues() }))
        // The readable session is free, but the config has an entry whose keys cannot be read.
        val partly = WireGuardIdentities(session, true, mapOf("w" to session))
        val refusal = runCatching { vpn.leaseWireGuard(partly) }.exceptionOrNull()
        assertTrue(refusal is IllegalStateException)
        assertEquals(app.getString(R.string.vpn_wireguard_unknown_key), refusal?.message)
        // Outbounds that are no list of objects: a configuration error, not a key's.
        val malformed = runCatching { vpn.leaseWireGuard(WireGuardIdentities(emptySet(), true, emptyMap(), malformed = true)) }.exceptionOrNull()
        assertEquals(app.getString(R.string.wireguard_config_unreadable), malformed?.message)
        // Nothing was taken on the way.
        WireGuardLease.tryAcquire(session)!!.close()
        vpn.leaseWireGuard(WireGuardIdentities(session, false, mapOf("w" to session)))!!.close()
    }

    @Test
    fun aConfigWithATailcatProfileAndAWireGuardHopLeasesOnlyTheWireGuardSession() = runTest {
        DataStore.serviceMode = Key.MODE_VPN
        PackageCache.packageMap = mapOf("test.ssh" to 10001)
        fun add(bean: AbstractBean, groupId: Long) = ConfigBuilderTestEnv.io {
            ProxyEntity(groupId = groupId).putBean(bean.apply { initializeDefaultValues() }).also { it.id = ProfileDatabase.proxyDao.addProxy(it) }
        }
        val groupId = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(ungrouped = true, isSelector = true)) }
        val wireGuard = add(
            WireGuardBean().apply {
                serverAddress = "192.0.2.20"
                serverPort = 51820
                localAddress = "10.7.0.2/32"
                privateKey = Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
                peerPublicKey = Base64.getEncoder().encodeToString(ByteArray(32) { 2 })
            },
            groupId,
        )
        val tailcat = add(
            TailcatBean().apply {
                name = "Mac"
                // Fictional: the alphabet and length of an address, nothing more.
                address = "tcEXAMPLEonlyNOTaREALaddress" + "A".repeat(64)
                apps = listOf("test.ssh")
            },
            groupId,
        )
        val vpnConfig = ConfigBuilderTestEnv.io { buildConfig(wireGuard) }
        assertTrue(vpnConfig.config.contains("\"tailcat\""))
        val identities = vpnConfig.wireGuardIdentities
        assertFalse(identities.unknown)
        assertEquals(ConfigBuilderTestEnv.io { buildConfig(wireGuard, forTest = true) }.wireGuardIdentities.all, identities.all)
        assertEquals(1, identities.all.size)
        assertEquals(listOf(vpnConfig.profileTagMap.getValue(wireGuard.id)), identities.byTag.keys.toList())
        // The Tailcat member keeps a path of its own, with no WireGuard hop on it.
        val tailcatTest = ConfigBuilderTestEnv.io { buildConfig(tailcat, forTest = true) }
        assertNotNull(vpnConfig.paths.getValue(tailcat.id).fingerprint)
        assertEquals(vpnConfig.paths.getValue(tailcat.id).fingerprint, tailcatTest.paths.getValue(tailcat.id).fingerprint)
        assertEquals(emptyList<ConfigBuildResult.WireGuardInstance>(), vpnConfig.wireGuardPath(tailcat.id))

        ProxyInstance(wireGuard).leaseWireGuard(identities)!!.use {
            assertEquals(identities.all.map { "$it.lock" }, directory.list()!!.toList())
            // A test of the Tailcat member alone needs no session the VPN holds.
            assertTrue(tailcatTest.wireGuardIdentities.isEmpty)
            assertNull(TestInstance(tailcat, "http://192.0.2.1/", 1_000, tailcatTest).leaseWireGuard(tailcatTest.wireGuardIdentities))
        }
    }
}
