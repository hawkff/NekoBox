package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.os.Bundle
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.fragment.app.FragmentActivity
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.utils.Theme
import xyz.nekobyte.nekobox.widget.glass.Glass

/**
 * The Settings hub and its Appearance page in the four palettes screenshots compare (Dark High Contrast, AMOLED, Dynamic
 * by day, Nord with Material You), at font scale 1.0 and 1.3, glass off. `recordRoborazziOssDebug` writes them to
 * src/test/screenshots, which `verifyRoborazziOssDebug` compares against; a plain test run only renders them.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp-night-xxhdpi")
class SettingsScreenshotTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()
    private var theme = Theme.DARK_HIGH_CONTRAST

    // The activity's window takes the palette from its start, as Theme.apply gives it to every screen.
    private val themed = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
            Theme.apply(activity, theme)
            Glass.enabled = false
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    @Before
    fun setup() {
        // The activity's idle wait would deliver Room's invalidation service to a null binder.
        shadowOf(app).declareComponentUnbindable(ComponentName(app, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        DataStore.serviceState = BaseService.State.Stopped
        DataStore.liquidGlass = false
        DataStore.materialYou = false
        app.registerActivityLifecycleCallbacks(themed)
    }

    @After
    fun tearDown() = app.unregisterActivityLifecycleCallbacks(themed)

    private fun shoot(name: String, theme: Int) {
        this.theme = theme
        DataStore.appTheme = theme
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.supportFragmentManager.beginTransaction().add(android.R.id.content, SettingsFragment()).commitNow()
            compose.waitForIdle()
            activity.window.decorView.captureRoboImage("src/test/screenshots/settings-$name.png")
            compose.onNode(hasText(app.getString(R.string.settings_appearance)) and hasClickAction()).performClick()
            // The app icon is read and drawn off the main thread, outside Compose's idle check.
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(LAUNCHER_ICON_IN_USE), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            activity.window.decorView.captureRoboImage("src/test/screenshots/settings-appearance-$name.png")
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun darkHighContrast() = shoot("dark-high-contrast", Theme.DARK_HIGH_CONTRAST)

    @Test
    @Config(fontScale = 1.3f)
    fun darkHighContrastLargeText() = shoot("dark-high-contrast-font1.3", Theme.DARK_HIGH_CONTRAST)

    @Test
    fun amoled() = shoot("amoled", Theme.AMOLED)

    @Test
    @Config(fontScale = 1.3f)
    fun amoledLargeText() = shoot("amoled-font1.3", Theme.AMOLED)

    @Test
    @Config(qualifiers = "w411dp-h891dp-notnight-xxhdpi")
    fun dynamicByDay() = shoot("dynamic-day", Theme.DYNAMIC)

    @Test
    @Config(qualifiers = "w411dp-h891dp-notnight-xxhdpi", fontScale = 1.3f)
    fun dynamicByDayLargeText() = shoot("dynamic-day-font1.3", Theme.DYNAMIC)

    @Test
    fun nordWithMaterialYou() {
        DataStore.materialYou = true
        shoot("nord-material-you", Theme.NORD)
    }

    @Test
    @Config(fontScale = 1.3f)
    fun nordWithMaterialYouLargeText() {
        DataStore.materialYou = true
        shoot("nord-material-you-font1.3", Theme.NORD)
    }
}
