package xyz.nekobyte.nekobox.dns

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.StandaloneDnsConfig
import xyz.nekobyte.nekobox.ui.BackupFormatV2

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DnsPolicyTest {
    @Before
    fun reset() {
        ConfigBuilderTestEnv.reset()
    }

    @Test
    fun everyHostedProviderIsValidAndEveryCommunityListHasASeparateSource() {
        val all = dnsPresets(RuntimeEnvironment.getApplication())
        val community = all.filter { it.group == DnsPresetGroup.COMMUNITY }
        assertEquals(12, community.size)
        assertEquals(6, all.count { it.group == DnsPresetGroup.CONTROL_D })
        assertEquals(community.map { it.name }, communityLists().map { it.first })
        assertEquals(all.size, all.map { it.endpoint.url }.distinct().size)
        for (preset in all) {
            assertTrue(preset.name, validStandaloneEndpoint(preset.endpoint))
            val config = JSONObject(StandaloneDnsConfig.build(DnsMode.DNS_ONLY, preset.endpoint))
            val server = config.getJSONObject("dns").getJSONArray("servers").getJSONObject(0)
            assertEquals(preset.endpoint.bootstrap, server.getString("server"))
            assertEquals("https", server.getString("type"))
        }
        for ((_, url) in communityLists()) assertFalse(checkedDnsListUrl(url).host == "freedns.controld.com")
    }

    @Test
    fun bootstrapMustBeLiteralAndListsCannotRedirectToPlaintextOrLoopback() {
        val valid = DnsEndpoint("https://resolver.example/dns-query", "192.0.2.3")
        assertTrue(validStandaloneEndpoint(valid))
        for (v in listOf("https://name@resolver.example", "http://resolver.example", "tls://resolver.example/path", "https://resolver.example/#secret", "https://127.0.0.1")) {
            assertFalse(v, validStandaloneEndpoint(valid.copy(url = v)))
        }
        for (ip in listOf("", "dns.example", "not an ip", "009.009.009.009", "0.0.0.0", "::")) assertFalse(validStandaloneEndpoint(valid.copy(bootstrap = ip)))
        for (url in listOf("http://example.org", "https://127.0.0.1/list", "https://[::1]/", "https://[fd00::1]/", "https://10.1.1.1/", "https://host@site.example/")) {
            assertTrue(url, runCatching { checkedDnsListUrl(url) }.isFailure)
        }
    }

    @Test
    fun policyIsIndependentOfRoutingAndDoesNotTransferInBackups() = runBlocking {
        DataStore.serviceMode = Key.MODE_VPN
        DataStore.globalMode = true
        DataStore.enableDnsRouting = false
        DataStore.killSwitch = true
        DataStore.selectedProxy = 123
        assertEquals("", DnsSettings.policyJson())
        DnsSettings.enabled = true
        DnsSettings.deny = "blocked.example"
        DnsSettings.allow = "allow.example"
        DnsSettings.history = true
        val policy = JSONObject(DnsSettings.policyJson())
        assertEquals("blocked.example", policy.getJSONArray("deny").getString(0))
        assertTrue(policy.getBoolean("builtin"))
        assertFalse(policy.getBoolean("history"))
        assertTrue(DnsSettings.deviceOnly.all(BackupFormatV2::isDeviceOnly))
        DnsSettings.selectMode(DnsMode.DNS_ONLY, false)
        assertFalse(DnsSettings.canEnableKillSwitch)
        DnsSettings.selectMode(DnsMode.DNS_ONLY, true)
        assertTrue(DnsSettings.canEnableKillSwitch)
        assertTrue(DnsSettings.local && DnsSettings.dnsOnlyConsent)
        DnsSettings.selectMode(DnsMode.FULL_LOCAL, false)
        assertFalse(DnsSettings.dnsOnlyConsent)
        assertFalse(DnsSettings.selectServiceMode(Key.MODE_PROXY))
        DnsSettings.selectMode(DnsMode.PROFILE, false)
        assertTrue(DnsSettings.selectServiceMode(Key.MODE_PROXY))
        assertTrue(runCatching { DnsSettings.selectMode(DnsMode.FULL_LOCAL, false) }.isFailure)
        assertEquals(DnsMode.PROFILE, DnsSettings.mode)
        assertTrue(DataStore.killSwitch)
        assertEquals(123L, DataStore.selectedProxy)
        assertTrue(DataStore.globalMode)
        assertFalse(DataStore.enableDnsRouting)
    }
}
