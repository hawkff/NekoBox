package xyz.nekobyte.nekobox.proxy.config

import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ui.SettingItem
import xyz.nekobyte.nekobox.ui.compose.EditorRow
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.profile.ConfigEditActivity

class ConfigSettingActivity : ProfileEditorActivity<ConfigBean>() {

    private val isOutboundOnlyKey = "isOutboundOnly"

    override fun createEntity() = ConfigBean()

    override val schema = R.xml.config_preferences

    // A configuration holds its outbounds' passwords.
    override val secrets = setOf(Key.SERVER_CONFIG)

    override fun ConfigBean.init() {
        // CustomBean to input
        DataStore.profileCacheStore.putBoolean(isOutboundOnlyKey, type == 1)
        DataStore.profileName = name!!
        DataStore.serverConfig = config!!
    }

    override fun ConfigBean.serialize() {
        // CustomBean from input
        type = if (DataStore.profileCacheStore.getBoolean(isOutboundOnlyKey, false)) 1 else 0
        name = DataStore.profileName
        config = DataStore.serverConfig
    }

    // The code editor writes into the draft, which the form reads again.
    private val editConfig = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {}

    @Composable
    override fun drawField(item: SettingItem): Boolean {
        if (item.key != Key.SERVER_CONFIG) return false
        val config = text(Key.SERVER_CONFIG)
        EditorRow(
            item.title,
            if (config.isBlank()) stringResource(androidx.preference.R.string.not_set) else config.split('\n').size.let { pluralStringResource(R.plurals.config_lines, it, it) },
            { editConfig.launch(Intent(this, ConfigEditActivity::class.java).putExtra("key", Key.SERVER_CONFIG)) },
            Modifier.padding(top = 8.dp).testTag(Key.SERVER_CONFIG),
        )
        errorOf(Key.SERVER_CONFIG)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        return true
    }
}
