package xyz.nekobyte.nekobox.ui

import android.app.Application
import android.content.ComponentName
import android.content.pm.ApplicationInfo
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.api.ApiSettings
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ui.compose.AppSelection
import xyz.nekobyte.nekobox.ui.compose.ListedApp
import xyz.nekobyte.nekobox.ui.compose.pastedAppList
import kotlin.concurrent.thread

/**
 * The split tunneling list and its pending Apply: a change from the screen and one from the local API in between are
 * both kept; a paste must bring packages; a write after an Apply drained the writes stays pending through the reload.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SplitTunnelingListTest {
    private val app = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(app).declareComponentUnbindable(ComponentName(app, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        DataStore.serviceState = BaseService.State.Stopped
        SplitTunnelingReload.stopped()
        SplitTunnelingReload.watch()
    }

    @After
    fun tearDown() {
        DataStore.configurationStore.unregisterChangeListener(SplitTunnelingReload)
        DataStore.serviceState = BaseService.State.Stopped
        SplitTunnelingReload.stopped()
    }

    // The local API writes the list after the screen read it and before it wrote its change: the API's write waits and
    // lands after it, so it is not lost to the screen's.
    @Test
    fun theLocalApisWriteBetweenTheScreensReadAndWriteIsKept() {
        DataStore.individual = "com.example.mail"
        val api = ApiSettings(app) { BaseService.State.Stopped }
        var other: Thread? = null
        var reads = 0
        val selection = AppSelection(
            {
                val current = DataStore.individual
                // The first read shows the list; the second is the toggle's.
                if (++reads == 2) {
                    other = thread { runBlocking { api.patch(JSONObject().put(Key.INDIVIDUAL, "com.example.mail\ncom.example.api"), confirm = true) } }
                    Thread.sleep(300)
                }
                current
            },
            DataStore.individualLock,
        ) { DataStore.individual = it }
        val info = ApplicationInfo().apply {
            packageName = "com.example.browser"
            uid = 10100
        }
        val browser = ListedApp(info, "Browser")
        selection.loaded(listOf(browser))
        selection.toggle(browser)
        other!!.join()
        assertEquals("com.example.mail\ncom.example.api", DataStore.individual)
    }

    @Test
    fun aPasteMustBringPackages() {
        assertNull(pastedAppList("true", android = true))
        assertNull(pastedAppList("false\n", android = true))
        assertEquals(false to "com.example.mail", pastedAppList("false\ncom.example.mail", android = true))
        assertEquals(true to "com.example.mail\ncom.example.browser", pastedAppList("true\ncom.example.mail\n com.example.browser ", android = true))
    }

    // Written after an Apply drained the writes, a change stays pending through the stop of the reload it started, and a
    // stop after that, with no Apply on its way, clears it.
    @Test
    fun aWriteAfterApplyDrainedStaysPendingThroughTheReload() {
        DataStore.serviceState = BaseService.State.Connected
        DataStore.proxyApps = true
        assertTrue(SplitTunnelingReload.pending.value)
        runBlocking { SplitTunnelingReload.apply() }
        assertFalse(SplitTunnelingReload.pending.value)

        DataStore.individual = "com.example.late"
        assertTrue(SplitTunnelingReload.pending.value)
        DataStore.serviceState = BaseService.State.Stopped
        Thread.sleep(100)
        assertTrue(SplitTunnelingReload.pending.value)

        DataStore.serviceState = BaseService.State.Connected
        DataStore.serviceState = BaseService.State.Stopped
        val deadline = System.currentTimeMillis() + 2_000
        while (SplitTunnelingReload.pending.value && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertFalse(SplitTunnelingReload.pending.value)
    }
}
