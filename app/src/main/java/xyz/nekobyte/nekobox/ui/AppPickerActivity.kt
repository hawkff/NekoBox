package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ui.compose.AppListMenu
import xyz.nekobyte.nekobox.ui.compose.AppPicker
import xyz.nekobyte.nekobox.ui.compose.AppSelection
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.ui.compose.copiedAppList
import xyz.nekobyte.nekobox.ui.compose.pastedAppList
import xyz.nekobyte.nekobox.ui.compose.toggleOnMenuKey

/**
 * Picks the apps of a routing rule or a Tailcat profile. A caller that passes its list ([EXTRA_PACKAGES]) gets the picked
 * list back in the result under the same key, kept with this screen's state; otherwise the picker edits the editors'
 * draft, DataStore.routePackages.
 */
class AppPickerActivity : ThemedActivity() {
    companion object {
        /** The packages to start from, one a line, and the picked ones in the result. */
        const val EXTRA_PACKAGES = "xyz.nekobyte.nekobox.AppPickerActivity.PACKAGES"

        /**
         * Leave out the system package android, which PackageCache lists but a Tailcat profile cannot be given (its apps
         * are package names with a dot). The route picker offers it.
         */
        const val EXTRA_APPS_ONLY = "xyz.nekobyte.nekobox.AppPickerActivity.APPS_ONLY"

        /** The picker for [packages] (null: the editors' draft); [appsOnly] as [EXTRA_APPS_ONLY]. */
        fun intent(context: Context, packages: String? = null, appsOnly: Boolean = false): Intent = Intent(context, AppPickerActivity::class.java)
            .putExtra(EXTRA_APPS_ONLY, appsOnly)
            .apply { if (packages != null) putExtra(EXTRA_PACKAGES, packages) }
    }

    private val appsOnly by lazy { intent.getBooleanExtra(EXTRA_APPS_ONLY, false) }
    private lateinit var selection: AppSelection
    private val menu = mutableStateOf(false)

    // The caller's own list (EXTRA_PACKAGES); null: the editors' draft.
    private var own: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        own = savedInstanceState?.getString(EXTRA_PACKAGES) ?: intent.getStringExtra(EXTRA_PACKAGES)
        selection = AppSelection({ own ?: DataStore.routePackages }) {
            if (own == null) {
                DataStore.routePackages = it
            } else {
                own = it
                answer(it)
            }
        }
        // A restored screen answers with what was picked before.
        if (savedInstanceState?.containsKey(EXTRA_PACKAGES) == true) answer(own!!)
        setComposeContent {
            NekoTheme {
                NekoScaffold(
                    stringResource(R.string.select_apps),
                    onOpenDrawer = {},
                    bottomRoom = 0.dp,
                    onUp = ::finish,
                    liveGlass = false,
                    actions = { glass ->
                        AppListMenu(
                            glass,
                            menu,
                            listOf(
                                R.string.invert_selections to selection::invert,
                                R.string.clear_selections to selection::clear,
                                R.string.action_export_clipboard to ::copyList,
                                R.string.action_import to ::pasteList,
                            ),
                        )
                    },
                ) { AppPicker(selection, appsOnly, showSystemAtFirst = false, contentPadding = it) }
            }
        }
    }

    // System Back only, as on the other Compose screens.
    override fun canSwipeBack() = false

    override fun onKeyUp(keyCode: Int, event: KeyEvent?) = toggleOnMenuKey(keyCode, menu) || super.onKeyUp(keyCode, event)

    private fun answer(packages: String) = setResult(RESULT_OK, Intent().putExtra(EXTRA_PACKAGES, packages))

    private fun copyList() {
        snackbar(if (NekoBox.trySetPrimaryClip(copiedAppList(false, selection.stored()))) R.string.action_export_msg else R.string.action_export_err).show()
    }

    // A list this picker copies comes back, android included where it is offered.
    private fun pasteList() {
        val packages = pastedAppList(NekoBox.getClipboardText(), android = !appsOnly)?.second ?: return snackbar(R.string.action_import_err).show()
        selection.replace(packages)
        snackbar(R.string.action_import_msg).show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        own?.let { outState.putString(EXTRA_PACKAGES, it) }
    }
}
