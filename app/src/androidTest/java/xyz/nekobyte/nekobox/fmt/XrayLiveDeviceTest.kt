package xyz.nekobyte.nekobox.fmt

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.bg.proto.TestInstance
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.v2ray.VMessBean

/** Opt in on an isolated install with liveReality=true, realityPort (adb reverse) and realityPublicKey. */
@RunWith(AndroidJUnit4::class)
class XrayLiveDeviceTest {
    @Test(timeout = 40_000)
    fun xrayVisionReality() = probe(Key.ENGINE_XRAY_ONLY)

    @Test(timeout = 40_000)
    fun singBoxVisionReality() = probe(Key.ENGINE_SING_BOX)

    @Test(timeout = 40_000)
    fun automaticVisionReality() = probe(Key.ENGINE_AUTO)

    private fun probe(engine: String) {
        val preferXray = engine == Key.ENGINE_XRAY_ONLY
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("liveReality") == "true")
        val port = requireNotNull(args.getString("realityPort")).toInt()
        require(port in 1024..65535)
        val publicKey = requireNotNull(args.getString("realityPublicKey"))
        require(publicKey.matches(Regex("[A-Za-z0-9_-]{43}")))
        val profile = ProxyEntity().putBean(
            VMessBean().apply {
                name = "vision-peer"
                serverAddress = LOCALHOST
                serverPort = port
                alterId = -1
                uuid = "00000000-0000-4000-8000-000000000001"
                encryption = "xtls-rprx-vision"
                security = "tls"
                sni = "peer.test"
                realityPubKey = publicKey
                realityShortId = "0123456789abcdef"
                initializeDefaultValues()
            },
        )
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val connection = NekoBoxConnection(NekoBoxConnection.CONNECTION_ID_SHORTCUT)
        runBlocking(Dispatchers.IO) {
            // Socket protection needs the actual service state. Bind without starting a tunnel or opening Home.
            try {
                withContext(Dispatchers.Main) {
                    connection.connect(context, null)
                    withTimeout(10_000) { while (connection.service == null) delay(50) }
                }
                check(connection.service?.stoppedWithoutTunnel() == true)
                val config = buildConfig(profile, forTest = true, engine = engine)
                val root = JSONObject(config.config)
                val tag = root.getJSONObject("route").getString("final")
                val outbounds = root.getJSONArray("outbounds")
                val outbound = (0 until outbounds.length()).map(outbounds::getJSONObject).single { it.optString("tag") == tag }
                assertEquals(if (preferXray) "xray-vless" else "vless", outbound.getString("type"))
                check(outbound.getString("server") == LOCALHOST && outbound.getInt("server_port") == port && !outbound.has("detour"))
                assertEquals("xtls-rprx-vision", outbound.getString("flow"))
                assertEquals(engine == Key.ENGINE_AUTO, outbound.optBoolean("strict_vision"))
                if (preferXray) {
                    assertEquals("reality", outbound.getJSONObject("xray_stream").getString("security"))
                } else {
                    assertTrue(outbound.getJSONObject("tls").getJSONObject("reality").getBoolean("enabled"))
                }

                // Only the authenticated peer answers this virtual destination, never a listener on the device.
                val url = "http://$LOCALHOST:9/vision"
                val test = TestInstance(profile, url, 10_000, config, answerUrl = url)
                assertTrue(test.doTest() >= 0)
                assertTrue("Wrong peer response", test.answer == publicKey)
            } finally {
                withContext(Dispatchers.Main) { connection.disconnect(context) }
            }
        }
    }
}
