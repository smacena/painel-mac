package br.dev.painelmac.ui.devices

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import br.dev.painelmac.R
import br.dev.painelmac.diagnostics.DiagLog
import br.dev.painelmac.domain.PairingParser
import br.dev.painelmac.domain.PairingRequest
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun QrTab(
    busy: Boolean,
    resetTick: Int,
    onQr: (PairingRequest) -> Unit,
    onInvalidQr: () -> Unit,
) {
    val context = LocalContext.current
    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.CAMERA,
            ) == PackageManager.PERMISSION_GRANTED,
        )
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> hasPermission = granted }
    var invalidQr by rememberSaveable { mutableStateOf(false) }
    // Callbacks sempre atuais no analyzer (sem capturar busy/onQr velhos).
    val currentBusy by rememberUpdatedState(busy)
    val currentOnQr by rememberUpdatedState(onQr)
    val currentOnInvalidQr by rememberUpdatedState(onInvalidQr)
    var lastInvalidMs by remember { mutableStateOf(0L) }
    // Anti-duplo atômico: o analyzer roda em outra thread e pode entregar
    // o mesmo QR várias vezes antes de a UI reagir.
    val handled = remember { AtomicBoolean(false) }
    LaunchedEffect(resetTick) {
        if (resetTick > 0) handled.set(false)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.qr_explanation),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (!hasPermission) {
            Text(
                text = stringResource(R.string.qr_permission_needed),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) {
                Text(stringResource(R.string.qr_permission_button))
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(360.dp),
            ) {
                QrCameraPreview(
                    onBarcode = { raw ->
                        if (currentBusy) return@QrCameraPreview
                        val request = PairingParser.parse(raw)
                        if (request == null) {
                            // QR estranho não trava a leitura do próximo,
                            // com debounce: a câmera entrega o mesmo código
                            // dezenas de vezes por segundo.
                            val now = System.currentTimeMillis()
                            if (now - lastInvalidMs >= 2_000) {
                                lastInvalidMs = now
                                invalidQr = true
                                currentOnInvalidQr()
                            }
                            return@QrCameraPreview
                        }
                        if (!handled.compareAndSet(false, true)) {
                            return@QrCameraPreview
                        }
                        invalidQr = false
                        currentOnQr(request)
                    },
                )
            }
            Text(
                text = stringResource(
                    if (invalidQr) R.string.qr_invalid
                    else R.string.qr_scanning,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = if (invalidQr) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            if (busy) {
                Text(stringResource(R.string.loading))
            }
        }
    }
}

@OptIn(ExperimentalGetImage::class)
@Composable
private fun QrCameraPreview(onBarcode: (String) -> Unit) {
    val currentOnBarcode by rememberUpdatedState(onBarcode)
    val lastDeliveredMs = remember {
        java.util.concurrent.atomic.AtomicLong(0L)
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    val providerRef = remember {
        java.util.concurrent.atomic.AtomicReference<ProcessCameraProvider?>()
    }
    val disposed = remember { AtomicBoolean(false) }
    DisposableEffect(Unit) {
        onDispose {
            disposed.set(true)
            try {
                providerRef.get()?.unbindAll()
            } catch (error: Exception) {
                // Câmera já liberada.
            }
            executor.shutdown()
        }
    }
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            val previewView = PreviewView(ctx)
            val providerFuture = ProcessCameraProvider.getInstance(ctx)
            providerFuture.addListener({
                val provider = try {
                    providerFuture.get()
                } catch (error: Exception) {
                    DiagLog.log(
                        "Câmera QR indisponível (${error.javaClass.simpleName})",
                    )
                    return@addListener
                }
                providerRef.set(provider)
                if (disposed.get()) {
                    try {
                        provider.unbindAll()
                    } catch (error: Exception) {
                        // Nada vinculado.
                    }
                    return@addListener
                }
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(
                        ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST,
                    )
                    .build()
                val mainExecutor = ContextCompat.getMainExecutor(ctx)
                analysis.setAnalyzer(executor) { imageProxy: ImageProxy ->
                    try {
                        // Callback sempre na main: mexe em estado Compose.
                        // Throttle de entrega: no máximo 2/s para a UI.
                        decodeQr(imageProxy)?.let { raw ->
                            val now = System.currentTimeMillis()
                            val last = lastDeliveredMs.get()
                            if (now - last >= 500 &&
                                lastDeliveredMs.compareAndSet(last, now)
                            ) {
                                mainExecutor.execute {
                                    currentOnBarcode(raw)
                                }
                            }
                        }
                    } finally {
                        imageProxy.close()
                    }
                }
                try {
                    provider.unbindAll()
                    provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analysis,
                    )
                } catch (error: Exception) {
                    DiagLog.log("Câmera QR indisponível (${error.javaClass.simpleName})")
                }
            }, ContextCompat.getMainExecutor(ctx))
            previewView
        },
    )
}


/**
 * Lê um QR do quadro da câmera com ZXing (Java puro, sem Play Services).
 * Usa só o plano Y (luminância) do YUV_420_888; QR é invariante a rotação.
 */
private fun decodeQr(imageProxy: ImageProxy): String? {
    return try {
        val plane = imageProxy.planes.firstOrNull() ?: return null
        val width = imageProxy.width
        val height = imageProxy.height
        if (width <= 0 || height <= 0 || width > 4096 || height > 4096 ||
            width.toLong() * height > 16_000_000L
        ) {
            return null
        }
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (rowStride < width || pixelStride < 1) return null
        val buffer = plane.buffer.duplicate()
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        // Compacta respeitando rowStride E pixelStride (plano Y pode vir
        // intercalado em alguns aparelhos).
        val compact = ByteArray(width * height)
        for (row in 0 until height) {
            val rowStart = row * rowStride
            if (pixelStride == 1) {
                if (rowStart + width > bytes.size) return null
                System.arraycopy(bytes, rowStart, compact, row * width, width)
            } else {
                for (col in 0 until width) {
                    val index = rowStart + col * pixelStride
                    if (index >= bytes.size) return null
                    compact[row * width + col] = bytes[index]
                }
            }
        }
        val source = PlanarYUVLuminanceSource(
            compact, width, height, 0, 0, width, height, false,
        )
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        val reader = MultiFormatReader()
        reader.setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to
                    listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true,
            ),
        )
        try {
            reader.decodeWithState(bitmap).text
        } catch (error: Exception) {
            null
        } finally {
            reader.reset()
        }
    } catch (error: Exception) {
        null
    }
}
