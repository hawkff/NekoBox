package xyz.nekobyte.nekobox.dns

import xyz.nekobyte.nekobox.ui.AutoBackupKeyWrap
import xyz.nekobyte.nekobox.utils.EncryptedHistory
import xyz.nekobyte.nekobox.utils.HistoryEntry
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

internal data class DnsFailure(val time: Long, val location: String, val reason: String) {
    fun recent(now: Long) = time > 0 && time <= now && time > now - 60_000
}

internal data class DnsHistoryEntry(
    override val time: Long,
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
    override val rowId: Long = 0,
) : HistoryEntry<DnsHistoryEntry> {
    val failed get() = source == "resolver_error"

    override fun numbered(rowId: Long) = copy(rowId = rowId)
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

/** The saved queries and, unencrypted, the session's counters. The consent check and the native drain run under its lock too. */
internal class DnsHistoryStore(directory: File, keys: AutoBackupKeyWrap) : EncryptedHistory<DnsHistoryEntry, DnsHistoryStore.Epoch>(directory, keys, "dns_history_v1") {
    class Epoch(id: String, val hours: Int, iv: ByteArray, wrapped: ByteArray) : EncryptedHistory.Epoch(id, iv, wrapped)

    private val totals = File(directory, "counts")

    fun <R> locked(action: DnsHistoryStore.() -> R): R = exclusive { action() }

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

    // Session counters are advisory. Don't force a flash flush on every active poll.
    fun publish(counts: DnsHistoryCounts) = totals.replace(sync = false) {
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

    override fun DataInputStream.readEpoch(): Epoch {
        val id = readUTF()
        val hours = readInt()
        require(hours in 1..24)
        return Epoch(id, hours, ByteArray(12).also(this::readFully), ByteArray(48).also(this::readFully))
    }

    override fun DataOutputStream.writeEpoch(epoch: Epoch) {
        writeUTF(epoch.id)
        writeInt(epoch.hours)
        write(epoch.iv)
        write(epoch.wrapped)
    }

    fun create(hours: Int) {
        require(hours in 1..24)
        create { id, iv, wrapped -> Epoch(id, hours, iv, wrapped) }
    }

    override fun purge() {
        super.purge()
        clearUnavailable()
    }

    private fun clearUnavailable() {
        val current = counts()
        if (current.unavailable) publish(current.copy(unavailable = false))
    }

    override fun DataInputStream.readRows(page: Long): List<DnsHistoryEntry> {
        // The first format has just the row count, the second also records matched rules.
        val header = readInt()
        val failure = header == WITH_FAILURE || header == WITH_ROW_ID
        val rewrite = header == WITH_REWRITE || failure
        val detailed = header == WITH_RULE || rewrite
        val size = if (detailed) readInt() else header
        require(size in 1..PAGE_SIZE)
        return List(size) { index ->
            DnsHistoryEntry(
                readLong(), readUTF(), readUTF(), readInt(), readBoolean(), readUTF(), readUTF(), readUTF(),
                if (detailed) readUTF() else "", rewrite && readBoolean(),
                if (failure) readFailure() else null,
                if (header == WITH_ROW_ID) readLong() else page * PAGE_SIZE + index + 1,
            )
        }
    }

    override fun DataOutputStream.writeRows(rows: List<DnsHistoryEntry>) {
        writeInt(WITH_ROW_ID)
        writeInt(rows.size)
        for (entry in rows) {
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

    fun append(epoch: Epoch, entries: List<DnsHistoryEntry>, now: Long) = appendRows(epoch, entries.filter { it.time <= now && it.time > now - epoch.hours * HOUR_MS })

    fun prune(epoch: Epoch, now: Long, hours: Int = epoch.hours, collect: Boolean = false): List<DnsHistoryEntry> {
        require(hours in 1..24)
        // Extending retention cannot bring back rows already due for removal.
        val cutoff = now - minOf(hours, epoch.hours) * HOUR_MS
        if (hours < epoch.hours) save(Epoch(epoch.id, hours, epoch.iv, epoch.wrapped))
        val rows = sweep(epoch, cutoff, now, collect)
        if (hours > epoch.hours) save(Epoch(epoch.id, hours, epoch.iv, epoch.wrapped))
        clearUnavailable()
        return rows
    }

    private companion object {
        const val WITH_RULE = -2
        const val WITH_REWRITE = -3
        const val WITH_FAILURE = -4
        const val WITH_ROW_ID = -5
        const val HOUR_MS = 3_600_000L
    }
}
