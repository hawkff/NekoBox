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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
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
import kotlinx.coroutines.withContext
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
import xyz.nekobyte.nekobox.ui.ProfileSelectActivity
import xyz.nekobyte.nekobox.ui.compose.EditorNote
import xyz.nekobyte.nekobox.ui.compose.EditorSection
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.ProfileField
import xyz.nekobyte.nekobox.ui.compose.textField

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

/**
 * A chain: its name, and its hops, the profiles a connection goes through in order. The hops are a field of the draft
 * no schema row shows ([HOPS], the profile ids); the form lists them after the name with the order, DNS and UDP hint.
 */
class ChainSettingsActivity : ProfileEditorActivity<ChainBean>(R.xml.name_preferences) {

    override fun createBean() = ChainBean()

    override val editorTitle = R.string.chain_settings

    override fun fields(bean: ChainBean) = listOf(
        textField(Key.PROFILE_NAME, ChainBean::name),
        ProfileField<ChainBean>(HOPS, { it.proxies.orEmpty().joinToString(",") }, { chain, text -> chain.proxies = ids(text) }),
    )

    override fun sentence(values: Map<String, String>): String? = null

    // The hops' profiles read so far, by id, to show them.
    private val profiles = mutableStateMapOf<Long, ProxyEntity>()

    // The hop a pick replaces (its place, from 1), or 0 to add one; kept across a recreation while the picker is open.
    private var replacing = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        replacing = savedInstanceState?.getInt(REPLACING) ?: 0
        super.onCreate(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(REPLACING, replacing)
    }

    // The hops' profiles are read once the draft shows. A hop whose profile was deleted is not shown, and leaves the
    // draft: Save stores the hops on screen.
    // Read once the draft shows (restored, it may hold hops picked before). A pick, Back or Save that comes meanwhile
    // waits for the lookup.
    override fun loaded(bean: ChainBean) = holdingQueue { readHops() }

    // The hops whose profiles are gone leave the draft as it is now; nothing else in it changes.
    private suspend fun readHops() {
        hopsGate?.invoke()
        val asked = hops()
        val read = withContext(Dispatchers.IO) { ProfileManager.getProfiles(asked) } ?: return
        read.forEach { profiles[it.id] = it }
        val gone = asked.filter { it !in profiles }.toSet()
        if (gone.isNotEmpty()) setHops(hops().filter { it !in gone })
    }

    /** The hops as the draft holds them. */
    fun hops() = ids(value(HOPS).orEmpty())

    /** Moves the hop at [from] to [to], places in the list from 0. */
    fun moveHop(from: Int, to: Int) = if (saveRunning) Unit else setHops(hops().toMutableList().apply { add(to, removeAt(from)) })

    fun removeHop(index: Int) = if (saveRunning) Unit else setHops(hops().toMutableList().apply { removeAt(index) })

    private fun setHops(hops: List<Long>) = edit(HOPS, hops.joinToString(","))

    // Picks a profile to add as a hop ([place] 0), or to take the hop's place at [place], from 1.
    private fun pick(place: Int, selected: ProxyEntity? = null) {
        if (!ready || saveRunning) return
        replacing = place
        selectProfileForAdd.launch(Intent(this, ProfileSelectActivity::class.java).apply { selected?.let { putExtra(ProfileSelectActivity.EXTRA_SELECTED, it) } })
    }

    // Hop order plus the two things chaining does not change by itself: which side resolves destination names and whether
    // UDP survives the exit hop.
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

    @Composable
    override fun Footer(values: Map<String, String>) {
        val hops = ids(values[HOPS].orEmpty()).mapNotNull { profiles[it] }
        var hint by remember { mutableStateOf("") }
        LaunchedEffect(hops) { hint = withContext(Dispatchers.IO) { hintText(hops) } }
        EditorNote(hint, Modifier.padding(top = 16.dp).testTag(CHAIN_HINT))
        EditorSection(stringResource(R.string.chain_hops))
        hops.forEachIndexed { index, hop -> key(index, hop.id) { Hop(index, hop, hops.lastIndex) } }
        TextButton({ pick(0) }, Modifier.padding(top = 4.dp).testTag(CHAIN_ADD), enabled = !saveRunning) {
            Icon(painterResource(R.drawable.ic_add), null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.add_profile))
        }
    }

    // A hop: a tap picks another profile in its place; its menu moves or removes it, as do a screen reader's actions.
    @Composable
    private fun Hop(index: Int, hop: ProxyEntity, last: Int) {
        val up = stringResource(R.string.move_up)
        val down = stringResource(R.string.move_down)
        val remove = stringResource(R.string.chain_hop_remove)
        var menu by remember { mutableStateOf(false) }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(enabled = !saveRunning) { pick(index + 1, hop) }.testTag(CHAIN_HOP)
                .semantics {
                    // None while a save runs: the hops take no change then.
                    customActions = if (saveRunning) {
                        emptyList()
                    } else {
                        listOfNotNull(
                            CustomAccessibilityAction(up) { moveHop(index, index - 1).let { true } }.takeIf { index > 0 },
                            CustomAccessibilityAction(down) { moveHop(index, index + 1).let { true } }.takeIf { index < last },
                            CustomAccessibilityAction(remove) { removeHop(index).let { true } },
                        )
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text(hop.displayName(), style = MaterialTheme.typography.titleMedium)
                val traffic = if (hop.rx + hop.tx != 0L) " \u00b7 " + stringResource(R.string.traffic, byteCount(hop.tx), byteCount(hop.rx)) else ""
                Text(hop.displayType() + traffic, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            Box {
                IconButton({ menu = true }, enabled = !saveRunning) { Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.more_options)) }
                DropdownMenu(menu && !saveRunning, { menu = false }) {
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

    // A picked hop goes into the draft, at once or, when the screen was rebuilt meanwhile, once its draft shows.
    val selectProfileForAdd =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { (resultCode, data) ->
            if (resultCode != Activity.RESULT_OK) return@registerForActivityResult
            val id = data?.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0L) ?: return@registerForActivityResult
            afterLoad { picked(id) }
        }

    private fun picked(id: Long) {
        // shortcut: reads on the main thread, bounded by the chain's nesting depth; move off-thread with a pending-pick state if deep chains cause ANRs.
        // A hop may not be this chain or contain it at any depth: that is the loop the config builder rejects.
        val (profile, allowed) = runBlocking(Dispatchers.IO) { ProfileManager.getProfile(id)?.let { it to !chainContains(it, editingId) } } ?: return
        if (!allowed) {
            MaterialAlertDialogBuilder(this).setTitle(R.string.circular_reference)
                .setMessage(R.string.circular_reference_sum)
                .setPositiveButton(android.R.string.ok, null).show()
            return
        }
        profiles[profile.id] = profile
        val hops = hops().toMutableList()
        if (replacing in 1..hops.size) hops[replacing - 1] = profile.id else hops += profile.id
        setHops(hops)
    }

    companion object {
        private const val REPLACING = "chainReplacing"

        /** The draft's key of the hops, the profile ids in order. */
        const val HOPS = "chainHops"

        /** Test tags: the hint, each hop, and Add. */
        const val CHAIN_HINT = "chain_hint"
        const val CHAIN_HOP = "chain_hop"
        const val CHAIN_ADD = "chain_add"

        /** Tests: runs before the hops' profiles are read, to hold the lookup back. */
        @androidx.annotation.VisibleForTesting
        internal var hopsGate: (suspend () -> Unit)? = null

        private fun ids(text: String) = text.split(",").mapNotNull { it.trim().toLongOrNull() }
    }
}
