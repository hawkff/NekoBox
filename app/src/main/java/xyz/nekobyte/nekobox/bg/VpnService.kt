package xyz.nekobyte.nekobox.bg

import android.annotation.SuppressLint
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.ProxyInfo
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.system.OsConstants
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import libcore.Libcore
import xyz.nekobyte.nekobox.*
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.firewall.FIREWALL_POLICY
import xyz.nekobyte.nekobox.firewall.FirewallHistory
import xyz.nekobyte.nekobox.firewall.FirewallPolicy
import xyz.nekobyte.nekobox.firewall.installations
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult
import xyz.nekobyte.nekobox.fmt.LOCALHOST
import xyz.nekobyte.nekobox.fmt.StandaloneDnsConfig
import xyz.nekobyte.nekobox.ktx.*
import xyz.nekobyte.nekobox.ui.VpnRequestActivity
import xyz.nekobyte.nekobox.utils.Subnet
import java.io.Closeable
import java.net.Inet4Address
import android.net.VpnService as BaseVpnService

class VpnService :
    BaseVpnService(),
    BaseService.Interface {

    companion object {

        const val PRIVATE_VLAN4_CLIENT = "172.19.0.1"
        const val PRIVATE_VLAN4_ROUTER = "172.19.0.2"
        const val FAKEDNS_VLAN4_CLIENT = "198.18.0.0"
        const val FAKEDNS_VLAN6_CLIENT = "fc00::"
        const val PRIVATE_VLAN6_CLIENT = "fdfe:dcba:9876::1"
    }

    // Replaced by startVpn on the thread that starts the core, else changed by the main thread and the teardown, which
    // waits for that start first.
    @Volatile var conn: ParcelFileDescriptor? = null

    override var upstreamInterfaceName: String? = null

    @Volatile internal var routing: VpnRouting? = null
        private set
    private var watchingPackages = false
    private var packageRevision = 0L
    private var signals: FirewallSignals? = null
    private var firewallHistory: Closeable? = null

    private val packageChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // A package can change after the UID snapshot but before the tunnel finishes connecting.
            if (!data.state.canStop || data.dns.mode == DnsMode.DNS_ONLY || intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
            val current = routing
            if (current == null) {
                // Until the snapshot is ready, a new sibling of a selected UID could have any name.
                packageRevision++
                return
            }
            val name = intent.data?.schemeSpecificPart
            val uid = intent.getIntExtra(Intent.EXTRA_UID, -1)
            if (current.blocks.affectedBy(name, uid) || (name != null && name in DataStore.blockedApps.lineSequence())) reload()
        }
    }

    private fun readBlocks(): BlockedApps {
        if (data.dns.mode == DnsMode.DNS_ONLY) return BlockedApps.NONE
        val selected = DataStore.blockedApps
        val firewall = FirewallPolicy.decode(DataStore.configurationStore.getString(FIREWALL_POLICY))
        val history = FirewallHistory.enabled
        if (selected.isBlank() && !firewall.watchesApps && firewall.switches.isEmpty() && !history) return BlockedApps.NONE
        val installed = if (selected.isNotBlank() || firewall.watchesApps) installations(packageManager) else emptyMap()
        return BlockedApps.resolvePolicy(selected, installed, applicationInfo.uid, firewall, history)
    }

    override suspend fun preInit() {
        super.preInit()
        if (!watchingPackages && (DataStore.blockedApps.isNotBlank() || DataStore.configurationStore.getString(FIREWALL_POLICY) != null)) {
            registerReceiver(
                packageChanges,
                IntentFilter().apply {
                    addAction(Intent.ACTION_PACKAGE_ADDED)
                    addAction(Intent.ACTION_PACKAGE_REMOVED)
                    addDataScheme("package")
                },
            )
            watchingPackages = true
        }
        // Both publication and package broadcasts run on the main thread.
        while (true) {
            val revision = packageRevision
            val current = withContext(Dispatchers.IO) { VpnRouting(readBlocks()) }
            if (packageRevision != revision) continue
            routing = current
            break
        }
    }

    internal fun blockPolicy(config: ConfigBuildResult? = null): String {
        val current = checkNotNull(routing)
        if (!current.blocks.captureLan || config == null || !current.bypassLan) return current.blocks.policy()
        val routes = vpnRoutes(config, current.ipv6Mode).map { "${it.address.hostAddress}/${it.prefixSize}" }
        return current.blocks.policy(routes)
    }

    override suspend fun startProcesses() {
        DataStore.vpnService = this
        val blocks = checkNotNull(routing).blocks
        val box = data.dns.localBox ?: checkNotNull(data.proxy).box
        if (blocks.needsSignals) {
            signals = FirewallSignals(this, box, blocks.background)
            signals?.start()
        }
        super.startProcesses()
        // The network may have changed while the core built the tunnel on its own thread, with the one before.
        updateUnderlyingNetwork()
        data.firewallHistoryFailed = false
        if (blocks.history) {
            firewallHistory = runCatching { FirewallHistory.start(box) { data.firewallHistoryFailed = true } }
                .onFailure {
                    data.firewallHistoryFailed = true
                    box.stopFirewallHistory()
                    Logs.w("Firewall activity unavailable")
                }.getOrNull()
        }
    }

    // Android can keep the VPN network ID but still report the previous tunnel's routes after establish().
    // Treat a timeout as a failed start so normal teardown and kill switch rules still apply.
    internal suspend fun awaitVpnHandoff() = withContext(Dispatchers.IO) {
        val client = if (data.dns.local) StandaloneDnsConfig.CLIENT4 else PRIVATE_VLAN4_CLIENT
        val resolver = if (data.dns.local) StandaloneDnsConfig.SERVER4 else PRIVATE_VLAN4_ROUTER
        val manager = NekoBox.connectivity
        withTimeoutOrNull(3_000) {
            var retry = 10L
            while (true) {
                val network = manager.activeNetwork
                val link = manager.getLinkProperties(network)
                if (link != null && link.linkAddresses.any { it.address.hostAddress == client } &&
                    link.dnsServers.any { it.hostAddress == resolver } &&
                    manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true &&
                    network == manager.activeNetwork && !data.revoked
                ) {
                    break
                }
                delay(retry)
                retry = (retry * 2).coerceAtMost(200L)
            }
        } != null
    }

    override var wakeLock: PowerManager.WakeLock? = null

    @SuppressLint("WakelockTimeout")
    override fun acquireWakeLock() {
        wakeLock = NekoBox.power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nekobox:vpn")
            .apply { acquire() }
    }

    @Suppress("EXPERIMENTAL_API_USAGE")
    override suspend fun killProcesses() {
        runServiceTeardown(after = {
            runRequiredCompletion(after = { super.killProcesses() }) {
                runCatching { signals?.close() }.onFailure { Logs.w("Firewall signal shutdown failed") }
                signals = null
                runCatching { withContext(Dispatchers.IO) { firewallHistory?.close() } }.onFailure { Logs.w("Firewall activity shutdown failed") }
                firewallHistory = null
            }
        }) {
            if (data.stopGate.holdTun) {
                // Kill switch: the interface stays up with nobody reading it, so traffic drops until
                // the next core replaces it (startVpn) or the user stops. A failure ahead of the
                // core opening the tun has to block too, hence the bare interface. Without any
                // interface there is nothing that blocks, and the service must not claim otherwise.
                if (conn == null) {
                    conn = runCatching { tunBuilder().establish() }
                        .onFailure { Logs.w("kill switch could not establish a bare tun", it) }
                        .getOrNull()
                }
                if (conn == null) data.stopGate.holdTun = false
            } else {
                conn?.close()
                conn = null
                localNetwork = null
            }
        }
    }

    override fun onBind(intent: Intent) = when (intent.action) {
        SERVICE_INTERFACE -> super<BaseVpnService>.onBind(intent)
        else -> super<BaseService.Interface>.onBind(intent)
    }

    override val data = BaseService.Data(this)
    override val tag = "NekoBoxVpnService"
    override fun createNotification(profileName: String) = ServiceNotification(this, profileName, "service-vpn")

    // With the kill switch on, nothing leaves the device while the core starts: a bare interface
    // holds traffic until startVpn replaces it. The core's own sockets are protected and still reach
    // the server. A start that fails keeps it as the kill switch hold; a stop closes it.
    override fun blockWhileConnecting() {
        routing = null
        if (conn != null || (data.dns.mode != DnsMode.DNS_ONLY && !DataStore.killSwitch)) return
        conn = runCatching { tunBuilder().establish() }
            .onFailure { Logs.w("kill switch could not establish a bare tun", it) }
            .getOrNull()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Before Android's VPN preparation, which can take over another app's VPN, and before asking for consent.
        if (refusesStart(intent)) return Service.START_NOT_STICKY
        if (data.state != BaseService.State.Stopped) return Service.START_NOT_STICKY
        if (DataStore.serviceMode == Key.MODE_VPN) {
            // Only NekoBox.startService marks a manual start. Any other start, by network
            // automation, at boot, this service's own restart or Android starting its always-on
            // VPN, never asks for VPN permission from the background.
            val unattended = intent?.getBooleanExtra(Action.EXTRA_AUTOMATED, true) != false
            // Before Android is asked whose the VPN is: see BaseService.Data.revokes.
            data.startSaw = data.revokes.get()
            val local = intent.requestedDnsMode() != DnsMode.PROFILE
            when {
                local && !data.stopGate.holdTun && NetworkAutomation.otherVpnActive() -> refuseLocalStart()

                unattended && takesOverAnotherVpn(intent) -> refuseUnattendedStart(NetworkAutomation.Blocked.OTHER_VPN)

                prepare(this) == null -> return super<BaseService.Interface>.onStartCommand(intent, flags, startId)

                local -> refuseLocalStart()

                unattended -> refuseUnattendedStart(NetworkAutomation.Blocked.VPN_PERMISSION)

                else -> {
                    startActivity(
                        Intent(
                            this,
                            VpnRequestActivity::class.java,
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                    // The consent screen starts the service again once the user agrees.
                    answerForegroundDemand()
                }
            }
        }
        data.restarting = false
        stopRunner()
        return Service.START_NOT_STICKY
    }

    private fun refuseLocalStart() {
        Toast.makeText(this, R.string.dns_service_invalid, Toast.LENGTH_LONG).show()
        answerForegroundDemand()
    }

    /**
     * Whether a start that is not manual would take over another VPN, which prepare() does.
     * - Android starting this app as its always-on VPN decided that itself.
     * - A restart of a running session, such as a reload, that kept its tunnel up has nothing to
     *   take over. One that closed it checks only the VPN carrying this app's own traffic, so the VPN
     *   of another user or a work profile never ends the session. Before Android 11 that is unknown,
     *   and a VPN of the same user that leaves this app out does not show at all; such a restart can
     *   still take over.
     * - Any other start, by a rule or at boot, holds back for every VPN Android reports.
     */
    internal fun takesOverAnotherVpn(intent: Intent?): Boolean = when {
        intent?.action == SERVICE_INTERFACE -> false
        data.restarting -> !data.stopGate.holdTun && NetworkAutomation.otherVpnCarriesThisApp()
        else -> NetworkAutomation.otherVpnActive()
    }

    // Keep the exact same routes for direct LAN access when app blocks move that decision into the core.
    private fun vpnRoutes(config: ConfigBuildResult?, ipv6Mode: Int): List<Subnet> = buildList {
        resources.getStringArray(R.array.bypass_private_route).forEach { add(checkNotNull(Subnet.fromString(it))) }
        addAll(nebulaRoutes(ipv6Mode != IPv6Mode.DISABLE, config))
        if (config != null) {
            config.vpnRoutes.mapNotNullTo(this) { Subnet.fromString(it) }
        } else if (ipv6Mode == IPv6Mode.ONLY) {
            add(checkNotNull(Subnet.fromString("$FAKEDNS_VLAN6_CLIENT/18")))
        }
        add(checkNotNull(Subnet.fromString("$PRIVATE_VLAN4_ROUTER/32")))
        add(checkNotNull(Subnet.fromString("$FAKEDNS_VLAN4_CLIENT/15")))
        if (ipv6Mode != IPv6Mode.DISABLE) add(checkNotNull(Subnet.fromString("2000::/3")))
    }

    private fun nebulaRoutes(ipv6: Boolean, config: ConfigBuildResult?): List<Subnet> {
        // Before the profile is built, as in the kill switch's blocking VPN, the setting stands in.
        val joins = config?.nebula ?: (DataStore.nebulaEnabled && DataStore.nebulaConfig.isNotBlank())
        if (!joins) return emptyList()
        return try {
            Libcore.readNebulaConfig(DataStore.nebulaConfig).networks.lines().mapNotNull { Subnet.fromString(it) }
                .filter { ipv6 || it.address is Inet4Address }
        } catch (_: Exception) {
            // The core reports a broken config when it starts.
            emptyList()
        }
    }

    private fun refuseUnattendedStart(reason: NetworkAutomation.Blocked) {
        if (DataStore.networkAutomation) NetworkAutomation.blocked = reason
        answerForegroundDemand()
    }

    /**
     * For a service that stops right away. The notice goes again at once, as the app or the tile may keep the
     * service bound.
     */
    internal fun answerForegroundDemand() {
        ServiceNotification.enterForeground(this, "service-vpn")
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    inner class NullConnectionException :
        NullPointerException(),
        BaseService.ExpectedException {
        override fun getLocalizedMessage() = getString(R.string.reboot_required)
    }

    fun startVpn(tunOptionsJson: String, tunPlatformOptionsJson: String): Int {
//        Logs.d(tunOptionsJson)
//        Logs.d(tunPlatformOptionsJson)
//        val tunOptions = JSONObject(tunOptionsJson)
        if (data.dns.local) {
            check(data.dns.localBox != null && !data.revoked && acceptsMode(data.dns.mode))
        }
        checkNotNull(routing)
        val previous = conn
        conn = tunBuilder().establish() ?: throw NullConnectionException()
        // Android replaces the previous interface atomically, so an interface the kill switch held
        // across the restart hands over without a gap; only the stale descriptor is left to close.
        previous?.close()
        return conn!!.fd
    }

    private fun tunBuilder(): Builder {
        if (data.dns.local) return localTunBuilder(data.dns.mode)
        val builder = Builder().setConfigureIntent(NekoBox.configureIntent(this))
            .setSession(getString(R.string.app_name))
            .setMtu(DataStore.mtu)
        // A bare kill-switch interface may be needed before preInit has taken the snapshot.
        val current = routing ?: killSwitchRouting(::readBlocks)
        val ipv6Mode = current.ipv6Mode

        // address
        builder.addAddress(PRIVATE_VLAN4_CLIENT, 30)
        if (ipv6Mode != IPv6Mode.DISABLE) {
            builder.addAddress(PRIVATE_VLAN6_CLIENT, 126)
        }
        builder.addDnsServer(PRIVATE_VLAN4_ROUTER)

        // route
        if (current.bypassLan) {
            val routes = if (!current.blocks.captureLan) {
                vpnRoutes(data.proxy?.takeIf { it.isInitialized() }?.config, ipv6Mode)
            } else {
                Libcore.blockedAppRoutes(ipv6Mode != IPv6Mode.DISABLE).lines().map { checkNotNull(Subnet.fromString(it)) }
            }
            routes.forEach { builder.addRoute(it.address, it.prefixSize) }
        } else {
            builder.addRoute("0.0.0.0", 0)
            if (ipv6Mode != IPv6Mode.DISABLE) {
                builder.addRoute("::", 0)
            }
        }

        updateUnderlyingNetwork(builder)

        val splitApps = current.splitApps
        if (splitApps != null) {
            val individual = splitApps.lineSequence().filter { it.isNotBlank() }.toMutableSet()
            current.blocks.includeInVpn(individual, current.bypass)
            if (current.bypass) individual.remove(packageName) else individual.add(packageName)
            val invert = current.blocks.blockNew && !current.bypass
            val targets = if (invert) current.blocks.exclusionsForNewApps(individual) else individual
            val bypass = current.bypass || invert
            var added = 0
            targets.forEach {
                try {
                    if (bypass) {
                        builder.addDisallowedApplication(it)
                    } else {
                        builder.addAllowedApplication(it)
                    }
                    added++
                } catch (ex: PackageManager.NameNotFoundException) {
                    Logs.w(ex)
                }
            }

            Logs.d("VPN app routing: ${if (bypass) "bypass" else "include"} $added packages")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && DataStore.appendHttpProxy) {
            if (DataStore.allowAccess) {
                // When LAN access is enabled the mixed inbound requires authentication
                // (see DataStore.mixedInboundNeedsAuth). Android's system HTTP proxy
                // cannot supply credentials, so registering it here would just fail.
                // Skip it instead of weakening inbound auth and exposing an open LAN proxy.
                Logs.w(
                    "Append HTTP proxy was skipped because LAN access requires proxy " +
                        "authentication. Disable Allow LAN access to use system HTTP proxy.",
                )
            } else {
                val proxyInfo = runCatching {
                    val exclusionList = parseHttpProxyBypass(DataStore.httpProxyBypass)
                    if (exclusionList.isNotEmpty()) {
                        ProxyInfo.buildDirectProxy(LOCALHOST, DataStore.mixedPort, exclusionList)
                    } else {
                        ProxyInfo.buildDirectProxy(LOCALHOST, DataStore.mixedPort)
                    }
                }.getOrElse {
                    // A malformed exclusion entry must never block service start.
                    Logs.w("Invalid HTTP proxy bypass list, ignoring it", it)
                    ProxyInfo.buildDirectProxy(LOCALHOST, DataStore.mixedPort)
                }
                builder.setHttpProxy(proxyInfo)
            }
        }

        if (Build.VERSION.SDK_INT >= 29) builder.setMetered(DataStore.meteredNetwork)
        return builder
    }

    private fun localTunBuilder(mode: DnsMode) = Builder().apply {
        setConfigureIntent(NekoBox.configureIntent(this@VpnService))
        setSession(mode.localTitle())
        setMtu(StandaloneDnsConfig.MTU)
        addAddress(StandaloneDnsConfig.CLIENT4, 32)
        addAddress(StandaloneDnsConfig.CLIENT6, 128)
        addDnsServer(StandaloneDnsConfig.SERVER4)
        addDnsServer(StandaloneDnsConfig.SERVER6)
        StandaloneDnsConfig.routes(mode).forEach { (address, prefix) -> addRoute(address, prefix) }
        if (mode == DnsMode.DNS_ONLY) {
            allowFamily(OsConstants.AF_INET)
            allowFamily(OsConstants.AF_INET6)
        }
        updateUnderlyingNetwork(this)
        if (Build.VERSION.SDK_INT >= 29) setMetered(DataStore.meteredNetwork)
    }

    // Build a validated exclusion list for the system HTTP proxy. Entries are
    // Android ProxyInfo host/suffix patterns (NOT CIDRs), one per line (commas
    // also accepted). Each entry is validated individually so a single bad
    // pattern is dropped instead of invalidating the whole list or blocking
    // service start.
    private fun parseHttpProxyBypass(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split('\n', ',')
            .map { it.trim() }
            .filter { it.isNotEmpty() && isValidProxyBypassEntry(it) }
            .distinct()
    }

    // Mirror the host/suffix patterns Android's ProxyInfo accepts: a bare "*",
    // or dot-separated labels where each label is alphanumeric (hyphens allowed
    // internally) and a single "*" wildcard label is allowed only as the first
    // or last label (e.g. "192.168.*", "*.example.com"). Rejects empty labels
    // (e.g. ".."), leading/trailing dots and stray characters.
    private fun isValidProxyBypassEntry(entry: String): Boolean {
        if (entry == "*") return true
        val labels = entry.split('.')
        val label = Regex("^[A-Za-z0-9]+(-+[A-Za-z0-9]+)*$")
        labels.forEachIndexed { index, l ->
            if (l == "*") {
                if (index != 0 && index != labels.lastIndex) return false
            } else if (!label.matches(l)) {
                return false
            }
        }
        return true
    }

    @Volatile internal var localNetwork: Network? = null
        private set

    internal fun updateLocalNetwork(network: Network?, capabilities: NetworkCapabilities?) {
        val physical = network?.takeIf {
            // onAvailable can precede the first capabilities callback.
            (capabilities ?: NekoBox.connectivity.getNetworkCapabilities(it))?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true
        }
        val previous = localNetwork
        if (previous == physical) return
        localNetwork = physical
        if (conn != null) setUnderlyingNetworks(physical?.let { arrayOf(it) } ?: emptyArray())
        // The resolver pools TLS connections. Rebuild them and their cache even on a handoff
        // that keeps the same interface name. No sockets can be opened while offline.
        // The resolver is already running while Android finishes the VPN handoff.
        if (previous != null && data.state.canStop && data.dns.localBox != null) reload()
    }

    fun updateUnderlyingNetwork(builder: Builder? = null) {
        (if (data.dns.local) localNetwork else NekoBox.underlyingNetwork)?.let { network ->
            builder?.setUnderlyingNetworks(arrayOf(network))
                ?: setUnderlyingNetworks(arrayOf(network))
        }
    }

    // Android revoked the VPN: the user disconnected it in the system settings, or another VPN app
    // took over. Network automation takes that as a manual stop. Called on a binder thread.
    override fun onRevoke() {
        // At once: the tunnel is the other app's from here on, while this service takes its time to stop.
        data.revokes.incrementAndGet()
        runOnMainDispatcher {
            if (!data.dns.local) NetworkAutomation.onUserStop(this@VpnService)
            stopRunner()
        }
    }

    override fun onDestroy() {
        if (watchingPackages) unregisterReceiver(packageChanges)
        if ((data.dns.local || data.dns.filtered) && (data.state.canStop || data.restarting || data.stopGate.pendingRestart)) {
            stopRunner()
        }
        data.locationSpoofing?.stopIfNeeded()
        DataStore.vpnService = null
        conn?.close()
        conn = null
        super.onDestroy()
        data.binder.close()
    }
}
