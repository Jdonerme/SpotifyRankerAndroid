package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Reusable leaderboard navigation overlay providing:
 * 1. A draggable vertical fast-scrollbar along the trailing edge (48.dp touch zone, sleek thumb,
 *    and a floating `#rank` pill indicator while scrubbing).
 * 2. A compact floating "Back to Top" button that fades in once scrolled down.
 *
 * Automatically hides while a row is actively being drag-reordered so gestures never collide.
 */
@Composable
fun BoxScope.LeaderboardFastScrollOverlay(
    lazyListState: LazyListState,
    itemCount: Int,
    headerItemCount: Int = 0,
    isDraggingRow: Boolean = false,
    rankLabelForItemIndex: ((Int) -> String)? = null,
    testTagPrefix: String = "leaderboard",
) {
    val studio = LocalStudioColors.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current

    val showBackToTop by remember(lazyListState) {
        derivedStateOf {
            lazyListState.firstVisibleItemIndex >= (headerItemCount + 4).coerceAtLeast(4)
        }
    }

    val scrollInfo by remember(lazyListState, itemCount, headerItemCount) {
        derivedStateOf {
            val layoutInfo = lazyListState.layoutInfo
            val total = layoutInfo.totalItemsCount
            val visible = layoutInfo.visibleItemsInfo.size
            val scrollable = total > visible && itemCount >= 8
            val maxFirstIndex = (total - visible).coerceAtLeast(1)
            val currentFirst = lazyListState.firstVisibleItemIndex.coerceIn(0, maxFirstIndex)
            val fraction = (currentFirst.toFloat() / maxFirstIndex.toFloat()).coerceIn(0f, 1f)
            Triple(scrollable, fraction, maxFirstIndex)
        }
    }

    val (isScrollable, listFraction, maxFirstIndex) = scrollInfo
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubFraction by remember { mutableFloatStateOf(0f) }
    var trackHeightPx by remember { mutableFloatStateOf(0f) }
    var activeScrollJob by remember { mutableStateOf<Job?>(null) }

    val activeFraction = if (isScrubbing) scrubFraction else listFraction
    val thumbHeightDp = 52.dp
    val thumbHeightPx = with(density) { thumbHeightDp.toPx() }
    val verticalInsetPx = with(density) { 20.dp.toPx() }

    fun jumpToFraction(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        scrubFraction = clamped
        val targetIndex = (clamped * maxFirstIndex).roundToInt().coerceIn(0, maxFirstIndex)
        activeScrollJob?.cancel()
        activeScrollJob = scope.launch {
            lazyListState.scrollToItem(targetIndex)
        }
    }

    fun jumpToRawY(rawY: Float) {
        val usableHeight = (trackHeightPx - thumbHeightPx - verticalInsetPx * 2f).coerceAtLeast(1f)
        val clamped = ((rawY - verticalInsetPx - thumbHeightPx / 2f) / usableHeight).coerceIn(0f, 1f)
        jumpToFraction(clamped)
    }

    // 1. Draggable vertical fast-scrollbar along trailing edge
    if (isScrollable && !isDraggingRow) {
        val thumbWidth by animateDpAsState(
            targetValue = if (isScrubbing) 8.dp else 5.dp,
            label = "fast_scroll_thumb_width",
        )
        val thumbAlpha by animateFloatAsState(
            targetValue = if (isScrubbing || lazyListState.isScrollInProgress) 1f else 0.55f,
            label = "fast_scroll_thumb_alpha",
        )

        val usableHeight = (trackHeightPx - thumbHeightPx - verticalInsetPx * 2f).coerceAtLeast(0f)
        val thumbOffsetY = (verticalInsetPx + activeFraction * usableHeight).roundToInt()

        val activeDataIndex = ((activeFraction * (itemCount - 1).coerceAtLeast(0)).roundToInt())
            .coerceIn(0, (itemCount - 1).coerceAtLeast(0))
        val bubbleLabel = rankLabelForItemIndex?.invoke(activeDataIndex) ?: "#${activeDataIndex + 1}"

        var dragThumbTopY by remember { mutableFloatStateOf(0f) }
        val latestActiveFraction by rememberUpdatedState(activeFraction)
        val latestUsableHeight by rememberUpdatedState(usableHeight)

        // Outer rail tracks full height and only captures vertical drags along the narrow 16dp edge
        // (no full-height tap-to-jump, so card menu dots along the right edge stay reliably clickable).
        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .padding(top = 8.dp, bottom = 76.dp)
                .width(16.dp)
                .onSizeChanged { trackHeightPx = it.height.toFloat() }
                .pointerInput(maxFirstIndex, itemCount) {
                    detectVerticalDragGestures(
                        onDragStart = { offset ->
                            isScrubbing = true
                            jumpToRawY(offset.y)
                        },
                        onVerticalDrag = { change, _ ->
                            change.consume()
                            jumpToRawY(change.position.y)
                        },
                        onDragEnd = { isScrubbing = false },
                        onDragCancel = { isScrubbing = false },
                    )
                }
                .testTag("${testTagPrefix}_fast_scrollbar"),
        ) {
            // Subtle vertical rail track while scrubbing
            if (isScrubbing) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 5.dp, top = 20.dp, bottom = 20.dp)
                        .width(3.dp)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(2.dp))
                        .background(studio.borderStrong.copy(alpha = 0.65f)),
                )
            }
        }

        // Draggable 48dp thumb touch target positioned only around the active thumb pill
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 8.dp)
                .offset { IntOffset(x = 0, y = thumbOffsetY) }
                .width(48.dp)
                .height(thumbHeightDp)
                .pointerInput(maxFirstIndex, itemCount) {
                    detectVerticalDragGestures(
                        onDragStart = {
                            isScrubbing = true
                            dragThumbTopY = latestActiveFraction * latestUsableHeight
                        },
                        onVerticalDrag = { change, dragAmount ->
                            change.consume()
                            val currentUsable = latestUsableHeight
                            dragThumbTopY = (dragThumbTopY + dragAmount).coerceIn(0f, currentUsable)
                            val nextFraction = if (currentUsable > 0f) {
                                (dragThumbTopY / currentUsable).coerceIn(0f, 1f)
                            } else {
                                0f
                            }
                            jumpToFraction(nextFraction)
                        },
                        onDragEnd = { isScrubbing = false },
                        onDragCancel = { isScrubbing = false },
                    )
                },
            contentAlignment = Alignment.CenterEnd,
        ) {
            Box(
                modifier = Modifier
                    .padding(end = 3.dp)
                    .width(thumbWidth)
                    .height(thumbHeightDp)
                    .alpha(thumbAlpha)
                    .clip(RoundedCornerShape(4.dp))
                    .background(if (isScrubbing) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)),
            )
        }

        // Floating rank indicator bubble while actively scrubbing
        if (isScrubbing && trackHeightPx > 0f) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 8.dp, end = 40.dp)
                    .offset { IntOffset(x = 0, y = thumbOffsetY) },
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = studio.surfaceElevated,
                    border = BorderStroke(1.dp, studio.emerald),
                    shadowElevation = 6.dp,
                ) {
                    Text(
                        text = bubbleLabel,
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelLarge.fontSize,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = studio.emerald,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }

    // 2. Compact floating "Back to Top" button once scrolled down
    AnimatedVisibility(
        visible = showBackToTop && !isDraggingRow,
        enter = fadeIn() + scaleIn(initialScale = 0.85f),
        exit = fadeOut() + scaleOut(targetScale = 0.85f),
        modifier = Modifier
            .align(Alignment.BottomEnd)
            .padding(end = 18.dp, bottom = 18.dp),
    ) {
        Surface(
            onClick = {
                scope.launch {
                    lazyListState.animateScrollToItem(0)
                }
            },
            shape = CircleShape,
            color = studio.surfaceElevated,
            border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.7f)),
            shadowElevation = 6.dp,
            modifier = Modifier
                .size(48.dp)
                .testTag("${testTagPrefix}_back_to_top"),
        ) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowUp,
                    contentDescription = "Back to top",
                    tint = studio.emerald,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
    }
}
