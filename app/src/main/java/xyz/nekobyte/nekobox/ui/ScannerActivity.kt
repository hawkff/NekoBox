package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutManager
import android.graphics.ImageDecoder
import android.os.Build
import android.os.Bundle
import android.util.Size
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.launch
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.group.ImportPreview
import xyz.nekobyte.nekobox.group.ImportReport
import xyz.nekobyte.nekobox.group.ParsedContent
import xyz.nekobyte.nekobox.group.RawUpdater
import xyz.nekobyte.nekobox.ktx.*
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import androidx.annotation.OptIn as AndroidXOptIn
import androidx.compose.ui.geometry.Size as Area

class ScannerActivity : ThemedActivity() {

    private lateinit var preview: PreviewView
    private lateinit var cameraExecutor: ExecutorService
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: androidx.camera.core.Camera? = null
    private var torchOn by mutableStateOf(false)

    // Shown once the camera runs and has a flash unit.
    private var hasFlash by mutableStateOf(false)

    // Bundled ML Kit barcode scanner restricted to QR for speed; works fully offline.
    private val barcodeScanner = CloseOnceHolder<BarcodeScanner> {
        BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .build(),
        )
    }

    private val finished = AtomicBoolean(false)
    private val importedN = AtomicInteger(0)

    @VisibleForTesting
    internal val importedTailcat = AtomicBoolean(false)

    // A Tailcat profile is looked after on its own screen. Opened once every picked image is read (MainActivity's start
    // ends this activity), and only while the scanner is still in front: one closed meanwhile has saved the profile and
    // opens nothing.
    @VisibleForTesting
    internal fun finishImport() {
        if (importedTailcat.get() && !isFinishing && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            startActivity(Intent(this, MainActivity::class.java).setAction(TailcatFragment.ACTION_OPEN))
        }
        finish()
    }

    private val requestCamera = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) startCamera() else finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        deferredSubscriptions = ViewModelProvider(this)[DeferredSubscriptions::class.java].links

        if (Build.VERSION.SDK_INT >= 25) getSystemService<ShortcutManager>()!!.reportShortcutUsed("scan")
        preview = PreviewView(this)
        setContent {
            NekoTheme {
                NekoScaffold(
                    stringResource(R.string.add_profile_methods_scan_qr_code),
                    {},
                    0.dp,
                    onUp = ::finish,
                    upIcon = R.drawable.ic_close,
                    upDescription = stringResource(R.string.close),
                    liveGlass = false,
                    actions = { glass -> BarButton(R.drawable.ic_image, stringResource(R.string.action_import_file), { importCodeFile.launch("image/*") }, glass = glass) },
                ) { padding ->
                    Box(Modifier.fillMaxSize().testTag(SCANNER)) {
                        AndroidView({ preview }, Modifier.fillMaxSize())
                        Viewfinder()
                        Text(
                            stringResource(R.string.scan_qr_hint),
                            Modifier.align(Alignment.TopCenter).padding(top = padding.calculateTopPadding() + 64.dp).background(Color(0x66000000)).padding(horizontal = 16.dp, vertical = 8.dp),
                            Color.White,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (hasFlash) {
                            FloatingActionButton(::toggleTorch, Modifier.align(Alignment.BottomCenter).padding(bottom = padding.calculateBottomPadding() + 48.dp)) {
                                Icon(
                                    painterResource(if (torchOn) R.drawable.ic_flash_on else R.drawable.ic_flash_off),
                                    // Says what a tap will do.
                                    stringResource(if (torchOn) R.string.scan_torch_turn_off else R.string.scan_torch_turn_on),
                                )
                            }
                        }
                    }
                }
            }
        }

        cameraExecutor = Executors.newSingleThreadExecutor()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestCamera.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = try {
                future.get()
            } catch (e: Exception) {
                Logs.w(e)
                Toast.makeText(app, e.readableMessage, Toast.LENGTH_LONG).show()
                finish()
                return@addListener
            }
            cameraProvider = provider

            val preview = Preview.Builder().build().also {
                it.surfaceProvider = preview.surfaceProvider
            }

            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1280, 720),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                    ),
                )
                .build()

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { it.setAnalyzer(cameraExecutor, ::analyze) }

            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis,
                )
                hasFlash = camera?.cameraInfo?.hasFlashUnit() == true
            } catch (e: Exception) {
                Logs.w(e)
                Toast.makeText(app, e.readableMessage, Toast.LENGTH_LONG).show()
                finish()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @AndroidXOptIn(ExperimentalGetImage::class)
    private fun analyze(imageProxy: ImageProxy) {
        val mediaImage = imageProxy.image
        if (mediaImage == null || finished.get()) {
            imageProxy.close()
            return
        }
        val scanner = barcodeScanner.get() ?: return imageProxy.close()
        val input = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
        scanner.process(input)
            .addOnSuccessListener { barcodes ->
                val text = barcodes.firstOrNull { !it.rawValue.isNullOrBlank() }?.rawValue
                // A result that lands after onStop (closed or recreated scanner) must not import unseen.
                if (text != null && lifecycle.currentState >= Lifecycle.State.STARTED && !finished.getAndSet(true)) {
                    // First successful scan wins: its profiles go to the import preview, and a code without any ends
                    // the scanner.
                    runOnDefaultDispatcher {
                        val found = parsed(text)
                        if (found == null) onMainDispatcher { finishImport() } else review(found.proxies, ImportPreview.of(found))
                    }
                }
            }
            .addOnFailureListener { Logs.w(it) }
            .addOnCompleteListener { imageProxy.close() }
    }

    private fun toggleTorch() {
        val cam = camera ?: return
        if (cam.cameraInfo.hasFlashUnit() != true) return
        torchOn = !torchOn
        cam.cameraControl.enableTorch(torchOn)
    }

    private val importCodeFile = registerForActivityResult(
        ActivityResultContracts.GetMultipleContents(),
    ) { uris ->
        // The picked codes take the scanner's one preview: the camera does not open another meanwhile.
        if (uris.isEmpty() || finished.getAndSet(true)) return@registerForActivityResult
        runOnDefaultDispatcher {
            var foundQr = false
            val found = mutableListOf<AbstractBean>()
            // What every picked code's parse kept and dropped, as one summary.
            var preview: ImportPreview? = null
            try {
                uris.forEachTry { uri ->
                    val bitmap = decodeBoundedBitmap(uri)
                    val barcodes = try {
                        // Null once the screen is destroyed: stop without creating a client nobody closes.
                        val scanner = barcodeScanner.get() ?: return@runOnDefaultDispatcher
                        com.google.android.gms.tasks.Tasks.await(
                            scanner.process(InputImage.fromBitmap(bitmap, 0)),
                        )
                    } finally {
                        bitmap.recycle()
                    }
                    val text = barcodes.firstOrNull { !it.rawValue.isNullOrBlank() }?.rawValue
                    if (text != null) {
                        foundQr = true
                        parsed(text, deferSubscription = true)?.let {
                            found += it.proxies
                            preview = preview?.plus(ImportPreview.of(it)) ?: ImportPreview.of(it)
                        }
                    }
                }
                if (!foundQr) {
                    onMainDispatcher {
                        Toast.makeText(app, R.string.scan_no_qr_found, Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                Logs.w(e)
                onMainDispatcher {
                    Toast.makeText(app, e.readableMessage, Toast.LENGTH_LONG).show()
                }
            }
            // Every picked code's profiles in one preview, then a picked subscription; without profiles, the camera scans
            // again.
            if (found.isNotEmpty()) {
                review(found, preview)
            } else {
                finished.set(false)
                onMainDispatcher { if (openDeferredSubscriptions()) finish() }
            }
        }
    }

    /**
     * Decode a user-selected image bounded to [MAX_IMPORT_DIMEN] on its longer edge.
     * Arbitrary gallery images can be huge; decoding at full resolution risks an OOM
     * before any exception handler runs. ML Kit detects QR codes fine at this size.
     */
    private fun decodeBoundedBitmap(uri: android.net.Uri): android.graphics.Bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        ImageDecoder.decodeBitmap(
            ImageDecoder.createSource(contentResolver, uri),
        ) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = true
            val longer = maxOf(info.size.width, info.size.height)
            if (longer > MAX_IMPORT_DIMEN) {
                val scale = MAX_IMPORT_DIMEN.toFloat() / longer
                decoder.setTargetSize(
                    (info.size.width * scale).toInt().coerceAtLeast(1),
                    (info.size.height * scale).toInt().coerceAtLeast(1),
                )
            }
        }
    } else {
        // Pre-P: read bounds first, then decode with an inSampleSize so the full-res
        // bitmap is never materialized.
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, bounds)
        }
        var sample = 1
        val longer = maxOf(bounds.outWidth, bounds.outHeight)
        while (longer / sample > MAX_IMPORT_DIMEN) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        (
            contentResolver.openInputStream(uri)?.use {
                android.graphics.BitmapFactory.decodeStream(it, null, opts)
            }
            ) ?: error(getString(R.string.scan_image_failed))
    }

    /**
     * The profiles of a decoded QR payload with what its parse dropped (routing, DNS), as Home's paste reads them; null
     * when it holds none or cannot be read, which a Toast says. A subscription link (SubscriptionFoundException) opens the
     * subscription import instead; with [deferSubscription], only after the profiles of the other picked codes have been
     * reviewed (Home's start ends the scanner).
     */
    private suspend fun parsed(text: String, deferSubscription: Boolean = false): ParsedContent? = try {
        val report = ImportReport()
        RawUpdater.parseImport(text, report = report) ?: run {
            onMainDispatcher {
                Toast.makeText(app, report.reasons.firstOrNull() ?: getString(R.string.action_import_err), Toast.LENGTH_LONG).show()
            }
            null
        }
    } catch (e: SubscriptionFoundException) {
        deferredSubscriptions.add(e.link)
        if (!deferSubscription) onMainDispatcher { openDeferredSubscriptions() }
        null
    } catch (e: Throwable) {
        Logs.w(e)
        onMainDispatcher {
            val msg = getString(R.string.action_import_err) + "\n" + e.readableMessage
            Toast.makeText(app, msg, Toast.LENGTH_SHORT).show()
        }
        null
    }

    // The import preview of [found], [preview] its summary; when it cannot be made, a Toast says why and the camera scans
    // again.
    private suspend fun review(found: List<AbstractBean>, preview: ImportPreview?) {
        val intent = try {
            ImportPreviewActivity.intent(this, found, preview?.let { ImportPreviewActivity.describe(this, it) })
        } catch (e: Exception) {
            Logs.w(e)
            finished.set(false)
            onMainDispatcher { Toast.makeText(app, e.readableMessage, Toast.LENGTH_LONG).show() }
            return
        }
        onMainDispatcher { ImportPreviewActivity.launch(reviewImport, intent, !isFinishing && !isDestroyed) }
    }

    /**
     * Subscription links from picked codes, every one in order, opened once the picked codes' profiles have been reviewed.
     * Kept across a rotation, not past process death: a link can carry the subscription's credentials.
     */
    class DeferredSubscriptions : ViewModel() {
        val links = ConcurrentLinkedQueue<String>()
    }

    private lateinit var deferredSubscriptions: ConcurrentLinkedQueue<String>

    private fun openDeferredSubscriptions(): Boolean {
        var opened = false
        while (true) {
            val link = deferredSubscriptions.poll() ?: break
            startActivity(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setData(link.toUri()))
            opened = true
        }
        return opened
    }

    // A closed preview stored nothing: the camera scans again. An import ends the scanner and selects the group that took
    // it, as Home's imports do. A picked subscription link opens after either.
    private val reviewImport = registerForActivityResult(ImportPreviewActivity.Review()) { result ->
        if (result == null) {
            finished.set(false)
            if (openDeferredSubscriptions()) finish()
            return@registerForActivityResult
        }
        DataStore.selectedGroup = result.groupId
        DataStore.editingGroup = result.groupId
        importedN.addAndGet(result.count)
        if (result.tailcat) importedTailcat.set(true)
        // The answer comes while the scanner starts again: it ends once back in front, as after a scan.
        lifecycleScope.launch { withResumed { if (openDeferredSubscriptions()) finish() else finishImport() } }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraProvider?.unbindAll()
        if (::cameraExecutor.isInitialized) cameraExecutor.shutdown()
        barcodeScanner.close()
        val count = importedN.get()
        if (count > 0) {
            val text = getString(R.string.action_import_msg) + "\n" + resources.getQuantityString(R.plurals.group_profiles, count, count)
            Toast.makeText(app, text, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        /** Test tag of the scanner's camera view. */
        const val SCANNER = "scanner"

        // Bound for decoding imported images; large enough for ML Kit to read dense QR
        // codes, small enough to avoid OOM on arbitrary full-resolution gallery photos.
        private const val MAX_IMPORT_DIMEN = 2048
    }
}

/** Dims the camera view around a clear square, ~70 % of its shorter side, with a white rim: where a code is read. */
@Composable
private fun Viewfinder() {
    // Its own layer, so the clear square cuts through the dim and not through the camera view under it.
    Canvas(Modifier.fillMaxSize().graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)) {
        val side = min(size.width, size.height) * 0.7f
        val corner = Offset((size.width - side) / 2, (size.height - side) / 2)
        val radius = CornerRadius(16.dp.toPx())
        drawRect(Color(0x99000000))
        drawRoundRect(Color.Transparent, corner, Area(side, side), radius, blendMode = BlendMode.Clear)
        drawRoundRect(Color.White, corner, Area(side, side), radius, Stroke(3.dp.toPx()))
    }
}

/** Creates the value on first [get] and closes it once; after [close], [get] returns null and creates nothing. */
internal class CloseOnceHolder<T : java.io.Closeable>(private val create: () -> T) {
    private var value: T? = null
    private var closed = false

    @Synchronized
    fun get(): T? = if (closed) null else value ?: create().also { value = it }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        value?.close()
        value = null
    }
}
