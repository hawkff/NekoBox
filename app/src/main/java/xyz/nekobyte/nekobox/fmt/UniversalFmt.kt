package xyz.nekobyte.nekobox.fmt

import xyz.nekobyte.nekobox.database.ProtocolRegistry
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.utils.Util

// An incoming link brings what a shared one may carry and nothing else.
fun parseUniversal(link: String): AbstractBean {
    val compressed = link.contains("?")
    val name = link.substringAfter("sn://").substringBefore(if (compressed) "?" else ":")
    // The type first: a link of an unknown or refused type is refused before its payload is read.
    val type = universalProfileType(name)
    val bytes = if (compressed) {
        Util.zlibDecompress(Util.b64Decode(link.substringAfter("?")))
    } else {
        Util.b64Decode(link.substringAfter(":").substringAfter(":"))
    }
    val archive = name.startsWith("archive-")
    return ProxyEntity(type = type).apply { putByteArray(bytes, archived = archive) }.requireBean().forSharing()
}

private fun universalProfileType(name: String): Int {
    TypeMap[name]?.let { return it }
    if (name.startsWith("archive-")) {
        name.removePrefix("archive-").toIntOrNull()?.takeIf { ProtocolRegistry.forLegacyRecord(it) == null }?.let { return it }
    }
    error("Unknown profile type")
}

fun AbstractBean.toUniversalLink(): String {
    var link = "sn://"
    // An archive keeps its own type id, also one that a later profile type uses.
    val type = if (this is ArchivedBean) originalType else ProxyEntity().putBean(this).type
    link += if (this is ArchivedBean) "archive-$type" else TypeMap.reversed[type] ?: "archive-$type"
    link += "?"
    link += Util.b64EncodeUrlSafe(Util.zlibCompress(KryoConverters.serialize(forSharing()), 9))
    return link
}

fun ProxyGroup.toUniversalLink(): String {
    var link = "sn://subscription?"
    export = true
    link += Util.b64EncodeUrlSafe(Util.zlibCompress(KryoConverters.serialize(this), 9))
    export = false
    return link
}
