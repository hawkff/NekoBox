package xyz.nekobyte.nekobox.fmt

import xyz.nekobyte.nekobox.SingBoxOptions
import java.nio.ByteBuffer
import java.util.Base64

internal fun validEchName(name: String): Boolean {
    val host = name.removeSuffix(".")
    return host.length in 1..253 && '.' in host && !host.all { it.isDigit() || it == '.' } &&
        host.split('.').all { label ->
            label.length in 1..63 && !label.startsWith('-') && !label.endsWith('-') &&
                label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
        }
}

// An empty configuration asks sing-box to look up an HTTPS record. Resolver handshakes
// use echPem directly instead, since the resolver cannot bootstrap its own ECH lookup.
internal fun outboundEch(config: String?, queryName: String? = null) = SingBoxOptions.OutboundECHOptions().apply {
    enabled = true
    if (!config.isNullOrBlank()) this.config = echPem(config)
    if (!queryName.isNullOrBlank()) {
        require(validEchName(queryName)) { "Invalid ECH query name" }
        query_server_name = queryName
    }
}

private const val ECH_CONFIGS_BEGIN = "-----BEGIN ECH CONFIGS-----"
private const val ECH_CONFIGS_END = "-----END ECH CONFIGS-----"
private const val ECH_CONFIG_VERSION = 0xFE0D
private const val MAX_ECH_CONFIG_BASE64_LENGTH = 87_384

// Decode form spaces only in the PEM armor. Plus signs in the payload are Base64.
internal fun echLinkValue(raw: String) = if (raw.startsWith("-----BEGIN+ECH+CONFIGS-----")) raw.replace("+ECH+CONFIGS-----", " ECH CONFIGS-----") else raw

/** Share links use standard base64; sing-box expects an ECH CONFIGS PEM block. */
internal fun canonicalEchConfig(config: String?): String {
    val trimmed = requireNotNull(config) {
        "ECH config is required when ECH is enabled"
    }.trim()
    require(trimmed.isNotEmpty()) { "ECH config is required when ECH is enabled" }

    val normalized = echLinkValue(trimmed)
    val payload = if (normalized.startsWith(ECH_CONFIGS_BEGIN)) {
        require(normalized.endsWith(ECH_CONFIGS_END)) {
            "Invalid ECH config: incomplete ECH CONFIGS PEM block"
        }
        normalized.removePrefix(ECH_CONFIGS_BEGIN).removeSuffix(ECH_CONFIGS_END)
    } else {
        require(!trimmed.contains("-----BEGIN") && !trimmed.contains("-----END")) {
            "Invalid ECH config: expected base64 or an ECH CONFIGS PEM block"
        }
        trimmed
    }

    val compact = payload.filterNot { it.isWhitespace() }
    require(compact.length <= MAX_ECH_CONFIG_BASE64_LENGTH) {
        "Invalid ECH config: config list is too large"
    }
    val decoded = try {
        Base64.getDecoder().decode(compact)
    } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException("Invalid ECH config: expected standard base64", e)
    }
    validateEchConfigList(decoded)
    return Base64.getEncoder().encodeToString(decoded)
}

private fun validateEchConfigList(raw: ByteArray) {
    val encodedList = ByteBuffer.wrap(raw)
    val configList = encodedList.readUint16LengthPrefixed("ECHConfigList")
    require(!encodedList.hasRemaining()) {
        "Invalid ECH config: trailing data after ECHConfigList"
    }
    require(configList.hasRemaining()) { "Invalid ECH config: config list is empty" }

    var hasSupportedConfig = false
    while (configList.hasRemaining()) {
        val version = configList.readUint16("ECHConfig version")
        val config = configList.readUint16LengthPrefixed("ECHConfig")
        if (version == ECH_CONFIG_VERSION) {
            validateSupportedECHConfig(config)
            hasSupportedConfig = true
        }
    }
    require(hasSupportedConfig) {
        "Invalid ECH config: no supported ECHConfig entry"
    }
}

private fun validateSupportedECHConfig(config: ByteBuffer) {
    config.readUint8("config_id")
    val kem = config.readUint16("kem_id")

    val publicKey = config.readUint16LengthPrefixed("public_key")
    require(publicKey.hasRemaining() && (kem != 0x0020 || publicKey.remaining() == 32)) { "Invalid ECH public key" }

    val cipherSuites = config.readUint16LengthPrefixed("cipher_suites")
    require(cipherSuites.hasRemaining() && cipherSuites.remaining() % 4 == 0) {
        "Invalid ECH config: malformed cipher suites"
    }
    while (cipherSuites.hasRemaining()) {
        cipherSuites.readUint16("kdf_id")
        cipherSuites.readUint16("aead_id")
    }

    config.readUint8("maximum_name_length")
    val publicNameLength = config.readUint8("public_name length")
    require(publicNameLength > 0) { "Invalid ECH config: public name is empty" }
    val publicName = Charsets.US_ASCII.decode(config.readBytes(publicNameLength, "public_name")).toString()
    require(validEchName(publicName)) { "Invalid ECH public name" }

    val extensions = config.readUint16LengthPrefixed("extensions")
    while (extensions.hasRemaining()) {
        extensions.readUint16("extension type")
        extensions.readUint16LengthPrefixed("extension data")
    }
    require(!config.hasRemaining()) {
        "Invalid ECH config: trailing data in ECHConfig"
    }
}

private fun ByteBuffer.readUint8(field: String): Int {
    require(remaining() >= 1) { "Invalid ECH config: truncated $field" }
    return get().toInt() and 0xFF
}

private fun ByteBuffer.readUint16(field: String): Int {
    require(remaining() >= 2) { "Invalid ECH config: truncated $field" }
    return short.toInt() and 0xFFFF
}

private fun ByteBuffer.readUint16LengthPrefixed(field: String): ByteBuffer {
    val length = readUint16("$field length")
    return readBytes(length, field)
}

private fun ByteBuffer.readBytes(length: Int, field: String): ByteBuffer {
    require(length <= remaining()) { "Invalid ECH config: truncated $field" }
    val value = slice().apply { limit(length) }
    position(position() + length)
    return value
}

internal fun echPem(config: String?) = listOf(
    ECH_CONFIGS_BEGIN,
    canonicalEchConfig(config),
    ECH_CONFIGS_END,
)
