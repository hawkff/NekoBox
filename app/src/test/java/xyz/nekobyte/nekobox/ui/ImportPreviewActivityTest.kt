package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.group.ImportPreview
import xyz.nekobyte.nekobox.ktx.Logs
import java.io.File

/**
 * The import preview: what it ticks, what Import and closing store, and its return after process death with what was
 * ticked, the profiles' secrets kept out of the saved state and the intent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ImportPreviewActivityTest {
    private val app = RuntimeEnvironment.getApplication()

    // Where PendingImports keeps them: the app's context, which ConfigBuilderTestEnv installs.
    private val pending get() = File(xyz.nekobyte.nekobox.ktx.app.noBackupFilesDir, "import-pending")
    private var groupId = 0L
    private lateinit var originalLogSink: (String) -> Unit

    @Before
    fun setUp() {
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(app).declareComponentUnbindable(ComponentName(app, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        pending.deleteRecursively()
        // The core, which logs on the device, is not in a JVM test.
        originalLogSink = Logs.sink
        Logs.sink = {}
    }

    @After
    fun tearDown() {
        Logs.sink = originalLogSink
    }

    private fun socks(name: String, host: String) = SOCKSBean().apply {
        this.name = name
        serverAddress = host
        serverPort = 1080
        username = "reader"
        password = SECRET
        initializeDefaultValues()
    }

    private fun basicGroup() {
        groupId = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup()) }
        DataStore.selectedGroup = groupId
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = groupId, userOrder = 1L).putBean(socks("stored", "192.0.2.1"))) }
    }

    private fun names(group: Long) = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getByGroup(group).map { it.displayName() } }

    // The stored one again, a new one, a repeat of it, another new one; a summary that only the pending file may hold.
    private fun preview() = ConfigBuilderTestEnv.io {
        ImportPreviewActivity.intent(app, listOf(socks("stored again", "192.0.2.1"), socks("b", "192.0.2.2"), socks("b again", "192.0.2.2"), socks("c", "192.0.2.3")), SUMMARY)
    }

    private fun open(intent: Intent, saved: Bundle? = null): ActivityController<ImportPreviewActivity> = Robolectric.buildActivity(ImportPreviewActivity::class.java, intent).run { if (saved == null) setup() else setup(saved) }.also { opened ->
        await("the rows") { opened.get().model.rows != null }
    }

    @Test
    fun aPreviewBackAfterProcessDeathKeepsItsTicksAndImportsThemOnce() {
        basicGroup()
        val intent = preview()
        val first = open(intent)
        val model = first.get().model
        assertEquals(SUMMARY, model.summary)
        assertEquals(listOf(ImportPreview.Duplicate.IN_GROUP, null, ImportPreview.Duplicate.IN_IMPORT, null), model.rows!!.map { it.duplicate })
        assertArrayEquals(booleanArrayOf(false, true, false, true), model.ticked)
        // A duplicate ticked again, a new one unticked.
        model.toggle(0)
        model.toggle(3)

        // Process death: the state goes through a parcel, the screen and its model end without finishing.
        val saved = Bundle().also { first.saveInstanceState(it) }
        val parceled = parcel(saved)
        first.pause().stop().destroy()
        assertFalse(first.get().isFinishing)
        assertEquals(1, pending.listFiles()!!.size)
        for (bytes in listOf(parceled, parcel(intent.extras!!))) {
            for (hidden in listOf(SECRET, SUMMARY)) assertFalse(String(bytes, Charsets.UTF_16LE).contains(hidden) || String(bytes, Charsets.UTF_8).contains(hidden))
        }

        val second = open(intent, unparcel(parceled))
        assertEquals(SUMMARY, second.get().model.summary)
        assertArrayEquals(booleanArrayOf(true, true, false, false), second.get().model.ticked)
        second.get().model.store()
        await("the answer") { second.get().isFinishing }
        val result = ImportPreviewActivity.Review().parseResult(shadowOf(second.get()).resultCode, shadowOf(second.get()).resultIntent)!!
        assertEquals(groupId, result.groupId)
        assertEquals(2, result.count)
        assertFalse(result.tailcat)
        assertEquals(listOf("stored", "stored again", "b"), names(groupId))
        second.pause().stop().destroy()
        assertTrue(pending.listFiles().isNullOrEmpty())
    }

    // Closing stores nothing and removes the waiting profiles. With no group to take them, none is made until Import.
    @Test
    fun closingStoresNothingAndAGroupIsMadeOnlyOnImport() {
        val closed = open(preview())
        closed.get().finish()
        closed.pause().stop().destroy()
        assertEquals(Activity.RESULT_CANCELED, shadowOf(closed.get()).resultCode)
        assertNull(ImportPreviewActivity.Review().parseResult(shadowOf(closed.get()).resultCode, shadowOf(closed.get()).resultIntent))
        assertTrue(pending.listFiles().isNullOrEmpty())
        assertTrue(ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.allGroups() }.isEmpty())

        val imported = open(preview())
        imported.get().model.store()
        await("the answer") { imported.get().isFinishing }
        val made = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.allGroups() }.single()
        assertEquals(listOf("stored again", "b", "c"), names(made.id))
        imported.pause().stop().destroy()
    }

    // Stored is stored: a screen that fails to hear of the new profiles neither fails the import nor lets it run again.
    @Test
    fun aListenerFailingAfterTheStoreLeavesOneImport() {
        basicGroup()
        val failing = object : GroupManager.Listener {
            override suspend fun groupAdd(group: ProxyGroup) = Unit
            override suspend fun groupUpdated(group: ProxyGroup) = Unit
            override suspend fun groupRemoved(groupId: Long) = Unit
            override suspend fun groupUpdated(groupId: Long) = throw IllegalStateException("listener failed")
        }
        GroupManager.addListener(failing)
        try {
            val opened = open(preview())
            opened.get().model.store()
            await("the answer") { opened.get().isFinishing }
            assertEquals(2, ImportPreviewActivity.Review().parseResult(shadowOf(opened.get()).resultCode, shadowOf(opened.get()).resultIntent)!!.count)
            assertEquals(listOf("stored", "b", "c"), names(groupId))
            opened.pause().stop().destroy()
        } finally {
            GroupManager.removeListener(failing)
        }
    }

    // A preview that opens touches its file, so the sweep when the next import starts keeps it; an untouched week-old file
    // goes.
    @Test
    fun theSweepKeepsAnOpenedPreviewsFile() {
        basicGroup()
        val weekAgo = System.currentTimeMillis() - 8 * 24 * 60 * 60 * 1000L
        preview()
        val abandonedFile = pending.listFiles()!!.single()
        abandonedFile.setLastModified(weekAgo)
        val intent = preview()
        assertFalse(abandonedFile.exists())
        val kept = pending.listFiles()!!.single()
        kept.setLastModified(weekAgo)
        val opened = open(intent)
        preview()
        assertTrue(kept.exists())
        assertEquals(2, pending.listFiles()!!.size)
        assertEquals(4, opened.get().model.rows!!.size)
        opened.pause().stop().destroy()
    }

    // A file that is gone (imported already, or swept) closes the screen.
    @Test
    fun aPreviewWhoseProfilesAreGoneCloses() {
        basicGroup()
        val intent = preview()
        pending.deleteRecursively()
        val opened = Robolectric.buildActivity(ImportPreviewActivity::class.java, intent).setup()
        await("the close") { opened.get().isFinishing }
        assertEquals(listOf("stored"), names(groupId))
        opened.pause().stop().destroy()
    }

    private fun parcel(bundle: Bundle): ByteArray = Parcel.obtain().run {
        writeBundle(bundle)
        marshall().also { recycle() }
    }

    private fun unparcel(bytes: ByteArray): Bundle = Parcel.obtain().run {
        unmarshall(bytes, 0, bytes.size)
        setDataPosition(0)
        readBundle(ImportPreviewActivity::class.java.classLoader)!!.also { recycle() }
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(10)
        }
    }

    private companion object {
        const val SECRET = "import-preview-secret-0123456789"
        const val SUMMARY = "import-preview-summary-9876543210"
    }
}
