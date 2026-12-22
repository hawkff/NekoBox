package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.NetworkAutomation
import xyz.nekobyte.nekobox.bg.NetworkAutomation.Action
import xyz.nekobyte.nekobox.bg.NetworkAutomation.Kind
import xyz.nekobyte.nekobox.bg.NetworkAutomation.Rule
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.NekoDialog
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.ui.compose.SwipeAway
import xyz.nekobyte.nekobox.ui.compose.TextDialog

/**
 * Network rules: connect, switch profile or disconnect when the network changes. Add builds a rule from a chain of
 * small choices (network, Wi-Fi name, action, profile); a row's delete button or a swipe toward the start removes it.
 * The list follows the stored rules, also when a restore or another screen changes them.
 */
class NetworkAutomationActivity : ThemedActivity() {

    /** A step of building a rule: the network, the Wi-Fi name for a named one, then what the rule does. */
    private sealed interface Ask {
        data object Network : Ask
        data object Name : Ask
        class Effect(val kind: Kind, val ssid: String) : Ask
    }

    private var asking by mutableStateOf<Ask?>(null)

    // The rule under construction while the profile picker is open; kept across a recreation.
    private var draft: Rule? = null

    // A refusal or a pause, explained under the rules until automation works again; read whenever the screen shows.
    private var status by mutableIntStateOf(R.string.network_automation_summary)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        draft = savedInstanceState?.getString(DRAFT)?.let { Rule.fromJson(JSONObject(it)) }
        setContent {
            NekoTheme {
                NekoScaffold(
                    stringResource(R.string.network_automation),
                    {},
                    0.dp,
                    onUp = ::finish,
                    upIcon = R.drawable.ic_close,
                    upDescription = stringResource(R.string.close),
                    liveGlass = false,
                    actions = { glass -> BarButton(R.drawable.ic_note_add, stringResource(R.string.network_rule_add), { asking = Ask.Network }, glass = glass) },
                ) { padding ->
                    val stored by remember { DataStore.configurationStore.flow(Key.NETWORK_AUTOMATION_RULES, NetworkAutomation::rules) }.collectAsState(NetworkAutomation.rules())
                    // The rules as this composition shows them, which a removal checks against.
                    val rules = stored
                    val keys = remember(rules) { ruleKeys(rules) }
                    LazyColumn(Modifier.fillMaxSize().testTag(NETWORK_RULES), contentPadding = padding) {
                        item("explanation") {
                            val explanation = stringResource(R.string.network_automation_explanation)
                            Text(
                                if (status == R.string.network_automation_summary) explanation else explanation + "\n\n" + stringResource(status),
                                Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 4.dp),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        itemsIndexed(rules, { index, _ -> keys[index] }) { index, rule ->
                            SwipeAway(true, { remove(rules, index) }, Modifier.animateItem()) { RuleRow(rule) { remove(rules, index) } }
                        }
                    }
                    asking?.let { Asking(it) }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        status = NetworkAutomation.status()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        draft?.let { outState.putString(DRAFT, it.toJson().toString()) }
    }

    @Composable
    private fun RuleRow(rule: Rule, onDelete: () -> Unit) {
        val title = if (rule.kind == Kind.SSID) stringResource(R.string.network_rule_wifi_named, rule.ssid) else kindLabel(rule.kind)
        val summary = when {
            rule.action == Action.DISCONNECT -> stringResource(R.string.network_rule_disconnect)

            rule.profileId <= 0L -> stringResource(R.string.network_rule_connect_current)

            else -> {
                val missing = stringResource(R.string.error_title)
                val name by produceState<String?>(null, rule.profileId) {
                    value = withContext(Dispatchers.IO) { ProfileManager.getProfile(rule.profileId)?.displayName() } ?: missing
                }
                stringResource(R.string.network_rule_connect_named, name ?: "…")
            }
        }
        Row(
            // One item for TalkBack, the delete button apart.
            Modifier.fillMaxWidth().heightIn(min = 64.dp).background(MaterialTheme.colorScheme.surface).semantics(mergeDescendants = true) {}.padding(start = 16.dp, end = 4.dp).testTag(NETWORK_RULE),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(summary, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            IconButton(onDelete) { Icon(painterResource(R.drawable.ic_delete), stringResource(R.string.delete)) }
        }
    }

    // Rule creation is a chain of small choices: network, optional SSID, action, optional profile.
    @Composable
    private fun Asking(ask: Ask) {
        val close = { asking = null }
        when (ask) {
            Ask.Network -> Choices(stringResource(R.string.network_rule_network), listOf(Kind.MOBILE, Kind.WIFI, Kind.SSID, Kind.ETHERNET).map { kind -> kindLabel(kind) to { asking = if (kind == Kind.SSID) Ask.Name else Ask.Effect(kind, "") } }, close)

            Ask.Name -> TextDialog(stringResource(R.string.network_rule_ssid), null, "", close, helper = stringResource(R.string.network_rule_ssid_hint), valid = { it.isNotBlank() }) {
                asking = Ask.Effect(Kind.SSID, it.trim())
            }

            is Ask.Effect -> Choices(
                stringResource(R.string.network_rule_action),
                listOf(
                    stringResource(R.string.network_rule_connect_current) to { add(Rule(ask.kind, ask.ssid, Action.CONNECT)) },
                    stringResource(R.string.network_rule_connect_profile) to {
                        draft = Rule(ask.kind, ask.ssid, Action.CONNECT)
                        selectProfile.launch(Intent(this, ProfileSelectActivity::class.java))
                    },
                    stringResource(R.string.network_rule_disconnect) to { add(Rule(ask.kind, ask.ssid, Action.DISCONNECT)) },
                ),
                close,
            )
        }
    }

    // A dialog of choices, one row each; a tap closes it and runs the choice.
    @Composable
    private fun Choices(title: String, choices: List<Pair<String, () -> Unit>>, close: () -> Unit) {
        NekoDialog(close, title, { DialogButton(stringResource(android.R.string.cancel), onClick = close) }) {
            // Scrolls in a short window, as a ChoiceDialog does, so every choice stays in reach.
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for ((label, choose) in choices) {
                    Text(
                        label,
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable {
                            close()
                            choose()
                        }.padding(horizontal = 24.dp, vertical = 12.dp),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
        }
    }

    private val selectProfile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val rule = draft ?: return@registerForActivityResult
        draft = null
        val profileId = result.data?.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0L) ?: 0L
        if (result.resultCode == RESULT_OK && profileId > 0L) add(rule.copy(profileId = profileId))
    }

    private val requestLocation = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.ACCESS_FINE_LOCATION] != true) snackbar(R.string.network_rule_ssid_permission).show()
    }

    private fun add(rule: Rule) {
        // Added to the rules as stored now, not as last shown.
        update { it + rule }
        if (rule.kind == Kind.SSID && !NetworkAutomation.hasLocationPermission(this)) {
            // Android 12 and later ignore a fine location request that does not also carry coarse.
            requestLocation.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
        }
    }

    // Removes the rule at [index] of the rules [shown], only while the stored rules are still those: a second tap on a
    // row already going away, or a change made elsewhere since, removes nothing (the list shows the stored rules again).
    private fun remove(shown: List<Rule>, index: Int) = update { rules ->
        rules.takeIf { it == shown && index in it.indices }?.toMutableList()?.apply { removeAt(index) }
    }

    // Read, changed and written in one transaction, off the main thread; a rule picked as the screen closes is still
    // saved. A write that failed says so; the list keeps showing the rules as stored.
    private fun update(change: (List<Rule>) -> List<Rule>?) {
        val context = applicationContext
        runOnDefaultDispatcher {
            if (NetworkAutomation.editRules(context, change) != NetworkAutomation.Edit.FAILED) return@runOnDefaultDispatcher
            onMainDispatcher {
                if (!isFinishing && !isDestroyed) snackbar(R.string.network_rule_not_saved).show() else Toast.makeText(context, R.string.network_rule_not_saved, Toast.LENGTH_LONG).show()
            }
        }
    }

    @Composable
    private fun kindLabel(kind: Kind) = stringResource(
        when (kind) {
            Kind.MOBILE -> R.string.network_rule_mobile
            Kind.WIFI -> R.string.network_rule_wifi
            Kind.SSID -> R.string.network_rule_ssid
            Kind.ETHERNET -> R.string.network_rule_ethernet
        },
    )

    companion object {
        /** Test tags of the list and of a rule's row. */
        const val NETWORK_RULES = "network_rules"
        const val NETWORK_RULE = "network_rule"

        private const val DRAFT = "draft"
    }
}

/**
 * What names each of [rules] in the list, which holds no ids: its content and how many equal ones came by then, so
 * removing one leaves the others their names, also where the same rule is listed twice.
 */
internal fun ruleKeys(rules: List<Rule>): List<String> {
    val seen = HashMap<Rule, Int>()
    return rules.map { rule ->
        val nth = (seen[rule] ?: 0) + 1
        seen[rule] = nth
        "$nth:$rule"
    }
}
