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
import androidx.compose.material.icons.outlined.CompareArrows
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
import com.example.domain.formatCappedPlayCount
import com.example.domain.formatCappedPlaysLabel
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.StudioCard
import com.example.ui.components.formatElo
import com.example.ui.components.formatSignedDelta
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt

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
        overlayTopY = computeOverlayTopY(
            pointerViewportY = touchY,
            grabOffsetY = grabOffsetY,
            viewportHeightPx = currentViewportHeightPx(),
            cardHeightPx = draggedItemSizePx,
        )
        autoScrollSpeedPx = 0f
        draggingKey = itemKey
    }

    fun onPointerMove(touchY: Float, edgeZonePx: Float) {
        if (draggingKey == null) return
        pointerViewportY = touchY
        overlayTopY = computeOverlayTopY(
            pointerViewportY = touchY,
            grabOffsetY = grabOffsetY,
            viewportHeightPx = currentViewportHeightPx(),
            cardHeightPx = draggedItemSizePx,
        )
        updateAutoScrollVelocity(edgeZonePx)
        checkSwaps()
    }

    suspend fun performAutoScrollStep(edgeZonePx: Float, dtFactor: Float = 1f): Boolean {
        if (draggingKey == null) return false
        updateAutoScrollVelocity(edgeZonePx)
        val speed = autoScrollSpeedPx * dtFactor.coerceIn(0.25f, 3f)
        if (speed == 0f) {
            checkSwaps()
            return false
        }

        val consumed = lazyListState.scrollBy(speed)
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

    private fun updateAutoScrollVelocity(edgeZonePx: Float) {
        if (pointerViewportY.isNaN()) {
            autoScrollSpeedPx = 0f
            return
        }
        val viewportHeight = currentViewportHeightPx()
        if (viewportHeight <= 0f) {
            autoScrollSpeedPx = 0f
            return
        }
        autoScrollSpeedPx = computeAutoScrollSpeedPx(
            pointerViewportY = pointerViewportY,
            viewportHeightPx = viewportHeight,
            edgeZonePx = edgeZonePx,
            cardCenterY = overlayTopY + draggedItemSizePx / 2f,
            cardHeightPx = draggedItemSizePx,
        )
    }

    private fun checkSwaps() {
        val activeKey = draggingKey ?: return
        val rows = workingRows ?: return
        val idx = currentIndex
        if (idx !in rows.indices) return

        val layoutInfo = lazyListState.layoutInfo
        val vStart = layoutInfo.viewportStartOffset.toFloat()
        val draggedCenterY = overlayTopY + draggedItemSizePx / 2f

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
            canScrollBackward = lazyListState.canScrollBackward,
            canScrollForward = lazyListState.canScrollForward,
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

    companion object {
        internal const val MIN_SCROLL_SPEED_PX = 8f
        internal const val MAX_SCROLL_BOOST_PX = 46f

        internal fun computeOverlayTopY(
            pointerViewportY: Float,
            grabOffsetY: Float,
            viewportHeightPx: Float,
            cardHeightPx: Float,
        ): Float {
            val rawTop = pointerViewportY - grabOffsetY
            if (viewportHeightPx <= 0f) return rawTop
            val maxTop = (viewportHeightPx - cardHeightPx).coerceAtLeast(0f)
            return rawTop.coerceIn(0f, maxTop)
        }

        internal fun computeAutoScrollSpeedPx(
            pointerViewportY: Float,
            viewportHeightPx: Float,
            edgeZonePx: Float,
            cardCenterY: Float,
            cardHeightPx: Float,
        ): Float {
            val safeEdge = edgeZonePx.coerceAtLeast(1f)
            val halfExtent = (cardHeightPx * 0.25f).coerceAtLeast(0f)
            // Use whichever is closer to the edge: raw finger position or dragged card edge.
            // Allowing raw pointerViewportY to go beyond [0, viewportHeight] accelerates smoothly
            // when pulling past the top/bottom bar!
            val topSignal = minOf(pointerViewportY, cardCenterY - halfExtent)
            val bottomSignal = maxOf(pointerViewportY, cardCenterY + halfExtent)

            return when {
                topSignal < safeEdge -> {
                    val penetration = (safeEdge - topSignal) / safeEdge
                    val norm = penetration.coerceIn(0f, 1.5f)
                    -(MIN_SCROLL_SPEED_PX + (norm * norm) * MAX_SCROLL_BOOST_PX)
                }
                bottomSignal > viewportHeightPx - safeEdge -> {
                    val penetration = (bottomSignal - (viewportHeightPx - safeEdge)) / safeEdge
                    val norm = penetration.coerceIn(0f, 1.5f)
                    MIN_SCROLL_SPEED_PX + (norm * norm) * MAX_SCROLL_BOOST_PX
                }
                else -> 0f
            }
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
): LeaderboardDragController<T> {
    val latestKeyOf by rememberUpdatedState(keyOf)
    val latestOnCommit by rememberUpdatedState(onCommit)
    return remember(lazyListState) {
        LeaderboardDragController(
            lazyListState = lazyListState,
            keyOf = { latestKeyOf(it) },
            onCommit = { snap, from, to -> latestOnCommit(snap, from, to) },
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
    isHiddenPlaceholder: Boolean = false,
    modifier: Modifier = Modifier,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val studio = LocalStudioColors.current
    val entity = row.entity
    val breakdown = row.scoreBreakdown
    val dynamicDeltaRounded = breakdown.netDynamicDelta.roundToInt()
    val showEffective = sortMode == RankingsSortMode.EFFECTIVE_SCORE

    val borderColor by animateColorAsState(
        targetValue = when {
            isDragging -> studio.emerald
            isHighlighted -> studio.emerald.copy(alpha = 0.85f)
            isEditMode -> studio.borderStrong
            else -> studio.border
        },
        label = "drag_row_border",
    )
    val containerColor by animateColorAsState(
        targetValue = when {
            isDragging -> studio.surfaceElevated
            isHighlighted -> studio.emeraldContainer.copy(alpha = 0.55f).compositeOver(MaterialTheme.colorScheme.surface)
            else -> MaterialTheme.colorScheme.surface
        },
        label = "drag_row_bg",
    )

    StudioCard(
        containerColor = containerColor,
        borderColor = borderColor,
        contentPadding = 0.dp,
        modifier = modifier
            .then(
                if (isHiddenPlaceholder) {
                    Modifier.graphicsLayer { alpha = 0f }
                } else {
                    Modifier
                },
            )
            .then(
                if (!isEditMode && !isDragging && !isHiddenPlaceholder) {
                    Modifier.clickable(onClick = onRowClick)
                } else {
                    Modifier
                },
            )
            .testTag("ranking_track_row_${entity.trackId}"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = if (isEditMode) 2.dp else 10.dp,
                    end = if (!isEditMode) 2.dp else 10.dp,
                    top = 10.dp,
                    bottom = 10.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isEditMode) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("drag_handle_${entity.trackId}"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DragIndicator,
                            contentDescription = "Drag to reorder ${entity.title}",
                            tint = if (isDragging) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                Text(
                    text = "#${row.globalRank}",
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelMedium.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = if (row.globalRank <= 10 || isDragging) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = if (isEditMode) TextAlign.Start else TextAlign.End,
                    maxLines = 1,
                    modifier = Modifier.widthIn(min = 32.dp),
                )

                Spacer(modifier = Modifier.width(6.dp))

                AlbumArtworkThumbnail(
                    imageUrl = entity.albumArtUrl,
                    contentDescription = "${entity.title} artwork",
                    size = 40.dp,
                )

                Spacer(modifier = Modifier.width(8.dp))

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = entity.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = entity.artist,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val showCompactTier = showTierBadge && !showSecondaryStats
                    val showCompactBaseElo = showEffective && !showSecondaryStats
                    if (showCompactTier || showCompactBaseElo) {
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
                }

                if (showLocateAction) {
                    IconButton(
                        onClick = onLocateClick,
                        modifier = Modifier.testTag("locate_track_${entity.trackId}"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.MyLocation,
                            contentDescription = "Locate ${entity.title} in full leaderboard",
                            tint = studio.sky,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.width(6.dp))
                }

                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = formatElo(if (showEffective) breakdown.effectiveScore else entity.elo),
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.titleMedium.fontSize,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = when {
                            isDragging -> studio.emerald
                            showEffective -> studio.sky
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                        maxLines = 1,
                    )
                    if (recentDragDelta != null) {
                        val dragDeltaRounded = recentDragDelta.roundToInt()
                        val deltaColor = if (dragDeltaRounded >= 0) studio.emerald else studio.amber
                        Surface(
                            color = if (dragDeltaRounded >= 0) studio.emeraldContainer else studio.amberContainer,
                            shape = MaterialTheme.shapes.extraSmall,
                        ) {
                            Text(
                                text = formatSignedDelta(recentDragDelta),
                                style = MonoTabularStyle.copy(
                                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = deltaColor,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    } else if (showEffective && dynamicDeltaRounded > 0) {
                        Surface(
                            color = studio.emeraldContainer,
                            shape = MaterialTheme.shapes.extraSmall,
                        ) {
                            Text(
                                text = formatSignedDelta(breakdown.netDynamicDelta),
                                style = MonoTabularStyle.copy(
                                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = studio.emerald,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                }

                if (!isEditMode) {
                    Box {
                        IconButton(
                            onClick = { menuExpanded = true },
                            modifier = Modifier.testTag("track_row_menu_${entity.trackId}"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.MoreVert,
                                contentDescription = "More actions for ${entity.title}",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                            containerColor = studio.surfaceElevated,
                        ) {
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
                                    menuExpanded = false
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
                                    menuExpanded = false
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
                                        menuExpanded = false
                                        onLocateClick()
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // Optional secondary metadata row — cleanly wrapped across full card width so RD/matches/plays never clip!
            if (showSecondaryStats) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = if (isEditMode) 48.dp else 0.dp,
                            end = if (!isEditMode) 8.dp else 0.dp,
                        ),
                ) {
                    if (showEffective) {
                        SecondaryStatPill("Elo ${formatElo(entity.elo)}")
                    }
                    if (showTierBadge) {
                        SecondaryStatPill("Tier ${entity.currentTier}")
                    }
                    SecondaryStatPill("RD ${entity.ratingDeviation.roundToInt()}")
                    SecondaryStatPill("${entity.matchCount} ${if (entity.matchCount == 1) "match" else "matches"}")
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
            }
        }
    }
}

@Composable
fun SecondaryStatPill(
    text: String,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    Surface(
        color = studio.surfaceElevated,
        shape = MaterialTheme.shapes.extraSmall,
        border = BorderStroke(1.dp, studio.border),
        modifier = modifier,
    ) {
        Text(
            text = text,
            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrackDetailBottomSheet(
    row: RankedTrackRow,
    showTierBadge: Boolean,
    showLocateAction: Boolean,
    canRankSong: Boolean = true,
    recentBoostWindowDays: Int = 180,
    earFatigueWindowDays: Int = 60,
    recentForm: com.example.domain.TrackRecentForm? = null,
    onRankSongClick: () -> Unit = {},
    onLocateClick: () -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val entity = row.entity
    val breakdown = row.scoreBreakdown

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                AlbumArtworkThumbnail(
                    imageUrl = entity.albumArtUrl,
                    contentDescription = "${entity.title} artwork",
                    size = 56.dp,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entity.title,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = entity.artist,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (showTierBadge) {
                        Spacer(modifier = Modifier.height(4.dp))
                        SecondaryStatPill("Rank #${row.globalRank} · Tier ${entity.currentTier}")
                    } else {
                        Spacer(modifier = Modifier.height(4.dp))
                        SecondaryStatPill("Rank #${row.globalRank}")
                    }
                }
            }

            HorizontalDivider(color = studio.border)

            // Primary stat grid
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DetailMetricTile(
                    label = "Pure Elo",
                    value = formatElo(entity.elo),
                    accentColor = studio.emerald,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "Effective",
                    value = formatElo(breakdown.effectiveScore),
                    accentColor = studio.sky,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "RD",
                    value = entity.ratingDeviation.roundToInt().toString(),
                    accentColor = MaterialTheme.colorScheme.onSurface,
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
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            if (recentForm != null) {
                val formAccent = when (recentForm.status) {
                    com.example.domain.FormStatus.RISING -> studio.emerald
                    com.example.domain.FormStatus.COOLING -> studio.amber
                    com.example.domain.FormStatus.STEADY -> studio.sky
                    com.example.domain.FormStatus.BUILDING -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                val driftRounded = recentForm.driftAdded.roundToInt()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DetailMetricTile(
                        label = "Recent Form (Last 10)",
                        value = recentForm.recordSummary,
                        accentColor = formAccent,
                        modifier = Modifier.weight(1f),
                    )
                    DetailMetricTile(
                        label = "Form Status",
                        value = if (driftRounded >= 1) {
                            "${recentForm.status.label} · RD ${recentForm.effectiveRd.roundToInt()} (+$driftRounded)"
                        } else {
                            recentForm.status.label
                        },
                        accentColor = formAccent,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("detail_recent_form_status"),
                    )
                }
            }

            // Plain-English RD Legend / Tooltip box
            Surface(
                shape = MaterialTheme.shapes.small,
                color = studio.surfaceElevated,
                border = BorderStroke(1.dp, studio.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = "About RD",
                        tint = studio.sky,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "What is RD? Rating Deviation measures rating uncertainty from 200 (newly seeded Tiers 2–4) or 120 (pre-calibrated Tier 1) down to 45 (high confidence). As you compare this song more, RD shrinks and its Elo stabilizes — and if a song sits idle for weeks or months, RD gently drifts back up so evolving tastes stay responsive.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Button(
                onClick = {
                    onDismiss()
                    onRankSongClick()
                },
                enabled = canRankSong,
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.emerald,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("detail_rank_song_button"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.CompareArrows,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Rank This Song (Binary Search)")
            }

            if (showLocateAction) {
                OutlinedButton(
                    onClick = {
                        onDismiss()
                        onLocateClick()
                    },
                    border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.6f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.sky),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.MyLocation,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Locate in Full Leaderboard")
                }
            }
        }
    }
}

@Composable
fun DetailMetricTile(
    label: String,
    value: String,
    accentColor: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    Surface(
        shape = MaterialTheme.shapes.small,
        color = studio.surfaceElevated,
        border = BorderStroke(1.dp, studio.border),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            Text(
                text = value,
                style = MonoTabularStyle.copy(
                    fontSize = MaterialTheme.typography.titleSmall.fontSize,
                    fontWeight = FontWeight.Bold,
                ),
                color = accentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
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

