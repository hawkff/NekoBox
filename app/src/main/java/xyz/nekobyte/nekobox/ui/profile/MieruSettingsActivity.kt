/*
 *                                                                            *
 * Copyright (C) 2021 by nekohasekai <contact-sagernet@sekai.icu>             *
 *                                                                            *
 * This program is free software: you can redistribute it and/or modify       *
 * it under the terms of the GNU General Public License as published by       *
 * the Free Software Foundation, either version 3 of the License, or          *
 *  (at your option) any later version.                                       *
 *                                                                            *
 * This program is distributed in the hope that it will be useful,            *
 * but WITHOUT ANY WARRANTY; without even the implied warranty of             *
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the              *
 * GNU General Public License for more details.                               *
 *                                                                            *
 * You should have received a copy of the GNU General Public License          *
 * along with this program. If not, see <http://www.gnu.org/licenses/>.       *
 *                                                                            *
 ******************************************************************************/

package xyz.nekobyte.nekobox.ui.profile

import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.mieru.MieruBean
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.numberField
import xyz.nekobyte.nekobox.ui.compose.serverFields
import xyz.nekobyte.nekobox.ui.compose.textField

class MieruSettingsActivity : ProfileEditorActivity<MieruBean>(R.xml.mieru_preferences) {

    override fun createBean() = MieruBean()

    override fun fields(bean: MieruBean) = serverFields(Key.PROFILE_NAME) + listOf(
        textField(Key.SERVER_PROTOCOL, MieruBean::protocol),
        textField(Key.SERVER_USERNAME, MieruBean::username),
        textField(Key.SERVER_PASSWORD, MieruBean::password, secret = true),
        numberField(Key.SERVER_MTU, MieruBean::mtu),
    )

    // The MTU is UDP's.
    override fun shows(key: String, values: Map<String, String>) = key != Key.SERVER_MTU || values[Key.SERVER_PROTOCOL] == "UDP"
}
