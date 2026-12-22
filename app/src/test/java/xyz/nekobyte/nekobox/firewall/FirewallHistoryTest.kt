package xyz.nekobyte.nekobox.firewall

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.ui.AutoBackupKeyLostException
import xyz.nekobyte.nekobox.utils.DeviceKeys

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FirewallHistoryTest {
    @get:Rule val temporary = TemporaryFolder()

    private val keys = DeviceKeys()
    private val service by lazy { FirewallHistoryStore(temporary.root, keys) }
    private val ui by lazy { FirewallHistoryStore(temporary.root, keys) }
    private val events = mutableListOf<String>()
    private var drains = 0
    private var failed = false
    private val pump = FirewallHistoryPump({
        drains++
        "[${events.joinToString()}]".also { events.clear() }
    }, events::clear) { failed = true }

    private fun enqueue(domain: String, time: Long = System.currentTimeMillis(), reason: String = "app", ip: String = "192.0.2.7", port: Int = 443) {
        events += """{"time":$time,"uid":10123,"packages":"private.app","ip":"$ip","domain":"$domain","port":$port,"network":"tcp","reason":"$reason"}"""
    }

    private fun poll(consent: Boolean = true) = pump.poll(service, { consent })
    private fun rows() = ui.locked { prune(checkNotNull(epoch()), System.currentTimeMillis(), collect = true) }

    @Test
    fun preferenceAloneDiscardsTheQueueAndStops() {
        enqueue("private.example")
        assertFalse(poll())
        assertEquals(0, drains)
        assertTrue(events.isEmpty())
        assertFalse(temporary.root.resolve("pages").exists())
        assertNoPlaintext()
    }

    @Test
    fun savesOnlyContractEventsEncrypted() {
        ui.locked { create(System.currentTimeMillis() - 1000) }
        enqueue("private.example")
        enqueue("bad-reason.example", reason = "private")
        enqueue("bad-ip.example", ip = "1.2.3.4; rm")
        enqueue("bad-port.example", port = 70000)
        assertTrue(poll())
        val row = rows().single()
        assertEquals(FirewallEvent(row.time, 10123, "private.app", "192.0.2.7", "private.example", 443, "tcp", "app", 1), row)
        assertEquals(emptyList<FirewallEvent>(), parseFirewallEvents(""))
        assertEquals("", parseFirewallEvents("""[{"time":1,"uid":-5,"ip":"","domain":"","port":0,"network":"icmp","reason":"route"}]""").single().packages)
        assertNoPlaintext()
    }

    @Test
    fun aFailedWriteReportsTheGapAndLaterBatchesStillSave() {
        ui.locked { create(System.currentTimeMillis() - 1000) }
        val pages = temporary.root.resolve("pages")
        assertTrue(pages.createNewFile())
        enqueue("lost.example")
        assertTrue(poll())
        assertTrue(failed)
        assertTrue(pages.delete())
        enqueue("recovered.example")
        assertTrue(poll())
        assertEquals(listOf("recovered.example"), rows().map { it.domain })
    }

    @Test
    fun aDenialDuringTheDrainBelongsToThisBatch() {
        val now = System.currentTimeMillis()
        ui.locked { create(now - 1000) }
        enqueue("during.example", now)
        assertTrue(
            pump.poll(service, { true }) {
                assertEquals(1, drains)
                now
            },
        )
        assertEquals("during.example", rows().single().domain)
    }

    @Test
    fun interruptedRevocationAndPermanentKeyLossBothReclaimThePages() {
        for (envelopeLost in listOf(true, false)) {
            ui.locked { create(System.currentTimeMillis() - 1000) }
            enqueue("private.example")
            assertTrue(poll())
            val pages = temporary.root.resolve("pages")
            assertTrue(pages.exists())
            if (envelopeLost) {
                assertTrue(temporary.root.resolve("key").delete())
                assertNull(ui.locked { activeEpoch { false } })
            } else {
                keys.deviceKey = null
                assertTrue(runCatching { rows() }.exceptionOrNull() is AutoBackupKeyLostException)
            }
            assertFalse(pages.exists())
            assertFalse(ui.hasEpoch())
        }
    }

    @Test
    fun offAndOnCannotRestoreEarlierDenials() {
        val now = System.currentTimeMillis()
        ui.locked { create(now - 1000) }
        enqueue("private.example")
        poll()
        assertEquals(1, rows().size)
        ui.locked {
            purge()
            assertNull(keys.deviceKey)
            assertFalse(temporary.root.resolve("pages").exists())
            create(now)
        }
        // Still queued in the core from before the new generation started.
        enqueue("stale.example", time = now - 1)
        enqueue("new.example", time = now)
        poll()
        assertEquals(listOf("new.example"), rows().map { it.domain })
    }

    @Test
    fun routineCleanupStopsAtTheFirstPageWithNothingToDelete() {
        val now = System.currentTimeMillis()
        ui.locked {
            create(now - 2 * FirewallHistoryStore.RETENTION_MS)
            val epoch = checkNotNull(epoch())
            val event = FirewallEvent(now, 1, "", "192.0.2.1", "kept.example", 1, "tcp", "app")
            val expiring = event.copy(time = now - FirewallHistoryStore.RETENTION_MS + 10)
            append(epoch, List(100) { expiring } + List(200) { event }, now)
            // Unreadable, so any visit would delete it.
            val last = temporary.root.resolve("pages/2").apply { writeBytes(ByteArray(64)) }
            val before = stamp()
            prune(epoch, now + 10)
            assertEquals(before.drop(1), stamp())
            assertTrue(last.exists())
            append(epoch, listOf(event.copy(domain = "recovered.example")), now)
            val saved = prune(epoch, now + 10, collect = true)
            assertEquals(101, saved.size)
            assertEquals("recovered.example", saved.first().domain)
            assertEquals(101, saved.map { it.rowId }.toSet().size)
        }
    }

    @Test
    fun lostConsentPurgesAndStopsDraining() {
        ui.locked { create(System.currentTimeMillis() - 1000) }
        enqueue("private.example")
        poll()
        enqueue("later.example")
        assertFalse(poll(consent = false))
        assertNull(ui.locked { epoch() })
        assertNull(keys.deviceKey)
        assertFalse(temporary.root.resolve("pages").exists())
        pump.close()
        enqueue("closed.example")
        ui.locked { create(System.currentTimeMillis() - 1000) }
        val before = drains
        assertFalse(poll())
        assertEquals(before, drains)
    }

    @Test
    fun expiryCapacityAndTampering() {
        val now = System.currentTimeMillis()
        ui.locked {
            create(now - 2 * FirewallHistoryStore.RETENTION_MS)
            val epoch = checkNotNull(epoch())
            val old = FirewallEvent(now - FirewallHistoryStore.RETENTION_MS, 1, "", "192.0.2.1", "old.example", 1, "tcp", "app")
            append(epoch, listOf(old.copy(time = now - FirewallHistoryStore.RETENTION_MS + 10)), now)
            assertTrue(prune(epoch, now + 10, collect = true).isEmpty())
            val entries = List(FirewallHistoryStore.LIMIT + 1) { old.copy(time = now, domain = "$it.example") }
            append(epoch, entries.take(FirewallHistoryStore.LIMIT), now)
            append(epoch, entries.takeLast(1), now)
            val saved = prune(epoch, now, collect = true)
            assertTrue(saved.size in 4901..FirewallHistoryStore.LIMIT)
            assertEquals("${FirewallHistoryStore.LIMIT}.example", saved.first().domain)
            assertEquals(saved.size, saved.map { it.rowId }.toSet().size)
            val page = temporary.root.resolve("pages").listFiles()!!.maxBy { it.name.toLong() }
            val bytes = page.readBytes()
            bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
            page.writeBytes(bytes)
            assertTrue(prune(epoch, now, collect = true).none { it.domain == "${FirewallHistoryStore.LIMIT}.example" })
            assertFalse(page.exists())
        }
    }

    private fun assertNoPlaintext() {
        temporary.root.walk().filter { it.isFile }.forEach { file ->
            val data = file.readBytes().toString(Charsets.ISO_8859_1)
            for (secret in listOf("private.example", "192.0.2.7", "private.app")) assertFalse(data.contains(secret))
        }
    }
}
