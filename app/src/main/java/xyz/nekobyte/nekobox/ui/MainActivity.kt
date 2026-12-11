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
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.activity.addCallback
import androidx.activity.viewModels
import androidx.annotation.IdRes
import androidx.appcompat.app.AlertDialog
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isNotEmpty
import androidx.core.view.updatePadding
import androidx.drawerlayout.widget.DrawerLayout
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import androidx.preference.PreferenceDataStore
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.navigation.NavigationView
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.PluginEntry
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
    FabContainer,
    NavigationView.OnNavigationItemSelectedListener {

    lateinit var binding: LayoutMainBinding
    lateinit var navigation: NavigationView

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

        binding = LayoutMainBinding.inflate(layoutInflater)
        // Home's rows are made off the main thread from the first frame on, before the profiles come; started sooner,
        // they would hold up that frame, which inflates on the main thread from the same resources.
        binding.root.doOnPreDraw { binding.root.post { rowWarmup.start(lifecycleScope) } }
        // One drawer for every theme. Black used a second one whose solid item fill hid the checked item's name.
        navigation = binding.navView
        navigation.setNavigationItemSelectedListener(this)
        // The drawer's items are built after start-up (see buildAhead), or as the drawer starts to open if sooner.
        // A recreated activity builds them now, so the drawer restores its checked item, and opens with items.
        if (savedInstanceState != null) buildDrawerMenu()
        binding.drawerLayout.addDrawerListener(
            object : DrawerLayout.SimpleDrawerListener() {
                override fun onDrawerStateChanged(newState: Int) {
                    if (newState != DrawerLayout.STATE_IDLE) buildDrawerMenu()
                }
            },
        )
        if (Glass.enabled) decorateGlass()

        binding.root.postDelayed(::buildAhead, 2000)
        if (savedInstanceState == null) {
            displayFragmentWithId(R.id.nav_configuration)
        } else {
            // A recreated activity, after a theme or glass change, restores its screen without displayFragment.
            currentScreen()?.let(::fitBottomBar)
        }
        onBackPressedDispatcher.addCallback {
            val current = currentScreen()
            // An open drawer goes first: Back closes it, and leaves the screen as it was.
            when {
                binding.drawerLayout.isOpen -> binding.drawerLayout.close()
                current?.onBackPressed() == true -> Unit
                current is ConfigurationFragment && !current.proxies -> moveTaskToBack(true)
                else -> displayFragmentWithId(R.id.nav_configuration)
            }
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

        setContentView(binding.root)
        // A recreated activity asks again until the user answers; the dialog itself is not restored.
        askHelpToImprove()
        changeState(BaseService.State.Idle)
        connection.connect(this, this)
        DataStore.configurationStore.registerChangeListener(this)
        GroupManager.userInterface = GroupInterfaceAdapter(this)
        showApplyBar()

        // Not when Recents reopens a task the notification started: that offer was answered.
        val fromHistory = (intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        val fromNotification = savedInstanceState == null && !fromHistory
        offerStartLink(savedInstanceState)
        if (intent?.action in setOf(AppUpdates.ACTION_OFFER, AutoBackupWorker.ACTION_OPEN_BACKUP, TailcatFragment.ACTION_OPEN) && fromNotification) {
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

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) LocalApiAccess.clearCopiedToken(this)
    }

    // Liquid glass: the connect button and the stats bar float as glass over the profiles; the
    // drawer is a sheet of glass over the screen. Glass sets itself off by its edge, not a shadow.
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
        val reach = 64 * resources.displayMetrics.density
        navigation.background = GlassDrawable(navigation, binding.coordinator.backdrop, Glass.surfaceTint(this), sweeps = true) { bounds ->
            // Open at the screen's edges: only the inner edge shows a rim, the left one when the drawer opens from the right.
            val rtl = navigation.layoutDirection == View.LAYOUT_DIRECTION_RTL
            pane().rect.set(
                if (rtl) bounds.left.toFloat() else bounds.left - reach,
                bounds.top - reach,
                if (rtl) bounds.right + reach else bounds.right.toFloat(),
                bounds.bottom + reach,
            )
        }
        // The drawer slides without redrawing; its glass follows the screen behind it.
        binding.drawerLayout.addDrawerListener(
            object : DrawerLayout.SimpleDrawerListener() {
                override fun onDrawerSlide(drawerView: View, slideOffset: Float) = drawerView.invalidate()

                // While the drawer is out the screen behind it stays still, so its content is drawn once, into a
                // layer the glass reuses.
                override fun onDrawerStateChanged(newState: Int) {
                    val out = newState != DrawerLayout.STATE_IDLE || binding.drawerLayout.isOpen
                    if (out) {
                        // A Compose screen has no backdrop of its own: the screen holder's covers it, bars and all.
                        if (stillBackdrop == null) stillBackdrop = (shownBackdrop() ?: binding.fragmentHolder.backdrop).also { it.still = true }
                    } else {
                        stillBackdrop?.still = false
                        stillBackdrop = null
                    }
                }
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
            displayFragmentWithId(R.id.nav_backup)
            return
        }
        if (intent.action == TailcatFragment.ACTION_OPEN) {
            displayFragmentWithId(R.id.nav_tailcat)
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
            displayFragmentWithId(R.id.nav_group)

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
            onMainDispatcher { if (!isFinishing && !isDestroyed && currentScreen() is GroupFragment) displayFragmentWithId(R.id.nav_tailcat) }
        }
    }

    // [opened] runs once the preview opens, [answered] once the link's error is dismissed; a recreated Home offers it again
    // otherwise.
    private suspend fun importProfile(uri: Uri, answered: () -> Unit, opened: () -> Unit) {
        val intent = try {
            val profile = parseProxies(uri.toString()).getOrNull(0) ?: error(getString(R.string.no_proxies_found))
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
                displayFragmentWithId(if (result.tailcat) R.id.nav_tailcat else R.id.nav_configuration)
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

    override fun onNavigationItemSelected(item: MenuItem): Boolean {
        if (item.isChecked) {
            binding.drawerLayout.closeDrawers()
        } else {
            return displayFragmentWithId(item.itemId)
        }
        return true
    }

    @SuppressLint("CommitTransaction")
    fun displayFragment(fragment: ToolbarFragment) {
        val manager = supportFragmentManager
        // A request made before the last one ran would not see the screen it added.
        manager.executePendingTransactions()
        // The screen already on show stays, with whatever it is doing (an export, a restore, a dialog): a notification,
        // a link or the local API asking for it again does not build it anew.
        if (currentScreen()?.takeIf { it.javaClass == fragment.javaClass && it.current() } != null) {
            binding.drawerLayout.closeDrawers()
            return
        }
        fitBottomBar(fragment)
        val transaction = manager.beginTransaction()
        // The drawer's destinations are peers: one fades through to the next, as Material moves between them.
        // The first screen just appears.
        if (currentScreen() != null) {
            transaction.setCustomAnimations(R.animator.fade_through_in, R.animator.fade_through_out)
        }
        // Screens that keep stay under the others, hidden and paused, so going back shows them as they were
        // instead of building them again; one built before a setting it reads changed is built anew.
        val tag = fragment.javaClass.name
        val kept = (manager.findFragmentByTag(tag) as? ToolbarFragment)?.takeIf { it.keepsAlive && it.current() }
        for (other in manager.fragments) {
            if (other.id != R.id.fragment_holder || other === kept) continue
            if (other is ToolbarFragment && other.keepsAlive && other.current()) {
                if (!other.isHidden) transaction.hide(other).setMaxLifecycle(other, Lifecycle.State.STARTED)
            } else {
                transaction.remove(other)
            }
        }
        if (kept != null) {
            transaction.show(kept).setMaxLifecycle(kept, Lifecycle.State.RESUMED)
        } else {
            transaction.add(R.id.fragment_holder, fragment, tag)
        }
        transaction.commitAllowingStateLoss()
        binding.drawerLayout.closeDrawers()
    }

    /**
     * Once start-up settles, builds the drawer's items and then the screens visited most, hidden and paused, one at
     * a time while the window is still, so the drawer and each first visit show as they would the second time.
     * A screen opened before its turn is built as usual.
     */
    private fun buildAhead() {
        val steps = ahead ?: ArrayDeque<() -> Unit>().also { steps ->
            steps += ::buildDrawerMenu
            for (screen in listOf(::GroupFragment, ::RouteFragment, ::ToolsFragment)) steps += { buildHidden(screen()) }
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

    private fun buildHidden(screen: ToolbarFragment) {
        val tag = screen.javaClass.name
        if (supportFragmentManager.findFragmentByTag(tag) != null) return
        supportFragmentManager.beginTransaction().add(R.id.fragment_holder, screen, tag).hide(screen)
            .setMaxLifecycle(screen, Lifecycle.State.STARTED).commitNow()
    }

    /** The screen on show; screens that keep stay added under it, hidden. */
    fun currentScreen() = supportFragmentManager.fragments.lastOrNull { it.id == R.id.fragment_holder && !it.isHidden } as? ToolbarFragment

    /** The connect button and the stats bar show on Home, and on every screen while the user wants them there. */
    private fun fitBottomBar(screen: ToolbarFragment) {
        if (screen is ConfigurationFragment) {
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

    /** The drawer item of the screen on show, checked once the drawer's items are built. */
    private var checkedScreen = R.id.nav_configuration

    private fun buildDrawerMenu() {
        if (navigation.menu.isNotEmpty()) return
        navigation.inflateMenu(R.menu.main_drawer_menu)
        navigation.menu.findItem(checkedScreen)?.isChecked = true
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

    /** The backdrop drawn into a layer while the drawer is out. */
    private var stillBackdrop: GlassBackdrop? = null

    // Home follows the connection while hidden too, so it shows the right state when it comes back.
    private fun refreshConfigurationProfileState() {
        for (screen in listOf(ConfigurationFragment::class.java, ProxiesFragment::class.java)) {
            (supportFragmentManager.findFragmentByTag(screen.name) as? ConfigurationFragment)?.refreshProfileState()
        }
    }

    fun displayFragmentWithId(@IdRes id: Int): Boolean {
        when (id) {
            R.id.nav_configuration -> {
                displayFragment(ConfigurationFragment())
            }

            R.id.nav_group -> displayFragment(GroupFragment())

            R.id.nav_proxies -> displayFragment(ProxiesFragment())

            R.id.nav_route -> displayFragment(RouteFragment())

            R.id.nav_tailscale -> displayFragment(TailscaleFragment())

            R.id.nav_tailcat -> displayFragment(TailcatFragment())

            R.id.nav_nebula -> displayFragment(NebulaFragment())

            R.id.nav_settings -> displayFragment(SettingsFragment())

            R.id.nav_connections -> displayFragment(ConnectionsFragment())

            R.id.nav_local_api -> displayFragment(LocalApiFragment())

            R.id.nav_tools -> displayFragment(ToolsFragment())

            R.id.nav_backup -> displayFragment(BackupFragment())

            R.id.nav_logcat -> displayFragment(LogcatFragment())

            R.id.nav_about -> displayFragment(AboutFragment())

            else -> return false
        }
        checkedScreen = id
        navigation.menu.findItem(id)?.isChecked = true
        return true
    }

    /** Routing, at [setting] (on its options page unless it is Split tunneling), or its options page for none. */
    fun showRoutingSetting(setting: String?) {
        displayFragmentWithId(R.id.nav_route)
        supportFragmentManager.executePendingTransactions()
        (currentScreen() as? RouteFragment)?.showSetting(setting)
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
        home().let { wideSwipeAllowed(binding.drawerLayout.isOpen, it?.searchOpen, it?.atFirstGroup == true) }

    // On the first group nothing lies to the left, so a swipe from anywhere on the list opens the drawer.
    override fun wideSwipeZone() = if (home()?.let { it.atFirstGroup && !it.searchOpen } == true) 1f else super.wideSwipeZone()

    override fun onWideSwipe() {
        val home = home() ?: return super.onWideSwipe()
        // Home is the root: the swipe closes an open search, else opens the drawer.
        if (!home.closeSearch()) binding.drawerLayout.open()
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
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (super.onKeyDown(keyCode, event)) return true
                binding.drawerLayout.open()
                navigation.requestFocus()
            }

            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (binding.drawerLayout.isOpen) {
                    binding.drawerLayout.close()
                    return true
                }
            }
        }

        if (super.onKeyDown(keyCode, event)) return true
        if (binding.drawerLayout.isOpen) return false

        val fragment = currentScreen()
        return fragment != null && fragment.onKeyDown(keyCode, event)
    }
}

private const val BACKGROUND_USE_ASKED = "backgroundUseAsked"
private const val START_LINK_ANSWERED = "startLinkAnswered"

/**
 * Whether the wide swipe may start: never over an open drawer. On Home ([searchOpen] not null) a
 * sideways swipe moves between the groups, so the wide swipe only closes an open search, or opens
 * the drawer from the [firstGroup], where nothing lies to the left.
 */
internal fun wideSwipeAllowed(drawerOpen: Boolean, searchOpen: Boolean?, firstGroup: Boolean) = !drawerOpen && (searchOpen != false || firstGroup)
