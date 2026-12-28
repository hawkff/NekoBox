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
import libcore.Libcore
import org.json.JSONObject
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.dns.fetchDnsList
import xyz.nekobyte.nekobox.dns.scheduledVpn
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import java.io.File
import java.io.RandomAccessFile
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

    private const val TEMPORARY = "rule-set-"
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

    internal class Release(val url: String, val version: String, val packed: Boolean)

    fun versionFile(file: File) = File(file.parentFile, "${file.nameWithoutExtension}.version.txt")

    /**
     * Whether [file] is due for its weekly check. One imported by hand never is, nor one that came without a word of its version: the
     * local API once replaced files without marking them, which leaves the file newer than its version.
     */
    fun due(file: File, now: Long = System.currentTimeMillis()): Boolean {
        if (!file.isFile) return true
        val version = versionOf(file) ?: return false
        val checked = versionFile(file).lastModified()
        return version != IMPORTED && file.lastModified() - checked < TimeUnit.MINUTES.toMillis(1) && now - checked !in 0 until WEEK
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

    // What the next connection can read. The scheduled update also counts rules that are off and the stored sets, which
    // can be turned on without another look at the file; by hand, a provider without those may still be chosen.
    private fun listsInUse(kind: String, scheduled: Boolean): String {
        val rules = ProfileDatabase.rulesDao.run { if (scheduled) allRules() else enabledRules() }.flatMap { listOf(it.domains, it.ip, it.config) }
        val bean = ProfileDatabase.proxyDao.getById(DataStore.selectedProxy)?.let { runCatching { it.requireBean() }.getOrNull() }
        val stored = if (scheduled) DataStore.configurationStore.getString(Key.ROUTING_PROFILES) else null
        return listsIn(kind, rules + bean?.customConfigJson + (bean as? ConfigBean)?.config + stored + DataStore.globalCustomConfig)
    }

    private fun versionOf(file: File) = versionFile(file).takeIf { it.isFile }?.readText()?.trim()

    // Changes with every import and update.
    private fun stamp(file: File) = versionOf(file) to file.lastModified()

    // The monitor covers this process. Background extraction in libcore locks the same private file.
    @Synchronized
    private fun <T> locked(directory: File, action: () -> T): T = RandomAccessFile(File(directory, "rule-sets.lock"), "rw").use { file ->
        file.channel.lock().use { action() }
    }

    /**
     * Puts [fresh] in the place of [file] as [version], in one step that no other writer comes between. With [ifStill], only while
     * that holds: what the user put there meanwhile stays.
     */
    fun place(file: File, fresh: File, version: String, lockDir: File = app.filesDir, ifStill: () -> Boolean = { true }): Boolean = locked(lockDir) {
        if (!ifStill()) return@locked false
        // The version goes first. Cut short here, an import must not pass for a provider's file, which an update may replace,
        // and a provider's file is put right by the next release.
        val old = versionOf(file)
        versionFile(file).writeText(version)
        if (!fresh.renameTo(file)) {
            if (version != IMPORTED && old != null) versionFile(file).writeText(old)
            error("Unable to save ${file.name}")
        }
        true
    }

    /** Updates [file] as the user asks: through the running proxy, if there is one. False when it is the newest already. */
    suspend fun update(file: File): Boolean {
        val client = Libcore.newHttpClient().apply {
            keepAlive()
            throughRunningProxy()
        }
        try {
            return install(file, scheduled = false) { url, to, limit -> client.newRequest().apply { setURL(url) }.execute().writeToLimited(to.canonicalPath, limit) }
        } finally {
            client.close()
        }
    }

    /** Updates [file] over [vpn] and nothing else. */
    suspend fun update(file: File, vpn: Network) = install(file, scheduled = true) { url, to, limit ->
        fetchDnsList(url, to, null, null, vpn, limit, SCHEDULED_SECONDS, profileOnly = true)
    }

    // The new file takes the old one's place only once it has been read whole and holds every list in use.
    internal suspend fun install(
        file: File,
        scheduled: Boolean,
        verify: (Boolean, String, String, String) -> Unit = Libcore::checkRuleSet,
        fetch: suspend (String, File, Long) -> Unit,
    ): Boolean {
        val before = locked(app.filesDir) { stamp(file) }
        val old = before.first
        if (scheduled && old == IMPORTED) return false
        file.parentFile?.mkdirs()
        // What a killed process left behind. An imported file and its version may start with the same word.
        file.parentFile?.listFiles { left -> left.name.startsWith(TEMPORARY) && !left.name.endsWith(".db") && !left.name.endsWith(".version.txt") && System.currentTimeMillis() - left.lastModified() > WEEK }?.forEach { it.delete() }
        // Files of its own: another writer can be at work on the same database.
        val download = File.createTempFile(TEMPORARY, ".tmp", file.parentFile)
        val unpacked = File(download.path + ".unxz")
        val site = file.name == GEOSITE

        // The weekly update counts from here.
        fun checked() = versionFile(file).setLastModified(System.currentTimeMillis())
        try {
            val provider = DataStore.rulesProvider
            val release = if (provider == CUSTOM_PROVIDER) {
                Release(if (site) DataStore.rulesGeositeUrl else DataStore.rulesGeoipUrl, SimpleDateFormat("yyyyMMdd", Locale.US).format(Date()), false)
            } else {
                val repository = repositories[provider].let { if (site) it.second else it.first }
                fetch("https://api.github.com/repos/$repository/releases/latest", download, MAX_JSON_BYTES)
                latest(JSONObject(download.readText()), file.name)
            }
            if (provider != CUSTOM_PROVIDER && file.isFile && old == release.version) {
                checked()
                return false
            }
            fetch(release.url, download, MAX_BYTES)
            val fresh = if (release.packed) unpacked else download
            try {
                // The core refuses to unpack more than the same limit.
                if (release.packed) Libcore.unxz(download.path, unpacked.path)
                verify(site, fresh.path, file.path, listsInUse(if (site) "geosite" else "geoip", scheduled))
            } catch (e: Exception) {
                // The same release would be refused again tomorrow.
                if (scheduled) checked()
                throw e
            }
            return place(file, fresh, release.version) { stamp(file) == before }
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
