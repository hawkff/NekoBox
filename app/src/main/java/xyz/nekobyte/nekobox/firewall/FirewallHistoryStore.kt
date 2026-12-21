package xyz.nekobyte.nekobox.firewall

import xyz.nekobyte.nekobox.ui.AutoBackupKeyLostException
import xyz.nekobyte.nekobox.ui.AutoBackupKeyWrap
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A connection the firewall denied, with the package names known at the time. */
internal data class FirewallEvent(
    val time: Long,
    val uid: Int,
    val packages: String,
    val ip: String,
    val domain: String,
    val port: Int,
    val network: String,
    val reason: String,
    val rowId: Long = 0,
)

/** Encrypted pages under one device key per generation. All operations share one cross-process file lock. */
internal class FirewallHistoryStore(private val directory: File, private val keys: AutoBackupKeyWrap) {
    private val envelope = File(directory, "key")
    private val staging = File(directory, "pending")
    private val pages = File(directory, "pages")
    private val random = SecureRandom()

    @Synchronized
    fun <T> locked(action: FirewallHistoryStore.() -> T): T {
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
                file.fd.sync()
            }
            check(staging.renameTo(this))
        } finally {
            staging.remove()
        }
    }

    /** [created] bounds what this generation accepts: nothing recorded before it was turned on can enter it. */
    class Epoch(val id: String, val created: Long, val iv: ByteArray, val wrapped: ByteArray)

    // Advisory, without the lock: whether this device holds a generation at all.
    fun hasEpoch() = envelope.isFile

    fun epoch(): Epoch? = if (!envelope.isFile) {
        null
    } else {
        DataInputStream(envelope.inputStream()).use {
            Epoch(it.readUTF(), it.readLong(), ByteArray(12).also(it::readFully), ByteArray(48).also(it::readFully))
        }
    }

    fun activeEpoch(consent: () -> Boolean): Epoch? {
        val current = epoch() ?: run {
            // Revocation can be interrupted between removing the envelope and deleting the pages.
            if (pages.exists()) purge()
            return null
        }
        if (consent()) return current
        purge()
        return null
    }

    fun create(now: Long) {
        val id = UUID.randomUUID().toString()
        val secret = ByteArray(32).also(random::nextBytes)
        try {
            val (iv, wrapped) = keys.wrap(ALIAS, secret, id.toByteArray())
            require(iv.size == 12 && wrapped.size == 48)
            envelope.replace {
                writeUTF(id)
                writeLong(now)
                write(iv)
                write(wrapped)
            }
        } finally {
            secret.fill(0)
        }
    }

    fun purge() {
        // Revoke the generation before deleting any pages, even if the device key is unavailable.
        envelope.remove()
        keys.delete(ALIAS)
        check(pages.deleteRecursively())
    }

    private fun pageNumbers(): List<Long> = if (!pages.exists()) emptyList() else checkNotNull(pages.list()).map { it.toLong() }.sorted()

    private fun page(number: Long) = File(pages, number.toString())

    private fun key(epoch: Epoch): SecretKeySpec {
        val bytes = try {
            keys.unwrap(ALIAS, epoch.iv, epoch.wrapped, epoch.id.toByteArray())
        } catch (e: AutoBackupKeyLostException) {
            // A permanently lost key cannot recover. Leave transient Keystore failures for retry.
            purge()
            throw e
        }
        return try {
            SecretKeySpec(bytes, "AES")
        } finally {
            bytes.fill(0)
        }
    }

    private fun read(number: Long, key: SecretKeySpec): List<FirewallEvent> {
        val file = page(number)
        if (file.length() !in 28L..512_000L) throw AEADBadTagException()
        val data = file.readBytes()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
        cipher.updateAAD(number.toString().toByteArray())
        return with(DataInputStream(ByteArrayInputStream(cipher.doFinal(data, 12, data.size - 12)))) {
            require(readInt() == FORMAT)
            val size = readInt()
            require(size in 1..PAGE_SIZE)
            List(size) { FirewallEvent(readLong(), readInt(), readUTF(), readUTF(), readUTF(), readInt(), readUTF(), readUTF(), readLong()) }
        }
    }

    private fun write(number: Long, key: SecretKeySpec, entries: List<FirewallEvent>) {
        val bytes = ByteArrayOutputStream()
        with(DataOutputStream(bytes)) {
            writeInt(FORMAT)
            writeInt(entries.size)
            for (entry in entries) {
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
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, ByteArray(12).also(random::nextBytes)))
        cipher.updateAAD(number.toString().toByteArray())
        page(number).replace {
            write(cipher.iv)
            write(cipher.doFinal(bytes.toByteArray()))
        }
    }

    // Only the tail page is rewritten on a normal drain. Whole pages are evicted before growing past the limit.
    fun append(epoch: Epoch, entries: List<FirewallEvent>, now: Long) {
        val recent = entries.filter { it.time >= epoch.created && it.time <= now && it.time > now - RETENTION_MS }.takeLast(LIMIT)
        if (recent.isEmpty()) return
        val key = key(epoch)
        check(pages.isDirectory || pages.mkdir())
        val numbers = pageNumbers().toMutableList()
        val tail = numbers.lastOrNull()?.let { read(it, key) }.orEmpty()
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

    /** Deletes expired rows; with [collect], returns what is left, newest first. */
    fun prune(epoch: Epoch, now: Long, collect: Boolean = false): List<FirewallEvent> {
        val key = key(epoch)
        val result = mutableListOf<FirewallEvent>()
        for (number in pageNumbers()) {
            val rows = try {
                read(number, key)
            } catch (_: AEADBadTagException) {
                // A damaged page must not prevent expiry on the rest. Leave transient I/O errors for retry.
                page(number).remove()
                continue
            } catch (_: IllegalArgumentException) {
                // An authentic page in a format this version cannot read, after a downgrade.
                page(number).remove()
                continue
            }
            val kept = rows.filter { it.time > now - RETENTION_MS && it.time <= now }
            if (kept.isEmpty()) {
                page(number).remove()
            } else if (kept.size != rows.size) {
                write(number, key, kept)
            }
            if (collect) result.addAll(kept)
        }
        return result.asReversed()
    }

    companion object {
        private const val ALIAS = "firewall_history_v1"
        private const val FORMAT = 1
        private const val PAGE_SIZE = 100
        const val LIMIT = 5000
        const val RETENTION_MS = 24 * 3_600_000L
    }
}
