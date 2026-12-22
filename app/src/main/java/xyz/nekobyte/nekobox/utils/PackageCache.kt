package xyz.nekobyte.nekobox.utils

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.listenForPackageChanges
import xyz.nekobyte.nekobox.plugin.Plugins
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

object PackageCache {

    lateinit var installedPackages: Map<String, PackageInfo>
    lateinit var installedPluginPackages: Map<String, PackageInfo>
    lateinit var installedApps: Map<String, ApplicationInfo>
    lateinit var packageMap: Map<String, Int>

    @Volatile
    var uidMap: Map<Int, Set<String>> = emptyMap()
    val loaded = Mutex(true)
    var registerd = AtomicBoolean(false)

    // called from init (suspend)
    fun register() {
        if (registerd.getAndSet(true)) return
        try {
            reload()
            app.listenForPackageChanges(false) {
                reload()
                labelMap.clear()
            }
        } catch (e: Throwable) {
            // Never leave `loaded` permanently locked or block a later retry: on a
            // failed first load, allow re-registration and still unlock waiters.
            registerd.set(false)
            throw e
        } finally {
            if (loaded.isLocked) loaded.unlock()
        }
    }

    @SuppressLint("InlinedApi")
    fun reload() {
        val rawPackageInfo = app.packageManager.getInstalledPackages(
            PackageManager.MATCH_UNINSTALLED_PACKAGES
                or PackageManager.GET_PERMISSIONS
                or PackageManager.GET_PROVIDERS
                or PackageManager.GET_META_DATA,
        )

        installedPackages = rawPackageInfo.filter {
            when (it.packageName) {
                "android" -> true
                else -> it.requestedPermissions?.contains(Manifest.permission.INTERNET) == true
            }
        }.associateBy { it.packageName }

        installedPluginPackages = rawPackageInfo.filter {
            Plugins.providers(it).isNotEmpty()
        }.associateBy { it.packageName }

        val installed = app.packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
        installedApps = installed.associateBy { it.packageName }
        packageMap = installed.associate { it.packageName to it.uid }
        val newUidMap = HashMap<Int, HashSet<String>>()
        for (info in installed) {
            newUidMap.getOrPut(info.uid) { HashSet() }.add(info.packageName)
        }
        uidMap = newUidMap
    }

    private val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    /** [text] has the syntax of an Android package name. */
    fun isPackageName(text: String) = PACKAGE_NAME.matches(text)

    operator fun get(uid: Int) = uidMap[uid]
    operator fun get(packageName: String) = packageMap[packageName]

    fun awaitLoadSync() {
        if (::packageMap.isInitialized) return
        // Ensure registration has started exactly once; the winner unlocks `loaded`
        // after the first reload(). Losers fall through and await the mutex.
        if (!registerd.get()) {
            register()
        }
        if (::packageMap.isInitialized) return
        runBlocking { loaded.withLock { /* await first reload */ } }
    }

    // Read and filled from several threads, and cleared as packages change.
    private val labelMap = ConcurrentHashMap<String, String>()
    fun loadLabel(packageName: String): String {
        var label = labelMap[packageName]
        if (label != null) return label
        val info = installedApps[packageName] ?: return packageName
        label = info.loadLabel(app.packageManager).toString()
        labelMap[packageName] = label
        return label
    }
}
