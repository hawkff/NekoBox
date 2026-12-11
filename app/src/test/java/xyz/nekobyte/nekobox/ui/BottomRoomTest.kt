package xyz.nekobyte.nekobox.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** Where the Apply bar's room ends: the docks as they stand with the stats bar shown in full. */
class BottomRoomTest {
    @Test
    fun eachDockComesBackByItsOwnSlide() {
        // The stats bar slid 100 down; the button stopped at its resting place after 40 of them.
        assertEquals(1660f, shownDockTop(2000f, statsTop = 1800f, statsSlide = 100f, orbTop = 1700f, orbSlide = 40f))
        // Not slid: as they stand.
        assertEquals(1660f, shownDockTop(2000f, statsTop = 1700f, statsSlide = 0f, orbTop = 1660f, orbSlide = 0f))
    }

    @Test
    fun docksNotOnShowTakeNoRoom() {
        assertEquals(2000f, shownDockTop(2000f, Float.POSITIVE_INFINITY, 0f, Float.POSITIVE_INFINITY, 0f))
        assertEquals(1700f, shownDockTop(2000f, 1800f, 100f, Float.POSITIVE_INFINITY, 0f))
    }
}
