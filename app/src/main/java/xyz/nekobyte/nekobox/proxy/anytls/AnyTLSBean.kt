package xyz.nekobyte.nekobox.proxy.anytls

import android.os.Parcelable
import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.Serializable
import xyz.nekobyte.nekobox.fmt.canonicalEchConfig

class AnyTLSBean : AbstractBean() {
    @JvmField
    var password: String? = null

    @JvmField
    var sni: String? = null

    @JvmField
    var alpn: String? = null

    @JvmField
    var certificates: String? = null

    @JvmField
    var utlsFingerprint: String? = null

    @JvmField
    var allowInsecure: Boolean? = null

    @JvmField
    var enableECH: Boolean? = null

    @JvmField
    var echConfig: String? = null

    @JvmField
    var realityPubKey: String? = null

    @JvmField
    var realityShortId: String? = null

    override fun initializeDefaultValues() {
        super.initializeDefaultValues()
        password = password ?: ""
        sni = sni ?: ""
        alpn = alpn ?: ""
        certificates = certificates ?: ""
        utlsFingerprint = utlsFingerprint ?: ""
        allowInsecure = allowInsecure ?: false
        enableECH = enableECH ?: !echConfig.isNullOrBlank()
        echConfig = echConfig ?: ""
        realityPubKey = realityPubKey ?: ""
        realityShortId = realityShortId ?: ""
    }

    override fun serialize(output: ByteBufferOutput) {
        // Versions 0 and 1 inferred ECH from the config. Only automatic or paused ECH needs a switch.
        val inferredEch = !echConfig.isNullOrBlank()
        val enabled = enableECH ?: inferredEch
        val version = if (enabled == inferredEch) 1 else 2
        output.writeInt(version)
        super.serialize(output)
        output.writeString(password)
        output.writeString(sni)
        output.writeString(alpn)
        output.writeString(certificates)
        output.writeString(utlsFingerprint)
        output.writeBoolean(allowInsecure!!)
        output.writeString(echConfig)
        output.writeString(realityPubKey)
        output.writeString(realityShortId)
        if (version >= 2) output.writeBoolean(enabled)
    }

    override fun deserialize(input: ByteBufferInput) {
        val version = input.readInt()
        super.deserialize(input)
        password = input.readString()
        sni = input.readString()
        alpn = input.readString()
        certificates = input.readString()
        utlsFingerprint = input.readString()
        allowInsecure = input.readBoolean()
        echConfig = input.readString()
        if (version >= 1) {
            realityPubKey = input.readString()
            realityShortId = input.readString()
        } else {
            realityPubKey = ""
            realityShortId = ""
        }
        enableECH = if (version >= 2) input.readBoolean() else !echConfig.isNullOrBlank()
    }

    override fun forSharing(): AnyTLSBean {
        if (enableECH == true) {
            requireEchCompatible()
            if (!echConfig.isNullOrBlank()) canonicalEchConfig(echConfig)
        }
        return this
    }

    override fun clone(): AnyTLSBean = KryoConverters.deserialize(AnyTLSBean(), KryoConverters.serialize(this))

    companion object {
        @JvmField
        val CREATOR: Parcelable.Creator<AnyTLSBean> = object : Serializable.CREATOR<AnyTLSBean>() {
            override fun newInstance() = AnyTLSBean()
            override fun newArray(size: Int): Array<AnyTLSBean?> = arrayOfNulls(size)
        }
    }
}
