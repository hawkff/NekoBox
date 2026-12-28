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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.EaseInExpo
import androidx.compose.animation.core.EaseOutExpo
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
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
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentContainerView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
import xyz.nekobyte.nekobox.bg.NetworkAutomation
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
import xyz.nekobyte.nekobox.database.preference.RoomPreferenceDataStore
import xyz.nekobyte.nekobox.databinding.LayoutDontShowAgainBinding
import xyz.nekobyte.nekobox.databinding.LayoutMainBinding
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.dns.DnsSources
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.PluginEntry
import xyz.nekobyte.nekobox.group.GroupInterfaceAdapter
import xyz.nekobyte.nekobox.group.GroupUpdater
import xyz.nekobyte.nekobox.group.ImportReport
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
import xyz.nekobyte.nekobox.ui.compose.GlassHost
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.utils.Util
import xyz.nekobyte.nekobox.widget.glass.WarmUp
import java.lang.ref.WeakReference
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity :
    ThemedActivity(),
    NekoBoxConnection.Callback,
    OnPreferenceDataStoreChangeListener {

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

    /** The window's liquid glass as the shell made it (MainShell); null while glass is off. */
    internal var shellGlass: GlassHost? = null

    /** The connect button and the stats bar, drawn by the shell (MainShell). */
    val bottomRoom = BottomRoomState(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The render thread loads the first frame's GPU programs while the screen is being built.
        WarmUp.start(this)
        // The first plural the process shows loads the locale's plural rules (~80 ms on a slow phone); Home's section
        // headers would pay it in the frame that fills the list.
        runOnDefaultDispatcher { resources.getQuantityString(R.plurals.group_profiles, 2, 2) }
        MessageStore.setCurrentActivity(this)
        backgroundUseAsked = savedInstanceState?.getBoolean(BACKGROUND_USE_ASKED) == true
        pendingDnsMode = savedInstanceState?.getString(PENDING_DNS_MODE)?.let { name -> DnsMode.entries.firstOrNull { it.name == name } }
        if (savedInstanceState != null) restoreScreens(savedInstanceState)
        drawerState = DrawerState(if (savedInstanceState?.getBoolean(DRAWER_OPEN) == true) DrawerValue.Open else DrawerValue.Closed)
        // A recreated activity builds the drawer's items now, so it opens with them.
        drawerBuilt = savedInstanceState != null

        binding = LayoutMainBinding.inflate(layoutInflater)

        binding.root.postDelayed(::buildAhead, 2000)
        // The connect button and the stats bar follow the screen on show.
        lifecycleScope.launch { snapshotFlow { backStack.last() }.collect { fitBottomBar(it) } }
        binding.destinations.apply {
            // Before Android 11 a view that consumes the window insets ends their dispatch: the views after it would get none.
            consumeWindowInsets = false
            setContent { NekoTheme { Destinations(this@MainActivity) } }
        }

        setComposeContent { NekoTheme { MainShell(this) { AndroidView({ binding.root }, Modifier.fillMaxSize()) } } }
        // A recreated activity asks again until the user answers; the dialog itself is not restored.
        askHelpToImprove()
        changeState(BaseService.State.Idle)
        connection.connect(this, this)
        savedInstanceState?.getString(APPROVED_DNS_MODE)?.let { name ->
            DnsMode.entries.singleOrNull { it.name == name && it != DnsMode.PROFILE }?.let(::startLocalDns)
        }
        DataStore.configurationStore.registerChangeListener(this)
        GroupManager.userInterface = GroupInterfaceAdapter(this)
        showApplyBar()

        // Not when Recents reopens a task the notification started: that offer was answered.
        val fromHistory = (intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        val freshLaunch = savedInstanceState == null && !fromHistory
        checkReminderOnFocus = freshLaunch && intent?.action == Intent.ACTION_MAIN
        offerStartLink(savedInstanceState)
        if (intent?.action in setOf(AppUpdates.ACTION_OFFER, AutoBackupWorker.ACTION_OPEN_BACKUP, TailcatFragment.ACTION_OPEN) && freshLaunch) {
            onNewIntent(intent)
        }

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

    private var checkReminderOnFocus = false
    private var updateReminder: AlertDialog? = null
    private var reviewingUpdate = false

    private fun reviewUpdate() {
        if (reviewingUpdate) return
        reviewingUpdate = true
        checkForUpdate {
            reviewingUpdate = false
            retryBackgroundUse()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        LocalApiAccess.clearCopiedToken(this)
        if (checkReminderOnFocus) {
            checkReminderOnFocus = false
            showLaunchReminder()
        }
        retryBackgroundUse()
    }

    private fun showLaunchReminder() {
        if (isPreview || isFinishing || isDestroyed || reviewingUpdate || backStack.last() != Destination.Home || drawerOpen || offerShown || backgroundUsePrompt?.isShowing == true) return
        // Use the daily check's result. Only a tap fetches the latest notes and offers to install.
        val version = AppUpdates.launchReminderVersion() ?: return
        updateReminder = MaterialAlertDialogBuilder(this)
            .setMessage(getString(R.string.app_update_available, version))
            .setPositiveButton(R.string.app_update_review) { _, _ -> reviewUpdate() }
            .setNegativeButton(R.string.app_update_snooze) { _, _ -> AppUpdates.snooze(version) }
            .setOnCancelListener { AppUpdates.snooze(version) }
            .setOnDismissListener { retryBackgroundUse() }
            .create().apply {
                setOnShowListener { if (!AppUpdates.launchReminderShown(version)) dismiss() }
                show()
            }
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
        checkReminderOnFocus = intent.action == Intent.ACTION_MAIN && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
        if (!checkReminderOnFocus) updateReminder?.dismiss()
        LocalApiAccess.sync(this)

        if (intent.action == AppUpdates.ACTION_OFFER) {
            // The notification's Update action leaves it showing.
            NotificationManagerCompat.from(this).cancel(AppUpdates.NOTIFICATION_TAG, 0)
            reviewUpdate()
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
        offerLink(intent)
    }

    /**
     * Home's link offers, oldest first: the link that started Home (once per launch) and every link delivered since. One
     * shows at a time; each leaves the queue on its own when it is answered (its profile preview returned, its question
     * replied to or cancelled, its error dismissed), and the next shows. A profile offer whose preview is open stays at the
     * head until the preview returns, so queued profile links open one preview at a time. A recreation shows the head again. The links stay
     * in memory, out of the saved state (they can carry credentials), so process death loses the delivered ones; the
     * starting one comes back with the activity's intent until it has been answered.
     */
    class LinkOffers : ViewModel() {
        class Offer(val link: Intent, val start: Boolean) {
            var previewing = false
        }

        val queue = ArrayDeque<Offer>()
        var startQueued = false
    }

    private val linkOffers by viewModels<LinkOffers>()

    // Whether this window shows the head offer: a recreated Home shows it again.
    private var offerShown = false
    private var startLinkAnswered = false

    private fun offerStartLink(savedInstanceState: Bundle?) {
        startLinkAnswered = savedInstanceState?.getBoolean(START_LINK_ANSWERED) == true
        if (!linkOffers.startQueued) {
            linkOffers.startQueued = true
            val link = intent
            if (link?.action == Intent.ACTION_VIEW && link.data != null && !startLinkAnswered) linkOffers.queue.addLast(LinkOffers.Offer(link, true))
        }
        showLinkOffer()
    }

    private fun offerLink(link: Intent) {
        if (link.data == null) return
        linkOffers.queue.addLast(LinkOffers.Offer(link, false))
        showLinkOffer()
    }

    private fun showLinkOffer() {
        if (offerShown || isFinishing || isDestroyed) return
        val offer = linkOffers.queue.firstOrNull() ?: return
        // Its preview is open: its answer (reviewImport) moves the queue on.
        if (offer.previewing) return
        val uri = offer.link.data!!
        offerShown = true
        val answered = { answerLinkOffer(offer) }
        val opened = {
            offer.previewing = true
            // Opened: process death, which loses the queue, does not offer the starting link again.
            if (offer.start) startLinkAnswered = true
        }
        runOnDefaultDispatcher {
            when {
                (uri.scheme == "sn" && uri.host == "subscription") || uri.scheme == "clash" -> importSubscription(uri, answered)
                uri.scheme == "sn" && uri.host == "routing" -> importRoutingProfile(uri, answered)
                else -> importProfile(uri, answered, opened)
            }
        }
    }

    private fun answerLinkOffer(offer: LinkOffers.Offer) {
        linkOffers.queue.remove(offer)
        if (offer.start) startLinkAnswered = true
        offerShown = false
        showLinkOffer()
    }

    // [answered] runs once the offer is answered: replied to, cancelled, or its error dismissed.
    private suspend fun importRoutingProfile(uri: Uri, answered: () -> Unit) {
        val candidate = RoutingProfiles.parse(uri.toString())
        onMainDispatcher {
            // A Home recreated meanwhile shows the offer itself.
            if (isFinishing || isDestroyed) return@onMainDispatcher
            if (candidate == null) {
                alert(getString(R.string.routing_profile_import_invalid)).apply { setOnDismissListener { answered() } }.show()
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
                .setOnDismissListener { answered() }
                .show()
        }
    }

    fun urlTest(): Int {
        if (!DataStore.serviceState.connected || connection.service == null) {
            error("not started")
        }
        return connection.service!!.urlTest()
    }

    /** Asks before importing the subscription of [uri]; [answered] runs once it is replied to, cancelled or refused. */
    suspend fun importSubscription(uri: Uri, answered: () -> Unit = {}) {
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
            val data = uri.encodedQuery.takeIf { !it.isNullOrBlank() } ?: return onMainDispatcher { answered() }
            try {
                group = KryoConverters.deserialize(
                    ProxyGroup().apply { export = true },
                    Util.zlibDecompress(Util.b64Decode(data)),
                ).apply {
                    export = false
                }
            } catch (e: Exception) {
                onMainDispatcher {
                    if (!isFinishing && !isDestroyed) alert(e.readableMessage).apply { setOnDismissListener { answered() } }.show()
                }
                return
            }
        }

        val name = group.name.takeIf { !it.isNullOrBlank() } ?: group.subscription?.link
            ?: group.subscription?.token
        if (name.isNullOrBlank()) return onMainDispatcher { answered() }

        group.name = group.name.takeIf { !it.isNullOrBlank() }
            ?: ("Subscription #" + System.currentTimeMillis())

        onMainDispatcher {
            if (isFinishing || isDestroyed) return@onMainDispatcher
            show(Destination.Groups)

            MaterialAlertDialogBuilder(this@MainActivity).setTitle(R.string.subscription_import)
                .setMessage(getString(R.string.subscription_import_message, name))
                .setPositiveButton(R.string.yes) { _, _ ->
                    runOnDefaultDispatcher {
                        finishImportSubscription(group)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener { answered() }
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

    // [opened] runs once the preview opens, [answered] once the link's error is dismissed; a recreated Home offers it again
    // otherwise.
    private suspend fun importProfile(uri: Uri, answered: () -> Unit, opened: () -> Unit) {
        val intent = try {
            val report = ImportReport()
            val profile = parseProxies(uri.toString(), report).firstOrNull() ?: error(report.reasons.firstOrNull() ?: getString(R.string.no_proxies_found))
            ImportPreviewActivity.intent(this, listOf(profile))
        } catch (e: Exception) {
            onMainDispatcher {
                if (!isFinishing && !isDestroyed) alert(e.readableMessage).apply { setOnDismissListener { answered() } }.show()
            }
            return
        }
        onMainDispatcher {
            val open = !isFinishing && !isDestroyed
            // A preview that cannot start is answered: nothing would come back to move the queue on.
            if (ImportPreviewActivity.launch(reviewImport, intent, open)) {
                opened()
            } else if (open) {
                answered()
            }
        }
    }

    // Home opens on the group that took the profile, which the message names; a Tailcat profile has its own screen.
    // The answer comes while this activity starts: the screen changes once it is back.
    private val reviewImport = registerForActivityResult(ImportPreviewActivity.Review()) { result ->
        // Imported or closed, the profile offer is answered and the next one may show.
        linkOffers.queue.firstOrNull()?.takeIf { it.previewing }?.let(::answerLinkOffer)
        if (result == null) return@registerForActivityResult
        DataStore.selectedGroup = result.groupId
        DataStore.editingGroup = result.groupId
        lifecycleScope.launch(Dispatchers.Main) {
            withResumed {
                show(if (result.tailcat) Destination.Tailcat else Destination.Home)
                snackbar(resources.getQuantityString(R.plurals.added_to, result.count, result.count, result.groupName)).show()
            }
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
            if (backStack == stackOf(destination)) return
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
     * Whether Back on Home is the platform's: from Android 12 it puts a task started from a launcher entry (the app's
     * icon) in the back, as the shell would, and from Android 14 only one the home screen started; any other root it
     * ends. Elsewhere the shell does it.
     */
    internal val leavesByPlatform get() = Build.VERSION.SDK_INT >= 31 && isTaskRoot && startedFromTheIcon

    private val startedFromTheIcon by lazy {
        val start = intent ?: return@lazy false
        val entries = packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(packageName), 0)
        val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        start.action == Intent.ACTION_MAIN && start.hasCategory(Intent.CATEGORY_LAUNCHER) && entries.any { it.activityInfo.name == start.component?.className } &&
            (Build.VERSION.SDK_INT < 34 || (home != null && referrer?.host == home))
    }

    /** What Back does now; read as Compose state, so the gesture previews only that. */
    internal val backStep get() = backStepOf(drawerOpen, currentScreen()?.hasBackStep == true, backStack.size)

    // How many times each destination's screen was built anew while it showed; Compose state, its fragment's key.
    private val hostings = mutableStateMapOf<Destination, Int>()

    internal fun hostingOf(destination: Destination) = hostings[destination] ?: 0

    /** The fragment of each destination on show, while it shows; Compose state. */
    private val shown = mutableStateMapOf<Destination, ComposeToolbarFragment>()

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
    internal fun attach(destination: Destination): ComposeToolbarFragment {
        val manager = supportFragmentManager
        // A restored screen that rebuilds its view (Home) does so first, so the view it ends with finds its container.
        manager.executePendingTransactions()
        // Under the top, as the Back gesture previews it, a screen is shown but not resumed: what it would start on
        // resuming (a dialog, a request) waits until Back goes there (resumeOnTop).
        val state = if (destination == backStack.last()) Lifecycle.State.RESUMED else Lifecycle.State.STARTED
        val fragment = addedFragment(destination)?.also {
            manager.beginTransaction().setMaxLifecycle(it, state).commitNowAllowingStateLoss()
        } ?: addFragment(destination, state)
        // A restored fragment made its view before its container came.
        manager.onContainerAvailable(containerOf(destination))
        shown[destination] = fragment
        return fragment
    }

    /** [destination] shows on top of the back stack now, as after a Back that went to it: it resumes. */
    internal fun resumeOnTop(destination: Destination) {
        val fragment = shown[destination] ?: return
        val manager = supportFragmentManager
        if (manager.isStateSaved || !fragment.isAdded || destination != backStack.last()) return
        manager.beginTransaction().setMaxLifecycle(fragment, Lifecycle.State.RESUMED).commitNowAllowingStateLoss()
    }

    /**
     * [destination] went off screen: a fragment that keeps alive stays, paused, with its view and its work, as a hidden
     * screen did; any other leaves, its saved state kept while the destination is in the back stack.
     */
    internal fun detach(destination: Destination, fragment: ComposeToolbarFragment) {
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
    private fun addedFragment(destination: Destination): ComposeToolbarFragment? {
        val fragment = supportFragmentManager.findFragmentByTag(destination.toString()) as? ComposeToolbarFragment ?: return null
        if (fragment.current()) return fragment
        supportFragmentManager.beginTransaction().remove(fragment).commitNowAllowingStateLoss()
        return null
    }

    private fun addFragment(destination: Destination, maxLifecycle: Lifecycle.State): ComposeToolbarFragment {
        val fragment = destination.newFragment().apply {
            setInitialSavedState(savedScreens.remove(destination))
            if (destination.parent != null) arguments = bundleOf(ComposeToolbarFragment.PUSHED to true)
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
        // Every ComposeToolbarFragment of the activity's own manager is a destination's.
        val manager = supportFragmentManager
        for (fragment in manager.fragments) {
            if (fragment !is ComposeToolbarFragment) continue
            val destination = backStack.find { it.toString() == fragment.tag }
            if (destination == backStack.last()) continue
            // One that keeps alive stays, paused as the others off screen are; the shell resumes it when it shows.
            if (fragment.keepsAlive) {
                manager.beginTransaction().setMaxLifecycle(fragment, Lifecycle.State.STARTED).commitNowAllowingStateLoss()
                continue
            }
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

    /** The fragment of [destination]: the one added, else one built now, paused off screen. */
    private fun keptFragment(destination: Destination) = addedFragment(destination) ?: addFragment(destination, Lifecycle.State.STARTED)

    /** A scroll on the previous screen never decides whether the button shows on the next one. */
    private fun fitBottomBar(destination: Destination) {
        bottomRoom.statsAllowed = destination == Destination.Home || destination == Destination.Proxies || DataStore.showBottomBar
        bottomRoom.orbScroll.reset()
        if (!bottomRoom.statsAllowed) {
            bottomRoom.hideStats()
        } else if (DataStore.serviceState.connected) {
            bottomRoom.showStats()
        }
    }

    /** The connect button switches between the selected profile and local protection when enabled. */
    internal fun connectOrStop() {
        when {
            DataStore.serviceState.canStop -> NekoBox.toggleService()

            DnsSettings.protectingLocally -> return

            DnsSettings.local -> requestLocalDns(DnsSettings.mode)

            // Without a profile the start would end at once, after the VPN permission dialog on a first run.
            DataStore.selectedProxy == 0L -> {
                bottomRoom.orb?.reject()
                snackbar(R.string.profile_empty).show()
            }

            else -> connect.launch(null)
        }
    }

    private var pendingDnsMode: DnsMode? = null
    private var approvedDnsMode: DnsMode? = null
    private val dnsPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val requested = pendingDnsMode
        pendingDnsMode = null
        if (result.resultCode == RESULT_OK && requested != null) startLocalDns(requested) else snackbar(R.string.vpn_permission_denied).show()
    }

    private fun requestLocalDns(mode: DnsMode) {
        if (DataStore.serviceMode != Key.MODE_VPN || DnsSettings.endpoint == null) {
            show(Destination.Dns)
            snackbar(R.string.dns_service_invalid).show()
            return
        }
        fun prepare() {
            if (mode != DnsSettings.selectedMode || pendingDnsMode != null || approvedDnsMode != null || DataStore.serviceState != BaseService.State.Stopped) return
            val intent = android.net.VpnService.prepare(this)
            if (intent == null) {
                startLocalDns(mode)
            } else {
                pendingDnsMode = mode
                dnsPermission.launch(intent)
            }
        }
        if (NetworkAutomation.otherVpnActive()) {
            MaterialAlertDialogBuilder(this).setMessage(R.string.dns_mode_replace_vpn)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.connect) { _, _ -> prepare() }.show()
        } else {
            prepare()
        }
    }

    private fun startLocalDns(mode: DnsMode) {
        approvedDnsMode = mode
        lifecycleScope.launch {
            try {
                // VPN consent can return to a recreated activity before its service binding.
                DataStore.configurationStore.awaitWrites()
                val bound = serviceStates.first { it != BaseService.State.Idle }
                if (bound == BaseService.State.Stopped && mode == DnsSettings.selectedMode) NekoBox.startLocalService(mode)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                snackbar(R.string.dns_service_invalid).show()
            } finally {
                approvedDnsMode = null
            }
        }
    }

    // Home follows the connection while off screen too, so it shows the right state when it comes back.
    private fun refreshConfigurationProfileState() {
        for (destination in listOf(Destination.Home, Destination.Proxies)) {
            (supportFragmentManager.findFragmentByTag(destination.toString()) as? ConfigurationFragment)?.refreshProfileState()
        }
    }

    /** A search result keeps Settings underneath DNS; the drawer and local API open it on Home. */
    internal fun openDnsSettings(setting: String?) {
        if (backStack.last() != Destination.Settings) return
        (keptFragment(Destination.Dns) as DnsFragment).highlight = setting
        backStack.add(Destination.Dns)
    }

    /** The Connection shortcut keeps its page underneath Routing, unlike the drawer and search. */
    internal fun openLanSettings() {
        if (backStack.last() != Destination.Settings) return
        (keptFragment(Destination.Routing) as RouteFragment).showPage(options = true, setting = Key.BYPASS_LAN)
        backStack.add(Destination.Routing)
    }

    /** Routing at its rules, or with [options] at its options page, there at [setting] when given. */
    fun showRouting(options: Boolean, setting: String? = null) {
        (keptFragment(Destination.Routing) as RouteFragment).showPage(options, setting)
        show(Destination.Routing)
    }

    /** DataStore.serviceState as it changes, for Compose screens. */
    val serviceStates get() = DataStore.serviceStates

    // A new lookup for each connection, even if a restart reused the binder while a menu was open.
    internal var runningEngineSummary by mutableStateOf<EngineSummaryReader?>(null)
        private set

    private fun changeState(state: BaseService.State, msg: String? = null, animate: Boolean = false) {
        DataStore.serviceState = state
        runningEngineSummary = connection.service?.takeIf { state.connected }?.let { service ->
            EngineSummaryReader { id -> service.engineSummary(id) }
        }
        refreshConfigurationProfileState()

        bottomRoom.changeState(state, animate, msg)
        if (msg != null) snackbar(getString(R.string.vpn_error, msg)).show()
        if (state == BaseService.State.Connected) {
            askForBackgroundUse()
            // A scheduled update can run while no activity is bound to the filtering service.
            val service = connection.service ?: return
            val session = runningEngineSummary
            lifecycleScope.launch(Dispatchers.IO) {
                val active = runCatching { service.dnsListRevision }.getOrNull() ?: return@launch
                onMainDispatcher {
                    if (runningEngineSummary === session) bottomRoom.refreshConnectedStatus(filtered = true)
                }
                if (active != DnsSources.revision(DnsSources.read()) && connection.service === service) ServiceReload.changed()
            }
        }
    }

    /**
     * How far the Apply bar's top is from the bottom of the screen while it shows, in pixels, with the connect button and
     * the stats bar where they are laid out (not slid away); 0 while it does not show. Lists keep that much clear at
     * their end.
     */
    val applyBarReach = MutableStateFlow(0)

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
                // It slides and fades at its full height, so lists and messages make room for it once each way.
                AnimatedVisibility(
                    rememberApplyOffered(),
                    enter = slideInVertically(tween(250, easing = EaseOutExpo)) { it } + fadeIn(tween(200, easing = EaseOutExpo)),
                    exit = slideOutVertically(tween(150, easing = EaseInExpo)) { it } + fadeOut(tween(150, easing = EaseInExpo)),
                ) {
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
                if (it > 0) bottomRoom.orbScroll.reset()
                lastSnackbar.get()?.takeIf { it.isShownOrQueued }?.let {
                    anchor(it)
                    it.isAnchorViewLayoutListenerEnabled = true
                    it.view.requestLayout()
                }
            }
        }
        // Follows the connect button and the stats bar as they show, hide and slide away: as the shell places them, and
        // as the Apply bar itself changes.
        bottomRoom.onPlaced = ::followBottomRoom
        binding.coordinator.viewTreeObserver.addOnPreDrawListener {
            followBottomRoom()
            true
        }
    }

    private fun followBottomRoom() {
        val bar = binding.applyBar
        val anchor = binding.orbAnchor
        // The button's anchor stands where the button is, for messages and lists to keep clear of.
        anchor.visibility = if (bottomRoom.orbVisible) View.VISIBLE else View.INVISIBLE
        if (anchor.height > 0 && bottomRoom.orbTop.isFinite()) anchor.translationY = bottomRoom.orbTop - anchor.top
        val nav = ViewCompat.getRootWindowInsets(bar)?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
        val bottom = binding.coordinator.height - nav
        // Where they are now, and where they are with the stats bar shown in full while it comes back with a scroll:
        // lists keep room for the latter, so it does not change while the stats bar slides away (the button cradled in
        // it moves along). A stats bar put away on purpose (Home only, not connected) takes no room.
        val returns = bottomRoom.statsAllowed && bottomRoom.hideOnScroll
        val orbTop = if (bottomRoom.orbVisible) bottomRoom.orbTop else Float.POSITIVE_INFINITY
        val now = shownDockTop(bottom.toFloat(), bottomRoom.statsTop, 0f, orbTop, 0f)
        val shown = if (returns) shownDockTop(bottom.toFloat(), bottomRoom.statsTop, bottomRoom.statsSlide, orbTop, bottomRoom.orbSlide) else now
        val shift = now - bar.bottom
        if (bar.translationY != shift) bar.translationY = shift
        applyBarReach.value = if (bar.height > 0) (binding.coordinator.height - shown).roundToInt() + bar.height else 0
    }

    override fun snackbarInternal(text: CharSequence): Snackbar = Snackbar.make(binding.coordinator, text, Snackbar.LENGTH_LONG).also {
        anchor(it)
        lastSnackbar = WeakReference(it)
    }

    // Messages stack above the Apply bar while it shows, else above the connect button.
    private fun anchor(snackbar: Snackbar) {
        snackbar.anchorView = when {
            applyBarReach.value > 0 -> binding.applyBar
            binding.orbAnchor.isShown -> binding.orbAnchor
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
        if (backgroundUseAsked || backgroundUsePrompt?.isShowing == true || isFinishing || isDestroyed) return
        if (!DataStore.askForBackgroundUse || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        backgroundUseDeferred = reviewingUpdate || updateReminder?.isShowing == true || !hasWindowFocus()
        if (backgroundUseDeferred) return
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
    private var backgroundUseDeferred = false

    private fun retryBackgroundUse() {
        if (backgroundUseDeferred && DataStore.serviceState.connected) askForBackgroundUse()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(BACKGROUND_USE_ASKED, backgroundUseAsked)
        outState.putString(PENDING_DNS_MODE, pendingDnsMode?.name)
        outState.putString(APPROVED_DNS_MODE, approvedDnsMode?.name)
        outState.putParcelableArrayList(BACK_STACK, ArrayList(backStack))
        outState.putBoolean(DRAWER_OPEN, drawerOpen)
        outState.putParcelableArrayList(SAVED_DESTINATIONS, ArrayList(savedScreens.keys))
        outState.putParcelableArrayList(SAVED_SCREENS, ArrayList(savedScreens.values))
        outState.putBoolean(START_LINK_ANSWERED, startLinkAnswered)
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
        if (it) {
            bottomRoom.orb?.reject()
            snackbar(R.string.vpn_permission_denied).show()
        }
    }

    // may NOT called when app is in background
    // ONLY do UI update here, write DB in bg process
    override fun cbSpeedUpdate(stats: SpeedDisplayData) {
        bottomRoom.updateSpeed(stats.txRateProxy, stats.rxRateProxy)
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
        bottomRoom.refreshConnectedStatus()
        runOnDefaultDispatcher {
            ProfileManager.postUpdate(old, true)
            ProfileManager.postUpdate(id, true)
        }
    }

    override fun onPreferenceDataStoreChanged(store: RoomPreferenceDataStore, key: String) {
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

    override fun onDestroy() {
        bottomRoom.orbScroll.dispose()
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

        return super.onKeyDown(keyCode, event)
    }
}

private const val BACKGROUND_USE_ASKED = "backgroundUseAsked"
private const val PENDING_DNS_MODE = "pendingDnsMode"
private const val APPROVED_DNS_MODE = "approvedDnsMode"
private const val BACK_STACK = "backStack"
private const val DRAWER_OPEN = "drawerOpen"
private const val SAVED_DESTINATIONS = "savedDestinations"
private const val SAVED_SCREENS = "savedScreens"
private const val START_LINK_ANSWERED = "startLinkAnswered"
