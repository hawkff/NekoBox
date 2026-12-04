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

    /** The rows the hub shows. */
    fun hub(context: Context) = registered(context).filter { it.visible }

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
