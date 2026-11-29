package com.xjay512.zettashare.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.xjay512.zettashare.R
import com.xjay512.zettashare.platform.PermissionHelper
import com.xjay512.zettashare.qr.QrCodeEngine
import com.xjay512.zettashare.transfer.SessionUiState
import com.xjay512.zettashare.transfer.ZettaShareSessionController

@Composable
fun ReceiveScreen(
    controller: ZettaShareSessionController,
    useAppLinkFormat: Boolean,
    initialScannedQr: String?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val sessionState by controller.sessionState.collectAsStateWithLifecycle()

    var hasLocalNetPerm by remember { mutableStateOf(PermissionHelper.hasLocalNetworkPermission(context)) }
    var hasLegacyWritePerm by remember { mutableStateOf(PermissionHelper.hasLegacyStorageWritePermission(context)) }
    var hasCameraPerm by remember { mutableStateOf(PermissionHelper.hasCameraPermission(context)) }
    var showReverseScanner by remember { mutableStateOf(false) }
    var showWebModeDialog by remember { mutableStateOf(false) }

    val localNetLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasLocalNetPerm = granted
    }

    val writePermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasLegacyWritePerm = granted
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPerm = granted
        if (granted) showReverseScanner = true
    }

    LaunchedEffect(initialScannedQr, hasLocalNetPerm, showReverseScanner) {
        if (initialScannedQr != null) {
            controller.connectFromScannedQr(initialScannedQr, emptyList())
        } else if (hasLocalNetPerm && !showReverseScanner && sessionState is SessionUiState.Idle) {
            controller.startReceiveHosting(useAppLinkFormat)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            controller.cancelActiveSession()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.action_receive), style = MaterialTheme.typography.headlineSmall)
            TextButton(onClick = onBack) { Text(stringResource(R.string.action_back)) }
        }

        if (!hasLocalNetPerm) {
            PermissionRationaleCard(
                rationale = stringResource(R.string.rationale_local_network),
                onRequest = {
                    PermissionHelper.localNetworkPermissionNameOrNull()?.let {
                        localNetLauncher.launch(it)
                    }
                },
                onOpenSettings = { PermissionHelper.openAppSettings(context) },
            )
        }

        if (!hasLegacyWritePerm) {
            PermissionRationaleCard(
                rationale = stringResource(R.string.rationale_storage_legacy),
                onRequest = {
                    PermissionHelper.legacyWritePermissionNameOrNull()?.let {
                        writePermLauncher.launch(it)
                    }
                },
                onOpenSettings = { PermissionHelper.openAppSettings(context) },
            )
        }

        if (showReverseScanner) {
            if (hasCameraPerm) {
                QrScannerView(
                    scannerContentDescription = "Reverse QR scanner",
                    onQrDetected = { qr ->
                        showReverseScanner = false
                        controller.connectFromScannedQr(qr, emptyList())
                    },
                    onCameraError = { showReverseScanner = false },
                )
            } else {
                PermissionRationaleCard(
                    rationale = stringResource(R.string.rationale_camera),
                    onRequest = { cameraLauncher.launch(android.Manifest.permission.CAMERA) },
                    onOpenSettings = { PermissionHelper.openAppSettings(context) },
                )
            }
            OutlinedButton(
                onClick = {
                    showReverseScanner = false
                    if (hasLocalNetPerm) controller.startReceiveHosting(useAppLinkFormat)
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        } else {
            val hostingQr = (sessionState as? SessionUiState.Hosting)?.qr
            if (hostingQr != null) {
                if (hostingQr.missingRequirements.isNotEmpty()) {
                    RequirementFixCards(
                        requirements = hostingQr.missingRequirements,
                        onRetry = { controller.startReceiveHosting(useAppLinkFormat) },
                    )
                }
                val qrBitmap = remember(hostingQr.qrText) { QrCodeEngine.generateQrBitmap(hostingQr.qrText) }
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(18.dp).fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Image(
                            bitmap = qrBitmap,
                            contentDescription = "Receive QR code",
                            modifier = Modifier.size(250.dp),
                        )
                        Text(
                            text = "LAN TCP (TLS) • ${hostingQr.endpointLabel}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            text = "Expires in ${hostingQr.expiresInSec}s",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { controller.startReceiveHosting(useAppLinkFormat) },
                            ) {
                                Text(stringResource(R.string.action_refresh))
                            }
                            OutlinedButton(
                                onClick = {
                                    controller.cancelActiveSession()
                                    if (PermissionHelper.hasCameraPermission(context)) {
                                        hasCameraPerm = true
                                        showReverseScanner = true
                                    } else {
                                        cameraLauncher.launch(android.Manifest.permission.CAMERA)
                                    }
                                },
                            ) {
                                Text(stringResource(R.string.scan_sender_qr))
                            }
                        }
                    }
                }
            }
        }

        val failedState = sessionState as? SessionUiState.Failed
        if (failedState != null && failedState.missingRequirements.isNotEmpty()) {
            RequirementFixCards(
                requirements = failedState.missingRequirements,
                onRetry = { controller.startReceiveHosting(useAppLinkFormat) },
            )
        }

        SessionStateOverlay(
            state = sessionState,
            onRespondSas = controller::respondToSas,
            onRespondOffer = controller::respondToOffer,
            onCancel = controller::cancelActiveSession,
            onResetToIdle = { controller.startReceiveHosting(useAppLinkFormat) },
        )

        Spacer(modifier = Modifier.height(4.dp))

        Button(
            onClick = { showWebModeDialog = true },
            modifier = Modifier.fillMaxWidth().height(54.dp),
        ) {
            Text(stringResource(R.string.receive_no_app_button))
        }
    }

    if (showWebModeDialog) {
        AlertDialog(
            onDismissRequest = { showWebModeDialog = false },
            title = { Text(stringResource(R.string.receive_no_app_button)) },
            text = { Text(stringResource(R.string.web_mode_phase5_note)) },
            confirmButton = {
                TextButton(onClick = { showWebModeDialog = false }) { Text("OK") }
            },
        )
    }
}
