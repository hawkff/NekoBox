package xyz.nekobyte.nekobox.ui

import android.content.Context
import xyz.nekobyte.nekobox.R
import java.text.Normalizer
import java.util.Locale

/**
 * What the Settings search finds: a hub row ([key] null), or the setting [key] on the page of the hub row [pageKey].
 * [page] is that page's name.
 */
internal data class SettingsSearchEntry(
    val pageKey: String,
    val page: String,
    val key: String?,
    val title: String,
    val summary: String?,
)

private val combiningMarks = Regex("\\p{Mn}+")
private val whitespace = Regex("\\s+")

/** Lowercase and without accents, so that ё finds е and e finds é. */
internal fun normalizeForSearch(text: String, locale: Locale): String = combiningMarks.replace(Normalizer.normalize(text.lowercase(locale), Normalizer.Form.NFD), "")

/**
 * The entries in which every word of [query] is part of the title, the summary or the page name, in any order. Those
 * with every word in the title come first; each group keeps the order of [entries]. A blank query matches nothing.
 */
internal fun matchSettings(entries: List<SettingsSearchEntry>, query: String, locale: Locale): List<SettingsSearchEntry> {
    val words = normalizeForSearch(query, locale).split(whitespace).filter(String::isNotEmpty)
    if (words.isEmpty()) return emptyList()
    val inTitle = mutableListOf<SettingsSearchEntry>()
    val elsewhere = mutableListOf<SettingsSearchEntry>()
    for (entry in entries) {
        val title = normalizeForSearch(entry.title, locale)
        val rest = listOfNotNull(entry.summary, entry.page).map { normalizeForSearch(it, locale) }
        when {
            words.all { it in title } -> inTitle += entry
            words.all { word -> word in title || rest.any { word in it } } -> elsewhere += entry
        }
    }
    return inTitle + elsewhere
}

/**
 * The hub rows, Local API among them, then each page's settings, named as the Settings files name them in the app's
 * language. Every registered page is searched, on the hub or not. Settings this device lacks are left out, as their pages
 * leave them out. Local API is a screen of its own, found by its row only.
 */
internal fun readSettingsSearchEntries(context: Context): List<SettingsSearchEntry> {
    val pages = SettingsPages.registered(context)
    val unavailable = SettingsPages.unavailableKeys()
    val localApi = context.getString(R.string.menu_api)
    return pages.map { SettingsSearchEntry(it.key!!, it.title, null, it.title, it.summary) } +
        SettingsSearchEntry(LOCAL_API, localApi, null, localApi, context.getString(R.string.settings_local_api_summary)) +
        pages.flatMap { page ->
            // Only keyed rows: a result scrolls to its key. Categories have none; their settings match by their own titles.
            readSettingsSchema(context, SettingsPages.byKey.getValue(page.key!!)).filter { it.key != null && it.title.isNotEmpty() && it.key !in unavailable }.map {
                SettingsSearchEntry(page.key, page.title, it.key, it.title, it.summary)
            }
        }
}
