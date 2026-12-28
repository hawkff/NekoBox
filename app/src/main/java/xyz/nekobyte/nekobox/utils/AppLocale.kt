package xyz.nekobyte.nekobox.utils

import android.os.LocaleList
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ktx.app

object AppLocale {

    // A backup may contain an invalid or repeated tag. Only one picker value is supported.
    fun localeList(tag: String?) = if (tag.isNullOrEmpty() || tag !in app.resources.getStringArray(R.array.language_values)) {
        LocaleList.getEmptyLocaleList()
    } else {
        LocaleList.forLanguageTags(tag)
    }

    fun apply(tag: String? = DataStore.appLanguage) {
        val locales = localeList(tag)
        app.useLanguage(locales)
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.wrap(locales))
    }
}
