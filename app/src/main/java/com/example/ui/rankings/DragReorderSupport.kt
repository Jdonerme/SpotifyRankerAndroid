package com.example.ui.rankings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material.icons.outlined.CompareArrows
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DragIndicator
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.example.domain.TrackPeakTracker
import com.example.domain.formatCappedPlayCount
import com.example.domain.formatCappedPlaysLabel
import com.example.ui.stats.EloSparklineChart
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.StudioCard
import com.example.ui.components.formatElo
import com.example.ui.components.formatSignedDelta
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Shared drag-to-reorder controller used by Session Reorder, Songs, Albums, and Artists lists.
 *
 * Key design choices for zero-lag, zero-drop dragging:
 * - Gestures live on the parent container (`leaderboardDragGestureHost`), never inside recycled
 *   `LazyColumn` items, so scrolling a dragged card far off-screen never cancels the gesture.
 * - The dragged card renders in a sibling [FloatingDragOverlay] whose `translationY` reads
 *   [overlayTopY] strictly inside `graphicsLayer { }`, keeping 1:1 finger tracking with zero
 *   per-frame recomposition and zero swap-frame snapback.
 * - Auto-scrolling runs on `withFrameNanos` scaled by frame delta time so scroll speed is
 *   consistent across 60Hz, 90Hz, and 120Hz displays.
 */
@Stable
class LeaderboardDragController<T>(
    val lazyListState: LazyListState,
    private val keyOf: (T) -> String,
    private val onCommit: (snapshot: List<T>, fromIndex: Int, toIndex: Int) -> Unit,
    private val maxScrollBoostPx: Float = MAX_SCROLL_BOOST_PX,
    private val minScrollSpeedPx: Float = MIN_SCROLL_SPEED_PX,
    private val maxEdgePenetration: Float = MAX_EDGE_PENETRATION,
) {
    var draggingKey by mutableStateOf<String?>(null)
        private set

    var draggingItem by mutableStateOf<T?>(null)
        private set

    var draggingDisplayIndex by mutableIntStateOf(-1)
        private set

    /**
     * Top Y coordinate of the floating overlay card relative to the host `Box`.
     * Read ONLY inside a `graphicsLayer { }` block so dragging triggers zero recompositions.
     */
    var overlayTopY by mutableFloatStateOf(0f)
        private set

    var autoScrollSpeedPx by mutableFloatStateOf(0f)
        private set

    private var initialSnapshot: List<T> = emptyList()
    private var workingRows by mutableStateOf<List<T>?>(null)
    private var keyToIndex = HashMap<String, Int>()
    private var startIndex by mutableIntStateOf(-1)
    private var currentIndex by mutableIntStateOf(-1)
    private var pointerViewportY: Float = Float.NaN
    private var grabOffsetY: Float = 0f
    private var draggedItemSizePx: Float = 0f
    private var autoScrollDistancePx: Float = 0f
    private var autoScrollDirection: Int = 0
    private var lastNonZeroScrollDirection: Int = 0
    private var isReversalScroll: Boolean = false

    val isDragging: Boolean
        get() = draggingKey != null

    fun activeRows(sourceRows: List<T>): List<T> =
        if (draggingKey != null) workingRows ?: sourceRows else sourceRows

    fun startDrag(
        itemKey: String,
        sourceRows: List<T>,
        touchY: Float,
        itemTopY: Float,
        itemSizePx: Float,
    ) {
        val idx = sourceRows.indexOfFirst { keyOf(it) == itemKey }
        if (idx < 0 || sourceRows.size < 2) return
        val working = sourceRows.toMutableList()
        initialSnapshot = sourceRows
        workingRows = working
        rebuildIndexMap(working)
        startIndex = idx
        currentIndex = idx
        draggingDisplayIndex = idx
        draggingItem = working[idx]
        draggedItemSizePx = itemSizePx.coerceAtLeast(1f)
        grabOffsetY = (touchY - itemTopY).coerceIn(0f, draggedItemSizePx)
        pointerViewportY = touchY
        updateOverlayTopY()
        autoScrollSpeedPx = 0f
        autoScrollDistancePx = 0f
        autoScrollDirection = 0
        lastNonZeroScrollDirection = 0
        isReversalScroll = false
        draggingKey = itemKey
    }

    fun onPointerMove(touchY: Float, edgeZonePx: Float) {
        if (draggingKey == null) return
        pointerViewportY = touchY
        updateOverlayTopY()
        // Stop immediately when finger pulls back into the neutral middle zone (zero coast overshoot)
        val rawTarget = computeCurrentRawTargetSpeedPx(edgeZonePx)
        if (rawTarget == 0f) {
            autoScrollSpeedPx = 0f
            autoScrollDistancePx = 0f
            autoScrollDirection = 0
            isReversalScroll = false
        }
        checkSwaps()
    }

    suspend fun performAutoScrollStep(edgeZonePx: Float, dtFactor: Float = 1f): Boolean {
        if (draggingKey == null) return false
        val clampedDt = dtFactor.coerceIn(0.25f, 3f)
        val bounds = currentDraggableBounds()
        val rawTarget = computeCurrentRawTargetSpeedPx(edgeZonePx, bounds)
        val targetDir = when {
            rawTarget < 0f && bounds.canAutoScrollUp -> -1
            rawTarget > 0f && bounds.canAutoScrollDown -> 1
            else -> 0
        }
        if (targetDir == 0) {
            autoScrollSpeedPx = 0f
            autoScrollDistancePx = 0f
            autoScrollDirection = 0
            isReversalScroll = false
            updateOverlayTopY()
            checkSwaps()
            return false
        }
        if (targetDir != autoScrollDirection) {
            isReversalScroll = isDirectionReversal(
                lastNonZeroDirection = lastNonZeroScrollDirection,
                targetDirection = targetDir,
            )
            autoScrollDirection = targetDir
            autoScrollDistancePx = 0f
            autoScrollSpeedPx = 0f
        }

        val rampMultiplier = computeProgressiveRampMultiplier(
            scrolledDistancePx = autoScrollDistancePx,
            cardHeightPx = draggedItemSizePx,
            isReversal = isReversalScroll,
        )
        val rampedMagnitude = (abs(rawTarget) * rampMultiplier).coerceAtLeast(MIN_RAMPED_SCROLL_SPEED_PX)
        val rampedTarget = rampedMagnitude * targetDir
        autoScrollSpeedPx = smoothAutoScrollVelocity(
            currentVelocity = autoScrollSpeedPx,
            targetVelocity = rampedTarget,
            dtFactor = clampedDt,
            isReversal = isReversalScroll,
        )

        var stepPx = autoScrollSpeedPx * clampedDt
        if (stepPx < 0f && bounds.maxRemainingUpScrollPx != null) {
            stepPx = stepPx.coerceAtLeast(-bounds.maxRemainingUpScrollPx)
        } else if (stepPx > 0f && bounds.maxRemainingDownScrollPx != null) {
            stepPx = stepPx.coerceAtMost(bounds.maxRemainingDownScrollPx)
        }
        if (stepPx == 0f) {
            autoScrollSpeedPx = 0f
            updateOverlayTopY()
            checkSwaps()
            return false
        }

        val consumed = lazyListState.scrollBy(stepPx)
        if (consumed != 0f) {
            autoScrollDistancePx += abs(consumed)
            if (autoScrollDistancePx >= draggedItemSizePx * REVERSAL_ARM_CARDS) {
                lastNonZeroScrollDirection = targetDir
            }
        }
        // Keep floating card clamped inside the live song-box bounds even while finger holds steady
        updateOverlayTopY()
        // Always check swaps — even at the top/bottom limit or when dragging fast past rows
        checkSwaps()
        return consumed != 0f
    }

    fun finishDrag() {
        val snap = initialSnapshot
        val from = startIndex
        val to = currentIndex
        resetInternal()
        if (from >= 0 && to >= 0 && from != to && snap.isNotEmpty()) {
            onCommit(snap, from, to)
        }
    }

    fun cancelDrag() {
        resetInternal()
    }

    private fun resetInternal() {
        draggingKey = null
        draggingItem = null
        draggingDisplayIndex = -1
        workingRows = null
        keyToIndex.clear()
        initialSnapshot = emptyList()
        startIndex = -1
        currentIndex = -1
        overlayTopY = 0f
        autoScrollSpeedPx = 0f
        autoScrollDistancePx = 0f
        autoScrollDirection = 0
        lastNonZeroScrollDirection = 0
        isReversalScroll = false
        pointerViewportY = Float.NaN
        grabOffsetY = 0f
        draggedItemSizePx = 0f
    }

    private fun currentViewportHeightPx(): Float {
        val layoutInfo = lazyListState.layoutInfo
        val h = layoutInfo.viewportSize.height
        return if (h > 0) {
            h.toFloat()
        } else {
            (layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset).toFloat().coerceAtLeast(0f)
        }
    }

    private fun updateOverlayTopY() {
        if (pointerViewportY.isNaN()) return
        val bounds = currentDraggableBounds()
        overlayTopY = computeOverlayTopY(
            pointerViewportY = pointerViewportY,
            grabOffsetY = grabOffsetY,
            viewportHeightPx = currentViewportHeightPx(),
            cardHeightPx = draggedItemSizePx,
            minTopY = bounds.minTopY,
            maxTopY = bounds.maxTopY,
        )
    }

    private fun currentDraggableBounds(): DragVerticalBounds {
        val layoutInfo = lazyListState.layoutInfo
        val viewportHeight = currentViewportHeightPx()
        val rows = workingRows
        if (rows.isNullOrEmpty() || viewportHeight <= 0f) {
            val fallbackMax = (viewportHeight - draggedItemSizePx).coerceAtLeast(0f)
            return DragVerticalBounds(
                minTopY = 0f,
                maxTopY = fallbackMax,
                canAutoScrollUp = lazyListState.canScrollBackward,
                canAutoScrollDown = lazyListState.canScrollForward,
                maxRemainingUpScrollPx = null,
                maxRemainingDownScrollPx = null,
            )
        }

        val firstKey = keyOf(rows.first())
        val lastKey = keyOf(rows.last())
        val vStart = layoutInfo.viewportStartOffset.toFloat()
        var firstItemTopY: Float? = null
        var lastItemBottomY: Float? = null
        for (info in layoutInfo.visibleItemsInfo) {
            val key = info.key as? String ?: continue
            if (key == firstKey) {
                firstItemTopY = info.offset - vStart
            }
            if (key == lastKey) {
                lastItemBottomY = (info.offset - vStart) + info.size
            }
        }

        return computeDraggableVerticalBounds(
            viewportHeightPx = viewportHeight,
            cardHeightPx = draggedItemSizePx,
            beforeContentPaddingPx = layoutInfo.beforeContentPadding.toFloat(),
            afterContentPaddingPx = layoutInfo.afterContentPadding.toFloat(),
            firstItemTopY = firstItemTopY,
            lastItemBottomY = lastItemBottomY,
            canScrollBackward = lazyListState.canScrollBackward,
            canScrollForward = lazyListState.canScrollForward,
        )
    }

    private fun computeCurrentRawTargetSpeedPx(
        edgeZonePx: Float,
        bounds: DragVerticalBounds = currentDraggableBounds(),
    ): Float {
        if (pointerViewportY.isNaN()) return 0f
        val viewportHeight = currentViewportHeightPx()
        if (viewportHeight <= 0f) return 0f
        val speed = computeAutoScrollSpeedPx(
            pointerViewportY = pointerViewportY,
            viewportHeightPx = viewportHeight,
            edgeZonePx = edgeZonePx,
            cardCenterY = overlayTopY + draggedItemSizePx / 2f,
            cardHeightPx = draggedItemSizePx,
            maxScrollBoostPx = maxScrollBoostPx,
            minScrollSpeedPx = minScrollSpeedPx,
            maxEdgePenetration = maxEdgePenetration,
        )
        return when {
            speed < 0f && !bounds.canAutoScrollUp -> 0f
            speed > 0f && !bounds.canAutoScrollDown -> 0f
            else -> speed
        }
    }

    private fun checkSwaps() {
        val activeKey = draggingKey ?: return
        val rows = workingRows ?: return
        val idx = currentIndex
        if (idx !in rows.indices) return

        val layoutInfo = lazyListState.layoutInfo
        val vStart = layoutInfo.viewportStartOffset.toFloat()
        val bounds = currentDraggableBounds()
        // Use the unclamped finger-derived card center for swap thresholds so clamping the floating
        // card visually at Song #1 or the last song still crosses their center hysteresis cleanly.
        val draggedCenterY = if (!pointerViewportY.isNaN()) {
            (pointerViewportY - grabOffsetY) + draggedItemSizePx / 2f
        } else {
            overlayTopY + draggedItemSizePx / 2f
        }

        // Collect visible draggable items in list order with centers in host-Box coordinates
        val visibleDraggable = ArrayList<VisibleSwapTarget>(layoutInfo.visibleItemsInfo.size)
        for (info in layoutInfo.visibleItemsInfo) {
            val key = info.key as? String ?: continue
            val rowIdx = keyToIndex[key] ?: continue
            val top = info.offset - vStart
            visibleDraggable.add(
                VisibleSwapTarget(
                    rowIndex = rowIdx,
                    centerY = top + info.size / 2f,
                    sizePx = info.size.toFloat(),
                    isDraggedPlaceholder = key == activeKey,
                ),
            )
        }
        if (visibleDraggable.isEmpty()) return

        val targetIndex = computeSwapTargetIndex(
            currentIndex = idx,
            listSize = rows.size,
            draggedCenterY = draggedCenterY,
            visibleTargets = visibleDraggable,
            autoScrollSpeedPx = autoScrollSpeedPx,
            canScrollBackward = bounds.canAutoScrollUp,
            canScrollForward = bounds.canAutoScrollDown,
        )

        if (targetIndex != idx && targetIndex in rows.indices) {
            moveWorkingItem(idx, targetIndex)
        }
    }

    private fun moveWorkingItem(from: Int, to: Int) {
        val list = workingRows?.toMutableList() ?: return
        if (from !in list.indices || to !in list.indices || from == to) return
        val item = list.removeAt(from)
        list.add(to, item)
        rebuildIndexMap(list)
        workingRows = list
        currentIndex = to
        draggingDisplayIndex = to
    }

    private fun rebuildIndexMap(list: List<T>) {
        keyToIndex.clear()
        for (i in list.indices) {
            keyToIndex[keyOf(list[i])] = i
        }
    }

    internal data class VisibleSwapTarget(
        val rowIndex: Int,
        val centerY: Float,
        val sizePx: Float,
        val isDraggedPlaceholder: Boolean,
    )

    internal data class DragVerticalBounds(
        val minTopY: Float,
        val maxTopY: Float,
        val canAutoScrollUp: Boolean,
        val canAutoScrollDown: Boolean,
        val maxRemainingUpScrollPx: Float?,
        val maxRemainingDownScrollPx: Float?,
    )

    companion object {
        internal const val MIN_SCROLL_SPEED_PX = 2.0f
        internal const val MIN_RAMPED_SCROLL_SPEED_PX = 1.5f
        internal const val MAX_SCROLL_BOOST_PX = 32.0f
        internal const val MAX_EDGE_PENETRATION = 1.5f
        const val LEADERBOARD_MAX_SCROLL_BOOST_PX = 96.0f
        const val SESSION_MIN_SCROLL_SPEED_PX = 1.5f
        const val SESSION_MAX_SCROLL_BOOST_PX = 24.0f
        const val SESSION_MAX_EDGE_PENETRATION = 1.35f
        internal const val RAMP_UP_CARDS = 2.0f
        internal const val RAMP_START_MULTIPLIER = 0.25f
        internal const val REVERSAL_RAMP_UP_CARDS = 7.0f
        internal const val REVERSAL_RAMP_START_MULTIPLIER = 0.05f
        internal const val REVERSAL_ARM_CARDS = 0.25f
        internal const val ACCEL_SMOOTHING_PER_FRAME = 0.20f
        internal const val REVERSAL_ACCEL_SMOOTHING_PER_FRAME = 0.06f
        internal const val DECEL_SMOOTHING_PER_FRAME = 0.55f

        internal fun isDirectionReversal(
            lastNonZeroDirection: Int,
            targetDirection: Int,
        ): Boolean = lastNonZeroDirection != 0 && targetDirection != 0 && targetDirection != lastNonZeroDirection

        internal fun computeDraggableVerticalBounds(
            viewportHeightPx: Float,
            cardHeightPx: Float,
            beforeContentPaddingPx: Float,
            afterContentPaddingPx: Float,
            firstItemTopY: Float?,
            lastItemBottomY: Float?,
            canScrollBackward: Boolean,
            canScrollForward: Boolean,
        ): DragVerticalBounds {
            if (viewportHeightPx <= 0f) {
                return DragVerticalBounds(
                    minTopY = 0f,
                    maxTopY = 0f,
                    canAutoScrollUp = canScrollBackward,
                    canAutoScrollDown = canScrollForward,
                    maxRemainingUpScrollPx = null,
                    maxRemainingDownScrollPx = null,
                )
            }
            // Small inset accounts for the 1.02x scale on the lifted card so it never clips past the box edge
            val scaleInset = (cardHeightPx * 0.015f).coerceIn(0f, 6f)
            val viewportMinTop = scaleInset
            val viewportMaxTop = (viewportHeightPx - scaleInset - cardHeightPx).coerceAtLeast(viewportMinTop)

            val minTopY = if (firstItemTopY != null) {
                firstItemTopY.coerceIn(viewportMinTop, viewportMaxTop)
            } else {
                viewportMinTop
            }
            val maxTopY = if (lastItemBottomY != null) {
                (lastItemBottomY - cardHeightPx).coerceIn(minTopY, viewportMaxTop)
            } else {
                viewportMaxTop
            }

            val topScrollStopY = beforeContentPaddingPx.coerceAtLeast(scaleInset)
            val bottomScrollStopY = (viewportHeightPx - afterContentPaddingPx).coerceAtMost(viewportHeightPx - scaleInset)

            val remainingUp = if (firstItemTopY != null) {
                (topScrollStopY - firstItemTopY).coerceAtLeast(0f)
            } else {
                null
            }
            val remainingDown = if (lastItemBottomY != null) {
                (lastItemBottomY - bottomScrollStopY).coerceAtLeast(0f)
            } else {
                null
            }

            val allowUp = canScrollBackward && (remainingUp == null || remainingUp > 1f)
            val allowDown = canScrollForward && (remainingDown == null || remainingDown > 1f)

            return DragVerticalBounds(
                minTopY = minTopY,
                maxTopY = maxTopY,
                canAutoScrollUp = allowUp,
                canAutoScrollDown = allowDown,
                maxRemainingUpScrollPx = remainingUp,
                maxRemainingDownScrollPx = remainingDown,
            )
        }

        internal fun computeOverlayTopY(
            pointerViewportY: Float,
            grabOffsetY: Float,
            viewportHeightPx: Float,
            cardHeightPx: Float,
            minTopY: Float = 0f,
            maxTopY: Float = (viewportHeightPx - cardHeightPx).coerceAtLeast(0f),
        ): Float {
            val rawTop = pointerViewportY - grabOffsetY
            if (viewportHeightPx <= 0f) return rawTop
            val safeMin = minTopY.coerceAtLeast(0f)
            val safeMax = maxTopY.coerceAtLeast(safeMin)
            return rawTop.coerceIn(safeMin, safeMax)
        }

        /**
         * Spatial auto-scroll curve using a gentle cubic ease-in across the edge zone so small
         * nudges near the edge creep slowly for precision placement, while pulling right to or
         * past the viewport edge reaches full high-speed cruise across long lists.
         */
        internal fun computeAutoScrollSpeedPx(
            pointerViewportY: Float,
            viewportHeightPx: Float,
            edgeZonePx: Float,
            cardCenterY: Float,
            cardHeightPx: Float,
            maxScrollBoostPx: Float = MAX_SCROLL_BOOST_PX,
            minScrollSpeedPx: Float = MIN_SCROLL_SPEED_PX,
            maxEdgePenetration: Float = MAX_EDGE_PENETRATION,
        ): Float {
            val safeEdge = edgeZonePx.coerceAtLeast(1f)
            val safeMaxPenetration = maxEdgePenetration.coerceAtLeast(0.5f)
            val halfExtent = (cardHeightPx * 0.25f).coerceAtLeast(0f)
            // Use whichever is closer to the edge: raw finger position or dragged card edge.
            // Allowing raw pointerViewportY to go beyond [0, viewportHeight] accelerates smoothly
            // when pulling past the top/bottom bar.
            val topSignal = minOf(pointerViewportY, cardCenterY - halfExtent)
            val bottomSignal = maxOf(pointerViewportY, cardCenterY + halfExtent)

            return when {
                topSignal < safeEdge -> {
                    val penetration = (safeEdge - topSignal) / safeEdge
                    val norm = penetration.coerceIn(0f, safeMaxPenetration)
                    val cubic = norm * norm * norm
                    -(minScrollSpeedPx + cubic * maxScrollBoostPx)
                }
                bottomSignal > viewportHeightPx - safeEdge -> {
                    val penetration = (bottomSignal - (viewportHeightPx - safeEdge)) / safeEdge
                    val norm = penetration.coerceIn(0f, safeMaxPenetration)
                    val cubic = norm * norm * norm
                    minScrollSpeedPx + cubic * maxScrollBoostPx
                }
                else -> 0f
            }
        }

        /**
         * Distance-driven ramp that starts auto-scrolling gently (~25% speed, or ~5% with a
         * quadratic ease-in after reversing direction to correct an overshoot) and smoothly
         * accelerates to 100% over [RAMP_UP_CARDS] (2 cards normally, or [REVERSAL_RAMP_UP_CARDS]
         * = 7 cards on reversal).
         */
        internal fun computeProgressiveRampMultiplier(
            scrolledDistancePx: Float,
            cardHeightPx: Float,
            isReversal: Boolean = false,
        ): Float {
            val rampCards = if (isReversal) REVERSAL_RAMP_UP_CARDS else RAMP_UP_CARDS
            val startMultiplier = if (isReversal) REVERSAL_RAMP_START_MULTIPLIER else RAMP_START_MULTIPLIER
            val rampDistancePx = (cardHeightPx.coerceAtLeast(1f) * rampCards)
            val t = (scrolledDistancePx / rampDistancePx).coerceIn(0f, 1f)
            val curve = if (isReversal) {
                t * t
            } else {
                t * t * (3f - 2f * t)
            }
            return startMultiplier + (1f - startMultiplier) * curve
        }

        /**
         * Frame-rate-independent exponential velocity smoothing:
         * - Soft ease-in when accelerating (extra gentle after a direction reversal so switching
         *   directions never feels jumpy).
         * - Fast braking when feathering the finger back from the edge.
         * - Instant stop when [targetVelocity] is 0 so releasing edge pressure never coasts past a slot.
         */
        internal fun smoothAutoScrollVelocity(
            currentVelocity: Float,
            targetVelocity: Float,
            dtFactor: Float,
            isReversal: Boolean = false,
        ): Float {
            if (targetVelocity == 0f) return 0f
            val clampedDt = dtFactor.coerceIn(0.25f, 3f)
            val startingVelocity = if (currentVelocity != 0f && sign(currentVelocity) != sign(targetVelocity)) {
                0f
            } else {
                currentVelocity
            }
            val isAccelerating = abs(targetVelocity) > abs(startingVelocity)
            val baseRate = when {
                !isAccelerating -> DECEL_SMOOTHING_PER_FRAME
                isReversal -> REVERSAL_ACCEL_SMOOTHING_PER_FRAME
                else -> ACCEL_SMOOTHING_PER_FRAME
            }
            val alpha = (1.0 - (1.0 - baseRate.toDouble()).pow(clampedDt.toDouble())).toFloat()
            return startingVelocity + (targetVelocity - startingVelocity) * alpha
        }

        /**
         * Determines where the dragged item's placeholder gap should live in `workingRows`.
         *
         * Handles three cases seamlessly:
         * 1. Normal drag inside viewport: swaps cleanly when dragged center crosses a neighbor center.
         * 2. Fast drag skipping multiple rows: jumps straight to the visible row under the card.
         * 3. Dragged placeholder recycled off-screen during auto-scroll: snaps the gap to the
         *    visible edge row (or index 0 / lastIndex at the scroll limits).
         */
        internal fun computeSwapTargetIndex(
            currentIndex: Int,
            listSize: Int,
            draggedCenterY: Float,
            visibleTargets: List<VisibleSwapTarget>,
            autoScrollSpeedPx: Float,
            canScrollBackward: Boolean,
            canScrollForward: Boolean,
        ): Int {
            if (listSize < 2 || visibleTargets.isEmpty()) return currentIndex
            val lastIdx = listSize - 1
            val firstVisible = visibleTargets.first()
            val lastVisible = visibleTargets.last()

            if (draggedCenterY < firstVisible.centerY) {
                return if (!canScrollBackward && autoScrollSpeedPx <= 0f) {
                    0
                } else {
                    firstVisible.rowIndex.coerceIn(0, lastIdx)
                }
            }
            if (draggedCenterY > lastVisible.centerY) {
                return if (!canScrollForward && autoScrollSpeedPx >= 0f) {
                    lastIdx
                } else {
                    lastVisible.rowIndex.coerceIn(0, lastIdx)
                }
            }

            // Inside visible range: find highest/lowest crossed non-placeholder neighbor
            var bestTarget = currentIndex
            val hasVisiblePlaceholder = visibleTargets.any { it.isDraggedPlaceholder }
            if (!hasVisiblePlaceholder) {
                // Placeholder was recycled off-screen; place it at the visible row nearest the card center
                return visibleTargets.minByOrNull { kotlin.math.abs(it.centerY - draggedCenterY) }
                    ?.rowIndex
                    ?.coerceIn(0, lastIdx)
                    ?: currentIndex
            }

            for (t in visibleTargets) {
                if (t.isDraggedPlaceholder) continue
                val hysteresis = t.sizePx * 0.05f
                if (t.rowIndex < currentIndex && draggedCenterY < t.centerY - hysteresis) {
                    if (t.rowIndex < bestTarget) bestTarget = t.rowIndex
                } else if (t.rowIndex > currentIndex && draggedCenterY > t.centerY + hysteresis) {
                    if (t.rowIndex > bestTarget) bestTarget = t.rowIndex
                }
            }
            return bestTarget.coerceIn(0, lastIdx)
        }
    }
}

/**
 * Host-level drag gesture recognizer mounted on the parent `Box` wrapping a `LazyColumn`.
 * Intercepts touches ONLY inside the left drag handle column of draggable items, leaving normal
 * scrolling, header controls, row menus, and right-edge fast scroll completely untouched.
 * Because this modifier is NOT inside a recycled `LazyColumn` item, dragging far off-screen
 * never drops the card.
 */
fun <T> Modifier.leaderboardDragGestureHost(
    enabled: Boolean,
    dragController: LeaderboardDragController<T>,
    sourceRowsProvider: () -> List<T>,
    keyOf: (T) -> String,
    handleMaxXPx: Float,
    edgeZonePx: Float,
    onDragHaptic: () -> Unit,
): Modifier = if (!enabled) {
    this
} else {
    pointerInput(dragController, handleMaxXPx, edgeZonePx) {
        awaitEachGesture {
            val down = awaitFirstDown(
                requireUnconsumed = false,
                pass = PointerEventPass.Initial,
            )
            if (down.position.x > handleMaxXPx) return@awaitEachGesture
            val sourceRows = sourceRowsProvider()
            if (sourceRows.size < 2) return@awaitEachGesture
            val draggableKeys = HashSet<String>(sourceRows.size * 2)
            for (row in sourceRows) {
                draggableKeys.add(keyOf(row))
            }

            val layoutInfo = dragController.lazyListState.layoutInfo
            val vStart = layoutInfo.viewportStartOffset.toFloat()
            val hit = layoutInfo.visibleItemsInfo.firstOrNull { info ->
                val key = info.key as? String ?: return@firstOrNull false
                if (key !in draggableKeys) return@firstOrNull false
                val itemTop = info.offset - vStart
                val itemBottom = itemTop + info.size
                down.position.y in itemTop..itemBottom
            } ?: return@awaitEachGesture

            val hitKey = hit.key as String
            val itemTop = hit.offset - vStart
            down.consume()
            onDragHaptic()
            dragController.startDrag(
                itemKey = hitKey,
                sourceRows = sourceRows,
                touchY = down.position.y,
                itemTopY = itemTop,
                itemSizePx = hit.size.toFloat(),
            )

            try {
                while (true) {
                    val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id }
                        ?: event.changes.firstOrNull()
                    if (change == null || !change.pressed) {
                        dragController.finishDrag()
                        break
                    }
                    change.consume()
                    dragController.onPointerMove(change.position.y, edgeZonePx)
                }
            } catch (_: CancellationException) {
                dragController.cancelDrag()
            }
        }
    }
}

/**
 * Floating drag card rendered as a sibling above the `LazyColumn`. Reads [LeaderboardDragController.overlayTopY]
 * inside `graphicsLayer { }` so finger movement executes strictly in the GPU layer phase with
 * zero per-frame recompositions.
 */
@Composable
fun <T> FloatingDragOverlay(
    dragController: LeaderboardDragController<T>,
    modifier: Modifier = Modifier,
    content: @Composable (item: T, displayIndex: Int) -> Unit,
) {
    val activeItem = dragController.draggingItem ?: return
    val displayIndex = dragController.draggingDisplayIndex.coerceAtLeast(0)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .zIndex(24f)
            .graphicsLayer {
                translationY = dragController.overlayTopY
                scaleX = 1.02f
                scaleY = 1.02f
                shadowElevation = 20f
            },
    ) {
        content(activeItem, displayIndex)
    }
}

@Composable
fun <T> rememberLeaderboardDragController(
    lazyListState: LazyListState,
    keyOf: (T) -> String,
    onCommit: (snapshot: List<T>, fromIndex: Int, toIndex: Int) -> Unit,
    maxScrollBoostPx: Float = LeaderboardDragController.MAX_SCROLL_BOOST_PX,
    minScrollSpeedPx: Float = LeaderboardDragController.MIN_SCROLL_SPEED_PX,
    maxEdgePenetration: Float = LeaderboardDragController.MAX_EDGE_PENETRATION,
): LeaderboardDragController<T> {
    val latestKeyOf by rememberUpdatedState(keyOf)
    val latestOnCommit by rememberUpdatedState(onCommit)
    return remember(lazyListState, maxScrollBoostPx, minScrollSpeedPx, maxEdgePenetration) {
        LeaderboardDragController(
            lazyListState = lazyListState,
            keyOf = { latestKeyOf(it) },
            onCommit = { snap, from, to -> latestOnCommit(snap, from, to) },
            maxScrollBoostPx = maxScrollBoostPx,
            minScrollSpeedPx = minScrollSpeedPx,
            maxEdgePenetration = maxEdgePenetration,
        )
    }
}

@Composable
fun LeaderboardEditModeBar(
    isEditMode: Boolean,
    isDbFrozen: Boolean,
    canUndo: Boolean,
    isFiltered: Boolean,
    onToggleEditMode: (Boolean) -> Unit,
    onUndo: () -> Unit,
    editHintText: String? = null,
    testTagPrefix: String = "leaderboard",
    pendingChangeCount: Int = 0,
    onSaveEdits: (() -> Unit)? = null,
) {
    val studio = LocalStudioColors.current

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Standardized View Only / Edit Order segmented toggle across Songs, Albums & Artists
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = MaterialTheme.shapes.medium,
                border = BorderStroke(
                    1.dp,
                    if (isEditMode) studio.emerald.copy(alpha = 0.6f) else studio.borderStrong,
                ),
                modifier = Modifier.weight(1f),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Surface(
                        onClick = { onToggleEditMode(false) },
                        color = if (!isEditMode) studio.surfaceElevated else MaterialTheme.colorScheme.surface,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("${testTagPrefix}_view_only_toggle"),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Lock,
                                contentDescription = "View only mode",
                                tint = if (!isEditMode) MaterialTheme.colorScheme.onSurface else studio.muted,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "View Only",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (!isEditMode) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (!isEditMode) MaterialTheme.colorScheme.onSurface else studio.muted,
                                maxLines = 1,
                            )
                        }
                    }

                    Surface(
                        onClick = { onToggleEditMode(true) },
                        enabled = !isDbFrozen,
                        color = if (isEditMode) studio.emeraldContainer else MaterialTheme.colorScheme.surface,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("${testTagPrefix}_edit_order_toggle"),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.LockOpen,
                                contentDescription = "Edit order mode",
                                tint = when {
                                    isDbFrozen -> studio.muted.copy(alpha = 0.5f)
                                    isEditMode -> studio.emerald
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Edit Order",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (isEditMode) FontWeight.SemiBold else FontWeight.Normal,
                                color = when {
                                    isDbFrozen -> studio.muted.copy(alpha = 0.5f)
                                    isEditMode -> studio.emerald
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            if (isEditMode && pendingChangeCount > 0 && onSaveEdits != null) {
                Button(
                    onClick = onSaveEdits,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = studio.emerald,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("${testTagPrefix}_save_edits_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = "Save pending rank changes",
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Save ($pendingChangeCount)", style = MaterialTheme.typography.labelMedium)
                }
            }

            if (canUndo) {
                OutlinedButton(
                    onClick = onUndo,
                    border = BorderStroke(1.dp, studio.amber.copy(alpha = 0.55f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.amber),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("${testTagPrefix}_undo_drag_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Undo,
                        contentDescription = "Undo last rank move",
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Undo", style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        AnimatedVisibility(
            visible = isEditMode,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Surface(
                color = studio.emeraldContainer.copy(alpha = 0.65f),
                shape = MaterialTheme.shapes.small,
                border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = editHintText ?: when {
                        pendingChangeCount > 0 ->
                            "$pendingChangeCount unsaved ${if (pendingChangeCount == 1) "move" else "moves"} · Drag more songs, or tap Save / View Only to confirm."
                        isFiltered ->
                            "Edit Order active (Pure Elo) · Drag handles to reorder within filtered matches. Changes save when you confirm."
                        else ->
                            "Edit Order active (Pure Elo) · Drag handles to reorder. Changes are staged until you confirm Save."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = studio.emerald,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DraggableRankingTrackRow(
    row: RankedTrackRow,
    sortMode: RankingsSortMode,
    isEditMode: Boolean,
    showSecondaryStats: Boolean,
    showTierBadge: Boolean,
    showLocateAction: Boolean,
    isDragging: Boolean,
    isHighlighted: Boolean,
    recentDragDelta: Double?,
    canRankSong: Boolean = true,
    onRowClick: () -> Unit,
    onRankSongClick: () -> Unit = {},
    onLocateClick: () -> Unit,
    onFindLiveVersionClick: (() -> Unit)? = null,
    isHiddenPlaceholder: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    val entity = row.entity
    val breakdown = row.scoreBreakdown
    val dynamicDeltaRounded = breakdown.netDynamicDelta.roundToInt()
    val showEffective = sortMode == RankingsSortMode.EFFECTIVE_SCORE

    val primaryScoreText = formatElo(if (showEffective) breakdown.effectiveScore else entity.elo)
    val primaryScoreColor = when {
        isDragging -> studio.emerald
        showEffective -> studio.sky
        else -> MaterialTheme.colorScheme.onSurface
    }
    val deltaBadgeText: String?
    val deltaBadgePositive: Boolean
    if (recentDragDelta != null) {
        deltaBadgeText = formatSignedDelta(recentDragDelta)
        deltaBadgePositive = recentDragDelta.roundToInt() >= 0
    } else if (showEffective && dynamicDeltaRounded > 0) {
        deltaBadgeText = formatSignedDelta(breakdown.netDynamicDelta)
        deltaBadgePositive = true
    } else {
        deltaBadgeText = null
        deltaBadgePositive = true
    }

    val showCompactTier = showTierBadge && !showSecondaryStats
    val showCompactBaseElo = showEffective && !showSecondaryStats

    LeaderboardEntityCardShell(
        globalRank = row.globalRank,
        title = entity.title,
        subtitle = entity.artist,
        primaryScoreText = primaryScoreText,
        primaryScoreColor = primaryScoreColor,
        deltaBadgeText = deltaBadgeText,
        deltaBadgePositive = deltaBadgePositive,
        isEditMode = isEditMode,
        isDragging = isDragging,
        isHighlighted = isHighlighted,
        isHiddenPlaceholder = isHiddenPlaceholder,
        showLocateAction = showLocateAction,
        cardTestTag = "ranking_track_row_${entity.trackId}",
        dragHandleTestTag = "drag_handle_${entity.trackId}",
        locateButtonTestTag = "locate_track_${entity.trackId}",
        menuButtonTestTag = "track_row_menu_${entity.trackId}",
        onRowClick = onRowClick,
        onLocateClick = onLocateClick,
        artwork = {
            AlbumArtworkThumbnail(
                imageUrl = entity.albumArtUrl,
                contentDescription = "${entity.title} artwork",
                size = 40.dp,
            )
        },
        compactMetaRow = if (showCompactTier || showCompactBaseElo) {
            {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showCompactTier) {
                        Surface(
                            color = studio.surfaceElevated,
                            shape = MaterialTheme.shapes.extraSmall,
                        ) {
                            Text(
                                text = "Tier ${entity.currentTier}",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                    if (showCompactBaseElo) {
                        Text(
                            text = "Elo ${formatElo(entity.elo)}",
                            style = MonoTabularStyle.copy(
                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = studio.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        } else {
            null
        },
        menuContent = { dismiss ->
            DropdownMenuItem(
                text = { Text("Rank This Song") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Outlined.CompareArrows,
                        contentDescription = null,
                        tint = studio.emerald,
                    )
                },
                enabled = canRankSong,
                onClick = {
                    dismiss()
                    onRankSongClick()
                },
                modifier = Modifier.testTag("row_menu_rank_song_${entity.trackId}"),
            )
            DropdownMenuItem(
                text = { Text("Song Details") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                onClick = {
                    dismiss()
                    onRowClick()
                },
            )
            if (showLocateAction) {
                DropdownMenuItem(
                    text = { Text("Locate in Full List") },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.MyLocation,
                            contentDescription = null,
                            tint = studio.sky,
                        )
                    },
                    onClick = {
                        dismiss()
                        onLocateClick()
                    },
                )
            }
            if (onFindLiveVersionClick != null) {
                DropdownMenuItem(
                    text = { Text("Find Album / Live Version") },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Album,
                            contentDescription = null,
                            tint = studio.violet,
                        )
                    },
                    onClick = {
                        dismiss()
                        onFindLiveVersionClick()
                    },
                    modifier = Modifier.testTag("row_menu_find_live_version_${entity.trackId}"),
                )
            }
        },
        secondaryRowContent = if (showSecondaryStats) {
            {
                if (showEffective) {
                    SecondaryStatPill("Elo ${formatElo(entity.elo)}")
                }
                if (showTierBadge) {
                    SecondaryStatPill("Tier ${entity.currentTier}")
                }
                SecondaryStatPill("RD ${entity.ratingDeviation.roundToInt()}")
                SecondaryStatPill(formatMatchCountLabel(entity.matchCount))
                val playsLabel = when {
                    showEffective && breakdown.isOverplayed ->
                        "${formatCappedPlaysLabel(breakdown.recentPlays, recent = true)} · shielded"
                    showEffective && breakdown.recentPlays > 0 ->
                        formatCappedPlaysLabel(breakdown.recentPlays, recent = true)
                    else ->
                        formatCappedPlaysLabel(entity.playCount)
                }
                SecondaryStatPill(playsLabel)
            }
        } else {
            null
        },
        modifier = modifier,
    )
}

data class TrackDetailSnapshot(
    val row: RankedTrackRow,
    val recentForm: com.example.domain.TrackRecentForm,
    val recentBoostWindowDays: Int,
    val earFatigueWindowDays: Int,
)

suspend fun loadTrackDetailSnapshot(
    container: com.example.AppContainer,
    track: com.example.data.db.TrackEloEntity,
): TrackDetailSnapshot = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    val tuning = container.settingsStore.current().phase3Config
    val allTracks = container.rankerDao.getAllTracksOnce()
    val foundIdx = allTracks.indexOfFirst { it.trackId == track.trackId }
    val freshTrack = if (foundIdx >= 0) allTracks[foundIdx] else track
    val globalRank = if (foundIdx >= 0) foundIdx + 1 else 1

    val nowMs = System.currentTimeMillis()
    val boostSinceMs = com.example.domain.EffectiveScoreEngine.windowStartMs(tuning.recentBoostWindowDays, nowMs)
    val boostRows = container.rankerDao.getRecentPlayTimestampsSinceOnce(boostSinceMs)
    var boostPlays = 0
    var weightedBoostPlays = 0.0
    for (playRow in boostRows) {
        if (playRow.trackId == freshTrack.trackId) {
            boostPlays++
            weightedBoostPlays += com.example.domain.EffectiveScoreEngine.computePlayTimeDecayWeight(
                playedAtMs = playRow.playedAt,
                windowDays = tuning.recentBoostWindowDays,
                decayRatio = tuning.timeDecayRatio,
                nowMs = nowMs,
            )
        }
    }

    val fatigueSinceMs = com.example.domain.EffectiveScoreEngine.windowStartMs(tuning.earFatigueWindowDays, nowMs)
    val fatiguePlays = container.rankerDao.getRecentPlayCountsSinceOnce(fatigueSinceMs)
        .firstOrNull { it.trackId == freshTrack.trackId }
        ?.recentPlays ?: 0

    val breakdown = com.example.domain.EffectiveScoreEngine.compute(
        track = freshTrack,
        recentPlays = boostPlays,
        tuning = tuning,
        fatiguePlays = fatiguePlays,
        weightedRecentPlays = weightedBoostPlays,
    )

    val logs = container.rankerDao.getRecentComparisonLogsForTrack(
        trackId = freshTrack.trackId,
        limit = com.example.domain.TrackFormCalculator.RECENT_FORM_WINDOW,
    )
    val recentForm = com.example.domain.TrackFormCalculator.fromLogs(
        track = freshTrack,
        logsForTrack = logs,
    )

    TrackDetailSnapshot(
        row = RankedTrackRow(
            globalRank = globalRank,
            entity = freshTrack,
            scoreBreakdown = breakdown,
        ),
        recentForm = recentForm,
        recentBoostWindowDays = tuning.recentBoostWindowDays,
        earFatigueWindowDays = tuning.earFatigueWindowDays,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TrackDetailBottomSheet(
    row: RankedTrackRow,
    showTierBadge: Boolean,
    showLocateAction: Boolean,
    showRankAction: Boolean = true,
    canRankSong: Boolean = true,
    showStatsInsights: Boolean = false,
    recentBoostWindowDays: Int = 180,
    earFatigueWindowDays: Int = 60,
    recentForm: com.example.domain.TrackRecentForm? = null,
    onEditGenresClick: (() -> Unit)? = null,
    onRankSongClick: () -> Unit = {},
    onLocateClick: () -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val entity = row.entity
    val breakdown = row.scoreBreakdown

    LeaderboardDetailSheetShell(
        title = entity.title,
        subtitle = entity.artist,
        rankSummaryLabel = if (showStatsInsights) {
            buildString {
                append("Rank #${row.globalRank}")
                if (showTierBadge) append(" · Tier ${entity.currentTier}")
                entity.releaseYear?.let { append(" · $it") }
            }
        } else if (showTierBadge) {
            "Rank #${row.globalRank} · Tier ${entity.currentTier}"
        } else {
            "Rank #${row.globalRank}"
        },
        artwork = {
            AlbumArtworkThumbnail(
                imageUrl = entity.albumArtUrl,
                contentDescription = "${entity.title} artwork",
                size = 56.dp,
            )
        },
        rankButtonLabel = "Rank This Song (Binary Search)",
        rankButtonEnabled = canRankSong,
        rankButtonTestTag = "detail_rank_song_button",
        onRankClick = onRankSongClick,
        showLocateAction = showLocateAction,
        onLocateClick = onLocateClick,
        onDismiss = onDismiss,
        showRankAction = showRankAction,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DetailMetricTile(
                label = "Pure Elo",
                value = formatElo(entity.elo),
                accentColor = studio.emerald,
                infoTooltip = if (showStatsInsights) MetricDefinitions.PURE_ELO else null,
                modifier = Modifier.weight(1f),
            )
            DetailMetricTile(
                label = "Hot Factor",
                value = formatElo(breakdown.effectiveScore),
                accentColor = studio.sky,
                infoTooltip = if (showStatsInsights) MetricDefinitions.HOT_FACTOR else null,
                modifier = Modifier.weight(1f),
            )
            DetailMetricTile(
                label = "RD",
                value = entity.ratingDeviation.roundToInt().toString(),
                accentColor = MaterialTheme.colorScheme.onSurface,
                infoTooltip = MetricDefinitions.RD,
                infoTitle = "Rating Deviation (RD)",
                modifier = Modifier.weight(1f),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DetailMetricTile(
                label = "Matches",
                value = "${entity.matchCount}",
                accentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            DetailMetricTile(
                label = "Total Plays",
                value = formatCappedPlayCount(entity.playCount),
                accentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            val cappedRecentPlays = formatCappedPlayCount(breakdown.recentPlays)
            DetailMetricTile(
                label = "Boost (${recentBoostWindowDays}d)",
                value = if (breakdown.momentumBoost > 0.5) {
                    "$cappedRecentPlays (+${breakdown.momentumBoost.roundToInt()})"
                } else {
                    cappedRecentPlays
                },
                accentColor = if (breakdown.momentumBoost > 0.5) studio.sky else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
        }

        if (showStatsInsights) {
            val genres = remember(entity.genresSerialized) { entity.parsedGenres() }
            val historyPoints = remember(entity.eloHistorySerialized, entity.elo) {
                TrackPeakTracker.parseHistory(entity.eloHistorySerialized)
            }
            val effectivePeakElo = entity.effectivePeakElo
            val isAtPeakNow = (effectivePeakElo - entity.elo) < 1.0
            val reliablePeakRank: Int? = when {
                isAtPeakNow -> entity.peakRank?.takeIf { it > 0 }?.let { minOf(it, row.globalRank) } ?: row.globalRank
                entity.peakRank != null && entity.peakRank in 1 until row.globalRank -> entity.peakRank
                else -> null
            }
            val peakDateLabel = remember(entity.peakEloAt) {
                val ts = entity.peakEloAt ?: return@remember null
                SimpleDateFormat("MMM d, yyyy", Locale.US).format(Date(ts))
            }

            // Career Peak & Elo Trajectory
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DetailMetricTile(
                    label = if (peakDateLabel != null) "Peak Elo ($peakDateLabel)" else "Peak Elo",
                    value = formatElo(effectivePeakElo),
                    accentColor = studio.amber,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "Peak Rank",
                    value = reliablePeakRank?.let { "#$it" } ?: "—",
                    accentColor = studio.violet,
                    infoTooltip = "Highest live Leaderboard position recorded since peak tracking began.",
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "Release",
                    value = entity.releaseYear?.toString() ?: "—",
                    accentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            }

            Surface(
                color = studio.surfaceElevated,
                shape = MaterialTheme.shapes.small,
                border = BorderStroke(1.dp, studio.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "CAREER ELO TRAJECTORY",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = studio.muted,
                        )
                        val dropFromPeak = (effectivePeakElo - entity.elo).roundToInt()
                        Text(
                            text = if (dropFromPeak <= 0) "At All-Time High" else "−$dropFromPeak from peak",
                            style = MonoTabularStyle.copy(
                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = if (dropFromPeak <= 0) studio.emerald else studio.amber,
                        )
                    }
                    EloSparklineChart(
                        points = historyPoints,
                        peakElo = effectivePeakElo,
                        currentElo = entity.elo,
                        height = 68.dp,
                    )
                }
            }

            // Genres & Manual Tag Editor Entry
            Surface(
                color = studio.surfaceElevated,
                shape = MaterialTheme.shapes.small,
                border = BorderStroke(1.dp, studio.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "GENRES",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = studio.muted,
                            )
                            if (entity.genresManualOverride) {
                                Surface(
                                    color = studio.emeraldContainer,
                                    shape = MaterialTheme.shapes.extraSmall,
                                ) {
                                    Text(
                                        text = "Manual",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = studio.emerald,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                    )
                                }
                            }
                        }
                        if (onEditGenresClick != null) {
                            TextButton(
                                onClick = onEditGenresClick,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("detail_edit_genres_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Edit,
                                    contentDescription = null,
                                    tint = studio.emerald,
                                    modifier = Modifier.size(15.dp),
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "Edit",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = studio.emerald,
                                )
                            }
                        }
                    }
                    if (genres.isEmpty()) {
                        Text(
                            text = if (onEditGenresClick != null) {
                                "No genres tagged yet — tap Edit or enrich in the Stats tab."
                            } else {
                                "No genres tagged yet — enrich or edit in the Stats tab."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            genres.forEach { genre ->
                                Surface(
                                    color = studio.violetContainer.copy(alpha = 0.7f),
                                    shape = MaterialTheme.shapes.extraSmall,
                                    border = BorderStroke(1.dp, studio.violet.copy(alpha = 0.35f)),
                                ) {
                                    Text(
                                        text = genre,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                        color = studio.violet,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Songwriters & Producers (fetched via MusicBrainz)
            val songwriters = remember(entity.songwritersSerialized) { entity.parsedSongwriters() }
            val producers = remember(entity.producersSerialized) { entity.parsedProducers() }
            if (songwriters.isNotEmpty() || producers.isNotEmpty()) {
                Surface(
                    color = studio.surfaceElevated,
                    shape = MaterialTheme.shapes.small,
                    border = BorderStroke(1.dp, studio.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (songwriters.isNotEmpty()) {
                            Text(
                                text = "SONGWRITERS",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = studio.muted,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                songwriters.forEach { writer ->
                                    Surface(
                                        color = studio.amberContainer.copy(alpha = 0.7f),
                                        shape = MaterialTheme.shapes.extraSmall,
                                        border = BorderStroke(1.dp, studio.amber.copy(alpha = 0.35f)),
                                    ) {
                                        Text(
                                            text = writer,
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                            color = studio.amber,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                        )
                                    }
                                }
                            }
                        }
                        if (producers.isNotEmpty()) {
                            Text(
                                text = "PRODUCERS",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = studio.muted,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                producers.forEach { producer ->
                                    Surface(
                                        color = studio.skyContainer.copy(alpha = 0.7f),
                                        shape = MaterialTheme.shapes.extraSmall,
                                        border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.35f)),
                                    ) {
                                        Text(
                                            text = producer,
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                            color = studio.sky,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (breakdown.fatiguePlays > 0 || breakdown.isOverplayed) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val fatigueLabel = formatCappedPlaysLabel(breakdown.fatiguePlays)
                DetailMetricTile(
                    label = "Ear Fatigue (${earFatigueWindowDays}d)",
                    value = if (breakdown.isOverplayed) {
                        "$fatigueLabel · shield on"
                    } else {
                        "$fatigueLabel · fresh"
                    },
                    accentColor = if (breakdown.isOverplayed) studio.amber else MaterialTheme.colorScheme.onSurface,
                    infoTooltip = if (showStatsInsights) MetricDefinitions.EAR_FATIGUE else null,
                    infoTitle = if (showStatsInsights) "Ear Fatigue Shield" else null,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (recentForm != null) {
            RecentFormDetailRow(
                recentForm = recentForm,
                showInfoTooltip = showStatsInsights,
            )
        }
    }
}

data class LeaderboardSortOption<T>(
    val value: T,
    val label: String,
    val testTag: String,
)

@Composable
fun <T> LeaderboardSortModeRow(
    options: List<LeaderboardSortOption<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (option in options) {
            FilterChip(
                selected = selected == option.value,
                onClick = { onSelect(option.value) },
                label = {
                    Text(
                        text = option.label,
                        style = MaterialTheme.typography.labelMedium,
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = studio.skyContainer,
                    selectedLabelColor = studio.sky,
                ),
                modifier = Modifier.testTag(option.testTag),
            )
        }
    }
}

