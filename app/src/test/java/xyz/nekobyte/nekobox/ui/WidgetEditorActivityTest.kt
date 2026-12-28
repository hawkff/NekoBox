package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.app.Application
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.view.View
import android.widget.TextView
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.support.await

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp")
class WidgetEditorActivityTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()
    private val host get() = shadowOf(AppWidgetManager.getInstance(app))
    private val ask = ConnectWidgets.askService
    private val logSink = Logs.sink
    private lateinit var controller: ActivityController<WidgetEditorActivity>
    private val editor get() = controller.get()
    private val hex get() = compose.onNode(hasSetTextAction())
    private val save get() = compose.onNodeWithText(app.getString(R.string.widget_editor_save))

    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
        Logs.sink = {}
        ConnectWidgets.askService = { null }
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized && !editor.isDestroyed) controller.pause().stop().destroy()
        ConnectWidgets.askService = ask
        Logs.sink = logSink
    }

    private fun place(): Int = host.createWidget(ConnectWidget::class.java, R.layout.widget_connect).also {
        runBlocking { withTimeout(10_000) { ConnectWidgets.lastRender?.join() } }
    }

    private fun open(id: Int) {
        val intent = widgetEditorIntent(app, id).putExtra("untrusted", true)
        controller = Robolectric.buildActivity(WidgetEditorActivity::class.java, intent).setup()
    }

    @Test
    fun invalidAndForeignIdsAreCanceledWithoutOpeningTheEditor() {
        val other = host.createWidget(AppWidgetProvider::class.java, R.layout.widget_preview)
        for (id in listOf(other, -1, AppWidgetManager.INVALID_APPWIDGET_ID)) {
            val rejected = Robolectric.buildActivity(WidgetEditorActivity::class.java, widgetEditorIntent(app, id)).create()
            try {
                assertTrue(rejected.get().isFinishing)
                assertEquals(Activity.RESULT_CANCELED, shadowOf(rejected.get()).resultCode)
            } finally {
                rejected.destroy()
            }
        }
    }

    @Test
    fun previewTogglesUseSampleViewsAndCancelLeavesTheWidgetAlone() {
        val id = place()
        val before = WidgetStyles.stored
        val rendered = ConnectWidgets.lastRender
        open(id)
        fun profile() = editor.findViewById<TextView>(R.id.widget_profile)
        compose.waitUntil(10_000) { !profile()?.text.isNullOrEmpty() }
        assertFalse(requireNotNull(editor.findViewById<View>(R.id.widget_orb)).hasOnClickListeners())
        compose.onNodeWithText(app.getString(R.string.profile_name)).performScrollTo().performClick()
        compose.waitUntil(10_000) { profile()?.visibility == View.GONE }
        assertTrue(requireNotNull(profile()).text.isEmpty())
        compose.onNodeWithText(app.getString(R.string.widget_editor_button_only)).performScrollTo().performClick()
        compose.waitUntil(10_000) { profile() == null && editor.findViewById<View>(R.id.widget_orb) != null }
        compose.onNodeWithContentDescription(app.getString(R.string.widget_editor_reset)).performClick()
        compose.waitUntil(10_000) { profile()?.visibility == View.VISIBLE }
        compose.onNodeWithContentDescription(app.getString(android.R.string.cancel)).performClick()
        assertEquals(Activity.RESULT_CANCELED, shadowOf(editor).resultCode)
        assertEquals(before, WidgetStyles.stored)
        assertEquals(rendered, ConnectWidgets.lastRender)
    }

    @Test
    fun aFailedInitialDrawingKeepsTheEditorOpenForRetry() {
        val id = place()
        open(id)
        val ids = ConnectWidgets.widgetIds
        try {
            ConnectWidgets.widgetIds = { error("host unavailable") }
            save.performClick()
            val model = ViewModelProvider(editor)[WidgetEditorModel::class.java]
            await("redraw failure") {
                compose.waitForIdle()
                model.state == WidgetSaveState.RETRYING
            }
            assertFalse(editor.isFinishing)
            assertEquals(Activity.RESULT_CANCELED, shadowOf(editor).resultCode)
        } finally {
            ConnectWidgets.widgetIds = ids
        }
        save.assertIsEnabled().performClick()
        await("initial drawing") {
            compose.waitForIdle()
            editor.isFinishing
        }
        assertEquals(Activity.RESULT_OK, shadowOf(editor).resultCode)
        assertTrue(host.getViewFor(id).findViewById<View>(R.id.widget_orb).hasOnClickListeners())
    }

    @Test
    fun incompleteHexSurvivesRotationAndOnlySaveCommitsToTheChosenId() {
        val first = place()
        val second = place()
        val original = WidgetStyles.read(first)
        open(second)
        hex.performScrollTo().performTextReplacement("#123")
        save.assertIsNotEnabled()
        controller.recreate()
        compose.onNode(hasSetTextAction() and hasText("#123")).assertExists()
        save.assertIsNotEnabled()
        hex.performScrollTo().performTextReplacement("1aB2c3")
        assertEquals(original, WidgetStyles.read(second))
        save.assertIsEnabled().performClick()
        await("widget save") {
            compose.waitForIdle()
            editor.isFinishing
        }
        assertEquals(Activity.RESULT_OK, shadowOf(editor).resultCode)
        val result = requireNotNull(shadowOf(editor).resultIntent)
        assertEquals(setOf(AppWidgetManager.EXTRA_APPWIDGET_ID), result.extras!!.keySet())
        assertEquals(second, result.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 0))
        assertEquals(original, WidgetStyles.read(first))
        assertEquals(original.copy(background = 0xff1ab2c3.toInt()), WidgetStyles.read(second))
    }
}
