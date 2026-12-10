package xyz.nekobyte.nekobox.ui.profile

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatConfig
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatIngest
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatTools
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.proxy.PreferenceBinding
import xyz.nekobyte.nekobox.proxy.PreferenceBindingManager
import xyz.nekobyte.nekobox.proxy.Type
import xyz.nekobyte.nekobox.ui.AppPickerActivity
import xyz.nekobyte.nekobox.ui.RouteSettingsActivity
import xyz.nekobyte.nekobox.ui.SettingItem
import xyz.nekobyte.nekobox.ui.compose.EditorNote
import xyz.nekobyte.nekobox.ui.compose.EditorRow
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.SecretField
import xyz.nekobyte.nekobox.utils.PackageCache

/**
 * A Tailcat profile: the computer's address, the apps that may reach it as server.tailcat, this device's key and the
 * exit node. The app list lives in the draft store under DataStore.routePackages, where AppPickerActivity picks.
 */
class TailcatSettingsActivity : ProfileEditorActivity<TailcatBean>() {

    override fun createEntity() = TailcatBean()

    private val pbm = PreferenceBindingManager()
    private val name = pbm.add(PreferenceBinding(Type.Text, "name"))
    private val address = pbm.add(PreferenceBinding(Type.Text, "address"))
    private val privateKey = pbm.add(PreferenceBinding(Type.Text, "clientPrivateKey"))
    private val publicKey = pbm.add(PreferenceBinding(Type.Text, "clientPublicKey"))
    private val exitNode = pbm.add(PreferenceBinding(Type.Bool, "exitNode"))
    private val exitDns = pbm.add(PreferenceBinding(Type.Text, "exitDns"))
    private val derpMapUrl = pbm.add(PreferenceBinding(Type.Text, "derpMapUrl"))

    override val schema = R.xml.tailcat_preferences

    // Whoever has the address can connect to the computer: it is never shown. The key pair goes and comes as one.
    override val secrets = setOf(address.cacheName, privateKey.cacheName, publicKey.cacheName)
    override val concealed = setOf(address.cacheName)
    override val draftKeys = setOf(Key.ROUTE_PACKAGES)

    // Storing clears custom JSON, and the profile is never the selected one a shortcut would connect.
    override val offersCustomJson = false

    private var appsShown by mutableStateOf("")
    private var creatingKey by mutableStateOf(false)

    private val pickApps = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { showApps() }

    // The digest of the stored settings this form was filled from: Save writes over them only, never over a change made
    // meanwhile (an app revoked through the API, a subscription refresh). Kept in the saved state, without the address or
    // the key.
    private var openedAs: ByteArray? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        openedAs = savedInstanceState?.getByteArray(OPENED_AS)
        super.onCreate(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        openedAs?.let { outState.putByteArray(OPENED_AS, it) }
    }

    override fun TailcatBean.init() {
        // Restored after the end of the process, the form keeps the settings it was first filled from.
        if (DataStore.editingId != 0L && openedAs == null) openedAs = digest()
        pbm.writeToCacheAll(this)
        DataStore.routePackages = apps!!.joinToString("\n")
    }

    override fun TailcatBean.serialize() {
        pbm.fromCacheAll(this)
        apps = DataStore.routePackages.split('\n').filter { it.isNotBlank() }
    }

    override fun onReady() {
        showApps()
    }

    override suspend fun saveAndExit() {
        storeTailcat()
    }

    /**
     * Stores the form and closes; true when stored. Storing checks the apps against the other Tailcat profiles and writes
     * them in one step. A stored profile that changed since the form was filled is not written over: the editor says so
     * and opens again with the stored settings.
     */
    private suspend fun storeTailcat(): Boolean {
        val id = DataStore.editingId
        val opened = openedAs
        val problem = try {
            if (id == 0L || opened == null) {
                super.saveAndExit()
            } else {
                val edited = ((proxyEntity?.requireBean() as? TailcatBean)?.clone() ?: createEntity()).apply { serialize() }
                if (!ProfileManager.updateTailcatIfUnchanged(id, opened, edited)) {
                    onMainDispatcher {
                        Toast.makeText(NekoBox.application, R.string.tailcat_changed_meanwhile, Toast.LENGTH_LONG).show()
                        startActivity(Intent(intent))
                        finish()
                    }
                    return false
                }
                onMainDispatcher { finish() }
            }
            if (DataStore.serviceState.started) onMainDispatcher { Toast.makeText(NekoBox.application, R.string.tailcat_reload, Toast.LENGTH_LONG).show() }
            null
        } catch (e: TailcatIngest.Refused) {
            e.message
        }
        if (problem != null) onMainDispatcher { snackbar(problem).show() }
        return problem == null
    }

    // The DNS server is behind the exit node: without one there is nothing to ask it. A rule can send traffic to a stored
    // profile only.
    override fun shown(key: String) = when (key) {
        exitDns.cacheName -> flag(exitNode.cacheName)
        EXIT_RULE -> flag(exitNode.cacheName) && DataStore.editingId != 0L
        "tailcatKeyRemove" -> text(publicKey.cacheName).isNotEmpty()
        else -> true
    }

    @Composable
    override fun drawField(item: SettingItem): Boolean {
        val key = item.key ?: return false
        val modifier = Modifier.padding(top = 8.dp).testTag(key)
        when (key) {
            "tailcatIntro" -> EditorNote(item.summary.orEmpty(), modifier)

            address.cacheName -> {
                val value = text(key)
                SecretField(
                    value,
                    { put(key, it) },
                    item.title,
                    key,
                    if (value.isBlank()) null else stringResource(R.string.tailcat_address_set),
                    errorOf(key),
                    multiline = false,
                    revealable = false,
                    enabled = !saving,
                )
            }

            "apps" -> EditorRow(item.title, appsShown, ::openApps.takeUnless { saving }, modifier)

            "tailcatKey" -> {
                val shown = text(publicKey.cacheName)
                EditorRow(
                    stringResource(if (shown.isEmpty()) R.string.tailcat_key_create else R.string.tailcat_key),
                    if (shown.isEmpty()) stringResource(R.string.tailcat_key_create_sum) else stringResource(R.string.tailcat_key_sum, shown),
                    { if (shown.isEmpty()) createKey() else copyKey() }.takeUnless { creatingKey || saving },
                    modifier,
                )
                (errorOf(privateKey.cacheName) ?: errorOf(publicKey.cacheName))?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }

            "tailcatKeyRemove" -> EditorRow(item.title, "", ::askToRemoveKey.takeUnless { saving }, modifier)

            EXIT_RULE -> EditorRow(item.title, "", ::openExitRule.takeUnless { saving }, modifier)

            else -> return false
        }
        return true
    }

    private fun openApps() = pickApps.launch(AppPickerActivity.intent(this, appsOnly = true))

    // The rule editor reads the stored profile, and its app list uses the draft store this one does: this editor saves its
    // changes and closes first.
    private fun openExitRule() = whenReady {
        val id = DataStore.editingId
        // One save at a time: a Save under way would make this one find the profile changed.
        if (saving || (DataStore.dirty && formErrors())) return@whenReady
        saving = true
        lifecycleScope.launch {
            try {
                val stored = if (DataStore.dirty) withContext(Dispatchers.Default) { storeTailcat() } else true.also { finish() }
                if (stored) startActivity(Intent(this@TailcatSettingsActivity, RouteSettingsActivity::class.java).putExtra(RouteSettingsActivity.EXTRA_TAILCAT_EXIT, id))
            } finally {
                saving = false
            }
        }
    }

    private fun askToRemoveKey() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.tailcat_key_remove)
            .setMessage(R.string.tailcat_key_remove_confirm)
            .setPositiveButton(R.string.yes) { _, _ -> setKey("", "") }
            .setNegativeButton(R.string.no, null)
            .show()
    }

    private fun createKey() {
        creatingKey = true
        lifecycleScope.launch {
            try {
                val pair = TailcatTools.generateKey()
                setKey(pair.privateKey, pair.publicKey)
            } catch (_: TailcatTools.Unavailable) {
                snackbar(R.string.tailcat_unavailable).show()
            } catch (_: TailcatTools.Failed) {
                snackbar(R.string.tailcat_check_failed).show()
            } finally {
                creatingKey = false
            }
        }
    }

    private fun copyKey() {
        if (NekoBox.trySetPrimaryClip(publicKey.readStringFromCache())) snackbar(R.string.tailcat_key_copied).show()
    }

    private fun setKey(newPrivate: String, newPublic: String) {
        put(privateKey.cacheName, newPrivate)
        put(publicKey.cacheName, newPublic)
    }

    private fun showApps() {
        val packages = DataStore.routePackages.split('\n').filter { it.isNotBlank() }
        lifecycleScope.launch {
            appsShown = withContext(Dispatchers.Default) { appsSummary(this@TailcatSettingsActivity, packages) }
        }
    }

    companion object {
        private const val OPENED_AS = "tailcatOpenedAs"
        private const val EXIT_RULE = "tailcatExitRule"

        /** The apps by name, or that there are none; then the first that the per-app VPN settings keep out. Reads PackageCache. */
        fun appsSummary(context: Context, packages: List<String>): String {
            if (packages.isEmpty()) return context.getString(R.string.tailcat_apps_none)
            PackageCache.awaitLoadSync()
            // Android takes apps in or out of the VPN by UID: a package of a listed one's UID is listed too.
            val listed = DataStore.individual.split('\n').filter { it.isNotBlank() }
            val outside = packages.firstOrNull { DataStore.proxyApps && (TailcatConfig.sharedApp(listOf(it), listed, PackageCache.packageMap) != null) == DataStore.bypass }
            return listOfNotNull(
                packages.joinToString(", ") { PackageCache.loadLabel(it) },
                outside?.let { context.getString(R.string.tailcat_apps_outside_vpn, PackageCache.loadLabel(it)) },
            ).joinToString("\n")
        }
    }
}
