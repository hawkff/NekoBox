package xyz.nekobyte.nekobox.ui.dns

import org.junit.Assert.assertEquals
import org.junit.Test
import xyz.nekobyte.nekobox.dns.DnsHistory
import xyz.nekobyte.nekobox.dns.DnsHistoryCounts
import xyz.nekobyte.nekobox.dns.DnsHistoryEntry
import xyz.nekobyte.nekobox.ui.compose.DayDial

class HistoryResultsTest {
    @Test
    fun groupsAndFiltersUseOnlyMatchingSavedEntries() {
        val block = DnsHistoryEntry(1, "example.org", "A", 10001, true, "list", "ad.example", "one.app, two.app", "*.example")
        val failed = block.copy(blocked = false, source = "resolver_error", alias = "", rule = "")
        val unknown = block.copy(domain = "sub.example.org", uid = -1, packages = "")
        val reused = block.copy(packages = "new.app")
        val state = DnsHistory.Snapshot(DnsHistoryCounts(100, 50), 24, listOf(failed, block, unknown, reused), mapOf("list" to "Tracking"))
        fun results(view: HistoryView, filter: HistoryFilter = HistoryFilter.ALL, group: HistoryGroup? = null, query: String = "") = HistoryResults(state, query, filter, view, group)

        val apps = results(HistoryView.APPS)
        assertEquals(listOf(2, 1, 1), apps.groups.map { it.value })
        assertEquals(listOf(failed), results(HistoryView.APPS, HistoryFilter.ERRORS, apps.groups.first().key).rows)
        val domains = results(HistoryView.DOMAINS, HistoryFilter.BLOCKED, query = "tracking")
        assertEquals(listOf(2, 1), domains.groups.map { it.value })
        val exact = results(HistoryView.DOMAINS, group = domains.groups.first().key)
        assertEquals(3L, exact.total)
        assertEquals(2L, exact.blocked)
        assertEquals(1L, exact.failures)
        for (term in listOf("AD.example", "*.example", " Tracking ")) {
            assertEquals(listOf(block, unknown, reused), results(HistoryView.QUERIES, query = term).rows)
        }
    }

    @Test
    fun aHalfHourNarrowsTheRowsButNotTheDial() {
        val hour = 3_600_000L
        val early = DnsHistoryEntry(0, "early.example", "A", -1, true, "list", "", "")
        val late = early.copy(time = hour, blocked = false)
        val failed = early.copy(time = hour + 1, blocked = false, source = "resolver_error")
        val state = DnsHistory.Snapshot(DnsHistoryCounts(3, 1), 24, listOf(failed, late, early), emptyMap())
        val slot = DayDial.slot(hour)
        val all = HistoryResults(state, "", HistoryFilter.ALL, HistoryView.QUERIES, null, slot)
        assertEquals(listOf(failed, late), all.rows)
        assertEquals(0L, all.blocked)
        assertEquals(3, all.dial.all.sum())
        assertEquals(1, all.dial.marked[DayDial.slot(0)])
        val errors = HistoryResults(state, "", HistoryFilter.ERRORS, HistoryView.QUERIES, null)
        assertEquals(listOf(2, 1), listOf(errors.dial.all[slot], errors.dial.marked[slot]))
    }
}
