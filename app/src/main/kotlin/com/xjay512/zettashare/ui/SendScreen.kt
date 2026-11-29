package com.xjay512.zettashare.ui

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.xjay512.zettashare.R
import com.xjay512.zettashare.media.FilePickerHelper
import com.xjay512.zettashare.media.PickedFile
import com.xjay512.zettashare.media.ThumbnailCache
import com.xjay512.zettashare.platform.PermissionHelper
import com.xjay512.zettashare.qr.QrCodeEngine
import com.xjay512.zettashare.transfer.SessionUiState
import com.xjay512.zettashare.transfer.ZettaShareSessionController
import dev.offlineshare.transport.TransportPreference
import dev.offlineshare.transport.TransportRequirement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SendScreen(
    controller: ZettaShareSessionController,
    useAppLinkFormat: Boolean,
    initialScannedQr: String?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val scope = rememberCoroutineScope()
    val sessionState by controller.sessionState.collectAsStateWithLifecycle()
    val mergedPeers by controller.mergedNearbyPeers.collectAsStateWithLifecycle()
    val sharedPreload by controller.sharedPreloadFiles.collectAsStateWithLifecycle()

    var pickedFiles by remember { mutableStateOf<List<PickedFile>>(emptyList()) }
    var showScanner by remember { mutableStateOf(false) }
    var showTextDialog by remember { mutableStateOf(false) }
    var hasCameraPerm by remember { mutableStateOf(PermissionHelper.hasCameraPermission(context)) }
    var hasLocalNetPerm by remember { mutableStateOf(PermissionHelper.hasLocalNetworkPermission(context)) }
    var hasNearbyWifiPerm by remember { mutableStateOf(PermissionHelper.hasNearbyWifiPermission(context)) }
    var hasBleScanPerm by remember { mutableStateOf(PermissionHelper.hasBleScanPermission(context)) }
    var hasNotifPerm by remember { mutableStateOf(PermissionHelper.hasNotificationPermission(context)) }
    var envBlockers by remember {
        mutableStateOf(
            controller.checkEnvironmentRequirements().filterNot { it is TransportRequirement.Permission },
        )
    }
    var manualIp by remember { mutableStateOf("") }
    var manualPort by remember { mutableStateOf("") }
    var cameraError by remember { mutableStateOf<String?>(null) }
    val thumbCache = remember { ThumbnailCache() }

    LaunchedEffect(sharedPreload) {
        if (sharedPreload.isNotEmpty()) {
            val incoming = controller.consumeSharedPreloadFiles()
            if (incoming.isNotEmpty()) {
                pickedFiles = (pickedFiles + incoming).distinctBy { it.uri }
            }
        }
    }

    fun refreshRequirements() {
        hasLocalNetPerm = PermissionHelper.hasLocalNetworkPermission(context)
        hasNearbyWifiPerm = PermissionHelper.hasNearbyWifiPermission(context)
        hasBleScanPerm = PermissionHelper.hasBleScanPermission(context)
        hasNotifPerm = PermissionHelper.hasNotificationPermission(context)
        envBlockers = controller.checkEnvironmentRequirements().filterNot { it is TransportRequirement.Permission }
        if (hasLocalNetPerm || hasBleScanPerm) {
            controller.startNearbyDiscovery()
        }
    }

    val mediaLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                val resolved = withContext(Dispatchers.IO) {
                    FilePickerHelper.resolvePickedUris(context, uris, fromPhotoPicker = true)
                }
                pickedFiles = (pickedFiles + resolved).distinctBy { it.uri }
            }
        }
    }

    val originalsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                val resolved = withContext(Dispatchers.IO) {
                    FilePickerHelper.resolvePickedUris(context, uris, fromPhotoPicker = false)
                }
                pickedFiles = (pickedFiles + resolved).distinctBy { it.uri }
            }
        }
    }

    val folderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri != null) {
            scope.launch {
                val resolved = withContext(Dispatchers.IO) {
                    FilePickerHelper.resolveTreeUri(context, treeUri)
                }
                pickedFiles = (pickedFiles + resolved).distinctBy { it.uri }
            }
        }
    }

    val cameraPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPerm = granted
        if (granted) showScanner = true
    }

    val runtimePermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        refreshRequirements()
    }

    val bleScanLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        refreshRequirements()
    }

    LaunchedEffect(hasLocalNetPerm, hasBleScanPerm) {
        controller.startNearbyDiscovery()
    }

    DisposableEffect(activity, pickedFiles, sessionState) {
        if (activity != null &&
            pickedFiles.isNotEmpty() &&
            sessionState is SessionUiState.Idle &&
            NfcReaderHelper.isNfcEnabled(context)
        ) {
            NfcReaderHelper.enableReader(
                activity = activity,
                onPayload = { payload -> controller.connectFromBootstrapPayload(payload, pickedFiles) },
                onError = { err -> cameraError = err.message ?: "NFC tap failed" },
            )
        }
        onDispose {
            if (activity != null) NfcReaderHelper.disableReader(activity)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            controller.stopNearbyDiscovery()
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
            Text(stringResource(R.string.action_send), style = MaterialTheme.typography.headlineSmall)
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

        if (envBlockers.isNotEmpty() && sessionState is SessionUiState.Idle) {
            RequirementFixCards(
                requirements = envBlockers,
                onRetry = { refreshRequirements() },
                onRequestPermission = { perm -> runtimePermLauncher.launch(perm) },
            )
        }

        // Step 1: Pick files
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = {
                    mediaLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                },
                modifier = Modifier.weight(1f).height(52.dp),
            ) {
                Text(stringResource(R.string.pick_media))
            }
            OutlinedButton(
                onClick = { originalsLauncher.launch(arrayOf("*/*")) },
                modifier = Modifier.weight(1f).height(52.dp),
            ) {
                Text(stringResource(R.string.pick_originals))
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                onClick = { folderLauncher.launch(null) },
                modifier = Modifier.weight(1f).height(48.dp),
            ) {
                Text(stringResource(R.string.pick_folder))
            }
            OutlinedButton(
                onClick = { showTextDialog = true },
                modifier = Modifier.weight(1f).height(48.dp),
            ) {
                Text(stringResource(R.string.send_text_clipboard))
            }
        }

        if (!hasNotifPerm && pickedFiles.isNotEmpty()) {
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

        if (pickedFiles.isNotEmpty()) {
            val totalSize = pickedFiles.sumOf { it.sizeBytes }
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.selected_files_summary, pickedFiles.size, formatBytes(totalSize)),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        TextButton(onClick = { pickedFiles = emptyList() }) {
                            Text("Clear")
                        }
                    }
                    LazyColumn(modifier = Modifier.height(minOf(180, pickedFiles.size * 58).dp)) {
                        items(pickedFiles, key = { it.uri }) { f ->
                            PickedFileRow(file = f, thumbnailCache = thumbCache)
                        }
                    }
                }
            }
        }

        if (initialScannedQr != null && pickedFiles.isNotEmpty() && sessionState is SessionUiState.Idle) {
            Button(
                onClick = { controller.connectFromScannedQr(initialScannedQr, pickedFiles) },
                modifier = Modifier.fillMaxWidth().height(54.dp),
            ) {
                Text("Send to Scanned QR Link")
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
            onResetToIdle = {
                refreshRequirements()
                controller.cancelActiveSession()
            },
        )

        val hostingQr = (sessionState as? SessionUiState.Hosting)?.qr
        if (hostingQr != null) {
            val qrBitmap = remember(hostingQr.qrText) { QrCodeEngine.generateQrBitmap(hostingQr.qrText) }
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp).fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Reverse QR — ${hostingQr.transportSummary}",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Image(
                        bitmap = qrBitmap,
                        contentDescription = "Reverse pairing QR code",
                        modifier = Modifier.size(220.dp),
                    )
                    Text(
                        text = "${hostingQr.endpointLabel} • ${hostingQr.expiresInSec}s",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                    OutlinedButton(onClick = { controller.cancelActiveSession() }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            }
        } else if (sessionState is SessionUiState.Hosting) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.preparing_host_links), style = MaterialTheme.typography.bodyMedium)
                    androidx.compose.material3.LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    OutlinedButton(onClick = { controller.cancelActiveSession() }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            }
        }

        // Step 2: Connect (only when idle & files chosen)
        if (pickedFiles.isNotEmpty() && sessionState is SessionUiState.Idle) {
            if (showScanner) {
                if (hasCameraPerm) {
                    QrScannerView(
                        scannerContentDescription = "QR Scanner viewfinder",
                        onQrDetected = { qr ->
                            showScanner = false
                            controller.connectFromScannedQr(qr, pickedFiles)
                        },
                        onCameraError = { err ->
                            cameraError = err.message ?: "Camera error"
                            showScanner = false
                        },
                    )
                    OutlinedButton(
                        onClick = { showScanner = false },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.action_cancel))
                    }
                } else {
                    PermissionRationaleCard(
                        rationale = stringResource(R.string.rationale_camera),
                        onRequest = { cameraPermLauncher.launch(android.Manifest.permission.CAMERA) },
                        onOpenSettings = { PermissionHelper.openAppSettings(context) },
                    )
                }
            } else {
                Button(
                    onClick = {
                        if (PermissionHelper.hasCameraPermission(context)) {
                            hasCameraPerm = true
                            showScanner = true
                        } else {
                            cameraPermLauncher.launch(android.Manifest.permission.CAMERA)
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) {
                    Text(stringResource(R.string.scan_qr_button))
                }

                OutlinedButton(
                    onClick = { controller.startReverseSendHosting(pickedFiles, useAppLinkFormat) },
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                ) {
                    Text(stringResource(R.string.reverse_qr_button))
                }
            }

            cameraError?.let { msg ->
                Text(msg, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            if (NfcReaderHelper.isHardwareSupported(context)) {
                if (NfcReaderHelper.isNfcEnabled(context)) {
                    Text(
                        text = stringResource(R.string.nfc_tap_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.padding(12.dp).fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.nfc_off_warning),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { NfcReaderHelper.openNfcSettings(context) }) {
                                Text(stringResource(R.string.open_nfc))
                            }
                        }
                    }
                }
            }

            if (controller.radarManager.isBleSupported() && !hasBleScanPerm) {
                PermissionRationaleCard(
                    rationale = stringResource(R.string.rationale_ble_radar),
                    onRequest = { bleScanLauncher.launch(PermissionHelper.requiredBleScanPermissions()) },
                    onOpenSettings = { PermissionHelper.openAppSettings(context) },
                )
            }

            if (mergedPeers.isNotEmpty()) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.nearby_radar_title), style = MaterialTheme.typography.titleSmall)
                        for (peer in mergedPeers) {
                            val rssiNote = peer.rssi?.let { r ->
                                if (r >= -62) " • Very close" else " • ${r}dBm"
                            }.orEmpty()
                            OutlinedButton(
                                onClick = {
                                    controller.connectViaNearbyRadar(peer, pickedFiles)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("${peer.displayName} (${peer.sourceLabel}$rssiNote)")
                            }
                        }
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.manual_ip_title), style = MaterialTheme.typography.titleSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = manualIp,
                            onValueChange = { manualIp = it },
                            label = { Text("IP (192.168.x.x)") },
                            singleLine = true,
                            modifier = Modifier.weight(2f),
                        )
                        OutlinedTextField(
                            value = manualPort,
                            onValueChange = { manualPort = it.filter(Char::isDigit) },
                            label = { Text("Port") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    val portNum = manualPort.toIntOrNull()
                    Button(
                        onClick = {
                            if (manualIp.isNotBlank() && portNum != null && portNum in 1..65535) {
                                controller.connectManualAndSend(manualIp, portNum, pickedFiles)
                            }
                        },
                        enabled = manualIp.isNotBlank() && portNum != null && portNum in 1..65535,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.connect_button))
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
    }

    if (showTextDialog) {
        var textInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showTextDialog = false },
            title = { Text(stringResource(R.string.send_text_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = textInput,
                        onValueChange = { textInput = it },
                        placeholder = { Text(stringResource(R.string.send_text_hint)) },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val clipText = cm?.primaryClip?.takeIf { it.itemCount > 0 }
                                ?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                            if (clipText.isNotBlank()) textInput = clipText
                        },
                    ) {
                        Text(stringResource(R.string.paste_clipboard))
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        FilePickerHelper.fromSharedText(textInput, pickedFiles.size + 1)?.let { item ->
                            pickedFiles = (pickedFiles + item).distinctBy { it.uri }
                        }
                        showTextDialog = false
                    },
                    enabled = textInput.isNotBlank(),
                ) {
                    Text(stringResource(R.string.action_accept))
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { showTextDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}
