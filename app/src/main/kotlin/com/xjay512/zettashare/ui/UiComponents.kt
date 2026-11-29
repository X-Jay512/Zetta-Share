package com.xjay512.zettashare.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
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
                text = file.displayName,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = formatBytes(file.sizeBytes),
                style = MaterialTheme.typography.bodySmall,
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
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (req in requirements.distinct()) {
            when (req) {
                is TransportRequirement.ActiveVpnConflict -> {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        ),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp).fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(R.string.vpn_warning),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { openNetworkSettings(context, Settings.ACTION_VPN_SETTINGS) }) {
                                Text(stringResource(R.string.open_settings))
                            }
                        }
                    }
                }
                is TransportRequirement.WifiDisabled -> {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.wifi_off_warning),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { openNetworkSettings(context, Settings.ACTION_WIFI_SETTINGS) }) {
                                    Text(stringResource(R.string.open_settings))
                                }
                                OutlinedButton(onClick = onRetry) {
                                    Text(stringResource(R.string.action_refresh))
                                }
                            }
                        }
                    }
                }
                is TransportRequirement.Permission -> {
                    PermissionRationaleCard(
                        rationale = stringResource(R.string.rationale_local_network),
                        onRequest = onRetry,
                        onOpenSettings = { PermissionHelper.openAppSettings(context) },
                    )
                }
                else -> Unit
            }
        }
    }
}

@Composable
fun SessionStateOverlay(
    state: SessionUiState,
    onRespondSas: (Boolean) -> Unit,
    onRespondOffer: (Boolean) -> Unit,
    onCancel: () -> Unit,
    onResetToIdle: () -> Unit,
) {
    when (state) {
        is SessionUiState.AwaitingSasConfirm -> SasConfirmDialog(
            sas = state.sas,
            onAccept = { onRespondSas(true) },
            onReject = { onRespondSas(false) },
        )
        is SessionUiState.AwaitingOfferConfirm -> OfferConfirmDialog(
            pending = state.pending,
            onAccept = { onRespondOffer(true) },
            onReject = { onRespondOffer(false) },
        )
        is SessionUiState.Connecting -> Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Connecting via TLS...", style = MaterialTheme.typography.titleMedium)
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
                }
                if (state.slowLanHint) {
                    Text(
                        text = stringResource(R.string.slow_lan_suggestion),
                        style = MaterialTheme.typography.bodySmall,
                    )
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
    onAccept: () -> Unit,
    onReject: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onReject,
        title = { Text("${pending.peerName} -> ${pending.offer.items.size} items") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Total: ${formatBytes(pending.offer.totalBytes)} • Free: ${formatBytes(pending.availableFreeBytes)}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                LazyColumn(modifier = Modifier.height(160.dp)) {
                    items(pending.offer.items.take(50)) { item ->
                        Text(
                            text = "${item.relativePath} (${formatBytes(item.sizeBytes)})",
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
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

private fun openNetworkSettings(context: Context, action: String) {
    val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
}
