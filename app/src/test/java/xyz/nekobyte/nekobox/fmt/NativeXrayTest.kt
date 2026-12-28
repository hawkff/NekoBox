package xyz.nekobyte.nekobox.fmt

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
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.group.UnsupportedEntryException
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class NativeXrayTest {
    @Before fun setup() = ConfigBuilderTestEnv.reset()

    private val address = """"address":"node.example","port":443"""
    private val account = """"id":"test-id","encryption":"none""""
    private val publicKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private val encryption = "mlkem768x25519plus.native.1rtt.$publicKey"
    private val pin = "ab".repeat(32)
    private fun vless(stream: String = "", user: String = account) = """{"protocol":"vless","settings":{$address,$user},"streamSettings":{$stream}}"""

    private fun converted(text: String) = JSONObject(NativeXray.convert(text))

    private fun rejected(text: String) {
        val error = assertThrows(IllegalArgumentException::class.java) { NativeXray.convert(text) }
        assertEquals(app.getString(R.string.native_xray_invalid), error.message)
        assertNull(error.cause)
    }

    private fun rejectedMask(text: String, reason: Int) {
        val error = assertThrows(UnsupportedEntryException::class.java) { NativeXray.convert(text) }
        assertEquals(app.getString(reason), error.message)
        assertNull(error.cause)
    }

    @Test
    fun singleOutboundEnvelope_keepsWebSocketAndCertificateChecksButNotTags() {
        val result = converted(
            """{"remarks":"profile","outbounds":[{"protocol":"vless","tag":"direct",
                "settings":{"vnext":[{$address,"users":[{$account}]}]},
                "streamSettings":{"network":"ws","wsSettings":{"path":"/socket?ed=2048","headers":{"Host":"cdn.example"}},
                "security":"tls","tlsSettings":{"serverName":"verify.example","allowInsecure":false,"alpn":["http/1.1"],
                "pinnedPeerCertSha256":["${pin.uppercase()}"],"verifyPeerCertByName":"a.example,b.example"}}}]}""",
        )
        assertEquals("xray-vless", result.getString("type"))
        assertEquals("node.example", result.getString("server"))
        assertEquals(443, result.getInt("server_port"))
        assertEquals("test-id", result.getString("uuid"))
        assertFalse(result.has("tag") || result.has("outbounds") || result.has("remarks"))
        assertFalse(result.has("tls") || result.has("transport"))
        val stream = result.getJSONObject("xray_stream")
        assertEquals("tls", stream.getString("security"))
        val tls = stream.getJSONObject("tlsSettings")
        assertFalse(tls.optBoolean("allowInsecure"))
        assertEquals("chrome", tls.getString("fingerprint"))
        assertEquals("verify.example", tls.getString("serverName"))
        assertEquals(pin, tls.getString("pinnedPeerCertSha256"))
        assertEquals("a.example,b.example", tls.getString("verifyPeerCertByName"))
        assertEquals("ws", stream.getString("network"))
        val ws = stream.getJSONObject("wsSettings")
        assertEquals("/socket?ed=2048", ws.getString("path"))
        assertEquals("cdn.example", ws.getString("host"))
    }

    @Test
    fun tls_defaultsToChromeAndKeepsExplicitFingerprintAndVerification() {
        for (network in listOf("raw", "grpc", "ws", "httpupgrade", "xhttp")) {
            val stream = converted(vless(""""network":"$network","security":"tls"""")).getJSONObject("xray_stream")
            assertEquals("chrome", stream.getJSONObject("tlsSettings").getString("fingerprint"))
        }
        for (fingerprint in listOf("", "Firefox")) {
            val tls = converted(
                vless(""""security":"tls","tlsSettings":{"fingerprint":"$fingerprint","verifyPeerCertByName":"verify.example"}"""),
            ).getJSONObject("xray_stream").getJSONObject("tlsSettings")
            assertEquals(if (fingerprint.isEmpty()) "chrome" else "firefox", tls.getString("fingerprint"))
            assertEquals("verify.example", tls.getString("verifyPeerCertByName"))
        }
        val vision = """$account,"flow":"xtls-rprx-vision""""
        val stream = """"security":"tls","tlsSettings":{"pinnedPeerCertSha256":"$pin","alpn":["h2"],"minVersion":"1.3"}"""
        val tls = converted(vless(stream, vision)).getJSONObject("xray_stream").getJSONObject("tlsSettings")
        assertEquals("chrome", tls.getString("fingerprint"))
        assertEquals(pin, tls.getString("pinnedPeerCertSha256"))
        assertEquals("h2", tls.getJSONArray("alpn").getString(0))
        assertEquals("1.3", tls.getString("minVersion"))
        rejected(vless(""""network":"ws","security":"tls","tlsSettings":{"minVersion":"1.3"}"""))
        rejected(vless(""""security":"tls","tlsSettings":{"fingerprint":"unknown"}"""))
    }

    private val h3 = """"method":"splithttp","security":"tls","tlsSettings":{"alpn":["h3"],"pinnedPeerCertSha256":"$pin","verifyPeerCertByName":"verify.example"}"""

    @Test
    fun kcpAndXhttpH3_keepStandardTlsAndRejectIncompatibleFingerprints() {
        val kcp = """"network":"kcp","security":"tls","tlsSettings":{"pinnedPeerCertSha256":"$pin"}"""
        val tls = converted(vless(kcp)).getJSONObject("tls")
        assertTrue(tls.getBoolean("enabled"))
        assertFalse(tls.has("utls"))
        assertEquals(pin, tls.getJSONArray("certificate_sha256").getString(0))
        val result = converted(vless(h3))
        assertFalse(result.has("tls") || result.has("transport"))
        val stream = result.getJSONObject("xray_stream")
        assertEquals("xhttp", stream.getString("network"))
        val native = stream.getJSONObject("tlsSettings")
        assertEquals("h3", native.getJSONArray("alpn").getString(0))
        assertFalse(native.has("fingerprint"))
        assertEquals(pin, native.getString("pinnedPeerCertSha256"))
        assertEquals("verify.example", native.getString("verifyPeerCertByName"))
        val scalar = h3.replace("[\"h3\"]", "\"h3\"")
        assertEquals(result.toString(), converted(vless(scalar)).toString())
        rejected(vless(h3.replace("[\"h3\"]", "\"h3,h2\"")))
        rejected(vless(h3.replace("[\"h3\"]", "\"h3,h3\"")))
        for (input in listOf(kcp, h3, scalar)) rejected(vless(input.replace("{", """{"fingerprint":"chrome",""")))
        for (alpn in listOf(""""h3","h2"""", """"h2","h3"""", """"h2"""")) rejected(vless(h3.replace("\"h3\"", alpn)))
    }

    @Test
    fun grpc_preservesPathsAuthorityMultiModeAndKeepAlive() {
        for (path in listOf("/example/Custom", "/example/Tun|Multi", "/a/b/c")) {
            val result = converted(
                vless(
                    """"network":"grpc","grpcSettings":{"serviceName":"$path","authority":"cdn.example:443","multiMode":true,
                        "idle_timeout":30,"health_check_timeout":10,"permit_without_stream":true,"initial_windows_size":65536,"user_agent":"example"}""",
                ),
            )
            val grpc = result.getJSONObject("xray_stream").getJSONObject("grpcSettings")
            assertEquals(path, grpc.getString("serviceName"))
            assertEquals("cdn.example:443", grpc.getString("authority"))
            assertTrue(grpc.getBoolean("multiMode"))
            assertEquals(30, grpc.getInt("idle_timeout"))
            assertEquals("example", grpc.getString("user_agent"))
        }
        rejected(vless(""""network":"grpc","grpcSettings":{"serviceName":"/"}"""))
    }

    @Test
    fun grpc_authorityAllowsAnOmittedPortButNotAnEmptyOne() {
        fun node(authority: String) = vless(""""network":"grpc","grpcSettings":{"authority":"$authority"}""")
        for (host in listOf("cdn.example", "192.0.2.1", "[2001:db8::1]")) {
            converted(node(host))
            converted(node("$host:65535"))
            rejected(node("$host:"))
        }
    }

    @Test
    fun flatVless_keepsVisionUdp443AndReality() {
        val result = converted(
            vless(
                """"method":"raw","security":"reality","realitySettings":{"serverName":"sni.example","password":"$publicKey","shortId":"abcdef","spiderX":"/assets","mldsa65Verify":"${"A".repeat(2603)}"}""",
                """$account,"flow":"xtls-rprx-vision-udp443"""",
            ),
        )
        assertEquals("xtls-rprx-vision-udp443", result.getString("flow"))
        assertFalse(result.has("transport") || result.has("tls"))
        val stream = result.getJSONObject("xray_stream")
        assertEquals("tcp", stream.getString("network"))
        val reality = stream.getJSONObject("realitySettings")
        assertEquals("chrome", reality.getString("fingerprint"))
        assertEquals(publicKey, reality.getString("publicKey"))
        assertEquals("abcdef", reality.getString("shortId"))
        assertEquals("/assets", reality.getString("spiderX"))
        assertEquals(2603, reality.getString("mldsa65Verify").length)
    }

    @Test
    fun flatAndLegacyVmessAndTrojan_preserveAccountsAndNativeTransport() {
        val vmess = """"id":"test-id","alterId":0,"security":"aes-128-gcm""""
        for (settings in listOf("{$address,$vmess}", """{"vnext":[{$address,"users":[{$vmess}]}]}""")) {
            val result = converted("""{"protocol":"vmess","settings":$settings,"streamSettings":{"network":"grpc","grpcSettings":{"serviceName":"rpc"}}}""")
            assertEquals("xray-vmess", result.getString("type"))
            assertEquals("aes-128-gcm", result.getString("security"))
            assertEquals("rpc", result.getJSONObject("xray_stream").getJSONObject("grpcSettings").getString("serviceName"))
        }
        val trojan = """{$address,"password":"a:@%+ b"}"""
        for (settings in listOf(trojan, """{"servers":[$trojan]}""")) {
            val result = converted(
                """{"protocol":"trojan","settings":$settings,"streamSettings":{"network":"splithttp","security":"tls",
                "splithttpSettings":{"path":"/x","mode":"packet-up","extra":{"xPaddingBytes":"16-64","noGRPCHeader":true}}}}""",
            )
            assertEquals("xray-trojan", result.getString("type"))
            assertEquals("a:@%+ b", result.getString("password"))
            val stream = result.getJSONObject("xray_stream")
            assertEquals("xhttp", stream.getString("network"))
            val extra = stream.getJSONObject("xhttpSettings").getJSONObject("extra")
            assertEquals("16-64", extra.getString("xPaddingBytes"))
            assertTrue(extra.getBoolean("noGRPCHeader"))
        }
    }

    @Test
    fun rawKcpAndHttpUpgrade_areDistinctTransports() {
        val raw = converted("""{"protocol":"vless","settings":{"address":"2001:db8::1","port":443,$account}}""")
        assertEquals("2001:db8::1", raw.getString("server"))
        assertFalse(raw.has("transport") || raw.has("tls"))
        val kcp = converted(vless(""""network":"mkcp","kcpSettings":{"mtu":1350,"tti":50}""")).getJSONObject("transport")
        assertEquals("kcp", kcp.getString("type"))
        assertEquals(1350, kcp.getInt("mtu"))
        val upgrade = converted(vless(""""network":"httpupgrade","httpupgradeSettings":{"path":"/upgrade","host":"cdn.example"}"""))
        assertEquals("cdn.example", upgrade.getJSONObject("xray_stream").getJSONObject("httpupgradeSettings").getString("host"))
        rejected(vless(""""network":"kcp","kcpSettings":{"tti":101}"""))
    }

    @Test
    fun rejectsFullConfigsBypassUnknownKeysAndMalformedAccountsWithoutEchoingInput() {
        val node = vless()
        for (field in listOf("dns", "routing", "inbounds", "log", "route", "api", "policy")) {
            rejected("""{"outbounds":[$node],"$field":{}}""")
        }
        for (invalid in listOf(
            """{"outbounds":[$node,$node]}""", """{"protocol":"freedom","settings":{}}""", "vless://test-id@node.example:443",
            node + "{}", node.replace("443", "0"), node.replace("443", "65536"), node.replace("443", "443.0"), node.replace("443", "\"443\""),
            node.replace("node.example", "file:///private"), node.replace("test-id", ""), node.replace("none", "unsupported"),
            """{"protocol":"vmess","settings":{$address,"id":"test-id","alterId":1}}""",
            """{"protocol":"vless","settings":{"vnext":[{$address,"users":[{$account},{$account}]}]}}""",
            """{"protocol":"trojan","settings":{"servers":[{$address,"password":"hidden"},{$address,"password":"hidden"}]}}""",
            """{"protocol":"trojan","settings":{$address,"password":"hidden"},"proxySettings":{"tag":"direct"}}""",
            vless(""""security":"tls","security":"none""""), vless(""""security":null"""), vless(""""network":"unknown""""),
            vless(""""sockopt":{"dialerProxy":"direct"}"""), vless(""""network":"grpc","grpcSettings":{"multiMode":"true"}"""),
            vless(""""network":"xhttp","xhttpSettings":{"extra":{"downloadSettings":{"detour":"direct"}}}"""),
        )) {
            rejected(invalid)
        }
    }

    @Test
    fun rejectsIgnoredOrWeakenedVerification() {
        for (field in listOf(
            """"allowInsecure":true""",
            """"allowInsecure":"false"""",
            """"pinnedPeerCertSha256":"broken"""",
            """"pinnedPeerCertSha256":[false]""",
            """"verifyPeerCertByName":{}""",
            """"masterKeyLog":"/tmp/key"""",
            """"certificates":[{"certificateFile":"/tmp/cert"}]""",
            """"echConfigList":"https://resolver.example"""",
        )) {
            rejected(vless(""""security":"tls","tlsSettings":{$field}"""))
        }
        rejected(vless(""""tlsSettings":{"pinnedPeerCertSha256":"$pin"}"""))
        rejected(vless(""""security":"reality","realitySettings":{"publicKey":"bad"}"""))
        rejected(vless(""""security":"reality","realitySettings":{"publicKey":"$publicKey","mldsa65Verify":"unsupported"}"""))
        val vision = """$account,"flow":"xtls-rprx-vision""""
        rejected(vless(""""security":"tls","tlsSettings":{"maxVersion":"1.2"}""", vision))
        rejected(vless(""""security":"tls","network":"ws"""", vision))
        rejected(vless(user = vision))
    }

    @Test
    fun encryptedVlessAndVmess_useNativeMultiplexAndXudpOnlyForVision() {
        val user = """"id":"test-id","encryption":"$encryption""""
        val mux = """"multiplex":{"maxInnerConns":4,"xudpMaxInnerConns":8,"maxReuseTimes":12,"xudpMaxReuseTimes":6,"xudpProxyUDP443":"skip"}"""
        val encrypted = converted(vless(user = "$user,$mux"))
        assertEquals(encryption, encrypted.getString("encryption"))
        assertEquals("skip", encrypted.getJSONObject("xray_multiplex").getString("xudpProxyUDP443"))
        for (settings in listOf("""$address,"id":"test-id"""", """"vnext":[{$address,"users":[{"id":"test-id"}]}]""")) {
            val vmess = converted("""{"protocol":"vmess","settings":{$settings,$mux}}""")
            assertEquals(8, vmess.getJSONObject("xray_multiplex").getInt("xudpMaxInnerConns"))
            assertFalse(vmess.has("multiplex") || vmess.has("encryption"))
        }
        val vision = """$account,"flow":"xtls-rprx-vision""""
        val xudp = converted(vless(""""security":"tls"""", """$vision,"multiplex":{"xudpMaxInnerConns":4}"""))
        assertEquals(4, xudp.getJSONObject("xray_multiplex").getInt("xudpMaxInnerConns"))
        rejected(vless(""""security":"tls"""", "$vision,$mux"))
        rejected("""{"protocol":"trojan","settings":{$address,"password":"hidden",$mux}}""")
        rejected("""{"protocol":"vless","settings":{$address,$user},"mux":{"enabled":true}}""")
        for (invalid in listOf(
            """"maxInnerConns":32768""",
            """"maxInnerConns":0""",
            """"maxInnerConns":"4"""",
            """"xudpMaxInnerConns":1,"xudpProxyUDP443":"drop"""",
            """"maxInnerConns":1,"enabled":true""",
        )) {
            rejected(vless(user = """$account,"multiplex":{$invalid}"""))
        }
        rejected(vless(user = user.replace(publicKey, "invalid")))
        rejected(vless(user = user.replace(publicKey, "100-35-35.100-1-2001.$publicKey")))
        assertEquals(encryption, NativeXray.validateEncryption(encryption))
        assertNull(assertThrows(IllegalArgumentException::class.java) { NativeXray.validateEncryption("hidden") }.cause)
    }

    @Test
    fun streamSettings_normalizesWithoutMutatingAndKeepsAdvancedXhttp() {
        val options = """"method":"splithttp","splithttpSettings":{"host":"cdn.example","path":"/x","mode":"packet-up",
            "extra":{"headers":{"X-Example":"value"},"xPaddingObfsMode":true,"xPaddingMethod":"tokenish","xPaddingPlacement":"header",
            "sessionIDTable":"Base62","sessionIDLength":"10-20","sessionIDPlacement":"query","sessionIDKey":"sid",
            "seqPlacement":"header","uplinkHTTPMethod":"GET","uplinkDataPlacement":"cookie","uplinkChunkSize":512,
            "xmux":{"maxConnections":"2-4","hMaxRequestTimes":100,"hKeepAlivePeriod":-1}}}"""
        val raw = JSONObject("{$options}")
        val normalized = NativeXray.streamSettings(raw, vision = false)
        assertTrue(raw.has("method") && raw.has("splithttpSettings"))
        assertEquals("xhttp", normalized.getString("network"))
        val extra = normalized.getJSONObject("xhttpSettings").getJSONObject("extra")
        assertEquals("Base62", extra.getString("sessionIDTable"))
        assertEquals("10-20", extra.getString("sessionIDLength"))
        assertEquals("cookie", extra.getString("uplinkDataPlacement"))
        assertEquals("2-4", extra.getJSONObject("xmux").getString("maxConnections"))
        for (invalid in listOf(
            options.replace("10-20", "10-257"),
            options.replace("packet-up", "stream-one"),
            options.replace("2-4", "2-65"),
            options.replace("512", "16777217"),
            options.replace("512", """64,"scMaxEachPostBytes":8192"""),
            options.replace("512", """512,"uplinkDataKey":"${"a".repeat(129)}""""),
            options.replace("512", """512,"scMaxEachPostBytes":65536"""),
            options.replace("hMaxRequestTimes", "cMaxReuseTimes"),
            options.replace("\"extra\"", """"noGRPCHeader":true,"extra""""),
            options.replace("\"headers\"", """"sockopt":{},"headers""""),
        )) {
            rejected(vless(invalid))
        }
    }

    @Test
    fun inlineEchAndCombinedCertificateChecks_doNotWeakenOrDropTransportOptions() {
        val ech = "AEb+DQBCAAAgACAHo3y8FCCTyLdV3BsQ6Gy0JjdK0WqoU+0L38CyuG0cfAAMAAEAAQABAAIAAQADAAtleGFtcGxlLmNvbQAA"
        val inline = """"security":"tls","tlsSettings":{"echConfigList":"$ech","pinnedPeerCertSha256":"$pin","verifyPeerCertByName":"verify.example"}"""
        val inlineH3 = h3.replace("\"alpn\"", """"echConfigList":"$ech","alpn"""")
        val bridged = converted(vless(inlineH3))
        assertEquals(ech, bridged.getJSONObject("tls").getJSONObject("ech").getJSONArray("config").getString(1))
        assertEquals("xhttp", bridged.getJSONObject("transport").getString("type"))
        rejected(vless(h3Upload.replace("$h3,$salamander", inlineH3)))
        rejected(vless(h3Download.replace("$h3,$udpHeader", inlineH3)))
        val result = converted(vless("""$inline,"network":"ws","wsSettings":{"path":"/socket?ed=2048","headers":{"Host":"cdn.example"}}"""))
        assertFalse(result.has("xray_stream"))
        val tls = result.getJSONObject("tls")
        assertEquals(ech, tls.getJSONObject("ech").getJSONArray("config").getString(1))
        assertEquals(pin, tls.getJSONArray("certificate_sha256").getString(0))
        assertEquals("verify.example", tls.getJSONArray("verify_certificate_by_name").getString(0))
        val ws = result.getJSONObject("transport")
        assertEquals("/socket", ws.getString("path"))
        assertEquals(2048, ws.getInt("max_early_data"))
        assertEquals("cdn.example", ws.getJSONObject("headers").getString("Host"))
        assertThrows(IllegalArgumentException::class.java) { NativeXray.streamSettings(JSONObject("{$inline}"), false) }
        rejected(vless(inline, """$account,"flow":"xtls-rprx-vision""""))
        rejected(vless("""$inline,"network":"grpc","grpcSettings":{"serviceName":"/service/method"}"""))
    }

    private val mask = """"finalmask":{"tcp":[{"type":"fragment","settings":{"packets":"tlshello","length":"10-30","delay":"0-5","maxSplit":32}}]}"""
    private val packet = """{"type":"str","packet":"hello"}"""
    private val tcpHeader = """"finalMask":{"tcp":[{"type":"header-custom","settings":{"clients":[[$packet]],"servers":[[$packet]]}}]}"""
    private val udpHeader = """"finalmask":{"udp":[{"type":"header-custom","settings":{"mode":"prefix","client":[$packet],"server":[$packet]}}]}"""
    private val salamander = """"finalmask":{"udp":[{"type":"salamander","settings":{"password":"test"}}]}"""
    private fun gecko(size: String) = salamander.replace("\"password\"", """"packetSize":$size,"password"""")
    private fun binaryHeader(header: String) = header.replaceFirst(packet, """{"type":"hex","packet":"00aF"}""")
        .replace(packet, """{"packet":"+/8=","type":"base64"}""")
    private val destination = """"address":"Down.Example","port":8443"""
    private val reality = """"network":"xhttp","security":"reality","realitySettings":{"password":"$publicKey","shortId":"ab"}"""
    private val h3Upload = """$h3,$salamander,"splithttpSettings":{"mode":"packet-up","extra":{"downloadSettings":{
        $destination,$reality,$tcpHeader,"xhttpSettings":{"path":"/down"}}}}"""
    private val h3Download = """$reality,"xhttpSettings":{"downloadSettings":{$destination,$h3,$udpHeader,"splithttpSettings":{"path":"/h3"}}}"""

    @Test
    fun splitXhttp_normalizesEachDestinationSecurityAndMaskIndependently() {
        val envelope = """{"outbounds":[${vless(h3Upload)}]}"""
        val explicit = converted(envelope).getJSONObject("xray_stream")
        val standard = NativeXray.streamSettings(JSONObject("{$h3Upload}"), false)
        for (stream in listOf(explicit, standard)) {
            assertFalse(stream.has("method") || stream.has("splithttpSettings"))
            assertEquals("salamander", stream.getJSONObject("finalmask").getJSONArray("udp").getJSONObject(0).getString("type"))
            val down = stream.getJSONObject("xhttpSettings").getJSONObject("extra").getJSONObject("downloadSettings")
            assertEquals("down.example", down.getString("address"))
            assertEquals(8443, down.getInt("port"))
            assertEquals("/down", down.getJSONObject("xhttpSettings").getString("path"))
            assertFalse(down.has("tlsSettings") || down.has("finalMask"))
            val settings = down.getJSONObject("realitySettings")
            assertEquals("down.example", settings.getString("serverName"))
            assertEquals(publicKey, settings.getString("publicKey"))
            assertEquals("header-custom", down.getJSONObject("finalmask").getJSONArray("tcp").getJSONObject(0).getString("type"))
        }
        val tcpDownload = h3Upload.replace(reality, """"network":"xhttp","security":"tls"""")
        val tcp = converted(vless(tcpDownload)).getJSONObject("xray_stream").getJSONObject("xhttpSettings")
        val tcpTls = tcp.getJSONObject("extra").getJSONObject("downloadSettings").getJSONObject("tlsSettings")
        assertEquals("chrome", tcpTls.getString("fingerprint"))
        assertFalse(tcpTls.has("alpn") || tcpTls.has("pinnedPeerCertSha256"))
        val stream = converted(vless(h3Download)).getJSONObject("xray_stream")
        val scalarDownload = h3Download.replace("[\"h3\"]", "\"h3\"")
        assertEquals(stream.toString(), converted(vless(scalarDownload)).getJSONObject("xray_stream").toString())
        assertEquals("node.example", stream.getJSONObject("realitySettings").getString("serverName"))
        val down = stream.getJSONObject("xhttpSettings").getJSONObject("downloadSettings")
        assertEquals("xhttp", down.getString("network"))
        assertEquals("/h3", down.getJSONObject("xhttpSettings").getString("path"))
        val tls = down.getJSONObject("tlsSettings")
        assertEquals(pin, tls.getString("pinnedPeerCertSha256"))
        assertEquals("verify.example", tls.getString("verifyPeerCertByName"))
        assertEquals("h3", tls.getJSONArray("alpn").getString(0))
        assertFalse(tls.has("fingerprint"))
    }

    @Test
    fun splitXhttp_rejectsMissingDestinationsNestedDownloadsAndSecurityOverrides() {
        for (invalid in listOf(
            h3Upload.replace("$destination,", ""), h3Upload.replace("Down.Example", "env:SECRET"),
            h3Download.replace("Down.Example", "0.0.0.0"), h3Download.replace("Down.Example", "[::]"),
            h3Upload.replace("8443", "0"), h3Upload.replace("8443", "65536"), h3Upload.replace("8443", "\"443\""),
            h3Upload.replace("\"xhttp\"", "\"raw\""), h3Upload.replace("\"network\":\"xhttp\",", ""),
            h3Upload.replace("$destination,", """$destination,"method":"xhttp","""),
            h3Upload.replace("$h3,$salamander", """"network":"xhttp""""),
            h3Upload.replace(reality, """"network":"xhttp","security":"none""""),
            h3Upload.replace("packet-up", "stream-one"),
            h3Upload.replace("\"path\"", """"mode":"stream-one","path""""),
            h3Upload.replace("\"path\"", """"extra":{"downloadSettings":{$destination,$reality}},"path""""),
            h3Upload.replace("\"path\"", """"downloadSettings":{$destination,$reality},"path""""),
            h3Download.replace("\"alpn\"", """"allowInsecure":true,"alpn""""),
            h3Download.replace("\"alpn\"", """"fingerprint":"chrome","alpn""""),
            h3Download.replace("\"h3\"", "\"http/1.1\"").replace(",$udpHeader", ""),
        )) {
            rejected(vless(invalid))
        }
        rejectedMask(vless(h3Upload.replace(tcpHeader, udpHeader)), R.string.xray_mask_incompatible)
        rejectedMask(vless(h3Download.replace(udpHeader, mask)), R.string.xray_mask_incompatible)
        for (key in listOf("sockopt", "detour", "dns", "rawSettings", "tlsSettings", "script")) {
            rejected(vless(h3Upload.replace(destination, """$destination,"$key":{}""")))
        }
    }

    @Test
    fun finalMask_limitsFixedHeadersAndSalamanderToCompatibleTransports() {
        converted(vless(tcpHeader.replace("hello", "a".repeat(64))))
        converted(vless("$h3," + udpHeader.replace(""""mode":"prefix",""", "")))
        converted(vless("$h3," + salamander.replace("test", "a".repeat(128))))
        rejectedMask(vless(""""security":"tls",$tcpHeader""", """$account,"flow":"xtls-rprx-vision""""), R.string.xray_mask_incompatible)
        for (invalid in listOf(udpHeader, salamander, "$h3,$mask", "$h3,$tcpHeader", "$h3," + mask.replace("tcp", "udp"))) {
            rejectedMask(vless(invalid), R.string.xray_mask_incompatible)
        }
        for (invalid in listOf(
            tcpHeader.replace("[[$packet]]", "[$packet]"), tcpHeader.replace("[$packet]", "[$packet,$packet]"),
            tcpHeader.replace("[$packet]", "[$packet],[$packet]"), tcpHeader.replace("clients", "errors"),
            tcpHeader.replace("\"packet\"", """"reuse":"id","packet""""),
            "$h3," + udpHeader.replace("prefix", "standalone"), "$h3," + udpHeader.replace("\"hello\"", "[1]"),
            "$h3," + udpHeader.replace("client", "clients"), "$h3," + udpHeader.replace("[$packet]", "[$packet,$packet]"),
        )) {
            rejectedMask(vless(invalid), R.string.xray_mask_header_structure)
        }
        for (invalid in listOf(
            salamander.replace("test", ""),
            salamander.replace("test", "abc"),
            salamander.replace("test", "a".repeat(129)),
            salamander.replace("test", "non-ASCII-é"),
            salamander.replace("\"test\"", "1"),
            salamander.replace("\"udp\"", """"quicParams":{},"udp""""),
        )) {
            rejectedMask(vless("$h3,$invalid"), R.string.xray_mask_settings)
        }
    }

    @Test
    fun finalMask_preservesFixedBinaryHeadersAndRejectsNoncanonicalPackets() {
        for ((transport, header) in listOf("" to tcpHeader, "$h3," to udpHeader)) {
            val stream = converted(vless(transport + binaryHeader(header))).getJSONObject("xray_stream")
            val udp = header == udpHeader
            val settings = stream.getJSONObject("finalmask").getJSONArray(if (udp) "udp" else "tcp").getJSONObject(0).getJSONObject("settings")
            fun item(key: String) = if (udp) settings.getJSONArray(key).getJSONObject(0) else settings.getJSONArray("${key}s").getJSONArray(0).getJSONObject(0)
            assertEquals("hex", item("client").getString("type"))
            assertEquals("00aF", item("client").getString("packet"))
            assertEquals("base64", item("server").getString("type"))
            assertEquals("+/8=", item("server").getString("packet"))
            fun config(type: String, data: String) = vless(transport + header.replace(packet, """{"type":"$type","packet":"$data"}"""))
            for ((type, data) in listOf(
                "str" to " ",
                "str" to "~".repeat(64),
                "hex" to "00",
                "hex" to "ff".repeat(64),
                "base64" to "AA==",
                "base64" to "AAAA",
                "base64" to "A".repeat(86) + "==",
            )) {
                converted(config(type, data))
            }
            for ((type, data) in listOf(
                "str" to "é", "array" to "hello", "hex" to "hello", "hex" to "abc", "hex" to "0x", "hex" to "Ａ0",
                "base64" to "AA", "base64" to "AB==", "base64" to "AAA==", "base64" to "-_8=", "base64" to "AA =",
            )) {
                rejectedMask(config(type, data), R.string.xray_mask_header_type)
            }
            for ((type, data) in listOf(
                "str" to "",
                "str" to "a".repeat(65),
                "hex" to "",
                "hex" to "ff".repeat(65),
                "base64" to "",
                "base64" to "A".repeat(87) + "=",
            )) {
                rejectedMask(config(type, data), R.string.xray_mask_header_size)
            }
        }
    }

    @Test
    fun finalMask_geckoRequiresAnIntegerOrCanonicalBoundedRange() {
        for (size in listOf("512", "1400", "\"512-1400\"", "\"1200-1200\"")) {
            val stream = converted(vless("$h3,${gecko(size)}")).getJSONObject("xray_stream")
            val entry = stream.getJSONObject("finalmask").getJSONArray("udp").getJSONObject(0)
            assertEquals("salamander", entry.getString("type"))
            assertEquals(JSONObject("""{"size":$size}""").get("size"), entry.getJSONObject("settings").get("packetSize"))
        }
        for (size in listOf(
            "0", "42", "511", "1401", "512.0", "5.12e2", "null", "false", "[512]", "\"512\"", "\"0512-1400\"", "\"512-01400\"",
            "\"511-512\"", "\"512-1401\"", "\"1400-512\"", "\"512- 514\"", "\"+512-514\"", "\"512-514-515\"",
        )) {
            rejectedMask(vless("$h3,${gecko(size)}"), R.string.xray_mask_settings)
        }
        rejectedMask(vless("$h3," + salamander.replace("salamander", "gecko")), R.string.xray_mask_unsupported)
    }

    @Test
    fun finalMask_reasonsExcludeCredentialsAndSurviveStreamAndSplitValidation() {
        for (key in listOf("script", "hook", "file", "scriptFile")) {
            val header = tcpHeader.replace("\"packet\"", """"$key":"private","packet"""")
            rejectedMask(vless(h3Upload.replace(tcpHeader, header)), R.string.xray_mask_unsafe)
            val error = assertThrows(UnsupportedEntryException::class.java) { NativeXray.streamSettings(JSONObject("{$header}"), false) }
            assertEquals(app.getString(R.string.xray_mask_unsafe), error.message)
            assertNull(error.cause)
        }
        val h2 = h3.replace("\"h3\"", "\"h2\"")
        val error = assertThrows(UnsupportedEntryException::class.java) { NativeXray.validateH2Split(JSONObject("{$h2,$mask}")) }
        assertEquals(app.getString(R.string.xray_mask_incompatible), error.message)
        assertNull(error.cause)
        rejectedMask(vless(mask.replace("fragment", "filter").replace("maxSplit", "script")), R.string.xray_mask_unsafe)
        rejectedMask(vless(mask.replace("fragment", "private")), R.string.xray_mask_unsupported)
        rejectedMask(vless(""""finalmask":null"""), R.string.xray_mask_settings)
        rejectedMask(vless("$mask,$mask"), R.string.xray_mask_settings)
        rejectedMask(vless(tcpHeader.replace("\"packet\"", """"packet":"private","packet"""")), R.string.xray_mask_settings)
    }

    @Test
    fun finalMask_onlyOneBoundedTcpFragmentAndNoSideChannels() {
        val stream = converted(vless(""""security":"tls",$mask""")).getJSONObject("xray_stream")
        val fragment = stream.getJSONObject("finalmask").getJSONArray("tcp").getJSONObject(0)
        assertEquals("10-30", fragment.getJSONObject("settings").getString("length"))
        val multiple = mask.replace("\"length\":\"10-30\"", """"lengths":[1,"10-30"]""")
        val masks = converted(vless(multiple)).getJSONObject("xray_stream").getJSONObject("finalmask")
        assertEquals(2, masks.getJSONArray("tcp").getJSONObject(0).getJSONObject("settings").getJSONArray("lengths").length())
        rejectedMask(vless(mask.replace("tcp", "udp")), R.string.xray_mask_incompatible)
        rejectedMask(vless("""$mask,"network":"kcp""""), R.string.xray_mask_incompatible)
        rejectedMask(vless(mask.replace("fragment", "xmc")), R.string.xray_mask_unsupported)
        rejectedMask(vless(mask.replace("maxSplit", "script")), R.string.xray_mask_unsafe)
        for (invalid in listOf(mask.replace("10-30", "0-30"), mask.replace("10-30", "1-65537"), mask.replace("0-5", "1001"), """$mask,"finalMask":{}""")) {
            rejectedMask(vless(invalid), R.string.xray_mask_settings)
        }
        for (invalid in listOf(
            """$mask,"method":"raw","network":"grpc"""",
            """"security":"reality","realitySettings":{"publicKey":"$publicKey","spiderX":"/?c=99999"}""",
            """"security":"tls","tlsSettings":{"verifyPeerCertByName":"fromMitm"}""",
            """"network":"ws","wsSettings":{"path":"//other.example/path"}""",
            """"network":"grpc","grpcSettings":{"authority":"user@other.example"}""",
        )) {
            rejected(vless(invalid))
        }
    }

    @Test
    fun finalMask_limitsExplicitFragmentCountAndTotalDelay() {
        fun fragment(options: String) = vless(mask.replace(""""delay":"0-5","maxSplit":32""", options))
        for (options in listOf(
            """"delay":1000""",
            """"delay":1000,"maxSplit":0""",
            """"maxSplit":4096""",
            """"delay":"0-1000","maxSplit":"1-5"""",
            """"maxSplit":6,"delays":[0,1000]""",
        )) {
            converted(fragment(options))
        }
        rejectedMask(fragment(""""maxSplit":"0-1""""), R.string.xray_mask_settings)
        for (options in listOf(
            """"maxSplit":4097""",
            """"maxSplit":"1-4097"""",
            """"delay":"0-1000","maxSplit":"1-6"""",
            """"maxSplit":6,"delays":[1,1000]""",
            """"delays":[1,"0-1000"],"maxSplit":6""",
        )) {
            rejectedMask(fragment(options), R.string.xray_mask_budget)
        }
    }

    @Test
    fun nativeOutbounds_roundTripThroughApplicationBuilder() = ConfigBuilderTestEnv.io {
        val profiles = mapOf(
            "xhttp-h3-upload" to vless(h3Upload),
            "xhttp-h3-download" to vless(h3Download),
            "tcp-binary-header" to vless(binaryHeader(tcpHeader)),
            "h3-binary-header" to vless("$h3,${binaryHeader(udpHeader)}"),
            "h3-gecko" to vless("$h3," + gecko("\"512-1400\"")),
            "encrypted" to vless(user = """"id":"test-id","encryption":"$encryption","multiplex":{"maxInnerConns":4,"xudpMaxInnerConns":4}"""),
            "vision" to vless(""""security":"tls","tlsSettings":{"pinnedPeerCertSha256":"$pin"},$mask""", """$account,"flow":"xtls-rprx-vision""""),
            "grpc" to """{"protocol":"vmess","settings":{$address,"id":"test-id","multiplex":{"xudpMaxInnerConns":4}},
                "streamSettings":{"network":"grpc","security":"tls","grpcSettings":{"serviceName":"/svc/Custom","multiMode":true,"authority":"cdn.example"}}}""",
            "xhttp" to """{"protocol":"trojan","settings":{$address,"password":"test"},"streamSettings":{"network":"xhttp","security":"tls",
                "xhttpSettings":{"mode":"packet-up","extra":{"sessionIDTable":"Base62","sessionIDLength":"10-20","uplinkDataPlacement":"header"}}}}""",
        )
        for ((key, text) in profiles) {
            val node = ProxyEntity().putBean(
                ConfigBean().applyDefaultValues().apply {
                    type = 2
                    config = text
                    name = key
                },
            )
            val config = buildConfig(node).config
            val root = JSONObject(config)
            val tag = root.getJSONObject("route").getString("final")
            val outbounds = root.getJSONArray("outbounds")
            val actual = (0 until outbounds.length()).map(outbounds::getJSONObject).single { it.getString("tag") == tag }
            assertTrue(actual.has("xray_stream"))
            assertFalse(actual.has("tls") || actual.has("transport"))
            File("build/generated-core-configs/custom").apply { mkdirs() }.resolve("native-$key.json").writeText(config)
        }
    }

    @Test
    fun xdrive_onlyEncryptedVlessWithRemoteStorageAndNoBypass() {
        val user = """"id":"test-id","encryption":"$encryption","multiplex":{"maxInnerConns":8,"xudpProxyUDP443":"reject"}"""
        val google = """"service":"google-drive","secrets":["one","two","three"]"""
        val s3 = """"service":"s3","secrets":["one","two"],"s3":{"endpoint":"https://storage.example","bucket":"test"}"""
        fun profile(storage: String) = vless(""""network":"xdrive","xdriveSettings":{"remoteFolder":"test","xmux":{"maxConnections":4},$storage}""", user)
        for (storage in listOf(google, s3)) {
            val result = converted(profile(storage))
            assertEquals("xray-xdrive", result.getString("type"))
            assertEquals(encryption, result.getString("encryption"))
            assertEquals(8, result.getJSONObject("multiplex").getInt("maxInnerConns"))
            assertEquals("test", result.getJSONObject("xdrive").getString("remoteFolder"))
            assertFalse(result.has("transport") || result.has("tag"))
        }
        val node = profile(google)
        rejectedMask(node.replace("\"network\"", """$mask,"network""""), R.string.xray_mask_incompatible)
        for (invalid in listOf(
            node.replace("google-drive", "local"), node.replace("google-drive", "template"), node.replace("three", ""),
            node.replace(encryption, "none"), node.replace("reject", "skip"), node.replace("test-id", ""),
            node.replace("\"maxConnections\":4", "\"maxConnections\":65"), profile("""$google,"template":{}"""),
            profile(s3.replace("https://", "http://")), profile(s3.replace("storage.example", "user@storage.example")),
            node.replace("\"network\"", """"security":"tls","tlsSettings":{"pinnedPeerCertSha256":"$pin"},"network""""),
        )) {
            rejected(invalid)
        }
    }
}
