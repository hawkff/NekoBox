package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.format.DateUtils
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import libcore.Libcore
import org.json.JSONObject
import xyz.nekobyte.nekobox.BuildConfig
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.AutoBackupWorker
import xyz.nekobyte.nekobox.database.*
import xyz.nekobyte.nekobox.ktx.*
import xyz.nekobyte.nekobox.ui.compose.ChoiceDialog
import xyz.nekobyte.nekobox.ui.compose.ChoiceRow
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import java.io.File
import java.util.*
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume

/** [document] encrypted under [password]: a fresh salt and nonce for every file. */
internal fun encryptBackup(document: JSONObject, password: String): JSONObject {
    val salt = BackupEnvelope.newSalt()
    val key = Libcore.backupKey(password, salt)
    try {
        return BackupEnvelope.encrypt(document, key, salt)
    } finally {
        key.fill(0)
    }
}

/** The document inside an encrypted backup, with the key scrypt derives from [password] and the file's salt. */
internal fun decryptBackup(envelope: JSONObject, password: String): JSONObject = BackupEnvelope.decrypt(envelope) { salt -> Libcore.backupKey(password, salt) }

internal fun backupFileName(now: Date = Date()): String {
    val timestamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now)
    return "nekobox_backup_$timestamp.json"
}

/**
 * What a failed restore says: only a failure that began to write leaves sections replaced (and names the copy made
 * before it); one after the VPN was asked to stop says so, since the stop changed something (the automation pause),
 * and says it stopped only when it was seen Stopped.
 */
@StringRes
internal fun restoreFailureText(failure: Exception, stopRequested: Boolean, stopped: Boolean) = when {
    failure is RestoreFailedException -> R.string.restore_partial
    stopped -> R.string.restore_stopped_nothing_restored
    stopRequested -> R.string.restore_asked_stop_nothing_restored
    else -> R.string.restore_nothing_changed
}

/** A section an export can include. */
internal enum class BackupSection { PROFILES, RULES, SETTINGS }

/**
 * The sections an export includes, kept by the activity and in its saved state, so neither another drawer screen nor
 * the process being reclaimed ticks one again. Three booleans, nothing secret. Each toggle applies to the value stored
 * at that moment, never to a copy the screen rendered.
 */
internal class BackupChoices(private val saved: SavedStateHandle) : ViewModel() {
    private val state = MutableStateFlow(saved.get<BooleanArray>(KEY)?.takeIf { it.size == 3 }?.let { BackupSections(it[0], it[1], it[2]) } ?: BackupSections(profiles = true, rules = true, settings = true))
    val sections: StateFlow<BackupSections> = state

    fun toggle(section: BackupSection) {
        val now = state.updateAndGet {
            when (section) {
                BackupSection.PROFILES -> it.copy(profiles = !it.profiles)
                BackupSection.RULES -> it.copy(rules = !it.rules)
                BackupSection.SETTINGS -> it.copy(settings = !it.settings)
            }
        }
        saved[KEY] = booleanArrayOf(now.profiles, now.rules, now.settings)
    }

    private companion object {
        const val KEY = "backupSections"
    }
}

/**
 * Backup: exports to a file, a share or WebDAV, encrypted unless the risk of a plain file is accepted; restores from a
 * file, WebDAV or a copy made before a restore, after a preview; and automatic backups into a folder.
 */
class BackupFragment : ComposeToolbarFragment() {
    companion object {
        // Device tests stay in the process a restore would restart.
        @VisibleForTesting
        internal var restartAfterRestore: (Context) -> Unit = ::triggerFullRestart

        // Automatic backups changed outside a screen's own jobs: whichever Backup screen shows reads them again.
        private val autoBackupChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    }

    override val title = R.string.backup

    private var pendingExportData: ByteArray? = null
    private var isBackupInProgress = false
    private var isRestoreInProgress = false
    private var backupJob: Job? = null
    private var restoreJob: Job? = null
    private val webdav = WebDAVClient()

    // Kept by the activity: a visit to another drawer screen leaves the sections to export as they were.
    private val choices by lazy { ViewModelProvider(requireActivity())[BackupChoices::class.java] }

    private var copies by mutableStateOf(emptyList<RestoreCopy>())
    private var autoBackup by mutableStateOf<AutoBackupStatus?>(null)
    private var choosingKeep by mutableStateOf(false)

    /** A dialog over the screen, until whoever opened it closes it. */
    private class OpenDialog(val content: @Composable () -> Unit)

    // Newest last. Not saved: a dialog closes with the screen, and its password field with it.
    private val dialogs = mutableStateListOf<OpenDialog>()

    @Composable
    override fun Screen(bottomRoom: Dp) = NekoScaffold(stringResource(title), ::openDrawer, bottomRoom) { padding ->
        val sections by choices.sections.collectAsState()
        BackupScreen(padding, sections, choices::toggle, copies, autoBackup, ::onEvent)
        if (choosingKeep) {
            val choices = AutoBackups.KEEP_CHOICES
            val current = autoBackup?.keep ?: AutoBackups.DEFAULT_KEEP
            ChoiceDialog(null, choices.map { ChoiceRow(pluralStringResource(R.plurals.auto_backup_keep, it, it)) }, choices.indexOf(current), { choosingKeep = false }) { setKeep(choices[it]) }
        }
        for (dialog in dialogs) key(dialog) { dialog.content() }
    }

    override fun onDestroyView() {
        backupJob?.cancel()
        backupJob = null
        isBackupInProgress = false
        pendingExportData = null
        // if a restore operation is in progress, cancel it
        if (isRestoreInProgress) {
            restoreJob?.cancel()
            restoreJob = null
            isRestoreInProgress = false
            MessageStore.showMessage(requireActivity(), R.string.restore_cancelled)
        }
        dialogs.clear()
        super.onDestroyView()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // A run that ends shows its result.
        AutoBackupWorker.runs(requireContext()).observe(viewLifecycleOwner) { showAutoBackup() }
        viewLifecycleOwner.lifecycleScope.launch { autoBackupChanged.collect { showAutoBackup() } }
        showAutoBackup()
    }

    override fun onResume() {
        super.onResume()
        showCopies()
        showAutoBackup()
    }

    private fun onEvent(event: BackupEvent) {
        // Export and Share take the sections as stored at the tap.
        when (event) {
            BackupEvent.Export -> export(choices.sections.value)
            BackupEvent.Share -> share(choices.sections.value)
            BackupEvent.Import -> startFilesForResult(importFile, "*/*")
            is BackupEvent.RestoreFrom -> restoreCopy(event.copy)
            is BackupEvent.AutoBackup -> onAutoBackupSwitch(event.on)
            BackupEvent.BackUpNow -> backUpNow()
            BackupEvent.ChooseFolder -> moveFolder.launch(null)
            BackupEvent.Keep -> choosingKeep = true
            BackupEvent.ChangePassword -> changePassword()
            BackupEvent.WebDAVUpload -> if (webdavConfigured()) backupToWebDAV()
            BackupEvent.WebDAVRestore -> if (webdavConfigured()) restoreFromWebDAV()
            BackupEvent.WebDAVSettings -> startActivity(Intent(requireContext(), WebDAVSettingsActivity::class.java))
        }
    }

    private fun backUpNow() {
        AutoBackupWorker.runNow(requireActivity(), force = true)
        showMessage(R.string.auto_backup_queued)
    }

    /**
     * Shows [dialog] until it hands its answer (null: cancelled) to the function it gets; cancelling the caller closes
     * it.
     */
    private suspend fun <T : Any> ask(dialog: @Composable (answer: (T?) -> Unit) -> Unit): T? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine<T?> { continuation ->
            lateinit var open: OpenDialog
            open = OpenDialog {
                dialog { answer ->
                    dialogs.remove(open)
                    if (continuation.isActive) continuation.resume(answer)
                }
            }
            dialogs += open
            continuation.invokeOnCancellation { dialogs.remove(open) }
        }
    }

    private suspend fun askNewPassword(@StringRes title: Int, allowUnencrypted: Boolean) = ask<ExportProtection> { answer -> NewBackupPasswordDialog(stringResource(title), allowUnencrypted, answer) }

    private val exportSettings = registerForActivityResult(ActivityResultContracts.CreateDocument()) { data ->
        val exportData = pendingExportData.also { pendingExportData = null }
        if (data == null) {
            isBackupInProgress = false
            return@registerForActivityResult
        }
        if (exportData == null) {
            isBackupInProgress = false
            snackbar(R.string.action_export_err).show()
            return@registerForActivityResult
        }
        val contentResolver = requireActivity().contentResolver
        backupJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(data)!!.use { os ->
                        os.write(exportData)
                    }
                }
                snackbar(getString(R.string.action_export_msg)).show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
                snackbar(e.readableMessage).show()
            } finally {
                isBackupInProgress = false
            }
        }
    }

    private fun backupIsBusy() = isBackupInProgress || pendingExportData != null

    private fun export(sections: BackupSections) {
        if (backupIsBusy()) {
            showMessage(R.string.backup_in_progress)
            return
        }
        isBackupInProgress = true
        backupJob = viewLifecycleOwner.lifecycleScope.launch {
            var destinationPending = false
            try {
                val protection = askNewPassword(R.string.backup_export_title, allowUnencrypted = true) ?: return@launch
                val exportData = withContext(Dispatchers.IO) { doBackup(sections, protection) }
                pendingExportData = exportData
                startFilesForResult(
                    exportSettings,
                    backupFileName(),
                )
                destinationPending = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
                snackbar(e.readableMessage).show()
            } finally {
                if (!destinationPending) {
                    pendingExportData = null
                    isBackupInProgress = false
                }
            }
        }
    }

    private fun share(sections: BackupSections) {
        if (backupIsBusy()) {
            showMessage(R.string.backup_in_progress)
            return
        }
        isBackupInProgress = true
        backupJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val protection = askNewPassword(R.string.backup_export_title, allowUnencrypted = true) ?: return@launch
                val cacheFile = withContext(Dispatchers.IO) {
                    val shareData = doBackup(sections, protection)
                    val shareDir = File(app.cacheDir, "share").apply { mkdirs() }
                    File(
                        shareDir,
                        backupFileName(),
                    ).also { it.writeBytes(shareData) }
                }
                startActivity(
                    Intent.createChooser(
                        Intent(Intent.ACTION_SEND).setType("application/json")
                            .setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            .putExtra(
                                Intent.EXTRA_STREAM,
                                FileProvider.getUriForFile(
                                    app,
                                    BuildConfig.APPLICATION_ID + ".cache",
                                    cacheFile,
                                ),
                            ),
                        app.getString(R.string.abc_shareactionprovider_share_with),
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
                snackbar(e.readableMessage).show()
            } finally {
                isBackupInProgress = false
            }
        }
    }

    // One picker per purpose: the purpose survives the screen being recreated while the picker is open.
    private val enableFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree -> onFolderPicked(tree, enable = true) }
    private val moveFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree -> onFolderPicked(tree, enable = false) }

    /** Takes the folder's grant and turns automatic backups on there, or moves them there; a grant not adopted is released. */
    private fun onFolderPicked(tree: Uri?, enable: Boolean) {
        if (tree == null) {
            showAutoBackup()
            return
        }
        val activity = requireActivity()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                activity.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                if (enable) {
                    val protection = askNewPassword(R.string.auto_backup_password_title, allowUnencrypted = false) as? ExportProtection.Password
                    if (protection == null) {
                        releaseFolder(tree.toString())
                        return@launch
                    }
                    // Scheduled with the saved state, whatever happens to the screen meanwhile.
                    withProgress(R.string.auto_backup_switch) {
                        AutoBackups.of(activity).enable(tree.toString(), protection.password)
                        AutoBackupWorker.scheduleAll(activity)
                    }
                } else {
                    withContext(Dispatchers.IO) {
                        // Null when they were turned off meanwhile: the new folder is not adopted.
                        val old = AutoBackups.of(activity).changeFolder(tree.toString())
                        if (old == null) {
                            releaseFolder(tree.toString())
                        } else {
                            AutoBackupWorker.runNow(activity, force = false)
                            if (old != tree.toString()) releaseFolder(old)
                        }
                    }
                }
            } catch (e: Exception) {
                // Not the folder in use: its grant is not kept either.
                if (AutoBackups.of(activity).status()?.folder != tree.toString()) releaseFolder(tree.toString())
                if (e is CancellationException) throw e
                Logs.w(e)
                MessageStore.showMessage(activity, e.readableMessage)
            } finally {
                showAutoBackup()
            }
        }
    }

    private fun releaseFolder(tree: String) {
        runCatching {
            app.contentResolver.releasePersistableUriPermission(tree.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }.onFailure { Logs.w(it) }
    }

    /** Runs [block] off the main thread behind a progress dialog (deriving a key takes a moment). */
    private suspend fun <T> withProgress(@StringRes text: Int, context: CoroutineContext = Dispatchers.IO, block: suspend () -> T): T {
        val progress = OpenDialog { ProgressDialog(stringResource(text)) }
        dialogs += progress
        try {
            return withContext(context) { block() }
        } finally {
            // Also when the screen went away meanwhile: the dialog cannot be closed by hand.
            dialogs.remove(progress)
        }
    }

    /**
     * On: pick a folder, then the password. Off: forget the state and the device key, release the folder, cancel the
     * work and the failure notification, all in one job that leaving the screen does not cancel.
     */
    private fun onAutoBackupSwitch(on: Boolean) {
        if (on) {
            enableFolder.launch(null)
            return
        }
        runOnIoDispatcher {
            try {
                AutoBackups.of(app).disable()?.let(::releaseFolder)
                AutoBackupWorker.cancelAll(app)
            } catch (e: Exception) {
                Logs.w(e)
                onMainDispatcher { MessageStore.showMessage(e.readableMessage) }
            }
            // The screen this tap came from may be gone; the one showing now, if any, reads the state again.
            autoBackupChanged.tryEmit(Unit)
        }
    }

    private fun setKeep(keep: Int) {
        val activity = requireActivity()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { AutoBackups.of(activity).setKeep(keep) }
                AutoBackupWorker.runNow(activity, force = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The state could not be read or saved: Keep stays as it was.
                Logs.w(e)
                MessageStore.showMessage(activity, e.readableMessage)
            } finally {
                showAutoBackup()
            }
        }
    }

    private fun changePassword() {
        val activity = requireActivity()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val protection = askNewPassword(R.string.auto_backup_password_title, allowUnencrypted = false) as? ExportProtection.Password ?: return@launch
                withProgress(R.string.auto_backup_password_title) { AutoBackups.of(activity).changePassword(protection.password) }
                AutoBackupWorker.runNow(activity, force = false)
                showMessage(R.string.auto_backup_password_changed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
                MessageStore.showMessage(activity, e.readableMessage)
            } finally {
                showAutoBackup()
            }
        }
    }

    /** The automatic backup card from the saved state: switch, folder, kept count and the last result. */
    private fun showAutoBackup() {
        if (view == null) return
        autoBackup = AutoBackups.of(requireContext()).status()
    }

    private fun webdavConfigured(): Boolean {
        if (DataStore.webdavServer.isNullOrEmpty()) {
            showMessage(R.string.webdav_server_empty)
            return false
        }
        return true
    }

    private fun backupToWebDAV() {
        if (backupIsBusy()) {
            showMessage(R.string.backup_in_progress)
            return
        }
        isBackupInProgress = true
        val activity = requireActivity()
        backupJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val protection = askNewPassword(R.string.backup_export_title, allowUnencrypted = true) ?: return@launch
                withContext(Dispatchers.IO) {
                    val (endpoint, document) = webdavBackup()
                    // Encrypted backups are JSON; unencrypted uploads stay zipped.
                    val name = if (protection is ExportProtection.Password) backupFileName() else backupFileName().removeSuffix(".json") + ".zip"
                    webdav.upload(endpoint, name, backupFile(document, protection, BackupArchiveFormat.ZIP))
                }
                MessageStore.showMessage(activity, R.string.webdav_backup_success)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
                MessageStore.showMessage(activity, activity.getString(R.string.webdav_backup_failed, e.readableMessage))
            } finally {
                isBackupInProgress = false
            }
        }
    }

    /** Lists the folder, lets the user pick a backup, downloads it from the same endpoint and opens its restore dialog. */
    private fun restoreFromWebDAV() {
        if (isRestoreInProgress) {
            showMessage(R.string.restore_in_progress)
            return
        }
        isRestoreInProgress = true
        val activity = requireActivity()
        restoreJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val endpoint = withContext(Dispatchers.IO) { WebDAVEndpoint.current() }
                val names = withContext(Dispatchers.IO) { webdav.list(endpoint) }
                if (names.isEmpty()) {
                    showMessage(R.string.webdav_no_backups)
                    return@launch
                }
                val name = ask<String> { answer -> BackupPickDialog(stringResource(R.string.webdav_pick_backup), names, answer) } ?: return@launch
                val content = withContext(Dispatchers.IO) { decodeBackupArchive(webdav.download(endpoint, name).inputStream(), name) }
                withContext(Dispatchers.Default) { confirmRestore(content) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
                MessageStore.showMessage(activity, e.readableMessage)
            } finally {
                isRestoreInProgress = false
            }
        }
    }

    /** The backup file: encrypted under the chosen password, or unencrypted as JSON. */
    private suspend fun doBackup(sections: BackupSections, protection: ExportProtection): ByteArray = backupFile(backupDocument(sections.profiles, sections.rules, sections.settings), protection, BackupArchiveFormat.JSON)

    private fun backupFile(document: JSONObject, protection: ExportProtection, plainFormat: BackupArchiveFormat): ByteArray = when (protection) {
        is ExportProtection.Password -> encryptBackup(document, protection.password).toString().toByteArray(Charsets.UTF_8)
        ExportProtection.Unencrypted -> encodeBackupArchive(document.toStringPretty(), plainFormat)
    }

    /**
     * Asks for the password of an encrypted backup and decrypts it behind a progress dialog, asking again after a wrong
     * one. A header this app does not write is refused before the prompt. Null when cancelled.
     */
    private suspend fun openEncrypted(envelope: JSONObject): JSONObject? {
        val activity = requireActivity()
        BackupEnvelope.salt(envelope)
        while (true) {
            val password = ask<String> { answer -> BackupPasswordPrompt(answer) } ?: return null
            try {
                return withProgress(R.string.backup_decrypting, Dispatchers.Default) { decryptBackup(envelope, password) }
            } catch (e: WrongBackupPasswordException) {
                onMainDispatcher { MessageStore.showMessage(activity, e.readableMessage) }
            }
        }
    }

    // Tied to the screen: a preview or password dialog left open closes with it.
    private val importFile = registerForActivityResult(ActivityResultContracts.GetContent()) { file ->
        if (file != null) viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) { startImport(file) }
    }

    suspend fun startImport(file: Uri) {
        val activity = requireActivity()
        val fileName = requireContext().contentResolver.query(file, null, null, null, null)
            ?.use { cursor ->
                cursor.moveToFirst()
                cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME).let(cursor::getString)
            }
            ?.takeIf { it.isNotBlank() } ?: file.pathSegments.last()
            .substringAfterLast('/')
            .substringAfter(':')

        if (!fileName.endsWith(".json") && !fileName.endsWith(".zip")) {
            onMainDispatcher {
                snackbar(getString(R.string.backup_not_file, fileName)).show()
            }
            return
        }

        try {
            confirmRestore(requireContext().contentResolver.openInputStream(file)!!.use { decodeBackupArchive(it, fileName) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w(e)
            onMainDispatcher {
                MessageStore.showMessage(activity, e.readableMessage)
            }
        }
    }

    private fun restoreCopy(copy: RestoreCopy) {
        val activity = requireActivity()
        val recovery = BackupRecovery(activity)
        val made = getString(R.string.restore_copy_made, DateUtils.formatDateTime(activity, copy.time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME))
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
            try {
                confirmRestore(recovery.readCopy(copy.id), made)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
                onMainDispatcher { MessageStore.showMessage(activity, e.readableMessage) }
            }
        }
    }

    /**
     * The restore dialog of files, WebDAV and copies made before a restore: each section the backup has, with its size,
     * and what replacing profiles costs Tailscale and Tailcat profiles.
     */
    private suspend fun confirmRestore(file: JSONObject, title: String = app.getString(R.string.backup_import)) {
        val activity = requireActivity()
        val content = if (BackupEnvelope.isEnvelope(file)) openEncrypted(file) ?: return else file
        val preview = previewBackup(content)
        val tailcatKeys = tailcatKeysIn(content)
        val tailcatWarning = listOfNotNull(
            app.resources.getQuantityString(R.plurals.tailcat_restore_keys, tailcatKeys, tailcatKeys).takeIf { tailcatKeys > 0 },
            app.getString(R.string.tailcat_restore_archived).takeIf { copyDropsTailcatGrants() },
        ).joinToString("\n\n")
        if (!isAdded) {
            onMainDispatcher { MessageStore.showMessage(activity, R.string.restore_cancelled) }
            return
        }
        val sections = ask<BackupSections> { answer -> RestorePreviewDialog(title, preview, tailcatWarning, answer) } ?: return
        runRestore(activity, BackupRecovery(activity), content, sections)
    }

    /**
     * Restores behind a progress dialog. The VPN is asked to stop only once the sections decoded, and the restore waits
     * until it has; the copy is made in the restore's transaction after that. Then the app restarts. A failure says
     * what changed.
     */
    private fun runRestore(activity: FragmentActivity, recovery: BackupRecovery, content: JSONObject, sections: BackupSections) {
        val progress = OpenDialog { ProgressDialog(stringResource(R.string.backup_importing)) }
        dialogs += progress
        runOnDefaultDispatcher {
            var stopRequested = false
            var stopped = false
            val failure = try {
                recovery.restore(content, sections, restartAfter = true, confirmStopped = { awaitServiceStopped() }) {
                    stopRequested = true
                    onMainDispatcher { NekoBox.stopService() }
                    awaitServiceStopped()
                    stopped = true
                }
                null
            } catch (e: Exception) {
                Logs.w(e)
                e
            }
            // The data is written: restart first, whatever happens to the screen meanwhile.
            if (failure == null) restartAfterRestore(activity)
            val message = when (failure) {
                null -> null

                is RestoreFailedException -> {
                    val made = recovery.copies().firstOrNull { it.id == failure.recoveryId }?.time ?: System.currentTimeMillis()
                    activity.getString(R.string.restore_partial, failure.readableMessage, DateUtils.formatDateTime(activity, made, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME))
                }

                else -> activity.getString(restoreFailureText(failure, stopRequested, stopped), failure.readableMessage)
            }
            onMainDispatcher {
                dialogs.remove(progress)
                showCopies()
                message?.let { MessageStore.showMessage(activity, it) }
            }
        }
    }

    /** Reads the copies made before a restore, newest first, into the list on the screen. */
    private fun showCopies() {
        if (view == null) return
        val recovery = BackupRecovery(requireActivity())
        viewLifecycleOwner.lifecycleScope.launch {
            copies = withContext(Dispatchers.IO) { recovery.copies() }
        }
    }

    private fun showMessage(@StringRes resId: Int) {
        MessageStore.showMessage(requireActivity(), resId)
    }
}
