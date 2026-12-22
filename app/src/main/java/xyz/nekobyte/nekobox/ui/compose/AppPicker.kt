package xyz.nekobyte.nekobox.ui.compose

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.LruCache
import android.view.KeyEvent
import androidx.annotation.VisibleForTesting
import androidx.compose.animation.core.EaseInExpo
import androidx.compose.animation.core.EaseOutExpo
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.BuildConfig
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ui.AppFilterEntry
import xyz.nekobyte.nekobox.ui.filterApps
import xyz.nekobyte.nekobox.utils.PackageCache

/** An installed app as the app lists show it; its label is read once, for sorting and search. */
internal class ListedApp(val info: ApplicationInfo, override val name: String) : AppFilterEntry {
    override val packageName: String = info.packageName
    override val uid = info.uid
    override val sys = info.flags and ApplicationInfo.FLAG_SYSTEM != 0
}

/**
 * The apps a list holds: package names, one a line, as the settings store them. Each change starts from the list as
 * [read] gives it now, so a change made elsewhere meanwhile (the local API) is kept, and goes to [write] at once. Apps
 * of one UID go in or out together. A listed name without a row, such as a pasted package that is not installed, stays
 * until Invert or Clear.
 */
@Stable
internal class AppSelection(private val read: () -> String, private val lock: Any = Any(), private val write: (String) -> Unit) {
    /** The list as the rows show it. */
    var text by mutableStateOf(read())
        private set

    /** The installed apps, chosen first, then by name; null while they load. */
    var apps by mutableStateOf<List<ListedApp>?>(null)
        private set

    private val chosenUids by derivedStateOf { uidsIn(text) }

    private fun uidsIn(list: String): Set<Int> {
        val names = list.lineSequence().toHashSet()
        return apps.orEmpty().filter { it.packageName in names }.mapTo(HashSet()) { it.uid }
    }

    fun isChosen(app: ListedApp) = app.uid in chosenUids

    // Count each checked app, including UID siblings of an imported name, plus saved names not installed here.
    val selectedCount by derivedStateOf {
        val names = text.lineSequence().filter { it.isNotBlank() }.toMutableSet()
        for (app in apps.orEmpty()) if (isChosen(app)) names.add(app.packageName)
        names.size
    }

    /** The list as stored now, for Copy. */
    fun stored() = read()

    /** Shows [list], changed elsewhere, without writing it. */
    fun show(list: String) {
        text = list
    }

    fun loaded(list: List<ListedApp>) {
        apps = list
        resort()
    }

    fun toggle(app: ListedApp) = change { current ->
        val group = apps.orEmpty().filter { it.uid == app.uid }.map { it.packageName }
        val others = current.lineSequence().filter { it.isNotEmpty() && it !in group }.toList()
        (if (app.uid in uidsIn(current)) others else others + group).joinToString("\n")
    }

    // With no app read there is nothing to invert: the list would come out empty.
    fun invert() {
        val list = apps?.takeIf { it.isNotEmpty() } ?: return
        change { current -> uidsIn(current).let { chosen -> list.filter { it.uid !in chosen }.joinToString("\n") { it.packageName } } }
        resort()
    }

    fun clear() {
        change { "" }
        resort()
    }

    fun replace(value: String) {
        change { value }
        resort()
    }

    // Read, changed and written under [lock], which every other writer of the list takes too: a change written
    // meanwhile (the local API) is not lost.
    private fun change(edit: (String) -> String) {
        text = synchronized(lock) { edit(read()).also(write) }
    }

    private fun resort() {
        apps = apps?.sortedWith(compareBy({ !isChosen(it) }, { it.name }))
    }
}

/** Runs on the loader's thread before the installed apps are read; tests hold the load there. */
@VisibleForTesting
internal var beforeAppsLoad: suspend () -> Unit = {}

/**
 * The installed apps that use the network, this one left out; [appsOnly] also leaves out the system package android,
 * which a Tailcat profile cannot be given (its apps are package names with a dot). Reads them again: a screen restored
 * in a new process starts before the app's own package list does.
 */
internal suspend fun loadListedApps(pm: PackageManager, appsOnly: Boolean): List<ListedApp> = withContext(Dispatchers.IO) {
    beforeAppsLoad()
    PackageCache.reload()
    PackageCache.installedPackages.values.mapNotNull { info ->
        ensureActive()
        val app = info.applicationInfo ?: return@mapNotNull null
        if (info.packageName == BuildConfig.APPLICATION_ID || (appsOnly && info.packageName == SYSTEM_PACKAGE)) null else ListedApp(app, app.loadLabel(pm).toString())
    }
}

/**
 * The installed apps with a check box each, after [header]: a search over names, package names and UIDs, and Show
 * system apps. Hiding system apps filters the view only, never the saved list.
 */
@Composable
internal fun AppPicker(
    selection: AppSelection,
    appsOnly: Boolean,
    contentPadding: PaddingValues,
    include: ((ListedApp) -> Boolean)? = null,
    header: LazyListScope.() -> Unit = {},
) {
    val context = LocalContext.current
    LaunchedEffect(selection) {
        if (selection.apps == null) {
            val loaded = loadListedApps(context.packageManager, appsOnly)
            selection.loaded(if (include == null) loaded else loaded.filter(include))
        }
    }
    var query by rememberSaveable { mutableStateOf("") }
    var showSystem by rememberSaveable { mutableStateOf(false) }
    val apps = selection.apps
    val shown = remember(apps, query, showSystem) { apps?.let { filterApps(it, query, showSystem) } }
    val icons = remember { LruCache<String, ImageBitmap>(ICONS_KEPT) }
    LazyColumn(Modifier.fillMaxSize().imePadding().testTag(APP_LIST), contentPadding = contentPadding) {
        header()
        item(key = "search") {
            OutlinedTextField(
                query,
                { query = it },
                Modifier.fillMaxWidth().padding(start = 16.dp, top = 8.dp, end = 16.dp),
                label = { Text(stringResource(R.string.search_apps)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_search), null) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            )
        }
        item(key = "system") {
            val selected = remember(apps, selection.text) { apps.orEmpty().count { it.sys && selection.isChosen(it) } }
            SwitchRow(
                stringResource(R.string.show_system_apps),
                if (!showSystem && selected > 0) stringResource(R.string.system_apps_hidden_selected, selected) else null,
                painterResource(R.drawable.ic_apps),
                showSystem,
                { showSystem = it },
            )
        }
        when {
            apps == null -> item(key = "loading") {
                Box(Modifier.animateItem(null, null, tween(WAIT_FADE, easing = EaseInExpo)).fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }

            apps.isEmpty() -> item(key = "unreadable") {
                Placeholder(stringResource(R.string.app_list_permission_denied)) {
                    Button({ context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))) }) {
                        Text(stringResource(R.string.open_app_settings))
                    }
                }
            }

            shown!!.isEmpty() -> item(key = "none") {
                val reason = if (query.isEmpty()) stringResource(R.string.app_list_empty) else stringResource(R.string.app_list_no_match, query)
                // The hint helps only when showing system apps would bring one up.
                val systemWouldMatch = !showSystem && filterApps(apps, query, includeSystem = true).any { it.sys }
                Placeholder(if (systemWouldMatch) stringResource(R.string.app_list_system_hidden) else reason)
            }

            else -> items(shown, key = { it.packageName }) { app ->
                AppRow(app, selection.isChosen(app), icons, Modifier.animateItem(tween(LOADED_FADE, easing = EaseOutExpo), null, null)) { selection.toggle(app) }
            }
        }
    }
}

/**
 * The top bar's ⋮ of an app list: [entries] by their string ids, each closing the menu before it runs. [open] is the
 * screen's, so the hardware Menu key opens it too ([toggleOnMenuKey]).
 */
@Composable
internal fun AppListMenu(glass: GlassHost?, open: MutableState<Boolean>, entries: List<Pair<Int, () -> Unit>>) {
    Box {
        BarButton(R.drawable.ic_more_vert, stringResource(R.string.more_options), { open.value = true }, glass = glass)
        DropdownMenu(open.value, { open.value = false }) {
            for ((title, action) in entries) {
                DropdownMenuItem({ Text(stringResource(title)) }, {
                    open.value = false
                    action()
                })
            }
        }
    }
}

/** Opens or closes the menu [open] holds for the hardware Menu key; false for any other key. */
internal fun toggleOnMenuKey(keyCode: Int, open: MutableState<Boolean>) = (keyCode == KeyEvent.KEYCODE_MENU).also { if (it) open.value = !open.value }

/** What Copy list puts on the clipboard: the mode line (true: the chosen apps skip the VPN), then the package names. */
internal fun copiedAppList(bypass: Boolean, packages: String) = "$bypass\n$packages"

/**
 * A pasted list as [copiedAppList] writes it: its mode and its package names, one a line, spaces and blank lines dropped.
 * Null when the clipboard holds none, when its first line is no mode, when no package follows it, or when a line is no
 * package name, such as an address from a copied profile list: the paste is then refused whole. [android] accepts the
 * system package android, which has no dot.
 */
internal fun pastedAppList(clip: String?, android: Boolean): Pair<Boolean, String>? {
    if (clip.isNullOrEmpty()) return null
    val modeEnd = clip.indexOf('\n').let { if (it < 0) clip.length else it }
    val mode = clip.substring(0, modeEnd).trim().lowercase().toBooleanStrictOrNull() ?: return null
    val lines = clip.substring(modeEnd).lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    // A mode alone is no list: it would clear the list.
    if (lines.isEmpty() || !lines.all { PackageCache.isPackageName(it) || (android && it == SYSTEM_PACKAGE) }) return null
    return mode to lines.joinToString("\n")
}

@Composable
private fun Placeholder(message: String, content: (@Composable () -> Unit)? = null) {
    Column(Modifier.fillMaxWidth().padding(32.dp), Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally) {
        Text(message, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge)
        content?.invoke()
    }
}

@Composable
private fun AppRow(app: ListedApp, chosen: Boolean, icons: LruCache<String, ImageBitmap>, modifier: Modifier, onToggle: () -> Unit) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(chosen, role = Role.Checkbox) { onToggle() }.testTag(APP_ROW).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(app, icons)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(app.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${app.packageName} (${app.uid})", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        Checkbox(chosen, null)
    }
}

// Decoded off the main thread, so a fling does not wait for icons; kept for the rows scrolled back to.
@Composable
internal fun AppIcon(app: ListedApp, icons: LruCache<String, ImageBitmap>) {
    val context = LocalContext.current
    val px = with(LocalDensity.current) { ICON.roundToPx() }
    val icon by produceState(icons.get(app.packageName), app.packageName) {
        if (value == null) value = withContext(Dispatchers.IO) { app.info.loadIcon(context.packageManager).toBitmap(px, px).asImageBitmap() }.also { icons.put(app.packageName, it) }
    }
    Box(Modifier.size(ICON)) { icon?.let { Image(it, null, Modifier.fillMaxSize().testTag(APP_ICON)) } }
}

private const val SYSTEM_PACKAGE = "android"
private val ICON = 40.dp
private const val ICONS_KEPT = 96

/** Test tags of the app list and of its rows. */
const val APP_LIST = "app_list"
const val APP_ROW = "app_row"
const val APP_ICON = "app_icon"
