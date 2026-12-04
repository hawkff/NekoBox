package xyz.nekobyte.nekobox.ui

import android.app.Application
import android.content.ComponentName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv

/** After an import that brought a Tailcat profile, the scanner opens the Tailcat screen only while it is still in front. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ScannerActivityTest {
    private val app = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(app).declareComponentUnbindable(ComponentName(app, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
    }

    // What the scanner started on its own, such as the camera permission request.
    private fun drainStarts(scanner: ScannerActivity) {
        while (shadowOf(scanner).nextStartedActivity != null) Unit
    }

    @Test
    fun anOpenScannerOpensTheTailcatScreen() {
        val scanner = Robolectric.buildActivity(ScannerActivity::class.java).setup()
        scanner.get().importedTailcat.set(true)
        drainStarts(scanner.get())
        scanner.get().finishImport()
        val started = shadowOf(scanner.get()).nextStartedActivity
        assertEquals(TailcatFragment.ACTION_OPEN, started?.action)
        assertTrue(scanner.get().isFinishing)
        scanner.pause().stop().destroy()
    }

    // An import that ends after the scanner was closed has saved its profile; nothing opens over what the user went to.
    @Test
    fun aClosedScannerOpensNothing() {
        val scanner = Robolectric.buildActivity(ScannerActivity::class.java).setup()
        scanner.get().importedTailcat.set(true)
        scanner.pause().stop()
        drainStarts(scanner.get())
        scanner.get().finishImport()
        assertNull(shadowOf(scanner.get()).nextStartedActivity)
        scanner.destroy()
    }
}
