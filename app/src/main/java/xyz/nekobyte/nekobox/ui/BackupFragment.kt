package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.format.DateUtils
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
import xyz.nekobyte.nekobox.databinding.LayoutBackupBinding
import xyz.nekobyte.nekobox.databinding.LayoutImportBinding
import xyz.nekobyte.nekobox.databinding.LayoutProgressBinding
import xyz.nekobyte.nekobox.ktx.*
import java.io.File
import java.util.*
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

class BackupFragment : NamedFragment(R.layout.layout_backup) {
    companion object {
        // Device tests stay in the process a restore would restart.
        @VisibleForTesting
        internal var restartAfterRestore: (Context) -> Unit = ::triggerFullRestart
    }

    private var pendingExportData: ByteArray? = null
    private var isBackupInProgress = false
    private var isRestoreInProgress = false
    private var backupJob: Job? = null
    private var snackbar: Snackbar? = null
    private var restoreJob: Job? = null
    private val webdav = WebDAVClient()

    override fun onDestroyView() {
        backupJob?.cancel()
        backupJob = null
        isBackupInProgress = false
        snackbar?.dismiss()
        snackbar = null
        pendingExportData = null
        // if a restore operation is in progress, cancel it
        if (isRestoreInProgress) {
            restoreJob?.cancel()
            restoreJob = null
            isRestoreInProgress = false
            MessageStore.showMessage(requireActivity(), R.string.restore_cancelled)
        }
        super.onDestroyView()
    }

    override fun name0() = app.getString(R.string.backup)

    override fun onResume() {
        super.onResume()
        showCopies()
        showAutoBackup()
    }

    var content = ""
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

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val binding = LayoutBackupBinding.bind(view)

        binding.actionExport.setOnClickListener {
            if (backupIsBusy()) {
                showMessage(R.string.backup_in_progress)
                return@setOnClickListener
            }
            val backupConfigurations = binding.backupConfigurations.isChecked
            val backupRules = binding.backupRules.isChecked
            val backupSettings = binding.backupSettings.isChecked
            isBackupInProgress = true
            backupJob = viewLifecycleOwner.lifecycleScope.launch {
                var destinationPending = false
                try {
                    val protection = BackupPasswordDialog.askNew(requireContext(), R.string.backup_export_title, allowUnencrypted = true) ?: return@launch
                    val exportData = withContext(Dispatchers.IO) {
                        doBackup(backupConfigurations, backupRules, backupSettings, protection)
                    }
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

        binding.actionShare.setOnClickListener {
            if (backupIsBusy()) {
                showMessage(R.string.backup_in_progress)
                return@setOnClickListener
            }
            val backupConfigurations = binding.backupConfigurations.isChecked
            val backupRules = binding.backupRules.isChecked
            val backupSettings = binding.backupSettings.isChecked
            isBackupInProgress = true
            backupJob = viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val protection = BackupPasswordDialog.askNew(requireContext(), R.string.backup_export_title, allowUnencrypted = true) ?: return@launch
                    val cacheFile = withContext(Dispatchers.IO) {
                        val shareData = doBackup(backupConfigurations, backupRules, backupSettings, protection)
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

        binding.actionImportFile.setOnClickListener {
            startFilesForResult(importFile, "*/*")
        }

        setupWebDAV(binding)
        setupAutoBackup(binding)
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
                    val protection = BackupPasswordDialog.askNew(activity, R.string.auto_backup_password_title, allowUnencrypted = false) as? ExportProtection.Password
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
    private suspend fun <T> withProgress(@StringRes text: Int, block: suspend () -> T): T {
        val binding = LayoutProgressBinding.inflate(layoutInflater)
        binding.content.setText(text)
        val dialog = AlertDialog.Builder(requireActivity()).setView(binding.root).setCancelable(false).show()
        try {
            return withContext(Dispatchers.IO) { block() }
        } finally {
            dialog.dismiss()
        }
    }

    /** On: pick a folder, then the password. Off: forget the state and the device key, release the folder. */
    private fun onAutoBackupSwitch(on: Boolean) {
        val activity = requireActivity()
        if (on) {
            enableFolder.launch(null)
        } else {
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val tree = withContext(Dispatchers.IO) { AutoBackups.of(activity).disable() }
                    tree?.let(::releaseFolder)
                    AutoBackupWorker.cancelAll(activity)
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
    }

    private fun setupAutoBackup(binding: LayoutBackupBinding) {
        val activity = requireActivity()
        binding.autoBackupFolder.setOnClickListener {
            moveFolder.launch(null)
        }
        binding.autoBackupNow.setOnClickListener {
            AutoBackupWorker.runNow(activity, force = true)
            showMessage(R.string.auto_backup_queued)
        }
        binding.autoBackupKeep.setOnClickListener {
            val choices = AutoBackups.KEEP_CHOICES
            val current = AutoBackups.of(activity).status()?.keep ?: AutoBackups.DEFAULT_KEEP
            MaterialAlertDialogBuilder(activity)
                .setSingleChoiceItems(choices.map { resources.getQuantityString(R.plurals.auto_backup_keep, it, it) }.toTypedArray(), choices.indexOf(current)) { dialog, which ->
                    dialog.dismiss()
                    viewLifecycleOwner.lifecycleScope.launch {
                        try {
                            withContext(Dispatchers.IO) { AutoBackups.of(activity).setKeep(choices[which]) }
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
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        binding.autoBackupPassword.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val protection = BackupPasswordDialog.askNew(activity, R.string.auto_backup_password_title, allowUnencrypted = false) as? ExportProtection.Password ?: return@launch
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
        // A run that ends shows its result.
        AutoBackupWorker.runs(activity).observe(viewLifecycleOwner) { showAutoBackup() }
        showAutoBackup()
    }

    /** The automatic backup card from the saved state: switch, folder, kept count and the last result. */
    private fun showAutoBackup() {
        val root = view ?: return
        val binding = LayoutBackupBinding.bind(root)
        val status = AutoBackups.of(requireContext()).status()
        binding.autoBackupSwitch.setOnCheckedChangeListener(null)
        binding.autoBackupSwitch.isChecked = status != null
        binding.autoBackupSwitch.setOnCheckedChangeListener { _, on -> onAutoBackupSwitch(on) }
        binding.autoBackupOptions.isVisible = status != null
        binding.autoBackupStatus.isVisible = status != null
        if (status == null) return
        fun at(time: Long) = DateUtils.getRelativeTimeSpanString(time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        val folder = getString(R.string.auto_backup_in_folder, runCatching { DocumentsContract.getTreeDocumentId(status.folder.toUri()) }.getOrDefault(status.folder))
        val result = when {
            status.failure != null -> getString(R.string.auto_backup_last_failed, at(status.failureTime ?: 0), status.failure)
            status.lastSuccess != null -> getString(R.string.auto_backup_last, at(status.lastSuccess))
            else -> getString(R.string.auto_backup_none)
        }
        binding.autoBackupStatus.text = "$folder\n$result"
        binding.autoBackupStatus.setTextColor(requireContext().getColorAttr(if (status.failure != null) R.attr.colorError else android.R.attr.textColorSecondary))
        binding.autoBackupKeep.text = resources.getQuantityString(R.plurals.auto_backup_keep, status.keep, status.keep)
    }

    private fun setupWebDAV(binding: LayoutBackupBinding) {
        binding.webdavSettings.setOnClickListener {
            startActivity(Intent(requireContext(), WebDAVSettingsActivity::class.java))
        }

        binding.backupToWebdav.setOnClickListener {
            if (DataStore.webdavServer.isNullOrEmpty()) {
                showMessage(R.string.webdav_server_empty)
                return@setOnClickListener
            }
            backupToWebDAV()
        }

        binding.restoreFromWebdav.setOnClickListener {
            if (DataStore.webdavServer.isNullOrEmpty()) {
                showMessage(R.string.webdav_server_empty)
                return@setOnClickListener
            }
            restoreFromWebDAV()
        }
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
                val protection = BackupPasswordDialog.askNew(activity, R.string.backup_export_title, allowUnencrypted = true) ?: return@launch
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
                val name = pickWebDAVBackup(names) ?: return@launch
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

    private suspend fun pickWebDAVBackup(names: List<String>): String? = suspendCancellableCoroutine { continuation ->
        val context = requireContext()
        val dialog = MaterialAlertDialogBuilder(context).setTitle(R.string.webdav_pick_backup)
            .setItems(names.toTypedArray()) { _, which -> if (continuation.isActive) continuation.resume(names[which]) }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { if (continuation.isActive) continuation.resume(null) }
            .show()
        continuation.invokeOnCancellation { dialog.window?.decorView?.post { dialog.dismiss() } }
    }

    /** The backup file: encrypted under the chosen password, or unencrypted in [plainFormat]. */
    private suspend fun doBackup(
        profile: Boolean,
        rule: Boolean,
        setting: Boolean,
        protection: ExportProtection,
    ): ByteArray = backupFile(backupDocument(profile, rule, setting), protection, BackupArchiveFormat.JSON)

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
            val password = BackupPasswordDialog.askExisting(activity) ?: return null
            val progress = onMainDispatcher {
                val binding = LayoutProgressBinding.inflate(layoutInflater)
                binding.content.setText(R.string.backup_decrypting)
                AlertDialog.Builder(activity).setView(binding.root).setCancelable(false).show()
            }
            try {
                return withContext(Dispatchers.Default) { decryptBackup(envelope, password) }
            } catch (e: WrongBackupPasswordException) {
                onMainDispatcher { MessageStore.showMessage(activity, e.readableMessage) }
            } finally {
                // Also when the screen went away during the derivation: the dialog cannot be cancelled by hand.
                withContext(NonCancellable + Dispatchers.Main) { progress.dismiss() }
            }
        }
    }

    val importFile = registerForActivityResult(ActivityResultContracts.GetContent()) { file ->
        if (file != null) {
            runOnDefaultDispatcher {
                startImport(file)
            }
        }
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
        } catch (e: Exception) {
            Logs.w(e)
            onMainDispatcher {
                MessageStore.showMessage(activity, e.readableMessage)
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
        onMainDispatcher {
            if (!isAdded) {
                MessageStore.showMessage(activity, R.string.restore_cancelled)
                return@onMainDispatcher
            }
            val import = LayoutImportBinding.inflate(layoutInflater)
            fun section(box: CheckBox, size: String?) {
                box.isVisible = size != null
                if (size != null) box.text = getString(R.string.backup_section_size, box.text, size)
            }
            section(
                import.backupConfigurations,
                preview.profiles?.let { profiles ->
                    val groups = preview.groups ?: 0
                    getString(R.string.backup_profiles_in_groups, resources.getQuantityString(R.plurals.group_profiles, profiles, profiles), resources.getQuantityString(R.plurals.backup_groups, groups, groups))
                },
            )
            section(import.backupRules, preview.rules?.toString())
            section(import.backupSettings, preview.settings?.toString())
            import.tailcatWarning.text = tailcatWarning
            // Shown whenever profiles are replaced: another restore may add a Tailscale profile before this one runs.
            fun showWarning() {
                import.tailscaleWarning.isVisible = import.backupConfigurations.isVisible && import.backupConfigurations.isChecked
                import.tailcatWarning.isVisible = import.tailscaleWarning.isVisible && tailcatWarning.isNotEmpty()
            }
            showWarning()
            import.backupConfigurations.setOnCheckedChangeListener { _, _ -> showWarning() }
            MaterialAlertDialogBuilder(requireContext()).setTitle(title)
                .setView(import.root)
                .setPositiveButton(R.string.backup_import) { _, _ ->
                    fun CheckBox.selected() = isVisible && isChecked
                    val sections = BackupSections(import.backupConfigurations.selected(), import.backupRules.selected(), import.backupSettings.selected())
                    runRestore(activity, BackupRecovery(activity), content, sections)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    /**
     * Restores behind a progress dialog. The VPN is asked to stop only once the sections decoded, and the restore waits
     * until it has; the copy is made in the restore's transaction after that. Then the app restarts. A failure says
     * what changed.
     */
    private fun runRestore(activity: FragmentActivity, recovery: BackupRecovery, content: JSONObject, sections: BackupSections) {
        val binding = LayoutProgressBinding.inflate(layoutInflater)
        binding.content.text = getString(R.string.backup_importing)
        val dialog = AlertDialog.Builder(activity)
            .setView(binding.root)
            .setCancelable(false)
            .show()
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
                dialog.dismiss()
                showCopies()
                message?.let { MessageStore.showMessage(activity, it) }
            }
        }
    }

    /** Lists the copies made before a restore, newest first; restoring one goes through [confirmRestore]. */
    private fun showCopies() {
        val root = view ?: return
        val activity = requireActivity()
        val recovery = BackupRecovery(activity)
        viewLifecycleOwner.lifecycleScope.launch {
            val copies = withContext(Dispatchers.IO) { recovery.copies() }
            val binding = LayoutBackupBinding.bind(root)
            binding.restoreCopies.isVisible = copies.isNotEmpty()
            binding.restoreCopyList.removeAllViews()
            for (copy in copies) {
                val made = getString(R.string.restore_copy_made, DateUtils.formatDateTime(activity, copy.time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME))
                val button = layoutInflater.inflate(R.layout.layout_restore_copy, binding.restoreCopyList, false) as Button
                button.text = made
                button.setOnClickListener {
                    runOnDefaultDispatcher {
                        try {
                            confirmRestore(recovery.readCopy(copy.id), made)
                        } catch (e: Exception) {
                            Logs.w(e)
                            onMainDispatcher { MessageStore.showMessage(activity, e.readableMessage) }
                        }
                    }
                }
                binding.restoreCopyList.addView(button)
            }
        }
    }

    private fun showMessage(message: String) {
        MessageStore.showMessage(message)
    }

    private fun showMessage(@StringRes resId: Int) {
        MessageStore.showMessage(requireActivity(), resId)
    }

    private fun showMessage(@StringRes resId: Int, vararg args: Any) {
        MessageStore.showMessage(requireActivity(), resId, *args)
    }
}
