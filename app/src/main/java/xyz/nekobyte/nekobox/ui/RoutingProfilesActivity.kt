package xyz.nekobyte.nekobox.ui

import android.os.Bundle
import android.widget.EditText
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.RoutingProfiles
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.readTextBounded
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.NekoTheme

/**
 * Routing profiles: saved sets of rules, DNS and split tunneling settings, the user's own and those subscriptions
 * bring. Each row says what switching to it restores, rules only or the settings too, and whether a subscription brought
 * it. A profile's menu switches to it (asking first when it restores settings), renames, exports or removes it; the bar
 * saves the current setup as a profile and imports one from the clipboard or a file.
 */
class RoutingProfilesActivity : ThemedActivity() {
    private companion object {
        // Only between onStart and onStop, so no screen is held after it hides.
        var shown: RoutingProfilesActivity? = null
    }

    // Null until the first read.
    private var profiles by mutableStateOf<List<RoutingProfiles.Profile>?>(null)
    private var loading: Job? = null
    private var pendingExport: RoutingProfiles.Profile? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            NekoTheme {
                NekoScaffold(
                    stringResource(R.string.routing_profiles),
                    {},
                    0.dp,
                    onUp = ::finish,
                    upIcon = R.drawable.ic_close,
                    upDescription = stringResource(R.string.close),
                    liveGlass = false,
                    actions = { glass ->
                        BarButton(R.drawable.ic_note_add, stringResource(R.string.routing_profile_save_current), ::saveCurrent, glass = glass)
                        var open by remember { mutableStateOf(false) }
                        Box {
                            BarButton(R.drawable.ic_more_vert, stringResource(R.string.more_options), { open = true }, glass = glass)
                            DropdownMenu(open, { open = false }) {
                                DropdownMenuItem({ Text(stringResource(R.string.action_import)) }, {
                                    open = false
                                    importText(NekoBox.getClipboardText())
                                })
                                DropdownMenuItem({ Text(stringResource(R.string.action_import_file)) }, {
                                    open = false
                                    importFile.launch("*/*")
                                })
                            }
                        }
                    },
                ) { padding ->
                    // Apply stays in view under the top bar while changes are pending and the VPN runs, as on Split tunneling.
                    val offered = rememberApplyOffered()
                    var barHeight by remember { mutableStateOf(0.dp) }
                    val top = padding.calculateTopPadding()
                    Box(Modifier.fillMaxSize()) {
                        profiles?.let { ProfileList(it, top + if (offered) barHeight else 0.dp, padding.calculateBottomPadding()) }
                        if (offered) {
                            val density = LocalDensity.current
                            ApplyReloadBar(Modifier.padding(top = top).testTag(APPLY_BAR).onSizeChanged { barHeight = with(density) { it.height.toDp() } }) {
                                if (!isFinishing && !isDestroyed) snackbar(R.string.service_failed).show()
                            }
                        }
                    }
                }
            }
        }
    }

    // The list is read whenever the screen shows: a subscription update or an import begun on a screen since rebuilt
    // can have changed it meanwhile.
    override fun onStart() {
        super.onStart()
        shown = this
        reload()
    }

    override fun onStop() {
        if (shown === this) shown = null
        super.onStop()
    }

    // Stored profiles can be megabytes of JSON: they are read off the main thread, and only the latest read shows.
    private fun reload() {
        loading?.cancel()
        loading = lifecycleScope.launch { profiles = withContext(Dispatchers.Default) { RoutingProfiles.list() } }
    }

    @Composable
    private fun ProfileList(profiles: List<RoutingProfiles.Profile>, top: Dp, bottom: Dp) {
        val active = RoutingProfiles.activeId
        LazyColumn(
            Modifier.fillMaxSize().testTag(ROUTING_PROFILES_LIST),
            contentPadding = PaddingValues(top = top, bottom = bottom),
        ) {
            if (profiles.isEmpty()) {
                item {
                    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(stringResource(R.string.routing_profiles_empty), style = MaterialTheme.typography.bodyMedium)
                        FilledTonalButton(::saveCurrent, Modifier.padding(top = 16.dp)) { Text(stringResource(R.string.routing_profile_save_current)) }
                    }
                }
            }
            items(profiles, { it.id }) { ProfileRow(it, it.id == active) }
        }
    }

    // A tap anywhere on the row opens its menu, as the button at its end does.
    @Composable
    private fun ProfileRow(profile: RoutingProfiles.Profile, active: Boolean) {
        var open by remember { mutableStateOf(false) }
        val summary = listOfNotNull(
            pluralStringResource(R.plurals.routing_profile_rules, profile.ruleCount, profile.ruleCount),
            stringResource(if (profile.restoresSettings) R.string.routing_profile_restores_all else R.string.routing_profile_restores_rules),
            stringResource(R.string.routing_profile_from_subscription).takeIf { profile.source.isNotEmpty() },
        ).joinToString(" · ")
        Row(
            Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable { open = true }.padding(start = 16.dp, end = 4.dp).testTag(ROUTING_PROFILE),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text(profile.name, style = MaterialTheme.typography.titleMedium)
                Text(if (active) stringResource(R.string.routing_profile_active, summary) else summary, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            Box {
                IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.more_options)) }
                DropdownMenu(open, { open = false }) {
                    val entries = listOfNotNull(
                        (R.string.routing_profile_switch to { switchTo(profile) }).takeIf { !active },
                        R.string.routing_profile_rename to { rename(profile) },
                        R.string.action_export_clipboard to { copyLink(profile) },
                        R.string.action_export_file to {
                            pendingExport = profile
                            exportFile.launch("routing-${profile.name}.json")
                        },
                        R.string.delete to { confirmDelete(profile) },
                    )
                    for ((text, action) in entries) {
                        DropdownMenuItem({ Text(stringResource(text)) }, {
                            open = false
                            action()
                        })
                    }
                }
            }
        }
    }

    private fun saveCurrent() = askName(getString(R.string.routing_profile_save_current), "") { name ->
        runOnDefaultDispatcher {
            RoutingProfiles.saveLiveAs(name)
            onMainDispatcher { shown?.reload() }
        }
    }

    private val importFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri ?: return@registerForActivityResult
        runOnDefaultDispatcher {
            val text = try {
                contentResolver.openInputStream(uri)?.use { it.readTextBounded() }
            } catch (e: Exception) {
                Logs.w(e)
                null
            }
            onMainDispatcher { importText(text.orEmpty()) }
        }
    }

    // Accepts export JSON, sn://routing/ links and Happ/INCY routing profiles alike. Replacing one
    // of the user's profiles (and applying it live when that profile is active), or importing a
    // provider profile with settings it cannot apply, needs a confirmation first.
    // The parse runs off the main thread and outlives a rebuilt screen, so an import that needs no answer still lands.
    private fun importText(text: String) = runOnDefaultDispatcher {
        val candidate = RoutingProfiles.parse(text)
        val replaced = candidate?.let(RoutingProfiles::replacementFor)
        onMainDispatcher { offerImport(candidate, replaced) }
    }

    private fun offerImport(candidate: RoutingProfiles.Profile?, replaced: RoutingProfiles.Profile?) {
        if (candidate != null && replaced == null && candidate.notes.isEmpty()) {
            store(candidate)
            return
        }
        // A screen that is closing cannot show the outcome or ask.
        if (isFinishing || isDestroyed) return
        if (candidate == null) {
            snackbar(R.string.routing_profile_import_invalid).show()
            return
        }
        val message = listOfNotNull(
            replaced?.let {
                getString(
                    if (it.id == RoutingProfiles.activeId) R.string.routing_profile_replace_active_message else R.string.routing_profile_replace_message,
                    it.name,
                )
            },
            candidate.notes.takeIf { it.isNotEmpty() }?.let {
                getString(R.string.routing_profile_not_applied, candidate.name, it.joinToString(", "))
            },
        ).joinToString("\n\n")
        MaterialAlertDialogBuilder(this@RoutingProfilesActivity)
            .setTitle(R.string.confirm)
            .setMessage(message)
            .setPositiveButton(R.string.yes) { _, _ -> store(candidate) }
            .setNegativeButton(R.string.no, null)
            .show()
    }

    private fun store(candidate: RoutingProfiles.Profile) {
        runOnDefaultDispatcher {
            val stored = runCatching { RoutingProfiles.store(candidate) }.onFailure { Logs.w(it) }.getOrNull()
            onMainDispatcher {
                if (stored?.id == RoutingProfiles.activeId) ServiceReload.changed()
                // The screen showing now, which an import that outlived its own screen reaches too.
                shown?.reload()
            }
        }
    }

    private val exportFile = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val profile = pendingExport ?: return@registerForActivityResult
        pendingExport = null
        uri ?: return@registerForActivityResult
        runOnDefaultDispatcher {
            try {
                val current = RoutingProfiles.exportable(profile.id) ?: profile
                contentResolver.openOutputStream(uri)?.bufferedWriter()?.use {
                    it.write(current.toExportJson().toString(2))
                }
            } catch (e: Exception) {
                onMainDispatcher { snackbar(e.readableMessage).show() }
            }
        }
    }

    private fun askName(title: String, current: String, onName: (String) -> Unit) {
        val input = EditText(this).apply { setText(current) }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                input.text.toString().trim().takeIf { it.isNotEmpty() }?.let(onName)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // Settings the profile saved replace the current ones: that is asked first; rules alone switch at once.
    private fun switchTo(profile: RoutingProfiles.Profile) {
        if (!profile.restoresSettings) return switchNow(profile)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routing_profile_switch)
            .setMessage(getString(R.string.routing_profile_switch_settings_message, profile.name))
            .setPositiveButton(R.string.routing_profile_switch) { _, _ -> switchNow(profile) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun switchNow(profile: RoutingProfiles.Profile) {
        runOnDefaultDispatcher {
            RoutingProfiles.switchTo(profile.id)
            ServiceReload.changed()
            onMainDispatcher { shown?.reload() }
        }
    }

    private fun rename(profile: RoutingProfiles.Profile) = askName(getString(R.string.routing_profile_rename), profile.name) { name ->
        runOnDefaultDispatcher {
            RoutingProfiles.rename(profile.id, name)
            onMainDispatcher { shown?.reload() }
        }
    }

    private fun copyLink(profile: RoutingProfiles.Profile) = runOnDefaultDispatcher {
        val link = (RoutingProfiles.exportable(profile.id) ?: profile).toLink()
        onMainDispatcher {
            snackbar(if (NekoBox.trySetPrimaryClip(link)) R.string.action_export_msg else R.string.action_export_err).show()
        }
    }

    private fun confirmDelete(profile: RoutingProfiles.Profile) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.confirm)
            .setMessage(getString(R.string.routing_profile_delete_message, profile.name))
            .setPositiveButton(R.string.yes) { _, _ ->
                runOnDefaultDispatcher {
                    RoutingProfiles.delete(profile.id)
                    onMainDispatcher { shown?.reload() }
                }
            }
            .setNegativeButton(R.string.no, null)
            .show()
    }
}

/** Test tags of Routing profiles: the list and each profile's row. */
const val ROUTING_PROFILES_LIST = "routing_profiles_list"
const val ROUTING_PROFILE = "routing_profile"
