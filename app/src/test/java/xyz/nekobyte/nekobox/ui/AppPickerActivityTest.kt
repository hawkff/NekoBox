package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ui.compose.APP_ROW
import xyz.nekobyte.nekobox.ui.compose.beforeAppsLoad
import xyz.nekobyte.nekobox.utils.PackageCache

/** The app picker of a caller that passes its own list: what it starts from, keeps and returns. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppPickerActivityTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = RuntimeEnvironment.getApplication()
    private val intent = AppPickerActivity.intent(app, "com.example.ssh")

    @Before
    fun setUp() {
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(app).declareComponentUnbindable(ComponentName(app, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        DataStore.liquidGlass = false
    }

    @After
    fun tearDown() {
        beforeAppsLoad = {}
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

    private fun open(intent: Intent, state: Bundle? = null): ActivityController<AppPickerActivity> = Robolectric.buildActivity(AppPickerActivity::class.java, intent).run { if (state == null) setup() else setup(state) }

    // Holds the picker's load until the returned gate opens.
    private fun holdLoad() = CompletableDeferred<Unit>().also { gate -> beforeAppsLoad = { gate.await() } }

    private val rows = hasTestTag(APP_ROW)

    // The row of an app, once the load has published the rows.
    private fun row(packageName: String, uid: Int) = hasText("$packageName ($uid)") and rows

    private fun awaitRows() = compose.waitUntil(10_000) { compose.onAllNodes(rows).fetchSemanticsNodes().isNotEmpty() }

    private fun menu(item: Int) {
        compose.onNodeWithContentDescription(app.getString(R.string.more_options)).performClick()
        compose.onNodeWithText(app.getString(item)).performClick()
        compose.waitForIdle()
    }

    private fun lines(text: String?) = text.orEmpty().lines().filter { it.isNotEmpty() }.toSet()

    // A new process: the app's package list is read in the background at start, and not yet there.
    private fun freshProcess() = PackageCache::class.java.getDeclaredField("installedPackages").run {
        isAccessible = true
        set(null, null)
    }

    private fun returned(activity: AppPickerActivity) = shadowOf(activity).resultIntent?.getStringExtra(AppPickerActivity.EXTRA_PACKAGES)

    @Test
    fun aPickerRestoredInANewProcessStartsBeforeThePackageListAndKeepsItsSelection() {
        freshProcess()
        val first = open(intent)
        val state = Bundle()
        first.saveInstanceState(state).pause().stop().destroy()

        freshProcess()
        val restored = open(intent, state)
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
        val picker = open(intent)
        NekoBox.trySetPrimaryClip("false\ncom.example.term")
        menu(R.string.action_import)
        gate.complete(Unit)
        awaitRows()
        compose.onNode(row("com.example.mail", 10102)).performClick()
        assertEquals(setOf("com.example.term", "com.example.mail"), lines(returned(picker.get())))
        picker.pause().stop().destroy()
    }

    // A tap changes only the tapped app's names: a listed package without a row, as one pasted, stays.
    @Test
    fun aTapKeepsAListedPackageThatIsNotInstalled() {
        install("com.example.ssh", 10100)
        val picker = open(AppPickerActivity.intent(app, "com.example.absent"))
        awaitRows()
        compose.onNode(row("com.example.ssh", 10100)).performClick()
        assertEquals("com.example.absent\ncom.example.ssh", returned(picker.get()))
        compose.onNode(row("com.example.ssh", 10100)).performClick()
        assertEquals("com.example.absent", returned(picker.get()))
        picker.pause().stop().destroy()
    }

    // Apps of one UID go in or out together.
    @Test
    fun appsOfOneUidGoInTogether() {
        install("com.example.shared.one", 10200)
        install("com.example.shared.two", 10200)
        val picker = open(AppPickerActivity.intent(app, ""))
        awaitRows()
        compose.onNode(row("com.example.shared.one", 10200)).performClick()
        assertEquals(setOf("com.example.shared.one", "com.example.shared.two"), lines(returned(picker.get())))
        compose.onNode(row("com.example.shared.two", 10200)).assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
        picker.pause().stop().destroy()
    }

    // A Tailcat profile's picker leaves out the system package android, which its save refuses; the route picker lists it.
    @Test
    fun aTailcatPickerLeavesOutAndroid() {
        install("android", 1000)
        install("com.example.ssh", 10100)
        fun listed(appsOnly: Boolean): Set<String> {
            val picker = open(AppPickerActivity.intent(app, "", appsOnly))
            awaitRows()
            // System apps show too, as android is one where the system says so.
            if (compose.onAllNodes(row("android", 1000)).fetchSemanticsNodes().isEmpty()) compose.onNodeWithText(app.getString(R.string.show_system_apps)).performClick()
            val names = listOf("android" to 1000, "com.example.ssh" to 10100).filter { (name, uid) -> compose.onAllNodes(row(name, uid)).fetchSemanticsNodes().isNotEmpty() }.map { it.first }.toSet()
            picker.pause().stop().destroy()
            return names
        }
        val route = listed(appsOnly = false)
        val tailcat = listed(appsOnly = true)
        assertTrue("android" in route && "com.example.ssh" in route)
        assertTrue("android" !in tailcat && "com.example.ssh" in tailcat)
    }

    // A Clear while the apps load stays cleared once they show.
    @Test
    fun aClearWhileTheAppsLoadStaysCleared() {
        install("com.example.ssh", 10100)
        install("com.example.term", 10101)
        val gate = holdLoad()
        val picker = open(intent)
        menu(R.string.clear_selections)
        gate.complete(Unit)
        awaitRows()
        assertTrue(compose.onAllNodes(rows and SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On)).fetchSemanticsNodes().isEmpty())
        assertEquals("", returned(picker.get()))
        picker.pause().stop().destroy()
    }

    // With no app read, Invert leaves the list as it was: nothing is answered.
    @Test
    fun invertWithNoAppReadKeepsTheList() {
        val picker = open(intent)
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(app.getString(R.string.app_list_permission_denied))).fetchSemanticsNodes().isNotEmpty() }
        menu(R.string.invert_selections)
        assertEquals(null, returned(picker.get()))
        val state = Bundle()
        picker.pause().stop().saveInstanceState(state)
        assertEquals("com.example.ssh", state.getString(AppPickerActivity.EXTRA_PACKAGES))
        picker.destroy()
    }

    // The hardware Menu key opens the picker's menu.
    @Test
    fun theMenuKeyOpensTheMenu() {
        val picker = open(intent)
        picker.get().onKeyUp(KeyEvent.KEYCODE_MENU, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU))
        compose.onNodeWithText(app.getString(R.string.clear_selections)).assertExists()
        picker.pause().stop().destroy()
    }

    // Invert on an empty list chooses every app; Invert again and Clear choose none.
    @Test
    fun invertChoosesAllAndClearNone() {
        install("com.example.ssh", 10100)
        install("com.example.term", 10101)
        val picker = open(AppPickerActivity.intent(app, ""))
        awaitRows()
        menu(R.string.invert_selections)
        assertEquals(setOf("com.example.ssh", "com.example.term"), lines(returned(picker.get())))
        menu(R.string.clear_selections)
        assertEquals("", returned(picker.get()))
        picker.pause().stop().destroy()
    }

    // A list with the system package "android", as the picker copies it, comes back whole; Tailcat's grants still refuse
    // a name without a dot.
    @Test
    fun aCopiedListWithAndroidComesBack() {
        val picker = open(AppPickerActivity.intent(app, "android\ncom.example.ssh"))
        menu(R.string.action_export_clipboard)
        assertEquals("false\nandroid\ncom.example.ssh", NekoBox.getClipboardText())
        menu(R.string.clear_selections)
        assertEquals("", returned(picker.get()))
        menu(R.string.action_import)
        assertEquals("android\ncom.example.ssh", returned(picker.get()))
        assertFalse(PackageCache.isPackageName("android"))
        picker.pause().stop().destroy()
    }

    // A paste with a line that is no package name, such as an address from a copied profile list, changes nothing.
    @Test
    fun aPasteWithALineThatIsNoPackageChangesNothing() {
        val marker = "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)
        val picker = open(intent)
        NekoBox.trySetPrimaryClip("false\ncom.example.term\n$marker")
        menu(R.string.action_import)
        val state = Bundle()
        // Saved as Android saves it, once the screen has stopped; then shown again.
        picker.pause().stop().saveInstanceState(state).start().resume()
        assertEquals("com.example.ssh", state.getString(AppPickerActivity.EXTRA_PACKAGES))
        assertNotEquals(true, returned(picker.get())?.contains(marker))
        assertFalse(state.toString().contains(marker))

        // Nor does a single line that is no copied list: its first line is no mode.
        NekoBox.trySetPrimaryClip("com.example.term")
        menu(R.string.action_import)
        assertEquals(null, returned(picker.get()))

        // A list of package names is taken.
        NekoBox.trySetPrimaryClip("false\ncom.example.term\n com.example.ssh ")
        menu(R.string.action_import)
        assertEquals("com.example.term\ncom.example.ssh", returned(picker.get()))
        picker.pause().stop().destroy()
    }

    // Without a list of its own the picker edits the editors' draft and returns nothing.
    @Test
    fun withoutAListThePickerEditsTheDraft() {
        install("com.example.ssh", 10100)
        DataStore.routePackages = "com.example.absent"
        val picker = open(AppPickerActivity.intent(app))
        awaitRows()
        compose.onNode(row("com.example.ssh", 10100) and hasClickAction()).performClick()
        assertEquals("com.example.absent\ncom.example.ssh", DataStore.routePackages)
        assertEquals(null, returned(picker.get()))
        picker.pause().stop().destroy()
    }
}
