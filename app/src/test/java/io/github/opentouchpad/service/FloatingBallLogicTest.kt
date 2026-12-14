package io.github.opentouchpad.service

import io.github.opentouchpad.BallRadialInteractionMode
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.darkenColor
import io.github.opentouchpad.lightenColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingBallLogicTest {

    @Test
    fun resolveBallSwipeHintPlanHandlesShortLongOnlyAndNone() {
        // Short action present always takes SHOW_SHORT, whether or not a long action is also bound
        assertEquals(
            BallSwipeHintPlan.SHOW_SHORT,
            resolveBallSwipeHintPlan(shortAct = PadAction.BACK, longAct = PadAction.NONE),
        )
        assertEquals(
            BallSwipeHintPlan.SHOW_SHORT,
            resolveBallSwipeHintPlan(shortAct = PadAction.BACK, longAct = PadAction.HOME),
        )

        // Long-only action (short == NONE, long != NONE) previews long action with prefix
        assertEquals(
            BallSwipeHintPlan.SHOW_LONG_PREVIEW,
            resolveBallSwipeHintPlan(shortAct = PadAction.NONE, longAct = PadAction.QUICK_TOOLS),
        )
        assertEquals(
            BallSwipeHintPlan.SHOW_LONG_PREVIEW,
            resolveBallSwipeHintPlan(shortAct = PadAction.NONE, longAct = PadAction.RECENTS),
        )

        // Both NONE hides the hint pill
        assertEquals(
            BallSwipeHintPlan.HIDE,
            resolveBallSwipeHintPlan(shortAct = PadAction.NONE, longAct = PadAction.NONE),
        )
    }

    @Test
    fun lightenColorPreservesAlphaAndBoundsChannels() {
        val base = 0x80204060.toInt()
        // amount = 0 leaves RGB and alpha untouched
        assertEquals(base, lightenColor(base, 0f))

        // amount = 1 maps RGB to 0xFFFFFF while preserving alpha 0x80
        assertEquals(0x80FFFFFF.toInt(), lightenColor(base, 1f))

        // Transparent color preserves alpha = 0x00
        assertEquals(0x00FFFFFF, lightenColor(0x00000000, 1f))

        // Opaque mid-tone moves monotonically brighter on each channel
        val opaque = 0xFF306090.toInt()
        val lighter = lightenColor(opaque, 0.18f)
        assertEquals(0xFF, (lighter ushr 24) and 0xFF)
        assertTrue(((lighter ushr 16) and 0xFF) > 0x30)
        assertTrue(((lighter ushr 8) and 0xFF) > 0x60)
        assertTrue((lighter and 0xFF) > 0x90)

        // Out-of-bounds amount clamps safely to [0, 255] per channel without wraparound
        assertEquals(0x80FFFFFF.toInt(), lightenColor(base, 2.5f))
        assertEquals(0x80000000.toInt(), lightenColor(base, -5f))
    }

    @Test
    fun darkenColorPreservesAlphaAndBoundsChannels() {
        val base = 0xCC6480A0.toInt()
        // amount = 0 leaves RGB and alpha untouched
        assertEquals(base, darkenColor(base, 0f))

        // amount = 1 maps RGB to 0x000000 while preserving alpha 0xCC
        assertEquals(0xCC000000.toInt(), darkenColor(base, 1f))

        // Pure black stays pure black with preserved alpha
        assertEquals(0x40000000, darkenColor(0x40000000, 0.5f))

        // Opaque color moves monotonically darker on each channel
        val opaque = 0xFF6496C8.toInt()
        val darker = darkenColor(opaque, 0.06f)
        assertEquals(0xFF, (darker ushr 24) and 0xFF)
        assertTrue(((darker ushr 16) and 0xFF) < 0x64)
        assertTrue(((darker ushr 8) and 0xFF) < 0x96)
        assertTrue((darker and 0xFF) < 0xC8)

        // Out-of-bounds amount clamps safely to [0, 255] per channel
        assertEquals(0xCC000000.toInt(), darkenColor(base, 3.0f))
        assertEquals(0xCCFFFFFF.toInt(), darkenColor(base, -5f))
    }

    @Test
    fun resolveBallRadialDragStartMatchesInteractionModes() {
        assertFalse(resolveBallRadialDragStart(BallRadialInteractionMode.TAP_ONLY))
        assertTrue(resolveBallRadialDragStart(BallRadialInteractionMode.DRAG_ONLY))
        assertTrue(resolveBallRadialDragStart(BallRadialInteractionMode.HYBRID))
    }

    @Test
    fun shouldShowBallRadialOnHeavyPressTimeoutRequiresRadialActionAndNoLongPress() {
        assertTrue(shouldShowBallRadialOnHeavyPressTimeout(PadAction.QUICK_TOOLS, PadAction.NONE))
        assertTrue(shouldShowBallRadialOnHeavyPressTimeout(PadAction.ROTATION_CONTROL, PadAction.NONE))
        assertFalse(shouldShowBallRadialOnHeavyPressTimeout(PadAction.QUICK_TOOLS, PadAction.MOVE_BALL))
        assertFalse(shouldShowBallRadialOnHeavyPressTimeout(PadAction.ROTATION_CONTROL, PadAction.HOME))
        assertFalse(shouldShowBallRadialOnHeavyPressTimeout(PadAction.HOME, PadAction.NONE))
        assertFalse(shouldShowBallRadialOnHeavyPressTimeout(PadAction.MOVE_BALL, PadAction.NONE))
        assertFalse(shouldShowBallRadialOnHeavyPressTimeout(PadAction.NONE, PadAction.NONE))
    }

    @Test
    fun shouldSuppressBallTouchWhilePassThroughChecksEveryActiveStateFlag() {
        assertFalse(
            shouldSuppressBallTouchWhilePassThrough(
                ballTouchDown = false,
                isDraggingBall = false,
                ballLongPressTriggered = false,
                ballHeavyPressArmed = false,
                ballHeavyPressCancelled = false,
                isWaitingForDoubleTap = false,
                ballDoubleTapArmed = false,
            ),
        )
        assertTrue(shouldSuppressBallTouchWhilePassThrough(true, false, false, false, false, false, false))
        assertTrue(shouldSuppressBallTouchWhilePassThrough(false, true, false, false, false, false, false))
        assertTrue(shouldSuppressBallTouchWhilePassThrough(false, false, true, false, false, false, false))
        assertTrue(shouldSuppressBallTouchWhilePassThrough(false, false, false, true, false, false, false))
        assertTrue(shouldSuppressBallTouchWhilePassThrough(false, false, false, false, true, false, false))
        assertTrue(shouldSuppressBallTouchWhilePassThrough(false, false, false, false, false, true, false))
        assertTrue(shouldSuppressBallTouchWhilePassThrough(false, false, false, false, false, false, true))
    }

    @Test
    fun shouldResetBallStateOnEnterPassThroughChecksActiveTouchAndTapFlags() {
        assertFalse(shouldResetBallStateOnEnterPassThrough(false, false, false, false))
        assertTrue(shouldResetBallStateOnEnterPassThrough(true, false, false, false))
        assertTrue(shouldResetBallStateOnEnterPassThrough(false, true, false, false))
        assertTrue(shouldResetBallStateOnEnterPassThrough(false, false, true, false))
        assertTrue(shouldResetBallStateOnEnterPassThrough(false, false, false, true))
    }

    @Test
    fun resolveBallEffectiveSlopPxCapsAtEightyPercentOfSwipeThreshold() {
        assertEquals(24f, resolveBallEffectiveSlopPx(rawSlopPx = 30f, swipeThresholdPx = 30f), 0.001f)
        assertEquals(18f, resolveBallEffectiveSlopPx(rawSlopPx = 18f, swipeThresholdPx = 40f), 0.001f)
        assertEquals(28f, resolveBallEffectiveSlopPx(rawSlopPx = 28f, swipeThresholdPx = 0f), 0.001f)
        assertEquals(28f, resolveBallEffectiveSlopPx(rawSlopPx = 28f, swipeThresholdPx = -5f), 0.001f)
    }

    @Test
    fun panelTransitionHelpersResolveRestAlphaAndDirection() {
        assertEquals(0.72f, resolveBallRestAlphaForTransition(isMiniBall = true, ballRestingAlpha = 0.72f), 0.0001f)
        assertEquals(1f, resolveBallRestAlphaForTransition(isMiniBall = false, ballRestingAlpha = 0.72f), 0.0001f)

        assertTrue(isPanelTransitionCollapsing(hasIncoming = false, isIncomingMiniBall = false))
        assertTrue(isPanelTransitionCollapsing(hasIncoming = true, isIncomingMiniBall = true))
        assertFalse(isPanelTransitionCollapsing(hasIncoming = true, isIncomingMiniBall = false))

        assertFalse(
            shouldAnimatePanelEntrance(
                animate = false,
                hasOutgoing = true,
                isMinimized = true,
                hideFloatingBall = false,
            ),
        )
        assertFalse(
            shouldAnimatePanelEntrance(
                animate = true,
                hasOutgoing = true,
                isMinimized = true,
                hideFloatingBall = true,
            ),
        )
        assertTrue(
            shouldAnimatePanelEntrance(
                animate = true,
                hasOutgoing = true,
                isMinimized = true,
                hideFloatingBall = false,
            ),
        )
        assertTrue(
            shouldAnimatePanelEntrance(
                animate = true,
                hasOutgoing = true,
                isMinimized = false,
                hideFloatingBall = false,
            ),
        )
        assertTrue(
            shouldAnimatePanelEntrance(
                animate = true,
                hasOutgoing = false,
                isMinimized = false,
                hideFloatingBall = true,
            ),
        )
        assertFalse(
            shouldAnimatePanelEntrance(
                animate = true,
                hasOutgoing = false,
                isMinimized = true,
                hideFloatingBall = false,
            ),
        )
    }
}
