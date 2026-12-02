package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.text.format.Formatter
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.api.ApiRuntime
import xyz.nekobyte.nekobox.api.AppApi
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.MAX_BACKUP_BYTES
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.readTextBounded
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.UUID

internal data class BackupSections(val profiles: Boolean, val rules: Boolean, val settings: Boolean)

/** A copy of all profiles, rules and settings, made at [time] before a restore. */
internal data class RestoreCopy(val id: String, val time: Long)

/** A restore that failed after it began to write; [recoveryId] names the copy made just before it. */
internal class RestoreFailedException(val recoveryId: String, cause: Throwable) : Exception(cause.message, cause)

/**
 * The size of a copy after the restore of [decoded], wherever it stops: the [current] copy of [currentBytes] with each
 * commit step at its larger size, before or after. Profiles and groups are one step.
 */
internal fun projectedCopyBytes(current: JSONObject, currentBytes: Int, decoded: DecodedBackup): Long {
    fun size(array: JSONArray?) = array?.toString()?.toByteArray(Charsets.UTF_8)?.size?.toLong() ?: 0L
    fun step(sections: Map<String, JSONArray>, generated: Long = 0L) = maxOf(0L, sections.values.sumOf { size(it) } + generated - sections.keys.sumOf { size(current.optJSONArray(it)) })
    return currentBytes + listOfNotNull(
        decoded.profiles?.let { profiles ->
            // replaceProfiles gives a restored Tailscale row it does not keep a new marker, a 36-character UUID.
            val markers = profiles.filter { it.type == ProxyEntity.TYPE_TAILSCALE }.sumOf { maxOf(0, 36 - (JSONObject.quote(it.uuid).length - 2)).toLong() }
            step(mapOf("profiles" to BackupFormatV2.encodeProfiles(profiles), "groups" to BackupFormatV2.encodeGroups(decoded.groups!!)), markers)
        },
        decoded.rules?.let { step(mapOf("rules" to BackupFormatV2.encodeRules(it))) },
        decoded.settings?.let { step(mapOf("settings" to BackupFormatV2.encodeSettings(it))) },
    ).sum()
}

/**
 * Refused before any change: the [current] data, or what a restore could leave, is [size] bytes, over the [limit] of
 * the copy made before a restore.
 */
internal class RestoreTooLargeException(private val size: Long, private val limit: Long, private val current: Boolean = false) : IOException(if (current) "The current data takes $size bytes, over the $limit bytes a copy made before a restore can hold" else "After this restore the data could take $size bytes, over the $limit bytes a copy made before a restore can hold") {
    override fun getLocalizedMessage(): String = app.getString(if (current) R.string.restore_copy_too_large else R.string.restore_too_large, Formatter.formatFileSize(app, size), Formatter.formatFileSize(app, limit))
}

/** Refused before any change while a local API job still changes the configuration. */
internal class ApiJobRunningException : IllegalStateException("A local API operation is still changing the configuration. Wait for it to finish and retry the restore.") {
    override fun getLocalizedMessage(): String = app.getString(R.string.restore_api_job_running)
}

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
    private val copyLimit: Long = COPY_LIMIT,
) {
    val directory = File(context.noBackupFilesDir, "api-recovery")

    fun copy(id: String) = File(directory, "$id.json")

    /** Newest first. */
    fun copies(): List<RestoreCopy> = copyFiles().map { RestoreCopy(it.nameWithoutExtension, it.lastModified()) }

    fun readCopy(id: String) = JSONObject(copy(id).inputStream().use { it.readTextBounded(copyLimit) })

    /**
     * A restore from the Backup screen: it holds the local API's command gate from its copy through its commit, so an
     * API write cannot land in between and be erased by the replacement; API commands meanwhile are answered busy.
     * An API job admitted earlier that is still changing the configuration (a subscription refresh) refuses it before
     * the copy is taken. The API's own restore already runs under that gate, and is refused while any API job runs.
     */
    suspend fun restoreFromScreen(
        content: JSONObject,
        selected: BackupSections,
        confirmStopped: suspend () -> Unit,
        beforeWrite: suspend () -> Unit,
    ): String = AppApi.commandGate.withLock {
        if (ApiRuntime.configurationJobRunning) throw ApiJobRunningException()
        restore(content, selected, restartAfter = true, confirmStopped, beforeWrite)
    }

    /**
     * Restores the [selected] sections of [content], in this order:
     * 1. the sections decode; a copy of all current data is written under a staging name, read back and decoded. The
     *    copy, and every state the restore can leave, must stay 1 MiB under the private-copy limit ([COPY_LIMIT],
     *    above the 16 MiB of imported backups, so a copy made before a restore can always be restored again);
     * 2. [beforeWrite] runs (the screen stops the VPN and waits for it, the API checks it is stopped), and a profile
     *    restore takes what it needs held after [confirmStopped] (the Tailscale node lease, until the end);
     * 3. the copy is published, or the identical newest one reused;
     * 4. the sections are replaced; only then is the oldest copy pruned, so a refused or failed restore keeps them all.
     * After a restore with [restartAfter], restores are refused until the process restarts. Returns the copy's id.
     */
    suspend fun restore(
        content: JSONObject,
        selected: BackupSections,
        restartAfter: Boolean = false,
        confirmStopped: suspend () -> Unit = serviceNotRunning,
        beforeWrite: suspend () -> Unit = {},
    ): String = lock.withLock {
        if (restartPending) throw RestartPendingException()
        require(selected.profiles || selected.rules || selected.settings) { "Select at least one backup section" }
        val decoded = decodeBackup(content, selected.profiles, selected.rules, selected.settings)
        require((!selected.profiles || decoded.profiles != null) && (!selected.rules || decoded.rules != null) && (!selected.settings || decoded.settings != null)) {
            "A selected section is missing"
        }
        val candidate = prepareCopy(decoded)
        val prepared = try {
            beforeWrite()
            decoded.profiles?.let { operations.prepareProfiles(it, confirmStopped) }
        } catch (e: Throwable) {
            candidate.discard()
            throw e
        }
        val id = try {
            candidate.publish()
        } catch (e: Throwable) {
            prepared?.closeAfter(e)
            throw e
        }
        try {
            decoded.commit(operations, prepared)
        } catch (e: Exception) {
            prepared?.closeAfter(e)
            // Also a cancellation: whatever was replaced, the caller learns which copy holds the data from before.
            throw RestoreFailedException(id, e)
        }
        // Committed: nothing after this may report the restore as unwritten. Set before the lock opens: a restore that
        // started now could be cut off by the restart.
        if (restartAfter) restartPending = true
        // Only a restore that replaced its sections pushes the oldest copy out; a refused one leaves one copy more.
        candidate.pruneOlder()
        try {
            prepared?.close()
        } catch (e: Exception) {
            Logs.w("The restore was written; releasing its Tailscale node lease failed", e)
        }
        id
    }

    private fun Closeable.closeAfter(failure: Throwable) {
        try {
            close()
        } catch (e: Throwable) {
            failure.addSuppressed(e)
        }
    }

    /** A verified copy [id] that nothing lists yet: [staged] under a name no listing takes, or the newest copy itself. */
    private inner class Candidate(val id: String, private val staged: File?) {
        fun discard() {
            staged?.delete()
        }

        fun publish(): String {
            if (staged == null) return id
            val kept = copy(id)
            if (!staged.renameTo(kept)) {
                staged.delete()
                error("Cannot keep the copy of the current data")
            }
            // Times only count up, whatever the clock does (restores run one at a time), so the order of the copies is
            // the order of the restores.
            copyFiles().filter { it != kept }.maxOfOrNull { it.lastModified() }?.let { last ->
                if (kept.lastModified() <= last) check(kept.setLastModified(last + 1000))
            }
            return id
        }

        // Also when this copy was reused: a refused restore before it may have left one copy more.
        fun pruneOlder() = copyFiles().drop(KEPT_COPIES).forEach { it.delete() }
    }

    private suspend fun prepareCopy(decoded: DecodedBackup): Candidate {
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create $directory" }
        // Left by a restore that stopped while writing its copy, and the restore point earlier versions kept.
        directory.listFiles().orEmpty().filter { it.name.endsWith(".tmp") || it.name == "baseline" }.forEach { it.delete() }
        val current = snapshot()
        val bytes = current.toString().toByteArray(Charsets.UTF_8)
        val limit = copyLimit - COPY_HEADROOM
        if (bytes.size > limit) throw RestoreTooLargeException(bytes.size.toLong(), limit, current = true)
        // Whichever section the restore stops at, the data it leaves has to fit a copy, or no copy could restore it.
        val projected = projectedCopyBytes(current, bytes.size, decoded)
        if (projected > limit) throw RestoreTooLargeException(projected, limit)
        runCatching { decodeBackup(JSONObject(bytes.toString(Charsets.UTF_8)), profile = true, rule = true, setting = true) }
            .onFailure { throw IllegalStateException("The copy of the current data does not restore: ${it.message}", it) }
        // A retry of a restore that failed without a change makes no new copy, so it cannot push an older one out.
        copyFiles().firstOrNull()?.takeIf { it.length() == bytes.size.toLong() && it.readBytes().contentEquals(bytes) }?.let { return Candidate(it.nameWithoutExtension, null) }
        val id = UUID.randomUUID().toString()
        val staged = File(directory, "$id.json.tmp")
        try {
            staged.outputStream().use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            check(staged.readBytes().contentEquals(bytes)) { "The copy of the current data did not read back" }
        } catch (e: Exception) {
            staged.delete()
            throw e
        }
        return Candidate(id, staged)
    }

    private fun copyFiles() = directory.listFiles().orEmpty().filter { it.isFile && COPY_NAME.matches(it.name) }.sortedByDescending { it.lastModified() }

    companion object {
        const val KEPT_COPIES = 3

        /**
         * What the app's own copies may take: far above the [MAX_BACKUP_BYTES] of imported backups, so a copy of data
         * that came within that bound, or grew past it through earlier restores, restores again.
         */
        const val COPY_LIMIT = 48L * 1024 * 1024

        // Kept free below the copy limit: values Room rewrites (dirty flags, generated markers) and the traffic
        // counters the stop flushes can make the next copy a little larger than the projection.
        const val COPY_HEADROOM = 1L * 1024 * 1024
        private val COPY_NAME = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.json")

        // One restore at a time across the Backup screen and the local API, which share the main process.
        private val lock = Mutex()

        @Volatile
        var restartPending = false
    }
}
