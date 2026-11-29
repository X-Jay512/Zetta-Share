package com.xjay512.zettashare.ui

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.xjay512.zettashare.R
import com.xjay512.zettashare.nfc.NfcReaderHelper
import com.xjay512.zettashare.platform.PermissionHelper
import com.xjay512.zettashare.qr.QrCodeEngine
import com.xjay512.zettashare.transfer.SessionUiState
import com.xjay512.zettashare.transfer.ZettaShareSessionController
import dev.offlineshare.transport.TransportPreference
import dev.offlineshare.transport.TransportRequirement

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
    val nickname by controller.deviceNickname.collectAsStateWithLifecycle()

    var hasLocalNetPerm by remember { mutableStateOf(PermissionHelper.hasLocalNetworkPermission(context)) }
    var hasNearbyWifiPerm by remember { mutableStateOf(PermissionHelper.hasNearbyWifiPermission(context)) }
    var hasLegacyWritePerm by remember { mutableStateOf(PermissionHelper.hasLegacyStorageWritePermission(context)) }
    var hasBleHostPerm by remember { mutableStateOf(PermissionHelper.hasBleAdvertisePermission(context)) }
    var hasNotifPerm by remember { mutableStateOf(PermissionHelper.hasNotificationPermission(context)) }
    var hasCameraPerm by remember { mutableStateOf(PermissionHelper.hasCameraPermission(context)) }
    var showReverseScanner by remember { mutableStateOf(false) }
    var showPasteQrDialog by remember { mutableStateOf(false) }
    var showPrepareSheet by remember { mutableStateOf(!hasLocalNetPerm) }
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
        refreshPermsAndHost(restartHost = results.values.any { it })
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

    BackHandler(enabled = showPrepareSheet || showReverseScanner) {
        if (showReverseScanner) {
            showReverseScanner = false
        } else {
            showPrepareSheet = false
        }
    }

    val missingHostOptionalCount = listOf(
        !hasLocalNetPerm,
        !hasNearbyWifiPerm,
        !hasLegacyWritePerm,
        !hasNotifPerm,
        controller.radarManager.isBleSupported() && !hasBleHostPerm && PermissionHelper.requiredBleHostPermissions().isNotEmpty(),
    ).count { it }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // Zapya Clean White Top Bar
        Surface(color = MaterialTheme.colorScheme.surface) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .clickable {
                            if (showReverseScanner) {
                                showReverseScanner = false
                            } else {
                                onBack()
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    ZettaIcon(ZettaIconKind.BACK_ARROW, tint = MaterialTheme.colorScheme.onSurface, size = 22.dp)
                }
                Text(
                    text = stringResource(R.string.action_receive),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .clickable { showPrepareSheet = !showPrepareSheet },
                    contentAlignment = Alignment.Center,
                ) {
                    ZettaIcon(
                        kind = ZettaIconKind.SHIELD_TRUST,
                        tint = if (missingHostOptionalCount > 0) ZettaColors.RoyalBlue else ZettaColors.PhotoGreen,
                        size = 20.dp,
                    )
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outline)

        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
        ) {
            val isWide = maxWidth >= 660.dp

            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (showPrepareSheet) {
                    PrepareToTransferPanel(
                        requiredItems = buildList {
                            PermissionHelper.localNetworkPermissionNameOrNull()?.let { perm ->
                                add(
                                    PreparePermissionItem(
                                        title = "Local Network",
                                        subtitle = stringResource(R.string.rationale_local_network),
                                        granted = hasLocalNetPerm,
                                        actionLabel = stringResource(R.string.grant_permission),
                                        onAction = { runtimePermLauncher.launch(perm) },
                                    ),
                                )
                            }
                            add(
                                PreparePermissionItem(
                                    title = "Nearby Wi-Fi Direct",
                                    subtitle = stringResource(R.string.rationale_nearby_wifi),
                                    granted = hasNearbyWifiPerm,
                                    actionLabel = stringResource(R.string.grant_permission),
                                    onAction = { runtimePermLauncher.launch(PermissionHelper.nearbyWifiPermissionName()) },
                                ),
                            )
                            PermissionHelper.legacyWritePermissionNameOrNull()?.let { perm ->
                                add(
                                    PreparePermissionItem(
                                        title = "Downloads Storage",
                                        subtitle = stringResource(R.string.rationale_storage_legacy),
                                        granted = hasLegacyWritePerm,
                                        actionLabel = stringResource(R.string.grant_permission),
                                        onAction = { runtimePermLauncher.launch(perm) },
                                    ),
                                )
                            }
                        },
                        optionalItems = buildList {
                            if (controller.radarManager.isBleSupported() && PermissionHelper.requiredBleHostPermissions().isNotEmpty()) {
                                add(
                                    PreparePermissionItem(
                                        title = "BLE Nearby Radar",
                                        subtitle = stringResource(R.string.rationale_ble_radar),
                                        granted = hasBleHostPerm,
                                        actionLabel = stringResource(R.string.grant_permission),
                                        onAction = { bleHostLauncher.launch(PermissionHelper.requiredBleHostPermissions()) },
                                    ),
                                )
                            }
                            PermissionHelper.notificationPermissionNameOrNull()?.let { perm ->
                                add(
                                    PreparePermissionItem(
                                        title = stringResource(R.string.notification_channel_name),
                                        subtitle = stringResource(R.string.rationale_notifications),
                                        granted = hasNotifPerm,
                                        actionLabel = stringResource(R.string.grant_permission),
                                        onAction = { runtimePermLauncher.launch(perm) },
                                    ),
                                )
                            }
                        },
                        nextLabel = stringResource(R.string.action_continue),
                        onNext = {
                            showPrepareSheet = false
                            refreshPermsAndHost(restartHost = true)
                        },
                    )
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

                if (showReverseScanner) {
                    if (hasCameraPerm) {
                        QrScannerView(
                            scannerContentDescription = "Reverse QR scanner",
                            onQrDetected = { qr ->
                                showReverseScanner = false
                                controller.connectFromScannedQr(qr, emptyList())
                            },
                            onCameraError = { /* Keep camera-unavailable fallback UI visible */ },
                            onPasteQrClick = { showPasteQrDialog = true },
                            onSwitchToShowQr = {
                                showReverseScanner = false
                                if (hasLocalNetPerm) controller.startReceiveHosting(useAppLinkFormat)
                            },
                        )
                    } else {
                        PermissionRationaleCard(
                            rationale = stringResource(R.string.rationale_camera),
                            onRequest = { cameraLauncher.launch(android.Manifest.permission.CAMERA) },
                            onOpenSettings = { PermissionHelper.openAppSettings(context) },
                        )
                        OutlinedButton(
                            onClick = { showPasteQrDialog = true },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.paste_qr_action))
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            showReverseScanner = false
                            if (hasLocalNetPerm) controller.startReceiveHosting(useAppLinkFormat)
                        },
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.action_cancel))
                    }
                } else if (sessionState is SessionUiState.Hosting && !showPrepareSheet) {
                    val hostingQr = (sessionState as SessionUiState.Hosting).qr
                    val qrCardBlock: @Composable () -> Unit = {
                        if (hostingQr != null) {
                            val filteredReqs = if (!hasNearbyWifiPerm) {
                                hostingQr.missingRequirements.filterNot {
                                    it is TransportRequirement.Permission &&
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
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(22.dp),
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    // Zapya #465BFC -> #16B6FA radar/host header ribbon
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(topStart = 21.dp, topEnd = 21.dp))
                                            .background(ZettaColors.RadarPulseGradient)
                                            .padding(horizontal = 16.dp, vertical = 11.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = "$nickname • ${hostingQr.transportSummary}",
                                                color = Color.White,
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                            Text(
                                                text = "${hostingQr.expiresInSec}s",
                                                color = Color.White,
                                                style = MaterialTheme.typography.labelMedium,
                                                fontFamily = FontFamily.Monospace,
                                            )
                                        }
                                    }

                                    Column(
                                        modifier = Modifier
                                            .padding(18.dp)
                                            .fillMaxWidth(),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        Surface(
                                            shape = RoundedCornerShape(16.dp),
                                            color = Color.White,
                                            border = BorderStroke(1.dp, Color(0xFFE5EAF4)),
                                        ) {
                                            Image(
                                                bitmap = qrBitmap,
                                                contentDescription = "Receive QR code",
                                                modifier = Modifier
                                                    .padding(10.dp)
                                                    .size(210.dp),
                                            )
                                        }

                                        Text(
                                            text = hostingQr.endpointLabel,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        } else {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(18.dp),
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                            ) {
                                Column(
                                    modifier = Modifier.padding(18.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(stringResource(R.string.preparing_host_links), style = MaterialTheme.typography.bodyMedium)
                                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                    OutlinedButton(
                                        onClick = { controller.cancelActiveSession(); onBack() },
                                        shape = RoundedCornerShape(999.dp),
                                    ) {
                                        Text(stringResource(R.string.action_cancel))
                                    }
                                }
                            }
                        }
                    }

                    val actionsSideBlock: @Composable () -> Unit = {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (hostingQr != null) {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(18.dp),
                                    color = MaterialTheme.colorScheme.surface,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(14.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        val bootstrapBadges = buildList {
                                            if (hostingQr.nfcReady && NfcReaderHelper.isNfcEnabled(context)) add("NFC Ready")
                                            if (hostingQr.radarReady) add("BLE Radar Active")
                                        }
                                        if (bootstrapBadges.isNotEmpty()) {
                                            Surface(
                                                shape = RoundedCornerShape(999.dp),
                                                color = MaterialTheme.colorScheme.primaryContainer,
                                            ) {
                                                Text(
                                                    text = bootstrapBadges.joinToString(" • "),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                                                )
                                            }
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            OutlinedButton(
                                                onClick = { refreshPermsAndHost(restartHost = true) },
                                                shape = RoundedCornerShape(999.dp),
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Text(stringResource(R.string.action_refresh))
                                            }
                                            Button(
                                                onClick = {
                                                    controller.cancelActiveSession()
                                                    if (PermissionHelper.hasCameraPermission(context)) {
                                                        hasCameraPerm = true
                                                        showReverseScanner = true
                                                    } else {
                                                        cameraLauncher.launch(android.Manifest.permission.CAMERA)
                                                    }
                                                },
                                                shape = RoundedCornerShape(999.dp),
                                                colors = ButtonDefaults.buttonColors(containerColor = ZettaColors.RoyalBlue),
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Text(stringResource(R.string.scan_sender_qr))
                                            }
                                        }
                                    }
                                }
                            }

                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(ZettaColors.FeatureMintGradient)
                                    .clickable { showWebModeDialog = true }
                                    .padding(16.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(CircleShape)
                                            .background(Color.White.copy(alpha = 0.28f)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        ZettaIcon(ZettaIconKind.PHONE, tint = ZettaColors.InkNavy, size = 22.dp)
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = stringResource(R.string.receive_no_app_button),
                                            color = ZettaColors.InkNavy,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                        )
                                        Text(
                                            text = stringResource(R.string.web_mode_phase5_note),
                                            color = ZettaColors.InkNavy.copy(alpha = 0.75f),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (isWide) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Column(modifier = Modifier.weight(1f)) { qrCardBlock() }
                            Column(modifier = Modifier.weight(1f)) { actionsSideBlock() }
                        }
                    } else {
                        qrCardBlock()
                        actionsSideBlock()
                    }
                }
            }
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

    if (showPasteQrDialog) {
        var qrTextInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showPasteQrDialog = false },
            title = { Text(stringResource(R.string.paste_qr_dialog_title)) },
            text = {
                androidx.compose.material3.OutlinedTextField(
                    value = qrTextInput,
                    onValueChange = { qrTextInput = it },
                    placeholder = { Text(stringResource(R.string.paste_qr_hint)) },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val raw = qrTextInput.trim()
                        if (raw.isNotEmpty()) {
                            showPasteQrDialog = false
                            showReverseScanner = false
                            controller.connectFromScannedQr(raw, emptyList())
                        }
                    },
                    enabled = qrTextInput.isNotBlank(),
                ) {
                    Text(stringResource(R.string.connect_button))
                }
            },
            dismissButton = {
                TextButton(onClick = { showPasteQrDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}
