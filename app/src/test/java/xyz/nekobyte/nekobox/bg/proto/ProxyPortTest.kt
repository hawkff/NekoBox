package xyz.nekobyte.nekobox.bg.proto

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.LOCALHOST
import xyz.nekobyte.nekobox.utils.FailureCategory
import xyz.nekobyte.nekobox.utils.failureCategory
import java.net.InetAddress
import java.net.ServerSocket

/** The check of the local proxy's port before the core starts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProxyPortTest {
    @Before
    fun setUp() = ConfigBuilderTestEnv.reset()

    private fun taken() = ServerSocket(0, 1, InetAddress.getByName(LOCALHOST))

    @Test
    fun aPortFreedDuringTheWait_letsTheCoreStart() = runBlocking {
        val other = taken()
        launch(Dispatchers.IO) {
            delay(300)
            other.close()
        }
        awaitProxyPort(LOCALHOST, other.localPort, timeoutMillis = 10_000)
        assertTrue(other.isClosed)
    }

    @Test
    fun aPortThatStaysTaken_namesItselfAndItsSetting() = runBlocking {
        taken().use { other ->
            for (address in listOf(LOCALHOST, "0.0.0.0")) {
                val failure = runCatching { awaitProxyPort(address, other.localPort, timeoutMillis = 200) }.exceptionOrNull()!!
                assertEquals("Port ${other.localPort} is used by another app. Change it in Settings > Inbound > Proxy port.", failure.message)
                assertEquals(FailureCategory.PORT_IN_USE, failureCategory(failure))
            }
        }
    }
}
