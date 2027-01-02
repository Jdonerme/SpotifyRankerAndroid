package com.example

import com.example.ui.rankings.LeaderboardDragController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LeaderboardDragControllerTest {

    @Test
    fun computeOverlayTopY_tracksFingerExactAndClampsToViewport() {
        // Middle of viewport: exact 1:1 tracking with grab offset
        assertEquals(
            260f,
            LeaderboardDragController.computeOverlayTopY(
                pointerViewportY = 300f,
                grabOffsetY = 40f,
                viewportHeightPx = 800f,
                cardHeightPx = 80f,
            ),
            0.001f,
        )

        // Pulled above top edge: clamps cleanly at 0
        assertEquals(
            0f,
            LeaderboardDragController.computeOverlayTopY(
                pointerViewportY = -50f,
                grabOffsetY = 40f,
                viewportHeightPx = 800f,
                cardHeightPx = 80f,
            ),
            0.001f,
        )

        // Pulled below bottom edge: clamps cleanly at viewportHeight - cardHeight
        assertEquals(
            720f,
            LeaderboardDragController.computeOverlayTopY(
                pointerViewportY = 900f,
                grabOffsetY = 40f,
                viewportHeightPx = 800f,
                cardHeightPx = 80f,
            ),
            0.001f,
        )
    }

    @Test
    fun computeAutoScrollSpeedPx_acceleratesWhenPullingPastEdgesAndStopsInMiddle() {
        assertEquals(
            0f,
            LeaderboardDragController.computeAutoScrollSpeedPx(
                pointerViewportY = 400f,
                viewportHeightPx = 800f,
                edgeZonePx = 100f,
                cardCenterY = 400f,
                cardHeightPx = 80f,
            ),
            0.001f,
        )

        val mildUp = LeaderboardDragController.computeAutoScrollSpeedPx(
            pointerViewportY = 70f,
            viewportHeightPx = 800f,
            edgeZonePx = 100f,
            cardCenterY = 70f,
            cardHeightPx = 80f,
        )
        val strongUp = LeaderboardDragController.computeAutoScrollSpeedPx(
            pointerViewportY = -40f,
            viewportHeightPx = 800f,
            edgeZonePx = 100f,
            cardCenterY = 40f,
            cardHeightPx = 80f,
        )
        assertTrue("Expected gentle negative upward speed at outer edge, got $mildUp", mildUp < 0f && mildUp > -8f)
        assertTrue("Expected strong full-list cruise speed past edge, got $strongUp", strongUp < -60f)
        assertTrue("Expected stronger upward speed past edge", strongUp < mildUp)

        val down = LeaderboardDragController.computeAutoScrollSpeedPx(
            pointerViewportY = 760f,
            viewportHeightPx = 800f,
            edgeZonePx = 100f,
            cardCenterY = 760f,
            cardHeightPx = 80f,
        )
        assertTrue("Expected positive downward speed, got $down", down > 0f)
    }

    @Test
    fun computeProgressiveRampMultiplier_startsSlowOverFirstTwoCardsThenReachesFullSpeed() {
        val cardHeight = 180f
        val atStart = LeaderboardDragController.computeProgressiveRampMultiplier(0f, cardHeight)
        val halfCard = LeaderboardDragController.computeProgressiveRampMultiplier(cardHeight * 0.5f, cardHeight)
        val oneCard = LeaderboardDragController.computeProgressiveRampMultiplier(cardHeight * 1.0f, cardHeight)
        val twoCards = LeaderboardDragController.computeProgressiveRampMultiplier(cardHeight * 2.0f, cardHeight)
        val fiveCards = LeaderboardDragController.computeProgressiveRampMultiplier(cardHeight * 5.0f, cardHeight)

        assertEquals(LeaderboardDragController.RAMP_START_MULTIPLIER, atStart, 0.001f)
        assertTrue("Expected smooth progressive increase over first 2 cards", atStart < halfCard && halfCard < oneCard && oneCard < twoCards)
        assertEquals(1.0f, twoCards, 0.001f)
        assertEquals(1.0f, fiveCards, 0.001f)
    }

    @Test
    fun smoothAutoScrollVelocity_easesInSmoothlyBrakesFastAndStopsInstantlyAtZero() {
        // Accelerates smoothly rather than snapping immediately to target
        val step1 = LeaderboardDragController.smoothAutoScrollVelocity(0f, 40f, dtFactor = 1f)
        val step2 = LeaderboardDragController.smoothAutoScrollVelocity(step1, 40f, dtFactor = 1f)
        assertTrue("Expected smooth ease-in from 0, got $step1", step1 in 5f..15f)
        assertTrue("Expected continued acceleration on frame 2", step2 > step1 && step2 < 40f)

        // Frame-rate consistency: two 120Hz half-frames match one 60Hz full frame
        val half1 = LeaderboardDragController.smoothAutoScrollVelocity(0f, 40f, dtFactor = 0.5f)
        val half2 = LeaderboardDragController.smoothAutoScrollVelocity(half1, 40f, dtFactor = 0.5f)
        assertEquals(step1, half2, 0.01f)

        // Braking down to a slower target responds much faster than accelerating
        val braked = LeaderboardDragController.smoothAutoScrollVelocity(40f, 4f, dtFactor = 1f)
        assertTrue("Expected rapid deceleration when feathering back from edge, got $braked", braked < 22f)

        // Returning to neutral zone (target = 0) stops on a dime with zero coasting overshoot
        assertEquals(0f, LeaderboardDragController.smoothAutoScrollVelocity(40f, 0f, dtFactor = 1f), 0.001f)
    }

    @Test
    fun directionReversal_startsSlowerAndRampsOverLongerPrecisionWindow() {
        assertTrue(LeaderboardDragController.isDirectionReversal(lastNonZeroDirection = -1, targetDirection = 1))
        assertTrue(LeaderboardDragController.isDirectionReversal(lastNonZeroDirection = 1, targetDirection = -1))
        assertTrue(!LeaderboardDragController.isDirectionReversal(lastNonZeroDirection = -1, targetDirection = -1))
        assertTrue(!LeaderboardDragController.isDirectionReversal(lastNonZeroDirection = 0, targetDirection = 1))

        val cardHeight = 180f
        val normalAtStart = LeaderboardDragController.computeProgressiveRampMultiplier(0f, cardHeight, isReversal = false)
        val reversalAtStart = LeaderboardDragController.computeProgressiveRampMultiplier(0f, cardHeight, isReversal = true)
        val reversalAtTwoCards = LeaderboardDragController.computeProgressiveRampMultiplier(cardHeight * 2f, cardHeight, isReversal = true)
        val reversalAtSevenCards = LeaderboardDragController.computeProgressiveRampMultiplier(cardHeight * 7f, cardHeight, isReversal = true)

        assertTrue(
            "Expected reversal start multiplier ($reversalAtStart) to be much lower than normal ($normalAtStart)",
            reversalAtStart < normalAtStart * 0.25f,
        )
        assertTrue(
            "Expected reversal at 2 cards ($reversalAtTwoCards) to stay gently damped (< 20% speed) for overshoot correction",
            reversalAtTwoCards < 0.20f && reversalAtTwoCards > reversalAtStart,
        )
        assertEquals(1.0f, reversalAtSevenCards, 0.001f)

        val normalStep1 = LeaderboardDragController.smoothAutoScrollVelocity(0f, 40f, dtFactor = 1f, isReversal = false)
        val reversalStep1 = LeaderboardDragController.smoothAutoScrollVelocity(0f, 40f, dtFactor = 1f, isReversal = true)
        assertTrue(
            "Expected much gentler initial acceleration on direction reversal ($reversalStep1 < $normalStep1)",
            reversalStep1 > 0f && reversalStep1 < normalStep1 * 0.35f,
        )
    }

    @Test
    fun computeSwapTargetIndex_handlesOffscreenRecycledPlaceholderDuringAutoScroll() {
        // Dragged item started at index 24 (now recycled off-screen below).
        // Viewport currently shows rows 5..9 while scrolling upward.
        val visible = listOf(
            LeaderboardDragController.VisibleSwapTarget(rowIndex = 5, centerY = 100f, sizePx = 80f, isDraggedPlaceholder = false),
            LeaderboardDragController.VisibleSwapTarget(rowIndex = 6, centerY = 200f, sizePx = 80f, isDraggedPlaceholder = false),
            LeaderboardDragController.VisibleSwapTarget(rowIndex = 7, centerY = 300f, sizePx = 80f, isDraggedPlaceholder = false),
            LeaderboardDragController.VisibleSwapTarget(rowIndex = 8, centerY = 400f, sizePx = 80f, isDraggedPlaceholder = false),
            LeaderboardDragController.VisibleSwapTarget(rowIndex = 9, centerY = 500f, sizePx = 80f, isDraggedPlaceholder = false),
        )

        // Finger hovering near row 6 places gap directly at row 6 even though index 24 is off-screen
        assertEquals(
            6,
            LeaderboardDragController.computeSwapTargetIndex(
                currentIndex = 24,
                listSize = 30,
                draggedCenterY = 195f,
                visibleTargets = visible,
                autoScrollSpeedPx = -20f,
                canScrollBackward = true,
                canScrollForward = true,
            ),
        )

        // Finger above top visible item snaps to first visible row while scrolling up
        assertEquals(
            5,
            LeaderboardDragController.computeSwapTargetIndex(
                currentIndex = 24,
                listSize = 30,
                draggedCenterY = 40f,
                visibleTargets = visible,
                autoScrollSpeedPx = -30f,
                canScrollBackward = true,
                canScrollForward = true,
            ),
        )

        // Once scrolled all the way to the top limit, snaps cleanly to index 0
        assertEquals(
            0,
            LeaderboardDragController.computeSwapTargetIndex(
                currentIndex = 5,
                listSize = 30,
                draggedCenterY = 40f,
                visibleTargets = visible,
                autoScrollSpeedPx = 0f,
                canScrollBackward = false,
                canScrollForward = true,
            ),
        )
    }

    @Test
    fun computeSwapTargetIndex_respectsHysteresisAndFastMultiRowJump() {
        val visible = listOf(
            LeaderboardDragController.VisibleSwapTarget(rowIndex = 2, centerY = 100f, sizePx = 80f, isDraggedPlaceholder = false),
            LeaderboardDragController.VisibleSwapTarget(rowIndex = 3, centerY = 200f, sizePx = 80f, isDraggedPlaceholder = false),
            LeaderboardDragController.VisibleSwapTarget(rowIndex = 4, centerY = 300f, sizePx = 80f, isDraggedPlaceholder = false),
            LeaderboardDragController.VisibleSwapTarget(rowIndex = 5, centerY = 400f, sizePx = 80f, isDraggedPlaceholder = true),
        )

        // Barely touching row 4's center (within 5% hysteresis = 4px) should NOT jitter-swap
        assertEquals(
            5,
            LeaderboardDragController.computeSwapTargetIndex(
                currentIndex = 5,
                listSize = 10,
                draggedCenterY = 298f,
                visibleTargets = visible,
                autoScrollSpeedPx = 0f,
                canScrollBackward = true,
                canScrollForward = true,
            ),
        )

        // Fast drag directly above row 3's center (110f is between row 2 at 100f and row 3 at 200f) jumps to index 3
        assertEquals(
            3,
            LeaderboardDragController.computeSwapTargetIndex(
                currentIndex = 5,
                listSize = 10,
                draggedCenterY = 110f,
                visibleTargets = visible,
                autoScrollSpeedPx = 0f,
                canScrollBackward = true,
                canScrollForward = true,
            ),
        )

        // Fast drag directly past row 2's center (90f < 100f - 4f) jumps straight to index 2 in one step
        assertEquals(
            2,
            LeaderboardDragController.computeSwapTargetIndex(
                currentIndex = 5,
                listSize = 10,
                draggedCenterY = 90f,
                visibleTargets = visible,
                autoScrollSpeedPx = 0f,
                canScrollBackward = true,
                canScrollForward = true,
            ),
        )
    }

    @Test
    fun computeAutoScrollSpeedPx_leaderboardMaxBoostScalesFasterWhileStayingGentleAtEdge() {
        val defaultMaxDown = LeaderboardDragController.computeAutoScrollSpeedPx(
            pointerViewportY = 850f,
            viewportHeightPx = 800f,
            edgeZonePx = 100f,
            cardCenterY = 760f,
            cardHeightPx = 80f,
        )
        val leaderboardMaxDown = LeaderboardDragController.computeAutoScrollSpeedPx(
            pointerViewportY = 850f,
            viewportHeightPx = 800f,
            edgeZonePx = 100f,
            cardCenterY = 760f,
            cardHeightPx = 80f,
            maxScrollBoostPx = LeaderboardDragController.LEADERBOARD_MAX_SCROLL_BOOST_PX,
        )
        assertTrue(
            "Expected leaderboard max drag speed ($leaderboardMaxDown) to be >2.5x default ($defaultMaxDown)",
            leaderboardMaxDown > defaultMaxDown * 2.5f,
        )

        val leaderboardMildEdge = LeaderboardDragController.computeAutoScrollSpeedPx(
            pointerViewportY = 78f,
            viewportHeightPx = 800f,
            edgeZonePx = 100f,
            cardCenterY = 120f,
            cardHeightPx = 80f,
            maxScrollBoostPx = LeaderboardDragController.LEADERBOARD_MAX_SCROLL_BOOST_PX,
        )
        assertTrue(
            "Expected outer edge speed to remain gentle for precision nudges, got $leaderboardMildEdge",
            leaderboardMildEdge < 0f && leaderboardMildEdge > -5f,
        )
    }

    @Test
    fun computeAutoScrollSpeedPx_sessionCurveIsSlowerAcrossBoardAndCappedAtTopEnd() {
        val defaultMid = LeaderboardDragController.computeAutoScrollSpeedPx(
            pointerViewportY = 750f,
            viewportHeightPx = 800f,
            edgeZonePx = 100f,
            cardCenterY = 730f,
            cardHeightPx = 80f,
        )
        val sessionMid = LeaderboardDragController.computeAutoScrollSpeedPx(
            pointerViewportY = 750f,
            viewportHeightPx = 800f,
            edgeZonePx = 100f,
            cardCenterY = 730f,
            cardHeightPx = 80f,
            maxScrollBoostPx = LeaderboardDragController.SESSION_MAX_SCROLL_BOOST_PX,
            minScrollSpeedPx = LeaderboardDragController.SESSION_MIN_SCROLL_SPEED_PX,
            maxEdgePenetration = LeaderboardDragController.SESSION_MAX_EDGE_PENETRATION,
        )
        assertTrue(
            "Expected session mid-edge speed ($sessionMid) to remain slower than default ($defaultMid)",
            sessionMid > 0f && sessionMid < defaultMid * 0.85f,
        )

        val defaultTopEnd = LeaderboardDragController.computeAutoScrollSpeedPx(
            pointerViewportY = 860f,
            viewportHeightPx = 800f,
            edgeZonePx = 100f,
            cardCenterY = 760f,
            cardHeightPx = 80f,
        )
        val sessionTopEnd = LeaderboardDragController.computeAutoScrollSpeedPx(
            pointerViewportY = 860f,
            viewportHeightPx = 800f,
            edgeZonePx = 100f,
            cardCenterY = 760f,
            cardHeightPx = 80f,
            maxScrollBoostPx = LeaderboardDragController.SESSION_MAX_SCROLL_BOOST_PX,
            minScrollSpeedPx = LeaderboardDragController.SESSION_MIN_SCROLL_SPEED_PX,
            maxEdgePenetration = LeaderboardDragController.SESSION_MAX_EDGE_PENETRATION,
        )
        assertTrue(
            "Expected session top-end speed ($sessionTopEnd) to sit cleanly between old slow cap and default ($defaultTopEnd)",
            sessionTopEnd in 50f..70f && sessionTopEnd < defaultTopEnd * 0.65f,
        )
    }

    @Test
    fun computeDraggableVerticalBounds_boundsOverlayToSongBoxAndPreventsHeaderOverscroll() {
        // Case 1: Non-draggable header controls sit above Song #1 (first song starts at Y=340)
        val withHeadersVisible = LeaderboardDragController.computeDraggableVerticalBounds(
            viewportHeightPx = 900f,
            cardHeightPx = 100f,
            beforeContentPaddingPx = 24f,
            afterContentPaddingPx = 24f,
            firstItemTopY = 340f,
            lastItemBottomY = null,
            canScrollBackward = true, // LazyColumn still has header items above Song #1
            canScrollForward = true,
        )
        assertEquals(340f, withHeadersVisible.minTopY, 0.01f)
        assertTrue("Upward auto-scroll must stop when Song #1 is already below top padding", !withHeadersVisible.canAutoScrollUp)
        assertEquals(0f, withHeadersVisible.maxRemainingUpScrollPx ?: -1f, 0.01f)
        assertTrue("Downward auto-scroll remains enabled while more songs exist below", withHeadersVisible.canAutoScrollDown)

        // Overlay clamped to song box cannot float upward over headers
        assertEquals(
            340f,
            LeaderboardDragController.computeOverlayTopY(
                pointerViewportY = 100f,
                grabOffsetY = 40f,
                viewportHeightPx = 900f,
                cardHeightPx = 100f,
                minTopY = withHeadersVisible.minTopY,
                maxTopY = withHeadersVisible.maxTopY,
            ),
            0.01f,
        )

        // Case 2: Song #1 is partially clipped above viewport top (-30px); auto-scroll allows exact remaining distance to stop at padding (24px)
        val firstPartiallyClipped = LeaderboardDragController.computeDraggableVerticalBounds(
            viewportHeightPx = 900f,
            cardHeightPx = 100f,
            beforeContentPaddingPx = 24f,
            afterContentPaddingPx = 24f,
            firstItemTopY = -30f,
            lastItemBottomY = null,
            canScrollBackward = true,
            canScrollForward = true,
        )
        assertTrue("Overlay minTopY must stay inside viewport when Song #1 is clipped above", firstPartiallyClipped.minTopY > 0f)
        assertTrue("Upward auto-scroll should finish bringing Song #1 fully into view", firstPartiallyClipped.canAutoScrollUp)
        assertEquals(54f, firstPartiallyClipped.maxRemainingUpScrollPx ?: -1f, 0.01f)

        // Case 3: Short list where both first and last songs fit on screen
        val shortList = LeaderboardDragController.computeDraggableVerticalBounds(
            viewportHeightPx = 900f,
            cardHeightPx = 100f,
            beforeContentPaddingPx = 24f,
            afterContentPaddingPx = 24f,
            firstItemTopY = 200f,
            lastItemBottomY = 520f,
            canScrollBackward = false,
            canScrollForward = false,
        )
        assertEquals(200f, shortList.minTopY, 0.01f)
        assertEquals(420f, shortList.maxTopY, 0.01f)
        assertTrue(!shortList.canAutoScrollUp)
        assertTrue(!shortList.canAutoScrollDown)
    }
}
