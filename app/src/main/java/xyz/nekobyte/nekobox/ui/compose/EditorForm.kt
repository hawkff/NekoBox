package xyz.nekobyte.nekobox.ui.compose

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import xyz.nekobyte.nekobox.R
import com.google.android.material.R as MaterialR

/**
 * The house editor (DESIGN's Editor form) in an editor activity: [sentence] on top says what the thing being edited
 * does and is read out when it changes; the fields follow and scroll above the keyboard. The bar's [closeIcon], named
 * [closeDescription], runs [onClose], which asks before dropping changes; [actions] hold Save and Delete. The form fades
 * in once it is [loaded].
 */
@Composable
fun EditorForm(
    title: String,
    onClose: () -> Unit,
    closeIcon: Int,
    closeDescription: String,
    sentence: AnnotatedString?,
    actions: @Composable RowScope.(GlassHost?) -> Unit = {},
    loaded: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    NekoScaffold(title, {}, 0.dp, onUp = onClose, upIcon = closeIcon, upDescription = closeDescription, actions = actions, liveGlass = false) { padding ->
        // The keyboard shrinks the form, so the field being typed in scrolls into view above it.
        Column(
            Modifier.fillMaxSize()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars).only(WindowInsetsSides.Bottom))
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, top = padding.calculateTopPadding() + 8.dp, end = 16.dp, bottom = 24.dp)
                .testTag(EDITOR_FORM),
        ) {
            AnimatedVisibility(loaded, enter = LOADED_IN, exit = LOADED_OUT) {
                Column(Modifier.fillMaxWidth()) {
                    sentence?.let {
                        Text(it, Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }.testTag(EDITOR_SENTENCE), style = MaterialTheme.typography.titleLarge)
                    }
                    content()
                }
            }
        }
    }
}

/** A heading over the fields that follow it. */
@Composable
fun EditorSection(title: String) {
    Text(
        title,
        Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 2.dp).semantics { heading() },
        MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.labelLarge,
    )
}

/** A line that explains what follows. */
@Composable
fun EditorNote(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.fillMaxWidth(), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
}

/**
 * A text field of the form, its [label] in its outline and [helper] under it, or in its place the [error] that keeps the
 * form from being saved. [readOnly], its text can still be selected and copied. [lines] above 1 gives a box that grows
 * with what is typed. [placeholder] shows while it is empty; [clearable], a button at its end empties it. A [secret] is
 * masked until its button at the end shows it; one not [revealable] has no such button.
 */
@Composable
fun EditorField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    helper: String? = null,
    error: String? = null,
    lines: Int = 1,
    multiline: Boolean = lines > 1,
    keyboardType: KeyboardType = KeyboardType.Text,
    capitalization: KeyboardCapitalization = KeyboardCapitalization.None,
    readOnly: Boolean = false,
    enabled: Boolean = true,
    placeholder: String? = null,
    clearable: Boolean = false,
    secret: Boolean = false,
    revealable: Boolean = true,
) {
    // Shown on this screen only: a rebuilt one starts masked.
    var shown by remember { mutableStateOf(false) }
    OutlinedTextField(
        value,
        onChange,
        // A masked secret is a password to a screen reader, one line or several.
        modifier.fillMaxWidth().padding(top = 12.dp).then(if (secret && !shown) Modifier.semantics { password() } else Modifier),
        enabled = enabled,
        readOnly = readOnly,
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it) } },
        trailingIcon = if (secret && revealable) {
            {
                IconToggleButton(shown, { shown = it }) {
                    Icon(painterResource(if (shown) R.drawable.ic_visibility_off else R.drawable.ic_visibility), stringResource(MaterialR.string.password_toggle_content_description))
                }
            }
        } else if (clearable && value.isNotEmpty() && !readOnly) {
            { IconButton({ onChange("") }) { Icon(painterResource(R.drawable.ic_close), stringResource(androidx.appcompat.R.string.abc_searchview_description_clear)) } }
        } else {
            null
        },
        supportingText = (error ?: helper)?.let { { Text(it) } },
        isError = error != null,
        visualTransformation = if (secret && !shown) PasswordVisualTransformation() else VisualTransformation.None,
        singleLine = !multiline,
        minLines = lines,
        keyboardOptions = KeyboardOptions(capitalization, autoCorrectEnabled = false, keyboardType = if (secret && !multiline) KeyboardType.Password else keyboardType),
    )
}

/** A setting of the form that is on or off: the whole row toggles it, and a screen reader hears a switch named [title]. */
@Composable
fun EditorSwitch(title: String, checked: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Row(
        modifier.fillMaxWidth().padding(top = 12.dp).heightIn(min = 48.dp)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f).alpha(if (enabled) 1f else 0.38f), style = MaterialTheme.typography.titleMedium)
        Switch(checked, null, enabled = enabled)
    }
}

/** A row that opens a picker or an editor of its own: [title], and [summary] for what it holds. */
@Composable
fun EditorRow(title: String, summary: String, onClick: (() -> Unit)?, modifier: Modifier = Modifier) {
    // One item for a screen reader, title and summary together, also when it opens nothing.
    Column(
        modifier.fillMaxWidth().heightIn(min = 56.dp)
            .semantics(mergeDescendants = true) {}
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 8.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        if (summary.isNotEmpty()) Text(summary, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * Chips of which one or more are [checked]; a tap on one runs [onClick] with its place. While not [enabled] they show
 * their state and take no taps.
 */
@Composable
fun EditorChips(labels: List<String>, checked: (Int) -> Boolean, onClick: (Int) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    FlowRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        labels.forEachIndexed { index, label ->
            val on = checked(index)
            FilterChip(
                on,
                { onClick(index) },
                { Text(label) },
                enabled = enabled,
                leadingIcon = if (on) ({ Icon(painterResource(R.drawable.ic_check), null, Modifier.size(18.dp)) }) else null,
            )
        }
    }
}

/** What few need, folded under [more] until opened, then under [fewer]. */
@Composable
fun MoreOptions(open: Boolean, onToggle: (Boolean) -> Unit, more: String, fewer: String, content: @Composable ColumnScope.() -> Unit) {
    TextButton({ onToggle(!open) }, Modifier.padding(top = 8.dp).testTag(EDITOR_MORE)) {
        Icon(painterResource(if (open) R.drawable.ic_expand_less else R.drawable.ic_expand_more), null, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(if (open) fewer else more)
    }
    AnimatedVisibility(open, enter = DETAILS_IN, exit = DETAILS_OUT) { Column(content = content) }
}

/** Test tags of an editor: the form, its sentence and its More options button. */
const val EDITOR_FORM = "editor_form"
const val EDITOR_SENTENCE = "editor_sentence"
const val EDITOR_MORE = "editor_more"
