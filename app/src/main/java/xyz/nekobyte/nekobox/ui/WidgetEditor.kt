package xyz.nekobyte.nekobox.ui

import android.view.View
import android.widget.FrameLayout
import android.widget.RemoteViews
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.isEmpty
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.EditorChips
import xyz.nekobyte.nekobox.ui.compose.EditorField
import xyz.nekobyte.nekobox.ui.compose.EditorNote
import xyz.nekobyte.nekobox.ui.compose.EditorSection
import xyz.nekobyte.nekobox.ui.compose.EditorSwitch
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import kotlin.math.roundToInt

@Composable
internal fun WidgetEditor(draft: WidgetDraft, saving: Boolean, edit: (WidgetDraft) -> Unit, cancel: () -> Unit, save: () -> Unit) {
    NekoScaffold(
        stringResource(R.string.widget_editor_title),
        {},
        0.dp,
        onUp = cancel,
        upIcon = R.drawable.ic_close,
        upDescription = stringResource(android.R.string.cancel),
        liveGlass = false,
        actions = { glass ->
            BarButton(R.drawable.ic_settings_backup_restore, stringResource(R.string.widget_editor_reset), { edit(WidgetDraft(WidgetStyles.defaultStyle)) }, glass = glass)
            val color = LocalContentColor.current
            TextButton(save, enabled = draft.valid && !saving, colors = ButtonDefaults.textButtonColors(contentColor = color, disabledContentColor = color.copy(alpha = 0.38f))) {
                Text(stringResource(R.string.widget_editor_save))
            }
        },
    ) { padding ->
        BoxWithConstraints(
            Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars).only(WindowInsetsSides.Bottom)),
            contentAlignment = Alignment.TopCenter,
        ) {
            // Keep the sample in sight while scrolling, unless it would crowd out the controls or keyboard.
            val pinPreview = maxHeight >= 420.dp
            Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(horizontal = 16.dp)) {
                if (pinPreview) WidgetPreview(draft.style)
                Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                    if (!pinPreview) WidgetPreview(draft.style)
                    WidgetFields(draft, edit)
                }
            }
        }
    }
}

@Composable
private fun WidgetFields(draft: WidgetDraft, edit: (WidgetDraft) -> Unit) {
    val style = draft.style
    fun update(value: WidgetStyle) = edit(draft.copy(style = value))
    EditorSwitch(stringResource(R.string.widget_editor_button_only), style.orbOnly, { update(style.copy(orbOnly = it)) })
    if (style.orbOnly) EditorNote(stringResource(R.string.widget_editor_no_names))
    EditorSection(stringResource(R.string.widget_editor_background))
    fun pickColor(color: Int?) = edit(WidgetDraft(style.copy(background = color, opacity = style.opacity.takeIf { it > 0 } ?: 100)))
    Swatches(style.background.takeIf { draft.valid && style.opacity > 0 }, ::pickColor)
    EditorChips(
        listOf(stringResource(R.string.widget_editor_theme), stringResource(R.string.widget_editor_transparent)),
        { if (it == 0) draft.hex == null && style.opacity > 0 else style.opacity == 0 },
        {
            if (it == 0) {
                pickColor(null)
            } else {
                update(style.copy(opacity = if (style.opacity == 0) 100 else 0))
            }
        },
    )
    EditorField(
        draft.hex.orEmpty(),
        { edit(draft.typeHex(it)) },
        stringResource(R.string.widget_editor_hex),
        capitalization = KeyboardCapitalization.Characters,
        placeholder = "#RRGGBB",
        error = if (draft.valid) null else stringResource(R.string.widget_editor_hex_error),
        clearable = true,
    )
    val opacity = stringResource(R.string.widget_editor_opacity)
    val percent = stringResource(R.string.widget_editor_percent, style.opacity)
    Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(opacity, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        Text(percent, style = MaterialTheme.typography.titleMedium)
    }
    val slider = rememberSliderState(trackRange = 0f..100f)
    slider.value = style.opacity.toFloat()
    Slider(
        slider,
        { update(style.copy(opacity = it.roundToInt())) },
        Modifier.semantics {
            contentDescription = opacity
            stateDescription = percent
        },
    )
    EditorSwitch(stringResource(R.string.widget_editor_outline), style.outline, { update(style.copy(outline = it)) })
    if (style.orbOnly) return
    EditorSection(stringResource(R.string.widget_editor_ink))
    EditorChips(
        listOf(stringResource(R.string.auto), stringResource(R.string.night_mode_light), stringResource(R.string.night_mode_dark)),
        { style.ink == WidgetInk.entries[it] },
        { update(style.copy(ink = WidgetInk.entries[it])) },
    )
    EditorSection(stringResource(R.string.widget_editor_show))
    EditorSwitch(stringResource(R.string.profile_name), style.showProfile, { update(style.copy(showProfile = it)) })
    EditorSwitch(stringResource(R.string.group_name), style.showGroup, { update(style.copy(showGroup = it)) })
    EditorSwitch(stringResource(R.string.widget_editor_speed), style.showSpeed, { update(style.copy(showSpeed = it)) })
    EditorSwitch(stringResource(R.string.widget_editor_shortcuts), style.showShortcuts, { update(style.copy(showShortcuts = it)) })
    if (style.showShortcuts) EditorNote(stringResource(R.string.widget_editor_shortcut_names))
}

private val swatches = listOf(
    android.graphics.Color.BLACK to R.string.widget_editor_black,
    0xff29313f.toInt() to R.string.widget_editor_slate,
    0xff23468a.toInt() to R.string.widget_editor_blue,
    0xff146558.toInt() to R.string.widget_editor_teal,
    0xff60468b.toInt() to R.string.widget_editor_violet,
    android.graphics.Color.WHITE to R.string.widget_editor_white,
)

@Composable
private fun Swatches(selected: Int?, pick: (Int) -> Unit) {
    FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.SpaceBetween) {
        for ((rgb, name) in swatches) {
            val label = stringResource(name)
            val color = Color(rgb)
            val checked = rgb == selected
            Box(
                Modifier.size(48.dp).selectable(checked, role = Role.RadioButton) { pick(rgb) }.semantics { contentDescription = label },
                contentAlignment = Alignment.Center,
            ) {
                val border = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                Box(Modifier.size(36.dp).background(color, CircleShape).border(if (checked) 2.dp else 1.dp, border, CircleShape), contentAlignment = Alignment.Center) {
                    if (checked) Icon(painterResource(R.drawable.ic_check), null, tint = if (color.luminance() > 0.18f) Color.Black else Color.White)
                }
            }
        }
    }
}

@Composable
private fun WidgetPreview(style: WidgetStyle) {
    // Inflate framework views like a launcher. AppCompat substitutes views RemoteViews can't update.
    val context = LocalContext.current.applicationContext
    val latest by rememberUpdatedState(style)
    val label = stringResource(R.string.widget_editor_preview)
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(
        Modifier.fillMaxWidth().padding(top = 12.dp).clip(MaterialTheme.shapes.extraLarge)
            .drawBehind {
                drawRect(colors.surfaceContainerHigh)
                drawRect(colors.onSurface.copy(alpha = 0.24f), topLeft = Offset(size.width / 2, 0f))
            }
            .padding(12.dp).height(156.dp),
    ) {
        val width = maxWidth.value
        val height = maxHeight.value
        // Drop intermediate slider positions, not the last one. Only the View operations need the main thread.
        val preview by produceState<RemoteViews?>(null, context, width, height) {
            snapshotFlow { latest }.conflate().collect { sample ->
                value = withContext(Dispatchers.Default) { ConnectWidgets.preview(context, sample, width, height) }
                delay(50)
            }
        }
        preview?.let { views ->
            key(views.layoutId) {
                AndroidView(
                    factory = { FrameLayout(context) },
                    modifier = Modifier.fillMaxSize(),
                    update = { host ->
                        if (host.isEmpty()) {
                            val sample = views.apply(context, host)
                            sample.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                            host.addView(sample)
                        } else {
                            views.reapply(context, host.getChildAt(0))
                        }
                    },
                )
            }
        }
    }
    EditorNote(label, Modifier.padding(top = 4.dp))
}
