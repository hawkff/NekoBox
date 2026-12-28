package xyz.nekobyte.nekobox.proxy.config

import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import com.google.gson.JsonObject
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.internal.InternalBean
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.utils.JavaUtil

class ConfigBean : InternalBean() {
    @JvmField
    var type: Int? = null

    @JvmField
    var config: String? = null

    override fun initializeDefaultValues() {
        super.initializeDefaultValues()
        type = type ?: 0
        config = config ?: ""
    }

    override fun serialize(output: ByteBufferOutput) {
        output.writeInt(0)
        super.serialize(output)
        output.writeInt(type!!)
        output.writeString(config)
    }

    override fun deserialize(input: ByteBufferInput) {
        val version = input.readInt()
        super.deserialize(input)
        type = input.readInt()
        config = input.readString()
    }

    override fun displayName(): String {
        if (!name.isNullOrBlank()) {
            return name!!
        } else {
            return ("Custom " + kotlin.math.abs(hashCode()))
        }
    }

    fun displayType(): String {
        if (type == 0) return app.getString(R.string.sing_box_config)
        val fallback = if (type == 2) "Xray JSON" else app.getString(R.string.sing_box_outbound)
        if (config.isNullOrBlank() || (type != 1 && type != 2)) return fallback
        return try {
            val json = JavaUtil.gson.fromJson(config, JsonObject::class.java) ?: return fallback
            if (type == 2) {
                val outbound = json.getAsJsonArray("outbounds")?.singleOrNull()?.asJsonObject ?: json
                when (outbound.get("protocol")?.asString) {
                    "vless" -> ProtocolTemplate.XRAY_VLESS.title
                    "vmess" -> "Xray VMess"
                    "trojan" -> "Xray Trojan"
                    else -> fallback
                }
            } else {
                val protocol = json.get("type")?.asString ?: return fallback
                ProtocolTemplate.entries.firstOrNull { it.singBoxType == protocol }?.title ?: "$protocol (sing-box)"
            }
        } catch (_: Exception) {
            fallback
        }
    }

    override fun clone(): ConfigBean = KryoConverters.deserialize(ConfigBean(), KryoConverters.serialize(this))
}
