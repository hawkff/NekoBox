package xyz.nekobyte.nekobox.dns

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.parseHostsAddress
import xyz.nekobyte.nekobox.ktx.isIpAddress
import java.net.InetAddress
import java.net.URI

internal enum class DnsPresetGroup { GENERAL, CONTROL_D, COMMUNITY }

internal data class DnsEndpoint(val url: String, val bootstrap: String) {
    override fun toString() = "DnsEndpoint"
}

internal data class DnsPreset(val name: String, val summary: String, val group: DnsPresetGroup, val endpoint: DnsEndpoint)

// A resolver name must not need a resolver of its own to get started. Never accept credentials or a TLS downgrade.
internal fun validStandaloneEndpoint(endpoint: DnsEndpoint): Boolean {
    val (url, bootstrap) = endpoint
    if (url.length !in 1..2048 || url.any { it.isWhitespace() || it.isISOControl() }) return false
    if (bootstrap.length !in 1..45 || parseHostsAddress(bootstrap) != bootstrap) return false
    val ip = runCatching { InetAddress.getByName(bootstrap) }.getOrNull() ?: return false
    if (ip.isAnyLocalAddress || ip.isMulticastAddress) return false
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    if (uri.scheme !in setOf("https", "tls") || uri.host.isNullOrEmpty() || uri.rawUserInfo != null || uri.rawFragment != null || uri.rawQuery != null) return false
    if ((uri.port != -1 && uri.port !in 1..65535) || uri.rawAuthority.endsWith(':')) return false
    if (uri.scheme == "tls" && !uri.path.isNullOrEmpty() && uri.path != "/") return false
    val parsed = ("https://" + url.substringAfter("://")).toHttpUrlOrNull() ?: return false
    return !parsed.host.isIpAddress() || InetAddress.getByName(parsed.host) == ip
}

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
