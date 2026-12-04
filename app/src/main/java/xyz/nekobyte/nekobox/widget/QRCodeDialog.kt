package xyz.nekobyte.nekobox.widget

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import com.google.zxing.WriterException
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ktx.runOnLifecycleDispatcher
import xyz.nekobyte.nekobox.ui.ThemedActivity
import java.nio.charset.StandardCharsets
import kotlin.math.roundToInt

class QRCodeDialog() : DialogFragment() {

    companion object {
        private const val KEY_URL = "xyz.nekobyte.nekobox.QRCodeDialog.KEY_URL"
        private const val KEY_NAME = "xyz.nekobyte.nekobox.QRCodeDialog.KEY_NAME"
        private const val KEY_SECURE = "xyz.nekobyte.nekobox.QRCodeDialog.KEY_SECURE"
        private val iso88591 = StandardCharsets.ISO_8859_1.newEncoder()
    }

    // A secure code's link and name, in memory only: arguments go into the saved state.
    private var secret: Pair<String, String>? = null

    /**
     * [secure]: the code grants access, so its window stays out of Recents and screenshots, and the link out of the saved
     * state: a dialog restored without it closes.
     */
    constructor(url: String, displayName: String, secure: Boolean = false) : this() {
        arguments = if (secure) {
            secret = url to displayName
            bundleOf(Pair(KEY_SECURE, true))
        } else {
            bundleOf(Pair(KEY_URL, url), Pair(KEY_NAME, displayName), Pair(KEY_SECURE, false))
        }
    }

    private val secure get() = requireArguments().getBoolean(KEY_SECURE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (secure && secret == null) {
            showsDialog = false
            dismissAllowingStateLoss()
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?) = super.onCreateDialog(savedInstanceState).apply {
        if (secure) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    /**
     * Based on:
     * https://android.googlesource.com/platform/
     packages/apps/Settings/+/0d706f0/src/com/android/settings/wifi/qrcode/QrCodeGenerator.java
     * https://android.googlesource.com/platform/
     packages/apps/Settings/+/8a9ccfd/src/com/android/settings/wifi/dpp/WifiDppQrCodeGeneratorFragment.java#153
     */
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? = try {
        // Restored without its link: it closes (onCreate).
        if (secure && secret == null) return null
        // get display size
        var pixelMin = 0

        try {
            val displayMetrics: DisplayMetrics = requireContext().resources.displayMetrics
            val height: Int = displayMetrics.heightPixels
            val width: Int = displayMetrics.widthPixels
            pixelMin = if (height > width) width else height
            pixelMin = (pixelMin * 0.8).roundToInt()
        } catch (e: Exception) {
        }

        val size = if (pixelMin > 0) pixelMin else resources.getDimensionPixelSize(R.dimen.qrcode_size)

        // draw QR Code
        val (url, displayName) = secret ?: (arguments?.getString(KEY_URL)!! to arguments?.getString(KEY_NAME)!!)

        val hints = mutableMapOf<EncodeHintType, Any>()
        if (!iso88591.canEncode(url)) hints[EncodeHintType.CHARACTER_SET] = StandardCharsets.UTF_8.name()
        LinearLayout(context).apply {
            // Layout
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER

            // QR Code Image View (bitmap filled asynchronously below)
            val imageView = ImageView(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            addView(imageView)

            // Encode + fill the bitmap off the UI thread, then set it on the main thread.
            // Lifecycle-scoped so it does not leak if the dialog is dismissed early.
            runOnLifecycleDispatcher {
                try {
                    val qrBits = MultiFormatWriter().encode(url, BarcodeFormat.QR_CODE, size, size, hints)
                    // setPixels/createBitmap(int[]) expect row-major (y * width + x).
                    val pixels = IntArray(size * size)
                    for (y in 0 until size) {
                        val offset = y * size
                        for (x in 0 until size) {
                            pixels[offset + x] = if (qrBits.get(x, y)) Color.BLACK else Color.WHITE
                        }
                    }
                    val bitmap = Bitmap.createBitmap(pixels, size, size, Bitmap.Config.RGB_565)
                    onMainDispatcher { imageView.setImageBitmap(bitmap) }
                } catch (e: WriterException) {
                    Logs.w(e)
                    onMainDispatcher {
                        (activity as? ThemedActivity)?.snackbar(e.readableMessage)?.show()
                        dismiss()
                    }
                }
            }

            // Text View
            addView(
                TextView(context).apply {
                    gravity = Gravity.CENTER
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    text = displayName
                },
            )
        }
    } catch (e: WriterException) {
        Logs.w(e)
        (activity as? ThemedActivity)?.snackbar(e.readableMessage)?.show()
        dismiss()
        null
    }
}
