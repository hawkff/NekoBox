package xyz.nekobyte.nekobox.ui

import android.app.Application
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProfileCheckButtonTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun disconnectedChainOpensChecksFromTheOneColumnCard() {
        val checks = listOf(RowAction.SpeedTest to "Speed test", RowAction.CheckServices to "Check services")
        val menu = RowMenu(emptyList(), emptySet(), listOf(null to checks))
        var event: ProfileEvent? = null
        compose.setContent {
            ShareButton(7L, canShare = false, menuOf = { menu }) { event = it }
        }

        compose.onNodeWithTag(PROFILE_MORE).performClick()
        compose.onNodeWithText("Speed test").assertExists()
        compose.onNodeWithText("Check services").performClick()
        compose.runOnIdle { assertEquals(ProfileEvent.Action(7L, RowAction.CheckServices), event) }
    }
}
