package xyz.nekobyte.nekobox.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TailcatGateReceiverTest {
    @Test
    fun parentEnvironmentControlFailsUnlessEveryVariableWouldBeInheritedWithItsValue() {
        val expected = mapOf("HTTPS_PROXY" to "http://127.0.0.1:9", "TS_DEBUG" to "1")
        requireInherited(expected, expected + ("PATH" to "/system/bin"))
        assertThrows(IllegalStateException::class.java) { requireInherited(expected, mapOf("HTTPS_PROXY" to "http://127.0.0.1:9")) }
        // A name present with an older value proves nothing about setenv.
        val stale = assertThrows(IllegalStateException::class.java) {
            requireInherited(expected, mapOf("HTTPS_PROXY" to "http://127.0.0.1:9", "TS_DEBUG" to "0"))
        }
        assertFalse(stale.message!!.contains("127.0.0.1"))
        // An empty control is no control.
        assertThrows(IllegalStateException::class.java) { requireInherited(emptyMap(), mapOf("PATH" to "/system/bin")) }
    }

    @Test
    fun eachProtectRequestHasOneRecordedOutcome() {
        var asked = false
        assertEquals("silent", protectOutcome(relay = false, fds = 1) { error("silent mode never protects") })
        assertEquals("refused", protectOutcome(relay = true, fds = 2) { error("two descriptors are refused unread") })
        assertEquals("refused", protectOutcome(relay = true, fds = 1) { false.also { asked = true } })
        assertEquals("protected", protectOutcome(relay = true, fds = 1) { true })
        assertTrue(asked)
    }
}
