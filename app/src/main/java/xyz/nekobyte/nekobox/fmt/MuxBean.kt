package xyz.nekobyte.nekobox.fmt

import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import xyz.nekobyte.nekobox.SingBoxOptions.BrutalOptions
import xyz.nekobyte.nekobox.SingBoxOptions.MultiplexOptions

/** The multiplexing settings Shadowsocks and the V2Ray protocols share. */
abstract class MuxBean : AbstractBean() {
    @JvmField var enableMux: Boolean? = null

    @JvmField var muxPadding: Boolean? = null

    @JvmField var muxType: Int? = null

    @JvmField var muxConcurrency: Int? = null

    @JvmField var muxMode: Int? = null

    @JvmField var muxMaxConnections: Int? = null

    @JvmField var muxMinStreams: Int? = null

    @JvmField var muxBrutal: Boolean? = null

    @JvmField var muxBrutalUpMbps: Int? = null

    @JvmField var muxBrutalDownMbps: Int? = null

    override fun initializeDefaultValues() {
        super.initializeDefaultValues()
        enableMux = enableMux ?: false
        muxPadding = muxPadding ?: false
        muxType = muxType ?: 0
        muxConcurrency = muxConcurrency ?: 8
        muxMode = muxMode ?: 0
        muxMaxConnections = muxMaxConnections ?: 4
        muxMinStreams = muxMinStreams ?: 4
        muxBrutal = muxBrutal ?: false
        muxBrutalUpMbps = muxBrutalUpMbps ?: 100
        muxBrutalDownMbps = muxBrutalDownMbps ?: 100
    }

    protected fun writeMux(output: ByteBufferOutput) {
        output.writeBoolean(enableMux!!)
        output.writeBoolean(muxPadding!!)
        output.writeInt(muxType!!)
        output.writeInt(muxConcurrency!!)
        output.writeInt(muxMode!!)
        output.writeInt(muxMaxConnections!!)
        output.writeInt(muxMinStreams!!)
        output.writeBoolean(muxBrutal!!)
        output.writeInt(muxBrutalUpMbps!!)
        output.writeInt(muxBrutalDownMbps!!)
    }

    // Each protocol added the connection limits and then Brutal in a storage version of its own.
    protected fun readMux(input: ByteBufferInput, hasLimits: Boolean, hasBrutal: Boolean) {
        enableMux = input.readBoolean()
        muxPadding = input.readBoolean()
        muxType = input.readInt()
        muxConcurrency = input.readInt()
        if (hasLimits) {
            muxMode = input.readInt()
            muxMaxConnections = input.readInt()
            muxMinStreams = input.readInt()
        }
        if (hasBrutal) {
            muxBrutal = input.readBoolean()
            muxBrutalUpMbps = input.readInt()
            muxBrutalDownMbps = input.readInt()
        }
    }

    fun singMux() = MultiplexOptions().apply {
        enabled = enableMux
        padding = muxPadding
        protocol = when (muxType) {
            1 -> "smux"
            2 -> "yamux"
            else -> "h2mux"
        }
        // muxMode 0: max_streams mode, 1: connections mode
        if (muxMode == 1) {
            max_connections = muxMaxConnections
            min_streams = muxMinStreams
        } else {
            max_streams = muxConcurrency
        }
        if (muxBrutal == true) {
            brutal = BrutalOptions().apply {
                enabled = true
                up_mbps = muxBrutalUpMbps
                down_mbps = muxBrutalDownMbps
            }
        }
    }
}
