package xyz.nekobyte.nekobox.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.fmt.RouteAnswer
import xyz.nekobyte.nekobox.fmt.RouteDecision
import xyz.nekobyte.nekobox.fmt.RouteVerdict
import xyz.nekobyte.nekobox.ui.compose.TwoTargetSwitchRow

/**
 * The Routing screen with a subscription's tab beside My rules, the tester's answer (the second of three rules catches
 * it, one is off), Global mode off and Split tunneling with three apps.
 */
class RoutingScreenshotTest : PaletteScreenshots("routing", "Routing") {
    @Composable
    override fun Content(padding: PaddingValues) {
        val context = LocalContext.current
        fun row(id: Long, name: String, summary: String, outbound: Long, enabled: Boolean = true) = RuleRow(RuleEntity(id = id, name = name, enabled = enabled, outbound = outbound), name, summary, RuleWords.outbound(context, outbound), RuleWords.outboundColor(context, outbound))
        val rows = listOf(
            row(1L, "Ads", "Ad sites", -2L),
            row(2L, "Russia", "Sites in Russia", -1L),
            row(3L, "Work", "Sites with “corp”", 0L, enabled = false),
        )
        val tested = Tested(
            RouteAnswer(listOf(null, RouteVerdict.Catches, null), RouteDecision.Rule(1)),
            RuleWords.outbound(context, -1L),
            RuleWords.outboundColor(context, -1L),
            context.getString(R.string.route_answer_rule, 2, "Russia"),
            null,
            listOf(null, context.getString(R.string.route_verdict_catches), null),
        )
        val ui = RoutingUi(listOf(RuleSet(0L, context.getString(R.string.route_rules_mine)), RuleSet(7L, "Provider")), 0L, 0L, rows, loaded = true, tested = tested)
        Column {
            RoutingTester(ui, "www.example.ru", null) {}
            RoutingRules(padding, ui, rememberLazyListState(), {}) {
                TrafficCard(false, {}) {
                    TwoTargetSwitchRow(
                        stringResource(R.string.split_tunneling),
                        pluralStringResource(R.plurals.split_tunneling_only, 3, 3),
                        painterResource(R.drawable.ic_apps),
                        true,
                        {},
                        {},
                        stringResource(R.string.split_tunneling_choose_apps),
                    )
                }
            }
        }
    }
}
