package com.xjay512.zettashare.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.xjay512.zettashare.R
import com.xjay512.zettashare.data.TransferHistoryRecord
import com.xjay512.zettashare.data.TrustedDeviceRecord
import com.xjay512.zettashare.transfer.ZettaShareSessionController
import dev.offlineshare.protocol.TransferDirection
import java.text.DateFormat
import java.util.Date

@Composable
fun HistoryScreen(
    controller: ZettaShareSessionController,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val transfers by controller.transferHistory.collectAsStateWithLifecycle()
    val trustedDevices by controller.trustedDevices.collectAsStateWithLifecycle()
    var selectedTab by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        controller.refreshHistory()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.action_history), style = MaterialTheme.typography.headlineSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (selectedTab == 0 && transfers.isNotEmpty()) {
                    TextButton(onClick = { controller.clearTransferHistory() }) {
                        Text(stringResource(R.string.clear_history))
                    }
                }
                TextButton(onClick = onBack) { Text(stringResource(R.string.action_back)) }
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (selectedTab == 0) {
                Button(onClick = { selectedTab = 0 }, modifier = Modifier.weight(1f)) {
                    Text("${stringResource(R.string.history_tab_transfers)} (${transfers.size})")
                }
                OutlinedButton(onClick = { selectedTab = 1 }, modifier = Modifier.weight(1f)) {
                    Text("${stringResource(R.string.history_tab_trusted)} (${trustedDevices.size})")
                }
            } else {
                OutlinedButton(onClick = { selectedTab = 0 }, modifier = Modifier.weight(1f)) {
                    Text("${stringResource(R.string.history_tab_transfers)} (${transfers.size})")
                }
                Button(onClick = { selectedTab = 1 }, modifier = Modifier.weight(1f)) {
                    Text("${stringResource(R.string.history_tab_trusted)} (${trustedDevices.size})")
                }
            }
        }

        if (selectedTab == 0) {
            if (transfers.isEmpty()) {
                Text(
                    text = stringResource(R.string.history_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 16.dp),
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(transfers, key = { it.id }) { record ->
                        TransferHistoryCard(record = record, context = context)
                    }
                }
            }
        } else {
            if (trustedDevices.isEmpty()) {
                Text(
                    text = stringResource(R.string.trusted_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 16.dp),
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(trustedDevices, key = { it.certFpHex }) { device ->
                        TrustedDeviceCard(
                            device = device,
                            onToggleAutoAccept = { checked ->
                                controller.toggleTrustedAutoAccept(device.certFpHex, checked)
                            },
                            onRemove = { controller.removeTrustedDevice(device.certFpHex) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TransferHistoryCard(
    record: TransferHistoryRecord,
    context: Context,
) {
    val dirLabel = if (record.direction == TransferDirection.SENDING.name) {
        stringResource(R.string.action_send)
    } else {
        stringResource(R.string.action_receive)
    }
    val timeText = remember(record.createdUtcMs) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(record.createdUtcMs))
    }
    val containerColor = if (record.status == "COMPLETED") {
        MaterialTheme.colorScheme.surfaceVariant
    } else {
        MaterialTheme.colorScheme.errorContainer
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = "$dirLabel • ${record.peerName}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = record.status,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = "${record.totalFiles} items • ${formatBytes(record.totalBytes)} • " +
                    "${formatBytes(record.avgBytesPerSec)}/s (${record.transportLabel})",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = timeText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            record.items.take(5).forEach { item ->
                Text(
                    text = "• ${item.relativePath} (${formatBytes(item.sizeBytes)})",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val preview = item.textPreview
                if (!preview.isNullOrBlank()) {
                    var copied by remember(preview) { mutableStateOf(false) }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = preview.replace('\n', ' '),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("Zetta Share", preview))
                                copied = true
                            },
                        ) {
                            Text(if (copied) stringResource(R.string.copied_passphrase) else stringResource(R.string.copy_text))
                        }
                    }
                }
            }
            if (record.items.size > 5) {
                Text(
                    text = "+${record.items.size - 5} more items",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun TrustedDeviceCard(
    device: TrustedDeviceRecord,
    onToggleAutoAccept: (Boolean) -> Unit,
    onRemove: () -> Unit,
) {
    val lastSeen = remember(device.lastSeenUtcMs) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(device.lastSeenUtcMs))
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(device.deviceName, style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = "SHA-256: ${device.certFpHex.take(16)}… • $lastSeen",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onRemove) {
                    Text(stringResource(R.string.remove_trust))
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.auto_accept_label), style = MaterialTheme.typography.bodySmall)
                Switch(checked = device.autoAccept, onCheckedChange = onToggleAutoAccept)
            }
        }
    }
}
