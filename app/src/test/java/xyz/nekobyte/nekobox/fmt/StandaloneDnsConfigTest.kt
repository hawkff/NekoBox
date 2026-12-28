package xyz.nekobyte.nekobox.fmt

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.bg.VpnService
import xyz.nekobyte.nekobox.dns.DnsEndpoint
import xyz.nekobyte.nekobox.dns.DnsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class StandaloneDnsConfigTest {
    private val doh = DnsEndpoint("https://dns.quad9.net:8443/custom/dns-query", "9.9.9.9")

    @Test
    fun hostRoutesHaveNoDefaultAndOnlyDnsIsAccepted() {
        val config = JSONObject(StandaloneDnsConfig.build(DnsMode.DNS_ONLY, doh))
        val routes = StandaloneDnsConfig.routes(DnsMode.DNS_ONLY)
        assertEquals(listOf(StandaloneDnsConfig.SERVER4 to 32, StandaloneDnsConfig.SERVER6 to 128), routes)
        val rules = config.getJSONObject("route").getJSONArray("rules")
        assertEquals(2, rules.length())
        assertEquals("hijack-dns", rules.getJSONObject(0).getString("action"))
        assertEquals("reject", rules.getJSONObject(1).getString("action"))
        val server = config.getJSONObject("dns").getJSONArray("servers").getJSONObject(0)
        assertEquals("https", server.getString("type"))
        assertEquals("9.9.9.9", server.getString("server"))
        assertEquals(8443, server.getInt("server_port"))
        assertEquals("/custom/dns-query", server.getString("path"))
        assertEquals("dns.quad9.net", server.getJSONObject("tls").getString("server_name"))
        assertEquals("dns.quad9.net", server.getJSONObject("headers").getString("Host"))
    }

    @Test
    fun fullLocalCapturesBothFamiliesWithOneEncryptedResolverAndNoProfileListeners() {
        assertEquals(listOf("0.0.0.0" to 0, "::" to 0), StandaloneDnsConfig.routes(DnsMode.FULL_LOCAL))
        val endpoint = DnsEndpoint("tls://dns.quad9.net", "2620:fe::fe")
        val config = JSONObject(StandaloneDnsConfig.build(DnsMode.FULL_LOCAL, endpoint))
        val inbounds = config.getJSONArray("inbounds")
        assertEquals(1, inbounds.length())
        assertEquals("tun", inbounds.getJSONObject(0).getString("type"))
        assertEquals(2, inbounds.getJSONObject(0).getJSONArray("address").length())
        val servers = config.getJSONObject("dns").getJSONArray("servers")
        assertEquals(1, servers.length())
        val server = servers.getJSONObject(0)
        assertEquals("tls", server.getString("type"))
        assertEquals(endpoint.bootstrap, server.getString("server"))
        assertEquals("dns.quad9.net", server.getJSONObject("tls").getString("server_name"))
        assertFalse(server.getJSONObject("tls").optBoolean("insecure"))
        assertFalse(server.has("domain_resolver"))
        val route = config.getJSONObject("route")
        assertTrue(route.getBoolean("auto_detect_interface"))
        assertEquals("direct", route.getString("final"))
        val rules = route.getJSONArray("rules")
        assertEquals(2, rules.length())
        val reject = rules.getJSONObject(0)
        assertEquals(setOf("source_ip_cidr", "action"), reject.keys().asSequence().toSet())
        assertEquals("reject", reject.getString("action"))
        val sources = reject.getJSONArray("source_ip_cidr")
        assertEquals(2, sources.length())
        assertEquals("${VpnService.PRIVATE_VLAN4_CLIENT}/32", sources.getString(0))
        assertEquals("${VpnService.PRIVATE_VLAN6_CLIENT}/128", sources.getString(1))
        assertEquals(53, rules.getJSONObject(1).getInt("port"))
        assertEquals("hijack-dns", rules.getJSONObject(1).getString("action"))
        assertFalse(rules.getJSONObject(1).has("network"))
    }

    @Test
    fun secondaryIsOptInAndNeverTheDefault() {
        val dot = DnsEndpoint("tls://resolver.example:8853", "2001:db8::53")
        for (mode in listOf(DnsMode.DNS_ONLY, DnsMode.FULL_LOCAL)) {
            for ((primary, secondary) in listOf(dot to doh, doh to dot)) {
                val single = JSONObject(StandaloneDnsConfig.build(mode, primary)).getJSONObject("dns")
                assertEquals(1, single.getJSONArray("servers").length())
                val config = JSONObject(StandaloneDnsConfig.build(mode, primary, secondary)).getJSONObject("dns")
                assertEquals("encrypted", config.getString("final"))
                val servers = config.getJSONArray("servers")
                assertEquals(2, servers.length())
                assertEquals(single.getJSONArray("servers").getJSONObject(0).toString(), servers.getJSONObject(0).toString())
                val backup = servers.getJSONObject(1)
                assertEquals("encrypted-secondary", backup.getString("tag"))
                val expected = JSONObject(StandaloneDnsConfig.build(mode, secondary)).getJSONObject("dns").getJSONArray("servers").getJSONObject(0)
                assertEquals(expected.put("tag", "encrypted-secondary").toString(), backup.toString())
            }
        }
    }

    @Test
    fun noProfileOrPlaintextFallback() {
        assertTrue(runCatching { StandaloneDnsConfig.build(DnsMode.PROFILE, doh) }.isFailure)
        assertTrue(runCatching { StandaloneDnsConfig.build(DnsMode.PROFILE, doh, doh) }.isFailure)
        val invalidEndpoints = listOf(
            doh.copy(url = "http://dns.quad9.net/dns-query"),
            doh.copy(url = "udp://9.9.9.9"),
            doh.copy(url = "tls://192.0.2.1"),
            doh.copy(bootstrap = "dns.quad9.net"),
            doh.copy(bootstrap = ""),
        )
        for (invalid in invalidEndpoints) {
            assertTrue(runCatching { StandaloneDnsConfig.build(DnsMode.DNS_ONLY, invalid) }.isFailure)
            assertTrue(runCatching { StandaloneDnsConfig.build(DnsMode.DNS_ONLY, doh, invalid) }.isFailure)
            assertTrue(runCatching { StandaloneDnsConfig.build(DnsMode.FULL_LOCAL, invalid, doh) }.isFailure)
        }
    }
}
