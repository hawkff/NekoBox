package xyz.nekobyte.nekobox.fmt

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsEchRole
import xyz.nekobyte.nekobox.dns.DnsEndpoint
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsResolverEch
import xyz.nekobyte.nekobox.dns.DnsSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DnsResolverEchTest {
    private val config = "AEb+DQBCAAAgACAHo3y8FCCTyLdV3BsQ6Gy0JjdK0WqoU+0L38CyuG0cfAAMAAEAAQABAAIAAQADAAtleGFtcGxlLmNvbQAA"
    private val pem = listOf("-----BEGIN ECH CONFIGS-----", config, "-----END ECH CONFIGS-----")
    private val primary = DnsEndpoint("https://resolver.example:8443/private", "192.0.2.1")
    private val backup = DnsEndpoint("tls://backup.example:8853", "2001:db8::53")

    @Before
    fun reset() = ConfigBuilderTestEnv.reset()

    private fun enable(role: DnsEchRole, endpoint: DnsEndpoint) {
        val raw = DnsResolverEch.encode(role, endpoint.url, endpoint.bootstrap, pem.joinToString("\n"))
        assertFalse(raw.contains(endpoint.url))
        DataStore.configurationStore.putString(role.key, raw)
    }

    @Test
    fun onlyNamedDohAndDotWithAnExplicitIpAndInlineConfig() {
        assertEquals(4, DnsResolverEch.keys.size)
        assertTrue(DnsSettings.deviceOnly.containsAll(DnsResolverEch.keys))
        for (url in listOf(
            "local", "resolver.example", "udp://resolver.example", "tcp://resolver.example", "quic://resolver.example",
            "h3://resolver.example", "https://192.0.2.1", "tls://[2001:db8::1]", "tls://127.1", "https://bad_name.example",
            "https://name:password@resolver.example", "tls://resolver.example/wrong", "https://resolver.example/#secret",
        )) {
            assertNull(url, DnsResolverEch.serverName(url))
        }
        for (ip in listOf("", "resolver.example", "0.0.0.0", "::", "224.0.0.1", "192.0.2.1:53")) {
            assertThrows(IllegalArgumentException::class.java) { DnsResolverEch.encode(DnsEchRole.REMOTE, primary.url, ip, config) }
        }
        for (invalid in listOf("", " ", "https://config.example", "AQIDBA==")) {
            assertThrows(IllegalArgumentException::class.java) { DnsResolverEch.encode(DnsEchRole.REMOTE, primary.url, primary.bootstrap, invalid) }
        }
    }

    @Test
    fun profileDefaultsDialLiteralIpsAndKeepNamesPortsPathsAndDetours() {
        val remote = primary.copy(url = "${primary.url}?key=secret")
        enable(DnsEchRole.REMOTE, remote)
        val server = profileDnsServer(remote.url, "dns-remote", "dns-direct", "proxy")
        assertEquals(remote.bootstrap, server.server)
        assertEquals(8443, server.server_port)
        assertEquals("/private?key=secret", server.path)
        assertEquals("proxy", server.detour)
        assertNull(server.domain_resolver)
        assertEquals(true, server.tls?.enabled)
        assertEquals("resolver.example", server.tls?.server_name)
        assertEquals(true, server.tls?.ech?.enabled)
        assertEquals(pem, server.tls?.ech?.config)
        assertNull(server.tls?.insecure)
        val unchanged = profileDnsServer(remote.url, "dns-direct", "dns-local")
        assertNull(unchanged.tls)
        assertEquals("dns-local", unchanged.domain_resolver?.server)
        enable(DnsEchRole.DIRECT, backup)
        val direct = profileDnsServer(backup.url, "dns-direct", "dns-local")
        assertEquals(backup.bootstrap, direct.server)
        assertEquals(8853, direct.server_port)
        assertNull(direct.domain_resolver)
        assertNull(direct.detour)
        assertEquals("backup.example", direct.tls?.server_name)
        assertEquals(pem, direct.tls?.ech?.config)
        val rule = proxyRuleDnsServer(remote.url, "dns-rule-1", "other-proxy")
        assertNull(rule.tls)
        rule.applyRemoteDnsEch(remote.url)
        assertEquals(remote.bootstrap, rule.server)
        assertEquals("other-proxy", rule.detour)
        assertEquals(pem, rule.tls?.ech?.config)
        assertNull(dnsServer(remote.url, "dns-remote", "dns-direct", "wireguard").tls)
    }

    @Test
    fun changedProfileOrDamagedBindingCannotDowngradeToPlainTlsOrAutomaticEch() {
        enable(DnsEchRole.REMOTE, primary)
        for (url in listOf("local", "192.0.2.1", backup.url, "https://resolver.example:8443/private?key=secret", "https://resolver.example/private")) {
            val error = assertThrows(IllegalArgumentException::class.java) { profileDnsServer(url, "dns-remote", "dns-direct") }
            assertFalse(error.message.orEmpty().contains("secret"))
        }
        val store = DataStore.configurationStore
        val key = DnsEchRole.REMOTE.key
        val raw = requireNotNull(store.getString(key))
        store.putString(DnsEchRole.DIRECT.key, raw)
        assertThrows(IllegalArgumentException::class.java) { profileDnsServer(primary.url, "dns-direct", "dns-local") }
        for (bad in listOf("", "bad", raw.replace(primary.bootstrap, "192.0.2.2"), raw.removeSuffix(config), raw.replace(config, "AQIDBA=="))) {
            store.putString(key, bad)
            assertThrows(IllegalArgumentException::class.java) { profileDnsServer(primary.url, "dns-remote", "dns-direct") }
        }
    }

    @Test
    fun standaloneFallbackIsOptionalButNeverWeakerThanPrimary() {
        fun servers(endpoint: DnsEndpoint, secondary: DnsEndpoint?) = JSONObject(
            StandaloneDnsConfig.build(DnsMode.DNS_ONLY, endpoint, secondary, DnsResolverEch.localConfigs()),
        ).getJSONObject("dns").getJSONArray("servers")
        enable(DnsEchRole.PRIMARY, primary)
        assertEquals(1, servers(primary, null).length())
        assertThrows(IllegalArgumentException::class.java) { servers(primary, backup) }
        assertThrows(IllegalArgumentException::class.java) { servers(primary.copy(bootstrap = "192.0.2.2"), null) }
        enable(DnsEchRole.SECONDARY, backup)
        val both = servers(primary, backup)
        assertEquals(2, both.length())
        for ((index, endpoint) in listOf(primary, backup).withIndex()) {
            val server = both.getJSONObject(index)
            assertEquals(endpoint.bootstrap, server.getString("server"))
            assertFalse(server.has("domain_resolver"))
            val tls = server.getJSONObject("tls")
            assertTrue(tls.getBoolean("enabled"))
            assertFalse(tls.optBoolean("insecure"))
            assertEquals(listOf("resolver.example", "backup.example")[index], tls.getString("server_name"))
            val ech = tls.getJSONObject("ech")
            assertTrue(ech.getBoolean("enabled"))
            assertEquals(pem, (0..2).map { ech.getJSONArray("config").getString(it) })
        }
        assertEquals("resolver.example", both.getJSONObject(0).getJSONObject("headers").getString("Host"))
        assertThrows(IllegalArgumentException::class.java) { servers(primary, backup.copy(bootstrap = "2001:db8::54")) }
        DataStore.configurationStore.remove(DnsEchRole.PRIMARY.key)
        assertFalse(servers(primary, backup).getJSONObject(0).getJSONObject("tls").has("ech"))
        DataStore.configurationStore.putString(DnsEchRole.SECONDARY.key, "broken")
        assertThrows(IllegalArgumentException::class.java) { servers(primary, backup) }
        assertEquals(1, servers(primary, null).length())
    }
}
