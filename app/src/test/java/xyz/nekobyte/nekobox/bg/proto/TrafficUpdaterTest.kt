package xyz.nekobyte.nekobox.bg.proto

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class TrafficUpdaterTest {
    @Test
    fun roundsInOneMillisecondAddOnlyWhatTheCoreCounted() {
        val first = TrafficUpdater.TrafficLooperData("proxy", tx = 1_000, rx = 5_000)
        val sameTag = TrafficUpdater.TrafficLooperData("proxy")
        // The last round came from a clock that has stepped back since.
        for (item in listOf(first, sameTag)) item.lastUpdate = Long.MAX_VALUE / 2
        val updater = TrafficUpdater(listOf(first, sameTag)) { _, link -> if (link == "uplink") 10 else 20 }
        runBlocking { repeat(2) { updater.updateAll() } }
        assertEquals(listOf(1_020L, 5_040L), listOf(first.tx, first.rx))
        assertEquals(listOf(20L, 40L), listOf(sameTag.tx, sameTag.rx))
    }
}
