package xyz.nekobyte.nekobox.bg.proto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Protect sockets of Tailcat tests that a killed process left behind. */
class TailcatProbeSocketsTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun staleTestProtectSocketsOfProcessesThatAreGoneAreRemoved() {
        val self = File("/proc/self").canonicalFile.name
        assumeTrue(self.all { it.isDigit() })
        val gone = (4_194_303 downTo 1).first { !File("/proc/$it").exists() }
        val directory = folder.newFolder()
        val live = File(directory, "tailcat-probe-$self-1.protect").apply { createNewFile() }
        val stale = File(directory, "tailcat-probe-$gone-3.protect").apply { createNewFile() }
        val others = listOf("protect_path", "tailcat-probe-$gone.protect", "tailcat-gate-protect").map { File(directory, it).apply { createNewFile() } }
        removeStaleProbeSockets(directory)
        assertTrue(live.exists())
        assertFalse(stale.exists())
        assertTrue(others.all { it.exists() })
    }
}
