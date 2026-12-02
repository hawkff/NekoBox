package xyz.nekobyte.nekobox.ui

import android.os.Bundle
import android.view.View
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.FixedLinearLayoutManager

/** The settings that match the search on the Settings hub ([matchSettings]); a tap opens the setting on its page. */
class SettingsSearchFragment : PreferenceFragmentCompat() {

    private val entries by lazy { readSettingsSearchEntries(requireContext()) }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext())
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        listView.layoutManager = FixedLinearLayoutManager(listView)
    }

    fun show(query: String) {
        val context = requireContext()
        val screen = preferenceManager.createPreferenceScreen(context)
        val results = matchSettings(entries, query, context.resources.configuration.locales[0])
        for (entry in results) {
            screen.addPreference(
                Preference(context).apply {
                    isIconSpaceReserved = false
                    title = entry.title
                    // A setting names its page; a hub row is the page.
                    summary = if (entry.key == null) entry.summary else listOfNotNull(entry.page, entry.summary).joinToString("\n")
                    setOnPreferenceClickListener {
                        (parentFragment as SettingsFragment).openSearchResult(entry)
                        true
                    }
                },
            )
        }
        if (results.isEmpty()) {
            screen.addPreference(
                Preference(context).apply {
                    isIconSpaceReserved = false
                    isSelectable = false
                    setTitle(R.string.settings_search_no_results)
                },
            )
        }
        preferenceScreen = screen
    }
}
