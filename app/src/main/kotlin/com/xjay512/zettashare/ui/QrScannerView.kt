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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.xjay512.zettashare.R
import com.xjay512.zettashare.qr.QrImageAnalyzer
import kotlinx.coroutines.delay
import java.util.concurrent.Executors

/**
 * CameraX QR scanner rendered via Compose AndroidExternalSurface with a camera-heartbeat watchdog
 * so devices/emulators with busy or absent cameras gracefully reveal a Paste QR Code fallback
 * instead of staying stuck on a solid black rectangle.
 */
@Composable
fun QrScannerView(
    scannerContentDescription: String,
    onQrDetected: (String) -> Unit,
    onCameraError: (Throwable) -> Unit,
    onPasteQrClick: (() -> Unit)? = null,
    onSwitchToShowQr: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var pendingRequest by remember { mutableStateOf<SurfaceRequest?>(null) }
    var activeSurface by remember { mutableStateOf<Surface?>(null) }
    var receivedFrame by remember { mutableStateOf(false) }
    var cameraUnavailable by remember { mutableStateOf(false) }

    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }

    LaunchedEffect(Unit) {
        delay(2_200L)
        if (!receivedFrame) {
            cameraUnavailable = true
        }
    }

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
                        setAnalyzer(
                            analysisExecutor,
                            QrImageAnalyzer(
                                onQrDetected = onQrDetected,
                                onFrameHeartbeat = { receivedFrame = true },
                            ),
                        )
                    }
                provider.unbindAll()
                provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis,
                )
            }.onFailure { err ->
                cameraUnavailable = true
                onCameraError(err)
            }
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
            .background(Color(0xFF101726))
            .semantics { contentDescription = scannerContentDescription },
        contentAlignment = Alignment.Center,
    ) {
        if (!cameraUnavailable) {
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

            Box(
                modifier = Modifier
                    .size(200.dp)
                    .border(3.dp, ZettaColors.SkyCyan, RoundedCornerShape(18.dp)),
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(ZettaColors.SkyCyan.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    ZettaIcon(ZettaIconKind.QR_CODE, tint = ZettaColors.SkyCyan, size = 28.dp)
                }
                Text(
                    text = stringResource(R.string.camera_unavailable_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 12.dp, bottom = 14.dp),
                )
                if (onPasteQrClick != null) {
                    Button(
                        onClick = onPasteQrClick,
                        shape = RoundedCornerShape(999.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = ZettaColors.AccentCoral),
                    ) {
                        Text(stringResource(R.string.paste_qr_action), fontWeight = FontWeight.SemiBold)
                    }
                }
                if (onSwitchToShowQr != null) {
                    OutlinedButton(
                        onClick = onSwitchToShowQr,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.padding(top = 8.dp),
                    ) {
                        Text(stringResource(R.string.show_qr_action), color = Color.White)
                    }
                }
            }
        }
    }
}
