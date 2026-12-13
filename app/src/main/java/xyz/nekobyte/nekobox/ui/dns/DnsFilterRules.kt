package xyz.nekobyte.nekobox.ui.dns

import android.icu.text.IDNA
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import libcore.Libcore
import org.json.JSONObject
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.dns.DnsSource
import xyz.nekobyte.nekobox.fmt.parseHostsDomain
import xyz.nekobyte.nekobox.ui.compose.ChoiceDialog
import xyz.nekobyte.nekobox.ui.compose.ChoiceRow
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.EditorField
import xyz.nekobyte.nekobox.ui.compose.EditorNote
import xyz.nekobyte.nekobox.ui.compose.NekoDialog
import xyz.nekobyte.nekobox.ui.compose.SettingRow
import xyz.nekobyte.nekobox.utils.PackageCache

internal fun dnsFilterDomain(value: String): String? {
    val name = value.trim()
    if (name.any { it.isISOControl() || it.isWhitespace() }) return null
    if (name.all { it.code < 128 } && !name.contains("xn--", ignoreCase = true)) return parseHostsDomain(name)
    // Match the native resolver's nontransitional handling of Unicode and existing ACE labels.
    val idna = IDNA.getUTS46Instance(IDNA.NONTRANSITIONAL_TO_ASCII or IDNA.CHECK_BIDI or IDNA.CHECK_CONTEXTJ)
    val info = IDNA.Info()
    val ascii = idna.nameToASCII(name, StringBuilder(), info)
    return if (info.hasErrors()) null else parseHostsDomain(ascii.toString())
}

internal data class DnsFilterRules(val names: Set<String>, val invalidLine: Int? = null) {
    fun conflict(other: DnsFilterRules) = names.firstOrNull { it in other.names }
}

internal fun parseDnsFilterRules(text: String): DnsFilterRules {
    val names = linkedSetOf<String>()
    text.lineSequence().forEachIndexed { index, raw ->
        val rule = raw.trim()
        if (rule.isEmpty()) return@forEachIndexed
        val wildcard = rule.startsWith("*.")
        val name = rule.removePrefix("*.")
        val domain = dnsFilterDomain(name)
        if (domain == null || name != name.trim()) return DnsFilterRules(emptySet(), index + 1)
        names += if (wildcard) "*.$domain" else domain
    }
    return DnsFilterRules(names)
}

@Composable
internal fun dnsSourceName(source: String) = stringResource(
    when (source) {
        "builtin" -> R.string.dns_filter_builtin
        "allow" -> R.string.dns_filter_allow
        "deny" -> R.string.dns_filter_deny
        "app" -> R.string.dns_filter_exempt
        "app_allow" -> R.string.dns_app_allow
        "app_deny" -> R.string.dns_app_deny
        "reserved" -> R.string.dns_reserved
        else -> R.string.dns_filter_policy
    },
)

private class Decision(val blocked: Boolean, val source: String, val rule: String, val rewritten: Boolean)
private val recordTypes = listOf("A", "AAAA", "HTTPS", "SVCB", "CNAME", "TXT", "MX", "SRV", "NS", "PTR", "ANY")

@Composable
internal fun DnsFilterCheck(sources: List<DnsSource>, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    val domain = remember(input) { dnsFilterDomain(input) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Decision?>(null) }
    var type by remember { mutableStateOf("A") }
    var owner by remember { mutableStateOf<String?>(null) }
    var pickingType by remember { mutableStateOf(false) }
    var pickingApp by remember { mutableStateOf(false) }
    if (pickingType) {
        ChoiceDialog(stringResource(R.string.dns_record_type), recordTypes.map { ChoiceRow(it) }, recordTypes.indexOf(type), { pickingType = false }) {
            type = recordTypes[it]
            result = null
            failed = false
        }
    }
    if (pickingApp) {
        DnsAppPicker(runCatching { DnsSettings.appRules() }.getOrDefault(emptyMap()), { pickingApp = false }, preview = true) {
            owner = it
            result = null
            failed = false
            pickingApp = false
        }
    }
    NekoDialog(dismiss, stringResource(R.string.dns_filter_check), {
        DialogButton(stringResource(R.string.close), onClick = dismiss)
        DialogButton(stringResource(R.string.connection_check_start), !busy && domain != null) {
            if (domain == null || busy) return@DialogButton
            busy = true
            failed = false
            result = null
            scope.launch {
                try {
                    result = withContext(Dispatchers.IO) {
                        val policy = DnsSettings.policyJson()
                        check(policy.isNotEmpty())
                        val uid = owner?.let { checkNotNull(PackageCache[it]) } ?: -1
                        val answer = JSONObject(Libcore.inspectDnsFilter(policy, domain, uid, type))
                        Decision(answer.getBoolean("blocked"), answer.optString("source"), answer.optString("rule"), answer.optBoolean("rewritten"))
                    }
                } catch (_: Exception) {
                    ensureActive()
                    failed = true
                } finally {
                    busy = false
                }
            }
        }
    }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
            EditorNote(stringResource(R.string.dns_filter_check_scope))
            EditorField(
                input,
                {
                    input = it
                    result = null
                    failed = false
                },
                stringResource(R.string.dns_filter_domain),
                keyboardType = KeyboardType.Uri,
                enabled = !busy,
                placeholder = "example.org",
                error = if (input.isNotBlank() && domain == null) stringResource(R.string.dns_filter_invalid_domain) else null,
            )
            SettingRow(stringResource(R.string.dns_record_type), type, null, { pickingType = true }, enabled = !busy)
            SettingRow(stringResource(R.string.dns_check_app), owner ?: stringResource(R.string.dns_global), null, { pickingApp = true }, enabled = !busy)
            val decision = result
            val status = when {
                busy -> stringResource(R.string.check_running)

                failed -> stringResource(R.string.dns_filter_check_failure)

                decision != null -> {
                    val source = sources.firstOrNull { it.id == decision.source }?.name ?: dnsSourceName(decision.source)
                    val summary = stringResource(
                        when {
                            decision.rewritten -> R.string.dns_filter_rewritten
                            decision.blocked -> R.string.dns_filter_blocked
                            decision.source == "resolver_error" -> R.string.dns_filter_rewrite_failed
                            else -> R.string.dns_filter_not_blocked
                        },
                        source,
                    )
                    if (decision.rule.isEmpty()) summary else "$summary\n${stringResource(R.string.dns_matched_rule, decision.rule)}"
                }

                else -> null
            }
            if (status != null) {
                Text(
                    status,
                    Modifier.padding(top = 16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleMedium,
                )
            }
        }
    }
}
