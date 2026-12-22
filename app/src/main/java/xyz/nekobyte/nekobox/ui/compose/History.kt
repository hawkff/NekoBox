package xyz.nekobyte.nekobox.ui.compose

import android.util.LruCache
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.EaseInExpo
import androidx.compose.animation.core.EaseOutExpo
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ui.swipeBack

/** The parts the DNS history and the firewall's history share: their window, search, tabs and rows. */
@Composable
internal fun HistoryWindow(title: String, back: () -> Unit, content: @Composable () -> Unit) {
    // Keep the entire window secure, including the first frame, and never save search text or names in the activity bundle.
    val properties = DialogProperties(dismissOnClickOutside = false, securePolicy = SecureFlagPolicy.SecureOn, usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    Dialog(onDismissRequest = back, properties = properties) {
        Surface(Modifier.fillMaxSize().swipeBack(back), color = MaterialTheme.colorScheme.background) {
            NekoScaffold(title, {}, 0.dp, onUp = back, liveGlass = false) { padding: PaddingValues ->
                Box(Modifier.fillMaxSize().padding(padding).imePadding(), Alignment.Center) { content() }
            }
        }
    }
}

@Composable
internal fun HistorySearch(query: String, label: Int, onChange: (String) -> Unit) = OutlinedTextField(
    query,
    onChange,
    Modifier.fillMaxWidth(),
    singleLine = true,
    label = { Text(stringResource(label)) },
    leadingIcon = { Icon(painterResource(R.drawable.ic_search), null) },
)

@Composable
internal fun HistoryTabs(labels: List<Int>, selected: Int, onSelect: (Int) -> Unit) = PrimaryScrollableTabRow(selected, containerColor = Color.Transparent, edgePadding = 16.dp) {
    labels.forEachIndexed { index, label ->
        Tab(selected == index, { onSelect(index) }, Modifier.heightIn(min = 48.dp), unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant) {
            Text(stringResource(label), style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** One app, domain, address or reason with its [count], a bar as long as its share of the [most] any of them has, after its icon ([content]). */
@Composable
internal fun HistoryGroupRow(label: String, count: Int, most: Int, onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val colors = horizonColors()
    val track = MaterialTheme.colorScheme.outlineVariant
    val share = animateFloatAsState(count / most.coerceAtLeast(1).toFloat(), tween(420, easing = EaseOutExpo), label = "share")
    Row(modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        content()
        Column(Modifier.weight(1f).padding(start = 16.dp)) {
            Row {
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text(count.toString(), Modifier.padding(start = 12.dp), colors.marked, style = MaterialTheme.typography.titleMedium)
            }
            Spacer(
                Modifier.padding(top = 8.dp).fillMaxWidth().heightIn(min = 4.dp).drawBehind {
                    val round = CornerRadius(size.height / 2)
                    drawRoundRect(track, cornerRadius = round)
                    drawRoundRect(colors.marked, size = Size(size.width * share.value, size.height), cornerRadius = round)
                },
            )
        }
    }
}

/** One saved entry: what it was for, what happened to it ([outcome] in [tone]) and when; a tap opens [content]. */
@Composable
internal fun HistoryRow(title: String, outcome: String, tone: Color, note: String, icon: Int, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val status = stringResource(if (expanded) R.string.group_expanded else R.string.group_collapsed)
    val action = stringResource(if (expanded) R.string.section_collapse else R.string.section_expand)
    val turn = animateFloatAsState(if (expanded) 180f else 0f, tween(250, easing = EaseOutExpo), label = "chevron")
    Row(
        modifier.fillMaxWidth().semantics { stateDescription = status }.clickable(onClickLabel = action) { expanded = !expanded }.padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Plate(icon, tone)
        Column(Modifier.weight(1f).padding(start = 16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(outcome, color = tone, style = MaterialTheme.typography.labelLarge)
            Text(note, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            AnimatedVisibility(
                expanded,
                enter = expandVertically(tween(250, easing = EaseOutExpo)) + fadeIn(tween(200, 50)),
                exit = fadeOut(tween(100, easing = EaseInExpo)) + shrinkVertically(tween(250, easing = EaseOutExpo)),
            ) { Column(Modifier.padding(top = 6.dp), content = content) }
        }
        Icon(painterResource(R.drawable.ic_expand_more), null, Modifier.padding(start = 8.dp).graphicsLayer { rotationZ = turn.value }, MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** [icon] on a round plate of its own color, 40 dp, the size of an app's icon. */
@Composable
internal fun Plate(icon: Int, tone: Color) = Box(Modifier.size(40.dp).background(tone.copy(alpha = 0.12f), CircleShape), Alignment.Center) {
    Icon(painterResource(icon), null, Modifier.size(22.dp), tone)
}

/**
 * The icon of the one app behind [packages]. An app that is gone, a shared UID, or a package whose UID changed hands
 * since shows the plain sign instead: its icon would name the wrong owner.
 */
@Composable
internal fun OwnerIcon(packages: String, uid: Int, icons: LruCache<String, ImageBitmap>) {
    val pm = LocalContext.current.packageManager
    val px = with(LocalDensity.current) { 40.dp.roundToPx() }
    val key = "$packages:$uid"
    val icon by produceState(icons.get(key), key) {
        if (value == null && uid >= 0 && packages.isNotEmpty() && ',' !in packages) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    val info = pm.getApplicationInfo(packages, 0)
                    if (info.uid == uid) info.loadIcon(pm).toBitmap(px, px).asImageBitmap() else null
                }.getOrNull()
            }?.also { icons.put(key, it) }
        }
    }
    icon?.let { Image(it, null, Modifier.size(40.dp)) } ?: Plate(R.drawable.ic_apps, MaterialTheme.colorScheme.onSurfaceVariant)
}

/** The way into a history: a small black hole with the [share] it swallowed, and what that is in words. */
@Composable
internal fun HorizonCard(title: String, summary: String, share: Float?, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) = OutlinedCard(
    onClick,
    stringResource(R.string.group_show_details).let { label ->
        modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).semantics {
            onClick(label) {
                onClick()
                true
            }
        }
    },
    enabled,
    shape = RoundedCornerShape(16.dp),
) {
    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        HorizonGlyph(share, Modifier.size(72.dp))
        Column(Modifier.weight(1f).padding(start = 16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(summary, Modifier.padding(top = 2.dp), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        Spacer(Modifier.width(8.dp))
        Icon(painterResource(R.drawable.ic_manage_search), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
