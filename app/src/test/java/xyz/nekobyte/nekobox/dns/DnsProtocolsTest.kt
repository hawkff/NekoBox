package xyz.nekobyte.nekobox.dns

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.StandaloneDnsConfig

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DnsProtocolsTest {
    private val quad9 = "sdns://AQMAAAAAAAAADDkuOS45Ljk6ODQ0MyBnyEe4yHWM0SAkVUO-dWdG3zTfHYTAC4xHA2jfgh2GPhkyLmRuc2NyeXB0LWNlcnQucXVhZDkubmV0"
    private val quad9v6 = "sdns://AQMAAAAAAAAAElsyNjIwOmZlOjpmZV06ODQ0MyBnyEe4yHWM0SAkVUO-dWdG3zTfHYTAC4xHA2jfgh2GPhkyLmRuc2NyeXB0LWNlcnQucXVhZDkubmV0"
    private val odoh = DnsEndpoint("https://odoh.example/dns-query", "192.0.2.10", "https://relay.example/proxy", "198.51.100.20")

    @Before
    fun reset() {
        ConfigBuilderTestEnv.reset()
    }

    @Test
    fun dnsCryptStampsCarryTheirAddress() {
        val stamp = dnsCryptStamp(quad9)!!
        assertEquals("9.9.9.9", stamp.host)
        assertEquals(8443, stamp.port)
        assertEquals("2.dnscrypt-cert.quad9.net", stamp.provider)
        assertEquals("2620:fe::fe", dnsCryptStamp(quad9v6)?.host)
        assertTrue(validStandaloneEndpoint(DnsEndpoint(quad9, "9.9.9.9")))
        // The bootstrap must match the stamp, and a stamp never takes a relay.
        assertFalse(validStandaloneEndpoint(DnsEndpoint(quad9, "9.9.9.10")))
        assertFalse(validStandaloneEndpoint(DnsEndpoint(quad9, "9.9.9.9", "https://relay.example/proxy", "198.51.100.20")))
        for (bad in listOf("sdns://", "sdns://AQ", quad9.dropLast(4), "$quad9=", quad9.replace("AQ", "Ag"), "sdns://$" + quad9.substring(8))) {
            assertNull(bad, dnsCryptStamp(bad))
        }
    }

    @Test
    fun obliviousDohNeedsASeparateHttpsRelay() {
        assertTrue(validStandaloneEndpoint(odoh))
        assertFalse(validStandaloneEndpoint(odoh.copy(relayBootstrap = null)))
        assertFalse(validStandaloneEndpoint(odoh.copy(relay = "tls://relay.example")))
        assertFalse(validStandaloneEndpoint(odoh.copy(url = "tls://odoh.example")))
        assertFalse(validStandaloneEndpoint(odoh.copy(url = "https://odoh.example:8443/dns-query")))
        assertFalse(validStandaloneEndpoint(odoh.copy(relay = "https://ODOH.example/proxy")))
        assertFalse(validStandaloneEndpoint(odoh.copy(relay = "https://odoh.example./proxy")))
        assertFalse(validStandaloneEndpoint(odoh.copy(relayBootstrap = odoh.bootstrap)))
        assertFalse(validStandaloneEndpoint(odoh.copy(relay = "https://relay.example/proxy?targethost=other.example")))
    }

    @Test
    fun configsNameTheNewTransportsWithoutEch() {
        val dnsCrypt = JSONObject(StandaloneDnsConfig.build(DnsMode.FULL_LOCAL, DnsEndpoint(quad9, "9.9.9.9"), odoh))
            .getJSONObject("dns").getJSONArray("servers")
        val first = dnsCrypt.getJSONObject(0)
        assertEquals("dnscrypt", first.getString("type"))
        assertEquals(quad9, first.getString("stamp"))
        val second = dnsCrypt.getJSONObject(1)
        assertEquals("encrypted-secondary", second.getString("tag"))
        assertEquals("odoh", second.getString("type"))
        assertEquals("198.51.100.20", second.getString("server"))
        assertEquals("relay.example", second.getJSONObject("tls").getString("server_name"))
        assertEquals("/proxy", second.getString("path"))
        val target = second.getJSONObject("target")
        assertEquals("192.0.2.10", target.getString("server"))
        assertEquals("/dns-query", target.getString("path"))
        assertEquals("odoh.example", target.getJSONObject("tls").getString("server_name"))
        assertFalse(second.getJSONObject("tls").has("ech") || target.getJSONObject("tls").has("ech"))
    }

    @Test
    fun relayFieldsRoundTripAndOldEndpointsStayReadable() {
        DnsSettings.endpoint = odoh
        assertEquals(odoh, DnsSettings.endpoint)
        val saved = JSONObject(DataStore.configurationStore.getString(DnsSettings.ENDPOINT)!!)
        assertFalse(saved.has("url"))
        assertEquals(odoh.url, saved.getString("odohTarget"))
        saved.remove("relay")
        assertNull(DnsSettings.decodeEndpoint(saved.toString()))
        assertEquals(DnsEndpoint("https://dns.quad9.net/dns-query", "9.9.9.9"), DnsSettings.decodeEndpoint("""{"url":"https://dns.quad9.net/dns-query","bootstrap":"9.9.9.9"}"""))
        DnsSettings.endpoint = DnsEndpoint(quad9, "9.9.9.9")
        assertFalse(JSONObject(DataStore.configurationStore.getString(DnsSettings.ENDPOINT)!!).has("relay"))
    }

    @Test
    fun captivePortalExceptionIsOptInDeviceOnlyAndStandaloneOnly() {
        assertTrue(DnsSettings.CAPTIVE_PORTAL in DnsSettings.deviceOnly)
        DataStore.serviceMode = Key.MODE_VPN
        DnsSettings.enabled = true
        assertFalse(JSONObject(DnsSettings.policyJson(emptyList())).getBoolean("captive"))
        DnsSettings.captivePortal = true
        // Profile mode never sends names to the system resolver.
        assertFalse(JSONObject(DnsSettings.policyJson(emptyList())).getBoolean("captive"))
    }
}
