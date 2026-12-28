package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.EaseOutExpo
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.proto.LeaseBusyException
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.SubscriptionBean
import xyz.nekobyte.nekobox.fmt.toUniversalLink
import xyz.nekobyte.nekobox.group.GroupUpdater
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.launchCustomTab
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ktx.showAllowingStateLoss
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.ConfirmDialog
import xyz.nekobyte.nekobox.ui.compose.DETAILS_IN
import xyz.nekobyte.nekobox.ui.compose.DETAILS_OUT
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.FOLD_FADE_IN
import xyz.nekobyte.nekobox.ui.compose.FOLD_FADE_OUT
import xyz.nekobyte.nekobox.ui.compose.FoldChevron
import xyz.nekobyte.nekobox.ui.compose.HighlightCard
import xyz.nekobyte.nekobox.ui.compose.ListReorder
import xyz.nekobyte.nekobox.ui.compose.MARK_IN
import xyz.nekobyte.nekobox.ui.compose.MARK_OUT
import xyz.nekobyte.nekobox.ui.compose.NekoDialog
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.SwipeAway
import xyz.nekobyte.nekobox.ui.compose.foldMotion
import xyz.nekobyte.nekobox.ui.compose.lastShown
import xyz.nekobyte.nekobox.ui.compose.lifted
import xyz.nekobyte.nekobox.ui.compose.rememberListReorder
import xyz.nekobyte.nekobox.widget.SubscriptionQrDialog
import xyz.nekobyte.nekobox.widget.UndoSnackbarManager
import xyz.nekobyte.nekobox.widget.subscriptionLink
import java.security.MessageDigest
import kotlin.math.abs

/**
 * A SHA-256 of the Tailcat links among [profiles], as an export writes them: the file export checks that it writes the
 * addresses that were confirmed without keeping them.
 */
internal fun tailcatExportDigest(profiles: List<ProxyEntity>): ByteArray = MessageDigest.getInstance("SHA-256")
    .digest(profiles.filter { it.type == ProxyEntity.TYPE_TAILCAT }.joinToString("\n") { it.toStdLink(compact = true) }.toByteArray())

/**
 * The groups, one compact row each: the name, how many profiles, the quota left and an update button. A row opens in
 * place, one at a time, to show what the provider reports and every action. Hold a row and drag it to reorder, which is
 * also the order of Home's tabs; swipe it to remove, with undo. Held and let go without moving, a row is selected; taps
 * then select more, and the bar removes them together. Back and the bar's close drop the selection first.
 */
class GroupFragment : ComposeToolbarFragment() {
    override val title = R.string.menu_group

    // Reads its groups again in onResume, which runs again whenever it shows.
    override val keepsAlive get() = true

    private var ui by mutableStateOf(GroupsUi())
    private var dialog by mutableStateOf<GroupsDialog?>(null)
    private var loading: Job? = null

    // Groups taken off the list while their deletion waits for Undo, by id: a read meanwhile leaves them out.
    private val pending = HashSet<Long>()

    // The screen's writes of the order, one after another in the order they were made.
    private var writes: Job? = null

    // Feedback while an Undo waits would take its place, and the removal would commit: it shows once the Undo has ended.
    private var held: CharSequence? = null

    // The group whose profiles go to the file being picked; kept for a screen rebuilt under the file picker.
    private var exportingGroup = 0L

    // The Tailcat addresses that export was confirmed with (tailcatExportDigest).
    private var exportingTailcat: ByteArray? = null

    private var undoManager: UndoSnackbarManager<ProxyGroup>? = null

    private fun undo() = undoManager ?: UndoSnackbarManager(requireActivity() as ThemedActivity, removals).also { undoManager = it }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState?.getBoolean(NEW_GROUP_OPEN) == true) dialog = GroupsDialog.NewGroup
        exportingGroup = savedInstanceState?.getLong(KEY_EXPORTING_GROUP) ?: 0L
        exportingTailcat = savedInstanceState?.getByteArray(KEY_EXPORTING_TAILCAT)
        GroupManager.addListener(groups)
        // The groups load as soon as the screen is built: a screen built ahead of its first visit shows them at once.
        reload()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(NEW_GROUP_OPEN, dialog == GroupsDialog.NewGroup)
        outState.putLong(KEY_EXPORTING_GROUP, exportingGroup)
        outState.putByteArray(KEY_EXPORTING_TAILCAT, exportingTailcat)
    }

    // Profiles added elsewhere, as by the scanner, change counts and can bring back a hidden group without a group event.
    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onDestroy() {
        GroupManager.removeListener(groups)
        super.onDestroy()
        undoManager?.flush()
    }

    @Composable
    override fun Screen(bottomRoom: Dp) {
        val current = ui
        ScreenBackHandler(current.selecting) { ui = ui.cleared() }
        val list = rememberLazyListState()
        val count = current.selected.size
        NekoScaffold(
            title = if (count > 0) pluralStringResource(R.plurals.group_selected, count, count) else stringResource(title),
            onOpenDrawer = ::openDrawer,
            bottomRoom = bottomRoom,
            // While groups are selected, the bar counts them and offers to remove them; its close drops the selection.
            onUp = if (count > 0) ({ ui = ui.cleared() }) else null,
            upIcon = R.drawable.ic_close,
            upDescription = stringResource(R.string.close),
            actions = { glass ->
                if (count > 0) {
                    BarButton(R.drawable.ic_delete, stringResource(R.string.delete), { dialog = GroupsDialog.RemoveSelected(current.selected) }, glass = glass)
                } else {
                    BarButton(R.drawable.ic_update, stringResource(R.string.update_all_subscription), { dialog = GroupsDialog.UpdateAll }, glass = glass)
                    BarButton(R.drawable.ic_playlist_add, stringResource(R.string.group_create), { dialog = GroupsDialog.NewGroup }, glass = glass)
                }
            },
        ) { padding ->
            GroupsList(padding, current, list, ::onEvent)
            ShownDialog()
        }
    }

    @Composable
    private fun ShownDialog() {
        val close = { dialog = null }
        when (val shown = dialog) {
            null -> Unit

            GroupsDialog.NewGroup -> NewGroupDialog(close)

            GroupsDialog.UpdateAll -> ConfirmDialog(stringResource(R.string.confirm), stringResource(R.string.update_all_subscription), stringResource(R.string.yes), close) {
                runOnDefaultDispatcher {
                    ProfileDatabase.groupDao.allGroups().filter { it.type == GroupType.SUBSCRIPTION }.forEach { GroupUpdater.startUpdate(it, true) }
                }
            }

            // Names up to 20 of the groups with how many profiles go with each, and asks first.
            is GroupsDialog.RemoveSelected -> {
                val rows = ui.rows.filter { it.group.id in shown.ids }
                val lines = rows.take(20).joinToString("\n") { row ->
                    "${row.group.displayName()} · ${resources.getQuantityString(R.plurals.group_profiles, row.count.toInt(), row.count.toInt())}"
                }
                ConfirmDialog(
                    pluralStringResource(R.plurals.group_remove, rows.size, rows.size),
                    if (rows.size > 20) "$lines\n…" else lines,
                    stringResource(R.string.delete),
                    close,
                ) { removeSelected(shown.ids) }
            }

            is GroupsDialog.Clear -> ConfirmDialog(stringResource(R.string.confirm), stringResource(R.string.clear_profiles_message), stringResource(R.string.yes), close) {
                // A running Tailscale node in it refuses the whole clearing: the profiles stay, and a message says why.
                runOnDefaultDispatcher {
                    try {
                        GroupManager.clearGroup(shown.id)
                    } catch (e: Exception) {
                        Logs.w(e)
                        val message = if (e is LeaseBusyException) app.getString(R.string.tailscale_node_in_use) else e.readableMessage
                        onMainDispatcher { if (isAdded) dialog = GroupsDialog.Refused(message) }
                    }
                }
            }

            is GroupsDialog.TailcatShare -> ConfirmDialog(null, pluralStringResource(R.plurals.tailcat_bulk_share, shown.count, shown.count), stringResource(R.string.share), close, shown.share)

            // A deletion refused after its Undo ran out: a message that stays until read, as it takes no Undo's place.
            is GroupsDialog.Refused -> NekoDialog(close, null, { DialogButton(stringResource(android.R.string.ok), onClick = close) }) {
                Text(shown.message, Modifier.padding(horizontal = 24.dp).testTag(GROUP_REFUSAL), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }

    private fun onEvent(event: GroupsEvent) {
        when (event) {
            // While groups are selected, a tap on one that may be removed selects it or drops it; on another it opens.
            is GroupsEvent.Tap -> ui = if (ui.selecting && ui.removable(event.id)) ui.select(event.id) else ui.toggled(event.id)

            is GroupsEvent.Select -> ui = ui.select(event.id)

            is GroupsEvent.Move -> move(event.id, event.to)

            GroupsEvent.MoveDone -> commitMove()

            is GroupsEvent.Remove -> remove(event.id)

            is GroupsEvent.Update -> ui.row(event.id)?.let { GroupUpdater.startUpdate(it.group, true) }

            // The update writes the group back when it ends, so an edit saved meanwhile would be lost.
            is GroupsEvent.Edit -> if (ui.row(event.id)?.updating == false) {
                startActivity(Intent(requireContext(), GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, event.id))
            }

            is GroupsEvent.Menu -> ui.row(event.id)?.let { menu(it.group, event.action) }
        }
    }

    private fun say(text: CharSequence) {
        if (undoManager?.waiting == true) held = text else snackbar(text).show()
    }

    private fun sayHeld() {
        val text = held ?: return
        held = null
        if (isAdded) snackbar(text).show()
    }

    private fun menu(group: ProxyGroup, action: GroupAction) {
        fun export(link: String) {
            val success = NekoBox.trySetPrimaryClip(link)
            say(getString(if (success) R.string.action_export_msg else R.string.action_export_err))
        }
        when (action) {
            GroupAction.ShareLink -> export(group.toUniversalLink())

            // The QR code holds the provider's link, which any client imports; the card reads it from the stored group.
            GroupAction.ShowQr -> SubscriptionQrDialog(group.id, group.displayName()).showAllowingStateLoss(parentFragmentManager)

            GroupAction.CopyProfiles -> runOnDefaultDispatcher {
                val profiles = ProfileDatabase.proxyDao.getByGroup(group.id)
                val links = profiles.joinToString("\n") { it.toStdLink(compact = true) }
                val tailcat = tailcatAddresses(profiles)
                onMainDispatcher {
                    if (isAdded) {
                        confirmTailcatShare(tailcat) {
                            NekoBox.trySetPrimaryClip(links, sensitive = tailcat > 0)
                            say(getString(R.string.copy_toast_msg))
                        }
                    }
                }
            }

            GroupAction.SaveProfiles -> runOnDefaultDispatcher {
                val profiles = ProfileDatabase.proxyDao.getByGroup(group.id)
                val tailcat = tailcatAddresses(profiles)
                val digest = tailcatExportDigest(profiles)
                onMainDispatcher {
                    if (isAdded) {
                        confirmTailcatShare(tailcat) {
                            exportingGroup = group.id
                            exportingTailcat = digest
                            startFilesForResult(exportProfiles, "profiles_${group.displayName()}.txt")
                        }
                    }
                }
            }

            GroupAction.Support -> group.subscription?.supportUrl?.takeIf { it.isNotBlank() }?.let { requireContext().launchCustomTab(it) }

            GroupAction.WebPage -> group.subscription?.webPageUrl?.takeIf { it.isNotBlank() }?.let { requireContext().launchCustomTab(it) }

            GroupAction.Clear -> dialog = GroupsDialog.Clear(group.id)

            // Like a swipe: the row goes at once, and the snackbar can bring it back.
            GroupAction.Delete -> remove(group.id)
        }
    }

    // Archives under Tailcat's type id count too: their links carry the address.
    private fun tailcatAddresses(profiles: List<ProxyEntity>) = profiles.count { it.type == ProxyEntity.TYPE_TAILCAT }

    // Whoever gets a Tailcat address can connect to that computer: a list with [count] of them asks first.
    private fun confirmTailcatShare(count: Int, share: () -> Unit) {
        if (count == 0) return share()
        dialog = GroupsDialog.TailcatShare(count, share)
    }

    private val exportProfiles =
        registerForActivityResult(ActivityResultContracts.CreateDocument()) { data ->
            val groupId = exportingGroup
            val confirmed = exportingTailcat
            if (data != null && groupId > 0L) {
                runOnDefaultDispatcher {
                    val profiles = ProfileDatabase.proxyDao.getByGroup(groupId)
                    val tailcat = tailcatAddresses(profiles)
                    fun write() = runOnDefaultDispatcher {
                        try {
                            val links = profiles.joinToString("\n") { it.toStdLink(compact = true) }
                            app.contentResolver.openOutputStream(data)!!.bufferedWriter().use {
                                it.write(links)
                            }
                            onMainDispatcher {
                                if (isAdded) say(getString(R.string.action_export_msg))
                            }
                        } catch (e: Exception) {
                            Logs.w(e)
                            onMainDispatcher {
                                if (isAdded) say(e.readableMessage)
                            }
                        }
                    }
                    // Tailcat addresses that changed while the file was picked were not in the confirmation: it asks again,
                    // for the profiles it writes.
                    if (tailcat == 0 || tailcatExportDigest(profiles).contentEquals(confirmed)) {
                        write()
                    } else {
                        onMainDispatcher { if (isAdded) confirmTailcatShare(tailcat) { write() } }
                    }
                }
            }
        }

    private fun write(block: suspend () -> Unit) {
        val previous = writes
        writes = runOnDefaultDispatcher {
            previous?.join()
            block()
        }
    }

    // [id] takes the place of [to] (GroupsUi.moved); the order numbers it changed are written on the drop.
    private fun move(id: Long, to: Long) {
        ui = ui.moved(id, to) ?: return
    }

    // Only the order is stored: a group on show can be older than the stored one, which an update writes meanwhile. Once
    // written, the list is read again. A write that fails says so; its moves stay unstored and go with the next drop.
    private fun commitMove() {
        val orders = ui.unstored.mapValues { it.value.order }
        if (orders.isEmpty()) return
        val through = ui.moves
        write {
            try {
                ProfileDatabase.instance.runInTransaction { orders.forEach { (id, order) -> ProfileDatabase.groupDao.updateOrder(id, order) } }
            } catch (e: Exception) {
                Logs.w(e)
                onMainDispatcher { if (isAdded) say(e.readableMessage) }
                return@write
            }
            onMainDispatcher {
                ui = ui.stored(through)
                reload()
            }
        }
    }

    // The updater claims a group before its row shows the update.
    private fun GroupRow.removableNow() = removable && group.id !in GroupUpdater.updating

    // By id: a row swiped away can have moved meanwhile.
    private fun remove(id: Long) {
        val index = ui.rows.indexOfFirst { it.group.id == id }
        if (index < 0 || !ui.rows[index].removableNow()) return
        val group = ui.rows[index].group
        pending += id
        ui = ui.removed(setOf(id))
        undo().remove(index to group)
    }

    /** Takes the selected groups that may still be removed off the list at once; one snackbar brings them all back. */
    private fun removeSelected(ids: Set<Long>) {
        // An update may have started since the dialog opened.
        val removed = ui.rows.withIndex().filter { (_, row) -> row.group.id in ids && row.removableNow() }
        if (removed.isEmpty()) return
        pending += removed.map { it.value.group.id }
        ui = ui.removed(removed.mapTo(HashSet()) { it.value.group.id }).cleared()
        undo().remove(removed.map { (index, row) -> index to row.group })
    }

    private val removals = object : UndoSnackbarManager.Interface<ProxyGroup> {
        // The rows come back as stored now, in their places, with any change made while they waited.
        override fun undo(actions: List<Pair<Int, ProxyGroup>>) {
            pending -= actions.map { it.second.id }.toSet()
            reload()
            sayHeld()
        }

        // Not tied to the screen: leaving it does not stop a removal whose Undo ran out. A refusal (a Tailscale node in
        // one of the groups runs) deletes none of them; they come back, and a message says why.
        override fun commit(actions: List<Pair<Int, ProxyGroup>>) {
            sayHeld()
            val groups = actions.map { it.second }
            runOnDefaultDispatcher {
                val refusal = try {
                    GroupManager.deleteGroup(groups)
                    null
                } catch (e: Exception) {
                    Logs.w(e)
                    if (e is LeaseBusyException) app.getString(R.string.tailscale_node_in_use) else e.readableMessage
                }
                onMainDispatcher {
                    pending -= groups.map { it.id }.toSet()
                    refusal?.let { dialog = GroupsDialog.Refused(it) }
                    reload()
                }
            }
        }
    }

    /**
     * Reads the groups again; a newer read replaces one still running, and one begun before the rows changed, on screen,
     * by a group event or by a stored move, is read again (GroupsUi.read).
     */
    private fun reload() {
        val at = ui.generation
        loading?.cancel()
        loading = lifecycleScope.launch {
            val read = withContext(Dispatchers.IO) { readGroups() }
            ui = ui.read(read.copy(rows = read.rows.filter { it.group.id !in pending }), at) ?: return@launch reload()
        }
    }

    // A change made elsewhere shows by the group's id; one waiting for Undo stays away until it ends.
    private val groups = object : GroupManager.Listener {
        override suspend fun groupAdd(group: ProxyGroup) {
            if (group.type == GroupType.PROXIES) return
            val row = groupRow(group, ProfileDatabase.proxyDao.countByGroup(group.id))
            onMainDispatcher { if (group.id !in pending) ui = ui.added(row) }
        }

        // The default group shows only while it holds profiles or is the only one: the list is read again.
        override suspend fun groupRemoved(groupId: Long) = onMainDispatcher {
            ui = ui.removed(setOf(groupId))
            reload()
        }

        override suspend fun groupUpdated(group: ProxyGroup) {
            if (group.type == GroupType.PROXIES) return
            val row = groupRow(group, ProfileDatabase.proxyDao.countByGroup(group.id))
            onMainDispatcher { if (group.id !in pending) ui.updated(row)?.let { ui = it } ?: reload() }
        }

        // Its profiles or its update changed: an update that starts takes the group out of the selection.
        override suspend fun groupUpdated(groupId: Long) {
            val row = ProfileDatabase.groupDao.getById(groupId)?.let { groupRow(it, ProfileDatabase.proxyDao.countByGroup(groupId)) }
            onMainDispatcher { if (groupId !in pending) row?.let { ui.updated(it) }?.let { ui = it } ?: reload() }
        }

        override suspend fun groupProgressUpdated(groupId: Long) = onMainDispatcher { ui = ui.progressed(groupId, progressOf(groupId)) }
    }

    private companion object {
        const val KEY_EXPORTING_GROUP = "exportingGroup"
        const val KEY_EXPORTING_TAILCAT = "exportingTailcat"
    }
}

/** The groups the screen lists, Proxies' lists left out; the default group only while it holds profiles or is alone. */
private fun readGroups(): GroupsUi {
    val groups = ProfileDatabase.groupDao.allGroups().filterTo(ArrayList()) { it.type != GroupType.PROXIES }
    val sizes = ProfileDatabase.proxyDao.countsByGroup()
    val ungrouped = groups.find { it.ungrouped }
    if (groups.size > 1 && ungrouped != null && (sizes[ungrouped.id] ?: 0L) == 0L) groups.removeAll { it.ungrouped }
    return GroupsUi(groups.map { groupRow(it, sizes[it.id] ?: 0L) }, loaded = true)
}

/** How far the update of [groupId] is, null while it is under way without a count, or not at all. */
private fun progressOf(groupId: Long) = GroupUpdater.progress[groupId]?.let { it.progress.toFloat() / it.max.coerceAtLeast(1) }

private fun groupRow(group: ProxyGroup, count: Long) = GroupRow(group, count, group.id in GroupUpdater.updating, progressOf(group.id))

/** The three ways to start a group: a subscription link, a scanned one, or a group of your own; each with its start. */
private fun newGroupChoices(context: Context): List<Pair<String, () -> Unit>> = listOf(
    context.getString(R.string.group_new_subscription) to {
        context.startActivity(Intent(context, GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_SUBSCRIPTION, true))
    },
    context.getString(R.string.group_new_scan) to { context.startActivity(Intent(context, ScannerActivity::class.java)) },
    context.getString(R.string.group_new_empty) to { context.startActivity(Intent(context, GroupSettingsActivity::class.java)) },
)

internal const val NEW_GROUP_OPEN = "newGroupOpen"

/** One button, three ways to start a group, on Groups and Home. */
@Composable
internal fun NewGroupDialog(close: () -> Unit) {
    val context = LocalContext.current
    NekoDialog(close, stringResource(R.string.group_new_title), { DialogButton(stringResource(android.R.string.cancel), onClick = close) }) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            for ((label, start) in remember(context) { newGroupChoices(context) }) {
                Text(
                    label,
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable {
                        close()
                        start()
                    }.padding(horizontal = 24.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
        }
    }
}

/**
 * A group as the list shows it, with how many profiles it holds and its update: [updating], and how far it is as
 * [progress] when the updater counts.
 */
@Immutable
class GroupRow(val group: ProxyGroup, val count: Long, val updating: Boolean, val progress: Float?) {
    /** Not the default group, nor one being updated, which would write it back. */
    val removable get() = !group.ungrouped && !updating

    fun with(group: ProxyGroup) = GroupRow(group, count, updating, progress)
}

/**
 * What the Groups screen shows: the [rows] once [loaded], the groups [selected] for removal and the [open] one. Rows
 * change by group id, as the place a row was shown at may hold another by the time a change comes; [generation] counts
 * the changes, so a read begun before one does not replace it. Only groups that may be removed stay selected. The order
 * numbers moves gave and that are not stored yet, [unstored] by group id, win over any read and group event until
 * their write is [stored]. [moves] counts the moves: a write stores the moves up to the count it was given, so a newer
 * move stays unstored even when it gives the same numbers.
 */
@Immutable
data class GroupsUi(
    val rows: List<GroupRow> = emptyList(),
    val loaded: Boolean = false,
    val selected: Set<Long> = emptySet(),
    val open: Long = 0L,
    val generation: Int = 0,
    val unstored: Map<Long, UnstoredOrder> = emptyMap(),
    val moves: Int = 0,
) {
    val selecting get() = selected.isNotEmpty()

    fun row(id: Long) = rows.firstOrNull { it.group.id == id }

    fun removable(id: Long) = row(id)?.removable == true

    /** These [rows] in place of the shown ones, counted as a change. */
    fun changed(rows: List<GroupRow>) = copy(rows = rows, generation = generation + 1, selected = kept(rows))

    private fun kept(rows: List<GroupRow>) = selected.filterTo(HashSet()) { id -> rows.any { it.group.id == id && it.removable } }

    /** Opens the row [id], closing the one open before; again on the same row, closes it. */
    fun toggled(id: Long) = copy(open = if (open == id) 0L else id)

    /** Selects [id] if it may be removed, or drops it if it is selected. */
    fun select(id: Long) = when {
        id in selected -> copy(selected = selected - id)
        removable(id) -> copy(selected = selected + id)
        else -> this
    }

    fun cleared() = copy(selected = emptySet())

    /** The groups [ids] gone from the list. */
    fun removed(ids: Set<Long>) = changed(rows.filter { it.group.id !in ids })

    /** A group added, at the end; a read that already brought it keeps its row, which may be newer. */
    fun added(row: GroupRow) = changed(if (rows.none { it.group.id == row.group.id }) rows + local(row) else rows)

    /** A group changed, in place of its row; null when it does not show, so the list is read again. */
    fun updated(row: GroupRow): GroupsUi? {
        if (rows.none { it.group.id == row.group.id }) return null
        return changed(rows.map { if (it.group.id == row.group.id) local(row) else it })
    }

    // [row] as stored, with the order number a move gave it here if that is not stored yet.
    private fun local(row: GroupRow) = unstored[row.group.id]?.let { row.with(row.group.copy(userOrder = it.order)) } ?: row

    /** The order numbers of the moves up to [through] are stored: a read begun before is read again. */
    fun stored(through: Int) = copy(unstored = unstored.filterValues { it.move > through }, generation = generation + 1)

    /** How far the update of [id] is; not a change of the stored groups. */
    fun progressed(id: Long, progress: Float?) = copy(rows = rows.map { if (it.group.id == id) GroupRow(it.group, it.count, it.updating, progress) else it })

    /**
     * The group [id] in the place of the group [to]; null when either does not show, [id] may not move, or both are the
     * same. The places keep their order numbers, so the group takes the one where it lands and those it passes shift by
     * one; equal numbers could not tell the new order, so each place gets at least one more than the place before. With
     * no room above the place before (numbers at the top of the range, as a restored backup can hold), the places are
     * numbered anew from 1.
     */
    fun moved(id: Long, to: Long): GroupsUi? {
        val from = rows.indexOfFirst { it.group.id == id }.takeIf { it >= 0 && rows[it].removable } ?: return null
        val target = rows.indexOfFirst { it.group.id == to }.takeIf { it >= 0 } ?: return null
        if (from == target) return null
        val kept = rows.map { it.group.userOrder }.runningReduce { previous, order -> if (previous == Long.MAX_VALUE) order else maxOf(order, previous + 1) }
        val orders = if (kept.zipWithNext().all { (a, b) -> a < b }) kept else List(rows.size) { it + 1L }
        val moved = rows.toMutableList().apply { add(target, removeAt(from)) }
        val move = moves + 1
        val changes = moved.withIndex().filter { (i, row) -> row.group.userOrder != orders[i] }.associate { (i, row) -> row.group.id to UnstoredOrder(orders[i], move) }
        return changed(moved.mapIndexed { i, row -> changes[row.group.id]?.let { row.with(row.group.copy(userOrder = it.order)) } ?: row })
            .copy(unstored = unstored + changes, moves = move)
    }

    /**
     * [read], begun at generation [at], to show in place of this; null when the rows changed since, so it is read again.
     * While moved order numbers are not stored, this stays: their write reads again once stored.
     */
    fun read(read: GroupsUi, at: Int): GroupsUi? = when {
        generation != at -> null
        unstored.isNotEmpty() -> this
        else -> read.copy(generation = generation, open = open, selected = kept(read.rows))
    }
}

/** The order number [order] the move numbered [move] gave a group, not stored yet. */
data class UnstoredOrder(val order: Long, val move: Int)

/** What the list of groups asks its host to do, by group id: the place a row was shown at may hold another by then. */
sealed interface GroupsEvent {
    data class Tap(val id: Long) : GroupsEvent
    data class Select(val id: Long) : GroupsEvent

    /** The group [id] takes the place of the group [to]. */
    data class Move(val id: Long, val to: Long) : GroupsEvent
    data object MoveDone : GroupsEvent
    data class Remove(val id: Long) : GroupsEvent
    data class Update(val id: Long) : GroupsEvent
    data class Edit(val id: Long) : GroupsEvent
    data class Menu(val id: Long, val action: GroupAction) : GroupsEvent
}

/** What a row's share and ⋮ menus offer. */
enum class GroupAction { ShareLink, ShowQr, CopyProfiles, SaveProfiles, Support, WebPage, Clear, Delete }

private sealed interface GroupsDialog {
    data object NewGroup : GroupsDialog
    data object UpdateAll : GroupsDialog
    data class RemoveSelected(val ids: Set<Long>) : GroupsDialog
    data class Clear(val id: Long) : GroupsDialog
    class TailcatShare(val count: Int, val share: () -> Unit) : GroupsDialog
    data class Refused(val message: String) : GroupsDialog
}

/** The groups, in the order of Home's tabs. */
@Composable
fun GroupsList(padding: PaddingValues, ui: GroupsUi, list: LazyListState, onEvent: (GroupsEvent) -> Unit) {
    val event by rememberUpdatedState(onEvent)
    val reorder = rememberListReorder(list, GROUP) { id, to -> event(GroupsEvent.Move(id, to)) }
    LazyColumn(
        Modifier.fillMaxSize().testTag(GROUP_LIST),
        list,
        PaddingValues(start = 8.dp, top = padding.calculateTopPadding() + 4.dp, end = 8.dp, bottom = padding.calculateBottomPadding() + 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        itemsIndexed(ui.rows, { _, row -> row.group.id }, { _, _ -> GROUP }) { index, row ->
            val id = row.group.id
            // Kept from one composition to the next, so a change elsewhere in the list leaves this card alone.
            val hold = remember(id, row.removable, reorder) {
                if (row.removable) Modifier.holdToDrag(id, reorder, { event(GroupsEvent.Select(id)) }) { event(GroupsEvent.MoveDone) } else Modifier
            }
            val place = if (reorder.dragged == id) Modifier.lifted(reorder) else Modifier.animateItem()
            GroupCard(row, ui.open == id, id in ui.selected, ui.selecting, ui.rows.getOrNull(index - 1)?.group?.id, ui.rows.getOrNull(index + 1)?.group?.id, place.then(hold), onEvent)
        }
    }
}

/**
 * Holding a row picks it up: moved past the touch slop it is dragged through [reorder] and dropped with [onDrop]; let go
 * before then, it is selected with [onSelect]. From the hold on, the pointer is the row's: the card's tap, the swipe and
 * the list's scroll see none of it.
 */
private fun Modifier.holdToDrag(key: Long, reorder: ListReorder, onSelect: () -> Unit, onDrop: () -> Unit) = pointerInput(key) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val held = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
        reorder.start(key)
        var offset = 0f
        var dragged = false
        var released = false
        try {
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == held.id } ?: break
                val delta = change.positionChange().y
                change.consume()
                if (!change.pressed) {
                    released = true
                    break
                }
                offset += delta
                // A row that follows the finger is dragged, even if it never reaches another row.
                if (abs(offset) > viewConfiguration.touchSlop) dragged = true
                if (delta != 0f) reorder.dragBy(delta)
            }
        } finally {
            reorder.stop()
            if (released && !dragged) onSelect() else onDrop()
        }
    }
}

/** What the provider of [subscription] reports, in the words its card shows. */
private class ReportedWords(context: Context, subscription: SubscriptionBean?) {
    private val now = System.currentTimeMillis()
    private val quota = GroupWords.quota(subscription)
    val left = quota?.daysLeft(now)
    val used = quota?.let { q -> q.total?.let { ((q.used * 100) / it).toInt().coerceIn(if (q.used > 0) 1 else 0, 100) / 100f } }
    val low = quota?.low(now) == true
    val traffic = GroupWords.traffic(context, quota)
    val ends = GroupWords.ends(context, quota, now)
    val updated = subscription?.let { GroupWords.updated(context, it, now) }
}

/**
 * A group: its name, how many profiles, the quota as a small meter and the days left, and an update button; [open], what
 * the provider reports and every action. [picked], it is selected; [selecting], some group is. A screen reader hears it
 * whole, selects it with its long press, and moves it to the place of the group [up] or [down] or removes it through
 * actions where a finger drags or swipes it.
 */
@Composable
private fun GroupCard(row: GroupRow, open: Boolean, picked: Boolean, selecting: Boolean, up: Long?, down: Long?, modifier: Modifier, onEvent: (GroupsEvent) -> Unit) {
    val context = LocalContext.current
    val group = row.group
    val id = group.id
    val count = row.count.toInt()
    val profiles = pluralStringResource(R.plurals.group_profiles, count, count)
    val subscription = group.subscription.takeIf { group.type == GroupType.SUBSCRIPTION }
    // Dates and patterns, worked out once per row, and again in another language.
    val words = remember(row, LocalConfiguration.current) { ReportedWords(context, subscription) }
    val left = words.left
    val used = words.used
    val meterColor = if (words.low) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    val traffic = words.traffic
    val facts = listOfNotNull(profiles, words.ends, words.updated).joinToString(" · ")
    val announce = subscription?.announce?.takeIf { it.isNotBlank() }
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant

    val description = listOfNotNull(
        group.displayName(),
        profiles,
        traffic,
        left?.let { days -> pluralStringResource(R.plurals.group_days_left, days.coerceAtLeast(0), days.coerceAtLeast(0)) },
        words.updated,
    ).joinToString(". ")
    val state = stringResource(if (open) R.string.group_expanded else R.string.group_collapsed)
    val tapLabel = stringResource(
        when {
            selecting && row.removable -> if (picked) R.string.group_deselect else R.string.group_select
            open -> R.string.group_hide_details
            else -> R.string.group_show_details
        },
    )
    val selectLabel = stringResource(R.string.group_select)
    val moveUp = stringResource(R.string.move_up)
    val moveDown = stringResource(R.string.move_down)
    val remove = stringResource(R.string.delete)
    val actions = if (row.removable) {
        fun moveTo(label: String, neighbor: Long?) = neighbor?.let {
            CustomAccessibilityAction(label) {
                onEvent(GroupsEvent.Move(id, it))
                onEvent(GroupsEvent.MoveDone)
                true
            }
        }
        listOfNotNull(
            moveTo(moveUp, up),
            moveTo(moveDown, down),
            CustomAccessibilityAction(remove) {
                onEvent(GroupsEvent.Remove(id))
                true
            },
        )
    } else {
        emptyList()
    }

    SwipeAway(row.removable, { onEvent(GroupsEvent.Remove(id)) }, modifier) {
        HighlightCard(
            Modifier.testTag(GROUP_ROW).semantics {
                contentDescription = description
                stateDescription = state
                selected = picked
                customActions = actions
                // Holding the row selects it; screen readers get that as its long press.
                if (row.removable && !selecting) {
                    onLongClick(selectLabel) {
                        onEvent(GroupsEvent.Select(id))
                        true
                    }
                }
            },
            lit = picked,
            onClick = { onEvent(GroupsEvent.Tap(id)) },
            onClickLabel = tapLabel,
        ) {
            Column {
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Crossfade(picked, Modifier.size(24.dp), tween(150, easing = EaseOutExpo), label = "selection") { selected ->
                        if (selected) {
                            Icon(painterResource(R.drawable.ic_check), null, tint = secondary)
                        } else {
                            FoldChevron(open, tint = secondary)
                        }
                    }
                    Text(
                        group.displayName(),
                        Modifier.weight(1f).padding(start = 12.dp).clearAndSetSemantics {},
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(count.toString(), Modifier.padding(start = 8.dp).testTag(GROUP_COUNT).clearAndSetSemantics {}, secondary, style = MaterialTheme.typography.bodyMedium)
                    // The quota: a small meter in the row, the full bar when it opens.
                    if (used != null) {
                        AnimatedVisibility(!open, enter = METER_IN, exit = METER_OUT) {
                            Meter(used, meterColor, Modifier.padding(start = 10.dp).width(36.dp).height(4.dp).testTag(GROUP_METER))
                        }
                    }
                    left?.let { days ->
                        Text(
                            stringResource(R.string.group_days_short, days.coerceAtLeast(0)),
                            Modifier.padding(start = 8.dp).testTag(GROUP_DAYS).clearAndSetSemantics {},
                            if (days <= 3) MaterialTheme.colorScheme.error else secondary,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                    when {
                        // A subscription's button makes room for the bar while it updates; a group of your own has none.
                        subscription == null -> Spacer(Modifier.width(12.dp).height(48.dp))

                        row.updating -> Spacer(Modifier.size(48.dp))

                        else -> IconButton({ onEvent(GroupsEvent.Update(id)) }, Modifier.testTag(GROUP_UPDATE)) {
                            Icon(painterResource(R.drawable.ic_update), stringResource(R.string.group_update))
                        }
                    }
                }
                AnimatedVisibility(open, enter = DETAILS_IN, exit = DETAILS_OUT) { Details(row, used, meterColor, traffic, facts, announce, onEvent) }
            }
            UpdateBar(row)
        }
    }
}

/**
 * The update of [row] under way: a bar over the card's top edge, which takes no room, with real progress when the updater
 * knows it. It leaves as it last was.
 */
@Composable
private fun UpdateBar(row: GroupRow) {
    val shown = lastShown(row.takeIf { it.updating })
    AnimatedVisibility(row.updating, enter = MARK_IN, exit = MARK_OUT) {
        val bar = Modifier.fillMaxWidth().testTag(GROUP_UPDATE_PROGRESS)
        val progress = shown?.progress
        if (progress == null) {
            LinearProgressIndicator(bar)
        } else {
            val reached = animateFloatAsState(progress, tween(FILL, easing = EaseOutExpo), label = "progress")
            LinearProgressIndicator({ reached.value }, bar)
        }
    }
}

/** An open row: the traffic and its bar, the facts, what the provider announces, and every action. */
@Composable
private fun Details(row: GroupRow, used: Float?, meterColor: Color, traffic: String?, facts: String, announce: String?, onEvent: (GroupsEvent) -> Unit) {
    val group = row.group
    val id = group.id
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    // Lined up with the name; the buttons' labels too, past their own padding.
    Column(Modifier.fillMaxWidth().padding(start = 36.dp, end = 16.dp, bottom = 8.dp).testTag(GROUP_DETAILS)) {
        val text = Modifier.padding(start = 12.dp)
        traffic?.let { Text(it, text.testTag(GROUP_TRAFFIC).clearAndSetSemantics {}, style = MaterialTheme.typography.bodyMedium) }
        if (used != null) {
            // The bar fills as the row opens.
            var shown by remember { mutableStateOf(false) }
            val fill by animateFloatAsState(if (shown) used else 0f, tween(FILL), label = "traffic")
            LaunchedEffect(Unit) { shown = true }
            Meter(fill, meterColor, text.padding(top = 6.dp).fillMaxWidth().height(6.dp).testTag(GROUP_TRAFFIC_METER))
        }
        Text(facts, text.padding(top = 8.dp).clearAndSetSemantics {}, secondary, style = MaterialTheme.typography.bodySmall)
        announce?.let { Text(it, text.padding(top = 6.dp), secondary, style = MaterialTheme.typography.bodyMedium) }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            // The text buttons take what the ⋮ leaves, so it stays reachable in any language and font size; where they
            // do not fit, they wrap to a second line instead of cutting one short.
            FlowRow(Modifier.weight(1f).padding(start = 4.dp)) {
                val tight = PaddingValues(horizontal = 8.dp)
                if (group.type == GroupType.SUBSCRIPTION && !row.updating) {
                    TextButton({ onEvent(GroupsEvent.Update(id)) }, contentPadding = tight) { Text(stringResource(R.string.group_update), maxLines = 1) }
                }
                if (!group.ungrouped) {
                    TextButton({ onEvent(GroupsEvent.Edit(id)) }, enabled = !row.updating, contentPadding = tight) { Text(stringResource(R.string.group_action_edit), maxLines = 1) }
                }
                Box {
                    var shareOpen by remember { mutableStateOf(false) }
                    TextButton({ shareOpen = true }, contentPadding = tight) { Text(stringResource(R.string.share), maxLines = 1) }
                    DropdownMenu(shareOpen, { shareOpen = false }) {
                        MenuItems(
                            id,
                            listOfNotNull(
                                (GroupAction.ShareLink to R.string.group_share_link).takeIf { group.type == GroupType.SUBSCRIPTION },
                                (GroupAction.ShowQr to R.string.group_share_qr).takeIf { group.subscriptionLink() != null },
                                GroupAction.CopyProfiles to R.string.group_copy_profiles,
                                GroupAction.SaveProfiles to R.string.group_save_profiles,
                            ),
                            { shareOpen = false },
                            onEvent,
                        )
                    }
                }
            }
            Box {
                var moreOpen by remember { mutableStateOf(false) }
                IconButton({ moreOpen = true }, Modifier.testTag(GROUP_MORE)) { Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.more_options)) }
                DropdownMenu(moreOpen, { moreOpen = false }) {
                    val subscription = group.subscription.takeIf { group.type == GroupType.SUBSCRIPTION }
                    MenuItems(
                        id,
                        listOfNotNull(
                            (GroupAction.Support to R.string.subscription_support).takeIf { !subscription?.supportUrl.isNullOrBlank() },
                            (GroupAction.WebPage to R.string.subscription_website).takeIf { !subscription?.webPageUrl.isNullOrBlank() },
                            GroupAction.Clear to R.string.group_clear,
                            (GroupAction.Delete to R.string.group_delete).takeIf { row.removable },
                        ),
                        { moreOpen = false },
                        onEvent,
                    )
                }
            }
        }
    }
}

@Composable
private fun MenuItems(id: Long, items: List<Pair<GroupAction, Int>>, close: () -> Unit, onEvent: (GroupsEvent) -> Unit) {
    for ((action, text) in items) {
        DropdownMenuItem({ Text(stringResource(text)) }, {
            close()
            onEvent(GroupsEvent.Menu(id, action))
        })
    }
}

/** A quota meter: [fraction] filled in [color] over the outline's tone, no gap and no stop mark. */
@Composable
private fun Meter(fraction: Float, color: Color, modifier: Modifier) {
    LinearProgressIndicator(
        { fraction },
        modifier,
        color = color,
        trackColor = MaterialTheme.colorScheme.outlineVariant,
        gapSize = 0.dp,
        drawStopIndicator = {},
    )
}

private const val GROUP = "group"
private const val FILL = 200

// The small meter gives its room to the name as the row opens, and takes it back.
private val METER_IN = expandHorizontally(foldMotion()) + fadeIn(FOLD_FADE_IN)
private val METER_OUT = shrinkHorizontally(foldMotion()) + fadeOut(FOLD_FADE_OUT)

/** Test tags of the Groups screen. */
const val GROUP_LIST = "group_list"
const val GROUP_ROW = "group_row"
const val GROUP_COUNT = "group_count"
const val GROUP_METER = "group_meter"
const val GROUP_DAYS = "group_days"
const val GROUP_UPDATE = "group_update"
const val GROUP_UPDATE_PROGRESS = "group_update_progress"
const val GROUP_DETAILS = "group_details"
const val GROUP_TRAFFIC = "group_traffic"
const val GROUP_TRAFFIC_METER = "group_traffic_meter"
const val GROUP_MORE = "group_more"
const val GROUP_REFUSAL = "group_refusal"
