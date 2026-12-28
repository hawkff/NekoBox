package xyz.nekobyte.nekobox.bg

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.aidl.SpeedDisplayData
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.utils.AppLocale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ServiceNotificationTest {
    @Test
    @Config(sdk = [32], qualifiers = "en-rUS")
    fun languageRefreshReformatsAnIdleConnection() {
        ConfigBuilderTestEnv.reset()
        val service = Robolectric.buildService(LocationSpoofingTest.RunningService::class.java).create().get()
        val notification = ServiceNotification(service, "Example", "service-vpn")
        val manager = shadowOf(service.getSystemService(NotificationManager::class.java))
        try {
            runBlocking { notification.postNotificationSpeedUpdate(SpeedDisplayData()) }
            app.useLanguage(AppLocale.localeList("zh-CN"))
            notification.refreshLanguage()
            shadowOf(Looper.getMainLooper()).idle()
            val posted = manager.getNotification(ServiceNotification.notificationId)
            assertTrue(posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("直连"))
            assertEquals("停止", posted.actions.first().title.toString())
        } finally {
            notification.destroy()
            service.data.binder.close()
            app.useLanguage(AppLocale.localeList(""))
        }
    }

    // Every second while connected with the screen on, also without traffic.
    @Test
    fun anUnchangedSpeedIsNotPostedAgain() {
        ConfigBuilderTestEnv.reset()
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val service = Robolectric.buildService(LocationSpoofingTest.RunningService::class.java).create().get()
        val notification = ServiceNotification(service, "Example", "service-vpn")
        val manager = shadowOf(service.getSystemService(NotificationManager::class.java))
        fun post(rate: Long) = runBlocking {
            notification.postNotificationSpeedUpdate(SpeedDisplayData(txRateProxy = rate))
            manager.getNotification(ServiceNotification.notificationId)
        }
        try {
            val first = post(1)
            assertNotNull(first)
            assertSame(first, post(1))
            assertNotSame(first, post(2))
        } finally {
            notification.destroy()
            service.data.binder.close()
        }
    }
}
