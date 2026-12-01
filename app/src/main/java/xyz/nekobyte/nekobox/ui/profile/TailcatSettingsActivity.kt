package xyz.nekobyte.nekobox.ui.profile

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatConfig
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatIngest
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatTools
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.proxy.PreferenceBinding
import xyz.nekobyte.nekobox.proxy.PreferenceBindingManager
import xyz.nekobyte.nekobox.proxy.Type
import xyz.nekobyte.nekobox.ui.AppListActivity
import xyz.nekobyte.nekobox.ui.RouteSettingsActivity
import xyz.nekobyte.nekobox.utils.PackageCache

/**
 * A Tailcat profile: the computer's address, the apps that may reach it as server.tailcat, this device's key and the
 * exit node. The app list lives in the settings store under DataStore.routePackages, where AppListActivity picks.
 */
class TailcatSettingsActivity : ProfileSettingsActivity<TailcatBean>() {

    override fun createEntity() = TailcatBean()

    private val pbm = PreferenceBindingManager()
    private val name = pbm.add(PreferenceBinding(Type.Text, "name"))
    private val address = pbm.add(PreferenceBinding(Type.Text, "address"))
    private val privateKey = pbm.add(PreferenceBinding(Type.Text, "clientPrivateKey"))
    private val publicKey = pbm.add(PreferenceBinding(Type.Text, "clientPublicKey"))
    private val exitNode = pbm.add(PreferenceBinding(Type.Bool, "exitNode"))
    private val exitDns = pbm.add(PreferenceBinding(Type.Text, "exitDns"))
    private val derpMapUrl = pbm.add(PreferenceBinding(Type.Text, "derpMapUrl"))

    private lateinit var appsPreference: Preference
    private lateinit var keyPreference: Preference
    private lateinit var keyRemovePreference: Preference

    private val pickApps = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { showApps() }

    override fun TailcatBean.init() {
        pbm.writeToCacheAll(this)
        DataStore.routePackages = apps!!.joinToString("\n")
    }

    override fun TailcatBean.serialize() {
        pbm.fromCacheAll(this)
        apps = DataStore.routePackages.split('\n').filter { it.isNotBlank() }
    }

    override suspend fun saveAndExit() {
        val apps = DataStore.routePackages.split('\n').filter { it.isNotBlank() }
        val problem = withContext(Dispatchers.IO) { appConflict(this@TailcatSettingsActivity, apps, DataStore.editingId) } ?: try {
            super.saveAndExit()
            if (DataStore.serviceState.started) onMainDispatcher { Toast.makeText(NekoBox.application, R.string.tailcat_reload, Toast.LENGTH_LONG).show() }
            null
        } catch (e: TailcatIngest.Refused) {
            e.message
        }
        if (problem != null) onMainDispatcher { Toast.makeText(this@TailcatSettingsActivity, problem, Toast.LENGTH_LONG).show() }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        super.onCreateOptionsMenu(menu)
        // Storing clears custom JSON, and the profile is never the selected one a shortcut would connect.
        for (id in listOf(R.id.action_custom_outbound_json, R.id.action_custom_config_json, R.id.action_create_shortcut)) {
            menu.findItem(id)?.isVisible = false
        }
        return true
    }

    override fun PreferenceFragmentCompat.createPreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.tailcat_preferences)
        pbm.setPreferenceFragment(this)
        (address.preference as EditTextPreference).summaryProvider = Preference.SummaryProvider<EditTextPreference> {
            getString(if (it.text.isNullOrBlank()) androidx.preference.R.string.not_set else R.string.tailcat_address_set)
        }
        (exitDns.preference as EditTextPreference).summaryProvider = Preference.SummaryProvider<EditTextPreference> {
            it.text?.takeIf(String::isNotBlank) ?: getString(R.string.tailcat_exit_dns_sum)
        }
        (derpMapUrl.preference as EditTextPreference).summaryProvider = Preference.SummaryProvider<EditTextPreference> {
            it.text?.takeIf(String::isNotBlank) ?: getString(R.string.tailcat_relay_list_sum)
        }
        // The DNS server is behind the exit node: without one there is nothing to ask it. A rule can send traffic to a
        // stored profile only.
        val exitRule = findPreference<Preference>("tailcatExitRule")!!
        fun showExit(on: Boolean) {
            exitDns.preference.isVisible = on
            exitRule.isVisible = on && DataStore.editingId != 0L
        }
        showExit(exitNode.readBoolFromCache())
        exitNode.preference.setOnPreferenceChangeListener { _, on ->
            showExit(on as Boolean)
            true
        }
        // The rule editor reads the stored profile, and its app list uses the settings store this one does: this editor
        // saves its changes and closes first.
        exitRule.setOnPreferenceClickListener {
            val id = DataStore.editingId
            lifecycleScope.launch {
                if (DataStore.dirty) withContext(Dispatchers.Default) { saveAndExit() } else finish()
                if (isFinishing) startActivity(Intent(this@TailcatSettingsActivity, RouteSettingsActivity::class.java).putExtra(RouteSettingsActivity.EXTRA_TAILCAT_EXIT, id))
            }
            true
        }
        appsPreference = findPreference("apps")!!
        appsPreference.setOnPreferenceClickListener {
            pickApps.launch(Intent(this@TailcatSettingsActivity, AppListActivity::class.java))
            true
        }
        keyPreference = findPreference("tailcatKey")!!
        keyPreference.setOnPreferenceClickListener {
            if (publicKey.readStringFromCache().isEmpty()) createKey() else copyKey()
            true
        }
        keyRemovePreference = findPreference("tailcatKeyRemove")!!
        keyRemovePreference.setOnPreferenceClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.tailcat_key_remove)
                .setMessage(R.string.tailcat_key_remove_confirm)
                .setPositiveButton(R.string.yes) { _, _ -> setKey("", "") }
                .setNegativeButton(R.string.no, null)
                .show()
            true
        }
        showKey()
        showApps()
    }

    private fun createKey() {
        keyPreference.isEnabled = false
        lifecycleScope.launch {
            try {
                val pair = TailcatTools.generateKey()
                setKey(pair.privateKey, pair.publicKey)
            } catch (_: TailcatTools.Unavailable) {
                Toast.makeText(this@TailcatSettingsActivity, R.string.tailcat_unavailable, Toast.LENGTH_LONG).show()
            } catch (_: TailcatTools.Failed) {
                Toast.makeText(this@TailcatSettingsActivity, R.string.tailcat_check_failed, Toast.LENGTH_LONG).show()
            } finally {
                keyPreference.isEnabled = true
            }
        }
    }

    private fun copyKey() {
        if (NekoBox.trySetPrimaryClip(publicKey.readStringFromCache())) Toast.makeText(this, R.string.tailcat_key_copied, Toast.LENGTH_SHORT).show()
    }

    private fun setKey(newPrivate: String, newPublic: String) {
        DataStore.profileCacheStore.putString(privateKey.cacheName, newPrivate)
        DataStore.profileCacheStore.putString(publicKey.cacheName, newPublic)
        showKey()
    }

    private fun showKey() {
        val shown = publicKey.readStringFromCache()
        keyPreference.setTitle(if (shown.isEmpty()) R.string.tailcat_key_create else R.string.tailcat_key)
        keyPreference.summary = if (shown.isEmpty()) getString(R.string.tailcat_key_create_sum) else getString(R.string.tailcat_key_sum, shown)
        keyRemovePreference.isVisible = shown.isNotEmpty()
    }

    private fun showApps() {
        if (!::appsPreference.isInitialized) return
        val packages = DataStore.routePackages.split('\n').filter { it.isNotBlank() }
        lifecycleScope.launch {
            appsPreference.summary = withContext(Dispatchers.Default) { appsSummary(this@TailcatSettingsActivity, packages) }
        }
    }

    companion object {
        /** The apps by name, or that there are none; then the first that the per-app VPN settings keep out. */
        fun appsSummary(context: Context, packages: List<String>): String {
            if (packages.isEmpty()) return context.getString(R.string.tailcat_apps_none)
            PackageCache.awaitLoadSync()
            val outside = packages.firstOrNull { DataStore.proxyApps && (it in DataStore.individual.split('\n')) == DataStore.bypass }
            return listOfNotNull(
                packages.joinToString(", ") { PackageCache.loadLabel(it) },
                outside?.let { context.getString(R.string.tailcat_apps_outside_vpn, PackageCache.loadLabel(it)) },
            ).joinToString("\n")
        }

        /**
         * Why [apps] cannot be the apps of the Tailcat profile [profileId], or null: one of them, or an app that runs
         * under its UID, is already another Tailcat profile's, which leaves open which computer server.tailcat names for
         * it. Reads the database.
         */
        fun appConflict(context: Context, apps: List<String>, profileId: Long): String? {
            if (apps.isEmpty()) return null
            PackageCache.awaitLoadSync()
            val others = ProfileDatabase.proxyDao.getEntities(ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILCAT)).filter { it.id != profileId }
            for (other in others) {
                val theirs = (other.requireBean() as? TailcatBean)?.apps ?: continue
                val shared = TailcatConfig.sharedApp(apps, theirs, PackageCache.packageMap) ?: continue
                return context.getString(R.string.tailcat_app_conflict, PackageCache.loadLabel(shared), other.displayName())
            }
            return null
        }
    }
}
