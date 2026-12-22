package xyz.nekobyte.nekobox.bg.proto

import android.app.Application
import android.os.Binder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.aidl.INekoBoxServiceCallback
import xyz.nekobyte.nekobox.aidl.TrafficData
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.TAG_PROXY
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ktx.Logs
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The traffic totals of profiles as the service keeps them while it runs: what it stores, and what becomes of a clear
 * from a screen, which sets the rows to zero on its own, counts the clear in them and then tells the service.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TrafficLooperTest {
    private lateinit var service: BaseService.Interface
    private lateinit var data: BaseService.Data
    private lateinit var looper: TrafficLooper
    private lateinit var used: ProxyEntity
    private lateinit var idle: ProxyEntity
    private lateinit var lists: INekoBoxServiceCallback
    private var group = 0L

    // What the lists are sent.
    private val sent = CopyOnWriteArrayList<List<TrafficData>>()

    // The default sink writes through the native core, which JVM tests do not load.
    private val originalLogSink = Logs.sink

    @Before
    fun setUp() {
        Logs.sink = {}
        ConfigBuilderTestEnv.reset()
        lateinit var created: BaseService.Data
        service = Proxy.newProxyInstance(BaseService.Interface::class.java.classLoader, arrayOf(BaseService.Interface::class.java)) { _, method, _ ->
            if (method.name == "getData") created else error("Unexpected service operation: ${method.name}")
        } as BaseService.Interface
        created = BaseService.Data(service)
        data = created
        val binder = Binder()
        lists = Proxy.newProxyInstance(INekoBoxServiceCallback::class.java.classLoader, arrayOf(INekoBoxServiceCallback::class.java)) { _, method, args ->
            when (method.name) {
                "asBinder" -> binder

                "cbTrafficUpdateList" -> {
                    sent += (args!![0] as List<*>).filterIsInstance<TrafficData>()
                    null
                }

                else -> null
            }
        } as INekoBoxServiceCallback
        data.binder.registerCallback(lists, NekoBoxConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND)
        ConfigBuilderTestEnv.io {
            group = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Servers"))
            used = add("used", 1_000, 2_000)
            idle = add("idle", 30, 40)
        }
    }

    @After
    fun tearDown() {
        data.binder.close()
        Logs.sink = originalLogSink
    }

    // A profile with totals from earlier sessions, as a config that is built now reads it.
    private fun add(name: String, rx: Long, tx: Long): ProxyEntity {
        val bean = SOCKSBean().apply {
            this.name = name
            initializeDefaultValues()
        }
        return ProxyEntity(groupId = group).putBean(bean).apply {
            id = ProfileDatabase.proxyDao.addProxy(this)
            ProfileDatabase.proxyDao.updateTraffic(id, rx, tx, 0)
            this.rx = rx
            this.tx = tx
        }
    }

    private fun test(block: suspend () -> Unit) = runBlocking(Dispatchers.IO) { block() }

    // The service starts to count, for a config that runs both profiles. Its loop asks the core for traffic; here
    // the test reports it instead.
    private suspend fun count() {
        looper = TrafficLooper(data, CoroutineScope(Dispatchers.IO))
        data.proxy = ProxyInstance(used, service).also { it.looper = looper }
        val config = ConfigBuildResult("", emptyList(), used.id, mapOf("used" to listOf(used), "idle" to listOf(idle)), mapOf(used.id to "used", idle.id to "idle"), -1L)
        data.traffic.withLock { looper.begin(config) }
    }

    private fun carried(profile: ProxyEntity, rx: Long, tx: Long) {
        val item = looper.idMap.getValue(profile.id)
        item.rx += rx
        item.tx += tx
    }

    // What the lists are sent when the group's totals are cleared.
    private fun zeros() = setOf(TrafficData(id = used.id), TrafficData(id = idle.id))

    // A profile's row: its totals, then its lifetime totals.
    private fun stored(profile: ProxyEntity) = ProfileDatabase.proxyDao.getById(profile.id)!!.let { listOf(it.rx, it.tx, it.lifetimeRx, it.lifetimeTx) }

    // The config reads the totals when it is built and the service counts later, so a clear can come in between.
    @Test
    fun countingStartsFromTheStoredTotals_notFromTheOnesTheConfigRead() = test {
        ProfileDatabase.proxyDao.clearTraffic(group)
        data.clearTraffic(group)
        count()
        carried(used, 5, 7)

        looper.stop()

        assertEquals(listOf(5L, 7L, 5L, 7L), stored(used))
        assertEquals(listOf(0L, 0L, 0L, 0L), stored(idle))
    }

    @Test
    fun totalsClearedWhileTheServiceCounts_stayCleared() = test {
        count()
        carried(used, 50, 80)
        ProfileDatabase.proxyDao.clearTraffic(group)
        data.clearTraffic(group)
        assertEquals(listOf(zeros()), sent.map { it.toSet() })
        carried(used, 7, 9)

        looper.stop()

        // Only what came after the clear, while the lifetime totals have all of the session.
        assertEquals(listOf(7L, 9L, 57L, 89L), stored(used))
        assertEquals(listOf(0L, 0L, 0L, 0L), stored(idle))
        // The profile that carried nothing is not stored again, nor sent.
        assertEquals(listOf(TrafficData(id = used.id, rx = 7, tx = 9)), sent.last())
    }

    // A profile used for the first time has nothing stored, so the screen finds no total of its own to take back from
    // its lists. They show what the service sent them, here its last totals, stored just before the screen's clear.
    @Test
    fun totalsTheListsOnlyHaveFromTheService_areTakenBackByItsZeros() = test {
        ProfileDatabase.proxyDao.clearTraffic(group)
        count()
        carried(used, 50, 80)
        looper.stop()
        assertEquals(listOf(TrafficData(id = used.id, rx = 50, tx = 80)), sent.last())
        ProfileDatabase.proxyDao.clearTraffic(group)

        data.clearTraffic(group)

        assertEquals(zeros(), sent.last().toSet())
        assertEquals(listOf(0L, 0L, 50L, 80L), stored(used))
    }

    // A store can come between the screen's clear and the moment the service hears of it: at shutdown, or at a stop.
    // It reads the clear from the rows, and does not bring back what was counted before it.
    @Test
    fun aStoreBetweenTheScreensClearAndTheServiceHearingOfIt_bringsNothingBack() = test {
        count()
        carried(used, 50, 80)
        ProfileDatabase.proxyDao.clearTraffic(group)
        looper.persist()
        assertEquals(listOf(0L, 0L, 50L, 80L), stored(used))
        // Stored again, nothing is added to the lifetime totals a second time.
        looper.persist()
        assertEquals(listOf(0L, 0L, 50L, 80L), stored(used))

        data.clearTraffic(group)

        assertEquals(listOf(0L, 0L, 50L, 80L), stored(used))
        assertEquals(zeros(), sent.last().toSet())
        carried(used, 7, 9)
        looper.stop()
        assertEquals(listOf(7L, 9L, 57L, 89L), stored(used))
    }

    // The broadcast can also come after the service stored on its own and counted on. The lists are told what
    // counts by then, not zeros that no row holds.
    @Test
    fun aClearHeardOfAfterALaterStore_tellsTheListsWhatWasCountedSince() = test {
        count()
        carried(used, 50, 80)
        ProfileDatabase.proxyDao.clearTraffic(group)
        looper.persist()
        carried(used, 7, 9)
        looper.stop()
        assertEquals(listOf(7L, 9L, 57L, 89L), stored(used))

        data.clearTraffic(group)

        assertEquals(setOf(TrafficData(id = used.id, rx = 7, tx = 9), TrafficData(id = idle.id)), sent.last().toSet())
        assertEquals(listOf(7L, 9L, 57L, 89L), stored(used))
    }

    // The service is told of a clear by a broadcast, which does not reach a service that is stopping. Its last store
    // still leaves the cleared totals cleared, and the lifetime totals whole.
    @Test
    fun aClearTheServiceNeverHearsOf_standsAtItsLastStore() = test {
        count()
        carried(used, 50, 80)
        ProfileDatabase.proxyDao.clearTraffic(group)

        looper.stop()

        assertEquals(listOf(0L, 0L, 50L, 80L), stored(used))
        assertEquals(listOf(0L, 0L, 0L, 0L), stored(idle))
        assertEquals(listOf(TrafficData(id = used.id)), sent.last())
    }

    // A profile used for the first time has nothing stored while the session counts for it. A clear counts in its
    // row all the same, or the session's totals from before the clear would be stored after it.
    @Test
    fun aClearOfAProfileWithNothingStoredYet_alsoStandsAtTheLastStore() = test {
        val fresh = add("fresh", 0, 0)
        looper = TrafficLooper(data, CoroutineScope(Dispatchers.IO))
        data.proxy = ProxyInstance(fresh, service).also { it.looper = looper }
        data.traffic.withLock { looper.begin(ConfigBuildResult("", emptyList(), fresh.id, mapOf("fresh" to listOf(fresh)), mapOf(fresh.id to "fresh"), -1L)) }
        carried(fresh, 5, 7)
        ProfileDatabase.proxyDao.clearTraffic(group)

        looper.stop()

        assertEquals(listOf(0L, 0L, 5L, 7L), stored(fresh))
    }

    // In a group that picks its server the profiles of a path share its tag, and only the picked profile counts.
    @Test
    fun inAGroupThatPicksItsServer_theSpeedIsReadFromThePickedProfile() = test {
        looper = TrafficLooper(data, CoroutineScope(Dispatchers.IO))
        data.proxy = ProxyInstance(used, service).also { it.looper = looper }
        // The picked server's path lists another profile last, as a chain of only that server does.
        val config = ConfigBuildResult("", emptyList(), used.id, mapOf("used" to listOf(used, idle)), mapOf(used.id to "used", idle.id to "idle-alias"), group)
        data.traffic.withLock { looper.begin(config) }

        val picked = looper.idMap.getValue(used.id)
        assertSame(picked, looper.tagMap.getValue("used"))
        assertEquals(TAG_PROXY to false, picked.tag to picked.ignore)
        assertTrue(looper.idMap.getValue(idle.id).ignore)
        carried(used, 5, 7)
        looper.stop()
        assertEquals(listOf(1_005L, 2_007L, 5L, 7L), stored(used))
        assertEquals(listOf(30L, 40L, 0L, 0L), stored(idle))
    }

    // A store at shutdown that was on its way when the service stopped comes after the last one.
    @Test
    fun afterTheLastStore_nothingIsStored_soALaterClearStands() = test {
        count()
        carried(used, 50, 80)
        looper.stop()
        // As the service does once it has stopped.
        data.proxy = null
        assertEquals(listOf(1_050L, 2_080L, 50L, 80L), stored(used))
        ProfileDatabase.proxyDao.clearTraffic(group)
        data.clearTraffic(group)

        looper.persist()

        assertEquals(listOf(0L, 0L, 50L, 80L), stored(used))
    }

    // The stop of a VPN waits for its last store, whose error would end the process and a tunnel the kill switch holds.
    @Test
    fun aStoreTheDatabaseRefuses_endsNothing_leavesNoHalf_andIsMadeUpForByTheNext() = test {
        count()
        carried(used, 50, 80)
        val db = ProfileDatabase.instance.openHelper.writableDatabase
        // The second write of the store, after the totals.
        db.execSQL("CREATE TRIGGER refuse_lifetime BEFORE UPDATE OF lifetimeRx ON proxy_entities BEGIN SELECT RAISE(ABORT, 'disk full'); END")
        try {
            looper.persist()
        } finally {
            db.execSQL("DROP TRIGGER refuse_lifetime")
        }
        assertEquals(listOf(1_000L, 2_000L, 0L, 0L), stored(used))
        assertTrue(sent.isEmpty())

        carried(used, 5, 7)
        looper.stop()

        assertEquals(listOf(1_055L, 2_087L, 55L, 87L), stored(used))
        assertEquals(listOf(TrafficData(id = used.id, rx = 1_055, tx = 2_087)), sent.last())
    }

    @Test
    fun onlyAFailureIsCaught_neverACancellation() {
        assertNull(trafficDatabaseWork<Unit> { throw IOException("disk full") })
        assertThrows(CancellationException::class.java) { trafficDatabaseWork<Unit> { throw CancellationException() } }
    }

    @Test
    fun aScreenThatConnects_endsTheWaitOfARoundNobodyWatched() = test {
        count()
        data.binder.registerCallback(lists, NekoBoxConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND)
        withTimeout(5_000) { looper.awaitListener() }
    }
}
