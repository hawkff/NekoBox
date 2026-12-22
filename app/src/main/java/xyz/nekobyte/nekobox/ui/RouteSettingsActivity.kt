package xyz.nekobyte.nekobox.ui

import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.os.BundleCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.RoutingProfiles
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.RouteVerdict
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatConfig
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatIngest
import xyz.nekobyte.nekobox.fmt.validateDnsRouting
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.EditorChips
import xyz.nekobyte.nekobox.ui.compose.EditorField
import xyz.nekobyte.nekobox.ui.compose.EditorForm
import xyz.nekobyte.nekobox.ui.compose.EditorNote
import xyz.nekobyte.nekobox.ui.compose.EditorRow
import xyz.nekobyte.nekobox.ui.compose.EditorSection
import xyz.nekobyte.nekobox.ui.compose.MoreOptions
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.ui.profile.ConfigEditActivity
import xyz.nekobyte.nekobox.ui.profile.TextMateSetup
import xyz.nekobyte.nekobox.utils.PackageCache
import xyz.nekobyte.nekobox.utils.listByLineOrComma
import java.util.Locale

/**
 * Makes or changes a route rule in the house editor form. The form edits a draft, which survives the screen being
 * recreated; nothing is stored until Save, and leaving with changes asks first. With [EXTRA_READ_ONLY] a rule shows in
 * full to read, a subscription's or one of a set not in use: nothing on the form changes it and there is no Save.
 */
class RouteSettingsActivity : ThemedActivity() {

    private lateinit var original: RuleEntity
    private var draft by mutableStateOf<RuleEntity?>(null)

    // What the form shows besides the draft, made off the main thread after each edit.
    private var sentence by mutableStateOf<AnnotatedString?>(null)
    private var tailcatNote by mutableStateOf<Pair<String, Boolean>?>(null)
    private var profileName by mutableStateOf<String?>(null)
    private var appsSummary by mutableStateOf("")
    private var more by mutableStateOf(false)
    private var probe by mutableStateOf("")
    private var tryResult by mutableStateOf<String?>(null)

    private var describing: Job? = null
    private var trying: Job? = null
    private val reading by lazy { intent.getBooleanExtra(EXTRA_READ_ONLY, false) }

    // Edits the draft, then the sentence, the note and the try field follow it.
    private fun edit(change: RuleEntity.() -> RuleEntity) {
        draft = draft?.change() ?: return
        changed()
    }

    private val pickProfile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = result.data?.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0L) ?: 0L
        if (result.resultCode == RESULT_OK && id > 0L) draft = draft?.copy(outbound = id)
        showOutbound()
        changed()
    }

    // False when the screen was rebuilt in a new process: the settings store lost what it gave the app list or the JSON
    // editor. What they return then counts only if the person chose it there, which writes it into the store anew.
    private var storeSeeded = true

    private fun returned(key: String) = storeSeeded || DataStore.profileCacheStore.getString(key) != null

    // The app list reads and writes its choice in the settings store.
    private val pickApps = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (!returned(Key.ROUTE_PACKAGES)) return@registerForActivityResult
        draft = draft?.copy(packages = DataStore.routePackages.split('\n').filter { it.isNotBlank() }.toSet())
        showApps()
        changed()
    }

    private val editJson = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (!returned(Key.SERVER_CONFIG)) return@registerForActivityResult
        draft = draft?.copy(config = DataStore.serverConfig)
        changed()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val editingId = intent.getLongExtra(EXTRA_ROUTE_ID, 0L)
        if (!reading) TextMateSetup.preload(this)
        val title = when {
            reading -> R.string.route_editor_view
            editingId == 0L -> R.string.route_editor_new
            else -> R.string.route_editor_edit
        }
        onBackPressedDispatcher.addCallback(this) {
            if (!reading && draft != null && draft != original) askToSave() else finish()
        }
        setContent {
            NekoTheme {
                EditorForm(
                    stringResource(title),
                    onBackPressedDispatcher::onBackPressed,
                    // Closing an editor drops its changes; a rule shown to read just goes back.
                    if (reading) R.drawable.ic_arrow_back else R.drawable.ic_close,
                    stringResource(if (reading) androidx.appcompat.R.string.abc_action_bar_up_description else R.string.close),
                    sentence,
                    actions = { glass ->
                        // A rule shown to read has nothing to save or delete; one not saved yet has nothing to delete.
                        if (!reading && draft != null) {
                            if (editingId != 0L) BarButton(R.drawable.ic_delete, stringResource(R.string.delete), ::confirmDelete, glass = glass)
                            BarButton(R.drawable.ic_check, stringResource(R.string.route_editor_save), { save() }, glass = glass)
                        }
                    },
                ) { draft?.let { Form(it) } }
            }
        }

        val savedDraft = savedInstanceState?.let { BundleCompat.getParcelable(it, DRAFT, RuleEntity::class.java) }
        val savedOriginal = savedInstanceState?.let { BundleCompat.getParcelable(it, ORIGINAL, RuleEntity::class.java) }
        probe = savedInstanceState?.getString(PROBE).orEmpty()
        if (savedDraft != null && savedOriginal != null) {
            storeSeeded = savedInstanceState.getString(DRAFT_STORE) == DataStore.profileCacheStoreId
            start(stored = savedOriginal, edited = savedDraft)
            // Open or folded, the section stays as the person left it.
            if (savedInstanceState?.containsKey(MORE) == true) more = savedInstanceState.getBoolean(MORE)
            return
        }
        lifecycleScope.launch {
            val rule = withContext(Dispatchers.IO) {
                when {
                    intent.hasExtra(EXTRA_RULE_SET) -> setRule()

                    // Only a rule that exists is shown to read: without one, nothing opens.
                    editingId == 0L -> if (reading) null else newRule()

                    else -> ProfileDatabase.rulesDao.getById(editingId)
                }
            }
            if (rule == null) finish() else start(stored = rule, edited = rule.copy())
        }
    }

    /**
     * A rule of a set not in use, which comes by its place there and its hash: a subscription's can be megabytes, more than
     * an Intent carries. The set may have updated since the list showed it, so the rule is the one tapped wherever it moved,
     * or none.
     */
    private fun setRule(): RuleEntity? {
        val rules = RoutingProfiles.storedRules(intent.getLongExtra(EXTRA_RULE_SET, 0L))
        val hash = intent.getIntExtra(EXTRA_RULE_HASH, 0)
        return rules.getOrNull(intent.getIntExtra(EXTRA_RULE_INDEX, -1))?.takeIf { it.hashCode() == hash } ?: rules.firstOrNull { it.hashCode() == hash }
    }

    // A rule made from the connections list starts with the app, site or address it came from; one from a Tailcat
    // profile's editor sends all of that profile's apps' traffic through it.
    private fun newRule() = RuleEntity(enabled = true).apply {
        intent.getLongExtra(EXTRA_TAILCAT_EXIT, 0L).takeIf { it > 0L }?.let(ProfileManager::getProfile)?.let { profile ->
            outbound = profile.id
            packages = (profile.requireBean() as? TailcatBean)?.apps.orEmpty().toSet()
            name = getString(R.string.route_for, profile.displayName())
        }
        intent.getStringExtra(EXTRA_PACKAGE_NAME)?.takeIf { it.isNotBlank() }?.let {
            PackageCache.awaitLoadSync()
            packages = setOf(it)
            name = getString(R.string.route_for, PackageCache.loadLabel(it))
        }
        intent.getStringExtra(EXTRA_DOMAIN)?.takeIf { it.isNotBlank() }?.let {
            domains = it
            name = getString(R.string.route_for, it)
        }
        intent.getStringExtra(EXTRA_IP)?.takeIf { it.isNotBlank() }?.let {
            ip = it
            name = getString(R.string.route_for, it)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(PROBE, probe)
        // A rule shown to read loads again from where it is kept, as it may be too large for the saved state.
        val draft = draft
        if (draft == null || reading) return
        outState.putParcelable(DRAFT, draft)
        outState.putParcelable(ORIGINAL, original)
        // Until this screen fills the store again, it stays one a new process emptied.
        if (storeSeeded) outState.putString(DRAFT_STORE, DataStore.profileCacheStoreId)
        outState.putBoolean(MORE, more)
    }

    private fun start(stored: RuleEntity, edited: RuleEntity) {
        original = stored
        draft = edited
        // What few rules need stays folded unless the rule uses it.
        more = edited.ruleset.isNotBlank() || edited.network.isNotBlank() || edited.port.isNotBlank() || edited.protocol.isNotBlank() ||
            edited.source.isNotBlank() || edited.sourcePort.isNotBlank() || edited.dnsThroughOutbound || edited.dnsServer.isNotBlank() || edited.config.isNotBlank()
        showOutbound()
        showApps()
        changed()
    }

    // The form: what the rule catches (sites, addresses and apps), where it sends that, an optional name, the rarely
    // needed rest folded, and a field that tests this rule alone.
    @Composable
    private fun Form(rule: RuleEntity) {
        EditorNote(stringResource(R.string.route_editor_order), Modifier.padding(top = 4.dp))

        EditorSection(stringResource(R.string.route_editor_sites_and_apps))
        EditorNote(stringResource(R.string.route_editor_sites_and_apps_note))
        EditorField(rule.domains, { edit { copy(domains = it) } }, stringResource(R.string.route_editor_sites), helper = stringResource(R.string.route_editor_sites_help), lines = 2, readOnly = reading)
        ListChips(SITE_LISTS, rule.domains) { edit { copy(domains = it) } }
        EditorField(rule.ip, { edit { copy(ip = it) } }, stringResource(R.string.route_editor_addresses), helper = stringResource(R.string.route_editor_addresses_help), lines = 2, readOnly = reading)
        ListChips(ADDRESS_LISTS, rule.ip) { edit { copy(ip = it) } }
        EditorRow(stringResource(R.string.route_editor_apps), appsSummary, ::openAppList.takeUnless { reading }, Modifier.padding(top = 8.dp).testTag(ROUTE_EDITOR_APPS))

        EditorSection(stringResource(R.string.route_editor_goes_to))
        val outbounds = listOf(0L, -1L, -2L)
        EditorChips(
            listOf(stringResource(R.string.route_proxy), stringResource(R.string.route_bypass), stringResource(R.string.route_block), profileName ?: stringResource(R.string.route_editor_profile)),
            { it == outbounds.indexOf(rule.outbound).takeIf { at -> at >= 0 } ?: 3 },
            // A tap on Profile… picks a profile, also when one is already picked.
            { if (it < 3) setOutbound(outbounds[it]) else openProfilePicker() },
            enabled = !reading,
        )
        // A Tailcat profile as the target: who it takes, or why Save refuses the rule.
        tailcatNote?.let { (text, error) ->
            Text(
                text,
                Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }.testTag(ROUTE_EDITOR_TAILCAT_NOTE),
                if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        // The field keeps what is typed; the draft takes it trimmed.
        var name by rememberSaveable { mutableStateOf(rule.name) }
        EditorField(
            name,
            {
                name = it
                edit { copy(name = it.trim()) }
            },
            stringResource(R.string.route_editor_name),
            Modifier.padding(top = 8.dp),
            helper = stringResource(R.string.route_editor_name_help),
            capitalization = KeyboardCapitalization.Sentences,
            readOnly = reading,
        )

        MoreOptions(more, { more = it }, stringResource(R.string.route_editor_more), stringResource(R.string.route_editor_fewer)) {
            EditorNote(stringResource(R.string.route_editor_more_note))
            EditorField(rule.ruleset, { edit { copy(ruleset = it) } }, stringResource(R.string.route_editor_downloaded), helper = stringResource(R.string.route_editor_downloaded_help), multiline = true, keyboardType = KeyboardType.Uri, readOnly = reading)
            Text(stringResource(R.string.route_editor_network), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleMedium)
            val networks = listOf("", "tcp", "udp")
            EditorChips(
                listOf(stringResource(R.string.route_editor_any), "TCP", "UDP"),
                { networks[it] == rule.network || (it == 0 && rule.network !in networks) },
                { index -> edit { copy(network = networks[index]) } },
                enabled = !reading,
            )
            EditorField(rule.port, { edit { copy(port = it) } }, stringResource(R.string.route_editor_ports), helper = stringResource(R.string.route_editor_ports_help), multiline = true, readOnly = reading)
            EditorField(rule.protocol, { edit { copy(protocol = it) } }, stringResource(R.string.route_editor_protocols), helper = stringResource(R.string.route_editor_protocols_help), readOnly = reading)
            EditorField(rule.source, { edit { copy(source = it) } }, stringResource(R.string.route_editor_source), helper = stringResource(R.string.route_editor_source_help), multiline = true, readOnly = reading)
            EditorField(rule.sourcePort, { edit { copy(sourcePort = it) } }, stringResource(R.string.route_editor_source_ports), multiline = true, readOnly = reading)
            // Only a rule that goes through a proxy can send DNS that way.
            if (rule.outbound >= 0L || rule.dnsThroughOutbound) {
                EditorSection(stringResource(R.string.route_dns_title))
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(rule.dnsThroughOutbound, enabled = !reading, role = Role.Switch) { on -> edit { copy(dnsThroughOutbound = on) } },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.route_dns_through_outbound), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Switch(rule.dnsThroughOutbound, null)
                }
                EditorNote(stringResource(R.string.route_dns_summary))
                var server by rememberSaveable { mutableStateOf(rule.dnsServer) }
                EditorField(
                    server,
                    {
                        server = it
                        edit { copy(dnsServer = it.trim()) }
                    },
                    stringResource(R.string.route_dns_server),
                    helper = stringResource(R.string.route_dns_server_hint),
                    keyboardType = KeyboardType.Uri,
                    readOnly = reading,
                    enabled = rule.dnsThroughOutbound,
                )
            }
            val lines = rule.config.lines().count { it.isNotBlank() }
            EditorRow(
                stringResource(R.string.custom_config),
                if (lines == 0) stringResource(R.string.not_set) else pluralStringResource(R.plurals.config_lines, lines, lines),
                if (!reading) {
                    ::openJsonEditor
                } else if (rule.config.isNotBlank()) {
                    ::showJsonToRead
                } else {
                    null
                },
                Modifier.padding(top = 16.dp),
            )
        }

        EditorSection(stringResource(R.string.route_editor_try))
        OutlinedTextField(
            probe,
            {
                probe = it
                tryIt()
            },
            Modifier.fillMaxWidth().testTag(ROUTE_EDITOR_TRY),
            label = { Text(stringResource(R.string.route_test_placeholder)) },
            leadingIcon = { Icon(painterResource(R.drawable.ic_manage_search), null) },
            trailingIcon = if (probe.isEmpty()) {
                null
            } else {
                {
                    IconButton({
                        probe = ""
                        tryIt()
                    }) { Icon(painterResource(R.drawable.ic_close), stringResource(androidx.appcompat.R.string.abc_searchview_description_clear)) }
                }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
        )
        tryResult?.let {
            Text(
                it,
                Modifier.fillMaxWidth().padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }.testTag(ROUTE_EDITOR_TRY_RESULT),
                style = MaterialTheme.typography.bodyLarge,
            )
        }
    }

    /** Chips for common lists under a field holding [text]: checked while it holds the list; a tap adds or removes it. */
    @Composable
    private fun ListChips(lists: List<Pair<String, Int?>>, text: String, onText: (String) -> Unit) {
        val locale = LocalConfiguration.current.locales[0]
        val labels = lists.map { (entry, label) ->
            label?.let { stringResource(it) } ?: Locale("", entry.substringAfter(':').substringAfter("category-").uppercase()).getDisplayCountry(locale)
        }
        val entries = text.listByLineOrComma()
        EditorChips(
            labels,
            { lists[it].first in entries },
            { index ->
                val entry = lists[index].first
                val others = entries.filter { it != entry }
                onText((if (entry in entries) others else others + entry).joinToString("\n"))
            },
            Modifier.padding(top = 4.dp),
            enabled = !reading,
        )
    }

    private fun setOutbound(outbound: Long) = edit { copy(outbound = outbound) }.also { showOutbound() }

    private fun openProfilePicker() {
        val outbound = draft?.outbound ?: return
        lifecycleScope.launch {
            val selected = withContext(Dispatchers.IO) { ProfileManager.getProfile(outbound) }
            pickProfile.launch(Intent(this@RouteSettingsActivity, ProfileSelectActivity::class.java).apply { selected?.let { putExtra(ProfileSelectActivity.EXTRA_SELECTED, it) } })
        }
    }

    private fun openAppList() {
        DataStore.routePackages = draft?.packages.orEmpty().joinToString("\n")
        storeSeeded = true
        pickApps.launch(AppPickerActivity.intent(this))
    }

    private fun openJsonEditor() {
        DataStore.serverConfig = draft?.config.orEmpty()
        storeSeeded = true
        editJson.launch(Intent(this, ConfigEditActivity::class.java))
    }

    private fun showJsonToRead() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.custom_config)
            .setMessage(draft?.config)
            .setPositiveButton(android.R.string.ok, null)
            .show()
            .findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
    }

    private fun showOutbound() {
        val outbound = draft?.outbound ?: return
        if (outbound <= 0L) {
            profileName = null
            return
        }
        lifecycleScope.launch {
            profileName = withContext(Dispatchers.IO) { RuleWords.outbound(this@RouteSettingsActivity, outbound) }
        }
    }

    private fun showApps() {
        val packages = draft?.packages.orEmpty()
        if (packages.isEmpty()) {
            appsSummary = getString(R.string.route_editor_any_app)
            return
        }
        lifecycleScope.launch {
            appsSummary = withContext(Dispatchers.Default) {
                // A rule shown to read has no app list to open, so it names every app.
                if (!reading) return@withContext RuleWords.apps(this@RouteSettingsActivity, packages)
                PackageCache.awaitLoadSync()
                packages.joinToString(", ") { PackageCache.loadLabel(it) }
            }
        }
    }

    /** After every edit: the sentence on top, the Tailcat note and the try field follow the draft. */
    private fun changed() {
        describing?.cancel()
        val rule = draft?.copy() ?: return
        describing = lifecycleScope.launch {
            delay(WORDS)
            val (summary, destination, color) = withContext(Dispatchers.Default) {
                Triple(RuleWords.summary(this@RouteSettingsActivity, rule), RuleWords.outbound(this@RouteSettingsActivity, rule.outbound), RuleWords.outboundColor(this@RouteSettingsActivity, rule.outbound))
            }
            val check = withContext(Dispatchers.IO) { tailcatCheck(rule) }
            // Under the destination: why Save refuses the rule, or, for a rule without apps, who the profile takes.
            tailcatNote = check?.error?.let { it to true } ?: check?.takeIf { rule.packages.isEmpty() }?.let { getString(R.string.tailcat_rule_helper, it.profile.displayName()) to false }
            sentence = buildAnnotatedString {
                val text = getString(R.string.route_editor_sentence, summary, destination)
                append(text)
                val at = text.lastIndexOf(destination)
                if (at >= 0) addStyle(SpanStyle(Color(color)), at, at + destination.length)
            }
        }
        tryIt()
    }

    private fun tryIt() {
        trying?.cancel()
        val text = probe.trim()
        if (text.isEmpty()) {
            tryResult = null
            return
        }
        val rule = draft?.copy(enabled = true) ?: return
        trying = lifecycleScope.launch {
            delay(TYPING)
            tryResult = withContext(Dispatchers.Default) { tryWords(rule, text) }
        }
    }

    private fun tryWords(rule: RuleEntity, text: String): String {
        val (probe, _) = RouteChecks.probe(text) ?: return getString(R.string.route_test_nothing, text)
        val tester = RouteChecks.tester()
        return when (val verdict = tester.judge(rule, probe)) {
            RouteVerdict.Catches -> listOfNotNull(
                getString(R.string.route_editor_try_catches),
                tester.tailcat(rule, probe)?.let { RuleWords.tailcat(this, it, probe.packageName?.let(PackageCache::loadLabel) ?: RuleWords.apps(this, rule.packages), RuleWords.title(this, rule)) },
            ).joinToString("\n")

            RouteVerdict.Passes -> getString(R.string.route_editor_try_passes)

            is RouteVerdict.CatchesIf -> getString(R.string.route_editor_try_maybe, RuleWords.conditions(this, verdict.conditions))

            is RouteVerdict.Unknown -> getString(R.string.route_editor_try_unknown, RuleWords.unknown(this, verdict.reason))
        }
    }

    // Set from the first Save until the screen closes or says what to fix, so that a second tap can't store the rule twice.
    private var saving = false

    // [targetAs]: the Tailcat target's settings as the user confirmed them; the rule's write stores it only while they
    // still are.
    private fun save(targetAs: ByteArray? = null) {
        val rule = draft?.copy() ?: return
        if (saving) return
        saving = true
        lifecycleScope.launch {
            if (rule.domains.isBlank() && rule.ip.isBlank() && rule.port.isBlank() && rule.sourcePort.isBlank() && rule.network.isBlank() &&
                rule.source.isBlank() && rule.protocol.isBlank() && rule.ruleset.isBlank() && rule.packages.isEmpty() && rule.config.isBlank()
            ) {
                return@launch tell(R.string.empty_route, getString(R.string.empty_route_notice))
            }
            runCatching { rule.validateDnsRouting() }.exceptionOrNull()?.let { return@launch tell(R.string.route_dns_error, it.readableMessage) }
            withContext(Dispatchers.Default) { RouteChecks.problem(this@RouteSettingsActivity, rule) }?.let { return@launch tell(R.string.error_title, getString(R.string.route_editor_broken, it)) }
            withContext(Dispatchers.IO) { tailcatCheck(rule) }?.takeIf { it.error != null }?.let { return@launch refuseForTailcat(it) }
            when (withContext(Dispatchers.IO) { ProfileManager.saveRuleToExistingTarget(rule, targetAs) }) {
                ProfileManager.RuleSave.STORED -> Unit

                // A target removed meanwhile (also after its warning was dismissed) keeps the rule here, for another target.
                ProfileManager.RuleSave.TARGET_GONE -> {
                    showOutbound()
                    return@launch tell(R.string.error_title, getString(R.string.route_target_gone))
                }

                // It changed again after the user confirmed it: asked once more, about it as it is now.
                ProfileManager.RuleSave.TARGET_CHANGED -> return@launch askAgain(rule)
            }
            if (intent.hasExtra(EXTRA_PACKAGE_NAME)) setResult(RESULT_OK, Intent())
            finish()
        }
    }

    /**
     * A rule's Tailcat profile and what Save refuses about the rule: Exit node off, custom JSON, or [outside], apps that
     * are not the profile's (by package or UID), whose traffic the rule would refuse. Null for any other target.
     */
    private class TailcatCheck(val profile: ProxyEntity, val bean: TailcatBean, val outside: List<String>, val error: String?)

    private fun tailcatCheck(rule: RuleEntity): TailcatCheck? {
        if (rule.outbound <= 0L) return null
        val profile = ProfileManager.getProfile(rule.outbound) ?: return null
        val bean = profile.requireBean() as? TailcatBean ?: return null
        val name = profile.displayName()
        PackageCache.awaitLoadSync()
        val outside = rule.packages.filter { TailcatConfig.sharedApp(listOf(it), bean.apps.orEmpty(), PackageCache.packageMap) == null }
        val error = when {
            bean.exitNode != true -> getString(R.string.tailcat_exit_off, name)
            rule.config.isNotBlank() -> getString(R.string.tailcat_rule_custom_json, RuleWords.title(this, rule), name)
            outside.isNotEmpty() -> getString(R.string.tailcat_rule_apps_outside, outside.joinToString(", ") { PackageCache.loadLabel(it) }, name)
            else -> null
        }
        return TailcatCheck(profile, bean, outside, error)
    }

    private fun refuseForTailcat(check: TailcatCheck) {
        saving = false
        val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.error_title).setMessage(check.error).setPositiveButton(android.R.string.ok, null)
        // Only apps outside the list are fixed here; the exit node and custom JSON are the user's to change.
        if (check.bean.exitNode == true && draft?.config.isNullOrBlank() && check.outside.isNotEmpty()) {
            dialog.setNeutralButton(getString(R.string.tailcat_add_to_apps, check.profile.displayName())) { _, _ -> addToApps(check) }
        }
        dialog.show()
    }

    // Adds the rule's other apps to the profile's list as it stands, then saves the rule. A profile changed since the
    // refusal showed it (a refresh, another editor) is checked again and asks again; nothing older is written back.
    private fun addToApps(check: TailcatCheck) {
        val rule = draft?.copy() ?: return
        lifecycleScope.launch {
            var refusal: String? = null
            var again: TailcatCheck? = null
            val added = withContext(Dispatchers.IO) {
                try {
                    ProfileManager.addTailcatApps(check.profile.id, check.bean, check.outside).also { if (!it) again = tailcatCheck(rule) }
                } catch (e: TailcatIngest.Refused) {
                    refusal = e.message
                    false
                }
            }
            val changed = again
            when {
                refusal != null -> tell(R.string.error_title, refusal!!)

                added -> {
                    if (DataStore.serviceState.started) Toast.makeText(this@RouteSettingsActivity, R.string.tailcat_reload, Toast.LENGTH_LONG).show()
                    save()
                }

                // The target is gone (or no longer a Tailcat profile): the rule stays open for another target.
                changed == null -> {
                    showOutbound()
                    tell(R.string.error_title, getString(R.string.route_target_gone))
                }

                changed.error != null -> refuseForTailcat(changed)

                // It changed and now takes the rule as it is: asked again before the rule is saved.
                else -> reconfirm(changed)
            }
        }
    }

    // The target changed and now takes the rule: asked again, and on OK checked once more against what the question showed.
    private fun reconfirm(shown: TailcatCheck) {
        saving = false
        MaterialAlertDialogBuilder(this)
            .setMessage(getString(R.string.tailcat_target_changed, shown.profile.displayName()))
            .setPositiveButton(android.R.string.ok) { _, _ -> saveIfStill(shown) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // Saves the rule while the target is still as [shown] showed it; checked again in the rule's write.
    private fun saveIfStill(shown: TailcatCheck) {
        val rule = draft?.copy() ?: return
        lifecycleScope.launch {
            val now = withContext(Dispatchers.IO) { tailcatCheck(rule) }
            val shownAs = KryoConverters.serialize(shown.bean)
            if (now != null && KryoConverters.serialize(now.bean).contentEquals(shownAs)) save(shownAs) else askAgain(rule, now)
        }
    }

    // The target changed after the user saw it: gone, refused again, or asked about again as it is now.
    private suspend fun askAgain(rule: RuleEntity, checked: TailcatCheck? = null) {
        saving = false
        val now = checked ?: withContext(Dispatchers.IO) { tailcatCheck(rule) }
        when {
            now == null -> {
                showOutbound()
                tell(R.string.error_title, getString(R.string.route_target_gone))
            }

            now.error != null -> refuseForTailcat(now)

            else -> reconfirm(now)
        }
    }

    private fun tell(title: Int, message: String) {
        saving = false
        MaterialAlertDialogBuilder(this).setTitle(title).setMessage(message).setPositiveButton(android.R.string.ok, null).show()
    }

    private fun askToSave() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.unsaved_changes_prompt)
            .setPositiveButton(R.string.yes) { _, _ -> save() }
            .setNegativeButton(R.string.no) { _, _ -> finish() }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmDelete() {
        val id = draft?.id ?: return
        if (id == 0L) return finish()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_route_prompt)
            .setPositiveButton(R.string.yes) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { ProfileManager.deleteRule(id) }
                    finish()
                }
            }
            .setNegativeButton(R.string.no, null)
            .show()
    }

    companion object {
        const val EXTRA_ROUTE_ID = "id"
        const val EXTRA_PACKAGE_NAME = "pkg"
        const val EXTRA_DOMAIN = "domain"
        const val EXTRA_IP = "ip"
        const val EXTRA_READ_ONLY = "read_only"
        const val EXTRA_RULE_SET = "rule_set"
        const val EXTRA_RULE_INDEX = "rule_index"
        const val EXTRA_RULE_HASH = "rule_hash"

        /** A Tailcat profile's id: the new rule sends all traffic of that profile's apps through it. */
        const val EXTRA_TAILCAT_EXIT = "tailcat_exit"

        private const val DRAFT = "draft"
        private const val ORIGINAL = "original"
        private const val MORE = "more"
        private const val PROBE = "probe"
        private const val DRAFT_STORE = "draftStore"
        private const val WORDS = 120L
        private const val TYPING = 250L

        /** Lists to offer: an entry and its label, or null for the name of its country. */
        private val SITE_LISTS = listOf("geosite:category-ads-all" to R.string.route_editor_ads, "geosite:cn" to null, "geosite:category-ir" to null, "geosite:category-ru" to null)
        private val ADDRESS_LISTS = listOf("geoip:private" to R.string.route_words_local_network, "geoip:cn" to null, "geoip:ir" to null, "geoip:ru" to null)
    }
}

/** Test tags of the rule editor: the Tailcat note, the apps row, the try field and its answer. */
const val ROUTE_EDITOR_TAILCAT_NOTE = "route_editor_tailcat_note"
const val ROUTE_EDITOR_APPS = "route_editor_apps"
const val ROUTE_EDITOR_TRY = "route_editor_try"
const val ROUTE_EDITOR_TRY_RESULT = "route_editor_try_result"
