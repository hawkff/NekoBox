package xyz.nekobyte.nekobox.ui

import android.text.format.Formatter
import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONObject
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.ImportTooLargeException
import xyz.nekobyte.nekobox.ktx.MAX_BACKUP_BYTES
import xyz.nekobyte.nekobox.ktx.MAX_ENVELOPE_BYTES
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.readBytesBounded
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal enum class BackupArchiveFormat {
    JSON,
    ZIP,
}

/** A backup larger than a restore reads: refused when it is made, not found unrestorable later. */
internal class BackupTooLargeException(private val size: Long) : IOException("Backup is $size bytes, over the $MAX_BACKUP_BYTES-byte restore limit") {
    override fun getLocalizedMessage(): String = app.getString(R.string.backup_too_large, Formatter.formatFileSize(app, size), Formatter.formatFileSize(app, MAX_BACKUP_BYTES))
}

internal fun encodeBackupArchive(jsonContent: String, format: BackupArchiveFormat): ByteArray {
    val json = jsonContent.toByteArray(Charsets.UTF_8)
    // A restore reads the JSON, zipped or not, up to MAX_BACKUP_BYTES.
    if (json.size > MAX_BACKUP_BYTES) throw BackupTooLargeException(json.size.toLong())
    return when (format) {
        BackupArchiveFormat.JSON -> json

        BackupArchiveFormat.ZIP -> ByteArrayOutputStream().use { output ->
            ZipOutputStream(output).use { zip ->
                zip.setLevel(Deflater.BEST_COMPRESSION)
                zip.putNextEntry(
                    ZipEntry("nekobox_backup.json").apply {
                        method = ZipEntry.DEFLATED
                    },
                )
                zip.write(json)
                zip.closeEntry()
                zip.finish()
            }
            output.toByteArray()
        }
    }
}

/**
 * Reads a backup file named [name]: the JSON itself, or a ZIP whose first entry is it. Either way at most MAX_BACKUP_BYTES
 * of JSON; a JSON file may be an encrypted backup (version 4) up to MAX_ENVELOPE_BYTES.
 */
internal fun decodeBackupArchive(input: InputStream, name: String): JSONObject {
    if (name.endsWith(".zip")) {
        return ZipInputStream(BufferedInputStream(input)).use { zip ->
            if (zip.nextEntry?.name?.endsWith(".json") != true) throw IOException("Invalid backup file format")
            parseBackupJson(zip.readBytesBounded(MAX_BACKUP_BYTES))
        }
    }
    val json = input.readBytesBounded(MAX_ENVELOPE_BYTES)
    val content = parseBackupJson(json)
    if (json.size > MAX_BACKUP_BYTES && !BackupEnvelope.isEnvelope(content)) throw ImportTooLargeException(MAX_BACKUP_BYTES)
    return content
}

private const val MAX_BACKUP_JSON_DEPTH = 32

/**
 * Parses backup JSON from a file, a server or a decryption: one object, nested at most MAX_BACKUP_JSON_DEPTH deep, no key
 * repeated in any object. Checked by a streaming reader first, since the object parser recurses and keeps the last of
 * repeated keys.
 */
internal fun parseBackupJson(json: ByteArray): JSONObject {
    val text = json.toString(Charsets.UTF_8)
    JsonReader(StringReader(text)).use { reader ->
        if (reader.peek() != JsonToken.BEGIN_OBJECT) throw IOException("A backup is a JSON object")
        val open = ArrayDeque<MutableSet<String>?>()
        do {
            when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> {
                    reader.beginObject()
                    open.addLast(HashSet())
                }

                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    open.addLast(null)
                }

                JsonToken.END_OBJECT -> {
                    reader.endObject()
                    open.removeLast()
                }

                JsonToken.END_ARRAY -> {
                    reader.endArray()
                    open.removeLast()
                }

                JsonToken.NAME -> {
                    val name = reader.nextName()
                    if (open.last()?.add(name) != true) throw IOException("Repeated key in backup JSON: $name")
                }

                else -> reader.skipValue()
            }
            if (open.size > MAX_BACKUP_JSON_DEPTH) throw IOException("Backup JSON is nested too deeply")
        } while (open.isNotEmpty())
        if (reader.peek() != JsonToken.END_DOCUMENT) throw IOException("Content after the backup JSON")
    }
    return JSONObject(text)
}
