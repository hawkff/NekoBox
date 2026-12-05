package xyz.nekobyte.nekobox.fmt.tailscale

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.SingBoxOptions
import xyz.nekobyte.nekobox.bg.proto.ProcessLease
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.TailscaleTarget
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

// Per-profile node identity. Relative to the core working directory (no_backup),
// keyed by profile id so renames keep the node and "reset identity" can delete it.
fun tailscaleStateDirectory(profileId: Long) = "tailscale/$profileId"

// The core runs with no_backup as its working directory (libcore InitCore).
fun tailscaleStateFile(profileId: Long) = File(NekoBox.application.noBackupFilesDir, tailscaleStateDirectory(profileId))

internal fun acquireTailscaleState(ids: Collection<Long>): Closeable {
    val lease = ProcessLease.acquire(File(NekoBox.application.noBackupFilesDir, "tailscale-locks"), ids.map { "$it" }) {
        "Tailscale node $it is in use. Stop the service or close the active probe and retry."
    }
    try {
        ids.distinct().forEach { recoverTailscaleRestore(it) }
        return lease
    } catch (e: Throwable) {
        lease.close()
        throw e
    }
}

internal fun tailscaleRestoreDirectory(profileId: Long) = File(NekoBox.application.noBackupFilesDir, "tailscale-restore/$profileId")

internal fun tailscaleStateIds(): Set<Long> = listOf("tailscale", "tailscale-restore").flatMap { name ->
    File(NekoBox.application.noBackupFilesDir, name).listFiles().orEmpty().mapNotNull { it.name.toLongOrNull() }
}.toSet()

// Called only under the node lease. Metadata is complete before the atomic directory rename;
// recovery uses Room's committed marker, not a separate transaction-completion flag.
internal fun stageTailscaleRestore(profileId: Long, originalMarker: String?, replacementMarker: String?) {
    check(originalMarker != replacementMarker) { "Tailscale restore requires distinct provenance" }
    val state = tailscaleStateFile(profileId)
    if (!state.exists()) return
    val staging = tailscaleRestoreDirectory(profileId)
    staging.parentFile!!.mkdirs()
    check(staging.mkdir()) { "Cannot stage Tailscale identity at $staging" }
    val metadata = JSONObject().apply {
        put("version", 1)
        put("originalMarker", originalMarker ?: JSONObject.NULL)
        put("replacementMarker", replacementMarker ?: JSONObject.NULL)
    }
    FileOutputStream(File(staging, "metadata.json")).use {
        it.write(metadata.toString().toByteArray(Charsets.UTF_8))
        it.fd.sync()
    }
    check(state.renameTo(File(staging, "state"))) { "Cannot stage Tailscale identity at $staging" }
}

// Never overwrite an unexpected active directory, or discard state whose provenance is unclear.
// A failed rollback rename leaves both the metadata and original bytes available for retry.
internal fun recoverTailscaleRestore(profileId: Long) {
    val staging = tailscaleRestoreDirectory(profileId)
    val failure = "Tailscale identity recovery required at $staging; preserved state must not be removed."
    fun mode(file: File): Int? = try {
        Os.lstat(file.path).st_mode
    } catch (e: ErrnoException) {
        if (e.errno != OsConstants.ENOENT) throw IllegalStateException(failure, e)
        null
    }
    // lstat rejects links, including dangling ones, before listing or reading their targets.
    check(OsConstants.S_ISDIR(mode(staging.parentFile!!) ?: return)) { failure }
    check(OsConstants.S_ISDIR(mode(staging) ?: return)) { failure }
    val entries = staging.listFiles() ?: error(failure)
    for (entry in entries) {
        val entryMode = mode(entry) ?: error(failure)
        check(
            when (entry.name) {
                "metadata.json" -> OsConstants.S_ISREG(entryMode)
                "state" -> OsConstants.S_ISDIR(entryMode)
                else -> false
            },
        ) { failure }
    }
    if (entries.none { it.name == "state" }) {
        // Creation or final cleanup can be interrupted without any retired credentials left.
        // These are bookkeeping-only files; neither their contents nor the DB marker matter.
        entries.forEach { check(it.delete()) { failure } }
        check(staging.delete()) { failure }
        return
    }
    val metadata = try {
        JSONObject(File(staging, "metadata.json").readText())
    } catch (e: Exception) {
        throw IllegalStateException(failure, e)
    }
    check(metadata.opt("version") == 1) { failure }
    fun marker(key: String): String? {
        val value = metadata.opt(key)
        check(value is String || value === JSONObject.NULL) { failure }
        return value as? String
    }
    val original = marker("originalMarker")
    val replacement = marker("replacementMarker")
    check(original != replacement) { failure }
    val current = ProfileDatabase.proxyDao.getById(profileId)?.takeIf { it.type == ProxyEntity.TYPE_TAILSCALE }?.uuid
    val state = tailscaleStateFile(profileId)
    val retired = File(staging, "state")
    check(!state.exists() || !retired.exists()) { failure }
    when {
        current == replacement -> {
            // A committed foreign profile must never see the retired node's credentials.
            check(!state.exists()) { failure }
            check(retired.deleteRecursively()) { failure }
        }

        current == original -> {
            if (retired.exists()) {
                state.parentFile!!.mkdirs()
                check(retired.renameTo(state)) { failure }
            } else {
                check(state.exists()) { failure }
            }
        }

        else -> error(failure)
    }
    check(staging.deleteRecursively()) { failure }
}

internal fun retainsTailscaleIdentity(previous: ProxyEntity?, restored: ProxyEntity): Boolean = previous?.type == ProxyEntity.TYPE_TAILSCALE && restored.type == ProxyEntity.TYPE_TAILSCALE &&
    previous.uuid.isNotBlank() && previous.uuid == restored.uuid && previous.requireBean() == restored.requireBean()

/**
 * All profiles for a backup, legacy Tailscale rows given their markers first; adding provenance to a legacy local node
 * does not change or remove its credentials. [alsoRead] runs in the same transaction.
 */
internal fun profilesForBackup(alsoRead: () -> Unit = {}): List<ProxyEntity> {
    val legacyIds = ProfileDatabase.proxyDao.getAll()
        .filter { it.type == ProxyEntity.TYPE_TAILSCALE && it.uuid.isBlank() }.map { it.id }.toSet()
    var profiles = emptyList<ProxyEntity>()
    // Acquire before entering Room, and retain ownership until the markers commit.
    val lease = if (legacyIds.isEmpty()) null else acquireTailscaleState(legacyIds)
    lease.use {
        ProfileDatabase.instance.runInTransaction {
            profiles = ProfileDatabase.proxyDao.getAll()
            val legacy = profiles.filter { it.type == ProxyEntity.TYPE_TAILSCALE && it.uuid.isBlank() }
            check(legacy.all { it.id in legacyIds }) { "Tailscale profiles changed. Retry the backup." }
            legacy.forEach {
                it.uuid = UUID.randomUUID().toString()
                check(ProfileDatabase.proxyDao.setTailscaleMarker(it.id, it.uuid) == 1) { "Tailscale profile changed. Retry the backup." }
            }
            alsoRead()
        }
    }
    return profiles
}

/**
 * Gives the node [profileId] a new identity and returns its new marker. With [expected] (an editor's node as it loaded
 * it), only while the row under the id is still that node, checked in the transaction ("tailscale:conflict" otherwise).
 */
internal fun resetTailscaleIdentity(profileId: Long, expected: TailscaleTarget? = null): String {
    check(!DataStore.serviceState.ownsTailscaleState) { "Stop the service before resetting the Tailscale identity." }
    return acquireTailscaleState(listOf(profileId)).use {
        val marker = UUID.randomUUID().toString()
        try {
            ProfileDatabase.instance.runInTransaction {
                val current = ProfileDatabase.proxyDao.getById(profileId)
                // First: for an editor, a missing node or another kind of profile under the id is a change like any other.
                check(expected == null || expected.matches(current)) { "tailscale:conflict" }
                check(current != null && current.type == ProxyEntity.TYPE_TAILSCALE) { "Tailscale profile no longer exists" }
                stageTailscaleRestore(profileId, current.uuid, marker)
                check(ProfileDatabase.proxyDao.setTailscaleMarker(profileId, marker) == 1) { "Tailscale profile changed during reset" }
            }
        } catch (failure: Throwable) {
            try {
                recoverTailscaleRestore(profileId)
            } catch (recoveryFailure: Throwable) {
                recoveryFailure.addSuppressed(failure)
                throw recoveryFailure
            }
            throw failure
        }
        try {
            recoverTailscaleRestore(profileId)
        } catch (failure: Throwable) {
            throw TailscaleResetIncomplete(marker, failure)
        }
        marker
    }
}

/** A reset that committed the node's new [marker] though recovering its state afterwards failed. */
class TailscaleResetIncomplete(val marker: String, cause: Throwable) : IllegalStateException("Tailscale identity reset committed; recovery is required before restarting this node.", cause)

// A cached service state is only a fast refusal; the per-node OS lock is authoritative.
fun pruneTailscaleState(keep: Set<Long>? = null, profileIds: Collection<Long>? = null) {
    if (DataStore.serviceState.ownsTailscaleState) return
    val candidates = profileIds?.toSet() ?: run {
        val live = keep ?: ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILSCALE).toSet()
        File(NekoBox.application.noBackupFilesDir, "tailscale").listFiles().orEmpty()
            .filter { it.name.toLongOrNull() == null }.forEach { it.deleteRecursively() }
        tailscaleStateIds().filter { it !in live || tailscaleRestoreDirectory(it).exists() }
    }
    for (id in candidates) {
        val directory = tailscaleStateFile(id)
        if (!directory.exists() && !tailscaleRestoreDirectory(id).exists()) continue
        val lease = try {
            acquireTailscaleState(listOf(id))
        } catch (_: IllegalStateException) {
            continue // Busy or unrecoverable nodes must keep their state.
        } catch (_: IOException) {
            continue // A failed lock acquisition must not remove this node or block later nodes.
        }
        lease.use {
            // A profile can be created/restored after the candidate scan; recheck under its lock.
            val live = keep?.contains(id) ?: (ProfileDatabase.proxyDao.getById(id)?.type == ProxyEntity.TYPE_TAILSCALE)
            if (!live) directory.deleteRecursively()
        }
    }
}

// identity is the node's marker; nodes without one are named after the profile id until a reset.
fun buildSingBoxEndpointTailscaleBean(bean: TailscaleBean, profileId: Long, identity: String): SingBoxOptions.Endpoint_TailscaleOptions = SingBoxOptions.Endpoint_TailscaleOptions().apply {
    type = "tailscale"
    state_directory = tailscaleStateDirectory(profileId)
    if (bean.authKey!!.isNotBlank()) auth_key = bean.authKey
    if (bean.controlUrl!!.isNotBlank()) control_url = bean.controlUrl
    // Without a name the core would send the Android hostname, localhost.
    hostname = bean.hostname!!.ifBlank { TailscaleNames.of(identity.ifBlank { "profile-$profileId" }) }
    if (bean.exitNode!!.isNotBlank()) {
        exit_node = bean.exitNode
        if (bean.exitNodeAllowLanAccess == true) exit_node_allow_lan_access = true
    }
    if (bean.acceptRoutes == true) accept_routes = true
    if (bean.onlyTcp443 == true) only_tcp_443 = true
    amnezia_wg = TailscaleAmneziaWG.parse(bean.amneziaWG)
}
