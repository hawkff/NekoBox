package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.content.DialogInterface
import android.view.LayoutInflater
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.databinding.LayoutBackupPasswordBinding
import kotlin.coroutines.resume

/** A minimum, not a strength claim: the dialog asks for a long passphrase. */
internal const val MIN_BACKUP_PASSWORD = 8

/** What is wrong with a new backup password and its repetition, or null. */
@StringRes
internal fun newBackupPasswordProblem(password: CharSequence, repeat: CharSequence): Int? = when {
    password.length < MIN_BACKUP_PASSWORD -> R.string.backup_password_too_short
    password.toString() != repeat.toString() -> R.string.backup_password_mismatch
    else -> null
}

/** How a manual export is written: under a new password, or unencrypted after the risk was accepted. */
internal sealed interface ExportProtection {
    class Password(val password: String) : ExportProtection
    object Unencrypted : ExportProtection
}

/** The password prompts of the Backup screen. Each returns null when cancelled. */
internal object BackupPasswordDialog {

    /** A new password, asked twice; with [allowUnencrypted], "Export unencrypted" behind the risk tick. */
    suspend fun askNew(context: Context, @StringRes title: Int, allowUnencrypted: Boolean): ExportProtection? = show(context, title, R.string.backup_password_advice, repeat = true, allowUnencrypted) { binding ->
        when {
            allowUnencrypted && binding.unencrypted.isChecked -> {
                if (!binding.unencryptedRisk.isChecked) {
                    binding.unencryptedRisk.error = context.getString(R.string.backup_unencrypted_risk_needed)
                    null
                } else {
                    ExportProtection.Unencrypted
                }
            }

            else -> {
                val password = binding.password.text.toString()
                val problem = newBackupPasswordProblem(password, binding.repeat.text.toString())
                binding.passwordLayout.error = problem?.let(context::getString)
                if (problem == null) ExportProtection.Password(password) else null
            }
        }
    }

    /** The password of an existing encrypted backup. */
    suspend fun askExisting(context: Context): String? = show(context, R.string.backup_open_title, R.string.backup_open_message, repeat = false, allowUnencrypted = false) { binding ->
        binding.password.text.toString().takeIf { it.isNotEmpty() }
    }

    private suspend fun <T : Any> show(context: Context, @StringRes title: Int, @StringRes advice: Int, repeat: Boolean, allowUnencrypted: Boolean, accept: (LayoutBackupPasswordBinding) -> T?): T? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { continuation ->
            val binding = LayoutBackupPasswordBinding.inflate(LayoutInflater.from(context))
            binding.advice.setText(advice)
            binding.repeatLayout.isVisible = repeat
            binding.unencrypted.isVisible = allowUnencrypted
            binding.unencrypted.setOnCheckedChangeListener { _, unencrypted ->
                binding.unencryptedRisk.isVisible = unencrypted
                binding.passwordLayout.isEnabled = !unencrypted
                binding.repeatLayout.isEnabled = !unencrypted
            }
            val dialog = MaterialAlertDialogBuilder(context).setTitle(title)
                .setView(binding.root)
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener {
                    binding.password.text?.clear()
                    binding.repeat.text?.clear()
                    if (continuation.isActive) continuation.resume(null)
                }
                .create()
            dialog.setOnShowListener {
                dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                    val result = accept(binding) ?: return@setOnClickListener
                    if (continuation.isActive) continuation.resume(result)
                    dialog.dismiss()
                }
            }
            continuation.invokeOnCancellation { binding.root.post { dialog.dismiss() } }
            dialog.show()
        }
    }
}
