package xyz.nekobyte.nekobox.bg

import android.app.Application
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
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
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Action
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.preference.OnPreferenceDataStoreChangeListener
import xyz.nekobyte.nekobox.database.preference.RoomPreferenceDataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ktx.Logs
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ServiceStartupThreadTest {
    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        // This test uses one process; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(application).declareComponentUnbindable(
            ComponentName(application, "androidx.room.MultiInstanceInvalidationService"),
        )
        ConfigBuilderTestEnv.reset()
    }

    @Test
    fun startupReadsNotificationGroupOffMainThread() = start(addProfile()) { service ->
        assertEquals("[Example group] Example node", service.title)
    }

    // Every write makes each process read all settings again.
    @Test
    fun startingTheSelectedProfile_doesNotSaveTheSelectionAgain() {
        val profileId = addProfile()
        DataStore.selectedProxy = profileId
        val saved = CopyOnWriteArrayList<String>()
        val listener = object : OnPreferenceDataStoreChangeListener {
            override fun onPreferenceDataStoreChanged(store: RoomPreferenceDataStore, key: String) {
                saved += key
            }
        }
        DataStore.configurationStore.registerChangeListener(listener)
        try {
            start(profileId) { service -> assertEquals("[Example group] Example node", service.title) }
            assertFalse(Key.PROFILE_ID in saved)
            DataStore.selectedProxy = 0L
            saved.clear()
            start(profileId) { assertEquals(profileId, DataStore.selectedProxy) }
            assertTrue(Key.PROFILE_ID in saved)
        } finally {
            DataStore.configurationStore.unregisterChangeListener(listener)
        }
    }

    // A second stop, without a restart, would cancel the restart that stopped this start.
    @Test
    fun aStartThatFailsBecauseItIsStopped_doesNotStopTheServiceAgain() = start(addProfile(), stopped = true) { service ->
        assertTrue(service.failedAsStopped)
        assertNull(service.failure)
    }

    private fun addProfile() = ConfigBuilderTestEnv.io {
        val groupId = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Example group"))
        val bean = SOCKSBean().apply {
            name = "Example node"
            initializeDefaultValues()
        }
        DataStore.showGroupInNotification = true
        ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = groupId).putBean(bean))
    }

    // Starts the service for [profileId] up to its notification, or up to a stop right after it, then runs [check].
    private fun start(profileId: Long, stopped: Boolean = false, check: (TitleService) -> Unit) {
        val controller = Robolectric.buildService(TitleService::class.java).create()
        val service = controller.get()
        service.stopped = stopped
        val originalLogSink = Logs.sink
        Logs.sink = {}
        try {
            service.onStartCommand(Intent().putExtra(Action.EXTRA_PROFILE_ID, profileId), 0, 1)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (service.failure == null && !service.failedAsStopped && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            check(service)
        } finally {
            service.data.connectingJob?.cancel()
            service.data.notification?.destroy()
            if (service.data.closeReceiverRegistered) service.unregisterReceiver(service.data.receiver)
            service.data.binder.close()
            controller.destroy()
            Logs.sink = originalLogSink
        }
    }

    class TitleService :
        Service(),
        BaseService.Interface {
        override val data = BaseService.Data(this)
        override val tag = "TitleService"
        override var wakeLock: PowerManager.WakeLock? = null
        override var upstreamInterfaceName: String? = null

        @Volatile var title: String? = null

        @Volatile var failure: String? = null

        var stopped = false

        @Volatile var failedAsStopped = false

        override fun onBind(intent: Intent) = super<BaseService.Interface>.onBind(intent)
        override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = super<BaseService.Interface>.onStartCommand(intent, flags, startId)
        override fun acquireWakeLock() = Unit
        override fun createNotification(profileName: String): ServiceNotification {
            title = profileName
            if (stopped) return ServiceNotification(this, profileName, "service-proxy")
            error("Stop before native initialization")
        }
        override suspend fun preInit() {
            currentCoroutineContext().job.cancel()
            failedAsStopped = true
            error("The core lost its service")
        }
        override fun stopRunner(restart: Boolean, msg: String?) {
            failure = msg
        }
    }
}
