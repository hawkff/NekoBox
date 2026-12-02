package xyz.nekobyte.nekobox.ui

import android.os.Parcel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.parcelize.parcelableCreator
import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.preference.KeyValuePair
import xyz.nekobyte.nekobox.database.preference.PublicDatabase
import xyz.nekobyte.nekobox.fmt.tailscale.acquireTailscaleState
import xyz.nekobyte.nekobox.fmt.tailscale.profilesForBackup
import xyz.nekobyte.nekobox.fmt.tailscale.recoverTailscaleRestore
import xyz.nekobyte.nekobox.fmt.tailscale.retainsTailscaleIdentity
import xyz.nekobyte.nekobox.fmt.tailscale.stageTailscaleRestore
import xyz.nekobyte.nekobox.fmt.tailscale.tailscaleStateFile
import xyz.nekobyte.nekobox.fmt.tailscale.tailscaleStateIds
import xyz.nekobyte.nekobox.utils.Util
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.Callable

internal interface BackupRestoreOperations {
    /**
     * What replacing [profiles] needs held, taken before the copy made for the restore is published, after
     * [confirmStopped] checked the service in the caller's own terms.
     */
    suspend fun prepareProfiles(profiles: List<ProxyEntity>, confirmStopped: suspend () -> Unit = serviceNotRunning): Closeable = Closeable {}

    /** Replaces the profiles and groups while [prepared], from [prepareProfiles], is held. */
    suspend fun replaceProfiles(profiles: List<ProxyEntity>, groups: List<ProxyGroup>, prepared: Closeable)

    suspend fun replaceRules(rules: List<RuleEntity>)

    suspend fun replaceSettings(settings: List<KeyValuePair>)
}

/**
 * Waits until the screen has seen the service Stopped, as a restore from it needs before it writes. Idle only means
 * the screen is not bound, which says nothing about the service.
 */
internal suspend fun awaitServiceStopped(timeoutMillis: Long = 10_000) = check(
    withTimeoutOrNull(timeoutMillis) {
        while (DataStore.serviceState != BaseService.State.Stopped) delay(100)
        true
    } == true,
) { "The VPN has not stopped yet. Wait for it to stop and retry the restore." }

/** Waits while this process sees the service running or stopping; Idle (not bound here) does not wait. */
internal suspend fun awaitServiceNotRunning() = check(
    withTimeoutOrNull(10_000) {
        while (DataStore.serviceState.ownsTailscaleState) delay(100)
        true
    } == true,
) { "Service is still stopping. Wait for it to stop and retry the restore." }

/** The second stop check for a caller without a service state of its own. */
internal val serviceNotRunning: suspend () -> Unit = { awaitServiceNotRunning() }

internal object DatabaseBackupRestoreOperations : BackupRestoreOperations {
    /** The node lease of every Tailscale profile a profile restore touches, and the ids it covers. */
    private class TailscaleRestoreLease(val ids: Set<Long>, lease: Closeable) : Closeable by lease

    override suspend fun prepareProfiles(profiles: List<ProxyEntity>, confirmStopped: suspend () -> Unit): Closeable {
        // The second stop check: the screen's observed Stopped, the API's binder state. A failure here comes before
        // *any* selected section mutates.
        confirmStopped()
        val ids = ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILSCALE).toSet() +
            profiles.filter { it.type == ProxyEntity.TYPE_TAILSCALE }.map { it.id } + tailscaleStateIds()
        // A probe or a running node holding one refuses the restore here, before its copy is published.
        return TailscaleRestoreLease(ids, acquireTailscaleState(ids))
    }

    override suspend fun replaceProfiles(profiles: List<ProxyEntity>, groups: List<ProxyGroup>, prepared: Closeable) {
        // Kept by the caller through commit and filesystem completion, including rollback.
        val lease = prepared as TailscaleRestoreLease
        val staged = ArrayList<Long>()
        var orphans = emptySet<Long>()
        try {
            ProfileDatabase.instance.runInTransaction {
                val previous = ProfileDatabase.proxyDao.getEntities(ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILSCALE))
                    .associateBy { it.id }
                val restored = profiles.filter { it.type == ProxyEntity.TYPE_TAILSCALE }
                val ids = previous.keys + restored.map { it.id } + tailscaleStateIds()
                check(lease.ids.containsAll(ids)) { "Tailscale profiles changed while the restore was prepared. Retry the restore." }
                val kept = restored.filter { retainsTailscaleIdentity(previous[it.id], it) }.map { it.id }.toSet()
                restored.filter { it.id !in kept }.forEach { it.uuid = UUID.randomUUID().toString() }
                val replacements = restored.associateBy { it.id }
                orphans = ids - previous.keys - replacements.keys
                for (id in ids - kept - orphans) {
                    staged += id
                    stageTailscaleRestore(id, previous[id]?.uuid, replacements[id]?.uuid)
                }
                ProfileDatabase.proxyDao.reset()
                ProfileDatabase.proxyDao.insert(profiles)
                ProfileDatabase.groupDao.reset()
                ProfileDatabase.groupDao.insert(groups)
            }
        } catch (failure: Throwable) {
            // Room has rolled back. Recover every directory, even if one rename fails.
            var recoveryFailure: Throwable? = null
            for (id in staged.asReversed()) {
                try {
                    recoverTailscaleRestore(id)
                } catch (e: Throwable) {
                    if (recoveryFailure == null) recoveryFailure = e else recoveryFailure.addSuppressed(e)
                }
            }
            if (recoveryFailure != null) {
                recoveryFailure.addSuppressed(failure)
                throw recoveryFailure
            }
            throw failure
        }
        // Restored proxies took the backup's ids, which exits learned and picks made here may name for other proxies;
        // a restore that fails before this keeps them.
        DataStore.forgetProxyExits()
        DataStore.forgetPicks()
        // Only committed markers authorize retirement; a crash here is recovered on acquisition.
        staged.forEach { recoverTailscaleRestore(it) }
        // No original or replacement Tailscale row exists for these IDs. Keep orphan files
        // untouched on SQL failure; after commit they cannot be exposed to a foreign node.
        orphans.forEach { check(tailscaleStateFile(it).deleteRecursively()) { "Cannot remove orphan Tailscale identity" } }
    }

    override suspend fun replaceRules(rules: List<RuleEntity>) {
        ProfileDatabase.instance.runInTransaction {
            ProfileDatabase.rulesDao.reset()
            ProfileDatabase.rulesDao.insert(rules)
        }
    }

    override suspend fun replaceSettings(settings: List<KeyValuePair>) {
        // Drain earlier write-through work, then replace settings through the store's ordered
        // durable path. This keeps approval merges and restore on one serialization boundary.
        // What this device approved or measured stays; a backup never carries it.
        DataStore.configurationStore.awaitWrites()
        DataStore.configurationStore.replaceAllDurable(settings, BackupFormatV2::isDeviceOnly)
    }
}

/**
 * The document every backup writes: export, share, WebDAV, the local API and the copy made before a restore. That
 * copy is [readOnly]: it leaves legacy Tailscale rows without the provenance marker an export gives them.
 */
internal suspend fun backupDocument(profiles: Boolean, rules: Boolean, settings: Boolean, readOnly: Boolean = false): JSONObject {
    if (settings) {
        // configurationStore writes are async write-through; drain pending commits so a
        // just-changed setting is present in the backup rather than only in the live snapshot.
        DataStore.configurationStore.awaitWrites()
    }
    // The copy reads profiles, groups and rules in one transaction: a group deleted meanwhile cannot leave its
    // profiles in it without the group.
    val tables = if (readOnly) {
        ProfileDatabase.instance.runInTransaction(Callable { Triple(ProfileDatabase.proxyDao.getAll(), ProfileDatabase.groupDao.allGroups(), ProfileDatabase.rulesDao.allRules()) })
    } else {
        null
    }
    return JSONObject().apply {
        put("version", BackupFormatV2.VERSION)
        if (profiles) {
            put("profiles", BackupFormatV2.encodeProfiles(tables?.first ?: profilesForBackup()))
            put("groups", BackupFormatV2.encodeGroups(tables?.second ?: ProfileDatabase.groupDao.allGroups()))
        }
        if (rules) put("rules", BackupFormatV2.encodeRules(tables?.third ?: ProfileDatabase.rulesDao.allRules()))
        if (settings) put("settings", BackupFormatV2.encodeSettings(PublicDatabase.kvPairDao.all()))
    }
}

/** The one version gate of preview and restore: a version this app cannot read is refused before anything else. */
internal fun restorableVersion(content: JSONObject): Int {
    // Only a missing version means the first format; 2.5 or "2" is not a version this app wrote.
    val version = if (content.has("version")) content.get("version") else 1
    if (version != 1 && version != BackupFormatV2.VERSION) {
        error("Unsupported backup version: $version")
    }
    return version as Int
}

/** Section sizes a restore shows before it asks; null for a section the backup does not have. */
internal data class BackupPreview(val profiles: Int?, val groups: Int?, val rules: Int?, val settings: Int?)

/** Counts entries without decoding them, so version 1's Parcel strings count like version 2's records. */
internal fun previewBackup(content: JSONObject): BackupPreview {
    restorableVersion(content)
    fun count(section: String) = content.optJSONArray(section)?.length()
    return BackupPreview(count("profiles"), count("groups"), count("rules"), count("settings"))
}

/** The selected sections of a backup, decoded and checked; nothing is written until [commit]. */
internal class DecodedBackup(
    val profiles: List<ProxyEntity>?,
    val groups: List<ProxyGroup>?,
    val rules: List<RuleEntity>?,
    val settings: List<KeyValuePair>?,
) {
    /** Writes the sections; [prepared] is what [BackupRestoreOperations.prepareProfiles] gave the caller, if it asked. */
    suspend fun commit(operations: BackupRestoreOperations, prepared: Closeable? = null) {
        if (profiles != null && groups != null) {
            val held = prepared ?: operations.prepareProfiles(profiles)
            try {
                operations.replaceProfiles(profiles, groups, held)
            } finally {
                if (prepared == null) held.close()
            }
        }
        rules?.let { operations.replaceRules(it) }
        settings?.let { operations.replaceSettings(it) }
    }
}

internal suspend fun restoreBackup(
    content: JSONObject,
    profile: Boolean,
    rule: Boolean,
    setting: Boolean,
    operations: BackupRestoreOperations,
) = decodeBackup(content, profile, rule, setting).commit(operations)

internal fun decodeBackup(content: JSONObject, profile: Boolean, rule: Boolean, setting: Boolean): DecodedBackup {
    // Validate-then-commit: decode every selected section before the first destructive write.
    val version = restorableVersion(content)

    val importConfigs = profile && content.has("profiles")
    val profiles = if (importConfigs) {
        when (version) {
            BackupFormatV2.VERSION -> BackupFormatV2.decodeProfiles(content.getJSONArray("profiles"))
            else -> decodeArray(content.getJSONArray("profiles")) { ProxyEntity.CREATOR.createFromParcel(it) }
        }
    } else {
        null
    }
    val groups = if (importConfigs) {
        when (version) {
            BackupFormatV2.VERSION -> BackupFormatV2.decodeGroups(content.getJSONArray("groups"))
            else -> decodeArray(content.getJSONArray("groups")) { ProxyGroup.CREATOR.createFromParcel(it) }
        }
    } else {
        null
    }
    val rules = if (rule && content.has("rules")) {
        when (version) {
            BackupFormatV2.VERSION -> BackupFormatV2.decodeRules(content.getJSONArray("rules"))
            else -> decodeArray(content.getJSONArray("rules")) { parcelableCreator<RuleEntity>().createFromParcel(it) }
        }
    } else {
        null
    }
    val settings = if (setting && content.has("settings")) {
        // Local plugin signer approvals are never accepted from imported material.
        BackupFormatV2.sanitizeSettings(
            when (version) {
                BackupFormatV2.VERSION -> BackupFormatV2.decodeSettings(content.getJSONArray("settings"))

                else -> decodeArray(content.getJSONArray("settings")) {
                    KeyValuePair.CREATOR.createFromParcel(it)
                }
            },
        )
    } else {
        null
    }

    // A restore keeps the backup's ids. A repeated id, or a missing one the database would generate, could fail on
    // insert after earlier sections were already replaced.
    for ((section, ids) in listOf("profiles" to profiles?.map { it.id }, "groups" to groups?.map { it.id }, "rules" to rules?.map { it.id })) {
        if (ids == null) continue
        require(0L !in ids && ids.size == ids.toSet().size) { "The backup has $section without an id or with a repeated one" }
    }
    settings?.map { it.key }?.let { keys -> require(keys.size == keys.toSet().size) { "The backup has a repeated setting" } }

    return DecodedBackup(profiles, groups, rules, settings)
}

/**
 * Decodes each legacy Parcel entry independently so every Parcel is recycled even when an entry
 * is malformed. Version 1 is the only caller; version 2 uses the explicit JSON schema.
 */
private fun <T> decodeArray(array: JSONArray, create: (Parcel) -> T): List<T> {
    val out = ArrayList<T>(array.length())
    for (i in 0 until array.length()) {
        val data = Util.b64Decode(array[i] as String)
        val parcel = Parcel.obtain()
        try {
            parcel.unmarshall(data, 0, data.size)
            parcel.setDataPosition(0)
            out.add(create(parcel))
        } finally {
            parcel.recycle()
        }
    }
    return out
}
