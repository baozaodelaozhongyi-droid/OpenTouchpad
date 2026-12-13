package io.github.opentouchpad.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import io.github.opentouchpad.BALL_ALL_DIR_MASK
import io.github.opentouchpad.BALL_DOUBLE_TAP_GRACE_MS
import io.github.opentouchpad.BALL_LONG_SWIPE_EDGE_MARGIN_DP
import io.github.opentouchpad.BALL_LONG_SWIPE_MIN_GAP_DP
import io.github.opentouchpad.BALL_RADIAL_DISMISS_DURATION_MS
import io.github.opentouchpad.BallRadialInteractionMode
import io.github.opentouchpad.BallSwipeStage
import io.github.opentouchpad.BallSwipeTracker
import io.github.opentouchpad.BallSwipeTransition
import io.github.opentouchpad.BallSwipeTrackMode
import io.github.opentouchpad.COLOR_DYNAMIC
import io.github.opentouchpad.FLOATING_BALL_MAX_DP
import io.github.opentouchpad.FLOATING_BALL_MIN_DP
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.PanelPosition
import io.github.opentouchpad.R
import io.github.opentouchpad.SwipeDirection
import io.github.opentouchpad.clampCoordToScreen
import io.github.opentouchpad.clampFloatingBallPosition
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
import io.github.opentouchpad.resolveBallRestingAlpha
import io.github.opentouchpad.resolveBallSwipeDirection
import io.github.opentouchpad.resolveBallSwipePullScale
import io.github.opentouchpad.resolveBallTapSlopPx
import io.github.opentouchpad.resolveDynamicAccentColor
import io.github.opentouchpad.resolveFloatingBallColor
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

/** 把颜色往白色方向提亮一点，用于悬浮球内圈渐变顶部（纯位运算，JVM 单元测试可直接验证）。 */
internal fun lightenColor(color: Int, amount: Float): Int {
    val a = (color ushr 24) and 0xFF
    val r = ((color ushr 16) and 0xFF).let { c -> (c + (255 - c) * amount).roundToInt().coerceIn(0, 255) }
    val g = ((color ushr 8) and 0xFF).let { c -> (c + (255 - c) * amount).roundToInt().coerceIn(0, 255) }
    val b = (color and 0xFF).let { c -> (c + (255 - c) * amount).roundToInt().coerceIn(0, 255) }
    return (a shl 24) or (r shl 16) or (g shl 8) or b
}

/** 把颜色往黑色方向压暗一点，用于悬浮球内圈渐变底部（纯位运算，JVM 单元测试可直接验证）。 */
internal fun darkenColor(color: Int, amount: Float): Int {
    val a = (color ushr 24) and 0xFF
    val r = ((color ushr 16) and 0xFF).let { c -> (c * (1f - amount)).roundToInt().coerceIn(0, 255) }
    val g = ((color ushr 8) and 0xFF).let { c -> (c * (1f - amount)).roundToInt().coerceIn(0, 255) }
    val b = (color and 0xFF).let { c -> (c * (1f - amount)).roundToInt().coerceIn(0, 255) }
    return (a shl 24) or (r shl 16) or (g shl 8) or b
}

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

internal interface FloatingBallHost {
    // Window/panel & metrics
    val windowManager: WindowManager?
    val screenW: Int
    val screenH: Int
    val density: Float
    val scaledTouchSlopPx: Float
    val panelParams: WindowManager.LayoutParams?
    val isPanelThisBall: Boolean
    val isPassThroughActive: Boolean
    val isPrefsReady: Boolean

    fun isDarkTheme(): Boolean
    fun isLandscape(): Boolean
    fun dpToPx(dp: Int): Int
    fun resolveAccentColor(dark: Boolean): Int
    fun shouldDeferRebuildNow(): Boolean
    fun syncScreenBoundsIfChanged(rebuildNow: Boolean)
    fun flushPendingBoundsRebuild()
    fun flushCancelledTapsIfIdle()

    // Prefs accessors
    val hideFloatingBall: Boolean
    val floatingBallOpacityPercent: Int
    val floatingBallColor: Int
    val floatingBallSizeDp: Int

    fun getBallX(land: Boolean): Int
    fun getBallY(land: Boolean): Int
    fun setBallPos(land: Boolean, x: Int, y: Int)

    // Layout batcher hooks
    fun markPanelLayoutDirty()
    fun clearPanelLayoutDirty()
    fun consumePanelLayoutDirty(): Boolean
    fun scheduleLayoutFlush()
    fun flushPendingLayoutsNow()
    fun clearBallHubPull()

    // Radial menu coordination hooks (no direct RadialMenuController reference)
    val isRadialOpen: Boolean
    val isRadialBoundToBall: Boolean
    val isRadialDragSession: Boolean

    fun showRadialForAction(dragSession: Boolean, action: PadAction)
    fun dismissRadial(immediate: Boolean)
    fun updateRadialDragHover(rawX: Float, rawY: Float)
    fun finishRadialDragSessionOnRelease(
        onSessionConsumed: () -> Unit,
        onResetUnboundBall: () -> Unit,
    ): Boolean

    // Actions & haptics
    fun performAction(action: PadAction, withHaptic: Boolean)
    fun haptic(view: View? = null)
    fun hapticLatch(view: View? = null)
    fun hapticRelease(view: View? = null)
    fun hapticEdgeTick(view: View? = null)

    // Panel registration
    fun onBallAttached(ballView: View, lp: WindowManager.LayoutParams)
    fun onBallHidden()
}

/**
 * 悬浮球完整生命周期、外观原地更新、八向短/长滑与持续触发、两段长按/拖拽与形变状态机控制器。
 * 与环形菜单严格解耦，所有跨子系统协同均通过窄契约 [FloatingBallHost] 经宿主编排流转。
 */
internal class FloatingBallController(
    private val context: Context,
    private val handler: Handler,
    private val hotPrefs: HotPrefsCache,
    private val hintPill: BallHintPillController,
    private val host: FloatingBallHost,
) {
    companion object {
        private const val BALL_RING_ALPHA_REST = 0x40
        private const val BALL_RING_ALPHA_STAGE1 = 0x78
        private const val BALL_RING_ALPHA_STAGE2 = 0x90

        private val OVERSHOOT_125 = OvershootInterpolator(1.25f)
        private val OVERSHOOT_130 = OvershootInterpolator(1.3f)
        private val OVERSHOOT_135 = OvershootInterpolator(1.35f)
        private val OVERSHOOT_140 = OvershootInterpolator(1.4f)
        private val TRANSITION_INTERPOLATOR = PathInterpolator(0.2f, 0f, 0f, 1f)
    }

    // 视图与可原地复用的 Drawable
    var ballView: View? = null
        private set
    private var ballHubContainer: FrameLayout? = null
    private var ballBgView: View? = null
    private var ballIconView: ImageView? = null
    private var ballRingDrawable: GradientDrawable? = null
    private var ballDiscDrawable: GradientDrawable? = null
    private var ballLayerDrawable: LayerDrawable? = null
    private var ballRippleDrawable: RippleDrawable? = null

    // 热路径零堆分配复用缓冲
    private val ballDiscColors = IntArray(3)
    private val ballOffsetOut = FloatArray(2)
    private val ballRailVecOut = FloatArray(2)
    private val ballDeformOut = FloatArray(5)

    // 外观缓存
    private var ballCachedColor = 0
    private var ballCachedSize = 0
    private var ballCachedHalo = -1
    private var ballDisplayedIconRes = R.drawable.ic_lu_touchpad
    private var ballCurrentRingAlpha = BALL_RING_ALPHA_REST

    // 手势状态与坐标记录
    private var ballTouchDown = false
    private var ballActivePointerId = MotionEvent.INVALID_POINTER_ID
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
    private var ballSwipePopAnimating = false
    private var ballSwipeVisualPulled = false
    private var ballCancelledOffsetX = 0f
    private var ballCancelledOffsetY = 0f
    private var ballCancelledLastTimeNs = 0L
    private var ballX = 0
    private var ballY = 0
    private var ballAnchorX = 0
    private var ballAnchorY = 0
    private var ballDragStartX = 0
    private var ballDragStartY = 0
    private var ballSnapAnimator: ValueAnimator? = null
    private val ballSwipeTracker = BallSwipeTracker(0f, 0f)
    private var lastDragRawX = 0f
    private var lastDragRawY = 0f
    private var ballDragLastTimeNs = 0L
    private var ballDragVelocityX = 0f
    private var ballDragVelocityY = 0f
    private var ballDragCurrentRotation = 0f
    private var ballDragHoverSettled = true
    private var ballLongSwipeRepeatFired = false

    // 只读状态查询
    val isTouchDown: Boolean get() = ballTouchDown
    val isDragging: Boolean get() = isDraggingBall
    val isWaitingForDoubleTap: Boolean get() = isWaitingForBallDoubleTap
    val anchorX: Int get() = ballAnchorX
    val anchorY: Int get() = ballAnchorY

    // ───────────────────────── 定时 Runnable ─────────────────────────

    private val ballSingleTapRunnable = Runnable {
        if (isWaitingForBallDoubleTap) {
            isWaitingForBallDoubleTap = false
            val act = hotPrefs.ballActionSingleTap
            if (act != PadAction.NONE) {
                host.performAction(act, withHaptic = false)
            }
            host.flushPendingBoundsRebuild()
        }
    }

    private val ballHeavyPressRunnable: Runnable = Runnable {
        if (ballMoved ||
            !ballTouchDown ||
            host.isPassThroughActive ||
            isDraggingBall ||
            ballLongPressTriggered ||
            ballHeavyPressCancelled
        ) {
            return@Runnable
        }
        val act = hotPrefs.ballActionHeavyPress
        if (act == PadAction.NONE) return@Runnable
        isWaitingForBallDoubleTap = false
        ballDoubleTapArmed = false
        handler.removeCallbacks(ballSingleTapRunnable)
        if (shouldStartBallDragImmediatelyOnHeavyPress(act, hotPrefs.ballScheduledLongPressMs)) {
            handler.removeCallbacks(ballLongPressRunnable)
            ballHeavyPressArmed = false
            ballLongPressTriggered = true
            ballHapticLongPress()
            enterDragMode(ballFromX, ballFromY)
            return@Runnable
        }
        if (shouldShowBallRadialOnHeavyPressTimeout(act, hotPrefs.ballActionLongPress)) {
            handler.removeCallbacks(ballLongPressRunnable)
            ballHeavyPressArmed = false
            ballLongPressTriggered = true
            host.haptic(ballView)
            hintPill.hide(animated = false)
            setBallRingHighlight(BALL_RING_ALPHA_STAGE1)
            setBallIconRes(act.iconRes)
            val startDrag = resolveBallRadialDragStart(hotPrefs.ballRadialInteractionMode)
            host.showRadialForAction(dragSession = startDrag, action = act)
            return@Runnable
        }
        ballHeavyPressArmed = true
        host.haptic(ballView)
        setBallRingHighlight(BALL_RING_ALPHA_STAGE1)
        setBallIconRes(act.iconRes)
        hintPill.show("", act.iconRes, context.getString(act.labelRes), BallHintPillController.STAGE_HEAVY)
        val bgScale = if (act == PadAction.MOVE_BALL) 1.06f else 0.90f
        val iconScale = if (act == PadAction.MOVE_BALL) 1.04f else 0.92f
        ballBgView?.animate()?.cancel()
        ballIconView?.animate()?.cancel()
        ballBgView?.animate()
            ?.scaleX(bgScale)
            ?.scaleY(bgScale)
            ?.setDuration(110L)
            ?.start()
        ballIconView?.animate()
            ?.scaleX(iconScale)
            ?.scaleY(iconScale)
            ?.setDuration(110L)
            ?.start()
    }

    private val ballLongPressRunnable: Runnable = Runnable {
        if (ballMoved || !ballTouchDown || host.isPassThroughActive || ballHeavyPressCancelled) return@Runnable
        handler.removeCallbacks(ballHeavyPressRunnable)
        ballHeavyPressArmed = false
        val act = hotPrefs.ballActionLongPress
        if (act == PadAction.NONE) return@Runnable
        isWaitingForBallDoubleTap = false
        ballDoubleTapArmed = false
        handler.removeCallbacks(ballSingleTapRunnable)
        ballLongPressTriggered = true
        ballHapticLongPress()
        if (act == PadAction.MOVE_BALL) {
            enterDragMode(ballFromX, ballFromY)
        } else if (isBallRadialMenuAction(act)) {
            hintPill.hide(animated = false)
            setBallIconRes(act.iconRes)
            setBallRingHighlight(BALL_RING_ALPHA_STAGE2)
            val startDrag = resolveBallRadialDragStart(hotPrefs.ballRadialInteractionMode)
            host.showRadialForAction(dragSession = startDrag, action = act)
        } else {
            setBallIconRes(act.iconRes)
            setBallRingHighlight(BALL_RING_ALPHA_STAGE2)
            hintPill.show("", act.iconRes, context.getString(act.labelRes), BallHintPillController.STAGE_LONG)
            ballBgView?.animate()?.cancel()
            ballIconView?.animate()?.cancel()
            ballBgView?.animate()
                ?.scaleX(1.10f)
                ?.scaleY(1.10f)
                ?.setDuration(150L)
                ?.setInterpolator(OVERSHOOT_130)
                ?.start()
            ballIconView?.animate()
                ?.scaleX(1.06f)
                ?.scaleY(1.06f)
                ?.setDuration(150L)
                ?.start()
            host.performAction(act, withHaptic = false)
        }
    }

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
        val longAct = hotPrefs.resolveBallLongSwipeAction(dir)
        if (!hotPrefs.isBallLongSwipeRepeatEffective(dir, longAct)) return@Runnable
        ballLongSwipeRepeatFired = true
        host.hapticEdgeTick(ballView)
        host.performAction(longAct, withHaptic = false)
        val intervalMs = resolveBallLongSwipeRepeatIntervalMs(hotPrefs.ballLongSwipeRepeatIntervalMs)
        handler.postDelayed(ballLongSwipeRepeatRunnable, intervalMs)
    }

    private val ballLongSwipeHoldRunnable: Runnable = Runnable {
        if (!ballTouchDown ||
            host.isPassThroughActive ||
            isDraggingBall ||
            ballLongPressTriggered ||
            ballHeavyPressArmed ||
            ballHeavyPressCancelled
        ) {
            return@Runnable
        }
        val dir = ballSwipeTracker.activeDirection ?: return@Runnable
        val longAct = hotPrefs.resolveBallLongSwipeAction(dir)
        if (!ballSwipeTracker.upgradeToLongByHold(longAct != PadAction.NONE)) return@Runnable
        ballLongSwipeScaleBoost = 1.08f
        setBallRingHighlight(BALL_RING_ALPHA_STAGE2)
        setBallIconRes(longAct.iconRes)
        host.hapticLatch(ballView)
        hintPill.showSwipeLong(dir, longAct)

        val size = currentFrameSizePx()
        val maxOffset = size * 0.45f
        computeBallDeformationInto(ballDeformOut, lastBallSwipeDx, lastBallSwipeDy, maxOffset)
        ballSwipePopAnimating = true
        ballBgView?.animate()?.cancel()
        ballIconView?.animate()?.cancel()
        ballBgView?.animate()
            ?.scaleX(ballDeformOut[0] * 1.08f)
            ?.scaleY(ballDeformOut[1] * 1.08f)
            ?.setDuration(140L)
            ?.setInterpolator(OVERSHOOT_130)
            ?.start()
        ballIconView?.animate()
            ?.scaleX(1.08f)
            ?.scaleY(1.08f)
            ?.setDuration(140L)
            ?.start()
        startLongSwipeRepeatIfEnabled(dir, longAct)
    }

    // ───────────────────────── 内部视觉与坐标工具 ─────────────────────────

    private fun applyCutoutMode(lp: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun setBallIconRes(iconRes: Int) {
        val icon = ballIconView ?: return
        if (ballDisplayedIconRes == iconRes) return
        ballDisplayedIconRes = iconRes
        icon.setImageResource(iconRes)
    }

    private fun setBallRingHighlight(alphaByte: Int) {
        val ring = ballRingDrawable ?: return
        val clamped = alphaByte.coerceIn(0, 255)
        if (ballCurrentRingAlpha == clamped) return
        ballCurrentRingAlpha = clamped
        ring.setColor((clamped shl 24) or (ballCachedColor and 0x00FFFFFF))
        ballBgView?.invalidate()
    }

    private fun currentFloatingBallColor(dark: Boolean): Int {
        val raw = host.floatingBallColor
        val dynAccent = if (raw == COLOR_DYNAMIC) resolveDynamicAccentColor(context, dark) else 0
        return resolveFloatingBallColor(
            customColor = raw,
            isDark = dark,
            themeAccent = host.resolveAccentColor(dark),
            dynamicAccent = dynAccent,
        )
    }

    fun currentFrameSizePx(): Int =
        ballHubContainer?.width?.takeIf { it > 0 }
            ?: ballCachedSize.takeIf { it > 0 }
            ?: host.dpToPx(hotPrefs.floatingBallSizeDp)

    fun restingAlpha(): Float =
        resolveBallRestingAlpha(host.floatingBallOpacityPercent)

    fun applyHubPull(tx: Float, ty: Float) {
        ballHubContainer?.let { hub ->
            hub.translationX = tx
            hub.translationY = ty
        }
    }

    private fun isHoldUpgradeAllowed(dir: SwipeDirection, ballSizePx: Int, density: Float): Boolean {
        val halfSize = ballSizePx * 0.5f
        val edgeConstrained = isBallLongSwipeEdgeConstrained(
            direction = dir,
            anchorCenterX = ballAnchorX + halfSize,
            anchorCenterY = ballAnchorY + halfSize,
            screenW = host.screenW,
            screenH = host.screenH,
            longThresholdPx = ballSwipeTracker.longThresholdFor(dir),
            marginPx = BALL_LONG_SWIPE_EDGE_MARGIN_DP * density,
        )
        return shouldAllowBallLongSwipeHold(hotPrefs.ballLongSwipeMode, edgeConstrained)
    }

    private fun motionEventTimeNs(e: MotionEvent): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            e.eventTimeNanos
        } else {
            e.eventTime * 1_000_000L
        }

    private fun eventRawX(e: MotionEvent, pointerIndex: Int): Float =
        if (pointerIndex <= 0) {
            e.rawX
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            e.getRawX(pointerIndex)
        } else {
            e.rawX + (e.getX(pointerIndex) - e.getX(0))
        }

    private fun eventRawY(e: MotionEvent, pointerIndex: Int): Float =
        if (pointerIndex <= 0) {
            e.rawY
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            e.getRawY(pointerIndex)
        } else {
            e.rawY + (e.getY(pointerIndex) - e.getY(0))
        }

    private fun updateBallWindowLayoutNow(lp: WindowManager.LayoutParams) {
        if (!host.isPanelThisBall) return
        val dot = ballView ?: return
        val wm = host.windowManager ?: return
        runCatching { wm.updateViewLayout(dot, lp) }
    }

    private fun ballHapticLongPress() {
        if (!hotPrefs.haptics) return
        runCatching {
            ballView?.performHapticFeedback(
                android.view.HapticFeedbackConstants.LONG_PRESS,
                @Suppress("DEPRECATION")
                android.view.HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING,
            )
        }
    }

    fun hapticCancel(fallbackView: View? = null) {
        if (!hotPrefs.haptics) return
        runCatching {
            (ballView ?: fallbackView)?.performHapticFeedback(
                android.view.HapticFeedbackConstants.KEYBOARD_TAP,
                @Suppress("DEPRECATION")
                android.view.HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING,
            )
        }
    }

    // ───────────────────────── 窗口构建与外观更新 ─────────────────────────

    private fun ballLayoutParams(size: Int): WindowManager.LayoutParams {
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.windowAnimations = 0
        applyCutoutMode(lp)
        val land = host.isLandscape()
        val storedX = host.getBallX(land)
        val storedY = host.getBallY(land)
        val position = if (storedX >= 0 && storedY >= 0) {
            clampFloatingBallPosition(storedX, storedY, size, host.screenW, host.screenH)
        } else {
            PanelPosition(host.screenW - size - host.dpToPx(18), host.screenH / 2 - size / 2)
        }
        lp.x = position.x
        lp.y = position.y
        return lp
    }

    @SuppressLint("ClickableViewAccessibility")
    fun attachMiniDot(enteringWithTransition: Boolean) {
        if (host.hideFloatingBall) {
            host.onBallHidden()
            return
        }
        val wm = host.windowManager ?: return
        val size = host.dpToPx(host.floatingBallSizeDp.coerceIn(FLOATING_BALL_MIN_DP, FLOATING_BALL_MAX_DP))
        val ballColor = currentFloatingBallColor(host.isDarkTheme())
        val light = Color.luminance(ballColor) > 0.55f

        val ballSize = (size * 0.86f).roundToInt()
        val halo = (ballSize * 0.06f).roundToInt().coerceAtLeast(host.dpToPx(1))

        // 外圈一道半透明光晕，在深/浅背景上都能看清；内圈是带细描边的实色圆
        val ring = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor((ballColor and 0x00FFFFFF) or 0x40000000)
        }
        ballDiscColors[0] = lightenColor(ballColor, 0.18f)
        ballDiscColors[1] = ballColor
        ballDiscColors[2] = darkenColor(ballColor, 0.06f)
        val disc = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            ballDiscColors,
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke(maxOf(1, host.dpToPx(1)), if (light) 0x33141413 else 0x55FAF9F5)
        }
        val mask = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
        val layer = LayerDrawable(arrayOf(ring, disc)).apply { setLayerInset(1, halo, halo, halo, halo) }
        val rippleBg = RippleDrawable(
            ColorStateList.valueOf(if (light) 0x26141413 else 0x40FAF9F5),
            layer,
            mask,
        )
        ballRingDrawable = ring
        ballDiscDrawable = disc
        ballLayerDrawable = layer
        ballRippleDrawable = rippleBg
        ballCachedColor = ballColor
        ballCachedSize = size
        ballCachedHalo = halo
        ballCurrentRingAlpha = BALL_RING_ALPHA_REST
        ballDisplayedIconRes = R.drawable.ic_lu_touchpad

        val bg = View(context).apply {
            background = rippleBg
            isClickable = false
            isFocusable = false
        }
        val bgLp = FrameLayout.LayoutParams(ballSize, ballSize, Gravity.CENTER)

        val icon = ImageView(context).apply {
            setImageResource(R.drawable.ic_lu_touchpad)
            // 浅色球用暖黑图标，深色球用象牙白图标
            imageTintList = ColorStateList.valueOf(if (light) 0xFF141413.toInt() else 0xFFFAF9F5.toInt())
            scaleType = ImageView.ScaleType.FIT_CENTER
            val iconPadding = (ballSize * 0.04f).roundToInt()
            setPadding(iconPadding, iconPadding, iconPadding, iconPadding)
            isClickable = false
            isFocusable = false
        }
        val iconSize = (ballSize * 0.48f).roundToInt()
        val iconLp = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)

        val hubContainer = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            isClickable = false
            isFocusable = false
            // 抬高 Z 轴高于 6dp 卫星按钮且不投影方形轮廓，使原生展开的卫星按钮干净地从悬浮球本体背后弹出与收回
            outlineProvider = null
            translationZ = host.dpToPx(7).toFloat()
            addView(bg, bgLp)
            addView(icon, iconLp)
        }
        val hubLp = FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.START)

        val dot = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            addView(hubContainer, hubLp)
            alpha = restingAlpha()
            isClickable = true
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (!host.isPassThroughActive) {
                            v.isPressed = true
                            bg.isPressed = true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        bg.isPressed = false
                    }
                }
                handleTouch(v, e)
            }
            contentDescription = context.getString(R.string.floating_ball_content_description)
        }
        val lp = ballLayoutParams(size)
        if (enteringWithTransition) dot.alpha = 0f
        if (runCatching { wm.addView(dot, lp) }.isFailure) {
            ballRingDrawable = null
            ballDiscDrawable = null
            ballLayerDrawable = null
            ballRippleDrawable = null
            return
        }
        ballView = dot
        ballHubContainer = hubContainer
        ballBgView = bg
        ballIconView = icon
        ballX = lp.x
        ballY = lp.y
        ballAnchorX = lp.x
        ballAnchorY = lp.y
        host.onBallAttached(dot, lp)
        keepInBounds()
    }

    /** 实时平滑更新悬浮球尺寸、透明度与颜色（零闪烁、原地复用 Drawable 与 LayoutParams）。 */
    fun updateAppearance() {
        if (!host.isPrefsReady) return
        if (host.isRadialOpen) {
            host.dismissRadial(immediate = true)
        }
        val dot = ballView ?: return
        val lp = host.panelParams ?: return
        if (!host.isPanelThisBall) return
        dot.alpha = restingAlpha()

        val size = host.dpToPx(host.floatingBallSizeDp.coerceIn(FLOATING_BALL_MIN_DP, FLOATING_BALL_MAX_DP))
        val ballColor = currentFloatingBallColor(host.isDarkTheme())
        val sizeChanged = size != ballCachedSize
        val colorChanged = ballColor != ballCachedColor
        if (!sizeChanged && !colorChanged && ballRippleDrawable != null) {
            setBallRingHighlight(BALL_RING_ALPHA_REST)
            return
        }

        val light = Color.luminance(ballColor) > 0.55f
        val ballSize = (size * 0.86f).roundToInt()
        val halo = (ballSize * 0.06f).roundToInt().coerceAtLeast(host.dpToPx(1))

        val ring = ballRingDrawable
        val disc = ballDiscDrawable
        val layer = ballLayerDrawable
        val ripple = ballRippleDrawable
        if (ring != null && disc != null && layer != null && ripple != null) {
            if (colorChanged) {
                ring.setColor((ballColor and 0x00FFFFFF) or 0x40000000)
                ballCurrentRingAlpha = BALL_RING_ALPHA_REST
                ballDiscColors[0] = lightenColor(ballColor, 0.18f)
                ballDiscColors[1] = ballColor
                ballDiscColors[2] = darkenColor(ballColor, 0.06f)
                disc.colors = ballDiscColors
                disc.setStroke(maxOf(1, host.dpToPx(1)), if (light) 0x33141413 else 0x55FAF9F5)
                ripple.setColor(ColorStateList.valueOf(if (light) 0x26141413 else 0x40FAF9F5))
                ballIconView?.imageTintList = ColorStateList.valueOf(if (light) 0xFF141413.toInt() else 0xFFFAF9F5.toInt())
                ballCachedColor = ballColor
            } else {
                setBallRingHighlight(BALL_RING_ALPHA_REST)
            }
            if (halo != ballCachedHalo) {
                layer.setLayerInset(1, halo, halo, halo, halo)
                ballCachedHalo = halo
                if (!sizeChanged && !layer.bounds.isEmpty) {
                    val b = layer.bounds
                    layer.setBounds(b.left, b.top, b.right, b.bottom)
                }
                layer.invalidateSelf()
            }
        } else {
            val newRing = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor((ballColor and 0x00FFFFFF) or 0x40000000)
            }
            ballDiscColors[0] = lightenColor(ballColor, 0.18f)
            ballDiscColors[1] = ballColor
            ballDiscColors[2] = darkenColor(ballColor, 0.06f)
            val newDisc = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                ballDiscColors,
            ).apply {
                shape = GradientDrawable.OVAL
                setStroke(maxOf(1, host.dpToPx(1)), if (light) 0x33141413 else 0x55FAF9F5)
            }
            val mask = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
            val newLayer = LayerDrawable(arrayOf(newRing, newDisc)).apply { setLayerInset(1, halo, halo, halo, halo) }
            val newRipple = RippleDrawable(
                ColorStateList.valueOf(if (light) 0x26141413 else 0x40FAF9F5),
                newLayer,
                mask,
            )
            ballRingDrawable = newRing
            ballDiscDrawable = newDisc
            ballLayerDrawable = newLayer
            ballRippleDrawable = newRipple
            ballCachedColor = ballColor
            ballCachedHalo = halo
            ballCurrentRingAlpha = BALL_RING_ALPHA_REST
            ballBgView?.background = newRipple
            ballIconView?.imageTintList = ColorStateList.valueOf(if (light) 0xFF141413.toInt() else 0xFFFAF9F5.toInt())
        }

        if (sizeChanged) {
            ballSnapAnimator?.cancel()
            ballSnapAnimator = null
            ballCachedSize = size
            ballHubContainer?.let { hub ->
                val hubLp = (hub.layoutParams as? FrameLayout.LayoutParams)
                    ?: FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.START)
                hubLp.width = size
                hubLp.height = size
                hub.layoutParams = hubLp
            }
            ballBgView?.let { bg ->
                val bgLp = (bg.layoutParams as? FrameLayout.LayoutParams)
                    ?: FrameLayout.LayoutParams(ballSize, ballSize, Gravity.CENTER)
                bgLp.width = ballSize
                bgLp.height = ballSize
                bg.layoutParams = bgLp
            }
            ballIconView?.let { icon ->
                val iconPadding = (ballSize * 0.04f).roundToInt()
                icon.setPadding(iconPadding, iconPadding, iconPadding, iconPadding)
                val iconSize = (ballSize * 0.48f).roundToInt()
                val iconLp = (icon.layoutParams as? FrameLayout.LayoutParams)
                    ?: FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
                iconLp.width = iconSize
                iconLp.height = iconSize
                icon.layoutParams = iconLp
            }
            if (lp.width != size || lp.height != size) {
                val oldX = lp.x
                val oldY = lp.y
                lp.width = size
                lp.height = size
                val clampedX = clampCoordToScreen(lp.x, size, host.screenW)
                val clampedY = clampCoordToScreen(lp.y, size, host.screenH)
                lp.x = clampedX
                lp.y = clampedY
                if (clampedX != oldX || clampedY != oldY) {
                    host.setBallPos(host.isLandscape(), clampedX, clampedY)
                }
                ballAnchorX = clampedX
                ballAnchorY = clampedY
                host.markPanelLayoutDirty()
                host.scheduleLayoutFlush()
            }
            dot.requestLayout()
        }
        dot.invalidate()
    }

    fun keepInBounds() {
        val lp = host.panelParams ?: return
        if (ballView == null || !host.isPanelThisBall) return
        val size = currentFrameSizePx()
        val position = clampFloatingBallPosition(lp.x, lp.y, size, host.screenW, host.screenH)
        val movedPos = lp.x != position.x || lp.y != position.y
        lp.x = position.x
        lp.y = position.y
        host.setBallPos(host.isLandscape(), position.x, position.y)
        ballAnchorX = position.x
        ballAnchorY = position.y
        if (movedPos) {
            updateBallWindowLayoutNow(lp)
        }
    }

    // ───────────────────────── 环形菜单视觉协同 ─────────────────────────

    fun resolveBoundOriginPx(outOrigin: FloatArray): Int {
        val ballFrameSize = currentFrameSizePx()
        val safeAnchorX = clampCoordToScreen(ballAnchorX, ballFrameSize, host.screenW)
        val safeAnchorY = clampCoordToScreen(ballAnchorY, ballFrameSize, host.screenH)
        ballAnchorX = safeAnchorX
        ballAnchorY = safeAnchorY
        outOrigin[0] = safeAnchorX + ballFrameSize * 0.5f
        outOrigin[1] = safeAnchorY + ballFrameSize * 0.5f
        return ballFrameSize
    }

    fun onRadialBoundOpen(dragSession: Boolean) {
        val boundBallDot = ballView ?: return
        setBallRingHighlight(if (dragSession) BALL_RING_ALPHA_STAGE2 else BALL_RING_ALPHA_STAGE1)
        setBallIconRes(R.drawable.ic_lu_plus)
        if (ValueAnimator.areAnimatorsEnabled()) {
            boundBallDot.animate().cancel()
            boundBallDot.animate().alpha(1f).setDuration(130L).start()

            ballBgView?.let { bg ->
                bg.animate().cancel()
                bg.animate()
                    .rotation(0f)
                    .scaleX(1.07f)
                    .scaleY(1.07f)
                    .setDuration(90L)
                    .withEndAction {
                        bg.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                    }
                    .start()
            }
            ballIconView?.let { iv ->
                iv.animate().cancel()
                iv.rotation = 0f
                iv.translationX = 0f
                iv.translationY = 0f
                iv.alpha = 1f
                iv.animate()
                    .rotation(45f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(165L)
                    .setInterpolator(OVERSHOOT_130)
                    .start()
            }
        } else {
            boundBallDot.alpha = 1f
            ballBgView?.rotation = 0f
            ballBgView?.scaleX = 1f
            ballBgView?.scaleY = 1f
            ballIconView?.rotation = 45f
            ballIconView?.translationX = 0f
            ballIconView?.translationY = 0f
            ballIconView?.scaleX = 1f
            ballIconView?.scaleY = 1f
            ballIconView?.alpha = 1f
        }
    }

    fun onRadialBoundRestore(animated: Boolean) {
        host.clearBallHubPull()
        val dot = ballView ?: return
        if (animated && ValueAnimator.areAnimatorsEnabled()) {
            setBallRingHighlight(BALL_RING_ALPHA_REST)
            ballHubContainer?.let { hub ->
                hub.animate().cancel()
                hub.animate()
                    .translationX(0f)
                    .translationY(0f)
                    .setDuration(160L)
                    .setInterpolator(TRANSITION_INTERPOLATOR)
                    .start()
            }
            ballBgView?.let { bg ->
                bg.isPressed = false
                bg.animate().cancel()
                bg.animate()
                    .rotation(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(180L)
                    .setInterpolator(OVERSHOOT_125)
                    .start()
            }
            ballIconView?.let { iv ->
                iv.animate().cancel()
                iv.animate()
                    .rotation(0f)
                    .translationX(0f)
                    .translationY(0f)
                    .scaleX(0.72f)
                    .scaleY(0.72f)
                    .alpha(0.35f)
                    .setDuration(95L)
                    .setInterpolator(TRANSITION_INTERPOLATOR)
                    .withEndAction {
                        if (!host.isRadialBoundToBall) {
                            setBallIconRes(R.drawable.ic_lu_touchpad)
                            iv.animate().cancel()
                            iv.animate()
                                .scaleX(1f)
                                .scaleY(1f)
                                .alpha(1f)
                                .setDuration(120L)
                                .setInterpolator(OVERSHOOT_125)
                                .start()
                        }
                    }
                    .start()
            }
            dot.animate().cancel()
            dot.animate()
                .alpha(restingAlpha())
                .setDuration(BALL_RADIAL_DISMISS_DURATION_MS)
                .setInterpolator(TRANSITION_INTERPOLATOR)
                .start()
        } else {
            ballHubContainer?.let { hub ->
                hub.animate().cancel()
                hub.translationX = 0f
                hub.translationY = 0f
            }
            ballBgView?.isPressed = false
            ballIconView?.alpha = 1f
            dot.animate().cancel()
            dot.alpha = restingAlpha()
            resetDeformation(animated = false)
        }
    }

    fun onRadialBoundTransitionToTapMode() {
        setBallRingHighlight(BALL_RING_ALPHA_STAGE1)
        ballHubContainer?.animate()?.cancel()
        ballHubContainer?.animate()?.translationX(0f)?.translationY(0f)?.setDuration(120L)?.start()
        ballBgView?.animate()?.cancel()
        ballBgView?.animate()?.rotation(0f)?.scaleX(1f)?.scaleY(1f)?.setDuration(120L)?.start()
    }

    fun onRadialBoundHubPressChanged(pressed: Boolean) {
        if (pressed) {
            ballBgView?.isPressed = true
            if (ValueAnimator.areAnimatorsEnabled()) {
                ballBgView?.animate()?.cancel()
                ballBgView?.animate()?.scaleX(0.94f)?.scaleY(0.94f)?.setDuration(80L)?.start()
            }
        } else {
            ballBgView?.isPressed = false
            ballBgView?.animate()?.cancel()
            ballBgView?.scaleX = 1f
            ballBgView?.scaleY = 1f
        }
    }

    fun onRadialBoundHubDragStart() {
        setBallRingHighlight(BALL_RING_ALPHA_STAGE2)
    }

    fun onRadialBoundHubDragEnd(animated: Boolean) {
        host.clearBallHubPull()
        ballBgView?.isPressed = false
        if (animated && ValueAnimator.areAnimatorsEnabled()) {
            ballBgView?.animate()?.cancel()
            ballBgView?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(100L)?.start()
            ballHubContainer?.animate()?.cancel()
            ballHubContainer?.animate()?.translationX(0f)?.translationY(0f)?.setDuration(120L)?.start()
        } else {
            ballBgView?.scaleX = 1f
            ballBgView?.scaleY = 1f
            ballHubContainer?.translationX = 0f
            ballHubContainer?.translationY = 0f
        }
    }

    fun onRadialBoundHubDragCancel(wasDragged: Boolean) {
        host.clearBallHubPull()
        ballBgView?.isPressed = false
        ballBgView?.scaleX = 1f
        ballBgView?.scaleY = 1f
        ballHubContainer?.translationX = 0f
        ballHubContainer?.translationY = 0f
        if (wasDragged) {
            setBallRingHighlight(BALL_RING_ALPHA_STAGE1)
        }
    }

    fun onRadialNonDragSessionOpened() {
        ballTouchDown = false
        ballLongPressTriggered = false
        ballHeavyPressArmed = false
        ballHeavyPressCancelled = false
    }

    // ───────────────────────── 形变、拖拽与长滑持续触发 ─────────────────────────

    private fun enterDragMode(startRawX: Float, startRawY: Float) {
        hintPill.hide(animated = true, durationMs = 100L)
        isDraggingBall = true
        ballDragHoverSettled = true
        ballDragVelocityX = 0f
        ballDragVelocityY = 0f
        ballDragCurrentRotation = 0f
        ballDragLastTimeNs = 0L
        lastDragRawX = startRawX
        lastDragRawY = startRawY
        setBallIconRes(R.drawable.ic_lu_touchpad)
        setBallRingHighlight(BALL_RING_ALPHA_STAGE2)
        ballBgView?.animate()?.cancel()
        ballIconView?.animate()?.cancel()
        ballBgView?.animate()
            ?.rotation(0f)
            ?.scaleX(1.18f)
            ?.scaleY(1.18f)
            ?.setDuration(180L)
            ?.setInterpolator(OVERSHOOT_130)
            ?.start()
        ballIconView?.animate()
            ?.translationX(0f)
            ?.translationY(0f)
            ?.scaleX(1.10f)
            ?.scaleY(1.10f)
            ?.setDuration(180L)
            ?.start()
    }

    /**
     * 进入 LONG 阶段后启动持续触发：立即执行第 1 次（调用方已震动 latch），随后经缓冲延迟进入稳定节奏。
     * 若进入的是不可重复的 LONG 方向，则清除先前方向遗留的已触发标记，保证抬手时正常执行该方向的长滑动作。
     */
    private fun startLongSwipeRepeatIfEnabled(dir: SwipeDirection, longAct: PadAction) {
        handler.removeCallbacks(ballLongSwipeRepeatRunnable)
        if (hotPrefs.isBallLongSwipeRepeatEffective(dir, longAct)) {
            ballLongSwipeRepeatFired = true
            host.performAction(longAct, withHaptic = false)
            val intervalMs = resolveBallLongSwipeRepeatIntervalMs(hotPrefs.ballLongSwipeRepeatIntervalMs)
            handler.postDelayed(ballLongSwipeRepeatRunnable, resolveBallLongSwipeRepeatInitialDelayMs(intervalMs))
        } else {
            ballLongSwipeRepeatFired = false
        }
    }

    private fun applyDeformation(dx: Float, dy: Float, maxOffset: Float) {
        if (ballSwipePopAnimating) {
            ballSwipePopAnimating = false
            ballBgView?.animate()?.cancel()
            ballIconView?.animate()?.cancel()
        }
        computeBallDeformationInto(ballDeformOut, dx, dy, maxOffset)
        val boost = ballLongSwipeScaleBoost
        ballBgView?.rotation = ballDeformOut[2]
        ballBgView?.scaleX = ballDeformOut[0] * boost
        ballBgView?.scaleY = ballDeformOut[1] * boost
        ballIconView?.translationX = ballDeformOut[3]
        ballIconView?.translationY = ballDeformOut[4]
        ballIconView?.scaleX = boost
        ballIconView?.scaleY = boost
    }

    fun resetDeformation(animated: Boolean = true, duration: Long = 220L) {
        ballLongSwipeScaleBoost = 1f
        ballSwipePopAnimating = false
        if (!host.isRadialBoundToBall) {
            setBallIconRes(R.drawable.ic_lu_touchpad)
            setBallRingHighlight(BALL_RING_ALPHA_REST)
        }
        if (animated) {
            val bg = ballBgView
            val iv = ballIconView
            if (bg != null) {
                val bgAtRest = bg.rotation == 0f && bg.scaleX == 1f && bg.scaleY == 1f && bg.alpha == 1f
                bg.animate().cancel()
                if (!bgAtRest) {
                    bg.animate()
                        .rotation(0f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .alpha(1f)
                        .setDuration(duration)
                        .setInterpolator(OVERSHOOT_140)
                        .start()
                }
            }
            if (iv != null) {
                val ivAtRest = iv.rotation == 0f &&
                    iv.translationX == 0f &&
                    iv.translationY == 0f &&
                    iv.scaleX == 1f &&
                    iv.scaleY == 1f &&
                    iv.alpha == 1f
                iv.animate().cancel()
                if (!ivAtRest) {
                    iv.animate()
                        .rotation(0f)
                        .translationX(0f)
                        .translationY(0f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .alpha(1f)
                        .setDuration(duration)
                        .setInterpolator(OVERSHOOT_140)
                        .start()
                }
            }
        } else {
            ballBgView?.animate()?.cancel()
            ballIconView?.animate()?.cancel()
            ballBgView?.rotation = 0f
            ballBgView?.scaleX = 1f
            ballBgView?.scaleY = 1f
            ballBgView?.alpha = 1f
            ballIconView?.rotation = 0f
            ballIconView?.translationX = 0f
            ballIconView?.translationY = 0f
            ballIconView?.scaleX = 1f
            ballIconView?.scaleY = 1f
            ballIconView?.alpha = 1f
        }
    }

    /** 变向打断进入失活态：不突兀弹回中心，而是柔和褪去拉伸并略微收敛降亮，跟随手指直至抬手再归位。 */
    private fun enterDirectionCancelledVisual(eventTimeNs: Long) {
        val lpNow = host.panelParams
        ballCancelledOffsetX = if (lpNow != null) (lpNow.x - ballAnchorX).toFloat() else 0f
        ballCancelledOffsetY = if (lpNow != null) (lpNow.y - ballAnchorY).toFloat() else 0f
        ballCancelledLastTimeNs = eventTimeNs
        ballLongSwipeScaleBoost = 1f
        ballSwipePopAnimating = false
        ballSwipeVisualPulled = false
        lastBallSwipeDx = 0f
        lastBallSwipeDy = 0f
        setBallRingHighlight(BALL_RING_ALPHA_REST)
        setBallIconRes(R.drawable.ic_lu_touchpad)
        if (ValueAnimator.areAnimatorsEnabled()) {
            ballBgView?.let { bg ->
                bg.animate().cancel()
                bg.animate()
                    .rotation(0f)
                    .scaleX(0.92f)
                    .scaleY(0.92f)
                    .alpha(0.74f)
                    .setDuration(140L)
                    .setInterpolator(TRANSITION_INTERPOLATOR)
                    .start()
            }
            ballIconView?.let { iv ->
                iv.animate().cancel()
                iv.animate()
                    .rotation(0f)
                    .translationX(0f)
                    .translationY(0f)
                    .scaleX(0.90f)
                    .scaleY(0.90f)
                    .alpha(0.68f)
                    .setDuration(140L)
                    .setInterpolator(TRANSITION_INTERPOLATOR)
                    .start()
            }
        } else {
            ballBgView?.apply {
                animate().cancel()
                rotation = 0f
                scaleX = 0.92f
                scaleY = 0.92f
                alpha = 0.74f
            }
            ballIconView?.apply {
                animate().cancel()
                rotation = 0f
                translationX = 0f
                translationY = 0f
                scaleX = 0.90f
                scaleY = 0.90f
                alpha = 0.68f
            }
        }
    }

    /** 变向取消后的柔顺微跟手：按时间常数 EMA 平滑过渡至低张力圆形阻尼范围，彻底消除瞬跳与未松手抢弹回。 */
    private fun updateCancelledSwipeVisualFollow(dx: Float, dy: Float, eventTimeNs: Long) {
        val size = currentFrameSizePx()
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
        val cx = clampCoordToScreen((ballAnchorX + ballCancelledOffsetX).roundToInt(), size, host.screenW)
        val cy = clampCoordToScreen((ballAnchorY + ballCancelledOffsetY).roundToInt(), size, host.screenH)
        host.panelParams?.let { lp ->
            if (lp.x != cx || lp.y != cy) {
                lp.x = cx
                lp.y = cy
                host.markPanelLayoutDirty()
                host.scheduleLayoutFlush()
            }
        }
    }

    private fun snapBackToAnchor(onComplete: (() -> Unit)? = null) {
        ballSnapAnimator?.cancel()
        val lp = host.panelParams ?: return
        val startX = lp.x
        val startY = lp.y
        val targetX = ballAnchorX
        val targetY = ballAnchorY

        if (!host.isRadialBoundToBall) {
            resetDeformation(animated = ValueAnimator.areAnimatorsEnabled(), duration = 220L)
        }

        if (startX == targetX && startY == targetY) {
            onComplete?.invoke()
            return
        }

        if (!ValueAnimator.areAnimatorsEnabled()) {
            lp.x = targetX
            lp.y = targetY
            host.clearPanelLayoutDirty()
            updateBallWindowLayoutNow(lp)
            onComplete?.invoke()
            return
        }

        val size = currentFrameSizePx()
        var cancelled = false
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200L
            interpolator = OVERSHOOT_125
            addUpdateListener { va ->
                if (cancelled) return@addUpdateListener
                val frac = (va.animatedValue as? Float) ?: va.animatedFraction
                val p = host.panelParams ?: return@addUpdateListener
                val curX = (startX + (targetX - startX) * frac).roundToInt()
                val curY = (startY + (targetY - startY) * frac).roundToInt()
                val cx = clampCoordToScreen(curX, size, host.screenW)
                val cy = clampCoordToScreen(curY, size, host.screenH)
                if (p.x != cx || p.y != cy) {
                    p.x = cx
                    p.y = cy
                    host.markPanelLayoutDirty()
                    host.scheduleLayoutFlush()
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (ballSnapAnimator === animation) {
                        ballSnapAnimator = null
                    }
                    if (cancelled) return
                    val hadPending = host.consumePanelLayoutDirty()
                    val p = host.panelParams
                    if (p != null && (hadPending || p.x != targetX || p.y != targetY)) {
                        p.x = targetX
                        p.y = targetY
                        updateBallWindowLayoutNow(p)
                    }
                    onComplete?.invoke()
                }

                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                    if (ballSnapAnimator === animation) {
                        ballSnapAnimator = null
                    }
                }
            })
        }
        ballSnapAnimator = anim
        anim.start()
    }

    // ───────────────────────── 触摸状态机 ─────────────────────────

    private fun cancelTouchState() {
        handler.removeCallbacks(ballHeavyPressRunnable)
        handler.removeCallbacks(ballLongPressRunnable)
        handler.removeCallbacks(ballLongSwipeHoldRunnable)
        handler.removeCallbacks(ballLongSwipeRepeatRunnable)
        ballLongSwipeRepeatFired = false
        handler.removeCallbacks(ballSingleTapRunnable)
        host.flushPendingLayoutsNow()
        ballTouchDown = false
        ballActivePointerId = MotionEvent.INVALID_POINTER_ID
        ballView?.isPressed = false
        ballBgView?.isPressed = false
        isWaitingForBallDoubleTap = false
        ballDoubleTapArmed = false
        ballHeavyPressArmed = false
        ballHeavyPressCancelled = false
        ballLongSwipeScaleBoost = 1f
        ballSwipePopAnimating = false
        ballCancelledOffsetX = 0f
        ballCancelledOffsetY = 0f
        ballCancelledLastTimeNs = 0L
        ballSwipeTracker.reset()
        hintPill.hide(animated = true, durationMs = 120L)
        host.dismissRadial(immediate = true)
        resetDeformation(animated = true, duration = 180L)
        if (isDraggingBall) {
            isDraggingBall = false
            ballDragLastTimeNs = 0L
            ballDragHoverSettled = true
            ballBgView?.animate()?.cancel()
            ballIconView?.animate()?.cancel()
            ballBgView?.animate()?.rotation(0f)?.scaleX(1f)?.scaleY(1f)?.setDuration(180)?.start()
            ballIconView?.animate()?.rotation(0f)?.translationX(0f)?.translationY(0f)?.scaleX(1f)?.scaleY(1f)?.setDuration(180)?.start()
            keepInBounds()
        } else {
            snapBackToAnchor()
        }
        ballLongPressTriggered = false
        ballMoved = false
    }

    /**
     * 关闭悬浮球手势时的极简模式：
     * - 点击悬浮球直接展开触控板（0ms 延迟，无需等待双击超时）；
     * - 拖动悬浮球直接实时移动位置（无需长按触发，无阻尼手势判定与误触发）。
     */
    private fun handleSimpleTouch(v: View, e: MotionEvent): Boolean {
        val slop = resolveBallTapSlopPx(host.scaledTouchSlopPx, host.dpToPx(10).toFloat())
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                ballTouchDown = true
                ballActivePointerId = e.getPointerId(0)
                ballSnapAnimator?.cancel()
                ballSnapAnimator = null
                resetDeformation(animated = false)
                ballMoved = false
                ballFromX = e.rawX
                ballFromY = e.rawY
                val land = host.isLandscape()
                ballDragStartX = host.panelParams?.x ?: host.getBallX(land).coerceAtLeast(0)
                ballDragStartY = host.panelParams?.y ?: host.getBallY(land).coerceAtLeast(0)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!ballTouchDown) return true
                val ptrIdx = if (ballActivePointerId != MotionEvent.INVALID_POINTER_ID) {
                    e.findPointerIndex(ballActivePointerId)
                } else {
                    0
                }
                if (ptrIdx < 0) return true
                val dx = eventRawX(e, ptrIdx) - ballFromX
                val dy = eventRawY(e, ptrIdx) - ballFromY
                if (!ballMoved && hypot(dx, dy) >= slop) {
                    ballMoved = true
                }
                if (ballMoved) {
                    val size = currentFrameSizePx()
                    val cx = clampCoordToScreen(ballDragStartX + dx.roundToInt(), size, host.screenW)
                    val cy = clampCoordToScreen(ballDragStartY + dy.roundToInt(), size, host.screenH)
                    host.panelParams?.let { lp ->
                        if (lp.x != cx || lp.y != cy) {
                            lp.x = cx
                            lp.y = cy
                            host.markPanelLayoutDirty()
                            host.scheduleLayoutFlush()
                        }
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (ballTouchDown && e.getPointerId(e.actionIndex) == ballActivePointerId) {
                    ballTouchDown = false
                    ballActivePointerId = MotionEvent.INVALID_POINTER_ID
                    v.isPressed = false
                    ballBgView?.isPressed = false
                    host.flushPendingLayoutsNow()
                    if (!ballMoved) {
                        v.performClick()
                        host.haptic(v)
                        host.performAction(PadAction.MINIMIZE, withHaptic = false)
                    } else {
                        keepInBounds()
                    }
                    ballMoved = false
                    host.flushCancelledTapsIfIdle()
                    host.flushPendingBoundsRebuild()
                }
            }
            MotionEvent.ACTION_UP -> {
                val wasDown = ballTouchDown
                ballTouchDown = false
                ballActivePointerId = MotionEvent.INVALID_POINTER_ID
                host.flushPendingLayoutsNow()
                if (wasDown) {
                    if (!ballMoved) {
                        v.performClick()
                        host.haptic(v)
                        host.performAction(PadAction.MINIMIZE, withHaptic = false)
                    } else {
                        keepInBounds()
                    }
                }
                ballMoved = false
                host.flushCancelledTapsIfIdle()
                host.flushPendingBoundsRebuild()
            }
            MotionEvent.ACTION_CANCEL -> {
                ballTouchDown = false
                ballActivePointerId = MotionEvent.INVALID_POINTER_ID
                ballMoved = false
                host.flushPendingLayoutsNow()
                keepInBounds()
                host.flushCancelledTapsIfIdle()
                host.flushPendingBoundsRebuild()
            }
        }
        return true
    }

    private fun finishTouchUp(v: View, e: MotionEvent, releaseRawX: Float, releaseRawY: Float) {
        handler.removeCallbacks(ballHeavyPressRunnable)
        handler.removeCallbacks(ballLongPressRunnable)
        handler.removeCallbacks(ballLongSwipeHoldRunnable)
        handler.removeCallbacks(ballLongSwipeRepeatRunnable)
        val repeatFiredBeforeRelease = ballLongSwipeRepeatFired
        ballLongSwipeRepeatFired = false
        val wasDown = ballTouchDown
        ballTouchDown = false
        ballActivePointerId = MotionEvent.INVALID_POINTER_ID
        host.flushPendingLayoutsNow()
        if (hintPill.currentStage != BallHintPillController.STAGE_CANCELLED) {
            hintPill.hide(animated = true, durationMs = 120L)
        }
        if (!wasDown) {
            ballHeavyPressArmed = false
            ballHeavyPressCancelled = false
            ballDoubleTapArmed = false
            if (!host.isRadialBoundToBall) {
                setBallIconRes(R.drawable.ic_lu_touchpad)
                setBallRingHighlight(BALL_RING_ALPHA_REST)
            }
            host.flushCancelledTapsIfIdle()
            host.flushPendingBoundsRebuild()
            return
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
                    ballSwipePopAnimating = false
                },
                onResetUnboundBall = {
                    resetDeformation(animated = true, duration = 180L)
                    setBallRingHighlight(BALL_RING_ALPHA_REST)
                    setBallIconRes(R.drawable.ic_lu_touchpad)
                    snapBackToAnchor()
                },
            )
        ) {
            host.flushCancelledTapsIfIdle()
            host.flushPendingBoundsRebuild()
            return
        }
        val dx = releaseRawX - ballFromX
        val dy = releaseRawY - ballFromY
        val lockedDir = ballSwipeTracker.activeDirection
        val effectiveDist = resolveBallEffectiveSwipeDistPx(dx, dy, lockedDir, hotPrefs.ballSwipeTrackMode)
        val swipeThreshold = ballSwipeTracker.swipeThresholdPx

        if (isDraggingBall) {
            isDraggingBall = false
            ballLongPressTriggered = false
            ballHeavyPressArmed = false
            ballHeavyPressCancelled = false
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            ballLongSwipeScaleBoost = 1f
            ballSwipePopAnimating = false
            ballDragLastTimeNs = 0L
            ballDragHoverSettled = true
            setBallIconRes(R.drawable.ic_lu_touchpad)
            setBallRingHighlight(BALL_RING_ALPHA_REST)
            ballBgView?.animate()?.cancel()
            ballIconView?.animate()?.cancel()
            ballBgView?.animate()
                ?.rotation(0f)
                ?.scaleX(1f)
                ?.scaleY(1f)
                ?.setDuration(220)
                ?.setInterpolator(OVERSHOOT_135)
                ?.start()
            ballIconView?.animate()
                ?.translationX(0f)
                ?.translationY(0f)
                ?.scaleX(1f)
                ?.scaleY(1f)
                ?.setDuration(200)
                ?.start()
            keepInBounds()
        } else if (ballLongPressTriggered) {
            ballLongPressTriggered = false
            ballHeavyPressArmed = false
            ballHeavyPressCancelled = false
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            snapBackToAnchor()
        } else if (ballHeavyPressCancelled) {
            ballHeavyPressCancelled = false
            ballHeavyPressArmed = false
            handler.removeCallbacks(ballSingleTapRunnable)
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            snapBackToAnchor()
        } else if (ballHeavyPressArmed) {
            ballHeavyPressArmed = false
            handler.removeCallbacks(ballSingleTapRunnable)
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            val act = hotPrefs.ballActionHeavyPress
            snapBackToAnchor()
            if (act != PadAction.NONE && act != PadAction.MOVE_BALL) {
                if (act != PadAction.DRAG_LOCK) host.hapticRelease(ballView)
                host.performAction(act, withHaptic = false)
            }
        } else if (ballSwipeTracker.isCancelled) {
            // 用户拖回中心或滑向其他方向打断手势：不触发滑动动作，也不触发点击，平滑复位
            handler.removeCallbacks(ballSingleTapRunnable)
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            ballSwipeTracker.reset()
            snapBackToAnchor()
        } else if (ballSwipeTracker.stage == BallSwipeStage.LONG) {
            handler.removeCallbacks(ballSingleTapRunnable)
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            val dir = lockedDir ?: resolveBallSwipeDirection(
                dx = dx,
                dy = dy,
                diagonalEnabled = hotPrefs.ballDiagonalSwipesEnabled,
                trackMode = hotPrefs.ballSwipeTrackMode,
                smartSectorsEnabled = hotPrefs.ballSwipeSmartSectors,
                activeDirectionMask = hotPrefs.ballActiveDirectionMask,
                cardinalSectorDeg = hotPrefs.ballSwipeCardinalSectorDeg,
                currentLockedOrActiveDir = null,
            )
            val longAct = hotPrefs.resolveBallLongSwipeAction(dir)
            ballSwipeTracker.reset()
            snapBackToAnchor()
            if (shouldSuppressBallReleaseActionAfterRepeat(repeatFiredBeforeRelease)) {
                // 持续触发会话已执行过动作：抬手不再补发，避免重复
            } else if (longAct != PadAction.NONE) {
                if (longAct != PadAction.DRAG_LOCK) host.hapticRelease(ballView)
                host.performAction(longAct, withHaptic = false)
            }
        } else if (ballSwipeTracker.hasArmedSwipe || effectiveDist >= swipeThreshold) {
            handler.removeCallbacks(ballSingleTapRunnable)
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false

            if (shouldSuppressBallReleaseActionAfterRepeat(repeatFiredBeforeRelease)) {
                // 持续触发后抬手时手指微回拉回 SHORT：不得误触短滑或补发长滑
                ballSwipeTracker.reset()
                snapBackToAnchor()
                host.flushCancelledTapsIfIdle()
                host.flushPendingBoundsRebuild()
                return
            }
            val dir = lockedDir ?: resolveBallSwipeDirection(
                dx = dx,
                dy = dy,
                diagonalEnabled = hotPrefs.ballDiagonalSwipesEnabled,
                trackMode = hotPrefs.ballSwipeTrackMode,
                smartSectorsEnabled = hotPrefs.ballSwipeSmartSectors,
                activeDirectionMask = hotPrefs.ballActiveDirectionMask,
                cardinalSectorDeg = hotPrefs.ballSwipeCardinalSectorDeg,
                currentLockedOrActiveDir = null,
            )
            val longAct = hotPrefs.resolveBallLongSwipeAction(dir)
            val promoteLong = shouldPromoteBallSwipeToLongOnRelease(
                mode = hotPrefs.ballLongSwipeMode,
                hasLongAction = longAct != PadAction.NONE,
                distPx = effectiveDist,
                longThresholdPx = ballSwipeTracker.longThresholdFor(dir),
            )
            val act = if (promoteLong) longAct else hotPrefs.resolveBallShortSwipeAction(dir)
            ballSwipeTracker.reset()
            snapBackToAnchor()
            if (act != PadAction.NONE) {
                if (act != PadAction.DRAG_LOCK) {
                    if (promoteLong) host.hapticLatch(ballView) else host.haptic(ballView)
                }
                host.performAction(act, withHaptic = false)
            }
        } else if (
            shouldTreatBallReleaseAsDoubleTap(
                doubleTapArmed = ballDoubleTapArmed,
                hasArmedSwipe = ballSwipeTracker.hasArmedSwipe,
                isCancelledByReturn = ballSwipeTracker.isCancelled,
                distPx = effectiveDist,
                swipeThresholdPx = swipeThreshold,
            )
        ) {
            // 第二次点击抬起（已锁定双击且未达到滑动阈值）：立即震动并触发双击动作
            ballDoubleTapArmed = false
            handler.removeCallbacks(ballSingleTapRunnable)
            isWaitingForBallDoubleTap = false
            v.performClick()
            snapBackToAnchor()
            val doubleAction = hotPrefs.ballActionDoubleTap
            if (doubleAction != PadAction.NONE) {
                if (doubleAction != PadAction.DRAG_LOCK) host.haptic(ballView)
                host.performAction(doubleAction, withHaptic = false)
            }
        } else if (
            shouldTreatBallReleaseAsSingleTap(
                hasArmedSwipe = ballSwipeTracker.hasArmedSwipe,
                isCancelledByReturn = ballSwipeTracker.isCancelled,
                distPx = effectiveDist,
                swipeThresholdPx = swipeThreshold,
            )
        ) {
            ballDoubleTapArmed = false
            v.performClick()
            snapBackToAnchor()
            val doubleAction = hotPrefs.ballActionDoubleTap
            val singleAction = hotPrefs.ballActionSingleTap
            if (doubleAction == PadAction.NONE) {
                // 未开启双击功能：单击完全零延迟，立即震动并触发动作
                if (singleAction != PadAction.NONE) {
                    if (singleAction != PadAction.DRAG_LOCK) host.haptic(ballView)
                    host.performAction(singleAction, withHaptic = false)
                }
            } else {
                // 第一次点击抬起：仅在绑定单击动作时立即震动（消除感知延迟），并按是否绑定单击使用最优双击窗口
                if (singleAction != PadAction.NONE) {
                    host.haptic(ballView)
                }
                val timeoutMs = resolveBallDoubleTapTimeoutMs(singleAction)
                lastBallTapTime = e.eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
                isWaitingForBallDoubleTap = true
                handler.removeCallbacks(ballSingleTapRunnable)
                handler.postDelayed(ballSingleTapRunnable, timeoutMs)
            }
        } else {
            // 兜底：平滑复位
            ballDoubleTapArmed = false
            handler.removeCallbacks(ballSingleTapRunnable)
            isWaitingForBallDoubleTap = false
            snapBackToAnchor()
        }
        host.flushCancelledTapsIfIdle()
        host.flushPendingBoundsRebuild()
    }

    private fun handleTouch(v: View, e: MotionEvent): Boolean {
        if (host.isPassThroughActive) {
            when (e.actionMasked) {
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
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
                }
                MotionEvent.ACTION_MOVE -> {
                    if (ballTouchDown) return true
                }
            }
            return false
        }
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            host.syncScreenBoundsIfChanged(rebuildNow = false)
        }
        if (!hotPrefs.ballGesturesEnabled) {
            return handleSimpleTouch(v, e)
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                ballTouchDown = true
                ballActivePointerId = e.getPointerId(0)
                handler.removeCallbacks(ballHeavyPressRunnable)
                handler.removeCallbacks(ballLongPressRunnable)
                handler.removeCallbacks(ballLongSwipeHoldRunnable)
                handler.removeCallbacks(ballLongSwipeRepeatRunnable)
                ballLongSwipeRepeatFired = false
                ballSnapAnimator?.cancel()
                ballSnapAnimator = null
                ballHeavyPressArmed = false
                ballHeavyPressCancelled = false
                ballLongSwipeScaleBoost = 1f
                ballSwipePopAnimating = false
                ballSwipeVisualPulled = false
                ballCancelledOffsetX = 0f
                ballCancelledOffsetY = 0f
                ballCancelledLastTimeNs = 0L
                lastBallSwipeDx = 0f
                lastBallSwipeDy = 0f
                hintPill.hide(animated = false)
                resetDeformation(animated = false)
                if (!host.isRadialBoundToBall) {
                    setBallIconRes(R.drawable.ic_lu_touchpad)
                }
                val lpNow = host.panelParams
                if (ballAnchorX == 0 && ballAnchorY == 0 && ((lpNow?.x ?: 0) != 0 || (lpNow?.y ?: 0) != 0)) {
                    val land = host.isLandscape()
                    ballAnchorX = lpNow?.x ?: host.getBallX(land).coerceAtLeast(0)
                    ballAnchorY = lpNow?.y ?: host.getBallY(land).coerceAtLeast(0)
                }
                lpNow?.let { lp ->
                    if (lp.x != ballAnchorX || lp.y != ballAnchorY) {
                        lp.x = ballAnchorX
                        lp.y = ballAnchorY
                        updateBallWindowLayoutNow(lp)
                    }
                }

                val density = host.density
                val ballSize = currentFrameSizePx()
                val swipeThreshold = maxOf(16f * density, ballSize * 0.4f)
                val cancelThreshold = resolveBallCancelThreshold(swipeThreshold, 8f * density)
                val minGapPx = BALL_LONG_SWIPE_MIN_GAP_DP * density
                val longUpPx = resolveBallLongSwipeThresholdPx(swipeThreshold, hotPrefs.ballLongSwipeDistanceDpUp * density, minGapPx)
                val retractUpPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longUpPx)
                val longDownPx = resolveBallLongSwipeThresholdPx(swipeThreshold, hotPrefs.ballLongSwipeDistanceDpDown * density, minGapPx)
                val retractDownPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longDownPx)
                val longLeftPx = resolveBallLongSwipeThresholdPx(swipeThreshold, hotPrefs.ballLongSwipeDistanceDpLeft * density, minGapPx)
                val retractLeftPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longLeftPx)
                val longRightPx = resolveBallLongSwipeThresholdPx(swipeThreshold, hotPrefs.ballLongSwipeDistanceDpRight * density, minGapPx)
                val retractRightPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longRightPx)
                val longUpLeftPx = resolveBallLongSwipeThresholdPx(swipeThreshold, hotPrefs.ballLongSwipeDistanceDpUpLeft * density, minGapPx)
                val retractUpLeftPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longUpLeftPx)
                val longUpRightPx = resolveBallLongSwipeThresholdPx(swipeThreshold, hotPrefs.ballLongSwipeDistanceDpUpRight * density, minGapPx)
                val retractUpRightPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longUpRightPx)
                val longDownLeftPx = resolveBallLongSwipeThresholdPx(swipeThreshold, hotPrefs.ballLongSwipeDistanceDpDownLeft * density, minGapPx)
                val retractDownLeftPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longDownLeftPx)
                val longDownRightPx = resolveBallLongSwipeThresholdPx(swipeThreshold, hotPrefs.ballLongSwipeDistanceDpDownRight * density, minGapPx)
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

                isDraggingBall = false
                ballDragHoverSettled = true
                ballLongPressTriggered = false
                ballMoved = false
                ballFromX = e.rawX
                ballFromY = e.rawY
                lastDragRawX = e.rawX
                lastDragRawY = e.rawY
                ballDragLastTimeNs = 0L
                ballDragVelocityX = 0f
                ballDragVelocityY = 0f
                ballDragCurrentRotation = 0f
                ballDragStartX = ballAnchorX
                ballDragStartY = ballAnchorY
                ballX = ballAnchorX
                ballY = ballAnchorY

                // 在第二次 ACTION_DOWN 就锁定双击资格并取消第一次单击超时，使用硬件事件时间戳免疫主线程调度抖动
                val downNow = e.eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
                val timeoutMs = resolveBallDoubleTapTimeoutMs(hotPrefs.ballActionSingleTap)
                ballDoubleTapArmed = isBallSecondTapDownWithinWindow(
                    isWaitingForDoubleTap = isWaitingForBallDoubleTap,
                    lastTapUpMs = lastBallTapTime,
                    secondTapDownMs = downNow,
                    timeoutMs = timeoutMs,
                    graceMs = BALL_DOUBLE_TAP_GRACE_MS,
                )
                if (isWaitingForBallDoubleTap) {
                    handler.removeCallbacks(ballSingleTapRunnable)
                    isWaitingForBallDoubleTap = false
                }
                if (shouldScheduleBallHeavyPress(hotPrefs.ballScheduledHeavyPressMs, ballDoubleTapArmed)) {
                    handler.postDelayed(ballHeavyPressRunnable, hotPrefs.ballScheduledHeavyPressMs)
                }
                if (hotPrefs.ballScheduledLongPressMs > 0L) {
                    handler.postDelayed(ballLongPressRunnable, hotPrefs.ballScheduledLongPressMs)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!ballTouchDown) return true
                val ptrIdx = if (ballActivePointerId != MotionEvent.INVALID_POINTER_ID) {
                    e.findPointerIndex(ballActivePointerId)
                } else {
                    0
                }
                if (ptrIdx < 0) return true
                val curRawX = eventRawX(e, ptrIdx)
                val curRawY = eventRawY(e, ptrIdx)
                if (host.isRadialDragSession) {
                    host.updateRadialDragHover(curRawX, curRawY)
                    return true
                }
                val dx = curRawX - ballFromX
                val dy = curRawY - ballFromY
                lastBallSwipeDx = dx
                lastBallSwipeDy = dy
                val dist = hypot(dx, dy)
                val density = host.density
                val rawSlop = resolveBallTapSlopPx(host.scaledTouchSlopPx, 10f * density)
                val swipeThreshold = ballSwipeTracker.swipeThresholdPx
                val slop = resolveBallEffectiveSlopPx(rawSlop, swipeThreshold)

                if (isDraggingBall) {
                    val size = currentFrameSizePx()
                    val cx = clampCoordToScreen(ballDragStartX + dx.roundToInt(), size, host.screenW)
                    val cy = clampCoordToScreen(ballDragStartY + dy.roundToInt(), size, host.screenH)
                    host.panelParams?.let { lp ->
                        if (lp.x != cx || lp.y != cy) {
                            lp.x = cx
                            lp.y = cy
                            host.markPanelLayoutDirty()
                            host.scheduleLayoutFlush()
                        }
                    }

                    // 长按移动动效：使用硬件事件时间戳 + 首包播种 + <1.5ms 粘包位移累积 + 时间常数 EMA，
                    // 保证 60/90/120/144/165/240Hz 显示刷新与高触控采样率下手感完全一致、无首帧跳变尖峰
                    val eventTimeNs = motionEventTimeNs(e)
                    if (ballDragLastTimeNs == 0L) {
                        ballDragLastTimeNs = eventTimeNs
                        lastDragRawX = curRawX
                        lastDragRawY = curRawY
                    } else {
                        val rawDtNs = eventTimeNs - ballDragLastTimeNs
                        if (rawDtNs >= 1_500_000L) {
                            val dt = (rawDtNs / 1_000_000_000f).coerceIn(0.0015f, 0.100f)
                            val stepDx = curRawX - lastDragRawX
                            val stepDy = curRawY - lastDragRawY
                            lastDragRawX = curRawX
                            lastDragRawY = curRawY
                            ballDragLastTimeNs = eventTimeNs

                            val rawVx = stepDx / dt
                            val rawVy = stepDy / dt
                            val velAlpha = computeVrrEmaAlpha(dt, 0.032f)
                            ballDragVelocityX += (rawVx - ballDragVelocityX) * velAlpha
                            ballDragVelocityY += (rawVy - ballDragVelocityY) * velAlpha

                            val speed = hypot(ballDragVelocityX, ballDragVelocityY)
                            if (speed > 30f * density) {
                                if (ballDragHoverSettled) {
                                    ballDragHoverSettled = false
                                    ballBgView?.animate()?.cancel()
                                    ballIconView?.animate()?.cancel()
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
                                ballBgView?.rotation = ballDragCurrentRotation
                                ballBgView?.scaleX = ballDeformOut[0]
                                ballBgView?.scaleY = ballDeformOut[1]
                                ballIconView?.translationX = ballDeformOut[3]
                                ballIconView?.translationY = ballDeformOut[4]
                            } else if (!ballDragHoverSettled) {
                                // 速度降至悬停或微动时仅触发一次平滑回弹至饱满圆形，避免每帧打断重启
                                ballDragHoverSettled = true
                                ballBgView?.animate()?.cancel()
                                ballBgView?.animate()?.rotation(0f)?.scaleX(1.16f)?.scaleY(1.16f)?.setDuration(120)?.start()
                                ballIconView?.animate()?.cancel()
                                ballIconView?.animate()?.translationX(0f)?.translationY(0f)?.setDuration(120)?.start()
                            }
                        }
                    }
                } else if (ballLongPressTriggered || ballHeavyPressCancelled) {
                    // 二阶非拖拽动作已触发或一阶长按已滑出取消：保持静默等待抬手
                } else if (ballSwipeTracker.isCancelledByDirectionChange) {
                    // 变向打断锁存态：柔和低张力跟手直至抬手，不再未松手抢弹回中心
                    updateCancelledSwipeVisualFollow(dx, dy, motionEventTimeNs(e))
                } else if (ballHeavyPressArmed) {
                    if (hotPrefs.ballActionHeavyPress == PadAction.MOVE_BALL) {
                        if (dist > slop) {
                            ballHeavyPressArmed = false
                            ballMoved = true
                            handler.removeCallbacks(ballLongPressRunnable)
                            enterDragMode(curRawX, curRawY)
                            val size = currentFrameSizePx()
                            val cx = clampCoordToScreen(ballDragStartX + dx.roundToInt(), size, host.screenW)
                            val cy = clampCoordToScreen(ballDragStartY + dy.roundToInt(), size, host.screenH)
                            host.panelParams?.let { lp ->
                                if (lp.x != cx || lp.y != cy) {
                                    lp.x = cx
                                    lp.y = cy
                                    host.markPanelLayoutDirty()
                                    host.scheduleLayoutFlush()
                                }
                            }
                        }
                    } else if (isBallRadialMenuAction(hotPrefs.ballActionHeavyPress)) {
                        if (dist > slop) {
                            handler.removeCallbacks(ballLongPressRunnable)
                            ballHeavyPressArmed = false
                            ballMoved = true
                            ballLongPressTriggered = true
                            hintPill.hide(animated = false)
                            val startDrag = resolveBallRadialDragStart(hotPrefs.ballRadialInteractionMode)
                            host.showRadialForAction(
                                dragSession = startDrag,
                                action = hotPrefs.ballActionHeavyPress,
                            )
                            if (startDrag) {
                                host.updateRadialDragHover(curRawX, curRawY)
                            }
                        }
                    } else {
                        val armedSlop = resolveBallArmedPressCancelSlopPx(slop, 18f * density)
                        if (dist > armedSlop) {
                            ballHeavyPressArmed = false
                            ballHeavyPressCancelled = true
                            ballMoved = true
                            handler.removeCallbacks(ballLongPressRunnable)
                            hapticCancel()
                            hintPill.showCancelled()
                            resetDeformation(animated = true, duration = 140L)
                        }
                    }
                } else {
                    if (shouldCancelBallLongPress(dist, slop) && !ballMoved) {
                        ballMoved = true
                        handler.removeCallbacks(ballHeavyPressRunnable)
                        handler.removeCallbacks(ballLongPressRunnable)
                    }

                    val size = currentFrameSizePx()
                    val lockedDir = ballSwipeTracker.activeDirection
                    val cancelOnReturn = hotPrefs.ballSwipeCancelOnReturn
                    val cancelOnOtherDir = hotPrefs.ballSwipeCancelOnOtherDirection
                    val dir = if (lockedDir != null &&
                        (cancelOnOtherDir || (!cancelOnReturn && dist <= ballSwipeTracker.cancelThresholdPx))
                    ) {
                        lockedDir
                    } else {
                        resolveBallSwipeDirection(
                            dx = dx,
                            dy = dy,
                            diagonalEnabled = hotPrefs.ballDiagonalSwipesEnabled,
                            trackMode = hotPrefs.ballSwipeTrackMode,
                            smartSectorsEnabled = hotPrefs.ballSwipeSmartSectors,
                            activeDirectionMask = hotPrefs.ballActiveDirectionMask,
                            cardinalSectorDeg = hotPrefs.ballSwipeCardinalSectorDeg,
                            currentLockedOrActiveDir = lockedDir,
                        )
                    }
                    val cancelProbeDir = if (cancelOnOtherDir && lockedDir != null) {
                        resolveBallSwipeDirection(
                            dx = dx,
                            dy = dy,
                            diagonalEnabled = hotPrefs.ballDiagonalSwipesEnabled,
                            trackMode = BallSwipeTrackMode.MAGNETIC,
                            smartSectorsEnabled = false,
                            activeDirectionMask = BALL_ALL_DIR_MASK,
                            cardinalSectorDeg = hotPrefs.ballSwipeCardinalSectorDeg,
                            currentLockedOrActiveDir = lockedDir,
                        )
                    } else {
                        dir
                    }
                    val effectiveDist = resolveBallEffectiveSwipeDistPx(dx, dy, lockedDir, hotPrefs.ballSwipeTrackMode)
                    val longAct = hotPrefs.resolveBallLongSwipeAction(dir)
                    val hasLongAct = longAct != PadAction.NONE
                    val allowDistanceLong = shouldAllowBallLongSwipeDistance(hotPrefs.ballLongSwipeMode)
                    val cancelTurnThreshold = maxOf(swipeThreshold * 1.25f, 30f * density)
                    val transition = ballSwipeTracker.updateMove(
                        distPx = effectiveDist,
                        direction = dir,
                        hasLongAction = hasLongAct,
                        allowDistanceLong = allowDistanceLong,
                        dx = dx,
                        dy = dy,
                        rawDirection = cancelProbeDir,
                        cancelOnDirectionChange = cancelOnOtherDir,
                        cancelTurnThresholdPx = cancelTurnThreshold,
                        cancelOnReturn = cancelOnReturn,
                    )
                    when (transition) {
                        BallSwipeTransition.ENTERED_SHORT,
                        BallSwipeTransition.DIRECTION_CHANGED_IN_SHORT -> {
                            handler.removeCallbacks(ballLongSwipeHoldRunnable)
                            handler.removeCallbacks(ballLongSwipeRepeatRunnable)
                            ballLongSwipeScaleBoost = 1f
                            setBallRingHighlight(BALL_RING_ALPHA_REST)
                            val shortAct = hotPrefs.resolveBallShortSwipeAction(dir)
                            setBallIconRes(if (shortAct != PadAction.NONE) shortAct.iconRes else R.drawable.ic_lu_touchpad)
                            if (transition == BallSwipeTransition.DIRECTION_CHANGED_IN_SHORT &&
                                hotPrefs.ballSwipeTrackMode == BallSwipeTrackMode.MAGNETIC
                            ) {
                                host.hapticEdgeTick(ballView)
                            }
                            hintPill.showSwipeShort(dir, shortAct, longAct)
                            if (hasLongAct && isHoldUpgradeAllowed(dir, size, density)) {
                                handler.postDelayed(ballLongSwipeHoldRunnable, hotPrefs.resolveBallLongSwipeHoldMs(dir).toLong())
                            }
                        }
                        BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
                        BallSwipeTransition.DIRECTION_CHANGED_IN_LONG -> {
                            handler.removeCallbacks(ballLongSwipeHoldRunnable)
                            ballLongSwipeScaleBoost = 1.08f
                            setBallRingHighlight(BALL_RING_ALPHA_STAGE2)
                            setBallIconRes(longAct.iconRes)
                            host.hapticLatch(ballView)
                            hintPill.showSwipeLong(dir, longAct)
                            startLongSwipeRepeatIfEnabled(dir, longAct)
                        }
                        BallSwipeTransition.RETRACTED_TO_SHORT -> {
                            handler.removeCallbacks(ballLongSwipeHoldRunnable)
                            handler.removeCallbacks(ballLongSwipeRepeatRunnable)
                            ballLongSwipeScaleBoost = 1f
                            setBallRingHighlight(BALL_RING_ALPHA_REST)
                            val shortAct = hotPrefs.resolveBallShortSwipeAction(dir)
                            setBallIconRes(if (shortAct != PadAction.NONE) shortAct.iconRes else R.drawable.ic_lu_touchpad)
                            host.hapticEdgeTick(ballView)
                            hintPill.showSwipeShort(dir, shortAct, longAct)
                            if (hasLongAct && isHoldUpgradeAllowed(dir, size, density)) {
                                handler.postDelayed(ballLongSwipeHoldRunnable, hotPrefs.resolveBallLongSwipeHoldMs(dir).toLong())
                            }
                        }
                        BallSwipeTransition.CANCELLED_BY_RETURN -> {
                            handler.removeCallbacks(ballLongSwipeHoldRunnable)
                            handler.removeCallbacks(ballLongSwipeRepeatRunnable)
                            ballLongSwipeScaleBoost = 1f
                            setBallRingHighlight(BALL_RING_ALPHA_REST)
                            setBallIconRes(R.drawable.ic_lu_touchpad)
                            hapticCancel()
                            hintPill.showCancelled()
                        }
                        BallSwipeTransition.CANCELLED_BY_DIRECTION_CHANGE -> {
                            handler.removeCallbacks(ballLongSwipeHoldRunnable)
                            handler.removeCallbacks(ballLongSwipeRepeatRunnable)
                            hapticCancel()
                            hintPill.showCancelled()
                            enterDirectionCancelledVisual(motionEventTimeNs(e))
                        }
                        BallSwipeTransition.NONE -> Unit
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
                            // 滑动手势滑动动效：越过轻点防抖缓冲后再沿磁吸/锁轨或自由方向平滑跟手，避免轻点微抖拉偏窗口卡顿
                            val visualDir = ballSwipeTracker.activeDirection ?: dir
                            projectBallSwipeVectorInto(ballRailVecOut, dx, dy, visualDir, hotPrefs.ballSwipeTrackMode)
                            val railDx = ballRailVecOut[0] * pullScale
                            val railDy = ballRailVecOut[1] * pullScale
                            lastBallSwipeDx = railDx
                            lastBallSwipeDy = railDy
                            val maxOffset = size * 0.45f
                            computeDampedSwipeOffsetInto(ballOffsetOut, railDx, railDy, maxOffset)
                            val cx = clampCoordToScreen((ballAnchorX + ballOffsetOut[0]).roundToInt(), size, host.screenW)
                            val cy = clampCoordToScreen((ballAnchorY + ballOffsetOut[1]).roundToInt(), size, host.screenH)
                            host.panelParams?.let { lp ->
                                if (lp.x != cx || lp.y != cy) {
                                    lp.x = cx
                                    lp.y = cy
                                    host.markPanelLayoutDirty()
                                    host.scheduleLayoutFlush()
                                }
                            }
                            val hintDir = hintPill.currentDirection
                            if (hintPill.isVisible && hintDir != null) {
                                hintPill.updatePositionFor(cx, cy, size, hintDir, immediate = false)
                            }
                            applyDeformation(railDx, railDy, maxOffset)
                        } else if (ballSwipeVisualPulled) {
                            ballSwipeVisualPulled = false
                            lastBallSwipeDx = 0f
                            lastBallSwipeDy = 0f
                            host.panelParams?.let { lp ->
                                if (lp.x != ballAnchorX || lp.y != ballAnchorY) {
                                    lp.x = ballAnchorX
                                    lp.y = ballAnchorY
                                    host.markPanelLayoutDirty()
                                    host.scheduleLayoutFlush()
                                }
                            }
                            resetDeformation(animated = false)
                        }
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (ballTouchDown && e.getPointerId(e.actionIndex) == ballActivePointerId) {
                    v.isPressed = false
                    ballBgView?.isPressed = false
                    finishTouchUp(
                        v = v,
                        e = e,
                        releaseRawX = eventRawX(e, e.actionIndex),
                        releaseRawY = eventRawY(e, e.actionIndex),
                    )
                }
            }
            MotionEvent.ACTION_UP -> {
                val ptrIdx = if (ballActivePointerId != MotionEvent.INVALID_POINTER_ID) {
                    e.findPointerIndex(ballActivePointerId).coerceAtLeast(0)
                } else {
                    0
                }
                finishTouchUp(
                    v = v,
                    e = e,
                    releaseRawX = eventRawX(e, ptrIdx),
                    releaseRawY = eventRawY(e, ptrIdx),
                )
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelTouchState()
                host.flushCancelledTapsIfIdle()
                host.flushPendingBoundsRebuild()
            }
        }
        return true
    }

    // ───────────────────────── 统一生命周期钩子 ─────────────────────────

    fun onEnterPassThrough() {
        handler.removeCallbacks(ballHeavyPressRunnable)
        handler.removeCallbacks(ballLongPressRunnable)
        handler.removeCallbacks(ballLongSwipeHoldRunnable)
        handler.removeCallbacks(ballLongSwipeRepeatRunnable)
        handler.removeCallbacks(ballSingleTapRunnable)
        ballLongSwipeRepeatFired = false
        ballView?.isPressed = false
        ballBgView?.isPressed = false
        if (shouldResetBallStateOnEnterPassThrough(
                ballTouchDown = ballTouchDown,
                isWaitingForDoubleTap = isWaitingForBallDoubleTap,
                ballDoubleTapArmed = ballDoubleTapArmed,
                ballHeavyPressArmed = ballHeavyPressArmed,
            )
        ) {
            ballTouchDown = false
            ballActivePointerId = MotionEvent.INVALID_POINTER_ID
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            ballHeavyPressArmed = false
            ballHeavyPressCancelled = false
            ballMoved = false
            ballSwipeTracker.reset()
            if (!host.isRadialBoundToBall) {
                resetDeformation(animated = false)
            }
        }
        hintPill.hide(animated = false)
    }

    fun onPanelRemoved() {
        ballView = null
        ballHubContainer = null
        ballBgView = null
        ballIconView = null
        ballRingDrawable = null
        ballDiscDrawable = null
        ballLayerDrawable = null
        ballRippleDrawable = null
        ballCachedColor = 0
        ballCachedSize = 0
        ballCachedHalo = -1
        ballCurrentRingAlpha = BALL_RING_ALPHA_REST
        ballDisplayedIconRes = R.drawable.ic_lu_touchpad
        handler.removeCallbacks(ballHeavyPressRunnable)
        handler.removeCallbacks(ballLongPressRunnable)
        handler.removeCallbacks(ballLongSwipeHoldRunnable)
        handler.removeCallbacks(ballLongSwipeRepeatRunnable)
        ballLongSwipeRepeatFired = false
        handler.removeCallbacks(ballSingleTapRunnable)
        ballSnapAnimator?.cancel()
        ballSnapAnimator = null
        ballTouchDown = false
        ballActivePointerId = MotionEvent.INVALID_POINTER_ID
        isWaitingForBallDoubleTap = false
        ballDoubleTapArmed = false
        ballHeavyPressArmed = false
        ballHeavyPressCancelled = false
        ballLongSwipeScaleBoost = 1f
        ballSwipePopAnimating = false
        ballSwipeVisualPulled = false
        ballCancelledOffsetX = 0f
        ballCancelledOffsetY = 0f
        ballCancelledLastTimeNs = 0L
        isDraggingBall = false
        ballLongPressTriggered = false
        ballMoved = false
        ballSwipeTracker.reset()
    }

    private fun resetTransientGestureStateOnSuspension() {
        handler.removeCallbacks(ballHeavyPressRunnable)
        handler.removeCallbacks(ballLongPressRunnable)
        handler.removeCallbacks(ballLongSwipeHoldRunnable)
        handler.removeCallbacks(ballLongSwipeRepeatRunnable)
        ballLongSwipeRepeatFired = false
        handler.removeCallbacks(ballSingleTapRunnable)
        ballTouchDown = false
        ballActivePointerId = MotionEvent.INVALID_POINTER_ID
        ballView?.isPressed = false
        ballBgView?.isPressed = false
        isDraggingBall = false
        ballLongPressTriggered = false
        ballHeavyPressArmed = false
        ballHeavyPressCancelled = false
        ballLongSwipeScaleBoost = 1f
        ballSwipePopAnimating = false
        ballSwipeVisualPulled = false
        ballCancelledOffsetX = 0f
        ballCancelledOffsetY = 0f
        ballCancelledLastTimeNs = 0L
        isWaitingForBallDoubleTap = false
        ballDoubleTapArmed = false
        ballMoved = false
        ballSwipeTracker.reset()
        ballSnapAnimator?.cancel()
        ballSnapAnimator = null
        resetDeformation(animated = false)
    }

    fun onScreenOff() {
        resetTransientGestureStateOnSuspension()
    }

    fun onInterrupt() {
        resetTransientGestureStateOnSuspension()
    }

    fun destroy() {
        onPanelRemoved()
    }
}
