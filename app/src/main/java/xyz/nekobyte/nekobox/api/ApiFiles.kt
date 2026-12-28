package xyz.nekobyte.nekobox.api

import android.content.Context
import libcore.Libcore
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import xyz.nekobyte.nekobox.bg.RuleSetUpdates
import xyz.nekobyte.nekobox.bg.throughRunningProxy
import xyz.nekobyte.nekobox.ui.sanitizeAssetFileName
import xyz.nekobyte.nekobox.utils.SendLog
import java.io.File
import java.security.MessageDigest
import java.util.Base64

internal class ApiFiles(private val context: Context, private val logTail: (Long) -> ByteArray = SendLog::getNekoLog) {
    private val root get() = context.getExternalFilesDir(null) ?: context.filesDir

    private fun asset(name: String): File {
        requireApi(sanitizeAssetFileName(name) == name, "A rule set basename ending in .db is required")
        val parent = root.canonicalFile
        val file = File(parent, name)
        requireApi(file.canonicalPath == file.absolutePath, "Symbolic links are not allowed")
        return file
    }

    fun list() = jsonArray(
        root.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".db") && it.canonicalPath == it.absolutePath }.map {
            JSONObject().put("name", it.name).put("bytes", it.length()).put("modifiedAt", it.lastModified())
        },
    )

    fun import(name: String, base64: String, confirm: Boolean): JSONObject {
        val file = asset(name)
        if (file.exists() && !confirm) reject("confirmation_required", "Replacing a rule set requires confirm=true")
        val bytes = try {
            Base64.getDecoder().decode(base64)
        } catch (_: IllegalArgumentException) {
            reject("invalid_parameters", "Invalid base64 content")
        }
        requireApi(bytes.isNotEmpty() && bytes.size <= 1_500_000, "Rule set import must contain 1..1500000 bytes; use assets.download for larger files")
        val temporary = File.createTempFile("api-asset-", ".tmp", root)
        try {
            temporary.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            replace(file, temporary)
        } finally {
            temporary.delete()
        }
        return info(file)
    }

    fun download(name: String, url: String, sha256: String, confirm: Boolean): JSONObject {
        val file = asset(name)
        if (file.exists() && !confirm) reject("confirmation_required", "Replacing a rule set requires confirm=true")
        requireApi(url.toHttpUrlOrNull()?.isHttps == true, "Rule set downloads require HTTPS")
        requireApi(sha256.matches(Regex("[0-9a-f]{64}")), "A lowercase SHA-256 checksum is required")
        val temporary = File.createTempFile("api-asset-", ".tmp", root)
        val client = Libcore.newHttpClient()
        try {
            client.setTimeoutMs(120_000)
            client.throughRunningProxy()
            val response = client.newRequest().apply { setURL(url) }.execute()
            response.writeToLimited(temporary.path, 256L * 1024 * 1024)
            requireApi(hash(temporary) == sha256, "Rule set checksum does not match")
            replace(file, temporary)
        } finally {
            client.close()
            temporary.delete()
        }
        return info(file)
    }

    // The app's own two are marked as imported, so the weekly update leaves them alone.
    private fun replace(file: File, fresh: File) {
        if (file.name == RuleSetUpdates.GEOIP || file.name == RuleSetUpdates.GEOSITE) {
            RuleSetUpdates.place(file, fresh, RuleSetUpdates.IMPORTED, context.filesDir)
        } else {
            check(fresh.renameTo(file)) { "Rule set could not be replaced" }
        }
    }

    fun delete(name: String): JSONObject {
        requireApi(name !in setOf(RuleSetUpdates.GEOIP, RuleSetUpdates.GEOSITE), "Bundled rule sets cannot be deleted")
        val file = asset(name)
        if (!file.isFile) reject("not_found", "Rule set does not exist")
        if (!file.delete()) reject("operation_failed", "Rule set could not be deleted")
        return JSONObject().put("deleted", true)
    }

    fun log(maxBytes: Long): JSONObject {
        requireApi(maxBytes in 1..1_048_576, "maxBytes must be 1..1048576")
        // One byte more than asked for tells whether the log is longer than what is returned.
        val read = logTail(maxBytes + 1)
        val bytes = if (read.size > maxBytes) read.copyOfRange(1, read.size) else read
        return JSONObject().put("text", String(bytes, Charsets.UTF_8)).put("bytes", bytes.size).put("truncated", read.size > maxBytes)
    }

    private fun info(file: File) = JSONObject().put("name", file.name).put("bytes", file.length()).put("sha256", hash(file))
    private fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
