package xyz.nekobyte.nekobox.ui

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import libcore.Libcore
import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.MAX_ENVELOPE_BYTES
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.readBytesBounded
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The device key that unwraps the automatic backup key is gone: the password has to be entered again. */
internal class AutoBackupKeyLostException(cause: Throwable?) : IOException("The automatic backup key is gone", cause)

/** The state file could not be read or saved, as when private storage is full. Worth retrying. */
internal class AutoBackupStateException(cause: Throwable) : IOException("Cannot read or save the automatic backup state", cause) {
    override fun getLocalizedMessage(): String = app.getString(R.string.auto_backup_state_failed)
}

/** The Android Keystore did not answer this time; the key may still be there. */
internal class AutoBackupKeyUnavailableException(cause: Throwable) : IOException("The Android Keystore is unavailable", cause)

/** Where automatic backups go: a folder the user picked (Storage Access Framework), or a fake in tests. */
internal interface AutoBackupFolder {
    /** The app may still read and write [tree]. */
    fun canWrite(tree: String): Boolean

    /** Creates [name] in [tree] and returns its document; fails if the folder would give it another name. */
    fun create(tree: String, name: String): String
    fun write(document: String, bytes: ByteArray)
    fun read(document: String, limit: Long): ByteArray

    /** The files in [tree] now, by name: their documents. A name the folder holds twice is left out. */
    fun list(tree: String): Map<String, String>
    fun delete(document: String)
}

/**
 * Wraps the key automatic backups are encrypted with: by a non-exportable Android Keystore key, or a fake in tests. Each
 * key epoch has its own [alias], so the old device key stays until the new epoch is saved.
 */
internal interface AutoBackupKeyWrap {
    /** A new device key under [alias], then [key] encrypted under it with [aad]: its IV and ciphertext with tag. */
    fun wrap(alias: String, key: ByteArray, aad: ByteArray): Pair<ByteArray, ByteArray>

    /** Throws [AutoBackupKeyLostException] or [AutoBackupKeyUnavailableException]. */
    fun unwrap(alias: String, iv: ByteArray, wrapped: ByteArray, aad: ByteArray): ByteArray
    fun delete(alias: String)
}

/** What the Backup screen shows and the worker reports. */
internal data class AutoBackupStatus(val folder: String, val keep: Int, val lastSuccess: Long?, val failure: String?, val failureTime: Long?)

internal sealed interface AutoBackupOutcome {
    object Off : AutoBackupOutcome
    object Unchanged : AutoBackupOutcome
    class Written(val document: String) : AutoBackupOutcome
    class Failed(val reason: String, val retry: Boolean) : AutoBackupOutcome
}

/**
 * Opt-in automatic backups into a folder the user picked, encrypted (version 4) with a key derived once from the backup
 * password and kept wrapped by the Android Keystore. Their state is in one private file outside the settings, so it is in
 * no backup, export or restore: folder, newest-N count, key epoch, the documents this installation created in the folder
 * (in write order), the last verified success and the last failure.
 *
 * One lock serializes runs and every change of the state, so a run never undoes a change made while it ran.
 */
internal class AutoBackups(
    private val stateFile: File,
    private val folder: AutoBackupFolder,
    private val keys: AutoBackupKeyWrap,
    private val snapshot: suspend () -> JSONObject = { backupDocument(profiles = true, rules = true, settings = true) },
    private val deriveKey: (password: String, salt: ByteArray) -> ByteArray,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val DEFAULT_KEEP = 5
        val KEEP_CHOICES = listOf(1, 3, 5, 10, 20)

        // GCM with random 96-bit nonces stays safe for 2^32 encryptions under one key; attempts count, kept or not.
        const val ENCRYPTION_LIMIT = (1L shl 32) - (1L shl 20)

        private val lock = Mutex()

        // A failure that could not be saved, by state file: shown and reported until a run saves its state again.
        private val unsavedFailures = ConcurrentHashMap<String, Pair<Long, String>>()

        /** This installation's automatic backups: state in no_backup, the picked folder, the Keystore, libcore's scrypt. */
        fun of(context: Context) = AutoBackups(
            File(context.noBackupFilesDir, "auto-backup.json"),
            SafAutoBackupFolder(context.contentResolver),
            KeystoreAutoBackupKeyWrap,
            deriveKey = { password, salt -> Libcore.backupKey(password, salt) },
        )
        private val encoder = Base64.getUrlEncoder().withoutPadding()
        private val volatileProfileFields = listOf("tx", "rx", "lifetimeTx", "lifetimeRx", "status", "ping", "error")

        /** The wrap binds the salt and the KDF: a key unwrapped for one salt is never used with another. */
        fun wrapAad(salt: String) = "nekobox-auto-backup|${BackupEnvelope.KDF}|${BackupEnvelope.N}|${BackupEnvelope.R}|${BackupEnvelope.P}|$salt".toByteArray(Charsets.UTF_8)

        /** What a backup holds, without traffic counters and test results: unchanged data writes no new file. */
        fun fingerprint(document: JSONObject): String {
            val copy = JSONObject(document.toString())
            copy.optJSONArray("profiles")?.let { profiles ->
                for (index in 0 until profiles.length()) {
                    val profile = profiles.optJSONObject(index) ?: continue
                    volatileProfileFields.forEach(profile::remove)
                }
            }
            return encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(copy.toString().toByteArray(Charsets.UTF_8)))
        }

        /** A name no other file has: time, write sequence and a random 64-bit token. Records find their files by it. */
        fun fileName(time: Long, sequence: Long, token: Long = random.nextLong()): String {
            val format = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            return "nekobox_backup_auto_${format.format(Date(time))}_${sequence}_${"%016x".format(token)}.json"
        }

        private val random = SecureRandom()
    }

    fun status(): AutoBackupStatus? {
        val unsaved = unsavedFailures[stateFile.path]
        val state = try {
            read()
        } catch (e: AutoBackupStateException) {
            Logs.w(e)
            return AutoBackupStatus("", DEFAULT_KEEP, null, unsaved?.second ?: e.readableMessageOrName(), unsaved?.first ?: clock())
        } ?: return null
        val failure = state.optJSONObject("failure")
        val last = state.optJSONObject("last")?.getLong("time")
        return if (unsaved != null) {
            AutoBackupStatus(state.getString("folder"), state.getInt("keep"), last, unsaved.second, unsaved.first)
        } else {
            AutoBackupStatus(state.getString("folder"), state.getInt("keep"), last, failure?.getString("reason"), failure?.getLong("time"))
        }
    }

    /** Turns automatic backups on: [tree] and a new key epoch from [password]. The next run writes. */
    suspend fun enable(tree: String, password: String, keep: Int = DEFAULT_KEEP) = lock.withLock {
        require(keep in KEEP_CHOICES)
        val previous = read()?.optJSONObject("epoch")?.getString("alias")
        val state = JSONObject().put("folder", tree).put("keep", keep).put("documents", JSONArray()).put("nextSequence", 1)
        commitEpoch(state, password, previous)
    }

    /** Turns them off: forgets the state and the device key. Files in the folder stay. Returns the folder it used. */
    suspend fun disable(): String? = lock.withLock {
        val state = runCatching { read() }.onFailure { Logs.w(it) }.getOrNull()
        // Still there: automatic backups stay on, with their device key.
        if (!stateFile.delete() && stateFile.exists()) throw AutoBackupStateException(IOException("Cannot delete ${stateFile.name}"))
        unsavedFailures.remove(stateFile.path)
        state?.optJSONObject("epoch")?.let { keys.delete(it.getString("alias")) }
        state?.getString("folder")
    }

    /** A new folder: files in the old one stay and are no longer pruned. The next run writes. Returns the old folder. */
    suspend fun changeFolder(tree: String): String? = lock.withLock {
        val state = read() ?: return@withLock null
        val old = state.getString("folder")
        // The same folder again keeps what this installation wrote there.
        if (old != tree) state.put("documents", JSONArray())
        write(state.put("folder", tree).put("forceWrite", true))
        old
    }

    /** A new password, or the old one again after the device key was lost: a new key epoch. Older files keep theirs. */
    suspend fun changePassword(password: String) = lock.withLock {
        val state = read() ?: return@withLock
        commitEpoch(state, password, state.getJSONObject("epoch").getString("alias"))
    }

    /** A new count takes effect at once: the next run writes a verified backup and prunes to it. */
    suspend fun setKeep(keep: Int) = lock.withLock {
        require(keep in KEEP_CHOICES)
        val state = read() ?: return@withLock
        if (state.getInt("keep") != keep) write(state.put("keep", keep).put("forceWrite", true))
    }

    /**
     * One run: snapshot, skip when nothing that counts changed since the last verified file in this folder under this key,
     * else encrypt, write, read back and compare, then prune what this installation wrote here beyond Keep, oldest first.
     * [force] writes even when nothing changed ("Back up now").
     */
    suspend fun run(force: Boolean = false): AutoBackupOutcome = lock.withLock {
        val state = try {
            read()
        } catch (e: AutoBackupStateException) {
            Logs.w(e)
            return@withLock unsaved(e.readableMessageOrName())
        } ?: return@withLock AutoBackupOutcome.Off
        val tree = state.getString("folder")
        val epoch = state.getJSONObject("epoch")
        try {
            if (!folder.canWrite(tree)) return@withLock fail(state, app.getString(R.string.auto_backup_folder_lost), retry = false)
            val salt = epoch.getString("salt")
            val key = try {
                keys.unwrap(epoch.getString("alias"), decode(epoch.getString("iv")), decode(epoch.getString("wrapped")), wrapAad(salt))
            } catch (e: AutoBackupKeyLostException) {
                Logs.w(e)
                return@withLock fail(state, app.getString(R.string.auto_backup_key_lost), retry = false)
            } catch (e: AutoBackupKeyUnavailableException) {
                Logs.w(e)
                return@withLock fail(state, app.getString(R.string.auto_backup_key_unavailable), retry = true)
            }
            try {
                if (epoch.getLong("encryptions") >= ENCRYPTION_LIMIT) return@withLock fail(state, app.getString(R.string.auto_backup_key_lost), retry = false)
                val document = snapshot()
                dropUnreadableSettings(document).takeIf { it > 0 }?.let { Logs.w("$it stored settings do not read; the automatic backup leaves them out") }
                // The file has to restore: every section through the decoders a restore runs.
                decodeBackup(document, profile = true, rule = true, setting = true)
                val fingerprint = fingerprint(document)
                val documents = state.getJSONArray("documents")
                val last = state.optJSONObject("last")
                val newest = (0 until documents.length()).map { documents.getJSONObject(it) }.maxByOrNull { it.getLong("sequence") }
                // A failure, saved or only in memory, is not cleared by skipping: the run writes and verifies again.
                val unchanged = !force && !state.optBoolean("forceWrite") && !state.has("failure") && unsavedFailures[stateFile.path] == null && last != null &&
                    last.getString("fingerprint") == fingerprint && last.getString("folder") == tree && last.getString("epoch") == epoch.getString("id") &&
                    newest != null && newest.getString("name") == last.getString("name") && newestStillThere(tree, newest)
                if (unchanged) {
                    // Cleanup a run left unfinished is tried again, under the same checks.
                    if (state.optBoolean("pruneNeeded")) prune(state, tree, newest!!.getString("name"))
                    return@withLock AutoBackupOutcome.Unchanged
                }
                // Counted before the nonce is used, so a crash cannot reuse the count.
                epoch.put("encryptions", epoch.getLong("encryptions") + 1)
                write(state)
                val bytes = BackupEnvelope.encrypt(document, key, decode(salt)).toString().toByteArray(Charsets.UTF_8)
                val sequence = state.getLong("nextSequence")
                state.put("nextSequence", sequence + 1)
                write(state)
                val name = fileName(clock(), sequence)
                val created = folder.create(tree, name)
                try {
                    folder.write(created, bytes)
                    if (!folder.read(created, MAX_ENVELOPE_BYTES).contentEquals(bytes)) throw IOException("The backup file did not read back as written")
                } catch (e: Exception) {
                    runCatching { folder.delete(created) }.onFailure { Logs.w(it) }
                    throw e
                }
                documents.put(JSONObject().put("name", name).put("uri", created).put("sequence", sequence).put("sha256", digest(bytes)))
                state.put("last", JSONObject().put("time", clock()).put("fingerprint", fingerprint).put("folder", tree).put("epoch", epoch.getString("id")).put("name", name))
                state.remove("failure")
                state.remove("forceWrite")
                write(state)
                unsavedFailures.remove(stateFile.path)
                prune(state, tree, name)
                AutoBackupOutcome.Written(created)
            } finally {
                key.fill(0)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w(e)
            fail(state, e.readableMessageOrName(), retry = e is AutoBackupStateException)
        }
    }

    /** What a record's file is now: the file with the recorded name and bytes, gone or replaced, or unknown this time. */
    private sealed interface Found {
        class Ours(val document: String) : Found
        object Gone : Found
        object Unreadable : Found
    }

    /** Finds [record] by its unique name in [listing] and checks the bytes there against the digest recorded with it. */
    private fun find(record: JSONObject, listing: Map<String, String>): Found {
        val document = listing[record.getString("name")] ?: return Found.Gone
        return try {
            if (digest(folder.read(document, MAX_ENVELOPE_BYTES)) == record.getString("sha256")) Found.Ours(document) else Found.Gone
        } catch (e: Exception) {
            Logs.w(e)
            Found.Unreadable
        }
    }

    private fun newestStillThere(tree: String, newest: JSONObject): Boolean = try {
        find(newest, folder.list(tree)) is Found.Ours
    } catch (e: Exception) {
        Logs.w(e)
        false
    }

    /**
     * Deletes the files this installation wrote into this folder beyond the newest Keep, by write order (never by clock),
     * and never [kept], the one just verified. A record finds its file by its unique name in a fresh listing (one record per
     * name, the newest), and only a file whose bytes still match the record counts or is deleted. A file that is gone or was
     * replaced is forgotten and left alone; one that cannot be read now keeps its record for a later run, neither counted
     * nor deleted.
     */
    private fun prune(state: JSONObject, tree: String, kept: String) {
        // Unfinished (no complete listing, the newest not verified, a file not read or not deleted): tried again later,
        // also by runs that find nothing changed.
        if (pruneOnce(state, tree, kept)) state.remove("pruneNeeded") else state.put("pruneNeeded", true)
        write(state)
    }

    /** One pass of [prune]: true when it finished, with nothing left to retry. */
    private fun pruneOnce(state: JSONObject, tree: String, kept: String): Boolean {
        val listing = try {
            folder.list(tree)
        } catch (e: Exception) {
            Logs.w(e)
            return false
        }
        val documents = state.getJSONArray("documents")
        val ordered = (0 until documents.length()).map { documents.getJSONObject(it) }.sortedByDescending { it.getLong("sequence") }
        // Nothing goes unless the backup just written is still there, as written, in this listing.
        val newest = ordered.firstOrNull { it.getString("name") == kept }
        if (newest == null || find(newest, listing) !is Found.Ours) {
            Logs.w("The newest automatic backup is not in the folder listing; nothing is pruned this time")
            return false
        }
        var finished = true
        val remaining = JSONArray()
        val names = HashSet<String>()
        var counted = 0
        for (record in ordered) {
            val name = record.getString("name")
            if (!names.add(name)) continue
            if (name == kept) {
                remaining.put(record)
                counted++
                continue
            }
            when (val found = find(record, listing)) {
                Found.Unreadable -> {
                    remaining.put(record)
                    finished = false
                }

                Found.Gone -> Logs.w("An automatic backup this app wrote is gone or was replaced; it is no longer counted or pruned")

                is Found.Ours -> if (counted < state.getInt("keep")) {
                    remaining.put(record)
                    counted++
                } else if (!deleteIfUnchanged(record, found.document)) {
                    remaining.put(record)
                    finished = false
                }
            }
        }
        state.put("documents", remaining)
        return finished
    }

    /** Deletes [document] if it still holds [record]'s bytes, read again right before. False keeps the record for later. */
    private fun deleteIfUnchanged(record: JSONObject, document: String): Boolean = try {
        if (digest(folder.read(document, MAX_ENVELOPE_BYTES)) == record.getString("sha256")) {
            // shortcut: SAF has no conditional delete; a third party replacing a uniquely named file between the digest read and delete is accepted.
            folder.delete(document)
        } else {
            Logs.w("An automatic backup this app wrote was replaced; it is left alone")
        }
        true
    } catch (e: Exception) {
        Logs.w(e)
        false
    }

    private fun digest(bytes: ByteArray) = encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))

    /** Records the failure; when even that cannot be saved, it is kept in memory, reported, and the run retried. */
    private fun fail(state: JSONObject, reason: String, retry: Boolean): AutoBackupOutcome = try {
        write(state.put("failure", JSONObject().put("time", clock()).put("reason", reason)))
        AutoBackupOutcome.Failed(reason, retry)
    } catch (e: AutoBackupStateException) {
        Logs.w(e)
        unsaved(reason)
    }

    private fun unsaved(reason: String): AutoBackupOutcome {
        unsavedFailures[stateFile.path] = clock() to reason
        return AutoBackupOutcome.Failed(reason, retry = true)
    }

    /** Saves [state] with a new key epoch, then retires the [previous] device key; a failed save retires the new one. */
    private fun commitEpoch(state: JSONObject, password: String, previous: String?) {
        newEpoch(state, password)
        try {
            write(state)
        } catch (e: Exception) {
            keys.delete(state.getJSONObject("epoch").getString("alias"))
            throw e
        }
        previous?.let(keys::delete)
    }

    private fun newEpoch(state: JSONObject, password: String): JSONObject {
        val salt = BackupEnvelope.newSalt()
        val saltText = encoder.encodeToString(salt)
        val key = deriveKey(password, salt)
        val id = UUID.randomUUID().toString()
        val alias = "auto_backup_wrap_$id"
        try {
            val (iv, wrapped) = keys.wrap(alias, key, wrapAad(saltText))
            val epoch = JSONObject().put("id", id).put("alias", alias).put("salt", saltText)
                .put("iv", encoder.encodeToString(iv)).put("wrapped", encoder.encodeToString(wrapped)).put("encryptions", 0L)
            return state.put("epoch", epoch).put("forceWrite", true)
        } finally {
            key.fill(0)
        }
    }

    private fun decode(text: String): ByteArray = Base64.getUrlDecoder().decode(text)

    private fun read(): JSONObject? = try {
        stateFile.takeIf { it.isFile }?.let { JSONObject(it.readText()) }
    } catch (e: Exception) {
        throw AutoBackupStateException(e)
    }

    private fun write(state: JSONObject) {
        try {
            val staged = File(stateFile.path + ".tmp")
            staged.outputStream().use { output ->
                output.write(state.toString().toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            if (!staged.renameTo(stateFile)) throw IOException("Cannot rename ${staged.name}")
        } catch (e: Exception) {
            throw AutoBackupStateException(e)
        }
    }

    private fun Throwable.readableMessageOrName() = localizedMessage?.takeIf { it.isNotBlank() } ?: javaClass.simpleName
}

/** The folder the user picked through the Storage Access Framework, held by a persisted read and write grant. */
internal class SafAutoBackupFolder(private val resolver: ContentResolver) : AutoBackupFolder {
    override fun canWrite(tree: String) = resolver.persistedUriPermissions.any { it.uri.toString() == tree && it.isReadPermission && it.isWritePermission }

    override fun create(tree: String, name: String): String {
        val treeUri = tree.toUri()
        val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        val created = DocumentsContract.createDocument(resolver, parent, "application/json", name) ?: throw IOException(app.getString(R.string.auto_backup_folder_lost))
        // A provider that finds the name taken picks another (" (1)"): that file is not one this run can account for.
        if (displayName(created) != name) {
            runCatching { DocumentsContract.deleteDocument(resolver, created) }
            throw IOException("A file named $name already exists in the backup folder")
        }
        return created.toString()
    }

    override fun write(document: String, bytes: ByteArray) {
        (resolver.openOutputStream(document.toUri(), "wt") ?: throw IOException("Cannot write $document")).use { it.write(bytes) }
    }

    override fun read(document: String, limit: Long): ByteArray = (resolver.openInputStream(document.toUri()) ?: throw IOException("Cannot read $document")).use { it.readBytesBounded(limit) }

    override fun list(tree: String): Map<String, String> {
        val treeUri = tree.toUri()
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        return (resolver.query(children, LISTING_COLUMNS, null, null, null) ?: throw IOException("Cannot list the backup folder")).use { folderFiles(it, treeUri) }
    }

    companion object {
        val LISTING_COLUMNS = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)

        /**
         * The files of a [LISTING_COLUMNS] cursor over [treeUri]'s children, by name. A provider still loading the folder
         * gives only part of it: that is refused, so no file missing from it counts as gone.
         */
        fun folderFiles(cursor: Cursor, treeUri: Uri): Map<String, String> {
            if (cursor.extras?.getBoolean(DocumentsContract.EXTRA_LOADING) == true) throw IOException("The backup folder is still loading")
            val files = HashMap<String, String>()
            val repeated = HashSet<String>()
            while (cursor.moveToNext()) {
                val name = cursor.getString(1) ?: continue
                if (cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) continue
                if (files.put(name, DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(0)).toString()) != null) repeated += name
            }
            return files - repeated
        }
    }

    override fun delete(document: String) {
        if (!DocumentsContract.deleteDocument(resolver, document.toUri())) throw IOException("Cannot delete $document")
    }

    private fun displayName(document: Uri): String? = resolver.query(document, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}

/** A non-exportable AES key in the Android Keystore; usable without the screen unlocked, so backups run in the background. */
internal object KeystoreAutoBackupKeyWrap : AutoBackupKeyWrap {
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    override fun wrap(alias: String, key: ByteArray, aad: ByteArray): Pair<ByteArray, ByteArray> {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, generator.generateKey())
        cipher.updateAAD(aad)
        val wrapped = cipher.doFinal(key)
        return cipher.iv to wrapped
    }

    override fun unwrap(alias: String, iv: ByteArray, wrapped: ByteArray, aad: ByteArray): ByteArray {
        val secret = try {
            keyStore().getKey(alias, null) as? SecretKey ?: throw AutoBackupKeyLostException(null)
        } catch (e: UnrecoverableKeyException) {
            throw AutoBackupKeyLostException(e)
        } catch (e: AutoBackupKeyLostException) {
            throw e
        } catch (e: Exception) {
            throw AutoBackupKeyUnavailableException(e)
        }
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            cipher.doFinal(wrapped)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw AutoBackupKeyLostException(e)
        } catch (e: AEADBadTagException) {
            throw AutoBackupKeyLostException(e)
        } catch (e: Exception) {
            throw AutoBackupKeyUnavailableException(e)
        }
    }

    override fun delete(alias: String) {
        runCatching { keyStore().deleteEntry(alias) }.onFailure { Logs.w(it) }
    }
}
