package xyz.nekobyte.nekobox.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.junit.Test
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.utils.Theme

/**
 * The Tailcat screen with a profile without a problem, one with the service's reason, one with no apps and no key; and
 * with none. The keys are fictional.
 */
class TailcatScreenshotTest : PaletteScreenshots("tailcat", "Tailcat", actions = { glass -> BarButton(R.drawable.ic_add, "Add", {}, glass = glass) }) {
    @Composable
    override fun Content(padding: PaddingValues) = Screen(padding, CARDS)

    @Composable
    private fun Screen(padding: PaddingValues, cards: List<TailcatCard>) = TailcatScreen(padding, cards, vpnOn = true, mapOf(2L to stringResource(R.string.tailcat_key_busy))) {}

    @Test
    fun noProfiles() = shoot("empty", Theme.DARK_HIGH_CONTRAST) { Screen(it, emptyList()) }

    private companion object {
        val CARDS = listOf(
            TailcatCard(1L, 1L, "", "Mac", listOf("com.termux"), "nodekey:" + "2".repeat(64), exitNode = true),
            TailcatCard(2L, 1L, "", "Workstation", listOf("com.termux", "com.example.ssh"), "nodekey:" + "3".repeat(64), exitNode = false),
            TailcatCard(3L, 1L, "", "Laptop", emptyList(), "", exitNode = false),
        )
    }
}
