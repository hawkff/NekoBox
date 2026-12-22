package xyz.nekobyte.nekobox.utils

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

internal interface HistoryEntry<T> {
    val time: Long
    val rowId: Long
    fun numbered(rowId: Long): T
}

/** Encrypted pages of [T] under one device key per generation ([E]). All operations share one cross-process file lock. */
internal abstract class EncryptedHistory<T : HistoryEntry<T>, E : EncryptedHistory.Epoch>(
    protected val directory: File,
    private val keys: AutoBackupKeyWrap,
    private val alias: String,
) {
    open class Epoch(val id: String, val iv: ByteArray, val wrapped: ByteArray)

    private val envelope = File(directory, "key")
    private val staging = File(directory, "pending")
    private val pages = File(directory, "pages")
    private val random = SecureRandom()

    protected abstract fun DataInputStream.readEpoch(): E
    protected abstract fun DataOutputStream.writeEpoch(epoch: E)
    protected abstract fun DataInputStream.readRows(page: Long): List<T>
    protected abstract fun DataOutputStream.writeRows(rows: List<T>)

    @Synchronized
    protected fun <R> exclusive(action: () -> R): R {
        if (!directory.isDirectory) directory.mkdirs()
        return RandomAccessFile(File(directory, "lock"), "rw").use { file ->
            file.channel.lock().use {
                staging.remove()
                action()
            }
        }
    }

    private fun File.remove() = check(!exists() || delete())

    protected fun File.replace(sync: Boolean = true, content: DataOutputStream.() -> Unit) {
        try {
            staging.outputStream().use { file ->
                DataOutputStream(file).content()
                if (sync) file.fd.sync()
            }
            check(staging.renameTo(this))
        } finally {
            staging.remove()
        }
    }

    // Advisory, without the lock: whether this device holds a generation at all.
    fun hasEpoch() = envelope.isFile

    fun epoch(): E? = if (hasEpoch()) DataInputStream(envelope.inputStream()).use { it.readEpoch() } else null

    fun activeEpoch(consent: () -> Boolean): E? {
        val current = epoch() ?: run {
            // Revocation can be interrupted between removing the envelope and deleting the pages.
            if (pages.exists()) purge()
            return null
        }
        if (consent()) return current
        purge()
        return null
    }

    protected fun create(epoch: (id: String, iv: ByteArray, wrapped: ByteArray) -> E) {
        val id = UUID.randomUUID().toString()
        val secret = ByteArray(32).also(random::nextBytes)
        try {
            val (iv, wrapped) = keys.wrap(alias, secret, id.toByteArray())
            require(iv.size == 12 && wrapped.size == 48)
            save(epoch(id, iv, wrapped))
        } finally {
            secret.fill(0)
        }
    }

    protected fun save(epoch: E) = envelope.replace { writeEpoch(epoch) }

    open fun purge() {
        // Revoke the generation before deleting any pages, even if the device key is unavailable.
        envelope.remove()
        keys.delete(alias)
        check(pages.deleteRecursively())
    }

    /** What the pages on disk are: the same value means that none changed. */
    fun stamp() = pageNumbers().map { page(it).run { Triple(name, length(), lastModified()) } }

    private fun pageNumbers(): List<Long> = if (!pages.exists()) emptyList() else checkNotNull(pages.list()).map { it.toLong() }.sorted()

    private fun page(number: Long) = File(pages, number.toString())

    /** The device key is gone for good, unlike a Keystore failure that a later try can get past. */
    protected open fun keyLost() = Unit

    private fun key(epoch: E): SecretKeySpec {
        val bytes = try {
            keys.unwrap(alias, epoch.iv, epoch.wrapped, epoch.id.toByteArray())
        } catch (e: AutoBackupKeyLostException) {
            keyLost()
            throw e
        }
        return try {
            SecretKeySpec(bytes, "AES")
        } finally {
            bytes.fill(0)
        }
    }

    private fun read(number: Long, key: SecretKeySpec): List<T> {
        val file = page(number)
        if (file.isFile && file.length() !in 28L..512_000L) throw AEADBadTagException()
        val data = file.readBytes()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
        cipher.updateAAD(number.toString().toByteArray())
        return DataInputStream(ByteArrayInputStream(cipher.doFinal(data, 12, data.size - 12))).readRows(number)
    }

    /** Null for a page no one can read any more, which is deleted. Transient I/O errors are left for a retry. */
    private fun readOrRemove(number: Long, key: SecretKeySpec): List<T>? = try {
        read(number, key)
    } catch (_: AEADBadTagException) {
        // Damaged.
        page(number).remove()
        null
    } catch (_: IllegalArgumentException) {
        // An authentic page in a format this version cannot read, after a downgrade.
        page(number).remove()
        null
    }

    private fun write(number: Long, key: SecretKeySpec, entries: List<T>) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).writeRows(entries)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, ByteArray(12).also(random::nextBytes)))
        cipher.updateAAD(number.toString().toByteArray())
        page(number).replace {
            write(cipher.iv)
            write(cipher.doFinal(bytes.toByteArray()))
        }
    }

    // Only the tail page is rewritten on a normal drain. Whole pages are evicted before growing past the limit.
    protected fun appendRows(epoch: E, recent: List<T>) {
        if (recent.isEmpty()) return
        val key = key(epoch)
        check(pages.isDirectory || pages.mkdir())
        val numbers = pageNumbers().toMutableList()
        // A damaged tail must not stop recording: the page before it, if any, takes its place.
        var tail = emptyList<T>()
        while (tail.isEmpty() && numbers.isNotEmpty()) tail = readOrRemove(numbers.last(), key) ?: emptyList<T>().also { numbers.removeAt(numbers.lastIndex) }
        // Keep the key with its encrypted row, even when earlier pages expire or the tail is compacted.
        var lastId = tail.lastOrNull()?.rowId ?: 0L
        val fresh = recent.takeLast(LIMIT).map { it.numbered(++lastId) }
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

    /** Deletes the rows up to [cutoff]; with [collect], returns what is left, newest first. */
    protected fun sweep(epoch: E, cutoff: Long, now: Long, collect: Boolean): List<T> {
        val key = key(epoch)
        val result = mutableListOf<T>()
        for (number in pageNumbers()) {
            val rows = readOrRemove(number, key) ?: continue
            val kept = rows.filter { it.time > cutoff && it.time <= now }
            when {
                kept.isEmpty() -> page(number).remove()

                kept.size != rows.size -> write(number, key, kept)

                // Pages are in the order of time: none after this one can have expired.
                !collect -> break
            }
            if (collect) result.addAll(kept)
        }
        return result.asReversed()
    }

    companion object {
        const val PAGE_SIZE = 100
        const val LIMIT = 5000
    }
}
