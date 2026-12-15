package com.focuslens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

/**
 * A simple yoga figure that breathes with you.
 *
 * [progress] is 0 when the breath is fully out (arms down by the sides, shoulders relaxed) and
 * 1 when it is fully in (arms raised in a V over the head, chest lifted). The caller drives it
 * with the same timing as the words on screen, so the figure moves as the breath moves.
 */
@Composable
fun BreathFigure(progress: Float, color: Color, modifier: Modifier = Modifier) {
    val p = progress.coerceIn(0f, 1f)
    Canvas(modifier = modifier.size(220.dp)) {
        val h = size.height
        val w = size.width
        val cx = w / 2f
        val line = Stroke(width = h * 0.035f, cap = StrokeCap.Round)

        // A soft circle behind the figure that grows with the breath.
        drawCircle(
            color = color.copy(alpha = 0.12f),
            radius = h * (0.30f + 0.06f * p),
            center = Offset(cx, h * 0.52f)
        )

        // Head.
        val headR = h * 0.065f
        val headY = h * 0.13f
        drawCircle(color = color, radius = headR, center = Offset(cx, headY), style = line)

        // The chest lifts a little on the breath in.
        val neckY = h * 0.22f - h * 0.012f * p
        val shoulderY = h * 0.29f - h * 0.018f * p
        val hipY = h * 0.60f
        val shoulderHalf = w * 0.11f

        // Spine: neck down to the hips.
        drawLine(color, Offset(cx, neckY), Offset(cx, hipY), strokeWidth = line.width, cap = StrokeCap.Round)
        // Shoulder line.
        drawLine(
            color, Offset(cx - shoulderHalf, shoulderY), Offset(cx + shoulderHalf, shoulderY),
            strokeWidth = line.width, cap = StrokeCap.Round
        )

        // Arms: from the shoulder, swinging from down-and-out (about 35 degrees from straight down)
        // to up-and-out (about 150 degrees), so the hands meet the V above the head on the breath in.
        val angleDeg = 35f + (150f - 35f) * p
        val angle = Math.toRadians(angleDeg.toDouble())
        val armLen = h * 0.25f
        val dx = (sin(angle) * armLen).toFloat()
        val dy = (cos(angle) * armLen).toFloat()
        // Right arm.
        val rShoulder = Offset(cx + shoulderHalf, shoulderY)
        drawLine(color, rShoulder, Offset(rShoulder.x + dx, rShoulder.y + dy), strokeWidth = line.width, cap = StrokeCap.Round)
        // Left arm, mirrored.
        val lShoulder = Offset(cx - shoulderHalf, shoulderY)
        drawLine(color, lShoulder, Offset(lShoulder.x - dx, lShoulder.y + dy), strokeWidth = line.width, cap = StrokeCap.Round)

        // Legs: seated, knees out to the sides, feet tucked in.
        val kneeY = h * 0.82f
        val kneeX = w * 0.20f
        drawLine(color, Offset(cx, hipY), Offset(cx - kneeX, kneeY), strokeWidth = line.width, cap = StrokeCap.Round)
        drawLine(color, Offset(cx, hipY), Offset(cx + kneeX, kneeY), strokeWidth = line.width, cap = StrokeCap.Round)
        drawLine(color, Offset(cx - kneeX, kneeY), Offset(cx - w * 0.04f, h * 0.90f), strokeWidth = line.width, cap = StrokeCap.Round)
        drawLine(color, Offset(cx + kneeX, kneeY), Offset(cx + w * 0.04f, h * 0.90f), strokeWidth = line.width, cap = StrokeCap.Round)
    }
}
