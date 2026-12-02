package xyz.nekobyte.nekobox.ui.profile

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.component1
import androidx.activity.result.component2
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.core.view.isVisible
import androidx.preference.PreferenceFragmentCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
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
import java.util.concurrent.CopyOnWriteArrayList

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

    val proxyList = ArrayList<ProxyEntity>()

    // Completed on the main thread once the stored hops are on screen: a hop added before then would be stored over a
    // list still loading.
    private val hopsLoaded = CompletableDeferred<Unit>()

    // Picked hops on their way into the list, which wait for the stored hops: Save waits for them too, so a hop the
    // picker already returned is never dropped. A plain load holds nothing up.
    private val pendingHops = CopyOnWriteArrayList<Job>()

    override suspend fun saveAndExit() {
        val id = DataStore.editingId
        pendingHops.joinAll()
        // Closed without saving meanwhile, or the shared draft is another editor's now: this Save writes nothing.
        if (onMainDispatcher { isFinishing || isDestroyed } || DataStore.editingId != id) return
        super.saveAndExit()
    }

    override fun onDestroy() {
        // Closed for good: a picked hop still on its way must not write into the next editor's draft.
        if (isFinishing) pendingHops.forEach { it.cancel() }
        super.onDestroy()
    }

    // The hops in the draft store as they change, so a recreated editor reads them back as edited, not as stored.
    private fun storeHops() {
        DataStore.serverProtocol = proxyList.joinToString(",") { it.id.toString() }
    }

    override fun ChainBean.init() {
        DataStore.profileName = name!!
        DataStore.serverProtocol = proxies!!.joinToString(",")
    }

    // From the draft store, which every edit writes: the list on screen may still be loading after a recreation.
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

        runOnDefaultDispatcher {
            configurationAdapter.reload()
        }
    }

    inner class ProxiesAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        // Reads the hops off the main thread and puts them on screen on it, where every edit happens.
        suspend fun reload() {
            val idList = DataStore.serverProtocol.split(",")
                .mapNotNull { it.takeIf { it.isNotBlank() }?.toLong() }
            val profiles = if (idList.isEmpty()) emptyMap() else ProfileManager.getProfiles(idList).associateBy { it.id }
            val hops = idList.mapNotNull { profiles[it] }
            loadGate?.invoke()
            onMainDispatcher {
                proxyList.clear()
                proxyList.addAll(hops)
                notifyDataSetChanged()
                updateHint()
                hopsLoaded.complete(Unit)
            }
        }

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

    // A hop may not be this chain or contain it at any depth: that is the loop the config
    // builder rejects at connect time.
    fun testProfileAllowed(profile: ProxyEntity): Boolean = !chainContains(profile, DataStore.editingId)

    var replacing = 0

    val selectProfileForAdd =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { (resultCode, data) ->
            if (resultCode == Activity.RESULT_OK) {
                pendingHops += runOnDefaultDispatcher {
                    DataStore.dirty = true

                    val profile = ProfileManager.getProfile(
                        data!!.getLongExtra(
                            ProfileSelectActivity.EXTRA_PROFILE_ID,
                            0,
                        ),
                    )!!

                    if (!testProfileAllowed(profile)) {
                        onMainDispatcher {
                            MaterialAlertDialogBuilder(this@ChainSettingsActivity).setTitle(R.string.circular_reference)
                                .setMessage(R.string.circular_reference_sum)
                                .setPositiveButton(android.R.string.ok, null).show()
                        }
                    } else {
                        hopsLoaded.await()
                        onMainDispatcher {
                            if (replacing != 0) {
                                proxyList[replacing - 1] = profile
                                configurationAdapter.notifyItemChanged(replacing)
                            } else {
                                proxyList.add(profile)
                                configurationAdapter.notifyItemInserted(proxyList.size)
                            }
                            storeHops()
                            updateHint()
                        }
                    }
                }
            }
        }

    companion object {
        // Holds the load of the stored hops before they are put on screen, for the order tests.
        @VisibleForTesting
        internal var loadGate: (suspend () -> Unit)? = null
    }

    inner class AddHolder(val binding: LayoutAddEntityBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind() {
            binding.root.setOnClickListener {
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
