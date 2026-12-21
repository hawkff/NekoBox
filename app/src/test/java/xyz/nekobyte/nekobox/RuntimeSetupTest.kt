package xyz.nekobyte.nekobox

import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import xyz.nekobyte.nekobox.bg.captivePortalNetwork
import xyz.nekobyte.nekobox.utils.DefaultNetworkListener

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [24, 26, 28, 31, 35])
class RuntimeSetupTest {
    @Before
    fun attachApplicationWithoutNativeInitialization() {
        val base = RuntimeEnvironment.getApplication()
        NekoBox::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply {
            isAccessible = true
            invoke(NekoBox(), base)
        }
    }

    @Test
    fun notificationChannelsExistAndRepeatedSetupPreservesThem() {
        repeat(2) { NekoBox.updateNotificationChannels() }
        if (Build.VERSION.SDK_INT < 26) return

        val channels = NekoBox.notification.notificationChannels.associateBy { it.id }
        assertEquals(
            setOf(
                "service-vpn",
                "service-proxy",
                "service-subscription",
                "connection-test",
                CORE_NOTIFICATION_CHANNEL,
                AUTOMATION_NOTIFICATION_CHANNEL,
                APP_UPDATE_NOTIFICATION_CHANNEL,
                AUTO_BACKUP_NOTIFICATION_CHANNEL,
            ),
            channels.keys,
        )
        assertEquals(
            if (Build.VERSION.SDK_INT >= 28) NotificationManager.IMPORTANCE_MIN else NotificationManager.IMPORTANCE_LOW,
            channels.getValue("service-vpn").importance,
        )
        assertEquals(NotificationManager.IMPORTANCE_LOW, channels.getValue("service-proxy").importance)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channels.getValue("service-subscription").importance)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channels.getValue("connection-test").importance)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channels.getValue(CORE_NOTIFICATION_CHANNEL).importance)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channels.getValue(AUTO_BACKUP_NOTIFICATION_CHANNEL).importance)
        // The automation watcher is silent but stays visible.
        assertEquals(NotificationManager.IMPORTANCE_LOW, channels.getValue(AUTOMATION_NOTIFICATION_CHANNEL).importance)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channels.getValue(APP_UPDATE_NOTIFICATION_CHANNEL).importance)
        assertEquals(NekoBox.application.getString(R.string.service_vpn), channels.getValue("service-vpn").name)
    }

    // Only WorkManager's default process schedules work again after a reboot or a force stop, and the system starts
    // WorkManager in the process of its job service.
    @Test
    fun workManagersDefaultProcessIsTheOneItsJobServiceRunsIn() {
        val context = RuntimeEnvironment.getApplication()
        val jobService = ComponentName(context, "androidx.work.impl.background.systemjob.SystemJobService")
        assertEquals(
            context.packageManager.getServiceInfo(jobService, PackageManager.MATCH_DISABLED_COMPONENTS).processName,
            NekoBox().workManagerConfiguration.defaultProcessName,
        )
    }

    @Test
    fun captivePortalUsesOnlyTheCurrentNetworksDeliveredCapabilities() {
        val first = Any()
        val second = Any()
        val network = ShadowNetwork.newInstance(41)
        val next = ShadowNetwork.newInstance(42)
        val portal = ShadowNetworkCapabilities.newInstance()
        shadowOf(portal).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadowOf(portal).addCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        val validated = ShadowNetworkCapabilities.newInstance()
        shadowOf(validated).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadowOf(validated).addCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        shadowOf(validated).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val seen = mutableListOf<Network?>()
        try {
            DefaultNetworkListener.start(first) {}
            val callback = shadowOf(NekoBox.connectivity).networkCallbacks.single()
            callback.onAvailable(network)
            callback.onCapabilitiesChanged(network, portal)
            DefaultNetworkListener.startWithCapabilities(second) { current, caps -> seen += captivePortalNetwork(current, caps) }
            callback.onCapabilitiesChanged(network, validated)
            callback.onLinkPropertiesChanged(network, LinkProperties())
            callback.onAvailable(next)
            callback.onCapabilitiesChanged(network, portal)
            callback.onCapabilitiesChanged(next, portal)
            callback.onLost(next)
            assertEquals(listOf(network, null, null, null, next, null), seen)
        } finally {
            DefaultNetworkListener.stop(first)
            DefaultNetworkListener.stop(second)
        }
    }

    @Test
    fun listenersShareARealCallbackAndReleaseItAfterTheLastStop() = runBlocking {
        val manager = shadowOf(NekoBox.connectivity)
        val first = Any()
        val second = Any()
        val received = mutableListOf<Network?>()
        val network = ShadowNetwork.newInstance(42)
        repeat(2) {
            try {
                DefaultNetworkListener.start(first) { received += it }
                assertEquals(1, manager.networkCallbacks.size)
                val callback = manager.networkCallbacks.single()
                callback.onAvailable(network)
                assertEquals(network, received.last())
                // Address changes of the current network are passed on; another network's are not.
                val seen = received.size
                callback.onLinkPropertiesChanged(network, LinkProperties())
                assertEquals(listOf(network), received.drop(seen))
                callback.onLinkPropertiesChanged(ShadowNetwork.newInstance(43), LinkProperties())
                assertEquals(seen + 1, received.size)

                DefaultNetworkListener.start(second) { received += it }
                assertEquals(1, manager.networkCallbacks.size)
                assertEquals(network, received.last())
                DefaultNetworkListener.stop(first)
                assertEquals(1, manager.networkCallbacks.size)
                callback.onLost(network)
                assertEquals(null, received.last())
            } finally {
                DefaultNetworkListener.stop(first)
                DefaultNetworkListener.stop(second)
            }
            assertTrue(manager.networkCallbacks.isEmpty())
        }
    }
}
