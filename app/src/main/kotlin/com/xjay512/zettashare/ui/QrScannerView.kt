package com.xjay512.zettashare.ui

import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.xjay512.zettashare.qr.QrImageAnalyzer
import java.util.concurrent.Executors

/**
 * CameraX QR scanner rendered via Compose AndroidExternalSurface (avoids camera-view / camera-compose
 * transitive dependencies such as Guava JRE, AppCompat, and Fragment).
 */
@Composable
fun QrScannerView(
    scannerContentDescription: String,
    onQrDetected: (String) -> Unit,
    onCameraError: (Throwable) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var pendingRequest by remember { mutableStateOf<SurfaceRequest?>(null) }
    var activeSurface by remember { mutableStateOf<Surface?>(null) }

    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }

    DisposableEffect(lifecycleOwner) {
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val future = ProcessCameraProvider.getInstance(context)
        var providerRef: ProcessCameraProvider? = null

        future.addListener({
            runCatching {
                val provider = future.get()
                providerRef = provider
                val preview = Preview.Builder().build().apply {
                    setSurfaceProvider(mainExecutor) { request ->
                        pendingRequest = request
                        activeSurface?.let { surface ->
                            if (surface.isValid) {
                                request.provideSurface(surface, mainExecutor) {}
                            }
                        }
                    }
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .apply {
                        setAnalyzer(analysisExecutor, QrImageAnalyzer(onQrDetected))
                    }
                provider.unbindAll()
                provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis,
                )
            }.onFailure(onCameraError)
        }, mainExecutor)

        onDispose {
            runCatching { providerRef?.unbindAll() }
            analysisExecutor.shutdownNow()
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(20.dp))
            .background(Color.Black)
            .semantics { contentDescription = scannerContentDescription },
        contentAlignment = Alignment.Center,
    ) {
        AndroidExternalSurface(
            modifier = Modifier.fillMaxSize(),
        ) {
            onSurface { surface, _, _ ->
                activeSurface = surface
                pendingRequest?.let { req ->
                    req.provideSurface(surface, ContextCompat.getMainExecutor(context)) {}
                    pendingRequest = null
                }
                surface.onDestroyed {
                    if (activeSurface == surface) {
                        activeSurface = null
                    }
                }
            }
        }

        // Viewfinder target frame
        Box(
            modifier = Modifier
                .size(210.dp)
                .border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(16.dp)),
        )
    }
}
