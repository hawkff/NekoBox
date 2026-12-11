package xyz.nekobyte.nekobox.ui

import android.os.Bundle
import android.view.View
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import libcore.Libcore
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.utils.AnsiLog
import xyz.nekobyte.nekobox.utils.SendLog

/** The app's log, newest at the end, in the colors the core gives its lines; it can be refreshed, exported and cleared. */
class LogcatFragment : ComposeToolbarFragment() {
    override val title = R.string.menu_log

    // What the screen shows of the log, and how many reads it has shown: each is shown from its end.
    private var log by mutableStateOf(AnnotatedString(""))
    private var reads by mutableIntStateOf(0)

    // The log being read for the screen. A newer read ends it, and so does a clear, once the log is empty: what it
    // read is no longer the log.
    private var reload: Job? = null

    companion object {
        // What reads the log for the screen.
        internal var read: (Long) -> ByteArray = SendLog::getNekoLog
    }

    @Composable
    override fun Screen(bottomRoom: Dp) = NekoScaffold(
        stringResource(title),
        ::openDrawer,
        bottomRoom,
        actions = { glass ->
            BarButton(R.drawable.ic_refresh, stringResource(R.string.group_update), ::reloadSession, glass = glass)
            BarButton(R.drawable.ic_send, stringResource(R.string.logcat), { SendLog.review(requireActivity(), "NekoBox") }, glass = glass)
            BarButton(R.drawable.ic_delete_sweep, stringResource(R.string.clear_logcat), ::clear, glass = glass)
        },
    ) { LogScreen(it, log, reads) }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) = reloadSession()

    private fun reloadSession() {
        reload?.cancel()
        reload = viewLifecycleOwner.lifecycleScope.launch {
            // sing-box bakes ANSI color codes into each log line: they become colored runs, not raw escape codes. Off
            // the main thread: the read waits for whoever is writing or trimming the log.
            log = withContext(Dispatchers.Default) { logText(String(read(50 * 1024))) }
            reads++
        }
    }

    private fun clear() {
        runOnDefaultDispatcher {
            try {
                Libcore.nekoLogClear()
                Runtime.getRuntime().exec("/system/bin/logcat -c")
            } catch (e: Exception) {
                onMainDispatcher { (activity as? ThemedActivity)?.snackbar(e.readableMessage)?.show() }
                return@runOnDefaultDispatcher
            }
            onMainDispatcher {
                reload?.cancel()
                log = AnnotatedString("")
            }
        }
    }
}

/** The core's [log] as text, its ANSI color codes made colored runs. */
fun logText(log: String): AnnotatedString {
    val rendered = AnsiLog.render(log)
    return buildAnnotatedString {
        append(rendered.text)
        for (run in rendered.spans) addStyle(SpanStyle(Color(run.color)), run.start, run.end)
    }
}

/**
 * The Logs screen: [log], selectable, at its end after each of the [reads] that showed it, the same text too; while it
 * is empty, how to record one. Lines the core emits
 * without a color take the theme's secondary text: a fixed gray fell under 4.5:1 on the lighter canvases.
 */
@Composable
fun LogScreen(padding: PaddingValues, log: AnnotatedString, reads: Int) {
    val scroll = rememberScrollState()
    LaunchedEffect(reads) {
        // Once the new log is laid out, where its end is is known.
        withFrameNanos {}
        scroll.scrollTo(scroll.maxValue)
        // Room the page gets after that (the window's insets, the bars) moves its end: a log at its end stays there.
        var end = scroll.maxValue
        snapshotFlow { scroll.maxValue }.collect {
            if (scroll.value == end) followTo(scroll, it)
            end = it
        }
    }
    Column(Modifier.fillMaxSize().testTag(LOG_PAGE).verticalScroll(scroll).padding(padding).padding(8.dp)) {
        val color = MaterialTheme.colorScheme.onSurfaceVariant
        // Simple line breaking, as the View did: the log can be tens of kilobytes.
        val style = MaterialTheme.typography.bodyMedium.copy(lineBreak = LineBreak.Simple)
        if (log.isEmpty()) {
            Text(stringResource(R.string.log_empty), Modifier.fillMaxWidth().heightIn(min = 48.dp), color, style = style)
        } else {
            SelectionContainer { Text(log, Modifier.fillMaxWidth().testTag(LOG_TEXT), color, style = style) }
        }
    }
}

/**
 * Scrolls [scroll] to [end]. A finger holding the page turns that down: once it lets go, the page goes on to [end] if
 * the finger left it where it was, and stays where the finger took it otherwise.
 */
private suspend fun followTo(scroll: ScrollState, end: Int) {
    while (true) {
        val at = scroll.value
        try {
            scroll.scrollTo(end)
            return
        } catch (refused: CancellationException) {
            // The screen itself going ends this too.
            currentCoroutineContext().ensureActive()
            snapshotFlow { scroll.isScrollInProgress }.first { !it }
            if (scroll.value != at) return
        }
    }
}

/** Test tags of the Logs screen: its scrolling page and the log's text. */
const val LOG_PAGE = "log_page"
const val LOG_TEXT = "log_text"
