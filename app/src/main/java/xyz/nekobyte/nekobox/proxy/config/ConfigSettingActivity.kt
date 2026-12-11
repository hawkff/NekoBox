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
import xyz.nekobyte.nekobox.ui.compose.ProfileField
import xyz.nekobyte.nekobox.ui.compose.textField
import xyz.nekobyte.nekobox.ui.profile.ConfigEditActivity

class ConfigSettingActivity : ProfileEditorActivity<ConfigBean>(R.xml.config_preferences) {

    override fun createBean() = ConfigBean()

    // A configuration holds its outbounds' passwords.
    override fun fields(bean: ConfigBean) = listOf(
        textField(Key.PROFILE_NAME, ConfigBean::name),
        ProfileField<ConfigBean>(OUTBOUND_ONLY, { (it.type == 1).toString() }, { config, text -> config.type = if (text.toBoolean()) 1 else 0 }),
        textField(Key.SERVER_CONFIG, ConfigBean::config, secret = true),
    )

    override fun sentence(values: Map<String, String>): String? = null

    override val customRows = setOf(Key.SERVER_CONFIG)

    // The code editor edits the configuration through the profile store; what it saved comes back into the draft.
    private val editConfig = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        // Taken once the draft shows, also when the editor was rebuilt while the code editor was open.
        if (result.resultCode == RESULT_OK) DataStore.profileCacheStore.getString(Key.SERVER_CONFIG)?.let { config -> afterLoad { edit(Key.SERVER_CONFIG, config) } }
    }

    private fun openConfig() {
        DataStore.profileCacheStore.putString(Key.SERVER_CONFIG, value(Key.SERVER_CONFIG).orEmpty())
        editConfig.launch(Intent(this, ConfigEditActivity::class.java).putExtra("key", Key.SERVER_CONFIG))
    }

    @Composable
    override fun CustomRow(item: SettingItem, values: Map<String, String>) {
        val config = values[Key.SERVER_CONFIG].orEmpty()
        EditorRow(
            item.title,
            if (config.isBlank()) stringResource(androidx.preference.R.string.not_set) else config.split('\n').size.let { pluralStringResource(R.plurals.config_lines, it, it) },
            ::openConfig.takeUnless { saveRunning },
            Modifier.padding(top = 8.dp).testTag(Key.SERVER_CONFIG),
        )
        errorOf(Key.SERVER_CONFIG, values)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }

    private companion object {
        const val OUTBOUND_ONLY = "isOutboundOnly"
    }
}
