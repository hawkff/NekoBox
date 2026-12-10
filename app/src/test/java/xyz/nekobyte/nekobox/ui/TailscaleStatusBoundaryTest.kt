package xyz.nekobyte.nekobox.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TailscaleStatusBoundaryTest {
    private fun source(name: String): String = sequenceOf(
        File("src/main/java/xyz/nekobyte/nekobox/ui/$name.kt"),
        File("app/src/main/java/xyz/nekobyte/nekobox/ui/$name.kt"),
    ).first { it.isFile }.readText()

    @Test fun statusPathHasNoVpnEditorOrLoggingSideEffects() {
        val sources = listOf("TailscaleStatusActivity", "TailscaleStatusViewModel", "TailscaleStatusSession", "TailscaleStatusClient")
            .joinToString("\n") { source(it) }
        for (forbidden in listOf(
            "startService(",
            "stopService(",
            "reloadService(",
            "saveAndExit(",
            "DataStore.editingId",
            "VpnRequestActivity",
            "Logs.",
            "SavedStateHandle",
        )) {
            assertFalse(forbidden, sources.contains(forbidden))
        }
        assertTrue(source("TailscaleStatusActivity").contains("ThemedActivity(R.layout.layout_tailscale_status)"))
        assertFalse(source("TailscaleStatusActivity").contains("ProfileSettingsActivity"))
    }

    @Test fun editorHttpConfirmationAddsWarningWithoutDisplayingFullLink() {
        val editor = source("profile/TailscaleSettingsActivity").substringAfter("private suspend fun askToOpenLogin")
        val message = editor.substringAfter(".setMessage(").substringBefore(".setPositiveButton(")
        assertTrue(message.contains("tailscale_status_login_origin, link.origin"))
        assertTrue(message.contains("tailscale_status_login_warning"))
        assertTrue(message.contains("if (link.isHttp)"))
        assertTrue(message.contains("tailscale_login_http_warning"))
        assertFalse(message.contains("link.url"))
    }

    @Test fun editorSavesUseExplicitMergeAndDoNotWriteCachedWholeRows() {
        val editor = source("profile/TailscaleSettingsActivity")
        assertTrue(editor.contains("ProfileManager.saveTailscaleNode("))
        assertFalse(editor.contains("ProfileManager.updateProfile("))
        // The stored exit node is taken while the form leaves it alone; only an edited one is saved as edited.
        assertTrue(editor.contains("refresh(EXIT_NODE, refreshed.exit)"))
        assertTrue(editor.contains("val exitEdited = values[EXIT_NODE] != original[EXIT_NODE]"))
        assertTrue(editor.contains("override suspend fun updateStored("))
        assertTrue(editor.contains("NekoBox.stopService()"))
    }
}
