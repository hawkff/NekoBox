package xyz.nekobyte.nekobox.ui

import android.content.Context
import java.text.Normalizer
import java.util.Locale

/**
 * What the Settings search finds: a screen ([key] null), or the setting [key] on the screen [pageKey].
 * [page] is that screen's name.
 */
internal data class SettingsSearchEntry(
    val pageKey: String,
    val page: String,
    val key: String?,
    val title: String,
    val summary: String?,
) {
    // One letter to the next, the same language: worked out once.
    @Volatile
    private var normalized: Normalized? = null

    /** The entry as [matchSettings] compares it in [locale]. */
    fun normalized(locale: Locale): Normalized = normalized?.takeIf { it.locale == locale } ?: Normalized(
        locale,
        normalizeForSearch(title, locale),
        listOfNotNull(summary, page).map { normalizeForSearch(it, locale) },
    ).also { normalized = it }

    /** The title, and the summary and the page's name as [rest], in [locale]. */
    class Normalized(val locale: Locale, val title: String, val rest: List<String>)
}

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
        val text = entry.normalized(locale)
        when {
            words.all { it in text.title } -> inTitle += entry
            words.all { word -> word in text.title || text.rest.any { word in it } } -> elsewhere += entry
        }
    }
    return inTitle + elsewhere
}

/**
 * The hub rows, including Split tunneling and Local API, then each page's settings, named as the Settings files
 * name them in the app's language. Every registered page is searched, on the hub or not. Settings this device lacks are
 * left out, as their pages leave them out. The rows that open a screen of their own are found by their rows only, Split
 * tunneling too, though its file is Routing options'.
 */
internal fun readSettingsSearchEntries(
    context: Context,
    pages: List<SettingItem> = SettingsPages.registered(context),
    hub: List<SettingItem> = SettingsPages.hubRows(context, pages.filter { it.visible }),
): List<SettingsSearchEntry> {
    val leftOut = SettingsPages.unavailableKeys() + hub.mapNotNull { it.key }
    // Routing and DNS open from the drawer, not the hub.
    val rows = hub + pages.filterNot { it.visible }
    return rows.map { SettingsSearchEntry(it.key!!, it.title, null, it.title, it.summary) } +
        pages.flatMap { page ->
            // Only keyed rows: a result scrolls to its key. Categories have none; their settings match by their own titles.
            val pageKey = requireNotNull(page.key)
            val settings = if (pageKey == DNS_PAGE) dnsPageRows(context) else readSettingsSchema(context, SettingsPages.byKey.getValue(pageKey))
            settings.filter { it.key != null && it.title.isNotEmpty() && it.key !in leftOut }.map {
                SettingsSearchEntry(pageKey, page.title, it.key, it.title, it.summary)
            }
        }
}
