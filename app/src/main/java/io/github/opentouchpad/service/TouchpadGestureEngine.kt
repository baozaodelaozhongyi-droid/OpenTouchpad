package io.github.opentouchpad.service

import io.github.opentouchpad.CURSOR_EDGE_NONE
import io.github.opentouchpad.MIN_DRAG_DISTANCE_PX
import io.github.opentouchpad.SnapMotion
import io.github.opentouchpad.CursorEdgeHapticTracker
import io.github.opentouchpad.DragLockPadUpOutcome
import io.github.opentouchpad.MutablePointerBallisticsState
import io.github.opentouchpad.MutablePointerFilter
import io.github.opentouchpad.MutablePointerTremorFilter
import io.github.opentouchpad.PadTouchOutcome
import io.github.opentouchpad.SwipeVelocityTracker
import io.github.opentouchpad.TREMOR_STRENGTH_DEFAULT_PERCENT
import io.github.opentouchpad.TrailPoint
import io.github.opentouchpad.TwoFingerOrientation
import io.github.opentouchpad.TwoFingerState
import io.github.opentouchpad.clampGestureCoord
import io.github.opentouchpad.computeCursorEdgePushAmount
import io.github.opentouchpad.insideTouchArea
import io.github.opentouchpad.isTremorTouchBounce
import io.github.opentouchpad.pixelPoint
import io.github.opentouchpad.resolveDragLockPadUpOutcome
import io.github.opentouchpad.resolvePadTouchOutcome
import io.github.opentouchpad.shouldScheduleLongPress
import io.github.opentouchpad.shouldSchedulePadDragLockStage2
import io.github.opentouchpad.smoothRamp
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

internal interface TouchpadGesturePrefs {
    val sensitivity: Float
    val cursorStartDeadzoneDp: Int
    val pointerSmoothingMs: Int
    val pointerSmoothingDragOnly: Boolean
    val dragPrecisionFloor: Float
    val dragLockDropGuardMs: Int
    val pointerAccelEnabled: Boolean
    val pointerAccelMinMul: Float
    val pointerAccelMaxMul: Float
    val pointerAccelThresholdDpPerSec: Float
    val pressFeedback: Boolean
    val touchRingEnabled: Boolean
    val padEdgeDeadZoneDp: Int
    val longPressMs: Int
    val twoFingerOrientation: TwoFingerOrientation
    val twoFingerSpacingDp: Int
    val twoFingerLongPressMs: Int
    val padDragLockGestureEnabled: Boolean
    val padDragLockExtraHoldMs: Int
    val haptics: Boolean
    val edgeHaptics: Boolean
    val tremorEnabled: Boolean get() = false
    val tremorStrengthPercent: Int get() = TREMOR_STRENGTH_DEFAULT_PERCENT
}

internal interface TouchpadFeedback {
    fun setLiveSwipeInput(active: Boolean)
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
    fun onCursorTouchUp(allowReleaseSnap: Boolean = false)

    fun onSwipePreview(startX: Float, startY: Float, x: Float, y: Float)
    fun onTouchRingRelease()
}

internal interface TouchpadDrag {
    val singleSwipe: LiveStrokeStream<TrailPoint>? get() = null
    val twoFinger: TwoFingerSession? get() = null
    fun finishTwoFinger(moved: Boolean, held: Boolean, vx: Float, vy: Float) {}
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
    val dwellClickEnabled: Boolean get() = false
    val targetLockBoost: Float get() = 0f
    fun adjustCursorStep(dx: Float, dy: Float, direct: Boolean, motion: SnapMotion): Pair<Float, Float>? = null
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
        private const val DROP_CONTACT_ROLL_NS = 60_000_000L
    }

    // 触控板手指与指针状态
    private var padFingerDown = false
    private var padActivePointerId = INVALID_POINTER_ID
    /**
     * 这次触摸是从触控板边缘那一圈（含圆角外侧）开始的：整段忽略，防止按旁边按钮时误碰。
     * 主指 ACTION_POINTER_UP 完结后亦置 true，忽略残余副指直至全部抬起。
     */
    private var padTouchIgnored = false
    private var downCursorX = 0f
    private var downCursorY = 0f
    // A normal contact can already be moving the cursor while still eligible
    // for a tap or hold. Only moved commits the gesture and cancels timers.
    private var motionStarted = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var dropRestX = 0f
    private var dropRestY = 0f
    private var originTimeNs = 0L
    private var lastMotionNs = 0L
    private var lastTremorRawX = 0f
    private var lastTremorRawY = 0f
    private var lastTremorNs = 0L
    private var lastTouchUpNs = 0L
    private var lastTouchUpRawX = 0f
    private var lastTouchUpRawY = 0f
    private var lastDx = 0f
    private var lastDy = 0f
    private var activeLongPressMs = 0L
    private var moved = false
    private var longPressFired = false

    private var customSwipeArmed = false
    private var liveSwipe: LiveStrokeStream<TrailPoint>? = null
        set(value) {
            if (field === value) return
            field = value
            feedback.setLiveSwipeInput(value?.busy == true)
        }
    val hasLiveSwipe get() = liveSwipe != null
    val hasLivePair get() = drag.twoFinger?.stream != null

    private fun cancelLiveSwipe() {
        val stream = liveSwipe
        liveSwipe = null
        stream?.cancel()
    }
    private var dragLockTriggeredByPadHold = false
    private var customSwipeStartX = 0f
    private var customSwipeStartY = 0f
    private var customSwipeEndX = 0f
    private var customSwipeEndY = 0f

    private val swipeVelocityTracker = SwipeVelocityTracker()
    private val pointerFilter = MutablePointerFilter()
    private val snapMotion = SnapMotion()
    private val pointerTremorFilter = MutablePointerTremorFilter()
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
            restoreAnchor()
            cancelLiveSwipe()
            customSwipeArmed = false
            dragLockTriggeredByPadHold = true
            rebaseMotion(clock.uptimeMillis() * 1_000_000L)
            feedback.onTouchRingRelease()
            drag.startDrag(armTimeout = false)
        }
    }

    private val longPressRunnable = Runnable {
        if (!moved && padFingerDown && !host.isPassThroughActive) {
            restoreAnchor()
            longPressFired = true
            val dual = drag.twoFinger
            if (dual?.state == TwoFingerState.ZOOM) {
                dual.cancelContact()
                host.onFlushTouchableRegion(true)
                rebaseMotion(clock.uptimeMillis() * 1_000_000L)
                feedback.onCursorLongPressLatched()
                host.onHapticLatch()
                return@Runnable
            }
            customSwipeArmed = true
            val cx = host.cursorX
            val cy = host.cursorY
            customSwipeStartX = cx
            customSwipeStartY = cy
            customSwipeEndX = cx
            customSwipeEndY = cy
            if (dual == null && !drag.dragging) {
                // The live start check verifies the pixel is outside the panel.
                // Send DOWN before updating the overlay's touchable region.
                liveSwipe = drag.singleSwipe?.also { it.begin(pixelPoint(cx, cy)) }?.takeIf { it.claimed }
            }
            host.onFlushTouchableRegion(true)
            val now = clock.uptimeMillis()
            rebaseMotion(now * 1_000_000L)
            dual?.hold()
            val start = dual?.position
            if (liveSwipe == null) swipeVelocityTracker.addMovement(now, start?.x ?: cx, start?.y ?: cy)
            if (dual == null && liveSwipe == null && prefs.touchRingEnabled) {
                feedback.onSwipePreview(cx, cy, cx, cy)
            }
            feedback.onCursorLongPressLatched()
            host.onHapticLatch()
            if (dual == null && liveSwipe == null &&
                shouldSchedulePadDragLockStage2(prefs.padDragLockGestureEnabled, drag.dragging)
            ) {
                scheduler.removeCallbacks(dragLockStage2Runnable)
                scheduler.postDelayed(dragLockStage2Runnable, prefs.padDragLockExtraHoldMs.toLong())
            }
        }
    }

    private fun restoreAnchor() {
        // Never reconstruct this from accumulated deltas. Acceleration,
        // filtering and screen-edge clipping are not reversible.
        val x = clampGestureCoord(downCursorX, host.screenW)
        val y = clampGestureCoord(downCursorY, host.screenH)
        if (host.cursorX != x || host.cursorY != y) host.onCursorMoved(x, y)
    }

    private fun discardTentativeMotion() {
        if (padFingerDown && motionStarted && !moved && !drag.dragging) {
            motionStarted = false
            restoreAnchor()
        }
    }

    // Discard finger roll accumulated during the preceding hold, including its velocity.
    private fun rebaseMotion(timeNs: Long) {
        motionStarted = false
        downRawX = lastRawX
        downRawY = lastRawY
        dropRestX = lastRawX
        dropRestY = lastRawY
        originTimeNs = timeNs
        lastMotionNs = timeNs
        lastTremorRawX = lastRawX
        lastTremorRawY = lastRawY
        lastTremorNs = timeNs
        resetPointerTrackers()
    }

    fun resetPointerTrackers() {
        pointerFilter.reset()
        pointerTremorFilter.reset()
        lastDx = 0f
        lastDy = 0f
        swipeVelocityTracker.reset()
        pointerBallistics.reset()
    }

    fun clearSmoothing() = pointerFilter.clearSmoothing()

    fun resetTremorFilter() = pointerTremorFilter.reset()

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
        if (host.isPassThroughActive || !rawX.isFinite() || !rawY.isFinite()) return
        cancelLiveSwipe()
        discardTentativeMotion()
        host.onCancelPanelGlide()
        host.onSyncScreenBounds()
        padFingerDown = false
        val outsideArea = hasPad && padW > 0f && padH > 0f && !insideTouchArea(
            localX,
            localY,
            padW,
            padH,
            host.padCornerRadius,
            host.dpToPx(prefs.padEdgeDeadZoneDp).toFloat(),
        )
        val tremorBounce = !outsideArea &&
            prefs.tremorEnabled &&
            !drag.dragging &&
            drag.twoFinger == null &&
            lastTouchUpNs > 0L &&
            isTremorTouchBounce(
                elapsedSinceUpNs = eventTimeNs - lastTouchUpNs,
                distFromLastUpPx = hypot(rawX - lastTouchUpRawX, rawY - lastTouchUpRawY),
                density = host.density,
                strengthPercent = prefs.tremorStrengthPercent,
            )
        padTouchIgnored = outsideArea || tremorBounce
        padActivePointerId = if (padTouchIgnored) INVALID_POINTER_ID else pointerId
        if (padTouchIgnored) {
            drag.twoFinger?.cancelContact()
            return
        }

        padFingerDown = true
        if (prefs.pressFeedback) {
            feedback.onPadPressDown(rawX, rawY, localX, localY)
        }
        lastRawX = rawX
        lastRawY = rawY
        rebaseMotion(eventTimeNs)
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
        downCursorX = cx
        downCursorY = cy
        if (prefs.tremorEnabled) {
            pointerTremorFilter.recordCursorAnchor(eventTimeNs, cx, cy)
        }
        syncEdgeHapticPosition(cx, cy)
        val dual = drag.twoFinger
        activeLongPressMs = (if (dual == null) prefs.longPressMs else prefs.twoFingerLongPressMs).toLong()
        // Dwell owns ordinary holds. Explicit two-finger modes have their own timers.
        val scheduleLongPress = !drag.dragging &&
            (dual != null || !host.dwellClickEnabled) &&
            dual?.state != TwoFingerState.ROTATE &&
            shouldScheduleLongPress(dragging = false)
        feedback.onCursorTouchDown(eventTimeNs, if (scheduleLongPress) activeLongPressMs else 0L)
        scheduler.removeCallbacks(longPressRunnable)
        scheduler.removeCallbacks(dragLockStage2Runnable)
        // 拖拽锁定期间触控板只移动光标，不点击、不长按，同时暂停无操作超时避免在滑动中途过期
        dual?.begin(cx, cy, prefs)
        if (drag.dragging) {
            drag.pauseDragTimeout()
        } else if (scheduleLongPress) {
            // DOWN may already have waited for the UI thread and preview setup.
            // Match the progress animation's input timestamp. Even overdue holds
            // stay queued so an already pending UP or CANCEL can still win.
            val live = if (dual == null) drag.singleSwipe != null else dual.stream != null
            val elapsed = if (live) clock.uptimeMillis() - eventTimeNs / 1_000_000L else 0L
            scheduler.postDelayed(longPressRunnable, (activeLongPressMs - elapsed.coerceAtLeast(0L)).coerceAtLeast(0L))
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
        if (pointerId != padActivePointerId || !rawX.isFinite() || !rawY.isFinite()) return

        // Submit live input before setting up this report's pad tilt animation.
        applyMotion(rawX, rawY, eventTimeNs)
        if (prefs.pressFeedback) {
            feedback.onPadPressMove(rawX, rawY, localX, localY)
        }
    }

    private fun beyondFlingSlop(): Boolean =
        hypot(lastRawX - downRawX, lastRawY - downRawY) > host.dpToPx(PAD_MOVE_SLOP_DP)

    private fun applyMotion(rawX: Float, rawY: Float, eventTimeNs: Long, release: Boolean = false) {
        if (!rawX.isFinite() || !rawY.isFinite()) return
        val dual = drag.twoFinger
        if (dual != null && dual.adjusting && !(dual.state == TwoFingerState.ZOOM && longPressFired)) {
            var dx = rawX - downRawX
            var dy = rawY - downRawY
            if (dual.state == TwoFingerState.ZOOM) {
                if (!moved) {
                    val slopPx = host.dpToPx(PAD_MOVE_SLOP_DP).toFloat()
                    val dist = hypot(dx, dy)
                    if (dist <= slopPx) return
                    moved = true
                    scheduler.removeCallbacks(longPressRunnable)
                    feedback.onCursorMovedPastSlop()
                    val advance = slopPx / dist
                    downRawX += dx * advance
                    downRawY += dy * advance
                    dx = rawX - downRawX
                    dy = rawY - downRawY
                }
            } else {
                // Project before testing slop. Cross-axis drift must never arm rotation.
                if (!moved) {
                    if (abs(dx) <= host.dpToPx(PAD_MOVE_SLOP_DP)) return
                    moved = true
                    feedback.onCursorMovedPastSlop()
                }
            }
            if (rawX == lastRawX && rawY == lastRawY) return
            lastRawX = rawX
            lastRawY = rawY
            dual.move(dx * prefs.sensitivity, dy * prefs.sensitivity, 0f, 0f, held = false, release = release)
            return
        }
        val density = host.density.coerceAtLeast(1f)
        val precision = customSwipeArmed || drag.dragging
        val tremorActive = prefs.tremorEnabled && !precision && dual == null
        var dx = rawX - lastRawX
        var dy = rawY - lastRawY
        val dt = eventTimeNs - lastMotionNs
        if (release) {
            if (dx == 0f && dy == 0f) return
            // Small UP-only shifts are usually finger peel. Retain a coherent fast
            // tail and large, UP-only flicks even when the driver omitted MOVE.
            // Signed motion is evidence of a flick. Unsigned gain speed can
            // stay high during stationary back-and-forth sensor noise.
            val followsFlick = moved && dt in 0L..32_000_000L &&
                pointerFilter.speed >= 145f && dx * lastDx + dy * lastDy > 0f && beyondFlingSlop()
            if (!followsFlick && maxOf(abs(dx), abs(dy)) <= maxOf(6f, 3f * density)) return
        }
        lastRawX = rawX
        lastRawY = rawY
        if (tremorActive) {
            val tDx = rawX - lastTremorRawX
            val tDy = rawY - lastTremorRawY
            val tDt = (eventTimeNs - lastTremorNs).coerceAtLeast(0L)
            lastTremorRawX = rawX
            lastTremorRawY = rawY
            lastTremorNs = eventTimeNs
            pointerTremorFilter.step(
                rawDxPx = tDx,
                rawDyPx = tDy,
                elapsedNs = tDt,
                density = density,
                strengthPercent = prefs.tremorStrengthPercent,
                terminalLockBoost = host.targetLockBoost,
            )
        }
        val baseTapSlop = if (moved) 0f else host.dpToPx(PAD_MOVE_SLOP_DP).toFloat()
        val tapSlop = if (tremorActive && !moved) {
            baseTapSlop + pointerTremorFilter.extraTapSlopDp(prefs.tremorStrengthPercent) * density
        } else {
            baseTapSlop
        }
        if (!motionStarted) {
            dx = rawX - downRawX
            dy = rawY - downRawY
            val elapsed = eventTimeNs - originTimeNs
            val dropCandidate = drag.dragging && !dragLockTriggeredByPadHold && prefs.padDragLockGestureEnabled
            val guardNs = if (dropCandidate) prefs.dragLockDropGuardMs * 1_000_000L else 0L
            if (guardNs > 0L && maxOf(abs(dx), abs(dy)) <= tapSlop) {
                if (elapsed < minOf(DROP_CONTACT_ROLL_NS, guardNs / 2)) {
                    dropRestX = rawX
                    dropRestY = rawY
                }
                if (release || elapsed < guardNs) return
                dx = rawX - dropRestX
                dy = rawY - dropRestY
            }
            val fineStart = precision && (guardNs == 0L || elapsed >= guardNs)
            val startSlop = when {
                fineStart -> maxOf(1.5f, density)
                precision -> tapSlop
                else -> host.dpToPx(prefs.cursorStartDeadzoneDp).toFloat()
            }
            val travel = if (tremorActive) {
                pointerTremorFilter.netTravelDp * density
            } else {
                maxOf(abs(dx), abs(dy))
            }
            // Keep B at the tap position until the contact commits to a move.
            if (!precision && drag.twoFinger?.state == TwoFingerState.ANCHOR && travel <= tapSlop) return
            if (travel <= startSlop) return
            if (!tremorActive && !fineStart && startSlop > 0f) {
                // Ease out of the selected deadzone once. Fast sweeps replay
                // the entire displacement, preserving the original 6 dp option.
                val speed = travel / density / (elapsed / 1e9f).coerceAtLeast(0.0015f)
                val fraction = 1f - (startSlop / travel) * (1f - smoothRamp(speed, 35f, 150f))
                dx *= fraction
                dy *= fraction
            }
            motionStarted = true
            pointerBallistics.onMove(
                0f, 0f, originTimeNs, density,
                minMultiplier = prefs.pointerAccelMinMul,
                accelerationEnabled = prefs.pointerAccelEnabled,
                precision = precision,
                precisionFloor = prefs.dragPrecisionFloor,
            )
        }
        val zoomCursorSlide = dual?.state == TwoFingerState.ZOOM && longPressFired
        val movedPastTapSlop = if (tremorActive) {
            pointerTremorFilter.netTravelDp * density > tapSlop
        } else {
            maxOf(abs(rawX - downRawX), abs(rawY - downRawY)) > tapSlop
        }
        // Crossing the tap boundary never replays earlier preview samples.
        if (!moved && (precision || zoomCursorSlide || movedPastTapSlop)) {
            moved = true
            scheduler.removeCallbacks(longPressRunnable)
            scheduler.removeCallbacks(dragLockStage2Runnable)
            feedback.onCursorMovedPastSlop()
        }
        lastMotionNs = eventTimeNs
        if (tremorActive) {
            val fDx = pointerTremorFilter.dx
            val fDy = pointerTremorFilter.dy
            lastDx = fDx
            lastDy = fDy
            val rawGain = pointerBallistics.onMove(
                dxPx = fDx,
                dyPx = fDy,
                eventTimeNs = eventTimeNs,
                density = density,
                minMultiplier = prefs.pointerAccelMinMul,
                maxMultiplier = prefs.pointerAccelMaxMul,
                thresholdDpPerSec = prefs.pointerAccelThresholdDpPerSec,
                accelerationEnabled = prefs.pointerAccelEnabled,
                precision = false,
                precisionFloor = prefs.dragPrecisionFloor,
            )
            val gain = if (rawGain > 1f) {
                1f + (rawGain - 1f) * pointerTremorFilter.accelCapMultiplier(prefs.tremorStrengthPercent)
            } else {
                rawGain
            }
            // Keep signed flick velocity current without double low-pass filtering.
            pointerFilter.step(fDx, fDy, dt, density, 0)
            moveCursor(fDx, fDy, eventTimeNs, dt, density, gain, release, tremorActive = true)
            return
        }
        lastDx = dx
        lastDy = dy
        if (customSwipeArmed && dual?.state == TwoFingerState.DEFAULT) {
            // Held pan uses absolute travel. Keep signed speed for UP peel
            // rejection, but skip gain and smoothing of an unused cursor step.
            pointerFilter.step(dx, dy, dt, density, 0)
            dual.move(
                (rawX - downRawX) * prefs.sensitivity, (rawY - downRawY) * prefs.sensitivity,
                0f, 0f, held = true, release = release,
            )
            if (dual.stream?.needsReleasePath != false) {
                swipeVelocityTracker.addMovement(eventTimeNs / 1_000_000L, dual.position.x, dual.position.y)
            }
            return
        }
        // Measure raw travel once. Position smoothing and its pending error
        // must never feed back into precision gain or pointer acceleration.
        val gain = pointerBallistics.onMove(
            dxPx = dx,
            dyPx = dy,
            eventTimeNs = eventTimeNs,
            density = density,
            minMultiplier = prefs.pointerAccelMinMul,
            maxMultiplier = prefs.pointerAccelMaxMul,
            thresholdDpPerSec = prefs.pointerAccelThresholdDpPerSec,
            accelerationEnabled = prefs.pointerAccelEnabled,
            precision = precision,
            precisionFloor = prefs.dragPrecisionFloor,
        )
        val strength = if (precision || !prefs.pointerSmoothingDragOnly) prefs.pointerSmoothingMs else 0
        pointerFilter.step(dx, dy, dt, density, strength)
        moveCursor(pointerFilter.dx, pointerFilter.dy, eventTimeNs, dt, density, gain, release, tremorActive = false)
    }

    private fun moveCursor(
        dx: Float,
        dy: Float,
        eventTimeNs: Long,
        dtNs: Long,
        density: Float,
        gain: Float,
        release: Boolean,
        tremorActive: Boolean,
    ) {
        val effectiveGain = prefs.sensitivity * gain
        val dual = drag.twoFinger
        val rawStepX = dx * effectiveGain
        val rawStepY = dy * effectiveGain
        val dtSec = (dtNs / 1_000_000_000f).coerceIn(0.0015f, 0.10f)
        // Target snap would change the path of an injected contact.
        val adjusted = if (dual == null && liveSwipe == null) {
            val baseVx = if (tremorActive) {
                pointerTremorFilter.voluntaryVxDpPerSec * effectiveGain
            } else {
                pointerBallistics.smoothedVxDpPerSec * effectiveGain
            }
            val baseVy = if (tremorActive) {
                pointerTremorFilter.voluntaryVyDpPerSec * effectiveGain
            } else {
                pointerBallistics.smoothedVyDpPerSec * effectiveGain
            }
            if (hypot(baseVx, baseVy) >= 1f) {
                snapMotion.vxDpPerSec = baseVx
                snapMotion.vyDpPerSec = baseVy
            } else {
                snapMotion.vxDpPerSec = (rawStepX / density) / dtSec
                snapMotion.vyDpPerSec = (rawStepY / density) / dtSec
            }
            snapMotion.dtSec = dtSec
            snapMotion.tremorConfidence = if (tremorActive) pointerTremorFilter.tremorConfidence else 0f
            snapMotion.cursorSpeedDpPerSec = maxOf(pointerFilter.speed, pointerBallistics.smoothedSpeedDpPerSec) * effectiveGain
            snapMotion.ballisticsMultiplier = gain
            snapMotion.sensitivity = prefs.sensitivity
            // Tentative tap previews and the UP-only tail must never start centering.
            snapMotion.allowCenter = moved && !release
            host.adjustCursorStep(rawStepX, rawStepY, drag.dragging || customSwipeArmed, snapMotion)
        } else null
        val stepX = adjusted?.first ?: rawStepX
        val stepY = adjusted?.second ?: rawStepY
        val rawNextX = host.cursorX + stepX
        val rawNextY = host.cursorY + stepY
        val nextX = clampGestureCoord(rawNextX, host.screenW)
        val nextY = clampGestureCoord(rawNextY, host.screenH)
        val live = liveSwipe
        if (live?.eligible == true && moved && customSwipeArmed && !release && dual == null && !drag.dragging) {
            live.move(pixelPoint(nextX, nextY))
        }
        host.onCursorMoved(nextX, nextY)
        if (tremorActive) {
            pointerTremorFilter.recordCursorAnchor(eventTimeNs, nextX, nextY)
        }
        if (moved && dual != null && !dual.adjusting) dual.move(0f, 0f, nextX, nextY, customSwipeArmed, release)
        if (!moved) return // Tentative motion must not trigger edge feedback.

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
            if (live == null && dual?.stream?.needsReleasePath != false) {
                swipeVelocityTracker.addMovement(eventTimeMs, nextX, nextY)
            }
            if (dual == null && live == null && prefs.touchRingEnabled) {
                feedback.onSwipePreview(customSwipeStartX, customSwipeStartY, nextX, nextY)
            }
        }
        if (drag.dragging) drag.appendDragTrailPoint(nextX, nextY)
    }

    fun onPointerUp(
        pointerId: Int,
        eventTimeNs: Long,
        rawX: Float = lastRawX,
        rawY: Float = lastRawY,
        canceled: Boolean = false,
    ) {
        if (padTouchIgnored) return
        if (!padFingerDown || padActivePointerId == INVALID_POINTER_ID) return
        if (pointerId != padActivePointerId) return
        if (canceled) {
            // Android 13+ FLAG_CANCELED on active pointer: handle before pass-through early-return
            // so a failed pass-through cannot leave a stale active pointer for a secondary finger UP.
            cancelTouchState()
            padTouchIgnored = true
            padActivePointerId = INVALID_POINTER_ID
            host.onFlushCancelledTapsIfIdle()
            host.onFlushPendingBoundsRebuild()
            return
        }
        if (host.isPassThroughActive) return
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
        if (drag.dragging || drag.twoFinger != null) drag.cancelDrag()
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
        if (padFingerDown && (drag.twoFinger != null || hasLiveSwipe)) cancelTouchState()
        scheduler.removeCallbacks(longPressRunnable)
        scheduler.removeCallbacks(dragLockStage2Runnable)
        dragLockTriggeredByPadHold = false
    }

    fun onScreenOff() {
        cancelLiveSwipe()
        if (drag.twoFinger != null) drag.cancelDrag()
        discardTentativeMotion()
        scheduler.removeCallbacks(longPressRunnable)
        scheduler.removeCallbacks(dragLockStage2Runnable)
        val wasPadFingerDown = padFingerDown
        padFingerDown = false
        padActivePointerId = INVALID_POINTER_ID
        padTouchIgnored = false
        longPressFired = false
        dragLockTriggeredByPadHold = false
        customSwipeArmed = false
        lastTouchUpNs = 0L
        resetPointerTrackers()
        resetEdgeHaptics()
        if (wasPadFingerDown && drag.dragging) {
            drag.refreshDragTimeout()
        }
    }

    fun onInterrupt() {
        cancelLiveSwipe()
        if (drag.twoFinger != null) drag.cancelDrag()
        discardTentativeMotion()
        feedback.resetPressFeedback()
        scheduler.removeCallbacks(longPressRunnable)
        scheduler.removeCallbacks(dragLockStage2Runnable)
        padFingerDown = false
        padActivePointerId = INVALID_POINTER_ID
        padTouchIgnored = false
        longPressFired = false
        dragLockTriggeredByPadHold = false
        customSwipeArmed = false
        lastTouchUpNs = 0L
        resetPointerTrackers()
        resetEdgeHaptics()
    }

    fun onPanelRemoved() {
        cancelLiveSwipe()
        if (drag.twoFinger != null) drag.cancelDrag()
        discardTentativeMotion()
        feedback.resetPressFeedback()
        val wasPadFingerDown = padFingerDown
        val wasCustomSwipeArmed = customSwipeArmed
        padFingerDown = false
        padActivePointerId = INVALID_POINTER_ID
        padTouchIgnored = false
        longPressFired = false
        dragLockTriggeredByPadHold = false
        customSwipeArmed = false
        lastTouchUpNs = 0L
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
        cancelLiveSwipe()
        discardTentativeMotion()
        val wasDown = padFingerDown
        val wasCustomSwipeArmed = customSwipeArmed
        padFingerDown = false
        padActivePointerId = INVALID_POINTER_ID
        padTouchIgnored = false
        longPressFired = false
        dragLockTriggeredByPadHold = false
        scheduler.removeCallbacks(longPressRunnable)
        scheduler.removeCallbacks(dragLockStage2Runnable)
        resetPointerTrackers()
        feedback.onCursorTouchUp(allowReleaseSnap = false)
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
        drag.twoFinger?.cancelContact()
        if (wasDown && prefs.pressFeedback) {
            feedback.onPadPressRelease()
        }
    }

    private fun finishTouchUp(eventTimeNs: Long, rawX: Float, rawY: Float) {
        // UP may carry the final segment. A stationary release must not refresh velocity.
        if (padFingerDown) applyMotion(rawX, rawY, eventTimeNs, release = true)
        val wasMotionStarted = motionStarted
        // Roll back before release feedback or the synchronous tap dispatcher
        // can observe the tentative cursor position, except when dwell owns single-finger clicks.
        if (drag.twoFinger != null || !host.dwellClickEnabled) {
            discardTentativeMotion()
        } else {
            motionStarted = false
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
        // A high sensitivity setting can turn tiny finger travel into a long
        // cursor vector. Require intent in both finger and screen coordinates.
        val (vx, vy) = if (customSwipeArmed && liveSwipe == null &&
            drag.twoFinger?.stream?.needsReleasePath != false && beyondFlingSlop()
        ) {
            swipeVelocityTracker.computeVelocity(eventTimeMs, stopThresholdMs = 50L)
        } else {
            0f to 0f
        }
        val allowReleaseSnap = wasDown &&
            !longPressFired &&
            !wasCustomSwipeArmed &&
            !drag.dragging &&
            drag.twoFinger == null &&
            liveSwipe == null &&
            (moved || (host.dwellClickEnabled && wasMotionStarted))
        // Settle tremor first. The release animation must start from the corrected position.
        if (allowReleaseSnap && moved && prefs.tremorEnabled &&
            pointerTremorFilter.voluntarySpeedDpPerSec < 85f
        ) {
            pointerTremorFilter.resolveReleaseAnchor(
                nowNs = eventTimeNs,
                currentX = host.cursorX,
                currentY = host.cursorY,
                density = host.density,
                strengthPercent = prefs.tremorStrengthPercent,
            )?.let { (x, y) ->
                host.onCursorMoved(clampGestureCoord(x, host.screenW), clampGestureCoord(y, host.screenH))
            }
        }
        if (wasDown) {
            lastTouchUpNs = eventTimeNs
            lastTouchUpRawX = rawX
            lastTouchUpRawY = rawY
        }
        resetPointerTrackers()
        feedback.onCursorTouchUp(allowReleaseSnap = allowReleaseSnap)
        val live = liveSwipe
        liveSwipe = null
        if (!wasDown) {
            live?.cancel()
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
        if (live?.finish(pixelPoint(customSwipeEndX, customSwipeEndY)) == true) {
            // Even after a failed or cancelled continuation this contact is consumed.
            customSwipeArmed = false
            feedback.onTouchRingRelease()
            host.onFlushTouchableRegion(true)
            host.onFlushCancelledTapsIfIdle()
            host.onFlushPendingBoundsRebuild()
            return
        }
        if (drag.twoFinger != null) {
            customSwipeArmed = false
            val stationaryHold = !moved && eventTimeNs - originTimeNs >= activeLongPressMs * 1_000_000L
            drag.finishTwoFinger(moved, longPressFired || stationaryHold, vx, vy)
            host.onFlushTouchableRegion(true)
            host.onFlushCancelledTapsIfIdle()
            host.onFlushPendingBoundsRebuild()
            return
        }
        val distance = hypot(
            (customSwipeEndX.roundToInt() - customSwipeStartX.roundToInt()).toFloat(),
            (customSwipeEndY.roundToInt() - customSwipeStartY.roundToInt()).toFloat(),
        )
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
        val outcome = resolvePadTouchOutcome(longPressFired, moved, distance, MIN_DRAG_DISTANCE_PX)
        // Clear the busy flag before the synchronous idle notification from the guide.
        customSwipeArmed = false
        if (wasCustomSwipeArmed) feedback.onTouchRingRelease()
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
            PadTouchOutcome.CLICK -> if (!host.dwellClickEnabled) host.onTapClick()
            PadTouchOutcome.MOVE_ONLY -> Unit
        }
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
