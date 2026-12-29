package xyz.nekobyte.nekobox.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileListStateTest {

    @Test
    fun recent_putsTheSelectedFirst_keepsThreeOfTheList_andNoneInAShortList() {
        val list = (1L..10L).toList()
        assertEquals(listOf(7L, 3L, 9L), recentRows(listOf(3L, 9L, 4L), 7L, list, 3))
        // The selected one among the picks moves first, once.
        assertEquals(listOf(9L, 3L, 4L), recentRows(listOf(3L, 9L, 4L), 9L, list, 3))
        // A profile gone from the list, and a selection in another list, drop out.
        assertEquals(listOf(3L, 4L), recentRows(listOf(42L, 3L, 4L), 99L, list, 3))
        // A list of three or fewer already shows them all.
        assertTrue(recentRows(listOf(1L), 1L, listOf(1L, 2L, 3L), 3).isEmpty())
    }

    @Test
    fun traffic_changesItsRowAndTheRecentCopy_inTheirPlaces() {
        val header = HeaderRow(-100L, "s", "Section", 2, folded = false)
        val recent = row(1L + RECENT_ROW, "1 kB").copy(sectionKey = "recent")
        val own = row(1L, "1 kB").copy(draggable = true, sectionKey = "s", countrySlot = Slot.RESERVED)
        val other = row(2L, "7 kB")
        // As ProfilePage makes a row: without its place in the list.
        val patched = patchedRows(listOf(recent, header, own, other), setOf(1L)) { row(it.key, "2 kB") }!!
        assertEquals(listOf(recent.copy(traffic = "2 kB"), header, own.copy(traffic = "2 kB"), other), patched)
        assertSame(other, patched[3])
    }

    @Test
    fun traffic_onARowKeptEmptyBesideItsNeighbor_keepsItsRoom() {
        val kept = row(1L, "").copy(middle = Slot.RESERVED)
        assertEquals(listOf(kept.copy(status = "2 kB")), patchedRows(listOf(kept), setOf(1L)) { row(it.key, "").copy(status = "2 kB") })
    }

    @Test
    fun traffic_thatBringsOrTakesALine_putsTheListTogetherAgain() {
        for (slot in listOf(Slot.GONE, Slot.RESERVED)) {
            assertNull(patchedRows(listOf(row(1L, "").copy(middle = slot)), setOf(1L)) { row(it.key, "2 kB") })
        }
        // Cleared traffic takes the line away again.
        assertNull(patchedRows(listOf(row(1L, "2 kB")), setOf(1L)) { row(it.key, "") })
        // A country read since the list was made.
        assertNull(patchedRows(listOf(row(1L, "1 kB")), setOf(1L)) { row(it.key, "2 kB").copy(country = "Japan") })
    }

    @Test
    fun doubleColumn_middleRowReservesEmptyPeer() {
        val stamps = stamps(
            ids = listOf(1L, 2L),
            middleRows = mapOf(1L to false, 2L to true),
            spanCount = 2,
        )

        assertTrue(stamps.getValue(1L).reserveMiddleRow)
        assertFalse(stamps.getValue(2L).reserveMiddleRow)
        assertTrue(stamps.values.all(ProfileRowStamp::doubleColumn))
    }

    @Test
    fun partnerMiddleRowChange_changesEmptyPeerStamp() {
        val ids = listOf(1L, 2L)
        val before = stamps(ids, mapOf(1L to false, 2L to false), 2)
        val after = stamps(ids, mapOf(1L to false, 2L to true), 2)

        assertNotEquals(before.getValue(1L), after.getValue(1L))
        assertEquals(before.getValue(2L), after.getValue(2L))
    }

    @Test
    fun insertion_recomputesLaterRowPairing() {
        val before = stamps(
            ids = listOf(1L, 2L, 3L),
            middleRows = mapOf(1L to false, 2L to true, 3L to false),
            spanCount = 2,
        )
        val after = stamps(
            ids = listOf(4L, 1L, 2L, 3L),
            middleRows = mapOf(1L to false, 2L to true, 3L to false, 4L to false),
            spanCount = 2,
        )

        assertNotEquals(before.getValue(1L), after.getValue(1L))
        assertNotEquals(before.getValue(3L), after.getValue(3L))
    }

    @Test
    fun singleColumn_ignoresOtherRows() {
        val stamps = stamps(
            ids = listOf(1L, 2L),
            middleRows = mapOf(1L to false, 2L to true),
            spanCount = 1,
        )

        assertFalse(stamps.getValue(1L).reserveMiddleRow)
        assertFalse(stamps.getValue(2L).reserveMiddleRow)
        assertTrue(stamps.values.none(ProfileRowStamp::doubleColumn))
    }

    @Test
    fun rowRange_handlesPartialAndInvalidRows() {
        val ids = listOf(1L, 2L, 3L)
        assertEquals(2..2, profileRowRange(ids, position = 2, spanCount = 2))
        assertTrue(profileRowRange(ids, position = -1, spanCount = 2).isEmpty())
        assertTrue(profileRowRange(ids, position = 3, spanCount = 2).isEmpty())
    }

    @Test
    fun rowRange_startsANewRowAfterEachSectionHeader() {
        // A header, three cards, a header, one card: the third card has no partner and the headers stand alone.
        val ids = listOf(-100L, 1L, 2L, 3L, -101L, 4L)
        assertEquals(0..0, profileRowRange(ids, position = 0, spanCount = 2))
        assertEquals(1..2, profileRowRange(ids, position = 2, spanCount = 2))
        assertEquals(3..3, profileRowRange(ids, position = 3, spanCount = 2))
        assertEquals(5..5, profileRowRange(ids, position = 5, spanCount = 2))
        val stamps = stamps(ids, mapOf(1L to false, 2L to true, 3L to false, 4L to true), 2)
        assertTrue(stamps.getValue(1L).reserveMiddleRow)
        assertFalse(stamps.getValue(3L).reserveMiddleRow)
    }

    @Test
    fun anOddLastExitDoesNotShareItsGridRowWithTheNextCountry() {
        val ids = listOf(-100L, -101L, 1L, 2L, 3L, 4L, 5L)
        val sections = mapOf(1L to "de", 2L to "de", 3L to "de", 4L to "", 5L to "")
        val starts = runStarts(ids, sections)
        assertEquals(2..3, profileRowRange(ids, 3, 2, starts))
        assertEquals(4..4, profileRowRange(ids, 4, 2, starts))
        assertEquals(5..6, profileRowRange(ids, 5, 2, starts))
    }

    @Test
    fun countryRow_isKeptOnlyBesideACardThatShowsOne() {
        // 1 and 2 share a row where only 2 has a country; 3 and 4 share one where neither has.
        val countries = setOf(2L)
        val stamps = buildProfileRowStamps(listOf(1L, 2L, 3L, 4L), mapOf(1L to 1, 2L to 2, 3L to 3, 4L to 4), 2, hasCountryRow = { it in countries }) { false }
        assertTrue(stamps.getValue(1L).reserveCountryRow)
        assertFalse(stamps.getValue(2L).reserveCountryRow)
        assertFalse(stamps.getValue(3L).reserveCountryRow)
        assertFalse(stamps.getValue(4L).reserveCountryRow)
        // One column never keeps an empty row.
        assertFalse(buildProfileRowStamps(listOf(1L, 2L), mapOf(1L to 1, 2L to 2), 1, hasCountryRow = { it == 2L }) { false }.getValue(1L).reserveCountryRow)
    }

    @Test
    fun partialStampUpdate_onlyVisitsAffectedRowAndKeepsPairing() {
        val ids = (1L..10_000L).toList()
        val visited = mutableSetOf<Long>()
        val partial = buildProfileRowStamps(
            ids,
            mapOf(3L to 3, 4L to 4),
            spanCount = 2,
            positions = profileRowRange(ids, 3, 2),
        ) { id ->
            visited += id
            id == 4L
        }

        assertEquals(setOf(3L, 4L), partial.keys)
        assertEquals(setOf(3L, 4L), visited)
        assertTrue(partial.getValue(3L).reserveMiddleRow)
        assertFalse(partial.getValue(4L).reserveMiddleRow)
        assertTrue(buildProfileRowStamps(ids, emptyMap(), 2, emptyList()) { error("No rows should be visited") }.isEmpty())
    }

    // A row whose second line holds its traffic alone.
    private fun row(key: Long, traffic: String) = ProfileRow(
        key = key,
        id = profileOf(key),
        name = "Server",
        spokenName = "Server",
        favorite = false,
        type = "SOCKS5",
        details = "",
        middle = if (traffic.isEmpty()) Slot.GONE else Slot.SHOWN,
        country = "",
        countrySlot = Slot.GONE,
        traffic = traffic,
        lifetime = null,
        status = "",
        tone = StatusTone.NOTE,
        statusOpens = false,
        canShare = true,
        canEdit = true,
        selected = false,
        running = false,
        connecting = false,
        line = false,
        recent = key >= RECENT_ROW,
        draggable = false,
        sectionKey = null,
    )

    private fun stamps(ids: List<Long>, middleRows: Map<Long, Boolean>, spanCount: Int) = buildProfileRowStamps(
        ids = ids,
        baseStamps = ids.associateWith { it.hashCode() },
        spanCount = spanCount,
        hasMiddleRow = { middleRows[it] == true },
    )
}
