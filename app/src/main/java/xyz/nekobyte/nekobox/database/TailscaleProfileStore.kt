package xyz.nekobyte.nekobox.database

import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleBean
import java.util.concurrent.Callable

/** Synchronous, off-main, field-only saves. No native work belongs in these transactions. */
internal object TailscaleProfileStore {
    fun read(profileId: Long): ProxyEntity = ProfileDatabase.proxyDao.getById(profileId)
        ?.takeIf { it.type == ProxyEntity.TYPE_TAILSCALE && it.tailscaleBean != null }
        ?: error("tailscale:conflict")

    fun compareAndSetExit(profileId: Long, expectedIdentity: String, expectedExit: String, newExit: String): ProxyEntity = compareAndSetRuntimeExit(profileId, expectedIdentity, expectedExit, newExit, null)

    internal fun compareAndSetRuntimeExit(
        profileId: Long,
        expectedIdentity: String,
        expectedExit: String,
        newExit: String,
        runtimeBean: TailscaleBean?,
    ): ProxyEntity = ProfileDatabase.instance.runInTransaction(
        Callable {
            val current = read(profileId)
            check(current.uuid == expectedIdentity && current.tailscaleBean!!.exitNode.orEmpty() == expectedExit) { "tailscale:conflict" }
            if (runtimeBean != null) check(sameRuntime(current.tailscaleBean!!, runtimeBean)) { "tailscale:conflict" }
            write(current, current.tailscaleBean!!.clone().apply { exitNode = newExit })
        },
    )

    fun saveEditor(
        profileId: Long,
        expectedIdentity: String,
        expectedExit: String,
        proposedBean: TailscaleBean,
        exitEdited: Boolean,
    ): ProxyEntity = ProfileDatabase.instance.runInTransaction(
        Callable {
            val current = read(profileId)
            check(current.uuid == expectedIdentity) { "tailscale:conflict" }
            val savedExit = current.tailscaleBean!!.exitNode.orEmpty()
            check(!exitEdited || savedExit == expectedExit) { "tailscale:conflict" }
            write(current, proposedBean.clone().apply { if (!exitEdited) exitNode = savedExit })
        },
    )

    /** The editor's save into [target]: only while the row under its id is still that node, its group included. */
    fun saveEditor(target: TailscaleTarget, expectedExit: String, proposedBean: TailscaleBean, exitEdited: Boolean): ProxyEntity = ProfileDatabase.instance.runInTransaction(
        Callable {
            check(target.matches(ProfileDatabase.proxyDao.getById(target.id))) { "tailscale:conflict" }
            saveEditor(target.id, target.marker, expectedExit, proposedBean, exitEdited)
        },
    )

    /**
     * The editor's save into [target] of the bean [merge] makes from the node as stored now, inside the same transaction;
     * [merge] returns null when the form and the row changed the same setting differently, and nothing is written.
     */
    fun saveEditor(target: TailscaleTarget, expectedExit: String, exitEdited: Boolean, merge: (TailscaleBean) -> TailscaleBean?): ProxyEntity = ProfileDatabase.instance.runInTransaction(
        Callable {
            check(target.matches(ProfileDatabase.proxyDao.getById(target.id))) { "tailscale:conflict" }
            val proposed = merge(read(target.id).tailscaleBean!!) ?: error("tailscale:conflict")
            saveEditor(target.id, target.marker, expectedExit, proposed, exitEdited)
        },
    )

    internal fun sameRuntime(a: TailscaleBean, b: TailscaleBean): Boolean = a.clone().apply {
        exitNode = ""
        name = ""
    } == b.clone().apply {
        exitNode = ""
        name = ""
    }

    private fun write(current: ProxyEntity, bean: TailscaleBean): ProxyEntity {
        check(ProfileDatabase.proxyDao.updateTailscaleBean(current.id, current.uuid, bean) == 1) { "tailscale:conflict" }
        return read(current.id)
    }
}
