package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.os.Build
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import java.util.UUID

/** The profile the service is connecting to says so, to the eye and to TalkBack, until the connection is up. */
@RunWith(AndroidJUnit4::class)
class ConnectingOutlineDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    // Each run's profile has a name of its own.
    private val name = "connecting-${UUID.randomUUID().toString().substring(0, 8)}"
    private var group = 0L
    private var profile = 0L
    private var savedGroup = 0L
    private var savedProxy = 0L
    private var savedCurrent = 0L
    private var savedState = BaseService.State.Stopped

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        savedGroup = DataStore.selectedGroup
        savedProxy = DataStore.selectedProxy
        savedCurrent = DataStore.currentProfile
        savedState = DataStore.serviceState
        group = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Connecting", userOrder = 1_000_000L))
        profile = ProfileDatabase.proxyDao.addProxy(
            ProxyEntity(groupId = group).putBean(
                SOCKSBean().applyDefaultValues().apply {
                    name = this@ConnectingOutlineDeviceTest.name
                    serverAddress = "192.0.2.1"
                    serverPort = 1080
                },
            ),
        )
        DataStore.selectedGroup = group
        DataStore.selectedProxy = profile
    }

    @After
    fun tearDown() {
        DataStore.serviceState = savedState
        ProfileDatabase.proxyDao.deleteAll(group)
        ProfileDatabase.groupDao.deleteById(group)
        DataStore.selectedGroup = savedGroup
        DataStore.selectedProxy = savedProxy
        DataStore.currentProfile = savedCurrent
    }

    @Test
    fun theProfileBeingConnectedSaysSoUntilItIsUp() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            DataStore.currentProfile = profile
            val connecting = instrumentation.targetContext.getString(R.string.connecting)
            val card = hasTestTag(PROFILE_ROW) and hasText(name)
            compose.waitUntil(20_000) { compose.onAllNodes(card).fetchSemanticsNodes().isNotEmpty() }

            state(scenario, BaseService.State.Connecting)
            compose.onNode(card).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, connecting)).assertIsSelected()

            state(scenario, BaseService.State.Connected)
            compose.onNode(card).assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)).assertIsSelected()
        }
    }

    // The app sets the state and asks Home to refresh, as a connection's progress does.
    private fun state(scenario: ActivityScenario<MainActivity>, state: BaseService.State) {
        DataStore.serviceState = state
        scenario.onActivity { (it.currentScreen() as ConfigurationFragment).refreshProfileState() }
        settle()
    }

    private fun settle() {
        instrumentation.waitForIdleSync()
        Thread.sleep(1500)
    }
}
