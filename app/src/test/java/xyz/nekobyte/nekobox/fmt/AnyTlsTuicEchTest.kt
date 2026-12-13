package xyz.nekobyte.nekobox.fmt

import android.app.Application
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.hysteria.HysteriaBean
import xyz.nekobyte.nekobox.fmt.tuic.TuicBean
import xyz.nekobyte.nekobox.fmt.tuic.buildSingBoxOutboundTuicBean
import xyz.nekobyte.nekobox.fmt.tuic.parseTuic
import xyz.nekobyte.nekobox.fmt.tuic.toUri
import xyz.nekobyte.nekobox.fmt.v2ray.StandardV2RayBean
import xyz.nekobyte.nekobox.group.RawUpdater
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.proxy.anytls.AnyTLSBean
import xyz.nekobyte.nekobox.proxy.anytls.AnyTLSSettingsActivity
import xyz.nekobyte.nekobox.proxy.anytls.buildSingBoxOutboundAnyTLSBean
import xyz.nekobyte.nekobox.proxy.anytls.parseAnytls
import xyz.nekobyte.nekobox.proxy.anytls.toUri
import xyz.nekobyte.nekobox.ui.profile.TuicSettingsActivity
import java.net.URLEncoder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AnyTlsTuicEchTest {
    private val config = "AEb+DQBCAAAgACAHo3y8FCCTyLdV3BsQ6Gy0JjdK0WqoU+0L38CyuG0cfAAMAAEAAQABAAIAAQADAAtleGFtcGxlLmNvbQAA"
    private val anyTls = "anytls://password@proxy.example:443?insecure=1"
    private val tuic = "tuic://00000000-0000-4000-8000-000000000001:password@proxy.example:443?allow_insecure=1"

    @Test
    fun inlineConfigKeepsRawAndEscapedPlusAndBuildsPem() {
        val pem = listOf("-----BEGIN ECH CONFIGS-----", config, "-----END ECH CONFIGS-----")
        val form = URLEncoder.encode(pem.joinToString("\n"), "UTF-8")
        assertEquals(config, parseAnytls("$anyTls&ech=$form").echConfig)
        assertEquals(config, parseTuic("$tuic&ech=$form").echConfig)
        val a = parseAnytls("$anyTls&ech=$config#node").applyDefaultValues()
        val t = parseTuic("$tuic&ech=$config#node").applyDefaultValues()
        assertEquals(config, a.echConfig)
        assertEquals(config, t.echConfig)
        a.echConfig = pem.joinToString("\n")
        t.echConfig = pem.joinToString("\n")
        assertEquals(pem, buildSingBoxOutboundAnyTLSBean(a).tls!!.ech!!.config)
        assertEquals(pem, buildSingBoxOutboundTuicBean(t).tls!!.ech!!.config)
        assertTrue(a.toUri().contains("%2B"))
        assertTrue(t.toUri().contains("%2B"))
        assertEquals(config, parseAnytls(a.toUri()).echConfig)
        assertEquals(config, parseTuic(t.toUri()).echConfig)

        a.enableECH = false
        t.enableECH = false
        assertFalse(a.toUri().contains("ech="))
        assertFalse(t.toUri().contains("ech="))
        assertNull(buildSingBoxOutboundAnyTLSBean(a.clone()).tls!!.ech)
        assertNull(buildSingBoxOutboundTuicBean(t.clone()).tls!!.ech)
    }

    @Test
    fun automaticEchUsesTheResolverAndSharesWithoutDowngrading() {
        val a = parseAnytls(anyTls).applyDefaultValues().apply { enableECH = true }
        val t = parseTuic(tuic).applyDefaultValues().apply { enableECH = true }
        for (ech in listOf(buildSingBoxOutboundAnyTLSBean(a).tls!!.ech, buildSingBoxOutboundTuicBean(t).tls!!.ech)) {
            assertEquals(true, ech!!.enabled)
            assertNull(ech.config)
        }
        for (bean in listOf(a, t)) {
            val link = ProxyEntity().putBean(bean).toStdLink()
            assertTrue(link.startsWith("sn://"))
            assertEquals(bean, parseUniversal(link))
        }
    }

    @Test
    fun linksAndBuildersRejectInvalidOrIncompatibleEch() {
        for (query in listOf("ech=", "ech=bad", "ech=https://resolver.example/", "ech=$config&ech=bad", "ech=$config&pbk=k", "ech=$config&disable_sni=true", "ech=$config&sni=192.0.2.1")) {
            assertThrows(IllegalArgumentException::class.java) { parseAnytls("$anyTls&$query") }
            assertThrows(IllegalArgumentException::class.java) { parseTuic("$tuic&$query") }
        }
        val a = parseAnytls(anyTls).applyDefaultValues().apply {
            enableECH = true
            realityPubKey = "key"
        }
        val t = parseTuic(tuic).applyDefaultValues().apply {
            enableECH = true
            disableSNI = true
        }
        assertThrows(IllegalArgumentException::class.java) { buildSingBoxOutboundAnyTLSBean(a) }
        assertThrows(IllegalArgumentException::class.java) { buildSingBoxOutboundTuicBean(t) }
        assertThrows(IllegalArgumentException::class.java) { a.toUniversalLink() }
        assertThrows(IllegalArgumentException::class.java) { t.toUniversalLink() }
    }

    @Test
    fun editorsValidateOnlyEnabledEchAndRejectConflictingSettings() {
        val anyEditor = Robolectric.buildActivity(AnyTLSSettingsActivity::class.java).get()
        val tuicEditor = Robolectric.buildActivity(TuicSettingsActivity::class.java).get()
        for (editor in listOf(anyEditor, tuicEditor)) {
            assertFalse(editor.shows("echConfig", mapOf("enableECH" to "false")))
            assertTrue(editor.shows("echConfig", mapOf("enableECH" to "true")))
        }
        val a = parseAnytls(anyTls).applyDefaultValues().apply { echConfig = "bad" }
        val t = parseTuic(tuic).applyDefaultValues().apply { echConfig = "bad" }
        assertNull(anyEditor.beanProblem(a))
        assertNull(tuicEditor.beanProblem(t))
        a.enableECH = true
        t.enableECH = true
        assertEquals(anyEditor.getString(R.string.ech_config_invalid), anyEditor.beanProblem(a))
        assertEquals(tuicEditor.getString(R.string.ech_config_invalid), tuicEditor.beanProblem(t))
        a.echConfig = ""
        t.echConfig = config
        assertNull(anyEditor.beanProblem(a))
        assertNull(tuicEditor.beanProblem(t))
        a.realityPubKey = "key"
        t.disableSNI = true
        assertEquals(anyEditor.getString(R.string.ech_extra_reality), anyEditor.beanProblem(a))
        assertEquals(tuicEditor.getString(R.string.ech_extra_sni), tuicEditor.beanProblem(t))
    }

    @Test
    fun clashHonorsEchAfterAllNodeSettingsAndReportsRefusedNodes() = runTest {
        val base = "server: proxy.example, port: 443, password: secret"
        val auto = "ech-opts: {enable: true}"
        val inline = "ech-opts: {enable: true, config: '$config'}"
        val uuid = "uuid: 00000000-0000-4000-8000-000000000001"
        val yaml = """
            proxies:
              - {type: anytls, $inline, $base}
              - {type: tuic, $auto, $base, $uuid, ip: 192.0.2.1}
              - {type: hysteria2, $inline, $base}
              - {type: vless, $auto, $base, $uuid, tls: true}
              - {type: anytls, $auto, $base, reality-opts: {public-key: key}}
              - {type: tuic, $auto, $base, $uuid, disable-sni: true}
              - {type: tuic, $auto, $base, token: old}
              - {type: hysteria2, $auto, $base}
              - {type: vless, $auto, $base, $uuid, tls: false}
              - {type: anytls, $base, ech-opts: {enable: true, config: bad}}
              - {type: trojan, $base, ech-opts: true}
              - {type: socks5, $base, $inline}
        """.trimIndent()
        val sink = Logs.sink
        val result = try {
            Logs.sink = {}
            RawUpdater.parseImport(yaml)!!
        } finally {
            Logs.sink = sink
        }
        assertEquals(listOf("anytls", "tuic", "tuic", "hysteria2", "vless", "anytls", "trojan", "socks5"), result.report.failed)
        assertEquals(4, result.proxies.size)
        assertEquals(config, (result.proxies[0] as AnyTLSBean).echConfig)
        val t = result.proxies[1] as TuicBean
        assertEquals(true, t.enableECH)
        assertEquals("", t.echConfig)
        assertEquals("proxy.example", t.sni)
        assertEquals(config, (result.proxies[2] as HysteriaBean).echConfig)
        assertEquals(true, (result.proxies[3] as StandardV2RayBean).enableECH)
    }
}
