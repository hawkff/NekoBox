package xyz.nekobyte.nekobox.fmt.tailcat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class TailcatConfigTest {
    private fun bean(key: Boolean) = TailcatBean().apply {
        address = "tcEXAMPLEonlyNOTaREALaddress"
        exitNode = true
        exitDns = "192.0.2.53"
        derpMapUrl = "https://relays.example/map.json"
        apps = listOf("test.ssh")
        if (key) {
            clientPrivateKey = "privkey:" + "1".repeat(64)
            clientPublicKey = "nodekey:" + "2".repeat(64)
        }
        initializeDefaultValues()
    }

    @Test
    fun stdinConfig_carriesTheSettingsAndNoLockFile() {
        val sockets = TailcatConfig.sockets(7)
        val line = JSONObject(TailcatConfig.stdinConfig(bean(key = true), sockets))
        assertEquals(1, line.getInt("v"))
        assertEquals("tcEXAMPLEonlyNOTaREALaddress", line.getString("address"))
        assertEquals("privkey:" + "1".repeat(64), line.getString("client_key"))
        assertEquals("https://relays.example/map.json", line.getString("derp_map_url"))
        assertTrue(line.getBoolean("exit_node"))
        assertEquals("192.0.2.53", line.getString("exit_dns"))
        assertEquals(sockets.socket, line.getString("socket"))
        assertEquals(sockets.dnsSocket, line.getString("dns_socket"))
        // The sidecar refuses a lock_file; nothing about apps or the public key belongs to it.
        assertEquals(setOf("v", "address", "client_key", "derp_map_url", "exit_node", "exit_dns", "socket", "dns_socket"), line.keys().asSequence().toSet())
        assertFalse(TailcatConfig.stdinConfig(bean(key = true), sockets).contains('\n'))
    }

    @Test
    fun sockets_areNamesInTheSocketDirectoryAndTheSameForEveryBuild() {
        val first = TailcatConfig.sockets(7)
        val name = Regex("tailcat/[A-Za-z0-9_][A-Za-z0-9._-]{0,63}")
        for (path in listOf(first.socket, first.dnsSocket)) {
            assertTrue(path, name.matches(path))
            assertFalse(path.endsWith(".lock"))
        }
        assertNotEquals(first.socket, first.dnsSocket)
        assertEquals(first.socket, TailcatConfig.sockets(7).socket)
        assertEquals(first.dnsSocket, TailcatConfig.sockets(7).dnsSocket)
        assertNotEquals(first.socket, TailcatConfig.sockets(8).socket)
    }

    @Test
    fun identity_isTheSidecarsLockNameForASavedKey() {
        // tailcat-locks/id-<first 32 hex digits of SHA-256 of the 32 public key bytes>.lock, as libtailcat names it.
        assertEquals("id-9f72ea0cf49536e3c66c787f705186df", TailcatConfig.identity(bean(key = true)))
        assertEquals(TailcatIdentity.leaseName("nodekey:" + "2".repeat(64)), TailcatConfig.identity(bean(key = true)))
        assertNull(TailcatConfig.identity(bean(key = false)))
        assertFalse(TailcatConfig.keyUsable(bean(key = true).apply { clientPublicKey = "" }))
        assertTrue(TailcatConfig.keyUsable(bean(key = false)))
    }

    @Test
    fun grantsStale_whenAPackageRunsUnderAnotherUidOrAppears() {
        val built = mapOf("test.ssh" to 10001, "test.missing" to null)
        assertFalse(TailcatConfig.grantsStale(built, mapOf("test.ssh" to 10001)))
        // Reinstalled: a new UID, and the old one may go to the next app installed.
        assertTrue(TailcatConfig.grantsStale(built, mapOf("test.ssh" to 10005)))
        assertTrue(TailcatConfig.grantsStale(built, emptyMap()))
        assertTrue(TailcatConfig.grantsStale(built, mapOf("test.ssh" to 10001, "test.missing" to 10009)))
        // Below 1000 is no app's UID, as the route rules take it.
        assertFalse(TailcatConfig.grantsStale(mapOf("test.system" to null), mapOf("test.system" to 999)))
    }
}
