package xyz.nekobyte.nekobox.fmt

import android.app.Application
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import xyz.nekobyte.nekobox.IPv6Mode
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.preference.KeyValuePair
import xyz.nekobyte.nekobox.database.preference.PublicDatabase

internal object ConfigBuilderTestEnv {
    private var installed = false

    fun reset(dnsHosts: String = "") {
        // Draining the main looper for notices must not bind Room to Robolectric's null service.
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).declareComponentUnbindable(ComponentName(app, "androidx.room.MultiInstanceInvalidationService"))
        installApplication()
        runBlocking {
            withContext(Dispatchers.IO) {
                DataStore.configurationStore.prime()
                ProfileDatabase.proxyDao.reset()
                ProfileDatabase.groupDao.reset()
                ProfileDatabase.rulesDao.reset()
                DataStore.configurationStore.reset()
                DataStore.configurationStore.awaitWrites()
                PublicDatabase.kvPairDao.insert(
                    listOf(
                        KeyValuePair(Key.SERVICE_MODE).put(Key.MODE_PROXY),
                        KeyValuePair(Key.REMOTE_DNS).put("https://resolver.example/dns-query"),
                        KeyValuePair(Key.DIRECT_DNS).put("https://direct.example/dns-query"),
                        KeyValuePair(Key.ENABLE_FAKEDNS).put(false),
                        KeyValuePair(Key.ENABLE_DNS_ROUTING).put(false),
                        KeyValuePair(Key.DNS_HOSTS).put(dnsHosts),
                        KeyValuePair(Key.IPV6_MODE).put(IPv6Mode.ENABLE.toString()),
                        KeyValuePair(Key.TRAFFIC_SNIFFING).put("0"),
                        KeyValuePair(Key.RESOLVE_DESTINATION).put(false),
                        KeyValuePair(Key.ALLOW_ACCESS).put(false),
                        KeyValuePair(Key.GLOBAL_CUSTOM_CONFIG).put(""),
                        KeyValuePair(Key.GLOBAL_MODE).put(false),
                    ),
                )
                DataStore.configurationStore.refreshBlocking()
            }
        }
    }

    fun <T> io(block: () -> T): T = runBlocking { withContext(Dispatchers.IO) { block() } }

    /** Puts [rules] in place of the stored ones, enabled and in this order. */
    fun rules(vararg rules: RuleEntity) = io {
        ProfileDatabase.rulesDao.reset()
        rules.forEachIndexed { index, rule ->
            rule.enabled = true
            rule.userOrder = index.toLong()
            ProfileDatabase.rulesDao.createRule(rule)
        }
    }

    private fun installApplication() {
        if (installed) return
        synchronized(this) {
            if (installed) return
            val base = RuntimeEnvironment.getApplication() as Application
            // Attach the required NekoBox-typed context without calling onCreate(), which starts
            // native initialization that is unavailable in a JVM test.
            val application = NekoBox()
            NekoBox::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply {
                isAccessible = true
                invoke(application, base)
            }
            installed = true
        }
    }
}
