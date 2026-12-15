package xyz.nekobyte.nekobox.dns

import android.app.Application
import org.json.JSONObject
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
import xyz.nekobyte.nekobox.ui.AutoBackupKeyWrap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DnsHistoryTest {
    @get:Rule val temporary = TemporaryFolder()

    private class DeviceKeys : AutoBackupKeyWrap {
        var deviceKey: SecretKey? = null
        override fun wrap(alias: String, key: ByteArray, aad: ByteArray): Pair<ByteArray, ByteArray> {
            deviceKey = KeyGenerator.getInstance("AES").generateKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, deviceKey)
            cipher.updateAAD(aad)
            return cipher.iv to cipher.doFinal(key)
        }

        override fun unwrap(alias: String, iv: ByteArray, wrapped: ByteArray, aad: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, checkNotNull(deviceKey), GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            return cipher.doFinal(wrapped)
        }

        override fun delete(alias: String) {
            deviceKey = null
        }
    }

    private val keys = DeviceKeys()
    private val service by lazy { DnsHistoryStore(temporary.root, keys) }
    private val ui by lazy { DnsHistoryStore(temporary.root, keys) }
    private var recording = true
    private var queue = ""
    private val collector = DnsHistoryCollector({ enabled ->
        recording = enabled
        if (!enabled) queue = ""
    }) {
        val activity = """{"total":12,"blocked":3,"dropped":1,"events":[$queue]}"""
        queue = ""
        activity
    }

    private fun enqueue(name: String) {
        check(recording)
        queue = """{"time":${System.currentTimeMillis()},"domain":"$name","type":"A","uid":-1,"blocked":true,"source":"list-one","alias":"alias.example","rule":"*.private-rule.example"}"""
    }

    private fun poll(consent: Boolean = true) = service.locked { collector.poll(this) { consent } }
    private fun rows() = ui.locked { prune(checkNotNull(epoch()), System.currentTimeMillis(), collect = true) }

    @Test
    fun preferenceAloneCannotStartRecordingAndCountersDoNotRevealNames() {
        enqueue("private.example")
        poll()
        assertFalse(recording)
        ui.locked {
            assertNull(epoch())
            assertEquals(DnsHistoryCounts(12, 3, 1, session = 1), counts())
        }
        assertFalse(temporary.root.resolve("pages").exists())
        assertNoPlaintext()
    }

    @Test
    fun repeatedCountsInvalidateHistoryOnlyAcrossSessions() {
        ui.locked { create(1) }
        poll()
        val before = ui.locked { counts() }
        poll()
        assertEquals(before, ui.locked { counts() })
        val next = DnsHistoryCollector({}) { """{"total":12,"blocked":3,"dropped":1,"events":[]}""" }
        service.locked { next.poll(this) { true } }
        assertEquals(before.copy(session = before.session + 1), ui.locked { counts() })
    }

    @Test
    fun rewritesKeepTheirDecisionWithoutSavingReplacementData() {
        ui.locked { create(1) }
        poll()
        queue = """{"time":${System.currentTimeMillis()},"domain":"private.example","type":"A","uid":-1,"blocked":false,"rewritten":true,"source":"list-one","rule":"*.private-rule.example"}"""
        poll()
        val entry = rows().single()
        assertTrue(entry.rewritten)
        assertFalse(entry.blocked)
        assertEquals("list-one", entry.source)
        assertNoPlaintext()
    }

    @Test
    fun warningClearsOnRecoveryButTheEncryptedReasonSurvives() {
        val now = System.currentTimeMillis()
        val failure = DnsFailure(now, "secondary", "timeout")
        assertTrue(failure.recent(now + 59_999))
        assertFalse(failure.recent(now + 60_000))
        assertFalse(failure.recent(now - 1))
        val code = """{"time":$now,"location":"secondary","reason":"timeout"}"""
        val batch = JSONObject("""{"total":1,"blocked":0,"failures":1,"failure":$code,"events":[]}""")
        val reader = DnsHistoryCollector({}) { batch.toString() }
        fun drain() = service.locked { reader.poll(this) { true } }
        drain()
        assertEquals(failure, ui.counts().failure)
        ui.locked { create(1) }
        batch.getJSONArray("events").put(JSONObject("""{"time":$now,"domain":"private.example","type":"A","blocked":false,"source":"resolver_error","failure":$code}"""))
        batch.remove("failure")
        drain()
        assertNull(ui.counts().failure)
        assertEquals(1L, ui.counts().failures)
        assertEquals(failure, rows().single().failure)
        batch.put("failure", JSONObject(code).put("reason", "private.example"))
        drain()
        assertNull(ui.counts().failure)
        assertNoPlaintext()
    }

    @Test
    fun clearBetweenDrainsAndRapidOffOnDiscardTheOldNativeQueue() {
        ui.locked { create(24) }
        poll()
        enqueue("private.example")
        poll()
        assertEquals("private.example", rows().single().domain)
        assertEquals("alias.example", rows().single().alias)
        assertEquals("*.private-rule.example", rows().single().rule)
        assertNoPlaintext()
        repeat(2) {
            enqueue("stale.example")
            ui.locked { purge() }
            assertNull(keys.deviceKey)
            ui.locked { create(24) }
            poll()
            assertTrue(rows().isEmpty())
            enqueue("new.example")
            poll()
            assertEquals("new.example", rows().single().domain)
        }
        enqueue("stale.example")
        poll(consent = false)
        assertFalse(recording)
        assertNull(keys.deviceKey)
        assertFalse(temporary.root.resolve("pages").exists())
    }

    @Test
    fun unavailableKeyStopsRecordingButKeepsCountsAndAllowsDeletion() {
        ui.locked { create(24) }
        poll()
        enqueue("private.example")
        keys.deviceKey = null
        poll()
        assertFalse(recording)
        ui.locked {
            assertEquals(DnsHistoryCounts(12, 3, 2, unavailable = true, session = 1), counts())
            purge()
        }
        assertNoPlaintext()
    }

    @Test
    fun shorterRetentionPrunesExistingRowsAndTamperingFailsAuthentication() {
        val now = System.currentTimeMillis()
        val old = DnsHistoryEntry(now - 3_600_000, "private.example", "A", -1, false, "", "", "")
        ui.locked {
            create(24)
            append(checkNotNull(epoch()), listOf(old), now)
            prune(checkNotNull(epoch()), now, hours = 1)
            assertEquals(1, epoch()?.hours)
            assertTrue(temporary.root.resolve("pages").listFiles()!!.isEmpty())
        }
        poll()
        enqueue("private.example")
        poll()
        val file = temporary.root.resolve("pages").listFiles()!!.single()
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertTrue(rows().isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun corruptionDoesNotBlockLaterExpiryOrLeaveAnOldWarning() {
        val now = System.currentTimeMillis()
        ui.locked {
            create(24)
            val epoch = checkNotNull(epoch())
            val old = DnsHistoryEntry(now, "old.example", "A", -1, false, "", "", "")
            append(epoch, List(200) { old }, now)
            publish(DnsHistoryCounts(200, 0, unavailable = true))
            temporary.root.resolve("pages/0").writeBytes(ByteArray(64))
            prune(epoch, now + 3_600_001, hours = 1)
            assertTrue(temporary.root.resolve("pages").listFiles()!!.isEmpty())
            assertEquals(DnsHistoryCounts(200, 0), counts())
            publish(counts().copy(unavailable = true))
            purge()
            assertFalse(counts().unavailable)
        }
    }

    @Test
    fun truncatedCountersDoNotBlockDeletionOrReenablingHistory() {
        ui.locked {
            create(24)
            temporary.root.resolve("counts").writeBytes(ByteArray(3))
            assertEquals(DnsHistoryCounts(), counts())
            purge()
            create(6)
            assertEquals(6, epoch()?.hours)
            publish(DnsHistoryCounts(total = 5))
            assertEquals(5L, counts().total)
        }
    }

    @Test
    fun historyEvictsOldPagesAtCapacity() {
        val now = System.currentTimeMillis()
        ui.locked {
            create(24)
            val epoch = checkNotNull(epoch())
            val entries = List(5001) { DnsHistoryEntry(now, "$it.example", "A", -1, false, "", "", "") }
            append(epoch, entries.take(5000), now)
            val newestId = prune(epoch, now, collect = true).first().rowId
            append(epoch, entries.takeLast(1), now)
            val after = prune(epoch, now, collect = true)
            assertEquals(newestId, after[1].rowId)
            assertEquals(after.size, after.map { it.rowId }.toSet().size)
        }
        val saved = rows()
        assertTrue(saved.size in 4901..5000)
        assertEquals("5000.example", saved.first().domain)
        assertFalse(saved.any { it.domain == "0.example" })
    }

    private fun assertNoPlaintext() {
        temporary.root.walk().filter { it.isFile }.forEach { file ->
            val data = file.readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(data.contains("private.example"))
            assertFalse(data.contains("alias.example"))
            assertFalse(data.contains("list-one"))
            assertFalse(data.contains("private-rule.example"))
        }
    }
}
