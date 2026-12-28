package xyz.nekobyte.nekobox.ui

import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.OvershootInterpolator
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.EaseOut
import xyz.nekobyte.nekobox.widget.CheckCat
import kotlin.math.min

/** How a finding of the connection check or the NAT test reads. */
enum class CheckTone { OK, WARNING, INFO }

private class ToneLook(val icon: Int, val color: Color, val name: Int)

@Composable
private fun look(tone: CheckTone) = when (tone) {
    CheckTone.OK -> ToneLook(R.drawable.ic_check, MaterialTheme.colorScheme.primary, R.string.check_tone_ok)
    CheckTone.WARNING -> ToneLook(R.drawable.ic_warning, MaterialTheme.colorScheme.error, R.string.check_tone_warning)
    CheckTone.INFO -> ToneLook(R.drawable.ic_info, MaterialTheme.colorScheme.onSurfaceVariant, R.string.check_tone_info)
}

/** One finding: the tone's icon, named for screen readers, then what was checked and what came out. */
@Composable
fun CheckResult(title: String, status: String, tone: CheckTone, detail: String? = null) {
    val look = look(tone)
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = 10.dp).testTag(CHECK_RESULT)) {
        Icon(painterResource(look.icon), stringResource(look.name), Modifier.size(24.dp), look.color)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(status, Modifier.padding(top = 2.dp), secondary, style = MaterialTheme.typography.bodyMedium)
            if (!detail.isNullOrEmpty()) SelectionContainer { Text(detail, Modifier.padding(top = 4.dp), secondary, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

/** A check's overall answer, after the tone's icon; a neutral answer keeps the text color. */
@Composable
fun CheckVerdict(text: String, tone: CheckTone, modifier: Modifier = Modifier) {
    val look = look(tone)
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(look.icon), null, tint = look.color)
        Spacer(Modifier.width(12.dp))
        Text(text, color = if (tone == CheckTone.INFO) LocalContentColor.current else look.color, style = MaterialTheme.typography.titleLarge)
    }
}

/** A heading over the findings that follow it. */
@Composable
fun CheckSection(title: String) {
    Text(title, Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 2.dp).semantics { heading() }, MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
}

/**
 * Brings a result in with a short rise and fade, [order] places after the first of its batch, so a list arrives as a
 * list. With animations off it simply appears.
 */
@Composable
fun Reveal(order: Int, content: @Composable () -> Unit) {
    val shown = remember { Animatable(0f) }
    LaunchedEffect(Unit) { shown.animateTo(1f, tween(220, min(order * 35, 245)) { EaseOut.getInterpolation(it) }) }
    Box(
        Modifier.graphicsLayer {
            alpha = shown.value
            translationY = (1 - shown.value) * 12.dp.toPx()
        },
    ) { content() }
}

/** The cat of the network checks, in [pose]; TalkBack passes it by, as the button says the same in words. */
@Composable
fun CheckCatView(pose: CheckCat.Pose, modifier: Modifier = Modifier) {
    var showing by remember { mutableStateOf(true) }
    AndroidView(
        { CheckCat(it).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO } },
        // Its own layer: the cat redraws while it moves, and only the cat needs drawing again, not the page.
        modifier.fillMaxWidth().height(120.dp).onGloballyPositioned { showing = !it.boundsInWindow().isEmpty }.graphicsLayer(),
    ) {
        it.pose = pose
        it.showing = showing
    }
}

/**
 * The button that runs a network check: a capsule centered at three quarters of the width, up to 400 dp. While the
 * check runs it draws in to a round spinner, so it can't be tapped twice, and grows back with its new [label] when the
 * check is done. It keeps saying what happens: its label, or while it spins, its description. It squeezes a little
 * under a finger and springs back when it lifts.
 */
@Composable
fun CheckButton(running: Boolean, label: String, @DrawableRes icon: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    // 0 is the capsule, 1 the circle.
    val round by animateFloatAsState(if (running) 1f else 0f, tween(if (running) SHRINK else GROW, easing = FastOutSlowInEasing), label = "round")
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val squeeze by animateFloatAsState(
        if (pressed) 0.96f else 1f,
        if (pressed) tween(100) else tween(320) { OVERSHOOT.getInterpolation(it) },
        label = "squeeze",
    )
    val view = LocalView.current
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val capsule = min(maxWidth * 0.75f, 400.dp)
        // Only the shrink needs the old label's height: the retry label may wrap differently.
        val density = LocalDensity.current
        var capsuleHeight by remember { mutableStateOf(HEIGHT) }
        Box(
            Modifier.width(lerp(capsule, HEIGHT, round)).heightIn(min = if (running) lerp(capsuleHeight, HEIGHT, round) else HEIGHT)
                .graphicsLayer {
                    scaleX = squeeze
                    scaleY = squeeze
                }
                .background(MaterialTheme.colorScheme.primary, CircleShape)
                .clip(CircleShape)
                .clickable(interaction, ripple(), enabled = !running, role = Role.Button) {
                    view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    onClick()
                }
                .semantics {
                    liveRegion = LiveRegionMode.Polite
                    // Named whenever the label is not drawn: running, and while the capsule draws in or grows back.
                    if (running || round != 0f) contentDescription = label
                }
                .testTag(CHECK_BUTTON),
            contentAlignment = Alignment.Center,
        ) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onPrimary) {
                // Use the same progress as the shape so a fast result reverses the fade without a flash.
                if (round > 0f) {
                    CircularProgressIndicator(Modifier.size(24.dp).graphicsLayer { alpha = round }, LocalContentColor.current, 3.dp)
                }
                if (!running) {
                    // Keep the label at its final line breaks while the capsule opens around it.
                    val reveal = if (round == 0f) {
                        Modifier
                    } else {
                        Modifier.clearAndSetSemantics {}.layout { measurable, constraints ->
                            val row = measurable.measure(constraints.copy(maxWidth = capsule.roundToPx()))
                            val height = lerp(row.height.toDp(), HEIGHT, round).roundToPx()
                            layout(constraints.maxWidth, height) {
                                if (round < 0.25f) {
                                    row.placeWithLayer((constraints.maxWidth - row.width) / 2, (height - row.height) / 2) { alpha = 1f - 4f * round }
                                }
                            }
                        }
                    }
                    Row(
                        reveal.heightIn(min = HEIGHT).onSizeChanged { capsuleHeight = with(density) { it.height.toDp() } }
                            .padding(start = 24.dp, top = 8.dp, end = 28.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(painterResource(icon), null, Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(label, style = MaterialTheme.typography.labelLarge.copy(fontSize = 16.sp), textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}

private val HEIGHT = 56.dp
private const val SHRINK = 240
private const val GROW = 280
private val OVERSHOOT = OvershootInterpolator()

/** Test tags of the check button and of a finding. */
const val CHECK_BUTTON = "check_button"
const val CHECK_RESULT = "check_result"
