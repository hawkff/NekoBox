package xyz.nekobyte.nekobox.ui.compose

import androidx.compose.animation.core.EaseInExpo
import androidx.compose.animation.core.EaseOutExpo
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import xyz.nekobyte.nekobox.R

// Move with the chevron in both directions. Easing the collapse in would leave a gap after the fade.
internal fun <T> foldMotion() = tween<T>(250, easing = EaseOutExpo)
internal val FOLD_FADE_IN = tween<Float>(200, 50, EaseOutExpo)
internal val FOLD_FADE_OUT = tween<Float>(100, easing = EaseInExpo)

internal val DETAILS_IN = expandVertically(foldMotion(), Alignment.Top) + fadeIn(FOLD_FADE_IN)
internal val DETAILS_OUT = shrinkVertically(foldMotion(), Alignment.Top) + fadeOut(FOLD_FADE_OUT)

@Composable
internal fun FoldChevron(open: Boolean, modifier: Modifier = Modifier, tint: Color = LocalContentColor.current) {
    val turn = animateFloatAsState(if (open) 180f else 0f, foldMotion(), label = "chevron")
    Icon(painterResource(R.drawable.ic_expand_more), null, modifier.graphicsLayer { rotationZ = turn.value }, tint)
}

/** A mark that takes no room of its own, as a bar over a card's edge, comes and goes. */
internal val MARK_IN = fadeIn(tween(150, easing = EaseOutExpo))
internal val MARK_OUT = fadeOut(tween(100, easing = EaseInExpo))

/** What was read comes in over the wait for it, which goes sooner. */
internal const val LOADED_FADE = 210
internal const val WAIT_FADE = 90
internal val LOADED_IN = fadeIn(tween(LOADED_FADE, easing = EaseOutExpo))
internal val LOADED_OUT = fadeOut(tween(WAIT_FADE, easing = EaseInExpo))

/** [value], or while it is null the last one that was not: what an exit still shows. */
@Composable
internal fun <T : Any> lastShown(value: T?): T? {
    val last = remember { Last<T>(null) }
    if (value != null) last.value = value
    return last.value
}

private class Last<T : Any>(var value: T?)
