package xyz.nekobyte.nekobox.bg

import android.content.Context
import android.net.Network
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import libcore.Libcore
import org.json.JSONObject
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.dns.MAX_INPUT
import xyz.nekobyte.nekobox.dns.fetchDnsList
import xyz.nekobyte.nekobox.dns.scheduledVpn
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/** The geoip and geosite databases from the provider chosen in Routing: updated by hand on Rule sets, or weekly when that is on. */
internal object RuleSetUpdates {
    const val GEOIP = "geoip.db"
    const val GEOSITE = "geosite.db"

    /** The version of a file imported by hand, which no scheduled update replaces. */
    const val IMPORTED = "Custom"

    private const val CUSTOM_PROVIDER = 4
    private const val MAX_JSON_BYTES = 10L * 1024 * 1024
    private const val MAX_BYTES = 256L * 1024 * 1024
    private const val SCHEDULED_SECONDS = 300L
    private val WEEK = TimeUnit.DAYS.toMillis(7)
    private val LISTS = Regex("(geosite|geoip):([A-Za-z0-9!@_.-]+)")

    // The repositories of the geoip and the geosite file, by provider.
    private val repositories = listOf(
        "SagerNet/sing-geoip" to "SagerNet/sing-geosite",
        "soffchen/sing-geoip" to "soffchen/sing-geosite",
        "Chocolate4U/Iran-sing-box-rules" to "Chocolate4U/Iran-sing-box-rules",
        "L11R/antizapret-sing-box-geo" to "L11R/antizapret-sing-box-geo",
    )
    private val installing = Mutex()

    internal class Release(val url: String, val version: String, val packed: Boolean)

    fun versionFile(file: File) = File(file.parentFile, "${file.nameWithoutExtension}.version.txt")

    /** Whether [file] is due for its weekly check: one imported by hand never is, and neither is one checked this week. */
    fun due(file: File, now: Long = System.currentTimeMillis()): Boolean {
        val version = versionFile(file)
        return !version.isFile || (version.readText().trim() != IMPORTED && now - version.lastModified() !in 0 until WEEK)
    }

    /** The file named [name], packed or not, in GitHub's description of the latest [release]. */
    fun latest(release: JSONObject, name: String): Release {
        val assets = release.getJSONArray("assets")
        val asset = (0 until assets.length()).map(assets::getJSONObject).find { it.optString("name") == name || it.optString("name") == "$name.xz" }
            ?: error("File $name not found in release ${release.optString("url")}")
        return Release(asset.getString("browser_download_url"), release.getString("tag_name"), asset.getString("name").endsWith(".xz"))
    }

    /** The lists of [kind], geosite or geoip, that [texts] name, one a line. */
    fun listsIn(kind: String, texts: List<String?>) = texts.asSequence().filterNotNull().flatMap { LISTS.findAll(it) }
        .filter { it.groupValues[1] == kind }.map { it.groupValues[2] }.distinct().joinToString("\n")

    // Every rule, on or off, and the stored sets: any of them can be in use by the next connection.
    private fun listsInUse(kind: String): String {
        val rules = ProfileDatabase.rulesDao.allRules().flatMap { listOf(it.domains, it.ip, it.config) }
        return listsIn(kind, rules + DataStore.configurationStore.getString(Key.ROUTING_PROFILES) + DataStore.globalCustomConfig)
    }

    /** Updates [file] as the user asks: through the running proxy, if there is one. False when it is the newest already. */
    suspend fun update(file: File): Boolean {
        val client = Libcore.newHttpClient().apply {
            keepAlive()
            throughRunningProxy()
        }
        try {
            return install(file) { url, to, limit -> client.newRequest().apply { setURL(url) }.execute().writeToLimited(to.canonicalPath, limit) }
        } finally {
            client.close()
        }
    }

    /** Updates [file] over [vpn] and nothing else. */
    suspend fun update(file: File, vpn: Network) = install(file) { url, to, limit ->
        fetchDnsList(url, to, null, null, vpn, minOf(limit, MAX_INPUT), SCHEDULED_SECONDS)
    }

    // The new file takes the old one's place in one step, once it has been read whole and holds every list in use.
    internal suspend fun install(
        file: File,
        verify: (Boolean, String, String, String) -> Unit = Libcore::checkRuleSet,
        fetch: suspend (String, File, Long) -> Unit,
    ): Boolean = installing.withLock {
        val download = File(file.parentFile, "${file.name}.tmp")
        val unpacked = File(file.parentFile, "${file.nameWithoutExtension}.unxz.tmp")
        val version = versionFile(file)
        val site = file.name == GEOSITE
        file.parentFile?.mkdirs()
        try {
            val provider = DataStore.rulesProvider
            val release = if (provider == CUSTOM_PROVIDER) {
                Release(if (site) DataStore.rulesGeositeUrl else DataStore.rulesGeoipUrl, SimpleDateFormat("yyyyMMdd", Locale.US).format(Date()), false)
            } else {
                val repository = repositories[provider].let { if (site) it.second else it.first }
                fetch("https://api.github.com/repos/$repository/releases/latest", download, MAX_JSON_BYTES)
                latest(JSONObject(download.readText()), file.name)
            }
            if (provider != CUSTOM_PROVIDER && file.isFile && version.isFile && version.readText().trim() == release.version) {
                // Checked today: the weekly update counts from here.
                version.setLastModified(System.currentTimeMillis())
                return@withLock false
            }
            fetch(release.url, download, MAX_BYTES)
            // The core refuses to unpack more than the same limit.
            if (release.packed) Libcore.unxz(download.path, unpacked.path)
            val fresh = if (release.packed) unpacked else download
            verify(site, fresh.path, file.path, listsInUse(if (site) "geosite" else "geoip"))
            check(fresh.renameTo(file)) { "Unable to save ${file.name}" }
            version.writeText(release.version)
            true
        } finally {
            download.delete()
            unpacked.delete()
        }
    }
}

/** Asks daily whether a week has passed, so a day without the VPN or Wi-Fi does not cost another week. */
internal class RuleSetUpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        for (name in listOf(RuleSetUpdates.GEOIP, RuleSetUpdates.GEOSITE)) {
            val file = File(app.externalAssets, name)
            if (!DataStore.rulesAutoUpdate || !RuleSetUpdates.due(file)) continue
            val vpn = scheduledVpn() ?: return Result.success()
            try {
                RuleSetUpdates.update(file, vpn)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The file in use stays; the next day tries again.
                Logs.w("Rule set $name was not updated", e)
            }
        }
        return Result.success()
    }

    companion object {
        private const val WORK = "RuleSetUpdate"

        fun schedule() {
            val work = WorkManager.getInstance(app)
            if (!DataStore.rulesAutoUpdate) {
                work.cancelUniqueWork(WORK)
                return
            }
            work.enqueueUniquePeriodicWork(
                WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequest.Builder(RuleSetUpdateWorker::class.java, 1, TimeUnit.DAYS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
                    .build(),
            )
        }
    }
}
