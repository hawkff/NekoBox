package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Parcelable
import androidx.activity.compose.BackHandler
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.viewModels
import androidx.annotation.VisibleForTesting
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.core.util.AtomicFile
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.proto.tailcatLabel
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.group.ImportPreview
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ui.compose.LOADED_IN
import xyz.nekobyte.nekobox.ui.compose.LOADED_OUT
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.UUID

/**
 * The one import preview: every parsed profile with a checkbox, the ones the target group or an earlier entry already
 * holds unticked, and the parse's summary on top. Import stores the ticked ones into the group pinned when the preview
 * was made and answers with an [ImportResult]; closing it stores nothing. The profiles wait in [PendingImports], so the
 * preview comes back after process death with what was ticked.
 */
class ImportPreviewActivity : ThemedActivity() {
    companion object {
        private const val EXTRA_PENDING = "xyz.nekobyte.nekobox.ImportPreviewActivity.PENDING"
        private const val EXTRA_TARGET = "xyz.nekobyte.nekobox.ImportPreviewActivity.TARGET"
        private const val EXTRA_RESULT = "xyz.nekobyte.nekobox.ImportPreviewActivity.RESULT"
        private const val TICKED = "ticked"

        /**
         * The preview of [beans], with [summary] (the parse's [describe], none for a source without one) on top; both
         * wait in the pending file, out of the intent. Reads the target group, then writes the file, so it runs off the
         * main thread.
         */
        fun intent(context: Context, beans: List<AbstractBean>, summary: String? = null): Intent {
            val target = importTarget()
            return Intent(context, ImportPreviewActivity::class.java)
                .putExtra(EXTRA_TARGET, target)
                .putExtra(EXTRA_PENDING, PendingImports.write(beans, summary))
        }

        /**
         * Opens the preview made by [intent] through [launcher] when [open]; otherwise, or when it cannot start, removes its
         * profiles. True when it opened.
         */
        fun launch(launcher: ActivityResultLauncher<Intent>, intent: Intent, open: Boolean): Boolean {
            if (open) {
                try {
                    launcher.launch(intent)
                    return true
                } catch (e: RuntimeException) {
                    Logs.w(e)
                }
            }
            discard(intent)
            return false
        }

        private fun discard(intent: Intent) {
            intent.getStringExtra(EXTRA_PENDING)?.let(PendingImports::delete)
        }

        /** What the parse keeps and drops; it names no value from the source. */
        fun describe(context: Context, preview: ImportPreview): String = buildString {
            append(context.getString(R.string.import_preview_accepted, preview.acceptedCount))
            if (preview.accepted.isNotEmpty()) {
                append(preview.accepted.entries.joinToString(", ", " (", ")") { "${it.key} ${it.value}" })
            }
            for ((reason, count) in preview.skipped) {
                append('\n')
                append(
                    context.getString(
                        when (reason) {
                            ImportPreview.Reason.BUILTIN -> R.string.import_preview_skipped_builtin
                            ImportPreview.Reason.UNPARSED -> R.string.import_preview_skipped_unparsed
                        },
                        count,
                    ),
                )
            }
            if (preview.reasons.isNotEmpty()) append('\n').append(context.getString(R.string.subscription_import_reasons, preview.reasons.joinToString(", ")))
            if (preview.behaviorDiffers) {
                val sections = preview.dropped.joinToString(", ") { context.getString(it.title) }
                append("\n\n").append(context.getString(R.string.import_preview_dropped, sections))
            }
        }

        // The group selectedGroupForImport stores into, without making one or storing a selection: 0 when there is none,
        // made on Import.
        private fun importTarget(): Long {
            val groups = ProfileDatabase.groupDao.allGroups()
            val selected = DataStore.configurationStore.getLong(Key.PROFILE_GROUP, -1)
            val current = groups.find { it.id == selected } ?: groups.firstOrNull()
            return current?.takeIf { it.type == GroupType.BASIC }?.id ?: groups.find { it.type == GroupType.BASIC }?.id ?: 0L
        }
    }

    /** The preview's answer: [count] profiles went to the group [groupId], named [groupName]; [tailcat], one is Tailcat. */
    @Parcelize
    data class ImportResult(val groupId: Long, val groupName: String, val count: Int, val tailcat: Boolean) : Parcelable

    /** Opens a preview made by [intent]; null when it was closed without importing. */
    class Review : ActivityResultContract<Intent, ImportResult?>() {
        override fun createIntent(context: Context, input: Intent) = input

        override fun parseResult(resultCode: Int, intent: Intent?) = intent?.takeIf { resultCode == Activity.RESULT_OK }?.let { IntentCompat.getParcelableExtra(it, EXTRA_RESULT, ImportResult::class.java) }
    }

    /** One parsed profile as the list shows it. */
    data class Entry(val name: String, val type: String, val duplicate: ImportPreview.Duplicate?)

    /** The pending profiles and what is ticked (in the saved state); the store, which a rotation does not stop. */
    class Model(private val saved: SavedStateHandle) : ViewModel() {
        private val pending: String = saved[EXTRA_PENDING]!!

        // 0: none yet, made with the profiles on Import.
        private var target: Long = saved[EXTRA_TARGET] ?: 0L
        private var beans = emptyList<AbstractBean>()

        /** The parse's summary, from the pending file. */
        var summary by mutableStateOf<String?>(null)
            private set

        /** Null until read. */
        var rows by mutableStateOf<List<Entry>?>(null)
            private set
        var groupName by mutableStateOf("")
            private set
        var ticked by mutableStateOf(BooleanArray(0))
            private set
        var storing by mutableStateOf(false)
            private set

        /** The pending file is gone (stored already, or swept): nothing to show. */
        val gone = MutableStateFlow(false)
        val result = MutableStateFlow<ImportResult?>(null)
        val refusals = Channel<String>(Channel.UNLIMITED)

        init {
            viewModelScope.launch {
                withContext(Dispatchers.IO) {
                    try {
                        val waiting = PendingImports.read(pending) ?: return@withContext null
                        val read = waiting.beans
                        val group = ProfileDatabase.groupDao.getById(target)
                        val existing = group?.let { ProfileDatabase.proxyDao.getByGroup(it.id).map(ProxyEntity::requireBean) }.orEmpty()
                        val duplicates = ImportPreview.duplicates(existing, read)
                        Triple(waiting, group?.displayName().orEmpty(), read.mapIndexed { index, bean -> Entry(name(bean, index), ProxyEntity().putBean(bean).displayType(), duplicates[index]) })
                    } catch (e: Exception) {
                        // A cut or unreadable file shows nothing, as a gone one.
                        Logs.w(e)
                        null
                    }
                }?.let { (waiting, name, shown) ->
                    val read = waiting.beans
                    beans = read
                    summary = waiting.summary
                    groupName = name
                    // Kept from the start, so a restore shows these ticks even if the group changed meanwhile.
                    tick(saved.get<BooleanArray>(TICKED)?.takeIf { it.size == read.size } ?: BooleanArray(read.size) { shown[it].duplicate == null })
                    rows = shown
                } ?: run { gone.value = true }
            }
        }

        // A Tailcat profile's name can hold its address or key: shown as the Tailcat screen shows it.
        private fun name(bean: AbstractBean, index: Int) = if (bean is TailcatBean) tailcatLabel(bean.displayName(), "#${index + 1}") else bean.displayName()

        // A started store took the ticks it saw: they stay as they are until it ends.
        fun toggle(index: Int) {
            if (!storing) tick(ticked.copyOf().also { it[index] = !it[index] })
        }

        fun tickAll(on: Boolean) {
            if (!storing) tick(BooleanArray(ticked.size) { on })
        }

        private fun tick(value: BooleanArray) {
            ticked = value
            saved[TICKED] = value
        }

        fun store() {
            if (storing || rows == null) return
            storing = true
            val chosen = beans.filterIndexed { index, _ -> ticked[index] }
            viewModelScope.launch {
                // Leaving the screen does not stop a store that started.
                result.value = withContext(Dispatchers.IO + NonCancellable) {
                    val (group, made) = try {
                        storeOrExplain({ refusals.send(it) }) { ProfileManager.insertProfiles(target, chosen) } ?: return@withContext null
                    } catch (e: Exception) {
                        Logs.w(e)
                        refusals.send(e.readableMessage)
                        return@withContext null
                    }
                    PendingImports.delete(pending)
                    // Stored: a screen that fails to hear of it does not make the import fail, or offer it again.
                    try {
                        if (made != null) GroupManager.iterator { groupAdd(made) }
                        GroupManager.postReload(group)
                    } catch (e: Exception) {
                        Logs.w(e)
                    }
                    ImportResult(group, made?.displayName() ?: ProfileDatabase.groupDao.getById(group)?.displayName().orEmpty(), chosen.size, chosen.any { it is TailcatBean })
                }
                result.value?.let {
                    target = it.groupId
                    saved[EXTRA_TARGET] = it.groupId
                }
                storing = false
            }
        }
    }

    @VisibleForTesting
    internal val model by viewModels<Model>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setComposeContent { NekoTheme { ImportPreviewScreen(model, ::finish) } }
        lifecycleScope.launch { model.refusals.receiveAsFlow().collect { snackbar(it).show() } }
        lifecycleScope.launch {
            val done = model.result.filterNotNull().first()
            setResult(RESULT_OK, Intent().putExtra(EXTRA_RESULT, done))
            finish()
        }
        lifecycleScope.launch {
            model.gone.first { it }
            finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Closed, imported or ended by the app: the profiles no longer wait. Process death leaves them for the restore.
        if (isFinishing) discard(intent)
    }
}

@Composable
private fun ImportPreviewScreen(model: ImportPreviewActivity.Model, close: () -> Unit) {
    // A started store finishes first; the screen closes with its answer.
    BackHandler(model.storing) {}
    NekoScaffold(
        stringResource(R.string.import_preview_title),
        onOpenDrawer = {},
        bottomRoom = 0.dp,
        onUp = { if (!model.storing) close() },
        upIcon = R.drawable.ic_close,
        upDescription = stringResource(android.R.string.cancel),
        liveGlass = false,
    ) { padding ->
        val read = model.rows
        AnimatedVisibility(read != null, enter = LOADED_IN, exit = LOADED_OUT) { read?.let { ImportEntries(model, it, padding) } }
    }
}

@Composable
private fun ImportEntries(model: ImportPreviewActivity.Model, rows: List<ImportPreviewActivity.Entry>, padding: PaddingValues) {
    val ticked = model.ticked
    val count = ticked.count { it }
    val storing = model.storing
    val duplicates = rows.indices.count { rows[it].duplicate != null && !ticked[it] }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f).testTag(IMPORT_LIST), contentPadding = PaddingValues(top = padding.calculateTopPadding() + 8.dp, bottom = 8.dp)) {
            model.summary?.let { item { Text(it, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium) } }
            if (duplicates > 0) {
                item {
                    Text(
                        pluralStringResource(R.plurals.import_preview_duplicates, duplicates, duplicates),
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
            }
            item {
                Row(Modifier.padding(horizontal = 8.dp)) {
                    TextButton({ model.tickAll(true) }, enabled = !storing) { Text(stringResource(R.string.import_preview_select_all)) }
                    TextButton({ model.tickAll(false) }, enabled = !storing) { Text(stringResource(R.string.import_preview_select_none)) }
                }
            }
            itemsIndexed(rows, key = { index, _ -> index }) { index, row -> ImportRow(row, model.groupName, ticked[index], !storing) { model.toggle(index) } }
        }
        Button(
            model::store,
            Modifier.fillMaxWidth().padding(start = 16.dp, top = 8.dp, end = 16.dp, bottom = padding.calculateBottomPadding() + 16.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }.testTag(IMPORT_CONFIRM),
            enabled = count > 0 && !storing,
            shape = RoundedCornerShape(12.dp),
        ) { Text(pluralStringResource(R.plurals.import_preview_import, count, count)) }
    }
}

@Composable
private fun ImportRow(row: ImportPreviewActivity.Entry, groupName: String, ticked: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    val why = when (row.duplicate) {
        ImportPreview.Duplicate.IN_GROUP -> stringResource(R.string.import_preview_in_group, groupName)
        ImportPreview.Duplicate.IN_IMPORT -> stringResource(R.string.import_preview_repeated)
        null -> null
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(ticked, enabled, Role.Checkbox) { onToggle() }.testTag(IMPORT_ROW).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(row.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(row.type, why).joinToString(" · "), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.width(8.dp))
        Checkbox(ticked, null, enabled = enabled)
    }
}

/**
 * Parsed profiles waiting in a preview, each in an app-only file under noBackupFilesDir, as the database keeps them
 * (passwords and keys included, which is why they stay out of saved state and intents), with the parse's summary. A file
 * lives until its preview closes; each time a preview opens or comes back it is touched, and one untouched for a week is
 * removed when the next import starts.
 */
internal object PendingImports {
    private const val WEEK = 7 * 24 * 60 * 60 * 1000L
    private val directory get() = File(app.noBackupFilesDir, "import-pending")

    class Pending(val summary: String?, val beans: List<AbstractBean>)

    fun write(beans: List<AbstractBean>, summary: String?): String {
        // The folder is the app's only: its files need no permissions of their own.
        val dir = directory.apply { mkdirs() }.ownerOnly()
        val stale = System.currentTimeMillis() - WEEK
        dir.listFiles()?.filter { it.lastModified() < stale }?.forEach { it.delete() }
        val name = UUID.randomUUID().toString()
        // Written whole under another name and then renamed: a kill midway leaves no part under this one.
        val file = AtomicFile(File(dir, name))
        val stream = file.startWrite()
        try {
            DataOutputStream(stream.buffered()).run {
                writeBoolean(summary != null)
                if (summary != null) {
                    summary.toByteArray().let {
                        writeInt(it.size)
                        write(it)
                    }
                }
                writeInt(beans.size)
                for (bean in beans) {
                    val bytes = KryoConverters.serialize(ProxyEntity().putBean(bean.applyDefaultValues()))
                    writeInt(bytes.size)
                    write(bytes)
                }
                flush()
            }
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
        return name
    }

    /** What waits under [name], or null when its file is gone. Touches it, so the sweep keeps it. */
    fun read(name: String): Pending? {
        val file = file(name)?.takeIf { it.baseFile.isFile } ?: return null
        file.baseFile.setLastModified(System.currentTimeMillis())
        return DataInputStream(file.openRead().buffered()).use { input ->
            fun bytes() = ByteArray(input.readInt()).also(input::readFully)
            val summary = if (input.readBoolean()) String(bytes()) else null
            Pending(summary, List(input.readInt()) { KryoConverters.deserialize(ProxyEntity(), bytes()).requireBean() })
        }
    }

    fun delete(name: String) {
        file(name)?.delete()
    }

    // Only this app may read or write in it, whatever the process's umask.
    private fun File.ownerOnly() = apply {
        setReadable(false, false)
        setWritable(false, false)
        setExecutable(false, false)
        setReadable(true, true)
        setWritable(true, true)
        setExecutable(true, true)
    }

    // Only a name this object made: nothing outside the folder.
    private fun file(name: String) = runCatching { UUID.fromString(name) }.getOrNull()?.takeIf { it.toString() == name }?.let { AtomicFile(File(directory, name)) }
}

const val IMPORT_LIST = "import_list"
const val IMPORT_ROW = "import_row"
const val IMPORT_CONFIRM = "import_confirm"
