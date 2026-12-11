package xyz.nekobyte.nekobox.ui

import android.Manifest.permission.POST_NOTIFICATIONS
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.RemoteException
import android.provider.Settings
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.os.BundleCompat
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.updatePadding
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentContainerView
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceDataStore
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import xyz.nekobyte.nekobox.BuildConfig
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.aidl.SpeedDisplayData
import xyz.nekobyte.nekobox.aidl.TrafficData
import xyz.nekobyte.nekobox.api.ApiUi
import xyz.nekobyte.nekobox.api.LocalApiAccess
import xyz.nekobyte.nekobox.bg.AppUpdates
import xyz.nekobyte.nekobox.bg.AutoBackupWorker
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.bg.NetworkAutomationService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RoutingProfiles
import xyz.nekobyte.nekobox.database.SubscriptionBean
import xyz.nekobyte.nekobox.database.preference.OnPreferenceDataStoreChangeListener
import xyz.nekobyte.nekobox.databinding.LayoutDontShowAgainBinding
import xyz.nekobyte.nekobox.databinding.LayoutMainBinding
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.PluginEntry
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.group.GroupInterfaceAdapter
import xyz.nekobyte.nekobox.group.GroupUpdater
import xyz.nekobyte.nekobox.ktx.FabContainer
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.alert
import xyz.nekobyte.nekobox.ktx.isPreview
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.parseProxies
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ktx.runOnMainDispatcher
import xyz.nekobyte.nekobox.ktx.whenStill
import xyz.nekobyte.nekobox.plugin.PluginTrust
import xyz.nekobyte.nekobox.plugin.Plugins
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.utils.Util
import xyz.nekobyte.nekobox.widget.glass.Glass
import xyz.nekobyte.nekobox.widget.glass.GlassBackdrop
import xyz.nekobyte.nekobox.widget.glass.GlassBackdropFrameLayout
import xyz.nekobyte.nekobox.widget.glass.GlassBand
import xyz.nekobyte.nekobox.widget.glass.GlassDrawable
import xyz.nekobyte.nekobox.widget.glass.WarmUp
import xyz.nekobyte.nekobox.widget.glass.followSwell
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.WeakHashMap
import kotlin.math.roundToInt

class MainActivity :
    ThemedActivity(),
    NekoBoxConnection.Callback,
    OnPreferenceDataStoreChangeListener,
    FabContainer {

    lateinit var binding: LayoutMainBinding

    /** The main window's back stack, Home first: a drawer item replaces all but Home, a screen inside another pushes. */
    val backStack = mutableStateListOf<Destination>(Destination.Home)

    /** The drawer; [openDrawer] and [closeDrawer] move it, in its composition. */
    lateinit var drawerState: DrawerState
        private set
    internal val drawerMoves = Channel<DrawerValue>(Channel.CONFLATED)

    /** Whether the drawer's items are built: after start-up settles (see buildAhead), or as soon as it opens. */
    internal var drawerBuilt by mutableStateOf(false)
        private set

    /** Home's first rows, inflated while the activity starts. */
    val rowWarmup = RowWarmup(this)

    // FabContainer: lets ktx layout managers drive the FAB without importing ui (cycle break).
    override val fabView get() = binding.fab
    override fun showFab() = binding.fab.show()
    override fun hideFab() = binding.fab.hide()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The render thread loads the first frame's GPU programs while the screen is being built.
        WarmUp.start(this)
        // The first plural the process shows loads the locale's plural rules (~80 ms on a slow phone); Home's section
        // headers would pay it in the frame that fills the list.
        runOnDefaultDispatcher { resources.getQuantityString(R.plurals.group_profiles, 2, 2) }
        MessageStore.setCurrentActivity(this)
        backgroundUseAsked = savedInstanceState?.getBoolean(BACKGROUND_USE_ASKED) == true
        if (savedInstanceState != null) restoreScreens(savedInstanceState)
        drawerState = DrawerState(if (savedInstanceState?.getBoolean(DRAWER_OPEN) == true) DrawerValue.Open else DrawerValue.Closed)
        // A recreated activity builds the drawer's items now, so it opens with them.
        drawerBuilt = savedInstanceState != null

        binding = LayoutMainBinding.inflate(layoutInflater)
        // Home's rows are made off the main thread from the first frame on, before the profiles come; started sooner,
        // they would hold up that frame, which inflates on the main thread from the same resources.
        binding.root.doOnPreDraw { binding.root.post { rowWarmup.start(lifecycleScope) } }
        if (Glass.enabled) decorateGlass()

        binding.root.postDelayed(::buildAhead, 2000)
        // The connect button and the stats bar follow the screen on show.
        lifecycleScope.launch { snapshotFlow { backStack.last() }.collect { fitBottomBar(it) } }
        binding.destinations.apply {
            // Before Android 11 a view that consumes the window insets ends their dispatch: the views after it would get none.
            consumeWindowInsets = false
            setContent { NekoTheme { Destinations(this@MainActivity) } }
        }

        binding.fab.setOnClickListener {
            when {
                DataStore.serviceState.canStop -> NekoBox.stopService()

                // Without a profile the start would end at once, after the VPN permission dialog on a first run.
                DataStore.selectedProxy == 0L -> snackbar(R.string.profile_empty).show()

                else -> connect.launch(null)
            }
        }
        binding.stats.setOnClickListener { if (DataStore.serviceState.connected) binding.stats.testConnection() }

        setComposeContent { NekoTheme { MainShell(this) { AndroidView({ binding.root }, Modifier.fillMaxSize()) } } }
        // A recreated activity asks again until the user answers; the dialog itself is not restored.
        askHelpToImprove()
        changeState(BaseService.State.Idle)
        connection.connect(this, this)
        DataStore.configurationStore.registerChangeListener(this)
        GroupManager.userInterface = GroupInterfaceAdapter(this)
        showApplyBar()

        actOnLaunch(savedInstanceState)

        // sdk 33 notification
        if (Build.VERSION.SDK_INT >= 33) {
            val checkPermission =
                ContextCompat.checkSelfPermission(this@MainActivity, POST_NOTIFICATIONS)
            if (checkPermission != PackageManager.PERMISSION_GRANTED) {
                // request dynamically
                ActivityCompat.requestPermissions(
                    this@MainActivity,
                    arrayOf(POST_NOTIFICATIONS),
                    0,
                )
            }
        }

        if (isPreview) {
            MaterialAlertDialogBuilder(this)
                .setTitle(BuildConfig.PRE_VERSION_NAME)
                .setMessage(R.string.preview_version_hint)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (ahead?.isNotEmpty() == true) buildAhead()
        MessageStore.setCurrentActivity(this)
        ApiUi.attach(this)
        LocalApiAccess.sync(this)

        applyHideFromRecentApps(DataStore.hideFromRecentApps)
        // A connect that finished while the app was away asks now. Lifecycle reports RESUMED only
        // after onResume returns, which is why the prompt needs no more than STARTED.
        if (DataStore.serviceState.connected) askForBackgroundUse()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) LocalApiAccess.clearCopiedToken(this)
    }

    // Liquid glass: the connect button and the stats bar float as glass over the profiles. Glass sets itself off by
    // its edge, not a shadow.
    private fun decorateGlass() {
        val content = binding.fragmentHolder.backdrop
        val tint = Glass.tint(this)
        val fab = binding.fab
        fab.compatElevation = 0f
        fab.compatPressedTranslationZ = 0f
        // The glass at the bottom shows the screen's own backdrop, which the screen's bars frost already.
        fab.useGlass(
            GlassDrawable(fab, content, tint, source = ::shownBackdrop) { bounds ->
                pane().apply {
                    rect.set(bounds)
                    radius = rect.width() / 2
                    anchor = fab
                }
            },
        )
        val stats = binding.stats
        val statsContent = stats.findViewById<View>(R.id.stats_content)
        val inset = resources.getDimension(R.dimen.glass_capsule_inset)
        stats.elevation = 0f
        stats.useGlass(
            GlassDrawable(stats, content, tint, source = ::shownBackdrop) { bounds ->
                val capsule = pane()
                capsule.rect.set(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - stats.paddingBottom - inset)
                capsule.radius = 2 * inset
                capsule.anchor = statsContent
                capsule.followSwell()
                // The profiles fade out under the capsule, so its status reads over any of them.
                band.set(GlassBand.BOTTOM, capsule.rect.top, inset)
            },
        )
    }

    // Reports stay off until the user answers once; builds without reporting keys never ask.
    private fun askHelpToImprove() {
        if (DataStore.helpToImproveAnswered || (BuildConfig.POSTHOG_PROJECT_TOKEN.isBlank() && BuildConfig.SENTRY_DSN.isBlank())) return
        helpToImproveDialog()
            .setPositiveButton(R.string.help_to_improve_prompt_allow) { _, _ -> DataStore.helpToImprove = true }
            .setNegativeButton(R.string.help_to_improve_prompt_deny) { _, _ -> DataStore.helpToImprove = false }
            .setCancelable(false)
            .show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        LocalApiAccess.sync(this)

        if (intent.action == AppUpdates.ACTION_OFFER) {
            // The notification's Update action leaves it showing.
            NotificationManagerCompat.from(this).cancel(AppUpdates.NOTIFICATION_TAG, 0)
            checkForUpdate()
            return
        }
        if (intent.action == AutoBackupWorker.ACTION_OPEN_BACKUP) {
            show(Destination.Backup)
            return
        }
        if (intent.action == TailcatFragment.ACTION_OPEN) {
            show(Destination.Tailcat)
            return
        }
        offerLink(intent.data ?: return)
    }

    /**
     * A launch acts on its intent; Recents reopening a task that a link or the notification started does not, that was
     * answered. A recreated activity asks again about a link whose question went unanswered: kept in memory, or after
     * process death the launch link, which the system keeps (a link can hold credentials: it is not saved here).
     */
    private fun actOnLaunch(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) {
            // A question of an activity that went for good is not this one's.
            unansweredLink = null
            val fromHistory = (intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
            if (!fromHistory && intent?.action in setOf(Intent.ACTION_VIEW, AppUpdates.ACTION_OFFER, AutoBackupWorker.ACTION_OPEN_BACKUP, TailcatFragment.ACTION_OPEN)) onNewIntent(intent)
            return
        }
        (unansweredLink ?: intent?.data?.takeIf { savedInstanceState.getBoolean(LAUNCH_LINK_UNANSWERED) })?.let(::offerLink)
    }

    /** Asks about importing [uri]; until the question is answered (any way it closes), a recreated activity asks again. */
    private fun offerLink(uri: Uri) {
        unansweredLink = uri
        runOnDefaultDispatcher {
            when {
                (uri.scheme == "sn" && uri.host == "subscription") || uri.scheme == "clash" -> importSubscription(uri)
                uri.scheme == "sn" && uri.host == "routing" -> importRoutingProfile(uri)
                else -> importProfile(uri)
            }
        }
    }

    private suspend fun importRoutingProfile(uri: Uri) {
        val candidate = RoutingProfiles.parse(uri.toString())
        onMainDispatcher {
            if (candidate == null) {
                alert(getString(R.string.routing_profile_import_invalid)).apply { setOnDismissListener { unansweredLink = null } }.show()
                return@onMainDispatcher
            }
            MaterialAlertDialogBuilder(this@MainActivity).setTitle(R.string.routing_profiles)
                .setMessage(getString(R.string.routing_profile_import_message, candidate.name, candidate.ruleCount))
                .setPositiveButton(R.string.yes) { _, _ ->
                    runOnDefaultDispatcher {
                        RoutingProfiles.store(candidate)
                        onMainDispatcher { startActivity(Intent(this@MainActivity, RoutingProfilesActivity::class.java)) }
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener { unansweredLink = null }
                .show()
        }
    }

    fun urlTest(): Int {
        if (!DataStore.serviceState.connected || connection.service == null) {
            error("not started")
        }
        return connection.service!!.urlTest()
    }

    suspend fun importSubscription(uri: Uri) {
        val group: ProxyGroup

        val url = uri.getQueryParameter("url")
        if (!url.isNullOrBlank()) {
            group = ProxyGroup(type = GroupType.SUBSCRIPTION)
            val subscription = SubscriptionBean()
            group.subscription = subscription

            // cleartext format
            subscription.link = url
            group.name = uri.getQueryParameter("name")
        } else {
            val data = uri.encodedQuery.takeIf { !it.isNullOrBlank() } ?: return
            try {
                group = KryoConverters.deserialize(
                    ProxyGroup().apply { export = true },
                    Util.zlibDecompress(Util.b64Decode(data)),
                ).apply {
                    export = false
                }
            } catch (e: Exception) {
                onMainDispatcher {
                    alert(e.readableMessage).apply { setOnDismissListener { unansweredLink = null } }.show()
                }
                return
            }
        }

        val name = group.name.takeIf { !it.isNullOrBlank() } ?: group.subscription?.link
            ?: group.subscription?.token
        if (name.isNullOrBlank()) return

        group.name = group.name.takeIf { !it.isNullOrBlank() }
            ?: ("Subscription #" + System.currentTimeMillis())

        onMainDispatcher {
            show(Destination.Groups)

            MaterialAlertDialogBuilder(this@MainActivity).setTitle(R.string.subscription_import)
                .setMessage(getString(R.string.subscription_import_message, name))
                .setPositiveButton(R.string.yes) { _, _ ->
                    runOnDefaultDispatcher {
                        finishImportSubscription(group)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener { unansweredLink = null }
                .show()
        }
    }

    private suspend fun finishImportSubscription(subscription: ProxyGroup) {
        GroupManager.createGroup(subscription)
        // Its first fetch: Tailcat profiles it brings are looked after on their own screen. Later refreshes stay put.
        if (!GroupUpdater.executeUpdate(subscription, true)) return
        if (ProfileDatabase.proxyDao.getByGroup(subscription.id).any { it.type == ProxyEntity.TYPE_TAILCAT }) {
            // Only while Groups, which the import opened, still shows: a screen the user went to meanwhile stays.
            onMainDispatcher { if (!isFinishing && !isDestroyed && currentScreen() is GroupFragment) show(Destination.Tailcat) }
        }
    }

    suspend fun importProfile(uri: Uri) {
        val profile = try {
            parseProxies(uri.toString()).getOrNull(0) ?: error(getString(R.string.no_proxies_found))
        } catch (e: Exception) {
            onMainDispatcher {
                alert(e.readableMessage).apply { setOnDismissListener { unansweredLink = null } }.show()
            }
            return
        }

        onMainDispatcher {
            MaterialAlertDialogBuilder(this@MainActivity).setTitle(R.string.profile_import)
                .setMessage(getString(R.string.profile_import_message, profile.displayName()))
                .setPositiveButton(R.string.yes) { _, _ ->
                    runOnDefaultDispatcher {
                        finishImportProfile(profile)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener { unansweredLink = null }
                .show()
        }
    }

    private suspend fun finishImportProfile(profile: AbstractBean) {
        val targetId = DataStore.selectedGroupForImport()

        storeOrExplain({ onMainDispatcher { alert(it).show() } }) { ProfileManager.createProfile(targetId, profile) } ?: return
        val group = ProfileDatabase.groupDao.getById(targetId)?.displayName().orEmpty()

        onMainDispatcher {
            // Home opens on the group that took the profile, which the message names; a Tailcat profile has its own screen.
            DataStore.selectedGroup = targetId
            DataStore.editingGroup = targetId
            show(if (profile is TailcatBean) Destination.Tailcat else Destination.Home)

            snackbar(resources.getQuantityString(R.plurals.added_to, 1, 1, group)).show()
        }
    }

    override fun missingPlugin(profileName: String, pluginName: String) {
        val pluginEntity = PluginEntry.find(pluginName)

        // unknown exe or neko plugin
        if (pluginEntity == null) {
            snackbar(getString(R.string.plugin_unknown, pluginName)).show()
            return
        }

        runOnDefaultDispatcher {
            val rejected = try {
                Plugins.inspectRejectedPlugins(pluginName)
            } catch (e: Exception) {
                Logs.w(e)
                emptyList()
            }
            onMainDispatcher {
                if (isFinishing || isDestroyed) return@onMainDispatcher
                when {
                    rejected.size > 1 -> showPluginApprovalConflict(rejected)

                    rejected.singleOrNull()?.currentFingerprints?.isNotEmpty() == true -> {
                        showPluginApprovalDialog(pluginName, rejected.single())
                    }

                    else -> showMissingPluginDialog(profileName, pluginEntity)
                }
            }
        }
    }

    private fun showMissingPluginDialog(profileName: String, pluginEntity: PluginEntry) {
        MaterialAlertDialogBuilder(this).setTitle(R.string.missing_plugin)
            .setMessage(
                getString(
                    R.string.profile_requiring_plugin,
                    profileName,
                    pluginEntity.displayName,
                ) + "\n\n" + getString(R.string.plugin_contract_required),
            )
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showPluginApprovalDialog(pluginName: String, rejection: PluginTrust.RejectedPlugin) {
        val currentFingerprints = rejection.currentFingerprints ?: return
        val fingerprintText = currentFingerprints.sorted().joinToString("\n") {
            it.chunked(2).joinToString(":").uppercase(Locale.ROOT)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.plugin_approval_title)
            .setMessage(
                getString(
                    R.string.plugin_approval_message,
                    rejection.packageName,
                    fingerprintText,
                ),
            )
            .setPositiveButton(R.string.plugin_approval_action) { _, _ ->
                approvePluginSigner(pluginName, rejection)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun approvePluginSigner(pluginName: String, displayed: PluginTrust.RejectedPlugin) {
        runOnDefaultDispatcher {
            val approved = try {
                val current = Plugins.inspectRejectedPlugins(pluginName).singleOrNull()
                if (current == null || current != displayed) {
                    false
                } else {
                    val fingerprints = current.currentFingerprints
                    val identity = if (fingerprints.isNullOrEmpty()) {
                        null
                    } else {
                        PluginTrust.approvalIdentity(current.packageName, fingerprints)
                    }
                    if (identity == null) {
                        false
                    } else {
                        DataStore.approvePluginSigner(identity)
                        true
                    }
                }
            } catch (e: Exception) {
                Logs.w(e)
                false
            }
            showPluginApprovalResult(approved)
        }
    }

    private fun showPluginApprovalResult(approved: Boolean) {
        runOnMainDispatcher {
            if (isFinishing || isDestroyed) return@runOnMainDispatcher
            snackbar(
                if (approved) {
                    getString(R.string.plugin_approval_success)
                } else {
                    getString(R.string.plugin_approval_failed)
                },
            ).show()
        }
    }

    private fun showPluginApprovalConflict(rejected: List<PluginTrust.RejectedPlugin>) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.plugin_approval_conflict_title)
            .setMessage(
                getString(
                    R.string.plugin_approval_conflict_message,
                    rejected.map { it.packageName }.distinct().sorted().joinToString("\n"),
                ),
            )
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /**
     * Shows [destination] with what it is pushed on under it, Home at the bottom (stackOf). The screen already on show
     * stays, with whatever it is doing (an export, a restore, a dialog): a notification, a link or the local API asking
     * for it again does not build it anew.
     */
    fun show(destination: Destination) {
        closeDrawer()
        if (backStack.last() == destination) {
            // One built with settings changed since (the local API can change them under it) is built anew.
            if (currentScreen()?.current() == false) hostings[destination] = hostingOf(destination) + 1
            return
        }
        Snapshot.withMutableSnapshot {
            backStack.clear()
            backStack.addAll(stackOf(destination))
        }
        savedScreens.keys.retainAll(backStack.toSet())
    }

    /** Goes back to the destination under the one on show. */
    fun pop() {
        if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
    }

    fun openDrawer() {
        drawerBuilt = true
        drawerMoves.trySend(DrawerValue.Open)
    }

    fun closeDrawer() {
        drawerMoves.trySend(DrawerValue.Closed)
    }

    /** Whether the drawer is open or opening. */
    val drawerOpen get() = drawerState.targetValue == DrawerValue.Open

    /**
     * Whether Back on Home is the platform's: from Android 12 it puts a task the launcher started in the back, as the
     * shell would, rather than ending it. Elsewhere the shell does it.
     */
    internal val leavesByPlatform get() = Build.VERSION.SDK_INT >= 31 && isTaskRoot && intent?.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER)

    /** What Back does now; read as Compose state, so the gesture previews only that. */
    internal val backStep get() = backStepOf(drawerOpen, currentScreen()?.hasBackStep == true, backStack.size)

    // How many times each destination's screen was built anew while it showed; Compose state, its fragment's key.
    private val hostings = mutableStateMapOf<Destination, Int>()

    internal fun hostingOf(destination: Destination) = hostings[destination] ?: 0

    /** The fragment of each destination on show, while it shows; Compose state. */
    private val shown = mutableStateMapOf<Destination, ToolbarFragment>()

    /** The screen on show: the fragment of the back stack's last destination. */
    fun currentScreen() = shown[backStack.last()]

    // The view that holds each destination's fragment in this activity, kept while the destination is off screen.
    private val containers = HashMap<Destination, FragmentContainerView>()

    /** The saved state of each destination in the back stack whose screen is off it and does not keep alive. */
    private val savedScreens = HashMap<Destination, Fragment.SavedState>()

    internal fun containerOf(destination: Destination) = containers.getOrPut(destination) {
        FragmentContainerView(this).apply {
            id = destination.containerId
            // The fragment saves its own views; the window's state must not restore them a second time.
            isSaveFromParentEnabled = false
        }
    }

    /**
     * Shows [destination]'s fragment in its container: the one that stayed (kept alive, or restored with the activity),
     * else a new one with its saved state.
     */
    internal fun attach(destination: Destination): ToolbarFragment {
        val manager = supportFragmentManager
        // A restored screen that rebuilds its view (Home) does so first, so the view it ends with finds its container.
        manager.executePendingTransactions()
        val fragment = addedFragment(destination)?.also {
            manager.beginTransaction().setMaxLifecycle(it, Lifecycle.State.RESUMED).commitNowAllowingStateLoss()
        } ?: addFragment(destination, Lifecycle.State.RESUMED)
        // A restored fragment made its view before its container came.
        manager.onContainerAvailable(containerOf(destination))
        shown[destination] = fragment
        return fragment
    }

    /**
     * [destination] went off screen: a fragment that keeps alive stays, paused, with its view and its work, as a hidden
     * screen did; any other leaves, its saved state kept while the destination is in the back stack.
     */
    internal fun detach(destination: Destination, fragment: ToolbarFragment) {
        if (shown[destination] === fragment) shown -= destination
        val manager = supportFragmentManager
        // The activity is going and has saved its screens: they come back with it.
        if (manager.isStateSaved || !fragment.isAdded) return
        if (fragment.keepsAlive) {
            manager.beginTransaction().setMaxLifecycle(fragment, Lifecycle.State.STARTED).commitNowAllowingStateLoss()
            return
        }
        val state = manager.saveFragmentInstanceState(fragment)
        manager.beginTransaction().remove(fragment).commitNowAllowingStateLoss()
        if (destination in backStack && state != null) savedScreens[destination] = state
    }

    /** [destination]'s fragment if it is added and was built with the settings it reads; one that was not leaves. */
    private fun addedFragment(destination: Destination): ToolbarFragment? {
        val fragment = supportFragmentManager.findFragmentByTag(destination.toString()) as? ToolbarFragment ?: return null
        if (fragment.current()) return fragment
        supportFragmentManager.beginTransaction().remove(fragment).commitNowAllowingStateLoss()
        return null
    }

    private fun addFragment(destination: Destination, maxLifecycle: Lifecycle.State): ToolbarFragment {
        val fragment = destination.newFragment().apply {
            setInitialSavedState(savedScreens.remove(destination))
            if (destination.parent != null) arguments = bundleOf(ToolbarFragment.PUSHED to true)
        }
        supportFragmentManager.beginTransaction().setReorderingAllowed(true).add(containerOf(destination), fragment, destination.toString())
            .setMaxLifecycle(fragment, maxLifecycle).commitNowAllowingStateLoss()
        return fragment
    }

    private fun restoreScreens(state: Bundle) {
        BundleCompat.getParcelableArrayList(state, BACK_STACK, Destination::class.java)?.takeIf { it.isNotEmpty() }?.let {
            backStack.clear()
            backStack.addAll(it)
        }
        val saved = BundleCompat.getParcelableArrayList(state, SAVED_SCREENS, Fragment.SavedState::class.java).orEmpty()
        BundleCompat.getParcelableArrayList(state, SAVED_DESTINATIONS, Destination::class.java).orEmpty().zip(saved).toMap(savedScreens)
        // Saved in the middle of a switch, the screen going off had not left yet: the fragments come back as the stack
        // and the keep-alive rule have them, the screen on show and those that keep alive; one under the top keeps its state.
        // Every ToolbarFragment of the activity's own manager is a destination's.
        val manager = supportFragmentManager
        for (fragment in manager.fragments) {
            if (fragment !is ToolbarFragment || fragment.keepsAlive) continue
            val destination = backStack.find { it.toString() == fragment.tag }
            if (destination == backStack.last()) continue
            if (destination != null && destination !in savedScreens) manager.saveFragmentInstanceState(fragment)?.let { savedScreens[destination] = it }
            manager.beginTransaction().remove(fragment).commitNowAllowingStateLoss()
        }
    }

    /**
     * Once start-up settles, builds the drawer's items and then the screens visited most that keep alive, paused off
     * screen, one at a time while the window is still, so the drawer and each first visit show as they would the second
     * time. A screen opened before its turn is built as usual.
     */
    private fun buildAhead() {
        val steps = ahead ?: ArrayDeque<() -> Unit>().also { steps ->
            steps += { drawerBuilt = true }
            for (destination in listOf(Destination.Groups, Destination.Routing)) steps += { keptFragment(destination) }
            ahead = steps
        }
        if (buildingAhead) return
        buildingAhead = true
        binding.root.whenStill {
            // A stopped activity cannot add screens: onResume goes on from here.
            if (isFinishing || isDestroyed || supportFragmentManager.isStateSaved) {
                buildingAhead = false
                return@whenStill false
            }
            steps.removeFirstOrNull()?.invoke()
            steps.isNotEmpty().also { buildingAhead = it }
        }
    }

    /** The steps of [buildAhead] still to run, once it has started. */
    private var ahead: ArrayDeque<() -> Unit>? = null
    private var buildingAhead = false

    /** The fragment of [destination], a screen that keeps alive: the one added, else one built now, paused off screen. */
    private fun keptFragment(destination: Destination) = addedFragment(destination) ?: addFragment(destination, Lifecycle.State.STARTED)

    /** The connect button and the stats bar show on Home, and on every screen while the user wants them there. */
    private fun fitBottomBar(destination: Destination) {
        if (destination == Destination.Home || destination == Destination.Proxies) {
            binding.stats.allowShow = true
            // Another screen may have slid the bar away; while connected it belongs on Home.
            if (DataStore.serviceState.connected) binding.stats.performShow()
            binding.fab.show()
        } else if (!DataStore.showBottomBar) {
            binding.stats.allowShow = false
            // The bar slides away by its own height, which it has only once laid out.
            binding.stats.post { binding.stats.performHide() }
            binding.fab.hide()
        }
    }

    private var backdropScreen: View? = null
    private var screenBackdrop: GlassBackdrop? = null

    /** The backdrop of the screen on show, under its bars, if it has one. */
    private fun shownBackdrop(): GlassBackdrop? {
        val view = currentScreen()?.view
        if (view !== backdropScreen) {
            backdropScreen = view
            screenBackdrop = view?.findViewById<GlassBackdropFrameLayout>(R.id.glass_content)?.backdrop
        }
        return screenBackdrop
    }

    // Home follows the connection while off screen too, so it shows the right state when it comes back.
    private fun refreshConfigurationProfileState() {
        for (destination in listOf(Destination.Home, Destination.Proxies)) {
            (supportFragmentManager.findFragmentByTag(destination.toString()) as? ConfigurationFragment)?.refreshProfileState()
        }
    }

    /** Routing, at [setting] (on its options page unless it is Split tunneling), or its options page for none. */
    fun showRoutingSetting(setting: String?) {
        (keptFragment(Destination.Routing) as RouteFragment).showSetting(setting)
        show(Destination.Routing)
    }

    /** DataStore.serviceState as it changes, for Compose screens. */
    val serviceStates get() = DataStore.serviceStates

    private fun changeState(state: BaseService.State, msg: String? = null, animate: Boolean = false) {
        DataStore.serviceState = state
        refreshConfigurationProfileState()

        binding.fab.changeState(state, animate)
        binding.stats.changeState(state)
        if (msg != null) snackbar(getString(R.string.vpn_error, msg)).show()
        if (state == BaseService.State.Connected) askForBackgroundUse()
    }

    /**
     * How far the Apply bar's top is from the bottom of the screen while it shows, in pixels, with the connect button and
     * the stats bar where they are laid out (not slid away); 0 while it does not show. Lists keep that much clear at
     * their end.
     */
    val applyBarReach = MutableStateFlow(0)

    // The room each list has taken for the Apply bar, so it can give it back exactly.
    private val applyBarRooms = WeakHashMap<View, Int>()

    /** The room [list] keeps at its end for the Apply bar now. */
    fun applyBarRoomOf(list: View) = applyBarRooms[list] ?: 0

    init {
        // Every list of the drawer's screens, whenever it is made (a group's page, a screen opened for the first time),
        // keeps its end clear of the Apply bar itself.
        supportFragmentManager.registerFragmentLifecycleCallbacks(
            object : FragmentManager.FragmentLifecycleCallbacks() {
                override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?) {
                    if (f is DialogFragment) return
                    keepClearOfApplyBar(v)
                    // A list that gets its layout manager after its view is made is found once it lays out.
                    v.doOnPreDraw { keepClearOfApplyBar(v) }
                }
            },
            true,
        )
    }

    /** Each list in [root] takes the Apply bar's height when it attaches and on every change, while it stays attached. */
    private fun keepClearOfApplyBar(root: View) {
        for (list in Glass.verticalScrollers(root)) {
            if (list in applyBarRooms) continue
            applyBarRooms[list] = 0
            (list as? ViewGroup)?.clipToPadding = false
            var following: Job? = null
            val follow = {
                following?.cancel()
                following = lifecycleScope.launch { applyBarReach.collect { fitToApplyBar(list) } }
            }
            list.addOnAttachStateChangeListener(
                object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = follow()
                    override fun onViewDetachedFromWindow(v: View) {
                        following?.cancel()
                    }
                },
            )
            if (list.isAttachedToWindow) follow()
        }
    }

    /**
     * Gives [list] the room at its end the Apply bar needs now: only what its own room (for the connect button, the
     * navigation bar) leaves short. Again whenever that own room changes, so nothing is counted twice.
     */
    fun fitToApplyBar(list: View) {
        if (list !in applyBarRooms) return
        val own = list.paddingBottom - applyBarRoomOf(list)
        val room = maxOf(0, applyBarReach.value - own)
        list.updatePadding(bottom = own + room)
        applyBarRooms[list] = room
    }

    // The last snackbar made, so it can move when the Apply bar shows or goes.
    private var lastSnackbar = WeakReference<Snackbar>(null)

    /**
     * Apply for pending split tunneling changes, on every drawer screen: a bar of its own above the navigation bar, and
     * above the connect button and the stats bar while they show, so no message takes its place.
     */
    private fun showApplyBar() {
        val bar = binding.applyBar
        // Before Android 11 a view that consumes the window insets ends their dispatch.
        bar.consumeWindowInsets = false
        bar.setContent {
            NekoTheme {
                if (rememberApplyOffered()) {
                    ApplyReloadBar(Modifier.testTag(HOME_APPLY_BAR)) {
                        if (!isFinishing && !isDestroyed) snackbar(getString(R.string.service_failed)).show()
                    }
                }
            }
        }
        // A message on screen moves above the bar when it shows, and back when it goes: a shown snackbar takes a new anchor's
        // place only at a layout its anchor listener hears.
        lifecycleScope.launch {
            applyBarReach.collect {
                lastSnackbar.get()?.takeIf { it.isShownOrQueued }?.let {
                    anchor(it)
                    it.isAnchorViewLayoutListenerEnabled = true
                    it.view.requestLayout()
                }
            }
        }
        // Follows the connect button and the stats bar as they show, hide and slide away.
        binding.coordinator.viewTreeObserver.addOnPreDrawListener {
            val nav = ViewCompat.getRootWindowInsets(bar)?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
            val bottom = binding.coordinator.height - nav
            // Where they are now, and where they are with the stats bar shown in full while it comes back with a scroll:
            // lists keep room for the latter, so it does not change while the stats bar slides away (the button cradled in
            // it moves along). A stats bar put away on purpose (Home only, not connected) takes no room.
            val returns = binding.stats.allowShow && binding.stats.hideOnScroll
            val slide = if (returns) binding.stats.translationY else 0f
            var now = bottom.toFloat()
            var shown = bottom.toFloat()
            for (dock in listOf(binding.stats, binding.fab)) {
                if (!dock.isShown) continue
                now = minOf(now, dock.y)
                shown = minOf(shown, dock.y - slide)
            }
            val shift = now - bar.bottom
            if (bar.translationY != shift) bar.translationY = shift
            applyBarReach.value = if (bar.height > 0) (binding.coordinator.height - shown).roundToInt() + bar.height else 0
            true
        }
    }

    override fun snackbarInternal(text: CharSequence): Snackbar = Snackbar.make(binding.coordinator, text, Snackbar.LENGTH_LONG).also {
        anchor(it)
        lastSnackbar = WeakReference(it)
    }

    // Messages stack above the Apply bar while it shows, else above the connect button.
    private fun anchor(snackbar: Snackbar) {
        snackbar.anchorView = when {
            applyBarReach.value > 0 -> binding.applyBar
            binding.fab.isShown -> binding.fab
            else -> null
        }
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
        changeState(state, msg, true)
    }

    // Android's battery limits can stop a connection that is up: while connected with the app on
    // screen, ask once per launch until background use is allowed or the user opts out.
    @SuppressLint("BatteryLife")
    private fun askForBackgroundUse() {
        if (backgroundUseAsked || backgroundUsePrompt?.isShowing == true) return
        if (!DataStore.askForBackgroundUse || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (NekoBox.power.isIgnoringBatteryOptimizations(packageName)) return
        val dialog = MaterialAlertDialogBuilder(this)
        // The dialog's own theme, so the box and its label take the dialog's colors.
        val prompt = LayoutDontShowAgainBinding.inflate(LayoutInflater.from(dialog.context))
        backgroundUsePrompt = dialog
            .setTitle(R.string.background_use_prompt_title)
            .setMessage(R.string.background_use_prompt_message)
            .setView(prompt.root)
            .setPositiveButton(R.string.background_use_prompt_allow) { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:$packageName".toUri()))
                } catch (_: ActivityNotFoundException) {
                    // Some builds lack the request screen but keep the list of apps; a few have neither.
                    runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                }
            }
            .setNegativeButton(R.string.background_use_prompt_later, null)
            // A dialog that goes with a recreated activity is not dismissed, so the new one asks again.
            .setOnDismissListener {
                backgroundUseAsked = true
                if (prompt.dontShowAgain.isChecked) DataStore.askForBackgroundUse = false
            }
            .show()
    }

    // Set once the prompt is answered and kept across recreation: reconnects and server switches in
    // this launch don't ask again.
    private var backgroundUseAsked = false
    private var backgroundUsePrompt: AlertDialog? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(BACKGROUND_USE_ASKED, backgroundUseAsked)
        outState.putParcelableArrayList(BACK_STACK, ArrayList(backStack))
        outState.putBoolean(DRAWER_OPEN, drawerOpen)
        outState.putBoolean(LAUNCH_LINK_UNANSWERED, unansweredLink != null && unansweredLink == intent?.data)
        outState.putParcelableArrayList(SAVED_DESTINATIONS, ArrayList(savedScreens.keys))
        outState.putParcelableArrayList(SAVED_SCREENS, ArrayList(savedScreens.values))
    }

    val connection = NekoBoxConnection(NekoBoxConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND, true)
    override fun onServiceConnected(service: INekoBoxService) {
        changeState(
            try {
                BaseService.State.values()[service.state]
            } catch (_: RemoteException) {
                BaseService.State.Idle
            },
        )
        TailcatRowStates.update(
            try {
                service.tailcatStates()
            } catch (_: RemoteException) {
                null
            },
        )
    }

    override fun onServiceDisconnected() {
        changeState(BaseService.State.Idle)
        TailcatRowStates.update(null)
    }

    override fun onBinderDied() {
        // No onServiceDisconnected comes first: the state the dead service reported ends here. A change of the service
        // mode also comes here, from the thread that changed it.
        runOnMainDispatcher { changeState(BaseService.State.Idle) }
        TailcatRowStates.update(null)
        connection.disconnect(this)
        connection.connect(this, this)
    }

    override fun cbTailcatStates(json: String) = TailcatRowStates.update(json)

    /** Starts the service for the selected profile, asking for the VPN permission first where needed. */
    fun startConnecting() = connect.launch(null)

    private val connect = registerForActivityResult(VpnRequestActivity.StartService()) {
        if (it) snackbar(R.string.vpn_permission_denied).show()
    }

    // may NOT called when app is in background
    // ONLY do UI update here, write DB in bg process
    override fun cbSpeedUpdate(stats: SpeedDisplayData) {
        binding.stats.updateSpeed(stats.txRateProxy, stats.rxRateProxy)
    }

    override fun cbTrafficUpdate(data: TrafficData) {
        runOnDefaultDispatcher {
            ProfileManager.postUpdate(data)
        }
    }

    override fun cbTrafficUpdateList(data: List<TrafficData>) {
        runOnDefaultDispatcher {
            ProfileManager.postUpdate(data)
        }
    }

    override fun cbSelectorUpdate(id: Long) {
        val old = DataStore.selectedProxy
        DataStore.selectedProxy = id
        DataStore.currentProfile = id
        refreshConfigurationProfileState()
        runOnDefaultDispatcher {
            ProfileManager.postUpdate(old, true)
            ProfileManager.postUpdate(id, true)
        }
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        if (key == Key.SERVICE_MODE) onBinderDied()
    }

    override fun onStart() {
        connection.updateConnectionId(NekoBoxConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND)
        super.onStart()
        // A visible app may start the watcher, which brings it back after a force stop or a
        // refused background restart.
        NetworkAutomationService.sync(applicationContext)
    }

    override fun onStop() {
        connection.updateConnectionId(NekoBoxConnection.CONNECTION_ID_MAIN_ACTIVITY_BACKGROUND)
        super.onStop()
    }

    private fun home() = currentScreen() as? ConfigurationFragment

    // Compose screens take the system's Back gesture only.
    override fun canSwipeBack() = currentScreen() !is ComposeToolbarFragment &&
        home().let { wideSwipeAllowed(drawerOpen, it?.searchOpen, it?.atFirstGroup == true) }

    // On the first group nothing lies to the left, so a swipe from anywhere on the list opens the drawer.
    override fun wideSwipeZone() = if (home()?.let { it.atFirstGroup && !it.searchOpen } == true) 1f else super.wideSwipeZone()

    override fun onWideSwipe() {
        val home = home() ?: return super.onWideSwipe()
        // Home is the root: the swipe closes an open search, else opens the drawer.
        if (!home.closeSearch()) openDrawer()
    }

    override fun onDestroy() {
        super.onDestroy()
        GroupManager.userInterface = null
        DataStore.configurationStore.unregisterChangeListener(this)
        connection.disconnect(this)
        // No callback tells a connection given up: its rows' states end here.
        TailcatRowStates.update(null)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            // The drawer takes the focus as it opens; the key is spent on that, not passed to the screen.
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (super.onKeyDown(keyCode, event)) return true
                openDrawer()
                return true
            }

            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (drawerOpen) {
                    closeDrawer()
                    return true
                }
            }
        }

        if (super.onKeyDown(keyCode, event)) return true
        if (drawerOpen) return false

        val fragment = currentScreen()
        return fragment != null && fragment.onKeyDown(keyCode, event)
    }
}

private const val BACKGROUND_USE_ASKED = "backgroundUseAsked"
private const val BACK_STACK = "backStack"
private const val DRAWER_OPEN = "drawerOpen"
private const val LAUNCH_LINK_UNANSWERED = "launchLinkUnanswered"

/**
 * The import link whose question is not answered yet, in memory only (a link can hold credentials): the activity
 * recreated asks again.
 */
private var unansweredLink: Uri? = null
private const val SAVED_DESTINATIONS = "savedDestinations"
private const val SAVED_SCREENS = "savedScreens"

/**
 * Whether the wide swipe may start: never over an open drawer. On Home ([searchOpen] not null) a
 * sideways swipe moves between the groups, so the wide swipe only closes an open search, or opens
 * the drawer from the [firstGroup], where nothing lies to the left.
 */
internal fun wideSwipeAllowed(drawerOpen: Boolean, searchOpen: Boolean?, firstGroup: Boolean) = !drawerOpen && (searchOpen != false || firstGroup)
