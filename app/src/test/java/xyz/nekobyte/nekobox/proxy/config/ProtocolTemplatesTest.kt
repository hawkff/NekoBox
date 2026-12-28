package xyz.nekobyte.nekobox.proxy.config

import android.app.Application
import android.content.Intent
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.support.await
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.profile.ConfigEditActivity

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProtocolTemplatesTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Before
    fun prepare() = ConfigBuilderTestEnv.reset()

    @Test
    fun templatesUseOneProxyAndNameItsProtocol() {
        val editor = Robolectric.buildActivity(ConfigSettingActivity::class.java).get()
        val clients = mutableSetOf<String>()
        for (template in ProtocolTemplate.entries) {
            val bean = ConfigBean().applyDefaultValues().apply {
                type = template.kind
                config = template.json
            }
            assertNull(template.title, editor.beanProblem(bean))
            assertEquals(template.title, bean.clone().displayType())
            val json = JSONObject(template.json)
            if (template == ProtocolTemplate.XRAY_VLESS) {
                assertEquals(2, bean.type)
                assertEquals("vless", json.getString("protocol"))
                assertTrue(json.getJSONObject("settings").getString("address").endsWith(".invalid"))
            } else {
                assertEquals(1, bean.type)
                assertTrue(json.getString("server").endsWith(".invalid"))
                clients += json.getString("type")
            }
        }
        assertEquals(setOf("openvpn-client", "openconnect", "ikev2-client", "sstp-client", "trusttunnel", "masque-client", "masque"), clients)
    }

    @Test
    fun trustTunnelAllowsEmptyDefaultsAndChecksTheMergedOutbound() {
        val editor = Robolectric.buildActivity(ConfigSettingActivity::class.java).get()
        val bean = ConfigBean().applyDefaultValues().apply {
            type = 1
            val json = JSONObject(ProtocolTemplate.TRUSTTUNNEL.json).put("detour", "").put("bind_interface", "").put("protect_path", "").put("netns", "")
            json.getJSONObject("tls").put("certificate_path", "").put("client_certificate_path", "").put("client_key_path", "").put("ech", JSONObject().put("config_path", ""))
            config = json.toString()
            customOutboundJson = """{"server_port":8443,"tls":{"insecure":false}}"""
        }
        assertNull(editor.beanProblem(bean))
        for (patch in listOf(
            """{"detour":" "}""",
            """{"bind_interface":false}""",
            """{"inet4_bind_address":"192.0.2.1"}""",
            """{"network_type":["wifi"]}""",
            """{"tls":{"insecure":"false"}}""",
            """{"tls":{"enabled":"true"}}""",
            """{"tls":{"certificate_path":[]}}""",
            """{"type":"socks"}""",
        )) {
            bean.customOutboundJson = patch
            assertEquals(patch, app.getString(R.string.client_endpoint_invalid), editor.beanProblem(bean))
        }
    }

    @Test
    fun masqueAcceptsOnlyHttp3ConnectIpAndItsTypedDefaults() {
        val editor = Robolectric.buildActivity(ConfigSettingActivity::class.java).get()
        val bean = ConfigBean().applyDefaultValues().apply { type = 1 }
        val raw = JSONObject(ProtocolTemplate.MASQUE.json)
        raw.remove("version")
        raw.remove("protocol")
        bean.config = raw.toString()
        assertNull(editor.beanProblem(bean))
        bean.config = raw.put("version", 0).put("protocol", "").toString()
        assertNull(editor.beanProblem(bean))
        for ((key, value) in listOf("version" to "0", "version" to "3", "version" to 3.5, "version" to 2, "protocol" to false, "protocol" to "connect-udp", "protocol" to JSONObject.NULL)) {
            bean.config = JSONObject(ProtocolTemplate.MASQUE.json).put(key, value).toString()
            assertEquals("$key: $value", app.getString(R.string.client_endpoint_invalid), editor.beanProblem(bean))
        }
    }

    @Test
    fun pickerSetsTheKindAndOnlyAppearsForAnEmptyDraft() {
        val intent = Intent(app, ConfigSettingActivity::class.java).putExtra(ProfileEditorActivity.EXTRA_GROUP_ID, 1L)
        val controller = Robolectric.buildActivity(ConfigSettingActivity::class.java, intent).setup()
        val editor = controller.get()
        try {
            await("the custom configuration draft") { editor.ready }
            val picker = hasText(app.getString(R.string.protocol_template))
            assertEquals("0", editor.value("configKind"))
            compose.onNode(picker).performScrollTo().performClick()
            val example = hasText("Xray VLESS")
            compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog())).performScrollToNode(example)
            compose.onNode(example).performClick()
            val text = ProtocolTemplate.XRAY_VLESS.json
            assertEquals("2", editor.value("configKind"))
            assertEquals(text, editor.value(Key.SERVER_CONFIG))
            assertEquals(text, DataStore.profileCacheStore.getString(Key.SERVER_CONFIG))
            val request = shadowOf(editor).nextStartedActivityForResult.intent
            assertTrue(request.getBooleanExtra(ConfigEditActivity.EXTRA_NATIVE_XRAY, false))
            compose.onNode(picker).assertDoesNotExist()
            compose.onNode(hasText(app.getString(R.string.native_xray_summary))).assertExists()
            compose.onNode(hasTestTag("configKind")).performScrollTo().performClick()
            compose.onNode(hasText(app.resources.getStringArray(R.array.config_kinds)[1])).performClick()
            assertEquals("1", editor.value("configKind"))
            assertEquals(text, editor.value(Key.SERVER_CONFIG))
            compose.onNode(picker).assertDoesNotExist()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun formattingRejectsDuplicateKeysAndTrailingInputBeforeNormalization() {
        val text = ProtocolTemplate.XRAY_VLESS.json
        val formatted = ConfigEditActivity.formatDraft(text, nativeXray = true)
        assertEquals("vless", JSONObject(formatted).getString("protocol"))
        val duplicate = text.replaceFirst("{", """{"protocol":"secret-value",""")
        for (invalid in listOf(duplicate, "$text secret-value")) {
            val error = assertThrows(IllegalArgumentException::class.java) { ConfigEditActivity.formatDraft(invalid, nativeXray = true) }
            assertEquals(app.getString(R.string.native_xray_invalid), error.message)
        }
    }

    @Test
    fun theProfileAndJsonEditorsShowOnlyTheSanitizedMaskReason() {
        val text = ProtocolTemplate.XRAY_VLESS.json.replace("\"network\": \"tcp\"", """"network":"tcp","finalMask":{"tcp":[{"type":"private-value"}]}""")
        val error = assertThrows(IllegalArgumentException::class.java) { ConfigEditActivity.formatDraft(text, nativeXray = true) }
        val expected = app.getString(R.string.xray_mask_unsupported)
        assertEquals(expected, error.message)
        assertNull(error.cause)
        val bean = ConfigBean().applyDefaultValues().apply {
            type = 2
            config = text
        }
        assertEquals(expected, Robolectric.buildActivity(ConfigSettingActivity::class.java).get().beanProblem(bean))
    }

    @Test
    fun kindsRoundTripAndOnlyExplicitXrayUsesTheXrayValidator() {
        val editor = Robolectric.buildActivity(ConfigSettingActivity::class.java).get()
        val bean = ConfigBean().applyDefaultValues()
        val fields = editor.fields(bean)
        assertTrue(fields.single { it.key == Key.SERVER_CONFIG }.secret)
        val kind = fields.single { it.key == "configKind" }
        for (value in 0..2) {
            kind.write(bean, value.toString())
            assertEquals(value, bean.type)
            assertEquals(value.toString(), kind.read(bean.clone()))
        }
        bean.config = ProtocolTemplate.XRAY_VLESS.json
        assertNull(editor.beanProblem(bean))
        bean.config = """{"outbounds":[${bean.config}],"routing":{},"dns":{}}"""
        assertEquals(app.getString(R.string.native_xray_invalid), editor.beanProblem(bean))
        bean.type = 0
        assertNull(editor.beanProblem(bean))
        assertEquals("sing-box config", bean.displayType())
        bean.type = 1
        bean.config = """{"type":"socks"}"""
        assertNull(editor.beanProblem(bean))
        assertEquals("socks (sing-box)", bean.displayType())
        bean.config = """{"type":"openvpn-client"}"""
        assertEquals(app.getString(R.string.client_endpoint_invalid), editor.beanProblem(bean))
    }
}
