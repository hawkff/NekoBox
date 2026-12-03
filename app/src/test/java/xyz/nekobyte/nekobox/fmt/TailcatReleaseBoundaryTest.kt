package xyz.nekobyte.nekobox.fmt

import android.app.Application
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.BuildConfig
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.proxy.config.ConfigBean

/** Run in both the debug and a release unit-test variant: only debug builds may hand the core a hand-written tailcat outbound. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TailcatReleaseBoundaryTest {
    private val tailcat = """{"type":"tailcat","tag":"gate","socket":"tailcat/7-gate.sock"}"""

    @Before
    fun setUp() = ConfigBuilderTestEnv.reset()

    private fun group() = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(ungrouped = true)) }

    private fun add(bean: AbstractBean) = ConfigBuilderTestEnv.io {
        ProxyEntity(groupId = group()).apply {
            putBean(bean)
            id = ProfileDatabase.proxyDao.addProxy(this)
        }
    }

    private fun socks(customConfig: String = "") = add(
        SOCKSBean().apply {
            serverAddress = "192.0.2.10"
            serverPort = 1080
            protocol = 2
            name = "socks"
            customConfigJson = customConfig
            initializeDefaultValues()
        },
    )

    private fun custom(type: Int, config: String) = add(
        ConfigBean().apply {
            name = "custom"
            this.type = type
            this.config = config
            initializeDefaultValues()
        },
    )

    private fun assertOnlyDebugBuilds(profile: ProxyEntity) {
        val build = { ConfigBuilderTestEnv.io { buildConfig(profile) } }
        if (BuildConfig.DEBUG) {
            assertTrue(build().config.contains("tailcat"))
        } else {
            assertEquals(app.getString(R.string.tailcat_outbound_hand_written), assertThrows(IllegalArgumentException::class.java) { build() }.message)
        }
    }

    @Test
    fun fullCustomConfig() = assertOnlyDebugBuilds(custom(0, """{"outbounds":[$tailcat]}"""))

    @Test
    fun globalCustomJson() {
        DataStore.globalCustomConfig = """{"+outbounds":[$tailcat]}"""
        assertOnlyDebugBuilds(socks())
    }

    @Test
    fun profileCustomJson() = assertOnlyDebugBuilds(socks("""{"+outbounds":[$tailcat]}"""))

    // Not even in debug builds: Tailcat profiles build their own, and the debug receiver restarts their sidecars.
    @Test
    fun ordinaryCustomOutbound() {
        val profile = custom(1, tailcat)
        val refused = assertThrows(IllegalArgumentException::class.java) { ConfigBuilderTestEnv.io { buildConfig(profile) } }
        assertEquals(app.getString(R.string.route_proxy_invalid, profile.displayName()), refused.message)
    }

    @Test
    fun fullCustomConfigTheAppCannotRead() {
        // Trailing data: what the app cannot read it refuses instead of forwarding unchecked, in every build.
        val profile = custom(0, """{"outbounds":[$tailcat]} trailing""")
        val refused = assertThrows(IllegalArgumentException::class.java) { ConfigBuilderTestEnv.io { buildConfig(profile) } }
        assertTrue(refused.message!!.contains("not valid JSON"))
    }

    // Tailcat profiles build their outbound in every build; the check above keeps every other one out of release builds.
    @Test
    fun theCoreSwitchIsOnInEveryBuild() {
        val native = TailcatOutboundSwitch.native
        val set = mutableListOf<Boolean>()
        TailcatOutboundSwitch.native = { set.add(it) }
        try {
            TailcatOutboundSwitch.apply()
        } finally {
            TailcatOutboundSwitch.native = native
        }
        assertEquals(listOf(true), set)
    }

    @Test
    fun onlyOutboundAndEndpointTypesCount() {
        for (config in listOf(
            """{"outbounds":[{"type":"direct"},{"TYPE":"tailcat"}]}""",
            """{"Outbounds":[{"Type":"Tailcat"}]}""",
            """{"endpoints":[{"type":"tailcat"}]}""",
        )) {
            val tree = JsonParser.parseString(config)
            assertThrows(IllegalArgumentException::class.java) { requireNoTailcatOutside(debug = false, tree) }
            requireNoTailcatOutside(debug = true, tree)
        }
        // Data that happens to say tailcat: a tag, a rule set's own type field, a nested object.
        for (config in listOf(
            """{"outbounds":[{"type":"direct","tag":"tailcat"}]}""",
            """{"route":{"rule_set":[{"type":"tailcat"}]}}""",
            """{"outbounds":[{"type":"direct","transport":{"type":"tailcat"}}]}""",
        )) {
            requireNoTailcatOutside(debug = false, JsonParser.parseString(config))
        }
    }
}
