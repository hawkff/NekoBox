package xyz.nekobyte.nekobox.ui

import android.os.Parcel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.parcelize.parcelableCreator
import org.json.JSONArray
import org.json.JSONObject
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

internal interface BackupRestoreOperations {
    suspend fun replaceProfiles(profiles: List<ProxyEntity>, groups: List<ProxyGroup>)

    suspend fun replaceRules(rules: List<RuleEntity>)

    suspend fun replaceSettings(settings: List<KeyValuePair>)
}

internal object DatabaseBackupRestoreOperations : BackupRestoreOperations {
    override suspend fun replaceProfiles(profiles: List<ProxyEntity>, groups: List<ProxyGroup>) {
        // Stopping is still busy. A timeout must fail before *any* selected section mutates.
        check(
            withTimeoutOrNull(10_000) {
                while (DataStore.serviceState.ownsTailscaleState) delay(100)
                true
            } == true,
        ) { "Service is still stopping. Wait for it to stop and retry the restore." }
        var lease: Closeable? = null
        val staged = ArrayList<Long>()
        var orphans = emptySet<Long>()
        try {
            try {
                ProfileDatabase.instance.runInTransaction {
                    val previous = ProfileDatabase.proxyDao.getEntities(ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILSCALE))
                        .associateBy { it.id }
                    val restored = profiles.filter { it.type == ProxyEntity.TYPE_TAILSCALE }
                    val ids = previous.keys + restored.map { it.id } + tailscaleStateIds()
                    // Keep locks through commit and filesystem completion, including rollback.
                    lease = acquireTailscaleState(ids)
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
        } finally {
            lease?.close()
        }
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

/** The document every backup writes: export, share, WebDAV, the local API and the copy taken before a restore. */
internal suspend fun backupDocument(profiles: Boolean, rules: Boolean, settings: Boolean): JSONObject {
    if (settings) {
        // configurationStore writes are async write-through; drain pending commits so a
        // just-changed setting is present in the backup rather than only in the live snapshot.
        DataStore.configurationStore.awaitWrites()
    }
    return JSONObject().apply {
        put("version", BackupFormatV2.VERSION)
        if (profiles) {
            put("profiles", BackupFormatV2.encodeProfiles(profilesForBackup()))
            put("groups", BackupFormatV2.encodeGroups(ProfileDatabase.groupDao.allGroups()))
        }
        if (rules) put("rules", BackupFormatV2.encodeRules(ProfileDatabase.rulesDao.allRules()))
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
    suspend fun commit(operations: BackupRestoreOperations) {
        if (profiles != null && groups != null) {
            operations.replaceProfiles(profiles, groups)
        }
        rules?.let { operations.replaceRules(it) }
        settings?.let { operations.replaceSettings(it) }
    }
}

/**
 * Tailscale profiles that sign in again as new devices when [restored] replaces [current]: a backup holds no node
 * state, and the restore retires the local state of every row it does not keep unchanged, as replaceProfiles does.
 */
internal fun tailscaleSignIns(current: List<ProxyEntity>, restored: List<ProxyEntity>): Int {
    val previous = current.filter { it.type == ProxyEntity.TYPE_TAILSCALE }.associateBy { it.id }
    val incoming = restored.filter { it.type == ProxyEntity.TYPE_TAILSCALE }
    val kept = incoming.filter { retainsTailscaleIdentity(previous[it.id], it) }.map { it.id }.toSet()
    return (previous.keys + incoming.map { it.id } - kept).size
}

internal fun tailscaleSignInsAfterRestore(content: JSONObject): Int {
    // Profiles that do not decode fail the restore before it replaces anything, so no identity is lost.
    val restored = runCatching { decodeBackup(content, profile = true, rule = false, setting = false).profiles }.getOrNull() ?: return 0
    return tailscaleSignIns(ProfileDatabase.proxyDao.getEntities(ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILSCALE)), restored)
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
