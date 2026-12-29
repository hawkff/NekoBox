package xyz.nekobyte.nekobox.bg

import android.content.Intent
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import libcore.BoxInstance
import libcore.Libcore
import xyz.nekobyte.nekobox.Action
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsHistory
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsResolverEch
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.dns.DnsSources
import xyz.nekobyte.nekobox.dns.validStandaloneEndpoint
import xyz.nekobyte.nekobox.fmt.StandaloneDnsConfig
import xyz.nekobyte.nekobox.fmt.localFirewallConfig
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.net.LocalResolverImpl
import xyz.nekobyte.nekobox.utils.DefaultNetworkListener
import java.io.Closeable

internal const val ACTION_DISCONNECT_SERVER = "xyz.nekobyte.nekobox.DISCONNECT_SERVER"
internal const val ACTION_STOP_PROTECTION = "xyz.nekobyte.nekobox.STOP_PROTECTION"
internal const val ACTION_RESUME_PROFILE = "xyz.nekobyte.nekobox.RESUME_PROFILE"
internal const val EXTRA_DNS_MODE = "xyz.nekobyte.nekobox.EXTRA_DNS_MODE"
internal const val EXTRA_DNS_RESTART = "xyz.nekobyte.nekobox.EXTRA_DNS_RESTART"

internal fun Intent?.requestedDnsMode(): DnsMode? {
    if (this == null || !hasExtra(EXTRA_DNS_MODE)) return DnsMode.PROFILE
    if (hasExtra(Action.EXTRA_PROFILE_ID)) return null
    return DnsMode.entries.singleOrNull { it != DnsMode.PROFILE && it.name == getStringExtra(EXTRA_DNS_MODE) }
}

internal fun DnsMode.blockingTitle() = when (this) {
    DnsMode.DNS_ONLY -> app.getString(R.string.dns_service_blocking)
    DnsMode.FULL_LOCAL -> app.getString(R.string.dns_protection_blocking)
    DnsMode.PROFILE -> app.getString(R.string.kill_switch_blocking)
}

internal fun DnsMode.localTitle() = app.getString(
    when (this) {
        DnsMode.DNS_ONLY -> R.string.dns_service_only
        DnsMode.FULL_LOCAL -> if (DnsSettings.protectingLocally) R.string.dns_protection_active else R.string.dns_service_full
        DnsMode.PROFILE -> error("Not a local tunnel")
    },
)

/** An underlying network that still holds the device at a captive portal, as Android reports it. */
internal fun captivePortalNetwork(network: Network?, capabilities: NetworkCapabilities?): Network? = network?.takeIf {
    capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) &&
        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}

internal fun dnsOnlyAllowed(lockdown: Boolean?, killSwitch: Boolean, consent: Boolean) = lockdown == false && (!killSwitch || consent)

internal fun BaseService.Interface.acceptsMode(mode: DnsMode): Boolean {
    if (DnsSettings.protectingLocally && DnsSettings.selectedMode != DnsMode.PROFILE) return false
    return DnsSettings.mode == mode && permitsMode(mode, DnsSettings.dnsOnlyConsent)
}

internal fun BaseService.Interface.permitsMode(mode: DnsMode, consent: Boolean): Boolean {
    if (mode == DnsMode.PROFILE) return true
    if (this !is VpnService || DataStore.serviceMode != Key.MODE_VPN || DnsSettings.endpoint?.let(::validStandaloneEndpoint) != true) return false
    if (mode == DnsMode.FULL_LOCAL) return true
    val lockdown = if (Build.VERSION.SDK_INT >= 29) runCatching { isLockdownEnabled }.getOrNull() else null
    return dnsOnlyAllowed(lockdown, DataStore.killSwitch, consent)
}

/** A service start owns either a standalone core here or a ProxyInstance, never both. */
internal class DnsSession {
    @Volatile var mode = DnsMode.PROFILE
    val local get() = mode != DnsMode.PROFILE

    @Volatile var localBox: BoxInstance? = null
        private set

    @Volatile var listRevision: String? = null
        private set
    val filtered get() = listRevision != null

    @Volatile var degraded = false
        private set
    private var history: Closeable? = null

    /** True while captured names go to the system DNS of a captive portal network. */
    @Volatile var captivePortal = false
        private set
    private var captiveListener: Any? = null

    fun title(profile: String): String = when {
        local -> mode.localTitle()
        filtered -> app.getString(R.string.dns_service_profile, profile)
        else -> profile
    }

    // Keep policy details out of service errors, which are also logged for profile starts.
    suspend fun filteredBox(config: String, blocks: String, fallback: Boolean = false): BoxInstance? {
        if (!local && !DnsSettings.enabled) return null
        val store = DataStore.configurationStore
        for (attempt in 0..1) {
            val raw = store.getString(DnsSettings.SOURCES)
            try {
                val sources = DnsSources.policySources(raw)
                var limited = false
                val policy = withContext(Dispatchers.IO) { DnsSettings.policyJson(sources, fallback) { limited = true } }
                check(mode == DnsSettings.mode && policy.isNotBlank())
                val box = Libcore.newVpnBoxInstance(config, LocalResolverImpl, policy, blocks)
                degraded = limited
                listRevision = DnsSources.revision(sources)
                return box
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A concurrent removal may have retired a file between validation and native loading.
                if (attempt != 0) break
                store.refreshSuspend()
                if (raw == store.getString(DnsSettings.SOURCES)) break
            }
        }
        error(app.getString(R.string.dns_service_invalid))
    }

    suspend fun prepareLocal(blocks: String) = withContext(Dispatchers.IO) {
        val primary = checkNotNull(DnsSettings.endpoint)
        val secondary = DnsSettings.secondary?.takeUnless { it == primary }
        val base = StandaloneDnsConfig.build(mode, primary, secondary, DnsResolverEch.localConfigs())
        val config = if (mode == DnsMode.FULL_LOCAL) localFirewallConfig(base) else base
        localBox = checkNotNull(filteredBox(config, blocks, secondary != null))
    }

    fun started(box: BoxInstance, captivePortalChanged: () -> Unit = {}) {
        if (filtered) {
            history = runCatching { DnsHistory.start(box) }
                .onFailure { Logs.w("DNS activity unavailable") }.getOrNull()
        }
        // The core accepts the exception only if the policy allowed it for this start.
        if (local && DnsSettings.captivePortal && Build.VERSION.SDK_INT >= 29) {
            val key = Any()
            captiveListener = key
            DefaultNetworkListener.startWithCapabilities(key) { network, capabilities ->
                val portal = captivePortalNetwork(network, capabilities)
                val active = runCatching { box.setCaptivePortalNetwork(portal?.networkHandle ?: 0) }.getOrDefault(false) && portal != null
                if (active != captivePortal) {
                    captivePortal = active
                    captivePortalChanged()
                }
            }
        }
    }

    fun close() {
        captiveListener?.let(DefaultNetworkListener::stop)
        captiveListener = null
        captivePortal = false
        runCatching { history?.close() }.onFailure { Logs.w("DNS activity shutdown failed") }
        history = null
        val box = localBox
        localBox = null
        listRevision = null
        degraded = false
        box?.close()
    }
}
