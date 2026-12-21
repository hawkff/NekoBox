package xyz.nekobyte.nekobox.bg

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.LruCache
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.getSystemService
import androidx.core.util.size
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import libcore.BoxInstance
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.utils.DefaultNetworkListener
import java.io.Closeable
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong

/**
 * Tells the core firewall the underlying network, whether the device is locked and, when the
 * firewall blocks background apps, the UIDs with interactive app windows. Broadcasts,
 * network callbacks and accessibility events arrive on the main thread; [start] and [close] may run
 * on any thread. Nothing is stored or logged.
 */
internal class FirewallSignals(
    private val context: Context,
    private val setState: (network: String, locked: Boolean, visible: Set<Int>) -> Unit,
    private val background: Boolean,
) : Closeable {
    constructor(context: Context, box: BoxInstance, background: Boolean) :
        this(context, { network, locked, visible -> box.setFirewallState(network, locked, visible.joinToString(",")) }, background)

    // All fields below are guarded by the shared lock.
    private var network = UNKNOWN
    private var locked = true
    private var visible = emptySet<Int>()
    private var sent: Triple<String, Boolean, Set<Int>>? = null
    private var started = false
    private var closed = false

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            synchronized(lock) {
                val wasLocked = locked
                locked = when (intent.action) {
                    // The keyguard may lock only later; an off screen counts as locked already.
                    Intent.ACTION_SCREEN_OFF -> true

                    Intent.ACTION_USER_PRESENT -> false

                    else -> readLocked()
                }
                if (wasLocked != locked && foregroundWatcher?.get() === this@FirewallSignals) {
                    visible = emptySet()
                    windowEvents?.get()?.invoke(!locked)
                }
                publish()
            }
        }
    }

    private val packages = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // An update keeps the UID. After a removal Android may give the UID or the name to another app.
            if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
            synchronized(lock) {
                val uid = intent.getIntExtra(Intent.EXTRA_UID, -1)
                visible = if (uid < 0) emptySet() else visible - uid
                publish()
                if (!locked && foregroundWatcher?.get() === this@FirewallSignals) windowEvents?.get()?.invoke(true)
            }
        }
    }

    fun start() {
        synchronized(lock) {
            if (started || closed) return
            started = true
            locked = readLocked()
            context.registerReceiver(
                screen,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_USER_PRESENT)
                },
            )
            if (background) {
                context.registerReceiver(
                    packages,
                    IntentFilter(Intent.ACTION_PACKAGE_REMOVED).apply { addDataScheme("package") },
                )
                foregroundWatcher = WeakReference(this)
                windowEvents?.get()?.invoke(!locked)
            }
            publish()
        }
        // Outside the lock: the listener calls back under its own lock, which then takes this one.
        DefaultNetworkListener.start(this, ::onNetwork)
        if (synchronized(lock) { closed }) DefaultNetworkListener.stop(this)
    }

    override fun close() {
        DefaultNetworkListener.stop(this)
        synchronized(lock) {
            if (closed) return
            closed = true
            if (!started) return
            context.unregisterReceiver(screen)
            if (background) {
                context.unregisterReceiver(packages)
                if (foregroundWatcher?.get() === this) {
                    foregroundWatcher = null
                    windowEvents?.get()?.invoke(false)
                }
            }
        }
    }

    private fun onNetwork(value: Network?) {
        val name = networkName(value?.let { NekoBox.connectivity.getNetworkCapabilities(it) })
        synchronized(lock) {
            network = name
            publish()
        }
    }

    private fun readLocked() = context.getSystemService<PowerManager>()?.isInteractive != true ||
        context.getSystemService<KeyguardManager>()?.isKeyguardLocked != false

    // Only changes cross JNI: network callbacks repeat for every capability and address change.
    private fun publish() {
        if (!started || closed) return
        val state = Triple(network, locked, visible)
        if (state == sent) return
        sent = state
        setState(state.first, state.second, state.third)
    }

    companion object {
        private const val UNKNOWN = "unknown"
        private val lock = Any()

        // The newest session that blocks background apps, and the bound accessibility service's switch for window events.
        private var foregroundWatcher: WeakReference<FirewallSignals>? = null
        private var windowEvents: WeakReference<(Boolean) -> Unit>? = null

        /** Whether the user turned on the app detection service in Android's accessibility settings. */
        fun accessibilityEnabled(context: Context): Boolean {
            val own = ComponentName(context, FirewallAccessibilityService::class.java)
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == own }
        }

        /** Underlying network as the core names it. A VPN without underlying transports is unknown, not other. */
        fun networkName(capabilities: NetworkCapabilities?): String = when {
            capabilities == null -> UNKNOWN

            else -> when (NetworkAutomation.kindOf(capabilities)) {
                NetworkAutomation.Kind.WIFI -> "wifi"
                NetworkAutomation.Kind.MOBILE -> "mobile"
                NetworkAutomation.Kind.ETHERNET -> "other"
                else -> if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) UNKNOWN else "other"
            }
        }

        /** The accessibility service connected; [events] turns its window events on or off. */
        internal fun attach(events: (Boolean) -> Unit) {
            synchronized(lock) {
                windowEvents = WeakReference(events)
                events(foregroundWatcher?.get()?.locked == false)
            }
        }

        /** Android unbound the service: the app on screen is unknown from now on. */
        internal fun detach(events: (Boolean) -> Unit) {
            synchronized(lock) {
                if (windowEvents?.get() !== events) return
                windowEvents = null
                foregroundWatcher?.get()?.apply {
                    visible = emptySet()
                    publish()
                }
            }
        }

        internal fun pausedForLock() = synchronized(lock) { foregroundWatcher?.get()?.locked == true }

        internal fun onWindows(source: (Boolean) -> Unit, owners: Set<Int>) {
            synchronized(lock) {
                val watcher = foregroundWatcher?.get() ?: return
                if (watcher.locked || windowEvents?.get() !== source) return
                watcher.visible = owners
                watcher.publish()
            }
        }
    }
}

/** Read the package of each interactive app window, never its text or descendants. */
class FirewallAccessibilityService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val requests = Channel<Long>(Channel.CONFLATED)
    private val revision = AtomicLong()

    // A covered pane can return under the same ID without another owner event.
    // Only IDs in the current window list can grant access. Android 7–8 has no removal event.
    private val legacyOwners = LruCache<Int, String>(64)

    @Volatile private var watching = false

    private val windowEvents: (Boolean) -> Unit = { on ->
        watching = on
        // A locked session can resume with the same split panes and no new activity event.
        if (!on && !FirewallSignals.pausedForLock()) legacyOwners.evictAll()
        val current = revision.incrementAndGet()
        serviceInfo?.let {
            val windows = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            it.flags = if (on) it.flags or windows else it.flags and windows.inv()
            it.eventTypes = if (on) AccessibilityEvent.TYPE_WINDOWS_CHANGED or AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED else 0
            serviceInfo = it
        }
        if (on) requests.trySend(current)
    }

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            for (requested in requests) {
                if (requested != revision.get()) continue
                // A just-added window may not have a root yet. Revoke missing owners
                // right away and retry once after the transition, never on a timer loop.
                for (attempt in 0..1) {
                    if (attempt != 0) delay(150)
                    if (requested != revision.get()) break
                    val (owners, incomplete) = withContext(Dispatchers.IO) { readOwners(requested) }
                    if (requested != revision.get()) break
                    FirewallSignals.onWindows(windowEvents, owners)
                    if (!incomplete) break
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun readOwners(requested: Long): Pair<Set<Int>, Boolean> {
        val owners = sortedSetOf<Int>()
        val visible = runCatching {
            if (Build.VERSION.SDK_INT >= 30) {
                val displays = windowsOnAllDisplays
                buildList { for (index in 0 until displays.size) addAll(displays.valueAt(index)) }
            } else {
                windows
            }
        }.getOrNull().orEmpty()
        var incomplete = visible.isEmpty()
        for (window in visible) {
            try {
                if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION || revision.get() != requested) continue
                val uid = runCatching {
                    // Before Android 13 getRoot always prefetches descendants. Use only
                    // package names from window events on those releases.
                    val name = if (Build.VERSION.SDK_INT >= 33) window.getRoot(0)?.packageName?.toString() else legacyOwners[window.id]
                    name?.let { packageManager.getApplicationInfo(it, 0).uid }
                }.getOrNull()
                if (uid == null) {
                    incomplete = true
                } else if (uid % 100_000 in 10_000..19_999) {
                    owners += uid
                }
            } finally {
                if (Build.VERSION.SDK_INT < 33) window.recycle()
            }
        }
        return owners to incomplete
    }

    override fun onServiceConnected() {
        if (Build.VERSION.SDK_INT >= 33) setCacheEnabled(false)
        FirewallSignals.attach(windowEvents)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (!watching || (event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED && event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)) return
        if (Build.VERSION.SDK_INT < 33 && event.windowId >= 0) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                event.packageName?.let { legacyOwners.put(event.windowId, it.toString()) }
            } else if (Build.VERSION.SDK_INT >= 28 && event.windowChanges and AccessibilityEvent.WINDOWS_CHANGE_REMOVED != 0) {
                legacyOwners.remove(event.windowId)
            }
        }
        requests.trySend(revision.incrementAndGet())
    }

    override fun onInterrupt() = Unit

    private fun disconnect() {
        watching = false
        legacyOwners.evictAll()
        revision.incrementAndGet()
        FirewallSignals.detach(windowEvents)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        scope.cancel()
        super.onDestroy()
    }
}
