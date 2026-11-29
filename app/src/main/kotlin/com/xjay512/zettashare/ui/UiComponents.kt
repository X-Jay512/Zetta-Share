package com.xjay512.zettashare.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xjay512.zettashare.R
import com.xjay512.zettashare.media.PickedFile
import com.xjay512.zettashare.media.ThumbnailCache
import com.xjay512.zettashare.platform.PermissionHelper
import com.xjay512.zettashare.transfer.PendingManualWifiJoinUi
import com.xjay512.zettashare.transfer.PendingOfferUi
import com.xjay512.zettashare.transfer.PendingSasUi
import com.xjay512.zettashare.transfer.SessionUiState
import dev.offlineshare.protocol.TransferDirection
import dev.offlineshare.transport.TransportRequirement
import java.util.Locale

fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.US, "%.2f GB", gb)
}

fun formatEtaSeconds(remainingBytes: Long, bytesPerSec: Long): String {
    if (bytesPerSec <= 0L || remainingBytes <= 0L) return "--"
    val sec = remainingBytes / bytesPerSec
    return when {
        sec < 60 -> "${sec}s"
        sec < 3600 -> "${sec / 60}m ${sec % 60}s"
        else -> "${sec / 3600}h ${(sec % 3600) / 60}m"
    }
}

@Composable
fun PickedFileRow(
    file: PickedFile,
    thumbnailCache: ThumbnailCache,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var thumb by remember(file.uri) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(file.uri) {
        thumb = thumbnailCache.load(context, file.uri, file.mimeType)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = thumb
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = file.displayName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                )
            } else {
                Text(
                    text = file.mimeType.substringBefore('/').uppercase(Locale.US).take(4),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = if (file.relativePath != file.displayName) file.relativePath else file.displayName,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = file.inlineTextPayload?.replace('\n', ' ')?.take(60) ?: formatBytes(file.sizeBytes),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
fun PermissionRationaleCard(
    rationale: String,
    onRequest: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(text = rationale, style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onRequest, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.grant_permission))
                }
                OutlinedButton(onClick = onOpenSettings, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.open_settings))
                }
            }
        }
    }
}

@Composable
fun RequirementFixCards(
    requirements: List<TransportRequirement>,
    onRetry: () -> Unit,
    onRequestPermission: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (req in requirements.distinct()) {
            when (req) {
                is TransportRequirement.ActiveVpnConflict -> ActionFixCard(
                    message = stringResource(R.string.vpn_warning),
                    primaryActionLabel = stringResource(R.string.open_vpn),
                    onPrimaryAction = { PermissionHelper.openVpnSettings(context) },
                    secondaryActionLabel = stringResource(R.string.action_refresh),
                    onSecondaryAction = onRetry,
                    isError = false,
                )
                is TransportRequirement.WifiDisabled -> ActionFixCard(
                    message = stringResource(R.string.wifi_off_warning),
                    primaryActionLabel = stringResource(R.string.open_wifi),
                    onPrimaryAction = { PermissionHelper.openWifiPanelOrSettings(context) },
                    secondaryActionLabel = stringResource(R.string.action_refresh),
                    onSecondaryAction = onRetry,
                    isError = true,
                )
                is TransportRequirement.LocationToggleDisabled -> ActionFixCard(
                    message = stringResource(R.string.location_off_warning),
                    primaryActionLabel = stringResource(R.string.open_location),
                    onPrimaryAction = { PermissionHelper.openLocationSettings(context) },
                    secondaryActionLabel = stringResource(R.string.action_refresh),
                    onSecondaryAction = onRetry,
                    isError = true,
                )
                is TransportRequirement.HotspotConflict -> ActionFixCard(
                    message = stringResource(R.string.hotspot_conflict_warning),
                    primaryActionLabel = stringResource(R.string.open_hotspot),
                    onPrimaryAction = { PermissionHelper.openHotspotSettings(context) },
                    secondaryActionLabel = stringResource(R.string.action_refresh),
                    onSecondaryAction = onRetry,
                    isError = true,
                )
                is TransportRequirement.Permission -> {
                    val rationale = if (req.androidPermission == Manifest.permission.ACCESS_LOCAL_NETWORK) {
                        stringResource(R.string.rationale_local_network)
                    } else {
                        stringResource(R.string.rationale_nearby_wifi)
                    }
                    PermissionRationaleCard(
                        rationale = rationale,
                        onRequest = { onRequestPermission?.invoke(req.androidPermission) ?: onRetry() },
                        onOpenSettings = { PermissionHelper.openAppSettings(context) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ActionFixCard(
    message: String,
    primaryActionLabel: String,
    onPrimaryAction: () -> Unit,
    secondaryActionLabel: String,
    onSecondaryAction: () -> Unit,
    isError: Boolean,
) {
    val containerColor = if (isError) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.tertiaryContainer
    }
    Card(colors = CardDefaults.cardColors(containerColor = containerColor)) {
        Column(
            modifier = Modifier.padding(14.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(text = message, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onPrimaryAction) {
                    Text(primaryActionLabel)
                }
                OutlinedButton(onClick = onSecondaryAction) {
                    Text(secondaryActionLabel)
                }
            }
        }
    }
}

@Composable
fun SessionStateOverlay(
    state: SessionUiState,
    onRespondSas: (Boolean) -> Unit,
    onRespondOffer: (Boolean, Boolean) -> Unit,
    onRespondManualWifiJoin: (Boolean) -> Unit = {},
    onRequestPermission: ((String) -> Unit)? = null,
    onPreferWifiDirect: (() -> Unit)? = null,
    onCancel: () -> Unit,
    onResetToIdle: () -> Unit,
) {
    when (state) {
        is SessionUiState.AwaitingManualWifiJoin -> ManualWifiJoinDialog(
            prompt = state.prompt,
            onConfirm = { onRespondManualWifiJoin(true) },
            onCancel = { onRespondManualWifiJoin(false) },
        )
        is SessionUiState.AwaitingSasConfirm -> SasConfirmDialog(
            sas = state.sas,
            onAccept = { onRespondSas(true) },
            onReject = { onRespondSas(false) },
        )
        is SessionUiState.AwaitingOfferConfirm -> OfferConfirmDialog(
            pending = state.pending,
            onAccept = { trust -> onRespondOffer(true, trust) },
            onReject = { onRespondOffer(false, false) },
        )
        is SessionUiState.Connecting -> Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = state.stageLabel?.let { "Connecting via $it..." } ?: "Connecting securely...",
                    style = MaterialTheme.typography.titleMedium,
                )
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = onCancel) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        }
        is SessionUiState.Transferring -> {
            val p = state.progress
            val totalRatio = if (p.totalBytes > 0) {
                (p.totalBytesTransferred.toFloat() / p.totalBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                1f
            }
            val fileRatio = if (p.currentFileTotalBytes > 0) {
                (p.currentFileBytes.toFloat() / p.currentFileTotalBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                1f
            }
            val remaining = (p.totalBytes - p.totalBytesTransferred).coerceAtLeast(0L)
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = if (p.direction == TransferDirection.SENDING) {
                                stringResource(R.string.action_send)
                            } else {
                                stringResource(R.string.action_receive)
                            },
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = state.transportLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Text(
                        text = "${p.currentFileIndex}/${p.totalFiles}: ${p.currentFileName}",
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    LinearProgressIndicator(
                        progress = { fileRatio },
                        modifier = Modifier.fillMaxWidth().semantics {
                            contentDescription = "File progress ${(fileRatio * 100).toInt()} percent"
                        },
                    )
                    Text(
                        text = "${formatBytes(p.totalBytesTransferred)} / ${formatBytes(p.totalBytes)} • " +
                            "${formatBytes(p.bytesPerSecond)}/s • ETA ${formatEtaSeconds(remaining, p.bytesPerSecond)}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    LinearProgressIndicator(
                        progress = { totalRatio },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (state.slowLanHint) {
                        Text(
                            text = stringResource(R.string.slow_lan_suggestion),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            }
        }
        is SessionUiState.Completed -> Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "${state.result.filesTransferred} files • ${formatBytes(state.result.totalBytes)}",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = "${formatBytes(state.result.averageBytesPerSec)}/s (${state.transportLabel})",
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (state.direction == TransferDirection.RECEIVING) {
                    Text(
                        text = stringResource(R.string.saved_location_note),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    val ctx = LocalContext.current
                    for (txt in state.receivedTexts) {
                        val preview = txt.textPreview.orEmpty()
                        var copied by remember(preview) { mutableStateOf(false) }
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        ) {
                            Column(modifier = Modifier.padding(10.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = preview,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 4,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                OutlinedButton(
                                    onClick = {
                                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        cm?.setPrimaryClip(ClipData.newPlainText("Zetta Share", preview))
                                        copied = true
                                    },
                                ) {
                                    Text(
                                        if (copied) stringResource(R.string.copied_passphrase) else stringResource(R.string.copy_text),
                                    )
                                }
                            }
                        }
                    }
                }
                if (state.slowLanHint) {
                    Text(
                        text = stringResource(R.string.slow_lan_suggestion),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (onPreferWifiDirect != null) {
                        OutlinedButton(onClick = onPreferWifiDirect, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.use_wifi_direct_next))
                        }
                    }
                }
                Button(onClick = onResetToIdle, modifier = Modifier.fillMaxWidth()) {
                    Text("OK")
                }
            }
        }
        is SessionUiState.Failed -> Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text = state.message, style = MaterialTheme.typography.bodyMedium)
                if (state.missingRequirements.isNotEmpty()) {
                    RequirementFixCards(
                        requirements = state.missingRequirements,
                        onRetry = onResetToIdle,
                        onRequestPermission = onRequestPermission,
                    )
                }
                if (state.logs.isNotEmpty()) {
                    Text(
                        text = state.logs.joinToString("\n") {
                            "${it.transportType}: ${it.stage} -> ${it.reasonCode} (${it.elapsedMs}ms)"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                OutlinedButton(onClick = onResetToIdle, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.action_back))
                }
            }
        }
        else -> Unit
    }
}

@Composable
private fun ManualWifiJoinDialog(
    prompt: PendingManualWifiJoinUi,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    var copied by remember(prompt.passphrase) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.manual_wifi_join_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.manual_wifi_join_body), style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = "SSID: ${prompt.ssid}",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = "Passphrase: ${prompt.passphrase}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("Zetta Share Wi-Fi", prompt.passphrase))
                            copied = true
                        },
                    ) {
                        Text(
                            if (copied) {
                                stringResource(R.string.copied_passphrase)
                            } else {
                                stringResource(R.string.copy_passphrase)
                            },
                        )
                    }
                    OutlinedButton(onClick = { PermissionHelper.openWifiPanelOrSettings(context) }) {
                        Text(stringResource(R.string.open_wifi))
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onConfirm) { Text(stringResource(R.string.action_continue)) }
        },
        dismissButton = {
            OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun SasConfirmDialog(
    sas: PendingSasUi,
    onAccept: () -> Unit,
    onReject: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onReject,
        title = { Text(sas.peerName) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Confirm the exact same 6-digit code on both phones:",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = sas.sixDigitCode.chunked(3).joinToString(" "),
                    style = MaterialTheme.typography.displaySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                    ),
                )
            }
        },
        confirmButton = {
            Button(onClick = onAccept) { Text(stringResource(R.string.action_accept)) }
        },
        dismissButton = {
            OutlinedButton(onClick = onReject) { Text(stringResource(R.string.action_reject)) }
        },
    )
}

@Composable
private fun OfferConfirmDialog(
    pending: PendingOfferUi,
    onAccept: (Boolean) -> Unit,
    onReject: () -> Unit,
) {
    var trustChecked by remember(pending.peerCertFpHex) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onReject,
        title = {
            Column {
                Text("${pending.peerName} -> ${pending.offer.items.size} items")
                if (pending.isTrustedDevice) {
                    Text(
                        text = stringResource(R.string.trusted_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Total: ${formatBytes(pending.offer.totalBytes)} • Free: ${formatBytes(pending.availableFreeBytes)}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                LazyColumn(modifier = Modifier.height(150.dp)) {
                    items(pending.offer.items.take(50)) { item ->
                        Text(
                            text = "${item.relativePath} (${formatBytes(item.sizeBytes)})",
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (pending.peerCertFpHex != null && !pending.isTrustedDevice) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Checkbox(checked = trustChecked, onCheckedChange = { trustChecked = it })
                        Text(
                            text = stringResource(R.string.trust_device_checkbox),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onAccept(trustChecked) }) { Text(stringResource(R.string.action_accept)) }
        },
        dismissButton = {
            OutlinedButton(onClick = onReject) { Text(stringResource(R.string.action_reject)) }
        },
    )
}
