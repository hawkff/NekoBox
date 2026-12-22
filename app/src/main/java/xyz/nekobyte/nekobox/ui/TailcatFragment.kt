package xyz.nekobyte.nekobox.ui

import android.content.Intent
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.proto.tailcatLabel
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatIngest
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatTools
import xyz.nekobyte.nekobox.group.RawUpdater
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.SubscriptionFoundException
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.launchCustomTab
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.readTextBounded
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ktx.showAllowingStateLoss
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.LOADED_IN
import xyz.nekobyte.nekobox.ui.compose.LOADED_OUT
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.profile.TailcatSettingsActivity
import xyz.nekobyte.nekobox.widget.QRCodeDialog

/**
 * Tailcat: one card per Tailcat profile with what it is set to (its apps, this device's key, the exit node) and, apart
 * from that, what the running service reports about it. Its own imports land here, and so do those of Home, links and
 * the scanner when they bring a Tailcat profile.
 */
class TailcatFragment : ComposeToolbarFragment() {
    override val title = R.string.action_tailcat

    private var adding by mutableStateOf(false)

    // The one app picker open from a card: the profile it was opened for (0: none) and its settings as the card showed
    // them. The picked list comes back in the picker's result.
    private var appsOf = 0L
    private var appsGroup = 0L
    private var appsFrom: ByteArray? = null

    private val pickApps = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { savePickedApps(it.data?.getStringExtra(AppPickerActivity.EXTRA_PACKAGES)) }

    private val importFile = registerForActivityResult(ActivityResultContracts.GetContent()) { file ->
        if (file != null) {
            import {
                val name = requireContext().contentResolver.query(file, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
                RawUpdater.parseRaw(requireContext().contentResolver.openInputStream(file)!!.use { it.readTextBounded() }, name.orEmpty())
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.let {
            appsFrom = it.getByteArray(APPS_FROM)
            appsOf = if (appsFrom == null) 0L else it.getLong(APPS_OF)
            appsGroup = it.getLong(APPS_GROUP)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(APPS_OF, appsOf)
        outState.putLong(APPS_GROUP, appsGroup)
        outState.putByteArray(APPS_FROM, appsFrom)
    }

    @Composable
    override fun Screen(bottomRoom: Dp) = NekoScaffold(
        stringResource(title),
        ::openDrawer,
        bottomRoom,
        actions = { glass -> BarButton(R.drawable.ic_add, stringResource(R.string.add), { adding = true }, glass = glass) },
    ) { Content(it) }

    @Composable
    private fun Content(padding: PaddingValues) {
        val cards by remember {
            ProfileDatabase.proxyDao.observeByType(ProxyEntity.TYPE_TAILCAT).map { profiles -> profiles.mapNotNull(::cardOf) }.flowOn(Dispatchers.Default)
        }.collectAsState(null)
        val reasons by TailcatRowStates.flow.collectAsState()
        val state by (requireActivity() as MainActivity).serviceStates.collectAsState()
        TailcatScreen(padding, cards, state.connected, reasons, ::onEvent)
        if (adding) {
            AddSheet({ adding = false }, ::onEvent)
        }
    }

    // The name is shown as the notification shows it: a pasted address or key in it never reaches the screen.
    private fun cardOf(profile: ProxyEntity): TailcatCard? {
        val bean = profile.requireBean() as? TailcatBean ?: return null
        return TailcatCard(profile.id, profile.groupId, bean.digest().toHexString(), tailcatLabel(profile), bean.apps.orEmpty(), bean.clientPublicKey.orEmpty(), bean.exitNode == true)
    }

    private fun onEvent(event: TailcatEvent) {
        when (event) {
            is TailcatEvent.Edit -> startActivity(Intent(requireContext(), TailcatSettingsActivity::class.java).putExtra(ProfileEditorActivity.EXTRA_PROFILE_ID, event.id))
            is TailcatEvent.Apps -> pickApps(event.card)
            is TailcatEvent.Key -> if (event.card.publicKey.isEmpty()) createKey(event.card) else copyKey(event.card.publicKey)
            is TailcatEvent.CopyAddress -> shareAddress(event.card) { if (NekoBox.trySetPrimaryClip(it, sensitive = true)) say(getString(R.string.tailcat_address_copied)) }
            is TailcatEvent.ShowCode -> shareAddress(event.card) { QRCodeDialog(it, event.card.name, secure = true).showAllowingStateLoss(childFragmentManager) }
            is TailcatEvent.Remove -> confirmRemove(event.card)
            TailcatEvent.Add -> adding = true
            TailcatEvent.Scan -> startActivity(Intent(requireContext(), ScannerActivity::class.java))
            TailcatEvent.Paste -> NekoBox.getClipboardText().let { text -> import { RawUpdater.parseRaw(text) } }
            TailcatEvent.File -> startFilesForResult(importFile, "*/*")
            TailcatEvent.Manual -> startActivity(Intent(requireContext(), TailcatSettingsActivity::class.java))
            TailcatEvent.Guide -> requireContext().launchCustomTab(GUIDE)
        }
    }

    private fun copyKey(publicKey: String) {
        if (NekoBox.trySetPrimaryClip(publicKey)) say(getString(R.string.tailcat_key_copied))
    }

    private fun say(text: String) {
        (activity as? ThemedActivity)?.snackbar(text)?.show()
    }

    // Whoever gets the address can connect to the computer: it is shared only after the user says so, and only the
    // profile the card showed. A restore meanwhile can put another profile, of any kind, under its id.
    private fun shareAddress(card: TailcatCard, share: (address: String) -> Unit) {
        MaterialAlertDialogBuilder(requireContext())
            .setMessage(R.string.tailcat_share_confirm)
            .setPositiveButton(R.string.share) { _, _ ->
                lifecycleScope.launch {
                    val address = withContext(Dispatchers.IO) {
                        ProfileDatabase.proxyDao.getById(card.id)?.takeIf { it.groupId == card.groupId && (it.requireBean() as? TailcatBean)?.digest()?.toHexString() == card.digest }?.toStdLink()
                    }
                    if (address == null) say(getString(R.string.tailcat_changed_target)) else share(address)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmRemove(card: TailcatCard) {
        MaterialAlertDialogBuilder(requireContext())
            .setMessage(getString(R.string.tailcat_remove_confirm, card.name))
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    val removed = withContext(Dispatchers.IO) { ProfileManager.deleteTailcatIfUnchanged(card.id, card.groupId, card.digest.hexToByteArray()) }
                    if (!removed) say(getString(R.string.tailcat_changed_target))
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Stores what [parse] finds, its Tailcat profiles only: other kinds of profile are imported on Home. */
    private fun import(parse: suspend () -> List<Any>?) {
        lifecycleScope.launch {
            val message = withContext(Dispatchers.Default) {
                try {
                    val found = parse().orEmpty().filterIsInstance<TailcatBean>()
                    if (found.isEmpty()) return@withContext getString(R.string.tailcat_none_found)
                    val group = DataStore.selectedGroupForImport()
                    var refusal: String? = null
                    storeOrExplain({ refusal = it }) {
                        ProfileManager.createProfiles(group, found)
                        resources.getQuantityString(R.plurals.added_to, found.size, found.size, ProfileDatabase.groupDao.getById(group)?.displayName().orEmpty())
                    } ?: refusal
                } catch (_: SubscriptionFoundException) {
                    // A subscription link is not an address: Home imports it.
                    getString(R.string.tailcat_none_found)
                } catch (e: TailcatIngest.Refused) {
                    // Its own words, which never repeat an address or a key.
                    e.message
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A provider's read error, or a parser's, can name the file or repeat what it holds: neither is shown
                    // or logged.
                    Logs.w("Tailcat import failed: ${e.javaClass.name}")
                    getString(R.string.action_import_err)
                }
            }
            if (message != null) say(message)
        }
    }

    private fun pickApps(card: TailcatCard) {
        if (appsOf != 0L) return
        appsOf = card.id
        appsGroup = card.groupId
        appsFrom = card.digest.hexToByteArray()
        pickApps.launch(AppPickerActivity.intent(requireContext(), card.apps.joinToString("\n"), appsOnly = true))
    }

    // [picked]: the picker's list, null when nothing was picked. Stored only into the profile the picker was opened for,
    // while it is as the card showed it.
    private fun savePickedApps(picked: String?) {
        val id = appsOf
        val from = appsFrom
        appsOf = 0L
        appsFrom = null
        if (picked == null || from == null) return
        val apps = picked.split('\n').filter { it.isNotBlank() }
        store(id, appsGroup) { stored -> if (stored.apps.orEmpty() == apps) null else from to stored.clone().apply { this.apps = apps } }
    }

    // Into the profile as the card showed it, keyless: a change while the key was made is not approved by this tap.
    private fun createKey(card: TailcatCard) {
        lifecycleScope.launch {
            val pair = try {
                TailcatTools.generateKey()
            } catch (_: TailcatTools.Unavailable) {
                return@launch say(getString(R.string.tailcat_unavailable))
            } catch (_: TailcatTools.Failed) {
                return@launch say(getString(R.string.tailcat_check_failed))
            }
            store(card.id, card.groupId) { stored ->
                if (!stored.clientPublicKey.isNullOrEmpty()) {
                    null
                } else {
                    card.digest.hexToByteArray() to stored.clone().apply {
                        clientPrivateKey = pair.privateKey
                        clientPublicKey = pair.publicKey
                    }
                }
            }
        }
    }

    /**
     * Writes the change [edit] makes to the stored profile [id] (the settings it started from, and the edited copy; null
     * for no change), unless the profile changed or left [groupId] since; as the editor does, a running VPN is told to reconnect. Not
     * tied to this screen: a write the user asked for finishes even when the screen is rebuilt meanwhile.
     */
    private fun store(id: Long, groupId: Long, edit: (stored: TailcatBean) -> Pair<ByteArray, TailcatBean>?) {
        runOnDefaultDispatcher {
            val stored = ProfileDatabase.proxyDao.getById(id)?.requireBean() as? TailcatBean ?: return@runOnDefaultDispatcher
            val (from, edited) = edit(stored) ?: return@runOnDefaultDispatcher
            val message = try {
                when {
                    !ProfileManager.updateTailcatIfUnchanged(id, from, edited, groupId) -> app.getString(R.string.tailcat_changed_meanwhile)
                    DataStore.serviceState.started -> app.getString(R.string.tailcat_reload)
                    else -> null
                }
            } catch (e: TailcatIngest.Refused) {
                e.message
            }
            if (message != null) onMainDispatcher { say(message) }
        }
    }

    companion object {
        /** Opens MainActivity on this screen, as a scan that brought a Tailcat profile does. */
        const val ACTION_OPEN = "xyz.nekobyte.nekobox.action.OPEN_TAILCAT"

        const val GUIDE = "https://github.com/hawkff/NekoBox/blob/main/TAILCAT.md"

        private const val APPS_OF = "tailcatAppsOf"
        private const val APPS_FROM = "tailcatAppsFrom"
        private const val APPS_GROUP = "tailcatAppsGroup"
    }
}

/**
 * A Tailcat profile as its card shows it: what it is set to, and the digest of its settings, which actions confirmed on
 * the card are checked against. The address and the private key stay out.
 */
@Immutable
data class TailcatCard(val id: Long, val groupId: Long, val digest: String, val name: String, val apps: List<String>, val publicKey: String, val exitNode: Boolean)

/** What the Tailcat screen asks its host to do. */
sealed interface TailcatEvent {
    data class Edit(val id: Long) : TailcatEvent
    data class Apps(val card: TailcatCard) : TailcatEvent
    data class Key(val card: TailcatCard) : TailcatEvent
    data class CopyAddress(val card: TailcatCard) : TailcatEvent
    data class ShowCode(val card: TailcatCard) : TailcatEvent
    data class Remove(val card: TailcatCard) : TailcatEvent
    data object Add : TailcatEvent
    data object Scan : TailcatEvent
    data object Paste : TailcatEvent
    data object File : TailcatEvent
    data object Manual : TailcatEvent
    data object Guide : TailcatEvent
}

/**
 * The Tailcat screen: [cards] (null while they load), or a short explanation when there are none; and a link to the
 * setup guide. [vpnOn] and [reasons] (profile id -> why it serves no app, as the service reports it) make each card's
 * state line, kept apart from what the profile is set to.
 */
@Composable
fun TailcatScreen(padding: PaddingValues, cards: List<TailcatCard>?, vpnOn: Boolean, reasons: Map<Long, String>, onEvent: (TailcatEvent) -> Unit) {
    AnimatedVisibility(cards != null, enter = LOADED_IN, exit = LOADED_OUT) { cards?.let { TailcatCards(padding, it, vpnOn, reasons, onEvent) } }
}

@Composable
private fun TailcatCards(padding: PaddingValues, cards: List<TailcatCard>, vpnOn: Boolean, reasons: Map<Long, String>, onEvent: (TailcatEvent) -> Unit) {
    LazyColumn(
        Modifier.fillMaxSize().testTag(TAILCAT_LIST),
        contentPadding = PaddingValues(start = 16.dp, top = padding.calculateTopPadding() + 8.dp, end = 16.dp, bottom = padding.calculateBottomPadding() + 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (cards.isEmpty()) {
            item {
                Column(Modifier.fillMaxWidth().padding(top = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.tailcat_empty), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.tailcat_intro),
                        Modifier.padding(top = 8.dp, start = 8.dp, end = 8.dp),
                        MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                    )
                    FilledTonalButton({ onEvent(TailcatEvent.Add) }, Modifier.padding(top = 16.dp)) { Text(stringResource(R.string.add)) }
                }
            }
        }
        items(cards, key = { it.id }) { TailcatProfileCard(it, vpnOn, reasons[it.id], Modifier.animateItem(), onEvent) }
        item(key = "guide") {
            Box(Modifier.animateItem().fillMaxWidth(), contentAlignment = Alignment.Center) {
                val guide = stringResource(R.string.tailcat_guide)
                val opens = stringResource(R.string.about_opens_browser, guide)
                TextButton({ onEvent(TailcatEvent.Guide) }, Modifier.semantics { contentDescription = opens }) {
                    Text(guide)
                    Spacer(Modifier.size(4.dp))
                    Icon(painterResource(R.drawable.ic_open_in_new), null, Modifier.size(ButtonDefaults.IconSize))
                }
            }
        }
    }
}

@Composable
private fun TailcatProfileCard(card: TailcatCard, vpnOn: Boolean, reason: String?, modifier: Modifier, onEvent: (TailcatEvent) -> Unit) {
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    OutlinedCard({ onEvent(TailcatEvent.Edit(card.id)) }, modifier.fillMaxWidth().testTag(TAILCAT_CARD), shape = RoundedCornerShape(16.dp)) {
        Row(Modifier.padding(start = 16.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(card.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            CardMenu(card, onEvent)
        }
        // What the running service reports, apart from what the profile is set to. A problem has an icon and the
        // error color; without the VPN there is nothing to report.
        Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (vpnOn && reason != null) {
                Icon(painterResource(R.drawable.ic_warning), null, Modifier.padding(end = 8.dp).size(18.dp), MaterialTheme.colorScheme.error)
            }
            Text(
                when {
                    !vpnOn -> stringResource(R.string.tailcat_vpn_off)
                    reason != null -> reason
                    else -> stringResource(R.string.tailcat_no_problem)
                },
                Modifier.testTag(TAILCAT_STATE),
                if (vpnOn && reason != null) MaterialTheme.colorScheme.error else secondary,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        CardRow(R.drawable.ic_apps, { onEvent(TailcatEvent.Apps(card)) }, stringResource(R.string.select_apps)) {
            Text(
                if (card.apps.isEmpty()) stringResource(R.string.tailcat_apps_none) else pluralStringResource(R.plurals.route_words_apps, card.apps.size, card.apps.size),
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
            )
            for (app in card.apps.take(4)) AppIcon(app)
        }
        CardRow(R.drawable.ic_vpn_key, { onEvent(TailcatEvent.Key(card)) }, stringResource(if (card.publicKey.isEmpty()) R.string.tailcat_key_create else R.string.tailcat_key_copy)) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(if (card.publicKey.isEmpty()) R.string.tailcat_key_create else R.string.tailcat_key), style = MaterialTheme.typography.bodyMedium)
                if (card.publicKey.isNotEmpty()) Text(card.publicKey, color = secondary, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            }
        }
        CardRow(R.drawable.ic_public, null) {
            Text(stringResource(if (card.exitNode) R.string.tailcat_exit_node_on else R.string.tailcat_exit_node_off), style = MaterialTheme.typography.bodyMedium)
        }
        Spacer(Modifier.size(8.dp))
    }
}

@Composable
private fun CardMenu(card: TailcatCard, onEvent: (TailcatEvent) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.more_options)) }
        DropdownMenu(open, { open = false }) {
            fun pick(event: TailcatEvent) {
                open = false
                onEvent(event)
            }
            DropdownMenuItem({ Text(stringResource(R.string.tailcat_copy_address)) }, { pick(TailcatEvent.CopyAddress(card)) })
            DropdownMenuItem({ Text(stringResource(R.string.share_qr_nfc)) }, { pick(TailcatEvent.ShowCode(card)) })
            DropdownMenuItem({ Text(stringResource(R.string.delete)) }, { pick(TailcatEvent.Remove(card)) })
        }
    }
}

/** A line of a card: an icon, then [content]; with [onClick], a 48 dp target of its own that TalkBack names [onClickLabel]. */
@Composable
private fun CardRow(icon: Int, onClick: (() -> Unit)?, onClickLabel: String? = null, content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).then(if (onClick != null) Modifier.clickable(onClickLabel = onClickLabel, onClick = onClick) else Modifier).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(icon), null, Modifier.size(20.dp), MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        content()
    }
}

/** An installed app's icon, once read, with its name for TalkBack; nothing for a package that is not installed. */
@Composable
private fun AppIcon(packageName: String) {
    val context = LocalContext.current
    val size = with(LocalDensity.current) { 24.dp.roundToPx() }
    val app by produceState<Pair<ImageBitmap, String>?>(null, packageName) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val info = context.packageManager.getApplicationInfo(packageName, 0)
                info.loadIcon(context.packageManager).toBitmap(size, size).asImageBitmap() to info.loadLabel(context.packageManager).toString()
            }.getOrNull()
        }
    }
    app?.let { (icon, label) -> Image(icon, label, Modifier.padding(start = 4.dp).size(24.dp)) }
}

/** The ways to add a Tailcat profile: a tap picks one at once, and the sheet slides away meanwhile. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddSheet(onDismiss: () -> Unit, onPick: (TailcatEvent) -> Unit) {
    val sheet = rememberModalBottomSheetState()
    val scope = rememberCoroutineScope()
    var picked by remember { mutableStateOf(false) }
    fun pick(event: TailcatEvent) {
        if (picked) return
        picked = true
        onPick(event)
        scope.launch { sheet.hide() }.invokeOnCompletion { onDismiss() }
    }
    ModalBottomSheet(onDismiss, sheetState = sheet) {
        Column(Modifier.navigationBarsPadding().padding(bottom = 8.dp)) {
            for ((label, event) in listOf(
                R.string.add_profile_methods_scan_qr_code to TailcatEvent.Scan,
                R.string.action_import to TailcatEvent.Paste,
                R.string.action_import_file to TailcatEvent.File,
                R.string.add_profile_methods_manual_settings to TailcatEvent.Manual,
            )) {
                ListItem({ Text(stringResource(label)) }, Modifier.clickable { pick(event) }, colors = ListItemDefaults.colors(containerColor = Color.Transparent))
            }
        }
    }
}

/** Test tags: the list, each profile's card and its state line. */
const val TAILCAT_LIST = "tailcat_list"
const val TAILCAT_CARD = "tailcat_card"
const val TAILCAT_STATE = "tailcat_state"
