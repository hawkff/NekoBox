package xyz.nekobyte.nekobox.ui

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import xyz.nekobyte.nekobox.ktx.MAX_BACKUP_BYTES
import xyz.nekobyte.nekobox.ktx.readTextBounded
import java.io.File
import java.util.UUID

internal data class BackupSections(val profiles: Boolean, val rules: Boolean, val settings: Boolean)

/** A copy of all profiles, rules and settings, made at [time] before a restore. */
internal data class RestoreCopy(val id: String, val time: Long)

/** A restore that failed after it began to write; [recoveryId] names the copy made just before it. */
internal class RestoreFailedException(val recoveryId: String, cause: Throwable) : Exception(cause.message, cause)

/** Refused while the app restarts to finish an earlier restore. */
internal class RestartPendingException : IllegalStateException("The app is restarting to finish a restore. Try again after it restarts.")

/**
 * The one restore path of the Backup screen and the local API. A restore decodes its sections and keeps a verified
 * copy of all current data before it changes anything. Copies hold credentials, so only the newest few stay.
 */
internal class BackupRecovery(
    context: Context,
    private val operations: BackupRestoreOperations = DatabaseBackupRestoreOperations,
    private val snapshot: suspend () -> JSONObject = { backupDocument(profiles = true, rules = true, settings = true, readOnly = true) },
) {
    val directory = File(context.noBackupFilesDir, "api-recovery")

    fun copy(id: String) = File(directory, "$id.json")

    /** Newest first. */
    fun copies(): List<RestoreCopy> = copyFiles().map { RestoreCopy(it.nameWithoutExtension, it.lastModified()) }

    fun readCopy(id: String) = JSONObject(copy(id).inputStream().use { it.readTextBounded(MAX_BACKUP_BYTES) })

    /**
     * Restores the [selected] sections of [content]. They decode and a verified copy is kept before [beforeWrite] runs
     * and the first section is replaced. After a restore with [restartAfter], restores are refused until the process
     * restarts. Returns the copy's id.
     */
    suspend fun restore(
        content: JSONObject,
        selected: BackupSections,
        restartAfter: Boolean = false,
        beforeWrite: suspend () -> Unit = {},
    ): String = lock.withLock {
        if (restartPending) throw RestartPendingException()
        require(selected.profiles || selected.rules || selected.settings) { "Select at least one backup section" }
        val decoded = decodeBackup(content, selected.profiles, selected.rules, selected.settings)
        require((!selected.profiles || decoded.profiles != null) && (!selected.rules || decoded.rules != null) && (!selected.settings || decoded.settings != null)) {
            "A selected section is missing"
        }
        val id = keepCopy()
        beforeWrite()
        try {
            decoded.commit(operations)
        } catch (e: Exception) {
            // Also a cancellation: whatever was replaced, the caller learns which copy holds the data from before.
            throw RestoreFailedException(id, e)
        }
        // Set before the lock opens: a restore that started now could be cut off by the restart.
        if (restartAfter) restartPending = true
        id
    }

    /** Writes the copy under a name no listing takes, reads it back and decodes it, and only then publishes it. */
    private suspend fun keepCopy(): String {
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create $directory" }
        // Left by a restore that stopped while writing its copy, and the restore point earlier versions kept.
        directory.listFiles().orEmpty().filter { it.name.endsWith(".tmp") || it.name == "baseline" }.forEach { it.delete() }
        val bytes = snapshot().toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BACKUP_BYTES) throw BackupTooLargeException(bytes.size.toLong())
        val id = UUID.randomUUID().toString()
        val staged = File(directory, "$id.json.tmp")
        try {
            staged.outputStream().use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            val written = staged.readBytes()
            check(written.contentEquals(bytes)) { "The copy of the current data did not read back" }
            runCatching { decodeBackup(JSONObject(written.toString(Charsets.UTF_8)), profile = true, rule = true, setting = true) }
                .onFailure { throw IllegalStateException("The copy of the current data does not restore: ${it.message}", it) }
            check(staged.renameTo(copy(id))) { "Cannot keep the copy of the current data" }
        } catch (e: Exception) {
            staged.delete()
            throw e
        }
        val kept = copy(id)
        val older = copyFiles().filter { it != kept }
        // Times only count up, whatever the clock does (restores run one at a time), so the order of the copies is
        // the order of the restores.
        older.maxOfOrNull { it.lastModified() }?.let { last ->
            if (kept.lastModified() <= last) check(kept.setLastModified(last + 1000))
        }
        older.sortedByDescending { it.lastModified() }.drop(KEPT_COPIES - 1).forEach { it.delete() }
        return id
    }

    private fun copyFiles() = directory.listFiles().orEmpty().filter { it.isFile && COPY_NAME.matches(it.name) }.sortedByDescending { it.lastModified() }

    companion object {
        const val KEPT_COPIES = 3
        private val COPY_NAME = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.json")

        // One restore at a time across the Backup screen and the local API, which share the main process.
        private val lock = Mutex()

        @Volatile
        var restartPending = false
    }
}
