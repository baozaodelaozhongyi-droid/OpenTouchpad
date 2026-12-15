package io.github.opentouchpad.service

import io.github.opentouchpad.CURSOR_EDGE_NONE
import io.github.opentouchpad.CUSTOM_SWIPE_MIN_DISTANCE_DP
import io.github.opentouchpad.CursorEdgeHapticTracker
import io.github.opentouchpad.DragLockPadUpOutcome
import io.github.opentouchpad.MutablePointerBallisticsState
import io.github.opentouchpad.PadTouchOutcome
import io.github.opentouchpad.SwipeVelocityTracker
import io.github.opentouchpad.clampGestureCoord
import io.github.opentouchpad.computeCursorEdgePushAmount
import io.github.opentouchpad.insideTouchArea
import io.github.opentouchpad.resolveDragLockPadUpOutcome
import io.github.opentouchpad.resolvePadTouchOutcome
import io.github.opentouchpad.shouldScheduleLongPress
import io.github.opentouchpad.shouldSchedulePadDragLockStage2
import kotlin.math.abs
import kotlin.math.hypot

internal interface TouchpadGesturePrefs {
    val sensitivity: Float
    val pointerAccelEnabled: Boolean
    val pointerAccelMinMul: Float
    val pointerAccelMaxMul: Float
    val pointerAccelThresholdDpPerSec: Float
    val pressFeedback: Boolean
    val touchRingEnabled: Boolean
    val padEdgeDeadZoneDp: Int
    val longPressMs: Int
    val padDragLockGestureEnabled: Boolean
    val padDragLockExtraHoldMs: Int
    val haptics: Boolean
    val edgeHaptics: Boolean
}

internal interface TouchpadFeedback {
    fun onCursorEdgeMotion(
        vxDpPerSec: Float,
        edgePushX: Float,
        edgePushY: Float,
        eventTimeNs: Long,
    )
    fun onPadPressDown(rawX: Float, rawY: Float, localX: Float, localY: Float)
    fun onPadPressMove(rawX: Float, rawY: Float, localX: Float, localY: Float)
    fun onPadPressRelease()
    fun resetPressFeedback()

    fun onCursorTouchDown(eventTimeNs: Long, longPressMs: Long)
    fun onCursorMovedPastSlop()
    fun onCursorLongPressLatched()
    fun onCursorTouchUp()

    fun onTouchRingPress()
    fun onTouchRingMove(x: Float, y: Float, immediate: Boolean)
    fun onTouchRingRelease()
}

internal interface TouchpadDrag {
    val dragging: Boolean
    fun startDrag(armTimeout: Boolean = true)
    fun endDrag()
    fun cancelDrag()
    fun pauseDragTimeout()
    fun refreshDragTimeout()
    fun appendDragTrailPoint(x: Float, y: Float)
}

internal interface TouchpadGestureHost {
    val screenW: Int
    val screenH: Int
    val density: Float
    val padCornerRadius: Float
    val isPassThroughActive: Boolean
    val isFullPanelVisible: Boolean
    val hasPendingTouchableRegion: Boolean
    val isTrailingPinholeScheduled: Boolean
    val cursorX: Float
    val cursorY: Float

    fun dpToPx(dp: Int): Int

    fun onCancelPanelGlide()
    fun onSyncScreenBounds()
    fun onCursorMoved(nextX: Float, nextY: Float)
    fun onEdgeHapticTick()
    fun onHapticLatch()

    fun onTapClick()
    fun onLongPressAtCursor()
    fun onCustomSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        vx: Float,
        vy: Float,
    )

    fun onFlushTouchableRegion(force: Boolean)
    fun onScheduleTouchableRegionUpdate()
    fun onFlushCancelledTapsIfIdle()
    fun onFlushPendingBoundsRebuild()
}

/**
 * 纯 JVM 可测的触控板触摸与手势状态机：
 * 1. 承载边缘死区拒绝、单指主指针跟踪与副指/掌缘抬起防护、光标弹道加速与屏幕边缘震动；
 * 2. 承载一阶长按（抬手长按 / 拖动自定义滑动含松手速度）与二阶长按拖拽锁定完整流转；
 * 3. 所有定时 Runnable 经 [GestureDispatchScheduler] 调度并在穿透、息屏、中断、面板移除和取消时成对清理，零 `android.*` 依赖。
 */
internal class TouchpadGestureEngine(
    private val host: TouchpadGestureHost,
    private val prefs: TouchpadGesturePrefs,
    private val feedback: TouchpadFeedback,
    private val drag: TouchpadDrag,
    private val scheduler: GestureDispatchScheduler,
    private val clock: GestureClock,
) {
    companion object {
        const val INVALID_POINTER_ID = -1
        private const val PAD_MOVE_SLOP_DP = 6
    }

    // 触控板手指与指针状态
    private var padFingerDown = false
    private var padActivePointerId = INVALID_POINTER_ID
    /**
     * 这次触摸是从触控板边缘那一圈（含圆角外侧）开始的：整段忽略，防止按旁边按钮时误碰。
     * 主指 ACTION_POINTER_UP 完结后亦置 true，忽略残余副指直至全部抬起。
     */
    private var padTouchIgnored = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var downTime = 0L
    private var moved = false
    private var longPressFired = false

    private var customSwipeArmed = false
    private var dragLockTriggeredByPadHold = false
    private var customSwipeStartX = 0f
    private var customSwipeStartY = 0f
    private var customSwipeEndX = 0f
    private var customSwipeEndY = 0f

    private val swipeVelocityTracker = SwipeVelocityTracker()
    private val pointerBallistics = MutablePointerBallisticsState()
    private val edgeHapticTracker = CursorEdgeHapticTracker()

    // 只读状态查询
    val isFingerDown: Boolean get() = padFingerDown
    val activePointerId: Int get() = padActivePointerId
    val isTouchIgnored: Boolean get() = padTouchIgnored
    val isMoved: Boolean get() = moved
    val isLongPressFired: Boolean get() = longPressFired
    val isCustomSwipeArmed: Boolean get() = customSwipeArmed
    val isDragLockTriggeredByPadHold: Boolean get() = dragLockTriggeredByPadHold
    val swipeStartX: Float get() = customSwipeStartX
    val swipeStartY: Float get() = customSwipeStartY
    val swipeEndX: Float get() = customSwipeEndX
    val swipeEndY: Float get() = customSwipeEndY

    private val dragLockStage2Runnable = Runnable {
        if (!moved && padFingerDown && longPressFired && customSwipeArmed &&
            !host.isPassThroughActive && !drag.dragging &&
            prefs.padDragLockGestureEnabled
        ) {
            customSwipeArmed = false
            dragLockTriggeredByPadHold = true
            feedback.onTouchRingRelease()
            drag.startDrag(armTimeout = false)
        }
    }

    private val longPressRunnable = Runnable {
        if (!moved && padFingerDown && !host.isPassThroughActive) {
            longPressFired = true
            customSwipeArmed = true
            val cx = host.cursorX
            val cy = host.cursorY
            customSwipeStartX = cx
            customSwipeStartY = cy
            customSwipeEndX = cx
            customSwipeEndY = cy
            host.onFlushTouchableRegion(true)
            swipeVelocityTracker.reset()
            swipeVelocityTracker.addMovement(clock.uptimeMillis(), cx, cy)
            if (prefs.touchRingEnabled) {
                feedback.onTouchRingMove(cx, cy, immediate = true)
                feedback.onTouchRingPress()
            }
            feedback.onCursorLongPressLatched()
            host.onHapticLatch()
            if (shouldSchedulePadDragLockStage2(prefs.padDragLockGestureEnabled, drag.dragging)) {
                scheduler.removeCallbacks(dragLockStage2Runnable)
                scheduler.postDelayed(dragLockStage2Runnable, prefs.padDragLockExtraHoldMs.toLong())
            }
        }
    }

    fun resetPointerTrackers() {
        swipeVelocityTracker.reset()
        pointerBallistics.reset()
    }

    fun resetBallistics() {
        pointerBallistics.reset()
    }

    fun resetEdgeHaptics() {
        edgeHapticTracker.reset()
    }

    fun syncEdgeHapticPosition(cursorX: Float, cursorY: Float) {
        edgeHapticTracker.syncInitialPosition(
            cursorX,
            cursorY,
            (host.screenW - 1).coerceAtLeast(0).toFloat(),
            (host.screenH - 1).coerceAtLeast(0).toFloat(),
        )
    }

    fun onTouchDown(
        pointerId: Int,
        rawX: Float,
        rawY: Float,
        localX: Float,
        localY: Float,
        padW: Float,
        padH: Float,
        hasPad: Boolean,
        eventTimeNs: Long,
    ) {
        if (host.isPassThroughActive) return
        host.onCancelPanelGlide()
        host.onSyncScreenBounds()
        padFingerDown = false
        padTouchIgnored = hasPad && padW > 0f && padH > 0f && !insideTouchArea(
            localX,
            localY,
            padW,
            padH,
            host.padCornerRadius,
            host.dpToPx(prefs.padEdgeDeadZoneDp).toFloat(),
        )
        padActivePointerId = if (padTouchIgnored) INVALID_POINTER_ID else pointerId
        if (padTouchIgnored) return

        padFingerDown = true
        if (prefs.pressFeedback) {
            feedback.onPadPressDown(rawX, rawY, localX, localY)
        }
        downRawX = rawX
        downRawY = rawY
        lastRawX = rawX
        lastRawY = rawY
        downTime = eventTimeNs / 1_000_000L
        moved = false
        longPressFired = false
        customSwipeArmed = false
        dragLockTriggeredByPadHold = false
        val cx = host.cursorX
        val cy = host.cursorY
        customSwipeStartX = cx
        customSwipeStartY = cy
        customSwipeEndX = cx
        customSwipeEndY = cy
        resetPointerTrackers()
        syncEdgeHapticPosition(cx, cy)
        feedback.onCursorTouchDown(eventTimeNs, prefs.longPressMs.toLong())
        scheduler.removeCallbacks(longPressRunnable)
        scheduler.removeCallbacks(dragLockStage2Runnable)
        // 拖拽锁定期间触控板只移动光标，不点击、不长按，同时暂停无操作超时避免在滑动中途过期
        if (drag.dragging) {
            drag.pauseDragTimeout()
        } else {
            if (shouldScheduleLongPress(dragging = false)) {
                scheduler.postDelayed(longPressRunnable, prefs.longPressMs.toLong())
            }
        }
    }

    fun onTouchMove(
        pointerId: Int,
        rawX: Float,
        rawY: Float,
        localX: Float,
        localY: Float,
        eventTimeNs: Long,
    ) {
        if (host.isPassThroughActive || padTouchIgnored) return
        if (!padFingerDown || padActivePointerId == INVALID_POINTER_ID) return
        if (pointerId != padActivePointerId) return

        if (prefs.pressFeedback) {
            feedback.onPadPressMove(rawX, rawY, localX, localY)
        }
        applyMotion(rawX, rawY, eventTimeNs)
    }

    private fun applyMotion(rawX: Float, rawY: Float, eventTimeNs: Long) {
        val slop = host.dpToPx(PAD_MOVE_SLOP_DP).toFloat()
        val density = host.density
        val dx = rawX - lastRawX
        val dy = rawY - lastRawY
        lastRawX = rawX
        lastRawY = rawY
        if (abs(rawX - downRawX) > slop || abs(rawY - downRawY) > slop) {
            if (!moved) {
                moved = true
                scheduler.removeCallbacks(longPressRunnable)
                scheduler.removeCallbacks(dragLockStage2Runnable)
                feedback.onCursorMovedPastSlop()
            }
        }
        val accel = pointerBallistics.onMove(
            dxPx = dx,
            dyPx = dy,
            eventTimeNs = eventTimeNs,
            density = density,
            minMultiplier = prefs.pointerAccelMinMul,
            maxMultiplier = prefs.pointerAccelMaxMul,
            thresholdDpPerSec = prefs.pointerAccelThresholdDpPerSec,
            accelerationEnabled = prefs.pointerAccelEnabled,
        )
        val effectiveGain = prefs.sensitivity * accel
        val stepX = dx * effectiveGain
        val stepY = dy * effectiveGain
        val rawNextX = host.cursorX + stepX
        val rawNextY = host.cursorY + stepY
        val nextX = clampGestureCoord(rawNextX, host.screenW)
        val nextY = clampGestureCoord(rawNextY, host.screenH)
        host.onCursorMoved(nextX, nextY)

        val maxCursorX = (host.screenW - 1).coerceAtLeast(0).toFloat()
        val maxCursorY = (host.screenH - 1).coerceAtLeast(0).toFloat()
        val eventTimeMs = eventTimeNs / 1_000_000L
        if (prefs.haptics && prefs.edgeHaptics) {
            if (edgeHapticTracker.onCursorMoved(nextX, nextY, maxCursorX, maxCursorY, density, eventTimeMs) != CURSOR_EDGE_NONE) {
                host.onEdgeHapticTick()
            }
        }
        val pushX = computeCursorEdgePushAmount(rawNextX, maxCursorX, stepX, density)
        val pushY = computeCursorEdgePushAmount(rawNextY, maxCursorY, stepY, density)
        val cursorVxDpPerSec = pointerBallistics.smoothedVxDpPerSec * effectiveGain
        feedback.onCursorEdgeMotion(
            vxDpPerSec = cursorVxDpPerSec,
            edgePushX = pushX,
            edgePushY = pushY,
            eventTimeNs = eventTimeNs,
        )

        if (customSwipeArmed) {
            customSwipeEndX = nextX
            customSwipeEndY = nextY
            swipeVelocityTracker.addMovement(eventTimeMs, nextX, nextY)
            if (prefs.touchRingEnabled) {
                feedback.onTouchRingMove(nextX, nextY, immediate = false)
            }
        }
        drag.appendDragTrailPoint(nextX, nextY)
    }

    fun onPointerUp(pointerId: Int, eventTimeNs: Long, rawX: Float = lastRawX, rawY: Float = lastRawY) {
        if (host.isPassThroughActive || padTouchIgnored) return
        if (!padFingerDown || padActivePointerId == INVALID_POINTER_ID) return
        if (pointerId != padActivePointerId) return
        // 主指抬起而副指/掌缘仍在屏上：立即按主指完结本次触摸，并忽略残余副指直至全部抬起，防止光标瞬移或误拖
        finishTouchUp(eventTimeNs, rawX, rawY)
        padTouchIgnored = true
        padActivePointerId = INVALID_POINTER_ID
    }

    /**
     * 横屏自动隐藏时立即作废本次手势，但仍等最后一指 UP/CANCEL 后再允许宿主拆窗。
     * 即使松手前转回竖屏，也不能把旧触摸解释为新点击、滑动或拖拽落位。
     */
    fun onLandscapeAutoHide() {
        if (drag.dragging) drag.cancelDrag()
        if (!padFingerDown || padTouchIgnored) return
        cancelTouchState()
        // 仅保留物理按下状态。活动指针和长按任务已清除，剩余事件只负责结束等待。
        padFingerDown = true
        padTouchIgnored = true
    }

    fun onTouchUp(eventTimeNs: Long, rawX: Float = lastRawX, rawY: Float = lastRawY) {
        if (host.isPassThroughActive) {
            cancelTouchState()
            host.onFlushCancelledTapsIfIdle()
            host.onFlushPendingBoundsRebuild()
            return
        }
        if (padTouchIgnored) {
            padFingerDown = false
            padTouchIgnored = false
            padActivePointerId = INVALID_POINTER_ID
            host.onFlushCancelledTapsIfIdle()
            host.onFlushPendingBoundsRebuild()
            return
        }
        finishTouchUp(eventTimeNs, rawX, rawY)
    }

    fun onTouchCancel() {
        if (host.isPassThroughActive) {
            cancelTouchState()
            host.onFlushCancelledTapsIfIdle()
            host.onFlushPendingBoundsRebuild()
            return
        }
        if (padTouchIgnored) {
            padFingerDown = false
            padTouchIgnored = false
            padActivePointerId = INVALID_POINTER_ID
            host.onFlushCancelledTapsIfIdle()
            host.onFlushPendingBoundsRebuild()
            return
        }
        cancelTouchState()
        host.onFlushCancelledTapsIfIdle()
        host.onFlushPendingBoundsRebuild()
    }

    fun onPassThroughEntered() {
        scheduler.removeCallbacks(longPressRunnable)
        scheduler.removeCallbacks(dragLockStage2Runnable)
        dragLockTriggeredByPadHold = false
    }

    fun onScreenOff() {
        scheduler.removeCallbacks(longPressRunnable)
        scheduler.removeCallbacks(dragLockStage2Runnable)
        val wasPadFingerDown = padFingerDown
        padFingerDown = false
        padActivePointerId = INVALID_POINTER_ID
        padTouchIgnored = false
        dragLockTriggeredByPadHold = false
        customSwipeArmed = false
        resetPointerTrackers()
        resetEdgeHaptics()
        if (wasPadFingerDown && drag.dragging) {
            drag.refreshDragTimeout()
        }
    }

    fun onInterrupt() {
        feedback.resetPressFeedback()
        scheduler.removeCallbacks(longPressRunnable)
        scheduler.removeCallbacks(dragLockStage2Runnable)
        padFingerDown = false
        padActivePointerId = INVALID_POINTER_ID
        padTouchIgnored = false
        dragLockTriggeredByPadHold = false
        customSwipeArmed = false
        resetPointerTrackers()
        resetEdgeHaptics()
    }

    fun onPanelRemoved() {
        feedback.resetPressFeedback()
        val wasPadFingerDown = padFingerDown
        val wasCustomSwipeArmed = customSwipeArmed
        padFingerDown = false
        padActivePointerId = INVALID_POINTER_ID
        padTouchIgnored = false
        dragLockTriggeredByPadHold = false
        customSwipeArmed = false
        scheduler.removeCallbacks(longPressRunnable)
        scheduler.removeCallbacks(dragLockStage2Runnable)
        resetPointerTrackers()
        if (wasPadFingerDown && drag.dragging) {
            drag.refreshDragTimeout()
        }
        if (wasCustomSwipeArmed) {
            feedback.onTouchRingRelease()
        }
    }

    fun cancelTouchState() {
        val wasDown = padFingerDown
        val wasCustomSwipeArmed = customSwipeArmed
        padFingerDown = false
        padActivePointerId = INVALID_POINTER_ID
        padTouchIgnored = false
        dragLockTriggeredByPadHold = false
        scheduler.removeCallbacks(longPressRunnable)
        scheduler.removeCallbacks(dragLockStage2Runnable)
        resetPointerTrackers()
        feedback.onCursorTouchUp()
        customSwipeArmed = false
        if (wasCustomSwipeArmed) feedback.onTouchRingRelease()
        if (drag.dragging) {
            drag.refreshDragTimeout()
        }
        if (wasCustomSwipeArmed || host.hasPendingTouchableRegion || host.isTrailingPinholeScheduled) {
            if (host.isFullPanelVisible) {
                host.onFlushTouchableRegion(true)
            } else {
                host.onScheduleTouchableRegionUpdate()
            }
        }
        if (wasDown && prefs.pressFeedback) {
            feedback.onPadPressRelease()
        }
    }

    private fun finishTouchUp(eventTimeNs: Long, rawX: Float, rawY: Float) {
        // UP may carry the final segment. A stationary release must not refresh velocity.
        if (padFingerDown && rawX.isFinite() && rawY.isFinite() && (rawX != lastRawX || rawY != lastRawY)) {
            applyMotion(rawX, rawY, eventTimeNs)
        }
        val eventTimeMs = eventTimeNs / 1_000_000L
        val wasDown = padFingerDown
        val wasCustomSwipeArmed = customSwipeArmed
        val wasDragLockTriggeredByPadHold = dragLockTriggeredByPadHold
        padFingerDown = false
        padActivePointerId = INVALID_POINTER_ID
        dragLockTriggeredByPadHold = false
        if (prefs.pressFeedback) {
            feedback.onPadPressRelease()
        }
        scheduler.removeCallbacks(longPressRunnable)
        scheduler.removeCallbacks(dragLockStage2Runnable)
        val (vx, vy) = if (customSwipeArmed) {
            swipeVelocityTracker.computeVelocity(eventTimeMs)
        } else {
            0f to 0f
        }
        resetPointerTrackers()
        feedback.onCursorTouchUp()
        if (!wasDown) {
            customSwipeArmed = false
            if (drag.dragging) {
                drag.refreshDragTimeout()
            }
            if (wasCustomSwipeArmed || host.hasPendingTouchableRegion || host.isTrailingPinholeScheduled) {
                host.onFlushTouchableRegion(true)
            }
            host.onFlushCancelledTapsIfIdle()
            host.onFlushPendingBoundsRebuild()
            return
        }
        val distance = hypot(customSwipeEndX - customSwipeStartX, customSwipeEndY - customSwipeStartY)
        if (drag.dragging) {
            // 拖拽锁定期间：本次若开启触控板手势且原地轻点，直接落位结束；否则保持锁定并刷新无操作超时
            customSwipeArmed = false
            val dragUpOutcome = resolveDragLockPadUpOutcome(
                triggeredByCurrentTouch = wasDragLockTriggeredByPadHold,
                moved = moved,
                padDragLockGestureEnabled = prefs.padDragLockGestureEnabled,
            )
            if (dragUpOutcome == DragLockPadUpOutcome.COMMIT_DROP) {
                drag.endDrag()
            } else {
                drag.refreshDragTimeout()
            }
            if (wasCustomSwipeArmed || host.hasPendingTouchableRegion || host.isTrailingPinholeScheduled) {
                host.onFlushTouchableRegion(true)
            }
            host.onFlushCancelledTapsIfIdle()
            host.onFlushPendingBoundsRebuild()
            return
        }
        val minSwipeDist = host.dpToPx(CUSTOM_SWIPE_MIN_DISTANCE_DP).toFloat()
        val outcome = resolvePadTouchOutcome(longPressFired, moved, distance, minSwipeDist)
        // 松手即收缩：触控板长按松手时圆环立即收缩，不再在松手后强行多停留
        if (customSwipeArmed) feedback.onTouchRingRelease()
        when (outcome) {
            PadTouchOutcome.CUSTOM_SWIPE -> host.onCustomSwipe(
                customSwipeStartX,
                customSwipeStartY,
                customSwipeEndX,
                customSwipeEndY,
                vx,
                vy,
            )
            PadTouchOutcome.LONG_PRESS -> host.onLongPressAtCursor()
            PadTouchOutcome.CLICK -> host.onTapClick()
            PadTouchOutcome.MOVE_ONLY -> Unit
        }
        customSwipeArmed = false
        if ((outcome == PadTouchOutcome.MOVE_ONLY || wasCustomSwipeArmed) &&
            outcome != PadTouchOutcome.CUSTOM_SWIPE &&
            (wasCustomSwipeArmed || host.hasPendingTouchableRegion || host.isTrailingPinholeScheduled)
        ) {
            host.onFlushTouchableRegion(true)
        }
        host.onFlushCancelledTapsIfIdle()
        host.onFlushPendingBoundsRebuild()
    }
}
