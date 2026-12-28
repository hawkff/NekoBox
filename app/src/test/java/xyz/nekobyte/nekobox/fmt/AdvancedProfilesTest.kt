package xyz.nekobyte.nekobox.fmt

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import xyz.nekobyte.nekobox.proxy.config.ProtocolTemplate
import xyz.nekobyte.nekobox.ui.ServerCountries
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AdvancedProfilesTest {
    @Before
    fun prepare() = ConfigBuilderTestEnv.reset()

    private fun profile(example: ProtocolTemplate) = ProxyEntity().putBean(
        ConfigBean().applyDefaultValues().apply {
            name = example.title
            type = example.kind
            config = example.json
        },
    )

    @Test
    fun clientsAreRoutedByTagAndCannotAddPreferredRoutes() = ConfigBuilderTestEnv.io {
        for (example in ProtocolTemplate.entries) {
            val node = profile(example)
            val generated = buildConfig(node)
            val root = JSONObject(generated.config)
            val tag = root.getJSONObject("route").getString("final")
            val endpoint = example.singBoxType in tunnelEndpointTypes
            val array = root.getJSONArray(if (endpoint) "endpoints" else "outbounds")
            val actual = (0 until array.length()).map(array::getJSONObject).single { it.getString("tag") == tag }
            assertEquals(example.singBoxType ?: "xray-vless", actual.getString("type"))
            assertEquals("dns-direct", actual.getJSONObject("domain_resolver").getString("server"))
            assertFalse(root.getJSONObject("route").toString().contains("preferred_by"))
            assertEquals(tag, generated.profileTagMap[node.id])
            if (example.kind == 2 || example == ProtocolTemplate.TRUSTTUNNEL) {
                File("build/generated-core-configs/custom").apply { mkdirs() }.resolve("${example.name}.json").writeText(generated.config)
            }
        }
    }

    @Test
    fun trustTunnelMergesOverridesWithoutReplacingTheChainDetour() = ConfigBuilderTestEnv.io {
        val node = profile(ProtocolTemplate.TRUSTTUNNEL)
        val bean = node.configBean!!
        bean.config = JSONObject(bean.config!!).put("detour", "").toString()
        bean.customOutboundJson = """{"server_port":8443,"detour":"","tls":{"+alpn":["h2"]}}"""
        val single = JSONObject(buildConfig(node).config).getJSONArray("outbounds").getJSONObject(0)
        assertEquals(8443, single.getInt("server_port"))
        assertTrue(single.getJSONObject("tls").getBoolean("enabled"))
        assertEquals("h2", single.getJSONObject("tls").getJSONArray("alpn").getString(0))
        assertFalse(single.has("detour"))

        val front = ProfileDatabase.proxyDao.addProxy(profile(ProtocolTemplate.MASQUE))
        node.groupId = ProfileDatabase.groupDao.createGroup(ProxyGroup(frontProxy = front))
        bean.customOutboundJson = """{"detour":""}"""
        val chain = JSONObject(buildConfig(node).config)
        assertEquals(chain.getJSONArray("endpoints").getJSONObject(0).getString("tag"), chain.getJSONArray("outbounds").getJSONObject(0).getString("detour"))
    }

    @Test
    fun customOutboundCannotBypassTunnelValidation() = ConfigBuilderTestEnv.io {
        val node = profile(ProtocolTemplate.TRUSTTUNNEL)
        for (patch in listOf(
            """{"type":"direct"}""", """{"Type":"direct"}""", """{"detour":"direct"}""", """{"Detour":"direct"}""",
            """{"bind_interface":"wlan0"}""", """{"routing_mark":1}""", """{"protect_path":"private"}""",
            """{"tls":{"insecure":true}}""", """{"tls":{"enabled":false}}""", """{"tls":{"client_key_path":"private"}}""",
            """{"tls":{"ech":{"config_path":"private"}}}""", """{"password":""}""", """{"server_port":"8443"}""", "[]",
        )) {
            node.configBean!!.customOutboundJson = patch
            assertThrows(patch, IllegalArgumentException::class.java) { buildConfig(node) }
        }
        val endpoint = profile(ProtocolTemplate.MASQUE)
        endpoint.configBean!!.customOutboundJson = """{"server_port":8443}"""
        assertThrows(IllegalArgumentException::class.java) { buildConfig(endpoint) }
        val other = ProxyEntity().putBean(SOCKSBean().applyDefaultValues().apply { customOutboundJson = ProtocolTemplate.TRUSTTUNNEL.json })
        assertThrows(IllegalArgumentException::class.java) { buildConfig(other) }
        Unit
    }

    @Test
    fun rejectsUnsafeTunnelSettingsAndMixedXrayPolicies() {
        for (example in ProtocolTemplate.entries.filter { it.kind == 1 }) {
            val raw = JSONObject(example.json)
            assertFalse(validTunnelProfile(raw.put("system", true).toString()))
            raw.remove("system")
            assertFalse(validTunnelProfile(raw.put("detour", "direct").toString()))
        }
        val node = profile(ProtocolTemplate.XRAY_VLESS)
        DataStore.globalCustomConfig = """{"route":{"final":"direct"}}"""
        assertThrows(IllegalArgumentException::class.java) { ConfigBuilderTestEnv.io { buildConfig(node) } }
        DataStore.globalCustomConfig = ""
        node.configBean!!.config = JSONObject().put("routing", JSONObject()).put("outbounds", org.json.JSONArray().put(JSONObject(node.configBean!!.config!!))).toString()
        assertThrows(IllegalArgumentException::class.java) { ConfigBuilderTestEnv.io { buildConfig(node) } }
    }

    @Test
    fun priorityAndBalanceApplyOnlyToTheRunningGroup() = ConfigBuilderTestEnv.io {
        val primary = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Primary", isSelector = true, autoSelect = true))
        val backup = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Backup"))
        fun socks(group: Long, address: String) = ProxyEntity(groupId = group).putBean(
            SOCKSBean().applyDefaultValues().apply {
                serverAddress = address
                serverPort = 1080
                name = "proxy"
            },
        ).also { it.id = ProfileDatabase.proxyDao.addProxy(it) }
        val a = socks(primary, "192.0.2.1")
        val b = socks(backup, "192.0.2.2")
        fun configure(policy: SelectionPolicy) {
            val group = ProfileDatabase.groupDao.getById(primary)!!
            ProfileDatabase.groupDao.updateGroup(group.copy(selectionPolicy = policy.encoded()))
        }
        configure(SelectionPolicy(backups = listOf(backup), balance = true))
        val config = buildConfig(a)
        val selector = JSONObject(config.config).getJSONArray("outbounds").getJSONObject(0)
        assertTrue(config.advancedSelection && config.autoSelect)
        assertEquals("auto-selector", selector.getString("type"))
        assertTrue(selector.getBoolean("balance"))
        assertEquals(config.profileTagMap[a.id], selector.getJSONArray("tiers").getJSONArray(0).getString(0))
        assertEquals(config.profileTagMap[b.id], selector.getJSONArray("tiers").getJSONArray(1).getString(0))
        assertFalse(buildConfig(a, forTest = true).advancedSelection)
        assertFalse(buildConfig(a, forExport = true).advancedSelection)
        File("build/generated-core-configs/selector").apply { mkdirs() }.resolve("priority.json").writeText(config.config)
        val lookup = ServerCountries.lookup
        try {
            configure(SelectionPolicy(backups = listOf(backup), countries = setOf("DE")))
            ServerCountries.lookup = { "US\nDE" }
            assertEquals(setOf(b.id), buildConfig(a).profileTagMap.keys)
            ConfigBuilderTestEnv.rules(RuleEntity(outbound = a.id, domains = "full:explicit.example"))
            val explicit = buildConfig(a)
            val root = JSONObject(explicit.config)
            val members = root.getJSONArray("outbounds").getJSONObject(0).getJSONArray("outbounds")
            assertEquals(1, members.length())
            assertEquals(explicit.profileTagMap.getValue(b.id), members.getString(0))
            val rules = root.getJSONObject("route").getJSONArray("rules")
            val rule = (0 until rules.length()).map(rules::getJSONObject).single { "explicit.example" in it.toString() }
            assertEquals(explicit.profileTagMap.getValue(a.id), rule.getString("outbound"))
            ServerCountries.lookup = { "US\nUS" }
            assertThrows(IllegalArgumentException::class.java) { buildConfig(a) }
            val full = ProxyEntity(groupId = primary).putBean(ConfigBean().applyDefaultValues().apply { this.config = "{}" })
            assertThrows(IllegalArgumentException::class.java) { buildConfig(full) }
        } finally {
            ServerCountries.lookup = lookup
        }
        Unit
    }
}
