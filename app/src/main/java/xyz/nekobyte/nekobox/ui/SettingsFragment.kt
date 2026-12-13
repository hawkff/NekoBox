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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.withResumed
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.SettingRow

/**
 * Settings: the hub (global_preferences.xml, with the rows of Split tunneling and Local API), a page per hub row
 * from its own file (SettingsPages), and the search over every page. Back closes the search, then the page. A search
 * result opens its page with the setting in view, flashing.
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
        val hub = remember(context) { SettingsPages.hubRows(context, pages.filter { it.visible }) }
        val searchEntries = remember(context) { lazy { readSettingsSearchEntries(context, pages, hub) } }
        // The open page by its hub row's key; null on the hub.
        var savedPage by rememberSaveable { mutableStateOf<String?>(null) }
        // The setting a search result opened its page at, until it has flashed.
        var highlight by rememberSaveable { mutableStateOf<String?>(null) }
        // Null while the search is closed; blank, the hub shows under it.
        var query by rememberSaveable { mutableStateOf<String?>(null) }
        // Kept while a page or the results show, so the hub comes back where it was.
        val hubList = rememberLazyListState()
        // Older versions saved DNS as a Settings page. Keep a restored editor with its draft on this fragment.
        val page = savedPage.takeUnless { it == DNS_PAGE }
        if (savedPage == DNS_PAGE) {
            LaunchedEffect(Unit) {
                savedPage = null
                if (behavior.editing == null) (activity as? MainActivity)?.openDnsSettings(highlight)
                highlight = null
            }
        }
        ScreenBackHandler(query != null) { query = null }
        ScreenBackHandler(page != null) { savedPage = null }
        val focus = LocalFocusManager.current
        fun open(pageKey: String, setting: String? = null) {
            if (pageKey == DNS_PAGE) {
                focus.clearFocus()
                return (requireActivity() as MainActivity).openDnsSettings(setting)
            }
            // A page has no search, and Back must close the page.
            query = null
            when (pageKey) {
                // Its row's body opens the app list, as its search result does; only its switch turns it on or off.
                Key.PROXY_APPS -> return SplitTunnelingActivity.open(requireContext())

                ROUTING_OPTIONS -> return (requireActivity() as MainActivity).showRouting(options = true, setting)

                LOCAL_API -> return (requireActivity() as MainActivity).show(Destination.LocalApi)
            }
            highlight = setting
            savedPage = pageKey
        }
        NekoScaffold(
            title = pages.firstOrNull { it.key == page }?.title ?: stringResource(title),
            onOpenDrawer = ::openDrawer,
            bottomRoom = bottomRoom,
            onUp = page?.let { { savedPage = null } },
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
                        // Split tunneling's switch is on the hub; its body opens the app list as its search result does,
                        // closing a search that is open.
                        if (row.key == Key.PROXY_APPS) {
                            behavior.Row(row, highlighted = false) { open(Key.PROXY_APPS) }
                        } else {
                            SettingRow(row.title, row.summary, painterResource(row.icon), { open(row.key!!) })
                        }
                    }

                    RESULTS -> SearchResults(text, searchEntries.value, padding) { open(it.pageKey, it.key) }

                    else -> behavior.Page(target, highlight, padding, onHighlighted = { highlight = null })
                }
            }
            behavior.Dialog()
        }
    }

    @Composable
    private fun SearchResults(query: String, entries: List<SettingsSearchEntry>, padding: PaddingValues, onOpen: (SettingsSearchEntry) -> Unit) {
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
        // A predictive Back preview under DNS must not bring up the keyboard.
        LaunchedEffect(Unit) { viewLifecycleOwner.withResumed { focus.requestFocus() } }
    }

    private companion object {
        const val HUB = "hub"
        const val RESULTS = "results"
        const val EDITING = "editing"
        const val ENTER = 220
        const val EXIT = 150
    }
}

/** The Settings row of Local API, a screen of its own: its controls act at once, they are not settings of a page. */
internal const val LOCAL_API = "local_api"

/** Test tags: the list on show (hub, page or results) and the search field. */
const val SETTINGS_LIST = "settings_list"
const val SETTINGS_SEARCH = "settings_search"
