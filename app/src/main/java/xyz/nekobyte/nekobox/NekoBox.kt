package xyz.nekobyte.nekobox

import android.annotation.SuppressLint
import android.app.*
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.LocaleList
import android.os.PersistableBundle
import android.os.PowerManager
import android.os.StrictMode
import android.os.UserManager
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.profileinstaller.ProfileInstaller
import androidx.work.WorkManager
import go.Seq
import kotlinx.coroutines.DEBUG_PROPERTY_NAME
import kotlinx.coroutines.DEBUG_PROPERTY_VALUE_ON
import kotlinx.coroutines.delay
import libcore.Libcore
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.bg.ACTION_DISCONNECT_SERVER
import xyz.nekobyte.nekobox.bg.ACTION_RESUME_PROFILE
import xyz.nekobyte.nekobox.bg.ACTION_STOP_PROTECTION
import xyz.nekobyte.nekobox.bg.AppUpdates
import xyz.nekobyte.nekobox.bg.AutoBackupWorker
import xyz.nekobyte.nekobox.bg.EXTRA_DNS_MODE
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.bg.NetworkAutomation
import xyz.nekobyte.nekobox.bg.RuleSetUpdateWorker
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.dns.DnsHistory
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.dns.DnsSources
import xyz.nekobyte.nekobox.fmt.TailcatOutboundSwitch
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.isOss
import xyz.nekobyte.nekobox.ktx.isPreview
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ktx.runOnMainDispatcher
import xyz.nekobyte.nekobox.net.LocalResolverImpl
import xyz.nekobyte.nekobox.ui.ConnectWidgets
import xyz.nekobyte.nekobox.ui.LauncherIcon
import xyz.nekobyte.nekobox.ui.MainActivity
import xyz.nekobyte.nekobox.ui.ServiceReload
import xyz.nekobyte.nekobox.ui.migratePinnedProfileShortcuts
import xyz.nekobyte.nekobox.utils.*
import xyz.nekobyte.nekobox.utils.JavaUtil
import xyz.nekobyte.nekobox.utils.removeWebviewData
import java.io.File
import androidx.work.Configuration as WorkConfiguration

// Channel for notifications the core asks the platform to post.
const val CORE_NOTIFICATION_CHANNEL = "core"

// Channel for the network automation watcher.
const val AUTOMATION_NOTIFICATION_CHANNEL = "service-automation"

// Channel for a newer release of the app.
const val APP_UPDATE_NOTIFICATION_CHANNEL = "updates"

// Failures of automatic backups, one notification until the next verified backup.
const val AUTO_BACKUP_NOTIFICATION_CHANNEL = "auto-backup"

class NekoBox :
    Application(),
    WorkConfiguration.Provider {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)

        application = this
    }

    // Before Android 13 AppCompat localizes activities, not application or service strings.
    @Volatile private var languageResources: Resources? = null

    override fun getResources(): Resources = languageResources ?: super.getResources()

    internal fun useLanguage(locales: LocaleList) {
        if (Build.VERSION.SDK_INT >= 33) return
        if ((languageResources?.configuration?.locales ?: LocaleList.getEmptyLocaleList()) == locales) return
        languageResources = if (locales.isEmpty) null else baseContext.createConfigurationContext(Configuration().apply { setLocales(locales) }).resources
        updateNotificationChannels()
        refreshNotificationLanguage()
    }

    private fun refreshNotificationLanguage() {
        if (isBgProcess) (DataStore.baseService ?: DataStore.vpnService)?.data?.notification?.refreshLanguage()
    }

    private val nativeInterface = NativeInterface()

    val externalAssets: File by lazy { getExternalFilesDir(null) ?: filesDir }
    val process: String = JavaUtil.getProcessName()
    private val isMainProcess = process == BuildConfig.APPLICATION_ID
    val isBgProcess = process.endsWith(":bg")

    override fun onCreate() {
        super.onCreate()

        Thread.setDefaultUncaughtExceptionHandler(CrashHandler)

        if (isMainProcess || isBgProcess) {
            externalAssets.mkdirs()
            Seq.setContext(this)
            // The app's own Go requests wait for the roots read below, which stays off the main thread.
            Libcore.expectTrustedRoots()
            // Prime the cached configurationStore off the main thread before the first
            // synchronous read below (logBufSize/logLevel). PublicDatabase no longer allows
            // main-thread queries, so the bulk-SELECT prime must run on PrefSnapshotExecutor;
            // join here so cold-start reads are served from the snapshot. One-time, pre-UI.
            // Capture any prime failure off the daemon thread (Thread.join does not rethrow) so
            // it is logged here rather than silently deferred to the first read.
            val primeError = arrayOfNulls<Throwable>(1)
            Thread {
                try {
                    DataStore.configurationStore.prime()
                    // New installs block traffic while the VPN connects and after failures; an install
                    // with groups predates that default and keeps the kill switch off unless the user set it.
                    if (DataStore.configurationStore.getBoolean(Key.KILL_SWITCH) == null) {
                        DataStore.killSwitch = ProfileDatabase.groupDao.allGroups().isEmpty()
                    }
                    Theme.migrateStoredTheme()
                } catch (t: Throwable) {
                    primeError[0] = t
                }
            }.apply {
                isDaemon = true
                start()
                join()
            }
            primeError[0]?.let { Logs.w("configurationStore prime failed", it) }
            if (Build.VERSION.SDK_INT < 33 && primeError[0] == null) {
                useLanguage(AppLocale.localeList(DataStore.appLanguage))
                if (isBgProcess) {
                    runOnMainDispatcher {
                        DataStore.configurationStore.flow(Key.APP_LANGUAGE) { DataStore.appLanguage }.collect { useLanguage(AppLocale.localeList(it)) }
                    }
                }
            }
            if (languageResources == null) updateNotificationChannels()
            if (primeError[0] == null) Telemetry.initialize(isMainProcess)
            Libcore.initCore(
                process,
                cacheDir.absolutePath + "/",
                filesDir.absolutePath + "/",
                externalAssets.absolutePath + "/",
                DataStore.logBufSize,
                DataStore.logLevel > 0,
                nativeInterface, nativeInterface, LocalResolverImpl,
            )
            TailcatOutboundSwitch.apply()
            Thread {
                val der = runCatching { AndroidTrustStore.trustedDer(AndroidTrustStore.read(), DataStore.trustUserCertificates) }
                    .onFailure { Logs.w("trusted roots", it) }.getOrDefault(ByteArray(0))
                // Called in any case: the requests waiting for it go on, with Go's default roots if none were read.
                Libcore.setTrustedRoots(der, AndroidTrustStore.useMozilla)
            }.apply {
                isDaemon = true
                start()
            }

            runOnDefaultDispatcher {
                PackageCache.register()
                if (isMainProcess) removeWebviewData()
            }
        }

        if (isMainProcess) {
            ServiceReload.watch()
            Theme.apply(this)
            Theme.applyNightTheme()
            AppLocale.apply()
            runOnDefaultDispatcher {
                DefaultNetworkListener.start(this) { underlyingNetwork = it }
                // A switch of the launcher icon cut short leaves two launcher entries, or none of the app's.
                LauncherIcon.reconcile(this@NekoBox)
                migratePinnedProfileShortcuts(this@NekoBox)
                // WorkManager schedules lost work again as it starts: a force stop cancels the subscription update's job.
                WorkManager.getInstance(this@NekoBox)
                AppUpdates.schedule(this@NekoBox)
                DnsSources.schedule()
                RuleSetUpdateWorker.schedule()
                if (DnsSettings.history) runCatching { DnsHistory.snapshot(inspect = false, prune = true) }
                AutoBackupWorker.observe(this@NekoBox)
                // The setting changes in this process, from Settings or the local API.
                DataStore.configurationStore.registerChangeListener(AppUpdates)
                // The widgets show the selection, the quick-switch lists and the look, which change in this process.
                DataStore.configurationStore.registerChangeListener(ConnectWidgets)
                ProfileManager.addListener(ConnectWidgets.modelListener)
                GroupManager.addListener(ConnectWidgets.modelListener)
                // They may show a service whose process ended while this one was gone.
                ConnectWidgets.refresh(this@NekoBox)
                // The manifest drops the androidx-startup provider whose initializer would write the baseline profile;
                // wait out start-up as that initializer does. A no-op once written for this APK.
                delay(5_000)
                ProfileInstaller.writeProfile(this@NekoBox)
            }
        }

        if (BuildConfig.DEBUG) {
            System.setProperty(DEBUG_PROPERTY_NAME, DEBUG_PROPERTY_VALUE_ON)
            // Surface main-thread disk I/O (incl. synchronous ProfileDatabase
            // access) so remaining main-thread DAO sites can be found and moved off-thread.
            // penaltyLog only (never penaltyDeath) - this is observation, not enforcement.
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .penaltyLog()
                    .build(),
            )
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedSqlLiteObjects()
                    .detectLeakedClosableObjects()
                    .detectLeakedRegistrationObjects()
                    .penaltyLog()
                    .build(),
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateNotificationChannels()
        refreshNotificationLanguage()
        // The night mode and the wallpaper's colors reach the widgets' colors through here, and the orientation the layout
        // of widgets showing the live speed; the service's process, running while they do, asks for that too.
        if (isMainProcess) {
            ConnectWidgets.refresh(this)
        } else if (isBgProcess) {
            ConnectWidgets.requestRefresh()
        }
    }

    // The default process is the one that schedules work again after a reboot or a force stop: the main process, where
    // the manifest leaves WorkManager's services and receivers.
    override val workManagerConfiguration: WorkConfiguration
        get() = WorkConfiguration.Builder()
            .setDefaultProcessName(BuildConfig.APPLICATION_ID)
            .build()

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)

        Libcore.forceGc()
    }

    @SuppressLint("InlinedApi")
    companion object {

        lateinit var application: NekoBox

        val isTv by lazy {
            uiMode.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        }

        val configureIntent: (Context) -> PendingIntent by lazy {
            {
                PendingIntent.getActivity(
                    it,
                    0,
                    Intent(
                        application,
                        MainActivity::class.java,
                    ).setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                    PendingIntent.FLAG_IMMUTABLE,
                )
            }
        }
        val activity by lazy { application.getSystemService<ActivityManager>()!! }
        val clipboard by lazy { application.getSystemService<ClipboardManager>()!! }
        val connectivity by lazy { application.getSystemService<ConnectivityManager>()!! }
        val notification by lazy { application.getSystemService<NotificationManager>()!! }
        val user by lazy { application.getSystemService<UserManager>()!! }
        val uiMode by lazy { application.getSystemService<UiModeManager>()!! }
        val power by lazy { application.getSystemService<PowerManager>()!! }

        fun getClipboardText(): String = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.text?.toString() ?: ""

        /** Copies [clip]; a [sensitive] one is kept out of the clipboard's preview and suggestions. */
        fun trySetPrimaryClip(clip: String, sensitive: Boolean = false) = try {
            clipboard.setPrimaryClip(
                ClipData.newPlainText(null, clip).apply {
                    // ClipDescription.EXTRA_IS_SENSITIVE from Android 13; releases before it read the same key.
                    if (sensitive) description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                },
            )
            true
        } catch (e: RuntimeException) {
            Logs.w(e)
            false
        }

        fun updateNotificationChannels() {
            if (Build.VERSION.SDK_INT >= 26) {
                notification.createNotificationChannels(
                    listOf(
                        NotificationChannel(
                            "service-vpn",
                            application.getText(R.string.service_vpn),
                            if (Build.VERSION.SDK_INT >= 28) {
                                NotificationManager.IMPORTANCE_MIN
                            } else {
                                NotificationManager.IMPORTANCE_LOW
                            },
                        ), // #1355
                        NotificationChannel(
                            "service-proxy",
                            application.getText(R.string.service_proxy),
                            NotificationManager.IMPORTANCE_LOW,
                        ),
                        NotificationChannel(
                            "service-subscription",
                            application.getText(R.string.service_subscription),
                            NotificationManager.IMPORTANCE_DEFAULT,
                        ),
                        NotificationChannel(
                            "connection-test",
                            application.getText(R.string.connection_test),
                            NotificationManager.IMPORTANCE_DEFAULT,
                        ),
                        // Login prompts the core asks for (Tailscale interactive login).
                        NotificationChannel(
                            CORE_NOTIFICATION_CHANNEL,
                            application.getText(R.string.core_notifications),
                            NotificationManager.IMPORTANCE_HIGH,
                        ),
                        NotificationChannel(
                            AUTOMATION_NOTIFICATION_CHANNEL,
                            application.getText(R.string.network_automation),
                            NotificationManager.IMPORTANCE_LOW,
                        ),
                        NotificationChannel(
                            APP_UPDATE_NOTIFICATION_CHANNEL,
                            application.getText(R.string.app_update_channel),
                            NotificationManager.IMPORTANCE_DEFAULT,
                        ),
                        NotificationChannel(
                            AUTO_BACKUP_NOTIFICATION_CHANNEL,
                            application.getText(R.string.auto_backup_channel),
                            NotificationManager.IMPORTANCE_DEFAULT,
                        ),
                    ),
                )
            }
        }

        // Default to carrying the current in-process selection so :bg starts the profile the UI
        // last selected, even if the async write-through DB commit hasn't landed yet. Callers with
        // a specific id (e.g. a shortcut switching profile) pass it explicitly. A non-resolving id
        // (incl. 0L "none") is ignored by :bg, which then falls back to its refreshed snapshot/DB.
        // Starts made by network automation or at boot pass byUser = false: they keep a pause a
        // manual stop put on network automation.
        fun startService(profileId: Long = DataStore.selectedProxy, byUser: Boolean = true) {
            // The UI can be unbound while the notification stops a local session.
            if (DnsSettings.selectedMode != DnsMode.PROFILE) return
            ContextCompat.startForegroundService(
                application,
                Intent(application, NekoBoxConnection.serviceClass).apply {
                    if (profileId >= 0L) putExtra(Action.EXTRA_PROFILE_ID, profileId)
                    putExtra(Action.EXTRA_AUTOMATED, !byUser)
                },
            )
            if (byUser) NetworkAutomation.onUserStart(application)
        }

        // A permission result belongs to the mode that requested it, not to the current selection.
        internal fun startLocalService(mode: DnsMode) {
            if (mode == DnsMode.PROFILE || DnsSettings.selectedMode != mode || DataStore.serviceMode != Key.MODE_VPN) return
            ContextCompat.startForegroundService(
                application,
                Intent(application, xyz.nekobyte.nekobox.bg.VpnService::class.java)
                    .putExtra(EXTRA_DNS_MODE, mode.name).putExtra(Action.EXTRA_AUTOMATED, false),
            )
        }

        fun reloadService() {
            val mode = DnsSettings.mode
            if (mode == DnsMode.PROFILE) return reloadService(-1L)
            application.sendBroadcast(Intent(Action.RELOAD).setPackage(application.packageName).putExtra(EXTRA_DNS_MODE, mode.name))
        }

        fun reloadService(profileId: Long) = application.sendBroadcast(
            Intent(Action.RELOAD).setPackage(application.packageName).apply {
                if (profileId >= 0L) putExtra(Action.EXTRA_PROFILE_ID, profileId)
            },
        )

        // A Tailcat profile was deleted or its settings changed (ProfileManager.revokingTailcatChanges): a running VPN
        // reloads; a stopped service has no receiver.
        fun tailcatChanged() = application.sendBroadcast(Intent(Action.TAILCAT_CHANGED).setPackage(application.packageName))

        // Only a deliberate server disconnect can switch to direct traffic. CLOSE always means stop.
        internal fun toggleService(protectingLocally: Boolean = DnsSettings.protectingLocally) {
            when {
                protectingLocally -> resumeSelectedProfile()
                DnsSettings.selectedMode != DnsMode.PROFILE || DataStore.serviceMode != Key.MODE_VPN -> stopService()
                else -> application.sendBroadcast(Intent(ACTION_DISCONNECT_SERVER).setPackage(application.packageName))
            }
        }

        // An explicit choice must survive an unrelated edit of the saved selection.
        internal fun resumeSelectedProfile(profileId: Long = -1L) = application.sendBroadcast(
            Intent(ACTION_RESUME_PROFILE).setPackage(application.packageName).apply {
                if (profileId > 0L) putExtra(Action.EXTRA_PROFILE_ID, profileId)
            },
        )

        internal fun stopLocalProtection() = application.sendBroadcast(Intent(ACTION_STOP_PROTECTION).setPackage(application.packageName))

        fun stopService(byUser: Boolean = true) = application.sendBroadcast(
            Intent(Action.CLOSE).setPackage(application.packageName).putExtra(Action.EXTRA_AUTOMATED, !byUser),
        )

        fun clearTraffic(groupId: Long) = application.sendBroadcast(
            Intent(Action.CLEAR_TRAFFIC).setPackage(application.packageName).putExtra(Action.EXTRA_GROUP_ID, groupId),
        )

        @Volatile var underlyingNetwork: Network? = null

        var appVersionNameForDisplay = {
            var n = BuildConfig.VERSION_NAME
            if (isPreview) {
                n += " " + BuildConfig.PRE_VERSION_NAME
            } else if (!isOss) {
                n += " ${BuildConfig.FLAVOR}"
            }
            if (BuildConfig.DEBUG) {
                n += " DEBUG"
            }
            n
        }()
    }
}
