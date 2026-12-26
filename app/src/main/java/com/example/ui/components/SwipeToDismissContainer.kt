package com.example.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

/**
 * Lightweight horizontal swipe-to-dismiss wrapper for transient pop-up notifications
 * (snackbars and dismissible status banners). Supports swiping either left or right,
 * fades smoothly as it drags, and snaps back with a gentle spring if released early.
 *
 * Uses `draggable(Orientation.Horizontal)` so vertical scrolling and tap actions
 * (such as "Undo") continue to work without interference.
 */
@Composable
fun SwipeToDismissContainer(
    dismissKey: Any?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val currentOnDismiss by rememberUpdatedState(onDismiss)

    val offsetX = remember(dismissKey) { Animatable(0f) }
    var containerWidthPx by remember { mutableIntStateOf(0) }

    val minDismissThresholdPx = with(density) { 88.dp.toPx() }
    val flingVelocityThresholdPx = with(density) { 450.dp.toPx() }

    val draggableState = rememberDraggableState { delta ->
        scope.launch {
            offsetX.snapTo(offsetX.value + delta)
        }
    }

    Box(
        modifier = modifier
            .onSizeChanged { containerWidthPx = it.width }
            .graphicsLayer {
                translationX = offsetX.value
                val widthRef = containerWidthPx.toFloat().coerceAtLeast(minDismissThresholdPx * 2f)
                alpha = (1f - (abs(offsetX.value) / (widthRef * 0.72f))).coerceIn(0f, 1f)
            }
            .draggable(
                state = draggableState,
                orientation = Orientation.Horizontal,
                onDragStopped = { velocity ->
                    val width = containerWidthPx.toFloat().coerceAtLeast(minDismissThresholdPx * 2f)
                    val dismissThreshold = maxOf(width * 0.28f, minDismissThresholdPx)
                    val isFling = abs(velocity) >= flingVelocityThresholdPx
                    val isPastThreshold = abs(offsetX.value) >= dismissThreshold

                    if (isFling || isPastThreshold) {
                        val rawDirection = if (isFling) velocity.sign else offsetX.value.sign
                        val direction = if (rawDirection == 0f) 1f else rawDirection
                        scope.launch {
                            offsetX.animateTo(
                                targetValue = direction * width * 1.15f,
                                animationSpec = tween(durationMillis = 150),
                            )
                            currentOnDismiss()
                        }
                    } else {
                        scope.launch {
                            offsetX.animateTo(
                                targetValue = 0f,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessMediumLow,
                                ),
                            )
                        }
                    }
                },
            ),
    ) {
        content()
    }
}
