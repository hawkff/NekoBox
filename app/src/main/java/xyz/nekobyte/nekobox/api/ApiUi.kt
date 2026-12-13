package xyz.nekobyte.nekobox.api

import android.content.Intent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ui.*
import xyz.nekobyte.nekobox.utils.AppLocale
import xyz.nekobyte.nekobox.utils.Theme
import java.lang.ref.WeakReference

internal object ApiUi {
    private var current = WeakReference<MainActivity>(null)
    fun attach(activity: MainActivity) {
        current = WeakReference(activity)
    }

    /** The `ui.navigate` names of screens with an activity of their own. */
    internal val activities = mapOf(
        "assets" to AssetsActivity::class.java,
        "routing" to RoutingProfilesActivity::class.java,
        "automation" to NetworkAutomationActivity::class.java,
        "sharing" to ShareConnectionActivity::class.java,
        "apps" to SplitTunnelingActivity::class.java,
    )

    suspend fun status() = withContext(Dispatchers.Main) {
        val activity = current.get()?.takeUnless { it.isFinishing || it.isDestroyed }
        JSONObject().put("available", activity != null).put("focused", activity?.hasWindowFocus() == true)
            .put("screens", JSONArray((uiNavigateDestinations.keys + activities.keys).toList()))
    }

    suspend fun navigate(screen: String) = withContext(Dispatchers.Main) {
        val activity = current.get()?.takeUnless { it.isFinishing || it.isDestroyed }
            ?: reject("ui_unavailable", "Launch MainActivity before navigating")
        val destination = uiNavigateDestinations[screen]
        val target = activities[screen]
        requireApi(destination != null || target != null, "Unknown screen")
        if (destination != null) {
            activity.startActivity(Intent(activity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            if (destination == Destination.Routing) activity.showRouting(options = false) else activity.show(destination)
        } else {
            activity.startActivity(Intent(activity, target))
        }
        JSONObject().put("screen", screen)
    }

    suspend fun recreate() = withContext(Dispatchers.Main) {
        val activity = current.get()?.takeUnless { it.isFinishing || it.isDestroyed }
            ?: reject("ui_unavailable", "Launch MainActivity before recreating the screen")
        Theme.currentNightMode = DataStore.nightTheme
        Theme.apply(NekoBox.application)
        Theme.applyNightTheme()
        AppLocale.apply()
        activity.recreate()
        JSONObject().put("accepted", true)
    }
}
