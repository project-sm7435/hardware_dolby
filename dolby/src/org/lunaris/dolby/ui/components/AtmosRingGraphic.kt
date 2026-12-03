/*
 * Copyright (C) 2024-2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

@Composable
fun AtmosRingGraphic(
    enabled: Boolean,
    modifier: Modifier = Modifier,
    ringColor: Color = MaterialTheme.colorScheme.onPrimaryContainer,
    accentColor: Color = MaterialTheme.colorScheme.primary,
    isMiSound: Boolean = false,
) {
    val secondaryGlow = if (isMiSound) {
        MaterialTheme.colorScheme.tertiary
    } else {
        MaterialTheme.colorScheme.secondary
    }
    val badgeFill = MaterialTheme.colorScheme.surfaceContainerHigh
    val badgeStroke = MaterialTheme.colorScheme.onSurface

    var phase by remember { mutableStateOf(0f) }
    LaunchedEffect(enabled) {
        if (!enabled) return@LaunchedEffect
        var last = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            phase = (phase + (now - last) / CYCLE_NANOS) % 1f
            last = now
        }
    }

    var dragOffset by remember { mutableStateOf(Offset.Zero) }
    val scope = rememberCoroutineScope()
    var springJob by remember { mutableStateOf<Job?>(null) }

    val primary = if (enabled) accentColor else accentColor.copy(alpha = 0.42f)
    val ink = if (enabled) ringColor else ringColor.copy(alpha = 0.45f)

    Canvas(
        modifier = modifier.pointerInput(Unit) {
            awaitEachGesture {
                val w = size.width.toFloat()
                val h = size.height.toFloat()
                val radius = min(w, h) * SQUIRCLE_RADIUS_FRACTION
                val maxX = (w / 2f - radius * 1.15f).coerceAtLeast(0f)
                val maxY = (h / 2f - radius * 1.15f).coerceAtLeast(0f)
                fun clamp(o: Offset) = Offset(o.x.coerceIn(-maxX, maxX), o.y.coerceIn(-maxY, maxY))

                val down = awaitFirstDown(requireUnconsumed = false)
                val badgeCenter = Offset(w / 2f, h / 2f) + dragOffset
                if ((down.position - badgeCenter).getDistance() > radius * GRAB_RADIUS_FACTOR) {
                    return@awaitEachGesture
                }

                springJob?.cancel()
                try {
                    val slop = awaitTouchSlopOrCancellation(down.id) { change, overSlop ->
                        change.consume()
                        dragOffset = clamp(dragOffset + overSlop)
                    }
                    if (slop != null) {
                        drag(slop.id) { change ->
                            dragOffset = clamp(dragOffset + change.positionChange())
                            change.consume()
                        }
                    }
                } finally {
                    springJob = scope.launch {
                        Animatable(dragOffset, Offset.VectorConverter).animateTo(
                            targetValue = Offset.Zero,
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                stiffness = Spring.StiffnessMediumLow,
                            ),
                        ) { dragOffset = value }
                    }
                }
            }
        },
    ) {
        val w = size.width
        val h = size.height
        val center = Offset(w / 2f, h / 2f)
        val badgeCenter = center + dragOffset
        val baseR = min(w, h) * SQUIRCLE_RADIUS_FRACTION
        val twoPi = (2.0 * PI).toFloat()
        val t = phase * twoPi
        val breath = if (enabled) 0.5f + 0.5f * sin(t * 2f) else 0f

        val driftX = if (enabled) baseR * 0.14f * cos(t) else 0f
        val driftY = if (enabled) baseR * 0.08f * sin(t) else 0f
        val leftCenter = Offset(
            badgeCenter.x - baseR * 0.72f + driftX,
            badgeCenter.y - baseR * 0.08f + driftY,
        )
        val rightCenter = Offset(
            badgeCenter.x + baseR * 0.76f - driftX,
            badgeCenter.y + baseR * 0.08f - driftY,
        )

        val discFactors = floatArrayOf(2.70f, 2.06f, 1.50f, 1.05f)
        val discAlphas = floatArrayOf(0.085f, 0.12f, 0.16f, 0.21f)
        val dimScale = if (enabled) 1f else 0.35f

        for (i in discFactors.indices) {
            val wave = if (enabled) 1f + 0.035f * sin(t * 2f - i * 0.7f) else 1f
            val rLeft = baseR * discFactors[i] * wave
            val rRight = baseR * discFactors[i] * 0.92f * wave
            val a = discAlphas[i] * dimScale
            drawCircle(
                color = primary.copy(alpha = a),
                radius = rLeft,
                center = leftCenter,
            )
            drawCircle(
                color = secondaryGlow.copy(alpha = a * 0.85f),
                radius = rRight,
                center = rightCenter,
            )
        }

        val haloR = baseR * (1.34f + 0.07f * breath)
        val haloPath = buildSquirclePath(badgeCenter, haloR)
        drawPath(
            path = haloPath,
            color = primary.copy(alpha = if (enabled) (0.34f - 0.10f * breath) else 0.12f),
            style = Stroke(width = 1.25f * density),
        )

        val sqR = baseR * (1f + 0.02f * breath)
        val sqPath = buildSquirclePath(badgeCenter, sqR)
        drawPath(
            path = sqPath,
            color = badgeFill.copy(alpha = if (enabled) 0.92f else 0.74f),
        )
        drawPath(
            path = sqPath,
            color = badgeStroke.copy(alpha = if (enabled) 0.12f else 0.07f),
            style = Stroke(width = 1.15f * density),
        )

        if (isMiSound) {
            drawOneUiSoundBars(enabled, t, badgeCenter, sqR, ink, primary)
        } else {
            drawOneUiSpatialArcs(enabled, t, breath, badgeCenter, sqR, ink, primary)
        }
    }
}

private fun buildSquirclePath(center: Offset, radius: Float, exponent: Float = 4.4f): Path {
    val path = Path()
    val steps = 96
    val twoPi = (2.0 * PI).toFloat()
    val p = 2f / exponent
    for (i in 0..steps) {
        val a = (i.toFloat() / steps) * twoPi
        val ca = cos(a)
        val sa = sin(a)
        val x = center.x + radius * (if (ca >= 0f) 1f else -1f) * abs(ca).pow(p)
        val y = center.y + radius * (if (sa >= 0f) 1f else -1f) * abs(sa).pow(p)
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    path.close()
    return path
}

private fun DrawScope.drawOneUiSpatialArcs(
    enabled: Boolean,
    t: Float,
    breath: Float,
    center: Offset,
    sqR: Float,
    ink: Color,
    primary: Color,
) {
    val radii = floatArrayOf(0.39f, 0.58f)
    val sweeps = floatArrayOf(62f, 70f)
    val strokeW = sqR * 0.095f

    for (i in radii.indices) {
        val wave = if (enabled) 0.5f + 0.5f * sin(t * 2f - i * 1.1f) else 0.25f
        val r = sqR * (radii[i] + if (enabled) 0.035f * wave else 0f)
        val alpha = if (enabled) 0.45f + 0.55f * wave else 0.35f
        val col = primary.copy(alpha = alpha)
        val sw = sweeps[i]
        val topLeft = Offset(center.x - r, center.y - r)
        val arcSize = Size(r * 2f, r * 2f)
        val style = Stroke(width = strokeW, cap = StrokeCap.Round)

        drawArc(
            color = col,
            startAngle = -sw / 2f,
            sweepAngle = sw,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = style,
        )
        drawArc(
            color = col,
            startAngle = 180f - sw / 2f,
            sweepAngle = sw,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = style,
        )
    }

    drawCircle(
        color = ink,
        radius = sqR * (0.135f + 0.02f * breath),
        center = center,
    )
}

private fun DrawScope.drawOneUiSoundBars(
    enabled: Boolean,
    t: Float,
    center: Offset,
    sqR: Float,
    ink: Color,
    primary: Color,
) {
    val barW = sqR * 0.19f
    val gap = sqR * 0.17f
    val totalW = 3f * barW + 2f * gap
    val startX = center.x - totalW / 2f
    val maxH = sqR * 0.96f
    val minH = sqR * 0.34f
    val weights = floatArrayOf(0.58f, 1.0f, 0.68f)
    val offsets = floatArrayOf(0.0f, 1.4f, 2.8f)

    for (i in 0 until 3) {
        val anim = if (enabled) 0.35f + 0.65f * (0.5f + 0.5f * sin(t * 2.5f + offsets[i])) else 0.18f
        val barH = (minH + (maxH - minH) * weights[i] * anim).coerceAtLeast(barW)
        val left = startX + i * (barW + gap)
        val top = center.y - barH / 2f
        val col = if (i == 1) primary else ink.copy(alpha = if (enabled) 0.92f else 0.5f)
        drawRoundRect(
            color = col,
            topLeft = Offset(left, top),
            size = Size(barW, barH),
            cornerRadius = CornerRadius(barW / 2f, barW / 2f),
        )
    }
}

private const val CYCLE_NANOS = 7_200_000_000f
private const val SQUIRCLE_RADIUS_FRACTION = 0.36f
private const val GRAB_RADIUS_FACTOR = 1.35f
