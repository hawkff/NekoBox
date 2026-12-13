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
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.EditorField
import xyz.nekobyte.nekobox.ui.compose.EditorNote
import xyz.nekobyte.nekobox.ui.compose.NekoDialog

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
internal fun DnsFilterRuleEditor(allow: String, deny: String, dismiss: () -> Unit) {
    var allowed by remember { mutableStateOf(allow) }
    var blocked by remember { mutableStateOf(deny) }
    val allowRules = remember(allowed) { parseDnsFilterRules(allowed) }
    val denyRules = remember(blocked) { parseDnsFilterRules(blocked) }
    val conflict = allowRules.conflict(denyRules)
    val valid = allowRules.invalidLine == null && denyRules.invalidLine == null && conflict == null
    NekoDialog(dismiss, stringResource(R.string.dns_filter_rules), {
        DialogButton(stringResource(android.R.string.cancel), onClick = dismiss)
        DialogButton(stringResource(R.string.dns_filter_save), valid && (allow != allowed || deny != blocked)) {
            if (allow != allowed) DnsSettings.allow = allowRules.names.joinToString("\n")
            if (deny != blocked) DnsSettings.deny = denyRules.names.joinToString("\n")
            DnsSettings.changed()
            dismiss()
        }
    }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
            EditorNote(stringResource(R.string.dns_filter_rule_hint))
            EditorField(
                allowed,
                { allowed = it },
                stringResource(R.string.dns_filter_allow),
                lines = 3,
                error = allowRules.invalidLine?.let { stringResource(R.string.dns_filter_invalid_line, it) },
            )
            EditorField(
                blocked,
                { blocked = it },
                stringResource(R.string.dns_filter_deny),
                lines = 3,
                error = denyRules.invalidLine?.let { stringResource(R.string.dns_filter_invalid_line, it) }
                    ?: conflict?.let { stringResource(R.string.dns_filter_conflict, it) },
            )
        }
    }
}

@Composable
internal fun dnsSourceName(source: String) = stringResource(
    when (source) {
        "builtin" -> R.string.dns_filter_builtin
        "allow" -> R.string.dns_filter_allow
        "deny" -> R.string.dns_filter_deny
        "app" -> R.string.dns_filter_exempt
        else -> R.string.dns_filter_policy
    },
)

private data class Decision(val blocked: Boolean, val source: String)

@Composable
internal fun DnsFilterCheck(sources: List<DnsSource>, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    val domain = remember(input) { dnsFilterDomain(input) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Decision?>(null) }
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
                        val answer = JSONObject(Libcore.checkDnsFilter(policy, domain, -1))
                        Decision(answer.getBoolean("blocked"), answer.optString("source"))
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
            val decision = result
            val status = when {
                busy -> stringResource(R.string.check_running)

                failed -> stringResource(R.string.dns_filter_check_failure)

                decision != null -> {
                    val source = sources.firstOrNull { it.id == decision.source }?.name ?: dnsSourceName(decision.source)
                    stringResource(if (decision.blocked) R.string.dns_filter_blocked else R.string.dns_filter_not_blocked, source)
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
