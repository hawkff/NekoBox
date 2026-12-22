package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.content.pm.ShortcutManager
import android.os.Build
import android.os.Bundle
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.getSystemService
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.utils.Theme

internal fun Activity.confirmVpnShortcut(@StringRes action: Int, @StringRes message: Int, confirmed: () -> Unit): AlertDialog {
    Theme.applyNightTheme()
    val context = ContextThemeWrapper(this, R.style.Theme_NekoBox).also { Theme.apply(it) }
    var accepted = false
    return MaterialAlertDialogBuilder(context)
        .setTitle(R.string.app_name)
        .setMessage(message)
        .setPositiveButton(action) { _, _ ->
            if (!accepted && !isFinishing && !isDestroyed) {
                accepted = true
                confirmed()
            }
        }
        .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
        .setOnCancelListener { finish() }
        .show()
}

/** The launcher shortcut [id]: once confirmed, it does [act] with the state of the service, then closes. */
abstract class ConfirmedShortcut(private val id: String, @param:StringRes private val action: Int, @param:StringRes private val message: Int) :
    Activity(),
    NekoBoxConnection.Callback {
    private val connection = NekoBoxConnection(NekoBoxConnection.CONNECTION_ID_SHORTCUT)
    private var confirmation: AlertDialog? = null

    protected abstract fun act(state: BaseService.State)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        confirmation = confirmVpnShortcut(action, message) { connection.connect(this, this) }
        if (Build.VERSION.SDK_INT >= 25) getSystemService<ShortcutManager>()!!.reportShortcutUsed(id)
    }

    override fun onServiceConnected(service: INekoBoxService) {
        act(BaseService.State.values()[service.state])
        finish()
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {}

    override fun onDestroy() {
        confirmation?.dismiss()
        connection.disconnect(this)
        super.onDestroy()
    }
}
