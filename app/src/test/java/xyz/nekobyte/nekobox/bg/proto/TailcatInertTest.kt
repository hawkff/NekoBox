package xyz.nekobyte.nekobox.bg.proto

import android.app.Application
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.buildConfig
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.utils.PackageCache

/** Plan 4.6: the reason each Tailcat profile of the running config gives its row and the notification. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TailcatInertTest {
    private val logSink = Logs.sink
    private var groupId = 0L

    @Before
    fun setUp() {
        Logs.sink = {}
        ConfigBuilderTestEnv.reset()
        DataStore.serviceMode = Key.MODE_VPN
        PackageCache.packageMap = mapOf("test.ssh" to 10001, "test.term" to 10003, "test.other" to 10002)
        groupId = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup()) }
        main = add(
            SOCKSBean().apply {
                name = "main"
                serverAddress = "192.0.2.10"
                serverPort = 1080
                protocol = 2
            },
        )
    }

    @After
    fun tearDown() {
        Logs.sink = logSink
    }

    private fun add(bean: AbstractBean) = ConfigBuilderTestEnv.io {
        ProxyEntity(groupId = groupId).apply {
            putBean(bean.apply { initializeDefaultValues() })
            id = ProfileDatabase.proxyDao.addProxy(this)
        }
    }

    private fun tailcat(name: String, app: String, key: String? = null) = add(
        TailcatBean().apply {
            this.name = name
            // Fictional: the alphabet and length of an address, nothing more.
            address = "tcEXAMPLEonlyNOTaREALaddress" + "A".repeat(64)
            apps = listOf(app)
            if (key != null) {
                clientPrivateKey = "privkey:" + key.repeat(64)
                clientPublicKey = "nodekey:" + key.repeat(64)
            }
        },
    )

    private lateinit var main: ProxyEntity

    private fun sidecar(problem: TailcatSidecarProcess.Problem?, config: ConfigBuildResult, id: Long) = TailcatSidecarProcess(config.tailcatSidecars.getValue(id)).apply {
        when (problem) {
            null -> Unit
            TailcatSidecarProcess.Problem.Missing -> start(executable = null, protectPath = "protect_path")
            TailcatSidecarProcess.Problem.Down -> start(executable = "/bin/true", protectPath = null)
            else -> error("not made here")
        }
    }

    @Test
    fun eachProfileSaysWhyItDoesNotServeItsApps() {
        val mac = tailcat("Mac", "test.ssh", key = "1")
        val twin = tailcat("Twin", "test.term", key = "1")
        val missing = tailcat("Missing", "test.other")
        val down = tailcat("Down", "test.down")
        val serving = tailcat("Serving", "test.serving")
        PackageCache.packageMap = PackageCache.packageMap + ("test.down" to 10004) + ("test.serving" to 10005)
        val config = ConfigBuilderTestEnv.io { buildConfig(main) }
        // Mac has no process: a test of this process held its key past the service's wait.
        val processes = mapOf(
            missing.id to sidecar(TailcatSidecarProcess.Problem.Missing, config, missing.id),
            down.id to sidecar(TailcatSidecarProcess.Problem.Down, config, down.id),
            serving.id to sidecar(null, config, serving.id),
        )
        val inert = inertTailcatProfiles(config, processes, emptyMap())
        assertEquals(
            mapOf(
                mac.id to TailcatInert("Mac", app.getString(R.string.tailcat_key_busy)),
                twin.id to TailcatInert("Twin", app.getString(R.string.tailcat_key_shared, "Mac")),
                missing.id to TailcatInert("Missing", app.getString(R.string.tailcat_sidecar_missing)),
                down.id to TailcatInert("Down", app.getString(R.string.tailcat_sidecar_down)),
            ),
            inert,
        )
        // The screens get the reasons alone, by profile id.
        assertEquals(
            JSONObject().put(mac.id.toString(), app.getString(R.string.tailcat_key_busy))
                .put(twin.id.toString(), app.getString(R.string.tailcat_key_shared, "Mac"))
                .put(missing.id.toString(), app.getString(R.string.tailcat_sidecar_missing))
                .put(down.id.toString(), app.getString(R.string.tailcat_sidecar_down)).toString(),
            tailcatStatesJson(inert),
        )
    }

    @Test
    fun aNameThatCouldHoldAnAddressOrAKeyIsShownAsTheProfilesNumber() {
        // Fictional: shaped like what a paste of the address or the key would leave in the name.
        val first = tailcat("Mac privkey:" + "1".repeat(16), "test.ssh", key = "1")
        val twin = tailcat("Twin tcEXAMPLEonlyNOTaREALaddress" + "B".repeat(40), "test.term", key = "1")
        val config = ConfigBuilderTestEnv.io { buildConfig(main) }
        val inert = inertTailcatProfiles(config, emptyMap(), emptyMap())
        assertEquals(TailcatInert("#${first.id}", app.getString(R.string.tailcat_key_busy)), inert[first.id])
        assertEquals(TailcatInert("#${twin.id}", app.getString(R.string.tailcat_key_shared, "#${first.id}")), inert[twin.id])
        assertEquals("Mac", tailcatLabel(ProxyEntity(id = 3).putBean(TailcatBean().apply { name = "Mac" })))
        assertEquals("#4", tailcatLabel(ProxyEntity(id = 4).putBean(TailcatBean().apply { name = "a".repeat(40) })))
    }

    @Test
    fun proxyOnlyModeNamesTheProfilesWithApps() {
        DataStore.serviceMode = Key.MODE_PROXY
        val mac = tailcat("Mac", "test.ssh")
        assertEquals(emptyMap<Long, TailcatInert>(), unservedTailcatProfiles(listOf(mac), vpn = true))
        val config = ConfigBuilderTestEnv.io { buildConfig(main) }
        assertEquals(emptyMap<Long, Any>(), config.tailcatSidecars)
        assertEquals(
            mapOf(mac.id to TailcatInert("Mac", app.getString(R.string.tailcat_needs_vpn))),
            inertTailcatProfiles(config, emptyMap(), unservedTailcatProfiles(listOf(mac), vpn = false)),
        )
    }

    @Test
    @Config(sdk = [28])
    fun beforeAndroid10TheVpnNamesTheProfilesWithApps() {
        val mac = tailcat("Mac", "test.ssh")
        val config = ConfigBuilderTestEnv.io { buildConfig(main) }
        assertEquals(emptyMap<Long, Any>(), config.tailcatSidecars)
        assertEquals(
            mapOf(mac.id to TailcatInert("Mac", app.getString(R.string.tailcat_needs_android_10))),
            inertTailcatProfiles(config, emptyMap(), unservedTailcatProfiles(listOf(mac), vpn = true)),
        )
    }
}
