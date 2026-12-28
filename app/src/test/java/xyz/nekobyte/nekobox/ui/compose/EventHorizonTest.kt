package xyz.nekobyte.nekobox.ui.compose

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.TimeZone

class EventHorizonTest {
    @Test
    fun halfHoursFollowTheLocalClock() {
        val noon = 12 * 3_600_000L
        assertEquals(24, DayDial.slot(noon, TimeZone.getTimeZone("UTC")))
        assertEquals(35, DayDial.slot(noon, TimeZone.getTimeZone("GMT+05:30")))
        assertEquals(0, DayDial.slot(noon, TimeZone.getTimeZone("GMT+12:00")))
        assertEquals(47, DayDial.slot(noon - 1, TimeZone.getTimeZone("GMT+12:00")))
        val nepal = TimeZone.getTimeZone("GMT+05:45")
        assertEquals(35, DayDial.slot(noon, nepal))
        // 17:30 there.
        assertEquals(noon - 15 * 60_000L, slotStart(35, noon, nepal).time)
    }

    @Test
    fun dayDialEqualityIncludesBothTotalAndMarkedCounts() {
        fun dial(vararg entries: Boolean) = DayDial.of(entries.toList(), { 0L }) { it }
        assertEquals(DayDial.EMPTY, dial())
        assertEquals(dial(true, false), dial(false, true))
        assertEquals(dial(true, false).hashCode(), dial(false, true).hashCode())
        assertNotEquals(dial(true, false), dial(true))
        assertNotEquals(dial(true, false), dial(true, true))
    }

    @Test
    fun draggingThenClearingResumesEachRayFromItsVisibleAlpha() {
        val focus = RayFocus(null)
        focus.select(12, 1f)
        assertEquals(1f, focus.alpha(12, 0.5f), 0.001f)
        assertEquals(0.65f, focus.alpha(13, 0.5f), 0.001f)

        focus.select(13, 0.5f)
        assertEquals(1f, focus.alpha(12, 0f), 0.001f)
        assertEquals(0.65f, focus.alpha(13, 0f), 0.001f)
        assertEquals(0.3f, focus.alpha(12, 1f), 0.001f)
        assertEquals(1f, focus.alpha(13, 1f), 0.001f)

        focus.select(null, 0.5f)
        assertEquals(0.65f, focus.alpha(12, 0f), 0.001f)
        assertEquals(0.825f, focus.alpha(13, 0f), 0.001f)
        for (i in 0 until DayDial.SLOTS) assertEquals(1f, focus.alpha(i, 1f), 0.001f)
    }

    @Test
    fun aTouchPicksTheHalfHourUnderIt() {
        assertEquals(0, slotAt(Offset(101f, 5f), 100f))
        assertEquals(47, slotAt(Offset(99f, 5f), 100f))
        assertEquals(12, slotAt(Offset(195f, 101f), 100f))
        assertEquals(24, slotAt(Offset(99f, 195f), 100f))
        assertEquals(36, slotAt(Offset(5f, 99f), 100f))
        assertNull(slotAt(Offset(110f, 110f), 100f))
    }
}
