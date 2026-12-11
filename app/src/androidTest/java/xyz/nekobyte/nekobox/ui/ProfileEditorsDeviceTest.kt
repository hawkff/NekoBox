package xyz.nekobyte.nekobox.ui

import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.amneziawg.AmneziaWGBean
import xyz.nekobyte.nekobox.fmt.hysteria.HysteriaBean
import xyz.nekobyte.nekobox.fmt.internal.ChainBean
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleBean
import xyz.nekobyte.nekobox.fmt.tuic.TuicBean
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardBean
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.proxy.anytls.AnyTLSBean
import xyz.nekobyte.nekobox.proxy.anytls.AnyTLSSettingsActivity
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import xyz.nekobyte.nekobox.proxy.config.ConfigSettingActivity
import xyz.nekobyte.nekobox.proxy.shadowtls.ShadowTLSBean
import xyz.nekobyte.nekobox.proxy.shadowtls.ShadowTLSSettingsActivity
import xyz.nekobyte.nekobox.ui.compose.EDITOR_FORM
import xyz.nekobyte.nekobox.ui.compose.EDITOR_MORE
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.profile.AmneziaWGSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.ChainSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.ConfigEditActivity
import xyz.nekobyte.nekobox.ui.profile.HysteriaSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.ProfileSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.TailscaleSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.TuicSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.WireGuardSettingsActivity
import xyz.nekobyte.nekobox.utils.Theme
import java.io.File

/**
 * The inline profile editors on a device: each opens its stored profile in the editor form with its passwords and keys
 * masked; a typed change makes Back ask; the Config profile's code editor opens. Screenshots of every editor in the dark
 * palette, and of the Hysteria and code editors in each palette with liquid glass off and on, go to files/editor-shots on
 * external storage. The profiles are fictional and made per run.
 */
@RunWith(AndroidJUnit4::class)
class ProfileEditorsDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val shots = File(context.getExternalFilesDir(null), "editor-shots").apply { mkdirs() }
    private val run = System.nanoTime().toString(36)
    private var group = 0L
    private val savedLook = Triple(DataStore.appTheme, DataStore.nightTheme, DataStore.materialYou)
    private val savedGlass = DataStore.liquidGlass

    @Before
    fun setUp() {
        group = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Editors $run", userOrder = 1_000_000L))
    }

    @After
    fun tearDown() {
        look(savedLook.first, savedLook.second, savedLook.third, savedGlass)
        ProfileDatabase.proxyDao.deleteAll(group)
        ProfileDatabase.groupDao.deleteById(group)
    }

    private fun add(bean: AbstractBean): Long = if (bean is TailscaleBean) {
        runBlocking { ProfileManager.createProfile(group, bean) }.id
    } else {
        ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = group).putBean(bean))
    }

    private fun socks(name: String) = add(
        SOCKSBean().applyDefaultValues().apply {
            this.name = name
            serverAddress = "192.0.2.1"
        },
    )

    // Each editor with its profile and the key of a secret it masks.
    private fun editors(): List<Triple<Class<out ProfileEditorActivity<*>>, Long, String?>> = listOf(
        Triple(
            HysteriaSettingsActivity::class.java,
            add(
                HysteriaBean().applyDefaultValues().apply {
                    name = "Hysteria $run"
                    authPayload = "fictional-password"
                    serverAddress = "198.51.100.1"
                },
            ),
            Key.SERVER_PASSWORD,
        ),
        Triple(
            TuicSettingsActivity::class.java,
            add(
                TuicBean().applyDefaultValues().apply {
                    name = "TUIC $run"
                    token = "fictional-token"
                    serverAddress = "198.51.100.2"
                },
            ),
            Key.SERVER_PASSWORD,
        ),
        Triple(
            WireGuardSettingsActivity::class.java,
            add(
                WireGuardBean().applyDefaultValues().apply {
                    name = "WireGuard $run"
                    privateKey = "ZmljdGlvbmFsLWtleS1mb3ItdGhlLXRlc3QtMTIzNDU="
                    serverAddress = "198.51.100.3"
                },
            ),
            "privateKey",
        ),
        Triple(
            AmneziaWGSettingsActivity::class.java,
            add(
                AmneziaWGBean().applyDefaultValues().apply {
                    name = "AmneziaWG $run"
                    privateKey = "ZmljdGlvbmFsLWtleS1mb3ItdGhlLXRlc3QtMTIzNDU="
                    serverAddress = "198.51.100.4"
                },
            ),
            "privateKey",
        ),
        Triple(
            ShadowTLSSettingsActivity::class.java,
            add(
                ShadowTLSBean().applyDefaultValues().apply {
                    name = "ShadowTLS $run"
                    password = "fictional-password"
                },
            ),
            "password",
        ),
        Triple(
            AnyTLSSettingsActivity::class.java,
            add(
                AnyTLSBean().applyDefaultValues().apply {
                    name = "AnyTLS $run"
                    password = "fictional-password"
                },
            ),
            "password",
        ),
        Triple(
            TailscaleSettingsActivity::class.java,
            add(
                TailscaleBean().applyDefaultValues().apply {
                    name = "Tailscale $run"
                    authKey = "tskey-auth-fictional"
                },
            ),
            "authKey",
        ),
        Triple(
            ChainSettingsActivity::class.java,
            add(
                ChainBean().applyDefaultValues().apply {
                    name = "Chain $run"
                    proxies = listOf(socks("Entry $run"), socks("Exit $run"))
                },
            ),
            null,
        ),
        Triple(
            ConfigSettingActivity::class.java,
            add(
                ConfigBean().applyDefaultValues().apply {
                    name = "Config $run"
                    config = "{\"type\": \"direct\"}"
                },
            ),
            null,
        ),
    )

    private fun intent(editor: Class<*>, id: Long) = Intent(context, editor).putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, id)

    private fun <A : ProfileEditorActivity<*>> ready(scenario: ActivityScenario<A>) = await("the draft") {
        var ready = false
        scenario.onActivity { ready = it.ready }
        ready
    }

    @Test
    fun eachEditorShowsItsProfileWithSecretsMasked() {
        look(Theme.DARK_HIGH_CONTRAST, 1, false, false)
        for ((editor, id, secret) in editors()) {
            ActivityScenario.launch<ProfileEditorActivity<*>>(intent(editor, id)).use { scenario ->
                ready(scenario)
                compose.onNodeWithTag(EDITOR_FORM).assertExists()
                if (secret != null) {
                    val field = compose.onNode(hasTestTag(secret), useUnmergedTree = true).fetchSemanticsNode()
                    assertTrue("${editor.simpleName}: $secret masked", field.config.contains(SemanticsProperties.Password))
                    assertFalse(field.config[SemanticsProperties.EditableText].text.contains("fictional"))
                }
                shoot("${editor.simpleName}-dark.png")
            }
        }
    }

    // A change makes Back ask; the editor stays until it is answered.
    @Test
    fun backWithAChangeAsks() {
        val id = add(HysteriaBean().applyDefaultValues().apply { name = "Hysteria $run" })
        ActivityScenario.launch<ProfileEditorActivity<*>>(intent(HysteriaSettingsActivity::class.java, id)).use { scenario ->
            ready(scenario)
            compose.onNodeWithTag(Key.SERVER_SNI).performScrollTo().performTextReplacement("example.org")
            compose.waitForIdle()
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            await("the question") { dialog(R.string.unsaved_changes_prompt) }
            var finishing = true
            scenario.onActivity { finishing = it.isFinishing }
            assertFalse(finishing)
            assertEquals("Hysteria $run", ProfileDatabase.proxyDao.getById(id)!!.displayName())
        }
    }

    // The Hysteria editor with More options open, and the code editor, in each palette with liquid glass off and on.
    @Test
    fun theEditorsInEachPalette() {
        val hysteria = add(
            HysteriaBean().applyDefaultValues().apply {
                name = "Hysteria $run"
                authPayload = "fictional-password"
                serverAddress = "198.51.100.1"
                sni = "example.org"
            },
        )
        DataStore.profileCacheStore.putString(Key.SERVER_CONFIG, "{\n  \"type\": \"direct\",\n  \"tag\": \"direct-out\"\n}")
        for ((palette, theme, night, materialYou) in PALETTES) {
            for (glass in listOf(false, true)) {
                look(theme, night, materialYou, glass)
                val suffix = "$palette-glass-${if (glass) "on" else "off"}"
                ActivityScenario.launch<ProfileEditorActivity<*>>(intent(HysteriaSettingsActivity::class.java, hysteria)).use { scenario ->
                    ready(scenario)
                    compose.onNodeWithTag(EDITOR_MORE).performScrollTo().performClick()
                    shoot("hysteria-$suffix.png")
                }
                ActivityScenario.launch<ConfigEditActivity>(Intent(context, ConfigEditActivity::class.java).putExtra("key", Key.SERVER_CONFIG)).use {
                    compose.onNodeWithTag(ConfigEditActivity.CONFIG_EDITOR).assertExists()
                    shoot("code-editor-$suffix.png")
                }
            }
        }
    }

    // The code editor keeps its document across a rotation, so Undo still takes back what was typed before it.
    @Test
    fun theCodeEditorKeepsItsUndoAcrossARotation() {
        DataStore.profileCacheStore.putString(Key.SERVER_CONFIG, "{}")
        ActivityScenario.launch<ConfigEditActivity>(Intent(context, ConfigEditActivity::class.java).putExtra("key", Key.SERVER_CONFIG)).use { scenario ->
            compose.onNodeWithTag(ConfigEditActivity.CONFIG_EDITOR).assertExists()
            scenario.onActivity { codeEditor(it).insertText("\"typed\"", 7) }
            scenario.recreate()
            compose.onNodeWithTag(ConfigEditActivity.CONFIG_EDITOR).assertExists()
            var text = ""
            scenario.onActivity {
                val editor = codeEditor(it)
                text = editor.text.toString()
                editor.undo()
            }
            assertTrue(text, text.contains("typed"))
            scenario.onActivity { assertFalse(codeEditor(it).text.toString().contains("typed")) }
        }
    }

    // The Sora view inside the Compose screen.
    private fun codeEditor(activity: android.app.Activity): io.github.rosemoe.sora.widget.CodeEditor {
        fun find(view: android.view.View): io.github.rosemoe.sora.widget.CodeEditor? = view as? io.github.rosemoe.sora.widget.CodeEditor
            ?: (view as? android.view.ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { find(group.getChildAt(it)) } }
        return checkNotNull(find(activity.window.decorView))
    }

    private fun look(theme: Int, night: Int, materialYou: Boolean, glass: Boolean) {
        DataStore.appTheme = theme
        DataStore.nightTheme = night
        DataStore.materialYou = materialYou
        DataStore.liquidGlass = glass
        Theme.currentNightMode = -1
        instrumentation.runOnMainSync { AppCompatDelegate.setDefaultNightMode(Theme.getNightMode()) }
    }

    private fun dialog(text: Int) = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(context.getString(text)).orEmpty().isNotEmpty()

    private fun shoot(name: String) {
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        SystemClock.sleep(1_500)
        File(shots, name).outputStream().use { instrumentation.uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (!condition()) {
            check(SystemClock.uptimeMillis() < deadline) { "timed out waiting for $what" }
            SystemClock.sleep(100)
        }
    }

    private companion object {
        // Light is Pink by day; dark is Dark High Contrast; then AMOLED, and Nord with Material You.
        val PALETTES = listOf(
            Quad("light", Theme.PINK, 2, false),
            Quad("dark", Theme.DARK_HIGH_CONTRAST, 1, false),
            Quad("amoled", Theme.AMOLED, 1, false),
            Quad("nord-material-you", Theme.NORD, 1, true),
        )
    }

    private data class Quad(val palette: String, val theme: Int, val night: Int, val materialYou: Boolean)
}
