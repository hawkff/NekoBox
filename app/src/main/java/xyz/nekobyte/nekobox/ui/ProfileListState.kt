package xyz.nekobyte.nekobox.ui

internal data class ProfileRowStamp(
    val content: Int,
    val reserveMiddleRow: Boolean,
    val doubleColumn: Boolean,
    // In two columns a card without a country keeps the row its neighbor's country takes.
    val reserveCountryRow: Boolean = false,
)

/** A run begins after a header or when the cards return from a nested country to Countries. */
internal fun runStarts(ids: List<Long>, sections: Map<Long, String> = emptyMap()): IntArray {
    val starts = IntArray(ids.size)
    var start = 0
    for (index in ids.indices) {
        if (ids[index] < 0) {
            start = index + 1
            starts[index] = index
        } else {
            if (index > 0 && sections[ids[index - 1]] != sections[ids[index]]) start = index
            starts[index] = start
        }
    }
    return starts
}

/** The positions of the grid row holding [position]. A header spans a row of its own, and the cards after it start a new one. */
internal fun profileRowRange(ids: List<Long>, position: Int, spanCount: Int, starts: IntArray = runStarts(ids)): IntRange {
    if (position !in ids.indices || spanCount <= 0) return IntRange.EMPTY
    if (ids[position] < 0) return position..position
    val start = position - (position - starts[position]) % spanCount
    var end = start
    while (end + 1 < minOf(ids.size, start + spanCount) && starts[end + 1] == starts[position]) end++
    return start..end
}

internal fun buildProfileRowStamps(
    ids: List<Long>,
    baseStamps: Map<Long, Int>,
    spanCount: Int,
    positions: Iterable<Int> = ids.indices,
    sections: Map<Long, String> = emptyMap(),
    hasCountryRow: (Long) -> Boolean = { false },
    hasMiddleRow: (Long) -> Boolean,
): Map<Long, ProfileRowStamp> {
    val doubleColumn = spanCount > 1
    val starts = if (doubleColumn) runStarts(ids, sections) else IntArray(0)
    return positions.associate { position ->
        val id = ids[position]
        val ownHasMiddleRow = hasMiddleRow(id)
        val row = if (doubleColumn) profileRowRange(ids, position, spanCount, starts) else IntRange.EMPTY
        val rowHasMiddleRow = if (doubleColumn) row.any { hasMiddleRow(ids[it]) } else ownHasMiddleRow
        id to ProfileRowStamp(
            content = baseStamps.getValue(id),
            reserveMiddleRow = !ownHasMiddleRow && rowHasMiddleRow,
            doubleColumn = doubleColumn,
            reserveCountryRow = doubleColumn && !hasCountryRow(id) && row.any { hasCountryRow(ids[it]) },
        )
    }
}

/**
 * What a list's Recent shows: the [selected] profile first while it is in the list, then the latest [picks], at most
 * [count], only profiles still in the [list]. None in a list of [count] profiles or fewer, which shows them all anyway.
 */
internal fun recentRows(picks: List<Long>, selected: Long, list: Collection<Long>, count: Int): List<Long> {
    if (list.size <= count) return emptyList()
    val members = list as? Set<Long> ?: list.toHashSet()
    return (listOf(selected) + picks).filter(members::contains).distinct().take(count)
}

/**
 * [rows] once new traffic reached the [profiles]: their rows, Recent's copies too, as [remake] gives them, each in its
 * place. Null when one gains or loses a line, which the card beside it follows: the list is put together again then.
 */
internal fun patchedRows(rows: List<PageRow>, profiles: Set<Long>, remake: (ProfileRow) -> ProfileRow): List<PageRow>? {
    return rows.map { row ->
        if (row !is ProfileRow || row.id !in profiles) return@map row
        val fresh = remake(row)
        if ((fresh.middle == Slot.SHOWN) != (row.middle == Slot.SHOWN) || fresh.country.isEmpty() != row.country.isEmpty()) return null
        fresh.copy(middle = row.middle, countrySlot = row.countrySlot, draggable = row.draggable, sectionKey = row.sectionKey)
    }
}
