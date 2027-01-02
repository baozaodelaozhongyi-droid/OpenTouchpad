package io.github.opentouchpad.service

import io.github.opentouchpad.BALL_ALL_DIR_MASK
import io.github.opentouchpad.BALL_DOUBLE_TAP_GRACE_MS
import io.github.opentouchpad.BALL_LONG_SWIPE_EDGE_MARGIN_DP
import io.github.opentouchpad.BALL_LONG_SWIPE_MIN_GAP_DP
import io.github.opentouchpad.BallLongSwipeMode
import io.github.opentouchpad.BallRadialInteractionMode
import io.github.opentouchpad.BallSwipeStage
import io.github.opentouchpad.BallSwipeTrackMode
import io.github.opentouchpad.BallSwipeTracker
import io.github.opentouchpad.BallSwipeTransition
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.SwipeDirection
import io.github.opentouchpad.clampCoordToScreen
import io.github.opentouchpad.computeBallDeformationInto
import io.github.opentouchpad.computeDampedSwipeOffsetInto
import io.github.opentouchpad.computeDragMotionStateInto
import io.github.opentouchpad.computeVrrEmaAlpha
import io.github.opentouchpad.isBallLongSwipeEdgeConstrained
import io.github.opentouchpad.isBallRadialMenuAction
import io.github.opentouchpad.isBallSecondTapDownWithinWindow
import io.github.opentouchpad.lerpAngleDeg
import io.github.opentouchpad.projectBallSwipeVectorInto
import io.github.opentouchpad.resolveBallArmedPressCancelSlopPx
import io.github.opentouchpad.resolveBallCancelThreshold
import io.github.opentouchpad.resolveBallDoubleTapTimeoutMs
import io.github.opentouchpad.resolveBallEffectiveSwipeDistPx
import io.github.opentouchpad.resolveBallLongSwipeRepeatInitialDelayMs
import io.github.opentouchpad.resolveBallLongSwipeRepeatIntervalMs
import io.github.opentouchpad.resolveBallLongSwipeRetractThresholdPx
import io.github.opentouchpad.resolveBallLongSwipeThresholdPx
import io.github.opentouchpad.resolveBallSwipeDirection
import io.github.opentouchpad.resolveBallSwipePullScale
import io.github.opentouchpad.resolveBallTapSlopPx
import io.github.opentouchpad.shouldAllowBallLongSwipeDistance
import io.github.opentouchpad.shouldAllowBallLongSwipeHold
import io.github.opentouchpad.shouldCancelBallLongPress
import io.github.opentouchpad.shouldPromoteBallSwipeToLongOnRelease
import io.github.opentouchpad.shouldScheduleBallHeavyPress
import io.github.opentouchpad.shouldStartBallDragImmediatelyOnHeavyPress
import io.github.opentouchpad.shouldSuppressBallReleaseActionAfterRepeat
import io.github.opentouchpad.shouldTreatBallReleaseAsDoubleTap
import io.github.opentouchpad.shouldTreatBallReleaseAsSingleTap
import kotlin.math.hypot
import kotlin.math.roundToInt

internal fun resolveBallRadialDragStart(interactionMode: BallRadialInteractionMode): Boolean =
    interactionMode != BallRadialInteractionMode.TAP_ONLY

internal fun shouldShowBallRadialOnHeavyPressTimeout(
    heavyAction: PadAction,
    longPressAction: PadAction,
): Boolean = isBallRadialMenuAction(heavyAction) && longPressAction == PadAction.NONE

internal fun shouldSuppressBallTouchWhilePassThrough(
    ballTouchDown: Boolean,
    isDraggingBall: Boolean,
    ballLongPressTriggered: Boolean,
    ballHeavyPressArmed: Boolean,
    ballHeavyPressCancelled: Boolean,
    isWaitingForDoubleTap: Boolean,
    ballDoubleTapArmed: Boolean,
): Boolean = ballTouchDown ||
    isDraggingBall ||
    ballLongPressTriggered ||
    ballHeavyPressArmed ||
    ballHeavyPressCancelled ||
    isWaitingForDoubleTap ||
    ballDoubleTapArmed

internal fun shouldResetBallStateOnEnterPassThrough(
    ballTouchDown: Boolean,
    isWaitingForDoubleTap: Boolean,
    ballDoubleTapArmed: Boolean,
    ballHeavyPressArmed: Boolean,
): Boolean = ballTouchDown ||
    isWaitingForDoubleTap ||
    ballDoubleTapArmed ||
    ballHeavyPressArmed

internal fun resolveBallEffectiveSlopPx(rawSlopPx: Float, swipeThresholdPx: Float): Float =
    if (swipeThresholdPx > 0f) minOf(rawSlopPx, swipeThresholdPx * 0.8f) else rawSlopPx

// HYBRID triggers on the first completed path. Use the input uptime clock
// rather than the system animation scale to show the same deadline.
internal fun resolveBallChargeProgress(distance: Float, startMs: Long, dueMs: Long, nowMs: Long): Float {
    val timed = if (dueMs > startMs) (nowMs - startMs).toFloat() / (dueMs - startMs) else 0f
    return maxOf(distance, timed).coerceIn(0f, 1f)
}

internal interface BallGestureBindings {
    val ballGesturesEnabled: Boolean
    val ballActionSingleTap: PadAction
    val ballActionDoubleTap: PadAction
    val ballActionHeavyPress: PadAction
    val ballActionLongPress: PadAction
    val ballScheduledHeavyPressMs: Long
    val ballScheduledLongPressMs: Long
    val ballDiagonalSwipesEnabled: Boolean
    val ballSwipeTrackMode: BallSwipeTrackMode
    val ballSwipeCancelOnReturn: Boolean
    val ballSwipeCancelOnOtherDirection: Boolean
    val ballSwipeSmartSectors: Boolean
    val ballActiveDirectionMask: Int
    val ballSwipeCardinalSectorDeg: Int
    val ballLongSwipeMode: BallLongSwipeMode
    val ballRadialInteractionMode: BallRadialInteractionMode
    val ballLongSwipeRepeatIntervalMs: Int

    fun resolveBallShortSwipeAction(dir: SwipeDirection): PadAction
    fun resolveBallLongSwipeAction(dir: SwipeDirection): PadAction
    fun resolveBallLongSwipeHoldMs(dir: SwipeDirection): Int
    fun resolveBallLongSwipeDistanceDp(dir: SwipeDirection): Int
    fun isBallLongSwipeRepeatEffective(dir: SwipeDirection, action: PadAction): Boolean
}

internal interface BallGestureVisuals {
    fun setPressedVisual(pressed: Boolean)
    fun setRingHighlight(alphaByte: Int)
    fun setCharge(distance: Float, startMs: Long = 0L, dueMs: Long = 0L, continueHold: Boolean = false)
    fun setIconAction(action: PadAction)
    fun resetIconToDefault()
    fun onRadialBoundOpenVisual(dragSession: Boolean)
    fun animateHeavyPressArmed(action: PadAction)
    fun animateLongPressAction()
    fun animateLongSwipeHoldPop(bgScaleX: Float, bgScaleY: Float)
    fun animateEnterDragMode()
    fun applyDragMotion(
        rotation: Float,
        scaleX: Float,
        scaleY: Float,
        iconTx: Float,
        iconTy: Float,
        cancelRunningAnimators: Boolean,
    )
    fun animateDragHoverSettle()
    fun animateExitDragModeOnRelease()
    fun animateExitDragModeOnCancel()
    fun applySwipeDeformation(dx: Float, dy: Float, maxOffset: Float, scaleBoost: Float)
    fun resetDeformation(animated: Boolean, duration: Long = 220L)
    fun enterDirectionCancelledVisual()
    fun onClickPerformed()
}

internal interface BallGestureHints {
    fun showHeavyPressHint(action: PadAction)
    fun showLongPressHint(action: PadAction)
    fun showSwipeShortHint(dir: SwipeDirection, shortAct: PadAction, longAct: PadAction)
    fun showSwipeLongHint(dir: SwipeDirection, longAct: PadAction)
    fun showCancelledHint()
    fun hideHintPill(animated: Boolean, durationMs: Long = 120L)
    fun hideHintPillIfNotCancelled(animated: Boolean, durationMs: Long = 120L)
    fun updateHintPillPositionIfVisible(x: Int, y: Int, size: Int)
}

internal interface FloatingBallGestureHost {
    // Dimensions, metrics & environment
    val screenW: Int
    val screenH: Int
    val density: Float
    val scaledTouchSlopPx: Float
    val isPassThroughActive: Boolean
    val isRadialBoundToBall: Boolean
    val isRadialDragSession: Boolean

    fun currentFrameSizePx(): Int
    fun dpToPx(dp: Int): Int
    fun syncScreenBoundsIfChanged(rebuildNow: Boolean)
    fun flushPendingBoundsRebuild()
    fun flushCancelledTapsIfIdle()
    fun flushPendingLayoutsNow()

    // Window position & anchor / drag coordination
    var anchorX: Int
    var anchorY: Int
    fun currentWindowX(): Int?
    fun currentWindowY(): Int?
    fun resolveFallbackAnchorX(): Int
    fun resolveFallbackAnchorY(): Int
    fun snapWindowToAnchorImmediately()
    fun moveWindowBatched(x: Int, y: Int)
    fun keepInBounds()
    fun snapBackToAnchor()
    fun cancelSnapAnimator()

    // Radial menu coordination
    fun showRadialForAction(dragSession: Boolean, action: PadAction)
    fun dismissRadial(immediate: Boolean)
    fun updateRadialDragHover(rawX: Float, rawY: Float)
    fun finishRadialDragSessionOnRelease(
        onSessionConsumed: () -> Unit,
        onResetUnboundBall: () -> Unit,
    ): Boolean

    // Actions & haptics
    fun performAction(action: PadAction, withHaptic: Boolean)
    fun haptic()
    fun hapticLatch()
    fun hapticRelease()
    fun hapticEdgeTick()
    fun hapticLongPress()
    fun hapticCancel()
}

/**
 * 纯 JVM 可测的悬浮球手势与定时器状态机：
 * 1. 承载单击/双击窗口、一阶重按（拖拽/环形菜单/抬手触发）、二阶长按、四向/八向短滑与长滑（距离/停留/混合 + 持续触发）及极简模式完整流转；
 * 2. 所有 5 个定时 Runnable 统一经 [GestureDispatchScheduler] 派发并在取消、穿透、息屏、中断、移除时成对清理；
 * 3. 零 `android.*` 依赖，热路径复用固定基本类型数组，无额外堆分配。
 */
internal class FloatingBallGestureEngine(
    private val host: FloatingBallGestureHost,
    private val bindings: BallGestureBindings,
    private val visuals: BallGestureVisuals,
    private val hints: BallGestureHints,
    private val scheduler: GestureDispatchScheduler,
    private val clock: GestureClock,
) {
    companion object {
        const val INVALID_POINTER_ID = -1
        private const val LATE_TIMER_MS = 8L
        private const val INPUT_YIELD_MS = 16L
        private const val HOLD_SLOP_DP = 5f
        private const val ADJACENT_SLOP_DP = 3f
        private const val PULLBACK_DP = 10f
        const val BALL_RING_ALPHA_REST = 0x40
        const val BALL_RING_ALPHA_STAGE1 = 0x78
        const val BALL_RING_ALPHA_STAGE2 = 0x90
    }

    // 热路径零堆分配复用缓冲
    private val ballOffsetOut = FloatArray(2)
    private val ballRailVecOut = FloatArray(2)
    private val ballDeformOut = FloatArray(5)

    // 手势状态与坐标记录
    private var touchGeneration = 0L
    private var downEventTimeMs = 0L
    private var gestureMode = true
    private var heavyDelayMs = 0L
    private var longDelayMs = 0L
    private var heavyAction = PadAction.NONE
    private var longAction = PadAction.NONE
    private var singleAction = PadAction.NONE
    private var doubleAction = PadAction.NONE
    private var ballTouchDown = false
    private var ballActivePointerId = INVALID_POINTER_ID
    private var isDraggingBall = false
    private var ballLongPressTriggered = false
    private var ballHeavyPressArmed = false
    private var ballHeavyPressCancelled = false
    private var ballMoved = false
    private var lastBallTapTime = 0L
    private var isWaitingForBallDoubleTap = false
    private var ballDoubleTapArmed = false
    private var ballFromX = 0f
    private var ballFromY = 0f
    private var lastBallSwipeDx = 0f
    private var lastBallSwipeDy = 0f
    private var ballLongSwipeScaleBoost = 1f
    private var ballSwipeVisualPulled = false
    val shouldRestoreSwipePosition: Boolean get() = ballTouchDown && gestureMode && !isDraggingBall
    private var lastSwipeInputMs = 0L
    private var ballCancelledOffsetX = 0f
    private var ballCancelledOffsetY = 0f
    private var ballCancelledLastTimeNs = 0L
    private var ballDragStartX = 0
    private var ballDragStartY = 0
    private val ballSwipeTracker = BallSwipeTracker(0f, 0f)
    private var lastDragRawX = 0f
    private var lastDragRawY = 0f
    private var ballDragLastTimeNs = 0L
    private var ballDragVelocityX = 0f
    private var ballDragVelocityY = 0f
    private var ballDragCurrentRotation = 0f
    private var ballDragHoverSettled = true
    private var ballLongSwipeRepeatFired = false
    private var repeatPeakPx = 0f
    private var repeatPausedAtPx = -1f
    private var holdAnchorDx = 0f
    private var holdAnchorDy = 0f
    private var holdPeakPx = 0f
    private var holdStartMs = 0L
    private var holdDueMs = 0L

    // 只读状态查询
    val isTouchDown: Boolean get() = ballTouchDown
    val activePointerId: Int get() = ballActivePointerId
    val isDragging: Boolean get() = isDraggingBall
    val isWaitingForDoubleTap: Boolean get() = isWaitingForBallDoubleTap
    val isDoubleTapArmed: Boolean get() = ballDoubleTapArmed
    val isHeavyPressArmed: Boolean get() = ballHeavyPressArmed
    val isHeavyPressCancelled: Boolean get() = ballHeavyPressCancelled
    val isLongPressTriggered: Boolean get() = ballLongPressTriggered
    val longSwipeScaleBoost: Float get() = ballLongSwipeScaleBoost
    val swipeStage: BallSwipeStage get() = ballSwipeTracker.stage
    val swipeDirection: SwipeDirection? get() = ballSwipeTracker.activeDirection
    val isSwipeCancelled: Boolean get() = ballSwipeTracker.isCancelled

    fun resetVisualScaleBoost() {
        ballLongSwipeScaleBoost = 1f
    }

    // ───────────────────────── 定时 Runnable ─────────────────────────

    // Handler deadlines and input events share the uptime timebase, but not
    // a queue. A late callback can run before an older UP, MOVE or second DOWN.
    // Put it back in the future so input can drain. An on-time callback fires
    // immediately. Identity also rejects a removed callback already dequeued
    // during a previous touch, even if the pointer ID has since been reused.
    private inner class InputDeadline(private val fire: () -> Unit) {
        private var pending: Runnable? = null

        fun cancel() {
            val old = pending ?: return
            pending = null
            scheduler.removeCallbacks(old)
        }

        fun schedule(deadlineMs: Long) {
            cancel()
            // Probe one frame early. A stall ending exactly at the deadline
            // looks "on time" if we only ever post for the deadline itself.
            val probe = deadlineMs - INPUT_YIELD_MS
            val callback = object : Runnable {
                private var expected = probe
                private var due = deadlineMs

                override fun run() {
                    if (pending !== this) return
                    val now = clock.uptimeMillis()
                    if (now >= due && now - expected >= LATE_TIMER_MS) due = now + INPUT_YIELD_MS
                    if (now < due) {
                        expected = due
                        scheduler.postDelayed(this, due - now)
                        return
                    }
                    pending = null
                    fire()
                }
            }
            pending = callback
            scheduler.postDelayed(callback, (probe - clock.uptimeMillis()).coerceAtLeast(0L))
        }
    }

    private val singleTimer = InputDeadline(::commitPendingSingle)
    private val heavyTimer = InputDeadline(::onHeavyDeadline)
    private val longTimer = InputDeadline(::triggerLongPress)
    private val holdTimer = InputDeadline(::onSwipeHoldDeadline)

    private fun commitPendingSingle() {
        if (!isWaitingForBallDoubleTap) return
        isWaitingForBallDoubleTap = false
        if (!host.isPassThroughActive && singleAction != PadAction.NONE) {
            host.performAction(singleAction, withHaptic = false)
        }
        host.flushPendingBoundsRebuild()
    }

    private fun canPress(): Boolean =
        ballTouchDown && !ballMoved && !ballDoubleTapArmed && !isDraggingBall &&
            !ballLongPressTriggered && !ballHeavyPressCancelled && !host.isPassThroughActive &&
            !host.isRadialDragSession

    private fun onHeavyDeadline() {
        if (!canPress() || heavyAction == PadAction.NONE) return
        // If both deadlines matured during one stall, show only stage two.
        if (longDelayMs > 0L && clock.uptimeMillis() - downEventTimeMs >= longDelayMs) return
        val act = heavyAction
        if (shouldStartBallDragImmediatelyOnHeavyPress(act, longDelayMs)) {
            longTimer.cancel()
            ballHeavyPressArmed = false
            ballLongPressTriggered = true
            host.hapticLongPress()
            enterDragMode(ballFromX, ballFromY)
            return
        }
        if (shouldShowBallRadialOnHeavyPressTimeout(act, longAction)) {
            longTimer.cancel()
            ballHeavyPressArmed = false
            ballLongPressTriggered = true
            host.haptic()
            hints.hideHintPill(animated = false)
            visuals.setRingHighlight(BALL_RING_ALPHA_STAGE1)
            visuals.setIconAction(act)
            val startDrag = resolveBallRadialDragStart(bindings.ballRadialInteractionMode)
            host.showRadialForAction(dragSession = startDrag, action = act)
            return
        }
        ballHeavyPressArmed = true
        if (longDelayMs > 0L) {
            visuals.setCharge(0f, downEventTimeMs + heavyDelayMs, downEventTimeMs + longDelayMs)
        }
        host.haptic()
        visuals.setRingHighlight(BALL_RING_ALPHA_STAGE1)
        visuals.setIconAction(act)
        hints.showHeavyPressHint(act)
        visuals.animateHeavyPressArmed(act)
    }

    private fun triggerLongPress() {
        if (!canPress() || longAction == PadAction.NONE) return
        val act = longAction
        heavyTimer.cancel()
        ballHeavyPressArmed = false
        ballLongPressTriggered = true
        host.hapticLongPress()
        visuals.setCharge(if (act == PadAction.MOVE_BALL || isBallRadialMenuAction(act)) 0f else 1f)
        if (act == PadAction.MOVE_BALL) {
            enterDragMode(ballFromX, ballFromY)
        } else if (isBallRadialMenuAction(act)) {
            hints.hideHintPill(animated = false)
            visuals.setIconAction(act)
            visuals.setRingHighlight(BALL_RING_ALPHA_STAGE2)
            val startDrag = resolveBallRadialDragStart(bindings.ballRadialInteractionMode)
            host.showRadialForAction(dragSession = startDrag, action = act)
        } else {
            visuals.setIconAction(act)
            visuals.setRingHighlight(BALL_RING_ALPHA_STAGE2)
            hints.showLongPressHint(act)
            visuals.animateLongPressAction()
            host.performAction(act, withHaptic = false)
        }
    }

    // A stationary finger and a lost UP are indistinguishable without new input.
    private val repeatIdleTimeoutMs = 10_000L

    private val ballLongSwipeRepeatRunnable: Runnable = Runnable {
        if (!ballTouchDown ||
            host.isPassThroughActive ||
            isDraggingBall ||
            ballLongPressTriggered ||
            ballHeavyPressArmed ||
            ballHeavyPressCancelled ||
            ballSwipeTracker.stage != BallSwipeStage.LONG
        ) {
            return@Runnable
        }
        val dir = ballSwipeTracker.activeDirection ?: return@Runnable
        val longAct = bindings.resolveBallLongSwipeAction(dir)
        if (clock.uptimeMillis() - lastSwipeInputMs >= repeatIdleTimeoutMs) {
            onTouchCancel()
            return@Runnable
        }
        if (!bindings.isBallLongSwipeRepeatEffective(dir, longAct)) return@Runnable
        ballLongSwipeRepeatFired = true
        val generation = touchGeneration
        host.hapticEdgeTick()
        host.performAction(longAct, withHaptic = false)
        if (generation != touchGeneration || !ballTouchDown) return@Runnable
        val intervalMs = resolveBallLongSwipeRepeatIntervalMs(bindings.ballLongSwipeRepeatIntervalMs)
        scheduler.postDelayed(ballLongSwipeRepeatRunnable, intervalMs)
    }

    private fun cancelSwipeHold() {
        holdStartMs = 0L
        holdDueMs = 0L
        holdTimer.cancel()
    }

    private fun withinHoldSlop(dx: Float, dy: Float): Boolean =
        hypot(dx - holdAnchorDx, dy - holdAnchorDy) <= HOLD_SLOP_DP * host.density

    /** Returns whether a new stability window continues the same visible charge. */
    private fun trackSwipeHold(
        dir: SwipeDirection, dx: Float, dy: Float, effectiveDist: Float, eventTimeNs: Long,
    ): Boolean {
        // Compare against a fixed point so small steps of a slow swipe accumulate.
        val starting = holdDueMs == 0L
        if (starting && !isHoldUpgradeAllowed(dir, host.currentFrameSizePx(), host.density)) return false
        holdPeakPx = if (starting) effectiveDist else maxOf(holdPeakPx, effectiveDist)
        if (!starting && withinHoldSlop(dx, dy)) return false
        // Measure retreat across anchors so several small steps can still withdraw the arc.
        val pullback = holdPeakPx - effectiveDist >= PULLBACK_DP * host.density
        if (pullback) holdPeakPx = effectiveDist
        holdAnchorDx = dx
        holdAnchorDy = dy
        val now = clock.uptimeMillis()
        holdStartMs = (eventTimeNs / 1_000_000L).takeIf { it in downEventTimeMs..now } ?: now
        holdDueMs = holdStartMs + bindings.resolveBallLongSwipeHoldMs(dir)
        // Keep one pending callback while moving. It checks the updated deadline.
        if (starting) holdTimer.schedule(holdDueMs)
        return !starting && !pullback
    }

    private fun onSwipeHoldDeadline() {
        if (holdDueMs == 0L) return
        if (clock.uptimeMillis() < holdDueMs) {
            holdTimer.schedule(holdDueMs)
            return
        }
        holdDueMs = 0L
        if (!ballTouchDown ||
            host.isPassThroughActive ||
            isDraggingBall ||
            ballLongPressTriggered ||
            ballHeavyPressArmed ||
            ballHeavyPressCancelled
        ) {
            return
        }
        val dir = ballSwipeTracker.activeDirection ?: return
        val longAct = bindings.resolveBallLongSwipeAction(dir)
        if (!ballSwipeTracker.upgradeToLongByHold(longAct != PadAction.NONE)) return
        visuals.setCharge(1f)
        ballLongSwipeScaleBoost = 1.08f
        visuals.setRingHighlight(BALL_RING_ALPHA_STAGE2)
        visuals.setIconAction(longAct)
        host.hapticLatch()
        hints.showSwipeLongHint(dir, longAct)

        val size = host.currentFrameSizePx()
        val maxOffset = size * 0.45f
        computeBallDeformationInto(ballDeformOut, lastBallSwipeDx, lastBallSwipeDy, maxOffset)
        visuals.animateLongSwipeHoldPop(ballDeformOut[0] * 1.08f, ballDeformOut[1] * 1.08f)
        startLongSwipeRepeatIfEnabled(dir, longAct)
    }

    // ───────────────────────── 内部辅助 ─────────────────────────

    private fun cancelAllTimers() {
        touchGeneration++
        visuals.setCharge(0f)
        heavyTimer.cancel()
        longTimer.cancel()
        cancelSwipeHold()
        scheduler.removeCallbacks(ballLongSwipeRepeatRunnable)
        singleTimer.cancel()
    }

    private fun isHoldUpgradeAllowed(dir: SwipeDirection, ballSizePx: Int, density: Float): Boolean {
        val halfSize = ballSizePx * 0.5f
        val edgeConstrained = isBallLongSwipeEdgeConstrained(
            direction = dir,
            anchorCenterX = host.anchorX + halfSize,
            anchorCenterY = host.anchorY + halfSize,
            screenW = host.screenW,
            screenH = host.screenH,
            longThresholdPx = ballSwipeTracker.longThresholdFor(dir),
            marginPx = BALL_LONG_SWIPE_EDGE_MARGIN_DP * density,
        )
        return shouldAllowBallLongSwipeHold(bindings.ballLongSwipeMode, edgeConstrained)
    }

    private fun enterDragMode(startRawX: Float, startRawY: Float) {
        hints.hideHintPill(animated = true, durationMs = 100L)
        isDraggingBall = true
        ballDragHoverSettled = true
        ballDragVelocityX = 0f
        ballDragVelocityY = 0f
        ballDragCurrentRotation = 0f
        ballDragLastTimeNs = 0L
        lastDragRawX = startRawX
        lastDragRawY = startRawY
        visuals.resetIconToDefault()
        visuals.setRingHighlight(BALL_RING_ALPHA_STAGE2)
        visuals.animateEnterDragMode()
    }

    /**
     * 进入 LONG 阶段后启动持续触发：立即执行第 1 次（调用方已震动 latch），随后经缓冲延迟进入稳定节奏。
     * 若进入的是不可重复的 LONG 方向，则清除先前方向遗留的已触发标记，保证抬手时正常执行该方向的长滑动作。
     */
    private fun startLongSwipeRepeatIfEnabled(dir: SwipeDirection, longAct: PadAction) {
        scheduler.removeCallbacks(ballLongSwipeRepeatRunnable)
        if (bindings.isBallLongSwipeRepeatEffective(dir, longAct)) {
            ballLongSwipeRepeatFired = true
            val generation = touchGeneration
            host.performAction(longAct, withHaptic = false)
            if (generation != touchGeneration || !ballTouchDown) return
            val intervalMs = resolveBallLongSwipeRepeatIntervalMs(bindings.ballLongSwipeRepeatIntervalMs)
            scheduler.postDelayed(ballLongSwipeRepeatRunnable, resolveBallLongSwipeRepeatInitialDelayMs(intervalMs))
        } else {
            ballLongSwipeRepeatFired = false
        }
    }

    private fun enterDirectionCancelledVisual(eventTimeNs: Long) {
        val winX = host.currentWindowX()
        val winY = host.currentWindowY()
        ballCancelledOffsetX = if (winX != null) (winX - host.anchorX).toFloat() else 0f
        ballCancelledOffsetY = if (winY != null) (winY - host.anchorY).toFloat() else 0f
        ballCancelledLastTimeNs = eventTimeNs
        ballLongSwipeScaleBoost = 1f
        ballSwipeVisualPulled = false
        lastBallSwipeDx = 0f
        lastBallSwipeDy = 0f
        visuals.setRingHighlight(BALL_RING_ALPHA_REST)
        visuals.resetIconToDefault()
        visuals.enterDirectionCancelledVisual()
    }

    private fun updateCancelledSwipeVisualFollow(dx: Float, dy: Float, eventTimeNs: Long) {
        val size = host.currentFrameSizePx()
        computeDampedSwipeOffsetInto(ballOffsetOut, dx, dy, size * 0.32f)
        val blendAlpha = if (ballCancelledLastTimeNs == 0L) {
            0.25f
        } else {
            val dt = ((eventTimeNs - ballCancelledLastTimeNs) / 1_000_000_000f).coerceIn(0.001f, 0.100f)
            computeVrrEmaAlpha(dt, 0.045f)
        }
        ballCancelledLastTimeNs = eventTimeNs
        ballCancelledOffsetX += (ballOffsetOut[0] - ballCancelledOffsetX) * blendAlpha
        ballCancelledOffsetY += (ballOffsetOut[1] - ballCancelledOffsetY) * blendAlpha
        val cx = clampCoordToScreen((host.anchorX + ballCancelledOffsetX).roundToInt(), size, host.screenW)
        val cy = clampCoordToScreen((host.anchorY + ballCancelledOffsetY).roundToInt(), size, host.screenH)
        host.moveWindowBatched(cx, cy)
    }

    // ───────────────────────── 极简模式触摸状态流转 ─────────────────────────

    private fun handleSimpleTouchDown(pointerId: Int, rawX: Float, rawY: Float) {
        ballTouchDown = true
        ballActivePointerId = pointerId
        host.cancelSnapAnimator()
        visuals.resetDeformation(animated = false)
        ballMoved = false
        ballFromX = rawX
        ballFromY = rawY
        val rawStartX = host.resolveFallbackAnchorX()
        val rawStartY = host.resolveFallbackAnchorY()
        val size = host.currentFrameSizePx()
        if (host.screenW > 0 && host.screenH > 0) {
            ballDragStartX = clampCoordToScreen(rawStartX, size, host.screenW)
            ballDragStartY = clampCoordToScreen(rawStartY, size, host.screenH)
        } else {
            ballDragStartX = rawStartX
            ballDragStartY = rawStartY
        }
    }

    private fun moveDragWindow(dx: Float, dy: Float) {
        val size = host.currentFrameSizePx()
        val cx = clampCoordToScreen(ballDragStartX + dx.roundToInt(), size, host.screenW)
        val cy = clampCoordToScreen(ballDragStartY + dy.roundToInt(), size, host.screenH)
        host.moveWindowBatched(cx, cy)
    }

    private fun handleSimpleTouchMove(rawX: Float, rawY: Float) {
        if (!ballTouchDown) return
        val slop = resolveBallTapSlopPx(host.scaledTouchSlopPx, host.dpToPx(10).toFloat())
        val dx = rawX - ballFromX
        val dy = rawY - ballFromY
        if (!ballMoved && hypot(dx, dy) >= slop) {
            ballMoved = true
        }
        if (ballMoved) {
            moveDragWindow(dx, dy)
        }
    }

    private fun handleSimpleTouchUp(rawX: Float, rawY: Float) {
        // A fast drag can arrive as DOWN + UP without a single MOVE.
        handleSimpleTouchMove(rawX, rawY)
        val wasDown = ballTouchDown
        ballTouchDown = false
        ballActivePointerId = INVALID_POINTER_ID
        host.flushPendingLayoutsNow()
        if (wasDown) {
            if (!ballMoved) {
                visuals.onClickPerformed()
                host.haptic()
                host.performAction(PadAction.MINIMIZE, withHaptic = false)
            } else {
                host.keepInBounds()
            }
        }
        ballMoved = false
        host.flushCancelledTapsIfIdle()
        host.flushPendingBoundsRebuild()
    }

    private fun handleSimpleTouchCancel() {
        ballTouchDown = false
        ballActivePointerId = INVALID_POINTER_ID
        ballMoved = false
        visuals.setPressedVisual(false)
        host.flushPendingLayoutsNow()
        host.keepInBounds()
        host.flushCancelledTapsIfIdle()
        host.flushPendingBoundsRebuild()
    }

    // ───────────────────────── 完整手势模式触摸入口 ─────────────────────────

    fun onTouchDown(pointerId: Int, rawX: Float, rawY: Float, eventTimeMs: Long): Boolean {
        if (host.isPassThroughActive) return false
        val down = eventTimeMs.takeIf { it > 0L } ?: clock.uptimeMillis()
        cancelAllTimers()
        val generation = touchGeneration
        // Decide using hardware times before any window update can block or
        // replace this panel. A missed first-tap timeout still owns its action.
        gestureMode = bindings.ballGesturesEnabled
        val sameTapBindings = singleAction == bindings.ballActionSingleTap && doubleAction == bindings.ballActionDoubleTap
        val second = gestureMode && sameTapBindings && isBallSecondTapDownWithinWindow(
            isWaitingForDoubleTap = isWaitingForBallDoubleTap,
            lastTapUpMs = lastBallTapTime,
            secondTapDownMs = down,
            timeoutMs = resolveBallDoubleTapTimeoutMs(singleAction),
            graceMs = BALL_DOUBLE_TAP_GRACE_MS,
        )
        if (gestureMode && !second) commitPendingSingle()
        if (generation != touchGeneration || host.isPassThroughActive) return false
        isWaitingForBallDoubleTap = false
        ballDoubleTapArmed = second
        downEventTimeMs = down
        singleAction = bindings.ballActionSingleTap
        doubleAction = bindings.ballActionDoubleTap
        heavyAction = bindings.ballActionHeavyPress
        longAction = bindings.ballActionLongPress
        heavyDelayMs = bindings.ballScheduledHeavyPressMs
        longDelayMs = bindings.ballScheduledLongPressMs
        ballLongSwipeRepeatFired = false
        repeatPausedAtPx = -1f
        repeatPeakPx = 0f
        ballLongPressTriggered = false
        ballHeavyPressArmed = false
        ballHeavyPressCancelled = false
        isDraggingBall = false
        ballSwipeTracker.reset()
        host.syncScreenBoundsIfChanged(rebuildNow = false)
        if (generation != touchGeneration || host.isPassThroughActive) return false
        if (!gestureMode) {
            handleSimpleTouchDown(pointerId, rawX, rawY)
            return true
        }

        ballTouchDown = true
        ballActivePointerId = pointerId
        host.cancelSnapAnimator()
        ballLongSwipeScaleBoost = 1f
        ballSwipeVisualPulled = false
        ballCancelledOffsetX = 0f
        ballCancelledOffsetY = 0f
        ballCancelledLastTimeNs = 0L
        lastBallSwipeDx = 0f
        lastBallSwipeDy = 0f
        hints.hideHintPill(animated = false)
        visuals.resetDeformation(animated = false)
        if (!host.isRadialBoundToBall) {
            visuals.resetIconToDefault()
        }
        val winX = host.currentWindowX()
        val winY = host.currentWindowY()
        if (host.anchorX == 0 && host.anchorY == 0 && ((winX ?: 0) != 0 || (winY ?: 0) != 0)) {
            host.anchorX = host.resolveFallbackAnchorX()
            host.anchorY = host.resolveFallbackAnchorY()
        }
        val ballSize = host.currentFrameSizePx()
        if (host.screenW > 0 && host.screenH > 0) {
            host.anchorX = clampCoordToScreen(host.anchorX, ballSize, host.screenW)
            host.anchorY = clampCoordToScreen(host.anchorY, ballSize, host.screenH)
        }
        host.snapWindowToAnchorImmediately()
        if (generation != touchGeneration || !ballTouchDown) return false

        val density = host.density
        val swipeThreshold = maxOf(16f * density, ballSize * 0.4f)
        val cancelThreshold = resolveBallCancelThreshold(swipeThreshold, 8f * density)
        val minGapPx = BALL_LONG_SWIPE_MIN_GAP_DP * density
        val longUpPx = resolveBallLongSwipeThresholdPx(
            swipeThreshold,
            bindings.resolveBallLongSwipeDistanceDp(SwipeDirection.UP) * density,
            minGapPx,
        )
        val retractUpPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longUpPx)
        val longDownPx = resolveBallLongSwipeThresholdPx(
            swipeThreshold,
            bindings.resolveBallLongSwipeDistanceDp(SwipeDirection.DOWN) * density,
            minGapPx,
        )
        val retractDownPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longDownPx)
        val longLeftPx = resolveBallLongSwipeThresholdPx(
            swipeThreshold,
            bindings.resolveBallLongSwipeDistanceDp(SwipeDirection.LEFT) * density,
            minGapPx,
        )
        val retractLeftPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longLeftPx)
        val longRightPx = resolveBallLongSwipeThresholdPx(
            swipeThreshold,
            bindings.resolveBallLongSwipeDistanceDp(SwipeDirection.RIGHT) * density,
            minGapPx,
        )
        val retractRightPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longRightPx)
        val longUpLeftPx = resolveBallLongSwipeThresholdPx(
            swipeThreshold,
            bindings.resolveBallLongSwipeDistanceDp(SwipeDirection.UP_LEFT) * density,
            minGapPx,
        )
        val retractUpLeftPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longUpLeftPx)
        val longUpRightPx = resolveBallLongSwipeThresholdPx(
            swipeThreshold,
            bindings.resolveBallLongSwipeDistanceDp(SwipeDirection.UP_RIGHT) * density,
            minGapPx,
        )
        val retractUpRightPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longUpRightPx)
        val longDownLeftPx = resolveBallLongSwipeThresholdPx(
            swipeThreshold,
            bindings.resolveBallLongSwipeDistanceDp(SwipeDirection.DOWN_LEFT) * density,
            minGapPx,
        )
        val retractDownLeftPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longDownLeftPx)
        val longDownRightPx = resolveBallLongSwipeThresholdPx(
            swipeThreshold,
            bindings.resolveBallLongSwipeDistanceDp(SwipeDirection.DOWN_RIGHT) * density,
            minGapPx,
        )
        val retractDownRightPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longDownRightPx)
        ballSwipeTracker.configurePerDirection8(
            swipeThresholdPx = swipeThreshold,
            cancelThresholdPx = cancelThreshold,
            longUpPx = longUpPx,
            retractUpPx = retractUpPx,
            longDownPx = longDownPx,
            retractDownPx = retractDownPx,
            longLeftPx = longLeftPx,
            retractLeftPx = retractLeftPx,
            longRightPx = longRightPx,
            retractRightPx = retractRightPx,
            longUpLeftPx = longUpLeftPx,
            retractUpLeftPx = retractUpLeftPx,
            longUpRightPx = longUpRightPx,
            retractUpRightPx = retractUpRightPx,
            longDownLeftPx = longDownLeftPx,
            retractDownLeftPx = retractDownLeftPx,
            longDownRightPx = longDownRightPx,
            retractDownRightPx = retractDownRightPx,
        )

        ballDragHoverSettled = true
        ballMoved = false
        ballFromX = rawX
        ballFromY = rawY
        lastDragRawX = rawX
        lastDragRawY = rawY
        ballDragLastTimeNs = 0L
        ballDragVelocityX = 0f
        ballDragVelocityY = 0f
        ballDragCurrentRotation = 0f
        ballDragStartX = host.anchorX
        ballDragStartY = host.anchorY

        if (shouldScheduleBallHeavyPress(heavyDelayMs, ballDoubleTapArmed)) {
            heavyTimer.schedule(down + heavyDelayMs)
        }
        if (!ballDoubleTapArmed && longDelayMs > 0L) {
            longTimer.schedule(down + longDelayMs)
            if (heavyDelayMs == 0L) {
                // Avoid flashing a partial ring on ordinary taps.
                visuals.setCharge(0f, down + minOf(100L, longDelayMs / 3), down + longDelayMs)
            }
        }
        return true
    }

    private fun swipeDirectionAt(dx: Float, dy: Float, dist: Float): SwipeDirection {
        val lockedDir = ballSwipeTracker.activeDirection
        val cancelOnReturn = bindings.ballSwipeCancelOnReturn
        val cancelOnOtherDir = bindings.ballSwipeCancelOnOtherDirection
        return if (lockedDir != null &&
            (cancelOnOtherDir || (!cancelOnReturn && dist <= ballSwipeTracker.cancelThresholdPx))
        ) {
            lockedDir
        } else {
            resolveBallSwipeDirection(
                dx = dx,
                dy = dy,
                diagonalEnabled = bindings.ballDiagonalSwipesEnabled,
                trackMode = bindings.ballSwipeTrackMode,
                smartSectorsEnabled = bindings.ballSwipeSmartSectors,
                activeDirectionMask = bindings.ballActiveDirectionMask,
                cardinalSectorDeg = bindings.ballSwipeCardinalSectorDeg,
                currentLockedOrActiveDir = lockedDir,
                adjacentSlopPx = ADJACENT_SLOP_DP * host.density,
            )
        }
    }

    // Keep the release-suppression flag set while paused. A repeat must not
    // restart from a stationary finger, even above the distance threshold.
    private fun updateRepeatPullback(dir: SwipeDirection, distance: Float) {
        val gap = PULLBACK_DP * host.density
        if (!ballLongSwipeRepeatFired || dir != ballSwipeTracker.activeDirection) {
            repeatPausedAtPx = -1f
            repeatPeakPx = distance
        } else if (repeatPausedAtPx >= 0f) {
            repeatPausedAtPx = minOf(repeatPausedAtPx, distance)
            if (distance >= repeatPausedAtPx + gap && distance >= ballSwipeTracker.swipeThresholdPx) {
                repeatPausedAtPx = -1f
                repeatPeakPx = distance
            }
        } else if (ballSwipeTracker.stage == BallSwipeStage.LONG) {
            repeatPeakPx = maxOf(repeatPeakPx, distance)
            if (repeatPeakPx - distance >= gap) repeatPausedAtPx = distance
        } else {
            repeatPeakPx = distance
        }
    }

    // MOVE and UP must use identical cancellation and hysteresis rules.
    private fun advanceSwipe(
        dx: Float,
        dy: Float,
        effectiveDist: Float,
        dir: SwipeDirection,
        hasLongAct: Boolean,
    ): BallSwipeTransition {
        val lockedDir = ballSwipeTracker.activeDirection
        val cancelOnOtherDir = bindings.ballSwipeCancelOnOtherDirection
        val cancelProbeDir = if (cancelOnOtherDir && lockedDir != null) {
            resolveBallSwipeDirection(
                dx = dx,
                dy = dy,
                diagonalEnabled = bindings.ballDiagonalSwipesEnabled,
                trackMode = BallSwipeTrackMode.MAGNETIC,
                smartSectorsEnabled = false,
                activeDirectionMask = BALL_ALL_DIR_MASK,
                cardinalSectorDeg = bindings.ballSwipeCardinalSectorDeg,
                currentLockedOrActiveDir = lockedDir,
                adjacentSlopPx = ADJACENT_SLOP_DP * host.density,
            )
        } else {
            dir
        }
        val allowDistanceLong = shouldAllowBallLongSwipeDistance(bindings.ballLongSwipeMode)
        val cancelTurnThreshold = maxOf(ballSwipeTracker.swipeThresholdPx * 1.25f, 30f * host.density)
        return ballSwipeTracker.updateMove(
            distPx = effectiveDist,
            direction = dir,
            hasLongAction = hasLongAct,
            allowDistanceLong = allowDistanceLong,
            dx = dx,
            dy = dy,
            rawDirection = cancelProbeDir,
            cancelOnDirectionChange = cancelOnOtherDir,
            cancelTurnThresholdPx = cancelTurnThreshold,
            cancelOnReturn = bindings.ballSwipeCancelOnReturn,
        )
    }

    fun onTouchMove(pointerId: Int, rawX: Float, rawY: Float, eventTimeNs: Long): Boolean {
        if (host.isPassThroughActive) {
            return ballTouchDown
        }
        if (!ballTouchDown) return true
        if (ballActivePointerId != INVALID_POINTER_ID && pointerId != ballActivePointerId) return true
        if (!gestureMode) {
            handleSimpleTouchMove(rawX, rawY)
            return true
        }
        if (host.isRadialDragSession) {
            host.updateRadialDragHover(rawX, rawY)
            return true
        }
        lastSwipeInputMs = clock.uptimeMillis()
        val dx = rawX - ballFromX
        val dy = rawY - ballFromY
        lastBallSwipeDx = dx
        lastBallSwipeDy = dy
        val dist = hypot(dx, dy)
        val density = host.density
        val swipeThreshold = ballSwipeTracker.swipeThresholdPx
        val slop = pressSlop()
        // A queued pre-deadline MOVE must still be able to cancel both stages
        // at normal touch slop, including MOVE_BALL and radial bindings.
        val dwell = eventTimeNs / 1_000_000L - downEventTimeMs
        if (dwell in 0L until heavyDelayMs && dist > slop && ballHeavyPressArmed) {
            disarmHeavyPress()
        }
        if (!ballMoved && dist > slop && !ballLongPressTriggered) visuals.setCharge(0f)

        if (isDraggingBall) {
            if (dist > slop) ballMoved = true
            moveDragWindow(dx, dy)

            // 长按移动动效：使用硬件事件时间戳 + 首包播种 + <1.5ms 粘包位移累积 + 时间常数 EMA
            if (ballDragLastTimeNs == 0L) {
                ballDragLastTimeNs = eventTimeNs
                lastDragRawX = rawX
                lastDragRawY = rawY
            } else {
                val rawDtNs = eventTimeNs - ballDragLastTimeNs
                if (rawDtNs >= 1_500_000L) {
                    val dt = (rawDtNs / 1_000_000_000f).coerceIn(0.0015f, 0.100f)
                    val stepDx = rawX - lastDragRawX
                    val stepDy = rawY - lastDragRawY
                    lastDragRawX = rawX
                    lastDragRawY = rawY
                    ballDragLastTimeNs = eventTimeNs

                    val rawVx = stepDx / dt
                    val rawVy = stepDy / dt
                    val velAlpha = computeVrrEmaAlpha(dt, 0.032f)
                    ballDragVelocityX += (rawVx - ballDragVelocityX) * velAlpha
                    ballDragVelocityY += (rawVy - ballDragVelocityY) * velAlpha

                    val speed = hypot(ballDragVelocityX, ballDragVelocityY)
                    if (speed > 30f * density) {
                        val wasSettled = ballDragHoverSettled
                        if (wasSettled) {
                            ballDragHoverSettled = false
                        }
                        val dirX = ballDragVelocityX / speed
                        val dirY = ballDragVelocityY / speed
                        computeDragMotionStateInto(
                            out = ballDeformOut,
                            speedPxPerSec = speed,
                            dirX = dirX,
                            dirY = dirY,
                            baseScale = 1.16f,
                            refSpeedPxPerSec = 500f * density,
                            maxExtraStretch = 0.22f,
                            maxSquash = 0.18f,
                            maxParallaxPx = 5f * density,
                        )
                        val rotAlpha = computeVrrEmaAlpha(dt, 0.028f)
                        ballDragCurrentRotation = lerpAngleDeg(ballDragCurrentRotation, ballDeformOut[2], rotAlpha)
                        visuals.applyDragMotion(
                            rotation = ballDragCurrentRotation,
                            scaleX = ballDeformOut[0],
                            scaleY = ballDeformOut[1],
                            iconTx = ballDeformOut[3],
                            iconTy = ballDeformOut[4],
                            cancelRunningAnimators = wasSettled,
                        )
                    } else if (!ballDragHoverSettled) {
                        ballDragHoverSettled = true
                        visuals.animateDragHoverSettle()
                    }
                }
            }
        } else if (ballLongPressTriggered || ballHeavyPressCancelled) {
            // 二阶非拖拽动作已触发或一阶长按已滑出取消：保持静默等待抬手
        } else if (ballSwipeTracker.isCancelledByDirectionChange) {
            // 变向打断锁存态：柔和低张力跟手直至抬手，不再未松手抢弹回中心
            updateCancelledSwipeVisualFollow(dx, dy, eventTimeNs)
        } else if (ballHeavyPressArmed) {
            if (heavyAction == PadAction.MOVE_BALL) {
                if (dist > slop) {
                    ballHeavyPressArmed = false
                    ballMoved = true
                    longTimer.cancel()
                    enterDragMode(rawX, rawY)
                    moveDragWindow(dx, dy)
                }
            } else if (isBallRadialMenuAction(heavyAction)) {
                if (dist > slop) {
                    longTimer.cancel()
                    ballHeavyPressArmed = false
                    ballMoved = true
                    ballLongPressTriggered = true
                    hints.hideHintPill(animated = false)
                    val startDrag = resolveBallRadialDragStart(bindings.ballRadialInteractionMode)
                    host.showRadialForAction(
                        dragSession = startDrag,
                        action = heavyAction,
                    )
                    if (startDrag) {
                        host.updateRadialDragHover(rawX, rawY)
                    }
                }
            } else {
                // The wider release tolerance protects an already armed action.
                // Crossing ordinary slop still ends the charge for stage two.
                if (dist > slop && !ballMoved) {
                    ballMoved = true
                    longTimer.cancel()
                }
                val armedSlop = resolveBallArmedPressCancelSlopPx(slop, 18f * density)
                if (dist > armedSlop) {
                    ballHeavyPressArmed = false
                    ballHeavyPressCancelled = true
                    host.hapticCancel()
                    hints.showCancelledHint()
                    visuals.resetDeformation(animated = true, duration = 140L)
                }
            }
        } else {
            if (shouldCancelBallLongPress(dist, slop) && !ballMoved) {
                ballMoved = true
                heavyTimer.cancel()
                longTimer.cancel()
            }

            val size = host.currentFrameSizePx()
            val dir = swipeDirectionAt(dx, dy, dist)
            val effectiveDist = resolveBallEffectiveSwipeDistPx(dx, dy, dir, bindings.ballSwipeTrackMode)
            val longAct = bindings.resolveBallLongSwipeAction(dir)
            val hasLongAct = longAct != PadAction.NONE
            val sameDirection = dir == ballSwipeTracker.activeDirection
            updateRepeatPullback(dir, effectiveDist)
            val transition = advanceSwipe(dx, dy, effectiveDist, dir, hasLongAct && repeatPausedAtPx < 0f)
            if (transition != BallSwipeTransition.NONE) {
                cancelSwipeHold()
                scheduler.removeCallbacks(ballLongSwipeRepeatRunnable)
                visuals.setCharge(if (ballSwipeTracker.stage == BallSwipeStage.LONG) 1f else 0f)
            }
            when (transition) {
                BallSwipeTransition.ENTERED_SHORT,
                BallSwipeTransition.DIRECTION_CHANGED_IN_SHORT,
                BallSwipeTransition.RETRACTED_TO_SHORT -> {
                    val retracted = transition == BallSwipeTransition.RETRACTED_TO_SHORT
                    if (retracted && sameDirection && ballLongSwipeRepeatFired) repeatPausedAtPx = effectiveDist
                    ballLongSwipeScaleBoost = 1f
                    visuals.setRingHighlight(BALL_RING_ALPHA_REST)
                    val shortAct = bindings.resolveBallShortSwipeAction(dir)
                    if (shortAct != PadAction.NONE) visuals.setIconAction(shortAct) else visuals.resetIconToDefault()
                    val changedRail = transition == BallSwipeTransition.DIRECTION_CHANGED_IN_SHORT &&
                        bindings.ballSwipeTrackMode == BallSwipeTrackMode.MAGNETIC
                    if (retracted || changedRail) {
                        host.hapticEdgeTick()
                    }
                    hints.showSwipeShortHint(dir, shortAct, longAct)
                }
                BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
                BallSwipeTransition.DIRECTION_CHANGED_IN_LONG -> {
                    ballLongSwipeScaleBoost = 1.08f
                    visuals.setRingHighlight(BALL_RING_ALPHA_STAGE2)
                    visuals.setIconAction(longAct)
                    host.hapticLatch()
                    hints.showSwipeLongHint(dir, longAct)
                    startLongSwipeRepeatIfEnabled(dir, longAct)
                }
                BallSwipeTransition.CANCELLED_BY_RETURN -> {
                    ballLongSwipeScaleBoost = 1f
                    visuals.setRingHighlight(BALL_RING_ALPHA_REST)
                    visuals.resetIconToDefault()
                    host.hapticCancel()
                    hints.showCancelledHint()
                }
                BallSwipeTransition.CANCELLED_BY_DIRECTION_CHANGE -> {
                    host.hapticCancel()
                    hints.showCancelledHint()
                    enterDirectionCancelledVisual(eventTimeNs)
                }
                BallSwipeTransition.NONE -> Unit
            }
            if (ballSwipeTracker.stage == BallSwipeStage.SHORT && hasLongAct && repeatPausedAtPx < 0f) {
                val continueHold = trackSwipeHold(dir, dx, dy, effectiveDist, eventTimeNs)
                val distance = if (shouldAllowBallLongSwipeDistance(bindings.ballLongSwipeMode)) {
                    (effectiveDist - swipeThreshold) / (ballSwipeTracker.longThresholdFor(dir) - swipeThreshold)
                } else {
                    0f
                }
                visuals.setCharge(distance.coerceIn(0f, 1f), holdStartMs, holdDueMs, continueHold)
            }

            if (ballMoved && !ballSwipeTracker.isCancelledByDirectionChange) {
                val pullScale = resolveBallSwipePullScale(
                    distPx = effectiveDist,
                    slopPx = slop,
                    swipeThresholdPx = swipeThreshold,
                    hasArmedSwipe = ballSwipeTracker.hasArmedSwipe,
                    isCancelledByReturn = ballSwipeTracker.isCancelledByReturn,
                )
                if (pullScale > 0f) {
                    ballSwipeVisualPulled = true
                    val visualDir = ballSwipeTracker.activeDirection ?: dir
                    projectBallSwipeVectorInto(ballRailVecOut, dx, dy, visualDir, bindings.ballSwipeTrackMode)
                    val railDx = ballRailVecOut[0] * pullScale
                    val railDy = ballRailVecOut[1] * pullScale
                    lastBallSwipeDx = railDx
                    lastBallSwipeDy = railDy
                    val maxOffset = size * 0.45f
                    computeDampedSwipeOffsetInto(ballOffsetOut, railDx, railDy, maxOffset)
                    val cx = clampCoordToScreen((host.anchorX + ballOffsetOut[0]).roundToInt(), size, host.screenW)
                    val cy = clampCoordToScreen((host.anchorY + ballOffsetOut[1]).roundToInt(), size, host.screenH)
                    host.moveWindowBatched(cx, cy)
                    hints.updateHintPillPositionIfVisible(cx, cy, size)
                    visuals.applySwipeDeformation(railDx, railDy, maxOffset, ballLongSwipeScaleBoost)
                } else if (ballSwipeVisualPulled) {
                    ballSwipeVisualPulled = false
                    lastBallSwipeDx = 0f
                    lastBallSwipeDy = 0f
                    host.moveWindowBatched(host.anchorX, host.anchorY)
                    visuals.resetDeformation(animated = false)
                }
            }
        }
        return true
    }

    fun onPointerUp(
        pointerId: Int,
        rawX: Float,
        rawY: Float,
        eventTimeMs: Long,
        canceled: Boolean = false,
    ): Boolean {
        if (host.isPassThroughActive) return onTouchCancel()
        if (ballTouchDown && pointerId == ballActivePointerId) {
            visuals.setPressedVisual(false)
            if (canceled) {
                onTouchCancel()
            } else {
                onTouchUp(rawX, rawY, eventTimeMs)
            }
        }
        return true
    }

    fun onTouchUp(rawX: Float, rawY: Float, eventTimeMs: Long): Boolean {
        if (host.isPassThroughActive) {
            if (shouldSuppressBallTouchWhilePassThrough(
                    ballTouchDown = ballTouchDown,
                    isDraggingBall = isDraggingBall,
                    ballLongPressTriggered = ballLongPressTriggered,
                    ballHeavyPressArmed = ballHeavyPressArmed,
                    ballHeavyPressCancelled = ballHeavyPressCancelled,
                    isWaitingForDoubleTap = isWaitingForBallDoubleTap,
                    ballDoubleTapArmed = ballDoubleTapArmed,
                )
            ) {
                cancelTouchState()
                host.flushCancelledTapsIfIdle()
                host.flushPendingBoundsRebuild()
                return true
            }
            return false
        }
        if (!gestureMode) {
            handleSimpleTouchUp(rawX, rawY)
            return true
        }
        finishTouchUp(releaseRawX = rawX, releaseRawY = rawY, eventTimeMs = eventTimeMs)
        return true
    }

    fun onTouchCancel(): Boolean {
        if (host.isPassThroughActive) {
            if (shouldSuppressBallTouchWhilePassThrough(
                    ballTouchDown = ballTouchDown,
                    isDraggingBall = isDraggingBall,
                    ballLongPressTriggered = ballLongPressTriggered,
                    ballHeavyPressArmed = ballHeavyPressArmed,
                    ballHeavyPressCancelled = ballHeavyPressCancelled,
                    isWaitingForDoubleTap = isWaitingForBallDoubleTap,
                    ballDoubleTapArmed = ballDoubleTapArmed,
                )
            ) {
                cancelTouchState()
                host.flushCancelledTapsIfIdle()
                host.flushPendingBoundsRebuild()
                return true
            }
            return false
        }
        if (!gestureMode) {
            handleSimpleTouchCancel()
            return true
        }
        cancelTouchState()
        host.flushCancelledTapsIfIdle()
        host.flushPendingBoundsRebuild()
        return true
    }

    private fun pressSlop(): Float = resolveBallEffectiveSlopPx(
        resolveBallTapSlopPx(host.scaledTouchSlopPx, 10f * host.density),
        ballSwipeTracker.swipeThresholdPx,
    )

    private fun disarmHeavyPress() {
        ballHeavyPressArmed = false
        hints.hideHintPill(animated = false)
        visuals.resetIconToDefault()
        visuals.setRingHighlight(BALL_RING_ALPHA_REST)
    }

    // UP may win the race with either deadline, or may describe an earlier
    // instant than the timer we just processed. Classify by hardware dwell.
    private fun reconcilePressOnRelease(x: Float, y: Float, upMs: Long) {
        val dwell = (upMs - downEventTimeMs).coerceAtLeast(0L)
        val heavyDue = heavyDelayMs > 0L && dwell >= heavyDelayMs
        val longDue = longDelayMs > 0L && dwell >= longDelayMs
        val distance = hypot(x - ballFromX, y - ballFromY)
        val slop = pressSlop()
        // Immediate MOVE_BALL is reversible until the finger actually drags.
        val dragDue = if (longDelayMs > 0L) longDue else heavyDue
        if (isDraggingBall && !ballMoved && distance <= slop && !dragDue) {
            isDraggingBall = false
            ballLongPressTriggered = false
            visuals.animateExitDragModeOnCancel()
        }
        if (ballHeavyPressArmed && !heavyDue) disarmHeavyPress()
        if (distance > slop) {
            if (ballHeavyPressArmed && heavyAction == PadAction.MOVE_BALL) {
                ballHeavyPressArmed = false
                isDraggingBall = true
            } else if (ballHeavyPressArmed && distance > resolveBallArmedPressCancelSlopPx(slop, 18f * host.density)) {
                disarmHeavyPress()
                ballHeavyPressCancelled = true
            }
            return
        }
        if (!canPress()) return
        if (longDue) {
            triggerLongPress()
        } else if (heavyDue && heavyAction != PadAction.NONE) {
            // The finger is already up. Use the existing release path without
            // starting a drag session or replaying the arm animation.
            ballHeavyPressArmed = true
        }
    }

    private fun finishTouchUp(releaseRawX: Float, releaseRawY: Float, eventTimeMs: Long) {
        if (!ballTouchDown) return
        val generation = touchGeneration
        heavyTimer.cancel()
        longTimer.cancel()
        val pendingHoldDueMs = holdDueMs
        cancelSwipeHold()
        scheduler.removeCallbacks(ballLongSwipeRepeatRunnable)
        val repeatFiredBeforeRelease = ballLongSwipeRepeatFired
        ballLongSwipeRepeatFired = false
        val upMs = eventTimeMs.takeIf { it > 0L } ?: clock.uptimeMillis()
        reconcilePressOnRelease(releaseRawX, releaseRawY, upMs)
        if (generation != touchGeneration) return
        visuals.setCharge(0f)
        val dx = releaseRawX - ballFromX
        val dy = releaseRawY - ballFromY
        if (isDraggingBall && (ballMoved || hypot(dx, dy) > pressSlop())) {
            moveDragWindow(dx, dy)
        }
        ballTouchDown = false
        ballActivePointerId = INVALID_POINTER_ID
        host.flushPendingLayoutsNow()
        if (generation != touchGeneration) return
        hints.hideHintPillIfNotCancelled(animated = true, durationMs = 120L)
        if (host.isRadialDragSession) {
            host.updateRadialDragHover(releaseRawX, releaseRawY)
        }
        if (
            host.finishRadialDragSessionOnRelease(
                onSessionConsumed = {
                    ballLongPressTriggered = false
                    ballHeavyPressArmed = false
                    ballHeavyPressCancelled = false
                    isWaitingForBallDoubleTap = false
                    ballDoubleTapArmed = false
                    ballLongSwipeScaleBoost = 1f
                },
                onResetUnboundBall = {
                    visuals.resetDeformation(animated = true, duration = 180L)
                    visuals.setRingHighlight(BALL_RING_ALPHA_REST)
                    visuals.resetIconToDefault()
                    host.snapBackToAnchor()
                },
            )
        ) {
            host.flushCancelledTapsIfIdle()
            host.flushPendingBoundsRebuild()
            return
        }
        // Resolve the rail even for a flick whose first sample is UP.
        val releaseDistance = hypot(dx, dy)
        val releaseDir = swipeDirectionAt(dx, dy, releaseDistance)
        val effectiveDist = resolveBallEffectiveSwipeDistPx(dx, dy, releaseDir, bindings.ballSwipeTrackMode)
        val swipeThreshold = ballSwipeTracker.swipeThresholdPx
        if (ballSwipeTracker.hasArmedSwipe && !isDraggingBall && !ballLongPressTriggered &&
            !ballHeavyPressArmed && !ballHeavyPressCancelled
        ) {
            val hasLong = bindings.resolveBallLongSwipeAction(releaseDir) != PadAction.NONE
            val transition = advanceSwipe(dx, dy, effectiveDist, releaseDir, hasLong && repeatPausedAtPx < 0f)
            // A delayed callback may lose the race to UP. Only commit a stable
            // hold on the same rail, without starting a repeat after release.
            if (transition == BallSwipeTransition.NONE && pendingHoldDueMs > 0L &&
                upMs >= pendingHoldDueMs && withinHoldSlop(dx, dy)
            ) {
                ballSwipeTracker.upgradeToLongByHold(hasLong)
            }
            if (ballSwipeTracker.isCancelled) host.hapticCancel()
        }
        val lockedDir = ballSwipeTracker.activeDirection

        if (isDraggingBall) {
            isDraggingBall = false
            ballLongPressTriggered = false
            ballHeavyPressArmed = false
            ballHeavyPressCancelled = false
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            ballLongSwipeScaleBoost = 1f
            ballDragLastTimeNs = 0L
            ballDragHoverSettled = true
            visuals.resetIconToDefault()
            visuals.setRingHighlight(BALL_RING_ALPHA_REST)
            visuals.animateExitDragModeOnRelease()
            host.keepInBounds()
        } else if (ballLongPressTriggered) {
            ballLongPressTriggered = false
            ballHeavyPressArmed = false
            ballHeavyPressCancelled = false
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            host.snapBackToAnchor()
        } else if (ballHeavyPressCancelled) {
            ballHeavyPressCancelled = false
            ballHeavyPressArmed = false
            singleTimer.cancel()
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            host.snapBackToAnchor()
        } else if (ballHeavyPressArmed) {
            ballHeavyPressArmed = false
            singleTimer.cancel()
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            val act = heavyAction
            host.snapBackToAnchor()
            if (generation != touchGeneration) return
            if (act != PadAction.NONE && act != PadAction.MOVE_BALL) {
                if (act != PadAction.DRAG_LOCK) host.hapticRelease()
                host.performAction(act, withHaptic = false)
            }
        } else if (ballSwipeTracker.isCancelled) {
            // 用户拖回中心或滑向其他方向打断手势：不触发滑动动作，也不触发点击，平滑复位
            singleTimer.cancel()
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            ballSwipeTracker.reset()
            host.snapBackToAnchor()
        } else if (ballSwipeTracker.stage == BallSwipeStage.LONG) {
            singleTimer.cancel()
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            val dir = lockedDir ?: releaseDir
            val longAct = bindings.resolveBallLongSwipeAction(dir)
            ballSwipeTracker.reset()
            host.snapBackToAnchor()
            if (shouldSuppressBallReleaseActionAfterRepeat(repeatFiredBeforeRelease)) {
                // 持续触发会话已执行过动作：抬手不再补发，避免重复
            } else if (longAct != PadAction.NONE) {
                if (longAct != PadAction.DRAG_LOCK) host.hapticRelease()
                host.performAction(longAct, withHaptic = false)
            }
        } else if (ballSwipeTracker.hasArmedSwipe || effectiveDist >= swipeThreshold) {
            singleTimer.cancel()
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false

            if (shouldSuppressBallReleaseActionAfterRepeat(repeatFiredBeforeRelease)) {
                // 持续触发后抬手时手指微回拉回 SHORT：不得误触短滑或补发长滑
                ballSwipeTracker.reset()
                host.snapBackToAnchor()
                host.flushCancelledTapsIfIdle()
                host.flushPendingBoundsRebuild()
                return
            }
            val dir = lockedDir ?: releaseDir
            val longAct = bindings.resolveBallLongSwipeAction(dir)
            val promoteLong = shouldPromoteBallSwipeToLongOnRelease(
                mode = bindings.ballLongSwipeMode,
                hasLongAction = longAct != PadAction.NONE,
                distPx = effectiveDist,
                longThresholdPx = ballSwipeTracker.longThresholdFor(dir),
            )
            val act = if (promoteLong) longAct else bindings.resolveBallShortSwipeAction(dir)
            ballSwipeTracker.reset()
            host.snapBackToAnchor()
            if (act != PadAction.NONE) {
                if (act != PadAction.DRAG_LOCK) {
                    if (promoteLong) host.hapticLatch() else host.haptic()
                }
                host.performAction(act, withHaptic = false)
            }
        } else if (
            shouldTreatBallReleaseAsDoubleTap(
                doubleTapArmed = ballDoubleTapArmed,
                hasArmedSwipe = ballSwipeTracker.hasArmedSwipe,
                isCancelledByReturn = ballSwipeTracker.isCancelled,
                distPx = releaseDistance,
                swipeThresholdPx = swipeThreshold,
            )
        ) {
            // 第二次点击抬起（已锁定双击且未达到滑动阈值）：立即震动并触发双击动作
            ballDoubleTapArmed = false
            singleTimer.cancel()
            isWaitingForBallDoubleTap = false
            visuals.onClickPerformed()
            host.snapBackToAnchor()
            if (generation != touchGeneration) return
            if (doubleAction != PadAction.NONE) {
                if (doubleAction != PadAction.DRAG_LOCK) host.haptic()
                host.performAction(doubleAction, withHaptic = false)
            }
        } else if (
            shouldTreatBallReleaseAsSingleTap(
                hasArmedSwipe = ballSwipeTracker.hasArmedSwipe,
                isCancelledByReturn = ballSwipeTracker.isCancelled,
                distPx = releaseDistance,
                swipeThresholdPx = swipeThreshold,
            )
        ) {
            ballDoubleTapArmed = false
            visuals.onClickPerformed()
            host.snapBackToAnchor()
            if (generation != touchGeneration) return
            if (doubleAction == PadAction.NONE) {
                // 未开启双击功能：单击完全零延迟，立即震动并触发动作
                if (singleAction != PadAction.NONE) {
                    if (singleAction != PadAction.DRAG_LOCK) host.haptic()
                    host.performAction(singleAction, withHaptic = false)
                }
            } else {
                // 第一次点击抬起：仅在绑定单击动作时立即震动（消除感知延迟），并按是否绑定单击使用最优双击窗口
                if (singleAction != PadAction.NONE) {
                    host.haptic()
                }
                val timeoutMs = resolveBallDoubleTapTimeoutMs(singleAction)
                lastBallTapTime = upMs
                isWaitingForBallDoubleTap = true
                singleTimer.schedule(lastBallTapTime + timeoutMs)
            }
        } else {
            // 兜底：平滑复位
            ballDoubleTapArmed = false
            singleTimer.cancel()
            isWaitingForBallDoubleTap = false
            host.snapBackToAnchor()
        }
        host.flushCancelledTapsIfIdle()
        host.flushPendingBoundsRebuild()
    }

    // ───────────────────────── 生命周期与协同钩子 ─────────────────────────

    fun cancelTouchState() {
        cancelAllTimers()
        ballLongSwipeRepeatFired = false
        host.flushPendingLayoutsNow()
        ballTouchDown = false
        ballActivePointerId = INVALID_POINTER_ID
        visuals.setPressedVisual(false)
        isWaitingForBallDoubleTap = false
        ballDoubleTapArmed = false
        ballHeavyPressArmed = false
        ballHeavyPressCancelled = false
        ballLongSwipeScaleBoost = 1f
        ballCancelledOffsetX = 0f
        ballCancelledOffsetY = 0f
        ballCancelledLastTimeNs = 0L
        ballSwipeTracker.reset()
        hints.hideHintPill(animated = true, durationMs = 120L)
        host.dismissRadial(immediate = true)
        visuals.resetDeformation(animated = true, duration = 180L)
        if (isDraggingBall) {
            isDraggingBall = false
            ballDragLastTimeNs = 0L
            ballDragHoverSettled = true
            visuals.animateExitDragModeOnCancel()
            host.keepInBounds()
        } else {
            host.snapBackToAnchor()
        }
        ballLongPressTriggered = false
        ballMoved = false
    }

    fun onAccessibilityClick() {
        cancelAllTimers()
        isWaitingForBallDoubleTap = false
        ballDoubleTapArmed = false
    }

    fun onRadialBoundOpen(dragSession: Boolean) {
        visuals.setCharge(0f)
        visuals.onRadialBoundOpenVisual(dragSession)
    }

    fun onRadialNonDragSessionOpened() {
        cancelAllTimers()
        isWaitingForBallDoubleTap = false
        ballDoubleTapArmed = false
        ballLongSwipeRepeatFired = false
        ballSwipeTracker.reset()
        isDraggingBall = false
        ballMoved = false
        ballActivePointerId = INVALID_POINTER_ID
        visuals.setPressedVisual(false)
        ballTouchDown = false
        ballLongPressTriggered = false
        ballHeavyPressArmed = false
        ballHeavyPressCancelled = false
    }

    fun onWindowDetached() {
        onPanelRemoved()
        visuals.setPressedVisual(false)
        hints.hideHintPill(animated = false)
        visuals.resetDeformation(animated = false)
    }

    fun onEnterPassThrough() {
        val restorePull = shouldRestoreSwipePosition
        cancelAllTimers()
        isDraggingBall = false
        ballLongPressTriggered = false
        ballLongSwipeRepeatFired = false
        visuals.setPressedVisual(false)
        if (shouldResetBallStateOnEnterPassThrough(
                ballTouchDown = ballTouchDown,
                isWaitingForDoubleTap = isWaitingForBallDoubleTap,
                ballDoubleTapArmed = ballDoubleTapArmed,
                ballHeavyPressArmed = ballHeavyPressArmed,
            )
        ) {
            ballTouchDown = false
            ballActivePointerId = INVALID_POINTER_ID
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            ballHeavyPressArmed = false
            ballHeavyPressCancelled = false
            ballMoved = false
            ballSwipeTracker.reset()
            if (!host.isRadialBoundToBall) {
                visuals.resetDeformation(animated = false)
            }
        }
        hints.hideHintPill(animated = false)
        if (restorePull) {
            ballSwipeVisualPulled = false
            host.snapWindowToAnchorImmediately()
        }
    }

    fun onPanelRemoved() {
        cancelAllTimers()
        ballLongSwipeRepeatFired = false
        host.cancelSnapAnimator()
        ballTouchDown = false
        ballActivePointerId = INVALID_POINTER_ID
        isWaitingForBallDoubleTap = false
        ballDoubleTapArmed = false
        ballHeavyPressArmed = false
        ballHeavyPressCancelled = false
        ballLongSwipeScaleBoost = 1f
        ballSwipeVisualPulled = false
        ballCancelledOffsetX = 0f
        ballCancelledOffsetY = 0f
        ballCancelledLastTimeNs = 0L
        isDraggingBall = false
        ballLongPressTriggered = false
        ballMoved = false
        ballSwipeTracker.reset()
    }

    fun onSuspension() {
        val relocating = isDraggingBall || (!gestureMode && ballTouchDown && ballMoved)
        cancelAllTimers()
        ballLongSwipeRepeatFired = false
        ballTouchDown = false
        ballActivePointerId = INVALID_POINTER_ID
        visuals.setPressedVisual(false)
        isDraggingBall = false
        ballLongPressTriggered = false
        ballHeavyPressArmed = false
        ballHeavyPressCancelled = false
        ballLongSwipeScaleBoost = 1f
        ballSwipeVisualPulled = false
        ballCancelledOffsetX = 0f
        ballCancelledOffsetY = 0f
        ballCancelledLastTimeNs = 0L
        isWaitingForBallDoubleTap = false
        ballDoubleTapArmed = false
        ballMoved = false
        ballSwipeTracker.reset()
        host.cancelSnapAnimator()
        // 主动搬动保留新位置；滑动反馈的临时偏移不能成为新锚点。
        if (relocating) host.keepInBounds() else host.snapWindowToAnchorImmediately()
        visuals.resetDeformation(animated = false)
    }
}
