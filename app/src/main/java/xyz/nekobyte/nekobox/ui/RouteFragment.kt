package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.annotation.ColorInt
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseInExpo
import androidx.compose.animation.core.EaseOutExpo
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.TrafficData
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RoutingProfiles
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.preference.OnPreferenceDataStoreChangeListener
import xyz.nekobyte.nekobox.database.preference.RoomPreferenceDataStore
import xyz.nekobyte.nekobox.firewall.FIREWALL_POLICY
import xyz.nekobyte.nekobox.fmt.RouteAnswer
import xyz.nekobyte.nekobox.fmt.RouteDecision
import xyz.nekobyte.nekobox.fmt.RouteVerdict
import xyz.nekobyte.nekobox.fmt.TailcatOutcome
import xyz.nekobyte.nekobox.ktx.getColorAttr
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.ConfirmDialog
import xyz.nekobyte.nekobox.ui.compose.DETAILS_IN
import xyz.nekobyte.nekobox.ui.compose.DETAILS_OUT
import xyz.nekobyte.nekobox.ui.compose.GlassHost
import xyz.nekobyte.nekobox.ui.compose.HighlightCard
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.SettingRow
import xyz.nekobyte.nekobox.ui.compose.SwipeAway
import xyz.nekobyte.nekobox.ui.compose.SwitchRow
import xyz.nekobyte.nekobox.ui.compose.glassPane
import xyz.nekobyte.nekobox.ui.compose.lastShown
import xyz.nekobyte.nekobox.ui.compose.lifted
import xyz.nekobyte.nekobox.ui.compose.rememberListReorder
import xyz.nekobyte.nekobox.widget.UndoSnackbarManager

/**
 * Routing opens on settings. The other tabs show My rules and any subscriptions' rules.
 * The tester checks the active set and highlights the first rule that matches.
 * Only My rules in use can change. Subscription rules stay read-only even when active.
 */
class RouteFragment : ComposeToolbarFragment() {
    override val title = R.string.menu_route

    // Reads its rules and tabs again in onResume, which runs again whenever it shows.
    override val keepsAlive get() = true

    private val behavior = SettingsBehavior(this)

    private var ui by mutableStateOf(RoutingUi())

    // The tab picked, null until the first load picks the set in use.
    private var shownSet: Long? = null
    private var probe by mutableStateOf("")
    private var testing: Job? = null
    private var loading: Job? = null
    private var showMatchWhenAnswered = false

    // The name of the user's profile whose settings going back to My rules would restore, while that is asked; the question
    // comes back with a recreated screen.
    private var restoringOwn by mutableStateOf<String?>(null)

    // The page key opens the top even if the last visit jumped to a specific setting.
    private var options by mutableStateOf(true)
    internal override val canSwipeOpenDrawer get() = options
    private var highlight by mutableStateOf<String?>(null)

    // The rules list on screen and its composition's scope, to bring the deciding rule into view.
    private var list: LazyListState? = null
    private var scrolls: CoroutineScope? = null

    // Rules dragged to new places, written once the drag ends.
    private val moved = LinkedHashMap<Long, RuleEntity>()

    // The screen's writes to the rules table, one after another in the order they were made.
    private var writes: Job? = null

    private fun write(block: suspend () -> Unit) {
        val previous = writes
        writes = runOnDefaultDispatcher {
            previous?.join()
            block()
        }
    }

    // Rules removed on screen and not yet deleted, by id: a read meanwhile still finds them, and leaves them out.
    private val pendingRemovals = HashSet<Long>()

    // A setting the tester reads changed, on this screen, its options page or elsewhere: the answer is asked again.
    private val testerSettings = object : OnPreferenceDataStoreChangeListener {
        override fun onPreferenceDataStoreChanged(store: RoomPreferenceDataStore, key: String) {
            if (key in RouteChecks.SETTING_KEYS) lifecycleScope.launch { test() }
        }
    }

    // The tester reads the stored Tailcat profiles too (RouteChecks.settings): one added, changed or removed, alone or
    // with its group, asks again.
    private val tailcatProfiles = object : ProfileManager.Listener, GroupManager.Listener {
        override suspend fun onAdd(profile: ProxyEntity) = retestFor(profile)
        override suspend fun onUpdated(data: TrafficData) = Unit
        override suspend fun onUpdated(profile: ProxyEntity, noTraffic: Boolean) = retestFor(profile)

        // Its type went with it.
        override suspend fun onRemoved(groupId: Long, profileId: Long) = onMainDispatcher { test() }

        override suspend fun groupRemoved(groupId: Long) = onMainDispatcher { test() }
        override suspend fun groupAdd(group: ProxyGroup) = Unit
        override suspend fun groupUpdated(group: ProxyGroup) = Unit
        override suspend fun groupUpdated(groupId: Long) = Unit

        private suspend fun retestFor(profile: ProxyEntity) {
            if (profile.type == ProxyEntity.TYPE_TAILCAT) onMainDispatcher { test() }
        }
    }

    private val undoManager by lazy { UndoSnackbarManager(requireActivity() as ThemedActivity, removals) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DataStore.initGlobal()
        ProfileManager.addListener(rules)
        ProfileManager.addListener(tailcatProfiles)
        GroupManager.addListener(tailcatProfiles)
        DataStore.configurationStore.registerChangeListener(testerSettings)
        if (savedInstanceState != null) {
            probe = savedInstanceState.getString(PROBE).orEmpty()
            options = savedInstanceState.getBoolean(OPTIONS)
            restoringOwn = savedInstanceState.getString(RESTORING_OWN)
            savedInstanceState.getString(EDITING)?.let(behavior::reopen)
        }
        // Rules load as soon as the screen is built: a screen built ahead of its first visit shows them without waiting.
        reload()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(PROBE, probe)
        outState.putBoolean(OPTIONS, options)
        outState.putString(RESTORING_OWN, restoringOwn)
        outState.putString(EDITING, behavior.editing)
    }

    override fun onResume() {
        super.onResume()
        // The VPN settings, the routing profiles and what the system holds may have changed elsewhere.
        behavior.systemChanged()
        reload()
    }

    override fun onDestroy() {
        ProfileManager.removeListener(rules)
        ProfileManager.removeListener(tailcatProfiles)
        GroupManager.removeListener(tailcatProfiles)
        DataStore.configurationStore.unregisterChangeListener(testerSettings)
        super.onDestroy()
    }

    /** Shows the rules, or with [options] the options page, there at [setting] flashing when given. */
    fun showPage(options: Boolean, setting: String?) {
        this.options = options
        highlight = if (options) setting ?: ROUTING_OPTIONS else null
    }

    @Composable
    override fun Screen(bottomRoom: Dp) {
        val rulesList = rememberLazyListState()
        list = rulesList
        scrolls = rememberCoroutineScope()
        val globalMode by remember { DataStore.configurationStore.flow(Key.GLOBAL_MODE) { DataStore.globalMode } }.collectAsState(DataStore.globalMode)
        var resetting by rememberSaveable { mutableStateOf(false) }
        val current = ui
        val shell = activity as? MainActivity
        val fromConnection = shell?.backStack?.getOrNull(1) == Destination.Settings && shell.backStack.last() == Destination.Routing
        NekoScaffold(
            title = stringResource(title),
            onOpenDrawer = ::openDrawer,
            bottomRoom = bottomRoom,
            onUp = if (fromConnection) ({ shell?.pop() }) else null,
            // Add rule stays in reach however long the list; only My rules in use change.
            actions = { glass ->
                if (!options && current.editable) {
                    BarButton(R.drawable.ic_add_road, stringResource(R.string.route_add), { onRulesEvent(RulesEvent.Add) }, glass = glass)
                    RouteMenu(glass) { resetting = true }
                }
            },
            pinned = { glass ->
                Column {
                    RoutingTabs(current, options, glass) { set ->
                        showPage(options = set == null, setting = null)
                        if (set != null) onTesterEvent(TesterEvent.PickSet(set.id))
                    }
                    if (!options) RoutingTester(current, probe, glass, ::onTesterEvent)
                }
            },
        ) { padding ->
            AnimatedContent(options, Modifier.fillMaxSize(), transitionSpec = { pageFade() }, label = "page") { settings ->
                if (settings) {
                    behavior.Page(ROUTING_OPTIONS, highlight, padding, onHighlighted = { highlight = null }) {
                        SwitchRow(stringResource(R.string.global_mode), stringResource(R.string.global_mode_summary), painterResource(R.drawable.ic_public), globalMode, ::setGlobalMode, Modifier.testTag(ROUTE_TRAFFIC))
                        SettingRow(
                            stringResource(R.string.routing_profiles),
                            stringResource(R.string.routing_profiles_summary),
                            painterResource(R.drawable.ic_layers),
                            { startActivity(Intent(requireContext(), RoutingProfilesActivity::class.java)) },
                        )
                    }
                } else {
                    RoutingRules(padding, current, rulesList, ::onRulesEvent) {
                        RoutingTop(globalMode, ::setGlobalMode)
                    }
                }
            }
            behavior.Dialog()
            if (resetting) {
                ConfirmDialog(stringResource(R.string.route_reset), stringResource(R.string.route_reset_message), stringResource(R.string.route_reset), { resetting = false }, ::resetRules)
            }
            restoringOwn?.let { name ->
                ConfirmDialog(stringResource(R.string.route_rules_use), stringResource(R.string.route_rules_mine_restore_message, name), stringResource(R.string.route_rules_use), { restoringOwn = null }) { useSet(0L) }
            }
        }
    }

    @Composable
    private fun RouteMenu(glass: GlassHost?, onReset: () -> Unit) {
        var open by remember { mutableStateOf(false) }
        Box {
            BarButton(R.drawable.ic_more_vert, stringResource(R.string.more_options), { open = true }, glass = glass)
            DropdownMenu(open, { open = false }) {
                DropdownMenuItem({ Text(stringResource(R.string.route_reset)) }, {
                    open = false
                    onReset()
                })
            }
        }
    }

    // A running VPN takes it on Apply, in the drawer's Apply bar (ServiceReload): no message to replace an Undo.
    private fun setGlobalMode(on: Boolean) {
        DataStore.globalMode = on
    }

    private fun resetRules() {
        runOnDefaultDispatcher {
            ProfileDatabase.rulesDao.reset()
            DataStore.rulesFirstCreate = false
            onMainDispatcher { reload() }
        }
    }

    private fun onTesterEvent(event: TesterEvent) {
        when (event) {
            is TesterEvent.Probe -> {
                probe = event.text
                test()
            }

            // Search on the keyboard means done typing: the rule that catches it comes into view.
            TesterEvent.Search -> if (testing == null) showMatch() else showMatchWhenAnswered = true

            TesterEvent.ShowMatch -> showMatch()

            is TesterEvent.PickSet -> {
                if (event.id == shownSet) return
                // A removal waiting for undo belongs to the rules on screen: it is committed before they change.
                undoManager.commitNow()
                shownSet = event.id
                reload()
            }
        }
    }

    private fun onRulesEvent(event: RulesEvent) {
        when (event) {
            is RulesEvent.Open -> if (ui.opens(event.rule, event.listed, event.used)) openRule(event.index, event.rule)

            is RulesEvent.Enable -> enable(event.id, event.on)

            is RulesEvent.Move -> move(event.id, event.to)

            RulesEvent.MoveDone -> commitMove()

            // By id: a row swiped away can have moved meanwhile.
            is RulesEvent.Remove -> {
                val index = ui.editableIndex(event.id) ?: return
                val row = ui.rows[index]
                pendingRemovals += row.rule.id
                ui = ui.removed(row.rule.id)
                test()
                undoManager.remove(index to row)
            }

            RulesEvent.Add -> startActivity(Intent(requireContext(), RouteSettingsActivity::class.java))

            // A subscription's rules come alone; back to My rules, a profile of the user's that saved settings restores them
            // too, which is asked first.
            RulesEvent.UseSet -> {
                val id = ui.listed ?: return
                if (id != 0L) return useSet(id)
                lifecycleScope.launch {
                    val own = withContext(Dispatchers.Default) { RoutingProfiles.ownProfile() }
                    if (own?.restoresSettings == true) restoringOwn = own.name else useSet(0L)
                }
            }
        }
    }

    // The table is replaced before the switch records which set is in use, so the list reads both again after it.
    private fun useSet(id: Long) {
        // The screen's writes, a removal committed on the way to this tab too, come before the switch saves the rules.
        write {
            if (id == 0L) RoutingProfiles.switchToOwn() else RoutingProfiles.switchTo(id)
            onMainDispatcher { reload() }
        }
    }

    // A rule of the table opens by its id, one of a set not in use by its place in that set and its hash.
    private fun openRule(index: Int, rule: RuleEntity) {
        val current = ui
        val intent = Intent(requireContext(), RouteSettingsActivity::class.java).putExtra(RouteSettingsActivity.EXTRA_READ_ONLY, !current.editable)
        if (current.live) {
            intent.putExtra(RouteSettingsActivity.EXTRA_ROUTE_ID, rule.id)
        } else {
            intent.putExtra(RouteSettingsActivity.EXTRA_RULE_SET, current.listed ?: return)
                .putExtra(RouteSettingsActivity.EXTRA_RULE_INDEX, index)
                .putExtra(RouteSettingsActivity.EXTRA_RULE_HASH, rule.hashCode())
        }
        startActivity(intent)
    }

    private fun enable(id: Long, on: Boolean) {
        ui = ui.enabled(id, on) ?: return
        test()
        // Only the switch: a move written meanwhile keeps its order.
        write {
            ProfileDatabase.rulesDao.updateEnabled(id, on)
            ServiceReload.changed()
        }
    }

    // [id] takes the place of [toId] (RoutingUi.moved); the rules whose order numbers changed are written on the drop.
    private fun move(id: Long, toId: Long) {
        val before = ui.rows.associate { it.rule.id to it.rule.userOrder }
        ui = ui.moved(id, toId) ?: return
        for (row in ui.rows) if (row.rule.userOrder != before[row.rule.id]) moved[row.rule.id] = row.rule
        // The answer named rules by their places: it goes until the drop asks again.
        testing?.cancel()
        show(null)
    }

    private fun commitMove() {
        if (moved.isEmpty()) return
        val rules = moved.values.toList()
        moved.clear()
        test()
        write {
            // Only the order: a switch flipped meanwhile is written on its own and stays.
            ProfileDatabase.instance.runInTransaction(Runnable { rules.forEach { ProfileDatabase.rulesDao.updateOrder(it.id, it.userOrder) } })
            ServiceReload.changed()
        }
    }

    private val removals = object : UndoSnackbarManager.Interface<RuleRow> {
        override fun undo(actions: List<Pair<Int, RuleRow>>) {
            pendingRemovals -= actions.map { it.second.rule.id }.toSet()
            // The rows come back as stored now (an edit made while they waited shows), read with the rest, which tests
            // them again. My rules no longer on show (a set switched elsewhere): they come back with them.
            if (ui.editable) reload()
        }

        override fun commit(actions: List<Pair<Int, RuleRow>>) {
            val rules = actions.map { it.second.rule }
            write {
                ProfileManager.deleteRules(rules)
                onMainDispatcher { pendingRemovals -= rules.map { it.id }.toSet() }
            }
        }
    }

    /**
     * Reads the sets and the shown one's rules again; a newer read replaces one still running, and one begun before the
     * rows changed, on screen or by the table, is read again.
     */
    private fun reload() {
        val context = context ?: return
        val wanted = shownSet
        val at = ui.generation
        loading?.cancel()
        loading = lifecycleScope.launch {
            // The screen's own writes land first.
            writes?.join()
            val read = withContext(Dispatchers.Default) {
                val profiles = RoutingProfiles.list()
                val used = profiles.firstOrNull { it.id == RoutingProfiles.activeId && it.source.isNotEmpty() }?.id ?: 0L
                val found = listOf(RuleSet(0L, context.getString(R.string.route_rules_mine))) +
                    profiles.filter { it.source.isNotEmpty() }.map { profile ->
                        val group = profile.source.substringAfter(':').toLongOrNull()?.let { ProfileDatabase.groupDao.getById(it) }
                        RuleSet(profile.id, group?.displayName() ?: profile.name)
                    }
                val shown = wanted?.takeIf { id -> found.any { it.id == id } } ?: used
                val rules = if (shown == used) ProfileManager.getRules() else RoutingProfiles.storedRules(shown)
                RoutingUi(found, shown, used, rules.map { it.row(context) }, loaded = true)
            }
            val current = ui
            val fresh = current.read(if (read.live) read.copy(rows = read.rows.filter { it.rule.id !in pendingRemovals }) else read, at) ?: return@launch reload()
            // Showing the screen again reads everything again: an unchanged read leaves the list as it is.
            val unchanged = current.loaded && fresh.used == current.used && fresh.listed == current.listed && fresh.sets == current.sets &&
                fresh.rows.map { it.words() } == current.rows.map { it.words() }
            if (unchanged) {
                // Settings read by the tester may have changed elsewhere.
                if (probe.isNotBlank()) test()
                return@launch
            }
            shownSet = fresh.listed
            ui = fresh
            test()
        }
    }

    private fun RuleEntity.row(context: Context) = RuleRow(this, RuleWords.title(context, this), RuleWords.summary(context, this), RuleWords.outbound(context, outbound), RuleWords.outboundColor(context, outbound))

    // A change to the rules table shows only while the tab shows the set in use; the service needs it either way.
    private val rules = object : ProfileManager.RuleListener {
        override suspend fun onAdd(rule: RuleEntity) {
            val row = rule.row(context ?: return)
            onMainDispatcher {
                if (!isAdded) return@onMainDispatcher
                ui = ui.added(row)
                if (ui.live) test()
                ServiceReload.changed()
            }
        }

        override suspend fun onUpdated(rule: RuleEntity) {
            val row = rule.row(context ?: return)
            onMainDispatcher {
                if (!isAdded) return@onMainDispatcher
                val shown = ui.rows.any { it.rule.id == rule.id }
                ui = ui.updated(row)
                // One waiting for Undo stays away until it ends; the stored edit waits for Apply either way.
                if (ui.live && shown) test()
                ServiceReload.changed()
            }
        }

        override suspend fun onRemoved(ruleId: Long) = onMainDispatcher {
            if (!isAdded) return@onMainDispatcher
            ui = ui.removed(ruleId)
            if (ui.live) test()
            ServiceReload.changed()
        }

        // The whole table was replaced, by a routing profile or a reset: read it again.
        override suspend fun onCleared() = onMainDispatcher {
            reload()
            ServiceReload.changed()
        }
    }

    /** Asks the tester about what the field holds, a moment after typing stops. */
    private fun test() {
        testing?.cancel()
        val text = probe.trim()
        val current = ui
        val context = context
        if (text.isEmpty() || !current.live || context == null) return show(null)
        testing = lifecycleScope.launch {
            delay(TYPING)
            show(withContext(Dispatchers.Default) { ask(context, text, current.rows) })
        }
    }

    private fun show(result: Tested?) {
        testing = null
        // The fade runs down the list from the first rule in view.
        val first = (list?.firstVisibleItemIndex ?: 0) - HEAD
        ui = ui.copy(tested = result?.copy(firstVisible = first.coerceAtLeast(0)))
        if (showMatchWhenAnswered) {
            showMatchWhenAnswered = false
            showMatch()
        }
    }

    private fun showMatch() {
        val decision = ui.tested?.answer?.decision ?: return
        val index = when (decision) {
            is RouteDecision.Rule -> decision.index
            is RouteDecision.TailcatName -> 0
            else -> ui.rows.size
        }
        // In the composition's scope: scrolling runs on its frame clock.
        scrolls?.launch { list?.animateScrollToItem(index + HEAD) }
    }

    private companion object {
        const val PROBE = "probe"
        const val OPTIONS = "options"
        const val RESTORING_OWN = "restoringOwn"
        const val EDITING = "editing"
        const val TYPING = 250L
    }
}

/** Routing options: the routing settings' page, by its row in global_preferences.xml. */
internal const val ROUTING_OPTIONS = "screen_route"

/** A rule and its words, made off the main thread. */
@Immutable
class RuleRow(val rule: RuleEntity, val title: String, val summary: String, val destination: String, @param:ColorInt val color: Int) {
    /** What the row shows, to tell whether a fresh read changed it. */
    fun words() = listOf(rule, title, summary, destination, color)

    fun with(rule: RuleEntity) = RuleRow(rule, title, summary, destination, color)
}

/** A tab: My rules (id 0) or the rules a subscription brought, under its routing profile's id. */
@Immutable
data class RuleSet(val id: Long, val name: String)

/**
 * The tester's answer and its words, made off the main thread. [verdicts] has the line under each rule; [firstVisible]
 * is the first rule in view when it came, which the fade starts from.
 */
@Immutable
data class Tested(val answer: RouteAnswer?, val destination: String?, @param:ColorInt val color: Int, val by: String, val notes: String?, val verdicts: List<String?>, val firstVisible: Int = 0)

/**
 * What the Routing screen shows: the [sets] (tabs), the one [listed] and the one [used], the listed set's [rows] once
 * [loaded], and the tester's answer. Only the set in use is [live] (the tester checks it), and only My rules in use are
 * [editable]. Rows change by rule id, as the place a row was shown at may hold another by the time a change comes;
 * [generation] counts the changes, so a read of the table begun before one does not replace it.
 */
@Immutable
data class RoutingUi(
    val sets: List<RuleSet> = emptyList(),
    val listed: Long? = null,
    val used: Long = 0L,
    val rows: List<RuleRow> = emptyList(),
    val loaded: Boolean = false,
    val tested: Tested? = null,
    val generation: Int = 0,
) {
    val live get() = listed == used
    val editable get() = live && used == 0L

    /**
     * The line under the rules when none decides anything: there are none, or all are off (the default rules start off),
     * so everything goes where the fallback card says; null while there are rules on, or before the first read.
     */
    val emptyNote: Int? get() = when {
        !loaded -> null
        rows.isEmpty() -> R.string.route_empty
        rows.none { it.rule.enabled } -> R.string.route_none_enabled
        else -> null
    }

    /**
     * Where the rule [id] is, while it shows and can change; null otherwise. Only one set can change, My rules in use, so
     * an action from a row of it finds the set it came from or nothing.
     */
    fun editableIndex(id: Long) = rows.indexOfFirst { it.rule.id == id }.takeIf { it >= 0 && editable }

    /** These [rows] in place of the shown ones, counted as a change. */
    fun changed(rows: List<RuleRow>) = copy(rows = rows, generation = generation + 1)

    /** The rule [id] switched [on]; null when it does not show to change, or already is. */
    fun enabled(id: Long, on: Boolean): RoutingUi? {
        val index = editableIndex(id) ?: return null
        val row = rows[index].takeIf { it.rule.enabled != on } ?: return null
        return changed(rows.toMutableList().also { it[index] = row.with(row.rule.copy(enabled = on)) })
    }

    /**
     * The rule [id] in the place of the rule [to]; null when either does not show to change. The places keep their order
     * numbers, so the rule takes the one where it lands and those it passes shift by one; equal numbers (an imported
     * profile can hold them) could not tell the new order, so each place gets at least one more than the place before.
     */
    fun moved(id: Long, to: Long): RoutingUi? {
        val from = editableIndex(id) ?: return null
        val target = editableIndex(to) ?: return null
        if (from == target) return null
        val orders = rows.map { it.rule.userOrder }.runningReduce { previous, order -> maxOf(order, previous + 1) }
        val moved = rows.toMutableList().apply { add(target, removeAt(from)) }
        return changed(moved.mapIndexed { i, row -> if (row.rule.userOrder == orders[i]) row else row.with(row.rule.copy(userOrder = orders[i])) })
    }

    // The table's changes show only with the set in use, and count either way.

    /** A rule added to the table, at the end; a read that already brought it keeps its row, which may be newer. */
    fun added(row: RuleRow) = changed(if (live && rows.none { it.rule.id == row.rule.id }) rows + row else rows)

    /** A rule changed in the table, in place of its row; one not shown stays away. */
    fun updated(row: RuleRow) = changed(if (live) rows.map { if (it.rule.id == row.rule.id) row else it } else rows)

    /** The rule [id] gone from the table, or removed on screen. */
    fun removed(id: Long) = changed(if (live) rows.filter { it.rule.id != id } else rows)

    /**
     * Whether a tap on [rule], shown in the set [listed] while [used] was in use, opens it: the same set shows still,
     * and a rule of the table has an id (without one the editor would start a new rule).
     */
    fun opens(rule: RuleEntity, listed: Long?, used: Long) = listed == this.listed && used == this.used && (!live || rule.id != 0L)

    /** [read], begun at generation [at], to show in place of this; null when the rows changed since, so it is read again. */
    fun read(read: RoutingUi, at: Int): RoutingUi? = read.copy(tested = tested, generation = generation).takeIf { generation == at }
}

/** What the tester under the bar asks its host to do. */
sealed interface TesterEvent {
    data class Probe(val text: String) : TesterEvent
    data object Search : TesterEvent
    data object ShowMatch : TesterEvent
    data class PickSet(val id: Long) : TesterEvent
}

/** What the rules list asks its host to do, with the rule a row showed: its place may hold another by then. */
sealed interface RulesEvent {
    /** [rule], at [index] of the set [listed] while [used] was in use. */
    data class Open(val index: Int, val rule: RuleEntity, val listed: Long?, val used: Long) : RulesEvent
    data class Enable(val id: Long, val on: Boolean) : RulesEvent

    /** The rule [id] takes the place of the rule [to]. */
    data class Move(val id: Long, val to: Long) : RulesEvent
    data object MoveDone : RulesEvent
    data class Remove(val id: Long) : RulesEvent
    data object Add : RulesEvent
    data object UseSet : RulesEvent
}

/** Where the tester's [text] goes with [rows], in words; call off the main thread. */
internal fun ask(context: Context, text: String, rows: List<RuleRow>): Tested {
    val (probe, app) = RouteChecks.probe(text) ?: return Tested(null, null, 0, context.getString(R.string.route_test_nothing, text), null, emptyList())
    // Most traffic is TCP; UDP gets a note when it goes elsewhere, as QUIC does past a rule that blocks it.
    val tester = RouteChecks.tester()
    val rules = rows.map { it.rule }
    val answer = tester.test(rules, probe.copy(network = "tcp"))
    val overUdp = tester.test(rules, probe.copy(network = "udp")).decision
    val (destination, color) = destination(context, answer.decision, rows)
    val by = when (val decision = answer.decision) {
        is RouteDecision.Rule -> context.getString(R.string.route_answer_rule, decision.index + 1, rows[decision.index].title)
        is RouteDecision.TailcatName -> RuleWords.tailcat(context, decision.outcome, app.orEmpty(), "")
        RouteDecision.Dns -> context.getString(R.string.route_answer_dns)
        RouteDecision.BlockedApp -> context.getString(R.string.route_answer_app_blocked)
        RouteDecision.AppOutsideVpn -> context.getString(R.string.route_answer_app_outside)
        RouteDecision.LocalOutsideVpn -> context.getString(R.string.route_answer_local_outside)
        RouteDecision.GlobalMode -> context.getString(R.string.route_answer_global)
        RouteDecision.LocalNetwork -> context.getString(R.string.route_answer_local)
        RouteDecision.Proxy -> context.getString(R.string.route_answer_proxy)
    }
    val udp = overUdp.takeIf { it != answer.decision }?.let { decision ->
        val (where, _) = destination(context, decision, rows)
        if (decision is RouteDecision.Rule) {
            context.getString(R.string.route_answer_udp_rule, where, decision.index + 1)
        } else {
            context.getString(R.string.route_answer_udp, where)
        }
    }
    // Earlier rules that might still catch it first are marked on their rows; the answer counts them.
    val doubts = answer.verdicts.count { it is RouteVerdict.CatchesIf || it is RouteVerdict.Unknown }
    // A rule to a Tailcat profile sends only its apps; for an app, server.tailcat comes before every rule.
    val tailcat = (answer.decision as? RouteDecision.Rule)?.let { decision ->
        decision.tailcat?.let { RuleWords.tailcat(context, it, app ?: RuleWords.apps(context, rules[decision.index].packages), rows[decision.index].title) }
    }
    // Uncertainty first: the answer holds only if the earlier rules marked on their rows don't catch it.
    val notes = listOfNotNull(
        doubts.takeIf { it > 0 }?.let { context.resources.getQuantityString(R.plurals.route_answer_doubts, it, it) },
        app?.let { context.getString(R.string.route_test_app, it) },
        tailcat,
        answer.server?.let { RuleWords.tailcat(context, it, app.orEmpty(), "") },
        udp,
        if (DataStore.configurationStore.getString(FIREWALL_POLICY) != null) context.getString(R.string.firewall_route_preview) else null,
        context.getString(R.string.route_answer_preview),
    )
    val verdicts = answer.verdicts.map { verdict ->
        when (verdict) {
            RouteVerdict.Catches -> context.getString(R.string.route_verdict_catches)
            is RouteVerdict.CatchesIf -> context.getString(R.string.route_verdict_maybe, RuleWords.conditions(context, verdict.conditions))
            is RouteVerdict.Unknown -> context.getString(R.string.route_verdict_unknown, RuleWords.unknown(context, verdict.reason))
            RouteVerdict.Passes, null -> null
        }
    }
    return Tested(answer, destination, color, by, notes.joinToString("\n").ifEmpty { null }, verdicts)
}

/** Where [decision] sends traffic, in words and in the destination's color. */
private fun destination(context: Context, decision: RouteDecision, rows: List<RuleRow>): Pair<String, Int> {
    val direct = RuleWords.outboundColor(context, -1L)
    val refused = RuleWords.outbound(context, -2L) to RuleWords.outboundColor(context, -2L)
    val unknown = context.getString(R.string.route_destination_unknown) to context.getColorAttr(android.R.attr.textColorSecondary)
    return when (decision) {
        is RouteDecision.Rule -> when {
            decision.tailcat?.decided == false -> unknown
            decision.tailcat?.refused == true -> refused
            else -> rows[decision.index].destination to rows[decision.index].color
        }

        is RouteDecision.TailcatName -> when (val outcome = decision.outcome) {
            is TailcatOutcome.Allowed -> RuleWords.outbound(context, outcome.profileId) to RuleWords.outboundColor(context, outcome.profileId)
            is TailcatOutcome.OnlyItsApps -> outcome.profileIds.joinToString(", ") { RuleWords.outbound(context, it) } to RuleWords.outboundColor(context, 1L)
            else -> if (outcome.decided) refused else unknown
        }

        RouteDecision.BlockedApp -> refused

        RouteDecision.Dns -> context.getString(R.string.route_destination_dns) to context.getColorAttr(android.R.attr.textColorSecondary)

        RouteDecision.AppOutsideVpn, RouteDecision.LocalOutsideVpn -> context.getString(R.string.route_destination_outside_vpn) to direct

        RouteDecision.LocalNetwork -> RuleWords.outbound(context, -1L) to direct

        RouteDecision.GlobalMode, RouteDecision.Proxy -> RuleWords.outbound(context, 0L) to RuleWords.outboundColor(context, 0L)
    }
}

/** A single tab strip: settings, My rules and each subscription. Selecting a tab never activates a rule set. */
@Composable
fun RoutingTabs(ui: RoutingUi, options: Boolean, glass: GlassHost?, onSelect: (RuleSet?) -> Unit) {
    val selected = if (options) 0 else ui.sets.indexOfFirst { it.id == ui.listed } + 1
    val pane = if (glass != null) Modifier.padding(horizontal = 8.dp, vertical = 4.dp).glassPane(glass, CircleShape) { 0f } else Modifier
    PrimaryScrollableTabRow(
        selected,
        pane.testTag(ROUTE_TABS),
        containerColor = Color.Transparent,
        edgePadding = 16.dp,
        divider = {},
    ) {
        Tab(selected == 0, { onSelect(null) }, text = { Text(stringResource(R.string.settings)) }, unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant)
        ui.sets.forEachIndexed { index, set ->
            Tab(index + 1 == selected, { onSelect(set) }, text = { Text(set.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }, unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The tester stays above the list so a tap on the answer can bring the matching rule into view. */
@Composable
fun RoutingTester(ui: RoutingUi, probe: String, glass: GlassHost?, onEvent: (TesterEvent) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        if (!ui.live) return@Column
        val keyboard = LocalSoftwareKeyboardController.current
        val field = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)
        val label = @Composable { Text(stringResource(R.string.route_test_hint)) }
        val placeholder = @Composable { Text(stringResource(R.string.route_test_placeholder), maxLines = 1, overflow = TextOverflow.Ellipsis) }
        val leading = @Composable { Icon(painterResource(R.drawable.ic_manage_search), null) }
        val trailing = if (probe.isEmpty()) {
            null
        } else {
            @Composable {
                IconButton({ onEvent(TesterEvent.Probe("")) }) { Icon(painterResource(R.drawable.ic_close), stringResource(androidx.appcompat.R.string.abc_searchview_description_clear)) }
            }
        }
        val keys = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Search)
        val actions = KeyboardActions(onSearch = {
            keyboard?.hide()
            onEvent(TesterEvent.Search)
        })
        if (glass != null) {
            // The field floats as a glass capsule over the rules: no box or underline of its own.
            val clear = Color.Transparent
            TextField(
                probe,
                { onEvent(TesterEvent.Probe(it)) },
                field.glassPane(glass, RoundedCornerShape(28.dp)) { 0f }.testTag(ROUTE_PROBE),
                label = label,
                placeholder = placeholder,
                leadingIcon = leading,
                trailingIcon = trailing,
                singleLine = true,
                keyboardOptions = keys,
                keyboardActions = actions,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = clear,
                    unfocusedContainerColor = clear,
                    focusedIndicatorColor = clear,
                    unfocusedIndicatorColor = clear,
                ),
            )
        } else {
            OutlinedTextField(
                probe,
                { onEvent(TesterEvent.Probe(it)) },
                field.testTag(ROUTE_PROBE),
                label = label,
                placeholder = placeholder,
                leadingIcon = leading,
                trailingIcon = trailing,
                singleLine = true,
                keyboardOptions = keys,
                keyboardActions = actions,
            )
        }
        val answer = lastShown(ui.tested)
        AnimatedVisibility(ui.tested != null, enter = DETAILS_IN, exit = DETAILS_OUT) { answer?.let { Answer(it, onEvent) } }
    }
}

// Read out when it changes: the answer is the point of typing. An answer brings its deciding rule into view, and
// TalkBack says so; "nothing called that" leads nowhere. A long one scrolls, so the rules keep room in a short window.
@Composable
private fun Answer(tested: Tested, onEvent: (TesterEvent) -> Unit) {
    val leads = tested.answer != null
    Column(
        Modifier.fillMaxWidth().heightIn(min = 48.dp, max = 168.dp).verticalScroll(rememberScrollState()).testTag(ROUTE_ANSWER)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .then(if (leads) Modifier.clickable(onClickLabel = stringResource(R.string.route_answer_show)) { onEvent(TesterEvent.ShowMatch) } else Modifier)
            .padding(horizontal = 20.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            tested.destination?.let {
                DestinationLabel(it, Color(tested.color), Modifier.testTag(ROUTE_ANSWER_DESTINATION), large = true)
                Spacer(Modifier.width(12.dp))
            }
            Text(tested.by, Modifier.weight(1f).testTag(ROUTE_ANSWER_BY), style = MaterialTheme.typography.bodyMedium)
        }
        tested.notes?.let {
            Text(it, Modifier.padding(top = 6.dp).testTag(ROUTE_ANSWER_NOTES), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun RoutingTop(globalMode: Boolean, onGlobalMode: (Boolean) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.route_intro), Modifier.padding(horizontal = 12.dp, vertical = 4.dp).testTag(ROUTE_INTRO), style = MaterialTheme.typography.bodyMedium)
        TrafficCard(globalMode, onGlobalMode)
    }
}

/** Global mode, which decides where traffic goes before any rule. */
@Composable
fun TrafficCard(globalMode: Boolean, onGlobalMode: (Boolean) -> Unit) {
    HighlightCard(Modifier.testTag(ROUTE_TRAFFIC)) {
        SwitchRow(stringResource(R.string.global_mode), stringResource(R.string.global_mode_summary), painterResource(R.drawable.ic_public), globalMode, onGlobalMode)
    }
}

/**
 * The rules list: [content] first (RoutingTop), then for a set not in use or not the user's own a line
 * saying whose rules these are, the rules in order, and below them Add rule and where everything else goes.
 */
@Composable
fun RoutingRules(padding: PaddingValues, ui: RoutingUi, list: LazyListState, onEvent: (RulesEvent) -> Unit, content: @Composable () -> Unit) {
    val event by rememberUpdatedState(onEvent)
    // The rule being dragged is keyed by its id: only My rules in use move.
    val reorder = rememberListReorder(list, RULE) { id, to -> event(RulesEvent.Move(id, to)) }
    fun keyOf(index: Int, row: RuleRow): Any = if (ui.live) row.rule.id else "set $index"

    LazyColumn(
        Modifier.fillMaxSize().testTag(ROUTE_LIST),
        list,
        PaddingValues(start = 8.dp, top = padding.calculateTopPadding() + 4.dp, end = 8.dp, bottom = padding.calculateBottomPadding() + 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "top", contentType = "top") { content() }
        item(key = "notice", contentType = "notice") { if (ui.loaded && !ui.editable) RulesNotice(ui, onEvent) }
        itemsIndexed(ui.rows, { index, row -> keyOf(index, row) }, { _, _ -> RULE }) { index, row ->
            val key = keyOf(index, row)
            // Kept from one composition to the next, so a change elsewhere in the list leaves this card alone.
            val drag = remember(key, ui.editable, reorder) {
                if (ui.editable) {
                    Modifier.pointerInput(key) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = { reorder.start(key) },
                            onDrag = { change, amount ->
                                change.consume()
                                reorder.dragBy(amount.y)
                            },
                            onDragEnd = {
                                reorder.stop()
                                event(RulesEvent.MoveDone)
                            },
                            onDragCancel = {
                                reorder.stop()
                                event(RulesEvent.MoveDone)
                            },
                        )
                    }
                } else {
                    Modifier
                }
            }
            val place = if (reorder.dragged == key) Modifier.lifted(reorder) else Modifier.animateItem()
            RuleCard(index, row, ui.tested, ui.editable, ui.listed, ui.used, ui.rows.getOrNull(index - 1)?.rule?.id, ui.rows.getOrNull(index + 1)?.rule?.id, place.then(drag), onEvent)
        }
        item(key = "end", contentType = "end") { RulesEnd(ui, onEvent) }
    }
}

/** Whose rules a tab shows, whether they are in use and, for a subscription's, that its servers keep rules of their own. */
@Composable
private fun RulesNotice(ui: RoutingUi, onEvent: (RulesEvent) -> Unit) {
    val name = ui.sets.firstOrNull { it.id == ui.listed }?.name
    val usedName = ui.sets.firstOrNull { it.id == ui.used }?.name
    HighlightCard(Modifier.testTag(ROUTE_NOTICE)) {
        Column(Modifier.padding(16.dp)) {
            val text = when {
                ui.listed == 0L -> stringResource(R.string.route_rules_mine_unused, usedName.orEmpty())
                ui.live -> stringResource(R.string.route_rules_from_used, name.orEmpty())
                ui.used != 0L -> stringResource(R.string.route_rules_from_unused_other, name.orEmpty(), usedName.orEmpty())
                else -> stringResource(R.string.route_rules_from_unused, name.orEmpty())
            }
            Text(text, Modifier.testTag(ROUTE_NOTICE_TEXT), style = MaterialTheme.typography.bodyMedium)
            if (ui.listed != 0L) {
                Text(
                    stringResource(R.string.route_rules_server, name.orEmpty()),
                    Modifier.padding(top = 8.dp).testTag(ROUTE_SERVER_NOTE),
                    MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (!ui.live) {
                FilledTonalButton({ onEvent(RulesEvent.UseSet) }, Modifier.align(Alignment.End).padding(top = 8.dp)) { Text(stringResource(R.string.route_rules_use)) }
            }
        }
    }
}

/**
 * A rule: its place in the order, what it catches, where that goes, and its switch. Against the tester's answer the
 * rules it passes fade, one after another down the list as the core reads them, and the one that catches it lights up.
 * A screen reader hears it whole, and moves it to the place of the rule [up] or [down] or removes it through actions
 * where a finger drags or swipes it.
 */
@Composable
private fun RuleCard(
    index: Int,
    row: RuleRow,
    answered: Tested?,
    editable: Boolean,
    listed: Long?,
    used: Long,
    up: Long?,
    down: Long?,
    modifier: Modifier,
    onEvent: (RulesEvent) -> Unit,
) {
    val tested = answered?.takeIf { it.answer != null }
    val decision = tested?.answer?.decision
    val matched = decision is RouteDecision.Rule && decision.index == index
    val verdict = tested?.verdicts?.getOrNull(index)
    val delay = (index - (tested?.firstVisible ?: 0)).coerceIn(0, MAX_STAGGER) * STAGGER
    val strength = animateFloatAsState(if (tested == null || matched || verdict != null) 1f else PASSED_ALPHA, tween(FADE, delay), label = "passed")
    // Read as the card is drawn: the fade draws it again without composing it.
    val fade = Modifier.graphicsLayer { alpha = strength.value }
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    val off = stringResource(R.string.route_rule_off)
    val spoken = when {
        tested == null -> null
        matched -> stringResource(R.string.route_verdict_catches)
        verdict != null -> verdict
        decision is RouteDecision.Rule && index > decision.index -> stringResource(R.string.route_verdict_not_reached)
        decision is RouteDecision.TailcatName || decision == RouteDecision.BlockedApp -> stringResource(R.string.route_verdict_not_reached)
        else -> stringResource(R.string.route_verdict_passes)
    }
    val description = listOfNotNull(
        stringResource(R.string.route_rule_description, index + 1, row.title, row.summary, row.destination),
        off.takeIf { !row.rule.enabled },
        spoken,
    ).joinToString(". ")
    val moveUp = stringResource(R.string.move_up)
    val moveDown = stringResource(R.string.move_down)
    val remove = stringResource(R.string.delete)
    val actions = if (editable) {
        fun moveTo(label: String, neighbor: Long?) = neighbor?.let {
            CustomAccessibilityAction(label) {
                onEvent(RulesEvent.Move(row.rule.id, it))
                onEvent(RulesEvent.MoveDone)
                true
            }
        }
        listOfNotNull(
            moveTo(moveUp, up),
            moveTo(moveDown, down),
            CustomAccessibilityAction(remove) {
                onEvent(RulesEvent.Remove(row.rule.id))
                true
            },
        )
    } else {
        emptyList()
    }
    SwipeAway(editable, { onEvent(RulesEvent.Remove(row.rule.id)) }, modifier) {
        HighlightCard(
            Modifier.testTag(ROUTE_RULE).semantics {
                contentDescription = description
                customActions = actions
            },
            lit = matched,
            delay = delay,
            onClick = { onEvent(RulesEvent.Open(index, row.rule, listed, used)) },
        ) {
            Column(Modifier.padding(start = 16.dp, top = 8.dp, end = 12.dp, bottom = 12.dp)) {
                Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(fade.size(28.dp).border(1.dp, MaterialTheme.colorScheme.outline, CircleShape).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
                        Text((index + 1).toString(), color = secondary, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                    Text(
                        row.title,
                        Modifier.weight(1f).padding(start = 16.dp).then(fade).clearAndSetSemantics {},
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Switch(
                        row.rule.enabled,
                        { onEvent(RulesEvent.Enable(row.rule.id, it)) },
                        Modifier.padding(start = 8.dp).semantics { contentDescription = row.title },
                        enabled = editable,
                    )
                }
                Row(Modifier.padding(start = 44.dp).then(fade).clearAndSetSemantics {}, verticalAlignment = Alignment.CenterVertically) {
                    Text(row.summary, Modifier.weight(1f), secondary, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.width(8.dp))
                    // An off rule still says where it would send traffic, in gray beside Off, so the colored labels are the
                    // rules at work.
                    if (row.rule.enabled) {
                        DestinationLabel(row.destination, Color(row.color), pop = matched, after = delay)
                    } else {
                        DestinationLabel(row.destination, secondary)
                        Spacer(Modifier.width(4.dp))
                        DestinationLabel(off, secondary)
                    }
                }
                verdict?.let {
                    Text(
                        it,
                        Modifier.padding(start = 44.dp, top = 6.dp).then(fade).clearAndSetSemantics {},
                        if (matched) MaterialTheme.colorScheme.primary else secondary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

/**
 * Below the rules: a line when there are none or none is on, Add rule, where traffic that no rule catches ends up, and
 * what Direct means.
 */
@Composable
private fun RulesEnd(ui: RoutingUi, onEvent: (RulesEvent) -> Unit) {
    val decision = ui.tested?.answer?.decision
    val matched = decision == RouteDecision.Proxy || decision == RouteDecision.GlobalMode
    val catches = stringResource(R.string.route_verdict_catches)
    val delay = (ui.rows.size - (ui.tested?.firstVisible ?: 0)).coerceIn(0, MAX_STAGGER) * STAGGER
    Column {
        ui.emptyNote?.let {
            Text(stringResource(it), Modifier.padding(start = 12.dp, top = 12.dp, end = 12.dp).testTag(ROUTE_NONE), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        if (ui.editable) {
            TextButton({ onEvent(RulesEvent.Add) }, Modifier.padding(vertical = 4.dp)) {
                Icon(painterResource(R.drawable.ic_add_road), null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.route_add))
            }
        }
        HighlightCard(Modifier.testTag(ROUTE_FALLBACK).semantics(mergeDescendants = true) { if (matched) stateDescription = catches }, lit = matched, delay = delay) {
            Row(Modifier.heightIn(min = 72.dp).padding(start = 16.dp, top = 12.dp, end = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_router), null, Modifier.size(28.dp).padding(2.dp), MaterialTheme.colorScheme.onSurfaceVariant)
                Column(Modifier.weight(1f).padding(start = 16.dp)) {
                    Text(stringResource(R.string.route_fallback_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.route_fallback_summary), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.width(8.dp))
                val context = LocalContext.current
                DestinationLabel(RuleWords.outbound(context, 0L), Color(RuleWords.outboundColor(context, 0L)))
            }
        }
        Text(stringResource(R.string.route_direct_note), Modifier.padding(start = 12.dp, top = 8.dp, end = 12.dp), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

/** Where a rule sends traffic: a small label in the destination's color. [pop] swells it once, as the answer's rule. */
@Composable
private fun DestinationLabel(text: String, color: Color, modifier: Modifier = Modifier, large: Boolean = false, pop: Boolean = false, after: Int = 0) {
    val scale = remember { Animatable(1f) }
    LaunchedEffect(pop) {
        if (!pop) return@LaunchedEffect scale.snapTo(1f)
        delay((after + FADE).toLong())
        scale.animateTo(POP, tween(FADE))
        scale.animateTo(1f, tween(FADE))
    }
    Box(
        modifier.graphicsLayer {
            scaleX = scale.value
            scaleY = scale.value
        }.sizeIn(minHeight = if (large) 32.dp else 24.dp, maxWidth = if (large) 160.dp else 128.dp)
            .background(color.copy(alpha = 0x1F / 255f), RoundedCornerShape(8.dp))
            .padding(horizontal = if (large) 12.dp else 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = color, style = if (large) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// The settings and the rules give way to each other as the drawer's screens do (MainShell), without the scale.
private fun pageFade() = ContentTransform(fadeIn(tween(140, 60, EaseOutExpo)), fadeOut(tween(60, easing = EaseInExpo)), sizeTransform = null)

// Items above the rules: the top (RoutingTop) and the notice.
private const val HEAD = 2
private const val RULE = "rule"

// The fade runs down the list the way the core reads it, one row after another.
private const val FADE = 160
private const val STAGGER = 24
private const val MAX_STAGGER = 10
private const val POP = 1.12f
private const val PASSED_ALPHA = 0.38f

/** Test tags of the Routing screen. */
const val ROUTE_LIST = "route_list"
const val ROUTE_TABS = "route_tabs"
const val ROUTE_PROBE = "route_probe"
const val ROUTE_ANSWER = "route_answer"
const val ROUTE_ANSWER_DESTINATION = "route_answer_destination"
const val ROUTE_ANSWER_BY = "route_answer_by"
const val ROUTE_ANSWER_NOTES = "route_answer_notes"
const val ROUTE_TRAFFIC = "route_traffic"
const val ROUTE_INTRO = "route_intro"
const val ROUTE_NONE = "route_none"
const val ROUTE_NOTICE = "route_notice"
const val ROUTE_NOTICE_TEXT = "route_notice_text"
const val ROUTE_SERVER_NOTE = "route_server_note"
const val ROUTE_RULE = "route_rule"
const val ROUTE_FALLBACK = "route_fallback"
