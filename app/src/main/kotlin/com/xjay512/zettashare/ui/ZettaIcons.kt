package com.xjay512.zettashare.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Crisp custom vector/Canvas icons for Zetta Share (zero dependency on ~10 MB material-icons-extended).
 */
enum class ZettaIconKind {
    SEND_PLANE,
    RECEIVE_TRAY,
    CREATE_GROUP,
    JOIN_GROUP,
    SWAP_ARROWS,
    PHOTO,
    VIDEO,
    MUSIC_NOTE,
    FILE_DOC,
    FOLDER,
    ARCHIVE_ZIP,
    TEXT_NOTE,
    QR_CODE,
    NFC_WAVE,
    RADAR_SONAR,
    PHONE,
    HOME,
    HISTORY_CLOCK,
    SETTINGS_GEAR,
    PROFILE_SMILEY,
    SHIELD_TRUST,
    BACK_ARROW,
    PLUS_CIRCLE,
    SEARCH,
    EDIT_PENCIL,
    CHECK_CIRCLE,
    CHEVRON_RIGHT,
    CHEVRON_DOWN,
}

@Composable
fun ZettaIcon(
    kind: ZettaIconKind,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val strokeWidth = (w * 0.082f).coerceAtLeast(1.8f)
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)

        when (kind) {
            ZettaIconKind.SEND_PLANE -> {
                val p = Path().apply {
                    moveTo(w * 0.88f, h * 0.16f)
                    lineTo(w * 0.12f, h * 0.46f)
                    lineTo(w * 0.44f, h * 0.57f)
                    lineTo(w * 0.56f, h * 0.88f)
                    close()
                }
                drawPath(p, color = tint)
                drawLine(
                    color = tint.copy(alpha = 0.45f),
                    start = Offset(w * 0.88f, h * 0.16f),
                    end = Offset(w * 0.44f, h * 0.57f),
                    strokeWidth = strokeWidth,
                )
            }

            ZettaIconKind.RECEIVE_TRAY -> {
                drawLine(
                    tint,
                    Offset(w * 0.50f, h * 0.14f),
                    Offset(w * 0.50f, h * 0.58f),
                    strokeWidth = strokeWidth * 1.25f,
                    cap = StrokeCap.Round,
                )
                val arrow = Path().apply {
                    moveTo(w * 0.31f, h * 0.42f)
                    lineTo(w * 0.50f, h * 0.61f)
                    lineTo(w * 0.69f, h * 0.42f)
                }
                drawPath(arrow, color = tint, style = stroke)
                val tray = Path().apply {
                    moveTo(w * 0.16f, h * 0.56f)
                    lineTo(w * 0.16f, h * 0.82f)
                    lineTo(w * 0.84f, h * 0.82f)
                    lineTo(w * 0.84f, h * 0.56f)
                }
                drawPath(tray, color = tint, style = stroke)
            }

            ZettaIconKind.CREATE_GROUP -> {
                // Center person head + shoulders + two side heads
                drawCircle(tint, radius = w * 0.125f, center = Offset(w * 0.50f, h * 0.34f))
                drawCircle(tint, radius = w * 0.095f, center = Offset(w * 0.25f, h * 0.41f))
                drawCircle(tint, radius = w * 0.095f, center = Offset(w * 0.75f, h * 0.41f))
                val shoulders = Path().apply {
                    moveTo(w * 0.25f, h * 0.78f)
                    quadraticTo(w * 0.25f, h * 0.54f, w * 0.50f, h * 0.54f)
                    quadraticTo(w * 0.75f, h * 0.54f, w * 0.75f, h * 0.78f)
                    close()
                }
                drawPath(shoulders, color = tint)
                drawArc(
                    color = tint,
                    startAngle = 190f,
                    sweepAngle = 70f,
                    useCenter = false,
                    topLeft = Offset(w * 0.10f, h * 0.56f),
                    size = Size(w * 0.30f, h * 0.34f),
                    style = stroke,
                )
                drawArc(
                    color = tint,
                    startAngle = 280f,
                    sweepAngle = 70f,
                    useCenter = false,
                    topLeft = Offset(w * 0.60f, h * 0.56f),
                    size = Size(w * 0.30f, h * 0.34f),
                    style = stroke,
                )
            }

            ZettaIconKind.JOIN_GROUP -> {
                drawCircle(tint, radius = w * 0.145f, center = Offset(w * 0.42f, h * 0.34f))
                val body = Path().apply {
                    moveTo(w * 0.16f, h * 0.78f)
                    quadraticTo(w * 0.16f, h * 0.54f, w * 0.42f, h * 0.54f)
                    quadraticTo(w * 0.68f, h * 0.54f, w * 0.68f, h * 0.78f)
                    close()
                }
                drawPath(body, color = tint)
                // Plus badge on bottom-right
                drawLine(tint, Offset(w * 0.74f, h * 0.54f), Offset(w * 0.74f, h * 0.76f), strokeWidth, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.63f, h * 0.65f), Offset(w * 0.85f, h * 0.65f), strokeWidth, StrokeCap.Round)
            }

            ZettaIconKind.SWAP_ARROWS -> {
                drawLine(tint, Offset(w * 0.18f, h * 0.36f), Offset(w * 0.80f, h * 0.36f), strokeWidth, StrokeCap.Round)
                val topHead = Path().apply {
                    moveTo(w * 0.64f, h * 0.22f)
                    lineTo(w * 0.82f, h * 0.36f)
                    lineTo(w * 0.64f, h * 0.50f)
                }
                drawPath(topHead, color = tint, style = stroke)
                drawLine(tint, Offset(w * 0.20f, h * 0.66f), Offset(w * 0.82f, h * 0.66f), strokeWidth, StrokeCap.Round)
                val botHead = Path().apply {
                    moveTo(w * 0.36f, h * 0.52f)
                    lineTo(w * 0.18f, h * 0.66f)
                    lineTo(w * 0.36f, h * 0.80f)
                }
                drawPath(botHead, color = tint, style = stroke)
            }

            ZettaIconKind.PHOTO -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.14f, h * 0.18f),
                    size = Size(w * 0.72f, h * 0.64f),
                    cornerRadius = CornerRadius(w * 0.12f, w * 0.12f),
                    style = stroke,
                )
                drawCircle(tint, radius = w * 0.08f, center = Offset(w * 0.34f, h * 0.38f))
                val hill = Path().apply {
                    moveTo(w * 0.18f, h * 0.76f)
                    lineTo(w * 0.44f, h * 0.52f)
                    lineTo(w * 0.58f, h * 0.66f)
                    lineTo(w * 0.70f, h * 0.55f)
                    lineTo(w * 0.84f, h * 0.76f)
                }
                drawPath(hill, color = tint, style = stroke)
            }

            ZettaIconKind.VIDEO -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.12f, h * 0.24f),
                    size = Size(w * 0.56f, h * 0.52f),
                    cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
                    style = stroke,
                )
                val cam = Path().apply {
                    moveTo(w * 0.68f, h * 0.40f)
                    lineTo(w * 0.88f, h * 0.28f)
                    lineTo(w * 0.88f, h * 0.72f)
                    lineTo(w * 0.68f, h * 0.60f)
                    close()
                }
                drawPath(cam, color = tint, style = stroke)
            }

            ZettaIconKind.MUSIC_NOTE -> {
                drawCircle(tint, radius = w * 0.11f, center = Offset(w * 0.30f, h * 0.72f))
                drawCircle(tint, radius = w * 0.11f, center = Offset(w * 0.70f, h * 0.65f))
                val stem = Path().apply {
                    moveTo(w * 0.41f, h * 0.72f)
                    lineTo(w * 0.41f, h * 0.24f)
                    lineTo(w * 0.81f, h * 0.16f)
                    lineTo(w * 0.81f, h * 0.65f)
                }
                drawPath(stem, color = tint, style = stroke)
            }

            ZettaIconKind.FILE_DOC -> {
                val doc = Path().apply {
                    moveTo(w * 0.24f, h * 0.14f)
                    lineTo(w * 0.62f, h * 0.14f)
                    lineTo(w * 0.78f, h * 0.30f)
                    lineTo(w * 0.78f, h * 0.86f)
                    lineTo(w * 0.24f, h * 0.86f)
                    close()
                }
                drawPath(doc, color = tint, style = stroke)
                drawLine(tint, Offset(w * 0.35f, h * 0.48f), Offset(w * 0.66f, h * 0.48f), strokeWidth, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.35f, h * 0.65f), Offset(w * 0.60f, h * 0.65f), strokeWidth, StrokeCap.Round)
            }

            ZettaIconKind.FOLDER -> {
                // Clean Zapya-style rounded folder silhouette with top-left tab & inner fold crease
                val cr = w * 0.10f
                val body = Path().apply {
                    moveTo(w * 0.14f, h * 0.24f)
                    quadraticTo(w * 0.14f, h * 0.18f, w * 0.21f, h * 0.18f)
                    lineTo(w * 0.40f, h * 0.18f)
                    lineTo(w * 0.49f, h * 0.28f)
                    lineTo(w * 0.80f, h * 0.28f)
                    quadraticTo(w * 0.87f, h * 0.28f, w * 0.87f, h * 0.35f)
                    lineTo(w * 0.87f, h * 0.74f)
                    quadraticTo(w * 0.87f, h * 0.81f, w * 0.80f, h * 0.81f)
                    lineTo(w * 0.21f, h * 0.81f)
                    quadraticTo(w * 0.14f, h * 0.81f, w * 0.14f, h * 0.74f)
                    close()
                }
                drawPath(body, color = tint)
                drawLine(
                    color = Color.White.copy(alpha = 0.55f),
                    start = Offset(w * 0.23f, h * 0.39f),
                    end = Offset(w * 0.78f, h * 0.39f),
                    strokeWidth = (strokeWidth * 0.8f).coerceAtLeast(1.6f),
                    cap = StrokeCap.Round,
                )
            }

            ZettaIconKind.ARCHIVE_ZIP -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.20f, h * 0.14f),
                    size = Size(w * 0.60f, h * 0.72f),
                    cornerRadius = CornerRadius(w * 0.09f, w * 0.09f),
                    style = stroke,
                )
                for (step in 0..3) {
                    val y = h * (0.24f + step * 0.12f)
                    val x = if (step % 2 == 0) w * 0.43f else w * 0.51f
                    drawRect(tint, topLeft = Offset(x, y), size = Size(w * 0.09f, h * 0.07f))
                }
            }

            ZettaIconKind.TEXT_NOTE -> {
                drawLine(tint, Offset(w * 0.18f, h * 0.28f), Offset(w * 0.82f, h * 0.28f), strokeWidth, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.18f, h * 0.50f), Offset(w * 0.82f, h * 0.50f), strokeWidth, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.18f, h * 0.72f), Offset(w * 0.60f, h * 0.72f), strokeWidth, StrokeCap.Round)
            }

            ZettaIconKind.QR_CODE -> {
                val box = w * 0.28f
                drawRoundRect(tint, Offset(w * 0.14f, h * 0.14f), Size(box, box), CornerRadius(w * 0.04f, w * 0.04f), style = stroke)
                drawRoundRect(tint, Offset(w * 0.58f, h * 0.14f), Size(box, box), CornerRadius(w * 0.04f, w * 0.04f), style = stroke)
                drawRoundRect(tint, Offset(w * 0.14f, h * 0.58f), Size(box, box), CornerRadius(w * 0.04f, w * 0.04f), style = stroke)
                drawCircle(tint, radius = w * 0.07f, center = Offset(w * 0.72f, h * 0.72f))
                drawCircle(tint, radius = w * 0.05f, center = Offset(w * 0.56f, h * 0.60f))
            }

            ZettaIconKind.NFC_WAVE -> {
                drawCircle(tint, radius = w * 0.08f, center = Offset(w * 0.24f, h * 0.50f))
                for (scale in listOf(0.24f, 0.42f, 0.60f)) {
                    drawArc(
                        color = tint,
                        startAngle = -50f,
                        sweepAngle = 100f,
                        useCenter = false,
                        topLeft = Offset(w * 0.24f - w * scale, h * 0.50f - h * scale),
                        size = Size(w * scale * 2f, h * scale * 2f),
                        style = stroke,
                    )
                }
            }

            ZettaIconKind.RADAR_SONAR -> {
                drawCircle(tint, radius = w * 0.38f, center = Offset(w * 0.50f, h * 0.50f), style = stroke)
                drawCircle(tint, radius = w * 0.21f, center = Offset(w * 0.50f, h * 0.50f), style = stroke)
                drawCircle(tint, radius = w * 0.07f, center = Offset(w * 0.50f, h * 0.50f))
                drawCircle(tint, radius = w * 0.07f, center = Offset(w * 0.76f, h * 0.26f))
            }

            ZettaIconKind.PHONE -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.28f, h * 0.12f),
                    size = Size(w * 0.44f, h * 0.76f),
                    cornerRadius = CornerRadius(w * 0.09f, w * 0.09f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.43f, h * 0.76f), Offset(w * 0.57f, h * 0.76f), strokeWidth, StrokeCap.Round)
            }

            ZettaIconKind.HOME -> {
                val house = Path().apply {
                    moveTo(w * 0.14f, h * 0.48f)
                    lineTo(w * 0.50f, h * 0.16f)
                    lineTo(w * 0.86f, h * 0.48f)
                    lineTo(w * 0.78f, h * 0.48f)
                    lineTo(w * 0.78f, h * 0.84f)
                    lineTo(w * 0.22f, h * 0.84f)
                    lineTo(w * 0.22f, h * 0.48f)
                    close()
                }
                drawPath(house, color = tint, style = stroke)
            }

            ZettaIconKind.HISTORY_CLOCK -> {
                drawCircle(tint, radius = w * 0.36f, center = Offset(w * 0.50f, h * 0.50f), style = stroke)
                drawLine(tint, Offset(w * 0.50f, h * 0.30f), Offset(w * 0.50f, h * 0.52f), strokeWidth, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.50f, h * 0.52f), Offset(w * 0.66f, h * 0.62f), strokeWidth, StrokeCap.Round)
            }

            ZettaIconKind.SETTINGS_GEAR -> {
                val cx = w * 0.50f
                val cy = h * 0.50f
                drawCircle(tint, radius = w * 0.14f, center = Offset(cx, cy), style = stroke)
                drawCircle(tint, radius = w * 0.28f, center = Offset(cx, cy), style = stroke)
                for (i in 0 until 6) {
                    val angle = (i * 60.0) * PI / 180.0
                    val sx = (cx + w * 0.28f * cos(angle)).toFloat()
                    val sy = (cy + h * 0.28f * sin(angle)).toFloat()
                    val ex = (cx + w * 0.40f * cos(angle)).toFloat()
                    val ey = (cy + h * 0.40f * sin(angle)).toFloat()
                    drawLine(tint, Offset(sx, sy), Offset(ex, ey), strokeWidth * 1.1f, StrokeCap.Round)
                }
            }

            ZettaIconKind.PROFILE_SMILEY -> {
                drawCircle(tint, radius = w * 0.36f, center = Offset(w * 0.50f, h * 0.50f), style = stroke)
                drawArc(
                    color = tint,
                    startAngle = 20f,
                    sweepAngle = 140f,
                    useCenter = false,
                    topLeft = Offset(w * 0.30f, h * 0.32f),
                    size = Size(w * 0.40f, h * 0.36f),
                    style = stroke,
                )
            }

            ZettaIconKind.SHIELD_TRUST -> {
                val s = Path().apply {
                    moveTo(w * 0.50f, h * 0.14f)
                    lineTo(w * 0.82f, h * 0.26f)
                    lineTo(w * 0.82f, h * 0.52f)
                    quadraticTo(w * 0.82f, h * 0.76f, w * 0.50f, h * 0.88f)
                    quadraticTo(w * 0.18f, h * 0.76f, w * 0.18f, h * 0.52f)
                    lineTo(w * 0.18f, h * 0.26f)
                    close()
                }
                drawPath(s, color = tint, style = stroke)
                val check = Path().apply {
                    moveTo(w * 0.36f, h * 0.50f)
                    lineTo(w * 0.46f, h * 0.60f)
                    lineTo(w * 0.66f, h * 0.40f)
                }
                drawPath(check, color = tint, style = stroke)
            }

            ZettaIconKind.BACK_ARROW -> {
                val p = Path().apply {
                    moveTo(w * 0.62f, h * 0.20f)
                    lineTo(w * 0.32f, h * 0.50f)
                    lineTo(w * 0.62f, h * 0.80f)
                }
                drawPath(p, color = tint, style = stroke)
            }

            ZettaIconKind.PLUS_CIRCLE -> {
                drawCircle(tint, radius = w * 0.37f, center = Offset(w * 0.50f, h * 0.50f), style = stroke)
                drawLine(tint, Offset(w * 0.50f, h * 0.30f), Offset(w * 0.50f, h * 0.70f), strokeWidth, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.30f, h * 0.50f), Offset(w * 0.70f, h * 0.50f), strokeWidth, StrokeCap.Round)
            }

            ZettaIconKind.SEARCH -> {
                drawCircle(tint, radius = w * 0.28f, center = Offset(w * 0.43f, h * 0.43f), style = stroke)
                drawLine(tint, Offset(w * 0.63f, h * 0.63f), Offset(w * 0.84f, h * 0.84f), strokeWidth * 1.15f, StrokeCap.Round)
            }

            ZettaIconKind.EDIT_PENCIL -> {
                val p = Path().apply {
                    moveTo(w * 0.20f, h * 0.80f)
                    lineTo(w * 0.26f, h * 0.60f)
                    lineTo(w * 0.70f, h * 0.16f)
                    lineTo(w * 0.84f, h * 0.30f)
                    lineTo(w * 0.40f, h * 0.74f)
                    close()
                }
                drawPath(p, color = tint, style = stroke)
            }

            ZettaIconKind.CHECK_CIRCLE -> {
                drawCircle(tint, radius = w * 0.42f, center = Offset(w * 0.50f, h * 0.50f))
                val check = Path().apply {
                    moveTo(w * 0.31f, h * 0.51f)
                    lineTo(w * 0.45f, h * 0.65f)
                    lineTo(w * 0.70f, h * 0.38f)
                }
                drawPath(
                    check,
                    color = Color.White,
                    style = Stroke(width = strokeWidth * 1.15f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }

            ZettaIconKind.CHEVRON_RIGHT -> {
                val p = Path().apply {
                    moveTo(w * 0.36f, h * 0.22f)
                    lineTo(w * 0.66f, h * 0.50f)
                    lineTo(w * 0.36f, h * 0.78f)
                }
                drawPath(p, color = tint, style = stroke)
            }

            ZettaIconKind.CHEVRON_DOWN -> {
                val p = Path().apply {
                    moveTo(w * 0.22f, h * 0.36f)
                    lineTo(w * 0.50f, h * 0.66f)
                    lineTo(w * 0.78f, h * 0.36f)
                }
                drawPath(p, color = tint, style = stroke)
            }
        }
    }
}
