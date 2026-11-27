package xyz.nekobyte.nekobox.fmt.tailcat

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.buildConfig
import xyz.nekobyte.nekobox.fmt.parseUniversal
import xyz.nekobyte.nekobox.fmt.toUniversalLink
import xyz.nekobyte.nekobox.group.RawUpdater
import xyz.nekobyte.nekobox.ktx.app

/** Answers like the sidecar's tools; the public key it derives is the private key's digits reversed. */
internal class FakeTailcatTools(var parseCode: String? = null, var available: Boolean = true) : TailcatTools.Runner {
    val commands = mutableListOf<String>()

    override suspend fun run(command: String, input: String): String {
        commands += command
        if (!available) throw TailcatTools.Unavailable()
        return when (command) {
            "parse" -> if (parseCode == null) """{"ok":true,"hybrid":false,"psk":true,"relay":"default"}""" else """{"ok":false,"code":"$parseCode"}"""
            "pubkey" -> if (input == ZERO_KEY) """{"ok":false,"code":"malformed"}""" else """{"public":"nodekey:${input.removePrefix("privkey:").reversed()}"}"""
            else -> """{"private":"privkey:${"1".repeat(64)}","public":"nodekey:${"2".repeat(64)}"}"""
        }
    }

    companion object {
        const val ZERO_KEY = "privkey:0000000000000000000000000000000000000000000000000000000000000000"
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TailcatIngestTest {
    // Fictional, from the address alphabet.
    private val address = "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)
    private val privateKey = "privkey:" + "0123456789abcdef".repeat(4)
    private val derivedKey = "nodekey:" + "0123456789abcdef".repeat(4).reversed()
    private val tools = FakeTailcatTools()
    private val original = TailcatTools.runner

    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
        TailcatTools.runner = tools
    }

    @After
    fun tearDown() {
        TailcatTools.runner = original
    }

    private fun bean(edit: TailcatBean.() -> Unit = {}) = TailcatBean().apply {
        initializeDefaultValues()
        address = this@TailcatIngestTest.address
        clientPrivateKey = privateKey
        apps = mutableListOf("com.termux")
        edit()
    }

    private fun refusal(bean: TailcatBean): String = assertThrows(TailcatIngest.Refused::class.java) { runBlocking { TailcatIngest.normalize(bean) } }.message!!

    @Test
    fun normalizeDerivesThePublicKeyAgainAndClearsCustomJson() {
        val bean = bean {
            clientPublicKey = "nodekey:" + "f".repeat(64)
            customOutboundJson = """{"type":"direct"}"""
            customConfigJson = """{"route":{}}"""
            apps = mutableListOf(" com.termux ", "com.termux", "", "dev.example.herdr")
            address = " ${this@TailcatIngestTest.address}\n"
        }
        runBlocking { TailcatIngest.normalize(bean) }
        assertEquals(derivedKey, bean.clientPublicKey)
        assertEquals(address, bean.address)
        assertEquals("", bean.customOutboundJson)
        assertEquals("", bean.customConfigJson)
        assertEquals(listOf("com.termux", "dev.example.herdr"), bean.apps)
        assertEquals(listOf("parse", "pubkey"), tools.commands)
    }

    @Test
    fun aKeylessProfileHasNoPublicKey() {
        val bean = bean {
            clientPrivateKey = ""
            clientPublicKey = derivedKey
        }
        runBlocking { TailcatIngest.normalize(bean) }
        assertEquals("", bean.clientPublicKey)
        assertEquals(listOf("parse"), tools.commands)
    }

    @Test
    fun nearMissAddressesAreRefusedBeforeTheParser() {
        val invalid = app.getString(R.string.tailcat_address_invalid)
        for (nearMiss in listOf(
            "",
            "tc" + "A".repeat(63),
            "TC" + address.drop(2),
            "tc" + "A".repeat(2047),
            address.dropLast(1) + "+",
            address + "=",
            "https://$address",
        )) {
            assertEquals(nearMiss, invalid, refusal(bean { this.address = nearMiss }))
        }
        assertTrue(tools.commands.isEmpty())
        // The longest address the parser reads.
        runBlocking { TailcatIngest.normalize(bean { this.address = "tc" + "A".repeat(2046) }) }
    }

    @Test
    fun theParserDecidesTheRest() {
        tools.parseCode = "malformed"
        assertEquals(app.getString(R.string.tailcat_address_invalid), refusal(bean()))
        tools.parseCode = "legacy"
        assertEquals(app.getString(R.string.tailcat_address_legacy), refusal(bean()))
    }

    @Test
    fun badKeysAreRefused() {
        val invalid = app.getString(R.string.tailcat_key_invalid)
        for (key in listOf("privkey:" + "A".repeat(64), "privkey:" + "1".repeat(63), "1".repeat(72), "nodekey:" + "1".repeat(64))) {
            assertEquals(key, invalid, refusal(bean { clientPrivateKey = key }))
        }
        // Well formed, refused by the sidecar.
        assertEquals(invalid, refusal(bean { clientPrivateKey = FakeTailcatTools.ZERO_KEY }))
    }

    @Test
    fun relayListUrlsMustBeHttpsWithAHost() {
        val invalid = app.getString(R.string.tailcat_relay_list_invalid)
        for (url in listOf(
            "http://relays.example/derp.json",
            "https://user@relays.example/derp.json",
            "https://relays.example/derp.json#part",
            "https:///derp.json",
            "relays.example/derp.json",
            "https://relays.example/" + "a".repeat(2048),
        )) {
            assertEquals(url, invalid, refusal(bean { derpMapUrl = url }))
        }
        runBlocking { TailcatIngest.normalize(bean { derpMapUrl = "https://relays.example/derp.json" }) }
    }

    // Exit DNS goes through inet_pton, which Robolectric does not provide: TailcatToolsDeviceTest checks it on a device.

    @Test
    fun appsArePackageNames() {
        for (name in listOf("termux", "com..termux", "1com.termux", "com.termux/", "com.ter mux", privateKey, address)) {
            val message = refusal(bean { apps = mutableListOf("com.termux", name) })
            assertEquals(name, app.getString(R.string.tailcat_app_invalid), message)
            assertFalse(name, message.contains(name))
        }
        for (locale in listOf("en", "ru")) {
            val text = app.createConfigurationContext(android.content.res.Configuration().apply { setLocale(java.util.Locale(locale)) }).getString(R.string.tailcat_app_invalid)
            assertFalse(locale, text.contains("%"))
        }
    }

    @Test
    fun refusalsNeverRepeatTheAddressOrTheKey() {
        tools.available = false
        val message = refusal(bean())
        assertEquals(app.getString(R.string.tailcat_unavailable), message)
        assertFalse(message.contains(address) || message.contains(privateKey))
    }

    @Test
    fun anAnswerOutsideTheContractIsAFailedCheck() {
        val parseOk = """{"ok":true,"hybrid":false,"psk":true,"relay":"default"}"""
        // parse's answer, then pubkey's.
        for ((parse, pubkey) in listOf(
            "not json" to "",
            """{"ok":false,"code":"something"}""" to "",
            """{"ok":"true","hybrid":false,"psk":true,"relay":"default"}""" to "",
            """{"ok":1,"hybrid":false,"psk":true,"relay":"default"}""" to "",
            """{"ok":true}""" to "",
            """{"ok":true,"hybrid":"no","psk":true,"relay":"default"}""" to "",
            """{"ok":true,"hybrid":false,"psk":true,"relay":"relay.example"}""" to "",
            """{"code":"legacy"}""" to "",
            """{"ok":"false","code":"legacy"}""" to "",
            parseOk to """{"public":"nodekey:short"}""",
            parseOk to """{"public":7}""",
            parseOk to """{"ok":true}""",
            parseOk to """{"ok":false,"code":"legacy"}""",
            parseOk to """{"ok":"false","code":"malformed"}""",
            parseOk to """{"ok":false}""",
            // Contradicting itself: a success with a refusal code, a key with a refusal code, a refusal with a field
            // of the success.
            """{"ok":true,"hybrid":false,"psk":true,"relay":"default","code":"malformed"}""" to "",
            """{"ok":false,"code":"legacy","relay":"default"}""" to "",
            parseOk to """{"public":"nodekey:${"2".repeat(64)}","code":"malformed"}""",
            parseOk to """{"ok":false,"code":"malformed","public":"nodekey:${"2".repeat(64)}"}""",
        )) {
            TailcatTools.runner = TailcatTools.Runner { command, _ -> if (command == "parse") parse else pubkey }
            assertEquals("$parse $pubkey", app.getString(R.string.tailcat_check_failed), refusal(bean()))
        }
        TailcatTools.runner = TailcatTools.Runner { command, _ -> if (command == "parse") parseOk else """{"ok":false,"code":"malformed"}""" }
        assertEquals(app.getString(R.string.tailcat_key_invalid), refusal(bean()))
        for (genkey in listOf("""{"private":"privkey:${"1".repeat(64)}"}""", """{"private":"privkey:${"1".repeat(64)}","public":"nodekey:${"2".repeat(64)}","code":"malformed"}""", """{"ok":true,"private":"privkey:${"1".repeat(64)}","public":"nodekey:${"2".repeat(64)}"}""")) {
            TailcatTools.runner = TailcatTools.Runner { _, _ -> genkey }
            assertThrows(TailcatTools.Failed::class.java) { runBlocking { TailcatTools.generateKey() } }
        }
    }

    @Test
    fun noSecretInTextsAndLinks() {
        val bean = bean().also { runBlocking { TailcatIngest.normalize(it) } }
        for (text in listOf(bean.toString(), bean.displayAddress(), bean.displayName(), ProxyEntity().putBean(bean).displayName())) {
            assertFalse(text, text.contains(address) || text.contains(privateKey) || text.contains(derivedKey) || text.contains("com.termux"))
        }
        assertEquals("server.tailcat", bean.displayAddress())

        // The link carries the address, never the key or the apps, and an incoming link brings neither.
        val shared = parseUniversal(bean.toUniversalLink()) as TailcatBean
        assertEquals(address, shared.address)
        assertEquals("", shared.clientPrivateKey)
        assertEquals("", shared.clientPublicKey)
        assertEquals(emptyList<String>(), shared.apps)
        assertEquals(address, ProxyEntity().putBean(bean).toStdLink())
        // A crafted link with both, encoded without forSharing.
        val crafted = "sn://tailcat?" + xyz.nekobyte.nekobox.utils.Util.b64EncodeUrlSafe(xyz.nekobyte.nekobox.utils.Util.zlibCompress(KryoConverters.serialize(bean), 9))
        val incoming = parseUniversal(crafted) as TailcatBean
        assertEquals("", incoming.clientPrivateKey)
        assertEquals(emptyList<String>(), incoming.apps)
        assertEquals(address, incoming.address)
        // The stored bean keeps its grants.
        assertEquals(privateKey, bean.clientPrivateKey)
        assertEquals(listOf("com.termux"), bean.apps)
    }

    @Test
    fun aCloneHasNeitherTheKeyNorTheApps() {
        val bean = bean().also { runBlocking { TailcatIngest.normalize(it) } }
        val clone = bean.cloneForNewProfile()
        assertEquals("", clone.clientPrivateKey)
        assertEquals("", clone.clientPublicKey)
        assertEquals(emptyList<String>(), clone.apps)
        assertEquals(address, clone.address)
        assertEquals(privateKey, bean.clientPrivateKey)
    }

    @Test
    fun profileManagerNormalizesOnCreateAndUpdate() = runBlocking(Dispatchers.IO) {
        val group = ProfileDatabase.groupDao.createGroup(ProxyGroup(ungrouped = true))
        val created = ProfileManager.createProfile(group, bean { clientPublicKey = "nodekey:" + "f".repeat(64) })
        assertEquals(derivedKey, ProfileDatabase.proxyDao.getById(created.id)!!.tailcatBean!!.clientPublicKey)

        val edited = bean {
            clientPrivateKey = "privkey:" + "fedcba9876543210".repeat(4)
            clientPublicKey = derivedKey
        }
        ProfileManager.updateBean(created.id, edited)
        assertEquals("nodekey:" + "fedcba9876543210".repeat(4).reversed(), ProfileDatabase.proxyDao.getById(created.id)!!.tailcatBean!!.clientPublicKey)

        assertThrows(TailcatIngest.Refused::class.java) { runBlocking { ProfileManager.updateBean(created.id, bean { exitDns = "dns.google" }) } }
        assertThrows(TailcatIngest.Refused::class.java) { runBlocking { ProfileManager.createProfiles(group, listOf(bean(), bean { address = "tc" })) } }
        assertEquals(1, ProfileDatabase.proxyDao.getByGroup(group).size)
    }

    @Test
    fun aTailcatProfileIsNeverTheSelectedOne() {
        val profile = ProxyEntity(id = 7L).putBean(bean().also { runBlocking { TailcatIngest.normalize(it) } })
        assertFalse(profile.isSelectable())
        val refused = assertThrows(IllegalArgumentException::class.java) { ConfigBuilderTestEnv.io { buildConfig(profile) } }
        assertEquals(app.getString(R.string.tailcat_not_selectable), refused.message)
    }

    @Test
    fun aSubscriptionRefreshKeepsGrantsOnlyForTheSameAddress() = runBlocking {
        val stored = bean().also { TailcatIngest.normalize(it) }
        val same = bean {
            clientPrivateKey = ""
            apps = mutableListOf()
            name = "renamed"
        }
        assertFalse(RawUpdater.mergeTailcat(stored, same))
        assertEquals(privateKey, same.clientPrivateKey)
        assertEquals(derivedKey, same.clientPublicKey)
        assertEquals(listOf("com.termux"), same.apps)

        val moved = bean {
            address = "tcANOTHERfictionalADDRESS" + "Fictional0123456789_-".repeat(3)
            clientPrivateKey = ""
            apps = mutableListOf()
        }
        assertTrue(RawUpdater.mergeTailcat(stored, moved))
        assertFalse(moved.hasGrants())
        assertEquals("", moved.clientPublicKey)
    }
}
