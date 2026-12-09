package xyz.nekobyte.nekobox.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.nekobyte.nekobox.bg.BaseService.State

/** Split tunneling's pending Apply through sequences of writes, Applies and the service's states. */
class ApplyPendingTest {
    private fun ApplyPending.applyAll() = applied(applying())

    // Applied while still connecting: that connection's Connected is not the reload's, and a write after it stays
    // pending through the reload's stop and reconnect.
    @Test
    fun aWriteAfterAnApplyWhileConnectingStaysPendingThroughTheReload() = with(ApplyPending()) {
        service(State.Connecting)
        written()
        applyAll()
        assertFalse(pending)
        service(State.Connected)
        written()
        service(State.Stopped)
        service(State.Connected)
        assertTrue(pending)
    }

    @Test
    fun aReloadWithNoNewWriteClears() = with(ApplyPending()) {
        service(State.Connected)
        written()
        val covered = applying()
        service(State.Stopped)
        assertFalse(pending)
        service(State.Connected)
        applied(covered)
        assertFalse(pending)
    }

    // Written while the reload's service is down, a change stays pending once it is connected; the user's stop after
    // that clears it.
    @Test
    fun aWriteBetweenTheReloadsStopAndConnectStaysPending() = with(ApplyPending()) {
        service(State.Connected)
        written()
        applyAll()
        service(State.Stopped)
        written()
        service(State.Connecting)
        service(State.Connected)
        assertTrue(pending)
        service(State.Stopped)
        assertFalse(pending)
    }

    @Test
    fun aUserStopClears() = with(ApplyPending()) {
        service(State.Connected)
        written()
        assertTrue(pending)
        service(State.Stopped)
        assertFalse(pending)
    }
}
