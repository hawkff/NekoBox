package xyz.nekobyte.nekobox.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.nekobyte.nekobox.R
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

    // A tap on a row of the set that showed when it was drawn: another set shown since refuses it, and a read-only row
    // never opens the editor without a rule.
    @Test
    fun aTapOpensOnlyInTheSetItWasShownIn() {
        val stored = RuleEntity(id = 0L, name = "Theirs")
        // Drawn on a subscription's tab, not in use; My rules show by the time the tap comes.
        assertFalse(mine(1).opens(stored, listed = 7L, used = 0L))
        assertTrue(RoutingUi(listed = 7L, used = 0L, rows = listOf(RuleRow(stored, "", "", "", 0)), loaded = true).opens(stored, listed = 7L, used = 0L))
        // The set in use changed meanwhile.
        assertFalse(RoutingUi(listed = 7L, used = 7L).opens(stored, listed = 7L, used = 0L))
        // A rule of the table in use always has an id; one without would start a new rule.
        assertFalse(RoutingUi(listed = 7L, used = 7L).opens(stored, listed = 7L, used = 7L))
        assertTrue(mine(1).opens(mine(1).rows[0].rule, listed = 0L, used = 0L))
    }

    // Distinct order numbers stay with their places; equal ones (from an imported profile) are made distinct, so the move
    // has something to write and the stored order follows it.
    @Test
    fun aMoveBetweenRulesOfEqualOrderGivesThemDistinctOrders() {
        fun ordered(vararg orders: Long) = mine().changed(orders.mapIndexed { i, order -> RuleRow(RuleEntity(id = i + 1L, name = "Rule ${i + 1}", userOrder = order), "", "", "", 0) })
        fun RoutingUi.orders() = rows.associate { it.rule.id to it.rule.userOrder }

        assertEquals(mapOf(1L to 20L, 2L to 10L, 3L to 30L), ordered(10, 20, 30).moved(2, 1)!!.orders())

        val equal = ordered(5, 5, 5).moved(2, 1)!!
        assertEquals(listOf(2L, 1L, 3L), equal.ids())
        assertEquals(listOf(5L, 6L, 7L), equal.rows.map { it.rule.userOrder })
        // Sorted by the stored order, as a read gives them, the rules come back in the moved order.
        assertEquals(equal.ids(), equal.rows.sortedBy { it.rule.userOrder }.map { it.rule.id })
        assertNull(equal.moved(2, 2))
        assertNull(RoutingUi(listed = 7L, used = 7L, rows = equal.rows, loaded = true).moved(2, 1))
    }

    // Under the rules: a line when there are none, another when all are off (the defaults start off), none while one is on.
    @Test
    fun theLineUnderTheRulesTellsNoneFromNoneOn() {
        assertNull(RoutingUi().emptyNote)
        assertEquals(R.string.route_empty, mine().emptyNote)
        assertEquals(R.string.route_none_enabled, mine().changed(listOf(row(1, enabled = false), row(2, enabled = false))).emptyNote)
        assertNull(mine().changed(listOf(row(1, enabled = false), row(2))).emptyNote)
    }
}
