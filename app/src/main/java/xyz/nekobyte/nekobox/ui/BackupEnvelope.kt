package xyz.nekobyte.nekobox.ui

import org.json.JSONObject
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.MAX_BACKUP_BYTES
import xyz.nekobyte.nekobox.ktx.app
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The password or the file is wrong: GCM cannot tell which. Nothing was decrypted. */
internal class WrongBackupPasswordException(cause: Throwable? = null) : IOException("Wrong password or damaged backup", cause) {
    override fun getLocalizedMessage(): String = app.getString(R.string.backup_wrong_password)
}

/** Not an envelope this app writes: refused before the key is derived. */
internal class InvalidBackupEnvelopeException(reason: String) : IOException("Not a NekoBox encrypted backup: $reason") {
    override fun getLocalizedMessage(): String = app.getString(R.string.backup_envelope_invalid)
}

/**
 * Version 4: an encrypted backup. The UTF-8 of an unchanged version 2 or 3 document, encrypted with AES-256-GCM under a key
 * scrypt derives from a password (libcore `BackupKey`, one fixed cost), the header as associated data. Apps that read only
 * versions 1 to 3 refuse it before they restore anything.
 */
internal object BackupEnvelope {
    const val VERSION = 4
    const val KDF = "scrypt"
    const val N = 32768
    const val R = 8
    const val P = 1
    const val CIPHER = "AES-256-GCM"
    const val SALT_BYTES = 32
    const val NONCE_BYTES = 12
    private const val TAG_BYTES = 16

    /** Unpadded Base64url length of [bytes] bytes. */
    private fun encodedLength(bytes: Long) = (bytes * 4 + 2) / 3

    /** The longest `data` field: the largest document a restore reads, plus the tag. */
    val MAX_DATA_CHARS = encodedLength(MAX_BACKUP_BYTES + TAG_BYTES)

    private val random = SecureRandom()
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    fun isEnvelope(content: JSONObject) = content.opt("version") == VERSION

    fun newSalt() = ByteArray(SALT_BYTES).also(random::nextBytes)

    private fun aad(salt: String, nonce: String) = "nekobox-backup|$VERSION|$KDF|$N|$R|$P|$salt|$CIPHER|$nonce".toByteArray(Charsets.UTF_8)

    /** Encrypts [document] under [key], which scrypt derived from [salt], with a fresh nonce. */
    fun encrypt(document: JSONObject, key: ByteArray, salt: ByteArray): JSONObject {
        require(key.size == 32 && salt.size == SALT_BYTES)
        val plain = document.toString().toByteArray(Charsets.UTF_8)
        if (plain.size > MAX_BACKUP_BYTES) throw BackupTooLargeException(plain.size.toLong())
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val saltText = encoder.encodeToString(salt)
        val nonceText = encoder.encodeToString(nonce)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
        cipher.updateAAD(aad(saltText, nonceText))
        return JSONObject()
            .put("version", VERSION)
            .put("kdf", JSONObject().put("name", KDF).put("n", N).put("r", R).put("p", P).put("salt", saltText))
            .put("cipher", JSONObject().put("name", CIPHER).put("nonce", nonceText))
            .put("data", encoder.encodeToString(cipher.doFinal(plain)))
    }

    /** The salt of a checked envelope: what the key has to be derived from. */
    fun salt(envelope: JSONObject): ByteArray = Header(envelope).salt

    /**
     * Checks every field of [envelope] (keys, the one KDF and cipher, canonical field encodings and lengths), then derives
     * the key from the salt through [deriveKey] and decrypts. Returns the inner document, an explicit version 2 or 3.
     */
    fun decrypt(envelope: JSONObject, deriveKey: (salt: ByteArray) -> ByteArray): JSONObject {
        val header = Header(envelope)
        val plain = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(deriveKey(header.salt), "AES"), GCMParameterSpec(TAG_BYTES * 8, header.nonce))
            cipher.updateAAD(aad(header.saltText, header.nonceText))
            cipher.doFinal(header.data)
        } catch (e: AEADBadTagException) {
            throw WrongBackupPasswordException(e)
        }
        // Authenticated: written by someone with the password. Still only a document this app restores.
        val document = parseBackupJson(plain)
        val version = document.opt("version")
        if (version !is Int || !BackupFormatV2.readable(version)) throw InvalidBackupEnvelopeException("inner version $version")
        return document
    }

    private class Header(envelope: JSONObject) {
        val saltText: String
        val nonceText: String
        val salt: ByteArray
        val nonce: ByteArray
        val data: ByteArray

        init {
            keys(envelope, "version", "kdf", "cipher", "data")
            if (envelope.opt("version") != VERSION) invalid("version")
            val kdf = envelope.opt("kdf") as? JSONObject ?: invalid("kdf")
            keys(kdf, "name", "n", "r", "p", "salt")
            if (kdf.opt("name") != KDF || kdf.opt("n") != N || kdf.opt("r") != R || kdf.opt("p") != P) invalid("kdf parameters")
            val cipher = envelope.opt("cipher") as? JSONObject ?: invalid("cipher")
            keys(cipher, "name", "nonce")
            if (cipher.opt("name") != CIPHER) invalid("cipher name")
            saltText = text(kdf, "salt", encodedLength(SALT_BYTES.toLong())..encodedLength(SALT_BYTES.toLong()))
            nonceText = text(cipher, "nonce", encodedLength(NONCE_BYTES.toLong())..encodedLength(NONCE_BYTES.toLong()))
            val dataText = text(envelope, "data", encodedLength(TAG_BYTES.toLong())..MAX_DATA_CHARS)
            salt = decode(saltText)
            nonce = decode(nonceText)
            data = decode(dataText)
        }

        private fun keys(json: JSONObject, vararg expected: String) {
            if (json.length() != expected.size || expected.any { !json.has(it) }) invalid("fields")
        }

        private fun text(json: JSONObject, name: String, length: LongRange): String {
            val value = json.opt(name) as? String ?: invalid(name)
            if (value.length.toLong() !in length) invalid("$name length")
            return value
        }

        // Canonical unpadded Base64url only: one text per value, so the header bytes are the ones authenticated.
        private fun decode(text: String): ByteArray {
            val bytes = try {
                Base64.getUrlDecoder().decode(text)
            } catch (e: IllegalArgumentException) {
                invalid("encoding")
            }
            if (encoder.encodeToString(bytes) != text) invalid("encoding")
            return bytes
        }

        private fun invalid(reason: String): Nothing = throw InvalidBackupEnvelopeException(reason)
    }
}
