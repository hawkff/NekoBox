package xyz.nekobyte.nekobox.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.nekobyte.nekobox.database.RuleEntity

/** The Routing screen's rows change by rule id, and a read of the table begun before a change does not replace it. */
class RoutingUiTest {
    private fun row(id: Long, enabled: Boolean = true) = RuleRow(RuleEntity(id = id, name = "Rule $id", enabled = enabled), "Rule $id", "", "", 0)

    private fun mine(vararg ids: Long) = RoutingUi(listed = 0L, used = 0L, rows = ids.map { row(it) }, loaded = true)

    private fun RoutingUi.ids() = rows.map { it.rule.id }

    // The read finds the rule just added, and its callback comes after: one row.
    @Test
    fun aRuleAReadAlreadyBroughtIsNotAddedTwice() {
        val shown = mine(1, 2)
        val at = shown.generation
        val read = shown.read(mine(1, 2, 3), at)!!
        assertEquals(listOf(1L, 2L, 3L), read.added(row(3)).ids())
    }

    // The callback comes while the read runs: the read, begun before, is dropped, and the next one shows the rule once.
    @Test
    fun aReadBegunBeforeARuleWasAddedIsReadAgain() {
        val shown = mine(1, 2)
        val at = shown.generation
        val added = shown.added(row(3))
        assertEquals(listOf(1L, 2L, 3L), added.ids())
        assertNull(added.read(mine(1, 2), at))
        assertNull(added.read(mine(1, 2, 3), at))
        assertEquals(listOf(1L, 2L, 3L), added.read(mine(1, 2, 3), added.generation)!!.ids())
    }

    // Changes from the table while another set shows still count: a read of My rules begun before is read again.
    @Test
    fun theTablesChangesCountWhileAnotherSetShows() {
        val theirs = RoutingUi(listed = 7L, used = 0L, rows = listOf(row(100)), loaded = true)
        val at = theirs.generation
        val changed = theirs.added(row(3)).updated(row(1, enabled = false)).removed(2)
        assertEquals(listOf(100L), changed.ids())
        assertNull(changed.read(mine(1, 2), at))
    }

    // An earlier row is removed before the list is drawn again: the switch the person tapped changes its own rule.
    @Test
    fun aSwitchChangesTheRuleItShowedAfterAnEarlierRowWentAway() {
        val shown = mine(1, 2, 3)
        val tapped = shown.rows[2].rule.id
        val after = shown.removed(1).enabled(tapped, false)!!
        assertEquals(listOf(2L, 3L), after.ids())
        assertTrue(after.rows.single { it.rule.id == 2L }.rule.enabled)
        assertFalse(after.rows.single { it.rule.id == 3L }.rule.enabled)
        // The removed one, and any rule of a set that can't change, are refused.
        assertNull(after.enabled(1, false))
        assertNull(RoutingUi(listed = 7L, used = 7L, rows = listOf(row(3)), loaded = true).enabled(3, false))
        assertNull(after.enabled(3, false))
    }

    // The read shows the rule just added, the person turns it off, and the add's callback, made with the rule as it was
    // inserted, comes after: the row stays off and in its place.
    @Test
    fun aLateAddKeepsTheNewerRow() {
        val shown = mine(1, 2).read(mine(1, 2, 3), 0)!!
        val off = shown.enabled(3, false)!!
        val inserted = RuleRow(RuleEntity(id = 3, name = "Rule 3", enabled = true, userOrder = 99), "Rule 3", "", "", 0)
        val after = off.added(inserted)
        assertEquals(listOf(1L, 2L, 3L), after.ids())
        assertFalse(after.rows.last().rule.enabled)
        assertEquals(0L, after.rows.last().rule.userOrder)
    }
}
