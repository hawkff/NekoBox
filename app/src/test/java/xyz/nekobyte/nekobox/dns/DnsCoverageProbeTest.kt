package xyz.nekobyte.nekobox.dns

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.bg.BaseService
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.lang.reflect.Proxy

class DnsCoverageProbeTest {
    @Test
    fun onlyAConnectedUnrevokedFilterCanAnswer() {
        var state = BaseService.State.Connected
        var revoked = false
        var revision: String? = null
        val service = Proxy.newProxyInstance(INekoBoxService::class.java.classLoader, arrayOf(INekoBoxService::class.java)) { _, method, _ ->
            when (method.name) {
                "getRevoked" -> revoked
                "getState" -> state.ordinal
                "getDnsListRevision" -> revision
                else -> error(method.name)
            }
        } as INekoBoxService
        assertEquals(false, service.runningFilter())
        revision = ""
        assertEquals(true, service.runningFilter())
        revoked = true
        assertNull(service.runningFilter())
        revoked = false
        for (other in BaseService.State.entries.filterNot { it.connected }) {
            state = other
            assertNull(service.runningFilter())
        }
    }

    @Test
    fun freshAbsoluteQuestionMatchesOnlyItsOwnReply() {
        val name = coverageProbeName()
        val next = coverageProbeName()
        assertTrue(name.matches(Regex("[0-9a-f]{32}\\.probe\\.nekobox\\.invalid\\.")))
        assertNotEquals(name, next)
        val reply = answer(name)
        val question = coverageQuestion(name)
        assertArrayEquals(byteArrayOf(1, 0, 0, 1, 0, 0, 0, 0, 0, 0), question.copyOfRange(2, 12))
        assertArrayEquals(reply.copyOfRange(12, reply.size - 13 - "nekobox-filter/1".length), question.copyOfRange(12, question.size))
        assertTrue(coverageAnswer(name, reply, 0))
        assertTrue(coverageAnswer(name, answer(name, compressed = false), 0))
        assertFalse(coverageAnswer(next, reply, 0))
        assertFalse(coverageAnswer(name, reply, 3))
        for (size in reply.indices) assertFalse("length $size", coverageAnswer(name, reply.copyOf(size), 0))
    }

    @Test
    fun markerAloneDoesNotProveCapture() {
        val name = coverageProbeName()
        val reply = answer(name)
        val owner = reply.size - 2 - 10 - 1 - "nekobox-filter/1".length
        // QR, TC, rcode, counts, question type/class, owner pointer, answer type/class, lengths, marker.
        val mutations = listOf(
            2 to 1, 2 to 0x83, 3 to 3, 5 to 2, 7 to 0, 9 to 1, 11 to 1, owner - 3 to 1, owner - 1 to 3,
            owner + 1 to 13, owner + 3 to 1, owner + 5 to 3, owner + 11 to 5, owner + 12 to 5, reply.lastIndex to 0,
        )
        for ((index, value) in mutations) {
            val modified = reply.clone().apply { this[index] = value.toByte() }
            assertFalse("byte $index", coverageAnswer(name, modified, 0))
        }
        assertFalse(coverageAnswer(name, reply + 0.toByte(), 0))
    }

    private fun answer(name: String, compressed: Boolean = true): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            fun question() {
                for (part in name.dropLast(1).split('.')) {
                    out.writeByte(part.length)
                    out.writeBytes(part)
                }
                out.writeByte(0)
            }
            out.writeShort(1234)
            out.writeShort(0x8180)
            out.writeShort(1)
            out.writeShort(1)
            out.writeInt(0)
            question()
            out.writeShort(16)
            out.writeShort(1)
            if (compressed) out.writeShort(0xc00c) else question()
            out.writeShort(16)
            out.writeShort(1)
            out.writeInt(0)
            val marker = "nekobox-filter/1"
            out.writeShort(marker.length + 1)
            out.writeByte(marker.length)
            out.writeBytes(marker)
        }
        return bytes.toByteArray()
    }
}
