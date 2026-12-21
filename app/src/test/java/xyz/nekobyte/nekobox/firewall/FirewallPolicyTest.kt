package xyz.nekobyte.nekobox.firewall

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.bg.BlockedApps
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ui.BackupFormatV2
import xyz.nekobyte.nekobox.ui.trustedDestination

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FirewallPolicyTest {
    private val shared = mapOf("org.reader" to Installation(10101, 10), "org.books" to Installation(10101, 11))
    private val installed = shared + ("org.clock" to Installation(10102, 12))
    private val ownUid = 10103

    @Test
    fun grantsDoNotSurviveReinstallationOrMembershipChanges() {
        val rule = AppPolicy(wifi = true, isolate = true, trusted = setOf("*.example.org"), exempt = true, until = 2000)
        val policy = FirewallPolicy(known = emptyMap()).withApp(shared, rule, approve = true)
        assertEquals(policy, FirewallPolicy.decode(policy.encode()))
        assertFalse(policy.isNew(shared))
        assertEquals(rule, policy.ruleFor(shared))
        val changed = shared + ("org.books" to Installation(10101, 19))
        assertTrue(policy.isNew(changed))
        assertEquals(AppPolicy(wifi = true, isolate = true), policy.ruleFor(changed))
        assertEquals(AppPolicy(wifi = true, isolate = true), policy.ruleFor(shared + ("org.new" to Installation(10101, 20))))
        assertTrue(BackupFormatV2.isDeviceOnly(FIREWALL_POLICY))
    }

    @Test
    fun snapshotUsesUidsAndForcesEveryRestrictedSiblingIntoTheVpn() {
        val rule = AppPolicy(mobile = true, isolate = true, trusted = setOf("example.net", "10.0.0.0/8"), until = 3010)
        val policy = FirewallPolicy(setOf(FirewallSwitch.BACKGROUND, FirewallSwitch.STRICT_DNS), known = emptyMap())
            .withApp(shared, rule, approve = true)
        val blocks = BlockedApps.resolvePolicy("", installed, ownUid, policy, history = true, now = 3000)
        assertTrue(blocks.captureLan && blocks.needsSignals && blocks.background && blocks.blockNew)
        assertEquals(installed.keys, blocks.packages)
        assertTrue(blocks.affectedBy("org.justinstalled", 10104))
        val json = JSONObject(blocks.policy(listOf("2000::/3")))
        assertEquals(10102, json.getJSONArray("newApps").getInt(0))
        assertEquals(10101, json.getJSONArray("mobile").getInt(0))
        assertEquals(10101, json.getJSONArray("isolated").getInt(0))
        assertEquals(2, json.getJSONObject("trusted").getJSONArray("10101").length())
        assertEquals(3010L, json.getJSONObject("temporary").getLong("10101"))
        assertEquals(2, json.getJSONArray("known").length())
        for (flag in listOf("background", "strictDns", "history", "blockNew")) assertTrue(json.getBoolean(flag))
        assertFalse(blocks.policy().contains("org.reader"))
        assertFalse(JSONObject(blocks.policy()).has("routed"))
    }

    @Test
    fun inactiveOrExpiredExceptionsCannotCreateRules() {
        val missing = FirewallPolicy().withApp(shared, AppPolicy(wifi = true), approve = false)
        val idle = BlockedApps.resolvePolicy("", emptyMap(), ownUid, missing, history = false)
        assertTrue(idle.affectedBy("org.reader", 10101))
        assertFalse(idle.needsSignals)
        assertEquals("", idle.policy())
        val policy = FirewallPolicy().withApp(shared, AppPolicy(exempt = true, until = 250), approve = false)
        assertEquals("", BlockedApps.resolvePolicy("", installed, ownUid, policy, false, 200).policy())
        val blocked = BlockedApps.resolvePolicy("org.reader", installed, ownUid, policy, false, 250)
        assertFalse(JSONObject(blocked.policy()).has("temporary"))
        assertEquals(shared.keys, blocked.packages)
        assertFalse(AppPolicy(until = TEMPORARY_ACCESS_MS + 2).temporary(1))
    }

    @Test
    fun editsCannotOverwriteAnotherScreensBlockedApps() = runBlocking {
        ConfigBuilderTestEnv.reset()
        val store = DataStore.configurationStore
        val draft = FirewallDraft(store.getString(FIREWALL_POLICY), store.getString(Key.BLOCKED_APPS))
        DataStore.blockedApps = "org.clock"
        assertFalse(draft.save(FirewallPolicy(setOf(FirewallSwitch.LOCKDOWN)), shared.keys))
        assertEquals("org.clock", DataStore.blockedApps)
        assertNull(store.getString(FIREWALL_POLICY))
    }

    @Test
    fun trustListRejectsAmbiguousAddressesAndMalformedWildcards() {
        for (entry in listOf("*.example.org", "example.net", "192.0.2.1", "192.0.2.0/24", "2001:db8::/32", "::ffff:c000:201/96")) {
            assertEquals(entry, trustedDestination(entry))
        }
        for (entry in listOf("", "*", "*.invalid..tld", "https://example.org", "01.0.0.1", "192.0.2.1/33", "::1/129", ":::/8", "::ffff:c000:201/64", "0:0:0:0:0:ffff:c000:201/95", "host/24")) {
            assertNull(entry, trustedDestination(entry))
        }
    }
}
