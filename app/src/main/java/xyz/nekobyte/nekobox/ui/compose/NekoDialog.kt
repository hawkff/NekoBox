package xyz.nekobyte.nekobox.ui.compose

import android.content.Context
import android.content.res.TypedArray
import android.os.Build
import android.view.ContextThemeWrapper
import android.view.WindowManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogWindowProvider
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.getColorAttr
import xyz.nekobyte.nekobox.ktx.resolveStyle
import com.google.android.material.R as MaterialR

/**
 * A dialog that looks like the app's View dialogs (MaterialAlertDialogBuilder): their surface and corners, and with
 * liquid glass, where the system blurs windows, a translucent surface over the blurred screen behind it.
 */
@Composable
fun NekoDialog(
    onDismiss: () -> Unit,
    title: String?,
    buttons: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val context = LocalContext.current
    val style = remember(context) { DialogStyle.of(context) }
    Dialog(onDismiss) {
        val view = LocalView.current
        SideEffect {
            val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.setDimAmount(style.dim)
            if (style.blurRadius > 0 && Build.VERSION.SDK_INT >= 31) {
                window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                window.attributes = window.attributes.also { it.blurBehindRadius = style.blurRadius }
            }
        }
        Surface(Modifier.sizeIn(minWidth = 280.dp, maxWidth = 560.dp), RoundedCornerShape(24.dp), style.surface, MaterialTheme.colorScheme.onSurface) {
            Column(Modifier.padding(top = 24.dp, bottom = 8.dp)) {
                if (title != null) {
                    Text(title, Modifier.padding(start = 24.dp, end = 24.dp, bottom = 16.dp), style = MaterialTheme.typography.headlineSmall)
                }
                Column(Modifier.weight(1f, fill = false), content = content)
                CompositionLocalProvider(LocalContentColor provides style.button) {
                    Row(Modifier.fillMaxWidth().padding(start = 24.dp, top = 16.dp, end = 16.dp), Arrangement.End, Alignment.CenterVertically, buttons)
                }
            }
        }
    }
}

/** A text button of a [NekoDialog]. */
@Composable
fun DialogButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(onClick, enabled = enabled, colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current)) { Text(text) }
}

/** One entry of a [ChoiceDialog]: its name, a line under it when the name needs explaining, and an optional picture. */
class ChoiceRow(val name: String, val summary: String? = null, val icon: Painter? = null)

/**
 * A choice in a dialog: one radio row per entry and Cancel. Picking a row closes the dialog and hands [onPick] its
 * index; the [checked] row opens in view.
 */
@Composable
fun ChoiceDialog(title: String?, rows: List<ChoiceRow>, checked: Int, onDismiss: () -> Unit, onPick: (Int) -> Unit) {
    NekoDialog(onDismiss, title, { DialogButton(stringResource(android.R.string.cancel), onClick = onDismiss) }) {
        val list = rememberLazyListState(initialFirstVisibleItemIndex = checked.coerceAtLeast(0))
        // The checked row opens in view, centered as far as the list lets it.
        LaunchedEffect(Unit) {
            val row = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == checked } ?: return@LaunchedEffect
            list.scrollBy(-(list.layoutInfo.viewportSize.height - row.size) / 2f)
        }
        LazyColumn(state = list) {
            itemsIndexed(rows) { index, row ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(index == checked, role = Role.RadioButton) {
                            onDismiss()
                            onPick(index)
                        }
                        .padding(start = 20.dp, top = 8.dp, end = 24.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(index == checked, onClick = null)
                    Spacer(Modifier.width(20.dp))
                    Column(Modifier.weight(1f)) {
                        Text(row.name, style = MaterialTheme.typography.bodyLarge)
                        row.summary?.let {
                            Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    row.icon?.let { Image(it, null, Modifier.size(48.dp)) }
                }
            }
        }
    }
}

/**
 * A text in a dialog, under [message] when there is one. OK saves it through [onSave], and stays off while [valid] says
 * no; [helper] explains under the field what it takes. [numeric] takes digits alone, up to [maxLength]; [multiline]
 * gives a box of several lines.
 */
@Composable
fun TextDialog(
    title: String?,
    message: String?,
    initial: String,
    onDismiss: () -> Unit,
    multiline: Boolean = false,
    numeric: Boolean = false,
    maxLength: Int = Int.MAX_VALUE,
    helper: String? = null,
    valid: (String) -> Boolean = { true },
    onSave: (String) -> Unit,
) {
    var value by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(initial, TextRange(initial.length))) }
    NekoDialog(
        onDismiss,
        title,
        {
            DialogButton(stringResource(android.R.string.cancel), onClick = onDismiss)
            DialogButton(stringResource(android.R.string.ok), valid(value.text)) {
                onDismiss()
                onSave(value.text)
            }
        },
    ) {
        val focus = remember { FocusRequester() }
        // Scrolls in a short window or above the keyboard: a long message and a list of many lines stay in reach.
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
            message?.let { Text(it, Modifier.padding(bottom = 16.dp), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium) }
            OutlinedTextField(
                value,
                // A number takes digits alone: an edit with anything else, as a pasted sign, is refused whole.
                { new -> if (!numeric || (new.text.all(Char::isDigit) && new.text.length <= maxLength)) value = new },
                Modifier.fillMaxWidth().focusRequester(focus),
                singleLine = !multiline,
                minLines = if (multiline) 4 else 1,
                maxLines = if (multiline) 12 else 1,
                supportingText = helper?.let { { Text(it) } },
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Text),
            )
        }
        LaunchedEffect(Unit) { focus.requestFocus() }
    }
}

/** Asks for a whole number in [range]; OK stays off until the field holds one. */
@Composable
fun NumberDialog(title: String?, current: Int, range: IntRange, onDismiss: () -> Unit, onSave: (Int) -> Unit) = TextDialog(
    title,
    null,
    current.toString(),
    onDismiss,
    numeric = true,
    maxLength = 6,
    helper = stringResource(R.string.number_range, range.first, range.last),
    valid = { it.toIntOrNull() in range },
) { onSave(it.toInt()) }

/** Asks before [confirm] does something: [message], Cancel, and [confirm] doing [onConfirm]. */
@Composable
fun ConfirmDialog(title: String?, message: String, confirm: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    NekoDialog(
        onDismiss,
        title,
        {
            DialogButton(stringResource(android.R.string.cancel), onClick = onDismiss)
            DialogButton(confirm) {
                onDismiss()
                onConfirm()
            }
        },
    ) {
        // Scrolls in a short window or with large text, as the text dialogs do, so the whole warning stays readable.
        Text(message, Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
}

/** The look of the app's alert dialogs, as their theme (materialAlertDialogTheme) gives it, glass dialogs included. */
private class DialogStyle(val surface: Color, val button: Color, val dim: Float, val blurRadius: Int) {
    companion object {
        fun of(context: Context): DialogStyle {
            val dialog = ContextThemeWrapper(context, context.resolveStyle(MaterialR.attr.materialAlertDialogTheme))
            fun <T> attr(id: Int, read: TypedArray.() -> T) = dialog.obtainStyledAttributes(intArrayOf(id)).run { read().also { recycle() } }
            val dim = attr(android.R.attr.backgroundDimAmount) { getFloat(0, 0.32f) }
            // Glass dialogs ask for it where the system blurs windows (Theme.apply).
            val blur = if (Build.VERSION.SDK_INT >= 31 && attr(android.R.attr.windowBlurBehindEnabled) { getBoolean(0, false) }) {
                attr(android.R.attr.windowBlurBehindRadius) { getDimensionPixelSize(0, 0) }
            } else {
                0
            }
            return DialogStyle(Color(dialog.getColorAttr(MaterialR.attr.colorSurfaceContainerHigh)), Color(dialog.getColorAttr(R.attr.primaryOrTextPrimary)), dim, blur)
        }
    }
}
