package xyz.nekobyte.nekobox.ui

import androidx.preference.PreferenceDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Action
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.RoutingProfiles
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.preference.KeyValuePair
import xyz.nekobyte.nekobox.database.preference.OnPreferenceDataStoreChangeListener
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Apply with the VPN running reloads it with a routing profile's settings and rules together. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ServiceReloadTest {
    private val reloads get() = shadowOf(RuntimeEnvironment.getApplication()).broadcastIntents.count { it.action == Action.RELOAD }

    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
        DataStore.configurationStore.remove(Key.ROUTING_PROFILES)
        DataStore.configurationStore.remove(Key.ROUTING_PROFILE_ACTIVE)
        DataStore.configurationStore.remove(Key.ROUTING_PROFILE_OWN)
        DataStore.serviceState = BaseService.State.Connected
        ServiceReload.reset()
    }

    @After
    fun tearDown() {
        DataStore.serviceState = BaseService.State.Idle
        ServiceReload.reset()
    }

    // The switch has written the profile's split tunneling and not yet its rules when Apply is tapped: the reload waits
    // for the rules.
    @Test
    fun applyDuringAProfileSwitchReloadsOnceItsRulesAreIn() = runBlocking {
        withContext(Dispatchers.IO) {
            DataStore.proxyApps = false
            ProfileDatabase.rulesDao.insert(listOf(RuleEntity(name = "mine", domains = "mine.example", outbound = -1)))
            RoutingProfiles.saveLiveAs("Now")
            val rules = JSONArray().put(BackupFormatV2.encodeRule(RuleEntity(name = "theirs", domains = "theirs.example", outbound = -2)))
            val settings = BackupFormatV2.encodeSettings(listOf(KeyValuePair(Key.PROXY_APPS).put(true)))
            val target = RoutingProfiles.store(RoutingProfiles.Profile(0L, "Next", JSONObject().put("rules", rules).put("settings", settings)))
            val settingsIn = CountDownLatch(1)
            val goOn = CountDownLatch(1)
            // Holds the switch right after it writes split tunneling, before its rules.
            val slowSwitch = object : OnPreferenceDataStoreChangeListener {
                override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
                    if (key != Key.PROXY_APPS || settingsIn.count == 0L) return
                    settingsIn.countDown()
                    goOn.await(10, TimeUnit.SECONDS)
                }
            }
            DataStore.configurationStore.registerChangeListener(slowSwitch)
            try {
                val before = reloads
                val switch = async { RoutingProfiles.switchTo(target.id) }
                assertTrue(settingsIn.await(5, TimeUnit.SECONDS))
                val apply = async { ServiceReload.apply() }
                delay(300)
                assertFalse("Apply reloaded before the switch was done", apply.isCompleted)
                assertEquals(before, reloads)
                assertEquals(listOf("mine"), ProfileDatabase.rulesDao.allRules().map { it.name })
                goOn.countDown()
                withTimeout(5_000) {
                    switch.await()
                    apply.await()
                }
                assertEquals(before + 1, reloads)
                assertEquals(listOf("theirs"), ProfileDatabase.rulesDao.allRules().map { it.name })
                assertTrue(DataStore.proxyApps)
            } finally {
                goOn.countDown()
                DataStore.configurationStore.unregisterChangeListener(slowSwitch)
            }
        }
    }
}
