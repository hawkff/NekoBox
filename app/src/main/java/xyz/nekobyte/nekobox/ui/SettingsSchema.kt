package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.content.res.XmlResourceParser
import androidx.annotation.DrawableRes
import androidx.annotation.XmlRes
import org.xmlpull.v1.XmlPullParser

/** What a row of a Settings file is, by its tag; the Settings screen draws each kind its own way. */
internal enum class SettingKind {
    /** A row of the hub that opens a page. */
    PAGE,

    /** A heading over the rows that follow it. */
    CATEGORY,
    SWITCH,

    /** A switch that only toggles, past a row body that opens a screen. */
    TWO_TARGET_SWITCH,
    CHOICE,

    /** A choice from a list, or any number in a range through its Custom row. */
    MTU,
    THEME,
    LAUNCHER_ICON,
    TEXT,
    URL_TEST,

    /** A configuration edited on its own screen. */
    CONFIG,

    /** A row that does something when tapped, or only explains when not selectable. */
    ACTION,
}

/**
 * One row of a Settings file (res/xml/settings_*.xml and the hub, global_preferences.xml), as written there: the files
 * stay the one schema for the screen, its search and the local API's settings.
 */
internal data class SettingItem(
    val kind: SettingKind,
    val key: String?,
    val title: String,
    val summary: String?,
    @DrawableRes val icon: Int,
    /** The value shown while the store has none, as written in the file. */
    val default: String?,
    val entries: List<String> = emptyList(),
    val values: List<String> = emptyList(),
    val entrySummaries: List<String>? = null,
    /** The switch that has to be on for this row to be enabled. */
    val dependency: String? = null,
    val visible: Boolean = true,
    val selectable: Boolean = true,
    /** False for a field that only shows its value. */
    val enabled: Boolean = true,
    val dialogMessage: String? = null,
    /** The summary is the value, or the name of the picked entry. */
    val showsValue: Boolean = false,
)

private val kinds = mapOf(
    "PreferenceScreen" to SettingKind.PAGE,
    "PreferenceCategory" to SettingKind.CATEGORY,
    "SwitchPreference" to SettingKind.SWITCH,
    "TwoTargetSwitchPreference" to SettingKind.TWO_TARGET_SWITCH,
    "ChoicePreference" to SettingKind.CHOICE,
    "MTUPreference" to SettingKind.MTU,
    "ThemePickerPreference" to SettingKind.THEME,
    "LauncherIconPreference" to SettingKind.LAUNCHER_ICON,
    "EditTextPreference" to SettingKind.TEXT,
    "UrlTestPreference" to SettingKind.URL_TEST,
    "EditConfigPreference" to SettingKind.CONFIG,
    "Preference" to SettingKind.ACTION,
)

/** The rows of [file] in order, its root left out; a category's rows follow it. */
internal fun readSettingsSchema(context: Context, @XmlRes file: Int): List<SettingItem> = context.resources.getXml(file).use { xml ->
    val items = mutableListOf<SettingItem>()
    var depth = 0
    while (xml.next() != XmlPullParser.END_DOCUMENT) {
        when (xml.eventType) {
            XmlPullParser.END_TAG -> depth--
            XmlPullParser.START_TAG -> if (++depth > 1) items += xml.item(context)
        }
    }
    items
}

private fun XmlResourceParser.item(context: Context): SettingItem {
    val tag = name.substringAfterLast('.')
    val kind = requireNotNull(kinds[tag]) { "Settings row of unknown kind: $name" }
    fun array(name: String) = getAttributeResourceValue(APP_NAMESPACE, name, 0).takeIf { it != 0 }?.let { context.resources.getTextArray(it).map(CharSequence::toString) }
    return SettingItem(
        kind = kind,
        key = getAttributeValue(APP_NAMESPACE, "key"),
        title = text(context, "title").orEmpty(),
        summary = text(context, "summary"),
        icon = getAttributeResourceValue(APP_NAMESPACE, "icon", 0),
        default = getAttributeValue(APP_NAMESPACE, "defaultValue"),
        entries = array("entries").orEmpty(),
        values = array("entryValues").orEmpty(),
        entrySummaries = array("entrySummaries"),
        dependency = getAttributeValue(APP_NAMESPACE, "dependency"),
        visible = getAttributeBooleanValue(APP_NAMESPACE, "isPreferenceVisible", true),
        selectable = getAttributeBooleanValue(APP_NAMESPACE, "selectable", true),
        enabled = getAttributeBooleanValue(APP_NAMESPACE, "enabled", true),
        dialogMessage = text(context, "dialogMessage"),
        showsValue = getAttributeBooleanValue(APP_NAMESPACE, "useSimpleSummaryProvider", false),
    )
}

/** The static text of attribute [name], `app:` or `android:`, a string resource or a literal. */
private fun XmlResourceParser.text(context: Context, name: String): String? = listOf(APP_NAMESPACE, ANDROID_NAMESPACE).firstNotNullOfOrNull { namespace ->
    val id = getAttributeResourceValue(namespace, name, 0)
    if (id != 0) context.getString(id) else getAttributeValue(namespace, name)
}

private const val APP_NAMESPACE = "http://schemas.android.com/apk/res-auto"
private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
