package io.github.opentouchpad

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyEvent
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
import io.github.opentouchpad.service.BallHintPillController
import io.github.opentouchpad.service.BallHintPillHost
import io.github.opentouchpad.service.FloatingBallController
import io.github.opentouchpad.service.FloatingBallHost
import io.github.opentouchpad.service.GestureDispatchController
import io.github.opentouchpad.service.GestureDispatchHost
import io.github.opentouchpad.service.HotPrefsCache
import io.github.opentouchpad.service.OverlayLayoutBatcher
import io.github.opentouchpad.service.PanelTransitionController
import io.github.opentouchpad.service.PanelTransitionHost
import io.github.opentouchpad.service.shouldAnimatePanelEntrance
import io.github.opentouchpad.service.PinholeRegionController
import io.github.opentouchpad.service.PowerThermalController
import io.github.opentouchpad.service.RadialMenuController
import io.github.opentouchpad.service.RadialMenuHost
import io.github.opentouchpad.service.RadialMenuKind
import io.github.opentouchpad.service.RotationGuardController
import io.github.opentouchpad.service.RotationGuardHost
import io.github.opentouchpad.service.TorchStateController
import io.github.opentouchpad.service.TouchRingOverlayController
import io.github.opentouchpad.service.TouchpadBgMemoryController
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
        /** 面板位置锁定态下拒绝拖动时的提示最小间隔，避免连续触摸刷屏 Toast。 */
        private const val POSITION_LOCKED_TOAST_INTERVAL_MS = 2000L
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
        onPointerAccelDisabled = { pointerBallistics.reset() },
        onEdgeHapticsDisabled = { edgeHapticTracker.reset() },
        onPressFeedbackChanged = { enabled -> (cursorView as? CursorArrowView)?.dynamicsEnabled = enabled },
        onBallGestureHintDisabled = { ballHintPill.hide(animated = false) },
        onPadDragLockPrefsChanged = {
            if (this::prefs.isInitialized && gestureDispatch.dragging) {
                if (!canFinishDragLock(prefs.buttonPages(), hotPrefs.padDragLockGestureEnabled)) {
                    gestureDispatch.cancelDrag()
                } else if (!padFingerDown) {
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
        handler = main,
        dpToPx = { dp(it) },
        canReleaseNow = { !isFullPanelVisible() && !panelTransition.hasRunningOutgoing },
        onClearViewBitmap = { (padArea as? TouchpadSurfaceView)?.customBackgroundBitmap = null },
        onUpsample = { maybeUpsampleTouchpadBg() },
    )

    private val layoutBatcher: OverlayLayoutBatcher = OverlayLayoutBatcher(
        onFlushCursor = {
            val p = cursorParams
            val v = cursorView
            if (p != null && v != null) {
                runCatching { wm.updateViewLayout(v, p) }
            }
        },
        onFlushRing = { touchRingOverlay.flushLayoutUpdate() },
        onFlushPanel = {
            val p = panelParams
            val v = panel
            if (p != null && v != null) {
                runCatching { wm.updateViewLayout(v, p) }
                true
            } else {
                false
            }
        },
        onFlushHintPill = { ballHintPill.flushLayoutUpdate() },
        onFlushBallHubPull = { tx, ty -> floatingBall.applyHubPull(tx, ty) },
        shouldFlushTouchableRegion = { hasPendingRegion, panelMovedOrResized ->
            (hasPendingRegion || (panelMovedOrResized && isFullPanelVisible())) &&
                !movingPanel && !panelGlideActive
        },
        onFlushTouchableRegion = { panelMovedOrResized ->
            flushPanelTouchableRegionNow(force = panelMovedOrResized)
        },
    )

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
        isEnabled = { hotPrefs.touchRingEnabled },
        isBusy = { customSwipeArmed || gestureDispatch.dragging },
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
                if (releasedForcedLandscape) {
                    if (shouldDeferRebuildNow()) {
                        pendingBoundsRebuild = true
                    } else {
                        buildPanel()
                    }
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

            override fun getBallX(land: Boolean): Int = prefs.getBallX(land)
            override fun getBallY(land: Boolean): Int = prefs.getBallY(land)
            override fun setBallPos(land: Boolean, x: Int, y: Int) = prefs.setBallPosition(land, x, y)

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
                stopPanelDeformation(resetVisuals = true)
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
                dismissActiveDialog()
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

    private val prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!this::prefs.isInitialized) return@OnSharedPreferenceChangeListener
        hotPrefs.refreshForKey(prefs, key)
        if (key == null ||
            key == "dynamicColor" ||
            key == "uiAccentColor" ||
            key == "themeMode"
        ) {
            invalidateCachedServiceTheme()
        }
        if (key == null ||
            key == "minimizeOnKeyboard" ||
            key == "minimizedByKeyboard" ||
            key == "minimized" ||
            key == "autoHideLandscape"
        ) {
            syncAccessibilityEventSubscription()
        }
        if (key == null ||
            key == "buttonCount" ||
            key.startsWith("customLayout") ||
            key == "buttonPageCount" ||
            key == "panelPositionLocked" ||
            key.startsWith("buttons") ||
            key == "ballGesturesEnabled" ||
            key == "ballDiagonalSwipesEnabled" ||
            key.startsWith("ballAction") ||
            key == "ballRadialSlotCount" ||
            key.startsWith("ballRadialSlot")
        ) {
            syncTorchCallbackSubscription()
        }
    }

    private val debouncedKeyboardMinimizeRunnable = Runnable {
        syncKeyboardMinimize()
    }

    private var lastPanelScreenW = 0
    private var lastPanelScreenH = 0
    private var lastPanelLandscape = false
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
        padFingerDown = padFingerDown,
        movingPanel = movingPanel || panelGlideActive,
        resizingPanel = resizingPanel,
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
            edgeHapticTracker.syncInitialPosition(
                cursorX,
                cursorY,
                (screenW - 1).coerceAtLeast(0).toFloat(),
                (screenH - 1).coerceAtLeast(0).toFloat(),
            )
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
        if ((!pendingBoundsRebuild && !pendingKeyboardMinimizeSync) || shouldDeferRebuildNow()) return
        main.removeCallbacks(flushBoundsRebuildRunnable)
        // 异步投递至下一轮消息循环：确保当前 ACTION_UP 完成 finishInputEvent 且已入队的穿透手势先完成，不中途毁窗
        main.post(flushBoundsRebuildRunnable)
    }

    private var activeDialog: AlertDialog? = null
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
    private var lastPositionLockedToastMs = 0L
    private val pageReturnRunnable: Runnable = Runnable { returnToFirstButtonPage(deferIfTouching = true) }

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
        if (customSwipeArmed) {
            count = pinholeRegion.appendPoint(count, customSwipeStartX, customSwipeStartY)
        }
        return gestureDispatch.collectPinholePointsInto(pinholeRegion, count)
    }

    private fun flushPanelTouchableRegionNow(force: Boolean = false) {
        pinholeRegion.flushNow(
            force = force,
            isFullPanelVisible = isFullPanelVisible(),
            panel = panel,
            panelParams = panelParams,
            padFingerDown = padFingerDown,
            panelLocationOnScreen = panelLocationOnScreen,
        )
    }

    private fun isFullPanelVisible(): Boolean = panel != null && panel !== floatingBall.ballView

    private fun maybeUpsampleTouchpadBg() {
        touchpadBg.maybeUpsample(
            isFullPanelVisible = isFullPanelVisible(),
            padW = padControlRect.w,
            padH = padControlRect.h,
            padView = padArea as? TouchpadSurfaceView,
        )
    }

    fun reloadTouchpadBackground() {
        touchpadBg.reload(
            isFullPanelVisible = isFullPanelVisible(),
            hasRunningOutgoing = panelTransition.hasRunningOutgoing,
            padW = padControlRect.w,
            padH = padControlRect.h,
            padView = padArea as? TouchpadSurfaceView,
            focusXPercent = prefs.touchpadBgFocusXPercent,
            focusYPercent = prefs.touchpadBgFocusYPercent,
        )
    }

    private var cursorView: View? = null
    private var cursorParams: WindowManager.LayoutParams? = null

    private var screenW = 0
    private var screenH = 0
    private var cursorX = 0f
    private var cursorY = 0f

    // 热路径复用的基本类型临时缓冲，消除 120–360Hz ACTION_MOVE / Choreographer 短命堆分配
    private val padNormOut = FloatArray(2)
    private val panelDragTargetOut = FloatArray(2)

    // 按钮水波纹 ColorStateList 缓存：18 键共享同一实例
    private var cachedRippleColor = 0
    private var cachedRippleCsl: ColorStateList? = null

    // 手指状态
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
    private var lastRejectHapticMs = -1000L

    // 面板拖动 / 缩放
    private var movingPanel = false
    private var moveActivePointerId = INVALID_POINTER_ID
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
    private val panelVelOut = FloatArray(2)
    private val panelGlideState = FloatArray(4)
    private var panelGlideActive = false
    private val panelSpringState = MutablePanelSpringState()
    private var panelDeformRunning = false
    private var panelDeformLastFrameNs = 0L
    private val panelDeformMatrixValues = FloatArray(9)
    private var lastMoveHandleTiltMs = -1000L
    private var padFingerDown = false
    private var padActivePointerId = INVALID_POINTER_ID
    private var resizingPanel = false
    private var resizeActivePointerId = INVALID_POINTER_ID
    private var resizingFromX = 0f
    private var resizingFromY = 0f
    private var resizingPanelWidth = 0
    private var resizingPanelHeight = 0
    private var resizingCurrentWidthDp = 0
    private var resizingCurrentWidthPercent = 0
    private var resizingCurrentExtraHeightDp = 0
    private var resizingLastAppliedWidth = -1
    private var resizingLastAppliedHeight = -1

    private val lastAppSecondRecentsRunnable: Runnable = Runnable {
        global(AccessibilityService.GLOBAL_ACTION_RECENTS)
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
            e.getX(pointerIndex) + (e.rawX - e.x)
        }

    private fun eventRawY(e: MotionEvent, pointerIndex: Int): Float =
        if (pointerIndex <= 0) {
            e.rawY
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            e.getRawY(pointerIndex)
        } else {
            e.getY(pointerIndex) + (e.rawY - e.y)
        }

    // 键盘弹出时自动最小化的标记存在 Prefs.minimizedByKeyboard（服务重启后也能自动还原）

    private val dragLockStage2Runnable = Runnable {
        if (!moved && padFingerDown && longPressFired && customSwipeArmed &&
            !gestureDispatch.isPassThroughActive && !gestureDispatch.dragging &&
            hotPrefs.padDragLockGestureEnabled
        ) {
            customSwipeArmed = false
            dragLockTriggeredByPadHold = true
            touchRingOverlay.release()
            gestureDispatch.startDrag(armTimeout = false)
        }
    }

    private val longPressRunnable = Runnable {
        if (!moved && padFingerDown && !gestureDispatch.isPassThroughActive) {
            longPressFired = true
            customSwipeArmed = true
            customSwipeStartX = cursorX
            customSwipeStartY = cursorY
            customSwipeEndX = cursorX
            customSwipeEndY = cursorY
            flushPanelTouchableRegionNow(force = true)
            swipeVelocityTracker.reset()
            swipeVelocityTracker.addMovement(SystemClock.uptimeMillis(), cursorX, cursorY)
            if (hotPrefs.touchRingEnabled) {
                touchRingOverlay.move(cursorX, cursorY, immediate = true)
                touchRingOverlay.pressUntilRelease()
            }
            (cursorView as? CursorArrowView)?.onLongPressLatched()
            hapticLatch()
            if (shouldSchedulePadDragLockStage2(hotPrefs.padDragLockGestureEnabled, gestureDispatch.dragging)) {
                main.removeCallbacks(dragLockStage2Runnable)
                main.postDelayed(dragLockStage2Runnable, hotPrefs.padDragLockExtraHoldMs.toLong())
            }
        }
    }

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
        buildCursor()
        updateCursor(immediate = true)
        buildPanel()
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
        powerThermal.destroy()
        torchController.destroy()
        if (this::prefs.isInitialized) {
            runCatching { prefs.unregisterChangeListener(prefChangeListener) }
        }
        dismissActiveDialog()
        radialMenu.destroy()
        rotationGuard.destroy()
        cancelPendingLayouts()
        main.removeCallbacks(deferredBoundsCheckRunnable)
        main.removeCallbacks(flushBoundsRebuildRunnable)
        main.removeCallbacks(debouncedKeyboardMinimizeRunnable)
        main.removeCallbacks(lastAppSecondRecentsRunnable)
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
        floatingBall.destroy()
        padActivePointerId = INVALID_POINTER_ID
        moveActivePointerId = INVALID_POINTER_ID
        resizeActivePointerId = INVALID_POINTER_ID
        resetPointerTouchTrackers()
        edgeHapticTracker.reset()
        (cursorView as? CursorArrowView)?.resetDynamics()
        cursorView?.let { v ->
            runCatching { wm.removeViewImmediate(v) }.onFailure { runCatching { wm.removeView(v) } }
        }
        cursorView = null
        cursorParams = null
        touchpadBg.destroy()
        cachedRippleCsl = null
        invalidateCachedServiceTheme()
    }

    private fun onScreenTurnedOn() {
        syncAccessibilityEventSubscription()
        syncTorchCallbackSubscription()
        syncScreenBoundsIfChanged(rebuildNow = true)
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
        main.removeCallbacks(debouncedKeyboardMinimizeRunnable)
        syncAccessibilityEventSubscription()
        syncTorchCallbackSubscription()
        main.removeCallbacks(longPressRunnable)
        main.removeCallbacks(dragLockStage2Runnable)
        main.removeCallbacks(lastAppSecondRecentsRunnable)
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
        pendingBoundsRebuild = false
        pendingKeyboardMinimizeSync = false
        awaitImeBaselineOnNextSync = false
        cancelPendingLayouts()
        activeButtonCancelCallback?.invoke()
        activeButtonCancelCallback = null
        actionButtonDownCount = 0
        val wasPadFingerDown = padFingerDown
        padFingerDown = false
        padActivePointerId = INVALID_POINTER_ID
        padTouchIgnored = false
        dragLockTriggeredByPadHold = false
        movingPanel = false
        moveActivePointerId = INVALID_POINTER_ID
        resizingPanel = false
        resizeActivePointerId = INVALID_POINTER_ID
        stopPanelDeformation(resetVisuals = true)
        padArea?.let { PressFeedback.cancel(it) }
        actionViews.forEach { PressFeedback.cancel(it) }
        floatingBall.onScreenOff()
        resetPointerTouchTrackers()
        edgeHapticTracker.reset()
        (cursorView as? CursorArrowView)?.resetDynamics()
        customSwipeArmed = false
        // 息屏时清空挂起/未完结的手势派发，防止系统息屏吞掉 GestureResultCallback 导致亮屏后永久死锁或卡在不可触摸态
        gestureDispatch.resetState(clearQueue = true)
        if (wasPadFingerDown && gestureDispatch.dragging) {
            gestureDispatch.refreshDragTimeout()
        }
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
        dismissActiveDialog()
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
            isBusy = customSwipeArmed || gestureDispatch.dragging,
        )
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    private fun dismissActiveDialog() {
        activeDialog?.let { runCatching { if (it.isShowing) it.dismiss() } }
        activeDialog = null
    }

    private fun isAutoHiddenInLandscape(): Boolean =
        this::prefs.isInitialized && shouldAutoHideInLandscape(
            isLandscape(),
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
        cancelPendingLayouts()
        main.removeCallbacks(deferredBoundsCheckRunnable)
        main.removeCallbacks(flushBoundsRebuildRunnable)
        main.removeCallbacks(debouncedKeyboardMinimizeRunnable)
        main.removeCallbacks(lastAppSecondRecentsRunnable)
        touchRingOverlay.cancelIdleRemoval()
        pinholeRegion.cancelTrailingCommit()
        pendingBoundsRebuild = false
        pendingKeyboardMinimizeSync = false
        lastObservedImeVisible = false
        awaitImeBaselineOnNextSync = false
        activeButtonCancelCallback?.invoke()
        activeButtonCancelCallback = null
        actionButtonDownCount = 0
        padFingerDown = false
        padActivePointerId = INVALID_POINTER_ID
        padTouchIgnored = false
        movingPanel = false
        moveActivePointerId = INVALID_POINTER_ID
        resizingPanel = false
        resizeActivePointerId = INVALID_POINTER_ID
        floatingBall.onInterrupt()
        stopPanelDeformation(resetVisuals = true)
        resetPointerTouchTrackers()
        gestureDispatch.resetState(clearQueue = true)
        radialMenu.destroy()
        ballHintPill.remove(immediate = false)
        main.removeCallbacksAndMessages(null)
        gestureDispatch.cancelDrag()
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
            newDark != lastPanelDark ||
            abs(newDensity - lastPanelDensity) > 0.01f
        if (visualChanged) {
            if (shouldDeferRebuildNow()) {
                pendingBoundsRebuild = true
            } else {
                pendingBoundsRebuild = false
                main.removeCallbacks(flushBoundsRebuildRunnable)
                buildPanel()
            }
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
        invalidateCachedServiceTheme()
        refreshHotPrefs()
        syncAccessibilityEventSubscription()
        syncTorchCallbackSubscription()
        touchRingOverlay.remove()
        gestureDispatch.resetState(clearQueue = true)
        buildCursor()
        buildPanel()
        updateCursor(immediate = true)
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
        if (!movingPanel) stopPanelDeformation(resetVisuals = true)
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

    private fun buildCursor() {
        cursorView?.let { runCatching { wm.removeView(it) } }
        layoutBatcher.clearCursorDirty()
        val size = dp(prefs.cursorSizeDp.coerceIn(CURSOR_MIN_DP, CURSOR_MAX_DP))
        val v = CursorArrowView(this).apply {
            pointerColor = prefs.cursorColor
            alpha = prefs.cursorOpacityPercent.coerceIn(10, 100) / 100f
            dynamicsEnabled = hotPrefs.pressFeedback
            conservePower = powerThermal.isConservePower
            setDragArmed(gestureDispatch.dragging, triggerPop = false)
            visibility = if (shouldShowCursorOverlay(prefs.minimized, isAutoHiddenInLandscape())) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }
        cursorParams = WindowManager.LayoutParams(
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
            windowAnimations = 0
            applyCutoutMode(this)
        }
        runCatching { wm.addView(v, cursorParams) }
        cursorView = v
    }

    private fun buildPanel(animate: Boolean = false, dismissDialog: Boolean = true) {
        pendingBoundsRebuild = false
        main.removeCallbacks(flushBoundsRebuildRunnable)
        lastPanelScreenW = screenW
        lastPanelScreenH = screenH
        lastPanelLandscape = isLandscape()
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
        if (isAutoHiddenInLandscape()) {
            resetPointerTouchTrackers()
            (cursorView as? CursorArrowView)?.resetDynamics()
            cursorView?.visibility = View.GONE
            (cursorView as? CursorArrowView)?.releaseCachedBitmap()
            outgoing?.let { panelTransition.finishOutgoing(it) }
            panelTransition.enteringWithTransition = false
            touchpadBg.scheduleRelease()
            touchRingOverlay.removeIfIdle()
            syncAccessibilityEventSubscription()
            return
        }
        if (prefs.minimized) {
            // 最小化悬浮球态不需要光标：切为 GONE 释放窗口 Surface 并安全丢弃预渲染位图引用
            resetPointerTouchTrackers()
            (cursorView as? CursorArrowView)?.resetDynamics()
            cursorView?.visibility = View.GONE
            (cursorView as? CursorArrowView)?.releaseCachedBitmap()
            floatingBall.attachMiniDot(enteringWithTransition = panelTransition.enteringWithTransition)
            touchpadBg.scheduleRelease()
            touchRingOverlay.removeIfIdle()
        } else {
            touchpadBg.cancelPendingRelease()
            cursorView?.visibility = View.VISIBLE
            addFullPanel()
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
    }

    private fun removePanel(immediate: Boolean = false, dismissDialog: Boolean = true) {
        // 面板收起 / 重建 / 配置变更：键位页回到第 1 页并清理延迟回首页回调
        resetButtonPageState()
        stopPanelDeformation(resetVisuals = false)
        ballHintPill.remove(immediate = immediate)
        if (dismissDialog) {
            dismissActiveDialog()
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
        actionViews.forEach { PressFeedback.cancel(it) }
        val wasPadFingerDown = padFingerDown
        padFingerDown = false
        padActivePointerId = INVALID_POINTER_ID
        resetPointerTouchTrackers()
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
        movingPanel = false
        moveActivePointerId = INVALID_POINTER_ID
        resizingPanel = false
        resizeActivePointerId = INVALID_POINTER_ID
        // 手指还按在旧触控板上时面板被重建（转屏 / 键盘弹出 / 改设置），旧窗口收不到 UP：
        // 这里把长按计时取消，已经展开的长按圆环收起，避免之后在新面板上误触发、圆环卡住。
        main.removeCallbacks(longPressRunnable)
        main.removeCallbacks(dragLockStage2Runnable)
        dragLockTriggeredByPadHold = false
        if (wasPadFingerDown && gestureDispatch.dragging) {
            gestureDispatch.refreshDragTimeout()
        }
        if (customSwipeArmed) touchRingOverlay.release()
        customSwipeArmed = false
        padTouchIgnored = false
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
        val storedX = prefs.getPadX(land)
        val storedY = prefs.getPadY(land)
        if (storedX >= 0 && storedY >= 0) {
            val position = clampPanelPosition(storedX, storedY, w, h, screenW, screenH)
            lp.x = position.x
            lp.y = position.y
        } else {
            lp.x = (screenW - w) / 2
            lp.y = screenH - h - dp(12)
        }
        return lp
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addFullPanel() {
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
            padArea = null
            actionViews.clear()
            actionSlots.clear()
            return
        }
        panel = root
        panelParams = lp
        root.post {
            if (panel === root) {
                val land = isLandscape()
                if (prefs.getPadX(land) < 0 || prefs.getPadY(land) < 0) {
                    val position = clampPanelPosition((screenW - root.width) / 2, screenH - root.height - dp(12), root.width, root.height, screenW, screenH)
                    lp.x = position.x
                    lp.y = position.y
                    runCatching { wm.updateViewLayout(root, lp) }
                } else {
                    keepPanelInBounds()
                }
                flushPanelTouchableRegionNow(force = true)
            }
        }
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
        return (grid + dp(extraDp.coerceIn(0, CONTROL_EXTRA_HEIGHT_MAX_DP))).coerceAtMost(maxOf(grid, screenH))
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
                customBackgroundBitmap = touchpadBg.ensureLoadedForRect(layout.pad.w, layout.pad.h)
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
            PadAction.MOVE_PANEL -> makeHandle(action.iconRes) { v, e -> handleMoveTouch(v, e) }
                .also { it.contentDescription = getString(R.string.act_move_panel) }
            PadAction.RESIZE_PANEL -> makeHandle(action.iconRes) { v, e -> handleResizeTouch(v, e) }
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
                        if (gestureDispatch.isPassThroughActive && !movingPanel && !resizingPanel) return@setOnTouchListener false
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

    @SuppressLint("ClickableViewAccessibility")
    private fun attachActionButtonBehavior(
        button: View,
        slot: Int,
        action: PadAction,
    ) {
        val slop = maxOf(cachedScaledTouchSlopPx, dp(8).toFloat())
        var downRawX = 0f
        var downRawY = 0f
        var btnScreenLeft = 0
        var btnScreenTop = 0
        var btnWidth = 0
        var btnHeight = 0
        var longPressFired = false
        var isDown = false
        var activePointerId = INVALID_POINTER_ID

        var cancelSelf: (() -> Unit)? = null

        val longPressRunnable = Runnable {
            if (!isDown || gestureDispatch.isPassThroughActive || !button.isAttachedToWindow) return@Runnable
            longPressFired = true
            isDown = false
            activePointerId = INVALID_POINTER_ID
            actionButtonDownCount = (actionButtonDownCount - 1).coerceAtLeast(0)
            if (activeButtonCancelCallback === cancelSelf) {
                activeButtonCancelCallback = null
            }
            button.isPressed = false
            if (hotPrefs.pressFeedback) {
                PressFeedback.applyButtonRelease(button)
            }
            haptic(button)
            showActionPicker(slot, action)
        }

        val resetState: (Boolean) -> Unit = { releaseVisual ->
            button.removeCallbacks(longPressRunnable)
            if (isDown) {
                isDown = false
                actionButtonDownCount = (actionButtonDownCount - 1).coerceAtLeast(0)
            }
            activePointerId = INVALID_POINTER_ID
            if (activeButtonCancelCallback === cancelSelf) {
                activeButtonCancelCallback = null
            }
            longPressFired = false
            button.isPressed = false
            if (releaseVisual && hotPrefs.pressFeedback) {
                PressFeedback.applyButtonRelease(button)
            }
        }
        cancelSelf = { resetState(true) }

        fun finishButtonUp(v: View, rawX: Float, rawY: Float) {
            v.removeCallbacks(longPressRunnable)
            val wasDown = isDown
            val wasLongPressed = longPressFired
            if (isDown) {
                isDown = false
                actionButtonDownCount = (actionButtonDownCount - 1).coerceAtLeast(0)
            }
            activePointerId = INVALID_POINTER_ID
            if (activeButtonCancelCallback === cancelSelf) {
                activeButtonCancelCallback = null
            }
            longPressFired = false
            v.isPressed = false
            if (hotPrefs.pressFeedback) {
                PressFeedback.applyButtonRelease(v)
            }
            if (!wasLongPressed && wasDown) {
                // 抬手同样采用未形变屏幕矩形 + 容差（或原地微动 <= slop），杜绝按在按键边缘或展开动画期被误判为出界而无响应
                val inside = isButtonReleaseWithinHitTarget(
                    rawX, rawY,
                    downRawX, downRawY,
                    btnScreenLeft, btnScreenTop, btnWidth, btnHeight,
                    slop,
                )
                if (inside) {
                    v.performClick()
                    performAction(action)
                    onPanelButtonActionPerformed(action)
                }
            }
            gestureDispatch.flushCancelledTapsIfIdle()
            flushPendingBoundsRebuild()
        }

        button.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                resetState(false)
            }
        })

        button.setOnTouchListener { v, event ->
            if (gestureDispatch.isPassThroughActive) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (isDown || v.isPressed) {
                            resetState(true)
                            gestureDispatch.flushCancelledTapsIfIdle()
                            flushPendingBoundsRebuild()
                            return@setOnTouchListener true
                        }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (isDown) return@setOnTouchListener true
                    }
                }
                return@setOnTouchListener false
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelPanelGlide(persistPosition = true)
                    syncScreenBoundsIfChanged(rebuildNow = false)
                    refreshPanelScreenLocation()
                    btnScreenLeft = panelLocationOnScreen[0] + v.left
                    btnScreenTop = panelLocationOnScreen[1] + v.top
                    btnWidth = v.width
                    btnHeight = v.height
                    activePointerId = event.getPointerId(0)
                    downRawX = event.rawX
                    downRawY = event.rawY
                    if (!isDown) {
                        isDown = true
                        actionButtonDownCount++
                    }
                    activeButtonCancelCallback = cancelSelf
                    longPressFired = false
                    v.isPressed = true
                    v.drawableHotspotChanged(event.x, event.y)
                    if (hotPrefs.pressFeedback) {
                        PressFeedback.applyButtonDown(v, event)
                    }
                    if (prefs.longPressButtonToCustomize) {
                        val holdMs = prefs.buttonCustomizeHoldMs.toLong()
                        v.removeCallbacks(longPressRunnable)
                        v.postDelayed(longPressRunnable, holdMs)
                    }
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!isDown || activePointerId == INVALID_POINTER_ID) return@setOnTouchListener true
                    val ptrIdx = event.findPointerIndex(activePointerId)
                    if (ptrIdx < 0) return@setOnTouchListener true
                    val rawX = eventRawX(event, ptrIdx)
                    val rawY = eventRawY(event, ptrIdx)
                    val dx = rawX - downRawX
                    val dy = rawY - downRawY
                    // 使用未形变屏幕矩形 + 容差（或原地微动 <= slop），免疫 PressFeedback 下沉、3D 倾斜及展开缩放动画期间的坐标偏移
                    val inside = isButtonReleaseWithinHitTarget(
                        rawX, rawY,
                        downRawX, downRawY,
                        btnScreenLeft, btnScreenTop, btnWidth, btnHeight,
                        slop,
                    )
                    if (!inside || kotlin.math.hypot(dx, dy) > slop * 2f) {
                        v.removeCallbacks(longPressRunnable)
                        if (!inside) {
                            v.isPressed = false
                        }
                    } else {
                        v.isPressed = true
                        v.drawableHotspotChanged(event.getX(ptrIdx), event.getY(ptrIdx))
                    }
                    if (hotPrefs.pressFeedback) {
                        PressFeedback.applyButtonMove(v, event, pointerIndex = ptrIdx)
                    }
                    true
                }

                MotionEvent.ACTION_POINTER_UP -> {
                    if (!isDown || activePointerId == INVALID_POINTER_ID) return@setOnTouchListener true
                    val actionIndex = event.actionIndex
                    if (event.getPointerId(actionIndex) != activePointerId) return@setOnTouchListener true
                    finishButtonUp(v, eventRawX(event, actionIndex), eventRawY(event, actionIndex))
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!isDown && !longPressFired) {
                        activePointerId = INVALID_POINTER_ID
                        gestureDispatch.flushCancelledTapsIfIdle()
                        flushPendingBoundsRebuild()
                        return@setOnTouchListener true
                    }
                    val ptrIdx = if (activePointerId != INVALID_POINTER_ID) {
                        event.findPointerIndex(activePointerId).coerceAtLeast(0)
                    } else {
                        0
                    }
                    finishButtonUp(v, eventRawX(event, ptrIdx), eventRawY(event, ptrIdx))
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    resetState(true)
                    gestureDispatch.flushCancelledTapsIfIdle()
                    flushPendingBoundsRebuild()
                    true
                }

                else -> isDown
            }
        }
    }

    // ───────────────────────── 多页翻页 ─────────────────────────

    /** 当前页的按键列表（页码越界时钳到有效范围）。 */
    private fun currentPageButtons(): List<PadAction> {
        val pages = prefs.buttonPages()
        return pages[activePage.coerceIn(0, pages.lastIndex)]
    }

    private fun resetButtonPageState() {
        activePage = 0
        main.removeCallbacks(pageReturnRunnable)
    }

    private fun returnToFirstButtonPage(deferIfTouching: Boolean = false) {
        main.removeCallbacks(pageReturnRunnable)
        if (activePage == 0 || !isFullPanelVisible()) {
            activePage = 0
            return
        }
        if (deferIfTouching && (movingPanel || resizingPanel || actionButtonDownCount > 0 || padFingerDown)) {
            main.postDelayed(pageReturnRunnable, PAGE_AUTO_RETURN_DEBOUNCE_MS)
            return
        }
        activePage = 0
        (panel as? FrameLayout)?.let { refreshPageButtons(it, animate = true) }
    }

    private fun switchToNextButtonPage() {
        main.removeCallbacks(pageReturnRunnable)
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
        main.removeCallbacks(pageReturnRunnable)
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
        when (policy) {
            PageReturnPolicy.NONE -> Unit
            PageReturnPolicy.IMMEDIATE -> returnToFirstButtonPage()
            PageReturnPolicy.DEBOUNCED -> {
                main.removeCallbacks(pageReturnRunnable)
                main.postDelayed(pageReturnRunnable, PAGE_AUTO_RETURN_DEBOUNCE_MS)
            }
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
        PressFeedback.cancel(view)
        view.setOnTouchListener(null)
        view.isPressed = false
        view.isClickable = false
        view.isEnabled = false
        view.contentDescription = null
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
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
        dismissActiveDialog()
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
            val pageCount = prefs.buttonPageCount
            val page = activePage.coerceIn(0, pageCount - 1)
            val updated = replacePageSlot(prefs.buttonPages(), page, slot, picked, prefs.panelPositionLocked)
            if (updated == null) {
                toast(getString(if (pageCount > 1) R.string.need_move_key_pages else R.string.need_move_key))
                return@build
            }
            prefs.setButtonPage(page, updated[page])
            // 各页共享同一外框几何：原地刷新当前页按键，不销毁重建面板窗口
            (panel as? FrameLayout)?.takeIf { isFullPanelVisible() }?.let { refreshPageButtons(it, animate = true) }
        }
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        activeDialog = dialog
        val shown = runCatching { dialog.show() }.isSuccess
        if (shown) {
            dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)
            raiseOverlaysAboveDialog()
        } else {
            activeDialog = null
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
            stopPanelDeformation(resetVisuals = true)
            layoutBatcher.clearPanelDirty()
            gestureDispatch.onPanelReattached()
            resetPinholeRegionState()
            if (p.isAttachedToWindow) {
                runCatching { wm.removeViewImmediate(p) }.onFailure { runCatching { wm.removeView(p) } }
            }
            if (runCatching { wm.addView(p, lp) }.isSuccess) {
                p.post {
                    if (panel === p) {
                        flushPanelTouchableRegionNow(force = true)
                    }
                }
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
            runCatching { wm.addView(cv, cp) }
        }
        touchRingOverlay.markNeedsRaise()
    }

    // ───────────────────────── 触控板手势 ─────────────────────────

    private var padCornerRadius = 0f
    /**
     * 这次触摸是从触控板边缘那一圈（含圆角外侧）开始的：整段忽略，防止按旁边按钮时误碰。
     * v0.5.3 及以前，触控板 View 的整个矩形（包括圆角外侧的四个小角）都响应，紧挨着按钮只隔一个按钮间距。
     */
    private var padTouchIgnored = false

    private fun resetPointerTouchTrackers() {
        swipeVelocityTracker.reset()
        pointerBallistics.reset()
    }

    private fun cancelPadTouchState() {
        val wasDown = padFingerDown
        val wasCustomSwipeArmed = customSwipeArmed
        padFingerDown = false
        padActivePointerId = INVALID_POINTER_ID
        padTouchIgnored = false
        dragLockTriggeredByPadHold = false
        main.removeCallbacks(longPressRunnable)
        main.removeCallbacks(dragLockStage2Runnable)
        resetPointerTouchTrackers()
        (cursorView as? CursorArrowView)?.onPadTouchUp()
        if (customSwipeArmed) touchRingOverlay.release()
        customSwipeArmed = false
        if (gestureDispatch.dragging) {
            gestureDispatch.refreshDragTimeout()
        }
        if (wasCustomSwipeArmed || layoutBatcher.hasPendingTouchableRegion() || pinholeRegion.isTrailingCommitScheduled) {
            if (isFullPanelVisible()) {
                flushPanelTouchableRegionNow(force = true)
            } else {
                scheduleTouchableRegionUpdate()
            }
        }
        if (wasDown && hotPrefs.pressFeedback) {
            padArea?.let { pad -> PressFeedback.applyPadRelease(pad) }
        }
    }

    private fun updatePadNormCoords(e: MotionEvent, pointerIndex: Int, rawX: Float, rawY: Float) {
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
            padNormOut[0] = ((e.getX(pointerIndex) - w / 2f) / (w / 2f)).coerceIn(-1f, 1f)
            padNormOut[1] = ((e.getY(pointerIndex) - h / 2f) / (h / 2f)).coerceIn(-1f, 1f)
        }
    }

    private fun finishPadTouchUp(e: MotionEvent) {
        val eventTimeNs = motionEventTimeNs(e)
        val eventTimeMs = eventTimeNs / 1_000_000L
        val wasDown = padFingerDown
        val wasCustomSwipeArmed = customSwipeArmed
        val wasDragLockTriggeredByPadHold = dragLockTriggeredByPadHold
        padFingerDown = false
        padActivePointerId = INVALID_POINTER_ID
        dragLockTriggeredByPadHold = false
        if (hotPrefs.pressFeedback) {
            padArea?.let { pad ->
                PressFeedback.applyPadRelease(pad)
            }
        }
        main.removeCallbacks(longPressRunnable)
        main.removeCallbacks(dragLockStage2Runnable)
        val (vx, vy) = if (customSwipeArmed) {
            swipeVelocityTracker.computeVelocity(eventTimeMs)
        } else {
            0f to 0f
        }
        resetPointerTouchTrackers()
        (cursorView as? CursorArrowView)?.onPadTouchUp()
        if (!wasDown) {
            customSwipeArmed = false
            if (gestureDispatch.dragging) {
                gestureDispatch.refreshDragTimeout()
            }
            if (wasCustomSwipeArmed || layoutBatcher.hasPendingTouchableRegion() || pinholeRegion.isTrailingCommitScheduled) {
                flushPanelTouchableRegionNow(force = true)
            }
            gestureDispatch.flushCancelledTapsIfIdle()
            flushPendingBoundsRebuild()
            return
        }
        val distance = kotlin.math.hypot(customSwipeEndX - customSwipeStartX, customSwipeEndY - customSwipeStartY)
        if (gestureDispatch.dragging) {
            // 拖拽锁定期间：本次若开启触控板手势且原地轻点，直接落位结束；否则保持锁定并刷新无操作超时
            customSwipeArmed = false
            val dragUpOutcome = resolveDragLockPadUpOutcome(
                triggeredByCurrentTouch = wasDragLockTriggeredByPadHold,
                moved = moved,
                padDragLockGestureEnabled = hotPrefs.padDragLockGestureEnabled,
            )
            if (dragUpOutcome == DragLockPadUpOutcome.COMMIT_DROP) {
                gestureDispatch.endDrag()
            } else {
                gestureDispatch.refreshDragTimeout()
            }
            if (wasCustomSwipeArmed || layoutBatcher.hasPendingTouchableRegion() || pinholeRegion.isTrailingCommitScheduled) {
                flushPanelTouchableRegionNow(force = true)
            }
            gestureDispatch.flushCancelledTapsIfIdle()
            flushPendingBoundsRebuild()
            return
        }
        val minSwipeDist = dp(CUSTOM_SWIPE_MIN_DISTANCE_DP).toFloat()
        val outcome = resolvePadTouchOutcome(longPressFired, moved, distance, minSwipeDist)
        // 松手即收缩：触控板长按松手时圆环立即收缩，不再在松手后强行多停留
        if (customSwipeArmed) touchRingOverlay.release()
        when (outcome) {
            PadTouchOutcome.CUSTOM_SWIPE -> gestureDispatch.customSwipeAt(
                customSwipeStartX,
                customSwipeStartY,
                customSwipeEndX,
                customSwipeEndY,
                vx,
                vy,
            )
            PadTouchOutcome.LONG_PRESS -> gestureDispatch.longPressAt(cursorX, cursorY, showFeedbackRing = false)
            PadTouchOutcome.CLICK -> tapOrDouble()
            PadTouchOutcome.MOVE_ONLY -> Unit
        }
        customSwipeArmed = false
        if ((outcome == PadTouchOutcome.MOVE_ONLY || wasCustomSwipeArmed) &&
            outcome != PadTouchOutcome.CUSTOM_SWIPE &&
            (wasCustomSwipeArmed || layoutBatcher.hasPendingTouchableRegion() || pinholeRegion.isTrailingCommitScheduled)
        ) {
            flushPanelTouchableRegionNow(force = true)
        }
        gestureDispatch.flushCancelledTapsIfIdle()
        flushPendingBoundsRebuild()
    }

    private fun handlePadTouch(e: MotionEvent) {
        if (gestureDispatch.isPassThroughActive) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                cancelPadTouchState()
                gestureDispatch.flushCancelledTapsIfIdle()
                flushPendingBoundsRebuild()
            }
            return
        }
        val slop = dp(6).toFloat()
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            cancelPanelGlide(persistPosition = true)
            syncScreenBoundsIfChanged(rebuildNow = false)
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
            padTouchIgnored = pad != null && padW > 0f && padH > 0f && !insideTouchArea(
                localX, localY, padW, padH, padCornerRadius,
                dp(hotPrefs.padEdgeDeadZoneDp).toFloat(),
            )
            padActivePointerId = if (padTouchIgnored) INVALID_POINTER_ID else e.getPointerId(0)
        }
        if (padTouchIgnored) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                padTouchIgnored = false
                padActivePointerId = INVALID_POINTER_ID
                gestureDispatch.flushCancelledTapsIfIdle()
                flushPendingBoundsRebuild()
            }
            return
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val eventTimeNs = motionEventTimeNs(e)
                val rawX = eventRawX(e, 0)
                val rawY = eventRawY(e, 0)
                updatePadNormCoords(e, 0, rawX, rawY)
                padFingerDown = true
                if (hotPrefs.pressFeedback) {
                    padArea?.let { pad ->
                        PressFeedback.applyPadDown(pad, padNormOut[0], padNormOut[1], resources.displayMetrics.density)
                    }
                }
                downRawX = rawX; downRawY = rawY
                lastRawX = rawX; lastRawY = rawY
                downTime = eventTimeNs / 1_000_000L
                moved = false; longPressFired = false
                customSwipeArmed = false
                dragLockTriggeredByPadHold = false
                customSwipeStartX = cursorX
                customSwipeStartY = cursorY
                customSwipeEndX = cursorX
                customSwipeEndY = cursorY
                resetPointerTouchTrackers()
                edgeHapticTracker.syncInitialPosition(
                    cursorX,
                    cursorY,
                    (screenW - 1).coerceAtLeast(0).toFloat(),
                    (screenH - 1).coerceAtLeast(0).toFloat(),
                )
                (cursorView as? CursorArrowView)?.onPadTouchDown(eventTimeNs, hotPrefs.longPressMs.toLong())
                main.removeCallbacks(longPressRunnable)
                main.removeCallbacks(dragLockStage2Runnable)
                // 拖拽锁定期间触控板只移动光标，不点击、不长按，同时暂停无操作超时避免在滑动中途过期
                if (gestureDispatch.dragging) {
                    gestureDispatch.pauseDragTimeout()
                } else {
                    if (shouldScheduleLongPress(dragging = false)) {
                        main.postDelayed(longPressRunnable, hotPrefs.longPressMs.toLong())
                    }
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (!padFingerDown || padActivePointerId == INVALID_POINTER_ID) return
                val ptrIdx = e.findPointerIndex(padActivePointerId)
                if (ptrIdx < 0) return
                val rawX = eventRawX(e, ptrIdx)
                val rawY = eventRawY(e, ptrIdx)
                val eventTimeNs = motionEventTimeNs(e)
                val density = resources.displayMetrics.density
                if (hotPrefs.pressFeedback) {
                    updatePadNormCoords(e, ptrIdx, rawX, rawY)
                    padArea?.let { pad ->
                        PressFeedback.applyPadMove(pad, padNormOut[0], padNormOut[1], density)
                    }
                }
                val dx = rawX - lastRawX
                val dy = rawY - lastRawY
                lastRawX = rawX; lastRawY = rawY
                if (abs(rawX - downRawX) > slop || abs(rawY - downRawY) > slop) {
                    if (!moved) {
                        moved = true
                        main.removeCallbacks(longPressRunnable)
                        main.removeCallbacks(dragLockStage2Runnable)
                        (cursorView as? CursorArrowView)?.onPadMovedPastSlop()
                    }
                }
                val accel = pointerBallistics.onMove(
                    dxPx = dx,
                    dyPx = dy,
                    eventTimeNs = eventTimeNs,
                    density = density,
                    minMultiplier = hotPrefs.pointerAccelMinMul,
                    maxMultiplier = hotPrefs.pointerAccelMaxMul,
                    thresholdDpPerSec = hotPrefs.pointerAccelThresholdDpPerSec,
                )
                val effectiveGain = if (hotPrefs.pointerAccelEnabled) {
                    hotPrefs.sensitivity * accel
                } else {
                    hotPrefs.sensitivity
                }
                val stepX = dx * effectiveGain
                val stepY = dy * effectiveGain
                val rawNextX = cursorX + stepX
                val rawNextY = cursorY + stepY
                cursorX = clampGestureCoord(rawNextX, screenW)
                cursorY = clampGestureCoord(rawNextY, screenH)
                updateCursor()

                val maxCursorX = (screenW - 1).coerceAtLeast(0).toFloat()
                val maxCursorY = (screenH - 1).coerceAtLeast(0).toFloat()
                val eventTimeMs = eventTimeNs / 1_000_000L
                if (hotPrefs.haptics && hotPrefs.edgeHaptics) {
                    if (edgeHapticTracker.onCursorMoved(cursorX, cursorY, maxCursorX, maxCursorY, density, eventTimeMs) != CURSOR_EDGE_NONE) {
                        hapticEdgeTick()
                    }
                }
                val pushX = computeCursorEdgePushAmount(rawNextX, maxCursorX, stepX, density)
                val pushY = computeCursorEdgePushAmount(rawNextY, maxCursorY, stepY, density)
                val cursorVxDpPerSec = pointerBallistics.smoothedVxDpPerSec * effectiveGain
                (cursorView as? CursorArrowView)?.onCursorMotion(
                    vxDpPerSec = cursorVxDpPerSec,
                    edgePushX = pushX,
                    edgePushY = pushY,
                    eventTimeNs = eventTimeNs,
                )

                if (customSwipeArmed) {
                    customSwipeEndX = cursorX
                    customSwipeEndY = cursorY
                    swipeVelocityTracker.addMovement(eventTimeMs, cursorX, cursorY)
                    if (hotPrefs.touchRingEnabled) {
                        touchRingOverlay.move(cursorX, cursorY)
                    }
                }
                gestureDispatch.appendDragTrailPoint(cursorX, cursorY)
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (!padFingerDown || padActivePointerId == INVALID_POINTER_ID) return
                val actionIndex = e.actionIndex
                if (e.getPointerId(actionIndex) != padActivePointerId) return
                // 主指抬起而副指/掌缘仍在屏上：立即按主指完结本次触摸，并忽略残余副指直至全部抬起，防止光标瞬移或误拖
                finishPadTouchUp(e)
                padTouchIgnored = true
                padActivePointerId = INVALID_POINTER_ID
            }

            MotionEvent.ACTION_UP -> {
                finishPadTouchUp(e)
            }

            MotionEvent.ACTION_CANCEL -> {
                motionEventTimeNs(e)
                cancelPadTouchState()
                gestureDispatch.flushCancelledTapsIfIdle()
                flushPendingBoundsRebuild()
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
            val root = panel as? DeformablePanelLayout
            if (root == null || root === floatingBall.ballView) {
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

            val density = resources.displayMetrics.density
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
                val baseTorque = moveAnchorX * targetY - moveAnchorY * targetX
                val whipTorque = moveAnchorX * (targetY - panelSpringState.y) - moveAnchorY * (targetX - panelSpringState.x)
                targetSwing = (baseTorque + 0.28f * whipTorque).coerceIn(-1.35f, 1.35f)
            } else if (panelGlideActive) {
                val lp = panelParams
                val panelW = root.width.takeIf { it > 0 } ?: (lp?.width ?: 0)
                val panelH = root.height.takeIf { it > 0 } ?: (lp?.height ?: 0)
                val maxX = (screenW - panelW.coerceAtLeast(0)).coerceAtLeast(0).toFloat()
                val maxY = (screenH - panelH.coerceAtLeast(0)).coerceAtLeast(0).toFloat()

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
                    val impactSpeed = kotlin.math.hypot(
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
                val nextX = clampCoordToScreen(gx.roundToInt(), panelW, screenW)
                val nextY = clampCoordToScreen(gy.roundToInt(), panelH, screenH)
                if (lp != null && (lp.x != nextX || lp.y != nextY)) {
                    lp.x = nextX
                    lp.y = nextY
                    layoutBatcher.markPanelDirty()
                    scheduleLayoutFlush()
                }

                val gvx = panelGlideState[2]
                val gvy = panelGlideState[3]
                val glideSpeed = kotlin.math.hypot(gvx, gvy)
                val stopSpeed = PANEL_GLIDE_STOP_SPEED_DP_PER_SEC * density.coerceAtLeast(1f)
                if (glideSpeed < stopSpeed) {
                    panelGlideActive = false
                    panelGlideState[2] = 0f
                    panelGlideState[3] = 0f
                    if (lp != null) {
                        prefs.setPadPosition(isLandscape(), lp.x, lp.y)
                    }
                    flushPendingBoundsRebuild()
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

            val w = root.width.toFloat().takeIf { it > 0f } ?: (panelParams?.width?.toFloat() ?: 0f)
            val h = root.height.toFloat().takeIf { it > 0f } ?: (panelParams?.height?.toFloat() ?: 0f)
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
                maxChildLagPx = resolvePanelMaxChildLagPx(density, spacingPx()),
            )

            // 同步更新触控板表面与移动把手的动态流光（移动前缘提亮、尾缘微暗）
            val mag = kotlin.math.hypot(panelSpringState.x, panelSpringState.y)
            val tiltX = (-panelSpringState.x).coerceIn(-1f, 1f)
            val tiltY = (-panelSpringState.y).coerceIn(-1f, 1f)
            if (!padFingerDown) {
                (padArea as? TouchpadSurfaceView)?.setTilt(tiltX, tiltY, (mag * 0.65f).coerceIn(0f, 0.8f))
            }
            val shouldPause = movingPanel && !hasRecentMotion &&
                abs(moveSmoothedVx) < 0.5f && abs(moveSmoothedVy) < 0.5f &&
                panelSpringState.isAtRestForTarget(targetX, targetY, targetGrab, targetSwing)
            if (shouldPause || shouldUpdateAmbientGlassShaders(nowMs, lastMoveHandleTiltMs, 1f, 1f, 13L)) {
                lastMoveHandleTiltMs = nowMs
                movingHandleView?.let { setBubbleViewTilt(it, tiltX, tiltY) }
            }

            if (!movingPanel && !panelGlideActive && panelSpringState.isSettled &&
                abs(moveSubPixelX) < 0.02f && abs(moveSubPixelY) < 0.02f
            ) {
                stopPanelDeformation(resetVisuals = true)
                scheduleTouchableRegionUpdate()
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

    private fun cancelPanelGlide(persistPosition: Boolean) {
        if (!panelGlideActive) return
        panelGlideActive = false
        panelGlideState[2] = 0f
        panelGlideState[3] = 0f
        moveSubPixelX = 0f
        moveSubPixelY = 0f
        if (persistPosition) {
            layoutBatcher.markTouchableRegionDirty()
            flushPendingLayoutsNow()
            if (this::prefs.isInitialized) {
                panelParams?.let { lp ->
                    prefs.setPadPosition(isLandscape(), lp.x, lp.y)
                }
            }
        }
    }

    private fun stopPanelDeformation(resetVisuals: Boolean) {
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
            (panel as? DeformablePanelLayout)?.clearDeformation()
            if (!padFingerDown) {
                (padArea as? TouchpadSurfaceView)?.setTilt(0f, 0f, 0f)
            }
            movingHandleView?.let { setBubbleViewTilt(it, 0f, 0f) }
        }
        movingHandleView = null
    }

    private fun finishMovePanel(e: MotionEvent, isUp: Boolean) {
        moveActivePointerId = INVALID_POINTER_ID
        if (movingPanel) {
            movingPanel = false
            moveSmoothedVx = 0f
            moveSmoothedVy = 0f
            val animatorsEnabled = ValueAnimator.areAnimatorsEnabled()
            val startedGlide = if (isUp && animatorsEnabled) {
                panelVelocityTracker.computeVelocityInto(panelVelOut, motionEventTimeNs(e))
                val density = resources.displayMetrics.density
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
                panelParams?.let { lp ->
                    prefs.setPadPosition(isLandscape(), lp.x, lp.y)
                }
                if (animatorsEnabled) {
                    if (layoutBatcher.hasPendingPanel()) layoutBatcher.scheduleFlush()
                    startPanelDeformationLoop()
                } else {
                    moveSubPixelX = 0f
                    moveSubPixelY = 0f
                    layoutBatcher.markTouchableRegionDirty()
                    flushPendingLayoutsNow()
                    stopPanelDeformation(resetVisuals = true)
                }
            }
        }
        gestureDispatch.flushCancelledTapsIfIdle()
        flushPendingBoundsRebuild()
    }

    private fun handleMoveTouch(v: View, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (prefs.panelPositionLocked) {
                    // 已锁定面板位置：拒绝拖动并给出温和提示（限频，避免连按刷屏）
                    val now = SystemClock.uptimeMillis()
                    if (now - lastPositionLockedToastMs > POSITION_LOCKED_TOAST_INTERVAL_MS) {
                        lastPositionLockedToastMs = now
                        toast(getString(R.string.panel_position_locked_toast))
                    }
                    return true
                }
                cancelPanelGlide(persistPosition = false)
                syncScreenBoundsIfChanged(rebuildNow = false)
                movingPanel = true
                moveActivePointerId = e.getPointerId(0)
                if (movingHandleView !== v) {
                    movingHandleView?.let { setBubbleViewTilt(it, 0f, 0f) }
                    movingHandleView = v
                }
                movingFromX = e.rawX; movingFromY = e.rawY
                movingPanelX = panelParams?.x ?: 0
                movingPanelY = panelParams?.y ?: 0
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

                val panelW = panel?.width?.toFloat()?.takeIf { it > 0f } ?: (panelParams?.width?.toFloat() ?: 0f)
                val panelH = panel?.height?.toFloat()?.takeIf { it > 0f } ?: (panelParams?.height?.toFloat() ?: 0f)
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
            MotionEvent.ACTION_MOVE -> if (movingPanel && moveActivePointerId != INVALID_POINTER_ID) {
                val ptrIdx = e.findPointerIndex(moveActivePointerId)
                if (ptrIdx < 0) return true
                val rawX = eventRawX(e, ptrIdx)
                val rawY = eventRawY(e, ptrIdx)
                val lp = panelParams ?: return true
                val panelW = panel?.width ?: 0
                val panelH = panel?.height ?: 0
                val maxX = (screenW - panelW.coerceAtLeast(0)).coerceAtLeast(0).toFloat()
                val maxY = (screenH - panelH.coerceAtLeast(0)).coerceAtLeast(0).toFloat()
                val clampedX = (movingPanelX + (rawX - movingFromX)).coerceIn(0f, maxX)
                val clampedY = (movingPanelY + (rawY - movingFromY)).coerceIn(0f, maxY)
                val nextX = clampCoordToScreen(movingPanelX + (rawX - movingFromX).roundToInt(), panelW, screenW)
                val nextY = clampCoordToScreen(movingPanelY + (rawY - movingFromY).roundToInt(), panelH, screenH)
                if (lp.x != nextX || lp.y != nextY) {
                    lp.x = nextX
                    lp.y = nextY
                    layoutBatcher.markPanelDirty()
                    scheduleLayoutFlush()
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
                if (movingPanel && moveActivePointerId != INVALID_POINTER_ID &&
                    e.getPointerId(e.actionIndex) == moveActivePointerId
                ) {
                    finishMovePanel(e, isUp = true)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                finishMovePanel(e, isUp = e.actionMasked == MotionEvent.ACTION_UP)
            }
        }
        return true
    }

    private fun finishResizePanel() {
        resizeActivePointerId = INVALID_POINTER_ID
        if (resizingPanel) {
            resizingPanel = false
            flushPendingLayoutsNow()
            prefs.setPanelSize(
                resizingCurrentWidthDp,
                resizingCurrentWidthPercent,
                resizingCurrentExtraHeightDp,
            )
            maybeUpsampleTouchpadBg()
            panel?.post { keepPanelInBounds() }
            onPanelResized?.invoke(resizingCurrentWidthDp, resizingCurrentExtraHeightDp)
        }
        gestureDispatch.flushCancelledTapsIfIdle()
        flushPendingBoundsRebuild()
    }

    private fun handleResizeTouch(v: View, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelPanelGlide(persistPosition = true)
                syncScreenBoundsIfChanged(rebuildNow = false)
                stopPanelDeformation(resetVisuals = true)
                resizingPanel = true
                resizeActivePointerId = e.getPointerId(0)
                resizingFromX = e.rawX
                resizingFromY = e.rawY
                resizingPanelWidth = panel?.width ?: dp(prefs.panelWidthDp.coerceAtLeast(PANEL_MIN_WIDTH_DP))
                resizingPanelHeight = prefs.extraHeightDp
                resizingCurrentWidthDp = prefs.panelWidthDp
                resizingCurrentWidthPercent = prefs.padWidthPercent
                resizingCurrentExtraHeightDp = resizingPanelHeight
                resizingLastAppliedWidth = panelParams?.width ?: resizingPanelWidth
                resizingLastAppliedHeight = panelParams?.height ?: -1
            }
            MotionEvent.ACTION_MOVE -> if (resizingPanel && resizeActivePointerId != INVALID_POINTER_ID) {
                val ptrIdx = e.findPointerIndex(resizeActivePointerId)
                if (ptrIdx < 0) return true
                val rawX = eventRawX(e, ptrIdx)
                val rawY = eventRawY(e, ptrIdx)
                val density = resources.displayMetrics.density
                val widthRange = controlWidthRange(screenW, density)
                val width = resizePanelWidth(
                    resizingPanelWidth,
                    (rawX - resizingFromX).roundToInt(),
                    widthRange.first,
                    widthRange.last,
                )
                // 横向拖动改宽度（按钮跟着缩放），纵向拖动只改触控板的额外高度
                val extraDp = (resizingPanelHeight +
                    ((rawY - resizingFromY) / density).roundToInt())
                    .coerceIn(0, CONTROL_EXTRA_HEIGHT_MAX_DP)
                val height = panelHeightFor(width, extraDp)
                if (width == resizingLastAppliedWidth && height == resizingLastAppliedHeight) {
                    return true
                }
                resizingLastAppliedWidth = width
                resizingLastAppliedHeight = height
                val widthDp = pixelsToDp(width, density)
                resizingCurrentWidthDp = widthDp
                resizingCurrentWidthPercent = if (screenW > 0) (width * 100 / screenW).coerceIn(10, 100) else 96
                resizingCurrentExtraHeightDp = extraDp
                panel?.let { panelView ->
                    val root = panelView as? FrameLayout ?: return@let
                    val window = panelParams ?: return@let
                    window.width = width
                    window.height = height
                    root.layoutParams = window
                    // 缩放过程中颜色与透明度未变，跳过 Drawable 重建，仅原地更新布局参数与边距
                    layoutControlChildren(root, width, height, updateAppearance = false)
                    layoutBatcher.markPanelDirty()
                    scheduleLayoutFlush()
                }
                onPanelResized?.invoke(widthDp, extraDp)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (resizingPanel && resizeActivePointerId != INVALID_POINTER_ID &&
                    e.getPointerId(e.actionIndex) == resizeActivePointerId
                ) {
                    finishResizePanel()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                finishResizePanel()
            }
        }
        return true
    }

    private fun keepPanelInBounds() {
        val lp = panelParams ?: return
        val position = clampPanelPosition(
            lp.x,
            lp.y,
            panel?.width ?: 0,
            panel?.height ?: 0,
            screenW,
            screenH,
        )
        if (position.x == lp.x && position.y == lp.y) return
        lp.x = position.x
        lp.y = position.y
        prefs.setPadPosition(isLandscape(), position.x, position.y)
        panel?.let { runCatching { wm.updateViewLayout(it, lp) } }
        flushPanelTouchableRegionNow(force = true)
    }

    // ───────────────────────── 手势注入宿主回调 ─────────────────────────

    private fun isUserTouchingOverlay(): Boolean =
        padFingerDown || actionButtonDownCount > 0 || floatingBall.isTouchDown || movingPanel || resizingPanel

    private fun handleEnterPassThrough() {
        // 切入穿透态瞬间主动取消当前活跃的按钮/触控板/悬浮球长按计时，防止被穿透吞掉抬手事件后延迟误弹 ActionPicker 或误触发长按
        activeButtonCancelCallback?.invoke()
        main.removeCallbacks(longPressRunnable)
        main.removeCallbacks(dragLockStage2Runnable)
        dragLockTriggeredByPadHold = false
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

    fun performAction(action: PadAction, withHaptic: Boolean = true) {
        when (action) {
            PadAction.CLICK -> gestureDispatch.tapAt(cursorX, cursorY)
            PadAction.LONG_PRESS -> gestureDispatch.longPressAt(cursorX, cursorY)
            PadAction.DRAG_LOCK -> if (gestureDispatch.dragging) gestureDispatch.endDrag() else gestureDispatch.startDrag()

            PadAction.SCROLL_UP -> gestureDispatch.swipeBy(0f, -dp(prefs.scrollDistanceDp).toFloat(), 150)
            PadAction.SCROLL_DOWN -> gestureDispatch.swipeBy(0f, dp(prefs.scrollDistanceDp).toFloat(), 150)
            PadAction.SCROLL_LEFT -> gestureDispatch.swipeBy(-dp(prefs.scrollDistanceDp).toFloat(), 0f, 150)
            PadAction.SCROLL_RIGHT -> gestureDispatch.swipeBy(dp(prefs.scrollDistanceDp).toFloat(), 0f, 150)

            PadAction.SWIPE_UP -> gestureDispatch.swipeBy(0f, -dp(prefs.swipeDistanceDp).toFloat(), 320)
            PadAction.SWIPE_DOWN -> gestureDispatch.swipeBy(0f, dp(prefs.swipeDistanceDp).toFloat(), 320)
            PadAction.SWIPE_LEFT -> gestureDispatch.swipeBy(-dp(prefs.swipeDistanceDp).toFloat(), 0f, 320)
            PadAction.SWIPE_RIGHT -> gestureDispatch.swipeBy(dp(prefs.swipeDistanceDp).toFloat(), 0f, 320)

            PadAction.PAGE_UP -> performPageTurn(SwipeDirection.UP)
            PadAction.PAGE_DOWN -> performPageTurn(SwipeDirection.DOWN)
            PadAction.PAGE_LEFT -> performPageTurn(SwipeDirection.LEFT)
            PadAction.PAGE_RIGHT -> performPageTurn(SwipeDirection.RIGHT)

            PadAction.NOTIFICATIONS -> global(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            PadAction.QUICK_SETTINGS -> global(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
            PadAction.LOCK_SCREEN -> lockScreen()
            PadAction.POWER -> global(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG)
            PadAction.FLASHLIGHT -> toggleFlashlight()
            PadAction.BACK -> global(AccessibilityService.GLOBAL_ACTION_BACK)
            PadAction.HOME -> global(AccessibilityService.GLOBAL_ACTION_HOME)
            PadAction.RECENTS -> global(AccessibilityService.GLOBAL_ACTION_RECENTS)
            PadAction.LAST_APP -> switchToLastApp()
            PadAction.SCREENSHOT -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    global(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)
                } else {
                    toast(getString(R.string.screenshot_needs_p))
                }
            }
            PadAction.VOLUME_UP -> adjustVolume(AudioManager.ADJUST_RAISE)
            PadAction.VOLUME_DOWN -> adjustVolume(AudioManager.ADJUST_LOWER)
            PadAction.VOLUME_MUTE -> adjustVolume(AudioManager.ADJUST_TOGGLE_MUTE)
            PadAction.VOLUME_PANEL -> adjustVolume(AudioManager.ADJUST_SAME)
            PadAction.MEDIA_PLAY_PAUSE -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            PadAction.MEDIA_PREVIOUS -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            PadAction.MEDIA_NEXT -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
            PadAction.ROTATION_CONTROL -> radialMenu.toggle(dragSession = false, kind = RadialMenuKind.ROTATION_CONTROL)
            PadAction.ROTATE_CLOCKWISE -> rotationGuard.rotateClockwise()
            PadAction.ROTATE_PORTRAIT -> rotationGuard.applyRotationLockMode(ScreenRotationLockMode.PORTRAIT)
            PadAction.ROTATE_LANDSCAPE -> rotationGuard.applyRotationLockMode(ScreenRotationLockMode.LANDSCAPE)
            PadAction.ROTATE_REVERSE_LANDSCAPE -> rotationGuard.applyRotationLockMode(ScreenRotationLockMode.REVERSE_LANDSCAPE)
            PadAction.ROTATE_REVERSE_PORTRAIT -> rotationGuard.applyRotationLockMode(ScreenRotationLockMode.REVERSE_PORTRAIT)
            PadAction.ROTATE_FULL_SENSOR -> rotationGuard.applyRotationLockMode(ScreenRotationLockMode.FULL_SENSOR)
            PadAction.ROTATE_SYSTEM -> rotationGuard.applyRotationLockMode(ScreenRotationLockMode.SYSTEM)
            PadAction.KEYBOARD -> focusEditable()
            PadAction.SETTINGS -> openSettings()
            PadAction.MINIMIZE -> toggleMinimize()
            PadAction.QUICK_TOOLS -> radialMenu.toggle(dragSession = false)
            PadAction.MOVE_PANEL, PadAction.RESIZE_PANEL, PadAction.MOVE_BALL -> Unit
            // 翻页键由面板按钮事件原地切页（见 onPanelButtonActionPerformed），这里不做任何事
            PadAction.NEXT_PAGE -> Unit
            PadAction.NONE -> Unit
        }
        if (withHaptic && action != PadAction.DRAG_LOCK) {
            haptic()
        }
    }

    private fun global(action: Int) {
        runCatching { performGlobalAction(action) }
    }

    private fun lockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            global(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
        } else {
            toast(getString(R.string.lock_screen_needs_p))
        }
    }

    private fun performPageTurn(direction: SwipeDirection) {
        val stroke = computePageTurnStroke(direction, screenW, screenH) ?: return
        val path = Path().apply {
            moveTo(stroke.startX, stroke.startY)
            lineTo(stroke.endX, stroke.endY)
        }
        val midX = (stroke.startX + stroke.endX) * 0.5f
        val midY = (stroke.startY + stroke.endY) * 0.5f
        gestureDispatch.dispatch(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 220L))
                .build(),
            checkPoints = floatArrayOf(stroke.startX, stroke.startY, midX, midY, stroke.endX, stroke.endY),
            startPoints = floatArrayOf(stroke.startX, stroke.startY),
            expectedMs = 220L,
        )
    }

    private fun dispatchMediaKey(keyCode: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val now = SystemClock.uptimeMillis()
        runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        }
    }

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

    private fun switchToLastApp() {
        main.removeCallbacks(lastAppSecondRecentsRunnable)
        global(AccessibilityService.GLOBAL_ACTION_RECENTS)
        main.postDelayed(lastAppSecondRecentsRunnable, 160L)
    }

    // ───────────────────────── 悬浮球环形菜单视觉协同 ─────────────────────────

    /** 实时原地更新已展开环形快捷工具栏的颜色、不透明度与阴影（零闪烁、不重建窗口）。 */
    fun updateRadialMenuAppearance() {
        radialMenu.updateAppearance()
    }

    private fun adjustVolume(dir: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI) }
    }

    /** 让输入法弹出来：把焦点交给当前界面里的输入框（限深限节点数遍历防大型 WebView 卡顿）。 */
    private fun focusEditable() {
        val root = rootInActiveWindow
        if (root == null) {
            toast(getString(R.string.no_input_field))
            return
        }
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val target = if (focused != null && focused.isEditable) {
            focused
        } else {
            recycleNodeLegacy(focused)
            findEditableBounded(root, maxNodes = 250, maxDepth = 24)
        }
        if (target == null) {
            recycleNodeLegacy(root)
            toast(getString(R.string.no_input_field))
            return
        }
        runCatching {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        if (target !== root) recycleNodeLegacy(target)
        recycleNodeLegacy(root)
    }

    private fun findEditableBounded(
        root: AccessibilityNodeInfo,
        maxNodes: Int,
        maxDepth: Int,
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.addLast(root to 0)
        var visited = 0
        while (queue.isNotEmpty() && visited < maxNodes) {
            val (node, depth) = queue.removeFirst()
            visited++
            if (node.isEditable && node.isVisibleToUser) {
                while (queue.isNotEmpty()) {
                    val rem = queue.removeFirst().first
                    if (rem !== root) recycleNodeLegacy(rem)
                }
                return node
            }
            if (depth < maxDepth) {
                val count = node.childCount
                for (i in 0 until count) {
                    val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                    queue.addLast(child to (depth + 1))
                }
            }
            if (node !== root) recycleNodeLegacy(node)
        }
        while (queue.isNotEmpty()) {
            val rem = queue.removeFirst().first
            if (rem !== root) recycleNodeLegacy(rem)
        }
        return null
    }

    private fun recycleNodeLegacy(node: AccessibilityNodeInfo?) {
        if (node != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
    }

    private fun openSettings() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (prefs.excludeFromRecents) {
                addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            }
        }
        runCatching { startActivity(intent) }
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
            cursorView?.let { runCatching { wm.updateViewLayout(it, p) } }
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
