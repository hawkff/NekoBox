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
        assertEquals(1, rules.length())
        assertEquals(53, rules.getJSONObject(0).getInt("port"))
        assertEquals("hijack-dns", rules.getJSONObject(0).getString("action"))
        assertFalse(rules.getJSONObject(0).has("network"))
    }

    @Test
    fun noProfileOrPlaintextFallback() {
        assertTrue(runCatching { StandaloneDnsConfig.build(DnsMode.PROFILE, doh) }.isFailure)
        for (invalid in listOf(doh.copy(url = "http://dns.quad9.net/dns-query"), doh.copy(bootstrap = "dns.quad9.net"), doh.copy(bootstrap = ""))) {
            assertTrue(runCatching { StandaloneDnsConfig.build(DnsMode.DNS_ONLY, invalid) }.isFailure)
        }
    }
}
