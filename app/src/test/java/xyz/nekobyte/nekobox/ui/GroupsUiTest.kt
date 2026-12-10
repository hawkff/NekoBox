package xyz.nekobyte.nekobox.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.nekobyte.nekobox.database.ProxyGroup

/**
 * The Groups screen's rows change by group id, a read begun before a change does not replace it, and only groups that
 * may be removed stay selected.
 */
class GroupsUiTest {
    private fun row(id: Long, order: Long = id, updating: Boolean = false, ungrouped: Boolean = false) = GroupRow(ProxyGroup(id = id, userOrder = order, ungrouped = ungrouped, name = "Group $id"), 0L, updating, null)

    private fun shown(vararg ids: Long) = GroupsUi(ids.map { row(it) }, loaded = true)

    private fun GroupsUi.ids() = rows.map { it.group.id }

    private fun GroupsUi.orders() = rows.map { it.group.userOrder }

    // A group event comes while a read runs: the read, begun before, is dropped, and the next one is taken.
    @Test
    fun aReadBegunBeforeAChangeIsReadAgain() {
        val before = shown(1, 2)
        val at = before.generation
        val removed = before.removed(setOf(2L))
        assertNull(removed.read(shown(1, 2), at))
        assertEquals(listOf(1L), removed.read(shown(1), removed.generation)!!.ids())
    }

    // A read keeps what is open and what is selected, but not a selected group the read no longer brings.
    @Test
    fun aReadKeepsTheOpenRowAndTheSelectionOfGroupsStillShown() {
        val ui = shown(1, 2, 3).toggled(2).select(1).select(3)
        val read = ui.read(shown(1, 2), ui.generation)!!
        assertEquals(2L, read.open)
        assertEquals(setOf(1L), read.selected)
    }

    // The default group and one being updated cannot be selected; an update that starts drops its group.
    @Test
    fun onlyGroupsThatMayBeRemovedAreSelected() {
        val ui = GroupsUi(listOf(row(1, ungrouped = true), row(2), row(3, updating = true)), loaded = true)
        assertEquals(emptySet<Long>(), ui.select(1).select(3).selected)
        val selected = ui.select(2)
        assertEquals(setOf(2L), selected.selected)
        assertEquals(emptySet<Long>(), selected.updated(row(2, updating = true))!!.selected)
        // Again on a selected one drops it.
        assertEquals(emptySet<Long>(), selected.select(2).selected)
    }

    // A move takes the target's place by id; the places keep their order numbers, distinct ones made of equal ones.
    @Test
    fun aMoveTakesThePlaceOfTheTargetByIdAndKeepsThePlacesOrders() {
        val ui = GroupsUi(listOf(row(1, order = 10), row(2, order = 20), row(3, order = 30)), loaded = true)
        val moved = ui.moved(1, 3)!!
        assertEquals(listOf(2L, 3L, 1L), moved.ids())
        assertEquals(listOf(10L, 20L, 30L), moved.orders())
        assertTrue(moved.generation > ui.generation)
        val equal = GroupsUi(listOf(row(1, order = 5), row(2, order = 5), row(3, order = 5)), loaded = true).moved(3, 1)!!
        assertEquals(listOf(3L, 1L, 2L), equal.ids())
        assertEquals(listOf(5L, 6L, 7L), equal.orders())
    }

    // [A1, B2]; A dragged below B; a group event brings A as stored; A dragged back and dropped. The order numbers moved
    // here win over the event, so what is written leaves the stored order as the screen shows it.
    @Test
    fun movedOrdersWinOverAGroupEventUntilStored() {
        val down = shown(1, 2).moved(1, 2)!!
        val event = down.updated(row(1))!!
        assertEquals(listOf(2L, 1L), event.ids())
        assertEquals(listOf(1L, 2L), event.orders())
        val back = event.moved(1, 2)!!
        assertEquals(listOf(1L, 2L), back.ids())
        val stored = mapOf(1L to 1L, 2L to 2L) + back.unstored
        assertEquals(back.ids(), stored.entries.sortedBy { it.value }.map { it.key })
        assertEquals(2, stored.values.toSet().size)
        // A group added again while its move waits shows the moved order number too.
        assertEquals(2L, down.removed(setOf(1L)).added(row(1)).rows.single { it.group.id == 1L }.group.userOrder)
    }

    // A read begun after the last move, before the drop, returns before the order is stored: the screen keeps the moved
    // order. Once stored, a read begun before is read again, and one begun after shows.
    @Test
    fun aReadDoesNotRollBackADropBeforeItsWriteIsStored() {
        val moved = shown(1, 2).moved(1, 2)!!
        val at = moved.generation
        assertEquals(listOf(2L, 1L), moved.read(shown(1, 2), at)!!.ids())
        val stored = moved.stored(moved.unstored)
        assertTrue(stored.unstored.isEmpty())
        assertNull(stored.read(shown(1, 2), at))
        val after = GroupsUi(listOf(row(2, order = 1), row(1, order = 2)), loaded = true)
        assertEquals(listOf(2L, 1L), stored.read(after, stored.generation)!!.ids())
        // A write stored after a newer move keeps the newer order number waiting.
        val again = moved.moved(1, 2)!!
        assertEquals(mapOf(1L to 1L, 2L to 2L), again.stored(moved.unstored).unstored)
    }

    // The default group, one being updated, an unknown target or the same place: no move.
    @Test
    fun aGroupThatMayNotMoveStays() {
        val ui = GroupsUi(listOf(row(1, ungrouped = true), row(2), row(3, updating = true)), loaded = true)
        assertNull(ui.moved(1, 2))
        assertNull(ui.moved(3, 2))
        assertNull(ui.moved(2, 9))
        assertNull(ui.moved(2, 2))
    }

    // A group changed elsewhere replaces its row by id; one not shown is read again; one added twice shows once.
    @Test
    fun changesFromElsewhereGoByGroupId() {
        val ui = shown(1, 2)
        val renamed = GroupRow(ProxyGroup(id = 2, userOrder = 2, name = "Renamed"), 4L, false, null)
        assertEquals("Renamed", ui.updated(renamed)!!.rows[1].group.name)
        assertNull(ui.updated(row(9)))
        assertEquals(listOf(1L, 2L), ui.added(row(2)).ids())
        assertEquals(listOf(1L, 2L, 3L), ui.added(row(3)).ids())
    }

    // An update's progress shows on its row without counting as a change, so a read under way still lands.
    @Test
    fun progressIsNoChangeOfTheStoredGroups() {
        val ui = shown(1, 2)
        val progressed = ui.progressed(2, 0.5f)
        assertEquals(0.5f, progressed.rows[1].progress)
        assertEquals(ui.generation, progressed.generation)
    }
}
