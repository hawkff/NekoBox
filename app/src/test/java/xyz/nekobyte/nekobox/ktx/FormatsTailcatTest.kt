package xyz.nekobyte.nekobox.ktx

import android.app.Application
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailcat.FakeTailcatTools
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatTools
import xyz.nekobyte.nekobox.group.RawUpdater

/** A bare Tailcat address, as `tailcat serve` prints it and its --qr code holds it, imports once upstream's parser takes it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FormatsTailcatTest {
    // Fictional, from the address alphabet.
    private val address = "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)
    private val tools = FakeTailcatTools()
    private val original = TailcatTools.runner
    private val sink = Logs.sink
    private val logs = mutableListOf<String>()

    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
        TailcatTools.runner = tools
        Logs.sink = { logs += it }
    }

    @After
    fun tearDown() {
        TailcatTools.runner = original
        Logs.sink = sink
    }

    @Test
    fun aBareAddressBecomesAProfileWithoutGrants() = runTest {
        for (text in listOf(address, "$address\n", "  $address\r\n", "socks5://192.0.2.2:1080#nearby\n$address")) {
            val beans = parseProxies(text)
            val tailcat = beans.filterIsInstance<TailcatBean>().single()
            assertEquals(address, tailcat.address)
            assertFalse(tailcat.hasGrants())
            assertEquals(text.contains("socks5://"), beans.any { it is SOCKSBean })
        }
        // The scanner, the clipboard and files read it as subscription content first: it is no base64 envelope there.
        assertEquals(address, (RawUpdater.parseRaw(address)!!.single() as TailcatBean).address)
        assertTrue(tools.commands.all { it == "parse" })
        assertFalse(logs.any { it.contains(address) })
    }

    @Test
    fun nearMissesStayUnparsed() = runTest {
        val nearMisses = listOf(
            "tc",
            "tc" + "A".repeat(63),
            "tc" + "A".repeat(2047),
            "TC" + address.removePrefix("tc"),
            "$address=",
            address.replaceFirst('E', '+'),
            "tc!" + address.removePrefix("tc"),
            "tailcat://$address",
        )
        for (text in nearMisses) assertEquals(text, emptyList<Any>(), parseProxies(text))
        // None of them reached the parser: the shape alone refuses them.
        assertEquals(emptyList<String>(), tools.commands)

        // Shaped like one, but upstream's parser refuses it, or cannot run.
        for (code in listOf("malformed", "legacy", "not_tailcat")) {
            tools.parseCode = code
            assertEquals(code, emptyList<Any>(), parseProxies(address))
        }
        tools.parseCode = null
        tools.available = false
        assertEquals(emptyList<Any>(), parseProxies(address))
        assertFalse(logs.any { it.contains(address) })
    }
}
