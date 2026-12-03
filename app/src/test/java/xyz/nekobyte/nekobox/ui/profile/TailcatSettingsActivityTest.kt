package xyz.nekobyte.nekobox.ui.profile

import android.app.Application
import android.content.ComponentName
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceGroup
import androidx.preference.SwitchPreference
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.fakes.RoboMenuItem
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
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
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ui.RouteSettingsActivity
import xyz.nekobyte.nekobox.utils.PackageCache

/** The Tailcat editor's rules: what Save refuses, the device key, the exit node's DNS field, names for screen readers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TailcatSettingsActivityTest {
    // Fictional, from the address alphabet.
    private val address = "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)
    private val tools = FakeTailcatTools()
    private val originalRunner = TailcatTools.runner
    private var groupId = 0L
    private lateinit var controller: ActivityController<TailcatSettingsActivity>

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(application).declareComponentUnbindable(ComponentName(application, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        ShadowToast.reset()
        TailcatTools.runner = tools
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
    }

    @Test
    fun saveRefusesABadAddressAndStoresNothing() {
        open()
        DataStore.profileCacheStore.putString("address", "tc-not-an-address")
        save()
        awaitToast(app.getString(R.string.tailcat_address_invalid))
        assertTrue(tailcatProfiles().isEmpty())
        assertFalse(controller.get().isFinishing)
    }

    @Test
    fun saveRefusesAnAppListedInAnotherTailcatProfile() {
        stored("Mac", "test.ssh")
        open()
        DataStore.profileCacheStore.putString("address", address)
        // Not the same package, but the same UID: allowing one allows both.
        DataStore.routePackages = "test.term\ntest.shared"
        save()
        awaitToast(app.getString(R.string.tailcat_app_conflict, "test.shared", "Mac"))
        assertEquals(1, tailcatProfiles().size)
    }

    // A pasted list keeps spaces; stored, the name is trimmed into the one Mac already has.
    @Test
    fun saveRefusesAPaddedPackageThatAnotherProfileLists() {
        stored("Mac", "test.ssh")
        open()
        DataStore.profileCacheStore.putString("address", address)
        DataStore.routePackages = "test.term\n test.ssh "
        save()
        awaitToast(app.getString(R.string.tailcat_app_conflict, "test.ssh", "Mac"))
        assertEquals(1, tailcatProfiles().size)
    }

    // The address shows masked, with no way to reveal it, and a password field offers paste but no copy or cut.
    @Test
    fun theAddressFieldIsMaskedWithoutReveal() {
        open()
        click("address")
        val edit = ShadowDialog.getLatestDialog().findViewById<EditText>(android.R.id.edit)
        assertEquals(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, edit.inputType)
        var parent = edit.parent
        while (parent !is TextInputLayout) parent = parent.parent
        assertEquals(TextInputLayout.END_ICON_NONE, parent.endIconMode)
    }

    // A recreated screen keeps its changes: Send all traffic... stores them first and opens the rule for the new apps.
    @Test
    fun changesSurviveRecreationAndTheExitRuleSavesThemFirst() {
        val mac = stored("Mac", "test.ssh", exitNode = true)
        open(mac.id)
        DataStore.routePackages = "test.term"
        await("the change to count") { DataStore.dirty }
        controller.recreate()
        await("the form again") { preferenceOrNull("tailcatExitRule") != null }
        assertTrue(DataStore.dirty)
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
        (preference("name") as EditTextPreference).text = "Mac 2"
        save()
        awaitToast(app.getString(R.string.tailcat_changed_meanwhile))
        val bean = tailcatProfiles().single().requireBean() as TailcatBean
        assertEquals(listOf("test.ssh"), bean.apps)
        assertEquals("Mac", bean.name)
    }

    @Test
    fun aGoodProfileIsStoredWithItsAppsAndKey() {
        open()
        DataStore.profileCacheStore.putString("address", address)
        DataStore.routePackages = "test.term"
        click("tailcatKey")
        await("the key to be made") { DataStore.profileCacheStore.getString("clientPrivateKey").orEmpty().isNotEmpty() }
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
        val key = preference("tailcatKey")
        val remove = preference("tailcatKeyRemove")
        assertEquals(app.getString(R.string.tailcat_key_create), key.title)
        assertFalse(remove.isVisible)

        click("tailcatKey")
        await("the key to be made") { DataStore.profileCacheStore.getString("clientPublicKey").orEmpty().isNotEmpty() }
        assertEquals(app.getString(R.string.tailcat_key), key.title)
        assertTrue(key.summary.toString().startsWith("nodekey:" + "2".repeat(64)))
        assertTrue(remove.isVisible)
        assertTrue("genkey" in tools.commands)
        // The private key is never shown.
        assertFalse(key.summary.toString().contains("privkey"))

        click("tailcatKeyRemove")
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals("", DataStore.profileCacheStore.getString("clientPrivateKey"))
        assertEquals("", DataStore.profileCacheStore.getString("clientPublicKey"))
        assertEquals(app.getString(R.string.tailcat_key_create), key.title)
        assertFalse(remove.isVisible)
    }

    @Test
    fun exitNodeShowsTheDnsField() {
        open()
        val exitNode = preference("exitNode") as SwitchPreference
        val dns = preference("exitDns")
        assertFalse(dns.isVisible)
        exitNode.performClick()
        idle()
        assertTrue(exitNode.isChecked)
        assertTrue(dns.isVisible)
        exitNode.performClick()
        idle()
        assertFalse(dns.isVisible)
    }

    @Test
    fun everyControlHasANameAndTheAddressIsNeverShown() {
        open()
        (preference("address") as EditTextPreference).text = address
        val screen = controller.get().child.preferenceScreen
        fun walk(group: PreferenceGroup): List<Preference> = (0 until group.preferenceCount).flatMap { index ->
            val preference = group.getPreference(index)
            listOf(preference) + if (preference is PreferenceGroup) walk(preference) else emptyList()
        }
        val shown = walk(screen).filter { it.isVisible }
        assertTrue(shown.size > 5)
        for (preference in shown) assertFalse("${preference.key} has no name", preference.title.isNullOrBlank())
        assertEquals(app.getString(R.string.tailcat_apps_none), preference("apps").summary)
        val addressSummary = preference("address").summary.toString()
        assertFalse(addressSummary.contains("tcEXAMPLE"))
    }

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
        val intent = Intent(RuntimeEnvironment.getApplication(), TailcatSettingsActivity::class.java).putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, id)
        controller = Robolectric.buildActivity(TailcatSettingsActivity::class.java, intent).setup()
        await("the form to show") { controller.get().supportFragmentManager.findFragmentById(R.id.settings) != null && preferenceOrNull("tailcatKey") != null }
    }

    private fun preferenceOrNull(key: String) = (controller.get().supportFragmentManager.findFragmentById(R.id.settings) as? ProfileSettingsActivity.MyPreferenceFragmentCompat)
        ?.findPreference<Preference>(key)

    private fun preference(key: String) = preferenceOrNull(key) ?: error("no preference $key")

    private fun click(key: String) {
        preference(key).performClick()
        idle()
    }

    private fun save() {
        controller.get().onOptionsItemSelected(RoboMenuItem(R.id.action_apply))
    }

    private fun awaitToast(text: String) = await("the toast \"$text\"") { ShadowToast.showedToast(text) }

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
