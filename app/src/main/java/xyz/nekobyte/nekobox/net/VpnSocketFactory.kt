package xyz.nekobyte.nekobox.net

import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.bg.VpnService
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.fmt.StandaloneDnsConfig
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

private val profileClients = setOf(InetAddress.getByName(VpnService.PRIVATE_VLAN4_CLIENT), InetAddress.getByName(VpnService.PRIVATE_VLAN6_CLIENT))
private val localClients = setOf(InetAddress.getByName(StandaloneDnsConfig.CLIENT4), InetAddress.getByName(StandaloneDnsConfig.CLIENT6))

// Before Android 11 the tunnel addresses are the only indication of who owns the VPN.
internal fun vpnSource(addresses: List<InetAddress>, destination: InetAddress?, requireProfile: Boolean): InetAddress? {
    if (addresses.isEmpty() || addresses.any { it in localClients }) throw IOException("No usable VPN")
    val clients = addresses.filter { it in profileClients }
    if (clients.isEmpty() && !requireProfile) return null
    return clients.firstOrNull { destination == null || it.javaClass == destination.javaClass }
        ?: throw IOException("No matching profile address")
}

/** Android can reuse a VPN's network ID for a local tunnel. Pin the source as well as the network. */
internal class VpnSocketFactory(private val profileOnly: Boolean, private val network: () -> Network?) : SocketFactory() {
    private fun route(destination: InetAddress?): Pair<Network, InetAddress?> {
        val vpn = network() ?: throw IOException("VPN unavailable")
        // Android can still report the old profile addresses just after the local tunnel takes over.
        if (DnsSettings.local) throw IOException("Local tunnel")
        val connectivity = NekoBox.connectivity
        val capabilities = connectivity.getNetworkCapabilities(vpn)
        if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) throw IOException("Not a VPN")
        val own = Build.VERSION.SDK_INT >= 30 && capabilities.ownerUid == Process.myUid()
        if (profileOnly && Build.VERSION.SDK_INT >= 30 && !own) throw IOException("VPN owner changed")
        val links = connectivity.getLinkProperties(vpn) ?: throw IOException("VPN unavailable")
        val source = vpnSource(links.linkAddresses.map { it.address }, destination, profileOnly || own)
        if (vpn != connectivity.activeNetwork) throw IOException("VPN changed")
        return vpn to source
    }

    fun checkedNetwork(): Network = route(null).first

    override fun createSocket(): Socket = object : Socket() {
        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val destination = (endpoint as? InetSocketAddress)?.address ?: throw IOException("Unresolved VPN destination")
            val initial = route(destination)
            val (vpn, source) = initial
            vpn.bindSocket(this)
            if (source != null) bind(InetSocketAddress(source, 0))
            if (route(destination) != initial) throw IOException("VPN changed while binding")
            super.connect(endpoint, timeout)
        }
    }

    // OkHttp resolves through the VPN and connects the unconnected socket itself.
    override fun createSocket(host: String?, port: Int) = throw UnsupportedOperationException()
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int) = throw UnsupportedOperationException()
    override fun createSocket(host: InetAddress?, port: Int) = throw UnsupportedOperationException()
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int) = throw UnsupportedOperationException()
}
