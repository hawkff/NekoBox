package xyz.nekobyte.nekobox.ui

import android.app.Application
import android.content.ComponentName
import android.os.Looper
import org.junit.Assert.assertEquals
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
import java.io.File
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AssetsActivityTest {

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(application).declareComponentUnbindable(ComponentName(application, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
    }

    @Test
    fun reloadFromAWorkerChangesTheListOnTheMainThread() {
        val controller = Robolectric.buildActivity(AssetsActivity::class.java).setup()

        // The folder is read on a worker: the main thread takes its answer when it comes.
        fun idleUntil(done: () -> Boolean) {
            val until = System.currentTimeMillis() + 5_000
            while (!done() && System.currentTimeMillis() < until) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
        }
        try {
            val activity = controller.get()
            idleUntil { activity.assets.isNotEmpty() }
            val shown = activity.assets
            File(activity.getExternalFilesDir(null) ?: activity.filesDir, "custom.db").writeText("")

            thread { activity.reloadAssets() }.join()
            assertEquals(shown, activity.assets)

            idleUntil { activity.assets.any { it.file.name == "custom.db" } }
            assertTrue(activity.assets.any { it.file.name == "custom.db" })
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
