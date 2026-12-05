package xyz.nekobyte.nekobox.ui

import android.provider.DocumentsContract
import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.NekoDialog

/** What the Backup screen asks its host to do. */
internal sealed interface BackupEvent {
    data class Export(val sections: BackupSections) : BackupEvent
    data class Share(val sections: BackupSections) : BackupEvent
    data object Import : BackupEvent
    data class RestoreFrom(val copy: RestoreCopy) : BackupEvent
    data class AutoBackup(val on: Boolean) : BackupEvent
    data object BackUpNow : BackupEvent
    data object ChooseFolder : BackupEvent
    data object Keep : BackupEvent
    data object ChangePassword : BackupEvent
    data object WebDAVUpload : BackupEvent
    data object WebDAVRestore : BackupEvent
    data object WebDAVSettings : BackupEvent
}

/**
 * The Backup screen: the local backup (the [sections] to include, Export, Share, Import, and the [copies] made before a
 * restore), automatic backups ([autoBackup] null while they are off) and WebDAV.
 */
@Composable
internal fun BackupScreen(padding: PaddingValues, sections: BackupSections, onSections: (BackupSections) -> Unit, copies: List<RestoreCopy>, autoBackup: AutoBackupStatus?, onEvent: (BackupEvent) -> Unit) {
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag(BACKUP_SCREEN)
            .padding(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding()).padding(8.dp),
    ) {
        BackupCard(stringResource(R.string.backup_local)) {
            CheckRow(stringResource(R.string.backup_groups_and_configurations), sections.profiles, Modifier.padding(top = 8.dp)) { onSections(sections.copy(profiles = it)) }
            CheckRow(stringResource(R.string.backup_rules), sections.rules) { onSections(sections.copy(rules = it)) }
            CheckRow(stringResource(R.string.backup_settings), sections.settings) { onSections(sections.copy(settings = it)) }
            Text(stringResource(R.string.backup_summary), Modifier.padding(top = 8.dp), secondary, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(8.dp))
            // One action leads: making a backup. Sharing it is the alternative; importing restores.
            Button({ onEvent(BackupEvent.Export(sections)) }, WIDE, shape = BUTTON) { Text(stringResource(R.string.action_export_file)) }
            FilledTonalButton({ onEvent(BackupEvent.Share(sections)) }, WIDE, shape = BUTTON) { Text(stringResource(R.string.share)) }
            OutlinedButton({ onEvent(BackupEvent.Import) }, WIDE, shape = BUTTON) { Text(stringResource(R.string.action_import_file)) }
            if (copies.isNotEmpty()) {
                Text(stringResource(R.string.restore_copies), Modifier.padding(top = 16.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.restore_copies_summary), Modifier.padding(top = 4.dp, bottom = 4.dp), secondary, style = MaterialTheme.typography.bodyMedium)
                val context = LocalContext.current
                for (copy in copies) {
                    val made = stringResource(R.string.restore_copy_made, DateUtils.formatDateTime(context, copy.time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME))
                    OutlinedButton({ onEvent(BackupEvent.RestoreFrom(copy)) }, WIDE, shape = BUTTON) { Text(made) }
                }
            }
        }

        // Off until turned on; then a folder, the newest N kept, the password and the last result.
        BackupCard(stringResource(R.string.auto_backup)) {
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 48.dp).toggleable(autoBackup != null, role = Role.Switch) { onEvent(BackupEvent.AutoBackup(it)) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.auto_backup_switch), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.width(16.dp))
                Switch(autoBackup != null, null)
            }
            Text(stringResource(R.string.auto_backup_summary), color = secondary, style = MaterialTheme.typography.bodyMedium)
            if (autoBackup != null) {
                Text(
                    autoBackupStatus(autoBackup),
                    Modifier.padding(top = 8.dp, bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    if (autoBackup.failure != null) MaterialTheme.colorScheme.error else secondary,
                    style = MaterialTheme.typography.bodyMedium,
                )
                FilledTonalButton({ onEvent(BackupEvent.BackUpNow) }, WIDE, shape = BUTTON) { Text(stringResource(R.string.auto_backup_now)) }
                OutlinedButton({ onEvent(BackupEvent.ChooseFolder) }, WIDE, shape = BUTTON) { Text(stringResource(R.string.auto_backup_folder)) }
                OutlinedButton({ onEvent(BackupEvent.Keep) }, WIDE, shape = BUTTON) { Text(pluralStringResource(R.plurals.auto_backup_keep, autoBackup.keep, autoBackup.keep)) }
                OutlinedButton({ onEvent(BackupEvent.ChangePassword) }, WIDE, shape = BUTTON) { Text(stringResource(R.string.auto_backup_password)) }
            }
        }

        BackupCard(stringResource(R.string.backup_webdav)) {
            Spacer(Modifier.height(8.dp))
            // Quieter than the local export, which leads the screen.
            FilledTonalButton({ onEvent(BackupEvent.WebDAVUpload) }, WIDE, shape = BUTTON) { Text(stringResource(R.string.backup_to_webdav)) }
            OutlinedButton({ onEvent(BackupEvent.WebDAVRestore) }, WIDE, shape = BUTTON) { Text(stringResource(R.string.restore_from_webdav)) }
            OutlinedButton({ onEvent(BackupEvent.WebDAVSettings) }, WIDE, shape = BUTTON) { Text(stringResource(R.string.webdav_settings)) }
        }
    }
}

/** The folder and the last result of automatic backups. */
@Composable
private fun autoBackupStatus(status: AutoBackupStatus): String {
    fun at(time: Long) = DateUtils.getRelativeTimeSpanString(time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
    val folder = stringResource(R.string.auto_backup_in_folder, runCatching { DocumentsContract.getTreeDocumentId(status.folder.toUri()) }.getOrDefault(status.folder))
    val result = when {
        status.failure != null -> stringResource(R.string.auto_backup_last_failed, at(status.failureTime ?: 0), status.failure)
        status.lastSuccess != null -> stringResource(R.string.auto_backup_last, at(status.lastSuccess))
        else -> stringResource(R.string.auto_backup_none)
    }
    return "$folder\n$result"
}

@Composable
private fun BackupCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth().padding(8.dp), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            content()
        }
    }
}

/** A check box with its label; the whole row toggles it. [error], when set, shows under it and is the box's error for TalkBack. */
@Composable
internal fun CheckRow(label: String, checked: Boolean, modifier: Modifier = Modifier, error: String? = null, onChange: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth().then(modifier)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox, onValueChange = onChange).semantics { if (error != null) error(error) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked, null)
            Spacer(Modifier.width(16.dp))
            Text(label, style = MaterialTheme.typography.bodyLarge)
        }
        if (error != null) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

/** Shows that [text] is under way; it cannot be closed. */
@Composable
internal fun ProgressDialog(text: String) {
    NekoDialog({}, null, {}) {
        Row(Modifier.padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator()
            Spacer(Modifier.width(16.dp))
            Text(text, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

/**
 * The restore dialog of files, WebDAV and copies made before a restore: each section the backup has, with its size, and
 * what replacing profiles costs Tailscale and Tailcat profiles ([tailcatWarning], empty when nothing). Import hands
 * [onDone] the ticked sections; null: cancelled.
 */
@Composable
internal fun RestorePreviewDialog(title: String, preview: BackupPreview, tailcatWarning: String, onDone: (BackupSections?) -> Unit) {
    var profiles by remember { mutableStateOf(true) }
    var rules by remember { mutableStateOf(true) }
    var settings by remember { mutableStateOf(true) }
    NekoDialog(
        { onDone(null) },
        title,
        {
            DialogButton(stringResource(android.R.string.cancel)) { onDone(null) }
            DialogButton(stringResource(R.string.backup_import)) {
                onDone(BackupSections(preview.profiles != null && profiles, preview.rules != null && rules, preview.settings != null && settings))
            }
        },
    ) {
        // Scrolls so the warnings stay reachable on short screens and with large text.
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
            preview.profiles?.let { count ->
                val groups = preview.groups ?: 0
                val size = stringResource(R.string.backup_profiles_in_groups, pluralStringResource(R.plurals.group_profiles, count, count), pluralStringResource(R.plurals.backup_groups, groups, groups))
                CheckRow(stringResource(R.string.backup_section_size, stringResource(R.string.backup_groups_and_configurations), size), profiles) { profiles = it }
            }
            preview.rules?.let { CheckRow(stringResource(R.string.backup_section_size, stringResource(R.string.backup_rules), it.toString()), rules) { rules = it } }
            preview.settings?.let { CheckRow(stringResource(R.string.backup_section_size, stringResource(R.string.backup_settings), it.toString()), settings) { settings = it } }
            val error = MaterialTheme.colorScheme.error
            Text(stringResource(R.string.backup_import_summary), Modifier.padding(top = 8.dp), error)
            // Shown whenever profiles are replaced: another restore may add a Tailscale profile before this one runs.
            if (preview.profiles != null && profiles) {
                Text(stringResource(R.string.restore_tailscale_identities), Modifier.padding(top = 8.dp), error)
                if (tailcatWarning.isNotEmpty()) Text(tailcatWarning, Modifier.padding(top = 8.dp), error)
            }
        }
    }
}

/** A choice of one of [names] under [title]; null: cancelled. */
@Composable
internal fun BackupPickDialog(title: String, names: List<String>, onDone: (String?) -> Unit) {
    NekoDialog({ onDone(null) }, title, { DialogButton(stringResource(android.R.string.cancel)) { onDone(null) } }) {
        // A folder can list up to 1000 backups: only the rows in view are built.
        LazyColumn {
            items(names) { name ->
                Text(name, Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { onDone(name) }.padding(horizontal = 24.dp, vertical = 12.dp), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

private val WIDE = Modifier.fillMaxWidth()
private val BUTTON = RoundedCornerShape(12.dp)

/** Test tag of the screen's scrolling column. */
const val BACKUP_SCREEN = "backup_screen"
