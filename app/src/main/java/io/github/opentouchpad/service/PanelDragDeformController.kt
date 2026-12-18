package io.github.opentouchpad.service

import android.animation.ValueAnimator
import android.graphics.drawable.RippleDrawable
import android.os.SystemClock
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import io.github.opentouchpad.BubbleDrawable
import io.github.opentouchpad.panelExtraHeightLimitDp
import io.github.opentouchpad.DeformablePanelLayout
import io.github.opentouchpad.MutablePanelSpringState
import io.github.opentouchpad.PANEL_GLIDE_HIT_BOTTOM
import io.github.opentouchpad.PANEL_GLIDE_HIT_LEFT
import io.github.opentouchpad.PANEL_GLIDE_HIT_RIGHT
import io.github.opentouchpad.PANEL_GLIDE_HIT_TOP
import io.github.opentouchpad.PANEL_GLIDE_MAX_SPEED_DP_PER_SEC
import io.github.opentouchpad.PANEL_GLIDE_STOP_SPEED_DP_PER_SEC
import io.github.opentouchpad.PANEL_MIN_WIDTH_DP
import io.github.opentouchpad.PanelDragVelocityTracker
import io.github.opentouchpad.TouchpadSurfaceView
import io.github.opentouchpad.clampCoordToScreen
import io.github.opentouchpad.computePanelDragMatrix
import io.github.opentouchpad.computePanelDragTargetInto
import io.github.opentouchpad.computePanelHandleAnchor
import io.github.opentouchpad.computePanelReleaseGlideVelocityInto
import io.github.opentouchpad.computeVrrEmaAlpha
import io.github.opentouchpad.controlWidthRange
import io.github.opentouchpad.pixelsToDp
import io.github.opentouchpad.resizePanelWidth
import io.github.opentouchpad.resolvePanelMaxChildLagPx
import io.github.opentouchpad.shouldUpdateAmbientGlassShaders
import io.github.opentouchpad.stepPanelDragSpringInPlace
import io.github.opentouchpad.stepPanelGlideInPlace
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

internal interface PanelDragDeformHost {
    val screenW: Int
    val screenH: Int
    val density: Float
    val panel: View?
    val panelParams: WindowManager.LayoutParams?
    val padArea: View?
    val isPrefsReady: Boolean
    val isPanelPositionLocked: Boolean
    val ambientGlassIntervalMs: Long
    val isPadFingerDown: Boolean
    val panelWidthDp: Int
    val padWidthPercent: Int
    val extraHeightDp: Int

    fun isMiniBall(view: View?): Boolean
    fun isLandscape(): Boolean
    fun dpToPx(dp: Int): Int
    fun spacingPx(): Int
    fun panelHeightFor(widthPx: Int, extraDp: Int): Int
    fun syncScreenBoundsIfChanged(rebuildNow: Boolean)
    fun layoutControlChildrenForResize(root: FrameLayout, width: Int, height: Int)
    fun setPadPosition(land: Boolean, x: Int, y: Int, panelW: Int, panelH: Int)
    fun setPanelSize(widthDp: Int, widthPercent: Int, extraHeightDp: Int)
    fun maybeUpsampleTouchpadBg()
    fun keepPanelInBounds()
    fun notifyPanelResized(widthDp: Int, extraHeightDp: Int)
    fun scheduleResize(widthPx: Int, extraHeightDp: Int)
    fun markPanelLayoutDirty()
    fun hasPendingPanelLayout(): Boolean
    fun markTouchableRegionDirty()
    fun scheduleLayoutFlush()
    fun flushPendingLayoutsNow()
    fun scheduleTouchableRegionUpdate()
    fun flushCancelledTapsIfIdle()
    fun flushPendingBoundsRebuild()
    fun showPositionLockedToast()
}

/**
 * 触控板面板移动拖动、惯性滑行、Choreographer 弹性形变与拖拽缩放控制器：
 * 1. 热路径完全复用固定基本类型数组，零短命堆分配；
 * 2. 管理亚像素补偿、撞边冲量、句柄流光倾斜与静息自动暂停 Choreographer 回调；
 * 3. 与宿主解耦，不直接依赖具体服务类。
 */
internal class PanelDragDeformController(
    private val host: PanelDragDeformHost,
) {
    companion object {
        /** 面板位置锁定态下拒绝拖动时的提示最小间隔，避免连续触摸刷屏 Toast。 */
        private const val POSITION_LOCKED_TOAST_INTERVAL_MS = 2000L
        private const val INVALID_POINTER_ID = MotionEvent.INVALID_POINTER_ID
    }

    // 热路径复用的基本类型临时缓冲，消除 120–360Hz ACTION_MOVE / Choreographer 短命堆分配
    private val panelDragTargetOut = FloatArray(2)
    private val panelVelOut = FloatArray(2)
    private val panelGlideState = FloatArray(4)
    private val panelDeformMatrixValues = FloatArray(9)

    // 面板拖动状态
    private var movingPanel = false
    private var moveActivePointerId = INVALID_POINTER_ID
    private var activeMoveHandleView: View? = null
    private var movingFromX = 0f
    private var movingFromY = 0f
    private var movingPanelX = 0
    private var movingPanelY = 0
    private var movingHandleView: View? = null
    private var moveAnchorX = 0f
    private var moveAnchorY = 0f
    private var moveHandleCx = 0f
    private var moveHandleCy = 0f
    private var moveLastClampedX = 0f
    private var moveLastClampedY = 0f
    private var moveSubPixelX = 0f
    private var moveSubPixelY = 0f
    private var moveLastEventNs = 0L
    private var moveLastEventUptimeMs = 0L
    private var moveSmoothedVx = 0f
    private var moveSmoothedVy = 0f
    private val panelVelocityTracker = PanelDragVelocityTracker()
    private var panelGlideActive = false
    private val panelSpringState = MutablePanelSpringState()
    private var panelDeformRunning = false
    private var panelDeformLastFrameNs = 0L
    private var lastMoveHandleTiltMs = -1000L
    private var lastPositionLockedToastMs = 0L

    // 面板缩放状态
    private var resizingPanel = false
    private var resizeActivePointerId = INVALID_POINTER_ID
    private var resizingHandleView: View? = null
    private var resizingFromX = 0f
    private var resizingFromY = 0f
    private var resizingPanelWidth = 0
    private var resizingPanelHeight = 0
    private var resizingCurrentWidthDp = 0
    private var resizingCurrentWidthPercent = 0
    private var resizingCurrentExtraHeightDp = 0
    private var resizingLastAppliedWidth = -1
    private var resizingLastAppliedHeight = -1

    // 只读状态查询
    val isMovingPanel: Boolean get() = movingPanel
    val isPanelGlideActive: Boolean get() = panelGlideActive
    val isResizingPanel: Boolean get() = resizingPanel
    val isMovingOrGliding: Boolean get() = movingPanel || panelGlideActive

    private fun setBubbleViewTilt(view: View, normX: Float, normY: Float) {
        when (val bg = view.background) {
            is BubbleDrawable -> bg.setInteractiveTilt(normX, normY)
            is RippleDrawable -> {
                for (i in 0 until bg.numberOfLayers) {
                    (bg.getDrawable(i) as? BubbleDrawable)?.setInteractiveTilt(normX, normY)
                }
            }
        }
    }

    private val panelDeformFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!panelDeformRunning) return
            val root = host.panel as? DeformablePanelLayout
            if (root == null || host.isMiniBall(root)) {
                stopPanelDeformation(resetVisuals = false)
                return
            }
            if (!ValueAnimator.areAnimatorsEnabled()) {
                cancelPanelGlide(persistPosition = true)
                stopPanelDeformation(resetVisuals = true)
                return
            }

            val prevFrameNs = panelDeformLastFrameNs
            panelDeformLastFrameNs = frameTimeNanos
            val frameDt = if (prevFrameNs > 0L) {
                ((frameTimeNanos - prevFrameNs) / 1_000_000_000f).coerceIn(0.004f, 0.040f)
            } else {
                1f / 60f
            }

            val density = host.density
            val nowMs = SystemClock.uptimeMillis()
            var targetX = 0f
            var targetY = 0f
            var targetSwing = 0f
            var hasRecentMotion = false

            if (movingPanel) {
                val elapsedSinceMoveMs = (nowMs - moveLastEventUptimeMs).coerceAtLeast(0L)
                val pauseGraceMs = maxOf(20L, (frameDt * 1000f * 1.35f).toLong())
                if (elapsedSinceMoveMs < pauseGraceMs) {
                    // 使用 MotionEvent 同源时间戳叠加已流逝毫秒数，避免跨时钟域相减在 API 26–36 产生偏差
                    val estimatedEventNowNs = moveLastEventNs + elapsedSinceMoveMs * 1_000_000L
                    panelVelocityTracker.computeVelocityInto(panelVelOut, estimatedEventNowNs)
                    val rawVx = panelVelOut[0]
                    val rawVy = panelVelOut[1]
                    val alpha = computeVrrEmaAlpha(frameDt, 0.018f)
                    moveSmoothedVx += (rawVx - moveSmoothedVx) * alpha
                    moveSmoothedVy += (rawVy - moveSmoothedVy) * alpha
                    hasRecentMotion = abs(rawVx) > 0.5f || abs(rawVy) > 0.5f
                } else {
                    val decay = kotlin.math.exp(-frameDt / 0.024f)
                    moveSmoothedVx *= decay
                    moveSmoothedVy *= decay
                }
                if (abs(moveSmoothedVx) < 1f && abs(moveSmoothedVy) < 1f) {
                    moveSmoothedVx = 0f
                    moveSmoothedVy = 0f
                }
                computePanelDragTargetInto(panelDragTargetOut, moveSmoothedVx, moveSmoothedVy, density)
                targetX = panelDragTargetOut[0]
                targetY = panelDragTargetOut[1]
                targetSwing = computePanelDragTorque(
                    anchorX = moveAnchorX,
                    anchorY = moveAnchorY,
                    targetX = targetX,
                    targetY = targetY,
                    springX = panelSpringState.x,
                    springY = panelSpringState.y,
                )
            } else if (panelGlideActive) {
                val lp = host.panelParams
                val panelW = root.width.takeIf { it > 0 } ?: (lp?.width ?: 0)
                val panelH = root.height.takeIf { it > 0 } ?: (lp?.height ?: 0)
                val maxX = (host.screenW - panelW.coerceAtLeast(0)).coerceAtLeast(0).toFloat()
                val maxY = (host.screenH - panelH.coerceAtLeast(0)).coerceAtLeast(0).toFloat()

                val prevVx = panelGlideState[2]
                val prevVy = panelGlideState[3]
                val hits = stepPanelGlideInPlace(
                    posAndVel = panelGlideState,
                    dtSec = frameDt,
                    maxX = maxX,
                    maxY = maxY,
                    density = density,
                )
                if (hits != 0) {
                    val maxGlideSpeed = (PANEL_GLIDE_MAX_SPEED_DP_PER_SEC * density.coerceAtLeast(1f)).coerceAtLeast(1f)
                    val (hitAxisX, hitAxisY) = computeWallBumpAxes(hits)
                    val impactSpeed = hypot(
                        if (hitAxisX != 0f) prevVx else 0f,
                        if (hitAxisY != 0f) prevVy else 0f,
                    )
                    panelSpringState.applyWallBumpImpulse(
                        hitAxisX = hitAxisX,
                        hitAxisY = hitAxisY,
                        speedRatio = (impactSpeed / maxGlideSpeed).coerceIn(0f, 1f),
                    )
                }

                val gx = panelGlideState[0]
                val gy = panelGlideState[1]
                val nextX = clampCoordToScreen(gx.roundToInt(), panelW, host.screenW)
                val nextY = clampCoordToScreen(gy.roundToInt(), panelH, host.screenH)
                if (lp != null && (lp.x != nextX || lp.y != nextY)) {
                    lp.x = nextX
                    lp.y = nextY
                    host.markPanelLayoutDirty()
                    host.scheduleLayoutFlush()
                }

                val gvx = panelGlideState[2]
                val gvy = panelGlideState[3]
                val glideSpeed = hypot(gvx, gvy)
                val stopSpeed = PANEL_GLIDE_STOP_SPEED_DP_PER_SEC * density.coerceAtLeast(1f)
                if (glideSpeed < stopSpeed) {
                    panelGlideActive = false
                    panelGlideState[2] = 0f
                    panelGlideState[3] = 0f
                    if (lp != null) {
                        host.setPadPosition(host.isLandscape(), lp.x, lp.y, panelW, panelH)
                    }
                    host.flushPendingBoundsRebuild()
                } else {
                    moveSubPixelX = gx - nextX
                    moveSubPixelY = gy - nextY
                }
                // 松手滑行期间不再拉住形变目标，让果冻拉伸与钟摆摆角在抬手首帧即刻自由回弹，与短距滑行同步轻盈收尾
            } else {
                moveSmoothedVx = 0f
                moveSmoothedVy = 0f
                if (moveSubPixelX != 0f || moveSubPixelY != 0f) {
                    val subDecay = kotlin.math.exp(-frameDt / 0.030f)
                    moveSubPixelX *= subDecay
                    moveSubPixelY *= subDecay
                    if (abs(moveSubPixelX) < 0.02f) moveSubPixelX = 0f
                    if (abs(moveSubPixelY) < 0.02f) moveSubPixelY = 0f
                }
            }

            val targetGrab = if (movingPanel) 1f else 0f
            stepPanelDragSpringInPlace(
                state = panelSpringState,
                targetX = targetX,
                targetY = targetY,
                targetGrab = targetGrab,
                dtSec = frameDt,
                isDragging = movingPanel,
                targetSwing = targetSwing,
            )

            val w = root.width.toFloat().takeIf { it > 0f } ?: (host.panelParams?.width?.toFloat() ?: 0f)
            val h = root.height.toFloat().takeIf { it > 0f } ?: (host.panelParams?.height?.toFloat() ?: 0f)
            val active = computePanelDragMatrix(
                outMatrix = panelDeformMatrixValues,
                widthPx = w,
                heightPx = h,
                springX = panelSpringState.x,
                springY = panelSpringState.y,
                grabProgress = panelSpringState.grab,
                anchorX = moveAnchorX,
                anchorY = moveAnchorY,
                swing = panelSpringState.swing,
                subPixelX = moveSubPixelX,
                subPixelY = moveSubPixelY,
            )
            root.setDeformationState(
                values = panelDeformMatrixValues,
                active = active,
                activeHandle = movingHandleView,
                springX = panelSpringState.x,
                springY = panelSpringState.y,
                grabProgress = panelSpringState.grab,
                handleCx = moveHandleCx,
                handleCy = moveHandleCy,
                maxChildLagPx = resolvePanelMaxChildLagPx(density, host.spacingPx()),
            )

            // 同步更新触控板表面与移动把手的动态流光（移动前缘提亮、尾缘微暗）
            val mag = hypot(panelSpringState.x, panelSpringState.y)
            val tiltX = (-panelSpringState.x).coerceIn(-1f, 1f)
            val tiltY = (-panelSpringState.y).coerceIn(-1f, 1f)
            if (!host.isPadFingerDown) {
                (host.padArea as? TouchpadSurfaceView)?.setTilt(tiltX, tiltY, (mag * 0.65f).coerceIn(0f, 0.8f))
            }
            val shouldPause = movingPanel && !hasRecentMotion &&
                abs(moveSmoothedVx) < 0.5f && abs(moveSmoothedVy) < 0.5f &&
                panelSpringState.isAtRestForTarget(targetX, targetY, targetGrab, targetSwing)
            if (shouldPause || shouldUpdateAmbientGlassShaders(nowMs, lastMoveHandleTiltMs, 1f, 1f, host.ambientGlassIntervalMs)) {
                lastMoveHandleTiltMs = nowMs
                movingHandleView?.let { setBubbleViewTilt(it, tiltX, tiltY) }
            }

            if (!movingPanel && !panelGlideActive && panelSpringState.isSettled &&
                abs(moveSubPixelX) < 0.02f && abs(moveSubPixelY) < 0.02f
            ) {
                stopPanelDeformation(resetVisuals = true)
                host.scheduleTouchableRegionUpdate()
                return
            }
            // 按住移动把手但手指完全停顿且弹簧已收敛时，暂停 Choreographer 空转，等待下次移动或松手再唤醒
            if (shouldPause) {
                panelDeformRunning = false
                panelDeformLastFrameNs = 0L
                return
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun startPanelDeformationLoop() {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        if (panelDeformRunning) return
        panelDeformRunning = true
        panelDeformLastFrameNs = 0L
        Choreographer.getInstance().postFrameCallback(panelDeformFrameCallback)
    }

    fun cancelPanelGlide(persistPosition: Boolean) {
        if (!panelGlideActive) return
        panelGlideActive = false
        panelGlideState[2] = 0f
        panelGlideState[3] = 0f
        moveSubPixelX = 0f
        moveSubPixelY = 0f
        if (persistPosition) {
            host.markTouchableRegionDirty()
            host.flushPendingLayoutsNow()
            if (host.isPrefsReady) {
                host.panelParams?.let { lp ->
                    val panelW = host.panel?.width?.takeIf { it > 0 } ?: lp.width
                    val panelH = host.panel?.height?.takeIf { it > 0 } ?: lp.height
                    host.setPadPosition(host.isLandscape(), lp.x, lp.y, panelW, panelH)
                }
            }
        }
    }

    fun stopPanelDeformation(resetVisuals: Boolean) {
        cancelPanelGlide(persistPosition = resetVisuals)
        if (panelDeformRunning) {
            panelDeformRunning = false
            runCatching { Choreographer.getInstance().removeFrameCallback(panelDeformFrameCallback) }
        }
        panelDeformLastFrameNs = 0L
        lastMoveHandleTiltMs = -1000L
        moveSubPixelX = 0f
        moveSubPixelY = 0f
        moveLastEventNs = 0L
        moveLastEventUptimeMs = 0L
        moveSmoothedVx = 0f
        moveSmoothedVy = 0f
        panelVelocityTracker.reset()
        panelSpringState.reset()
        if (resetVisuals) {
            (host.panel as? DeformablePanelLayout)?.clearDeformation()
            if (!host.isPadFingerDown) {
                (host.padArea as? TouchpadSurfaceView)?.setTilt(0f, 0f, 0f)
            }
            movingHandleView?.let { setBubbleViewTilt(it, 0f, 0f) }
        }
        movingHandleView = null
    }

    fun onScreenOff() {
        movingPanel = false
        moveActivePointerId = INVALID_POINTER_ID
        activeMoveHandleView = null
        resizingPanel = false
        resizeActivePointerId = INVALID_POINTER_ID
        resizingHandleView = null
        stopPanelDeformation(resetVisuals = true)
    }

    fun onInterrupt() {
        movingPanel = false
        moveActivePointerId = INVALID_POINTER_ID
        activeMoveHandleView = null
        resizingPanel = false
        resizeActivePointerId = INVALID_POINTER_ID
        resizingHandleView = null
        stopPanelDeformation(resetVisuals = true)
    }

    fun onPanelRemoved() {
        movingPanel = false
        moveActivePointerId = INVALID_POINTER_ID
        activeMoveHandleView = null
        resizingPanel = false
        resizeActivePointerId = INVALID_POINTER_ID
        resizingHandleView = null
        stopPanelDeformation(resetVisuals = false)
    }

    fun destroy() {
        movingPanel = false
        moveActivePointerId = INVALID_POINTER_ID
        activeMoveHandleView = null
        resizingPanel = false
        resizeActivePointerId = INVALID_POINTER_ID
        resizingHandleView = null
        stopPanelDeformation(resetVisuals = false)
    }

    fun cancelActiveMove(handleView: View? = null) {
        if (handleView != null && activeMoveHandleView !== handleView) return
        moveActivePointerId = INVALID_POINTER_ID
        activeMoveHandleView = null
        if (!movingPanel) return
        movingPanel = false
        moveSmoothedVx = 0f
        moveSmoothedVy = 0f
        moveSubPixelX = 0f
        moveSubPixelY = 0f
        host.panelParams?.let { lp ->
            val panelW = host.panel?.width?.takeIf { it > 0 } ?: lp.width
            val panelH = host.panel?.height?.takeIf { it > 0 } ?: lp.height
            host.setPadPosition(host.isLandscape(), lp.x, lp.y, panelW, panelH)
        }
        host.markTouchableRegionDirty()
        host.flushPendingLayoutsNow()
        stopPanelDeformation(resetVisuals = true)
        host.flushCancelledTapsIfIdle()
        host.flushPendingBoundsRebuild()
    }

    fun cancelActiveResize(handleView: View? = null) {
        if (handleView != null && resizingHandleView !== handleView) return
        finishResizePanel()
    }

    /** 在整窗退场或最小化前显式提交并收尾当前正在进行的移动/缩放，避免丢失最新位置或尺寸。 */
    fun commitActiveInteractionIfAny() {
        if (movingPanel) cancelActiveMove(handleView = null)
        if (resizingPanel) cancelActiveResize(handleView = null)
    }

    fun finishMovePanel(e: MotionEvent, isUp: Boolean) {
        moveActivePointerId = INVALID_POINTER_ID
        activeMoveHandleView = null
        if (movingPanel) {
            movingPanel = false
            moveSmoothedVx = 0f
            moveSmoothedVy = 0f
            val animatorsEnabled = ValueAnimator.areAnimatorsEnabled()
            val startedGlide = if (isUp && animatorsEnabled) {
                panelVelocityTracker.computeVelocityInto(panelVelOut, motionEventTimeNs(e))
                val density = host.density
                if (computePanelReleaseGlideVelocityInto(panelVelOut, panelVelOut[0], panelVelOut[1], density)) {
                    panelGlideState[0] = moveLastClampedX
                    panelGlideState[1] = moveLastClampedY
                    panelGlideState[2] = panelVelOut[0]
                    panelGlideState[3] = panelVelOut[1]
                    panelGlideActive = true
                    true
                } else {
                    false
                }
            } else {
                false
            }
            if (startedGlide) {
                startPanelDeformationLoop()
            } else {
                host.panelParams?.let { lp ->
                    val panelW = host.panel?.width?.takeIf { it > 0 } ?: lp.width
                    val panelH = host.panel?.height?.takeIf { it > 0 } ?: lp.height
                    host.setPadPosition(host.isLandscape(), lp.x, lp.y, panelW, panelH)
                }
                if (animatorsEnabled) {
                    if (host.hasPendingPanelLayout()) host.scheduleLayoutFlush()
                    startPanelDeformationLoop()
                } else {
                    moveSubPixelX = 0f
                    moveSubPixelY = 0f
                    host.markTouchableRegionDirty()
                    host.flushPendingLayoutsNow()
                    stopPanelDeformation(resetVisuals = true)
                }
            }
        }
        host.flushCancelledTapsIfIdle()
        host.flushPendingBoundsRebuild()
    }

    fun handleMoveTouch(v: View, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (movingPanel || resizingPanel) return true
                if (host.isPanelPositionLocked) {
                    // 已锁定面板位置：拒绝拖动并给出温和提示（限频，避免连按刷屏）
                    val now = SystemClock.uptimeMillis()
                    if (shouldEmitPositionLockedToast(now, lastPositionLockedToastMs, POSITION_LOCKED_TOAST_INTERVAL_MS)) {
                        lastPositionLockedToastMs = now
                        host.showPositionLockedToast()
                    }
                    return true
                }
                cancelPanelGlide(persistPosition = false)
                host.syncScreenBoundsIfChanged(rebuildNow = false)
                movingPanel = true
                moveActivePointerId = e.getPointerId(0)
                activeMoveHandleView = v
                if (movingHandleView !== v) {
                    movingHandleView?.let { setBubbleViewTilt(it, 0f, 0f) }
                    movingHandleView = v
                }
                movingFromX = e.rawX
                movingFromY = e.rawY
                movingPanelX = host.panelParams?.x ?: 0
                movingPanelY = host.panelParams?.y ?: 0
                moveLastClampedX = movingPanelX.toFloat()
                moveLastClampedY = movingPanelY.toFloat()
                moveSubPixelX = 0f
                moveSubPixelY = 0f
                moveSmoothedVx = 0f
                moveSmoothedVy = 0f
                val eventTimeNs = motionEventTimeNs(e)
                panelVelocityTracker.reset()
                panelVelocityTracker.addSample(eventTimeNs, moveLastClampedX, moveLastClampedY)
                moveLastEventNs = eventTimeNs
                moveLastEventUptimeMs = SystemClock.uptimeMillis()

                val panelW = host.panel?.width?.toFloat()?.takeIf { it > 0f } ?: (host.panelParams?.width?.toFloat() ?: 0f)
                val panelH = host.panel?.height?.toFloat()?.takeIf { it > 0f } ?: (host.panelParams?.height?.toFloat() ?: 0f)
                moveHandleCx = v.left + v.width * 0.5f
                moveHandleCy = v.top + v.height * 0.5f
                val (ax, ay) = computePanelHandleAnchor(
                    handleLeft = v.left.toFloat(),
                    handleTop = v.top.toFloat(),
                    handleWidth = v.width.toFloat(),
                    handleHeight = v.height.toFloat(),
                    panelWidth = panelW,
                    panelHeight = panelH,
                )
                moveAnchorX = ax
                moveAnchorY = ay
                if (ValueAnimator.areAnimatorsEnabled()) {
                    panelSpringState.applyGrabImpulse()
                    startPanelDeformationLoop()
                } else {
                    stopPanelDeformation(resetVisuals = true)
                }
            }
            MotionEvent.ACTION_MOVE -> if (movingPanel && activeMoveHandleView === v && moveActivePointerId != INVALID_POINTER_ID) {
                val ptrIdx = e.findPointerIndex(moveActivePointerId)
                if (ptrIdx < 0) return true
                val rawX = eventRawX(e, ptrIdx)
                val rawY = eventRawY(e, ptrIdx)
                val lp = host.panelParams ?: return true
                val panelW = host.panel?.width ?: 0
                val panelH = host.panel?.height ?: 0
                val maxX = (host.screenW - panelW.coerceAtLeast(0)).coerceAtLeast(0).toFloat()
                val maxY = (host.screenH - panelH.coerceAtLeast(0)).coerceAtLeast(0).toFloat()
                val clampedX = (movingPanelX + (rawX - movingFromX)).coerceIn(0f, maxX)
                val clampedY = (movingPanelY + (rawY - movingFromY)).coerceIn(0f, maxY)
                val nextX = clampCoordToScreen(movingPanelX + (rawX - movingFromX).roundToInt(), panelW, host.screenW)
                val nextY = clampCoordToScreen(movingPanelY + (rawY - movingFromY).roundToInt(), panelH, host.screenH)
                if (lp.x != nextX || lp.y != nextY) {
                    lp.x = nextX
                    lp.y = nextY
                    host.markPanelLayoutDirty()
                    host.scheduleLayoutFlush()
                }

                val moved = clampedX != moveLastClampedX || clampedY != moveLastClampedY
                moveLastClampedX = clampedX
                moveLastClampedY = clampedY
                if (ValueAnimator.areAnimatorsEnabled()) {
                    moveSubPixelX = clampedX - nextX
                    moveSubPixelY = clampedY - nextY
                    val eventTimeNs = motionEventTimeNs(e)
                    panelVelocityTracker.addSample(eventTimeNs, clampedX, clampedY)
                    moveLastEventNs = eventTimeNs
                    if (moved) {
                        moveLastEventUptimeMs = SystemClock.uptimeMillis()
                        startPanelDeformationLoop()
                    }
                } else {
                    moveSubPixelX = 0f
                    moveSubPixelY = 0f
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (movingPanel && activeMoveHandleView === v && moveActivePointerId != INVALID_POINTER_ID &&
                    e.getPointerId(e.actionIndex) == moveActivePointerId
                ) {
                    finishMovePanel(e, isUp = !isPointerUpCanceled(e))
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (movingPanel && activeMoveHandleView === v) {
                    finishMovePanel(e, isUp = e.actionMasked == MotionEvent.ACTION_UP)
                }
            }
        }
        return true
    }

    /** 在合帧提交前执行。输入采样再密集，每帧也只重排一次子控件。 */
    fun applyResize(width: Int, extraDp: Int): Boolean {
        if (!resizingPanel) return false
        val root = host.panel as? FrameLayout ?: return false
        val window = host.panelParams ?: return false
        val height = host.panelHeightFor(width, extraDp)
        if (width == resizingLastAppliedWidth && height == resizingLastAppliedHeight) return false
        resizingLastAppliedWidth = width
        resizingLastAppliedHeight = height
        resizingCurrentWidthDp = pixelsToDp(width, host.density)
        resizingCurrentWidthPercent = computePanelWidthPercent(width, host.screenW)
        resizingCurrentExtraHeightDp = extraDp
        window.x = clampCoordToScreen(window.x, width, host.screenW)
        window.y = clampCoordToScreen(window.y, height, host.screenH)
        window.width = width
        window.height = height
        root.layoutParams = window
        host.layoutControlChildrenForResize(root, width, height)
        host.notifyPanelResized(resizingCurrentWidthDp, extraDp)
        return true
    }

    fun finishResizePanel() {
        resizeActivePointerId = INVALID_POINTER_ID
        resizingHandleView = null
        if (resizingPanel) {
            host.flushPendingLayoutsNow()
            resizingPanel = false
            host.setPanelSize(
                resizingCurrentWidthDp,
                resizingCurrentWidthPercent,
                resizingCurrentExtraHeightDp,
            )
            host.maybeUpsampleTouchpadBg()
            host.panel?.post { host.keepPanelInBounds() }
            host.notifyPanelResized(resizingCurrentWidthDp, resizingCurrentExtraHeightDp)
        }
        host.flushCancelledTapsIfIdle()
        host.flushPendingBoundsRebuild()
    }

    fun handleResizeTouch(v: View, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (movingPanel || resizingPanel) return true
                cancelPanelGlide(persistPosition = true)
                host.syncScreenBoundsIfChanged(rebuildNow = false)
                stopPanelDeformation(resetVisuals = true)
                resizingPanel = true
                resizeActivePointerId = e.getPointerId(0)
                resizingHandleView = v
                resizingFromX = e.rawX
                resizingFromY = e.rawY
                resizingPanelWidth = host.panel?.width ?: host.dpToPx(host.panelWidthDp.coerceAtLeast(PANEL_MIN_WIDTH_DP))
                // 旋转后保存的额外高度可能超出屏幕，从当前可见高度开始拖动。
                val gridHeight = host.panelHeightFor(resizingPanelWidth, 0)
                resizingPanelHeight = computeVisibleStartExtraHeightDp(
                    savedExtraDp = host.extraHeightDp,
                    screenH = host.screenH,
                    gridHeightPx = gridHeight,
                    density = host.density,
                )
                resizingCurrentWidthDp = host.panelWidthDp
                resizingCurrentWidthPercent = host.padWidthPercent
                resizingCurrentExtraHeightDp = host.extraHeightDp
                resizingLastAppliedWidth = host.panelParams?.width ?: resizingPanelWidth
                resizingLastAppliedHeight = host.panelParams?.height ?: -1
            }
            MotionEvent.ACTION_MOVE -> if (resizingPanel && resizingHandleView === v && resizeActivePointerId != INVALID_POINTER_ID) {
                val ptrIdx = e.findPointerIndex(resizeActivePointerId)
                if (ptrIdx < 0) return true
                val rawX = eventRawX(e, ptrIdx)
                val rawY = eventRawY(e, ptrIdx)
                val (width, extraDp) = computePanelResizeTarget(
                    startWidthPx = resizingPanelWidth,
                    startExtraDp = resizingPanelHeight,
                    deltaX = rawX - resizingFromX,
                    deltaY = rawY - resizingFromY,
                    screenW = host.screenW,
                    screenH = host.screenH,
                    density = host.density,
                )
                host.scheduleResize(width, extraDp)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (resizingPanel && resizingHandleView === v && resizeActivePointerId != INVALID_POINTER_ID &&
                    e.getPointerId(e.actionIndex) == resizeActivePointerId
                ) {
                    finishResizePanel()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (resizingPanel && resizingHandleView === v) {
                    finishResizePanel()
                }
            }
        }
        return true
    }
}

internal fun shouldEmitPositionLockedToast(
    nowMs: Long,
    lastToastMs: Long,
    intervalMs: Long = 2000L,
): Boolean = nowMs - lastToastMs > intervalMs

internal fun computePanelDragTorque(
    anchorX: Float,
    anchorY: Float,
    targetX: Float,
    targetY: Float,
    springX: Float,
    springY: Float,
): Float {
    val baseTorque = anchorX * targetY - anchorY * targetX
    val whipTorque = anchorX * (targetY - springY) - anchorY * (targetX - springX)
    return (baseTorque + 0.28f * whipTorque).coerceIn(-1.35f, 1.35f)
}

internal fun computeWallBumpAxes(hits: Int): Pair<Float, Float> {
    val hitAxisX = when {
        (hits and PANEL_GLIDE_HIT_LEFT) != 0 -> -1f
        (hits and PANEL_GLIDE_HIT_RIGHT) != 0 -> 1f
        else -> 0f
    }
    val hitAxisY = when {
        (hits and PANEL_GLIDE_HIT_TOP) != 0 -> -1f
        (hits and PANEL_GLIDE_HIT_BOTTOM) != 0 -> 1f
        else -> 0f
    }
    return hitAxisX to hitAxisY
}

internal fun computePanelWidthPercent(widthPx: Int, screenW: Int): Int =
    if (screenW > 0) (widthPx * 100 / screenW).coerceIn(10, 100) else 96

internal fun computeVisibleStartExtraHeightDp(
    savedExtraDp: Int,
    screenH: Int,
    gridHeightPx: Int,
    density: Float,
): Int {
    val safeDensity = density.coerceAtLeast(0.5f)
    val visibleExtra = ((screenH - gridHeightPx) / safeDensity).roundToInt().coerceAtLeast(0)
    return savedExtraDp.coerceAtMost(visibleExtra)
}

internal fun computePanelResizeTarget(
    startWidthPx: Int,
    startExtraDp: Int,
    deltaX: Float,
    deltaY: Float,
    screenW: Int,
    screenH: Int,
    density: Float,
): Pair<Int, Int> {
    val safeDensity = density.coerceAtLeast(0.5f)
    val widthRange = controlWidthRange(screenW, safeDensity)
    val width = resizePanelWidth(
        startWidthPx,
        deltaX.roundToInt(),
        widthRange.first,
        widthRange.last,
    )
    val extraDp = (startExtraDp + (deltaY / safeDensity).roundToInt())
        .coerceIn(0, panelExtraHeightLimitDp(screenW, screenH, safeDensity))
    return width to extraDp
}
