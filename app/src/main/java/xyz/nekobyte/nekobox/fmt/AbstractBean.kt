package xyz.nekobyte.nekobox.fmt

import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import xyz.nekobyte.nekobox.ktx.byteBuffer
import xyz.nekobyte.nekobox.ktx.unwrapIPV6Host
import xyz.nekobyte.nekobox.ktx.wrapIPV6Host
import xyz.nekobyte.nekobox.utils.JavaUtil
import java.io.ByteArrayOutputStream

abstract class AbstractBean : Serializable() {
    @JvmField var serverAddress: String? = null

    @JvmField var serverPort: Int? = null

    @JvmField var name: String? = null

    @JvmField var customOutboundJson: String? = null

    @JvmField var customConfigJson: String? = null

    @JvmField @Transient
    var finalAddress: String? = null

    @JvmField @Transient
    var finalPort = 0

    open fun displayName(): String = name?.takeIf { it.isNotBlank() } ?: displayAddress()
    open fun displayAddress(): String = "${serverAddress!!.wrapIPV6Host()}:$serverPort"
    open fun network() = "tcp,udp"
    open fun canICMPing() = true
    open fun canTCPing() = true
    open fun canMapping() = true

    override fun initializeDefaultValues() {
        serverAddress = serverAddress?.takeIf { it.isNotBlank() }?.unwrapIPV6Host() ?: "127.0.0.1"
        serverPort = serverPort ?: 1080
        name = name ?: ""
        finalAddress = serverAddress
        finalPort = serverPort!!
        customOutboundJson = customOutboundJson ?: ""
        customConfigJson = customConfigJson ?: ""
    }

    override fun serializeToBuffer(output: ByteBufferOutput) = serializeToBuffer(output, withName = true)

    private fun serializeToBuffer(output: ByteBufferOutput, withName: Boolean) {
        serialize(output)
        output.writeInt(1)
        if (withName) output.writeString(name)
        output.writeString(customOutboundJson)
        output.writeString(customConfigJson)
    }

    // What equality compares, and a path's fingerprint: every stored field but the name. It leaves the bean as it is,
    // so a bean compared or hashed on one thread can be stored on another.
    internal fun settings(): ByteArray {
        val bytes = ByteArrayOutputStream()
        bytes.byteBuffer().use { buffer ->
            serializeToBuffer(buffer, withName = false)
            buffer.flush()
        }
        return bytes.toByteArray()
    }

    override fun deserializeFromBuffer(input: ByteBufferInput) {
        deserialize(input)
        input.readInt()
        name = input.readString()
        customOutboundJson = input.readString()
        customConfigJson = input.readString()
    }

    open fun serialize(output: ByteBufferOutput) {
        output.writeString(serverAddress)
        output.writeInt(serverPort!!)
    }

    open fun deserialize(input: ByteBufferInput) {
        serverAddress = input.readString()
        serverPort = input.readInt()
    }

    abstract fun clone(): AbstractBean

    /** What a share link carries, and what an incoming link may bring: by default everything. */
    open fun forSharing(): AbstractBean = this

    /** The settings of a new profile copied from this one. */
    open fun cloneForNewProfile(): AbstractBean = clone()

    /**
     * Copies the settings the user owns from [from], the stored profile this bean refreshes, so a
     * subscription update keeps them. Everything else belongs to the provider; by default nothing
     * is local.
     */
    open fun keepLocalSettings(from: AbstractBean) {}

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AbstractBean || javaClass != other.javaClass) return false
        return settings().contentEquals(other.settings())
    }

    override fun hashCode() = settings().contentHashCode()

    override fun toString() = "${javaClass.simpleName} ${JavaUtil.gson.toJson(this)}"
}
