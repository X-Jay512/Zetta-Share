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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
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
 * Animated Sonar Radar card (Zapya #465BFC -> #16B6FA concentric sonar rings + live rotating radar
 * beam) with the center device orb anchored cleanly at the geometric center of the rings.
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
            animation = tween(durationMillis = 2_200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pulse",
    )
    val sweepAngle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 3_600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "sweep",
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(264.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(
                Brush.verticalGradient(listOf(ZettaColors.RadarBgTop, ZettaColors.RadarBgBottom)),
            )
            .padding(14.dp),
    ) {
        Text(
            text = stringResource(R.string.radar_tap_to_join),
            style = MaterialTheme.typography.labelMedium,
            color = Color.White.copy(alpha = 0.90f),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 2.dp),
        )

        // Centered radar square area below the header caption so rings never overlap text
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val maxR = size.minDimension * 0.44f

                // Continuous rotating radar sweep beam + bright edge ray
                rotate(degrees = sweepAngle, pivot = center) {
                    drawArc(
                        brush = Brush.sweepGradient(
                            0.0f to Color.Transparent,
                            0.72f to Color.Transparent,
                            0.94f to ZettaColors.SkyCyan.copy(alpha = 0.24f),
                            1.0f to ZettaColors.SkyCyan.copy(alpha = 0.48f),
                            center = center,
                        ),
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = true,
                        topLeft = Offset(center.x - maxR, center.y - maxR),
                        size = Size(maxR * 2f, maxR * 2f),
                    )
                    drawLine(
                        color = ZettaColors.SkyCyan.copy(alpha = 0.85f),
                        start = center,
                        end = Offset(center.x + maxR, center.y),
                        strokeWidth = 2.dp.toPx(),
                    )
                }

                for (factor in listOf(0.42f, 0.71f, 1.0f)) {
                    drawCircle(
                        color = ZettaColors.RadarRingStroke.copy(alpha = 0.65f),
                        radius = maxR * factor,
                        center = center,
                        style = Stroke(width = 1.4.dp.toPx()),
                    )
                }

                // Dual-phase smooth expanding sonar ripple
                for (phaseOffset in listOf(0f, 0.5f)) {
                    val p = (pulse + phaseOffset) % 1f
                    drawCircle(
                        color = ZettaColors.SkyCyan.copy(alpha = (1f - p) * 0.82f),
                        radius = maxR * (0.26f + 0.74f * p),
                        center = center,
                        style = Stroke(width = 2.4.dp.toPx()),
                    )
                }
            }

            // Center Local Device Orb anchored STRICTLY at geometric center (0,0)
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(ZettaColors.SendGradient),
                contentAlignment = Alignment.Center,
            ) {
                ZettaIcon(ZettaIconKind.PHONE, tint = Color.White, size = 27.dp)
            }

            // Nickname badge cleanly below the center orb without pulling the orb upwards
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = ZettaColors.RadarBgBottom.copy(alpha = 0.85f),
                modifier = Modifier
                    .align(Alignment.Center)
                    .offset(y = 41.dp),
            ) {
                Text(
                    text = localNickname,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }

            // Orbiting discovered peers
            val density = LocalDensity.current
            val radiusPx = with(density) { 74.dp.toPx() }
            peers.take(4).forEachIndexed { idx, peer ->
                val angleRad = Math.toRadians((-145 + idx * 95).toDouble())
                val dx = (cos(angleRad) * radiusPx).roundToInt()
                val dy = (sin(angleRad) * radiusPx).roundToInt()

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .align(Alignment.Center)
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
