package xyz.nekobyte.nekobox.database

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.nekobyte.nekobox.database.preference.KeyValuePair
import xyz.nekobyte.nekobox.database.preference.OnPreferenceDataStoreChangeListener
import xyz.nekobyte.nekobox.database.preference.RoomPreferenceDataStore
import xyz.nekobyte.nekobox.ktx.Logs
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue

/**
 * Pure-JVM tests for [RoomPreferenceDataStore] in its cached (snapshot) mode — the bridge that
 * lets `PublicDatabase` drop `allowMainThreadQueries()`. Uses a fake in-memory [KeyValuePair.Dao]
 * and a direct (synchronous) executor so prime/refresh/write-through are deterministic without
 * Room or a real thread pool.
 */
class CachedPreferenceDataStoreTest {

    /** Minimal in-memory KeyValuePair.Dao. Models the SQLite row store the cache sits over. */
    private class FakeDao : KeyValuePair.Dao {
        val rows = LinkedHashMap<String, KeyValuePair>()

        override fun all(): List<KeyValuePair> = rows.values.map { it.deepCopy() }
        override fun get(key: String): KeyValuePair? = rows[key]?.deepCopy()
        override fun put(value: KeyValuePair): Long {
            rows[value.key] = value.deepCopy()
            return 1
        }
        override fun delete(key: String): Int = if (rows.remove(key) != null) 1 else 0
        override fun reset(): Int {
            val n = rows.size
            rows.clear()
            return n
        }
        override fun insert(list: List<KeyValuePair>) {
            list.forEach { rows[it.key] = it.deepCopy() }
        }
    }

    /** Runs submitted tasks immediately on the calling thread (deterministic, ordered). */
    private val directExecutor = Executor { it.run() }

    private fun newStore(dao: FakeDao) = RoomPreferenceDataStore(dao, cached = true, database = null, diskExecutor = directExecutor)

    @Test
    fun prime_seedsReadsFromDb() {
        val dao = FakeDao().apply {
            put(KeyValuePair("s").put("hello"))
            put(KeyValuePair("n").put(42L))
            put(KeyValuePair("b").put(true))
        }
        val store = newStore(dao)
        store.prime()

        assertEquals("hello", store.getString("s", null))
        assertEquals(42L, store.getLong("n", -1L))
        assertTrue(store.getBoolean("b", false))
        assertEquals("def", store.getString("missing", "def"))
    }

    @Test
    fun write_immediateReadAfterWrite_andPersisted() {
        val dao = FakeDao()
        val store = newStore(dao)
        store.prime()

        store.putString("k", "v1")
        // read-after-write served from the snapshot
        assertEquals("v1", store.getString("k", null))
        // and the DB write went through (direct executor => already committed)
        assertEquals("v1", dao.get("k")?.string)

        store.putLong("num", 7L)
        assertEquals(7L, store.getLong("num", -1L))
    }

    @Test
    fun remove_returnsDefault() {
        val dao = FakeDao().apply { put(KeyValuePair("k").put("v")) }
        val store = newStore(dao)
        store.prime()
        assertEquals("v", store.getString("k", null))

        store.remove("k")
        assertNull(store.getString("k", null))
        assertNull(dao.get("k"))
    }

    @Test
    fun listener_firesSynchronouslyOnWriteAndRemove() {
        val dao = FakeDao()
        val store = newStore(dao)
        store.prime()

        val fired = ArrayList<String>()
        store.registerChangeListener(object : OnPreferenceDataStoreChangeListener {
            override fun onPreferenceDataStoreChanged(store: RoomPreferenceDataStore, key: String) {
                fired += key
            }
        })

        store.putString("a", "1")
        store.remove("a")
        assertEquals(listOf("a", "a"), fired)
    }

    @Test
    fun refresh_swapsInExternalChanges() {
        val dao = FakeDao().apply { put(KeyValuePair("k").put("old")) }
        val store = newStore(dao)
        store.prime()
        assertEquals("old", store.getString("k", null))

        // simulate another process committing directly to the DB (bypassing the cache)
        dao.put(KeyValuePair("k").put("new"))
        dao.put(KeyValuePair("added").put("x"))
        // cache is stale until a refresh
        assertEquals("old", store.getString("k", null))

        store.refreshBlocking()
        assertEquals("new", store.getString("k", null))
        assertEquals("x", store.getString("added", null))
    }

    @Test
    fun stringSet_isDefensivelyCopied() {
        val dao = FakeDao()
        val store = newStore(dao)
        store.prime()

        val input = mutableSetOf("a", "b")
        store.putStringSet("set", input)
        // mutating the caller's set must not affect the stored value
        input.add("c")
        assertEquals(setOf("a", "b"), store.getStringSet("set", null))

        // mutating the returned set must not affect subsequent reads
        val out = store.getStringSet("set", null)!!.toMutableSet()
        out.clear()
        assertEquals(setOf("a", "b"), store.getStringSet("set", null))
    }

    @Test
    fun reset_clearsCacheAndDb() {
        val dao = FakeDao().apply { put(KeyValuePair("k").put("v")) }
        val store = newStore(dao)
        store.prime()
        assertEquals("v", store.getString("k", null))

        store.reset()
        assertNull(store.getString("k", null))
        // a subsequent refresh must not resurrect the cleared row
        store.refreshBlocking()
        assertNull(store.getString("k", null))
    }

    @Test
    fun durableStringSetMerge_commitsBeforeSnapshotVisibility() {
        val dao = FakeDao().apply {
            put(KeyValuePair("approvals").put(setOf("first")))
        }
        val store = newStore(dao)
        store.prime()

        val merged = runBlocking {
            store.addToStringSetDurable("approvals", setOf("second"))
        }

        assertEquals(setOf("first", "second"), merged)
        assertEquals(setOf("first", "second"), dao.get("approvals")?.stringSet)
        assertEquals(setOf("first", "second"), store.getStringSet("approvals", null))
    }

    @Test
    fun durableStringSetMerge_failureLeavesSnapshotAndDbUnchanged() {
        val old = KeyValuePair("approvals").put(setOf("first"))
        val failingDao = object : KeyValuePair.Dao {
            override fun all(): List<KeyValuePair> = listOf(old.deepCopy())
            override fun get(key: String): KeyValuePair? = old.takeIf { it.key == key }?.deepCopy()
            override fun put(value: KeyValuePair): Long = throw IllegalStateException("disk full")
            override fun delete(key: String): Int = 0
            override fun reset(): Int = 0
            override fun insert(list: List<KeyValuePair>) {}
        }
        val store = RoomPreferenceDataStore(
            failingDao,
            cached = true,
            database = null,
            diskExecutor = directExecutor,
        )
        store.prime()

        assertThrows(IllegalStateException::class.java) {
            runBlocking { store.addToStringSetDurable("approvals", setOf("second")) }
        }
        assertEquals(setOf("first"), failingDao["approvals"]?.stringSet)
        assertEquals(setOf("first"), store.getStringSet("approvals", null))
    }

    @Test
    fun durableStringSetMerge_concurrentCallsDoNotLoseUpdates() {
        val dao = FakeDao()
        val store = newStore(dao)
        store.prime()

        runBlocking {
            listOf(
                async { store.addToStringSetDurable("approvals", setOf("first")) },
                async { store.addToStringSetDurable("approvals", setOf("second")) },
            ).awaitAll()
        }

        assertEquals(setOf("first", "second"), dao.get("approvals")?.stringSet)
        assertEquals(setOf("first", "second"), store.getStringSet("approvals", null))
    }

    @Test
    fun durableReplacement_clearsOmittedRowsAndSwapsCommittedSnapshot() {
        val dao = FakeDao().apply {
            put(KeyValuePair("approval").put(setOf("local")))
            put(KeyValuePair("ordinary").put("old"))
        }
        val store = newStore(dao)
        store.prime()

        runBlocking {
            store.addToStringSetDurable("approval", setOf("new"))
            store.replaceAllDurable(listOf(KeyValuePair("ordinary").put("restored")))
        }

        assertNull(dao.get("approval"))
        assertNull(store.getStringSet("approval", null))
        assertEquals("restored", dao.get("ordinary")?.string)
        assertEquals("restored", store.getString("ordinary", null))
    }

    @Test
    fun malformedReplacementNeverChangesRowsOrSnapshot() {
        for (cached in listOf(false, true)) {
            val dao = FakeDao().apply { put(KeyValuePair("kept").put("original")) }
            val store = RoomPreferenceDataStore(dao, cached = cached, diskExecutor = directExecutor)
            store.prime()
            val malformed = KeyValuePair("broken").apply {
                valueType = KeyValuePair.TYPE_LONG
                value = byteArrayOf()
            }
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { store.replaceAllDurable(listOf(malformed)) }
            }
            assertEquals(listOf("kept"), dao.all().map { it.key })
            assertEquals("original", store.getString("kept"))
            store.refreshBlocking()
            assertEquals("original", store.getString("kept"))
        }
    }

    // Runs [block] without the log, which goes through the native core.
    private fun withoutLog(block: () -> Unit) {
        val sink = Logs.sink
        Logs.sink = {}
        try {
            block()
        } finally {
            Logs.sink = sink
        }
    }

    // Nothing waits for the refresh another process's write asks for: its error would end the process.
    @Test
    fun aFailedBackgroundRefresh_keepsTheSettings_andTheNextOneTriesAgain() = withoutLog {
        val rows = FakeDao().apply { put(KeyValuePair("k").put("old")) }
        var failing = false
        val dao = object : KeyValuePair.Dao by rows {
            override fun all() = if (failing) error("disk I/O error") else rows.all()
        }
        val store = RoomPreferenceDataStore(dao, cached = true, diskExecutor = directExecutor)
        store.prime()
        rows.put(KeyValuePair("k").put("new"))

        failing = true
        store.scheduleRefresh()
        assertEquals("old", store.getString("k", null))

        failing = false
        store.scheduleRefresh()
        assertEquals("new", store.getString("k", null))
    }

    @Test
    fun aFailedReset_isTheWaitersToHandle() = withoutLog {
        val dao = object : KeyValuePair.Dao by FakeDao() {
            override fun reset(): Int = error("disk full")
        }
        val store = RoomPreferenceDataStore(dao, cached = true, diskExecutor = directExecutor)
        store.prime()
        store.reset()
        assertThrows(IllegalStateException::class.java) { runBlocking { store.awaitWrites() } }
        // Told once: a later write is not blamed for it.
        runBlocking { store.awaitWrites() }
    }

    @Test
    fun awaitWrites_surfacesWriteThroughFailure() {
        // A DAO whose put() throws simulates a failed DB commit on the disk worker.
        val failingDao = object : KeyValuePair.Dao {
            override fun all(): List<KeyValuePair> = emptyList()
            override fun get(key: String): KeyValuePair? = null
            override fun put(value: KeyValuePair): Long = throw IllegalStateException("disk full")
            override fun delete(key: String): Int = 0
            override fun reset(): Int = 0
            override fun insert(list: List<KeyValuePair>) {}
        }
        val store =
            RoomPreferenceDataStore(failingDao, cached = true, database = null, diskExecutor = directExecutor)
        store.prime()

        store.putString("k", "v") // snapshot updated; persist() fails on the worker and records it
        assertEquals("v", store.getString("k", null)) // read-after-write still works from snapshot
        // awaitWrites() must surface the recorded write-through failure rather than report success.
        assertThrows(IllegalStateException::class.java) { runBlocking { store.awaitWrites() } }
    }

    @Test
    fun awaitWrites_failedWriteNotMaskedByLaterUnrelatedSuccess() {
        // DAO that fails to persist key "bad" but succeeds for every other key.
        val dao = object : KeyValuePair.Dao {
            val rows = LinkedHashMap<String, KeyValuePair>()
            override fun all(): List<KeyValuePair> = rows.values.map { it.deepCopy() }
            override fun get(key: String): KeyValuePair? = rows[key]?.deepCopy()
            override fun put(value: KeyValuePair): Long {
                if (value.key == "bad") throw IllegalStateException("disk full for bad")
                rows[value.key] = value.deepCopy()
                return 1
            }
            override fun delete(key: String): Int = if (rows.remove(key) != null) 1 else 0
            override fun reset(): Int {
                rows.clear()
                return 0
            }
            override fun insert(list: List<KeyValuePair>) {
                list.forEach { rows[it.key] = it.deepCopy() }
            }
        }
        val store =
            RoomPreferenceDataStore(dao, cached = true, database = null, diskExecutor = directExecutor)
        store.prime()

        store.putString("bad", "v") // fails to persist; pending overlay retained
        store.putString("good", "ok") // later UNRELATED successful write
        // The unrelated write succeeded and is durable in the fake DB...
        assertEquals("ok", dao.get("good")?.string)
        assertEquals("ok", store.getString("good", null))
        // ...but awaitWrites() must STILL fail: the "bad" write never reached disk (its pending
        // overlay entry remains), so a reload would re-read a stale DB. The leftover-pending check
        // is authoritative even though the later successful write cleared the best-effort cause
        // flag, so a generic durability failure is thrown rather than success being reported.
        assertThrows(Exception::class.java) { runBlocking { store.awaitWrites() } }
    }

    @Test
    fun putStrings_landTogetherAndAreReadFromOneSnapshotWithoutWaitingForAFailedWrite() {
        // DAO that fails to persist key "bad"; the disk work waits until released, as a slow disk does.
        val dao = FakeDao()
        val failing = object : KeyValuePair.Dao by dao {
            override fun put(value: KeyValuePair): Long = if (value.key == "bad") throw IllegalStateException("disk full for bad") else dao.put(value)
        }
        val queued = ArrayList<Runnable>()
        var hold = true
        val store = RoomPreferenceDataStore(failing, cached = true, database = null, diskExecutor = { if (hold) queued += it else it.run() })
        dao.put(KeyValuePair("server").put("https://old.example"))
        dao.put(KeyValuePair("password").put("old"))
        hold = false
        store.prime()
        hold = true
        val changed = ArrayList<String>()
        store.registerChangeListener(
            object : OnPreferenceDataStoreChangeListener {
                override fun onPreferenceDataStoreChanged(store: RoomPreferenceDataStore, key: String) {
                    changed += key
                }
            },
        )

        store.putStrings(mapOf("server" to "https://new.example", "password" to "new", "user" to null))
        // Readers see both new values at once, before the disk has them; the table gets them in one task.
        assertEquals(mapOf("server" to "https://new.example", "password" to "new", "user" to null), store.getStrings(listOf("server", "password", "user")))
        assertEquals("old", dao.get("password")?.string)
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals("https://new.example", dao.get("server")?.string)
        assertEquals("new", dao.get("password")?.string)
        assertEquals(listOf("server", "password", "user"), changed)

        // An unrelated write that failed keeps awaitWrites failing, but not a read of one snapshot.
        hold = false
        store.putString("bad", "v")
        assertThrows(Exception::class.java) { runBlocking { store.awaitWrites() } }
        assertEquals("new", store.getStrings(listOf("password"))["password"])
    }

    @Test
    fun putStringsIf_commitsBeforeItIsSeenAndWaitsForAReplacementScheduledFirst() = runBlocking {
        val dao = FakeDao().apply { put(KeyValuePair("server").put("A")) }
        val queued = LinkedBlockingQueue<Runnable>()
        var hold = false
        val store = RoomPreferenceDataStore(dao, cached = true, database = null, diskExecutor = { if (hold) queued.add(it) else it.run() })
        store.prime()

        // Unchanged: committed, then visible.
        assertTrue(store.putStringsIf(mapOf("server" to "A"), mapOf("server" to "A2", "password" to "a")))
        assertEquals("A2", dao.get("server")?.string)
        assertEquals(mapOf("server" to "A2", "password" to "a"), store.getStrings(listOf("server", "password")))

        // A durable replacement scheduled first decides: the conditional write sees B and saves nothing.
        hold = true
        val replace = async(Dispatchers.IO) { store.replaceAllDurable(listOf(KeyValuePair("server").put("B"))) }
        while (queued.isEmpty()) delay(10)
        val conditional = async(Dispatchers.IO) { store.putStringsIf(mapOf("server" to "A2"), mapOf("server" to "A3")) }
        while (queued.size < 2) delay(10)
        hold = false
        while (queued.isNotEmpty()) queued.poll()!!.run()
        replace.await()
        assertFalse(conditional.await())
        assertEquals("B", dao.get("server")?.string)
        assertEquals("B", store.getString("server", null))
    }

    @Test
    fun putStringsIf_aFailedCommitIsRethrownAndChangesNothing() {
        val dao = FakeDao().apply { put(KeyValuePair("server").put("A")) }
        val failing = object : KeyValuePair.Dao by dao {
            override fun put(value: KeyValuePair): Long = throw IllegalStateException("disk full")
        }
        val store = RoomPreferenceDataStore(failing, cached = true, database = null, diskExecutor = directExecutor)
        store.prime()
        assertThrows(IllegalStateException::class.java) { runBlocking { store.putStringsIf(mapOf("server" to "A"), mapOf("server" to "A2")) } }
        assertEquals("A", store.getString("server", null))
    }

    /** A change reads the stored row, not the snapshot: a restore committed before the snapshot reloads is what it edits. */
    @Test
    fun updateStringDurable_editsTheStoredRowEvenBeforeTheSnapshotReloads() = runBlocking {
        val dao = FakeDao().apply { put(KeyValuePair("rules").put("old")) }
        val store = RoomPreferenceDataStore(dao, cached = true, database = null, diskExecutor = directExecutor)
        store.prime()
        // Committed by a restore; the snapshot still holds the value before it.
        dao.put(KeyValuePair("rules").put("restored"))
        assertEquals("old", store.getString("rules", null))
        assertTrue(store.updateStringDurable("rules") { "$it+new" })
        assertEquals("restored+new", dao.get("rules")?.string)
        assertEquals("restored+new", store.getString("rules", null))
        // Null from the change writes nothing.
        assertFalse(store.updateStringDurable("rules") { null })
        assertEquals("restored+new", dao.get("rules")?.string)
    }

    /** A screen showing a setting sees each change of it, whoever made it: this process, another one, a restore, a reset. */
    @Test
    fun flow_followsItsKeyAndEveryRefreshOrReplacement() = runBlocking {
        val dao = FakeDao().apply { put(KeyValuePair("k").put("old")) }
        val store = newStore(dao)
        store.prime()
        val seen = Channel<String?>(Channel.UNLIMITED)
        val watching = launch(Dispatchers.Unconfined) { store.flow("k") { store.getString("k", null) }.collect { seen.send(it) } }
        assertEquals("old", seen.receive())
        store.putString("k", "here")
        assertEquals("here", seen.receive())
        // Another process wrote the row: no key listener hears it, the refresh brings it.
        dao.put(KeyValuePair("k").put("there"))
        withContext(Dispatchers.IO) { store.refreshBlocking() }
        assertEquals("there", seen.receive())
        store.replaceAllDurable(listOf(KeyValuePair("k").put("restored")))
        assertEquals("restored", seen.receive())
        store.reset()
        assertNull(seen.receive())
        // Neither another key nor the same value repeats it.
        store.putString("other", "x")
        withContext(Dispatchers.IO) { store.refreshBlocking() }
        assertTrue(seen.tryReceive().isFailure)
        watching.cancel()
    }

    @Test
    fun uncachedMode_passesThroughToDao() {
        val dao = FakeDao()
        val store = RoomPreferenceDataStore(dao) // cached = false
        store.putString("k", "v")
        assertEquals("v", dao.get("k")?.string)
        assertEquals("v", store.getString("k", null))
        // absent key returns the caller-provided default (use a non-falsy default so the
        // assertion fails if the store ignored it)
        assertTrue(store.getBoolean("absent", true))
        assertFalse(store.getBoolean("absent", false))
    }
}

// Deep copy so the cache can never alias a mutable row/ByteArray held by the fake store.
private fun KeyValuePair.deepCopy(): KeyValuePair = KeyValuePair(key).also {
    it.valueType = valueType
    it.value = value.copyOf()
}
