package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.content.res.XmlResourceParser
import org.xmlpull.v1.XmlPullParser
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
 * The hub rows, then each page's settings, named as the Settings files name them in the app's language. Settings this
 * device lacks are left out, as their pages leave them out.
 */
internal fun readSettingsSearchEntries(context: Context): List<SettingsSearchEntry> {
    val pages = readSettingsRows(context, R.xml.global_preferences)
    val unavailable = SettingsPages.unavailableKeys()
    return pages.map { SettingsSearchEntry(it.key, it.title, null, it.title, it.summary) } +
        pages.flatMap { page ->
            readSettingsRows(context, SettingsPages.byKey.getValue(page.key)).filter { it.key !in unavailable }.map {
                SettingsSearchEntry(page.key, page.title, it.key, it.title, it.summary)
            }
        }
}

private class SettingsRow(val key: String, val title: String, val summary: String?)

// Only keyed rows: a result scrolls to its key. Categories have none; their settings match by their own titles.
private fun readSettingsRows(context: Context, file: Int): List<SettingsRow> = context.resources.getXml(file).use { xml ->
    val rows = mutableListOf<SettingsRow>()
    while (xml.next() != XmlPullParser.END_DOCUMENT) {
        if (xml.eventType != XmlPullParser.START_TAG) continue
        val key = xml.getAttributeValue(APP_NAMESPACE, "key") ?: continue
        val title = xml.text(context, "title") ?: continue
        rows += SettingsRow(key, title, xml.text(context, "summary"))
    }
    rows
}

/** The static text of attribute [name], `app:` or `android:`, a string resource or a literal. */
private fun XmlResourceParser.text(context: Context, name: String): String? = listOf(APP_NAMESPACE, ANDROID_NAMESPACE).firstNotNullOfOrNull { namespace ->
    val id = getAttributeResourceValue(namespace, name, 0)
    if (id != 0) context.getString(id) else getAttributeValue(namespace, name)
}

private const val APP_NAMESPACE = "http://schemas.android.com/apk/res-auto"
private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
