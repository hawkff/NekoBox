package xyz.nekobyte.nekobox.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import libcore.Libcore
import xyz.nekobyte.nekobox.BuildConfig
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.launchCustomTab
import xyz.nekobyte.nekobox.plugin.PluginManager.loadString
import xyz.nekobyte.nekobox.plugin.Plugins
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.utils.PackageCache
import xyz.nekobyte.nekobox.widget.CheckCat

/**
 * About, as a colophon: the name and version, the parts the app runs on, background use, the update
 * check and the project's pages, and the cat by its ramen closing the page.
 */
class AboutFragment : ComposeToolbarFragment() {
    override val title = R.string.menu_about

    @Composable
    override fun Screen(bottomRoom: Dp) = NekoScaffold(stringResource(title), ::openDrawer, bottomRoom) { Content(it) }

    @Composable
    private fun Content(padding: PaddingValues) {
        val context = LocalContext.current
        var backgroundAllowed by remember { mutableStateOf(ignoringBatteryOptimizations()) }
        // The battery screens report RESULT_CANCELED even when the exemption was granted: read it again.
        val askBackgroundUse = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            backgroundAllowed = ignoringBatteryOptimizations()
        }
        var checking by remember { mutableStateOf(false) }
        AboutScreen(
            padding = padding,
            core = remember { coreVersion() },
            plugins = produceState(emptyList<String>()) { value = withContext(Dispatchers.IO) { installedPlugins() } }.value,
            backgroundAllowed = backgroundAllowed,
            onBackgroundUse = { askBackgroundUse.launch(backgroundUseIntent()) },
            checkingUpdates = checking,
            onCheckUpdates = {
                checking = true
                requireActivity().checkForUpdate { checking = false }
            },
            onOpenPage = context::launchCustomTab,
        )
    }

    private fun ignoringBatteryOptimizations() = (app.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(app.packageName)

    // Persistent connections need the exemption, which the user grants and revokes in the system's screens.
    @SuppressLint("BatteryLife")
    // Read at the tap: the exemption may have changed in the system's screens while the page showed the old state.
    private fun backgroundUseIntent() = if (ignoringBatteryOptimizations()) {
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    } else {
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${app.packageName}".toUri())
    }

    // sing-box and the Go it was built with; the build tags stay out of a colophon. When the value
    // wraps, the separator moves down with the Go version instead of ending the first line.
    private fun coreVersion(): String {
        val core = Libcore.versionBox().lines()
        return listOfNotNull(core.firstOrNull()?.replace("sing-box: ", "sing-box "), core.getOrNull(1)?.substringBefore('@')).joinToString(" ·\u00A0")
    }

    // Reading the installed plugins can wait for the package list, so they fill in when ready.
    private fun installedPlugins(): List<String> {
        PackageCache.awaitLoadSync()
        return PackageCache.installedPluginPackages.values.mapNotNull { pkg ->
            runCatching { Plugins.providers(pkg).firstOrNull()?.loadString(Plugins.METADATA_KEY_ID) }
                .onFailure { Logs.w(it) }
                .getOrNull()?.takeIf { it.isNotBlank() }?.let { "$it ${pkg.versionName}" }
        }
    }
}

/** About's page: what [AboutFragment] reads from the system and the core comes in as parameters. */
@Composable
fun AboutScreen(
    padding: PaddingValues,
    core: String,
    plugins: List<String>,
    backgroundAllowed: Boolean,
    onBackgroundUse: () -> Unit,
    checkingUpdates: Boolean,
    onCheckUpdates: () -> Unit,
    onOpenPage: (String) -> Unit,
) {
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    val type = MaterialTheme.typography
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // At least as tall as the screen, so the cat sits at the bottom of a short page.
        val fill = (maxHeight - padding.calculateTopPadding() - padding.calculateBottomPadding()).coerceAtLeast(0.dp)
        Column(
            Modifier.fillMaxSize().testTag(ABOUT_PAGE).verticalScroll(rememberScrollState()).padding(padding).heightIn(min = fill)
                .padding(start = 24.dp, top = 40.dp, end = 24.dp, bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(stringResource(R.string.app_name), Modifier.semantics { heading() }, style = type.headlineMedium)
            Text(stringResource(R.string.about_edition, NekoBox.appVersionNameForDisplay), Modifier.padding(top = 4.dp), secondary, style = type.titleSmall)
            Text(
                stringResource(R.string.about_line),
                Modifier.padding(top = 20.dp).widthIn(max = 320.dp),
                secondary,
                style = type.bodyLarge.copy(lineBreak = LineBreak.Simple.copy(strategy = LineBreak.Strategy.Balanced)),
                textAlign = TextAlign.Center,
            )
            // The parts it runs on, label and value; the values wrap when the page is narrow or the text large.
            PartsTable(
                listOfNotNull(stringResource(R.string.about_core) to core, plugins.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.about_plugins) to it.joinToString("\n") }),
                Modifier.padding(top = 28.dp),
            )
            // Restricted, the button asks; the line only explains. Allowed, the line opens the system list to change it.
            Box(
                Modifier.padding(top = 12.dp).heightIn(min = 48.dp).then(if (backgroundAllowed) Modifier.clickable(onClick = onBackgroundUse) else Modifier).padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    stringResource(if (backgroundAllowed) R.string.about_background_allowed else R.string.about_background_restricted),
                    color = secondary,
                    // Lines of even length, as a TextView breaks them.
                    style = type.bodyMedium.copy(lineBreak = LineBreak.Paragraph),
                    textAlign = TextAlign.Center,
                )
            }
            // Only while Android restricts background use: the one thing on this page that needs doing.
            if (!backgroundAllowed) {
                FilledTonalButton(onBackgroundUse) { Text(stringResource(R.string.about_background_allow)) }
            }
            TextButton(onCheckUpdates, Modifier.padding(top = 12.dp), enabled = !checkingUpdates, contentPadding = ButtonDefaults.TextButtonWithIconContentPadding) {
                // The icon turns into a spinner while the check runs, so the tap shows it did something.
                if (checkingUpdates) {
                    CircularProgressIndicator(Modifier.size(ButtonDefaults.IconSize), LocalContentColor.current, strokeWidth = 2.dp)
                } else {
                    Icon(painterResource(R.drawable.ic_update), null, Modifier.size(ButtonDefaults.IconSize))
                }
                Spacer(Modifier.size(ICON_GAP))
                Text(stringResource(R.string.about_check_updates))
            }
            // The project's pages, one per line so they stay centered in any language: each opens the browser,
            // and says so to TalkBack.
            val pages = listOf(
                R.string.github to SOURCE,
                R.string.about_releases to "$SOURCE/releases",
                R.string.about_report_bug to bugReportLink(appVersion(), "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})", "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})"),
                R.string.about_request_feature to featureRequestLink(appVersion()),
                R.string.license to "$SOURCE/blob/main/LICENSE",
            )
            for ((index, page) in pages.withIndex()) {
                val name = stringResource(page.first)
                val description = stringResource(R.string.about_opens_browser, name)
                TextButton(
                    { onOpenPage(page.second) },
                    Modifier.padding(top = if (index == 0) 8.dp else 0.dp).semantics { contentDescription = description },
                    contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 12.dp, bottom = 8.dp),
                ) {
                    Text(name)
                    Spacer(Modifier.size(ICON_GAP))
                    Icon(painterResource(R.drawable.ic_open_in_new), null, Modifier.size(ButtonDefaults.IconSize))
                }
            }
            Spacer(Modifier.weight(1f))
            // Content by its ramen, the steam rising; still when animations are off. TalkBack passes it by.
            AndroidView(
                factory = {
                    CheckCat(it).apply {
                        pose = CheckCat.Pose.CONTENT
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                },
                // Its own layer: the steam redraws every frame, and only the cat needs drawing again, not the page.
                modifier = Modifier.padding(top = 32.dp).fillMaxWidth().height(120.dp).graphicsLayer().testTag(ABOUT_CAT),
            )
        }
    }
}

/** Label and value pairs in two columns: the labels end-aligned in a column as wide as the widest label. */
@Composable
private fun PartsTable(rows: List<Pair<String, String>>, modifier: Modifier = Modifier) {
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    val style = MaterialTheme.typography.bodyMedium
    Layout(
        content = {
            for ((label, value) in rows) {
                Text(label, Modifier.padding(end = 16.dp), secondary, style = style, textAlign = TextAlign.End)
                Text(value, style = style)
            }
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val pairs = measurables.chunked(2)
        val labelWidth = pairs.maxOf { it[0].maxIntrinsicWidth(Constraints.Infinity) }.coerceAtMost(constraints.maxWidth / 2)
        val placed = pairs.map { (label, value) -> label.measure(Constraints.fixedWidth(labelWidth)) to value.measure(Constraints(maxWidth = constraints.maxWidth - labelWidth)) }
        val gap = 6.dp.roundToPx()
        val rowHeights = placed.map { (label, value) -> maxOf(label.height, value.height) }
        layout(labelWidth + placed.maxOf { it.second.width }, rowHeights.sum() + gap * (placed.size - 1)) {
            var y = 0
            placed.forEachIndexed { i, (label, value) ->
                // Mirrored in right-to-left layouts: the label stays on the reading side, its padding between the columns.
                label.placeRelative(0, y)
                value.placeRelative(labelWidth, y)
                y += rowHeights[i] + gap
            }
        }
    }
}

private const val SOURCE = "https://github.com/hawkff/NekoBox"

private fun appVersion() = "${NekoBox.appVersionNameForDisplay} (${BuildConfig.VERSION_CODE})"

/** A new bug report with the form's version and device fields filled in. */
fun bugReportLink(appVersion: String, androidVersion: String, device: String): String = newIssue("bug_report.yml")
    .appendQueryParameter("app-version", appVersion)
    .appendQueryParameter("android-version", androidVersion)
    .appendQueryParameter("device", device)
    .build().toString()

/** A new feature request with the form's app version filled in. */
fun featureRequestLink(appVersion: String): String = newIssue("feature_request.yml").appendQueryParameter("app-version", appVersion).build().toString()

private fun newIssue(template: String) = "$SOURCE/issues/new".toUri().buildUpon().appendQueryParameter("template", template)

// Between a text button's icon and its label, as the View buttons have it.
private val ICON_GAP = 4.dp

/** Test tags: the scrolling page and the cat closing it. */
const val ABOUT_PAGE = "about_page"
const val ABOUT_CAT = "about_cat"
