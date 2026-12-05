package xyz.nekobyte.nekobox.ui

import android.os.Build
import android.view.View
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.NekoDialog
import com.google.android.material.R as MaterialR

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

/** A new backup password, asked twice; with [allowUnencrypted], "Export unencrypted" behind the risk tick. Null: cancelled. */
@Composable
internal fun NewBackupPasswordDialog(title: String, allowUnencrypted: Boolean, onDone: (ExportProtection?) -> Unit) = BackupPasswordDialog(title, stringResource(R.string.backup_password_advice), repeat = true, allowUnencrypted, onDone) { form ->
    if (allowUnencrypted && form.unencrypted) {
        form.riskNeeded = !form.risk
        ExportProtection.Unencrypted.takeIf { form.risk }
    } else {
        val problem = newBackupPasswordProblem(form.password, form.repeat)
        form.problem = problem
        if (problem == null) ExportProtection.Password(form.password) else null
    }
}

/** The password of an existing encrypted backup. Null: cancelled. */
@Composable
internal fun BackupPasswordPrompt(onDone: (String?) -> Unit) = BackupPasswordDialog(stringResource(R.string.backup_open_title), stringResource(R.string.backup_open_message), repeat = false, allowUnencrypted = false, onDone) { form ->
    form.password.takeIf { it.isNotEmpty() }
}

/** What the password dialog holds while it shows; never saved, so it is in no saved state of the screen. */
private class PasswordForm {
    var password by mutableStateOf("")
    var repeat by mutableStateOf("")
    var unencrypted by mutableStateOf(false)
    var risk by mutableStateOf(false)

    // Each field is revealed by its own button only.
    var passwordShown by mutableStateOf(false)
    var repeatShown by mutableStateOf(false)

    // A string resource: what is wrong with the password.
    var problem by mutableStateOf<Int?>(null)
    var riskNeeded by mutableStateOf(false)

    /** Empties both fields and masks them again. */
    fun clear() {
        password = ""
        repeat = ""
        passwordShown = false
        repeatShown = false
    }
}

/**
 * The backup password dialog: asked for each encrypted export and each encrypted restore, and for automatic backups. OK
 * hands [onDone] what [accept] makes of the form, and stays open while that is null. The fields keep no saved state and
 * take no autofill; the text is cleared when the dialog closes and when the app leaves the screen.
 */
@Composable
private fun <T : Any> BackupPasswordDialog(title: String, advice: String, repeat: Boolean, allowUnencrypted: Boolean, onDone: (T?) -> Unit, accept: (PasswordForm) -> T?) {
    val form = remember { PasswordForm() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { form.clear() }
    DisposableEffect(form) { onDispose(form::clear) }
    val cancel = {
        form.clear()
        onDone(null)
    }
    NekoDialog(
        cancel,
        title,
        {
            DialogButton(stringResource(android.R.string.cancel), onClick = cancel)
            DialogButton(stringResource(android.R.string.ok)) {
                accept(form)?.let {
                    form.clear()
                    onDone(it)
                }
            }
        },
    ) {
        val view = LocalView.current
        // The whole window stays out of autofill, as the View dialog's layout did: no service reads or offers to save it.
        DisposableEffect(view) {
            if (Build.VERSION.SDK_INT >= 26) (view.parent as? DialogWindowProvider)?.window?.decorView?.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            onDispose {}
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
            Text(advice, Modifier.padding(bottom = 8.dp), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            PasswordField(form.password, { form.password = it }, stringResource(R.string.backup_password_hint), !form.unencrypted, form.passwordShown, { form.passwordShown = it }, form.problem?.let { stringResource(it) })
            if (repeat) PasswordField(form.repeat, { form.repeat = it }, stringResource(R.string.backup_password_repeat), !form.unencrypted, form.repeatShown, { form.repeatShown = it }, null)
            if (allowUnencrypted) {
                CheckRow(stringResource(R.string.backup_export_unencrypted), form.unencrypted, Modifier.padding(top = 8.dp)) { form.unencrypted = it }
                if (form.unencrypted) {
                    // The warning goes once the risk is accepted.
                    CheckRow(stringResource(R.string.backup_unencrypted_risk), form.risk, error = stringResource(R.string.backup_unencrypted_risk_needed).takeIf { form.riskNeeded }) {
                        form.risk = it
                        if (it) form.riskNeeded = false
                    }
                }
            }
        }
    }
}

@Composable
private fun PasswordField(value: String, onChange: (String) -> Unit, label: String, enabled: Boolean, shown: Boolean, onShow: (Boolean) -> Unit, error: String?) {
    OutlinedTextField(
        value,
        onChange,
        Modifier.fillMaxWidth(),
        enabled = enabled,
        label = { Text(label) },
        trailingIcon = {
            IconToggleButton(shown, onShow, enabled = enabled) {
                Icon(painterResource(if (shown) R.drawable.ic_visibility_off else R.drawable.ic_visibility), stringResource(MaterialR.string.password_toggle_content_description))
            }
        },
        supportingText = error?.let { { Text(it) } },
        isError = error != null,
        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
        singleLine = true,
    )
}
