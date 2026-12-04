package xyz.nekobyte.nekobox.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.integerArrayResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.NekoDialog
import xyz.nekobyte.nekobox.utils.Theme

/**
 * The theme picker of Settings: the named themes, each by its swatch, then the legacy single colors, which open as a
 * grid. [onPick] gets the theme id picked.
 */
@Composable
internal fun ThemeDialog(title: String, onDismiss: () -> Unit, onPick: (Int) -> Unit) {
    var classic by rememberSaveable { mutableStateOf(false) }
    if (classic) return ClassicColorsDialog(onDismiss, onPick)
    NekoDialog(onDismiss, title, { DialogButton(stringResource(android.R.string.cancel), onClick = onDismiss) }) {
        LazyColumn {
            items(Theme.MODERN_THEMES) { info ->
                ThemeRow(stringResource(info.nameRes), {
                    onDismiss()
                    onPick(info.id)
                }) { Swatch(colorResource(info.previewColor), info.ringColor.takeIf { it != 0 }?.let { colorResource(it) }, 28.dp) }
            }
            item {
                ThemeRow(stringResource(R.string.theme_classic_colors), { classic = true }) {
                    Icon(painterResource(R.drawable.ic_palette), null, Modifier.size(28.dp), MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }
}

// [content] is the theme's swatch.
@Composable
private fun ThemeRow(name: String, onClick: () -> Unit, content: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(onClick = onClick).padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        content()
        Spacer(Modifier.width(16.dp))
        Text(name, style = MaterialTheme.typography.bodyLarge)
    }
}

/**
 * A theme's color as a dot. A theme whose accent would misrepresent it, as Dark High Contrast's black canvas does, shows
 * its canvas with a thin [ring] in its accent.
 */
@Composable
private fun Swatch(color: Color, ring: Color?, size: Dp) {
    Box(Modifier.size(size).background(color, CircleShape).then(if (ring != null) Modifier.border(2.dp, ring, CircleShape) else Modifier))
}

/** The legacy single-color themes, four to a row; those offered by name above, and the old Dracula id, are left out. */
@Composable
private fun ClassicColorsDialog(onDismiss: () -> Unit, onPick: (Int) -> Unit) {
    val named = Theme.MODERN_THEMES.map { it.id }.toSet()
    // Swatch i is theme id i + 1 (Theme.kt).
    val themes = integerArrayResource(R.array.material_colors).withIndex().map { (index, color) -> index + 1 to color }
        .filter { (id, _) -> id != Theme.DRACULA && id !in named }
    NekoDialog(onDismiss, stringResource(R.string.theme_classic_colors), { DialogButton(stringResource(android.R.string.cancel), onClick = onDismiss) }) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            for (row in themes.chunked(4)) {
                Row {
                    for ((id, color) in row) {
                        val name = stringResource(R.string.theme_classic_color_swatch, id)
                        Box(
                            Modifier.size(64.dp).semantics { contentDescription = name }.clickable(role = Role.Button) {
                                onDismiss()
                                onPick(id)
                            },
                            contentAlignment = Alignment.Center,
                        ) { Swatch(Color(color), null, 48.dp) }
                    }
                }
            }
        }
    }
}

/** The connection test: its URL, how many profiles it tests at once and how long it waits for each. */
@Composable
internal fun UrlTestDialog(title: String, onDismiss: () -> Unit) {
    var url by rememberSaveable { mutableStateOf(DataStore.connectionTestURL) }
    var concurrent by rememberSaveable { mutableStateOf(DataStore.connectionTestConcurrent.toString()) }
    var timeout by rememberSaveable { mutableStateOf(DataStore.connectionTestTimeout.toString()) }
    NekoDialog(
        onDismiss,
        title,
        {
            DialogButton(stringResource(android.R.string.cancel), onClick = onDismiss)
            DialogButton(stringResource(android.R.string.ok)) {
                onDismiss()
                DataStore.connectionTestURL = url
                // Blank or nothing: the defaults.
                DataStore.connectionTestConcurrent = concurrent.toIntOrNull()?.takeIf { it > 0 } ?: 5
                DataStore.connectionTestTimeout = timeout.toIntOrNull()?.takeIf { it > 0 } ?: 3000
            }
        },
    ) {
        // Scrolls in a short window or above the keyboard, so every field stays in reach.
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri))
            for ((label, value, set) in listOf(
                Triple(R.string.test_concurrency, concurrent) { it: String -> concurrent = it },
                Triple(R.string.connection_test_timeout, timeout) { it: String -> timeout = it },
            )) {
                OutlinedTextField(
                    value,
                    // Digits alone: an edit with anything else, as a pasted sign, is refused whole.
                    { if (it.all(Char::isDigit)) set(it) },
                    Modifier.fillMaxWidth(),
                    label = { Text(stringResource(label)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
        }
    }
}
