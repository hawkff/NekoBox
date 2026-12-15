package xyz.nekobyte.nekobox.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.dns.DnsFailure
import xyz.nekobyte.nekobox.dns.DnsHistory
import xyz.nekobyte.nekobox.dns.DnsHistoryCounts
import xyz.nekobyte.nekobox.dns.DnsHistoryEntry
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.ui.dns.DnsHistoryScreen
import xyz.nekobyte.nekobox.ui.dns.HistoryFilter
import xyz.nekobyte.nekobox.ui.dns.HistoryRequest
import xyz.nekobyte.nekobox.utils.Theme

@RunWith(AndroidJUnit4::class)
class DnsHistoryScreenDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun blockedQueriesOpenByAppAndErrorsShowTheirCause() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val blocked = DnsHistoryEntry(1, "ads.example", "A", 10001, true, "deny", "", "reader.app", "*.example", rowId = 1)
        val error = DnsHistoryEntry(2, "news.example", "AAAA", -1, false, "resolver_error", "", "", failure = DnsFailure(2, "primary", "timeout"), rowId = 2)
        val oldest = blocked.copy(domain = "old.example", rowId = 3)
        var state by mutableStateOf(DnsHistory.Snapshot(DnsHistoryCounts(3, 2), 24, listOf(error, blocked, oldest), emptyMap()))
        var closed = false
        fun waitFor(text: String) = compose.waitUntil(5_000) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                Theme.apply(activity, Theme.DARK_HIGH_CONTRAST)
                activity.setContent { NekoTheme { DnsHistoryScreen(state, HistoryRequest(HistoryFilter.BLOCKED)) { closed = true } } }
            }
            waitFor(blocked.domain)
            compose.onNodeWithText(error.domain).assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.dns_history_apps)).performClick()
            waitFor("reader.app · UID 10001")
            compose.onNodeWithText("reader.app · UID 10001").performClick()
            waitFor(blocked.domain)
            compose.onNodeWithText(blocked.domain).performClick()
            val rule = context.getString(R.string.dns_matched_rule, blocked.rule)
            compose.onNodeWithText(rule).assertExists()
            compose.runOnIdle {
                state = DnsHistory.Snapshot(DnsHistoryCounts(3, 2), 24, listOf(blocked.copy(domain = "new.example", rowId = 4), error, blocked), emptyMap())
            }
            waitFor("new.example")
            compose.onNodeWithText(rule).assertExists()
            compose.onNodeWithContentDescription(context.getString(androidx.appcompat.R.string.abc_action_bar_up_description)).performClick()
            compose.onNodeWithText(context.getString(R.string.dns_history_queries)).performClick()
            compose.onNodeWithText(context.getString(R.string.dns_history_errors)).performClick()
            waitFor(error.domain)
            compose.onNodeWithText(error.domain).performClick()
            compose.onNodeWithText(context.getString(R.string.dns_history_timeout)).assertExists()
            compose.onNode(isDialog()).performTouchInput { swipeRight(startX = width * 0.25f, endX = width * 0.9f) }
            compose.runOnIdle { assertTrue(closed) }
        }
    }
}
