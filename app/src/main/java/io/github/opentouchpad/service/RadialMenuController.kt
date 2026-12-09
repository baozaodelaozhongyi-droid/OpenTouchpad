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
import io.github.opentouchpad.isBallRadialRepeatableAction
import io.github.opentouchpad.radialItemLabelRes
import io.github.opentouchpad.resolveBallRadialButtonSizeDp
import io.github.opentouchpad.resolveBallRadialMinGapDp
import io.github.opentouchpad.resolveBallTapSlopPx
import io.github.opentouchpad.resolveRadialMenuMaterialPalette
import io.github.opentouchpad.rotationLockModeForAction
import io.github.opentouchpad.shouldShowRadialTitlePill
import kotlin.math.hypot
import kotlin.math.roundToInt

internal enum class RadialMenuKind {
    QUICK_TOOLS,
    ROTATION_CONTROL,
}

internal enum class RadialToggleDecision {
    DISMISS,
    OPEN,
}

internal enum class RadialDragReleaseOutcome {
    EXECUTE_HOVERED,
    TRANSITION_TO_TAP_MODE,
    CANCEL_AND_DISMISS,
}

internal enum class RadialActionExecutionPlan {
    OPEN_ROTATION_CONTROL,
    DISMISS_IMMEDIATE_AND_DELAY_SCREENSHOT,
    KEEP_OPEN_PAGE_TURN_PASS_THROUGH,
    KEEP_OPEN_PERFORM_DIRECT,
    DISMISS_IMMEDIATE_AND_PERFORM,
    DISMISS_ANIMATED_AND_PERFORM,
}

internal fun radialKindForAction(action: PadAction): RadialMenuKind =
    if (action == PadAction.ROTATION_CONTROL) RadialMenuKind.ROTATION_CONTROL else RadialMenuKind.QUICK_TOOLS

internal fun resolveRadialToggleDecision(
    isOpen: Boolean,
    isDismissing: Boolean,
    activeKind: RadialMenuKind?,
    requestedKind: RadialMenuKind,
): RadialToggleDecision =
    if (isOpen && !isDismissing && activeKind == requestedKind) {
        RadialToggleDecision.DISMISS
    } else {
        RadialToggleDecision.OPEN
    }

internal fun resolveRadialDragReleaseOutcome(
    hoveredIndex: Int,
    actionCount: Int,
    interactionMode: BallRadialInteractionMode,
    enteredItem: Boolean,
): RadialDragReleaseOutcome = when {
    hoveredIndex in 0 until actionCount -> RadialDragReleaseOutcome.EXECUTE_HOVERED
    interactionMode == BallRadialInteractionMode.HYBRID && !enteredItem ->
        RadialDragReleaseOutcome.TRANSITION_TO_TAP_MODE
    else -> RadialDragReleaseOutcome.CANCEL_AND_DISMISS
}

internal fun isRadialPageTurnAction(action: PadAction): Boolean =
    action == PadAction.PAGE_UP ||
        action == PadAction.PAGE_DOWN ||
        action == PadAction.PAGE_LEFT ||
        action == PadAction.PAGE_RIGHT

internal fun resolveRadialActionExecutionPlan(
    action: PadAction,
    fromDragRelease: Boolean,
    keepOpenRepeatable: Boolean,
    hasOverlay: Boolean,
): RadialActionExecutionPlan = when {
    action == PadAction.ROTATION_CONTROL -> RadialActionExecutionPlan.OPEN_ROTATION_CONTROL
    action == PadAction.SCREENSHOT -> RadialActionExecutionPlan.DISMISS_IMMEDIATE_AND_DELAY_SCREENSHOT
    !fromDragRelease && keepOpenRepeatable && isBallRadialRepeatableAction(action) -> {
        if (isRadialPageTurnAction(action) && hasOverlay) {
            RadialActionExecutionPlan.KEEP_OPEN_PAGE_TURN_PASS_THROUGH
        } else {
            RadialActionExecutionPlan.KEEP_OPEN_PERFORM_DIRECT
        }
    }
    action == PadAction.MINIMIZE -> RadialActionExecutionPlan.DISMISS_IMMEDIATE_AND_PERFORM
    else -> RadialActionExecutionPlan.DISMISS_ANIMATED_AND_PERFORM
}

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
 * 悬浮球环形快捷工具栏 & 环形旋转控制独立控制器：
 * - 管理紧凑固定边界卫星环窗与独立不可触控动作标题浮窗（均开启硬件加速）；
 * - 统一承载弹出、划选悬停、松手决策、混合模式转点按、原地调色刷新、退场动画与翻页穿透状态；
 * - 通过窄宿主接口 [RadialMenuHost] 与悬浮球视觉层及服务动作派发解耦，热路径零堆分配。
 */
internal class RadialMenuController(
    private val context: Context,
    private val handler: Handler,
    private val hotPrefs: HotPrefsCache,
    private val host: RadialMenuHost,
) {
    companion object {
        private const val SCREENSHOT_DISMISS_DELAY_MS = 120L
        private const val PAGE_TURN_RESTORE_DELAY_MS = 280L
        private const val OUTSIDE_TOUCH_GUARD_MS = 160L

        private val LINEAR_INTERPOLATOR = LinearInterpolator()
        private val OVERSHOOT_130 = OvershootInterpolator(1.3f)
        private val TRANSITION_INTERPOLATOR = PathInterpolator(0.2f, 0f, 0f, 1f)
    }

    private var radialMenuOverlay: FrameLayout? = null
    private var radialMenuOverlayParams: WindowManager.LayoutParams? = null
    private var radialMenuActiveKind: RadialMenuKind? = null
    private var radialMenuBoundToBall = false
    private var radialMenuWindowBounds: RadialMenuWindowBounds? = null
    private var radialMenuOpenedAtMs: Long = 0L
    private var radialMenuPassThroughActive = false
    private var pendingRadialPageTurnAction: PadAction? = null
    private var radialMenuLayout: RadialMenuLayout? = null
    private var radialMenuActions: List<PadAction> = emptyList()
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
    private var radialMenuTitlePillBg: GradientDrawable? = null
    private var radialMenuTitlePillParams: WindowManager.LayoutParams? = null
    private var radialMenuTitlePillAttached = false
    private var radialMenuTitlePillGeneration = 0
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
    private var radialMenuDragSession = false
    private var radialMenuDragEnteredItem = false
    private var radialMenuHoveredIndex = -1
    private var radialMenuDismissing = false
    private var radialMenuGeneration = 0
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

    private val radialScreenshotRunnable: Runnable = Runnable {
        host.performAction(PadAction.SCREENSHOT, withHaptic = false)
    }
    private val radialPageTurnRestoreRunnable: Runnable = Runnable {
        radialMenuPassThroughActive = false
        setRadialMenuOverlayTouchable(true)
    }
    private val radialPageTurnDispatchRunnable: Runnable = Runnable {
        val act = pendingRadialPageTurnAction ?: return@Runnable
        pendingRadialPageTurnAction = null
        host.performAction(act, withHaptic = false)
        handler.removeCallbacks(radialPageTurnRestoreRunnable)
        handler.postDelayed(radialPageTurnRestoreRunnable, PAGE_TURN_RESTORE_DELAY_MS)
    }

    val isOpen: Boolean
        get() = radialMenuOverlay != null

    val isQuickToolsOpen: Boolean
        get() = radialMenuOverlay != null &&
            !radialMenuDismissing &&
            radialMenuActiveKind == RadialMenuKind.QUICK_TOOLS

    val isBoundToBall: Boolean
        get() = radialMenuBoundToBall

    val isDragSession: Boolean
        get() = radialMenuDragSession

    val isPassThroughActive: Boolean
        get() = radialMenuPassThroughActive

    val activeKind: RadialMenuKind?
        get() = radialMenuActiveKind

    fun kindForAction(action: PadAction): RadialMenuKind = radialKindForAction(action)

    fun toggle(dragSession: Boolean, kind: RadialMenuKind = RadialMenuKind.QUICK_TOOLS) {
        when (
            resolveRadialToggleDecision(
                isOpen = radialMenuOverlay != null,
                isDismissing = radialMenuDismissing,
                activeKind = radialMenuActiveKind,
                requestedKind = kind,
            )
        ) {
            RadialToggleDecision.DISMISS -> dismiss(immediate = false)
            RadialToggleDecision.OPEN -> show(dragSession = dragSession, kind = kind)
        }
    }

    fun dismissRotationControl(immediate: Boolean = false) {
        if (radialMenuActiveKind == RadialMenuKind.ROTATION_CONTROL) {
            dismiss(immediate = immediate)
        }
    }

    fun cancelPendingScreenshot() {
        handler.removeCallbacks(radialScreenshotRunnable)
    }

    fun destroy() {
        dismiss(immediate = true)
        cancelPendingScreenshot()
    }

    /**
     * 结束悬浮球按压拖选会话（手指抬起时调用）。
     * 若当前未处于拖选会话，返回 `false` 供调用方继续常规抬手逻辑；
     * 否则消费本次抬手，按悬停命中 / 混合模式转点按 / 取消收起决策执行并返回 `true`。
     */
    fun finishDragSessionOnRelease(
        onSessionConsumed: () -> Unit = {},
        onResetUnboundBall: () -> Unit = {},
    ): Boolean {
        if (!radialMenuDragSession) return false
        val hoveredIdx = radialMenuHoveredIndex
        val enteredItem = radialMenuDragEnteredItem
        radialMenuDragSession = false
        onSessionConsumed()
        if (!radialMenuBoundToBall) {
            onResetUnboundBall()
        }
        when (
            resolveRadialDragReleaseOutcome(
                hoveredIndex = hoveredIdx,
                actionCount = radialMenuActions.size,
                interactionMode = hotPrefs.ballRadialInteractionMode,
                enteredItem = enteredItem,
            )
        ) {
            RadialDragReleaseOutcome.EXECUTE_HOVERED -> {
                executeRadialMenuAction(
                    action = radialMenuActions[hoveredIdx],
                    sourceView = radialMenuButtonViews.getOrNull(hoveredIdx),
                    fromDragRelease = true,
                    actionIndex = hoveredIdx,
                )
            }
            RadialDragReleaseOutcome.TRANSITION_TO_TAP_MODE -> {
                transitionRadialMenuToTapMode()
            }
            RadialDragReleaseOutcome.CANCEL_AND_DISMISS -> {
                host.hapticCancel()
                dismiss(immediate = false)
            }
        }
        return true
    }

    private fun dp(v: Int): Int = host.dpToPx(v)

    private fun applyCutoutMode(lp: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun clearRadialMenuRefs() {
        radialMenuDismissAnimator?.let { anim ->
            radialMenuDismissAnimator = null
            anim.cancel()
        }
        radialMenuOverlay = null
        radialMenuOverlayParams = null
        radialMenuActiveKind = null
        radialMenuBoundToBall = false
        radialMenuWindowBounds = null
        radialMenuOpenedAtMs = 0L
        radialMenuPassThroughActive = false
        pendingRadialPageTurnAction = null
        handler.removeCallbacks(radialPageTurnDispatchRunnable)
        handler.removeCallbacks(radialPageTurnRestoreRunnable)
        radialMenuLayout = null
        radialMenuActions = emptyList()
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
            if (pill.isAttachedToWindow) {
                host.windowManager?.let { wm -> runCatching { wm.removeView(pill) } }
            }
        }
        radialMenuTitlePill = null
        radialMenuTitlePillBg = null
        radialMenuTitlePillParams = null
        radialMenuTitlePillAttached = false
        radialMenuTitlePillGeneration++
        radialMenuTitleIcon = null
        radialMenuTitleText = null
        radialMenuElevationScale = 1f
        radialMenuButtonNormalElevationPx = 0f
        radialMenuButtonHoverElevationPx = 0f
        radialMenuHubBaseElevationPx = 0f
        radialMenuTitlePillBaseElevationPx = 0f
        radialMenuDragSession = false
        radialMenuDragEnteredItem = false
        radialMenuHoveredIndex = -1
        radialMenuDismissing = false
        radialMenuCancelDeadzonePx = 0f
        radialMenuButtonHitRadiusPx = 0f
        radialMenuOuterCaptureRadiusPx = 0f
        radialMenuMaxHubPullPx = 0f
        host.clearBallHubPull()
        host.syncTorchCallbackSubscription()
    }

    private fun removeRadialTitlePillWindow(immediate: Boolean = false) {
        val pill = radialMenuTitlePill ?: return
        val pillGen = ++radialMenuTitlePillGeneration
        if (!radialMenuTitlePillAttached && !pill.isAttachedToWindow) return
        radialMenuTitlePillAttached = false
        pill.animate().cancel()
        if (immediate || !ValueAnimator.areAnimatorsEnabled()) {
            host.windowManager?.let { wm ->
                runCatching { wm.removeViewImmediate(pill) }.onFailure { runCatching { wm.removeView(pill) } }
            }
        } else {
            pill.animate()
                .alpha(0f)
                .scaleX(0.94f)
                .scaleY(0.94f)
                .setDuration(105L)
                .setInterpolator(TRANSITION_INTERPOLATOR)
                .withEndAction {
                    if (radialMenuTitlePill !== pill || (!radialMenuTitlePillAttached && radialMenuTitlePillGeneration == pillGen)) {
                        if (pill.isAttachedToWindow) {
                            host.windowManager?.let { wm -> runCatching { wm.removeView(pill) } }
                        }
                    }
                }
                .start()
        }
    }

    private fun setRadialMenuOverlayTouchable(touchable: Boolean) {
        val wm = host.windowManager ?: return
        val overlay = radialMenuOverlay ?: return
        val lp = radialMenuOverlayParams ?: return
        val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val next = if (touchable) lp.flags and flag.inv() else lp.flags or flag
        if (next == lp.flags) return
        lp.flags = next
        runCatching { wm.updateViewLayout(overlay, lp) }
    }

    fun dismiss(immediate: Boolean = false, selectedIndex: Int = -1) {
        radialMenuDragSession = false
        radialMenuDragEnteredItem = false
        radialMenuHoveredIndex = -1
        radialMenuPassThroughActive = false
        pendingRadialPageTurnAction = null
        handler.removeCallbacks(radialPageTurnDispatchRunnable)
        handler.removeCallbacks(radialPageTurnRestoreRunnable)

        val overlay = radialMenuOverlay ?: run {
            removeRadialTitlePillWindow(immediate = true)
            if (radialMenuBoundToBall) {
                radialMenuBoundToBall = false
                host.onBallBoundRestore(animated = false)
            }
            return
        }
        val boundToBall = radialMenuBoundToBall
        val layout = radialMenuLayout
        val containers = radialMenuItemContainers
        val btnViews = radialMenuButtonViews
        val hub = radialMenuHubView
        val hubIcon = radialMenuHubIcon

        if (immediate || !ValueAnimator.areAnimatorsEnabled()) {
            radialMenuGeneration++
            radialMenuDismissAnimator?.let { anim ->
                radialMenuDismissAnimator = null
                anim.cancel()
            }
            overlay.animate().cancel()
            containers.forEach { it.animate().cancel() }
            btnViews.forEach { it.animate().cancel() }
            hub?.animate()?.cancel()
            hubIcon?.animate()?.cancel()
            removeRadialTitlePillWindow(immediate = true)
            clearRadialMenuRefs()
            if (boundToBall) {
                host.onBallBoundRestore(animated = false)
            }
            host.windowManager?.let { wm ->
                runCatching { wm.removeViewImmediate(overlay) }.onFailure { runCatching { wm.removeView(overlay) } }
            }
            return
        }

        if (radialMenuDismissing) return
        radialMenuDismissing = true
        host.syncTorchCallbackSubscription()
        radialMenuBoundToBall = false
        val gen = ++radialMenuGeneration
        overlay.isClickable = false
        setRadialMenuOverlayTouchable(false)
        removeRadialTitlePillWindow(immediate = false)
        overlay.animate().cancel()
        overlay.alpha = 1f

        if (boundToBall) {
            host.onBallBoundRestore(animated = true)
        }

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
                    if (!cancelled && radialMenuOverlay === overlay && radialMenuGeneration == gen) {
                        clearRadialMenuRefs()
                        host.windowManager?.let { wm -> runCatching { wm.removeView(overlay) } }
                    }
                }
            })
        }
        radialMenuDismissAnimator = animator
        animator.start()
    }

    private fun transitionRadialMenuToTapMode() {
        radialMenuDragSession = false
        radialMenuDragEnteredItem = false
        host.clearBallHubPull()
        setRadialHoverVisual(radialMenuHoveredIndex, hovered = false)
        radialMenuHoveredIndex = -1
        if (radialMenuBoundToBall) {
            host.onBallBoundTransitionToTapMode()
        } else {
            radialMenuHubBg?.setStroke(maxOf(1, dp(1)), radialMenuHubBorderNormal)
        }
        removeRadialTitlePillWindow(immediate = false)
    }

    private fun updateRadialTitlePill(hoveredIndex: Int, dragPrompt: Boolean) {
        if (!shouldShowRadialTitlePill(dragPrompt, hoveredIndex, radialMenuActions.size)) {
            removeRadialTitlePillWindow(immediate = false)
            return
        }
        val wm = host.windowManager ?: return
        val pill = radialMenuTitlePill ?: return
        val pillLp = radialMenuTitlePillParams ?: return
        val bounds = radialMenuWindowBounds ?: return
        val icon = radialMenuTitleIcon ?: return
        val text = radialMenuTitleText ?: return
        val action = radialMenuActions.getOrNull(hoveredIndex) ?: return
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
        if (!radialMenuTitlePillAttached) {
            radialMenuTitlePillGeneration++
            pill.animate().cancel()
            if (pill.isAttachedToWindow) {
                radialMenuTitlePillAttached = true
                runCatching { wm.updateViewLayout(pill, pillLp) }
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
                    radialMenuTitlePillAttached = true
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
            }
        } else {
            runCatching { wm.updateViewLayout(pill, pillLp) }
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

    fun updateDragHover(rawX: Float, rawY: Float) {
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
        if (radialMenuBoundToBall) {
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
        if (newIdx != radialMenuHoveredIndex) {
            val prevIdx = radialMenuHoveredIndex
            radialMenuHoveredIndex = newIdx
            if (prevIdx >= 0) {
                setRadialHoverVisual(prevIdx, hovered = false)
            }
            if (newIdx >= 0) {
                radialMenuDragEnteredItem = true
                setRadialHoverVisual(newIdx, hovered = true)
                host.hapticEdgeTick(overlay)
            }
            updateRadialTitlePill(hoveredIndex = newIdx, dragPrompt = true)
        }
    }

    private fun executeRadialMenuAction(
        action: PadAction,
        sourceView: View?,
        fromDragRelease: Boolean,
        actionIndex: Int = -1,
    ) {
        when (
            resolveRadialActionExecutionPlan(
                action = action,
                fromDragRelease = fromDragRelease,
                keepOpenRepeatable = hotPrefs.ballRadialKeepOpenRepeatable,
                hasOverlay = radialMenuOverlay != null,
            )
        ) {
            RadialActionExecutionPlan.OPEN_ROTATION_CONTROL -> {
                if (fromDragRelease) host.hapticLatch(sourceView) else host.haptic(sourceView)
                show(dragSession = false, kind = RadialMenuKind.ROTATION_CONTROL)
            }
            RadialActionExecutionPlan.DISMISS_IMMEDIATE_AND_DELAY_SCREENSHOT -> {
                if (fromDragRelease) host.hapticLatch(sourceView) else host.haptic(sourceView)
                dismiss(immediate = true)
                handler.removeCallbacks(radialScreenshotRunnable)
                handler.postDelayed(radialScreenshotRunnable, SCREENSHOT_DISMISS_DELAY_MS)
            }
            RadialActionExecutionPlan.KEEP_OPEN_PAGE_TURN_PASS_THROUGH -> {
                host.haptic(sourceView)
                animateRepeatablePressBounce(sourceView)
                radialMenuPassThroughActive = true
                pendingRadialPageTurnAction = action
                setRadialMenuOverlayTouchable(false)
                handler.removeCallbacks(radialPageTurnDispatchRunnable)
                handler.removeCallbacks(radialPageTurnRestoreRunnable)
                handler.postDelayed(radialPageTurnDispatchRunnable, GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
            }
            RadialActionExecutionPlan.KEEP_OPEN_PERFORM_DIRECT -> {
                host.haptic(sourceView)
                animateRepeatablePressBounce(sourceView)
                host.performAction(action, withHaptic = false)
            }
            RadialActionExecutionPlan.DISMISS_IMMEDIATE_AND_PERFORM -> {
                if (fromDragRelease) host.hapticLatch(sourceView) else host.haptic(sourceView)
                dismiss(immediate = true, selectedIndex = actionIndex)
                host.performAction(action, withHaptic = false)
            }
            RadialActionExecutionPlan.DISMISS_ANIMATED_AND_PERFORM -> {
                if (fromDragRelease) host.hapticLatch(sourceView) else host.haptic(sourceView)
                dismiss(immediate = false, selectedIndex = actionIndex)
                host.performAction(action, withHaptic = false)
            }
        }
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
        if (radialMenuOverlay == null || radialMenuDismissing) return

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
        val updatedNormalTints = ArrayList<Int>(radialMenuActions.size)
        for (i in radialMenuActions.indices) {
            val action = radialMenuActions[i]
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
            val isHovered = i == radialMenuHoveredIndex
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
                if (radialMenuDragSession) activeStrokePx else strokePx,
                if (radialMenuDragSession) palette.hubBorderActive else palette.hubBorderNormal,
            )
        }
        radialMenuHubRipple?.setColor(rippleCsl)
        radialMenuHubIcon?.setColorFilter(palette.hubIconTint)
        if (!radialMenuBoundToBall) {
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
        if (radialMenuOverlay != null) {
            dismiss(immediate = true)
        }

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

        val hubSizePx = if (hasBoundBall) ballFrameSize else dp(52)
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

        // 独立紧凑卫星环窗（尺寸与位置创建后固定不变，彻底避免 Android SurfaceFlinger 缩放位移竞态造成的悬浮球乱飞）
        val overlayHost = FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            clipChildren = false
            clipToPadding = false
            isClickable = true
            isFocusable = false
            setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    if (!radialMenuDragSession &&
                        !radialMenuPassThroughActive &&
                        SystemClock.uptimeMillis() - radialMenuOpenedAtMs >= OUTSIDE_TOUCH_GUARD_MS
                    ) {
                        dismiss(immediate = false)
                    }
                    return@setOnTouchListener true
                }
                false
            }
            setOnClickListener {
                dismiss(immediate = false)
            }
        }

        // 中心交互热区：悬浮球可见时完全透明镂空（直接透出原地变身 × 的真实悬浮球，零重复遮盖）；触控板展开时回退为独立半透明中心环
        var standaloneHubBg: GradientDrawable? = null
        var standaloneHubRipple: RippleDrawable? = null
        var standaloneHubIcon: ImageView? = null
        var hubDownX = 0f
        var hubDownY = 0f
        var hubDragged = false
        val hubSlop = resolveBallTapSlopPx(host.scaledTouchSlopPx, dp(10).toFloat())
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
                if (hotPrefs.ballRadialInteractionMode == BallRadialInteractionMode.TAP_ONLY) {
                    if (hasBoundBall) {
                        when (e.actionMasked) {
                            MotionEvent.ACTION_DOWN -> host.onBallBoundHubPressChanged(pressed = true)
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> host.onBallBoundHubPressChanged(pressed = false)
                        }
                    }
                    return@setOnTouchListener false
                }
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        hubDownX = e.rawX
                        hubDownY = e.rawY
                        hubDragged = false
                        radialMenuDragEnteredItem = false
                        radialMenuHoveredIndex = -1
                        if (hasBoundBall) {
                            host.onBallBoundHubPressChanged(pressed = true)
                        }
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val d = hypot(e.rawX - hubDownX, e.rawY - hubDownY)
                        if (!hubDragged && d > hubSlop) {
                            hubDragged = true
                            if (hasBoundBall) {
                                host.onBallBoundHubDragStart()
                            } else {
                                standaloneHubBg?.setStroke(activeStrokePx, radialMenuHubBorderActive)
                            }
                        }
                        if (hubDragged) {
                            updateDragHover(e.rawX, e.rawY)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (hasBoundBall) {
                            host.onBallBoundHubDragEnd(animated = true)
                        }
                        if (hubDragged) {
                            val idx = radialMenuHoveredIndex
                            hubDragged = false
                            if (idx in radialMenuActions.indices) {
                                executeRadialMenuAction(
                                    action = radialMenuActions[idx],
                                    sourceView = radialMenuButtonViews.getOrNull(idx),
                                    fromDragRelease = true,
                                    actionIndex = idx,
                                )
                            } else {
                                host.hapticCancel()
                                dismiss(immediate = false)
                            }
                        } else {
                            host.haptic(v)
                            v.performClick()
                            dismiss(immediate = false)
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        val wasDragged = hubDragged
                        if (hasBoundBall) {
                            host.onBallBoundHubDragCancel(wasDragged = wasDragged)
                        }
                        if (wasDragged && radialMenuHoveredIndex >= 0) {
                            setRadialHoverVisual(radialMenuHoveredIndex, hovered = false)
                            radialMenuHoveredIndex = -1
                        }
                        if (wasDragged) {
                            if (!hasBoundBall) {
                                standaloneHubBg?.setStroke(strokePx, radialMenuHubBorderNormal)
                            }
                            removeRadialTitlePillWindow(immediate = false)
                        }
                        hubDragged = false
                        true
                    }
                    else -> false
                }
            }
            setOnClickListener {
                if (hotPrefs.ballRadialInteractionMode == BallRadialInteractionMode.TAP_ONLY) {
                    host.haptic(it)
                    dismiss(immediate = false)
                }
            }
        }
        overlayHost.addView(
            hubView,
            FrameLayout.LayoutParams(hubSizePx, hubSizePx, Gravity.TOP or Gravity.START).apply {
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
                setOnClickListener { view ->
                    executeRadialMenuAction(
                        action = action,
                        sourceView = view,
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
            val itemLp = FrameLayout.LayoutParams(containerW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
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
            gravity = Gravity.TOP or Gravity.START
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
            gravity = Gravity.TOP or Gravity.START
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

        radialMenuGeneration++
        radialMenuOverlay = overlayHost
        radialMenuOverlayParams = activeLp
        radialMenuActiveKind = kind
        radialMenuBoundToBall = hasBoundBall
        radialMenuWindowBounds = bounds
        radialMenuOpenedAtMs = SystemClock.uptimeMillis()
        radialMenuLayout = layout
        radialMenuActions = actions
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
        radialMenuTitlePill = titlePill
        radialMenuTitlePillBg = titlePillBg
        radialMenuTitlePillParams = titlePillLp
        radialMenuTitlePillAttached = false
        radialMenuTitlePillGeneration++
        radialMenuTitleIcon = titleIcon
        radialMenuTitleText = titleText
        radialMenuDragSession = dragSession
        radialMenuDragEnteredItem = false
        radialMenuHoveredIndex = -1
        radialMenuDismissing = false
        radialMenuCancelDeadzonePx = maxOf(dp(20).toFloat(), ballFrameSize * 0.40f)
        radialMenuButtonHitRadiusPx = btnSizePx * 0.72f
        val maxItemDist = layout.items.maxOfOrNull {
            hypot(it.centerX - layout.originX, it.centerY - layout.originY)
        } ?: dp(hotPrefs.ballRadialRadiusDp).toFloat()
        radialMenuOuterCaptureRadiusPx = maxOf(
            dp(hotPrefs.ballRadialRadiusDp) + btnSizePx * 2.2f,
            maxItemDist + btnSizePx * 1.5f,
        )
        radialMenuMaxHubPullPx = dp(4).toFloat()
        host.syncTorchCallbackSubscription()
        if (!dragSession) {
            host.onNonDragSessionOpened()
        }

        if (hasBoundBall) {
            host.onBallBoundOpen(dragSession = dragSession)
        } else if (ValueAnimator.areAnimatorsEnabled()) {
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
