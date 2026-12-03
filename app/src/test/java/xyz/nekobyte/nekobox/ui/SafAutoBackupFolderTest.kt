package xyz.nekobyte.nekobox.ui

import android.app.Application
import android.database.MatrixCursor
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.core.net.toUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SafAutoBackupFolderTest {
    private val tree = "content://com.android.externalstorage.documents/tree/primary%3ABackups".toUri()

    private fun listing(loading: Boolean) = MatrixCursor(SafAutoBackupFolder.LISTING_COLUMNS).apply {
        addRow(arrayOf("primary:Backups/a.json", "a.json", "application/json"))
        addRow(arrayOf("primary:Backups/sub", "sub", DocumentsContract.Document.MIME_TYPE_DIR))
        addRow(arrayOf("primary:Backups/twice.json", "twice.json", "application/json"))
        addRow(arrayOf("primary:Backups/twice (copy).json", "twice.json", "application/json"))
        if (loading) extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
    }

    @Test
    fun aCompleteListingGivesItsFilesByName() {
        val files = SafAutoBackupFolder.folderFiles(listing(loading = false), tree)
        assertEquals(setOf("a.json"), files.keys)
        assertEquals(DocumentsContract.buildDocumentUriUsingTree(tree, "primary:Backups/a.json").toString(), files["a.json"])
    }

    @Test
    fun aListingStillLoadingIsRefused() {
        assertThrows(IOException::class.java) { SafAutoBackupFolder.folderFiles(listing(loading = true), tree) }
    }
}
