package io.github.haseebicious.kinconsole.agent.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import io.github.haseebicious.kinconsole.protocol.QrPairingCodec
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 100% offline CameraX + ZXing QR code scanner (zero ML Kit / zero Play Services).
 */
@Composable
fun QrScannerDialog(
    onScanned: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var cameraError by remember { mutableStateOf<String?>(null) }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasCameraPermission = granted
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val providerRef = remember { AtomicReference<ProcessCameraProvider?>(null) }
    val delivered = remember { AtomicBoolean(false) }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { providerRef.getAndSet(null)?.unbindAll() }
            runCatching { analysisExecutor.shutdownNow() }
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = MaterialTheme.shapes.large, tonalElevation = 6.dp) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Scan Parent Pairing QR (KC1:)", style = MaterialTheme.typography.titleMedium)

                cameraError?.let { err ->
                    Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }

                if (!hasCameraPermission) {
                    Text("Camera permission is needed to scan the pairing QR code.", style = MaterialTheme.typography.bodySmall)
                    Button(onClick = { permLauncher.launch(Manifest.permission.CAMERA) }) {
                        Text("Grant Camera Permission")
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(280.dp)
                            .clip(RoundedCornerShape(14.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        AndroidView(
                            modifier = Modifier.fillMaxWidth().height(280.dp),
                            factory = { ctx ->
                                val previewView = PreviewView(ctx).apply {
                                    // TextureView mode respects Compose dialog clipping & rounded corners
                                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                                    scaleType = PreviewView.ScaleType.FILL_CENTER
                                }
                                val future = ProcessCameraProvider.getInstance(ctx)
                                future.addListener({
                                    runCatching {
                                        val provider = future.get()
                                        providerRef.set(provider)
                                        val preview = Preview.Builder().build().also {
                                            it.surfaceProvider = previewView.surfaceProvider
                                        }
                                        val reader = MultiFormatReader().apply {
                                            setHints(
                                                mapOf(
                                                    DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                                                    DecodeHintType.TRY_HARDER to true,
                                                ),
                                            )
                                        }
                                        val analysis = ImageAnalysis.Builder()
                                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                            .build()
                                            .also { ia ->
                                                ia.setAnalyzer(analysisExecutor) { proxy ->
                                                    try {
                                                        if (!delivered.get()) {
                                                            val text = decodeQrFromYuv(proxy, reader)
                                                            if (text != null &&
                                                                text.startsWith(QrPairingCodec.PREFIX) &&
                                                                delivered.compareAndSet(false, true)
                                                            ) {
                                                                previewView.post {
                                                                    runCatching { provider.unbindAll() }
                                                                    onScanned(text)
                                                                }
                                                            }
                                                        }
                                                    } finally {
                                                        proxy.close()
                                                    }
                                                }
                                            }
                                        provider.unbindAll()
                                        val selector = if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                                            CameraSelector.DEFAULT_BACK_CAMERA
                                        } else {
                                            CameraSelector.DEFAULT_FRONT_CAMERA
                                        }
                                        provider.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
                                    }.onFailure { err ->
                                        cameraError = "Camera error: ${err.message ?: err.javaClass.simpleName}"
                                    }
                                }, ContextCompat.getMainExecutor(ctx))
                                previewView
                            },
                        )
                        // Subtle QR viewfinder frame
                        Box(
                            modifier = Modifier
                                .size(190.dp)
                                .border(2.dp, Color(0xCC38BDF8), RoundedCornerShape(16.dp)),
                        )
                    }
                    Text(
                        "Point camera at the QR code on KinConsole Parent.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                TextButton(onClick = onDismiss) {
                    Text("Cancel")
                }
            }
        }
    }
}

/**
 * Copies Y-plane tightly row-by-row (width * height) so PlanarYUVLuminanceSource never throws
 * IllegalArgumentException when camera plane.rowStride > image.width on the final row.
 */
private fun decodeQrFromYuv(image: ImageProxy, reader: MultiFormatReader): String? {
    return runCatching {
        val plane = image.planes.firstOrNull() ?: return@runCatching null
        val width = image.width
        val height = image.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val buffer = plane.buffer
        buffer.rewind()

        val packed = ByteArray(width * height)
        if (pixelStride == 1 && rowStride == width && buffer.remaining() >= packed.size) {
            buffer.get(packed)
        } else {
            val rowBuf = ByteArray(rowStride)
            for (y in 0 until height) {
                val bytesToRead = minOf(rowStride, buffer.remaining())
                if (bytesToRead <= 0) break
                buffer.get(rowBuf, 0, bytesToRead)
                if (pixelStride == 1) {
                    System.arraycopy(rowBuf, 0, packed, y * width, minOf(width, bytesToRead))
                } else {
                    var outIdx = y * width
                    var x = 0
                    while (x < width && x * pixelStride < bytesToRead) {
                        packed[outIdx++] = rowBuf[x * pixelStride]
                        x++
                    }
                }
            }
        }

        val source = PlanarYUVLuminanceSource(packed, width, height, 0, 0, width, height, false)
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        try {
            reader.decodeWithState(bitmap).text
        } finally {
            reader.reset()
        }
    }.getOrNull()
}
