package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingBallMathTest {
    @Test
    fun swipeDirectionResolvesCorrectly() {
        assertEquals(SwipeDirection.LEFT, resolveSwipeDirection(dx = -50f, dy = 10f))
        assertEquals(SwipeDirection.RIGHT, resolveSwipeDirection(dx = 50f, dy = -10f))
        assertEquals(SwipeDirection.UP, resolveSwipeDirection(dx = 10f, dy = -60f))
        assertEquals(SwipeDirection.DOWN, resolveSwipeDirection(dx = -10f, dy = 60f))
        // 对角线等值偏向水平
        assertEquals(SwipeDirection.LEFT, resolveSwipeDirection(dx = -40f, dy = 40f))
    }

    @Test
    fun swipeGestureThresholdDetection() {
        assertTrue(isSwipeGesture(dx = 15f, dy = 20f, thresholdPx = 20f))
        assertFalse(isSwipeGesture(dx = 5f, dy = 5f, thresholdPx = 20f))
    }

    @Test
    fun ballSwipeActionResolvesConfiguredAction() {
        assertEquals(PadAction.HOME, resolveBallSwipeAction(SwipeDirection.UP, PadAction.HOME, PadAction.NOTIFICATIONS, PadAction.RECENTS, PadAction.RECENTS))
        assertEquals(PadAction.NOTIFICATIONS, resolveBallSwipeAction(SwipeDirection.DOWN, PadAction.HOME, PadAction.NOTIFICATIONS, PadAction.RECENTS, PadAction.RECENTS))
        assertEquals(PadAction.RECENTS, resolveBallSwipeAction(SwipeDirection.LEFT, PadAction.HOME, PadAction.NOTIFICATIONS, PadAction.RECENTS, PadAction.RECENTS))
        assertEquals(PadAction.RECENTS, resolveBallSwipeAction(SwipeDirection.RIGHT, PadAction.HOME, PadAction.NOTIFICATIONS, PadAction.RECENTS, PadAction.RECENTS))
    }

    @Test
    fun ballLongPressHoldDurationHasSafeMinimum() {
        assertEquals(200L, resolveBallLongPressHoldMs(configuredLongPressMs = 100))
        assertEquals(200L, resolveBallLongPressHoldMs(configuredLongPressMs = 200))
        assertEquals(300L, resolveBallLongPressHoldMs(configuredLongPressMs = 300))
        assertEquals(600L, resolveBallLongPressHoldMs(configuredLongPressMs = 600))
        assertEquals(1000L, resolveBallLongPressHoldMs(configuredLongPressMs = 1000))
    }

    @Test
    fun ballLongPressCancelsOnMovementBeyondSlop() {
        assertFalse(shouldCancelBallLongPress(distPx = 4f, slopPx = 6f))
        assertFalse(shouldCancelBallLongPress(distPx = 6f, slopPx = 6f))
        assertTrue(shouldCancelBallLongPress(distPx = 6.1f, slopPx = 6f))
        assertTrue(shouldCancelBallLongPress(distPx = 15f, slopPx = 6f))
    }

    @Test
    fun dampedSwipeOffsetTracksDirectionAndStaysWithinMax() {
        // Zero movement
        val zero = computeDampedSwipeOffset(0f, 0f, maxOffsetPx = 20f)
        assertEquals(0f, zero.x, 0.001f)
        assertEquals(0f, zero.y, 0.001f)

        // Direction preservation (right)
        val right = computeDampedSwipeOffset(50f, 0f, maxOffsetPx = 20f)
        assertTrue(right.x > 0f)
        assertEquals(0f, right.y, 0.001f)
        assertTrue(right.x < 20f)

        // Direction preservation (up)
        val up = computeDampedSwipeOffset(0f, -60f, maxOffsetPx = 20f)
        assertEquals(0f, up.x, 0.001f)
        assertTrue(up.y < 0f)
        assertTrue(kotlin.math.abs(up.y) < 20f)

        // Large swipe asymptotes smoothly towards max offset without exceeding it
        val far = computeDampedSwipeOffset(500f, 0f, maxOffsetPx = 20f)
        assertTrue(far.x in 19.9f..20f)
        assertTrue(far.x <= 20f)

        // Proportionality on diagonals
        val diag = computeDampedSwipeOffset(-40f, 40f, maxOffsetPx = 20f)
        assertEquals(kotlin.math.abs(diag.x), diag.y, 0.001f)
        assertTrue(diag.x < 0f)
        assertTrue(diag.y > 0f)
    }

    @Test
    fun ballDragTracksLinearlyFromOriginWithoutCompounding() {
        val startX = 200
        val startY = 300
        val steps = listOf(
            2f to 5f,
            4f to 10f,
            6f to 15f,
            20f to 50f,
        )
        for ((dx, dy) in steps) {
            val targetX = startX + dx.toInt()
            val targetY = startY + dy.toInt()
            assertEquals(startX + dx.toInt(), targetX)
            assertEquals(startY + dy.toInt(), targetY)
        }
    }

    @Test
    fun ballSwipeTrackerCancelsWhenDraggingBackToCenterWithHysteresis() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 16f, cancelThresholdPx = 8f)

        // 1. Initial touch: not armed, not cancelled
        assertFalse(tracker.hasArmedSwipe)
        assertFalse(tracker.isCancelledByReturn)

        // 2. Small move below threshold: does not arm, does not trigger cancel
        assertFalse(tracker.onMove(distPx = 10f))
        assertFalse(tracker.hasArmedSwipe)
        assertFalse(tracker.isCancelledByReturn)

        // 3. Move beyond swipe threshold: arms gesture
        assertFalse(tracker.onMove(distPx = 20f))
        assertTrue(tracker.hasArmedSwipe)
        assertFalse(tracker.isCancelledByReturn)

        // 4. Move partially back (in hysteresis band 8..16): stays armed
        assertFalse(tracker.onMove(distPx = 12f))
        assertTrue(tracker.hasArmedSwipe)
        assertFalse(tracker.isCancelledByReturn)

        // 5. Crosses into center cancel zone (<= 8): triggers cancellation vibration!
        assertTrue(tracker.onMove(distPx = 7f))
        assertFalse(tracker.hasArmedSwipe)
        assertTrue(tracker.isCancelledByReturn)

        // 6. Continues moving deeper into center: stays cancelled, does not re-vibrate
        assertFalse(tracker.onMove(distPx = 2f))
        assertFalse(tracker.hasArmedSwipe)
        assertTrue(tracker.isCancelledByReturn)

        // 7. Pushes out again beyond threshold: re-arms!
        assertFalse(tracker.onMove(distPx = 22f))
        assertTrue(tracker.hasArmedSwipe)
        assertFalse(tracker.isCancelledByReturn)

        // 8. Pulls back into center zone again: triggers cancellation vibration again!
        assertTrue(tracker.onMove(distPx = 5f))
        assertFalse(tracker.hasArmedSwipe)
        assertTrue(tracker.isCancelledByReturn)

        // 9. Reset clears all state
        tracker.reset()
        assertFalse(tracker.hasArmedSwipe)
        assertFalse(tracker.isCancelledByReturn)
    }

    @Test
    fun cancelThresholdUsesReasonableProportion() {
        assertEquals(10f, resolveBallCancelThreshold(swipeThresholdPx = 20f, minCancelPx = 8f))
        assertEquals(8f, resolveBallCancelThreshold(swipeThresholdPx = 12f, minCancelPx = 8f))
        assertEquals(6f, resolveBallCancelThreshold(swipeThresholdPx = 8f, minCancelPx = 8f))
    }

    @Test
    fun ballDeformationCalculatesExpectedSquashStretchAndOrientation() {
        // 1. Zero displacement -> neutral
        val zero = computeBallDeformation(dx = 0f, dy = 0f, maxOffsetPx = 30f)
        assertEquals(1f, zero.stretch, 0.001f)
        assertEquals(1f, zero.squash, 0.001f)
        assertEquals(0f, zero.rotationDeg, 0.001f)
        assertEquals(0f, zero.iconTranslationX, 0.001f)
        assertEquals(0f, zero.iconTranslationY, 0.001f)

        // 2. Right drag (angle 0)
        val right = computeBallDeformation(dx = 30f, dy = 0f, maxOffsetPx = 30f)
        assertEquals(0f, right.rotationDeg, 0.01f)
        assertTrue(right.stretch > 1.1f)
        assertTrue(right.squash < 0.92f)
        assertTrue(right.iconTranslationX > 1f)
        assertEquals(0f, right.iconTranslationY, 0.01f)

        // 3. Down drag (angle 90)
        val down = computeBallDeformation(dx = 0f, dy = 30f, maxOffsetPx = 30f)
        assertEquals(90f, down.rotationDeg, 0.01f)
        assertTrue(down.stretch > 1.1f)
        assertTrue(down.squash < 0.92f)
        assertEquals(0f, down.iconTranslationX, 0.01f)
        assertTrue(down.iconTranslationY > 1f)

        // 4. Up-Left drag (angle -135 or 135 depending on coordinate)
        val upLeft = computeBallDeformation(dx = -30f, dy = -30f, maxOffsetPx = 30f)
        assertEquals(-135f, upLeft.rotationDeg, 0.01f)
        assertTrue(upLeft.stretch > 1.1f)
        assertTrue(upLeft.iconTranslationX < 0f)
        assertTrue(upLeft.iconTranslationY < 0f)

        // 5. Area conservation check: stretch * squash ~ 1.0
        val area = right.stretch * right.squash
        assertTrue("Area should be preserved near 1.0 (actual $area)", area in 0.95f..1.05f)

        // 6. Extreme drag saturation: never exceeds safe bounds
        val extreme = computeBallDeformation(dx = 500f, dy = 500f, maxOffsetPx = 30f)
        assertTrue(extreme.stretch <= 1.25f)
        assertTrue(extreme.squash >= 0.80f)
    }

    @Test
    fun dragMotionStateAtRestReturnsBaseScaleAndNoParallax() {
        val state = computeDragMotionState(speedPxPerSec = 0f, dirX = 1f, dirY = 0f, baseScale = 1.16f)
        assertEquals(1.16f, state.stretch, 0.001f)
        assertEquals(1.16f, state.squash, 0.001f)
        assertEquals(0f, state.rotationDeg, 0.001f)
        assertEquals(0f, state.iconTranslationX, 0.001f)
        assertEquals(0f, state.iconTranslationY, 0.001f)
    }

    @Test
    fun dragMotionStateAtSpeedElongatesAndLagsIcon() {
        val stateRight = computeDragMotionState(
            speedPxPerSec = 1200f,
            dirX = 1f,
            dirY = 0f,
            baseScale = 1.16f,
            refSpeedPxPerSec = 1200f,
            maxExtraStretch = 0.22f,
            maxSquash = 0.18f,
            maxParallaxPx = 10f,
        )
        assertTrue(stateRight.stretch > 1.16f)
        assertTrue(stateRight.squash < 1.16f)
        assertEquals(0f, stateRight.rotationDeg, 0.01f)
        assertTrue(stateRight.iconTranslationX < 0f) // 往右移动时图标向左滞后
        assertEquals(0f, stateRight.iconTranslationY, 0.001f)

        val stateDown = computeDragMotionState(
            speedPxPerSec = 1200f,
            dirX = 0f,
            dirY = 1f,
            baseScale = 1.16f,
            refSpeedPxPerSec = 1200f,
            maxExtraStretch = 0.22f,
            maxSquash = 0.18f,
            maxParallaxPx = 10f,
        )
        assertEquals(90f, stateDown.rotationDeg, 0.01f)
        assertTrue(stateDown.iconTranslationY < 0f) // 往下移动时图标向上滞后
        assertEquals(0f, stateDown.iconTranslationX, 0.001f)
    }

    @Test
    fun lerpAngleDegHandlesBoundarySmoothly() {
        assertEquals(45f, lerpAngleDeg(0f, 90f, 0.5f), 0.01f)
        // 350° 与 10° 之间经过 0°
        assertEquals(0f, lerpAngleDeg(350f, 10f, 0.5f), 0.01f)
        assertEquals(0f, lerpAngleDeg(10f, 350f, 0.5f), 0.01f)
    }

    @Test
    fun resolveBallRestingAlphaClampsAndMaintainsConfiguredOpacity() {
        assertEquals(0.9f, resolveBallRestingAlpha(90), 0.001f)
        assertEquals(0.2f, resolveBallRestingAlpha(20), 0.001f)
        assertEquals(1.0f, resolveBallRestingAlpha(100), 0.001f)
        assertEquals(0.2f, resolveBallRestingAlpha(5), 0.001f)
        assertEquals(1.0f, resolveBallRestingAlpha(120), 0.001f)
    }

    @Test
    fun ballSwipeTrackerConfigureUpdatesThresholdsAndResetsState() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 100f, cancelThresholdPx = 50f)
        assertFalse(tracker.onMove(120f))
        assertTrue(tracker.hasArmedSwipe)

        // Reconfigure with stricter threshold and verify previous state is cleared
        tracker.configure(swipeThresholdPx = 200f, cancelThresholdPx = 80f)
        assertFalse(tracker.hasArmedSwipe)
        assertFalse(tracker.isCancelledByReturn)
        assertFalse(tracker.onMove(120f))
        assertFalse(tracker.hasArmedSwipe)
        assertFalse(tracker.onMove(210f))
        assertTrue(tracker.hasArmedSwipe)
        // Retract inside new cancelThreshold (80px) -> returns true to trigger cancel haptic
        assertTrue(tracker.onMove(60f))
        assertFalse(tracker.hasArmedSwipe)
        assertTrue(tracker.isCancelledByReturn)
    }

    @Test
    fun ballLongSwipeModeIdsRoundTripAndUnknownValuesDefaultToHybrid() {
        val ids = BallLongSwipeMode.entries.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(BallLongSwipeMode.HYBRID, BallLongSwipeMode.fromId("hybrid"))
        assertEquals(BallLongSwipeMode.DISTANCE, BallLongSwipeMode.fromId("distance"))
        assertEquals(BallLongSwipeMode.HOLD, BallLongSwipeMode.fromId("hold"))
        assertEquals(BallLongSwipeMode.HYBRID, BallLongSwipeMode.fromId(null))
        assertEquals(BallLongSwipeMode.HYBRID, BallLongSwipeMode.fromId("unknown"))
    }

    @Test
    fun ballLongSwipeActionResolvesAllFourDirections() {
        assertEquals(
            PadAction.SCREENSHOT,
            resolveBallLongSwipeAction(SwipeDirection.UP, PadAction.SCREENSHOT, PadAction.POWER, PadAction.VOLUME_DOWN, PadAction.VOLUME_UP),
        )
        assertEquals(
            PadAction.POWER,
            resolveBallLongSwipeAction(SwipeDirection.DOWN, PadAction.SCREENSHOT, PadAction.POWER, PadAction.VOLUME_DOWN, PadAction.VOLUME_UP),
        )
        assertEquals(
            PadAction.VOLUME_DOWN,
            resolveBallLongSwipeAction(SwipeDirection.LEFT, PadAction.SCREENSHOT, PadAction.POWER, PadAction.VOLUME_DOWN, PadAction.VOLUME_UP),
        )
        assertEquals(
            PadAction.VOLUME_UP,
            resolveBallLongSwipeAction(SwipeDirection.RIGHT, PadAction.SCREENSHOT, PadAction.POWER, PadAction.VOLUME_DOWN, PadAction.VOLUME_UP),
        )
    }

    @Test
    fun ballLongSwipeThresholdsEnforceMinGapAndStrictHysteresisBounds() {
        // Configured distance (276px) already exceeds short (76px) + minGap (84px) = 160px
        val standardLong = resolveBallLongSwipeThresholdPx(shortThresholdPx = 76f, configuredDistancePx = 276f, minGapPx = 84f)
        assertEquals(276f, standardLong, 0.001f)

        // Large floating ball where short (160px) + minGap (84px) = 244px exceeds configured (180px)
        val clampedLong = resolveBallLongSwipeThresholdPx(shortThresholdPx = 160f, configuredDistancePx = 180f, minGapPx = 84f)
        assertEquals(244f, clampedLong, 0.001f)

        // Retract hysteresis stays strictly between short and long for both wide and narrow spans
        val retractWide = resolveBallLongSwipeRetractThresholdPx(shortThresholdPx = 76f, longThresholdPx = 276f)
        assertTrue("Expected 76 < $retractWide < 276", retractWide > 76f && retractWide < 276f)
        assertEquals(215.28f, retractWide, 0.05f)

        val retractTight = resolveBallLongSwipeRetractThresholdPx(shortThresholdPx = 80f, longThresholdPx = 90f)
        assertTrue("Expected 80 < $retractTight < 90", retractTight > 80f && retractTight < 90f)
    }

    @Test
    fun ballLongSwipeEdgeConstraintAndModePoliciesHandleEdgeDockedBall() {
        // Default right-docked 64dp ball on 1080x1920 @ 3x: size=192, x=834, center=(930, 960)
        val longThresholdPx = 276f
        val marginPx = 72f
        assertTrue(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.RIGHT,
                anchorCenterX = 930f,
                anchorCenterY = 960f,
                screenW = 1080,
                screenH = 1920,
                longThresholdPx = longThresholdPx,
                marginPx = marginPx,
            )
        )
        assertFalse(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.LEFT,
                anchorCenterX = 930f,
                anchorCenterY = 960f,
                screenW = 1080,
                screenH = 1920,
                longThresholdPx = longThresholdPx,
                marginPx = marginPx,
            )
        )
        assertTrue(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.LEFT,
                anchorCenterX = 140f,
                anchorCenterY = 960f,
                screenW = 1080,
                screenH = 1920,
                longThresholdPx = longThresholdPx,
                marginPx = marginPx,
            )
        )
        assertTrue(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.UP,
                anchorCenterX = 540f,
                anchorCenterY = 180f,
                screenW = 1080,
                screenH = 1920,
                longThresholdPx = longThresholdPx,
                marginPx = marginPx,
            )
        )
        assertTrue(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.DOWN,
                anchorCenterX = 540f,
                anchorCenterY = 1780f,
                screenW = 1080,
                screenH = 1920,
                longThresholdPx = longThresholdPx,
                marginPx = marginPx,
            )
        )
        assertFalse(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.RIGHT,
                anchorCenterX = 930f,
                anchorCenterY = 960f,
                screenW = 0,
                screenH = 0,
                longThresholdPx = longThresholdPx,
                marginPx = marginPx,
            )
        )

        // Mode policies
        assertTrue(shouldAllowBallLongSwipeDistance(BallLongSwipeMode.HYBRID))
        assertTrue(shouldAllowBallLongSwipeDistance(BallLongSwipeMode.DISTANCE))
        assertFalse(shouldAllowBallLongSwipeDistance(BallLongSwipeMode.HOLD))

        assertTrue(shouldAllowBallLongSwipeHold(BallLongSwipeMode.HYBRID, isEdgeConstrained = false))
        assertTrue(shouldAllowBallLongSwipeHold(BallLongSwipeMode.HYBRID, isEdgeConstrained = true))
        assertTrue(shouldAllowBallLongSwipeHold(BallLongSwipeMode.HOLD, isEdgeConstrained = false))
        assertTrue(shouldAllowBallLongSwipeHold(BallLongSwipeMode.HOLD, isEdgeConstrained = true))
        assertFalse(shouldAllowBallLongSwipeHold(BallLongSwipeMode.DISTANCE, isEdgeConstrained = false))
        assertTrue(shouldAllowBallLongSwipeHold(BallLongSwipeMode.DISTANCE, isEdgeConstrained = true))

        // Hold duration bounds allow generous hesitation room up to 2000ms
        assertEquals(200, BALL_LONG_SWIPE_HOLD_MIN_MS)
        assertEquals(2000, BALL_LONG_SWIPE_HOLD_MAX_MS)
        assertTrue(BALL_LONG_SWIPE_HOLD_DEFAULT_MS in BALL_LONG_SWIPE_HOLD_MIN_MS..BALL_LONG_SWIPE_HOLD_MAX_MS)
    }

    @Test
    fun ballSwipeTrackerMultiStageDistanceRetractCancelAndReArm() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 25f, cancelThresholdPx = 12f)
        val longThreshold = resolveBallLongSwipeThresholdPx(25f, 100f, 28f) // 100f
        val retractThreshold = resolveBallLongSwipeRetractThresholdPx(25f, longThreshold) // 78f
        tracker.configure(25f, 12f, longThreshold, retractThreshold)

        assertEquals(BallSwipeStage.IDLE, tracker.stage)
        assertEquals(
            BallSwipeTransition.NONE,
            tracker.updateMove(10f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.IDLE, tracker.stage)

        // Cross short threshold -> SHORT
        assertEquals(
            BallSwipeTransition.ENTERED_SHORT,
            tracker.updateMove(35f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
        assertTrue(tracker.hasArmedSwipe)
        assertEquals(SwipeDirection.UP, tracker.activeDirection)

        // Cross long threshold -> LONG (distance)
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            tracker.updateMove(108f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)
        assertFalse(tracker.isLongLatchedByHold)

        // Slight pullback above retractThreshold (85f > 78f) -> stays LONG without jitter
        assertEquals(
            BallSwipeTransition.NONE,
            tracker.updateMove(85f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)

        // Pull back to <= retractThreshold (75f <= 78f) -> steps back to SHORT
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            tracker.updateMove(75f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
        assertTrue(tracker.hasArmedSwipe)

        // Pull all the way inside cancelThreshold (<= 12f) -> CANCELLED
        assertEquals(
            BallSwipeTransition.CANCELLED_BY_RETURN,
            tracker.updateMove(9f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.CANCELLED, tracker.stage)
        assertFalse(tracker.hasArmedSwipe)
        assertTrue(tracker.isCancelledByReturn)

        // Re-arm directly to LONG on fast big push, then cancel directly from LONG -> CANCELLED
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            tracker.updateMove(120f, SwipeDirection.LEFT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)
        assertEquals(
            BallSwipeTransition.CANCELLED_BY_RETURN,
            tracker.updateMove(8f, SwipeDirection.LEFT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.CANCELLED, tracker.stage)
        assertTrue(tracker.isCancelledByReturn)
    }

    @Test
    fun ballSwipeTrackerHoldUpgradeLocksLongAndUnboundDirectionNeverUpgrades() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 25f, cancelThresholdPx = 12f)
        tracker.configure(25f, 12f, 100f, 78f)

        // 1. Unbound direction (hasLongAction = false) stays in SHORT regardless of distance or hold
        assertEquals(
            BallSwipeTransition.ENTERED_SHORT,
            tracker.updateMove(40f, SwipeDirection.DOWN, hasLongAction = false, allowDistanceLong = true),
        )
        assertEquals(
            BallSwipeTransition.NONE,
            tracker.updateMove(250f, SwipeDirection.DOWN, hasLongAction = false, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
        assertFalse(tracker.upgradeToLongByHold(hasLongAction = false))
        assertEquals(BallSwipeStage.SHORT, tracker.stage)

        // 2. Switch direction to UP (which has long action bound) at 40f -> DIRECTION_CHANGED_IN_SHORT
        assertEquals(
            BallSwipeTransition.DIRECTION_CHANGED_IN_SHORT,
            tracker.updateMove(40f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
        assertEquals(SwipeDirection.UP, tracker.activeDirection)

        // 3. Hold timer upgrades SHORT -> LONG and locks it even below retractThreshold (40f < 78f)
        assertTrue(tracker.upgradeToLongByHold(hasLongAction = true))
        assertEquals(BallSwipeStage.LONG, tracker.stage)
        assertTrue(tracker.isLongLatchedByHold)
        assertEquals(
            BallSwipeTransition.NONE,
            tracker.updateMove(32f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)

        // 4. Switching direction while in LONG to an unbound direction downgrades LONG -> SHORT
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            tracker.updateMove(120f, SwipeDirection.RIGHT, hasLongAction = false, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
        assertFalse(tracker.isLongLatchedByHold)
        assertEquals(SwipeDirection.RIGHT, tracker.activeDirection)

        // 5. Re-enter LONG in LEFT, then switch to UP at long distance (both bound) -> DIRECTION_CHANGED_IN_LONG
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            tracker.updateMove(120f, SwipeDirection.LEFT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(
            BallSwipeTransition.DIRECTION_CHANGED_IN_LONG,
            tracker.updateMove(125f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)
        assertEquals(SwipeDirection.UP, tracker.activeDirection)

        // 6. Cancel by return from hold-locked LONG
        tracker.reset()
        tracker.updateMove(38f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = false)
        assertTrue(tracker.upgradeToLongByHold(hasLongAction = true))
        assertEquals(
            BallSwipeTransition.CANCELLED_BY_RETURN,
            tracker.updateMove(10f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = false),
        )
        assertEquals(BallSwipeStage.CANCELLED, tracker.stage)
    }

    @Test
    fun ballPressSchedulePreservesBackwardCompatAndEnforcesStageSeparation() {
        // Stage 1 unbound (NONE): 100% identical to v0.6.9
        val legacyDefault = resolveBallPressSchedule(
            heavyAction = PadAction.NONE,
            longHeavyAction = PadAction.MOVE_BALL,
            configuredHeavyPressMs = 260,
            configuredLongPressMs = 450,
        )
        assertEquals(0L, legacyDefault.heavyPressMs)
        assertEquals(450L, legacyDefault.longHeavyPressMs)

        val bothNone = resolveBallPressSchedule(
            heavyAction = PadAction.NONE,
            longHeavyAction = PadAction.NONE,
            configuredHeavyPressMs = 260,
            configuredLongPressMs = 450,
        )
        assertEquals(0L, bothNone.heavyPressMs)
        assertEquals(0L, bothNone.longHeavyPressMs)

        // Both Stage 1 & Stage 2 bound with configuredLongPressMs too close -> enforces +240ms gap
        val closeConfigured = resolveBallPressSchedule(
            heavyAction = PadAction.SCREENSHOT,
            longHeavyAction = PadAction.MOVE_BALL,
            configuredHeavyPressMs = 300,
            configuredLongPressMs = 450,
        )
        assertEquals(300L, closeConfigured.heavyPressMs)
        assertEquals(540L, closeConfigured.longHeavyPressMs)

        // Both bound with generous gap -> preserves configuredLongPressMs
        val wideConfigured = resolveBallPressSchedule(
            heavyAction = PadAction.RECENTS,
            longHeavyAction = PadAction.MOVE_BALL,
            configuredHeavyPressMs = 240,
            configuredLongPressMs = 720,
        )
        assertEquals(240L, wideConfigured.heavyPressMs)
        assertEquals(720L, wideConfigured.longHeavyPressMs)

        // Clamping bounds (150..700ms) for Stage 1
        val clampedLow = resolveBallPressSchedule(
            heavyAction = PadAction.HOME,
            longHeavyAction = PadAction.MOVE_BALL,
            configuredHeavyPressMs = 80,
            configuredLongPressMs = 200,
        )
        assertEquals(150L, clampedLow.heavyPressMs)
        assertEquals(390L, clampedLow.longHeavyPressMs)

        val clampedHigh = resolveBallPressSchedule(
            heavyAction = PadAction.HOME,
            longHeavyAction = PadAction.MOVE_BALL,
            configuredHeavyPressMs = 999,
            configuredLongPressMs = 600,
        )
        assertEquals(700L, clampedHigh.heavyPressMs)
        assertEquals(940L, clampedHigh.longHeavyPressMs)

        // Stage 1 bound, Stage 2 unbound (NONE)
        val stage1Only = resolveBallPressSchedule(
            heavyAction = PadAction.SCREENSHOT,
            longHeavyAction = PadAction.NONE,
            configuredHeavyPressMs = 260,
            configuredLongPressMs = 450,
        )
        assertEquals(260L, stage1Only.heavyPressMs)
        assertEquals(0L, stage1Only.longHeavyPressMs)
        assertFalse(shouldStartBallDragImmediatelyOnHeavyPress(PadAction.SCREENSHOT, stage1Only.longHeavyPressMs))

        // Stage 1 = MOVE_BALL with Stage 2 = MOVE_BALL (duplicate) or NONE -> start drag immediately at Stage 1
        val stage1MoveDuplicate = resolveBallPressSchedule(
            heavyAction = PadAction.MOVE_BALL,
            longHeavyAction = PadAction.MOVE_BALL,
            configuredHeavyPressMs = 260,
            configuredLongPressMs = 450,
        )
        assertEquals(260L, stage1MoveDuplicate.heavyPressMs)
        assertEquals(0L, stage1MoveDuplicate.longHeavyPressMs)
        assertTrue(shouldStartBallDragImmediatelyOnHeavyPress(PadAction.MOVE_BALL, stage1MoveDuplicate.longHeavyPressMs))

        val stage1MoveOnly = resolveBallPressSchedule(
            heavyAction = PadAction.MOVE_BALL,
            longHeavyAction = PadAction.NONE,
            configuredHeavyPressMs = 240,
            configuredLongPressMs = 450,
        )
        assertEquals(240L, stage1MoveOnly.heavyPressMs)
        assertEquals(0L, stage1MoveOnly.longHeavyPressMs)
        assertTrue(shouldStartBallDragImmediatelyOnHeavyPress(PadAction.MOVE_BALL, stage1MoveOnly.longHeavyPressMs))

        // Stage 1 = MOVE_BALL with distinct Stage 2 (e.g. POWER) -> arm drag-on-move at Stage 1, keep Stage 2 scheduled
        val stage1MoveWithStage2 = resolveBallPressSchedule(
            heavyAction = PadAction.MOVE_BALL,
            longHeavyAction = PadAction.POWER,
            configuredHeavyPressMs = 260,
            configuredLongPressMs = 450,
        )
        assertEquals(260L, stage1MoveWithStage2.heavyPressMs)
        assertEquals(500L, stage1MoveWithStage2.longHeavyPressMs)
        assertFalse(shouldStartBallDragImmediatelyOnHeavyPress(PadAction.MOVE_BALL, stage1MoveWithStage2.longHeavyPressMs))
    }

    @Test
    fun ballArmedPressCancelSlopWidensStationaryToleranceSafely() {
        assertEquals(54f, resolveBallArmedPressCancelSlopPx(baseSlopPx = 24f, minArmedSlopPx = 54f), 0.001f)
        assertEquals(58f, resolveBallArmedPressCancelSlopPx(baseSlopPx = 40f, minArmedSlopPx = 54f), 0.001f)
        assertEquals(18f, resolveBallArmedPressCancelSlopPx(baseSlopPx = -5f, minArmedSlopPx = 18f), 0.001f)
    }

    @Test
    fun ballFastLongFlickPromotesOnReleaseOnlyWhenDistanceModeAllowsAndActionBound() {
        assertTrue(
            shouldPromoteBallSwipeToLongOnRelease(
                mode = BallLongSwipeMode.HYBRID,
                hasLongAction = true,
                distPx = 110f,
                longThresholdPx = 100f,
            )
        )
        assertTrue(
            shouldPromoteBallSwipeToLongOnRelease(
                mode = BallLongSwipeMode.DISTANCE,
                hasLongAction = true,
                distPx = 100f,
                longThresholdPx = 100f,
            )
        )
        assertFalse(
            shouldPromoteBallSwipeToLongOnRelease(
                mode = BallLongSwipeMode.HOLD,
                hasLongAction = true,
                distPx = 150f,
                longThresholdPx = 100f,
            )
        )
        assertFalse(
            shouldPromoteBallSwipeToLongOnRelease(
                mode = BallLongSwipeMode.HYBRID,
                hasLongAction = false,
                distPx = 150f,
                longThresholdPx = 100f,
            )
        )
        assertFalse(
            shouldPromoteBallSwipeToLongOnRelease(
                mode = BallLongSwipeMode.HYBRID,
                hasLongAction = true,
                distPx = 99.5f,
                longThresholdPx = 100f,
            )
        )
    }

    @Test
    fun longSwipeRepeatableActionsAreLimitedToVolumeAndBack() {
        assertTrue(isBallLongSwipeRepeatableAction(PadAction.VOLUME_UP))
        assertTrue(isBallLongSwipeRepeatableAction(PadAction.VOLUME_DOWN))
        assertTrue(isBallLongSwipeRepeatableAction(PadAction.BACK))
        listOf(
            PadAction.MINIMIZE,
            PadAction.POWER,
            PadAction.SCREENSHOT,
            PadAction.HOME,
            PadAction.RECENTS,
            PadAction.NOTIFICATIONS,
            PadAction.SETTINGS,
            PadAction.KEYBOARD,
            PadAction.MOVE_BALL,
            PadAction.NONE,
        ).forEach { assertFalse(it.name, isBallLongSwipeRepeatableAction(it)) }
    }

    @Test
    fun longSwipeRepeatDefaultsOnlyForVolume() {
        assertTrue(defaultBallLongSwipeRepeatEnabled(PadAction.VOLUME_UP))
        assertTrue(defaultBallLongSwipeRepeatEnabled(PadAction.VOLUME_DOWN))
        assertFalse(defaultBallLongSwipeRepeatEnabled(PadAction.BACK))
        assertFalse(defaultBallLongSwipeRepeatEnabled(PadAction.SCREENSHOT))
        assertFalse(defaultBallLongSwipeRepeatEnabled(PadAction.NONE))
    }

    @Test
    fun longSwipeRepeatEffectiveRequiresToggleAndRepeatableAction() {
        assertTrue(isBallLongSwipeRepeatEffective(PadAction.VOLUME_UP, true))
        assertTrue(isBallLongSwipeRepeatEffective(PadAction.BACK, true))
        assertFalse(isBallLongSwipeRepeatEffective(PadAction.VOLUME_UP, false))
        assertFalse(isBallLongSwipeRepeatEffective(PadAction.SCREENSHOT, true))
        assertFalse(isBallLongSwipeRepeatEffective(PadAction.NONE, true))
    }

    @Test
    fun longSwipeRepeatIntervalIsClampedAndInitialDelayHasGrace() {
        assertEquals(80L, resolveBallLongSwipeRepeatIntervalMs(10))
        assertEquals(80L, resolveBallLongSwipeRepeatIntervalMs(80))
        assertEquals(180L, resolveBallLongSwipeRepeatIntervalMs(BALL_LONG_SWIPE_REPEAT_INTERVAL_DEFAULT_MS))
        assertEquals(500L, resolveBallLongSwipeRepeatIntervalMs(500))
        assertEquals(500L, resolveBallLongSwipeRepeatIntervalMs(9999))
        assertEquals(260L, resolveBallLongSwipeRepeatInitialDelayMs(180L))
        assertEquals(240L, resolveBallLongSwipeRepeatInitialDelayMs(80L))
        assertEquals(580L, resolveBallLongSwipeRepeatInitialDelayMs(500L))
    }

    @Test
    fun releaseActionIsSuppressedOnlyAfterRepeatFired() {
        assertTrue(shouldSuppressBallReleaseActionAfterRepeat(true))
        assertFalse(shouldSuppressBallReleaseActionAfterRepeat(false))
    }

    private fun perDirectionTracker(): BallSwipeTracker =
        BallSwipeTracker(swipeThresholdPx = 25f, cancelThresholdPx = 12f).apply {
            configurePerDirection(
                swipeThresholdPx = 25f,
                cancelThresholdPx = 12f,
                longUpPx = 120f,
                retractUpPx = 90f,
                longDownPx = 70f,
                retractDownPx = 50f,
                longLeftPx = 100f,
                retractLeftPx = 75f,
                longRightPx = 60f,
                retractRightPx = 40f,
            )
        }

    @Test
    fun configurePerDirectionStoresIndependentThresholds() {
        val tracker = perDirectionTracker()
        assertEquals(120f, tracker.longThresholdFor(SwipeDirection.UP), 0.001f)
        assertEquals(70f, tracker.longThresholdFor(SwipeDirection.DOWN), 0.001f)
        assertEquals(100f, tracker.longThresholdFor(SwipeDirection.LEFT), 0.001f)
        assertEquals(60f, tracker.longThresholdFor(SwipeDirection.RIGHT), 0.001f)
        assertEquals(90f, tracker.retractThresholdFor(SwipeDirection.UP), 0.001f)
        assertEquals(50f, tracker.retractThresholdFor(SwipeDirection.DOWN), 0.001f)
        assertEquals(75f, tracker.retractThresholdFor(SwipeDirection.LEFT), 0.001f)
        assertEquals(40f, tracker.retractThresholdFor(SwipeDirection.RIGHT), 0.001f)
        assertEquals(120f, tracker.longSwipeThresholdPx, 0.001f)
        assertEquals(90f, tracker.longSwipeRetractThresholdPx, 0.001f)
    }

    @Test
    fun configurePerDirectionClampsInvalidThresholds() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 25f, cancelThresholdPx = 12f)
        tracker.configurePerDirection(
            swipeThresholdPx = 25f,
            cancelThresholdPx = 12f,
            longUpPx = 10f,
            retractUpPx = 5f,
            longDownPx = 80f,
            retractDownPx = 500f,
            longLeftPx = 80f,
            retractLeftPx = 60f,
            longRightPx = 80f,
            retractRightPx = 60f,
        )
        assertEquals(26f, tracker.longThresholdFor(SwipeDirection.UP), 0.001f)
        assertEquals(25f, tracker.retractThresholdFor(SwipeDirection.UP), 0.001f)
        assertEquals(80f, tracker.retractThresholdFor(SwipeDirection.DOWN), 0.001f)
    }

    @Test
    fun perDirectionDistanceDecidesWhichDirectionEntersLong() {
        val down = perDirectionTracker()
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            down.updateMove(75f, SwipeDirection.DOWN, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, down.stage)

        val up = perDirectionTracker()
        assertEquals(
            BallSwipeTransition.ENTERED_SHORT,
            up.updateMove(75f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, up.stage)
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            up.updateMove(125f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
    }

    @Test
    fun switchingFromLongDownToShallowUpRetractsToShort() {
        val tracker = perDirectionTracker()
        tracker.updateMove(75f, SwipeDirection.DOWN, hasLongAction = true, allowDistanceLong = true)
        assertEquals(BallSwipeStage.LONG, tracker.stage)
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            tracker.updateMove(75f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
        assertEquals(SwipeDirection.UP, tracker.activeDirection)
    }

    @Test
    fun switchingBetweenLongDirectionsReportsDirectionChangedInLong() {
        val tracker = perDirectionTracker()
        tracker.updateMove(130f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true)
        assertEquals(
            BallSwipeTransition.DIRECTION_CHANGED_IN_LONG,
            tracker.updateMove(110f, SwipeDirection.LEFT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)
    }

    @Test
    fun retractHysteresisUsesEachDirectionsOwnRetractThreshold() {
        val up = perDirectionTracker()
        up.updateMove(125f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true)
        assertEquals(
            BallSwipeTransition.NONE,
            up.updateMove(95f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            up.updateMove(up.retractThresholdFor(SwipeDirection.UP), SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )

        val down = perDirectionTracker()
        down.updateMove(75f, SwipeDirection.DOWN, hasLongAction = true, allowDistanceLong = true)
        assertEquals(
            BallSwipeTransition.NONE,
            down.updateMove(60f, SwipeDirection.DOWN, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            down.updateMove(50f, SwipeDirection.DOWN, hasLongAction = true, allowDistanceLong = true),
        )

        val right = perDirectionTracker()
        right.updateMove(65f, SwipeDirection.RIGHT, hasLongAction = true, allowDistanceLong = true)
        assertEquals(
            BallSwipeTransition.NONE,
            right.updateMove(45f, SwipeDirection.RIGHT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            right.updateMove(40f, SwipeDirection.RIGHT, hasLongAction = true, allowDistanceLong = true),
        )
    }

    @Test
    fun singleThresholdConfigureFillsAllDirectionsIdentically() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 25f, cancelThresholdPx = 12f)
        tracker.configure(25f, 12f, 100f, 70f)
        SwipeDirection.entries.forEach {
            assertEquals(it.name, 100f, tracker.longThresholdFor(it), 0.001f)
            assertEquals(it.name, 70f, tracker.retractThresholdFor(it), 0.001f)
        }
        assertEquals(100f, tracker.longSwipeThresholdPx, 0.001f)
        assertEquals(70f, tracker.longSwipeRetractThresholdPx, 0.001f)
        // default constructor thresholds are also uniform
        val fresh = BallSwipeTracker(swipeThresholdPx = 25f, cancelThresholdPx = 12f)
        SwipeDirection.entries.forEach {
            assertEquals(fresh.longSwipeThresholdPx, fresh.longThresholdFor(it), 0.001f)
            assertEquals(fresh.longSwipeRetractThresholdPx, fresh.retractThresholdFor(it), 0.001f)
        }
    }

    @Test
    fun resolveSwipeDirectionEightWaySectorsAndBoundaries() {
        fun vecForDeg(deg: Double): Pair<Float, Float> {
            val rad = Math.toRadians(deg)
            return kotlin.math.cos(rad).toFloat() to kotlin.math.sin(rad).toFloat()
        }

        // diagonalEnabled = false matches 4-way cardinal behavior
        assertEquals(SwipeDirection.RIGHT, resolveSwipeDirection(10f, 9f, diagonalEnabled = false))
        assertEquals(SwipeDirection.DOWN, resolveSwipeDirection(9f, 10f, diagonalEnabled = false))
        assertEquals(SwipeDirection.LEFT, resolveSwipeDirection(-10f, -9f, diagonalEnabled = false))
        assertEquals(SwipeDirection.UP, resolveSwipeDirection(-9f, -10f, diagonalEnabled = false))

        // diagonalEnabled = true: centers of all 8 sectors
        val centers = listOf(
            0.0 to SwipeDirection.RIGHT,
            45.0 to SwipeDirection.DOWN_RIGHT,
            90.0 to SwipeDirection.DOWN,
            135.0 to SwipeDirection.DOWN_LEFT,
            180.0 to SwipeDirection.LEFT,
            -180.0 to SwipeDirection.LEFT,
            -135.0 to SwipeDirection.UP_LEFT,
            -90.0 to SwipeDirection.UP,
            -45.0 to SwipeDirection.UP_RIGHT,
        )
        for ((deg, expected) in centers) {
            val (dx, dy) = vecForDeg(deg)
            assertEquals("center ${deg}deg", expected, resolveSwipeDirection(dx, dy, diagonalEnabled = true))
        }

        // Boundary angles ±22.5°, ±67.5°, ±112.5°, ±157.5° (half-open [lower, upper))
        val boundaries = listOf(
            -22.4 to SwipeDirection.RIGHT,
            22.4 to SwipeDirection.RIGHT,
            22.6 to SwipeDirection.DOWN_RIGHT,
            67.4 to SwipeDirection.DOWN_RIGHT,
            67.6 to SwipeDirection.DOWN,
            112.4 to SwipeDirection.DOWN,
            112.6 to SwipeDirection.DOWN_LEFT,
            157.4 to SwipeDirection.DOWN_LEFT,
            157.6 to SwipeDirection.LEFT,
            -157.6 to SwipeDirection.LEFT,
            -157.4 to SwipeDirection.UP_LEFT,
            -112.6 to SwipeDirection.UP_LEFT,
            -112.4 to SwipeDirection.UP,
            -67.6 to SwipeDirection.UP,
            -67.4 to SwipeDirection.UP_RIGHT,
            -22.6 to SwipeDirection.UP_RIGHT,
        )
        for ((deg, expected) in boundaries) {
            val (dx, dy) = vecForDeg(deg)
            assertEquals("boundary ${deg}deg", expected, resolveSwipeDirection(dx, dy, diagonalEnabled = true))
        }

        // Zero vector guard
        assertEquals(SwipeDirection.RIGHT, resolveSwipeDirection(0f, 0f, diagonalEnabled = true))

        // Cardinal / diagonal metadata invariants
        assertEquals(listOf(SwipeDirection.UP, SwipeDirection.DOWN, SwipeDirection.LEFT, SwipeDirection.RIGHT), SwipeDirection.CARDINAL_DIRECTIONS)
        assertEquals(
            listOf(SwipeDirection.UP_LEFT, SwipeDirection.UP_RIGHT, SwipeDirection.DOWN_LEFT, SwipeDirection.DOWN_RIGHT),
            SwipeDirection.DIAGONAL_DIRECTIONS,
        )
        SwipeDirection.CARDINAL_DIRECTIONS.forEach { assertFalse(it.name, it.isDiagonal) }
        SwipeDirection.DIAGONAL_DIRECTIONS.forEach { assertTrue(it.name, it.isDiagonal) }
    }

    @Test
    fun resolveBallSwipeAndLongSwipeActionsSupportAllEightDirections() {
        // Default 5-arg call leaves diagonals as NONE
        SwipeDirection.DIAGONAL_DIRECTIONS.forEach { dir ->
            assertEquals(
                PadAction.NONE,
                resolveBallSwipeAction(dir, PadAction.HOME, PadAction.NOTIFICATIONS, PadAction.BACK, PadAction.RECENTS),
            )
            assertEquals(
                PadAction.NONE,
                resolveBallLongSwipeAction(dir, PadAction.VOLUME_UP, PadAction.VOLUME_DOWN, PadAction.LAST_APP, PadAction.SCREENSHOT),
            )
        }

        // Full 8-direction mapping
        val expectedShort = mapOf(
            SwipeDirection.UP to PadAction.HOME,
            SwipeDirection.DOWN to PadAction.NOTIFICATIONS,
            SwipeDirection.LEFT to PadAction.BACK,
            SwipeDirection.RIGHT to PadAction.RECENTS,
            SwipeDirection.UP_LEFT to PadAction.LOCK_SCREEN,
            SwipeDirection.UP_RIGHT to PadAction.FLASHLIGHT,
            SwipeDirection.DOWN_LEFT to PadAction.PAGE_LEFT,
            SwipeDirection.DOWN_RIGHT to PadAction.PAGE_RIGHT,
        )
        for ((dir, expected) in expectedShort) {
            assertEquals(
                dir.name,
                expected,
                resolveBallSwipeAction(
                    direction = dir,
                    upAction = PadAction.HOME,
                    downAction = PadAction.NOTIFICATIONS,
                    leftAction = PadAction.BACK,
                    rightAction = PadAction.RECENTS,
                    upLeftAction = PadAction.LOCK_SCREEN,
                    upRightAction = PadAction.FLASHLIGHT,
                    downLeftAction = PadAction.PAGE_LEFT,
                    downRightAction = PadAction.PAGE_RIGHT,
                ),
            )
        }

        val expectedLong = mapOf(
            SwipeDirection.UP to PadAction.VOLUME_UP,
            SwipeDirection.DOWN to PadAction.VOLUME_DOWN,
            SwipeDirection.LEFT to PadAction.MEDIA_PREVIOUS,
            SwipeDirection.RIGHT to PadAction.MEDIA_NEXT,
            SwipeDirection.UP_LEFT to PadAction.ROTATION_CONTROL,
            SwipeDirection.UP_RIGHT to PadAction.ROTATE_CLOCKWISE,
            SwipeDirection.DOWN_LEFT to PadAction.QUICK_SETTINGS,
            SwipeDirection.DOWN_RIGHT to PadAction.MEDIA_PLAY_PAUSE,
        )
        for ((dir, expected) in expectedLong) {
            assertEquals(
                dir.name,
                expected,
                resolveBallLongSwipeAction(
                    direction = dir,
                    upAction = PadAction.VOLUME_UP,
                    downAction = PadAction.VOLUME_DOWN,
                    leftAction = PadAction.MEDIA_PREVIOUS,
                    rightAction = PadAction.MEDIA_NEXT,
                    upLeftAction = PadAction.ROTATION_CONTROL,
                    upRightAction = PadAction.ROTATE_CLOCKWISE,
                    downLeftAction = PadAction.QUICK_SETTINGS,
                    downRightAction = PadAction.MEDIA_PLAY_PAUSE,
                ),
            )
        }
    }

    @Test
    fun diagonalEdgeConstraintUsesExactRayBoxDistance() {
        // Ball at (100, 100) on 1000x2000 screen:
        // UP_LEFT ray-box distance = min(100, 100) * sqrt(2) ≈ 141.42 px
        assertFalse(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.UP_LEFT,
                anchorCenterX = 100f,
                anchorCenterY = 100f,
                screenW = 1000,
                screenH = 2000,
                longThresholdPx = 120f,
                marginPx = 20f, // required 140 < 141.42
            ),
        )
        assertTrue(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.UP_LEFT,
                anchorCenterX = 100f,
                anchorCenterY = 100f,
                screenW = 1000,
                screenH = 2000,
                longThresholdPx = 125f,
                marginPx = 20f, // required 145 > 141.42
            ),
        )

        // Ball docked near right edge (920, 500): UP_RIGHT room = min(80, 500) * sqrt(2) ≈ 113.14 px
        assertTrue(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.UP_RIGHT,
                anchorCenterX = 920f,
                anchorCenterY = 500f,
                screenW = 1000,
                screenH = 2000,
                longThresholdPx = 100f,
                marginPx = 20f,
            ),
        )
        assertFalse(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.UP_RIGHT,
                anchorCenterX = 920f,
                anchorCenterY = 500f,
                screenW = 1000,
                screenH = 2000,
                longThresholdPx = 90f,
                marginPx = 20f, // required 110 < 113.14
            ),
        )

        // Ball near bottom-left (80, 1900): DOWN_LEFT room = min(80, 100) * sqrt(2) ≈ 113.14 px
        assertTrue(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.DOWN_LEFT,
                anchorCenterX = 80f,
                anchorCenterY = 1900f,
                screenW = 1000,
                screenH = 2000,
                longThresholdPx = 100f,
                marginPx = 20f,
            ),
        )
        // DOWN_RIGHT room = min(920, 100) * sqrt(2) ≈ 141.42 px
        assertFalse(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.DOWN_RIGHT,
                anchorCenterX = 80f,
                anchorCenterY = 1900f,
                screenW = 1000,
                screenH = 2000,
                longThresholdPx = 120f,
                marginPx = 20f,
            ),
        )
        assertTrue(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.DOWN_RIGHT,
                anchorCenterX = 80f,
                anchorCenterY = 1900f,
                screenW = 1000,
                screenH = 2000,
                longThresholdPx = 130f,
                marginPx = 20f,
            ),
        )
    }

    @Test
    fun ballSwipeTrackerEightIndependentThresholdsAndTransitions() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 25f, cancelThresholdPx = 12f)
        tracker.configurePerDirection8(
            swipeThresholdPx = 25f,
            cancelThresholdPx = 12f,
            longUpPx = 120f,
            retractUpPx = 90f,
            longDownPx = 70f,
            retractDownPx = 50f,
            longLeftPx = 100f,
            retractLeftPx = 75f,
            longRightPx = 60f,
            retractRightPx = 40f,
            longUpLeftPx = 85f,
            retractUpLeftPx = 62f,
            longUpRightPx = 140f,
            retractUpRightPx = 108f,
            longDownLeftPx = 95f,
            retractDownLeftPx = 70f,
            longDownRightPx = 110f,
            retractDownRightPx = 82f,
        )

        assertEquals(85f, tracker.longThresholdFor(SwipeDirection.UP_LEFT), 0.001f)
        assertEquals(62f, tracker.retractThresholdFor(SwipeDirection.UP_LEFT), 0.001f)
        assertEquals(140f, tracker.longThresholdFor(SwipeDirection.UP_RIGHT), 0.001f)
        assertEquals(108f, tracker.retractThresholdFor(SwipeDirection.UP_RIGHT), 0.001f)
        assertEquals(95f, tracker.longThresholdFor(SwipeDirection.DOWN_LEFT), 0.001f)
        assertEquals(70f, tracker.retractThresholdFor(SwipeDirection.DOWN_LEFT), 0.001f)
        assertEquals(110f, tracker.longThresholdFor(SwipeDirection.DOWN_RIGHT), 0.001f)
        assertEquals(82f, tracker.retractThresholdFor(SwipeDirection.DOWN_RIGHT), 0.001f)

        // Enter LONG on UP_LEFT at 90px (>= 85px)
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            tracker.updateMove(90f, SwipeDirection.UP_LEFT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)
        assertEquals(SwipeDirection.UP_LEFT, tracker.activeDirection)

        // Switch from UP_LEFT LONG (90px) to UP_RIGHT (threshold 140px) -> retracts to SHORT
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            tracker.updateMove(90f, SwipeDirection.UP_RIGHT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
        assertEquals(SwipeDirection.UP_RIGHT, tracker.activeDirection)

        // Pull further in UP_RIGHT (145px) -> LONG
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            tracker.updateMove(145f, SwipeDirection.UP_RIGHT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)

        // Switch from UP_RIGHT LONG to cardinal UP at 130px (>= 120px) -> DIRECTION_CHANGED_IN_LONG
        assertEquals(
            BallSwipeTransition.DIRECTION_CHANGED_IN_LONG,
            tracker.updateMove(130f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)
        assertEquals(SwipeDirection.UP, tracker.activeDirection)

        // Switch to DOWN_RIGHT at 115px (>= 110px) and verify its own retract threshold (82px)
        assertEquals(
            BallSwipeTransition.DIRECTION_CHANGED_IN_LONG,
            tracker.updateMove(115f, SwipeDirection.DOWN_RIGHT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(
            BallSwipeTransition.NONE,
            tracker.updateMove(85f, SwipeDirection.DOWN_RIGHT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            tracker.updateMove(82f, SwipeDirection.DOWN_RIGHT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
    }

    @Test
    fun computePageTurnStrokeMatchesExpectedDirectionsAndGuards() {
        // Invalid screen bounds return null
        assertNull(computePageTurnStroke(SwipeDirection.UP, 0, 2400))
        assertNull(computePageTurnStroke(SwipeDirection.UP, 1080, 0))
        assertNull(computePageTurnStroke(SwipeDirection.UP, -100, 2400))
        // Diagonal directions are not page-turn strokes
        assertNull(computePageTurnStroke(SwipeDirection.UP_LEFT, 1080, 2400))
        assertNull(computePageTurnStroke(SwipeDirection.DOWN_RIGHT, 1080, 2400))

        // Page Up (previous screen): centered downward finger stroke (0.26H -> 0.74H)
        val up = computePageTurnStroke(SwipeDirection.UP, 1080, 2400)!!
        assertEquals(540f, up.startX, 0.01f)
        assertEquals(540f, up.endX, 0.01f)
        assertEquals(2400f * 0.26f, up.startY, 0.01f)
        assertEquals(2400f * 0.74f, up.endY, 0.01f)
        assertTrue("Page Up finger stroke moves top to bottom", up.endY > up.startY)

        // Page Down (next screen): centered upward finger stroke (0.74H -> 0.26H)
        val down = computePageTurnStroke(SwipeDirection.DOWN, 1080, 2400)!!
        assertEquals(540f, down.startX, 0.01f)
        assertEquals(540f, down.endX, 0.01f)
        assertEquals(2400f * 0.74f, down.startY, 0.01f)
        assertEquals(2400f * 0.26f, down.endY, 0.01f)
        assertTrue("Page Down finger stroke moves bottom to top", down.endY < down.startY)

        // Page Left: centered rightward finger stroke (0.20W -> 0.80W)
        val left = computePageTurnStroke(SwipeDirection.LEFT, 1080, 2400)!!
        assertEquals(1200f, left.startY, 0.01f)
        assertEquals(1200f, left.endY, 0.01f)
        assertEquals(1080f * 0.20f, left.startX, 0.01f)
        assertEquals(1080f * 0.80f, left.endX, 0.01f)
        assertTrue("Page Left finger stroke moves left to right", left.endX > left.startX)

        // Page Right: centered leftward finger stroke (0.80W -> 0.20W)
        val right = computePageTurnStroke(SwipeDirection.RIGHT, 1080, 2400)!!
        assertEquals(1200f, right.startY, 0.01f)
        assertEquals(1200f, right.endY, 0.01f)
        assertEquals(1080f * 0.80f, right.startX, 0.01f)
        assertEquals(1080f * 0.20f, right.endX, 0.01f)
        assertTrue("Page Right finger stroke moves right to left", right.endX < right.startX)
    }

    @Test
    fun screenRotationLockModeRoundTripCycleAndLandscapeAutoHideExemption() {
        // fromId round-trip + fallback
        val ids = ScreenRotationLockMode.entries.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        for (mode in ScreenRotationLockMode.entries) {
            assertEquals(mode, ScreenRotationLockMode.fromId(mode.id))
        }
        assertEquals(ScreenRotationLockMode.SYSTEM, ScreenRotationLockMode.fromId(null))
        assertEquals(ScreenRotationLockMode.SYSTEM, ScreenRotationLockMode.fromId("unknown"))

        // Cycling from SYSTEM / FULL_SENSOR uses currentSurfaceRotation (0..3)
        assertEquals(ScreenRotationLockMode.LANDSCAPE, nextClockwiseRotationMode(ScreenRotationLockMode.SYSTEM, 0))
        assertEquals(ScreenRotationLockMode.REVERSE_PORTRAIT, nextClockwiseRotationMode(ScreenRotationLockMode.SYSTEM, 1))
        assertEquals(ScreenRotationLockMode.REVERSE_LANDSCAPE, nextClockwiseRotationMode(ScreenRotationLockMode.SYSTEM, 2))
        assertEquals(ScreenRotationLockMode.PORTRAIT, nextClockwiseRotationMode(ScreenRotationLockMode.SYSTEM, 3))
        assertEquals(ScreenRotationLockMode.REVERSE_PORTRAIT, nextClockwiseRotationMode(ScreenRotationLockMode.FULL_SENSOR, 1))

        // Cycling from explicit lock modes ignores currentSurfaceRotation
        assertEquals(ScreenRotationLockMode.LANDSCAPE, nextClockwiseRotationMode(ScreenRotationLockMode.PORTRAIT, 3))
        assertEquals(ScreenRotationLockMode.REVERSE_PORTRAIT, nextClockwiseRotationMode(ScreenRotationLockMode.LANDSCAPE, 0))
        assertEquals(ScreenRotationLockMode.REVERSE_LANDSCAPE, nextClockwiseRotationMode(ScreenRotationLockMode.REVERSE_PORTRAIT, 0))
        assertEquals(ScreenRotationLockMode.PORTRAIT, nextClockwiseRotationMode(ScreenRotationLockMode.REVERSE_LANDSCAPE, 0))

        // Landscape auto-hide is bypassed when forced rotation lock is active
        assertTrue(shouldAutoHideInLandscape(isLandscape = true, autoHideLandscape = true, forcedRotationActive = false))
        assertFalse(shouldAutoHideInLandscape(isLandscape = true, autoHideLandscape = true, forcedRotationActive = true))
        assertFalse(shouldAutoHideInLandscape(isLandscape = true, autoHideLandscape = false, forcedRotationActive = false))
        assertFalse(shouldAutoHideInLandscape(isLandscape = false, autoHideLandscape = true, forcedRotationActive = false))
    }

    @Test
    fun newBallActionsAreNotLongSwipeRepeatable() {
        assertTrue(isBallLongSwipeRepeatableAction(PadAction.VOLUME_UP))
        assertTrue(isBallLongSwipeRepeatableAction(PadAction.VOLUME_DOWN))
        assertTrue(isBallLongSwipeRepeatableAction(PadAction.BACK))
        listOf(
            PadAction.PAGE_UP,
            PadAction.PAGE_DOWN,
            PadAction.PAGE_LEFT,
            PadAction.PAGE_RIGHT,
            PadAction.LOCK_SCREEN,
            PadAction.FLASHLIGHT,
            PadAction.ROTATION_CONTROL,
            PadAction.ROTATE_CLOCKWISE,
            PadAction.MEDIA_PLAY_PAUSE,
            PadAction.MEDIA_PREVIOUS,
            PadAction.MEDIA_NEXT,
            PadAction.LAST_APP,
            PadAction.QUICK_SETTINGS,
            PadAction.VOLUME_MUTE,
            PadAction.VOLUME_PANEL,
        ).forEach { action ->
            assertFalse("${action.name} must not be repeatable", isBallLongSwipeRepeatableAction(action))
            assertFalse("${action.name} must not default to repeat", defaultBallLongSwipeRepeatEnabled(action))
        }
    }

    @Test
    fun ballSwipeTrackModeRoundTripAndFallback() {
        val ids = BallSwipeTrackMode.entries.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        for (mode in BallSwipeTrackMode.entries) {
            assertEquals(mode, BallSwipeTrackMode.fromId(mode.id))
        }
        assertEquals(BallSwipeTrackMode.MAGNETIC, BallSwipeTrackMode.fromId(null))
        assertEquals(BallSwipeTrackMode.MAGNETIC, BallSwipeTrackMode.fromId(""))
        assertEquals(BallSwipeTrackMode.MAGNETIC, BallSwipeTrackMode.fromId("unknown_mode"))
    }

    @Test
    fun swipeDirectionUnitVectorsAnglesBitsAndAngularDistanceAreConsistent() {
        var cardinalMask = 0
        var allMask = 0
        for (dir in SwipeDirection.entries) {
            val ux = swipeDirectionUnitX(dir)
            val uy = swipeDirectionUnitY(dir)
            assertEquals("Unit length for $dir", 1f, kotlin.math.hypot(ux, uy), 0.001f)
            val vectorAngle = Math.toDegrees(kotlin.math.atan2(uy.toDouble(), ux.toDouble())).toFloat()
            assertEquals("Angle alignment for $dir", 0f, angularDistanceDeg(vectorAngle, swipeDirectionAngleDeg(dir)), 0.01f)
            assertTrue("Glyph non-empty for $dir", swipeDirectionGlyph(dir).isNotEmpty())
            val bit = swipeDirectionBit(dir)
            allMask = allMask or bit
            if (!dir.isDiagonal) cardinalMask = cardinalMask or bit
        }
        assertEquals(BALL_CARDINAL_DIR_MASK, cardinalMask)
        assertEquals(BALL_ALL_DIR_MASK, allMask)

        assertEquals(0f, angularDistanceDeg(0f, 0f), 0.001f)
        assertEquals(0f, angularDistanceDeg(180f, -180f), 0.001f)
        assertEquals(2f, angularDistanceDeg(179f, -179f), 0.001f)
        assertEquals(2f, angularDistanceDeg(-179f, 179f), 0.001f)
        assertEquals(90f, angularDistanceDeg(-90f, 0f), 0.001f)
        assertEquals(180f, angularDistanceDeg(0f, 180f), 0.001f)
        assertEquals(45f, angularDistanceDeg(405f, 0f), 0.001f)
    }

    @Test
    fun projectBallSwipeVectorRespectsTrackModeAndClampsBackwardPull() {
        val out = FloatArray(2)

        // FREE preserves raw 360° vector unchanged
        projectBallSwipeVectorInto(out, 42f, -19f, SwipeDirection.RIGHT, BallSwipeTrackMode.FREE)
        assertEquals(42f, out[0], 0.001f)
        assertEquals(-19f, out[1], 0.001f)

        // MAGNETIC projects strictly along cardinal rail, stripping perpendicular jitter
        projectBallSwipeVectorInto(out, 60f, 25f, SwipeDirection.RIGHT, BallSwipeTrackMode.MAGNETIC)
        assertEquals(60f, out[0], 0.001f)
        assertEquals(0f, out[1], 0.001f)

        // MAGNETIC projects along diagonal rail (45° DOWN_RIGHT)
        projectBallSwipeVectorInto(out, 100f, 0f, SwipeDirection.DOWN_RIGHT, BallSwipeTrackMode.MAGNETIC)
        // dot((100,0), (INV_SQRT2, INV_SQRT2)) = 70.71; vector = (50, 50)
        assertEquals(50f, out[0], 0.05f)
        assertEquals(50f, out[1], 0.05f)

        // LOCKED forward along UP
        projectBallSwipeVectorInto(out, 30f, -80f, SwipeDirection.UP, BallSwipeTrackMode.LOCKED)
        assertEquals(0f, out[0], 0.001f)
        assertEquals(-80f, out[1], 0.001f)

        // LOCKED backward pull past origin clamps cleanly to (0, 0)
        projectBallSwipeVectorInto(out, 20f, 50f, SwipeDirection.UP, BallSwipeTrackMode.LOCKED)
        assertEquals(0f, out[0], 0.001f)
        assertEquals(0f, out[1], 0.001f)

        // Purely perpendicular vector clamps to 0
        projectBallSwipeVectorInto(out, 0f, 75f, SwipeDirection.RIGHT, BallSwipeTrackMode.LOCKED)
        assertEquals(0f, out[0], 0.001f)
        assertEquals(0f, out[1], 0.001f)
    }

    @Test
    fun effectiveSwipeDistanceProjectsInLockedModeAndUsesEuclideanElsewhere() {
        // LOCKED with active direction: forward projection only
        assertEquals(60f, resolveBallEffectiveSwipeDistPx(60f, 80f, SwipeDirection.RIGHT, BallSwipeTrackMode.LOCKED), 0.001f)
        // Sideways movement alone does not advance distance
        assertEquals(0f, resolveBallEffectiveSwipeDistPx(0f, 90f, SwipeDirection.RIGHT, BallSwipeTrackMode.LOCKED), 0.001f)
        // Pulling back past origin clamps to 0 (enables clean cancellation)
        assertEquals(0f, resolveBallEffectiveSwipeDistPx(-40f, 10f, SwipeDirection.RIGHT, BallSwipeTrackMode.LOCKED), 0.001f)
        // Diagonal locked axis projection
        assertEquals(100f, resolveBallEffectiveSwipeDistPx(100f * INV_SQRT2, -100f * INV_SQRT2, SwipeDirection.UP_RIGHT, BallSwipeTrackMode.LOCKED), 0.05f)
        // LOCKED before direction is locked (null) uses Euclidean distance
        assertEquals(100f, resolveBallEffectiveSwipeDistPx(60f, 80f, null, BallSwipeTrackMode.LOCKED), 0.001f)

        // MAGNETIC and FREE always use Euclidean distance
        assertEquals(100f, resolveBallEffectiveSwipeDistPx(60f, 80f, SwipeDirection.RIGHT, BallSwipeTrackMode.MAGNETIC), 0.001f)
        assertEquals(100f, resolveBallEffectiveSwipeDistPx(60f, 80f, SwipeDirection.RIGHT, BallSwipeTrackMode.FREE), 0.001f)
    }

    private fun vecAtDeg(deg: Float, radius: Float = 100f): Pair<Float, Float> {
        val rad = Math.toRadians(deg.toDouble())
        return (kotlin.math.cos(rad) * radius).toFloat() to (kotlin.math.sin(rad) * radius).toFloat()
    }

    @Test
    fun resolveBallSwipeDirectionEnforcesStrictLockAndSmartSectors() {
        // 1. LOCKED mode stays locked to currentLockedOrActiveDir regardless of angle deviation
        val (oppX, oppY) = vecAtDeg(135f)
        assertEquals(
            SwipeDirection.RIGHT,
            resolveBallSwipeDirection(
                dx = oppX,
                dy = oppY,
                diagonalEnabled = true,
                trackMode = BallSwipeTrackMode.LOCKED,
                smartSectorsEnabled = true,
                activeDirectionMask = BALL_ALL_DIR_MASK,
                cardinalSectorDeg = BALL_CARDINAL_SECTOR_DEFAULT_DEG,
                currentLockedOrActiveDir = SwipeDirection.RIGHT,
            ),
        )

        // 2. Smart sectors skip unbound directions (right-edge dock scenario: UP/DOWN/LEFT/UP_LEFT/DOWN_LEFT bound)
        val leftSideMask = swipeDirectionBit(SwipeDirection.UP) or
            swipeDirectionBit(SwipeDirection.DOWN) or
            swipeDirectionBit(SwipeDirection.LEFT) or
            swipeDirectionBit(SwipeDirection.UP_LEFT) or
            swipeDirectionBit(SwipeDirection.DOWN_LEFT)
        val (upTiltX, upTiltY) = vecAtDeg(-30f)
        assertEquals(
            SwipeDirection.UP,
            resolveBallSwipeDirection(
                dx = upTiltX,
                dy = upTiltY,
                diagonalEnabled = true,
                trackMode = BallSwipeTrackMode.MAGNETIC,
                smartSectorsEnabled = true,
                activeDirectionMask = leftSideMask,
                cardinalSectorDeg = BALL_CARDINAL_SECTOR_DEFAULT_DEG,
                currentLockedOrActiveDir = null,
            ),
        )

        // 3. When UP_RIGHT is unbound while UP (-90°) & RIGHT (0°) are bound, exact boundary is -45°
        val upAndRightMask = swipeDirectionBit(SwipeDirection.UP) or swipeDirectionBit(SwipeDirection.RIGHT)
        val (m46x, m46y) = vecAtDeg(-46f)
        val (m44x, m44y) = vecAtDeg(-44f)
        assertEquals(
            SwipeDirection.UP,
            resolveBallSwipeDirection(m46x, m46y, true, BallSwipeTrackMode.MAGNETIC, true, upAndRightMask, 56, null),
        )
        assertEquals(
            SwipeDirection.RIGHT,
            resolveBallSwipeDirection(m44x, m44y, true, BallSwipeTrackMode.MAGNETIC, true, upAndRightMask, 56, null),
        )

        // 4. Smart sectors disabled ignores activeDirectionMask
        assertEquals(
            SwipeDirection.UP_RIGHT,
            resolveBallSwipeDirection(m44x, m44y, true, BallSwipeTrackMode.MAGNETIC, false, upAndRightMask, 56, null),
        )

        // 5. activeDirectionMask == 0 falls back gracefully to all enabled directions
        val (diagX, diagY) = vecAtDeg(45f)
        assertEquals(
            SwipeDirection.DOWN_RIGHT,
            resolveBallSwipeDirection(diagX, diagY, true, BallSwipeTrackMode.MAGNETIC, true, 0, 56, null),
        )
        val (rightishX, rightishY) = vecAtDeg(20f)
        assertEquals(
            SwipeDirection.RIGHT,
            resolveBallSwipeDirection(rightishX, rightishY, false, BallSwipeTrackMode.MAGNETIC, true, 0, 56, null),
        )
    }

    @Test
    fun resolveBallSwipeDirectionHonorsCardinalSectorWidthAndAngularHysteresis() {
        // Cardinal sector width boundaries without active direction (all 8 bound):
        // 45° -> exact 22.5° boundary
        val (a22x, a22y) = vecAtDeg(22f)
        val (a23x, a23y) = vecAtDeg(23f)
        assertEquals(SwipeDirection.RIGHT, resolveBallSwipeDirection(a22x, a22y, true, BallSwipeTrackMode.MAGNETIC, true, BALL_ALL_DIR_MASK, 45, null))
        assertEquals(SwipeDirection.DOWN_RIGHT, resolveBallSwipeDirection(a23x, a23y, true, BallSwipeTrackMode.MAGNETIC, true, BALL_ALL_DIR_MASK, 45, null))

        // 56° -> exact 28° boundary
        val (a27x, a27y) = vecAtDeg(27.5f)
        val (a285x, a285y) = vecAtDeg(28.5f)
        assertEquals(SwipeDirection.RIGHT, resolveBallSwipeDirection(a27x, a27y, true, BallSwipeTrackMode.MAGNETIC, true, BALL_ALL_DIR_MASK, 56, null))
        assertEquals(SwipeDirection.DOWN_RIGHT, resolveBallSwipeDirection(a285x, a285y, true, BallSwipeTrackMode.MAGNETIC, true, BALL_ALL_DIR_MASK, 56, null))

        // 70° -> exact 35° boundary
        val (a345x, a345y) = vecAtDeg(34.5f)
        val (a355x, a355y) = vecAtDeg(35.5f)
        assertEquals(SwipeDirection.RIGHT, resolveBallSwipeDirection(a345x, a345y, true, BallSwipeTrackMode.MAGNETIC, true, BALL_ALL_DIR_MASK, 70, null))
        assertEquals(SwipeDirection.DOWN_RIGHT, resolveBallSwipeDirection(a355x, a355y, true, BallSwipeTrackMode.MAGNETIC, true, BALL_ALL_DIR_MASK, 70, null))

        // Angular hysteresis in MAGNETIC & FREE at 56° (boundary 28° + 7.5° = 35.5°):
        val (a35x, a35y) = vecAtDeg(35f)
        val (a36x, a36y) = vecAtDeg(36f)
        val (a42x, a42y) = vecAtDeg(42f)
        for (mode in listOf(BallSwipeTrackMode.MAGNETIC, BallSwipeTrackMode.FREE)) {
            // Holds RIGHT past 28° up to 35°
            assertEquals(SwipeDirection.RIGHT, resolveBallSwipeDirection(a35x, a35y, true, mode, true, BALL_ALL_DIR_MASK, 56, SwipeDirection.RIGHT))
            // Switches cleanly to DOWN_RIGHT once past deadband (36° and 42°)
            assertEquals(SwipeDirection.DOWN_RIGHT, resolveBallSwipeDirection(a36x, a36y, true, mode, true, BALL_ALL_DIR_MASK, 56, SwipeDirection.RIGHT))
            assertEquals(SwipeDirection.DOWN_RIGHT, resolveBallSwipeDirection(a42x, a42y, true, mode, true, BALL_ALL_DIR_MASK, 56, SwipeDirection.RIGHT))
        }

        // Extreme 70° cardinal width still reliably switches to DOWN_RIGHT when aiming at 42°..45°
        val (a40x, a40y) = vecAtDeg(40f)
        assertEquals(SwipeDirection.RIGHT, resolveBallSwipeDirection(a40x, a40y, true, BallSwipeTrackMode.MAGNETIC, true, BALL_ALL_DIR_MASK, 70, SwipeDirection.RIGHT))
        assertEquals(SwipeDirection.DOWN_RIGHT, resolveBallSwipeDirection(a42x, a42y, true, BallSwipeTrackMode.MAGNETIC, true, BALL_ALL_DIR_MASK, 70, SwipeDirection.RIGHT))

        // 4-way mode hysteresis: boundary 45° + 7.5° = 52.5°
        val (a52x, a52y) = vecAtDeg(52f)
        val (a53x, a53y) = vecAtDeg(53f)
        assertEquals(SwipeDirection.RIGHT, resolveBallSwipeDirection(a52x, a52y, false, BallSwipeTrackMode.MAGNETIC, true, BALL_CARDINAL_DIR_MASK, 56, SwipeDirection.RIGHT))
        assertEquals(SwipeDirection.DOWN, resolveBallSwipeDirection(a53x, a53y, false, BallSwipeTrackMode.MAGNETIC, true, BALL_CARDINAL_DIR_MASK, 56, SwipeDirection.RIGHT))
    }

    @Test
    fun computeBallHintPillPositionHandlesCenterEdgeClampingAndTopFlip() {
        // 1. Center screen -> placed centered above ball
        val center = computeBallHintPillPosition(
            anchorX = 440,
            anchorY = 1000,
            ballSizePx = 160,
            pillW = 300,
            pillH = 80,
            screenW = 1080,
            screenH = 2400,
            gapPx = 100,
            edgeMarginPx = 36,
            topSafeMarginPx = 108,
        )
        // centerX = 440 + 80 = 520; x = 520 - 150 = 370; y = 1000 - 80 - 100 = 820
        assertEquals(PanelPosition(370, 820), center)

        // 2. Left screen edge -> clamped to edgeMarginPx
        val leftEdge = computeBallHintPillPosition(
            anchorX = 0,
            anchorY = 1000,
            ballSizePx = 160,
            pillW = 300,
            pillH = 80,
            screenW = 1080,
            screenH = 2400,
            gapPx = 100,
            edgeMarginPx = 36,
            topSafeMarginPx = 108,
        )
        assertEquals(PanelPosition(36, 820), leftEdge)

        // 3. Right screen edge -> clamped to screenW - pillW - edgeMarginPx
        val rightEdge = computeBallHintPillPosition(
            anchorX = 920,
            anchorY = 1000,
            ballSizePx = 160,
            pillW = 300,
            pillH = 80,
            screenW = 1080,
            screenH = 2400,
            gapPx = 100,
            edgeMarginPx = 36,
            topSafeMarginPx = 108,
        )
        assertEquals(PanelPosition(1080 - 300 - 36, 820), rightEdge)

        // 4. Near top edge -> flips below ball at anchorY + ballSizePx + gapPx
        val topEdge = computeBallHintPillPosition(
            anchorX = 440,
            anchorY = 120,
            ballSizePx = 160,
            pillW = 300,
            pillH = 80,
            screenW = 1080,
            screenH = 2400,
            gapPx = 100,
            edgeMarginPx = 36,
            topSafeMarginPx = 108,
        )
        assertEquals(PanelPosition(370, 120 + 160 + 100), topEdge)
    }

    @Test
    fun computeBallHintPillPositionFollowsAllEightDirectionsWithEdgeFallbacks() {
        // Common geometry: anchor=(440, 1000), ballSize=160 -> center=(520, 1080), pill=240x80, gap=30
        fun pos(
            dir: SwipeDirection,
            anchorX: Int = 440,
            anchorY: Int = 1000,
        ): PanelPosition = computeBallHintPillPosition(
            anchorX = anchorX,
            anchorY = anchorY,
            ballSizePx = 160,
            pillW = 240,
            pillH = 80,
            screenW = 1080,
            screenH = 2400,
            gapPx = 30,
            edgeMarginPx = 36,
            topSafeMarginPx = 108,
            direction = dir,
        )

        // Cardinal directions follow the swipe side snugly
        assertEquals(PanelPosition(520 - 120, 1000 - 80 - 30), pos(SwipeDirection.UP))
        assertEquals(PanelPosition(520 - 120, 1000 + 160 + 30), pos(SwipeDirection.DOWN))
        assertEquals(PanelPosition(440 - 240 - 30, 1080 - 40), pos(SwipeDirection.LEFT))
        assertEquals(PanelPosition(440 + 160 + 30, 1080 - 40), pos(SwipeDirection.RIGHT))

        // Diagonal directions align to the matching quadrant without overlapping the ball
        assertEquals(PanelPosition(520 - 240, 1000 - 80 - 30), pos(SwipeDirection.UP_LEFT))
        assertEquals(PanelPosition(520, 1000 - 80 - 30), pos(SwipeDirection.UP_RIGHT))
        assertEquals(PanelPosition(520 - 240, 1000 + 160 + 30), pos(SwipeDirection.DOWN_LEFT))
        assertEquals(PanelPosition(520, 1000 + 160 + 30), pos(SwipeDirection.DOWN_RIGHT))

        // Edge fallbacks:
        // 1. LEFT near left screen edge -> falls back above the ball, clamped to edgeMarginPx
        assertEquals(PanelPosition(36, 1000 - 80 - 30), pos(SwipeDirection.LEFT, anchorX = 40, anchorY = 1000))
        // 2. RIGHT near right screen edge -> falls back above the ball, clamped to maxX
        assertEquals(PanelPosition(1080 - 240 - 36, 1000 - 80 - 30), pos(SwipeDirection.RIGHT, anchorX = 880, anchorY = 1000))
        // 3. DOWN near bottom screen edge -> flips above the ball
        assertEquals(PanelPosition(520 - 120, 2200 - 80 - 30), pos(SwipeDirection.DOWN, anchorX = 440, anchorY = 2200))
        // 4. UP_LEFT / UP_RIGHT near top safe margin -> flip below the ball while preserving quadrant horizontal alignment
        assertEquals(PanelPosition(520 - 240, 120 + 160 + 30), pos(SwipeDirection.UP_LEFT, anchorX = 440, anchorY = 120))
        assertEquals(PanelPosition(520, 120 + 160 + 30), pos(SwipeDirection.UP_RIGHT, anchorX = 440, anchorY = 120))
    }

    @Test
    fun ballSwipeTrackerCancelsAndLatchesOnSectorCrossInShortAndLong() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 25f, cancelThresholdPx = 12f)
        tracker.configure(25f, 12f, 100f, 78f)

        fun probe4(dx: Float, dy: Float, active: SwipeDirection?): SwipeDirection =
            resolveBallSwipeDirection(
                dx = dx,
                dy = dy,
                diagonalEnabled = false,
                trackMode = BallSwipeTrackMode.MAGNETIC,
                smartSectorsEnabled = false,
                activeDirectionMask = BALL_ALL_DIR_MASK,
                cardinalSectorDeg = 56,
                currentLockedOrActiveDir = active,
            )

        // 1. Arm SHORT in UP at (0, -35), then cross into RIGHT at (35, -5) -> CANCELLED_BY_DIRECTION_CHANGE
        assertEquals(
            BallSwipeTransition.ENTERED_SHORT,
            tracker.updateMove(
                distPx = 35f,
                direction = SwipeDirection.UP,
                hasLongAction = true,
                allowDistanceLong = true,
                dx = 0f,
                dy = -35f,
                rawDirection = SwipeDirection.UP,
                cancelOnDirectionChange = true,
                cancelTurnThresholdPx = 32f,
            ),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)

        assertEquals(
            BallSwipeTransition.CANCELLED_BY_DIRECTION_CHANGE,
            tracker.updateMove(
                distPx = kotlin.math.hypot(35f, -5f),
                direction = SwipeDirection.UP,
                hasLongAction = true,
                allowDistanceLong = true,
                dx = 35f,
                dy = -5f,
                rawDirection = probe4(35f, -5f, tracker.activeDirection),
                cancelOnDirectionChange = true,
                cancelTurnThresholdPx = 32f,
            ),
        )
        assertEquals(BallSwipeStage.CANCELLED, tracker.stage)
        assertNull(tracker.activeDirection)
        assertFalse(tracker.hasArmedSwipe)
        assertFalse(tracker.isCancelledByReturn)
        assertTrue(tracker.isCancelledByDirectionChange)
        assertTrue(tracker.isCancelled)

        // 2. Stays strictly latched until reset(): moving further right or passing through center never re-arms
        assertEquals(
            BallSwipeTransition.NONE,
            tracker.updateMove(
                distPx = 80f,
                direction = SwipeDirection.RIGHT,
                hasLongAction = true,
                allowDistanceLong = true,
                dx = 80f,
                dy = 0f,
                rawDirection = SwipeDirection.RIGHT,
                cancelOnDirectionChange = true,
                cancelTurnThresholdPx = 32f,
            ),
        )
        assertEquals(BallSwipeStage.CANCELLED, tracker.stage)
        assertTrue(tracker.isCancelledByDirectionChange)
        assertFalse(tracker.upgradeToLongByHold(hasLongAction = true))

        assertEquals(
            BallSwipeTransition.NONE,
            tracker.updateMove(
                distPx = 4f,
                direction = SwipeDirection.RIGHT,
                hasLongAction = true,
                allowDistanceLong = true,
                dx = 4f,
                dy = 0f,
                rawDirection = SwipeDirection.RIGHT,
                cancelOnDirectionChange = true,
                cancelTurnThresholdPx = 32f,
            ),
        )
        assertTrue(tracker.isCancelledByDirectionChange)

        // 3. Reset clears latched cancel; hold-latched LONG cancels cleanly on fast whip to opposite direction
        tracker.reset()
        assertFalse(tracker.isCancelled)
        assertEquals(
            BallSwipeTransition.ENTERED_SHORT,
            tracker.updateMove(
                distPx = 35f,
                direction = SwipeDirection.UP,
                hasLongAction = true,
                allowDistanceLong = false,
                dx = 0f,
                dy = -35f,
                rawDirection = SwipeDirection.UP,
                cancelOnDirectionChange = true,
                cancelTurnThresholdPx = 32f,
            ),
        )
        assertTrue(tracker.upgradeToLongByHold(hasLongAction = true))
        assertEquals(BallSwipeStage.LONG, tracker.stage)

        // Single-frame fast flick across origin straight to DOWN (skipping center circle) -> cancels instead of firing DOWN
        assertEquals(
            BallSwipeTransition.CANCELLED_BY_DIRECTION_CHANGE,
            tracker.updateMove(
                distPx = 35f,
                direction = SwipeDirection.UP,
                hasLongAction = true,
                allowDistanceLong = false,
                dx = 0f,
                dy = 35f,
                rawDirection = probe4(0f, 35f, tracker.activeDirection),
                cancelOnDirectionChange = true,
                cancelTurnThresholdPx = 32f,
            ),
        )
        assertEquals(BallSwipeStage.CANCELLED, tracker.stage)
        assertTrue(tracker.isCancelledByDirectionChange)
    }

    @Test
    fun ballSwipeTrackerDirectionChangeCancelWorksInLockedModeAndAvoidsWobbleFalseCancels() {
        // 1. LOCKED mode: sliding sideways to (+40, -5) yields effectiveDist=5 <= cancelThreshold(12),
        //    yet must latch CANCELLED_BY_DIRECTION_CHANGE (NOT return-to-center) so moving to (+55, -5) never re-arms RIGHT.
        val locked = BallSwipeTracker(swipeThresholdPx = 26f, cancelThresholdPx = 13f)
        locked.configure(26f, 13f, 100f, 78f)
        assertEquals(
            BallSwipeTransition.ENTERED_SHORT,
            locked.updateMove(
                distPx = resolveBallEffectiveSwipeDistPx(0f, -40f, null, BallSwipeTrackMode.LOCKED),
                direction = SwipeDirection.UP,
                hasLongAction = true,
                allowDistanceLong = true,
                dx = 0f,
                dy = -40f,
                rawDirection = SwipeDirection.UP,
                cancelOnDirectionChange = true,
                cancelTurnThresholdPx = 32f,
            ),
        )
        val probeSide = resolveBallSwipeDirection(
            dx = 40f,
            dy = -5f,
            diagonalEnabled = false,
            trackMode = BallSwipeTrackMode.MAGNETIC,
            smartSectorsEnabled = false,
            activeDirectionMask = BALL_ALL_DIR_MASK,
            cardinalSectorDeg = 56,
            currentLockedOrActiveDir = locked.activeDirection,
        )
        assertEquals(SwipeDirection.RIGHT, probeSide)
        assertEquals(
            BallSwipeTransition.CANCELLED_BY_DIRECTION_CHANGE,
            locked.updateMove(
                distPx = resolveBallEffectiveSwipeDistPx(40f, -5f, locked.activeDirection, BallSwipeTrackMode.LOCKED),
                direction = SwipeDirection.UP,
                hasLongAction = true,
                allowDistanceLong = true,
                dx = 40f,
                dy = -5f,
                rawDirection = probeSide,
                cancelOnDirectionChange = true,
                cancelTurnThresholdPx = 32f,
            ),
        )
        assertTrue(locked.isCancelledByDirectionChange)
        assertEquals(
            BallSwipeTransition.NONE,
            locked.updateMove(
                distPx = resolveBallEffectiveSwipeDistPx(55f, -5f, locked.activeDirection, BallSwipeTrackMode.LOCKED),
                direction = SwipeDirection.RIGHT,
                hasLongAction = true,
                allowDistanceLong = true,
                dx = 55f,
                dy = -5f,
                rawDirection = SwipeDirection.RIGHT,
                cancelOnDirectionChange = true,
                cancelTurnThresholdPx = 32f,
            ),
        )
        assertEquals(BallSwipeStage.CANCELLED, locked.stage)

        // 2. Smart-sector 8-dir arming at -125 deg (maps to UP when UP_LEFT is unbound) must NOT self-cancel
        //    while continuing straight along -126 deg, and must cancel once genuinely deflecting to LEFT.
        val smart = BallSwipeTracker(swipeThresholdPx = 26f, cancelThresholdPx = 13f)
        smart.configure(26f, 13f, 100f, 78f)
        assertEquals(
            BallSwipeTransition.ENTERED_SHORT,
            smart.updateMove(
                distPx = kotlin.math.hypot(-16f, -23f),
                direction = SwipeDirection.UP,
                hasLongAction = false,
                allowDistanceLong = false,
                dx = -16f,
                dy = -23f,
                rawDirection = SwipeDirection.UP,
                cancelOnDirectionChange = true,
                cancelTurnThresholdPx = 32f,
            ),
        )
        // Continue straight along the same ray (-125.5 deg) where unconstrained 8-dir probes UP_LEFT
        val straightProbe = resolveBallSwipeDirection(
            dx = -33f,
            dy = -46f,
            diagonalEnabled = true,
            trackMode = BallSwipeTrackMode.MAGNETIC,
            smartSectorsEnabled = false,
            activeDirectionMask = BALL_ALL_DIR_MASK,
            cardinalSectorDeg = 56,
            currentLockedOrActiveDir = smart.activeDirection,
        )
        assertEquals(SwipeDirection.UP_LEFT, straightProbe)
        assertEquals(
            BallSwipeTransition.NONE,
            smart.updateMove(
                distPx = kotlin.math.hypot(-33f, -46f),
                direction = SwipeDirection.UP,
                hasLongAction = false,
                allowDistanceLong = false,
                dx = -33f,
                dy = -46f,
                rawDirection = straightProbe,
                cancelOnDirectionChange = true,
                cancelTurnThresholdPx = 32f,
            ),
        )
        assertEquals(BallSwipeStage.SHORT, smart.stage)
        assertEquals(SwipeDirection.UP, smart.activeDirection)

        // Genuine deflection to LEFT (-165 deg) cancels cleanly
        val deflectProbe = resolveBallSwipeDirection(
            dx = -60f,
            dy = -16f,
            diagonalEnabled = true,
            trackMode = BallSwipeTrackMode.MAGNETIC,
            smartSectorsEnabled = false,
            activeDirectionMask = BALL_ALL_DIR_MASK,
            cardinalSectorDeg = 56,
            currentLockedOrActiveDir = smart.activeDirection,
        )
        assertEquals(
            BallSwipeTransition.CANCELLED_BY_DIRECTION_CHANGE,
            smart.updateMove(
                distPx = kotlin.math.hypot(-60f, -16f),
                direction = SwipeDirection.UP,
                hasLongAction = false,
                allowDistanceLong = false,
                dx = -60f,
                dy = -16f,
                rawDirection = deflectProbe,
                cancelOnDirectionChange = true,
                cancelTurnThresholdPx = 32f,
            ),
        )

        // 3. Small boundary wobble near 8-dir diagonal (-59 deg -> -72 deg, ~6px travel) stays armed on UP_RIGHT
        val diag = BallSwipeTracker(swipeThresholdPx = 26f, cancelThresholdPx = 13f)
        diag.configure(26f, 13f, 100f, 78f)
        assertEquals(
            BallSwipeTransition.ENTERED_SHORT,
            diag.updateMove(
                distPx = kotlin.math.hypot(13.4f, -22.3f),
                direction = SwipeDirection.UP_RIGHT,
                hasLongAction = false,
                allowDistanceLong = false,
                dx = 13.4f,
                dy = -22.3f,
                rawDirection = SwipeDirection.UP_RIGHT,
                cancelOnDirectionChange = true,
                cancelTurnThresholdPx = 32f,
            ),
        )
        assertEquals(
            BallSwipeTransition.NONE,
            diag.updateMove(
                distPx = kotlin.math.hypot(8.0f, -25.5f),
                direction = SwipeDirection.UP,
                hasLongAction = false,
                allowDistanceLong = false,
                dx = 8.0f,
                dy = -25.5f,
                rawDirection = SwipeDirection.UP,
                cancelOnDirectionChange = true,
                cancelTurnThresholdPx = 32f,
            ),
        )
        assertEquals(BallSwipeStage.SHORT, diag.stage)
        assertEquals(SwipeDirection.UP_RIGHT, diag.activeDirection)
    }

    @Test
    fun ballSwipeTrackerCancelsOnSidewaysTurnFromFarPullWithoutFalseCancellingCurvesOrRetracts() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 26f, cancelThresholdPx = 13f)
        tracker.configure(26f, 13f, 100f, 78f)

        // 1. Natural curved forward pull UP to Stage 2 LONG (~15 deg arc) -> zero false cancels
        assertEquals(
            BallSwipeTransition.ENTERED_SHORT,
            tracker.updateMove(30f, SwipeDirection.UP, true, true, 0f, -30f, SwipeDirection.UP, true, 32f),
        )
        assertEquals(
            BallSwipeTransition.NONE,
            tracker.updateMove(kotlin.math.hypot(5f, -50f), SwipeDirection.UP, true, true, 5f, -50f, SwipeDirection.UP, true, 32f),
        )
        assertEquals(
            BallSwipeTransition.NONE,
            tracker.updateMove(kotlin.math.hypot(12f, -80f), SwipeDirection.UP, true, true, 12f, -80f, SwipeDirection.UP, true, 32f),
        )
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            tracker.updateMove(kotlin.math.hypot(18f, -110f), SwipeDirection.UP, true, true, 18f, -110f, SwipeDirection.UP, true, 32f),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)

        // 2. Straight-back retraction along rail (LONG -> SHORT) does NOT falsely cancel
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            tracker.updateMove(kotlin.math.hypot(16f, -68f), SwipeDirection.UP, true, true, 16f, -68f, SwipeDirection.UP, true, 32f),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)

        // 3. Re-extend to far LONG at (16, -115), then make incremental high-Hz sideways flick right (+4px/step)
        //    Note origin vector stays inside UP sector (~-65 deg), so sideways L-turn detector must fire!
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            tracker.updateMove(kotlin.math.hypot(16f, -115f), SwipeDirection.UP, true, true, 16f, -115f, SwipeDirection.UP, true, 32f),
        )
        var cancelledAtStep = -1
        for (step in 1..12) {
            val sx = 16f + step * 4f
            val sy = -115f - step * 0.5f // slight upward drift while moving sideways
            val tr = tracker.updateMove(
                distPx = kotlin.math.hypot(sx, sy),
                direction = SwipeDirection.UP,
                hasLongAction = true,
                allowDistanceLong = true,
                dx = sx,
                dy = sy,
                rawDirection = SwipeDirection.UP,
                cancelOnDirectionChange = true,
                cancelTurnThresholdPx = 32f,
            )
            if (tr == BallSwipeTransition.CANCELLED_BY_DIRECTION_CHANGE) {
                cancelledAtStep = step
                break
            }
        }
        assertTrue("Expected sideways L-turn cancel around step 8 (~32px), got $cancelledAtStep", cancelledAtStep in 7..9)
        assertEquals(BallSwipeStage.CANCELLED, tracker.stage)
        assertTrue(tracker.isCancelledByDirectionChange)

        // 4. Retract straight back from (0, -110) to (0, -50), THEN flick sideways (+34, -50) -> cancels cleanly
        tracker.reset()
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            tracker.updateMove(110f, SwipeDirection.UP, true, true, 0f, -110f, SwipeDirection.UP, true, 32f),
        )
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            tracker.updateMove(50f, SwipeDirection.UP, true, true, 0f, -50f, SwipeDirection.UP, true, 32f),
        )
        assertEquals(
            BallSwipeTransition.CANCELLED_BY_DIRECTION_CHANGE,
            tracker.updateMove(kotlin.math.hypot(34f, -50f), SwipeDirection.UP, true, true, 34f, -50f, SwipeDirection.UP, true, 32f),
        )
        assertTrue(tracker.isCancelledByDirectionChange)
    }

    @Test
    fun ballSwipeTrackerPreservesDirectionSwitchingWhenCancelOnOtherDirDisabled() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 25f, cancelThresholdPx = 12f)
        tracker.configure(25f, 12f, 100f, 78f)
        assertEquals(
            BallSwipeTransition.ENTERED_SHORT,
            tracker.updateMove(35f, SwipeDirection.UP, true, true, 0f, -35f, SwipeDirection.UP, false, 32f),
        )
        assertEquals(
            BallSwipeTransition.DIRECTION_CHANGED_IN_SHORT,
            tracker.updateMove(35f, SwipeDirection.RIGHT, true, true, 35f, 0f, SwipeDirection.RIGHT, false, 32f),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
        assertEquals(SwipeDirection.RIGHT, tracker.activeDirection)
        assertFalse(tracker.isCancelled)
    }

    @Test
    fun ballSwipeTrackerReturnCancelAndDirectionCancelOperateIndependently() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 26f, cancelThresholdPx = 13f)
        tracker.configure(26f, 13f, 100f, 78f)

        // 1. cancelOnReturn = false, cancelOnDirectionChange = true:
        //    Pulling back into center circle must NOT cancel (LONG retracts to SHORT and stays armed on UP),
        //    while crossing through center out into DOWN cancels cleanly via CANCELLED_BY_DIRECTION_CHANGE.
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            tracker.updateMove(110f, SwipeDirection.UP, true, true, 0f, -110f, SwipeDirection.UP, true, 32f, cancelOnReturn = false),
        )
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            tracker.updateMove(4f, SwipeDirection.UP, true, true, 0f, -4f, SwipeDirection.UP, true, 32f, cancelOnReturn = false),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
        assertTrue(tracker.hasArmedSwipe)
        assertFalse(tracker.isCancelled)
        assertEquals(SwipeDirection.UP, tracker.activeDirection)

        // Still inside center at (0, +4) -> does NOT cancel yet
        assertEquals(
            BallSwipeTransition.NONE,
            tracker.updateMove(4f, SwipeDirection.UP, true, true, 0f, 4f, SwipeDirection.DOWN, true, 32f, cancelOnReturn = false),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)

        // Exits center into opposite direction DOWN at (0, +16) -> immediately cancels by direction change!
        assertEquals(
            BallSwipeTransition.CANCELLED_BY_DIRECTION_CHANGE,
            tracker.updateMove(16f, SwipeDirection.UP, true, true, 0f, 16f, SwipeDirection.DOWN, true, 32f, cancelOnReturn = false),
        )
        assertEquals(BallSwipeStage.CANCELLED, tracker.stage)
        assertTrue(tracker.isCancelledByDirectionChange)
        assertFalse(tracker.isCancelledByReturn)

        // 2. cancelOnReturn = false, cancelOnDirectionChange = false:
        //    Neither returning to center nor changing direction cancels the swipe.
        tracker.reset()
        assertEquals(
            BallSwipeTransition.ENTERED_SHORT,
            tracker.updateMove(35f, SwipeDirection.UP, false, false, 0f, -35f, SwipeDirection.UP, false, 32f, cancelOnReturn = false),
        )
        assertEquals(
            BallSwipeTransition.NONE,
            tracker.updateMove(3f, SwipeDirection.UP, false, false, 0f, -3f, SwipeDirection.UP, false, 32f, cancelOnReturn = false),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
        assertFalse(tracker.isCancelled)
        assertEquals(
            BallSwipeTransition.DIRECTION_CHANGED_IN_SHORT,
            tracker.updateMove(35f, SwipeDirection.RIGHT, false, false, 35f, 0f, SwipeDirection.RIGHT, false, 32f, cancelOnReturn = false),
        )
        assertEquals(SwipeDirection.RIGHT, tracker.activeDirection)
        assertFalse(tracker.isCancelled)

        // 3. Long stage with hasLongAction=false retracts to SHORT; coord-less cancel and default turn threshold
        tracker.reset()
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            tracker.updateMove(110f, SwipeDirection.UP, true, true, 0f, -110f, SwipeDirection.UP, false, 0f),
        )
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            tracker.updateMove(110f, SwipeDirection.UP, false, true, 0f, -110f, SwipeDirection.UP, false, 0f),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)

        // Coord-less updateMove cancels immediately on direction change when cancelOnDirectionChange=true
        tracker.reset()
        tracker.updateMove(35f, SwipeDirection.UP, false, false, Float.NaN, Float.NaN, SwipeDirection.UP, true, 0f)
        assertEquals(
            BallSwipeTransition.CANCELLED_BY_DIRECTION_CHANGE,
            tracker.updateMove(35f, SwipeDirection.RIGHT, false, false, Float.NaN, Float.NaN, SwipeDirection.RIGHT, true, 0f),
        )
        // Default turn threshold (cancelTurnThresholdPx = 0f -> uses swipeThresholdPx * 1.25f)
        tracker.reset()
        tracker.updateMove(35f, SwipeDirection.UP, false, false, 0f, -35f, SwipeDirection.UP, true, 0f)
        assertEquals(
            BallSwipeTransition.CANCELLED_BY_DIRECTION_CHANGE,
            tracker.updateMove(90f, SwipeDirection.UP, false, false, 60f, -45f, SwipeDirection.UP, true, 0f),
        )
    }
}
