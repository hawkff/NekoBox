package xyz.nekobyte.nekobox.ui

import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.api.LocalApiAccess
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ui.compose.ConfirmDialog
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.SettingRow
import xyz.nekobyte.nekobox.ui.compose.SwitchRow
import com.google.android.material.R as MaterialR

/**
 * Local API: the local API's switch, its token, and what other apps can see of it. Nothing here is a setting:
 * LocalApiAccess keeps the API's own file, read again whenever the screen shows (the notification can turn it off).
 */
class LocalApiFragment : ComposeToolbarFragment() {
    override val title = R.string.menu_api

    // The API's file as last read, token included: in memory only, never in saved state.
    private var current by mutableStateOf<LocalApiAccess.Config?>(null)

    @Composable
    override fun Screen(bottomRoom: Dp) = NekoScaffold(stringResource(title), ::openDrawer, bottomRoom) { padding ->
        LocalApiScreen(
            padding,
            current?.takeIf { it.enabled },
            // Turning the API on gives it a new token and port; off keeps them until then.
            onEnabled = { on -> save { stored -> if (on) LocalApiAccess.fresh() else stored?.copy(enabled = false) } },
            onCopyToken = ::copyToken,
            onReplaceToken = { save { stored -> stored?.copy(token = LocalApiAccess.token()) } },
        )
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    // The stored token, not the one shown: a script may have replaced it since.
    private fun copyToken() {
        val app = requireContext().applicationContext
        runOnDefaultDispatcher {
            val stored = runCatching { LocalApiAccess.read(app) }.getOrNull()?.takeIf { it.enabled }
            onMainDispatcher {
                if (!isAdded || stored == null) return@onMainDispatcher
                LocalApiAccess.copyToken(requireContext(), stored.token)
                // From Android 13 the system confirms a copy itself.
                if (Build.VERSION.SDK_INT < 33) snackbar(R.string.local_api_token_copied).show()
            }
        }
    }

    /** Saves what [change] makes of the stored settings, one change at a time, then shows the result. */
    private fun save(change: (LocalApiAccess.Config?) -> LocalApiAccess.Config?) {
        val activity = requireActivity()
        runOnDefaultDispatcher {
            val made = saving.withLock {
                // An unreadable file reads as none, so turning the API on replaces it.
                runCatching { change(runCatching { LocalApiAccess.read(activity) }.getOrNull()) }.onSuccess { next ->
                    next?.let { LocalApiAccess.saveFromUi(activity, it).join() }
                }.isSuccess
            }
            onMainDispatcher {
                if (!isAdded) return@onMainDispatcher
                if (!made) Toast.makeText(activity, R.string.local_api_start_failed, Toast.LENGTH_SHORT).show()
                refresh()
            }
        }
    }

    private fun refresh() {
        val app = requireContext().applicationContext
        runOnDefaultDispatcher {
            val stored = runCatching { LocalApiAccess.read(app) }.getOrNull()
            onMainDispatcher { if (isAdded) current = stored }
        }
    }

    private companion object {
        val saving = Mutex()
    }
}

/**
 * The Local API screen: the switch, and while the API is on ([on]) its token, masked until shown, Copy token and
 * Replace token, which asks first; then what other apps see of it.
 */
@Composable
internal fun LocalApiScreen(padding: PaddingValues, on: LocalApiAccess.Config?, onEnabled: (Boolean) -> Unit, onCopyToken: () -> Unit, onReplaceToken: () -> Unit) {
    var replacing by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().testTag(LOCAL_API_PAGE).verticalScroll(rememberScrollState()).padding(padding)) {
        SwitchRow(
            stringResource(R.string.local_api_title),
            on?.let { stringResource(R.string.local_api_listening, it.port) } ?: stringResource(R.string.local_api_summary),
            painterResource(R.drawable.ic_api),
            on != null,
            onEnabled,
        )
        if (on != null) {
            // Shown on request only, and masked again for a new token or a rebuilt screen.
            var shown by remember(on.token) { mutableStateOf(false) }
            SettingRow(
                stringResource(R.string.local_api_token),
                if (shown) on.token else TOKEN_MASK,
                painterResource(R.drawable.ic_vpn_key),
                null,
                Modifier.testTag(LOCAL_API_TOKEN).then(if (shown) Modifier else Modifier.semantics { password() }),
            ) {
                IconToggleButton(shown, { shown = it }) {
                    Icon(painterResource(if (shown) R.drawable.ic_visibility_off else R.drawable.ic_visibility), stringResource(MaterialR.string.password_toggle_content_description))
                }
            }
            SettingRow(stringResource(R.string.local_api_copy_token), stringResource(R.string.local_api_copy_token_summary), null, onCopyToken)
            SettingRow(stringResource(R.string.local_api_rotate), stringResource(R.string.local_api_rotate_summary), painterResource(R.drawable.ic_refresh), { replacing = true })
        }
        SettingRow(stringResource(R.string.local_api_notes_title), stringResource(R.string.local_api_notes), painterResource(R.drawable.ic_info), null)
    }
    if (replacing) {
        ConfirmDialog(stringResource(R.string.local_api_rotate), stringResource(R.string.local_api_rotate_warning), stringResource(R.string.local_api_rotate), { replacing = false }, onReplaceToken)
    }
}

// The same length for every token, so the mask tells nothing about it.
private val TOKEN_MASK = "•".repeat(16)

/** Test tags of the Local API page and its token row. */
const val LOCAL_API_PAGE = "local_api_page"
const val LOCAL_API_TOKEN = "local_api_token"
