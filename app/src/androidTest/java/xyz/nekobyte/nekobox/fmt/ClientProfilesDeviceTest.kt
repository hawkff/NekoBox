package xyz.nekobyte.nekobox.fmt

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import libcore.Libcore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.group.ImportReport
import xyz.nekobyte.nekobox.group.RawUpdater
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.net.LocalResolverImpl
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import xyz.nekobyte.nekobox.proxy.config.ProtocolTemplate
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** Exercise the packaged bindings and Android platform hooks without starting a VPN or dialing any server. */
@RunWith(AndroidJUnit4::class)
class ClientProfilesDeviceTest {
    @Test
    fun allTemplatesConstructAClient() {
        for (template in ProtocolTemplate.entries) {
            val bean = ConfigBean().applyDefaultValues().apply {
                name = template.title
                type = template.kind
                config = if (template == ProtocolTemplate.WARP) warpProfile(template.json) else template.json
            }
            val built = buildConfig(ProxyEntity().putBean(bean), forTest = true, reportHosts = emptyList())
            try {
                Libcore.newSingBoxInstance(built.config, LocalResolverImpl).close()
            } catch (e: Exception) {
                throw AssertionError("Could not construct ${template.title}", e)
            }
        }
    }

    @Test
    fun splitXhttpImportsBothMasksAndRejectsAnUnsafeDownload() = runBlocking {
        val stream = JSONObject(
            """
            {
              "network":"xhttp","security":"tls","tlsSettings":{"alpn":["h3"]},
              "finalmask":{"udp":[{"type":"salamander","settings":{"password":"example","packetSize":"512-1200"}}]},
              "xhttpSettings":{"mode":"stream-up","downloadSettings":{
                "address":"download.example.invalid","port":443,"network":"xhttp","security":"tls",
                "finalMask":{"tcp":[{"type":"header-custom","settings":{
                  "clients":[[{"type":"hex","packet":"00ff"}]],
                  "servers":[[{"type":"base64","packet":"AP8="}]]
                }}]}
              }}
            }
            """.trimIndent(),
        )
        val profile = JSONObject(ProtocolTemplate.XRAY_VLESS.json).put("streamSettings", stream)
        val bean = RawUpdater.parseImport(profile.toString())!!.proxies.single() as ConfigBean
        assertEquals(2, bean.type)
        val built = buildConfig(ProxyEntity().putBean(bean.applyDefaultValues()), forTest = true, reportHosts = emptyList())
        Libcore.newSingBoxInstance(built.config, LocalResolverImpl).close()

        val report = ImportReport()
        val invalid = profile.toString().replace("\"packet\":", "\"script\":")
        assertNull(RawUpdater.parseImport(invalid, report = report))
        assertEquals(listOf(app.getString(R.string.xray_mask_unsafe)), report.reasons.toList())
    }

    private fun warpProfile(text: String): String {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val encoder = Base64.getEncoder()
        return JSONObject(text)
            .put("private_key", encoder.encodeToString(keys.generateKeyPair().private.encoded))
            .put("peer_public_key", encoder.encodeToString(keys.generateKeyPair().public.encoded))
            .toString()
    }
}
