package xyz.nekobyte.nekobox.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import xyz.nekobyte.nekobox.GroupLayout
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.getColorAttr
import xyz.nekobyte.nekobox.ui.compose.FOLD_FADE_IN
import xyz.nekobyte.nekobox.ui.compose.FOLD_FADE_OUT
import xyz.nekobyte.nekobox.ui.compose.FoldChevron
import xyz.nekobyte.nekobox.ui.compose.HighlightCard
import xyz.nekobyte.nekobox.ui.compose.foldMotion
import xyz.nekobyte.nekobox.ui.compose.lifted
import xyz.nekobyte.nekobox.ui.compose.rememberGridReorder
import java.util.concurrent.atomic.AtomicBoolean

/** What a profile's row asks its screen to do, by profile id: a row's place can hold another by then. */
sealed interface ProfileEvent {
    data class Tap(val id: Long) : ProfileEvent

    /** The failed test result was tapped: its whole error. */
    data class Status(val id: Long) : ProfileEvent
    data class Action(val id: Long, val action: RowAction) : ProfileEvent
}

/** What a row's buttons, ⋮ and Share menus offer. */
enum class RowAction { Connect, Favorite, Edit, UseAsExit, SpeedTest, CheckServices, Share, Delete, StandardQr, UniversalQr, StandardCopy, UniversalCopy, ConfigCopy, ConfigFile }

/**
 * A row's menus as they open: ⋮ ([more], with the entries [disabled] greyed) and Share, whose entries stand under the
 * titles of [share], or at its top without one. [RowAction.Share] in [more] opens the Share menu.
 */
class RowMenu(val more: List<Pair<RowAction?, String>>, val disabled: Set<RowAction>, val share: List<Pair<String?, List<Pair<RowAction, String>>>>)

/**
 * One tab's profiles in [layout]: a grid of one or two columns where section headers and Mullvad's lines span the row.
 * A held card moves within its section; screen readers move it with actions. [menuOf] makes a row's menus as they open.
 */
@Composable
internal fun ProfileList(
    page: ProfilePage,
    padding: PaddingValues,
    grid: LazyGridState,
    proxies: Boolean,
    select: Boolean,
    menuOf: (Long) -> RowMenu?,
    onEvent: (ProfileEvent) -> Unit,
) {
    val rows = page.rows
    val layout = page.layout
    val twoColumns = layout == GroupLayout.TWO_COLUMNS
    val reorder = rememberGridReorder(grid, CARD) { key, to -> page.move(key, to) }
    val event by rememberUpdatedState(onEvent)
    LaunchedEffect(page.scrollRequest) {
        val request = page.scrollRequest ?: return@LaunchedEffect
        if (request.animate) grid.animateScrollToItem(request.index) else grid.scrollToItem(request.index)
    }
    // The first rows are there at once; those that come later fade in.
    var filled by remember(page) { mutableStateOf(false) }
    LaunchedEffect(page, page.loaded) {
        if (!page.loaded) return@LaunchedEffect
        withFrameNanos {}
        filled = true
    }
    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            GridCells.Fixed(if (twoColumns) 2 else 1),
            Modifier.fillMaxSize().testTag(PROFILE_LIST),
            grid,
            PaddingValues(start = 6.dp, top = padding.calculateTopPadding() + 2.dp, end = 6.dp, bottom = padding.calculateBottomPadding() + 6.dp),
        ) {
            itemsIndexed(
                rows,
                key = { _, row -> row.key },
                span = { index, row ->
                    // An odd last exit must not share a row with a different country.
                    val next = rows.getOrNull(index + 1)
                    val unpaired = twoColumns && maxCurrentLineSpan == maxLineSpan && row is ProfileRow && next is ProfileRow && row.sectionKey != next.sectionKey
                    GridItemSpan(if (row is HeaderRow || (row as ProfileRow).line || unpaired) maxLineSpan else 1)
                },
                contentType = { _, row -> if (row is HeaderRow) HEADER else CARD },
            ) { index, row ->
                val arrival = remember { FOLD_FADE_IN.takeIf { filled } }
                val glide = Modifier.animateItem(arrival, ROW_MOVE, FOLD_FADE_OUT)
                when (row) {
                    is HeaderRow -> SectionHeader(row, proxies, glide) { page.toggleSection(row) }

                    is ProfileRow -> {
                        val moves = if (row.draggable) moveActions(row, rows.getOrNull(index - 1), rows.getOrNull(index + 1), page) else emptyList()
                        val place = if (reorder.dragged == row.key) {
                            Modifier.lifted(reorder)
                        } else {
                            glide
                        }
                        val hold = if (row.draggable) {
                            Modifier.pointerInput(row.key) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = {
                                        page.beginDrag()
                                        reorder.start(row.key)
                                    },
                                    onDragEnd = {
                                        reorder.stop()
                                        page.commitMove()
                                    },
                                    onDragCancel = {
                                        reorder.stop()
                                        page.commitMove()
                                    },
                                ) { change, amount ->
                                    change.consume()
                                    reorder.dragBy(Offset(if (twoColumns) amount.x else 0f, amount.y))
                                }
                            }
                        } else {
                            Modifier
                        }
                        ProfileCard(row, layout, proxies, select, place.then(hold), moves, menuOf) { event(it) }
                    }
                }
            }
        }
        FastScroll(grid, padding.calculateTopPadding(), padding.calculateBottomPadding())
    }
}

/**
 * A thumb at the end of a long list, as the View list had: it shows while the list scrolls, and dragged, it carries the
 * list to the place along its length. Screen readers scroll the list itself.
 */
@Composable
private fun FastScroll(grid: LazyGridState, top: Dp, bottom: Dp) {
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }
    // How many rows the list has, and how many show; read off composition as the list scrolls.
    val sizes by remember(grid) { derivedStateOf { grid.layoutInfo.let { it.totalItemsCount to it.visibleItemsInfo.size } } }
    val (total, visible) = sizes
    // Short lists need none.
    if (visible == 0 || total < visible * 3) return
    val active = dragging || grid.isScrollInProgress
    // In at once; out a second after the list stands still.
    val shown by animateFloatAsState(if (active) 1f else 0f, if (active) tween(150) else tween(600, delayMillis = 1000), label = "thumb")
    // Faded out, it takes no touches: the cards under it get them.
    if (shown == 0f) return

    // Where along the list the first row in view is, 0 to 1.
    fun fraction() = (grid.firstVisibleItemIndex.toFloat() / (total - visible).coerceAtLeast(1)).coerceIn(0f, 1f)
    BoxWithConstraints(Modifier.fillMaxSize().padding(top = top + 8.dp, bottom = bottom + 8.dp)) {
        val track = constraints.maxHeight.toFloat()
        val thumb = with(LocalDensity.current) { THUMB_HEIGHT.toPx() }
        Box(
            Modifier.align(Alignment.TopEnd)
                .offset { IntOffset(0, (fraction() * (track - thumb)).toInt()) }
                .size(24.dp, THUMB_HEIGHT)
                .alpha(shown)
                .clearAndSetSemantics {}
                .pointerInput(total) {
                    // The thumb's top, along the range it travels: the same range draws it and drags the list.
                    val travel = (track - thumb).coerceAtLeast(1f)
                    var at = 0f
                    detectVerticalDragGestures(
                        onDragStart = {
                            dragging = true
                            at = fraction() * travel
                        },
                        onDragEnd = { dragging = false },
                        onDragCancel = { dragging = false },
                    ) { change, amount ->
                        change.consume()
                        at = (at + amount).coerceIn(0f, travel)
                        val index = ((at / travel) * (total - visible)).toInt()
                        scope.launch { grid.scrollToItem(index) }
                    }
                },
            contentAlignment = Alignment.CenterEnd,
        ) {
            Box(Modifier.padding(end = 2.dp).size(6.dp, THUMB_HEIGHT).background(MaterialTheme.colorScheme.onSurfaceVariant, RoundedCornerShape(3.dp)))
        }
    }
}

private val THUMB_HEIGHT = 48.dp

// Move up and Move down for screen readers, where a finger drags: the same move and drop. The list stays the same object
// until a neighbor changes, or its card would be composed again with every change to the rows.
@Composable
private fun moveActions(row: ProfileRow, above: PageRow?, below: PageRow?, page: ProfilePage): List<CustomAccessibilityAction> {
    val up = stringResource(R.string.move_up)
    val down = stringResource(R.string.move_down)
    fun place(neighbor: PageRow?) = (neighbor as? ProfileRow)?.takeIf { it.draggable && it.sectionKey == row.sectionKey }?.key
    val higher = place(above)
    val lower = place(below)
    return remember(page, row.key, higher, lower, up, down) {
        fun moveTo(label: String, other: Long) = CustomAccessibilityAction(label) {
            page.beginDrag()
            val moved = page.move(row.key, other)
            page.commitMove()
            moved
        }
        listOfNotNull(higher?.let { moveTo(up, it) }, lower?.let { moveTo(down, it) })
    }
}

/**
 * A section's header: its title and size; a tap folds or unfolds it. In Mullvad's list it is a country or a city to
 * open, set in by its level, with what a check found: the best latency, and how many answered when some did not.
 */
@Composable
private fun SectionHeader(row: HeaderRow, proxies: Boolean, modifier: Modifier, onToggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val secondary = colors.onSurfaceVariant
    val spoken = listOfNotNull(
        row.spoken,
        // The Proxies screen's lists hold proxies; sections elsewhere hold profiles of any kind.
        pluralStringResource(if (row.tree || proxies) R.plurals.proxies_found else R.plurals.group_profiles, row.count, row.count),
        stringResource(R.string.proxies_answered_spoken, row.answered, row.count).takeIf { row.tree && row.answered >= 0 },
        stringResource(R.string.proxies_fastest_spoken, row.best).takeIf { row.tree && row.answered > 0 },
        stringResource(R.string.proxies_holds_selected).takeIf { row.tree && row.holdsSelected },
    ).joinToString(", ")
    val state = stringResource(if (row.folded) R.string.group_collapsed else R.string.group_expanded)
    val label = stringResource(if (row.folded) R.string.section_expand else R.string.section_collapse)
    // A country or a city is a row of its own, not a heading over cards: list type, even padding, set in by level.
    val padding = if (row.tree || row.level > 0) {
        Modifier.padding(start = 12.dp + 16.dp * row.level, top = 12.dp, end = 12.dp, bottom = 12.dp)
    } else {
        Modifier.padding(start = 12.dp, top = 16.dp, end = 12.dp, bottom = 4.dp)
    }
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(PROFILE_SECTION)
            .clickable(onClickLabel = label, onClick = onToggle)
            .semantics(mergeDescendants = true) {
                heading()
                if (row.level > 0 && !row.tree) selected = row.holdsSelected
                contentDescription = spoken
                stateDescription = state
            }
            .then(padding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val style = when {
            row.level > 0 -> MaterialTheme.typography.bodyLarge
            row.tree -> MaterialTheme.typography.titleMedium
            else -> MaterialTheme.typography.labelLarge
        }
        Text(row.title, Modifier.weight(1f).clearAndSetSemantics {}, if (row.holdsSelected) colors.primary else Color.Unspecified, style = style)
        if (row.tree && row.answered > 0) {
            Text(stringResource(R.string.available, row.best), Modifier.padding(start = 8.dp).clearAndSetSemantics {}, style = MaterialTheme.typography.labelLarge)
        }
        val answered = row.tree && row.answered in 0 until row.count
        Text(
            if (answered) stringResource(R.string.proxies_answered, row.answered, row.count) else row.count.toString(),
            Modifier.padding(start = 8.dp).clearAndSetSemantics {},
            if (row.tree && row.answered == 0) colors.error else secondary,
            style = MaterialTheme.typography.labelLarge,
        )
        FoldChevron(!row.folded, Modifier.padding(start = 8.dp).size(24.dp), secondary)
    }
}

/**
 * A profile's card in [layout]: its name with a star when pinned, the list, country and address, the traffic, the
 * connection and the last test. The one-column card on Home shows Edit, Share and Remove; other layouts keep them under
 * ⋮. The selected profile is lit; the one being connected breathes and says so.
 */
@Composable
private fun ProfileCard(
    row: ProfileRow,
    layout: Int,
    proxies: Boolean,
    select: Boolean,
    modifier: Modifier,
    moves: List<CustomAccessibilityAction>,
    menuOf: (Long) -> RowMenu?,
    onEvent: (ProfileEvent) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val secondary = colors.onSurfaceVariant
    val connecting = stringResource(R.string.connecting)
    val favoriteMark = stringResource(R.string.favorite_mark)
    // A picker's cards keep ⋮ for Share: it has no Edit or Remove.
    val buttons = layout == GroupLayout.CARDS && !proxies && !select && !row.line
    val compact = layout == GroupLayout.COMPACT || row.line
    val statusColor = when (row.tone) {
        StatusTone.NOTE -> secondary
        StatusTone.AVAILABLE -> attrColor(R.attr.testAvailableColor)
        StatusTone.FAILED -> attrColor(R.attr.testFailColor)
    }
    // Keep both columns at full width. Single-column cards tuck under their country.
    val indent = when {
        layout != GroupLayout.TWO_COLUMNS && row.sectionKey?.startsWith(ProfileSections.COUNTRY_PREFIX) == true -> 16.dp
        !row.line -> 0.dp
        row.recent -> 16.dp
        else -> 32.dp
    }
    HighlightCard(
        modifier.padding(start = 2.dp + indent, top = 2.dp, end = 2.dp, bottom = 2.dp).testTag(PROFILE_ROW).semantics {
            selected = row.selected
            if (row.connecting) stateDescription = connecting
            customActions = moves
            // A screen reader hears a line's whole name, the country and city it leaves to the headers included.
            if (row.line) contentDescription = listOfNotNull(row.spokenName, favoriteMark.takeIf { row.favorite }, row.status.ifEmpty { null }).joinToString(", ")
        },
        lit = row.selected || row.connecting,
        breathing = row.connecting,
        onClick = { onEvent(ProfileEvent.Tap(row.id)) },
    ) {
        if (compact) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(start = 12.dp, top = 8.dp, bottom = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(row.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Star(row.favorite)
                        row.type?.let { Text(it, Modifier.padding(start = 8.dp), secondary, style = MaterialTheme.typography.labelMedium, maxLines = 1) }
                        Status(row, statusColor, onEvent)
                    }
                    if (row.middle != Slot.GONE) {
                        Row(Modifier.slot(row.middle)) {
                            Text(row.details, Modifier.weight(1f), secondary, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Traffic(row, Modifier.padding(start = 8.dp), secondary)
                        }
                    }
                }
                More(row, menuOf, onEvent)
            }
            return@HighlightCard
        }
        Column(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).padding(start = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(row.name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Star(row.favorite)
                }
                if (buttons) {
                    // A button a profile lacks keeps its slot, so the buttons line up down the list.
                    if (!select) {
                        RowButton(R.drawable.ic_edit, R.string.edit, row.canEdit, !row.running) { onEvent(ProfileEvent.Action(row.id, RowAction.Edit)) }
                        ShareButton(row.id, row.canShare, menuOf, onEvent)
                        RowButton(R.drawable.ic_delete, R.string.delete, true, !row.running) { onEvent(ProfileEvent.Action(row.id, RowAction.Delete)) }
                    }
                } else {
                    More(row, menuOf, onEvent)
                }
            }
            if (row.countrySlot != Slot.GONE) {
                Text(row.country, Modifier.slot(row.countrySlot).padding(start = 12.dp, end = 8.dp), secondary, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            }
            if (row.middle != Slot.GONE) {
                Row(Modifier.slot(row.middle).padding(start = 12.dp, end = 8.dp, bottom = 4.dp)) {
                    Text(row.details, Modifier.weight(1f), secondary, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Traffic(row, Modifier.padding(start = 8.dp), secondary)
                }
            }
            Row(Modifier.padding(start = 12.dp, end = 8.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(row.type.orEmpty(), Modifier.weight(1f), secondary, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Status(row, statusColor, onEvent)
            }
        }
    }
}

// A line kept empty beside a neighbor that shows one: it takes its room, unseen and unheard.
private fun Modifier.slot(slot: Slot) = if (slot == Slot.RESERVED) alpha(0f).clearAndSetSemantics {} else this

@Composable
private fun Star(favorite: Boolean) {
    AnimatedVisibility(favorite, enter = fadeIn(tween(ROW_FADE)), exit = ExitTransition.None) {
        Icon(painterResource(R.drawable.ic_star_filled), stringResource(R.string.favorite_mark), Modifier.padding(start = 4.dp).size(16.dp).testTag(PROFILE_FAVORITE), MaterialTheme.colorScheme.primary)
    }
}

// The traffic; with all-time totals, a long press tells them.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Traffic(row: ProfileRow, modifier: Modifier, color: Color) {
    if (row.traffic.isEmpty()) return
    val text = @Composable { Text(row.traffic, modifier, color, style = MaterialTheme.typography.bodySmall, maxLines = 1) }
    val lifetime = row.lifetime ?: return text()
    TooltipBox(TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above), { PlainTooltip { Text(lifetime) } }, rememberTooltipState()) { text() }
}

// A new test result fades in; a failed one opens its whole error, a 48 dp target around the short line.
@Composable
private fun Status(row: ProfileRow, color: Color, onEvent: (ProfileEvent) -> Unit) {
    if (row.status.isEmpty()) return
    AnimatedContent(row.status, transitionSpec = { fadeIn(tween(ROW_FADE)) togetherWith fadeOut(tween(0)) }, label = "status") { status ->
        val open = if (row.statusOpens) {
            Modifier.heightIn(min = 48.dp).clickable { onEvent(ProfileEvent.Status(row.id)) }.padding(vertical = 14.dp)
        } else {
            Modifier
        }
        Box(Modifier.padding(start = 8.dp).then(open), contentAlignment = Alignment.Center) {
            Text(status, Modifier.testTag(PROFILE_STATUS), color, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun RowButton(icon: Int, description: Int, shown: Boolean, enabled: Boolean, onClick: () -> Unit) {
    if (!shown) return Spacer(Modifier.size(48.dp))
    IconButton(onClick, enabled = enabled) { Icon(painterResource(icon), stringResource(description)) }
}

// Chains have no share link, but the one-column card's Share menu also holds profile checks.
@Composable
internal fun ShareButton(id: Long, canShare: Boolean, menuOf: (Long) -> RowMenu?, onEvent: (ProfileEvent) -> Unit) {
    if (canShare) {
        MenuButton(id, R.drawable.ic_share, R.string.share, Modifier, true, menuOf, onEvent)
    } else {
        MenuButton(id, R.drawable.ic_more_vert, R.string.more_options, Modifier.testTag(PROFILE_MORE), true, menuOf, onEvent)
    }
}

// ⋮ and its menu; Share in it opens the Share menu in its place.
@Composable
private fun More(row: ProfileRow, menuOf: (Long) -> RowMenu?, onEvent: (ProfileEvent) -> Unit) = MenuButton(row.id, R.drawable.ic_more_vert, R.string.more_options, Modifier.testTag(PROFILE_MORE), false, menuOf, onEvent)

// A button and its menu, which starts at Share with [share].
@Composable
private fun MenuButton(id: Long, icon: Int, description: Int, modifier: Modifier, share: Boolean, menuOf: (Long) -> RowMenu?, onEvent: (ProfileEvent) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf<RowMenu?>(null) }
    var sharing by remember { mutableStateOf(share) }
    Box {
        IconButton({
            sharing = share
            menu = menuOf(id)
            open = menu != null
        }, modifier) { Icon(painterResource(icon), stringResource(description)) }
        // It keeps its entries while it fades out, when a second tap picks nothing more.
        val shown = menu ?: return@Box
        val pick = { action: RowAction ->
            if (open) {
                open = false
                onEvent(ProfileEvent.Action(id, action))
            }
        }
        key(shown) {
            ProfileMenu(id, open, (LocalActivity.current as? MainActivity)?.runningEngineSummary, { open = false }) {
                if (sharing) {
                    ShareEntries(shown, pick)
                } else {
                    for ((action, title) in shown.more) {
                        if (action == null) {
                            HorizontalDivider()
                        } else {
                            DropdownMenuItem({ Text(title) }, { if (action == RowAction.Share) sharing = true else pick(action) }, enabled = action !in shown.disabled)
                        }
                    }
                }
            }
        }
    }
}

// Binder can outlast the menu. Share one slot per connection and time out only the wait for the reply.
internal class EngineSummaryReader(private val lookup: (Long) -> String?) {
    private val busy = AtomicBoolean()

    // A summary belongs to one running configuration. A late reply can serve the next open, never shift this one.
    @Volatile
    private var last: Pair<Long, String>? = null

    suspend fun read(id: Long): String? {
        last?.let { if (it.first == id) return it.second }
        if (!busy.compareAndSet(false, true)) return null
        val reply = CompletableDeferred<String?>()
        Dispatchers.IO.asExecutor().execute {
            val summary = runCatching { lookup(id) }.getOrNull()
            if (summary != null) last = id to summary
            busy.set(false)
            reply.complete(summary)
        }
        return withTimeoutOrNull(200) { reply.await() }
    }
}

@Composable
internal fun ProfileMenu(id: Long, open: Boolean, reader: EngineSummaryReader?, close: () -> Unit, content: @Composable () -> Unit) {
    // Resolve only the opened menu, before laying out its actions so Remove never shifts under a finger.
    var summary by remember(id, reader) { mutableStateOf<String?>(null) }
    if (open && reader != null) {
        var loaded by remember(id, reader) { mutableStateOf(false) }
        if (!loaded) {
            LaunchedEffect(id, reader) {
                summary = reader.read(id)
                loaded = true
            }
            return
        }
    }
    DropdownMenu(open, close) {
        summary?.takeIf { it.isNotBlank() }?.let {
            Text(
                stringResource(R.string.profile_running_engine, it),
                Modifier.widthIn(max = 280.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            HorizontalDivider()
        }
        content()
    }
}

// The Share menu's entries: its titled parts open one at a time, in its place.
@Composable
private fun ShareEntries(menu: RowMenu, pick: (RowAction) -> Unit) {
    var part by remember(menu) { mutableStateOf<Int?>(null) }
    val open = part?.let(menu.share::getOrNull)
    if (open == null) {
        menu.share.forEachIndexed { index, (title, entries) ->
            if (title == null) {
                for ((action, name) in entries) DropdownMenuItem({ Text(name) }, { pick(action) })
            } else {
                DropdownMenuItem({ Text(title) }, { part = index })
            }
        }
    } else {
        for ((action, name) in open.second) DropdownMenuItem({ Text(name) }, { pick(action) })
    }
}

/** A Home page's empty list: what to do, or that nothing matches. */
@Composable
internal fun PageEmpty(text: String, padding: PaddingValues) {
    Box(Modifier.fillMaxSize().padding(padding).padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, Modifier.testTag(PROFILE_EMPTY), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
}

// A color of the app's theme that the Material scheme has no role for.
@Composable
private fun attrColor(attr: Int): Color {
    val context = LocalContext.current
    return remember(context, attr) { Color(context.getColorAttr(attr)) }
}

private const val HEADER = "header"
private const val CARD = "card"
private const val ROW_FADE = 150
private val ROW_MOVE = foldMotion<IntOffset>()

/** Test tags of Home's lists. */
const val PROFILE_LIST = "profile_list"
const val PROFILE_ROW = "profile_row"
const val PROFILE_SECTION = "profile_section"
const val PROFILE_STATUS = "profile_status"
const val PROFILE_MORE = "profile_more"
const val PROFILE_FAVORITE = "profile_favorite"
const val PROFILE_EMPTY = "profile_empty"
