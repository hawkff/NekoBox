package xyz.nekobyte.nekobox.ui.profile

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.activity.result.component1
import androidx.activity.result.component2
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.internal.ChainBean
import xyz.nekobyte.nekobox.fmt.internal.chainContains
import xyz.nekobyte.nekobox.fmt.internal.chainHops
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ktx.byteCount
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ui.ProfileSelectActivity
import xyz.nekobyte.nekobox.ui.compose.EditorNote
import xyz.nekobyte.nekobox.ui.compose.EditorSection
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity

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

class ChainSettingsActivity : ProfileEditorActivity<ChainBean>() {

    override fun createEntity() = ChainBean()

    override val schema = R.xml.name_preferences
    override val editorTitle = R.string.chain_settings
    override val draftKeys = setOf(Key.SERVER_PROTOCOL)

    // The hops on screen, made from the draft (DataStore.serverProtocol), the one source of the hops while the editor is
    // open; every edit writes the draft at once, on the main thread.
    val proxyList = mutableStateListOf<ProxyEntity>()

    // The open whose draft this editor edits, kept across a recreation.
    @Volatile
    private var draft = ""

    // The hop a pick replaces (its place, from 1), or 0 to add one; kept across a recreation while the picker is open.
    private var replacing = 0

    private var hint by mutableStateOf("")
    private var hintGeneration = 0

    // Whether the shared draft is still this editor's: no other open has claimed it since (an open claims it before it
    // writes anything into it).
    private fun ownsDraft() = draft == draftOpen && DataStore.editingId == draftId

    override suspend fun saveAndExit() {
        // The draft as this editor owns it, taken on the main thread, where every open claims it and every edit happens;
        // nothing is stored once another open owns it.
        val owned = onMainDispatcher {
            if (ownsDraft()) Triple(DataStore.editingId, DataStore.editingGroup, ChainBean().apply { serialize() }) else null
        } ?: return onMainDispatcher { finish() }
        val (id, group, edited) = owned
        store(id, group) {
            name = edited.name
            proxies = edited.proxies
            initializeDefaultValues()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        draft = savedInstanceState?.getString(DRAFT_OPEN).orEmpty()
        replacing = savedInstanceState?.getInt(REPLACING) ?: 0
        // A fresh open, or one whose process ended (its draft with it), loads the hops again: it claims the draft first.
        if (savedInstanceState?.getString(DRAFT_STORE) != DataStore.profileCacheStoreId) claimDraft()
        super.onCreate(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(DRAFT_OPEN, draft)
        outState.putInt(REPLACING, replacing)
    }

    private fun storeHops() {
        DataStore.serverProtocol = proxyList.joinToString(",") { it.id.toString() }
    }

    // An open claims the draft on the main thread before anything is written into it: from then on an older editor's
    // picked hop or Save leaves it alone.
    private fun claimDraft() = synchronized(draftProfiles) {
        draftProfiles.clear()
        draftHopsUnread = false
        draftId = intent.getLongExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, 0L)
        draftOpen = "$draftId:${++opens}"
        draft = draftOpen
    }

    // An open, off the main thread: the stored hops into the draft, and their profiles into memory to show them, while
    // this open still owns it.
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

    // After the end of the process: the hops picked before it are read too.
    override suspend fun restored() {
        val ids = DataStore.serverProtocol.split(",").mapNotNull { it.trim().toLongOrNull() }
        val missing = synchronized(draftProfiles) { ids.filter { it !in draftProfiles } }
        if (missing.isEmpty()) return
        val profiles = ProfileManager.getProfiles(missing)
        synchronized(draftProfiles) {
            if (draft != draftOpen) return
            if (profiles == null) draftHopsUnread = true else profiles.forEach { draftProfiles[it.id] = it }
        }
    }

    // The draft's hops on screen, from memory, at once. A draft another editor has replaced is gone: the editor closes.
    override fun onReady() {
        val (hops, unread) = synchronized(draftProfiles) {
            if (!ownsDraft()) return finish()
            DataStore.serverProtocol.split(",").mapNotNull { it.trim().toLongOrNull()?.let { id -> draftProfiles[id] } } to draftHopsUnread
        }
        proxyList.clear()
        proxyList.addAll(hops)
        // A hop whose profile was deleted is not shown, and leaves the draft too, all of them included: Save stores the
        // hops on screen. Hops whose profiles could not be read stay in the draft.
        if (!unread) storeHops()
        updateHint()
    }

    override fun ChainBean.serialize() {
        name = DataStore.profileName
        proxies = DataStore.serverProtocol.split(",").mapNotNull { it.trim().toLongOrNull() }
        initializeDefaultValues()
    }

    // Hop order plus the two things chaining does not change by itself: which side resolves destination names and whether
    // UDP survives the exit hop. Only the latest edit may write the hint; an older lookup that finishes late is dropped.
    private fun updateHint() {
        val hops = proxyList.toList()
        val generation = ++hintGeneration
        runOnDefaultDispatcher {
            val text = hintText(hops)
            onMainDispatcher { if (generation == hintGeneration) hint = text }
        }
    }

    private fun hintText(hops: List<ProxyEntity>): String {
        if (hops.isEmpty()) return getString(R.string.chain_hint_empty)
        // The group's front proxy is dialed first and its landing proxy last, as in the config builder; a nested chain is
        // dialed through its own hops.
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

    /** Moves the hop at [from] to [to], places in the list from 0; nothing once another open owns the draft. */
    fun moveHop(from: Int, to: Int) {
        if (saving || !ownsDraft()) return
        proxyList.add(to, proxyList.removeAt(from))
        hopsChanged()
    }

    fun removeHop(index: Int) {
        if (saving || !ownsDraft()) return
        proxyList.removeAt(index)
        hopsChanged()
    }

    private fun hopsChanged() {
        storeHops()
        DataStore.dirty = true
        updateHint()
    }

    // Picks a profile to add as a hop ([place] 0), or to take the hop's place at [place], from 1.
    private fun pick(place: Int, selected: ProxyEntity? = null) = whenReady {
        if (saving) return@whenReady
        replacing = place
        selectProfileForAdd.launch(Intent(this, ProfileSelectActivity::class.java).apply { selected?.let { putExtra(ProfileSelectActivity.EXTRA_SELECTED, it) } })
    }

    @Composable
    override fun Footer() {
        EditorNote(hint, Modifier.padding(top = 16.dp).testTag(CHAIN_HINT))
        EditorSection(stringResource(R.string.chain_hops))
        proxyList.forEachIndexed { index, hop -> Hop(index, hop) }
        TextButton({ pick(0) }, Modifier.padding(top = 4.dp).testTag(CHAIN_ADD)) {
            Icon(painterResource(R.drawable.ic_add), null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.add_profile))
        }
    }

    // A hop: a tap picks another profile in its place; its menu moves or removes it, as do a screen reader's actions.
    @Composable
    private fun Hop(index: Int, hop: ProxyEntity) {
        val last = proxyList.lastIndex
        val up = stringResource(R.string.move_up)
        val down = stringResource(R.string.move_down)
        val remove = stringResource(R.string.chain_hop_remove)
        var menu by remember { mutableStateOf(false) }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable { pick(index + 1, hop) }.testTag(CHAIN_HOP)
                .semantics {
                    customActions = listOfNotNull(
                        CustomAccessibilityAction(up) { moveHop(index, index - 1).let { true } }.takeIf { index > 0 },
                        CustomAccessibilityAction(down) { moveHop(index, index + 1).let { true } }.takeIf { index < last },
                        CustomAccessibilityAction(remove) { removeHop(index).let { true } },
                    )
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text(hop.displayName(), style = MaterialTheme.typography.titleMedium)
                val traffic = if (hop.rx + hop.tx != 0L) " \u00b7 " + stringResource(R.string.traffic, byteCount(hop.tx), byteCount(hop.rx)) else ""
                Text(hop.displayType() + traffic, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            Box {
                IconButton({ menu = true }) { Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.more_options)) }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem({ Text(stringResource(R.string.chain_hop_replace)) }, {
                        menu = false
                        pick(index + 1, hop)
                    })
                    if (index > 0) {
                        DropdownMenuItem({ Text(up) }, {
                            menu = false
                            moveHop(index, index - 1)
                        })
                    }
                    if (index < last) {
                        DropdownMenuItem({ Text(down) }, {
                            menu = false
                            moveHop(index, index + 1)
                        })
                    }
                    DropdownMenuItem({ Text(remove) }, {
                        menu = false
                        removeHop(index)
                    })
                }
            }
        }
    }

    // A picked hop goes into the draft at once, on the main thread, and only while the draft is still this editor's:
    // another open may have claimed it since the picker did.
    val selectProfileForAdd =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { (resultCode, data) ->
            if (resultCode != Activity.RESULT_OK || !ready || !ownsDraft()) return@registerForActivityResult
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
            if (replacing != 0 && replacing <= proxyList.size) {
                proxyList[replacing - 1] = profile
            } else {
                proxyList.add(profile)
            }
            hopsChanged()
        }

    companion object {
        private const val DRAFT_OPEN = "chainDraftOpen"
        private const val REPLACING = "chainReplacing"

        /** Test tags: the hint, each hop, and Add. */
        const val CHAIN_HINT = "chain_hint"
        const val CHAIN_HOP = "chain_hop"
        const val CHAIN_ADD = "chain_add"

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
}
