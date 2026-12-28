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
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import kotlinx.coroutines.CompletableDeferred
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
import xyz.nekobyte.nekobox.fmt.v2ray.VMessBean
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardBean
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.proxy.anytls.AnyTLSBean
import xyz.nekobyte.nekobox.proxy.anytls.AnyTLSSettingsActivity
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import xyz.nekobyte.nekobox.proxy.config.ConfigSettingActivity
import xyz.nekobyte.nekobox.proxy.shadowtls.ShadowTLSBean
import xyz.nekobyte.nekobox.proxy.shadowtls.ShadowTLSSettingsActivity
import xyz.nekobyte.nekobox.support.await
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

    private fun intent(editor: Class<*>, id: Long) = Intent(RuntimeEnvironment.getApplication(), editor).putExtra(ProfileEditorActivity.EXTRA_PROFILE_ID, id)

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
    fun vlessEngineAndGrpcEditsSurviveANewProcessWithoutChangingTheAppSetting() {
        val global = DataStore.proxyEngine
        val profile = add(
            VMessBean().apply {
                alterId = -1
                type = "grpc"
                path = "service"
                initializeDefaultValues()
            },
        )
        val first = open(VMessSettingsActivity::class.java, profile.id)
        compose.onNode(hasTestTag(Key.PROXY_ENGINE) and hasText(app.getString(R.string.proxy_engine_inherit))).performScrollTo().performClick()
        compose.onNode(hasText(app.getString(R.string.proxy_engine_xray_only))).performClick()
        compose.onNode(hasTestTag("grpcAuthority")).performScrollTo().performTextReplacement("rpc.example")
        compose.onNode(hasTestTag("grpcMultiMode")).performScrollTo().performClick()
        val saved = Bundle()
        first.saveInstanceState(saved).pause().stop().destroy()
        assertEquals("", (stored(profile.id) as VMessBean).proxyEngine)

        val restored = open(VMessSettingsActivity::class.java, profile.id, newProcess(saved))
        try {
            assertEquals(Key.ENGINE_XRAY_ONLY, restored.get().value(Key.PROXY_ENGINE))
            restored.get().save()
            await("the restored gRPC profile to save") { restored.get().isFinishing }
            val bean = stored(profile.id) as VMessBean
            assertEquals(Key.ENGINE_XRAY_ONLY, bean.proxyEngine)
            assertEquals("service", bean.path)
            assertEquals("rpc.example", bean.grpcAuthority)
            assertEquals(true, bean.grpcMultiMode)
            assertEquals(global, DataStore.proxyEngine)
        } finally {
            restored.pause().stop().destroy()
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

    // A stored Tailscale node and its row as it is now.
    private fun node(edit: TailscaleBean.() -> Unit = {}) = add(samples().first { it.editor == TailscaleSettingsActivity::class.java }.bean().let { (it as TailscaleBean).apply(edit) })

    private fun tailscale(id: Long) = stored(id) as TailscaleBean

    // Writes the node's settings elsewhere, as the Status screen or the local API does.
    private fun changeNode(id: Long, edit: TailscaleBean.() -> Unit) = ConfigBuilderTestEnv.io {
        val row = ProfileDatabase.proxyDao.getById(id)!!
        ProfileDatabase.proxyDao.updateTailscaleBean(id, row.uuid, row.tailscaleBean!!.clone().apply(edit))
    }

    private fun snackbar(activity: ProfileEditorActivity<*>) = activity.findViewById<android.widget.TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString()

    // The AmneziaWG JSON can carry a header protection key: masked, out of the saved state, its error quoting nothing.
    @Test
    fun theTailscaleAmneziaWgSettingsAreASecret() {
        val stored = "{\"JC\":4,\"JMin\":40,\"JMax\":70,\"S1\":20,\"S2\":30,\"S3\":20,\"S4\":16,\"HeaderProtectionKey\":\"${"07".repeat(32)}\"}"
        val typed = stored.replace("07".repeat(32), "0a".repeat(32))
        val profile = node { amneziaWG = stored }
        val first = open(TailscaleSettingsActivity::class.java, profile.id)
        assertTrue(masked("0707070707"))
        first.get().edit("amneziaWG", typed)
        val saved = Bundle()
        first.saveInstanceState(saved).pause().stop().destroy()
        assertFalse(newProcess(saved).holds("0707070707") || newProcess(saved).holds("0a0a0a0a0a"))

        val second = open(TailscaleSettingsActivity::class.java, profile.id)
        try {
            second.get().edit("amneziaWG", "{\"HeaderProtectionKey\": \"SECRETVALUE\", \"Unknown\": 1}")
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(app.getString(R.string.tailscale_amnezia_wg_unreadable)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            val quoted = compose.onAllNodes(SemanticsMatcher("quotes it") { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { "SECRETVALUE" in it.text } }, useUnmergedTree = true)
            assertTrue(quoted.fetchSemanticsNodes().isEmpty())
        } finally {
            second.pause().stop().destroy()
        }
    }

    // Exit A edited to B here while C was stored from Status: the stored exit moves the baseline only while the form leaves
    // the exit alone, so Save refuses instead of writing B over C.
    @Test
    fun anExitEditedHereIsNotSavedOverOneStoredMeanwhile() {
        val profile = node { exitNode = "100.64.0.1" }
        val controller = open(TailscaleSettingsActivity::class.java, profile.id)
        val activity = controller.get()
        try {
            activity.edit("exitNode", "100.64.0.2")
            changeNode(profile.id) { exitNode = "100.64.0.3" }
            controller.pause().resume()
            idle()
            activity.save()
            await("the refusal") { snackbar(activity) == app.getString(R.string.tailscale_editor_conflict) }
            assertFalse(activity.isFinishing)
            assertEquals("100.64.0.3", tailscale(profile.id).exitNode)
        } finally {
            controller.pause().stop().destroy()
        }

        // Left alone, the exit stored meanwhile is shown and kept by a save of the rest.
        val second = open(TailscaleSettingsActivity::class.java, profile.id)
        try {
            changeNode(profile.id) { exitNode = "100.64.0.4" }
            second.pause().resume()
            await("the stored exit") { second.get().value("exitNode") == "100.64.0.4" }
            second.get().edit("name", "Renamed")
            second.get().save()
            await("the save") { second.get().isFinishing }
            assertEquals("100.64.0.4", tailscale(profile.id).exitNode)
        } finally {
            second.pause().stop().destroy()
        }
    }

    // Save writes only what the form changed over the node as stored now: a hostname changed elsewhere survives a rename.
    @Test
    fun aTailscaleSaveKeepsWhatChangedElsewhere() {
        val profile = node()
        val controller = open(TailscaleSettingsActivity::class.java, profile.id)
        try {
            changeNode(profile.id) { hostname = "tablet" }
            controller.get().edit("name", "Renamed")
            controller.get().save()
            await("the save") { controller.get().isFinishing }
            assertEquals("Renamed", tailscale(profile.id).name)
            assertEquals("tablet", tailscale(profile.id).hostname)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    // A Tailcat key made or removed before the end of the process is marked to be done again: Back asks, Save waits.
    @Test
    fun aTailcatKeyChangeLostWithTheProcessIsMarked() {
        val mac = samples().first { it.editor == TailcatSettingsActivity::class.java }
        for ((stored, typed) in listOf(Pair("", "nodekey:" + "3".repeat(64)), Pair("nodekey:" + "4".repeat(64), ""))) {
            val profile = add(
                (mac.bean() as TailcatBean).apply {
                    clientPublicKey = stored
                    clientPrivateKey = if (stored.isEmpty()) "" else "privkey:" + "4".repeat(64)
                },
            )
            val first = open(TailcatSettingsActivity::class.java, profile.id)
            first.get().edit("clientPrivateKey", if (typed.isEmpty()) "" else "privkey:" + "3".repeat(64))
            first.get().edit("clientPublicKey", typed)
            val saved = Bundle()
            first.saveInstanceState(saved).pause().stop().destroy()
            val restored = open(TailcatSettingsActivity::class.java, profile.id, newProcess(saved))
            val activity = restored.get()
            try {
                assertEquals(stored, activity.value("clientPublicKey"))
                compose.waitUntil(10_000) { compose.onAllNodes(hasText(app.getString(R.string.profile_editor_not_kept)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                activity.save()
                idle()
                assertFalse(activity.isFinishing)
                activity.onBackPressedDispatcher.onBackPressed()
                idle()
                assertEquals(app.getString(R.string.unsaved_changes_prompt), shadowOf(ShadowDialog.getLatestDialog() as AlertDialog).title)
            } finally {
                restored.pause().stop().destroy()
            }
        }
    }

    // A refused save asked for by Send all traffic… opens no rule, neither then nor with a later save.
    @Test
    fun aRefusedSaveOpensNoExitRule() {
        val mac = add(samples().first { it.editor == TailcatSettingsActivity::class.java }.bean())
        val controller = open(TailcatSettingsActivity::class.java, mac.id)
        val activity = controller.get()
        try {
            activity.edit("name", "Mac 2")
            runBlocking(Dispatchers.IO) { ProfileManager.updateBean(mac.id, (stored(mac.id) as TailcatBean).apply { apps = listOf() }) }
            compose.onNode(hasTestTag("tailcatExitRule")).performScrollTo().performClick()
            await("the refusal") { snackbar(activity) == app.getString(R.string.tailcat_changed_meanwhile) }
            assertEquals(null, shadowOf(activity).nextStartedActivity)
            assertFalse(activity.isFinishing)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    // A child's answer that comes to a rebuilt editor before its draft shows is taken once it does.
    @Test
    fun aChildsAnswerBeforeTheDraftShowsIsKept() {
        val config = add(samples().first { it.editor == ConfigSettingActivity::class.java }.bean())
        val controller = open(ConfigSettingActivity::class.java, config.id)
        compose.onNode(hasTestTag(Key.SERVER_CONFIG)).performScrollTo().performClick()
        idle()
        val request = shadowOf(controller.get()).nextStartedActivityForResult.requestCode
        DataStore.profileCacheStore.putString(Key.SERVER_CONFIG, "{\"type\": \"direct\"}")
        controller.recreate()
        controller.get().activityResultRegistry.dispatchResult(request, android.app.Activity.RESULT_OK, null)
        try {
            await("the answer in the draft") { controller.get().value(Key.SERVER_CONFIG) == "{\"type\": \"direct\"}" }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    // Numbers keep main's values: no length cap, an emptied field takes its default, an empty keepalive is refused.
    @Test
    fun numbersKeepMainsValues() {
        val hysteria = add(samples().first().bean())
        val first = open(HysteriaSettingsActivity::class.java, hysteria.id)
        try {
            first.get().edit(Key.SERVER_UPLOAD_SPEED, "100000")
            assertEquals("100000", first.get().value(Key.SERVER_UPLOAD_SPEED))
            first.get().edit(Key.SERVER_HOP_INTERVAL, "")
            first.get().edit(Key.SERVER_HY2_GECKO_MIN_PACKET, "")
            first.get().save()
            await("the save") { first.get().isFinishing }
            val bean = stored(hysteria.id) as HysteriaBean
            assertEquals(100000, bean.uploadMbps)
            assertEquals(10, bean.hopInterval)
            assertEquals(512, bean.geckoMinPacketSize)
        } finally {
            first.pause().stop().destroy()
        }
        val wireGuard = add(samples().first { it.editor == WireGuardSettingsActivity::class.java }.bean())
        val second = open(WireGuardSettingsActivity::class.java, wireGuard.id)
        try {
            second.get().edit("persistentKeepalive", "")
            second.get().save()
            idle()
            assertFalse(second.get().isFinishing)
            assertEquals(25, (stored(wireGuard.id) as WireGuardBean).persistentKeepalive)
        } finally {
            second.pause().stop().destroy()
        }
    }

    // With SNI off, TUIC's SNI shows its value and takes no edits.
    @Test
    fun tuicSniShowsButTakesNoEditsWithSniOff() {
        val tuic = add((samples()[1].bean() as TuicBean).apply { disableSNI = true })
        val controller = open(TuicSettingsActivity::class.java, tuic.id)
        try {
            compose.onNode(hasTestTag(Key.SERVER_SNI)).performScrollTo().assertIsNotEnabled()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    // Holds back the reading of the next drafts until [gate] completes; then reads go on at once.
    private fun holdLoads(gate: CompletableDeferred<Unit>) {
        ProfileEditorActivity.loadGate = { gate.await() }
    }

    private fun release(gate: CompletableDeferred<Unit>) {
        ProfileEditorActivity.loadGate = null
        ProfileEditorActivity.saveGate = null
        gate.complete(Unit)
        idle()
    }

    // The code editor's answer to a rebuilt Config editor whose draft is still loading, then Back: once the draft shows,
    // the answer is in it and Back asks.
    @Test
    fun aChildsAnswerThenBackBeforeTheDraftLoads() {
        val config = add(samples().first { it.editor == ConfigSettingActivity::class.java }.bean())
        val controller = open(ConfigSettingActivity::class.java, config.id)
        compose.onNode(hasTestTag(Key.SERVER_CONFIG)).performScrollTo().performClick()
        idle()
        val request = shadowOf(controller.get()).nextStartedActivityForResult.requestCode
        val gate = CompletableDeferred<Unit>()
        try {
            holdLoads(gate)
            controller.recreate()
            assertFalse(controller.get().ready)
            DataStore.profileCacheStore.putString(Key.SERVER_CONFIG, "{\"type\": \"direct\"}")
            controller.get().activityResultRegistry.dispatchResult(request, android.app.Activity.RESULT_OK, null)
            controller.get().onBackPressedDispatcher.onBackPressed()
            idle()
            assertFalse(controller.get().isFinishing)
        } finally {
            release(gate)
        }
        try {
            await("the draft") { controller.get().ready }
            assertEquals("{\"type\": \"direct\"}", controller.get().value(Key.SERVER_CONFIG))
            assertFalse(controller.get().isFinishing)
            assertEquals(app.getString(R.string.unsaved_changes_prompt), shadowOf(ShadowDialog.getLatestDialog() as AlertDialog).title)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    // Rebuilt twice while the draft loads: the answer that came in between is kept.
    @Test
    fun aChildsAnswerSurvivesTwoRebuildsBeforeTheDraftLoads() {
        val mac = add(samples().first { it.editor == TailcatSettingsActivity::class.java }.bean())
        val controller = open(TailcatSettingsActivity::class.java, mac.id)
        compose.onNode(hasTestTag("apps")).performScrollTo().performClick()
        idle()
        val request = shadowOf(controller.get()).nextStartedActivityForResult.requestCode
        val gate = CompletableDeferred<Unit>()
        try {
            holdLoads(gate)
            controller.recreate()
            val picked = Intent().putExtra(xyz.nekobyte.nekobox.ui.AppPickerActivity.EXTRA_PACKAGES, "test.term\ntest.other")
            controller.get().activityResultRegistry.dispatchResult(request, android.app.Activity.RESULT_OK, picked)
            controller.recreate()
            assertFalse(controller.get().ready)
        } finally {
            release(gate)
        }
        try {
            await("the draft") { controller.get().ready }
            assertEquals("test.term\ntest.other", controller.get().value("apps"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    // The stored exit read on resume before the rebuilt draft loads moves the field and its baseline together: an exit
    // chosen here after that saves over it.
    @Test
    fun aStoredExitReadBeforeTheDraftLoadsMovesFieldAndBaseline() {
        val profile = node { exitNode = "100.64.0.1" }
        val controller = open(TailscaleSettingsActivity::class.java, profile.id)
        changeNode(profile.id) { exitNode = "100.64.0.3" }
        val gate = CompletableDeferred<Unit>()
        try {
            holdLoads(gate)
            controller.recreate()
            // The resume query ends while the draft is held back.
            repeat(30) {
                Thread.sleep(20)
                idle()
            }
            assertFalse(controller.get().ready)
        } finally {
            release(gate)
        }
        try {
            await("the stored exit") { controller.get().ready && controller.get().value("exitNode") == "100.64.0.3" }
            controller.get().edit("exitNode", "100.64.0.4")
            controller.get().save()
            await("the save") { controller.get().isFinishing }
            assertEquals("100.64.0.4", tailscale(profile.id).exitNode)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    // A save that wrote nothing, ended on a rebuilt screen whose draft is still loading: no reload message.
    @Test
    fun aRebuiltNoOpSaveShowsNoReloadMessage() {
        val mac = add(samples().first { it.editor == TailcatSettingsActivity::class.java }.bean())
        val state = DataStore.serviceState
        DataStore.serviceState = xyz.nekobyte.nekobox.bg.BaseService.State.Connected
        org.robolectric.shadows.ShadowToast.reset()
        val controller = open(TailcatSettingsActivity::class.java, mac.id)
        val gate = CompletableDeferred<Unit>()
        try {
            ProfileEditorActivity.saveGate = { gate.await() }
            controller.get().save()
            holdLoads(gate)
            controller.recreate()
        } finally {
            release(gate)
        }
        try {
            await("the save") { controller.get().isFinishing }
            assertFalse(org.robolectric.shadows.ShadowToast.showedToast(app.getString(R.string.tailcat_reload)))
        } finally {
            DataStore.serviceState = state
            controller.pause().stop().destroy()
        }
    }

    // Send all traffic… asked for a save that the end of the process cut off: the restored editor's Apply opens no rule.
    @Test
    fun anExitRuleWhoseSaveEndedWithTheProcessIsDropped() {
        val mac = add(samples().first { it.editor == TailcatSettingsActivity::class.java }.bean())
        val first = open(TailcatSettingsActivity::class.java, mac.id)
        val gate = CompletableDeferred<Unit>()
        val saved = Bundle()
        try {
            ProfileEditorActivity.saveGate = { gate.await() }
            compose.onNode(hasTestTag("tailcatExitRule")).performScrollTo().performClick()
            idle()
            first.saveInstanceState(saved).pause().stop().destroy()
        } finally {
            release(gate)
        }
        val restored = open(TailcatSettingsActivity::class.java, mac.id, newProcess(saved))
        try {
            restored.get().save()
            await("the save") { restored.get().isFinishing }
            assertEquals(null, shadowOf(restored.get()).nextStartedActivity)
        } finally {
            restored.pause().stop().destroy()
        }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
}
