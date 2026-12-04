package xyz.nekobyte.nekobox.ui

import android.os.Bundle
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.delay
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.SettingRow

/**
 * Settings: the hub (global_preferences.xml), a page per hub row from its own file (SettingsPages), and the search over
 * every page. Back closes the search, then the page. A search result opens its page with the setting in view, flashing.
 */
class SettingsFragment : ComposeToolbarFragment() {
    override val title = R.string.settings

    private val behavior = SettingsBehavior(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DataStore.initGlobal()
        // A dialog open when the activity went, such as a text being edited, comes back with what was typed.
        savedInstanceState?.getString(EDITING)?.let(behavior::reopen)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(EDITING, behavior.editing)
    }

    // The system's state shown on Leak protection, and network automation's, may have changed while away.
    override fun onResume() {
        super.onResume()
        behavior.systemChanged()
    }

    @Composable
    override fun Screen(bottomRoom: Dp) {
        val context = LocalContext.current
        val pages = remember(context) { SettingsPages.registered(context) }
        val hub = remember(context) { SettingsPages.hub(context) }
        // The open page by its hub row's key; null on the hub.
        var page by rememberSaveable { mutableStateOf<String?>(null) }
        // The setting a search result opened its page at, until it has flashed.
        var highlight by rememberSaveable { mutableStateOf<String?>(null) }
        // Null while the search is closed; blank, the hub shows under it.
        var query by rememberSaveable { mutableStateOf<String?>(null) }
        // Kept while a page or the results show, so the hub comes back where it was.
        val hubList = rememberLazyListState()
        ScreenBackHandler(query != null) { query = null }
        ScreenBackHandler(page != null) { page = null }
        // An open search, even a blank one, closes first: a page has no search, and Back must close the page.
        fun open(pageKey: String, setting: String? = null) {
            query = null
            highlight = setting
            page = pageKey
        }
        NekoScaffold(
            title = pages.firstOrNull { it.key == page }?.title ?: stringResource(title),
            onOpenDrawer = ::openDrawer,
            bottomRoom = bottomRoom,
            onUp = page?.let { { page = null } },
            titleContent = if (query != null) ({ SearchField(query.orEmpty()) { query = it } }) else null,
            actions = { glass ->
                // The search covers every page, so it is on the hub alone.
                when {
                    page != null -> Unit

                    query == null -> BarButton(R.drawable.ic_search, stringResource(R.string.settings_search_hint), { query = "" }, glass = glass)

                    // As the View search did: the first tap clears the query, the next one closes the search.
                    else -> BarButton(R.drawable.ic_close, stringResource(androidx.appcompat.R.string.abc_searchview_description_clear), { query = if (query.isNullOrEmpty()) null else "" }, glass = glass)
                }
            },
        ) { padding ->
            val shown = page ?: if (query.isNullOrBlank()) HUB else RESULTS
            val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            // The results leaving keep the query they show, which opening a result clears.
            AnimatedContent(
                shown to query.orEmpty(),
                contentKey = { it.first },
                transitionSpec = {
                    // A page slides in from the end and back out to it; the results fade over the hub.
                    val forward = targetState.first != HUB && targetState.first != RESULTS
                    val back = initialState.first != HUB && initialState.first != RESULTS
                    val direction = (if (rtl) -1 else 1) * if (back) -1 else 1
                    if (forward || back) {
                        (slideInHorizontally(tween(ENTER)) { direction * it / 8 } + fadeIn(tween(ENTER))) togetherWith
                            (slideOutHorizontally(tween(EXIT)) { -direction * it / 8 } + fadeOut(tween(EXIT)))
                    } else {
                        fadeIn(tween(ENTER)) togetherWith fadeOut(tween(EXIT))
                    }
                },
                label = "settings",
            ) { (target, text) ->
                when (target) {
                    HUB -> SettingsList(hub, hubList, padding) { row ->
                        SettingRow(row.title, row.summary, painterResource(row.icon), { open(row.key!!) })
                    }

                    RESULTS -> SearchResults(text, padding) { open(it.pageKey, it.key) }

                    else -> SettingsPage(target, highlight, padding) { highlight = null }
                }
            }
            behavior.Dialog()
        }
    }

    @Composable
    private fun SettingsPage(key: String, highlight: String?, padding: PaddingValues, onHighlighted: () -> Unit) {
        val context = LocalContext.current
        val items = remember(key) {
            val unavailable = SettingsPages.unavailableKeys()
            readSettingsSchema(context, SettingsPages.byKey.getValue(key)).filter { it.key !in unavailable }
        }
        val shown = items.filter { behavior.visible(it) }
        val list = rememberLazyListState()
        var flashing by remember { mutableStateOf<String?>(null) }
        // Keyed, so a row that shows above meanwhile (the simulated-location removal) leaves the flashing one in view.
        SettingsList(shown, list, padding, { it.key ?: "category ${it.title}" }) { behavior.Row(it, it.key != null && it.key == flashing) }
        // A row hidden here, such as one this Android lacks, is skipped. Shown, it comes into view and flashes for a second.
        LaunchedEffect(highlight) {
            val index = shown.indexOfFirst { it.key == highlight }
            if (highlight == null || index < 0) return@LaunchedEffect
            list.scrollToItem(index)
            flashing = highlight
            delay(1000)
            flashing = null
            onHighlighted()
        }
    }

    @Composable
    private fun SearchResults(query: String, padding: PaddingValues, onOpen: (SettingsSearchEntry) -> Unit) {
        val context = LocalContext.current
        val entries = remember(context) { readSettingsSearchEntries(context) }
        val locale = LocalConfiguration.current.locales[0]
        val results = remember(query, locale) { matchSettings(entries, query, locale) }
        if (results.isEmpty()) {
            return SettingsList(listOf(Unit), rememberLazyListState(), padding) { SettingRow(stringResource(R.string.settings_search_no_results), null, null, null) }
        }
        SettingsList(results, rememberLazyListState(), padding) { entry ->
            // A setting names its page; a hub row is the page.
            val summary = if (entry.key == null) entry.summary else listOfNotNull(entry.page, entry.summary).joinToString("\n")
            SettingRow(entry.title, summary, null, { onOpen(entry) })
        }
    }

    @Composable
    private fun <T> SettingsList(items: List<T>, state: LazyListState, padding: PaddingValues, key: ((T) -> Any)? = null, row: @Composable (T) -> Unit) {
        LazyColumn(Modifier.fillMaxSize().testTag(SETTINGS_LIST), state, padding) {
            items(items, key) { row(it) }
        }
    }

    @Composable
    private fun SearchField(text: String, onChange: (String) -> Unit) {
        val focus = remember { FocusRequester() }
        val keyboard = LocalSoftwareKeyboardController.current
        val color = LocalContentColor.current
        BasicTextField(
            text,
            onChange,
            Modifier.focusRequester(focus).testTag(SETTINGS_SEARCH),
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = color),
            singleLine = true,
            cursorBrush = SolidColor(color),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
            decorationBox = { field ->
                Box {
                    if (text.isEmpty()) Text(stringResource(R.string.settings_search_hint), color = color.copy(alpha = 0.6f), style = MaterialTheme.typography.bodyLarge)
                    field()
                }
            },
        )
        LaunchedEffect(Unit) { focus.requestFocus() }
    }

    private companion object {
        const val HUB = "hub"
        const val RESULTS = "results"
        const val EDITING = "editing"
        const val ENTER = 220
        const val EXIT = 150
    }
}

/** Test tags: the list on show (hub, page or results) and the search field. */
const val SETTINGS_LIST = "settings_list"
const val SETTINGS_SEARCH = "settings_search"
