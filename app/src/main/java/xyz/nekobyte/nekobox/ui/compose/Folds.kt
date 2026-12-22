package xyz.nekobyte.nekobox.ui.compose

import androidx.compose.animation.core.EaseInExpo
import androidx.compose.animation.core.EaseOutExpo
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment

/** A fold opens: its room grows from the top, so what it holds stays against what it opens from, and fades in after. */
internal val DETAILS_IN = expandVertically(tween(250, easing = EaseOutExpo), Alignment.Top) + fadeIn(tween(200, 50, EaseOutExpo))

/** A fold closes: what goes fades out while the rest moves up. */
internal val DETAILS_OUT = shrinkVertically(tween(250, easing = EaseInExpo), Alignment.Top) + fadeOut(tween(100, easing = EaseInExpo))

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
