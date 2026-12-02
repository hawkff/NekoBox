package xyz.nekobyte.nekobox.ui

import android.content.Intent
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.BundleCompat
import androidx.core.os.ConfigurationCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.children
import androidx.core.view.isNotEmpty
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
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
import xyz.nekobyte.nekobox.databinding.ItemRouteListChipBinding
import xyz.nekobyte.nekobox.databinding.LayoutRouteEditorBinding
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.RouteVerdict
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatConfig
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatIngest
import xyz.nekobyte.nekobox.fmt.validateDnsRouting
import xyz.nekobyte.nekobox.ktx.beginFold
import xyz.nekobyte.nekobox.ktx.getColorAttr
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ui.profile.ConfigEditActivity
import xyz.nekobyte.nekobox.utils.PackageCache
import xyz.nekobyte.nekobox.utils.listByLineOrComma
import java.util.Locale

/**
 * Makes or changes a route rule. The form edits a draft, which survives the screen being recreated;
 * nothing is stored until Save, and leaving with changes asks first. With [EXTRA_READ_ONLY] a rule shows in full to read,
 * a subscription's or one of a set not in use: nothing on the form changes it and there is no Save.
 */
class RouteSettingsActivity : ThemedActivity() {

    private lateinit var binding: LayoutRouteEditorBinding
    private lateinit var original: RuleEntity
    private lateinit var draft: RuleEntity

    // Set while the form shows the draft, so that the fields' listeners don't write it back.
    private var filling = false
    private var describing: Job? = null
    private var trying: Job? = null
    private val reading by lazy { intent.getBooleanExtra(EXTRA_READ_ONLY, false) }

    private val pickProfile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = result.data?.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0L) ?: 0L
        if (result.resultCode == RESULT_OK && id > 0L) draft.outbound = id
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
        draft.packages = DataStore.routePackages.split('\n').filter { it.isNotBlank() }.toSet()
        showApps()
        changed()
    }

    private val editJson = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (!returned(Key.SERVER_CONFIG)) return@registerForActivityResult
        draft.config = DataStore.serverConfig
        showJson()
        changed()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = LayoutRouteEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(findViewById(R.id.toolbar))
        val editingId = intent.getLongExtra(EXTRA_ROUTE_ID, 0L)
        supportActionBar?.apply {
            setTitle(
                when {
                    reading -> R.string.route_editor_view
                    editingId == 0L -> R.string.route_editor_new
                    else -> R.string.route_editor_edit
                },
            )
            setDisplayHomeAsUpEnabled(true)
            // Closing an editor drops its changes; a rule shown to read just goes back.
            if (!reading) setHomeAsUpIndicator(R.drawable.ic_close)
        }
        val bottom = binding.scroll.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.scroll) { view, insets ->
            view.updatePadding(bottom = bottom + insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()).bottom)
            insets
        }
        onBackPressedDispatcher.addCallback(this) {
            if (!reading && ::draft.isInitialized && draft != original) askToSave() else finish()
        }

        val savedDraft = savedInstanceState?.let { BundleCompat.getParcelable(it, DRAFT, RuleEntity::class.java) }
        val savedOriginal = savedInstanceState?.let { BundleCompat.getParcelable(it, ORIGINAL, RuleEntity::class.java) }
        if (savedDraft != null && savedOriginal != null) {
            storeSeeded = savedInstanceState.getString(DRAFT_STORE) == DataStore.profileCacheStoreId
            start(stored = savedOriginal, edited = savedDraft)
            // Open or folded, the section stays as the person left it.
            if (savedInstanceState?.containsKey(MORE) == true) showMore(savedInstanceState.getBoolean(MORE), animate = false)
            return
        }
        lifecycleScope.launch {
            val rule = withContext(Dispatchers.IO) {
                when {
                    intent.hasExtra(EXTRA_RULE_SET) -> setRule()
                    editingId == 0L -> newRule()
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
        // A rule shown to read loads again from where it is kept, as it may be too large for the saved state.
        if (!::draft.isInitialized || reading) return
        outState.putParcelable(DRAFT, draft)
        outState.putParcelable(ORIGINAL, original)
        // Until this screen fills the store again, it stays one a new process emptied.
        if (storeSeeded) outState.putString(DRAFT_STORE, DataStore.profileCacheStoreId)
        outState.putBoolean(MORE, binding.more.isVisible)
    }

    private fun start(stored: RuleEntity, edited: RuleEntity) {
        original = stored
        draft = edited
        offerLists(binding.siteLists, binding.sites, SITE_LISTS)
        offerLists(binding.addressLists, binding.addresses, ADDRESS_LISTS)
        filling = true
        binding.name.setText(draft.name)
        binding.sites.setText(draft.domains)
        binding.addresses.setText(draft.ip)
        binding.downloaded.setText(draft.ruleset)
        binding.ports.setText(draft.port)
        binding.protocols.setText(draft.protocol)
        binding.source.setText(draft.source)
        binding.sourcePorts.setText(draft.sourcePort)
        binding.dns.isChecked = draft.dnsThroughOutbound
        binding.dnsServer.setText(draft.dnsServer)
        binding.network.check(
            when (draft.network) {
                "tcp" -> R.id.network_tcp
                "udp" -> R.id.network_udp
                else -> R.id.network_any
            },
        )
        filling = false
        showOutbound()
        showApps()
        showJson()

        fun EditText.writes(write: RuleEntity.(String) -> Unit) = doAfterTextChanged {
            if (filling) return@doAfterTextChanged
            draft.write(it?.toString().orEmpty())
            changed()
        }
        binding.name.writes { name = it.trim() }
        binding.sites.writes { domains = it }
        binding.addresses.writes { ip = it }
        binding.downloaded.writes { ruleset = it }
        binding.ports.writes { port = it }
        binding.protocols.writes { protocol = it }
        binding.source.writes { source = it }
        binding.sourcePorts.writes { sourcePort = it }
        binding.dnsServer.writes { dnsServer = it.trim() }
        binding.dns.setOnCheckedChangeListener { _, on ->
            if (filling) return@setOnCheckedChangeListener
            draft.dnsThroughOutbound = on
            binding.dnsServerLayout.isEnabled = on
            changed()
        }
        binding.dnsServerLayout.isEnabled = draft.dnsThroughOutbound
        binding.network.setOnCheckedStateChangeListener { _, checked ->
            if (filling) return@setOnCheckedStateChangeListener
            draft.network = when (checked.firstOrNull()) {
                R.id.network_tcp -> "tcp"
                R.id.network_udp -> "udp"
                else -> ""
            }
            changed()
        }
        binding.outbound.setOnCheckedStateChangeListener { _, checked ->
            if (filling) return@setOnCheckedStateChangeListener
            draft.outbound = when (checked.firstOrNull()) {
                R.id.to_bypass -> -1L
                R.id.to_block -> -2L
                R.id.to_profile -> return@setOnCheckedStateChangeListener
                else -> 0L
            }
            binding.dnsSection.isVisible = draft.outbound >= 0L || draft.dnsThroughOutbound
            changed()
        }
        // A tap picks a profile, also when one is already picked.
        binding.toProfile.setOnClickListener {
            lifecycleScope.launch {
                val selected = withContext(Dispatchers.IO) { ProfileManager.getProfile(draft.outbound) }
                pickProfile.launch(Intent(this@RouteSettingsActivity, ProfileSelectActivity::class.java).apply { selected?.let { putExtra(ProfileSelectActivity.EXTRA_SELECTED, it) } })
            }
        }
        binding.apps.setOnClickListener {
            DataStore.routePackages = draft.packages.joinToString("\n")
            storeSeeded = true
            pickApps.launch(Intent(this, AppListActivity::class.java))
        }
        binding.customJson.setOnClickListener {
            if (reading) return@setOnClickListener showJsonToRead()
            DataStore.serverConfig = draft.config
            storeSeeded = true
            editJson.launch(Intent(this, ConfigEditActivity::class.java))
        }
        binding.tryProbe.doAfterTextChanged { tryIt() }
        binding.moreToggle.setOnClickListener { showMore(!binding.more.isVisible, animate = true) }
        val usesMore = draft.protocol.isNotBlank() || draft.source.isNotBlank() || draft.sourcePort.isNotBlank() ||
            draft.dnsThroughOutbound || draft.dnsServer.isNotBlank() || draft.config.isNotBlank()
        showMore(usesMore, animate = false)
        changed()
        if (reading) readOnly()
    }

    /** The form shows the rule to read: its text can be selected and copied, and no field or choice changes it. Try it still works. */
    private fun readOnly() {
        filling = true
        for (field in listOf(binding.name, binding.sites, binding.addresses, binding.downloaded, binding.ports, binding.protocols, binding.source, binding.sourcePorts, binding.dnsServer)) {
            field.keyListener = null
            field.setTextIsSelectable(true)
            // A rule shown to read loads again after the screen is recreated; a provider's sites can pass the size the
            // saved state may have.
            field.isSaveEnabled = false
        }
        filling = false
        val choices = listOf(binding.outbound, binding.network, binding.siteLists, binding.addressLists).flatMap { it.children.toList() }
        for (view in choices + listOf(binding.dns, binding.apps)) view.isClickable = false
        binding.appsSummary.setTextIsSelectable(true)
        binding.customJson.isClickable = draft.config.isNotBlank()
    }

    private fun showJsonToRead() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.custom_config)
            .setMessage(draft.config)
            .setPositiveButton(android.R.string.ok, null)
            .show()
            .findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
    }

    /** Opens or folds what few rules need: detected protocols, where traffic starts, rule DNS and custom JSON. */
    private fun showMore(open: Boolean, animate: Boolean) {
        if (animate) (binding.scroll.getChildAt(0) as ViewGroup).beginFold(binding.moreToggle)
        binding.more.isVisible = open
        binding.moreToggle.setText(if (open) R.string.route_editor_fewer else R.string.route_editor_more)
        binding.moreToggle.setIconResource(if (open) R.drawable.ic_expand_less else R.drawable.ic_expand_more)
    }

    /** Chips for common lists under [field]: checked while the field holds the list, and tapping one adds or removes it. */
    private fun offerLists(group: ChipGroup, field: EditText, lists: List<Pair<String, Int?>>) {
        if (group.isNotEmpty()) return
        val locale = ConfigurationCompat.getLocales(resources.configuration)[0] ?: Locale.getDefault()
        for ((entry, label) in lists) {
            val chip = ItemRouteListChipBinding.inflate(layoutInflater, group, false).root
            chip.text = label?.let(::getString)
                ?: Locale("", entry.substringAfter(':').substringAfter("category-").uppercase()).getDisplayCountry(locale)
            chip.tag = entry
            chip.setOnCheckedChangeListener { _, on ->
                if (filling) return@setOnCheckedChangeListener
                val entries = field.text?.toString().orEmpty().listByLineOrComma().filter { it != entry }
                field.setText((if (on) entries + entry else entries).joinToString("\n"))
                field.setSelection(field.length())
            }
            group.addView(chip)
        }
    }

    private fun showLists() {
        filling = true
        for ((group, text) in listOf(binding.siteLists to draft.domains, binding.addressLists to draft.ip)) {
            val entries = text.listByLineOrComma()
            for (chip in group.children.filterIsInstance<Chip>()) chip.isChecked = chip.tag in entries
        }
        filling = false
    }

    private fun showOutbound() {
        filling = true
        binding.outbound.check(
            when (draft.outbound) {
                0L -> R.id.to_proxy
                -1L -> R.id.to_bypass
                -2L -> R.id.to_block
                else -> R.id.to_profile
            },
        )
        filling = false
        val outbound = draft.outbound
        binding.dnsSection.isVisible = outbound >= 0L || draft.dnsThroughOutbound
        if (outbound <= 0L) return binding.toProfile.setText(R.string.route_editor_profile)
        lifecycleScope.launch {
            binding.toProfile.text = withContext(Dispatchers.IO) { RuleWords.outbound(this@RouteSettingsActivity, outbound) }
        }
    }

    private fun showApps() {
        val packages = draft.packages
        if (packages.isEmpty()) return binding.appsSummary.setText(R.string.route_editor_any_app)
        lifecycleScope.launch {
            binding.appsSummary.text = withContext(Dispatchers.Default) {
                // A rule shown to read has no app list to open, so it names every app.
                if (!reading) return@withContext RuleWords.apps(this@RouteSettingsActivity, packages)
                PackageCache.awaitLoadSync()
                packages.joinToString(", ") { PackageCache.loadLabel(it) }
            }
        }
    }

    private fun showJson() {
        val lines = draft.config.lines().count { it.isNotBlank() }
        binding.customJsonSummary.text = if (lines == 0) getString(androidx.preference.R.string.not_set) else resources.getQuantityString(R.plurals.config_lines, lines, lines)
    }

    /** After every edit: the chips, the sentence on top and the try field follow the draft. */
    private fun changed() {
        showLists()
        describing?.cancel()
        val rule = draft.copy()
        describing = lifecycleScope.launch {
            delay(WORDS)
            val (summary, destination, color) = withContext(Dispatchers.Default) {
                Triple(RuleWords.summary(this@RouteSettingsActivity, rule), RuleWords.outbound(this@RouteSettingsActivity, rule.outbound), RuleWords.outboundColor(this@RouteSettingsActivity, rule.outbound))
            }
            showTailcat(withContext(Dispatchers.IO) { tailcatCheck(rule) }, rule)
            val sentence = SpannableString(getString(R.string.route_editor_sentence, summary, destination))
            val at = sentence.lastIndexOf(destination)
            if (at >= 0) sentence.setSpan(ForegroundColorSpan(color), at, at + destination.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            binding.sentence.text = sentence
        }
        tryIt()
    }

    private fun tryIt() {
        trying?.cancel()
        val text = binding.tryProbe.text?.toString().orEmpty().trim()
        if (text.isEmpty()) {
            binding.tryResult.isVisible = false
            return
        }
        val rule = draft.copy(enabled = true)
        trying = lifecycleScope.launch {
            delay(TYPING)
            binding.tryResult.text = withContext(Dispatchers.Default) { tryWords(rule, text) }
            binding.tryResult.isVisible = true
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
        if (saving) return
        saving = true
        val rule = draft.copy()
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

    // Under the destination: why Save refuses the rule, or, for a rule without apps, who the profile takes.
    private fun showTailcat(check: TailcatCheck?, rule: RuleEntity) {
        val note = binding.tailcatNote
        val text = check?.error ?: check?.takeIf { rule.packages.isEmpty() }?.let { getString(R.string.tailcat_rule_helper, it.profile.displayName()) }
        note.isVisible = text != null
        note.text = text
        note.setTextColor(getColorAttr(if (check?.error != null) androidx.appcompat.R.attr.colorError else android.R.attr.textColorSecondary))
    }

    private fun refuseForTailcat(check: TailcatCheck) {
        saving = false
        val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.error_title).setMessage(check.error).setPositiveButton(android.R.string.ok, null)
        // Only apps outside the list are fixed here; the exit node and custom JSON are the user's to change.
        if (check.bean.exitNode == true && draft.config.isBlank() && check.outside.isNotEmpty()) {
            dialog.setNeutralButton(getString(R.string.tailcat_add_to_apps, check.profile.displayName())) { _, _ -> addToApps(check) }
        }
        dialog.show()
    }

    // Adds the rule's other apps to the profile's list as it stands, then saves the rule. A profile changed since the
    // refusal showed it (a refresh, another editor) is checked again and asks again; nothing older is written back.
    private fun addToApps(check: TailcatCheck) {
        val rule = draft.copy()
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
        val rule = draft.copy()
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

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        // A rule shown to read has nothing to save or delete.
        if (reading) return false
        menuInflater.inflate(R.menu.profile_config_menu, menu)
        // A rule not saved yet has nothing to delete; closing discards it, as in the group editor.
        menu.findItem(R.id.action_delete)?.isVisible = intent.getLongExtra(EXTRA_ROUTE_ID, 0L) != 0L
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (!::draft.isInitialized) return super.onOptionsItemSelected(item)
        when (item.itemId) {
            R.id.action_apply -> save()

            R.id.action_delete -> {
                val id = draft.id
                if (id == 0L) return true.also { finish() }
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

            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    // The up button goes through Back, which asks before dropping changes.
    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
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
        private const val DRAFT_STORE = "draftStore"
        private const val WORDS = 120L
        private const val TYPING = 250L

        /** Lists to offer: an entry and its label, or null for the name of its country. */
        private val SITE_LISTS = listOf("geosite:category-ads-all" to R.string.route_editor_ads, "geosite:cn" to null, "geosite:category-ir" to null, "geosite:category-ru" to null)
        private val ADDRESS_LISTS = listOf("geoip:private" to R.string.route_words_local_network, "geoip:cn" to null, "geoip:ir" to null, "geoip:ru" to null)
    }
}
