package xyz.nekobyte.nekobox.bg

import android.app.Application
import android.content.Intent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Action
import java.lang.reflect.Proxy

/**
 * Action.TAILCAT_CHANGED, which any process sends after it deleted or changed a Tailcat profile whatever it last heard
 * of the service's state: the service decides. A running VPN reloads; a proxy-only service, or a stopped one, does not.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BaseServiceTailcatChangeTest {
    @Test
    fun aRunningVpnReloads() {
        assertTrue(reloadsForTailcatChange(vpn = true, BaseService.State.Connected))
        assertTrue(reloadsForTailcatChange(vpn = true, BaseService.State.Connecting))
        assertFalse(reloadsForTailcatChange(vpn = true, BaseService.State.Stopping))
        assertFalse(reloadsForTailcatChange(vpn = true, BaseService.State.Stopped))
        assertFalse(reloadsForTailcatChange(vpn = false, BaseService.State.Connected))
    }

    // Below Android 10 the VPN runs no Tailcat profile either.
    @Test
    @Config(sdk = [28])
    fun aVpnBeforeAndroid10DoesNotReload() {
        assertFalse(reloadsForTailcatChange(vpn = true, BaseService.State.Connected))
    }

    @Test
    fun aRunningProxyOnlyServiceIgnoresIt() {
        var reloads = 0
        lateinit var data: BaseService.Data
        val service = Proxy.newProxyInstance(BaseService.Interface::class.java.classLoader, arrayOf(BaseService.Interface::class.java)) { _, method, _ ->
            when (method.name) {
                "getData" -> data

                "reload" -> {
                    reloads++
                    null
                }

                else -> error("Unexpected service operation: ${method.name}")
            }
        } as BaseService.Interface
        data = BaseService.Data(service)
        data.state = BaseService.State.Connected
        try {
            val context = RuntimeEnvironment.getApplication()
            data.receiver.onReceive(context, Intent(Action.TAILCAT_CHANGED))
            assertEquals(0, reloads)
            // The same receiver reloads when asked to.
            data.receiver.onReceive(context, Intent(Action.RELOAD))
            assertEquals(1, reloads)
        } finally {
            // Every service's data is known to the process-wide Tailscale sessions: this one must not look connected.
            data.state = BaseService.State.Stopped
            runBlocking { data.tailscale.drain() }
            data.binder.close()
        }
    }
}
