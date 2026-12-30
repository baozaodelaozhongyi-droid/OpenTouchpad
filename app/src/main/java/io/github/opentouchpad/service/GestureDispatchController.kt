package io.github.opentouchpad.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.TwoFingerBackend
import io.github.opentouchpad.TwoFingerFrame
import io.github.opentouchpad.CursorArrowView
import io.github.opentouchpad.TwoFingerPlan
import io.github.opentouchpad.LIVE_GESTURE_MIN_API
import io.github.opentouchpad.selectTwoFingerBackend
import io.github.opentouchpad.MIN_DRAG_DISTANCE_PX
import io.github.opentouchpad.MAX_COALESCED_TAPS
import io.github.opentouchpad.TAP_STROKE_DURATION_MS
import io.github.opentouchpad.PinchTiming
import io.github.opentouchpad.TrailPoint
import io.github.opentouchpad.FingerPair
import io.github.opentouchpad.appendTrailPoint
import io.github.opentouchpad.clampGestureCoord
import io.github.opentouchpad.computeCoalescedTapStartTimeMs
import io.github.opentouchpad.computeCoalescedTapTotalDurationMs
import io.github.opentouchpad.isPointInsidePanelBounds
import io.github.opentouchpad.planCursorPinch
import io.github.opentouchpad.planCustomSwipe
import io.github.opentouchpad.planDragLockGesture
import io.github.opentouchpad.resolveClampedSwipeSegment
import io.github.opentouchpad.resolveDragLockTimeoutMs
import kotlin.math.roundToInt

internal interface GestureDispatchHost : LiveStrokeHost {
    val panel: View?
    val isCleanedUp: Boolean
    val screenW: Int
    val screenH: Int
    val cursorX: Float
    val cursorY: Float
    val density: Float
    val windowManager: WindowManager?
    val panelParams: WindowManager.LayoutParams?
    val panelLocationOnScreen: IntArray
    val isBallSnappingBack: Boolean
    val isFullPanelVisible: Boolean
    val isTouchRingEnabled: Boolean
    val realtimeSingleSwipe: Boolean
    val pinchTiming: PinchTiming
    val cursorHoldMs: Int
    val dragLockHoldMs: Int
    val dragEndSettleMs: Int
    val dragLockTimeoutMs: Int
    val cursor: CursorArrowView?
    val darkTheme: Boolean
    val accent: Int

    fun dpToPx(dp: Int): Int
    fun isUserTouchingOverlay(): Boolean
    fun refreshPanelScreenLocation()
    fun clearPanelLayoutDirty()
    fun flushPinholeRegionNow(force: Boolean)
    fun scheduleTouchableRegionUpdate()
    fun flushPendingBoundsRebuild()
    fun requestPanelRebuildForTouchRecovery()
    fun onEnterPassThrough()
    fun onDragStateChanged()
    fun onCursorClickPeck()
    fun onCursorDragArmedChanged(armed: Boolean, triggerPop: Boolean)
    fun onGestureBlocked()
    fun onLiveGestureFailure(reason: LiveGestureFailure, single: Boolean)
    fun hapticLatch()
    fun hapticRelease()
}

internal class HandlerGestureDispatchScheduler(
    private val handler: Handler,
) : GestureDispatchScheduler {
    override fun post(r: Runnable) {
        handler.post(r)
    }

    override fun postDelayed(r: Runnable, delayMs: Long) {
        handler.postDelayed(r, delayMs)
    }

    override fun removeCallbacks(r: Runnable) {
        handler.removeCallbacks(r)
    }
}

/**
 * Pure-JVM coordinator for toggling FLAG_NOT_TOUCHABLE on the overlay panel window:
 * - Rolls back LayoutParams.flags if WindowManager.updateViewLayout fails so future toggles
 *   never skip updates based on stale LayoutParams.
 * - Retries transient update failures up to [maxRetries] times while the view remains attached.
 * - Requests a single panel rebuild if restoring touchability (`touchable == true`) exhausts
 *   retries so the panel cannot stay permanently pass-through.
 */
internal class OverlayTouchableFlagController(
    private val scheduler: GestureDispatchScheduler,
    private val flagNotTouchableMask: Int,
    private val maxRetries: Int = OverlayLayoutBatcher.MAX_RETRY_FRAMES,
    private val hasWindow: () -> Boolean,
    private val isAttached: () -> Boolean,
    private val readFlags: () -> Int,
    private val writeFlags: (Int) -> Unit,
    private val updateWindowLayout: () -> Boolean,
    private val onUpdateSucceeded: () -> Unit,
    private val onRequestPanelRebuild: () -> Unit,
) {
    private var retryTarget: Boolean? = null
    private var retryAttempts: Int = 0
    private var rebuildRequested: Boolean = false

    private val retryRunnable: Runnable = Runnable {
        val target = retryTarget ?: return@Runnable
        retryTarget = null
        apply(target, fromRetry = true)
    }

    val isRetryScheduled: Boolean
        get() = retryTarget != null

    fun cancelRetry() {
        retryTarget = null
        retryAttempts = 0
        scheduler.removeCallbacks(retryRunnable)
    }

    fun onPanelLifecycleReset() {
        cancelRetry()
        rebuildRequested = false
    }

    fun apply(touchable: Boolean, fromRetry: Boolean = false) {
        if (!fromRetry) {
            cancelRetry()
        }
        if (!hasWindow()) return
        val prevFlags = readFlags()
        val nextFlags = if (touchable) {
            prevFlags and flagNotTouchableMask.inv()
        } else {
            prevFlags or flagNotTouchableMask
        }
        if (nextFlags == prevFlags) {
            if (touchable) {
                rebuildRequested = false
            }
            return
        }
        writeFlags(nextFlags)
        val updated = runCatching { updateWindowLayout() }.getOrDefault(false)
        if (updated) {
            retryAttempts = 0
            if (touchable) {
                rebuildRequested = false
            }
            onUpdateSucceeded()
        } else {
            // Roll back flags so subsequent calls never skip updates based on stale LayoutParams.
            writeFlags(prevFlags)
            if (isAttached() && retryAttempts < maxRetries) {
                retryAttempts++
                retryTarget = touchable
                scheduler.removeCallbacks(retryRunnable)
                scheduler.post(retryRunnable)
            } else {
                retryAttempts = 0
                if (touchable && !rebuildRequested) {
                    rebuildRequested = true
                    onRequestPanelRebuild()
                }
            }
        }
    }
}

/**
 * 纯 JVM 可测的拖拽锁定无操作超时追踪器：
 * - [pause]：移除挂起的超时回调（幂等）；
 * - [refresh]：重新按 [resolveTimeoutMs] 计时；若未处于拖拽态或超时 <= 0 则保持静默；
 * - 到期时若用户仍在触摸悬浮层则自动续期，绝不在手指操作中途强行取消拖拽锁定。
 */
internal class DragLockTimeoutTracker(
    private val scheduler: GestureDispatchScheduler,
    private val isDragging: () -> Boolean,
    private val isUserTouchingOverlay: () -> Boolean,
    private val resolveTimeoutMs: () -> Int,
    private val onTimeout: () -> Unit,
) {
    private val timeoutRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!isDragging()) return
            if (isUserTouchingOverlay()) {
                refresh()
                return
            }
            onTimeout()
        }
    }

    fun pause() {
        scheduler.removeCallbacks(timeoutRunnable)
    }

    fun refresh() {
        scheduler.removeCallbacks(timeoutRunnable)
        if (!isDragging()) return
        val ms = resolveDragLockTimeoutMs(resolveTimeoutMs())
        if (ms > 0) {
            scheduler.postDelayed(timeoutRunnable, ms.toLong())
        }
    }
}

/**
 * Android 侧手势注入与拖拽锁定控制器：
 * - 组合纯 JVM 状态机 [GestureQueueEngine] 与拖拽锁定轨迹状态（[dragging] / [dragTrail]）；
 * - 提供点击、长按、自定义滑动、滚动/翻页、拖拽锁定与连击合并重放的统一入口。
 */
internal class GestureDispatchController(
    private val handler: Handler,
    private val touchRingOverlay: TouchRingOverlayController,
    private val pinholeRegion: PinholeRegionController,
    private val host: GestureDispatchHost,
) : TouchpadDrag {
    // 拖拽锁定：第一次按记下起点，之后正常移动光标，第二次按一次性注入「按住→拖到终点→松开」。
    // 不在两次按键之间保持注入的手指按下：真实手指一碰屏幕，系统就会取消正在注入的手势，
    // 结果只剩一次点击（旧版本的问题）。
    var activeMode: PadAction? = null
        private set
    override val dragging get() = activeMode == PadAction.DRAG_LOCK
    override var twoFinger: TwoFingerSession? = null
        private set

    private val dragTrail = mutableListOf<TrailPoint>()
    private val coalescedTapCoordsScratch = FloatArray(MAX_COALESCED_TAPS * 2)

    private val dragLockTimeout = DragLockTimeoutTracker(
        scheduler = HandlerGestureDispatchScheduler(handler),
        isDragging = { dragging },
        isUserTouchingOverlay = { host.isUserTouchingOverlay() },
        resolveTimeoutMs = { host.dragLockTimeoutMs },
        onTimeout = {
            cancelDrag()
            if (host.isFullPanelVisible) {
                host.hapticRelease()
            }
        },
    )

    private val touchableFlagController = OverlayTouchableFlagController(
        scheduler = HandlerGestureDispatchScheduler(handler),
        flagNotTouchableMask = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
        hasWindow = { host.panel != null && host.panelParams != null && host.windowManager != null },
        isAttached = { host.panel?.isAttachedToWindow == true },
        readFlags = { host.panelParams?.flags ?: 0 },
        writeFlags = { flags -> host.panelParams?.flags = flags },
        updateWindowLayout = {
            val v = host.panel ?: return@OverlayTouchableFlagController false
            val lp = host.panelParams ?: return@OverlayTouchableFlagController false
            val wm = host.windowManager ?: return@OverlayTouchableFlagController false
            wm.updateViewLayout(v, lp)
            true
        },
        onUpdateSucceeded = { host.clearPanelLayoutDirty() },
        onRequestPanelRebuild = { host.requestPanelRebuildForTouchRecovery() },
    )

    private val queueHost = object : GestureQueueHost {
        override val isCleanedUp: Boolean
            get() = host.isCleanedUp

        override val isBallSnappingBack: Boolean get() = host.isBallSnappingBack
        override val isApi33FullPanelVisible: Boolean
            get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && host.isFullPanelVisible

        override val hasPanelWindow: Boolean
            get() = host.panel != null && host.panelParams != null

        override val isPanelFlagNotTouchable: Boolean
            get() = ((host.panelParams?.flags ?: 0) and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0

        override val pinholeLastCommitUptimeMs: Long
            get() = pinholeRegion.lastCommitUptimeMs

        override fun isUserTouchingOverlay(): Boolean = host.isUserTouchingOverlay()

        override fun isAnyPointInsidePanel(points: FloatArray): Boolean =
            this@GestureDispatchController.isAnyPointInsidePanel(points)

        override fun flushPinholeRegionNow(force: Boolean) = host.flushPinholeRegionNow(force)

        override fun scheduleTouchableRegionUpdate() = host.scheduleTouchableRegionUpdate()

        override fun areStartPointsCoveredByPinhole(startPoints: FloatArray): Boolean =
            pinholeRegion.areStartPointsCovered(
                panel = host.panel,
                panelParams = host.panelParams,
                panelLocationOnScreen = host.panelLocationOnScreen,
                startPoints = startPoints,
            )

        override fun onEnterPassThrough() = host.onEnterPassThrough()

        override fun setOverlayTouchable(touchable: Boolean) {
            touchableFlagController.apply(touchable)
        }

        override fun flushPendingBoundsRebuild() = host.flushPendingBoundsRebuild()

        override fun onGestureCancelledWhileNotTouching() = host.onGestureBlocked()
    }

    private val singleSink = AndroidLiveStrokeSink<TrailPoint>(host, 1) { point, _ -> point }
    private var activeTwoFingerSink: AndroidLiveStrokeSink<FingerPair>? = null
    internal var livePreemptedByQueueCountForTest: Int = 0
        private set
    internal var liveLiftSentBeforePreemptCountForTest: Int = 0
        private set
    internal var lastPreemptGapNsForTest: Long = 0L
        private set

    private val executor = object : GestureExecutor<GestureDescription> {
        override fun dispatch(
            gesture: GestureDescription,
            onCompleted: () -> Unit,
            onCancelled: () -> Unit,
        ): Boolean {
            // An unrelated queued action takes ownership of the injector.
            val wasSingleBusy = singleStream?.busy == true
            val wasTwoBusy = twoFinger?.stream?.busy == true
            val preLiftSingle = singleSink.stopLiftDispatchCountForTest
            val preLiftTwo = activeTwoFingerSink?.stopLiftDispatchCountForTest ?: 0
            singleStream?.cancel()
            twoFinger?.stream?.cancel()
            val preemptStartNs = if (wasSingleBusy || wasTwoBusy) {
                livePreemptedByQueueCountForTest++
                if (singleSink.stopLiftDispatchCountForTest > preLiftSingle ||
                    (activeTwoFingerSink?.stopLiftDispatchCountForTest ?: 0) > preLiftTwo
                ) {
                    liveLiftSentBeforePreemptCountForTest++
                }
                SystemClock.elapsedRealtimeNanos()
            } else {
                0L
            }
            val accepted = host.dispatchAccessibilityGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        onCompleted()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        onCancelled()
                    }
                },
                handler,
            )
            if (preemptStartNs > 0L) {
                lastPreemptGapNsForTest = (SystemClock.elapsedRealtimeNanos() - preemptStartNs).coerceAtLeast(0L)
            }
            return accepted
        }
    }

    private val engine = GestureQueueEngine(
        host = queueHost,
        executor = executor,
        scheduler = HandlerGestureDispatchScheduler(handler),
        clock = GestureClock { SystemClock.uptimeMillis() },
    )

    val previewOverlay = TwoFingerOverlay(host)

    // Keep a short continuation deadline on the same looper as touch input,
    // without waiting behind the next overlay traversal's sync barrier.
    private val liveScheduler = if (Build.VERSION.SDK_INT >= LIVE_GESTURE_MIN_API) {
        HandlerGestureDispatchScheduler(Handler.createAsync(handler.looper))
    } else null

    private val singleStream: LiveStrokeStream<TrailPoint>? = liveScheduler?.let { scheduler ->
        LiveStrokeStream(
            scheduler,
            singleSink,
            canStart = { start ->
                !host.isCleanedUp && host.isFullPanelVisible && activeMode == null &&
                    !engine.isBusy && !engine.isPassThroughActive && !isPointInsidePanel(start.x, start.y)
            },
            onIdle = { host.flushPendingBoundsRebuild() },
            onFailure = { host.onLiveGestureFailure(it, single = true) },
        )
    }

    override val singleSwipe: LiveStrokeStream<TrailPoint>?
        get() = singleStream?.takeIf { host.realtimeSingleSwipe }

    val singleSwipeBusy get() = singleStream?.busy == true

    fun refreshTwoFingerAppearance() {
        twoFinger?.let { previewOverlay.refreshAppearance(it.anchor) }
    }

    private val releaseBackend = object : TwoFingerBackend {
        override fun preview(frame: TwoFingerFrame) = previewOverlay.show(frame)
        override fun clear() = previewOverlay.clear()
        override fun release(plan: TwoFingerPlan) {
            if (plan.durationMs == TAP_STROKE_DURATION_MS) host.onCursorClickPeck()
            engine.dispatchTwoFinger(plan)
            host.hapticRelease()
        }
    }

    fun toggleTwoFinger(action: PadAction, realtime: Boolean) {
        val state = requireNotNull(action.twoFingerState)
        val previous = activeMode
        if (previous != null) cancelDrag()
        if (previous == action || host.screenW < 2 || host.screenH < 2) return
        if (!host.cursorX.isFinite() || !host.cursorY.isFinite() || !host.density.isFinite() || host.density <= 0f) return
        activeMode = action
        val live = if (liveScheduler != null && realtime) {
            val twoSink = AndroidLiveStrokeSink<FingerPair>(host, 2) { pair, i -> if (i == 0) pair.a else pair.b }
            activeTwoFingerSink = twoSink
            LiveTwoFingerBackend(
                releaseBackend, liveScheduler,
                twoSink,
                canStart = { start ->
                    !host.isCleanedUp && !singleSwipeBusy && !engine.isBusy && !engine.isPassThroughActive &&
                        !isPointInsidePanel(start.a.x, start.a.y) && !isPointInsidePanel(start.b.x, start.b.y)
                },
                onIdle = { host.flushPendingBoundsRebuild() },
                onFailure = { reason ->
                    previewOverlay.removeGuide()
                    host.onLiveGestureFailure(reason, single = false)
                },
            )
        } else null
        twoFinger = TwoFingerSession(
            host.screenW, host.screenH, host.density,
            selectTwoFingerBackend(Build.VERSION.SDK_INT, realtime, releaseBackend, live),
            state, host.cursorX, host.cursorY,
            frames = ChoreographerFrameScheduler(),
        )
        // Fit the cursor and attach the static anchor at the new hand size.
        host.onDragStateChanged()
        if (twoFinger?.anchor != null) host.flushPinholeRegionNow(force = true)
    }

    fun exitTwoFinger() {
        if (twoFinger != null) cancelDrag()
    }

    override fun finishTwoFinger(moved: Boolean, held: Boolean, vx: Float, vy: Float) {
        twoFinger?.finish(
            moved, held, vx, vy, host.cursorHoldMs, host.dragEndSettleMs, host.pinchTiming.duration,
        )
    }

    val isDispatching: Boolean
        get() = engine.isDispatching

    val hasPendingPassThrough: Boolean
        get() = engine.hasPendingPassThrough

    val isBusy: Boolean
        get() = engine.isBusy || singleSwipeBusy || twoFinger?.stream?.busy == true

    val isPassThroughActive: Boolean
        get() = engine.isPassThroughActive

    val passThroughSynced: Boolean
        get() = engine.passThroughSynced

    fun resetState(clearQueue: Boolean) {
        touchableFlagController.cancelRetry()
        singleStream?.cancel()
        if (clearQueue) exitTwoFinger()
        if (clearQueue && !dragging) {
            dragLockTimeout.pause()
        }
        engine.resetState(clearQueue)
    }

    fun setOverlayTouchable(touchable: Boolean) = engine.setOverlayTouchable(touchable)

    fun onPanelDetachedForTransition() {
        singleStream?.cancel()
        if (twoFinger != null) resetState(clearQueue = true)
        touchableFlagController.onPanelLifecycleReset()
        engine.onPanelDetachedForTransition()
    }

    fun onPanelRemoved() {
        singleStream?.cancel()
        if (twoFinger != null) resetState(clearQueue = true)
        touchableFlagController.onPanelLifecycleReset()
        engine.onPanelRemoved()
    }

    fun onPanelReattached() {
        touchableFlagController.onPanelLifecycleReset()
        engine.onPanelReattached()
    }

    val hasPinholePoints: Boolean
        get() = twoFinger?.anchor != null || (dragging && dragTrail.isNotEmpty()) ||
            engine.activeGestureStartPoints != null || engine.queueSize > 0

    fun collectPinholePointsInto(pinhole: PinholeRegionController, startIndex: Int): Int {
        var count = startIndex
        twoFinger?.anchor?.let { count = pinhole.appendPoint(count, it.x, it.y) }
        if (dragging && dragTrail.isNotEmpty()) {
            count = pinhole.appendPoint(count, dragTrail[0].x, dragTrail[0].y)
        }
        return engine.appendQueuedStartPointsInto(pinhole, count)
    }

    fun isPointInsidePanel(x: Float, y: Float): Boolean {
        val lp = host.panelParams ?: return false
        val p = host.panel ?: return false
        val w = if (p.width > 0) p.width else lp.width
        val h = if (p.height > 0) p.height else lp.height
        host.refreshPanelScreenLocation()
        val loc = host.panelLocationOnScreen
        return isPointInsidePanelBounds(
            px = x,
            py = y,
            screenX = loc[0],
            screenY = loc[1],
            paramX = lp.x,
            paramY = lp.y,
            width = w,
            height = h,
            marginPx = 2f,
        )
    }

    fun isAnyPointInsidePanel(points: FloatArray): Boolean {
        if (host.panel == null || host.panelParams == null || points.size < 2) return false
        var i = 0
        while (i + 1 < points.size) {
            if (isPointInsidePanel(points[i], points[i + 1])) return true
            i += 2
        }
        return false
    }

    fun dispatch(
        gesture: GestureDescription,
        checkPoints: FloatArray,
        startPoints: FloatArray,
        expectedMs: Long = 500L,
        keepPassThroughAfterComplete: Boolean = false,
        isShortTap: Boolean = false,
        isCoalescedReplay: Boolean = false,
        tapX: Float = 0f,
        tapY: Float = 0f,
        onCancel: (() -> Unit)? = null,
        onComplete: (() -> Unit)? = null,
    ) {
        engine.dispatch(
            gesture = gesture,
            checkPoints = checkPoints,
            startPoints = startPoints,
            expectedMs = expectedMs,
            keepPassThroughAfterComplete = keepPassThroughAfterComplete,
            isShortTap = isShortTap,
            isCoalescedReplay = isCoalescedReplay,
            tapX = tapX,
            tapY = tapY,
            onCancel = onCancel,
            onComplete = onComplete,
        )
    }

    private fun dispatchCoalescedTaps(count: Int) {
        if (count <= 0) return
        val builder = GestureDescription.Builder()
        for (idx in 0 until count) {
            val tx = coalescedTapCoordsScratch[idx * 2]
            val ty = coalescedTapCoordsScratch[idx * 2 + 1]
            val path = Path().apply { moveTo(tx, ty) }
            builder.addStroke(
                GestureDescription.StrokeDescription(
                    path,
                    computeCoalescedTapStartTimeMs(idx),
                    TAP_STROKE_DURATION_MS,
                ),
            )
        }
        val coords = coalescedTapCoordsScratch.copyOf(count * 2)
        dispatch(
            builder.build(),
            checkPoints = coords,
            startPoints = coords,
            expectedMs = computeCoalescedTapTotalDurationMs(count),
            isShortTap = false,
            isCoalescedReplay = true,
        )
    }

    fun flushCancelledTapsIfIdle() {
        val count = engine.drainCancelledTapsInto(
            outCoords = coalescedTapCoordsScratch,
            includeNewTap = false,
        )
        if (count >= 1) {
            dispatchCoalescedTaps(count)
        }
    }

    internal fun dispatchCoalescedTapsForTest(coords: FloatArray) {
        val count = minOf(coords.size / 2, coalescedTapCoordsScratch.size / 2)
        if (count <= 0) return
        for (i in 0 until count * 2) {
            coalescedTapCoordsScratch[i] = coords[i]
        }
        dispatchCoalescedTaps(count)
    }

    fun tapAt(x: Float, y: Float, ms: Long = TAP_STROKE_DURATION_MS, showFeedbackRing: Boolean = true) {
        val sx = clampGestureCoord(x, host.screenW)
        val sy = clampGestureCoord(y, host.screenH)
        if (ms == TAP_STROKE_DURATION_MS) {
            host.onCursorClickPeck()
        }
        if (showFeedbackRing) touchRingOverlay.show(sx, sy, ms)
        if (ms == TAP_STROKE_DURATION_MS) {
            val count = engine.drainCancelledTapsInto(
                outCoords = coalescedTapCoordsScratch,
                includeNewTap = true,
                newX = sx,
                newY = sy,
            )
            if (count >= 2) {
                dispatchCoalescedTaps(count)
                return
            }
        }
        val path = Path().apply { moveTo(sx, sy) }
        val point = floatArrayOf(sx, sy)
        dispatch(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, ms))
                .build(),
            checkPoints = point,
            startPoints = point,
            expectedMs = ms,
            isShortTap = ms == TAP_STROKE_DURATION_MS,
            isCoalescedReplay = false,
            tapX = sx,
            tapY = sy,
        )
    }

    /** 光标处长按：按住时长可在设置里调（300–3000 ms）。 */
    fun longPressAt(x: Float, y: Float, showFeedbackRing: Boolean = true) =
        tapAt(x, y, host.cursorHoldMs.toLong(), showFeedbackRing)

    fun customSwipeAt(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        velocityX: Float = 0f,
        velocityY: Float = 0f,
    ) {
        val plan = planCustomSwipe(
            startX = clampGestureCoord(startX, host.screenW).roundToInt().toFloat(),
            startY = clampGestureCoord(startY, host.screenH).roundToInt().toFloat(),
            endX = clampGestureCoord(endX, host.screenW).roundToInt().toFloat(),
            endY = clampGestureCoord(endY, host.screenH).roundToInt().toFloat(),
            velocityX = velocityX,
            velocityY = velocityY,
            minDistancePx = MIN_DRAG_DISTANCE_PX,
            density = host.density,
            screenWidth = host.screenW,
            screenHeight = host.screenH,
            settleMs = host.dragEndSettleMs,
        ) ?: return

        val checkPoints = floatArrayOf(
            plan.startX, plan.startY,
            (plan.startX + plan.endX) * 0.5f, (plan.startY + plan.endY) * 0.5f,
            plan.endX, plan.endY,
            plan.targetX, plan.targetY,
        )

        val path = Path().apply {
            moveTo(plan.startX, plan.startY)
            lineTo(plan.endX, plan.endY)
            if (plan.isInertial) lineTo(plan.targetX, plan.targetY)
        }
        engine.dispatchDragPath(
            path, checkPoints, floatArrayOf(plan.startX, plan.startY),
            endX = plan.endX, endY = plan.endY,
            holdMs = 0L, moveMs = plan.durationMs, settleMs = plan.settleDurationMs,
        )
        host.hapticRelease()
    }

    fun pinchAtCursor(zoomIn: Boolean, canContinue: (() -> Boolean)? = null) {
        val plan = planCursorPinch(
            host.cursorX, host.cursorY, host.screenW, host.screenH, host.density, zoomIn,
        ) ?: return
        engine.pinch(plan, host.pinchTiming, canContinue)
    }

    fun swipeBy(dx: Float, dy: Float, ms: Long) {
        val seg = resolveClampedSwipeSegment(
            cursorX = host.cursorX,
            cursorY = host.cursorY,
            dx = dx,
            dy = dy,
            screenW = host.screenW,
            screenH = host.screenH,
            minDistancePx = maxOf(MIN_DRAG_DISTANCE_PX, host.dpToPx(24).toFloat()),
        ) ?: return
        val x0 = seg.startX
        val y0 = seg.startY
        val x1 = seg.endX
        val y1 = seg.endY
        val path = Path().apply {
            moveTo(x0, y0)
            lineTo(x1, y1)
        }
        dispatch(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, ms))
                .build(),
            checkPoints = floatArrayOf(x0, y0, (x0 + x1) * 0.5f, (y0 + y1) * 0.5f, x1, y1),
            startPoints = floatArrayOf(x0, y0),
            expectedMs = ms,
        )
    }

    override fun appendDragTrailPoint(x: Float, y: Float) {
        if (!dragging) return
        if (host.isTouchRingEnabled) {
            val start = dragTrail.first()
            touchRingOverlay.previewDrag(start.x, start.y, x, y)
        }
        appendTrailPoint(dragTrail, x, y, host.dpToPx(4).toFloat())
    }

    override fun pauseDragTimeout() = dragLockTimeout.pause()

    override fun refreshDragTimeout() = dragLockTimeout.refresh()

    override fun startDrag(armTimeout: Boolean) {
        exitTwoFinger()
        activeMode = PadAction.DRAG_LOCK
        dragTrail.clear()
        dragTrail += TrailPoint(host.cursorX, host.cursorY)
        host.flushPinholeRegionNow(force = true)
        if (host.isTouchRingEnabled) {
            touchRingOverlay.previewDrag(host.cursorX, host.cursorY, host.cursorX, host.cursorY)
        }
        host.onCursorDragArmedChanged(armed = true, triggerPop = true)
        host.hapticLatch()
        host.onDragStateChanged()
        if (armTimeout) {
            dragLockTimeout.refresh()
        } else {
            dragLockTimeout.pause()
        }
    }

    /** 结束拖拽状态（不注入任何手势），圆环在当前位置收缩。 */
    override fun cancelDrag() {
        dragLockTimeout.pause()
        twoFinger?.close()
        twoFinger = null
        activeTwoFingerSink = null
        activeMode = null
        dragTrail.clear()
        host.onCursorDragArmedChanged(armed = false, triggerPop = false)
        host.scheduleTouchableRegionUpdate()
        touchRingOverlay.release()
        host.onDragStateChanged()
    }

    override fun endDrag() {
        // The final sample is authoritative even when less than half a pixel
        // from the last waypoint (it may have crossed a rounding boundary).
        appendTrailPoint(dragTrail, host.cursorX, host.cursorY, 0f)
        val plan = planDragLockGesture(
            dragTrail, host.dragLockHoldMs, MIN_DRAG_DISTANCE_PX, host.screenW, host.screenH,
            aimRadiusPx = host.dpToPx(5).toFloat(),
            settleMs = host.dragEndSettleMs,
        )
        cancelDrag()
        host.hapticRelease()
        if (plan == null) {
            if (host.isTouchRingEnabled) touchRingOverlay.show(host.cursorX, host.cursorY, 0L)
            return
        }

        val start = plan.movePoints.first()
        val end = plan.movePoints.last()
        val path = Path().apply {
            moveTo(start.x, start.y)
            for (i in 1 until plan.movePoints.size) {
                val pt = plan.movePoints[i]
                lineTo(pt.x, pt.y)
            }
        }
        if (host.isTouchRingEnabled && plan.holdDurationMs > 0L) {
            touchRingOverlay.show(start.x, start.y, plan.holdDurationMs)
        }
        engine.dispatchDragPath(
            path, plan.checkPoints, plan.startPoints,
            endX = end.x, endY = end.y,
            holdMs = plan.holdDurationMs, moveMs = plan.moveDurationMs, settleMs = plan.settleDurationMs,
            onCancel = { touchRingOverlay.release() },
            onComplete = {
                if (host.isTouchRingEnabled) touchRingOverlay.show(end.x, end.y, 0L)
            },
        )
    }
}
