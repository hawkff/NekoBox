package xyz.nekobyte.nekobox.ui

import android.annotation.SuppressLint
import android.appwidget.AppWidgetManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import xyz.nekobyte.nekobox.database.DataStore

internal enum class WidgetInk { AUTO, LIGHT, DARK }

internal data class WidgetStyle(
    val background: Int? = Color.BLACK,
    val opacity: Int = 100,
    val ink: WidgetInk = WidgetInk.AUTO,
    val outline: Boolean = true,
    val showProfile: Boolean = true,
    val showGroup: Boolean = true,
    val showSpeed: Boolean = true,
    val showShortcuts: Boolean = true,
    val orbOnly: Boolean = false,
) {
    val alpha get() = (opacity.coerceIn(0, 100) * 255 + 50) / 100

    fun encode() = JSONObject().apply {
        put("background", background ?: JSONObject.NULL)
        put("opacity", opacity.coerceIn(0, 100))
        put("ink", ink.name)
        put("outline", outline)
        put("showProfile", showProfile)
        put("showGroup", showGroup)
        put("showSpeed", showSpeed)
        put("showShortcuts", showShortcuts)
        put("orbOnly", orbOnly)
    }
}

internal object WidgetStyles {
    const val KEY = "widgetStyles"
    val stored get() = DataStore.configurationStore.getString(KEY)
    private val privateFallback = WidgetStyle(orbOnly = true, showProfile = false, showGroup = false, showSpeed = false, showShortcuts = false)

    private fun parse(raw: String) = try {
        JSONObject(raw)
    } catch (_: JSONException) {
        null
    }

    // Unconfigured widgets keep an existing opt-in to wallpaper colors.
    val defaultStyle get() = if (Build.VERSION.SDK_INT >= 31 && DataStore.widgetMaterialYou) WidgetStyle(background = null) else WidgetStyle()

    // The launcher keeps options even when the provider process dies between restore and remap.
    // Before Android 11 the same key works as an ordinary widget option.
    @SuppressLint("InlinedApi")
    private const val RESTORED = AppWidgetManager.OPTION_APPWIDGET_RESTORE_COMPLETED

    fun pendingRestore(options: Bundle) = !options.getBoolean(RESTORED, true)

    fun markRestored(manager: AppWidgetManager, id: Int, complete: Boolean) {
        manager.updateAppWidgetOptions(id, Bundle().apply { putBoolean(RESTORED, complete) })
    }

    fun read(id: Int): WidgetStyle {
        val options = AppWidgetManager.getInstance(ConnectWidgets.hostContext).getAppWidgetOptions(id)
        return if (pendingRestore(options)) privateFallback else read(intArrayOf(id)).getValue(id)
    }

    fun read(ids: IntArray, raw: String? = stored): Map<Int, WidgetStyle> {
        val default = defaultStyle
        // A missing entry is new. An unreadable one may have hidden names or speed; never reveal them by default.
        if (raw == null) return ids.associateWith { default }
        val styles = parse(raw) ?: return ids.associateWith { privateFallback }
        return ids.associateWith { id ->
            val key = id.toString()
            if (!styles.has(key)) return@associateWith default
            try {
                val row = styles.getJSONObject(key)
                WidgetStyle(
                    background = if (row.isNull("background")) null else row.getInt("background"),
                    opacity = row.getInt("opacity").coerceIn(0, 100),
                    ink = WidgetInk.entries.firstOrNull { it.name == row.optString("ink") } ?: WidgetInk.AUTO,
                    outline = row.getBoolean("outline"),
                    showProfile = row.getBoolean("showProfile"),
                    showGroup = row.getBoolean("showGroup"),
                    showSpeed = row.getBoolean("showSpeed"),
                    showShortcuts = row.getBoolean("showShortcuts"),
                    orbOnly = row.getBoolean("orbOnly"),
                )
            } catch (_: JSONException) {
                privateFallback
            }
        }
    }

    suspend fun save(id: Int, style: WidgetStyle) = withContext(NonCancellable + Dispatchers.IO) {
        require(id > 0)
        // If the whole document is corrupt, repair the chosen widget without revealing the others.
        val recovery = stored?.takeIf { parse(it) == null }?.let {
            JSONObject().apply {
                for (other in connectionWidgetIds(ConnectWidgets.hostContext)) put(other.toString(), privateFallback.encode())
            }
        }
        val saved = DataStore.configurationStore.updateStringDurable(KEY) { raw ->
            val styles = if (raw == null) JSONObject() else parse(raw) ?: checkNotNull(recovery)
            styles.put(id.toString(), style.encode()).toString()
        }
        check(saved)
        ConnectWidgets.refreshAfterSave(id)
    }

    // Android can move one widget onto another's old id. Remove all the sources before writing any destinations.
    suspend fun remap(old: IntArray, new: IntArray?) {
        require(new == null || old.size == new.size)
        DataStore.configurationStore.updateStringDurable(KEY) { raw ->
            val styles = if (raw == null) JSONObject() else parse(raw) ?: return@updateStringDurable null
            val moved = old.map { styles.remove(it.toString()) }
            if (new == null && moved.all { it == null }) return@updateStringDurable null
            // Android can restore a widget without the device-only settings that hid its labels.
            new?.forEachIndexed { index, id -> styles.put(id.toString(), moved[index] ?: privateFallback.encode()) }
            styles.toString()
        }
    }
}
