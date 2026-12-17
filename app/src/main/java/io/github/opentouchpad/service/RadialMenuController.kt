package io.github.opentouchpad.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.opentouchpad.BALL_RADIAL_DEFAULT_SLOTS
import io.github.opentouchpad.BALL_RADIAL_DISMISS_DURATION_MS
import io.github.opentouchpad.BALL_RADIAL_SLOT_DEFAULT_COUNT
import io.github.opentouchpad.BALL_ROTATION_RADIAL_ACTIONS
import io.github.opentouchpad.BallRadialInteractionMode
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.iconRes
import io.github.opentouchpad.labelRes
import io.github.opentouchpad.R
import io.github.opentouchpad.RadialMenuLayout
import io.github.opentouchpad.RadialMenuWindowBounds
import io.github.opentouchpad.ScreenRotationLockMode
import io.github.opentouchpad.SettingsTheme
import io.github.opentouchpad.computeDampedSwipeOffsetInto
import io.github.opentouchpad.computeRadialDismissHubFrameInto
import io.github.opentouchpad.computeRadialDismissItemFrameInto
import io.github.opentouchpad.computeRadialMenuLayout
import io.github.opentouchpad.computeRadialMenuWindowBounds
import io.github.opentouchpad.computeRadialTitlePillPosition
import io.github.opentouchpad.hitTestRadialMenuItem
import io.github.opentouchpad.resolveRadialCancelDeadzone
import io.github.opentouchpad.radialItemLabelRes
import io.github.opentouchpad.resolveBallRadialButtonSizeDp
import io.github.opentouchpad.resolveBallRadialMinGapDp
import io.github.opentouchpad.resolveBallTapSlopPx
import io.github.opentouchpad.resolveRadialMenuMaterialPalette
import io.github.opentouchpad.rotationLockModeForAction
import kotlin.math.hypot
import kotlin.math.roundToInt

internal interface RadialMenuHost {
    val windowManager: WindowManager?
    val screenW: Int
    val screenH: Int
    val scaledTouchSlopPx: Float
    val activeRotationLockMode: ScreenRotationLockMode

    fun refreshScreenMetrics()
    fun isDarkTheme(): Boolean
    fun resolveCachedServiceTheme(dark: Boolean): SettingsTheme
    fun rippleColorStateList(ripple: Int): ColorStateList
    fun dpToPx(dp: Int): Int

    val hasBoundFloatingBall: Boolean
    fun resolveBoundBallOriginPx(outOrigin: FloatArray): Int
    fun currentBallFrameSizePx(): Int
    fun onBallBoundOpen(dragSession: Boolean)
    fun onBallBoundRestore(animated: Boolean)
    fun onBallBoundTransitionToTapMode()
    fun onBallBoundHubPressChanged(pressed: Boolean)
    fun onBallBoundHubDragStart()
    fun onBallBoundHubDragEnd(animated: Boolean)
    fun onBallBoundHubDragCancel(wasDragged: Boolean)
    fun onNonDragSessionOpened()
    fun onBeforeShow()

    fun performAction(action: PadAction, withHaptic: Boolean)
    fun syncTorchCallbackSubscription()
    fun haptic(view: View? = null)
    fun hapticLatch(view: View? = null)
    fun hapticEdgeTick(view: View? = null)
    fun hapticCancel()
    fun scheduleBallHubPull(tx: Float, ty: Float)
    fun clearBallHubPull()
    fun refreshRadialHotPrefs(): Boolean
}

/**
 * 悬浮球环形快捷工具栏 & 环形旋转控制 Android 视图控制器：
 * - 管理紧凑固定边界卫星环窗与独立不可触控动作标题浮窗（均开启硬件加速）；
 * - 生命周期、代数防竞态、悬停/拖选决策、翻页穿透与延迟截屏状态机委托给纯 JVM 引擎 [RadialMenuStateEngine]；
 * - 通过窄宿主接口 [RadialMenuHost] 与悬浮球视觉层及服务动作派发解耦，热路径零堆分配。
 */
internal class RadialMenuController(
    private val context: Context,
    private val handler: Handler,
    private val hotPrefs: HotPrefsCache,
    private val host: RadialMenuHost,
) : BallRadialMenu {
    companion object {
        private val LINEAR_INTERPOLATOR = LinearInterpolator()
        private val OVERSHOOT_130 = OvershootInterpolator(1.3f)
        private val TRANSITION_INTERPOLATOR = PathInterpolator(0.2f, 0f, 0f, 1f)
    }

    private var radialMenuOverlay: FrameLayout? = null
    private var radialMenuOverlayParams: WindowManager.LayoutParams? = null
    private var radialMenuWindowBounds: RadialMenuWindowBounds? = null
    private var radialMenuLayout: RadialMenuLayout? = null
    private var radialMenuItemContainers: List<View> = emptyList()
    private var radialMenuButtonViews: List<FrameLayout> = emptyList()
    private var radialMenuIconViews: List<ImageView> = emptyList()
    private var radialMenuNormalIconTints: List<Int> = emptyList()
    private var radialMenuButtonNormalBgs: List<Drawable> = emptyList()
    private var radialMenuButtonNormalOvals: List<GradientDrawable> = emptyList()
    private var radialMenuButtonRipples: List<RippleDrawable> = emptyList()
    private var radialMenuButtonHoverBgs: List<Drawable> = emptyList()
    private var radialMenuButtonHoverOvals: List<GradientDrawable> = emptyList()
    private var radialMenuLabelViews: List<TextView?> = emptyList()
    private var radialMenuLabelBgs: List<GradientDrawable?> = emptyList()
    private var radialMenuHubView: FrameLayout? = null
    private var radialMenuHubBg: GradientDrawable? = null
    private var radialMenuHubRipple: RippleDrawable? = null
    private var radialMenuHubIcon: ImageView? = null
    private var radialMenuTitlePill: LinearLayout? = null
    private var radialMenuTitlePillAddedToWm: Boolean = false
    private var radialMenuTitlePillBg: GradientDrawable? = null
    private var radialMenuTitlePillParams: WindowManager.LayoutParams? = null
    private var radialMenuTitleIcon: ImageView? = null
    private var radialMenuTitleText: TextView? = null
    private var radialMenuNormalIconTint: Int = Color.WHITE
    private var radialMenuHoverIconTint: Int = Color.WHITE
    private var radialMenuHubBorderNormal: Int = 0
    private var radialMenuHubBorderActive: Int = 0
    private var radialMenuAccentColor: Int = 0
    private var radialMenuTitlePillIconTint: Int = 0
    private var radialMenuElevationScale: Float = 1f
    private var radialMenuButtonNormalElevationPx: Float = 0f
    private var radialMenuButtonHoverElevationPx: Float = 0f
    private var radialMenuHubBaseElevationPx: Float = 0f
    private var radialMenuTitlePillBaseElevationPx: Float = 0f
    private var radialMenuDismissAnimator: ValueAnimator? = null
    private var radialMenuCancelDeadzonePx = 0f
    private var radialMenuButtonHitRadiusPx = 0f
    private var radialMenuOuterCaptureRadiusPx = 0f
    private var radialMenuMaxHubPullPx = 0f

    // 热路径复用的基本类型临时缓冲，消除退场动画、拖动悬停与坐标查询的每帧堆分配
    private val radialDismissFrameOut = FloatArray(3)
    private val radialOverlayScreenLoc = IntArray(2)
    private val ballOffsetOut = FloatArray(2)
    private val radialOriginOut = FloatArray(2)

    private val stateHost: RadialMenuStateHost = object : RadialMenuStateHost {
        override val interactionMode: BallRadialInteractionMode
            get() = hotPrefs.ballRadialInteractionMode

        override val keepOpenRepeatable: Boolean
            get() = hotPrefs.ballRadialKeepOpenRepeatable

        override fun areAnimatorsEnabled(): Boolean = ValueAnimator.areAnimatorsEnabled()

        override fun requestShow(dragSession: Boolean, kind: RadialMenuKind) {
            show(dragSession = dragSession, kind = kind)
        }

        override fun setOverlayTouchable(touchable: Boolean): Boolean =
            setRadialMenuOverlayTouchable(touchable)

        override fun setHoverVisual(index: Int, hovered: Boolean) {
            setRadialHoverVisual(index, hovered)
        }

        override fun showOrUpdateTitlePill(action: PadAction, alreadyAttached: Boolean): Boolean =
            showOrUpdateRadialTitlePill(action = action, alreadyAttached = alreadyAttached)

        override fun hideTitlePill(immediate: Boolean, expectedGeneration: Int, wasAttached: Boolean) {
            removeRadialTitlePillWindow(
                immediate = immediate,
                expectedGeneration = expectedGeneration,
                wasAttached = wasAttached,
            )
        }

        override fun animateRepeatablePressBounce(actionIndex: Int) {
            animateRepeatablePressBounce(radialMenuButtonViews.getOrNull(actionIndex))
        }

        override fun startDismissAnimation(generation: Int, wasBoundToBall: Boolean, selectedIndex: Int) {
            startRadialDismissAnimation(
                gen = generation,
                boundToBall = wasBoundToBall,
                selectedIndex = selectedIndex,
            )
        }

        override fun onDismissImmediate(wasBoundToBall: Boolean) {
            val overlay = radialMenuOverlay
            val containers = radialMenuItemContainers
            val btnViews = radialMenuButtonViews
            val hub = radialMenuHubView
            val hubIcon = radialMenuHubIcon
            radialMenuDismissAnimator?.let { anim ->
                radialMenuDismissAnimator = null
                anim.cancel()
            }
            overlay?.animate()?.cancel()
            containers.forEach { it.animate().cancel() }
            btnViews.forEach { it.animate().cancel() }
            hub?.animate()?.cancel()
            hubIcon?.animate()?.cancel()
            clearRadialViewRefs()
            if (wasBoundToBall) {
                host.onBallBoundRestore(animated = false)
            }
            if (overlay != null) {
                host.windowManager?.let { wm ->
                    runCatching { wm.removeViewImmediate(overlay) }.onFailure { runCatching { wm.removeView(overlay) } }
                }
            }
        }

        override fun onClearOverlayAfterAnimatedDismiss() {
            val overlay = radialMenuOverlay
            clearRadialViewRefs()
            if (overlay != null) {
                host.windowManager?.let { wm -> runCatching { wm.removeView(overlay) } }
            }
        }

        override fun onBallBoundOpen(dragSession: Boolean) = host.onBallBoundOpen(dragSession = dragSession)
        override fun onBallBoundRestore(animated: Boolean) = host.onBallBoundRestore(animated = animated)
        override fun onBallBoundTransitionToTapMode() = host.onBallBoundTransitionToTapMode()
        override fun onStandaloneHubBorderNormal() {
            radialMenuHubBg?.setStroke(maxOf(1, dp(1)), radialMenuHubBorderNormal)
        }
        override fun onNonDragSessionOpened() = host.onNonDragSessionOpened()
        override fun clearBallHubPull() = host.clearBallHubPull()
        override fun syncTorchCallbackSubscription() = host.syncTorchCallbackSubscription()
        override fun performAction(action: PadAction, withHaptic: Boolean) =
            host.performAction(action, withHaptic = withHaptic)

        override fun haptic(actionIndex: Int) = host.haptic(radialMenuButtonViews.getOrNull(actionIndex))
        override fun hapticLatch(actionIndex: Int) = host.hapticLatch(radialMenuButtonViews.getOrNull(actionIndex))
        override fun hapticEdgeTick() = host.hapticEdgeTick(radialMenuOverlay)
        override fun hapticCancel() = host.hapticCancel()
        override fun hapticHub() = host.haptic(radialMenuHubView)
    }

    private val stateEngine: RadialMenuStateEngine = RadialMenuStateEngine(
        host = stateHost,
        scheduler = HandlerGestureDispatchScheduler(handler),
        clock = GestureClock { SystemClock.uptimeMillis() },
    )

    override val isOpen: Boolean
        get() = stateEngine.isOpen

    val isQuickToolsOpen: Boolean
        get() = stateEngine.isQuickToolsOpen

    override val isBoundToBall: Boolean
        get() = stateEngine.boundToBall

    override val isDragSession: Boolean
        get() = stateEngine.dragSession

    val isPassThroughActive: Boolean
        get() = stateEngine.passThroughActive

    val activeKind: RadialMenuKind?
        get() = stateEngine.activeKind

    internal val overlayViewForTest: View?
        get() = radialMenuOverlay

    internal val hubViewForTest: View?
        get() = radialMenuHubView

    internal val itemButtonViewsForTest: List<View>
        get() = radialMenuButtonViews

    internal val activeActionsForTest: List<PadAction>
        get() = stateEngine.actions

    override fun showForBall(dragSession: Boolean, action: PadAction) =
        show(dragSession, kindForAction(action))

    fun kindForAction(action: PadAction): RadialMenuKind = stateEngine.kindForAction(action)

    fun toggle(dragSession: Boolean, kind: RadialMenuKind = RadialMenuKind.QUICK_TOOLS) {
        stateEngine.toggle(dragSession = dragSession, kind = kind)
    }

    fun dismissRotationControl(immediate: Boolean = false) {
        stateEngine.dismissRotationControl(immediate = immediate)
    }

    fun cancelPendingScreenshot() {
        stateEngine.cancelPendingScreenshot()
    }

    fun destroy() {
        stateEngine.destroy()
    }

    /**
     * 结束悬浮球按压拖选会话（手指抬起时调用）。
     * 若当前未处于拖选会话，返回 `false` 供调用方继续常规抬手逻辑；
     * 否则消费本次抬手，按悬停命中 / 混合模式转点按 / 取消收起决策执行并返回 `true`。
     */
    override fun finishDragSessionOnRelease(
        onSessionConsumed: () -> Unit,
        onResetUnboundBall: () -> Unit,
    ): Boolean = stateEngine.finishDragSessionOnRelease(
        onSessionConsumed = onSessionConsumed,
        onResetUnboundBall = onResetUnboundBall,
    )

    private fun dp(v: Int): Int = host.dpToPx(v)

    private fun applyCutoutMode(lp: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun clearRadialViewRefs() {
        radialMenuDismissAnimator?.let { anim ->
            radialMenuDismissAnimator = null
            anim.cancel()
        }
        radialMenuOverlay = null
        radialMenuOverlayParams = null
        radialMenuWindowBounds = null
        radialMenuLayout = null
        radialMenuItemContainers = emptyList()
        radialMenuButtonViews = emptyList()
        radialMenuIconViews = emptyList()
        radialMenuNormalIconTints = emptyList()
        radialMenuButtonNormalBgs = emptyList()
        radialMenuButtonNormalOvals = emptyList()
        radialMenuButtonRipples = emptyList()
        radialMenuButtonHoverBgs = emptyList()
        radialMenuButtonHoverOvals = emptyList()
        radialMenuLabelViews = emptyList()
        radialMenuLabelBgs = emptyList()
        radialMenuHubView = null
        radialMenuHubBg = null
        radialMenuHubRipple = null
        radialMenuHubIcon = null
        radialMenuTitlePill?.let { pill ->
            pill.animate().cancel()
            detachTitlePillFromWm(pill, immediate = true)
        }
        radialMenuTitlePillAddedToWm = false
        radialMenuTitlePill = null
        radialMenuTitlePillBg = null
        radialMenuTitlePillParams = null
        radialMenuTitleIcon = null
        radialMenuTitleText = null
        radialMenuElevationScale = 1f
        radialMenuButtonNormalElevationPx = 0f
        radialMenuButtonHoverElevationPx = 0f
        radialMenuHubBaseElevationPx = 0f
        radialMenuTitlePillBaseElevationPx = 0f
        radialMenuCancelDeadzonePx = 0f
        radialMenuButtonHitRadiusPx = 0f
        radialMenuOuterCaptureRadiusPx = 0f
        radialMenuMaxHubPullPx = 0f
    }

    private fun detachTitlePillFromWm(pill: View, immediate: Boolean) {
        val owned = radialMenuTitlePill === pill && radialMenuTitlePillAddedToWm
        if (!owned && !pill.isAttachedToWindow) return
        host.windowManager?.let { wm ->
            if (immediate) {
                runCatching { wm.removeViewImmediate(pill) }.onFailure { runCatching { wm.removeView(pill) } }
            } else {
                runCatching { wm.removeView(pill) }.onFailure { runCatching { wm.removeViewImmediate(pill) } }
            }
        }
        if (radialMenuTitlePill === pill) {
            radialMenuTitlePillAddedToWm = false
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createSinglePointerClickTouchListener(
        slopPx: Float,
        isActive: () -> Boolean,
        onPressedChanged: ((Boolean) -> Unit)? = null,
        onOutsideTouch: (() -> Unit)? = null,
    ): View.OnTouchListener {
        var activePointerId = MotionEvent.INVALID_POINTER_ID
        fun isWithinBounds(v: View, x: Float, y: Float): Boolean =
            x >= -slopPx && x <= v.width + slopPx && y >= -slopPx && y <= v.height + slopPx

        fun resetPress(v: View) {
            activePointerId = MotionEvent.INVALID_POINTER_ID
            v.isPressed = false
            onPressedChanged?.invoke(false)
        }

        return View.OnTouchListener { v, e ->
            if (!isActive()) {
                resetPress(v)
                return@OnTouchListener false
            }
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                onOutsideTouch?.invoke()
                return@OnTouchListener true
            }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activePointerId = e.getPointerId(0)
                    v.isPressed = true
                    v.drawableHotspotChanged(e.x, e.y)
                    onPressedChanged?.invoke(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (activePointerId == MotionEvent.INVALID_POINTER_ID) return@OnTouchListener true
                    val ptrIdx = e.findPointerIndex(activePointerId)
                    if (ptrIdx < 0) {
                        resetPress(v)
                        return@OnTouchListener true
                    }
                    val x = e.getX(ptrIdx)
                    val y = e.getY(ptrIdx)
                    val inside = isWithinBounds(v, x, y)
                    v.isPressed = inside
                    if (inside) v.drawableHotspotChanged(x, y)
                    onPressedChanged?.invoke(inside)
                    true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (activePointerId == MotionEvent.INVALID_POINTER_ID) return@OnTouchListener true
                    val actionIndex = e.actionIndex
                    if (e.getPointerId(actionIndex) != activePointerId) return@OnTouchListener true
                    val canceled = isPointerUpCanceled(e)
                    val inside = !canceled && isWithinBounds(v, e.getX(actionIndex), e.getY(actionIndex))
                    resetPress(v)
                    if (inside && isActive()) {
                        v.performClick()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (activePointerId == MotionEvent.INVALID_POINTER_ID) return@OnTouchListener true
                    val ptrIdx = e.findPointerIndex(activePointerId)
                    val inside = ptrIdx >= 0 && isWithinBounds(v, e.getX(ptrIdx), e.getY(ptrIdx))
                    resetPress(v)
                    if (inside && isActive()) {
                        v.performClick()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    resetPress(v)
                    true
                }
                else -> activePointerId != MotionEvent.INVALID_POINTER_ID
            }
        }
    }

    private fun removeRadialTitlePillWindow(
        immediate: Boolean,
        expectedGeneration: Int,
        wasAttached: Boolean,
    ) {
        val pill = radialMenuTitlePill ?: return
        if (!wasAttached && !radialMenuTitlePillAddedToWm && !pill.isAttachedToWindow) return
        pill.animate().cancel()
        if (immediate || !ValueAnimator.areAnimatorsEnabled()) {
            detachTitlePillFromWm(pill, immediate = true)
        } else {
            pill.animate()
                .alpha(0f)
                .scaleX(0.94f)
                .scaleY(0.94f)
                .setDuration(105L)
                .setInterpolator(TRANSITION_INTERPOLATOR)
                .withEndAction {
                    if (radialMenuTitlePill !== pill || stateEngine.shouldRemoveTitlePillOnHideAnimationEnd(expectedGeneration)) {
                        // Title pill has FLAG_NOT_TOUCHABLE (no input channel), so synchronous
                        // removeViewImmediate avoids mDyingViews reuse races if immediately re-hovered.
                        detachTitlePillFromWm(pill, immediate = true)
                    }
                }
                .start()
        }
    }

    private fun setRadialMenuOverlayTouchable(touchable: Boolean): Boolean {
        val wm = host.windowManager ?: return false
        val overlay = radialMenuOverlay ?: return false
        val lp = radialMenuOverlayParams ?: return false
        return wm.trySetOverlayTouchable(overlay, lp, touchable)
    }

    override fun dismiss(immediate: Boolean, selectedIndex: Int) {
        stateEngine.dismiss(immediate = immediate, selectedIndex = selectedIndex)
    }

    private fun startRadialDismissAnimation(gen: Int, boundToBall: Boolean, selectedIndex: Int) {
        val overlay = radialMenuOverlay ?: return
        val layout = radialMenuLayout
        val containers = radialMenuItemContainers
        val btnViews = radialMenuButtonViews
        val hub = radialMenuHubView
        val hubIcon = radialMenuHubIcon

        overlay.isClickable = false
        overlay.animate().cancel()
        overlay.alpha = 1f

        val count = if (layout != null) minOf(containers.size, layout.items.size) else 0
        val startTx = FloatArray(count)
        val startTy = FloatArray(count)
        val targetTx = FloatArray(count)
        val targetTy = FloatArray(count)
        val startSx = FloatArray(count)
        val startSy = FloatArray(count)
        val startAlpha = FloatArray(count)
        val retractFactor = if (boundToBall) 0.86f else 1.0f
        if (layout != null) {
            for (i in 0 until count) {
                val container = containers[i]
                val item = layout.items[i]
                container.animate().cancel()
                btnViews.getOrNull(i)?.animate()?.cancel()
                startTx[i] = container.translationX
                startTy[i] = container.translationY
                targetTx[i] = (layout.originX - item.centerX) * retractFactor
                targetTy[i] = (layout.originY - item.centerY) * retractFactor
                startSx[i] = container.scaleX
                startSy[i] = container.scaleY
                startAlpha[i] = container.alpha
            }
        }

        val standaloneHub = if (!boundToBall) hub else null
        val standaloneHubIcon = if (!boundToBall) hubIcon else null
        standaloneHub?.animate()?.cancel()
        standaloneHubIcon?.animate()?.cancel()
        val hubStartSx = standaloneHub?.scaleX ?: 1f
        val hubStartSy = standaloneHub?.scaleY ?: 1f
        val hubStartAlpha = standaloneHub?.alpha ?: 1f
        val hubStartIconRot = standaloneHubIcon?.rotation ?: 45f

        radialMenuDismissAnimator?.let { prev ->
            radialMenuDismissAnimator = null
            prev.cancel()
        }
        var cancelled = false
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = BALL_RADIAL_DISMISS_DURATION_MS
            interpolator = LINEAR_INTERPOLATOR
            addUpdateListener { va ->
                val p = va.animatedFraction
                for (i in 0 until count) {
                    computeRadialDismissItemFrameInto(
                        out = radialDismissFrameOut,
                        globalProgress = p,
                        index = i,
                        itemCount = count,
                        isSelected = i == selectedIndex,
                    )
                    val move = radialDismissFrameOut[0]
                    val scale = radialDismissFrameOut[1]
                    val alpha = radialDismissFrameOut[2]
                    val c = containers[i]
                    c.translationX = startTx[i] + (targetTx[i] - startTx[i]) * move
                    c.translationY = startTy[i] + (targetTy[i] - startTy[i]) * move
                    c.scaleX = startSx[i] * scale
                    c.scaleY = startSy[i] * scale
                    c.alpha = startAlpha[i] * alpha
                }
                if (standaloneHub != null) {
                    computeRadialDismissHubFrameInto(radialDismissFrameOut, p)
                    val hubMove = radialDismissFrameOut[0]
                    val hubScale = radialDismissFrameOut[1]
                    val hubAlpha = radialDismissFrameOut[2]
                    standaloneHub.scaleX = hubStartSx * hubScale
                    standaloneHub.scaleY = hubStartSy * hubScale
                    standaloneHub.alpha = hubStartAlpha * hubAlpha
                    standaloneHubIcon?.rotation = hubStartIconRot * (1f - hubMove)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (radialMenuDismissAnimator === animation) {
                        radialMenuDismissAnimator = null
                    }
                    if (!cancelled && radialMenuOverlay === overlay) {
                        stateEngine.onDismissAnimationFinished(expectedGeneration = gen, cancelled = false)
                    }
                }
            })
        }
        radialMenuDismissAnimator = animator
        animator.start()
    }

    private fun showOrUpdateRadialTitlePill(action: PadAction, alreadyAttached: Boolean): Boolean {
        val wm = host.windowManager ?: return false
        val pill = radialMenuTitlePill ?: return false
        val pillLp = radialMenuTitlePillParams ?: return false
        val bounds = radialMenuWindowBounds ?: return false
        val icon = radialMenuTitleIcon ?: return false
        val text = radialMenuTitleText ?: return false
        icon.setImageResource(action.iconRes)
        icon.setColorFilter(radialMenuTitlePillIconTint)
        text.text = context.getString(action.labelRes)
        val unspec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        pill.measure(unspec, unspec)
        val pillW = pill.measuredWidth.coerceAtLeast(dp(64))
        val pillH = pill.measuredHeight.coerceAtLeast(dp(32))
        val pos = computeRadialTitlePillPosition(
            menuBounds = bounds,
            pillW = pillW,
            pillH = pillH,
            screenW = host.screenW,
            screenH = host.screenH,
            gapPx = dp(8),
            edgeMarginPx = dp(12),
            topSafeMarginPx = dp(36),
        )
        pillLp.x = pos.x
        pillLp.y = pos.y
        if (!alreadyAttached) {
            pill.animate().cancel()
            if (radialMenuTitlePillAddedToWm || pill.isAttachedToWindow) {
                if (runCatching { wm.updateViewLayout(pill, pillLp) }.isFailure && !pill.isAttachedToWindow) {
                    detachTitlePillFromWm(pill, immediate = true)
                    if (runCatching { wm.addView(pill, pillLp) }.isFailure) return false
                    radialMenuTitlePillAddedToWm = true
                }
                if (ValueAnimator.areAnimatorsEnabled()) {
                    pill.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(105L)
                        .setInterpolator(TRANSITION_INTERPOLATOR)
                        .start()
                } else {
                    pill.alpha = 1f
                    pill.scaleX = 1f
                    pill.scaleY = 1f
                }
                return true
            } else {
                if (ValueAnimator.areAnimatorsEnabled()) {
                    pill.alpha = 0f
                    pill.scaleX = 0.94f
                    pill.scaleY = 0.94f
                } else {
                    pill.alpha = 1f
                    pill.scaleX = 1f
                    pill.scaleY = 1f
                }
                val attached = runCatching {
                    wm.addView(pill, pillLp)
                    true
                }.getOrDefault(false)
                if (attached) {
                    radialMenuTitlePillAddedToWm = true
                    if (ValueAnimator.areAnimatorsEnabled()) {
                        pill.animate()
                            .alpha(1f)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(110L)
                            .setInterpolator(TRANSITION_INTERPOLATOR)
                            .start()
                    }
                }
                return attached
            }
        } else {
            if (radialMenuTitlePillAddedToWm || pill.isAttachedToWindow) {
                if (runCatching { wm.updateViewLayout(pill, pillLp) }.isFailure) {
                    if (!pill.isAttachedToWindow) {
                        detachTitlePillFromWm(pill, immediate = true)
                        val readded = runCatching {
                            wm.addView(pill, pillLp)
                            true
                        }.getOrDefault(false)
                        if (readded) radialMenuTitlePillAddedToWm = true
                        return readded
                    }
                    return false
                }
                return true
            }
            val added = runCatching {
                wm.addView(pill, pillLp)
                true
            }.getOrDefault(false)
            if (added) radialMenuTitlePillAddedToWm = true
            return added
        }
    }

    private fun setRadialHoverVisual(index: Int, hovered: Boolean) {
        val btn = radialMenuButtonViews.getOrNull(index) ?: return
        val icon = radialMenuIconViews.getOrNull(index) ?: return
        val bg = if (hovered) radialMenuButtonHoverBgs.getOrNull(index) else radialMenuButtonNormalBgs.getOrNull(index)
        if (bg != null) {
            btn.background = bg
        }
        val normalTint = radialMenuNormalIconTints.getOrNull(index) ?: radialMenuNormalIconTint
        icon.setColorFilter(if (hovered) radialMenuHoverIconTint else normalTint)
        btn.elevation = (if (hovered) radialMenuButtonHoverElevationPx else radialMenuButtonNormalElevationPx) * radialMenuElevationScale
        val targetScale = if (hovered) 1.22f else 1.0f
        btn.animate().cancel()
        if (ValueAnimator.areAnimatorsEnabled()) {
            btn.animate()
                .scaleX(targetScale)
                .scaleY(targetScale)
                .setDuration(if (hovered) 110L else 120L)
                .setInterpolator(if (hovered) OVERSHOOT_130 else null)
                .start()
        } else {
            btn.scaleX = targetScale
            btn.scaleY = targetScale
        }
    }

    override fun updateDragHover(rawX: Float, rawY: Float) {
        val overlay = radialMenuOverlay ?: return
        val layout = radialMenuLayout ?: return
        val bounds = radialMenuWindowBounds ?: return
        val offsetX: Int
        val offsetY: Int
        if (overlay.isLaidOut) {
            overlay.getLocationOnScreen(radialOverlayScreenLoc)
            offsetX = radialOverlayScreenLoc[0] - bounds.left
            offsetY = radialOverlayScreenLoc[1] - bounds.top
        } else {
            offsetX = 0
            offsetY = 0
        }
        val localX = rawX - offsetX
        val localY = rawY - offsetY
        if (stateEngine.boundToBall) {
            val dxPull = localX - layout.originX
            val dyPull = localY - layout.originY
            computeDampedSwipeOffsetInto(ballOffsetOut, dxPull * 0.12f, dyPull * 0.12f, radialMenuMaxHubPullPx)
            host.scheduleBallHubPull(ballOffsetOut[0], ballOffsetOut[1])
        }

        val newIdx = hitTestRadialMenuItem(
            touchX = localX,
            touchY = localY,
            layout = layout,
            cancelDeadzonePx = radialMenuCancelDeadzonePx,
            buttonHitRadiusPx = radialMenuButtonHitRadiusPx,
            outerCaptureRadiusPx = radialMenuOuterCaptureRadiusPx,
        )
        stateEngine.updateDragHoverIndex(newIdx)
    }

    private fun animateRepeatablePressBounce(sourceView: View?) {
        val v = sourceView ?: return
        if (!ValueAnimator.areAnimatorsEnabled()) return
        v.animate().cancel()
        v.animate()
            .scaleX(0.86f)
            .scaleY(0.86f)
            .setDuration(65L)
            .withEndAction {
                v.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(110L)
                    .setInterpolator(OVERSHOOT_130)
                    .start()
            }
            .start()
    }

    /** 实时原地更新已展开环形快捷工具栏的颜色、不透明度与阴影（零闪烁、不重建窗口）。 */
    fun updateAppearance() {
        if (!host.refreshRadialHotPrefs()) return
        if (!stateEngine.isOpen || stateEngine.isDismissing) return

        val dark = host.isDarkTheme()
        val theme = host.resolveCachedServiceTheme(dark)
        val palette = resolveRadialMenuMaterialPalette(
            context = context,
            customColor = hotPrefs.ballRadialColor,
            opacityPercent = hotPrefs.ballRadialOpacityPercent,
            isDark = dark,
            theme = theme,
        )
        val strokePx = maxOf(1, dp(1))
        val activeStrokePx = maxOf(strokePx, dp(2))
        val rippleCsl = host.rippleColorStateList(palette.rippleColor)

        radialMenuNormalIconTint = palette.buttonNormalIconTint
        radialMenuHoverIconTint = palette.buttonHoverIconTint
        radialMenuHubBorderNormal = palette.hubBorderNormal
        radialMenuHubBorderActive = palette.hubBorderActive
        radialMenuAccentColor = palette.accentColor
        radialMenuTitlePillIconTint = palette.titlePillIconTint
        radialMenuElevationScale = palette.elevationScale

        val activeRotMode = host.activeRotationLockMode
        val actions = stateEngine.actions
        val hoveredIdx = stateEngine.hoveredIndex
        val updatedNormalTints = ArrayList<Int>(actions.size)
        for (i in actions.indices) {
            val action = actions[i]
            val isActiveRotation = rotationLockModeForAction(action)?.let { it == activeRotMode } == true
            val normalTint = if (isActiveRotation) palette.buttonActiveIconTint else palette.buttonNormalIconTint
            updatedNormalTints += normalTint

            radialMenuButtonNormalOvals.getOrNull(i)?.apply {
                setColor(if (isActiveRotation) palette.buttonActiveFill else palette.buttonNormalFill)
                setStroke(
                    if (isActiveRotation) activeStrokePx else strokePx,
                    if (isActiveRotation) palette.buttonActiveBorder else palette.buttonNormalBorder,
                )
            }
            radialMenuButtonRipples.getOrNull(i)?.setColor(rippleCsl)
            radialMenuButtonHoverOvals.getOrNull(i)?.apply {
                setColor(palette.buttonHoverFill)
                setStroke(activeStrokePx, palette.buttonHoverBorder)
            }
            val isHovered = i == hoveredIdx
            radialMenuIconViews.getOrNull(i)?.setColorFilter(
                if (isHovered) palette.buttonHoverIconTint else normalTint,
            )
            radialMenuButtonViews.getOrNull(i)?.elevation =
                (if (isHovered) radialMenuButtonHoverElevationPx else radialMenuButtonNormalElevationPx) * palette.elevationScale

            radialMenuLabelViews.getOrNull(i)?.setTextColor(
                if (isActiveRotation) palette.labelActiveTextColor else palette.labelTextColor,
            )
            radialMenuLabelBgs.getOrNull(i)?.apply {
                setColor(palette.labelFill)
                setStroke(1, if (isActiveRotation) palette.labelActiveBorder else palette.labelBorder)
            }
        }
        radialMenuNormalIconTints = updatedNormalTints

        radialMenuHubBg?.apply {
            setColor(palette.hubFill)
            setStroke(
                if (stateEngine.dragSession) activeStrokePx else strokePx,
                if (stateEngine.dragSession) palette.hubBorderActive else palette.hubBorderNormal,
            )
        }
        radialMenuHubRipple?.setColor(rippleCsl)
        radialMenuHubIcon?.setColorFilter(palette.hubIconTint)
        if (!stateEngine.boundToBall) {
            radialMenuHubView?.elevation = radialMenuHubBaseElevationPx * palette.elevationScale
        }

        radialMenuTitlePillBg?.apply {
            setColor(palette.titlePillFill)
            setStroke(strokePx, palette.titlePillBorder)
        }
        radialMenuTitleIcon?.setColorFilter(palette.titlePillIconTint)
        radialMenuTitleText?.setTextColor(palette.titlePillTextColor)
        radialMenuTitlePill?.elevation = radialMenuTitlePillBaseElevationPx * palette.elevationScale
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show(dragSession: Boolean, kind: RadialMenuKind = RadialMenuKind.QUICK_TOOLS) {
        if (host.screenW <= 0 || host.screenH <= 0) {
            host.refreshScreenMetrics()
        }
        val screenW = host.screenW
        val screenH = host.screenH
        if (screenW <= 0 || screenH <= 0) return
        val wm = host.windowManager ?: return

        host.onBeforeShow()
        stateEngine.onBeforeShowNewSession()

        val actions = if (kind == RadialMenuKind.ROTATION_CONTROL) {
            BALL_ROTATION_RADIAL_ACTIONS
        } else {
            hotPrefs.ballRadialSlotActions
                .filter { it != PadAction.NONE && it != PadAction.QUICK_TOOLS }
                .ifEmpty { BALL_RADIAL_DEFAULT_SLOTS.take(BALL_RADIAL_SLOT_DEFAULT_COUNT) }
        }

        val hasBoundBall = host.hasBoundFloatingBall
        val ballFrameSize: Int
        val originX: Float
        val originY: Float
        if (hasBoundBall) {
            ballFrameSize = host.resolveBoundBallOriginPx(radialOriginOut)
            originX = radialOriginOut[0]
            originY = radialOriginOut[1]
        } else {
            ballFrameSize = host.currentBallFrameSizePx()
            originX = screenW * 0.5f
            originY = screenH * 0.5f
        }

        val btnSizeDp = resolveBallRadialButtonSizeDp(hotPrefs.ballRadialRadiusDp)
        val btnSizePx = dp(btnSizeDp)
        val iconSizePx = (btnSizePx * 0.48f).roundToInt().coerceAtLeast(dp(16))
        val minGapPx = dp(resolveBallRadialMinGapDp(hotPrefs.ballRadialRadiusDp)).toFloat()
        val hubSizePx = if (hasBoundBall) ballFrameSize else dp(52)
        val layout = computeRadialMenuLayout(
            originX = originX,
            originY = originY,
            itemCount = actions.size,
            radiusPx = dp(hotPrefs.ballRadialRadiusDp).toFloat(),
            buttonSizePx = btnSizePx.toFloat(),
            minGapPx = minGapPx,
            screenW = screenW,
            screenH = screenH,
            edgeMarginPx = dp(14).toFloat(),
            topSafeMarginPx = dp(42).toFloat(),
            bottomSafeMarginPx = dp(42).toFloat(),
            hubRadiusPx = hubSizePx * 0.5f,
        )
        if (layout.items.isEmpty()) return

        val dark = host.isDarkTheme()
        val theme = host.resolveCachedServiceTheme(dark)
        val palette = resolveRadialMenuMaterialPalette(
            context = context,
            customColor = hotPrefs.ballRadialColor,
            opacityPercent = hotPrefs.ballRadialOpacityPercent,
            isDark = dark,
            theme = theme,
        )
        val strokePx = maxOf(1, dp(1))
        val activeStrokePx = maxOf(strokePx, dp(2))
        val sansMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val rippleCsl = host.rippleColorStateList(palette.rippleColor)
        val btnNormalElevPx = dp(6).toFloat()
        val btnHoverElevPx = dp(10).toFloat()
        val hubBaseElevPx = dp(4).toFloat()
        val titlePillBaseElevPx = dp(8).toFloat()

        radialMenuNormalIconTint = palette.buttonNormalIconTint
        radialMenuHoverIconTint = palette.buttonHoverIconTint
        radialMenuHubBorderNormal = palette.hubBorderNormal
        radialMenuHubBorderActive = palette.hubBorderActive
        radialMenuAccentColor = palette.accentColor
        radialMenuTitlePillIconTint = palette.titlePillIconTint
        radialMenuElevationScale = palette.elevationScale
        radialMenuButtonNormalElevationPx = btnNormalElevPx
        radialMenuButtonHoverElevationPx = btnHoverElevPx
        radialMenuHubBaseElevationPx = hubBaseElevPx
        radialMenuTitlePillBaseElevationPx = titlePillBaseElevPx

        val showLabels = hotPrefs.ballRadialShowLabels
        val containerW = if (showLabels) maxOf(btnSizePx, dp(72)) else btnSizePx
        val labelHeightEst = dp(20)
        val labelGapPx = dp(4)
        val bottomLabelFlipMarginPx = dp(10)
        val bounds = computeRadialMenuWindowBounds(
            layout = layout,
            hubSizePx = hubSizePx,
            buttonSizePx = btnSizePx,
            itemContainerWidthPx = containerW,
            showLabels = showLabels,
            labelHeightPx = labelHeightEst,
            labelGapPx = labelGapPx,
            bottomLabelFlipMarginPx = bottomLabelFlipMarginPx,
            shadowPadPx = dp(14),
            screenW = screenW,
            screenH = screenH,
        )

        val hubSlop = resolveBallTapSlopPx(host.scaledTouchSlopPx, dp(10).toFloat())
        // 独立紧凑卫星环窗（尺寸与位置创建后固定不变，彻底避免 Android SurfaceFlinger 缩放位移竞态造成的悬浮球乱飞）
        val overlayHost = FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            clipChildren = false
            clipToPadding = false
            isClickable = true
            isFocusable = false
            setOnTouchListener(
                createSinglePointerClickTouchListener(
                    slopPx = hubSlop,
                    isActive = { radialMenuOverlay === this },
                    onOutsideTouch = { stateEngine.onOutsideTouch() },
                ),
            )
            setOnClickListener { v ->
                if (radialMenuOverlay !== v) return@setOnClickListener
                dismiss(immediate = false)
            }
        }

        // 中心交互热区：悬浮球可见时完全透明镂空（直接透出原地变身 × 的真实悬浮球，零重复遮盖）；触控板展开时回退为独立半透明中心环
        var standaloneHubBg: GradientDrawable? = null
        var standaloneHubRipple: RippleDrawable? = null
        var standaloneHubIcon: ImageView? = null
        var hubActivePointerId = MotionEvent.INVALID_POINTER_ID
        var hubDownX = 0f
        var hubDownY = 0f
        var hubDragged = false
        val tapOnlyHubTouchListener = createSinglePointerClickTouchListener(
            slopPx = hubSlop,
            isActive = { radialMenuOverlay === overlayHost },
            onPressedChanged = if (hasBoundBall) { pressed -> host.onBallBoundHubPressChanged(pressed) } else null,
        )
        val hubView = FrameLayout(context).apply {
            isClickable = true
            contentDescription = context.getString(R.string.radial_hub_close_desc)
            if (!hasBoundBall) {
                val hubBg = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(palette.hubFill)
                    setStroke(
                        if (dragSession) activeStrokePx else strokePx,
                        if (dragSession) palette.hubBorderActive else palette.hubBorderNormal,
                    )
                }
                val hubMask = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.WHITE)
                }
                val hubRipple = RippleDrawable(rippleCsl, hubBg, hubMask)
                val hubIcon = ImageView(context).apply {
                    setImageResource(R.drawable.ic_lu_plus)
                    rotation = 45f
                    setColorFilter(palette.hubIconTint)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                background = hubRipple
                elevation = hubBaseElevPx * palette.elevationScale
                addView(hubIcon, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
                standaloneHubBg = hubBg
                standaloneHubRipple = hubRipple
                standaloneHubIcon = hubIcon
            } else {
                background = null
                elevation = 0f
            }
            setOnTouchListener { v, e ->
                if (radialMenuOverlay !== overlayHost) return@setOnTouchListener false
                if (hotPrefs.ballRadialInteractionMode == BallRadialInteractionMode.TAP_ONLY) {
                    return@setOnTouchListener tapOnlyHubTouchListener.onTouch(v, e)
                }
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        hubActivePointerId = e.getPointerId(0)
                        hubDownX = eventRawX(e, 0)
                        hubDownY = eventRawY(e, 0)
                        hubDragged = false
                        stateEngine.onHubDragDown()
                        if (hasBoundBall) {
                            host.onBallBoundHubPressChanged(pressed = true)
                        }
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (hubActivePointerId == MotionEvent.INVALID_POINTER_ID) return@setOnTouchListener true
                        val ptrIdx = e.findPointerIndex(hubActivePointerId)
                        if (ptrIdx < 0) {
                            val wasDragged = hubDragged
                            hubActivePointerId = MotionEvent.INVALID_POINTER_ID
                            hubDragged = false
                            if (hasBoundBall) {
                                host.onBallBoundHubDragCancel(wasDragged = wasDragged)
                            }
                            stateEngine.onHubDragCancel(wasDragged = wasDragged)
                            return@setOnTouchListener true
                        }
                        val rawX = eventRawX(e, ptrIdx)
                        val rawY = eventRawY(e, ptrIdx)
                        val d = hypot(rawX - hubDownX, rawY - hubDownY)
                        if (!hubDragged && d > hubSlop) {
                            hubDragged = true
                            if (hasBoundBall) {
                                host.onBallBoundHubDragStart()
                            } else {
                                standaloneHubBg?.setStroke(activeStrokePx, radialMenuHubBorderActive)
                            }
                        }
                        if (hubDragged) {
                            updateDragHover(rawX, rawY)
                        }
                        true
                    }
                    MotionEvent.ACTION_POINTER_UP -> {
                        if (hubActivePointerId == MotionEvent.INVALID_POINTER_ID) return@setOnTouchListener true
                        val actionIndex = e.actionIndex
                        if (e.getPointerId(actionIndex) != hubActivePointerId) return@setOnTouchListener true
                        val wasDragged = hubDragged
                        hubActivePointerId = MotionEvent.INVALID_POINTER_ID
                        hubDragged = false
                        if (isPointerUpCanceled(e)) {
                            if (hasBoundBall) {
                                host.onBallBoundHubDragCancel(wasDragged = wasDragged)
                            }
                            stateEngine.onHubDragCancel(wasDragged = wasDragged)
                        } else {
                            if (wasDragged) {
                                updateDragHover(eventRawX(e, actionIndex), eventRawY(e, actionIndex))
                            }
                            if (hasBoundBall) {
                                host.onBallBoundHubDragEnd(animated = true)
                            }
                            if (!wasDragged) {
                                v.performClick()
                            }
                            stateEngine.onHubDragRelease(wasDragged = wasDragged)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (hubActivePointerId == MotionEvent.INVALID_POINTER_ID) return@setOnTouchListener true
                        val ptrIdx = e.findPointerIndex(hubActivePointerId)
                        val wasDragged = hubDragged
                        hubActivePointerId = MotionEvent.INVALID_POINTER_ID
                        hubDragged = false
                        if (ptrIdx < 0) {
                            if (hasBoundBall) {
                                host.onBallBoundHubDragCancel(wasDragged = wasDragged)
                            }
                            stateEngine.onHubDragCancel(wasDragged = wasDragged)
                        } else {
                            if (wasDragged) {
                                updateDragHover(eventRawX(e, ptrIdx), eventRawY(e, ptrIdx))
                            }
                            if (hasBoundBall) {
                                host.onBallBoundHubDragEnd(animated = true)
                            }
                            if (!wasDragged) {
                                v.performClick()
                            }
                            stateEngine.onHubDragRelease(wasDragged = wasDragged)
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        if (hubActivePointerId == MotionEvent.INVALID_POINTER_ID && !hubDragged) {
                            return@setOnTouchListener true
                        }
                        val wasDragged = hubDragged
                        hubActivePointerId = MotionEvent.INVALID_POINTER_ID
                        hubDragged = false
                        if (hasBoundBall) {
                            host.onBallBoundHubDragCancel(wasDragged = wasDragged)
                        }
                        stateEngine.onHubDragCancel(wasDragged = wasDragged)
                        true
                    }
                    else -> false
                }
            }
            setOnClickListener {
                if (radialMenuOverlay !== overlayHost) return@setOnClickListener
                if (hotPrefs.ballRadialInteractionMode == BallRadialInteractionMode.TAP_ONLY) {
                    host.haptic(it)
                    dismiss(immediate = false)
                }
            }
        }
        @SuppressLint("RtlHardcoded")
        val topLeft = Gravity.TOP or Gravity.LEFT
        overlayHost.addView(
            hubView,
            FrameLayout.LayoutParams(hubSizePx, hubSizePx, topLeft).apply {
                leftMargin = (layout.originX - hubSizePx * 0.5f).roundToInt() - bounds.left
                topMargin = (layout.originY - hubSizePx * 0.5f).roundToInt() - bounds.top
            },
        )

        // Radial Action Items
        val containers = ArrayList<View>(actions.size)
        val btnViews = ArrayList<FrameLayout>(actions.size)
        val iconViews = ArrayList<ImageView>(actions.size)
        val normalIconTints = ArrayList<Int>(actions.size)
        val normalBgs = ArrayList<Drawable>(actions.size)
        val normalOvals = ArrayList<GradientDrawable>(actions.size)
        val buttonRipples = ArrayList<RippleDrawable>(actions.size)
        val hoverBgs = ArrayList<Drawable>(actions.size)
        val hoverOvals = ArrayList<GradientDrawable>(actions.size)
        val labelViews = ArrayList<TextView?>(actions.size)
        val labelBgs = ArrayList<GradientDrawable?>(actions.size)

        val activeRotMode = host.activeRotationLockMode
        actions.forEachIndexed { i, action ->
            val item = layout.items[i]
            val isActiveRotation = rotationLockModeForAction(action)?.let { it == activeRotMode } == true
            val normalTint = if (isActiveRotation) palette.buttonActiveIconTint else palette.buttonNormalIconTint
            val normalOval = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (isActiveRotation) palette.buttonActiveFill else palette.buttonNormalFill)
                setStroke(
                    if (isActiveRotation) activeStrokePx else strokePx,
                    if (isActiveRotation) palette.buttonActiveBorder else palette.buttonNormalBorder,
                )
            }
            val maskOval = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            val normalRipple = RippleDrawable(rippleCsl, normalOval, maskOval)
            val hoverOval = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(palette.buttonHoverFill)
                setStroke(activeStrokePx, palette.buttonHoverBorder)
            }

            val iv = ImageView(context).apply {
                setImageResource(action.iconRes)
                setColorFilter(normalTint)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val btn = FrameLayout(context).apply {
                background = normalRipple
                elevation = btnNormalElevPx * palette.elevationScale
                isClickable = true
                contentDescription = context.getString(action.labelRes)
                addView(iv, FrameLayout.LayoutParams(iconSizePx, iconSizePx, Gravity.CENTER))
                setOnTouchListener(
                    createSinglePointerClickTouchListener(
                        slopPx = hubSlop,
                        isActive = { radialMenuOverlay === overlayHost },
                    ),
                )
                setOnClickListener {
                    if (radialMenuOverlay !== overlayHost) return@setOnClickListener
                    stateEngine.executeAction(
                        action = action,
                        fromDragRelease = false,
                        actionIndex = i,
                    )
                }
            }

            val labelAbove = showLabels && (item.centerY + btnSizePx * 0.5f + labelGapPx + labelHeightEst > screenH - bottomLabelFlipMarginPx)
            val itemCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                clipChildren = false
                clipToPadding = false
            }

            var labelBg: GradientDrawable? = null
            val labelView = if (showLabels) {
                val bg = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(8).toFloat()
                    setColor(palette.labelFill)
                    setStroke(1, if (isActiveRotation) palette.labelActiveBorder else palette.labelBorder)
                }
                labelBg = bg
                TextView(context).apply {
                    text = context.getString(radialItemLabelRes(action))
                    textSize = 10.5f
                    typeface = sansMedium
                    setTextColor(if (isActiveRotation) palette.labelActiveTextColor else palette.labelTextColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    maxWidth = dp(72)
                    gravity = Gravity.CENTER
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                    background = bg
                }
            } else {
                null
            }

            if (labelAbove && labelView != null) {
                itemCol.addView(
                    labelView,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, labelHeightEst).apply {
                        bottomMargin = labelGapPx
                    },
                )
            }
            itemCol.addView(btn, LinearLayout.LayoutParams(btnSizePx, btnSizePx))
            if (!labelAbove && labelView != null) {
                itemCol.addView(
                    labelView,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = labelGapPx
                    },
                )
            }

            val leftMargin = (item.centerX - containerW * 0.5f).roundToInt() - bounds.left
            val topMargin = (
                if (labelAbove) {
                    item.centerY - btnSizePx * 0.5f - labelHeightEst - labelGapPx
                } else {
                    item.centerY - btnSizePx * 0.5f
                }
                ).roundToInt() - bounds.top
            val itemLp = FrameLayout.LayoutParams(containerW, ViewGroup.LayoutParams.WRAP_CONTENT, topLeft).apply {
                this.leftMargin = leftMargin
                this.topMargin = topMargin
            }
            overlayHost.addView(itemCol, itemLp)

            containers += itemCol
            btnViews += btn
            iconViews += iv
            normalIconTints += normalTint
            normalBgs += normalRipple
            normalOvals += normalOval
            buttonRipples += normalRipple
            hoverBgs += hoverOval
            hoverOvals += hoverOval
            labelViews += labelView
            labelBgs += labelBg
        }

        // 划选动作名称浮窗（独立不可触控小浮窗，仅在手指悬停/滑向具体按钮时显示，绝不扩大拦截区域）
        val titleIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_lu_layout_grid)
            setColorFilter(palette.titlePillIconTint)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val titleText = TextView(context).apply {
            text = ""
            textSize = 13.5f
            typeface = sansMedium
            setTextColor(palette.titlePillTextColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val titlePillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(20).toFloat()
            setColor(palette.titlePillFill)
            setStroke(strokePx, palette.titlePillBorder)
        }
        val titlePill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
            elevation = titlePillBaseElevPx * palette.elevationScale
            background = titlePillBg
            addView(titleIcon, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(8) })
            addView(titleText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val titlePillLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = topLeft
            windowAnimations = 0
            applyCutoutMode(this)
        }

        val activeLp = WindowManager.LayoutParams(
            bounds.width,
            bounds.height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = topLeft
            x = bounds.left
            y = bounds.top
            windowAnimations = 0
            applyCutoutMode(this)
        }
        val added = runCatching {
            wm.addView(overlayHost, activeLp)
            true
        }.getOrDefault(false)
        if (!added) return

        radialMenuOverlay = overlayHost
        radialMenuOverlayParams = activeLp
        radialMenuWindowBounds = bounds
        radialMenuLayout = layout
        radialMenuItemContainers = containers
        radialMenuButtonViews = btnViews
        radialMenuIconViews = iconViews
        radialMenuNormalIconTints = normalIconTints
        radialMenuButtonNormalBgs = normalBgs
        radialMenuButtonNormalOvals = normalOvals
        radialMenuButtonRipples = buttonRipples
        radialMenuButtonHoverBgs = hoverBgs
        radialMenuButtonHoverOvals = hoverOvals
        radialMenuLabelViews = labelViews
        radialMenuLabelBgs = labelBgs
        radialMenuHubView = hubView
        radialMenuHubBg = standaloneHubBg
        radialMenuHubRipple = standaloneHubRipple
        radialMenuHubIcon = standaloneHubIcon
        radialMenuTitlePillAddedToWm = false
        radialMenuTitlePill = titlePill
        radialMenuTitlePillBg = titlePillBg
        radialMenuTitlePillParams = titlePillLp
        radialMenuTitleIcon = titleIcon
        radialMenuTitleText = titleText
        radialMenuCancelDeadzonePx = resolveRadialCancelDeadzone(
            layout, maxOf(dp(20).toFloat(), hubSizePx * 0.40f), btnSizePx * 0.5f,
        )
        radialMenuButtonHitRadiusPx = btnSizePx * 0.72f
        val maxItemDist = layout.items.maxOfOrNull {
            hypot(it.centerX - layout.originX, it.centerY - layout.originY)
        } ?: dp(hotPrefs.ballRadialRadiusDp).toFloat()
        radialMenuOuterCaptureRadiusPx = maxOf(
            dp(hotPrefs.ballRadialRadiusDp) + btnSizePx * 2.2f,
            maxItemDist + btnSizePx * 1.5f,
        )
        radialMenuMaxHubPullPx = dp(4).toFloat()

        stateEngine.onSessionAttached(
            kind = kind,
            boundToBall = hasBoundBall,
            dragSession = dragSession,
            actions = actions,
        )

        if (!hasBoundBall && ValueAnimator.areAnimatorsEnabled()) {
            overlayHost.alpha = 1f
            hubView.alpha = 0f
            hubView.scaleX = 0.6f
            hubView.scaleY = 0.6f
            hubView.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150L).start()
        }

        val bloomFactor = if (hasBoundBall) 0.56f else 1f
        if (ValueAnimator.areAnimatorsEnabled()) {
            containers.forEachIndexed { idx, container ->
                val item = layout.items[idx]
                container.translationX = (layout.originX - item.centerX) * bloomFactor
                container.translationY = (layout.originY - item.centerY) * bloomFactor
                container.alpha = 0f
                container.scaleX = 0.42f
                container.scaleY = 0.42f
                container.animate()
                    .translationX(0f)
                    .translationY(0f)
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setStartDelay(10L * idx)
                    .setDuration(165L)
                    .setInterpolator(OVERSHOOT_130)
                    .start()
            }
        }
    }
}
