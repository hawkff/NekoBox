package xyz.nekobyte.nekobox.ui

import android.os.Bundle
import android.view.View
import androidx.appcompat.widget.SearchView
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.fragment.app.FragmentManager
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.widget.ListListener

/**
 * Hosts the settings hub and its pages in the child fragment manager. Tapping a row of the hub
 * (global_preferences.xml) pushes its page; back pops it. The hub's search shows its results
 * ([SettingsSearchFragment]) over the hidden hub while the query is not blank, so the hub keeps its place.
 */
class SettingsFragment :
    ToolbarFragment(R.layout.layout_config_settings),
    PreferenceFragmentCompat.OnPreferenceStartFragmentCallback,
    SearchView.OnQueryTextListener {

    private lateinit var searchView: SearchView

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        ViewCompat.setOnApplyWindowInsetsListener(view, ListListener)

        if (savedInstanceState == null) {
            childFragmentManager.beginTransaction()
                .replace(R.id.settings, SettingsPreferenceFragment())
                .commitNow()
        } else {
            // Restored results go too: the search field comes back closed, or reopens them with its query.
            (childFragmentManager.findFragmentById(R.id.settings) as? SettingsSearchFragment)?.let(::closeResults)
        }
        toolbar.inflateMenu(R.menu.settings_menu)
        searchView = toolbar.menu.findItem(R.id.action_search).actionView as SearchView
        searchView.queryHint = getString(R.string.settings_search_hint)
        searchView.maxWidth = Int.MAX_VALUE
        searchView.setOnQueryTextListener(this)
        childFragmentManager.addOnBackStackChangedListener(backStackListener)
        updateToolbar()
    }

    private val backStackListener = FragmentManager.OnBackStackChangedListener { updateToolbar() }

    override fun onDestroyView() {
        childFragmentManager.removeOnBackStackChangedListener(backStackListener)
        super.onDestroyView()
    }

    override fun onPreferenceStartFragment(caller: PreferenceFragmentCompat, pref: Preference): Boolean {
        openPage(pref.key, pref.title)
        return true
    }

    /** Opens the page of [entry] as its hub row does, at the setting it names. */
    internal fun openSearchResult(entry: SettingsSearchEntry) = openPage(entry.pageKey, entry.page, entry.key)

    // An open search, even a blank one, closes first: a page hides the field, and Back must pop the page.
    private fun openPage(key: String, title: CharSequence?, highlightKey: String? = null) {
        closeSearch()
        val page = SettingsPreferenceFragment().apply {
            arguments = bundleOf(
                PreferenceFragmentCompat.ARG_PREFERENCE_ROOT to key,
                SettingsPreferenceFragment.ARG_HIGHLIGHT_KEY to highlightKey,
            )
        }
        childFragmentManager.beginTransaction()
            .setCustomAnimations(
                androidx.fragment.R.animator.fragment_open_enter,
                androidx.fragment.R.animator.fragment_open_exit,
                androidx.fragment.R.animator.fragment_close_enter,
                androidx.fragment.R.animator.fragment_close_exit,
            )
            .replace(R.id.settings, page)
            .addToBackStack(title?.toString())
            .commit()
    }

    override fun onQueryTextChange(query: String): Boolean {
        val results = childFragmentManager.findFragmentById(R.id.settings) as? SettingsSearchFragment
        when {
            query.isBlank() -> if (results != null) closeResults(results)

            results != null -> results.show(query)

            else -> SettingsSearchFragment().also {
                val hub = childFragmentManager.findFragmentById(R.id.settings)!!
                childFragmentManager.beginTransaction().hide(hub).add(R.id.settings, it).commitNow()
            }.show(query)
        }
        return true
    }

    /** Shows the hub again where it was. */
    private fun closeResults(results: SettingsSearchFragment) {
        val transaction = childFragmentManager.beginTransaction().remove(results)
        childFragmentManager.fragments.filter { it.isHidden }.forEach { transaction.show(it) }
        transaction.commitNow()
    }

    override fun onQueryTextSubmit(query: String) = false

    /** Closes the search if it is open, which shows the hub again; false when it was not. */
    private fun closeSearch(): Boolean {
        if (searchView.isIconified) return false
        searchView.onActionViewCollapsed()
        searchView.clearFocus()
        return true
    }

    private fun updateToolbar() {
        val depth = childFragmentManager.backStackEntryCount
        // The search covers every page, so it is on the hub alone.
        toolbar.menu.findItem(R.id.action_search).isVisible = depth == 0
        if (depth == 0) {
            toolbar.setTitle(R.string.settings)
            showDrawerButton()
        } else {
            toolbar.title = childFragmentManager.getBackStackEntryAt(depth - 1).name
            toolbar.setNavigationIcon(R.drawable.ic_arrow_back)
            toolbar.setNavigationContentDescription(androidx.appcompat.R.string.abc_action_bar_up_description)
            toolbar.setNavigationOnClickListener { childFragmentManager.popBackStack() }
        }
    }

    override fun onBackPressed(): Boolean {
        if (closeSearch()) return true
        if (childFragmentManager.backStackEntryCount == 0) return false
        childFragmentManager.popBackStack()
        return true
    }
}
