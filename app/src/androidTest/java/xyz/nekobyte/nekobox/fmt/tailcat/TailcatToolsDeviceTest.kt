package xyz.nekobyte.nekobox.fmt.tailcat

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** TailcatTools and TailcatIngest against the libtailcat.so this APK ships. Addresses and keys are fictional or made here. */
@RunWith(AndroidJUnit4::class)
class TailcatToolsDeviceTest {
    private val bundled = TailcatTools.runner
    private val answers = mutableListOf<String>()

    @After
    fun tearDown() {
        TailcatTools.runner = bundled
    }

    @Test
    fun theBundledToolsDeriveKeysCheckAddressesAndNeverRepeatTheirInput() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(File(context.applicationInfo.nativeLibraryDir, "libtailcat.so").canExecute())
        TailcatTools.runner = TailcatTools.Runner { command, input -> bundled.run(command, input).also { answers += it } }

        val pair = TailcatTools.generateKey()
        assertNotEquals(pair.privateKey, TailcatTools.generateKey().privateKey)
        assertEquals(pair.publicKey, TailcatTools.publicKey(pair.privateKey))
        assertNull(TailcatTools.publicKey("privkey:" + "0".repeat(64)))

        val fictional = "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)
        assertEquals("not_tailcat", TailcatTools.addressRefusal("https://example.com/"))
        assertEquals("malformed", TailcatTools.addressRefusal(fictional))
        assertEquals("malformed", TailcatTools.addressRefusal("tc" + "A".repeat(2047)))

        // Upstream's parser refuses the fictional address on the device as well.
        val refused = runCatching {
            TailcatIngest.normalize(TailcatBean().apply { address = fictional })
        }.exceptionOrNull()
        assertTrue(refused is TailcatIngest.Refused)
        assertFalse(refused!!.message!!.contains(fictional))

        // A wrong public key is replaced by the one the binary derives. Only parse is answered here: no real
        // address may appear in a test, and the fictional one cannot pass upstream's parser.
        TailcatTools.runner = TailcatTools.Runner { command, input ->
            if (command == "parse") """{"ok":true,"hybrid":false,"psk":true,"relay":"default"}""" else bundled.run(command, input).also { answers += it }
        }
        val bean = TailcatIngest.normalize(
            TailcatBean().apply {
                address = fictional
                clientPrivateKey = pair.privateKey
                clientPublicKey = "nodekey:" + "f".repeat(64)
            },
        )
        assertEquals(pair.publicKey, bean.clientPublicKey)

        for (answer in answers) {
            assertFalse(answer.contains(fictional) || answer.contains("example.com"))
            if (!answer.contains("\"private\"")) assertFalse(answer.contains(pair.privateKey))
        }
    }
}
