package xyz.nekobyte.nekobox.dns

import android.net.Network
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import libcore.Libcore
import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ktx.app
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.encoding.Base64

internal enum class DnsSnapshot { CURRENT, PREVIOUS, MISSING }

internal enum class DnsUpdateFailure { SIGNATURE, DEPLETED, UPDATE, FETCH }

private const val COMPILER_VERSION = 3

internal data class DnsSource(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean,
    val accepted: Int,
    val ignored: Int,
    val updatedAt: Long,
    internal val bytes: Long = 0,
    internal val digest: String = "",
    internal val previous: String? = null,
    internal val etag: String? = null,
    internal val lastModified: String? = null,
    val verifiedKey: String? = null,
    val failure: DnsUpdateFailure? = null,
    val reasons: Map<String, Int> = emptyMap(),
    val compiler: Int = 0,
    val rewriteCount: Int? = null,
    val rewrites: Boolean = false,
) {
    val supportsRewrites get() = compiler >= COMPILER_VERSION

    override fun toString() = "DnsSource($id)"
}

private const val MAX_SOURCES = 12
internal const val MAX_INPUT = 24L * 1024 * 1024
private const val MAX_TOTAL = 48L * 1024 * 1024
private const val SIGNATURE_BYTES = 64L
private val digestPattern = Regex("[0-9a-f]{64}")
private val reasonCodes = listOf("exception", "syntax", "modifier", "length", "disabled", "pattern")

private fun JSONObject.ignoredReasons(): Map<String, Int> {
    val reasons = optJSONObject("reasons") ?: return emptyMap()
    return reasonCodes.associateWith { reasons.optInt(it) }.filterValues { it > 0 }
}

internal fun validDnsPublicKey(key: String): Boolean {
    if (key.length != 44) return false
    return try {
        val bytes = Base64.decode(key)
        bytes.size == 32 && Base64.encode(bytes) == key
    } catch (_: IllegalArgumentException) {
        false
    }
}

internal class SourceFailure(val resource: Int) : IOException(app.getString(resource))

private fun String?.validator(limit: Int) = this?.takeIf { it.length in 1..limit && it.all { c -> c in ' '..'~' } }

private fun checkUrl(url: String) {
    val uri = if (url.length > 4096) null else runCatching { URI(url) }.getOrNull()
    if (uri == null || !uri.scheme.equals("https", true) || uri.host.isNullOrEmpty() ||
        uri.rawUserInfo != null || uri.rawFragment != null || (uri.port != -1 && uri.port !in 1..65535)
    ) {
        throw SourceFailure(R.string.dns_sources_https)
    }
}

private fun decode(raw: String?): List<DnsSource> {
    if (raw.isNullOrEmpty()) return emptyList()
    val array = JSONArray(raw)
    require(array.length() <= MAX_SOURCES)
    val ids = mutableSetOf<String>()
    return List(array.length()) { index ->
        val json = array.getJSONObject(index)
        val id = json.getString("id")
        require(UUID.fromString(id).toString() == id && ids.add(id))
        val compiler = json.optInt("compiler")
        DnsSource(
            id, json.getString("name"), json.getString("url"), json.getBoolean("enabled"),
            json.getInt("accepted"), json.getInt("ignored"), json.getLong("updatedAt"),
            json.getLong("bytes").also { require(it in 1..MAX_TOTAL) },
            json.getString("digest").also { require(digestPattern.matches(it)) },
            json.optString("previous").takeIf(digestPattern::matches),
            json.optString("etag").validator(1024), json.optString("lastModified").validator(128),
            if (json.has("verifiedKey")) json.getString("verifiedKey").also { require(validDnsPublicKey(it)) } else null,
            DnsUpdateFailure.entries.firstOrNull { it.name == json.optString("failure") },
            json.ignoredReasons(),
            compiler,
            rewriteCount = json.optInt("rewriteCount", -1).takeIf { it >= 0 },
            rewrites = compiler >= COMPILER_VERSION && json.opt("rewrites") == true,
        )
    }
}

private fun encode(sources: List<DnsSource>): String {
    if (sources.size > MAX_SOURCES || sources.sumOf { it.bytes } > MAX_TOTAL) throw SourceFailure(R.string.dns_sources_limit)
    val array = JSONArray()
    for (s in sources) {
        array.put(
            JSONObject().put("id", s.id).put("name", s.name).put("url", s.url).put("enabled", s.enabled)
                .put("accepted", s.accepted).put("ignored", s.ignored).put("updatedAt", s.updatedAt)
                .put("bytes", s.bytes).put("digest", s.digest).put("previous", s.previous)
                .put("etag", s.etag).put("lastModified", s.lastModified)
                .put("verifiedKey", s.verifiedKey).put("failure", s.failure?.name).put("compiler", s.compiler)
                .put("rewriteCount", s.rewriteCount).put("rewrites", s.rewrites)
                .put("reasons", if (s.reasons.isEmpty()) null else JSONObject(s.reasons)),
        )
    }
    return array.toString()
}

private fun File.digest(): String {
    require(length() in 1..MAX_TOTAL)
    val hash = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
    }
    return hash.digest().toHexString()
}

internal suspend fun copyDnsList(input: InputStream, file: File, limit: Long = MAX_INPUT) {
    require(limit in 1..MAX_INPUT)
    file.outputStream().use { output ->
        val buffer = ByteArray(minOf(DEFAULT_BUFFER_SIZE, limit.toInt() + 1))
        var total = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            check(count > 0)
            total += count
            if (total > limit) throw SourceFailure(R.string.dns_sources_limit)
            output.write(buffer, 0, count)
        }
    }
}

internal object DnsSources {
    private val store get() = DataStore.configurationStore
    private val directory get() = File(app.noBackupFilesDir, "dns-lists")
    private val imports = Mutex()

    fun policySources(raw: String? = store.getString(DnsSettings.SOURCES)) = decode(raw)

    // A successful 304 changes the timestamp, not the policy the service loaded.
    fun revision(sources: List<DnsSource>) = sources.filter { it.enabled }.joinToString("|") { "${it.id}:${it.digest}:${it.rewrites}" }

    fun read(): List<DnsSource> = try {
        policySources()
    } catch (_: Exception) {
        emptyList()
    }

    private fun DnsSource.snapshot(hash: String) = File(directory, "$id-$hash")

    // Snapshots found whole in this process, by path, with their size and time then: each connect checks every list.
    // shortcut: damage that changes neither is missed until the process restarts; hash again if that is ever seen.
    private val verified = ConcurrentHashMap<String, Pair<Long, Long>>()

    private fun DnsSource.valid(hash: String) = runCatching {
        val file = snapshot(hash)
        val stamp = file.length() to file.lastModified()
        verified[file.path] == stamp || (file.digest() == hash).also { if (it) verified[file.path] = stamp }
    }.getOrDefault(false)

    // Only the metadata row publishes a version. The service never opens a staging file or waits for a fetch.
    fun file(id: String): File = file(read().firstOrNull { it.id == id })

    private fun DnsSource.validDigest(): String? = if (valid(digest)) digest else previous?.takeIf { valid(it) }

    fun file(source: DnsSource?): File = source?.validDigest()?.let { source.snapshot(it) } ?: File(directory, "missing")

    suspend fun snapshotStatus(source: DnsSource): DnsSnapshot = withContext(Dispatchers.IO) {
        when (source.validDigest()) {
            source.digest -> DnsSnapshot.CURRENT
            null -> DnsSnapshot.MISSING
            else -> DnsSnapshot.PREVIOUS
        }
    }

    private suspend fun edit(action: suspend () -> Unit) = withContext(Dispatchers.IO) {
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SourceFailure) {
            // A provider can attach a suppressed close failure containing the private URI.
            throw SourceFailure(e.resource)
        } catch (_: Exception) {
            throw SourceFailure(R.string.dns_sources_failed)
        }
    }

    private suspend fun commit(old: DnsSource?, next: DnsSource?, apply: Boolean, revoke: Boolean = false) {
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            val source = old ?: requireNotNull(next)
            var reload = apply
            val saved = store.updateStringDurable(DnsSettings.SOURCES) { raw ->
                val sources = decode(raw).toMutableList()
                val index = sources.indexOfFirst { it.id == source.id }
                val current = sources.getOrNull(index)
                when {
                    // Revocation applies to this source even if a refresh replaced its snapshot.
                    revoke && current != null -> {
                        reload = current.enabled && current.rewrites
                        sources[index] = current.copy(rewrites = false)
                    }

                    current != old -> return@updateStringDurable null

                    next == null -> sources.remove(source)

                    old == null -> sources.add(next)

                    else -> sources[index] = next
                }
                encode(sources)
            }
            check(saved)
            if (reload && DataStore.serviceMode == Key.MODE_VPN && (DnsSettings.local || DnsSettings.enabled)) DnsSettings.changed()
            if (old?.enabled != next?.enabled && source.url.isNotEmpty()) schedule()
        }
    }

    suspend fun addUrl(name: String, url: String, publicKey: String? = null) = install(name = name, url = url.trim(), publicKey = publicKey)

    suspend fun addFile(name: String, uri: Uri) = install(name = name, uri = uri)

    suspend fun refresh(id: String) = install(id = id)

    internal suspend fun refreshScheduled(id: String) = install(id = id, scheduled = true)

    // Only one compiler/download at a time. Disable and remove need not wait for it: commit compares the durable row.
    internal suspend fun install(
        id: String? = null,
        name: String = "",
        url: String = "",
        uri: Uri? = null,
        scheduled: Boolean = false,
        publicKey: String? = null,
        scheduledNetwork: suspend () -> Network? = ::scheduledDnsNetwork,
        fetch: suspend (String, File, String?, String?, Network?, Long) -> DnsDownload = ::fetchDnsList,
        verify: (String, ByteArray, ByteArray) -> Boolean = { input, key, signature -> Libcore.verifyDnsListSignature(input, key, signature) },
        compile: (String, String) -> String = { input, output -> Libcore.compileDnsList(input, output) },
    ) = edit {
        imports.withLock {
            val sources = decode(store.getString(DnsSettings.SOURCES))
            val old = id?.let { sources.first { it.id == id } }
            if (old == null && sources.size >= MAX_SOURCES) throw SourceFailure(R.string.dns_sources_limit)
            val source = old ?: DnsSource(UUID.randomUUID().toString(), name.trim().take(128), url, true, 0, 0, 0)
            if (scheduled && (!source.enabled || source.url.isEmpty())) return@withLock
            require(old == null || (uri == null && publicKey == null))
            // Pins are immutable. A saved key only exists after verifying the first version and every replacement.
            val key = old?.verifiedKey ?: publicKey
            if (key != null && !validDnsPublicKey(key)) throw SourceFailure(R.string.dns_sources_bad_key)
            if (uri == null) checkUrl(source.url) else require(uri.scheme == "content" && key == null)
            val vpn = if (scheduled) scheduledNetwork() ?: return@withLock else null
            directory.mkdirs()
            prune(sources)
            val input = File(directory, "input")
            val output = File(directory, "compiled")
            val signature = File(directory, "signature")
            var fetching = false
            try {
                check(!input.exists() && !output.exists() && !signature.exists())
                val valid = old != null && old.valid(old.digest)
                // Retry a failed transfer conditionally, but fetch the bytes again after a compiler
                // upgrade or a rejected update. A 304 cannot recompile rules or verify a rejected pin.
                val validators = old?.takeIf {
                    valid && it.compiler == COMPILER_VERSION && (it.failure == null || it.failure == DnsUpdateFailure.FETCH)
                }
                val download = if (uri != null) {
                    requireNotNull(app.contentResolver.openAssetFileDescriptor(uri, "r")).use { descriptor ->
                        val length = descriptor.length
                        if (length > MAX_INPUT) throw SourceFailure(R.string.dns_sources_limit)
                        descriptor.createInputStream().use { copyDnsList(it, input) }
                        check(length < 0 || input.length() == length)
                    }
                    null
                } else {
                    fetching = true
                    fetch(source.url, input, validators?.etag, validators?.lastModified, vpn, MAX_INPUT).also { fetching = false }
                }
                val etag = download?.etag.validator(1024)
                val modified = download?.lastModified.validator(128)
                if (download?.notModified == true) {
                    check(validators != null && (source.etag != null || source.lastModified != null) && source.valid(source.digest))
                    commit(old, source.copy(updatedAt = System.currentTimeMillis(), etag = etag ?: source.etag, lastModified = modified ?: source.lastModified, failure = null), false)
                    return@withLock
                }
                currentCoroutineContext().ensureActive()
                if (input.length() > MAX_INPUT) throw SourceFailure(R.string.dns_sources_limit)
                require(input.length() > 0)
                if (key != null) {
                    // A disable or removal during the list download also cancels the second request.
                    if (old != null) check(old in policySources())
                    val network = requireNotNull(download?.network)
                    if (scheduled) check(network == vpn && scheduledNetwork() == vpn)
                    try {
                        val detached = fetch(dnsSignatureUrl(source.url), signature, null, null, network, SIGNATURE_BYTES)
                        check(detached.network == network && !detached.notModified && signature.length() == SIGNATURE_BYTES)
                        currentCoroutineContext().ensureActive()
                        check(verify(input.absolutePath, Base64.decode(key), signature.readBytes()))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        throw SourceFailure(R.string.dns_sources_signature_failed)
                    }
                    currentCoroutineContext().ensureActive()
                }
                val result = JSONObject(compile(input.absolutePath, output.absolutePath))
                currentCoroutineContext().ensureActive()
                val accepted = result.getInt("accepted")
                val ignored = result.getInt("ignored")
                if (accepted <= 0 || ignored < 0 || accepted * 2L < source.accepted) throw SourceFailure(R.string.dns_sources_depleted)
                val digest = output.digest()
                val changed = !valid || digest != source.digest
                val next = source.copy(
                    accepted = accepted,
                    ignored = ignored,
                    updatedAt = System.currentTimeMillis(),
                    bytes = maxOf(input.length(), output.length()),
                    digest = digest,
                    previous = if (valid && changed) source.digest else source.previous?.takeUnless { it == digest },
                    etag = etag,
                    lastModified = modified,
                    verifiedKey = key,
                    failure = null,
                    reasons = result.ignoredReasons(),
                    compiler = COMPILER_VERSION,
                    rewriteCount = result.optInt("rewrites", -1).takeIf { it >= 0 },
                )
                if (changed) {
                    RandomAccessFile(output, "rw").use { it.fd.sync() }
                    check(output.renameTo(next.snapshot(digest)))
                }
                try {
                    commit(old, next, changed && next.enabled)
                } finally {
                    if (changed) prune(decode(store.getString(DnsSettings.SOURCES)))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (old != null) {
                    val failure = when ((e as? SourceFailure)?.resource) {
                        R.string.dns_sources_signature_failed -> DnsUpdateFailure.SIGNATURE
                        R.string.dns_sources_depleted -> DnsUpdateFailure.DEPLETED
                        else -> if (fetching && (old.failure == null || old.failure == DnsUpdateFailure.FETCH)) DnsUpdateFailure.FETCH else DnsUpdateFailure.UPDATE
                    }
                    if (old.failure != failure) commit(old, old.copy(failure = failure), false)
                }
                throw e
            } finally {
                input.delete()
                output.delete()
                signature.delete()
            }
        }
    }

    // Called only under the import lock, including after an interrupted publish on the next import.
    private fun prune(sources: List<DnsSource>) {
        val live = sources.flatMap { source -> listOfNotNull(source.digest, source.previous).map { source.snapshot(it).name } }.toSet()
        directory.listFiles()?.forEach { if (it.name !in live) it.delete() }
    }

    suspend fun setEnabled(id: String, enabled: Boolean) = edit {
        val source = read().first { it.id == id }
        if (source.enabled != enabled) {
            if (enabled) check(file(id).isFile)
            commit(source, source.copy(enabled = enabled), true)
        }
    }

    // Compare the exact source shown for confirmation, even if an update finished while the dialog was open.
    suspend fun setRewrites(source: DnsSource, allow: Boolean) = edit {
        if (allow) check(source.supportsRewrites && source.valid(source.digest))
        commit(source, source.copy(rewrites = allow), source.enabled, revoke = !allow)
    }

    suspend fun remove(id: String) = edit {
        val source = read().first { it.id == id }
        commit(source, null, source.enabled)
        source.snapshot(source.digest).delete()
        source.previous?.let { source.snapshot(it).delete() }
    }

    fun schedule() {
        if (store.getString(DnsSettings.SOURCES) == null) return
        DnsListUpdateWorker.schedule(read().any { it.enabled && it.url.isNotEmpty() })
    }
}
