package xyz.nekobyte.nekobox.ui

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import xyz.nekobyte.nekobox.ktx.MAX_BACKUP_BYTES
import xyz.nekobyte.nekobox.ktx.readTextBounded
import java.io.File
import java.util.UUID

internal data class BackupSections(val profiles: Boolean, val rules: Boolean, val settings: Boolean) {
    infix fun or(other: BackupSections) = BackupSections(profiles || other.profiles, rules || other.rules, settings || other.settings)
}

/**
 * Where "Restore previous configuration" goes back to: the recovery copy [id] for the [sections] restores replaced
 * since it was taken. [finished] is false while the restore that set it, or a run of failed ones, left mixed data.
 */
internal data class RecoveryPoint(val id: String, val sections: BackupSections, val time: Long, val finished: Boolean)

/** A restore that failed after it began to write; [recoveryId] names the copy taken just before it. */
internal class RestoreFailedException(val recoveryId: String, cause: Throwable) : Exception(cause.message, cause)

/**
 * The one restore path of the Backup screen and the local API. Each restore decodes its sections, writes and reads
 * back a private copy of the current data, records the point to return to, and only then replaces anything.
 * Copies hold credentials, so only the newest few and the point's own copy stay.
 */
internal class BackupRecovery(
    context: Context,
    private val operations: BackupRestoreOperations = DatabaseBackupRestoreOperations,
    private val snapshot: suspend () -> JSONObject = { backupDocument(profiles = true, rules = true, settings = true) },
) {
    val directory = File(context.noBackupFilesDir, "api-recovery")
    private val pointFile = File(directory, "baseline")

    fun copy(id: String) = File(directory, "$id.json")

    /** The point to return to, if its copy is still there. */
    fun previous(): RecoveryPoint? = readPoint()?.takeIf { copy(it.id).isFile }

    suspend fun restore(content: JSONObject, sections: BackupSections): String = lock.withLock { restoreLocked(content, sections) }

    /** Restores the copy of [expected], the point the caller showed; refused if another restore changed it since. */
    suspend fun restorePrevious(expected: RecoveryPoint): String = lock.withLock {
        // Read before this restore takes its own copy, which becomes the newest one.
        check(previous() == expected) { "The previous configuration changed. Open it again." }
        restoreLocked(readCopy(expected.id), expected.sections)
    }

    fun readCopy(id: String) = JSONObject(copy(id).inputStream().use { it.readTextBounded(MAX_BACKUP_BYTES) })

    private suspend fun restoreLocked(content: JSONObject, selected: BackupSections): String {
        val decoded = decodeBackup(content, selected.profiles, selected.rules, selected.settings)
        // What this restore replaces: the selected sections the backup has.
        val sections = BackupSections(decoded.profiles != null, decoded.rules != null, decoded.settings != null)
        require(sections.profiles || sections.rules || sections.settings) { "Select at least one backup section" }
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create $directory" }
        val id = UUID.randomUUID().toString()
        val recovery = copy(id)
        val bytes = snapshot().toString().toByteArray(Charsets.UTF_8)
        // The copy has to be restorable, and read back intact, before anything is replaced.
        if (bytes.size > MAX_BACKUP_BYTES) throw BackupTooLargeException(bytes.size.toLong())
        try {
            recovery.outputStream().use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            check(recovery.readBytes().contentEquals(bytes)) { "The recovery copy did not read back" }
        } catch (e: Exception) {
            // A partial copy holds credentials and would count as the newest one.
            recovery.delete()
            throw e
        }
        // Their times only count up, whatever the clock does (restores run one at a time), so the order of the copies
        // is the order of the restores.
        val older = directory.listFiles().orEmpty().filter { it.isFile && it.extension == "json" && it != recovery }
        older.maxOfOrNull { it.lastModified() }?.let { last ->
            if (recovery.lastModified() <= last) check(recovery.setLastModified(last + 1000))
        }
        // A failed restore leaves a mix of old and new sections. The copy from before the first of a run of failures
        // is the last one of the data as it was: it stays the point, for every section the run touched, also after a
        // later restore finishes.
        val prior = readPoint()
        val point = if (prior != null && !prior.finished && copy(prior.id).isFile) {
            prior.copy(sections = prior.sections or sections)
        } else {
            RecoveryPoint(id, sections, System.currentTimeMillis(), finished = false)
        }
        // Restore previous has to be able to put the point's sections back: a copy they do not decode from stops here.
        val pointCopy = if (point.id == id) JSONObject(bytes.toString(Charsets.UTF_8)) else readCopy(point.id)
        runCatching { decodeBackup(pointCopy, point.sections.profiles, point.sections.rules, point.sections.settings) }
            .onFailure { throw IllegalStateException("The copy of the current data does not restore: ${it.message}", it) }
        writePoint(point)
        fun prune() = older.filter { it != copy(point.id) }.sortedByDescending { it.lastModified() }
            .drop(KEPT_COPIES - 1).forEach { it.delete() }
        try {
            decoded.commit(operations)
            writePoint(point.copy(finished = true))
        } catch (e: Exception) {
            // Also a cancellation: whatever was replaced, the caller learns which copy holds the data from before.
            prune()
            throw RestoreFailedException(id, e)
        }
        prune()
        return id
    }

    private fun readPoint(): RecoveryPoint? {
        val text = pointFile.takeIf { it.isFile }?.readText() ?: return null
        // Earlier versions kept only the id of the copy from before a run of failed restores.
        val json = runCatching { JSONObject(text) }.getOrNull()
            ?: return RecoveryPoint(text.trim(), BackupSections(profiles = true, rules = true, settings = true), copy(text.trim()).lastModified(), finished = false)
        // It is replaced whole by a rename; one that still does not read counts as none, and the next restore sets it.
        return runCatching {
            RecoveryPoint(
                json.getString("id"),
                BackupSections(json.getBoolean("profiles"), json.getBoolean("rules"), json.getBoolean("settings")),
                json.getLong("time"),
                json.getBoolean("finished"),
            )
        }.getOrNull()
    }

    private fun writePoint(point: RecoveryPoint) {
        val json = JSONObject().put("id", point.id).put("profiles", point.sections.profiles).put("rules", point.sections.rules)
            .put("settings", point.sections.settings).put("time", point.time).put("finished", point.finished)
        val temporary = File(directory, "baseline.tmp")
        temporary.outputStream().use { output ->
            output.write(json.toString().toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        check(temporary.renameTo(pointFile)) { "Cannot record the restore point" }
    }

    companion object {
        const val KEPT_COPIES = 3

        // One restore at a time across the Backup screen and the local API, which share the main process.
        private val lock = Mutex()
    }
}
