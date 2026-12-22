package xyz.nekobyte.nekobox.firewall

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
import org.json.JSONArray
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.preference.PublicDatabase
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.boolean
import xyz.nekobyte.nekobox.ui.KeystoreAutoBackupKeyWrap
import xyz.nekobyte.nekobox.ui.ServiceReload
import java.io.Closeable
import java.io.File
import java.util.concurrent.TimeUnit

/** Opt-in, encrypted history of connections the firewall denied, kept on this device for up to 24 hours. */
internal object FirewallHistory {
    // Device-only: a restored value must not turn recording on.
    const val KEY = "firewallHistory"
    private const val EXPIRY = "FirewallHistoryExpiry"

    private val store by lazy { FirewallHistoryStore(File(app.noBackupFilesDir, "firewall-history"), KeystoreAutoBackupKeyWrap) }
    private var preference by DataStore.configurationStore.boolean(KEY)

    /** Whether the core should collect denials. A preference without this device's key generation is not consent. */
    val enabled: Boolean get() = preference && store.hasEpoch()

    // The cached settings may lag behind another process. Read the database itself off the main thread.
    private fun consent() = PublicDatabase.kvPairDao[KEY]?.boolean == true

    /** Saves drained denials off the main thread until closed, or until history is turned off. */
    fun start(box: BoxInstance, onFailure: () -> Unit): Closeable {
        if (!enabled) return Closeable {}
        val pump = FirewallHistoryPump(box::drainFirewallEvents, box::stopFirewallHistory, onFailure)
        val job = CoroutineScope(Dispatchers.IO).launch {
            while (isActive) {
                if (!pump.poll(store, ::consent)) break
                delay(2000)
            }
        }
        return Closeable {
            job.cancel()
            pump.close()
        }
    }

    suspend fun saved(): Boolean = withContext(Dispatchers.IO) { store.locked { activeEpoch(::consent) != null } }

    /** What was read, and the pages it was read from. */
    class Saved(val entries: List<FirewallEvent>, val epochId: String, val pages: Any)

    /** Saved denials, newest first, or null while history is off; [previous] again while nothing changed or expired. */
    suspend fun entries(previous: Saved?): Saved? = withContext(Dispatchers.IO) {
        store.locked {
            val epoch = activeEpoch(::consent) ?: return@locked null
            val now = System.currentTimeMillis()
            if (previous != null && previous.epochId == epoch.id && previous.pages == stamp() &&
                previous.entries.all { it.time <= now && it.time > now - FirewallHistoryStore.RETENTION_MS }
            ) {
                previous
            } else {
                Saved(prune(epoch, now, collect = true), epoch.id, stamp())
            }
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

    suspend fun setEnabled(enabled: Boolean) = withContext(NonCancellable + Dispatchers.IO) {
        if (enabled) {
            try {
                WorkManager.getInstance(app).enqueueUniquePeriodicWork(
                    EXPIRY,
                    ExistingPeriodicWorkPolicy.KEEP,
                    PeriodicWorkRequest.Builder(Expire::class.java, 1, TimeUnit.HOURS).setInitialDelay(1, TimeUnit.HOURS).build(),
                )
                preference = true
                DataStore.configurationStore.awaitWrites()
                store.locked {
                    check(consent())
                    purge()
                    create(System.currentTimeMillis())
                }
            } catch (e: Exception) {
                preference = false
                throw e
            }
        } else {
            try {
                store.locked { purge() }
                WorkManager.getInstance(app).cancelUniqueWork(EXPIRY)
            } finally {
                preference = false
                DataStore.configurationStore.awaitWrites()
            }
        }
        ServiceReload.changed()
    }

    suspend fun clear() = withContext(NonCancellable + Dispatchers.IO) {
        store.locked {
            purge()
            if (consent()) create(System.currentTimeMillis())
        }
    }
}

internal class FirewallHistoryPump(private val drain: () -> String, private val stop: () -> Unit, private val onFailure: () -> Unit) : Closeable {
    private var closed = false
    private var nextPrune = 0L

    // Teardown waits only for the native call, never for the file lock, disk or the Keystore.
    @Synchronized
    private fun batch(): String? = if (closed) null else drain()

    @Synchronized
    override fun close() {
        if (!closed) stop()
        closed = true
    }

    /** False once consent is gone: the native queue is discarded and collection stops. */
    fun poll(store: FirewallHistoryStore, consent: () -> Boolean, clock: () -> Long = System::currentTimeMillis): Boolean = try {
        store.locked {
            val epoch = activeEpoch(consent) ?: run {
                this@FirewallHistoryPump.close()
                return@locked false
            }
            val json = batch() ?: return@locked false
            val now = clock()
            if (SystemClock.elapsedRealtime() >= nextPrune) {
                prune(epoch, now)
                nextPrune = SystemClock.elapsedRealtime() + 60_000
            }
            append(epoch, parseFirewallEvents(json), now)
            true
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Report the gap through the live service, even when the disk is full.
        synchronized(this) { if (!closed) onFailure() }
        true
    }
}

private val FIREWALL_REASONS = setOf("app", "new", "wifi", "mobile", "isolate", "lockdown", "unknown", "locked", "background", "dns", "http", "udp", "route")
private val ADDRESS = Regex("[0-9A-Fa-f:.]{0,45}")

// The core is a trust boundary for what reaches disk and the screen. Drop events outside the fixed contract.
internal fun parseFirewallEvents(json: String): List<FirewallEvent> {
    if (json.isBlank()) return emptyList()
    val events = JSONArray(json)
    return List(events.length()) { events.optJSONObject(it) }.mapNotNull { event ->
        val reason = event?.optString("reason") ?: return@mapNotNull null
        val ip = event.optString("ip")
        val domain = event.optString("domain")
        val port = event.optInt("port", -1)
        val time = event.optLong("time")
        if (reason !in FIREWALL_REASONS || !ADDRESS.matches(ip) || domain.length > 255 || port !in 0..65535 || time <= 0) return@mapNotNull null
        val uid = event.optInt("uid", -1).coerceAtLeast(-1)
        val network = event.optString("network").takeIf { it == "tcp" || it == "udp" || it == "icmp" }.orEmpty()
        // Never reconstruct an owner from a UID that may have changed hands since the denial.
        val packages = event.optString("packages").takeIf { uid >= 0 && it.length <= 512 && it.none(Char::isISOControl) }.orEmpty()
        FirewallEvent(time, uid, packages, ip, domain, port, network, reason)
    }
}
