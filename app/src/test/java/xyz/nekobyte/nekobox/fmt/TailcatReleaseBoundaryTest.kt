package xyz.nekobyte.nekobox.fmt

import android.app.Application
import com.google.gson.JsonParser
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.BuildConfig
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.proxy.config.ConfigBean

/** Run in both the debug and a release unit-test variant: only debug builds may hand the core a tailcat outbound. */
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
            assertTrue(assertThrows(IllegalArgumentException::class.java) { build() }.message!!.contains("tailcat"))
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

    @Test
    fun ordinaryCustomOutbound() {
        val profile = custom(1, tailcat)
        if (BuildConfig.DEBUG) {
            assertTrue(ConfigBuilderTestEnv.io { buildConfig(profile) }.config.contains("tailcat"))
        } else {
            assertThrows(IllegalArgumentException::class.java) { ConfigBuilderTestEnv.io { buildConfig(profile) } }
        }
    }

    @Test
    fun theTypeIsFoundUnderAnyKeyCaseAndDepth() {
        for (config in listOf(
            """{"outbounds":[{"type":"direct"},{"TYPE":"tailcat"}]}""",
            """{"Outbounds":[{"Type":"Tailcat"}]}""",
            """{"route":{"rule_set":[{"rules":[{"type":"tailcat"}]}]}}""",
        )) {
            val tree = JsonParser.parseString(config)
            assertThrows(IllegalArgumentException::class.java) { requireNoTailcatOutside(debug = false, tree) }
            requireNoTailcatOutside(debug = true, tree)
        }
        requireNoTailcatOutside(debug = false, JsonParser.parseString("""{"outbounds":[{"type":"direct","tag":"tailcat"}]}"""))
    }
}
