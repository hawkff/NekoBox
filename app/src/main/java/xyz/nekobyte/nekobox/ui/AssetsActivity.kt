package xyz.nekobyte.nekobox.ui

import android.os.Bundle
import android.provider.OpenableColumns
import android.text.format.DateFormat
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.RuleSetUpdateWorker
import xyz.nekobyte.nekobox.bg.RuleSetUpdates
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.alert
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ktx.tryToShow
import xyz.nekobyte.nekobox.ktx.use
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.MARK_IN
import xyz.nekobyte.nekobox.ui.compose.MARK_OUT
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.ui.compose.SwipeAway
import xyz.nekobyte.nekobox.ui.compose.SwitchRow
import xyz.nekobyte.nekobox.widget.UndoSnackbarManager
import java.io.File
import java.io.FileWriter
import java.util.Date

/**
 * Reduce an untrusted file name (e.g. a content provider's DISPLAY_NAME) to a safe basename
 * for an importable asset, or null if invalid. Strips any directory component and rejects
 * path separators, "..", NUL, and non-".db" names so it can't be used for path traversal.
 */
fun sanitizeAssetFileName(raw: String): String? {
    // Reject anything that isn't already a bare basename: a path separator, "..", NUL, or a
    // name whose basename differs from the input (i.e. it carried a directory component).
    if (raw.isBlank()) return null
    if (raw.contains('/') || raw.contains('\\') || raw.contains('\u0000')) return null
    if (raw == "." || raw == "..") return null
    val base = File(raw).name
    if (base != raw) return null // defensive: any residual path component
    if (!base.endsWith(".db")) return null
    return base
}

/** A rule set file and the version it says it has, as Rule sets lists it. */
class RuleSetFile(val file: File, val version: String)

/**
 * Rule sets: the geoip and geosite databases the rules' lists come from, which update from the provider Routing options
 * name, and any other .db file imported here, which a swipe or a screen reader's Remove takes away (with Undo).
 */
class AssetsActivity : ThemedActivity() {

    /** The files listed, the two the app updates first. */
    var assets by mutableStateOf<List<RuleSetFile>>(emptyList())
        private set

    // Files removed on screen and not yet deleted: a read of the folder meanwhile leaves them out.
    private val pendingRemovals = HashSet<File>()

    // The files being updated, by name.
    private var updating by mutableStateOf<Set<String>>(emptySet())

    private val undoManager = UndoSnackbarManager(
        this,
        object : UndoSnackbarManager.Interface<RuleSetFile> {
            override fun undo(actions: List<Pair<Int, RuleSetFile>>) {
                val list = assets.toMutableList()
                for ((index, item) in actions) {
                    pendingRemovals -= item.file
                    if (list.none { it.file == item.file }) list.add(index.coerceAtMost(list.size), item)
                }
                assets = list
            }

            override fun commit(actions: List<Pair<Int, RuleSetFile>>) {
                val files = actions.map { it.second.file }
                runOnDefaultDispatcher {
                    files.forEach { it.deleteRecursively() }
                    // A read begun before the delete may still list them: a fresh one replaces it.
                    onMainDispatcher {
                        pendingRemovals -= files.toSet()
                        reloadAssets()
                    }
                }
            }
        },
    )

    // The pull to refresh is still marked experimental.
    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        reloadAssets()
        setContent {
            NekoTheme {
                NekoScaffold(
                    stringResource(R.string.route_assets),
                    {},
                    0.dp,
                    onUp = ::finish,
                    upIcon = R.drawable.ic_close,
                    upDescription = stringResource(R.string.close),
                    liveGlass = false,
                    actions = { glass -> BarButton(R.drawable.ic_note_add, stringResource(R.string.action_import_file), { startFilesForResult(importFile, "*/*") }, glass = glass) },
                ) { padding ->
                    // A pull reads the folder again, unless an update is writing to it.
                    PullToRefreshBox(false, { if (updating.isEmpty()) reloadAssets() }, Modifier.fillMaxSize()) {
                        LazyColumn(
                            Modifier.fillMaxSize().testTag(RULE_SETS_LIST),
                            contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding()),
                        ) {
                            item("auto") { AutoUpdate() }
                            items(assets, { it.file.name }) { AssetRow(it, Modifier.animateItem(fadeOutSpec = null)) }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun AutoUpdate() {
        // As stored: a restore can change it while the screen shows.
        val on by remember { DataStore.configurationStore.flow(Key.RULES_AUTO_UPDATE) { DataStore.rulesAutoUpdate } }.collectAsState(DataStore.rulesAutoUpdate)
        SwitchRow(stringResource(R.string.route_assets_auto), stringResource(R.string.route_assets_auto_summary), painterResource(R.drawable.ic_update), on, {
            DataStore.rulesAutoUpdate = it
            RuleSetUpdateWorker.schedule()
        }, Modifier.testTag(RULE_SETS_AUTO))
    }

    // The two the app updates have an Update button; the others go with a swipe, which has already taken the row out of
    // view, so it does not fade, or with Remove for a screen reader.
    @Composable
    private fun AssetRow(asset: RuleSetFile, modifier: Modifier) {
        val builtIn = asset.file.name in assetNames
        val removeLabel = stringResource(R.string.delete)
        val removable = modifier.semantics {
            customActions = listOf(
                CustomAccessibilityAction(removeLabel) {
                    remove(asset.file)
                    true
                },
            )
        }
        SwipeAway(!builtIn, { remove(asset.file) }, if (builtIn) modifier else removable) {
            Box(Modifier.fillMaxWidth().testTag(RULE_SET)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                        Text(asset.file.name, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.route_asset_status, asset.version), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    }
                    if (builtIn && asset.file.name !in updating) TextButton({ update(asset) }) { Text(stringResource(R.string.group_update)) }
                }
                UpdateBar(asset.file.name in updating)
            }
        }
    }

    // Over the row's top edge, where it takes no room.
    @Composable
    private fun UpdateBar(shown: Boolean) = AnimatedVisibility(shown, enter = MARK_IN, exit = MARK_OUT) { LinearProgressIndicator(Modifier.fillMaxWidth()) }

    // By file: a row swiped away can have moved meanwhile.
    private fun remove(file: File) {
        val list = assets.toMutableList()
        val index = list.indexOfFirst { it.file == file }.takeIf { it >= 0 } ?: return
        val asset = list.removeAt(index)
        pendingRemovals += asset.file
        assets = list
        undoManager.remove(index to asset)
    }

    private fun update(asset: RuleSetFile) {
        val file = asset.file
        updating = updating + file.name
        runOnDefaultDispatcher {
            runCatching {
                val updated = RuleSetUpdates.update(file)
                reloadAssets()
                onMainDispatcher { snackbar(if (updated) R.string.route_asset_updated else R.string.route_asset_no_update).show() }
            }.onFailure {
                onMainDispatcher {
                    alert(it.readableMessage).tryToShow()
                }
            }
            onMainDispatcher { updating = updating - file.name }
        }
    }

    val assetNames = arrayOf(RuleSetUpdates.GEOIP, RuleSetUpdates.GEOSITE)

    val importFile = registerForActivityResult(ActivityResultContracts.GetContent()) { file ->
        if (file != null) {
            val rawName = contentResolver.query(file, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }?.takeIf { it.isNotBlank() } ?: file.pathSegments.last()
                .substringAfterLast('/')
                .substringAfter(':')

            // DISPLAY_NAME is attacker-controllable (a malicious content provider returns any
            // name). Reduce to a safe basename and reject path separators / ".." so a name like
            // "../../databases/profiles.db" can't traverse out of the assets dir.
            val fileName = sanitizeAssetFileName(rawName) ?: run {
                alert(getString(R.string.route_not_asset, rawName)).show()
                return@registerForActivityResult
            }
            val filesDir = getExternalFilesDir(null) ?: filesDir

            runOnDefaultDispatcher {
                runCatching {
                    val outFile = File(filesDir, fileName)
                    // Defense-in-depth: assert the resolved paths stay within filesDir.
                    val baseCanonical = filesDir.canonicalPath + File.separator
                    require(outFile.canonicalPath.startsWith(baseCanonical)) { "unsafe path" }
                    outFile.parentFile?.mkdirs()

                    // Copy into a temp file first, then atomically replace the
                    // target so a failed copy can't leave a partial/corrupt .db.
                    val tmpFile = File(outFile.parentFile, "$fileName.tmp")
                    require(tmpFile.canonicalPath.startsWith(baseCanonical)) { "unsafe path" }
                    try {
                        contentResolver.openInputStream(file)?.use(tmpFile.outputStream())
                            ?: error("Unable to open the selected file")

                        if (outFile.exists()) outFile.delete()
                        if (!tmpFile.renameTo(outFile)) {
                            error("Unable to save the imported asset")
                        }
                    } finally {
                        if (tmpFile.exists()) tmpFile.delete()
                    }

                    RuleSetUpdates.versionFile(outFile).apply {
                        if (isFile) delete()
                        createNewFile()
                        FileWriter(this).use { it.write(RuleSetUpdates.IMPORTED) }
                    }

                    reloadAssets()
                }.onFailure {
                    Logs.w(it)
                    onMainDispatcher {
                        if (!isFinishing && !isDestroyed) {
                            alert(it.readableMessage).tryToShow()
                        }
                    }
                }
            }
        }
    }

    // The folder's read under way: a newer one replaces it.
    private var reading: Job? = null

    /** Reads the folder again, the versions too, off the main thread; from any thread. The list changes on the main thread. */
    fun reloadAssets() {
        lifecycleScope.launch {
            reading?.cancel()
            reading = coroutineContext.job
            val fresh = withContext(Dispatchers.IO) {
                val filesDir = getExternalFilesDir(null) ?: filesDir
                val files = filesDir.listFiles()
                    ?.filter { it.isFile && it.name.endsWith(".db") && it.name !in assetNames }
                (assetNames.map { File(filesDir, it) } + files.orEmpty()).map { RuleSetFile(it, localVersion(it)) }
            }
            assets = fresh.filter { it.file !in pendingRemovals }
        }
    }

    private fun localVersion(file: File): String {
        val versionFile = RuleSetUpdates.versionFile(file)
        if (!file.isFile) return "<unknown>"
        if (!versionFile.isFile) return "Unknown-" + DateFormat.getDateFormat(app).format(Date(file.lastModified()))
        return try {
            versionFile.readText().trim()
        } catch (e: Throwable) {
            Logs.w(e)
            "<unknown>"
        }
    }

    override fun onResume() {
        super.onResume()
        reloadAssets()
    }
}

/** Test tags of Rule sets: the list, each file's row and the weekly update's switch. */
const val RULE_SETS_LIST = "rule_sets_list"
const val RULE_SET = "rule_set"
const val RULE_SETS_AUTO = "rule_sets_auto"
