package xyz.nekobyte.nekobox.ui

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.ktx.ImportTooLargeException
import xyz.nekobyte.nekobox.ktx.MAX_BACKUP_BYTES
import xyz.nekobyte.nekobox.ktx.MAX_ENVELOPE_BYTES
import java.io.IOException
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BackupEnvelopeTest {

    private var kdfCalls = 0

    // Stands in for libcore's scrypt: a key that depends on the password and the salt.
    private fun kdf(password: String) = { salt: ByteArray ->
        kdfCalls++
        MessageDigest.getInstance("SHA-256").digest(password.toByteArray() + salt)
    }

    private fun seal(document: JSONObject, password: String = "correct horse"): JSONObject {
        val salt = BackupEnvelope.newSalt()
        val key = kdf(password)(salt)
        kdfCalls = 0
        return BackupEnvelope.encrypt(document, key, salt)
    }

    private fun document(version: Int = BackupFormatV2.VERSION) = JSONObject().put("version", version)
        .put("rules", JSONArray()).put("settings", JSONArray().put(JSONObject().put("key", "k").put("value", "dg")))

    private fun reparse(envelope: JSONObject) = JSONObject(envelope.toString())

    @Test
    fun aDocumentComesBackWithThePasswordAndEachExportHasItsOwnSaltAndNonce() {
        for (version in listOf(BackupFormatV2.VERSION, BackupFormatV2.TAILCAT_VERSION, BackupFormatV2.POLICY_VERSION, BackupFormatV2.ENGINE_VERSION)) {
            val first = seal(document(version))
            val second = seal(document(version))
            assertEquals(document(version).toString(), BackupEnvelope.decrypt(reparse(first), kdf("correct horse")).toString())
            assertEquals(1, kdfCalls)
            assertNotEquals(first.getJSONObject("kdf").getString("salt"), second.getJSONObject("kdf").getString("salt"))
            assertNotEquals(first.getJSONObject("cipher").getString("nonce"), second.getJSONObject("cipher").getString("nonce"))
            assertEquals(4, first.getInt("version"))
        }
    }

    @Test
    fun aWrongPasswordOrAnyChangedByteGivesTheOneError() {
        val envelope = seal(document())
        assertThrows(WrongBackupPasswordException::class.java) { BackupEnvelope.decrypt(reparse(envelope), kdf("wrong")) }
        fun flipped(text: String, at: Int): String {
            // Another character of the alphabet at the same place keeps the field canonical where its bits all count.
            val chars = text.toCharArray()
            chars[at] = if (chars[at] == 'A') 'B' else 'A'
            return String(chars)
        }
        val data = envelope.getString("data")
        val changed = listOf(
            reparse(envelope).put("data", flipped(data, 0)),
            reparse(envelope).put("data", flipped(data, data.length / 2)),
            reparse(envelope).also { it.getJSONObject("cipher").put("nonce", flipped(it.getJSONObject("cipher").getString("nonce"), 0)) },
            reparse(envelope).also { it.getJSONObject("kdf").put("salt", flipped(it.getJSONObject("kdf").getString("salt"), 0)) },
        )
        for (each in changed) {
            assertThrows(WrongBackupPasswordException::class.java) { BackupEnvelope.decrypt(each, kdf("correct horse")) }
        }
    }

    @Test
    fun anyOtherHeaderIsRefusedBeforeTheKeyIsDerived() {
        val envelope = seal(document())
        val salt = envelope.getJSONObject("kdf").getString("salt")
        val nonce = envelope.getJSONObject("cipher").getString("nonce")
        val data = envelope.getString("data")
        val refused = listOf<(JSONObject) -> Unit>(
            { it.put("version", "4") },
            { it.put("version", 4.0) },
            { it.put("extra", true) },
            { it.remove("cipher") },
            { it.put("data", JSONObject.NULL) },
            { it.getJSONObject("kdf").put("name", "argon2id") },
            { it.getJSONObject("kdf").put("n", 65536) },
            { it.getJSONObject("kdf").put("n", 16384) },
            { it.getJSONObject("kdf").put("r", 16) },
            { it.getJSONObject("kdf").put("p", 2) },
            { it.getJSONObject("kdf").put("p", "1") },
            { it.getJSONObject("kdf").put("memory", 1) },
            { it.getJSONObject("cipher").put("name", "AES-128-GCM") },
            { it.getJSONObject("kdf").put("salt", salt.dropLast(1)) },
            { it.getJSONObject("kdf").put("salt", salt + "A") },
            { it.getJSONObject("kdf").put("salt", "$salt=") },
            { it.getJSONObject("cipher").put("nonce", nonce.dropLast(1)) },
            // Standard Base64 characters, and a last character whose unused bits are set: not canonical.
            { it.getJSONObject("cipher").put("nonce", "+" + nonce.drop(1)) },
            { it.getJSONObject("kdf").put("salt", salt.dropLast(1) + (if (salt.last() == 'B') 'C' else 'B')) },
            { it.put("data", data.take(21)) },
            { it.put("data", "A".repeat(BackupEnvelope.MAX_DATA_CHARS.toInt() + 1)) },
        )
        for ((index, change) in refused.withIndex()) {
            val changed = reparse(envelope).also(change)
            kdfCalls = 0
            assertThrows("case $index", InvalidBackupEnvelopeException::class.java) { BackupEnvelope.decrypt(changed, kdf("correct horse")) }
            assertEquals("case $index", 0, kdfCalls)
        }
    }

    @Test
    fun theInnerDocumentNeedsASupportedExplicitVersion() {
        for (inner in listOf(JSONObject().put("rules", JSONArray()), document(1), document(4), document(7), JSONObject().put("version", "2"))) {
            assertThrows(inner.toString(), InvalidBackupEnvelopeException::class.java) { BackupEnvelope.decrypt(reparse(seal(inner)), kdf("correct horse")) }
        }
    }

    @Test
    fun readersOfVersionsOneToThreeRefuseAnEnvelope() {
        val envelope = reparse(seal(document()))
        assertThrows(IllegalStateException::class.java) { restorableVersion(envelope) }
        assertThrows(IllegalStateException::class.java) { previewBackup(envelope) }
    }

    @Test
    fun aDocumentAtTheRestoreLimitFitsItsFileAndComesBack() {
        val prefix = """{"version":2,"rules":[],"pad":""""
        val padded = prefix + "x".repeat(MAX_BACKUP_BYTES.toInt() - prefix.length - 2) + "\"}"
        assertEquals(MAX_BACKUP_BYTES.toInt(), padded.toByteArray().size)
        val atLimit = JSONObject(padded)
        val file = seal(atLimit).toString().toByteArray()
        assertTrue("${file.size}", file.size <= MAX_ENVELOPE_BYTES)
        val read = decodeBackupArchive(file.inputStream(), "nekobox_backup_20261204_101010.json")
        assertEquals(MAX_BACKUP_BYTES.toInt(), BackupEnvelope.decrypt(read, kdf("correct horse")).toString().toByteArray().size)
        assertThrows(BackupTooLargeException::class.java) { seal(JSONObject(padded.dropLast(2) + "x\"}")) }
    }

    @Test
    fun aPlainFileOverTheRestoreLimitIsRefusedThoughAnEnvelopeMayBeLarger() {
        val prefix = """{"version":2,"pad":""""
        val plain = prefix + "x".repeat(MAX_BACKUP_BYTES.toInt() - prefix.length) + "\"}"
        assertThrows(ImportTooLargeException::class.java) { decodeBackupArchive(plain.byteInputStream(), "nekobox_backup.json") }
    }

    @Test
    fun backupJsonIsOneObjectWithoutRepeatedKeysOrDeepNesting() {
        assertEquals(2, parseBackupJson("""{"version":2,"rules":[{"a":1},{"a":2}]}""".toByteArray()).getInt("version"))
        for (bad in listOf(
            """{"version":2,"version":4}""",
            """{"kdf":{"n":1,"n":2}}""",
            """{"rules":[{"a":1,"a":1}]}""",
            """[{"version":2}]""",
            """{"version":2} {"version":4}""",
            """{"version":2,}""",
            "{\"a\":" + "[".repeat(32) + "]".repeat(32) + "}",
        )) {
            assertThrows(bad.take(40), IOException::class.java) { parseBackupJson(bad.toByteArray()) }
        }
        // 32 levels, the object included, still read.
        parseBackupJson(("{\"a\":" + "[".repeat(31) + "]".repeat(31) + "}").toByteArray())
    }

    @Test
    fun aNewPasswordNeedsEightCharactersTypedTheSameTwice() {
        assertEquals(xyz.nekobyte.nekobox.R.string.backup_password_too_short, newBackupPasswordProblem("1234567", "1234567"))
        assertEquals(xyz.nekobyte.nekobox.R.string.backup_password_mismatch, newBackupPasswordProblem("12345678", "12345679"))
        assertEquals(null, newBackupPasswordProblem("пароль-ключ", "пароль-ключ"))
    }
}
