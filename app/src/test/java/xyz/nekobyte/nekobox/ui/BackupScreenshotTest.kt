package xyz.nekobyte.nekobox.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import org.junit.Test
import xyz.nekobyte.nekobox.utils.Theme

/** The Backup screen with automatic backups on after a failure and a copy made before a restore; and with them off. */
class BackupScreenshotTest : PaletteScreenshots("backup", "Backup") {
    @Composable
    override fun Content(padding: PaddingValues) = Screen(padding, AUTO_BACKUP)

    @Composable
    private fun Screen(padding: PaddingValues, autoBackup: AutoBackupStatus?) = BackupScreen(padding, BackupSections(profiles = true, rules = true, settings = true), {}, COPIES, autoBackup) {}

    @Test
    fun automaticBackupsOff() = shoot("auto-off", Theme.DARK_HIGH_CONTRAST) { Screen(it, null) }

    private companion object {
        val COPIES = listOf(RestoreCopy("copy", 1_764_000_000_000L))
        val AUTO_BACKUP = AutoBackupStatus(
            "content://com.android.externalstorage.documents/tree/primary%3ABackups",
            5,
            lastSuccess = 1_764_000_000_000L,
            failure = "Choose the backup folder again: the app can no longer write to it.",
            failureTime = System.currentTimeMillis() - 5 * 60_000L,
        )
    }
}
