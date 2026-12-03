package xyz.nekobyte.nekobox.ui

import android.app.Application
import android.content.ComponentName
import android.os.Bundle
import android.os.Looper
import android.widget.Switch
import androidx.fragment.app.FragmentActivity
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv

// Settings > Routing's app row: the switch only toggles, the row body opens the app list.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TwoTargetSwitchPreferenceTest {
    private lateinit var controller: ActivityController<FragmentActivity>
    private lateinit var activity: FragmentActivity
    private lateinit var fragment: SettingsPreferenceFragment

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(application).declareComponentUnbindable(ComponentName(application, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        DataStore.proxyApps = false
        DataStore.individual = ""
        controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        activity = controller.get().apply { setTheme(R.style.Theme_NekoBox) }
        fragment = SettingsPreferenceFragment().apply {
            arguments = Bundle().apply { putString(PreferenceFragmentCompat.ARG_PREFERENCE_ROOT, "screen_route") }
        }
        activity.supportFragmentManager.beginTransaction().add(android.R.id.content, fragment).commitNow()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.pause().stop().destroy()
    }

    private val row get() = fragment.findPreference<TwoTargetSwitchPreference>(Key.PROXY_APPS)!!

    private fun switch(): Switch {
        val position = (fragment.listView.adapter as PreferenceGroup.PreferencePositionCallback).getPreferenceAdapterPosition(Key.PROXY_APPS)
        val item = fragment.listView.findViewHolderForAdapterPosition(position)!!.itemView
        return item.findViewById(android.R.id.switch_widget)
    }

    private fun openedPicker() = shadowOf(activity).nextStartedActivity?.component?.className == AppManagerActivity::class.java.name

    @Test
    fun theBodyOpensTheListAndLeavesTheSwitchAlone() {
        row.performClick()
        assertTrue(openedPicker())
        assertFalse(row.isChecked)
        assertFalse(DataStore.proxyApps)
    }

    @Test
    fun theSwitchTurnsItOnAndOffAndOpensTheListOnlyWhenNoAppIsChosen() {
        assertEquals(row.title, switch().contentDescription)
        assertTrue(switch().isClickable)
        switch().performClick()
        assertTrue(DataStore.proxyApps)
        assertTrue(openedPicker())
        switch().performClick()
        assertFalse(DataStore.proxyApps)
        assertFalse(switch().isChecked)
        assertNull(shadowOf(activity).nextStartedActivity)
        DataStore.individual = "com.example.browser"
        switch().performClick()
        assertTrue(DataStore.proxyApps)
        assertNull(shadowOf(activity).nextStartedActivity)
    }
}
