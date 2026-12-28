package xyz.nekobyte.nekobox.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import xyz.nekobyte.nekobox.bg.VpnService
import xyz.nekobyte.nekobox.fmt.StandaloneDnsConfig
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress

class VpnSocketFactoryTest {
    private val profile4 = InetAddress.getByName(VpnService.PRIVATE_VLAN4_CLIENT)
    private val profile6 = InetAddress.getByName(VpnService.PRIVATE_VLAN6_CLIENT)
    private val other = InetAddress.getByName("10.0.0.2")
    private val ipv4 = InetAddress.getByName("192.0.2.10")
    private val ipv6 = InetAddress.getByName("2001:db8::10")

    @Test
    fun profileSocketsPinTheMatchingFamilyOrFail() {
        val addresses = listOf(other, profile6, profile4)
        for (required in listOf(true, false)) {
            assertEquals(profile4, vpnSource(addresses, ipv4, required))
            assertEquals(profile6, vpnSource(addresses, ipv6, required))
            assertThrows(IOException::class.java) { vpnSource(listOf(profile4), ipv6, required) }
        }
        assertThrows(IOException::class.java) { vpnSource(listOf(other), ipv4, requireProfile = true) }
        assertNull(vpnSource(listOf(other), ipv4, requireProfile = false))
    }

    @Test
    fun localAddressesVetoEvenOverlappingProfileAddressesForDnsAndSockets() {
        for (local in listOf(StandaloneDnsConfig.CLIENT4, StandaloneDnsConfig.CLIENT6)) {
            val addresses = listOf(profile4, profile6, InetAddress.getByName(local))
            for (required in listOf(true, false)) {
                assertThrows(IOException::class.java) { vpnSource(addresses, null, required) }
                assertThrows(IOException::class.java) { vpnSource(addresses, ipv4, required) }
            }
        }
        assertThrows(IOException::class.java) { vpnSource(emptyList(), null, requireProfile = false) }
        assertThrows(IOException::class.java) { vpnSource(listOf(other), null, requireProfile = true) }
    }

    @Test
    fun eachConnectChecksForLossBeforeBinding() {
        var checks = 0
        val factory = VpnSocketFactory(profileOnly = true) {
            checks++
            null
        }
        val endpoint = InetSocketAddress(InetAddress.getLoopbackAddress(), 0)
        repeat(2) {
            factory.createSocket().use { socket ->
                assertFalse(socket.isBound)
                assertThrows(IOException::class.java) { socket.connect(endpoint, 100) }
                assertFalse(socket.isBound)
            }
        }
        assertEquals(2, checks)
        assertThrows(IOException::class.java) { factory.checkedNetwork() }
    }
}
