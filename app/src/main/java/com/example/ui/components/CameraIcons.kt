package com.example.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.FlashMode
import com.example.data.MoreSubMode
import com.example.ui.theme.InterFontFamily
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pixel-refined starburst-flash icon matching Screenshots 2, 4, 5, 8, 9, 10.
 * Uses Offscreen compositing + BlendMode.Clear so the OFF slash cuts cleanly transparent
 * over ANY surface (pure black bar, translucent glass video button, or dark pill).
 */
@Composable
fun FlashBurstIcon(
    mode: FlashMode,
    color: Color = Color.White,
    size: Dp = 22.dp,
    modifier: Modifier = Modifier
) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current

    Canvas(
        modifier = modifier
            .size(size)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    ) {
        val s = this.size.minDimension
        val cx = this.size.width / 2f
        val cy = this.size.height / 2f
        val r = s * 0.415f
        val sw = s * 0.064f

        // Crisp outer ring
        drawCircle(
            color = color,
            radius = r,
            center = Offset(cx, cy),
            style = Stroke(width = sw)
        )

        // Asymmetric optical flash starburst inside ring (4 crisp cardinal spikes + 4 shorter diagonals)
        val starPath = Path().apply {
            val outerCardinal = r * 0.69f
            val outerDiag = r * 0.49f
            val innerVal = r * 0.21f
            for (i in 0 until 16) {
                val deg = i * 22.5 - 90.0
                val rad = deg * PI / 180.0
                val radPt = when {
                    i % 4 == 0 -> outerCardinal
                    i % 2 == 0 -> outerDiag
                    else -> innerVal
                }
                val px = cx + cos(rad).toFloat() * radPt
                val py = cy + sin(rad).toFloat() * radPt
                if (i == 0) moveTo(px, py) else lineTo(px, py)
            }
            close()
        }
        drawPath(starPath, color)

        // Subtle tiny center pinhole for crisp reference sparkle look
        drawCircle(
            color = Color.Transparent,
            radius = r * 0.145f,
            center = Offset(cx, cy),
            blendMode = BlendMode.Clear
        )

        when (mode) {
            FlashMode.OFF -> {
                val pStart = Offset(cx - r * 0.84f, cy - r * 0.84f)
                val pEnd = Offset(cx + r * 0.84f, cy + r * 0.84f)
                // Clean transparent knockout band around diagonal slash
                drawLine(
                    color = Color.Transparent,
                    start = pStart,
                    end = pEnd,
                    strokeWidth = sw * 2.35f,
                    cap = StrokeCap.Round,
                    blendMode = BlendMode.Clear
                )
                drawLine(
                    color = color,
                    start = pStart,
                    end = pEnd,
                    strokeWidth = sw * 1.05f,
                    cap = StrokeCap.Round
                )
            }
            FlashMode.ALWAYS_ON -> {
                // Solid radiant center core for Always-On torch indicator
                drawCircle(color = color, radius = r * 0.24f, center = Offset(cx, cy))
            }
            FlashMode.AUTO -> {
                val fontSp = with(density) { (s * 0.30f).toSp() }
                val aBadge = measurer.measure(
                    text = "A",
                    style = TextStyle(
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = fontSp,
                        color = color
                    )
                )
                val bx = this.size.width - aBadge.size.width * 0.92f
                val by = this.size.height - aBadge.size.height * 0.92f
                // Clear ring corner cleanly behind 'A' badge
                drawCircle(
                    color = Color.Transparent,
                    radius = s * 0.19f,
                    center = Offset(bx + aBadge.size.width / 2f, by + aBadge.size.height / 2f),
                    blendMode = BlendMode.Clear
                )
                drawText(textLayoutResult = aBadge, topLeft = Offset(bx, by))
            }
            FlashMode.ON -> {
                drawCircle(color = color, radius = r * 0.12f, center = Offset(cx, cy))
            }
        }
    }
}

/**
 * Pixel-refined 3x2 rounded capsule dot grid matching Screenshots 2, 4, 5, 8, 10.
 */
@Composable
fun SixDotMenuIcon(
    color: Color = Color.White,
    size: Dp = 20.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val dotW = w * 0.22f
        val dotH = h * 0.195f
        val gapX = w * 0.095f
        val gapY = h * 0.165f
        val startX = (w - (dotW * 3 + gapX * 2)) / 2f
        val startY = (h - (dotH * 2 + gapY)) / 2f
        val corner = CornerRadius(dotH / 2f, dotH / 2f)

        for (row in 0..1) {
            for (col in 0..2) {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(startX + col * (dotW + gapX), startY + row * (dotH + gapY)),
                    size = Size(dotW, dotH),
                    cornerRadius = corner
                )
            }
        }
    }
}

/**
 * Pixel-refined viewfinder smart-scan icon matching Screenshots 4, 5, 7, 8, 9.
 * Open bottom-right rounded frame, crisp centered ring-dot, and accent corner dot.
 */
@Composable
fun LensScanIcon(
    color: Color = Color.White,
    size: Dp = 21.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension
        val sw = s * 0.088f
        val pad = s * 0.12f
        val r = s * 0.23f
        val right = s - pad
        val bottom = s - pad
        val mid = s * 0.50f

        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        // Continuous U-shaped frame curving cleanly around top-left, top-right, and bottom-left
        val framePath = Path().apply {
            moveTo(right, mid + s * 0.04f)
            lineTo(right, pad + r)
            quadraticTo(right, pad, right - r, pad)
            lineTo(pad + r, pad)
            quadraticTo(pad, pad, pad, pad + r)
            lineTo(pad, bottom - r)
            quadraticTo(pad, bottom, pad + r, bottom)
            lineTo(mid + s * 0.04f, bottom)
        }
        drawPath(framePath, color, style = stroke)

        // Centered optical lens dot
        drawCircle(color = color, radius = s * 0.145f, center = Offset(mid, mid))
        // Small bottom-right anchor dot
        drawCircle(color = color, radius = s * 0.072f, center = Offset(s * 0.775f, s * 0.775f))
    }
}

/**
 * Pixel-refined dual curved rotating arrows icon matching Screenshots 3, 4, 5, 7, 9, 10.
 */
@Composable
fun CameraSwitchIcon(
    color: Color = Color.White,
    size: Dp = 24.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension
        val sw = s * 0.078f
        val rect = Rect(s * 0.16f, s * 0.20f, s * 0.84f, s * 0.80f)
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)

        // Upper curved arrow arc
        drawArc(
            color = color,
            startAngle = 205f,
            sweepAngle = 128f,
            useCenter = false,
            topLeft = rect.topLeft,
            size = rect.size,
            style = stroke
        )
        // Lower curved arrow arc
        drawArc(
            color = color,
            startAngle = 25f,
            sweepAngle = 128f,
            useCenter = false,
            topLeft = rect.topLeft,
            size = rect.size,
            style = stroke
        )

        // Upper-right crisp arrowhead
        val topHead = Path().apply {
            moveTo(s * 0.70f, s * 0.355f)
            lineTo(s * 0.82f, s * 0.41f)
            lineTo(s * 0.875f, s * 0.28f)
        }
        drawPath(topHead, color, style = stroke)

        // Lower-left crisp arrowhead
        val botHead = Path().apply {
            moveTo(s * 0.30f, s * 0.645f)
            lineTo(s * 0.18f, s * 0.59f)
            lineTo(s * 0.125f, s * 0.72f)
        }
        drawPath(botHead, color, style = stroke)
    }
}

/**
 * Pixel-refined circular counter-clockwise reset arrow from Screenshots 2 & 4.
 */
@Composable
fun ResetArrowIcon(
    color: Color = Color.White,
    size: Dp = 20.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension
        val sw = s * 0.088f
        val pad = s * 0.20f
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawArc(
            color = color,
            startAngle = -60f,
            sweepAngle = 288f,
            useCenter = false,
            topLeft = Offset(pad, pad),
            size = Size(s - pad * 2f, s - pad * 2f),
            style = stroke
        )
        val arrow = Path().apply {
            moveTo(s * 0.22f, s * 0.21f)
            lineTo(s * 0.23f, s * 0.40f)
            lineTo(s * 0.42f, s * 0.36f)
        }
        drawPath(arrow, color, style = stroke)
    }
}

/**
 * Pixel-refined thin outlined info circle icon (i) from Screenshot 2.
 */
@Composable
fun InfoCircleIcon(
    color: Color = Color.White,
    size: Dp = 24.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension
        val sw = s * 0.068f
        drawCircle(
            color = color,
            radius = s * 0.43f,
            style = Stroke(width = sw)
        )
        drawCircle(
            color = color,
            radius = s * 0.052f,
            center = Offset(s * 0.5f, s * 0.31f)
        )
        drawLine(
            color = color,
            start = Offset(s * 0.5f, s * 0.45f),
            end = Offset(s * 0.5f, s * 0.72f),
            strokeWidth = sw * 1.15f,
            cap = StrokeCap.Round
        )
    }
}

/**
 * Pixel-refined slanted edit pencil with underline from Screenshot 6.
 */
@Composable
fun EditPencilIcon(
    color: Color = Color.White,
    size: Dp = 22.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension
        val sw = s * 0.072f
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val pencil = Path().apply {
            moveTo(s * 0.23f, s * 0.72f)
            lineTo(s * 0.27f, s * 0.53f)
            lineTo(s * 0.67f, s * 0.13f)
            lineTo(s * 0.82f, s * 0.28f)
            lineTo(s * 0.42f, s * 0.68f)
            close()
        }
        drawPath(pencil, color, style = stroke)
        drawLine(
            color = color,
            start = Offset(s * 0.18f, s * 0.85f),
            end = Offset(s * 0.84f, s * 0.85f),
            strokeWidth = sw,
            cap = StrokeCap.Round
        )
    }
}

/**
 * Clean thin back arrow matching Screenshot 1.
 */
@Composable
fun BackArrowIcon(
    color: Color = Color.White,
    size: Dp = 22.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension
        val sw = s * 0.075f
        drawLine(
            color = color,
            start = Offset(s * 0.19f, s * 0.50f),
            end = Offset(s * 0.82f, s * 0.50f),
            strokeWidth = sw,
            cap = StrokeCap.Round
        )
        val head = Path().apply {
            moveTo(s * 0.45f, s * 0.23f)
            lineTo(s * 0.19f, s * 0.50f)
            lineTo(s * 0.45f, s * 0.77f)
        }
        drawPath(head, color, style = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/**
 * Quick Settings Panel custom vector icons (matching Screenshot 8).
 */
@Composable
fun AspectRatioFrameIcon(
    color: Color = Color.White,
    size: Dp = 24.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension
        val sw = s * 0.072f
        drawRoundRect(
            color = color,
            topLeft = Offset(s * 0.23f, s * 0.13f),
            size = Size(s * 0.54f, s * 0.74f),
            cornerRadius = CornerRadius(s * 0.075f, s * 0.075f),
            style = Stroke(width = sw)
        )
    }
}

@Composable
fun ActionModeRunnerIcon(
    color: Color = Color.White,
    size: Dp = 26.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension
        val sw = s * 0.078f
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        // Speed motion lines
        drawLine(color, Offset(s * 0.10f, s * 0.37f), Offset(s * 0.28f, s * 0.37f), strokeWidth = sw * 0.78f, cap = StrokeCap.Round)
        drawLine(color, Offset(s * 0.15f, s * 0.51f), Offset(s * 0.34f, s * 0.51f), strokeWidth = sw * 0.78f, cap = StrokeCap.Round)
        drawLine(color, Offset(s * 0.09f, s * 0.65f), Offset(s * 0.26f, s * 0.65f), strokeWidth = sw * 0.78f, cap = StrokeCap.Round)
        // Head
        drawCircle(color, radius = s * 0.088f, center = Offset(s * 0.68f, s * 0.21f))
        // Torso & lead leg
        val body = Path().apply {
            moveTo(s * 0.44f, s * 0.38f)
            lineTo(s * 0.60f, s * 0.33f)
            lineTo(s * 0.55f, s * 0.55f)
            lineTo(s * 0.75f, s * 0.63f)
            lineTo(s * 0.67f, s * 0.85f)
        }
        drawPath(body, color, style = stroke)
        // Trailing leg
        val leg = Path().apply {
            moveTo(s * 0.55f, s * 0.55f)
            lineTo(s * 0.43f, s * 0.69f)
            lineTo(s * 0.29f, s * 0.79f)
        }
        drawPath(leg, color, style = stroke)
        // Lead arm
        val arm = Path().apply {
            moveTo(s * 0.60f, s * 0.34f)
            lineTo(s * 0.78f, s * 0.45f)
            lineTo(s * 0.89f, s * 0.36f)
        }
        drawPath(arm, color, style = stroke)
    }
}

@Composable
fun StopwatchTimerIcon(
    color: Color = Color.White,
    size: Dp = 24.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension
        val sw = s * 0.072f
        val cx = s * 0.5f
        val cy = s * 0.56f
        val r = s * 0.315f
        drawCircle(color, radius = r, center = Offset(cx, cy), style = Stroke(width = sw))
        drawLine(color, Offset(s * 0.38f, s * 0.14f), Offset(s * 0.62f, s * 0.14f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(cx, s * 0.14f), Offset(cx, cy - r), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(cx, cy), Offset(cx, cy - r * 0.58f), strokeWidth = sw, cap = StrokeCap.Round)
    }
}

@Composable
fun ShootingMethodsIcon(
    color: Color = Color.White,
    size: Dp = 24.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension
        val sw = s * 0.068f
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawRoundRect(
            color = color,
            topLeft = Offset(s * 0.31f, s * 0.16f),
            size = Size(s * 0.50f, s * 0.50f),
            cornerRadius = CornerRadius(s * 0.055f, s * 0.055f),
            style = stroke
        )
        val mid = Path().apply {
            moveTo(s * 0.22f, s * 0.28f)
            lineTo(s * 0.22f, s * 0.74f)
            lineTo(s * 0.68f, s * 0.74f)
        }
        drawPath(mid, color, style = stroke)
        val back = Path().apply {
            moveTo(s * 0.13f, s * 0.40f)
            lineTo(s * 0.13f, s * 0.84f)
            lineTo(s * 0.57f, s * 0.84f)
        }
        drawPath(back, color, style = stroke)
    }
}

@Composable
fun SettingsGearIcon(
    color: Color = Color.White,
    size: Dp = 24.dp,
    modifier: Modifier = Modifier
) {
    // Softer rounded ColorOS-style 8-tooth gear matching Screenshot 8
    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension
        val cx = s * 0.5f
        val cy = s * 0.5f
        val sw = s * 0.072f
        val outerR = s * 0.375f
        val innerR = s * 0.295f
        val teeth = 8
        val path = Path()
        for (i in 0 until teeth) {
            val baseAngle = (i * (360.0 / teeth) - 90.0) * PI / 180.0
            val halfTooth = 11.0 * PI / 180.0
            val halfValley = 13.5 * PI / 180.0

            val p1 = Offset(cx + cos(baseAngle - halfValley).toFloat() * innerR, cy + sin(baseAngle - halfValley).toFloat() * innerR)
            val p2 = Offset(cx + cos(baseAngle - halfTooth).toFloat() * outerR, cy + sin(baseAngle - halfTooth).toFloat() * outerR)
            val p3 = Offset(cx + cos(baseAngle + halfTooth).toFloat() * outerR, cy + sin(baseAngle + halfTooth).toFloat() * outerR)
            val p4 = Offset(cx + cos(baseAngle + halfValley).toFloat() * innerR, cy + sin(baseAngle + halfValley).toFloat() * innerR)

            if (i == 0) path.moveTo(p1.x, p1.y) else path.lineTo(p1.x, p1.y)
            path.lineTo(p2.x, p2.y)
            path.lineTo(p3.x, p3.y)
            path.lineTo(p4.x, p4.y)
        }
        path.close()
        drawPath(path, color, style = Stroke(width = sw, join = StrokeJoin.Round, cap = StrokeCap.Round))
        drawCircle(color, radius = s * 0.135f, center = Offset(cx, cy), style = Stroke(width = sw))
    }
}

/**
 * Pixel-refined 9 MORE mode custom icons recreating Screenshot 6 cleanly.
 * Uses Offscreen compositing + BlendMode.Clear for transparent cutouts (TEXT book & NIGHT crescent).
 */
@Composable
fun MoreModeIcon(
    mode: MoreSubMode,
    color: Color = Color.White,
    size: Dp = 32.dp,
    modifier: Modifier = Modifier
) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current

    Canvas(
        modifier = modifier
            .size(size)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    ) {
        val s = this.size.minDimension
        val cx = s / 2f
        val cy = s / 2f
        val sw = s * 0.058f
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val dotStroke = Stroke(
            width = sw * 1.05f,
            cap = StrokeCap.Round,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(0.5f, sw * 2.15f), 0f)
        )

        when (mode) {
            MoreSubMode.NIGHT -> {
                val r = s * 0.365f
                drawArc(
                    color = color,
                    startAngle = 30f,
                    sweepAngle = 210f,
                    useCenter = false,
                    topLeft = Offset(cx - r, cy - r),
                    size = Size(r * 2, r * 2),
                    style = stroke
                )
                drawArc(
                    color = color,
                    startAngle = 248f,
                    sweepAngle = 132f,
                    useCenter = false,
                    topLeft = Offset(cx - r, cy - r),
                    size = Size(r * 2, r * 2),
                    style = dotStroke
                )
                val moon = Path().apply {
                    val mr = r * 0.67f
                    addOval(Rect(cx - mr, cy - mr, cx + mr, cy + mr))
                }
                val cutout = Path().apply {
                    val cr = r * 0.56f
                    addOval(Rect(cx - cr + r * 0.25f, cy - cr - r * 0.20f, cx + cr + r * 0.25f, cy + cr - r * 0.20f))
                }
                val crescent = Path().apply {
                    op(moon, cutout, PathOperation.Difference)
                }
                drawPath(crescent, color)
            }

            MoreSubMode.HI_RES -> {
                val pad = s * 0.16f
                val box = s - pad * 2f
                drawRoundRect(
                    color = color,
                    topLeft = Offset(pad, pad),
                    size = Size(box, box),
                    cornerRadius = CornerRadius(s * 0.08f, s * 0.08f),
                    style = stroke
                )
                val innerPad = pad + sw * 1.65f
                val cell = (s - innerPad * 2f) / 4f
                for (r in 0..3) {
                    for (c in 0..3) {
                        if ((r + c) % 2 == 0) {
                            drawRect(
                                color = color,
                                topLeft = Offset(innerPad + c * cell, innerPad + r * cell),
                                size = Size(cell, cell)
                            )
                        }
                    }
                }
            }

            MoreSubMode.PANO -> {
                val path = Path().apply {
                    moveTo(s * 0.14f, s * 0.25f)
                    quadraticTo(cx, s * 0.42f, s * 0.86f, s * 0.25f)
                    lineTo(s * 0.86f, s * 0.74f)
                    quadraticTo(cx, s * 0.89f, s * 0.14f, s * 0.74f)
                    close()
                }
                drawPath(path, color, style = stroke)
                val ridge = Path().apply {
                    moveTo(s * 0.21f, s * 0.69f)
                    lineTo(s * 0.39f, s * 0.51f)
                    lineTo(s * 0.54f, s * 0.66f)
                    lineTo(s * 0.67f, s * 0.55f)
                    lineTo(s * 0.80f, s * 0.69f)
                    quadraticTo(cx, s * 0.80f, s * 0.21f, s * 0.69f)
                    close()
                }
                drawPath(ridge, color)
            }

            MoreSubMode.MACRO -> {
                val centerPetal = Path().apply {
                    moveTo(cx, s * 0.12f)
                    cubicTo(cx + s * 0.14f, s * 0.26f, cx + s * 0.13f, s * 0.47f, cx, s * 0.57f)
                    cubicTo(cx - s * 0.13f, s * 0.47f, cx - s * 0.14f, s * 0.26f, cx, s * 0.12f)
                    close()
                }
                val leftPetal = Path().apply {
                    moveTo(s * 0.23f, s * 0.27f)
                    cubicTo(s * 0.39f, s * 0.30f, s * 0.45f, s * 0.47f, cx - s * 0.02f, s * 0.61f)
                    cubicTo(s * 0.30f, s * 0.60f, s * 0.21f, s * 0.44f, s * 0.23f, s * 0.27f)
                    close()
                }
                val rightPetal = Path().apply {
                    moveTo(s * 0.77f, s * 0.27f)
                    cubicTo(s * 0.61f, s * 0.30f, s * 0.55f, s * 0.47f, cx + s * 0.02f, s * 0.61f)
                    cubicTo(s * 0.70f, s * 0.60f, s * 0.79f, s * 0.44f, s * 0.77f, s * 0.27f)
                    close()
                }
                drawPath(centerPetal, color)
                drawPath(leftPetal, color)
                drawPath(rightPetal, color)
                drawLine(color, Offset(cx, s * 0.56f), Offset(cx, s * 0.87f), strokeWidth = sw * 1.15f, cap = StrokeCap.Round)
                val leafL = Path().apply {
                    moveTo(cx, s * 0.86f)
                    quadraticTo(s * 0.25f, s * 0.86f, s * 0.21f, s * 0.65f)
                    quadraticTo(s * 0.40f, s * 0.70f, cx, s * 0.86f)
                    close()
                }
                val leafR = Path().apply {
                    moveTo(cx, s * 0.86f)
                    quadraticTo(s * 0.75f, s * 0.86f, s * 0.79f, s * 0.65f)
                    quadraticTo(s * 0.60f, s * 0.70f, cx, s * 0.86f)
                    close()
                }
                drawPath(leafL, color)
                drawPath(leafR, color)
            }

            MoreSubMode.PRO_VIDEO -> {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(s * 0.11f, s * 0.28f),
                    size = Size(s * 0.59f, s * 0.44f),
                    cornerRadius = CornerRadius(s * 0.08f, s * 0.08f),
                    style = stroke
                )
                val lens = Path().apply {
                    moveTo(s * 0.70f, s * 0.41f)
                    lineTo(s * 0.89f, s * 0.29f)
                    lineTo(s * 0.89f, s * 0.71f)
                    lineTo(s * 0.70f, s * 0.59f)
                    close()
                }
                drawPath(lens, color, style = stroke)
                val proSp = with(density) { (s * 0.19f).toSp() }
                val label = measurer.measure(
                    text = "PRO",
                    style = TextStyle(
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = proSp,
                        letterSpacing = 0.2.sp,
                        color = color
                    )
                )
                drawText(
                    textLayoutResult = label,
                    topLeft = Offset(s * 0.405f - label.size.width / 2f, cy - label.size.height / 2f)
                )
            }

            MoreSubMode.SLO_MO -> {
                val tr = s * 0.235f
                drawCircle(
                    color = color.copy(alpha = 0.92f),
                    radius = tr,
                    center = Offset(s * 0.39f, s * 0.58f),
                    style = dotStroke
                )
                drawCircle(
                    color = color.copy(alpha = 0.6f),
                    radius = tr,
                    center = Offset(s * 0.50f, s * 0.49f),
                    style = Stroke(width = sw * 0.75f)
                )
                drawCircle(
                    color = color,
                    radius = tr,
                    center = Offset(s * 0.62f, s * 0.39f)
                )
            }

            MoreSubMode.TIME_LAPSE -> {
                val r = s * 0.35f
                drawArc(
                    color = color,
                    startAngle = 92f,
                    sweepAngle = 205f,
                    useCenter = false,
                    topLeft = Offset(cx - r, cy - r),
                    size = Size(r * 2, r * 2),
                    style = stroke
                )
                drawArc(
                    color = color,
                    startAngle = 308f,
                    sweepAngle = 136f,
                    useCenter = false,
                    topLeft = Offset(cx - r, cy - r),
                    size = Size(r * 2, r * 2),
                    style = dotStroke
                )
                drawArc(
                    color = color,
                    startAngle = -90f,
                    sweepAngle = 90f,
                    useCenter = true,
                    topLeft = Offset(cx - r * 0.76f, cy - r * 0.76f),
                    size = Size(r * 1.52f, r * 1.52f)
                )
            }

            MoreSubMode.TEXT -> {
                // Solid open book with true transparent cutouts using BlendMode.Clear
                val leftPage = Path().apply {
                    moveTo(cx, s * 0.28f)
                    lineTo(s * 0.16f, s * 0.20f)
                    lineTo(s * 0.16f, s * 0.72f)
                    lineTo(cx, s * 0.80f)
                    close()
                }
                val rightPage = Path().apply {
                    moveTo(cx, s * 0.28f)
                    lineTo(s * 0.84f, s * 0.20f)
                    lineTo(s * 0.84f, s * 0.72f)
                    lineTo(cx, s * 0.80f)
                    close()
                }
                drawPath(leftPage, color)
                drawPath(rightPage, color)
                // Clean transparent spine
                drawLine(Color.Transparent, Offset(cx, s * 0.24f), Offset(cx, s * 0.82f), strokeWidth = sw * 1.35f, blendMode = BlendMode.Clear)
                // Left page lines
                for (i in 0..2) {
                    val y = s * (0.37f + i * 0.11f)
                    drawLine(
                        Color.Transparent,
                        Offset(s * 0.25f, y - s * 0.02f),
                        Offset(s * 0.42f, y + s * 0.015f),
                        strokeWidth = sw * 0.92f,
                        cap = StrokeCap.Round,
                        blendMode = BlendMode.Clear
                    )
                }
                // Right page crisp T
                drawLine(
                    Color.Transparent,
                    Offset(s * 0.59f, s * 0.37f),
                    Offset(s * 0.75f, s * 0.345f),
                    strokeWidth = sw * 1.08f,
                    cap = StrokeCap.Round,
                    blendMode = BlendMode.Clear
                )
                drawLine(
                    Color.Transparent,
                    Offset(s * 0.67f, s * 0.36f),
                    Offset(s * 0.67f, s * 0.61f),
                    strokeWidth = sw * 1.08f,
                    cap = StrokeCap.Round,
                    blendMode = BlendMode.Clear
                )
            }

            MoreSubMode.TILT_SHIFT -> {
                rotate(-42f, pivot = Offset(cx, cy)) {
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(cx - s * 0.18f, cy - s * 0.23f),
                        size = Size(s * 0.36f, s * 0.46f),
                        cornerRadius = CornerRadius(s * 0.055f, s * 0.055f)
                    )
                    drawLine(color, Offset(cx - s * 0.29f, cy - s * 0.15f), Offset(cx - s * 0.29f, cy + s * 0.15f), strokeWidth = sw * 0.8f, cap = StrokeCap.Round)
                    drawLine(color, Offset(cx + s * 0.29f, cy - s * 0.15f), Offset(cx + s * 0.29f, cy + s * 0.15f), strokeWidth = sw * 0.8f, cap = StrokeCap.Round)
                }
                val r = s * 0.365f
                drawArc(color, startAngle = -35f, sweepAngle = 62f, useCenter = false, topLeft = Offset(cx - r, cy - r), size = Size(r * 2, r * 2), style = stroke)
                drawArc(color, startAngle = 145f, sweepAngle = 62f, useCenter = false, topLeft = Offset(cx - r, cy - r), size = Size(r * 2, r * 2), style = stroke)
            }

            MoreSubMode.PORTRAIT_VIDEO -> {
                // Rounded camcorder body with crisp portrait silhouette inside
                drawRoundRect(
                    color = color,
                    topLeft = Offset(s * 0.11f, s * 0.25f),
                    size = Size(s * 0.58f, s * 0.50f),
                    cornerRadius = CornerRadius(s * 0.09f, s * 0.09f),
                    style = stroke
                )
                val lens = Path().apply {
                    moveTo(s * 0.69f, s * 0.40f)
                    lineTo(s * 0.89f, s * 0.28f)
                    lineTo(s * 0.89f, s * 0.72f)
                    lineTo(s * 0.69f, s * 0.60f)
                    close()
                }
                drawPath(lens, color, style = stroke)
                // Head
                drawCircle(color = color, radius = s * 0.09f, center = Offset(s * 0.40f, s * 0.42f))
                // Shoulders arc
                drawArc(
                    color = color,
                    startAngle = 195f,
                    sweepAngle = 150f,
                    useCenter = true,
                    topLeft = Offset(s * 0.24f, s * 0.53f),
                    size = Size(s * 0.32f, s * 0.24f)
                )
            }
        }
    }
}

/**
 * Stacked slanted cards icon on the lower-right of MASTER mode (Reference Screenshot 1).
 */
@Composable
fun MasterStyleStackIcon(
    color: Color = Color.White,
    size: Dp = 22.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension
        val sw = s * 0.072f
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        // Back card
        val back = Path().apply {
            moveTo(s * 0.44f, s * 0.16f)
            lineTo(s * 0.80f, s * 0.28f)
            lineTo(s * 0.68f, s * 0.78f)
            lineTo(s * 0.56f, s * 0.74f)
        }
        drawPath(back, color.copy(alpha = 0.72f), style = stroke)
        // Middle card
        val mid = Path().apply {
            moveTo(s * 0.32f, s * 0.20f)
            lineTo(s * 0.65f, s * 0.30f)
            lineTo(s * 0.55f, s * 0.80f)
            lineTo(s * 0.43f, s * 0.76f)
        }
        drawPath(mid, color.copy(alpha = 0.86f), style = stroke)
        // Front card
        val front = Path().apply {
            moveTo(s * 0.20f, s * 0.24f)
            lineTo(s * 0.50f, s * 0.33f)
            lineTo(s * 0.41f, s * 0.84f)
            lineTo(s * 0.12f, s * 0.74f)
            close()
        }
        drawPath(front, color, style = stroke)
    }
}

/**
 * Circular slashed shutter/night icon matching top-left #2 icon in Reference Screenshot 1.
 */
@Composable
fun SlashedNightCircleIcon(
    enabled: Boolean,
    color: Color = Color.White,
    size: Dp = 22.dp,
    modifier: Modifier = Modifier
) {
    Canvas(
        modifier = modifier
            .size(size)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    ) {
        val s = this.size.minDimension
        val cx = s / 2f
        val cy = s / 2f
        val r = s * 0.38f
        val sw = s * 0.068f
        drawCircle(color, radius = r, center = Offset(cx, cy), style = Stroke(width = sw))
        // Subtle iris/aperture blade arcs inside
        for (i in 0..5) {
            val ang = (i * 60.0) * PI / 180.0
            val p1 = Offset(cx + cos(ang).toFloat() * (r * 0.32f), cy + sin(ang).toFloat() * (r * 0.32f))
            val p2 = Offset(cx + cos(ang + 0.55).toFloat() * (r * 0.90f), cy + sin(ang + 0.55).toFloat() * (r * 0.90f))
            drawLine(color, p1, p2, strokeWidth = sw * 0.78f, cap = StrokeCap.Round)
        }
        if (!enabled) {
            val a = Offset(cx - r * 0.95f, cy - r * 0.95f)
            val b = Offset(cx + r * 0.95f, cy + r * 0.95f)
            drawLine(Color.Transparent, a, b, strokeWidth = sw * 2.4f, cap = StrokeCap.Round, blendMode = BlendMode.Clear)
            drawLine(color, a, b, strokeWidth = sw * 1.1f, cap = StrokeCap.Round)
        }
    }
}

/**
 * Smiling face with sparkle star icon matching lower-left button in Reference Screenshot 2.
 */
@Composable
fun PortraitBeautyFaceIcon(
    color: Color = Color.White,
    size: Dp = 23.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension
        val sw = s * 0.072f
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val cx = s * 0.48f
        val cy = s * 0.54f
        val r = s * 0.34f
        // Open smiling face contour (gap at top-right for sparkle)
        drawArc(
            color = color,
            startAngle = -10f,
            sweepAngle = 290f,
            useCenter = false,
            topLeft = Offset(cx - r, cy - r),
            size = Size(r * 2f, r * 2f),
            style = stroke
        )
        // Left curved eye & right dot eye
        drawLine(color, Offset(cx - r * 0.34f, cy - r * 0.14f), Offset(cx - r * 0.34f, cy - r * 0.02f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(cx + r * 0.30f, cy - r * 0.14f), Offset(cx + r * 0.30f, cy - r * 0.02f), strokeWidth = sw, cap = StrokeCap.Round)
        // Gentle smile arc
        drawArc(
            color = color,
            startAngle = 22f,
            sweepAngle = 136f,
            useCenter = false,
            topLeft = Offset(cx - r * 0.44f, cy - r * 0.10f),
            size = Size(r * 0.88f, r * 0.62f),
            style = stroke
        )
        // Sparkle star at top-right
        val sx = s * 0.78f
        val sy = s * 0.24f
        val sr = s * 0.13f
        val star = Path().apply {
            moveTo(sx, sy - sr)
            quadraticTo(sx, sy, sx + sr, sy)
            quadraticTo(sx, sy, sx, sy + sr)
            quadraticTo(sx, sy, sx - sr, sy)
            quadraticTo(sx, sy, sx, sy - sr)
            close()
        }
        drawPath(star, color)
    }
}

/**
 * Rounded square with soft vertical blur fill & center focus dot matching lower-right button in Reference Screenshot 2.
 */
@Composable
fun PortraitBokehSquareIcon(
    color: Color = Color.White,
    size: Dp = 22.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension
        val pad = s * 0.14f
        val box = s - pad * 2f
        val sw = s * 0.072f
        drawRoundRect(
            color = color.copy(alpha = 0.28f),
            topLeft = Offset(pad, pad),
            size = Size(box, box),
            cornerRadius = CornerRadius(s * 0.12f, s * 0.12f)
        )
        drawRoundRect(
            color = color,
            topLeft = Offset(pad, pad),
            size = Size(box, box),
            cornerRadius = CornerRadius(s * 0.12f, s * 0.12f),
            style = Stroke(width = sw)
        )
        // Soft vertical center divider & focus pinpoint
        drawLine(
            color = color.copy(alpha = 0.8f),
            start = Offset(s * 0.5f, pad + sw),
            end = Offset(s * 0.5f, s - pad - sw),
            strokeWidth = sw * 0.65f,
            cap = StrokeCap.Round
        )
        drawCircle(color = color, radius = s * 0.068f, center = Offset(s * 0.5f, s * 0.5f))
    }
}

/**
 * Crisp crescent night badge icon for MASTER low-light pill (Reference Screenshot 1: "(🌙 1s)").
 */
@Composable
fun NightMoonBadgeIcon(
    color: Color = Color.Black,
    size: Dp = 14.dp,
    modifier: Modifier = Modifier
) {
    Canvas(
        modifier = modifier
            .size(size)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    ) {
        val s = this.size.minDimension
        val cx = s * 0.5f
        val cy = s * 0.5f
        val r = s * 0.42f
        drawCircle(color, radius = r, center = Offset(cx, cy), style = Stroke(width = s * 0.10f))
        val moon = Path().apply { addOval(Rect(cx - r * 0.62f, cy - r * 0.62f, cx + r * 0.62f, cy + r * 0.62f)) }
        val cut = Path().apply { addOval(Rect(cx - r * 0.30f, cy - r * 0.82f, cx + r * 0.90f, cy + r * 0.38f)) }
        val cres = Path().apply { op(moon, cut, PathOperation.Difference) }
        drawPath(cres, color)
    }
}
