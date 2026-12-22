package xyz.nekobyte.nekobox.utils

import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.listenForPackageChanges
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PackageCacheTest {
    private val app get() = NekoBox.application

    @Before
    fun setUp() = ConfigBuilderTestEnv.reset()

    private fun install(name: String, uid: Int) = shadowOf(app.packageManager).installPackage(
        PackageInfo().apply {
            packageName = name
            applicationInfo = ApplicationInfo().apply {
                packageName = name
                this.uid = uid
            }
        },
    )

    private fun broadcast(action: String, name: String, replacing: Boolean = false) {
        app.sendBroadcast(Intent(action, Uri.parse("package:$name")).putExtra(Intent.EXTRA_REPLACING, replacing))
        shadowOf(Looper.getMainLooper()).idle()
    }

    // A first connect took the maps for loaded between the two, and filtered the DNS of the apps left out of it.
    @Test
    fun theUidsAreThereOnceTheListCountsAsLoaded() {
        repeat(300) { install("test.app$it", 11_000 + it) }
        val loaded = PackageCache::class.java.getDeclaredField("packageMap").apply { isAccessible = true }
        repeat(20) {
            loaded.set(null, null)
            PackageCache.uidMap = emptyMap()
            val reload = thread { PackageCache.reload() }
            while (loaded.get(null) == null && reload.isAlive) Unit
            val uids = PackageCache.uidMap
            reload.join()
            assertEquals(setOf("test.app0"), uids[11_000])
        }
    }

    // The main thread of the app and of the service goes on, and a VPN rebuilt for a new app still finds it.
    @Test
    fun aNewPackageIsReadInTheBackground_andByTheNextReaderAtTheLatest() {
        PackageCache.registerd.set(false)
        PackageCache.register()
        install("test.added", 10_077)
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = thread {
            synchronized(PackageCache) {
                held.countDown()
                release.await()
            }
        }
        held.await()
        try {
            broadcast(Intent.ACTION_PACKAGE_ADDED, "test.added")
            assertNull(PackageCache["test.added"])
        } finally {
            release.countDown()
            holder.join()
        }
        PackageCache.awaitLoadSync()
        assertEquals(10_077, PackageCache["test.added"])
    }

    // An update removes the package and adds it again.
    @Test
    fun anUpdateIsOneChange() {
        var changes = 0
        val receiver = app.listenForPackageChanges(false) { changes++ }
        try {
            broadcast(Intent.ACTION_PACKAGE_REMOVED, "test.updated", replacing = true)
            broadcast(Intent.ACTION_PACKAGE_ADDED, "test.updated", replacing = true)
            assertEquals(1, changes)
            broadcast(Intent.ACTION_PACKAGE_REMOVED, "test.updated")
            assertEquals(2, changes)
        } finally {
            app.unregisterReceiver(receiver)
        }
    }
}
