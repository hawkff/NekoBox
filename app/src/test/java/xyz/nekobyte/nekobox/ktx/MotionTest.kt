package xyz.nekobyte.nekobox.ktx

import android.app.Application
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MotionTest {
    @Test
    fun theClockScalesOnlyNewFramesAndStopsAtZero() {
        val context = RuntimeEnvironment.getApplication()
        val resolver = context.contentResolver
        val key = Settings.Global.ANIMATOR_DURATION_SCALE
        var enabled = true
        val observer = AnimationScaleObserver(context) { enabled = it }
        Settings.Global.putFloat(resolver, key, 2f)
        observer.attach()
        try {
            var time = observer.elapsedSeconds(100)
            assertEquals(0.05f, time, 0.0001f)
            Settings.Global.putFloat(resolver, key, 0f)
            observer.onChange(false)
            assertFalse(enabled)
            assertEquals(0f, observer.elapsedSeconds(100), 0f)
            Settings.Global.putFloat(resolver, key, 0.5f)
            observer.onChange(false)
            assertTrue(enabled)
            time += observer.elapsedSeconds(100)
            assertEquals(0.25f, time, 0.0001f)
        } finally {
            observer.detach()
        }
    }
}
