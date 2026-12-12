package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.os.Build
import com.google.android.material.color.DynamicColors
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R

/**
 * The Settings pages, each in its own file, by the key of its row in global_preferences.xml. A registered page keeps its
 * settings in the search and the local API whether or not its row shows on the hub: a row with
 * `isPreferenceVisible="false"` is registered but off the hub, for a page another screen opens.
 */
internal object SettingsPages {
    val byKey = mapOf(
        "screen_appearance" to R.xml.settings_appearance,
        "screen_connection" to R.xml.settings_connection,
        "screen_protection" to R.xml.settings_protection,
        "screen_route" to R.xml.settings_route,
        "screen_dns" to R.xml.settings_dns,
        "screen_inbound" to R.xml.settings_inbound,
        "screen_tls" to R.xml.settings_tls,
        "screen_notification" to R.xml.settings_notification,
        "screen_advanced" to R.xml.settings_advanced,
    )

    /** Every file that holds settings: the hub and its pages. */
    val files = listOf(R.xml.global_preferences) + byKey.values

    /** Every page's row (title, summary, icon), on the hub or not. */
    fun registered(context: Context) = readSettingsSchema(context, R.xml.global_preferences)

    /** The page rows the hub shows. */
    fun hub(context: Context) = registered(context).filter { it.visible }

    /**
     * The hub's rows that open a screen of their own rather than a page: Split tunneling (the one proxyApps row of
     * settings_route.xml, which its options page leaves out), Routing's rules and Local API.
     */
    fun screenRows(context: Context) = listOf(
        readSettingsSchema(context, R.xml.settings_route).single { it.key == Key.PROXY_APPS },
        SettingItem(SettingKind.PAGE, ROUTING_RULES, context.getString(R.string.menu_route), context.getString(R.string.routing_summary), R.drawable.ic_alt_route, null),
        SettingItem(SettingKind.PAGE, LOCAL_API, context.getString(R.string.menu_api), context.getString(R.string.settings_local_api_summary), R.drawable.ic_api, null),
    )

    /** Every row of the hub in order: Split tunneling and Routing after Connection, Local API before Advanced. */
    fun hubRows(context: Context): List<SettingItem> {
        val pages = hub(context)
        val (split, routing, localApi) = screenRows(context)
        val connection = pages.indexOfFirst { it.key == "screen_connection" } + 1
        val advanced = pages.indexOfFirst { it.key == "screen_advanced" }.takeIf { it >= 0 } ?: pages.size
        return pages.take(connection) + split + routing + pages.subList(connection, advanced) + localApi + pages.drop(advanced)
    }

    /** Settings this device lacks: their pages leave them out and so does the search. */
    fun unavailableKeys(): Set<String> = buildSet {
        if (!DynamicColors.isDynamicColorAvailable()) add(Key.MATERIAL_YOU)
        // Wallpaper colors come with Android 12.
        if (Build.VERSION.SDK_INT < 31) add(Key.WIDGET_MATERIAL_YOU)
        // Android takes a VPN's metered hint from Android 10.
        if (Build.VERSION.SDK_INT < 29) add(Key.METERED_NETWORK)
        // Live glass, the only glass that blurs in the app, needs Android 13.
        if (Build.VERSION.SDK_INT < 33) add(Key.GLASS_BLUR)
    }
}
