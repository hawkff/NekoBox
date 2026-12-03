package xyz.nekobyte.nekobox.ui.profile

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.component1
import androidx.activity.result.component2
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.preference.PreferenceFragmentCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.fastscroll.FastScrollerBuilder
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.databinding.LayoutAddEntityBinding
import xyz.nekobyte.nekobox.databinding.LayoutProfileActionsBinding
import xyz.nekobyte.nekobox.databinding.LayoutProfileBinding
import xyz.nekobyte.nekobox.fmt.internal.ChainBean
import xyz.nekobyte.nekobox.fmt.internal.chainContains
import xyz.nekobyte.nekobox.fmt.internal.chainHops
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ktx.*
import xyz.nekobyte.nekobox.ui.ProfileSelectActivity
import xyz.nekobyte.nekobox.widget.attachItemTouch

// An earlier TCP-only proxy can carry encapsulated UDP, so only the exit's capability is
// definitive here. Other hints leave the requirements between hops conditional.
@StringRes
internal fun chainUdpHint(hops: List<ProxyEntity>): Int {
    val exit = hops.last()
    val bean = exit.requireBean()
    return when {
        exit.type == ProxyEntity.TYPE_HTTP || exit.type == ProxyEntity.TYPE_SSH || bean.network() == "tcp" ->
            R.string.chain_hint_udp_tcp_only

        bean is SOCKSBean && bean.sUoT == true -> R.string.chain_hint_udp_uot

        bean is SOCKSBean -> R.string.chain_hint_udp_socks

        else -> R.string.chain_hint_udp_generic
    }
}

class ChainSettingsActivity : ProfileSettingsActivity<ChainBean>(R.layout.layout_chain_settings) {

    override fun createEntity() = ChainBean()

    // The hops on screen, made from the draft (DataStore.serverProtocol), the one source of the hops while the editor is
    // open; every edit writes the draft at once, on the main thread.
    val proxyList = ArrayList<ProxyEntity>()

    // The open whose draft this editor edits, kept across a recreation; and whether its hops are on screen, which a
    // fresh open waits for before Add and Apply work.
    @Volatile
    private var draft = ""
    private var shown = false

    // The hop a pick replaces (its position), or 0 to add one; kept across a recreation while the picker is open.
    private var replacing = 0

    // Whether the shared draft is still this editor's: no other open has claimed it since (an open claims it before it
    // writes anything into it).
    private fun ownsDraft() = draft == draftOpen && DataStore.editingId == draftId

    override suspend fun saveAndExit() {
        // The draft as this editor owns it, taken on the main thread, where every open claims it and every edit happens;
        // nothing is stored once another open owns it.
        val owned = onMainDispatcher {
            if (ownsDraft()) Triple(DataStore.editingId, DataStore.editingGroup, ChainBean().apply { serialize() }) else null
        } ?: return finish()
        val (id, group, edited) = owned
        store(id, group) {
            name = edited.name
            proxies = edited.proxies
            initializeDefaultValues()
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        super.onCreateOptionsMenu(menu)
        menu.findItem(R.id.action_apply)?.isEnabled = shown
        return true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(DRAFT_OPEN, draft)
        outState.putInt(REPLACING, replacing)
    }

    private fun storeHops() {
        DataStore.serverProtocol = proxyList.joinToString(",") { it.id.toString() }
    }

    // A fresh open claims the draft on the main thread before anything is written into it: from then on an older editor's
    // picked hop or Save leaves it alone.
    private fun claimDraft() = synchronized(draftProfiles) {
        draftProfiles.clear()
        draftHopsUnread = false
        draftId = intent.getLongExtra(EXTRA_PROFILE_ID, 0L)
        draftOpen = "$draftId:${++opens}"
        draft = draftOpen
    }

    // A fresh open, off the main thread: the stored hops into the draft, and their profiles into memory to show them,
    // while this open still owns it.
    override fun ChainBean.init() {
        val profiles = ProfileManager.getProfiles(proxies!!)
        synchronized(draftProfiles) {
            if (draft != draftOpen) return
            DataStore.profileName = name!!
            DataStore.serverProtocol = proxies!!.joinToString(",")
            draftHopsUnread = profiles == null
            profiles?.forEach { draftProfiles[it.id] = it }
        }
    }

    // The draft's hops on screen, from memory, at once; Add and Apply work from then on. A draft another editor has
    // replaced is gone: the editor closes.
    private fun showDraft() {
        if (shown) return
        val (hops, unread) = synchronized(draftProfiles) {
            if (!ownsDraft()) return finish()
            DataStore.serverProtocol.split(",").mapNotNull { it.trim().toLongOrNull()?.let { id -> draftProfiles[id] } } to draftHopsUnread
        }
        proxyList.clear()
        proxyList.addAll(hops)
        // A hop whose profile was deleted is not shown, and leaves the draft too, all of them included: Apply stores the
        // hops on screen. Hops whose profiles could not be read stay in the draft.
        if (!unread) storeHops()
        shown = true
        @Suppress("NotifyDataSetChanged")
        configurationAdapter.notifyDataSetChanged()
        updateHint()
        invalidateOptionsMenu()
    }

    override fun ChainBean.serialize() {
        name = DataStore.profileName
        proxies = DataStore.serverProtocol.split(",").mapNotNull { it.trim().toLongOrNull() }
        initializeDefaultValues()
    }

    override fun PreferenceFragmentCompat.createPreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.name_preferences)
    }

    lateinit var configurationList: RecyclerView
    lateinit var configurationAdapter: ProxiesAdapter
    lateinit var layoutManager: LinearLayoutManager
    private lateinit var chainHint: TextView
    private var hintGeneration = 0

    // Hop order plus the two things chaining does not change by itself: which side resolves
    // destination names and whether UDP survives the exit hop. Only the latest edit may write
    // the hint; an older lookup that finishes late is dropped.
    private fun updateHint() {
        val hops = proxyList.toList()
        val generation = ++hintGeneration
        runOnDefaultDispatcher {
            val text = hintText(hops)
            onMainDispatcher { if (generation == hintGeneration) chainHint.text = text }
        }
    }

    private fun hintText(hops: List<ProxyEntity>): String {
        if (hops.isEmpty()) return getString(R.string.chain_hint_empty)
        // The group's front proxy is dialed first and its landing proxy last, as in the config
        // builder; a nested chain is dialed through its own hops.
        val group = ProfileDatabase.groupDao.getById(DataStore.editingGroup)
        val front = group?.frontProxy?.takeIf { it > 0 }?.let { ProfileDatabase.proxyDao.getById(it) }
        val landing = group?.landingProxy?.takeIf { it > 0 }?.let { ProfileDatabase.proxyDao.getById(it) }
        val order = listOfNotNull(front) + hops + listOfNotNull(landing)
        val dialed = order.flatMap { runCatching { chainHops(it) }.getOrDefault(listOf(it)) }
        val exit = dialed.last()
        val exitName = exit.displayName()
        return listOf(
            getString(R.string.chain_hint_order, order.joinToString(" \u2192 ") { it.displayName() }),
            if (DataStore.resolveDestination) {
                getString(R.string.chain_hint_dns_direct)
            } else {
                getString(R.string.chain_hint_dns_exit, exitName)
            },
            getString(chainUdpHint(dialed), exitName),
        ).joinToString("\n")
    }

    @SuppressLint("InlinedApi")
    override fun onCreate(savedInstanceState: Bundle?) {
        draft = savedInstanceState?.getString(DRAFT_OPEN).orEmpty()
        replacing = savedInstanceState?.getInt(REPLACING) ?: 0
        if (savedInstanceState == null) claimDraft()
        super.onCreate(savedInstanceState)

        supportActionBar!!.setTitle(R.string.chain_settings)
        // ViewBinding intentionally not used here: content is set via the constructor
        // (@LayoutRes through ProfileSettingsActivity), not by inflating a binding.
        configurationList = findViewById(R.id.configuration_list)
        chainHint = findViewById(R.id.chain_hint)
        updateHint()
        layoutManager = FixedLinearLayoutManager(configurationList)
        configurationList.layoutManager = layoutManager
        configurationAdapter = ProxiesAdapter()
        configurationList.adapter = configurationAdapter
        FastScrollerBuilder(configurationList).useMd2Style().build()

        configurationList.attachItemTouch(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            ItemTouchHelper.START,
        ) {
            override fun getSwipeDirs(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) = if (viewHolder is ProfileHolder) {
                super.getSwipeDirs(recyclerView, viewHolder)
            } else {
                0
            }

            override fun getDragDirs(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) = if (viewHolder is ProfileHolder) {
                super.getDragDirs(recyclerView, viewHolder)
            } else {
                0
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder,
            ): Boolean = if (target !is ProfileHolder) {
                false
            } else {
                configurationAdapter.move(
                    viewHolder.bindingAdapterPosition,
                    target.bindingAdapterPosition,
                )
                true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                configurationAdapter.remove(viewHolder.bindingAdapterPosition)
            }
        })
        // A recreated editor shows its draft at once; a fresh one once the stored hops are read (viewCreated).
        if (savedInstanceState != null && !isFinishing) showDraft()
    }

    override fun PreferenceFragmentCompat.viewCreated(view: View, savedInstanceState: Bundle?) {
        // ViewBinding intentionally not used here: this reaches the preference list's
        // RecyclerView (recycler_view) via the fragment's root view hierarchy, which a single
        // layout binding does not own.
        view.rootView.findViewById<RecyclerView>(R.id.recycler_view).apply {
            (layoutParams ?: LinearLayout.LayoutParams(-1, -2)).apply {
                height = -2
                layoutParams = this
            }
        }

        showDraft()
    }

    inner class ProxiesAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        fun move(from: Int, to: Int) {
            proxyList.add(to - 1, proxyList.removeAt(from - 1))
            notifyItemMoved(from, to)
            storeHops()
            DataStore.dirty = true
            updateHint()
        }

        fun remove(index: Int) {
            proxyList.removeAt(index - 1)
            notifyItemRemoved(index)
            storeHops()
            DataStore.dirty = true
            updateHint()
        }

        override fun getItemId(position: Int): Long = if (position == 0) 0 else proxyList[position - 1].id

        override fun getItemViewType(position: Int): Int = if (position == 0) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder = if (viewType == 0) {
            AddHolder(LayoutAddEntityBinding.inflate(layoutInflater, parent, false))
        } else {
            ProfileHolder(LayoutProfileBinding.inflate(layoutInflater, parent, false))
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (holder is AddHolder) {
                holder.bind()
            } else if (holder is ProfileHolder) {
                holder.bind(proxyList[position - 1])
            }
        }

        override fun getItemCount(): Int = proxyList.size + 1
    }

    // A picked hop goes into the draft at once, on the main thread, and only while the draft is still this editor's:
    // another open may have claimed it since the picker did.
    val selectProfileForAdd =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { (resultCode, data) ->
            if (resultCode != Activity.RESULT_OK || !shown || !ownsDraft()) return@registerForActivityResult
            val id = data?.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0L) ?: return@registerForActivityResult
            val chainId = DataStore.editingId
            // shortcut: reads on the main thread, bounded by the chain's nesting depth; move off-thread with a pending-pick state if deep chains cause ANRs.
            // A hop may not be this chain or contain it at any depth: that is the loop the config builder rejects.
            val (profile, allowed) = runBlocking(Dispatchers.IO) { ProfileManager.getProfile(id)?.let { it to !chainContains(it, chainId) } }
                ?: return@registerForActivityResult
            if (!allowed) {
                MaterialAlertDialogBuilder(this).setTitle(R.string.circular_reference)
                    .setMessage(R.string.circular_reference_sum)
                    .setPositiveButton(android.R.string.ok, null).show()
                return@registerForActivityResult
            }
            synchronized(draftProfiles) { draftProfiles[profile.id] = profile }
            if (replacing != 0) {
                proxyList[replacing - 1] = profile
                configurationAdapter.notifyItemChanged(replacing)
            } else {
                proxyList.add(profile)
                configurationAdapter.notifyItemInserted(proxyList.size)
            }
            storeHops()
            DataStore.dirty = true
            updateHint()
        }

    companion object {
        private const val DRAFT_OPEN = "chainDraftOpen"
        private const val REPLACING = "chainReplacing"

        // The open draft's hop profiles, to show them (the hop ids are in DataStore.serverProtocol), and which open the
        // draft comes from: its profile id and the number of the open. Process memory, as the draft store is.
        private val draftProfiles = HashMap<Long, ProxyEntity>()

        // The open draft's hop profiles could not be read: none is shown, and the draft keeps its hops.
        private var draftHopsUnread = false

        @Volatile
        private var draftOpen = ""
        private var draftId = 0L
        private var opens = 0L
    }

    inner class AddHolder(val binding: LayoutAddEntityBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind() {
            binding.root.isEnabled = shown
            binding.root.setOnClickListener {
                if (!shown) return@setOnClickListener
                replacing = 0
                selectProfileForAdd.launch(
                    Intent(
                        this@ChainSettingsActivity,
                        ProfileSelectActivity::class.java,
                    ),
                )
            }
        }
    }

    inner class ProfileHolder(binding: LayoutProfileBinding) : RecyclerView.ViewHolder(binding.root) {

        val profileName = binding.profileName
        val profileType = binding.profileType
        val trafficText: TextView = binding.trafficText
        private val actions = LayoutProfileActionsBinding.bind(binding.actions.inflate())
        val editButton = actions.edit
        val shareLayout = actions.share

        fun bind(proxyEntity: ProxyEntity) {
            profileName.text = proxyEntity.displayName()
            profileType.text = proxyEntity.displayType()

            val rx = proxyEntity.rx
            val tx = proxyEntity.tx

            val showTraffic = rx + tx != 0L
            trafficText.isVisible = showTraffic
            if (showTraffic) {
                trafficText.text = itemView.context.getString(
                    R.string.traffic,
                    itemView.context.byteCount(tx),
                    itemView.context.byteCount(rx),
                )
            }

            editButton.setOnClickListener {
                replacing = bindingAdapterPosition
                selectProfileForAdd.launch(
                    Intent(
                        this@ChainSettingsActivity,
                        ProfileSelectActivity::class.java,
                    ).apply {
                        putExtra(ProfileSelectActivity.EXTRA_SELECTED, proxyEntity)
                    },
                )
            }

            shareLayout.isVisible = false
        }
    }
}
