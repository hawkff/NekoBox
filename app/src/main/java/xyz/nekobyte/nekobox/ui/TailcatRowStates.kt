package xyz.nekobyte.nekobox.ui

import org.json.JSONException
import org.json.JSONObject
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher

/** The service's Tailcat states as the profile rows show them: profile id -> why it does not serve its apps. */
object TailcatRowStates {
    @Volatile
    var reasons: Map<Long, String> = emptyMap()
        private set

    /** Takes INekoBoxService.tailcatStates() (null: no service) and redraws the rows whose reason changed. */
    fun update(json: String?) {
        val now = try {
            JSONObject(json ?: "{}").let { states -> states.keys().asSequence().associate { it.toLong() to states.getString(it) } }
        } catch (_: JSONException) {
            emptyMap()
        } catch (_: NumberFormatException) {
            emptyMap()
        }
        val changed = (reasons.keys + now.keys).filter { reasons[it] != now[it] }
        reasons = now
        if (changed.isNotEmpty()) runOnDefaultDispatcher { changed.forEach { ProfileManager.postUpdate(it, true) } }
    }
}
