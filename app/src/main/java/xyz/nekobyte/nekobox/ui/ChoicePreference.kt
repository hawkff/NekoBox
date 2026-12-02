package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.graphics.drawable.Drawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.CheckedTextView
import android.widget.LinearLayout
import android.widget.RadioButton
import androidx.core.content.res.use
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.widget.NestedScrollView
import androidx.core.widget.TextViewCompat
import androidx.preference.ListPreference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.getColorAttr

/**
 * A choice from a list, picked in a dialog: one radio row per entry, with a line under the entries
 * that need explaining ([entrySummaries]). Picking a row saves it and closes the dialog.
 */
open class ChoicePreference @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ListPreference(context, attrs) {

    /** One line per entry, shown under its name; null when the names say enough. */
    var entrySummaries: Array<CharSequence>? = context.obtainStyledAttributes(attrs, R.styleable.ChoicePreference).use {
        it.getTextArray(R.styleable.ChoicePreference_entrySummaries)
    }

    init {
        isSingleLineTitle = false
    }

    override fun onClick() {
        val names = entries ?: return
        val values = entryValues ?: return
        val rows = names.mapIndexed { index, name -> name to entrySummaries?.getOrNull(index) }
        showChoiceDialog(context, title, rows, checkedIndex()) { choose(values[it].toString()) }
    }

    /** The row shown as picked. */
    protected open fun checkedIndex() = findIndexOfValue(value)

    /**
     * Saves a picked value; a subclass may ask for more first. The row shown can stand in for a stored value no row
     * offers (see the glass style in SettingsPreferenceFragment): picking it then saves it too.
     */
    protected open fun choose(newValue: String) {
        val stored = if (shouldPersist()) getPersistedString(value) else value
        if ((newValue == value && newValue == stored) || !callChangeListener(newValue)) return
        // setValue saves only a change from the value shown.
        if (newValue != value) value = newValue else persistString(newValue)
    }
}

/**
 * A choice in a dialog: one radio row per entry, with a smaller line under the entries that have
 * one, and Cancel. Picking a row closes the dialog and hands [onPick] its index; [checked] opens in view.
 * [icons], when given, end each row at 48 dp.
 */
// The rows sit in a plain scrolling column: a dialog's list view sizes itself before its rows wrap, which
// cut off rows with a second line.
internal fun showChoiceDialog(
    context: Context,
    title: CharSequence?,
    rows: List<Pair<CharSequence, CharSequence?>>,
    checked: Int,
    icons: List<Drawable>? = null,
    onPick: (Int) -> Unit,
) {
    val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val scroll = NestedScrollView(context).apply { addView(column) }
    val dialog = MaterialAlertDialogBuilder(context)
        .setTitle(title)
        .setView(scroll)
        .setNegativeButton(android.R.string.cancel, null)
        .create()
    val inflater = LayoutInflater.from(dialog.context)
    rows.forEachIndexed { index, (name, summary) ->
        val row = inflater.inflate(R.layout.item_choice, column, false) as CheckedTextView
        row.text = choiceRow(dialog.context, name, summary)
        row.isChecked = index == checked
        icons?.get(index)?.let { icon ->
            val size = context.resources.getDimensionPixelSize(R.dimen.choice_icon_size)
            icon.setBounds(0, 0, size, size)
            TextViewCompat.setCompoundDrawablesRelative(row, TextViewCompat.getCompoundDrawablesRelative(row)[0], null, icon, null)
        }
        row.setOnClickListener {
            dialog.dismiss()
            onPick(index)
        }
        ViewCompat.setAccessibilityDelegate(row, RadioRole)
        column.addView(row)
    }
    dialog.show()
    column.getChildAt(checked)?.let { row -> scroll.post { scroll.scrollTo(0, row.top - (scroll.height - row.height) / 2) } }
}

private fun choiceRow(context: Context, name: CharSequence, summary: CharSequence?): CharSequence {
    if (summary.isNullOrEmpty()) return name
    return SpannableStringBuilder(name).append('\n').apply {
        val start = length
        append(summary)
        setSpan(RelativeSizeSpan(0.875f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(ForegroundColorSpan(context.getColorAttr(android.R.attr.textColorSecondary)), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}

/** Screen readers announce a row as a radio button, picked or not. */
private object RadioRole : AccessibilityDelegateCompat() {
    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
        super.onInitializeAccessibilityNodeInfo(host, info)
        info.className = RadioButton::class.java.name
    }
}
