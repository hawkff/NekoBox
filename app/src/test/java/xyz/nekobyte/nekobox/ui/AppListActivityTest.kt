package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.CompoundButton
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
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

    @After
    fun tearDown() {
        AppListActivity.beforeLoad = {}
    }

    // An installed app that uses the network, as the picker lists them.
    private fun install(packageName: String, uid: Int) = shadowOf(app.packageManager).installPackage(
        PackageInfo().apply {
            this.packageName = packageName
            requestedPermissions = arrayOf(Manifest.permission.INTERNET)
            applicationInfo = ApplicationInfo().apply {
                this.packageName = packageName
                this.uid = uid
            }
        },
    )

    // Holds the picker's load until the returned gate opens.
    private fun holdLoad() = CompletableDeferred<Unit>().also { gate -> AppListActivity.beforeLoad = { gate.await() } }

    // The rows once the load has published them, laid out.
    private fun rows(picker: AppListActivity): List<View> {
        val list = picker.findViewById<RecyclerView>(R.id.list)
        val deadline = System.currentTimeMillis() + 10_000
        while ((list.adapter?.itemCount ?: 0) == 0) {
            check(System.currentTimeMillis() < deadline) { "the apps never loaded" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
        list.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.EXACTLY))
        list.layout(0, 0, 1080, 2000)
        return (0 until list.childCount).map(list::getChildAt)
    }

    private fun row(picker: AppListActivity, packageName: String) = rows(picker).single { it.findViewById<TextView>(R.id.desc).text.startsWith(packageName) }

    private fun lines(text: String?) = text.orEmpty().lines().filter { it.isNotEmpty() }.toSet()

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

    // A paste while the apps load is what the rows show once loaded: a row tap afterwards keeps the pasted apps.
    @Test
    fun aPasteWhileTheAppsLoadSurvivesARowTap() {
        install("com.example.ssh", 10100)
        install("com.example.term", 10101)
        install("com.example.mail", 10102)
        val gate = holdLoad()
        val picker = Robolectric.buildActivity(AppListActivity::class.java, intent).setup()
        NekoBox.trySetPrimaryClip("false\ncom.example.term")
        picker.get().onOptionsItemSelected(RoboMenuItem(R.id.action_import_clipboard))
        gate.complete(Unit)
        row(picker.get(), "com.example.mail").performClick()
        assertEquals(setOf("com.example.term", "com.example.mail"), lines(returned(picker.get())))
        picker.pause().stop().destroy()
    }

    // A tap changes only the tapped app's names: a listed package without a row, as one pasted, stays.
    @Test
    fun aTapKeepsAListedPackageThatIsNotInstalled() {
        install("com.example.ssh", 10100)
        val picker = Robolectric.buildActivity(AppListActivity::class.java, Intent(app, AppListActivity::class.java).putExtra(AppListActivity.EXTRA_PACKAGES, "com.example.absent")).setup()
        row(picker.get(), "com.example.ssh").performClick()
        assertEquals("com.example.absent\ncom.example.ssh", returned(picker.get()))
        row(picker.get(), "com.example.ssh").performClick()
        assertEquals("com.example.absent", returned(picker.get()))
        picker.pause().stop().destroy()
    }

    // A Tailcat profile's picker leaves out the system package android, which its save refuses; the route picker lists it.
    @Test
    fun aTailcatPickerLeavesOutAndroid() {
        install("android", 1000)
        install("com.example.ssh", 10100)
        fun listed(extra: Boolean) = Robolectric.buildActivity(AppListActivity::class.java, Intent(app, AppListActivity::class.java).putExtra(AppListActivity.EXTRA_PACKAGES, "").putExtra(AppListActivity.EXTRA_APPS_ONLY, extra)).setup().let { picker ->
            rows(picker.get()).map { it.findViewById<TextView>(R.id.desc).text.toString().substringBefore(" ") }.toSet().also { picker.pause().stop().destroy() }
        }
        val route = listed(extra = false)
        val tailcat = listed(extra = true)
        assertTrue("android" in route && "com.example.ssh" in route)
        assertTrue("android" !in tailcat && "com.example.ssh" in tailcat)
    }

    // A Clear while the apps load stays cleared once they show.
    @Test
    fun aClearWhileTheAppsLoadStaysCleared() {
        install("com.example.ssh", 10100)
        install("com.example.term", 10101)
        val gate = holdLoad()
        val picker = Robolectric.buildActivity(AppListActivity::class.java, intent).setup()
        picker.get().onOptionsItemSelected(RoboMenuItem(R.id.action_clear_selections))
        gate.complete(Unit)
        assertTrue(rows(picker.get()).none { it.findViewById<CompoundButton>(R.id.itemcheck).isChecked })
        assertEquals("", returned(picker.get()))
        picker.pause().stop().destroy()
    }

    // A list with the system package "android", as the picker copies it, comes back whole; Tailcat's grants still refuse
    // a name without a dot.
    @Test
    fun aCopiedListWithAndroidComesBack() {
        val picker = Robolectric.buildActivity(AppListActivity::class.java, Intent(app, AppListActivity::class.java).putExtra(AppListActivity.EXTRA_PACKAGES, "android\ncom.example.ssh")).setup()
        picker.get().onOptionsItemSelected(RoboMenuItem(R.id.action_export_clipboard))
        assertEquals("false\nandroid\ncom.example.ssh", NekoBox.getClipboardText())
        picker.get().onOptionsItemSelected(RoboMenuItem(R.id.action_clear_selections))
        assertEquals("", returned(picker.get()))
        picker.get().onOptionsItemSelected(RoboMenuItem(R.id.action_import_clipboard))
        assertEquals("android\ncom.example.ssh", returned(picker.get()))
        assertFalse(PackageCache.isPackageName("android"))
        picker.pause().stop().destroy()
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
