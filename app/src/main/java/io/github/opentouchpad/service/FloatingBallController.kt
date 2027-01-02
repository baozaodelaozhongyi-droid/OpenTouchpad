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
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import io.github.opentouchpad.BALL_RADIAL_DISMISS_DURATION_MS
import io.github.opentouchpad.COLOR_DYNAMIC
import io.github.opentouchpad.FLOATING_BALL_MAX_DP
import io.github.opentouchpad.FLOATING_BALL_MIN_DP
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.iconRes
import io.github.opentouchpad.PanelPosition
import io.github.opentouchpad.PanelWindowLayout
import io.github.opentouchpad.R
import io.github.opentouchpad.clampCoordToScreen
import io.github.opentouchpad.clampFloatingBallPosition
import io.github.opentouchpad.computeBallDeformationInto
import io.github.opentouchpad.darkenColor
import io.github.opentouchpad.lightenColor
import io.github.opentouchpad.resolveBallRestingAlpha
import io.github.opentouchpad.resolveDynamicAccentColor
import io.github.opentouchpad.resolveFloatingBallColor
import kotlin.math.roundToInt

internal fun shouldResubmitBallLayoutAfterSuspension(
    hadPendingPanelLayout: Boolean,
    isPanelThisBall: Boolean,
    prevX: Int?,
    prevY: Int?,
    currentX: Int?,
    currentY: Int?,
): Boolean = hadPendingPanelLayout &&
    isPanelThisBall &&
    prevX != null &&
    prevY != null &&
    currentX == prevX &&
    currentY == prevY

internal interface BallRadialMenu {
    val isOpen: Boolean
    val isBoundToBall: Boolean
    val isDragSession: Boolean
    fun showForBall(dragSession: Boolean, action: PadAction)
    fun dismiss(immediate: Boolean = false, selectedIndex: Int = -1)
    fun updateDragHover(rawX: Float, rawY: Float)
    fun finishDragSessionOnRelease(
        onSessionConsumed: () -> Unit = {},
        onResetUnboundBall: () -> Unit = {},
    ): Boolean
}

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

    fun resolveBallPos(land: Boolean, ballSize: Int): PanelPosition?
    fun setBallPos(land: Boolean, x: Int, y: Int, ballSize: Int)

    // Layout batcher hooks
    fun markPanelLayoutDirty()
    fun clearPanelLayoutDirty()
    fun consumePanelLayoutDirty(): Boolean
    fun scheduleLayoutFlush()
    fun flushPendingLayoutsNow()
    fun clearBallHubPull()

    val radial: BallRadialMenu

    // Actions & haptics
    fun performAction(action: PadAction, withHaptic: Boolean)
    fun haptic(view: View? = null)
    fun hapticLatch(view: View? = null)
    fun hapticRelease(view: View? = null)
    fun hapticEdgeTick(view: View? = null)

    // Panel registration
    fun onBallAttached(ballView: View, lp: WindowManager.LayoutParams)
    fun onBallHidden()
    fun updateBallWindow(view: View, params: WindowManager.LayoutParams)
    fun onBallWindowConfigurationChanged() = Unit
}

internal enum class FloatingBallAttachResult {
    ATTACHED,
    HIDDEN_BY_PREF,
    FAILED,
}

/**
 * 悬浮球 Android 视图、窗口与动画控制器：
 * - 负责无障碍悬浮窗构建、原地 Drawable 外观更新、ValueAnimator 弹回/形变与 MotionEvent 解码；
 * - 手势与 5 路定时状态机委托给零 Android 依赖的纯引擎 [FloatingBallGestureEngine]；
 * - 与环形菜单严格解耦，所有跨子系统协同均通过窄契约 [FloatingBallHost] 经宿主编排流转。
 */
internal class FloatingBallController(
    private val context: Context,
    private val handler: Handler,
    private val hotPrefs: HotPrefsCache,
    private val hintPill: BallHintPillController,
    private val host: FloatingBallHost,
) {
    companion object {
        private const val BALL_RING_ALPHA_REST = FloatingBallGestureEngine.BALL_RING_ALPHA_REST
        private const val BALL_RING_ALPHA_STAGE1 = FloatingBallGestureEngine.BALL_RING_ALPHA_STAGE1
        private const val BALL_RING_ALPHA_STAGE2 = FloatingBallGestureEngine.BALL_RING_ALPHA_STAGE2

        private val OVERSHOOT_125 = OvershootInterpolator(1.25f)
        private val OVERSHOOT_130 = OvershootInterpolator(1.3f)
        private val OVERSHOOT_135 = OvershootInterpolator(1.35f)
        private val OVERSHOOT_140 = OvershootInterpolator(1.4f)
        private val SWIPE_POP = DecelerateInterpolator()
        private val TRANSITION_INTERPOLATOR = PathInterpolator(0.2f, 0f, 0f, 1f)
    }

    // 视图与可原地复用的 Drawable
    var ballView: View? = null
        private set
    private var ballHubContainer: FrameLayout? = null
    private var ballBgView: BallBackgroundView? = null
    private var ballIconView: ImageView? = null
    private var ballRingDrawable: GradientDrawable? = null
    private var ballDiscDrawable: GradientDrawable? = null
    private var ballLayerDrawable: LayerDrawable? = null
    private var ballRippleDrawable: RippleDrawable? = null

    // 热路径零堆分配复用缓冲
    private val ballDiscColors = IntArray(3)
    private val ballDeformOut = FloatArray(5)

    // 外观与窗口锚点状态
    private var ballCachedColor = 0
    private var ballCachedSize = 0
    private var ballCachedHalo = -1
    private var ballDisplayedIconRes = R.drawable.ic_lu_touchpad
    private var ballCurrentRingAlpha = BALL_RING_ALPHA_REST
    private var ballSwipePopAnimating = false
    private var ballAnchorX = 0
    private var ballAnchorY = 0
    private var ballSnapAnimator: ValueAnimator? = null
    private var suppressingTouchClick = false

    private val gestureHost: FloatingBallGestureHost = object : FloatingBallGestureHost {
        override val screenW: Int get() = host.screenW
        override val screenH: Int get() = host.screenH
        override val density: Float get() = host.density
        override val scaledTouchSlopPx: Float get() = host.scaledTouchSlopPx
        override val isPassThroughActive: Boolean get() = host.isPassThroughActive
        override val isRadialBoundToBall: Boolean get() = host.radial.isBoundToBall
        override val isRadialDragSession: Boolean get() = host.radial.isDragSession

        override fun currentFrameSizePx(): Int = this@FloatingBallController.currentFrameSizePx()
        override fun dpToPx(dp: Int): Int = host.dpToPx(dp)
        override fun syncScreenBoundsIfChanged(rebuildNow: Boolean) = host.syncScreenBoundsIfChanged(rebuildNow)
        override fun flushPendingBoundsRebuild() = host.flushPendingBoundsRebuild()
        override fun flushCancelledTapsIfIdle() = host.flushCancelledTapsIfIdle()
        override fun flushPendingLayoutsNow() = host.flushPendingLayoutsNow()

        override var anchorX: Int
            get() = ballAnchorX
            set(value) {
                ballAnchorX = value
            }

        override var anchorY: Int
            get() = ballAnchorY
            set(value) {
                ballAnchorY = value
            }

        override fun currentWindowX(): Int? = host.panelParams?.x
        override fun currentWindowY(): Int? = host.panelParams?.y
        override fun resolveFallbackAnchorX(): Int =
            host.panelParams?.x ?: host.resolveBallPos(host.isLandscape(), currentFrameSizePx())?.x ?: 0
        override fun resolveFallbackAnchorY(): Int =
            host.panelParams?.y ?: host.resolveBallPos(host.isLandscape(), currentFrameSizePx())?.y ?: 0

        override fun snapWindowToAnchorImmediately() {
            if (!host.isPanelThisBall) return
            host.panelParams?.let { lp ->
                if (lp.x != ballAnchorX || lp.y != ballAnchorY) {
                    lp.x = ballAnchorX
                    lp.y = ballAnchorY
                    updateBallWindowLayoutNow(lp)
                }
            }
        }

        override fun moveWindowBatched(x: Int, y: Int) {
            host.panelParams?.let { lp ->
                if (lp.x != x || lp.y != y) {
                    lp.x = x
                    lp.y = y
                    host.markPanelLayoutDirty()
                    host.scheduleLayoutFlush()
                }
            }
        }

        override fun keepInBounds() = this@FloatingBallController.keepInBounds()
        override fun snapBackToAnchor() = this@FloatingBallController.snapBackToAnchor()
        override fun cancelSnapAnimator() {
            ballSnapAnimator?.cancel()
            ballSnapAnimator = null
        }

        override fun showRadialForAction(dragSession: Boolean, action: PadAction) {
            host.radial.showForBall(dragSession = dragSession, action = action)
        }

        override fun dismissRadial(immediate: Boolean) {
            host.radial.dismiss(immediate = immediate)
        }

        override fun updateRadialDragHover(rawX: Float, rawY: Float) {
            host.radial.updateDragHover(rawX, rawY)
        }

        override fun finishRadialDragSessionOnRelease(
            onSessionConsumed: () -> Unit,
            onResetUnboundBall: () -> Unit,
        ): Boolean = host.radial.finishDragSessionOnRelease(
            onSessionConsumed = {
                ballSwipePopAnimating = false
                onSessionConsumed()
            },
            onResetUnboundBall = onResetUnboundBall,
        )

        override fun performAction(action: PadAction, withHaptic: Boolean) {
            host.performAction(action, withHaptic = withHaptic)
        }

        override fun haptic() = host.haptic(ballView)
        override fun hapticLatch() = host.hapticLatch(ballView)
        override fun hapticRelease() = host.hapticRelease(ballView)
        override fun hapticEdgeTick() = host.hapticEdgeTick(ballView)
        override fun hapticLongPress() = ballHapticLongPress()
        override fun hapticCancel() = this@FloatingBallController.hapticCancel()
    }

    private val gestureVisuals = object : BallGestureVisuals {
        override fun setPressedVisual(pressed: Boolean) {
            ballView?.isPressed = pressed
            ballBgView?.isPressed = pressed
        }

        override fun setRingHighlight(alphaByte: Int) = setBallRingHighlight(alphaByte)
        override fun setCharge(distance: Float, startMs: Long, dueMs: Long, continueHold: Boolean) {
            ballBgView?.setCharge(distance, startMs, dueMs, continueHold)
        }
        override fun setIconAction(action: PadAction) = setBallIconRes(action.iconRes)
        override fun resetIconToDefault() = setBallIconRes(R.drawable.ic_lu_touchpad)

        override fun onRadialBoundOpenVisual(dragSession: Boolean) {
            val boundBallDot = ballView ?: return
            setBallRingHighlight(if (dragSession) BALL_RING_ALPHA_STAGE2 else BALL_RING_ALPHA_STAGE1)
            setBallIconRes(R.drawable.ic_lu_plus)
            if (ValueAnimator.areAnimatorsEnabled()) {
                boundBallDot.animate().cancel()
                boundBallDot.animate().alpha(1f).setStartDelay(0L).setDuration(130L)
                    .setInterpolator(TRANSITION_INTERPOLATOR).start()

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

        override fun animateHeavyPressArmed(action: PadAction) {
            val bgScale = if (action == PadAction.MOVE_BALL) 1.06f else 0.90f
            val iconScale = if (action == PadAction.MOVE_BALL) 1.04f else 0.92f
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

        override fun animateLongPressAction() {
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
        }

        override fun animateLongSwipeHoldPop(bgScaleX: Float, bgScaleY: Float) {
            ballSwipePopAnimating = true
            ballBgView?.animate()?.cancel()
            ballIconView?.animate()?.cancel()
            // The target is already fitted to the window. Overshooting even
            // briefly would trim the tips of the ring during the hold pop.
            ballBgView?.let { bg ->
                val frame = currentFrameSizePx()
                bg.animate()
                    .scaleX(fitBallSwipeScale(bgScaleX, frame, bg.width))
                    .scaleY(fitBallSwipeScale(bgScaleY, frame, bg.height))
                    .setDuration(140L)
                    .setInterpolator(SWIPE_POP)
                    .start()
            }
            ballIconView?.animate()
                ?.scaleX(1.08f)
                ?.scaleY(1.08f)
                ?.setDuration(140L)
                ?.start()
        }

        override fun animateEnterDragMode() {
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

        override fun applyDragMotion(
            rotation: Float,
            scaleX: Float,
            scaleY: Float,
            iconTx: Float,
            iconTy: Float,
            cancelRunningAnimators: Boolean,
        ) {
            if (cancelRunningAnimators) {
                ballBgView?.animate()?.cancel()
                ballIconView?.animate()?.cancel()
            }
            ballBgView?.rotation = rotation
            ballBgView?.scaleX = scaleX
            ballBgView?.scaleY = scaleY
            ballIconView?.translationX = iconTx
            ballIconView?.translationY = iconTy
        }

        override fun animateDragHoverSettle() {
            ballBgView?.animate()?.cancel()
            ballBgView?.animate()?.rotation(0f)?.scaleX(1.16f)?.scaleY(1.16f)?.setDuration(120)?.start()
            ballIconView?.animate()?.cancel()
            ballIconView?.animate()?.translationX(0f)?.translationY(0f)?.setDuration(120)?.start()
        }

        override fun animateExitDragModeOnRelease() {
            ballSwipePopAnimating = false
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
        }

        override fun animateExitDragModeOnCancel() {
            ballSwipePopAnimating = false
            ballBgView?.animate()?.cancel()
            ballIconView?.animate()?.cancel()
            ballBgView?.animate()?.rotation(0f)?.scaleX(1f)?.scaleY(1f)?.setDuration(180)?.start()
            ballIconView?.animate()?.rotation(0f)?.translationX(0f)?.translationY(0f)?.scaleX(1f)?.scaleY(1f)?.setDuration(180)?.start()
        }

        override fun applySwipeDeformation(dx: Float, dy: Float, maxOffset: Float, scaleBoost: Float) {
            applyDeformation(dx, dy, maxOffset, scaleBoost)
        }

        override fun resetDeformation(animated: Boolean, duration: Long) {
            this@FloatingBallController.resetDeformation(animated = animated, duration = duration)
        }

        override fun enterDirectionCancelledVisual() {
            this@FloatingBallController.enterDirectionCancelledVisual()
        }

        override fun onClickPerformed() {
            suppressingTouchClick = true
            try {
                ballView?.performClick()
            } finally {
                suppressingTouchClick = false
            }
        }
    }

    private val gestureEngine: FloatingBallGestureEngine = FloatingBallGestureEngine(
        host = gestureHost,
        bindings = hotPrefs,
        visuals = gestureVisuals,
        hints = hintPill,
        scheduler = HandlerGestureDispatchScheduler(handler),
        clock = GestureClock { SystemClock.uptimeMillis() },
    )

    // 只读状态查询
    val isSnappingBack: Boolean get() = ballSnapAnimator != null
    val isTouchDown: Boolean get() = gestureEngine.isTouchDown
    val isDragging: Boolean get() = gestureEngine.isDragging
    val isWaitingForDoubleTap: Boolean get() = gestureEngine.isWaitingForDoubleTap
    val anchorX: Int get() = ballAnchorX
    val anchorY: Int get() = ballAnchorY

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

    private fun updateBallWindowLayoutNow(lp: WindowManager.LayoutParams) {
        if (!host.isPanelThisBall) return
        val dot = ballView ?: return
        host.updateBallWindow(dot, lp)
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

    private fun ballLayoutParams(size: Int, landscape: Boolean): WindowManager.LayoutParams {
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        )
        @SuppressLint("RtlHardcoded")
        val gravityTopLeft = Gravity.TOP or Gravity.LEFT
        lp.gravity = gravityTopLeft
        lp.windowAnimations = 0
        applyCutoutMode(lp)
        val rawPosition = host.resolveBallPos(landscape, size)
            ?: PanelPosition(host.screenW - size - host.dpToPx(18), host.screenH / 2 - size / 2)
        val position = clampFloatingBallPosition(rawPosition.x, rawPosition.y, size, host.screenW, host.screenH)
        lp.x = position.x
        lp.y = position.y
        return lp
    }

    @SuppressLint("ClickableViewAccessibility")
    fun attachMiniDot(
        enteringWithTransition: Boolean,
        landscape: Boolean = host.isLandscape(),
    ): FloatingBallAttachResult {
        if (host.hideFloatingBall) {
            host.onBallHidden()
            return FloatingBallAttachResult.HIDDEN_BY_PREF
        }
        val wm = host.windowManager ?: return FloatingBallAttachResult.FAILED
        val size = host.dpToPx(host.floatingBallSizeDp.coerceIn(FLOATING_BALL_MIN_DP, FLOATING_BALL_MAX_DP))
        val ballColor = currentFloatingBallColor(host.isDarkTheme())
        val light = Color.luminance(ballColor) > 0.55f

        val ballSize = (size * 0.86f).roundToInt()
        val halo = (ballSize * 0.06f).roundToInt().coerceAtLeast(host.dpToPx(1))

        val rippleBg = buildBallBackgroundDrawables(ballColor, light, halo)
        ballCachedSize = size
        ballDisplayedIconRes = R.drawable.ic_lu_touchpad

        val bg = BallBackgroundView(context).apply {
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
        @SuppressLint("RtlHardcoded")
        val hubLp = FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.LEFT)

        val dot = PanelWindowLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            onWindowConfigChanged = { host.onBallWindowConfigurationChanged() }
            addView(hubContainer, hubLp)
            alpha = restingAlpha()
            isClickable = true
            setOnClickListener { v ->
                if (suppressingTouchClick || v.alpha <= 0f) return@setOnClickListener
                if (ballView !== v || !host.isPanelThisBall || host.isPassThroughActive) return@setOnClickListener
                if (gestureEngine.isTouchDown || gestureEngine.isDragging) return@setOnClickListener
                gestureEngine.onAccessibilityClick()
                host.haptic(v)
                host.performAction(PadAction.MINIMIZE, withHaptic = false)
            }
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit

                override fun onViewDetachedFromWindow(v: View) {
                    if (ballView !== v || !host.isPanelThisBall) return
                    // The old input channel cannot finish the touch. Restore the params
                    // used for reattachment without calling WindowManager during detach.
                    if (gestureEngine.shouldRestoreSwipePosition || isSnappingBack) {
                        host.panelParams?.let {
                            it.x = ballAnchorX
                            it.y = ballAnchorY
                        }
                    }
                    gestureEngine.onWindowDetached()
                }
            })
            var streamDownTime = -1L
            var streamStartTime = -1L
            setOnTouchListener { v, e ->
                if (ballView !== v || !host.isPanelThisBall) return@setOnTouchListener false
                // Pointer IDs can be reused. Only the owning window and input
                // stream may move or release this contact. Use eventTime on
                // ACTION_DOWN for dwell (a split stream can have older downTime).
                if (e.actionMasked != MotionEvent.ACTION_DOWN) {
                    if (!gestureEngine.isTouchDown) return@setOnTouchListener true
                    if (e.actionMasked != MotionEvent.ACTION_CANCEL && e.downTime != streamDownTime) {
                        // Never commit a mismatched release. A terminal event newer
                        // than our DOWN can leave a live repeat with no further UP.
                        if (e.eventTime >= streamStartTime &&
                            (e.actionMasked == MotionEvent.ACTION_UP ||
                                (e.actionMasked == MotionEvent.ACTION_POINTER_UP &&
                                    e.getPointerId(e.actionIndex) == gestureEngine.activePointerId))
                        ) {
                            gestureEngine.onTouchCancel()
                        }
                        return@setOnTouchListener true
                    }
                }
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
                val handled = handleTouch(e)
                if (handled && e.actionMasked == MotionEvent.ACTION_DOWN) {
                    streamDownTime = e.downTime
                    streamStartTime = e.eventTime
                } else if (!handled && e.actionMasked == MotionEvent.ACTION_DOWN) {
                    v.isPressed = false
                    bg.isPressed = false
                }
                handled
            }
            contentDescription = context.getString(R.string.floating_ball_content_description)
        }
        val lp = ballLayoutParams(size, landscape)
        if (enteringWithTransition) dot.alpha = 0f
        if (runCatching { wm.addView(dot, lp) }.isFailure) {
            dot.onWindowConfigChanged = null
            ballRingDrawable = null
            ballDiscDrawable = null
            ballLayerDrawable = null
            ballRippleDrawable = null
            return FloatingBallAttachResult.FAILED
        }
        ballView = dot
        ballHubContainer = hubContainer
        ballBgView = bg
        ballIconView = icon
        ballAnchorX = lp.x
        ballAnchorY = lp.y
        host.onBallAttached(dot, lp)
        return FloatingBallAttachResult.ATTACHED
    }

    private fun buildBallBackgroundDrawables(ballColor: Int, light: Boolean, halo: Int): RippleDrawable {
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
        ballCachedHalo = halo
        ballCurrentRingAlpha = BALL_RING_ALPHA_REST
        return rippleBg
    }

    // A palette change must leave the window, gesture highlight and running animations intact.
    fun updateColor() {
        if (!host.isPrefsReady || !host.isPanelThisBall || ballView == null) return
        val color = currentFloatingBallColor(host.isDarkTheme())
        if (color == ballCachedColor) return
        applyColor(color, ballRingDrawable ?: return, ballDiscDrawable ?: return, ballRippleDrawable ?: return)
    }

    private fun applyColor(ballColor: Int, ring: GradientDrawable, disc: GradientDrawable, ripple: RippleDrawable) {
        val light = Color.luminance(ballColor) > 0.55f
        ring.setColor((ballCurrentRingAlpha shl 24) or (ballColor and 0x00FFFFFF))
        ballDiscColors[0] = lightenColor(ballColor, 0.18f)
        ballDiscColors[1] = ballColor
        ballDiscColors[2] = darkenColor(ballColor, 0.06f)
        disc.colors = ballDiscColors
        disc.setStroke(maxOf(1, host.dpToPx(1)), if (light) 0x33141413 else 0x55FAF9F5)
        ripple.setColor(ColorStateList.valueOf(if (light) 0x26141413 else 0x40FAF9F5))
        ballIconView?.imageTintList = ColorStateList.valueOf(if (light) 0xFF141413.toInt() else 0xFFFAF9F5.toInt())
        ballCachedColor = ballColor
        ballBgView?.invalidate()
    }

    /** 实时平滑更新悬浮球尺寸、透明度与颜色（零闪烁、原地复用 Drawable 与 LayoutParams）。 */
    fun updateAppearance() {
        if (!host.isPrefsReady) return
        if (host.radial.isOpen) {
            host.radial.dismiss(immediate = true)
        }
        val dot = ballView ?: return
        val lp = host.panelParams ?: return
        if (!host.isPanelThisBall) return
        dot.animate().cancel()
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
            setBallRingHighlight(BALL_RING_ALPHA_REST)
            if (colorChanged) applyColor(ballColor, ring, disc, ripple)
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
            val newRipple = buildBallBackgroundDrawables(ballColor, light, halo)
            ballBgView?.background = newRipple
            ballIconView?.imageTintList = ColorStateList.valueOf(if (light) 0xFF141413.toInt() else 0xFFFAF9F5.toInt())
        }

        if (sizeChanged) {
            ballSnapAnimator?.cancel()
            ballSnapAnimator = null
            ballCachedSize = size
            ballHubContainer?.let { hub ->
                @SuppressLint("RtlHardcoded")
                val hubLp = (hub.layoutParams as? FrameLayout.LayoutParams)
                    ?: FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.LEFT)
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
                    host.setBallPos(host.isLandscape(), clampedX, clampedY, size)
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
        host.setBallPos(host.isLandscape(), position.x, position.y, size)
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
        gestureEngine.onRadialBoundOpen(dragSession)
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
                        if (!host.radial.isBoundToBall) {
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
        ballHubContainer?.animate()?.cancel()
        setBallRingHighlight(BALL_RING_ALPHA_STAGE2)
    }

    fun onRadialBoundHubDragEnd(animated: Boolean) {
        host.clearBallHubPull()
        ballBgView?.isPressed = false
        ballBgView?.animate()?.cancel()
        ballHubContainer?.animate()?.cancel()
        if (animated && ValueAnimator.areAnimatorsEnabled()) {
            ballBgView?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(100L)?.start()
            ballHubContainer?.animate()?.translationX(0f)?.translationY(0f)?.setDuration(120L)?.start()
        } else {
            ballBgView?.scaleX = 1f
            ballBgView?.scaleY = 1f
            ballHubContainer?.translationX = 0f
            ballHubContainer?.translationY = 0f
        }
    }

    fun onRadialBoundHubDragCancel(wasDragged: Boolean) {
        onRadialBoundHubDragEnd(animated = false)
        if (wasDragged) {
            setBallRingHighlight(BALL_RING_ALPHA_STAGE1)
        }
    }

    fun onRadialNonDragSessionOpened() {
        gestureEngine.onRadialNonDragSessionOpened()
    }

    // ───────────────────────── 形变与弹回动画 ─────────────────────────

    private fun applyDeformation(dx: Float, dy: Float, maxOffset: Float, scaleBoost: Float) {
        if (ballSwipePopAnimating) {
            ballSwipePopAnimating = false
            ballBgView?.animate()?.cancel()
            ballIconView?.animate()?.cancel()
        }
        computeBallDeformationInto(ballDeformOut, dx, dy, maxOffset)
        ballBgView?.let { bg ->
            val frame = currentFrameSizePx()
            bg.rotation = ballDeformOut[2]
            bg.scaleX = fitBallSwipeScale(ballDeformOut[0] * scaleBoost, frame, bg.width)
            bg.scaleY = fitBallSwipeScale(ballDeformOut[1] * scaleBoost, frame, bg.height)
        }
        ballIconView?.translationX = ballDeformOut[3]
        ballIconView?.translationY = ballDeformOut[4]
        ballIconView?.scaleX = scaleBoost
        ballIconView?.scaleY = scaleBoost
    }

    fun resetDeformation(animated: Boolean = true, duration: Long = 220L) {
        gestureEngine.resetVisualScaleBoost()
        ballSwipePopAnimating = false
        if (!host.radial.isBoundToBall) {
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
    private fun enterDirectionCancelledVisual() {
        ballSwipePopAnimating = false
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

    private fun snapBackToAnchor(onComplete: (() -> Unit)? = null) {
        ballSnapAnimator?.cancel()
        val lp = host.panelParams ?: return
        val startX = lp.x
        val startY = lp.y
        val targetX = ballAnchorX
        val targetY = ballAnchorY

        if (!host.radial.isBoundToBall) {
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

    // ───────────────────────── MotionEvent 解码分发 ─────────────────────────

    private fun handleTouch(e: MotionEvent): Boolean = when (e.actionMasked) {
        MotionEvent.ACTION_DOWN -> gestureEngine.onTouchDown(
            pointerId = e.getPointerId(0),
            rawX = e.rawX,
            rawY = e.rawY,
            eventTimeMs = e.eventTime,
        )
        MotionEvent.ACTION_MOVE -> {
            if (host.isPassThroughActive) {
                gestureEngine.onTouchMove(
                    pointerId = gestureEngine.activePointerId,
                    rawX = e.rawX,
                    rawY = e.rawY,
                    eventTimeNs = motionEventTimeNs(e),
                )
            } else if (!gestureEngine.isTouchDown) {
                true
            } else {
                val activeId = gestureEngine.activePointerId
                val ptrIdx = if (activeId != FloatingBallGestureEngine.INVALID_POINTER_ID) {
                    e.findPointerIndex(activeId)
                } else {
                    0
                }
                if (ptrIdx < 0) {
                    gestureEngine.onTouchCancel()
                } else {
                    gestureEngine.onTouchMove(
                        pointerId = e.getPointerId(ptrIdx),
                        rawX = eventRawX(e, ptrIdx),
                        rawY = eventRawY(e, ptrIdx),
                        eventTimeNs = motionEventTimeNs(e),
                    )
                }
            }
        }
        MotionEvent.ACTION_POINTER_UP -> {
            val actionIndex = e.actionIndex
            gestureEngine.onPointerUp(
                pointerId = e.getPointerId(actionIndex),
                rawX = eventRawX(e, actionIndex),
                rawY = eventRawY(e, actionIndex),
                eventTimeMs = e.eventTime,
                canceled = isPointerUpCanceled(e),
            )
        }
        MotionEvent.ACTION_UP -> {
            val activeId = gestureEngine.activePointerId
            val index = e.findPointerIndex(activeId)
            if (index < 0) {
                gestureEngine.onTouchCancel()
            } else {
                gestureEngine.onTouchUp(
                    rawX = eventRawX(e, index),
                    rawY = eventRawY(e, index),
                    eventTimeMs = e.eventTime,
                )
            }
        }
        MotionEvent.ACTION_CANCEL -> gestureEngine.onTouchCancel()
        else -> !host.isPassThroughActive
    }

    // ───────────────────────── 统一生命周期钩子 ─────────────────────────

    fun onEnterPassThrough() {
        gestureEngine.onEnterPassThrough()
    }

    fun onPanelRemoved() {
        ballView?.setOnClickListener(null)
        (ballView as? PanelWindowLayout)?.onWindowConfigChanged = null
        ballHubContainer?.animate()?.cancel()
        ballBgView?.animate()?.cancel()
        ballIconView?.animate()?.cancel()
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
        ballSwipePopAnimating = false
        gestureEngine.onPanelRemoved()
    }

    fun onSuspension(hadPendingPanelLayout: Boolean = false) {
        val params = host.panelParams
        val prevX = params?.x
        val prevY = params?.y
        gestureEngine.onSuspension()
        val currentParams = host.panelParams
        // 若合帧任务被提前取消且 suspension 未改变 lp.x/y（因而未主动提交窗口），补提交一次落位。
        if (params != null &&
            currentParams === params &&
            shouldResubmitBallLayoutAfterSuspension(
                hadPendingPanelLayout = hadPendingPanelLayout,
                isPanelThisBall = host.isPanelThisBall,
                prevX = prevX,
                prevY = prevY,
                currentX = currentParams.x,
                currentY = currentParams.y,
            )
        ) {
            updateBallWindowLayoutNow(currentParams)
        }
    }

    fun destroy() {
        onPanelRemoved()
    }
}
