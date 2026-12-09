package xyz.nekobyte.nekobox.ui

import android.content.pm.ApplicationInfo
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import xyz.nekobyte.nekobox.ui.compose.AppPicker
import xyz.nekobyte.nekobox.ui.compose.AppSelection
import xyz.nekobyte.nekobox.ui.compose.ListedApp

/** The app list of Split tunneling and the pickers, two apps of five chosen (they sort first). */
class AppPickerScreenshotTest : PaletteScreenshots("app-picker", "Split tunneling") {
    @Composable
    override fun Content(padding: PaddingValues) {
        val selection = remember { AppSelection({ "com.example.mail\ncom.example.browser" }) {}.apply { loaded(APPS) } }
        AppPicker(selection, appsOnly = false, showSystemAtFirst = true, contentPadding = padding)
    }

    private companion object {
        val APPS = listOf("Browser" to "com.example.browser", "Chat" to "com.example.chat", "Mail" to "com.example.mail", "Maps" to "com.example.maps", "Music" to "com.example.music")
            .mapIndexed { index, (name, packageName) ->
                ListedApp(
                    ApplicationInfo().apply {
                        this.packageName = packageName
                        uid = 10_100 + index
                    },
                    name,
                )
            }
    }
}
