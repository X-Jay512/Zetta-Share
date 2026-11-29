package com.xjay512.zettashare.ui

import android.os.Environment
import android.os.StatFs
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.xjay512.zettashare.R
import com.xjay512.zettashare.data.TransferHistoryRecord
import com.xjay512.zettashare.transfer.ZettaShareSessionController
import dev.offlineshare.protocol.TransferDirection
import dev.offlineshare.transport.MergedNearbyPeer

enum class HomeFileTab {
    PHOTOS,
    VIDEOS,
    AUDIO,
    FILES,
    TEXT,
}

@Composable
fun HomeDashboardScreen(
    controller: ZettaShareSessionController,
    onSend: () -> Unit,
    onReceive: () -> Unit,
    onOpenRadarConnect: () -> Unit,
    onOpenSelectFiles: (HomeFileTab) -> Unit,
    onOpenHistory: () -> Unit,
    onOpenProfile: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val nearbyPeers by controller.mergedNearbyPeers.collectAsStateWithLifecycle()
    val history by controller.transferHistory.collectAsStateWithLifecycle()
    val groupMode by controller.homeGroupMode.collectAsStateWithLifecycle()
    var showMoreMenu by remember { mutableStateOf(false) }
    var showWebModeHint by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        controller.startNearbyDiscovery()
        controller.refreshHistory()
    }
    DisposableEffect(Unit) {
        onDispose { controller.stopNearbyDiscovery() }
    }

    val storageStats = remember {
        runCatching {
            val stat = StatFs(Environment.getDataDirectory().path)
            val total = stat.totalBytes
            val used = (total - stat.availableBytes).coerceAtLeast(0L)
            Triple(used, total, if (total > 0L) (used.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f)
        }.getOrElse { Triple(0L, 1L, 0f) }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // Zapya 7.1.1 Clean Flat Header (Home centered + History & '+' action icons on right)
        Surface(
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .padding(horizontal = 14.dp),
            ) {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .semantics { heading() },
                )
                Row(
                    modifier = Modifier.align(Alignment.CenterEnd),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onOpenHistory),
                        contentAlignment = Alignment.Center,
                    ) {
                        ZettaIcon(
                            kind = ZettaIconKind.HISTORY_CLOCK,
                            tint = MaterialTheme.colorScheme.onSurface,
                            size = 22.dp,
                        )
                    }
                    Box {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .clickable { showMoreMenu = true },
                            contentAlignment = Alignment.Center,
                        ) {
                            ZettaIcon(
                                kind = ZettaIconKind.PLUS_CIRCLE,
                                tint = MaterialTheme.colorScheme.onSurface,
                                size = 22.dp,
                            )
                        }
                        DropdownMenu(
                            expanded = showMoreMenu,
                            onDismissRequest = { showMoreMenu = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.scan_qr_action)) },
                                onClick = {
                                    showMoreMenu = false
                                    onOpenRadarConnect()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.open_radar)) },
                                onClick = {
                                    showMoreMenu = false
                                    onOpenRadarConnect()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.receive_no_app_button)) },
                                onClick = {
                                    showMoreMenu = false
                                    showWebModeHint = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_settings)) },
                                onClick = {
                                    showMoreMenu = false
                                    onOpenProfile()
                                },
                            )
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outline)

        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            val isWide = maxWidth >= 660.dp

            if (isWide) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        DualActionOrbsCard(
                            groupMode = groupMode,
                            onToggleMode = { controller.setHomeGroupMode(!groupMode) },
                            onPrimaryLeft = { if (groupMode) onReceive() else onSend() },
                            onPrimaryRight = { if (groupMode) onOpenRadarConnect() else onReceive() },
                        )
                        HomeFileSectionCard(
                            usedBytes = storageStats.first,
                            totalBytes = storageStats.second,
                            usedFraction = storageStats.third,
                            onSelectCategory = onOpenSelectFiles,
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        DevicesOnNetworkCard(
                            peers = nearbyPeers,
                            onOpenRadar = onOpenRadarConnect,
                        )
                        ReceivedFilesSummaryCard(
                            recent = history.filter { it.direction == TransferDirection.RECEIVING.name }.take(3),
                            onOpenHistory = onOpenHistory,
                        )
                        OfflineFeatureBannerCard(
                            onOpenFoldersAndText = { onOpenSelectFiles(HomeFileTab.TEXT) },
                        )
                    }
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    DualActionOrbsCard(
                        groupMode = groupMode,
                        onToggleMode = { controller.setHomeGroupMode(!groupMode) },
                        onPrimaryLeft = { if (groupMode) onReceive() else onSend() },
                        onPrimaryRight = { if (groupMode) onOpenRadarConnect() else onReceive() },
                    )
                    DevicesOnNetworkCard(
                        peers = nearbyPeers,
                        onOpenRadar = onOpenRadarConnect,
                    )
                    HomeFileSectionCard(
                        usedBytes = storageStats.first,
                        totalBytes = storageStats.second,
                        usedFraction = storageStats.third,
                        onSelectCategory = onOpenSelectFiles,
                    )
                    ReceivedFilesSummaryCard(
                        recent = history.filter { it.direction == TransferDirection.RECEIVING.name }.take(2),
                        onOpenHistory = onOpenHistory,
                    )
                    OfflineFeatureBannerCard(
                        onOpenFoldersAndText = { onOpenSelectFiles(HomeFileTab.TEXT) },
                    )
                }
            }
        }
    }

    if (showWebModeHint) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showWebModeHint = false },
            title = { Text(stringResource(R.string.receive_no_app_button)) },
            text = { Text(stringResource(R.string.web_mode_phase5_note)) },
            confirmButton = {
                TextButton(onClick = { showWebModeHint = false }) { Text("OK") }
            },
        )
    }
}

@Composable
private fun DualActionOrbsCard(
    groupMode: Boolean,
    onToggleMode: () -> Unit,
    onPrimaryLeft: () -> Unit,
    onPrimaryRight: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ZapyaDottedOrb(
                    label = stringResource(if (groupMode) R.string.create_group_label else R.string.send_upper),
                    icon = if (groupMode) ZettaIconKind.CREATE_GROUP else ZettaIconKind.SEND_PLANE,
                    ringColor = ZettaColors.SendStart,
                    fillBrush = ZettaColors.SendGradient,
                    onClick = onPrimaryLeft,
                )
                ZapyaDottedOrb(
                    label = stringResource(if (groupMode) R.string.join_group_label else R.string.receive_upper),
                    icon = if (groupMode) ZettaIconKind.JOIN_GROUP else ZettaIconKind.RECEIVE_TRAY,
                    ringColor = ZettaColors.SkyCyan,
                    fillBrush = ZettaColors.ReceiveGradient,
                    onClick = onPrimaryRight,
                )
            }

            // Signature Zapya [ Group | Send/Receive ] mode switch pill cleanly centered below
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .clickable(onClick = onToggleMode),
            ) {
                Row(
                    modifier = Modifier.padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val activePillColor = MaterialTheme.colorScheme.surface
                    val activeTint = MaterialTheme.colorScheme.onSurface
                    val mutedTint = MaterialTheme.colorScheme.onSurfaceVariant

                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (groupMode) activePillColor else Color.Transparent)
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                    ) {
                        ZettaIcon(
                            kind = ZettaIconKind.CREATE_GROUP,
                            tint = if (groupMode) activeTint else mutedTint,
                            size = 18.dp,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (!groupMode) activePillColor else Color.Transparent)
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                    ) {
                        ZettaIcon(
                            kind = ZettaIconKind.SWAP_ARROWS,
                            tint = if (!groupMode) activeTint else mutedTint,
                            size = 18.dp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ZapyaDottedOrb(
    label: String,
    icon: ZettaIconKind,
    ringColor: Color,
    fillBrush: Brush,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Box(
            modifier = Modifier.size(106.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.matchParentSize()) {
                drawCircle(
                    color = ringColor,
                    style = Stroke(
                        width = 3.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 9f), 0f),
                    ),
                )
            }
            Box(
                modifier = Modifier
                    .size(88.dp)
                    .clip(CircleShape)
                    .background(fillBrush),
                contentAlignment = Alignment.Center,
            ) {
                ZettaIcon(kind = icon, tint = Color.White, size = 38.dp)
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun DevicesOnNetworkCard(
    peers: List<MergedNearbyPeer>,
    onOpenRadar: () -> Unit,
) {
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.devices_on_network),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                TextButton(onClick = onOpenRadar) {
                    Text(stringResource(R.string.more_label), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            if (peers.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = Color.Transparent,
                        border = BorderStroke(1.2.dp, ZettaColors.SkyCyan),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(onClick = onOpenRadar),
                    ) {
                        Text(
                            text = stringResource(R.string.search_connect_nearby),
                            style = MaterialTheme.typography.labelLarge,
                            color = ZettaColors.SkyCyan,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 9.dp),
                        )
                    }
                }
            } else {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(peers, key = { it.id }) { peer ->
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .width(72.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(onClick = onOpenRadar)
                                .padding(vertical = 4.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(46.dp)
                                    .clip(CircleShape)
                                    .background(ZettaColors.DocAmber),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = peer.displayName.firstOrNull()?.uppercase() ?: "P",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            Text(
                                text = peer.displayName,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeFileSectionCard(
    usedBytes: Long,
    totalBytes: Long,
    usedFraction: Float,
    onSelectCategory: (HomeFileTab) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = stringResource(R.string.file_section_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                CategoryOrbTile(
                    label = stringResource(R.string.category_photos),
                    color = ZettaColors.PhotoGreen,
                    icon = ZettaIconKind.PHOTO,
                    onClick = { onSelectCategory(HomeFileTab.PHOTOS) },
                    modifier = Modifier.weight(1f),
                )
                CategoryOrbTile(
                    label = stringResource(R.string.category_videos),
                    color = ZettaColors.VideoViolet,
                    icon = ZettaIconKind.VIDEO,
                    onClick = { onSelectCategory(HomeFileTab.VIDEOS) },
                    modifier = Modifier.weight(1f),
                )
                CategoryOrbTile(
                    label = stringResource(R.string.category_audio),
                    color = ZettaColors.MusicPink,
                    icon = ZettaIconKind.MUSIC_NOTE,
                    onClick = { onSelectCategory(HomeFileTab.AUDIO) },
                    modifier = Modifier.weight(1f),
                )
                CategoryOrbTile(
                    label = stringResource(R.string.category_files),
                    color = ZettaColors.AppCyan,
                    icon = ZettaIconKind.FOLDER,
                    onClick = { onSelectCategory(HomeFileTab.FILES) },
                    modifier = Modifier.weight(1f),
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onSelectCategory(HomeFileTab.FILES) }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ZettaIcon(kind = ZettaIconKind.PHONE, tint = ZettaColors.SkyCyan, size = 26.dp)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.internal_storage_title),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "${formatBytes(usedBytes)} / ${formatBytes(totalBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    LinearProgressIndicator(
                        progress = { usedFraction },
                        color = ZettaColors.SkyCyan,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                        gapSize = 0.dp,
                        drawStopIndicator = {},
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(999.dp)),
                    )
                }
                ZettaIcon(
                    kind = ZettaIconKind.CHEVRON_RIGHT,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    size = 18.dp,
                )
            }
        }
    }
}

@Composable
private fun CategoryOrbTile(
    label: String,
    color: Color,
    icon: ZettaIconKind,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(7.dp),
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(color),
            contentAlignment = Alignment.Center,
        ) {
            ZettaIcon(kind = icon, tint = Color.White, size = 22.dp)
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ReceivedFilesSummaryCard(
    recent: List<TransferHistoryRecord>,
    onOpenHistory: () -> Unit,
) {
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.received_files_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                TextButton(onClick = onOpenHistory) {
                    Text(stringResource(R.string.action_history))
                }
            }
            if (recent.isEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                        contentAlignment = Alignment.Center,
                    ) {
                        ZettaIcon(
                            kind = ZettaIconKind.HISTORY_CLOCK,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            size = 20.dp,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = stringResource(R.string.received_files_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                for (item in recent) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClick = onOpenHistory)
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.peerName,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${item.totalFiles} items • ${formatBytes(item.totalBytes)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = "${formatBytes(item.avgBytesPerSec)}/s",
                            style = MaterialTheme.typography.labelSmall,
                            color = ZettaColors.PhotoGreen,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OfflineFeatureBannerCard(
    onOpenFoldersAndText: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(ZettaColors.FeatureWarmGradient)
            .clickable(onClick = onOpenFoldersAndText)
            .padding(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.folder_transfer_card_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = ZettaColors.InkNavy,
                )
                Text(
                    text = stringResource(R.string.folder_transfer_card_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = ZettaColors.InkNavy.copy(alpha = 0.72f),
                )
            }
            Spacer(Modifier.width(10.dp))
            ZettaIcon(kind = ZettaIconKind.FOLDER, tint = ZettaColors.AccentCoral, size = 34.dp)
        }
    }
}
