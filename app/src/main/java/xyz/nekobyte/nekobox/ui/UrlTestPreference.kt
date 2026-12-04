package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import androidx.core.content.res.TypedArrayUtils
import androidx.core.view.isVisible
import androidx.preference.EditTextPreference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore

class UrlTestPreference
@JvmOverloads
constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = TypedArrayUtils.getAttr(
        context,
        R.attr.editTextPreferenceStyle,
        android.R.attr.editTextPreferenceStyle,
    ),
    defStyleRes: Int = 0,
) : EditTextPreference(context, attrs, defStyleAttr, defStyleRes) {

    var concurrent: EditText? = null
    var timeout: EditText? = null

    init {
        dialogLayoutResource = R.layout.layout_urltest_preference_dialog

        setOnBindEditTextListener {
            // findViewById (not ViewBinding): the dialog view is supplied by the AndroidX
            // EditTextPreference bind callback (it.rootView), not an app layout binding.
            concurrent = it.rootView.findViewById(R.id.edit_concurrent)
            concurrent?.apply {
                setText(DataStore.connectionTestConcurrent.toString())
            }
            timeout = it.rootView.findViewById(R.id.edit_timeout)
            timeout?.apply {
                setText(DataStore.connectionTestTimeout.toString())
            }
            it.rootView.findViewById<LinearLayout>(R.id.concurrent_layout)?.isVisible = true
            it.rootView.findViewById<LinearLayout>(R.id.timeout_layout)?.isVisible = true
        }

        setOnPreferenceChangeListener { _, _ ->
            concurrent?.apply {
                var newConcurrent = text?.toString()?.toIntOrNull()
                if (newConcurrent == null || newConcurrent <= 0) {
                    newConcurrent = 5
                }
                DataStore.connectionTestConcurrent = newConcurrent
            }
            timeout?.apply {
                var newTimeout = text?.toString()?.toIntOrNull()
                if (newTimeout == null || newTimeout <= 0) {
                    newTimeout = 3000
                }
                DataStore.connectionTestTimeout = newTimeout
            }
            true
        }
    }
}

/** The connection test of Settings: its URL, how many profiles it tests at once and how long it waits for each. */
internal fun urlTestDialog(context: Context, title: CharSequence?) {
    val view = View.inflate(context, R.layout.layout_urltest_preference_dialog, null)
    val url = view.findViewById<EditText>(android.R.id.edit).apply { setText(DataStore.connectionTestURL) }
    val concurrent = view.findViewById<EditText>(R.id.edit_concurrent).apply { setText(DataStore.connectionTestConcurrent.toString()) }
    val timeout = view.findViewById<EditText>(R.id.edit_timeout).apply { setText(DataStore.connectionTestTimeout.toString()) }
    view.findViewById<View>(R.id.concurrent_layout).isVisible = true
    view.findViewById<View>(R.id.timeout_layout).isVisible = true
    MaterialAlertDialogBuilder(context)
        .setTitle(title)
        .setView(view)
        .setPositiveButton(android.R.string.ok) { _, _ ->
            DataStore.connectionTestURL = url.text.toString()
            DataStore.connectionTestConcurrent = concurrent.text.toString().toIntOrNull()?.takeIf { it > 0 } ?: 5
            DataStore.connectionTestTimeout = timeout.text.toString().toIntOrNull()?.takeIf { it > 0 } ?: 3000
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}
