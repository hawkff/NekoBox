package xyz.nekobyte.nekobox.ui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.widget.TextView
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import xyz.nekobyte.nekobox.Action
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ui.compose.EDITOR_MORE

/**
 * The group editor's Save writes only what was changed in it over the group as stored now, refuses when a setting it
 * changed was changed elsewhere too, and leaves a running VPN to Apply.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GroupSettingsSaveTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private var controller: ActivityController<GroupSettingsActivity>? = null
    private val name get() = hasText(app.getString(R.string.group_name)) and hasSetTextAction()

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(application).declareComponentUnbindable(ComponentName(application, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
    }

    @After
    fun tearDown() {
        controller?.takeIf { !it.get().isDestroyed }?.pause()?.stop()?.destroy()
        DataStore.serviceState = BaseService.State.Idle
        ServiceReload.reset()
    }

    private fun open(id: Long, shown: String): GroupSettingsActivity {
        controller?.takeIf { !it.get().isDestroyed }?.pause()?.stop()?.destroy()
        val intent = Intent(RuntimeEnvironment.getApplication(), GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, id)
        return Robolectric.buildActivity(GroupSettingsActivity::class.java, intent).setup().also { controller = it }.get().also {
            compose.waitUntil(10_000) { compose.onAllNodes(name and hasText(shown)).fetchSemanticsNodes().isNotEmpty() }
        }
    }

    private fun save() = compose.onNode(hasContentDescription(app.getString(R.string.apply)) and hasClickAction()).performClick()

    private fun group(id: Long) = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.getById(id) }!!

    private fun change(id: Long, block: ProxyGroup.() -> Unit) = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.updateGroup(ProfileDatabase.groupDao.getById(id)!!.apply(block)) }

    @Test
    fun saveWritesOnlyWhatChangedAndRefusesAConflict() {
        val id = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Work", userOrder = 1L)) }

        // The name changed here, the selector elsewhere meanwhile: both stay.
        val first = open(id, "Work")
        compose.onNode(name).performTextReplacement("Home")
        change(id) { isSelector = true }
        save()
        await("the save") { first.isFinishing }
        assertEquals("Home", group(id).name)
        assertTrue(group(id).isSelector)

        // The name changed here and, to another, elsewhere meanwhile: nothing is written, and the editor says so.
        val second = open(id, "Home")
        compose.onNode(name).performTextReplacement("Office")
        change(id) { name = "Lab" }
        save()
        val conflict = app.getString(R.string.group_editor_conflict)
        await("the conflict") { second.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() == conflict }
        assertFalse(second.isFinishing)
        assertEquals("Lab", group(id).name)
    }

    // The selector and its automatic selection are one setting: automatic selection turned on here while the selector was
    // turned off elsewhere is a conflict, not a save that quietly drops it.
    @Test
    fun theSelectorAndAutomaticSelectionMergeAsOneSetting() {
        val id = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Work", userOrder = 1L, isSelector = true)) }
        // The selector is in use, so More options is open.
        val editor = open(id, "Work")
        compose.onNode(hasText(app.getString(R.string.auto_select)) and hasClickAction()).performScrollTo().performClick()
        change(id) { isSelector = false }
        save()
        val conflict = app.getString(R.string.group_editor_conflict)
        await("the conflict") { editor.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() == conflict }
        assertFalse(editor.isFinishing)
        assertFalse(group(id).isSelector)
        assertFalse(group(id).autoSelect)
    }

    // A selector turned on for the running profile's group restarts nothing: the change waits for Apply.
    @Test
    fun aSelectorChangeWaitsForApply() {
        val id = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Work", userOrder = 1L)) }
        val profile = ConfigBuilderTestEnv.io {
            ProfileDatabase.proxyDao.addProxy(
                ProxyEntity(groupId = id).putBean(
                    SOCKSBean().apply {
                        initializeDefaultValues()
                        serverAddress = "192.0.2.1"
                        serverPort = 1080
                    },
                ),
            )
        }
        DataStore.currentProfile = profile
        DataStore.serviceState = BaseService.State.Connected
        ServiceReload.reset()
        val reloads = { shadowOf(RuntimeEnvironment.getApplication()).broadcastIntents.count { it.action == Action.RELOAD } }
        val before = reloads()

        val editor = open(id, "Work")
        compose.onNodeWithTag(EDITOR_MORE).performClick()
        compose.onNode(hasText(app.getString(R.string.use_selector)) and hasClickAction()).performScrollTo().performClick()
        save()
        await("the save") { editor.isFinishing }
        assertTrue(group(id).isSelector)
        assertEquals(before, reloads())
        assertTrue(ServiceReload.pending.value)
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(10)
        }
    }
}
