package xyz.nekobyte.nekobox

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NekoBoxClipboardTest {
    @Test
    fun aSensitiveCopyIsMarkedSoAndAnOrdinaryOneIsNot() {
        ConfigBuilderTestEnv.reset()
        fun sensitive() = NekoBox.clipboard.primaryClip!!.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true

        assertTrue(NekoBox.trySetPrimaryClip("tcEXAMPLEonlyNOTaREALaddress", sensitive = true))
        assertEquals("tcEXAMPLEonlyNOTaREALaddress", NekoBox.getClipboardText())
        assertTrue(sensitive())

        assertTrue(NekoBox.trySetPrimaryClip("socks5://192.0.2.2:1080"))
        assertFalse(sensitive())
    }
}
