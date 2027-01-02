package io.github.opentouchpad.service

import io.github.opentouchpad.BALL_ALL_DIR_MASK
import io.github.opentouchpad.BALL_CARDINAL_DIR_MASK
import io.github.opentouchpad.BALL_CARDINAL_SECTOR_DEFAULT_DEG
import io.github.opentouchpad.BALL_DOUBLE_TAP_GRACE_MS
import io.github.opentouchpad.BallLongSwipeMode
import io.github.opentouchpad.BallRadialInteractionMode
import io.github.opentouchpad.BallSwipeStage
import io.github.opentouchpad.BallSwipeTrackMode
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.SwipeDirection
import io.github.opentouchpad.isBallLongSwipeRepeatableAction
import io.github.opentouchpad.isBallLongSwipeRepeatEffective as isActionBallLongSwipeRepeatEffective
import io.github.opentouchpad.resolveBallDoubleTapTimeoutMs
import io.github.opentouchpad.resolveBallLongSwipeRepeatInitialDelayMs
import io.github.opentouchpad.resolveBallLongSwipeRepeatIntervalMs
import io.github.opentouchpad.resolveBallPressSchedule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingBallGestureEngineTest {

    private class FakeClock(var nowMs: Long = 10_000L) : GestureClock {
        override fun uptimeMillis(): Long = nowMs
    }

    private class FakeScheduler(private val clock: FakeClock) : GestureDispatchScheduler {
        private data class ScheduledTask(
            val runAtMs: Long,
            val seq: Long,
            val runnable: Runnable,
        )

        private var nextSeq = 0L
        private val tasks = mutableListOf<ScheduledTask>()

        override fun post(r: Runnable) {
            tasks += ScheduledTask(clock.nowMs, nextSeq++, r)
        }

        override fun postDelayed(r: Runnable, delayMs: Long) {
            tasks += ScheduledTask(clock.nowMs + delayMs.coerceAtLeast(0L), nextSeq++, r)
        }

        override fun removeCallbacks(r: Runnable) {
            tasks.removeAll { it.runnable === r }
        }

        fun pendingCount(): Int = tasks.size
        fun callbacks(): List<Runnable> = tasks.map { it.runnable }

        fun advanceBy(deltaMs: Long) {
            val targetMs = clock.nowMs + deltaMs.coerceAtLeast(0L)
            while (true) {
                val next = tasks
                    .filter { it.runAtMs <= targetMs }
                    .minWithOrNull(compareBy<ScheduledTask> { it.runAtMs }.thenBy { it.seq })
                    ?: break
                tasks.remove(next)
                if (next.runAtMs > clock.nowMs) {
                    clock.nowMs = next.runAtMs
                }
                next.runnable.run()
            }
            if (targetMs > clock.nowMs) {
                clock.nowMs = targetMs
            }
        }
    }

    private class FakeBallGestureHost(private val clock: FakeClock) :
        FloatingBallGestureHost, BallGestureBindings, BallGestureVisuals, BallGestureHints {
        override var screenW: Int = 1080
        override var screenH: Int = 2400
        override var density: Float = 2f
        override var scaledTouchSlopPx: Float = 16f
        override var isPassThroughActive: Boolean = false
        override var isRadialBoundToBall: Boolean = false
        override var isRadialDragSession: Boolean = false

        var frameSizePx: Int = 120
        override var anchorX: Int = 480
        override var anchorY: Int = 1000
        var windowX: Int? = 480
        var windowY: Int? = 1000

        // Prefs
        override var ballGesturesEnabled: Boolean = true
        override var ballActionSingleTap: PadAction = PadAction.BACK
        override var ballActionDoubleTap: PadAction = PadAction.MINIMIZE
        override var ballActionHeavyPress: PadAction = PadAction.NONE
        override var ballActionLongPress: PadAction = PadAction.MOVE_BALL
        override var ballScheduledHeavyPressMs: Long = 0L
        override var ballScheduledLongPressMs: Long = 450L
        override var ballDiagonalSwipesEnabled: Boolean = false
        override var ballSwipeTrackMode: BallSwipeTrackMode = BallSwipeTrackMode.MAGNETIC
        override var ballSwipeCancelOnReturn: Boolean = true
        override var ballSwipeCancelOnOtherDirection: Boolean = true
        override var ballSwipeSmartSectors: Boolean = true
        override var ballActiveDirectionMask: Int = BALL_CARDINAL_DIR_MASK
        override var ballSwipeCardinalSectorDeg: Int = BALL_CARDINAL_SECTOR_DEFAULT_DEG
        override var ballLongSwipeMode: BallLongSwipeMode = BallLongSwipeMode.HYBRID
        override var ballRadialInteractionMode: BallRadialInteractionMode = BallRadialInteractionMode.HYBRID
        override var ballLongSwipeRepeatIntervalMs: Int = 150

        val shortSwipeActions = mutableMapOf(
            SwipeDirection.UP to PadAction.HOME,
            SwipeDirection.DOWN to PadAction.NOTIFICATIONS,
            SwipeDirection.LEFT to PadAction.BACK,
            SwipeDirection.RIGHT to PadAction.RECENTS,
        )
        val longSwipeActions = mutableMapOf<SwipeDirection, PadAction>()
        val longSwipeHoldMs = mutableMapOf<SwipeDirection, Int>()
        val longSwipeDistanceDp = mutableMapOf<SwipeDirection, Int>()
        val longSwipeRepeatEnabled = mutableMapOf<SwipeDirection, Boolean>()

        // Recorded events & counters
        val performedActions = mutableListOf<PadAction>()
        val events = mutableListOf<String>()
        val radialShows = mutableListOf<Pair<Boolean, PadAction>>()
        val radialHovers = mutableListOf<Pair<Float, Float>>()
        var radialDismissImmediateCount = 0
        var hapticCount = 0
        var hapticLatchCount = 0
        var hapticReleaseCount = 0
        var hapticEdgeTickCount = 0
        var hapticLongPressCount = 0
        var hapticCancelCount = 0
        var keepInBoundsCount = 0
        var snapBackCount = 0
        var clickCount = 0
        var lastRingAlpha = FloatingBallGestureEngine.BALL_RING_ALPHA_REST
        var lastIconAction: PadAction? = null
        var dragMotionUpdates = 0
        var dragHoverSettles = 0
        var swipeDeformationUpdates = 0
        var finishRadialConsumesSession = false
        var finishRadialResetsUnbound = false

        fun configurePressSchedule(
            heavy: PadAction,
            longPress: PadAction,
            heavyMs: Int = 260,
            longMs: Int = 550,
        ) {
            ballActionHeavyPress = heavy
            ballActionLongPress = longPress
            val schedule = resolveBallPressSchedule(
                heavyAction = heavy,
                longHeavyAction = longPress,
                configuredHeavyPressMs = heavyMs,
                configuredLongPressMs = longMs,
            )
            ballScheduledHeavyPressMs = schedule.heavyPressMs
            ballScheduledLongPressMs = schedule.longHeavyPressMs
        }

        var onSyncScreenBounds: (() -> Unit)? = null

        override fun currentFrameSizePx(): Int = frameSizePx
        override fun dpToPx(dp: Int): Int = (dp * density).toInt()
        override fun syncScreenBoundsIfChanged(rebuildNow: Boolean) {
            onSyncScreenBounds?.invoke()
        }
        override fun flushPendingBoundsRebuild() {
            events += "flushPendingBoundsRebuild"
        }
        override fun flushCancelledTapsIfIdle() {}
        override fun flushPendingLayoutsNow() {}

        override fun currentWindowX(): Int? = windowX
        override fun currentWindowY(): Int? = windowY
        override fun resolveFallbackAnchorX(): Int = windowX ?: anchorX
        override fun resolveFallbackAnchorY(): Int = windowY ?: anchorY
        var onSnap: (() -> Unit)? = null
        override fun snapWindowToAnchorImmediately() {
            onSnap?.invoke()
            windowX = anchorX
            windowY = anchorY
        }
        override fun moveWindowBatched(x: Int, y: Int) {
            windowX = x
            windowY = y
        }
        override fun keepInBounds() {
            keepInBoundsCount++
            windowX?.let { anchorX = it }
            windowY?.let { anchorY = it }
            events += "keepInBounds"
        }
        override fun snapBackToAnchor() {
            snapBackCount++
            windowX = anchorX
            windowY = anchorY
            events += "snapBack"
        }
        override fun cancelSnapAnimator() {}

        override fun resolveBallShortSwipeAction(dir: SwipeDirection): PadAction =
            shortSwipeActions[dir] ?: PadAction.NONE
        override fun resolveBallLongSwipeAction(dir: SwipeDirection): PadAction =
            longSwipeActions[dir] ?: PadAction.NONE
        override fun resolveBallLongSwipeHoldMs(dir: SwipeDirection): Int =
            longSwipeHoldMs[dir] ?: 380
        override fun resolveBallLongSwipeDistanceDp(dir: SwipeDirection): Int =
            longSwipeDistanceDp[dir] ?: 72
        override fun isBallLongSwipeRepeatEffective(dir: SwipeDirection, action: PadAction): Boolean =
            isActionBallLongSwipeRepeatEffective(action, longSwipeRepeatEnabled[dir] == true)

        override fun setPressedVisual(pressed: Boolean) {
            events += "pressed($pressed)"
        }
        override fun setRingHighlight(alphaByte: Int) {
            lastRingAlpha = alphaByte
        }
        private var distanceProgress = 0f
        private var chargeStartMs = 0L
        private var chargeDueMs = 0L
        val ring = BallChargeDisplay()
        override fun setCharge(distance: Float, startMs: Long, dueMs: Long, continueHold: Boolean) {
            ring.update(distance, startMs, dueMs, clock.nowMs, smooth = true, continueHold = continueHold)
            distanceProgress = distance
            chargeStartMs = startMs
            chargeDueMs = dueMs
        }
        fun progress(nowMs: Long): Float =
            resolveBallChargeProgress(distanceProgress, chargeStartMs, chargeDueMs, nowMs)

        override fun setIconAction(action: PadAction) {
            lastIconAction = action
        }
        override fun resetIconToDefault() {
            lastIconAction = null
        }
        override fun onRadialBoundOpenVisual(dragSession: Boolean) {
            events += "radialBoundOpen($dragSession)"
        }
        override fun animateHeavyPressArmed(action: PadAction) {
            events += "animateHeavyPressArmed($action)"
        }
        override fun animateLongPressAction() {
            events += "animateLongPressAction"
        }
        override fun animateLongSwipeHoldPop(bgScaleX: Float, bgScaleY: Float) {
            events += "animateLongSwipeHoldPop"
        }
        override fun animateEnterDragMode() {
            events += "animateEnterDragMode"
        }
        override fun applyDragMotion(
            rotation: Float,
            scaleX: Float,
            scaleY: Float,
            iconTx: Float,
            iconTy: Float,
            cancelRunningAnimators: Boolean,
        ) {
            dragMotionUpdates++
        }
        override fun animateDragHoverSettle() {
            dragHoverSettles++
        }
        override fun animateExitDragModeOnRelease() {
            events += "animateExitDragModeOnRelease"
        }
        override fun animateExitDragModeOnCancel() {
            events += "animateExitDragModeOnCancel"
        }
        override fun applySwipeDeformation(dx: Float, dy: Float, maxOffset: Float, scaleBoost: Float) {
            swipeDeformationUpdates++
        }
        override fun resetDeformation(animated: Boolean, duration: Long) {
            events += "resetDeformation($animated)"
        }
        override fun enterDirectionCancelledVisual() {
            events += "enterDirectionCancelledVisual"
        }
        override fun onClickPerformed() {
            clickCount++
        }

        override fun showHeavyPressHint(action: PadAction) {
            events += "hintHeavy($action)"
        }
        override fun showLongPressHint(action: PadAction) {
            events += "hintLong($action)"
        }
        override fun showSwipeShortHint(dir: SwipeDirection, shortAct: PadAction, longAct: PadAction) {
            events += "hintShort($dir,$shortAct)"
        }
        override fun showSwipeLongHint(dir: SwipeDirection, longAct: PadAction) {
            events += "hintLongSwipe($dir,$longAct)"
        }
        override fun showCancelledHint() {
            events += "hintCancelled"
        }
        override fun hideHintPill(animated: Boolean, durationMs: Long) {
            events += "hideHint($animated)"
        }
        override fun hideHintPillIfNotCancelled(animated: Boolean, durationMs: Long) {
            events += "hideHintIfNotCancelled"
        }
        override fun updateHintPillPositionIfVisible(x: Int, y: Int, size: Int) {}

        override fun showRadialForAction(dragSession: Boolean, action: PadAction) {
            radialShows += dragSession to action
            isRadialDragSession = dragSession
            events += "showRadial($dragSession,$action)"
        }
        override fun dismissRadial(immediate: Boolean) {
            if (immediate) radialDismissImmediateCount++
            isRadialDragSession = false
            events += "dismissRadial($immediate)"
        }
        override fun updateRadialDragHover(rawX: Float, rawY: Float) {
            radialHovers += rawX to rawY
        }
        override fun finishRadialDragSessionOnRelease(
            onSessionConsumed: () -> Unit,
            onResetUnboundBall: () -> Unit,
        ): Boolean {
            if (!finishRadialConsumesSession && !isRadialDragSession) return false
            isRadialDragSession = false
            onSessionConsumed()
            if (finishRadialResetsUnbound) {
                onResetUnboundBall()
            }
            events += "finishRadialDragSessionOnRelease"
            return true
        }

        override fun performAction(action: PadAction, withHaptic: Boolean) {
            performedActions += action
            events += "action($action)"
        }
        override fun haptic() { hapticCount++ }
        override fun hapticLatch() { hapticLatchCount++ }
        override fun hapticRelease() { hapticReleaseCount++ }
        override fun hapticEdgeTick() { hapticEdgeTickCount++ }
        override fun hapticLongPress() { hapticLongPressCount++ }
        override fun hapticCancel() { hapticCancelCount++ }
    }

    private class Harness {
        val clock = FakeClock(10_000L)
        val scheduler = FakeScheduler(clock)
        val host = FakeBallGestureHost(clock)
        val engine = FloatingBallGestureEngine(
            host = host, bindings = host, visuals = host, hints = host,
            scheduler = scheduler, clock = clock,
        )

        fun startSwipe(mode: BallLongSwipeMode, repeat: Boolean = false) {
            host.ballLongSwipeMode = mode
            host.longSwipeHoldMs[SwipeDirection.UP] = 340
            host.longSwipeDistanceDp[SwipeDirection.UP] = 92
            host.longSwipeActions[SwipeDirection.UP] = if (repeat) PadAction.VOLUME_UP else PadAction.SCREENSHOT
            host.longSwipeRepeatEnabled[SwipeDirection.UP] = repeat
            engine.onTouchDown(0, 500f, 1000f, clock.nowMs)
            scheduler.advanceBy(40L)
        }

        fun moveUp(distance: Float, right: Float = 0f) {
            engine.onTouchMove(0, 500f + right, 1000f - distance, clock.nowMs * 1_000_000L)
        }

        fun assertProgress(expected: Float) = assertEquals(expected, host.progress(clock.nowMs), 0.001f)
    }

    @Test
    fun longPressRingTracksOnlyTheSecondStageAndClearsOnDragOrRelease() {
        val h = Harness()
        h.host.configurePressSchedule(PadAction.HOME, PadAction.SCREENSHOT, 200, 600)
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(190)
        h.assertProgress(0f)
        h.scheduler.advanceBy(210)
        h.assertProgress(0.5f)
        h.scheduler.advanceBy(200)
        h.assertProgress(1f)
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)
        h.assertProgress(0f)
        assertEquals(listOf(PadAction.SCREENSHOT), h.host.performedActions)

        h.host.configurePressSchedule(PadAction.NONE, PadAction.MOVE_BALL, longMs = 500)
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(50)
        h.assertProgress(0f)
        h.scheduler.advanceBy(250)
        h.assertProgress(0.5f)
        h.scheduler.advanceBy(200)
        assertTrue(h.engine.isDragging)
        h.assertProgress(0f)
    }

    @Test
    fun downSwipeDriftKeepsTheVisibleArcButPostponesTheVolumeAction() {
        for (mode in listOf(BallLongSwipeMode.HOLD, BallLongSwipeMode.HYBRID)) {
            val h = Harness()
            h.host.ballLongSwipeMode = mode
            h.host.longSwipeActions[SwipeDirection.DOWN] = PadAction.VOLUME_DOWN
            h.host.longSwipeHoldMs[SwipeDirection.DOWN] = 340
            h.host.longSwipeDistanceDp[SwipeDirection.DOWN] = 92
            h.host.longSwipeRepeatEnabled[SwipeDirection.DOWN] = true
            h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
            h.scheduler.advanceBy(40)
            h.moveUp(-80f)
            h.scheduler.advanceBy(284)
            var arc = h.host.ring.progress(h.clock.nowMs)
            assertEquals(0.8f, arc, 0.01f)
            h.moveUp(-92f) // 6dp of drift restarts the 5dp stability check.
            repeat(21) { frame ->
                h.scheduler.advanceBy(16)
                if (frame == 5) h.moveUp(-94f)
                val next = h.host.ring.progress(h.clock.nowMs)
                assertTrue("frame $frame: $arc -> $next", next >= arc && next < 1f)
                arc = next
            }
            assertTrue(arc > 0.98f)
            h.scheduler.advanceBy(3)
            assertEquals(BallSwipeStage.SHORT, h.engine.swipeStage)
            assertTrue(h.host.performedActions.isEmpty())
            h.scheduler.advanceBy(1)
            assertEquals(1f, h.host.ring.progress(h.clock.nowMs), 0f)
            assertEquals(listOf(PadAction.VOLUME_DOWN), h.host.performedActions)
            h.engine.onTouchUp(500f, 1094f, h.clock.nowMs)
            assertEquals(0f, h.host.ring.progress(h.clock.nowMs), 0f)
        }
    }

    @Test
    fun retainedArcClearsOnGradualPullbackOrCancelAndCannotTriggerOnEarlyRelease() {
        val h = Harness()
        h.host.shortSwipeActions[SwipeDirection.UP] = PadAction.HOME
        fun drift() {
            h.startSwipe(BallLongSwipeMode.HOLD)
            h.moveUp(112f)
            h.scheduler.advanceBy(284)
            h.moveUp(100f)
            h.scheduler.advanceBy(64)
            assertEquals(0.8f, h.host.ring.progress(h.clock.nowMs), 0.01f)
        }
        drift()
        h.moveUp(88f) // Two 6dp steps together exceed the 10dp pullback threshold.
        h.scheduler.advanceBy(56)
        assertTrue(h.host.ring.progress(h.clock.nowMs) < 0.02f)
        h.engine.onTouchCancel()
        drift()
        h.engine.onTouchCancel()
        assertEquals(0f, h.host.ring.progress(h.clock.nowMs), 0f)
        drift()
        h.engine.onTouchUp(500f, 900f, h.clock.nowMs)
        assertEquals(listOf(PadAction.HOME), h.host.performedActions)
        assertEquals(0f, h.host.ring.progress(h.clock.nowMs), 0f)
    }

    @Test
    fun swipeRingUsesActiveThresholdsAndResetsAfterPullbackOrCancellation() {
        for (mode in BallLongSwipeMode.entries) {
            val h = Harness()
            h.startSwipe(mode)
            h.moveUp(116f) // Halfway from 48px to 184px.
            h.assertProgress(if (mode == BallLongSwipeMode.HOLD) 0f else 0.5f)
            h.scheduler.advanceBy(255)
            h.assertProgress(if (mode == BallLongSwipeMode.DISTANCE) 0.5f else 0.75f)
            h.moveUp(82f)
            h.assertProgress(if (mode == BallLongSwipeMode.HOLD) 0f else 0.25f)
            if (mode == BallLongSwipeMode.DISTANCE) h.moveUp(190f) else h.scheduler.advanceBy(340)
            h.assertProgress(1f)
            h.moveUp(0f)
            h.assertProgress(0f)
            h.engine.onTouchCancel()
            h.scheduler.advanceBy(500)
            h.assertProgress(0f)
        }
    }

    @Test
    fun ringFollowsEdgeFallbackButNeverChargesAnUnboundDirectionOrPausedRepeat() {
        val h = Harness()
        h.host.anchorY = 0
        h.startSwipe(BallLongSwipeMode.DISTANCE, repeat = true)
        h.moveUp(100f)
        h.scheduler.advanceBy(170)
        h.assertProgress(0.5f)
        h.scheduler.advanceBy(170)
        h.assertProgress(1f)
        h.moveUp(65f)
        h.scheduler.advanceBy(500)
        h.assertProgress(0f)
        h.engine.onTouchCancel()
        h.startSwipe(BallLongSwipeMode.HYBRID)
        h.moveUp(0f, 90f)
        h.scheduler.advanceBy(500)
        h.assertProgress(0f)
        h.engine.onTouchCancel()
        h.startSwipe(BallLongSwipeMode.HYBRID)
        h.moveUp(116f)
        h.assertProgress(0.5f)
        h.engine.onSuspension()
        h.scheduler.advanceBy(500)
        h.assertProgress(0f)
    }

    @Test
    fun adjacentGuardShrinksWithDistanceAndAllowsAimingAtNarrowDiagonals() {
        fun aim(up: Float, right: Float, width: Int): SwipeDirection? {
            val h = Harness()
            h.host.ballSwipeCancelOnOtherDirection = false
            h.host.ballDiagonalSwipesEnabled = true
            h.host.ballActiveDirectionMask = BALL_ALL_DIR_MASK
            h.host.ballSwipeCardinalSectorDeg = width
            h.startSwipe(BallLongSwipeMode.HOLD)
            h.moveUp(70f)
            h.moveUp(up, right)
            return h.engine.swipeDirection
        }
        assertEquals(SwipeDirection.UP, aim(56f, 42f, 56))
        assertEquals(SwipeDirection.UP_RIGHT, aim(280f, 210f, 56))
        assertEquals(SwipeDirection.UP_RIGHT, aim(56f, 51f, 70))
        assertEquals(SwipeDirection.RIGHT, aim(0f, 70f, 56))
    }

    @Test
    fun eightWayCorrectionDoesNotCancelOrSwitchUntilClearlyAimed() {
        for (cancel in listOf(true, false)) {
            for (mode in listOf(BallSwipeTrackMode.MAGNETIC, BallSwipeTrackMode.FREE)) {
                val h = Harness()
                h.host.ballSwipeTrackMode = mode
                h.host.ballDiagonalSwipesEnabled = true
                h.host.ballActiveDirectionMask = BALL_ALL_DIR_MASK
                h.host.ballSwipeCancelOnOtherDirection = cancel
                h.host.shortSwipeActions[SwipeDirection.UP_RIGHT] = PadAction.FLASHLIGHT
                h.startSwipe(BallLongSwipeMode.HOLD)
                h.moveUp(70f)
                h.moveUp(56f, 42f) // 36.9° off UP. Only just beyond the original 35.5° boundary.
                assertEquals(SwipeDirection.UP, h.engine.swipeDirection)
                assertEquals(0, h.host.hapticCancelCount)
                assertEquals(0, h.host.hapticEdgeTickCount)
                h.engine.onTouchUp(542f, 944f, h.clock.nowMs)
                assertEquals(listOf(PadAction.HOME), h.host.performedActions)

                h.startSwipe(BallLongSwipeMode.HOLD)
                h.moveUp(70f)
                h.moveUp(50f, 50f) // A deliberate diagonal still takes effect on the first sample.
                assertEquals(cancel, h.engine.isSwipeCancelled)
                if (!cancel) assertEquals(SwipeDirection.UP_RIGHT, h.engine.swipeDirection)
                h.engine.onTouchUp(550f, 950f, h.clock.nowMs)
                val expected = if (cancel) listOf(PadAction.HOME) else listOf(PadAction.HOME, PadAction.FLASHLIGHT)
                assertEquals(expected, h.host.performedActions)
            }
        }
    }

    // ───────────────────────── 1. Single Tap & Double Tap ─────────────────────────

    @Test
    fun singleTapFiresImmediatelyWhenDoubleTapDisabled() {
        val h = Harness()
        h.host.ballActionSingleTap = PadAction.BACK
        h.host.ballActionDoubleTap = PadAction.NONE

        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.clock.nowMs += 40L
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)

        assertEquals(listOf(PadAction.BACK), h.host.performedActions)
        assertEquals(1, h.host.hapticCount)
        assertEquals(1, h.host.clickCount)
        assertFalse(h.engine.isWaitingForDoubleTap)
        assertEquals(0, h.scheduler.pendingCount())
    }

    @Test
    fun singleTapDelayedByDoubleTapWindowAndFiresAfterTimeout() {
        val h = Harness()
        h.host.ballActionSingleTap = PadAction.BACK
        h.host.ballActionDoubleTap = PadAction.MINIMIZE
        val timeoutMs = resolveBallDoubleTapTimeoutMs(PadAction.BACK)

        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.clock.nowMs += 30L
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)

        assertTrue(h.host.performedActions.isEmpty())
        assertEquals(1, h.host.hapticCount) // immediate perceived haptic when singleAction != NONE
        assertTrue(h.engine.isWaitingForDoubleTap)

        h.scheduler.advanceBy(timeoutMs - 1L)
        assertTrue(h.host.performedActions.isEmpty())
        assertTrue(h.engine.isWaitingForDoubleTap)

        h.scheduler.advanceBy(1L)
        assertEquals(listOf(PadAction.BACK), h.host.performedActions)
        assertFalse(h.engine.isWaitingForDoubleTap)
        assertFalse(h.engine.isDoubleTapArmed)
        assertEquals(0, h.scheduler.pendingCount())
    }

    @Test
    fun doubleTapWithinWindowExecutesDoubleActionAndCancelsSingleTap() {
        val h = Harness()
        h.host.ballActionSingleTap = PadAction.BACK
        h.host.ballActionDoubleTap = PadAction.MINIMIZE

        // First tap
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.clock.nowMs += 30L
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)
        assertTrue(h.engine.isWaitingForDoubleTap)

        // Second tap within timeout
        h.clock.nowMs += 80L
        h.engine.onTouchDown(0, 502f, 1001f, h.clock.nowMs)
        assertFalse(h.engine.isWaitingForDoubleTap)
        assertTrue(h.engine.isDoubleTapArmed)

        h.clock.nowMs += 30L
        h.engine.onTouchUp(502f, 1001f, h.clock.nowMs)

        assertEquals(listOf(PadAction.MINIMIZE), h.host.performedActions)
        assertFalse(h.engine.isWaitingForDoubleTap)
        assertFalse(h.engine.isDoubleTapArmed)

        // Advance well past single-tap timeout: no phantom single tap
        h.scheduler.advanceBy(1_000L)
        assertEquals(listOf(PadAction.MINIMIZE), h.host.performedActions)
    }

    @Test
    fun secondTapAfterWindowExpiryDoesNotStickDoubleTapState() {
        val h = Harness()
        h.host.ballActionSingleTap = PadAction.BACK
        h.host.ballActionDoubleTap = PadAction.MINIMIZE
        val timeoutMs = resolveBallDoubleTapTimeoutMs(PadAction.BACK)

        // First tap
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.clock.nowMs += 20L
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)
        val firstUpTime = h.clock.nowMs

        // Simulate late eventTime beyond timeout + grace BEFORE scheduler ran singleTapRunnable
        val lateDownTime = firstUpTime + timeoutMs + BALL_DOUBLE_TAP_GRACE_MS + 50L
        h.clock.nowMs = lateDownTime
        h.engine.onTouchDown(0, 500f, 1000f, lateDownTime)
        assertFalse(h.engine.isDoubleTapArmed)
        assertFalse(h.engine.isWaitingForDoubleTap)
        assertEquals(listOf(PadAction.BACK), h.host.performedActions)

        h.clock.nowMs += 25L
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)
        assertTrue(h.engine.isWaitingForDoubleTap)
        assertFalse(h.engine.isDoubleTapArmed)
        h.scheduler.advanceBy(timeoutMs)
        assertEquals(listOf(PadAction.BACK, PadAction.BACK), h.host.performedActions)
        assertFalse(h.engine.isWaitingForDoubleTap)
        assertFalse(h.engine.isDoubleTapArmed)
    }

    @Test
    fun overdueDeadlinesYieldToShortHardwareTapBeforeAnyPressSideEffect() {
        for ((heavy, long) in listOf(
            PadAction.HOME to PadAction.RECENTS,
            PadAction.MOVE_BALL to PadAction.NONE,
            PadAction.QUICK_TOOLS to PadAction.NONE,
            PadAction.NONE to PadAction.MOVE_BALL,
            PadAction.NONE to PadAction.QUICK_TOOLS,
            PadAction.NONE to PadAction.HOME,
        )) {
            val h = Harness()
            h.host.ballActionDoubleTap = PadAction.NONE
            h.host.configurePressSchedule(heavy, long, heavyMs = 150, longMs = 200)
            val down = h.clock.nowMs
            h.engine.onTouchDown(3, 500f, 1000f, down)
            // Jump uptime, then run Handler work *before* queued input.
            h.clock.nowMs += 700L
            h.scheduler.advanceBy(0L)
            assertTrue(h.scheduler.pendingCount() > 0)
            assertFalse(h.engine.isHeavyPressArmed)
            assertFalse(h.engine.isDragging)
            assertFalse(h.engine.isLongPressTriggered)
            assertEquals(0, h.host.hapticCount)
            assertEquals(0, h.host.hapticLongPressCount)
            assertTrue(h.host.radialShows.isEmpty())
            h.engine.onPointerUp(4, 520f, 1000f, down + 100L)
            assertTrue(h.engine.isTouchDown)
            h.engine.onPointerUp(3, 504f, 1003f, down + 140L)
            h.engine.onTouchUp(525f, 1000f, down + 720L)
            h.scheduler.advanceBy(1_000L)
            assertEquals(listOf(PadAction.BACK), h.host.performedActions)
            assertEquals(1, h.host.clickCount)
            assertEquals(0, h.scheduler.pendingCount())
        }
    }

    @Test
    fun stallEndingExactlyAtDeadlineStillLetsInputDrain() {
        val h = Harness()
        h.host.ballActionDoubleTap = PadAction.NONE
        h.host.configurePressSchedule(PadAction.NONE, PadAction.RECENTS, longMs = 200)
        val down = h.clock.nowMs
        h.engine.onTouchDown(0, 500f, 1000f, down)
        h.clock.nowMs += 200L
        h.scheduler.advanceBy(0L)
        assertFalse(h.engine.isLongPressTriggered)
        h.engine.onTouchUp(500f, 1000f, down + 80L)
        h.scheduler.advanceBy(1000L)
        assertEquals(listOf(PadAction.BACK), h.host.performedActions)
    }

    @Test
    fun releaseUsesHardwareDwellEvenAfterTimerArmedOrEnteredDrag() {
        for (heavy in listOf(PadAction.HOME, PadAction.MOVE_BALL, PadAction.NONE)) {
            val h = Harness()
            h.host.ballActionDoubleTap = PadAction.NONE
            val long = if (heavy == PadAction.NONE) PadAction.MOVE_BALL else PadAction.NONE
            h.host.configurePressSchedule(heavy, long, heavyMs = 150, longMs = 200)
            val down = h.clock.nowMs
            h.engine.onTouchDown(0, 500f, 1000f, down)
            h.scheduler.advanceBy(240L)
            assertTrue(h.engine.isHeavyPressArmed || h.engine.isDragging)
            h.engine.onTouchUp(502f, 1002f, down + 120L)
            assertFalse(h.engine.isDragging)
            assertFalse(h.engine.isHeavyPressArmed)
            assertEquals(listOf(PadAction.BACK), h.host.performedActions)
            assertEquals(0, h.host.hapticReleaseCount)
        }
    }

    @Test
    fun genuinePressSurvivesStallWithOrWithoutUpWinningTheRace() {
        for (dwell in listOf(199L, 200L, 549L, 550L)) {
            val h = Harness()
            h.host.ballActionDoubleTap = PadAction.NONE
            h.host.configurePressSchedule(PadAction.HOME, PadAction.RECENTS, heavyMs = 200, longMs = 550)
            val down = h.clock.nowMs
            h.engine.onTouchDown(0, 500f, 1000f, down)
            h.clock.nowMs += 750L
            h.scheduler.advanceBy(0L)
            h.engine.onTouchUp(500f, 1000f, down + dwell)
            h.scheduler.advanceBy(1000L)
            val expected = when {
                dwell < 200L -> PadAction.BACK
                dwell < 550L -> PadAction.HOME
                else -> PadAction.RECENTS
            }
            assertEquals(listOf(expected), h.host.performedActions)
            assertEquals(0, h.scheduler.pendingCount())
        }

        val h = Harness()
        h.host.configurePressSchedule(PadAction.HOME, PadAction.RECENTS)
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.clock.nowMs += 800L
        h.scheduler.advanceBy(0L)
        assertTrue(h.host.performedActions.isEmpty())
        h.scheduler.advanceBy(16L)
        assertEquals(listOf(PadAction.RECENTS), h.host.performedActions)
        assertEquals(0, h.host.hapticCount)
        assertEquals(1, h.host.hapticLongPressCount)
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)
        assertEquals(1, h.host.performedActions.size)
    }

    @Test
    fun secondDownWinsOverLateSingleAndSuppressesBothPressStages() {
        val h = Harness()
        h.host.configurePressSchedule(PadAction.HOME, PadAction.RECENTS)
        val down = h.clock.nowMs
        h.engine.onTouchDown(0, 500f, 1000f, down)
        h.engine.onTouchUp(500f, 1000f, down + 60L)
        val firstTimer = h.scheduler.callbacks().single()
        h.clock.nowMs += 700L
        h.scheduler.advanceBy(0L)
        h.engine.onTouchDown(0, 500f, 1000f, down + 150L)
        assertTrue(h.engine.isDoubleTapArmed)
        assertEquals(0, h.scheduler.pendingCount())
        firstTimer.run()
        h.scheduler.advanceBy(1_000L)
        assertTrue(h.host.performedActions.isEmpty())
        assertFalse(h.engine.isHeavyPressArmed)
        assertFalse(h.engine.isLongPressTriggered)
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)
        assertEquals(listOf(PadAction.MINIMIZE), h.host.performedActions)
    }

    @Test
    fun removedTimerCannotFireAgainstReusedPointerOrLaterWaitingSingle() {
        val h = Harness()
        h.host.configurePressSchedule(PadAction.HOME, PadAction.RECENTS)
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        val obsolete = h.scheduler.callbacks()
        assertEquals(2, obsolete.size)
        h.engine.onTouchCancel()
        h.clock.nowMs += 1000L
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        obsolete.forEach { it.run() }
        assertFalse(h.engine.isHeavyPressArmed)
        assertFalse(h.engine.isLongPressTriggered)
        assertEquals(2, h.scheduler.pendingCount())
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)
        val oldSingle = h.scheduler.callbacks().single()
        h.engine.onRadialNonDragSessionOpened()
        assertFalse(h.engine.isWaitingForDoubleTap)
        assertEquals(0, h.scheduler.pendingCount())
        h.clock.nowMs += 1000L
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)
        oldSingle.run()
        assertTrue(h.engine.isWaitingForDoubleTap)
        assertEquals(1, h.scheduler.pendingCount())
        h.scheduler.advanceBy(resolveBallDoubleTapTimeoutMs(PadAction.BACK))
        assertEquals(listOf(PadAction.BACK), h.host.performedActions)
    }

    @Test
    fun overdueMoveBeyondSlopAndRadialHandoffInvalidatePressDeadlines() {
        val h = Harness()
        h.host.configurePressSchedule(PadAction.MOVE_BALL, PadAction.HOME)
        val down = h.clock.nowMs
        h.engine.onTouchDown(0, 500f, 1000f, down)
        h.scheduler.advanceBy(h.host.ballScheduledHeavyPressMs)
        assertTrue(h.engine.isHeavyPressArmed)
        h.engine.onTouchMove(0, 525f, 1000f, (down + 110L) * 1_000_000L)
        assertFalse(h.engine.isHeavyPressArmed)
        assertFalse(h.engine.isDragging)
        assertEquals(0, h.scheduler.pendingCount())
        h.engine.onTouchCancel()
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.clock.nowMs += 800L
        h.scheduler.advanceBy(0L)
        h.engine.onRadialNonDragSessionOpened()
        assertEquals(FloatingBallGestureEngine.INVALID_POINTER_ID, h.engine.activePointerId)
        assertEquals(0, h.scheduler.pendingCount())
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(1_000L)
        assertTrue(h.host.performedActions.isEmpty())
    }

    @Test
    fun armedReleaseToleranceDoesNotExtendTheLongPressCharge() {
        for (endX in listOf(500f, 560f)) {
            val h = Harness()
            h.host.configurePressSchedule(PadAction.HOME, PadAction.RECENTS)
            h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
            h.scheduler.advanceBy(h.host.ballScheduledHeavyPressMs)
            // Beyond normal slop (20), inside armed cancellation slop (36).
            h.engine.onTouchMove(0, 526f, 1000f, h.clock.nowMs * 1_000_000L)
            assertTrue(h.engine.isHeavyPressArmed)
            assertEquals(0, h.scheduler.pendingCount())
            h.scheduler.advanceBy(1000L)
            h.engine.onTouchUp(endX, 1000f, h.clock.nowMs)
            val expected = if (endX == 500f) listOf(PadAction.HOME) else emptyList()
            assertEquals(expected, h.host.performedActions)
        }
    }

    @Test
    fun changedTapBindingsCannotConsumeAnEarlierPendingTap() {
        val h = Harness()
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)
        h.host.ballActionSingleTap = PadAction.HOME
        h.host.ballActionDoubleTap = PadAction.NONE
        h.clock.nowMs += 100L
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)
        assertEquals(listOf(PadAction.BACK, PadAction.HOME), h.host.performedActions)
        assertEquals(0, h.scheduler.pendingCount())
    }

    @Test
    fun windowWorkCannotExtendDeadlinesOrResurrectRemovedPanel() {
        val h = Harness()
        h.host.configurePressSchedule(PadAction.HOME, PadAction.RECENTS, heavyMs = 200)
        h.host.onSyncScreenBounds = { h.clock.nowMs += 100L }
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(99L)
        assertFalse(h.engine.isHeavyPressArmed)
        h.scheduler.advanceBy(1L)
        assertTrue(h.engine.isHeavyPressArmed)
        // A preference update cannot swap the action under an armed finger.
        h.host.configurePressSchedule(PadAction.RECENTS, PadAction.NONE)
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)
        assertEquals(listOf(PadAction.HOME), h.host.performedActions)

        h.host.onSnap = { h.engine.onPanelRemoved() }
        assertFalse(h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs))
        assertFalse(h.engine.isTouchDown)
        assertEquals(0, h.scheduler.pendingCount())
        h.host.onSnap = null
        h.host.onSyncScreenBounds = { h.engine.onSuspension() }
        assertFalse(h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs))
        assertEquals(0, h.scheduler.pendingCount())
    }

    @Test
    fun replacementSimpleTouchCancelsEveryPriorDeadline() {
        val h = Harness()
        h.host.configurePressSchedule(PadAction.HOME, PadAction.RECENTS)
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.host.ballGesturesEnabled = false
        h.engine.onTouchDown(1, 500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(1_000L)
        assertFalse(h.engine.isHeavyPressArmed)
        assertFalse(h.engine.isLongPressTriggered)
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)
        assertEquals(listOf(PadAction.MINIMIZE), h.host.performedActions)
    }

    // ───────────────────────── 2. Heavy Press (Stage 1) & Long Press (Stage 2) ─────────────────────────

    @Test
    fun heavyPressMoveBallStartsDragImmediatelyWhenNoStage2LongPress() {
        val h = Harness()
        h.host.configurePressSchedule(heavy = PadAction.MOVE_BALL, longPress = PadAction.NONE, heavyMs = 240)

        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(h.host.ballScheduledHeavyPressMs)

        assertTrue(h.engine.isDragging)
        assertTrue(h.engine.isLongPressTriggered)
        assertFalse(h.engine.isHeavyPressArmed)
        assertEquals(1, h.host.hapticLongPressCount)

        // Dragging moves window and computes drag motion + hover settle
        h.engine.onTouchMove(0, 550f, 1050f, 1_000_000_000L) // seed
        h.engine.onTouchMove(0, 620f, 1100f, 1_016_000_000L) // fast drag
        assertEquals(600, h.host.windowX)
        assertEquals(1100, h.host.windowY)
        assertTrue(h.host.dragMotionUpdates > 0)

        // Slow down to settle hover
        var tNs = 1_016_000_000L
        repeat(12) {
            tNs += 40_000_000L
            h.engine.onTouchMove(0, 620f, 1100f, tNs)
        }
        assertTrue(h.host.dragHoverSettles > 0)

        h.engine.onTouchUp(620f, 1100f, h.clock.nowMs)
        assertFalse(h.engine.isDragging)
        assertFalse(h.engine.isLongPressTriggered)
        assertEquals(1, h.host.keepInBoundsCount)
        assertTrue(h.host.performedActions.isEmpty())
    }

    @Test
    fun heavyPressRadialOpensImmediatelyWhenLongPressIsNone() {
        val h = Harness()
        h.host.configurePressSchedule(heavy = PadAction.QUICK_TOOLS, longPress = PadAction.NONE, heavyMs = 250)
        h.host.ballRadialInteractionMode = BallRadialInteractionMode.HYBRID

        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(h.host.ballScheduledHeavyPressMs)

        assertEquals(listOf(true to PadAction.QUICK_TOOLS), h.host.radialShows)
        assertTrue(h.engine.isLongPressTriggered)
        assertFalse(h.engine.isHeavyPressArmed)
    }

    @Test
    fun heavyPressArmedExecutesOnReleaseOrCancelsPastArmedSlop() {
        val h = Harness()
        h.host.configurePressSchedule(heavy = PadAction.HOME, longPress = PadAction.MOVE_BALL, heavyMs = 220, longMs = 600)

        // Case A: arm then release -> executes HOME
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(h.host.ballScheduledHeavyPressMs)
        assertTrue(h.engine.isHeavyPressArmed)
        assertFalse(h.engine.isLongPressTriggered)
        assertEquals(PadAction.HOME, h.host.lastIconAction)

        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)
        assertFalse(h.engine.isHeavyPressArmed)
        assertEquals(listOf(PadAction.HOME), h.host.performedActions)
        assertEquals(1, h.host.hapticReleaseCount)

        // Case B: arm then move past armedSlop -> cancels heavy press and long press
        h.host.performedActions.clear()
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(h.host.ballScheduledHeavyPressMs)
        assertTrue(h.engine.isHeavyPressArmed)

        // armedSlop >= 18 * density (36px), move 60px
        h.engine.onTouchMove(0, 560f, 1000f, 2_000_000_000L)
        assertFalse(h.engine.isHeavyPressArmed)
        assertTrue(h.engine.isHeavyPressCancelled)
        assertEquals(1, h.host.hapticCancelCount)
        assertTrue("hintCancelled" in h.host.events)

        // Advancing past stage-2 long press must NOT fire because cancelled
        h.scheduler.advanceBy(1_000L)
        assertFalse(h.engine.isDragging)
        assertFalse(h.engine.isLongPressTriggered)

        h.engine.onTouchUp(560f, 1000f, h.clock.nowMs)
        assertFalse(h.engine.isHeavyPressCancelled)
        assertTrue(h.host.performedActions.isEmpty())
    }

    @Test
    fun heavyPressMoveBallArmedTransitionsToDragOnMoveAndCancelsStage2() {
        val h = Harness()
        h.host.configurePressSchedule(heavy = PadAction.MOVE_BALL, longPress = PadAction.HOME, heavyMs = 200, longMs = 600)

        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(h.host.ballScheduledHeavyPressMs)
        assertTrue(h.engine.isHeavyPressArmed)
        assertFalse(h.engine.isDragging)

        h.engine.onTouchMove(0, 530f, 1000f, 1_000_000_000L)
        assertTrue(h.engine.isDragging)
        assertFalse(h.engine.isHeavyPressArmed)

        h.scheduler.advanceBy(1_000L)
        assertTrue(h.host.performedActions.isEmpty()) // stage-2 HOME was cancelled
    }

    @Test
    fun heavyPressRadialArmedOpensAndForwardsHoverOnMovePastSlop() {
        val h = Harness()
        h.host.configurePressSchedule(heavy = PadAction.QUICK_TOOLS, longPress = PadAction.MOVE_BALL, heavyMs = 200, longMs = 600)
        h.host.ballRadialInteractionMode = BallRadialInteractionMode.DRAG_ONLY

        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(h.host.ballScheduledHeavyPressMs)
        assertTrue(h.engine.isHeavyPressArmed)

        h.engine.onTouchMove(0, 535f, 1000f, 1_000_000_000L)
        assertEquals(listOf(true to PadAction.QUICK_TOOLS), h.host.radialShows)
        assertEquals(listOf(535f to 1000f), h.host.radialHovers)
        assertFalse(h.engine.isHeavyPressArmed)
        assertTrue(h.engine.isLongPressTriggered)
    }

    @Test
    fun stage2LongPressSupersedesArmedHeavyPressAndDoesNotDoubleFireOnRelease() {
        val h = Harness()
        h.host.configurePressSchedule(heavy = PadAction.BACK, longPress = PadAction.RECENTS, heavyMs = 200, longMs = 550)

        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(h.host.ballScheduledHeavyPressMs)
        assertTrue(h.engine.isHeavyPressArmed)

        h.scheduler.advanceBy(h.host.ballScheduledLongPressMs - h.host.ballScheduledHeavyPressMs)
        assertFalse(h.engine.isHeavyPressArmed)
        assertTrue(h.engine.isLongPressTriggered)
        assertEquals(listOf(PadAction.RECENTS), h.host.performedActions)
        assertEquals(1, h.host.hapticLongPressCount)

        // Lifting finger does NOT fire heavy press or re-fire RECENTS
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)
        assertFalse(h.engine.isLongPressTriggered)
        assertEquals(listOf(PadAction.RECENTS), h.host.performedActions)
    }

    @Test
    fun longPressCancelsIfFingerMovesPastSlopOrLiftsEarly() {
        val h = Harness()
        h.host.configurePressSchedule(heavy = PadAction.HOME, longPress = PadAction.MOVE_BALL, heavyMs = 200, longMs = 500)

        // Move past slop before stage 1
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchMove(0, 530f, 1000f, 1_000_000_000L)
        h.scheduler.advanceBy(1_000L)
        assertFalse(h.engine.isHeavyPressArmed)
        assertFalse(h.engine.isDragging)
        assertFalse(h.engine.isLongPressTriggered)
        h.engine.onTouchCancel()

        // Lift early before stage 1
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(100L)
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(1_000L)
        assertFalse(h.engine.isHeavyPressArmed)
        assertFalse(h.engine.isDragging)
        assertFalse(h.engine.isLongPressTriggered)
    }

    // ───────────────────────── 3. Directional Swipes (Short, Long, Hold, Flick, Cancel) ─────────────────────────

    @Test
    fun directionalShortSwipeAnd8DirDiagonalSwipeExecuteOnRelease() {
        val h = Harness()
        h.host.ballDiagonalSwipesEnabled = true
        h.host.ballActiveDirectionMask = BALL_ALL_DIR_MASK
        h.host.shortSwipeActions[SwipeDirection.UP_RIGHT] = PadAction.FLASHLIGHT

        // 4-dir UP short swipe (swipeThreshold = max(16*2, 120*0.4) = 48px)
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchMove(0, 500f, 920f, 1_000_000_000L) // dy = -80px -> UP
        assertEquals(BallSwipeStage.SHORT, h.engine.swipeStage)
        assertEquals(SwipeDirection.UP, h.engine.swipeDirection)
        assertTrue(h.host.swipeDeformationUpdates > 0)

        h.engine.onTouchUp(500f, 920f, h.clock.nowMs)
        assertEquals(listOf(PadAction.HOME), h.host.performedActions)

        // 8-dir UP_RIGHT diagonal short swipe
        h.host.performedActions.clear()
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchMove(0, 570f, 930f, 2_000_000_000L) // dx=+70, dy=-70 -> UP_RIGHT
        assertEquals(SwipeDirection.UP_RIGHT, h.engine.swipeDirection)
        h.engine.onTouchUp(570f, 930f, h.clock.nowMs)
        assertEquals(listOf(PadAction.FLASHLIGHT), h.host.performedActions)
    }

    @Test
    fun distanceLongSwipeUpgradesAndRetractsBackToShort() {
        val h = Harness()
        h.host.ballLongSwipeMode = BallLongSwipeMode.DISTANCE
        h.host.shortSwipeActions[SwipeDirection.UP] = PadAction.HOME
        h.host.longSwipeActions[SwipeDirection.UP] = PadAction.QUICK_TOOLS
        h.host.longSwipeDistanceDp[SwipeDirection.UP] = 72 // 144px at density=2

        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchMove(0, 500f, 920f, 1_000_000_000L) // 80px -> SHORT
        assertEquals(BallSwipeStage.SHORT, h.engine.swipeStage)
        assertEquals(1f, h.engine.longSwipeScaleBoost, 0.001f)

        h.engine.onTouchMove(0, 500f, 830f, 1_020_000_000L) // 170px -> LONG
        assertEquals(BallSwipeStage.LONG, h.engine.swipeStage)
        assertEquals(1.08f, h.engine.longSwipeScaleBoost, 0.001f)
        assertEquals(1, h.host.hapticLatchCount)

        // Retract back toward short (retract threshold between 48 and 144)
        h.engine.onTouchMove(0, 500f, 930f, 1_040_000_000L) // 70px -> retracted to SHORT
        assertEquals(BallSwipeStage.SHORT, h.engine.swipeStage)
        assertEquals(1f, h.engine.longSwipeScaleBoost, 0.001f)
        assertEquals(1, h.host.hapticEdgeTickCount)

        h.engine.onTouchUp(500f, 930f, h.clock.nowMs)
        assertEquals(listOf(PadAction.HOME), h.host.performedActions)
    }

    @Test
    fun holdToUpgradeLongSwipeFiresAfterHoldDelay() {
        val h = Harness()
        h.host.ballLongSwipeMode = BallLongSwipeMode.HYBRID
        h.host.shortSwipeActions[SwipeDirection.UP] = PadAction.HOME
        h.host.longSwipeActions[SwipeDirection.UP] = PadAction.SCREENSHOT
        h.host.longSwipeHoldMs[SwipeDirection.UP] = 350

        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchMove(0, 500f, 920f, 1_000_000_000L) // 80px -> SHORT, schedules hold timer
        assertEquals(BallSwipeStage.SHORT, h.engine.swipeStage)

        h.scheduler.advanceBy(349L)
        assertEquals(BallSwipeStage.SHORT, h.engine.swipeStage)

        h.scheduler.advanceBy(1L)
        assertEquals(BallSwipeStage.LONG, h.engine.swipeStage)
        assertEquals(1.08f, h.engine.longSwipeScaleBoost, 0.001f)
        assertEquals(1, h.host.hapticLatchCount)
        assertTrue("animateLongSwipeHoldPop" in h.host.events)

        h.engine.onTouchUp(500f, 920f, h.clock.nowMs)
        assertEquals(listOf(PadAction.SCREENSHOT), h.host.performedActions)
        assertEquals(1, h.host.hapticReleaseCount)
    }

    @Test
    fun slowContinuousSwipeOnlyStartsHoldOnceSettledAndToleratesJitter() {
        val h = Harness()
        h.startSwipe(BallLongSwipeMode.HOLD)
        h.moveUp(60f)
        for (step in 1..18) {
            h.scheduler.advanceBy(20L)
            h.moveUp(60f + step * 8f)
        }
        assertEquals(BallSwipeStage.SHORT, h.engine.swipeStage)
        h.scheduler.advanceBy(300L)
        h.moveUp(208f, 4f)
        h.scheduler.advanceBy(40L)
        assertEquals(BallSwipeStage.LONG, h.engine.swipeStage)
        h.engine.onTouchUp(504f, 792f, h.clock.nowMs)
        assertEquals(listOf(PadAction.SCREENSHOT), h.host.performedActions)
    }

    @Test
    fun stalledHoldUsesHardwareTimeAndReleasePositionWithoutStartingRepeat() {
        fun release(afterMs: Long, y: Float, repeat: Boolean = false): List<PadAction> {
            val h = Harness()
            h.startSwipe(BallLongSwipeMode.HOLD, repeat)
            val moveMs = h.clock.nowMs
            h.clock.nowMs += 80L // MOVE and UP both delayed by a busy main thread
            h.engine.onTouchMove(0, 500f, 930f, moveMs * 1_000_000L)
            h.clock.nowMs += 400L
            h.scheduler.advanceBy(0L)
            h.engine.onPointerUp(0, 500f, y, moveMs + afterMs)
            assertEquals(0, h.scheduler.pendingCount())
            h.scheduler.advanceBy(1000L)
            return h.host.performedActions
        }
        assertEquals(listOf(PadAction.HOME), release(339, 930f))
        assertEquals(listOf(PadAction.SCREENSHOT), release(340, 932f))
        assertEquals(listOf(PadAction.HOME), release(360, 870f))
        assertTrue(release(360, 1000f).isEmpty())
        assertEquals(listOf(PadAction.VOLUME_UP), release(360, 930f, repeat = true))
    }

    @Test
    fun holdResetsOnDirectionChangeAndRejectsRemovedCallback() {
        val h = Harness()
        h.host.ballSwipeCancelOnOtherDirection = false
        h.host.longSwipeActions[SwipeDirection.RIGHT] = PadAction.RECENTS
        h.host.longSwipeHoldMs[SwipeDirection.RIGHT] = 200
        h.startSwipe(BallLongSwipeMode.HOLD)
        h.moveUp(70f)
        val old = h.scheduler.callbacks().single()
        h.scheduler.advanceBy(300L)
        assertTrue(h.host.ring.progress(h.clock.nowMs) > 0.8f)
        h.moveUp(0f, 70f)
        assertEquals(0f, h.host.ring.progress(h.clock.nowMs), 0f)
        h.scheduler.advanceBy(100L)
        old.run()
        assertEquals(BallSwipeStage.SHORT, h.engine.swipeStage)
        h.scheduler.advanceBy(100L)
        assertEquals(BallSwipeStage.LONG, h.engine.swipeStage)
        h.engine.onTouchUp(570f, 1000f, h.clock.nowMs)
        assertEquals(listOf(PadAction.RECENTS), h.host.performedActions)
    }

    @Test
    fun lockedOffAxisMovementOutsideTapRadiusDoesNotClick() {
        val h = Harness()
        h.host.ballSwipeTrackMode = BallSwipeTrackMode.LOCKED
        h.startSwipe(BallLongSwipeMode.DISTANCE)
        h.moveUp(44f, 40f) // Both projections below 48px but a 59px displacement.
        h.engine.onTouchUp(540f, 956f, h.clock.nowMs)
        h.scheduler.advanceBy(500L)
        assertEquals(0, h.host.clickCount)
        assertTrue(h.host.performedActions.isEmpty())
    }

    @Test
    fun lockedSwipeProjectsFirstMoveAndReleaseEvenWithSparseSamples() {
        for (sample in listOf(0, 1, 2)) {
            val h = Harness()
            h.host.ballSwipeTrackMode = BallSwipeTrackMode.LOCKED
            h.startSwipe(BallLongSwipeMode.DISTANCE)
            // Radius 200px exceeds 184px, but only 160px lies on the UP rail.
            if (sample == 1) h.moveUp(80f, 60f)
            if (sample == 2) h.moveUp(160f, 120f)
            assertFalse(h.engine.swipeStage == BallSwipeStage.LONG)
            h.engine.onTouchUp(620f, 840f, h.clock.nowMs + 20L)
            assertEquals(listOf(PadAction.HOME), h.host.performedActions)
        }
    }

    @Test
    fun fastLongFlickPromotesToLongSwipeOnReleaseWithoutIntermediateMove() {
        val h = Harness()
        h.host.ballLongSwipeMode = BallLongSwipeMode.HYBRID
        h.host.shortSwipeActions[SwipeDirection.UP] = PadAction.HOME
        h.host.longSwipeActions[SwipeDirection.UP] = PadAction.RECENTS
        h.host.longSwipeDistanceDp[SwipeDirection.UP] = 72 // 144px

        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        // Directly release 200px up without intermediate MOVE frames
        h.engine.onTouchUp(500f, 800f, h.clock.nowMs + 20L)

        assertEquals(listOf(PadAction.RECENTS), h.host.performedActions)
        assertEquals(1, h.host.hapticLatchCount)
    }

    @Test
    fun returnToCenterCancelAndToggleBehavior() {
        val h = Harness()
        h.host.ballSwipeCancelOnReturn = true
        h.host.shortSwipeActions[SwipeDirection.UP] = PadAction.HOME

        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchMove(0, 500f, 920f, 1_000_000_000L) // SHORT
        assertEquals(BallSwipeStage.SHORT, h.engine.swipeStage)

        // Return inside cancelThreshold (<= 24px)
        h.engine.onTouchMove(0, 500f, 995f, 1_020_000_000L)
        assertTrue(h.engine.isSwipeCancelled)
        assertEquals(1, h.host.hapticCancelCount)

        h.engine.onTouchUp(500f, 995f, h.clock.nowMs)
        assertTrue(h.host.performedActions.isEmpty())

        // Now disable cancelOnReturn: returning to center keeps armed short swipe alive!
        h.host.ballSwipeCancelOnReturn = false
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchMove(0, 500f, 920f, 2_000_000_000L)
        h.engine.onTouchMove(0, 500f, 995f, 2_020_000_000L)
        assertFalse(h.engine.isSwipeCancelled)
        h.engine.onTouchUp(500f, 995f, h.clock.nowMs)
        assertEquals(listOf(PadAction.HOME), h.host.performedActions)
    }

    @Test
    fun slideToOtherDirectionCancelRespectsToggleAndFollowsSmoothly() {
        val h = Harness()
        h.host.ballSwipeCancelOnOtherDirection = true
        h.host.shortSwipeActions[SwipeDirection.UP] = PadAction.HOME
        h.host.shortSwipeActions[SwipeDirection.RIGHT] = PadAction.RECENTS

        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchMove(0, 500f, 920f, 1_000_000_000L) // UP armed
        // Turn sharply to RIGHT beyond cancelTurnThreshold (max(48*1.25, 60) = 60px)
        h.engine.onTouchMove(0, 620f, 1000f, 1_020_000_000L)
        assertTrue(h.engine.isSwipeCancelled)
        assertTrue("enterDirectionCancelledVisual" in h.host.events)

        // Subsequent moves while direction-cancelled perform damped follow without re-arming
        h.engine.onTouchMove(0, 650f, 1000f, 1_040_000_000L)
        assertTrue(h.engine.isSwipeCancelled)

        h.engine.onTouchUp(650f, 1000f, h.clock.nowMs)
        assertTrue(h.host.performedActions.isEmpty())

        // Disable cancelOnOtherDirection: sliding from UP to RIGHT switches direction instead of cancelling
        h.host.ballSwipeCancelOnOtherDirection = false
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchMove(0, 500f, 920f, 2_000_000_000L) // UP
        h.engine.onTouchMove(0, 620f, 1000f, 2_020_000_000L) // RIGHT
        assertFalse(h.engine.isSwipeCancelled)
        assertEquals(SwipeDirection.RIGHT, h.engine.swipeDirection)
        h.engine.onTouchUp(620f, 1000f, h.clock.nowMs)
        assertEquals(listOf(PadAction.RECENTS), h.host.performedActions)
    }

    // ───────────────────────── 4. Long-Swipe Continuous Repeat ─────────────────────────

    private fun repeatingLongSwipe(action: PadAction): Harness {
        val h = Harness()
        h.host.ballLongSwipeMode = BallLongSwipeMode.DISTANCE
        h.host.longSwipeActions[SwipeDirection.UP] = action
        h.host.longSwipeRepeatEnabled[SwipeDirection.UP] = true
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchMove(0, 500f, 820f, h.clock.nowMs * 1_000_000L)
        assertEquals("Expected immediate initial fire for $action", listOf(action), h.host.performedActions)
        assertTrue("Expected pulled window offset for $action", h.host.windowY != h.host.anchorY)
        return h
    }

    @Test
    fun missingReleaseStopsRepeatAfterInactivityAndAllowsNextTouchForAllRepeatableActions() {
        val repeatable = PadAction.entries.filter { isBallLongSwipeRepeatableAction(it) }
        assertEquals(listOf(PadAction.VOLUME_UP, PadAction.VOLUME_DOWN, PadAction.BACK), repeatable)
        for (action in repeatable) {
            val h = repeatingLongSwipe(action)
            h.scheduler.advanceBy(8_000L)
            h.engine.onTouchMove(0, 500f, 819f, h.clock.nowMs * 1_000_000L)
            h.scheduler.advanceBy(3_000L)
            assertTrue("Move should refresh inactivity window for $action", h.engine.isTouchDown)
            h.scheduler.advanceBy(8_000L)
            assertFalse("Inactivity timeout must stop repeat for $action", h.engine.isTouchDown)
            assertEquals("Ball must return to anchor after timeout for $action", h.host.anchorY, h.host.windowY)
            assertEquals("No pending timers after timeout for $action", 0, h.scheduler.pendingCount())
            val count = h.host.performedActions.size
            assertTrue("Every fired action must match $action", h.host.performedActions.all { it == action })
            h.engine.onTouchUp(500f, 819f, h.clock.nowMs)
            assertEquals("Late release after timeout must not fire extra $action", count, h.host.performedActions.size)
            assertTrue("Next touch must recover cleanly for $action", h.engine.onTouchDown(1, 500f, 1000f, h.clock.nowMs))
        }
    }

    @Test
    fun detachPassThroughAndPointerReleaseStopActiveRepeatForAllRepeatableActions() {
        val repeatable = PadAction.entries.filter { isBallLongSwipeRepeatableAction(it) }
        assertEquals(listOf(PadAction.VOLUME_UP, PadAction.VOLUME_DOWN, PadAction.BACK), repeatable)
        for (action in repeatable) {
            for (path in 0..2) {
                val h = repeatingLongSwipe(action)
                when (path) {
                    0 -> h.engine.onWindowDetached()
                    1 -> h.engine.onEnterPassThrough()
                    else -> {
                        h.host.isPassThroughActive = true
                        assertTrue(h.engine.onPointerUp(0, 500f, 820f, h.clock.nowMs))
                    }
                }
                if (path != 0) assertEquals("Path $path must snap ball back for $action", h.host.anchorY, h.host.windowY)
                assertFalse("Path $path must clear touchDown for $action", h.engine.isTouchDown)
                assertEquals("Path $path must clear timers for $action", 0, h.scheduler.pendingCount())
                h.scheduler.advanceBy(2_000L)
                assertEquals("Path $path must stop repeat for $action", listOf(action), h.host.performedActions)
            }
        }
    }

    @Test
    fun nonRepeatableBallLongSwipeActionsNeverRepeatAndTerminateCleanlyAcrossAllActions() {
        val nonRepeatable = PadAction.BALL_ACTIONS.filter { !isBallLongSwipeRepeatableAction(it) }
        assertTrue(PadAction.PAGE_UP in nonRepeatable)
        assertTrue(PadAction.PAGE_DOWN in nonRepeatable)
        assertTrue(PadAction.PAGE_LEFT in nonRepeatable)
        assertTrue(PadAction.PAGE_RIGHT in nonRepeatable)
        for (action in nonRepeatable) {
            // 1. Even if repeat flag is flipped on, holding in LONG never repeats; normal release fires at most once
            val release = Harness()
            release.host.ballLongSwipeMode = BallLongSwipeMode.DISTANCE
            release.host.shortSwipeActions[SwipeDirection.UP] = PadAction.NONE
            release.host.longSwipeActions[SwipeDirection.UP] = action
            release.host.longSwipeRepeatEnabled[SwipeDirection.UP] = true
            release.engine.onTouchDown(0, 500f, 1000f, release.clock.nowMs)
            release.engine.onTouchMove(0, 500f, 820f, release.clock.nowMs * 1_000_000L)
            release.scheduler.advanceBy(2_000L)
            assertTrue("Non-repeatable $action must not fire while held", release.host.performedActions.isEmpty())
            assertEquals("Non-repeatable $action must schedule zero repeat timers", 0, release.scheduler.pendingCount())
            release.engine.onTouchUp(500f, 820f, release.clock.nowMs)
            val expectedOnRelease = if (action == PadAction.NONE) emptyList() else listOf(action)
            assertEquals("Release should fire $action exactly once", expectedOnRelease, release.host.performedActions)
            assertFalse(release.engine.isTouchDown)
            assertEquals(release.host.anchorY, release.host.windowY)

            // 2. Cancel / pass-through / detach while pulled into LONG never commits action and leaves zero stuck state
            for (path in 0..2) {
                val h = Harness()
                h.host.ballLongSwipeMode = BallLongSwipeMode.DISTANCE
                h.host.shortSwipeActions[SwipeDirection.UP] = PadAction.NONE
                h.host.longSwipeActions[SwipeDirection.UP] = action
                h.host.longSwipeRepeatEnabled[SwipeDirection.UP] = true
                h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
                h.engine.onTouchMove(0, 500f, 820f, h.clock.nowMs * 1_000_000L)
                when (path) {
                    0 -> h.engine.onTouchCancel()
                    1 -> h.engine.onEnterPassThrough()
                    else -> h.engine.onWindowDetached()
                }
                h.scheduler.advanceBy(2_000L)
                assertTrue("Aborted path $path must not fire $action", h.host.performedActions.isEmpty())
                assertFalse("Aborted path $path must clear touchDown for $action", h.engine.isTouchDown)
                assertEquals("Aborted path $path must clear timers for $action", 0, h.scheduler.pendingCount())
                if (path != 2) {
                    assertEquals("Aborted path $path must return window to anchor for $action", h.host.anchorY, h.host.windowY)
                }
            }
        }
    }

    @Test
    fun longSwipeRepeatFiresInitialAndPeriodicRepeatsAndSuppressesReleaseDuplicate() {
        val h = Harness()
        h.host.ballLongSwipeMode = BallLongSwipeMode.DISTANCE
        h.host.shortSwipeActions[SwipeDirection.UP] = PadAction.VOLUME_UP
        h.host.longSwipeActions[SwipeDirection.UP] = PadAction.VOLUME_UP
        h.host.longSwipeDistanceDp[SwipeDirection.UP] = 72 // 144px
        h.host.longSwipeRepeatEnabled[SwipeDirection.UP] = true
        h.host.ballLongSwipeRepeatIntervalMs = 150

        val intervalMs = resolveBallLongSwipeRepeatIntervalMs(150)
        val initialDelayMs = resolveBallLongSwipeRepeatInitialDelayMs(intervalMs)

        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchMove(0, 500f, 820f, 1_000_000_000L) // 180px -> LONG, immediate 1st fire
        assertEquals(1, h.host.performedActions.size)

        h.scheduler.advanceBy(initialDelayMs)
        assertEquals(2, h.host.performedActions.size)
        assertEquals(1, h.host.hapticEdgeTickCount)

        h.scheduler.advanceBy(intervalMs * 2L)
        assertEquals(4, h.host.performedActions.size)

        // Release in LONG: suppressed (stays 4, no duplicate 5th action)
        h.engine.onTouchUp(500f, 820f, h.clock.nowMs)
        assertEquals(4, h.host.performedActions.size)
        assertEquals(0, h.scheduler.pendingCount())
    }

    @Test
    fun repeatPullbackStaysPausedUntilDeliberateOutwardMove() {
        for (mode in BallLongSwipeMode.entries) {
            val h = Harness()
            h.startSwipe(mode, repeat = true)
            h.moveUp(if (mode == BallLongSwipeMode.HOLD) 140f else 220f)
            if (mode == BallLongSwipeMode.HOLD) h.scheduler.advanceBy(340L)
            assertEquals(listOf(PadAction.VOLUME_UP), h.host.performedActions)
            if (mode != BallLongSwipeMode.HOLD) {
                h.moveUp(196f) // Pullback can stop a repeat even above the distance threshold.
                assertEquals(BallSwipeStage.SHORT, h.engine.swipeStage)
            }
            h.moveUp(60f)
            h.moveUp(65f)
            h.scheduler.advanceBy(650L)
            assertEquals(BallSwipeStage.SHORT, h.engine.swipeStage)
            assertEquals(listOf(PadAction.VOLUME_UP), h.host.performedActions)
            h.moveUp(200f)
            if (mode == BallLongSwipeMode.HOLD) h.scheduler.advanceBy(340L)
            assertEquals(2, h.host.performedActions.size)
            h.engine.onTouchUp(500f, 800f, h.clock.nowMs)
            assertEquals(2, h.host.performedActions.size)
            assertEquals(0, h.scheduler.pendingCount())
        }
    }

    @Test
    fun longSwipeRepeatStopsOnRetractAndSuppressesShortSwipeOnRelease() {
        val h = Harness()
        h.host.ballLongSwipeMode = BallLongSwipeMode.DISTANCE
        h.host.shortSwipeActions[SwipeDirection.UP] = PadAction.HOME
        h.host.longSwipeActions[SwipeDirection.UP] = PadAction.VOLUME_UP
        h.host.longSwipeDistanceDp[SwipeDirection.UP] = 72
        h.host.longSwipeRepeatEnabled[SwipeDirection.UP] = true

        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchMove(0, 500f, 820f, 1_000_000_000L) // enters LONG -> fires 1st repeat
        assertEquals(listOf(PadAction.VOLUME_UP), h.host.performedActions)

        // Retract to SHORT -> stops repeat timer
        h.engine.onTouchMove(0, 500f, 930f, 1_020_000_000L)
        h.scheduler.advanceBy(1_000L)
        assertEquals(listOf(PadAction.VOLUME_UP), h.host.performedActions)

        // Release while retracted in SHORT -> must NOT fire short swipe HOME
        h.engine.onTouchUp(500f, 930f, h.clock.nowMs)
        assertEquals(listOf(PadAction.VOLUME_UP), h.host.performedActions)
        assertEquals(0, h.scheduler.pendingCount())
    }

    // ───────────────────────── 5. Radial Menu Drag Handoff ─────────────────────────

    @Test
    fun radialDragSessionHandoffUpdatesHoverFinishesOnUpAndDismissesOnCancel() {
        val h = Harness()
        h.host.configurePressSchedule(heavy = PadAction.QUICK_TOOLS, longPress = PadAction.NONE, heavyMs = 200)
        h.host.ballRadialInteractionMode = BallRadialInteractionMode.HYBRID

        // Open radial drag session via heavy press
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(h.host.ballScheduledHeavyPressMs)
        assertTrue(h.host.isRadialDragSession)

        // MOVE routes directly to radial hover
        h.engine.onTouchMove(0, 620f, 900f, 1_000_000_000L)
        assertEquals(listOf(620f to 900f), h.host.radialHovers)

        // UP delegates to finishRadialDragSessionOnRelease
        h.host.finishRadialResetsUnbound = true
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs)
        assertEquals(500f to 1000f, h.host.radialHovers.last())
        assertTrue("finishRadialDragSessionOnRelease" in h.host.events)
        assertFalse(h.engine.isLongPressTriggered)
        assertFalse(h.engine.isTouchDown)
        assertEquals(1, h.host.snapBackCount)

        // CANCEL dismisses radial immediately
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(h.host.ballScheduledHeavyPressMs)
        h.engine.onTouchCancel()
        assertEquals(1, h.host.radialDismissImmediateCount)
        assertFalse(h.engine.isTouchDown)
    }

    @Test
    fun onRadialNonDragSessionOpenedClearsTouchAndPressFlags() {
        val h = Harness()
        h.host.configurePressSchedule(heavy = PadAction.QUICK_TOOLS, longPress = PadAction.NONE, heavyMs = 200)
        h.host.ballRadialInteractionMode = BallRadialInteractionMode.TAP_ONLY

        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(h.host.ballScheduledHeavyPressMs)
        h.engine.onRadialNonDragSessionOpened()
        h.engine.onRadialBoundOpen(dragSession = false)

        assertFalse(h.engine.isTouchDown)
        assertFalse(h.engine.isLongPressTriggered)
        assertFalse(h.engine.isHeavyPressArmed)
        assertFalse(h.engine.isHeavyPressCancelled)
        assertTrue("radialBoundOpen(false)" in h.host.events)
    }

    // ───────────────────────── 6. Pass-Through, Simple Mode, Multi-Pointer & Suspension ─────────────────────────

    @Test
    fun passThroughResetsActiveTapWithoutPhantomActionAndSuppressesTouches() {
        val h = Harness()
        h.host.ballActionSingleTap = PadAction.BACK
        h.host.ballActionDoubleTap = PadAction.MINIMIZE

        // First tap leaves waiting-for-double-tap timer pending
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs + 20L)
        assertTrue(h.engine.isWaitingForDoubleTap)
        assertEquals(1, h.scheduler.pendingCount())

        // Enter pass-through: cancels timer & resets flag without firing BACK
        h.host.isPassThroughActive = true
        h.engine.onEnterPassThrough()
        assertFalse(h.engine.isWaitingForDoubleTap)
        assertFalse(h.engine.isTouchDown)
        assertEquals(0, h.scheduler.pendingCount())
        h.scheduler.advanceBy(1_000L)
        assertTrue(h.host.performedActions.isEmpty())

        // Touches while pass-through active and idle are not consumed
        assertFalse(h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs))
        assertFalse(h.engine.onTouchMove(0, 510f, 1010f, 1_000_000_000L))
        assertFalse(h.engine.onPointerUp(0, 510f, 1010f, h.clock.nowMs))
        assertFalse(h.engine.onTouchUp(510f, 1010f, h.clock.nowMs))
        assertFalse(h.engine.onTouchCancel())

        // Active touch started before pass-through gets cancelled on UP during pass-through
        h.host.isPassThroughActive = false
        assertTrue(h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs))
        h.host.isPassThroughActive = true
        assertTrue(h.engine.onTouchMove(0, 510f, 1000f, 2_000_000_000L))
        assertTrue(h.engine.onTouchUp(510f, 1000f, h.clock.nowMs))
        assertFalse(h.engine.isTouchDown)
        assertTrue(h.host.performedActions.isEmpty())
    }

    @Test
    fun armedMoveBallCanFinishDragOnReleaseAlone() {
        val h = Harness()
        h.host.configurePressSchedule(PadAction.MOVE_BALL, PadAction.HOME)
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.scheduler.advanceBy(270L)
        assertTrue(h.engine.isHeavyPressArmed)
        h.engine.onTouchUp(600f, 950f, h.clock.nowMs)
        assertEquals(580, h.host.anchorX)
        assertEquals(950, h.host.anchorY)
        assertFalse(h.engine.isDragging)
        assertTrue(h.host.performedActions.isEmpty())
    }

    @Test
    fun dragUsesActiveReleaseCoordinatesWithOrWithoutIntermediateMoves() {
        for (simple in listOf(true, false)) {
            for (withMove in listOf(true, false)) {
                for (pointerUp in listOf(true, false)) {
                    val h = Harness()
                    h.host.ballGesturesEnabled = !simple
                    h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
                    h.scheduler.advanceBy(if (simple) 10L else 460L)
                    if (withMove) h.moveUp(0f, 60f)
                    if (pointerUp) {
                        h.engine.onPointerUp(0, 600f, 950f, h.clock.nowMs + 10L)
                    } else {
                        h.engine.onTouchUp(600f, 950f, h.clock.nowMs + 10L)
                    }
                    assertTrue(h.host.performedActions.isEmpty())
                    assertEquals(580, h.host.anchorX)
                    assertEquals(950, h.host.anchorY)
                    assertEquals(1, h.host.keepInBoundsCount)
                }
            }
        }
    }

    @Test
    fun simpleTouchModeHandlesTapDragAndCancel() {
        val h = Harness()
        h.host.ballGesturesEnabled = false

        // Tap -> immediate MINIMIZE
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchUp(502f, 1001f, h.clock.nowMs + 20L)
        assertEquals(listOf(PadAction.MINIMIZE), h.host.performedActions)
        assertEquals(1, h.host.clickCount)

        // Drag -> moves window and calls keepInBounds on UP without firing MINIMIZE
        h.host.performedActions.clear()
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchMove(0, 600f, 1120f, 1_000_000_000L)
        assertEquals(580, h.host.windowX)
        assertEquals(1120, h.host.windowY)
        h.engine.onTouchUp(600f, 1120f, h.clock.nowMs + 50L)
        assertTrue(h.host.performedActions.isEmpty())
        assertEquals(1, h.host.keepInBoundsCount)

        // PointerUp for active pointer taps cleanly; non-active pointer is ignored
        h.engine.onTouchDown(3, 500f, 1000f, h.clock.nowMs)
        h.engine.onPointerUp(9, 500f, 1000f, h.clock.nowMs + 10L)
        assertTrue(h.engine.isTouchDown)
        h.engine.onPointerUp(3, 500f, 1000f, h.clock.nowMs + 20L)
        assertFalse(h.engine.isTouchDown)
        assertEquals(listOf(PadAction.MINIMIZE), h.host.performedActions)

        // Cancel calls keepInBounds
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchCancel()
        assertFalse(h.engine.isTouchDown)
        assertEquals(2, h.host.keepInBoundsCount)
    }

    @Test
    fun suspensionPreservesIntentionalRelocationInSimpleMode() {
        val h = Harness()
        h.host.ballGesturesEnabled = false
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchMove(0, 600f, 1000f, 1_010_000_000L)
        h.engine.onSuspension()
        assertEquals(580, h.host.anchorX)
        assertEquals(h.host.anchorX, h.host.windowX)
        assertTrue(h.host.performedActions.isEmpty())
    }

    @Test
    fun multiPointerAndLifecycleSuspensionCancelAllTimersWithZeroStuckState() {
        val h = Harness()
        h.host.configurePressSchedule(heavy = PadAction.HOME, longPress = PadAction.MOVE_BALL, heavyMs = 200, longMs = 500)
        h.host.ballLongSwipeMode = BallLongSwipeMode.HYBRID
        h.host.longSwipeActions[SwipeDirection.UP] = PadAction.VOLUME_UP
        h.host.longSwipeRepeatEnabled[SwipeDirection.UP] = true

        // Non-active pointer move & pointerUp are ignored
        h.engine.onTouchDown(7, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchMove(99, 500f, 800f, 1_000_000_000L)
        assertEquals(BallSwipeStage.IDLE, h.engine.swipeStage)
        h.engine.onPointerUp(99, 500f, 800f, h.clock.nowMs)
        assertTrue(h.engine.isTouchDown)
        assertEquals(7, h.engine.activePointerId)

        // Active pointer enters SHORT (schedules hold timer) then suspension clears everything
        h.engine.onTouchMove(7, 500f, 920f, 1_010_000_000L)
        assertTrue(h.scheduler.pendingCount() > 0)
        assertTrue(h.host.windowY != h.host.anchorY)
        h.engine.onSuspension()
        assertEquals(h.host.anchorY, h.host.windowY)
        assertEquals(h.host.anchorX, h.host.windowX)
        assertEquals(0, h.host.keepInBoundsCount)
        assertEquals(0, h.scheduler.pendingCount())
        assertFalse(h.engine.isTouchDown)
        assertEquals(FloatingBallGestureEngine.INVALID_POINTER_ID, h.engine.activePointerId)
        assertFalse(h.engine.isDragging)
        assertFalse(h.engine.isWaitingForDoubleTap)
        assertFalse(h.engine.isDoubleTapArmed)
        assertFalse(h.engine.isHeavyPressArmed)
        assertFalse(h.engine.isLongPressTriggered)
        assertEquals(BallSwipeStage.IDLE, h.engine.swipeStage)
        assertNull(h.engine.swipeDirection)

        // onPanelRemoved also clears all timers (including active repeat timer)
        h.engine.onTouchDown(1, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchMove(1, 500f, 800f, 2_000_000_000L) // enters LONG + schedules repeat
        assertTrue(h.scheduler.pendingCount() > 0)
        h.engine.onPanelRemoved()
        assertEquals(0, h.scheduler.pendingCount())
        assertFalse(h.engine.isTouchDown)
        assertEquals(BallSwipeStage.IDLE, h.engine.swipeStage)

        // Advance time after removal: zero callbacks fire
        val countBefore = h.host.performedActions.size
        h.scheduler.advanceBy(5_000L)
        assertEquals(countBefore, h.host.performedActions.size)
    }

    @Test
    fun touchDownClampsStaleLandscapeAnchorToLivePortraitBoundsBeforeDrag() {
        // Gesture mode: ball previously placed at landscape X=2100 on 2400x1080, screen wakes in portrait 1080x2400
        val h = Harness()
        h.host.screenW = 2400
        h.host.screenH = 1080
        h.host.frameSizePx = 120
        h.host.anchorX = 2100
        h.host.anchorY = 400
        h.host.windowX = 2100
        h.host.windowY = 400
        h.host.onSyncScreenBounds = {
            h.host.screenW = 1080
            h.host.screenH = 2400
        }

        h.engine.onTouchDown(0, 960f, 460f, h.clock.nowMs)
        // Anchor is immediately clamped to portrait maxX = 1080 - 120 = 960 instead of staying at stale 2100
        assertEquals(960, h.host.anchorX)
        assertEquals(400, h.host.anchorY)
        assertEquals(960, h.host.windowX)

        // Hold to enter drag mode, then drag left and down past old landscape height (1080)
        h.scheduler.advanceBy(450L)
        assertTrue(h.engine.isDragging)
        h.engine.onTouchMove(0, 760f, 1860f, 1_000_000_000L)
        assertEquals(760, h.host.windowX)
        assertEquals(1800, h.host.windowY)
        h.engine.onTouchUp(760f, 1860f, h.clock.nowMs + 50L)
        assertEquals(760, h.host.anchorX)
        assertEquals(1800, h.host.anchorY)

        // Simple mode also clamps stale landscape start coords on touchDown
        val simple = Harness()
        simple.host.ballGesturesEnabled = false
        simple.host.screenW = 2400
        simple.host.screenH = 1080
        simple.host.frameSizePx = 120
        simple.host.anchorX = 2100
        simple.host.anchorY = 400
        simple.host.windowX = 2100
        simple.host.windowY = 400
        simple.host.onSyncScreenBounds = {
            simple.host.screenW = 1080
            simple.host.screenH = 2400
        }

        simple.engine.onTouchDown(0, 960f, 460f, simple.clock.nowMs)
        simple.engine.onTouchMove(0, 760f, 1860f, 1_000_000_000L)
        assertEquals(760, simple.host.windowX)
        assertEquals(1800, simple.host.windowY)
        simple.engine.onTouchUp(760f, 1860f, simple.clock.nowMs + 50L)
        assertEquals(760, simple.host.anchorX)
        assertEquals(1800, simple.host.anchorY)
    }

    @Test
    fun releaseAloneCanCancelTurnOrRetractWithoutStartingRepeat() {
        fun release(y: Float, endX: Float, endY: Float, cancel: Boolean = true): List<PadAction> {
            val h = Harness()
            h.host.ballSwipeCancelOnReturn = cancel
            h.host.ballSwipeCancelOnOtherDirection = true
            h.host.shortSwipeActions[SwipeDirection.UP] = PadAction.HOME
            h.host.longSwipeActions[SwipeDirection.UP] = PadAction.RECENTS
            h.host.longSwipeDistanceDp[SwipeDirection.UP] = 72
            h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
            h.engine.onTouchMove(0, 500f, y, 1_000_000_000L)
            h.engine.onPointerUp(0, endX, endY, h.clock.nowMs + 20L)
            h.scheduler.advanceBy(1000L)
            return h.host.performedActions
        }
        assertTrue(release(920f, 500f, 995f).isEmpty())
        assertTrue(release(800f, 500f, 995f).isEmpty())
        assertTrue(release(920f, 620f, 1000f).isEmpty())
        assertEquals(listOf(PadAction.HOME), release(920f, 500f, 995f, cancel = false))
        assertEquals(listOf(PadAction.HOME), release(800f, 500f, 930f))
        assertEquals(listOf(PadAction.RECENTS), release(920f, 500f, 800f))
    }

    @Test
    fun canceledActivePointerUpAbortsBothGestureAndSimpleModesWithoutTriggeringActions() {
        // 1. Gesture mode: active pointer canceled during swipe -> NO action triggered
        val h = Harness()
        h.host.ballActionSingleTap = PadAction.BACK
        h.host.shortSwipeActions[SwipeDirection.UP] = PadAction.HOME
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchMove(0, 500f, 900f, (h.clock.nowMs + 10L) * 1_000_000L)
        // Secondary pointer canceled -> ignored
        h.engine.onPointerUp(pointerId = 1, rawX = 500f, rawY = 900f, eventTimeMs = h.clock.nowMs + 10L, canceled = true)
        assertTrue(h.engine.isTouchDown)
        // Active pointer canceled -> aborts swipe cleanly without performing HOME or BACK
        h.engine.onPointerUp(pointerId = 0, rawX = 500f, rawY = 900f, eventTimeMs = h.clock.nowMs + 20L, canceled = true)
        h.scheduler.advanceBy(1_000L)
        assertFalse(h.engine.isTouchDown)
        assertTrue("Canceled pointer-up must not execute swipe or tap action", h.host.performedActions.isEmpty())

        // 2. Simple mode: active pointer canceled on tap -> must NOT expand panel via MINIMIZE
        val simple = Harness()
        simple.host.ballGesturesEnabled = false
        simple.engine.onTouchDown(0, 500f, 1000f, simple.clock.nowMs)
        simple.engine.onPointerUp(pointerId = 0, rawX = 500f, rawY = 1000f, eventTimeMs = simple.clock.nowMs + 20L, canceled = true)
        assertFalse(simple.engine.isTouchDown)
        assertTrue("Canceled pointer-up in simple mode must not perform MINIMIZE", simple.host.performedActions.isEmpty())
    }

    @Test
    fun stage2LongPressRadialPassThroughCancelDragCancelAndReturnResetPathsWorkCleanly() {
        // 1. Stage-2 long press bound to QUICK_TOOLS opens radial menu
        val h1 = Harness()
        h1.host.configurePressSchedule(heavy = PadAction.HOME, longPress = PadAction.QUICK_TOOLS, heavyMs = 200, longMs = 500)
        h1.host.ballRadialInteractionMode = BallRadialInteractionMode.HYBRID
        h1.engine.onTouchDown(0, 500f, 1000f, h1.clock.nowMs)
        h1.scheduler.advanceBy(h1.host.ballScheduledLongPressMs)
        assertEquals(listOf(true to PadAction.QUICK_TOOLS), h1.host.radialShows)

        // 2. Dragging in gesture mode then ACTION_CANCEL triggers animateExitDragModeOnCancel
        val h2 = Harness()
        h2.host.configurePressSchedule(heavy = PadAction.MOVE_BALL, longPress = PadAction.NONE, heavyMs = 200)
        h2.engine.onTouchDown(0, 500f, 1000f, h2.clock.nowMs)
        h2.scheduler.advanceBy(h2.host.ballScheduledHeavyPressMs)
        assertTrue(h2.engine.isDragging)
        assertTrue(h2.engine.onTouchCancel())
        assertFalse(h2.engine.isDragging)
        assertTrue("exitDragCancel" in h2.host.events || h2.host.keepInBoundsCount >= 1)

        // 3. onTouchCancel during pass-through while touch is down suppresses and flushes
        val h3 = Harness()
        h3.engine.onTouchDown(0, 500f, 1000f, h3.clock.nowMs)
        h3.host.isPassThroughActive = true
        assertTrue(h3.engine.onTouchCancel())
        assertFalse(h3.engine.isTouchDown)
        h3.host.isPassThroughActive = false

        // 4. Swipe out (pulls ball visually), then return back to center with cancelOnReturn=false -> resets pulled visual
        val h4 = Harness()
        h4.host.ballSwipeCancelOnReturn = false
        h4.host.shortSwipeActions[SwipeDirection.UP] = PadAction.HOME
        h4.engine.onTouchDown(0, 500f, 1000f, h4.clock.nowMs)
        h4.engine.onTouchMove(0, 500f, 900f, (h4.clock.nowMs + 10L) * 1_000_000L)
        h4.engine.onTouchMove(0, 500f, 1000f, (h4.clock.nowMs + 20L) * 1_000_000L)
        h4.engine.onTouchUp(500f, 1000f, h4.clock.nowMs + 30L)
        assertFalse(h4.engine.isTouchDown)
    }

    @Test
    fun accessibilityClickCancelsPendingSingleTapTimerWithoutDuplicatingAction() {
        val h = Harness()
        h.host.ballActionSingleTap = PadAction.BACK
        h.host.ballActionDoubleTap = PadAction.HOME
        h.engine.onTouchDown(0, 500f, 1000f, h.clock.nowMs)
        h.engine.onTouchUp(500f, 1000f, h.clock.nowMs + 40L)
        assertTrue(h.engine.isWaitingForDoubleTap)

        // Accessibility ACTION_CLICK runs before single-tap timeout expires.
        h.engine.onAccessibilityClick()
        assertFalse(h.engine.isWaitingForDoubleTap)
        h.scheduler.advanceBy(1_000L)
        assertTrue("Pending single-tap action must be cancelled by accessibility click", h.host.performedActions.isEmpty())
    }
}
