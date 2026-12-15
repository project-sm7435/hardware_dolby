/*
 * Copyright (C) 2024-2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package org.lunaris.dolby.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sin
import kotlinx.coroutines.launch
import org.lunaris.dolby.R
import org.lunaris.dolby.utils.HapticFeedbackHelper
import org.lunaris.dolby.utils.rememberHapticFeedback

private fun lerpFloat(start: Float, stop: Float, fraction: Float): Float =
    start + (stop - start) * fraction

@Composable
fun FloatingNavToolbar(
    currentRoute: String,
    onNavigate: (String) -> Unit,
    modifier: Modifier = Modifier,
    pagerPositionProvider: () -> Float = {
        when (currentRoute) {
            "equalizer" -> 1f
            "advanced" -> 2f
            else -> 0f
        }
    },
) {
    val haptic = rememberHapticFeedback()
    val scope = rememberCoroutineScope()
    val routes = remember { listOf("settings", "equalizer", "advanced") }
    val selectedIndex = routes.indexOf(currentRoute).coerceAtLeast(0)
    val tabLefts = remember { FloatArray(routes.size) }
    val tabWidths = remember { FloatArray(routes.size) }
    var layoutVersion by remember { mutableIntStateOf(0) }
    val pillColor = MaterialTheme.colorScheme.primaryContainer

    Surface(
        modifier = modifier.widthIn(max = 440.dp),
        shape = RoundedCornerShape(34.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
        shadowElevation = 6.dp,
        tonalElevation = 3.dp,
    ) {
        Box(modifier = Modifier.padding(6.dp)) {
            Row(
                modifier = Modifier
                    .drawBehind {
                        @Suppress("UNUSED_EXPRESSION")
                        layoutVersion
                        val pos = pagerPositionProvider().coerceIn(0f, (routes.size - 1).toFloat())
                        val leftIndex = floor(pos).toInt().coerceIn(0, routes.lastIndex)
                        val rightIndex = ceil(pos).toInt().coerceIn(0, routes.lastIndex)
                        val fraction = pos - leftIndex
                        val leftW = tabWidths[leftIndex]
                        val rightW = tabWidths[rightIndex]
                        if (leftW > 0f && rightW > 0f) {
                            val leftX = lerpFloat(tabLefts[leftIndex], tabLefts[rightIndex], fraction)
                            val width = lerpFloat(leftW, rightW, fraction)
                            val stretch = sin(fraction * PI).toFloat() * 6.dp.toPx()
                            val cornerPx = 26.dp.toPx()
                            val drawLeft = (leftX - stretch * 0.5f).coerceAtLeast(0f)
                            val drawWidth = (width + stretch).coerceAtMost(size.width - drawLeft)
                            drawRoundRect(
                                color = pillColor,
                                topLeft = Offset(drawLeft, 0f),
                                size = Size(drawWidth, size.height),
                                cornerRadius = CornerRadius(cornerPx, cornerPx),
                            )
                        }
                    }
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                routes.forEachIndexed { index, route ->
                    val selected = selectedIndex == index
                    NavToolbarItem(
                        icon = when (route) {
                            "equalizer" -> Icons.Rounded.GraphicEq
                            "advanced" -> Icons.Rounded.Tune
                            else -> Icons.Rounded.Home
                        },
                        label = stringResource(
                            when (route) {
                                "equalizer" -> R.string.equalizer
                                "advanced" -> R.string.advanced
                                else -> R.string.home
                            }
                        ),
                        index = index,
                        selected = selected,
                        pagerPositionProvider = pagerPositionProvider,
                        onClick = {
                            if (route != currentRoute) {
                                scope.launch {
                                    haptic.performHaptic(HapticFeedbackHelper.HapticIntensity.CLICK)
                                }
                                onNavigate(route)
                            }
                        },
                        modifier = Modifier.onGloballyPositioned { coords ->
                            val newX = coords.positionInParent().x
                            val newW = coords.size.width.toFloat()
                            if (tabLefts[index] != newX || tabWidths[index] != newW) {
                                tabLefts[index] = newX
                                tabWidths[index] = newW
                                layoutVersion++
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun NavToolbarItem(
    icon: ImageVector,
    label: String,
    index: Int,
    selected: Boolean,
    pagerPositionProvider: () -> Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 480f),
        label = "navigation_press",
    )
    val contentColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "navigation_content_color",
    )

    Row(
        modifier = modifier
            .sizeIn(minWidth = 54.dp, minHeight = 52.dp)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(RoundedCornerShape(26.dp))
            .selectable(
                selected = selected,
                interactionSource = interaction,
                indication = LocalIndication.current,
                role = Role.Tab,
                onClick = onClick,
            )
            .semantics { contentDescription = label }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides contentColor) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier
                    .size(20.dp)
                    .graphicsLayer {
                        val active = (1f - abs(pagerPositionProvider() - index)).coerceIn(0f, 1f)
                        val s = 1f + 0.08f * active
                        scaleX = s
                        scaleY = s
                    },
            )
            Text(
                text = label,
                modifier = Modifier
                    .padding(start = 6.dp)
                    .clearAndSetSemantics {},
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelLargeEmphasized,
            )
        }
    }
}
