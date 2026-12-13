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
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.bg.NetworkAutomation
import xyz.nekobyte.nekobox.bg.VpnService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ktx.app
import java.io.IOException
import java.util.concurrent.TimeUnit

// A cold worker has no cached service state. Ask the running VPN without starting one, then pin this fetch to it.
internal suspend fun scheduledDnsNetwork(): Network? {
    if (DataStore.serviceMode != Key.MODE_VPN) return null
    if (DnsSettings.local) {
        if (DnsSettings.endpoint?.let(::validStandaloneEndpoint) != true) return null
    } else if (!DnsSettings.enabled) {
        return null
    }
    val connectivity = NekoBox.connectivity
    val vpn = connectivity.activeNetwork ?: return null
    val capabilities = connectivity.getNetworkCapabilities(vpn) ?: return null
    if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    ) {
        return null
    }
    val service = NekoBoxConnection.startedServices().firstOrNull { it.className == VpnService::class.java.name } ?: return null
    val connected = NekoBoxConnection.ask(app, service) { !it.revoked && it.state == BaseService.State.Connected.ordinal }
    if (connected != true || !NetworkAutomation.ownVpnCarriesThisApp()) return null
    return vpn.takeIf { it == connectivity.activeNetwork }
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
