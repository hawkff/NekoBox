package xyz.nekobyte.nekobox.bg.proto

import android.content.BroadcastReceiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.ServiceNotification
import xyz.nekobyte.nekobox.bg.VpnService
import xyz.nekobyte.nekobox.bg.runRequiredCompletion
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardIdentities
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.listenForPackageChanges
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.utils.PackageCache
import java.io.Closeable

class ProxyInstance(profile: ProxyEntity, var service: BaseService.Interface? = null) : BoxInstance(profile) {

    internal val tailscaleReadiness = TailscaleReadinessIntent()

    var lastSelectorGroupId = -1L
    var lastAutoSelect = false
    var displayProfileName = ServiceNotification.genTitle(profile)

    // for TrafficLooper
    var looper: TrafficLooper? = null

    // Whether the core holds the socket it listens with on the local port of its config, for the app's own
    // requests: from this start until its core is closed nothing else can have that port.
    @Volatile
    var holdsPort = false

    override fun buildConfig() {
        super.buildConfig()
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

    // Proxy-only mode runs no Tailcat profile: those with apps say why.
    internal var tailcatWithoutVpn: List<ProxyEntity> = emptyList()

    override fun onTailcatChanged() {
        service?.data?.postTailcatInert()
    }

    override suspend fun init() {
        super.init()
        Logs.d(safeConfigDiagnostics(config, pluginConfigs.size))
        if (service != null && service !is VpnService) {
            tailcatWithoutVpn = ProfileDatabase.proxyDao.getEntities(ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILCAT))
                .filter { (it.requireBean() as? TailcatBean)?.apps.isNullOrEmpty() == false }
        }
    }

    override suspend fun launch() {
        box.setAsMain()
        // The core keeps the server a group was last switched to as it ran, and would start with that one again.
        // This start is for the profile it was given, which its config names: what the core kept goes first, so
        // no connection is ever taken through the other server.
        if (config.selectorGroupId >= 0L && !config.autoSelect) box.forgetSelected()
        // The core counts only connections routed after the counter is in, and adding it to a running core
        // races the routing of others.
        if (service != null) box.setV2rayStats(statsTags(config).joinToString("\n"))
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
        watchTailcatGrants()
        // The address the core dials for the selected server, for its row's country on Home; it
        // looks up only the server the connection uses, which the core resolves anyway.
        runOnDefaultDispatcher { lookUpServer() }
    }

    private var tailcatGrantWatch: TailcatGrantWatch? = null
    private var packageReceiver: BroadcastReceiver? = null

    // From the start on, the service reloads once a package change leaves a Tailcat permit on another UID.
    private fun watchTailcatGrants() {
        val service = service ?: return
        if (config.tailcatUids.isEmpty()) return
        val watch = TailcatGrantWatch(config.tailcatUids, GlobalScope + Dispatchers.IO, {
            PackageCache.reload()
            PackageCache.packageMap
        }, { service.reload() })
        tailcatGrantWatch = watch
        packageReceiver = app.listenForPackageChanges(false) { watch.changed() }
        watch.changed()
    }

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
        tailcatGrantWatch?.close()
        tailcatGrantWatch = null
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
