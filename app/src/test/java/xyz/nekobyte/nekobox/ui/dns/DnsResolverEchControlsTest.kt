package xyz.nekobyte.nekobox.ui.dns

import android.app.Application
import android.content.ComponentName
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.fragment.app.FragmentActivity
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
import xyz.nekobyte.nekobox.dns.DnsEchRole
import xyz.nekobyte.nekobox.dns.DnsEndpoint
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.utils.Theme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DnsResolverEchControlsTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun obliviousRelayCannotUseTheTargetsEchConfig() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).declareComponentUnbindable(ComponentName(app, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        DnsSettings.endpoint = DnsEndpoint("https://target.example", "192.0.2.1", "https://relay.example/proxy", "192.0.2.2")
        val controller = Robolectric.buildActivity(FragmentActivity::class.java)
        Theme.apply(controller.get())
        controller.setup()
        try {
            controller.get().setContent { NekoTheme { DnsResolverEchControls() } }
            compose.onNode(hasTestTag("dns_ech")).performClick()
            compose.onNode(hasTestTag("dns_ech_${DnsSettings.ENDPOINT}")).assertIsNotEnabled()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun requiresProtectedFallbackAndExplicitBootstrapAndAllowsDisablingStaleEch() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).declareComponentUnbindable(ComponentName(app, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        DnsSettings.endpoint = DnsEndpoint("https://resolver.example", "192.0.2.1")
        DnsSettings.secondary = DnsEndpoint("tls://backup.example", "192.0.2.2")
        val controller = Robolectric.buildActivity(FragmentActivity::class.java)
        Theme.apply(controller.get())
        controller.setup()
        try {
            controller.get().setContent { NekoTheme { DnsResolverEchControls() } }
            compose.onNode(hasTestTag("dns_ech")).performClick()
            compose.onNode(hasTestTag("dns_ech_${DnsSettings.ENDPOINT}")).performScrollTo().performClick()
            compose.onNode(hasText(app.getString(R.string.dns_ech_fallback))).assertExists()
            val save = hasText(app.getString(R.string.dns_filter_save)) and hasClickAction()
            compose.onNode(save).assertIsNotEnabled()
            compose.onNode(hasText(app.getString(android.R.string.cancel)) and hasClickAction()).performClick()
            val remote = DnsEchRole.REMOTE
            val row = hasTestTag("dns_ech_${remote.resolverKey}")
            compose.onNode(row).performScrollTo().performClick()
            val input = hasTestTag("dns_ech_config")
            compose.onNode(input).performTextReplacement("AEb+DQBCAAAgACAHo3y8FCCTyLdV3BsQ6Gy0JjdK0WqoU+0L38CyuG0cfAAMAAEAAQABAAIAAQADAAtleGFtcGxlLmNvbQAA")
            compose.onNode(save).assertIsNotEnabled()
            compose.onNode(hasTestTag("dns_ech_bootstrap")).performTextReplacement("192.0.2.3")
            compose.onNode(save).assertIsEnabled().performClick()
            compose.waitUntil(10_000) { DataStore.configurationStore.getString(remote.key) != null }
            DataStore.remoteDns = "udp://192.0.2.4"
            val warning = app.getString(R.string.dns_ech_rebind, app.getString(remote.title))
            compose.waitUntil(10_000) { compose.onAllNodes(row and hasText(warning)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(row).performScrollTo().performClick()
            compose.onNode(input).assertDoesNotExist()
            compose.onNode(hasText(app.getString(R.string.dns_ech_disable)) and hasClickAction()).performScrollTo().performClick()
            compose.waitUntil(10_000) { DataStore.configurationStore.getString(remote.key) == null }
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
