package xyz.nekobyte.nekobox.ui

import android.app.Application
import android.content.Intent
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.SelectionPolicy
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.support.await

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GroupSelectionPolicyTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun backupAndBalancingSurviveRecreationAndOnlySaveMarksApply() {
        ConfigBuilderTestEnv.reset()
        val primary = ProxyGroup(id = 1, name = "Home", isSelector = true, autoSelect = true)
        DataStore.currentProfile = ConfigBuilderTestEnv.io {
            ProfileDatabase.groupDao.insert(listOf(primary, ProxyGroup(id = 2, name = "Travel")))
            ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = primary.id).putBean(SOCKSBean().apply { initializeDefaultValues() }))
        }
        DataStore.serviceState = BaseService.State.Connected
        ServiceReload.reset()
        val intent = Intent(RuntimeEnvironment.getApplication(), GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, primary.id)
        val editor = Robolectric.buildActivity(GroupSettingsActivity::class.java, intent).setup()
        try {
            val add = hasText(app.getString(R.string.selection_add_group)) and hasClickAction()
            compose.waitUntil(10_000) { compose.onAllNodes(add).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(add).performScrollTo().performClick()
            compose.onNode(hasText("Travel") and hasClickAction()).performClick()
            compose.onNode(hasText(app.getString(R.string.selection_balance)) and hasClickAction()).performScrollTo().performClick()
            editor.recreate()
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("1. Travel")).fetchSemanticsNodes().isNotEmpty() }
            assertNull(ConfigBuilderTestEnv.io { SelectionPolicy.load(ProfileDatabase.groupDao.getById(primary.id)!!) })
            assertFalse(ServiceReload.pending.value)
            compose.onNode(hasContentDescription(app.getString(R.string.apply)) and hasClickAction()).performClick()
            await("the save") { editor.get().isFinishing }
            assertEquals(SelectionPolicy(listOf(2L), balance = true), ConfigBuilderTestEnv.io { SelectionPolicy.load(ProfileDatabase.groupDao.getById(primary.id)!!) })
            assertTrue(ServiceReload.pending.value)
        } finally {
            editor.pause().stop().destroy()
            DataStore.serviceState = BaseService.State.Idle
            ServiceReload.reset()
        }
    }
}
