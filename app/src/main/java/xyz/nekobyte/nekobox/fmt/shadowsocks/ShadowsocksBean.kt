package xyz.nekobyte.nekobox.fmt.shadowsocks

import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.MuxBean

class ShadowsocksBean : MuxBean() {
    @JvmField
    var method: String? = null

    @JvmField
    var password: String? = null

    @JvmField
    var plugin: String? = null

    @JvmField
    var sUoT: Boolean? = null

    override fun initializeDefaultValues() {
        super.initializeDefaultValues()
        if (method.isNullOrBlank()) {
            method = "aes-256-gcm"
        }
        method = method ?: ""
        password = password ?: ""
        plugin = plugin ?: ""
        sUoT = sUoT ?: false
    }

    override fun serialize(output: ByteBufferOutput) {
        output.writeInt(5)
        super.serialize(output)
        output.writeString(method)
        output.writeString(password)
        output.writeString(plugin)
        output.writeBoolean(sUoT!!)
        writeMux(output)
    }

    override fun deserialize(input: ByteBufferInput) {
        val version = input.readInt()
        super.deserialize(input)
        method = input.readString()
        password = input.readString()
        plugin = input.readString()
        sUoT = input.readBoolean()
        if (version >= 3) readMux(input, hasLimits = version >= 4, hasBrutal = version >= 5)
    }

    override fun clone(): ShadowsocksBean = KryoConverters.deserialize(ShadowsocksBean(), KryoConverters.serialize(this))
}
