package xyz.nekobyte.nekobox.dns

import android.net.DnsResolver
import android.net.InetAddresses
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.CancellationSignal
import android.os.Process
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.VpnService
import xyz.nekobyte.nekobox.fmt.StandaloneDnsConfig
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.security.SecureRandom
import kotlin.coroutines.resume

private const val TXT = 16
private const val MARKER = "nekobox-filter/1"

internal fun coverageProbeName() = ByteArray(16).also(SecureRandom()::nextBytes).toHexString() + ".probe.nekobox.invalid."

// The hostname overload accepts only address and HTTPS record types. Supply one absolute TXT question.
internal fun coverageQuestion(name: String): ByteArray {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use { out ->
        out.writeShort(SecureRandom().nextInt(65536))
        out.writeShort(0x0100)
        out.writeShort(1)
        repeat(3) { out.writeShort(0) }
        for (label in name.split('.')) {
            out.writeByte(label.length)
            out.writeBytes(label)
        }
        out.writeShort(TXT)
        out.writeShort(1)
    }
    return bytes.toByteArray()
}

// Match the fresh question and exactly one local TXT answer.
internal fun coverageAnswer(name: String, answer: ByteArray, rcode: Int): Boolean {
    if (rcode != 0) return false
    val input = DataInputStream(answer.inputStream())
    fun label(value: String) = input.readUnsignedByte() == value.length && value.all { input.readUnsignedByte() == it.code }
    fun owner() = name.split('.').all(::label) // The final dot includes the root label.
    fun txtIn() = input.readUnsignedShort() == TXT && input.readUnsignedShort() == 1
    return try {
        input.readUnsignedShort()
        // Standard response, not truncated, NOERROR.
        if ((input.readUnsignedShort() and 0xfa4f) != 0x8000) return false
        if (input.readUnsignedShort() != 1 || input.readUnsignedShort() != 1 || input.readInt() != 0) return false
        if (!owner() || !txtIn()) return false
        input.mark(2)
        if (input.readUnsignedShort() != 0xc00c) {
            input.reset()
            if (!owner()) return false
        }
        if (!txtIn()) return false
        input.readInt() // TTL
        input.readUnsignedShort() == MARKER.length + 1 && label(MARKER) && input.read() == -1
    } catch (_: EOFException) {
        false
    }
}

internal data class DnsCoveragePath(val network: Network? = null, val privateDns: Boolean? = null)

// Never substitute the underlying network or another resolver if the VPN disappears.
internal fun dnsCoveragePath(): DnsCoveragePath {
    val manager = NekoBox.connectivity
    val network = manager.activeNetwork ?: return DnsCoveragePath()
    val link = manager.getLinkProperties(network) ?: return DnsCoveragePath()
    val privateDns = if (Build.VERSION.SDK_INT >= 28) link.isPrivateDnsActive else null
    val unavailable = DnsCoveragePath(privateDns = privateDns)
    if (Build.VERSION.SDK_INT < 29 || privateDns != false || link.privateDnsServerName != null) return unavailable
    val caps = manager.getNetworkCapabilities(network) ?: return unavailable
    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return unavailable
    if (Build.VERSION.SDK_INT >= 30 && caps.ownerUid != Process.myUid()) return unavailable
    val servers = if (DnsSettings.local) listOf(StandaloneDnsConfig.SERVER4, StandaloneDnsConfig.SERVER6) else listOf(VpnService.PRIVATE_VLAN4_ROUTER)
    if (link.dnsServers.isEmpty() || !servers.map(InetAddresses::parseNumericAddress).containsAll(link.dnsServers)) return unavailable
    return DnsCoveragePath(network, privateDns)
}

internal fun INekoBoxService.runningFilter(): Boolean? {
    val filtered = dnsListRevision != null
    return filtered.takeIf { !revoked && state == BaseService.State.Connected.ordinal }
}

@RequiresApi(29)
internal suspend fun checkDnsCoverage(service: INekoBoxService, network: Network): Boolean = withContext(Dispatchers.IO) {
    fun current() = dnsCoveragePath().network == network && service.runningFilter() == true
    try {
        val name = coverageProbeName()
        if (!current()) return@withContext false
        ensureActive()
        val captured = withTimeoutOrNull(4_000) {
            suspendCancellableCoroutine<Boolean> { continuation ->
                val signal = CancellationSignal()
                continuation.invokeOnCancellation { signal.cancel() }
                DnsResolver.getInstance().rawQuery(
                    network,
                    coverageQuestion(name),
                    DnsResolver.FLAG_NO_CACHE_STORE,
                    Dispatchers.IO.asExecutor(),
                    signal,
                    object : DnsResolver.Callback<ByteArray> {
                        override fun onAnswer(answer: ByteArray, rcode: Int) = continuation.resume(coverageAnswer(name, answer, rcode))
                        override fun onError(error: DnsResolver.DnsException) = continuation.resume(false)
                    },
                )
            }
        }
        captured == true && current()
    } catch (_: Exception) {
        ensureActive()
        false
    }
}
