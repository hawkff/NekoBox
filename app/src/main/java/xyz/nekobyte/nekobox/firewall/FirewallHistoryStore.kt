package xyz.nekobyte.nekobox.firewall

import xyz.nekobyte.nekobox.ui.AutoBackupKeyWrap
import xyz.nekobyte.nekobox.utils.EncryptedHistory
import xyz.nekobyte.nekobox.utils.HistoryEntry
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/** A connection the firewall denied, with the package names known at the time. */
internal data class FirewallEvent(
    override val time: Long,
    val uid: Int,
    val packages: String,
    val ip: String,
    val domain: String,
    val port: Int,
    val network: String,
    val reason: String,
    override val rowId: Long = 0,
) : HistoryEntry<FirewallEvent> {
    override fun numbered(rowId: Long) = copy(rowId = rowId)
}

internal class FirewallHistoryStore(directory: File, keys: AutoBackupKeyWrap) : EncryptedHistory<FirewallEvent, FirewallHistoryStore.Epoch>(directory, keys, "firewall_history_v1") {
    /** [created] bounds what this generation accepts: nothing recorded before it was turned on can enter it. */
    class Epoch(id: String, val created: Long, iv: ByteArray, wrapped: ByteArray) : EncryptedHistory.Epoch(id, iv, wrapped)

    fun <R> locked(action: FirewallHistoryStore.() -> R): R = exclusive { action() }

    override fun DataInputStream.readEpoch() = Epoch(readUTF(), readLong(), ByteArray(12).also(this::readFully), ByteArray(48).also(this::readFully))

    override fun DataOutputStream.writeEpoch(epoch: Epoch) {
        writeUTF(epoch.id)
        writeLong(epoch.created)
        write(epoch.iv)
        write(epoch.wrapped)
    }

    fun create(now: Long) = create { id, iv, wrapped -> Epoch(id, now, iv, wrapped) }

    // A permanently lost key cannot recover.
    override fun keyLost() = purge()

    override fun DataInputStream.readRows(page: Long): List<FirewallEvent> {
        require(readInt() == FORMAT)
        val size = readInt()
        require(size in 1..PAGE_SIZE)
        return List(size) { FirewallEvent(readLong(), readInt(), readUTF(), readUTF(), readUTF(), readInt(), readUTF(), readUTF(), readLong()) }
    }

    override fun DataOutputStream.writeRows(rows: List<FirewallEvent>) {
        writeInt(FORMAT)
        writeInt(rows.size)
        for (entry in rows) {
            writeLong(entry.time)
            writeInt(entry.uid)
            writeUTF(entry.packages)
            writeUTF(entry.ip)
            writeUTF(entry.domain)
            writeInt(entry.port)
            writeUTF(entry.network)
            writeUTF(entry.reason)
            writeLong(entry.rowId)
        }
    }

    fun append(epoch: Epoch, entries: List<FirewallEvent>, now: Long) = appendRows(epoch, entries.filter { it.time >= epoch.created && it.time <= now && it.time > now - RETENTION_MS })

    /** Deletes expired rows; with [collect], returns what is left, newest first. */
    fun prune(epoch: Epoch, now: Long, collect: Boolean = false) = sweep(epoch, now - RETENTION_MS, now, collect)

    companion object {
        private const val FORMAT = 1
        const val LIMIT = EncryptedHistory.LIMIT
        const val RETENTION_MS = 24 * 3_600_000L
    }
}
