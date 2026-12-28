package xyz.nekobyte.nekobox.dns

import android.net.Network
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.NetworkAutomation
import xyz.nekobyte.nekobox.net.VpnSocketFactory
import xyz.nekobyte.nekobox.net.await
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

internal data class DnsDownload(val notModified: Boolean, val etag: String?, val lastModified: String?, val network: Network? = null) {
    override fun toString() = "DnsDownload(notModified=$notModified)"
}

internal fun validDnsListAddress(address: InetAddress) = !address.isAnyLocalAddress && !address.isLoopbackAddress && !address.isLinkLocalAddress &&
    !address.isSiteLocalAddress && !address.isMulticastAddress && !(address.address.size == 16 && (address.address[0].toInt() and 0xfe) == 0xfc)

internal fun checkedDnsListUrl(url: String): HttpUrl {
    val target = requireNotNull(url.toHttpUrlOrNull())
    require(target.isHttps && target.username.isEmpty() && target.password.isEmpty() && target.fragment == null)
    if (target.host.all { it.isDigit() || it == '.' } || ':' in target.host) {
        require(validDnsListAddress(InetAddress.getByName(target.host)))
    }
    return target
}

internal fun dnsSignatureUrl(url: String): String {
    val source = checkedDnsListUrl(url)
    return source.newBuilder().encodedPath(source.encodedPath + ".sig").build().toString()
}

// Both DNS and sockets belong to this VPN. A reconnect must fail the fetch rather than move it to the physical network.
internal suspend fun fetchDnsList(url: String, file: File, etag: String?, lastModified: String?, vpn: Network?, limit: Long, seconds: Long = 45, profileOnly: Boolean = false): DnsDownload {
    val network = vpn ?: NekoBox.connectivity.activeNetwork ?: throw SourceFailure(R.string.dns_download_connect)
    if (!NetworkAutomation.ownVpnCarriesThisApp() || network != NekoBox.connectivity.activeNetwork) throw SourceFailure(R.string.dns_download_connect)
    val profileSockets = if (profileOnly) VpnSocketFactory(profileOnly = true) { network } else null
    val client = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .socketFactory(profileSockets ?: network.socketFactory)
        .dns(object : Dns {
            override fun lookup(hostname: String) = (profileSockets?.checkedNetwork() ?: network).getAllByName(hostname).filter(::validDnsListAddress)
        })
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(seconds, TimeUnit.SECONDS)
        .build()
    var target = checkedDnsListUrl(url)
    try {
        repeat(4) { attempt ->
            currentCoroutineContext().ensureActive()
            // Android can keep the same Network when a server hands off to a direct tunnel.
            if (profileOnly && network != scheduledVpn()) throw SourceFailure(R.string.dns_download_connect)
            val request = Request.Builder().url(target).header("Accept-Encoding", "identity").apply {
                if (attempt == 0) {
                    etag?.let { header("If-None-Match", it) }
                    lastModified?.let { header("If-Modified-Since", it) }
                }
            }.build()
            client.newCall(request).await().use { response ->
                if (response.isRedirect) {
                    val redirected = requireNotNull(target.resolve(requireNotNull(response.header("Location"))))
                    target = checkedDnsListUrl(redirected.toString())
                } else {
                    val result = DnsDownload(response.code == 304, response.header("ETag"), response.header("Last-Modified"), network)
                    if (result.notModified) {
                        require(attempt == 0 && (etag != null || lastModified != null))
                        return result
                    }
                    require(response.code == 200 && response.header("Content-Encoding").orEmpty().lowercase() in setOf("", "identity"))
                    require(response.body.contentType()?.subtype != "html")
                    val expected = response.body.contentLength()
                    if (expected > limit) throw SourceFailure(R.string.dns_sources_limit)
                    response.body.byteStream().use { copyDnsList(it, file, limit) }
                    require(expected == -1L || file.length() == expected)
                    return result
                }
            }
        }
        throw SourceFailure(R.string.dns_sources_failed)
    } finally {
        client.connectionPool.evictAll()
    }
}
