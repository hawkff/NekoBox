package xyz.nekobyte.nekobox

import org.junit.Assert.assertEquals
import org.junit.Test
import xyz.nekobyte.nekobox.bg.BaseService.State
import xyz.nekobyte.nekobox.bg.NamedProfile
import xyz.nekobyte.nekobox.bg.namedProfile
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean

/** A shortcut or a service start naming a Tailcat profile is refused and leaves the service as it is. */
class QuickToggleShortcutTest {
    private val socks = ProxyEntity(id = 5).putBean(SOCKSBean().apply { initializeDefaultValues() })
    private val tailcat = ProxyEntity(id = 7).putBean(TailcatBean().apply { initializeDefaultValues() })

    @Test
    fun aNamedProfileIsNoneOneToSelectOrRefused() {
        assertEquals(NamedProfile.NONE, namedProfile(-1L, null))
        assertEquals(NamedProfile.NONE, namedProfile(0L, null))
        // Gone: as if none were named.
        assertEquals(NamedProfile.NONE, namedProfile(9L, null))
        assertEquals(NamedProfile.SELECT, namedProfile(5L, socks))
        assertEquals(NamedProfile.REFUSE, namedProfile(7L, tailcat))
    }

    @Test
    fun automaticProtectionResumesTheSelectedOrNamedServerButNeverTailcat() {
        fun action(named: NamedProfile, id: Long) = shortcutAction(State.Connected, named, id, 5L, localProtection = true)
        assertEquals(ShortcutAction.RESUME, action(NamedProfile.NONE, -1L))
        assertEquals(ShortcutAction.RESUME, action(NamedProfile.NONE, 9L))
        assertEquals(ShortcutAction.RESUME, action(NamedProfile.SELECT, 5L))
        assertEquals(ShortcutAction.RESUME, action(NamedProfile.SELECT, 6L))
        assertEquals(ShortcutAction.REFUSE, action(NamedProfile.REFUSE, 7L))
        assertEquals(ShortcutAction.NONE, shortcutAction(State.Stopping, NamedProfile.SELECT, 6L, 5L, localProtection = true))
    }

    @Test
    fun aRefusedProfileNeitherStopsNorStartsAnything() {
        for (state in State.entries) assertEquals(ShortcutAction.REFUSE, shortcutAction(state, NamedProfile.REFUSE, 7L, 5L))
        // An omitted or gone profile still toggles the current one.
        assertEquals(ShortcutAction.TOGGLE, shortcutAction(State.Connected, NamedProfile.NONE, -1L, 5L))
        assertEquals(ShortcutAction.START, shortcutAction(State.Stopped, NamedProfile.NONE, -1L, 5L))
        assertEquals(ShortcutAction.TOGGLE, shortcutAction(State.Connected, NamedProfile.SELECT, 5L, 5L))
        assertEquals(ShortcutAction.SWITCH, shortcutAction(State.Connected, NamedProfile.SELECT, 6L, 5L))
        assertEquals(ShortcutAction.START, shortcutAction(State.Stopped, NamedProfile.SELECT, 6L, 5L))
    }
}
