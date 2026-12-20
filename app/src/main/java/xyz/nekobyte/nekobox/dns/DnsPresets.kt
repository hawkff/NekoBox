package xyz.nekobyte.nekobox.dns

import android.content.Context
import android.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.parseHostsAddress
import xyz.nekobyte.nekobox.ktx.isIpAddress
import java.net.InetAddress
import java.net.URI

internal enum class DnsPresetGroup { GENERAL, CONTROL_D, COMMUNITY }

/** An encrypted resolver. A DNSCrypt stamp carries its own address; a relay makes the URL an Oblivious DoH target. */
internal data class DnsEndpoint(val url: String, val bootstrap: String, val relay: String? = null, val relayBootstrap: String? = null) {
    val dnsCrypt get() = url.startsWith(DNSCRYPT_SCHEME)
    val oblivious get() = relay != null

    override fun toString() = "DnsEndpoint"
}

internal data class DnsPreset(val name: String, val summary: String, val group: DnsPresetGroup, val endpoint: DnsEndpoint)

internal const val DNSCRYPT_SCHEME = "sdns://"

internal class DnsCryptStamp(val host: String, val port: Int, val provider: String)

// sdns:// DNSCrypt stamps: 0x01, 8 property bytes, then length-prefixed address, provider key and provider name.
internal fun dnsCryptStamp(url: String): DnsCryptStamp? {
    if (!url.startsWith(DNSCRYPT_SCHEME) || url.length > 2048) return null
    val encoded = url.substring(DNSCRYPT_SCHEME.length)
    if (encoded.isEmpty() || encoded.any { it !in 'A'..'Z' && it !in 'a'..'z' && it !in '0'..'9' && it != '-' && it != '_' }) return null
    val bytes = runCatching { Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP) }.getOrNull() ?: return null
    if (bytes.size < 9 || bytes[0] != 1.toByte()) return null
    var offset = 9
    fun field(): ByteArray? {
        if (offset >= bytes.size) return null
        val end = offset + 1 + (bytes[offset].toInt() and 0xff)
        if (end > bytes.size) return null
        return bytes.copyOfRange(offset + 1, end).also { offset = end }
    }
    val address = field()?.decodeToString() ?: return null
    val key = field() ?: return null
    val provider = field()?.decodeToString() ?: return null
    if (offset != bytes.size || key.size != 32 || provider.isEmpty() || provider.any { it.isWhitespace() || it.isISOControl() }) return null
    val (host, port) = when {
        address.startsWith('[') -> {
            val close = address.indexOf(']').takeIf { it > 0 } ?: return null
            val rest = address.substring(close + 1)
            address.substring(1, close) to if (rest.isEmpty()) 443 else rest.takeIf { it.startsWith(':') }?.substring(1)?.toIntOrNull()
        }

        ':' in address -> address.substringBefore(':') to address.substringAfter(':').toIntOrNull()

        else -> address to 443
    }
    if (port == null || port !in 1..65535) return null
    val ip = parseHostsAddress(host)?.takeIf { it == host } ?: return null
    return DnsCryptStamp(ip, port, provider)
}

// A resolver name must not need a resolver of its own to get started. Never accept credentials or a TLS downgrade.
internal fun validStandaloneEndpoint(endpoint: DnsEndpoint): Boolean {
    val (url, bootstrap, relay, relayBootstrap) = endpoint
    if (endpoint.dnsCrypt) return relay == null && relayBootstrap == null && dnsCryptStamp(url)?.host == bootstrap && usableBootstrap(bootstrap) != null
    if (relay == null && relayBootstrap == null) return validEncryptedUrl(url, bootstrap, setOf("https", "tls"))
    if (relay == null || relayBootstrap == null || !validEncryptedUrl(url, bootstrap, setOf("https")) || !validEncryptedUrl(relay, relayBootstrap, setOf("https"))) return false
    // The relay request names only the target host, so the target must use the default port.
    val target = URI(url)
    val proxy = URI(relay)
    if (target.port !in setOf(-1, 443) || target.host.removeSurrounding("[", "]").isIpAddress() || proxy.host.removeSurrounding("[", "]").isIpAddress()) return false
    // A relay that is also the target would see both the device address and the names.
    return !target.host.trimEnd('.').equals(proxy.host.trimEnd('.'), ignoreCase = true) && usableBootstrap(bootstrap) != usableBootstrap(relayBootstrap)
}

private fun usableBootstrap(bootstrap: String): InetAddress? {
    if (bootstrap.length !in 1..45 || parseHostsAddress(bootstrap) != bootstrap) return null
    val ip = runCatching { InetAddress.getByName(bootstrap) }.getOrNull() ?: return null
    return ip.takeUnless { it.isAnyLocalAddress || it.isMulticastAddress }
}

private fun validEncryptedUrl(url: String, bootstrap: String, schemes: Set<String>): Boolean {
    if (url.length !in 1..2048 || url.any { it.isWhitespace() || it.isISOControl() }) return false
    val ip = usableBootstrap(bootstrap) ?: return false
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    if (uri.scheme !in schemes || uri.host.isNullOrEmpty() || uri.rawUserInfo != null || uri.rawFragment != null || uri.rawQuery != null) return false
    if ((uri.port != -1 && uri.port !in 1..65535) || uri.rawAuthority.endsWith(':')) return false
    if (uri.scheme == "tls" && !uri.path.isNullOrEmpty() && uri.path != "/") return false
    val parsed = ("https://" + url.substringAfter("://")).toHttpUrlOrNull() ?: return false
    return !parsed.host.isIpAddress() || InetAddress.getByName(parsed.host) == ip
}

/** A short protocol label and the host to show for a resolver. */
internal fun DnsEndpoint.protocolLabel() = when {
    dnsCrypt -> "DNSCrypt"
    oblivious -> "ODoH"
    else -> url.substringBefore("://", "UDP").uppercase()
}

internal fun DnsEndpoint.displayHost(): String = dnsCryptStamp(url)?.provider
    ?: url.substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@')

// A hosted resolver selects one policy. Local copies are independent, opt-in downloads from the publishers.
private data class Community(val name: String, val code: String, val source: String, val description: Int)

private const val HAGEZI = "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/adblock"
private const val ONE_HOSTS = "https://raw.githubusercontent.com/badmojr/1Hosts/master"
private val community = listOf(
    Community("OISD Full", "oisd", "https://big.oisd.nl/", R.string.dns_preset_oisd),
    Community("OISD Basic", "oisd-basic", "https://small.oisd.nl/", R.string.dns_preset_oisd_basic),
    Community("StevenBlack Unified", "stevenblack", "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts", R.string.dns_preset_unified),
    Community("1Hosts Lite", "1hosts-lite", "$ONE_HOSTS/Lite/adblock.txt", R.string.dns_preset_light),
    Community("1Hosts Xtra", "1hosts-xtra", "$ONE_HOSTS/Xtra/adblock.txt", R.string.dns_preset_strict),
    Community("HaGeZi Light", "hagezi-light", "$HAGEZI/light.txt", R.string.dns_preset_light),
    Community("HaGeZi Normal", "hagezi-normal", "$HAGEZI/multi.txt", R.string.dns_preset_normal),
    Community("HaGeZi Pro", "hagezi-pro", "$HAGEZI/pro.txt", R.string.dns_preset_pro),
    Community("HaGeZi Pro Plus", "hagezi-proplus", "$HAGEZI/pro.plus.txt", R.string.dns_preset_strict),
    Community("HaGeZi Ultimate", "hagezi-ultimate", "$HAGEZI/ultimate.txt", R.string.dns_preset_ultimate),
    Community("HaGeZi TIF", "hagezi-tif", "$HAGEZI/tif.txt", R.string.dns_preset_threats),
    Community("AdGuard DNS Filter", "adguard", "https://adguardteam.github.io/AdGuardSDNSFilter/Filters/filter.txt", R.string.dns_preset_adguard),
)

internal fun communityLists() = community.map { it.name to it.source }

internal fun dnsPresets(context: Context): List<DnsPreset> = buildList {
    fun general(name: String, description: Int, url: String, ip: String) {
        add(DnsPreset(name, context.getString(description), DnsPresetGroup.GENERAL, DnsEndpoint(url, ip)))
    }
    general("Quad9", R.string.dns_preset_threats, "https://dns.quad9.net/dns-query", "9.9.9.9")
    general("Cloudflare", R.string.dns_preset_plain, "https://1.1.1.1/dns-query", "1.1.1.1")
    general("Google Public DNS", R.string.dns_preset_plain, "https://dns.google/dns-query", "8.8.8.8")
    // Stamps as published by the operators: quad9.net/dnscrypt/quad9-resolvers.md and adguard-dns.io/en/public-dns.html.
    general("Quad9 DNSCrypt", R.string.dns_preset_threats, "sdns://AQMAAAAAAAAADDkuOS45Ljk6ODQ0MyBnyEe4yHWM0SAkVUO-dWdG3zTfHYTAC4xHA2jfgh2GPhkyLmRuc2NyeXB0LWNlcnQucXVhZDkubmV0", "9.9.9.9")
    general("AdGuard DNSCrypt", R.string.dns_preset_ads_hint, "sdns://AQMAAAAAAAAAETk0LjE0MC4xNC4xNDo1NDQzINErR_JS3PLCu_iZEIbq95zkSV2LFsigxDIuUso_OQhzIjIuZG5zY3J5cHQuZGVmYXVsdC5uczEuYWRndWFyZC5jb20", "94.140.14.14")

    // https://controld.com/free-dns lists these HTTPS paths, not the publishers' download URLs.
    fun hosted(name: String, code: String, description: Int, group: DnsPresetGroup = DnsPresetGroup.CONTROL_D) {
        add(DnsPreset(name, context.getString(description), group, DnsEndpoint("https://freedns.controld.com/$code", "76.76.2.11")))
    }
    hosted(context.getString(R.string.dns_preset_unfiltered), "p0", R.string.dns_preset_plain)
    hosted(context.getString(R.string.dns_preset_malware), "p1", R.string.dns_preset_threats)
    hosted(context.getString(R.string.dns_preset_ads), "p2", R.string.dns_preset_ads_hint)
    hosted(context.getString(R.string.dns_preset_social), "p3", R.string.dns_preset_social_hint)
    hosted(context.getString(R.string.dns_preset_family), "family", R.string.dns_preset_family_hint)
    hosted(context.getString(R.string.dns_preset_advanced), "uncensored", R.string.dns_preset_advanced_hint)
    for (entry in community) hosted(entry.name, "x-${entry.code}", entry.description, DnsPresetGroup.COMMUNITY)
}
