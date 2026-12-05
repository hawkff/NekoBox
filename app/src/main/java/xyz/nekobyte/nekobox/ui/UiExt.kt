package xyz.nekobyte.nekobox.ui

import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jakewharton.processphoenix.ProcessPhoenix
import kotlinx.coroutines.delay
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher

// UI-layer extension helpers. These live in the `ui` package (not `ktx`) because they
// reference MainActivity/ThemedActivity; keeping them here makes `ktx` a leaf w.r.t. `ui`
// (breaks the ktx -> ui dependency cycle). Behavior is identical to the former ktx versions.

// Fragments show on more than MainActivity: the profile picker hosts Home's lists too.
fun Fragment.snackbar(textId: Int) = (requireActivity() as ThemedActivity).snackbar(textId)
fun Fragment.snackbar(text: CharSequence) = (requireActivity() as ThemedActivity).snackbar(text)

/** What reports send, shown before they start: on first start, and when they are turned on in Settings. */
fun Context.helpToImproveDialog(): MaterialAlertDialogBuilder = MaterialAlertDialogBuilder(this)
    .setTitle(R.string.help_to_improve_prompt_title)
    .setMessage(R.string.help_to_improve_prompt_message)

fun ThemedActivity.startFilesForResult(launcher: ActivityResultLauncher<String>, input: String) {
    try {
        return launcher.launch(input)
    } catch (_: ActivityNotFoundException) {
    } catch (_: SecurityException) {
    }
    snackbar(getString(R.string.file_manager_missing)).show()
}

/** Opens the system's file picker; false, with a message, on a device without one. */
fun Fragment.startFilesForResult(launcher: ActivityResultLauncher<String>, input: String): Boolean {
    try {
        launcher.launch(input)
        return true
    } catch (_: ActivityNotFoundException) {
    } catch (_: SecurityException) {
    }
    (requireActivity() as ThemedActivity).snackbar(getString(R.string.file_manager_missing)).show()
    return false
}

fun Context.applyHideFromRecentApps(hide: Boolean) {
    try {
        val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        activityManager.appTasks.forEach { it.setExcludeFromRecents(hide) }
    } catch (e: Exception) {
        Logs.w("Failed to set excludeFromRecents: ${e.message}")
    }
}

fun Fragment.needReload() {
    if (DataStore.serviceState.started) {
        snackbar(getString(R.string.need_reload)).setAction(R.string.apply) {
            // Drain the cached settings store's async write-through commits before telling :bg to
            // reload, so the service re-reads the just-changed setting from a durable DB rather
            // than a stale row.
            runOnDefaultDispatcher {
                try {
                    DataStore.configurationStore.awaitWrites()
                    NekoBox.reloadService()
                } catch (e: Exception) {
                    Logs.w(e)
                    // The coroutine can outlive the fragment; only touch fragment APIs while attached.
                    onMainDispatcher {
                        if (isAdded) snackbar(getString(R.string.service_failed)).show()
                    }
                }
            }
        }.show()
    }
}

/**
 * Split tunneling (on or off, its mode, its apps) changed while the VPN runs and is not applied yet: one value for the
 * whole app, so the screen that changed it and Home, when it shows again, offer Apply once, until it is applied or the
 * VPN stops.
 */
object SplitTunnelingReload {
    @Volatile
    var pending = false
}

/**
 * Compose content for a screen of its own window, whose insets also reach its other views: a snackbar sits above the
 * navigation bar and, with adjustResize, above the keyboard. Before Android 11 a view that consumes the insets ends their
 * dispatch, so this one leaves them.
 */
fun ThemedActivity.setComposeContent(content: @Composable () -> Unit) = setContentView(
    ComposeView(this).apply {
        consumeWindowInsets = false
        setContent(content)
    },
)

/** Offers Apply for a split tunneling change: it drains the settings writes, then reloads the VPN. */
fun ThemedActivity.offerSplitTunnelingReload() {
    SplitTunnelingReload.pending = true
    snackbar(getString(R.string.need_reload)).setAction(R.string.apply) {
        SplitTunnelingReload.pending = false
        runOnDefaultDispatcher {
            try {
                DataStore.configurationStore.awaitWrites()
                NekoBox.reloadService()
            } catch (e: Exception) {
                Logs.w(e)
                // Not applied: offered again while the VPN still runs.
                SplitTunnelingReload.pending = DataStore.serviceState.canStop
                // The coroutine can outlive the activity.
                onMainDispatcher {
                    if (!isFinishing && !isDestroyed) snackbar(getString(R.string.service_failed)).show()
                }
            }
        }
    }.show()
}

fun Fragment.needRestart() {
    snackbar(R.string.need_restart).setAction(R.string.apply) {
        triggerFullRestart(requireContext())
    }.show()
}

fun triggerFullRestart(context: Context) {
    // The screen that asked may be gone before the restart: dark mode can rebuild it while a restore writes.
    val ctx = context.applicationContext
    runOnDefaultDispatcher {
        // Drain async preference write-through before tearing down + rebirthing, so same-gesture
        // restart-required settings (e.g. logLevel/logBufSize, read by NekoBox.onCreate in both
        // processes) are durable before the process restarts. Best-effort: a drain failure must
        // not block the user-requested restart.
        try {
            DataStore.configurationStore.awaitWrites()
        } catch (e: Exception) {
            Logs.w(e)
        }
        NekoBox.stopService()
        delay(500)
        NekoBoxConnection.restartingApp = true
        val connection = NekoBoxConnection(NekoBoxConnection.CONNECTION_ID_RESTART_BG)
        connection.connect(
            ctx,
            RestartCallback {
                ProcessPhoenix.triggerRebirth(ctx, Intent(ctx, MainActivity::class.java))
            },
        )
    }
}

private class RestartCallback(val callback: () -> Unit) : NekoBoxConnection.Callback {
    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
    }

    override fun onServiceConnected(service: INekoBoxService) {
        callback()
    }
}
