package xyz.nekobyte.nekobox.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.PreferenceProxy

/**
 * A Settings row whose key the store lacks shows a value ([settingValue], from the file's default); the app reads one
 * too. They must be the same, for every setting of every Settings file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SettingsDefaultsTest {

    @Test
    fun aRowShowsForAMissingKeyTheValueTheAppReads() {
        ConfigBuilderTestEnv.reset()
        runBlocking { withContext(Dispatchers.IO) { DataStore.configurationStore.replaceAllDurable(emptyList()) } }
        val context = RuntimeEnvironment.getApplication()
        val rows = SettingsPages.files.flatMap { readSettingsSchema(context, it) }.filter { it.key != null && settingValue(it) != null }
        val readers = settingReaders()
        assertEquals("rows the app does not read through DataStore", NOT_READ_THROUGH_DATASTORE, rows.map { it.key!! }.toSet() - readers.keys)
        val differing = rows.filter { it.key in readers }
            .associate { it.key!! to ("${settingValue(it)}" to "${readers.getValue(it.key)()}") }
            .filterValues { (shown, read) -> shown != read }
        assertEquals(emptyMap<String, Pair<String, String>>(), differing)
    }

    @Test
    fun aMissingPortShowsThePortTheAppUses() {
        ConfigBuilderTestEnv.reset()
        DataStore.configurationStore.remove(Key.MIXED_PORT)
        val row = readSettingsSchema(RuntimeEnvironment.getApplication(), R.xml.settings_inbound).single { it.key == Key.MIXED_PORT }
        assertEquals(DataStore.mixedPort.toString(), settingValue(row))
    }

    /** DataStore properties stored under a key of the Settings files, read the way the app reads them. */
    private fun settingReaders(): Map<String, () -> Any?> = DataStore::class.java.declaredFields
        .filter { it.type == PreferenceProxy::class.java }
        .associate { field ->
            field.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val proxy = field.get(DataStore) as PreferenceProxy<Any?>
            proxy.name to { proxy.getter(proxy.name, proxy.defaultValue()) }
        }

    private companion object {
        val NOT_READ_THROUGH_DATASTORE = setOf(
            // Unset reads as "" in SingBoxOptionsUtil, which the core takes as auto, the default shown.
            "domain_strategy_for_remote",
            "domain_strategy_for_direct",
            "domain_strategy_for_server",
            // A computed property (2080 + the user's index), not a stored proxy: aMissingPortShowsThePortTheAppUses.
            "mixedPort",
            // Read through Theme.current, not a stored proxy: ThemeCurrentTest.
            "appTheme",
        )
    }
}
