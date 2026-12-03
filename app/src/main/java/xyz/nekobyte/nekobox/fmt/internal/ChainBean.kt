package xyz.nekobyte.nekobox.fmt.internal

import android.os.Parcelable
import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.Serializable
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.proxy.config.ConfigBean

// A Tailcat profile is built on its own, only for its apps: nothing dials through it.
internal fun ProxyEntity.isUsableChainHop() = canBuild() && requireBean().let { (it !is ConfigBean || it.type != 0) && it !is TailcatBean }

/** Why this profile cannot be a hop of a chain, nor a group's first hop or exit; null when it can. */
internal fun ProxyEntity.chainHopRefusal(): String? = if (isUsableChainHop()) {
    null
} else {
    app.getString(if (requireBean() is TailcatBean) R.string.tailcat_chain_hop else R.string.chain_hop_unsupported, displayName())
}

/**
 * Hops of [entity] in dial order: the first hop is dialed directly, the last hop reaches the
 * destination. Nested chains are inlined in their own order. A chain without hops, a hop whose
 * profile was deleted or cannot be dialed, or a chain that contains itself fails with a readable
 * message instead of silently shortening the chain.
 */
fun chainHops(entity: ProxyEntity, visiting: MutableSet<Long> = linkedSetOf()): List<ProxyEntity> {
    val bean = entity.requireBean()
    if (bean !is ChainBean) {
        // A full custom config replaces the generated config as a whole; inlined as one outbound
        // the core rejects it.
        entity.chainHopRefusal()?.let { throw IllegalArgumentException(it) }
        return listOf(entity)
    }
    require(visiting.add(entity.id)) { app.getString(R.string.chain_circular, entity.displayName()) }
    val ids = bean.proxies.orEmpty()
    require(ids.isNotEmpty()) { app.getString(R.string.chain_no_hops, entity.displayName()) }
    val byId = ProfileDatabase.proxyDao.getEntities(ids).associateBy { it.id }
    val hops = ids.flatMap { id ->
        val hop = requireNotNull(byId[id]) { app.getString(R.string.chain_missing_hop, entity.displayName()) }
        chainHops(hop, visiting)
    }
    visiting.remove(entity.id)
    return hops
}

/** Whether [entity] is [profileId] or contains it at any nesting depth. */
fun chainContains(entity: ProxyEntity, profileId: Long, visited: MutableSet<Long> = hashSetOf()): Boolean {
    if (entity.id == profileId) return true
    val bean = entity.requireBean() as? ChainBean ?: return false
    if (!visited.add(entity.id)) return false
    return ProfileDatabase.proxyDao.getEntities(bean.proxies.orEmpty()).any { chainContains(it, profileId, visited) }
}

class ChainBean : InternalBean() {
    @JvmField
    var proxies: List<Long>? = null

    override fun displayName(): String {
        if (!name.isNullOrBlank()) {
            return name!!
        } else {
            return ("Chain " + kotlin.math.abs(hashCode()))
        }
    }

    override fun initializeDefaultValues() {
        super.initializeDefaultValues()
        name = name ?: ""
        proxies = proxies ?: mutableListOf()
    }

    override fun serialize(output: ByteBufferOutput) {
        output.writeInt(1)
        output.writeInt(proxies!!.size)
        for (proxy in proxies!!) {
            output.writeLong(proxy)
        }
    }

    override fun deserialize(input: ByteBufferInput) {
        val version = input.readInt()
        if (version < 1) {
            input.readString()
            input.readInt()
        }
        val length = input.readInt()
        val decoded = mutableListOf<Long>()
        proxies = decoded
        repeat(length) {
            decoded.add(input.readLong())
        }
    }

    override fun clone(): ChainBean = KryoConverters.deserialize(ChainBean(), KryoConverters.serialize(this))

    companion object {
        @JvmField
        val CREATOR: Parcelable.Creator<ChainBean> = object : Serializable.CREATOR<ChainBean>() {
            override fun newInstance() = ChainBean()
            override fun newArray(size: Int): Array<ChainBean?> = arrayOfNulls(size)
        }
    }
}
