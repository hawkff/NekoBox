package xyz.nekobyte.nekobox.ui

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ui.compose.ChoiceRow
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import java.util.Locale

internal fun connectionWidgetIds(context: Context): IntArray = AppWidgetManager.getInstance(context.applicationContext)
    .getAppWidgetIds(ComponentName(context, ConnectWidget::class.java))

internal fun widgetEditorIntent(context: Context, id: Int) = Intent(context, WidgetEditorActivity::class.java)
    .setAction(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE)
    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)

// Only Settings lists widgets. A launcher can open the editor for one bound ID, never the picker.
internal fun widgetChoice(context: Context, id: Int): ChoiceRow {
    val style = WidgetStyles.read(id)
    val size = AppWidgetManager.getInstance(context).getAppWidgetOptions(id)
    val width = size.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
    val height = size.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
    val summary = buildList {
        if (width > 0 && height > 0) add(context.getString(R.string.widget_editor_size, width, height))
        if (style.orbOnly) add(context.getString(R.string.widget_editor_button_only))
        add(style.background?.let(::widgetHex) ?: context.getString(R.string.widget_editor_theme))
        add(context.getString(R.string.widget_editor_percent, style.opacity))
    }
    val swatch = style.background?.let { ColorPainter(Color(it).copy(alpha = style.opacity / 100f)) }
    return ChoiceRow(context.getString(R.string.widget_editor_instance, id), summary.joinToString(" · "), swatch)
}

// Ask Android for this provider's bound IDs, not the list of styles left by earlier saves.
private fun Context.ownsWidget(id: Int) = id > 0 && id in connectionWidgetIds(this)

/** A launcher-supplied intent is untrusted. Never return its other extras, data or URI grants. */
class WidgetEditorActivity : ThemedActivity() {
    private val model: WidgetEditorModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        val id = try {
            intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        } catch (_: RuntimeException) {
            return finish()
        }
        if (intent.action != AppWidgetManager.ACTION_APPWIDGET_CONFIGURE || !ownsWidget(id)) return finish()
        val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        setResult(RESULT_CANCELED, result)
        model.open(id)
        onBackPressedDispatcher.addCallback(this) { if (!model.saving) finish() }
        setComposeContent {
            NekoTheme {
                WidgetEditor(model.draft, model.saving, model::edit, onBackPressedDispatcher::onBackPressed) {
                    // The launcher may have removed it while the editor was open.
                    if (ownsWidget(id)) model.save(id) else finish()
                }
                LaunchedEffect(model.state) {
                    when (model.state) {
                        WidgetSaveState.SAVED, WidgetSaveState.RETRYING -> {
                            if (model.state == WidgetSaveState.RETRYING) Toast.makeText(this@WidgetEditorActivity, R.string.widget_editor_saved_retry, Toast.LENGTH_LONG).show()
                            setResult(RESULT_OK, result)
                            finish()
                        }

                        WidgetSaveState.FAILED -> snackbar(R.string.widget_editor_save_failed).show()

                        else -> Unit
                    }
                }
            }
        }
    }
}

internal enum class WidgetSaveState { EDITING, SAVING, SAVED, RETRYING, FAILED }

/** The draft (including incomplete hex input) and an explicit save survive rotation together. */
internal class WidgetEditorModel : ViewModel() {
    private var current by mutableStateOf<WidgetDraft?>(null)
    val draft get() = checkNotNull(current)
    var state by mutableStateOf(WidgetSaveState.EDITING)
        private set
    val saving get() = state != WidgetSaveState.EDITING && state != WidgetSaveState.FAILED

    fun open(id: Int) {
        if (current == null) current = WidgetDraft(WidgetStyles.read(id))
    }

    fun edit(value: WidgetDraft) {
        if (!saving) current = value
    }

    fun save(id: Int) {
        if (saving || !draft.valid) return
        state = WidgetSaveState.SAVING
        viewModelScope.launch {
            state = try {
                if (WidgetStyles.save(id, draft.style)) WidgetSaveState.SAVED else WidgetSaveState.RETRYING
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                WidgetSaveState.FAILED
            }
        }
    }
}

private val RGB = Regex("#?[0-9a-fA-F]{6}")
private fun widgetHex(color: Int) = "#%06X".format(Locale.ROOT, color and 0xffffff)

/** null means Follow theme; an empty or incomplete field keeps the last valid preview but cannot be saved. */
internal data class WidgetDraft(val style: WidgetStyle = WidgetStyle(), val hex: String? = style.background?.let(::widgetHex)) {
    val valid get() = hex == null || RGB.matches(hex)

    fun typeHex(input: String): WidgetDraft {
        val text = input.trim()
        if (!RGB.matches(text)) return copy(hex = text)
        val color = text.removePrefix("#").toInt(16) or android.graphics.Color.BLACK
        return copy(style = style.copy(background = color, opacity = style.opacity.takeIf { it > 0 } ?: 100), hex = text)
    }
}
