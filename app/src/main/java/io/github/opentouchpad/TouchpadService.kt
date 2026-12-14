package io.github.opentouchpad

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Toast
import io.github.opentouchpad.service.ActionButtonInteractionEngine
import io.github.opentouchpad.service.ActionButtonInteractionHost
import io.github.opentouchpad.service.BallHintPillController
import io.github.opentouchpad.service.BallHintPillHost
import io.github.opentouchpad.service.FloatingBallAttachResult
import io.github.opentouchpad.service.FloatingBallController
import io.github.opentouchpad.service.FloatingBallHost
import io.github.opentouchpad.service.GestureClock
import io.github.opentouchpad.service.GestureDispatchController
import io.github.opentouchpad.service.GestureDispatchHost
import io.github.opentouchpad.service.HandlerGestureDispatchScheduler
import io.github.opentouchpad.service.HotPrefsCache
import io.github.opentouchpad.service.OverlayLayoutBatcher
import io.github.opentouchpad.service.OverlayRecoveryEnvironment
import io.github.opentouchpad.service.OverlayRecoveryTarget
import io.github.opentouchpad.service.OverlayWindowRecoveryEngine
import io.github.opentouchpad.service.PrefRefreshCoalescer
import io.github.opentouchpad.service.PanelDragDeformController
import io.github.opentouchpad.service.PanelDragDeformHost
import io.github.opentouchpad.service.PanelTransitionController
import io.github.opentouchpad.service.PanelTransitionHost
import io.github.opentouchpad.service.PinholeRegionController
import io.github.opentouchpad.service.PowerThermalController
import io.github.opentouchpad.service.RadialMenuController
import io.github.opentouchpad.service.RadialMenuHost
import io.github.opentouchpad.service.RadialMenuKind
import io.github.opentouchpad.service.RotationGuardController
import io.github.opentouchpad.service.RotationGuardHost
import io.github.opentouchpad.service.ServiceActionDispatcher
import io.github.opentouchpad.service.ServiceActionHost
import io.github.opentouchpad.service.TorchStateController
import io.github.opentouchpad.service.TouchRingOverlayController
import io.github.opentouchpad.service.TouchpadBgMemoryController
import io.github.opentouchpad.service.TouchpadGestureEngine
import io.github.opentouchpad.service.TouchpadGestureHost
import io.github.opentouchpad.service.WindowFlushOutcome
import io.github.opentouchpad.service.eventRawX
import io.github.opentouchpad.service.eventRawY
import io.github.opentouchpad.service.motionEventTimeNs
import io.github.opentouchpad.service.shouldAnimatePanelEntrance
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * OpenTouchpad 的无障碍服务：在屏幕上放一块触控板 + 一枚光标 + 一排可自定义的大按钮，
 * 用小范围的手指动作去操作整块屏幕。
 *
 * 与"改别人的包"相比的关键差别：这是一个真·无障碍工具，因此可以（也应该）
 * 在 accessibility_service_config.xml 里声明 isAccessibilityTool="true"，
 * Android 16 的 accessibilityDataSensitive 才不会拦掉注入的手势。
 */
class TouchpadService : AccessibilityService() {

    companion object {
        /** 输入法窗口变更突发事件合并防抖时长，消除动画逐帧 CHANGE_BOUNDS 引发的重复 getWindows() IPC。 */
        private const val IME_WINDOW_EVENT_DEBOUNCE_MS = 50L
        /** 亮屏恢复无障碍交互窗口订阅后的同步校验延迟，等待 AccessibilityManagerService 刷新窗口列表。 */
        private const val SCREEN_ON_IME_SYNC_DELAY_MS = 80L
        /** 切页微动效中按键图标缩放起点（110ms 内恢复到 1）。 */
        private const val PAGE_SWITCH_ICON_SCALE = 0.82f
        private const val INVALID_POINTER_ID = MotionEvent.INVALID_POINTER_ID

        @SuppressLint("StaticFieldLeak")
        @Volatile
        var instance: TouchpadService? = null
            private set

        @Volatile
        var onPanelResized: ((widthDp: Int, extraHeightDp: Int) -> Unit)? = null
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs
    private val main = Handler(Looper.getMainLooper())
    private var cleanedUp = false

    private var cachedScaledTouchSlopPx = 0f

    // 系统级性能优化控制器模块
    private val hotPrefs: HotPrefsCache = HotPrefsCache(
        onPointerAccelDisabled = { touchpadGesture.resetBallistics() },
        onEdgeHapticsDisabled = { touchpadGesture.resetEdgeHaptics() },
        onPressFeedbackChanged = { enabled -> (cursorView as? CursorArrowView)?.dynamicsEnabled = enabled },
        onBallGestureHintDisabled = { ballHintPill.hide(animated = false) },
        onPadDragLockPrefsChanged = {
            if (this::prefs.isInitialized && gestureDispatch.dragging) {
                if (!canFinishDragLock(prefs.buttonPages(), hotPrefs.padDragLockGestureEnabled)) {
                    gestureDispatch.cancelDrag()
                } else if (!touchpadGesture.isFingerDown) {
                    gestureDispatch.refreshDragTimeout()
                }
            }
        },
    )

    private val powerThermal: PowerThermalController = PowerThermalController(
        context = this,
        onScreenOff = { onScreenTurnedOff() },
        onScreenOn = { onScreenTurnedOn() },
        onConservePowerChanged = { conserve ->
            (padArea as? TouchpadSurfaceView)?.conservePower = conserve
            touchRingOverlay.setConservePower(conserve)
            (cursorView as? CursorArrowView)?.conservePower = conserve
        },
    )

    private val torchController: TorchStateController = TorchStateController(
        context = this,
        handler = main,
        onToast = { msg -> toast(msg) },
    )

    private val touchpadBg: TouchpadBgMemoryController = TouchpadBgMemoryController(
        context = this,
        dpToPx = { dp(it) },
        canReleaseNow = { !isFullPanelVisible() && !panelTransition.hasRunningOutgoing },
        onClearViewBitmap = { (padArea as? TouchpadSurfaceView)?.customBackgroundBitmap = null },
        onUpsample = { maybeUpsampleTouchpadBg() },
        isFullPanelVisible = { isFullPanelVisible() },
    )

    private val layoutBatcher: OverlayLayoutBatcher = OverlayLayoutBatcher(
        onFlushCursor = {
            val p = cursorParams
            val v = cursorView
            if (p != null && v != null) {
                updateCursorWindowLayoutOrRecover(v, p)
            } else {
                true
            }
        },
        onFlushRing = { touchRingOverlay.flushLayoutUpdate() },
        onFlushPanel = {
            val p = panelParams
            val v = panel
            if (p != null && v != null) {
                updatePanelWindowLayoutOrRecover(v, p)
            } else {
                WindowFlushOutcome.NO_OP
            }
        },
        onFlushHintPill = { ballHintPill.flushLayoutUpdate() },
        onFlushBallHubPull = { tx, ty -> floatingBall.applyHubPull(tx, ty) },
        shouldFlushTouchableRegion = { hasPendingRegion, panelMovedOrResized ->
            (hasPendingRegion || (panelMovedOrResized && isFullPanelVisible())) &&
                !panelDragDeform.isMovingOrGliding
        },
        onFlushTouchableRegion = { panelMovedOrResized ->
            flushPanelTouchableRegionNow(force = panelMovedOrResized)
        },
    )

    private val windowRecovery: OverlayWindowRecoveryEngine = OverlayWindowRecoveryEngine(
        scheduler = HandlerGestureDispatchScheduler(main),
        readEnvironment = { readOverlayRecoveryEnvironment() },
        onRecoverPanel = { buildPanel(animate = false, dismissDialog = false, fromRecovery = true) },
        onRecoverCursor = {
            val ok = buildCursor(fromRecovery = true)
            if (ok) {
                updateCursor(immediate = true)
            }
            ok
        },
        onHideOrphanCursor = { hideCursor() },
    )

    private fun readOverlayRecoveryEnvironment(): OverlayRecoveryEnvironment {
        val prefsReady = this::prefs.isInitialized
        val wmReady = ::wm.isInitialized
        val destroyedNow = cleanedUp || !prefsReady || !wmReady
        val minimizedNow = prefsReady && prefs.minimized
        val hideBallNow = prefsReady && prefs.hideFloatingBall
        val fullVisible = isFullPanelVisible()
        val hasPanel = if (minimizedNow) {
            floatingBall.ballView != null && panel === floatingBall.ballView && panelParams != null
        } else {
            fullVisible && panelParams != null
        }
        return OverlayRecoveryEnvironment(
            destroyed = destroyedNow,
            screenOff = powerThermal.isScreenOff,
            landscapeAutoHidden = landscapeAutoHidden || isAutoHiddenInLandscape(),
            minimized = minimizedNow,
            hideFloatingBall = hideBallNow,
            interacting = shouldDeferRebuildNow(),
            hasPanelWindow = hasPanel,
            isFullPanelVisible = fullVisible,
            hasCursorWindow = cursorView != null && cursorParams != null,
        )
    }

    private fun updateCursorWindowLayoutOrRecover(v: View, p: WindowManager.LayoutParams): Boolean {
        if (runCatching { wm.updateViewLayout(v, p) }.isSuccess) {
            return true
        }
        if (!v.isAttachedToWindow) {
            if (runCatching { wm.addView(v, p) }.isSuccess) {
                windowRecovery.onSucceeded(OverlayRecoveryTarget.CURSOR)
                return true
            }
            if (cursorView === v) {
                cursorView = null
                cursorParams = null
                windowRecovery.onFailure(OverlayRecoveryTarget.CURSOR)
            }
            return true
        }
        return false
    }

    private fun updatePanelWindowLayoutOrRecover(v: View, p: WindowManager.LayoutParams): WindowFlushOutcome {
        if (runCatching { wm.updateViewLayout(v, p) }.isSuccess) {
            return WindowFlushOutcome.APPLIED
        }
        if (!v.isAttachedToWindow) {
            if (runCatching { wm.addView(v, p) }.isSuccess) {
                windowRecovery.onSucceeded(OverlayRecoveryTarget.PANEL)
                return WindowFlushOutcome.APPLIED
            }
            if (panel === v) {
                removePanel(immediate = true, dismissDialog = false)
                hideCursor()
                windowRecovery.cancel(OverlayRecoveryTarget.CURSOR)
                windowRecovery.onFailure(OverlayRecoveryTarget.PANEL)
            }
            return WindowFlushOutcome.NO_OP
        }
        return WindowFlushOutcome.RETRY
    }

    private val pinholeRegion: PinholeRegionController = PinholeRegionController(
        handler = main,
        onClearPendingRegionUpdate = { layoutBatcher.clearTouchableRegionDirty() },
        onTrailingCommit = { flushPanelTouchableRegionNow(force = true) },
        refreshPanelScreenLocation = { refreshPanelScreenLocation() },
        collectCandidatePoints = { collectPinholeCandidatePoints() },
        isAnyPointInsidePanel = { points -> gestureDispatch.isAnyPointInsidePanel(points) },
        collectContentRects = { out -> collectPanelContentRects(out) },
    )

    private val touchRingOverlay: TouchRingOverlayController = TouchRingOverlayController(
        context = this,
        handler = main,
        windowManagerProvider = { if (::wm.isInitialized) wm else null },
        dpToPx = { dp(it) },
        isEnabled = { hotPrefs.touchRingEnabled && !landscapeAutoHidden },
        isBusy = { touchpadGesture.isCustomSwipeArmed || gestureDispatch.dragging },
        resolveAccentColor = { resolveTouchRingColor() },
        isConservePower = { powerThermal.isConservePower },
        onMarkLayoutDirty = {
            layoutBatcher.markRingDirty()
            layoutBatcher.scheduleFlush()
        },
        onClearLayoutDirty = { layoutBatcher.clearRingDirty() },
    )

    private val rotationGuard: RotationGuardController = RotationGuardController(
        context = this,
        host = object : RotationGuardHost {
            override val windowManager: WindowManager?
                get() = if (::wm.isInitialized) wm else null

            override fun isLandscape(): Boolean = this@TouchpadService.isLandscape()

            override fun isAutoHideLandscapeEnabled(): Boolean =
                this@TouchpadService::prefs.isInitialized && prefs.autoHideLandscape

            override fun onRotationModeChanged(releasedForcedLandscape: Boolean) {
                syncAccessibilityEventSubscription()
                if (releasedForcedLandscape || landscapeAutoHidden != isAutoHiddenInLandscape()) {
                    rebuildPanelForRotation(isLandscape())
                }
            }

            override fun showToast(message: String) = toast(message)
        },
    )

    private val gestureDispatch: GestureDispatchController = GestureDispatchController(
        handler = main,
        touchRingOverlay = touchRingOverlay,
        pinholeRegion = pinholeRegion,
        host = object : GestureDispatchHost {
            override val isCleanedUp: Boolean get() = cleanedUp
            override val screenW: Int get() = this@TouchpadService.screenW
            override val screenH: Int get() = this@TouchpadService.screenH
            override val cursorX: Float get() = this@TouchpadService.cursorX
            override val cursorY: Float get() = this@TouchpadService.cursorY
            override val density: Float get() = resources.displayMetrics.density
            override val windowManager: WindowManager? get() = if (::wm.isInitialized) wm else null
            override val panel: View? get() = this@TouchpadService.panel
            override val panelParams: WindowManager.LayoutParams? get() = this@TouchpadService.panelParams
            override val panelLocationOnScreen: IntArray get() = this@TouchpadService.panelLocationOnScreen
            override val isFullPanelVisible: Boolean get() = this@TouchpadService.isFullPanelVisible()
            override val isTouchRingEnabled: Boolean get() = hotPrefs.touchRingEnabled
            override val cursorHoldMs: Int get() = prefs.cursorHoldMs
            override val dragLockHoldMs: Int get() = prefs.dragLockHoldMs
            override val dragLockTimeoutMs: Int get() = hotPrefs.dragLockTimeoutMs

            override fun dpToPx(dp: Int): Int = dp(dp)
            override fun isUserTouchingOverlay(): Boolean = this@TouchpadService.isUserTouchingOverlay()
            override fun refreshPanelScreenLocation() = this@TouchpadService.refreshPanelScreenLocation()
            override fun clearPanelLayoutDirty() = layoutBatcher.clearPanelDirty()
            override fun flushPinholeRegionNow(force: Boolean) = flushPanelTouchableRegionNow(force = force)
            override fun scheduleTouchableRegionUpdate() = this@TouchpadService.scheduleTouchableRegionUpdate()
            override fun flushPendingBoundsRebuild() = this@TouchpadService.flushPendingBoundsRebuild()
            override fun requestPanelRebuildForTouchRecovery() {
                if (cleanedUp || !::wm.isInitialized || !::prefs.isInitialized || panel == null) return
                pendingBoundsRebuild = true
                flushPendingBoundsRebuild()
            }
            override fun onEnterPassThrough() = handleEnterPassThrough()
            override fun onDragStateChanged() = refreshDragButtons()
            override fun onCursorClickPeck() {
                (cursorView as? CursorArrowView)?.triggerClickPeck()
            }
            override fun onCursorDragArmedChanged(armed: Boolean, triggerPop: Boolean) {
                (cursorView as? CursorArrowView)?.setDragArmed(armed, triggerPop = triggerPop)
            }
            override fun onGestureBlocked() {
                (cursorView as? CursorArrowView)?.triggerBlockedShake()
                hapticReject()
            }
            override fun hapticLatch() = this@TouchpadService.hapticLatch()
            override fun hapticRelease() = this@TouchpadService.hapticRelease()
            override fun dispatchAccessibilityGesture(
                gesture: GestureDescription,
                callback: GestureResultCallback,
                handler: Handler,
            ): Boolean = dispatchGesture(gesture, callback, handler)
        },
    )

    private val ballHintPill: BallHintPillController = BallHintPillController(
        context = this,
        handler = main,
        hotPrefs = hotPrefs,
        host = object : BallHintPillHost {
            override val windowManager: WindowManager?
                get() = if (::wm.isInitialized) wm else null
            override val screenW: Int get() = this@TouchpadService.screenW
            override val screenH: Int get() = this@TouchpadService.screenH
            override val density: Float get() = resources.displayMetrics.density

            override fun isDarkTheme(): Boolean = this@TouchpadService.isDarkTheme()
            override fun resolveCachedServiceTheme(dark: Boolean): SettingsTheme =
                this@TouchpadService.resolveCachedServiceTheme(dark)
            override fun dpToPx(dp: Int): Int = dp(dp)
            override fun currentBallAnchorX(): Int = panelParams?.x ?: floatingBall.anchorX
            override fun currentBallAnchorY(): Int = panelParams?.y ?: floatingBall.anchorY
            override fun currentBallFrameSizePx(): Int = floatingBall.currentFrameSizePx()
            override fun onMarkLayoutDirty() {
                layoutBatcher.markHintPillDirty()
                scheduleLayoutFlush()
            }
            override fun onClearLayoutDirty() = layoutBatcher.clearHintPillDirty()
        },
    )

    private val floatingBall: FloatingBallController = FloatingBallController(
        context = this,
        handler = main,
        hotPrefs = hotPrefs,
        hintPill = ballHintPill,
        host = object : FloatingBallHost {
            override val windowManager: WindowManager?
                get() = if (::wm.isInitialized) wm else null
            override val screenW: Int get() = this@TouchpadService.screenW
            override val screenH: Int get() = this@TouchpadService.screenH
            override val density: Float get() = resources.displayMetrics.density
            override val scaledTouchSlopPx: Float get() = cachedScaledTouchSlopPx
            override val panelParams: WindowManager.LayoutParams? get() = this@TouchpadService.panelParams
            override val isPanelThisBall: Boolean
                get() = floatingBall.ballView != null && panel === floatingBall.ballView
            override val isPassThroughActive: Boolean get() = gestureDispatch.isPassThroughActive
            override val isPrefsReady: Boolean get() = this@TouchpadService::prefs.isInitialized

            override fun isDarkTheme(): Boolean = this@TouchpadService.isDarkTheme()
            override fun isLandscape(): Boolean = this@TouchpadService.isLandscape()
            override fun dpToPx(dp: Int): Int = dp(dp)
            override fun resolveAccentColor(dark: Boolean): Int = getAccentColor(dark)
            override fun shouldDeferRebuildNow(): Boolean = this@TouchpadService.shouldDeferRebuildNow()
            override fun syncScreenBoundsIfChanged(rebuildNow: Boolean) =
                this@TouchpadService.syncScreenBoundsIfChanged(rebuildNow)
            override fun flushPendingBoundsRebuild() = this@TouchpadService.flushPendingBoundsRebuild()
            override fun flushCancelledTapsIfIdle() = gestureDispatch.flushCancelledTapsIfIdle()

            override val hideFloatingBall: Boolean get() = prefs.hideFloatingBall
            override val floatingBallOpacityPercent: Int get() = prefs.floatingBallOpacityPercent
            override val floatingBallColor: Int get() = prefs.floatingBallColor
            override val floatingBallSizeDp: Int get() = prefs.floatingBallSizeDp

            override fun resolveBallPos(land: Boolean, ballSize: Int): PanelPosition? =
                prefs.resolveBallPosition(land, ballSize, screenW, screenH)
            override fun setBallPos(land: Boolean, x: Int, y: Int, ballSize: Int) =
                prefs.setBallPosition(land, x, y, screenW = screenW, screenH = screenH, ballSize = ballSize)

            override fun markPanelLayoutDirty() = layoutBatcher.markPanelDirty()
            override fun clearPanelLayoutDirty() = layoutBatcher.clearPanelDirty()
            override fun consumePanelLayoutDirty(): Boolean = layoutBatcher.consumePanelDirty()
            override fun scheduleLayoutFlush() = this@TouchpadService.scheduleLayoutFlush()
            override fun flushPendingLayoutsNow() = this@TouchpadService.flushPendingLayoutsNow()
            override fun clearBallHubPull() = layoutBatcher.clearBallHubPull()

            override val isRadialOpen: Boolean get() = radialMenu.isOpen
            override val isRadialBoundToBall: Boolean get() = radialMenu.isBoundToBall
            override val isRadialDragSession: Boolean get() = radialMenu.isDragSession

            override fun showRadialForAction(dragSession: Boolean, action: PadAction) =
                radialMenu.show(dragSession = dragSession, kind = radialMenu.kindForAction(action))
            override fun dismissRadial(immediate: Boolean) = radialMenu.dismiss(immediate = immediate)
            override fun updateRadialDragHover(rawX: Float, rawY: Float) =
                radialMenu.updateDragHover(rawX, rawY)
            override fun finishRadialDragSessionOnRelease(
                onSessionConsumed: () -> Unit,
                onResetUnboundBall: () -> Unit,
            ): Boolean = radialMenu.finishDragSessionOnRelease(
                onSessionConsumed = onSessionConsumed,
                onResetUnboundBall = onResetUnboundBall,
            )

            override fun performAction(action: PadAction, withHaptic: Boolean) =
                this@TouchpadService.performAction(action, withHaptic = withHaptic)
            override fun haptic(view: View?) = this@TouchpadService.haptic(view)
            override fun hapticLatch(view: View?) = this@TouchpadService.hapticLatch(view)
            override fun hapticRelease(view: View?) = this@TouchpadService.hapticRelease(view)
            override fun hapticEdgeTick(view: View?) = this@TouchpadService.hapticEdgeTick(view)

            override fun onBallAttached(ballView: View, lp: WindowManager.LayoutParams) {
                panel = ballView
                this@TouchpadService.panelParams = lp
            }
            override fun onBallHidden() {
                panel = null
                this@TouchpadService.panelParams = null
            }
            override fun onBallWindowDetachedFailure() {
                if (panel === floatingBall.ballView) {
                    removePanel(immediate = true, dismissDialog = false)
                } else {
                    floatingBall.onPanelRemoved()
                }
                windowRecovery.onFailure(OverlayRecoveryTarget.PANEL)
            }
        },
    )

    private val panelTransition: PanelTransitionController = PanelTransitionController(
        host = object : PanelTransitionHost {
            override val windowManager: WindowManager?
                get() = if (::wm.isInitialized) wm else null
            override val currentPanel: View? get() = panel
            override val currentPanelParams: WindowManager.LayoutParams? get() = panelParams

            override fun isMiniBall(view: View?): Boolean = view != null && view === floatingBall.ballView
            override fun ballRestingAlpha(): Float = floatingBall.restingAlpha()
            override fun onBeforeDetachPanelForTransition() {
                panelDragDeform.stopPanelDeformation(resetVisuals = true)
                layoutBatcher.clearPanelDirty()
                gestureDispatch.onPanelDetachedForTransition()
                resetPinholeRegionState()
            }
            override fun clearCurrentPanelRefs() {
                panel = null
                panelParams = null
            }
        },
    )

    private val radialMenu: RadialMenuController = RadialMenuController(
        context = this,
        handler = main,
        hotPrefs = hotPrefs,
        host = object : RadialMenuHost {
            override val windowManager: WindowManager?
                get() = if (::wm.isInitialized) wm else null
            override val screenW: Int get() = this@TouchpadService.screenW
            override val screenH: Int get() = this@TouchpadService.screenH
            override val scaledTouchSlopPx: Float get() = cachedScaledTouchSlopPx
            override val activeRotationLockMode: ScreenRotationLockMode
                get() = rotationGuard.activeRotationLockMode

            override fun refreshScreenMetrics() = this@TouchpadService.refreshScreenMetrics()
            override fun isDarkTheme(): Boolean = this@TouchpadService.isDarkTheme()
            override fun resolveCachedServiceTheme(dark: Boolean): SettingsTheme =
                this@TouchpadService.resolveCachedServiceTheme(dark)
            override fun rippleColorStateList(ripple: Int): ColorStateList =
                this@TouchpadService.rippleColorStateList(ripple)
            override fun dpToPx(dp: Int): Int = dp(dp)

            override val hasBoundFloatingBall: Boolean
                get() = floatingBall.ballView != null && panel === floatingBall.ballView && panelParams != null

            override fun resolveBoundBallOriginPx(outOrigin: FloatArray): Int =
                floatingBall.resolveBoundOriginPx(outOrigin)

            override fun currentBallFrameSizePx(): Int = floatingBall.currentFrameSizePx()
            override fun onBallBoundOpen(dragSession: Boolean) = floatingBall.onRadialBoundOpen(dragSession)
            override fun onBallBoundRestore(animated: Boolean) = floatingBall.onRadialBoundRestore(animated)
            override fun onBallBoundTransitionToTapMode() = floatingBall.onRadialBoundTransitionToTapMode()
            override fun onBallBoundHubPressChanged(pressed: Boolean) =
                floatingBall.onRadialBoundHubPressChanged(pressed)
            override fun onBallBoundHubDragStart() = floatingBall.onRadialBoundHubDragStart()
            override fun onBallBoundHubDragEnd(animated: Boolean) = floatingBall.onRadialBoundHubDragEnd(animated)
            override fun onBallBoundHubDragCancel(wasDragged: Boolean) =
                floatingBall.onRadialBoundHubDragCancel(wasDragged)
            override fun onNonDragSessionOpened() = floatingBall.onRadialNonDragSessionOpened()

            override fun onBeforeShow() {
                dismissActiveDialog(allowResumeAutoReturn = true)
                ballHintPill.hide(animated = false)
            }

            override fun performAction(action: PadAction, withHaptic: Boolean) =
                this@TouchpadService.performAction(action, withHaptic = withHaptic)

            override fun syncTorchCallbackSubscription() =
                this@TouchpadService.syncTorchCallbackSubscription()

            override fun haptic(view: View?) = this@TouchpadService.haptic(view)
            override fun hapticLatch(view: View?) = this@TouchpadService.hapticLatch(view)
            override fun hapticEdgeTick(view: View?) = this@TouchpadService.hapticEdgeTick(floatingBall.ballView ?: view)
            override fun hapticCancel() = floatingBall.hapticCancel(fallbackView = panel)
            override fun scheduleBallHubPull(tx: Float, ty: Float) = layoutBatcher.scheduleBallHubPull(tx, ty)
            override fun clearBallHubPull() = layoutBatcher.clearBallHubPull()

            override fun refreshRadialHotPrefs(): Boolean {
                if (!this@TouchpadService::prefs.isInitialized) return false
                hotPrefs.refreshBallRadial(prefs)
                return true
            }
        },
    )

    private val touchpadGesture: TouchpadGestureEngine = TouchpadGestureEngine(
        host = object : TouchpadGestureHost {
            override val screenW: Int get() = this@TouchpadService.screenW
            override val screenH: Int get() = this@TouchpadService.screenH
            override val density: Float get() = resources.displayMetrics.density
            override val padCornerRadius: Float get() = this@TouchpadService.padCornerRadius
            override val isDragging: Boolean get() = gestureDispatch.dragging
            override val isPassThroughActive: Boolean get() = gestureDispatch.isPassThroughActive
            override val isFullPanelVisible: Boolean get() = this@TouchpadService.isFullPanelVisible()
            override val hasPendingTouchableRegion: Boolean get() = layoutBatcher.hasPendingTouchableRegion()
            override val isTrailingPinholeScheduled: Boolean get() = pinholeRegion.isTrailingCommitScheduled
            override val cursorX: Float get() = this@TouchpadService.cursorX
            override val cursorY: Float get() = this@TouchpadService.cursorY

            override val sensitivity: Float get() = hotPrefs.sensitivity
            override val pointerAccelEnabled: Boolean get() = hotPrefs.pointerAccelEnabled
            override val pointerAccelMinMul: Float get() = hotPrefs.pointerAccelMinMul
            override val pointerAccelMaxMul: Float get() = hotPrefs.pointerAccelMaxMul
            override val pointerAccelThresholdDpPerSec: Float get() = hotPrefs.pointerAccelThresholdDpPerSec
            override val pressFeedback: Boolean get() = hotPrefs.pressFeedback
            override val touchRingEnabled: Boolean get() = hotPrefs.touchRingEnabled
            override val padEdgeDeadZoneDp: Int get() = hotPrefs.padEdgeDeadZoneDp
            override val longPressMs: Int get() = hotPrefs.longPressMs
            override val padDragLockGestureEnabled: Boolean get() = hotPrefs.padDragLockGestureEnabled
            override val padDragLockExtraHoldMs: Int get() = hotPrefs.padDragLockExtraHoldMs
            override val haptics: Boolean get() = hotPrefs.haptics
            override val edgeHaptics: Boolean get() = hotPrefs.edgeHaptics

            override fun dpToPx(dp: Int): Int = dp(dp)
            override fun onCancelPanelGlide() = panelDragDeform.cancelPanelGlide(persistPosition = true)
            override fun onSyncScreenBounds() = syncScreenBoundsIfChanged(rebuildNow = false)
            override fun onCursorMoved(nextX: Float, nextY: Float) {
                this@TouchpadService.cursorX = nextX
                this@TouchpadService.cursorY = nextY
                updateCursor()
            }
            override fun onCursorEdgeMotion(
                vxDpPerSec: Float,
                edgePushX: Float,
                edgePushY: Float,
                eventTimeNs: Long,
            ) {
                (cursorView as? CursorArrowView)?.onCursorMotion(
                    vxDpPerSec = vxDpPerSec,
                    edgePushX = edgePushX,
                    edgePushY = edgePushY,
                    eventTimeNs = eventTimeNs,
                )
            }
            override fun onEdgeHapticTick() = hapticEdgeTick()
            override fun onHapticLatch() = hapticLatch()

            override fun onPadPressDown(rawX: Float, rawY: Float, localX: Float, localY: Float) {
                updatePadNormCoords(localX, localY, rawX, rawY)
                padArea?.let { pad ->
                    PressFeedback.applyPadDown(pad, padNormOut[0], padNormOut[1], resources.displayMetrics.density)
                }
            }
            override fun onPadPressMove(rawX: Float, rawY: Float, localX: Float, localY: Float) {
                updatePadNormCoords(localX, localY, rawX, rawY)
                padArea?.let { pad ->
                    PressFeedback.applyPadMove(pad, padNormOut[0], padNormOut[1], resources.displayMetrics.density)
                }
            }
            override fun onPadPressRelease() {
                padArea?.let { pad -> PressFeedback.applyPadRelease(pad) }
            }

            override fun onCursorTouchDown(eventTimeNs: Long, longPressMs: Long) {
                (cursorView as? CursorArrowView)?.onPadTouchDown(eventTimeNs, longPressMs)
            }
            override fun onCursorMovedPastSlop() {
                (cursorView as? CursorArrowView)?.onPadMovedPastSlop()
            }
            override fun onCursorLongPressLatched() {
                (cursorView as? CursorArrowView)?.onLongPressLatched()
            }
            override fun onCursorTouchUp() {
                (cursorView as? CursorArrowView)?.onPadTouchUp()
            }

            override fun onTouchRingPress() = touchRingOverlay.pressUntilRelease()
            override fun onTouchRingMove(x: Float, y: Float, immediate: Boolean) =
                touchRingOverlay.move(x, y, immediate = immediate)
            override fun onTouchRingRelease() = touchRingOverlay.release()

            override fun onDragStart(armTimeout: Boolean) = gestureDispatch.startDrag(armTimeout = armTimeout)
            override fun onDragEnd() = gestureDispatch.endDrag()
            override fun onDragCancel() = gestureDispatch.cancelDrag()
            override fun onDragPauseTimeout() = gestureDispatch.pauseDragTimeout()
            override fun onDragRefreshTimeout() = gestureDispatch.refreshDragTimeout()
            override fun onAppendDragTrail(x: Float, y: Float) = gestureDispatch.appendDragTrailPoint(x, y)

            override fun onTapClick() = tapOrDouble()
            override fun onLongPressAtCursor() =
                gestureDispatch.longPressAt(cursorX, cursorY, showFeedbackRing = false)
            override fun onCustomSwipe(
                startX: Float,
                startY: Float,
                endX: Float,
                endY: Float,
                vx: Float,
                vy: Float,
            ) = gestureDispatch.customSwipeAt(startX, startY, endX, endY, vx, vy)

            override fun onFlushTouchableRegion(force: Boolean) = flushPanelTouchableRegionNow(force = force)
            override fun onScheduleTouchableRegionUpdate() = scheduleTouchableRegionUpdate()
            override fun onFlushCancelledTapsIfIdle() = gestureDispatch.flushCancelledTapsIfIdle()
            override fun onFlushPendingBoundsRebuild() = flushPendingBoundsRebuild()
        },
        scheduler = HandlerGestureDispatchScheduler(main),
        clock = GestureClock { SystemClock.uptimeMillis() },
    )

    private val panelDragDeform: PanelDragDeformController = PanelDragDeformController(
        host = object : PanelDragDeformHost {
            override val screenW: Int get() = this@TouchpadService.screenW
            override val screenH: Int get() = this@TouchpadService.screenH
            override val density: Float get() = resources.displayMetrics.density
            override val panel: View? get() = this@TouchpadService.panel
            override val panelParams: WindowManager.LayoutParams? get() = this@TouchpadService.panelParams
            override val padArea: View? get() = this@TouchpadService.padArea
            override val isPrefsReady: Boolean get() = this@TouchpadService::prefs.isInitialized
            override val isPanelPositionLocked: Boolean get() = prefs.panelPositionLocked
            override val isPadFingerDown: Boolean get() = touchpadGesture.isFingerDown
            override val panelWidthDp: Int get() = prefs.panelWidthDp
            override val padWidthPercent: Int get() = prefs.padWidthPercent
            override val extraHeightDp: Int get() = prefs.extraHeightDp

            override fun isMiniBall(view: View?): Boolean = view != null && view === floatingBall.ballView
            override fun isLandscape(): Boolean = this@TouchpadService.isLandscape()
            override fun dpToPx(dp: Int): Int = dp(dp)
            override fun spacingPx(): Int = this@TouchpadService.spacingPx()
            override fun panelHeightFor(widthPx: Int, extraDp: Int): Int =
                this@TouchpadService.panelHeightFor(widthPx, extraDp)
            override fun syncScreenBoundsIfChanged(rebuildNow: Boolean) =
                this@TouchpadService.syncScreenBoundsIfChanged(rebuildNow)
            override fun layoutControlChildrenForResize(root: FrameLayout, width: Int, height: Int) =
                layoutControlChildren(root, width, height, updateAppearance = false)
            override fun setPadPosition(land: Boolean, x: Int, y: Int, panelW: Int, panelH: Int) =
                prefs.setPadPosition(land, x, y, screenW = screenW, screenH = screenH, panelW = panelW, panelH = panelH)
            override fun setPanelSize(widthDp: Int, widthPercent: Int, extraHeightDp: Int) =
                prefs.setPanelSize(widthDp, widthPercent, extraHeightDp)
            override fun maybeUpsampleTouchpadBg() = this@TouchpadService.maybeUpsampleTouchpadBg()
            override fun keepPanelInBounds() = this@TouchpadService.keepPanelInBounds()
            override fun notifyPanelResized(widthDp: Int, extraHeightDp: Int) {
                onPanelResized?.invoke(widthDp, extraHeightDp)
            }
            override fun markPanelLayoutDirty() = layoutBatcher.markPanelDirty()
            override fun hasPendingPanelLayout(): Boolean = layoutBatcher.hasPendingPanel()
            override fun markTouchableRegionDirty() = layoutBatcher.markTouchableRegionDirty()
            override fun scheduleLayoutFlush() = this@TouchpadService.scheduleLayoutFlush()
            override fun flushPendingLayoutsNow() = this@TouchpadService.flushPendingLayoutsNow()
            override fun scheduleTouchableRegionUpdate() = this@TouchpadService.scheduleTouchableRegionUpdate()
            override fun flushCancelledTapsIfIdle() = gestureDispatch.flushCancelledTapsIfIdle()
            override fun flushPendingBoundsRebuild() = this@TouchpadService.flushPendingBoundsRebuild()
            override fun showPositionLockedToast() = toast(getString(R.string.panel_position_locked_toast))
        },
    )

    private val actionDispatcher: ServiceActionDispatcher = ServiceActionDispatcher(
        context = this,
        handler = main,
        host = object : ServiceActionHost {
            override val screenW: Int get() = this@TouchpadService.screenW
            override val screenH: Int get() = this@TouchpadService.screenH
            override val scrollDistanceDp: Int get() = prefs.scrollDistanceDp
            override val swipeDistanceDp: Int get() = prefs.swipeDistanceDp
            override val excludeFromRecents: Boolean get() = prefs.excludeFromRecents
            override val rootInActiveWindow: AccessibilityNodeInfo?
                get() = this@TouchpadService.rootInActiveWindow
            override val settingsActivityClass: Class<*> get() = MainActivity::class.java

            override fun dpToPx(dp: Int): Int = dp(dp)
            override fun tapAtCursor() = gestureDispatch.tapAt(cursorX, cursorY)
            override fun longPressAtCursor() = gestureDispatch.longPressAt(cursorX, cursorY)
            override fun toggleDragLock() {
                if (landscapeAutoHidden) return
                if (gestureDispatch.dragging) gestureDispatch.endDrag() else gestureDispatch.startDrag()
            }
            override fun swipeBy(dx: Float, dy: Float, durationMs: Long) =
                gestureDispatch.swipeBy(dx, dy, durationMs)
            override fun dispatchPageTurnGesture(
                gesture: GestureDescription,
                checkPoints: FloatArray,
                startPoints: FloatArray,
                expectedMs: Long,
            ) = gestureDispatch.dispatch(
                gesture,
                checkPoints = checkPoints,
                startPoints = startPoints,
                expectedMs = expectedMs,
            )
            override fun performGlobalAction(action: Int): Boolean =
                this@TouchpadService.performGlobalAction(action)
            override fun toggleFlashlight() = this@TouchpadService.toggleFlashlight()
            override fun toggleRadialMenu(kind: RadialMenuKind) =
                radialMenu.toggle(dragSession = false, kind = kind)
            override fun rotateClockwise() = rotationGuard.rotateClockwise()
            override fun applyRotationLockMode(mode: ScreenRotationLockMode) =
                rotationGuard.applyRotationLockMode(mode)
            override fun toggleMinimize() = this@TouchpadService.toggleMinimize()
            override fun haptic() = this@TouchpadService.haptic()
            override fun showToast(message: String) = toast(message)
        },
    )

    // 独立于服务主 Handler，避免 onInterrupt() 清空 main 消息队列时丢失待刷新的偏好任务或卡死 flushScheduled
    private val prefRefreshHandler = Handler(Looper.getMainLooper())

    private val prefRefreshCoalescer: PrefRefreshCoalescer = PrefRefreshCoalescer(
        scheduler = HandlerGestureDispatchScheduler(prefRefreshHandler),
        onRefreshHotAll = { if (this::prefs.isInitialized) hotPrefs.refreshAll(prefs) },
        onRefreshPointer = { if (this::prefs.isInitialized) hotPrefs.refreshPointer(prefs) },
        onRefreshPadFeedback = { if (this::prefs.isInitialized) hotPrefs.refreshPadFeedback(prefs) },
        onRefreshFloatingBallSize = { if (this::prefs.isInitialized) hotPrefs.refreshFloatingBallSize(prefs) },
        onRefreshBallRadial = { if (this::prefs.isInitialized) hotPrefs.refreshBallRadial(prefs) },
        onRefreshBallGesture = { if (this::prefs.isInitialized) hotPrefs.refreshBallGesture(prefs) },
        onInvalidateThemeCache = { invalidateCachedServiceTheme() },
        onSyncA11yEvents = { syncAccessibilityEventSubscription() },
        onSyncTorchCallback = { syncTorchCallbackSubscription() },
    )

    private val prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!this::prefs.isInitialized) return@OnSharedPreferenceChangeListener
        prefRefreshCoalescer.onKeyChanged(key)
    }

    private val debouncedKeyboardMinimizeRunnable = Runnable {
        syncKeyboardMinimize()
    }

    private var lastPanelScreenW = 0
    private var lastPanelScreenH = 0
    private var lastPanelLandscape = false
    // 可见性先于窗口重建生效；异步手势回调不能在隐藏期间重新创建圆环。
    private var landscapeAutoHidden = false
    private var lastPanelDark = false
    private var lastPanelDensity = 0f
    private var actionButtonDownCount = 0
    private var activeButtonCancelCallback: (() -> Unit)? = null
    private var pendingBoundsRebuild = false
    private var pendingKeyboardMinimizeSync = false
    private var lastObservedImeVisible = false
    private var awaitImeBaselineOnNextSync = false
    private val deferredBoundsCheckRunnable = Runnable {
        if (!shouldDeferRebuildNow()) {
            syncScreenBoundsIfChanged(rebuildNow = true)
        } else {
            syncScreenBoundsIfChanged(rebuildNow = false)
        }
    }
    private val flushBoundsRebuildRunnable = Runnable {
        if (shouldDeferRebuildNow()) return@Runnable
        if (pendingBoundsRebuild) {
            pendingBoundsRebuild = false
            pendingKeyboardMinimizeSync = false
            buildPanel()
            syncCursorSizeForCurrentDensity()
            updateCursor(immediate = true)
            syncKeyboardMinimize(animate = false)
        } else if (pendingKeyboardMinimizeSync) {
            pendingKeyboardMinimizeSync = false
            syncKeyboardMinimize(animate = true)
        }
    }

    private fun shouldDeferRebuildNow(): Boolean = shouldDeferPanelRebuild(
        padFingerDown = touchpadGesture.isFingerDown,
        movingPanel = panelDragDeform.isMovingOrGliding,
        resizingPanel = panelDragDeform.isResizingPanel,
        isDraggingBall = floatingBall.isDragging,
        ballTouchDown = floatingBall.isTouchDown,
        isWaitingForBallDoubleTap = floatingBall.isWaitingForDoubleTap,
        actionButtonDownCount = actionButtonDownCount,
        isDispatchingGesture = gestureDispatch.isBusy,
        isPassThroughActive = gestureDispatch.isPassThroughActive,
    )

    /**
     * 惰性同步屏幕尺寸：替代常驻 DisplayListener，彻底消除 LTPO 屏幕每次 120↔90↔60↔30↔10↔1Hz
     * 自动换档时唤醒服务主线程；在 ACTION_DOWN 传 rebuildNow = false 仅更新边界不毁窗，
     * 待手势与派发彻底结束后再异步安全重建，杜绝手势中途或 ACTION_UP 同步撕毁接收触摸的窗口。
     */
    private fun syncScreenBoundsIfChanged(rebuildNow: Boolean) {
        if (!::wm.isInitialized || !::prefs.isInitialized) return
        val oldW = screenW
        val oldH = screenH
        refreshScreenMetrics()
        if (screenW != oldW || screenH != oldH) {
            cursorX = clampGestureCoord(cursorX, screenW)
            cursorY = clampGestureCoord(cursorY, screenH)
            touchpadGesture.syncEdgeHapticPosition(cursorX, cursorY)
            if (rebuildNow && !shouldDeferRebuildNow()) {
                pendingBoundsRebuild = false
                main.removeCallbacks(flushBoundsRebuildRunnable)
                buildPanel()
                syncCursorSizeForCurrentDensity()
                updateCursor(immediate = true)
            } else {
                pendingBoundsRebuild = true
            }
        }
    }

    private fun flushPendingBoundsRebuild() {
        if (shouldDeferRebuildNow()) return
        windowRecovery.onInteractionIdle()
        if (!pendingBoundsRebuild && !pendingKeyboardMinimizeSync) return
        main.removeCallbacks(flushBoundsRebuildRunnable)
        // 异步投递至下一轮消息循环：确保当前 ACTION_UP 完成 finishInputEvent 且已入队的穿透手势先完成，不中途毁窗
        main.post(flushBoundsRebuildRunnable)
    }

    private var activeDialog: AlertDialog? = null
    private val actionPickerSession = ButtonSlotEditSession()
    private val imeBoundsRect = Rect()
    private val panelLocationOnScreen = IntArray(2)

    private var cachedServiceTheme: SettingsTheme? = null
    private var cachedServiceThemeDark = false
    private var cachedServiceThemeDynamic = false
    private var cachedServiceThemeAccent = 0

    private fun invalidateCachedServiceTheme() {
        cachedServiceTheme = null
    }

    private fun resolveCachedServiceTheme(dark: Boolean): SettingsTheme {
        val dynamic = prefs.dynamicColor
        val accent = prefs.uiAccentColor
        val cached = cachedServiceTheme
        if (cached != null &&
            cachedServiceThemeDark == dark &&
            cachedServiceThemeDynamic == dynamic &&
            cachedServiceThemeAccent == accent
        ) {
            return cached
        }
        return resolveSettingsTheme(this, dark, dynamic, accent).also {
            cachedServiceTheme = it
            cachedServiceThemeDark = dark
            cachedServiceThemeDynamic = dynamic
            cachedServiceThemeAccent = accent
        }
    }

    private var panel: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var padArea: View? = null
    private var padControlRect = ControlRect(0, 0, 0, 0)
    private val actionViews = mutableListOf<View>()
    private val actionSlots = mutableListOf<Int>()

    /** 当前显示的键位页（0 起）。面板收起再展开 / 配置变更重建时归零。 */
    private var activePage = 0
    private var lastAppliedPageConfig: CustomLayoutConfig? = null
    private var lastControlLayout: ControlLayout? = null
    private var pageReturnScheduled = false
    private val pageReturnRunnable: Runnable = Runnable {
        pageReturnScheduled = false
        returnToFirstButtonPage(deferIfTouching = true)
    }

    private fun refreshHotPrefs() {
        if (!this::prefs.isInitialized) return
        hotPrefs.refreshAll(prefs)
    }

    private fun scheduleLayoutFlush() = layoutBatcher.scheduleFlush()

    private fun flushPendingLayoutsNow() = layoutBatcher.flushNow()

    private fun cancelPendingLayouts() = layoutBatcher.cancelAll()

    private fun resetPinholeRegionState() = pinholeRegion.reset()

    private fun scheduleTouchableRegionUpdate() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !isFullPanelVisible()) return
        layoutBatcher.markTouchableRegionDirty()
        layoutBatcher.scheduleFlush()
    }

    private fun collectPinholeCandidatePoints(): Int {
        var count = pinholeRegion.appendPoint(0, cursorX, cursorY)
        if (touchpadGesture.isCustomSwipeArmed) {
            count = pinholeRegion.appendPoint(count, touchpadGesture.swipeStartX, touchpadGesture.swipeStartY)
        }
        return gestureDispatch.collectPinholePointsInto(pinholeRegion, count)
    }

    private fun flushPanelTouchableRegionNow(force: Boolean = false) {
        pinholeRegion.flushNow(
            force = force,
            isFullPanelVisible = isFullPanelVisible(),
            panel = panel,
            panelParams = panelParams,
            padFingerDown = touchpadGesture.isFingerDown,
            panelLocationOnScreen = panelLocationOnScreen,
        )
    }

    private fun isFullPanelVisible(): Boolean = panel != null && panel !== floatingBall.ballView

    private fun maybeUpsampleTouchpadBg() {
        touchpadBg.maybeUpsample(
            isFullPanelVisible = isFullPanelVisible(),
            padW = padControlRect.w,
            padH = padControlRect.h,
            padViewProvider = { padArea as? TouchpadSurfaceView },
        )
    }

    fun reloadTouchpadBackground() {
        touchpadBg.reload(
            isFullPanelVisible = isFullPanelVisible(),
            hasRunningOutgoing = panelTransition.hasRunningOutgoing,
            padW = padControlRect.w,
            padH = padControlRect.h,
            padViewProvider = { padArea as? TouchpadSurfaceView },
            focusXPercent = { prefs.touchpadBgFocusXPercent },
            focusYPercent = { prefs.touchpadBgFocusYPercent },
        )
    }

    private var cursorView: View? = null
    private var cursorParams: WindowManager.LayoutParams? = null

    private var screenW = 0
    private var screenH = 0
    private var cursorX = 0f
    private var cursorY = 0f

    // 热路径复用的基本类型临时缓冲，消除 120–360Hz ACTION_MOVE 短命堆分配
    private val padNormOut = FloatArray(2)

    // 按钮水波纹 ColorStateList 缓存：18 键共享同一实例
    private var cachedRippleColor = 0
    private var cachedRippleCsl: ColorStateList? = null
    private var lastRejectHapticMs = -1000L

    // 键盘弹出时自动最小化的标记存在 Prefs.minimizedByKeyboard（服务重启后也能自动还原）

    // ───────────────────────── 生命周期 ─────────────────────────

    override fun onServiceConnected() {
        super.onServiceConnected()
        cleanedUp = false
        instance = this

        prefs = Prefs(this)
        powerThermal.initScreenState()
        refreshHotPrefs()
        cachedScaledTouchSlopPx = runCatching { ViewConfiguration.get(this).scaledTouchSlop.toFloat() }.getOrDefault(0f)
        touchpadBg.refreshPresence()
        prefs.registerChangeListener(prefChangeListener)
        syncAccessibilityEventSubscription()

        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        refreshScreenMetrics()
        cursorX = clampGestureCoord(screenW / 2f, screenW)
        cursorY = clampGestureCoord(screenH / 2f, screenH)
        buildPanel()
        if (isFullPanelVisible() && cursorView != null) {
            updateCursor(immediate = true)
        }
        // 服务被重启时可能正处于「键盘自动收起」状态：键盘已经不在了就立刻还原
        if (!powerThermal.isScreenOff) {
            syncKeyboardMinimize(animate = false)
        }
        KeepAliveService.onAccessibilityConnected(this)
        TouchpadTileService.requestTileUpdate(this)

        powerThermal.register()
        syncTorchCallbackSubscription()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanupService()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanupService()
        super.onDestroy()
    }

    private fun cleanupService() {
        if (cleanedUp) return
        cleanedUp = true
        windowRecovery.destroy()
        cancelPageAutoReturn()
        powerThermal.destroy()
        torchController.destroy()
        if (this::prefs.isInitialized) {
            runCatching { prefs.unregisterChangeListener(prefChangeListener) }
        }
        prefRefreshCoalescer.clearPending()
        prefRefreshHandler.removeCallbacksAndMessages(null)
        dismissActiveDialog(allowResumeAutoReturn = false)
        actionPickerSession.reset()
        radialMenu.destroy()
        rotationGuard.destroy()
        cancelPendingLayouts()
        main.removeCallbacks(deferredBoundsCheckRunnable)
        main.removeCallbacks(flushBoundsRebuildRunnable)
        main.removeCallbacks(debouncedKeyboardMinimizeRunnable)
        actionDispatcher.cancelPendingActions()
        touchRingOverlay.cancelIdleRemoval()
        pinholeRegion.cancelTrailingCommit()
        pendingBoundsRebuild = false
        pendingKeyboardMinimizeSync = false
        lastObservedImeVisible = false
        awaitImeBaselineOnNextSync = false
        gestureDispatch.resetState(clearQueue = true)
        main.removeCallbacksAndMessages(null)
        instance = null
        KeepAliveService.onAccessibilityDisconnected(this)
        TouchpadTileService.requestTileUpdate(this)
        onPanelResized = null
        gestureDispatch.cancelDrag()
        touchRingOverlay.destroy()
        ballHintPill.destroy()
        panelTransition.cancelTransitions(immediate = true)
        removePanel(immediate = true)
        panelDragDeform.destroy()
        floatingBall.destroy()
        touchpadGesture.resetPointerTrackers()
        touchpadGesture.resetEdgeHaptics()
        removeCursorWindow(immediate = true)
        touchpadBg.destroy()
        cachedRippleCsl = null
        invalidateCachedServiceTheme()
    }

    private fun onScreenTurnedOn() {
        syncAccessibilityEventSubscription()
        syncTorchCallbackSubscription()
        syncScreenBoundsIfChanged(rebuildNow = true)
        flushPendingBoundsRebuild()
        windowRecovery.recoverMissingOnResume()
        if (this::prefs.isInitialized && shouldSubscribeAccessibilityWindowEvents(
                screenOff = false,
                minimizeOnKeyboard = prefs.minimizeOnKeyboard,
                minimized = prefs.minimized,
                minimizedByKeyboard = prefs.minimizedByKeyboard,
                autoHiddenInLandscape = isAutoHiddenInLandscape(),
            )
        ) {
            main.removeCallbacks(debouncedKeyboardMinimizeRunnable)
            main.postDelayed(debouncedKeyboardMinimizeRunnable, SCREEN_ON_IME_SYNC_DELAY_MS)
        }
    }

    private fun onScreenTurnedOff() {
        windowRecovery.cancelAll()
        main.removeCallbacks(debouncedKeyboardMinimizeRunnable)
        syncAccessibilityEventSubscription()
        syncTorchCallbackSubscription()
        actionDispatcher.cancelPendingActions()
        val wasSubPage = activePage != 0
        resetButtonPageState()
        if (wasSubPage && isFullPanelVisible()) {
            (panel as? FrameLayout)?.let { refreshPageButtons(it, animate = false) }
        }
        main.removeCallbacks(deferredBoundsCheckRunnable)
        main.removeCallbacks(flushBoundsRebuildRunnable)
        touchpadBg.cancelPendingUpsample()
        touchRingOverlay.cancelIdleRemoval()
        pinholeRegion.cancelTrailingCommit()
        pendingKeyboardMinimizeSync = false
        awaitImeBaselineOnNextSync = false
        cancelPendingLayouts()
        activeButtonCancelCallback?.invoke()
        activeButtonCancelCallback = null
        actionButtonDownCount = 0
        panelDragDeform.onScreenOff()
        padArea?.let { PressFeedback.cancel(it) }
        actionViews.forEach { PressFeedback.cancel(it) }
        floatingBall.onScreenOff()
        (cursorView as? CursorArrowView)?.resetDynamics()
        // 息屏时清空挂起/未完结的手势派发，防止系统息屏吞掉 GestureResultCallback 导致亮屏后永久死锁或卡在不可触摸态
        gestureDispatch.resetState(clearQueue = true)
        touchpadGesture.onScreenOff()
        // 始终清理退场过渡窗并恢复当前入场面板的静息透明度，避免息屏中断过渡动画导致透明可触摸窗残留
        panelTransition.cancelTransitions(immediate = false)
        panel?.let { current ->
            current.animate().cancel()
            current.scaleX = 1f
            current.scaleY = 1f
            current.alpha = if (current === floatingBall.ballView) floatingBall.restingAlpha() else 1f
        }
        touchRingOverlay.onScreenOff(isDragging = gestureDispatch.dragging)
        touchpadBg.onScreenOff(isFullPanelVisible(), panelTransition.hasRunningOutgoing)
        if (cursorView?.visibility != View.VISIBLE) {
            (cursorView as? CursorArrowView)?.releaseCachedBitmap()
        }
        dismissActiveDialog(allowResumeAutoReturn = false)
        radialMenu.destroy()
        ballHintPill.remove(immediate = false)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        touchpadBg.onTrimMemory(isFullPanelVisible(), panelTransition.hasRunningOutgoing)
        if (cursorView?.visibility != View.VISIBLE) {
            (cursorView as? CursorArrowView)?.releaseCachedBitmap()
        }
        touchRingOverlay.onTrimMemory(
            level = level,
            isFullPanelVisible = isFullPanelVisible(),
            isBusy = touchpadGesture.isCustomSwipeArmed || gestureDispatch.dragging,
        )
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    private fun dismissActiveDialog(allowResumeAutoReturn: Boolean = false) {
        val dialog = activeDialog
        activeDialog = null
        val shouldResume = actionPickerSession.end(allowResumeAutoReturn = allowResumeAutoReturn)
        dialog?.let { runCatching { if (it.isShowing) it.dismiss() } }
        if (shouldResume) {
            resumeAutoReturnAfterPicker()
        }
    }

    private fun isAutoHiddenInLandscape(landscape: Boolean = isLandscape()): Boolean =
        this::prefs.isInitialized && shouldAutoHideInLandscape(
            landscape,
            prefs.autoHideLandscape,
            rotationGuard.isForced,
        )

    /**
     * 动态同步无障碍事件订阅与交互窗口列表标志：
     * - 息屏、手动收起为悬浮球、横屏自动隐藏或关闭「键盘弹出自动收起」且非键盘自动收起态时，
     *   同步将 eventTypes 置 0 并清除 FLAG_RETRIEVE_INTERACTIVE_WINDOWS，消除本进程与 system_server 的无效唤醒；
     * - 完整触控板可见且开启开关，或当前处于键盘自动收起态时，重新启用订阅。
     */
    private fun syncAccessibilityEventSubscription() {
        if (!this::prefs.isInitialized) return
        runCatching {
            val info = serviceInfo ?: return@runCatching
            val needsWindowEvents = shouldSubscribeAccessibilityWindowEvents(
                screenOff = powerThermal.isScreenOff,
                minimizeOnKeyboard = prefs.minimizeOnKeyboard,
                minimized = prefs.minimized,
                minimizedByKeyboard = prefs.minimizedByKeyboard,
                autoHiddenInLandscape = isAutoHiddenInLandscape(),
            )
            val desiredFlags = resolveAccessibilityWindowSubscriptionFlags(
                currentFlags = info.flags,
                retrieveInteractiveWindowsFlag = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS,
                subscribeWindowEvents = needsWindowEvents,
            )
            val desiredEvents = if (needsWindowEvents) {
                AccessibilityEvent.TYPE_WINDOWS_CHANGED
            } else {
                0
            }
            if (info.flags != desiredFlags || info.eventTypes != desiredEvents) {
                info.flags = desiredFlags
                info.eventTypes = desiredEvents
                serviceInfo = info
            }
        }
    }

    override fun onInterrupt() {
        windowRecovery.cancelAll()
        cancelPageAutoReturn()
        cancelPendingLayouts()
        main.removeCallbacks(deferredBoundsCheckRunnable)
        main.removeCallbacks(flushBoundsRebuildRunnable)
        main.removeCallbacks(debouncedKeyboardMinimizeRunnable)
        actionDispatcher.cancelPendingActions()
        touchRingOverlay.cancelIdleRemoval()
        pinholeRegion.cancelTrailingCommit()
        pendingKeyboardMinimizeSync = false
        lastObservedImeVisible = false
        awaitImeBaselineOnNextSync = false
        activeButtonCancelCallback?.invoke()
        activeButtonCancelCallback = null
        actionButtonDownCount = 0
        floatingBall.onInterrupt()
        panelDragDeform.onInterrupt()
        touchpadGesture.onInterrupt()
        radialMenu.destroy()
        ballHintPill.remove(immediate = false)
        prefRefreshCoalescer.flushNow()
        main.removeCallbacksAndMessages(null)
        gestureDispatch.resetState(clearQueue = true)
        gestureDispatch.cancelDrag()
        if (!powerThermal.isScreenOff) {
            flushPendingBoundsRebuild()
            windowRecovery.recoverMissingOnResume()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (powerThermal.isScreenOff) return
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !shouldReactToWindowsChanged(event.windowChanges)) {
            return
        }
        main.removeCallbacks(debouncedKeyboardMinimizeRunnable)
        main.postDelayed(debouncedKeyboardMinimizeRunnable, IME_WINDOW_EVENT_DEBOUNCE_MS)
    }

    /**
     * 键盘弹出自动收起 / 键盘收起自动还原。
     * 「是不是键盘收起的」存在 Prefs 里：服务被系统重启后也能正确还原；
     * 自动收起期间关掉这个开关，也立即还原，不会一直卡在收起状态。
     */
    fun syncKeyboardMinimize(animate: Boolean = true) {
        main.removeCallbacks(debouncedKeyboardMinimizeRunnable)
        if (!this::prefs.isInitialized || powerThermal.isScreenOff) return
        if (!prefs.minimizeOnKeyboard) {
            if (prefs.minimizedByKeyboard) {
                if (shouldDeferRebuildNow()) {
                    pendingKeyboardMinimizeSync = true
                    return
                }
                pendingKeyboardMinimizeSync = false
                lastObservedImeVisible = false
                awaitImeBaselineOnNextSync = false
                prefs.setMinimizedState(minimized = false, minimizedByKeyboard = false)
                syncAccessibilityEventSubscription()
                buildPanel(animate = animate)
                TouchpadTileService.requestTileUpdate(this)
            } else {
                pendingKeyboardMinimizeSync = false
                lastObservedImeVisible = false
                awaitImeBaselineOnNextSync = false
                syncAccessibilityEventSubscription()
            }
            return
        }
        // 已由用户手动收起且非键盘触发时，无需再跨进程查询 getWindows()
        if (prefs.minimized && !prefs.minimizedByKeyboard) {
            pendingKeyboardMinimizeSync = false
            awaitImeBaselineOnNextSync = false
            return
        }
        val ime = isImeVisible()
        val decision = resolveKeyboardMinimizeDecision(
            minimizeOnKeyboard = true,
            minimized = prefs.minimized,
            minimizedByKeyboard = prefs.minimizedByKeyboard,
            imeVisible = ime,
            wasImeVisible = lastObservedImeVisible,
            awaitImeBaseline = awaitImeBaselineOnNextSync,
        )
        when (decision.action) {
            KeyboardMinimizeAction.MINIMIZE_FOR_KEYBOARD -> {
                if (shouldDeferRebuildNow()) {
                    pendingKeyboardMinimizeSync = true
                    return
                }
                pendingKeyboardMinimizeSync = false
                lastObservedImeVisible = decision.nextImeVisible
                awaitImeBaselineOnNextSync = decision.nextAwaitImeBaseline
                prefs.setMinimizedState(minimized = true, minimizedByKeyboard = true)
                buildPanel(animate = animate)
                TouchpadTileService.requestTileUpdate(this)
            }
            KeyboardMinimizeAction.RESTORE_FROM_KEYBOARD -> {
                if (shouldDeferRebuildNow()) {
                    pendingKeyboardMinimizeSync = true
                    return
                }
                pendingKeyboardMinimizeSync = false
                lastObservedImeVisible = decision.nextImeVisible
                awaitImeBaselineOnNextSync = decision.nextAwaitImeBaseline
                prefs.setMinimizedState(minimized = false, minimizedByKeyboard = false)
                buildPanel(animate = animate)
                TouchpadTileService.requestTileUpdate(this)
            }
            KeyboardMinimizeAction.NONE -> {
                pendingKeyboardMinimizeSync = false
                lastObservedImeVisible = decision.nextImeVisible
                awaitImeBaselineOnNextSync = decision.nextAwaitImeBaseline
            }
        }
    }

    private fun syncLandscapeVisibility(landscape: Boolean) {
        val wasHidden = landscapeAutoHidden
        landscapeAutoHidden = isAutoHiddenInLandscape(landscape)
        if (landscapeAutoHidden) {
            windowRecovery.cancelAll()
            touchpadGesture.onLandscapeAutoHide()
            touchRingOverlay.remove()
            hideCursor()
        } else if (wasHidden && isFullPanelVisible() && !prefs.minimized) {
            // 快速转回竖屏时旧面板可能还在等待 UP/CANCEL，不能等下次尺寸变化才恢复光标。
            if (cursorView != null && cursorParams != null) {
                cursorView?.visibility = View.VISIBLE
            } else if (!shouldDeferRebuildNow()) {
                if (buildCursor()) {
                    updateCursor(immediate = true)
                }
            } else {
                windowRecovery.onFailure(OverlayRecoveryTarget.CURSOR)
            }
        }
    }

    private fun rebuildPanelForRotation(landscape: Boolean) {
        if (shouldDeferRebuildNow()) {
            pendingBoundsRebuild = true
            syncLandscapeVisibility(landscape)
        } else {
            buildPanel(landscape = landscape)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        main.removeCallbacks(deferredBoundsCheckRunnable)
        invalidateCachedServiceTheme()
        cachedScaledTouchSlopPx = runCatching { ViewConfiguration.get(this).scaledTouchSlop.toFloat() }
            .getOrDefault(cachedScaledTouchSlopPx)
        refreshScreenMetrics(newConfig)
        cursorX = clampGestureCoord(cursorX, screenW)
        cursorY = clampGestureCoord(cursorY, screenH)
        val newLand = isLandscape(newConfig)
        val newDark = isDarkTheme()
        val newDensity = resources.displayMetrics.density
        val visualChanged = screenW != lastPanelScreenW ||
            screenH != lastPanelScreenH ||
            newLand != lastPanelLandscape ||
            landscapeAutoHidden != isAutoHiddenInLandscape(newLand) ||
            newDark != lastPanelDark ||
            abs(newDensity - lastPanelDensity) > 0.01f
        if (visualChanged) {
            rebuildPanelForRotation(newLand)
            syncCursorSizeForCurrentDensity()
            updateCursor(immediate = true)
            syncAccessibilityEventSubscription()
        }
        // 部分定制系统在 onConfigurationChanged 瞬间 maximumWindowMetrics 滞后 1 帧，120ms 后静默兜底校验一次
        main.postDelayed(deferredBoundsCheckRunnable, 120L)
    }

    /** 设置界面改完之后调用：重建所有视图。 */
    fun reload() {
        if (!this::prefs.isInitialized) return
        prefRefreshCoalescer.clearPending()
        invalidateCachedServiceTheme()
        refreshHotPrefs()
        syncAccessibilityEventSubscription()
        syncTorchCallbackSubscription()
        touchRingOverlay.remove()
        gestureDispatch.resetState(clearQueue = true)
        removeCursorWindow(immediate = false)
        buildPanel()
        if (isFullPanelVisible() && cursorView != null) {
            updateCursor(immediate = true)
        }
        updateKeepAliveNotification()
    }

    /** 更新独立前台保活服务与常驻通知状态。 */
    fun updateKeepAliveNotification() {
        KeepAliveService.sync(this)
    }

    fun cancelKeepAliveNotification() {
        KeepAliveService.sync(this)
    }

    /** 实时平滑更新触控板尺寸与边距（拖拽缩放键或滑动条时调用，绝不重建窗口，零闪烁）。 */
    fun updatePanelGeometry() {
        if (!this::prefs.isInitialized) return
        val root = panel as? FrameLayout ?: return
        if (root === floatingBall.ballView) return
        if (!panelDragDeform.isMovingPanel) panelDragDeform.stopPanelDeformation(resetVisuals = true)
        val window = panelParams ?: return
        val widthRange = controlWidthRange(screenW, resources.displayMetrics.density)
        val widthPx = if (prefs.panelWidthDp > 0) {
            dp(prefs.panelWidthDp)
        } else {
            screenW * prefs.padWidthPercent / 100
        }.coerceIn(widthRange.first, widthRange.last)
        val heightPx = panelHeightFor(widthPx, prefs.extraHeightDp)
        val clampedX = clampCoordToScreen(window.x, widthPx, screenW)
        val clampedY = clampCoordToScreen(window.y, heightPx, screenH)
        val layoutChanged = window.x != clampedX || window.y != clampedY ||
            window.width != widthPx || window.height != heightPx
        window.x = clampedX
        window.y = clampedY
        window.width = widthPx
        window.height = heightPx
        root.layoutParams = window
        lastAppliedPageConfig = prefs.activeCustomLayoutForPage(activePage.coerceIn(0, prefs.buttonPageCount - 1))
        layoutControlChildren(root, widthPx, heightPx, updateAppearance = false)
        if (layoutChanged) {
            layoutBatcher.markPanelDirty()
            scheduleLayoutFlush()
        }
        touchpadBg.scheduleUpsample()
    }

    /** 实时平滑更新触控板颜色、透明度与按键样式（零闪烁、复用 Drawable 零重建）。 */
    fun updatePanelAppearance() {
        if (!this::prefs.isInitialized) return
        val root = panel as? FrameLayout ?: return
        if (root === floatingBall.ballView) return
        val window = panelParams ?: return
        layoutControlChildren(root, window.width, window.height, updateAppearance = true)
        refreshDragButtons()
    }

    private fun getAccentColor(dark: Boolean): Int {
        if (prefs.uiAccentColor == COLOR_DYNAMIC || (prefs.dynamicColor && prefs.uiAccentColor == 0)) {
            return resolveDynamicAccentColor(this, dark)
        }
        return resolveUiAccentColor(prefs.uiAccentColor, dark)
    }

    /** 实时平滑更新悬浮球尺寸、透明度与颜色（零闪烁、原地复用 Drawable 与 LayoutParams）。 */
    fun updateBallAppearance() {
        floatingBall.updateAppearance()
    }

    /** 实时平滑更新光标大小、透明度与颜色（零闪烁）。 */
    fun updateCursorAppearance() {
        if (!this::prefs.isInitialized) return
        val cv = cursorView ?: return
        val cp = cursorParams ?: return
        val size = dp(prefs.cursorSizeDp.coerceIn(CURSOR_MIN_DP, CURSOR_MAX_DP))
        cv.alpha = prefs.cursorOpacityPercent.coerceIn(10, 100) / 100f
        (cv as? CursorArrowView)?.pointerColor = prefs.cursorColor
        if (cp.width != size || cp.height != size) {
            cp.width = size
            cp.height = size
            val sizePx = size.toFloat()
            cp.x = cursorViewOriginCoord(cursorX, sizePx)
            cp.y = cursorViewOriginCoord(cursorY, sizePx)
            layoutBatcher.markCursorDirty()
            scheduleLayoutFlush()
        }
        cv.invalidate()
    }

    /** 屏幕密度或显示尺寸变化时同步光标窗口像素尺寸，供紧随其后的 updateCursor(immediate = true) 提交。 */
    private fun syncCursorSizeForCurrentDensity() {
        if (!this::prefs.isInitialized) return
        val cp = cursorParams ?: return
        val size = dp(prefs.cursorSizeDp.coerceIn(CURSOR_MIN_DP, CURSOR_MAX_DP))
        if (cp.width != size || cp.height != size) {
            cp.width = size
            cp.height = size
            cursorView?.invalidate()
        }
    }

    /** 实时平滑更新点击特效颜色与开关（零闪烁），关闭时彻底移除悬浮窗释放显存，不在设置切换时触发屏幕预览。 */
    fun updateTouchRingAppearance() {
        if (!this::prefs.isInitialized) return
        refreshHotPrefs()
        val enabled = hotPrefs.touchRingEnabled
        if (!enabled) {
            touchRingOverlay.remove()
            return
        }
        touchRingOverlay.updateAccent(resolveTouchRingColor())
    }

    fun toggleMinimize() {
        val currentlyMinimized = when {
            isFullPanelVisible() -> false
            floatingBall.ballView != null -> true
            else -> prefs.minimized
        }
        val expanding = currentlyMinimized
        val wasMinimizedByKeyboard = prefs.minimizedByKeyboard
        pendingKeyboardMinimizeSync = false
        main.removeCallbacks(debouncedKeyboardMinimizeRunnable)
        prefs.setMinimizedState(minimized = !currentlyMinimized, minimizedByKeyboard = false)
        if (expanding && prefs.minimizeOnKeyboard) {
            if (wasMinimizedByKeyboard) {
                lastObservedImeVisible = true
                awaitImeBaselineOnNextSync = false
                if (!isAutoHiddenInLandscape()) {
                    main.postDelayed(debouncedKeyboardMinimizeRunnable, IME_WINDOW_EVENT_DEBOUNCE_MS)
                }
            } else if (!isAutoHiddenInLandscape()) {
                if (isImeVisible()) {
                    lastObservedImeVisible = true
                    awaitImeBaselineOnNextSync = false
                } else {
                    lastObservedImeVisible = false
                    awaitImeBaselineOnNextSync = true
                    main.postDelayed(debouncedKeyboardMinimizeRunnable, IME_WINDOW_EVENT_DEBOUNCE_MS)
                }
            } else {
                lastObservedImeVisible = false
                awaitImeBaselineOnNextSync = false
            }
        } else {
            lastObservedImeVisible = false
            awaitImeBaselineOnNextSync = false
        }
        buildPanel(animate = true, dismissDialog = false)
        TouchpadTileService.requestTileUpdate(this)
    }

    // ───────────────────────── 视图构建 ─────────────────────────

    private fun refreshScreenMetrics(config: Configuration? = null) {
        val conf = config ?: resources.configuration
        val isLand = isLandscape(conf)
        val resolved = if (::wm.isInitialized) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.maximumWindowMetrics.bounds
                resolveScreenBounds(bounds.width(), bounds.height(), isLand, trustWindowMetrics = true)
            } else {
                val dm = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(dm)
                resolveScreenBounds(dm.widthPixels, dm.heightPixels, isLand, trustWindowMetrics = false)
            }
        } else {
            val dm = resources.displayMetrics
            resolveScreenBounds(dm.widthPixels, dm.heightPixels, isLand, trustWindowMetrics = false)
        }
        if (resolved.x > 0 && resolved.y > 0) {
            screenW = resolved.x
            screenH = resolved.y
        }
    }

    private fun applyCutoutMode(lp: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun isLandscape(config: Configuration? = null): Boolean {
        val orient = config?.orientation ?: resources.configuration.orientation
        return orient == Configuration.ORIENTATION_LANDSCAPE
    }

    private fun isDarkTheme(): Boolean {
        val sysDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return prefs.themeMode.resolvesToDark(sysDark)
    }

    private fun removeCursorWindow(immediate: Boolean = false) {
        layoutBatcher.clearCursorDirty()
        (cursorView as? CursorArrowView)?.resetDynamics()
        cursorView?.let { v ->
            if (::wm.isInitialized) {
                if (immediate) {
                    runCatching { wm.removeViewImmediate(v) }.onFailure { runCatching { wm.removeView(v) } }
                } else {
                    runCatching { wm.removeView(v) }
                }
            }
        }
        cursorView = null
        cursorParams = null
    }

    private fun buildCursor(fromRecovery: Boolean = false): Boolean {
        if (cleanedUp || !::wm.isInitialized || !::prefs.isInitialized) return false
        if (!fromRecovery) {
            windowRecovery.onBeginAttempt(OverlayRecoveryTarget.CURSOR, fromRecovery = false)
        }
        removeCursorWindow(immediate = false)
        val size = dp(prefs.cursorSizeDp.coerceIn(CURSOR_MIN_DP, CURSOR_MAX_DP))
        val visibleNow = shouldShowCursorOverlay(prefs.minimized, isAutoHiddenInLandscape()) && isFullPanelVisible()
        val v = CursorArrowView(this).apply {
            pointerColor = prefs.cursorColor
            alpha = prefs.cursorOpacityPercent.coerceIn(10, 100) / 100f
            dynamicsEnabled = hotPrefs.pressFeedback
            conservePower = powerThermal.isConservePower
            setDragArmed(gestureDispatch.dragging, triggerPop = false)
            visibility = if (visibleNow) View.VISIBLE else View.GONE
        }
        val sizePx = size.toFloat()
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = cursorViewOriginCoord(cursorX, sizePx)
            y = cursorViewOriginCoord(cursorY, sizePx)
            windowAnimations = 0
            applyCutoutMode(this)
        }
        if (runCatching { wm.addView(v, lp) }.isFailure) {
            cursorView = null
            cursorParams = null
            if (!fromRecovery) {
                windowRecovery.onFailure(OverlayRecoveryTarget.CURSOR)
            }
            return false
        }
        cursorView = v
        cursorParams = lp
        if (!fromRecovery) {
            windowRecovery.onSucceeded(OverlayRecoveryTarget.CURSOR)
        }
        return true
    }

    private fun hideCursor() {
        (cursorView as? CursorArrowView)?.resetDynamics()
        cursorView?.visibility = View.GONE
        (cursorView as? CursorArrowView)?.releaseCachedBitmap()
    }

    private fun buildPanel(
        animate: Boolean = false,
        dismissDialog: Boolean = true,
        landscape: Boolean = isLandscape(),
        fromRecovery: Boolean = false,
    ): Boolean {
        if (cleanedUp || !::wm.isInitialized || !::prefs.isInitialized) return false
        if (!fromRecovery) {
            windowRecovery.onBeginAttempt(OverlayRecoveryTarget.PANEL, fromRecovery = false)
        }
        pendingBoundsRebuild = false
        main.removeCallbacks(flushBoundsRebuildRunnable)
        lastPanelScreenW = screenW
        lastPanelScreenH = screenH
        lastPanelLandscape = landscape
        lastPanelDark = isDarkTheme()
        lastPanelDensity = resources.displayMetrics.density
        radialMenu.dismiss(immediate = true)
        // 展开/收起（含手动切换与软键盘自动收起还原）时做过渡动画：旧窗口先摘下来单独播放退场，再建新窗口播放入场。
        val outgoing = if (animate) panelTransition.detachPanelForTransition() else null
        removePanel(dismissDialog = dismissDialog)
        val animateEntrance = shouldAnimatePanelEntrance(
            animate = animate,
            hasOutgoing = outgoing != null,
            isMinimized = prefs.minimized,
            hideFloatingBall = prefs.hideFloatingBall,
        )
        // 新窗口在 addView 之前就设为透明，第一帧不会以完整样子闪一下
        panelTransition.enteringWithTransition = animateEntrance
        // 横屏自动隐藏整块触控板与光标，避免无触控板可驱动时残留冻结光标；若用户主动锁定屏幕方向则豁免自动隐藏
        syncLandscapeVisibility(landscape)
        if (landscapeAutoHidden) {
            windowRecovery.cancelAll()
            outgoing?.let { panelTransition.finishOutgoing(it) }
            panelTransition.enteringWithTransition = false
            touchpadBg.scheduleRelease()
            syncAccessibilityEventSubscription()
            return true
        }
        if (prefs.minimized) {
            // 最小化悬浮球态不需要光标：切为 GONE 释放窗口 Surface 并安全丢弃预渲染位图引用
            touchpadGesture.resetPointerTrackers()
            hideCursor()
            windowRecovery.cancel(OverlayRecoveryTarget.CURSOR)
            val attachResult = floatingBall.attachMiniDot(enteringWithTransition = panelTransition.enteringWithTransition)
            touchpadBg.scheduleRelease()
            touchRingOverlay.removeIfIdle()
            when (attachResult) {
                FloatingBallAttachResult.FAILED -> {
                    syncAccessibilityEventSubscription()
                    outgoing?.let { panelTransition.finishOutgoing(it) }
                    panelTransition.enteringWithTransition = false
                    if (!fromRecovery) {
                        windowRecovery.onFailure(OverlayRecoveryTarget.PANEL)
                    }
                    return false
                }
                FloatingBallAttachResult.HIDDEN_BY_PREF -> {
                    windowRecovery.cancel(OverlayRecoveryTarget.PANEL)
                }
                FloatingBallAttachResult.ATTACHED -> {
                    if (!fromRecovery) {
                        windowRecovery.onSucceeded(OverlayRecoveryTarget.PANEL)
                    }
                }
            }
        } else {
            touchpadBg.cancelPendingRelease()
            val panelAttached = addFullPanel()
            if (!panelAttached) {
                hideCursor()
                windowRecovery.cancel(OverlayRecoveryTarget.CURSOR)
                syncAccessibilityEventSubscription()
                outgoing?.let { panelTransition.finishOutgoing(it) }
                panelTransition.enteringWithTransition = false
                if (!fromRecovery) {
                    windowRecovery.onFailure(OverlayRecoveryTarget.PANEL)
                }
                return false
            }
            if (!fromRecovery) {
                windowRecovery.onSucceeded(OverlayRecoveryTarget.PANEL)
            }
            if (cursorView != null && cursorParams != null) {
                cursorView?.visibility = View.VISIBLE
            } else if (!windowRecovery.isPending(OverlayRecoveryTarget.CURSOR)) {
                if (buildCursor(fromRecovery = false)) {
                    updateCursor(immediate = true)
                }
            }
        }
        syncAccessibilityEventSubscription()
        panelTransition.enteringWithTransition = false
        if (!dismissDialog && activeDialog?.isShowing == true && isFullPanelVisible()) {
            raiseCursorAboveOverlays()
        }
        touchRingOverlay.clear()
        touchRingOverlay.markNeedsRaise()
        if (outgoing != null) {
            panelTransition.playTransition(outgoing)
        } else if (animateEntrance) {
            panelTransition.playEntrance()
        }
        return true
    }

    private fun removePanel(immediate: Boolean = false, dismissDialog: Boolean = true) {
        // 面板收起 / 重建 / 配置变更：键位页回到第 1 页并清理延迟回首页回调
        resetButtonPageState()
        panelDragDeform.onPanelRemoved()
        ballHintPill.remove(immediate = immediate)
        if (dismissDialog) {
            dismissActiveDialog(allowResumeAutoReturn = false)
            radialMenu.dismiss(immediate = immediate)
        }
        layoutBatcher.clearPanelDirty()
        touchpadBg.cancelPendingUpsample()
        activeButtonCancelCallback?.invoke()
        activeButtonCancelCallback = null
        actionButtonDownCount = 0
        padArea?.let {
            PressFeedback.cancel(it)
            it.animate().cancel()
        }
        actionViews.forEach { retireActionButtonViewState(it) }
        touchpadGesture.onPanelRemoved()
        // 拖拽锁定状态（以及跟随光标的圆环）跨面板重建保留，不在这里结束
        panel?.let { v ->
            v.animate().setListener(null).cancel()
            if (immediate) {
                runCatching { wm.removeViewImmediate(v) }.onFailure { runCatching { wm.removeView(v) } }
            } else {
                // 使用异步 removeView：避免在 ACTION_UP 同步执行 removeViewImmediate 提前销毁 InputChannel
                runCatching { wm.removeView(v) }
            }
        }
        panel = null
        panelParams = null
        floatingBall.onPanelRemoved()
        padArea = null
        padControlRect = ControlRect(0, 0, 0, 0)
        actionViews.clear()
        actionSlots.clear()
        lastAppliedPageConfig = null
        gestureDispatch.onPanelRemoved()
        resetPinholeRegionState()
    }

    private fun panelLayoutParams(w: Int, h: Int): WindowManager.LayoutParams {
        val lp = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        )
        lp.gravity = Gravity.TOP or Gravity.START
        // 关掉系统默认的窗口进出动画：它会给被移除的窗口拍一帧快照再淡出，
        // 和我们自己的缩放动画叠在一起就是「残影」。
        lp.windowAnimations = 0
        applyCutoutMode(lp)
        val land = isLandscape()
        val position = prefs.resolvePadPosition(land, w, h, screenW, screenH)
        if (position != null) {
            lp.x = position.x
            lp.y = position.y
        } else {
            lp.x = (screenW - w) / 2
            lp.y = screenH - h - dp(12)
        }
        return lp
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addFullPanel(): Boolean {
        val dark = isDarkTheme()
        val p = palette(dark)
        val widthRange = controlWidthRange(screenW, resources.displayMetrics.density)
        val widthPx = if (prefs.panelWidthDp > 0) {
            dp(prefs.panelWidthDp)
        } else {
            screenW * prefs.padWidthPercent / 100
        }.coerceIn(widthRange.first, widthRange.last)
        val heightPx = panelHeightFor(widthPx)

        // 根容器本身不处理触摸：只有设成「移动触控板」的按键可以拖动面板。
        // 使用 DeformablePanelLayout 以支持拖动面板移动时的整板方向形变与弹性回弹。
        val root = DeformablePanelLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = getString(R.string.control_surface_content_description)
        }

        val pad = TouchpadSurfaceView(this).apply {
            contentDescription = getString(R.string.touchpad_content_description)
            cameraDistance = 1400f * resources.displayMetrics.density
            isHapticFeedbackEnabled = false
            conservePower = powerThermal.isConservePower
            setOnTouchListener { v, e ->
                if (e.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                handlePadTouch(e)
                true
            }
        }
        padArea = pad
        root.addView(pad)

        // 槽位与布局一一对应；设为「无」的槽位留空，不会让后面的按钮挪位。
        // 背景由 layoutControlChildren 统一一次生成并后续原地更新，避免创建期重复分配。
        val pages = prefs.buttonPages()
        val page = activePage.coerceIn(0, pages.lastIndex)
        activePage = page
        lastAppliedPageConfig = prefs.activeCustomLayoutForPage(page)
        val buttons = pages[page]
        buttons.forEachIndexed { slot, action ->
            val button = createSlotButton(slot, action) ?: return@forEachIndexed
            actionViews += button
            actionSlots += slot
            root.addView(button)
        }
        layoutControlChildren(root, widthPx, heightPx, updateAppearance = true, precomputedPalette = p, precomputedDark = dark)
        // 拖拽锁定进行中，但当前面板与手势均无法结束拖拽（既没有「拖拽锁定」键，也关闭了触控板二阶拖拽手势）：
        // 再也没法落位结束，直接取消拖拽（不注入手势）。
        if (gestureDispatch.dragging &&
            !canFinishDragLock(pages, hotPrefs.padDragLockGestureEnabled)
        ) {
            gestureDispatch.cancelDrag()
        }
        if (gestureDispatch.dragging) refreshDragButtons(precomputedPalette = p, precomputedDark = dark)

        val lp = panelLayoutParams(widthPx, heightPx)
        if (panelTransition.enteringWithTransition) root.alpha = 0f
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                if (panel === root) {
                    flushPanelTouchableRegionNow(force = true)
                }
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        })
        if (runCatching { wm.addView(root, lp) }.isFailure) {
            actionViews.forEach { retireActionButtonViewState(it) }
            padArea = null
            actionViews.clear()
            actionSlots.clear()
            return false
        }
        panel = root
        panelParams = lp
        root.post {
            if (!cleanedUp && panel === root) {
                val land = isLandscape()
                val panelW = root.width.takeIf { it > 0 } ?: lp.width
                val panelH = root.height.takeIf { it > 0 } ?: lp.height
                if (prefs.resolvePadPosition(land, panelW, panelH, screenW, screenH) == null) {
                    val position = clampPanelPosition((screenW - panelW) / 2, screenH - panelH - dp(12), panelW, panelH, screenW, screenH)
                    lp.x = position.x
                    lp.y = position.y
                    if (updatePanelWindowLayoutOrRecover(root, lp) == WindowFlushOutcome.RETRY) {
                        layoutBatcher.markPanelDirty()
                        scheduleLayoutFlush()
                    }
                } else {
                    keepPanelInBounds()
                }
                flushPanelTouchableRegionNow(force = true)
            }
        }
        return true
    }

    private fun spacingPx(): Int = dp(prefs.buttonSpacingDp.coerceIn(0, BUTTON_SPACING_MAX_DP))

    /** 面板高度 = 当前宽度下最紧凑的网格高度（自定义多页取全部启用页最大值防跳动） + 用户加的额外高度，不超过屏幕。 */
    private fun panelHeightFor(widthPx: Int, extraDp: Int = prefs.extraHeightDp): Int {
        val density = resources.displayMetrics.density
        val gapPx = spacingPx()
        val customLayouts = prefs.activeCustomLayouts()
        val grid = if (customLayouts.isNotEmpty()) {
            customLayouts.maxOf { customControlGridHeight(widthPx, density, gapPx, it) }
        } else {
            controlGridHeight(widthPx, density, gapPx, prefs.buttonCount)
        }
        return (grid + dp(extraDp.coerceIn(0, panelExtraHeightLimitDp(screenW, screenH, density)))).coerceAtMost(maxOf(grid, screenH))
    }

    private fun applyRectParams(view: View, r: ControlRect) {
        val existing = view.layoutParams as? FrameLayout.LayoutParams
        if (existing != null) {
            if (existing.width == r.w && existing.height == r.h &&
                existing.leftMargin == r.x && existing.topMargin == r.y &&
                existing.gravity == (Gravity.TOP or Gravity.START)
            ) {
                return
            }
            existing.width = r.w
            existing.height = r.h
            existing.gravity = Gravity.TOP or Gravity.START
            existing.leftMargin = r.x
            existing.topMargin = r.y
            view.layoutParams = existing
        } else {
            view.layoutParams = FrameLayout.LayoutParams(r.w, r.h).apply {
                gravity = Gravity.TOP or Gravity.START
                leftMargin = r.x
                topMargin = r.y
            }
        }
    }

    /** 等间距网格：按钮之间、按钮与触控板之间都是同一个间距。 */
    private fun layoutControlChildren(
        root: FrameLayout,
        width: Int,
        height: Int,
        updateAppearance: Boolean = true,
        precomputedPalette: TouchpadPalette? = null,
        precomputedDark: Boolean? = null,
        updatePadAppearance: Boolean = updateAppearance,
    ) {
        val density = resources.displayMetrics.density
        val page = activePage.coerceIn(0, prefs.buttonPageCount - 1)
        val buttons = currentPageButtons()
        val customConfig = prefs.activeCustomLayoutForPage(page)
        val layout = computeControlLayoutFor(
            width, height, density, spacingPx(), prefs.buttonCount, customConfig, buttons,
        )
        lastControlLayout = layout
        padControlRect = layout.pad
        padCornerRadius = layout.button * 0.42f

        padArea?.let { applyRectParams(it, layout.pad) }

        val dark = precomputedDark ?: isDarkTheme()
        val p = if (updateAppearance) (precomputedPalette ?: palette(dark)) else null
        val padPalette = if (updatePadAppearance) (p ?: precomputedPalette ?: palette(dark)) else null

        (padArea as? TouchpadSurfaceView)?.apply {
            cornerRadiusPx = padCornerRadius
            pageCount = prefs.buttonPageCount
            activePage = this@TouchpadService.activePage
            if (padPalette != null) {
                pageIndicatorColor = getAccentColor(dark)
                isDarkTheme = dark
                baseColor = padPalette.padBg
                strokeColor = padPalette.padStroke
                glassTintColor = padPalette.padTint
                opacityPercent = prefs.touchpadOpacityPercent
                bgFocusXPercent = prefs.touchpadBgFocusXPercent
                bgFocusYPercent = prefs.touchpadBgFocusYPercent
                customBackgroundBitmap = touchpadBg.ensureLoadedForRect(layout.pad.w, layout.pad.h) { bmp ->
                    (padArea as? TouchpadSurfaceView)?.let { surface ->
                        surface.customBackgroundBitmap = bmp
                        surface.invalidate()
                    }
                }
            }
        }

        val strokePx = dp(1).toFloat()
        val opacity = prefs.opacityPercent
        val standardIconPx = (layout.button * 0.56f).roundToInt()
        val iconMarginPx = dp(3)

        actionViews.forEachIndexed { index, view ->
            val slot = actionSlots.getOrNull(index) ?: return@forEachIndexed
            val rect = layout.slots.getOrNull(slot) ?: return@forEachIndexed
            applyRectParams(view, rect)

            if (updateAppearance && p != null) {
                val action = buttons.getOrNull(slot)
                val isHandle = action == PadAction.MOVE_PANEL || action == PadAction.RESIZE_PANEL
                val btnBg = if (isHandle) p.handleBg else p.buttonBg
                val btnStroke = if (isHandle) p.handleStroke else p.buttonStroke
                val btnText = if (isHandle) p.handleText else p.buttonText
                val btnTint = if (isHandle) p.handleTint else p.buttonTint

                applyButtonBackground(view, btnBg, btnStroke, p.ripple, dark, btnTint, strokePx, opacity, density, rect.w, rect.h)
                (view as? ImageView)?.setColorFilter(btnText)
            } else {
                view.background?.setBounds(0, 0, rect.w, rect.h)
            }

            val minDim = minOf(rect.w, rect.h).coerceAtLeast(1)
            val minIconPx = minOf(dp(5), minDim)
            val maxIconPx = (minDim - iconMarginPx).coerceAtLeast(minIconPx)
            val iconPx = minOf(standardIconPx, maxIconPx).coerceAtLeast(minIconPx)
            val padX = ((rect.w - iconPx) / 2).coerceAtLeast(0)
            val padY = ((rect.h - iconPx) / 2).coerceAtLeast(0)
            if (view.paddingLeft != padX || view.paddingTop != padY || view.paddingRight != padX || view.paddingBottom != padY) {
                view.setPadding(padX, padY, padX, padY)
            }
        }
        root.requestLayout()
        if (prefs.customLayoutEnabled || PadAction.NONE in buttons) scheduleTouchableRegionUpdate()
    }

    // ───────────────────────── 外观 ─────────────────────────

    private fun palette(dark: Boolean): TouchpadPalette =
        resolveTouchpadMaterialPalette(
            context = this,
            customColor = prefs.touchpadColor,
            isDark = dark,
            uiAccentColor = prefs.uiAccentColor,
            dynamicColor = prefs.dynamicColor,
        )

    private fun rippleColorStateList(ripple: Int): ColorStateList {
        val cached = cachedRippleCsl
        if (cached != null && cachedRippleColor == ripple) return cached
        return ColorStateList.valueOf(ripple).also {
            cachedRippleColor = ripple
            cachedRippleCsl = it
        }
    }

    /** 复用并原地更新气泡按钮的 RippleDrawable/BubbleDrawable，首次不存在时才创建。 */
    private fun applyButtonBackground(
        view: View,
        color: Int,
        stroke: Int,
        ripple: Int,
        dark: Boolean,
        glassTint: Int,
        strokeWidthPx: Float,
        opacityPercent: Int,
        density: Float,
        width: Int,
        height: Int,
    ) {
        val existing = view.background as? RippleDrawable
        val existingContent = existing?.let { rd ->
            (0 until rd.numberOfLayers).firstNotNullOfOrNull { idx ->
                rd.getDrawable(idx) as? BubbleDrawable
            }
        }
        if (existing != null && existingContent != null) {
            if (existingContent.cachedRippleColor != ripple) {
                existingContent.cachedRippleColor = ripple
                existing.setColor(rippleColorStateList(ripple))
            }
            existingContent.updateStyle(
                baseColor = color,
                strokeColor = stroke,
                strokeWidthPx = strokeWidthPx,
                opacityPercent = opacityPercent,
                dark = dark,
                glassTint = glassTint,
                density = density,
            )
            if (width > 0 && height > 0) {
                existing.setBounds(0, 0, width, height)
            }
            return
        }
        val bg = buttonBackground(color, stroke, ripple, dark, glassTint, strokeWidthPx, opacityPercent, density)
        if (width > 0 && height > 0) {
            bg.setBounds(0, 0, width, height)
        }
        view.background = bg
    }

    /** 饱满气泡按钮背景：高不透明度呈 Material You，中低不透明度呈 Apple 液态玻璃，带按压水波纹反馈。 */
    private fun buttonBackground(
        color: Int,
        stroke: Int,
        ripple: Int,
        dark: Boolean = isDarkTheme(),
        glassTint: Int = color,
        strokeWidthPx: Float = dp(1).toFloat(),
        opacityPercent: Int = prefs.opacityPercent,
        density: Float = resources.displayMetrics.density,
    ): Drawable {
        val mask = BubbleMaskDrawable()
        val content = BubbleDrawable(
            baseColor = color,
            strokeColor = stroke,
            strokeWidthPx = strokeWidthPx,
            opacityPercent = opacityPercent,
            isMask = false,
            dark = dark,
            glassTint = glassTint,
            density = density,
        ).apply {
            cachedRippleColor = ripple
        }
        return RippleDrawable(rippleColorStateList(ripple), content, mask)
    }

    /** 按当前槽位动作创建对应按键子视图；「无」返回 null（留空，不会让后面的按钮挪位）。 */
    private fun createSlotButton(slot: Int, action: PadAction): View? {
        val view = when (action) {
            PadAction.NONE -> return null
            PadAction.MOVE_PANEL -> makeHandle(action.iconRes) { v, e -> panelDragDeform.handleMoveTouch(v, e) }
                .also { it.contentDescription = getString(R.string.act_move_panel) }
            PadAction.RESIZE_PANEL -> makeHandle(action.iconRes) { v, e -> panelDragDeform.handleResizeTouch(v, e) }
                .also { it.contentDescription = getString(R.string.act_resize_panel) }
            else -> makeActionButton(slot, action)
        }
        view.tag = action
        return view
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun makeHandle(iconRes: Int, onTouch: (View, MotionEvent) -> Boolean): View =
        ImageView(this).apply {
            cameraDistance = 1400f * resources.displayMetrics.density
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.FIT_CENTER
            isClickable = true
            isHapticFeedbackEnabled = false
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (gestureDispatch.isPassThroughActive) return@setOnTouchListener false
                        v.isPressed = true
                        haptic(v)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (gestureDispatch.isPassThroughActive && !panelDragDeform.isMovingPanel && !panelDragDeform.isResizingPanel) {
                            return@setOnTouchListener false
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                    }
                }
                onTouch(v, e)
            }
        }

    private fun makeActionButton(slot: Int, action: PadAction): View = ImageView(this).apply {
        cameraDistance = 1400f * resources.displayMetrics.density
        setImageResource(action.iconRes)
        scaleType = ImageView.ScaleType.FIT_CENTER
        isClickable = true
        isHapticFeedbackEnabled = false
        contentDescription = getString(action.labelRes)
        attachActionButtonBehavior(this, slot, action)
    }

    private fun isActiveActionButton(button: View): Boolean =
        !cleanedUp &&
            button.isAttachedToWindow &&
            button.isEnabled &&
            button.isClickable &&
            isFullPanelVisible() &&
            button.parent === panel &&
            actionViews.any { it === button }

    private fun retireActionButtonViewState(view: View) {
        val retire = view.getTag(R.id.tag_action_button_retire) as? Runnable
        view.setTag(R.id.tag_action_button_retire, null)
        retire?.run()
        PressFeedback.cancel(view)
        view.setOnTouchListener(null)
        view.setOnClickListener(null)
        view.isPressed = false
        view.isClickable = false
        view.isEnabled = false
        view.contentDescription = null
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachActionButtonBehavior(
        button: View,
        slot: Int,
        action: PadAction,
    ) {
        val slop = maxOf(cachedScaledTouchSlopPx, dp(8).toFloat())
        val engine = ActionButtonInteractionEngine(
            host = object : ActionButtonInteractionHost {
                override val isPassThroughActive: Boolean
                    get() = gestureDispatch.isPassThroughActive

                override val isLongPressCustomizeEnabled: Boolean
                    get() = this@TouchpadService::prefs.isInitialized && prefs.longPressButtonToCustomize

                override val longPressCustomizeHoldMs: Long
                    get() = if (this@TouchpadService::prefs.isInitialized) prefs.buttonCustomizeHoldMs.toLong() else 0L

                override val isButtonActive: Boolean
                    get() = isActiveActionButton(button)

                override fun onDownCountChanged(delta: Int) {
                    actionButtonDownCount = (actionButtonDownCount + delta).coerceAtLeast(0)
                }

                override fun onRegisterCancelCallback(cancel: () -> Unit) {
                    activeButtonCancelCallback = cancel
                }

                override fun onClearCancelCallback(cancel: () -> Unit) {
                    if (activeButtonCancelCallback === cancel) {
                        activeButtonCancelCallback = null
                    }
                }

                override fun onPressedVisualChanged(pressed: Boolean) {
                    button.isPressed = pressed
                }

                override fun onApplyPressReleaseVisual() {
                    if (hotPrefs.pressFeedback) {
                        PressFeedback.applyButtonRelease(button)
                    }
                }

                override fun onPerformClick() {
                    button.performClick()
                }

                override fun onLongPressTriggered() {
                    haptic(button)
                    showActionPicker(slot, action)
                }

                override fun onExecuteClickAction() {
                    performAction(action)
                    onPanelButtonActionPerformed(action)
                }

                override fun onAfterTouchEnded() {
                    gestureDispatch.flushCancelledTapsIfIdle()
                    flushPendingBoundsRebuild()
                }
            },
            scheduler = HandlerGestureDispatchScheduler(main),
            slopPx = slop,
        )

        button.setTag(R.id.tag_action_button_retire, Runnable { engine.retire() })

        button.setOnClickListener {
            engine.onClick()
        }

        button.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                engine.onDetached()
            }
        })

        button.setOnTouchListener { v, event ->
            if (engine.retired || !isActiveActionButton(v)) {
                engine.resetState(releaseVisual = false)
                return@setOnTouchListener false
            }
            if (gestureDispatch.isPassThroughActive) {
                return@setOnTouchListener engine.onPassThroughTouchEvent(
                    isUpOrCancel = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL,
                    isMove = event.actionMasked == MotionEvent.ACTION_MOVE,
                    isPressed = v.isPressed,
                )
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    panelDragDeform.cancelPanelGlide(persistPosition = true)
                    syncScreenBoundsIfChanged(rebuildNow = false)
                    refreshPanelScreenLocation()
                    val accepted = engine.onTouchDown(
                        pointerId = event.getPointerId(0),
                        rawX = event.rawX,
                        rawY = event.rawY,
                        screenLeft = panelLocationOnScreen[0] + v.left,
                        screenTop = panelLocationOnScreen[1] + v.top,
                        width = v.width,
                        height = v.height,
                    )
                    if (!accepted) return@setOnTouchListener false
                    v.drawableHotspotChanged(event.x, event.y)
                    if (hotPrefs.pressFeedback) {
                        PressFeedback.applyButtonDown(v, event)
                    }
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!engine.isDown || engine.activePointerId == INVALID_POINTER_ID) return@setOnTouchListener true
                    val ptrIdx = event.findPointerIndex(engine.activePointerId)
                    if (ptrIdx < 0) return@setOnTouchListener true
                    val inside = engine.onTouchMove(
                        rawX = eventRawX(event, ptrIdx),
                        rawY = eventRawY(event, ptrIdx),
                    )
                    if (inside) {
                        v.drawableHotspotChanged(event.getX(ptrIdx), event.getY(ptrIdx))
                    }
                    if (hotPrefs.pressFeedback) {
                        PressFeedback.applyButtonMove(v, event, pointerIndex = ptrIdx)
                    }
                    true
                }

                MotionEvent.ACTION_POINTER_UP -> {
                    if (!engine.isDown || engine.activePointerId == INVALID_POINTER_ID) return@setOnTouchListener true
                    val actionIndex = event.actionIndex
                    if (event.getPointerId(actionIndex) != engine.activePointerId) return@setOnTouchListener true
                    engine.onTouchUp(eventRawX(event, actionIndex), eventRawY(event, actionIndex))
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!engine.isDown && !engine.longPressFired) {
                        engine.onUnhandledUpWhenIdle()
                        return@setOnTouchListener true
                    }
                    val ptrIdx = if (engine.activePointerId != INVALID_POINTER_ID) {
                        event.findPointerIndex(engine.activePointerId).coerceAtLeast(0)
                    } else {
                        0
                    }
                    engine.onTouchUp(eventRawX(event, ptrIdx), eventRawY(event, ptrIdx))
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    engine.onTouchCancel()
                    true
                }

                else -> engine.isDown
            }
        }
    }

    // ───────────────────────── 多页翻页 ─────────────────────────

    /** 当前页的按键列表（页码越界时钳到有效范围）。 */
    private fun currentPageButtons(): List<PadAction> {
        val pages = prefs.buttonPages()
        return pages[activePage.coerceIn(0, pages.lastIndex)]
    }

    private fun cancelPageAutoReturn() {
        pageReturnScheduled = false
        main.removeCallbacks(pageReturnRunnable)
    }

    private fun schedulePageAutoReturn() {
        if (cleanedUp || powerThermal.isScreenOff || !this::prefs.isInitialized) {
            cancelPageAutoReturn()
            return
        }
        if (!isFullPanelVisible() || activePage <= 0 || prefs.buttonPageCount <= 1) {
            cancelPageAutoReturn()
            return
        }
        pageReturnScheduled = true
        main.removeCallbacks(pageReturnRunnable)
        main.postDelayed(pageReturnRunnable, PAGE_AUTO_RETURN_DEBOUNCE_MS)
    }

    private fun resumeAutoReturnAfterPicker() {
        if (cleanedUp || powerThermal.isScreenOff || !this::prefs.isInitialized) return
        if (!isFullPanelVisible() || activePage <= 0) return
        if (prefs.buttonPageCount <= 1 || gestureDispatch.dragging) return
        if (prefs.buttonPageAutoReturn || PadAction.NEXT_PAGE !in currentPageButtons()) {
            schedulePageAutoReturn()
        }
    }

    private fun capturePageLayoutSnapshot(page: Int): ButtonPageLayoutSnapshot? {
        if (!this::prefs.isInitialized) return null
        val pageCount = prefs.buttonPageCount
        if (page !in 0 until pageCount) return null
        val customEnabled = prefs.customLayoutEnabled
        return ButtonPageLayoutSnapshot(
            customLayoutEnabled = customEnabled,
            presetButtonCount = prefs.buttonCount,
            customLayout = if (customEnabled) prefs.activeCustomLayoutForPage(page) else null,
        )
    }

    private fun resetButtonPageState() {
        activePage = 0
        cancelPageAutoReturn()
    }

    private fun returnToFirstButtonPage(deferIfTouching: Boolean = false) {
        cancelPageAutoReturn()
        if (activePage == 0 || !isFullPanelVisible()) {
            activePage = 0
            return
        }
        if (deferIfTouching && actionPickerSession.shouldDeferScheduledPageReturn()) {
            return
        }
        if (deferIfTouching && (panelDragDeform.isMovingPanel || panelDragDeform.isResizingPanel || actionButtonDownCount > 0 || touchpadGesture.isFingerDown)) {
            schedulePageAutoReturn()
            return
        }
        activePage = 0
        (panel as? FrameLayout)?.let { refreshPageButtons(it, animate = true) }
    }

    private fun switchToNextButtonPage() {
        cancelPageAutoReturn()
        val root = panel as? FrameLayout ?: return
        if (!isFullPanelVisible()) return
        val pageCount = prefs.buttonPageCount
        if (pageCount <= 1) return
        activePage = nextButtonPage(activePage, pageCount)
        refreshPageButtons(root, animate = true)
    }

    /** 设置页切换编辑页签时联动预览对应页（仅当完整面板展开且在多页模式下原地切换）。 */
    fun previewButtonPage(page: Int, animate: Boolean = true) {
        if (!this::prefs.isInitialized) return
        val root = panel as? FrameLayout ?: return
        if (!isFullPanelVisible()) return
        val pageCount = prefs.buttonPageCount
        if (pageCount <= 1) return
        val target = page.coerceIn(0, pageCount - 1)
        cancelPageAutoReturn()
        if (activePage == target) return
        activePage = target
        refreshPageButtons(root, animate = animate)
    }

    /**
     * 面板按键动作执行完之后：翻页键原地切页；其余动作按「执行后自动返回第 1 页」决策
     * 立即回首页 / 1500ms 无操作延迟回首页（连按顺延计时）/ 保持当前页。
     */
    private fun onPanelButtonActionPerformed(action: PadAction) {
        if (action == PadAction.NEXT_PAGE) {
            switchToNextButtonPage()
            return
        }
        val pageCount = prefs.buttonPageCount
        if (pageCount <= 1 || activePage <= 0) return
        val policy = resolvePageAutoReturn(
            action = action,
            pageCount = pageCount,
            activePage = activePage,
            autoReturnEnabled = prefs.buttonPageAutoReturn,
            pageHasNextKey = PadAction.NEXT_PAGE in currentPageButtons(),
            dragLockActive = gestureDispatch.dragging,
        )
        if (actionPickerSession.interceptAutoReturn(policy)) {
            cancelPageAutoReturn()
            return
        }
        when (policy) {
            PageReturnPolicy.NONE -> Unit
            PageReturnPolicy.IMMEDIATE -> returnToFirstButtonPage()
            PageReturnPolicy.DEBOUNCED -> schedulePageAutoReturn()
        }
    }

    /**
     * 原地刷新当前页按键：增 / 删 / 换槽位子视图，更新图标、回调、外观与可见性，
     * 绝不销毁重建 WindowManager 面板窗口（多页共享统一外框高度，零跳动、零闪烁）。
     * 若目标页的自定义布局结构与上一页不同，整页退场旧按键并平滑重建新页按键与触控板表面。
     * 带 110ms 缩放 / 淡入微动效（尊重 [ValueAnimator.areAnimatorsEnabled]）。
     */
    private fun refreshPageButtons(root: FrameLayout, animate: Boolean) {
        val window = panelParams ?: return
        val pages = prefs.buttonPages()
        val page = activePage.coerceIn(0, pages.lastIndex)
        activePage = page
        val target = pages[page]
        val targetConfig = prefs.activeCustomLayoutForPage(page)
        val layoutStructureChanged = targetConfig != lastAppliedPageConfig
        lastAppliedPageConfig = targetConfig
        val animateNow = animate && ValueAnimator.areAnimatorsEnabled()

        if (layoutStructureChanged) {
            for (idx in actionViews.indices.reversed()) {
                retireButtonView(root, actionViews[idx], animateNow)
            }
            actionViews.clear()
            actionSlots.clear()
        } else {
            // 1. 动作变化（含变 NONE）的槽位：旧视图退场
            for (idx in actionViews.indices.reversed()) {
                val slot = actionSlots[idx]
                val view = actionViews[idx]
                if ((view.tag as? PadAction) == target.getOrElse(slot) { PadAction.NONE }) continue
                actionViews.removeAt(idx)
                actionSlots.removeAt(idx)
                retireButtonView(root, view, animateNow)
            }
        }
        // 2. 新增 / 换动作的槽位：创建新视图并淡入
        for (slot in target.indices) {
            val action = target[slot]
            if (action == PadAction.NONE || actionSlots.contains(slot)) continue
            val button = createSlotButton(slot, action) ?: continue
            actionViews += button
            actionSlots += slot
            root.addView(button)
            if (animateNow) {
                button.alpha = 0f
                button.scaleX = PAGE_SWITCH_ICON_SCALE
                button.scaleY = PAGE_SWITCH_ICON_SCALE
                button.animate()
                    .alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(PAGE_SWITCH_ANIM_MS)
                    .start()
            }
        }
        layoutControlChildren(
            root,
            window.width,
            window.height,
            updateAppearance = true,
            updatePadAppearance = layoutStructureChanged,
        )
        if (layoutStructureChanged) {
            touchpadBg.scheduleUpsample()
        }
        refreshDragButtons()
        syncTorchCallbackSubscription()
        flushPanelTouchableRegionNow(force = true)
    }

    private fun retireButtonView(root: FrameLayout, view: View, animate: Boolean) {
        retireActionButtonViewState(view)
        if (!animate) {
            if (view.parent === root) root.removeView(view)
            return
        }
        view.animate()
            .alpha(0f).scaleX(PAGE_SWITCH_ICON_SCALE).scaleY(PAGE_SWITCH_ICON_SCALE)
            .setDuration(PAGE_SWITCH_ANIM_MS)
            .withEndAction { if (view.parent === root) root.removeView(view) }
            .start()
    }

    /**
     * 实际可见子区域矩形（面板局部坐标：触控板 + 各可见按键，向外各扩半个间距以覆盖按键间缝隙），
     * 供 API 33+ 非矩形可触摸区域使用。预设布局且无空槽位时返回 0（整块面板可触摸，保持旧行为）。
     */
    private fun collectPanelContentRects(out: IntArray): Int {
        val layout = lastControlLayout ?: return 0
        if (!isFullPanelVisible()) return 0
        val buttons = currentPageButtons()
        if (!prefs.customLayoutEnabled && PadAction.NONE !in buttons) return 0
        val panelW = panel?.width?.takeIf { it > 0 } ?: panelParams?.width ?: return 0
        val panelH = panel?.height?.takeIf { it > 0 } ?: panelParams?.height ?: return 0
        val inflate = (spacingPx() + 1) / 2
        var n = 0
        val capacity = out.size / 4
        for (i in -1 until actionViews.size) {
            if (n >= capacity) break
            val r = if (i < 0) {
                layout.pad
            } else {
                layout.slots.getOrNull(actionSlots.getOrNull(i) ?: continue) ?: continue
            }
            val base = n * 4
            out[base] = (r.x - inflate).coerceAtLeast(0)
            out[base + 1] = (r.y - inflate).coerceAtLeast(0)
            out[base + 2] = (r.x + r.w + inflate).coerceAtMost(panelW)
            out[base + 3] = (r.y + r.h + inflate).coerceAtMost(panelH)
            n++
        }
        return n
    }

    // ───────────────────────── 按钮长按换动作 ─────────────────────────

    private fun showActionPicker(slot: Int, current: PadAction) {
        if (cleanedUp || !this::prefs.isInitialized) return
        val hadPendingReturn = pageReturnScheduled || actionPickerSession.hasDeferredAutoReturn
        dismissActiveDialog(allowResumeAutoReturn = false)
        cancelPageAutoReturn()

        val pages = prefs.buttonPages()
        val targetPage = activePage.coerceIn(0, pages.lastIndex)
        val layoutSnapshot = capturePageLayoutSnapshot(targetPage)
        if (layoutSnapshot == null ||
            slot !in pages[targetPage].indices ||
            pages[targetPage][slot] != current
        ) {
            toast(getString(R.string.action_picker_target_stale))
            if (hadPendingReturn) {
                resumeAutoReturnAfterPicker()
            }
            return
        }

        val target = ButtonSlotEditTarget(
            page = targetPage,
            layout = layoutSnapshot,
            slot = slot,
            originalAction = current,
        )
        val sessionId = actionPickerSession.begin(target = target, hadPendingAutoReturn = hadPendingReturn)
        val dark = isDarkTheme()
        val accent = getAccentColor(dark)
        val dialog = ActionPicker.build(
            this,
            dark,
            current,
            actions = PadAction.TOUCHPAD_ACTIONS,
            accentColor = accent,
            allowOverlayAbove = true,
        ) { picked ->
            val currentPages = prefs.buttonPages()
            val result = actionPickerSession.validateAndCommit(
                sessionId = sessionId,
                picked = picked,
                currentPages = currentPages,
                currentLayoutForTargetPage = capturePageLayoutSnapshot(target.page),
                positionLocked = prefs.panelPositionLocked,
            )
            when (result.status) {
                ButtonSlotCommitStatus.INACTIVE_SESSION -> return@build
                ButtonSlotCommitStatus.STALE_TARGET -> {
                    toast(getString(R.string.action_picker_target_stale))
                    return@build
                }
                ButtonSlotCommitStatus.MOVE_KEY_GUARD_VIOLATED -> {
                    toast(getString(if (currentPages.size > 1) R.string.need_move_key_pages else R.string.need_move_key))
                    return@build
                }
                ButtonSlotCommitStatus.APPLIED -> {
                    val updatedPages = result.updatedPages ?: return@build
                    val commitPage = result.targetPage
                    prefs.setButtonPage(commitPage, updatedPages[commitPage])
                    if (gestureDispatch.dragging && !canFinishDragLock(updatedPages, hotPrefs.padDragLockGestureEnabled)) {
                        gestureDispatch.cancelDrag()
                    }
                    // 各页共享同一外框几何：仅当当前显示页仍为捕获的目标页时原地刷新，绝不以当前页覆盖别页
                    if (activePage == commitPage) {
                        (panel as? FrameLayout)?.takeIf { isFullPanelVisible() }?.let { refreshPageButtons(it, animate = true) }
                    } else {
                        syncTorchCallbackSubscription()
                    }
                }
            }
        }
        dialog.setOnDismissListener {
            if (activeDialog === dialog) {
                activeDialog = null
            }
            if (actionPickerSession.end(sessionId = sessionId, allowResumeAutoReturn = true)) {
                resumeAutoReturnAfterPicker()
            }
        }
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        activeDialog = dialog
        val shown = runCatching { dialog.show() }.isSuccess
        if (shown) {
            dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)
            raiseOverlaysAboveDialog()
        } else {
            if (activeDialog === dialog) {
                activeDialog = null
            }
            if (actionPickerSession.end(sessionId = sessionId, allowResumeAutoReturn = true)) {
                resumeAutoReturnAfterPicker()
            }
        }
    }

    /**
     * 将悬浮触控板面板与光标提升至长按自定义菜单之上，
     * 弹窗期间触控板与光标保持清晰可见且可直接操作（移动光标、点选/滚动选项、拖动面板）。
     */
    private fun raiseOverlaysAboveDialog() {
        val p = panel
        val lp = panelParams
        if (p != null && lp != null && isFullPanelVisible()) {
            panelDragDeform.stopPanelDeformation(resetVisuals = true)
            layoutBatcher.clearPanelDirty()
            gestureDispatch.onPanelReattached()
            resetPinholeRegionState()
            if (p.isAttachedToWindow) {
                runCatching { wm.removeViewImmediate(p) }.onFailure { runCatching { wm.removeView(p) } }
            }
            if (runCatching { wm.addView(p, lp) }.isSuccess) {
                windowRecovery.onSucceeded(OverlayRecoveryTarget.PANEL)
                p.post {
                    if (!cleanedUp && panel === p) {
                        flushPanelTouchableRegionNow(force = true)
                    }
                }
            } else {
                removePanel(immediate = true, dismissDialog = false)
                hideCursor()
                windowRecovery.cancel(OverlayRecoveryTarget.CURSOR)
                windowRecovery.onFailure(OverlayRecoveryTarget.PANEL)
                return
            }
        }
        raiseCursorAboveOverlays()
    }

    private fun raiseCursorAboveOverlays() {
        val cv = cursorView
        val cp = cursorParams
        if (cv != null && cp != null && cv.visibility == View.VISIBLE) {
            layoutBatcher.clearCursorDirty()
            if (cv.isAttachedToWindow) {
                runCatching { wm.removeViewImmediate(cv) }.onFailure { runCatching { wm.removeView(cv) } }
            }
            if (runCatching { wm.addView(cv, cp) }.isFailure) {
                cursorView = null
                cursorParams = null
                windowRecovery.onFailure(OverlayRecoveryTarget.CURSOR)
            } else {
                windowRecovery.onSucceeded(OverlayRecoveryTarget.CURSOR)
            }
        } else if (cv == null && isFullPanelVisible() && shouldShowCursorOverlay(prefs.minimized, isAutoHiddenInLandscape())) {
            windowRecovery.onFailure(OverlayRecoveryTarget.CURSOR)
        }
        touchRingOverlay.markNeedsRaise()
    }

    // ───────────────────────── 触控板手势 ─────────────────────────

    private var padCornerRadius = 0f

    private fun cancelPadTouchState() {
        touchpadGesture.cancelTouchState()
    }

    private fun updatePadNormCoords(localX: Float, localY: Float, rawX: Float, rawY: Float) {
        val panelX = panelLocationOnScreen[0]
        val panelY = panelLocationOnScreen[1]
        if (padControlRect.w > 0 && padControlRect.h > 0) {
            resolvePadNormalizedCoordsInto(
                padNormOut,
                rawX, rawY,
                panelX, panelY,
                padControlRect.x, padControlRect.y, padControlRect.w, padControlRect.h,
            )
        } else {
            val pad = padArea
            val w = pad?.width?.toFloat()?.coerceAtLeast(1f) ?: 1f
            val h = pad?.height?.toFloat()?.coerceAtLeast(1f) ?: 1f
            padNormOut[0] = ((localX - w / 2f) / (w / 2f)).coerceIn(-1f, 1f)
            padNormOut[1] = ((localY - h / 2f) / (h / 2f)).coerceIn(-1f, 1f)
        }
    }

    private fun handlePadTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (landscapeAutoHidden || gestureDispatch.isPassThroughActive) return
                panelDragDeform.cancelPanelGlide(persistPosition = true)
                refreshPanelScreenLocation()
                val pad = padArea
                val p = panel
                val panelAtRestScale = p != null && abs(p.scaleX - 1f) < 0.01f && abs(p.scaleY - 1f) < 0.01f
                val localX: Float
                val localY: Float
                val padW: Float
                val padH: Float
                if (padControlRect.w > 0 && padControlRect.h > 0 && panelAtRestScale) {
                    // 使用未形变底座坐标判定边缘死区，免疫上一笔松手 200ms 回弹动画期间的局部坐标偏移
                    localX = e.rawX - (panelLocationOnScreen[0] + padControlRect.x)
                    localY = e.rawY - (panelLocationOnScreen[1] + padControlRect.y)
                    padW = padControlRect.w.toFloat()
                    padH = padControlRect.h.toFloat()
                } else {
                    localX = e.x
                    localY = e.y
                    padW = pad?.width?.toFloat() ?: 0f
                    padH = pad?.height?.toFloat() ?: 0f
                }
                touchpadGesture.onTouchDown(
                    pointerId = e.getPointerId(0),
                    rawX = eventRawX(e, 0),
                    rawY = eventRawY(e, 0),
                    localX = localX,
                    localY = localY,
                    padW = padW,
                    padH = padH,
                    hasPad = pad != null,
                    eventTimeNs = motionEventTimeNs(e),
                )
            }

            MotionEvent.ACTION_MOVE -> {
                val activeId = touchpadGesture.activePointerId
                if (activeId == TouchpadGestureEngine.INVALID_POINTER_ID) return
                val ptrIdx = e.findPointerIndex(activeId)
                if (ptrIdx < 0) return
                touchpadGesture.onTouchMove(
                    pointerId = activeId,
                    rawX = eventRawX(e, ptrIdx),
                    rawY = eventRawY(e, ptrIdx),
                    localX = e.getX(ptrIdx),
                    localY = e.getY(ptrIdx),
                    eventTimeNs = motionEventTimeNs(e),
                )
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val actionIndex = e.actionIndex
                touchpadGesture.onPointerUp(
                    pointerId = e.getPointerId(actionIndex),
                    eventTimeNs = motionEventTimeNs(e),
                )
            }

            MotionEvent.ACTION_UP -> {
                touchpadGesture.onTouchUp(motionEventTimeNs(e))
            }

            MotionEvent.ACTION_CANCEL -> {
                touchpadGesture.onTouchCancel()
            }
        }
    }

    private fun refreshPanelScreenLocation() {
        val p = panel
        val lp = panelParams
        if (p != null && p.isAttachedToWindow) {
            p.getLocationOnScreen(panelLocationOnScreen)
        } else {
            panelLocationOnScreen[0] = lp?.x ?: 0
            panelLocationOnScreen[1] = lp?.y ?: 0
        }
    }

    private fun tapOrDouble() {
        // The first tap has already been dispatched on release. Dispatching two
        // more gestures for the second release would turn a double tap into
        // three taps.
        gestureDispatch.tapAt(cursorX, cursorY)
        haptic()
    }

    private fun keepPanelInBounds() {
        val lp = panelParams ?: return
        val panelW = panel?.width?.takeIf { it > 0 } ?: lp.width
        val panelH = panel?.height?.takeIf { it > 0 } ?: lp.height
        val position = clampPanelPosition(
            lp.x,
            lp.y,
            panelW,
            panelH,
            screenW,
            screenH,
        )
        if (position.x == lp.x && position.y == lp.y) return
        lp.x = position.x
        lp.y = position.y
        prefs.setPadPosition(isLandscape(), position.x, position.y, screenW, screenH, panelW, panelH)
        panel?.let { pView ->
            if (updatePanelWindowLayoutOrRecover(pView, lp) == WindowFlushOutcome.RETRY) {
                layoutBatcher.markPanelDirty()
                scheduleLayoutFlush()
            }
        }
        flushPanelTouchableRegionNow(force = true)
    }

    // ───────────────────────── 手势注入宿主回调 ─────────────────────────

    private fun isUserTouchingOverlay(): Boolean =
        touchpadGesture.isFingerDown ||
            actionButtonDownCount > 0 ||
            floatingBall.isTouchDown ||
            panelDragDeform.isMovingPanel ||
            panelDragDeform.isResizingPanel

    private fun handleEnterPassThrough() {
        // 切入穿透态瞬间主动取消当前活跃的按钮/触控板/悬浮球长按计时，防止被穿透吞掉抬手事件后延迟误弹 ActionPicker 或误触发长按
        activeButtonCancelCallback?.invoke()
        touchpadGesture.onPassThroughEntered()
        floatingBall.onEnterPassThrough()
        if (!radialMenu.isPassThroughActive) {
            radialMenu.dismiss(immediate = true)
        }
    }

    // ───────────────────────── 点击反馈 ─────────────────────────

    private fun resolveTouchRingColor(): Int {
        val dark = isDarkTheme()
        val raw = prefs.touchRingColor
        val dynAccent = if (raw == COLOR_DYNAMIC) resolveDynamicAccentColor(this, dark) else 0
        return resolveTouchRingColor(
            customColor = raw,
            isDark = dark,
            fallbackAccent = getAccentColor(dark),
            dynamicAccent = dynAccent,
        )
    }

    /** 拖拽进行中，面板上的「拖拽锁定」按钮高亮为强调色，提示拖拽已激活、再按一次结束。 */
    private fun refreshDragButtons(
        precomputedPalette: TouchpadPalette? = null,
        precomputedDark: Boolean? = null,
    ) {
        if (actionViews.isEmpty()) return
        val buttons = currentPageButtons()
        var hasDragButton = false
        for (index in actionViews.indices) {
            val slot = actionSlots.getOrNull(index) ?: continue
            if (buttons.getOrNull(slot) == PadAction.DRAG_LOCK) {
                hasDragButton = true
                break
            }
        }
        if (!hasDragButton) return

        val dark = precomputedDark ?: isDarkTheme()
        val p = precomputedPalette ?: palette(dark)
        val accent = getAccentColor(dark)
        val accentText = resolveOnAccentColor(accent)
        val (_, accentSoftStrong) = resolveUiAccentSoftColors(accent, dark)
        val strokePx = dp(1).toFloat()
        val opacity = prefs.opacityPercent
        val density = resources.displayMetrics.density

        actionViews.forEachIndexed { index, view ->
            val slot = actionSlots.getOrNull(index) ?: return@forEachIndexed
            if (buttons.getOrNull(slot) != PadAction.DRAG_LOCK) return@forEachIndexed
            val iv = view as? ImageView ?: return@forEachIndexed
            if (gestureDispatch.dragging) {
                iv.setColorFilter(accentText)
                applyButtonBackground(iv, accent, accentSoftStrong, p.ripple, dark, accent, strokePx, opacity, density, iv.width, iv.height)
            } else {
                iv.setColorFilter(p.buttonText)
                applyButtonBackground(iv, p.buttonBg, p.buttonStroke, p.ripple, dark, p.buttonTint, strokePx, opacity, density, iv.width, iv.height)
            }
        }
    }

    // ───────────────────────── 动作派发 ─────────────────────────

    fun performAction(action: PadAction, withHaptic: Boolean = true) =
        actionDispatcher.performAction(action, withHaptic = withHaptic)

    private fun syncTorchCallbackSubscription() {
        val active = !cleanedUp && this::prefs.isInitialized
        val activeTouchpadButtons = if (active) prefs.buttonPages().flatten() else emptyList()
        torchController.syncSubscription(
            active = active,
            screenOff = powerThermal.isScreenOff,
            radialQuickToolsOpen = radialMenu.isQuickToolsOpen,
            activeTouchpadButtons = activeTouchpadButtons,
            hotPrefs = hotPrefs,
        )
    }

    private fun toggleFlashlight() {
        torchController.toggle { syncTorchCallbackSubscription() }
    }

    // ───────────────────────── 悬浮球环形菜单视觉协同 ─────────────────────────

    /** 实时原地更新已展开环形快捷工具栏的颜色、不透明度与阴影（零闪烁、不重建窗口）。 */
    fun updateRadialMenuAppearance() {
        radialMenu.updateAppearance()
    }

    private fun isImeVisible(): Boolean = runCatching {
        val list = windows ?: return false
        val minImeHeight = dp(48)
        var visible = false
        for (i in 0 until list.size) {
            val w = list[i]
            if (!visible && w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                w.getBoundsInScreen(imeBoundsRect)
                if (isEffectiveImeBounds(
                        imeBoundsRect.left,
                        imeBoundsRect.top,
                        imeBoundsRect.right,
                        imeBoundsRect.bottom,
                        minImeHeight,
                    )
                ) {
                    visible = true
                }
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                runCatching { w.recycle() }
            }
        }
        visible
    }.getOrDefault(false)

    // ───────────────────────── 小工具 ─────────────────────────

    private fun updateCursor(immediate: Boolean = false) {
        val p = cursorParams ?: return
        val sizePx = p.width.toFloat()
        val ox = cursorViewOriginCoord(cursorX, sizePx)
        val oy = cursorViewOriginCoord(cursorY, sizePx)
        if (!immediate && p.x == ox && p.y == oy) return
        p.x = ox
        p.y = oy
        if (immediate) {
            layoutBatcher.clearCursorDirty()
            layoutBatcher.clearTouchableRegionDirty()
            cursorView?.let { v ->
                if (!updateCursorWindowLayoutOrRecover(v, p)) {
                    layoutBatcher.markCursorDirty()
                    scheduleLayoutFlush()
                }
            }
            flushPanelTouchableRegionNow(force = true)
        } else {
            layoutBatcher.markCursorDirty()
            layoutBatcher.markTouchableRegionDirty()
            scheduleLayoutFlush()
        }
    }

    private fun performHapticConstant(constant: Int, view: View? = null) {
        if (!hotPrefs.haptics) return
        runCatching {
            (view ?: floatingBall.ballView ?: padArea ?: panel)?.performHapticFeedback(
                constant,
                @Suppress("DEPRECATION")
                android.view.HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING,
            )
        }
    }

    private fun haptic(view: View? = null) {
        performHapticConstant(android.view.HapticFeedbackConstants.VIRTUAL_KEY, view)
    }

    private fun hapticEdgeTick(view: View? = null) {
        performHapticConstant(android.view.HapticFeedbackConstants.CLOCK_TICK, view ?: padArea ?: panel)
    }

    private fun hapticLatch(view: View? = null) {
        val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.view.HapticFeedbackConstants.CONFIRM
        } else {
            android.view.HapticFeedbackConstants.LONG_PRESS
        }
        performHapticConstant(constant, view)
    }

    private fun hapticRelease(view: View? = null) {
        val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.view.HapticFeedbackConstants.GESTURE_END
        } else {
            android.view.HapticFeedbackConstants.KEYBOARD_TAP
        }
        performHapticConstant(constant, view)
    }

    private fun hapticReject() {
        if (!hotPrefs.haptics) return
        val nowMs = SystemClock.uptimeMillis()
        if (lastRejectHapticMs >= 0L && nowMs - lastRejectHapticMs < 180L) return
        lastRejectHapticMs = nowMs
        val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.view.HapticFeedbackConstants.REJECT
        } else {
            android.view.HapticFeedbackConstants.KEYBOARD_TAP
        }
        performHapticConstant(constant)
    }

    private fun toast(msg: String) {
        runCatching { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    /** 供设置界面查询：无障碍服务当前是否由系统连接着。 */
    fun isConnected(): Boolean = instance != null

    /** 打开系统无障碍设置页（给 MainActivity 用）。 */
    fun openAccessibilitySettingsFromService() {
        runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}
