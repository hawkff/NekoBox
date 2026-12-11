package xyz.nekobyte.nekobox.ui.profile

import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.ssh.SSHBean
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.numberField
import xyz.nekobyte.nekobox.ui.compose.serverFields
import xyz.nekobyte.nekobox.ui.compose.textField

class SSHSettingsActivity : ProfileEditorActivity<SSHBean>(R.xml.ssh_preferences) {

    override fun createBean() = SSHBean()

    override fun fields(bean: SSHBean) = serverFields(Key.PROFILE_NAME) + listOf(
        textField(Key.SERVER_USERNAME, SSHBean::username),
        numberField(Key.SERVER_AUTH_TYPE, SSHBean::authType),
        textField(Key.SERVER_PASSWORD, SSHBean::password, secret = true),
        textField(Key.SERVER_PRIVATE_KEY, SSHBean::privateKey, secret = true, lines = 3),
        textField(Key.SERVER_PASSWORD1, SSHBean::privateKeyPassphrase, secret = true),
        textField(Key.SERVER_CERTIFICATES, SSHBean::publicKey, lines = 2),
    )

    // The password for password sign-in, the key and its passphrase for key sign-in.
    override fun shows(key: String, values: Map<String, String>) = when (key) {
        Key.SERVER_PASSWORD -> values[Key.SERVER_AUTH_TYPE] == SSHBean.AUTH_TYPE_PASSWORD.toString()
        Key.SERVER_PRIVATE_KEY, Key.SERVER_PASSWORD1 -> values[Key.SERVER_AUTH_TYPE] == SSHBean.AUTH_TYPE_PRIVATE_KEY.toString()
        else -> true
    }
}
