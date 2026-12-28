package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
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
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.SubscriptionBean
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.naive.NaiveBean
import xyz.nekobyte.nekobox.fmt.shadowsocksr.ShadowsocksRBean
import xyz.nekobyte.nekobox.fmt.snell.SnellBean
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.ssh.SSHBean
import xyz.nekobyte.nekobox.fmt.v2ray.VMessBean
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ui.compose.EDITOR_MORE
import xyz.nekobyte.nekobox.ui.compose.EDITOR_SENTENCE
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.profile.NaiveSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.SSHSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.ShadowsocksRSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.SnellSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.SocksSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.VMessSettingsActivity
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
            // Back while the draft is still being restored waits for it, then asks.
            restored.get().onBackPressedDispatcher.onBackPressed()
            compose.waitUntil(10_000) { compose.onAllNodes(name and hasText("Home")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(link and hasText(stored)).assertExists()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(restored.get().isFinishing)
            assertEquals(app.getString(R.string.unsaved_changes_prompt), shadowOf(ShadowDialog.getLatestDialog() as AlertDialog).title)
            assertEquals("Work", ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.getById(id) }?.name)
        } finally {
            restored.pause().stop().destroy()
        }
    }

    // A new subscription opened with a link, which was replaced by another: in a new process neither link is back, not
    // even the one it was opened with, and the form says to enter it again.
    @Test
    fun aNewSubscriptionAsksForItsLinkAgainInANewProcess() {
        val imported = "https://imported.example.org/imported-token"
        val typed = "https://new.example.org/typed-token"
        val intent = Intent(RuntimeEnvironment.getApplication(), GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_GROUP_SUBSCRIPTION_LINK, imported)
        val link = hasTestTag(GROUP_EDITOR_LINK)
        val first = Robolectric.buildActivity(GroupSettingsActivity::class.java, intent).setup()
        compose.waitUntil(10_000) { compose.onAllNodes(link and hasText(imported)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(link).performTextReplacement(typed)
        compose.waitForIdle()
        val saved = Bundle()
        first.saveInstanceState(saved).pause().stop().destroy()
        val state = newProcess(saved)
        assertFalse("no link in the saved state", state.holds(typed) || state.holds(imported))

        val restored = Robolectric.buildActivity(GroupSettingsActivity::class.java, intent).setup(state)
        try {
            val missing = app.getString(R.string.group_editor_link_missing)
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(missing), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(link and hasText(typed)).assertDoesNotExist()
            compose.onNode(link and hasText(imported)).assertDoesNotExist()
            assertEquals(app.getString(R.string.group_editor_sentence_new), compose.onNode(hasTestTag(EDITOR_SENTENCE)).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString(""))
        } finally {
            restored.pause().stop().destroy()
        }
    }

    // A hop picked just before the editor went, still being checked, is in its saved state; in a new process, Yes in the
    // restored unsaved-changes dialog waits for the draft and the hop's check, then saves both.
    @Test
    fun yesInARestoredDialogWaitsForTheDraftAndThePickedHop() {
        val id = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Work", userOrder = 1L)) }
        val exit = ConfigBuilderTestEnv.io {
            ProfileDatabase.proxyDao.addProxy(
                ProxyEntity(groupId = id).putBean(
                    SOCKSBean().apply {
                        initializeDefaultValues()
                        name = "Exit"
                        serverAddress = "192.0.2.1"
                        serverPort = 1080
                    },
                ),
            )
        }
        val intent = Intent(RuntimeEnvironment.getApplication(), GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, id)
        val name = hasText(app.getString(R.string.group_name)) and hasSetTextAction()
        val first = Robolectric.buildActivity(GroupSettingsActivity::class.java, intent).setup()
        val activity = first.get()
        compose.waitUntil(10_000) { compose.onAllNodes(name and hasText("Work")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(name).performTextReplacement("Home")
        compose.onNodeWithTag(EDITOR_MORE).performClick()
        compose.onNode(hasText(app.getString(R.string.group_editor_first), substring = true) and hasClickAction()).performScrollTo().performClick()
        var request: Int? = null
        val deadline = System.currentTimeMillis() + 10_000
        while (request == null) {
            check(System.currentTimeMillis() < deadline) { "the picker never opened" }
            shadowOf(Looper.getMainLooper()).idle()
            request = shadowOf(activity).nextStartedActivityForResult?.requestCode
        }
        activity.onBackPressedDispatcher.onBackPressed()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(app.getString(R.string.unsaved_changes_prompt), shadowOf(ShadowDialog.getLatestDialog() as AlertDialog).title)
        // Hold the database connection so the background hop check cannot finish before state is saved.
        val saved = Bundle()
        val database = ProfileDatabase.instance.openHelper.writableDatabase
        database.beginTransaction()
        try {
            activity.activityResultRegistry.dispatchResult(request, Activity.RESULT_OK, Intent().putExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, exit))
            first.saveInstanceState(saved)
        } finally {
            database.endTransaction()
        }
        first.pause().stop().destroy()
        val state = newProcess(saved)
        assertEquals(exit, state.getLong("pickFirst"))

        val restored = Robolectric.buildActivity(GroupSettingsActivity::class.java, intent).setup(state)
        try {
            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            val stored = System.currentTimeMillis() + 10_000
            while (!restored.get().isFinishing) {
                check(System.currentTimeMillis() < stored) { "the group was never saved" }
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            val group = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.getById(id) }!!
            assertEquals("Home", group.name)
            assertEquals(exit, group.frontProxy)
        } finally {
            restored.pause().stop().destroy()
        }
    }

    // A new subscription opened with a link and left with the unsaved-changes dialog open: in a new process its link is
    // gone, so the draft looks unchanged; Yes still saves, and Save's check asks for the link instead of closing.
    @Test
    fun yesInARestoredDialogAsksForTheLinkOfANewSubscription() {
        val intent = Intent(RuntimeEnvironment.getApplication(), GroupSettingsActivity::class.java)
            .putExtra(GroupSettingsActivity.EXTRA_GROUP_SUBSCRIPTION_LINK, "https://imported.example.org/imported-token")
        val link = hasTestTag(GROUP_EDITOR_LINK)
        val first = Robolectric.buildActivity(GroupSettingsActivity::class.java, intent).setup()
        compose.waitUntil(10_000) { compose.onAllNodes(link).fetchSemanticsNodes().isNotEmpty() }
        first.get().onBackPressedDispatcher.onBackPressed()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(app.getString(R.string.unsaved_changes_prompt), shadowOf(ShadowDialog.getLatestDialog() as AlertDialog).title)
        val saved = Bundle()
        first.saveInstanceState(saved).pause().stop().destroy()

        val restored = Robolectric.buildActivity(GroupSettingsActivity::class.java, intent).setup(newProcess(saved))
        try {
            // Tapped before the draft is back: it waits for it.
            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            val missing = app.getString(R.string.group_editor_link_missing)
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(missing), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(restored.get().isFinishing)
            assertTrue(ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.allGroups() }.none { it.type == GroupType.SUBSCRIPTION })
        } finally {
            restored.pause().stop().destroy()
        }
    }

    // The WebDAV settings keep their draft but for the password, and write nothing before Save: in a new process the
    // login name typed survives, the password is asked for again, and Save waits for it.
    @Test
    fun webdavSettingsKeepTheirDraftButNotThePassword() {
        DataStore.configurationStore.putStrings(mapOf(Key.WEBDAV_SERVER to "https://dav.example.org", Key.WEBDAV_USERNAME to "stored-user", Key.WEBDAV_PASSWORD to "stored-secret"))
        val stored = { DataStore.configurationStore.getStrings(WebDAVEndpoint.KEYS) }
        val user = hasText(app.getString(R.string.webdav_username)) and hasSetTextAction()
        val password = hasText(app.getString(R.string.webdav_password)) and hasSetTextAction()
        val save = hasContentDescription(app.getString(R.string.apply)) and hasClickAction()
        val first = Robolectric.buildActivity(WebDAVSettingsActivity::class.java).setup()
        compose.waitUntil(10_000) { compose.onAllNodes(user and hasText("stored-user")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(user).performTextReplacement("typed-user")
        compose.onNode(password).performTextReplacement("typed-secret")
        compose.waitForIdle()
        assertEquals("stored-user", stored()[Key.WEBDAV_USERNAME])

        val saved = Bundle()
        first.saveInstanceState(saved).pause().stop().destroy()
        val state = newProcess(saved)
        assertFalse("no password in the saved state", state.holds("typed-secret") || state.holds("stored-secret"))

        val restored = Robolectric.buildActivity(WebDAVSettingsActivity::class.java).setup(state)
        compose.waitUntil(10_000) { compose.onAllNodes(user and hasText("typed-user")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasText(app.getString(R.string.profile_editor_not_kept))).assertExists()
        compose.onNode(save).performClick()
        compose.waitForIdle()
        assertEquals("stored-user", stored()[Key.WEBDAV_USERNAME])
        compose.onNode(password).performTextReplacement("entered-secret")
        compose.onNode(save).performClick()
        compose.waitUntil(10_000) { stored()[Key.WEBDAV_PASSWORD] == "entered-secret" }
        assertEquals("typed-user", stored()[Key.WEBDAV_USERNAME])
        // The screen closes once the save has reported back on the main thread.
        val reported = System.currentTimeMillis() + 10_000
        while (!restored.get().isFinishing) {
            check(System.currentTimeMillis() < reported) { "the screen never closed" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    // The test application is not attached until setUp.
    private val webdavUser get() = hasText(app.getString(R.string.webdav_username)) and hasSetTextAction()
    private val webdavPassword get() = hasText(app.getString(R.string.webdav_password)) and hasSetTextAction()
    private val webdavSave get() = hasContentDescription(app.getString(R.string.apply)) and hasClickAction()

    private fun webdavStored() = DataStore.configurationStore.getStrings(WebDAVEndpoint.KEYS)

    // Lets the main thread run what a save sends back to it for [millis].
    private fun idleFor(millis: Long) {
        val end = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    // The WebDAV editor opened on the stored endpoint, [edit] made, rebuilt in a new process; [between] runs in between.
    private fun webdavRestored(edit: () -> Unit, between: () -> Unit = {}): WebDAVSettingsActivity {
        val first = Robolectric.buildActivity(WebDAVSettingsActivity::class.java).setup()
        compose.waitUntil(10_000) { compose.onAllNodes(webdavUser).fetchSemanticsNodes().isNotEmpty() }
        edit()
        compose.waitForIdle()
        val saved = Bundle()
        first.saveInstanceState(saved).pause().stop().destroy()
        between()
        return Robolectric.buildActivity(WebDAVSettingsActivity::class.java).setup(newProcess(saved)).get().also { compose.waitForIdle() }
    }

    // A login name edited alone: in a new process the password is asked for again all the same, and Test waits for it.
    @Test
    fun webdavPasswordIsAskedForAgainAfterAUsernameEdit() {
        DataStore.configurationStore.putStrings(mapOf(Key.WEBDAV_SERVER to "https://dav.example.org", Key.WEBDAV_USERNAME to "stored-user", Key.WEBDAV_PASSWORD to "stored-secret"))
        val activity = webdavRestored({ compose.onNode(webdavUser).performTextReplacement("typed-user") })
        compose.onNode(webdavUser and hasText("typed-user")).assertExists()
        compose.onNode(hasText(app.getString(R.string.profile_editor_not_kept))).assertExists()
        assertEquals(null, activity.endpointToTest())
        compose.onNode(webdavPassword).performTextReplacement("entered-secret")
        compose.waitForIdle()
        assertEquals("entered-secret", activity.endpointToTest()!![Key.WEBDAV_PASSWORD])
    }

    // The stored endpoint changed elsewhere, its password alone: Save reports it and writes nothing.
    @Test
    fun webdavSaveRefusesAfterAPasswordChangedElsewhere() {
        val opened = mapOf(Key.WEBDAV_SERVER to "https://dav.example.org", Key.WEBDAV_USERNAME to "stored-user", Key.WEBDAV_PASSWORD to "stored-secret", Key.WEBDAV_PATH to null)
        DataStore.configurationStore.putStrings(opened)
        val controller = Robolectric.buildActivity(WebDAVSettingsActivity::class.java).setup()
        compose.waitUntil(10_000) { compose.onAllNodes(webdavUser and hasText("stored-user")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(webdavUser).performTextReplacement("typed-user")
        val changed = opened + (Key.WEBDAV_PASSWORD to "changed-secret")
        DataStore.configurationStore.putStrings(changed)
        compose.onNode(webdavSave).performClick()
        idleFor(500)
        assertEquals(changed, webdavStored())
        assertFalse(controller.get().isFinishing)
        assertEquals(null, controller.get().endpointToTest())
        compose.onNode(hasText(app.getString(R.string.webdav_settings_reload))).assertExists()
    }

    // A WebDAV draft restored after the stored endpoint changed (A to B) never takes B's password and never saves over B:
    // the screen says it changed and offers to load the stored settings.
    @Test
    fun webdavDraftRestoredAfterTheEndpointChangedNeverUsesTheNewPassword() {
        val b = mapOf(Key.WEBDAV_SERVER to "https://b.example/dav", Key.WEBDAV_USERNAME to "b-user", Key.WEBDAV_PASSWORD to "b-secret", Key.WEBDAV_PATH to null)
        DataStore.configurationStore.putStrings(mapOf(Key.WEBDAV_SERVER to "https://a.example/dav", Key.WEBDAV_USERNAME to "a-user", Key.WEBDAV_PASSWORD to "a-secret"))
        val activity = webdavRestored({ compose.onNode(webdavUser).performTextReplacement("edited-user") }) { DataStore.configurationStore.putStrings(b) }
        compose.onNode(hasText("b-secret")).assertDoesNotExist()
        compose.onNode(webdavPassword).performTextReplacement("typed-secret")
        compose.waitForIdle()
        assertEquals(null, activity.endpointToTest())
        compose.onNode(webdavSave).performClick()
        idleFor(500)
        assertEquals(b, webdavStored())
        assertFalse(activity.isFinishing)
        compose.onNode(hasText(app.getString(R.string.webdav_settings_reload))).performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(webdavUser and hasText("b-user")).fetchSemanticsNodes().isNotEmpty() }
    }

    // An oversized stored path is not in the saved state, yet a login name changed elsewhere still stops Save.
    @Test
    fun webdavSaveRefusesAfterAChangeElsewhereWithAnOversizedStoredPath() {
        val long = "p".repeat(40_000)
        DataStore.configurationStore.putStrings(mapOf(Key.WEBDAV_SERVER to "https://dav.example.org", Key.WEBDAV_USERNAME to "stored-user", Key.WEBDAV_PASSWORD to "stored-secret", Key.WEBDAV_PATH to long))
        val activity = webdavRestored({ compose.onNode(webdavPassword).performTextReplacement("typed-secret") }) {
            DataStore.configurationStore.putStrings(mapOf(Key.WEBDAV_USERNAME to "other-user"))
        }
        compose.onNode(webdavPassword).performTextReplacement("entered-secret")
        compose.onNode(webdavSave).performClick()
        idleFor(500)
        assertEquals(mapOf(Key.WEBDAV_SERVER to "https://dav.example.org", Key.WEBDAV_USERNAME to "other-user", Key.WEBDAV_PASSWORD to "stored-secret", Key.WEBDAV_PATH to long), webdavStored())
        assertFalse(activity.isFinishing)
    }

    // A server address with an @ in it (a login, also one typed without "//") and an oversized value stay out of the
    // WebDAV draft's saved state and ask to be entered again; Test waits for them.
    @Test
    fun webdavDraftKeepsLoginsAndOversizedValuesOutOfTheSavedState() {
        DataStore.configurationStore.putStrings(mapOf(Key.WEBDAV_SERVER to "https://dav.example.org", Key.WEBDAV_USERNAME to "stored-user", Key.WEBDAV_PASSWORD to "stored-secret"))
        val server = hasText(app.getString(R.string.webdav_server)) and hasSetTextAction()
        val path = hasText(app.getString(R.string.webdav_path)) and hasSetTextAction()
        val long = "p".repeat(40_000)
        for (login in listOf("https://me:login-secret@dav.example.org", "https:user:login-secret@dav.example.org", "https:/me:login-secret@dav.example.org")) {
            val first = Robolectric.buildActivity(WebDAVSettingsActivity::class.java).setup()
            compose.waitUntil(10_000) { compose.onAllNodes(server and hasText("https://dav.example.org")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(server).performTextReplacement(login)
            compose.onNode(path).performTextReplacement(long)
            compose.waitForIdle()
            val saved = Bundle()
            first.saveInstanceState(saved).pause().stop().destroy()
            val state = newProcess(saved)
            assertFalse("no login in the saved state: $login", state.holds("login-secret"))
            assertFalse("no oversized value in the saved state", state.holds(long))
            if (login.startsWith("https:/me")) {
                val restored = Robolectric.buildActivity(WebDAVSettingsActivity::class.java).setup(state)
                // The server, the path and the password ask to be entered again.
                compose.waitUntil(10_000) { compose.onAllNodes(hasText(app.getString(R.string.profile_editor_not_kept))).fetchSemanticsNodes().size == 3 }
                compose.onNode(server and hasText("https://dav.example.org")).assertExists()
                assertEquals(null, restored.get().endpointToTest())
            }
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

    // An editor on the preference pages: its draft ends with the process.
    // A profile editor's draft is in its saved state but for its secrets: recreated in this process the password typed
    // is back from memory; in a new process the name typed survives, the password field asks for it again and keeps the
    // profile from being saved until it is, and leaving still asks.
    @Test
    fun profileEditorKeepsItsDraftButNotItsSecrets() {
        val stored = "stored-socks-secret"
        val typed = "typed-socks-secret"
        val id = ConfigBuilderTestEnv.io {
            val group = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Work", userOrder = 1L))
            ProfileDatabase.proxyDao.addProxy(
                ProxyEntity(groupId = group).putBean(
                    SOCKSBean().apply {
                        initializeDefaultValues()
                        name = "Socks"
                        serverAddress = "192.0.2.1"
                        serverPort = 1080
                        password = stored
                    },
                ),
            )
        }
        val intent = Intent(RuntimeEnvironment.getApplication(), SocksSettingsActivity::class.java).putExtra(ProfileEditorActivity.EXTRA_PROFILE_ID, id)
        val name = hasText(app.getString(R.string.profile_name)) and hasSetTextAction()
        val password = hasText(app.getString(R.string.password_opt)) and hasSetTextAction()
        val save = hasContentDescription(app.getString(R.string.apply)) and hasClickAction()
        val first = Robolectric.buildActivity(SocksSettingsActivity::class.java, intent).setup()
        compose.waitUntil(10_000) { compose.onAllNodes(name and hasText("Socks")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(name).performTextReplacement("Home")
        compose.onNode(password).performTextReplacement(typed)
        compose.waitForIdle()

        // Recreated in this process: the draft, the password typed included, is back.
        first.recreate()
        compose.waitUntil(10_000) { compose.onAllNodes(name and hasText("Home")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasContentDescription(app.getString(com.google.android.material.R.string.password_toggle_content_description))).performSemanticsAction(SemanticsActions.OnClick)
        compose.onNode(hasContentDescription(app.getString(com.google.android.material.R.string.password_toggle_content_description))).assertIsOn()
        compose.onNode(password and hasText(typed)).assertExists()
        val saved = Bundle()
        first.saveInstanceState(saved).pause().stop().destroy()
        val state = newProcess(saved)
        assertFalse("no password in the saved state", state.holds(stored) || state.holds(typed))

        val restored = Robolectric.buildActivity(SocksSettingsActivity::class.java, intent).setup(state)
        try {
            val notKept = app.getString(R.string.profile_editor_not_kept)
            compose.waitUntil(10_000) { compose.onAllNodes(name and hasText("Home")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasText(notKept), useUnmergedTree = true).assertExists()
            // Save waits for the password.
            compose.onNode(save).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(restored.get().isFinishing)
            // Leaving asks.
            restored.get().onBackPressedDispatcher.onBackPressed()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(restored.get().isFinishing)
            assertEquals(app.getString(R.string.unsaved_changes_prompt), shadowOf(ShadowDialog.getLatestDialog() as AlertDialog).title)
            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_NEUTRAL).performClick()
            assertEquals("Socks", ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id) }?.requireBean()?.name)
            // Entered again, it saves.
            compose.onNode(password).performTextReplacement(typed)
            compose.onNode(hasText(notKept), useUnmergedTree = true).assertDoesNotExist()
            compose.onNode(save).performClick()
            val deadline = System.currentTimeMillis() + 10_000
            while (!restored.get().isFinishing) {
                check(System.currentTimeMillis() < deadline) { "the profile was never saved" }
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            val bean = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id) }!!.requireBean() as SOCKSBean
            assertEquals("Home", bean.name)
            assertEquals(typed, bean.password)
        } finally {
            restored.pause().stop().destroy()
        }
    }

    // Only a secret was changed before the process ended: the form looks unchanged, but leaving still asks.
    @Test
    fun aLostSecretChangeStillAsksBeforeLeaving() {
        val id = ConfigBuilderTestEnv.io {
            val group = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Work", userOrder = 1L))
            ProfileDatabase.proxyDao.addProxy(
                ProxyEntity(groupId = group).putBean(
                    SOCKSBean().apply {
                        initializeDefaultValues()
                        name = "Socks"
                        password = "stored-socks-secret"
                    },
                ),
            )
        }
        val intent = Intent(RuntimeEnvironment.getApplication(), SocksSettingsActivity::class.java).putExtra(ProfileEditorActivity.EXTRA_PROFILE_ID, id)
        val password = hasText(app.getString(R.string.password_opt)) and hasSetTextAction()
        val first = Robolectric.buildActivity(SocksSettingsActivity::class.java, intent).setup()
        compose.waitUntil(10_000) { compose.onAllNodes(password).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(password).performTextReplacement("typed-socks-secret")
        compose.waitForIdle()
        val saved = Bundle()
        first.saveInstanceState(saved).pause().stop().destroy()

        val restored = Robolectric.buildActivity(SocksSettingsActivity::class.java, intent).setup(newProcess(saved))
        try {
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(app.getString(R.string.profile_editor_not_kept)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            restored.get().onBackPressedDispatcher.onBackPressed()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(restored.get().isFinishing)
            assertEquals(app.getString(R.string.unsaved_changes_prompt), shadowOf(ShadowDialog.getLatestDialog() as AlertDialog).title)
        } finally {
            restored.pause().stop().destroy()
        }
    }

    // A profile in a new group, as stored.
    private fun storeProfile(bean: AbstractBean) = ConfigBuilderTestEnv.io {
        val group = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Work", userOrder = 1L))
        ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = group).putBean(bean))
    }

    private fun editorIntent(editor: Class<*>, id: Long) = Intent(RuntimeEnvironment.getApplication(), editor).putExtra(ProfileEditorActivity.EXTRA_PROFILE_ID, id)

    private fun field(label: Int) = hasText(app.getString(label)) and hasSetTextAction()

    // XHTTP's extra settings can hold an Authorization header and SSR's protocol parameter a "uid:password": both are
    // masked and stay out of saved state, like passwords.
    @Test
    fun credentialsInOtherFieldsStayOutOfSavedState() {
        val vless = storeProfile(
            VMessBean().apply {
                alterId = -1
                initializeDefaultValues()
                name = "XHTTP"
                type = "xhttp"
                xhttpExtra = "{\"headers\":{\"Authorization\":\"Bearer stored-xhttp-token\"}}"
            },
        )
        val ssr = storeProfile(
            ShadowsocksRBean().apply {
                initializeDefaultValues()
                name = "SSR"
                protocolParam = "1024:stored-ssr-password"
            },
        )
        val cases = listOf(
            Triple(VMessSettingsActivity::class.java to vless, R.string.xhttp_extra, "{\"headers\":{\"Authorization\":\"Bearer typed-xhttp-token\"}}"),
            Triple(ShadowsocksRSettingsActivity::class.java to ssr, R.string.protocol_param, "1024:typed-ssr-password"),
        )
        for ((opened, label, typed) in cases) {
            val (editorClass, id) = opened
            val editor = Robolectric.buildActivity(editorClass, editorIntent(editorClass, id)).setup()
            compose.waitUntil(10_000) { compose.onAllNodes(field(label)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(field(label) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)).assertExists()
            compose.onNode(field(label)).performScrollTo().performTextReplacement(typed)
            compose.waitForIdle()
            val saved = Bundle()
            editor.saveInstanceState(saved).pause().stop().destroy()
            val state = newProcess(saved)
            for (secret in listOf("stored-xhttp-token", "typed-xhttp-token", "stored-ssr-password", "typed-ssr-password")) {
                assertFalse("$secret in the saved state", state.holds(secret))
            }
        }
    }

    // A custom configuration changed from the menu is a secret too: after the process ended it is the stored one again,
    // leaving asks, and Save says to set it again until the code editor brings one back.
    @Test
    fun aLostCustomConfigurationAsksAndBlocksSave() {
        val id = storeProfile(
            SOCKSBean().apply {
                initializeDefaultValues()
                name = "Socks"
            },
        )
        val intent = editorIntent(SocksSettingsActivity::class.java, id)
        val save = hasContentDescription(app.getString(R.string.apply)) and hasClickAction()

        // Edits the custom outbound through the menu, as the code editor would bring [json] back, saved, or leave it with
        // [result] RESULT_CANCELED.
        fun editOutbound(activity: Activity, json: String, result: Int = Activity.RESULT_OK) {
            compose.onNode(hasContentDescription(app.getString(R.string.more_options)) and hasClickAction()).performClick()
            compose.onNode(hasText(app.getString(R.string.custom_outbound_json)) and hasClickAction()).performClick()
            var request: Int? = null
            val deadline = System.currentTimeMillis() + 10_000
            while (request == null) {
                check(System.currentTimeMillis() < deadline) { "the code editor never opened" }
                shadowOf(Looper.getMainLooper()).idle()
                request = shadowOf(activity).nextStartedActivityForResult?.requestCode
            }
            DataStore.serverCustomOutbound = json
            (activity as ComponentActivity).activityResultRegistry.dispatchResult(request, result, Intent())
            shadowOf(Looper.getMainLooper()).idle()
        }

        val first = Robolectric.buildActivity(SocksSettingsActivity::class.java, intent).setup()
        compose.waitUntil(10_000) { compose.onAllNodes(save).fetchSemanticsNodes().isNotEmpty() && compose.onAllNodes(hasContentDescription(app.getString(R.string.more_options))).fetchSemanticsNodes().isNotEmpty() }
        editOutbound(first.get(), "{\"tag\":\"typed-outbound\"}")
        val saved = Bundle()
        first.saveInstanceState(saved).pause().stop().destroy()
        val state = newProcess(saved)
        assertFalse(state.holds("typed-outbound"))

        val restored = Robolectric.buildActivity(SocksSettingsActivity::class.java, intent).setup(state)
        try {
            compose.waitUntil(10_000) { compose.onAllNodes(hasContentDescription(app.getString(R.string.more_options))).fetchSemanticsNodes().isNotEmpty() }
            restored.get().onBackPressedDispatcher.onBackPressed()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(restored.get().isFinishing)
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(app.getString(R.string.unsaved_changes_prompt), shadowOf(dialog).title)
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).performClick()
            compose.onNode(save).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(restored.get().isFinishing)
            val message = app.getString(R.string.profile_editor_custom_not_kept, app.getString(R.string.custom_outbound_json))
            assertEquals(message, restored.get().findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString())

            // Opened and left without saving: still not set again. Leaving asks, Save refuses.
            editOutbound(restored.get(), "{\"tag\":\"not-saved\"}", Activity.RESULT_CANCELED)
            restored.get().onBackPressedDispatcher.onBackPressed()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(restored.get().isFinishing)
            val again = ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(app.getString(R.string.unsaved_changes_prompt), shadowOf(again).title)
            again.getButton(DialogInterface.BUTTON_NEUTRAL).performClick()
            compose.onNode(save).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(restored.get().isFinishing)

            editOutbound(restored.get(), "{\"tag\":\"set-again\"}")
            compose.onNode(save).performClick()
            val deadline = System.currentTimeMillis() + 10_000
            while (!restored.get().isFinishing) {
                check(System.currentTimeMillis() < deadline) { "the profile was never saved" }
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals("{\"tag\":\"set-again\"}", ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id) }!!.requireBean().customOutboundJson)
        } finally {
            restored.pause().stop().destroy()
        }
    }

    // A restore can put another kind of profile under the id an editor was rebuilt for: SSH under a SOCKS editor, VLESS
    // under a VMess one. The editor closes without reading it.
    @Test
    fun aReplacedProfileClosesItsRestoredEditor() {
        val socks = storeProfile(SOCKSBean().applyDefaultValues())
        val vmess = storeProfile(VMessBean().applyDefaultValues())
        val vless = VMessBean().apply {
            alterId = -1
            initializeDefaultValues()
        }
        val cases = listOf(
            Triple(SocksSettingsActivity::class.java, socks, SSHBean().applyDefaultValues() as AbstractBean),
            Triple(VMessSettingsActivity::class.java, vmess, vless as AbstractBean),
        )
        for ((editorClass, id, replacement) in cases) {
            val intent = editorIntent(editorClass, id)
            val first = Robolectric.buildActivity(editorClass, intent).setup()
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(EDITOR_SENTENCE)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(field(R.string.profile_name)).performTextReplacement("Edited")
            compose.waitForIdle()
            val saved = Bundle()
            first.saveInstanceState(saved).pause().stop().destroy()
            ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id)!!.let { ProfileDatabase.proxyDao.updateProxy(it.putBean(replacement)) } }

            val restored = Robolectric.buildActivity(editorClass, intent).setup(newProcess(saved))
            try {
                val deadline = System.currentTimeMillis() + 10_000
                while (!restored.get().isFinishing) {
                    check(System.currentTimeMillis() < deadline) { "${editorClass.simpleName} stayed open on another kind of profile" }
                    shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(10)
                }
                assertEquals(replacement.javaClass, ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id) }!!.requireBean().javaClass)
            } finally {
                restored.pause().stop().destroy()
            }
        }
    }

    // A change that would drop a stored setting whose value at opening is not in saved state (SSH key sign-in drops the
    // password, a secret) cannot tell whether that setting changed elsewhere meanwhile: in a new process it asks to be
    // made again, leaving asks and Save refuses; made again, it saves.
    @Test
    fun aChangeThatWouldDropASettingWithoutItsBaselineIsMadeAgain() {
        val id = storeProfile(
            SSHBean().apply {
                initializeDefaultValues()
                name = "SSH"
                authType = SSHBean.AUTH_TYPE_PASSWORD
                password = "stored-ssh-password"
            },
        )
        val intent = editorIntent(SSHSettingsActivity::class.java, id)
        val save = hasContentDescription(app.getString(R.string.apply)) and hasClickAction()
        fun pickKeySignIn() {
            compose.onNode(hasText(app.getString(R.string.hysteria_auth_type)) and hasClickAction()).performScrollTo().performClick()
            compose.onNode(hasText(app.getString(R.string.ssh_public_key)) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).performClick()
            compose.waitForIdle()
        }
        val first = Robolectric.buildActivity(SSHSettingsActivity::class.java, intent).setup()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(EDITOR_SENTENCE)).fetchSemanticsNodes().isNotEmpty() }
        pickKeySignIn()
        val saved = Bundle()
        first.saveInstanceState(saved).pause().stop().destroy()

        val restored = Robolectric.buildActivity(SSHSettingsActivity::class.java, intent).setup(newProcess(saved))
        try {
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(app.getString(R.string.profile_editor_not_kept)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            restored.get().onBackPressedDispatcher.onBackPressed()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(restored.get().isFinishing)
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(app.getString(R.string.unsaved_changes_prompt), shadowOf(dialog).title)
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).performClick()
            compose.onNode(save).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(restored.get().isFinishing)
            assertEquals(SSHBean.AUTH_TYPE_PASSWORD, (ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id) }!!.requireBean() as SSHBean).authType)

            pickKeySignIn()
            compose.onNode(save).performClick()
            val deadline = System.currentTimeMillis() + 10_000
            while (!restored.get().isFinishing) {
                check(System.currentTimeMillis() < deadline) { "the profile was never saved" }
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals(SSHBean.AUTH_TYPE_PRIVATE_KEY, (ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id) }!!.requireBean() as SSHBean).authType)
        } finally {
            restored.pause().stop().destroy()
        }
    }

    // Snell taken to version 2 here, which allows no UDP, while UDP was stored elsewhere before a new process: version 2
    // would clear that UDP, whose value at opening is not in saved state, so it asks to be made again; a rename meanwhile
    // does not save it either, and the stored UDP stays.
    @Test
    fun aVersionChangeTiedToANetworkChangedElsewhereIsMadeAgain() {
        val id = storeProfile(
            SnellBean().apply {
                initializeDefaultValues()
                name = "Snell"
                version = 3
                network = ""
            },
        )
        val intent = editorIntent(SnellSettingsActivity::class.java, id)
        val first = Robolectric.buildActivity(SnellSettingsActivity::class.java, intent).setup()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(EDITOR_SENTENCE)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasText(app.getString(R.string.snell_version)) and hasClickAction()).performScrollTo().performClick()
        compose.onNode(hasText("2") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).performClick()
        compose.waitForIdle()
        val saved = Bundle()
        first.saveInstanceState(saved).pause().stop().destroy()
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id)!!.let { ProfileDatabase.proxyDao.updateProxy(it.putBean((it.requireBean() as SnellBean).apply { network = "udp" })) } }

        val restored = Robolectric.buildActivity(SnellSettingsActivity::class.java, intent).setup(newProcess(saved))
        try {
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(app.getString(R.string.profile_editor_not_kept)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(field(R.string.profile_name)).performTextReplacement("Renamed")
            compose.onNode(hasContentDescription(app.getString(R.string.apply)) and hasClickAction()).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(restored.get().isFinishing)
            val stored = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id) }!!.requireBean() as SnellBean
            assertEquals(listOf("Snell", "3", "udp"), listOf(stored.name, stored.version.toString(), stored.network))
        } finally {
            restored.pause().stop().destroy()
        }
    }

    // A Snell profile stored as v2 with UDP, taken to v3 (which allows UDP) and renamed: after a new process neither change
    // is blamed for the stored mismatch; the rename is back and saves, with v3 and UDP.
    @Test
    fun aRenameSurvivesRestoreOverAStoredMismatch() {
        val id = storeProfile(
            SnellBean().apply {
                initializeDefaultValues()
                name = "Imported"
                version = 2
                network = "udp"
            },
        )
        val intent = editorIntent(SnellSettingsActivity::class.java, id)
        val first = Robolectric.buildActivity(SnellSettingsActivity::class.java, intent).setup()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(EDITOR_SENTENCE)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasText(app.getString(R.string.snell_version)) and hasClickAction()).performScrollTo().performClick()
        compose.onNode(hasText("3") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).performClick()
        compose.onNode(field(R.string.profile_name)).performTextReplacement("Renamed")
        compose.waitForIdle()
        val saved = Bundle()
        first.saveInstanceState(saved).pause().stop().destroy()

        val restored = Robolectric.buildActivity(SnellSettingsActivity::class.java, intent).setup(newProcess(saved))
        try {
            compose.waitUntil(10_000) { compose.onAllNodes(field(R.string.profile_name) and hasText("Renamed")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasText(app.getString(R.string.profile_editor_not_kept)), useUnmergedTree = true).assertDoesNotExist()
            compose.onNode(hasContentDescription(app.getString(R.string.apply)) and hasClickAction()).performClick()
            val deadline = System.currentTimeMillis() + 10_000
            while (!restored.get().isFinishing) {
                check(System.currentTimeMillis() < deadline) { "the profile was never saved" }
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            val stored = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id) }!!.requireBean() as SnellBean
            assertEquals(listOf("Renamed", "3", "udp"), listOf(stored.name, stored.version.toString(), stored.network))
        } finally {
            restored.pause().stop().destroy()
        }
    }

    // Saved state holds only what the editor changed: a large stored certificate stays out of it, and a changed value too
    // large for it is not kept and asks to be entered again, as a secret does.
    @Test
    fun savedStateHoldsOnlyChangesOfAFittingSize() {
        val certificate = "-----BEGIN CERTIFICATE-----\n" + "A".repeat(300_000) + "\n-----END CERTIFICATE-----"
        val id = storeProfile(
            NaiveBean().apply {
                initializeDefaultValues()
                name = "Naive"
                certificates = certificate
            },
        )
        val intent = editorIntent(NaiveSettingsActivity::class.java, id)
        val first = Robolectric.buildActivity(NaiveSettingsActivity::class.java, intent).setup()
        compose.waitUntil(10_000) { compose.onAllNodes(field(R.string.profile_name)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(field(R.string.profile_name)).performTextReplacement("Big")
        compose.onNode(field(R.string.sni)).performScrollTo().performTextReplacement("s".repeat(70_000))
        compose.waitForIdle()
        val saved = Bundle()
        first.saveInstanceState(saved).pause().stop().destroy()
        val size = Parcel.obtain().run {
            writeBundle(saved)
            dataSize().also { recycle() }
        }
        assertTrue("saved state of $size bytes", size < 32 * 1024)

        val restored = Robolectric.buildActivity(NaiveSettingsActivity::class.java, intent).setup(newProcess(saved))
        try {
            compose.waitUntil(10_000) { compose.onAllNodes(field(R.string.profile_name) and hasText("Big")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasText(app.getString(R.string.profile_editor_not_kept)), useUnmergedTree = true).assertExists()
            restored.get().onBackPressedDispatcher.onBackPressed()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(app.getString(R.string.unsaved_changes_prompt), shadowOf(ShadowDialog.getLatestDialog() as AlertDialog).title)
        } finally {
            restored.pause().stop().destroy()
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
