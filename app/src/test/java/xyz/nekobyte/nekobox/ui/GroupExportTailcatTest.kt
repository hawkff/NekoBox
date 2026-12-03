package xyz.nekobyte.nekobox.ui

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.ktx.applyDefaultValues

/** GroupFragment's file export writes without asking again only the Tailcat addresses that were confirmed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GroupExportTailcatTest {
    // Fictional, from the address alphabet.
    private val first = "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)
    private val second = "tcANOTHERfictionalADDRESS" + "Fictional0123456789_-".repeat(3)

    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
    }

    private fun tailcat(address: String) = ProxyEntity(id = 1).putBean(
        TailcatBean().applyDefaultValues().apply {
            name = "Mac"
            this.address = address
        },
    )

    private fun socks(name: String) = ProxyEntity(id = 2).putBean(
        SOCKSBean().applyDefaultValues().apply {
            this.name = name
            serverAddress = "192.0.2.1"
            serverPort = 1080
        },
    )

    @Test
    fun anotherComputerAtTheSameCountIsNotTheConfirmedExport() {
        val confirmed = tailcatExportDigest(listOf(socks("nearby"), tailcat(first)))
        // Other profiles changing is not what was confirmed.
        assertTrue(confirmed.contentEquals(tailcatExportDigest(listOf(socks("renamed"), tailcat(first)))))
        assertFalse(confirmed.contentEquals(tailcatExportDigest(listOf(socks("nearby"), tailcat(second)))))
        assertFalse(confirmed.contentEquals(tailcatExportDigest(listOf(socks("nearby")))))
    }
}
