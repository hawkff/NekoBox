package xyz.nekobyte.nekobox.ui

import android.app.Application
import android.os.Parcel
import androidx.core.os.BundleCompat
import androidx.core.os.bundleOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.api.ApiUi
import xyz.nekobyte.nekobox.ui.Destination.About
import xyz.nekobyte.nekobox.ui.Destination.Backup
import xyz.nekobyte.nekobox.ui.Destination.Connections
import xyz.nekobyte.nekobox.ui.Destination.Diagnostics
import xyz.nekobyte.nekobox.ui.Destination.Dns
import xyz.nekobyte.nekobox.ui.Destination.Firewall
import xyz.nekobyte.nekobox.ui.Destination.Groups
import xyz.nekobyte.nekobox.ui.Destination.Home
import xyz.nekobyte.nekobox.ui.Destination.LocalApi
import xyz.nekobyte.nekobox.ui.Destination.Logs
import xyz.nekobyte.nekobox.ui.Destination.Nebula
import xyz.nekobyte.nekobox.ui.Destination.Proxies
import xyz.nekobyte.nekobox.ui.Destination.Routing
import xyz.nekobyte.nekobox.ui.Destination.Settings
import xyz.nekobyte.nekobox.ui.Destination.Tailcat
import xyz.nekobyte.nekobox.ui.Destination.Tailscale

/** The main window's back stack rules: the drawer replaces all but Home, screens inside push, Back's precedence, names. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DestinationTest {
    private val all = listOf(Home, Proxies, Groups, Routing, Dns, Firewall, Tailscale, Tailcat, Nebula, Diagnostics, Connections, Logs, Backup, Settings, LocalApi, About)

    @Test
    fun aDrawerDestinationSitsOnHomeAndAScreenInsidePushesOnItsParent() {
        assertEquals(listOf(Home), stackOf(Home))
        for (top in listOf(Proxies, Groups, Routing, Dns, Firewall, Tailscale, Tailcat, Nebula, Diagnostics, Backup, Settings, About)) {
            assertEquals(listOf(Home, top), stackOf(top))
        }
        assertEquals(listOf(Home, Diagnostics, Connections), stackOf(Connections))
        assertEquals(listOf(Home, Diagnostics, Logs), stackOf(Logs))
        assertEquals(listOf(Home, Settings, LocalApi), stackOf(LocalApi))
        assertEquals(listOf(Home, Routing), stackOf(uiNavigateDestinations.getValue("routes")))
    }

    @Test
    fun everyUiNavigateNameOpensAScreen() {
        // API.md's names (plan 2.1): the old ones keep working, tools now opens Diagnostics.
        val names = listOf(
            "profiles", "groups", "proxies", "routes", "dns", "firewall", "tailscale", "nebula", "settings", "connections", "tools", "logs",
            "assets", "routing", "automation", "sharing", "apps", "tailcat", "backup", "diagnostics",
        )
        for (name in names) assertTrue(name, name in uiNavigateDestinations || name in ApiUi.activities)
        assertEquals(names.toSet(), uiNavigateDestinations.keys + ApiUi.activities.keys)
        assertSame(Diagnostics, uiNavigateDestinations["tools"])
        assertSame(Dns, uiNavigateDestinations["dns"])
        assertEquals(listOf(Home, Diagnostics, Logs), stackOf(uiNavigateDestinations.getValue("logs")))
        assertEquals(listOf(Home, Diagnostics, Connections), stackOf(uiNavigateDestinations.getValue("connections")))
    }

    @Test
    fun backClosesTheDrawerThenTheScreensStateThenPopsThenLeaves() {
        assertEquals(BackStep.DRAWER, backStepOf(drawerOpen = true, screenHasStep = true, stackSize = 3))
        assertEquals(BackStep.DRAWER, backStepOf(drawerOpen = true, screenHasStep = false, stackSize = 1))
        assertEquals(BackStep.SCREEN, backStepOf(drawerOpen = false, screenHasStep = true, stackSize = 1))
        assertEquals(BackStep.SCREEN, backStepOf(drawerOpen = false, screenHasStep = true, stackSize = 2))
        assertEquals(BackStep.POP, backStepOf(drawerOpen = false, screenHasStep = false, stackSize = 2))
        assertEquals(BackStep.LEAVE, backStepOf(drawerOpen = false, screenHasStep = false, stackSize = 1))
    }

    @Test
    fun theBackStackSurvivesTheSavedStateAndEachScreenHasItsOwnHolder() {
        val parcel = Parcel.obtain()
        try {
            bundleOf("stack" to ArrayList(all)).writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            val bundle = parcel.readBundle(javaClass.classLoader)!!
            assertEquals(all, BundleCompat.getParcelableArrayList(bundle, "stack", Destination::class.java))
        } finally {
            parcel.recycle()
        }
        assertEquals(all.size, all.map { it.containerId }.toSet().size)
        assertEquals(all.size, all.map { it.toString() }.toSet().size)
    }
}
