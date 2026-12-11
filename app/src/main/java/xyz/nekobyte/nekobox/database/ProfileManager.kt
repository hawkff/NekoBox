package xyz.nekobyte.nekobox.database

import android.database.sqlite.SQLiteCantOpenDatabaseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.TrafficData
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.buildConfig
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatIngest
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleBean
import xyz.nekobyte.nekobox.fmt.tailscale.acquireTailscaleState
import xyz.nekobyte.nekobox.fmt.tailscale.pruneTailscaleState
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import java.io.IOException
import java.sql.SQLException
import java.util.*
import java.util.concurrent.Callable

internal class ProfileTestResult(val profile: ProxyEntity) {
    private class Snapshot(profile: ProxyEntity) {
        private val type = profile.type
        private val uuid = profile.uuid
        private val groupId = profile.groupId
        private val configuration = KryoConverters.serialize(profile.requireBean())

        fun matches(current: ProxyEntity) = current.type == type && current.uuid == uuid && current.groupId == groupId &&
            KryoConverters.serialize(current.requireBean()).contentEquals(configuration)
    }

    private val root = Snapshot(profile)
    private var dependencies: Map<Long, Snapshot?>? = emptyMap()
    private var groups = emptyMap<Long, Pair<Long, Long>?>()

    // Capture the same database view the probe builder reads, including missing hops.
    fun prepareUrlTest() = ProfileDatabase.instance.runInTransaction(
        Callable {
            dependencies = null
            val pending = ArrayDeque<Long>()
            if (profile.type == ProxyEntity.TYPE_CHAIN) pending.addAll(profile.chainBean?.proxies.orEmpty())
            val watched = linkedMapOf<Long, Pair<Long, Long>?>()
            if (profile.type != ProxyEntity.TYPE_CONFIG || profile.configBean?.type != 0) {
                val group = ProfileDatabase.groupDao.getById(profile.groupId)
                group?.let { pending.addAll(listOf(it.frontProxy, it.landingProxy).filter { id -> id > 0 }) }
                watched[profile.groupId] = group?.let { it.frontProxy to it.landingProxy }
            }
            val captured = linkedMapOf<Long, Snapshot?>()
            val visited = hashSetOf(profile.id)
            while (pending.isNotEmpty()) {
                val id = pending.removeFirst()
                if (!visited.add(id)) continue
                val hop = ProfileDatabase.proxyDao.getById(id)
                captured[id] = hop?.let(::Snapshot)
                if (hop?.type == ProxyEntity.TYPE_CHAIN) pending.addAll(hop.chainBean?.proxies.orEmpty())
                // A hop from a list of proxies goes through the list's first hop, which can change under the probe too.
                if (hop != null && hop.groupId !in watched) {
                    val list = ProfileDatabase.groupDao.getById(hop.groupId)?.takeIf { it.type == GroupType.PROXIES } ?: continue
                    watched[hop.groupId] = list.frontProxy to list.landingProxy
                    if (list.frontProxy > 0) pending.add(list.frontProxy)
                }
            }
            groups = watched
            // Keep the snapshot if building fails, so an unchanged broken chain can retain its error.
            dependencies = captured
            buildConfig(profile, forTest = true)
        },
    )

    fun matches(current: ProxyEntity): Boolean {
        val captured = dependencies ?: return false
        if (!root.matches(current)) return false
        if (groups.any { (id, expected) ->
                ProfileDatabase.groupDao.getById(id)?.let { it.frontProxy to it.landingProxy } != expected
            }
        ) {
            return false
        }
        return captured.all { (id, expected) ->
            val hop = ProfileDatabase.proxyDao.getById(id)
            if (expected == null) hop == null else hop != null && expected.matches(hop)
        }
    }
}

object ProfileManager {

    interface Listener {
        suspend fun onAdd(profile: ProxyEntity)
        suspend fun onUpdated(data: TrafficData)
        suspend fun onUpdated(data: List<TrafficData>) {
            data.forEach { onUpdated(it) }
        }
        suspend fun onUpdated(profile: ProxyEntity, noTraffic: Boolean)
        suspend fun onRemoved(groupId: Long, profileId: Long)
    }

    interface RuleListener {
        suspend fun onAdd(rule: RuleEntity)
        suspend fun onUpdated(rule: RuleEntity)
        suspend fun onRemoved(ruleId: Long)
        suspend fun onCleared()
    }

    private val listeners = ArrayList<Listener>()
    private val ruleListeners = ArrayList<RuleListener>()

    suspend fun iterator(what: suspend Listener.() -> Unit) {
        synchronized(listeners) {
            listeners.toList()
        }.forEach { listener ->
            what(listener)
        }
    }

    suspend fun ruleIterator(what: suspend RuleListener.() -> Unit) {
        val ruleListeners = synchronized(ruleListeners) {
            ruleListeners.toList()
        }
        for (listener in ruleListeners) {
            what(listener)
        }
    }

    fun addListener(listener: Listener) {
        synchronized(listeners) {
            listeners.add(listener)
        }
    }

    fun removeListener(listener: Listener) {
        synchronized(listeners) {
            listeners.remove(listener)
        }
    }

    fun addListener(listener: RuleListener) {
        synchronized(ruleListeners) {
            ruleListeners.add(listener)
        }
    }

    fun removeListener(listener: RuleListener) {
        synchronized(ruleListeners) {
            ruleListeners.remove(listener)
        }
    }

    suspend fun createProfile(groupId: Long, bean: AbstractBean): ProxyEntity {
        bean.applyDefaultValues()
        val profile = ingested(bean, 0L) {
            ProxyEntity(groupId = groupId).apply {
                id = 0
                putBean(bean)
                userOrder = ProfileDatabase.proxyDao.nextOrder(groupId) ?: 1
                id = ProfileDatabase.proxyDao.addProxy(this)
            }
        }
        iterator { onAdd(profile) }
        return profile
    }

    // Tailcat app lists are checked against the stored ones and written in one step each, so two saves cannot both pass.
    private val tailcatGrants = Mutex()

    /**
     * Normalizes [bean] (TailcatIngest) and runs [write]. For a Tailcat bean, the check that no Tailcat profile other
     * than [id] lists one of its apps, by name or UID, reads the list ingestion leaves, and it and [write] run under one
     * lock. Refuses with TailcatIngest.Refused. A Tailcat profile's settings [write] changed tell the service
     * (revokingTailcatChanges), so a running VPN drops an app removed from it.
     */
    suspend fun <T> ingested(bean: AbstractBean, id: Long, write: suspend () -> T): T {
        if (bean !is TailcatBean) return write()
        return tailcatGrants.withLock {
            TailcatIngest.normalize(bean)
            TailcatIngest.appConflict(bean.apps!!, id)?.let { throw TailcatIngest.Refused(it) }
            revokingTailcatChanges { write() }
        }
    }

    private fun storedTailcat(id: Long, groupId: Long? = null) = ProfileDatabase.proxyDao.getById(id)?.takeIf { it.type == ProxyEntity.TYPE_TAILCAT && (groupId == null || it.groupId == groupId) }?.requireBean() as? TailcatBean

    /**
     * Writes [edited] over the Tailcat profile [id] while it is still as [approved] (its settings' digest) was read:
     * an API revocation or a subscription refresh meanwhile is never written over. With [groupId], it must still be in
     * that group too: a restore can put a profile of the same settings under the id in another group. False when it
     * changed or is gone, and nothing is written.
     */
    suspend fun updateTailcatIfUnchanged(id: Long, approved: ByteArray, edited: TailcatBean, groupId: Long? = null): Boolean {
        fun same() = storedTailcat(id, groupId)?.digest()?.contentEquals(approved) == true
        if (!same()) return false
        val saved = ingested(edited, id) {
            ProfileDatabase.instance.runInTransaction(Callable { if (same()) ProfileDatabase.proxyDao.updateBean(id, edited) else null })
        } ?: return false
        postUpdate(saved)
        return true
    }

    /**
     * Adds [apps] to the Tailcat profile [id] while it is still [approved], as a refusal showed it: the stored settings
     * with these apps more, never the approved copy. False when it changed or is gone, and nothing is written.
     */
    suspend fun addTailcatApps(id: Long, approved: TailcatBean, apps: List<String>): Boolean {
        val approvedAs = approved.digest()
        // The copy the edit starts from must itself be the approved one: read and compared once more when written.
        val current = storedTailcat(id)?.takeIf { it.digest().contentEquals(approvedAs) } ?: return false
        return updateTailcatIfUnchanged(id, approvedAs, current.clone().apply { this.apps = this.apps.orEmpty() + apps })
    }

    /** [createProfiles] found its group deleted, or of another type, when it was about to write. */
    class TargetGroupChanged : IllegalStateException("The group was deleted or changed before the profiles were added")

    /** Adds [beans] to the group [groupId] while it still exists with the [groupType] the caller checked. */
    suspend fun createProfiles(groupId: Long, beans: List<AbstractBean>, groupType: Int = GroupType.BASIC) {
        if (beans.isEmpty()) return
        insertProfiles(groupId, beans, groupType)
        GroupManager.postReload(groupId)
    }

    /**
     * [createProfiles]' write without telling the listeners. [groupId] 0 makes a new ungrouped group for [beans] in the
     * same transaction, after their checks, so a refused import leaves no group. Returns the group's id and the group
     * made, if one was.
     */
    suspend fun insertProfiles(groupId: Long, beans: List<AbstractBean>, groupType: Int = GroupType.BASIC): Pair<Long, ProxyGroup?> {
        TailcatIngest.normalizeAll(beans)
        return tailcatGrants.withLock {
            // Imports bring no app lists; any that come are checked against the stored ones and each other.
            val granted = beans.filterIsInstance<TailcatBean>().filter { !it.apps.isNullOrEmpty() }
            granted.forEachIndexed { index, bean ->
                TailcatIngest.appConflict(bean.apps!!, 0L, granted.take(index))?.let { throw TailcatIngest.Refused(it) }
            }
            ProfileDatabase.instance.runInTransaction(
                Callable {
                    val made = if (groupId == 0L) {
                        ProxyGroup(ungrouped = true).applyDefaultValues().apply {
                            userOrder = ProfileDatabase.groupDao.nextOrder() ?: 1
                            id = ProfileDatabase.groupDao.createGroup(this)
                        }
                    } else {
                        // The caller's check can be older than a restore that removed the group or changed its type.
                        if (ProfileDatabase.groupDao.getById(groupId)?.type != groupType) throw TargetGroupChanged()
                        null
                    }
                    val target = made?.id ?: groupId
                    val firstOrder = ProfileDatabase.proxyDao.nextOrder(target) ?: 1L
                    ProfileDatabase.proxyDao.insert(
                        beans.mapIndexed { index, bean ->
                            ProxyEntity(groupId = target, userOrder = firstOrder + index)
                                .putBean(bean.applyDefaultValues())
                        },
                    )
                    target to made
                },
            )
        }
    }

    /**
     * An editor's save: [bean] becomes the settings of the stored row [id], which keeps its traffic and test result.
     * Null when the row is gone.
     */
    suspend fun updateBean(id: Long, bean: AbstractBean): ProxyEntity? = ingested(bean, id) { ProfileDatabase.proxyDao.updateBean(id, bean) }

    // A probe may finish after an edit, subscription refresh or restore.
    internal suspend fun updateTestResults(results: List<ProfileTestResult>) {
        if (results.isEmpty()) return
        ProfileDatabase.instance.runInTransaction {
            for (result in results) {
                val tested = result.profile
                val current = ProfileDatabase.proxyDao.getById(tested.id) ?: continue
                if (!result.matches(current)) continue
                ProfileDatabase.proxyDao.updateTestResult(tested.id, tested.status, tested.ping, tested.error)
            }
        }
    }

    /**
     * Sets the traffic totals of [groupId]'s profiles to zero in one transaction, which also counts
     * the clear in each of them. A running service is told too: it keeps totals of its own, sends them to the lists
     * and stores them when it stops. Should it not hear of the clear, as while it stops, the count in the rows keeps
     * what it counted before the clear from being stored after it. Only the profiles [cleared] takes (all by default):
     * the others keep their totals.
     */
    suspend fun clearTraffic(groupId: Long, cleared: (ProxyEntity) -> Boolean = { true }) {
        val profiles = ProfileDatabase.proxyDao.getByGroup(groupId).filter(cleared)
        val counted = profiles.filter { it.rx != 0L || it.tx != 0L }
        ProfileDatabase.proxyDao.clearTraffic(groupId, profiles.map { it.id })
        // The service resends what each profile of the group counts now: the rows it did not clear keep their totals.
        NekoBox.clearTraffic(groupId)
        for (profile in counted) {
            profile.rx = 0
            profile.tx = 0
            postUpdate(profile)
        }
    }

    /**
     * Forgets the test results of [groupId]'s profiles that [cleared] takes (all by default), and where its checked proxies
     * left from.
     */
    suspend fun clearTestResults(groupId: Long, cleared: (ProxyEntity) -> Boolean = { true }) {
        val profiles = ProfileDatabase.proxyDao.getByGroup(groupId).filter(cleared)
        DataStore.forgetProxyExits(profiles.map { it.id })
        if (ProfileDatabase.proxyDao.clearTestResults(groupId, profiles.map { it.id }) == 0) return
        for (profile in profiles) {
            if (profile.status == 0) continue
            profile.status = 0
            profile.ping = 0
            profile.error = null
            postUpdate(profile)
        }
    }

    // Add a per-session DELTA (never absolute) into the profile's lifetime columns (schema v12).
    suspend fun addLifetimeTraffic(profileId: Long, rxDelta: Long, txDelta: Long) {
        ProfileDatabase.proxyDao.addLifetimeTraffic(profileId, rxDelta, txDelta)
    }

    /**
     * Runs [change]. A Tailcat profile runs beside the selected profile whenever the VPN does, with the settings it had
     * when the VPN started: when [change] removed one, or changed its settings (its apps, or the computer, which clears
     * them), the service is told (NekoBox.tailcatChanged), whatever this process last heard of its state, which can be
     * old. A running VPN reloads, which drops the UID permits and the sidecar at once; anything else ignores it.
     */
    internal inline fun <T> revokingTailcatChanges(change: () -> T): T {
        val before = tailcatDigests()
        val result = change()
        if (before.isNotEmpty()) {
            val after = tailcatDigests()
            if (before.any { (id, digest) -> id !in after || !(after[id] contentEquals digest) }) NekoBox.tailcatChanged()
        }
        return result
    }

    // The settings of each Tailcat profile (TailcatBean.digest), by id; an archive under its type has none.
    internal fun tailcatDigests(): Map<Long, ByteArray?> = ProfileDatabase.proxyDao.getEntities(ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILCAT))
        .associate { it.id to (it.requireBean() as? TailcatBean)?.digest() }

    suspend fun deleteProfiles(profiles: List<ProxyEntity>) {
        if (profiles.isEmpty()) return
        val ids = profiles.map { it.id }
        var deleted = 0
        // A running Tailscale node among them refuses the whole batch (LeaseBusyException), as a group deletion does.
        revokingTailcatChanges {
            GroupManager.underNodeLeases({ ProfileDatabase.proxyDao.getEntities(ids).filter { it.type == ProxyEntity.TYPE_TAILSCALE }.mapTo(HashSet()) { it.id } }) {
                deleted = ids.chunked(500).sumOf { ProfileDatabase.proxyDao.deleteByIds(it) }
            }
        }
        if (deleted > 0 && DataStore.selectedProxy in ids) {
            DataStore.selectedProxy = 0L
        }
        pruneTailscaleState()
        // One reload a list rather than a removal a profile: the lists' counts, Favorites and the widget follow.
        if (deleted > 0) for (groupId in profiles.map { it.groupId }.distinct()) GroupManager.postReload(groupId)
    }

    suspend fun deleteProfile(groupId: Long, profileId: Long) {
        if (revokingTailcatChanges { ProfileDatabase.proxyDao.deleteById(profileId) } == 0) return
        if (DataStore.selectedProxy == profileId) {
            DataStore.selectedProxy = 0L
        }
        // Renumbered before the lists hear of it: a list that reads again then has the orders a drag writes over.
        if (ProfileDatabase.proxyDao.countByGroup(groupId) > 1) {
            ProfileDatabase.proxyDao.compactOrder(groupId)
        }
        iterator { onRemoved(groupId, profileId) }
        pruneTailscaleState()
    }

    /**
     * Deletes the Tailscale node [target] under its lease, which a core running the node holds too, also as a chain's
     * hop, and only while the row under its id is still that node: a Tailscale profile in its group under its marker,
     * checked in the deletion's transaction. A restore meanwhile can put another node, or another kind of profile,
     * under the id. False when it changed or is gone; [xyz.nekobyte.nekobox.bg.proto.LeaseBusyException] while it runs.
     */
    suspend fun deleteTailscaleNode(target: TailscaleTarget): Boolean {
        val deleted = acquireTailscaleState(listOf(target.id)).use {
            ProfileDatabase.instance.runInTransaction(
                Callable { target.matches(ProfileDatabase.proxyDao.getById(target.id)) && ProfileDatabase.proxyDao.deleteById(target.id) > 0 },
            )
        }
        if (!deleted) return false
        try {
            if (DataStore.selectedProxy == target.id) DataStore.selectedProxy = 0L
            if (ProfileDatabase.proxyDao.countByGroup(target.groupId) > 1) ProfileDatabase.proxyDao.compactOrder(target.groupId)
            iterator { onRemoved(target.groupId, target.id) }
            // After the lease is let go: pruning takes it again to drop the node's state.
            pruneTailscaleState()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw TailscaleDeleteIncomplete(e)
        }
        return true
    }

    /**
     * Saves the editor's [proposed] settings into the Tailscale node [target] under its lease (refused with
     * [xyz.nekobyte.nekobox.bg.proto.LeaseBusyException] while a core runs it), only while the row under its id is still
     * that node (TailscaleProfileStore.saveEditor checks, in its transaction; "tailscale:conflict" otherwise).
     */
    fun saveTailscaleNode(target: TailscaleTarget, expectedExit: String, proposed: TailscaleBean, exitEdited: Boolean): ProxyEntity = acquireTailscaleState(listOf(target.id)).use { TailscaleProfileStore.saveEditor(target, expectedExit, proposed, exitEdited) }

    /** As above, the bean made by [merge] from the node as stored now, under the lease and in the save's transaction. */
    fun saveTailscaleNode(target: TailscaleTarget, expectedExit: String, exitEdited: Boolean, merge: (TailscaleBean) -> TailscaleBean?): ProxyEntity = acquireTailscaleState(listOf(target.id)).use { TailscaleProfileStore.saveEditor(target, expectedExit, exitEdited, merge) }

    /**
     * Deletes the Tailcat profile [id] while it is still in [groupId] and as [approved] (its settings' digest) was shown,
     * in one transaction: a restore or an edit meanwhile, which can put another profile under the id, is never deleted.
     * False when it changed or is gone.
     */
    suspend fun deleteTailcatIfUnchanged(id: Long, groupId: Long, approved: ByteArray): Boolean {
        val deleted = revokingTailcatChanges {
            ProfileDatabase.instance.runInTransaction(
                Callable { storedTailcat(id, groupId)?.digest()?.contentEquals(approved) == true && ProfileDatabase.proxyDao.deleteById(id) > 0 },
            )
        }
        if (!deleted) return false
        iterator { onRemoved(groupId, id) }
        if (ProfileDatabase.proxyDao.countByGroup(groupId) > 1) ProfileDatabase.proxyDao.compactOrder(groupId)
        return true
    }

    fun getProfile(profileId: Long): ProxyEntity? {
        if (profileId == 0L) return null
        return try {
            ProfileDatabase.proxyDao.getById(profileId)
        } catch (ex: SQLiteCantOpenDatabaseException) {
            throw IOException(ex)
        } catch (ex: SQLException) {
            Logs.w(ex)
            null
        }
    }

    /** The profiles of [profileIds] that exist; null when they could not be read. */
    fun getProfiles(profileIds: List<Long>): List<ProxyEntity>? {
        if (profileIds.isEmpty()) return listOf()
        return try {
            ProfileDatabase.proxyDao.getEntities(profileIds)
        } catch (ex: SQLiteCantOpenDatabaseException) {
            throw IOException(ex)
        } catch (ex: SQLException) {
            Logs.w(ex)
            null
        }
    }

    // postUpdate: post to listeners, don't change the DB

    suspend fun postUpdate(profileId: Long, noTraffic: Boolean = false) {
        postUpdate(getProfile(profileId) ?: return, noTraffic)
    }

    suspend fun postUpdate(profile: ProxyEntity, noTraffic: Boolean = false) {
        iterator { onUpdated(profile, noTraffic) }
    }

    suspend fun postUpdate(data: TrafficData) {
        iterator { onUpdated(data) }
    }

    suspend fun postUpdate(data: List<TrafficData>) {
        iterator { onUpdated(data) }
    }

    suspend fun createRule(rule: RuleEntity, post: Boolean = true): RuleEntity {
        rule.userOrder = ProfileDatabase.rulesDao.nextOrder() ?: 1
        rule.id = ProfileDatabase.rulesDao.createRule(rule)
        if (post) {
            ruleIterator { onAdd(rule) }
        }
        return rule
    }

    suspend fun updateRule(rule: RuleEntity) {
        ProfileDatabase.rulesDao.updateRule(rule)
        ruleIterator { onUpdated(rule) }
    }

    /** How [saveRuleToExistingTarget] ended. */
    enum class RuleSave { STORED, TARGET_GONE, TARGET_CHANGED }

    /**
     * Stores [rule], new or edited, while the profile it sends traffic to still exists (Proxy, Bypass and Block always
     * do) and, with [targetAs], still has those serialized settings, as the user confirmed them; checked in the write's
     * own transaction. Nothing is stored otherwise.
     */
    suspend fun saveRuleToExistingTarget(rule: RuleEntity, targetAs: ByteArray? = null): RuleSave {
        val created = rule.id == 0L
        val result = ProfileDatabase.instance.runInTransaction(
            Callable {
                val target = if (rule.outbound > 0L) ProfileDatabase.proxyDao.getById(rule.outbound) ?: return@Callable RuleSave.TARGET_GONE else null
                if (targetAs != null && target?.let { KryoConverters.serialize(it.requireBean()).contentEquals(targetAs) } != true) return@Callable RuleSave.TARGET_CHANGED
                if (created) {
                    rule.userOrder = ProfileDatabase.rulesDao.nextOrder() ?: 1
                    rule.id = ProfileDatabase.rulesDao.createRule(rule)
                } else {
                    ProfileDatabase.rulesDao.updateRule(rule)
                }
                RuleSave.STORED
            },
        )
        if (result == RuleSave.STORED) ruleIterator { if (created) onAdd(rule) else onUpdated(rule) }
        return result
    }

    suspend fun deleteRule(ruleId: Long) {
        ProfileDatabase.rulesDao.deleteById(ruleId)
        ruleIterator { onRemoved(ruleId) }
    }

    suspend fun deleteRules(rules: List<RuleEntity>) {
        ProfileDatabase.rulesDao.deleteRules(rules)
        ruleIterator {
            rules.forEach {
                onRemoved(it.id)
            }
        }
    }

    suspend fun getRules(): List<RuleEntity> {
        var rules = ProfileDatabase.rulesDao.allRules()
        if (rules.isEmpty() && !DataStore.rulesFirstCreate) {
            DataStore.rulesFirstCreate = true
            createRule(
                RuleEntity(
                    name = app.getString(R.string.route_opt_block_quic),
                    port = "443",
                    network = "udp",
                    outbound = -2,
                ),
            )
            createRule(
                RuleEntity(
                    name = app.getString(R.string.route_opt_block_ads),
                    domains = "geosite:category-ads-all",
                    outbound = -2,
                ),
            )
            val bypassCountries = mutableListOf("cn")
            if (Locale.getDefault().country != Locale.CHINA.country) {
                // non-Chinese users
                bypassCountries += "ir"
                bypassCountries += "ru"
            }
            for (country in bypassCountries) {
                val displayCountry = Locale("", country).displayCountry
                if (country == "cn") {
                    createRule(
                        RuleEntity(
                            name = app.getString(R.string.route_play_store, displayCountry),
                            domains = "domain:googleapis.cn\ndomain:xn--ngstr-lra8j.com\ndomain:xn--ngstr-cn-8za9o.com",
                        ),
                        false,
                    )
                }
                createRule(
                    RuleEntity(
                        name = app.getString(R.string.route_bypass_domain, displayCountry),
                        // The bundled geosite.db names the Iranian and Russian lists category-ir and category-ru.
                        domains = "geosite:" + if (country == "cn") country else "category-$country",
                        outbound = -1,
                    ),
                    false,
                )
                createRule(
                    RuleEntity(
                        name = app.getString(R.string.route_bypass_ip, displayCountry),
                        ip = "geoip:$country",
                        outbound = -1,
                    ),
                    false,
                )
            }
            rules = ProfileDatabase.rulesDao.allRules()
        }
        return rules
    }
}

/** A deletion of a Tailscale node that committed though a step after it (selection, lists, order, state) failed. */
class TailscaleDeleteIncomplete(cause: Throwable) : IllegalStateException("Tailscale node deleted; the steps after it failed.", cause)
