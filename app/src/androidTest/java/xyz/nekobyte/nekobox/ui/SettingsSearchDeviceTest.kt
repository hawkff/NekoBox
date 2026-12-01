package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.graphics.Rect
import android.os.Build
import android.widget.TextView
import androidx.appcompat.widget.SearchView
import androidx.core.view.children
import androidx.preference.PreferenceGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R

/**
 * The search on the Settings hub finds a setting by its title, and its result opens the page at that setting. Closing
 * the search returns to the hub as it was.
 */
@RunWith(AndroidJUnit4::class)
class SettingsSearchDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun aResultOpensItsPageWithTheSettingInView() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.displayFragmentWithId(R.id.nav_settings) }
            settle()
            scenario.onActivity { activity ->
                searchView(activity).apply {
                    isIconified = false
                    setQuery("zzqx", false)
                }
            }
            settle()
            // The last setting of its page, so the page has to scroll to it.
            lateinit var title: String
            scenario.onActivity { activity ->
                assertEquals(activity.getString(R.string.settings_search_no_results), results(activity).preferenceScreen.getPreference(0).title)
                title = activity.getString(R.string.gps_spoofing_lookup)
                searchView(activity).setQuery(title.uppercase(), false)
            }
            settle()
            scenario.onActivity { activity ->
                val results = results(activity)
                assertEquals(title, results.preferenceScreen.getPreference(0).title)
                results.listView.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
            }
            // The row that flashes, for a second, is the setting's own.
            var flashed: CharSequence? = null
            for (attempt in 1..20) {
                Thread.sleep(50)
                scenario.onActivity { activity -> flashed = flashedRowTitle(activity) }
                if (flashed != null) break
            }
            assertEquals(title, flashed?.toString())
            settle()
            scenario.onActivity { activity ->
                val settings = activity.currentScreen() as SettingsFragment
                assertTrue("the search stays open", searchView(activity).isIconified)
                assertFalse("a page shows the search", settings.toolbar.menu.findItem(R.id.action_search).isVisible)
                assertEquals(1, settings.childFragmentManager.backStackEntryCount)
                assertEquals(activity.getString(R.string.settings_protection), settings.toolbar.title)
                val page = settings.childFragmentManager.findFragmentById(R.id.settings) as SettingsPreferenceFragment
                val position = (page.listView.adapter as PreferenceGroup.PreferencePositionCallback).getPreferenceAdapterPosition(Key.GPS_LOOKUP_URL)
                val row = page.listView.findViewHolderForAdapterPosition(position)?.itemView
                val shown = Rect()
                assertTrue("the setting is not in view", row != null && row.getGlobalVisibleRect(shown) && shown.height() == row.height)
            }
        }
    }

    @Test
    fun clearingTheSearchKeepsTheHubInPlaceAndAPageOpenedWhileItIsOpenTakesOneBack() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.displayFragmentWithId(R.id.nav_settings) }
            settle()
            lateinit var hub: SettingsPreferenceFragment
            scenario.onActivity { activity ->
                hub = settings(activity).childFragmentManager.findFragmentById(R.id.settings) as SettingsPreferenceFragment
                hub.listView.scrollToPosition(hub.listView.adapter!!.itemCount - 1)
            }
            settle()
            var offset = 0
            scenario.onActivity { activity ->
                offset = hub.listView.computeVerticalScrollOffset()
                // A screen tall enough for every hub row has nothing to scroll; otherwise the hub is scrolled now.
                val scrollable = hub.listView.canScrollVertically(1) || hub.listView.canScrollVertically(-1)
                assertTrue("the hub did not scroll", offset > 0 || !scrollable)
                searchView(activity).apply {
                    isIconified = false
                    setQuery("dns", false)
                }
            }
            settle()
            scenario.onActivity { activity -> searchView(activity).setQuery("", false) }
            settle()
            scenario.onActivity { activity ->
                assertSame("the hub was rebuilt", hub, settings(activity).childFragmentManager.findFragmentById(R.id.settings))
                assertEquals("the hub lost its place", offset, hub.listView.computeVerticalScrollOffset())
                // The search is still open, blank, when a hub row opens its page.
                assertFalse(searchView(activity).isIconified)
                hub.listView.findViewHolderForAdapterPosition(hub.listView.adapter!!.itemCount - 1)!!.itemView.performClick()
            }
            settle()
            scenario.onActivity { activity ->
                assertEquals(1, settings(activity).childFragmentManager.backStackEntryCount)
                activity.onBackPressedDispatcher.onBackPressed()
            }
            settle()
            scenario.onActivity { activity ->
                assertEquals("one Back did not return to the hub", 0, settings(activity).childFragmentManager.backStackEntryCount)
                assertTrue("the search stays open", searchView(activity).isIconified)
            }
        }
    }

    private fun flashedRowTitle(activity: MainActivity): CharSequence? {
        val page = settings(activity).childFragmentManager.findFragmentById(R.id.settings) as? SettingsPreferenceFragment ?: return null
        return page.listView.children.firstOrNull { it.isPressed }?.findViewById<TextView>(android.R.id.title)?.text
    }

    private fun settings(activity: MainActivity) = activity.currentScreen() as SettingsFragment

    private fun searchView(activity: MainActivity) = (activity.currentScreen() as SettingsFragment).toolbar.menu.findItem(R.id.action_search).actionView as SearchView

    private fun results(activity: MainActivity) = (activity.currentScreen() as SettingsFragment).childFragmentManager.findFragmentById(R.id.settings) as SettingsSearchFragment

    private fun settle() {
        instrumentation.waitForIdleSync()
        Thread.sleep(1200)
    }
}
