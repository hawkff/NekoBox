package xyz.nekobyte.nekobox.ui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import androidx.appcompat.app.AlertDialog
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performTextReplacement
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ui.profile.SocksSettingsActivity
import xyz.nekobyte.nekobox.utils.PackageCache

/** An editor rebuilt in a new process, whose in-memory draft is gone: a saved state without this process's store id. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class EditorProcessRestoreTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(application).declareComponentUnbindable(ComponentName(application, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
    }

    @Test
    fun groupEditorStartsOverFromTheStoredGroup() {
        val id = ConfigBuilderTestEnv.io {
            ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Work", type = GroupType.SUBSCRIPTION, userOrder = 1L))
        }
        DataStore.editingId = 0L
        DataStore.groupName = ""
        DataStore.groupType = GroupType.BASIC
        val intent = Intent(RuntimeEnvironment.getApplication(), GroupSettingsActivity::class.java)
            .putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, id)
        val controller = Robolectric.buildActivity(GroupSettingsActivity::class.java, intent).create(Bundle())
        try {
            val deadline = System.currentTimeMillis() + 10_000
            while (DataStore.editingId != id || DataStore.groupName != "Work") {
                check(System.currentTimeMillis() < deadline) { "the editor never read the stored group" }
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals(GroupType.SUBSCRIPTION, DataStore.groupType)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun profileEditorCloses() {
        val controller = Robolectric.buildActivity(SocksSettingsActivity::class.java).create(Bundle())
        try {
            assertTrue(controller.get().isFinishing)
        } finally {
            controller.destroy()
        }
    }

    // The rule editor's draft is all in its saved state: the change shows again, unsaved, and leaving still asks.
    @Test
    fun ruleEditorKeepsItsDraft() {
        PackageCache.packageMap = emptyMap()
        PackageCache.installedApps = emptyMap()
        val rule = ConfigBuilderTestEnv.io { RuleEntity(name = "Port", enabled = true, port = "8443").apply { id = ProfileDatabase.rulesDao.createRule(this) } }
        val intent = Intent(RuntimeEnvironment.getApplication(), RouteSettingsActivity::class.java).putExtra(RouteSettingsActivity.EXTRA_ROUTE_ID, rule.id)
        val ports = hasText(app.getString(R.string.route_editor_ports)) and hasSetTextAction()
        val first = Robolectric.buildActivity(RouteSettingsActivity::class.java, intent).setup()
        compose.waitUntil(10_000) { compose.onAllNodes(ports).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(ports).performTextReplacement("9443")
        compose.waitForIdle()
        val saved = Bundle()
        first.saveInstanceState(saved).pause().stop().destroy()
        // As a new process gets it: written out and read back, and from another process's store.
        val state = Parcel.obtain().run {
            writeBundle(saved)
            setDataPosition(0)
            readBundle(RuleEntity::class.java.classLoader)!!.also { recycle() }
        }
        state.remove("draftStore")

        val restored = Robolectric.buildActivity(RouteSettingsActivity::class.java, intent).setup(state)
        try {
            compose.waitUntil(10_000) { compose.onAllNodes(ports and hasText("9443")).fetchSemanticsNodes().isNotEmpty() }
            restored.get().onBackPressedDispatcher.onBackPressed()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(restored.get().isFinishing)
            assertEquals(app.getString(R.string.unsaved_changes_prompt), shadowOf(ShadowDialog.getLatestDialog() as AlertDialog).title)
            assertEquals("8443", ConfigBuilderTestEnv.io { ProfileDatabase.rulesDao.getById(rule.id) }?.port)
        } finally {
            restored.pause().stop().destroy()
        }
    }
}
