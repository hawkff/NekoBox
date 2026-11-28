package xyz.nekobyte.nekobox.fmt.tailcat

import java.security.MessageDigest

object TailcatIdentity {
    private val PUBLIC_KEY = Regex("nodekey:([0-9a-f]{64})")

    /**
     * The lease name of a saved key whose public key is [publicKey] (`nodekey:<64 hex>`): `id-` and the first 32 hex
     * digits of SHA-256 of the key's 32 bytes. The sidecar locks `tailcat-locks/<name>.lock` under no_backup for as
     * long as it runs with that key (libtailcat identityLockPath). Throws IllegalArgumentException for anything else.
     */
    fun leaseName(publicKey: String): String {
        val hex = requireNotNull(PUBLIC_KEY.matchEntire(publicKey)) { "Not a Tailcat public key" }.groupValues[1]
        val raw = ByteArray(32) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
        return "id-" + MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) }.take(32)
    }
}
