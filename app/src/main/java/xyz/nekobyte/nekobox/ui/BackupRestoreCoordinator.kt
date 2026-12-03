package xyz.nekobyte.nekobox.ui

import android.os.Parcel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.parcelize.parcelableCreator
import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.preference.KeyValuePair
import xyz.nekobyte.nekobox.database.preference.PublicDatabase
import xyz.nekobyte.nekobox.fmt.ArchivedBean
import xyz.nekobyte.nekobox.fmt.storedTailcatProfiles
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatIngest
import xyz.nekobyte.nekobox.fmt.tailscale.acquireTailscaleState
import xyz.nekobyte.nekobox.fmt.tailscale.profilesForBackup
import xyz.nekobyte.nekobox.fmt.tailscale.recoverTailscaleRestore
import xyz.nekobyte.nekobox.fmt.tailscale.retainsTailscaleIdentity
import xyz.nekobyte.nekobox.fmt.tailscale.stageTailscaleRestore
import xyz.nekobyte.nekobox.fmt.tailscale.tailscaleStateFile
import xyz.nekobyte.nekobox.fmt.tailscale.tailscaleStateIds
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.utils.Util
import java.io.Closeable
import java.util.UUID

internal interface BackupRestoreOperations {
    /**
     * What replacing [profiles] needs held, taken before the restore's transaction, after [confirmStopped] checked the
     * service in the caller's own terms.
     */
    suspend fun prepareProfiles(profiles: List<ProxyEntity>, confirmStopped: suspend () -> Unit = serviceNotRunning): Closeable = Closeable {}

    /** The stored Tailcat profiles, archives left out: the copy made before a restore holds them. */
    suspend fun tailcatProfiles(): List<ProxyEntity> = emptyList()

    /**
     * Replaces the sections of [decoded] in one write transaction, while [prepared] (from [prepareProfiles]) is held.
     * [copy] runs first inside it with all current data and may refuse by throwing. A failure before the commit rolls
     * back: no section is replaced. Settings live in another database file and commit just before the profiles and
     * rules, so a crash between the two commits can leave the new settings with the old profiles; the copy restores
     * either part. Another writer commits either before the transaction, and is in what [copy] gets, or after it.
     * Returns the work left after the commit, for the caller to run while [prepared] is still held.
     */
    suspend fun replace(decoded: DecodedBackup, prepared: Closeable?, copy: (current: JSONObject) -> Unit): suspend () -> Unit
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
        // A probe or a running node holding one refuses the restore here, before its transaction.
        return TailscaleRestoreLease(ids, acquireTailscaleState(ids))
    }

    override suspend fun tailcatProfiles() = withContext(Dispatchers.IO) { storedTailcatProfiles() }

    override suspend fun replace(decoded: DecodedBackup, prepared: Closeable?, copy: (current: JSONObject) -> Unit): suspend () -> Unit {
        // Earlier write-through settings land before the transaction, so they are in the copy.
        DataStore.configurationStore.awaitWrites()
        val staged = ArrayList<Long>()
        var orphans = emptySet<Long>()
        var selectedBefore: KeyValuePair? = null
        try {
            // The settings database nests inside the profile database's transaction when settings are replaced; both
            // stay open from the copy's read to the replacement.
            ProfileDatabase.instance.runInTransaction {
                fun copyAndReplace() {
                    val settings = PublicDatabase.kvPairDao.all()
                    copy(backupDocumentOf(ProfileDatabase.proxyDao.getAll(), ProfileDatabase.groupDao.allGroups(), ProfileDatabase.rulesDao.allRules(), settings))
                    if (decoded.profiles != null && decoded.groups != null) {
                        orphans = replaceProfiles(decoded.profiles, decoded.groups, prepared as TailscaleRestoreLease, staged)
                    }
                    decoded.rules?.let {
                        ProfileDatabase.rulesDao.reset()
                        ProfileDatabase.rulesDao.insert(it)
                    }
                    decoded.settings?.let {
                        // What this device approved or measured stays; a backup never carries it.
                        PublicDatabase.kvPairDao.reset()
                        // One that no longer reads is not kept: the settings cache could not hold it.
                        PublicDatabase.kvPairDao.insert(it + settings.filter { row -> BackupFormatV2.isDeviceOnly(row.key) && runCatching { row.validateValue() }.isSuccess })
                    }
                    selectedBefore = settings.firstOrNull { it.key == Key.PROFILE_ID }
                    // Settings commit with the profiles here; a profiles-only restore checks the selection after its commit.
                    decoded.settings?.let { keepSelectionSelectable(selection(settings), selection(it)) }
                }
                if (decoded.settings != null) PublicDatabase.instance.runInTransaction(::copyAndReplace) else copyAndReplace()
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
        // The sections are written: from here each step that fails is logged, and the next one still runs.
        return {
            // The settings cache reloads what the transaction wrote; writes made meanwhile stay on top.
            if (decoded.settings != null) afterCommit("reloading the settings") { DataStore.configurationStore.refreshBlocking() }
            // A restored id can name a profile that is gone or can't be selected; a selection made since stays.
            val before = selectedBefore
            if (decoded.settings == null && decoded.profiles != null && before != null) afterCommit("checking the selected profile") { clearIneligibleSelection(before) }
            if (decoded.profiles != null) {
                // Restored proxies took the backup's ids, which exits learned and picks made here may name for other
                // proxies; a restore that fails before this keeps them.
                afterCommit("forgetting proxy exits and picks") {
                    DataStore.forgetProxyExits()
                    DataStore.forgetPicks()
                }
                // Only committed markers authorize retirement; one left here is recovered when the node lease is next
                // taken.
                staged.forEach { afterCommit("retiring Tailscale identity $it") { recoverTailscaleRestore(it) } }
                // No original or replacement Tailscale row exists for these IDs. Keep orphan files
                // untouched on SQL failure; after commit they cannot be exposed to a foreign node.
                orphans.forEach { afterCommit("removing orphan Tailscale identity $it") { check(tailscaleStateFile(it).deleteRecursively()) } }
            }
        }
    }

    // The selected profile in [rows]; a stored row that no longer reads selects nothing.
    private fun selection(rows: List<KeyValuePair>) = rows.firstOrNull { it.key == Key.PROFILE_ID }?.let { runCatching { it.long }.getOrNull() } ?: 0L

    // A profile that can be the selected one: it exists and is not a Tailcat one.
    private fun selectable(id: Long) = ProfileDatabase.proxyDao.getById(id)?.isSelectable() == true

    /**
     * Inside a settings restore's transaction, after the replacement: a [restored] selection that is gone or can't be
     * selected (Tailcat, from another installation's settings) gives way to the one selected [before] the restore if
     * that still can be, else to none.
     */
    private fun keepSelectionSelectable(before: Long, restored: Long) {
        if (restored == 0L || selectable(restored)) return
        PublicDatabase.kvPairDao.put(KeyValuePair(Key.PROFILE_ID).put(if (selectable(before)) before else 0L))
    }

    /**
     * After a profiles-only restore's commit: clears the selection [before] the restore held when the restored profiles
     * make it ineligible, in one conditional update of the settings database after this process's pending writes, so
     * a selection any process wrote meanwhile stays. Then the settings cache reads the database again.
     */
    private suspend fun clearIneligibleSelection(before: KeyValuePair) {
        val id = runCatching { before.long }.getOrNull() ?: return
        if (id == 0L || selectable(id)) return
        DataStore.configurationStore.awaitWrites()
        val none = KeyValuePair(Key.PROFILE_ID).put(0L)
        // In a Room transaction, so other processes' settings caches learn of the change.
        PublicDatabase.instance.runInTransaction {
            PublicDatabase.instance.openHelper.writableDatabase.execSQL(
                "UPDATE `KeyValuePair` SET `valueType` = ?, `value` = ? WHERE `key` = ? AND `valueType` = ? AND `value` = ?",
                arrayOf<Any>(none.valueType, none.value, Key.PROFILE_ID, before.valueType, before.value),
            )
        }
        DataStore.configurationStore.refreshBlocking()
    }

    private inline fun afterCommit(step: String, work: () -> Unit) = try {
        work()
    } catch (e: Exception) {
        Logs.w("The restore was written; $step failed", e)
    }

    /** Inside the transaction: stages the Tailscale state the replacement retires into [staged]; returns the orphan ids. */
    private fun replaceProfiles(profiles: List<ProxyEntity>, groups: List<ProxyGroup>, lease: TailscaleRestoreLease, staged: MutableList<Long>): Set<Long> {
        val previous = ProfileDatabase.proxyDao.getEntities(ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILSCALE))
            .associateBy { it.id }
        val restored = profiles.filter { it.type == ProxyEntity.TYPE_TAILSCALE }
        val ids = previous.keys + restored.map { it.id } + tailscaleStateIds()
        check(lease.ids.containsAll(ids)) { "Tailscale profiles changed while the restore was prepared. Retry the restore." }
        val kept = restored.filter { retainsTailscaleIdentity(previous[it.id], it) }.map { it.id }.toSet()
        restored.filter { it.id !in kept }.forEach { it.uuid = UUID.randomUUID().toString() }
        val replacements = restored.associateBy { it.id }
        val orphans = ids - previous.keys - replacements.keys
        for (id in ids - kept - orphans) {
            staged += id
            stageTailscaleRestore(id, previous[id]?.uuid, replacements[id]?.uuid)
        }
        ProfileDatabase.proxyDao.reset()
        ProfileDatabase.proxyDao.insert(profiles)
        ProfileDatabase.groupDao.reset()
        ProfileDatabase.groupDao.insert(groups)
        return orphans
    }
}

/**
 * The document every backup writes: export, share, WebDAV and the local API. [settingsRows] is one read of the saved
 * settings when the caller already made it ([savedSettings]); otherwise the settings are read here.
 */
internal suspend fun backupDocument(profiles: Boolean, rules: Boolean, settings: Boolean, settingsRows: List<KeyValuePair>? = null): JSONObject {
    val settingsSection = if (settings) settingsRows ?: savedSettings() else null
    // Profiles, groups and rules from one read transaction: a group deleted meanwhile cannot leave its profiles behind.
    var groups = emptyList<ProxyGroup>()
    var ruleList = emptyList<RuleEntity>()
    val readOthers = {
        if (profiles) groups = ProfileDatabase.groupDao.allGroups()
        if (rules) ruleList = ProfileDatabase.rulesDao.allRules()
    }
    val list = if (profiles) profilesForBackup(readOthers) else emptyList<ProxyEntity>().also { readOthers() }
    return JSONObject().apply {
        put("version", BackupFormatV2.versionFor(list))
        if (profiles) {
            put("profiles", BackupFormatV2.encodeProfiles(list))
            put("groups", BackupFormatV2.encodeGroups(groups))
        }
        if (rules) put("rules", BackupFormatV2.encodeRules(ruleList))
        if (settingsSection != null) put("settings", BackupFormatV2.encodeSettings(settingsSection))
    }
}

/**
 * The saved settings in one read of the settings table, every pending write included: configurationStore writes are
 * async write-through, so they are drained first.
 */
internal suspend fun savedSettings(): List<KeyValuePair> {
    DataStore.configurationStore.awaitWrites()
    return withContext(Dispatchers.IO) { PublicDatabase.kvPairDao.all() }
}

/**
 * Leaves the stored settings of [document] that no longer read out of it: they could never be restored, and the settings
 * cache cannot hold them. Copies made before a restore and automatic backups leave them out, as device-only rows, instead
 * of refusing to be made. Returns how many it left out.
 */
internal fun dropUnreadableSettings(document: JSONObject): Int {
    val settings = document.optJSONArray("settings") ?: return 0
    val readable = JSONArray()
    for (index in 0 until settings.length()) {
        val row = settings.opt(index)
        if (row is JSONObject && runCatching { BackupFormatV2.decodeSetting(row).validateValue() }.isSuccess) readable.put(row)
    }
    val dropped = settings.length() - readable.length()
    if (dropped > 0) document.put("settings", readable)
    return dropped
}

/** A backup document of all sections, as the copy made before a restore holds them. */
internal fun backupDocumentOf(profiles: List<ProxyEntity>, groups: List<ProxyGroup>, rules: List<RuleEntity>, settings: List<KeyValuePair>): JSONObject = JSONObject().put("version", BackupFormatV2.versionFor(profiles))
    .put("profiles", BackupFormatV2.encodeProfiles(profiles))
    .put("groups", BackupFormatV2.encodeGroups(groups))
    .put("rules", BackupFormatV2.encodeRules(rules))
    .put("settings", BackupFormatV2.encodeSettings(settings))

/** The one version gate of preview and restore: a version this app cannot read is refused before anything else. */
internal fun restorableVersion(content: JSONObject): Int {
    // Only a missing version means the first format; 2.5 or "2" is not a version this app wrote.
    val version = if (content.has("version")) content.get("version") else 1
    if (version != 1 && (version !is Int || !BackupFormatV2.readable(version))) {
        error("Unsupported backup version: $version")
    }
    return version as Int
}

/** Active Tailcat profiles in [content] that hold a device key. One that does not decode counts none: restore refuses it. */
internal fun tailcatKeysIn(content: JSONObject): Int {
    if (restorableVersion(content) == 1) return 0
    val profiles = content.optJSONArray("profiles") ?: return 0
    return (0 until profiles.length()).count { index ->
        runCatching { (BackupFormatV2.decodeProfile(profiles.getJSONObject(index)).requireBean() as? TailcatBean)?.clientPrivateKey?.isNotEmpty() == true }.getOrDefault(false)
    }
}

/** Whether the copy made before a restore loses the device key or apps of an archived Tailcat row here. Reads the profiles. */
internal fun copyDropsTailcatGrants() = ProfileDatabase.proxyDao.getEntities(ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILCAT))
    .any { profile -> profile.requireBean().let { it is ArchivedBean && it.forSharing() != it } }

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
    /** Writes the sections in one transaction, without a copy (the restores with one go through BackupRecovery). */
    suspend fun commit(operations: BackupRestoreOperations) {
        val held = profiles?.let { operations.prepareProfiles(it) }
        try {
            operations.replace(this, held) {}.invoke()
        } finally {
            held?.close()
        }
    }
}

internal suspend fun restoreBackup(
    content: JSONObject,
    profile: Boolean,
    rule: Boolean,
    setting: Boolean,
    operations: BackupRestoreOperations,
) = decodeBackup(content, profile, rule, setting).commit(operations)

/**
 * [decodeSections], then every Tailcat profile through the checks of an import ([TailcatIngest.normalize]), which
 * derives its public key again: one place for files, WebDAV, the local API and copies made before a restore.
 */
internal suspend fun decodeBackup(content: JSONObject, profile: Boolean, rule: Boolean, setting: Boolean): DecodedBackup = decodeSections(content, profile, rule, setting).also { decoded ->
    decoded.profiles?.let { profiles -> TailcatIngest.normalizeAll(profiles.map(ProxyEntity::requireBean)) }
}

/** The selected sections of [content], decoded and checked as data; [decodeBackup] checks the Tailcat profiles too. */
internal fun decodeSections(content: JSONObject, profile: Boolean, rule: Boolean, setting: Boolean): DecodedBackup {
    // Validate-then-commit: decode every selected section before the first destructive write.
    val version = restorableVersion(content)

    val importConfigs = profile && content.has("profiles")
    val profiles = if (importConfigs) {
        when (version) {
            BackupFormatV2.VERSION, BackupFormatV2.TAILCAT_VERSION -> BackupFormatV2.decodeProfiles(content.getJSONArray("profiles"))
            else -> decodeArray(content.getJSONArray("profiles")) { ProxyEntity.CREATOR.createFromParcel(it) }
        }
    } else {
        null
    }
    val groups = if (importConfigs) {
        when (version) {
            BackupFormatV2.VERSION, BackupFormatV2.TAILCAT_VERSION -> BackupFormatV2.decodeGroups(content.getJSONArray("groups"))
            else -> decodeArray(content.getJSONArray("groups")) { ProxyGroup.CREATOR.createFromParcel(it) }
        }
    } else {
        null
    }
    val rules = if (rule && content.has("rules")) {
        when (version) {
            BackupFormatV2.VERSION, BackupFormatV2.TAILCAT_VERSION -> BackupFormatV2.decodeRules(content.getJSONArray("rules"))
            else -> decodeArray(content.getJSONArray("rules")) { parcelableCreator<RuleEntity>().createFromParcel(it) }
        }
    } else {
        null
    }
    val settings = if (setting && content.has("settings")) {
        // Local plugin signer approvals are never accepted from imported material.
        BackupFormatV2.sanitizeSettings(
            when (version) {
                BackupFormatV2.VERSION, BackupFormatV2.TAILCAT_VERSION -> BackupFormatV2.decodeSettings(content.getJSONArray("settings"))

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
