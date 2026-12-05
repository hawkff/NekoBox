package xyz.nekobyte.nekobox.ui.profile

import android.annotation.SuppressLint
import android.content.DialogInterface
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.component1
import androidx.activity.result.component2
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.LayoutRes
import androidx.appcompat.app.AlertDialog
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceDataStore
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.parcelize.Parcelize
import xyz.nekobyte.nekobox.*
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.bg.proto.LeaseBusyException
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.preference.OnPreferenceDataStoreChangeListener
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.ktx.*
import xyz.nekobyte.nekobox.ui.AlertDialogFragment
import xyz.nekobyte.nekobox.ui.Empty
import xyz.nekobyte.nekobox.ui.ThemedActivity
import xyz.nekobyte.nekobox.widget.ListListener

@Suppress("UNCHECKED_CAST")
abstract class ProfileSettingsActivity<T : AbstractBean>(
    @LayoutRes resId: Int = R.layout.layout_config_settings,
) : ThemedActivity(resId),
    OnPreferenceDataStoreChangeListener {

    class UnsavedChangesDialogFragment : AlertDialogFragment<Empty, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.unsaved_changes_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                runOnDefaultDispatcher {
                    (requireActivity() as ProfileSettingsActivity<*>).saveAndExit()
                }
            }
            setNegativeButton(R.string.no) { _, _ ->
                requireActivity().finish()
            }
            setNeutralButton(android.R.string.cancel, null)
        }
    }

    @Parcelize
    data class ProfileIdArg(val profileId: Long, val groupId: Long, val tailscaleIdentity: String? = null) : Parcelable
    class DeleteConfirmationDialogFragment : AlertDialogFragment<ProfileIdArg, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.delete_confirm_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                val editor = requireActivity() as ThemedActivity
                val target = arg
                if (target.tailscaleIdentity == null) {
                    runOnDefaultDispatcher {
                        // A Tailscale node that took the id meanwhile is not deleted this way, and may be held by a core.
                        try {
                            ProfileManager.deleteProfile(target.groupId, target.profileId)
                        } catch (e: LeaseBusyException) {
                            Logs.w(e)
                        }
                    }
                    editor.finish()
                    return@setPositiveButton
                }
                // A Tailscale node: the editor closes once it is deleted, else stays open and says why.
                runOnDefaultDispatcher {
                    val refusal = try {
                        if (ProfileManager.deleteProfile(target.groupId, target.profileId, target.tailscaleIdentity)) null else R.string.tailscale_changed_meanwhile
                    } catch (e: LeaseBusyException) {
                        Logs.w(e)
                        R.string.tailscale_node_in_use
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logs.w(e)
                        R.string.tailscale_remove_failed
                    }
                    onMainDispatcher {
                        when {
                            editor.isFinishing || editor.isDestroyed -> Unit
                            refusal == null -> editor.finish()
                            else -> editor.snackbar(refusal).show()
                        }
                    }
                }
            }
            setNegativeButton(R.string.no, null)
        }
    }

    companion object {
        const val EXTRA_PROFILE_ID = "id"

        /** The group a new profile goes to, such as the list open on the Proxies screen; else the import target. */
        const val EXTRA_GROUP_ID = "group"

        /** The name of a first list of proxies, made when the new proxy is saved, so a canceled editor leaves none. */
        const val EXTRA_NEW_PROXY_LIST = "newProxyList"

        private const val DRAFT_STORE = "draftStore"
    }

    abstract fun createEntity(): T
    abstract fun T.init()
    abstract fun T.serialize()

    // The stored profile; a new one has none. onCreate reads it off the main thread, and the menu items that ask for
    // it on the main thread show once it has been read.
    private val storedProfile = lazy { DataStore.editingId.takeIf { it != 0L }?.let { ProfileDatabase.proxyDao.getById(it) } }
    val proxyEntity by storedProfile
    private var canMoveToOtherBasicGroup = false
    private var moveTargetGroups: List<ProxyGroup> = emptyList()

    // Where the profile can move: the other basic groups, when it sits in one.
    private fun readMoveTargets(entity: ProxyEntity) {
        val groups = ProfileDatabase.groupDao.allGroups()
        moveTargetGroups = groups.filter { it.type == GroupType.BASIC && it.id != entity.groupId }
        canMoveToOtherBasicGroup = groups.firstOrNull { it.id == entity.groupId }?.type == GroupType.BASIC && moveTargetGroups.isNotEmpty()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this) {
            if (DataStore.dirty) {
                UnsavedChangesDialogFragment().apply { key() }
                    .show(supportFragmentManager, null)
            } else {
                finish()
            }
        }
        // ViewBinding intentionally not used here: this activity sets its content via the
        // ThemedActivity(@LayoutRes) constructor (contentLayoutId), not by inflating a binding,
        // so the toolbar is resolved with findViewById.
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.profile_config)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_close)
        }

        if (savedInstanceState == null) {
            val editingId = intent.getLongExtra(EXTRA_PROFILE_ID, 0L)
            DataStore.editingId = editingId
            runOnDefaultDispatcher {
                if (editingId == 0L) {
                    DataStore.editingGroup = intent.getLongExtra(EXTRA_GROUP_ID, 0L).takeIf { it > 0L }
                        ?: if (intent.hasExtra(EXTRA_NEW_PROXY_LIST)) 0L else DataStore.selectedGroupForImport()
                    canMoveToOtherBasicGroup = false
                    moveTargetGroups = emptyList()
                    createEntity().applyDefaultValues().init()
                } else {
                    val entity = proxyEntity
                    if (entity == null || !entity.canBuild()) {
                        onMainDispatcher {
                            if (entity != null) {
                                Toast.makeText(
                                    this@ProfileSettingsActivity,
                                    if (entity.isHysteria1()) R.string.hysteria1_retired else R.string.profile_unsupported,
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                            finish()
                        }
                        return@runOnDefaultDispatcher
                    }
                    DataStore.editingGroup = entity.groupId
                    readMoveTargets(entity)
                    (entity.requireBean() as T).init()
                }

                onMainDispatcher {
                    invalidateOptionsMenu()
                    supportFragmentManager.beginTransaction()
                        .replace(R.id.settings, MyPreferenceFragmentCompat())
                        .commit()
                }
            }
        } else if (savedInstanceState.getString(DRAFT_STORE) != DataStore.profileCacheStoreId) {
            // The draft ended with the process that held it, and the form would show and save defaults.
            finish()
        } else {
            // A recreated editor keeps its fields; the stored profile and where it can move are read again.
            runOnDefaultDispatcher {
                proxyEntity?.let(::readMoveTargets)
                onMainDispatcher { invalidateOptionsMenu() }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(DRAFT_STORE, DataStore.profileCacheStoreId)
    }

    open suspend fun saveAndExit() = store(DataStore.editingId, DataStore.editingGroup) { serialize() }

    /**
     * Stores the form and closes: [fill] writes the edited settings into a new bean, or into the stored one, which keeps
     * the rest; [editingId] (0 for a new profile) and [editingGroup] say where.
     */
    protected suspend fun store(editingId: Long, editingGroup: Long, fill: T.() -> Unit) {
        if (editingId == 0L) {
            val group = editingGroup.takeIf { it > 0L }
                ?: GroupManager.createGroup(ProxyGroup(name = intent.getStringExtra(EXTRA_NEW_PROXY_LIST), type = GroupType.PROXIES)).id
            ProfileManager.createProfile(group, createEntity().apply(fill))
        } else {
            if (proxyEntity == null) {
                finish()
                return
            }
            if (proxyEntity!!.id == DataStore.selectedProxy) {
                NekoBox.stopService()
            }
            // Where it left from was measured with the old settings.
            DataStore.forgetProxyExits(listOf(proxyEntity!!.id))
            // The stored row takes the edited settings and keeps the rest: the editor's copy is as old as the editor.
            val edited = (proxyEntity!!.requireBean() as T).apply(fill)
            ProfileManager.updateBean(proxyEntity!!.id, edited)?.let { ProfileManager.postUpdate(it) }
        }
        finish()
    }

    val child by lazy { supportFragmentManager.findFragmentById(R.id.settings) as MyPreferenceFragmentCompat }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.profile_config_menu, menu)
        // These act on the stored profile. A new profile has none until it is saved, and an existing one is read off
        // the main thread first.
        val stored = DataStore.editingId != 0L && storedProfile.isInitialized()
        // Delete waits for the stored profile too: a Tailscale node is deleted only as it was read.
        menu.findItem(R.id.action_delete)?.isVisible = DataStore.editingId == 0L || stored
        menu.findItem(R.id.action_move)?.isVisible = stored && canMoveToOtherBasicGroup
        menu.findItem(R.id.action_create_shortcut)?.isVisible = stored && Build.VERSION.SDK_INT >= 26
        menu.findItem(R.id.action_custom_outbound_json)?.isVisible = stored
        menu.findItem(R.id.action_custom_config_json)?.isVisible = stored
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem) = child.onOptionsItemSelected(item)

    override fun onSupportNavigateUp(): Boolean {
        // Route the action-bar up button through the same back dispatcher so it honors
        // the unsaved-changes guard instead of finishing directly (avoids data loss).
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    override fun onDestroy() {
        DataStore.profileCacheStore.unregisterChangeListener(this)
        super.onDestroy()
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        if (key != Key.PROFILE_DIRTY) {
            DataStore.dirty = true
        }
    }

    abstract fun PreferenceFragmentCompat.createPreferences(savedInstanceState: Bundle?, rootKey: String?)

    open fun PreferenceFragmentCompat.viewCreated(view: View, savedInstanceState: Bundle?) {
    }

    open fun PreferenceFragmentCompat.displayPreferenceDialog(preference: Preference): Boolean = false

    class MyPreferenceFragmentCompat : PreferenceFragmentCompat() {

        var activity: ProfileSettingsActivity<*>? = null

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            preferenceManager.preferenceDataStore = DataStore.profileCacheStore
            try {
                activity = (requireActivity() as ProfileSettingsActivity<*>).apply {
                    createPreferences(savedInstanceState, rootKey)
                }
            } catch (e: Exception) {
                Toast.makeText(
                    NekoBox.application,
                    "Error on createPreferences, please try again.",
                    Toast.LENGTH_SHORT,
                ).show()
                Logs.e(e)
            }
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)

            ViewCompat.setOnApplyWindowInsetsListener(listView, ListListener)

            activity?.apply {
                viewCreated(view, savedInstanceState)
                // A fresh draft starts clean; one the screen kept across a recreation keeps its changes.
                if (savedInstanceState == null) DataStore.dirty = false
                DataStore.profileCacheStore.registerChangeListener(this)
            }
        }

        var callbackCustom: ((String) -> Unit)? = null
        var callbackCustomOutbound: ((String) -> Unit)? = null

        val resultCallbackCustom = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) { (_, _) ->
            callbackCustom?.let { it(DataStore.serverCustom) }
        }

        val resultCallbackCustomOutbound = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) { (_, _) ->
            callbackCustomOutbound?.let { it(DataStore.serverCustomOutbound) }
        }

        @SuppressLint("CheckResult")
        override fun onOptionsItemSelected(item: MenuItem) = when (item.itemId) {
            R.id.action_delete -> {
                if (DataStore.editingId == 0L) {
                    requireActivity().finish()
                } else {
                    // Read here: inside apply below, `activity` would be the dialog's, not yet attached.
                    val tailscaleIdentity = (activity as? ProfileSettingsActivity<*>)?.proxyEntity?.takeIf { it.type == ProxyEntity.TYPE_TAILSCALE }?.uuid
                    DeleteConfirmationDialogFragment().apply {
                        arg(
                            ProfileIdArg(
                                DataStore.editingId,
                                DataStore.editingGroup,
                                tailscaleIdentity,
                            ),
                        )
                        key()
                    }.show(parentFragmentManager, null)
                }
                true
            }

            R.id.action_apply -> {
                runOnDefaultDispatcher {
                    activity?.saveAndExit()
                }
                true
            }

            R.id.action_custom_outbound_json -> {
                activity?.proxyEntity?.apply {
                    val bean = requireBean()
                    DataStore.serverCustomOutbound = bean.customOutboundJson!!
                    callbackCustomOutbound = { bean.customOutboundJson = it }
                    resultCallbackCustomOutbound.launch(
                        Intent(
                            requireContext(),
                            ConfigEditActivity::class.java,
                        ).apply {
                            putExtra("key", Key.SERVER_CUSTOM_OUTBOUND)
                        },
                    )
                }
                true
            }

            R.id.action_custom_config_json -> {
                activity?.proxyEntity?.apply {
                    val bean = requireBean()
                    DataStore.serverCustom = bean.customConfigJson!!
                    callbackCustom = { bean.customConfigJson = it }
                    resultCallbackCustom.launch(
                        Intent(
                            requireContext(),
                            ConfigEditActivity::class.java,
                        ).apply {
                            putExtra("key", Key.SERVER_CUSTOM)
                        },
                    )
                }
                true
            }

            R.id.action_create_shortcut -> {
                val activity = requireActivity() as ProfileSettingsActivity<*>
                val ent = activity.proxyEntity!!
                val shortcut = ShortcutInfoCompat.Builder(activity, "shortcut-profile-${ent.id}")
                    .setShortLabel(ent.displayName())
                    .setLongLabel(ent.displayName())
                    .setIcon(
                        IconCompat.createWithResource(
                            activity,
                            R.drawable.ic_qu_shadowsocks_launcher,
                        ),
                    ).setIntent(
                        Intent(
                            context,
                            QuickToggleShortcut::class.java,
                        ).apply {
                            action = Intent.ACTION_MAIN
                            putExtra("profile", ent.id)
                        },
                    ).build()
                ShortcutManagerCompat.requestPinShortcut(activity, shortcut, null)
            }

            R.id.action_move -> {
                val activity = requireActivity() as ProfileSettingsActivity<*>
                val ent = activity.proxyEntity!!
                val groups = activity.moveTargetGroups
                if (groups.isNotEmpty()) {
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(R.string.move)
                        .setItems(groups.map { it.displayName() }.toTypedArray()) { _, which ->
                            val group = groups[which]
                            runOnDefaultDispatcher {
                                val oldGroupId = ent.groupId
                                ent.groupId = group.id
                                // Only the group is stored: the editor's copy of the row is as old as the editor.
                                ProfileDatabase.proxyDao.updateGroup(ent.id, group.id)
                                ProfileManager.postUpdate(ent)
                                GroupManager.postUpdate(oldGroupId) // reload
                                GroupManager.postUpdate(group.id)
                                DataStore.editingGroup = group.id // post switch animation
                                runOnMainDispatcher {
                                    activity.finish()
                                }
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
                true
            }

            else -> false
        }

        override fun onDisplayPreferenceDialog(preference: Preference) {
            activity?.apply {
                if (displayPreferenceDialog(preference)) return
            }
            super.onDisplayPreferenceDialog(preference)
        }
    }

    object PasswordSummaryProvider : Preference.SummaryProvider<EditTextPreference> {

        override fun provideSummary(preference: EditTextPreference): CharSequence {
            val text = preference.text
            return if (text.isNullOrBlank()) {
                preference.context.getString(androidx.preference.R.string.not_set)
            } else {
                "\u2022".repeat(text.length)
            }
        }
    }
}
