package xyz.nekobyte.nekobox.ktx

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/** Shared cap for untrusted imported/downloaded content. Mirrors the Clash YAML codePointLimit. */
const val MAX_IMPORT_BYTES: Long = 10L * 1024 * 1024 // 10 MiB

/** What a backup restore reads, from a file, WebDAV or the local API; backups larger than this fail when made. */
const val MAX_BACKUP_BYTES: Long = 16L * 1024 * 1024 // 16 MiB

/** An encrypted backup of a MAX_BACKUP_BYTES document: the Base64url of it and its tag, and the header. */
const val MAX_ENVELOPE_BYTES: Long = ((MAX_BACKUP_BYTES + 16) * 4 + 2) / 3 + 4096

class ImportTooLargeException(limit: Long) : IOException("Imported content exceeds the $limit-byte limit")

/** Read at most [limit] bytes; throw [ImportTooLargeException] if the stream is larger. */
fun InputStream.readBytesBounded(limit: Long = MAX_IMPORT_BYTES): ByteArray {
    val buf = ByteArray(8 * 1024)
    val out = ByteArrayOutputStream()
    var total = 0L
    while (true) {
        val n = read(buf)
        if (n < 0) break
        total += n
        if (total > limit) throw ImportTooLargeException(limit)
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

/** Read at most [limit] bytes and decode as UTF-8. */
fun InputStream.readTextBounded(limit: Long = MAX_IMPORT_BYTES): String = readBytesBounded(limit).toString(Charsets.UTF_8)
