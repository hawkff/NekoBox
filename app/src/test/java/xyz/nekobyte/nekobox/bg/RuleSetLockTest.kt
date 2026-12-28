package xyz.nekobyte.nekobox.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import xyz.nekobyte.nekobox.bg.proto.ProcessLockFixture
import java.io.File
import java.util.concurrent.TimeUnit

class RuleSetLockTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun theOwnershipCheckAndRenameExcludeOtherProcesses() {
        val file = folder.newFile(RuleSetUpdates.GEOSITE)
        val fresh = object : File(folder.newFile().path) {
            override fun renameTo(dest: File): Boolean {
                assertEquals(RuleSetUpdates.IMPORTED, RuleSetUpdates.versionFile(dest).readText())
                assertEquals("busy", probe())
                return super.renameTo(dest)
            }
        }
        val placed = RuleSetUpdates.place(file, fresh, RuleSetUpdates.IMPORTED, folder.root) {
            assertEquals("busy", probe())
            true
        }
        assertTrue(placed)
        assertEquals("acquired", probe())
    }

    private fun probe(): String {
        val fixture = ProcessLockFixture::class.java
        val process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path,
            "-cp",
            File(checkNotNull(checkNotNull(fixture.protectionDomain).codeSource).location.toURI()).path,
            fixture.name,
            File(folder.root, "rule-sets.lock").path,
        ).redirectErrorStream(true).start()
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
            return process.inputStream.bufferedReader().readText().trim()
        } finally {
            process.destroyForcibly()
        }
    }
}
