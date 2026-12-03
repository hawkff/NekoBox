package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.zhanghai.android.fastscroll.FastScrollerBuilder
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.databinding.LayoutGroupBinding
import xyz.nekobyte.nekobox.databinding.LayoutGroupItemBinding
import xyz.nekobyte.nekobox.fmt.toUniversalLink
import xyz.nekobyte.nekobox.group.GroupUpdater
import xyz.nekobyte.nekobox.ktx.EaseOut
import xyz.nekobyte.nekobox.ktx.FixedLinearLayoutManager
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.getColorAttr
import xyz.nekobyte.nekobox.ktx.itemMoveIndices
import xyz.nekobyte.nekobox.ktx.launchCustomTab
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.prefill
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ktx.showAllowingStateLoss
import xyz.nekobyte.nekobox.widget.CardHighlight
import xyz.nekobyte.nekobox.widget.ListListener
import xyz.nekobyte.nekobox.widget.SubscriptionQrDialog
import xyz.nekobyte.nekobox.widget.UndoSnackbarManager
import xyz.nekobyte.nekobox.widget.attachItemTouch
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
 * The groups, one compact row each: the name, how many profiles, the quota left and an update
 * button. A row opens in place, one at a time, to show what the provider reports and every action.
 * Drag to reorder, which is also the order of Home's tabs; swipe to remove, with undo. Holding a row
 * without moving it selects it; taps then select more, and the toolbar removes them together.
 */
class GroupFragment :
    ToolbarFragment(R.layout.layout_group),
    Toolbar.OnMenuItemClickListener {
    // Reloads its groups in onResume, which runs again whenever it shows.
    override val keepsAlive get() = true

    lateinit var activity: MainActivity
    lateinit var groupListView: RecyclerView
    lateinit var layoutManager: LinearLayoutManager
    lateinit var groupAdapter: GroupAdapter
    lateinit var undoManager: UndoSnackbarManager<ProxyGroup>

    // The group whose row is open, or 0.
    private var openGroup = 0L

    // The groups selected for removal. While there are any, a tap on a row selects it or drops it.
    private val selected = HashSet<Long>()

    // The group whose profiles go to the file being picked; kept for a screen rebuilt under the file picker.
    private var exportingGroup = 0L

    // The Tailcat addresses that export was confirmed with (tailcatExportDigest).
    private var exportingTailcat: ByteArray? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        exportingGroup = savedInstanceState?.getLong(KEY_EXPORTING_GROUP) ?: 0L
        exportingTailcat = savedInstanceState?.getByteArray(KEY_EXPORTING_TAILCAT)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(KEY_EXPORTING_GROUP, exportingGroup)
        outState.putByteArray(KEY_EXPORTING_TAILCAT, exportingTailcat)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        activity = requireActivity() as MainActivity

        ViewCompat.setOnApplyWindowInsetsListener(view, ListListener)
        toolbar.setTitle(R.string.menu_group)
        toolbar.inflateMenu(R.menu.add_group_menu)
        toolbar.setOnMenuItemClickListener(this)

        groupListView = LayoutGroupBinding.bind(view).groupList
        layoutManager = FixedLinearLayoutManager(groupListView)
        groupListView.layoutManager = layoutManager
        groupAdapter = GroupAdapter()
        GroupManager.addListener(groupAdapter)
        groupListView.adapter = groupAdapter
        // The adapter loads the groups as it is made; their rows are made while the window is still, so a screen
        // built ahead of its first visit shows them without waiting.
        groupListView.prefill(0, 8)
        FastScrollerBuilder(groupListView).useMd2Style().build()

        undoManager = UndoSnackbarManager(activity, groupAdapter)

        groupListView.attachItemTouch(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            ItemTouchHelper.START,
        ) {
            // The group a long press picked up, until it moves: let go before then, and the press selects it.
            private var held = 0L
            private val slop = ViewConfiguration.get(view.context).scaledTouchSlop

            override fun getSwipeDirs(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                if (!(viewHolder as GroupHolder).proxyGroup.removable()) return 0
                return super.getSwipeDirs(recyclerView, viewHolder)
            }

            override fun getDragDirs(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                if (!(viewHolder as GroupHolder).proxyGroup.removable()) return 0
                return super.getDragDirs(recyclerView, viewHolder)
            }

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder is GroupHolder) {
                    held = viewHolder.proxyGroup.id
                    // Picked up, the row is no longer pressed: lifting the finger does not tap it as well.
                    viewHolder.itemView.isPressed = false
                } else if (actionState == ItemTouchHelper.ACTION_STATE_IDLE && held != 0L) {
                    groupAdapter.select(held)
                    held = 0L
                }
            }

            override fun onChildDraw(
                c: Canvas,
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                dX: Float,
                dY: Float,
                actionState: Int,
                isCurrentlyActive: Boolean,
            ) {
                super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive)
                // A row that follows the finger is dragged, even if it never reaches another row.
                if (isCurrentlyActive && abs(dY) > slop) held = 0L
            }

            // On release the row slides back as far as it followed the finger. This runs before the idle state, so
            // it also catches a finger that lifted before any frame showed the row move.
            override fun getAnimationDuration(recyclerView: RecyclerView, animationType: Int, animateDx: Float, animateDy: Float): Long {
                if (animationType == ItemTouchHelper.ANIMATION_TYPE_DRAG && abs(animateDy) > slop) held = 0L
                return super.getAnimationDuration(recyclerView, animationType, animateDx, animateDy)
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val index = viewHolder.bindingAdapterPosition
                groupAdapter.remove(index)
                undoManager.remove(index to (viewHolder as GroupHolder).proxyGroup)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder,
            ): Boolean {
                held = 0L
                groupAdapter.move(viewHolder.bindingAdapterPosition, target.bindingAdapterPosition)
                return true
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                groupAdapter.commitMove()
            }
        })
    }

    override fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_new_group -> newGroup()

            R.id.action_update_all -> {
                MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.confirm)
                    .setMessage(R.string.update_all_subscription)
                    .setPositiveButton(R.string.yes) { _, _ ->
                        runOnDefaultDispatcher {
                            ProfileDatabase.groupDao.allGroups()
                                .filter { it.type == GroupType.SUBSCRIPTION }
                                .forEach { GroupUpdater.startUpdate(it, true) }
                        }
                    }
                    .setNegativeButton(R.string.no, null)
                    .show()
            }

            R.id.action_remove_selected -> confirmRemoveSelected()
        }
        return true
    }

    /** Whether the group may be removed: not the default one, nor one being updated. */
    private fun ProxyGroup.removable() = !ungrouped && id !in GroupUpdater.updating

    /** While groups are selected, the toolbar counts them and offers to remove them; Close, like Back, drops the selection. */
    private fun updateToolbar() {
        val count = selected.size
        toolbar.menu.findItem(R.id.action_update_all).isVisible = count == 0
        toolbar.menu.findItem(R.id.action_new_group).isVisible = count == 0
        toolbar.menu.findItem(R.id.action_remove_selected).isVisible = count > 0
        if (count == 0) {
            toolbar.setTitle(R.string.menu_group)
            showDrawerButton()
        } else {
            toolbar.title = toolbar.resources.getQuantityString(R.plurals.group_selected, count, count)
            toolbar.setNavigationIcon(R.drawable.ic_close)
            toolbar.setNavigationContentDescription(R.string.close)
            toolbar.setNavigationOnClickListener { groupAdapter.clearSelection() }
        }
    }

    // Names up to 20 of the selected groups with how many profiles go with each, and asks first.
    private fun confirmRemoveSelected() {
        val groups = groupAdapter.groupList.filter { it.id in selected }
        val lines = groups.take(20).joinToString("\n") { group ->
            val count = (groupAdapter.counts[group.id] ?: 0L).toInt()
            "${group.displayName()} · ${resources.getQuantityString(R.plurals.group_profiles, count, count)}"
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(resources.getQuantityString(R.plurals.group_remove, groups.size, groups.size))
            .setMessage(if (groups.size > 20) "$lines\n…" else lines)
            .setPositiveButton(R.string.delete) { _, _ -> groupAdapter.removeSelected() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onBackPressed(): Boolean {
        if (selected.isEmpty()) return false
        groupAdapter.clearSelection()
        return true
    }

    private fun newGroup() = showNewGroupChoices(requireContext())

    // Archives under Tailcat's type id count too: their links carry the address.
    private fun tailcatAddresses(profiles: List<ProxyEntity>) = profiles.count { it.type == ProxyEntity.TYPE_TAILCAT }

    // Whoever gets a Tailcat address can connect to that computer: a list with [count] of them asks first.
    private fun confirmTailcatShare(count: Int, share: () -> Unit) {
        if (count == 0) return share()
        MaterialAlertDialogBuilder(requireContext())
            .setMessage(resources.getQuantityString(R.plurals.tailcat_bulk_share, count, count))
            .setPositiveButton(R.string.share) { _, _ -> share() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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
                                if (isAdded) snackbar(getString(R.string.action_export_msg)).show()
                            }
                        } catch (e: Exception) {
                            Logs.w(e)
                            onMainDispatcher {
                                if (isAdded) snackbar(e.readableMessage).show()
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

    inner class GroupAdapter :
        RecyclerView.Adapter<GroupHolder>(),
        GroupManager.Listener,
        UndoSnackbarManager.Interface<ProxyGroup> {

        val groupList = ArrayList<ProxyGroup>()

        // Profiles per group, read with the groups.
        val counts = HashMap<Long, Long>()

        // Groups taken off the list while their deletion waits for undo: a reload leaves them out. Each finished
        // deletion counts, so that a reload that read the database before it is dropped for a fresh one.
        private val pending = HashSet<Long>()
        private var deletions = 0

        suspend fun reload() {
            val started = onMainDispatcher { deletions }
            // Lists of proxies live on the Proxies screen.
            val groups = ProfileDatabase.groupDao.allGroups().filterTo(ArrayList()) { it.type != GroupType.PROXIES }
            val sizes = ProfileDatabase.proxyDao.countsByGroup()
            val ungrouped = groups.find { it.ungrouped }
            if (groups.size > 1 && ungrouped != null && (sizes[ungrouped.id] ?: 0L) == 0L) {
                groups.removeAll { it.ungrouped }
            }
            groupListView.post {
                // Read before a deletion finished: read again.
                if (started != deletions) {
                    runOnDefaultDispatcher { reload() }
                    return@post
                }
                groupList.clear()
                groupList.addAll(groups.filter { it.id !in pending })
                // A selected group removed elsewhere, as in its editor, leaves the selection.
                if (selected.retainAll(groupList.mapTo(HashSet()) { it.id })) updateToolbar()
                counts.clear()
                counts.putAll(sizes)
                notifyDataSetChanged()
            }
        }

        init {
            setHasStableIds(true)

            runOnDefaultDispatcher {
                reload()
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GroupHolder = GroupHolder(LayoutGroupItemBinding.inflate(layoutInflater, parent, false))

        override fun onBindViewHolder(holder: GroupHolder, position: Int) {
            holder.bind(groupList[position], opening = false)
        }

        override fun onBindViewHolder(holder: GroupHolder, position: Int, payloads: MutableList<Any>) {
            holder.bind(groupList[position], opening = OPEN in payloads)
        }

        override fun getItemCount(): Int = groupList.size

        override fun getItemId(position: Int): Long = groupList[position].id

        private val updated = HashSet<ProxyGroup>()

        fun move(from: Int, to: Int) {
            val first = groupList[from]
            var previousOrder = first.userOrder
            val step = if (from < to) 1 else -1
            for (i in itemMoveIndices(from, to)) {
                val next = groupList[i + step]
                val order = next.userOrder
                next.userOrder = previousOrder
                previousOrder = order
                groupList[i] = next
                updated.add(next)
            }
            first.userOrder = previousOrder
            groupList[to] = first
            updated.add(first)
            notifyItemMoved(from, to)
        }

        // Only the order is stored: a group on show can be older than the stored one, which an update writes meanwhile.
        fun commitMove() {
            val orders = updated.associate { it.id to it.userOrder }
            updated.clear()
            runOnDefaultDispatcher { orders.forEach { (id, order) -> ProfileDatabase.groupDao.updateOrder(id, order) } }
        }

        fun remove(index: Int) {
            val id = groupList[index].id
            pending += id
            groupList.removeAt(index)
            notifyItemRemoved(index)
            if (selected.remove(id)) selectionChanged()
        }

        /** Selects [groupId] for removal if it may be removed, or drops it if it is selected. */
        fun select(groupId: Long) {
            if (!selected.remove(groupId)) {
                if (groupList.none { it.id == groupId && it.removable() }) return
                selected += groupId
            }
            selectionChanged()
        }

        fun clearSelection() {
            selected.clear()
            selectionChanged()
        }

        /** Takes the selected groups off the list at once; one snackbar brings them all back. */
        fun removeSelected() {
            val removed = ArrayList<Pair<Int, ProxyGroup>>()
            // From the end, so taking a row off does not shift the ones still to check; undo replays the
            // removals in reverse, lowest index first. An update may have started since the dialog opened.
            for (index in groupList.indices.reversed()) {
                val group = groupList[index]
                if (group.id !in selected || !group.removable()) continue
                remove(index)
                removed += index to group
            }
            if (removed.isNotEmpty()) undoManager.remove(removed)
        }

        // Every row rebinds: the first selection and the last change what a tap on any row does.
        private fun selectionChanged() {
            notifyItemRangeChanged(0, itemCount, SELECT)
            updateToolbar()
        }

        /** Opens the row of [groupId], closing the one open before; again on the same row, closes it. */
        fun toggle(groupId: Long) {
            val before = openGroup
            openGroup = if (before == groupId) 0L else groupId
            for (id in setOf(before, groupId)) {
                val index = groupList.indexOfFirst { it.id == id }
                if (index >= 0) notifyItemChanged(index, OPEN)
            }
        }

        override fun undo(actions: List<Pair<Int, ProxyGroup>>) {
            for ((index, item) in actions) {
                pending -= item.id
                // The list may have been reloaded meanwhile.
                val at = index.coerceAtMost(groupList.size)
                groupList.add(at, item)
                notifyItemInserted(at)
            }
        }

        override fun commit(actions: List<Pair<Int, ProxyGroup>>) {
            val groups = actions.map { it.second }
            runOnDefaultDispatcher {
                GroupManager.deleteGroup(groups)
                onMainDispatcher {
                    deletions++
                    groups.forEach { pending -= it.id }
                }
                reload()
            }
        }

        override suspend fun groupAdd(group: ProxyGroup) {
            if (group.type == GroupType.PROXIES) return
            val size = ProfileDatabase.proxyDao.countByGroup(group.id)
            onMainDispatcher {
                undoManager.flush()
                groupList.add(group)
                counts[group.id] = size
                notifyItemInserted(groupList.size - 1)
            }
        }

        override suspend fun groupRemoved(groupId: Long) {
            val few = ProfileDatabase.groupDao.allGroups().size <= 2
            onMainDispatcher {
                val index = groupList.indexOfFirst { it.id == groupId }
                if (index == -1) return@onMainDispatcher
                undoManager.flush()
                if (few) {
                    runOnDefaultDispatcher {
                        reload()
                    }
                } else {
                    groupList.removeAt(index)
                    notifyItemRemoved(index)
                    if (selected.remove(groupId)) selectionChanged()
                }
            }
        }

        override suspend fun groupUpdated(group: ProxyGroup) {
            if (group.type == GroupType.PROXIES) return
            val size = ProfileDatabase.proxyDao.countByGroup(group.id)
            onMainDispatcher {
                val index = groupList.indexOfFirst { it.id == group.id }
                if (index == -1) {
                    runOnDefaultDispatcher { reload() }
                    return@onMainDispatcher
                }
                undoManager.flush()
                groupList[index] = group
                counts[group.id] = size
                notifyItemChanged(index)
            }
        }

        override suspend fun groupProgressUpdated(groupId: Long) {
            onMainDispatcher {
                (groupListView.findViewHolderForItemId(groupId) as? GroupHolder)?.bindProgress()
            }
        }

        override suspend fun groupUpdated(groupId: Long) {
            val size = ProfileDatabase.proxyDao.countByGroup(groupId)
            onMainDispatcher {
                val index = groupList.indexOfFirst { it.id == groupId }
                if (index == -1) {
                    runOnDefaultDispatcher { reload() }
                    return@onMainDispatcher
                }
                counts[groupId] = size
                notifyItemChanged(index)
                // An update that starts takes its group out of the selection: it cannot be removed meanwhile.
                if (groupId in GroupUpdater.updating && selected.remove(groupId)) selectionChanged()
            }
        }
    }

    // Profiles added elsewhere, as by the scanner, change counts and can bring back a hidden group without a group event.
    override fun onResume() {
        super.onResume()
        if (::groupAdapter.isInitialized) runOnDefaultDispatcher { groupAdapter.reload() }
    }

    override fun onDestroy() {
        if (::groupAdapter.isInitialized) {
            GroupManager.removeListener(groupAdapter)
        }

        super.onDestroy()

        if (!::undoManager.isInitialized) return
        undoManager.flush()
    }

    inner class GroupHolder(private val binding: LayoutGroupItemBinding) :
        RecyclerView.ViewHolder(binding.root),
        PopupMenu.OnMenuItemClickListener {

        lateinit var proxyGroup: ProxyGroup
        private val card = binding.root
        private val highlight = CardHighlight(card)

        init {
            card.setOnClickListener { if (selecting()) groupAdapter.select(proxyGroup.id) else groupAdapter.toggle(proxyGroup.id) }
            binding.update.setOnClickListener { GroupUpdater.startUpdate(proxyGroup, true) }
            binding.updateAction.setOnClickListener { GroupUpdater.startUpdate(proxyGroup, true) }
            binding.edit.setOnClickListener {
                startActivity(Intent(it.context, GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, proxyGroup.id))
            }
            binding.share.setOnClickListener { menu(it, R.menu.group_share_menu) }
            binding.more.setOnClickListener { menu(it, R.menu.group_more_menu) }
        }

        private fun menu(anchor: View, menu: Int) {
            val popup = PopupMenu(requireContext(), anchor)
            popup.menuInflater.inflate(menu, popup.menu)
            val subscription = proxyGroup.subscription.takeIf { proxyGroup.type == GroupType.SUBSCRIPTION }
            if (subscription == null) popup.menu.removeItem(R.id.action_universal_clipboard)
            // The QR code holds the provider's link, which any client imports.
            if (proxyGroup.subscriptionLink() == null) popup.menu.removeItem(R.id.action_universal_qr)
            if (subscription?.supportUrl.isNullOrBlank()) popup.menu.removeItem(R.id.action_support_url)
            if (subscription?.webPageUrl.isNullOrBlank()) popup.menu.removeItem(R.id.action_web_page_url)
            if (!proxyGroup.removable()) popup.menu.removeItem(R.id.action_delete_group)
            popup.setOnMenuItemClickListener(this)
            popup.show()
        }

        override fun onMenuItemClick(item: MenuItem): Boolean {
            fun export(link: String) {
                val success = NekoBox.trySetPrimaryClip(link)
                activity.snackbar(if (success) R.string.action_export_msg else R.string.action_export_err).show()
            }

            when (item.itemId) {
                R.id.action_universal_qr -> proxyGroup.subscriptionLink()?.let { SubscriptionQrDialog(it, proxyGroup.displayName()).showAllowingStateLoss(parentFragmentManager) }

                R.id.action_universal_clipboard -> export(proxyGroup.toUniversalLink())

                R.id.action_export_clipboard -> {
                    val groupId = proxyGroup.id
                    runOnDefaultDispatcher {
                        val profiles = ProfileDatabase.proxyDao.getByGroup(groupId)
                        val links = profiles.joinToString("\n") { it.toStdLink(compact = true) }
                        val tailcat = tailcatAddresses(profiles)
                        onMainDispatcher {
                            if (isAdded) {
                                confirmTailcatShare(tailcat) {
                                    NekoBox.trySetPrimaryClip(links, sensitive = tailcat > 0)
                                    snackbar(getString(R.string.copy_toast_msg)).show()
                                }
                            }
                        }
                    }
                }

                R.id.action_export_file -> {
                    val group = proxyGroup
                    runOnDefaultDispatcher {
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
                }

                R.id.action_support_url -> requireContext().launchCustomTab(proxyGroup.subscription!!.supportUrl!!)

                R.id.action_web_page_url -> requireContext().launchCustomTab(proxyGroup.subscription!!.webPageUrl!!)

                R.id.action_clear -> {
                    MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.confirm)
                        .setMessage(R.string.clear_profiles_message)
                        .setPositiveButton(R.string.yes) { _, _ -> runOnDefaultDispatcher { GroupManager.clearGroup(proxyGroup.id) } }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }

                // Like a swipe: the row goes at once, and the snackbar can bring it back.
                R.id.action_delete_group -> {
                    val index = bindingAdapterPosition
                    if (index != RecyclerView.NO_POSITION) {
                        groupAdapter.remove(index)
                        undoManager.remove(index to proxyGroup)
                    }
                }
            }
            return true
        }

        /** The update under way: a bar along the top, real progress when the updater knows it. */
        fun bindProgress() {
            val updating = proxyGroup.id in GroupUpdater.updating
            val subscription = proxyGroup.type == GroupType.SUBSCRIPTION
            binding.updateProgress.isVisible = updating
            val progress = GroupUpdater.progress[proxyGroup.id]
            binding.updateProgress.isIndeterminate = progress == null
            if (progress != null) {
                binding.updateProgress.max = progress.max
                binding.updateProgress.progress = progress.progress
            }
            // A subscription's button makes room for the bar while it updates; a group of your own has none.
            binding.update.visibility = when {
                !subscription -> View.GONE
                updating -> View.INVISIBLE
                else -> View.VISIBLE
            }
            binding.updateSpace.isVisible = !subscription
            binding.updateAction.isVisible = subscription && !updating
            // The update writes the group back when it ends, so an edit saved meanwhile would be lost.
            binding.edit.isEnabled = !updating
        }

        // While groups are selected, a tap on a row that may be removed selects it or drops it.
        private fun selecting() = selected.isNotEmpty() && proxyGroup.removable()

        /** Shows [group]; [opening] when its row has just been opened, so the details fade in and the bar fills. */
        fun bind(group: ProxyGroup, opening: Boolean) {
            // Shown again for the same group, the row fades its selection in or out.
            val same = ::proxyGroup.isInitialized && proxyGroup.id == group.id
            proxyGroup = group
            val context = card.context
            val open = openGroup == group.id
            val picked = group.id in selected
            val count = groupAdapter.counts[group.id] ?: 0L
            val profiles = context.resources.getQuantityString(R.plurals.group_profiles, count.toInt(), count.toInt())
            binding.name.text = group.displayName()
            binding.count.text = count.toString()
            binding.chevron.setImageResource(
                when {
                    picked -> R.drawable.ic_check
                    open -> R.drawable.ic_expand_less
                    else -> R.drawable.ic_expand_more
                },
            )
            binding.details.isVisible = open
            binding.edit.isVisible = !group.ungrouped
            bindProgress()

            // The quota: a small meter in the row, the numbers when it opens.
            val subscription = group.subscription.takeIf { group.type == GroupType.SUBSCRIPTION }
            val quota = GroupWords.quota(subscription)
            val total = quota?.total
            val now = System.currentTimeMillis()
            val left = quota?.daysLeft(now)
            val meterColor = context.getColorAttr(if (quota?.low(now) == true) R.attr.colorError else R.attr.colorPrimary)
            // The small meter in the row becomes the full bar of the open row.
            val used = total?.let { ((quota.used * 100) / it).toInt().coerceIn(if (quota.used > 0) 1 else 0, 100) }
            binding.meter.isVisible = used != null && !open
            binding.trafficMeter.isVisible = used != null
            for (meter in listOf(binding.meter, binding.trafficMeter)) {
                meter.setIndicatorColor(meterColor)
                if (used != null) meter.progress = used
            }
            // Both animations jump to their end when animations are off.
            binding.details.animate().cancel()
            binding.details.alpha = 1f
            if (opening && open) {
                binding.details.alpha = 0f
                binding.details.animate().alpha(1f).setDuration(OPEN_FADE).setInterpolator(EaseOut).start()
                if (used != null) {
                    binding.trafficMeter.progress = 0
                    binding.trafficMeter.setProgressCompat(used, true)
                }
            }
            binding.days.isVisible = left != null
            if (left != null) {
                binding.days.text = context.getString(R.string.group_days_short, left.coerceAtLeast(0))
                binding.days.setTextColor(context.getColorAttr(if (left <= 3) R.attr.colorError else android.R.attr.textColorSecondary))
            }
            val traffic = GroupWords.traffic(context, quota)
            binding.traffic.isVisible = traffic != null
            binding.traffic.text = traffic
            val ends = GroupWords.ends(context, quota, now)
            val updated = subscription?.let { GroupWords.updated(context, it, now) }
            binding.facts.text = listOfNotNull(profiles, ends, updated).joinToString(" · ")
            val announce = subscription?.announce?.takeIf { it.isNotBlank() }
            binding.announce.isVisible = announce != null
            binding.announce.text = announce
            // Picked out as the selected profile is, and reported as selected.
            card.isSelected = picked
            highlight.show(picked, animate = same)

            // TalkBack hears the whole row, and what tapping it does.
            card.contentDescription = listOfNotNull(
                group.displayName(),
                profiles,
                traffic,
                left?.let { days -> context.resources.getQuantityString(R.plurals.group_days_left, days.coerceAtLeast(0), days.coerceAtLeast(0)) },
                updated,
            ).joinToString(". ")
            ViewCompat.setStateDescription(card, context.getString(if (open) R.string.group_expanded else R.string.group_collapsed))
            val tap = when {
                selecting() -> if (picked) R.string.group_deselect else R.string.group_select
                open -> R.string.group_hide_details
                else -> R.string.group_show_details
            }
            ViewCompat.replaceAccessibilityAction(card, AccessibilityActionCompat.ACTION_CLICK, context.getString(tap), null)
            // Holding the row selects it; screen readers get that as its long press.
            if (group.removable() && selected.isEmpty()) {
                ViewCompat.replaceAccessibilityAction(card, AccessibilityActionCompat.ACTION_LONG_CLICK, context.getString(R.string.group_select)) { _, _ ->
                    groupAdapter.select(group.id)
                    true
                }
            } else {
                ViewCompat.removeAccessibilityAction(card, AccessibilityActionCompat.ACTION_LONG_CLICK.id)
            }
        }
    }

    private companion object {
        const val KEY_EXPORTING_GROUP = "exportingGroup"
        const val KEY_EXPORTING_TAILCAT = "exportingTailcat"
        const val OPEN = "open"
        const val SELECT = "select"
        const val OPEN_FADE = 200L
    }
}

/** One button, three ways to start a group: a subscription link, a scanned one, or a group of your own. */
internal fun showNewGroupChoices(context: Context) {
    val choices = arrayOf(context.getString(R.string.group_new_subscription), context.getString(R.string.group_new_scan), context.getString(R.string.group_new_empty))
    MaterialAlertDialogBuilder(context)
        .setTitle(R.string.group_new_title)
        .setItems(choices) { _, which ->
            when (which) {
                0 -> context.startActivity(Intent(context, GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_SUBSCRIPTION, true))
                1 -> context.startActivity(Intent(context, ScannerActivity::class.java))
                else -> context.startActivity(Intent(context, GroupSettingsActivity::class.java))
            }
        }
        .show()
}
