package xyz.nekobyte.nekobox.ui.profile

import android.content.Context
import android.content.Intent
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.lifecycle.viewModelScope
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
import xyz.nekobyte.nekobox.fmt.NativeXray
import xyz.nekobyte.nekobox.group.UnsupportedEntryException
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
 * [dnsRulesIntent] opens a pair of plain-text DNS lists instead, independent of both JSON stores.
 */
class ConfigEditActivity : ThemedActivity() {

    /** The document being edited and whether it changed, kept across a recreation in this process; never saved state. */
    class Draft : ViewModel() {
        // The document itself, with its undo history; the configuration can hold passwords, so it is never parceled.
        var content: Content? = null
        internal var rules: DnsRulesDraft? = null
        var dirty = false
    }

    private val draft by viewModels<Draft>()
    var dirty
        get() = draft.rules?.changed() ?: draft.dirty
        set(value) {
            draft.dirty = value
        }
    var key = Key.SERVER_CONFIG
    var useConfigStore = false

    class UnsavedChangesDialogFragment : AlertDialogFragment<Empty>() {
        override fun AlertDialog.Builder.prepare() {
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == ACTION_DNS_RULES) {
            if (savedInstanceState != null && draft.rules == null) {
                finish()
                return
            }
            if (draft.rules == null) draft.rules = DnsRulesDraft(intent.getStringExtra(DNS_PACKAGE))
        } else {
            intent?.extras?.apply {
                getString("key")?.let { key = it }
                getString("useConfigStore")?.let { useConfigStore = true }
            }
            if (!useConfigStore && savedInstanceState != null && savedInstanceState.getString(DRAFT_STORE) != DataStore.profileCacheStoreId) {
                // The draft this text came from ended with the process that held it.
                finish()
                return
            }
        }
        onBackPressedDispatcher.addCallback(this) {
            val rules = draft.rules
            if (rules?.saving == true || rules?.saved == true) return@addCallback
            if (dirty) {
                UnsavedChangesDialogFragment().show(supportFragmentManager, null)
            } else {
                finish()
            }
        }
        TextMateSetup.ensureInitialized(this)
        setContent { NekoTheme { Screen() } }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (draft.rules == null) outState.putString(DRAFT_STORE, DataStore.profileCacheStoreId)
    }

    @Composable
    private fun Screen() {
        val rules = draft.rules
        if (rules?.saved == true) {
            LaunchedEffect(Unit) {
                setResult(RESULT_OK)
                finish()
            }
        }
        NekoScaffold(
            stringResource(if (rules == null) R.string.config_settings else R.string.dns_filter_rules),
            {},
            0.dp,
            onUp = onBackPressedDispatcher::onBackPressed,
            upIcon = R.drawable.ic_close,
            upDescription = stringResource(R.string.close),
            actions = { glass ->
                if (rules != null) {
                    BarButton(R.drawable.ic_info, stringResource(R.string.dns_editor_help), {
                        MaterialAlertDialogBuilder(this@ConfigEditActivity).setTitle(R.string.dns_filter_rules)
                            .setMessage(R.string.dns_filter_rule_hint).setPositiveButton(android.R.string.ok, null).show()
                    }, glass = glass)
                }
                BarButton(R.drawable.ic_check, stringResource(if (rules == null) R.string.apply else R.string.dns_filter_save), ::saveAndExit, glass = glass)
            },
            pinned = if (rules == null) {
                null
            } else {
                { glass ->
                    DnsRulesTabs(rules, glass) { document -> editor?.let { rules.select(it, document) } }
                }
            },
            liveGlass = false,
        ) { padding ->
            // The keyboard shrinks the editor, so the tool row stays above it.
            Column(
                Modifier.fillMaxSize()
                    .padding(top = padding.calculateTopPadding())
                    .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars).only(WindowInsetsSides.Bottom)),
            ) {
                rules?.error?.let { problem ->
                    DnsRulesProblem(problem)
                    LaunchedEffect(problem) {
                        val view = editor ?: return@LaunchedEffect
                        view.isEditable = true
                        val document = problem.document ?: return@LaunchedEffect
                        if (problem.focused) return@LaunchedEffect
                        rules.select(view, document)
                        view.requestFocus()
                        view.setSelection(problem.line - 1, 0)
                        problem.focused = true
                    }
                }
                AndroidView(::codeEditor, Modifier.weight(1f).fillMaxWidth().testTag(CONFIG_EDITOR))
                if (rules?.saving == true) {
                    Box(Modifier.fillMaxWidth().size(48.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) }
                } else {
                    Tools(rules != null)
                }
            }
        }
    }

    private fun codeEditor(context: Context) = CodeEditor(context).apply {
        // Its text is the configuration, which stays out of the saved state.
        isSaveEnabled = false
        if (Build.VERSION.SDK_INT >= 26) importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
        typefaceText = Typeface.MONOSPACE
        isWordwrap = false
        TextMateSetup.applyTheme(this, Theme.usingNightMode())
        editor = this
        val rules = draft.rules
        if (rules != null) {
            isLineNumberEnabled = true
            isSaveFromParentEnabled = false
            rules.current.show(this)
            isEditable = !rules.saving && !rules.saved
            subscribeAlways<ContentChangeEvent> {
                // Loading the other tab's document is not a user edit.
                if (text === rules.current.content) rules.error = null
            }
            return@apply
        }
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
    }

    @Composable
    private fun Tools(dns: Boolean) {
        val on = MaterialTheme.colorScheme.onPrimary
        Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.primary), verticalAlignment = Alignment.CenterVertically) {
            if (!dns) Tool(R.drawable.ic_keyboard_tab, R.string.insert_tab) { editor?.insertText("\t", 1) }
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                val keys = if (dns) listOf("*.", ".", "-", "_") else "{},:_\"".map(Char::toString)
                for (char in keys) {
                    val label = when (char) {
                        "*." -> stringResource(R.string.dns_editor_wildcard)
                        "." -> stringResource(R.string.dns_editor_dot)
                        "-" -> stringResource(R.string.dns_editor_hyphen)
                        "_" -> if (dns) stringResource(R.string.dns_editor_underscore) else char
                        else -> char
                    }
                    Box(
                        Modifier.size(48.dp).clickable(role = Role.Button) { editor?.insertText(char, char.length) }.semantics { contentDescription = label },
                        contentAlignment = Alignment.Center,
                    ) { Text(char, color = on, fontSize = 16.sp, fontFamily = FontFamily.Monospace) }
                }
            }
            Tool(R.drawable.ic_undo, R.string.undo) { editor?.takeIf { it.canUndo() }?.undo() }
            Tool(R.drawable.ic_redo, R.string.redo) { editor?.takeIf { it.canRedo() }?.redo() }
            if (!dns) {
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
    }

    @Composable
    private fun Tool(icon: Int, description: Int, onClick: () -> Unit) {
        Box(Modifier.size(48.dp).clickable(role = Role.Button) { runCatching(onClick) }, contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), stringResource(description), Modifier.size(24.dp), MaterialTheme.colorScheme.onPrimary)
        }
    }

    override fun onDestroy() {
        editor?.let { draft.rules?.current?.rememberSelection(it) }
        super.onDestroy()
        // sora-editor requires release() to free its background worker thread/resources.
        editor?.release()
    }

    // Null when there is nothing to save yet (the code view is not made) or the text is not JSON, which a dialog says.
    fun formatText(): String? {
        if (draft.rules != null) return null
        val editor = editor ?: return null
        val nativeXray = intent.getBooleanExtra(EXTRA_NATIVE_XRAY, false)
        return try {
            formatDraft(editor.text.toString(), nativeXray)
        } catch (e: Exception) {
            MaterialAlertDialogBuilder(this).setTitle(R.string.error_title)
                .setMessage(if (nativeXray && e !is UnsupportedEntryException) getString(R.string.native_xray_invalid) else e.readableMessage).show()
            null
        }
    }

    fun saveAndExit() {
        draft.rules?.let { rules ->
            editor?.isEditable = false
            rules.save(draft.viewModelScope)
            return
        }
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
        internal const val EXTRA_NATIVE_XRAY = "nativeXray"

        internal fun formatDraft(text: String, nativeXray: Boolean): String {
            if (text.isBlank()) return ""
            // JSONObject would silently drop duplicate keys and trailing input before the profile could reject them.
            if (nativeXray) NativeXray.convert(text)
            return JSONObject(text).toStringPretty()
        }

        private const val DRAFT_STORE = "draftStore"
        private const val ACTION_DNS_RULES = "xyz.nekobyte.nekobox.EDIT_DNS_RULES"
        private const val DNS_PACKAGE = "dnsPackage"

        fun dnsRulesIntent(context: Context, packageName: String? = null): Intent = Intent(context, ConfigEditActivity::class.java).setAction(ACTION_DNS_RULES).putExtra(DNS_PACKAGE, packageName)

        /** Test tag of the code editor. */
        const val CONFIG_EDITOR = "config_editor"
    }
}
