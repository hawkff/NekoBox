package xyz.nekobyte.nekobox.ui.profile

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import androidx.appcompat.app.AlertDialog
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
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
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.ProxyService
import xyz.nekobyte.nekobox.bg.VpnService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.amneziawg.AmneziaWGBean
import xyz.nekobyte.nekobox.fmt.hysteria.HysteriaBean
import xyz.nekobyte.nekobox.fmt.internal.ChainBean
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailcat.FakeTailcatTools
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatTools
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleBean
import xyz.nekobyte.nekobox.fmt.tuic.TuicBean
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardBean
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.proxy.anytls.AnyTLSBean
import xyz.nekobyte.nekobox.proxy.anytls.AnyTLSSettingsActivity
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import xyz.nekobyte.nekobox.proxy.config.ConfigSettingActivity
import xyz.nekobyte.nekobox.proxy.shadowtls.ShadowTLSBean
import xyz.nekobyte.nekobox.proxy.shadowtls.ShadowTLSSettingsActivity
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.utils.PackageCache
import com.google.android.material.R as MaterialR

/**
 * The profile editors of Hysteria, TUIC, WireGuard, AmneziaWG, ShadowTLS, AnyTLS, Tailscale, Tailcat, Chain and Config in
 * the editor form: every field reads and writes its profile byte for byte; after the end of the process the draft comes
 * back without its secrets, which are not in the saved state and must be entered again; a field's error and a secret to
 * enter again keep Save from storing; Back with changes asks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProfileEditorFormTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private var groupId = 0L
    private val bundledTools = TailcatTools.runner

    // Fictional, from the Tailcat address alphabet.
    private val tailcatAddress = "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(application).declareComponentUnbindable(ComponentName(application, "androidx.room.MultiInstanceInvalidationService"))
        // No service runs here: the WireGuard and Tailscale editors ask it and hear nothing.
        for (service in listOf(VpnService::class.java, ProxyService::class.java)) shadowOf(application).declareComponentUnbindable(ComponentName(application, service))
        ConfigBuilderTestEnv.reset()
        TailcatTools.runner = FakeTailcatTools()
        PackageCache.packageMap = mapOf("test.term" to 10003)
        PackageCache.installedApps = emptyMap()
        groupId = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup()) }
        DataStore.selectedGroup = groupId
    }

    @After
    fun tearDown() {
        TailcatTools.runner = bundledTools
    }

    /** One editor: its class, a profile for it with every field it shows set, its name key and one secret's key. */
    private class Sample(val editor: Class<out ProfileEditorActivity<*>>, val bean: () -> AbstractBean, val nameKey: String, val secretKey: String?)

    private fun socks(name: String) = add(
        SOCKSBean().apply {
            this.name = name
            serverAddress = "192.0.2.1"
            serverPort = 1080
            initializeDefaultValues()
        },
    ).id

    private fun samples() = listOf(
        Sample(HysteriaSettingsActivity::class.java, {
            HysteriaBean().apply {
                name = "Hysteria"
                serverAddress = "198.51.100.1"
                serverPorts = "443,8443-8450"
                authPayload = "stored-hysteria-password"
                obfuscation = "stored-obfs-password"
                hysteria2ObfsType = HysteriaBean.OBFS_SALAMANDER
                sni = "example.org"
                caText = "-----BEGIN CERTIFICATE-----\nfictional\n-----END CERTIFICATE-----"
                allowInsecure = true
                uploadMbps = 20
                downloadMbps = 100
                hopInterval = 30
                initializeDefaultValues()
            }
        }, Key.PROFILE_NAME, Key.SERVER_PASSWORD),
        Sample(TuicSettingsActivity::class.java, {
            TuicBean().apply {
                name = "TUIC"
                serverAddress = "198.51.100.2"
                serverPort = 8443
                uuid = "00000000-0000-4000-8000-000000000001"
                token = "stored-tuic-token"
                alpn = "h3"
                sni = "example.org"
                udpRelayMode = "quic"
                congestionController = "bbr"
                reduceRTT = true
                initializeDefaultValues()
            }
        }, Key.PROFILE_NAME, Key.SERVER_PASSWORD),
        Sample(WireGuardSettingsActivity::class.java, {
            WireGuardBean().apply {
                name = "WireGuard"
                serverAddress = "198.51.100.3"
                serverPort = 51820
                localAddress = "10.0.0.2/32"
                privateKey = "c3RvcmVkLXdpcmVndWFyZC1wcml2YXRlLWtleS0xMjM="
                peerPublicKey = "cGVlci1wdWJsaWMta2V5LWZpY3Rpb25hbC0xMjM0NTY="
                peerPreSharedKey = "cHJlLXNoYXJlZC1rZXktZmljdGlvbmFsLTEyMzQ1Njc="
                mtu = 1380
                allowedIPs = "0.0.0.0/0, ::/0"
                persistentKeepalive = 25
                customDnsServers = "1.1.1.1"
                initializeDefaultValues()
            }
        }, "name", "privateKey"),
        Sample(AmneziaWGSettingsActivity::class.java, {
            AmneziaWGBean().apply {
                name = "AmneziaWG"
                serverAddress = "198.51.100.4"
                serverPort = 51820
                localAddress = "10.0.0.3/32"
                privateKey = "c3RvcmVkLWFtbmV6aWF3Zy1wcml2YXRlLWtleS0xMjM="
                peerPublicKey = "cGVlci1wdWJsaWMta2V5LWZpY3Rpb25hbC0xMjM0NTY="
                allowedIPs = "0.0.0.0/0"
                jc = 4
                jmin = 40
                jmax = 70
                h1 = "1"
                h2 = "2"
                h3 = "3"
                h4 = "4"
                initializeDefaultValues()
            }
        }, "name", "privateKey"),
        Sample(ShadowTLSSettingsActivity::class.java, {
            ShadowTLSBean().apply {
                name = "ShadowTLS"
                serverAddress = "198.51.100.5"
                serverPort = 443
                password = "stored-shadowtls-password"
                version = 2
                sni = "example.org"
                alpn = "h2"
                utlsFingerprint = "chrome"
                initializeDefaultValues()
            }
        }, "name", "password"),
        Sample(AnyTLSSettingsActivity::class.java, {
            AnyTLSBean().apply {
                name = "AnyTLS"
                serverAddress = "198.51.100.6"
                serverPort = 443
                password = "stored-anytls-password"
                sni = "example.org"
                utlsFingerprint = "firefox"
                realityPubKey = "cmVhbGl0eS1wdWJsaWMta2V5LWZpY3Rpb25hbA"
                realityShortId = "0123abcd"
                initializeDefaultValues()
            }
        }, "name", "password"),
        Sample(TailscaleSettingsActivity::class.java, {
            TailscaleBean().apply {
                name = "Office"
                authKey = "tskey-auth-stored-fictional"
                controlUrl = "https://control.example.org"
                hostname = "phone"
                exitNode = "100.64.0.1"
                acceptRoutes = true
                initializeDefaultValues()
            }
        }, "name", "authKey"),
        Sample(TailcatSettingsActivity::class.java, {
            TailcatBean().apply {
                name = "Mac"
                address = tailcatAddress
                apps = listOf("test.term")
                exitNode = true
                initializeDefaultValues()
            }
        }, "name", "address"),
        Sample(ChainSettingsActivity::class.java, {
            ChainBean().apply {
                name = "Chain"
                proxies = listOf(socks("a"), socks("b"))
                initializeDefaultValues()
            }
        }, Key.PROFILE_NAME, null),
        Sample(ConfigSettingActivity::class.java, {
            ConfigBean().apply {
                name = "Config"
                type = 1
                config = "{\n  \"type\": \"socks\",\n  \"password\": \"stored-config-password\"\n}"
                initializeDefaultValues()
            }
        }, Key.PROFILE_NAME, Key.SERVER_CONFIG),
    )

    private fun add(bean: AbstractBean): ProxyEntity = if (bean is TailscaleBean) {
        // A node gets its marker as a created profile.
        runBlocking(Dispatchers.IO) { ProfileManager.createProfile(groupId, bean) }
    } else {
        ConfigBuilderTestEnv.io { ProxyEntity(groupId = groupId).apply { putBean(bean) }.apply { id = ProfileDatabase.proxyDao.addProxy(this) } }
    }

    private fun stored(id: Long) = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id) }!!.requireBean()

    private fun intent(editor: Class<*>, id: Long) = Intent(RuntimeEnvironment.getApplication(), editor).putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, id)

    @Suppress("UNCHECKED_CAST")
    private fun open(editor: Class<out ProfileEditorActivity<*>>, id: Long, state: Bundle? = null): ActivityController<ProfileEditorActivity<*>> {
        val controller = Robolectric.buildActivity(editor as Class<ProfileEditorActivity<*>>, intent(editor, id))
        if (state == null) controller.setup() else controller.setup(state)
        await("${editor.simpleName}'s draft") { controller.get().ready }
        return controller
    }

    // The saved state as a new process gets it: written out and read back, without this process's drafts in memory.
    private fun newProcess(saved: Bundle) = Parcel.obtain().run {
        writeBundle(saved)
        setDataPosition(0)
        readBundle(javaClass.classLoader)!!.also { recycle() }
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

    // Every field reads its profile and writes it back as it was.
    @Test
    @Suppress("UNCHECKED_CAST")
    fun everyFieldWritesItsProfileBackByteForByte() {
        for (sample in samples()) {
            val bean = sample.bean()
            val editor = Robolectric.buildActivity(sample.editor as Class<ProfileEditorActivity<AbstractBean>>).get()
            val copy = bean.clone()
            for (field in editor.fields(bean)) field.write(copy, field.read(bean))
            assertArrayEquals(sample.editor.simpleName, KryoConverters.serialize(bean), KryoConverters.serialize(copy))
        }
    }

    @Test
    fun aProfileSavedUnchangedIsStoredByteForByte() {
        for (sample in samples()) {
            val profile = add(sample.bean())
            val before = KryoConverters.serialize(stored(profile.id))
            val controller = open(sample.editor, profile.id)
            try {
                controller.get().save()
                await("${sample.editor.simpleName} to close") { controller.get().isFinishing }
                assertArrayEquals("${sample.editor.simpleName}: the stored bean", before, KryoConverters.serialize(stored(profile.id)))
            } finally {
                controller.pause().stop().destroy()
            }
        }
    }

    @Test
    fun theDraftSurvivesTheEndOfTheProcessButItsSecretsDoNot() {
        for (sample in samples()) {
            val secretKey = sample.secretKey ?: continue
            val name = sample.editor.simpleName
            val profile = add(sample.bean())
            val storedSecret = secretOf(profile.id)
            val storedName = stored(profile.id).name
            val typed = if (secretKey == "address") tailcatAddress.replace("Fictional", "Typedname") else "typed-$name-secret"
            val first = open(sample.editor, profile.id)
            first.get().edit(sample.nameKey, "Edited $name")
            first.get().edit(secretKey, typed)
            val saved = Bundle()
            first.saveInstanceState(saved).pause().stop().destroy()
            val state = newProcess(saved)
            assertFalse("$name: a secret in the saved state", state.holds(storedSecret) || state.holds(typed))

            val restored = open(sample.editor, profile.id, state)
            val activity = restored.get()
            try {
                assertEquals("$name: the edited name", "Edited $name", activity.value(sample.nameKey))
                assertEquals("$name: the stored secret", storedSecret, activity.value(secretKey))
                val again = app.getString(R.string.profile_editor_not_kept)
                compose.waitUntil(10_000) { compose.onAllNodes(hasText(again), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                // Back asks before dropping the restored changes.
                activity.onBackPressedDispatcher.onBackPressed()
                idle()
                assertFalse(activity.isFinishing)
                assertEquals(app.getString(R.string.unsaved_changes_prompt), shadowOf(ShadowDialog.getLatestDialog() as AlertDialog).title)
                (ShadowDialog.getLatestDialog() as AlertDialog).dismiss()
                // Save waits for the secret.
                activity.save()
                idle()
                assertFalse("$name saved without its secret", activity.isFinishing)
                assertEquals(storedName, stored(profile.id).name)
                // Entered again, it is stored with the draft.
                activity.edit(secretKey, typed)
                activity.save()
                await("$name to save") { activity.isFinishing }
                assertEquals("Edited $name", stored(profile.id).name)
                assertEquals(typed, secretOf(profile.id))
            } finally {
                restored.pause().stop().destroy()
            }
        }
    }

    // The secret each sample names, as stored now.
    private fun secretOf(id: Long): String = when (val bean = stored(id)) {
        is HysteriaBean -> bean.authPayload!!
        is TuicBean -> bean.token!!
        is AmneziaWGBean -> bean.privateKey!!
        is WireGuardBean -> bean.privateKey!!
        is ShadowTLSBean -> bean.password!!
        is AnyTLSBean -> bean.password!!
        is TailscaleBean -> bean.authKey!!
        is TailcatBean -> bean.address!!
        is ConfigBean -> bean.config!!
        else -> error("no secret in $bean")
    }

    // Passwords and keys are masked; most can be shown on request, a Tailcat address never.
    @Test
    fun secretsAreMasked() {
        val hysteria = add(samples().first().bean())
        open(HysteriaSettingsActivity::class.java, hysteria.id).let { controller ->
            try {
                assertTrue(masked("stored-hysteria-password"))
            } finally {
                controller.pause().stop().destroy()
            }
        }
        val mac = add(samples().first { it.editor == TailcatSettingsActivity::class.java }.bean())
        open(TailcatSettingsActivity::class.java, mac.id).let { controller ->
            try {
                assertTrue(masked(tailcatAddress))
                val toggle = hasContentDescription(app.getString(MaterialR.string.password_toggle_content_description)) and hasAnyAncestor(hasTestTag("address"))
                assertTrue(compose.onAllNodes(toggle, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            } finally {
                controller.pause().stop().destroy()
            }
        }
    }

    // A field holding [secret] is a password to a screen reader, and no text on screen shows it.
    private fun masked(secret: String): Boolean {
        val password = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password), useUnmergedTree = true).fetchSemanticsNodes()
        val shown = compose.onAllNodes(
            SemanticsMatcher("shows the secret") { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { secret in it.text } ||
                    node.config.getOrNull(SemanticsProperties.EditableText)?.text?.contains(secret) == true
            },
            useUnmergedTree = true,
        ).fetchSemanticsNodes()
        return password.isNotEmpty() && shown.isEmpty()
    }

    // An error under a field keeps Save from storing anything; mended, the form saves.
    @Test
    fun anErrorUnderAFieldKeepsSaveFromStoring() {
        val wireGuard = add(samples().first { it.editor == WireGuardSettingsActivity::class.java }.bean())
        val controller = open(WireGuardSettingsActivity::class.java, wireGuard.id)
        val activity = controller.get()
        try {
            activity.edit("persistentKeepalive", "70000")
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(app.getString(R.string.wireguard_number_out_of_range, 0, 65535)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            activity.save()
            idle()
            assertFalse(activity.isFinishing)
            assertEquals(25, (stored(wireGuard.id) as WireGuardBean).persistentKeepalive)
            activity.edit("persistentKeepalive", "30")
            activity.save()
            await("the save") { activity.isFinishing }
            assertEquals(30, (stored(wireGuard.id) as WireGuardBean).persistentKeepalive)
        } finally {
            controller.pause().stop().destroy()
        }

        // An ECH config that does not read, checked only while ECH is on.
        val hysteria = add(samples().first().bean())
        val second = open(HysteriaSettingsActivity::class.java, hysteria.id)
        try {
            second.get().edit(Key.SERVER_HY2_ECH_ENABLED, "true")
            second.get().edit(Key.SERVER_HY2_ECH_CONFIG, "not an ECH config")
            second.get().save()
            idle()
            assertFalse(second.get().isFinishing)
            assertFalse((stored(hysteria.id) as HysteriaBean).enableECH!!)
            second.get().edit(Key.SERVER_HY2_ECH_ENABLED, "false")
            second.get().save()
            await("the save") { second.get().isFinishing }
        } finally {
            second.pause().stop().destroy()
        }
    }

    // Back with nothing changed closes; with a change, it asks.
    @Test
    fun backAsksOnlyWithChanges() {
        val profile = add(samples()[1].bean())
        val clean = open(TuicSettingsActivity::class.java, profile.id)
        clean.get().onBackPressedDispatcher.onBackPressed()
        idle()
        assertTrue(clean.get().isFinishing)
        clean.pause().stop().destroy()

        val edited = open(TuicSettingsActivity::class.java, profile.id)
        try {
            edited.get().edit(Key.SERVER_SNI, "other.example.org")
            edited.get().onBackPressedDispatcher.onBackPressed()
            idle()
            assertFalse(edited.get().isFinishing)
            assertEquals(app.getString(R.string.unsaved_changes_prompt), shadowOf(ShadowDialog.getLatestDialog() as AlertDialog).title)
        } finally {
            edited.pause().stop().destroy()
        }
    }

    // A WireGuard profile merged from the form and a change made elsewhere must still be one the config builder takes.
    @Test
    fun aWireGuardSaveChecksTheMergedProfile() {
        val profile = add(samples().first { it.editor == WireGuardSettingsActivity::class.java }.bean())
        val controller = open(WireGuardSettingsActivity::class.java, profile.id)
        try {
            // More DNS servers than a WireGuard device takes, set elsewhere while the form was open.
            val servers = (1..65).joinToString("\n") { "10.0.0.$it" }
            runBlocking(Dispatchers.IO) { ProfileManager.updateBean(profile.id, (stored(profile.id) as WireGuardBean).apply { customDnsServers = servers }) }
            val problem = wireGuardDraftProblem(stored(profile.id))!!
            controller.get().edit("mtu", "1300")
            controller.get().save()
            await("the refusal") { controller.get().findViewById<android.widget.TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() == problem }
            assertFalse(controller.get().isFinishing)
            assertEquals(1380, (stored(profile.id) as WireGuardBean).mtu)
        } finally {
            controller.pause().stop().destroy()
        }
    }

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
