package xyz.nekobyte.nekobox.ui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.fakes.RoboMenuItem
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.utils.PackageCache

/** The app picker of a caller that passes its own list: what it starts from, keeps and returns. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppListActivityTest {
    private val app = RuntimeEnvironment.getApplication()
    private val intent = Intent(app, AppListActivity::class.java).putExtra(AppListActivity.EXTRA_PACKAGES, "com.example.ssh")

    @Before
    fun setUp() {
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(app).declareComponentUnbindable(ComponentName(app, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
    }

    // A new process: the app's package list is read in the background at start, and not yet there.
    private fun freshProcess() = PackageCache::class.java.getDeclaredField("installedPackages").run {
        isAccessible = true
        set(null, null)
    }

    private fun returned(activity: AppListActivity) = shadowOf(activity).resultIntent?.getStringExtra(AppListActivity.EXTRA_PACKAGES)

    @Test
    fun aPickerRestoredInANewProcessStartsBeforeThePackageListAndKeepsItsSelection() {
        freshProcess()
        val first = Robolectric.buildActivity(AppListActivity::class.java, intent).setup()
        val state = Bundle()
        first.saveInstanceState(state).pause().stop().destroy()

        freshProcess()
        val restored = Robolectric.buildActivity(AppListActivity::class.java, intent).setup(state)
        assertEquals("com.example.ssh", returned(restored.get()))
        restored.pause().stop().destroy()
    }

    // A paste with a line that is no package name, such as an address from a copied profile list, changes nothing.
    @Test
    fun aPasteWithALineThatIsNoPackageChangesNothing() {
        val marker = "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)
        val picker = Robolectric.buildActivity(AppListActivity::class.java, intent).setup()
        NekoBox.trySetPrimaryClip("false\ncom.example.term\n$marker")
        picker.get().onOptionsItemSelected(RoboMenuItem(R.id.action_import_clipboard))
        val state = Bundle()
        picker.saveInstanceState(state)
        assertEquals("com.example.ssh", state.getString(AppListActivity.EXTRA_PACKAGES))
        assertNotEquals(true, returned(picker.get())?.contains(marker))
        assertFalse(state.toString().contains(marker))

        // A list of package names is taken.
        NekoBox.trySetPrimaryClip("false\ncom.example.term\n com.example.ssh ")
        picker.get().onOptionsItemSelected(RoboMenuItem(R.id.action_import_clipboard))
        assertEquals("com.example.term\ncom.example.ssh", returned(picker.get()))
        picker.pause().stop().destroy()
    }
}
