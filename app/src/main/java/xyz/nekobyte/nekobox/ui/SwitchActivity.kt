package xyz.nekobyte.nekobox.ui

import android.os.Bundle
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher

class SwitchActivity :
    ThemedActivity(R.layout.layout_empty),
    ConfigurationFragment.SelectCallback {

    override val isDialog = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        supportFragmentManager.beginTransaction()
            .replace(
                R.id.fragment_holder,
                ConfigurationFragment(true, null, R.string.action_switch),
            )
            .commitAllowingStateLoss()
    }

    // A pick here becomes the selected profile, which a Tailcat profile never is.
    override fun offers(profile: ProxyEntity) = profile.isSelectable()

    override fun returnProfile(profileId: Long) {
        val old = DataStore.selectedProxy
        DataStore.selectedProxy = profileId
        runOnDefaultDispatcher {
            // A pick here counts for its list's Recent, which the updates below show.
            ProfileDatabase.proxyDao.getById(profileId)?.let { DataStore.rememberPick(it.groupId, it.id) }
            ProfileManager.postUpdate(old, true)
            ProfileManager.postUpdate(profileId, true)
        }
        // Carry the freshly-selected id in the reload IPC so :bg uses it authoritatively rather
        // than re-reading selectedProxy from the DB before the async write-through commit lands.
        NekoBox.reloadService(profileId)
        finish()
    }
}
