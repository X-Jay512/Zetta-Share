package com.xjay512.zettashare.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.xjay512.zettashare.R
import dev.offlineshare.transport.MergedNearbyPeer
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Animated Sonar Radar card (Zapya #465BFC -> #16B6FA concentric sonar rings) placing the
 * local device at the center and discovered Wi-Fi LAN / BLE peers as tappable glowing orbs.
 */
@Composable
fun RadarSonarCard(
    localNickname: String,
    peers: List<MergedNearbyPeer>,
    onPeerSelected: (MergedNearbyPeer) -> Unit,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "sonar")
    val pulse by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2_400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pulse",
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(250.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(
                Brush.verticalGradient(listOf(ZettaColors.RadarBgTop, ZettaColors.RadarBgBottom)),
            )
            .padding(14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val maxR = size.minDimension * 0.46f

            for (factor in listOf(0.40f, 0.68f, 0.96f)) {
                drawCircle(
                    color = ZettaColors.RadarRingStroke.copy(alpha = 0.55f),
                    radius = maxR * factor,
                    center = center,
                    style = Stroke(width = 1.4.dp.toPx()),
                )
            }
            // Dual-phase smooth expanding sonar ripple
            for (phaseOffset in listOf(0f, 0.5f)) {
                val p = (pulse + phaseOffset) % 1f
                drawCircle(
                    brush = ZettaColors.RadarPulseGradient,
                    radius = maxR * (0.24f + 0.74f * p),
                    center = center,
                    alpha = (1f - p) * 0.75f,
                    style = Stroke(width = 2.2.dp.toPx()),
                )
            }
        }

        Text(
            text = stringResource(R.string.radar_tap_to_join),
            style = MaterialTheme.typography.labelMedium,
            color = Color.White.copy(alpha = 0.88f),
            modifier = Modifier.align(Alignment.TopCenter),
        )

        // Center Local Device Avatar Badge
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier
                    .size(58.dp)
                    .clip(CircleShape)
                    .background(ZettaColors.SendGradient),
                contentAlignment = Alignment.Center,
            ) {
                ZettaIcon(ZettaIconKind.PHONE, tint = Color.White, size = 28.dp)
            }
            Text(
                text = localNickname,
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
        }

        // Orbiting discovered peers
        val density = LocalDensity.current
        val radiusPx = with(density) { 80.dp.toPx() }
        peers.take(4).forEachIndexed { idx, peer ->
            val angleRad = Math.toRadians((-145 + idx * 95).toDouble())
            val dx = (cos(angleRad) * radiusPx).roundToInt()
            val dy = (sin(angleRad) * radiusPx).roundToInt()

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .offset { IntOffset(dx, dy) }
                    .width(82.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onPeerSelected(peer) }
                    .padding(4.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = ZettaColors.SkyCyan,
                    border = BorderStroke(2.dp, Color.White.copy(alpha = 0.9f)),
                    modifier = Modifier.size(44.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = peer.displayName.firstOrNull()?.uppercase() ?: "P",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                Text(
                    text = peer.displayName,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Crisp non-truncated quick-connect strip below the Radar (Scan QR, Show QR, NFC Tap, Manual IP).
 */
@Composable
fun QuickConnectGrid(
    nfcSupported: Boolean,
    nfcEnabled: Boolean,
    onScanQr: () -> Unit,
    onReverseQr: () -> Unit,
    onNfcAction: () -> Unit,
    onToggleManualIp: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            ConnectTile(
                icon = ZettaIconKind.QR_CODE,
                label = stringResource(R.string.scan_qr_action),
                tint = ZettaColors.RoyalBlue,
                onClick = onScanQr,
            )
            ConnectTile(
                icon = ZettaIconKind.CREATE_GROUP,
                label = stringResource(R.string.show_qr_action),
                tint = ZettaColors.SkyCyan,
                onClick = onReverseQr,
            )
            if (nfcSupported) {
                ConnectTile(
                    icon = ZettaIconKind.NFC_WAVE,
                    label = stringResource(R.string.nfc_short),
                    tint = if (nfcEnabled) ZettaColors.PhotoGreen else ZettaColors.DocAmber,
                    onClick = onNfcAction,
                )
            }
            ConnectTile(
                icon = ZettaIconKind.RADAR_SONAR,
                label = stringResource(R.string.manual_ip_short),
                tint = ZettaColors.VideoViolet,
                onClick = onToggleManualIp,
            )
        }
    }
}

@Composable
private fun ConnectTile(
    icon: ZettaIconKind,
    label: String,
    tint: Color,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .width(84.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(tint.copy(alpha = 0.13f)),
            contentAlignment = Alignment.Center,
        ) {
            ZettaIcon(kind = icon, tint = tint, size = 22.dp)
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
