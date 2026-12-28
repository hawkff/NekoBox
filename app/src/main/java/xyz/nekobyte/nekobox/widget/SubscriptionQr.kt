package xyz.nekobyte.nekobox.widget

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.withClip
import androidx.core.graphics.withTranslation
import androidx.core.os.bundleOf
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.WriterException
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.launch
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.databinding.LayoutSubscriptionQrBinding
import xyz.nekobyte.nekobox.ktx.EaseOut
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.animationsOn
import xyz.nekobyte.nekobox.ktx.onDefaultDispatcher
import xyz.nekobyte.nekobox.ktx.readableMessage
import java.nio.charset.StandardCharsets
import kotlin.math.ceil
import kotlin.math.min

/** A subscription's link as it shares: the provider's own http(s) address, which any client imports. */
fun ProxyGroup.subscriptionLink(): String? = subscription?.link?.trim()?.takeIf {
    type == GroupType.SUBSCRIPTION && (it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true))
}

/**
 * The subscription QR card's own colors, on every palette, as the black hole keeps its own. The code itself stays dark
 * modules on a light ground with its full quiet zone, the way every scanner reads a QR code.
 */
internal object NeonQr {
    const val PANEL = 0xFF07070C.toInt()
    const val CYAN = 0xFF00F0FF.toInt()
    const val MAGENTA = 0xFFFF2A6D.toInt()
    const val YELLOW = 0xFFFCEE0A.toInt()
    const val INK = 0xFF0A0A0F.toInt()

    /** The code of [text], one cell a module, with the standard four-module quiet zone. */
    fun encode(text: String): BitMatrix {
        val hints = mutableMapOf<EncodeHintType, Any>(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 4)
        if (!StandardCharsets.ISO_8859_1.newEncoder().canEncode(text)) hints[EncodeHintType.CHARACTER_SET] = StandardCharsets.UTF_8.name()
        return QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
    }

    /** The pixels of [code], [scale] to a module, row by row: ink modules on yellow. */
    fun pixels(code: BitMatrix, scale: Int = 1): IntArray {
        val side = code.width * scale
        return IntArray(side * side) { index -> if (code[index % side / scale, index / side / scale]) INK else YELLOW }
    }

    /** The code of [text] as a bitmap, a pixel a module; throws [WriterException] when it does not fit in a QR code. */
    fun render(text: String): Bitmap {
        val code = encode(text)
        return Bitmap.createBitmap(pixels(code), code.width, code.height, Bitmap.Config.ARGB_8888)
    }
}

/** The card: a panel with cut corners, faint scanlines and a neon border split into cyan and magenta. */
class CyberCard @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {
    private val density = resources.displayMetrics.density
    private val outline = Path()
    private val shifted = Path()
    private val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = NeonQr.PANEL }
    private val lines = Paint().apply {
        color = Color.WHITE
        alpha = 12
        strokeWidth = density
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    init {
        setWillNotDraw(false)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // The border's glow needs room inside the view; the content's padding keeps clear of it.
        val edge = 6 * density
        val cut = 18 * density
        val right = w - edge
        val bottom = h - edge
        outline.reset()
        outline.moveTo(edge + cut, edge)
        outline.lineTo(right, edge)
        outline.lineTo(right, bottom - cut)
        outline.lineTo(right - cut, bottom)
        outline.lineTo(edge, bottom)
        outline.lineTo(edge, edge + cut)
        outline.close()
        shifted.set(outline)
        shifted.offset(2 * density, 2 * density)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawPath(outline, panel)
        // Measured here: inside withClip, density and width would be the canvas's own.
        val step = 4 * density
        val right = width.toFloat()
        val bottom = height.toFloat()
        canvas.withClip(outline) {
            var y = step
            while (y < bottom) {
                drawLine(0f, y, right, y, lines)
                y += step
            }
        }
        // The magenta copy sits off the cyan line, as a glitch splits a picture's colors.
        stroke.color = NeonQr.MAGENTA
        stroke.alpha = 200
        stroke.strokeWidth = 1.5f * density
        canvas.drawPath(shifted, stroke)
        // Neon: wide faint lines under a bright thin one.
        stroke.color = NeonQr.CYAN
        for ((width, alpha) in listOf(9f to 18, 5f to 40, 2.5f to 110, 1.5f to 255)) {
            stroke.strokeWidth = width * density
            stroke.alpha = alpha
            canvas.drawPath(outline, stroke)
        }
    }
}

/** A title split into magenta and cyan behind its own color, by [split] pixels each way. */
class GlitchText @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : AppCompatTextView(context, attrs) {
    private val copies = listOf(PorterDuffColorFilter(NeonQr.MAGENTA, PorterDuff.Mode.SRC_IN) to -1f, PorterDuffColorFilter(NeonQr.CYAN, PorterDuff.Mode.SRC_IN) to 1f)

    var split = 2 * resources.displayMetrics.density
        set(value) {
            field = value
            invalidate()
        }

    internal val openingSplit = split * 5

    init {
        // Wrap-content clips the outside letters of both copies without room for the widest split.
        val inset = ceil(openingSplit).toInt()
        setPadding(inset, paddingTop, inset, paddingBottom)
    }

    override fun onDraw(canvas: Canvas) {
        val text = layout
        if (text != null && split != 0f) {
            // Color glyphs too, emoji among them, take each copy's color whole.
            val filter = paint.colorFilter
            for ((tint, side) in copies) {
                paint.colorFilter = tint
                canvas.withTranslation(compoundPaddingLeft + side * split, extendedPaddingTop.toFloat()) { text.draw(this) }
            }
            paint.colorFilter = filter
        }
        super.onDraw(canvas)
    }
}

/** The QR code, ink on yellow and sharp to the pixel, framed by cyan corner marks. */
class NeonQrView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val maxSide = (280 * density).toInt()

    // The corner marks keep 10 dp around the yellow square.
    private val gap = (10 * density).toInt()
    private var code: Bitmap? = null
    private val ground = Paint().apply { color = NeonQr.YELLOW }
    private val sharp = Paint().apply { isFilterBitmap = false }
    private val smooth = Paint().apply { isFilterBitmap = true }
    private val marks = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = NeonQr.CYAN
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        strokeCap = Paint.Cap.SQUARE
    }
    private val target = Rect()

    /** Shows [code], a QR code a pixel a module ([NeonQr.render]). */
    fun show(code: Bitmap) {
        this.code = code
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val byWidth = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) maxSide else min(MeasureSpec.getSize(widthMeasureSpec), maxSide)
        // Half the window's height, so the name and the warning fit beside it in landscape and split screen too; the card
        // scrolls when they still do not.
        val byHeight = (resources.configuration.screenHeightDp * density / 2).toInt()
        // Never under two pixels a module, which a camera struggles with, while the width allows it.
        val least = min(byWidth, (code?.width ?: 0) * 2 + 2 * gap)
        val side = maxOf(min(byWidth, byHeight), least)
        setMeasuredDimension(side, side)
    }

    override fun onDraw(canvas: Canvas) {
        val code = code ?: return
        val side = width - 2 * gap
        canvas.drawRect(gap.toFloat(), gap.toFloat(), (gap + side).toFloat(), (gap + side).toFloat(), ground)
        // Whole pixels a module, so every module keeps one size; what is left stays yellow around it.
        // shortcut: a code with more modules than the card is wide in pixels (a link of over a kilobyte on a 120 dpi
        // phone) is shrunk smoothly and may not scan; show the link to copy instead if a provider ever sends such links.
        val module = side / code.width
        val drawn = if (module > 0) module * code.width else side
        val start = gap + (side - drawn) / 2
        target.set(start, start, start + drawn, start + drawn)
        canvas.drawBitmap(code, null, target, if (module > 0) sharp else smooth)
        val inset = 4 * density
        val arm = 20 * density
        val near = gap - inset
        val far = gap + side + inset
        for ((x, dx) in listOf(near to 1, far to -1)) {
            for ((y, dy) in listOf(near to 1, far to -1)) {
                canvas.drawLine(x, y, x + dx * arm, y, marks)
                canvas.drawLine(x, y, x, y + dy * arm, marks)
            }
        }
    }
}

/**
 * A subscription's link as a QR code on its cyberpunk card, for another device or person to scan: whoever does gets
 * the subscription, which the card says.
 */
class SubscriptionQrDialog() : DialogFragment() {
    // The group's id, not its link: the arguments go into saved state, and the link can carry the provider's access token.
    constructor(groupId: Long, name: String) : this() {
        arguments = bundleOf(KEY_GROUP to groupId, KEY_NAME to name)
    }

    // Read from the stored group when the card shows, and kept in memory only.
    private var link: String? = null
    private var binding: LayoutSubscriptionQrBinding? = null
    private var shown = false
    private var opening: AnimatorSet? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        val name = requireArguments().getString(KEY_NAME).orEmpty()
        val binding = LayoutSubscriptionQrBinding.inflate(inflater, container, false)
        binding.name.text = name
        binding.code.contentDescription = getString(R.string.subscription_qr_description, name)
        // A tap copies the link, marked sensitive: whoever has it can use the subscription. Off until the link is read.
        binding.code.isEnabled = false
        binding.code.setOnClickListener {
            val copied = NekoBox.trySetPrimaryClip(link ?: return@setOnClickListener, sensitive = true)
            // Android 13 and later confirm a copy themselves; a toast shows above the dialog's dim, where a snackbar would not.
            if (!copied || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                Toast.makeText(requireContext(), if (copied) R.string.subscription_link_copied else R.string.copy_failed, Toast.LENGTH_SHORT).show()
            }
        }
        ViewCompat.setAccessibilityDelegate(binding.code, CopyLinkButton)
        this.binding = binding
        shown = savedInstanceState != null
        return binding.root
    }

    // The code is made off the main thread, as a long link takes a moment, while the card switches on. A group gone or
    // without a link to share meanwhile closes the card.
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val groupId = requireArguments().getLong(KEY_GROUP)
        viewLifecycleOwner.lifecycleScope.launch {
            val link = onDefaultDispatcher { ProfileDatabase.groupDao.getById(groupId)?.subscriptionLink() } ?: return@launch dismissAllowingStateLoss()
            this@SubscriptionQrDialog.link = link
            binding?.code?.isEnabled = true
            val code = try {
                onDefaultDispatcher { NeonQr.render(link) }
            } catch (e: WriterException) {
                Logs.w(e)
                // A toast, not a snackbar: the screen behind may be holding an Undo.
                Toast.makeText(requireContext(), e.readableMessage, Toast.LENGTH_LONG).show()
                dismissAllowingStateLoss()
                return@launch
            }
            binding?.code?.show(code)
        }
    }

    override fun onStart() {
        super.onStart()
        val dialog = dialog ?: return
        dialog.setTitle(requireArguments().getString(KEY_NAME))
        dialog.window?.apply {
            setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
            val margin = (24 * resources.displayMetrics.density).toInt()
            val width = min(resources.displayMetrics.widthPixels - 2 * margin, (360 * resources.displayMetrics.density).toInt())
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        if (!shown) powerOn()
        shown = true
    }

    // The card switches on as an old screen does: a bright line widens, then opens to the card's height, and the
    // title's colors settle. The opening keeps Material's standard curve: an exponential one would be done before the
    // first frames show it.
    private fun powerOn() {
        val binding = binding ?: return
        if (!requireContext().animationsOn()) return
        val card = binding.root
        val settled = binding.name.split
        val line = 0.02f
        card.scaleX = 0.4f
        card.scaleY = line
        card.alpha = 0f
        binding.name.split = binding.name.openingSplit
        opening = AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(card, View.ALPHA, 0f, 1f).setDuration(60),
                ObjectAnimator.ofFloat(card, View.SCALE_X, 0.4f, 1f).setDuration(110).apply { interpolator = EaseOut },
                ObjectAnimator.ofFloat(card, View.SCALE_Y, line, 1f).apply {
                    startDelay = 90
                    duration = 240
                    interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
                },
                ValueAnimator.ofFloat(binding.name.openingSplit, settled).apply {
                    startDelay = 200
                    duration = 420
                    interpolator = EaseOut
                    addUpdateListener { binding.name.split = it.animatedValue as Float }
                },
            )
            start()
        }
    }

    override fun onStop() {
        opening?.end()
        opening = null
        super.onStop()
    }

    override fun onDestroyView() {
        binding = null
        super.onDestroyView()
    }

    private companion object {
        const val KEY_GROUP = "group"
        const val KEY_NAME = "name"
    }

    /** A screen reader hears the code as a button that copies the link. */
    private object CopyLinkButton : AccessibilityDelegateCompat() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = Button::class.java.name
            if (host.isEnabled) info.addAction(AccessibilityActionCompat(AccessibilityNodeInfoCompat.ACTION_CLICK, host.context.getString(R.string.subscription_qr_copy)))
        }
    }
}
