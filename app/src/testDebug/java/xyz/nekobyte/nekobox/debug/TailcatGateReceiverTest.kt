package xyz.nekobyte.nekobox.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TailcatGateReceiverTest {
    @Test
    fun parentEnvironmentControlFailsUnlessEveryVariableWouldBeInherited() {
        val names = setOf("HTTPS_PROXY", "TS_DEBUG")
        requireInherited(names, mapOf("HTTPS_PROXY" to "http://127.0.0.1:9", "TS_DEBUG" to "1", "PATH" to "/system/bin"))
        assertThrows(IllegalStateException::class.java) { requireInherited(names, mapOf("HTTPS_PROXY" to "x")) }
        assertThrows(IllegalStateException::class.java) { requireInherited(names, emptyMap()) }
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
