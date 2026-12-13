package xyz.nekobyte.nekobox.ui.profile

import androidx.annotation.StringRes
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.widget.CodeEditor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.dns.DnsRulePair
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.ui.compose.GlassHost
import xyz.nekobyte.nekobox.ui.compose.glassPane
import xyz.nekobyte.nekobox.ui.dns.parseDnsFilterRules

/** Both documents live in the activity's ViewModel, never in a Bundle or the profile draft store. */
internal class DnsRulesDraft(val packageName: String?) {
    private val expected = DnsSettings.rulesFor(packageName)
    val allow = Document(R.string.dns_editor_allow, expected.allow)
    val deny = Document(R.string.dns_editor_block, expected.deny)
    var current by mutableStateOf(allow)
        private set
    var saving by mutableStateOf(false)
        private set
    var saved by mutableStateOf(false)
        private set
    var error by mutableStateOf<Problem?>(null)

    class Document(@StringRes val title: Int, text: String) {
        val content = Content(text)
        private var startLine = 0
        private var startColumn = 0
        private var endLine = 0
        private var endColumn = 0

        fun rememberSelection(editor: CodeEditor) = with(editor.cursor) {
            startLine = leftLine
            startColumn = leftColumn
            endLine = rightLine
            endColumn = rightColumn
        }

        fun show(editor: CodeEditor) {
            editor.setText(content, true, null)
            editor.setSelectionRegion(startLine, startColumn, endLine, endColumn)
            editor.contentDescription = editor.context.getString(title)
        }
    }

    fun select(editor: CodeEditor, document: Document) {
        if (document == current || saving) return
        current.rememberSelection(editor)
        document.show(editor)
        current = document
    }

    class Problem(@StringRes val message: Int, val document: Document? = null, val line: Int = 0) {
        // A recreation keeps the selection the user made after seeing the error.
        var focused = false
    }

    fun changed() = allow.content.toString() != expected.allow || deny.content.toString() != expected.deny

    fun save(scope: CoroutineScope) {
        if (saving || saved) return
        saving = true
        error = null
        val input = DnsRulePair(allow.content.toString(), deny.content.toString())
        scope.launch {
            error = try {
                withContext(Dispatchers.Default) { validateAndSave(input) }
            } catch (_: Exception) {
                ensureActive()
                Problem(R.string.dns_editor_save_failed)
            }
            saved = error == null
            saving = false
        }
    }

    private suspend fun validateAndSave(input: DnsRulePair): Problem? {
        val allowed = parseDnsFilterRules(input.allow)
        allowed.invalidLine?.let { return Problem(R.string.dns_filter_invalid_line, allow, it) }
        val blocked = parseDnsFilterRules(input.deny)
        blocked.invalidLine?.let { return Problem(R.string.dns_filter_invalid_line, deny, it) }
        blocked.conflict(allowed)?.let { conflict ->
            // Normalization drops blank lines and duplicates, so locate the original line in the draft.
            val line = input.deny.lineSequence().indexOfFirst { conflict in parseDnsFilterRules(it).names } + 1
            return Problem(R.string.dns_editor_collision, deny, line)
        }
        val rules = DnsRulePair(allowed.names.joinToString("\n"), blocked.names.joinToString("\n"))
        if (rules != expected && !DnsSettings.saveRules(packageName, expected, rules)) return Problem(R.string.dns_editor_changed)
        return null
    }
}

@Composable
internal fun DnsRulesTabs(rules: DnsRulesDraft, glass: GlassHost?, onSelect: (DnsRulesDraft.Document) -> Unit) {
    Column {
        rules.packageName?.let {
            Text(
                stringResource(R.string.dns_editor_app, it),
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val pane = if (glass != null) Modifier.padding(horizontal = 8.dp, vertical = 4.dp).glassPane(glass, CircleShape) { 0f } else Modifier
        PrimaryTabRow(if (rules.current == rules.allow) 0 else 1, pane, containerColor = Color.Transparent, divider = {}) {
            for (document in listOf(rules.allow, rules.deny)) {
                Tab(
                    document == rules.current,
                    { onSelect(document) },
                    enabled = !rules.saving,
                    text = { Text(stringResource(document.title)) },
                    unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun DnsRulesProblem(problem: DnsRulesDraft.Problem) {
    val document = problem.document
    val message = if (document == null) {
        stringResource(problem.message)
    } else {
        stringResource(R.string.dns_editor_problem, stringResource(document.title), stringResource(problem.message, problem.line))
    }
    Text(
        message,
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
    )
}
