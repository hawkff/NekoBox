package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.util.AttributeSet

/** MTU from the list, or any value in [CUSTOM_RANGE] through its Custom row. */
class MTUPreference @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ChoicePreference(context, attrs) {

    init {
        setSummaryProvider { value }
    }

    // A value that is not in the list was typed in: its row is Custom, the last one.
    override fun checkedIndex() = findIndexOfValue(value).takeIf { it >= 0 } ?: entryValues.lastIndex

    override fun choose(newValue: String) {
        if (newValue != CUSTOM) return super.choose(newValue)
        numberDialog(context, title, value?.toIntOrNull() ?: 1500, CUSTOM_RANGE) { super.choose(it.toString()) }
    }

    private companion object {
        const val CUSTOM = "custom"
        val CUSTOM_RANGE = 1000..10000
    }
}

/**
 * The MTU picker of Settings: [entries] with their [summaries], the last one Custom, which asks for any value in
 * 1000..10000. A [current] value not in [values] was typed in: its row is Custom.
 */
internal fun pickMtu(context: Context, title: CharSequence?, entries: List<String>, values: List<String>, summaries: List<String>?, current: String, onPick: (String) -> Unit) {
    val rows = entries.mapIndexed { index, name -> name to summaries?.getOrNull(index) }
    showChoiceDialog(context, title, rows, values.indexOf(current).takeIf { it >= 0 } ?: values.lastIndex) { index ->
        if (values[index] != "custom") return@showChoiceDialog onPick(values[index])
        numberDialog(context, title, current.toIntOrNull() ?: 1500, 1000..10000) { onPick(it.toString()) }
    }
}
