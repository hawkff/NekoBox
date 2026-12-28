package xyz.nekobyte.nekobox.ui.profile

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.widget.TextView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertAll
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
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
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.http.HttpBean
import xyz.nekobyte.nekobox.fmt.juicity.JuicityBean
import xyz.nekobyte.nekobox.fmt.mieru.MieruBean
import xyz.nekobyte.nekobox.fmt.naive.NaiveBean
import xyz.nekobyte.nekobox.fmt.shadowsocks.ShadowsocksBean
import xyz.nekobyte.nekobox.fmt.shadowsocksr.ShadowsocksRBean
import xyz.nekobyte.nekobox.fmt.snell.SnellBean
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.ssh.SSHBean
import xyz.nekobyte.nekobox.fmt.trojan.TrojanBean
import xyz.nekobyte.nekobox.fmt.v2ray.VMessBean
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.support.await
import xyz.nekobyte.nekobox.ui.compose.EDITOR_SENTENCE
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** The inline profile editors of SOCKS to Mieru and of the V2Ray-like protocols, against the profiles they store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProfileEditorsTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private var controller: ActivityController<out ProfileEditorActivity<*>>? = null
    private var group = 0L

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(application).declareComponentUnbindable(ComponentName(application, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        group = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Editors", userOrder = 1L)) }
    }

    @After
    fun tearDown() = close()

    /** A profile of each kind, every setting the editor shows away from its default. */
    private class Case<B : AbstractBean>(val name: String, val editor: Class<out ProfileEditorActivity<B>>, val bean: () -> B) {
        // The profile's bytes, then with every field read and written back into a copy, as a save that changed all of
        // them would, then written into a new profile, as if typed into a new editor.
        @Suppress("UNCHECKED_CAST")
        fun written(): Triple<ByteArray, ByteArray, ByteArray> {
            val bean = bean()
            val activity = editor.getDeclaredConstructor().newInstance()
            val copy = bean.clone() as B
            val typed = activity.createBean().apply { initializeDefaultValues() }
            for (field in activity.fields(bean)) {
                field.write(copy, field.read(bean))
                field.write(typed, field.read(bean))
            }
            return Triple(KryoConverters.serialize(bean), KryoConverters.serialize(copy), KryoConverters.serialize(typed))
        }
    }

    private val cases = listOf(
        Case("SOCKS", SocksSettingsActivity::class.java) {
            SOCKSBean().apply {
                server("SOCKS home", 1081)
                protocol = SOCKSBean.PROTOCOL_SOCKS5
                username = "alice"
                password = "socks-secret"
                sUoT = true
                initializeDefaultValues()
            }
        },
        Case("HTTP", HttpSettingsActivity::class.java) {
            HttpBean().apply {
                server("HTTP office", 8443)
                username = "bob"
                password = "http-secret"
                security = "tls"
                sni = "proxy.example.org"
                alpn = "h2"
                certificates = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----"
                allowInsecure = true
                utlsFingerprint = "firefox"
                enableMux = true
                muxType = 2
                initializeDefaultValues()
            }
        },
        Case("Shadowsocks", ShadowsocksSettingsActivity::class.java) {
            ShadowsocksBean().apply {
                server("Shadowsocks", 8388)
                method = "2022-blake3-aes-128-gcm"
                password = "ss-secret"
                plugin = "obfs-local;obfs=http;obfs-host=example.org"
                sUoT = true
                enableMux = true
                muxType = 1
                muxMode = 1
                muxMaxConnections = 3
                muxMinStreams = 5
                muxPadding = true
                muxBrutal = true
                muxBrutalUpMbps = 40
                muxBrutalDownMbps = 200
                initializeDefaultValues()
            }
        },
        Case("ShadowsocksR", ShadowsocksRSettingsActivity::class.java) {
            ShadowsocksRBean().apply {
                server("ShadowsocksR", 8389)
                method = "aes-256-cfb"
                password = "ssr-secret"
                protocol = "auth_aes128_md5"
                protocolParam = "64:param"
                obfs = "tls1.2_ticket_auth"
                obfsParam = "example.org"
                initializeDefaultValues()
            }
        },
        Case("Snell", SnellSettingsActivity::class.java) {
            SnellBean().apply {
                server("Snell", 6160)
                psk = "snell-secret"
                version = 3
                network = "udp"
                obfsMode = "tls"
                obfsHost = "example.org"
                reuse = true
                initializeDefaultValues()
            }
        },
        Case("SSH", SSHSettingsActivity::class.java) {
            SSHBean().apply {
                server("SSH", 2222)
                username = "root"
                authType = SSHBean.AUTH_TYPE_PRIVATE_KEY
                password = "ssh-secret"
                privateKey = "-----BEGIN OPENSSH PRIVATE KEY-----\nb3Bl\n-----END OPENSSH PRIVATE KEY-----"
                privateKeyPassphrase = "passphrase"
                publicKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5"
                initializeDefaultValues()
            }
        },
        Case("Naive", NaiveSettingsActivity::class.java) {
            NaiveBean().apply {
                server("Naive", 443)
                username = "carol"
                password = "naive-secret"
                proto = "quic"
                extraHeaders = "X-One: 1\nX-Two: 2"
                sni = "naive.example.org"
                certificates = "-----BEGIN CERTIFICATE-----\nMIIC\n-----END CERTIFICATE-----"
                insecureConcurrency = 2
                sUoT = true
                initializeDefaultValues()
            }
        },
        Case("Juicity", JuicitySettingsActivity::class.java) {
            JuicityBean().apply {
                server("Juicity", 4433)
                uuid = "1c8c8ac0-6a1d-4b7f-9c4b-1f1e2d3c4b5a"
                password = "juicity-secret"
                sni = "juicity.example.org"
                pinnedCertchainSha256 = "pinned"
                allowInsecure = true
                initializeDefaultValues()
            }
        },
        Case("Mieru", MieruSettingsActivity::class.java) {
            MieruBean().apply {
                server("Mieru", 2999)
                protocol = "UDP"
                username = "dave"
                password = "mieru-secret"
                mtu = 1350
                initializeDefaultValues()
            }
        },
        Case("VMess", VMessSettingsActivity::class.java) {
            VMessBean().apply {
                server("VMess", 10086)
                proxyEngine = Key.ENGINE_SING_BOX
                uuid = "b831381d-6324-4d53-ad4f-8cda48b30811"
                alterId = 4
                encryption = "aes-128-gcm"
                type = "ws"
                host = "ws.example.org"
                path = "/ray"
                wsMaxEarlyData = 2048
                earlyDataHeaderName = "Sec-WebSocket-Protocol"
                security = "tls"
                sni = "vmess.example.org"
                alpn = "h2,http/1.1"
                pinnedPeerCertSha256 = "aa11"
                verifyPeerCertByName = "vmess.example.org"
                tlsFragment = true
                packetEncoding = 1
                enableECH = true
                echConfig = "AEX+DQBB"
                enableMux = true
                muxConcurrency = 16
                initializeDefaultValues()
            }
        },
        Case("VLESS", VMessSettingsActivity::class.java) {
            VMessBean().apply {
                server("VLESS", 443)
                proxyEngine = Key.ENGINE_AUTO
                alterId = -1
                uuid = "2d7f4f4a-0d9e-4d0d-bb2f-1a2b3c4d5e6f"
                encryption = "xtls-rprx-vision"
                vlessEncryption = "mlkem768x25519plus.native.0rtt.key"
                type = "xhttp"
                host = "xhttp.example.org"
                path = "/up"
                xhttpMode = "packet-up"
                xhttpExtra = "{\"xPaddingBytes\":\"100-1000\"}"
                security = "tls"
                sni = "www.example.com"
                utlsFingerprint = "chrome"
                realityPubKey = "jNXHt1yRo0vDuchQlIP6Z0ZvjT3KtzVI-T4E7RoLJS0"
                realityShortId = "6ba85179e30d4fc2"
                initializeDefaultValues()
            }
        },
        Case("Trojan", TrojanSettingsActivity::class.java) {
            TrojanBean().apply {
                server("Trojan", 8443)
                proxyEngine = Key.ENGINE_XRAY
                password = "trojan-secret"
                type = "kcp"
                mKcpSeed = "kcp-seed"
                headerType = "wechat-video"
                kcpMtu = 1350
                kcpTti = 20
                kcpCwndMultiplier = 2
                kcpLegacy = true
                security = "tls"
                sni = "trojan.example.org"
                initializeDefaultValues()
            }
        },
    )

    private fun AbstractBean.server(name: String, port: Int) {
        this.name = name
        serverAddress = "192.0.2.${port % 200}"
        serverPort = port
    }

    // The fields map every setting a profile stores, both ways.
    @Test
    fun everyFieldWrittenBackAsReadKeepsTheProfilesBytes() {
        for (case in cases) {
            val (stored, writtenBack, typed) = case.written()
            assertArrayEquals("${case.name} written back", stored, writtenBack)
            assertArrayEquals("${case.name} typed anew", stored, typed)
        }
    }

    // Saved unchanged, a profile keeps its bytes; with a new name, all but the name.
    @Test
    fun aProfileSavedUnchangedOrRenamedKeepsItsOtherBytes() {
        for (case in cases) {
            val stored = case.bean()
            val id = store(stored)
            val before = bytes(id)
            open(case.editor, id)
            save()
            await("${case.name} saved unchanged") { controller!!.get().isFinishing }
            assertArrayEquals(case.name, before, bytes(id))

            open(case.editor, id)
            compose.onNode(nameField).performTextReplacement("Renamed")
            save()
            await("${case.name} renamed") { controller!!.get().isFinishing }
            val renamed = bean(id)
            assertEquals(case.name, "Renamed", renamed.name)
            renamed.name = stored.name
            assertArrayEquals(case.name, before, KryoConverters.serialize(renamed))
        }
    }

    @Test
    fun engineCanFollowTheAppAgainAndIsNotOfferedForHttp() {
        open(HttpSettingsActivity::class.java, store(HttpBean().apply { initializeDefaultValues() }))
        compose.onNode(hasTestTag(Key.PROXY_ENGINE)).assertDoesNotExist()

        val id = store(cases.first { it.name == "Trojan" }.bean())
        val editor = open(TrojanSettingsActivity::class.java, id)
        compose.onNode(hasTestTag(Key.PROXY_ENGINE) and hasText(app.getString(R.string.proxy_engine_xray))).assertExists()
        compose.onNode(hasTestTag("grpcAuthority")).assertDoesNotExist()
        compose.onNode(hasTestTag("grpcMultiMode")).assertDoesNotExist()
        pick(R.string.proxy_engine, app.getString(R.string.proxy_engine_inherit))
        save()
        await("the engine reset") { editor.isFinishing }
        val saved = bean(id) as TrojanBean
        assertEquals("", saved.proxyEngine)
        assertEquals("trojan-secret", saved.password)
        assertEquals(true, saved.kcpLegacy)
    }

    // A port the core cannot dial says so under the field and keeps the profile from being saved.
    @Test
    fun anInvalidPortBlocksSave() {
        val id = store(cases.first().bean())
        val editor = open(SocksSettingsActivity::class.java, id)
        compose.onNode(hasText(app.getString(R.string.server_port)) and hasSetTextAction()).performTextReplacement("70000")
        compose.onNode(hasText(app.getString(R.string.profile_editor_port_invalid)), useUnmergedTree = true).assertExists()
        save()
        idle()
        assertFalse(editor.isFinishing)
        assertEquals(1081, bean(id).serverPort)
    }

    // Save writes only what changed here over the profile as stored now; a field changed both here and elsewhere stops it.
    @Test
    fun saveMergesWithChangesElsewhereAndRefusesAConflict() {
        val id = store(cases.first().bean())
        val first = open(SocksSettingsActivity::class.java, id)
        compose.onNode(nameField).performTextReplacement("Home")
        change(id) { serverPort = 1090 }
        save()
        await("the save") { first.isFinishing }
        assertEquals("Home", bean(id).name)
        assertEquals(1090, bean(id).serverPort)

        val second = open(SocksSettingsActivity::class.java, id)
        compose.onNode(nameField).performTextReplacement("Office")
        change(id) { name = "Lab" }
        save()
        val conflict = app.getString(R.string.profile_editor_conflict)
        await("the conflict") { second.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() == conflict }
        assertFalse(second.isFinishing)
        assertEquals("Lab", bean(id).name)
    }

    // The sentence on top is made anew off the main thread, a moment after typing stops.
    @Test
    fun theSentenceFollowsAnEdit() {
        open(SocksSettingsActivity::class.java, store(cases.first().bean()))
        compose.onNode(hasText(app.getString(R.string.server_address)) and hasSetTextAction()).performTextReplacement("198.51.100.9")
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(EDITOR_SENTENCE) and hasText("198.51.100.9", substring = true)).fetchSemanticsNodes().isNotEmpty() }
    }

    // A port typed with a leading zero is the port another screen stored meanwhile: no conflict.
    @Test
    fun aNumberTypedWithALeadingZeroIsThatNumber() {
        val id = store(cases.first().bean())
        val editor = open(SocksSettingsActivity::class.java, id)
        compose.onNode(hasText(app.getString(R.string.server_port)) and hasSetTextAction()).performTextReplacement("01090")
        change(id) { serverPort = 1090 }
        save()
        await("the save") { editor.isFinishing }
        assertEquals(1090, bean(id).serverPort)
    }

    // A save under way when the editor is rebuilt ends there: the rebuilt editor closes once it is stored, and a second
    // tap meanwhile stores nothing more.
    @Test
    fun aSaveUnderWayEndsInTheRebuiltEditor() {
        val intent = Intent(RuntimeEnvironment.getApplication(), SocksSettingsActivity::class.java).putExtra(ProfileEditorActivity.EXTRA_GROUP_ID, group)
        val editor = Robolectric.buildActivity(SocksSettingsActivity::class.java, intent).setup().also { controller = it }
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(EDITOR_SENTENCE)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(nameField).performTextReplacement("Held")
        whileTheDatabaseIsHeld {
            save()
            editor.recreate()
            // The rebuilt editor shows the draft, its fields disabled while the save runs.
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(app.getString(R.string.profile_name)) and hasText("Held")).fetchSemanticsNodes().isNotEmpty() }
            save()
        }
        await("the rebuilt editor to close") { editor.get().isFinishing }
        idle()
        assertEquals(listOf("Held"), ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getByGroup(group) }.map { it.requireBean().name })
    }

    // A shown password stays with its row: switched to key sign-in, the private key and its passphrase are masked.
    @Test
    fun aShownSecretStaysWithItsRow() {
        val id = store(
            SSHBean().apply {
                initializeDefaultValues()
                name = "SSH"
                authType = SSHBean.AUTH_TYPE_PASSWORD
                password = "ssh-secret"
            },
        )
        open(SSHSettingsActivity::class.java, id)
        val toggle = hasContentDescription(app.getString(com.google.android.material.R.string.password_toggle_content_description))
        compose.onNode(toggle).performSemanticsAction(SemanticsActions.OnClick)
        compose.onNode(toggle).assertIsOn()
        pick(R.string.hysteria_auth_type, app.getString(R.string.ssh_public_key))
        compose.onNode(hasText(app.getString(R.string.ssh_private_key)) and hasSetTextAction()).assertExists()
        compose.onAllNodes(toggle).assertCountEquals(2).assertAll(isOff())
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)).assertCountEquals(2)
    }

    // While a save runs, the form takes no edits and offers no other action on the profile.
    @Test
    fun aSaveUnderWayTakesNoEdits() {
        val id = store(cases.first().bean())
        val editor = open(SocksSettingsActivity::class.java, id)
        compose.onNode(nameField).performTextReplacement("Saved name")
        whileTheDatabaseIsHeld {
            save()
            compose.onNode(hasText(app.getString(R.string.profile_name)) and hasText("Saved name")).assertIsNotEnabled()
            compose.onNode(hasContentDescription(app.getString(R.string.more_options))).assertDoesNotExist()
            compose.onNode(hasContentDescription(app.getString(R.string.delete))).assertDoesNotExist()
        }
        await("the save") { editor.isFinishing }
        assertEquals("Saved name", bean(id).name)
    }

    // VMess's Alter ID takes digits alone: a pasted -1, which would make the profile VLESS, keeps only its digits.
    @Test
    fun theAlterIdTakesNoSign() {
        val id = store(
            VMessBean().apply {
                initializeDefaultValues()
                name = "VMess"
                alterId = 4
            },
        )
        val editor = open(VMessSettingsActivity::class.java, id)
        val alterId = hasText(app.getString(R.string.alter_id)) and hasSetTextAction()
        compose.onNode(alterId).performTextReplacement("-1")
        compose.onNode(alterId and hasText("1")).assertExists()
        compose.onNode(alterId).performTextReplacement("1234567")
        compose.onNode(alterId and hasText("12345")).assertExists()
        save()
        await("the save") { editor.isFinishing }
        val saved = bean(id) as VMessBean
        assertEquals(12345, saved.alterId)
        assertFalse(saved.isVLESS)
    }

    // Settings stored together are merged together: the plugin's options changed here while it was removed elsewhere, or
    // Snell taken to version 2 here while it was switched to UDP elsewhere, write nothing and say so.
    @Test
    fun linkedSettingsChangedOnBothSidesAreAConflict() {
        val shadowsocks = store(
            ShadowsocksBean().apply {
                initializeDefaultValues()
                name = "Shadowsocks"
                plugin = "obfs-local;obfs=http"
            },
        )
        val first = open(ShadowsocksSettingsActivity::class.java, shadowsocks)
        compose.onNode(hasText(app.getString(R.string.plugin_configure)) and hasSetTextAction()).performScrollTo().performTextReplacement("obfs=tls")
        change(shadowsocks) { (this as ShadowsocksBean).plugin = "" }
        save()
        awaitConflict(first)
        assertEquals("", (bean(shadowsocks) as ShadowsocksBean).plugin)

        val snell = store(
            SnellBean().apply {
                initializeDefaultValues()
                name = "Snell"
                version = 3
                network = ""
            },
        )
        val second = open(SnellSettingsActivity::class.java, snell)
        pick(R.string.snell_version, "2")
        change(snell) { (this as SnellBean).network = "udp" }
        save()
        awaitConflict(second)
        val stored = bean(snell) as SnellBean
        assertEquals(3 to "udp", stored.version to stored.network)
    }

    // A change here that the stored profile would drop a setting with (SSH's password for key sign-in, Mieru's MTU for
    // TCP, a WebSocket host for plain TCP) is a conflict when that setting was changed elsewhere meanwhile: the stored bytes
    // stay as they are. Without a change elsewhere, the same switch saves.
    @Test
    fun aSettingChangedElsewhereThatThisSaveWouldDropIsAConflict() {
        class Drop(val editor: Class<out ProfileEditorActivity<*>>, val stored: AbstractBean, val title: Int, val option: String, val elsewhere: AbstractBean.() -> Unit)
        val drops = listOf(
            Drop(
                SSHSettingsActivity::class.java,
                SSHBean().apply {
                    initializeDefaultValues()
                    authType = SSHBean.AUTH_TYPE_PASSWORD
                    password = "old-password"
                },
                R.string.hysteria_auth_type,
                app.getString(R.string.ssh_public_key),
            ) { (this as SSHBean).password = "new-password" },
            // MTU 1300 elsewhere: not 1400, Mieru's default, which a profile stored without its MTU reads back as anyway.
            Drop(
                MieruSettingsActivity::class.java,
                MieruBean().apply {
                    initializeDefaultValues()
                    protocol = "UDP"
                    mtu = 1350
                },
                R.string.protocol,
                "TCP",
            ) { (this as MieruBean).mtu = 1300 },
            Drop(
                VMessSettingsActivity::class.java,
                VMessBean().apply {
                    initializeDefaultValues()
                    type = "ws"
                    host = "one.example.org"
                },
                R.string.network,
                "TCP",
            ) { (this as VMessBean).host = "two.example.org" },
        )
        for (drop in drops) {
            val id = store(drop.stored)
            val editor = open(drop.editor, id)
            pick(drop.title, drop.option)
            change(id, drop.elsewhere)
            val before = bytes(id)
            save()
            awaitConflict(editor)
            assertArrayEquals(drop.editor.simpleName, before, bytes(id))
        }
        val ssh = store(drops.first().stored)
        val editor = open(SSHSettingsActivity::class.java, ssh)
        pick(R.string.hysteria_auth_type, app.getString(R.string.ssh_public_key))
        save()
        await("the save") { editor.isFinishing }
        assertEquals(SSHBean.AUTH_TYPE_PRIVATE_KEY, (bean(ssh) as SSHBean).authType)
    }

    // Changes made in both editors, or made here over a setting another editor removed, that the merge would drop: the
    // plugin's options set to obfs=tls in both, then cleared with the plugin here; options typed while the plugin was
    // removed elsewhere; an SSH password set to the same value in both, then dropped here for key sign-in. Each refuses and
    // leaves the stored bytes as they are.
    @Test
    fun overlappingChangesTheMergeWouldDropAreAConflict() {
        val both = store(
            ShadowsocksBean().apply {
                initializeDefaultValues()
                plugin = "obfs-local;obfs=http"
            },
        )
        var editor = open(ShadowsocksSettingsActivity::class.java, both)
        compose.onNode(hasText(app.getString(R.string.plugin_configure)) and hasSetTextAction()).performScrollTo().performTextReplacement("obfs=tls")
        // The first plugin choice is none.
        pickAt(R.string.plugin, 0)
        change(both) { (this as ShadowsocksBean).plugin = "obfs-local;obfs=tls" }
        var before = bytes(both)
        save()
        awaitConflict(editor)
        assertArrayEquals(before, bytes(both))

        val removed = store(
            ShadowsocksBean().apply {
                initializeDefaultValues()
                plugin = "obfs-local;"
            },
        )
        editor = open(ShadowsocksSettingsActivity::class.java, removed)
        compose.onNode(hasText(app.getString(R.string.plugin_configure)) and hasSetTextAction()).performScrollTo().performTextReplacement("obfs=http")
        change(removed) { (this as ShadowsocksBean).plugin = "" }
        before = bytes(removed)
        save()
        awaitConflict(editor)
        assertArrayEquals(before, bytes(removed))

        val ssh = store(
            SSHBean().apply {
                initializeDefaultValues()
                authType = SSHBean.AUTH_TYPE_PASSWORD
                password = "password-a"
            },
        )
        editor = open(SSHSettingsActivity::class.java, ssh)
        compose.onNode(hasText(app.getString(R.string.password)) and hasSetTextAction()).performTextReplacement("password-b")
        pick(R.string.hysteria_auth_type, app.getString(R.string.ssh_public_key))
        change(ssh) { (this as SSHBean).password = "password-b" }
        before = bytes(ssh)
        save()
        awaitConflict(editor)
        assertArrayEquals(before, bytes(ssh))
    }

    // A profile stored the way the form would not make it (a Snell v2 with UDP, as an import can bring) keeps what this
    // editor did not change: a save of its custom JSON alone, or of a rename, leaves version 2 and UDP as they are.
    @Test
    fun aStoredMismatchStaysWhenOtherSettingsAreSaved() {
        fun imported() = store(
            SnellBean().apply {
                initializeDefaultValues()
                name = "Imported"
                version = 2
                network = "udp"
            },
        )
        val json = imported()
        var editor = open(SnellSettingsActivity::class.java, json)
        compose.onNode(hasContentDescription(app.getString(R.string.more_options)) and hasClickAction()).performClick()
        compose.onNode(hasText(app.getString(R.string.custom_outbound_json)) and hasClickAction()).performClick()
        var request: Int? = null
        val deadline = System.currentTimeMillis() + 10_000
        while (request == null) {
            check(System.currentTimeMillis() < deadline) { "the code editor never opened" }
            shadowOf(Looper.getMainLooper()).idle()
            request = shadowOf(editor).nextStartedActivityForResult?.requestCode
        }
        DataStore.serverCustomOutbound = "{\"tag\":\"json-only\"}"
        editor.activityResultRegistry.dispatchResult(request, Activity.RESULT_OK, Intent())
        idle()
        save()
        await("the JSON save") { editor.isFinishing }
        var stored = bean(json) as SnellBean
        assertEquals(listOf("2", "udp", "{\"tag\":\"json-only\"}"), listOf(stored.version.toString(), stored.network, stored.customOutboundJson))

        val renamed = imported()
        editor = open(SnellSettingsActivity::class.java, renamed)
        compose.onNode(nameField).performTextReplacement("Renamed")
        save()
        await("the rename") { editor.isFinishing }
        stored = bean(renamed) as SnellBean
        assertEquals(listOf("Renamed", "2", "udp"), listOf(stored.name, stored.version.toString(), stored.network))
    }

    // A new profile shows the schema's mKCP multiplier, 20, and is not changed by it: leaving asks nothing.
    @Test
    fun aNewProfileShowsTheSchemaDefaultsUnchanged() {
        val intent = Intent(RuntimeEnvironment.getApplication(), VMessSettingsActivity::class.java).putExtra(ProfileEditorActivity.EXTRA_GROUP_ID, group)
        val editor = Robolectric.buildActivity(VMessSettingsActivity::class.java, intent).setup().also { controller = it }.get()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(EDITOR_SENTENCE)).fetchSemanticsNodes().isNotEmpty() }
        pick(R.string.network, "mKCP")
        compose.onNode(hasText(app.getString(R.string.kcp_cwnd_multiplier)) and hasText("20")).assertExists()
        pick(R.string.network, "TCP")
        editor.onBackPressedDispatcher.onBackPressed()
        idle()
        assertTrue(editor.isFinishing)
    }

    // Opens the choice row [title] and picks [option] in its dialog.
    private fun pick(title: Int, option: String) {
        compose.onNode(hasText(app.getString(title)) and hasClickAction()).performScrollTo().performClick()
        compose.onNode(hasText(option) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).performClick()
        compose.waitForIdle()
    }

    // Opens the choice row [title] and picks its option at [index], for an option without a name.
    private fun pickAt(title: Int, index: Int) {
        compose.onNode(hasText(app.getString(title)) and hasClickAction()).performScrollTo().performClick()
        compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))[index].performClick()
        compose.waitForIdle()
    }

    private fun awaitConflict(editor: ProfileEditorActivity<*>) {
        val conflict = app.getString(R.string.profile_editor_conflict)
        fun shown() = editor.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString()
        try {
            await("the conflict") { shown() == conflict }
        } catch (e: IllegalStateException) {
            throw AssertionError("${editor.javaClass.simpleName}: no conflict; finishing ${editor.isFinishing}, message ${shown()}", e)
        }
        assertFalse(editor.isFinishing)
    }

    // A new profile goes to the group it was opened for, with what was typed.
    @Test
    fun aNewProfileIsStoredInItsGroup() {
        val intent = Intent(RuntimeEnvironment.getApplication(), ShadowsocksSettingsActivity::class.java).putExtra(ProfileEditorActivity.EXTRA_GROUP_ID, group)
        val editor = Robolectric.buildActivity(ShadowsocksSettingsActivity::class.java, intent).setup().also { controller = it }.get()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(EDITOR_SENTENCE)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(nameField).performTextReplacement("New Shadowsocks")
        compose.onNode(hasText(app.getString(R.string.server_address)) and hasSetTextAction()).performTextReplacement("198.51.100.6")
        compose.onNode(hasText(app.getString(R.string.password)) and hasSetTextAction()).performScrollTo().performTextReplacement("new-secret")
        save()
        await("the new profile") { editor.isFinishing }
        val created = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getByGroup(group) }.single().requireBean() as ShadowsocksBean
        assertEquals("New Shadowsocks", created.name)
        assertEquals("198.51.100.6", created.serverAddress)
        assertEquals("new-secret", created.password)
    }

    // Trojan's password is under the user ID's row, named Password.
    @Test
    fun aNewTrojanProfileTakesItsPasswordFromThePasswordRow() {
        val intent = Intent(RuntimeEnvironment.getApplication(), TrojanSettingsActivity::class.java).putExtra(ProfileEditorActivity.EXTRA_GROUP_ID, group)
        val editor = Robolectric.buildActivity(TrojanSettingsActivity::class.java, intent).setup().also { controller = it }.get()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(EDITOR_SENTENCE)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(nameField).performTextReplacement("New Trojan")
        compose.onNode(hasText(app.getString(R.string.server_address)) and hasSetTextAction()).performTextReplacement("198.51.100.7")
        compose.onNode(hasText(app.getString(R.string.password)) and hasSetTextAction()).performScrollTo().performTextReplacement("new-secret")
        save()
        await("the new profile") { editor.isFinishing }
        val created = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getByGroup(group) }.single().requireBean() as TrojanBean
        assertEquals("New Trojan", created.name)
        assertEquals("198.51.100.7", created.serverAddress)
        assertEquals("new-secret", created.password)
    }

    // A secret is masked: a screen reader hears a password field, and its text is not shown.
    @Test
    fun secretsAreMasked() {
        val id = store(cases.first().bean())
        open(SocksSettingsActivity::class.java, id)
        val password = hasText(app.getString(R.string.password_opt)) and hasSetTextAction()
        compose.onNode(password and SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)).assertExists()
    }

    private val nameField get() = hasText(app.getString(R.string.profile_name)) and hasSetTextAction()

    private fun store(bean: AbstractBean) = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = group).putBean(bean)) }

    private fun bean(id: Long) = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id) }!!.requireBean()

    private fun bytes(id: Long) = KryoConverters.serialize(bean(id))

    private fun change(id: Long, block: AbstractBean.() -> Unit) = ConfigBuilderTestEnv.io {
        ProfileDatabase.proxyDao.getById(id)!!.let { ProfileDatabase.proxyDao.updateProxy(it.putBean(it.requireBean().apply(block))) }
    }

    private fun open(editor: Class<out ProfileEditorActivity<*>>, id: Long): ProfileEditorActivity<*> {
        close()
        val intent = Intent(RuntimeEnvironment.getApplication(), editor).putExtra(ProfileEditorActivity.EXTRA_PROFILE_ID, id)
        val opened = Robolectric.buildActivity(editor, intent).setup().also { controller = it }.get()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(EDITOR_SENTENCE)).fetchSemanticsNodes().isNotEmpty() }
        return opened
    }

    private fun close() {
        controller?.takeIf { !it.get().isDestroyed }?.pause()?.stop()?.destroy()
        controller = null
    }

    // Runs [block] while another thread holds the database, so a save waits in its write; then lets it go, also when
    // [block] fails, so later tests are not held.
    private fun whileTheDatabaseIsHeld(block: () -> Unit) {
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = thread {
            ProfileDatabase.instance.runInTransaction {
                holding.countDown()
                release.await()
            }
        }
        holding.await()
        try {
            block()
        } finally {
            release.countDown()
            holder.join()
        }
    }

    private fun save() = compose.onNode(hasContentDescription(app.getString(R.string.apply)) and hasClickAction()).performClick()

    private fun idle() {
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }
}
