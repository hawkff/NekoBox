package xyz.nekobyte.nekobox.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.nekobyte.nekobox.firewall.FirewallEvent

class FirewallHistoryResultsTest {
    @Test
    fun groupsAndSearchUseOnlyMatchingSavedEntries() {
        val app = FirewallEvent(3, 10001, "one.app, two.app", "192.0.2.1", "tracker.example", 443, "tcp", "app", 3)
        val wifi = app.copy(time = 2, domain = "", ip = "2001:db8::1", port = 53, network = "udp", reason = "wifi", rowId = 2)
        val unknown = app.copy(time = 1, uid = -1, packages = "", reason = "unknown", rowId = 1)
        val entries = listOf(app, wifi, unknown)
        val labels = mapOf("app" to "Blocked app", "wifi" to "Blocked on Wi-Fi", "unknown" to "Unknown source")
        fun results(view: FirewallHistoryView, query: String = "", group: FirewallHistoryGroup? = null) = FirewallHistoryResults(entries, query, view, group, labels)

        val apps = results(FirewallHistoryView.APPS)
        assertEquals(listOf(FirewallHistoryGroup(FirewallHistoryView.APPS, "one.app, two.app", 10001) to 2, FirewallHistoryGroup(FirewallHistoryView.APPS, "", -1) to 1), apps.groups.map { it.key to it.value })
        assertEquals(listOf(2, 1), results(FirewallHistoryView.DOMAINS).groups.map { it.value })
        assertEquals(listOf(2, 1), results(FirewallHistoryView.ADDRESSES).groups.map { it.value })
        assertEquals(3, results(FirewallHistoryView.REASONS).groups.size)
        assertEquals(emptyList<Any>(), results(FirewallHistoryView.CONNECTIONS).groups)

        val address = FirewallHistoryGroup(FirewallHistoryView.ADDRESSES, "192.0.2.1")
        assertEquals(listOf(app, unknown), results(FirewallHistoryView.ADDRESSES, group = address).rows)
        assertEquals(listOf(app), results(FirewallHistoryView.ADDRESSES, " blocked APP ", address).rows)
        for (term in listOf("wi-fi", "WIFI", "53", "2001:DB8", "two.app")) {
            assertTrue(term, wifi in results(FirewallHistoryView.CONNECTIONS, term).rows)
        }
        assertEquals(listOf(app, wifi), results(FirewallHistoryView.CONNECTIONS, "10001").rows)
        assertEquals(emptyList<FirewallEvent>(), results(FirewallHistoryView.CONNECTIONS, "-1").rows)
    }
}
