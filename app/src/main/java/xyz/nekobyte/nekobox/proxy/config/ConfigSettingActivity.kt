package xyz.nekobyte.nekobox.proxy.config

import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.NativeXray
import xyz.nekobyte.nekobox.fmt.validTunnelProfile
import xyz.nekobyte.nekobox.ui.SettingItem
import xyz.nekobyte.nekobox.ui.compose.ChoiceDialog
import xyz.nekobyte.nekobox.ui.compose.ChoiceRow
import xyz.nekobyte.nekobox.ui.compose.EditorNote
import xyz.nekobyte.nekobox.ui.compose.EditorRow
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.numberField
import xyz.nekobyte.nekobox.ui.compose.textField
import xyz.nekobyte.nekobox.ui.profile.ConfigEditActivity

class ConfigSettingActivity : ProfileEditorActivity<ConfigBean>(R.xml.config_preferences) {

    override fun createBean() = ConfigBean()

    // A configuration holds its outbounds' passwords.
    override fun fields(bean: ConfigBean) = listOf(
        textField(Key.PROFILE_NAME, ConfigBean::name),
        numberField(CONFIG_KIND, ConfigBean::type),
        textField(Key.SERVER_CONFIG, ConfigBean::config, secret = true),
    )

    override fun sentence(values: Map<String, String>): String? = null

    override fun beanProblem(bean: ConfigBean): String? {
        val text = bean.config.orEmpty()
        when (bean.type) {
            1 -> if (!validTunnelProfile(text, bean.customOutboundJson)) return getString(R.string.client_endpoint_invalid)
            2 -> return NativeXray.problem(text)
        }
        return null
    }

    override val customRows = setOf(Key.SERVER_CONFIG)

    // The code editor edits the configuration through the profile store; what it saved comes back into the draft.
    private val editConfig = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        // Taken once the draft shows, also when the editor was rebuilt while the code editor was open.
        if (result.resultCode == RESULT_OK) DataStore.profileCacheStore.getString(Key.SERVER_CONFIG)?.let { config -> afterLoad { edit(Key.SERVER_CONFIG, config) } }
    }

    private fun openConfig() {
        DataStore.profileCacheStore.putString(Key.SERVER_CONFIG, value(Key.SERVER_CONFIG).orEmpty())
        editConfig.launch(
            Intent(this, ConfigEditActivity::class.java)
                .putExtra("key", Key.SERVER_CONFIG)
                .putExtra(ConfigEditActivity.EXTRA_NATIVE_XRAY, value(CONFIG_KIND) == "2"),
        )
    }

    @Composable
    override fun CustomRow(item: SettingItem, values: Map<String, String>) {
        val config = values[Key.SERVER_CONFIG].orEmpty()
        if (values[CONFIG_KIND] == "2") {
            EditorNote(stringResource(R.string.native_xray_summary))
            EditorNote(stringResource(R.string.protocol_template_xray_exclusions))
        }
        EditorRow(
            item.title,
            if (config.isBlank()) stringResource(R.string.not_set) else config.split('\n').size.let { pluralStringResource(R.plurals.config_lines, it, it) },
            ::openConfig.takeUnless { saveRunning },
            Modifier.padding(top = 8.dp).testTag(Key.SERVER_CONFIG),
        )
        errorOf(Key.SERVER_CONFIG, values)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        if (config.isBlank()) TemplatePicker()
    }

    @Composable
    private fun TemplatePicker() {
        var open by rememberSaveable { mutableStateOf(false) }
        val title = stringResource(R.string.protocol_template)
        EditorRow(title, stringResource(R.string.protocol_template_summary), { open = true }.takeUnless { saveRunning })
        if (!open) return
        val rows = ProtocolTemplate.entries.map {
            when (it) {
                ProtocolTemplate.OPENVPN -> ChoiceRow(stringResource(R.string.protocol_template_openvpn))
                ProtocolTemplate.OPENCONNECT -> ChoiceRow(it.title, "Fortinet, Pulse, F5")
                else -> ChoiceRow(it.title)
            }
        }
        ChoiceDialog(title, rows, -1, { open = false }) { index ->
            if (saveRunning || value(Key.SERVER_CONFIG)?.isBlank() != true) return@ChoiceDialog
            val template = ProtocolTemplate.entries[index]
            edit(CONFIG_KIND, template.kind.toString())
            edit(Key.SERVER_CONFIG, template.json)
            openConfig()
        }
    }

    private companion object {
        const val CONFIG_KIND = "configKind"
    }
}
