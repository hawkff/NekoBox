package xyz.nekobyte.nekobox.bg

import android.service.quicksettings.Tile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService.State
import xyz.nekobyte.nekobox.dns.DnsMode

class TileServiceTest {
    @Test
    fun idleShowsAsOff_insteadOfThrowingInTheServiceProcess() {
        assertEquals(TileLook(R.drawable.ic_service_idle, Tile.STATE_INACTIVE, R.string.off), tileLook(State.Idle))
        assertEquals(tileLook(State.Stopped), tileLook(State.Idle))
    }

    @Test
    fun automaticProtectionShowsAnInactiveServerAndDirectTraffic() {
        assertEquals(TileLook(R.drawable.ic_service_idle, Tile.STATE_INACTIVE, R.string.dns_protection_active), tileLook(State.Connected, localProtection = true))
        assertEquals(tileLook(State.Stopping), tileLook(State.Stopping, localProtection = true))
    }

    @Test
    fun protectionRetryKeepsItsConnectTapAcrossBindingAndUnlock() {
        val retry = tileLook(State.Connecting, localProtection = true)
        assertEquals(TileLook(R.drawable.ic_service_busy, Tile.STATE_INACTIVE, R.string.connecting), retry)
        val tap = requireNotNull(profileTileTap(retry.tileState, localProtection = true))
        assertTrue(tap.matches(DnsMode.PROFILE, State.Connecting, true))
        assertTrue(tap.matches(DnsMode.PROFILE, State.Connected, true))
        assertFalse(tap.matches(DnsMode.PROFILE, State.Connected, false))
        assertFalse(tap.matches(DnsMode.PROFILE, State.Stopped, false))
        val oldDisconnect = requireNotNull(profileTileTap(Tile.STATE_ACTIVE, localProtection = true))
        assertFalse(oldDisconnect.matches(DnsMode.PROFILE, State.Connecting, true))
    }

    @Test
    fun waitingForUnlockOrBindingCannotReverseATap() {
        val resume = TileTap(DnsMode.PROFILE, State.Connected, localProtection = true)
        assertTrue(resume.matches(DnsMode.PROFILE, State.Connected, true))
        assertFalse(resume.matches(DnsMode.FULL_LOCAL, State.Connected, false))
        assertFalse(resume.matches(DnsMode.PROFILE, State.Connected, false))
        val disconnect = TileTap(DnsMode.PROFILE, State.Connected, localProtection = false)
        assertFalse(disconnect.matches(DnsMode.PROFILE, State.Connected, true))
        assertFalse(disconnect.matches(DnsMode.PROFILE, State.Stopped, false))
        assertFalse(TileTap(DnsMode.PROFILE, State.Stopped, false).matches(DnsMode.PROFILE, State.Connected, false))
        assertTrue(TileTap(DnsMode.PROFILE, State.Connecting, false).matches(DnsMode.PROFILE, State.Connected, false))
    }

    @Test
    fun everyStateHasALook() {
        assertEquals(TileLook(R.drawable.ic_service_busy, Tile.STATE_ACTIVE, R.string.connecting), tileLook(State.Connecting))
        // Connected, the subtitle names the profile.
        assertEquals(TileLook(R.drawable.ic_service_active, Tile.STATE_ACTIVE, null), tileLook(State.Connected))
        assertEquals(TileLook(R.drawable.ic_service_busy, Tile.STATE_UNAVAILABLE, R.string.stopping), tileLook(State.Stopping))
    }
}
