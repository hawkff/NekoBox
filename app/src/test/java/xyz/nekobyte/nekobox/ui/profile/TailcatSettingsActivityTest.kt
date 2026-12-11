package xyz.nekobyte.nekobox.ui.profile

import android.app.Application
import android.content.ComponentName
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import org.robolectric.shadows.ShadowDialog
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.tailcat.FakeTailcatTools
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatTools
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ui.RouteSettingsActivity
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.utils.PackageCache

/** The Tailcat editor's rules: what Save refuses, the device key, the exit node's DNS field, names for screen readers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TailcatSettingsActivityTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    // Fictional, from the address alphabet.
    private val address = "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)
    private val tools = FakeTailcatTools()
    private val originalRunner = TailcatTools.runner
    private val logSink = Logs.sink
    private var groupId = 0L
    private lateinit var controller: ActivityController<TailcatSettingsActivity>

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(application).declareComponentUnbindable(ComponentName(application, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        TailcatTools.runner = tools
        // A refused save is logged; the core's logger is not loaded here.
        Logs.sink = {}
        // test.shared runs under test.ssh's UID.
        PackageCache.packageMap = mapOf("test.ssh" to 10001, "test.term" to 10003, "test.shared" to 10001)
        PackageCache.installedApps = emptyMap()
        groupId = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup()) }
        DataStore.selectedGroup = groupId
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.pause().stop().destroy()
        TailcatTools.runner = originalRunner
        Logs.sink = logSink
    }

    @Test
    fun saveRefusesABadAddressAndStoresNothing() {
        open()
        controller.get().edit("address", "tc-not-an-address")
        save()
        awaitSnackbar(app.getString(R.string.tailcat_address_invalid))
        assertTrue(tailcatProfiles().isEmpty())
        assertFalse(controller.get().isFinishing)
    }

    @Test
    fun saveRefusesAnAppListedInAnotherTailcatProfile() {
        stored("Mac", "test.ssh")
        open()
        controller.get().edit("address", address)
        // Not the same package, but the same UID: allowing one allows both.
        controller.get().edit("apps", "test.term\ntest.shared")
        save()
        awaitSnackbar(app.getString(R.string.tailcat_app_conflict, "test.shared", "Mac"))
        assertEquals(1, tailcatProfiles().size)
    }

    // A pasted list keeps spaces; stored, the name is trimmed into the one Mac already has.
    @Test
    fun saveRefusesAPaddedPackageThatAnotherProfileLists() {
        stored("Mac", "test.ssh")
        open()
        controller.get().edit("address", address)
        controller.get().edit("apps", "test.term\n test.ssh ")
        save()
        awaitSnackbar(app.getString(R.string.tailcat_app_conflict, "test.ssh", "Mac"))
        assertEquals(1, tailcatProfiles().size)
    }

    // The address shows masked, with no way to reveal it; a masked field offers paste but no copy or cut.
    @Test
    fun theAddressFieldIsMaskedWithoutReveal() {
        open()
        controller.get().edit("address", address)
        idle()
        val field = compose.onNode(hasTestTag("address"), useUnmergedTree = true).fetchSemanticsNode()
        assertTrue(field.config.contains(SemanticsProperties.Password))
        assertTrue(compose.onAllNodes(hasTestTag("address") and hasAnyDescendant(hasContentDescription(app.getString(com.google.android.material.R.string.password_toggle_content_description)))).fetchSemanticsNodes().isEmpty())
        assertEquals(null, field.config.getOrNull(SemanticsActions.CopyText))
    }

    // A recreated screen keeps its changes: Send all traffic... stores them first and opens the rule for the new apps.
    @Test
    fun changesSurviveRecreationAndTheExitRuleSavesThemFirst() {
        val mac = stored("Mac", "test.ssh", exitNode = true)
        open(mac.id)
        controller.get().edit("apps", "test.term")
        idle()
        controller.recreate()
        await("the form again") { controller.get().ready }
        assertEquals("test.term", controller.get().value("apps"))
        click("tailcatExitRule")
        await("the profile to be stored") { (tailcatProfiles().single().requireBean() as TailcatBean).apps == listOf("test.term") }
        var started: Intent? = null
        await("the rule editor") { (shadowOf(controller.get()).nextStartedActivity ?: started)?.also { started = it } != null }
        assertEquals(RouteSettingsActivity::class.java.name, started!!.component!!.className)
        assertEquals(mac.id, started!!.getLongExtra(RouteSettingsActivity.EXTRA_TAILCAT_EXIT, 0L))
    }

    // Android keeps apps out of the VPN by UID: the helper names an app whose UID the per-app list bypasses.
    @Test
    fun theHelperNamesAnAppThePerAppVpnKeepsOutByUid() {
        DataStore.proxyApps = true
        DataStore.bypass = true
        DataStore.individual = "test.ssh"
        try {
            val context = RuntimeEnvironment.getApplication()
            assertTrue(TailcatSettingsActivity.appsSummary(context, listOf("test.shared")).contains(app.getString(R.string.tailcat_apps_outside_vpn, "test.shared")))
            assertFalse(TailcatSettingsActivity.appsSummary(context, listOf("test.term")).contains("\n"))
        } finally {
            DataStore.proxyApps = false
            DataStore.individual = ""
        }
    }

    // Recreation keeps a digest of the settings the form was filled from, never the address or the key.
    @Test
    fun theSavedStateHoldsADigestOfTheSettings() {
        val mac = stored("Mac", "test.ssh")
        open(mac.id)
        val state = Bundle().also { controller.saveInstanceState(it) }
        val opened = state.getByteArray("tailcatOpenedAs")!!
        assertArrayEquals((tailcatProfiles().single().requireBean() as TailcatBean).digest(), opened)
        assertEquals(32, opened.size)
    }

    // An app revoked through the API while the editor is open stays revoked: Save writes over nothing it did not read.
    @Test
    fun saveDoesNotWriteOverARevocationMadeMeanwhile() {
        val mac = stored("Mac", "test.ssh", "test.term")
        open(mac.id)
        val revoked = (tailcatProfiles().single().requireBean() as TailcatBean).clone().apply { apps = listOf("test.ssh") }
        runBlocking(Dispatchers.IO) { ProfileManager.updateBean(mac.id, revoked) }
        controller.get().edit("name", "Mac 2")
        save()
        awaitSnackbar(app.getString(R.string.tailcat_changed_meanwhile))
        assertFalse(controller.get().isFinishing)
        val bean = tailcatProfiles().single().requireBean() as TailcatBean
        assertEquals(listOf("test.ssh"), bean.apps)
        assertEquals("Mac", bean.name)
    }

    @Test
    fun aGoodProfileIsStoredWithItsAppsAndKey() {
        open()
        controller.get().edit("address", address)
        controller.get().edit("apps", "test.term")
        click("tailcatKey")
        await("the key to be made") { controller.get().value("clientPrivateKey").orEmpty().isNotEmpty() }
        save()
        await("the profile to be stored") { tailcatProfiles().isNotEmpty() }
        val bean = tailcatProfiles().single().requireBean() as TailcatBean
        assertEquals(address, bean.address)
        assertEquals(listOf("test.term"), bean.apps)
        assertEquals("privkey:" + "1".repeat(64), bean.clientPrivateKey)
        // Derived again from the private key, not the one shown.
        assertEquals("nodekey:" + "1".repeat(64), bean.clientPublicKey)
    }

    @Test
    fun keyIsCreatedShownAndRemoved() {
        open()
        assertTrue(shows("tailcatKey", app.getString(R.string.tailcat_key_create)))
        assertFalse(exists("tailcatKeyRemove"))

        click("tailcatKey")
        await("the key to be made") { controller.get().value("clientPublicKey").orEmpty().isNotEmpty() }
        assertTrue(shows("tailcatKey", app.getString(R.string.tailcat_key)))
        assertTrue(shows("tailcatKey", "nodekey:" + "2".repeat(64)))
        assertTrue(exists("tailcatKeyRemove"))
        assertTrue("genkey" in tools.commands)
        // The private key is never shown.
        assertTrue(compose.onAllNodes(hasText("privkey", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())

        click("tailcatKeyRemove")
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals("", controller.get().value("clientPrivateKey"))
        assertEquals("", controller.get().value("clientPublicKey"))
        assertTrue(shows("tailcatKey", app.getString(R.string.tailcat_key_create)))
        assertFalse(exists("tailcatKeyRemove"))
    }

    @Test
    fun exitNodeShowsTheDnsField() {
        open()
        assertFalse(exists("exitDns"))
        click("exitNode")
        assertTrue(controller.get().value("exitNode").toBoolean())
        assertTrue(exists("exitDns"))
        click("exitNode")
        assertFalse(exists("exitDns"))
    }

    @Test
    fun everyControlHasANameAndTheAddressIsNeverShown() {
        open()
        controller.get().edit("address", address)
        idle()
        val controls = compose.onAllNodes(hasClickActionOrToggle(), useUnmergedTree = false).fetchSemanticsNodes()
        assertTrue(controls.size > 5)
        for (node in controls) {
            val named = node.config.getOrNull(SemanticsProperties.Text).orEmpty().isNotEmpty() ||
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().isNotEmpty() ||
                node.config.getOrNull(SemanticsProperties.EditableText) != null
            assertTrue("a control without a name: ${node.config}", named)
        }
        assertTrue(shows("apps", app.getString(R.string.tailcat_apps_none)))
        // A screen reader reads EditableText, masked; the field's own InputText is for autofill.
        assertTrue(
            compose.onAllNodes(
                SemanticsMatcher("shows the address") { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { "tcEXAMPLE" in it.text } ||
                        node.config.getOrNull(SemanticsProperties.EditableText)?.text?.contains("tcEXAMPLE") == true
                },
                useUnmergedTree = true,
            ).fetchSemanticsNodes().isEmpty(),
        )
    }

    private fun hasClickActionOrToggle() = androidx.compose.ui.test.hasClickAction() or isToggleable()

    private fun stored(name: String, vararg apps: String, exitNode: Boolean = false) = ConfigBuilderTestEnv.io {
        ProxyEntity(groupId = groupId).apply {
            putBean(
                TailcatBean().apply {
                    this.name = name
                    this.address = this@TailcatSettingsActivityTest.address
                    this.apps = apps.toList()
                    this.exitNode = exitNode
                    initializeDefaultValues()
                },
            )
            id = ProfileDatabase.proxyDao.addProxy(this)
        }
    }

    private fun tailcatProfiles() = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getEntities(ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILCAT)) }

    private fun open(id: Long = 0L) {
        val intent = Intent(RuntimeEnvironment.getApplication(), TailcatSettingsActivity::class.java).putExtra(ProfileEditorActivity.EXTRA_PROFILE_ID, id)
        controller = Robolectric.buildActivity(TailcatSettingsActivity::class.java, intent).setup()
        await("the form to show") { controller.get().ready }
    }

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    // Whether the row [tag] reads [text], in its title or its summary.
    private fun shows(tag: String, text: String) = compose.onAllNodes(hasTestTag(tag) and hasAnyDescendant(hasText(text, substring = true)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() ||
        compose.onAllNodes(hasTestTag(tag) and hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()

    private fun click(tag: String) {
        compose.onNode(hasTestTag(tag)).performScrollTo().performClick()
        idle()
    }

    private fun save() = controller.get().save()

    private fun awaitSnackbar(text: String) = runCatching {
        await("the message \"$text\"") { shown() == text }
    }.getOrElse { throw AssertionError("message: ${shown()}, finishing: ${controller.get().isFinishing}, profiles: ${tailcatProfiles().size}", it) }

    private fun shown() = controller.get().findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            idle()
            if (condition()) return
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(10)
        }
    }
}
