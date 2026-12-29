package xyz.nekobyte.nekobox.bg

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Network
import android.os.*
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import libcore.Libcore
import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.Action
import xyz.nekobyte.nekobox.BootReceiver
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.Protocols
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.aidl.INekoBoxServiceCallback
import xyz.nekobyte.nekobox.aidl.LocalProxy
import xyz.nekobyte.nekobox.aidl.SpeedDisplayData
import xyz.nekobyte.nekobox.aidl.TrafficData
import xyz.nekobyte.nekobox.bg.proto.ProxyInstance
import xyz.nekobyte.nekobox.bg.proto.RunningCore
import xyz.nekobyte.nekobox.bg.proto.TAILSCALE_READY_TIMEOUT_MS
import xyz.nekobyte.nekobox.bg.proto.TailcatAccess
import xyz.nekobyte.nekobox.bg.proto.TailcatInertBoard
import xyz.nekobyte.nekobox.bg.proto.TestOutcome
import xyz.nekobyte.nekobox.bg.proto.inertTailcatProfiles
import xyz.nekobyte.nekobox.bg.proto.tailcatInterfaceRefresher
import xyz.nekobyte.nekobox.bg.proto.tailcatStatesJson
import xyz.nekobyte.nekobox.bg.proto.testRunningPath
import xyz.nekobyte.nekobox.bg.proto.trafficDatabaseWork
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatConfig
import xyz.nekobyte.nekobox.fmt.tailscale.pruneTailscaleState
import xyz.nekobyte.nekobox.fmt.wireguard.wireGuardServiceStatus
import xyz.nekobyte.nekobox.ktx.*
import xyz.nekobyte.nekobox.plugin.PluginManager
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import xyz.nekobyte.nekobox.ui.ConnectWidgets
import xyz.nekobyte.nekobox.utils.ConnectionAttempt
import xyz.nekobyte.nekobox.utils.ConnectionOutcome
import xyz.nekobyte.nekobox.utils.DefaultNetworkListener
import xyz.nekobyte.nekobox.utils.DiagnosticOperation
import xyz.nekobyte.nekobox.utils.Telemetry
import xyz.nekobyte.nekobox.utils.Util
import xyz.nekobyte.nekobox.utils.profileKind
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

// Kill switch reconnect backoff while the VPN interface is held with no core behind it.
private const val KILL_SWITCH_RETRY_INITIAL_MS = 5_000L
private const val KILL_SWITCH_RETRY_MAX_MS = 60_000L

// Binder error for a profile that is not part of the running configuration; callers fall
// back to a test instance of their own.
const val PROFILE_NOT_RUNNING = "profile not in running configuration"

// Binder error while the service has no running core: it is starting, stopping or stopped.
const val CORE_NOT_STARTED = "core not started"

/** Whether the VPN is stopped for good: stopped, no tunnel kept by the kill switch, no restart on its way. */
internal fun vpnStoppedWithoutTunnel(state: BaseService.State, restarting: Boolean, gate: ServiceStopGate) = state == BaseService.State.Stopped && !restarting && !gate.holdTun && !gate.pendingRestart

/** What a start, a switch or a shortcut does with the profile it names. */
internal enum class NamedProfile { NONE, SELECT, REFUSE }

/**
 * The profile [id] a start, a switch or a shortcut names, [profile] as stored: none (none named, or gone), one to
 * select, or one that is never the selected profile (Tailcat), which is refused and changes nothing.
 */
internal fun namedProfile(id: Long, profile: ProxyEntity?) = when {
    id <= 0L || profile == null -> NamedProfile.NONE
    profile.isSelectable() -> NamedProfile.SELECT
    else -> NamedProfile.REFUSE
}

/**
 * Whether a service in [state] reloads for Action.TAILCAT_CHANGED, which any process sends after it deleted or changed a
 * Tailcat profile: only a running VPN serves Tailcat profiles, and only where apps can be told apart.
 */
internal fun reloadsForTailcatChange(vpn: Boolean, state: BaseService.State) = state.canStop && TailcatConfig.unservedReason(vpn) == null

// Both services accept starts on the same :bg main thread.
private var selectingDnsMode = false

class BaseService {

    enum class State(
        val canStop: Boolean = false,
        val started: Boolean = false,
        val connected: Boolean = false,
    ) {
        /**
         * Idle state is only used by UI and will never be returned by BaseService.
         */
        Idle,
        Connecting(true, true, false),
        Connected(true, true, true),
        Stopping,
        Stopped,
        ;

        val ownsTailscaleState: Boolean get() = started || this == Stopping
    }

    interface ExpectedException

    class Data internal constructor(private val service: Interface) {
        @Volatile var state = State.Stopped

        @Volatile var proxy: ProxyInstance? = null
        internal val dns = DnsSession()

        @Volatile var firewallHistoryFailed = false

        internal suspend fun selectDnsMode(expected: String, target: String, consent: Boolean): Boolean {
            val mode = DnsMode.entries.singleOrNull { it.name == target } ?: return false
            if (selectingDnsMode || !vpnStoppedWithoutTunnel(state, restarting, stopGate) || DataStore.baseService != null) return false
            selectingDnsMode = true
            return try {
                DataStore.configurationStore.refreshSuspend()
                if (DnsSettings.mode.name != expected || !service.permitsMode(mode, consent)) return false
                DnsSettings.selectMode(mode, consent)
                ConnectWidgets.requestRefresh()
                true
            } finally {
                selectingDnsMode = false
            }
        }

        // Another app's VPN took this service's place: its tunnel is no longer this app's, though the service is
        // still started while it stops. Takeovers are counted as they are told (VpnService.onRevoke, on a Binder
        // thread). A start notes the count before it asks Android whose the VPN is, and owns the VPN from that
        // count on once it is accepted: a takeover told in between is not that start's to forget.
        val revokes = AtomicInteger()
        var startSaw = 0

        @Volatile var ownedSince = 0

        // The count a start owns from is read first: read last, it could match a count read before a takeover.
        val revoked get() = ownedSince != revokes.get()
        var notification: ServiceNotification? = null
        var locationSpoofing: LocationSpoofing? = null

        val receiver = broadcastReceiverWithSelf { self, ctx, intent ->
            when (intent.action) {
                Intent.ACTION_SHUTDOWN -> service.persistStats(self)

                Action.RELOAD -> if (intent.requestedDnsMode() == dns.mode) {
                    service.reload(
                        intent.getLongExtra(Action.EXTRA_PROFILE_ID, -1L),
                    )
                }

                ACTION_DISCONNECT_SERVER, ACTION_RESUME_PROFILE -> service.switchProtection(intent)

                // A notification tap can arrive after the server has reconnected.
                ACTION_STOP_PROTECTION -> if (state.canStop && binder.localProtection) service.stopRunner()

                Action.TAILCAT_CHANGED -> if (!dns.local && reloadsForTailcatChange(service is VpnService, state)) service.reload()

                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    // Only act once fully Connected: the close receiver is now registered during
                    // Connecting (so stop/reload aren't lost), but proxy.box is a lateinit that
                    // isn't built until proxy.init() finishes, so sleep()/wake() here during
                    // startup would throw UninitializedPropertyAccessException.
                    if (state == State.Connected) {
                        if (NekoBox.power.isDeviceIdleMode) {
                            (dns.localBox ?: proxy?.box)?.sleep()
                        } else {
                            (dns.localBox ?: proxy?.box)?.wake()
                            if (DataStore.wakeResetConnections) {
                                Libcore.resetAllConnections(true)
                            }
                        }
                    }
                }

                Action.CLEAR_TRAFFIC -> runOnDefaultDispatcher { trafficDatabaseWork { clearTraffic(intent.getLongExtra(Action.EXTRA_GROUP_ID, 0L)) } }

                // A redraw shows the speed the app's process read, which may be older than the one posted since.
                Action.WIDGET_REDRAWN -> {
                    val speed = proxy?.looper?.latestSpeed
                    val now = state == State.Connected && notification?.listenPostSpeed == true
                    runOnDefaultDispatcher { ConnectWidgets.redrawn(NekoBox.application, speed, now) }
                }

                Action.RESET_UPSTREAM_CONNECTIONS -> runOnDefaultDispatcher {
                    Libcore.resetAllConnections(true)
                    runOnMainDispatcher {
                        Util.collapseStatusBar(ctx)
                        Toast.makeText(ctx, app.getString(R.string.connections_reset), Toast.LENGTH_SHORT)
                            .show()
                    }
                }

                NetworkAutomationService.ACTION_RECHECK -> NetworkAutomation.onRecheck(
                    intent.getBooleanExtra(NetworkAutomationService.EXTRA_REEVALUATE, false),
                )

                else -> {
                    // A manual stop pauses network automation until the next manual start.
                    val automated = intent.getBooleanExtra(Action.EXTRA_AUTOMATED, false)
                    if (dns.local && automated) return@broadcastReceiverWithSelf
                    if (!dns.local && !automated) NetworkAutomation.onUserStop(ctx)
                    service.stopRunner()
                }
            }
        }
        var closeReceiverRegistered = false

        val binder = Binder(this)
        internal val tailscale = TailscaleSessionController(this) { binder.callbackIdMap.containsKey(it) }
        var connectingJob: Job? = null

        // Kill switch reconnect while stopGate.holdTun keeps the interface up with no core behind it.
        var retryJob: Job? = null
        var retryDelayMs = KILL_SWITCH_RETRY_INITIAL_MS

        // The stop/reload decision core (pendingRestart, stopGeneration, holdTun); see
        // ServiceStopGate for the invariants and threading contract.
        val stopGate = ServiceStopGate()

        // From the end of a restart's teardown until the onStartCommand of its new start: stopped,
        // but only on the way to running again. Main thread only.
        var restarting = false

        // Main thread. null: no handoff, -1: Connect, positive: the latest explicit pick.
        var resumeTarget: Long? = null

        // A kill switch retry has no resume intent. Keep the pick until its routes are ready.
        internal var resumingProfile: Long? = null
            private set

        internal fun takeResumeTarget(): Long? {
            resumeTarget?.let { resumingProfile = it }
            resumeTarget = null
            return resumingProfile
        }

        internal fun retargetResume(profileId: Long) {
            if (resumingProfile != null) resumingProfile = profileId
        }

        internal fun finishVpnStop(target: DnsMode?) {
            if (!restarting) {
                resumeTarget = null
                resumingProfile = null
                DnsSettings.protectingLocally = false
            } else if (target != null) {
                dns.mode = target
                resumingProfile = null
                DnsSettings.protectingLocally = target == DnsMode.FULL_LOCAL
            }
        }

        // Held, one at a time, by whoever counts traffic, stores the totals of profiles or clears them: a round of
        // the TrafficLooper, its last store, the one at shutdown and a clear. So a total is never stored from what
        // was counted before a clear.
        val traffic = Mutex()

        /**
         * A screen cleared the traffic totals of [groupId]'s profiles. What the session counted for them starts from
         * zero as well: it reads from the rows which were cleared. The lists are sent what counts for each profile
         * now: they can show what a round or a store sent them, which the screen did not find in the rows it
         * cleared. That is zero, unless the service stored on its own and counted on before it heard of the clear.
         * A clear it does not hear of at all, as while it stops, is read from the rows at the next store.
         */
        suspend fun clearTraffic(groupId: Long) = traffic.withLock {
            val looper = proxy?.looper
            val stored = looper?.reconcile() ?: ProfileDatabase.proxyDao.getTraffic().associateBy { it.id }
            // The profiles the group has now, not the ones it had when the config was built.
            val now = ProfileDatabase.proxyDao.getIdsByGroup(groupId).mapNotNull { id ->
                looper?.idMap?.get(id)?.let { TrafficData(id = id, rx = it.rx, tx = it.tx) } ?: stored[id]?.let { TrafficData(id = id, rx = it.rx, tx = it.tx) }
            }
            binder.broadcast { it.cbTrafficUpdateList(now) }
        }

        private val tailcatBoard = TailcatInertBoard({ binder.tailcatStatesChanged(it) }) { inert ->
            notification?.postNotificationTailcat(inert.map { app.getString(R.string.tailcat_inert_line, it.name, it.reason) })
        }

        // Why each Tailcat profile of the connected service does not serve its apps; empty while it is not connected.
        val tailcatInert get() = tailcatBoard.current

        /** Tells the notification and the screens what [tailcatInert] is now, from the main thread. */
        fun postTailcatInert() = runOnMainDispatcher {
            val proxy = proxy?.takeIf { state == State.Connected && it.isInitialized() }
            // A copy: a held sidecar is replaced on another thread.
            tailcatBoard.publish(proxy?.let { inertTailcatProfiles(it.config, synchronized(it.tailcatProcesses) { HashMap(it.tailcatProcesses) }, it.tailcatUnserved, it.tailcatHeld) }.orEmpty())
        }

        fun changeState(s: State, msg: String? = null) {
            if (state == s && msg == null) return
            if (s == State.Stopping || s == State.Stopped) {
                stopGate.onEnterStopState()
            }
            if (s == State.Connecting || s == State.Stopping) TailscaleSessionController.stopAllAdmission()
            state = s
            if (s == State.Connected) resumingProfile = null
            if (s == State.Connected || s == State.Stopped) TailscaleSessionController.resumeAllAdmission()
            DataStore.serviceState = s
            binder.stateChanged(s, msg)
            postTailcatInert()
            ConnectWidgets.requestRefresh()
            // Network automation decides only on a settled service: not during a teardown, nor once
            // stopped while a restart is on its way. A kill switch block ends a teardown in Connecting.
            NetworkAutomation.onServiceState(settled = s != State.Stopping && !(s == State.Stopped && restarting))
        }
    }

    class Binder(private var data: Data? = null) :
        INekoBoxService.Stub(),
        CoroutineScope,
        AutoCloseable {
        private val callbacks = object : RemoteCallbackList<INekoBoxServiceCallback>() {
            override fun onCallbackDied(callback: INekoBoxServiceCallback) {
                releaseCallback(callback)
            }
        }

        val callbackIdMap = ConcurrentHashMap<IBinder, Int>()

        override val coroutineContext = Dispatchers.Main.immediate + Job()

        override fun getState(): Int = (data?.state ?: State.Idle).ordinal
        override fun getProfileName(): String {
            val data = data ?: return "Idle"
            if (data.dns.local && data.state.started) return data.dns.mode.localTitle()
            return data.proxy?.let { data.dns.title(it.displayProfileName) } ?: "Idle"
        }
        override fun getRunningProfileId(): Long {
            val proxy = data?.proxy ?: return -1L
            return proxy.looper?.selectorNowId?.takeIf { it > 0L } ?: proxy.profile.id
        }
        override fun getRevoked() = data?.revoked == true
        override fun getLatestSpeed(): SpeedDisplayData? = data?.takeIf { it.state == State.Connected }?.proxy?.looper?.latestSpeed

        // The local port of the config the service is connected with. Connected: the core has started with that
        // config, which it does not with a port another app holds, so the port is this app's. And it has stayed
        // this app's since: the core holds the socket it listens with there until it is closed, which a stop does
        // only after it has left Connected. The state is read last, so neither the config of a start still under
        // way nor a start that took this one's place meanwhile passes.
        override fun getLocalProxy(): LocalProxy? {
            val data = data ?: return null
            val proxy = data.proxy?.takeIf { it.isInitialized() } ?: return null
            if (!proxy.holdsPort) return null
            return proxy.config.localProxy.takeIf { data.state == State.Connected && data.proxy === proxy }
        }

        override fun engineSummary(profileId: Long): String? {
            val data = data?.takeIf { it.state == State.Connected } ?: return null
            val proxy = data.proxy?.takeIf { it.isInitialized() } ?: return null
            val summary = proxy.config.engineSummaries[profileId] ?: return null
            return summary.takeIf { data.state == State.Connected && data.proxy === proxy && !data.revoked }
        }

        override fun registerCallback(cb: INekoBoxServiceCallback, id: Int) {
            if (id == NekoBoxConnection.CONNECTION_ID_RESTART_BG) {
                Runtime.getRuntime().exit(0)
                return
            }
            synchronized(callbackIdMap) {
                if (!callbackIdMap.containsKey(cb.asBinder()) && !callbacks.register(cb)) return
                callbackIdMap[cb.asBinder()] = id
            }
            data?.proxy?.looper?.wake()
        }

        private val broadcastMutex = Mutex()

        suspend fun broadcast(work: (INekoBoxServiceCallback) -> Unit) {
            broadcastMutex.withLock {
                val count = callbacks.beginBroadcast()
                try {
                    repeat(count) {
                        try {
                            work(callbacks.getBroadcastItem(it))
                        } catch (_: RemoteException) {
                        } catch (_: Exception) {
                        }
                    }
                } finally {
                    callbacks.finishBroadcast()
                }
            }
        }

        override fun unregisterCallback(cb: INekoBoxServiceCallback) {
            releaseCallback(cb)
            callbacks.unregister(cb)
        }

        private fun releaseCallback(cb: INekoBoxServiceCallback) {
            synchronized(callbackIdMap) { callbackIdMap.remove(cb.asBinder()) }
            data?.tailscale?.releaseOwner(cb.asBinder())
        }

        override fun observeTailscale(cb: INekoBoxServiceCallback, sessionId: Long, profileId: Long, expectedIdentity: String) {
            data?.tailscale?.open(cb, sessionId, profileId, expectedIdentity, false)
        }

        override fun startTailscaleCheck(cb: INekoBoxServiceCallback, sessionId: Long, profileId: Long, expectedIdentity: String) {
            data?.tailscale?.open(cb, sessionId, profileId, expectedIdentity, true)
        }

        override fun closeTailscaleSession(cb: INekoBoxServiceCallback, sessionId: Long) {
            data?.tailscale?.closeSession(cb, sessionId)
        }

        override fun pingTailscalePeer(cb: INekoBoxServiceCallback, sessionId: Long, requestId: Long, peerId: String, timeoutMs: Int) {
            data?.tailscale?.ping(cb, sessionId, requestId, peerId, timeoutMs)
        }

        override fun setTailscaleExitNode(cb: INekoBoxServiceCallback, sessionId: Long, requestId: Long, peerId: String, expectedSavedSelection: String) {
            data?.tailscale?.setExit(cb, sessionId, requestId, peerId, expectedSavedSelection)
        }

        override fun cancelTailscaleRequest(cb: INekoBoxServiceCallback, sessionId: Long, requestId: Long) {
            data?.tailscale?.cancelRequest(cb, sessionId, requestId)
        }

        override fun urlTest(): Int {
            val box = data?.proxy?.box ?: error(CORE_NOT_STARTED)
            return try {
                Libcore.urlTest(
                    box,
                    DataStore.connectionTestURL,
                    DataStore.connectionTestTimeout,
                )
            } catch (e: Exception) {
                error(Protocols.genFriendlyMsg(e.readableMessage))
            }
        }

        private fun runningProxy() = data?.takeIf { it.state == State.Connected }?.proxy?.takeIf { it.isInitialized() }
            ?: error(CORE_NOT_STARTED)

        // Right after Connected a node may still be logging in or selecting its exit node. Only
        // the nodes on the tested profile's path are awaited, so another member's broken node
        // does not block the test.
        private fun awaitTailscaleNodes(proxy: ProxyInstance, profileId: Long) {
            val nodes = proxy.config.profileTailscaleNodes[profileId] ?: setOf(profileId)
            for (nodeId in nodes) {
                val endpoint = proxy.config.tailscaleEndpoints[nodeId] ?: continue
                val deadline = SystemClock.elapsedRealtime() + TAILSCALE_READY_TIMEOUT_MS
                while (true) {
                    check(data?.state == State.Connected && data?.proxy === proxy) { CORE_NOT_STARTED }
                    try {
                        Libcore.tailscaleWaitReady(
                            proxy.box,
                            endpoint.tag,
                            proxy.tailscaleReadiness.get(nodeId, endpoint.waitForExitNode),
                            1_000,
                        )
                        break
                    } catch (e: Exception) {
                        if (SystemClock.elapsedRealtime() >= deadline) throw e
                        Thread.sleep(100)
                    }
                }
            }
        }

        override fun urlTestProfile(profileId: Long): Int {
            val proxy = runningProxy()
            val tag = proxy.config.profileTagMap[profileId]
                ?: proxy.config.tailscaleEndpoints[profileId]?.tag
                ?: error(PROFILE_NOT_RUNNING)
            // A Tailcat outbound answers only its status responder and the computer's own ports.
            val link = if (profileId in proxy.config.tailcatSidecars) TailcatAccess.STATUS_URL else DataStore.connectionTestURL
            return try {
                awaitTailscaleNodes(proxy, profileId)
                Libcore.urlTestOutbound(proxy.box, tag, link, DataStore.connectionTestTimeout)
            } catch (e: Exception) {
                error(Protocols.genFriendlyMsg(e.readableMessage))
            }
        }

        // The caller's test URL and timeout: the service's copy of the settings may not have caught up with a change yet.
        override fun testWireGuardProfile(profileId: Long, fingerprint: String, answerUrl: String, testUrl: String, timeoutMs: Int): String {
            val proxy = data?.takeIf { it.state == State.Connected }?.proxy?.takeIf { it.isInitialized() }
                ?: return JSONObject().put("result", "stopping").toString()
            val core = object : RunningCore {
                override val running: Boolean get() = data?.state == State.Connected && data?.proxy === proxy

                override fun awaitTailscaleNodes(profileId: Long) = this@Binder.awaitTailscaleNodes(proxy, profileId)

                override fun urlTest(tag: String?) = if (tag == null) {
                    Libcore.urlTestOutcome(proxy.box, testUrl, timeoutMs)
                } else {
                    Libcore.urlTestOutboundOutcome(proxy.box, tag, testUrl, timeoutMs)
                }.let { TestOutcome(it.latency, it.error, it.timedOut) }

                override fun wireGuardStatus(tag: String): String = Libcore.wireGuardStatus(proxy.box, tag)

                override fun fetchText(tag: String?, link: String): String? = if (tag == null) {
                    Libcore.fetchText(proxy.box, link, timeoutMs)
                } else {
                    Libcore.fetchTextOutbound(proxy.box, tag, link, timeoutMs)
                }

                override fun elapsedRealtime() = SystemClock.elapsedRealtime()

                override fun wallClock() = System.currentTimeMillis()

                override fun sleep(ms: Long) = Thread.sleep(ms)
            }
            return testRunningPath(proxy.config, core, profileId, fingerprint, answerUrl).toString()
        }

        // Read on the main thread, where the service changes them; a service already gone answers false.
        override fun stoppedWithoutTunnel(): Boolean {
            fun read() = data?.let { vpnStoppedWithoutTunnel(it.state, it.restarting, it.stopGate) } == true
            return if (Looper.getMainLooper().isCurrentThread) read() else runBlocking(Dispatchers.Main.immediate) { read() }
        }

        override fun getLocalProtection() = data?.dns?.local == true && DnsSettings.protectingLocally
        override fun getDnsListRevision() = data?.dns?.listRevision
        override fun getDnsListDegraded() = data?.dns?.degraded == true
        override fun getFirewallHistoryFailed() = data?.firewallHistoryFailed == true

        override fun checkEncryptedResolver(secondary: Boolean): Boolean {
            val session = data ?: return false
            val box = session.dns.localBox ?: return false
            if (session.revoked || session.state != State.Connected) return false
            return box.checkEncryptedResolver(secondary) && session.dns.localBox === box && session.state == State.Connected && !session.revoked
        }

        override fun selectDnsMode(expected: String, target: String, allowUnprotected: Boolean): Boolean {
            if (Looper.getMainLooper().isCurrentThread) return false
            return runCatching {
                runBlocking(Dispatchers.Main.immediate) { data?.selectDnsMode(expected, target, allowUnprotected) == true }
            }.getOrDefault(false)
        }

        override fun tailscalePeers(profileId: Long): String {
            val proxy = runningProxy()
            val endpoint = proxy.config.tailscaleEndpoints[profileId] ?: error(PROFILE_NOT_RUNNING)
            // Only the login matters for listing peers; the exit node may be the one being replaced.
            return try {
                Libcore.tailscaleWaitReady(proxy.box, endpoint.tag, false, TAILSCALE_READY_TIMEOUT_MS)
                Libcore.tailscalePeers(proxy.box, endpoint.tag)
            } catch (e: Exception) {
                error(e.readableMessage)
            }
        }

        override fun runningTailscaleProfiles(): String = if (data?.dns?.local == true) "[]" else JSONArray(runningProxy().config.tailscaleEndpoints.keys.toList()).toString()

        override fun connections(includeClosed: Boolean): String = data?.proxy?.takeIf { it.isInitialized() }?.box?.connections(includeClosed) ?: "[]"

        override fun wireguardStatus(profileId: Long): String {
            val proxy = data?.takeIf { it.state == State.Connected }?.proxy?.takeIf { it.isInitialized() }
                ?: return wireGuardServiceStatus(false, emptyList()) { "" }
            return wireGuardServiceStatus(true, proxy.config.wireguardInstances[profileId].orEmpty()) {
                Libcore.wireGuardStatus(proxy.box, it)
            }
        }

        fun stateChanged(s: State, msg: String?) = launch {
            val profileName = profileName
            val protection = localProtection
            broadcast { it.stateChanged(s.ordinal, profileName, msg, protection) }
        }

        override fun tailcatStates(): String = tailcatStatesJson(data?.tailcatInert.orEmpty())

        fun tailcatStatesChanged(json: String) = launch { broadcast { it.cbTailcatStates(json) } }

        fun missingPlugin(pluginName: String) = launch {
            val profileName = profileName
            broadcast { it.missingPlugin(profileName, pluginName) }
        }

        override fun close() {
            data?.tailscale?.destroy()
            callbackIdMap.clear()
            callbacks.kill()
            cancel()
            data = null
        }
    }

    interface Interface {
        val data: Data
        val tag: String
        fun createNotification(profileName: String): ServiceNotification

        fun onBind(intent: Intent): IBinder? = if (intent.action == Action.SERVICE) data.binder else null

        fun reload(profileId: Long = -1L) {
            // Run off the main thread: refreshSuspend() does a DB read (PublicDatabase no longer
            // allows main-thread queries) and the selectedProxy/getById lookups below read the
            // config store + profile DB. The IPC-carried profileId (when >= 0) is authoritative
            // for the freshly-selected profile so we don't depend on the UI's async write-through
            // DB commit having landed yet.
            // Capture the stop generation now (on the receiver thread) so a stop that races the
            // async refresh below makes reloadInner() a no-op instead of reviving a stopped
            // service. This does NOT trip on Connecting->Connected progress, so a reload issued
            // while connecting still applies.
            val mode = data.dns.mode
            if (mode != DnsMode.PROFILE && (profileId >= 0L || !data.state.canStop)) return
            val reloadStopGeneration = data.stopGate.captureGeneration()
            runOnDefaultDispatcher {
                try {
                    DataStore.configurationStore.refreshSuspend()
                    if (data.stopGate.isStale(reloadStopGeneration) || data.dns.mode != mode) return@runOnDefaultDispatcher
                    check(acceptsMode(mode)) { app.getString(R.string.dns_service_invalid) }
                    if (mode != DnsMode.PROFILE) {
                        onMainDispatcher { reloadInner(reloadStopGeneration, null) }
                        return@runOnDefaultDispatcher
                    }
                    // Apply the IPC-carried selection authoritatively: 0L means "no profile"
                    // (explicit empty selection), a positive id must resolve to a real profile;
                    // a negative/absent id leaves selectedProxy as the refreshed snapshot value.
                    val named = namedProfile(profileId, profileId.takeIf { it > 0L }?.let { ProfileDatabase.proxyDao.getById(it) })
                    when (named) {
                        // A switch to a profile that is never the selected one (Tailcat) leaves the service as it is.
                        NamedProfile.REFUSE -> return@runOnDefaultDispatcher

                        NamedProfile.SELECT -> selectProfile(profileId)

                        NamedProfile.NONE -> if (profileId == 0L) selectProfile(0L)
                    }
                    // Compute the in-place selector decision here (off the main thread) so
                    // reloadInner() does no DAO reads on the UI thread. null tag =>
                    // no fast-path (fall through to the state machine). Only a profile switch
                    // carries an id; a reload without one comes from a settings change, and the
                    // in-place select would leave DNS, rules and app routing as they were.
                    val selectorTag = if (profileId > 0L) resolveSelectorReloadTag() else null
                    onMainDispatcher { reloadInner(reloadStopGeneration, selectorTag, profileId.takeIf { it == 0L || named == NamedProfile.SELECT }) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (data.stopGate.isStale(reloadStopGeneration)) return@runOnDefaultDispatcher
                    if (mode != DnsMode.PROFILE) {
                        onMainDispatcher {
                            if (!data.stopGate.isStale(reloadStopGeneration)) stopRunner(false, app.getString(R.string.dns_service_invalid))
                        }
                        return@runOnDefaultDispatcher
                    }
                    Logs.w(e)
                    Telemetry.reportFailure(DiagnosticOperation.SERVICE_RELOAD, e)
                    onMainDispatcher {
                        if (data.stopGate.isStale(reloadStopGeneration)) return@onMainDispatcher
                        if (data.state == State.Connected) Telemetry.connectionInterrupted()
                        stopRunner(
                            false,
                            "${(this@Interface as Context).getString(R.string.service_failed)} ${e.readableMessage}",
                        )
                    }
                }
            }
        }

        // Only a new selection: each write makes every process read all settings again. The settings were just refreshed.
        private fun selectProfile(profileId: Long) {
            if (DataStore.selectedProxy != profileId) DataStore.selectedProxy = profileId
        }

        private fun reloadInner(reloadStopGeneration: Long, selectorTag: String?, picked: Long? = null) {
            // A stop raced the async refresh: drop this stale reload so it can't restart a service
            // the user stopped. (A Connecting->Connected transition does NOT bump stopGeneration,
            // so an in-flight legitimate reload still applies.)
            if (data.stopGate.isStale(reloadStopGeneration)) return
            if (picked != null) data.retargetResume(picked)
            if (!data.dns.local && DataStore.selectedProxy == 0L) {
                stopRunner(false, (this as Context).getString(R.string.profile_empty))
                return
            }
            val s = data.state
            // Only take the in-place selector fast-path when fully Connected: during Connecting
            // data.proxy is set but proxy.init() may not have built config/box yet, and during
            // Stopping the box is being torn down — touching them would throw or act on a dead
            // instance. In those states fall through to the state machine below. selectorTag was
            // resolved off the main thread by the caller (null => no fast-path).
            if (s == State.Connected && selectorTag != null && selectorTag.isNotBlank()) {
                // The traffic loop sees the group's new pick in its next round and tells the screens.
                data.proxy!!.box.selectOutbound(selectorTag)
                return
            }
            when {
                s == State.Stopped -> startRunner()
                s.canStop -> stopRunner(true)
                else -> Logs.w("Illegal state $s when invoking use")
            }
        }

        // Off-main-thread resolver for reloadInner's in-place selector fast-path. Returns the
        // outbound tag to select, or null if the selector fast-path does not apply. Does all the
        // DAO reads (proxy/group) so reloadInner touches no DB on the UI thread.
        fun resolveSelectorReloadTag(): String? {
            if (data.state != State.Connected) return null
            if (!canReloadSelector()) return null
            val ent = ProfileDatabase.proxyDao.getById(DataStore.selectedProxy) ?: return null
            val proxy = data.proxy ?: return null
            val tag = proxy.config.profileTagMap[ent.id] ?: ""
            return tag.ifBlank { null }
        }

        fun canReloadSelector(): Boolean {
            val proxy = data.proxy ?: return false
            val running = proxy.lastSelectorGroupId
            if (running < 0L) return false
            val ent = ProfileDatabase.proxyDao.getById(DataStore.selectedProxy) ?: return false
            // Mirrors ConfigBuilder.buildConfig()'s selectorGroupId derivation
            // (TYPE_CONFIG/type==0 early exit; else group.isSelector -> group.id).
            // Keep in sync with ConfigBuilder.kt:106-119,179,1194.
            if (ent.type == ProxyEntity.TYPE_CONFIG &&
                (ent.requireBean() as? ConfigBean)?.type == 0
            ) {
                return false
            }
            val group = ProfileDatabase.groupDao.getById(ent.groupId) ?: return false
            val newSelectorGroupId = if (group.isSelector) group.id else -1L
            // A switch between manual and automatic selection needs a rebuilt config; in automatic
            // mode the in-place select is a no-op (urltest owns the choice) so no restart happens.
            return newSelectorGroupId == running && group.autoSelect == proxy.lastAutoSelect
        }

        suspend fun startProcesses() {
            val local = data.dns.localBox
            if (local != null) {
                local.setAsMain()
                local.start()
                data.dns.started(local) {
                    runOnMainDispatcher {
                        if (data.state == State.Connected) data.notification?.postNotificationTitle(data.binder.profileName)
                    }
                }
            } else {
                val proxy = checkNotNull(data.proxy)
                proxy.launch()
                proxy.awaitExternalProcessesReady()
                data.dns.started(proxy.box)
            }
        }

        // Only explicit user actions enter or leave automatic protection. Neither a reload, a
        // failed start nor a stop for maintenance may turn a profile into a direct connection.
        fun switchProtection(intent: Intent) {
            if (this !is VpnService || data.revoked) return
            val resume = intent.action == ACTION_RESUME_PROFILE
            val requested = intent.getLongExtra(Action.EXTRA_PROFILE_ID, -1L)
            if (resume && requested > 0L) {
                // A second pick can arrive on either side of the successor taking its snapshot.
                if (data.resumeTarget != null && (data.state == State.Stopping || data.restarting)) {
                    if (data.stopGate.pendingRestart) data.resumeTarget = requested
                    return
                }
                if (!data.dns.local && data.state.canStop) {
                    reload(requested)
                    return
                }
            }
            if (!data.state.canStop || data.dns.local != resume) return
            if (resume) {
                if (!DnsSettings.protectingLocally) return
                data.resumeTarget = requested
            }
            val generation = data.stopGate.captureGeneration()
            runOnDefaultDispatcher {
                val usable = try {
                    DataStore.configurationStore.refreshSuspend()
                    !resume || ProfileDatabase.proxyDao.getById(requested.takeIf { it > 0L } ?: DataStore.selectedProxy)
                        ?.let { it.isSelectable() && it.canBuild() } == true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    onMainDispatcher { Toast.makeText(app, R.string.dns_service_invalid, Toast.LENGTH_LONG).show() }
                    return@runOnDefaultDispatcher
                }
                onMainDispatcher {
                    if (data.stopGate.isStale(generation) || !data.state.canStop || data.revoked) return@onMainDispatcher
                    if (resume) {
                        if (data.resumeTarget != requested) return@onMainDispatcher
                        if (!usable) {
                            data.resumeTarget = null
                            Toast.makeText(app, R.string.profile_empty, Toast.LENGTH_LONG).show()
                        } else {
                            teardown(restart = true, target = DnsMode.PROFILE)
                        }
                        return@onMainDispatcher
                    }
                    val protect = DnsSettings.keepProtection
                    if (protect && (DnsSettings.selectedMode != DnsMode.PROFILE || !permitsMode(DnsMode.FULL_LOCAL, false))) {
                        Toast.makeText(app, R.string.dns_service_invalid, Toast.LENGTH_LONG).show()
                        return@onMainDispatcher
                    }
                    NetworkAutomation.onUserStop(app)
                    if (protect) teardown(restart = true, target = DnsMode.FULL_LOCAL) else stopRunner()
                }
            }
        }

        fun startRunner(resume: Boolean = false) {
            this as Context
            val intent = Intent(this, javaClass)
            if (data.dns.local) {
                check(data.restarting)
                intent.putExtra(EXTRA_DNS_MODE, data.dns.mode.name)
                intent.putExtra(EXTRA_DNS_RESTART, data.stopGate.captureGeneration())
            } else if (resume) {
                intent.action = ACTION_RESUME_PROFILE
                intent.putExtra(EXTRA_DNS_RESTART, data.stopGate.captureGeneration())
            }
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        }

        suspend fun killProcesses() {
            runServiceTeardown(
                after = {
                    wakeLock?.apply {
                        release()
                        wakeLock = null
                    }
                    // Network automation keeps evaluating while the kill switch holds the tun.
                    if (!data.stopGate.holdTun) DefaultNetworkListener.stop(this@Interface)
                },
            ) {
                TailscaleSessionController.drainAll()
                data.dns.close()
                data.proxy?.closeAndPersist()
            }
        }

        fun stopRunner(restart: Boolean = false, msg: String? = null) = teardown(restart, msg)

        private fun teardown(restart: Boolean, msg: String? = null, target: DnsMode? = null) {
            data.locationSpoofing?.stopIfNeeded()
            DataStore.baseService = null
            DataStore.vpnService = null

            // Kill switch: a restart or a failure (every stop that carries a message) keeps the VPN
            // interface up so nothing leaks while the core is down. An explicit stop releases it.
            // A DNS-only restart can hold just the virtual resolvers, never a full traffic block.
            val hold = this is VpnService && !data.revoked && when (data.dns.mode) {
                DnsMode.DNS_ONLY -> (restart || msg != null) && acceptsMode(DnsMode.DNS_ONLY)
                DnsMode.FULL_LOCAL -> (restart && conn != null) || ((DataStore.killSwitch || DnsSettings.protectingLocally) && (restart || msg != null))
                DnsMode.PROFILE -> target == DnsMode.FULL_LOCAL || (restart && conn != null && DnsSettings.keepProtection) || (DataStore.killSwitch && (restart || msg != null))
            }
            // A teardown already in progress merges this request (explicit stop cancels a
            // pending restart and releases the hold, so that teardown ends stopped rather than
            // blocking; see ServiceStopGate.onStopRequested) and we must return.
            if (data.stopGate.onStopRequested(restart, hold, data.state == State.Stopping)) return
            if (target != DnsMode.PROFILE) data.resumeTarget = null
            // Job.cancel() is the member; the wildcard import also brings the extension into scope.
            //noinspection MemberExtensionConflict
            data.retryJob?.cancel()
            // Blocked: the failure case. The service stays in the foreground with the tun held and
            // no core, reports Connecting (stoppable, reload-able) and retries with backoff.
            val mayBlock = hold && !restart
            if (!mayBlock) {
                data.notification?.destroy()
                data.notification = null
            }
            this as Service

            data.changeState(State.Stopping)

            runOnMainDispatcher {
                data.connectingJob?.cancelAndJoin() // ensure stop connecting first
                // we use a coroutineScope here to allow clean-up in parallel
                coroutineScope {
                    killProcesses()
                    data.proxy = null
                }
                // A stop merged after the teardown kept the tun released the hold: a second pass
                // closes the tun and unregisters the network listener.
                if (data.stopGate.holdReleased()) killProcesses()
                // VpnService drops the hold when it ended up without an interface: then nothing
                // blocks, and the service stops normally instead of claiming protection.
                val blocked = mayBlock && data.stopGate.holdTun
                if (!blocked) {
                    val data = data
                    if (data.closeReceiverRegistered && !((data.dns.local || target != null) && data.stopGate.pendingRestart)) {
                        unregisterReceiver(data.receiver)
                        data.closeReceiverRegistered = false
                    }
                    data.notification?.destroy()
                    data.notification = null
                    // Also the bare notice of a start stopped before it had its own: a bound service lives on.
                    stopForeground(Service.STOP_FOREGROUND_REMOVE)
                }

                if (blocked) {
                    // startForegroundService demands a notification; a failure ahead of
                    // onStartConnect has not created one yet.
                    val title = data.dns.mode.blockingTitle()
                    val notification = data.notification
                    if (notification == null) data.notification = createNotification(title) else notification.postNotificationTitle(title)
                    // Keep socket protection for the UI process so connection tests still leave
                    // through the underlying network while the tun drops everything else.
                    DataStore.vpnService = this@Interface as VpnService
                    Libcore.serveProtect(true)
                    data.changeState(State.Connecting, msg)
                    scheduleKillSwitchRetry()
                    return@runOnMainDispatcher
                }
                Libcore.serveProtect(false)

                // Re-read pendingRestart: an explicit CLOSE that raced this teardown may have
                // cleared it. Read before the state change, which tells network automation whether
                // this stop is only the gap before a restart.
                data.restarting = data.stopGate.consumeRestart()
                // The core is gone: identities of profiles deleted while it ran can go now.
                if (!data.dns.local) runOnDefaultDispatcher { pruneTailscaleState() }
                if (this@Interface is VpnService) data.finishVpnStop(target)
                data.changeState(State.Stopped, msg)
                // stop the service if nothing has bound to it.
                if (data.restarting) {
                    try {
                        startRunner(resume = target == DnsMode.PROFILE)
                    } catch (e: IllegalStateException) {
                        if (!data.dns.local && target == null) throw e
                        data.restarting = false
                        stopRunner(false, getString(R.string.dns_service_invalid))
                    }
                } else {
                    stopSelf()
                }
            }
        }

        // Doubling backoff capped at a minute; no jitter and no failure classification, so a
        // deterministic failure (no profile, bad config) retries once a minute until stopped.
        private fun scheduleKillSwitchRetry() {
            val delayMs = data.retryDelayMs
            data.retryDelayMs = (delayMs * 2).coerceAtMost(KILL_SWITCH_RETRY_MAX_MS)
            data.retryJob = runOnMainDispatcher {
                delay(delayMs)
                if (data.stopGate.holdTun && data.state == State.Connecting && data.proxy == null) stopRunner(true)
            }
        }

        fun persistStats(receiver: BroadcastReceiver) {
            // Flush the final per-profile cumulative rx/tx so a hard ACTION_SHUTDOWN doesn't
            // drop the last session's bytes (normal teardown already persists via
            // TrafficLooper.stop()). Per-profile cumulative traffic reuses the existing
            // ProxyEntity.tx/rx columns - no new table / migration.
            //
            // Use goAsync() instead of blocking onReceive (the main thread) with runBlocking:
            // the system keeps the process alive until pending.finish(), so the flush still
            // lands on a hard shutdown without parking the main thread (~5s) near the ANR limit.
            // Snapshot the looper on the receiver thread so the async block can't race a
            // concurrent teardown that nulls data.proxy.
            val looper = data.proxy?.looper ?: return
            val pending = receiver.goAsync()
            GlobalScope.launch(Dispatchers.IO) {
                try {
                    withTimeoutOrNull(5_000) { looper.persist() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                } finally {
                    pending.finish()
                }
            }
        }

        // networks
        var upstreamInterfaceName: String?

        suspend fun preInit() {
            // The network the VPN was told last. Android reports each signal change of the same one too.
            var told: Network? = null
            DefaultNetworkListener.startWithCapabilities(this) { network, capabilities ->
                if (data.dns.local) {
                    (this as VpnService).updateLocalNetwork(network, capabilities)
                    return@startWithCapabilities
                }
                NetworkAutomation.onNetwork(network)
                val link = NekoBox.connectivity.getLinkProperties(network)
                if (link != null) {
                    NekoBox.underlyingNetwork = network
                    val vpn = DataStore.vpnService
                    if (vpn != null && told != network) {
                        vpn.updateUnderlyingNetwork()
                        told = network
                    }
                    //
                    val oldName = upstreamInterfaceName
                    if (oldName != link.interfaceName) {
                        upstreamInterfaceName = link.interfaceName
                    }
                    if (oldName != null && upstreamInterfaceName != null && oldName != upstreamInterfaceName) {
                        Logs.d("Network changed: $oldName -> $upstreamInterfaceName")
                        if (DataStore.networkChangeResetConnections) {
                            Libcore.resetAllConnections(true)
                        }
                    }
                }
                // The Tailcat sidecars cannot watch the network themselves; a lost network changes their list too.
                tailcatInterfaceRefresher.refresh()
            }
        }

        var wakeLock: PowerManager.WakeLock?
        fun acquireWakeLock()

        suspend fun lateInit() {
            wakeLock?.apply {
                release()
                wakeLock = null
            }

            if (DataStore.acquireWakeLock) {
                acquireWakeLock()
                data.notification?.postNotificationWakeLockStatus(true)
            } else {
                data.notification?.postNotificationWakeLockStatus(false)
            }
        }

        // Blocks traffic until the core takes over, where a kill switch can do that.
        fun blockWhileConnecting() = Unit

        /** Refuse stale targets and unselectable Tailcat profiles before VPN preparation or acquiring a tunnel. */
        fun refusesStart(intent: Intent?): Boolean {
            val mode = intent.requestedDnsMode()
            if (data.state == State.Stopped) {
                if (data.restarting && (intent?.action == ACTION_RESUME_PROFILE) != (data.resumeTarget != null)) return true
                if (data.restarting && (data.dns.local || data.resumeTarget != null) &&
                    (mode != data.dns.mode || intent == null || data.stopGate.isStale(intent.getLongExtra(EXTRA_DNS_RESTART, -1L)))
                ) {
                    return true
                }
                // The tile and VPN can outlive the UI process. Check durable intent before prepare()
                // can take over another VPN or a bare kill-switch tunnel can be installed.
                val allowed = runCatching {
                    DataStore.configurationStore.refreshBlocking()
                    !selectingDnsMode && mode != null && acceptsMode(mode) && when {
                        data.restarting -> data.dns.mode == mode && !data.revoked
                        mode == DnsMode.PROFILE -> intent?.action != ACTION_RESUME_PROFILE
                        else -> intent != null && !intent.hasExtra(EXTRA_DNS_RESTART) && !intent.getBooleanExtra(Action.EXTRA_AUTOMATED, true)
                    }
                }.getOrDefault(false)
                if (!allowed) {
                    this as Service
                    ServiceNotification.enterForeground(this, if (this is VpnService) "service-vpn" else "service-proxy")
                    if (mode != DnsMode.PROFILE) Toast.makeText(this, R.string.dns_service_invalid, Toast.LENGTH_LONG).show()
                    if (data.restarting) {
                        data.restarting = false
                        registerCloseReceiver()
                        stopRunner(false, getString(R.string.dns_service_invalid))
                    } else {
                        stopForeground(Service.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                    return true
                }
            }
            val id = intent?.getLongExtra(Action.EXTRA_PROFILE_ID, -1L) ?: -1L
            if (id <= 0L) return false
            val named = runCatching { runBlocking(Dispatchers.IO) { ProfileDatabase.proxyDao.getById(id) } }.getOrNull()
            if (namedProfile(id, named) != NamedProfile.REFUSE) return false
            this as Service
            Toast.makeText(this, R.string.tailcat_not_selectable, Toast.LENGTH_LONG).show()
            // A running service carries on as it is.
            if (data.state == State.Stopped) {
                // Android ends the process of a service started this way that stops before startForeground.
                ServiceNotification.enterForeground(this, if (this is VpnService) "service-vpn" else "service-proxy")
                stopForeground(Service.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return true
        }

        fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
            if (this !is VpnService && refusesStart(intent)) return Service.START_NOT_STICKY
            val data = data
            if (data.state != State.Stopped) return Service.START_NOT_STICKY
            DataStore.baseService = this
            // The IPC-carried profile id (when >= 0) is authoritative for a cold start triggered
            // right after a UI profile selection, so :bg does not depend on the UI's async
            // write-through DB commit having landed. -1 / absent => read selectedProxy from store.
            val ipcProfileId = intent?.getLongExtra(Action.EXTRA_PROFILE_ID, -1L) ?: -1L
            val mode = checkNotNull(intent.requestedDnsMode())
            data.dns.mode = mode
            val resumeTarget = data.takeResumeTarget()
            val attempt = ConnectionAttempt()
            this as Context
            // This start ends the gap of a restart, if there was one.
            data.restarting = false
            // Resuming a server ends the automation pause, unlike a settings reload or a retry.
            if (!data.dns.local) {
                val resumed = intent?.action == ACTION_RESUME_PROFILE
                if (resumed) NetworkAutomation.onUserStart(this)
                NetworkAutomation.onServiceStart(byUser = resumed || intent?.getBooleanExtra(Action.EXTRA_AUTOMATED, true) == false)
            }

            data.ownedSince = data.startSaw
            data.changeState(State.Connecting)
            blockWhileConnecting()
            // Register the CLOSE/RELOAD/SHUTDOWN receiver SYNCHRONOUSLY here, before the async
            // refresh below, so a stop/reload broadcast issued during the cold-start window is
            // delivered rather than lost (the receiver used to be registered only after the
            // off-main work, opening a drop window).
            registerCloseReceiver()
            // Android ends the process of a service started this way that stops before startForeground, as a
            // start that fails or is stopped while it prepares does; the start's own notice replaces this one.
            if (data.notification == null) ServiceNotification.enterForeground(this as Service, if (this is VpnService) "service-vpn" else "service-proxy")
            // Read config off-main first (PublicDatabase no longer allows main-thread queries),
            // then run the existing connect logic on the main dispatcher. onStartCommand returns
            // synchronously; the null-profile short-circuit now lives inside the job.
            // Track the connect coroutine so stopRunner()/reload() can cancel an in-flight
            // start. Without this, data.connectingJob stays null and stopRunner's
            // cancelAndJoin() is a no-op: a superseded start's awaitExternalProcessesReady()
            // keeps polling a now-killed sidecar port until its readiness deadline
            // and then throws "sidecar listener not ready", surfacing a false
            // "connection failed" even though the live instance is already carrying traffic.
            data.connectingJob = runOnDefaultDispatcher {
                try {
                    if (mode == DnsMode.FULL_LOCAL && DataStore.killSwitch) check((this@Interface as VpnService).conn != null)
                    TailscaleSessionController.drainAll()
                    DataStore.configurationStore.refreshSuspend()
                    check(acceptsMode(mode)) { getString(R.string.dns_service_invalid) }
                    if (mode != DnsMode.PROFILE) {
                        onMainDispatcher { data.connectingJob = onStartConnect(null, attempt) }
                        return@runOnDefaultDispatcher
                    }
                    // A named profile that can be selected becomes the selection; a refused one never got here.
                    when {
                        ipcProfileId == 0L -> selectProfile(0L)
                        ipcProfileId > 0L && namedProfile(ipcProfileId, ProfileDatabase.proxyDao.getById(ipcProfileId)) == NamedProfile.SELECT -> selectProfile(ipcProfileId)
                    }
                    val profileId = resumeTarget?.takeIf { it > 0L } ?: DataStore.selectedProxy
                    val proxy = ProfileDatabase.proxyDao.getById(profileId)?.takeIf {
                        resumeTarget == null || (it.isSelectable() && it.canBuild())
                    }?.let {
                        ProxyInstance(it, this@Interface)
                    }
                    onMainDispatcher {
                        // Assign connectingJob to the inner connect job from HERE (after
                        // onStartConnect returns it), not from inside onStartConnect, so a
                        // racing stopRunner() never sees this outer setup coroutine as the
                        // tracked job once the inner connect job exists.
                        data.connectingJob = onStartConnect(proxy, attempt)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (mode != DnsMode.PROFILE) {
                        onMainDispatcher { stopRunner(false, getString(R.string.dns_service_invalid)) }
                        return@runOnDefaultDispatcher
                    }
                    Logs.w(e)
                    attempt.complete(ConnectionOutcome.PREPARE_ERROR, e)
                    Telemetry.reportFailure(DiagnosticOperation.SERVICE_PREPARE, e)
                    onMainDispatcher {
                        stopRunner(
                            false,
                            "${getString(R.string.service_failed)} ${e.readableMessage}",
                        )
                    }
                }
            }
            return Service.START_NOT_STICKY
        }

        private fun registerCloseReceiver() {
            this as Context
            val data = data
            if (data.closeReceiverRegistered) return
            val filter = IntentFilter().apply {
                addAction(Action.RELOAD)
                addAction(Intent.ACTION_SHUTDOWN)
                addAction(Action.CLOSE)
                addAction(ACTION_DISCONNECT_SERVER)
                addAction(ACTION_STOP_PROTECTION)
                addAction(ACTION_RESUME_PROFILE)
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                addAction(Action.RESET_UPSTREAM_CONNECTIONS)
                addAction(Action.CLEAR_TRAFFIC)
                addAction(Action.WIDGET_REDRAWN)
                addAction(NetworkAutomationService.ACTION_RECHECK)
                addAction(Action.TAILCAT_CHANGED)
            }
            ContextCompat.registerReceiver(this, data.receiver, filter, "$packageName.SERVICE", null, ContextCompat.RECEIVER_NOT_EXPORTED)
            data.closeReceiverRegistered = true
        }

        private fun onStartConnect(proxy: ProxyInstance?, attempt: ConnectionAttempt): Job? {
            this as Context
            val data = data
            if (proxy == null && !data.dns.local) { // gracefully shutdown: https://stackoverflow.com/q/47337857/2245107
                data.notification = createNotification("")
                attempt.complete(ConnectionOutcome.NO_PROFILE)
                stopRunner(false, getString(R.string.profile_empty))
                return null
            }

            data.proxy = proxy
            BootReceiver.enabled = BootReceiver.wanted

            return runOnMainDispatcher {
                try {
                    // Reuse the title computed during ProxyInstance construction (off the main
                    // thread); calling genTitle() here would do a groupDao read on the main thread.
                    // A kill-switch hold left the previous notification alive; replace it.
                    data.notification?.destroy()
                    data.notification = createNotification(proxy?.displayProfileName ?: getString(R.string.connecting))

                    if (proxy != null) Executable.killAll() // clean up old processes
                    preInit()
                    if (proxy == null) {
                        data.dns.prepareLocal((this@Interface as VpnService).blockPolicy())
                        check(acceptsMode(data.dns.mode) && !data.revoked)
                    } else {
                        // buildConfig() (via proxy.init()) does synchronous group/profile DAO reads;
                        // run it off the main thread so it works with the main-thread-DB allowance
                        // removed. init() is suspend and does not touch the UI.
                        attempt.kind = profileKind(proxy.profile)
                        onDefaultDispatcher { proxy.init() }
                        if (DataStore.currentProfile != proxy.profile.id) DataStore.currentProfile = proxy.profile.id

                        proxy.processes = GuardedProcessPool {
                            Logs.w(it)
                            Telemetry.reportFailure(DiagnosticOperation.EXTERNAL_PROCESS, it)
                            when (data.state) {
                                State.Connected -> Telemetry.connectionInterrupted()
                                State.Connecting -> attempt.complete(ConnectionOutcome.PROCESS_EXIT, it)
                                else -> Unit
                            }
                            stopRunner(false, it.readableMessage)
                        }
                    }
                    startProcesses()
                    if (this@Interface is VpnService && (data.resumingProfile != null || DnsSettings.protectingLocally) && !awaitVpnHandoff()) {
                        if (proxy != null) attempt.complete(ConnectionOutcome.START_ERROR)
                        stopRunner(false, getString(R.string.dns_protection_handoff_timeout))
                        return@runOnMainDispatcher
                    }
                    data.stopGate.holdTun = false
                    data.retryDelayMs = KILL_SWITCH_RETRY_INITIAL_MS
                    data.changeState(State.Connected)
                    if (data.dns.filtered) data.notification?.postNotificationTitle(data.binder.profileName)
                    // Even with spoofing off, a simulated location a killed process left behind brings up
                    // the notice that asks to remove it in the app.
                    if (proxy != null) (data.locationSpoofing ?: LocationSpoofing(this@Interface).also { data.locationSpoofing = it }).start(proxy)

                    lateInit()
                    if (proxy != null) attempt.complete(ConnectionOutcome.CONNECTED)
                } catch (_: CancellationException) { // if the job was canceled, it is the canceler's responsibility to call stopRunner
                } catch (_: UnknownHostException) {
                    attempt.complete(ConnectionOutcome.DNS_ERROR)
                    stopRunner(false, getString(R.string.invalid_server))
                } catch (e: PluginManager.PluginNotFoundException) {
                    attempt.complete(ConnectionOutcome.PLUGIN_MISSING)
                    Toast.makeText(this@Interface, e.readableMessage, Toast.LENGTH_SHORT).show()
                    Logs.w(e)
                    data.binder.missingPlugin(e.plugin)
                    // Carries a message so the kill switch treats it as a failure and holds the tun.
                    stopRunner(false, e.readableMessage)
                } catch (exc: Throwable) {
                    // A stop also fails the core it catches starting, which loses its service: that error is not a
                    // second stop, which would cancel the restart the first one may be for.
                    if (!isActive) return@runOnMainDispatcher
                    if (proxy == null) {
                        stopRunner(false, getString(R.string.dns_service_invalid))
                        return@runOnMainDispatcher
                    }
                    attempt.complete(ConnectionOutcome.START_ERROR, exc)
                    Telemetry.reportFailure(DiagnosticOperation.SERVICE_START, exc)
                    if (exc.javaClass.name.endsWith("proxyerror")) {
                        // error from golang
                        Logs.w(exc.readableMessage)
                    } else {
                        Logs.w(exc)
                    }
                    stopRunner(
                        false,
                        "${getString(R.string.service_failed)} ${exc.readableMessage}",
                    )
                } finally {
                    data.connectingJob = null
                }
            }
        }
    }
}
