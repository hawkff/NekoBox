package xyz.nekobyte.nekobox.ui.compose

import androidx.annotation.AnyRes
import androidx.appcompat.content.res.AppCompatResources
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A row of a settings list: [icon] (its room kept when there is none, so titles line up), [title], [summary] under it,
 * and [content] at its end, such as a switch. [onClick] null leaves the row inert, as an explanation is; disabled, it is dimmed.
 * [highlighted] flashes it, as a search result's setting does when its page opens.
 */
@Composable
fun SettingRow(
    title: String,
    summary: String?,
    icon: Painter?,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    highlighted: Boolean = false,
    onClickLabel: String? = null,
    content: (@Composable () -> Unit)? = null,
) {
    val flash by animateColorAsState(if (highlighted) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f) else Color.Transparent, tween(200), label = "highlight")
    Row(
        // One item for TalkBack, as a preference row is: title, summary and state together.
        modifier.fillMaxWidth().heightIn(min = 56.dp).background(flash)
            .semantics(mergeDescendants = true) {
                this.highlighted = highlighted
                if (!enabled) disabled()
            }
            .then(if (onClick != null) Modifier.clickable(enabled, onClickLabel, onClick = onClick) else Modifier)
            .padding(start = 16.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f).alpha(if (enabled) 1f else DISABLED).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(ICON_ROOM)) { icon?.let { Icon(it, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) } }
            Column {
                Text(title, style = MaterialTheme.typography.titleMedium)
                summary?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium) }
            }
        }
        content?.let {
            Spacer(Modifier.width(16.dp))
            Box(Modifier.alpha(if (enabled) 1f else DISABLED)) { it() }
        }
    }
}

/** A setting that is on or off: the whole row toggles it. [showSwitch] false leaves its state out, as where it does not apply. */
@Composable
fun SwitchRow(
    title: String,
    summary: String?,
    icon: Painter?,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    highlighted: Boolean = false,
    showSwitch: Boolean = true,
) {
    SettingRow(
        title,
        summary,
        icon,
        onClick = null,
        modifier = if (showSwitch) modifier.toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange) else modifier,
        enabled = enabled,
        highlighted = highlighted,
        content = if (showSwitch) ({ Switch(checked, null, enabled = enabled) }) else null,
    )
}

/**
 * A switch with two targets, as in Android's Settings: the row body runs [onClick] (it opens a screen, which TalkBack
 * reads as [onClickLabel]), and the switch past the divider, named by the title, only toggles.
 */
@Composable
fun TwoTargetSwitchRow(
    title: String,
    summary: String?,
    icon: Painter?,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    onClick: () -> Unit,
    onClickLabel: String,
    highlighted: Boolean = false,
) {
    SettingRow(title, summary, icon, onClick, highlighted = highlighted, onClickLabel = onClickLabel) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(1.dp).height(32.dp).background(MaterialTheme.colorScheme.outlineVariant))
            Box(
                Modifier.heightIn(min = 48.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange).semantics { contentDescription = title }.padding(start = 16.dp),
                contentAlignment = Alignment.Center,
            ) { Switch(checked, null) }
        }
    }
}

/** A heading over the settings that follow it, lined up with their titles. */
@Composable
fun SectionHeader(title: String) {
    Text(
        title,
        Modifier.fillMaxWidth().padding(start = 16.dp + ICON_ROOM, top = 24.dp, end = 16.dp, bottom = 8.dp).semantics { heading() },
        MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.labelLarge,
    )
}

/** A row flashing to show where a search result led; tests read it, TalkBack does not. */
val Highlighted = SemanticsPropertyKey<Boolean>("Highlighted")
private var SemanticsPropertyReceiver.highlighted by Highlighted

// Before a row's title: its icon, or the room for one.
private val ICON_ROOM = 40.dp
private const val DISABLED = 0.38f

/**
 * A drawable of any kind, adaptive icons too (which painterResource refuses), drawn at [size] off the main thread; null
 * until then.
 */
@Composable
fun drawablePainter(@AnyRes id: Int, size: Dp): Painter? {
    val context = LocalContext.current
    val px = with(LocalDensity.current) { size.roundToPx() }
    return produceState<Painter?>(null, context, id, px) {
        value = withContext(Dispatchers.Default) { BitmapPainter(AppCompatResources.getDrawable(context, id)!!.toBitmap(px, px).asImageBitmap()) }
    }.value
}
