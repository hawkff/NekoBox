package xyz.nekobyte.nekobox.ui.dns

import xyz.nekobyte.nekobox.fmt.dnsServer
import xyz.nekobyte.nekobox.fmt.parseHostsAddress
import xyz.nekobyte.nekobox.fmt.parseHostsDomain

// ConfigBuilder uses the first non-comment line, not a pool of fallbacks.
private fun isServer(line: String) = line.isNotBlank() && !line.trimStart().startsWith('#')

internal fun firstResolver(value: String) = value.lineSequence().firstOrNull(::isServer)?.trim()

internal fun replaceFirstResolver(value: String, url: String): String {
    if (value.isBlank()) return url
    val lines = value.lines().toMutableList()
    val index = lines.indexOfFirst(::isServer)
    if (index >= 0) lines[index] = url else lines.add(0, url)
    return lines.joinToString("\n")
}

/** A line number to correct, or zero for an empty list. Use the config builder's transport and port rules. */
internal fun invalidResolverLine(value: String): Int? {
    var found = false
    for ((index, line) in value.lineSequence().withIndex()) {
        if (!isServer(line)) continue
        found = true
        val address = line.trim()
        if (address == "local") continue
        val authority = address.substringAfter("://").substringBefore('/').substringBefore('?')
        if (authority.isEmpty() || (authority.endsWith(':') && !authority.endsWith("::")) || '@' in authority ||
            address.any { it.isWhitespace() || it.isISOControl() || it == '\\' }
        ) {
            return index + 1
        }
        val host = try {
            dnsServer(address, "dns-check", "dns-direct").server ?: return index + 1
        } catch (_: IllegalArgumentException) {
            return index + 1
        }
        if (parseHostsAddress(host) == null && (host.all { it.isDigit() || it == '.' } || parseHostsDomain(host) == null)) return index + 1
    }
    return if (found) null else 0
}
