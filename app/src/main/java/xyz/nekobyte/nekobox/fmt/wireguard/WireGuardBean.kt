package xyz.nekobyte.nekobox.fmt.wireguard

import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import xyz.nekobyte.nekobox.fmt.KryoConverters

class WireGuardBean : BaseWireGuardBean() {
    override fun serialize(output: ByteBufferOutput) {
        // Profiles without version 3 fields keep the version 2 bytes: stored blobs stay stable,
        // and so does the byte-based equality subscription updates compare profiles with.
        val version3 = usesPeerFields()
        output.writeInt(if (version3) 3 else 2)
        super.serialize(output)
        if (version3) writePeerFields(output)
    }

    override fun deserialize(input: ByteBufferInput) {
        val version = input.readInt()
        super.deserialize(input)
        if (version >= 3) readPeerFields(input)
    }

    override fun clone(): WireGuardBean = KryoConverters.deserialize(WireGuardBean(), KryoConverters.serialize(this))
}
