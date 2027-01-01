package win.milmanart.xmusic.qr

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import java.security.MessageDigest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.Btn

@Composable
actual fun QrScannerPreview(
    onCodeScanned: (String) -> Unit,
    modifier: Modifier,
    active: Boolean,
) {
    val context = LocalContext.current
    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasPermission = granted
    }
    LaunchedEffect(Unit) {
        if (!hasPermission) runCatching { permissionLauncher.launch(Manifest.permission.CAMERA) }
    }

    if (!hasPermission) {
        Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier.padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    tr(
                        "Нужен доступ к камере, чтобы сканировать QR-код",
                        "Camera access is needed to scan the QR code",
                    ),
                    color = Color.White,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                )
                Btn(tr("Разрешить камеру", "Allow camera"), null, primary = true) {
                    runCatching { permissionLauncher.launch(Manifest.permission.CAMERA) }
                }
            }
        }
        return
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            // TextureView (not SurfaceView) so the dialog's code-entry controls drawn over it stay visible.
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }
    val latestOnScanned = rememberUpdatedState(onCodeScanned)
    val latestActive = rememberUpdatedState(active)

    DisposableEffect(lifecycleOwner, hasPermission) {
        var disposed = false
        var provider: ProcessCameraProvider? = null
        var analysis: ImageAnalysis? = null
        var scanner: BarcodeScanner? = null
        val executor = ContextCompat.getMainExecutor(context)
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener(
            {
                if (disposed) return@addListener
                try {
                    val cameraProvider = providerFuture.get()
                    provider = cameraProvider
                    val barcodeScanner = BarcodeScanning.getClient(
                        BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build(),
                    )
                    scanner = barcodeScanner
                    val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                    val imageAnalysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    var lastHash = ByteArray(0)
                    var lastAt = 0L
                    val digest = MessageDigest.getInstance("SHA-256")
                    imageAnalysis.setAnalyzer(executor) { proxy ->
                        val media = proxy.image
                        if (media == null) {
                            proxy.close()
                            return@setAnalyzer
                        }
                        try {
                            val image = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
                            barcodeScanner.process(image)
                                .addOnSuccessListener { barcodes ->
                                    if (!latestActive.value) return@addOnSuccessListener
                                    val raw = barcodes.firstOrNull {
                                        it.format == Barcode.FORMAT_QR_CODE && !it.rawValue.isNullOrBlank()
                                    }?.rawValue?.trim()
                                    if (!raw.isNullOrBlank()) {
                                        val now = SystemClock.elapsedRealtime()
                                        val hash = digest.digest(raw.toByteArray(Charsets.UTF_8))
                                        if (!MessageDigest.isEqual(hash, lastHash) || now - lastAt > 2_000L) {
                                            lastHash = hash
                                            lastAt = now
                                            latestOnScanned.value(raw)
                                        }
                                    }
                                }
                                .addOnCompleteListener { proxy.close() }
                        } catch (_: Throwable) {
                            proxy.close()
                        }
                    }
                    analysis = imageAnalysis
                    cameraProvider.unbindAll()
                    cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        imageAnalysis,
                    )
                } catch (_: Throwable) {
                    // Keep the placeholder/code-entry path usable when the camera cannot be bound.
                }
            },
            executor,
        )
        onDispose {
            disposed = true
            runCatching { scanner?.close() }
            runCatching { analysis?.clearAnalyzer() }
            runCatching { provider?.unbindAll() }
        }
    }

    AndroidView(factory = { previewView }, modifier = modifier)
}

actual val qrScannerSupported: Boolean = true
