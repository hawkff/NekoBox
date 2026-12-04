package xyz.nekobyte.nekobox.ui

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.preference.InMemoryKeyValuePairDao
import xyz.nekobyte.nekobox.database.preference.RoomPreferenceDataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import java.util.concurrent.LinkedBlockingQueue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WebDAVSettingsDraftTest {
    private val serverA = mapOf(Key.WEBDAV_SERVER to "https://a.example/dav", Key.WEBDAV_USERNAME to "a-user", Key.WEBDAV_PASSWORD to "a-password", Key.WEBDAV_PATH to "A")
    private val serverB = mapOf(Key.WEBDAV_SERVER to "https://b.example/dav", Key.WEBDAV_USERNAME to "b-user", Key.WEBDAV_PASSWORD to "b-password", Key.WEBDAV_PATH to "B")

    private fun save(draft: WebDAVSettingsDraft) = runBlocking { withContext(Dispatchers.IO) { draft.save() } }

    private fun stored() = DataStore.configurationStore.getStrings(WebDAVEndpoint.KEYS)

    @Before
    fun setup() {
        ConfigBuilderTestEnv.reset()
        DataStore.configurationStore.putStrings(serverA)
    }

    @Test
    fun anEditOfServerAIsNotSavedOverServerBSetMeanwhile() {
        val draft = WebDAVSettingsDraft()
        draft.putString(Key.WEBDAV_PASSWORD, "edited-for-a")
        // The local API switches the whole endpoint while the screen is open.
        DataStore.configurationStore.putStrings(serverB)
        assertNull(save(draft))
        assertEquals(serverB, stored())
    }

    @Test
    fun aCurrentEditIsSavedAsTheCompleteEndpointThatIsTested() {
        val draft = WebDAVSettingsDraft()
        assertEquals("a-user", draft.getString(Key.WEBDAV_USERNAME, null))
        draft.putString(Key.WEBDAV_PASSWORD, "edited-for-a")
        val saved = save(draft)!!
        assertEquals(serverA + (Key.WEBDAV_PASSWORD to "edited-for-a"), saved)
        assertEquals(saved, stored())
        val endpoint = WebDAVEndpoint.of(saved)
        assertEquals("https://a.example/dav/A/", endpoint.folder.toString())
        assertEquals(Credentials.basic("a-user", "edited-for-a"), endpoint.authorization)
        // Later edits compare with what was saved.
        draft.putString(Key.WEBDAV_PATH, "A2")
        assertEquals("A2", save(draft)!![Key.WEBDAV_PATH])
    }

    @Test
    fun anEditTypedWhileASaveWritesStaysPendingForTheNextSave() = runBlocking {
        val queued = LinkedBlockingQueue<Runnable>()
        var hold = false
        val store = RoomPreferenceDataStore(InMemoryKeyValuePairDao(), cached = true, diskExecutor = { if (hold) queued.add(it) else it.run() })
        store.prime()
        store.putStrings(serverA)
        val draft = WebDAVSettingsDraft(store)
        draft.putString(Key.WEBDAV_PASSWORD, "first-edit")

        hold = true
        val saving = async(Dispatchers.IO) { draft.save() }
        while (queued.isEmpty()) delay(10)
        // Typed while the save writes: a new field, and the field being saved again.
        draft.putString(Key.WEBDAV_USERNAME, "typed-meanwhile")
        draft.putString(Key.WEBDAV_PASSWORD, "second-edit")
        hold = false
        while (queued.isNotEmpty()) queued.poll()!!.run()
        assertEquals("first-edit", saving.await()!![Key.WEBDAV_PASSWORD])

        assertTrue(draft.hasEdits)
        assertEquals("typed-meanwhile", draft.getString(Key.WEBDAV_USERNAME, null))
        assertEquals("second-edit", draft.getString(Key.WEBDAV_PASSWORD, null))
        val next = withContext(Dispatchers.IO) { draft.save() }!!
        assertEquals("typed-meanwhile", next[Key.WEBDAV_USERNAME])
        assertEquals("second-edit", next[Key.WEBDAV_PASSWORD])
        assertEquals(next, store.getStrings(WebDAVEndpoint.KEYS))
        assertFalse(draft.hasEdits)
    }
}
