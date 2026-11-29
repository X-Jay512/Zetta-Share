package com.xjay512.zettashare.ui

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.xjay512.zettashare.nfc.NfcReaderHelper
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
import androidx.compose.material3.LinearProgressIndicator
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
import dev.offlineshare.transport.TransportPreference

@Composable
fun ReceiveScreen(
    controller: ZettaShareSessionController,
    useAppLinkFormat: Boolean,
    initialScannedQr: String?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val sessionState by controller.sessionState.collectAsStateWithLifecycle()

    var hasLocalNetPerm by remember { mutableStateOf(PermissionHelper.hasLocalNetworkPermission(context)) }
    var hasNearbyWifiPerm by remember { mutableStateOf(PermissionHelper.hasNearbyWifiPermission(context)) }
    var hasLegacyWritePerm by remember { mutableStateOf(PermissionHelper.hasLegacyStorageWritePermission(context)) }
    var hasBleHostPerm by remember { mutableStateOf(PermissionHelper.hasBleAdvertisePermission(context)) }
    var hasNotifPerm by remember { mutableStateOf(PermissionHelper.hasNotificationPermission(context)) }
    var hasCameraPerm by remember { mutableStateOf(PermissionHelper.hasCameraPermission(context)) }
    var showReverseScanner by remember { mutableStateOf(false) }
    var showWebModeDialog by remember { mutableStateOf(false) }

    fun refreshPermsAndHost(restartHost: Boolean = false) {
        hasLocalNetPerm = PermissionHelper.hasLocalNetworkPermission(context)
        hasNearbyWifiPerm = PermissionHelper.hasNearbyWifiPermission(context)
        hasLegacyWritePerm = PermissionHelper.hasLegacyStorageWritePermission(context)
        hasBleHostPerm = PermissionHelper.hasBleAdvertisePermission(context)
        hasNotifPerm = PermissionHelper.hasNotificationPermission(context)
        if (restartHost && initialScannedQr == null && !showReverseScanner && hasLocalNetPerm) {
            controller.startReceiveHosting(useAppLinkFormat)
        }
    }

    val bleHostLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val anyGranted = results.values.any { it }
        refreshPermsAndHost(restartHost = anyGranted)
    }

    val runtimePermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        refreshPermsAndHost(restartHost = granted)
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

    DisposableEffect(activity, showReverseScanner) {
        if (activity != null && showReverseScanner && NfcReaderHelper.isNfcEnabled(context)) {
            NfcReaderHelper.enableReader(
                activity = activity,
                onPayload = { payload ->
                    showReverseScanner = false
                    controller.connectFromBootstrapPayload(payload, emptyList())
                },
                onError = { showReverseScanner = false },
            )
        }
        onDispose {
            if (activity != null) NfcReaderHelper.disableReader(activity)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (controller.sessionState.value is SessionUiState.Hosting) {
                controller.cancelActiveSession()
            }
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
                        runtimePermLauncher.launch(it)
                    }
                },
                onOpenSettings = { PermissionHelper.openAppSettings(context) },
            )
        }

        if (!hasNearbyWifiPerm) {
            PermissionRationaleCard(
                rationale = stringResource(R.string.rationale_nearby_wifi),
                onRequest = { runtimePermLauncher.launch(PermissionHelper.nearbyWifiPermissionName()) },
                onOpenSettings = { PermissionHelper.openAppSettings(context) },
            )
        }

        if (!hasLegacyWritePerm) {
            PermissionRationaleCard(
                rationale = stringResource(R.string.rationale_storage_legacy),
                onRequest = {
                    PermissionHelper.legacyWritePermissionNameOrNull()?.let {
                        runtimePermLauncher.launch(it)
                    }
                },
                onOpenSettings = { PermissionHelper.openAppSettings(context) },
            )
        }

        if (!hasNotifPerm) {
            PermissionRationaleCard(
                rationale = stringResource(R.string.rationale_notifications),
                onRequest = {
                    PermissionHelper.notificationPermissionNameOrNull()?.let {
                        runtimePermLauncher.launch(it)
                    }
                },
                onOpenSettings = { PermissionHelper.openAppSettings(context) },
            )
        }

        if (controller.radarManager.isBleSupported() && !hasBleHostPerm && PermissionHelper.requiredBleHostPermissions().isNotEmpty()) {
            PermissionRationaleCard(
                rationale = stringResource(R.string.rationale_ble_radar),
                onRequest = { bleHostLauncher.launch(PermissionHelper.requiredBleHostPermissions()) },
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
        } else if (sessionState is SessionUiState.Hosting) {
            val hostingQr = (sessionState as SessionUiState.Hosting).qr
            if (hostingQr != null) {
                val filteredReqs = if (!hasNearbyWifiPerm) {
                    hostingQr.missingRequirements.filterNot {
                        it is dev.offlineshare.transport.TransportRequirement.Permission &&
                            it.androidPermission == PermissionHelper.nearbyWifiPermissionName()
                    }
                } else {
                    hostingQr.missingRequirements
                }
                if (filteredReqs.isNotEmpty()) {
                    RequirementFixCards(
                        requirements = filteredReqs,
                        onRetry = { refreshPermsAndHost(restartHost = true) },
                        onRequestPermission = { perm -> runtimePermLauncher.launch(perm) },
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
                            text = "${hostingQr.transportSummary} • ${hostingQr.endpointLabel}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                        val bootstrapBadges = buildList {
                            if (hostingQr.nfcReady && NfcReaderHelper.isNfcEnabled(context)) add("NFC Tap Ready")
                            if (hostingQr.radarReady) add("BLE Radar Active")
                        }
                        if (bootstrapBadges.isNotEmpty()) {
                            Text(
                                text = bootstrapBadges.joinToString(" • "),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(
                            text = "Expires in ${hostingQr.expiresInSec}s",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { refreshPermsAndHost(restartHost = true) },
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
            } else {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(stringResource(R.string.preparing_host_links), style = MaterialTheme.typography.bodyMedium)
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        OutlinedButton(onClick = { controller.cancelActiveSession(); onBack() }) {
                            Text(stringResource(R.string.action_cancel))
                        }
                    }
                }
            }
        }

        SessionStateOverlay(
            state = sessionState,
            onRespondSas = controller::respondToSas,
            onRespondOffer = controller::respondToOffer,
            onRespondManualWifiJoin = controller::respondToManualWifiJoin,
            onRequestPermission = { perm -> runtimePermLauncher.launch(perm) },
            onPreferWifiDirect = { controller.setTransportPreference(TransportPreference.WIFI_DIRECT_ONLY) },
            onCancel = controller::cancelActiveSession,
            onResetToIdle = { refreshPermsAndHost(restartHost = true) },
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
