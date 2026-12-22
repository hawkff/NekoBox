package xyz.nekobyte.nekobox.bg.proto

class TrafficUpdater(
    val items: List<TrafficLooperData>, // contain "bypass"
    // What the core counted for a tag and direction since it was last asked.
    private val query: (tag: String, link: String) -> Long,
) {

    class TrafficLooperData(
        // Don't associate proxyEntity
        var tag: String,
        var tx: Long = 0,
        var rx: Long = 0,
        var txBase: Long = 0,
        var rxBase: Long = 0,
        var txRate: Long = 0,
        var rxRate: Long = 0,
        var lastUpdate: Long = 0,
        var ignore: Boolean = false,
        // How much of THIS session's cumulative delta (rx - rxBase / tx - txBase) has already
        // been added to the persistent lifetime columns. Advancing it on every flush makes
        // lifetime accumulation idempotent across re-entrant persist()/applySelect calls.
        var lifetimeFlushedRx: Long = 0,
        var lifetimeFlushedTx: Long = 0,
        // How often the profile's stored totals had been cleared when rx/tx were last matched to them.
        var resets: Long = 0,
    ) {
        /** Whether this session moved the totals: a list that read the stored ones already shows the rest. */
        val counted get() = rx != rxBase || tx != txBase

        /** The totals start from zero again. What this session added so far stays, for the lifetime totals. */
        fun clear() {
            rxBase -= rx
            txBase -= tx
            rx = 0
            tx = 0
        }
    }

    private fun updateOne(item: TrafficLooperData): TrafficLooperData {
        // last update
        val now = System.currentTimeMillis()
        val interval = now - item.lastUpdate
        item.lastUpdate = now

        // query
        val tx = query(item.tag, "uplink")
        val rx = query(item.tag, "downlink")

        // add diff
        item.rx += rx
        item.tx += tx
        // Two rounds can share a millisecond, and the clock can step back: such a round has traffic but no speed.
        item.rxRate = if (interval > 0) rx * 1000 / interval else 0
        item.txRate = if (interval > 0) tx * 1000 / interval else 0

        // return diff
        return TrafficLooperData(
            tag = item.tag,
            rx = rx,
            tx = tx,
            rxRate = item.rxRate,
            txRate = item.txRate,
        )
    }

    suspend fun updateAll() {
        val updated = mutableMapOf<String, TrafficLooperData>() // diffs
        items.forEach { item ->
            if (item.ignore) return@forEach
            var diff = updated[item.tag]
            // query a tag only once
            if (diff == null) {
                diff = updateOne(item)
                updated[item.tag] = diff
            } else {
                item.rx += diff.rx
                item.tx += diff.tx
                item.rxRate = diff.rxRate
                item.txRate = diff.txRate
            }
        }
//        Logs.d(JavaUtil.gson.toJson(items))
//        Logs.d(JavaUtil.gson.toJson(updated))
    }
}
