package xyz.nekobyte.nekobox.dns

import android.net.DnsResolver
import android.net.Network
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import libcore.Libcore
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.canonicalEchConfig
import xyz.nekobyte.nekobox.ui.ServiceReload
import kotlin.coroutines.resume

internal data class SiteEchOutcome(@StringRes val message: Int, val ttl: Long? = null)

internal fun siteEchOutcome(status: String, configs: String, https: Boolean, ttl: Long): SiteEchOutcome {
    if (status == "configs") {
        val valid = configs.lineSequence().any {
            try {
                canonicalEchConfig(it)
                true
            } catch (_: IllegalArgumentException) {
                false
            }
        }
        if (!valid) return SiteEchOutcome(R.string.site_ech_malformed)
        return SiteEchOutcome(if (https) R.string.site_ech_https else R.string.site_ech_svcb, ttl)
    }
    return SiteEchOutcome(
        when (status) {
            "invalid" -> R.string.site_ech_invalid
            "absent" -> R.string.site_ech_absent
            "empty" -> R.string.site_ech_empty
            "blocked" -> R.string.site_ech_blocked
            "disabled" -> R.string.site_ech_disabled
            "missing" -> R.string.site_ech_missing
            else -> R.string.site_ech_failed
        },
    )
}

internal suspend fun checkSiteEch(host: String, service: INekoBoxService?): SiteEchOutcome = withContext(Dispatchers.IO) {
    if (Build.VERSION.SDK_INT < 29) return@withContext SiteEchOutcome(R.string.dns_coverage_old)
    val unavailable = SiteEchOutcome(R.string.dns_coverage_unavailable)
    val failed = SiteEchOutcome(R.string.site_ech_failed)
    try {
        var result = Libcore.siteEchStart(host, true)
        if (result.status == "invalid") return@withContext SiteEchOutcome(R.string.site_ech_invalid)
        if (service == null || service.runningFilter() == null) return@withContext SiteEchOutcome(R.string.site_ech_connect)
        val profileId = service.runningProfileId
        if (!DnsSettings.local) {
            val profile = ProfileDatabase.proxyDao.getById(profileId) ?: return@withContext unavailable
            val custom = profile.type == ProxyEntity.TYPE_CONFIG && profile.configBean?.type !in 1..2
            if (custom || DataStore.globalCustomConfig.isNotBlank() || !profile.requireBean().customConfigJson.isNullOrBlank()) {
                return@withContext SiteEchOutcome(R.string.site_ech_custom)
            }
        } else if (profileId != -1L) {
            return@withContext unavailable
        }
        val network = dnsCoveragePath().network ?: return@withContext unavailable

        // A connected VPN can serve DNS even without filtering. Null means disconnected or revoked.
        fun current() = DataStore.serviceMode == Key.MODE_VPN && !ServiceReload.pending.value &&
            service.runningProfileId == profileId && service.runningFilter() != null && dnsCoveragePath().network == network

        withTimeoutOrNull(8_000) {
            var https = true
            while (result.status == "query") {
                if (!current()) return@withTimeoutOrNull unavailable
                ensureActive()
                val (packet, rcode) = siteEchQuery(network, result.question) ?: return@withTimeoutOrNull failed
                if (!current()) return@withTimeoutOrNull unavailable
                result = result.answer(packet, rcode)
                // SVCB alone does not establish that a website advertises ECH for HTTPS.
                if (https && result.status == "absent") {
                    https = false
                    result = Libcore.siteEchStart(host, false)
                }
            }
            siteEchOutcome(result.status, result.configs, https, result.ttl)
        } ?: failed
    } catch (_: Exception) {
        ensureActive()
        failed
    }
}

@RequiresApi(29)
private suspend fun siteEchQuery(network: Network, question: ByteArray): Pair<ByteArray, Int>? = suspendCancellableCoroutine { continuation ->
    val signal = CancellationSignal()
    continuation.invokeOnCancellation { signal.cancel() }
    DnsResolver.getInstance().rawQuery(
        network,
        question,
        DnsResolver.FLAG_NO_CACHE_STORE,
        Dispatchers.IO.asExecutor(),
        signal,
        object : DnsResolver.Callback<ByteArray> {
            override fun onAnswer(answer: ByteArray, rcode: Int) = continuation.resume(answer to rcode)
            override fun onError(error: DnsResolver.DnsException) = continuation.resume(null)
        },
    )
}
