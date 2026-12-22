package xyz.nekobyte.nekobox.dns

import android.content.Context
import android.os.SystemClock
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import libcore.BoxInstance
import org.json.JSONObject
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.preference.PublicDatabase
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ui.KeystoreAutoBackupKeyWrap
import xyz.nekobyte.nekobox.utils.PackageCache
import java.io.Closeable
import java.io.File
import java.util.concurrent.TimeUnit

internal object DnsHistory {
    private val store by lazy { DnsHistoryStore(File(app.noBackupFilesDir, "dns-history"), KeystoreAutoBackupKeyWrap) }

    // The settings snapshot may lag behind another process. A restored preference alone is not consent.
    private fun consent() = PublicDatabase.kvPairDao[DnsSettings.HISTORY]?.boolean == true

    fun start(box: BoxInstance): Closeable {
        val collector = DnsHistoryCollector(box::setDnsHistory, box::drainDnsActivity)
        val job = CoroutineScope(Dispatchers.IO).launch {
            while (isActive) {
                try {
                    store.locked { collector.poll(this, ::consent) }
                } catch (_: Exception) {
                    // A storage failure must not stop DNS or leave native recording on.
                    collector.suspendRecording()
                }
                delay(2000)
            }
        }
        return Closeable {
            job.cancel()
            collector.close()
        }
    }

    class Snapshot(
        val counts: DnsHistoryCounts,
        val hours: Int?,
        val entries: List<DnsHistoryEntry>,
        val sources: Map<String, String>,
        val epochId: String? = null,
    ) {
        /** The totals come first: until the names are read too, or cannot be, a saved history is still loading. */
        val complete get() = epochId != null || hours == null || counts.unavailable
    }

    suspend fun snapshot(inspect: Boolean, prune: Boolean, previous: Snapshot? = null): Snapshot = withContext(Dispatchers.IO) {
        val sources = if (inspect) DnsSources.read().associate { it.id to it.name } else emptyMap()
        store.locked {
            val epoch = activeEpoch(::consent)
            val now = System.currentTimeMillis()
            // Reuse only a visible, unchanged generation. Always recheck consent and expiry under the lock.
            val entries = if (epoch != null && inspect && !prune && previous != null && previous.epochId == epoch.id &&
                previous.hours == epoch.hours && previous.counts == counts() && !previous.counts.unavailable &&
                previous.entries.all { it.time <= now && it.time > now - epoch.hours * 3_600_000L }
            ) {
                previous.entries
            } else if (epoch != null && (inspect || prune)) {
                try {
                    prune(epoch, now, collect = inspect)
                } catch (_: Exception) {
                    return@locked Snapshot(counts().copy(unavailable = true), epoch.hours, emptyList(), emptyMap())
                }
            } else {
                emptyList()
            }
            Snapshot(counts(), epoch?.hours, entries, sources, if (inspect) epoch?.id else null)
        }
    }

    // Prune even while disconnected. Reads enforce the exact cutoff if Android defers this job.
    class Expire(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result = try {
            withContext(Dispatchers.IO) {
                store.locked { activeEpoch(::consent)?.let { prune(it, System.currentTimeMillis()) } }
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.retry()
        }
    }

    private const val EXPIRY = "DnsHistoryExpiry"

    suspend fun setEnabled(enabled: Boolean) = withContext(NonCancellable + Dispatchers.IO) {
        if (enabled) {
            try {
                WorkManager.getInstance(app).enqueueUniquePeriodicWork(
                    EXPIRY,
                    ExistingPeriodicWorkPolicy.KEEP,
                    PeriodicWorkRequest.Builder(Expire::class.java, 1, TimeUnit.HOURS)
                        .setInitialDelay(1, TimeUnit.HOURS).build(),
                )
                DnsSettings.history = true
                DataStore.configurationStore.awaitWrites()
                store.locked {
                    check(consent())
                    purge()
                    create(24)
                }
            } catch (e: Exception) {
                DnsSettings.history = false
                throw e
            }
        } else {
            try {
                store.locked { purge() }
                WorkManager.getInstance(app).cancelUniqueWork(EXPIRY)
            } finally {
                DnsSettings.history = false
                DataStore.configurationStore.awaitWrites()
            }
        }
    }

    suspend fun clear() = withContext(NonCancellable + Dispatchers.IO) {
        store.locked {
            val hours = runCatching { epoch()?.hours }.getOrNull()
            purge()
            if (hours != null && consent()) create(hours)
        }
    }

    suspend fun setRetention(hours: Int) = withContext(NonCancellable + Dispatchers.IO) {
        store.locked {
            check(consent())
            prune(checkNotNull(epoch()), System.currentTimeMillis(), hours)
            Unit
        }
    }
}

internal class DnsHistoryCollector(
    private val setRecording: (Boolean) -> Unit,
    private val drain: () -> String,
) : Closeable {
    private var closed = false
    private var initialized = false
    private var generation: String? = null
    private var nextPrune = 0L
    private var lost = 0L
    private var published: DnsHistoryCounts? = null
    private var session: Long? = null

    // Teardown waits only for the native calls, never for a file lock, disk or the Keystore.
    @Synchronized
    private fun batch(id: String?): String? {
        if (closed) return null
        if (!initialized || id != generation) {
            // Clear even after a rapid off/on between two polls, or a clear during box startup.
            setRecording(false)
            if (id != null) setRecording(true)
            generation = id
            initialized = true
            nextPrune = 0
        }
        return drain()
    }

    @Synchronized
    fun suspendRecording() {
        if (!closed) runCatching { setRecording(false) }
        initialized = false
    }

    @Synchronized
    override fun close() {
        suspendRecording()
        closed = true
    }

    // The counters are not encrypted. Accept only fixed codes from the core.
    private fun JSONObject.failure(): DnsFailure? {
        val failure = optJSONObject("failure") ?: return null
        val location = failure.optString("location")
        val reason = failure.optString("reason")
        if (location !in listOf("primary", "secondary", "profile", "filter", "captive")) return null
        if (reason !in listOf("timeout", "servfail", "certificate", "exchange", "aliases", "rewrite")) return null
        return DnsFailure(failure.optLong("time"), location, reason)
    }

    fun poll(store: DnsHistoryStore, consent: () -> Boolean) {
        var unavailable = false
        val epoch = try {
            store.activeEpoch(consent)
        } catch (_: Exception) {
            unavailable = true
            null
        }
        val json = JSONObject(batch(epoch?.id) ?: return)
        if (epoch != null) {
            val events = json.optJSONArray("events")
            val size = events?.length() ?: 0
            try {
                val now = System.currentTimeMillis()
                if (SystemClock.elapsedRealtime() >= nextPrune) {
                    store.prune(epoch, now)
                    nextPrune = SystemClock.elapsedRealtime() + 60_000
                }
                if (events != null && size > 0) {
                    val rows = List(size) { index ->
                        with(events.getJSONObject(index)) {
                            val domain = getString("domain")
                            val alias = optString("alias")
                            val type = getString("type")
                            val source = optString("source")
                            require(domain.length in 1..255 && alias.length <= 255 && type.length <= 32 && source.length <= 256)
                            val uid = optInt("uid", -1)
                            val packages = PackageCache.uidMap[uid]?.joinToString()?.take(512).orEmpty()
                            val rule = optString("rule").take(512)
                            DnsHistoryEntry(getLong("time"), domain, type, uid, getBoolean("blocked"), source, alias, packages, rule, optBoolean("rewritten"), failure())
                        }
                    }
                    store.append(epoch, rows, now)
                }
            } catch (_: Exception) {
                lost += size
                unavailable = true
                suspendRecording()
            }
        }
        // A new core can reach the previous totals between two UI polls.
        val sessionId = session ?: (store.counts().session + 1).also { session = it }
        val counts = DnsHistoryCounts(
            json.getLong("total"),
            json.getLong("blocked"),
            json.optLong("dropped") + lost,
            unavailable,
            json.optLong("failures"),
            json.failure(),
            sessionId,
        )
        if (counts != published || counts.unavailable) {
            store.publish(counts)
            published = counts
        }
    }
}
