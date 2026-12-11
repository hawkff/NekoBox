package xyz.nekobyte.nekobox.ui.profile

import android.content.DialogInterface
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.ViewModel
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.langs.textmate.TextMateLanguage
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.subscribeAlways
import org.json.JSONObject
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ktx.toStringPretty
import xyz.nekobyte.nekobox.ui.AlertDialogFragment
import xyz.nekobyte.nekobox.ui.Empty
import xyz.nekobyte.nekobox.ui.ThemedActivity
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.utils.Theme

/**
 * A JSON configuration in the code editor (Sora, a View in the Compose screen): a Config profile's, a profile's custom
 * JSON or a rule's, from the editors' draft store under the extra "key", or with "useConfigStore" a setting's. The text
 * can hold passwords, so it never goes into the saved state: an editor of a draft that ended with its process closes.
 */
class ConfigEditActivity : ThemedActivity() {

    /** The document being edited and whether it changed, kept across a recreation in this process; never saved state. */
    class Draft : ViewModel() {
        // The document itself, with its undo history; the configuration can hold passwords, so it is never parceled.
        var content: Content? = null
        var dirty = false
    }

    private val draft by viewModels<Draft>()
    var dirty
        get() = draft.dirty
        set(value) {
            draft.dirty = value
        }
    var key = Key.SERVER_CONFIG
    var useConfigStore = false

    class UnsavedChangesDialogFragment : AlertDialogFragment<Empty, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.unsaved_changes_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                (requireActivity() as ConfigEditActivity).saveAndExit()
            }
            setNegativeButton(R.string.no) { _, _ ->
                requireActivity().finish()
            }
            setNeutralButton(android.R.string.cancel, null)
        }
    }

    private var editor: CodeEditor? = null

    override fun canSwipeBack() = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent?.extras?.apply {
            getString("key")?.let { key = it }
            getString("useConfigStore")?.let { useConfigStore = true }
        }
        if (!useConfigStore && savedInstanceState != null && savedInstanceState.getString(DRAFT_STORE) != DataStore.profileCacheStoreId) {
            // The draft this text came from ended with the process that held it.
            finish()
            return
        }
        onBackPressedDispatcher.addCallback(this) {
            if (dirty) {
                UnsavedChangesDialogFragment().apply { key() }.show(supportFragmentManager, null)
            } else {
                finish()
            }
        }
        TextMateSetup.ensureInitialized(this)
        setContent { NekoTheme { Screen() } }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(DRAFT_STORE, DataStore.profileCacheStoreId)
    }

    @Composable
    private fun Screen() {
        NekoScaffold(
            stringResource(R.string.config_settings),
            {},
            0.dp,
            onUp = onBackPressedDispatcher::onBackPressed,
            upIcon = R.drawable.ic_close,
            upDescription = stringResource(R.string.close),
            actions = { glass -> BarButton(R.drawable.ic_check, stringResource(R.string.apply), ::saveAndExit, glass = glass) },
            liveGlass = false,
        ) { padding ->
            // The keyboard shrinks the editor, so the tool row stays above it.
            Column(
                Modifier.fillMaxSize()
                    .padding(top = padding.calculateTopPadding())
                    .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars).only(WindowInsetsSides.Bottom)),
            ) {
                AndroidView(::codeEditor, Modifier.weight(1f).fillMaxWidth().testTag(CONFIG_EDITOR))
                Tools()
            }
        }
    }

    private fun codeEditor(context: android.content.Context) = CodeEditor(context).apply {
        // Its text is the configuration, which stays out of the saved state.
        isSaveEnabled = false
        if (Build.VERSION.SDK_INT >= 26) importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
        typefaceText = Typeface.MONOSPACE
        isWordwrap = false
        TextMateSetup.applyTheme(this, Theme.usingNightMode())
        setEditorLanguage(TextMateLanguage.create(TextMateSetup.SCOPE_JSON, true))
        // Rebuilt in this process, the editor goes on with the same document, so Undo still reaches what was typed before.
        val kept = draft.content
        if (kept != null) {
            setText(kept, true, null)
        } else {
            setText(
                if (useConfigStore) {
                    DataStore.configurationStore.getString(key)
                } else {
                    DataStore.profileCacheStore.getString(key)
                } ?: "",
            )
        }
        draft.content = text
        subscribeAlways<ContentChangeEvent> {
            if (!dirty) {
                dirty = true
                DataStore.dirty = true
            }
        }
        editor = this
    }

    // Tab, the keys JSON needs that a phone keyboard hides, undo, redo and format, on the primary color.
    @Composable
    private fun Tools() {
        val on = MaterialTheme.colorScheme.onPrimary
        Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.primary), verticalAlignment = Alignment.CenterVertically) {
            Tool(R.drawable.ic_keyboard_tab, R.string.insert_tab) { editor?.insertText("\t", 1) }
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                for (char in "{},:_\"".map(Char::toString)) {
                    Box(
                        Modifier.size(48.dp).clickable(role = Role.Button) { editor?.insertText(char, char.length) }.semantics { contentDescription = char },
                        contentAlignment = Alignment.Center,
                    ) { Text(char, color = on, fontSize = 16.sp, fontFamily = FontFamily.Monospace) }
                }
            }
            Tool(R.drawable.ic_undo, R.string.undo) { editor?.takeIf { it.canUndo() }?.undo() }
            Tool(R.drawable.ic_redo, R.string.redo) { editor?.takeIf { it.canRedo() }?.redo() }
            Tool(R.drawable.ic_format_align_left, R.string.format) {
                formatText()?.let { formatted ->
                    editor?.let {
                        it.setText(formatted)
                        draft.content = it.text
                    }
                }
            }
        }
    }

    @Composable
    private fun Tool(icon: Int, description: Int, onClick: () -> Unit) {
        Box(Modifier.size(48.dp).clickable(role = Role.Button) { runCatching(onClick) }, contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), stringResource(description), Modifier.size(24.dp), MaterialTheme.colorScheme.onPrimary)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // sora-editor requires release() to free its background worker thread/resources.
        editor?.release()
    }

    // Null when there is nothing to save yet (the code view is not made) or the text is not JSON, which a dialog says.
    fun formatText(): String? {
        val editor = editor ?: return null
        try {
            val txt = editor.text.toString()
            if (txt.isBlank()) {
                return ""
            }
            return JSONObject(txt).toStringPretty()
        } catch (e: Exception) {
            MaterialAlertDialogBuilder(this).setTitle(R.string.error_title)
                .setMessage(e.readableMessage).show()
            return null
        }
    }

    fun saveAndExit() {
        formatText()?.let {
            if (useConfigStore) {
                DataStore.configurationStore.putString(key, it)
            } else {
                DataStore.profileCacheStore.putString(key, it)
            }
            // Saved, not just left: the caller takes the text.
            setResult(RESULT_OK)
            finish()
        }
    }

    companion object {
        private const val DRAFT_STORE = "draftStore"

        /** Test tag of the code editor. */
        const val CONFIG_EDITOR = "config_editor"
    }
}
