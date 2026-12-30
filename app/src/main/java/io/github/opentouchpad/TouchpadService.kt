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
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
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
import io.github.opentouchpad.service.ActiveButtonPresses
import io.github.opentouchpad.service.BallHintPillController
import io.github.opentouchpad.service.BallHintPillHost
import io.github.opentouchpad.service.CursorLayoutCommitTracker
import io.github.opentouchpad.service.DisplayStateSyncEngine
import io.github.opentouchpad.service.DisplayStateSyncHost
import io.github.opentouchpad.service.DisplaySyncSnapshot
import io.github.opentouchpad.service.FloatingBallAttachResult
import io.github.opentouchpad.service.FloatingBallController
import io.github.opentouchpad.service.FloatingBallHost
import io.github.opentouchpad.service.GestureClock
import io.github.opentouchpad.service.GestureDispatchController
import io.github.opentouchpad.service.GestureDispatchHost
import io.github.opentouchpad.service.LiveGestureFailure
import io.github.opentouchpad.service.HandlerGestureDispatchScheduler
import io.github.opentouchpad.service.HotPrefsCache
import io.github.opentouchpad.service.OverlayLayoutBatcher
import io.github.opentouchpad.service.OverlayRecoveryEnvironment
import io.github.opentouchpad.service.OverlayRecoveryTarget
import io.github.opentouchpad.service.OverlayWindowRecoveryEngine
import io.github.opentouchpad.service.PrefRefreshCoalescer
import io.github.opentouchpad.service.PanelButtonRenderer
import io.github.opentouchpad.service.PanelButtonStyle
import io.github.opentouchpad.service.PanelDragDeformController
import io.github.opentouchpad.service.PanelDragDeformHost
import io.github.opentouchpad.service.PanelTransitionController
import io.github.opentouchpad.service.PanelTransitionHost
import io.github.opentouchpad.service.PinholeRegionController
import io.github.opentouchpad.service.PowerThermalController
import io.github.opentouchpad.service.BallRadialMenu
import io.github.opentouchpad.service.RadialMenuController
import io.github.opentouchpad.service.RadialMenuHost
import io.github.opentouchpad.service.RadialMenuKind
import io.github.opentouchpad.service.RotationGuardController
import io.github.opentouchpad.service.RotationGuardHost
import io.github.opentouchpad.service.ServiceActionDispatcher
import io.github.opentouchpad.service.ServiceActionHost
import io.github.opentouchpad.service.SnapTargetOverlayController
import io.github.opentouchpad.service.cursorOverlayParams
import io.github.opentouchpad.service.TorchStateController
import io.github.opentouchpad.service.TouchRingOverlayController
import io.github.opentouchpad.service.TouchpadBgMemoryController
import io.github.opentouchpad.service.TouchpadGestureEngine
import io.github.opentouchpad.service.TouchpadGestureHost
import io.github.opentouchpad.service.WindowFlushOutcome
import io.github.opentouchpad.service.eventRawX
import io.github.opentouchpad.service.eventRawY
import io.github.opentouchpad.service.isPointerUpCanceled
import io.github.opentouchpad.service.TouchpadInputController
import io.github.opentouchpad.service.TouchpadInputHost
import io.github.opentouchpad.service.shouldAnimatePanelEntrance
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * OpenTouchpad 的无障碍服务：在屏幕上放一块触控板 + 一枚光标 + 一排可自定义的大按钮，
 * 用小范围的手指动作去操作整块屏幕。
 *
 * 与"改别人的包"相比的关键差别：这是一个真·无障碍工具，因此可以（也应该）
 * 在 accessibility_service_config.xml 里声明 isAccessibilityTool="true"，
 * Android 16 的 accessibilityDataSensitive 才不会拦掉注入的手势。
 */
class TouchpadService : AccessibilityService(), TouchpadSettingsTarget {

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
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs
    private val main = Handler(Looper.getMainLooper())
    private var cleanedUp = false

    private var assist: AccessibilityAssist? = null
    private var shortcutDrawing = false
    private var shortcutConsumingCanceledStream = false
    private var shortcutFromTwoFinger = false
    private var shortcutPointerId = TouchpadGestureEngine.INVALID_POINTER_ID
    private var shortcutCandidatePointerId = TouchpadGestureEngine.INVALID_POINTER_ID
    private var shortcutSecondPointerId = TouchpadGestureEngine.INVALID_POINTER_ID
    private var shortcutFirstStartX = 0f
    private var shortcutFirstStartY = 0f
    private var shortcutSecondStartX = 0f
    private var shortcutSecondStartY = 0f
    private val shortcutPoints = ArrayList<Pair<Float, Float>>()
    private val isShortcutStrokeActive: Boolean
        get() = shortcutConsumingCanceledStream ||
            (shortcutDrawing && (shortcutPointerId != TouchpadGestureEngine.INVALID_POINTER_ID || shortcutFromTwoFinger))

    private fun syncAssistBlocked() {
        assist?.setBlocked(
            gestureDispatch.activeMode != null ||
                touchpadGesture.isCustomSwipeArmed ||
                touchpadGesture.hasLiveSwipe,
        )
    }

    private fun moveAssistedCursor(dx: Float, dy: Float) {
        if (dx == 0f && dy == 0f) return
        val prevX = cursorX
        val prevY = cursorY
        cursorX = clampGestureCoord(prevX + dx, screenW)
        cursorY = clampGestureCoord(prevY + dy, screenH)
        assistedMoveObserverForTest?.invoke(cursorX - prevX, cursorY - prevY)
        updateCursor()
        gestureDispatch.appendDragTrailPoint(cursorX, cursorY)
        assist?.onMotion()
    }

    private fun canPlaceAdaptivePanelNow(): Boolean =
        !cleanedUp &&
            this::prefs.isInitialized &&
            isFullPanelVisible() &&
            !isUserTouchingOverlay() &&
            !panelDragDeform.isMovingOrGliding &&
            !prefs.panelPositionLocked &&
            panelParams != null

    private fun placeAdaptivePanel(side: Int): Boolean {
        if (!canPlaceAdaptivePanelNow()) return false
        val lp = panelParams ?: return false
        lp.x = when (side) {
            0 -> 0
            2 -> (screenW - lp.width).coerceAtLeast(0)
            else -> ((screenW - lp.width) / 2).coerceAtLeast(0)
        }
        lp.y = (screenH - lp.height - dp(24)).coerceAtLeast(0)
        keepPanelInBounds()
        layoutBatcher.markPanelDirty()
        scheduleLayoutFlush()
        return true
    }

    private fun maybeRetryAdaptivePlacement() {
        if (canPlaceAdaptivePanelNow()) {
            assist?.onAdaptivePlacementConflictCleared()
        }
    }

    private var cachedScaledTouchSlopPx = 0f

    // 系统级性能优化控制器模块
    private val hotPrefs: HotPrefsCache = HotPrefsCache(
        onPointerAccelDisabled = { touchpadGesture.resetBallistics() },
        onSmoothingChanged = { touchpadGesture.clearSmoothing() },
        onEdgeHapticsDisabled = { touchpadGesture.resetEdgeHaptics() },
        onPressFeedbackChanged = { enabled -> cursorView?.dynamicsEnabled = enabled },
        onBallGestureHintDisabled = { ballHintPill.hide(animated = false) },
        onPadDragLockPrefsChanged = {
            if (this::prefs.isInitialized && gestureDispatch.dragging) {
                if (!canFinishDragLock(prefs.buttonPages(), hotPrefs.padDragLockGestureEnabled, activePage)) {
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
            cursorView?.conservePower = conserve
        },
        onUserPresent = { onUserPresent() },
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
        onResize = { width, extra -> panelDragDeform.applyResize(width, extra) },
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
            lastOwnOverlayBoundsMutationMs = SystemClock.uptimeMillis()
            cursorLayoutUpdateCountForTest++
            cursorCommitTracker.onCommitted(p.x, p.y)
            return true
        }
        if (!v.isAttachedToWindow) {
            if (cursorAddedToWm) {
                lastOwnOverlayWindowMutationMs = SystemClock.uptimeMillis()
                runCatching { wm.removeViewImmediate(v) }.onFailure { runCatching { wm.removeView(v) } }
                cursorAddedToWm = false
            }
            if (runCatching { wm.addView(v, p) }.isSuccess) {
                lastOwnOverlayWindowMutationMs = SystemClock.uptimeMillis()
                cursorAddedToWm = true
                cursorCommitTracker.onCommitted(p.x, p.y)
                windowRecovery.onSucceeded(OverlayRecoveryTarget.CURSOR)
                return true
            }
            if (cursorView === v) {
                cursorView = null
                cursorParams = null
                cursorAddedToWm = false
                cursorCommitTracker.reset()
                windowRecovery.onFailure(OverlayRecoveryTarget.CURSOR)
            }
            return true
        }
        cursorCommitTracker.markDesynced()
        return false
    }

    private fun updatePanelWindowLayoutOrRecover(v: View, p: WindowManager.LayoutParams): WindowFlushOutcome {
        if (runCatching { wm.updateViewLayout(v, p) }.isSuccess) {
            lastOwnOverlayBoundsMutationMs = SystemClock.uptimeMillis()
            return WindowFlushOutcome.APPLIED
        }
        if (!v.isAttachedToWindow) {
            if (runCatching { wm.addView(v, p) }.isSuccess) {
                lastOwnOverlayWindowMutationMs = SystemClock.uptimeMillis()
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
        onWindowMutated = { lastOwnOverlayWindowMutationMs = SystemClock.uptimeMillis() },
    )

    private var lastOwnOverlayWindowMutationMs: Long = 0L
    private var lastOwnOverlayBoundsMutationMs: Long = 0L
    private var pendingImeTriggerOwnBoundsRecent: Boolean = false
    private var pendingImeTriggerOwnWindowRecent: Boolean = false
    internal var imeQueryCountForTest: Int = 0
        private set
    internal var imeQueryAfterOwnBoundsMutationCountForTest: Int = 0
        private set
    internal var imeQueryAfterOwnWindowMutationCountForTest: Int = 0
        private set

    private val snapTargetOverlay: SnapTargetOverlayController = SnapTargetOverlayController(
        context = this,
        handler = main,
        windowManagerProvider = { if (::wm.isInitialized) wm else null },
        dpToPx = { dp(it) },
        resolveAccentColor = { resolveTouchRingColor() },
        onWindowAttached = {
            lastOwnOverlayWindowMutationMs = SystemClock.uptimeMillis()
            raiseCursorAboveOverlays()
        },
        onWindowRemoved = { lastOwnOverlayWindowMutationMs = SystemClock.uptimeMillis() },
        onWindowBoundsUpdated = { lastOwnOverlayBoundsMutationMs = SystemClock.uptimeMillis() },
    )

    private val panelSnapLocation = IntArray(2)

    private fun currentPanelSnapRect(): SnapRect? {
        if (!isFullPanelVisible()) return null
        val p = panel ?: return null
        val lp = panelParams ?: return null
        val w = p.width.takeIf { it > 0 } ?: lp.width
        val h = p.height.takeIf { it > 0 } ?: lp.height
        if (w <= 0 || h <= 0) return null
        val x: Int
        val y: Int
        if (p.isAttachedToWindow) {
            p.getLocationOnScreen(panelSnapLocation)
            x = panelSnapLocation[0]
            y = panelSnapLocation[1]
        } else {
            x = lp.x
            y = lp.y
        }
        return SnapRect(x, y, x + w, y + h)
    }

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
            override val isBallSnappingBack: Boolean get() = floatingBall.isSnappingBack
            override val isFullPanelVisible: Boolean get() = this@TouchpadService.isFullPanelVisible()
            override val isTouchRingEnabled: Boolean get() = hotPrefs.touchRingEnabled
            override val realtimeSingleSwipe: Boolean get() = prefs.realtimeSingleSwipe
            override val legacyLiveTimingForTest get() = this@TouchpadService.legacyLiveTimingForTest
            override val cursorHoldMs: Int get() = prefs.cursorHoldMs
            override val pinchTiming: PinchTiming get() = PinchTiming(prefs.pinchDurationMs, prefs.pinchGapMs)
            override val dragLockHoldMs: Int get() = prefs.dragLockHoldMs
            override val dragEndSettleMs: Int get() = hotPrefs.dragEndSettleMs
            override val dragLockTimeoutMs: Int get() = hotPrefs.dragLockTimeoutMs
            override val cursor get() = cursorView
            override val darkTheme get() = isDarkTheme()
            override val accent get() = getAccentColor(darkTheme)

            override fun dpToPx(dp: Int): Int = dp(dp)
            override fun isUserTouchingOverlay(): Boolean = this@TouchpadService.isUserTouchingOverlay()
            override fun refreshPanelScreenLocation() = this@TouchpadService.refreshPanelScreenLocation()
            override fun clearPanelLayoutDirty() = layoutBatcher.clearPanelDirty()
            override fun flushPinholeRegionNow(force: Boolean) = flushPanelTouchableRegionNow(force = force)
            override fun scheduleTouchableRegionUpdate() = this@TouchpadService.scheduleTouchableRegionUpdate()
            override fun flushPendingBoundsRebuild() = this@TouchpadService.flushPendingBoundsRebuild()
            override fun requestPanelRebuildForTouchRecovery() {
                if (cleanedUp || !::wm.isInitialized || !::prefs.isInitialized || panel == null) return
                displayStateSync.requestPanelRebuild()
            }
            override fun onEnterPassThrough() = handleEnterPassThrough()
            override fun onDragStateChanged() {
                if (gestureDispatch.activeMode != null) resetShortcutDrawing()
                syncAssistBlocked()
                val dual = gestureDispatch.twoFinger
                val changed = (cursorView?.twoFingerState != null) != (dual != null)
                cursorView?.twoFingerState = dual?.state
                if (changed && !cleanedUp) updateCursorAppearance()
                refreshDragButtons()
                if (gestureDispatch.activeMode != null) cancelPageAutoReturn()
                else resumeAutoReturnAfterPicker()
            }
            override fun onCursorClickPeck() {
                cursorView?.triggerClickPeck()
            }
            override fun onCursorDragArmedChanged(armed: Boolean, triggerPop: Boolean) {
                cursorView?.setDragArmed(armed, triggerPop = triggerPop)
            }
            override fun onGestureBlocked() {
                cursorView?.triggerBlockedShake()
                hapticReject()
            }
            override fun onLiveGestureFailure(reason: LiveGestureFailure, single: Boolean) {
                if (single) touchpadInput.setLiveSwipeInput(false)
                if (cleanedUp) return
                if (reason != LiveGestureFailure.IDLE_TIMEOUT) onGestureBlocked()
                val message = if (single) when (reason) {
                    LiveGestureFailure.CANCELLED -> R.string.live_swipe_cancelled
                    LiveGestureFailure.REJECTED -> R.string.live_swipe_rejected
                    LiveGestureFailure.CALLBACK_TIMEOUT -> R.string.live_swipe_timeout
                    LiveGestureFailure.IDLE_TIMEOUT -> R.string.live_swipe_idle
                } else when (reason) {
                    LiveGestureFailure.CANCELLED -> R.string.live_gesture_cancelled
                    LiveGestureFailure.REJECTED -> R.string.live_gesture_rejected
                    LiveGestureFailure.CALLBACK_TIMEOUT -> R.string.live_gesture_timeout
                    LiveGestureFailure.IDLE_TIMEOUT -> R.string.live_gesture_idle
                }
                toast(getString(message))
            }
            override fun hapticLatch() = this@TouchpadService.hapticLatch()
            override fun hapticRelease() = this@TouchpadService.hapticRelease()
            override fun dispatchAccessibilityGesture(
                gesture: GestureDescription,
                callback: GestureResultCallback,
                handler: Handler?,
            ): Boolean {
                if (BuildConfig.DEBUG) lastGestureDispatchNsForTest = SystemClock.elapsedRealtimeNanos()
                return dispatchGesture(gesture, callback, handler)
            }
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

            override val radial: BallRadialMenu get() = radialMenu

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
            override fun updateBallWindow(view: View, params: WindowManager.LayoutParams) {
                if (view !== panel || params !== panelParams || cleanedUp) return
                if (updatePanelWindowLayoutOrRecover(view, params) == WindowFlushOutcome.RETRY) {
                    layoutBatcher.markPanelDirty()
                    layoutBatcher.scheduleFlush()
                }
            }
            override fun onBallWindowConfigurationChanged() =
                onOverlayWindowConfigurationChanged()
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
                (panel as? PanelWindowLayout)?.onWindowConfigChanged = null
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
                buttonRenderer.rippleColorStateList(ripple)
            override fun dpToPx(dp: Int): Int = dp(dp)

            override val hasBoundFloatingBall: Boolean
                get() = floatingBall.ballView != null && panel === floatingBall.ballView && panelParams != null

            override fun resolveBoundBallOriginPx(outOrigin: FloatArray): Int =
                floatingBall.resolveBoundOriginPx(outOrigin)

            override fun currentBallFrameSizePx(): Int = floatingBall.currentFrameSizePx()
            override fun onBallBoundOpen(dragSession: Boolean) {
                panelTransition.cancelEntrance()
                floatingBall.onRadialBoundOpen(dragSession)
            }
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

    private val touchpadInput = TouchpadInputController(
        touchRingOverlay,
        object : TouchpadInputHost {
            override val padArea: View? get() = this@TouchpadService.padArea
            override val padControlRect: ControlRect get() = this@TouchpadService.padControlRect
            override val panel: View? get() = this@TouchpadService.panel
            override val panelLocationOnScreen: IntArray get() = this@TouchpadService.panelLocationOnScreen
            override val cursor: CursorArrowView? get() = cursorView

            override fun onPadFingerDown() {
                assist?.setBlocked(gestureDispatch.activeMode != null)
                assist?.touchDown()
            }

            override fun onPadHold() {
                syncAssistBlocked()
            }

            override fun onMultiPointerDown() {
                assist?.cancelPendingSnap()
            }

            override fun onPadFingerUp(allowReleaseSnap: Boolean) {
                assist?.touchUp(allowReleaseSnap = allowReleaseSnap)
                assist?.setBlocked(gestureDispatch.activeMode != null)
            }

            override val trackDragEdge: Boolean
                get() = gestureDispatch.dragging && assist?.enabled("relay") == true

            override fun onDragEdge(x: Float, y: Float) {
                assist?.edge(x, y, dragging = true)
            }

            override fun prepareTouchDown(): Boolean {
                if (landscapeAutoHidden || gestureDispatch.isPassThroughActive) return false
                panelDragDeform.cancelPanelGlide(persistPosition = true)
                refreshPanelScreenLocation()
                return true
            }
        },
    )

    private val touchpadGesture: TouchpadGestureEngine = TouchpadGestureEngine(
        prefs = hotPrefs,
        feedback = touchpadInput,
        drag = gestureDispatch,
        host = object : TouchpadGestureHost {
            override val screenW: Int get() = this@TouchpadService.screenW
            override val screenH: Int get() = this@TouchpadService.screenH
            override val density: Float get() = resources.displayMetrics.density
            override val padCornerRadius: Float get() = this@TouchpadService.padCornerRadius
            override val isPassThroughActive: Boolean get() = gestureDispatch.isPassThroughActive
            override val isFullPanelVisible: Boolean get() = this@TouchpadService.isFullPanelVisible()
            override val hasPendingTouchableRegion: Boolean get() = layoutBatcher.hasPendingTouchableRegion()
            override val isTrailingPinholeScheduled: Boolean get() = pinholeRegion.isTrailingCommitScheduled
            override val cursorX: Float get() = this@TouchpadService.cursorX
            override val cursorY: Float get() = this@TouchpadService.cursorY

            override fun dpToPx(dp: Int): Int = dp(dp)
            override fun onCancelPanelGlide() = panelDragDeform.cancelPanelGlide(persistPosition = true)
            override fun onSyncScreenBounds() = syncScreenBoundsIfChanged(rebuildNow = false)
            override fun onCursorMoved(nextX: Float, nextY: Float) {
                this@TouchpadService.cursorX = nextX
                this@TouchpadService.cursorY = nextY
                // A cancelled preview may restore its anchor during teardown.
                if (!cleanedUp && !powerThermal.isScreenOff) updateCursor()
                assist?.onMotion()
            }
            override fun onEdgeHapticTick() = hapticEdgeTick()
            override fun onHapticLatch() = hapticLatch()

            override val dwellClickEnabled: Boolean get() = assist?.enabled("dwell") == true
            override fun adjustCursorStep(
                dx: Float,
                dy: Float,
                direct: Boolean,
                cursorSpeedDpPerSec: Float,
                ballisticsMultiplier: Float,
                dtSec: Float,
                sensitivity: Float,
            ): Pair<Float, Float>? =
                assist?.takeIf { it.enabled("snap") }?.adjust(
                    dx = dx,
                    dy = dy,
                    dragging = direct,
                    cursorSpeedDpPerSec = cursorSpeedDpPerSec,
                    ballisticsMultiplier = ballisticsMultiplier,
                    dtSec = dtSec,
                    sensitivity = sensitivity,
                )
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
            override val ambientGlassIntervalMs: Long get() = resolveAmbientGlassIntervalMs(powerThermal.currentMode)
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
                layoutControlChildren(root, width, height, updateAppearance = false, scheduleRegion = false)
            override fun setPadPosition(land: Boolean, x: Int, y: Int, panelW: Int, panelH: Int) =
                prefs.setPadPosition(land, x, y, screenW = screenW, screenH = screenH, panelW = panelW, panelH = panelH)
            override fun setPanelSize(widthDp: Int, widthPercent: Int, extraHeightDp: Int) =
                prefs.setPanelSize(widthDp, widthPercent, extraHeightDp)
            override fun maybeUpsampleTouchpadBg() = this@TouchpadService.maybeUpsampleTouchpadBg()
            override fun keepPanelInBounds() = this@TouchpadService.keepPanelInBounds()
            override fun notifyPanelResized(widthDp: Int, extraHeightDp: Int) {
                if (instance === this@TouchpadService) panelSizeEvents.publish(widthDp, extraHeightDp)
            }
            override fun markPanelLayoutDirty() = layoutBatcher.markPanelDirty()
            override fun scheduleResize(widthPx: Int, extraHeightDp: Int) = layoutBatcher.scheduleResize(widthPx, extraHeightDp)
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
            override val excludeFromRecents: Boolean get() = prefs.excludeFromRecents
            override val rootInActiveWindow: AccessibilityNodeInfo?
                get() = this@TouchpadService.rootInActiveWindow
            override val settingsActivityClass: Class<*> get() = MainActivity::class.java

            override fun dpToPx(dp: Int): Int = dp(dp)
            override fun tapAtCursor() = clickAtCursor()
            override fun longPressAtCursor() = gestureDispatch.longPressAt(cursorX, cursorY)
            override fun pinchAtCursor(zoomIn: Boolean) = gestureDispatch.pinchAtCursor(zoomIn)
            override fun toggleTwoFinger(action: PadAction) {
                if (landscapeAutoHidden || !isFullPanelVisible() || powerThermal.isScreenOff) return
                if (touchpadGesture.isFingerDown) cancelPadTouchState()
                gestureDispatch.toggleTwoFinger(action, prefs.realtimeTwoFinger)
            }
            override fun toggleDragLock() {
                if (landscapeAutoHidden) return
                if (touchpadGesture.isFingerDown) cancelPadTouchState()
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
            override fun armGestureShortcut() {
                if (assist?.enabled("gestures") != true) {
                    toast(getString(R.string.assist_gestures_disabled_hint))
                    return
                }
                if (!canDrawShortcut()) return
                cancelPadTouchState()
                resetShortcutDrawing()
                shortcutDrawing = true
                (padArea as? TouchpadSurfaceView)?.setShortcutArmed(true)
                toast(getString(R.string.assist_draw_prompt))
            }
            override fun haptic() = this@TouchpadService.haptic()
            override fun showToast(message: String) = toast(message)
        },
    )

    // Preference refreshes have their own lifetime and are flushed on interrupt.
    private val prefRefreshHandler = Handler(Looper.getMainLooper())

    private val prefRefreshCoalescer: PrefRefreshCoalescer = PrefRefreshCoalescer(
        scheduler = HandlerGestureDispatchScheduler(prefRefreshHandler),
        onRefreshHotAll = { if (this::prefs.isInitialized) hotPrefs.refreshAll(prefs) },
        onRefreshPointer = { if (this::prefs.isInitialized) hotPrefs.refreshPointer(prefs) },
        onRefreshPadFeedback = {
            if (this::prefs.isInitialized) {
                val oldSize = hotPrefs.twoFingerHandSizeDp
                hotPrefs.refreshPadFeedback(prefs)
                if (oldSize != hotPrefs.twoFingerHandSizeDp && gestureDispatch.twoFinger != null) {
                    updateCursorAppearance()
                }
            }
        },
        onRefreshFloatingBallSize = { if (this::prefs.isInitialized) hotPrefs.refreshFloatingBallSize(prefs) },
        onRefreshBallRadial = { if (this::prefs.isInitialized) hotPrefs.refreshBallRadial(prefs) },
        onRefreshBallGesture = { if (this::prefs.isInitialized) hotPrefs.refreshBallGesture(prefs) },
        onInvalidateThemeCache = { invalidateCachedServiceTheme() },
        onSyncA11yEvents = { syncAccessibilityEventSubscription() },
        onSyncTorchCallback = { syncTorchCallbackSubscription() },
        onRefreshAssist = { if (!cleanedUp) assist?.refresh() },
    )

    private val prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!this::prefs.isInitialized) return@OnSharedPreferenceChangeListener
        if (touchpadGesture.hasLiveSwipe && (key == null || key == "realtimeSingleSwipe")) {
            cancelPadTouchState()
        }
        if (gestureDispatch.twoFinger != null && (key == null || key == "realtimeTwoFinger")) {
            if (touchpadGesture.isFingerDown) cancelPadTouchState()
            gestureDispatch.exitTwoFinger()
        }
        if (gestureDispatch.twoFinger != null && (key == null || key.startsWith("button") || key.startsWith("customLayout"))) {
            checkTwoFingerExit(prefs.buttonPages())
        }
        if (key == null || key == "panelPositionLocked") {
            prefRefreshHandler.post { maybeRetryAdaptivePlacement() }
        }
        prefRefreshCoalescer.onKeyChanged(key)
    }

    private val debouncedKeyboardMinimizeRunnable = Runnable {
        syncKeyboardMinimize()
    }

    private var lastPanelScreenW = 0
    private var lastPanelScreenH = 0
    private var lastPanelLandscape = false
    private var lastPanelDisplayRotation = -1
    // 可见性先于窗口重建生效；异步手势回调不能在隐藏期间重新创建圆环。
    private var landscapeAutoHidden = false
    private var lastPanelDark = false
    private var lastPanelDensity = 0f
    private val activePresses = ActiveButtonPresses()
    private var pendingKeyboardMinimizeSync = false
    private var lastObservedImeVisible = false
    private var awaitImeBaselineOnNextSync = false

    private val displayStateSync: DisplayStateSyncEngine = DisplayStateSyncEngine(
        host = object : DisplayStateSyncHost {
            override val isReady: Boolean
                get() = ::wm.isInitialized && ::prefs.isInitialized
            override val isDestroyed: Boolean
                get() = cleanedUp
            override val isScreenOff: Boolean
                get() = powerThermal.isScreenOff
            override val isInteracting: Boolean
                get() = shouldDeferRebuildNow()
            override val hasPendingKeyboardMinimizeSync: Boolean
                get() = pendingKeyboardMinimizeSync

            override fun refreshDisplayMetrics(): DisplaySyncSnapshot = captureDisplaySyncSnapshot(config = null)

            override fun onMetricsChanged(screenW: Int, screenH: Int) {
                cursorX = clampGestureCoord(cursorX, screenW)
                cursorY = clampGestureCoord(cursorY, screenH)
                touchpadGesture.syncEdgeHapticPosition(cursorX, cursorY)
                assist?.invalidateTargets(clearHighlight = true)
            }

            override fun onRebuildPanelForSync(landscape: Boolean, syncKeyboardAfter: Boolean) {
                if (syncKeyboardAfter) {
                    pendingKeyboardMinimizeSync = false
                }
                buildPanel(landscape = landscape)
                syncCursorSizeForCurrentDensity()
                updateCursor(immediate = true)
                syncAccessibilityEventSubscription()
                if (syncKeyboardAfter) {
                    syncKeyboardMinimize(animate = false)
                }
            }

            override fun onDeferRotationVisibility(landscape: Boolean) {
                syncLandscapeVisibility(landscape)
                syncCursorSizeForCurrentDensity()
                updateCursor(immediate = true)
                syncAccessibilityEventSubscription()
            }

            override fun onRelayoutAttachedBallOnWake() = relayoutAttachedBallWindowOnWake()

            override fun onFlushKeyboardMinimizeSync() {
                pendingKeyboardMinimizeSync = false
                syncKeyboardMinimize(animate = true)
            }

            override fun onInteractionIdle() {
                windowRecovery.onInteractionIdle()
            }
        },
        scheduler = HandlerGestureDispatchScheduler(main),
    )

    private fun shouldDeferRebuildNow(): Boolean = shouldDeferPanelRebuild(
        padFingerDown = touchpadGesture.isFingerDown || isShortcutStrokeActive,
        movingPanel = panelDragDeform.isMovingOrGliding,
        resizingPanel = panelDragDeform.isResizingPanel,
        isDraggingBall = floatingBall.isDragging,
        ballTouchDown = floatingBall.isTouchDown,
        isWaitingForBallDoubleTap = floatingBall.isWaitingForDoubleTap,
        actionButtonDownCount = activePresses.size,
        isDispatchingGesture = gestureDispatch.isBusy,
        isPassThroughActive = gestureDispatch.isPassThroughActive,
    )

    private fun isAttachedBallOutOfBounds(): Boolean {
        val lp = panelParams ?: return false
        if (floatingBall.ballView == null || panel !== floatingBall.ballView) return false
        return isOverlayBallOutOfBounds(
            x = lp.x,
            y = lp.y,
            ballSize = floatingBall.currentFrameSizePx(),
            screenW = screenW,
            screenH = screenH,
        )
    }

    private fun attachedPanelWindowRotation(): Int {
        val current = panel ?: return screenDisplayRotation
        return if (current.isAttachedToWindow) {
            runCatching { current.display?.rotation }.getOrNull() ?: screenDisplayRotation
        } else {
            screenDisplayRotation
        }
    }

    private fun captureDisplaySyncSnapshot(config: Configuration?): DisplaySyncSnapshot {
        val oldW = screenW
        val oldH = screenH
        val oldLand = screenLandscape
        val oldRot = screenDisplayRotation
        refreshScreenMetrics(config)
        val metricsChanged = screenW != oldW || screenH != oldH ||
            screenLandscape != oldLand || screenDisplayRotation != oldRot
        return DisplaySyncSnapshot(
            screenW = screenW,
            screenH = screenH,
            isLandscape = screenLandscape,
            displayRotation = screenDisplayRotation,
            metricsChanged = metricsChanged,
            lastPanelScreenW = lastPanelScreenW,
            lastPanelScreenH = lastPanelScreenH,
            lastPanelLandscape = lastPanelLandscape,
            lastPanelDisplayRotation = lastPanelDisplayRotation,
            landscapeAutoHidden = landscapeAutoHidden,
            expectedAutoHidden = isAutoHiddenInLandscape(screenLandscape),
            attachedWindowRotation = attachedPanelWindowRotation(),
            isBallWindowOutOfBounds = isAttachedBallOutOfBounds(),
        )
    }

    private fun onOverlayWindowConfigurationChanged() {
        displayStateSync.onOverlayWindowConfigurationChanged()
    }

    /**
     * 惰性同步屏幕尺寸：替代常驻 DisplayListener，彻底消除 LTPO 屏幕每次 120↔90↔60↔30↔10↔1Hz
     * 自动换档时唤醒服务主线程；在 ACTION_DOWN 传 rebuildNow = false 仅更新边界不毁窗，
     * 待手势与派发彻底结束后再异步安全重建，杜绝手势中途或 ACTION_UP 同步撕毁接收触摸的窗口。
     */
    private fun syncScreenBoundsIfChanged(rebuildNow: Boolean) {
        displayStateSync.syncBoundsIfChanged(rebuildNow)
    }

    private fun flushPendingBoundsRebuild() {
        displayStateSync.flushPendingRebuild()
        maybeRetryAdaptivePlacement()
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
    private var pageReturnScheduled = false
    private val pageReturnRunnable: Runnable = Runnable {
        pageReturnScheduled = false
        if (gestureDispatch.activeMode == null) returnToFirstButtonPage(deferIfTouching = true)
    }

    private fun refreshHotPrefs() {
        if (!this::prefs.isInitialized) return
        hotPrefs.refreshAll(prefs)
    }

    private fun scheduleLayoutFlush() = layoutBatcher.scheduleFlush()

    private fun flushPendingLayoutsNow() = layoutBatcher.flushNow()

    private fun cancelPendingLayouts() {
        if (layoutBatcher.hasPendingCursor()) {
            cursorCommitTracker.markDesynced()
        }
        layoutBatcher.cancelAll()
    }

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
            cursorX = cursorX,
            cursorY = cursorY,
            hasExtraPoints = touchpadGesture.isCustomSwipeArmed || gestureDispatch.hasPinholePoints,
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

    private var cursorView: CursorArrowView? = null
    private var cursorParams: WindowManager.LayoutParams? = null
    private var cursorAddedToWm = false
    private val cursorCommitTracker = CursorLayoutCommitTracker()

    private var screenW = 0
    private var screenH = 0
    private var screenLandscape = false
    private var screenDisplayRotation = Surface.ROTATION_0
    private val displaySizePoint = Point()
    private var cursorX = 0f
    private var cursorY = 0f

    private val buttonRenderer = PanelButtonRenderer()
    private var lastRejectHapticMs = -1000L

    // 键盘弹出时自动最小化的标记存在 Prefs.minimizedByKeyboard（服务重启后也能自动还原）

    // ───────────────────────── 生命周期 ─────────────────────────

    override fun onServiceConnected() {
        super.onServiceConnected()
        ServiceRecovery.connected(this)
        cleanedUp = false
        instance = this

        prefs = Prefs(this)
        GestureShortcuts.preload(this)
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
        assist = AccessibilityAssist(
            service = this,
            prefs = prefs,
            active = { !cleanedUp && !powerThermal.isScreenOff && !prefs.minimized &&
                !landscapeAutoHidden && isFullPanelVisible() && !gestureDispatch.isPassThroughActive },
            position = { cursorX to cursorY },
            move = ::moveAssistedCursor,
            click = ::clickAtCursor,
            action = { performAction(it) },
            placePanel = ::placeAdaptivePanel,
            rotation = { @Suppress("DEPRECATION") wm.defaultDisplay.rotation },
            busy = { gestureDispatch.isBusy || touchpadGesture.hasLiveSwipe ||
                touchpadGesture.isCustomSwipeArmed || gestureDispatch.twoFinger != null },
            panelBounds = ::currentPanelSnapRect,
            onSnapHighlightChanged = { target, edgeCapture ->
                if (target != null && !cleanedUp && !powerThermal.isScreenOff &&
                    isFullPanelVisible() && !gestureDispatch.isPassThroughActive
                ) {
                    snapTargetOverlay.showTarget(target.rect, edgeCapture = edgeCapture)
                } else {
                    snapTargetOverlay.hide()
                }
            },
            allowOwnPackageScan = { allowOwnPackageAssistScanForTest },
            asyncScanning = true,
            screenBounds = { screenW to screenH },
            canHoldSnap = {
                touchpadGesture.isFingerDown &&
                    touchpadGesture.isMoved &&
                    !touchpadGesture.isTouchIgnored &&
                    !touchpadGesture.isLongPressFired &&
                    !touchpadGesture.isCustomSwipeArmed &&
                    !touchpadGesture.hasLiveSwipe &&
                    !touchpadGesture.hasLivePair &&
                    gestureDispatch.activeMode == null &&
                    !gestureDispatch.isBusy &&
                    !isShortcutStrokeActive &&
                    !touchpadInput.isMultiTouch
            },
        ).also { it.refresh() }
        KeepAliveService.onAccessibilityConnected(this)
        TouchpadTileService.requestTileUpdate(this)

        powerThermal.register()
        syncTorchCallbackSubscription()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanupService()
        ServiceRecovery.remindIfDisconnected(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanupService()
        ServiceRecovery.remindIfDisconnected(this)
        super.onDestroy()
    }

    private fun cleanupService() {
        if (cleanedUp) return
        cleanedUp = true
        assist?.dispose()
        assist = null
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
        displayStateSync.destroy()
        main.removeCallbacks(debouncedKeyboardMinimizeRunnable)
        actionDispatcher.cancelPendingActions()
        touchRingOverlay.cancelIdleRemoval()
        pinholeRegion.cancelTrailingCommit()
        pendingKeyboardMinimizeSync = false
        lastObservedImeVisible = false
        awaitImeBaselineOnNextSync = false
        gestureDispatch.resetState(clearQueue = true)
        main.removeCallbacksAndMessages(null)
        if (instance === this) {
            instance = null
            KeepAliveService.onAccessibilityDisconnected(this)
            TouchpadTileService.requestTileUpdate(this)
        }
        gestureDispatch.cancelDrag()
        touchRingOverlay.destroy()
        snapTargetOverlay.destroy()
        ballHintPill.destroy()
        panelTransition.cancelTransitions(immediate = true)
        removePanel(immediate = true)
        panelDragDeform.destroy()
        floatingBall.destroy()
        touchpadGesture.resetPointerTrackers()
        touchpadGesture.resetEdgeHaptics()
        removeCursorWindow(immediate = true)
        touchpadBg.destroy()
        buttonRenderer.clearCache()
        invalidateCachedServiceTheme()
    }

    private fun relayoutAttachedBallWindowOnWake() {
        if (cleanedUp || powerThermal.isScreenOff || shouldDeferRebuildNow()) return
        if (screenW <= 0 || screenH <= 0) return
        val dot = floatingBall.ballView ?: return
        val lp = panelParams ?: return
        if (panel !== dot || !dot.isAttachedToWindow) return
        val size = floatingBall.currentFrameSizePx()
        val clamped = clampFloatingBallPosition(lp.x, lp.y, size, screenW, screenH)
        lp.x = clamped.x
        lp.y = clamped.y
        if (updatePanelWindowLayoutOrRecover(dot, lp) == WindowFlushOutcome.RETRY) {
            layoutBatcher.markPanelDirty()
            scheduleLayoutFlush()
        }
    }

    private fun onScreenTurnedOn() {
        displayStateSync.onScreenOn()
        assist?.refresh()
        if (isFullPanelVisible()) updateCursor(immediate = cursorCommitTracker.isDesynced)
        syncAccessibilityEventSubscription()
        syncTorchCallbackSubscription()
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

    private fun onUserPresent() {
        if (cleanedUp || powerThermal.isScreenOff) return
        displayStateSync.onUserPresent()
        windowRecovery.recoverMissingOnResume()
    }

    private fun onScreenTurnedOff() {
        assist?.suspend()
        resetShortcutDrawing()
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
        displayStateSync.onScreenOff()
        touchpadBg.cancelPendingUpsample()
        touchRingOverlay.cancelIdleRemoval()
        pinholeRegion.cancelTrailingCommit()
        pendingKeyboardMinimizeSync = false
        awaitImeBaselineOnNextSync = false
        val hadPendingPanelLayout = layoutBatcher.hasPendingPanel()
        cancelPendingLayouts()
        activePresses.cancelAll()
        panelDragDeform.onScreenOff()
        padArea?.let { PressFeedback.cancel(it) }
        actionViews.forEach { PressFeedback.cancel(it) }
        floatingBall.onSuspension(hadPendingPanelLayout)
        cursorView?.resetDynamics()
        // 息屏时清空挂起/未完结的手势派发，防止系统息屏吞掉 GestureResultCallback 导致亮屏后永久死锁或卡在不可触摸态
        gestureDispatch.resetState(clearQueue = true)
        touchpadGesture.onScreenOff()
        syncAssistBlocked()
        // 始终清理退场过渡窗并恢复当前入场面板的静息透明度，避免息屏中断过渡动画导致透明可触摸窗残留
        panelTransition.cancelTransitions(immediate = false)
        panel?.let { current ->
            current.animate().cancel()
            current.scaleX = 1f
            current.scaleY = 1f
            current.alpha = if (current === floatingBall.ballView) floatingBall.restingAlpha() else 1f
        }
        touchRingOverlay.onScreenOff(isDragging = gestureDispatch.dragging)
        snapTargetOverlay.onScreenOff()
        touchpadBg.onScreenOff(isFullPanelVisible(), panelTransition.hasRunningOutgoing)
        if (cursorView?.visibility != View.VISIBLE) {
            cursorView?.releaseCachedBitmap()
        }
        dismissActiveDialog(allowResumeAutoReturn = false)
        radialMenu.destroy()
        ballHintPill.remove(immediate = false)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        touchpadBg.onTrimMemory(isFullPanelVisible(), panelTransition.hasRunningOutgoing)
        if (cursorView?.visibility != View.VISIBLE) {
            cursorView?.releaseCachedBitmap()
        }
        touchRingOverlay.onTrimMemory(
            level = level,
            isFullPanelVisible = isFullPanelVisible(),
            isBusy = touchpadGesture.isCustomSwipeArmed || gestureDispatch.dragging,
        )
        snapTargetOverlay.onTrimMemory(level = level, isFullPanelVisible = isFullPanelVisible())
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
            val needsNodes = shouldSubscribeAccessibilityNodeEvents(
                screenOff = powerThermal.isScreenOff,
                minimized = prefs.minimized,
                autoHiddenInLandscape = isAutoHiddenInLandscape(),
                featureEnabled = prefs::featureEnabled,
            )
            val needsWindowEvents = needsNodes || shouldSubscribeAccessibilityWindowEvents(
                screenOff = powerThermal.isScreenOff,
                minimizeOnKeyboard = prefs.minimizeOnKeyboard,
                minimized = prefs.minimized,
                minimizedByKeyboard = prefs.minimizedByKeyboard,
                autoHiddenInLandscape = isAutoHiddenInLandscape(),
            )
            var desiredFlags = resolveAccessibilityWindowSubscriptionFlags(
                currentFlags = info.flags,
                retrieveInteractiveWindowsFlag = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS,
                subscribeWindowEvents = needsWindowEvents,
            )
            desiredFlags = if (prefs.featureEnabled("switch") && !powerThermal.isScreenOff) {
                desiredFlags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            } else desiredFlags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS.inv()
            var desiredEvents = if (needsWindowEvents) {
                AccessibilityEvent.TYPE_WINDOWS_CHANGED
            } else {
                0
            }
            if (needsNodes) desiredEvents = desiredEvents or AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_VIEW_SCROLLED
            if (info.flags != desiredFlags || info.eventTypes != desiredEvents) {
                info.flags = desiredFlags
                info.eventTypes = desiredEvents
                serviceInfo = info
            }
        }
    }

    override fun onInterrupt() {
        resetShortcutDrawing()
        windowRecovery.cancelAll()
        val hadPendingPanelLayout = layoutBatcher.hasPendingPanel()
        cancelPendingLayouts()
        displayStateSync.onInterrupt()
        actionDispatcher.cancelPendingActions()
        touchRingOverlay.cancelIdleRemoval()
        pinholeRegion.cancelTrailingCommit()
        // IME visibility and scheduled page return belong to the panel, not this input.
        activePresses.cancelAll()
        floatingBall.onSuspension(hadPendingPanelLayout)
        panelDragDeform.onInterrupt()
        touchpadGesture.onInterrupt()
        actionViews.forEach { PressFeedback.cancel(it) }
        panelTransition.cancelTransitions()
        radialMenu.destroy()
        ballHintPill.remove(immediate = false)
        prefRefreshCoalescer.flushNow()
        gestureDispatch.resetState(clearQueue = true)
        gestureDispatch.cancelDrag()
        assist?.suspend()
        syncAssistBlocked()
        touchRingOverlay.clear()
        snapTargetOverlay.hide(immediate = true)
        if (!powerThermal.isScreenOff) {
            if (isFullPanelVisible() && cursorCommitTracker.isDesynced) {
                updateCursor(immediate = true)
            }
            flushPendingBoundsRebuild()
            windowRecovery.recoverMissingOnResume()
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean = assist?.key(event) == true || super.onKeyEvent(event)

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (powerThermal.isScreenOff) return
        if (event != null && (allowOwnPackageAssistScanForTest || event.packageName?.toString() != packageName)) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
                val now = SystemClock.uptimeMillis()
                val hasWindowChangesApi = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                val hasLifecycleChange = hasWindowChangesApi &&
                    (event.windowChanges and (
                        AccessibilityEvent.WINDOWS_CHANGE_ADDED or
                            AccessibilityEvent.WINDOWS_CHANGE_REMOVED or
                            AccessibilityEvent.WINDOWS_CHANGE_LAYER or
                            AccessibilityEvent.WINDOWS_CHANGE_ACTIVE or
                            AccessibilityEvent.WINDOWS_CHANGE_FOCUSED
                        )) != 0
                when (
                    classifySnapWindowsChangedEvent(
                        hasWindowChangesApi = hasWindowChangesApi,
                        hasLifecycleChange = hasLifecycleChange,
                        msSinceOwnWindowMutation = now - lastOwnOverlayWindowMutationMs,
                        msSinceOwnBoundsMutation = now - lastOwnOverlayBoundsMutationMs,
                    )
                ) {
                    SnapWindowEventReaction.IGNORE -> Unit
                    SnapWindowEventReaction.INVALIDATE_KEEP_CACHE -> assist?.invalidateTargets(clearHighlight = false)
                    SnapWindowEventReaction.INVALIDATE_AND_CLEAR -> assist?.invalidateTargets(clearHighlight = true)
                }
            } else {
                val clearHighlight = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
                assist?.invalidateTargets(clearHighlight = clearHighlight)
            }
        }
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !shouldReactToWindowsChanged(event.windowChanges)) {
            return
        }
        val nowMs = SystemClock.uptimeMillis()
        pendingImeTriggerOwnBoundsRecent = (nowMs - lastOwnOverlayBoundsMutationMs) in 0L..350L
        pendingImeTriggerOwnWindowRecent = (nowMs - lastOwnOverlayWindowMutationMs) in 0L..350L
        main.removeCallbacks(debouncedKeyboardMinimizeRunnable)
        main.postDelayed(debouncedKeyboardMinimizeRunnable, IME_WINDOW_EVENT_DEBOUNCE_MS)
    }

    /**
     * 键盘弹出自动收起 / 键盘收起自动还原。
     * 「是不是键盘收起的」存在 Prefs 里：服务被系统重启后也能正确还原；
     * 自动收起期间关掉这个开关，也立即还原，不会一直卡在收起状态。
     */
    override fun syncKeyboardMinimize(animate: Boolean) {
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
            assist?.suspend()
            resetShortcutDrawing()
            windowRecovery.cancelAll()
            if (gestureDispatch.twoFinger != null) gestureDispatch.resetState(clearQueue = true)
            touchpadGesture.onLandscapeAutoHide()
            syncAssistBlocked()
            touchRingOverlay.remove()
            snapTargetOverlay.remove()
            hideCursor()
        } else if (wasHidden && isFullPanelVisible() && !prefs.minimized) {
            prefRefreshHandler.post { assist?.refresh() }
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
            displayStateSync.markPendingBoundsRebuild()
            syncLandscapeVisibility(landscape)
        } else {
            buildPanel(landscape = landscape)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        invalidateCachedServiceTheme()
        cachedScaledTouchSlopPx = runCatching { ViewConfiguration.get(this).scaledTouchSlop.toFloat() }
            .getOrDefault(cachedScaledTouchSlopPx)
        displayStateSync.onConfigurationChanged(
            refreshWithNewConfig = { captureDisplaySyncSnapshot(newConfig) },
            extraVisualChanged = {
                isDarkTheme() != lastPanelDark || abs(resources.displayMetrics.density - lastPanelDensity) > 0.01f
            },
        )
    }

    /** 设置界面改完之后调用：重建所有视图。 */
    override fun reload() {
        if (!this::prefs.isInitialized) return
        resetShortcutDrawing()
        prefRefreshCoalescer.clearPending()
        invalidateCachedServiceTheme()
        refreshHotPrefs()
        refreshScreenMetrics()
        syncAccessibilityEventSubscription()
        syncTorchCallbackSubscription()
        touchRingOverlay.remove()
        snapTargetOverlay.remove()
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

    override fun previewDivider(page: Int, layout: CustomLayoutConfig) {
        if (cleanedUp || !::prefs.isInitialized || page != activePage || !isFullPanelVisible()) return
        val root = panel as? FrameLayout ?: return
        val window = panelParams ?: return
        val saved = prefs.activeCustomLayoutForPage(page) ?: return
        if (CustomEdge.ALL.any { saved.countOf(it) != layout.countOf(it) }) return
        // Changing weights alone keeps the outer window size and slot identities intact.
        layoutControlChildren(root, window.width, window.height, updateAppearance = false, previewLayout = layout)
    }

    /** 实时平滑更新触控板尺寸与边距（拖拽缩放键或滑动条时调用，绝不重建窗口，零闪烁）。 */
    override fun updatePanelGeometry() {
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
    override fun updatePanelAppearance() {
        if (!this::prefs.isInitialized) return
        val root = panel as? FrameLayout ?: return
        if (root === floatingBall.ballView) return
        val window = panelParams ?: return
        layoutControlChildren(root, window.width, window.height, updateAppearance = true)
    }

    private fun getAccentColor(dark: Boolean): Int {
        if (prefs.uiAccentColor == COLOR_DYNAMIC || (prefs.dynamicColor && prefs.uiAccentColor == 0)) {
            return resolveDynamicAccentColor(this, dark)
        }
        return resolveUiAccentColor(prefs.uiAccentColor, dark)
    }

    override fun updateBallColor() = floatingBall.updateColor()

    /** 实时平滑更新悬浮球尺寸、透明度与颜色（零闪烁、原地复用 Drawable 与 LayoutParams）。 */
    override fun updateBallAppearance() {
        if (panel === floatingBall.ballView) panelTransition.cancelEntrance()
        floatingBall.updateAppearance()
    }

    /** 实时平滑更新光标与抓手的大小、透明度与颜色（零闪烁）。 */
    override fun updateCursorAppearance(previewHand: Boolean) {
        if (!this::prefs.isInitialized) return
        val cv = cursorView ?: return
        val cp = cursorParams ?: return
        hotPrefs.refreshTwoFingerSize(prefs)
        cv.pointerOpacityPercent = prefs.cursorOpacityPercent
        cv.handOpacityPercent = prefs.dragHandOpacityPercent
        cv.pointerColor = prefs.cursorColor
        if (previewHand) {
            cv.previewHandBriefly()
        } else {
            cv.clearHandPreview()
        }
        if (syncCursorSizeForCurrentDensity()) {
            cp.x = cursorWindowOriginForHotspot(cursorX, cv.windowHotspotPx)
            cp.y = cursorWindowOriginForHotspot(cursorY, cv.windowHotspotPx)
            cursorCommitTracker.markDesynced()
            layoutBatcher.markCursorDirty()
            scheduleLayoutFlush()
        } else {
            gestureDispatch.refreshTwoFingerAppearance()
        }
    }

    private fun twoFingerHandSizePx(): Int =
        if (gestureDispatch.twoFinger != null) dp(hotPrefs.twoFingerHandSizeDp) else 0

    /** Reuse the existing window and let the caller batch its new origin and size. */
    private fun syncCursorSizeForCurrentDensity(): Boolean {
        if (!this::prefs.isInitialized) return false
        val cv = cursorView ?: return false
        val cp = cursorParams ?: return false
        val arrowSize = dp(prefs.cursorSizeDp.coerceIn(CURSOR_MIN_DP, CURSOR_MAX_DP))
        val handSize = dp(prefs.dragHandSizeDp.coerceIn(DRAG_HAND_MIN_DP, DRAG_HAND_MAX_DP))
        val oldInset = cv.windowInsetPx
        val oldHotspot = cv.windowHotspotPx
        val size = cv.fitCursor(arrowSize, handSize, twoFingerHandSizePx())
        if (oldInset == cv.windowInsetPx && oldHotspot == cv.windowHotspotPx && cp.width == size && cp.height == size) {
            return false
        }
        cp.width = size
        cp.height = size
        gestureDispatch.refreshTwoFingerAppearance()
        return true
    }

    /** 实时平滑更新点击特效颜色与开关（零闪烁），关闭时彻底移除悬浮窗释放显存，不在设置切换时触发屏幕预览。 */
    override fun updateTouchRingAppearance() {
        if (!this::prefs.isInitialized) return
        refreshHotPrefs()
        val accent = resolveTouchRingColor()
        snapTargetOverlay.updateAccent(accent)
        if (!hotPrefs.touchRingEnabled) {
            touchRingOverlay.remove()
            return
        }
        touchRingOverlay.updateAccent(accent)
    }

    override fun toggleMinimize() {
        panelDragDeform.commitActiveInteractionIfAny()
        refreshScreenMetrics()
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

    private fun resolveServiceDisplay(): Display? {
        val dm = getSystemService(DISPLAY_SERVICE) as? DisplayManager
        val contextDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { display }.getOrNull()
        } else {
            null
        }
        val displayId = contextDisplay?.displayId ?: Display.DEFAULT_DISPLAY
        return runCatching { dm?.getDisplay(displayId) }.getOrNull() ?: contextDisplay
    }

    private fun refreshScreenMetrics(config: Configuration? = null) {
        val fromConfigChange = config != null
        val conf = config ?: resources.configuration
        val serviceDisplay = resolveServiceDisplay()
        val previousRotation = screenDisplayRotation
        runCatching { serviceDisplay?.rotation }.getOrNull()?.let { screenDisplayRotation = it }
        var displayW = 0
        var displayH = 0
        if (serviceDisplay != null) {
            displaySizePoint.set(0, 0)
            @Suppress("DEPRECATION")
            if (runCatching { serviceDisplay.getRealSize(displaySizePoint) }.isSuccess) {
                displayW = displaySizePoint.x
                displayH = displaySizePoint.y
            }
        }
        val metricsW: Int
        val metricsH: Int
        if (::wm.isInitialized) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.maximumWindowMetrics.bounds
                metricsW = bounds.width()
                metricsH = bounds.height()
            } else {
                val dm = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(dm)
                metricsW = dm.widthPixels
                metricsH = dm.heightPixels
            }
        } else {
            val dm = resources.displayMetrics
            metricsW = dm.widthPixels
            metricsH = dm.heightPixels
        }
        val resolved = resolveDisplayMetrics(
            metricsWidth = metricsW,
            metricsHeight = metricsH,
            displayWidth = displayW,
            displayHeight = displayH,
            configOrientation = conf.orientation,
            fromConfigChange = fromConfigChange,
            trustWindowMetrics = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
        )
        if (resolved.width > 0 && resolved.height > 0) {
            // A half turn changes the physical coordinate system without swapping dimensions.
            val coordinatesChanged = shouldCancelDragForDisplayChange(
                prevWidth = screenW,
                prevHeight = screenH,
                prevRotation = previousRotation,
                newWidth = resolved.width,
                newHeight = resolved.height,
                newRotation = screenDisplayRotation,
            )
            if (coordinatesChanged && (gestureDispatch.dragging || gestureDispatch.twoFinger != null ||
                    touchpadGesture.hasLiveSwipe || gestureDispatch.singleSwipeBusy)
            ) {
                if (touchpadGesture.isFingerDown) cancelPadTouchState()
                if (gestureDispatch.dragging) gestureDispatch.cancelDrag()
                gestureDispatch.resetState(clearQueue = true)
            }
            screenW = resolved.width
            screenH = resolved.height
            screenLandscape = resolved.isLandscape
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
        if (config != null) {
            if (screenW > 0 && screenH > 0) {
                return resolveDisplayMetrics(
                    metricsWidth = screenW,
                    metricsHeight = screenH,
                    displayWidth = screenW,
                    displayHeight = screenH,
                    configOrientation = config.orientation,
                    fromConfigChange = true,
                    trustWindowMetrics = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
                ).isLandscape
            }
            return config.orientation == Configuration.ORIENTATION_LANDSCAPE
        }
        if (screenW > 0 && screenH > 0) {
            return screenLandscape
        }
        return resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    }

    private fun isDarkTheme(): Boolean {
        val sysDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return prefs.themeMode.resolvesToDark(sysDark)
    }

    private fun removeCursorWindow(immediate: Boolean = false) {
        layoutBatcher.clearCursorDirty()
        cursorCommitTracker.reset()
        cursorView?.resetDynamics()
        cursorView?.let { v ->
            if (::wm.isInitialized && (cursorAddedToWm || v.isAttachedToWindow)) {
                lastOwnOverlayWindowMutationMs = SystemClock.uptimeMillis()
                if (immediate) {
                    runCatching { wm.removeViewImmediate(v) }.onFailure { runCatching { wm.removeView(v) } }
                } else {
                    runCatching { wm.removeView(v) }
                }
            }
        }
        cursorAddedToWm = false
        cursorView = null
        cursorParams = null
    }

    private fun buildCursor(fromRecovery: Boolean = false): Boolean {
        if (cleanedUp || !::wm.isInitialized || !::prefs.isInitialized) return false
        if (!fromRecovery) {
            windowRecovery.onBeginAttempt(OverlayRecoveryTarget.CURSOR, fromRecovery = false)
        }
        removeCursorWindow(immediate = false)
        val arrowSize = dp(prefs.cursorSizeDp.coerceIn(CURSOR_MIN_DP, CURSOR_MAX_DP))
        val handSize = dp(prefs.dragHandSizeDp.coerceIn(DRAG_HAND_MIN_DP, DRAG_HAND_MAX_DP))
        val visibleNow = shouldShowCursorOverlay(prefs.minimized, isAutoHiddenInLandscape()) && isFullPanelVisible()
        val v = CursorArrowView(this).apply {
            pointerColor = prefs.cursorColor
            pointerOpacityPercent = prefs.cursorOpacityPercent
            handOpacityPercent = prefs.dragHandOpacityPercent
            dynamicsEnabled = hotPrefs.pressFeedback
            conservePower = powerThermal.isConservePower
            twoFingerState = gestureDispatch.twoFinger?.state
            setDragArmed(gestureDispatch.dragging, triggerPop = false)
            visibility = if (visibleNow) View.VISIBLE else View.GONE
        }
        val size = v.fitCursor(arrowSize, handSize, twoFingerHandSizePx())
        val lp = cursorOverlayParams(
            size, size,
            cursorWindowOriginForHotspot(cursorX, v.windowHotspotPx),
            cursorWindowOriginForHotspot(cursorY, v.windowHotspotPx),
        )
        if (runCatching { wm.addView(v, lp) }.isFailure) {
            cursorView = null
            cursorParams = null
            cursorAddedToWm = false
            cursorCommitTracker.reset()
            if (!fromRecovery) {
                windowRecovery.onFailure(OverlayRecoveryTarget.CURSOR)
            }
            return false
        }
        lastOwnOverlayWindowMutationMs = SystemClock.uptimeMillis()
        cursorView = v
        cursorParams = lp
        cursorAddedToWm = true
        gestureDispatch.refreshTwoFingerAppearance()
        cursorCommitTracker.onCommitted(lp.x, lp.y)
        if (!fromRecovery) {
            windowRecovery.onSucceeded(OverlayRecoveryTarget.CURSOR)
        }
        return true
    }

    private fun hideCursor() {
        touchRingOverlay.removeGuide()
        snapTargetOverlay.hide(immediate = true)
        cursorView?.resetDynamics()
        cursorView?.visibility = View.GONE
        cursorView?.releaseCachedBitmap()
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
        displayStateSync.onPanelRebuildStarted()
        lastPanelScreenW = screenW
        lastPanelScreenH = screenH
        lastPanelLandscape = landscape
        lastPanelDisplayRotation = screenDisplayRotation
        lastPanelDark = isDarkTheme()
        lastPanelDensity = resources.displayMetrics.density
        radialMenu.dismiss(immediate = true)
        // 展开/收起（含手动切换与软键盘自动收起还原）时做过渡动画：旧窗口先摘下来单独播放退场，再建新窗口播放入场。
        val outgoing = if (animate) panelTransition.detachPanelForTransition() else null
        removePanel(dismissDialog = dismissDialog)
        prefRefreshHandler.post { assist?.refresh() }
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
        var reusedExistingCursor = false
        if (prefs.minimized) {
            // 最小化悬浮球态不需要光标：切为 GONE 释放窗口 Surface 并安全丢弃预渲染位图引用
            touchpadGesture.resetPointerTrackers()
            hideCursor()
            windowRecovery.cancel(OverlayRecoveryTarget.CURSOR)
            val attachResult = floatingBall.attachMiniDot(
                enteringWithTransition = panelTransition.enteringWithTransition,
                landscape = landscape,
            )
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
            val panelAttached = addFullPanel(landscape = landscape)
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
                cursorView?.windowHotspotPx?.let { hotspot ->
                    cursorParams?.x = cursorWindowOriginForHotspot(cursorX, hotspot)
                    cursorParams?.y = cursorWindowOriginForHotspot(cursorY, hotspot)
                }
                reusedExistingCursor = true
            } else if (!windowRecovery.isPending(OverlayRecoveryTarget.CURSOR)) {
                if (buildCursor(fromRecovery = false)) {
                    updateCursor(immediate = true)
                }
            }
        }
        syncAccessibilityEventSubscription()
        panelTransition.enteringWithTransition = false
        if (isFullPanelVisible() && (reusedExistingCursor || (!dismissDialog && activeDialog?.isShowing == true))) {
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
        assist?.suspend()
        resetShortcutDrawing()
        // 面板收起 / 重建 / 配置变更：键位页回到第 1 页并清理延迟回首页回调
        resetButtonPageState()
        panelTransition.cancelEntrance(settle = false)
        panelDragDeform.onPanelRemoved()
        ballHintPill.remove(immediate = immediate)
        if (dismissDialog) {
            dismissActiveDialog(allowResumeAutoReturn = false)
            radialMenu.dismiss(immediate = immediate)
        }
        layoutBatcher.clearPanelDirty()
        touchpadBg.cancelPendingUpsample()
        activePresses.cancelAll()
        padArea?.let {
            PressFeedback.cancel(it)
            it.animate().cancel()
        }
        actionViews.forEach { retireActionButtonViewState(it) }
        if (gestureDispatch.twoFinger != null) gestureDispatch.resetState(clearQueue = true)
        touchpadGesture.onPanelRemoved()
        syncAssistBlocked()
        // Keep the logical lock across rebuilds. Its guide can be recreated
        // from the saved trail on the next movement.
        touchRingOverlay.removeGuide()
        panel?.let { v ->
            (v as? PanelWindowLayout)?.onWindowConfigChanged = null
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

    private fun panelLayoutParams(w: Int, h: Int, landscape: Boolean = isLandscape()): WindowManager.LayoutParams {
        val lp = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        )
        @SuppressLint("RtlHardcoded")
        val topLeft = Gravity.TOP or Gravity.LEFT
        lp.gravity = topLeft
        // 关掉系统默认的窗口进出动画：它会给被移除的窗口拍一帧快照再淡出，
        // 和我们自己的缩放动画叠在一起就是「残影」。
        lp.windowAnimations = 0
        applyCutoutMode(lp)
        val position = prefs.resolvePadPosition(landscape, w, h, screenW, screenH)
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
    private fun addFullPanel(landscape: Boolean = isLandscape()): Boolean {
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
            onWindowConfigChanged = { onOverlayWindowConfigurationChanged() }
            contentDescription = getString(R.string.control_surface_content_description)
        }

        val pad = TouchpadSurfaceView(this).apply {
            contentDescription = getString(R.string.touchpad_content_description)
            cameraDistance = 1400f * resources.displayMetrics.density
            isHapticFeedbackEnabled = false
            conservePower = powerThermal.isConservePower
            setOnTouchListener { v, e ->
                // A retiring window can still receive the tail of its old input stream.
                if (v !== padArea || powerThermal.isScreenOff || cleanedUp) return@setOnTouchListener true
                // A 180 degree turn may not send a new orientation configuration.
                if ((e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_POINTER_UP) &&
                    (gestureDispatch.twoFinger != null || touchpadGesture.hasLiveSwipe) &&
                    attachedPanelWindowRotation() != screenDisplayRotation
                ) {
                    syncScreenBoundsIfChanged(rebuildNow = false)
                }
                if (e.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                if (!handleShortcutTouch(e)) touchpadInput.handleTouch(e, touchpadGesture)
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
            !canFinishDragLock(pages, hotPrefs.padDragLockGestureEnabled, activePage)
        ) {
            gestureDispatch.cancelDrag()
        }

        val lp = panelLayoutParams(widthPx, heightPx, landscape = landscape)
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
            root.onWindowConfigChanged = null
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
        val grid = fitControlGrid(
            widthPx, screenH, density, spacingPx(), prefs.buttonCount, prefs.activeCustomLayouts(),
        )
        val extra = dp(extraDp.coerceIn(0, panelExtraHeightLimitDp(screenW, screenH, density)))
        return (grid.minHeight + extra).coerceAtMost(if (screenH > 0) screenH else grid.minHeight)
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
        previewLayout: CustomLayoutConfig? = null,
        scheduleRegion: Boolean = true,
    ) {
        val density = resources.displayMetrics.density
        val page = activePage.coerceIn(0, prefs.buttonPageCount - 1)
        val buttons = currentPageButtons()
        val configs = prefs.activeCustomLayouts()
        val customConfig = previewLayout ?: configs.getOrNull(page)
        val spacing = spacingPx()
        val count = prefs.buttonCount
        val grid = fitControlGrid(width, height, density, spacing, count, configs)
        val layout = computeControlLayoutFor(
            width, height, density, spacing, count, customConfig, buttons, grid.metrics,
        )
        padControlRect = layout.pad
        padCornerRadius = layout.button * 0.42f

        padArea?.let { buttonRenderer.applyRectParams(it, layout.pad) }

        val dark = precomputedDark ?: isDarkTheme()
        val p = if (updateAppearance) (precomputedPalette ?: palette(dark)) else null
        val padPalette = if (updatePadAppearance) (p ?: precomputedPalette ?: palette(dark)) else null

        (padArea as? TouchpadSurfaceView)?.apply {
            cornerRadiusPx = padCornerRadius
            pageCount = prefs.buttonPageCount
            activePage = this@TouchpadService.activePage
            if (padPalette != null) {
                val accent = getAccentColor(dark)
                pageIndicatorColor = accent
                shortcutStrokeColor = accent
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

        buttonRenderer.layout(
            layout, actionViews, actionSlots, buttons, density,
            style = p?.let { buttonStyle(it, dark, buttons) },
        )
        root.requestLayout()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val shaped = prefs.customLayoutEnabled || PadAction.NONE in buttons
            val changed = pinholeRegion.updateContentRects { out ->
                if (shaped) collectPanelContentRects(out, layout, width, height, (spacing + 1) / 2) else 0
            }
            if (scheduleRegion && changed) scheduleTouchableRegionUpdate()
        }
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

    /** 按当前槽位动作创建对应按键子视图；「无」返回 null（留空，不会让后面的按钮挪位）。 */
    private fun createSlotButton(slot: Int, action: PadAction): View? {
        val view = when (action) {
            PadAction.NONE -> return null
            PadAction.MOVE_PANEL -> makeHandle(
                iconRes = action.iconRes,
                onRetire = { v -> panelDragDeform.cancelActiveMove(v) },
            ) { v, e -> panelDragDeform.handleMoveTouch(v, e) }
                .also { it.contentDescription = getString(R.string.act_move_panel) }
            PadAction.RESIZE_PANEL -> makeHandle(
                iconRes = action.iconRes,
                onRetire = { v -> panelDragDeform.cancelActiveResize(v) },
            ) { v, e -> panelDragDeform.handleResizeTouch(v, e) }
                .also { it.contentDescription = getString(R.string.act_resize_panel) }
            else -> makeActionButton(slot, action)
        }
        view.tag = action
        return view
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun makeHandle(
        iconRes: Int,
        onRetire: (View) -> Unit,
        onTouch: (View, MotionEvent) -> Boolean,
    ): View =
        ImageView(this).apply {
            cameraDistance = 1400f * resources.displayMetrics.density
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.FIT_CENTER
            isClickable = true
            isHapticFeedbackEnabled = false
            setTag(R.id.tag_action_button_retire, Runnable { onRetire(this) })
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    onRetire(v)
                }
            })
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
                val handled = onTouch(v, e)
                if (e.actionMasked == MotionEvent.ACTION_POINTER_UP &&
                    !panelDragDeform.isMovingPanel && !panelDragDeform.isResizingPanel
                ) {
                    v.isPressed = false
                }
                handled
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

                override val presses = activePresses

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
            onZoomHold = if (action.isZoom) { canContinue ->
                haptic(button)
                gestureDispatch.pinchAtCursor(action == PadAction.ZOOM_IN) {
                    if (canContinue()) {
                        onPanelButtonActionPerformed(action)
                        true
                    } else false
                }
            } else null,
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
            // 首次注入会给按键发送 CANCEL，此后由系统的双指续接结果判断是否松手。
            if (action.isZoom && engine.longPressFired && event.actionMasked == MotionEvent.ACTION_CANCEL &&
                gestureDispatch.isDispatching && !gestureDispatch.hasPendingPassThrough
            ) {
                engine.onZoomInjectionCancel()
                return@setOnTouchListener true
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
                    // 翻页淡入尚未完成时，将缩放交给按压弹簧。
                    if (v.alpha < 1f) {
                        v.animate().cancel()
                        v.alpha = 1f
                        v.scaleX = 1f
                        v.scaleY = 1f
                    }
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
                    if (isPointerUpCanceled(event)) {
                        engine.onTouchCancel()
                    } else {
                        engine.onTouchUp(eventRawX(event, actionIndex), eventRawY(event, actionIndex))
                    }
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
        if (prefs.buttonPageCount <= 1 || gestureDispatch.activeMode != null) return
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
        if (deferIfTouching && (panelDragDeform.isMovingPanel || panelDragDeform.isResizingPanel || activePresses.size > 0 || touchpadGesture.isFingerDown)) {
            schedulePageAutoReturn()
            return
        }
        if (!canSwitchToPage(0)) return
        activePage = 0
        (panel as? FrameLayout)?.let { refreshPageButtons(it, animate = true) }
    }

    private fun checkTwoFingerExit(pages: List<List<PadAction>>) {
        val mode = gestureDispatch.activeMode?.takeIf { it.isTwoFinger } ?: return
        if (!canExitPadMode(pages, activePage, mode)) {
            if (touchpadGesture.isFingerDown) cancelPadTouchState()
            gestureDispatch.exitTwoFinger()
        }
    }

    private fun canSwitchToPage(target: Int): Boolean {
        if (!gestureDispatch.dragging || canFinishDragLock(prefs.buttonPages(), hotPrefs.padDragLockGestureEnabled, target)) {
            return true
        }
        hapticReject()
        toast(getString(R.string.drag_exit_unreachable))
        return false
    }

    private fun switchToNextButtonPage() {
        val root = panel as? FrameLayout ?: return
        if (!isFullPanelVisible()) return
        if (panelDragDeform.isMovingPanel || panelDragDeform.isResizingPanel) return
        cancelPageAutoReturn()
        val pageCount = prefs.buttonPageCount
        if (pageCount <= 1) return
        val target = nextButtonPage(activePage, pageCount)
        if (!canSwitchToPage(target)) return
        activePage = target
        refreshPageButtons(root, animate = true)
    }

    /** 设置页切换编辑页签时联动预览对应页（仅当完整面板展开且在多页模式下原地切换）。 */
    fun previewButtonPage(page: Int, animate: Boolean = true) {
        if (!this::prefs.isInitialized) return
        val root = panel as? FrameLayout ?: return
        if (!isFullPanelVisible()) return
        if (panelDragDeform.isMovingPanel || panelDragDeform.isResizingPanel) return
        val pageCount = prefs.buttonPageCount
        if (pageCount <= 1) return
        val target = page.coerceIn(0, pageCount - 1)
        cancelPageAutoReturn()
        if (activePage == target || !canSwitchToPage(target)) return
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
            twoFingerActive = gestureDispatch.twoFinger != null,
        )
        if (actionPickerSession.interceptAutoReturn(policy)) {
            cancelPageAutoReturn()
            return
        }
        when (policy) {
            PageReturnPolicy.NONE -> Unit
            PageReturnPolicy.IMMEDIATE -> returnToFirstButtonPage(deferIfTouching = true)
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
        checkTwoFingerExit(pages)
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
    private fun collectPanelContentRects(
        out: IntArray,
        layout: ControlLayout,
        panelW: Int,
        panelH: Int,
        inflate: Int,
    ): Int {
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
                    checkTwoFingerExit(updatedPages)
                    if (gestureDispatch.dragging && !canFinishDragLock(updatedPages, hotPrefs.padDragLockGestureEnabled, activePage)) {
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
            cv.preserveCacheAcrossNextDetach = true
            try {
                if (cursorAddedToWm || cv.isAttachedToWindow) {
                    lastOwnOverlayWindowMutationMs = SystemClock.uptimeMillis()
                    runCatching { wm.removeViewImmediate(cv) }.onFailure { runCatching { wm.removeView(cv) } }
                    cursorAddedToWm = false
                }
                if (runCatching { wm.addView(cv, cp) }.isFailure) {
                    cv.preserveCacheAcrossNextDetach = false
                    cv.releaseCachedBitmap(recycle = true)
                    cursorView = null
                    cursorParams = null
                    cursorAddedToWm = false
                    cursorCommitTracker.reset()
                    windowRecovery.onFailure(OverlayRecoveryTarget.CURSOR)
                } else {
                    lastOwnOverlayWindowMutationMs = SystemClock.uptimeMillis()
                    cursorAddedToWm = true
                    cursorCommitTracker.onCommitted(cp.x, cp.y)
                    windowRecovery.onSucceeded(OverlayRecoveryTarget.CURSOR)
                }
            } finally {
                cv.preserveCacheAcrossNextDetach = false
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

    private fun resetShortcutDrawing() {
        shortcutDrawing = false
        shortcutConsumingCanceledStream = false
        shortcutFromTwoFinger = false
        shortcutPointerId = TouchpadGestureEngine.INVALID_POINTER_ID
        shortcutCandidatePointerId = TouchpadGestureEngine.INVALID_POINTER_ID
        shortcutSecondPointerId = TouchpadGestureEngine.INVALID_POINTER_ID
        shortcutPoints.clear()
        (padArea as? TouchpadSurfaceView)?.clearShortcutOverlay()
    }

    private fun abortShortcutTouchAndConsumeStream(event: MotionEvent) {
        resetShortcutDrawing()
        if (event.pointerCount > 1) {
            shortcutConsumingCanceledStream = true
        } else {
            flushPendingBoundsRebuild()
        }
    }

    private fun canDrawShortcut() = assist?.enabled("gestures") == true &&
        !landscapeAutoHidden &&
        gestureDispatch.activeMode == null &&
        !touchpadGesture.hasLiveSwipe &&
        !touchpadGesture.isCustomSwipeArmed &&
        !gestureDispatch.isPassThroughActive

    private fun appendShortcutPoint(surface: TouchpadSurfaceView?, x: Float, y: Float) {
        if (shortcutPoints.size >= 2048 || !x.isFinite() || !y.isFinite()) return
        shortcutPoints.add(x to y)
        surface?.appendShortcutTrail(x, y)
    }

    private fun appendShortcutHistoricalAndCurrent(
        event: MotionEvent,
        pointerIndex: Int,
        surface: TouchpadSurfaceView?,
    ) {
        if (event.actionMasked == MotionEvent.ACTION_MOVE) {
            val historySize = event.historySize
            for (h in 0 until historySize) {
                appendShortcutPoint(surface, event.getHistoricalX(pointerIndex, h), event.getHistoricalY(pointerIndex, h))
            }
        }
        appendShortcutPoint(surface, event.getX(pointerIndex), event.getY(pointerIndex))
    }

    private fun handleShortcutTouch(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (shortcutConsumingCanceledStream) {
            if (action == MotionEvent.ACTION_DOWN) {
                shortcutConsumingCanceledStream = false
            } else {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    shortcutConsumingCanceledStream = false
                    flushPendingBoundsRebuild()
                }
                return true
            }
        }
        if (!canDrawShortcut()) {
            if (shortcutDrawing) resetShortcutDrawing()
            return false
        }
        val surface = padArea as? TouchpadSurfaceView
        if (!shortcutDrawing) {
            if (!prefs.gestureTwoFingerEntryEnabled ||
                action != MotionEvent.ACTION_POINTER_DOWN ||
                event.pointerCount != 2 || !touchpadGesture.isFingerDown
            ) return false
            val firstId = touchpadGesture.activePointerId
            val secondId = event.getPointerId(event.actionIndex)
            val firstIdx = event.findPointerIndex(firstId)
            val secondIdx = event.findPointerIndex(secondId)
            if (firstIdx < 0 || secondIdx < 0) return false
            cancelPadTouchState()
            shortcutDrawing = true
            shortcutFromTwoFinger = true
            shortcutPointerId = TouchpadGestureEngine.INVALID_POINTER_ID
            shortcutCandidatePointerId = firstId
            shortcutSecondPointerId = secondId
            shortcutFirstStartX = event.getX(firstIdx)
            shortcutFirstStartY = event.getY(firstIdx)
            shortcutSecondStartX = event.getX(secondIdx)
            shortcutSecondStartY = event.getY(secondIdx)
            shortcutPoints.clear()
            surface?.setShortcutArmed(true)
            hapticLatch()
            return true
        }

        if (action == MotionEvent.ACTION_DOWN) {
            shortcutFromTwoFinger = false
            shortcutPointerId = event.getPointerId(0)
            shortcutCandidatePointerId = TouchpadGestureEngine.INVALID_POINTER_ID
            shortcutSecondPointerId = TouchpadGestureEngine.INVALID_POINTER_ID
            shortcutPoints.clear()
            val x = event.getX(0)
            val y = event.getY(0)
            if (x.isFinite() && y.isFinite()) {
                shortcutPoints.add(x to y)
                surface?.beginShortcutTrail(x, y)
            }
            return true
        }

        if (action == MotionEvent.ACTION_CANCEL) {
            resetShortcutDrawing()
            flushPendingBoundsRebuild()
            return true
        }

        if (shortcutFromTwoFinger && shortcutPointerId == TouchpadGestureEngine.INVALID_POINTER_ID) {
            val pickSlop = dp(6).toFloat()
            if (action == MotionEvent.ACTION_POINTER_UP) {
                val liftedId = event.getPointerId(event.actionIndex)
                if (liftedId == shortcutCandidatePointerId || liftedId == shortcutSecondPointerId) {
                    if (isPointerUpCanceled(event)) {
                        abortShortcutTouchAndConsumeStream(event)
                        return true
                    }
                    val liftedFirst = liftedId == shortcutCandidatePointerId
                    val remainingId = if (liftedFirst) shortcutSecondPointerId else shortcutCandidatePointerId
                    val startX = if (liftedFirst) shortcutSecondStartX else shortcutFirstStartX
                    val startY = if (liftedFirst) shortcutSecondStartY else shortcutFirstStartY
                    if (liftedFirst) {
                        shortcutCandidatePointerId = TouchpadGestureEngine.INVALID_POINTER_ID
                    } else {
                        shortcutSecondPointerId = TouchpadGestureEngine.INVALID_POINTER_ID
                    }
                    val remIdx = event.findPointerIndex(remainingId)
                    if (remIdx >= 0) {
                        shortcutPointerId = remainingId
                        shortcutPoints.add(startX to startY)
                        surface?.beginShortcutTrail(startX, startY)
                        appendShortcutPoint(surface, event.getX(remIdx), event.getY(remIdx))
                    }
                }
            } else if (action == MotionEvent.ACTION_MOVE) {
                val i1 = event.findPointerIndex(shortcutCandidatePointerId)
                val i2 = event.findPointerIndex(shortcutSecondPointerId)
                val d1 = if (i1 >= 0) hypot(event.getX(i1) - shortcutFirstStartX, event.getY(i1) - shortcutFirstStartY) else 0f
                val d2 = if (i2 >= 0) hypot(event.getX(i2) - shortcutSecondStartX, event.getY(i2) - shortcutSecondStartY) else 0f
                if (maxOf(d1, d2) >= pickSlop) {
                    val chooseSecond = d2 > d1 && i2 >= 0
                    val chosenId = if (chooseSecond) shortcutSecondPointerId else shortcutCandidatePointerId
                    val chosenIdx = if (chooseSecond) i2 else i1
                    val startX = if (chooseSecond) shortcutSecondStartX else shortcutFirstStartX
                    val startY = if (chooseSecond) shortcutSecondStartY else shortcutFirstStartY
                    if (chosenIdx >= 0) {
                        shortcutPointerId = chosenId
                        shortcutPoints.add(startX to startY)
                        surface?.beginShortcutTrail(startX, startY)
                        appendShortcutHistoricalAndCurrent(event, chosenIdx, surface)
                    }
                }
            }
        } else {
            if (action == MotionEvent.ACTION_POINTER_UP) {
                val liftedId = event.getPointerId(event.actionIndex)
                val isTwoFingerEntryPointer = shortcutFromTwoFinger &&
                    (liftedId == shortcutCandidatePointerId || liftedId == shortcutSecondPointerId)
                if (isPointerUpCanceled(event) && (liftedId == shortcutPointerId || isTwoFingerEntryPointer)) {
                    abortShortcutTouchAndConsumeStream(event)
                    return true
                }
                if (liftedId == shortcutCandidatePointerId) {
                    shortcutCandidatePointerId = TouchpadGestureEngine.INVALID_POINTER_ID
                } else if (liftedId == shortcutSecondPointerId) {
                    shortcutSecondPointerId = TouchpadGestureEngine.INVALID_POINTER_ID
                }
            }
            val index = event.findPointerIndex(shortcutPointerId)
            if (index >= 0) {
                appendShortcutHistoricalAndCurrent(event, index, surface)
            }
        }

        if (action == MotionEvent.ACTION_UP) {
            if (isPointerUpCanceled(event)) {
                resetShortcutDrawing()
                flushPendingBoundsRebuild()
                return true
            }
            val minStrokePx = dp(16).toFloat()
            val lengthPx = GesturePaths.pathLength(shortcutPoints)
            if (shortcutFromTwoFinger && lengthPx < minStrokePx) {
                shortcutFromTwoFinger = false
                shortcutPointerId = TouchpadGestureEngine.INVALID_POINTER_ID
                shortcutCandidatePointerId = TouchpadGestureEngine.INVALID_POINTER_ID
                shortcutSecondPointerId = TouchpadGestureEngine.INVALID_POINTER_ID
                shortcutPoints.clear()
                surface?.clearShortcutOverlay()
                surface?.setShortcutArmed(true)
                toast(getString(R.string.assist_draw_prompt))
                flushPendingBoundsRebuild()
                return true
            }
            val hasTemplates = GestureShortcuts.hasTemplates(this)
            val boundAction = if (lengthPx >= minStrokePx && hasTemplates) {
                GestureShortcuts.matchBound(this, shortcutPoints, prefs)?.let { prefs.gestureAction(it) }
            } else null
            resetShortcutDrawing()
            when {
                boundAction != null -> assist?.execute(boundAction)
                lengthPx < minStrokePx -> Unit
                !hasTemplates -> {
                    hapticReject()
                    toast(getString(R.string.assist_no_gestures))
                }
                else -> {
                    hapticReject()
                    toast(getString(R.string.assist_gesture_no_match))
                }
            }
            flushPendingBoundsRebuild()
        }
        return true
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

    private fun clickAtCursor() {
        if (ActionPicker.clickAt(activeDialog, cursorX, cursorY)) {
            cursorView?.triggerClickPeck()
            touchRingOverlay.show(cursorX, cursorY, TAP_STROKE_DURATION_MS)
            return
        }
        val click = assist?.resolveClickPoint(cursorX, cursorY)
        val tapX = click?.x ?: cursorX
        val tapY = click?.y ?: cursorY
        if (click?.snappedTarget != null) {
            snapTargetOverlay.pulseClick()
        }
        gestureDispatch.tapAt(tapX, tapY)
    }

    private fun tapOrDouble() {
        // The first tap has already been dispatched on release. Dispatching two
        // more gestures for the second release would turn a double tap into
        // three taps.
        clickAtCursor()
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
            isShortcutStrokeActive ||
            activePresses.size > 0 ||
            floatingBall.isTouchDown ||
            panelDragDeform.isMovingPanel ||
            panelDragDeform.isResizingPanel

    private fun handleEnterPassThrough() {
        // 切入穿透态瞬间主动取消当前活跃的按钮/触控板/悬浮球长按计时，防止被穿透吞掉抬手事件后延迟误弹 ActionPicker 或误触发长按
        resetShortcutDrawing()
        activePresses.cancelAll()
        touchpadGesture.onPassThroughEntered()
        snapTargetOverlay.hide(immediate = true)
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

    private fun buttonStyle(palette: TouchpadPalette, dark: Boolean, buttons: List<PadAction>) =
        PanelButtonStyle(
            palette, dark, prefs.opacityPercent,
            dragAccent = gestureDispatch.activeMode?.takeIf { it in buttons }?.let { getAccentColor(dark) },
            activeMode = gestureDispatch.activeMode,
        )

    private fun refreshDragButtons() {
        if (actionViews.isEmpty()) return
        val buttons = currentPageButtons()
        if (buttons.none { it.isPadMode }) return
        val dark = isDarkTheme()
        buttonRenderer.refreshDragButtons(
            actionViews, actionSlots, buttons, resources.displayMetrics.density,
            buttonStyle(palette(dark), dark, buttons),
        )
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
    override fun updateRadialMenuAppearance() {
        radialMenu.updateAppearance()
    }

    @Volatile
    internal var imeVisibleOverrideForTest: Boolean? = null

    private fun isImeVisible(): Boolean {
        imeQueryCountForTest++
        if (pendingImeTriggerOwnBoundsRecent) {
            imeQueryAfterOwnBoundsMutationCountForTest++
            pendingImeTriggerOwnBoundsRecent = false
        }
        if (pendingImeTriggerOwnWindowRecent) {
            imeQueryAfterOwnWindowMutationCountForTest++
            pendingImeTriggerOwnWindowRecent = false
        }
        imeVisibleOverrideForTest?.let { return it }
        return runCatching {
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
    }

    // ───────────────────────── 小工具 ─────────────────────────

    private fun updateCursor(immediate: Boolean = false) {
        val p = cursorParams ?: return
        val hotspot = cursorView?.windowHotspotPx ?: return
        val ox = cursorWindowOriginForHotspot(cursorX, hotspot)
        val oy = cursorWindowOriginForHotspot(cursorY, hotspot)
        if (!immediate && !cursorCommitTracker.needsUpdate(p.x, p.y, ox, oy)) return
        p.x = ox
        p.y = oy
        if (immediate) {
            layoutBatcher.clearCursorDirty()
            layoutBatcher.clearTouchableRegionDirty()
            cursorView?.let { v ->
                if (!updateCursorWindowLayoutOrRecover(v, p)) {
                    cursorCommitTracker.markDesynced()
                    layoutBatcher.markCursorDirty()
                    scheduleLayoutFlush()
                }
            }
            flushPanelTouchableRegionNow(force = true)
        } else {
            cursorCommitTracker.markDesynced()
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

    internal fun snapshotOverlayStateForTest(): ServiceOverlaySnapshotForTest {
        val currentPanel = panel
        val currentBall = floatingBall.ballView
        val currentCursor = cursorView
        val lp = panelParams
        return ServiceOverlaySnapshotForTest(
            isFullPanelVisible = isFullPanelVisible(),
            panelAttached = currentPanel?.isAttachedToWindow == true,
            floatingBallAttached = currentBall != null && currentPanel === currentBall && currentBall.isAttachedToWindow,
            cursorAttached = currentCursor?.isAttachedToWindow == true,
            cursorVisible = currentCursor?.visibility == View.VISIBLE,
            cursorX = cursorX,
            cursorY = cursorY,
            screenW = screenW,
            screenH = screenH,
            isLandscape = isLandscape(),
            activePage = activePage,
            panelX = lp?.x ?: -1,
            panelY = lp?.y ?: -1,
            panelW = currentPanel?.width?.takeIf { it > 0 } ?: (lp?.width ?: 0),
            panelH = currentPanel?.height?.takeIf { it > 0 } ?: (lp?.height ?: 0),
            ballX = floatingBall.anchorX,
            ballY = floatingBall.anchorY,
            radialOpen = radialMenu.isOpen,
            radialKind = radialMenu.activeKind,
            radialDragSession = radialMenu.isDragSession,
            radialOverlayAttached = radialMenu.overlayViewForTest?.isAttachedToWindow == true,
            rotationLockMode = rotationGuard.activeRotationLockMode,
            rotationGuardAttached = rotationGuard.hasGuardWindowForTest,
            landscapeAutoHidden = landscapeAutoHidden,
            dragging = gestureDispatch.dragging,
            activeMode = gestureDispatch.activeMode,
            twoFingerState = gestureDispatch.twoFinger?.state,
            passThroughActive = gestureDispatch.isPassThroughActive,
            padFingerDown = touchpadGesture.isFingerDown,
            gestureBusy = gestureDispatch.isBusy,
            screenOff = powerThermal.isScreenOff,
            rotation = screenDisplayRotation,
        )
    }

    internal var legacyLiveTimingForTest = false
    @Volatile internal var allowOwnPackageAssistScanForTest = false
    @Volatile internal var lastGestureDispatchNsForTest = 0L
        private set
    internal var cursorLayoutUpdateCountForTest = 0
        private set
    internal var assistedMoveObserverForTest: ((Float, Float) -> Unit)? = null
    internal val padHoldMsForTest get() = hotPrefs.longPressMs
    internal val pendingLiveSwipeForTest get() = gestureDispatch.singleSwipe?.pending ?: 0L
    internal val isConservePowerForTest get() = powerThermal.isConservePower
    internal val isThermalListenerRegisteredForTest get() = powerThermal.isThermalListenerRegisteredForTest
    internal val isTorchCallbackRegisteredForTest get() = torchController.isCallbackRegistered
    internal val isTouchpadBgBitmapLoadedForTest get() = touchpadBg.bitmap != null
    internal val isLayoutFlushScheduledForTest get() = layoutBatcher.isFlushScheduled()
    internal val isShortcutDrawingForTest get() = shortcutDrawing
    internal val isShortcutConsumingCanceledStreamForTest get() = shortcutConsumingCanceledStream
    internal val pinholeApplyCountForTest get() = pinholeRegion.applyCount
    internal fun padAreaForTest(): View? = padArea
    internal fun cursorViewForTest(): CursorArrowView? = cursorView
    internal fun touchRingViewForTest(): TouchRingView? = touchRingOverlay.viewForTest
    internal fun snapHighlightViewForTest(): SnapTargetHighlightView? = snapTargetOverlay.viewForTest
    internal fun snapHighlightRectForTest(): SnapRect? = snapTargetOverlay.currentTargetRectForTest
    internal fun isSnapEdgeCaptureForTest(): Boolean = snapTargetOverlay.isEdgeCaptureForTest
    internal fun snapTargetCountForTest(): Int = assist?.snapTargetCountForTest() ?: 0
    internal fun lastSnapSteerForTest(): Float = assist?.lastSnapSteerForTest() ?: 0f
    internal fun currentSnapConfigForTest(): AssistSnapConfig = assist?.currentSnapConfigForTest() ?: AssistSnapConfig.DEFAULT
    internal fun refreshAssistTargetsForTest() {
        assist?.invalidateTargets(immediate = true)
    }
    internal fun showTouchRingForTest(x: Float, y: Float, holdMs: Long = 0L) = touchRingOverlay.show(x, y, holdMs)
    internal fun panelViewForTest(): View? = panel
    internal fun floatingBallForTest(): View? = floatingBall.ballView
    internal fun radialOverlayViewForTest(): View? = radialMenu.overlayViewForTest
    internal fun radialHubViewForTest(): View? = radialMenu.hubViewForTest
    internal fun radialItemButtonViewsForTest(): List<View> = radialMenu.itemButtonViewsForTest
    internal fun radialActionsForTest(): List<PadAction> = radialMenu.activeActionsForTest
    internal fun activeDialogForTest(): AlertDialog? = activeDialog
    internal fun isImeVisibleForTest(): Boolean = isImeVisible()

    internal fun simulateScreenPowerForTest(screenOff: Boolean) {
        if (screenOff) {
            powerThermal.onScreenTurnedOff()
        } else {
            powerThermal.onScreenTurnedOn()
            powerThermal.onUserUnlocked()
        }
    }

    internal fun actionButtonViewForTest(action: PadAction): View? {
        val buttons = currentPageButtons()
        for (i in actionViews.indices) {
            val slot = actionSlots.getOrNull(i) ?: continue
            if (buttons.getOrNull(slot) == action) {
                return actionViews[i]
            }
        }
        return null
    }

    internal val anchorPinForTest get() = gestureDispatch.previewOverlay.pin
    internal val twoFingerGuideForTest get() = gestureDispatch.previewOverlay.guide

    internal fun moveCursorForTest(x: Float, y: Float) {
        assist?.cancelPendingSnap()
        cursorX = x.coerceIn(0f, (screenW - 1).coerceAtLeast(0).toFloat())
        cursorY = y.coerceIn(0f, (screenH - 1).coerceAtLeast(0).toFloat())
        updateCursor(immediate = true)
        scheduleTouchableRegionUpdate()
        flushPanelTouchableRegionNow(force = true)
        assist?.onMotion()
    }

    internal fun openRadialMenuForTest(dragSession: Boolean, kind: RadialMenuKind = RadialMenuKind.QUICK_TOOLS) {
        radialMenu.show(dragSession = dragSession, kind = kind)
    }

    internal fun dismissRadialMenuForTest(immediate: Boolean = false) {
        radialMenu.dismiss(immediate = immediate)
    }

    internal fun flushCoalescedTapsForTest(coords: FloatArray) {
        gestureDispatch.dispatchCoalescedTapsForTest(coords)
    }
}

internal data class ServiceOverlaySnapshotForTest(
    val isFullPanelVisible: Boolean,
    val panelAttached: Boolean,
    val floatingBallAttached: Boolean,
    val cursorAttached: Boolean,
    val cursorVisible: Boolean,
    val cursorX: Float,
    val cursorY: Float,
    val screenW: Int,
    val screenH: Int,
    val isLandscape: Boolean,
    val activePage: Int,
    val panelX: Int = -1,
    val panelY: Int = -1,
    val panelW: Int = 0,
    val panelH: Int = 0,
    val ballX: Int = -1,
    val ballY: Int = -1,
    val radialOpen: Boolean = false,
    val radialKind: RadialMenuKind? = null,
    val radialDragSession: Boolean = false,
    val radialOverlayAttached: Boolean = false,
    val rotationLockMode: ScreenRotationLockMode = ScreenRotationLockMode.SYSTEM,
    val rotationGuardAttached: Boolean = false,
    val landscapeAutoHidden: Boolean = false,
    val dragging: Boolean = false,
    val activeMode: PadAction? = null,
    val twoFingerState: TwoFingerState? = null,
    val passThroughActive: Boolean = false,
    val padFingerDown: Boolean = false,
    val gestureBusy: Boolean = false,
    val screenOff: Boolean = false,
    val rotation: Int = 0,
)
