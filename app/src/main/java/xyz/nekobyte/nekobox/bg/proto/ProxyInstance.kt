package xyz.nekobyte.nekobox.bg.proto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import libcore.Libcore
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.ServiceNotification
import xyz.nekobyte.nekobox.bg.ServiceStopGate
import xyz.nekobyte.nekobox.bg.VpnService
import xyz.nekobyte.nekobox.bg.runRequiredCompletion
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.LOCALHOST
import xyz.nekobyte.nekobox.fmt.buildConfig
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardIdentities
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ktx.runOnMainDispatcher
import xyz.nekobyte.nekobox.net.LocalResolverImpl
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import xyz.nekobyte.nekobox.utils.PackageCache
import java.io.Closeable
import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * Waits up to [timeoutMillis] until the proxy port [port] can be listened on: an app this VPN took over
 * from, or this app's other service after a change of the service mode, may still be closing. One that stays taken
 * fails the start with the setting to change; another port would send the apps set to this one to whoever has it.
 */
internal suspend fun awaitProxyPort(port: Int, timeoutMillis: Long = 3_000L) = withContext(Dispatchers.IO) {
    val deadline = System.nanoTime() + timeoutMillis * 1_000_000
    while (true) {
        try {
            // On loopback only, which a listener on all addresses holds too: a profile may narrow where the core listens.
            ServerSocket().use {
                it.reuseAddress = true
                it.bind(InetSocketAddress(LOCALHOST, port))
            }
            break
        } catch (e: BindException) {
            if (System.nanoTime() >= deadline) {
                throw IOException(app.getString(R.string.proxy_port_in_use, port, app.getString(R.string.inbound_settings), app.getString(R.string.port_proxy)), e)
            }
        }
        delay(100)
    }
}

class ProxyInstance(profile: ProxyEntity, var service: BaseService.Interface? = null) : BoxInstance(profile) {

    internal val tailscaleReadiness = TailscaleReadinessIntent()

    var lastSelectorGroupId = -1L
    var lastAutoSelect = false
    var displayProfileName = ServiceNotification.genTitle(profile)

    // for TrafficLooper
    @Volatile
    var looper: TrafficLooper? = null

    // Whether the core holds the socket it listens with on the local port of its config, for the app's own
    // requests: from this start until its core is closed nothing else can have that port.
    @Volatile
    var holdsPort = false

    override fun buildConfig() {
        val vpn = service as? VpnService
        if (vpn == null) {
            super.buildConfig()
        } else {
            val routing = checkNotNull(vpn.routing)
            config = buildConfig(profile, ipv6Mode = routing.ipv6Mode, bypassLan = routing.bypassLan)
        }
        lastSelectorGroupId = super.config.selectorGroupId
        lastAutoSelect = super.config.autoSelect
    }

    // A connection test that holds one of the sessions runs to its end first: a VPN started over it would take the
    // session, and the test is bounded by its timeouts. A config with keys the app cannot read does not start: what
    // it would hold cannot be told.
    override suspend fun leaseWireGuard(identities: WireGuardIdentities): Closeable? {
        check(!identities.unknown) { app.getString(if (identities.malformed) R.string.wireguard_config_unreadable else R.string.vpn_wireguard_unknown_key) }
        if (identities.all.isEmpty()) return null
        return WireGuardLease.acquire(identities.all, 2L * DataStore.connectionTestTimeout + TAILSCALE_READY_TIMEOUT_MS + 5_000)
    }

    // A busy key does not fail the VPN: a sidecar of another process (a test's) is the child's to find, which waits for
    // the key's lock, then exits key_busy and is started again later.
    override val isConnectionTest get() = false

    // The VPN's core serves protect_path from setAsMain on; without the VPN the sidecar is refused.
    override fun tailcatProtectPath() = vpnProtectPath()

    // Proxy-only mode, and Android before 10, run no Tailcat profile: those with apps say why.
    internal var tailcatUnserved: Map<Long, TailcatInert> = emptyMap()

    override fun onTailcatChanged() {
        service?.data?.postTailcatInert()
    }

    override suspend fun init() {
        val service = service
        val generation = service?.data?.stopGate?.captureGeneration()
        // In VPN mode, first of all: whatever the profiles are when the build reads them, a package change from here on
        // is seen.
        if (service is VpnService) packageReceiver = packageReceiver()
        val tailcat = if (service == null) emptyList() else ProfileDatabase.proxyDao.getEntities(ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILCAT))
        if (service != null) tailcatUnserved = unservedTailcatProfiles(tailcat, service is VpnService)
        // The build's package read, fresh while there is a Tailcat profile to grant; null when it was not taken.
        val packagesRead = if (service !is VpnService || tailcat.isEmpty()) {
            null
        } else {
            try {
                PackageCache.awaitLoadSync()
                PackageCache.reload()
                true
            } catch (e: Exception) {
                Logs.w("Tailcat: installed packages unreadable", e)
                false
            }
        }
        super.init()
        Logs.d(safeConfigDiagnostics(config, pluginConfigs.size))
        if (service is VpnService && generation != null && config.tailcatUids.isNotEmpty()) {
            watchTailcatGrants(service, generation, packagesRead)
        } else {
            packageEvents.close()
        }
    }

    override suspend fun loadConfig() {
        val vpn = service as? VpnService ?: return super.loadConfig()
        // A complete custom configuration owns its own DNS routing and coverage.
        val blocks = vpn.blockPolicy(config)
        val filtered = if (fullConfig) null else vpn.data.dns.filteredBox(config.config, blocks)
        box = filtered ?: Libcore.newVpnBoxInstance(config.config, LocalResolverImpl, "", blocks)
    }

    // Runs as written, with ports of its own.
    private val fullConfig get() = profile.type == ProxyEntity.TYPE_CONFIG && (profile.requireBean() as? ConfigBean)?.type == 0

    override suspend fun launch() {
        box.setAsMain()
        // The core keeps the server a group was last switched to as it ran, and would start with that one again.
        // This start is for the profile it was given, which its config names: what the core kept goes first, so
        // no connection is ever taken through the other server.
        if (config.selectorGroupId >= 0L && !config.autoSelect) withContext(Dispatchers.IO) { box.forgetSelected() }
        // The core counts only connections routed after the counter is in, and adding it to a running core
        // races the routing of others.
        if (service != null) box.setV2rayStats(statsTags(config).joinToString("\n"))
        val port = DataStore.mixedPort
        if (config.localProxy?.port == port && !fullConfig) awaitProxyPort(port)
        super.launch() // start box
        // Without it the service reports no local port, and the app's own requests go out without the proxy.
        holdsPort = config.localProxy?.let { local -> box.holdPort(local.port).also { if (!it) Logs.w("No listener of this start was found on local port ${local.port}") } } == true
        // ponytail: fixed cap; make it a setting if anyone needs a longer history.
        box.setConnectionHistory(if (DataStore.connectionDiagnostics) 300 else 0)
        // Assign the looper synchronously so close() always observes it (no
        // launch/close race). GlobalScope matches the previous scope semantics:
        // runOnDefaultDispatcher was GlobalScope.launch(Dispatchers.Default), and
        // TrafficLooper.start() launches its own loop on this scope.
        looper = service?.let { TrafficLooper(it.data, GlobalScope) }
        looper?.start()
        // The address the core dials for the selected server, for its row's country on Home; it
        // looks up only the server the connection uses, which the core resolves anyway.
        runOnDefaultDispatcher { lookUpServer() }
    }

    private val packageEvents = TailcatPackageEvents()
    private var packageReceiver: BroadcastReceiver? = null

    private fun packageReceiver() = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val packageName = intent.data?.schemeSpecificPart
            val uid = intent.getIntExtra(Intent.EXTRA_UID, -1).takeIf { it >= 0 }
            packageEvents.deliver(packageName, uid)
        }
    }.also {
        app.registerReceiver(
            it,
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addDataScheme("package")
            },
        )
    }

    // From before the core starts: a package change that touches a profile's apps holds it at once, and the service
    // rebuilds once a grant moved. [packagesRead]: whether the build's fresh read of the packages succeeded, null when
    // it was not taken (no Tailcat profile was seen before the build).
    private fun watchTailcatGrants(service: BaseService.Interface, generation: Long, packagesRead: Boolean?) {
        // Every built Tailcat outbound, also one without a sidecar: its hold gates it all the same.
        val profiles = tailcatTags.keys.associateWith { id ->
            val bean = config.profileTagMap[id]?.let { config.trafficMap[it] }?.singleOrNull()?.requireBean() as? TailcatBean
            bean?.apps.orEmpty().filterTo(HashSet()) { it in config.tailcatUids }
        }
        val watch = TailcatGrantWatch(
            config.tailcatUids,
            profiles,
            GlobalScope + Dispatchers.IO,
            {
                PackageCache.reload()
                PackageCache.packageMap
            },
            ::holdTailcat,
            ::releaseTailcat,
            // Decided on the main thread, where a stop changes both: a VPN stopped or restarted since is left as it is.
            { runOnMainDispatcher { if (runsFor(service.data.proxy, service.data.stopGate, generation)) service.reload() } },
        )
        packageEvents.install(watch) {
            when (packagesRead) {
                false -> it.unreadable()

                // Built with packages read before this start: checked again like after an event that cannot be told.
                null -> it.packageChanged(null, null)

                true -> Unit
            }
        }
    }

    /** On the main thread: whether this core is still the service's, with no stop since it was made ([generation]). */
    internal fun runsFor(active: BoxInstance?, gate: ServiceStopGate, generation: Long) = active === this && !gate.isStale(generation)

    suspend fun closeAndPersist() = runRequiredCompletion(
        after = {
            try {
                looper?.stop()
            } finally {
                looper = null
                tailscaleReadiness.clear()
            }
        },
    ) {
        // Before the watch goes: the holds of the package changes it saw last until the native core is closed.
        retireTailcat()
        packageEvents.close()
        packageReceiver?.let { app.unregisterReceiver(it) }
        packageReceiver = null
        super.close()
    }

    // Synchronous compatibility path for Closeable callers. Service teardown uses
    // closeAndPersist() through runServiceTeardown instead of blocking its caller.
    override fun close() = runBlocking(Dispatchers.Default) {
        closeAndPersist()
    }
}
