package xyz.nekobyte.nekobox.dns

import android.content.Context
import android.net.Network
import android.net.NetworkCapabilities
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.bg.NetworkAutomation
import xyz.nekobyte.nekobox.bg.VpnService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ktx.app
import java.io.IOException
import java.util.concurrent.TimeUnit

// A VPN can advertise itself as unmetered even over a metered cellular network.
internal fun permitsListUpdate(vpn: NetworkCapabilities?, underlying: NetworkCapabilities?) = vpn?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true &&
    vpn.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
    underlying?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true &&
    underlying.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)

internal suspend fun scheduledDnsNetwork(): Network? = ownScheduledVpn(dnsList = true)

/** The connected VPN of a profile, for a scheduled download. A local DNS mode's VPN sends traffic out directly. */
internal suspend fun scheduledVpn(): Network? = ownScheduledVpn(dnsList = false)

// A handoff can change the running VPN without updating an unbound worker's local mode.
internal fun INekoBoxService.permitsScheduledDownload(dnsList: Boolean): Boolean {
    val profile = runningProfileId > 0L
    if (!dnsList) return profile && !revoked && state == BaseService.State.Connected.ordinal
    if (runningFilter() != true) return false
    return if (profile) DnsSettings.enabled else DnsSettings.endpoint?.let(::validStandaloneEndpoint) == true
}

// Ask the running VPN without starting one, then pin this fetch to it.
private suspend fun ownScheduledVpn(dnsList: Boolean): Network? {
    if (DataStore.serviceMode != Key.MODE_VPN) return null
    val connectivity = NekoBox.connectivity
    val vpn = connectivity.activeNetwork ?: return null
    val underlying = NekoBox.underlyingNetwork ?: return null
    if (!permitsListUpdate(connectivity.getNetworkCapabilities(vpn), connectivity.getNetworkCapabilities(underlying))) return null
    val service = NekoBoxConnection.startedServices().firstOrNull { it.className == VpnService::class.java.name } ?: return null
    val permitted = NekoBoxConnection.ask(app, service) { it.permitsScheduledDownload(dnsList) }
    if (permitted != true || !NetworkAutomation.ownVpnCarriesThisApp()) return null
    return vpn.takeIf { it == connectivity.activeNetwork && underlying == NekoBox.underlyingNetwork }
}

internal class DnsListUpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        for (source in DnsSources.read()) {
            if (!source.enabled || source.url.isEmpty()) continue
            try {
                DnsSources.refreshScheduled(source.id)
            } catch (_: IOException) {
                // Leave this list at its last successful update and continue with the other sources.
            }
        }
        return Result.success()
    }

    companion object {
        private const val WORK = "DnsListUpdate"

        fun schedule(enabled: Boolean) {
            val work = WorkManager.getInstance(app)
            if (!enabled) {
                work.cancelUniqueWork(WORK)
                return
            }
            work.enqueueUniquePeriodicWork(
                WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequest.Builder(DnsListUpdateWorker::class.java, 1, TimeUnit.DAYS)
                    .setInitialDelay(1, TimeUnit.DAYS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
                    .build(),
            )
        }
    }
}
