package xyz.nekobyte.nekobox.dns

import xyz.nekobyte.nekobox.ui.AutoBackupKeyWrap
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class DnsFailure(val time: Long, val location: String, val reason: String) {
    fun recent(now: Long) = time > 0 && time <= now && time > now - 60_000
}

internal data class DnsHistoryEntry(
    val time: Long,
    val domain: String,
    val type: String,
    val uid: Int,
    val blocked: Boolean,
    val source: String,
    val alias: String,
    val packages: String,
    val rule: String = "",
    val rewritten: Boolean = false,
    val failure: DnsFailure? = null,
    val rowId: Long = 0,
) {
    val failed get() = source == "resolver_error"
}

internal data class DnsHistoryCounts(
    val total: Long = 0,
    val blocked: Long = 0,
    val dropped: Long = 0,
    val unavailable: Boolean = false,
    val failures: Long = 0,
    val failure: DnsFailure? = null,
    val session: Long = 0,
)

/** All operations, including the consent check and native drain, share one cross-process lock. */
internal class DnsHistoryStore(private val directory: File, private val keys: AutoBackupKeyWrap) {
    private val envelope = File(directory, "key")
    private val totals = File(directory, "counts")
    private val staging = File(directory, "pending")
    private val pages = File(directory, "pages")
    private val random = SecureRandom()

    @Synchronized
    fun <T> locked(action: DnsHistoryStore.() -> T): T {
        if (!directory.isDirectory) directory.mkdirs()
        return RandomAccessFile(File(directory, "lock"), "rw").use { file ->
            file.channel.lock().use {
                staging.remove()
                action()
            }
        }
    }

    private fun File.remove() = check(!exists() || delete())

    private fun File.replace(content: DataOutputStream.() -> Unit) {
        try {
            staging.outputStream().use { file ->
                DataOutputStream(file).content()
                // Session counters are advisory. Don't force a flash flush on every active poll.
                if (this != totals) file.fd.sync()
            }
            check(staging.renameTo(this))
        } finally {
            staging.remove()
        }
    }

    fun counts(): DnsHistoryCounts {
        if (!totals.isFile) return DnsHistoryCounts()
        return try {
            DataInputStream(totals.inputStream()).use {
                val counts = DnsHistoryCounts(it.readLong(), it.readLong(), it.readLong(), it.readBoolean(), it.readLong())
                // Older sessions have only a lifetime count, not a live warning.
                counts.copy(
                    failure = if (it.available() > 0) it.readFailure() else null,
                    session = if (it.available() > 0) it.readLong() else 0,
                )
            }
        } catch (_: IOException) {
            // A damaged counter file must not prevent clearing or restarting encrypted history.
            DnsHistoryCounts()
        }
    }

    fun publish(counts: DnsHistoryCounts) = totals.replace {
        writeLong(counts.total)
        writeLong(counts.blocked)
        writeLong(counts.dropped)
        writeBoolean(counts.unavailable)
        writeLong(counts.failures)
        writeFailure(counts.failure)
        writeLong(counts.session)
    }

    private fun DataOutputStream.writeFailure(failure: DnsFailure?) {
        writeBoolean(failure != null)
        if (failure != null) {
            writeLong(failure.time)
            writeUTF(failure.location)
            writeUTF(failure.reason)
        }
    }

    private fun DataInputStream.readFailure() = if (readBoolean()) DnsFailure(readLong(), readUTF(), readUTF()) else null

    class Epoch(val id: String, val hours: Int, val iv: ByteArray, val wrapped: ByteArray)

    fun epoch(): Epoch? = if (!envelope.isFile) {
        null
    } else {
        DataInputStream(envelope.inputStream()).use {
            val id = it.readUTF()
            val hours = it.readInt()
            require(hours in 1..24)
            Epoch(id, hours, ByteArray(12).also(it::readFully), ByteArray(48).also(it::readFully))
        }
    }

    fun activeEpoch(consent: () -> Boolean): Epoch? {
        val current = epoch() ?: return null
        if (consent()) return current
        purge()
        return null
    }

    fun create(hours: Int) {
        require(hours in 1..24)
        val id = UUID.randomUUID().toString()
        val secret = ByteArray(32).also(random::nextBytes)
        try {
            val (iv, wrapped) = keys.wrap(ALIAS, secret, id.toByteArray())
            require(iv.size == 12 && wrapped.size == 48)
            save(Epoch(id, hours, iv, wrapped))
        } finally {
            secret.fill(0)
        }
    }

    private fun save(epoch: Epoch) = envelope.replace {
        writeUTF(epoch.id)
        writeInt(epoch.hours)
        write(epoch.iv)
        write(epoch.wrapped)
    }

    fun purge() {
        // Revoke the generation before deleting any pages, even if the device key is unavailable.
        envelope.remove()
        keys.delete(ALIAS)
        check(pages.deleteRecursively())
        clearUnavailable()
    }

    private fun clearUnavailable() {
        val current = counts()
        if (current.unavailable) publish(current.copy(unavailable = false))
    }

    private fun pageNumbers(): List<Long> = if (!pages.exists()) {
        emptyList()
    } else {
        checkNotNull(pages.list()).map { it.toLong() }.sorted()
    }

    private fun page(number: Long) = File(pages, number.toString())

    private fun key(epoch: Epoch): SecretKeySpec {
        val bytes = keys.unwrap(ALIAS, epoch.iv, epoch.wrapped, epoch.id.toByteArray())
        return try {
            SecretKeySpec(bytes, "AES")
        } finally {
            bytes.fill(0)
        }
    }

    private fun read(number: Long, key: SecretKeySpec): List<DnsHistoryEntry> {
        val file = page(number)
        if (file.isFile && file.length() !in 28L..512_000L) throw AEADBadTagException()
        val data = file.readBytes()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
        cipher.updateAAD(number.toString().toByteArray())
        val input = DataInputStream(ByteArrayInputStream(cipher.doFinal(data, 12, data.size - 12)))
        return with(input) {
            // The first format has just the row count, the second also records matched rules.
            val header = readInt()
            val failure = header == WITH_FAILURE || header == WITH_ROW_ID
            val rewrite = header == WITH_REWRITE || failure
            val detailed = header == WITH_RULE || rewrite
            val size = if (detailed) readInt() else header
            require(size in 1..PAGE_SIZE)
            List(size) { index ->
                DnsHistoryEntry(
                    readLong(), readUTF(), readUTF(), readInt(), readBoolean(), readUTF(), readUTF(), readUTF(),
                    if (detailed) readUTF() else "", rewrite && readBoolean(),
                    if (failure) readFailure() else null,
                    if (header == WITH_ROW_ID) readLong() else number * PAGE_SIZE + index + 1,
                )
            }
        }
    }

    private fun write(number: Long, key: SecretKeySpec, entries: List<DnsHistoryEntry>) {
        val bytes = ByteArrayOutputStream()
        with(DataOutputStream(bytes)) {
            writeInt(WITH_ROW_ID)
            writeInt(entries.size)
            for (entry in entries) {
                writeLong(entry.time)
                writeUTF(entry.domain)
                writeUTF(entry.type)
                writeInt(entry.uid)
                writeBoolean(entry.blocked)
                writeUTF(entry.source)
                writeUTF(entry.alias)
                writeUTF(entry.packages)
                writeUTF(entry.rule)
                writeBoolean(entry.rewritten)
                writeFailure(entry.failure)
                writeLong(entry.rowId)
            }
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, ByteArray(12).also(random::nextBytes)))
        cipher.updateAAD(number.toString().toByteArray())
        page(number).replace {
            write(cipher.iv)
            write(cipher.doFinal(bytes.toByteArray()))
        }
    }

    // Only the tail page needs rewriting on a normal drain. Evict whole pages before growing.
    fun append(epoch: Epoch, entries: List<DnsHistoryEntry>, now: Long) {
        val recent = entries.filter { it.time <= now && it.time > now - epoch.hours * HOUR_MS }.takeLast(LIMIT)
        if (recent.isEmpty()) return
        val key = key(epoch)
        check(pages.isDirectory || pages.mkdir())
        val numbers = pageNumbers().toMutableList()
        val tail = numbers.lastOrNull()?.let { read(it, key) }.orEmpty()
        // Keep the key with its encrypted row, even when earlier pages expire or the tail is compacted.
        var lastId = tail.lastOrNull()?.rowId ?: 0L
        val fresh = recent.map { it.copy(rowId = ++lastId) }
        var number = numbers.lastOrNull() ?: 0L
        val rows = if (tail.size == PAGE_SIZE) {
            number++
            fresh
        } else {
            if (tail.isNotEmpty()) numbers.removeAt(numbers.lastIndex)
            tail + fresh
        }
        for (chunk in rows.chunked(PAGE_SIZE)) {
            if (numbers.size >= LIMIT / PAGE_SIZE) page(numbers.removeAt(0)).remove()
            write(number, key, chunk)
            numbers.add(number++)
        }
    }

    fun prune(epoch: Epoch, now: Long, hours: Int = epoch.hours, collect: Boolean = false): List<DnsHistoryEntry> {
        require(hours in 1..24)
        val key = key(epoch)
        val result = mutableListOf<DnsHistoryEntry>()
        // Extending retention cannot bring back rows already due for removal.
        val cutoff = now - minOf(hours, epoch.hours) * HOUR_MS
        if (hours < epoch.hours) save(Epoch(epoch.id, hours, epoch.iv, epoch.wrapped))
        for (number in pageNumbers()) {
            val rows = try {
                read(number, key)
            } catch (_: AEADBadTagException) {
                // A damaged page must not prevent expiry on the rest. Leave transient I/O errors for retry.
                page(number).remove()
                continue
            }
            val kept = rows.filter { it.time > cutoff && it.time <= now }
            if (kept.isEmpty()) {
                page(number).remove()
            } else if (kept.size != rows.size) {
                write(number, key, kept)
            }
            if (collect) result.addAll(kept)
        }
        if (hours > epoch.hours) save(Epoch(epoch.id, hours, epoch.iv, epoch.wrapped))
        clearUnavailable()
        return result.asReversed()
    }

    private companion object {
        const val ALIAS = "dns_history_v1"
        const val WITH_RULE = -2
        const val WITH_REWRITE = -3
        const val WITH_FAILURE = -4
        const val WITH_ROW_ID = -5
        const val PAGE_SIZE = 100
        const val LIMIT = 5000
        const val HOUR_MS = 3_600_000L
    }
}
