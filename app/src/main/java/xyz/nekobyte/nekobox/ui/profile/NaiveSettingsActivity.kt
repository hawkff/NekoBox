package xyz.nekobyte.nekobox.ui.profile

import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.naive.NaiveBean
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.ProfileField
import xyz.nekobyte.nekobox.ui.compose.numberField
import xyz.nekobyte.nekobox.ui.compose.serverFields
import xyz.nekobyte.nekobox.ui.compose.switchField
import xyz.nekobyte.nekobox.ui.compose.textField

class NaiveSettingsActivity : ProfileEditorActivity<NaiveBean>(R.xml.naive_preferences) {

    override fun createBean() = NaiveBean()

    override fun fields(bean: NaiveBean) = serverFields(Key.PROFILE_NAME) + listOf(
        textField(Key.SERVER_USERNAME, NaiveBean::username),
        textField(Key.SERVER_PASSWORD, NaiveBean::password, secret = true),
        textField(Key.SERVER_PROTOCOL, NaiveBean::proto),
        // One header per line, with Unix line ends; one can carry a credential.
        ProfileField<NaiveBean>(Key.SERVER_HEADERS, { it.extraHeaders.orEmpty() }, { bean, text -> bean.extraHeaders = text.replace("\r\n", "\n") }, secret = true, lines = 2),
        textField(Key.SERVER_SNI, NaiveBean::sni),
        textField(Key.SERVER_CERTIFICATES, NaiveBean::certificates, lines = 2),
        numberField(Key.SERVER_INSECURE_CONCURRENCY, NaiveBean::insecureConcurrency),
        switchField("sUoT", NaiveBean::sUoT),
    )
}
