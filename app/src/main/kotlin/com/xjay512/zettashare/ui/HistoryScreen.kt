package com.xjay512.zettashare.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
    showBackArrow: Boolean = false,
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
            .background(MaterialTheme.colorScheme.background),
    ) {
        // Zapya Clean Flat Header matching TransferHistoryActivity
        Surface(color = MaterialTheme.colorScheme.surface) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .padding(horizontal = 12.dp),
                ) {
                    if (showBackArrow) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .clickable(onClick = onBack)
                                .align(Alignment.CenterStart),
                            contentAlignment = Alignment.Center,
                        ) {
                            ZettaIcon(ZettaIconKind.BACK_ARROW, tint = MaterialTheme.colorScheme.onSurface, size = 22.dp)
                        }
                    }
                    Text(
                        text = stringResource(R.string.action_history),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.Center),
                    )
                    if (selectedTab == 0 && transfers.isNotEmpty()) {
                        TextButton(
                            onClick = { controller.clearTransferHistory() },
                            modifier = Modifier.align(Alignment.CenterEnd),
                        ) {
                            Text(stringResource(R.string.clear_history), color = ZettaColors.AccentCoral)
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(26.dp),
                ) {
                    UnderlineTabItem(
                        label = "${stringResource(R.string.history_tab_transfers)} (${transfers.size})",
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                    )
                    UnderlineTabItem(
                        label = "${stringResource(R.string.history_tab_trusted)} (${trustedDevices.size})",
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            if (selectedTab == 0) {
                if (transfers.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(64.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceVariant),
                                contentAlignment = Alignment.Center,
                            ) {
                                ZettaIcon(
                                    kind = ZettaIconKind.HISTORY_CLOCK,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    size = 30.dp,
                                )
                            }
                            Text(
                                text = stringResource(R.string.received_files_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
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
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(64.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceVariant),
                                contentAlignment = Alignment.Center,
                            ) {
                                ZettaIcon(
                                    kind = ZettaIconKind.SHIELD_TRUST,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    size = 30.dp,
                                )
                            }
                            Text(
                                text = stringResource(R.string.trusted_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 24.dp),
                            )
                        }
                    }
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
}

@Composable
private fun UnderlineTabItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(top = 8.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) MaterialTheme.colorScheme.onSurface else ZettaColors.LightTabUnselected,
        )
        Box(
            modifier = Modifier
                .padding(top = 8.dp)
                .width(34.dp)
                .height(2.5.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(if (selected) MaterialTheme.colorScheme.onSurface else Color.Transparent),
        )
    }
}

@Composable
private fun TransferHistoryCard(
    record: TransferHistoryRecord,
    context: Context,
) {
    val isSending = record.direction == TransferDirection.SENDING.name
    val dirLabel = if (isSending) stringResource(R.string.action_send) else stringResource(R.string.action_receive)
    val timeText = remember(record.createdUtcMs) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(record.createdUtcMs))
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(if (isSending) ZettaColors.SendStart else ZettaColors.SkyCyan),
                    contentAlignment = Alignment.Center,
                ) {
                    ZettaIcon(
                        kind = if (isSending) ZettaIconKind.SEND_PLANE else ZettaIconKind.RECEIVE_TRAY,
                        tint = Color.White,
                        size = 20.dp,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "$dirLabel • ${record.peerName}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "${record.totalFiles} items • ${formatBytes(record.totalBytes)} • $timeText",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (record.status == "COMPLETED") {
                        ZettaColors.PhotoGreen.copy(alpha = 0.14f)
                    } else {
                        MaterialTheme.colorScheme.errorContainer
                    },
                ) {
                    Text(
                        text = record.status,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (record.status == "COMPLETED") ZettaColors.PhotoGreen else MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                    )
                }
            }

            Text(
                text = "${formatBytes(record.avgBytesPerSec)}/s • ${record.transportLabel}",
                style = MaterialTheme.typography.labelSmall,
                color = ZettaColors.RoyalBlue,
            )

            record.items.take(4).forEach { item ->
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
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(ZettaColors.PhotoGreen),
                    contentAlignment = Alignment.Center,
                ) {
                    ZettaIcon(ZettaIconKind.SHIELD_TRUST, tint = Color.White, size = 20.dp)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(device.deviceName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "${device.certFpHex.take(14)}… • $lastSeen",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onRemove) {
                    Text(stringResource(R.string.remove_trust), color = ZettaColors.AccentCoral)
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
