package xyz.nekobyte.nekobox.ui

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.preference.KeyValuePair
import xyz.nekobyte.nekobox.ktx.MAX_BACKUP_BYTES
import xyz.nekobyte.nekobox.ktx.MAX_ENVELOPE_BYTES
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.readBytesBounded
import xyz.nekobyte.nekobox.ktx.readTextBounded
import java.io.IOException
import java.util.concurrent.TimeUnit

/** A WebDAV failure with a readable message. [code] is the local API's error code for it. */
internal class WebDAVException(val code: String, message: String) : IOException(message)

/**
 * The saved WebDAV server, folder and login, from one read of the settings: every request of one operation (check and
 * upload, or list, pick and download) goes to the endpoint it began with, with the login saved for that server, even if
 * the settings change meanwhile. They are saved together too ([RoomPreferenceDataStore.putStrings]).
 */
internal class WebDAVEndpoint(val server: HttpUrl, val folder: HttpUrl, val authorization: String) {
    companion object {
        /** The settings an endpoint is made of, saved and read together. */
        val KEYS = listOf(Key.WEBDAV_SERVER, Key.WEBDAV_USERNAME, Key.WEBDAV_PASSWORD, Key.WEBDAV_PATH)

        /**
         * For reading the server (check, list, download): one snapshot of the settings as they are now, without waiting for
         * pending writes, so an unrelated settings write that failed cannot keep a restore from its server.
         */
        fun current() = of(DataStore.configurationStore.getStrings(KEYS))

        /** The endpoint saved [settings] name, as an upload reads them with the settings it backs up. */
        fun of(settings: List<KeyValuePair>) = of(settings.filter { it.key in KEYS }.associate { it.key to it.string })

        /** The endpoint [settings] name. An empty folder keeps the one backups have used for it. */
        fun of(settings: Map<String, String?>): WebDAVEndpoint {
            fun text(key: String) = settings[key]
            val server = text(Key.WEBDAV_SERVER)?.takeIf { it.isNotBlank() }
                ?: throw WebDAVException("not_configured", app.getString(R.string.webdav_server_empty))
            val url = try {
                WebDAVSecurity.requireSecureUrl(server)
            } catch (e: Exception) {
                throw WebDAVException("invalid_parameters", e.message.orEmpty())
            }
            if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) {
                throw WebDAVException("invalid_parameters", app.getString(R.string.webdav_url_parts))
            }
            val path = (text(Key.WEBDAV_PATH) ?: "NekoBox").trim('/').takeIf { it.isNotEmpty() } ?: "Nekobox"
            // A collection's URL ends with a slash (RFC 4918); without it a server may redirect, which this client refuses.
            val folder = url.newBuilder().apply { path.split('/').filter { it.isNotEmpty() }.forEach { addPathSegment(it) } }.addPathSegment("").build()
            return WebDAVEndpoint(url, folder, Credentials.basic(text(Key.WEBDAV_USERNAME).orEmpty(), text(Key.WEBDAV_PASSWORD).orEmpty()))
        }
    }
}

/** A full backup and the WebDAV endpoint it goes to, both from one read of the saved settings. */
internal suspend fun webdavBackup(): Pair<WebDAVEndpoint, JSONObject> {
    val settings = savedSettings()
    return WebDAVEndpoint.of(settings) to backupDocument(profiles = true, rules = true, settings = true, settingsRows = settings)
}

/** The one WebDAV client of the Backup screen, the WebDAV settings and the local API. HTTPS only, no redirects. */
internal class WebDAVClient(private val client: OkHttpClient = defaultClient) {
    companion object {
        private val defaultClient = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .callTimeout(90, TimeUnit.SECONDS).build()
        private val timestamp = Regex("""\d{8}_\d{6}""")

        /** Backup names newest first: by the time in the name (older names carry the app version before it), then by name. */
        fun newestFirst(names: List<String>) = names.sortedWith(compareByDescending<String> { timestamp.find(it)?.value.orEmpty() }.thenByDescending { it })
    }

    /** Signs in at the server, then makes sure the backup folder exists. */
    suspend fun check(endpoint: WebDAVEndpoint) {
        call(request(endpoint, endpoint.server).method("PROPFIND", "".toRequestBody()).header("Depth", "0").build()) { response ->
            if (response.code != 207 && !response.isSuccessful) throw failure(response)
        }
        ensureFolder(endpoint)
    }

    /** The folder is created on first use: PROPFIND finds it missing (404), MKCOL creates it. */
    suspend fun ensureFolder(endpoint: WebDAVEndpoint) {
        val missing = call(request(endpoint, endpoint.folder).method("PROPFIND", "".toRequestBody()).header("Depth", "0").build()) { response ->
            when {
                response.code == 404 -> true
                response.code == 207 || response.isSuccessful -> false
                else -> throw failure(response)
            }
        }
        if (missing) {
            call(request(endpoint, endpoint.folder).method("MKCOL", null).build()) { response ->
                if (!response.isSuccessful) throw WebDAVException("remote_error", app.getString(R.string.webdav_create_dir_failed))
            }
        }
    }

    /** Backup names in the folder, newest first. */
    suspend fun list(endpoint: WebDAVEndpoint): List<String> {
        val body = call(request(endpoint, endpoint.folder).method("PROPFIND", "".toRequestBody()).header("Depth", "1").build()) { response ->
            if (response.code != 207) throw failure(response)
            response.body.byteStream().use { it.readTextBounded(2L * 1024 * 1024) }
        }
        val names = try {
            WebDAVSecurity.backupFiles(body, endpoint.folder)
        } catch (e: IllegalArgumentException) {
            throw WebDAVException("invalid_parameters", e.message ?: "Invalid WebDAV listing")
        }
        return newestFirst(names)
    }

    /** Uploads [bytes] as [name] into the folder, which it creates first if needed; an existing file is never replaced. */
    suspend fun upload(endpoint: WebDAVEndpoint, name: String, bytes: ByteArray) {
        require(WebDAVSecurity.isBackupName(name))
        ensureFolder(endpoint)
        val type = if (name.endsWith(".zip")) "application/zip" else "application/json"
        val url = endpoint.folder.newBuilder().addPathSegment(name).build()
        call(request(endpoint, url).header("If-None-Match", "*").put(bytes.toRequestBody(type.toMediaType())).build()) { response ->
            if (!response.isSuccessful) throw failure(response)
        }
    }

    /** The bytes of backup [name]: at most an encrypted backup's size for JSON, a restore's for ZIP. */
    suspend fun download(endpoint: WebDAVEndpoint, name: String): ByteArray {
        if (!WebDAVSecurity.isBackupName(name)) throw WebDAVException("invalid_parameters", "Invalid backup filename")
        val url = endpoint.folder.newBuilder().addPathSegment(name).build()
        return call(request(endpoint, url).get().build()) { response ->
            if (!response.isSuccessful) throw failure(response)
            response.body.byteStream().use { it.readBytesBounded(if (name.endsWith(".json")) MAX_ENVELOPE_BYTES else MAX_BACKUP_BYTES) }
        }
    }

    private fun request(endpoint: WebDAVEndpoint, url: HttpUrl) = Request.Builder().url(url).header("Authorization", endpoint.authorization)

    private fun failure(response: Response) = WebDAVException(
        "remote_error",
        when (response.code) {
            401 -> app.getString(R.string.webdav_auth_error)
            403 -> app.getString(R.string.webdav_permission_denied)
            404 -> app.getString(R.string.webdav_server_not_found)
            in 500..599 -> app.getString(R.string.webdav_server_error)
            else -> app.getString(R.string.webdav_connect_failed, response.code)
        },
    )

    /**
     * Sends [request] and reads its response with [consume], body included, on the client's thread. Cancelling the caller
     * cancels the call at any point, also while the body is still being read.
     */
    private suspend fun <T> call(request: Request, consume: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resumeWith(runCatching { response.use(consume) })
                }
            },
        )
    }
}
