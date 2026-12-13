package xyz.nekobyte.nekobox.dns

import android.util.Base64
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.canonicalEchConfig
import xyz.nekobyte.nekobox.fmt.dnsServer
import xyz.nekobyte.nekobox.fmt.validEchName
import xyz.nekobyte.nekobox.ktx.app
import java.security.MessageDigest

internal enum class DnsEchRole(val resolverKey: String, val title: Int, val local: Boolean) {
    PRIMARY(DnsSettings.ENDPOINT, R.string.dns_screen_standalone, true),
    SECONDARY(DnsSettings.SECONDARY, R.string.dns_secondary, true),
    REMOTE(Key.REMOTE_DNS, R.string.remote_dns, false),
    DIRECT(Key.DIRECT_DNS, R.string.direct_dns, false),
    ;

    val key = "${resolverKey}Ech"
}

internal object DnsResolverEch {
    val keys: Set<String> = DnsEchRole.entries.mapTo(mutableSetOf()) { it.key }

    fun localConfigs() = DataStore.configurationStore.getStrings(listOf(DnsEchRole.PRIMARY.key, DnsEchRole.SECONDARY.key))

    class Binding(val name: String, val bootstrap: String, val config: String)

    fun serverName(url: String): String? {
        if (url.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
        val authority = url.substringAfter("://").substringBefore('/').substringBefore('?')
        if (authority.isEmpty() || '@' in authority || authority.endsWith(':')) return null
        val server = try {
            dnsServer(url, "dns-check", "dns-local")
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (server.type != "https" && server.type != "tls") return null
        val host = server.server ?: return null
        return host.takeIf(::validEchName)
    }

    fun validBootstrap(name: String, ip: String) = validStandaloneEndpoint(DnsEndpoint("tls://$name", ip))

    // Bind to the entire first URI without keeping a second copy of private DoH paths or query strings.
    private fun fingerprint(role: DnsEchRole, url: String, bootstrap: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("${role.key}\n$url\n$bootstrap".toByteArray())
        return Base64.encodeToString(digest, Base64.NO_WRAP)
    }

    fun encode(role: DnsEchRole, url: String, bootstrap: String, config: String): String {
        val name = requireNotNull(serverName(url))
        require(validBootstrap(name, bootstrap) && config.isNotBlank())
        return "${fingerprint(role, url, bootstrap)}\n$bootstrap\n${canonicalEchConfig(config)}"
    }

    // Absence alone means off. A changed resolver or a corrupt binding must not produce an ordinary handshake.
    fun binding(role: DnsEchRole, url: String, raw: String?, bootstrap: String? = null): Binding? {
        if (raw == null) return null
        val fields = raw.split('\n', limit = 3)
        if (fields.size == 3 && (!role.local || fields[1] == bootstrap)) {
            val (digest, ip, config) = fields
            val name = serverName(url)
            if (name != null && config.isNotBlank() && validBootstrap(name, ip) && digest == fingerprint(role, url, ip)) {
                try {
                    return Binding(name, ip, canonicalEchConfig(config))
                } catch (_: IllegalArgumentException) {
                    // Report only the affected role, not the input or decoder error.
                }
            }
        }
        throw IllegalArgumentException(app.getString(R.string.dns_ech_rebind, app.getString(role.title)))
    }
}
