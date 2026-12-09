package xyz.nekobyte.nekobox.ui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import androidx.appcompat.app.AlertDialog
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performTextReplacement
import androidx.core.os.BundleCompat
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
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.SubscriptionBean
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ui.compose.EDITOR_SENTENCE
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

    // The group editor's draft is in its saved state but for the subscription's links, which can carry the provider's
    // access token: recreated in this process it has them back from memory; in a new process the name typed survives,
    // the link is the stored one, and leaving still asks.
    @Test
    fun groupEditorKeepsItsDraftButNotItsLinks() {
        val stored = "https://sub.example.org/stored-token"
        val typed = "https://other.example.org/typed-token"
        val id = ConfigBuilderTestEnv.io {
            ProfileDatabase.groupDao.createGroup(
                ProxyGroup(name = "Work", type = GroupType.SUBSCRIPTION, userOrder = 1L).apply {
                    subscription = SubscriptionBean().applyDefaultValues().apply { link = stored }
                },
            )
        }
        val intent = Intent(RuntimeEnvironment.getApplication(), GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, id)
        val name = hasText(app.getString(R.string.group_name)) and hasSetTextAction()
        val link = hasTestTag(GROUP_EDITOR_LINK)
        val first = Robolectric.buildActivity(GroupSettingsActivity::class.java, intent).setup()
        compose.waitUntil(10_000) { compose.onAllNodes(name and hasText("Work")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(name).performTextReplacement("Home")
        compose.onNode(link).performTextReplacement(typed)
        compose.waitForIdle()

        // Recreated in this process: the link typed is back.
        first.recreate()
        compose.waitUntil(10_000) { compose.onAllNodes(link and hasText(typed)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(name and hasText("Home")).assertExists()

        val saved = Bundle()
        first.saveInstanceState(saved).pause().stop().destroy()
        val state = newProcess(saved)
        assertFalse("no link in the saved state", state.holds(stored) || state.holds(typed))

        // Rebuilt again before it has shown the draft: the state it came with goes on.
        val early = Robolectric.buildActivity(GroupSettingsActivity::class.java, intent).create(state)
        val again = Bundle()
        early.saveInstanceState(again).destroy()
        assertEquals("Home", BundleCompat.getParcelable(again, "draft", GroupDraft::class.java)?.name)

        val restored = Robolectric.buildActivity(GroupSettingsActivity::class.java, intent).setup(state)
        try {
            compose.waitUntil(10_000) { compose.onAllNodes(name and hasText("Home")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(link and hasText(stored)).assertExists()
            restored.get().onBackPressedDispatcher.onBackPressed()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(restored.get().isFinishing)
            assertEquals(app.getString(R.string.unsaved_changes_prompt), shadowOf(ShadowDialog.getLatestDialog() as AlertDialog).title)
            assertEquals("Work", ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.getById(id) }?.name)
        } finally {
            restored.pause().stop().destroy()
        }
    }

    // A new subscription whose link was typed: in a new process the link is gone, and the form says to enter it again.
    @Test
    fun aNewSubscriptionAsksForItsLinkAgainInANewProcess() {
        val typed = "https://new.example.org/typed-token"
        val intent = Intent(RuntimeEnvironment.getApplication(), GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_SUBSCRIPTION, true)
        val link = hasTestTag(GROUP_EDITOR_LINK)
        val first = Robolectric.buildActivity(GroupSettingsActivity::class.java, intent).setup()
        compose.waitUntil(10_000) { compose.onAllNodes(link).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(link).performTextReplacement(typed)
        compose.waitForIdle()
        val saved = Bundle()
        first.saveInstanceState(saved).pause().stop().destroy()
        val state = newProcess(saved)
        assertFalse("no link in the saved state", state.holds(typed))

        val restored = Robolectric.buildActivity(GroupSettingsActivity::class.java, intent).setup(state)
        try {
            val missing = app.getString(R.string.group_editor_link_missing)
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(missing), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(link and hasText(typed)).assertDoesNotExist()
            assertEquals(app.getString(R.string.group_editor_sentence_new), compose.onNode(hasTestTag(EDITOR_SENTENCE)).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString(""))
        } finally {
            restored.pause().stop().destroy()
        }
    }

    // The saved state as a new process gets it: written out and read back. The group editor's links stay in the memory
    // of the process that ended.
    private fun newProcess(saved: Bundle) = Parcel.obtain().run {
        writeBundle(saved)
        setDataPosition(0)
        readBundle(GroupDraft::class.java.classLoader)!!.also { recycle() }
    }.also { it.remove("openKey") }

    // Whether [text] is anywhere in the bundle as written out, as Parcel writes strings.
    private fun Bundle.holds(text: String): Boolean {
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(this)
            val bytes = parcel.marshall()
            return listOf(Charsets.UTF_16LE, Charsets.UTF_8).any { charset -> String(bytes, charset).contains(text) }
        } finally {
            parcel.recycle()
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
