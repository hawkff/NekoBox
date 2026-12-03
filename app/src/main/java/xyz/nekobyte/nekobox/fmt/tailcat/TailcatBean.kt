package xyz.nekobyte.nekobox.fmt.tailcat

import android.os.Parcelable
import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.Serializable
import java.security.MessageDigest

/**
 * A computer that runs `tailcat serve`, reached by the apps in [apps] under the name `server.tailcat`. There is no
 * server to dial: the address names the peer and its relays, so serverAddress and serverPort keep their defaults, are
 * not stored, and only exist to satisfy AbstractBean. Reaches the database only through [TailcatIngest.normalize].
 */
class TailcatBean : AbstractBean() {
    // The peer's tailcat address (tc...): whoever has it can connect to the computer.
    @JvmField
    var address: String? = null

    // This device's key (privkey:...), or empty for a new key in each sidecar run.
    @JvmField
    var clientPrivateKey: String? = null

    // nodekey:..., always derived from clientPrivateKey by the bundled sidecar; empty without a key.
    @JvmField
    var clientPublicKey: String? = null

    // Relay list URL; empty for tailcat's default list.
    @JvmField
    var derpMapUrl: String? = null

    @JvmField
    var exitNode: Boolean? = null

    // DNS server behind the exit node, an IP literal; empty for the sidecar's default.
    @JvmField
    var exitDns: String? = null

    // Package names of the apps that may use the profile; empty turns the profile off.
    @JvmField
    var apps: List<String>? = null

    override fun initializeDefaultValues() {
        super.initializeDefaultValues()
        address = address ?: ""
        clientPrivateKey = clientPrivateKey ?: ""
        clientPublicKey = clientPublicKey ?: ""
        derpMapUrl = derpMapUrl ?: ""
        exitNode = exitNode ?: false
        exitDns = exitDns ?: ""
        apps = apps ?: mutableListOf()
    }

    override fun displayAddress() = SERVER_NAME

    /** A SHA-256 of these settings as stored: tells whether they changed without keeping the address or the key. */
    fun digest(): ByteArray = MessageDigest.getInstance("SHA-256").digest(KryoConverters.serialize(this))

    // The base class prints every field, the address and the key included.
    override fun toString() = "TailcatBean"

    override fun serialize(output: ByteBufferOutput) {
        output.writeInt(0)
        output.writeString(address)
        output.writeString(clientPrivateKey)
        output.writeString(clientPublicKey)
        output.writeString(derpMapUrl)
        output.writeBoolean(exitNode!!)
        output.writeString(exitDns)
        output.writeInt(apps!!.size)
        for (app in apps!!) output.writeString(app)
    }

    override fun deserialize(input: ByteBufferInput) {
        input.readInt()
        address = input.readString()
        clientPrivateKey = input.readString()
        clientPublicKey = input.readString()
        derpMapUrl = input.readString()
        exitNode = input.readBoolean()
        exitDns = input.readString()
        // Not preallocated: a link's count is untrusted, and a wrong one runs out of bytes instead of memory.
        apps = ArrayList<String>().apply { repeat(input.readInt()) { add(input.readString()) } }
    }

    override fun canICMPing() = false

    override fun canTCPing() = false

    override fun canMapping() = false

    override fun clone(): TailcatBean = KryoConverters.deserialize(TailcatBean(), KryoConverters.serialize(this))

    // The device key and the app list are this device's grants: they never leave it, and never come with a link.
    override fun forSharing(): TailcatBean = cloneForNewProfile()

    override fun cloneForNewProfile(): TailcatBean = clone().apply { dropGrants() }

    // A subscription refresh keeps the grants; the refresh itself drops them when the address changes.
    override fun keepLocalSettings(from: AbstractBean) {
        if (from !is TailcatBean) return
        clientPrivateKey = from.clientPrivateKey
        clientPublicKey = from.clientPublicKey
        apps = from.apps?.toMutableList()
    }

    fun hasGrants() = !clientPrivateKey.isNullOrEmpty() || !apps.isNullOrEmpty()

    fun dropGrants() {
        clientPrivateKey = ""
        clientPublicKey = ""
        apps = mutableListOf()
    }

    companion object {
        const val SERVER_NAME = "server.tailcat"

        @JvmField
        val CREATOR: Parcelable.Creator<TailcatBean> = object : Serializable.CREATOR<TailcatBean>() {
            override fun newInstance() = TailcatBean()
            override fun newArray(size: Int): Array<TailcatBean?> = arrayOfNulls(size)
        }
    }
}
