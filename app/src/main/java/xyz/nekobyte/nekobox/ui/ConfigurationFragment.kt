package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.activity.result.component1
import androidx.activity.result.component2
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.EaseInExpo
import androidx.compose.animation.core.EaseOutExpo
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import libcore.Libcore
import xyz.nekobyte.nekobox.GroupLayout
import xyz.nekobyte.nekobox.GroupOrder
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.Protocols
import xyz.nekobyte.nekobox.Protocols.getProtocolColor
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.TrafficData
import xyz.nekobyte.nekobox.bg.AppUpdates
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.localTitle
import xyz.nekobyte.nekobox.bg.proto.LeaseBusyException
import xyz.nekobyte.nekobox.bg.proto.UrlTest
import xyz.nekobyte.nekobox.bg.proto.canCheckProfile
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProfileTestResult
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.preference.OnPreferenceDataStoreChangeListener
import xyz.nekobyte.nekobox.database.preference.RoomPreferenceDataStore
import xyz.nekobyte.nekobox.databinding.LayoutPasteProxiesBinding
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.ProxyLines
import xyz.nekobyte.nekobox.fmt.internal.ChainBean
import xyz.nekobyte.nekobox.fmt.internal.chainContains
import xyz.nekobyte.nekobox.fmt.internal.chainHopRefusal
import xyz.nekobyte.nekobox.fmt.internal.chainHops
import xyz.nekobyte.nekobox.fmt.toUniversalLink
import xyz.nekobyte.nekobox.group.GroupUpdater
import xyz.nekobyte.nekobox.group.ImportPreview
import xyz.nekobyte.nekobox.group.ImportReport
import xyz.nekobyte.nekobox.group.MullvadRelays
import xyz.nekobyte.nekobox.group.RawUpdater
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.MAX_IMPORT_BYTES
import xyz.nekobyte.nekobox.ktx.SubscriptionFoundException
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.getColorAttr
import xyz.nekobyte.nekobox.ktx.onDefaultDispatcher
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.readBytesBounded
import xyz.nekobyte.nekobox.ktx.readTextBounded
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ktx.runOnLifecycleDispatcher
import xyz.nekobyte.nekobox.ktx.runOnMainDispatcher
import xyz.nekobyte.nekobox.ktx.showAllowingStateLoss
import xyz.nekobyte.nekobox.net.ConnectionProbes
import xyz.nekobyte.nekobox.plugin.PluginManager
import xyz.nekobyte.nekobox.proxy.anytls.AnyTLSSettingsActivity
import xyz.nekobyte.nekobox.proxy.config.ConfigSettingActivity
import xyz.nekobyte.nekobox.proxy.shadowtls.ShadowTLSSettingsActivity
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.ChoiceDialog
import xyz.nekobyte.nekobox.ui.compose.ChoiceRow
import xyz.nekobyte.nekobox.ui.compose.ConfirmDialog
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.GlassHost
import xyz.nekobyte.nekobox.ui.compose.NekoDialog
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.TextDialog
import xyz.nekobyte.nekobox.ui.compose.glassPane
import xyz.nekobyte.nekobox.ui.profile.AmneziaWGSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.ChainSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.HttpSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.HysteriaSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.JuicitySettingsActivity
import xyz.nekobyte.nekobox.ui.profile.MieruSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.NaiveSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.SSHSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.ShadowsocksRSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.ShadowsocksSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.SnellSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.SocksSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.TailscaleSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.TrojanSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.TuicSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.VMessSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.WireGuardSettingsActivity
import xyz.nekobyte.nekobox.widget.QRCodeDialog
import xyz.nekobyte.nekobox.widget.SubscriptionQrDialog
import xyz.nekobyte.nekobox.widget.UndoSnackbarManager
import xyz.nekobyte.nekobox.widget.subscriptionLink
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import kotlin.math.abs

/**
 * Home: the profiles of every group, a tab each. As a picker ([select]) it returns the profile tapped; as the
 * Proxies screen ([proxies], see ProxiesFragment) it shows only the lists of proxies, which Home leaves out. Home leaves
 * Tailcat profiles to the Tailcat screen; a picker lists what its activity offers.
 */
open class ConfigurationFragment @JvmOverloads constructor(
    override val select: Boolean = false,
    val selectedItem: ProxyEntity? = null,
    val titleRes: Int = 0,
    override val proxies: Boolean = false,
) : ComposeToolbarFragment(),
    PageHost,
    OnPreferenceDataStoreChangeListener {

    interface SelectCallback {
        fun returnProfile(profileId: Long)

        /** Whether the picker lists [profile]. */
        fun offers(profile: ProxyEntity) = true
    }

    private companion object {
        const val KEY_EXIT_PROXY_BASE = "exitProxyBase"
        const val KEY_THROUGH_LIST = "throughList"
        const val KEY_EXPORTING_PROFILE = "exportingProfile"

        // What a checked proxy's connection reports about itself, its address among it.
        const val EXIT_TRACE = "https://www.cloudflare.com/cdn-cgi/trace"
        const val MAX_SEARCH_RESULTS = 500
    }

    override val title get() = when {
        select -> titleRes
        proxies -> R.string.menu_proxies
        else -> R.string.menu_home
    }

    override val alwaysShowAddress by lazy { DataStore.alwaysShowAddress }

    // Recent as this screen's lists show it: another screen can turn it off or on meanwhile.
    private var recentsShown = DataStore.recentsOn

    override val keepsAlive get() = true

    // They show over Home and the Proxies screen whatever the setting (MainActivity.fitBottomBar); a picker has none.
    override val showsBottomBar get() = !select

    override fun current() = super.current() && alwaysShowAddress == DataStore.alwaysShowAddress && recentsShown == DataStore.recentsOn

    /** Whether this screen has a tab for [group]: Home the servers, the Proxies screen the proxy lists, a picker both. */
    internal fun shows(group: ProxyGroup) = select || (group.type == GroupType.PROXIES) == proxies

    override val selectedItemId get() = selectedItem?.id

    override fun offers(profile: ProxyEntity) = if (select) (activity as? SelectCallback)?.offers(profile) != false else profile.type != ProxyEntity.TYPE_TAILCAT

    // The tab this screen opens on: Home's group, the Proxies screen's list.
    private var openGroupId: Long
        get() = if (proxies) DataStore.selectedProxyList else DataStore.selectedGroup
        set(value) {
            if (proxies) DataStore.selectedProxyList = value else DataStore.selectedGroup = value
        }

    // The tabs: the groups this screen shows, Favorites first while it holds a profile.
    private var tabs by mutableStateOf<List<ProxyGroup>>(emptyList())
    private var tabsLoaded by mutableStateOf(false)

    // The tab on screen once the pager settles, and a move of the pager asked for by the screen.
    private var shownTab by mutableIntStateOf(0)
    private var tabRequest by mutableStateOf<TabRequest?>(null)

    private class TabRequest(val index: Int, val tapped: Boolean)

    private fun openTab() = tabs.getOrNull(shownTab)

    /** The group of the tab on screen, read on the main thread; 0 on Favorites or without a tab. */
    private fun tabGroupId() = openTab()?.id?.takeIf { it > 0L } ?: 0L

    private val favoritesShown get() = openTab()?.id == FAVORITES_GROUP_ID

    // The pages composed now, by group id, and their grids.
    private val pages = HashMap<Long, ProfilePage>()
    private val grids = HashMap<Long, LazyGridState>()

    // A profile to show once its group's page is there.
    private val pendingJumps = HashMap<Long, Long>()

    // Counts layout and list changes the pages follow.
    private var layouts by mutableIntStateOf(0)
    private var rebuilds by mutableIntStateOf(0)

    private var dialog by mutableStateOf<HomeDialog?>(null)

    // What a screen reader is told of the last selection made here.
    private var selectedAnnouncement by mutableStateOf("")

    // Feedback while a removal waits for its Undo would take its place and commit it: it shows once the Undo has ended.
    private var held: CharSequence? = null

    private fun say(text: CharSequence) {
        if (undoManager?.waiting == true) held = text else snackbar(text).show()
    }

    // Once no removal waits for its Undo any more.
    private fun sayHeld() {
        if (undoManager?.waiting == true) return
        val text = held ?: return
        held = null
        if (isAdded) snackbar(text).show()
    }

    /** A profile taken off a page while its removal waits for Undo, with the page (group or Favorites) it left. */
    private class Removal(val page: Long, val profile: ProxyEntity)

    // Removals waiting for their Undo, by profile id. The screen holds them, not a page: a page let go meanwhile (a tab
    // far away, a jump from search) neither commits nor forgets them, and a page built again leaves them out.
    private val pendingRemovals = HashSet<Long>()
    private var undoManager: UndoSnackbarManager<Removal>? = null

    private fun undo() = undoManager ?: UndoSnackbarManager(requireActivity() as ThemedActivity, removals).also { undoManager = it }

    override fun isPendingRemoval(profileId: Long) = profileId in pendingRemovals

    private val removals = object : UndoSnackbarManager.Interface<Removal> {
        override fun undo(actions: List<Pair<Int, Removal>>) {
            val back = actions.map { it.second }
            pendingRemovals -= back.map { it.profile.id }.toSet()
            // Every page on show reads again: each left out every removal still waiting when it read, whichever page it
            // came from (a batch can span the group's page and Favorites).
            pages.values.forEach { it.reread() }
            // A search under way left it out too.
            search.query?.takeIf { it.isNotBlank() }?.let(::searchAllGroups)
            sayHeld()
        }

        // Not tied to the screen: leaving it does not stop a removal whose Undo ran out.
        override fun commit(actions: List<Pair<Int, Removal>>) {
            sayHeld()
            val removed = actions.map { it.second }
            val ids = removed.map { it.profile.id }.toSet()
            val (unpinned, deleted) = removed.partition { it.page == FAVORITES_GROUP_ID }
            runOnDefaultDispatcher {
                // Removing from Favorites unpins the profile; it stays in its group, which drops its star.
                if (unpinned.isNotEmpty()) {
                    val pins = unpinned.map { it.profile.id }.toSet()
                    DataStore.updateFavoriteProfiles { it - pins }
                }
                val failed = try {
                    for (removal in deleted) ProfileManager.deleteProfile(removal.profile.groupId, removal.profile.id)
                    false
                } catch (e: Exception) {
                    Logs.w(e)
                    true
                }
                onMainDispatcher {
                    pendingRemovals -= ids
                    // Unpinned ones show again when pinned again; a failed deletion brings its rows back.
                    if (failed) pages.values.forEach { it.reread() }
                }
                if (unpinned.isNotEmpty()) {
                    GroupManager.postReload(FAVORITES_GROUP_ID)
                    for (removal in unpinned) ProfileManager.postUpdate(removal.profile.id, noTraffic = true)
                }
            }
        }
    }
    private var adding by mutableStateOf(false)
    private var updateBanner by mutableStateOf<String?>(null)
    private var bannerRefresh: Job? = null

    // A pasted query may be a share link. Keep it through recreation, never in the saved state.
    class ProfileSearch : ViewModel() {
        var query by mutableStateOf<String?>(null)

        @VisibleForTesting
        internal var debounce: suspend () -> Unit = { delay(150) }
    }

    private val search by lazy { ViewModelProvider(this)[ProfileSearch::class.java] }
    private var searchResults by mutableStateOf<List<SearchResult>?>(null)
    private var searchJob: Job? = null

    private var selectedProfileSnapshot = 0L
    private var currentProfileSnapshot = 0L
    private var serviceStartedSnapshot = false
    private var connectingSnapshot = false

    private fun syncProfileState() {
        val selectedProfile = selectedItem?.id ?: DataStore.selectedProxy
        val local = DnsSettings.local
        val currentProfile = if (local) 0L else DataStore.currentProfile
        val serviceStarted = DataStore.serviceState.started
        val connecting = !local && DataStore.serviceState == BaseService.State.Connecting
        if (
            selectedProfileSnapshot == selectedProfile &&
            currentProfileSnapshot == currentProfile &&
            serviceStartedSnapshot == serviceStarted &&
            connectingSnapshot == connecting
        ) {
            return
        }

        val changedIds = setOf(
            selectedProfileSnapshot,
            currentProfileSnapshot,
            selectedProfile,
            currentProfile,
        ).filterTo(mutableSetOf()) { it > 0L }

        selectedProfileSnapshot = selectedProfile
        currentProfileSnapshot = currentProfile
        serviceStartedSnapshot = serviceStarted
        connectingSnapshot = connecting

        if (changedIds.isEmpty()) return
        pages.values.forEach { it.refreshProfileState(changedIds) }
    }

    internal fun refreshProfileState() {
        runOnMainDispatcher { syncProfileState() }
    }

    override fun selectedProfile() = selectedProfileSnapshot

    override fun isRunningProfile(profileId: Long) = serviceStartedSnapshot && currentProfileSnapshot == profileId

    /**
     * Whether the service is connecting to [profileId] right now: it starts the selected profile, and names it
     * current once up. A picker's selection is its own choice, so a picker shows no connection.
     */
    override fun isConnectingProfile(profileId: Long) = !select && connectingSnapshot && selectedProfileSnapshot == profileId

    /** The page of the tab on screen, once composed. */
    internal fun currentPage(): ProfilePage? = openTab()?.let { pages[it.id] }

    /** The page of [groupId], once composed. */
    internal fun pageOf(groupId: Long): ProfilePage? = pages[groupId]

    /** The tabs' names, in order. */
    internal val tabNames get() = tabs.map { it.displayName() }

    /** The tabs' group ids, in order; Favorites' is [FAVORITES_GROUP_ID]. */
    internal val tabIds get() = tabs.map { it.id }

    /** Shows the tab of [groupId]; false when this screen has none. */
    internal fun showGroup(groupId: Long): Boolean {
        val index = tabs.indexOfFirst { it.id == groupId }
        if (index < 0) return false
        showTab(index)
        return true
    }

    // Each page follows the layout, Favorites' own among them, when it changed on this screen or another.
    private fun followLayouts() {
        layouts++
    }

    // Recent or sections changed: every page puts its rows together again.
    private fun rebuildPages() {
        rebuilds++
    }

    // Favorites keeps a layout of its own; every other tab shares one.
    private fun layoutOf(groupId: Long) = if (groupId == FAVORITES_GROUP_ID) DataStore.favoritesLayoutMode else DataStore.groupLayoutMode

    // A page selects its group once it settles: a swipe that springs back changes nothing.
    private fun onTabSettled(index: Int) {
        shownTab = index
        val groupId = tabs.getOrNull(index)?.id ?: return
        if (groupId != FAVORITES_GROUP_ID && !select) openGroupId = groupId
    }

    private fun showTab(index: Int, tapped: Boolean = false) {
        if (index in tabs.indices) tabRequest = TabRequest(index, tapped)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            if (savedInstanceState.getBoolean(NEW_GROUP_OPEN)) dialog = HomeDialog.NewGroup
            exitProxyBaseId = savedInstanceState.getLong(KEY_EXIT_PROXY_BASE, 0L)
            throughListId = savedInstanceState.getLong(KEY_THROUGH_LIST, 0L)
            exportingProfile = savedInstanceState.getLong(KEY_EXPORTING_PROFILE, 0L)
        }
        syncProfileState()
        ProfileManager.addListener(tabListener)
        GroupManager.addListener(tabListener)
        DataStore.profileCacheStore.registerChangeListener(this)
        // A check that finishes while Home shows brings the banner up at once.
        DataStore.configurationStore.registerChangeListener(this)
        showUpdateBanner()
        reloadTabs()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(NEW_GROUP_OPEN, dialog == HomeDialog.NewGroup)
        outState.putLong(KEY_EXIT_PROXY_BASE, exitProxyBaseId)
        outState.putLong(KEY_THROUGH_LIST, throughListId)
        outState.putLong(KEY_EXPORTING_PROFILE, exportingProfile)
    }

    // Showing again: profiles, groups and layouts can change on other screens while this one stays hidden.
    override fun onResume() {
        super.onResume()
        followLayouts()
        // A check on another screen or in the background may have found a release meanwhile.
        showUpdateBanner()
        search.query?.takeIf { it.isNotBlank() }?.let(::searchAllGroups)
    }

    override fun onPause() {
        bannerRefresh?.cancel()
        super.onPause()
    }

    override fun onDestroy() {
        DataStore.profileCacheStore.unregisterChangeListener(this)
        DataStore.configurationStore.unregisterChangeListener(this)
        GroupManager.removeListener(tabListener)
        ProfileManager.removeListener(tabListener)
        super.onDestroy()
        // The removals still waiting go through, as the screen goes.
        undoManager?.flush()
    }

    private fun showUpdateBanner() {
        if (select || proxies) return
        bannerRefresh?.cancel()
        val now = System.currentTimeMillis()
        updateBanner = AppUpdates.bannerVersion(now)
        val remaining = AppUpdates.snoozeRemaining(now)
        if (isResumed && remaining > 0) {
            bannerRefresh = lifecycleScope.launch {
                delay(remaining)
                showUpdateBanner()
            }
        }
    }

    override fun onPreferenceDataStoreChanged(store: RoomPreferenceDataStore, key: String) {
        if (store == DataStore.configurationStore) {
            if (key == Key.UPDATE_AVAILABLE || key == Key.UPDATE_DISMISSED || key == Key.CHECK_UPDATES) runOnMainDispatcher { if (isAdded) showUpdateBanner() }
            return
        }
        if (key != Key.PROFILE_GROUP) return
        runOnMainDispatcher {
            val targetId = DataStore.editingGroup
            // Home leaves the Proxies screen's lists to it, and the other way round.
            val target = if (targetId > 0) onDefaultDispatcher { ProfileDatabase.groupDao.getById(targetId) } else null
            if (target == null || !shows(target) || !isAdded) return@runOnMainDispatcher
            if (targetId != openGroupId) openGroupId = targetId
            // Compared with the tab on screen: Home lives on under other screens, and whoever asks for a group may have
            // set selectedGroup already.
            if (targetId != openTab()?.id && !showGroup(targetId)) reloadTabs()
        }
    }

    @Composable
    override fun Screen(bottomRoom: Dp) {
        val searching = search.query != null
        val dnsMode by DnsSettings.modes.collectAsState(DnsSettings.mode)
        val local = dnsMode != DnsMode.PROFILE && !select
        ScreenBackHandler(searching) { closeSearch() }
        val pager = rememberPagerState(tabs.indexOfFirst { it.id == openGroupId }.coerceAtLeast(0)) { tabs.size }
        LaunchedEffect(tabRequest) {
            val request = tabRequest ?: return@LaunchedEffect
            // A tapped tab next to the open one slides in, as a swipe brings it; every other move is made at once.
            if (request.tapped && abs(request.index - pager.currentPage) == 1) {
                pager.animateScrollToPage(request.index, animationSpec = tween(250, easing = EaseOutExpo))
            } else {
                pager.scrollToPage(request.index)
            }
        }
        LaunchedEffect(pager) { snapshotFlow { pager.settledPage }.collect { if (it in tabs.indices) onTabSettled(it) } }
        NekoScaffold(
            title = stringResource(title),
            onOpenDrawer = ::openDrawer,
            // A picker is a window of its own, without the connect button.
            bottomRoom = if (select) 0.dp else bottomRoom,
            onUp = if (select) ({ requireActivity().finish() }) else null,
            upIcon = R.drawable.ic_close,
            upDescription = stringResource(R.string.close),
            titleContent = { if (searching) SearchField() else ScreenTitle() },
            actions = { glass ->
                if (!select) {
                    if (!searching) BarButton(R.drawable.ic_search, stringResource(android.R.string.search_go), { search.query = "" }, glass = glass)
                    BarButton(R.drawable.ic_add, stringResource(R.string.add), { adding = true }, glass = glass)
                    HomeMenu(glass)
                }
            },
            pinned = if (local) {
                { glass ->
                    Column {
                        TextButton({ (activity as? MainActivity)?.show(Destination.Dns) }, Modifier.fillMaxWidth()) {
                            Text(dnsMode.localTitle())
                        }
                        if (!searching && tabs.isNotEmpty()) Pinned(pager.currentPage, glass)
                    }
                }
            } else if (searching || tabs.isEmpty()) {
                null
            } else {
                ({ glass -> Pinned(pager.currentPage, glass) })
            },
            liveGlass = !select,
        ) { padding ->
            // A restored search must cover the grid even before the first results arrive.
            val covered = !search.query.isNullOrBlank()
            val cover = if (covered) {
                Modifier.clearAndSetSemantics {}.focusProperties { onEnter = { cancelFocusChange() } }.focusGroup()
            } else {
                Modifier
            }
            if (proxies && tabsLoaded && tabs.isEmpty()) {
                // The Proxies screen without a list says what goes there and starts one.
                Box(cover) { ProxiesEmpty(padding) }
            } else {
                HorizontalPager(
                    pager,
                    Modifier.fillMaxSize().then(cover),
                    beyondViewportPageCount = 1,
                    // A sideways swipe moves between the groups, except in the profile picker and while searching.
                    userScrollEnabled = !select && !searching,
                    key = { tabs.getOrNull(it)?.id ?: it },
                ) { index -> tabs.getOrNull(index)?.let { Page(it, padding) } }
            }
            // Search results cover the pages, which stay: a removal waiting for its Undo goes on waiting.
            if (covered) {
                Box(
                    Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).pointerInput(Unit) {
                        awaitPointerEventScope { while (true) awaitPointerEvent() }
                    },
                ) {
                    // The wait, nothing found or the results: each fades in over the one before.
                    AnimatedContent(
                        searchResults,
                        Modifier.fillMaxSize(),
                        transitionSpec = { fadeIn(tween(210, easing = EaseOutExpo)) togetherWith fadeOut(tween(90, easing = EaseInExpo)) },
                        label = "search",
                        contentKey = { it?.isEmpty() },
                    ) { results ->
                        if (results == null) SearchLoading(padding) else SearchResults(results, padding)
                    }
                }
            }
            // A screen reader hears a profile selected by a tap, without a message that would take an Undo's place.
            Box(
                Modifier.size(1.dp).semantics {
                    liveRegion = LiveRegionMode.Polite
                    contentDescription = selectedAnnouncement
                },
            )
            ShownDialog()
            if (adding) AddSheet()
            testShown?.let { TestProgressDialog(it) }
        }
    }

    // The title; a tap on it shows the selected profile, or the top of the list.
    @Composable
    private fun ScreenTitle() {
        val scope = rememberCoroutineScope()
        Box(
            Modifier.heightIn(min = 48.dp).clickable(onClickLabel = stringResource(R.string.show_selected_profile)) { onTitleTap(scope) },
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(stringResource(title), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    @Composable
    private fun SearchField() {
        val focus = remember { FocusRequester() }
        TextField(
            search.query.orEmpty(),
            {
                search.query = it
                searchAllGroups(it)
            },
            Modifier.fillMaxWidth().focusRequester(focus).testTag(HOME_SEARCH),
            placeholder = { Text(stringResource(R.string.search_profiles)) },
            singleLine = true,
            trailingIcon = {
                IconButton(::closeSearch) { Icon(painterResource(R.drawable.ic_close), stringResource(R.string.close)) }
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(),
            colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent),
        )
        LaunchedEffect(Unit) { focus.requestFocus() }
    }

    // A search that answers soon shows no indicator: it would only flash between two letters.
    @Composable
    private fun SearchLoading(padding: PaddingValues) {
        var slow by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            delay(300)
            slow = true
        }
        Box(Modifier.fillMaxSize().testTag(HOME_SEARCH_LOADING).padding(padding), contentAlignment = Alignment.Center) {
            if (slow) CircularProgressIndicator()
        }
    }

    @Composable
    private fun SearchResults(results: List<SearchResult>, padding: PaddingValues) {
        if (results.isEmpty()) return PageEmpty(stringResource(R.string.search_no_results), padding)
        LazyColumn(Modifier.fillMaxSize().testTag(HOME_SEARCH_RESULTS), contentPadding = padding) {
            items(results, { it.id }) { result ->
                Column(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable {
                        closeSearch()
                        jumpToProfile(result.id)
                    }.padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(result.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(result.detail, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }

    @Composable
    private fun ProxiesEmpty(padding: PaddingValues) {
        Column(Modifier.fillMaxSize().padding(padding).padding(32.dp).testTag(HOME_EMPTY), Arrangement.Center, Alignment.CenterHorizontally) {
            Text(stringResource(R.string.proxies_empty), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            TextButton(::pasteProxies, Modifier.padding(top = 8.dp)) { Text(stringResource(R.string.proxies_paste)) }
        }
    }

    // Under the bar: the group tabs with the picker of every group, and on Home the update banner.
    @OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
    @Composable
    private fun Pinned(current: Int, glass: GlassHost?) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)
                    .then(if (glass != null) Modifier.glassPane(glass, CircleShape) { 0f } else Modifier),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PrimaryScrollableTabRow(
                    current.coerceIn(0, (tabs.size - 1).coerceAtLeast(0)),
                    Modifier.weight(1f).testTag(HOME_TABS),
                    containerColor = Color.Transparent,
                    edgePadding = 8.dp,
                    divider = {},
                ) {
                    tabs.forEachIndexed { index, group ->
                        GroupTab(index, group, index == current)
                    }
                }
                // Lists every group; hidden while there is only one.
                if (tabs.size > 1) {
                    IconButton(::showGroupPicker, Modifier.testTag(HOME_GROUP_PICKER)) {
                        Icon(painterResource(R.drawable.ic_expand_more), stringResource(R.string.all_groups))
                    }
                }
            }
            // It names the release it offered until it has gone.
            var version by remember { mutableStateOf("") }
            updateBanner?.let { version = it }
            AnimatedVisibility(
                updateBanner != null,
                enter = expandVertically(tween(250, easing = EaseOutExpo)) + fadeIn(tween(200, 50, EaseOutExpo)),
                exit = shrinkVertically(tween(200, easing = EaseInExpo)) + fadeOut(tween(100, easing = EaseInExpo)),
            ) { UpdateBanner(version) }
        }
    }

    // A tab: a tap opens its group; holding it opens the group's menu.
    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun GroupTab(index: Int, group: ProxyGroup, selected: Boolean) {
        var menu by remember { mutableStateOf(false) }
        val menuLabel = stringResource(R.string.group_menu)
        Box {
            Text(
                group.displayName(),
                Modifier.heightIn(min = 48.dp)
                    .combinedClickable(
                        onClickLabel = null,
                        onLongClickLabel = menuLabel.takeIf { !select && group.id != FAVORITES_GROUP_ID },
                        onLongClick = if (select || group.id == FAVORITES_GROUP_ID) null else ({ menu = true }),
                    ) { showTab(index, tapped = true) }
                    .semantics {
                        role = Role.Tab
                        this.selected = selected
                    }
                    .padding(horizontal = 16.dp, vertical = 14.dp)
                    .testTag(HOME_TAB),
                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
            )
            GroupMenu(group, menu) { menu = false }
        }
    }

    @Composable
    private fun UpdateBanner(version: String) {
        var checking by remember { mutableStateOf(false) }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp).testTag(HOME_UPDATE_BANNER),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.app_update_available, version), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton({
                checking = true
                requireActivity().checkForUpdate { checking = false }
            }, enabled = !checking) { Text(stringResource(R.string.app_update_action)) }
            IconButton({
                AppUpdates.snooze(version)
            }) { Icon(painterResource(R.drawable.ic_close), stringResource(R.string.app_update_snooze)) }
        }
    }

    // The group's menu, on its tab; Favorites is no group and has none.
    @Composable
    private fun GroupMenu(group: ProxyGroup, open: Boolean, close: () -> Unit) = DropdownMenu(open, close) {
        // As the menu opened, so they stay as they are while it fades out.
        val entries = remember(group) { groupActions(group) }
        for (entry in entries) {
            if (entry == null) {
                HorizontalDivider()
                continue
            }
            DropdownMenuItem({ Text(stringResource(entry.first)) }, {
                if (open) {
                    close()
                    entry.second()
                }
            })
        }
    }

    private fun groupActions(group: ProxyGroup): List<Pair<Int, () -> Unit>?> = buildList<Pair<Int, () -> Unit>?> {
        if (group.type == GroupType.PROXIES) {
            add(
                R.string.proxies_connect_through to {
                    throughListId = group.id
                    selectThrough.launch(Intent(requireActivity(), ProfileSelectActivity::class.java))
                },
            )
            if (group.frontProxy > 0L) add(R.string.proxies_connect_directly to { setThrough(group.id, -1L) })
        } else {
            add(R.string.group_edit to { startActivity(Intent(requireContext(), GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, group.id)) })
        }
        if (group.type == GroupType.SUBSCRIPTION || MullvadRelays.isRelayList(group)) {
            add(
                R.string.group_update to {
                    if (MullvadRelays.isRelayList(group)) {
                        syncMullvad(loadingMullvad()) { MullvadRelays.update(group.id) }
                    } else {
                        runOnDefaultDispatcher { ProfileDatabase.groupDao.getById(group.id)?.let { GroupUpdater.startUpdate(it, true) } }
                    }
                },
            )
        }
        if (group.subscriptionLink() != null) add(R.string.subscription_share to { shareSubscription(group.id) })
        // The default group keeps its name and stays, as on the Groups screen. An update under way writes the group back
        // when it ends, over a new name, so neither is offered meanwhile.
        if (!group.ungrouped && group.id !in GroupUpdater.updating) {
            add((if (group.type == GroupType.PROXIES) R.string.proxies_rename_list else R.string.group_rename) to { dialog = HomeDialog.Rename(group) })
            // Removing comes last, apart from the rest.
            add(null)
            add((if (group.type == GroupType.PROXIES) R.string.proxies_delete_list else R.string.group_delete) to { confirmDeleteGroup(group) })
        }
    }

    // One tab's list, built when the pager shows or nears it and let go when it leaves.
    @Composable
    private fun Page(group: ProxyGroup, padding: PaddingValues) {
        val page = remember(group.id) {
            ProfilePage(group, this, lifecycleScope, { layoutOf(group.id) })
        }
        val grid = rememberLazyGridState()
        DisposableEffect(page) {
            pages[group.id] = page
            grids[group.id] = grid
            pendingJumps.remove(group.id)?.let(page::scrollToProfile)
            onDispose {
                pages.remove(group.id)
                grids.remove(group.id)
                page.dispose()
            }
        }
        val layout = layouts
        LaunchedEffect(layout) { page.followLayout() }
        val rebuild = rebuilds
        LaunchedEffect(rebuild) { if (rebuild > 0) page.rebuild() }
        if (page.loaded && page.rows.isEmpty()) {
            val empty = if (select) stringResource(R.string.profile_list_empty) else stringResource(R.string.profile_list_empty) + "\n\n" + stringResource(R.string.profile_list_empty_hint, stringResource(R.string.add))
            return PageEmpty(empty, padding)
        }
        ProfileList(page, padding, grid, proxies, select, ::menuOf, ::onProfileEvent)
    }

    // The active profile sits in another group, or Favorites is open: its group opens. Else the list shows it, or goes
    // back to its top when it shows already.
    private fun onTitleTap(scope: CoroutineScope) {
        val selected = selectedItem?.id ?: DataStore.selectedProxy
        val page = currentPage()
        val index = page?.indexOf(selected) ?: -1
        if (selected > 0L && (favoritesShown || index < 0)) return jumpToProfile(selected)
        val grid = openTab()?.let { grids[it.id] } ?: return
        scope.launch {
            val offscreen = index >= 0 && grid.layoutInfo.visibleItemsInfo.none { it.index == index }
            grid.animateScrollToItem(if (offscreen) index else 0)
        }
    }

    // Search covers every group; a result opens its group and scrolls to the profile.
    private fun searchAllGroups(query: String) {
        searchJob?.cancel()
        searchResults = null
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return
        searchJob = lifecycleScope.launch {
            search.debounce()
            // Rows waiting for their Undo are off the lists: search leaves them out too.
            val removing = pendingRemovals.toSet()
            val results = withContext(Dispatchers.IO) {
                val groups = ProfileDatabase.groupDao.allGroups().filter(::shows).associate { it.id to it.displayName() }
                ProfileDatabase.proxyDao.getAll().asSequence()
                    .filter { it.groupId in groups && offers(it) && it.id !in removing }
                    .filter { profile -> listOf(profile.displayName(), profile.displayType(), profile.displayAddress()).any { it.lowercase().contains(needle) } }
                    .take(MAX_SEARCH_RESULTS)
                    .map { SearchResult(it.id, it.displayName(), "${groups[it.groupId].orEmpty()} · ${it.displayType()}") }
                    .toList()
            }
            if (search.query != null) searchResults = results
        }
    }

    /** Whether the search field is open. */
    val searchOpen get() = search.query != null

    /** Whether the first group is on screen, with no group to its left. */
    val atFirstGroup get() = shownTab == 0

    internal override val canSwipeOpenDrawer get() = !select && !searchOpen && (tabs.isEmpty() || atFirstGroup)

    /** Closes the search if it is open; false when it was not. */
    fun closeSearch(): Boolean {
        if (search.query == null) return false
        searchJob?.cancel()
        search.query = null
        searchResults = null
        return true
    }

    // Opens the group that holds the profile and scrolls to it.
    private fun jumpToProfile(profileId: Long) {
        lifecycleScope.launch {
            val groupId = onDefaultDispatcher { ProfileDatabase.proxyDao.getById(profileId)?.groupId } ?: return@launch
            val index = tabs.indexOfFirst { it.id == groupId }
            if (index < 0) return@launch
            showTab(index)
            pages[groupId]?.scrollToProfile(profileId) ?: pendingJumps.put(groupId, profileId)
        }
    }

    // The stored link: the tab's copy can lag an edit of the group. A screen left meanwhile shows the card when it
    // comes back.
    private fun shareSubscription(groupId: Long) {
        lifecycleScope.launch {
            val stored = onDefaultDispatcher { ProfileDatabase.groupDao.getById(groupId) } ?: return@launch
            if (stored.subscriptionLink() == null) return@launch
            withResumed { SubscriptionQrDialog(stored.id, stored.displayName()).show(parentFragmentManager, null) }
        }
    }

    // A provider's title replaces only a placeholder name, so a name set here stays.
    private fun renameGroup(group: ProxyGroup, name: String) {
        if (name.isEmpty() || name == group.name) return
        // An update that started while the dialog was open would write its own copy back.
        if (group.id in GroupUpdater.updating) return snackbar(R.string.group_editor_wait_update).show()
        // The stored group, which an update may have changed since the tabs loaded.
        runOnDefaultDispatcher { GroupManager.updateGroup(group.id) { it.apply { this.name = name } } }
    }

    // As on the Groups screen: names the group and how many profiles go with it, and asks first.
    private fun confirmDeleteGroup(group: ProxyGroup) {
        lifecycleScope.launch {
            val count = onDefaultDispatcher { ProfileDatabase.proxyDao.countByGroup(group.id).toInt() }
            dialog = HomeDialog.DeleteGroup(group, count)
        }
    }

    private fun deleteGroup(group: ProxyGroup) {
        // An update may have started since the menu opened; it would write the group back.
        if (group.id in GroupUpdater.updating) return snackbar(R.string.group_wait_update).show()
        runOnDefaultDispatcher {
            try {
                GroupManager.deleteGroup(listOf(group))
            } catch (e: Exception) {
                // A Tailscale node in it runs, or its lease could not be taken: the group stays, whole.
                Logs.w(e)
                val message = if (e is LeaseBusyException) app.getString(R.string.tailscale_node_in_use) else e.readableMessage
                onMainDispatcher { if (isAdded) snackbar(message).show() }
            }
        }
    }

    // Each group with the facts its Groups row gives: profiles, traffic and when it ends.
    private fun showGroupPicker() {
        val groups = tabs
        val context = requireContext()
        lifecycleScope.launch {
            val rows = onDefaultDispatcher {
                val now = System.currentTimeMillis()
                groups.map { group ->
                    val count = if (group.id == FAVORITES_GROUP_ID) DataStore.favoriteProfiles.size else ProfileDatabase.proxyDao.countByGroup(group.id).toInt()
                    val quota = GroupWords.quota(group.subscription.takeIf { group.type == GroupType.SUBSCRIPTION })
                    val facts = listOfNotNull(
                        context.resources.getQuantityString(R.plurals.group_profiles, count, count),
                        GroupWords.traffic(context, quota),
                        GroupWords.ends(context, quota, now),
                    ).joinToString(" · ")
                    ChoiceRow(group.displayName(), facts)
                }
            }
            dialog = HomeDialog.Choice(getString(R.string.all_groups), rows, shownTab) { showTab(it) }
        }
    }

    // The tabs as stored: Favorites first while it holds a profile, the default group only while it holds profiles or is
    // alone, and the open group's tab on screen.
    private var tabReads = 0
    private var requestedTab: Long? = null

    /**
     * Reads the tabs again, with the tab of [open] on screen if it shows, else the open group's. Only the newest read is
     * shown: every change to the groups starts one, so an older read may miss a group added or still hold one removed.
     */
    private fun reloadTabs(open: Long? = null) {
        // Kept until a read shows: a newer read started meanwhile shows it instead.
        if (open != null) requestedTab = open
        val read = ++tabReads
        lifecycleScope.launch {
            var groups = onDefaultDispatcher { ArrayList(ProfileDatabase.groupDao.allGroups().filter(::shows)) }
            if (groups.isEmpty() && !proxies) {
                groups = onDefaultDispatcher {
                    ProfileDatabase.groupDao.createGroup(ProxyGroup(ungrouped = true))
                    ArrayList(ProfileDatabase.groupDao.allGroups().filter(::shows))
                }
            }
            val (shown, favorites, opened) = onDefaultDispatcher {
                groups.find { it.ungrouped }?.let {
                    if (groups.size > 1 && ProfileDatabase.proxyDao.countByGroup(it.id) == 0L) groups.remove(it)
                }
                // Favorites leads the tabs while it holds a profile, on the Proxies screen once there is a list to sit
                // beside; deleted profiles drop out of it.
                val favorites = DataStore.favoriteProfiles
                val live = ProfileDatabase.proxyDao.getEntities(favorites).filter(::offers).mapTo(HashSet()) { it.id }
                // Only pins known to be gone are dropped; one added meanwhile stays.
                val gone = favorites.toSet() - ProfileDatabase.proxyDao.getEntities(favorites).mapTo(HashSet()) { it.id }
                if (gone.isNotEmpty()) DataStore.updateFavoriteProfiles { it - gone }
                // The open group, which reads the groups when none is set yet.
                val opened = selectedItem?.groupId ?: if (proxies) DataStore.selectedProxyList else DataStore.currentGroupId()
                Triple(groups, live, opened)
            }
            if (read != tabReads) return@launch
            if (favorites.isNotEmpty() && (!proxies || shown.isNotEmpty())) shown.add(0, ProxyGroup(id = FAVORITES_GROUP_ID, name = app.getString(R.string.favorites)))
            val wasFavorites = favoritesShown
            val requested = requestedTab?.takeIf { id -> shown.any { it.id == id } }
            requestedTab = null
            // The open group as it is now, on the main thread: a tab settled while this read ran stays on screen.
            var wanted = requested ?: selectedItem?.groupId ?: openGroupId.takeIf { it > 0L } ?: opened
            var index = shown.indexOfFirst { it.id == wanted }
            if (index < 0) {
                index = shown.indexOfFirst { it.id != FAVORITES_GROUP_ID }
                wanted = shown.getOrNull(index)?.id ?: 0L
                if (wanted > 0L && openGroupId != wanted && !select) openGroupId = wanted
            }
            // An open Favorites tab stays open when its list changes.
            if (requested == null && wasFavorites && favorites.isNotEmpty()) index = 0
            tabs = shown
            tabsLoaded = true
            if (index >= 0) {
                shownTab = index
                showTab(index)
            }
        }
    }

    // Groups and profiles that come and go change the tabs.
    private val tabListener = object : ProfileManager.Listener, GroupManager.Listener {
        // The tabs are read again, the new group's on screen: a read under way may be older than it.
        override suspend fun groupAdd(group: ProxyGroup) {
            if (!shows(group)) return
            onMainDispatcher { reloadTabs(open = group.id) }
        }

        // Whether it shows yet or not: a read under way may hold it.
        override suspend fun groupRemoved(groupId: Long) = onMainDispatcher { reloadTabs() }

        // Keep the type current too: the menu reads it.
        override suspend fun groupUpdated(group: ProxyGroup) = onMainDispatcher {
            tabs = tabs.map { if (it.id == group.id) group else it }
        }

        override suspend fun groupUpdated(groupId: Long) = onMainDispatcher {
            if (groupId == FAVORITES_GROUP_ID || tabs.none { it.id == groupId }) reloadTabs()
        }

        override suspend fun onAdd(profile: ProxyEntity) {
            if (tabs.any { it.id == profile.groupId }) return
            if (ProfileDatabase.groupDao.getById(profile.groupId)?.let(::shows) != true) return
            onMainDispatcher {
                if (!select) openGroupId = profile.groupId
                reloadTabs()
            }
        }

        override suspend fun onUpdated(data: TrafficData) = Unit

        override suspend fun onUpdated(profile: ProxyEntity, noTraffic: Boolean) = Unit

        override suspend fun onRemoved(groupId: Long, profileId: Long) {
            val group = tabs.find { it.id == groupId } ?: return
            if (group.ungrouped && ProfileDatabase.proxyDao.countByGroup(groupId) == 0L) onMainDispatcher { reloadTabs() }
        }
    }

    // ⋮: what acts on the open list. Its parts open one at a time in its place: the tests, sorting and layout, clean-up.
    @Composable
    private fun HomeMenu(glass: GlassHost?) {
        var open by remember { mutableStateOf(false) }
        var part by remember { mutableStateOf<MenuPart?>(null) }
        Box {
            Box(Modifier.testTag(HOME_MENU)) {
                BarButton(R.drawable.ic_more_vert, stringResource(R.string.more_options), {
                    part = null
                    open = true
                }, glass = glass)
            }
            DropdownMenu(open, { open = false }) {
                val close = { open = false }
                fun item(text: Int, action: () -> Unit) = MenuEntry(text, action)
                when (part) {
                    null -> {
                        val group = openTab()
                        val favorites = favoritesShown
                        if (!favorites) MenuItem(stringResource(if (proxies) R.string.proxies_check else R.string.connection_test)) { part = MenuPart.Test }
                        MenuItem(stringResource(if (favorites) R.string.favorites_layout else R.string.sort_and_layout)) { part = MenuPart.Sort }
                        if (!favorites) MenuItem(stringResource(R.string.clean_up)) { part = MenuPart.CleanUp }
                        if (!proxies && group?.type == GroupType.SUBSCRIPTION) {
                            MenuItem(stringResource(R.string.update_current_subscription)) {
                                close()
                                updateOpenSubscription()
                            }
                        }
                        if (!proxies && group?.subscriptionLink() != null) {
                            MenuItem(stringResource(R.string.subscription_share)) {
                                close()
                                shareSubscription(tabGroupId())
                            }
                        }
                        if (!proxies) {
                            MenuItem(stringResource(R.string.action_add_exit_proxy)) {
                                close()
                                addExitProxy()
                            }
                        }
                        if (!favorites) {
                            MenuItem(stringResource(if (DataStore.recentsOn) R.string.recents_turn_off else R.string.recents_turn_on)) {
                                close()
                                // Off forgets every pick at once; lists drop their Recent, or show it again.
                                DataStore.turnRecents(!DataStore.recentsOn)
                                recentsShown = DataStore.recentsOn
                                rebuildPages()
                            }
                        }
                    }

                    MenuPart.Test -> {
                        MenuItem(stringResource(if (proxies) R.string.proxies_check else R.string.connection_test_url_test)) {
                            close()
                            urlTest()
                        }
                        MenuItem(stringResource(R.string.connection_test_tcp_ping)) {
                            close()
                            pingTest(false)
                        }
                        MenuItem(stringResource(R.string.connection_test_icmp_ping)) {
                            close()
                            pingTest(true)
                        }
                    }

                    MenuPart.Sort -> SortAndLayout(close)

                    MenuPart.CleanUp -> {
                        for (entry in listOf(
                            item(R.string.connection_test_clear_results) { clearResults() },
                            item(R.string.clear_traffic_statistics) { clearTraffic() },
                            item(R.string.remove_duplicate) { removeDuplicates() },
                            item(R.string.connection_test_delete_unavailable) { removeUnavailable() },
                        )) {
                            MenuItem(stringResource(entry.text)) {
                                close()
                                entry.action()
                            }
                        }
                    }
                }
            }
        }
    }

    private enum class MenuPart { Test, Sort, CleanUp }

    private class MenuEntry(val text: Int, val action: () -> Unit)

    @Composable
    private fun MenuItem(text: String, onClick: () -> Unit) = DropdownMenuItem({ Text(text) }, onClick)

    // The order and layout of the open list, and sections; Favorites has neither order nor sections, only its layout.
    @Composable
    private fun SortAndLayout(close: () -> Unit) {
        val page = currentPage()
        val favorites = favoritesShown
        if (!favorites) {
            val order = page?.group?.order ?: openTab()?.order ?: GroupOrder.ORIGIN
            for ((value, text) in listOf(GroupOrder.ORIGIN to R.string.group_order_origin, GroupOrder.BY_NAME to R.string.group_order_by_name, GroupOrder.BY_DELAY to R.string.group_order_by_delay)) {
                DropdownMenuItem({ Text(stringResource(text)) }, {
                    close()
                    setOrder(value)
                }, Modifier.semantics { selected = order == value }, leadingIcon = { RadioButton(order == value, null) })
            }
            HorizontalDivider()
        }
        val layout = layoutOf(openTab()?.id ?: 0L)
        for ((value, text) in listOf(GroupLayout.COMPACT to R.string.layout_compact, GroupLayout.CARDS to R.string.layout_single_column, GroupLayout.TWO_COLUMNS to R.string.layout_double_column)) {
            DropdownMenuItem({ Text(stringResource(text)) }, {
                close()
                // Favorites' own layout, even one it showed already, or every other tab's; then the pages whose layout
                // changed are made again.
                DataStore.changeLayout(favorites, value) { if (isAdded) followLayouts() }
            }, Modifier.semantics { selected = layout == value }, leadingIcon = { RadioButton(layout == value, null) })
        }
        if (!favorites) {
            HorizontalDivider()
            val sections = DataStore.profileSections
            DropdownMenuItem({ Text(stringResource(R.string.profile_sections)) }, {
                close()
                DataStore.profileSections = !sections
                rebuildPages()
            }, Modifier.semantics { selected = sections }, leadingIcon = { Checkbox(sections, null) })
        }
    }

    private fun setOrder(order: Int) {
        val groupId = tabGroupId()
        if (groupId <= 0L) return
        // Onto the stored row: the tab's copy lacks a list's first hop, exit and server list.
        runOnDefaultDispatcher { GroupManager.updateGroup(groupId) { it.takeIf { it.order != order }?.apply { this.order = order } } }
    }

    /** Updates the subscription of the open group as selected now; never follows a later tab switch. */
    internal fun updateOpenSubscription() {
        // An unset selection uses the default group.
        val groupId = DataStore.configurationStore.getLong(Key.PROFILE_GROUP)?.takeIf { it > 0L }
        runOnLifecycleDispatcher {
            val group = if (groupId == null) {
                ProfileDatabase.groupDao.allGroups().firstOrNull()
            } else {
                ProfileDatabase.groupDao.getById(groupId)
            }
            if (group?.type != GroupType.SUBSCRIPTION) {
                onMainDispatcher { snackbar(R.string.group_not_subscription).show() }
            } else {
                GroupUpdater.startUpdate(group, true)
            }
        }
    }

    private fun clearTraffic() {
        val groupId = tabGroupId()
        runOnDefaultDispatcher { ProfileManager.clearTraffic(groupId, ::offers) }
    }

    private fun clearResults() {
        val groupId = tabGroupId()
        runOnDefaultDispatcher { ProfileManager.clearTestResults(groupId, ::offers) }
    }

    // The list's profiles as it shows them: Home leaves Tailcat profiles out.
    private fun listed(groupId: Long) = ProfileDatabase.proxyDao.getByGroup(groupId).filter(::offers)

    private fun removeUnavailable() {
        val groupId = tabGroupId()
        lifecycleScope.launch {
            // Status 0 is untested, 1 available; the rest failed their last test.
            val failed = onDefaultDispatcher { listed(groupId).filter { it.status != 0 && it.status != 1 } }
            confirmRemove(failed, R.string.no_unavailable_profiles)
        }
    }

    private fun removeDuplicates() {
        val groupId = tabGroupId()
        lifecycleScope.launch {
            val duplicates = onDefaultDispatcher {
                val seen = HashSet<Protocols.Deduplication>()
                listed(groupId).filterNot { seen.add(Protocols.Deduplication(it.requireBean())) }
            }
            confirmRemove(duplicates, R.string.no_duplicate_profiles)
        }
    }

    private fun addExitProxy() {
        exitProxyBaseId = DataStore.selectedProxy
        if (exitProxyBaseId <= 0L) {
            snackbar(R.string.profile_empty).show()
        } else {
            selectExitProxy.launch(Intent(requireActivity(), ProfileSelectActivity::class.java))
        }
    }

    // +: the ways to add here. Home: scan, paste, a file, a new profile of a type, a group. The Proxies screen: its own.
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun AddSheet() {
        val close = { adding = false }
        val sheet = rememberModalBottomSheetState()
        val scope = rememberCoroutineScope()
        var picked by remember { mutableStateOf(false) }
        val entries: List<Pair<Int, () -> Unit>> = if (proxies) {
            listOf(
                R.string.proxies_paste to ::pasteProxies,
                R.string.proxies_mullvad to ::pickMullvadProxies,
                R.string.proxies_new_socks to { newProfile(SocksSettingsActivity::class.java) },
                R.string.proxies_new_http to { newProfile(HttpSettingsActivity::class.java) },
                R.string.proxies_new_list to { dialog = HomeDialog.NewProxyList },
            )
        } else {
            listOf(
                R.string.add_profile_methods_scan_qr_code to { startActivity(Intent(requireContext(), ScannerActivity::class.java)) },
                R.string.action_import to ::importClipboard,
                R.string.action_import_file to { startFilesForResult(importFile, "*/*") },
                R.string.profile_new to { dialog = HomeDialog.NewProfile },
                R.string.group_create to { dialog = HomeDialog.NewGroup },
            )
        }
        ModalBottomSheet(close, Modifier.testTag(HOME_ADD_SHEET), sheet) {
            Column(Modifier.navigationBarsPadding().padding(bottom = 16.dp)) {
                for ((text, action) in entries) {
                    Text(
                        stringResource(text),
                        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable {
                            if (picked) return@clickable
                            picked = true
                            // At once: the sheet slides away meanwhile.
                            action()
                            scope.launch { sheet.hide() }.invokeOnCompletion { close() }
                        }.padding(horizontal = 24.dp, vertical = 16.dp),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
        }
    }

    private fun importClipboard() {
        val text = NekoBox.getClipboardText()
        if (text.isBlank()) return snackbar(getString(R.string.clipboard_empty)).show()
        runOnDefaultDispatcher {
            try {
                val report = ImportReport()
                val parsed = RawUpdater.parseImport(text, report = report)
                if (parsed == null) {
                    onMainDispatcher { if (isAdded) snackbar(report.reasons.firstOrNull() ?: getString(R.string.no_proxies_found_in_clipboard)).show() }
                } else {
                    confirmImport(ImportPreview.of(parsed), parsed.proxies)
                }
            } catch (e: SubscriptionFoundException) {
                onMainDispatcher {
                    if (!isAdded) return@onMainDispatcher
                    if (e.link.startsWith("sn://")) {
                        (requireActivity() as MainActivity).importSubscription(e.link.toUri())
                    } else {
                        val subscriptionLink = Uri.parse(e.link).getQueryParameter("url") ?: e.link
                        startActivity(Intent(requireContext(), GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_GROUP_SUBSCRIPTION_LINK, subscriptionLink))
                    }
                }
            } catch (e: Exception) {
                Logs.w(e)
                onMainDispatcher { if (isAdded) snackbar(e.readableMessage).show() }
            }
        }
    }

    @Composable
    private fun ShownDialog() {
        val close = { dialog = null }
        when (val shown = dialog) {
            null -> Unit

            is HomeDialog.CheckProfile -> ProfileChecksDialog(shown.profile, shown.speed, close)

            is HomeDialog.Choice -> ChoiceDialog(shown.title, shown.rows, shown.checked, close, shown.onPick)

            is HomeDialog.Confirm -> ConfirmDialog(shown.title, shown.message, shown.confirm, close, shown.onConfirm)

            is HomeDialog.Message -> NekoDialog(close, null, { DialogButton(stringResource(android.R.string.ok), onClick = close) }) {
                Text(shown.text, Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }

            is HomeDialog.DeleteGroup -> ConfirmDialog(
                stringResource(R.string.group_delete),
                "${shown.group.displayName()} · ${pluralStringResource(R.plurals.group_profiles, shown.count, shown.count)}",
                stringResource(R.string.delete),
                close,
            ) { deleteGroup(shown.group) }

            is HomeDialog.Rename -> TextDialog(
                stringResource(if (shown.group.type == GroupType.PROXIES) R.string.proxies_rename_list else R.string.group_rename),
                null,
                shown.group.name.orEmpty(),
                close,
                valid = { it.isNotBlank() },
            ) { renameGroup(shown.group, it.trim()) }

            HomeDialog.NewProxyList -> TextDialog(stringResource(R.string.proxies_new_list), stringResource(R.string.proxies_list_name), "", close, valid = { it.isNotBlank() }) { name ->
                runOnDefaultDispatcher { createProxyList(name.trim()) }
            }

            HomeDialog.NewGroup -> NewGroupDialog(close)

            HomeDialog.NewProfile -> NewProfileDialog(close)
        }
    }

    // New profile…: every type, by family, each opening its editor.
    @Composable
    private fun NewProfileDialog(close: () -> Unit) {
        NekoDialog(close, stringResource(R.string.profile_new), { DialogButton(stringResource(android.R.string.cancel), onClick = close) }) {
            LazyColumn(Modifier.testTag(HOME_TYPE_PICKER)) {
                for ((family, types) in PROFILE_TYPES) {
                    item(family) {
                        Text(
                            stringResource(family),
                            Modifier.fillMaxWidth().padding(start = 24.dp, top = 12.dp, end = 24.dp, bottom = 4.dp).semantics { heading() },
                            MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    items(types, { it.first }) { (name, editor) ->
                        Text(
                            if (name == 0) "VLESS" else stringResource(name),
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable {
                                close()
                                startActivity(Intent(requireActivity(), editor).apply { if (name == 0) putExtra("vless", true) })
                            }.padding(horizontal = 24.dp, vertical = 12.dp),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
            }
        }
    }

    private fun onProfileEvent(event: ProfileEvent) {
        when (event) {
            is ProfileEvent.Tap -> if (select) {
                val picker = activity as? SelectCallback ?: return
                val profile = profileById(event.id) ?: return
                if (picker.offers(profile)) picker.returnProfile(event.id)
            } else {
                selectProfile(event.id)
            }

            // An inert reason in its place: the last test's error is not what the line shows.
            is ProfileEvent.Status -> profileById(event.id)?.let { dialog = HomeDialog.Message(it.error ?: "<?>") }

            is ProfileEvent.Action -> when (event.action) {
                RowAction.Connect -> selectProfile(event.id, connect = true)
                RowAction.Favorite -> toggleFavorite(event.id)
                RowAction.Edit -> openSettings(event.id)
                RowAction.UseAsExit -> useAsExit(event.id)
                RowAction.SpeedTest, RowAction.CheckServices -> profileById(event.id)?.let { dialog = HomeDialog.CheckProfile(it, event.action == RowAction.SpeedTest) }
                RowAction.Delete -> requestRemove(event.id)
                RowAction.Share -> Unit
                else -> share(event.id, event.action)
            }
        }
    }

    // The page that lists [profileId]: the open one first.
    private fun pageListing(profileId: Long) = currentPage()?.takeIf { it.profileById(profileId) != null } ?: pages.values.firstOrNull { it.profileById(profileId) != null }

    private fun profileById(profileId: Long) = pageListing(profileId)?.profileById(profileId)

    /** A row's ⋮ and Share menus as they open now. */
    private fun menuOf(profileId: Long): RowMenu? {
        val page = pageListing(profileId) ?: return null
        val profile = page.profileById(profileId) ?: return null
        val running = isRunningProfile(profileId)
        val favorite = getString(if (profileId in DataStore.favoriteSet) R.string.favorite_remove else R.string.favorite_add)
        val checks = if (select || !profile.canCheckProfile()) {
            emptyList()
        } else {
            listOf(
                RowAction.SpeedTest to getString(R.string.profile_check_speed),
                RowAction.CheckServices to getString(R.string.profile_check_services),
            )
        }
        val more = when {
            // A picker picks: favorites are made on Home and the Proxies screen. It opens no editor either: the screen that
            // asked for a profile is often an editor itself, and every editor keeps its fields in one shared store.
            select -> listOf(RowAction.Share to getString(R.string.share))

            // A proxy connects at once or becomes a group's exit; Remove comes last, apart.
            proxies -> listOfNotNull(
                (RowAction.Connect to getString(R.string.proxies_connect)).takeIf { profile.isSelectable() },
                (RowAction.Favorite to favorite).takeIf { !page.isFavorites },
                (RowAction.Edit to getString(R.string.edit)).takeIf { profile.haveSettings() },
                RowAction.UseAsExit to getString(R.string.proxies_use_as_exit),
            ) + checks + listOf(
                RowAction.Share to getString(R.string.share),
                null to "",
                RowAction.Delete to getString(R.string.delete),
            )

            else -> listOfNotNull(
                (RowAction.Favorite to favorite).takeIf { !page.isFavorites },
                (RowAction.Edit to getString(R.string.edit)).takeIf { profile.haveSettings() },
            ) + checks + listOf(
                RowAction.Share to getString(R.string.share),
                RowAction.Delete to getString(R.string.delete),
            )
        }
        val standard = getString(R.string.standard)
        val universal = getString(R.string.sn_link)
        val share = buildList<Pair<String?, List<Pair<RowAction, String>>>> {
            // Rows with ⋮ keep Favorite there; a one-column card shows buttons instead, so its Share menu holds it.
            val buttons = page.layout == GroupLayout.CARDS && !proxies && !select
            if (buttons && !page.isFavorites) add(null to listOf(RowAction.Favorite to favorite))
            if (buttons && checks.isNotEmpty()) add(null to checks)
            if (profile.haveLink()) {
                add(getString(R.string.share_qr_nfc) to listOfNotNull((RowAction.StandardQr to standard).takeIf { profile.haveStandardLink() }, RowAction.UniversalQr to universal))
                add(getString(R.string.action_export_clipboard) to listOfNotNull((RowAction.StandardCopy to standard).takeIf { profile.haveStandardLink() }, RowAction.UniversalCopy to universal))
            }
            // No config can be made of it, or none is exported (Tailcat's would carry the device key). A picker copies:
            // rebuilt by Android, it puts a new list in place of the one that asked, so a file picker's answer would find
            // nobody waiting for it.
            if (profile.canBuild() && profile.type != ProxyEntity.TYPE_TAILCAT) {
                add(getString(R.string.menu_configuration) to listOfNotNull(RowAction.ConfigCopy to getString(R.string.action_export_clipboard), (RowAction.ConfigFile to getString(R.string.action_export_file)).takeIf { !select }))
            }
        }
        return RowMenu(more, if (running) setOf(RowAction.Edit, RowAction.Delete) else emptySet(), share)
    }

    private fun openSettings(profileId: Long) {
        if (isRunningProfile(profileId)) return
        val profile = profileById(profileId) ?: return
        startActivity(profile.settingIntent(requireContext()) ?: return)
    }

    private fun performRemove(profileId: Long) {
        val page = pageListing(profileId) ?: return
        if (select || (!page.isFavorites && isRunningProfile(profileId))) return
        val (index, profile) = page.removeById(profileId) ?: return
        pendingRemovals += profileId
        // The other pages on show (Favorites, the profile's group) read again and leave it out too.
        pages.values.filter { it !== page }.forEach { it.reread() }
        undo().remove(index to Removal(page.group.id, profile))
    }

    private fun requestRemove(profileId: Long) {
        val page = pageListing(profileId) ?: return
        if (select || (!page.isFavorites && isRunningProfile(profileId))) return
        if (DataStore.confirmProfileDelete && !page.isFavorites) {
            dialog = HomeDialog.Confirm(getString(R.string.delete_confirm_prompt), "", getString(R.string.yes)) { performRemove(profileId) }
        } else {
            performRemove(profileId)
        }
    }

    // Pins or unpins: the Favorites tab follows, the profile's rows show or drop their star, and a snackbar says so,
    // which TalkBack reads out.
    private fun toggleFavorite(profileId: Long) {
        val added = profileId !in DataStore.favoriteSet
        snackbar(if (added) R.string.favorite_added else R.string.favorite_removed).show()
        runOnDefaultDispatcher {
            DataStore.updateFavoriteProfiles { if (added) it + profileId else it - profileId }
            GroupManager.postReload(FAVORITES_GROUP_ID)
            ProfileManager.postUpdate(profileId, noTraffic = true)
        }
    }

    private val profileAccess = Mutex()

    // Every selection made while connected reaches the service, the last one last, from any tab.
    private val reload = LatestReload({ DataStore.selectedProxy }) { NekoBox.reloadService(it) }

    // Selects the profile, and connects with [connect]; one that can't be the selected profile (Tailcat) is never written.
    private fun selectProfile(profileId: Long, connect: Boolean = false) {
        val profile = profileById(profileId) ?: return
        if (DnsSettings.selectedMode != DnsMode.PROFILE) return snackbar(R.string.dns_mode_return).show()
        if (!profile.isSelectable()) return snackbar(R.string.tailcat_not_selectable).show()
        val resume = DnsSettings.protectingLocally
        runOnDefaultDispatcher {
            if (DataStore.serviceState.canStop && !DnsSettings.local && runningGroupSelectsAutomatically(profile.groupId)) {
                onMainDispatcher { if (isAdded) snackbar(R.string.auto_select_active).show() }
                return@runOnDefaultDispatcher
            }
            var update: Boolean
            var lastSelected: Long
            profileAccess.withLock {
                update = DataStore.selectedProxy != profileId
                lastSelected = DataStore.selectedProxy
                DataStore.selectedProxy = profileId
                if (resume) NekoBox.resumeSelectedProfile(profileId)
            }
            // Before the lists show the new selection, so their Recent has it first.
            DataStore.rememberPick(profile.groupId, profileId)
            refreshProfileState()
            // With its address: two profiles of one name are told apart, and the second selection is heard too.
            val announced = listOf(profile.displayName(), profile.displayAddress()).filter { it.isNotBlank() }.distinct().joinToString(", ")
            if (update) onMainDispatcher { if (isAdded) selectedAnnouncement = getString(R.string.profile_selected, announced) }

            if (update) ProfileManager.postUpdate(lastSelected, noTraffic = true)
            if (resume) return@runOnDefaultDispatcher
            if (connect && !DataStore.serviceState.started) {
                onMainDispatcher { (activity as? MainActivity)?.startConnecting() }
            } else if (update) {
                if (DataStore.serviceState.canStop) reload.send()
            } else if (!connect && NekoBox.isTv) {
                if (DataStore.serviceState.started) {
                    NekoBox.toggleService()
                } else {
                    NekoBox.startService()
                }
            }
        }
    }

    /** Copies [text] and says whether it worked, on Home, the Proxies screen and in a picker alike. */
    private fun copyToClipboard(text: String, sensitive: Boolean = false) {
        snackbar(if (NekoBox.trySetPrimaryClip(text, sensitive)) R.string.action_export_msg else R.string.action_export_err).show()
    }

    /**
     * Copies the stored profile's config, or asks where to save it. Building it reads the profile's group, its hops
     * and the route rules, so it runs off the main thread. A screen left meanwhile gets the answer when it comes back,
     * so nothing opens over the screen that took its place.
     */
    private fun exportProfileConfig(profileId: Long, toFile: Boolean) {
        lifecycleScope.launch {
            val (config, fileName) = try {
                onDefaultDispatcher { ProfileManager.getProfile(profileId)?.exportConfig() } ?: return@launch
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
                withResumed { snackbar(e.readableMessage).show() }
                return@launch
            }
            withResumed { if (toFile) saveConfigAs(profileId, fileName) else copyToClipboard(config) }
        }
    }

    private fun share(profileId: Long, action: RowAction) {
        val profile = profileById(profileId) ?: return
        // Whoever gets a Tailcat address can connect to the computer: its codes and copies ask first, and a copy is
        // sensitive. Archives under its type id count too, as their links carry the address.
        val tailcat = profile.type == ProxyEntity.TYPE_TAILCAT
        fun askFirst(run: () -> Unit) {
            if (!tailcat) return run()
            dialog = HomeDialog.Confirm(null, getString(R.string.tailcat_share_confirm), getString(R.string.share), run)
        }
        fun showCode(link: String) = QRCodeDialog(link, profile.displayName().orEmpty(), tailcat).showAllowingStateLoss(parentFragmentManager)
        try {
            when (action) {
                RowAction.Favorite -> toggleFavorite(profileId)
                RowAction.StandardQr -> profile.toStdLink().let { askFirst { showCode(it) } }
                RowAction.StandardCopy -> profile.toStdLink().let { askFirst { copyToClipboard(it, tailcat) } }
                RowAction.UniversalQr -> profile.requireBean().toUniversalLink().let { askFirst { showCode(it) } }
                RowAction.UniversalCopy -> profile.requireBean().toUniversalLink().let { askFirst { copyToClipboard(it, tailcat) } }
                RowAction.ConfigCopy -> exportProfileConfig(profileId, toFile = false)
                RowAction.ConfigFile -> exportProfileConfig(profileId, toFile = true)
                else -> Unit
            }
        } catch (e: Exception) {
            Logs.w(e)
            snackbar(e.readableMessage).show()
        }
    }

    private val importFile =
        registerForActivityResult(ActivityResultContracts.GetContent()) { file ->
            if (file != null) {
                // The screen can be gone before the file is read.
                val context = requireContext()
                runOnDefaultDispatcher {
                    try {
                        val fileName =
                            context.contentResolver.query(file, null, null, null, null)
                                ?.use { cursor ->
                                    cursor.moveToFirst()
                                    cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)
                                        .let(cursor::getString)
                                }
                        val proxies = mutableListOf<AbstractBean>()
                        var preview: ImportPreview? = null
                        val report = ImportReport()
                        val skippedEntries = mutableListOf<String>()
                        if (fileName != null && fileName.endsWith(".zip")) {
                            // try parse wireguard zip (bounded per-entry + cumulative to stop
                            // a decompression bomb from exhausting memory)
                            ZipInputStream(
                                context.contentResolver.openInputStream(file)!!,
                            ).use { zip ->
                                var remaining = MAX_IMPORT_BYTES
                                while (true) {
                                    val entry = zip.nextEntry ?: break
                                    if (entry.isDirectory) continue
                                    // Cap each entry at the REMAINING budget so cumulative
                                    // decompressed bytes across all entries can never exceed
                                    // MAX_IMPORT_BYTES (defeats a many-entry zip bomb).
                                    val bytes = zip.readBytesBounded(remaining)
                                    remaining -= bytes.size
                                    try {
                                        RawUpdater.parseRaw(bytes.toString(Charsets.UTF_8), entry.name)
                                            ?.let { pl -> proxies.addAll(pl) }
                                    } catch (e: SubscriptionFoundException) {
                                        throw e
                                    } catch (e: Exception) {
                                        // One config that cannot be imported does not stop the others; it is named.
                                        skippedEntries += context.getString(R.string.import_entry_failed, entry.name, e.readableMessage)
                                    }
                                    zip.closeEntry()
                                }
                            }
                        } else {
                            val fileText =
                                context.contentResolver.openInputStream(file)!!.use {
                                    it.readTextBounded()
                                }
                            RawUpdater.parseImport(fileText, fileName ?: "", report)?.let { parsed ->
                                proxies.addAll(parsed.proxies)
                                preview = ImportPreview.of(parsed)
                            }
                        }
                        if (skippedEntries.isNotEmpty()) {
                            onMainDispatcher {
                                if (isAdded) {
                                    MaterialAlertDialogBuilder(requireContext())
                                        .setMessage(skippedEntries.joinToString("\n"))
                                        .setPositiveButton(android.R.string.ok, null)
                                        .show()
                                }
                            }
                        }
                        if (proxies.isEmpty()) {
                            onMainDispatcher {
                                if (isAdded) snackbar(report.reasons.firstOrNull() ?: getString(R.string.no_proxies_found_in_file)).show()
                            }
                        } else {
                            confirmImport(preview, proxies)
                        }
                    } catch (e: SubscriptionFoundException) {
                        (activity as? MainActivity)?.importSubscription(e.link.toUri())
                    } catch (e: Exception) {
                        Logs.w(e)
                        onMainDispatcher {
                            if (isAdded) snackbar(e.readableMessage).show()
                        }
                    }
                }
            }
        }

    /**
     * Opens the import preview of [proxies], with what the parse keeps and drops from [preview] on top (none for a ZIP of
     * configs). Runs off the main thread: the preview's profiles are written for it first.
     */
    private suspend fun confirmImport(preview: ImportPreview?, proxies: List<AbstractBean>) {
        val context = context ?: app
        val intent = ImportPreviewActivity.intent(context, proxies, preview?.let { ImportPreviewActivity.describe(context, it) })
        onMainDispatcher { ImportPreviewActivity.launch(reviewImport, intent, isAdded) }
    }

    // A subscription's group cannot take them, so the message names the group that did; Home opens its tab. A Tailcat
    // profile among them opens the Tailcat screen, where it is looked after. The answer comes while this fragment starts,
    // inside the fragment manager's own work: the screen changes and the message wait until the window is back.
    private val reviewImport = registerForActivityResult(ImportPreviewActivity.Review()) { result ->
        if (result == null) return@registerForActivityResult
        DataStore.editingGroup = result.groupId
        val main = activity as? MainActivity ?: return@registerForActivityResult
        main.lifecycleScope.launch(Dispatchers.Main) {
            main.withResumed {
                if (result.tailcat) main.show(Destination.Tailcat)
                main.snackbar(resources.getQuantityString(R.plurals.added_to, result.count, result.count, result.groupName)).show()
            }
        }
    }

    // The profile the exit is added to, captured when the picker opens: a selector update
    // while the picker is up must not redirect the new chain to another profile.
    private var exitProxyBaseId = 0L

    private val selectExitProxy =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { (resultCode, data) ->
            if (resultCode != Activity.RESULT_OK) return@registerForActivityResult
            val exitId = data?.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0L) ?: 0L
            val baseId = exitProxyBaseId.takeIf { it > 0L } ?: DataStore.selectedProxy
            runOnDefaultDispatcher {
                try {
                    val chain = addExitProxy(baseId, exitId)
                    onMainDispatcher { if (isAdded) snackbar(getString(R.string.exit_proxy_added, chain.displayName())).show() }
                } catch (e: Exception) {
                    Logs.w(e)
                    onMainDispatcher { if (isAdded) snackbar(e.readableMessage).show() }
                }
            }
        }

    private suspend fun createProxyList(name: String) = GroupManager.createGroup(ProxyGroup(name = name, type = GroupType.PROXIES))

    // A new profile goes where this screen adds: the open list on the Proxies screen, or a first list made when the
    // proxy is saved; Home's import target otherwise.
    private fun newProfile(editor: Class<out Activity>) {
        val intent = Intent(requireActivity(), editor)
        if (proxies) {
            val open = tabGroupId()
            if (open > 0L) {
                intent.putExtra(ProfileEditorActivity.EXTRA_GROUP_ID, open)
            } else {
                intent.putExtra(ProfileEditorActivity.EXTRA_NEW_PROXY_LIST, getString(R.string.proxies_default_list))
            }
        }
        startActivity(intent)
    }

    /**
     * Proxies as a provider lists them, into the open list; the first paste also names the first list. A list on
     * the clipboard fills the field, and the count of proxies and skipped lines follows the text. A provider's list
     * can hold thousands of lines, so they are read off the main thread once typing pauses.
     */
    private fun pasteProxies() {
        val binding = LayoutPasteProxiesBinding.inflate(layoutInflater)
        // Favorites is no list: there the first paste names a new one.
        val open = openTab()?.takeIf { it.id > 0L }
        binding.listLayout.isVisible = open == null
        binding.listName.setText(R.string.proxies_default_list)
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.proxies_paste)
            .setView(binding.root)
            .setPositiveButton(R.string.add, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        val scope = lifecycleScope
        var parsing: Job? = null
        // What the text held when it was last read; Add stays off until the text on screen has been read.
        var read: ProxyLines.Result? = null
        fun refresh() {
            val text = binding.proxies.text?.toString().orEmpty()
            val plain = if (binding.kind.checkedChipId == R.id.kind_http) ProxyLines.Plain.HTTP else ProxyLines.Plain.SOCKS5
            read = null
            dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.isEnabled = false
            parsing?.cancel()
            parsing = scope.launch {
                delay(150)
                val result = withContext(Dispatchers.Default) { ProxyLines.parse(text, plain) }
                read = result
                val count = result.proxies.size
                binding.proxiesLayout.helperText = listOfNotNull(
                    resources.getQuantityString(R.plurals.proxies_found, count, count),
                    result.skipped.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.proxies_skipped, it, it) },
                ).joinToString(" · ")
                dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.isEnabled = count > 0 && (open != null || !binding.listName.text.isNullOrBlank())
            }
        }
        dialog.setOnShowListener {
            refresh()
            // A provider's list on the clipboard fills the empty field.
            val clipboard = NekoBox.getClipboardText()
            scope.launch {
                val found = withContext(Dispatchers.Default) { ProxyLines.parse(clipboard, ProxyLines.Plain.SOCKS5).proxies.isNotEmpty() }
                if (found && binding.proxies.text.isNullOrEmpty()) binding.proxies.setText(clipboard)
            }
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val found = read?.proxies ?: return@setOnClickListener
                val name = binding.listName.text?.toString()?.trim().orEmpty()
                dialog.dismiss()
                runOnDefaultDispatcher {
                    val list = open ?: createProxyList(name)
                    try {
                        ProfileManager.createProfiles(list.id, found, list.type)
                    } catch (e: Exception) {
                        Logs.w(e)
                        if (open == null) GroupManager.deleteGroup(listOf(list))
                        onMainDispatcher { snackbar(e.readableMessage).show() }
                        return@runOnDefaultDispatcher
                    }
                    onMainDispatcher {
                        snackbar(resources.getQuantityString(R.plurals.proxies_added, found.size, found.size, list.displayName())).show()
                    }
                }
            }
        }
        binding.proxies.doAfterTextChanged { refresh() }
        binding.listName.doAfterTextChanged { refresh() }
        binding.kind.setOnCheckedStateChangeListener { _, _ -> refresh() }
        dialog.show()
    }

    // Says that Mullvad's server list is loading until the answer replaces the message.
    private fun loadingMullvad() = snackbar(R.string.proxies_mullvad_loading).setDuration(Snackbar.LENGTH_INDEFINITE).apply { show() }

    /** The countries and cities of the list of Mullvad's proxies, picked from its server list; the first pick makes the list. */
    private fun pickMullvadProxies() {
        val loading = loadingMullvad()
        lifecycleScope.launch {
            val loaded = try {
                withContext(Dispatchers.IO) {
                    runCatching { MullvadRelays.parse(MullvadRelays.fetch()) to ProfileDatabase.groupDao.allGroups().firstOrNull(MullvadRelays::isRelayList) }
                }
            } finally {
                loading.dismiss()
            }
            val (servers, list) = loaded.getOrElse {
                Logs.w(it)
                snackbar(it.readableMessage).show()
                return@launch
            }
            if (servers.relays.isEmpty()) return@launch snackbar(R.string.no_proxies_found).show()
            val saved = if (list == null) emptySet() else MullvadRelays.codes(list.subscription)
            showMullvadPicker(requireContext(), servers.relays, saved, adding = list == null) { codes ->
                syncMullvad(null) { MullvadRelays.sync(list?.id ?: 0L, servers, MullvadRelays.subscription(codes)) }
            }
        }
    }

    // Changes the list off the main thread and says what changed; [loading] gives way to the answer.
    private fun syncMullvad(loading: Snackbar?, sync: suspend () -> MullvadRelays.Result) {
        runOnDefaultDispatcher {
            val result = runCatching { sync() }
            onMainDispatcher {
                loading?.dismiss()
                if (!isAdded) return@onMainDispatcher
                result.onFailure {
                    Logs.w(it)
                    snackbar(it.readableMessage).show()
                }
                result.onSuccess(::showMullvadResult)
            }
        }
    }

    // A new list also says what its proxies connect through, and offers to pick it when no Mullvad tunnel is stored.
    private fun showMullvadResult(result: MullvadRelays.Result) {
        val list = result.list.displayName()
        if (!result.created) {
            val changed = result.added + result.removed + result.moved
            snackbar(if (changed == 0) getString(R.string.group_no_difference, list) else getString(R.string.group_updated, list, changed)).show()
            return
        }
        val added = resources.getQuantityString(R.plurals.proxies_added, result.added, result.added, list)
        val through = result.through
        if (through != null) {
            snackbar(added + "\n" + getString(R.string.proxies_now_through, list, through.displayName())).show()
        } else {
            snackbar(added + "\n" + getString(R.string.proxies_mullvad_tunnel)).setAction(R.string.proxies_connect_through) {
                throughListId = result.list.id
                selectThrough.launch(Intent(requireActivity(), ProfileSelectActivity::class.java))
            }.show()
        }
    }

    // The list whose first hop the picker is choosing, kept while it is open.
    private var throughListId = 0L

    private val selectThrough =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { (resultCode, data) ->
            if (resultCode != Activity.RESULT_OK) return@registerForActivityResult
            val id = data?.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0L) ?: 0L
            if (id > 0L && throughListId > 0L) setThrough(throughListId, id)
        }

    /**
     * Makes the proxies of [listId] connect through [profileId] first, or directly for a negative id: Mullvad's
     * SOCKS5 proxies answer only inside its WireGuard tunnel, and a residential exit can sit behind the user's own
     * server. The message offers to undo it.
     */
    private fun setThrough(listId: Long, profileId: Long) {
        runOnDefaultDispatcher {
            val list = ProfileDatabase.groupDao.getById(listId) ?: return@runOnDefaultDispatcher
            val through = if (profileId > 0L) ProfileManager.getProfile(profileId) else null
            if (through != null && through.groupId == listId) {
                onMainDispatcher { snackbar(R.string.proxies_through_own_list).show() }
                return@runOnDefaultDispatcher
            }
            val previous = list.frontProxy
            GroupManager.updateGroup(list.apply { frontProxy = through?.id ?: -1L })
            // The list's proxies can sit anywhere on the running path, as a chain's member or another group's exit.
            if (DataStore.serviceState.canStop) NekoBox.reloadService()
            onMainDispatcher {
                val message = if (through == null) {
                    getString(R.string.proxies_now_direct, list.displayName())
                } else {
                    getString(R.string.proxies_now_through, list.displayName(), through.displayName())
                }
                snackbar(message).setAction(R.string.undo) { setThrough(listId, previous) }.show()
            }
        }
    }

    /** Makes the servers of a group the user picks leave through [profileId], so sites see the proxy's address. */
    internal fun useAsExit(profileId: Long) {
        lifecycleScope.launch {
            val (proxy, groups) = onDefaultDispatcher {
                val proxy = ProfileManager.getProfile(profileId) ?: return@onDefaultDispatcher null
                // A profile cannot leave through itself: a server starred into Favorites here is not offered its own group.
                proxy to ProfileDatabase.groupDao.allGroups().filter { it.type != GroupType.PROXIES && it.id != proxy.groupId }
            } ?: return@launch
            // A group that leaves through it already says so; picking it again stops that.
            val rows = groups.map { ChoiceRow(it.displayName(), getString(R.string.proxies_exit_now).takeIf { _ -> it.landingProxy == profileId }) }
            dialog = HomeDialog.Choice(getString(R.string.proxies_exit_title, proxy.displayName()), rows, -1) { index ->
                val group = groups[index]
                setExit(group.id, if (group.landingProxy == profileId) -1L else profileId)
            }
        }
    }

    private fun setExit(groupId: Long, profileId: Long) {
        runOnDefaultDispatcher {
            val group = ProfileDatabase.groupDao.getById(groupId) ?: return@runOnDefaultDispatcher
            val previous = group.landingProxy
            val proxy = if (profileId > 0L) ProfileManager.getProfile(profileId) else null
            proxy?.chainHopRefusal()?.let {
                onMainDispatcher { snackbar(it).show() }
                return@runOnDefaultDispatcher
            }
            GroupManager.updateGroup(group.apply { landingProxy = proxy?.id ?: -1L })
            reloadIfRunningIn(groupId)
            onMainDispatcher {
                val message = if (proxy == null) {
                    getString(R.string.proxies_exit_cleared, group.displayName())
                } else {
                    getString(R.string.proxies_exit_set, group.displayName(), proxy.displayName())
                }
                snackbar(message).setAction(R.string.undo) { setExit(groupId, previous) }.show()
            }
        }
    }

    // A new route for the running profile's group applies at once.
    private suspend fun reloadIfRunningIn(groupId: Long) {
        if (DnsSettings.local || !DataStore.serviceState.canStop) return
        if (ProfileDatabase.proxyDao.getById(DataStore.selectedProxy)?.groupId == groupId) NekoBox.reloadService()
    }

    // A running connection cannot grow a hop: build a chain profile that ends at the exit,
    // select it and reconnect. The hop order is the profile name. Both sides stay references,
    // so later edits to either chain apply to this one as well.
    private suspend fun addExitProxy(baseId: Long, exitId: Long): ProxyEntity {
        val base = requireNotNull(ProfileManager.getProfile(baseId)) { getString(R.string.profile_empty) }
        val exit = requireNotNull(ProfileManager.getProfile(exitId)) { getString(R.string.profile_empty) }
        require(!chainContains(exit, base.id)) { getString(R.string.circular_reference_sum) }
        // Resolve both sides now, so a chain without hops or with a deleted hop fails here
        // with its message instead of stopping the service on reload.
        chainHops(base)
        chainHops(exit)
        val bean = ChainBean().apply {
            name = "${base.displayName()} \u2192 ${exit.displayName()}"
            proxies = listOf(base.id, exit.id)
            initializeDefaultValues()
        }

        // Subscription groups are overwritten on update, and a group that picks its member by
        // URL test would treat the chain as one more candidate: keep it where the selection is
        // what gets dialed.
        fun ProxyGroup.usesSelection() = type == GroupType.BASIC && !(isSelector && autoSelect)
        val groupId = ProfileDatabase.groupDao.getById(base.groupId)?.takeIf { it.usesSelection() }?.id
            ?: ProfileDatabase.groupDao.allGroups().firstOrNull { it.usesSelection() }?.id
            ?: ProfileDatabase.groupDao.createGroup(ProxyGroup(ungrouped = true))
        val chain = ProfileManager.createProfile(groupId, bean)
        val previous = DataStore.selectedProxy
        DataStore.selectedProxy = chain.id
        refreshProfileState()
        ProfileManager.postUpdate(previous, noTraffic = true)
        if (DataStore.serviceState.canStop) NekoBox.reloadService(chain.id)
        return chain
    }

    // Names up to 20 of the profiles and asks before removing them; says so when there are none.
    private fun confirmRemove(profiles: List<ProxyEntity>, noneText: Int) {
        if (!isAdded) return
        if (profiles.isEmpty()) {
            snackbar(noneText).show()
            return
        }
        val names = profiles.take(20).joinToString("\n") { it.displayName() }
        dialog = HomeDialog.Confirm(
            resources.getQuantityString(R.plurals.remove_profiles, profiles.size, profiles.size),
            if (profiles.size > 20) "$names\n…" else names,
            getString(R.string.delete),
        ) { deleteProfilesFromGroup(profiles.first().groupId, profiles) }
    }

    // All or none: a running Tailscale node among them keeps every one (LeaseBusyException), and a message says why.
    private fun deleteProfilesFromGroup(groupId: Long, profiles: List<ProxyEntity>) {
        runOnDefaultDispatcher {
            try {
                ProfileManager.deleteProfiles(profiles)
                val groupEmptied = ProfileDatabase.proxyDao.countByGroup(groupId) == 0L &&
                    ProfileDatabase.groupDao.getById(groupId)?.ungrouped == true
                val fallbackGroupId = if (groupEmptied) ProfileDatabase.groupDao.allGroups().firstOrNull { it.id != groupId }?.id else null
                onMainDispatcher {
                    if (groupEmptied && isAdded) {
                        if (fallbackGroupId != null && openGroupId == groupId) openGroupId = fallbackGroupId
                        reloadTabs()
                    }
                }
            } catch (e: Exception) {
                Logs.w(e)
                GroupManager.postReload(groupId)
                val message = if (e is LeaseBusyException) app.getString(R.string.tailscale_node_in_use) else e.readableMessage
                onMainDispatcher { if (isAdded) say(message) }
            }
        }
    }

    // The test under way, while its progress shows.
    private var testShown by mutableStateOf<TestProgress?>(null)

    /** What a test's dialog shows: the profile tested last, with its type in its color and its result, and how far it is. */
    private class TestProgress(val test: TestDialog, val name: String? = null, val type: String? = null, val typeColor: Int = 0, val status: String? = null, val statusColor: Int = 0, val progress: String = "")

    @Composable
    private fun TestProgressDialog(shown: TestProgress) {
        // Not dismissed by a tap outside: Minimize or Cancel.
        NekoDialog(
            {},
            stringResource(R.string.connection_test),
            {
                DialogButton(stringResource(android.R.string.cancel)) { shown.test.cancel() }
                DialogButton(stringResource(R.string.minimize)) { shown.test.minimize() }
            },
        ) {
            Column(Modifier.padding(horizontal = 24.dp).testTag(HOME_TEST)) {
                shown.name?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
                Row {
                    shown.type?.let { Text(it, color = Color(shown.typeColor), style = MaterialTheme.typography.bodyMedium) }
                    shown.status?.let { Text(" $it", color = Color(shown.statusColor), style = MaterialTheme.typography.bodyMedium) }
                }
                Text(shown.progress, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }

    private inner class TestDialog {
        lateinit var cancel: () -> Unit
        lateinit var minimize: () -> Unit

        val dialogStatus = AtomicInteger(0) // 1: hidden 2: canceled
        var notification: ConnectionTestNotification? = null

        val results: MutableSet<ProfileTestResult> = ConcurrentHashMap.newKeySet()
        var proxyN = 0
        val finishedN = AtomicInteger(0)

        val context: android.content.Context get() = requireContext()

        fun show() = also { testShown = TestProgress(this) }

        fun dismiss() {
            if (testShown?.test === this) testShown = null
        }

        fun hide() = dismiss()

        fun update(result: ProfileTestResult) {
            val profile = result.profile
            if (dialogStatus.get() != 2) {
                results.add(result)
            }
            runOnMainDispatcher {
                val context = this@ConfigurationFragment.context ?: return@runOnMainDispatcher
                val progress = finishedN.addAndGet(1)
                val status = dialogStatus.get()
                notification?.updateNotification(
                    progress,
                    proxyN,
                    progress >= proxyN || status == 2,
                )
                if (status >= 1) return@runOnMainDispatcher
                if (!isAdded) return@runOnMainDispatcher

                val secondary = context.getColorAttr(android.R.attr.textColorSecondary)
                val (text, color) = when (profile.status) {
                    -1 -> profile.error to secondary

                    0 -> getString(R.string.connection_test_testing) to secondary

                    1 -> getString(R.string.available, profile.ping) to context.getColorAttr(R.attr.testAvailableColor)

                    2 -> profile.error to context.getColorAttr(R.attr.testFailColor)

                    3 -> {
                        val err = profile.error ?: ""
                        val msg = Protocols.genFriendlyMsg(err)
                        (if (msg != err) msg else getString(R.string.unavailable)) to context.getColorAttr(R.attr.testFailColor)
                    }

                    else -> null to 0
                }
                testShown = TestProgress(this@TestDialog, profile.displayName(), profile.displayType(), context.getProtocolColor(profile.type), text, color, "$progress / $proxyN")
            }
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    @Suppress("EXPERIMENTAL_API_USAGE")
    fun pingTest(icmpPing: Boolean) {
        if (DataStore.runningTest) return else DataStore.runningTest = true
        val test = TestDialog()
        val dialog = test.show()
        val testJobs = mutableListOf<Job>()
        // Group display name for the minimize->notification callback. The DAO read must stay off
        // the main thread, so it is fetched inside the worker below and cached here for the
        // callback (which fires later, on user tap).
        var groupName = ""

        val groupId = tabGroupId()
        val mainJob = runOnDefaultDispatcher {
            val group = ProfileDatabase.groupDao.getById(groupId) ?: return@runOnDefaultDispatcher
            groupName = group.displayName()
            val profilesList = listed(group.id).filter {
                if (icmpPing) {
                    if (it.requireBean().canICMPing()) {
                        return@filter true
                    }
                } else {
                    if (it.requireBean().canTCPing()) {
                        return@filter true
                    }
                }
                return@filter false
            }
            test.proxyN = profilesList.size
            val profiles = ConcurrentLinkedQueue(profilesList.map(::ProfileTestResult))
            repeat(DataStore.connectionTestConcurrent) {
                testJobs.add(
                    launch(Dispatchers.IO) {
                        while (isActive) {
                            val result = profiles.poll() ?: break
                            val profile = result.profile

                            profile.status = 0
                            val address = resolvePingAddress(profile)
                            if (!isActive) break
                            if (address == null) {
                                profile.status = 2
                                profile.error = app.getString(R.string.connection_test_domain_not_found)
                                test.update(result)
                                continue
                            }
                            try {
                                if (icmpPing) {
                                    // libcore protects the socket so the echo bypasses a running VPN.
                                    val latency = Libcore.icmpPing(address, DataStore.connectionTestTimeout)
                                    if (!isActive) break
                                    profile.status = 1
                                    profile.ping = latency
                                    profile.error = null
                                    test.update(result)
                                } else {
                                    val socket =
                                        NekoBox.underlyingNetwork?.socketFactory?.createSocket()
                                            ?: Socket()
                                    try {
                                        socket.soTimeout = 3000
                                        socket.bind(InetSocketAddress(0))
                                        val start = SystemClock.elapsedRealtime()
                                        socket.connect(
                                            InetSocketAddress(
                                                address,
                                                profile.requireBean().serverPort!!,
                                            ),
                                            3000,
                                        )
                                        if (!isActive) break
                                        profile.status = 1
                                        profile.ping = (SystemClock.elapsedRealtime() - start).toInt()
                                        // Clear any stale error from a previous failed test.
                                        profile.error = null
                                        test.update(result)
                                    } finally {
                                        socket.closeQuietly()
                                    }
                                }
                            } catch (e: Exception) {
                                if (!isActive) break
                                val message = e.readableMessage

                                if (icmpPing) {
                                    profile.status = 2
                                    profile.error = app.getString(
                                        if (message.contains("timeout")) R.string.connection_test_timeout_error else R.string.connection_test_unreachable,
                                    )
                                } else {
                                    profile.status = 2
                                    when {
                                        !message.contains("failed:") ->
                                            profile.error =
                                                app.getString(R.string.connection_test_timeout_error)

                                        else -> when {
                                            message.contains("ECONNREFUSED") -> {
                                                profile.error =
                                                    app.getString(R.string.connection_test_refused)
                                            }

                                            message.contains("ENETUNREACH") -> {
                                                profile.error =
                                                    app.getString(R.string.connection_test_unreachable)
                                            }

                                            else -> {
                                                profile.status = 3
                                                profile.error = message
                                            }
                                        }
                                    }
                                }
                                test.update(result)
                            }
                        }
                    },
                )
            }

            testJobs.joinAll()

            runOnMainDispatcher {
                test.cancel()
            }
        }
        test.cancel = {
            if (test.dialogStatus.getAndSet(2) != 2) {
                try {
                    dialog.dismiss()
                } catch (e: IllegalStateException) {
                    Logs.w(e)
                }
                runOnDefaultDispatcher {
                    try {
                        finishConnectionTests(mainJob, test.results)
                    } catch (e: Exception) {
                        Logs.w(e)
                    }
                }
            }
        }
        mainJob.invokeOnCompletion { runOnMainDispatcher { test.cancel() } }
        test.minimize = {
            test.dialogStatus.set(1)
            test.notification = ConnectionTestNotification(
                dialog.context,
                "[$groupName] ${getString(R.string.connection_test)}",
            )
            dialog.hide()
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    fun urlTest() {
        if (DataStore.runningTest) return else DataStore.runningTest = true
        val test = TestDialog()
        val dialog = test.show()
        val testJobs = mutableListOf<Job>()
        // See pingTest(): cache the group name off-thread for the minimize callback.
        var groupName = ""

        // Profiles whose Tailscale node the running service drives are measured through it.
        val service = { (activity as? MainActivity)?.connection?.service }
        val groupId = tabGroupId()
        val mainJob = runOnDefaultDispatcher {
            val group = ProfileDatabase.groupDao.getById(groupId) ?: return@runOnDefaultDispatcher
            groupName = group.displayName()
            val profilesList = listed(group.id)
            test.proxyN = profilesList.size
            val profiles = ConcurrentLinkedQueue(profilesList.map(::ProfileTestResult))
            repeat(DataStore.connectionTestConcurrent) {
                testJobs.add(
                    launch(Dispatchers.IO) {
                        val urlTest = UrlTest(service) // note: this is NOT in bg process
                        while (isActive) {
                            val result = profiles.poll() ?: break
                            val profile = result.profile
                            profile.status = 0

                            try {
                                val latency = if (proxies) {
                                    // An earlier answer stands only until this check: it fails or reads a new one.
                                    DataStore.forgetProxyExits(listOf(profile.id))
                                    val (latency, trace) = urlTest.check(profile, EXIT_TRACE, result.prepareUrlTest())
                                    ConnectionProbes.traceAddress(trace)?.let { exit ->
                                        ServerCountries.lookUp(listOf(exit))
                                        // An edit during the check forgot the old exit; an answer measured with the old settings
                                        // stays forgotten. shortcut: an edit saved between this read and the write still gets
                                        // it, upgrade if edits ever run unattended during checks.
                                        val current = ProfileDatabase.proxyDao.getById(profile.id)
                                        if (current != null && result.matches(current)) DataStore.rememberProxyExits(mapOf(profile.id to exit))
                                    }
                                    latency
                                } else {
                                    urlTest.doTest(profile, result.prepareUrlTest())
                                }
                                profile.status = 1
                                profile.ping = latency
                                // Clear any stale error from a previous failed test so a now-passing
                                // profile doesn't keep showing an old failure message.
                                profile.error = null
                            } catch (e: PluginManager.PluginNotFoundException) {
                                if (!isActive) break
                                profile.status = 2
                                profile.error = e.readableMessage
                            } catch (e: Exception) {
                                // A canceled test (dialog cancel / teardown) kills the sidecar
                                // mid-handshake and throws here. Don't record that as a profile
                                // failure - it isn't one. The pingTest path guards the same way.
                                if (!isActive) break
                                profile.status = 3
                                profile.error = e.readableMessage
                            }

                            if (!isActive) break
                            test.update(result)
                        }
                    },
                )
            }

            testJobs.joinAll()

            runOnMainDispatcher {
                test.cancel()
            }
        }
        test.cancel = {
            if (test.dialogStatus.getAndSet(2) != 2) {
                try {
                    dialog.dismiss()
                } catch (e: IllegalStateException) {
                    Logs.w(e)
                }
                runOnDefaultDispatcher {
                    try {
                        finishConnectionTests(mainJob, test.results)
                    } catch (e: Exception) {
                        Logs.w(e)
                    }
                }
            }
        }
        mainJob.invokeOnCompletion { runOnMainDispatcher { test.cancel() } }
        test.minimize = {
            test.dialogStatus.set(1)
            test.notification = ConnectionTestNotification(
                dialog.context,
                "[$groupName] ${getString(R.string.connection_test)}",
            )
            dialog.hide()
        }
    }

    /** The profile whose config waits for its file, from the file picker's launch to its answer; 0 when none does. */
    internal var exportingProfile = 0L
        private set

    /**
     * Asks where to save the config of [profileId] under [fileName]. One export waits for its file at a time, so the
     * picker's answer is for that profile; a second one meanwhile fails with a message.
     */
    internal fun saveConfigAs(profileId: Long, fileName: String) {
        if (exportingProfile != 0L) return snackbar(R.string.action_export_err).show()
        if (startFilesForResult(exportConfig, fileName)) exportingProfile = profileId
    }

    // The file takes the profile as it is stored now: only its id waits for the picker, apart from the editors' draft
    // fields and small enough to keep when the screen is rebuilt meanwhile. The screen can be left while the file is
    // written, so the write asks nothing of it, and only a screen still there says how it went.
    private val exportConfig =
        registerForActivityResult(ActivityResultContracts.CreateDocument()) { data ->
            val profileId = exportingProfile
            exportingProfile = 0L
            if (data != null) {
                runOnDefaultDispatcher {
                    val failure = try {
                        val config = ProfileManager.getProfile(profileId)?.exportConfig()?.first ?: error(app.getString(R.string.action_export_err))
                        app.contentResolver.openOutputStream(data)!!.bufferedWriter().use { it.write(config) }
                        null
                    } catch (e: Exception) {
                        Logs.w(e)
                        e.readableMessage
                    }
                    onMainDispatcher { if (isAdded) snackbar(failure ?: getString(R.string.action_export_msg)).show() }
                }
            }
        }
}

/** What Home's dialogs ask: each kind with what it needs to answer. */
private sealed interface HomeDialog {
    class CheckProfile(val profile: ProxyEntity, val speed: Boolean) : HomeDialog
    class Choice(val title: String, val rows: List<ChoiceRow>, val checked: Int, val onPick: (Int) -> Unit) : HomeDialog
    class Confirm(val title: String?, val message: String, val confirm: String, val onConfirm: () -> Unit) : HomeDialog
    class Message(val text: String) : HomeDialog
    class DeleteGroup(val group: ProxyGroup, val count: Int) : HomeDialog
    class Rename(val group: ProxyGroup) : HomeDialog
    data object NewProxyList : HomeDialog
    data object NewGroup : HomeDialog
    data object NewProfile : HomeDialog
}

/** New profile…'s types by family, each with its editor; 0 names VLESS, which VMess's editor makes. */
private val PROFILE_TYPES: List<Pair<Int, List<Pair<Int, Class<out Activity>>>>> = listOf(
    R.string.profile_family_v2ray to listOf(
        R.string.action_vmess to VMessSettingsActivity::class.java,
        0 to VMessSettingsActivity::class.java,
        R.string.action_trojan to TrojanSettingsActivity::class.java,
    ),
    R.string.profile_family_shadowsocks to listOf(
        R.string.action_shadowsocks to ShadowsocksSettingsActivity::class.java,
        R.string.action_shadowsocksr to ShadowsocksRSettingsActivity::class.java,
        R.string.action_shadowtls to ShadowTLSSettingsActivity::class.java,
        R.string.action_snell to SnellSettingsActivity::class.java,
    ),
    R.string.profile_family_quic to listOf(
        R.string.action_hysteria2 to HysteriaSettingsActivity::class.java,
        R.string.action_tuic to TuicSettingsActivity::class.java,
        R.string.action_juicity to JuicitySettingsActivity::class.java,
    ),
    R.string.profile_family_tls to listOf(
        R.string.action_anytls to AnyTLSSettingsActivity::class.java,
        R.string.action_naive to NaiveSettingsActivity::class.java,
        R.string.action_mieru to MieruSettingsActivity::class.java,
    ),
    R.string.profile_family_plain to listOf(
        R.string.action_socks to SocksSettingsActivity::class.java,
        R.string.action_http to HttpSettingsActivity::class.java,
        R.string.action_ssh to SSHSettingsActivity::class.java,
    ),
    R.string.profile_family_vpn to listOf(
        R.string.action_wireguard to WireGuardSettingsActivity::class.java,
        R.string.action_amneziawg to AmneziaWGSettingsActivity::class.java,
        R.string.action_tailscale to TailscaleSettingsActivity::class.java,
    ),
    R.string.profile_family_other to listOf(
        R.string.proxy_chain to ChainSettingsActivity::class.java,
        R.string.custom_config to ConfigSettingActivity::class.java,
    ),
)

private data class SearchResult(val id: Long, val name: String, val detail: String)

/**
 * Closes this resource, ignoring any exception. Replacement for OkHttp's internal
 * `closeQuietly()` extension so we don't depend on an unstable `okhttp3.internal` API.
 */
private fun Closeable.closeQuietly() {
    try {
        close()
    } catch (_: Exception) {
    }
}

/** Test tags of Home and the Proxies screen. */
const val HOME_TABS = "home_tabs"
const val HOME_TAB = "home_tab"
const val HOME_GROUP_PICKER = "home_group_picker"
const val HOME_SEARCH = "home_search"
const val HOME_SEARCH_LOADING = "home_search_loading"
const val HOME_SEARCH_RESULTS = "home_search_results"
const val HOME_MENU = "home_menu"
const val HOME_ADD_SHEET = "home_add_sheet"
const val HOME_TYPE_PICKER = "home_type_picker"
const val HOME_EMPTY = "home_empty"
const val HOME_UPDATE_BANNER = "home_update_banner"
const val HOME_TEST = "home_test"

/**
 * Sends the service the selection as it stands when the send's turn comes ([selected]), one send at a time: a send that
 * waits for another is not dropped, and the last one sent is the newest selection, whichever tab made it.
 */
internal class LatestReload(private val selected: () -> Long, private val send: (Long) -> Unit) {
    private val turn = Mutex()

    suspend fun send() = turn.withLock { send(selected()) }
}
