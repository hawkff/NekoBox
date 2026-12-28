package xyz.nekobyte.nekobox.ui

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.proto.WireGuardLease
import xyz.nekobyte.nekobox.bg.proto.WireGuardSessionsUnavailable
import xyz.nekobyte.nekobox.bg.proto.canCheckProfile
import xyz.nekobyte.nekobox.bg.proto.checkProfile
import xyz.nekobyte.nekobox.bg.proto.profileCheckTag
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileTestResult
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardBean
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import xyz.nekobyte.nekobox.proxy.config.ProtocolTemplate
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProfileChecksTest {
    @Before
    fun setUp() = ConfigBuilderTestEnv.reset()

    private fun save(bean: AbstractBean) = ConfigBuilderTestEnv.io {
        val group = ProfileDatabase.groupDao.createGroup(ProxyGroup(ungrouped = true, isSelector = true))
        ProxyEntity(groupId = group).putBean(bean.apply { initializeDefaultValues() }).also { it.id = ProfileDatabase.proxyDao.addProxy(it) }
    }

    @Test
    fun aSelectorMemberUsesOnlyItsOwnTestTag() {
        val profile = save(
            SOCKSBean().apply {
                name = "member"
                serverAddress = "192.0.2.1"
                serverPort = 1080
            },
        )
        assertTrue(profile.canCheckProfile())
        val config = ConfigBuilderTestEnv.io { ProfileTestResult(profile).prepareUrlTest() }
        val tag = config.profileCheckTag(profile.id)
        assertNotNull(tag)
        assertEquals(config.paths.getValue(profile.id).tags.single(), tag)
        assertNull(config.profileCheckTag(profile.id + 1))
        config.profileTagMap = mapOf(profile.id to "direct")
        assertNull(config.profileCheckTag(profile.id))
    }

    @Test
    fun aFullConfigHasNoTestableOutboundEvenWhenItsNameMatchesOne() {
        val profile = save(
            ConfigBean().apply {
                type = 0
                name = "direct"
                config = """{"outbounds":[{"type":"direct","tag":"direct"}]}"""
            },
        )
        assertFalse(profile.canCheckProfile())
        val config = ConfigBuilderTestEnv.io { ProfileTestResult(profile).prepareUrlTest() }
        assertNull(config.profileCheckTag(profile.id))
    }

    @Test
    fun anAutomaticTestOutboundIsRefusedBeforeItCanStart() {
        val profile = save(
            ConfigBean().apply {
                type = 1
                name = "group"
                config = """{"type":"urltest","outbounds":["direct"],"url":"https://example.invalid/"}"""
            },
        )
        val config = ConfigBuilderTestEnv.io { ProfileTestResult(profile).prepareUrlTest() }
        assertNull(config.profileCheckTag(profile.id))
        assertFalse(profile.canCheckProfile())
        for (type in listOf("selector", "auto-selector", "direct", "block", "socks")) {
            profile.configBean!!.config = """{"type":"$type"}"""
            assertEquals(type, type == "socks", profile.canCheckProfile())
        }
    }

    @Test
    fun aNativeXrayProfileUsesItsOwnCheckPath() {
        val profile = save(
            ConfigBean().apply {
                type = 2
                config = ProtocolTemplate.XRAY_VLESS.json
            },
        )
        assertTrue(profile.canCheckProfile())
        val config = ConfigBuilderTestEnv.io { ProfileTestResult(profile).prepareUrlTest() }
        assertNotNull(config.profileCheckTag(profile.id))
    }

    @Test
    fun aHeldWireGuardSessionStopsTheCheckBeforeNativeStartup() {
        val profile = save(
            WireGuardBean().apply {
                serverAddress = "192.0.2.2"
                serverPort = 51820
                localAddress = "10.7.0.2/32"
                privateKey = Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
                peerPublicKey = Base64.getEncoder().encodeToString(ByteArray(32) { 2 })
            },
        )
        val sessions = ConfigBuilderTestEnv.io { ProfileTestResult(profile).prepareUrlTest().wireGuardIdentities.all }
        assertTrue(sessions.isNotEmpty())
        checkNotNull(WireGuardLease.tryAcquire(sessions)).use {
            val failure = runCatching { runBlocking { checkProfile(profile, speed = true) } }.exceptionOrNull()
            assertEquals("wireguard_in_use", (failure as? WireGuardSessionsUnavailable)?.code)
        }
    }

    @Test
    fun serviceResponsesDoNotImplyContentAccess() {
        assertEquals(app.getString(R.string.profile_check_reachable, 204), app.resources.serviceAnswer(204, 204))
        assertEquals(app.getString(R.string.profile_check_portal, 200), app.resources.serviceAnswer(200, 204))
        assertEquals(app.getString(R.string.profile_check_portal, 302), app.resources.serviceAnswer(302, 200))
        assertEquals(app.getString(R.string.profile_check_auth, 401), app.resources.serviceAnswer(401, 401))
        assertEquals(app.getString(R.string.profile_check_denied, 451), app.resources.serviceAnswer(451, 200))
        assertEquals(app.getString(R.string.profile_check_unknown), app.resources.serviceAnswer(0, 200))
    }
}
