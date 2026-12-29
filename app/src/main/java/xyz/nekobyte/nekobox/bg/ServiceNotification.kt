package xyz.nekobyte.nekobox.bg

import android.Manifest.permission.POST_NOTIFICATIONS
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
import android.os.Build
import android.text.format.Formatter
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import xyz.nekobyte.nekobox.Action
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.SpeedDisplayData
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.getColorAttr
import xyz.nekobyte.nekobox.ktx.runOnMainDispatcher
import xyz.nekobyte.nekobox.ui.SwitchActivity
import xyz.nekobyte.nekobox.utils.Theme

/**
 * User can customize visibility of notification since Android 8.
 * The default visibility:
 *
 * Android 8.x: always visible due to system limitations
 * VPN:         always invisible because of VPN notification/icon
 * Other:       always visible
 *
 * See also: https://github.com/aosp-mirror/platform_frameworks_base/commit/070d142993403cc2c42eca808ff3fafcee220ac4
 */
class ServiceNotification(
    private val service: BaseService.Interface,
    title: String,
    channel: String,
    visible: Boolean = false,
) : BroadcastReceiver() {
    companion object {
        const val notificationId = 1
        const val flags = PendingIntent.FLAG_IMMUTABLE

        /**
         * startForegroundService demands a startForeground call even from a service that stops right away;
         * without one Android ends the process. Without the VPN permission Android 14 and later refuse the
         * systemExempted type, yet the attempt answers that demand, so its failure is only logged.
         */
        fun enterForeground(service: Service, channel: String) {
            val notification = NotificationCompat.Builder(service, channel)
                .setSmallIcon(R.drawable.ic_service_active)
                .setContentTitle(service.getText(R.string.app_name))
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .build()
            try {
                if (Build.VERSION.SDK_INT >= 34) {
                    service.startForeground(notificationId, notification, if (service is VpnService) FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED else FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } else {
                    service.startForeground(notificationId, notification)
                }
            } catch (e: RuntimeException) {
                Logs.w("service stopped before reaching the foreground", e)
            }
        }

        fun genTitle(ent: ProxyEntity): String {
            val gn = if (DataStore.showGroupInNotification) {
                ProfileDatabase.groupDao.getById(ent.groupId)?.displayName()
            } else {
                null
            }
            val title = if (gn == null) ent.displayName() else "[$gn] ${ent.displayName()}"
            // Sharing opens the proxy to other devices; keep that visible for as long as it lasts.
            if (!DataStore.allowAccess) return title
            return "$title · " + app.getString(R.string.share_connection_notification, DataStore.mixedPort)
        }
    }

    // Speed updates only while someone can see them; a start with the screen off begins without.
    @Volatile var listenPostSpeed = NekoBox.power.isInteractive

    // The speed this notification shows. Set once Android took it: a post it refused is tried again.
    private var postedSpeed: SpeedDisplayData? = null

    suspend fun postNotificationSpeedUpdate(stats: SpeedDisplayData) = useBuilder {
        if (stats == postedSpeed) return@useBuilder
        applySpeed(it, stats)
        if (post(it)) postedSpeed = stats
    }

    private fun applySpeed(builder: NotificationCompat.Builder, stats: SpeedDisplayData) {
        fun size(bytes: Long) = Formatter.formatFileSize(app, bytes)
        fun speed(bytes: Long) = app.getString(R.string.speed, size(bytes))
        speedText = if (showDirectSpeed) {
            app.getString(R.string.speed_detail, speed(stats.txRateProxy), speed(stats.rxRateProxy), speed(stats.txRateDirect), speed(stats.rxRateDirect))
        } else {
            app.getString(R.string.traffic, speed(stats.txRateProxy), speed(stats.rxRateProxy))
        }
        applyText(builder)
        builder.setSubText(app.getString(R.string.traffic, size(stats.txTotal), size(stats.rxTotal)))
    }

    // Guarded by buildLock: the last speed line, and one line per Tailcat profile that does not serve its apps.
    private var speedText: String? = null
    private var dnsText: String? = null
    private var tailcatLines: List<String> = emptyList()

    // The Tailcat lines lead: the collapsed notification shows only the first line.
    private fun applyText(builder: NotificationCompat.Builder) {
        val lines = tailcatLines + listOfNotNull(dnsText, speedText)
        builder.setContentText(lines.firstOrNull())
        builder.setStyle(if (lines.size > 1 || (showDirectSpeed && speedText != null)) NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n")) else null)
    }

    suspend fun postNotificationTailcat(lines: List<String>) {
        useBuilder {
            tailcatLines = lines
            applyText(it)
        }
        update()
    }

    suspend fun postNotificationTitle(title: String) {
        useBuilder {
            it.setContentTitle(title)
            dnsText = when {
                !service.data.state.connected -> null
                service.data.dns.captivePortal -> app.getString(R.string.dns_captive_active)
                service.data.dns.degraded -> app.getString(R.string.dns_list_degraded)
                service.data.dns.local -> app.getString(R.string.dns_service_direct)
                else -> null
            }
            applyText(it)
        }
        update()
    }

    suspend fun postNotificationWakeLockStatus(acquired: Boolean) {
        updateActions()
        useBuilder {
            it.priority =
                if (acquired) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW
        }
        update()
    }

    private val showDirectSpeed = DataStore.showDirectSpeed

    private val builder = NotificationCompat.Builder(service as Context, channel)
        .setWhen(0)
        .setTicker(app.getString(R.string.forward_success))
        .setContentTitle(title)
        .setOnlyAlertOnce(true)
        .setContentIntent(NekoBox.configureIntent(service))
        .setSmallIcon(R.drawable.ic_service_active)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setPriority(if (visible) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_MIN)

    private val buildLock = Mutex()

    private suspend fun useBuilder(f: (NotificationCompat.Builder) -> Unit) {
        buildLock.withLock {
            f(builder)
        }
    }

    init {
        service as Context

        Theme.apply(app)
        Theme.apply(service)
        builder.color = service.getColorAttr(R.attr.colorPrimary)

        service.registerReceiver(
            this,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
        )

        runOnMainDispatcher {
            updateActions()
            show()
        }
    }

    internal fun refreshLanguage() = runOnMainDispatcher {
        updateActions()
        useBuilder { builder -> postedSpeed?.let { applySpeed(builder, it) } }
        val data = service.data
        when {
            data.state.connected -> postNotificationTitle(data.binder.profileName)
            data.stopGate.holdTun && data.state == BaseService.State.Connecting && data.proxy == null -> postNotificationTitle(data.dns.mode.blockingTitle())
            else -> update()
        }
    }

    private suspend fun updateActions() {
        service as Context
        useBuilder {
            it.clearActions()

            fun action(label: Int, action: String) = NotificationCompat.Action.Builder(
                0,
                app.getText(label),
                PendingIntent.getBroadcast(service, 0, Intent(action).setPackage(service.packageName), flags),
            ).setShowsUserInterface(false).build()

            if (service.data.dns.local) {
                if (DnsSettings.protectingLocally) {
                    it.addAction(action(R.string.dns_protection_connect, ACTION_RESUME_PROFILE))
                    it.addAction(action(R.string.dns_protection_stop, ACTION_STOP_PROTECTION))
                } else {
                    it.addAction(action(R.string.stop, Action.CLOSE))
                }
                return@useBuilder
            }
            it.addAction(if (service is VpnService) action(R.string.dns_protection_disconnect, ACTION_DISCONNECT_SERVER) else action(R.string.stop, Action.CLOSE))

            val switchAction = NotificationCompat.Action.Builder(
                0,
                app.getString(R.string.action_switch),
                PendingIntent.getActivity(
                    service,
                    0,
                    Intent(service, SwitchActivity::class.java),
                    flags,
                ),
            ).setShowsUserInterface(false).build()
            it.addAction(switchAction)

            val resetUpstreamAction = NotificationCompat.Action.Builder(
                0,
                app.getString(R.string.reset_connections),
                PendingIntent.getBroadcast(
                    service,
                    0,
                    Intent(Action.RESET_UPSTREAM_CONNECTIONS),
                    flags,
                ),
            ).setShowsUserInterface(false).build()
            it.addAction(resetUpstreamAction)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        listenPostSpeed = intent.action == Intent.ACTION_SCREEN_ON
        if (listenPostSpeed) service.data.proxy?.looper?.wake()
    }

    private suspend fun show() = useBuilder {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                (service as Service).startForeground(
                    notificationId,
                    it.build(),
                    // systemExempted needs the VPN permission, which only the VPN service has to hold.
                    if (service is VpnService) FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED else FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                (service as Service).startForeground(notificationId, it.build())
            }
        } catch (e: Exception) {
            Toast.makeText(
                NekoBox.application,
                "startForeground: $e",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    // Set before the notification goes: an update still waiting for the builder posts nothing after that.
    @Volatile
    private var destroyed = false

    /** Whether the notification was posted. */
    private suspend fun update(): Boolean {
        var posted = false
        useBuilder { posted = post(it) }
        return posted
    }

    private fun post(builder: NotificationCompat.Builder): Boolean {
        if (destroyed) return false
        val serviceContext = service as Service
        val notificationManager = NotificationManagerCompat.from(serviceContext)
        if (!notificationManager.areNotificationsEnabled()) return false
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(serviceContext, POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return try {
            notificationManager.notify(notificationId, builder.build())
            true
        } catch (e: SecurityException) {
            Logs.w("service notification update skipped", e)
            false
        }
    }

    fun destroy() {
        destroyed = true
        listenPostSpeed = false
        (service as Service).stopForeground(Service.STOP_FOREGROUND_REMOVE)
        service.unregisterReceiver(this)
    }
}
