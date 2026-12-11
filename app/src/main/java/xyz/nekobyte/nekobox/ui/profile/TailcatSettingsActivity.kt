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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatConfig
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatTools
import xyz.nekobyte.nekobox.ui.AppPickerActivity
import xyz.nekobyte.nekobox.ui.RouteSettingsActivity
import xyz.nekobyte.nekobox.ui.SettingItem
import xyz.nekobyte.nekobox.ui.compose.EditorField
import xyz.nekobyte.nekobox.ui.compose.EditorNote
import xyz.nekobyte.nekobox.ui.compose.EditorRow
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.ProfileField
import xyz.nekobyte.nekobox.ui.compose.switchField
import xyz.nekobyte.nekobox.ui.compose.textField
import xyz.nekobyte.nekobox.utils.PackageCache

/**
 * A Tailcat profile: the computer's address, the apps that may reach it as server.tailcat, this device's key and the
 * exit node. Save writes over the stored settings only while they are as the form was filled from them.
 */
class TailcatSettingsActivity : ProfileEditorActivity<TailcatBean>(R.xml.tailcat_preferences) {

    override fun createBean() = TailcatBean()

    // Whoever has the address can connect to the computer: it is never shown. The key pair goes and comes as one.
    override fun fields(bean: TailcatBean) = listOf(
        textField("name", TailcatBean::name),
        textField(ADDRESS, TailcatBean::address, concealed = true),
        ProfileField<TailcatBean>(APPS, { it.apps.orEmpty().joinToString("\n") }, { tailcat, text -> tailcat.apps = text.split('\n').filter { it.isNotBlank() } }),
        textField(PRIVATE_KEY, TailcatBean::clientPrivateKey, secret = true),
        textField(PUBLIC_KEY, TailcatBean::clientPublicKey, secret = true),
        switchField(EXIT_NODE, TailcatBean::exitNode),
        textField(EXIT_DNS, TailcatBean::exitDns),
        textField("derpMapUrl", TailcatBean::derpMapUrl),
    )

    // The guide's "More options" category is the folded one.
    override val foldedCategories = setOf("tailcatMore")

    // Storing clears custom JSON, and the profile is never the selected one a shortcut would connect.
    override val offersCustomJson = false

    override fun sentence(values: Map<String, String>): String? = null

    override val customRows = setOf("tailcatIntro", ADDRESS, APPS, KEY, KEY_REMOVE, EXIT_RULE)

    // The digest of the stored settings this form was filled from: Save writes over them only, never over a change made
    // meanwhile (an app revoked through the API, a subscription refresh). Kept in the saved state, without the address or
    // the key.
    private var openedAs: ByteArray? = null
    private var creatingKey by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        openedAs = savedInstanceState?.getByteArray(OPENED_AS)
        exitRuleAfterSave = savedInstanceState?.getBoolean(EXIT_RULE_AFTER_SAVE) == true
        super.onCreate(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        openedAs?.let { outState.putByteArray(OPENED_AS, it) }
        // A save under way that the exit rule asked for opens the rule from the rebuilt screen.
        outState.putBoolean(EXIT_RULE_AFTER_SAVE, exitRuleAfterSave)
    }

    // Restored after the end of the process, the form keeps the settings it was first filled from.
    override fun loaded(bean: TailcatBean) {
        if (editingId != 0L && openedAs == null) openedAs = bean.digest()
    }

    // The DNS server is behind the exit node: without one there is nothing to ask it. A rule can send traffic to a stored
    // profile only.
    override fun shows(key: String, values: Map<String, String>) = when (key) {
        EXIT_DNS -> values[EXIT_NODE].toBoolean()
        EXIT_RULE -> values[EXIT_NODE].toBoolean() && editingId != 0L
        KEY_REMOVE -> values[PUBLIC_KEY].orEmpty().isNotEmpty()
        else -> true
    }

    /**
     * Writes over the stored profile while it is still as the form was filled from it. A stored profile that changed
     * meanwhile is not written over: the editor says so and opens again with the stored settings.
     */
    override suspend fun updateStored(kind: String, values: Map<String, String>, original: Map<String, String>, fields: List<ProfileField<TailcatBean>>): String? {
        val opened = openedAs ?: return update(kind, values, original, fields)
        val stored = ProfileDatabase.proxyDao.getById(editingId)?.requireBean() as? TailcatBean
        val edited = (stored?.clone() ?: createBean()).apply { for (field in fields) values[field.key]?.let { field.write(this, it) } }
        // Changed meanwhile (an app revoked through the API, a subscription refresh): nothing is written, and the editor
        // stays to say so.
        return if (ProfileManager.updateTailcatIfUnchanged(editingId, opened, edited)) null else getString(R.string.tailcat_changed_meanwhile)
    }

    override fun saved(changed: Boolean) {
        if (changed && DataStore.serviceState.started) Toast.makeText(NekoBox.application, R.string.tailcat_reload, Toast.LENGTH_LONG).show()
        if (exitRuleAfterSave) startActivity(Intent(this, RouteSettingsActivity::class.java).putExtra(RouteSettingsActivity.EXTRA_TAILCAT_EXIT, editingId))
    }

    override fun saveRefused() {
        exitRuleAfterSave = false
    }

    // Picked apps that come back before a rebuilt editor's draft shows are taken once it does.
    private val pickApps = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) result.data?.getStringExtra(AppPickerActivity.EXTRA_PACKAGES)?.let { whenShown { edit(APPS, it) } }
    }

    @Composable
    override fun CustomRow(item: SettingItem, values: Map<String, String>) {
        val key = item.key ?: return
        val modifier = Modifier.padding(top = 8.dp).testTag(key)
        when (key) {
            "tailcatIntro" -> EditorNote(item.summary.orEmpty(), modifier)

            // Masked, with no way to show it.
            ADDRESS -> {
                val value = values[key].orEmpty()
                EditorField(
                    value,
                    { edit(key, it) },
                    item.title,
                    Modifier.testTag(key),
                    helper = if (value.isBlank()) null else stringResource(R.string.tailcat_address_set),
                    error = errorOf(key, values),
                    secret = true,
                    revealable = false,
                    enabled = !saveRunning,
                )
            }

            APPS -> {
                val packages = values[APPS].orEmpty()
                var summary by remember { mutableStateOf("") }
                LaunchedEffect(packages) { summary = withContext(Dispatchers.Default) { appsSummary(this@TailcatSettingsActivity, packages.split('\n').filter { it.isNotBlank() }) } }
                EditorRow(item.title, summary, { pickApps.launch(AppPickerActivity.intent(this, packages, appsOnly = true)) }.takeUnless { saveRunning }, modifier)
            }

            KEY -> {
                val shown = values[PUBLIC_KEY].orEmpty()
                EditorRow(
                    stringResource(if (shown.isEmpty()) R.string.tailcat_key_create else R.string.tailcat_key),
                    if (shown.isEmpty()) stringResource(R.string.tailcat_key_create_sum) else stringResource(R.string.tailcat_key_sum, shown),
                    { if (shown.isEmpty()) createKey() else copyKey(shown) }.takeUnless { creatingKey || saveRunning },
                    modifier,
                )
                (errorOf(PRIVATE_KEY, values) ?: errorOf(PUBLIC_KEY, values))?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }

            KEY_REMOVE -> EditorRow(item.title, "", ::askToRemoveKey.takeUnless { saveRunning }, modifier)

            EXIT_RULE -> EditorRow(item.title, "", ::openExitRule.takeUnless { saveRunning }, modifier)
        }
    }

    // The rule editor reads the stored profile: this editor saves its changes first, and the rule opens once they are.
    private var exitRuleAfterSave = false

    private fun openExitRule() {
        exitRuleAfterSave = true
        save()
        // Refused before it started (an error on the form): the rule does not open later on another save.
        if (!saveRunning) exitRuleAfterSave = false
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

    private fun copyKey(key: String) {
        if (NekoBox.trySetPrimaryClip(key)) snackbar(R.string.tailcat_key_copied).show()
    }

    private fun setKey(newPrivate: String, newPublic: String) {
        edit(PRIVATE_KEY, newPrivate)
        edit(PUBLIC_KEY, newPublic)
    }

    companion object {
        private const val OPENED_AS = "tailcatOpenedAs"
        private const val EXIT_RULE_AFTER_SAVE = "tailcatExitRuleAfterSave"
        private const val ADDRESS = "address"
        private const val APPS = "apps"
        private const val PRIVATE_KEY = "clientPrivateKey"
        private const val PUBLIC_KEY = "clientPublicKey"
        private const val KEY = "tailcatKey"
        private const val KEY_REMOVE = "tailcatKeyRemove"
        private const val EXIT_NODE = "exitNode"
        private const val EXIT_DNS = "exitDns"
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
