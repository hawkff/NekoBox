package xyz.nekobyte.nekobox.ui

import android.os.Bundle
import android.provider.OpenableColumns
import android.system.Os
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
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
import libcore.Libcore
import org.json.JSONObject
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.throughRunningProxy
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.alert
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.filterIsInstance
import xyz.nekobyte.nekobox.ktx.getStr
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
import xyz.nekobyte.nekobox.widget.UndoSnackbarManager
import java.io.File
import java.io.FileWriter
import java.util.Date
import java.util.Locale

private const val MAX_HTTP_JSON_BYTES = 10L * 1024 * 1024
private const val MAX_RULE_ASSET_BYTES = 256L * 1024 * 1024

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
                            items(assets, { it.file.name }) { AssetRow(it, Modifier.animateItem(fadeOutSpec = null)) }
                        }
                    }
                }
            }
        }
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
                updateAsset(file, File(file.parentFile, "${file.nameWithoutExtension}.version.txt"), asset.version)
            }.onFailure {
                onMainDispatcher {
                    alert(it.readableMessage).tryToShow()
                }
            }
            onMainDispatcher { updating = updating - file.name }
        }
    }

    val assetNames = arrayOf("geoip.db", "geosite.db")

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

                    File(outFile.parentFile, outFile.nameWithoutExtension + ".version.txt").apply {
                        if (isFile) delete()
                        createNewFile()
                        FileWriter(this).use { it.write("Custom") }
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
        val versionFile = File(file.parentFile, "${file.nameWithoutExtension}.version.txt")
        if (!file.isFile) return "<unknown>"
        if (!versionFile.isFile) return "Unknown-" + DateFormat.getDateFormat(app).format(Date(file.lastModified()))
        return try {
            versionFile.readText().trim()
        } catch (e: Throwable) {
            Logs.w(e)
            "<unknown>"
        }
    }

    private fun replaceAssetFile(tempFile: File, targetFile: File) {
        try {
            Os.rename(tempFile.absolutePath, targetFile.absolutePath)
        } catch (e: Exception) {
            error("Unable to save the route asset: ${e.readableMessage}")
        }
    }

    private val rulesProviders = listOf(
        RuleAssetsProvider(
            "SagerNet/sing-geoip",
            "SagerNet/sing-geosite",
        ),
        RuleAssetsProvider(
            "soffchen/sing-geoip",
            "soffchen/sing-geosite",
        ),
        RuleAssetsProvider(
            "Chocolate4U/Iran-sing-box-rules",
        ),
        RuleAssetsProvider(
            "L11R/antizapret-sing-box-geo",
        ),
    )

    suspend fun updateAsset(file: File, versionFile: File, localVersion: String) {
        if (DataStore.rulesProvider == 4) {
            return updateCustomAsset(file, versionFile)
        }
        val fileName = file.name
        val repo = rulesProviders[DataStore.rulesProvider].repoByFileName[fileName]

        val client = Libcore.newHttpClient().apply {
            keepAlive()
            throughRunningProxy()
        }

        try {
            var response = client.newRequest().apply {
                setURL("https://api.github.com/repos/$repo/releases/latest")
            }.execute()

            val release = JSONObject(response.getContentStringLimited(MAX_HTTP_JSON_BYTES))
            val tagName = release.optString("tag_name")

            if (tagName == localVersion) {
                onMainDispatcher {
                    snackbar(R.string.route_asset_no_update).show()
                }
                return
            }

            val releaseAssets = release.getJSONArray("assets").filterIsInstance<JSONObject>()
            val assetToDownload = releaseAssets.find {
                val assetName = it.getStr("name")
                assetName == fileName || assetName == "$fileName.xz"
            } ?: error("File $fileName not found in release ${release["url"]}")
            val downloadName = assetToDownload.getStr("name") ?: error("Release asset is missing a name")
            val browserDownloadUrl = assetToDownload.getStr("browser_download_url")
                ?: error("Release asset $downloadName is missing a download URL")

            response = client.newRequest().apply {
                setURL(browserDownloadUrl)
            }.execute()

            val cacheFile = File(file.parentFile, fileName + ".tmp")
            cacheFile.parentFile?.mkdirs()

            try {
                response.writeToLimited(cacheFile.canonicalPath, MAX_RULE_ASSET_BYTES)

                if (downloadName.endsWith(".xz")) {
                    val unpackedFile = File(file.parentFile, file.nameWithoutExtension + ".unxz.tmp")
                    try {
                        // Libcore.unxz enforces the same 256 MB cap (defaultUnxzFileLimit)
                        // and fails before writing if exceeded, so no extra size check here.
                        Libcore.unxz(cacheFile.absolutePath, unpackedFile.absolutePath)
                        replaceAssetFile(unpackedFile, file)
                    } finally {
                        if (unpackedFile.exists()) unpackedFile.delete()
                    }
                } else {
                    replaceAssetFile(cacheFile, file)
                }

                versionFile.writeText(tagName)
            } finally {
                if (cacheFile.exists()) cacheFile.delete()
            }

            reloadAssets()

            onMainDispatcher {
                snackbar(R.string.route_asset_updated).show()
            }
        } finally {
            client.close()
        }
    }

    suspend fun updateCustomAsset(file: File, versionFile: File) {
        val fileName = file.name
        val url: String = if (fileName == "geoip.db") {
            DataStore.rulesGeoipUrl
        } else if (fileName == "geosite.db") {
            DataStore.rulesGeositeUrl
        } else {
            return
        }
        val client = Libcore.newHttpClient().apply {
            keepAlive()
            throughRunningProxy()
        }
        try {
            val response = client.newRequest().apply {
                setURL(url)
            }.execute()
            val cacheFile = File(file.parentFile, fileName + ".tmp")
            cacheFile.parentFile?.mkdirs()
            try {
                response.writeToLimited(cacheFile.canonicalPath, MAX_RULE_ASSET_BYTES)
                replaceAssetFile(cacheFile, file)

                val currentDate = java.text.SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
                versionFile.writeText(currentDate)
            } finally {
                if (cacheFile.exists()) cacheFile.delete()
            }

            reloadAssets()
            onMainDispatcher {
                snackbar(R.string.route_asset_updated).show()
            }
        } finally {
            client.close()
            // if (versionFile.isFile) {
            //     versionFile.delete()
            // }
        }
    }

    override fun onResume() {
        super.onResume()
        reloadAssets()
    }

    private data class RuleAssetsProvider(
        val repoByFileName: Map<String, String>,
    ) {
        constructor(
            geoipRepo: String,
            geositeRepo: String = geoipRepo,
        ) : this(
            mapOf(
                "geoip.db" to geoipRepo,
                "geosite.db" to geositeRepo,
            ),
        )
    }
}

/** Test tags of Rule sets: the list and each file's row. */
const val RULE_SETS_LIST = "rule_sets_list"
const val RULE_SET = "rule_set"
