package xyz.nekobyte.nekobox.ui

import org.json.JSONArray
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.SubscriptionBean
import xyz.nekobyte.nekobox.database.preference.KeyValuePair
import xyz.nekobyte.nekobox.fmt.ArchivedBean
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.trojan.TrojanBean
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import xyz.nekobyte.nekobox.proxy.config.ProtocolTemplate
import xyz.nekobyte.nekobox.utils.Theme
import java.nio.ByteBuffer
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class BackupFormatV2Test {
    @Before
    fun setUp() = ConfigBuilderTestEnv.reset()

    @Test
    fun profileRoundTrip_preservesTypeAndBean() {
        val profile = ProxyEntity(
            id = 10L,
            groupId = 20L,
            userOrder = 30L,
            tx = 40L,
            rx = 50L,
            status = 1,
            ping = 123,
            uuid = "profile-uuid",
            error = "last error",
        ).apply {
            putBean(
                SOCKSBean().apply {
                    serverAddress = "192.0.2.10"
                    serverPort = 1080
                    username = "user"
                    password = "pass"
                    protocol = 2
                    name = "socks node"
                    initializeDefaultValues()
                },
            )
        }

        val decoded = BackupFormatV2.decodeProfile(BackupFormatV2.encodeProfile(profile))
        val bean = decoded.requireBean() as SOCKSBean

        assertEquals(profile.id, decoded.id)
        assertEquals(profile.groupId, decoded.groupId)
        assertEquals(profile.type, decoded.type)
        assertEquals(profile.userOrder, decoded.userOrder)
        assertEquals(profile.tx, decoded.tx)
        assertEquals(profile.rx, decoded.rx)
        assertEquals(profile.status, decoded.status)
        assertEquals(profile.ping, decoded.ping)
        assertEquals(profile.uuid, decoded.uuid)
        assertEquals(profile.error, decoded.error)
        assertEquals("192.0.2.10", bean.serverAddress)
        assertEquals(1080, bean.serverPort)
        assertEquals("user", bean.username)
        assertEquals("pass", bean.password)
        assertEquals(2, bean.protocol)
        assertEquals("socks node", bean.name)
    }

    @Test
    fun archivedProfileRoundTrip_preservesBytesAndStatistics() {
        val payload = ByteArray(5000) { it.toByte() }
        val profile = ProxyEntity(id = 31, groupId = 4, userOrder = 7, tx = 12, rx = 34, lifetimeTx = 1234, lifetimeRx = 5678)
            .putBean(ArchivedBean(9001, payload))
        val encoded = BackupFormatV2.encodeProfile(profile)
        val restored = BackupFormatV2.decodeProfile(encoded)
        assertEquals(profile.type, restored.type)
        assertEquals(profile.id, restored.id)
        assertEquals(profile.groupId, restored.groupId)
        assertEquals(profile.userOrder, restored.userOrder)
        assertEquals(profile.tx, restored.tx)
        assertEquals(profile.rx, restored.rx)
        assertEquals(profile.lifetimeTx, restored.lifetimeTx)
        assertEquals(profile.lifetimeRx, restored.lifetimeRx)
        org.junit.Assert.assertArrayEquals(payload, KryoConverters.serialize(restored.requireBean()))
        encoded.remove("lifetimeTx")
        encoded.remove("lifetimeRx")
        val older = BackupFormatV2.decodeProfile(encoded)
        assertEquals(0L, older.lifetimeTx)
        assertEquals(0L, older.lifetimeRx)
    }

    @Test
    fun anOlderRecordOfTailcatsTypeIdStaysTheArchiveItWas() {
        // A record written before Tailcat existed: type 29 could only be an archive, and the record does not say so.
        val payload = byteArrayOf(9, 0, -1, 42, 7)
        val bean = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(payload)
        val older = org.json.JSONObject(
            """{"id":5,"groupId":1,"type":29,"userOrder":1,"tx":0,"rx":0,"status":0,"ping":0,"uuid":"","error":null,"dirty":false,"bean":"$bean"}""",
        )
        val restored = BackupFormatV2.decodeProfile(older)
        val archive = restored.requireBean() as ArchivedBean
        assertEquals(ProxyEntity.TYPE_TAILCAT, archive.originalType)
        assertArrayEquals(payload, KryoConverters.serialize(archive))
        org.junit.Assert.assertFalse(restored.canBuild())

        // Written again, byte for byte, and now marked.
        val encoded = BackupFormatV2.encodeProfile(restored)
        assertEquals(bean, encoded.getString("bean"))
        org.junit.Assert.assertTrue(encoded.getBoolean("archived"))
        assertArrayEquals(payload, KryoConverters.serialize(BackupFormatV2.decodeProfile(encoded).requireBean()))

        // A Tailcat profile's own record stays a Tailcat profile.
        val tailcat = ProxyEntity(id = 6, groupId = 1).putBean(
            xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean().apply {
                initializeDefaultValues()
                address = "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)
            },
        )
        val record = BackupFormatV2.encodeProfile(tailcat)
        org.junit.Assert.assertFalse(record.getBoolean("archived"))
        assertEquals(tailcat.tailcatBean, BackupFormatV2.decodeProfile(record).tailcatBean)
    }

    @Test
    fun profileRoundTrip_trojanBeanPreservesFields() {
        val profile = ProxyEntity(id = 11L, groupId = 22L).apply {
            putBean(
                TrojanBean().apply {
                    serverAddress = "example.com"
                    serverPort = 443
                    password = "secret"
                    name = "trojan node"
                    initializeDefaultValues()
                },
            )
        }

        val decoded = BackupFormatV2.decodeProfile(BackupFormatV2.encodeProfile(profile))
        val bean = decoded.requireBean() as TrojanBean

        assertEquals(ProxyEntity.TYPE_TROJAN, decoded.type)
        assertEquals("example.com", bean.serverAddress)
        assertEquals(443, bean.serverPort)
        assertEquals("secret", bean.password)
        assertEquals("trojan node", bean.name)
    }

    @Test
    fun groupsRoundTrip_preservesBasicAndSubscriptionGroups() {
        val subscription = SubscriptionBean().apply {
            initializeDefaultValues()
            link = "https://example.com/sub"
            autoUpdate = true
            autoUpdateDelay = 30
            lastUpdated = 1234
        }
        val groups = listOf(
            ProxyGroup(
                id = 1L,
                userOrder = 2L,
                ungrouped = true,
                name = null,
                type = GroupType.BASIC,
                isSelector = true,
                autoSelect = true,
                frontProxy = 10L,
                landingProxy = 11L,
            ),
            ProxyGroup(
                id = 3L,
                userOrder = 4L,
                name = "subscription group",
                type = GroupType.SUBSCRIPTION,
                subscription = subscription,
            ),
        )

        val decoded = BackupFormatV2.decodeGroups(BackupFormatV2.encodeGroups(groups))

        assertEquals(2, decoded.size)
        assertEquals(1L, decoded[0].id)
        assertEquals(true, decoded[0].ungrouped)
        assertNull(decoded[0].name)
        assertEquals(true, decoded[0].isSelector)
        assertEquals(true, decoded[0].autoSelect)
        assertEquals(false, decoded[1].autoSelect)
        assertEquals(10L, decoded[0].frontProxy)
        assertEquals(11L, decoded[0].landingProxy)
        assertEquals(GroupType.SUBSCRIPTION, decoded[1].type)
        assertEquals("subscription group", decoded[1].name)
        assertEquals("https://example.com/sub", decoded[1].subscription!!.link)
        assertEquals(true, decoded[1].subscription!!.autoUpdate)
        assertEquals(30, decoded[1].subscription!!.autoUpdateDelay)
        assertEquals(1234, decoded[1].subscription!!.lastUpdated)
    }

    @Test
    fun ruleRoundTrip_preservesPackages() {
        val rule = RuleEntity(
            id = 5L,
            name = "rule",
            config = "config",
            userOrder = 6L,
            enabled = true,
            domains = "example.com",
            ip = "192.0.2.0/24",
            port = "443",
            sourcePort = "1000:2000",
            network = "tcp",
            source = "10.0.0.1",
            protocol = "tls",
            ruleset = "geoip-cn",
            outbound = -1L,
            packages = setOf("com.example.one", "com.example.two"),
        )

        val decoded = BackupFormatV2.decodeRule(BackupFormatV2.encodeRule(rule))

        assertEquals(rule.id, decoded.id)
        assertEquals(rule.name, decoded.name)
        assertEquals(rule.config, decoded.config)
        assertEquals(rule.userOrder, decoded.userOrder)
        assertEquals(rule.enabled, decoded.enabled)
        assertEquals(rule.domains, decoded.domains)
        assertEquals(rule.ip, decoded.ip)
        assertEquals(rule.port, decoded.port)
        assertEquals(rule.sourcePort, decoded.sourcePort)
        assertEquals(rule.network, decoded.network)
        assertEquals(rule.source, decoded.source)
        assertEquals(rule.protocol, decoded.protocol)
        assertEquals(rule.ruleset, decoded.ruleset)
        assertEquals(rule.outbound, decoded.outbound)
        assertEquals(rule.packages, decoded.packages)
    }

    @Test
    fun ruleDnsRoundTrip_preservesOptInAndAcceptsOlderBackups() {
        val rule = RuleEntity(
            packages = setOf("test.bank"),
            outbound = 42L,
            dnsThroughOutbound = true,
            dnsServer = "https://203.0.113.53/dns-query",
        )
        val json = BackupFormatV2.encodeRule(rule)
        assertEquals(rule, BackupFormatV2.decodeRule(json))
        json.remove("dnsThroughOutbound")
        json.remove("dnsServer")
        assertEquals(rule.copy(dnsThroughOutbound = false, dnsServer = ""), BackupFormatV2.decodeRule(json))
        json.put("dnsThroughOutbound", "invalid")
        org.junit.Assert.assertThrows(org.json.JSONException::class.java) { BackupFormatV2.decodeRule(json) }
    }

    @Test
    fun backupsProtectEngineOverridesAndStrictDefaultsFromOlderReaders() {
        val bean = TrojanBean().apply {
            initializeDefaultValues()
            password = "test-password"
        }
        val profile = ProxyEntity(id = 1, groupId = 1).putBean(bean)
        fun document(engine: String) = backupDocumentOf(listOf(profile), listOf(ProxyGroup(id = 1)), emptyList(), listOf(KeyValuePair(Key.PROXY_ENGINE).put(engine)))
        assertEquals(2, document(Key.ENGINE_XRAY).getInt("version"))
        val previousVersions = setOf(1, 2, 3, 5)
        val strict = backupDocumentOf(emptyList(), emptyList(), emptyList(), listOf(KeyValuePair(Key.PROXY_ENGINE).put(Key.ENGINE_XRAY_ONLY)))
        assertEquals(6, strict.getInt("version"))
        assertFalse(strict.getInt("version") in previousVersions)
        bean.proxyEngine = Key.ENGINE_AUTO
        for (engine in listOf(Key.ENGINE_SING_BOX, Key.ENGINE_XRAY_ONLY)) {
            val content = document(engine)
            assertEquals(6, content.getInt("version"))
            assertFalse(content.getInt("version") in previousVersions)
            val restored = decodeSections(content, true, false, false).profiles!!.single().requireBean() as TrojanBean
            assertEquals(Key.ENGINE_AUTO, restored.proxyEngine)
            assertEquals(bean.password, restored.password)
        }

        bean.proxyEngine = ""
        bean.type = "grpc"
        bean.grpcAuthority = "cdn.example"
        val grpc = document(Key.ENGINE_SING_BOX)
        assertEquals(6, grpc.getInt("version"))
        val restored = decodeSections(grpc, true, false, false).profiles!!.single().requireBean() as TrojanBean
        assertEquals(bean.grpcAuthority, restored.grpcAuthority)
        assertEquals(bean.password, restored.password)

        profile.putBean(
            ConfigBean().apply {
                initializeDefaultValues()
                type = 2
                config = ProtocolTemplate.XRAY_VLESS.json
            },
        )
        assertEquals(6, document(Key.ENGINE_SING_BOX).getInt("version"))
    }

    @Test
    fun settingsRoundTrip_preservesStringAndStringSetValues() {
        val settings = listOf(
            KeyValuePair(Key.PROXY_ENGINE).put(Key.ENGINE_XRAY),
            KeyValuePair("set-key").put(setOf("one", "two")),
        )

        val decoded = BackupFormatV2.decodeSettings(BackupFormatV2.encodeSettings(settings))

        assertEquals(Key.PROXY_ENGINE, decoded[0].key)
        assertEquals(KeyValuePair.TYPE_STRING, decoded[0].valueType)
        assertEquals(Key.ENGINE_XRAY, decoded[0].string)
        assertEquals("set-key", decoded[1].key)
        assertEquals(KeyValuePair.TYPE_STRING_SET, decoded[1].valueType)
        assertEquals(setOf("one", "two"), decoded[1].stringSet)
    }

    @Test
    fun settingsExportPreservesUnreadablePayloadsWhileImportRejectsThem() {
        val values = listOf(
            KeyValuePair("truncated").apply {
                valueType = KeyValuePair.TYPE_LONG
                value = byteArrayOf(1)
            },
            KeyValuePair("unknown").apply {
                valueType = 999
                value = byteArrayOf(2, 3)
            },
        )
        val encoded = BackupFormatV2.encodeSettings(values + KeyValuePair(Key.PLUGIN_SIGNER_APPROVALS).put(setOf("local-approval")))
        assertEquals(values.size, encoded.length())
        values.forEachIndexed { index, original ->
            val saved = BackupFormatV2.decodeSetting(encoded.getJSONObject(index))
            assertEquals(original.key, saved.key)
            assertEquals(original.valueType, saved.valueType)
            assertArrayEquals(original.value, saved.value)
            assertThrows(IllegalArgumentException::class.java) {
                BackupFormatV2.decodeSettings(JSONArray().put(encoded.getJSONObject(index)))
            }
        }
    }

    @Test
    fun widgetStylesStayOnTheirOwnDevice() {
        val styles = KeyValuePair(WidgetStyles.KEY).put("{}")
        org.junit.Assert.assertTrue(BackupFormatV2.isDeviceOnly(styles.key))
        assertEquals(0, BackupFormatV2.encodeSettings(listOf(styles)).length())
        assertEquals(emptyList<KeyValuePair>(), BackupFormatV2.decodeSettings(JSONArray().put(BackupFormatV2.encodeSetting(styles))))
    }

    @Test
    fun settingsExport_omitsPluginSignerApprovals() {
        val settings = listOf(
            KeyValuePair("ordinary").put("value"),
            KeyValuePair(Key.PLUGIN_SIGNER_APPROVALS).put(setOf("untrusted-import")),
            // What was picked lately stays on this device too.
            KeyValuePair(Key.RECENT_PICKS).put("12:5,6"),
        )

        val encoded = BackupFormatV2.encodeSettings(settings)
        assertEquals(
            listOf("ordinary"),
            (0 until encoded.length()).map { encoded.getJSONObject(it).getString("key") },
        )
        val decoded = BackupFormatV2.decodeSettings(encoded)

        assertEquals(listOf("ordinary"), decoded.map { it.key })
    }

    @Test
    fun settingsImport_stripsPluginSignerApprovalsFromV1AndV2Material() {
        val imported = listOf(
            KeyValuePair("ordinary").put("value"),
            KeyValuePair(Key.PLUGIN_SIGNER_APPROVALS).put(setOf("untrusted-import")),
        )

        assertEquals(
            listOf("ordinary"),
            BackupFormatV2.sanitizeSettings(imported).map { it.key },
        )
        val craftedV2 = JSONArray().apply {
            imported.forEach { put(BackupFormatV2.encodeSetting(it)) }
        }
        assertEquals(
            listOf("ordinary"),
            BackupFormatV2.decodeSettings(craftedV2).map { it.key },
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun settingsImport_takesARetiredThemeAsTheThemeItApplies() {
        // A v1 backup holds the theme as an int, a v2 one as a long; another key with the same value stays.
        val imported = listOf(
            KeyValuePair(Key.APP_THEME).put(Theme.RETIRED_ACCENTS.last),
            KeyValuePair(Key.APP_THEME).put(Theme.RETIRED_DRACULA.toLong()),
            KeyValuePair(Key.APP_THEME).put(Theme.NORD.toLong()),
            // Its low 32 bits name Nord; outside Int's range it is unknown, so the default.
            KeyValuePair(Key.APP_THEME).put((1L shl 32) + Theme.NORD),
            KeyValuePair("ordinary").put(Theme.RETIRED_ACCENTS.last.toLong()),
        )

        assertEquals(
            listOf(Theme.DYNAMIC, Theme.DRACULA_M3, Theme.NORD, Theme.DARK_HIGH_CONTRAST, Theme.RETIRED_ACCENTS.last).map(Int::toLong),
            BackupFormatV2.sanitizeSettings(imported).map { it.long },
        )
    }

    @Test
    fun settingsExport_writesARetiredThemeAsTheThemeItApplies() {
        val stored = listOf(KeyValuePair(Key.APP_THEME).put(Theme.RETIRED_ACCENTS.first.toLong()), KeyValuePair("ordinary").put(Theme.RETIRED_ACCENTS.first.toLong()))

        val encoded = BackupFormatV2.encodeSettings(stored)

        // Read without the decoder, which maps the theme too.
        val raw = (0 until encoded.length()).map { encoded.getJSONObject(it) }.associate { it.getString("key") to ByteBuffer.wrap(Base64.getUrlDecoder().decode(it.getString("value"))).long }
        assertEquals(mapOf(Key.APP_THEME to Theme.DYNAMIC.toLong(), "ordinary" to Theme.RETIRED_ACCENTS.first.toLong()), raw)
        // The rows given stay as they were.
        assertEquals(Theme.RETIRED_ACCENTS.first.toLong(), stored[0].long)
    }
}
