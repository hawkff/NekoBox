package xyz.nekobyte.nekobox.bg.proto

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.withLock
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.aidl.SpeedDisplayData
import xyz.nekobyte.nekobox.aidl.TrafficData
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.bg.ServiceNotification
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.StoredTraffic
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult
import xyz.nekobyte.nekobox.fmt.TAG_BYPASS
import xyz.nekobyte.nekobox.fmt.TAG_PROXY
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ui.ConnectWidgets

internal fun trafficPollingInterval(notificationInterval: Int) = notificationInterval.takeIf { it > 0 }?.toLong() ?: 1_000L

// Between two rounds that nobody watches. The core counts on, so a later round misses no bytes.
private const val IDLE_POLLING_MS = 30_000L

/**
 * Whether the rounds can wait: the screen is off, so neither the notification nor a widget shows the speed, and no
 * screen or local API is connected, by the ids of the [connections]. Never in a group that picks its server
 * ([selectorGroupId]): the rounds follow its switches, and credit what was counted to the right server.
 */
internal fun trafficIdle(screenOn: Boolean, selectorGroupId: Long, connections: Collection<Int>) = !screenOn && selectorGroupId < 0L &&
    NekoBoxConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND !in connections && NekoBoxConnection.CONNECTION_ID_LOCAL_API !in connections

/**
 * Runs [work] on the stored traffic totals; null when it failed. The counting runs where nothing catches an error, which
 * would end the process and the tunnel with it: a database that is full, locked or damaged costs totals instead.
 */
internal inline fun <T> trafficDatabaseWork(work: () -> T): T? = try {
    work()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Logs.w("traffic totals unavailable", e)
    null
}

/** The outbound tags whose traffic the core counts in a config: the selected path, direct, and each profile's own. */
internal fun statsTags(config: ConfigBuildResult) = if (config.advancedSelection) {
    config.profileTagMap.values.toSet() + TAG_BYPASS
} else {
    setOf(TAG_PROXY, TAG_BYPASS) + config.trafficMap.keys
}

class TrafficLooper(
    val data: BaseService.Data,
    private val sc: CoroutineScope,
) {

    private var job: Job? = null

    // What the running config's profiles counted, by profile and by tag. Read and changed only under data.traffic:
    // in a round of the loop, in a store and in a clear.
    internal val idMap = mutableMapOf<Long, TrafficUpdater.TrafficLooperData>() // id to 1 data
    internal val tagMap = mutableMapOf<String, TrafficUpdater.TrafficLooperData>() // tag to 1 data

    // for display
    private val itemBypass = TrafficUpdater.TrafficLooperData(tag = TAG_BYPASS)

    // Asks the core for the items' traffic; null until they count. Read and set under data.traffic.
    private var trafficUpdater: TrafficUpdater? = null

    private val listenerCame = Channel<Unit>(Channel.CONFLATED)

    /** Someone may see the counters from now on: a round that waits for that runs at once. */
    fun wake() {
        listenerCame.trySend(Unit)
    }

    /** Waits for the next round while nobody watches, until [wake] at most. */
    internal suspend fun awaitListener() = withTimeoutOrNull(IDLE_POLLING_MS) { listenerCame.receive() }

    // The last totals are stored. Read and set under data.traffic.
    private var stopped = false

    // Read on request by the local API through the service binder.
    @Volatile var latestSpeed: SpeedDisplayData? = null
        private set

    suspend fun stop() {
        // cancelAndJoin (not cancel): wait for the loop coroutine to actually finish before the
        // final flush.
        job?.cancelAndJoin()
        data.traffic.withLock {
            // finally traffic post
            store()
            stopped = true
        }
    }

    /**
     * Stores the totals now, for the service's persistStats() hook on ACTION_SHUTDOWN, so a hard shutdown doesn't
     * drop the last session's bytes. Safe to call more than once. After stop() it stores nothing: the totals are
     * stored by then, and a clear that came since has to stand.
     */
    suspend fun persist() = data.traffic.withLock { if (!stopped) store() }

    // Flushes the cumulative rx/tx of the profiles this session counted traffic for into the DB (ProxyEntity.tx/rx)
    // and broadcasts a final traffic update. The rows of the rest hold their totals already. The caller holds
    // data.traffic.
    private suspend fun store() {
        if (!DataStore.profileTrafficStatistics) return
        // What the core counted since the last round, which can be IDLE_POLLING_MS ago. A closed core still tells.
        trafficUpdater?.updateAll()
        val traffic = write(idMap.keys) ?: return
        data.binder.broadcast { b ->
            b.cbTrafficUpdateList(traffic)
        }
        Logs.d("finally traffic post done")
    }

    /**
     * Stores the totals of the profiles [ids] that counted, and adds each one's not-yet-persisted session delta to its
     * lifetime columns, in one transaction. The flushed markers advance only AFTER it committed, so a failed write
     * neither drops bytes nor counts them twice, and a second call before more traffic flows adds nothing. Returns the
     * totals stored; null when the database failed, and a later store has them all again. The caller holds data.traffic,
     * so no two of them add the same delta. Gated by profileTrafficStatistics by its callers.
     */
    private fun write(ids: Collection<Long>): List<TrafficData>? = trafficDatabaseWork {
        val items = ArrayList<TrafficUpdater.TrafficLooperData>()
        val stored = ArrayList<TrafficData>()
        ProfileDatabase.instance.runInTransaction {
            reconcile()
            for (id in ids) {
                val item = idMap[id] ?: continue
                if (item === itemBypass || !item.counted) continue
                items.add(item)
                if (put(id, item)) stored.add(TrafficData(id = id, rx = item.rx, tx = item.tx))
                val rxAdd = maxOf(0L, item.rx - item.rxBase - item.lifetimeFlushedRx)
                val txAdd = maxOf(0L, item.tx - item.txBase - item.lifetimeFlushedTx)
                if (rxAdd != 0L || txAdd != 0L) ProfileManager.addLifetimeTraffic(id, rxAdd, txAdd)
            }
        }
        for (item in items) {
            item.lifetimeFlushedRx = maxOf(item.lifetimeFlushedRx, item.rx - item.rxBase)
            item.lifetimeFlushedTx = maxOf(item.lifetimeFlushedTx, item.tx - item.txBase)
        }
        stored
    }

    fun start() {
        job = sc.launch { loop() }
    }

    // Read by the service binder on its own threads.
    @Volatile var selectorNowId = -114514L
    var selectorNowFakeTag = ""

    /**
     * Takes up the clears screens made since the items last looked at their rows: an item whose stored totals were
     * cleared counts from zero like them. The rows tell, so it does not take the service to have heard of a clear.
     * Returns the rows' totals as it read them. The caller holds data.traffic.
     */
    fun reconcile(): Map<Long, StoredTraffic> {
        val stored = ProfileDatabase.proxyDao.getTraffic().associateBy { it.id }
        for ((id, item) in idMap) {
            val now = stored[id] ?: continue
            if (now.trafficResets == item.resets) continue
            item.clear()
            item.resets = now.trafficResets
        }
        return stored
    }

    // Stores an item's totals onto the ones it counted from. False when those were cleared in the instant since
    // reconcile() looked, or the row is gone: the zeros of the clear stand.
    private fun put(id: Long, item: TrafficUpdater.TrafficLooperData) = ProfileDatabase.proxyDao.updateTraffic(id, item.rx, item.tx, item.resets) > 0

    /**
     * The config's profiles start counting, from the totals their rows hold now: the config read them when it was
     * built, and a screen may have cleared them since. The caller holds data.traffic.
     */
    internal fun begin(config: ConfigBuildResult) {
        idMap.clear()
        idMap[-1] = itemBypass
        val stored = ProfileDatabase.proxyDao.getTraffic().associateBy { it.id }

        fun count(id: Long, tag: String, ignore: Boolean) {
            val now = stored[id]
            val item = TrafficUpdater.TrafficLooperData(
                tag = tag,
                rx = now?.rx ?: 0,
                tx = now?.tx ?: 0,
                rxBase = now?.rx ?: 0,
                txBase = now?.tx ?: 0,
                ignore = ignore,
                resets = now?.trafficResets ?: 0,
            )
            idMap[id] = item
            // The last one listed stays: the profile the tag belongs to.
            tagMap[tag] = item
            Logs.d("traffic count $tag to $id")
        }
        if (config.advancedSelection) {
            // Several exits can carry traffic at once. The core counts each member, not the group tag.
            config.profileTagMap.forEach { (id, tag) -> count(id, tag, ignore = false) }
        } else if (config.selectorGroupId >= 0L) {
            // In a group that picks its server only the picked profile counts, under the group's own tag. Each
            // profile the config can pick has one item, known by the tag the config gave that profile alone; the
            // hops of a path share tags and have none.
            config.profileTagMap.forEach { (id, tag) -> count(id, tag, ignore = true) }
            applySelect(config.mainEntId)
        } else {
            config.trafficMap.forEach { (tag, ents) -> for (ent in ents) count(ent.id, tag, ignore = false) }
        }
    }

    // The caller holds data.traffic.
    private fun applySelect(id: Long) {
        Logs.d("select traffic count $TAG_PROXY to $id, old id is $selectorNowId")
        val oldData = idMap[selectorNowId]
        val newData = idMap[id] ?: return
        oldData?.apply {
            tag = selectorNowFakeTag
            ignore = true
            // The profile switched away from stores its totals now, and the round waits for that: a write left to
            // finish on its own could land after a clear, or after the last totals were stored at a stop. This item
            // counts for that profile alone, while its tag can list more of them, such as the hops of a chain.
            // A write that failed is made up for by the last store, which has every item that counted.
            if (DataStore.profileTrafficStatistics) write(listOf(selectorNowId))
        }
        selectorNowFakeTag = newData.tag
        selectorNowId = id
        newData.apply {
            tag = TAG_PROXY
            ignore = false
        }
    }

    // The "proxy" group picks members on its own (urltest failover, or a selector switched without
    // a restart), so poll its current pick each tick and move accounting, notification title
    // and the UI's selected profile along with it.
    private suspend fun followGroupSelection(proxy: ProxyInstance) {
        val nowTag = proxy.box.selectedOutbound()
        if (nowTag.isEmpty() || nowTag == selectorNowFakeTag) return
        val id = proxy.config.profileTagMap.entries.firstOrNull { it.value == nowTag }?.key ?: return
        if (id == selectorNowId) return
        val ent = ProfileManager.getProfile(id) ?: return
        // Read before the switch: when the database fails, the next round follows the pick as a whole.
        val title = ServiceNotification.genTitle(ent)
        applySelect(id)
        proxy.displayProfileName = title
        data.notification?.postNotificationTitle(data.dns.title(proxy.displayProfileName))
        data.binder.broadcast { it.cbSelectorUpdate(id) }
        ConnectWidgets.requestRefresh()
    }

    private suspend fun loop() {
        val notificationInterval = DataStore.speedInterval
        val delayMs = trafficPollingInterval(notificationInterval)
        val showDirectSpeed = DataStore.showDirectSpeed
        val profileTrafficStatistics = DataStore.profileTrafficStatistics

        while (sc.isActive) {
            val proxy = data.proxy
            if (proxy == null || !proxy.isInitialized()) {
                delay(delayMs)
                continue
            }
            // Visible UI consumes live traffic samples.
            val listening = data.state == BaseService.State.Connected &&
                data.binder.callbackIdMap.containsValue(NekoBoxConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND)

            // One round of counting. A clear from a screen and a store at shutdown wait for it, and it for them. The
            // lists are told within the round, so its totals never reach them after the zeros of a later clear.
            val speed = data.traffic.withLock {
                // Without the database this round counts nothing: the core keeps its counts for the next one.
                val updater = trafficDatabaseWork {
                    if (trafficUpdater == null) {
                        begin(proxy.config)
                        trafficUpdater = TrafficUpdater(idMap.values.toList(), proxy.box::queryStats)
                    }
                    // Selecting a backup as the saved profile would discard the original group's policy on restart.
                    if (proxy.config.selectorGroupId >= 0L && !proxy.config.advancedSelection) followGroupSelection(proxy)
                    trafficUpdater
                } ?: return@withLock null

                updater.updateAll()
                if (!sc.isActive) return

                // add all non-bypass to "main"
                var mainTxRate = 0L
                var mainRxRate = 0L
                var mainTx = 0L
                var mainRx = 0L
                tagMap.forEach { (_, it) ->
                    if (!it.ignore) {
                        mainTxRate += it.txRate
                        mainRxRate += it.rxRate
                    }
                    mainTx += it.tx - it.txBase
                    mainRx += it.rx - it.rxBase
                }

                // speed
                val speed = SpeedDisplayData(
                    mainTxRate,
                    mainRxRate,
                    if (showDirectSpeed) itemBypass.txRate else 0L,
                    if (showDirectSpeed) itemBypass.rxRate else 0L,
                    mainTx,
                    mainRx,
                )

                if (listening) {
                    // Only the profiles this session counted traffic for: a list shows the stored totals of the rest
                    // already, and a group of hundreds of servers has one or a few in use.
                    val batch = ArrayList<TrafficData>()
                    if (profileTrafficStatistics) {
                        idMap.forEach { (id, item) -> if (item.counted) batch.add(TrafficData(id = id, rx = item.rx, tx = item.tx)) }
                    }
                    data.binder.broadcast { b ->
                        val id = data.binder.callbackIdMap[b.asBinder()]
                        if (id == NekoBoxConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND) {
                            b.cbSpeedUpdate(speed)
                            if (batch.isNotEmpty()) b.cbTrafficUpdateList(batch)
                        }
                    }
                }
                speed
            }
            if (speed != null) {
                latestSpeed = speed

                // ServiceNotification
                data.notification?.apply {
                    if (notificationInterval > 0 && listenPostSpeed) {
                        postNotificationSpeedUpdate(speed)
                        if (data.state == BaseService.State.Connected) ConnectWidgets.postSpeed(NekoBox.application, speed)
                    }
                }
            }

            // A listener sets its mark before it wakes the loop, so none is missed between the look and the wait.
            val screenOn = data.notification?.listenPostSpeed != false
            if (trafficIdle(screenOn, proxy.config.selectorGroupId, data.binder.callbackIdMap.values)) awaitListener() else delay(delayMs)
        }
    }
}
