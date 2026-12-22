package xyz.nekobyte.nekobox.ui

import android.os.Bundle
import androidx.compose.foundation.background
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.navigation3.scene.rememberNavigationEventState
import androidx.navigation3.scene.rememberSceneState
import androidx.navigation3.ui.NavDisplay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.LocalGlassHost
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
        // A page key or SEARCH; null on the hub.
        var savedPage by rememberSaveable { mutableStateOf<String?>(null) }
        // The setting a search result opened its page at, until it has flashed.
        var highlight by rememberSaveable { mutableStateOf<String?>(null) }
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

        fun up() {
            savedPage = null
            highlight = null
        }

        val focus = LocalFocusManager.current
        fun open(pageKey: String, setting: String? = null) {
            if (pageKey == DNS_PAGE) {
                focus.clearFocus()
                return (requireActivity() as MainActivity).openDnsSettings(setting)
            }
            // A result replaces search unless DNS needs it underneath.
            savedPage = null
            when (pageKey) {
                // Its row's body opens the app list, as its search result does; only its switch turns it on or off.
                Key.PROXY_APPS -> return SplitTunnelingActivity.open(requireContext())

                ROUTING_OPTIONS -> return (requireActivity() as MainActivity).showRouting(options = true, setting)

                LOCAL_API -> return (requireActivity() as MainActivity).show(Destination.LocalApi)
            }
            highlight = setting
            savedPage = pageKey
        }

        val room by rememberUpdatedState(bottomRoom)
        val current by rememberUpdatedState(page ?: HUB)

        @Composable
        fun Content(target: String) {
            // Keep the query with the search entry until its exit finishes, including a canceled Back.
            val query = if (target == SEARCH) rememberSaveable { mutableStateOf("") } else null
            if (query != null) {
                // Every page's file is read as the search opens, so the first letter finds the entries ready or waits for the rest.
                val locale = LocalConfiguration.current.locales[0]
                LaunchedEffect(searchEntries, locale) { withContext(Dispatchers.Default) { for (entry in searchEntries.value) entry.normalized(locale) } }
            }
            val host = LocalGlassHost.current.takeIf { current == target }
            CompositionLocalProvider(LocalGlassHost provides host) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    NekoScaffold(
                        title = if (target == Key.BLOCKED_APPS) stringResource(R.string.blocked_apps) else pages.firstOrNull { it.key == target }?.title ?: stringResource(title),
                        onOpenDrawer = ::openDrawer,
                        bottomRoom = room,
                        onUp = if (target == HUB) null else ::up,
                        titleContent = if (query != null) ({ SearchField(query.value) { query.value = it } }) else null,
                        actions = { glass ->
                            if (target == HUB) {
                                BarButton(R.drawable.ic_search, stringResource(R.string.settings_search_hint), { savedPage = SEARCH }, glass = glass)
                            } else if (query != null) {
                                BarButton(R.drawable.ic_close, stringResource(androidx.appcompat.R.string.abc_searchview_description_clear), {
                                    if (query.value.isEmpty()) up() else query.value = ""
                                }, glass = glass)
                            }
                        },
                    ) { padding ->
                        when {
                            query != null && query.value.isNotBlank() -> SearchResults(query.value, searchEntries.value, padding) { open(it.pageKey, it.key) }

                            target == HUB || query != null -> {
                                // A blank search and the hub can both be visible during the gesture.
                                val list = if (target == HUB) {
                                    hubList
                                } else {
                                    rememberSaveable(saver = LazyListState.Saver) {
                                        LazyListState(hubList.firstVisibleItemIndex, hubList.firstVisibleItemScrollOffset)
                                    }
                                }
                                SettingsList(hub, list, padding) { row ->
                                    if (row.key == Key.PROXY_APPS) {
                                        behavior.Row(row, highlighted = false) { open(Key.PROXY_APPS) }
                                    } else {
                                        SettingRow(row.title, row.summary, painterResource(row.icon), { open(row.key!!) })
                                    }
                                }
                            }

                            target == Key.BLOCKED_APPS -> BlockedAppsPage(padding)

                            else -> behavior.Page(target, highlight, padding, onHighlighted = { highlight = null })
                        }
                    }
                }
            }
        }

        val entries = rememberDecoratedNavEntries(listOfNotNull(HUB, page), entryProvider = { key ->
            NavEntry(key, contentKey = key) { Content(it) }
        })
        val scenes = rememberSceneState(entries, listOf(SinglePaneSceneStrategy()), onBack = ::up)
        val navigation = rememberNavigationEventState(scenes)
        ScreenBackHandler(page != null, navigation, ::up)
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        NavDisplay(
            scenes,
            navigation,
            transitionSpec = { slide(rtl, back = false) },
            popTransitionSpec = { slide(rtl, back = true) },
            predictivePopTransitionSpec = { settingsSwipe(rtl) },
        )
        behavior.Dialog()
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
        const val SEARCH = "search"
        const val EDITING = "editing"
    }
}

/** The Settings row of Local API, a screen of its own: its controls act at once, they are not settings of a page. */
internal const val LOCAL_API = "local_api"

/** Test tags: the list on show (hub, page or results) and the search field. */
const val SETTINGS_LIST = "settings_list"
const val SETTINGS_SEARCH = "settings_search"
