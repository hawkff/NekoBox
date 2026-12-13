package xyz.nekobyte.nekobox.fmt

import com.esotericsoftware.kryo.io.ByteBufferOutput
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

class AnyTlsTuicSerializationTest {
    private fun profile(version: Int, fields: ByteBufferOutput.() -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream()
        ByteBufferOutput(bytes).use {
            it.writeInt(version)
            it.writeString("proxy.example")
            it.writeInt(443)
            it.fields()
            // AbstractBean's trailer must still start at the next byte.
            it.writeInt(1)
            it.writeString("profile")
            it.writeString("outbound")
            it.writeString("config")
        }
        return bytes.toByteArray()
    }

    private fun checkTrailer(bean: AbstractBean) {
        assertEquals("profile", bean.name)
        assertEquals("outbound", bean.customOutboundJson)
        assertEquals("config", bean.customConfigJson)
    }

    @Test
    fun anyTlsReadsVersionsZeroAndOneAndKeepsTheVersionOneLayout() {
        for (version in 0..1) {
            for (config in listOf("", "stored ECH config")) {
                val bytes = profile(version) {
                    writeString("password")
                    writeString("inner.example")
                    writeString("h2")
                    writeString("certificate")
                    writeString("chrome")
                    writeBoolean(false)
                    writeString(config)
                    if (version == 1) {
                        writeString("")
                        writeString("")
                    }
                }
                val bean = KryoConverters.anyTLSDeserialize(bytes)!!
                assertEquals(config.isNotEmpty(), bean.enableECH)
                assertEquals(config, bean.echConfig)
                assertEquals("chrome", bean.utlsFingerprint)
                checkTrailer(bean)
                if (version == 1) assertArrayEquals(bytes, KryoConverters.serialize(bean))

                // Automatic ECH or an explicitly disabled config needs the version 2 switch.
                bean.enableECH = config.isEmpty()
                val copy = bean.clone()
                assertEquals(bean.enableECH, copy.enableECH)
                assertEquals(config, copy.echConfig)
                checkTrailer(copy)
            }
        }
    }

    @Test
    fun tuicReadsVersionsZeroToTwoAndKeepsTheVersionTwoLayout() {
        for (version in 0..2) {
            val bytes = profile(version) {
                writeString("token")
                writeString("ca")
                writeString("native")
                writeString("cubic")
                writeString("h3")
                writeBoolean(false)
                writeBoolean(true)
                writeInt(1350)
                writeString("inner.example")
                if (version >= 1) {
                    writeBoolean(true)
                    writeBoolean(false)
                }
                if (version >= 2) {
                    writeString("custom")
                    writeInt(5)
                    writeString("uuid")
                }
            }
            val bean = KryoConverters.tuicDeserialize(bytes)!!
            assertEquals(false, bean.enableECH)
            assertEquals("", bean.echConfig)
            assertEquals(version >= 1, bean.fastConnect)
            assertEquals(if (version < 2) 4 else 5, bean.protocolVersion)
            checkTrailer(bean)
            if (version < 2) continue
            assertArrayEquals(bytes, KryoConverters.serialize(bean))
            for (enabled in listOf(true, false)) {
                bean.enableECH = enabled
                bean.echConfig = "stored ECH config"
                val copy = bean.clone()
                assertEquals(enabled, copy.enableECH)
                assertEquals(bean.echConfig, copy.echConfig)
                assertEquals("uuid", copy.uuid)
                assertEquals("custom", copy.customJSON)
                checkTrailer(copy)
            }
        }
    }
}
