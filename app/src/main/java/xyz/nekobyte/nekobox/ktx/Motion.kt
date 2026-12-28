package xyz.nekobyte.nekobox.ktx

import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.Context
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.animation.PathInterpolator

/** Entrances and state changes: exponential ease-out, quick to move and soft to settle. */
val EaseOut: TimeInterpolator = PathInterpolator(0.16f, 1f, 0.3f, 1f)

/** Exits: exponential ease-in, the mirror of [EaseOut]. */
val EaseIn: TimeInterpolator = PathInterpolator(0.7f, 0f, 0.84f, 0f)

/** Whether the system plays animations: off when the user removed them or set their duration to zero. */
fun Context.animationsOn(): Boolean = if (Build.VERSION.SDK_INT >= 26) {
    ValueAnimator.areAnimatorsEnabled()
} else {
    Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
}

// TimeAnimator supplies real milliseconds, even when duration-based animations slow down or stop.
internal class AnimationScaleObserver(context: Context, private val changed: (Boolean) -> Unit) : ContentObserver(Handler(Looper.getMainLooper())) {
    private val resolver = context.contentResolver
    private var scale = 1f

    // Scale only the new frame, never time already played at a different speed.
    fun elapsedSeconds(deltaMillis: Long) = if (scale > 0f) deltaMillis / (1000f * scale) else 0f

    fun attach() {
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, this)
        scale = readScale()
    }

    fun detach() = resolver.unregisterContentObserver(this)

    override fun onChange(selfChange: Boolean) {
        scale = readScale()
        changed(scale > 0f)
    }

    private fun readScale() = Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
}
