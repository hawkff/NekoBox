package xyz.nekobyte.nekobox.ui

import android.animation.ValueAnimator
import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.utils.Theme

/**
 * About in the four palettes screenshots compare (Dark High Contrast, AMOLED, Dynamic by day, Nord with Material You), at
 * font scale 1.0 and 1.3, glass off. `recordRoborazziOssDebug` writes them to src/test/screenshots, which
 * `verifyRoborazziOssDebug` compares against; a plain test run only renders them.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp-night-xxhdpi")
class AboutScreenshotTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val originalVersion = NekoBox.appVersionNameForDisplay

    @Before
    fun setup() {
        val app = RuntimeEnvironment.getApplication()
        // The activity's idle wait would deliver Room's invalidation service to a null binder.
        shadowOf(app).declareComponentUnbindable(ComponentName(app, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        // The edition is fixture data, just like the core version below.
        NekoBox.appVersionNameForDisplay = "2.1.2 DEBUG"
        DataStore.liquidGlass = false
        DataStore.materialYou = false
        // The cat's steam would keep the test clock running; with animations off it sits still, as on such a phone.
        animatorScale(0f)
    }

    @After
    fun tearDown() {
        NekoBox.appVersionNameForDisplay = originalVersion
        animatorScale(1f)
    }

    // ValueAnimator.setDurationScale is hidden; Robolectric runs the real class.
    private fun animatorScale(scale: Float) {
        ReflectionHelpers.callStaticMethod<Unit>(ValueAnimator::class.java, "setDurationScale", ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, scale))
    }

    private fun shoot(name: String, theme: Int) {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                Theme.apply(activity, theme)
                activity.setContent {
                    NekoTheme {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                            NekoScaffold("About", {}, 0.dp) {
                                AboutScreen(it, "sing-box 1.14.7 ·\u00A0go1.27.4", emptyList(), backgroundAllowed = false, {}, checkingUpdates = false, {}, {})
                            }
                        }
                    }
                }
            }
            compose.onRoot().captureRoboImage("src/test/screenshots/about-$name.png")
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
