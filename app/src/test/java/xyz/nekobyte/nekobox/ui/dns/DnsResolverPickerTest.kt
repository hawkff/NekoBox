package xyz.nekobyte.nekobox.ui.dns

import android.app.Application
import android.content.ComponentName
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.fragment.app.FragmentActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsEndpoint
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.dns.dnsPresets
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.utils.Theme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DnsResolverPickerTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun clearingTheRelayRestoresOrdinaryDoh() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).declareComponentUnbindable(ComponentName(app, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        val presets = dnsPresets(app)
        DnsSettings.endpoint = presets.first().endpoint
        val plain = DnsEndpoint("https://target.example/dns-query", "192.0.2.1")
        DnsSettings.secondary = plain.copy(relay = "https://relay.example/proxy", relayBootstrap = "192.0.2.2")
        val controller = Robolectric.buildActivity(FragmentActivity::class.java)
        Theme.apply(controller.get())
        controller.setup()
        try {
            controller.get().setContent { NekoTheme { DnsSecondaryResolver(presets) } }
            compose.onNode(hasTestTag("dns_resolver_${DnsSettings.SECONDARY}")).performClick()
            compose.onNode(hasTestTag("dns_resolver_custom")).performClick()
            compose.onNode(hasTestTag("dns_resolver_relay")).performTextReplacement("")
            compose.onNode(hasTestTag("dns_resolver_relay_bootstrap")).assertDoesNotExist()
            compose.onNode(hasText(app.getString(android.R.string.ok)) and hasClickAction()).performClick()
            assertEquals(plain, DnsSettings.secondary)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun secondaryIsOptionalEncryptedAndIndependentOfPrimaryAndProfile() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).declareComponentUnbindable(ComponentName(app, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        val presets = dnsPresets(app)
        val primary = presets.first().endpoint
        DnsSettings.endpoint = primary
        val mode = DnsSettings.mode
        val direct = DataStore.directDns
        val remote = DataStore.remoteDns
        val controller = Robolectric.buildActivity(FragmentActivity::class.java)
        Theme.apply(controller.get())
        controller.setup()
        try {
            controller.get().setContent { NekoTheme { DnsSecondaryResolver(presets) } }
            val row = hasTestTag("dns_resolver_${DnsSettings.SECONDARY}")
            val off = hasText(app.getString(R.string.off), substring = true)
            compose.onNode(row).assert(off).performClick()
            compose.onNode(hasTestTag("dns_resolver_custom")).performClick()
            val ok = hasText(app.getString(android.R.string.ok)) and hasClickAction()
            val address = hasTestTag("dns_resolver_address")
            compose.onNode(address).performTextReplacement(primary.url)
            compose.onNode(hasTestTag("dns_resolver_bootstrap")).performTextReplacement(primary.bootstrap)
            compose.onNode(ok).assertIsNotEnabled()
            compose.onNode(address).performTextReplacement("udp://192.0.2.1")
            compose.onNode(hasTestTag("dns_resolver_bootstrap")).performTextReplacement("192.0.2.1")
            compose.onNode(ok).assertIsNotEnabled()
            assertNull(DnsSettings.secondary)
            val endpoint = DnsEndpoint("tls://backup.test:8853", "192.0.2.1")
            compose.onNode(address).performTextReplacement(endpoint.url)
            compose.onNode(ok).performClick()
            assertEquals(endpoint, DnsSettings.secondary)
            compose.onNode(row).assert(hasText("backup.test:8853", substring = true)).performClick()
            val choice = presets.last()
            compose.onNode(hasTestTag("dns_resolver_search")).performTextReplacement(choice.endpoint.url)
            compose.onNode(hasText(choice.name) and hasClickAction()).performClick()
            compose.onNode(hasText(choice.endpoint.url, substring = true)).assertExists()
            assertEquals(endpoint, DnsSettings.secondary)
            compose.onNode(hasText(app.getString(R.string.dns_screen_use)) and hasClickAction()).performClick()
            assertEquals(choice.endpoint, DnsSettings.secondary)
            val authority = choice.endpoint.url.substringAfter("://").substringBefore('/')
            compose.onNode(row).assert(hasText(authority, substring = true)).performClick()
            compose.onNode(hasTestTag("dns_secondary_disable")).performClick()
            compose.onNode(row).assert(off)
            assertNull(DnsSettings.secondary)
            assertEquals(primary, DnsSettings.endpoint)
            assertEquals(mode, DnsSettings.mode)
            assertEquals(direct, DataStore.directDns)
            assertEquals(remote, DataStore.remoteDns)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
