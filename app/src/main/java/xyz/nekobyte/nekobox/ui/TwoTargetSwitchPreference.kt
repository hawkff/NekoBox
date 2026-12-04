package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.util.AttributeSet
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.preference.PreferenceViewHolder
import androidx.preference.SwitchPreference
import xyz.nekobyte.nekobox.R

/**
 * A switch row with two targets, as in Android's Settings: the row body runs the click listener (it opens a screen),
 * and the switch past the divider only toggles. TalkBack reads the switch by the row's title and the body's click as
 * [bodyActionLabel].
 */
class TwoTargetSwitchPreference @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : SwitchPreference(context, attrs) {

    var bodyActionLabel: CharSequence? = null

    init {
        widgetLayoutResource = R.layout.preference_widget_two_target_switch
    }

    // The body does not toggle; the click goes on to the click listener.
    override fun onClick() = Unit

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        holder.findViewById(android.R.id.switch_widget).contentDescription = title
        ViewCompat.replaceAccessibilityAction(holder.itemView, AccessibilityActionCompat.ACTION_CLICK, bodyActionLabel, null)
    }
}
