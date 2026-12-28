package xyz.nekobyte.nekobox.database

import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.SubscriptionUpdater
import xyz.nekobyte.nekobox.fmt.SelectionPolicy
import xyz.nekobyte.nekobox.fmt.tailscale.acquireTailscaleState
import xyz.nekobyte.nekobox.fmt.tailscale.pruneTailscaleState
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList

object GroupManager {

    interface Listener {
        suspend fun groupAdd(group: ProxyGroup)
        suspend fun groupUpdated(group: ProxyGroup)

        suspend fun groupRemoved(groupId: Long)
        suspend fun groupUpdated(groupId: Long)
        suspend fun groupProgressUpdated(groupId: Long) = Unit
    }

    interface Interface {
        suspend fun confirm(message: String): Boolean
        suspend fun alert(message: String)
        suspend fun onUpdateSuccess(
            group: ProxyGroup,
            changed: Int,
            added: List<String>,
            updated: Map<String, String>,
            deleted: List<String>,
            duplicate: List<String>,
            byUser: Boolean,
        )

        suspend fun onUpdateFailure(group: ProxyGroup, message: String)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    var userInterface: Interface? = null

    suspend fun iterator(what: suspend Listener.() -> Unit) {
        for (listener in listeners) what(listener)
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    suspend fun clearGroup(groupId: Long) {
        val selected = DataStore.selectedProxy
        val clearSelected = selected != 0L && ProfileDatabase.proxyDao.getById(selected)?.groupId == groupId
        // A refusal (a running Tailscale node) throws here and keeps the profiles and the selection.
        ProfileManager.revokingTailcatChanges { underNodeLeases(longArrayOf(groupId)) { ProfileDatabase.proxyDao.deleteAll(groupId) } }
        clearDeletedSelection(selected, clearSelected)
        iterator { groupUpdated(groupId) }
    }

    suspend fun postUpdate(group: ProxyGroup) {
        iterator { groupUpdated(group) }
    }

    suspend fun postUpdate(groupId: Long) {
        postUpdate(ProfileDatabase.groupDao.getById(groupId) ?: return)
    }

    suspend fun postProgress(groupId: Long) {
        iterator { groupProgressUpdated(groupId) }
    }

    suspend fun postReload(groupId: Long) {
        iterator { groupUpdated(groupId) }
    }

    suspend fun createGroup(group: ProxyGroup): ProxyGroup {
        group.userOrder = ProfileDatabase.groupDao.nextOrder() ?: 1
        group.id = ProfileDatabase.groupDao.createGroup(group.applyDefaultValues())
        iterator { groupAdd(group) }
        if (group.type == GroupType.SUBSCRIPTION) {
            SubscriptionUpdater.reconfigureUpdater()
        }
        return group
    }

    suspend fun updateGroup(group: ProxyGroup) {
        // Only the editor changes the policy, via the transactional overload. A proxy picker or
        // API request can still hold the group as it was before that save.
        updateGroup(group.id) { stored ->
            group.takeIf { SelectionPolicy.generation(it) == SelectionPolicy.generation(stored) }?.apply { selectionPolicy = stored.selectionPolicy }
        }
    }

    /**
     * Reads the group [groupId], changes it with [change] and writes it back in one transaction, so a write that lands
     * meanwhile is read first, never written over; listeners hear of it once committed. [change] returns null to write
     * nothing. The written group, or null when it is gone or [change] wrote nothing.
     */
    suspend fun updateGroup(groupId: Long, change: (ProxyGroup) -> ProxyGroup?): ProxyGroup? {
        val group = ProfileDatabase.instance.runInTransaction(
            Callable { ProfileDatabase.groupDao.getById(groupId)?.let(change)?.also { ProfileDatabase.groupDao.updateGroup(it) } },
        ) ?: return null
        iterator { groupUpdated(group) }
        if (group.type == GroupType.SUBSCRIPTION) {
            SubscriptionUpdater.reconfigureUpdater()
        }
        return group
    }

    suspend fun deleteGroup(groupId: Long, expectedGeneration: String? = null) = deleteGroup(groupId, expectedGeneration) { SubscriptionUpdater.reconfigureUpdater() }

    internal suspend fun deleteGroup(groupId: Long, expectedGeneration: String? = null, reconfigureUpdater: suspend () -> Unit) {
        val selected = DataStore.selectedProxy
        val clearSelected =
            selected != 0L && ProfileDatabase.proxyDao.getById(selected)?.groupId == groupId
        ProfileManager.revokingTailcatChanges {
            underNodeLeases(longArrayOf(groupId)) {
                if (expectedGeneration != null) {
                    val stored = ProfileDatabase.groupDao.getById(groupId)
                    check(stored != null && SelectionPolicy.generation(stored).orEmpty() == expectedGeneration) { app.getString(R.string.group_editor_conflict) }
                }
                ProfileDatabase.proxyDao.deleteByGroup(groupId)
                ProfileDatabase.groupDao.deleteById(groupId)
            }
        }
        clearDeletedSelection(selected, clearSelected)
        RoutingProfiles.deleteBySource(RoutingProfiles.subscriptionSource(groupId))
        pruneTailscaleState()
        iterator { groupRemoved(groupId) }
        reconfigureUpdater()
    }

    suspend fun deleteGroup(group: List<ProxyGroup>) = deleteGroup(group) { SubscriptionUpdater.reconfigureUpdater() }

    internal suspend fun deleteGroup(group: List<ProxyGroup>, reconfigureUpdater: suspend () -> Unit) {
        val ids = group.map { it.id }.toSet()
        val selected = DataStore.selectedProxy
        val clearSelected =
            selected != 0L && ProfileDatabase.proxyDao.getById(selected)?.groupId in ids
        ProfileManager.revokingTailcatChanges {
            underNodeLeases(ids.toLongArray()) {
                ProfileDatabase.proxyDao.deleteByGroup(ids.toLongArray())
                ProfileDatabase.groupDao.deleteGroup(group)
            }
        }
        clearDeletedSelection(selected, clearSelected)
        for (id in ids) RoutingProfiles.deleteBySource(RoutingProfiles.subscriptionSource(id))
        pruneTailscaleState()
        for (proxyGroup in group) iterator { groupRemoved(proxyGroup.id) }
        reconfigureUpdater()
    }

    /**
     * Runs [delete], which removes the groups [groupIds] with their profiles, or only their profiles, under the leases of
     * the Tailscale nodes in them (the other overload).
     */
    private fun underNodeLeases(groupIds: LongArray, delete: () -> Unit) = underNodeLeases({ ProfileDatabase.proxyDao.getIdsByTypeInGroups(ProxyEntity.TYPE_TAILSCALE, groupIds).toSet() }, delete)

    /**
     * Runs [delete] in one transaction under the lease of every Tailscale node it removes, which [nodes] reads, as a core
     * running one holds it, also as a chain's hop: while one runs, nothing is deleted and
     * [xyz.nekobyte.nekobox.bg.proto.LeaseBusyException] says so. A node that [nodes] finds in the transaction but not
     * before, as one moved into a group after the leases were taken, takes the leases again with it.
     */
    internal fun underNodeLeases(nodes: () -> Set<Long>, delete: () -> Unit) {
        while (true) {
            val leased = nodes()
            val deleted = (if (leased.isEmpty()) null else acquireTailscaleState(leased)).use {
                ProfileDatabase.instance.runInTransaction(Callable { (nodes() == leased).also { if (it) delete() } })
            }
            if (deleted) return
        }
    }

    internal fun clearDeletedSelection(selectedBeforeDelete: Long, selectedWasDeleted: Boolean) {
        if (selectedWasDeleted && DataStore.selectedProxy == selectedBeforeDelete) {
            DataStore.selectedProxy = 0L
        }
    }
}
