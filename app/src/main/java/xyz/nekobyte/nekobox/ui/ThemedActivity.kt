package xyz.nekobyte.nekobox.ui

import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.WindowCompat
import com.google.android.material.snackbar.Snackbar
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.getColorAttr
import xyz.nekobyte.nekobox.utils.Theme
import xyz.nekobyte.nekobox.widget.glass.Glass

abstract class ThemedActivity : AppCompatActivity {
    constructor() : super()
    constructor(contentLayoutId: Int) : super(contentLayoutId)

    var uiMode = 0
    open val isDialog = false

    override fun onCreate(savedInstanceState: Bundle?) {
        applyTheme()
        Theme.applyNightTheme()

        super.onCreate(savedInstanceState)

        uiMode = resources.configuration.uiMode
        // Glass bends the canvas behind it, so with glass on the window draws the palette's canvas color.
        if (Glass.enabled && !isDialog) window.setBackgroundDrawable(Glass.canvasColor(this).toDrawable())

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowCompat.setDecorFitsSystemWindows(window, false)

            val insetController = WindowCompat.getInsetsController(window, window.decorView)
            insetController.isAppearanceLightNavigationBars = !Theme.usingNightMode()
            // The transparent status bar sits over the app bar, or with glass over the canvas: dark
            // icons whenever white would not read there (the same 3:1 floor the light-primary palettes use).
            val behind = if (Glass.enabled) Glass.canvasColor(this) else getColorAttr(R.attr.appBarBackgroundColor)
            insetController.isAppearanceLightStatusBars =
                Color.alpha(behind) == 0xFF && ColorUtils.calculateContrast(Color.WHITE, behind) < 3.0
        }
    }

    // AppCompat applies a night-mode change in place (these activities handle uiMode) by re-applying
    // the bare base theme, which drops the palette layered over it.
    override fun onNightModeChanged(mode: Int) {
        super.onNightModeChanged(mode)
        applyTheme()
    }

    private fun applyTheme() {
        if (isDialog) Theme.applyDialog(this) else Theme.apply(this)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)

        if (newConfig.uiMode != uiMode) {
            uiMode = newConfig.uiMode
            ActivityCompat.recreate(this)
        }
    }

    fun snackbar(@StringRes resId: Int): Snackbar = snackbar("").setText(resId)
    fun snackbar(text: CharSequence): Snackbar = snackbarInternal(text).apply {
        view.findViewById<TextView>(com.google.android.material.R.id.snackbar_text).apply {
            // findViewById (not ViewBinding): snackbar_text is owned by the Material library's
            // internal Snackbar layout, not by an app layout binding.
            maxLines = 10
        }
    }

    // Over the screen's content, unless the screen has a layout of its own to place it in: the pickers host Home's
    // lists, whose rows copy links and say so.
    internal open fun snackbarInternal(text: CharSequence): Snackbar = Snackbar.make(findViewById(android.R.id.content), text, Snackbar.LENGTH_LONG)
}
