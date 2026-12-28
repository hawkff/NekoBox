package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Parcelable
import androidx.activity.addCallback
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.core.os.BundleCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.SubscriptionFilterMode
import xyz.nekobyte.nekobox.bg.proto.LeaseBusyException
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.SubscriptionBean
import xyz.nekobyte.nekobox.fmt.SelectionPolicy
import xyz.nekobyte.nekobox.fmt.internal.chainHopRefusal
import xyz.nekobyte.nekobox.group.GroupUpdater
import xyz.nekobyte.nekobox.group.SubscriptionFormat
import xyz.nekobyte.nekobox.group.SubscriptionRecovery
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.USER_AGENT
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ktx.showAllowingStateLoss
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.ChoiceDialog
import xyz.nekobyte.nekobox.ui.compose.ChoiceRow
import xyz.nekobyte.nekobox.ui.compose.DETAILS_IN
import xyz.nekobyte.nekobox.ui.compose.DETAILS_OUT
import xyz.nekobyte.nekobox.ui.compose.EditorChips
import xyz.nekobyte.nekobox.ui.compose.EditorField
import xyz.nekobyte.nekobox.ui.compose.EditorForm
import xyz.nekobyte.nekobox.ui.compose.EditorNote
import xyz.nekobyte.nekobox.ui.compose.EditorRow
import xyz.nekobyte.nekobox.ui.compose.EditorSection
import xyz.nekobyte.nekobox.ui.compose.EditorSwitch
import xyz.nekobyte.nekobox.ui.compose.HighlightCard
import xyz.nekobyte.nekobox.ui.compose.MoreOptions
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import java.text.Collator
import java.util.Locale
import java.util.UUID

/**
 * A group's settings as the editor edits them, apart from the group: nothing is stored until Save. [frontProxy] and
 * [landingProxy] are -1 for none; [interval] is the minutes as typed, which Save checks, and [validInterval] the last
 * valid minutes typed or picked, which are stored while automatic updates are off.
 */
@Parcelize
internal data class GroupDraft(
    val name: String,
    val type: Int,
    val order: Int,
    val isSelector: Boolean,
    val autoSelect: Boolean,
    val policy: SelectionPolicy = SelectionPolicy(),
    val generation: String? = null,
    val frontProxy: Long,
    val landingProxy: Long,
    val link: String,
    val format: Int,
    val backupLinks: String,
    val forceResolve: Boolean,
    val deduplication: Boolean,
    val connectedOnly: Boolean,
    val userAgent: String,
    val sendDeviceId: Boolean,
    val autoUpdate: Boolean,
    val interval: String,
    val validInterval: Int,
    val filterMode: Int,
    val filterRegex: String,
    val customDns: String,
) : Parcelable {
    val subscription get() = type == GroupType.SUBSCRIPTION

    /** [text] as the interval typed, which a valid number of minutes also makes [validInterval]. */
    fun withInterval(text: String) = copy(interval = text, validInterval = text.toIntOrNull()?.takeIf { it >= MIN_INTERVAL } ?: validInterval)

    /** Without the subscription's links, which can carry the provider's access token: what goes into saved state. */
    fun withoutLinks() = copy(link = "", backupLinks = "")

    /** Whether the group uses anything under More options, which then opens with the form. */
    fun usesMore(): Boolean {
        val defaults = SubscriptionBean().applyDefaultValues()
        return order != 0 || isSelector || frontProxy >= 0 || landingProxy >= 0 || backupLinks.isNotBlank() ||
            format != (defaults.outputFormat ?: 0) || forceResolve != defaults.forceResolve || deduplication != defaults.deduplication ||
            filterMode != SubscriptionFilterMode.DISABLED || customDns.isNotBlank() || connectedOnly != defaults.updateWhenConnectedOnly ||
            userAgent.isNotBlank() || sendDeviceId != defaults.sendDeviceId
    }

    /**
     * This draft's changes from [original] over [stored], the group's settings as they are now, which another screen or an
     * update may have changed since the editor opened; null when a setting changed here was changed there too, to
     * another value.
     */
    fun onto(stored: GroupDraft, original: GroupDraft): GroupDraft? {
        var conflict = false
        fun <T> take(value: GroupDraft.() -> T): T {
            val mine = value()
            val was = original.value()
            val now = stored.value()
            if (mine == was) return now
            if (now != was && now != mine) conflict = true
            return mine
        }
        // Even an identical group ID can name a different group after a restore.
        if (stored.generation != original.generation) return null
        val selection = take { Triple(isSelector, isSelector && autoSelect, policy) }
        val schedule = take { interval to validInterval }
        val merged = GroupDraft(
            name = take { name },
            type = take { type },
            order = take { order },
            // One setting: automatic selection counts only while the selector is on.
            isSelector = selection.first,
            autoSelect = selection.second,
            policy = selection.third,
            generation = stored.generation,
            frontProxy = take { frontProxy },
            landingProxy = take { landingProxy },
            link = take { link },
            format = take { format },
            backupLinks = take { backupLinks },
            forceResolve = take { forceResolve },
            deduplication = take { deduplication },
            connectedOnly = take { connectedOnly },
            userAgent = take { userAgent },
            sendDeviceId = take { sendDeviceId },
            autoUpdate = take { autoUpdate },
            interval = schedule.first,
            validInterval = schedule.second,
            filterMode = take { filterMode },
            filterRegex = take { filterRegex },
            customDns = take { customDns },
        )
        return merged.takeUnless { conflict }
    }

    /**
     * Writes the draft into [group]; an empty name becomes [defaultName], and without one leaves the group's as it is:
     * the default group's empty name stays when only another setting changed.
     */
    fun applyTo(group: ProxyGroup, defaultName: String?) = group.apply {
        val draft = this@GroupDraft
        if (draft.name.isNotBlank()) {
            name = draft.name
        } else if (defaultName != null) {
            name = defaultName
        }
        type = draft.type
        order = draft.order
        isSelector = draft.isSelector
        // The switch is only disabled, not cleared, when the selector is turned off.
        autoSelect = draft.isSelector && draft.autoSelect
        selectionPolicy = draft.policy.encoded(draft.generation)
        frontProxy = draft.frontProxy
        landingProxy = draft.landingProxy
        if (!draft.subscription) return@apply
        subscription = (subscription ?: SubscriptionBean().applyDefaultValues()).apply {
            // Only an accepted update records which request the stored profiles came from. A new User-Agent, or a
            // switch between a link and a file, leaves that unknown, so the next update asks before it replaces
            // profiles it does not match.
            val userAgentChanged = customUserAgent.orEmpty().ifBlank { "" } != draft.userAgent.ifBlank { "" }
            val kindChanged = link.orEmpty().startsWith("content://") != draft.link.startsWith("content://")
            if ((lastUpdated ?: 0) > 0 && (userAgentChanged || kindChanged)) negotiatedFormat = SubscriptionFormat.CHANGED
            link = draft.link
            outputFormat = draft.format
            backupLinks = draft.backupLinks.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
            // An accepted offer is now the link or a backup; one still pending stays.
            val approved = backupLinks!!.lines() + link
            if (offeredLink in approved) offeredLink = ""
            if (offeredBackupLink in approved) offeredBackupLink = ""
            forceResolve = draft.forceResolve
            deduplication = draft.deduplication
            updateWhenConnectedOnly = draft.connectedOnly
            customUserAgent = draft.userAgent
            sendDeviceId = draft.sendDeviceId
            autoUpdate = draft.autoUpdate
            // The last valid interval; Save says what is wrong with the typed one while updates are on.
            autoUpdateDelay = draft.validInterval
            filterMode = draft.filterMode
            filterRegex = draft.filterRegex
            customDnsResolver = draft.customDns.trim()
        }
    }

    companion object {
        /** The settings of [group] as the form shows them. */
        fun of(group: ProxyGroup): GroupDraft {
            val subscription = group.subscription ?: SubscriptionBean().applyDefaultValues()
            return GroupDraft(
                name = group.name.orEmpty(),
                type = group.type,
                order = group.order,
                isSelector = group.isSelector,
                autoSelect = group.autoSelect,
                policy = SelectionPolicy.stored(group) ?: SelectionPolicy(),
                generation = SelectionPolicy.generation(group),
                frontProxy = group.frontProxy.takeIf { it >= 0 } ?: -1L,
                landingProxy = group.landingProxy.takeIf { it >= 0 } ?: -1L,
                link = subscription.link.orEmpty(),
                format = subscription.outputFormat ?: 0,
                backupLinks = subscription.backupLinks.orEmpty(),
                forceResolve = subscription.forceResolve == true,
                deduplication = subscription.deduplication == true,
                connectedOnly = subscription.updateWhenConnectedOnly == true,
                userAgent = subscription.customUserAgent.orEmpty(),
                sendDeviceId = subscription.sendDeviceId == true,
                autoUpdate = subscription.autoUpdate == true,
                interval = (subscription.autoUpdateDelay ?: 360).toString(),
                validInterval = subscription.autoUpdateDelay ?: 360,
                filterMode = subscription.filterMode ?: SubscriptionFilterMode.DISABLED,
                filterRegex = subscription.filterRegex.orEmpty(),
                customDns = subscription.customDnsResolver.orEmpty(),
            )
        }

        const val MIN_INTERVAL = 15
    }
}

/**
 * Makes or changes a group in the house editor form. The common choices come first: the name, what the group holds and,
 * for a subscription, its link and how it updates; the rest is under More options, open when the group uses any of it.
 * The form edits a draft; nothing is stored until Save, and leaving with changes asks first. The draft survives the
 * screen being rebuilt, also in a new process, but for the subscription's links, which can carry the provider's access
 * token and are kept in memory only: in a new process they are the stored group's again, and a new subscription asks
 * for its link anew.
 */
class GroupSettingsActivity : ThemedActivity() {

    private val editingId by lazy { intent.getLongExtra(EXTRA_GROUP_ID, 0L) }

    private lateinit var original: GroupDraft
    private var draft by mutableStateOf<GroupDraft?>(null)

    // The group as stored, for what the provider reported; null for a new one.
    private var stored by mutableStateOf<ProxyGroup?>(null)

    // Links the provider proposed in its last update; shown for approval, never fetched before.
    private var offers by mutableStateOf(Offers("", ""))
    private var more by mutableStateOf(false)

    // What keeps the group from being saved, shown at its field.
    private var linkError by mutableStateOf<String?>(null)
    private var intervalError by mutableStateOf<String?>(null)
    private var backupsError by mutableStateOf<String?>(null)
    private var dnsError by mutableStateOf<String?>(null)

    // The profile picked as the first hop (key true) or the last (false) until it is checked; kept in saved state
    // meanwhile. Each field has its own: picks for both can be checked at once.
    private val pendingPicks = HashMap<Boolean, Long>()

    // Back, Save or the unsaved-changes dialog's Yes asked for before the draft shows or while a picked hop is checked:
    // it runs once both are done.
    private var whenSettled: (() -> Unit)? = null

    private fun settled(action: () -> Unit) {
        whenSettled = action
        settle()
    }

    private fun settle() {
        if (draft == null || pendingPicks.isNotEmpty()) return
        val action = whenSettled ?: return
        whenSettled = null
        action()
    }

    // This open of the editor, under which its full draft is kept in memory across a recreation.
    private var openKey = ""

    // The saved state this screen was rebuilt from, until its draft is shown: rebuilt again before then, it passes it on.
    private var restoring: Bundle? = null

    private fun edit(change: GroupDraft.() -> GroupDraft) {
        draft = draft?.change()
    }

    private fun needSave() = draft.let { it != null && it != original }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this) {
            settled {
                if (needSave()) {
                    UnsavedChangesDialogFragment().showAllowingStateLoss(supportFragmentManager)
                } else {
                    finish()
                }
            }
        }
        setComposeContent {
            NekoTheme {
                val shown = draft
                EditorForm(
                    stringResource(if (editingId == 0L) R.string.group_editor_new else R.string.group_editor_edit),
                    onBackPressedDispatcher::onBackPressed,
                    R.drawable.ic_close,
                    stringResource(R.string.close),
                    shown?.let { AnnotatedString(sentence(it)) },
                    actions = { glass ->
                        if (shown != null) {
                            // A group not saved yet has nothing to delete; closing discards it.
                            if (editingId != 0L) BarButton(R.drawable.ic_delete, stringResource(R.string.delete), ::confirmDelete, glass = glass)
                            BarButton(R.drawable.ic_check, stringResource(R.string.apply), { settled(::save) }, glass = glass)
                        }
                    },
                    loaded = shown != null,
                ) { shown?.let { Form(it) } }
            }
        }

        for ((front, key) in listOf(true to PICK_FIRST, false to PICK_LAST)) {
            savedInstanceState?.takeIf { it.containsKey(key) }?.let { pendingPicks[front] = it.getLong(key) }
        }
        val savedDraft = savedInstanceState?.let { BundleCompat.getParcelable(it, DRAFT, GroupDraft::class.java) }
        val savedOriginal = savedInstanceState?.let { BundleCompat.getParcelable(it, ORIGINAL, GroupDraft::class.java) }
        if (savedDraft != null && savedOriginal != null) {
            restoring = savedInstanceState
            openKey = savedInstanceState.getString(OPEN_KEY).orEmpty()
            more = savedInstanceState.getBoolean(MORE)
            val held = synchronized(heldDrafts) { heldDrafts[openKey] }
            lifecycleScope.launch {
                val group = if (editingId == 0L) null else withContext(Dispatchers.IO) { ProfileDatabase.groupDao.getById(editingId) }
                if (held != null) {
                    start(group, held.original, held.draft, held.offers)
                    return@launch
                }
                // A new process: the links were not kept. They are the stored group's; a new subscription waits for its
                // link to be entered again, even one opened with a link, which may have been replaced since.
                if (editingId != 0L && group == null) return@launch finish()
                val kept = group?.let { GroupDraft.of(it) }
                val link = kept?.link.orEmpty()
                val backups = kept?.backupLinks.orEmpty()
                // Before start(): a Yes waiting for the draft runs in it and must see the missing link.
                if (savedDraft.subscription && link.isBlank()) linkError = getString(R.string.group_editor_link_missing)
                start(group, savedOriginal.copy(link = link, backupLinks = backups), savedDraft.copy(link = link, backupLinks = backups), group.offers())
            }
            return
        }
        openKey = UUID.randomUUID().toString()
        lifecycleScope.launch {
            val group = if (editingId == 0L) null else withContext(Dispatchers.IO) { ProfileDatabase.groupDao.getById(editingId) } ?: return@launch finish()
            var base = GroupDraft.of(group ?: ProxyGroup())
            if (group == null && intent.getBooleanExtra(EXTRA_SUBSCRIPTION, false)) base = base.copy(type = GroupType.SUBSCRIPTION)
            // A link from elsewhere makes it a subscription with that link, which counts as a change.
            val link = intent.getStringExtra(EXTRA_GROUP_SUBSCRIPTION_LINK)
            if (group == null && !link.isNullOrEmpty()) base = base.copy(type = GroupType.SUBSCRIPTION)
            val edited = if (group == null && !link.isNullOrEmpty()) base.copy(link = link) else base
            more = edited.usesMore()
            start(group, base, edited, group.offers())
        }
    }

    private fun ProxyGroup?.offers() = this?.subscription.let { Offers(it?.offeredLink.orEmpty(), it?.offeredBackupLink.orEmpty()) }

    private fun start(group: ProxyGroup?, original: GroupDraft, edited: GroupDraft, offers: Offers) {
        restoring = null
        this.original = original
        stored = group
        this.offers = offers
        draft = edited
        pendingPicks.keys.toList().forEach(::pick)
        settle()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingPicks[true]?.let { outState.putLong(PICK_FIRST, it) }
        pendingPicks[false]?.let { outState.putLong(PICK_LAST, it) }
        val draft = draft
        if (draft == null) {
            // Rebuilt again before its draft showed: the state it was rebuilt from goes on.
            restoring?.let { saved ->
                outState.putString(OPEN_KEY, saved.getString(OPEN_KEY))
                outState.putParcelable(DRAFT, BundleCompat.getParcelable(saved, DRAFT, GroupDraft::class.java))
                outState.putParcelable(ORIGINAL, BundleCompat.getParcelable(saved, ORIGINAL, GroupDraft::class.java))
                outState.putBoolean(MORE, saved.getBoolean(MORE))
            }
            return
        }
        synchronized(heldDrafts) { heldDrafts[openKey] = Held(original, draft, offers) }
        outState.putString(OPEN_KEY, openKey)
        outState.putParcelable(DRAFT, draft.withoutLinks())
        outState.putParcelable(ORIGINAL, original.withoutLinks())
        outState.putBoolean(MORE, more)
    }

    override fun onDestroy() {
        if (isFinishing) synchronized(heldDrafts) { heldDrafts.remove(openKey) }
        super.onDestroy()
    }

    /** The sentence on top: what the group holds and, for a subscription, where from and how it updates. */
    private fun sentence(draft: GroupDraft): String {
        if (!draft.subscription) return getString(R.string.group_editor_sentence_own)
        val link = draft.link.trim()
        val updates = if (draft.autoUpdate) {
            getString(R.string.group_editor_updates_every, GroupWords.interval(this, (draft.interval.toIntOrNull() ?: 0).coerceAtLeast(1)))
        } else {
            getString(R.string.group_editor_updates_manual)
        }
        val host = link.toHttpUrlOrNull()?.host
        return when {
            link.toUri().scheme == "content" -> getString(R.string.group_editor_sentence_file, updates)
            host != null -> getString(R.string.group_editor_sentence_subscription, host, updates)
            else -> getString(R.string.group_editor_sentence_new)
        }
    }

    @Composable
    private fun Form(draft: GroupDraft) {
        val context = LocalContext.current
        Provider()
        Offered()
        stored?.subscription?.importWarning?.takeIf { it.isNotBlank() && stored?.type == GroupType.SUBSCRIPTION }?.let { warning ->
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_info), null, tint = MaterialTheme.colorScheme.error)
                Spacer(Modifier.width(12.dp))
                Text(warning, style = MaterialTheme.typography.bodyMedium)
            }
        }
        EditorField(
            draft.name,
            { edit { copy(name = it) } },
            stringResource(R.string.group_name),
            Modifier.padding(top = 4.dp),
            helper = stringResource(R.string.group_editor_name_help),
            capitalization = KeyboardCapitalization.Sentences,
        )

        EditorSection(stringResource(R.string.group_editor_kind))
        EditorChips(
            listOf(stringResource(R.string.group_editor_kind_subscription), stringResource(R.string.group_editor_kind_own)),
            { (it == 0) == draft.subscription },
            { edit { copy(type = if (it == 0) GroupType.SUBSCRIPTION else GroupType.BASIC) } },
        )
        AnimatedVisibility(draft.subscription, enter = DETAILS_IN, exit = DETAILS_OUT) {
            Column {
                // A line break never belongs in a link and blocks saving; a cleartext link is allowed, and the help line
                // says what it risks.
                EditorField(
                    draft.link,
                    {
                        linkError = null
                        edit { copy(link = it) }
                    },
                    stringResource(R.string.group_editor_link),
                    Modifier.testTag(GROUP_EDITOR_LINK),
                    helper = stringResource(if (draft.link.startsWith("http://", ignoreCase = true)) R.string.cleartext_http_warning else R.string.group_editor_link_help),
                    error = if ("\n" in draft.link) stringResource(R.string.group_editor_link_line) else linkError,
                    multiline = true,
                    keyboardType = KeyboardType.Uri,
                    clearable = true,
                )
                EditorSwitch(stringResource(R.string.group_editor_auto_update), draft.autoUpdate, { on -> edit { copy(autoUpdate = on) } })
                AnimatedVisibility(draft.autoUpdate, enter = DETAILS_IN, exit = DETAILS_OUT) {
                    Column {
                        EditorChips(
                            INTERVALS.map { GroupWords.interval(context, it) },
                            { draft.interval.toIntOrNull() == INTERVALS[it] },
                            { index ->
                                intervalError = null
                                edit { withInterval(INTERVALS[index].toString()) }
                            },
                        )
                        EditorField(
                            draft.interval,
                            {
                                intervalError = null
                                edit { withInterval(it) }
                            },
                            stringResource(R.string.group_editor_interval),
                            helper = stringResource(R.string.group_editor_interval_help),
                            error = intervalError,
                            keyboardType = KeyboardType.Number,
                        )
                    }
                }
            }
        }

        MoreOptions(more, { more = it }, stringResource(R.string.route_editor_more), stringResource(R.string.route_editor_fewer)) {
            EditorSection(stringResource(R.string.group_editor_profiles))
            EditorChips(
                listOf(stringResource(R.string.group_editor_order_listed), stringResource(R.string.group_editor_order_name), stringResource(R.string.group_editor_order_latency)),
                { it == draft.order },
                { edit { copy(order = it) } },
            )
            // Turning the selector off clears automatic selection, so the disabled switch shows what will be saved.
            EditorSwitch(stringResource(R.string.use_selector), draft.isSelector, { on -> edit { copy(isSelector = on, autoSelect = autoSelect && on) } })
            EditorSwitch(stringResource(R.string.auto_select), draft.autoSelect, { on -> edit { copy(autoSelect = on) } }, enabled = draft.isSelector)
            EditorNote(stringResource(if (draft.autoSelect && draft.policy.balance) R.string.selection_balanced_sum else R.string.auto_select_sum))
            AnimatedVisibility(draft.isSelector && draft.autoSelect, enter = DETAILS_IN, exit = DETAILS_OUT) {
                if (editingId == 0L) EditorNote(stringResource(R.string.selection_after_save)) else Column { AutomaticOptions(draft.policy) }
            }
            Chain(R.string.group_editor_first, draft.frontProxy, front = true)
            Chain(R.string.group_editor_last, draft.landingProxy, front = false)
            AnimatedVisibility(draft.subscription, enter = DETAILS_IN, exit = DETAILS_OUT) { Column { SubscriptionDetails(draft) } }
        }
    }

    @Composable
    private fun AutomaticOptions(policy: SelectionPolicy) {
        fun change(updated: SelectionPolicy) = edit { copy(policy = updated) }
        val groups by produceState<Map<Long, ChoiceRow>?>(null) {
            value = withContext(Dispatchers.IO) {
                val counts = ProfileDatabase.proxyDao.countsByGroup()
                ProfileDatabase.groupDao.allGroups().filter { it.id != editingId && SelectionPolicy.eligible(it) }.associate { group ->
                    val count = counts[group.id]?.toInt() ?: 0
                    group.id to ChoiceRow(group.displayName(), resources.getQuantityString(R.plurals.group_profiles, count, count))
                }
            }
        }
        EditorSection(stringResource(R.string.selection_backups))
        EditorNote(stringResource(R.string.selection_backups_sum))
        groups?.let { choices ->
            val backups = policy.backups
            backups.forEachIndexed { index, id ->
                val name = choices[id]?.name ?: stringResource(R.string.selection_missing)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("${index + 1}. $name", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    if (index > 0) {
                        IconButton({ change(policy.copy(backups = backups.toMutableList().apply { add(index - 1, removeAt(index)) })) }) {
                            Icon(painterResource(R.drawable.ic_expand_more), stringResource(R.string.selection_move_up, name), Modifier.rotate(180f))
                        }
                    }
                    IconButton({ change(policy.copy(backups = backups - id)) }) {
                        Icon(painterResource(R.drawable.ic_close), stringResource(R.string.selection_remove, name))
                    }
                }
            }
            val available = choices.filterKeys { it !in backups }.toList()
            var picking by rememberSaveable { mutableStateOf(false) }
            if (available.isNotEmpty()) {
                val title = stringResource(R.string.selection_add_group)
                TextButton({ picking = true }) { Text(title) }
                if (picking) {
                    ChoiceDialog(title, available.map { it.second }, -1, { picking = false }) { index ->
                        change(policy.copy(backups = backups + available[index].first))
                    }
                }
            } else if (backups.isEmpty()) {
                EditorNote(stringResource(R.string.selection_no_groups))
            }
        }

        EditorSection(stringResource(R.string.selection_countries))
        val locale = LocalConfiguration.current.locales[0]
        fun label(code: String) = "${Locale.Builder().setRegion(code).build().getDisplayCountry(locale)} ($code)"
        val selected = policy.countries.toList()
        if (selected.isEmpty()) {
            EditorNote(stringResource(R.string.selection_any_country))
        } else {
            EditorChips(selected.map(::label), { true }, { change(policy.copy(countries = policy.countries - selected[it])) })
            EditorNote(stringResource(R.string.selection_countries_sum))
        }
        var adding by rememberSaveable { mutableStateOf(false) }
        val addCountry = stringResource(R.string.selection_add_country)
        TextButton({ adding = true }, enabled = selected.size < SelectionPolicy.countryCodes.size) { Text(addCountry) }
        if (adding) {
            val options by produceState<List<Pair<String, ChoiceRow>>>(emptyList(), locale) {
                value = withContext(Dispatchers.Default) {
                    val order = Collator.getInstance(locale)
                    SelectionPolicy.countryCodes.filterNot { it in policy.countries }.map { it to ChoiceRow(label(it)) }
                        .sortedWith { a, b -> order.compare(a.second.name, b.second.name) }
                }
            }
            ChoiceDialog(addCountry, options.map { it.second }, -1, { adding = false }) { index ->
                change(policy.copy(countries = policy.countries + options[index].first))
            }
        }
        EditorSwitch(stringResource(R.string.selection_balance), policy.balance, { change(policy.copy(balance = it)) })
        EditorNote(stringResource(R.string.selection_balance_warning))
    }

    // What the provider reported at the last update, for a stored subscription.
    @Composable
    private fun Provider() {
        val group = stored?.takeIf { it.type == GroupType.SUBSCRIPTION } ?: return
        val subscription = group.subscription ?: return
        val context = this
        val line by produceState<String?>(null, group) {
            val count = withContext(Dispatchers.IO) { ProfileDatabase.proxyDao.countByGroup(group.id).toInt() }
            val now = System.currentTimeMillis()
            val quota = GroupWords.quota(subscription)
            value = listOfNotNull(
                resources.getQuantityString(R.plurals.group_profiles, count, count),
                GroupWords.traffic(context, quota),
                GroupWords.ends(context, quota, now),
                GroupWords.updated(context, subscription, now),
            ).joinToString(" · ")
        }
        line?.let { Text(it, Modifier.padding(top = 4.dp).testTag(GROUP_EDITOR_PROVIDER), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium) }
    }

    // A new link and a backup can both wait; each is approved on its own.
    @Composable
    private fun Offered() {
        val shown = offers
        for ((title, offered) in listOf(R.string.subscription_offered_link to shown.link, R.string.subscription_offered_backup_link to shown.backup)) {
            if (offered.isEmpty()) continue
            HighlightCard(Modifier.padding(top = 12.dp).testTag(GROUP_EDITOR_OFFER)) {
                Column(Modifier.fillMaxWidth().padding(start = 16.dp, top = 12.dp, end = 8.dp)) {
                    Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
                    Text(offered, Modifier.padding(top = 4.dp), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    TextButton({ confirmOffer(title, offered) }, Modifier.align(Alignment.End)) { Text(stringResource(R.string.subscription_offer_accept)) }
                }
            }
        }
    }

    private fun confirmOffer(title: Int, offered: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(getString(R.string.subscription_offer_message, offered, offered.toHttpUrlOrNull()?.host ?: offered))
            .setPositiveButton(R.string.subscription_offer_accept) { _, _ -> accept(offered, link = title == R.string.subscription_offered_link) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // Accepting fills in the link or backups like typing them would; saving the group applies it.
    private fun accept(offered: String, link: Boolean) {
        val current = draft ?: return
        fun backups(links: List<String>, without: String) = links.map { it.trim() }
            .filter { it != without && SubscriptionRecovery.isHttpsLink(it) }
            .distinct()
            .take(SubscriptionRecovery.MAX_BACKUP_LINKS)
            .joinToString("\n")
        if (link) {
            // The replaced link stays available as the first backup when it is HTTPS.
            edit { copy(link = offered, backupLinks = backups(listOf(current.link) + current.backupLinks.lines(), offered)) }
            offers = offers.copy(link = "")
            linkError = null
        } else {
            edit { copy(backupLinks = backups(current.backupLinks.lines() + offered, current.link)) }
            offers = offers.copy(backup = "")
        }
        backupsError = null
        more = true
    }

    /** A row for the profile traffic goes through first or leaves through last, picked from the profiles. */
    @Composable
    private fun Chain(title: Int, id: Long, front: Boolean) {
        val none = stringResource(R.string.group_editor_none)
        val missing = stringResource(R.string.route_profile_missing)
        val value by produceState(none, id) {
            value = if (id < 0) none else withContext(Dispatchers.IO) { ProfileManager.getProfile(id)?.displayName() } ?: missing
        }
        val name = stringResource(title)
        Row(Modifier.fillMaxWidth().padding(top = 8.dp).testTag(if (front) GROUP_EDITOR_FIRST else GROUP_EDITOR_LAST), verticalAlignment = Alignment.CenterVertically) {
            EditorRow(name, value, { openPicker(front) }, Modifier.weight(1f))
            if (id >= 0) {
                // Clearing also drops a pick for this field still being checked, which would fill it in again.
                IconButton({
                    pendingPicks.remove(front)
                    edit { if (front) copy(frontProxy = -1L) else copy(landingProxy = -1L) }
                    settle()
                }) {
                    Icon(painterResource(R.drawable.ic_close), stringResource(R.string.group_editor_clear, name))
                }
            }
        }
    }

    @Composable
    private fun SubscriptionDetails(draft: GroupDraft) {
        EditorSection(stringResource(R.string.group_editor_subscription))
        EditorField(
            draft.backupLinks,
            {
                backupsError = null
                edit { copy(backupLinks = it) }
            },
            stringResource(R.string.subscription_backup_links),
            error = backupsError,
            lines = 2,
            keyboardType = KeyboardType.Uri,
        )
        Text(stringResource(R.string.subscription_format), Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleMedium)
        Column(Modifier.selectableGroup()) {
            stringArrayResource(R.array.subscription_formats).forEachIndexed { index, label ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(draft.format == index, role = Role.RadioButton) { edit { copy(format = index) } },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(draft.format == index, null)
                    Spacer(Modifier.width(16.dp))
                    Text(label, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
        EditorNote(stringResource(R.string.subscription_format_summary))
        EditorSwitch(stringResource(R.string.force_resolve), draft.forceResolve, { on -> edit { copy(forceResolve = on) } })
        EditorNote(stringResource(R.string.force_resolve_sum))
        EditorSwitch(stringResource(R.string.deduplication), draft.deduplication, { on -> edit { copy(deduplication = on) } })
        EditorNote(stringResource(R.string.deduplication_sum))
        Text(stringResource(R.string.filter), Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleMedium)
        val filters = listOf(SubscriptionFilterMode.DISABLED, SubscriptionFilterMode.INCLUDE, SubscriptionFilterMode.EXCLUDE)
        EditorChips(
            listOf(stringResource(R.string.filter_disabled), stringResource(R.string.filter_include), stringResource(R.string.filter_exclude)),
            { filters[it] == draft.filterMode || (it == 0 && draft.filterMode !in filters) },
            { edit { copy(filterMode = filters[it]) } },
        )
        AnimatedVisibility(draft.filterMode != SubscriptionFilterMode.DISABLED, enter = DETAILS_IN, exit = DETAILS_OUT) {
            EditorField(draft.filterRegex, { edit { copy(filterRegex = it) } }, stringResource(R.string.filter_regex))
        }
        EditorField(
            draft.customDns,
            {
                dnsError = null
                edit { copy(customDns = it) }
            },
            stringResource(R.string.subscription_custom_dns),
            helper = stringResource(R.string.subscription_custom_dns_sum),
            error = dnsError,
            keyboardType = KeyboardType.Uri,
        )
        EditorSwitch(stringResource(R.string.update_when_connected_only), draft.connectedOnly, { on -> edit { copy(connectedOnly = on) } })
        EditorNote(stringResource(R.string.update_when_connected_only_sum))
        EditorField(draft.userAgent, { edit { copy(userAgent = it) } }, stringResource(R.string.subscription_user_agent), placeholder = USER_AGENT, multiline = true)
        EditorSwitch(stringResource(R.string.subscription_send_device_id), draft.sendDeviceId, { on -> edit { copy(sendDeviceId = on) } })
        EditorNote(stringResource(R.string.subscription_send_device_id_sum))
    }

    /** What keeps the group from being saved, shown at its field; true when nothing does. */
    private fun check(draft: GroupDraft): Boolean {
        // An update under way writes the group back when it ends, over anything saved meanwhile.
        if (editingId in GroupUpdater.updating) {
            snackbar(R.string.group_editor_wait_update).show()
            return false
        }
        if (!draft.subscription) return true
        var fine = true
        if (draft.link.isBlank()) {
            linkError = getString(R.string.group_editor_link_missing)
            fine = false
        } else if ("\n" in draft.link) {
            fine = false
        }
        val minutes = draft.interval.toIntOrNull()
        if (draft.autoUpdate && (minutes == null || minutes < GroupDraft.MIN_INTERVAL)) {
            intervalError = getString(R.string.group_editor_interval_invalid)
            fine = false
        }
        val backups = draft.backupLinks.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (backups.size > SubscriptionRecovery.MAX_BACKUP_LINKS || !backups.all(SubscriptionRecovery::isHttpsLink)) {
            backupsError = getString(R.string.subscription_backup_links_invalid, SubscriptionRecovery.MAX_BACKUP_LINKS)
            more = true
            fine = false
        }
        if (!isValidCustomDnsResolver(draft.customDns.trim())) {
            dnsError = getString(R.string.subscription_custom_dns_invalid)
            more = true
            fine = false
        }
        return fine
    }

    // Set from the first Save until the screen closes or says what to fix, so that a second tap can't store the group twice.
    private var saving = false

    private fun save() {
        val draft = draft ?: return
        if (saving || !check(draft)) return
        saving = true
        val original = original
        val defaultName = getString(R.string.group_default_name)
        // Not tied to the screen: a save that started finishes, as the screen closes.
        runOnDefaultDispatcher {
            if (editingId == 0L) {
                val newGroup = GroupManager.createGroup(draft.applyTo(ProxyGroup(), defaultName))
                // A new subscription updates at once, wherever the editor was opened from.
                if (newGroup.type == GroupType.SUBSCRIPTION && !newGroup.subscription?.link.isNullOrEmpty()) {
                    GroupUpdater.startUpdate(newGroup, true)
                }
            } else if (draft != original) {
                var modeChanged = false
                // Only what was changed here is written, over the group as stored now, read and written in one
                // transaction; a setting also changed elsewhere, to another value, stops the save, which says so.
                val written = GroupManager.updateGroup(editingId) { entity ->
                    val current = GroupDraft.of(entity)
                    val changes = draft.onto(current, original) ?: return@updateGroup null
                    val keepUserInfo = entity.type == GroupType.SUBSCRIPTION && changes.subscription && entity.subscription?.link == changes.link
                    if (!keepUserInfo) entity.subscription?.subscriptionUserinfo = ""
                    val previousMode = Triple(entity.isSelector, entity.autoSelect, entity.frontProxy to entity.landingProxy)
                    // An empty name left as it was stays empty, as the default group's.
                    changes.applyTo(entity, defaultName.takeIf { draft.name != original.name })
                    modeChanged = changes.policy != current.policy || previousMode != Triple(entity.isSelector, entity.autoSelect, entity.frontProxy to entity.landingProxy)
                    entity
                }
                if (written == null) {
                    onMainDispatcher {
                        saving = false
                        if (!isDestroyed) snackbar(R.string.group_editor_conflict).show()
                    }
                    return@runOnDefaultDispatcher
                }
                // The running config bakes in the group's selection mode and chain, for the running profile and for the
                // profiles routing rules use: a running VPN takes the change on Apply, in the Apply bar (ServiceReload).
                if (modeChanged && DataStore.serviceState.started && runningConfigUses(editingId)) ServiceReload.changed()
            }
            onMainDispatcher { finish() }
        }
    }

    // The running profile, one of its backup groups, or a profile an enabled routing rule uses.
    private fun runningConfigUses(groupId: Long): Boolean {
        val running = ProfileDatabase.proxyDao.getById(DataStore.currentProfile)?.groupId
        if (running == groupId) return true
        val policy = running?.let { ProfileDatabase.groupDao.getById(it) }?.let { SelectionPolicy.load(it) }
        if (groupId in policy?.backups.orEmpty()) return true
        val outbounds = ProfileDatabase.rulesDao.enabledRules().map { it.outbound }.filter { it > 0 }
        return ProfileDatabase.proxyDao.getEntities(outbounds).any { it.groupId == groupId }
    }

    class UnsavedChangesDialogFragment : AlertDialogFragment<Empty>() {
        override fun AlertDialog.Builder.prepare() {
            setTitle(R.string.unsaved_changes_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                val activity = requireActivity() as GroupSettingsActivity
                // A restored new subscription whose link must be entered again saves too, so Save's check asks for it.
                activity.settled { if (activity.needSave() || activity.linkError != null) activity.save() else activity.finish() }
            }
            setNegativeButton(R.string.no) { _, _ ->
                requireActivity().finish()
            }
            setNeutralButton(android.R.string.cancel, null)
        }
    }

    @Parcelize
    data class GroupIdArg(val groupId: Long, val generation: String) : Parcelable
    class DeleteConfirmationDialogFragment : AlertDialogFragment<GroupIdArg>() {
        override fun AlertDialog.Builder.prepare() {
            setTitle(R.string.delete_group_prompt)
            setPositiveButton(R.string.yes) { _, _ -> (requireActivity() as GroupSettingsActivity).delete(arg) }
            setNegativeButton(R.string.no, null)
        }
    }

    private fun confirmDelete() {
        DeleteConfirmationDialogFragment().apply {
            arg(GroupIdArg(editingId, original.generation.orEmpty()))
        }.show(supportFragmentManager, null)
    }

    // Refused while a Tailscale node in the group runs: nothing is deleted and the editor stays, saying why.
    private fun delete(group: GroupIdArg) = runOnDefaultDispatcher {
        val refusal = try {
            GroupManager.deleteGroup(group.groupId, group.generation)
            null
        } catch (e: Exception) {
            Logs.w(e)
            if (e is LeaseBusyException) app.getString(R.string.tailscale_node_in_use) else e.readableMessage
        }
        onMainDispatcher {
            if (isFinishing || isDestroyed) return@onMainDispatcher
            if (refusal == null) finish() else snackbar(refusal).show()
        }
    }

    private val selectFront = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { picked(it, front = true) }
    private val selectLanding = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { picked(it, front = false) }

    private fun openPicker(front: Boolean) {
        val current = draft?.let { if (front) it.frontProxy else it.landingProxy } ?: return
        lifecycleScope.launch {
            val selected = withContext(Dispatchers.IO) { ProfileManager.getProfile(current) }
            (if (front) selectFront else selectLanding).launch(
                Intent(this@GroupSettingsActivity, ProfileSelectActivity::class.java).apply { selected?.let { putExtra(ProfileSelectActivity.EXTRA_SELECTED, it) } },
            )
        }
    }

    private fun picked(result: ActivityResult, front: Boolean) {
        if (result.resultCode != Activity.RESULT_OK) return
        val id = result.data?.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0) ?: return
        if (id <= 0) return
        pendingPicks[front] = id
        if (draft != null) pick(front)
    }

    // A profile that cannot be dialed as a hop (a Tailcat profile, a full custom configuration) or is gone is refused
    // here and never stored: the running group would stop at its next build. A check whose field was cleared or picked
    // again meanwhile leaves it to the newer one.
    private fun pick(front: Boolean) {
        val id = pendingPicks[front] ?: return
        val missing = getString(R.string.route_profile_missing)
        lifecycleScope.launch {
            val refusal = withContext(Dispatchers.IO) { ProfileManager.getProfile(id).let { if (it == null) missing else it.chainHopRefusal() } }
            if (pendingPicks[front] != id) return@launch
            pendingPicks.remove(front)
            if (refusal != null) snackbar(refusal).show() else edit { if (front) copy(frontProxy = id) else copy(landingProxy = id) }
            settle()
        }
    }

    /** The links a provider proposed: a new [link] and a [backup], empty when none waits. */
    data class Offers(val link: String, val backup: String)

    private class Held(val original: GroupDraft, val draft: GroupDraft, val offers: Offers)

    companion object {
        const val EXTRA_GROUP_ID = "id"
        const val EXTRA_GROUP_SUBSCRIPTION_LINK = "subscription_link"

        /** A new group that starts as a subscription, waiting for its link. */
        const val EXTRA_SUBSCRIPTION = "subscription"

        private const val DRAFT = "draft"
        private const val ORIGINAL = "original"
        private const val MORE = "more"
        private const val OPEN_KEY = "openKey"
        private const val PICK_FIRST = "pickFirst"
        private const val PICK_LAST = "pickLast"

        // Each open's full draft, links included, kept in this process only: the saved state leaves the links out.
        private val heldDrafts = HashMap<String, Held>()

        /** Quick picks for the update interval, in minutes: an hour, six and twelve hours, a day. */
        private val INTERVALS = listOf(60, 360, 720, 1440)
    }
}

/** Test tags of the group editor. */
const val GROUP_EDITOR_PROVIDER = "group_editor_provider"
const val GROUP_EDITOR_OFFER = "group_editor_offer"
const val GROUP_EDITOR_LINK = "group_editor_link"
const val GROUP_EDITOR_FIRST = "group_editor_first"
const val GROUP_EDITOR_LAST = "group_editor_last"

/**
 * Validate a per-subscription custom resolver value.
 * Empty = unset (allowed). Otherwise must be one of:
 *  - a URL with scheme https/tls/quic and a non-empty host
 *  - a bare IPv4/IPv6 literal or host[:port]
 * No default is implied; sing-box performs final parsing at runtime.
 */
private fun isValidCustomDnsResolver(raw: String): Boolean {
    val value = raw.trim()
    if (value.isEmpty()) return true
    if (value.any { it.isISOControl() || it.isWhitespace() }) return false

    if (value.contains("://")) {
        val scheme = value.substringBefore("://").lowercase()
        if (scheme !in setOf("https", "tls", "quic")) return false
        val rest = value.substringAfter("://")
        val host = rest.substringBefore("/").substringBefore("?")
        // strip optional [ipv6] / host:port; require a non-empty host
        val bare = host.substringBeforeLast(":").trim('[', ']')
        return bare.isNotEmpty()
    }

    // bare host[:port] / ip[:port]
    val host = value.substringBeforeLast(":").trim('[', ']')
    return host.isNotEmpty()
}
