package xyz.nekobyte.nekobox.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.nekobyte.nekobox.bg.BaseService.State

/** Split tunneling's pending Apply through sequences of writes, Applies and the service's states. */
class ApplyPendingTest {
    private fun ApplyPending.applyAll() = applying()?.let(::applied)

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
        applied(covered!!)
        assertFalse(pending)
    }

    // Written while the reload's service connects again, a change stays pending once it is connected; the user's stop
    // after that clears it.
    @Test
    fun aWriteWhileTheReloadReconnectsStaysPending() = with(ApplyPending()) {
        service(State.Connected)
        written()
        applyAll()
        service(State.Stopped)
        service(State.Connecting)
        written()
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

    // The reload's restart is canceled: a second Stopped, not the restart's Connected, is a real stop and clears all.
    @Test
    fun aCanceledRestartClears() = with(ApplyPending()) {
        service(State.Connected)
        written()
        applyAll()
        service(State.Stopped)
        service(State.Connecting)
        written()
        assertTrue(pending)
        service(State.Stopped)
        assertFalse(pending)
        // No reload left: the next start and stop are the user's.
        service(State.Connected)
        written()
        service(State.Stopped)
        assertFalse(pending)
    }

    // A write that lands after the stop (as the local API's may, racing it) marks nothing: the next start reads it.
    @Test
    fun aWriteAfterTheStopIsNotPending() = with(ApplyPending()) {
        service(State.Connected)
        service(State.Stopped)
        written()
        assertFalse(pending)
        service(State.Connected)
        assertFalse(pending)
    }

    // Apply with the service already stopped starts no reload: the next start offers nothing, and its stop is the user's.
    @Test
    fun anApplyAfterTheStopStartsNoReload() = with(ApplyPending()) {
        service(State.Connected)
        written()
        service(State.Stopped)
        assertNull(applying())
        service(State.Connecting)
        service(State.Connected)
        assertFalse(pending)
        written()
        service(State.Stopped)
        assertFalse(pending)
    }
}
