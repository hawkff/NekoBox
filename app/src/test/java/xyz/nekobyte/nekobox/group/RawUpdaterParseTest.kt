package xyz.nekobyte.nekobox.group

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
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
import xyz.nekobyte.nekobox.fmt.amneziawg.AmneziaWGBean
import xyz.nekobyte.nekobox.fmt.hysteria.HysteriaBean
import xyz.nekobyte.nekobox.fmt.shadowsocks.ShadowsocksBean
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.trojan.TrojanBean
import xyz.nekobyte.nekobox.fmt.v2ray.StandardV2RayBean
import xyz.nekobyte.nekobox.fmt.v2ray.VMessBean
import xyz.nekobyte.nekobox.fmt.v2ray.parseV2RayN
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardBean
import xyz.nekobyte.nekobox.ktx.ImportTooLargeException
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.MAX_IMPORT_BYTES
import xyz.nekobyte.nekobox.ktx.SubscriptionFoundException
import xyz.nekobyte.nekobox.ktx.decodeEscapedQuerySeparators
import xyz.nekobyte.nekobox.ktx.parseProxies
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import java.net.URLEncoder
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RawUpdaterParseTest {

    private lateinit var originalLogSink: (String) -> Unit

    @Before
    fun setUp() {
        originalLogSink = Logs.sink
        Logs.sink = {}
    }

    @After
    fun tearDown() {
        Logs.sink = originalLogSink
    }

    @Test
    fun clashBasic_parsesShadowsocksAndVmess() = runTest {
        val beans = RawUpdater.parseRaw(fixture("clash-basic.yaml"))!!

        assertEquals(2, beans.size)
        val shadowsocks = beans.filterIsInstance<ShadowsocksBean>().single()
        assertEquals("192.0.2.1", shadowsocks.serverAddress)
        assertEquals(443, shadowsocks.serverPort)
        assertEquals("aes-128-gcm", shadowsocks.method)
        assertEquals("alpha", shadowsocks.password)
        val vmess = beans.filterIsInstance<VMessBean>().single()
        assertEquals("example.com", vmess.serverAddress)
        assertEquals(8443, vmess.serverPort)
        assertEquals("00000000-0000-4000-8000-000000000001", vmess.uuid)
    }

    @Test
    fun clashMalformedNode_skipsOnlyMalformedEntry() = runTest {
        val beans = RawUpdater.parseRaw(fixture("clash-malformed.yaml"))!!

        assertEquals(2, beans.size)
        assertEquals(listOf("ss-first", "vm-last"), beans.map { it.displayName() })
    }

    @Test
    fun clashUnknownGlobalTag_isRejected() = runTest {
        assertNull(RawUpdater.parseRaw(fixture("clash-unknown-tag.yaml")))
    }

    @Test
    fun clashCollectionAliases_overLimitAreRejected() = runTest {
        val input = buildString {
            appendLine("node: &node")
            appendLine("  name: repeated")
            appendLine("  type: ss")
            appendLine("  server: 192.0.2.3")
            appendLine("  port: 443")
            appendLine("  cipher: aes-128-gcm")
            appendLine("  password: alpha")
            appendLine("proxies:")
            repeat(201) { appendLine("  - *node") }
        }

        assertNull(RawUpdater.parseRaw(input))
    }

    @Test
    fun base64UriList_parsesShadowsocksAndSocks() = runTest {
        val links = listOf(
            "ss://aes-128-gcm:alpha@example.com:443#ss-one",
            "socks://reader:beta@192.0.2.8:1080#socks-one",
        ).joinToString("\n")
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(links.toByteArray())

        val beans = RawUpdater.parseRaw(encoded)!!

        assertEquals(2, beans.size)
        assertTrue(beans.any { it is ShadowsocksBean && it.password == "alpha" })
        assertTrue(
            beans.any {
                it is SOCKSBean && it.serverAddress == "192.0.2.8" &&
                    it.serverPort == 1080 && it.username == "reader" && it.password == "beta"
            },
        )
    }

    @Test
    fun singboxOutbounds_wrapsOutboundAsConfigBean() = runTest {
        val bean = RawUpdater.parseRaw(fixture("singbox-outbounds.json"))!!.single() as ConfigBean
        val config = JSONObject(bean.config)

        assertEquals(1, bean.type)
        assertEquals("edge-one", bean.name)
        assertEquals("socks", config.getString("type"))
        assertEquals("192.0.2.9", config.getString("server"))
        assertEquals(1080, config.getInt("server_port"))
    }

    @Test
    fun wireguardConfig_parsesPeerAndFileName() = runTest {
        val bean = RawUpdater.parseRaw(fixture("wireguard.conf"), "office.conf")!!.single() as WireGuardBean

        assertEquals("office", bean.name)
        assertEquals("192.0.2.2/32", bean.localAddress)
        assertEquals("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", bean.privateKey)
        assertEquals("example.com", bean.serverAddress)
        assertEquals(51820, bean.serverPort)
        assertEquals("BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=", bean.peerPublicKey)
    }

    @Test
    fun emptyInput_returnsNull() = runTest {
        assertNull(RawUpdater.parseRaw(""))
    }

    @Test
    fun commentHeaders_workOutsideAndInsideBase64WithBothAlphabets() = runTest {
        val title = "Example подписка"
        val links = "ss://aes-128-gcm:alpha@192.0.2.1:443#first\nsocks://192.0.2.2:1080#second"
        val header = "\uFEFF # Profile-Title: base64:${encode(title)}\r\n" +
            "# SUBSCRIPTION-USERINFO: upload=1; download=2; total=100\r\n" +
            "#support-url: https://support.example/help\r\n" +
            "#announce: clash://install-config?url=https://announcement.example/\r\n\r\n"
        val inputs = listOf(
            header + links,
            header + encode(links).chunked(30).joinToString("\n# comment\n"),
            encode(header + links),
            Base64.getUrlEncoder().withoutPadding().encodeToString((header + links).toByteArray()),
        )
        for (input in inputs) {
            val content = RawUpdater.readSubscriptionContent(input)
            assertEquals(title, content.title)
            assertEquals("upload=1; download=2; total=100", content.userinfo)
            assertEquals(listOf("first", "second"), RawUpdater.parseRaw(input)!!.map { it.name })
        }
    }

    @Test
    fun comments_neverBecomeProfilesOrSubscriptionCandidates() = runTest {
        val comments = """
            # support-url: https://support.example/help
              # announce: https://announcement.example/
            # hidden-proxy: https://reader:password@192.0.2.3:443
            # sn://subscription?url=https://ignored.example/
            # clash://install-config?url=https://ignored.example/
        """.trimIndent()
        for (input in listOf(comments, encode(comments))) {
            assertNull(RawUpdater.parseRaw(input))
        }
        assertTrue(parseProxies(comments).isEmpty())
        assertEquals("kept", RawUpdater.parseRaw("$comments\nsocks://192.0.2.4:1080#kept")!!.single().name)
    }

    @Test
    fun bodyMetadata_isPreambleOnlyAndOuterFirst() {
        val inner = "#profile-title: Inner\n#subscription-userinfo: download=2\nsocks://192.0.2.4:1080#kept"
        val content = RawUpdater.readSubscriptionContent("#profile-title: Outer\n#profile-title: Duplicate\n${encode(inner)}")
        assertEquals("Outer", content.title)
        assertEquals("download=2", content.userinfo)
        assertNull(RawUpdater.readSubscriptionContent("socks://192.0.2.4:1080\n#profile-title: Late").title)
        assertNull(RawUpdater.readSubscriptionContent("#profile-title:\n#support-url: https://support.example").title)
    }

    @Test
    fun providerMetadata_isPreambleOnlyOuterFirstAndKnownKeysOnly() {
        val inner = "#support-url: https://inner.example\n#announce: base64:${encode("Inner")}\nsocks://192.0.2.4:1080#kept"
        val content = RawUpdater.readSubscriptionContent(
            "#Support-URL: https://outer.example\n#support-url: https://duplicate.example\n#routing: sn://routing/abc\n" +
                "#profile-update-interval: 12\n#hidden-proxy: socks://192.0.2.3:1080\n#announce:\n${encode(inner)}",
        )
        assertEquals(
            mapOf(
                "support-url" to "https://outer.example",
                "routing" to "sn://routing/abc",
                "profile-update-interval" to "12",
                "announce" to "base64:${encode("Inner")}",
            ),
            content.meta,
        )
        assertTrue(RawUpdater.readSubscriptionContent("socks://192.0.2.4:1080\n#support-url: https://late.example").meta.isEmpty())
    }

    @Test
    fun malformedOrEmptyBase64Titles_areIgnored() {
        for (title in listOf("", "base64:", "base64:!!!", "base64:/w==", "base64:${encode("\n")}")) {
            assertNull(RawUpdater.decodeProfileTitle(title))
        }
        assertEquals("Example", RawUpdater.decodeProfileTitle("  Example  "))
        assertEquals("Example", RawUpdater.decodeProfileTitle("BASE64:${encode("Example")}"))
        assertEquals("Fallback", RawUpdater.readSubscriptionContent("#profile-title: base64:!!!\n#profile-title: Fallback").title)
    }

    @Test
    fun commentPrefixedStructuredFormats_preserveExistingParsers() = runTest {
        for (fixtureName in listOf("clash-basic.yaml", "singbox-outbounds.json", "wireguard.conf")) {
            val input = "#profile-title: Example\n#support-url: https://support.example\n${fixture(fixtureName)}"
            val expected = RawUpdater.parseRaw(fixture(fixtureName))!!.map { it.javaClass }
            assertEquals(expected, RawUpdater.parseRaw(input)!!.map { it.javaClass })
            assertEquals(expected, RawUpdater.parseRaw(encode(input))!!.map { it.javaClass })
        }
    }

    @Test
    fun emptyAndWhollyMalformedStructuredInput_returnsNull() = runTest {
        for (input in listOf("{}", "[]", "{\"outbounds\":[]}", "proxies: []", "proxies: [{type: unsupported}]", "proxies: [{type: socks5, port: invalid}]")) {
            assertNull(input, RawUpdater.parseRaw(input))
            assertNull(RawUpdater.parseRaw(encode(input)))
        }
        assertNull(RawUpdater.parseRaw("{\"outbounds\":[]} trailing"))
    }

    @Test
    fun jsonArray_skipsMalformedEntriesAndKeepsValidOutbounds() = runTest {
        val input = """[{"method":[]}, {"server":"192.0.2.9","server_port":1080,"type":"socks"}, false]"""
        val bean = RawUpdater.parseRaw(input)!!.single() as ConfigBean
        assertEquals("192.0.2.9", JSONObject(bean.config).getString("server"))
    }

    @Test
    fun deeplyNestedJson_yieldsNoProfilesInsteadOfCrashing() = runTest {
        assertNull(RawUpdater.parseRaw("[".repeat(1_000_000)))
    }

    @Test
    fun jsonEndpointValidation_preservesHysteria2PortStorage() = runTest {
        val bean = RawUpdater.parseRaw("""{"server":"192.0.2.3:8443","auth":"example"}""")!!.single() as HysteriaBean
        assertEquals("192.0.2.3", bean.serverAddress)
        assertEquals("8443", bean.serverPorts)
        assertEquals("", bean.customConfigJson)
        assertNull(RawUpdater.parseRaw("""{"server":"192.0.2.3:8443","up_mbps":10,"auth_str":"example"}"""))
    }

    @Test
    fun parserFailures_doNotLogHeadersCredentialsOrYamlSnippets() = runTest {
        val logs = mutableListOf<String>()
        Logs.sink = { logs.add(it) }
        val marker = "private-parser-marker"
        val malformed = "proxies:\n  - type: socks5\n    server: $marker.example\n    port: $marker\n"
        assertNull(RawUpdater.parseRaw("#profile-title: $marker\n$malformed"))
        assertNull(RawUpdater.parseRaw("proxies: !!invalid.$marker {}"))
        assertNull(RawUpdater.parseRaw("#profile-title: $marker\n${encode("{invalid $marker")}"))
        assertFalse(logs.joinToString("\n").contains(marker))
    }

    @Test
    fun parsingSingleSubscriptionUrl_doesNotFetchBeforeConfirmation() = runTest {
        val failure = runCatching { RawUpdater.parseRaw("https://subscription.example/list") }.exceptionOrNull()
        assertTrue(failure is SubscriptionFoundException)
        val encodedFailure = runCatching { RawUpdater.parseRaw(encode("https://subscription.example/list")) }.exceptionOrNull()
        assertTrue(encodedFailure is SubscriptionFoundException)
    }

    @Test
    fun subscriptionCandidate_preservesRefusedNodesInReport() = runTest {
        val report = ImportReport()
        val failure = runCatching {
            RawUpdater.parseContent("https://provider.example/renew\nmieru://example", report = report)
        }.exceptionOrNull()
        assertTrue(failure is SubscriptionFoundException)
        assertEquals(ImportFormat.LINKS, report.format)
        assertEquals(listOf("mieru"), report.failed)
    }

    @Test
    fun contentNormalization_preservesByteLimit() {
        assertThrows(ImportTooLargeException::class.java) {
            RawUpdater.readSubscriptionContent("#".repeat(MAX_IMPORT_BYTES.toInt() + 1))
        }
        assertThrows(ImportTooLargeException::class.java) {
            RawUpdater.readSubscriptionContent("€".repeat(MAX_IMPORT_BYTES.toInt() / 3 + 1))
        }
    }

    @Test
    fun clashPluginTlsUsesTlsFlagNotTransportMode() = runTest {
        for (tls in listOf(false, true)) {
            val bean = RawUpdater.parseRaw(
                """
                proxies:
                  - type: ss
                    server: node.example
                    port: 443
                    cipher: aes-128-gcm
                    password: example
                    plugin: v2ray-plugin
                    plugin-opts:
                      mode: websocket
                      tls: $tls
                """.trimIndent(),
            )!!.single() as ShadowsocksBean
            assertEquals(tls, "tls" in bean.plugin!!.split(';'))
            assertTrue(bean.plugin!!.contains("mode=websocket"))
        }
    }

    @Test
    fun clashXhttpOptionsDoNotDependOnNetworkKeyOrder() = runTest {
        val options = """
                    xhttp-opts:
                      host: front.example
                      path: /tunnel
                      mode: packet-up
                      no-grpc-header: true
        """.trimIndent().prependIndent("    ")
        for (transport in listOf("    network: xhttp\n$options", "$options\n    network: xhttp")) {
            val bean = RawUpdater.parseRaw(
                "proxies:\n  - type: vless\n    server: node.example\n    port: 443\n" +
                    "    uuid: 00000000-0000-4000-8000-000000000001\n$transport",
            )!!.single() as VMessBean
            assertEquals("xhttp", bean.type)
            assertEquals("front.example", bean.host)
            assertEquals("/tunnel", bean.path)
            assertEquals("packet-up", bean.xhttpMode)
            assertTrue(JSONObject(bean.xhttpExtra).getBoolean("no_grpc_header"))
        }
    }

    @Test
    fun clashNodesWhoseTransportOrSecurityHasNoCounterpart_areSkippedNotDowngraded() = runTest {
        val uuid = "00000000-0000-4000-8000-000000000001"
        val yaml = """
            proxies:
              - {name: split, type: vless, server: 192.0.2.1, port: 443, uuid: $uuid, network: splithttp, xhttp-opts: {path: /x, headers: {X-Edge: one}, reuse-settings: {max-concurrency: "16-32"}}}
              - {name: kcp, type: vmess, server: 192.0.2.2, port: 443, uuid: $uuid, cipher: auto, network: kcp}
              - {name: download, type: vless, server: 192.0.2.3, port: 443, uuid: $uuid, network: xhttp, xhttp-opts: {download-settings: {path: /down}}}
              - {name: mode, type: vless, server: 192.0.2.4, port: 443, uuid: $uuid, network: xhttp, xhttp-opts: {mode: stream-two}}
              - {name: reuse, type: vless, server: 192.0.2.5, port: 443, uuid: $uuid, network: xhttp, xhttp-opts: {reuse-settings: {unknown: 1}}}
              - {name: pinned, type: trojan, server: 192.0.2.6, port: 443, password: secret, skip-cert-verify: true, fingerprint: "0123abcd"}
              - {name: upgrade, type: vmess, server: 192.0.2.7, port: 443, uuid: $uuid, cipher: auto, network: ws, ws-opts: {path: /u, headers: {Host: cdn.example}, v2ray-http-upgrade: true}}
        """.trimIndent()
        val parsed = RawUpdater.parseImport(yaml)!!
        val beans = parsed.proxies
        assertEquals(listOf("split", "upgrade"), beans.map { it.displayName() })

        val split = beans[0] as VMessBean
        assertEquals("xhttp", split.type)
        assertEquals("/x", split.path)
        val extra = JSONObject(split.xhttpExtra)
        assertEquals("one", extra.getJSONObject("headers").getString("X-Edge"))
        assertEquals("16-32", extra.getJSONObject("xmux").getString("max_concurrency"))
        val upgrade = beans[1] as VMessBean
        assertEquals("httpupgrade", upgrade.type)
        assertEquals("/u", upgrade.path)
        assertEquals("cdn.example", upgrade.host)
        assertEquals(listOf("vmess", "vless", "vless", "vless", "trojan"), ImportPreview.of(parsed).failed)
    }

    @Test
    fun clashAmneziaWgOptionsBecomeAnAmneziaWgProfile() = runTest {
        val key = "yAnz5TF+lXXJte14tji3zlMNq+hd2rYUIgJBgB3fBmk="
        val node = "type: wireguard, server: 192.0.2.1, port: 20083, ip: 10.8.3.2, private-key: '$key', public-key: '$key', dns: [1.1.1.1]"
        val yaml = """
            proxies:
              - {name: awg31, $node, amnezia-wg-option: {jc: 4, jmin: 40, jmax: 70, s1: 50, s2: 90, s3: 20, s4: 16, h1: '1234567', i1: '<r 16>', header-protection-key: '$key', content-padding-addition: 8-24, rekey-after-time: 110-130, random-trailers: true, version: 3}}
              - {name: plain, $node}
              - {name: timed-junk, $node, amnezia-wg-option: {jc: 4, j1: '<r 2>', itime: 60}}
        """.trimIndent()
        val parsed = RawUpdater.parseImport(yaml)!!
        assertEquals(listOf("awg31", "plain"), parsed.proxies.map { it.displayName() })
        assertEquals(listOf("wireguard"), ImportPreview.of(parsed).failed)
        val awg = parsed.proxies[0] as AmneziaWGBean
        assertEquals("192.0.2.1", awg.serverAddress)
        assertEquals(20083, awg.serverPort)
        assertEquals("10.8.3.2/32", awg.localAddress)
        assertEquals("1.1.1.1", awg.importedDnsServers)
        assertEquals(4, awg.jc)
        assertEquals(16, awg.s4)
        assertEquals("1234567", awg.h1)
        assertEquals("<r 16>", awg.i1)
        assertEquals(key, awg.headerProtectionKey)
        assertEquals("8-24", awg.contentPaddingAddition)
        assertEquals("110-130", awg.rekeyAfterTime)
        assertTrue(awg.randomTrailers!!)
        assertTrue(parsed.proxies[1] is WireGuardBean)
        // The device refuses reserved bytes together with obfuscation.
        assertTrue(RawUpdater.parseRaw("proxies:\n  - {name: reserved, $node, reserved: [1, 2, 3], amnezia-wg-option: {jc: 4}}").isNullOrEmpty())
    }

    @Test
    fun clashNodesInThe3xUiSpellingKeepTheirTransportAndObfuscation() = runTest {
        val uuid = "00000000-0000-4000-8000-000000000001"
        val yaml = """
            proxies:
              - {name: upgrade, type: vless, server: 192.0.2.1, port: 443, uuid: $uuid, tls: true, network: httpupgrade, http-upgrade-opts: {path: /u, headers: {Host: cdn.example}}}
              - {name: ss-ws, type: ss, server: 192.0.2.2, port: 80, cipher: aes-256-gcm, password: p, tls: false, network: ws, ws-opts: {path: /w}}
              - {name: ss-wss, type: ss, server: 192.0.2.3, port: 443, cipher: aes-256-gcm, password: p, tls: true, servername: s.example, network: ws, ws-opts: {path: /w}}
              - {name: gecko, type: hysteria2, server: 192.0.2.4, port: 443, password: p, obfs: gecko, obfs-password: o, obfs-min-packet-size: 300, obfs-max-packet-size: 900}
              - {name: ss-grpc, type: ss, server: 192.0.2.5, port: 443, cipher: aes-256-gcm, password: p, network: grpc}
              - {name: upgrade-extra, type: vless, server: 192.0.2.6, port: 443, uuid: $uuid, network: httpupgrade, http-upgrade-opts: {path: /u, headers: {X-Token: t}}}
              - {name: obfs-other, type: hysteria2, server: 192.0.2.7, port: 443, password: p, obfs: other, obfs-password: o}
              - {name: ss-ws-upgrade, type: ss, server: 192.0.2.8, port: 80, cipher: aes-256-gcm, password: p, network: ws, ws-opts: {path: /w, v2ray-http-upgrade: true}}
              - {name: ss-wss-names, type: ss, server: 192.0.2.9, port: 443, cipher: aes-256-gcm, password: p, tls: true, servername: s.example, network: ws, ws-opts: {headers: {Host: h.example}}}
        """.trimIndent()
        val parsed = RawUpdater.parseImport(yaml)!!
        val byName = parsed.proxies.associateBy { it.displayName() }
        assertEquals(listOf("upgrade", "ss-ws", "ss-wss", "gecko"), parsed.proxies.map { it.displayName() })
        assertEquals(listOf("ss", "vless", "hysteria2", "ss", "ss"), ImportPreview.of(parsed).failed)

        val upgrade = byName.getValue("upgrade") as VMessBean
        assertEquals("httpupgrade", upgrade.type)
        assertEquals("/u", upgrade.path)
        assertEquals("cdn.example", upgrade.host)
        assertEquals("v2ray-plugin;mode=websocket;host=192.0.2.2;path=/w;mux=0", (byName.getValue("ss-ws") as ShadowsocksBean).plugin)
        assertEquals("v2ray-plugin;mode=websocket;host=s.example;path=/w;tls;mux=0", (byName.getValue("ss-wss") as ShadowsocksBean).plugin)
        val gecko = byName.getValue("gecko") as HysteriaBean
        assertEquals(HysteriaBean.OBFS_GECKO, gecko.hysteria2ObfsType)
        assertEquals(300, gecko.geckoMinPacketSize)
        assertEquals(900, gecko.geckoMaxPacketSize)
    }

    @Test
    fun singBoxOutboundsOfTypesTheCoreDoesNotRun_areSkipped() = runTest {
        val text = JSONObject().put(
            "outbounds",
            JSONArray()
                .put(JSONObject().put("type", "socks").put("tag", "kept").put("server", "192.0.2.1").put("server_port", 1080))
                .put(JSONObject().put("type", "naive").put("tag", "plugin-only").put("server", "192.0.2.2").put("server_port", 443))
                .put(JSONObject().put("type", "xhttp").put("tag", "xray-only").put("server", "192.0.2.3").put("server_port", 443))
                .put(JSONObject().put("type", "selector").put("tag", "group").put("outbounds", JSONArray().put("kept"))),
        ).toString()
        val parsed = RawUpdater.parseImport(text)!!
        assertEquals(listOf("kept"), parsed.proxies.map { it.displayName() })
        val preview = ImportPreview.of(parsed)
        assertEquals(2, preview.unparsedCount)
        assertEquals(1, preview.skipped[ImportPreview.Reason.BUILTIN])
        assertNull(RawUpdater.parseRaw("""{"server":"192.0.2.4","server_port":443,"type":"naive"}"""))
    }

    @Test
    fun clashOptionsThatWouldBeLostRejectTheNodeInsteadOfWeakeningIt() = runTest {
        val uuid = "00000000-0000-4000-8000-000000000001"
        val base = "server: 192.0.2.1, port: 443"
        val refused = listOf(
            "{name: pin-vless, type: vless, $base, uuid: $uuid, tls: true, skip-cert-verify: true, fingerprint: aa11}",
            "{name: pin-http, type: http, $base, tls: true, skip-cert-verify: true, fingerprint: aa11}",
            "{name: pin-hy2, type: hysteria2, $base, password: p, skip-cert-verify: true, fingerprint: aa11}",
            "{name: pin-anytls, type: anytls, $base, password: p, skip-cert-verify: true, fingerprint: aa11}",
            "{name: pin-plugin, type: ss, $base, cipher: aes-128-gcm, password: p, plugin: v2ray-plugin, plugin-opts: {mode: websocket, tls: true, fingerprint: aa11}}",
            "{name: relay, type: trojan, $base, password: p, dialer-proxy: other}",
            "{name: ws-header, type: vmess, $base, uuid: $uuid, cipher: auto, network: ws, ws-opts: {path: /w, headers: {Host: cdn.example, X-Token: secret}}}",
            "{name: http-header, type: vmess, $base, uuid: $uuid, cipher: auto, network: http, http-opts: {path: [/], headers: {Authorization: [x]}}}",
            "{name: ss-layer, type: trojan, $base, password: p, ss-opts: {enabled: true, method: aes-128-gcm, password: q}}",
            "{name: socks-tls, type: socks5, $base, tls: true}",
            "{name: shadow-tls, type: ss, $base, cipher: aes-128-gcm, password: p, plugin: shadow-tls, plugin-opts: {host: a.example}}",
            "{name: mlkem-typo, type: vless, $base, uuid: $uuid, tls: true, reality-opts: {public-key: k, support-x25519mlkem768: maybe}}",
            "{name: reality-extra, type: vless, $base, uuid: $uuid, tls: true, reality-opts: {public-key: k, spider-x: /}}",
            "{name: ech-name, type: vless, $base, uuid: $uuid, tls: true, ech-opts: {enable: true, query-server-name: other.example}}",
            "{name: mux-anytls, type: anytls, $base, password: p, smux: {enabled: true}}",
            "{name: mux-only-tcp, type: vmess, $base, uuid: $uuid, cipher: auto, smux: {enabled: true, only-tcp: true}}",
            "{name: mux-limits, type: vmess, $base, uuid: $uuid, cipher: auto, smux: {enabled: true, max-streams: 4, max-connections: 2}}",
            "{name: mux-brutal, type: vmess, $base, uuid: $uuid, cipher: auto, smux: {enabled: true, brutal-opts: {enabled: true, up: fast}}}",
            "{name: tls-typo, type: vmess, $base, uuid: $uuid, cipher: auto, tls: tru}",
            "{name: insecure-typo, type: trojan, $base, password: p, skip-cert-verify: maybe}",
            "{name: server-only, type: vless, $base, uuid: $uuid, network: xhttp, xhttp-opts: {sc-max-buffered-posts: 30}}",
        )
        val accepted = listOf(
            "{name: tls-string, type: vmess, $base, uuid: $uuid, cipher: auto, tls: 'true', skip-cert-verify: 'false'}",
            "{name: tls-yaml, type: vless, $base, uuid: $uuid, tls: yes}",
            "{name: ss-off, type: trojan, $base, password: p, ss-opts: {enabled: false}}",
            "{name: host-only, type: vmess, $base, uuid: $uuid, cipher: auto, network: ws, ws-opts: {path: /w, headers: {host: cdn.example}}}",
            "{name: mux, type: vmess, $base, uuid: $uuid, cipher: auto, smux: {enabled: true, protocol: smux, max-connections: 4, min-streams: 2, padding: 'true', statistic: true, brutal-opts: {enabled: true, up: '50 Mbps', down: 100}}}",
            "{name: ss-mux, type: ss, $base, cipher: aes-128-gcm, password: p, smux: {enabled: true, protocol: yamux, max-streams: 16}}",
            "{name: mux-off, type: anytls, $base, password: p, smux: {enabled: false, only-tcp: true}}",
            "{name: mlkem, type: vless, $base, uuid: $uuid, tls: true, reality-opts: {public-key: k, short-id: ab, support-x25519mlkem768: true}}",
        )
        val parsed = RawUpdater.parseImport("proxies:\n" + (refused + accepted).joinToString("\n") { "  - $it" })!!
        assertEquals(accepted.map { it.substringAfter("name: ").substringBefore(',') }, parsed.proxies.map { it.displayName() })
        assertEquals(refused.size, parsed.report.failed.size)
        val byName = parsed.proxies.associateBy { it.displayName() }

        // Valid boolean spellings keep TLS on; nothing weaker was accepted.
        val tlsString = byName.getValue("tls-string") as VMessBean
        assertEquals("tls", tlsString.security)
        assertFalse(tlsString.allowInsecure!!)
        assertEquals("tls", (byName.getValue("tls-yaml") as VMessBean).security)
        assertTrue(parsed.proxies.none { (it as? StandardV2RayBean)?.allowInsecure == true })

        val mux = byName.getValue("mux") as VMessBean
        assertTrue(mux.enableMux!!)
        assertEquals(1, mux.muxType)
        assertEquals(1, mux.muxMode)
        assertEquals(4, mux.muxMaxConnections)
        assertEquals(2, mux.muxMinStreams)
        assertTrue(mux.muxPadding!!)
        assertTrue(mux.muxBrutal!!)
        assertEquals(50, mux.muxBrutalUpMbps)
        assertEquals(100, mux.muxBrutalDownMbps)
        val ssMux = byName.getValue("ss-mux") as ShadowsocksBean
        assertTrue(ssMux.enableMux!!)
        assertEquals(2, ssMux.muxType)
        assertEquals(0, ssMux.muxMode)
        assertEquals(16, ssMux.muxConcurrency)
        assertFalse(ssMux.muxBrutal!!)
        val mlkem = byName.getValue("mlkem") as VMessBean
        assertEquals("k", mlkem.realityPubKey)
        assertEquals("ab", mlkem.realityShortId)
    }

    @Test
    fun clashXhttpOptionsKeepTheCoreSchemaTypes() = runTest {
        val bean = RawUpdater.parseRaw(
            """
            proxies:
              - name: typed
                type: vless
                server: 192.0.2.1
                port: 443
                uuid: 00000000-0000-4000-8000-000000000001
                network: xhttp
                xhttp-opts:
                  path: /x
                  no-grpc-header: "true"
                  x-padding-bytes: 100-1000
                  sc-max-each-post-bytes: 1000000
                  reuse-settings:
                    max-concurrency: 16-32
                    c-max-reuse-times: 4
                    h-keep-alive-period: "30"
            """.trimIndent(),
        )!!.single() as VMessBean
        val extra = JSONObject(bean.xhttpExtra)
        assertEquals(true, extra.get("no_grpc_header"))
        assertEquals("100-1000", extra.get("x_padding_bytes"))
        assertEquals(1000000, extra.getInt("sc_max_each_post_bytes"))
        assertTrue(extra.get("sc_max_each_post_bytes") is Number)
        val xmux = extra.getJSONObject("xmux")
        assertEquals("16-32", xmux.get("max_concurrency"))
        assertTrue(xmux.get("c_max_reuse_times") is Number)
        assertTrue(xmux.get("h_keep_alive_period") is Number)
        assertEquals(30L, xmux.getLong("h_keep_alive_period"))
    }

    @Test
    fun hysteria2CertificatePinsAreRefusedInLinksAndJson() = runTest {
        assertTrue(parseProxies("hy2://secret@192.0.2.1:443?insecure=1&pinSHA256=AA:BB#pinned").isEmpty())
        assertEquals(1, parseProxies("hy2://secret@192.0.2.1:443?insecure=1#plain").size)
        val json = """{"server": "192.0.2.1:443", "auth": "secret", "tls": {"insecure": true, "pinSHA256": "AA:BB"}}"""
        assertNull(RawUpdater.parseRaw(json))
        assertEquals(1, RawUpdater.parseRaw(json.replace(""", "pinSHA256": "AA:BB"""", ""))!!.size)
    }

    @Test
    fun linksWithCertificateChecksOrMaskingTheCoreCannotApply_areRefusedInEveryForm() = runTest {
        val uuid = "00000000-0000-4000-8000-000000000001"
        // Synthetic values: a SHA-256 pin, a certificate name and a Finalmask object.
        val pin = "0f".repeat(32)
        val mask = URLEncoder.encode("""{"udp":[{"type":"noise"}]}""", "UTF-8")
        val refused = mutableListOf<String>()
        for (security in listOf("security=tls&sni=a.example", "security=reality&pbk=key&sid=01&sni=a.example")) {
            for (insecure in listOf("", "&allowInsecure=0", "&allowInsecure=1")) {
                for (option in listOf("fm=$mask", "pcs=${pin.dropLast(2)}", "pcs=$pin%2Cnot-a-hash")) {
                    // REALITY ignores pins, as Xray does, so only an unusable mask refuses those links.
                    if (security.startsWith("security=reality") && option.startsWith("pcs")) continue
                    refused += "vless://$uuid@192.0.2.1:443?type=tcp&$security$insecure&$option#vless"
                    refused += "trojan://secret@192.0.2.2:443?type=ws&$security$insecure&$option#trojan"
                    refused += "vmess://$uuid@192.0.2.3:443?type=tcp&encryption=auto&$security$insecure&$option#vmess"
                }
            }
        }
        fun vmessJson(vararg extra: Pair<String, String>) = "vmess://" + encode(
            JSONObject(mapOf("v" to "2", "ps" to "json", "add" to "192.0.2.6", "port" to "443", "id" to uuid, "aid" to "0", "net" to "tcp", "tls" to "tls") + extra).toString(),
        )
        val legacy = "vmess://tcp+tls:$uuid-0@192.0.2.4:443?tlsServerName=a.example"
        val kitsunebi = "vmess://" + encode("auto:$uuid@192.0.2.5:443") + "?remarks=kitsunebi&tls=1"
        // These forms have no place for the checks, so they would drop them.
        refused += "$legacy&pcs=$pin#legacy"
        refused += "$kitsunebi&vcn=a.example"
        refused += vmessJson("pcs" to "abcd")
        // A pin that is only separators is no hash; it must not import as "no pin".
        refused += vmessJson("pcs" to ":")
        refused += vmessJson("pcs" to "$pin,::")
        refused += "vless://$uuid@192.0.2.1:443?type=tcp&security=tls&sni=a.example&pcs=%3A#colon"
        refused += vmessJson("fm" to """{"udp":[]}""")
        for ((index, link) in refused.withIndex()) {
            val report = ImportReport()
            assertTrue("link $index was accepted", parseProxies(link, report).isEmpty())
            // Reported as an entry that did not import, so a subscription keeps the stored profile.
            assertEquals("link $index was not reported", 1, report.failed.size)
        }

        // The same forms import without those options, with empty ones, and with a question mark
        // that belongs to the remark rather than to a query.
        val accepted = listOf(
            "vless://$uuid@192.0.2.1:443?type=tcp&security=tls&sni=a.example&pcs=&vcn=&fm=#empty",
            "trojan://secret@192.0.2.2:443?security=tls&sni=a.example#title?pcs=$pin",
            "$legacy#legacy",
            kitsunebi,
            vmessJson("pcs" to ""),
            "vmess://" + encode("""{"v":"2","ps":"null-pin","add":"192.0.2.7","port":"443","id":"$uuid","aid":"0","net":"tcp","tls":"tls","vcn":null}"""),
        )
        for ((index, link) in accepted.withIndex()) assertEquals("link $index", 1, parseProxies(link).size)

        // VLESS, VMess and Trojan links over TLS keep the checks, with or without allowInsecure.
        for (insecure in listOf("", "&allowInsecure=1")) {
            for (link in listOf(
                "vless://$uuid@192.0.2.1:443?type=tcp&security=tls&sni=a.example$insecure&pcs=$pin%2C$pin&vcn=a.example#vless",
                "trojan://secret@192.0.2.2:443?type=ws&security=tls&sni=a.example$insecure&pcs=$pin%2C$pin&vcn=a.example#trojan",
                "vmess://$uuid@192.0.2.3:443?type=tcp&encryption=auto&security=tls$insecure&pcs=$pin%2C$pin&vcn=a.example#vmess",
                vmessJson("pcs" to "$pin,$pin", "vcn" to "a.example"),
            )) {
                val bean = parseProxies(link).single() as StandardV2RayBean
                assertEquals(link, "$pin,$pin", bean.pinnedPeerCertSha256)
                assertEquals(link, "a.example", bean.verifyPeerCertByName)
            }
        }
        val reality = parseProxies("vless://$uuid@192.0.2.1:443?type=tcp&security=reality&pbk=key&sid=01&sni=a.example&pcs=$pin#r").single() as StandardV2RayBean
        assertEquals("", reality.pinnedPeerCertSha256.orEmpty())
    }

    @Test
    fun everySchemeRefusesUnsupportedLinkOptionsAtTheImportBoundary() = runTest {
        val uuid = "00000000-0000-4000-8000-000000000001"
        val key = "A".repeat(43) + "%3D"
        val links = listOf(
            "ss://aes-128-gcm:pw@192.0.2.1:8388#ss",
            "naive+https://user:pass@192.0.2.2:443#naive",
            "hysteria2://secret@192.0.2.3:443?sni=a.example#hy2",
            "hy2://secret@192.0.2.3:443?sni=a.example#hy2b",
            "tuic://$uuid:pass@192.0.2.4:443?sni=a.example#tuic",
            "anytls://pass@192.0.2.5:443?sni=a.example#anytls",
            "wireguard://$key@192.0.2.6:51820?publickey=$key&address=10.0.0.2%2F32#wireguard",
            "wg://$key@192.0.2.6:51820?publickey=$key&address=10.0.0.2%2F32#wg",
            "vless://$uuid@192.0.2.7:443?type=tcp&security=tls&sni=a.example#vless",
            "vmess://$uuid@192.0.2.8:443?type=tcp&encryption=auto&security=tls#vmess",
            "trojan://secret@192.0.2.9:443?security=tls&sni=a.example#trojan",
            "socks5://192.0.2.10:1080#socks",
            "https://user:pass@192.0.2.12:443?sni=a.example#https-proxy",
        )
        fun with(link: String, option: String) = link.substringBefore('#') + (if ('?' in link.substringBefore('#')) "&" else "?") + option + "#" + link.substringAfter('#')
        for (link in links) {
            val scheme = link.substringBefore("://")
            // Each link imports as it is, so a refusal below comes from the option alone.
            assertEquals(scheme, 1, parseProxies(link).size)
            for (option in listOf("pcs=${"0f".repeat(32)}", "vcn=a.example", "fm=%7B%7D")) {
                // VLESS, VMess and Trojan carry certificate checks to the profile.
                if (scheme in setOf("vless", "vmess", "trojan") && option.substringBefore('=') != "fm") {
                    assertEquals("$scheme with $option", 1, parseProxies(with(link, option)).size)
                    continue
                }
                val report = ImportReport()
                assertTrue("$scheme with ${option.substringBefore('=')}", parseProxies(with(link, option), report).isEmpty())
                assertEquals("$scheme with ${option.substringBefore('=')}", listOf<String?>(scheme), report.failed)
            }
            // An empty value asks for nothing.
            assertEquals(scheme, 1, parseProxies(with(link, "pcs=&vcn=&fm=")).size)
        }
        // A web address that is not a proxy link stays a subscription candidate, whatever its query.
        assertThrows(SubscriptionFoundException::class.java) { runBlocking { parseProxies("https://provider.example/sub?fm=abc&pcs=x") } }
    }

    @Test
    fun htmlEscapedQuerySeparatorsAreReadAsSeparators() = runTest {
        val uuid = "00000000-0000-4000-8000-000000000001"
        val key = "A".repeat(43)
        val link = "vless://$uuid@192.0.2.1:443?security=reality&amp;type=grpc&amp;serviceName=svc&amp;pbk=$key&amp;sid=01&amp;sni=a.example&amp;fp=chrome#a&amp;b"
        val bean = parseProxies(link).single() as VMessBean
        assertEquals("grpc", bean.type)
        assertEquals("svc", bean.path)
        assertEquals(key, bean.realityPubKey)
        assertEquals("01", bean.realityShortId)
        assertEquals("a.example", bean.sni)
        // The remark is not part of the query: it keeps the characters as written.
        assertEquals("a&amp;b", bean.name)
        // An escaped pin is a pin.
        val pinned = parseProxies("vless://$uuid@192.0.2.1:443?security=tls&amp;pcs=${"0f".repeat(32)}").single() as StandardV2RayBean
        assertEquals("0f".repeat(32), pinned.pinnedPeerCertSha256)
    }

    @Test
    fun certificateCheckValuesThatHoldNothingAreRefusedAtEveryEntryPoint() = runTest {
        val uuid = "00000000-0000-4000-8000-000000000001"
        val pin = "0f".repeat(32)
        fun query(value: String) = URLEncoder.encode(value, "UTF-8")
        // Every way a check can be named that holds no pin or name: the link imports with none.
        val entryPoints: List<Pair<String, (String, String) -> String>> = listOf(
            "vless" to { name, value -> "vless://$uuid@192.0.2.1:443?type=tcp&security=tls&sni=a.example&$name=${query(value)}#v" },
            "trojan" to { name, value -> "trojan://secret@192.0.2.2:443?type=tcp&security=tls&sni=a.example&$name=${query(value)}#t" },
            "vmess" to { name, value -> "vmess://$uuid@192.0.2.3:443?type=tcp&encryption=auto&security=tls&$name=${query(value)}#m" },
            "vmess json" to { name, value ->
                "vmess://" + encode(
                    JSONObject(mapOf("v" to "2", "ps" to "j", "add" to "192.0.2.4", "port" to "443", "id" to uuid, "aid" to "0", "net" to "tcp", "tls" to "tls", name to value)).toString(),
                )
            },
            "xray json" to { name, value ->
                val key = if (name == "pcs") "pinnedPeerCertSha256" else "verifyPeerCertByName"
                JSONObject().put(
                    "outbounds",
                    JSONArray().put(
                        JSONObject().put("protocol", "vless").put("tag", "proxy")
                            .put("settings", JSONObject().put("vnext", JSONArray().put(JSONObject().put("address", "192.0.2.5").put("port", 443).put("users", JSONArray().put(JSONObject().put("id", uuid).put("encryption", "none"))))))
                            .put("streamSettings", JSONObject().put("network", "tcp").put("security", "tls").put("tlsSettings", JSONObject().put("serverName", "a.example").put(key, value))),
                    ),
                ).toString()
            },
        )
        suspend fun imported(text: String) = runCatching { RawUpdater.parseImport(text)?.proxies.orEmpty() }.getOrDefault(emptyList())
        val empty = listOf(",", " , ", ",,", " ", "  ", "\n", "\t", " \t, \n", ",\t,")
        val emptyPins = empty + listOf(":", "::", ",:", ": ,", " : ", ":,:")
        for ((entry, build) in entryPoints) {
            for ((name, values) in listOf("pcs" to emptyPins, "vcn" to empty)) {
                for (value in values) {
                    assertTrue("$entry $name=${JSONObject.quote(value)} imported", imported(build(name, value)).isEmpty())
                }
            }
            // Absent, empty and real checks still import, with what they hold.
            for ((name, value, stored) in listOf(
                Triple("pcs", "", ""),
                Triple("pcs", pin, pin),
                Triple("pcs", " ${pin.uppercase().chunked(2).joinToString(":")} , $pin ", "$pin,$pin"),
                Triple("vcn", "", ""),
                Triple("vcn", "a.example", "a.example"),
                Triple("vcn", " a.example , b.example ", "a.example,b.example"),
            )) {
                val bean = imported(build(name, value)).single() as StandardV2RayBean
                assertEquals("$entry $name=$value", stored, if (name == "pcs") bean.pinnedPeerCertSha256.orEmpty() else bean.verifyPeerCertByName.orEmpty())
            }
        }
        // Links that cannot carry checks refuse any value but an empty one.
        for (value in listOf(" ", ",", ":")) {
            assertTrue(value, imported("hy2://secret@192.0.2.6:443?sni=a.example&pcs=${query(value)}#h").isEmpty())
        }
        assertEquals(1, imported("hy2://secret@192.0.2.6:443?sni=a.example&pcs=#h").size)
    }

    @Test
    fun repeatedQuestionMarksBeforeALinkDoNotStartItsQuery() {
        val prefix = "?".repeat(65_536) + "a&amp;b"
        assertEquals(prefix, decodeEscapedQuerySeparators(prefix))
        assertEquals("${prefix}ss://h?a&b", decodeEscapedQuerySeparators("${prefix}ss://h?a&amp;b"))
    }

    @Test
    fun literalAmpEntitiesOutsideTheQueryAreKept() = runTest {
        val uuid = "00000000-0000-4000-8000-000000000001"
        // '&' and ';' are valid in user info and paths, so "&amp;" there is data.
        val trojan = parseProxies("trojan://p&amp;q@192.0.2.1:443?security=tls&amp;sni=a.example#r&amp;s").single() as TrojanBean
        assertEquals("p&amp;q", trojan.password)
        assertEquals("a.example", trojan.sni)
        assertEquals("r&amp;s", trojan.name)
        val path = parseProxies("vless://$uuid@192.0.2.2:443/x&amp;y?type=tcp&amp;security=tls#p").single() as VMessBean
        assertEquals("x&amp;y", path.path)
        assertEquals("tls", path.security)
        // Each link of a line gets its own query; a remark that goes on after a space and contains '?' stays a remark.
        assertEquals(
            "trojan://p&amp;q@h:1?a=1&b=2#r&amp;s now? x&amp;y ss://x&amp;y@h:2?plugin=p&q=1",
            decodeEscapedQuerySeparators("trojan://p&amp;q@h:1?a=1&amp;b=2#r&amp;s now? x&amp;y ss://x&amp;y@h:2?plugin=p&amp;q=1"),
        )
    }

    @Test
    fun vmessJsonLinksMayCarryARemarkFragment() = runTest {
        val uuid = "00000000-0000-4000-8000-000000000001"
        val json = """{"v":"2","ps":"json","add":"192.0.2.6","port":"443","id":"$uuid","aid":"0","net":"ws","path":"/ws","tls":"tls"}"""
        for (fragment in listOf("#@channel", "#what?", "#")) {
            val bean = parseProxies("vmess://" + encode(json) + fragment).single() as VMessBean
            assertEquals(fragment, "192.0.2.6", bean.serverAddress)
            assertEquals(fragment, "ws", bean.type)
            assertEquals(fragment, "json", bean.name)
        }
    }

    @Test
    fun vmessJsonLinksWithoutANetworkAreTcpAsInV2RayN() = runTest {
        val uuid = "00000000-0000-4000-8000-000000000001"
        val base = """"v":"2","ps":"plain","add":"192.0.2.7","port":443,"id":"$uuid","aid":0"""
        for (net in listOf("", ""","net":""""", ""","net":null""")) {
            val report = ImportReport()
            val bean = parseProxies("vmess://" + encode("{$base$net,\"tls\":\"tls\",\"sni\":\"a.example\"}"), report).single() as VMessBean
            assertEquals(net, "tcp", bean.type)
            assertEquals(net, "tls", bean.security)
            assertEquals(net, "a.example", bean.sni)
            assertEquals(net, "192.0.2.7", bean.serverAddress)
            assertEquals(net, 443, bean.serverPort)
            assertTrue(net, report.failed.isEmpty())
        }
        // A TCP header type still applies, and the JSON form still needs its server and user.
        assertEquals("http", (parseProxies("vmess://" + encode("{$base,\"type\":\"http\"}")).single() as VMessBean).type)
        for (port in listOf("not-a-port", "0", "65536")) {
            val json = JSONObject("{$base}").put("port", port).toString()
            assertThrows(port, Exception::class.java) { parseV2RayN("vmess://" + encode(json)) }
        }
        for (missing in listOf("add", "port", "id")) {
            val json = JSONObject("{$base}").apply { remove(missing) }.toString()
            assertThrows(missing, Exception::class.java) { parseV2RayN("vmess://" + encode(json)) }
        }
    }

    @Test
    fun shadowsocksUserinfoThatDecodesToNoCipherIsRefused() = runTest {
        // Lists relabel VLESS links as ss://, which leaves a UUID where base64 of method:password belongs.
        val report = ImportReport()
        assertTrue(parseProxies("ss://00000000-0000-4000-8000-000000000001@192.0.2.1:443?type=ws&security=tls#mislabeled", report).isEmpty())
        assertEquals(listOf<String?>("ss"), report.failed)
        val userinfo = Base64.getUrlEncoder().withoutPadding().encodeToString("2022-blake3-aes-128-gcm:secret".toByteArray())
        val bean = parseProxies("ss://$userinfo@192.0.2.1:8388#b64").single() as ShadowsocksBean
        assertEquals("2022-blake3-aes-128-gcm", bean.method)
        assertEquals("secret", bean.password)
    }

    @Test
    fun shadowsocksUserinfoNeedsTheDelimiterBetweenMethodAndPassword() = runTest {
        fun b64(text: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())
        fun padded(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())
        // Without ':' the method would also become the password.
        for (link in listOf(
            "ss://${b64("aes-128-gcm")}@192.0.2.1:8388#sip002",
            "ss://${padded("aes-128-gcm")}@192.0.2.1:8388#sip002-padded",
            "ss://aes-128-gcm@192.0.2.1:8388#plain",
            "ss://${b64("aes-128-gcm@192.0.2.1:8388")}#legacy",
            "ss://${padded("chacha20-ietf-poly1305@192.0.2.1:8388")}#legacy-padded",
            // No '@': the port's ':' is no delimiter, there are no credentials at all.
            "ss://ZXhhbXBsZS5jb206ODM4OA==",
            "ss://ZXhhbXBsZS5jb206ODM4OA==#no-at",
            "ss://${b64("example.com:8388")}#no-at-url-safe",
            "ss://[2001:db8::1]:8388#ipv6-no-userinfo",
            "ss://${b64("[2001:db8::1]:8388")}#legacy-ipv6-no-userinfo",
            // An '@' with no user info, or with no method before the ':'.
            "ss://@192.0.2.1:8388#empty-userinfo",
            "ss://${b64("@192.0.2.1:8388")}#legacy-empty-userinfo",
            "ss://:secret@192.0.2.1:8388#plain-no-method",
            "ss://${b64(":secret@192.0.2.1:8388")}#legacy-no-method",
            "ss://${b64(":secret")}@192.0.2.1:8388#sip002-no-method",
        )) {
            val report = ImportReport()
            assertTrue(link, parseProxies(link, report).isEmpty())
            assertEquals(link, listOf<String?>("ss"), report.failed)
        }
        // With it, an explicitly empty password stays empty in every form.
        for ((link, methodAndPassword) in listOf(
            "ss://none:@192.0.2.1:8388#plain-empty" to ("none" to ""),
            "ss://${b64("none:")}@192.0.2.1:8388#sip002-empty" to ("none" to ""),
            "ss://${b64("none:@192.0.2.1:8388")}#legacy-empty" to ("none" to ""),
            "ss://2022-blake3-aes-128-gcm:a2V5@192.0.2.1:8388#plain" to ("2022-blake3-aes-128-gcm" to "a2V5"),
            "ss://${b64("aes-128-gcm:secret")}@192.0.2.1:8388#sip002" to ("aes-128-gcm" to "secret"),
            "ss://${padded("aes-128-gcm:secret@192.0.2.1:8388")}#legacy" to ("aes-128-gcm" to "secret"),
        )) {
            val bean = parseProxies(link).single() as ShadowsocksBean
            assertEquals(link, methodAndPassword, bean.method to bean.password)
            assertEquals(link, "192.0.2.1", bean.serverAddress)
        }
        // An IPv6 host has ':' of its own after the '@'.
        for (link in listOf(
            "ss://${b64("aes-128-gcm:secret")}@[2001:db8::1]:8388#sip002-ipv6",
            "ss://none:@[2001:db8::1]:8388#plain-ipv6",
            "ss://${b64("aes-128-gcm:secret@[2001:db8::1]:8388")}#legacy-ipv6",
        )) {
            val bean = parseProxies(link).single() as ShadowsocksBean
            assertEquals(link, 8388, bean.serverPort)
            assertTrue(link, bean.serverAddress!!.contains("2001:db8::1"))
            assertTrue(link, bean.method!!.isNotEmpty())
        }
    }

    @Test
    fun aRefusedCompleteLinkDoesNotDiscardItsValidNeighbors() = runTest {
        val uuid = "00000000-0000-4000-8000-000000000001"
        val firsts = listOf("socks5://192.0.2.1:1080", "socks5://192.0.2.1:1080#first${" ".repeat(2048)}server")
        val last = "socks5://192.0.2.3:1080"
        for (option in listOf("pcs=pin", "pcs=${"0f".repeat(31)}", "fm=%7B%7D")) {
            for (query in listOf("security=tls&$option", "security=tls &$option")) {
                val refused = "vless://$uuid@192.0.2.2:443?$query"
                for (separator in listOf(" ", "  ", "\t")) {
                    for (first in firsts) {
                        val report = ImportReport()
                        val beans = parseProxies(listOf(first, refused, last).joinToString(separator), report)
                        assertEquals(listOf("192.0.2.1", "192.0.2.3"), beans.map { it.serverAddress })
                        assertEquals(listOf<String?>("vless"), report.failed)
                    }
                }
            }
        }
    }

    @Test
    fun equallySizedParsesKeepTheReportedFailure() = runTest {
        val uuid = "00000000-0000-4000-8000-000000000001"
        val valid = "vless://$uuid@192.0.2.1:443?x=1"
        val refused = "vless://$uuid@192.0.2.2:443?fm=%7B%7D"
        val report = ImportReport()
        val beans = parseProxies("$valid $refused", report)
        assertEquals("192.0.2.1", beans.single().serverAddress)
        assertEquals(listOf<String?>("vless"), report.failed)
    }

    @Test
    fun splittingMalformedLinesCannotDiscardVerificationOptions() = runTest {
        val uuid = "00000000-0000-4000-8000-000000000001"
        val valid = "socks5://192.0.2.2:1080#first socks5://192.0.2.3:1080#second"
        val mask = "vless://$uuid@192.0.2.1:443?security=tls&sni=a b&fm=%7B%7D#refused"
        val report = ImportReport()
        assertEquals(listOf("first", "second"), parseProxies("$mask\n$valid", report).map { it.displayName() })
        assertEquals(listOf<String?>("vless"), report.failed)
        assertTrue(parseProxies(mask).isEmpty())
        // A link with certificate checks is never cut at the space, so no part of it imports without them.
        // An escaped separator after the space too: the query goes on across it, so the checks stay with the link.
        for (separator in listOf("&", "&amp;")) {
            for (option in listOf("pcs=${"0f".repeat(32)}", "vcn=verify.example")) {
                for (malformed in listOf(
                    "vless://$uuid@192.0.2.1:443?security=tls&allowInsecure=1 $separator$option#checked",
                    "vless://$uuid@192.0.2.1:443?security=tls&allowInsecure=1&x= $separator$option#checked",
                )) {
                    val beans = parseProxies("$malformed\n$valid")
                    assertEquals(malformed, listOf("first", "second"), beans.filter { it !is StandardV2RayBean }.map { it.displayName() })
                    val checked = beans.filterIsInstance<StandardV2RayBean>()
                    assertTrue(malformed, checked.all { !it.pinnedPeerCertSha256.isNullOrBlank() || !it.verifyPeerCertByName.isNullOrBlank() })
                }
            }
            // A mask that cannot apply refuses the whole link.
            val masked = "vless://$uuid@192.0.2.1:443?security=tls&x= ${separator}fm=%7B%7D#refused"
            assertEquals(masked, listOf("first", "second"), parseProxies("$masked\n$valid").map { it.displayName() })
        }
        // A list of pins with a space keeps the options after it.
        val pin = "0f".repeat(32)
        val listed = parseProxies("vless://$uuid@192.0.2.1:443?security=tls&pcs=$pin, ${"ab".repeat(32)}&amp;vcn=verify.example#listed").single() as StandardV2RayBean
        assertEquals("$pin,${"ab".repeat(32)}", listed.pinnedPeerCertSha256)
        assertEquals("verify.example", listed.verifyPeerCertByName)
    }

    @Test
    fun shareLinksWithUnknownTransportOrSecurity_areRefusedNotDowngraded() = runTest {
        val uuid = "00000000-0000-4000-8000-000000000001"
        fun vmess(vararg fields: Pair<String, String>) = "vmess://" + encode(
            JSONObject(mapOf("v" to "2", "add" to "192.0.2.9", "port" to "443", "id" to uuid, "aid" to "0") + fields).toString(),
        )
        val links = listOf(
            "vless://$uuid@192.0.2.1:443?type=raw&security=reality&pbk=key&sid=01&sni=front.example#raw",
            "vless://$uuid@192.0.2.2:443?type=quantum&security=none#unknown-transport",
            "vless://$uuid@192.0.2.3:443?type=tcp&security=xtls#unknown-security",
            "trojan://secret@192.0.2.4:443?type=ws&security=foo#trojan-unknown-security",
            "vless://$uuid@192.0.2.5:443?type=tcp&security=reality&pbk=key&pqv=verify#post-quantum-verify",
            vmess("ps" to "h2", "net" to "h2", "tls" to "tls", "path" to "/h2"),
            vmess("ps" to "vmess-xtls", "net" to "tcp", "tls" to "xtls"),
            vmess("ps" to "vmess-mkcp2", "net" to "mkcp2", "tls" to ""),
        )
        val beans = parseProxies(links.joinToString("\n"))
        assertEquals(listOf("raw", "h2"), beans.map { it.displayName() })
        val raw = beans[0] as VMessBean
        assertEquals("tcp", raw.type)
        assertEquals("tls", raw.security)
        assertEquals("key", raw.realityPubKey)
        val h2 = beans[1] as VMessBean
        assertEquals("http", h2.type)
        assertEquals("tls", h2.security)
    }

    @Test
    fun uniqueNamesPreserveLegacySuffixesAndHandleLargeDuplicateLists() {
        val inputs = listOf(
            List(1000) { "same" },
            listOf("same", "same (1)", "same", "same (1)", "same (1)", "same", "same (0)", "same (0)"),
        )
        for (names in inputs) {
            val used = linkedSetOf<String>()
            val expected = names.map { original ->
                var name = original
                var index = 0
                while (!used.add(name)) {
                    index++
                    name = name.replace(" (${index - 1})", "") + " ($index)"
                }
                name
            }
            val beans = names.map { name ->
                SOCKSBean().apply {
                    this.name = name
                    initializeDefaultValues()
                }
            }
            RawUpdater.ensureUniqueNames(beans)
            assertEquals(expected, beans.map { it.displayName() })
        }
    }

    private fun encode(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

    private fun fixture(name: String) = requireNotNull(javaClass.getResource("/subscriptions/$name")).readText()
}
