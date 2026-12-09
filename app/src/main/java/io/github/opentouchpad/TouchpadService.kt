package io.github.opentouchpad

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Region
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.Choreographer
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.roundToInt

@TargetApi(Build.VERSION_CODES.TIRAMISU)
private object Api33TouchableRegion {
    fun apply(view: View, region: Region?): Boolean = runCatching {
        val sc = view.rootSurfaceControl ?: return false
        sc.setTouchableRegion(region)
        true
    }.getOrDefault(false)
}

@TargetApi(Build.VERSION_CODES.Q)
private object Api29ThermalMonitor {
    fun currentStatus(pm: PowerManager): Int =
        runCatching { pm.currentThermalStatus }.getOrDefault(0)

    fun moderateThreshold(): Int = PowerManager.THERMAL_STATUS_MODERATE

    fun createListener(onChanged: (Int) -> Unit): Any =
        PowerManager.OnThermalStatusChangedListener { status -> onChanged(status) }

    fun register(context: Context, pm: PowerManager, listener: Any): Boolean = runCatching {
        pm.addThermalStatusListener(
            context.mainExecutor,
            listener as PowerManager.OnThermalStatusChangedListener,
        )
        true
    }.getOrDefault(false)

    fun unregister(pm: PowerManager, listener: Any) {
        runCatching {
            pm.removeThermalStatusListener(listener as PowerManager.OnThermalStatusChangedListener)
        }
    }
}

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
        /** 反馈光环最大扩散半径（dp）：适配旋转光弧与四散三角粒子比例。 */
        private const val TOUCH_RING_RADIUS_DP = 16
        /** 点击特效视图空闲后自动释放悬浮窗的延迟（毫秒），避免长驻空闲 Surface 占用内存。 */
        private const val TOUCH_RING_IDLE_REMOVE_DELAY_MS = 10_000L
        /** 穿透点击前等待 FLAG_NOT_TOUCHABLE 真正同步到系统 InputDispatcher 的安全延时（毫秒）。 */
        private const val OVERLAY_PASS_THROUGH_DELAY_MS = 50L
        /** 待派发非续接手势队列上限，防止极端连点造成积压。 */
        private const val MAX_GESTURE_QUEUE_SIZE = 8
        /** 面板收起/隐藏后延迟释放触控板自定义底图的防抖时长（避开 220ms 退场动画与快速反复切换）。 */
        private const val TOUCHPAD_BG_RELEASE_DELAY_MS = 4000L
        /** 滑块调整面板尺寸停止后按需升采样触控板底图的防抖时长。 */
        private const val TOUCHPAD_BG_UPSAMPLE_DEBOUNCE_MS = 200L
        /** 输入法窗口变更突发事件合并防抖时长，消除动画逐帧 CHANGE_BOUNDS 引发的重复 getWindows() IPC。 */
        private const val IME_WINDOW_EVENT_DEBOUNCE_MS = 50L
        /** 亮屏恢复无障碍交互窗口订阅后的同步校验延迟，等待 AccessibilityManagerService 刷新窗口列表。 */
        private const val SCREEN_ON_IME_SYNC_DELAY_MS = 80L
        private const val BALL_RING_ALPHA_REST = 0x40
        private const val BALL_RING_ALPHA_STAGE1 = 0x78
        private const val BALL_RING_ALPHA_STAGE2 = 0x90
        private const val BALL_HINT_STAGE_SHORT = 0
        private const val BALL_HINT_STAGE_HEAVY = 1
        private const val BALL_HINT_STAGE_LONG = 2
        private const val BALL_HINT_STAGE_CANCELLED = 3

        private val LINEAR_INTERPOLATOR = LinearInterpolator()
        private val OVERSHOOT_125 = OvershootInterpolator(1.25f)
        private val OVERSHOOT_130 = OvershootInterpolator(1.3f)
        private val OVERSHOOT_135 = OvershootInterpolator(1.35f)
        private val OVERSHOOT_140 = OvershootInterpolator(1.4f)
        private val OVERSHOOT_160 = OvershootInterpolator(1.6f)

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

    // 热路径内存缓存：避免在 120–240Hz ACTION_MOVE 中反复读写 SharedPreferences / 磁盘 stat
    private var cachedSensitivity = 1.4f
    private var cachedPointerAccelEnabled = false
    private var cachedPointerAccelMinMul = POINTER_ACCEL_DEFAULT_MIN_MULTIPLIER
    private var cachedPointerAccelMaxMul = POINTER_ACCEL_DEFAULT_MAX_MULTIPLIER
    private var cachedPointerAccelThresholdDpPerSec = POINTER_ACCEL_DEFAULT_THRESHOLD_DP_PER_SEC
    private var cachedPressFeedback = true
    private var cachedTouchRingEnabled = true
    private var cachedPadEdgeDeadZoneDp = PAD_EDGE_DEAD_ZONE_DEFAULT_DP
    private var cachedLongPressMs = 600
    private var cachedHaptics = true
    private var cachedEdgeHaptics = true
    private var cachedHasTouchpadBg = false
    private var cachedScaledTouchSlopPx = 0f
    private var cachedFloatingBallSizeDp = 64
    private var cachedBallGesturesEnabled = true
    private var cachedBallDiagonalSwipesEnabled = false
    private var cachedBallSwipeTrackMode = BallSwipeTrackMode.MAGNETIC
    private var cachedBallSwipeSmartSectors = true
    private var cachedBallSwipeCardinalSectorDeg = BALL_CARDINAL_SECTOR_DEFAULT_DEG
    private var cachedBallGestureHintEnabled = true
    private var cachedBallActiveDirectionMask = BALL_CARDINAL_DIR_MASK
    private var cachedBallActionSingleTap = PadAction.BACK
    private var cachedBallActionDoubleTap = PadAction.MINIMIZE
    private var cachedBallActionHeavyPress = PadAction.NONE
    private var cachedBallHeavyPressMs = BALL_HEAVY_PRESS_DEFAULT_MS
    private var cachedBallActionLongPress = PadAction.MOVE_BALL
    private var cachedBallLongPressMs = BALL_LONG_PRESS_DEFAULT_MS
    private var cachedBallScheduledHeavyPressMs = 0L
    private var cachedBallScheduledLongPressMs = BALL_LONG_PRESS_DEFAULT_MS.toLong()
    private var cachedBallActionSwipeUp = PadAction.HOME
    private var cachedBallActionSwipeDown = PadAction.NOTIFICATIONS
    private var cachedBallActionSwipeLeft = PadAction.RECENTS
    private var cachedBallActionSwipeRight = PadAction.RECENTS
    private var cachedBallActionSwipeUpLeft = PadAction.NONE
    private var cachedBallActionSwipeUpRight = PadAction.NONE
    private var cachedBallActionSwipeDownLeft = PadAction.NONE
    private var cachedBallActionSwipeDownRight = PadAction.NONE
    private var cachedBallActionLongSwipeUp = PadAction.NONE
    private var cachedBallActionLongSwipeDown = PadAction.NONE
    private var cachedBallActionLongSwipeLeft = PadAction.NONE
    private var cachedBallActionLongSwipeRight = PadAction.NONE
    private var cachedBallActionLongSwipeUpLeft = PadAction.NONE
    private var cachedBallActionLongSwipeUpRight = PadAction.NONE
    private var cachedBallActionLongSwipeDownLeft = PadAction.NONE
    private var cachedBallActionLongSwipeDownRight = PadAction.NONE
    private var cachedBallLongSwipeMode = BallLongSwipeMode.HYBRID
    private var cachedBallLongSwipeHoldMsUp = BALL_LONG_SWIPE_HOLD_DEFAULT_MS
    private var cachedBallLongSwipeHoldMsDown = BALL_LONG_SWIPE_HOLD_DEFAULT_MS
    private var cachedBallLongSwipeHoldMsLeft = BALL_LONG_SWIPE_HOLD_DEFAULT_MS
    private var cachedBallLongSwipeHoldMsRight = BALL_LONG_SWIPE_HOLD_DEFAULT_MS
    private var cachedBallLongSwipeHoldMsUpLeft = BALL_LONG_SWIPE_HOLD_DEFAULT_MS
    private var cachedBallLongSwipeHoldMsUpRight = BALL_LONG_SWIPE_HOLD_DEFAULT_MS
    private var cachedBallLongSwipeHoldMsDownLeft = BALL_LONG_SWIPE_HOLD_DEFAULT_MS
    private var cachedBallLongSwipeHoldMsDownRight = BALL_LONG_SWIPE_HOLD_DEFAULT_MS
    private var cachedBallLongSwipeDistanceDpUp = BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
    private var cachedBallLongSwipeDistanceDpDown = BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
    private var cachedBallLongSwipeDistanceDpLeft = BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
    private var cachedBallLongSwipeDistanceDpRight = BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
    private var cachedBallLongSwipeDistanceDpUpLeft = BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
    private var cachedBallLongSwipeDistanceDpUpRight = BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
    private var cachedBallLongSwipeDistanceDpDownLeft = BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
    private var cachedBallLongSwipeDistanceDpDownRight = BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
    private var cachedBallLongSwipeRepeatUp = false
    private var cachedBallLongSwipeRepeatDown = false
    private var cachedBallLongSwipeRepeatLeft = false
    private var cachedBallLongSwipeRepeatRight = false
    private var cachedBallLongSwipeRepeatUpLeft = false
    private var cachedBallLongSwipeRepeatUpRight = false
    private var cachedBallLongSwipeRepeatDownLeft = false
    private var cachedBallLongSwipeRepeatDownRight = false
    private var cachedBallLongSwipeRepeatIntervalMs = BALL_LONG_SWIPE_REPEAT_INTERVAL_DEFAULT_MS
    private var cachedBallRadialInteractionMode = BallRadialInteractionMode.HYBRID
    private var cachedBallRadialRadiusDp = BALL_RADIAL_RADIUS_DEFAULT_DP
    private var cachedBallRadialColor = 0
    private var cachedBallRadialOpacityPercent = BALL_RADIAL_OPACITY_DEFAULT_PERCENT
    private var cachedBallRadialShowLabels = true
    private var cachedBallRadialKeepOpenRepeatable = true
    private var cachedBallRadialSlotActions: List<PadAction> =
        BALL_RADIAL_DEFAULT_SLOTS.take(BALL_RADIAL_SLOT_DEFAULT_COUNT)

    // VSync 合并提交 WindowManager.updateViewLayout，消除 240Hz/360Hz 触控下的冗余 Binder IPC 风暴
    private var pendingCursorLayout = false
    private var pendingRingLayout = false
    private var pendingPanelLayout = false
    private var pendingHintPillLayout = false
    private var pendingTouchableRegionUpdate = false
    private var pendingBallHubPull = false
    private var pendingBallHubPullX = 0f
    private var pendingBallHubPullY = 0f
    private var layoutFlushScheduled = false

    private val layoutFlushCallback = Choreographer.FrameCallback {
        layoutFlushScheduled = false
        flushPendingLayoutsNow()
    }

    private val prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!this::prefs.isInitialized) return@OnSharedPreferenceChangeListener
        refreshHotPrefKey(key)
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

    private var isScreenOff = false
    private var currentThermalStatus: Int = 0
    private var currentPowerThermalMode: PowerThermalMode = PowerThermalMode.NORMAL
    private var thermalListenerRegistered: Boolean = false
    private var thermalStatusListener: Any? = null
    private val debouncedKeyboardMinimizeRunnable = Runnable {
        syncKeyboardMinimize()
    }

    private var screenStateReceiverRegistered = false
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> onScreenTurnedOff()
                Intent.ACTION_SCREEN_ON -> onScreenTurnedOn()
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> refreshPowerThermalMode()
            }
        }
    }

    private fun applyPowerThermalMode() {
        val conserve = currentPowerThermalMode == PowerThermalMode.CONSERVE
        (padArea as? TouchpadSurfaceView)?.conservePower = conserve
        touchRing?.conservePower = conserve
        (cursorView as? CursorArrowView)?.conservePower = conserve
    }

    private fun updatePowerThermalModeFromState(isPowerSaveMode: Boolean, thermalStatus: Int) {
        val moderateThreshold = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Api29ThermalMonitor.moderateThreshold()
        } else {
            2
        }
        val nextMode = resolvePowerThermalMode(isPowerSaveMode, thermalStatus, moderateThreshold)
        if (nextMode != currentPowerThermalMode) {
            currentPowerThermalMode = nextMode
            applyPowerThermalMode()
        }
    }

    private fun refreshPowerThermalMode() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val powerSave = pm?.isPowerSaveMode == true
        currentThermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null) {
            Api29ThermalMonitor.currentStatus(pm)
        } else {
            0
        }
        updatePowerThermalModeFromState(powerSave, currentThermalStatus)
    }

    private fun registerThermalListenerIfNeeded() {
        if (cleanedUp || isScreenOff || thermalListenerRegistered) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val listener = thermalStatusListener ?: Api29ThermalMonitor.createListener { status ->
            if (cleanedUp || isScreenOff) return@createListener
            currentThermalStatus = status
            val powerSave = (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode == true
            updatePowerThermalModeFromState(powerSave, status)
        }.also { thermalStatusListener = it }
        if (Api29ThermalMonitor.register(this, pm, listener)) {
            thermalListenerRegistered = true
        }
    }

    private fun unregisterThermalListenerIfNeeded() {
        if (!thermalListenerRegistered) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            val listener = thermalStatusListener
            if (pm != null && listener != null) {
                Api29ThermalMonitor.unregister(pm, listener)
            }
        }
        thermalListenerRegistered = false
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
            syncKeyboardMinimize()
        } else if (pendingKeyboardMinimizeSync) {
            pendingKeyboardMinimizeSync = false
            syncKeyboardMinimize()
        }
    }

    private fun shouldDeferRebuildNow(): Boolean = shouldDeferPanelRebuild(
        padFingerDown = padFingerDown,
        movingPanel = movingPanel || panelGlideActive,
        resizingPanel = resizingPanel,
        isDraggingBall = isDraggingBall,
        ballTouchDown = ballTouchDown,
        isWaitingForBallDoubleTap = isWaitingForBallDoubleTap,
        actionButtonDownCount = actionButtonDownCount,
        isDispatchingGesture = isDispatching || pendingPassThroughDispatchRunnable != null,
        isPassThroughActive = isPassThroughActive,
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
    private var touchRingNeedsRaise = false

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

    private var isPassThroughActive = false
    private var panel: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var padArea: View? = null
    private var padControlRect = ControlRect(0, 0, 0, 0)
    private var touchpadCustomBgBitmap: android.graphics.Bitmap? = null
    private var miniBallView: View? = null
    private val actionViews = mutableListOf<View>()
    private val actionSlots = mutableListOf<Int>()

    private fun refreshPointerHotPrefs() {
        cachedSensitivity = prefs.sensitivity
        cachedPointerAccelEnabled = prefs.pointerAccelEnabled
        cachedPointerAccelMinMul = prefs.pointerAccelMinPercent / 100f
        cachedPointerAccelMaxMul = prefs.pointerAccelMaxPercent / 100f
        cachedPointerAccelThresholdDpPerSec = prefs.pointerAccelThresholdDpPerSec.toFloat()
        if (!cachedPointerAccelEnabled) {
            pointerBallistics.reset()
        }
    }

    private fun refreshPadFeedbackHotPrefs() {
        cachedPressFeedback = prefs.pressFeedback
        cachedTouchRingEnabled = prefs.touchRingEnabled
        cachedPadEdgeDeadZoneDp = prefs.padEdgeDeadZoneDp
        cachedLongPressMs = prefs.longPressMs
        cachedHaptics = prefs.haptics
        cachedEdgeHaptics = prefs.edgeHaptics
        if (!cachedHaptics || !cachedEdgeHaptics) {
            edgeHapticTracker.reset()
        }
        (cursorView as? CursorArrowView)?.dynamicsEnabled = cachedPressFeedback
    }

    private fun refreshBallGestureHotPrefs() {
        cachedFloatingBallSizeDp = prefs.floatingBallSizeDp.coerceIn(FLOATING_BALL_MIN_DP, FLOATING_BALL_MAX_DP)
        cachedBallGesturesEnabled = prefs.ballGesturesEnabled
        cachedBallDiagonalSwipesEnabled = prefs.ballDiagonalSwipesEnabled
        cachedBallSwipeTrackMode = prefs.ballSwipeTrackMode
        cachedBallSwipeSmartSectors = prefs.ballSwipeSmartSectors
        cachedBallSwipeCardinalSectorDeg = prefs.ballSwipeCardinalSectorDeg
        cachedBallGestureHintEnabled = prefs.ballGestureHintEnabled
        if (!cachedBallGestureHintEnabled) {
            hideBallGestureHint(animated = false)
        }
        cachedBallActionSingleTap = prefs.ballActionSingleTap
        cachedBallActionDoubleTap = prefs.ballActionDoubleTap
        cachedBallActionHeavyPress = prefs.ballActionHeavyPress
        cachedBallHeavyPressMs = prefs.ballHeavyPressMs
        cachedBallActionLongPress = prefs.ballActionLongPress
        cachedBallLongPressMs = prefs.ballLongPressMs
        val pressSchedule = resolveBallPressSchedule(
            heavyAction = cachedBallActionHeavyPress,
            longHeavyAction = cachedBallActionLongPress,
            configuredHeavyPressMs = cachedBallHeavyPressMs,
            configuredLongPressMs = cachedBallLongPressMs,
        )
        cachedBallScheduledHeavyPressMs = pressSchedule.heavyPressMs
        cachedBallScheduledLongPressMs = pressSchedule.longHeavyPressMs
        cachedBallActionSwipeUp = prefs.ballActionSwipeUp
        cachedBallActionSwipeDown = prefs.ballActionSwipeDown
        cachedBallActionSwipeLeft = prefs.ballActionSwipeLeft
        cachedBallActionSwipeRight = prefs.ballActionSwipeRight
        cachedBallActionSwipeUpLeft = prefs.ballActionSwipeUpLeft
        cachedBallActionSwipeUpRight = prefs.ballActionSwipeUpRight
        cachedBallActionSwipeDownLeft = prefs.ballActionSwipeDownLeft
        cachedBallActionSwipeDownRight = prefs.ballActionSwipeDownRight
        cachedBallActionLongSwipeUp = prefs.ballActionLongSwipeUp
        cachedBallActionLongSwipeDown = prefs.ballActionLongSwipeDown
        cachedBallActionLongSwipeLeft = prefs.ballActionLongSwipeLeft
        cachedBallActionLongSwipeRight = prefs.ballActionLongSwipeRight
        cachedBallActionLongSwipeUpLeft = prefs.ballActionLongSwipeUpLeft
        cachedBallActionLongSwipeUpRight = prefs.ballActionLongSwipeUpRight
        cachedBallActionLongSwipeDownLeft = prefs.ballActionLongSwipeDownLeft
        cachedBallActionLongSwipeDownRight = prefs.ballActionLongSwipeDownRight
        var activeDirMask = 0
        for (dir in SwipeDirection.entries) {
            if (resolveCachedBallShortSwipeAction(dir) != PadAction.NONE ||
                resolveCachedBallLongSwipeAction(dir) != PadAction.NONE
            ) {
                activeDirMask = activeDirMask or swipeDirectionBit(dir)
            }
        }
        cachedBallActiveDirectionMask = activeDirMask
        cachedBallLongSwipeMode = prefs.ballLongSwipeMode
        cachedBallLongSwipeHoldMsUp = prefs.ballLongSwipeHoldMsUp
        cachedBallLongSwipeHoldMsDown = prefs.ballLongSwipeHoldMsDown
        cachedBallLongSwipeHoldMsLeft = prefs.ballLongSwipeHoldMsLeft
        cachedBallLongSwipeHoldMsRight = prefs.ballLongSwipeHoldMsRight
        cachedBallLongSwipeHoldMsUpLeft = prefs.ballLongSwipeHoldMsUpLeft
        cachedBallLongSwipeHoldMsUpRight = prefs.ballLongSwipeHoldMsUpRight
        cachedBallLongSwipeHoldMsDownLeft = prefs.ballLongSwipeHoldMsDownLeft
        cachedBallLongSwipeHoldMsDownRight = prefs.ballLongSwipeHoldMsDownRight
        cachedBallLongSwipeDistanceDpUp = prefs.ballLongSwipeDistanceDpUp
        cachedBallLongSwipeDistanceDpDown = prefs.ballLongSwipeDistanceDpDown
        cachedBallLongSwipeDistanceDpLeft = prefs.ballLongSwipeDistanceDpLeft
        cachedBallLongSwipeDistanceDpRight = prefs.ballLongSwipeDistanceDpRight
        cachedBallLongSwipeDistanceDpUpLeft = prefs.ballLongSwipeDistanceDpUpLeft
        cachedBallLongSwipeDistanceDpUpRight = prefs.ballLongSwipeDistanceDpUpRight
        cachedBallLongSwipeDistanceDpDownLeft = prefs.ballLongSwipeDistanceDpDownLeft
        cachedBallLongSwipeDistanceDpDownRight = prefs.ballLongSwipeDistanceDpDownRight
        cachedBallLongSwipeRepeatUp = prefs.ballLongSwipeRepeatUp
        cachedBallLongSwipeRepeatDown = prefs.ballLongSwipeRepeatDown
        cachedBallLongSwipeRepeatLeft = prefs.ballLongSwipeRepeatLeft
        cachedBallLongSwipeRepeatRight = prefs.ballLongSwipeRepeatRight
        cachedBallLongSwipeRepeatUpLeft = prefs.ballLongSwipeRepeatUpLeft
        cachedBallLongSwipeRepeatUpRight = prefs.ballLongSwipeRepeatUpRight
        cachedBallLongSwipeRepeatDownLeft = prefs.ballLongSwipeRepeatDownLeft
        cachedBallLongSwipeRepeatDownRight = prefs.ballLongSwipeRepeatDownRight
        cachedBallLongSwipeRepeatIntervalMs = prefs.ballLongSwipeRepeatIntervalMs
    }

    private fun refreshBallRadialHotPrefs() {
        cachedBallRadialInteractionMode = prefs.ballRadialInteractionMode
        cachedBallRadialRadiusDp = prefs.ballRadialRadiusDp
        cachedBallRadialColor = prefs.ballRadialColor
        cachedBallRadialOpacityPercent = prefs.ballRadialOpacityPercent
        cachedBallRadialShowLabels = prefs.ballRadialShowLabels
        cachedBallRadialKeepOpenRepeatable = prefs.ballRadialKeepOpenRepeatable
        cachedBallRadialSlotActions = prefs.ballRadialSlotActions
    }

    private fun refreshHotPrefs() {
        if (!this::prefs.isInitialized) return
        refreshPointerHotPrefs()
        refreshPadFeedbackHotPrefs()
        refreshBallGestureHotPrefs()
        refreshBallRadialHotPrefs()
    }

    private fun refreshHotPrefKey(key: String?) {
        if (!this::prefs.isInitialized) return
        when {
            key == null -> refreshHotPrefs()
            key == "sensitivity" ||
                key == "pointerAccelEnabled" ||
                key == "pointerAccelMinPercent" ||
                key == "pointerAccelMaxPercent" ||
                key == "pointerAccelThresholdDpPerSec" -> refreshPointerHotPrefs()
            key == "pressFeedback" ||
                key == "touchRingEnabled" ||
                key == "padEdgeDeadZone" ||
                key == "longPressMs" ||
                key == "haptics" ||
                key == "edgeHaptics" -> refreshPadFeedbackHotPrefs()
            key == "floatingBallSize" ->
                cachedFloatingBallSizeDp = prefs.floatingBallSizeDp.coerceIn(FLOATING_BALL_MIN_DP, FLOATING_BALL_MAX_DP)
            key.startsWith("ballX") || key.startsWith("ballY") -> Unit
            key.startsWith("ballRadial") -> refreshBallRadialHotPrefs()
            key.startsWith("ball") -> refreshBallGestureHotPrefs()
        }
    }

    private val panelTouchableRegion = Region()
    private val pinholePointsScratch = FloatArray(24)
    private val pinholeRectsScratch = IntArray(64)
    private val committedPinholeRects = IntArray(64)
    private var committedPinholeRectCount = 0
    private var committedPinholePanelW = 0
    private var committedPinholePanelH = 0
    private var hasCustomTouchableRegionApplied = false
    private var lastPinholeCommitUptimeMs = 0L
    private var lastPinholeIpcUptimeMs = 0L
    private var pinholeTrailingCommitScheduled = false
    private val pinholeTrailingCommitRunnable = Runnable {
        pinholeTrailingCommitScheduled = false
        flushPanelTouchableRegionNow(force = true)
    }

    private fun scheduleLayoutFlush() {
        if (layoutFlushScheduled) return
        layoutFlushScheduled = true
        Choreographer.getInstance().postFrameCallback(layoutFlushCallback)
    }

    private fun flushPendingLayoutsNow() {
        var panelMovedOrResized = false
        if (pendingCursorLayout) {
            pendingCursorLayout = false
            val p = cursorParams
            val v = cursorView
            if (p != null && v != null) {
                runCatching { wm.updateViewLayout(v, p) }
            }
        }
        if (pendingRingLayout) {
            pendingRingLayout = false
            val p = touchRingParams
            val v = touchRing
            if (p != null && v != null) {
                runCatching { wm.updateViewLayout(v, p) }
            }
        }
        if (pendingPanelLayout) {
            pendingPanelLayout = false
            val p = panelParams
            val v = panel
            if (p != null && v != null) {
                runCatching { wm.updateViewLayout(v, p) }
                panelMovedOrResized = true
            }
        }
        if (pendingHintPillLayout) {
            pendingHintPillLayout = false
            val p = ballHintPillParams
            val v = ballHintPillView
            if (p != null && v != null && ballHintVisible) {
                runCatching { wm.updateViewLayout(v, p) }
            }
        }
        if (pendingBallHubPull) {
            pendingBallHubPull = false
            ballHubContainer?.let { hub ->
                hub.translationX = pendingBallHubPullX
                hub.translationY = pendingBallHubPullY
            }
        }
        if ((pendingTouchableRegionUpdate || (panelMovedOrResized && isFullPanelVisible())) &&
            !movingPanel && !panelGlideActive
        ) {
            flushPanelTouchableRegionNow(force = panelMovedOrResized)
        }
    }

    private fun cancelPendingLayouts() {
        if (layoutFlushScheduled) {
            layoutFlushScheduled = false
            runCatching { Choreographer.getInstance().removeFrameCallback(layoutFlushCallback) }
        }
        pendingCursorLayout = false
        pendingRingLayout = false
        pendingPanelLayout = false
        pendingHintPillLayout = false
        pendingTouchableRegionUpdate = false
        pendingBallHubPull = false
        pendingBallHubPullX = 0f
        pendingBallHubPullY = 0f
    }

    private fun resetPinholeRegionState() {
        main.removeCallbacks(pinholeTrailingCommitRunnable)
        pinholeTrailingCommitScheduled = false
        committedPinholeRectCount = 0
        committedPinholePanelW = 0
        committedPinholePanelH = 0
        hasCustomTouchableRegionApplied = false
        lastPinholeCommitUptimeMs = 0L
        lastPinholeIpcUptimeMs = 0L
        pendingTouchableRegionUpdate = false
    }

    private fun scheduleTouchableRegionUpdate() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !isFullPanelVisible()) return
        pendingTouchableRegionUpdate = true
        scheduleLayoutFlush()
    }

    private fun appendPinholePoint(index: Int, x: Float, y: Float): Int {
        if (index * 2 + 1 >= pinholePointsScratch.size) return index
        pinholePointsScratch[index * 2] = x
        pinholePointsScratch[index * 2 + 1] = y
        return index + 1
    }

    private fun appendPinholePoints(startIndex: Int, points: FloatArray): Int {
        var count = startIndex
        var i = 0
        while (i + 1 < points.size && count * 2 + 1 < pinholePointsScratch.size) {
            pinholePointsScratch[count * 2] = points[i]
            pinholePointsScratch[count * 2 + 1] = points[i + 1]
            count++
            i += 2
        }
        return count
    }

    private fun collectPinholeCandidatePoints(): Int {
        var count = appendPinholePoint(0, cursorX, cursorY)
        if (customSwipeArmed) {
            count = appendPinholePoint(count, customSwipeStartX, customSwipeStartY)
        }
        if (dragging && dragTrail.isNotEmpty()) {
            count = appendPinholePoint(count, dragTrail[0].x, dragTrail[0].y)
        }
        activeGestureItem?.let { active ->
            count = appendPinholePoints(count, active.startPoints)
        }
        for (queued in gestureQueue) {
            if (count * 2 + 1 >= pinholePointsScratch.size) break
            count = appendPinholePoints(count, queued.startPoints)
        }
        return count
    }

    private fun flushPanelTouchableRegionNow(force: Boolean = false) {
        main.removeCallbacks(pinholeTrailingCommitRunnable)
        pinholeTrailingCommitScheduled = false
        pendingTouchableRegionUpdate = false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (!isFullPanelVisible()) return
        val p = panel ?: return
        val lp = panelParams ?: return
        if (!p.isAttachedToWindow) return
        val w = if (p.width > 0) p.width else lp.width
        val h = if (p.height > 0) p.height else lp.height
        if (w <= 0 || h <= 0) return

        val pointCount = collectPinholeCandidatePoints()
        refreshPanelScreenLocation()
        val newCount = computePanelPinholeRectsInto(
            outRects = pinholeRectsScratch,
            screenPoints = pinholePointsScratch,
            pointCount = pointCount,
            screenX = panelLocationOnScreen[0],
            screenY = panelLocationOnScreen[1],
            paramX = lp.x,
            paramY = lp.y,
            panelW = w,
            panelH = h,
        )
        if (newCount == 0) {
            if (hasCustomTouchableRegionApplied && Api33TouchableRegion.apply(p, null)) {
                hasCustomTouchableRegionApplied = false
                committedPinholeRectCount = 0
                committedPinholePanelW = 0
                committedPinholePanelH = 0
                lastPinholeCommitUptimeMs = 0L
                lastPinholeIpcUptimeMs = 0L
            }
            return
        }
        if (hasCustomTouchableRegionApplied &&
            committedPinholePanelW == w &&
            committedPinholePanelH == h &&
            arePinholeRectsEqual(committedPinholeRects, committedPinholeRectCount, pinholeRectsScratch, newCount)
        ) {
            return
        }
        if (!force && padFingerDown && newCount > 0 && hasCustomTouchableRegionApplied) {
            val nowMs = SystemClock.uptimeMillis()
            if (shouldDeferCursorPinholeCommit(true, nowMs, lastPinholeIpcUptimeMs)) {
                val delayMs = (CURSOR_PINHOLE_MOVE_INTERVAL_MS - (nowMs - lastPinholeIpcUptimeMs)).coerceAtLeast(1L)
                pinholeTrailingCommitScheduled = true
                main.postDelayed(pinholeTrailingCommitRunnable, delayMs)
                return
            }
        }
        var anyPointUncoveredBeforeCommit = !hasCustomTouchableRegionApplied ||
            committedPinholePanelW != w ||
            committedPinholePanelH != h
        if (!anyPointUncoveredBeforeCommit) {
            for (i in 0 until pointCount) {
                val px = pinholePointsScratch[2 * i]
                val py = pinholePointsScratch[2 * i + 1]
                if (!isScreenPointCoveredByPinholeRects(
                        startX = px,
                        startY = py,
                        committedRects = committedPinholeRects,
                        committedRectCount = committedPinholeRectCount,
                        screenX = panelLocationOnScreen[0],
                        screenY = panelLocationOnScreen[1],
                        paramX = lp.x,
                        paramY = lp.y,
                        panelW = w,
                        panelH = h,
                    )
                ) {
                    anyPointUncoveredBeforeCommit = true
                    break
                }
            }
        }
        panelTouchableRegion.set(0, 0, w, h)
        for (i in 0 until newCount) {
            val base = i * 4
            panelTouchableRegion.op(
                pinholeRectsScratch[base],
                pinholeRectsScratch[base + 1],
                pinholeRectsScratch[base + 2],
                pinholeRectsScratch[base + 3],
                Region.Op.DIFFERENCE,
            )
        }
        if (Api33TouchableRegion.apply(p, panelTouchableRegion)) {
            val applyNowMs = SystemClock.uptimeMillis()
            lastPinholeIpcUptimeMs = applyNowMs
            if (anyPointUncoveredBeforeCommit || lastPinholeCommitUptimeMs <= 0L) {
                lastPinholeCommitUptimeMs = applyNowMs
            }
            System.arraycopy(pinholeRectsScratch, 0, committedPinholeRects, 0, newCount * 4)
            committedPinholeRectCount = newCount
            committedPinholePanelW = w
            committedPinholePanelH = h
            hasCustomTouchableRegionApplied = true
        }
    }

    private fun areItemStartPointsCoveredByPinhole(item: QueuedGesture): Boolean {
        val p = panel ?: return false
        val lp = panelParams ?: return false
        val w = if (p.width > 0) p.width else lp.width
        val h = if (p.height > 0) p.height else lp.height
        if (w <= 0 || h <= 0) return false
        refreshPanelScreenLocation()
        val points = item.startPoints
        var i = 0
        while (i + 1 < points.size) {
            if (!isScreenPointCoveredByPinholeRects(
                    startX = points[i],
                    startY = points[i + 1],
                    committedRects = committedPinholeRects,
                    committedRectCount = committedPinholeRectCount,
                    screenX = panelLocationOnScreen[0],
                    screenY = panelLocationOnScreen[1],
                    paramX = lp.x,
                    paramY = lp.y,
                    panelW = w,
                    panelH = h,
                )
            ) {
                return false
            }
            i += 2
        }
        return hasCustomTouchableRegionApplied || !isAnyPointInsidePanel(points)
    }

    private var touchpadBgDecodedTargetW = 0
    private var touchpadBgDecodedTargetH = 0
    private var touchpadBgReachedCeiling = false

    private val releaseTouchpadBgRunnable = Runnable {
        releaseTouchpadBgIfSafe()
    }

    private val bgUpsampleRunnable = Runnable {
        maybeUpsampleTouchpadBg()
    }

    private fun isFullPanelVisible(): Boolean = panel != null && panel !== miniBallView

    private fun loadTouchpadBgForRect(targetW: Int, targetH: Int) {
        val safeW = if (targetW > 0) targetW else dp(120)
        val safeH = if (targetH > 0) targetH else dp(90)
        val decoded = CustomBackgroundManager.loadBackgroundBitmapForCrop(
            CustomBackgroundManager.getTouchpadBgFile(this),
            targetW = safeW,
            targetH = safeH,
            maxLongEdge = 1200,
        )
        // 旧图若仍被 attached 的 TouchpadSurfaceView / RenderThread 持有，不可同步 recycle，交给 NativeAllocationRegistry 回收
        touchpadCustomBgBitmap = decoded?.bitmap
        touchpadBgDecodedTargetW = if (decoded != null) safeW else 0
        touchpadBgDecodedTargetH = if (decoded != null) safeH else 0
        touchpadBgReachedCeiling = decoded?.reachedCeiling ?: true
    }

    private fun releaseTouchpadBgIfSafe() {
        main.removeCallbacks(releaseTouchpadBgRunnable)
        main.removeCallbacks(bgUpsampleRunnable)
        if (isFullPanelVisible() || runningOutgoing.isNotEmpty()) return
        (padArea as? TouchpadSurfaceView)?.customBackgroundBitmap = null
        touchpadCustomBgBitmap?.recycle()
        touchpadCustomBgBitmap = null
        touchpadBgDecodedTargetW = 0
        touchpadBgDecodedTargetH = 0
        touchpadBgReachedCeiling = false
    }

    private fun scheduleTouchpadBgRelease() {
        if (touchpadCustomBgBitmap == null) return
        main.removeCallbacks(releaseTouchpadBgRunnable)
        main.postDelayed(releaseTouchpadBgRunnable, TOUCHPAD_BG_RELEASE_DELAY_MS)
    }

    private fun maybeUpsampleTouchpadBg() {
        if (!cachedHasTouchpadBg || !isFullPanelVisible()) return
        val pad = padArea as? TouchpadSurfaceView ?: return
        if (!shouldUpsampleTouchpadBg(
                padW = padControlRect.w,
                padH = padControlRect.h,
                loadedTargetW = touchpadBgDecodedTargetW,
                loadedTargetH = touchpadBgDecodedTargetH,
                reachedCeiling = touchpadBgReachedCeiling,
            )
        ) {
            return
        }
        loadTouchpadBgForRect(padControlRect.w, padControlRect.h)
        pad.customBackgroundBitmap = touchpadCustomBgBitmap
    }

    fun reloadTouchpadBackground() {
        main.removeCallbacks(releaseTouchpadBgRunnable)
        main.removeCallbacks(bgUpsampleRunnable)
        cachedHasTouchpadBg = CustomBackgroundManager.hasTouchpadBg(this)
        if (!isFullPanelVisible()) {
            // 最小化/隐藏态不提前解码占内存；仅在无退场动画持有旧图时才同步 recycle
            if (runningOutgoing.isEmpty()) {
                touchpadCustomBgBitmap?.recycle()
            }
            touchpadCustomBgBitmap = null
            touchpadBgDecodedTargetW = 0
            touchpadBgDecodedTargetH = 0
            touchpadBgReachedCeiling = false
            return
        }
        if (cachedHasTouchpadBg) {
            loadTouchpadBgForRect(padControlRect.w, padControlRect.h)
        } else {
            touchpadCustomBgBitmap = null
            touchpadBgDecodedTargetW = 0
            touchpadBgDecodedTargetH = 0
            touchpadBgReachedCeiling = false
        }
        (padArea as? TouchpadSurfaceView)?.let {
            it.customBackgroundBitmap = touchpadCustomBgBitmap
            it.bgFocusXPercent = prefs.touchpadBgFocusXPercent
            it.bgFocusYPercent = prefs.touchpadBgFocusYPercent
            it.invalidate()
        }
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
    private val ballOffsetOut = FloatArray(2)
    private val ballRailVecOut = FloatArray(2)
    private val ballDeformOut = FloatArray(5)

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
    private var customSwipeStartX = 0f
    private var customSwipeStartY = 0f
    private var customSwipeEndX = 0f
    private var customSwipeEndY = 0f
    private val swipeVelocityTracker = SwipeVelocityTracker()
    private val pointerBallistics = MutablePointerBallisticsState()
    private val edgeHapticTracker = CursorEdgeHapticTracker()
    private var lastRejectHapticMs = -1000L

    // 拖拽锁定：第一次按记下起点，之后正常移动光标，第二次按一次性注入「按住→拖到终点→松开」。
    // 不在两次按键之间保持注入的手指按下：真实手指一碰屏幕，系统就会取消正在注入的手势，
    // 结果只剩一次点击（旧版本的问题）。
    private var dragging = false
    private val dragTrail = mutableListOf<TrailPoint>()

    // 面板拖动 / 缩放
    private var movingPanel = false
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
    private var padFingerDown = false
    private var resizingPanel = false
    private var resizingFromX = 0f
    private var resizingFromY = 0f
    private var resizingPanelWidth = 0
    private var resizingPanelHeight = 0
    private var resizingCurrentWidthDp = 0
    private var resizingCurrentWidthPercent = 0
    private var resizingCurrentExtraHeightDp = 0
    private var resizingLastAppliedWidth = -1
    private var resizingLastAppliedHeight = -1

    // 悬浮球手势状态与坐标记录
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
    private var ballX = 0
    private var ballY = 0
    private var ballAnchorX = 0
    private var ballAnchorY = 0
    private var ballDragStartX = 0
    private var ballDragStartY = 0
    private var ballSnapAnimator: ValueAnimator? = null
    private val ballSwipeTracker = BallSwipeTracker(0f, 0f)
    private var ballHubContainer: FrameLayout? = null
    private var ballBgView: View? = null
    private var ballIconView: ImageView? = null
    private var ballRingDrawable: GradientDrawable? = null
    private var ballDiscDrawable: GradientDrawable? = null
    private var ballLayerDrawable: LayerDrawable? = null
    private var ballRippleDrawable: RippleDrawable? = null
    private val ballDiscColors = IntArray(3)
    private var ballCachedColor = 0
    private var ballCachedSize = 0
    private var ballCachedHalo = -1
    private var ballDisplayedIconRes = R.drawable.ic_lu_touchpad
    private var ballCurrentRingAlpha = BALL_RING_ALPHA_REST
    private var lastMoveHandleTiltMs = -1000L
    private var lastDragRawX = 0f
    private var lastDragRawY = 0f
    private var ballDragLastTimeNs = 0L
    private var ballDragVelocityX = 0f
    private var ballDragVelocityY = 0f
    private var ballDragCurrentRotation = 0f
    private var ballDragHoverSettled = true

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

    private var torchCameraId: String? = null
    private var torchEnabled = false
    private var torchCallbackRegistered = false
    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (torchCameraId == null || cameraId == torchCameraId) {
                torchCameraId = cameraId
                torchEnabled = enabled
            }
        }

        override fun onTorchModeUnavailable(cameraId: String) {
            if (cameraId == torchCameraId) {
                torchEnabled = false
            }
        }
    }

    private val lastAppSecondRecentsRunnable: Runnable = Runnable {
        global(AccessibilityService.GLOBAL_ACTION_RECENTS)
    }

    private enum class RadialMenuKind { QUICK_TOOLS, ROTATION_CONTROL }

    private var activeRotationLockMode = ScreenRotationLockMode.SYSTEM
    private var rotationGuardView: View? = null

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
    private val radialDismissFrameOut = FloatArray(3)
    private var radialMenuCancelDeadzonePx = 0f
    private var radialMenuButtonHitRadiusPx = 0f
    private var radialMenuOuterCaptureRadiusPx = 0f
    private var radialMenuMaxHubPullPx = 0f
    private val radialOverlayScreenLoc = IntArray(2)
    private val radialScreenshotRunnable: Runnable = Runnable {
        performAction(PadAction.SCREENSHOT, withHaptic = false)
    }
    private val radialPageTurnRestoreRunnable: Runnable = Runnable {
        radialMenuPassThroughActive = false
        setRadialMenuOverlayTouchable(true)
    }
    private val radialPageTurnDispatchRunnable: Runnable = Runnable {
        val act = pendingRadialPageTurnAction ?: return@Runnable
        pendingRadialPageTurnAction = null
        performAction(act, withHaptic = false)
        main.removeCallbacks(radialPageTurnRestoreRunnable)
        main.postDelayed(radialPageTurnRestoreRunnable, 280L)
    }

    private fun currentBallFrameSizePx(): Int =
        ballHubContainer?.width?.takeIf { it > 0 }
            ?: ballCachedSize.takeIf { it > 0 }
            ?: dp(cachedFloatingBallSizeDp)

    private fun resolveCachedBallShortSwipeAction(dir: SwipeDirection): PadAction =
        resolveBallSwipeAction(
            direction = dir,
            upAction = cachedBallActionSwipeUp,
            downAction = cachedBallActionSwipeDown,
            leftAction = cachedBallActionSwipeLeft,
            rightAction = cachedBallActionSwipeRight,
            upLeftAction = cachedBallActionSwipeUpLeft,
            upRightAction = cachedBallActionSwipeUpRight,
            downLeftAction = cachedBallActionSwipeDownLeft,
            downRightAction = cachedBallActionSwipeDownRight,
        )

    private fun resolveCachedBallLongSwipeAction(dir: SwipeDirection): PadAction =
        resolveBallLongSwipeAction(
            direction = dir,
            upAction = cachedBallActionLongSwipeUp,
            downAction = cachedBallActionLongSwipeDown,
            leftAction = cachedBallActionLongSwipeLeft,
            rightAction = cachedBallActionLongSwipeRight,
            upLeftAction = cachedBallActionLongSwipeUpLeft,
            upRightAction = cachedBallActionLongSwipeUpRight,
            downLeftAction = cachedBallActionLongSwipeDownLeft,
            downRightAction = cachedBallActionLongSwipeDownRight,
        )

    private fun resolveCachedBallLongSwipeHoldMs(dir: SwipeDirection): Int = when (dir) {
        SwipeDirection.UP -> cachedBallLongSwipeHoldMsUp
        SwipeDirection.DOWN -> cachedBallLongSwipeHoldMsDown
        SwipeDirection.LEFT -> cachedBallLongSwipeHoldMsLeft
        SwipeDirection.RIGHT -> cachedBallLongSwipeHoldMsRight
        SwipeDirection.UP_LEFT -> cachedBallLongSwipeHoldMsUpLeft
        SwipeDirection.UP_RIGHT -> cachedBallLongSwipeHoldMsUpRight
        SwipeDirection.DOWN_LEFT -> cachedBallLongSwipeHoldMsDownLeft
        SwipeDirection.DOWN_RIGHT -> cachedBallLongSwipeHoldMsDownRight
    }

    private fun resolveCachedBallLongSwipeDistanceDp(dir: SwipeDirection): Int = when (dir) {
        SwipeDirection.UP -> cachedBallLongSwipeDistanceDpUp
        SwipeDirection.DOWN -> cachedBallLongSwipeDistanceDpDown
        SwipeDirection.LEFT -> cachedBallLongSwipeDistanceDpLeft
        SwipeDirection.RIGHT -> cachedBallLongSwipeDistanceDpRight
        SwipeDirection.UP_LEFT -> cachedBallLongSwipeDistanceDpUpLeft
        SwipeDirection.UP_RIGHT -> cachedBallLongSwipeDistanceDpUpRight
        SwipeDirection.DOWN_LEFT -> cachedBallLongSwipeDistanceDpDownLeft
        SwipeDirection.DOWN_RIGHT -> cachedBallLongSwipeDistanceDpDownRight
    }

    private fun isCachedBallLongSwipeRepeatEffective(dir: SwipeDirection, action: PadAction): Boolean {
        val enabled = when (dir) {
            SwipeDirection.UP -> cachedBallLongSwipeRepeatUp
            SwipeDirection.DOWN -> cachedBallLongSwipeRepeatDown
            SwipeDirection.LEFT -> cachedBallLongSwipeRepeatLeft
            SwipeDirection.RIGHT -> cachedBallLongSwipeRepeatRight
            SwipeDirection.UP_LEFT -> cachedBallLongSwipeRepeatUpLeft
            SwipeDirection.UP_RIGHT -> cachedBallLongSwipeRepeatUpRight
            SwipeDirection.DOWN_LEFT -> cachedBallLongSwipeRepeatDownLeft
            SwipeDirection.DOWN_RIGHT -> cachedBallLongSwipeRepeatDownRight
        }
        return isBallLongSwipeRepeatEffective(action, enabled)
    }

    private fun isBallHoldUpgradeAllowed(dir: SwipeDirection, ballSizePx: Int, density: Float): Boolean {
        val halfSize = ballSizePx * 0.5f
        val edgeConstrained = isBallLongSwipeEdgeConstrained(
            direction = dir,
            anchorCenterX = ballAnchorX + halfSize,
            anchorCenterY = ballAnchorY + halfSize,
            screenW = screenW,
            screenH = screenH,
            longThresholdPx = ballSwipeTracker.longThresholdFor(dir),
            marginPx = BALL_LONG_SWIPE_EDGE_MARGIN_DP * density,
        )
        return shouldAllowBallLongSwipeHold(cachedBallLongSwipeMode, edgeConstrained)
    }

    private fun motionEventTimeNs(e: MotionEvent): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            e.eventTimeNanos
        } else {
            e.eventTime * 1_000_000L
        }

    private val ballSingleTapRunnable = Runnable {
        if (isWaitingForBallDoubleTap) {
            isWaitingForBallDoubleTap = false
            val act = cachedBallActionSingleTap
            if (act != PadAction.NONE) {
                performAction(act, withHaptic = false)
            }
            flushPendingBoundsRebuild()
        }
    }

    private var ballHintPillView: LinearLayout? = null
    private var ballHintPillParams: WindowManager.LayoutParams? = null
    private var ballHintPillBg: GradientDrawable? = null
    private var ballHintGlyphView: TextView? = null
    private var ballHintIconView: ImageView? = null
    private var ballHintLabelView: TextView? = null
    private var ballHintVisible = false
    private var ballHintLastGlyph: String? = null
    private var ballHintLastText: String? = null
    private var ballHintLastIconRes: Int = 0
    private var ballHintLastStage: Int = -1
    private var ballHintLastDirection: SwipeDirection? = null
    private var ballHintMeasuredW: Int = 0
    private var ballHintMeasuredH: Int = 0
    private var ballHintLastAnchorX: Int = Int.MIN_VALUE
    private var ballHintLastAnchorY: Int = Int.MIN_VALUE

    private val ballHintHideRunnable: Runnable = Runnable {
        hideBallGestureHint(animated = true, durationMs = 140L)
    }

    private fun ensureBallHintPillView(): LinearLayout? {
        ballHintPillView?.let { return it }
        if (!::wm.isInitialized) return null

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999).toFloat()
        }
        val glyphView = TextView(this).apply {
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            includeFontPadding = false
        }
        val iconView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val labelView = TextView(this).apply {
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(220)
            includeFontPadding = false
        }
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            elevation = dp(6).toFloat()
            setPadding(dp(12), dp(7), dp(14), dp(7))
            visibility = View.GONE
            addView(
                glyphView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(5)
                },
            )
            addView(
                iconView,
                LinearLayout.LayoutParams(dp(15), dp(15)).apply {
                    marginEnd = dp(6)
                },
            )
            addView(
                labelView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
        val lp = WindowManager.LayoutParams(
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
        val added = runCatching {
            wm.addView(pill, lp)
            true
        }.getOrDefault(false)
        if (!added) return null
        ballHintPillView = pill
        ballHintPillParams = lp
        ballHintPillBg = bg
        ballHintGlyphView = glyphView
        ballHintIconView = iconView
        ballHintLabelView = labelView
        return pill
    }

    private fun updateBallHintPillPositionFor(
        ballX: Int,
        ballY: Int,
        ballSize: Int,
        direction: SwipeDirection?,
        immediate: Boolean,
    ) {
        val pill = ballHintPillView ?: return
        val lp = ballHintPillParams ?: return
        val w = ballHintMeasuredW.coerceAtLeast(dp(48))
        val h = ballHintMeasuredH.coerceAtLeast(dp(28))
        val pos = computeBallHintPillPosition(
            anchorX = ballX,
            anchorY = ballY,
            ballSizePx = ballSize,
            pillW = w,
            pillH = h,
            screenW = screenW,
            screenH = screenH,
            gapPx = dp(10),
            edgeMarginPx = dp(12),
            topSafeMarginPx = dp(36),
            direction = direction,
        )
        ballHintLastAnchorX = ballX
        ballHintLastAnchorY = ballY
        if (lp.x != pos.x || lp.y != pos.y) {
            lp.x = pos.x
            lp.y = pos.y
            if (immediate) {
                pendingHintPillLayout = false
                runCatching { wm.updateViewLayout(pill, lp) }
            } else {
                pendingHintPillLayout = true
                scheduleLayoutFlush()
            }
        }
    }

    private fun showBallGestureHint(
        prefixGlyph: String,
        iconRes: Int,
        label: String,
        stageStyle: Int,
        direction: SwipeDirection? = null,
    ) {
        if (!cachedBallGestureHintEnabled) return
        main.removeCallbacks(ballHintHideRunnable)
        val curBallX = panelParams?.x ?: ballAnchorX
        val curBallY = panelParams?.y ?: ballAnchorY
        if (ballHintVisible &&
            ballHintLastGlyph == prefixGlyph &&
            ballHintLastText == label &&
            ballHintLastIconRes == iconRes &&
            ballHintLastStage == stageStyle &&
            ballHintLastDirection == direction &&
            ballHintLastAnchorX == curBallX &&
            ballHintLastAnchorY == curBallY
        ) {
            if (stageStyle == BALL_HINT_STAGE_CANCELLED) {
                main.postDelayed(ballHintHideRunnable, 260L)
            }
            return
        }
        val pill = ensureBallHintPillView() ?: return
        if (ballHintPillParams == null) return
        val bg = ballHintPillBg ?: return
        val glyphView = ballHintGlyphView ?: return
        val iconView = ballHintIconView ?: return
        val labelView = ballHintLabelView ?: return

        val dark = isDarkTheme()
        val theme = resolveCachedServiceTheme(dark)
        val strokePx = maxOf(1, dp(1))
        val surfaceTranslucent = (0xF0 shl 24) or (theme.surfaceColor and 0x00FFFFFF)
        val cancelledSurface = (0xDC shl 24) or (theme.surfaceColor and 0x00FFFFFF)

        val fillColor: Int
        val strokeColor: Int
        val strokeW: Int
        val glyphColor: Int
        val iconTintColor: Int
        val labelColor: Int
        when (stageStyle) {
            BALL_HINT_STAGE_LONG -> {
                val onAccent = if (Color.luminance(theme.accentColor) > 0.55f) 0xFF141413.toInt() else Color.WHITE
                fillColor = theme.accentColor
                strokeColor = 0
                strokeW = 0
                glyphColor = onAccent
                iconTintColor = onAccent
                labelColor = onAccent
            }
            BALL_HINT_STAGE_HEAVY -> {
                fillColor = surfaceTranslucent
                strokeColor = theme.accentColor
                strokeW = maxOf(2, (1.5f * resources.displayMetrics.density).roundToInt())
                glyphColor = theme.accentColor
                iconTintColor = theme.accentColor
                labelColor = theme.textColor
            }
            BALL_HINT_STAGE_CANCELLED -> {
                fillColor = cancelledSurface
                strokeColor = theme.borderColor
                strokeW = strokePx
                glyphColor = theme.secondaryTextColor
                iconTintColor = theme.secondaryTextColor
                labelColor = theme.secondaryTextColor
            }
            else -> {
                fillColor = surfaceTranslucent
                strokeColor = theme.borderColor
                strokeW = strokePx
                glyphColor = theme.accentColor
                iconTintColor = theme.textColor
                labelColor = theme.textColor
            }
        }

        bg.setColor(fillColor)
        if (strokeW > 0 && strokeColor != 0) {
            bg.setStroke(strokeW, strokeColor)
        } else {
            bg.setStroke(0, Color.TRANSPARENT)
        }

        if (prefixGlyph.isNotEmpty()) {
            glyphView.text = prefixGlyph
            glyphView.setTextColor(glyphColor)
            glyphView.visibility = View.VISIBLE
        } else {
            glyphView.visibility = View.GONE
        }
        if (iconRes != 0) {
            iconView.setImageResource(iconRes)
            iconView.imageTintList = ColorStateList.valueOf(iconTintColor)
            iconView.visibility = View.VISIBLE
        } else {
            iconView.visibility = View.GONE
        }
        labelView.text = label
        labelView.setTextColor(labelColor)

        val unspec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        pill.measure(unspec, unspec)
        ballHintMeasuredW = pill.measuredWidth.coerceAtLeast(dp(48))
        ballHintMeasuredH = pill.measuredHeight.coerceAtLeast(dp(28))
        val ballSize = currentBallFrameSizePx()
        updateBallHintPillPositionFor(curBallX, curBallY, ballSize, direction, immediate = true)

        val wasVisible = ballHintVisible
        val prevStage = ballHintLastStage
        ballHintVisible = true
        ballHintLastGlyph = prefixGlyph
        ballHintLastText = label
        ballHintLastIconRes = iconRes
        ballHintLastStage = stageStyle
        ballHintLastDirection = direction

        pill.animate().setListener(null).cancel()
        pill.visibility = View.VISIBLE
        if (!wasVisible) {
            if (ValueAnimator.areAnimatorsEnabled()) {
                pill.alpha = 0f
                pill.scaleX = 0.92f
                pill.scaleY = 0.92f
                pill.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(90L)
                    .start()
            } else {
                pill.alpha = 1f
                pill.scaleX = 1f
                pill.scaleY = 1f
            }
        } else if (stageStyle == BALL_HINT_STAGE_LONG && prevStage != BALL_HINT_STAGE_LONG && ValueAnimator.areAnimatorsEnabled()) {
            pill.alpha = 1f
            pill.scaleX = 1.05f
            pill.scaleY = 1.05f
            pill.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(110L)
                .start()
        } else {
            pill.alpha = 1f
            pill.scaleX = 1f
            pill.scaleY = 1f
        }

        if (stageStyle == BALL_HINT_STAGE_CANCELLED) {
            main.postDelayed(ballHintHideRunnable, 260L)
        }
    }

    private fun showBallSwipeShortHint(dir: SwipeDirection, shortAct: PadAction, longAct: PadAction) {
        val glyph = swipeDirectionGlyph(dir)
        when {
            shortAct != PadAction.NONE -> {
                showBallGestureHint(glyph, shortAct.iconRes, getString(shortAct.labelRes), BALL_HINT_STAGE_SHORT, direction = dir)
            }
            longAct != PadAction.NONE -> {
                showBallGestureHint(
                    glyph,
                    longAct.iconRes,
                    getString(R.string.ball_hint_long_swipe_prefix, getString(longAct.labelRes)),
                    BALL_HINT_STAGE_SHORT,
                    direction = dir,
                )
            }
            else -> {
                hideBallGestureHint(animated = true, durationMs = 100L)
            }
        }
    }

    private fun showBallSwipeLongHint(dir: SwipeDirection, longAct: PadAction) {
        if (longAct == PadAction.NONE) return
        showBallGestureHint(swipeDirectionGlyph(dir), longAct.iconRes, getString(longAct.labelRes), BALL_HINT_STAGE_LONG, direction = dir)
    }

    private fun showBallCancelledHint() {
        showBallGestureHint("", 0, getString(R.string.ball_hint_cancelled), BALL_HINT_STAGE_CANCELLED, direction = null)
    }

    private fun hideBallGestureHint(animated: Boolean = true, durationMs: Long = 120L) {
        main.removeCallbacks(ballHintHideRunnable)
        pendingHintPillLayout = false
        ballHintVisible = false
        ballHintLastGlyph = null
        ballHintLastText = null
        ballHintLastIconRes = 0
        ballHintLastStage = -1
        ballHintLastDirection = null
        ballHintLastAnchorX = Int.MIN_VALUE
        ballHintLastAnchorY = Int.MIN_VALUE
        val pill = ballHintPillView ?: return
        pill.animate().setListener(null).cancel()
        if (pill.visibility != View.VISIBLE) return
        if (animated && ValueAnimator.areAnimatorsEnabled()) {
            pill.animate()
                .alpha(0f)
                .scaleX(0.94f)
                .scaleY(0.94f)
                .setDuration(durationMs)
                .withEndAction {
                    if (!ballHintVisible) {
                        pill.visibility = View.GONE
                    }
                }
                .start()
        } else {
            pill.alpha = 0f
            pill.visibility = View.GONE
        }
    }

    private fun removeBallHintPill(immediate: Boolean = false) {
        main.removeCallbacks(ballHintHideRunnable)
        pendingHintPillLayout = false
        ballHintVisible = false
        ballHintLastGlyph = null
        ballHintLastText = null
        ballHintLastIconRes = 0
        ballHintLastStage = -1
        ballHintLastDirection = null
        ballHintMeasuredW = 0
        ballHintMeasuredH = 0
        ballHintLastAnchorX = Int.MIN_VALUE
        ballHintLastAnchorY = Int.MIN_VALUE
        ballHintPillView?.let { pill ->
            pill.animate().setListener(null).cancel()
            if (immediate) {
                runCatching { wm.removeViewImmediate(pill) }.onFailure { runCatching { wm.removeView(pill) } }
            } else {
                runCatching { wm.removeView(pill) }
            }
        }
        ballHintPillView = null
        ballHintPillParams = null
        ballHintPillBg = null
        ballHintGlyphView = null
        ballHintIconView = null
        ballHintLabelView = null
    }

    private fun enterBallDragMode(startRawX: Float, startRawY: Float) {
        hideBallGestureHint(animated = true, durationMs = 100L)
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

    private val ballHeavyPressRunnable: Runnable = Runnable {
        if (ballMoved ||
            !ballTouchDown ||
            isPassThroughActive ||
            isDraggingBall ||
            ballLongPressTriggered ||
            ballHeavyPressCancelled
        ) {
            return@Runnable
        }
        val act = cachedBallActionHeavyPress
        if (act == PadAction.NONE) return@Runnable
        isWaitingForBallDoubleTap = false
        ballDoubleTapArmed = false
        main.removeCallbacks(ballSingleTapRunnable)
        if (shouldStartBallDragImmediatelyOnHeavyPress(act, cachedBallScheduledLongPressMs)) {
            main.removeCallbacks(ballLongPressRunnable)
            ballHeavyPressArmed = false
            ballLongPressTriggered = true
            ballHapticLongPress()
            enterBallDragMode(ballFromX, ballFromY)
            return@Runnable
        }
        if (isBallRadialMenuAction(act) && cachedBallActionLongPress == PadAction.NONE) {
            main.removeCallbacks(ballLongPressRunnable)
            ballHeavyPressArmed = false
            ballLongPressTriggered = true
            haptic(miniBallView)
            hideBallGestureHint(animated = false)
            setBallRingHighlight(BALL_RING_ALPHA_STAGE1)
            setBallIconRes(act.iconRes)
            val startDrag = cachedBallRadialInteractionMode != BallRadialInteractionMode.TAP_ONLY
            showRadialQuickTools(dragSession = startDrag, kind = radialKindForAction(act))
            return@Runnable
        }
        ballHeavyPressArmed = true
        haptic(miniBallView)
        setBallRingHighlight(BALL_RING_ALPHA_STAGE1)
        setBallIconRes(act.iconRes)
        showBallGestureHint("", act.iconRes, getString(act.labelRes), BALL_HINT_STAGE_HEAVY)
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
        if (ballMoved || !ballTouchDown || isPassThroughActive || ballHeavyPressCancelled) return@Runnable
        main.removeCallbacks(ballHeavyPressRunnable)
        ballHeavyPressArmed = false
        val act = cachedBallActionLongPress
        if (act == PadAction.NONE) return@Runnable
        isWaitingForBallDoubleTap = false
        ballDoubleTapArmed = false
        main.removeCallbacks(ballSingleTapRunnable)
        ballLongPressTriggered = true
        ballHapticLongPress()
        if (act == PadAction.MOVE_BALL) {
            enterBallDragMode(ballFromX, ballFromY)
        } else if (isBallRadialMenuAction(act)) {
            hideBallGestureHint(animated = false)
            setBallIconRes(act.iconRes)
            setBallRingHighlight(BALL_RING_ALPHA_STAGE2)
            val startDrag = cachedBallRadialInteractionMode != BallRadialInteractionMode.TAP_ONLY
            showRadialQuickTools(dragSession = startDrag, kind = radialKindForAction(act))
        } else {
            setBallIconRes(act.iconRes)
            setBallRingHighlight(BALL_RING_ALPHA_STAGE2)
            showBallGestureHint("", act.iconRes, getString(act.labelRes), BALL_HINT_STAGE_LONG)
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
            performAction(act, withHaptic = false)
        }
    }

    private var ballLongSwipeRepeatFired = false

    private val ballLongSwipeRepeatRunnable: Runnable = Runnable {
        if (!ballTouchDown ||
            isPassThroughActive ||
            isDraggingBall ||
            ballLongPressTriggered ||
            ballHeavyPressArmed ||
            ballHeavyPressCancelled ||
            ballSwipeTracker.stage != BallSwipeStage.LONG
        ) {
            return@Runnable
        }
        val dir = ballSwipeTracker.activeDirection ?: return@Runnable
        val longAct = resolveCachedBallLongSwipeAction(dir)
        if (!isCachedBallLongSwipeRepeatEffective(dir, longAct)) return@Runnable
        ballLongSwipeRepeatFired = true
        hapticEdgeTick(miniBallView)
        performAction(longAct, withHaptic = false)
        val intervalMs = resolveBallLongSwipeRepeatIntervalMs(cachedBallLongSwipeRepeatIntervalMs)
        main.postDelayed(ballLongSwipeRepeatRunnable, intervalMs)
    }

    /**
     * 进入 LONG 阶段后启动持续触发：立即执行第 1 次（调用方已震动 latch），随后经缓冲延迟进入稳定节奏。
     * 若进入的是不可重复的 LONG 方向，则清除先前方向遗留的已触发标记，保证抬手时正常执行该方向的长滑动作。
     */
    private fun startBallLongSwipeRepeatIfEnabled(dir: SwipeDirection, longAct: PadAction) {
        main.removeCallbacks(ballLongSwipeRepeatRunnable)
        if (isCachedBallLongSwipeRepeatEffective(dir, longAct)) {
            ballLongSwipeRepeatFired = true
            performAction(longAct, withHaptic = false)
            val intervalMs = resolveBallLongSwipeRepeatIntervalMs(cachedBallLongSwipeRepeatIntervalMs)
            main.postDelayed(ballLongSwipeRepeatRunnable, resolveBallLongSwipeRepeatInitialDelayMs(intervalMs))
        } else {
            ballLongSwipeRepeatFired = false
        }
    }

    private val ballLongSwipeHoldRunnable: Runnable = Runnable {
        if (!ballTouchDown ||
            isPassThroughActive ||
            isDraggingBall ||
            ballLongPressTriggered ||
            ballHeavyPressArmed ||
            ballHeavyPressCancelled
        ) {
            return@Runnable
        }
        val dir = ballSwipeTracker.activeDirection ?: return@Runnable
        val longAct = resolveCachedBallLongSwipeAction(dir)
        if (!ballSwipeTracker.upgradeToLongByHold(longAct != PadAction.NONE)) return@Runnable
        ballLongSwipeScaleBoost = 1.08f
        setBallRingHighlight(BALL_RING_ALPHA_STAGE2)
        setBallIconRes(longAct.iconRes)
        hapticLatch(miniBallView)
        showBallSwipeLongHint(dir, longAct)

        val density = resources.displayMetrics.density
        val size = currentBallFrameSizePx()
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
        startBallLongSwipeRepeatIfEnabled(dir, longAct)
    }

    private fun ballHapticLongPress() {
        if (!cachedHaptics) return
        runCatching {
            miniBallView?.performHapticFeedback(
                android.view.HapticFeedbackConstants.LONG_PRESS,
                @Suppress("DEPRECATION")
                android.view.HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING,
            )
        }
    }

    private fun ballHapticCancel() {
        if (!cachedHaptics) return
        runCatching {
            (miniBallView ?: panel)?.performHapticFeedback(
                android.view.HapticFeedbackConstants.KEYBOARD_TAP,
                @Suppress("DEPRECATION")
                android.view.HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING,
            )
        }
    }

    private fun applyBallDeformation(dx: Float, dy: Float, maxOffset: Float) {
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

    private fun resetBallDeformation(animated: Boolean = true, duration: Long = 220L) {
        ballLongSwipeScaleBoost = 1f
        ballSwipePopAnimating = false
        if (!radialMenuBoundToBall) {
            setBallIconRes(R.drawable.ic_lu_touchpad)
            setBallRingHighlight(BALL_RING_ALPHA_REST)
        }
        if (animated) {
            val bg = ballBgView
            val iv = ballIconView
            val bgAtRest = bg == null || (bg.rotation == 0f && bg.scaleX == 1f && bg.scaleY == 1f)
            val ivAtRest = iv == null || (
                iv.rotation == 0f &&
                    iv.translationX == 0f &&
                    iv.translationY == 0f &&
                    iv.scaleX == 1f &&
                    iv.scaleY == 1f &&
                    iv.alpha == 1f
                )
            bg?.animate()?.cancel()
            iv?.animate()?.cancel()
            if (!bgAtRest && bg != null) {
                bg.animate()
                    .rotation(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(duration)
                    .setInterpolator(OVERSHOOT_140)
                    .start()
            }
            if (!ivAtRest && iv != null) {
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
        } else {
            ballBgView?.animate()?.cancel()
            ballIconView?.animate()?.cancel()
            ballBgView?.rotation = 0f
            ballBgView?.scaleX = 1f
            ballBgView?.scaleY = 1f
            ballIconView?.rotation = 0f
            ballIconView?.translationX = 0f
            ballIconView?.translationY = 0f
            ballIconView?.scaleX = 1f
            ballIconView?.scaleY = 1f
            ballIconView?.alpha = 1f
        }
    }


    // 键盘弹出时自动最小化的标记存在 Prefs.minimizedByKeyboard（服务重启后也能自动还原）

    private val longPressRunnable = Runnable {
        if (!moved && padFingerDown && !isPassThroughActive) {
            longPressFired = true
            customSwipeArmed = true
            customSwipeStartX = cursorX
            customSwipeStartY = cursorY
            customSwipeEndX = cursorX
            customSwipeEndY = cursorY
            flushPanelTouchableRegionNow(force = true)
            swipeVelocityTracker.reset()
            swipeVelocityTracker.addMovement(SystemClock.uptimeMillis(), cursorX, cursorY)
            if (cachedTouchRingEnabled) {
                moveTouchRing(cursorX, cursorY, immediate = true)
                touchRing?.pressUntilRelease()
            }
            (cursorView as? CursorArrowView)?.onLongPressLatched()
            hapticLatch()
        }
    }

    // ───────────────────────── 生命周期 ─────────────────────────

    override fun onServiceConnected() {
        super.onServiceConnected()
        cleanedUp = false
        instance = this

        prefs = Prefs(this)
        isScreenOff = (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive == false
        refreshHotPrefs()
        cachedScaledTouchSlopPx = runCatching { ViewConfiguration.get(this).scaledTouchSlop.toFloat() }.getOrDefault(0f)
        cachedHasTouchpadBg = CustomBackgroundManager.hasTouchpadBg(this)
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
        if (!isScreenOff) {
            syncKeyboardMinimize()
        }
        KeepAliveService.onAccessibilityConnected(this)
        TouchpadTileService.requestTileUpdate(this)

        registerSystemListeners()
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
        unregisterSystemListeners()
        unregisterThermalListenerIfNeeded()
        thermalStatusListener = null
        unregisterTorchCallbackIfNeeded()
        torchCameraId = null
        torchEnabled = false
        if (this::prefs.isInitialized) {
            runCatching { prefs.unregisterChangeListener(prefChangeListener) }
        }
        dismissActiveDialog()
        dismissRotationControlMenu(immediate = true)
        dismissRadialQuickTools(immediate = true)
        main.removeCallbacks(radialScreenshotRunnable)
        removeRotationGuardView(immediate = true)
        activeRotationLockMode = ScreenRotationLockMode.SYSTEM
        cancelPendingLayouts()
        main.removeCallbacks(deferredBoundsCheckRunnable)
        main.removeCallbacks(flushBoundsRebuildRunnable)
        main.removeCallbacks(debouncedKeyboardMinimizeRunnable)
        main.removeCallbacks(lastAppSecondRecentsRunnable)
        main.removeCallbacks(removeIdleTouchRingRunnable)
        main.removeCallbacks(pinholeTrailingCommitRunnable)
        pinholeTrailingCommitScheduled = false
        pendingBoundsRebuild = false
        pendingKeyboardMinimizeSync = false
        resetGestureDispatchState(clearQueue = true)
        main.removeCallbacksAndMessages(null)
        instance = null
        KeepAliveService.onAccessibilityDisconnected(this)
        TouchpadTileService.requestTileUpdate(this)
        onPanelResized = null
        cancelDrag()
        removeTouchRing()
        removeBallHintPill(immediate = true)
        cancelTransitions(immediate = true)
        removePanel(immediate = true)
        resetPointerTouchTrackers()
        edgeHapticTracker.reset()
        (cursorView as? CursorArrowView)?.resetDynamics()
        cursorView?.let { v ->
            runCatching { wm.removeViewImmediate(v) }.onFailure { runCatching { wm.removeView(v) } }
        }
        cursorView = null
        cursorParams = null
        touchpadCustomBgBitmap?.recycle()
        touchpadCustomBgBitmap = null
        touchpadBgDecodedTargetW = 0
        touchpadBgDecodedTargetH = 0
        touchpadBgReachedCeiling = false
        cachedRippleCsl = null
        invalidateCachedServiceTheme()
    }

    private fun registerSystemListeners() {
        if (!screenStateReceiverRegistered) {
            runCatching {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    registerReceiver(screenStateReceiver, filter)
                }
                screenStateReceiverRegistered = true
            }
        }
        if (!isScreenOff) {
            registerThermalListenerIfNeeded()
        }
        refreshPowerThermalMode()
    }

    private fun unregisterSystemListeners() {
        if (screenStateReceiverRegistered) {
            runCatching { unregisterReceiver(screenStateReceiver) }
            screenStateReceiverRegistered = false
        }
    }

    private fun onScreenTurnedOn() {
        isScreenOff = false
        registerThermalListenerIfNeeded()
        refreshPowerThermalMode()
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
        isScreenOff = true
        unregisterThermalListenerIfNeeded()
        main.removeCallbacks(debouncedKeyboardMinimizeRunnable)
        syncAccessibilityEventSubscription()
        syncTorchCallbackSubscription()
        main.removeCallbacks(longPressRunnable)
        main.removeCallbacks(ballHeavyPressRunnable)
        main.removeCallbacks(ballLongPressRunnable)
        main.removeCallbacks(ballLongSwipeHoldRunnable)
        main.removeCallbacks(ballLongSwipeRepeatRunnable)
        ballLongSwipeRepeatFired = false
        main.removeCallbacks(ballSingleTapRunnable)
        main.removeCallbacks(lastAppSecondRecentsRunnable)
        main.removeCallbacks(deferredBoundsCheckRunnable)
        main.removeCallbacks(flushBoundsRebuildRunnable)
        main.removeCallbacks(bgUpsampleRunnable)
        main.removeCallbacks(removeIdleTouchRingRunnable)
        main.removeCallbacks(pinholeTrailingCommitRunnable)
        pinholeTrailingCommitScheduled = false
        pendingBoundsRebuild = false
        pendingKeyboardMinimizeSync = false
        cancelPendingLayouts()
        activeButtonCancelCallback?.invoke()
        activeButtonCancelCallback = null
        actionButtonDownCount = 0
        padFingerDown = false
        padTouchIgnored = false
        movingPanel = false
        resizingPanel = false
        ballTouchDown = false
        ballActivePointerId = MotionEvent.INVALID_POINTER_ID
        miniBallView?.isPressed = false
        ballBgView?.isPressed = false
        isDraggingBall = false
        ballLongPressTriggered = false
        ballHeavyPressArmed = false
        ballHeavyPressCancelled = false
        ballLongSwipeScaleBoost = 1f
        ballSwipePopAnimating = false
        isWaitingForBallDoubleTap = false
        ballDoubleTapArmed = false
        ballMoved = false
        ballSwipeTracker.reset()
        ballSnapAnimator?.cancel()
        ballSnapAnimator = null
        stopPanelDeformation(resetVisuals = true)
        padArea?.let { PressFeedback.cancel(it) }
        actionViews.forEach { PressFeedback.cancel(it) }
        resetBallDeformation(animated = false)
        resetPointerTouchTrackers()
        edgeHapticTracker.reset()
        (cursorView as? CursorArrowView)?.resetDynamics()
        customSwipeArmed = false
        // 息屏时清空挂起/未完结的手势派发，防止系统息屏吞掉 GestureResultCallback 导致亮屏后永久死锁或卡在不可触摸态
        resetGestureDispatchState(clearQueue = true)
        // 始终清理退场过渡窗并恢复当前入场面板的静息透明度，避免息屏中断过渡动画导致透明可触摸窗残留
        cancelTransitions(immediate = false)
        panel?.let { current ->
            current.animate().cancel()
            current.scaleX = 1f
            current.scaleY = 1f
            current.alpha = if (current === miniBallView) ballRestingAlpha() else 1f
        }
        if (touchRing?.isIdle == true && !dragging) {
            removeTouchRing()
        } else {
            touchRing?.clear()
        }
        // 仅在面板未展开（最小化/隐藏）时回收触控板底图；展开态底图按实际尺寸已极小，避免亮屏未重建导致丢图
        if (!isFullPanelVisible()) {
            releaseTouchpadBgIfSafe()
        }
        if (cursorView?.visibility != View.VISIBLE) {
            (cursorView as? CursorArrowView)?.releaseCachedBitmap()
        }
        dismissActiveDialog()
        dismissRotationControlMenu()
        dismissRadialQuickTools(immediate = true)
        main.removeCallbacks(radialScreenshotRunnable)
        removeBallHintPill(immediate = false)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // 注意：退出 MainActivity 回到桌面使用触控板时系统也会分发 TRIM_MEMORY_UI_HIDDEN，
        // 因此触控板处于展开可见态时绝不释放 touchpadCustomBgBitmap。
        if (!isFullPanelVisible() && runningOutgoing.isEmpty()) {
            releaseTouchpadBgIfSafe()
        }
        if (cursorView?.visibility != View.VISIBLE) {
            (cursorView as? CursorArrowView)?.releaseCachedBitmap()
        }
        val ringIdle = touchRing?.isIdle == true && !customSwipeArmed && !dragging
        if (ringIdle && (!isFullPanelVisible() || level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)) {
            removeTouchRing()
        }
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
            activeRotationLockMode != ScreenRotationLockMode.SYSTEM,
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
                screenOff = isScreenOff,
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
        main.removeCallbacks(ballHeavyPressRunnable)
        main.removeCallbacks(ballLongPressRunnable)
        main.removeCallbacks(ballLongSwipeHoldRunnable)
        main.removeCallbacks(ballLongSwipeRepeatRunnable)
        main.removeCallbacks(removeIdleTouchRingRunnable)
        main.removeCallbacks(pinholeTrailingCommitRunnable)
        pinholeTrailingCommitScheduled = false
        ballLongSwipeRepeatFired = false
        pendingBoundsRebuild = false
        pendingKeyboardMinimizeSync = false
        activeButtonCancelCallback?.invoke()
        activeButtonCancelCallback = null
        actionButtonDownCount = 0
        padFingerDown = false
        padTouchIgnored = false
        movingPanel = false
        resizingPanel = false
        ballTouchDown = false
        ballActivePointerId = MotionEvent.INVALID_POINTER_ID
        miniBallView?.isPressed = false
        ballBgView?.isPressed = false
        ballSnapAnimator?.cancel()
        ballSnapAnimator = null
        isDraggingBall = false
        ballLongPressTriggered = false
        ballHeavyPressArmed = false
        ballHeavyPressCancelled = false
        ballLongSwipeScaleBoost = 1f
        ballSwipePopAnimating = false
        ballMoved = false
        ballSwipeTracker.reset()
        isWaitingForBallDoubleTap = false
        ballDoubleTapArmed = false
        resetBallDeformation(animated = false)
        stopPanelDeformation(resetVisuals = true)
        resetPointerTouchTrackers()
        resetGestureDispatchState(clearQueue = true)
        dismissRotationControlMenu()
        dismissRadialQuickTools(immediate = true)
        main.removeCallbacks(radialScreenshotRunnable)
        removeBallHintPill(immediate = false)
        main.removeCallbacksAndMessages(null)
        cancelDrag()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (isScreenOff) return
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
    fun syncKeyboardMinimize() {
        main.removeCallbacks(debouncedKeyboardMinimizeRunnable)
        if (!this::prefs.isInitialized || isScreenOff) return
        if (!prefs.minimizeOnKeyboard) {
            if (prefs.minimizedByKeyboard) {
                if (shouldDeferRebuildNow()) {
                    pendingKeyboardMinimizeSync = true
                    return
                }
                pendingKeyboardMinimizeSync = false
                prefs.setMinimizedState(minimized = false, minimizedByKeyboard = false)
                syncAccessibilityEventSubscription()
                buildPanel()
            } else {
                pendingKeyboardMinimizeSync = false
                syncAccessibilityEventSubscription()
            }
            return
        }
        // 已由用户手动收起且非键盘触发时，无需再跨进程查询 getWindows()
        if (prefs.minimized && !prefs.minimizedByKeyboard) {
            pendingKeyboardMinimizeSync = false
            return
        }
        val ime = isImeVisible()
        if (ime && !prefs.minimized) {
            if (shouldDeferRebuildNow()) {
                pendingKeyboardMinimizeSync = true
                return
            }
            pendingKeyboardMinimizeSync = false
            prefs.setMinimizedState(minimized = true, minimizedByKeyboard = true)
            buildPanel()
        } else if (!ime && prefs.minimizedByKeyboard) {
            if (shouldDeferRebuildNow()) {
                pendingKeyboardMinimizeSync = true
                return
            }
            pendingKeyboardMinimizeSync = false
            prefs.setMinimizedState(minimized = false, minimizedByKeyboard = false)
            buildPanel()
        } else {
            pendingKeyboardMinimizeSync = false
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
        removeTouchRing()
        resetGestureDispatchState(clearQueue = true)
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
        if (root === miniBallView) return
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
        layoutControlChildren(root, widthPx, heightPx, updateAppearance = false)
        if (layoutChanged) {
            pendingPanelLayout = true
            scheduleLayoutFlush()
        }
        if (cachedHasTouchpadBg && !touchpadBgReachedCeiling) {
            main.removeCallbacks(bgUpsampleRunnable)
            main.postDelayed(bgUpsampleRunnable, TOUCHPAD_BG_UPSAMPLE_DEBOUNCE_MS)
        }
    }

    /** 实时平滑更新触控板颜色、透明度与按键样式（零闪烁、复用 Drawable 零重建）。 */
    fun updatePanelAppearance() {
        if (!this::prefs.isInitialized) return
        val root = panel as? FrameLayout ?: return
        if (root === miniBallView) return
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

    private fun currentFloatingBallColor(dark: Boolean): Int {
        val raw = prefs.floatingBallColor
        val dynAccent = if (raw == COLOR_DYNAMIC) resolveDynamicAccentColor(this, dark) else 0
        return resolveFloatingBallColor(
            customColor = raw,
            isDark = dark,
            themeAccent = getAccentColor(dark),
            dynamicAccent = dynAccent,
        )
    }

    /** 实时平滑更新悬浮球尺寸、透明度与颜色（零闪烁、原地复用 Drawable 与 LayoutParams）。 */
    fun updateBallAppearance() {
        if (!this::prefs.isInitialized) return
        if (radialMenuOverlay != null) {
            dismissRadialQuickTools(immediate = true)
        }
        val dot = miniBallView ?: return
        val lp = panelParams ?: return
        dot.alpha = ballRestingAlpha()

        val size = dp(prefs.floatingBallSizeDp.coerceIn(FLOATING_BALL_MIN_DP, FLOATING_BALL_MAX_DP))
        val ballColor = currentFloatingBallColor(isDarkTheme())
        val sizeChanged = size != ballCachedSize
        val colorChanged = ballColor != ballCachedColor
        if (!sizeChanged && !colorChanged && ballRippleDrawable != null) {
            setBallRingHighlight(BALL_RING_ALPHA_REST)
            return
        }

        val light = Color.luminance(ballColor) > 0.55f
        val ballSize = (size * 0.86f).roundToInt()
        val halo = (ballSize * 0.06f).roundToInt().coerceAtLeast(dp(1))

        val ring = ballRingDrawable
        val disc = ballDiscDrawable
        val layer = ballLayerDrawable
        val ripple = ballRippleDrawable
        if (ring != null && disc != null && layer != null && ripple != null) {
            if (colorChanged) {
                ring.setColor((ballColor and 0x00FFFFFF) or 0x40000000)
                ballCurrentRingAlpha = BALL_RING_ALPHA_REST
                ballDiscColors[0] = lighten(ballColor, 0.18f)
                ballDiscColors[1] = ballColor
                ballDiscColors[2] = darken(ballColor, 0.06f)
                disc.colors = ballDiscColors
                disc.setStroke(maxOf(1, dp(1)), if (light) 0x33141413 else 0x55FAF9F5)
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
            ballDiscColors[0] = lighten(ballColor, 0.18f)
            ballDiscColors[1] = ballColor
            ballDiscColors[2] = darken(ballColor, 0.06f)
            val newDisc = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                ballDiscColors,
            ).apply {
                shape = GradientDrawable.OVAL
                setStroke(maxOf(1, dp(1)), if (light) 0x33141413 else 0x55FAF9F5)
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
                val clampedX = clampCoordToScreen(lp.x, size, screenW)
                val clampedY = clampCoordToScreen(lp.y, size, screenH)
                lp.x = clampedX
                lp.y = clampedY
                if (clampedX != oldX || clampedY != oldY) {
                    prefs.setBallPosition(isLandscape(), clampedX, clampedY)
                }
                ballAnchorX = clampedX
                ballAnchorY = clampedY
                pendingPanelLayout = true
                scheduleLayoutFlush()
            }
            dot.requestLayout()
        }
        dot.invalidate()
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
            pendingCursorLayout = true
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
        val enabled = cachedTouchRingEnabled
        if (!enabled) {
            removeTouchRing()
            return
        }
        touchRing?.accent = resolveTouchRingColor()
    }

    fun toggleMinimize() {
        val currentlyMinimized = when {
            isFullPanelVisible() -> false
            miniBallView != null -> true
            else -> prefs.minimized
        }
        pendingKeyboardMinimizeSync = false
        prefs.setMinimizedState(minimized = !currentlyMinimized, minimizedByKeyboard = false)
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
        pendingCursorLayout = false
        val size = dp(prefs.cursorSizeDp.coerceIn(CURSOR_MIN_DP, CURSOR_MAX_DP))
        val v = CursorArrowView(this).apply {
            pointerColor = prefs.cursorColor
            alpha = prefs.cursorOpacityPercent.coerceIn(10, 100) / 100f
            dynamicsEnabled = cachedPressFeedback
            conservePower = currentPowerThermalMode == PowerThermalMode.CONSERVE
            setDragArmed(dragging, triggerPop = false)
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
        dismissRadialQuickTools(immediate = true)
        // 用户主动展开/收起时做过渡动画：旧窗口先摘下来单独播放退场，再建新窗口播放入场。
        val outgoing = if (animate) detachPanelForTransition() else null
        removePanel(dismissDialog = dismissDialog)
        // 新窗口在 addView 之前就设为透明，第一帧不会以完整样子闪一下
        enteringWithTransition = outgoing != null
        // 横屏时按设置自动隐藏整块触控板（光标保留）；若用户主动锁定屏幕方向则豁免自动隐藏
        if (isAutoHiddenInLandscape()) {
            cursorView?.visibility = View.VISIBLE
            outgoing?.let { finishOutgoing(it) }
            enteringWithTransition = false
            scheduleTouchpadBgRelease()
            if (touchRing?.isIdle == true && !customSwipeArmed && !dragging) {
                removeTouchRing()
            }
            syncAccessibilityEventSubscription()
            return
        }
        if (prefs.minimized) {
            // 最小化悬浮球态不需要光标：切为 GONE 释放窗口 Surface 并安全丢弃预渲染位图引用
            resetPointerTouchTrackers()
            (cursorView as? CursorArrowView)?.resetDynamics()
            cursorView?.visibility = View.GONE
            (cursorView as? CursorArrowView)?.releaseCachedBitmap()
            addMiniDot()
            scheduleTouchpadBgRelease()
            if (touchRing?.isIdle == true && !customSwipeArmed && !dragging) {
                removeTouchRing()
            }
        } else {
            main.removeCallbacks(releaseTouchpadBgRunnable)
            cursorView?.visibility = View.VISIBLE
            addFullPanel()
        }
        syncAccessibilityEventSubscription()
        enteringWithTransition = false
        if (!dismissDialog && activeDialog?.isShowing == true && isFullPanelVisible()) {
            raiseCursorAboveOverlays()
        }
        if (touchRing != null) {
            touchRing?.clear()
            touchRingNeedsRaise = true
        }
        if (outgoing != null) playTransition(outgoing)
    }

    // ───────────────────────── 展开／收起过渡 ─────────────────────────

    private class Outgoing(val view: View, val lp: WindowManager.LayoutParams) {
        var finished = false
    }

    private var enteringWithTransition = false

    private val transitionInterpolator = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
    private val runningOutgoing = mutableListOf<View>()

    /** 把当前面板/悬浮球从状态里摘出来（窗口暂不移除），供退场动画使用。 */
    private fun detachPanelForTransition(): Outgoing? {
        stopPanelDeformation(resetVisuals = true)
        pendingPanelLayout = false
        passThroughSynced = false
        resetPinholeRegionState()
        val v = panel ?: return null
        val lp = panelParams ?: return null
        // 退场期间不再接收触摸，避免误触
        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        runCatching { wm.updateViewLayout(v, lp) }
        panel = null
        panelParams = null
        return Outgoing(v, lp)
    }

    private fun finishOutgoing(o: Outgoing) {
        if (o.finished) return
        o.finished = true
        o.view.animate().setListener(null).cancel()
        // 先让最后一帧变成全透明并提交，再移除窗口，避免系统拿到一张半透明快照
        o.view.alpha = 0f
        o.view.visibility = View.INVISIBLE
        if (!o.view.isAttachedToWindow) {
            runningOutgoing.remove(o.view)
            runCatching { wm.removeView(o.view) }
            return
        }
        o.view.postOnAnimation {
            if (runningOutgoing.remove(o.view) || o.view.isAttachedToWindow) {
                runCatching { wm.removeView(o.view) }
            }
        }
    }

    /** 当前所有退场中的窗口立即移除（服务销毁、息屏、重建时调用）。 */
    private fun cancelTransitions(immediate: Boolean = false) {
        runningOutgoing.toList().forEach { v ->
            v.animate().setListener(null).cancel()
            v.alpha = 0f
            v.visibility = View.INVISIBLE
            if (immediate) {
                runCatching { wm.removeViewImmediate(v) }.onFailure { runCatching { wm.removeView(v) } }
            } else {
                runCatching { wm.removeView(v) }
            }
        }
        runningOutgoing.clear()
    }

    /**
     * 面板 ⇄ 悬浮球：两者都朝对方所在的位置缩放。
     * 收起：面板缩向悬浮球并淡出，悬浮球从小弹出；展开：悬浮球缩小淡出，面板从悬浮球方向长出来。
     * 系统关闭动画时长缩放时直接落位，杜绝新窗口滞留在透明可触摸状态。
     */
    private fun playTransition(o: Outgoing) {
        val incoming = panel
        val inLp = panelParams
        val targetAlpha = if (incoming === miniBallView) ballRestingAlpha() else 1f
        runningOutgoing += o.view
        if (!ValueAnimator.areAnimatorsEnabled()) {
            finishOutgoing(o)
            if (incoming != null) {
                incoming.alpha = targetAlpha
                incoming.scaleX = 1f
                incoming.scaleY = 1f
            }
            return
        }
        // 两个窗口中心点（屏幕坐标）
        val outW = o.view.width.takeIf { it > 0 } ?: o.lp.width
        val outH = o.view.height.takeIf { it > 0 } ?: o.lp.height
        val outCx = o.lp.x + outW / 2f
        val outCy = o.lp.y + outH / 2f
        val collapsing = incoming == null || incoming === miniBallView

        // 退场：朝新窗口中心缩放
        val toward = if (inLp != null) {
            val inW = if (inLp.width > 0) inLp.width else outW
            val inH = if (inLp.height > 0) inLp.height else outH
            (inLp.x + inW / 2f) to (inLp.y + inH / 2f)
        } else outCx to outCy
        o.view.pivotX = (toward.first - o.lp.x).coerceIn(0f, outW.toFloat())
        o.view.pivotY = (toward.second - o.lp.y).coerceIn(0f, outH.toFloat())
        o.view.animate()
            .scaleX(if (collapsing) 0.2f else 0.6f)
            .scaleY(if (collapsing) 0.2f else 0.6f)
            .alpha(0f)
            .setDuration(if (collapsing) 220L else 140L)
            .setInterpolator(transitionInterpolator)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    finishOutgoing(o)
                }

                override fun onAnimationCancel(animation: Animator) {
                    finishOutgoing(o)
                }
            })
            .start()

        if (incoming == null || inLp == null) return
        incoming.alpha = 0f
        incoming.scaleX = if (collapsing) 0.4f else 0.2f
        incoming.scaleY = incoming.scaleX
        incoming.post {
            if (panel !== incoming) {
                return@post
            }
            if (!ValueAnimator.areAnimatorsEnabled()) {
                incoming.scaleX = 1f
                incoming.scaleY = 1f
                incoming.alpha = targetAlpha
                return@post
            }
            // 新窗口从旧窗口中心方向长出来
            incoming.pivotX = (outCx - inLp.x).coerceIn(0f, incoming.width.toFloat())
            incoming.pivotY = (outCy - inLp.y).coerceIn(0f, incoming.height.toFloat())
            incoming.animate()
                .scaleX(1f).scaleY(1f).alpha(targetAlpha)
                .setStartDelay(if (collapsing) 120L else 40L)
                .setDuration(if (collapsing) 200L else 260L)
                .setInterpolator(if (collapsing) OVERSHOOT_160 else transitionInterpolator)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (panel === incoming) {
                            incoming.scaleX = 1f
                            incoming.scaleY = 1f
                            incoming.alpha = targetAlpha
                        }
                    }

                    override fun onAnimationCancel(animation: Animator) {
                        if (panel === incoming) {
                            incoming.scaleX = 1f
                            incoming.scaleY = 1f
                            incoming.alpha = targetAlpha
                        }
                    }
                })
                .start()
        }
    }

    private fun removePanel(immediate: Boolean = false, dismissDialog: Boolean = true) {
        stopPanelDeformation(resetVisuals = false)
        removeBallHintPill(immediate = immediate)
        if (dismissDialog) {
            dismissActiveDialog()
            dismissRotationControlMenu(immediate = immediate)
            dismissRadialQuickTools(immediate = immediate)
        }
        pendingPanelLayout = false
        main.removeCallbacks(bgUpsampleRunnable)
        activeButtonCancelCallback?.invoke()
        activeButtonCancelCallback = null
        actionButtonDownCount = 0
        padArea?.let {
            PressFeedback.cancel(it)
            it.animate().cancel()
        }
        actionViews.forEach { PressFeedback.cancel(it) }
        padFingerDown = false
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
        miniBallView = null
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
        padArea = null
        padControlRect = ControlRect(0, 0, 0, 0)
        actionViews.clear()
        actionSlots.clear()
        main.removeCallbacks(delayedRestoreTouchRunnable)
        // 若上一笔穿透手势尚处于 50ms 延时等待（尚未调用系统 dispatchGesture），取消它时必须同步解锁 isDispatching，
        // 否则 isDispatching 将永久卡在 true，导致此后所有触控板点击/滑动/桌面点应用全部死锁无响应！
        pendingPassThroughDispatchRunnable?.let { pending ->
            main.removeCallbacks(pending)
            pendingPassThroughDispatchRunnable = null
            cancelGestureWatchdog()
            gestureDispatchGen++
            activeGestureItem = null
            isDispatching = false
            if (gestureQueue.isNotEmpty()) {
                main.post { drainGestureQueue() }
            }
        }
        main.removeCallbacks(ballHeavyPressRunnable)
        main.removeCallbacks(ballLongPressRunnable)
        main.removeCallbacks(ballLongSwipeHoldRunnable)
        main.removeCallbacks(ballLongSwipeRepeatRunnable)
        ballLongSwipeRepeatFired = false
        main.removeCallbacks(ballSingleTapRunnable)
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
        isDraggingBall = false
        ballLongPressTriggered = false
        ballMoved = false
        ballSwipeTracker.reset()
        movingPanel = false
        resizingPanel = false
        // 手指还按在旧触控板上时面板被重建（转屏 / 键盘弹出 / 改设置），旧窗口收不到 UP：
        // 这里把长按计时取消，已经展开的长按圆环收起，避免之后在新面板上误触发、圆环卡住。
        main.removeCallbacks(longPressRunnable)
        if (customSwipeArmed) touchRing?.release()
        customSwipeArmed = false
        padTouchIgnored = false
        // 新窗口本来就是可触摸的；同步清掉穿透标记与同步状态，避免重建后面板一直处于穿透态而忽略触摸。
        passThroughSynced = false
        isPassThroughActive = false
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
        val land = isLandscape()
        val storedX = prefs.getBallX(land)
        val storedY = prefs.getBallY(land)
        val position = if (storedX >= 0 && storedY >= 0) {
            clampFloatingBallPosition(storedX, storedY, size, screenW, screenH)
        } else {
            PanelPosition(screenW - size - dp(18), screenH / 2 - size / 2)
        }
        lp.x = position.x
        lp.y = position.y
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
            conservePower = currentPowerThermalMode == PowerThermalMode.CONSERVE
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
        val buttonCount = prefs.buttonCount
        val buttons = prefs.buttons
        buttons.take(buttonCount).forEachIndexed { slot, action ->
            val button = when (action) {
                PadAction.NONE -> return@forEachIndexed
                PadAction.MOVE_PANEL -> makeHandle(action.iconRes) { v, e -> handleMoveTouch(v, e) }
                    .also { it.contentDescription = getString(R.string.act_move_panel) }
                PadAction.RESIZE_PANEL -> makeHandle(action.iconRes) { v, e -> handleResizeTouch(v, e) }
                    .also { it.contentDescription = getString(R.string.act_resize_panel) }
                else -> makeActionButton(slot, action)
            }
            actionViews += button
            actionSlots += slot
            root.addView(button)
        }
        layoutControlChildren(root, widthPx, heightPx, updateAppearance = true, precomputedPalette = p, precomputedDark = dark)
        // 拖拽锁定进行中，但新面板上已经没有「拖拽锁定」键（被换掉了）：再也没法按第二下结束，
        // 而拖拽期间触控板不点击、不长按，等于整块失灵。直接结束拖拽（不注入手势）。
        if (dragging && PadAction.DRAG_LOCK !in buttons.take(buttonCount)) cancelDrag()
        if (dragging) refreshDragButtons(precomputedPalette = p, precomputedDark = dark)

        val lp = panelLayoutParams(widthPx, heightPx)
        if (enteringWithTransition) root.alpha = 0f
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

    /** 面板高度 = 当前宽度下最紧凑的网格高度 + 用户加的额外高度，不超过屏幕。 */
    private fun panelHeightFor(widthPx: Int, extraDp: Int = prefs.extraHeightDp): Int {
        val grid = controlGridHeight(widthPx, resources.displayMetrics.density, spacingPx(), prefs.buttonCount)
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
    ) {
        val density = resources.displayMetrics.density
        val buttonCount = prefs.buttonCount
        val layout = computeControlLayout(
            width, height, density, spacingPx(), buttonCount
        )
        padControlRect = layout.pad
        padCornerRadius = layout.button * 0.42f

        padArea?.let { applyRectParams(it, layout.pad) }

        val dark = precomputedDark ?: isDarkTheme()
        val p = if (updateAppearance) (precomputedPalette ?: palette(dark)) else null
        val buttons = prefs.buttons

        (padArea as? TouchpadSurfaceView)?.apply {
            cornerRadiusPx = padCornerRadius
            if (updateAppearance && p != null) {
                isDarkTheme = dark
                baseColor = p.padBg
                strokeColor = p.padStroke
                glassTintColor = p.padTint
                opacityPercent = prefs.opacityPercent
                bgFocusXPercent = prefs.touchpadBgFocusXPercent
                bgFocusYPercent = prefs.touchpadBgFocusYPercent
                if (cachedHasTouchpadBg && (
                        touchpadCustomBgBitmap == null ||
                            shouldUpsampleTouchpadBg(
                                padW = layout.pad.w,
                                padH = layout.pad.h,
                                loadedTargetW = touchpadBgDecodedTargetW,
                                loadedTargetH = touchpadBgDecodedTargetH,
                                reachedCeiling = touchpadBgReachedCeiling,
                            )
                        )
                ) {
                    loadTouchpadBgForRect(layout.pad.w, layout.pad.h)
                }
                customBackgroundBitmap = touchpadCustomBgBitmap
            }
        }

        val strokePx = dp(1).toFloat()
        val opacity = prefs.opacityPercent
        val standardIconPx = (layout.button * 0.56f).roundToInt()
        val minIconPx = dp(5)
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

            val maxIconPx = (minOf(rect.w, rect.h) - iconMarginPx).coerceAtLeast(minIconPx)
            val iconPx = minOf(standardIconPx, maxIconPx).coerceAtLeast(minIconPx)
            val padX = ((rect.w - iconPx) / 2).coerceAtLeast(0)
            val padY = ((rect.h - iconPx) / 2).coerceAtLeast(0)
            if (view.paddingLeft != padX || view.paddingTop != padY || view.paddingRight != padX || view.paddingBottom != padY) {
                view.setPadding(padX, padY, padX, padY)
            }
        }
        root.requestLayout()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addMiniDot() {
        if (prefs.hideFloatingBall) {
            panel = null
            panelParams = null
            return
        }
        val size = dp(prefs.floatingBallSizeDp.coerceIn(FLOATING_BALL_MIN_DP, FLOATING_BALL_MAX_DP))
        val ballColor = currentFloatingBallColor(isDarkTheme())
        val light = Color.luminance(ballColor) > 0.55f

        val ballSize = (size * 0.86f).roundToInt()
        val halo = (ballSize * 0.06f).roundToInt().coerceAtLeast(dp(1))

        // 外圈一道半透明光晕，在深/浅背景上都能看清；内圈是带细描边的实色圆
        val ring = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor((ballColor and 0x00FFFFFF) or 0x40000000)
        }
        ballDiscColors[0] = lighten(ballColor, 0.18f)
        ballDiscColors[1] = ballColor
        ballDiscColors[2] = darken(ballColor, 0.06f)
        val disc = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            ballDiscColors,
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke(maxOf(1, dp(1)), if (light) 0x33141413 else 0x55FAF9F5)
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

        val bg = View(this).apply {
            background = rippleBg
            isClickable = false
            isFocusable = false
        }
        val bgLp = FrameLayout.LayoutParams(ballSize, ballSize, Gravity.CENTER)

        val icon = ImageView(this).apply {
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

        val hubContainer = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            isClickable = false
            isFocusable = false
            // 抬高 Z 轴高于 6dp 卫星按钮且不投影方形轮廓，使原生展开的卫星按钮干净地从悬浮球本体背后弹出与收回
            outlineProvider = null
            translationZ = dp(7).toFloat()
            addView(bg, bgLp)
            addView(icon, iconLp)
        }
        val hubLp = FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.START)

        val dot = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            addView(hubContainer, hubLp)
            alpha = ballRestingAlpha()
            isClickable = true
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (!isPassThroughActive) {
                            v.isPressed = true
                            bg.isPressed = true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        bg.isPressed = false
                    }
                }
                handleBallTouch(v, e)
            }
            contentDescription = getString(R.string.floating_ball_content_description)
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
        panel = dot
        miniBallView = dot
        ballHubContainer = hubContainer
        ballBgView = bg
        ballIconView = icon
        panelParams = lp
        ballX = lp.x
        ballY = lp.y
        ballAnchorX = lp.x
        ballAnchorY = lp.y
        keepBallInBounds()
    }


    private fun ballRestingAlpha(): Float =
        resolveBallRestingAlpha(prefs.floatingBallOpacityPercent)

    /** 把颜色往白色方向提亮一点，用于渐变顶部。 */
    private fun lighten(color: Int, amount: Float): Int {
        fun ch(c: Int) = (c + (255 - c) * amount).roundToInt().coerceIn(0, 255)
        return Color.argb(Color.alpha(color), ch(Color.red(color)), ch(Color.green(color)), ch(Color.blue(color)))
    }

    private fun darken(color: Int, amount: Float): Int {
        fun ch(c: Int) = (c * (1f - amount)).roundToInt().coerceIn(0, 255)
        return Color.argb(Color.alpha(color), ch(Color.red(color)), ch(Color.green(color)), ch(Color.blue(color)))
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
                        if (isPassThroughActive) return@setOnTouchListener false
                        v.isPressed = true
                        haptic(v)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (isPassThroughActive && !movingPanel && !resizingPanel) return@setOnTouchListener false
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

        var cancelSelf: (() -> Unit)? = null

        val longPressRunnable = Runnable {
            if (!isDown || isPassThroughActive || !button.isAttachedToWindow) return@Runnable
            longPressFired = true
            isDown = false
            actionButtonDownCount = (actionButtonDownCount - 1).coerceAtLeast(0)
            if (activeButtonCancelCallback === cancelSelf) {
                activeButtonCancelCallback = null
            }
            button.isPressed = false
            if (cachedPressFeedback) {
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
            if (activeButtonCancelCallback === cancelSelf) {
                activeButtonCancelCallback = null
            }
            longPressFired = false
            button.isPressed = false
            if (releaseVisual && cachedPressFeedback) {
                PressFeedback.applyButtonRelease(button)
            }
        }
        cancelSelf = { resetState(true) }

        button.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                resetState(false)
            }
        })

        button.setOnTouchListener { v, event ->
            if (isPassThroughActive) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (isDown || v.isPressed) {
                            resetState(true)
                            flushCancelledTapsIfIdle()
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
                    if (cachedPressFeedback) {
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
                    if (!isDown) return@setOnTouchListener true
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    // 使用未形变屏幕矩形 + 容差（或原地微动 <= slop），免疫 PressFeedback 下沉、3D 倾斜及展开缩放动画期间的坐标偏移
                    val inside = isButtonReleaseWithinHitTarget(
                        event.rawX, event.rawY,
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
                        v.drawableHotspotChanged(event.x, event.y)
                    }
                    if (cachedPressFeedback) {
                        PressFeedback.applyButtonMove(v, event)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(longPressRunnable)
                    val wasDown = isDown
                    val wasLongPressed = longPressFired
                    if (isDown) {
                        isDown = false
                        actionButtonDownCount = (actionButtonDownCount - 1).coerceAtLeast(0)
                    }
                    if (activeButtonCancelCallback === cancelSelf) {
                        activeButtonCancelCallback = null
                    }
                    longPressFired = false
                    v.isPressed = false
                    if (cachedPressFeedback) {
                        PressFeedback.applyButtonRelease(v)
                    }
                    if (wasLongPressed) {
                        flushCancelledTapsIfIdle()
                        flushPendingBoundsRebuild()
                        return@setOnTouchListener true
                    }
                    if (wasDown) {
                        // 抬手同样采用未形变屏幕矩形 + 容差（或原地微动 <= slop），杜绝按在按键边缘或展开动画期被误判为出界而无响应
                        val inside = isButtonReleaseWithinHitTarget(
                            event.rawX, event.rawY,
                            downRawX, downRawY,
                            btnScreenLeft, btnScreenTop, btnWidth, btnHeight,
                            slop,
                        )
                        if (inside) {
                            v.performClick()
                            performAction(action)
                        }
                    }
                    flushCancelledTapsIfIdle()
                    flushPendingBoundsRebuild()
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    resetState(true)
                    flushCancelledTapsIfIdle()
                    flushPendingBoundsRebuild()
                    true
                }

                else -> isDown
            }
        }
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
            val list = replaceSlot(prefs.buttons, slot, picked, prefs.buttonCount)
            if (list == null) {
                toast(getString(R.string.need_move_key))
                return@build
            }
            prefs.buttons = list
            if (isFullPanelVisible()) {
                if (shouldDeferRebuildNow()) {
                    pendingBoundsRebuild = true
                } else {
                    buildPanel()
                }
            }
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
            pendingPanelLayout = false
            passThroughSynced = false
            isPassThroughActive = false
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
            pendingCursorLayout = false
            if (cv.isAttachedToWindow) {
                runCatching { wm.removeViewImmediate(cv) }.onFailure { runCatching { wm.removeView(cv) } }
            }
            runCatching { wm.addView(cv, cp) }
        }
        if (touchRing != null) {
            touchRingNeedsRaise = true
        }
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
        padTouchIgnored = false
        main.removeCallbacks(longPressRunnable)
        resetPointerTouchTrackers()
        (cursorView as? CursorArrowView)?.onPadTouchUp()
        if (customSwipeArmed) touchRing?.release()
        customSwipeArmed = false
        if (wasCustomSwipeArmed || pendingTouchableRegionUpdate || pinholeTrailingCommitScheduled) {
            if (isFullPanelVisible()) {
                flushPanelTouchableRegionNow(force = true)
            } else {
                scheduleTouchableRegionUpdate()
            }
        }
        if (wasDown && cachedPressFeedback) {
            padArea?.let { pad -> PressFeedback.applyPadRelease(pad) }
        }
    }

    private fun handlePadTouch(e: MotionEvent) {
        if (isPassThroughActive) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                cancelPadTouchState()
                flushCancelledTapsIfIdle()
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
                dp(cachedPadEdgeDeadZoneDp).toFloat(),
            )
        }
        if (padTouchIgnored) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                padTouchIgnored = false
                flushCancelledTapsIfIdle()
                flushPendingBoundsRebuild()
            }
            return
        }
        val panelX = panelLocationOnScreen[0]
        val panelY = panelLocationOnScreen[1]
        val normX: Float
        val normY: Float
        if (padControlRect.w > 0 && padControlRect.h > 0) {
            resolvePadNormalizedCoordsInto(
                padNormOut,
                e.rawX, e.rawY,
                panelX, panelY,
                padControlRect.x, padControlRect.y, padControlRect.w, padControlRect.h,
            )
            normX = padNormOut[0]
            normY = padNormOut[1]
        } else {
            val pad = padArea
            val w = pad?.width?.toFloat()?.coerceAtLeast(1f) ?: 1f
            val h = pad?.height?.toFloat()?.coerceAtLeast(1f) ?: 1f
            normX = ((e.x - w / 2f) / (w / 2f)).coerceIn(-1f, 1f)
            normY = ((e.y - h / 2f) / (h / 2f)).coerceIn(-1f, 1f)
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val eventTimeNs = motionEventTimeNs(e)
                padFingerDown = true
                if (cachedPressFeedback) {
                    padArea?.let { pad ->
                        PressFeedback.applyPadDown(pad, normX, normY, resources.displayMetrics.density)
                    }
                }
                downRawX = e.rawX; downRawY = e.rawY
                lastRawX = e.rawX; lastRawY = e.rawY
                downTime = eventTimeNs / 1_000_000L
                moved = false; longPressFired = false
                customSwipeArmed = false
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
                (cursorView as? CursorArrowView)?.onPadTouchDown(eventTimeNs, cachedLongPressMs.toLong())
                main.removeCallbacks(longPressRunnable)
                // 拖拽锁定期间触控板只移动光标，不点击、不长按
                if (!dragging) {
                    if (shouldScheduleLongPress(dragging = false)) {
                        main.postDelayed(longPressRunnable, cachedLongPressMs.toLong())
                    }
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (!padFingerDown) return
                val eventTimeNs = motionEventTimeNs(e)
                val density = resources.displayMetrics.density
                if (cachedPressFeedback) {
                    padArea?.let { pad ->
                        PressFeedback.applyPadMove(pad, normX, normY, density)
                    }
                }
                val dx = e.rawX - lastRawX
                val dy = e.rawY - lastRawY
                lastRawX = e.rawX; lastRawY = e.rawY
                if (abs(e.rawX - downRawX) > slop || abs(e.rawY - downRawY) > slop) {
                    if (!moved) {
                        moved = true
                        main.removeCallbacks(longPressRunnable)
                        (cursorView as? CursorArrowView)?.onPadMovedPastSlop()
                    }
                }
                val accel = pointerBallistics.onMove(
                    dxPx = dx,
                    dyPx = dy,
                    eventTimeNs = eventTimeNs,
                    density = density,
                    minMultiplier = cachedPointerAccelMinMul,
                    maxMultiplier = cachedPointerAccelMaxMul,
                    thresholdDpPerSec = cachedPointerAccelThresholdDpPerSec,
                )
                val effectiveGain = if (cachedPointerAccelEnabled) {
                    cachedSensitivity * accel
                } else {
                    cachedSensitivity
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
                if (cachedHaptics && cachedEdgeHaptics) {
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
                    if (cachedTouchRingEnabled) {
                        moveTouchRing(cursorX, cursorY)
                    }
                }
                if (dragging) {
                    appendTrailPoint(dragTrail, cursorX, cursorY, dp(4).toFloat())
                }
            }

            MotionEvent.ACTION_UP -> {
                val eventTimeNs = motionEventTimeNs(e)
                val eventTimeMs = eventTimeNs / 1_000_000L
                val wasDown = padFingerDown
                val wasCustomSwipeArmed = customSwipeArmed
                padFingerDown = false
                if (cachedPressFeedback) {
                    padArea?.let { pad ->
                        PressFeedback.applyPadRelease(pad)
                    }
                }
                main.removeCallbacks(longPressRunnable)
                val (vx, vy) = if (customSwipeArmed) {
                    swipeVelocityTracker.computeVelocity(eventTimeMs)
                } else {
                    0f to 0f
                }
                resetPointerTouchTrackers()
                (cursorView as? CursorArrowView)?.onPadTouchUp()
                if (!wasDown) {
                    customSwipeArmed = false
                    if (wasCustomSwipeArmed || pendingTouchableRegionUpdate || pinholeTrailingCommitScheduled) {
                        flushPanelTouchableRegionNow(force = true)
                    }
                    flushCancelledTapsIfIdle()
                    flushPendingBoundsRebuild()
                    return
                }
                val distance = kotlin.math.hypot(customSwipeEndX - customSwipeStartX, customSwipeEndY - customSwipeStartY)
                if (dragging) {
                    // 拖拽锁定期间圆环继续跟着光标，等第二次按拖拽锁定再收缩
                    customSwipeArmed = false
                    if (wasCustomSwipeArmed || pendingTouchableRegionUpdate || pinholeTrailingCommitScheduled) {
                        flushPanelTouchableRegionNow(force = true)
                    }
                    flushCancelledTapsIfIdle()
                    flushPendingBoundsRebuild()
                    return
                }
                val minSwipeDist = dp(CUSTOM_SWIPE_MIN_DISTANCE_DP).toFloat()
                val outcome = resolvePadTouchOutcome(longPressFired, moved, distance, minSwipeDist)
                // 松手即收缩：触控板长按松手时圆环立即收缩，不再在松手后强行多停留
                if (customSwipeArmed) touchRing?.release()
                when (outcome) {
                    PadTouchOutcome.CUSTOM_SWIPE -> customSwipeAt(
                        customSwipeStartX,
                        customSwipeStartY,
                        customSwipeEndX,
                        customSwipeEndY,
                        vx,
                        vy,
                    )
                    PadTouchOutcome.LONG_PRESS -> longPressAt(cursorX, cursorY, showFeedbackRing = false)
                    PadTouchOutcome.CLICK -> tapOrDouble()
                    PadTouchOutcome.MOVE_ONLY -> Unit
                }
                customSwipeArmed = false
                if ((outcome == PadTouchOutcome.MOVE_ONLY || wasCustomSwipeArmed) &&
                    outcome != PadTouchOutcome.CUSTOM_SWIPE &&
                    (wasCustomSwipeArmed || pendingTouchableRegionUpdate || pinholeTrailingCommitScheduled)
                ) {
                    flushPanelTouchableRegionNow(force = true)
                }
                flushCancelledTapsIfIdle()
                flushPendingBoundsRebuild()
            }

            MotionEvent.ACTION_CANCEL -> {
                motionEventTimeNs(e)
                cancelPadTouchState()
                flushCancelledTapsIfIdle()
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
        tapAt(cursorX, cursorY)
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
            if (root == null || root === miniBallView) {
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
                    pendingPanelLayout = true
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
            pendingTouchableRegionUpdate = true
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

    private fun handleMoveTouch(v: View, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelPanelGlide(persistPosition = false)
                syncScreenBoundsIfChanged(rebuildNow = false)
                movingPanel = true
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
            MotionEvent.ACTION_MOVE -> if (movingPanel) {
                val lp = panelParams ?: return true
                val panelW = panel?.width ?: 0
                val panelH = panel?.height ?: 0
                val maxX = (screenW - panelW.coerceAtLeast(0)).coerceAtLeast(0).toFloat()
                val maxY = (screenH - panelH.coerceAtLeast(0)).coerceAtLeast(0).toFloat()
                val clampedX = (movingPanelX + (e.rawX - movingFromX)).coerceIn(0f, maxX)
                val clampedY = (movingPanelY + (e.rawY - movingFromY)).coerceIn(0f, maxY)
                val nextX = clampCoordToScreen(movingPanelX + (e.rawX - movingFromX).roundToInt(), panelW, screenW)
                val nextY = clampCoordToScreen(movingPanelY + (e.rawY - movingFromY).roundToInt(), panelH, screenH)
                if (lp.x != nextX || lp.y != nextY) {
                    lp.x = nextX
                    lp.y = nextY
                    pendingPanelLayout = true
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
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (movingPanel) {
                    movingPanel = false
                    moveSmoothedVx = 0f
                    moveSmoothedVy = 0f
                    val isUp = e.actionMasked == MotionEvent.ACTION_UP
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
                            if (pendingPanelLayout) scheduleLayoutFlush()
                            startPanelDeformationLoop()
                        } else {
                            moveSubPixelX = 0f
                            moveSubPixelY = 0f
                            pendingTouchableRegionUpdate = true
                            flushPendingLayoutsNow()
                            stopPanelDeformation(resetVisuals = true)
                        }
                    }
                }
                flushCancelledTapsIfIdle()
                flushPendingBoundsRebuild()
            }
        }
        return true
    }

    private fun handleResizeTouch(v: View, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelPanelGlide(persistPosition = true)
                syncScreenBoundsIfChanged(rebuildNow = false)
                stopPanelDeformation(resetVisuals = true)
                resizingPanel = true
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
            MotionEvent.ACTION_MOVE -> if (resizingPanel) {
                val density = resources.displayMetrics.density
                val widthRange = controlWidthRange(screenW, density)
                val width = resizePanelWidth(
                    resizingPanelWidth,
                    (e.rawX - resizingFromX).roundToInt(),
                    widthRange.first,
                    widthRange.last,
                )
                // 横向拖动改宽度（按钮跟着缩放），纵向拖动只改触控板的额外高度
                val extraDp = (resizingPanelHeight +
                    ((e.rawY - resizingFromY) / density).roundToInt())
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
                    pendingPanelLayout = true
                    scheduleLayoutFlush()
                }
                onPanelResized?.invoke(widthDp, extraDp)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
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
                flushCancelledTapsIfIdle()
                flushPendingBoundsRebuild()
            }
        }
        return true
    }

    private fun snapBallBackToAnchor(onComplete: (() -> Unit)? = null) {
        ballSnapAnimator?.cancel()
        val lp = panelParams ?: return
        val startX = lp.x
        val startY = lp.y
        val targetX = ballAnchorX
        val targetY = ballAnchorY

        if (!radialMenuBoundToBall) {
            resetBallDeformation(animated = ValueAnimator.areAnimatorsEnabled(), duration = 220L)
        }

        if (startX == targetX && startY == targetY) {
            onComplete?.invoke()
            return
        }

        if (!ValueAnimator.areAnimatorsEnabled()) {
            lp.x = targetX
            lp.y = targetY
            pendingPanelLayout = false
            panel?.let { runCatching { wm.updateViewLayout(it, lp) } }
            onComplete?.invoke()
            return
        }

        val size = currentBallFrameSizePx()
        var cancelled = false
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200L
            interpolator = OVERSHOOT_125
            addUpdateListener { va ->
                if (cancelled) return@addUpdateListener
                val frac = (va.animatedValue as? Float) ?: va.animatedFraction
                val p = panelParams ?: return@addUpdateListener
                val curX = (startX + (targetX - startX) * frac).roundToInt()
                val curY = (startY + (targetY - startY) * frac).roundToInt()
                val cx = clampCoordToScreen(curX, size, screenW)
                val cy = clampCoordToScreen(curY, size, screenH)
                if (p.x != cx || p.y != cy) {
                    p.x = cx
                    p.y = cy
                    pendingPanelLayout = true
                    scheduleLayoutFlush()
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (ballSnapAnimator === animation) {
                        ballSnapAnimator = null
                    }
                    if (cancelled) return
                    val hadPending = pendingPanelLayout
                    pendingPanelLayout = false
                    val p = panelParams
                    if (p != null && (hadPending || p.x != targetX || p.y != targetY)) {
                        p.x = targetX
                        p.y = targetY
                        panel?.let { runCatching { wm.updateViewLayout(it, p) } }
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

    private fun cancelBallTouchState() {
        main.removeCallbacks(ballHeavyPressRunnable)
        main.removeCallbacks(ballLongPressRunnable)
        main.removeCallbacks(ballLongSwipeHoldRunnable)
        main.removeCallbacks(ballLongSwipeRepeatRunnable)
        ballLongSwipeRepeatFired = false
        main.removeCallbacks(ballSingleTapRunnable)
        flushPendingLayoutsNow()
        ballTouchDown = false
        ballActivePointerId = MotionEvent.INVALID_POINTER_ID
        miniBallView?.isPressed = false
        ballBgView?.isPressed = false
        isWaitingForBallDoubleTap = false
        ballDoubleTapArmed = false
        ballHeavyPressArmed = false
        ballHeavyPressCancelled = false
        ballLongSwipeScaleBoost = 1f
        ballSwipePopAnimating = false
        ballSwipeTracker.reset()
        hideBallGestureHint(animated = true, durationMs = 120L)
        dismissRadialQuickTools(immediate = true)
        resetBallDeformation(animated = true, duration = 180L)
        if (isDraggingBall) {
            isDraggingBall = false
            ballDragLastTimeNs = 0L
            ballDragHoverSettled = true
            ballBgView?.animate()?.cancel()
            ballIconView?.animate()?.cancel()
            ballBgView?.animate()?.rotation(0f)?.scaleX(1f)?.scaleY(1f)?.setDuration(180)?.start()
            ballIconView?.animate()?.rotation(0f)?.translationX(0f)?.translationY(0f)?.scaleX(1f)?.scaleY(1f)?.setDuration(180)?.start()
            keepBallInBounds()
        } else {
            snapBallBackToAnchor()
        }
        ballLongPressTriggered = false
        ballMoved = false
    }

    /**
     * 关闭悬浮球手势时的极简模式：
     * - 点击悬浮球直接展开触控板（0ms 延迟，无需等待双击超时）；
     * - 拖动悬浮球直接实时移动位置（无需长按触发，无阻尼手势判定与误触发）。
     */
    private fun handleSimpleBallTouch(v: View, e: MotionEvent): Boolean {
        val slop = resolveBallTapSlopPx(cachedScaledTouchSlopPx, dp(10).toFloat())
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                ballTouchDown = true
                ballActivePointerId = e.getPointerId(0)
                ballSnapAnimator?.cancel()
                ballSnapAnimator = null
                resetBallDeformation(animated = false)
                ballMoved = false
                ballFromX = e.rawX
                ballFromY = e.rawY
                val land = isLandscape()
                ballDragStartX = panelParams?.x ?: prefs.getBallX(land).coerceAtLeast(0)
                ballDragStartY = panelParams?.y ?: prefs.getBallY(land).coerceAtLeast(0)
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
                if (!ballMoved && kotlin.math.hypot(dx, dy) >= slop) {
                    ballMoved = true
                }
                if (ballMoved) {
                    val size = currentBallFrameSizePx()
                    val cx = clampCoordToScreen(ballDragStartX + dx.roundToInt(), size, screenW)
                    val cy = clampCoordToScreen(ballDragStartY + dy.roundToInt(), size, screenH)
                    panelParams?.let { lp ->
                        if (lp.x != cx || lp.y != cy) {
                            lp.x = cx
                            lp.y = cy
                            pendingPanelLayout = true
                            scheduleLayoutFlush()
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
                    flushPendingLayoutsNow()
                    if (!ballMoved) {
                        v.performClick()
                        haptic()
                        toggleMinimize()
                    } else {
                        keepBallInBounds()
                    }
                    ballMoved = false
                    flushCancelledTapsIfIdle()
                    flushPendingBoundsRebuild()
                }
            }
            MotionEvent.ACTION_UP -> {
                val wasDown = ballTouchDown
                ballTouchDown = false
                ballActivePointerId = MotionEvent.INVALID_POINTER_ID
                flushPendingLayoutsNow()
                if (wasDown) {
                    if (!ballMoved) {
                        v.performClick()
                        haptic()
                        toggleMinimize()
                    } else {
                        keepBallInBounds()
                    }
                }
                ballMoved = false
                flushCancelledTapsIfIdle()
                flushPendingBoundsRebuild()
            }
            MotionEvent.ACTION_CANCEL -> {
                ballTouchDown = false
                ballActivePointerId = MotionEvent.INVALID_POINTER_ID
                ballMoved = false
                flushPendingLayoutsNow()
                keepBallInBounds()
                flushCancelledTapsIfIdle()
                flushPendingBoundsRebuild()
            }
        }
        return true
    }

    private fun finishBallTouchUp(v: View, e: MotionEvent, releaseRawX: Float, releaseRawY: Float) {
        main.removeCallbacks(ballHeavyPressRunnable)
        main.removeCallbacks(ballLongPressRunnable)
        main.removeCallbacks(ballLongSwipeHoldRunnable)
        main.removeCallbacks(ballLongSwipeRepeatRunnable)
        val repeatFiredBeforeRelease = ballLongSwipeRepeatFired
        ballLongSwipeRepeatFired = false
        val wasDown = ballTouchDown
        ballTouchDown = false
        ballActivePointerId = MotionEvent.INVALID_POINTER_ID
        flushPendingLayoutsNow()
        if (ballHintLastStage != BALL_HINT_STAGE_CANCELLED) {
            hideBallGestureHint(animated = true, durationMs = 120L)
        }
        if (!wasDown) {
            ballHeavyPressArmed = false
            ballHeavyPressCancelled = false
            ballDoubleTapArmed = false
            if (!radialMenuBoundToBall) {
                setBallIconRes(R.drawable.ic_lu_touchpad)
                setBallRingHighlight(BALL_RING_ALPHA_REST)
            }
            flushCancelledTapsIfIdle()
            flushPendingBoundsRebuild()
            return
        }
        if (radialMenuDragSession) {
            val hoveredIdx = radialMenuHoveredIndex
            val enteredItem = radialMenuDragEnteredItem
            radialMenuDragSession = false
            ballLongPressTriggered = false
            ballHeavyPressArmed = false
            ballHeavyPressCancelled = false
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            ballLongSwipeScaleBoost = 1f
            ballSwipePopAnimating = false
            if (!radialMenuBoundToBall) {
                resetBallDeformation(animated = true, duration = 180L)
                setBallRingHighlight(BALL_RING_ALPHA_REST)
                setBallIconRes(R.drawable.ic_lu_touchpad)
                snapBallBackToAnchor()
            }
            if (hoveredIdx in radialMenuActions.indices) {
                val chosen = radialMenuActions[hoveredIdx]
                executeRadialMenuAction(
                    action = chosen,
                    sourceView = radialMenuButtonViews.getOrNull(hoveredIdx),
                    fromDragRelease = true,
                    actionIndex = hoveredIdx,
                )
            } else if (cachedBallRadialInteractionMode == BallRadialInteractionMode.HYBRID && !enteredItem) {
                transitionRadialMenuToTapMode()
            } else {
                ballHapticCancel()
                dismissRadialQuickTools(immediate = false)
            }
            flushCancelledTapsIfIdle()
            flushPendingBoundsRebuild()
            return
        }
        val dx = releaseRawX - ballFromX
        val dy = releaseRawY - ballFromY
        val lockedDir = ballSwipeTracker.activeDirection
        val effectiveDist = resolveBallEffectiveSwipeDistPx(dx, dy, lockedDir, cachedBallSwipeTrackMode)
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
            keepBallInBounds()
        } else if (ballLongPressTriggered) {
            ballLongPressTriggered = false
            ballHeavyPressArmed = false
            ballHeavyPressCancelled = false
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            snapBallBackToAnchor()
        } else if (ballHeavyPressCancelled) {
            ballHeavyPressCancelled = false
            ballHeavyPressArmed = false
            main.removeCallbacks(ballSingleTapRunnable)
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            snapBallBackToAnchor()
        } else if (ballHeavyPressArmed) {
            ballHeavyPressArmed = false
            main.removeCallbacks(ballSingleTapRunnable)
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            val act = cachedBallActionHeavyPress
            snapBallBackToAnchor()
            if (act != PadAction.NONE && act != PadAction.MOVE_BALL) {
                if (act != PadAction.DRAG_LOCK) hapticRelease(miniBallView)
                performAction(act, withHaptic = false)
            }
        } else if (ballSwipeTracker.isCancelledByReturn) {
            // 用户拖回中心打断手势：不触发滑动动作，也不触发点击，平滑复位
            main.removeCallbacks(ballSingleTapRunnable)
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            ballSwipeTracker.reset()
            snapBallBackToAnchor()
        } else if (ballSwipeTracker.stage == BallSwipeStage.LONG) {
            main.removeCallbacks(ballSingleTapRunnable)
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false
            val dir = lockedDir ?: resolveBallSwipeDirection(
                dx = dx,
                dy = dy,
                diagonalEnabled = cachedBallDiagonalSwipesEnabled,
                trackMode = cachedBallSwipeTrackMode,
                smartSectorsEnabled = cachedBallSwipeSmartSectors,
                activeDirectionMask = cachedBallActiveDirectionMask,
                cardinalSectorDeg = cachedBallSwipeCardinalSectorDeg,
                currentLockedOrActiveDir = null,
            )
            val longAct = resolveCachedBallLongSwipeAction(dir)
            ballSwipeTracker.reset()
            snapBallBackToAnchor()
            if (shouldSuppressBallReleaseActionAfterRepeat(repeatFiredBeforeRelease)) {
                // 持续触发会话已执行过动作：抬手不再补发，避免重复
            } else if (longAct != PadAction.NONE) {
                if (longAct != PadAction.DRAG_LOCK) hapticRelease(miniBallView)
                performAction(longAct, withHaptic = false)
            }
        } else if (ballSwipeTracker.hasArmedSwipe || effectiveDist >= swipeThreshold) {
            main.removeCallbacks(ballSingleTapRunnable)
            isWaitingForBallDoubleTap = false
            ballDoubleTapArmed = false

            if (shouldSuppressBallReleaseActionAfterRepeat(repeatFiredBeforeRelease)) {
                // 持续触发后抬手时手指微回拉回 SHORT：不得误触短滑或补发长滑
                ballSwipeTracker.reset()
                snapBallBackToAnchor()
                flushCancelledTapsIfIdle()
                flushPendingBoundsRebuild()
                return
            }
            val dir = resolveBallSwipeDirection(
                dx = dx,
                dy = dy,
                diagonalEnabled = cachedBallDiagonalSwipesEnabled,
                trackMode = cachedBallSwipeTrackMode,
                smartSectorsEnabled = cachedBallSwipeSmartSectors,
                activeDirectionMask = cachedBallActiveDirectionMask,
                cardinalSectorDeg = cachedBallSwipeCardinalSectorDeg,
                currentLockedOrActiveDir = lockedDir,
            )
            val longAct = resolveCachedBallLongSwipeAction(dir)
            val promoteLong = shouldPromoteBallSwipeToLongOnRelease(
                mode = cachedBallLongSwipeMode,
                hasLongAction = longAct != PadAction.NONE,
                distPx = effectiveDist,
                longThresholdPx = ballSwipeTracker.longThresholdFor(dir),
            )
            val act = if (promoteLong) longAct else resolveCachedBallShortSwipeAction(dir)
            ballSwipeTracker.reset()
            snapBallBackToAnchor()
            if (act != PadAction.NONE) {
                if (act != PadAction.DRAG_LOCK) {
                    if (promoteLong) hapticLatch(miniBallView) else haptic(miniBallView)
                }
                performAction(act, withHaptic = false)
            }
        } else if (
            shouldTreatBallReleaseAsDoubleTap(
                doubleTapArmed = ballDoubleTapArmed,
                hasArmedSwipe = ballSwipeTracker.hasArmedSwipe,
                isCancelledByReturn = ballSwipeTracker.isCancelledByReturn,
                distPx = effectiveDist,
                swipeThresholdPx = swipeThreshold,
            )
        ) {
            // 第二次点击抬起（已锁定双击且未达到滑动阈值）：立即震动并触发双击动作
            ballDoubleTapArmed = false
            main.removeCallbacks(ballSingleTapRunnable)
            isWaitingForBallDoubleTap = false
            v.performClick()
            snapBallBackToAnchor()
            val doubleAction = cachedBallActionDoubleTap
            if (doubleAction != PadAction.NONE) {
                if (doubleAction != PadAction.DRAG_LOCK) haptic(miniBallView)
                performAction(doubleAction, withHaptic = false)
            }
        } else if (
            shouldTreatBallReleaseAsSingleTap(
                hasArmedSwipe = ballSwipeTracker.hasArmedSwipe,
                isCancelledByReturn = ballSwipeTracker.isCancelledByReturn,
                distPx = effectiveDist,
                swipeThresholdPx = swipeThreshold,
            )
        ) {
            ballDoubleTapArmed = false
            v.performClick()
            snapBallBackToAnchor()
            val doubleAction = cachedBallActionDoubleTap
            val singleAction = cachedBallActionSingleTap
            if (doubleAction == PadAction.NONE) {
                // 未开启双击功能：单击完全零延迟，立即震动并触发动作
                if (singleAction != PadAction.NONE) {
                    if (singleAction != PadAction.DRAG_LOCK) haptic(miniBallView)
                    performAction(singleAction, withHaptic = false)
                }
            } else {
                // 第一次点击抬起：仅在绑定单击动作时立即震动（消除感知延迟），并按是否绑定单击使用最优双击窗口
                if (singleAction != PadAction.NONE) {
                    haptic(miniBallView)
                }
                val timeoutMs = resolveBallDoubleTapTimeoutMs(singleAction)
                lastBallTapTime = e.eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
                isWaitingForBallDoubleTap = true
                main.removeCallbacks(ballSingleTapRunnable)
                main.postDelayed(ballSingleTapRunnable, timeoutMs)
            }
        } else {
            // 兜底：平滑复位
            ballDoubleTapArmed = false
            main.removeCallbacks(ballSingleTapRunnable)
            isWaitingForBallDoubleTap = false
            snapBallBackToAnchor()
        }
        flushCancelledTapsIfIdle()
        flushPendingBoundsRebuild()
    }

    private fun handleBallTouch(v: View, e: MotionEvent): Boolean {
        if (isPassThroughActive) {
            when (e.actionMasked) {
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (ballTouchDown ||
                        isDraggingBall ||
                        ballLongPressTriggered ||
                        ballHeavyPressArmed ||
                        ballHeavyPressCancelled ||
                        isWaitingForBallDoubleTap ||
                        ballDoubleTapArmed
                    ) {
                        cancelBallTouchState()
                        flushCancelledTapsIfIdle()
                        flushPendingBoundsRebuild()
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
            syncScreenBoundsIfChanged(rebuildNow = false)
        }
        if (!cachedBallGesturesEnabled) {
            return handleSimpleBallTouch(v, e)
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                ballTouchDown = true
                ballActivePointerId = e.getPointerId(0)
                main.removeCallbacks(ballHeavyPressRunnable)
                main.removeCallbacks(ballLongPressRunnable)
                main.removeCallbacks(ballLongSwipeHoldRunnable)
                main.removeCallbacks(ballLongSwipeRepeatRunnable)
                ballLongSwipeRepeatFired = false
                ballSnapAnimator?.cancel()
                ballSnapAnimator = null
                ballHeavyPressArmed = false
                ballHeavyPressCancelled = false
                ballLongSwipeScaleBoost = 1f
                ballSwipePopAnimating = false
                ballSwipeVisualPulled = false
                lastBallSwipeDx = 0f
                lastBallSwipeDy = 0f
                hideBallGestureHint(animated = false)
                resetBallDeformation(animated = false)
                if (!radialMenuBoundToBall) {
                    setBallIconRes(R.drawable.ic_lu_touchpad)
                }
                if (ballAnchorX == 0 && ballAnchorY == 0 && ((panelParams?.x ?: 0) != 0 || (panelParams?.y ?: 0) != 0)) {
                    val land = isLandscape()
                    ballAnchorX = panelParams?.x ?: prefs.getBallX(land).coerceAtLeast(0)
                    ballAnchorY = panelParams?.y ?: prefs.getBallY(land).coerceAtLeast(0)
                }
                panelParams?.let { lp ->
                    if (lp.x != ballAnchorX || lp.y != ballAnchorY) {
                        lp.x = ballAnchorX
                        lp.y = ballAnchorY
                        panel?.let { runCatching { wm.updateViewLayout(it, lp) } }
                    }
                }

                val density = resources.displayMetrics.density
                val ballSize = currentBallFrameSizePx()
                val swipeThreshold = maxOf(16f * density, ballSize * 0.4f)
                val cancelThreshold = resolveBallCancelThreshold(swipeThreshold, 8f * density)
                val minGapPx = BALL_LONG_SWIPE_MIN_GAP_DP * density
                val longUpPx = resolveBallLongSwipeThresholdPx(swipeThreshold, cachedBallLongSwipeDistanceDpUp * density, minGapPx)
                val retractUpPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longUpPx)
                val longDownPx = resolveBallLongSwipeThresholdPx(swipeThreshold, cachedBallLongSwipeDistanceDpDown * density, minGapPx)
                val retractDownPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longDownPx)
                val longLeftPx = resolveBallLongSwipeThresholdPx(swipeThreshold, cachedBallLongSwipeDistanceDpLeft * density, minGapPx)
                val retractLeftPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longLeftPx)
                val longRightPx = resolveBallLongSwipeThresholdPx(swipeThreshold, cachedBallLongSwipeDistanceDpRight * density, minGapPx)
                val retractRightPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longRightPx)
                val longUpLeftPx = resolveBallLongSwipeThresholdPx(swipeThreshold, cachedBallLongSwipeDistanceDpUpLeft * density, minGapPx)
                val retractUpLeftPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longUpLeftPx)
                val longUpRightPx = resolveBallLongSwipeThresholdPx(swipeThreshold, cachedBallLongSwipeDistanceDpUpRight * density, minGapPx)
                val retractUpRightPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longUpRightPx)
                val longDownLeftPx = resolveBallLongSwipeThresholdPx(swipeThreshold, cachedBallLongSwipeDistanceDpDownLeft * density, minGapPx)
                val retractDownLeftPx = resolveBallLongSwipeRetractThresholdPx(swipeThreshold, longDownLeftPx)
                val longDownRightPx = resolveBallLongSwipeThresholdPx(swipeThreshold, cachedBallLongSwipeDistanceDpDownRight * density, minGapPx)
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
                val timeoutMs = resolveBallDoubleTapTimeoutMs(cachedBallActionSingleTap)
                ballDoubleTapArmed = isBallSecondTapDownWithinWindow(
                    isWaitingForDoubleTap = isWaitingForBallDoubleTap,
                    lastTapUpMs = lastBallTapTime,
                    secondTapDownMs = downNow,
                    timeoutMs = timeoutMs,
                    graceMs = BALL_DOUBLE_TAP_GRACE_MS,
                )
                if (isWaitingForBallDoubleTap) {
                    main.removeCallbacks(ballSingleTapRunnable)
                    isWaitingForBallDoubleTap = false
                }
                if (shouldScheduleBallHeavyPress(cachedBallScheduledHeavyPressMs, ballDoubleTapArmed)) {
                    main.postDelayed(ballHeavyPressRunnable, cachedBallScheduledHeavyPressMs)
                }
                if (cachedBallScheduledLongPressMs > 0L) {
                    main.postDelayed(ballLongPressRunnable, cachedBallScheduledLongPressMs)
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
                if (radialMenuDragSession) {
                    updateRadialDragHover(curRawX, curRawY)
                    return true
                }
                val dx = curRawX - ballFromX
                val dy = curRawY - ballFromY
                lastBallSwipeDx = dx
                lastBallSwipeDy = dy
                val dist = kotlin.math.hypot(dx, dy)
                val density = resources.displayMetrics.density
                val rawSlop = resolveBallTapSlopPx(cachedScaledTouchSlopPx, 10f * density)
                val swipeThreshold = ballSwipeTracker.swipeThresholdPx
                val slop = if (swipeThreshold > 0f) minOf(rawSlop, swipeThreshold * 0.8f) else rawSlop

                if (isDraggingBall) {
                    val size = currentBallFrameSizePx()
                    val cx = clampCoordToScreen(ballDragStartX + dx.roundToInt(), size, screenW)
                    val cy = clampCoordToScreen(ballDragStartY + dy.roundToInt(), size, screenH)
                    panelParams?.let { lp ->
                        if (lp.x != cx || lp.y != cy) {
                            lp.x = cx
                            lp.y = cy
                            pendingPanelLayout = true
                            scheduleLayoutFlush()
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

                            val speed = kotlin.math.hypot(ballDragVelocityX, ballDragVelocityY)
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
                    // 二阶非拖拽动作已触发或一阶重按已滑出取消：保持静默等待抬手
                } else if (ballHeavyPressArmed) {
                    if (cachedBallActionHeavyPress == PadAction.MOVE_BALL) {
                        if (dist > slop) {
                            ballHeavyPressArmed = false
                            ballMoved = true
                            main.removeCallbacks(ballLongPressRunnable)
                            enterBallDragMode(curRawX, curRawY)
                            val size = currentBallFrameSizePx()
                            val cx = clampCoordToScreen(ballDragStartX + dx.roundToInt(), size, screenW)
                            val cy = clampCoordToScreen(ballDragStartY + dy.roundToInt(), size, screenH)
                            panelParams?.let { lp ->
                                if (lp.x != cx || lp.y != cy) {
                                    lp.x = cx
                                    lp.y = cy
                                    pendingPanelLayout = true
                                    scheduleLayoutFlush()
                                }
                            }
                        }
                    } else if (isBallRadialMenuAction(cachedBallActionHeavyPress)) {
                        if (dist > slop) {
                            main.removeCallbacks(ballLongPressRunnable)
                            ballHeavyPressArmed = false
                            ballMoved = true
                            ballLongPressTriggered = true
                            hideBallGestureHint(animated = false)
                            val startDrag = cachedBallRadialInteractionMode != BallRadialInteractionMode.TAP_ONLY
                            showRadialQuickTools(
                                dragSession = startDrag,
                                kind = radialKindForAction(cachedBallActionHeavyPress),
                            )
                            if (startDrag) {
                                updateRadialDragHover(curRawX, curRawY)
                            }
                        }
                    } else {
                        val armedSlop = resolveBallArmedPressCancelSlopPx(slop, 18f * density)
                        if (dist > armedSlop) {
                            ballHeavyPressArmed = false
                            ballHeavyPressCancelled = true
                            ballMoved = true
                            main.removeCallbacks(ballLongPressRunnable)
                            ballHapticCancel()
                            showBallCancelledHint()
                            resetBallDeformation(animated = true, duration = 140L)
                        }
                    }
                } else {
                    if (shouldCancelBallLongPress(dist, slop) && !ballMoved) {
                        ballMoved = true
                        main.removeCallbacks(ballHeavyPressRunnable)
                        main.removeCallbacks(ballLongPressRunnable)
                    }

                    val size = currentBallFrameSizePx()
                    val lockedDir = ballSwipeTracker.activeDirection
                    val dir = resolveBallSwipeDirection(
                        dx = dx,
                        dy = dy,
                        diagonalEnabled = cachedBallDiagonalSwipesEnabled,
                        trackMode = cachedBallSwipeTrackMode,
                        smartSectorsEnabled = cachedBallSwipeSmartSectors,
                        activeDirectionMask = cachedBallActiveDirectionMask,
                        cardinalSectorDeg = cachedBallSwipeCardinalSectorDeg,
                        currentLockedOrActiveDir = lockedDir,
                    )
                    val effectiveDist = resolveBallEffectiveSwipeDistPx(dx, dy, lockedDir, cachedBallSwipeTrackMode)
                    val longAct = resolveCachedBallLongSwipeAction(dir)
                    val hasLongAct = longAct != PadAction.NONE
                    val allowDistanceLong = shouldAllowBallLongSwipeDistance(cachedBallLongSwipeMode)
                    val transition = ballSwipeTracker.updateMove(effectiveDist, dir, hasLongAct, allowDistanceLong)
                    when (transition) {
                        BallSwipeTransition.ENTERED_SHORT,
                        BallSwipeTransition.DIRECTION_CHANGED_IN_SHORT -> {
                            main.removeCallbacks(ballLongSwipeHoldRunnable)
                            main.removeCallbacks(ballLongSwipeRepeatRunnable)
                            ballLongSwipeScaleBoost = 1f
                            setBallRingHighlight(BALL_RING_ALPHA_REST)
                            val shortAct = resolveCachedBallShortSwipeAction(dir)
                            setBallIconRes(if (shortAct != PadAction.NONE) shortAct.iconRes else R.drawable.ic_lu_touchpad)
                            if (transition == BallSwipeTransition.DIRECTION_CHANGED_IN_SHORT &&
                                cachedBallSwipeTrackMode == BallSwipeTrackMode.MAGNETIC
                            ) {
                                hapticEdgeTick(miniBallView)
                            }
                            showBallSwipeShortHint(dir, shortAct, longAct)
                            if (hasLongAct && isBallHoldUpgradeAllowed(dir, size, density)) {
                                main.postDelayed(ballLongSwipeHoldRunnable, resolveCachedBallLongSwipeHoldMs(dir).toLong())
                            }
                        }
                        BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
                        BallSwipeTransition.DIRECTION_CHANGED_IN_LONG -> {
                            main.removeCallbacks(ballLongSwipeHoldRunnable)
                            ballLongSwipeScaleBoost = 1.08f
                            setBallRingHighlight(BALL_RING_ALPHA_STAGE2)
                            setBallIconRes(longAct.iconRes)
                            hapticLatch(miniBallView)
                            showBallSwipeLongHint(dir, longAct)
                            startBallLongSwipeRepeatIfEnabled(dir, longAct)
                        }
                        BallSwipeTransition.RETRACTED_TO_SHORT -> {
                            main.removeCallbacks(ballLongSwipeHoldRunnable)
                            main.removeCallbacks(ballLongSwipeRepeatRunnable)
                            ballLongSwipeScaleBoost = 1f
                            setBallRingHighlight(BALL_RING_ALPHA_REST)
                            val shortAct = resolveCachedBallShortSwipeAction(dir)
                            setBallIconRes(if (shortAct != PadAction.NONE) shortAct.iconRes else R.drawable.ic_lu_touchpad)
                            hapticEdgeTick(miniBallView)
                            showBallSwipeShortHint(dir, shortAct, longAct)
                            if (hasLongAct && isBallHoldUpgradeAllowed(dir, size, density)) {
                                main.postDelayed(ballLongSwipeHoldRunnable, resolveCachedBallLongSwipeHoldMs(dir).toLong())
                            }
                        }
                        BallSwipeTransition.CANCELLED_BY_RETURN -> {
                            main.removeCallbacks(ballLongSwipeHoldRunnable)
                            main.removeCallbacks(ballLongSwipeRepeatRunnable)
                            ballLongSwipeScaleBoost = 1f
                            setBallRingHighlight(BALL_RING_ALPHA_REST)
                            setBallIconRes(R.drawable.ic_lu_touchpad)
                            ballHapticCancel()
                            showBallCancelledHint()
                        }
                        BallSwipeTransition.NONE -> Unit
                    }

                    if (ballMoved) {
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
                            projectBallSwipeVectorInto(ballRailVecOut, dx, dy, visualDir, cachedBallSwipeTrackMode)
                            val railDx = ballRailVecOut[0] * pullScale
                            val railDy = ballRailVecOut[1] * pullScale
                            lastBallSwipeDx = railDx
                            lastBallSwipeDy = railDy
                            val maxOffset = size * 0.45f
                            computeDampedSwipeOffsetInto(ballOffsetOut, railDx, railDy, maxOffset)
                            val cx = clampCoordToScreen((ballAnchorX + ballOffsetOut[0]).roundToInt(), size, screenW)
                            val cy = clampCoordToScreen((ballAnchorY + ballOffsetOut[1]).roundToInt(), size, screenH)
                            panelParams?.let { lp ->
                                if (lp.x != cx || lp.y != cy) {
                                    lp.x = cx
                                    lp.y = cy
                                    pendingPanelLayout = true
                                    scheduleLayoutFlush()
                                }
                            }
                            if (ballHintVisible && ballHintLastDirection != null) {
                                updateBallHintPillPositionFor(cx, cy, size, ballHintLastDirection, immediate = false)
                            }
                            applyBallDeformation(railDx, railDy, maxOffset)
                        } else if (ballSwipeVisualPulled) {
                            ballSwipeVisualPulled = false
                            lastBallSwipeDx = 0f
                            lastBallSwipeDy = 0f
                            panelParams?.let { lp ->
                                if (lp.x != ballAnchorX || lp.y != ballAnchorY) {
                                    lp.x = ballAnchorX
                                    lp.y = ballAnchorY
                                    pendingPanelLayout = true
                                    scheduleLayoutFlush()
                                }
                            }
                            resetBallDeformation(animated = false)
                        }
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (ballTouchDown && e.getPointerId(e.actionIndex) == ballActivePointerId) {
                    v.isPressed = false
                    ballBgView?.isPressed = false
                    finishBallTouchUp(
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
                finishBallTouchUp(
                    v = v,
                    e = e,
                    releaseRawX = eventRawX(e, ptrIdx),
                    releaseRawY = eventRawY(e, ptrIdx),
                )
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelBallTouchState()
                flushCancelledTapsIfIdle()
                flushPendingBoundsRebuild()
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

    private fun keepBallInBounds() {
        val lp = panelParams ?: return
        if (miniBallView == null) return
        val size = currentBallFrameSizePx()
        val position = clampFloatingBallPosition(lp.x, lp.y, size, screenW, screenH)
        val movedPos = lp.x != position.x || lp.y != position.y
        lp.x = position.x
        lp.y = position.y
        prefs.setBallPosition(isLandscape(), position.x, position.y)
        ballAnchorX = position.x
        ballAnchorY = position.y
        if (movedPos) {
            panel?.let { runCatching { wm.updateViewLayout(it, lp) } }
        }
    }

    // ───────────────────────── 手势注入与队列 ─────────────────────────

    private class QueuedGesture(
        val gesture: GestureDescription,
        val checkPoints: FloatArray,
        val startPoints: FloatArray,
        val expectedMs: Long = 500L,
        val keepPassThroughAfterComplete: Boolean = false,
        val isContinuation: Boolean = false,
        val isShortTap: Boolean = false,
        val isCoalescedReplay: Boolean = false,
        val tapX: Float = 0f,
        val tapY: Float = 0f,
        val onCancel: (() -> Unit)? = null,
        val onComplete: (() -> Unit)? = null,
    )

    private var isDispatching = false
    private var gestureDispatchGen = 0L
    private var passThroughSynced = false
    private var activeGestureItem: QueuedGesture? = null
    private val gestureQueue = ArrayDeque<QueuedGesture>()
    private val cancelledTapTracker = CancelledTapTracker()
    private val coalescedTapCoordsScratch = FloatArray(MAX_COALESCED_TAPS * 2)

    private fun isUserTouchingOverlay(): Boolean =
        padFingerDown || actionButtonDownCount > 0 || ballTouchDown || movingPanel || resizingPanel

    /** 具名可取消的 20ms 延迟恢复任务，杜绝连续穿透点击时前一次恢复覆盖下一次穿透态。 */
    private val delayedRestoreTouchRunnable = Runnable {
        setOverlayTouchable(true)
        flushPendingBoundsRebuild()
    }

    private var pendingPassThroughDispatchRunnable: Runnable? = null
    private var activeGestureWatchdogRunnable: Runnable? = null

    private fun cancelGestureWatchdog() {
        activeGestureWatchdogRunnable?.let { main.removeCallbacks(it) }
        activeGestureWatchdogRunnable = null
    }

    private fun resetGestureDispatchState(clearQueue: Boolean) {
        gestureDispatchGen++
        pendingPassThroughDispatchRunnable?.let { main.removeCallbacks(it) }
        pendingPassThroughDispatchRunnable = null
        cancelGestureWatchdog()
        main.removeCallbacks(delayedRestoreTouchRunnable)
        passThroughSynced = false
        activeGestureItem = null
        isDispatching = false
        if (clearQueue) {
            gestureQueue.clear()
            cancelledTapTracker.clear()
        }
        setOverlayTouchable(true)
        if (isFullPanelVisible()) {
            flushPanelTouchableRegionNow(force = true)
        }
    }

    private fun setOverlayTouchable(touchable: Boolean) {
        if (touchable) {
            passThroughSynced = false
        } else if (!isPassThroughActive) {
            // 切入穿透态瞬间主动取消当前活跃的按钮/触控板/悬浮球长按计时，防止被穿透吞掉抬手事件后延迟误弹 ActionPicker 或误触发长按
            activeButtonCancelCallback?.invoke()
            main.removeCallbacks(longPressRunnable)
            main.removeCallbacks(ballHeavyPressRunnable)
            main.removeCallbacks(ballLongPressRunnable)
            main.removeCallbacks(ballLongSwipeHoldRunnable)
            main.removeCallbacks(ballLongSwipeRepeatRunnable)
            main.removeCallbacks(ballSingleTapRunnable)
            ballLongSwipeRepeatFired = false
            miniBallView?.isPressed = false
            ballBgView?.isPressed = false
            if (ballTouchDown || isWaitingForBallDoubleTap || ballDoubleTapArmed || ballHeavyPressArmed) {
                ballTouchDown = false
                ballActivePointerId = MotionEvent.INVALID_POINTER_ID
                isWaitingForBallDoubleTap = false
                ballDoubleTapArmed = false
                ballHeavyPressArmed = false
                ballHeavyPressCancelled = false
                ballMoved = false
                ballSwipeTracker.reset()
                if (!radialMenuBoundToBall) {
                    resetBallDeformation(animated = false)
                }
            }
            hideBallGestureHint(animated = false)
            if (!radialMenuPassThroughActive) {
                dismissRadialQuickTools(immediate = true)
            }
        }
        // 先同步拦截标记：即使此刻没有面板窗口（收起且隐藏悬浮球 / 横屏隐藏），恢复时也要清掉，
        // 否则之后重建出来的面板会一直处于「穿透中」而忽略所有触摸。
        isPassThroughActive = !touchable
        val v = panel ?: return
        val lp = panelParams ?: return
        val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val next = if (touchable) lp.flags and flag.inv() else lp.flags or flag
        if (next == lp.flags) return
        lp.flags = next
        pendingPanelLayout = false
        runCatching { wm.updateViewLayout(v, lp) }
    }

    private fun isPointInsidePanel(x: Float, y: Float): Boolean {
        val lp = panelParams ?: return false
        val p = panel ?: return false
        val w = if (p.width > 0) p.width else lp.width
        val h = if (p.height > 0) p.height else lp.height
        refreshPanelScreenLocation()
        return isPointInsidePanelBounds(
            px = x,
            py = y,
            screenX = panelLocationOnScreen[0],
            screenY = panelLocationOnScreen[1],
            paramX = lp.x,
            paramY = lp.y,
            width = w,
            height = h,
            marginPx = 2f,
        )
    }

    private fun isAnyPointInsidePanel(points: FloatArray): Boolean {
        if (panel == null || panelParams == null || points.size < 2) return false
        var i = 0
        while (i + 1 < points.size) {
            if (isPointInsidePanel(points[i], points[i + 1])) return true
            i += 2
        }
        return false
    }

    /**
     * 顺序派发注入手势：
     * 1. 仅当光标位于触控板面板范围内时才短暂切换 FLAG_NOT_TOUCHABLE，且在真正派发时按当前面板实时判定，避免对已切换的悬浮球误设穿透；
     * 2. 穿透期间锁定 isPassThroughActive 状态，触控板按钮、把手与触控板自身全面拦截任何新触摸并安全清理残留按压状态，彻底杜绝误触；
     * 3. 光标在面板外部（绝大多数常规操作场景）时，面板始终保持可触摸状态，快速连续点击绝不会击穿面板触发底层内容；
     * 4. 所有手势均受单调代数 gestureDispatchGen 与统一看门狗保护，即使系统丢回调或窗口重建也绝不发生 isDispatching 永久死锁。
     */
    private fun dispatch(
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
        if (gestureQueue.size >= MAX_GESTURE_QUEUE_SIZE) {
            val dropIdx = gestureQueue.indexOfFirst { !it.isContinuation }
            if (dropIdx >= 0) {
                gestureQueue.removeAt(dropIdx)
            } else {
                gestureQueue.removeFirstOrNull()
            }
        }
        gestureQueue.addLast(
            QueuedGesture(
                gesture = gesture,
                checkPoints = checkPoints,
                startPoints = startPoints,
                expectedMs = expectedMs,
                keepPassThroughAfterComplete = keepPassThroughAfterComplete,
                isContinuation = false,
                isShortTap = isShortTap,
                isCoalescedReplay = isCoalescedReplay,
                tapX = tapX,
                tapY = tapY,
                onCancel = onCancel,
                onComplete = onComplete,
            ),
        )
        drainGestureQueue()
    }

    /** 拖拽续接（continueStroke）必须紧跟在 holdStroke 之后立即派发，绝不可被排队手势插队导致穿透态泄漏或断触。 */
    private fun dispatchFront(
        gesture: GestureDescription,
        checkPoints: FloatArray,
        startPoints: FloatArray,
        expectedMs: Long = 500L,
        keepPassThroughAfterComplete: Boolean = false,
        onCancel: (() -> Unit)? = null,
        onComplete: (() -> Unit)? = null,
    ) {
        gestureQueue.addFirst(
            QueuedGesture(
                gesture = gesture,
                checkPoints = checkPoints,
                startPoints = startPoints,
                expectedMs = expectedMs,
                keepPassThroughAfterComplete = keepPassThroughAfterComplete,
                isContinuation = true,
                onCancel = onCancel,
                onComplete = onComplete,
            ),
        )
        drainGestureQueue()
    }

    private fun recordCancelledTapIfNeeded(item: QueuedGesture) {
        if (item.isShortTap && !item.isCoalescedReplay && isUserTouchingOverlay()) {
            cancelledTapTracker.recordCancelledTap(item.tapX, item.tapY, SystemClock.uptimeMillis())
        }
    }

    private fun handleGestureCancelled(item: QueuedGesture) {
        runCatching { item.onCancel?.invoke() }
        recordCancelledTapIfNeeded(item)
        if (!cleanedUp && !isUserTouchingOverlay()) {
            (cursorView as? CursorArrowView)?.triggerBlockedShake()
            hapticReject()
        }
    }

    private fun drainGestureQueue() {
        if (isDispatching) return
        val item = gestureQueue.removeFirstOrNull() ?: run {
            activeGestureItem = null
            scheduleTouchableRegionUpdate()
            flushPendingBoundsRebuild()
            return
        }
        isDispatching = true
        activeGestureItem = item
        val gen = ++gestureDispatchGen

        val api33FullPanel = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && isFullPanelVisible()
        if (api33FullPanel) {
            flushPanelTouchableRegionNow(force = true)
        }
        if (api33FullPanel && areItemStartPointsCoveredByPinhole(item)) {
            if (isPassThroughActive) {
                main.removeCallbacks(delayedRestoreTouchRunnable)
                setOverlayTouchable(true)
            }
            val startInsidePanel = isAnyPointInsidePanel(item.startPoints)
            val settleDelayMs = if (startInsidePanel) {
                resolvePinholeSettleDelayMs(lastPinholeCommitUptimeMs, SystemClock.uptimeMillis())
            } else {
                0L
            }

            cancelGestureWatchdog()
            val watchdogTimeout = resolveGestureWatchdogTimeoutMs(
                expectedMs = item.expectedMs,
                needsPassThrough = settleDelayMs > 0L,
                passThroughDelayMs = settleDelayMs,
            )
            val watchdog = Runnable {
                if (gestureDispatchGen != gen) return@Runnable
                activeGestureWatchdogRunnable = null
                pendingPassThroughDispatchRunnable?.let { main.removeCallbacks(it) }
                pendingPassThroughDispatchRunnable = null
                main.removeCallbacks(delayedRestoreTouchRunnable)
                activeGestureItem = null
                isDispatching = false
                setOverlayTouchable(true)
                scheduleTouchableRegionUpdate()
                drainGestureQueue()
            }
            activeGestureWatchdogRunnable = watchdog
            main.postDelayed(watchdog, watchdogTimeout)

            val runPinholeDispatch = Runnable {
                if (gestureDispatchGen != gen) return@Runnable
                pendingPassThroughDispatchRunnable = null
                val ok = runCatching {
                    dispatchGesture(item.gesture, object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (gestureDispatchGen != gen) return
                            cancelGestureWatchdog()
                            activeGestureItem = null
                            isDispatching = false
                            runCatching { item.onComplete?.invoke() }
                            if (gestureDispatchGen != gen || isDispatching) return
                            if (gestureQueue.isNotEmpty()) {
                                drainGestureQueue()
                            } else {
                                scheduleTouchableRegionUpdate()
                                flushPendingBoundsRebuild()
                            }
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (gestureDispatchGen != gen) return
                            cancelGestureWatchdog()
                            activeGestureItem = null
                            isDispatching = false
                            handleGestureCancelled(item)
                            if (gestureQueue.isNotEmpty()) {
                                drainGestureQueue()
                            } else {
                                scheduleTouchableRegionUpdate()
                                flushPendingBoundsRebuild()
                            }
                        }
                    }, main)
                }.getOrDefault(false)
                if (!ok && gestureDispatchGen == gen) {
                    cancelGestureWatchdog()
                    activeGestureItem = null
                    isDispatching = false
                    runCatching { item.onCancel?.invoke() }
                    if (gestureQueue.isNotEmpty()) {
                        drainGestureQueue()
                    } else {
                        scheduleTouchableRegionUpdate()
                        flushPendingBoundsRebuild()
                    }
                }
            }

            if (settleDelayMs <= 0L) {
                runPinholeDispatch.run()
            } else {
                pendingPassThroughDispatchRunnable = runPinholeDispatch
                main.postDelayed(runPinholeDispatch, settleDelayMs)
            }
            return
        }

        val needsPassThroughNow = isAnyPointInsidePanel(item.checkPoints)

        // 统一看门狗保护（覆盖穿透与直发两条路径）：若系统异常丢弃 GestureResultCallback，到期自动解锁队列并恢复面板可触摸
        cancelGestureWatchdog()
        val watchdogTimeout = resolveGestureWatchdogTimeoutMs(
            expectedMs = item.expectedMs,
            needsPassThrough = needsPassThroughNow,
            passThroughDelayMs = OVERLAY_PASS_THROUGH_DELAY_MS,
        )
        val watchdog = Runnable {
            if (gestureDispatchGen != gen) return@Runnable
            activeGestureWatchdogRunnable = null
            pendingPassThroughDispatchRunnable?.let { main.removeCallbacks(it) }
            pendingPassThroughDispatchRunnable = null
            main.removeCallbacks(delayedRestoreTouchRunnable)
            activeGestureItem = null
            isDispatching = false
            setOverlayTouchable(true)
            drainGestureQueue()
        }
        activeGestureWatchdogRunnable = watchdog
        main.postDelayed(watchdog, watchdogTimeout)

        if (needsPassThroughNow && panel != null && panelParams != null) {
            // 取消上一笔手势可能尚未执行的 20ms 恢复回调与等待派发任务，杜绝恢复竞态
            main.removeCallbacks(delayedRestoreTouchRunnable)
            pendingPassThroughDispatchRunnable?.let { main.removeCallbacks(it) }
            pendingPassThroughDispatchRunnable = null

            // 仅当上一次 FLAG_NOT_TOUCHABLE 已完成 50ms 窗口同步且仍处于穿透态时才可跳过等待
            val alreadySyncedNonTouchable = passThroughSynced &&
                isPassThroughActive &&
                ((panelParams?.flags ?: 0) and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0
            setOverlayTouchable(false)

            val runDispatch = Runnable {
                if (gestureDispatchGen != gen) return@Runnable
                pendingPassThroughDispatchRunnable = null
                passThroughSynced = isPassThroughActive
                val ok = runCatching {
                    dispatchGesture(item.gesture, object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (gestureDispatchGen != gen) return
                            cancelGestureWatchdog()
                            activeGestureItem = null
                            isDispatching = false
                            runCatching { item.onComplete?.invoke() }
                            if (gestureDispatchGen != gen) return
                            if (gestureQueue.isNotEmpty() && !isDispatching) {
                                drainGestureQueue()
                            }
                            if (gestureDispatchGen != gen || isDispatching) return
                            if (item.keepPassThroughAfterComplete) {
                                // 续接回调未能启动下一笔手势：立即恢复可触摸，杜绝穿透态残留
                                main.removeCallbacks(delayedRestoreTouchRunnable)
                                setOverlayTouchable(true)
                                flushPendingBoundsRebuild()
                            } else {
                                // 延迟 20ms 恢复可触摸，确保注入手势的 UP 事件在底层应用中完全处理完毕
                                main.removeCallbacks(delayedRestoreTouchRunnable)
                                main.postDelayed(delayedRestoreTouchRunnable, 20L)
                            }
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (gestureDispatchGen != gen) return
                            cancelGestureWatchdog()
                            main.removeCallbacks(delayedRestoreTouchRunnable)
                            setOverlayTouchable(true)
                            activeGestureItem = null
                            isDispatching = false
                            handleGestureCancelled(item)
                            drainGestureQueue()
                        }
                    }, main)
                }.getOrDefault(false)
                if (!ok && gestureDispatchGen == gen) {
                    cancelGestureWatchdog()
                    main.removeCallbacks(delayedRestoreTouchRunnable)
                    setOverlayTouchable(true)
                    activeGestureItem = null
                    isDispatching = false
                    runCatching { item.onCancel?.invoke() }
                    drainGestureQueue()
                }
            }

            if (shouldSkipPassThroughDelay(alreadySyncedNonTouchable)) {
                // 面板已处于同步完成的 FLAG_NOT_TOUCHABLE（例如拖拽 continueStroke 续接或连续穿透点击），立即派发零间隙
                runDispatch.run()
            } else {
                pendingPassThroughDispatchRunnable = runDispatch
                main.postDelayed(runDispatch, OVERLAY_PASS_THROUGH_DELAY_MS)
            }
        } else {
            // 光标在触控板外部，直接派发手势；若上一笔遗留了穿透恢复计时，立即恢复可触摸，
            // 绝不在直发手势期间保持 FLAG_NOT_TOUCHABLE。
            if (isPassThroughActive) {
                main.removeCallbacks(delayedRestoreTouchRunnable)
                setOverlayTouchable(true)
            }
            val ok = runCatching {
                dispatchGesture(item.gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (gestureDispatchGen != gen) return
                        cancelGestureWatchdog()
                        activeGestureItem = null
                        isDispatching = false
                        runCatching { item.onComplete?.invoke() }
                        if (gestureDispatchGen != gen || isDispatching) return
                        drainGestureQueue()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (gestureDispatchGen != gen) return
                        cancelGestureWatchdog()
                        activeGestureItem = null
                        isDispatching = false
                        handleGestureCancelled(item)
                        drainGestureQueue()
                    }
                }, main)
            }.getOrDefault(false)
            if (!ok && gestureDispatchGen == gen) {
                cancelGestureWatchdog()
                activeGestureItem = null
                isDispatching = false
                runCatching { item.onCancel?.invoke() }
                drainGestureQueue()
            }
        }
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

    private fun flushCancelledTapsIfIdle() {
        if (isUserTouchingOverlay() || cancelledTapTracker.size <= 0) return
        val count = cancelledTapTracker.drainForCoalescedTapInto(
            coalescedTapCoordsScratch,
            SystemClock.uptimeMillis(),
            includeNewTap = false,
        )
        if (count >= 1) {
            dispatchCoalescedTaps(count)
        }
    }

    private fun tapAt(x: Float, y: Float, ms: Long = TAP_STROKE_DURATION_MS, showFeedbackRing: Boolean = true) {
        val sx = clampGestureCoord(x, screenW)
        val sy = clampGestureCoord(y, screenH)
        if (ms == TAP_STROKE_DURATION_MS) {
            (cursorView as? CursorArrowView)?.triggerClickPeck()
        }
        if (showFeedbackRing) showTouchRing(sx, sy, ms)
        if (ms == TAP_STROKE_DURATION_MS && !isUserTouchingOverlay() && cancelledTapTracker.size > 0) {
            val count = cancelledTapTracker.drainForCoalescedTapInto(
                coalescedTapCoordsScratch,
                SystemClock.uptimeMillis(),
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
    private fun longPressAt(x: Float, y: Float, showFeedbackRing: Boolean = true) =
        tapAt(x, y, prefs.cursorHoldMs.toLong(), showFeedbackRing)

    private fun customSwipeAt(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        velocityX: Float = 0f,
        velocityY: Float = 0f,
    ) {
        val minDistance = dp(CUSTOM_SWIPE_MIN_DISTANCE_DP).toFloat()
        val plan = planCustomSwipe(
            startX = clampGestureCoord(startX, screenW),
            startY = clampGestureCoord(startY, screenH),
            endX = clampGestureCoord(endX, screenW),
            endY = clampGestureCoord(endY, screenH),
            velocityX = velocityX,
            velocityY = velocityY,
            minDistancePx = minDistance,
            density = resources.displayMetrics.density,
            screenWidth = screenW,
            screenHeight = screenH,
        ) ?: return

        val checkPoints = floatArrayOf(
            plan.startX, plan.startY,
            (plan.startX + plan.endX) * 0.5f, (plan.startY + plan.endY) * 0.5f,
            plan.endX, plan.endY,
            plan.targetX, plan.targetY,
        )

        val path = Path().apply {
            moveTo(plan.startX, plan.startY)
            if (plan.isInertial && (plan.targetX != plan.endX || plan.targetY != plan.endY)) {
                lineTo(plan.endX, plan.endY)
                lineTo(plan.targetX, plan.targetY)
            } else {
                lineTo(plan.endX, plan.endY)
            }
        }

        dispatch(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, plan.durationMs))
                .build(),
            checkPoints = checkPoints,
            startPoints = floatArrayOf(plan.startX, plan.startY),
            expectedMs = plan.durationMs,
        )
        hapticRelease()
    }

    private fun swipeBy(dx: Float, dy: Float, ms: Long) {
        val x0 = clampGestureCoord(cursorX, screenW)
        val y0 = clampGestureCoord(cursorY, screenH)
        val x1 = clampGestureCoord(x0 + dx, screenW)
        val y1 = clampGestureCoord(y0 + dy, screenH)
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

    private fun startDrag() {
        dragging = true
        dragTrail.clear()
        dragTrail += TrailPoint(cursorX, cursorY)
        flushPanelTouchableRegionNow(force = true)
        if (cachedTouchRingEnabled) {
            showTouchRing(cursorX, cursorY, 180)
        }
        (cursorView as? CursorArrowView)?.setDragArmed(true, triggerPop = true)
        hapticLatch()
        refreshDragButtons()
    }

    /** 结束拖拽状态（不注入任何手势），圆环在当前位置收缩。 */
    private fun cancelDrag() {
        dragging = false
        dragTrail.clear()
        (cursorView as? CursorArrowView)?.setDragArmed(false)
        scheduleTouchableRegionUpdate()
        touchRing?.release()
        refreshDragButtons()
    }

    /**
     * 第二次按下拖拽锁定：在起点按住 [Prefs.dragLockHoldMs]（带微移终点确保 AOSP MotionEventInjector 持续派发按压事件），
     * 再沿记录的轨迹拖到目标点并短暂停留落位后松开；若设定的长按时长为 0 ms，则直接平滑滑动拖拽。
     */
    private fun endDrag() {
        appendTrailPoint(dragTrail, cursorX, cursorY, 0.5f)
        val trail = dragTrail.toList()
        cancelDrag()
        hapticRelease()
        val plan = planDragLockGesture(trail, prefs.dragLockHoldMs, dp(8).toFloat(), screenW, screenH)
        if (plan == null) {
            if (cachedTouchRingEnabled) {
                showTouchRing(cursorX, cursorY, 0L)
            }
            return
        }
        val movePath = Path().apply {
            val first = plan.movePoints.first()
            moveTo(first.x, first.y)
            for (i in 1 until plan.movePoints.size) {
                val pt = plan.movePoints[i]
                lineTo(pt.x, pt.y)
            }
        }
        val endPoint = plan.movePoints.last()
        if (!plan.hasHold) {
            if (cachedTouchRingEnabled) {
                showTouchRing(endPoint.x, endPoint.y, 0L)
            }
            dispatch(
                GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(movePath, 0, plan.moveDurationMs, false))
                    .build(),
                checkPoints = plan.checkPoints,
                startPoints = plan.startPoints,
                expectedMs = plan.moveDurationMs,
            )
            return
        }

        val holdPath = Path().apply {
            moveTo(plan.startX, plan.startY)
            lineTo(plan.holdEndX, plan.holdEndY)
        }
        val holdStroke = GestureDescription.StrokeDescription(holdPath, 0, plan.holdDurationMs, true)
        val settlePath = Path().apply {
            moveTo(endPoint.x, endPoint.y)
            lineTo(plan.settleEndX, plan.settleEndY)
        }
        if (cachedTouchRingEnabled) {
            showTouchRing(plan.startX, plan.startY, plan.holdDurationMs)
        }
        val moveStroke = runCatching {
            holdStroke.continueStroke(movePath, 0, plan.moveDurationMs, plan.hasSettle)
        }.getOrNull()
        val settleStroke = if (moveStroke != null && plan.hasSettle) {
            runCatching {
                moveStroke.continueStroke(settlePath, 0, plan.settleDurationMs, false)
            }.getOrNull()
        } else {
            null
        }

        if (moveStroke != null && settleStroke != null) {
            dispatch(
                GestureDescription.Builder().addStroke(holdStroke).build(),
                checkPoints = plan.checkPoints,
                startPoints = plan.startPoints,
                expectedMs = plan.holdDurationMs,
                keepPassThroughAfterComplete = true,
                onCancel = { touchRing?.release() },
            ) {
                dispatchFront(
                    GestureDescription.Builder().addStroke(moveStroke).build(),
                    checkPoints = plan.checkPoints,
                    startPoints = plan.startPoints,
                    expectedMs = plan.moveDurationMs,
                    keepPassThroughAfterComplete = true,
                    onCancel = { touchRing?.release() },
                ) {
                    dispatchFront(
                        GestureDescription.Builder().addStroke(settleStroke).build(),
                        checkPoints = plan.checkPoints,
                        startPoints = plan.startPoints,
                        expectedMs = plan.settleDurationMs,
                        keepPassThroughAfterComplete = false,
                        onCancel = { touchRing?.release() },
                        onComplete = {
                            if (cachedTouchRingEnabled) {
                                showTouchRing(endPoint.x, endPoint.y, 0L)
                            }
                        },
                    )
                }
            }
        } else if (moveStroke != null) {
            val moveFinal = runCatching {
                holdStroke.continueStroke(movePath, 0, plan.moveDurationMs, false)
            }.getOrNull() ?: moveStroke
            dispatch(
                GestureDescription.Builder().addStroke(holdStroke).build(),
                checkPoints = plan.checkPoints,
                startPoints = plan.startPoints,
                expectedMs = plan.holdDurationMs,
                keepPassThroughAfterComplete = true,
                onCancel = { touchRing?.release() },
            ) {
                dispatchFront(
                    GestureDescription.Builder().addStroke(moveFinal).build(),
                    checkPoints = plan.checkPoints,
                    startPoints = plan.startPoints,
                    expectedMs = plan.moveDurationMs,
                    keepPassThroughAfterComplete = false,
                    onCancel = { touchRing?.release() },
                    onComplete = {
                        if (cachedTouchRingEnabled) {
                            showTouchRing(endPoint.x, endPoint.y, 0L)
                        }
                    },
                )
            }
        } else {
            val fullPath = Path().apply {
                moveTo(plan.startX, plan.startY)
                plan.movePoints.forEach { lineTo(it.x, it.y) }
            }
            dispatch(
                GestureDescription.Builder()
                    .addStroke(
                        GestureDescription.StrokeDescription(
                            fullPath,
                            0,
                            plan.holdDurationMs + plan.moveDurationMs,
                        ),
                    )
                    .build(),
                checkPoints = plan.checkPoints,
                startPoints = plan.startPoints,
                expectedMs = plan.holdDurationMs + plan.moveDurationMs,
                onCancel = { touchRing?.release() },
            )
        }
    }

    // ───────────────────────── 点击反馈 ─────────────────────────

    private var touchRing: TouchRingView? = null
    private var touchRingParams: WindowManager.LayoutParams? = null
    private val removeIdleTouchRingRunnable = Runnable {
        if (touchRing?.isIdle == true && !customSwipeArmed && !dragging) {
            removeTouchRing()
        }
    }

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

    /** 常驻的反馈圆环窗口（透明、不可触摸，空闲时自动隐藏并超时回收），只移动位置，不反复 add/remove。 */
    private fun ensureTouchRing(): TouchRingView? {
        touchRing?.let { v ->
            touchRingParams?.let { lp ->
                if (touchRingNeedsRaise) {
                    touchRingNeedsRaise = false
                    runCatching { wm.removeViewImmediate(v) }
                    runCatching { wm.addView(v, lp) }
                }
                return v
            }
        }
        val density = resources.displayMetrics.density
        val radius = dp(TOUCH_RING_RADIUS_DP).toFloat()
        val stroke = 2.6f * density
        // 预留充分空间容纳旋转光弧外扩光晕与四散三角粒子火花，确保不发生窗口边缘裁切
        val size = computeSparkWindowSizePx(radius, stroke, density)
        val v = TouchRingView(this).apply {
            accent = resolveTouchRingColor()
            maxRadius = radius
            strokeWidthPx = stroke
            conservePower = currentPowerThermalMode == PowerThermalMode.CONSERVE
            onIdleListener = {
                main.removeCallbacks(removeIdleTouchRingRunnable)
                main.postDelayed(removeIdleTouchRingRunnable, TOUCH_RING_IDLE_REMOVE_DELAY_MS)
            }
        }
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
            windowAnimations = 0
            applyCutoutMode(this)
            x = -size; y = -size
        }
        if (runCatching { wm.addView(v, lp) }.isFailure) return null
        touchRingNeedsRaise = false
        touchRing = v
        touchRingParams = lp
        return v
    }

    private fun moveTouchRing(x: Float, y: Float, immediate: Boolean = false) {
        main.removeCallbacks(removeIdleTouchRingRunnable)
        val v = ensureTouchRing() ?: return
        val lp = touchRingParams ?: return
        val nx = (x - lp.width / 2f).roundToInt()
        val ny = (y - lp.height / 2f).roundToInt()
        if (lp.x == nx && lp.y == ny) return
        val oldX = lp.x
        val oldY = lp.y
        lp.x = nx
        lp.y = ny
        v.offsetParticles((oldX - nx).toFloat(), (oldY - ny).toFloat())
        if (immediate) {
            pendingRingLayout = false
            runCatching { wm.updateViewLayout(v, lp) }
        } else {
            pendingRingLayout = true
            scheduleLayoutFlush()
        }
    }

    /**
     * 光标处点击 / 长按的视觉反馈：圆环从内向外展开，结束时从外向内收缩消失。
     * [holdMs] < 250 视为点击，否则圆环保持展开直到按住结束。
     */
    private fun showTouchRing(x: Float, y: Float, holdMs: Long = 0L) {
        if (!cachedTouchRingEnabled) return
        main.removeCallbacks(removeIdleTouchRingRunnable)
        moveTouchRing(x, y, immediate = true)
        val v = touchRing ?: return
        if (holdMs >= 250) v.press(holdMs) else v.tap()
    }

    private fun removeTouchRing() {
        main.removeCallbacks(removeIdleTouchRingRunnable)
        pendingRingLayout = false
        touchRingNeedsRaise = false
        touchRing?.let { v ->
            v.onIdleListener = null
            v.clear()
            runCatching { wm.removeViewImmediate(v) }.onFailure { runCatching { wm.removeView(v) } }
        }
        touchRing = null
        touchRingParams = null
    }

    /** 拖拽进行中，面板上的「拖拽锁定」按钮高亮为强调色，提示拖拽已激活、再按一次结束。 */
    private fun refreshDragButtons(
        precomputedPalette: TouchpadPalette? = null,
        precomputedDark: Boolean? = null,
    ) {
        if (actionViews.isEmpty()) return
        val buttons = prefs.buttons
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
            if (dragging) {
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
            PadAction.CLICK -> tapAt(cursorX, cursorY)
            PadAction.LONG_PRESS -> longPressAt(cursorX, cursorY)
            PadAction.DRAG_LOCK -> if (dragging) endDrag() else startDrag()

            PadAction.SCROLL_UP -> swipeBy(0f, -dp(prefs.scrollDistanceDp).toFloat(), 150)
            PadAction.SCROLL_DOWN -> swipeBy(0f, dp(prefs.scrollDistanceDp).toFloat(), 150)
            PadAction.SCROLL_LEFT -> swipeBy(-dp(prefs.scrollDistanceDp).toFloat(), 0f, 150)
            PadAction.SCROLL_RIGHT -> swipeBy(dp(prefs.scrollDistanceDp).toFloat(), 0f, 150)

            PadAction.SWIPE_UP -> swipeBy(0f, -dp(prefs.swipeDistanceDp).toFloat(), 320)
            PadAction.SWIPE_DOWN -> swipeBy(0f, dp(prefs.swipeDistanceDp).toFloat(), 320)
            PadAction.SWIPE_LEFT -> swipeBy(-dp(prefs.swipeDistanceDp).toFloat(), 0f, 320)
            PadAction.SWIPE_RIGHT -> swipeBy(dp(prefs.swipeDistanceDp).toFloat(), 0f, 320)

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
            PadAction.ROTATION_CONTROL -> toggleRotationControlMenu()
            PadAction.ROTATE_CLOCKWISE -> rotateClockwise()
            PadAction.ROTATE_PORTRAIT -> applyRotationLockMode(ScreenRotationLockMode.PORTRAIT)
            PadAction.ROTATE_LANDSCAPE -> applyRotationLockMode(ScreenRotationLockMode.LANDSCAPE)
            PadAction.ROTATE_REVERSE_LANDSCAPE -> applyRotationLockMode(ScreenRotationLockMode.REVERSE_LANDSCAPE)
            PadAction.ROTATE_REVERSE_PORTRAIT -> applyRotationLockMode(ScreenRotationLockMode.REVERSE_PORTRAIT)
            PadAction.ROTATE_FULL_SENSOR -> applyRotationLockMode(ScreenRotationLockMode.FULL_SENSOR)
            PadAction.ROTATE_SYSTEM -> applyRotationLockMode(ScreenRotationLockMode.SYSTEM)
            PadAction.KEYBOARD -> focusEditable()
            PadAction.SETTINGS -> openSettings()
            PadAction.MINIMIZE -> toggleMinimize()
            PadAction.QUICK_TOOLS -> toggleRadialQuickTools(dragSession = false)
            PadAction.MOVE_PANEL, PadAction.RESIZE_PANEL, PadAction.MOVE_BALL -> Unit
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
        dispatch(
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

    private fun findFlashCameraId(cm: CameraManager): String? {
        var fallbackId: String? = null
        val ids = runCatching { cm.cameraIdList }.getOrNull() ?: return null
        for (id in ids) {
            val chars = runCatching { cm.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            if (!hasFlash) continue
            if (fallbackId == null) fallbackId = id
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                return id
            }
        }
        return fallbackId
    }

    private fun resolveCurrentTorchMonitoringMode(radialQuickToolsOpen: Boolean): TorchMonitoringMode {
        if (!this::prefs.isInitialized) return TorchMonitoringMode.NONE
        val activeTouchpadButtons = prefs.buttons.take(prefs.buttonCount)
        val ballDirectActions = buildList(20) {
            add(cachedBallActionSingleTap)
            add(cachedBallActionDoubleTap)
            add(cachedBallActionHeavyPress)
            add(cachedBallActionLongPress)
            add(cachedBallActionSwipeUp)
            add(cachedBallActionSwipeDown)
            add(cachedBallActionSwipeLeft)
            add(cachedBallActionSwipeRight)
            add(cachedBallActionLongSwipeUp)
            add(cachedBallActionLongSwipeDown)
            add(cachedBallActionLongSwipeLeft)
            add(cachedBallActionLongSwipeRight)
            if (cachedBallDiagonalSwipesEnabled) {
                add(cachedBallActionSwipeUpLeft)
                add(cachedBallActionSwipeUpRight)
                add(cachedBallActionSwipeDownLeft)
                add(cachedBallActionSwipeDownRight)
                add(cachedBallActionLongSwipeUpLeft)
                add(cachedBallActionLongSwipeUpRight)
                add(cachedBallActionLongSwipeDownLeft)
                add(cachedBallActionLongSwipeDownRight)
            }
        }
        val radialMenuReachable = radialQuickToolsOpen ||
            PadAction.QUICK_TOOLS in activeTouchpadButtons ||
            (cachedBallGesturesEnabled && PadAction.QUICK_TOOLS in ballDirectActions)
        return resolveTorchMonitoringMode(
            touchpadButtons = activeTouchpadButtons,
            ballGesturesEnabled = cachedBallGesturesEnabled,
            ballDirectActions = ballDirectActions,
            radialSlotActions = cachedBallRadialSlotActions,
            radialMenuReachable = radialMenuReachable,
        )
    }

    private fun registerTorchCallbackIfNeeded() {
        if (torchCallbackRegistered) return
        val cm = getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
        if (torchCameraId == null) {
            torchCameraId = findFlashCameraId(cm)
        }
        if (torchCameraId == null) return
        runCatching {
            cm.registerTorchCallback(torchCallback, main)
            torchCallbackRegistered = true
        }
    }

    private fun unregisterTorchCallbackIfNeeded() {
        if (!torchCallbackRegistered) return
        runCatching {
            (getSystemService(Context.CAMERA_SERVICE) as? CameraManager)?.unregisterTorchCallback(torchCallback)
        }
        torchCallbackRegistered = false
    }

    /**
     * 按需同步手电筒状态监听生命周期：
     * - 未绑定手电筒动作或息屏时零 cameraserver 监听与唤醒；
     * - 仅在环形快捷工具栏里存在时，仅菜单打开瞬间注册、关闭即注销；
     * - 直接绑定到面板按键或悬浮球手势时，亮屏保持同步、息屏自动注销。
     */
    private fun syncTorchCallbackSubscription() {
        if (cleanedUp || !this::prefs.isInitialized) {
            unregisterTorchCallbackIfNeeded()
            return
        }
        val radialQuickToolsOpen = radialMenuOverlay != null &&
            !radialMenuDismissing &&
            radialMenuActiveKind == RadialMenuKind.QUICK_TOOLS
        val shouldMonitor = shouldMonitorTorchNow(
            mode = resolveCurrentTorchMonitoringMode(radialQuickToolsOpen),
            screenOff = isScreenOff,
            radialQuickToolsOpen = radialQuickToolsOpen,
        )
        if (shouldMonitor) {
            registerTorchCallbackIfNeeded()
        } else {
            unregisterTorchCallbackIfNeeded()
        }
    }

    private fun toggleFlashlight() {
        val cm = getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        if (cm == null) {
            toast(getString(R.string.flashlight_unavailable))
            return
        }
        val cameraId = torchCameraId ?: findFlashCameraId(cm)?.also { torchCameraId = it }
        if (cameraId == null) {
            toast(getString(R.string.flashlight_unavailable))
            return
        }
        syncTorchCallbackSubscription()
        val nextEnabled = !torchEnabled
        val ok = runCatching {
            cm.setTorchMode(cameraId, nextEnabled)
            true
        }.getOrDefault(false)
        if (ok) {
            torchEnabled = nextEnabled
        } else {
            toast(getString(R.string.flashlight_busy))
        }
    }

    private fun switchToLastApp() {
        main.removeCallbacks(lastAppSecondRecentsRunnable)
        global(AccessibilityService.GLOBAL_ACTION_RECENTS)
        main.postDelayed(lastAppSecondRecentsRunnable, 160L)
    }

    private fun currentDisplayRotation(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { display?.rotation }.getOrNull()?.let { return it }
        }
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        return runCatching { dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation }
            .getOrNull() ?: Surface.ROTATION_0
    }

    private fun rotateClockwise() {
        val next = nextClockwiseRotationMode(activeRotationLockMode, currentDisplayRotation())
        applyRotationLockMode(next)
    }

    private fun removeRotationGuardView(immediate: Boolean = false) {
        rotationGuardView?.let { v ->
            if (immediate) {
                runCatching { wm.removeViewImmediate(v) }.onFailure { runCatching { wm.removeView(v) } }
            } else {
                runCatching { wm.removeView(v) }
            }
        }
        rotationGuardView = null
    }

    private fun dismissRotationControlMenu(immediate: Boolean = false) {
        if (radialMenuActiveKind == RadialMenuKind.ROTATION_CONTROL) {
            dismissRadialQuickTools(immediate = immediate)
        }
    }

    private fun applyRotationLockMode(mode: ScreenRotationLockMode) {
        if (mode == ScreenRotationLockMode.SYSTEM) {
            val wasForced = activeRotationLockMode != ScreenRotationLockMode.SYSTEM
            removeRotationGuardView()
            activeRotationLockMode = ScreenRotationLockMode.SYSTEM
            syncAccessibilityEventSubscription()
            toast(getString(R.string.rotation_mode_system))
            if (wasForced && isLandscape() && prefs.autoHideLandscape) {
                if (shouldDeferRebuildNow()) {
                    pendingBoundsRebuild = true
                } else {
                    buildPanel()
                }
            }
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast(getString(R.string.rotation_needs_overlay_permission))
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            return
        }
        val targetOrientation = when (mode) {
            ScreenRotationLockMode.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            ScreenRotationLockMode.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            ScreenRotationLockMode.REVERSE_PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            ScreenRotationLockMode.REVERSE_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            ScreenRotationLockMode.FULL_SENSOR -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            ScreenRotationLockMode.SYSTEM -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        val lp = WindowManager.LayoutParams(
            0,
            0,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            screenOrientation = targetOrientation
        }
        val previousMode = activeRotationLockMode
        activeRotationLockMode = mode
        val existing = rotationGuardView
        val applied = if (existing == null) {
            val guard = View(this)
            runCatching {
                wm.addView(guard, lp)
                rotationGuardView = guard
                true
            }.getOrDefault(false)
        } else {
            runCatching {
                wm.updateViewLayout(existing, lp)
                true
            }.getOrElse {
                removeRotationGuardView()
                val guard = View(this)
                runCatching {
                    wm.addView(guard, lp)
                    rotationGuardView = guard
                    true
                }.getOrDefault(false)
            }
        }
        if (!applied) {
            activeRotationLockMode = previousMode
            return
        }
        syncAccessibilityEventSubscription()
        val toastRes = when (mode) {
            ScreenRotationLockMode.PORTRAIT -> R.string.rotation_mode_portrait
            ScreenRotationLockMode.LANDSCAPE -> R.string.rotation_mode_landscape
            ScreenRotationLockMode.REVERSE_PORTRAIT -> R.string.rotation_mode_reverse_portrait
            ScreenRotationLockMode.REVERSE_LANDSCAPE -> R.string.rotation_mode_reverse_landscape
            ScreenRotationLockMode.FULL_SENSOR -> R.string.rotation_mode_full_sensor
            ScreenRotationLockMode.SYSTEM -> R.string.rotation_mode_system
        }
        toast(getString(toastRes))
    }

    private fun toggleRotationControlMenu() {
        toggleRadialQuickTools(dragSession = false, kind = RadialMenuKind.ROTATION_CONTROL)
    }

    // ───────────────────────── 悬浮球环形快捷工具栏 & 环形旋转控制 ─────────────────────────

    private fun radialKindForAction(action: PadAction): RadialMenuKind =
        if (action == PadAction.ROTATION_CONTROL) RadialMenuKind.ROTATION_CONTROL else RadialMenuKind.QUICK_TOOLS

    private fun radialItemLabelRes(action: PadAction): Int = when (action) {
        PadAction.ROTATE_PORTRAIT -> R.string.rotation_btn_portrait
        PadAction.ROTATE_LANDSCAPE -> R.string.rotation_btn_landscape
        PadAction.ROTATE_REVERSE_LANDSCAPE -> R.string.rotation_btn_reverse_landscape
        PadAction.ROTATE_REVERSE_PORTRAIT -> R.string.rotation_btn_reverse_portrait
        PadAction.ROTATE_FULL_SENSOR -> R.string.rotation_btn_full_sensor
        PadAction.ROTATE_SYSTEM -> R.string.rotation_btn_system
        else -> action.labelRes
    }

    private fun toggleRadialQuickTools(dragSession: Boolean, kind: RadialMenuKind = RadialMenuKind.QUICK_TOOLS) {
        if (radialMenuOverlay != null && !radialMenuDismissing && radialMenuActiveKind == kind) {
            dismissRadialQuickTools(immediate = false)
            return
        }
        showRadialQuickTools(dragSession = dragSession, kind = kind)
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
        main.removeCallbacks(radialPageTurnDispatchRunnable)
        main.removeCallbacks(radialPageTurnRestoreRunnable)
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
                runCatching { wm.removeView(pill) }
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
        pendingBallHubPull = false
        pendingBallHubPullX = 0f
        pendingBallHubPullY = 0f
        syncTorchCallbackSubscription()
    }

    private fun restoreNativeBallFromRadial(animated: Boolean) {
        pendingBallHubPull = false
        pendingBallHubPullX = 0f
        pendingBallHubPullY = 0f
        val dot = miniBallView ?: return
        if (animated && ValueAnimator.areAnimatorsEnabled()) {
            setBallRingHighlight(BALL_RING_ALPHA_REST)
            ballHubContainer?.let { hub ->
                hub.animate().cancel()
                hub.animate()
                    .translationX(0f)
                    .translationY(0f)
                    .setDuration(160L)
                    .setInterpolator(transitionInterpolator)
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
                    .setInterpolator(transitionInterpolator)
                    .withEndAction {
                        if (!radialMenuBoundToBall) {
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
                .alpha(ballRestingAlpha())
                .setDuration(BALL_RADIAL_DISMISS_DURATION_MS)
                .setInterpolator(transitionInterpolator)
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
            dot.alpha = ballRestingAlpha()
            resetBallDeformation(animated = false)
        }
    }

    private fun removeRadialTitlePillWindow(immediate: Boolean = false) {
        val pill = radialMenuTitlePill ?: return
        val pillGen = ++radialMenuTitlePillGeneration
        if (!radialMenuTitlePillAttached && !pill.isAttachedToWindow) return
        radialMenuTitlePillAttached = false
        pill.animate().cancel()
        if (immediate || !ValueAnimator.areAnimatorsEnabled()) {
            runCatching { wm.removeViewImmediate(pill) }.onFailure { runCatching { wm.removeView(pill) } }
        } else {
            pill.animate()
                .alpha(0f)
                .scaleX(0.94f)
                .scaleY(0.94f)
                .setDuration(105L)
                .setInterpolator(transitionInterpolator)
                .withEndAction {
                    if (radialMenuTitlePill !== pill || (!radialMenuTitlePillAttached && radialMenuTitlePillGeneration == pillGen)) {
                        if (pill.isAttachedToWindow) {
                            runCatching { wm.removeView(pill) }
                        }
                    }
                }
                .start()
        }
    }

    private fun setRadialMenuOverlayTouchable(touchable: Boolean) {
        val overlay = radialMenuOverlay ?: return
        val lp = radialMenuOverlayParams ?: return
        val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val next = if (touchable) lp.flags and flag.inv() else lp.flags or flag
        if (next == lp.flags) return
        lp.flags = next
        runCatching { wm.updateViewLayout(overlay, lp) }
    }

    private fun dismissRadialQuickTools(immediate: Boolean = false, selectedIndex: Int = -1) {
        radialMenuDragSession = false
        radialMenuDragEnteredItem = false
        radialMenuHoveredIndex = -1
        radialMenuPassThroughActive = false
        pendingRadialPageTurnAction = null
        main.removeCallbacks(radialPageTurnDispatchRunnable)
        main.removeCallbacks(radialPageTurnRestoreRunnable)

        val overlay = radialMenuOverlay ?: run {
            removeRadialTitlePillWindow(immediate = true)
            if (radialMenuBoundToBall) {
                radialMenuBoundToBall = false
                restoreNativeBallFromRadial(animated = false)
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
                restoreNativeBallFromRadial(animated = false)
            }
            runCatching { wm.removeViewImmediate(overlay) }.onFailure { runCatching { wm.removeView(overlay) } }
            return
        }

        if (radialMenuDismissing) return
        radialMenuDismissing = true
        syncTorchCallbackSubscription()
        radialMenuBoundToBall = false
        val gen = ++radialMenuGeneration
        overlay.isClickable = false
        setRadialMenuOverlayTouchable(false)
        removeRadialTitlePillWindow(immediate = false)
        overlay.animate().cancel()
        overlay.alpha = 1f

        if (boundToBall) {
            restoreNativeBallFromRadial(animated = true)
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
                        runCatching { wm.removeView(overlay) }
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
        pendingBallHubPull = false
        pendingBallHubPullX = 0f
        pendingBallHubPullY = 0f
        setRadialHoverVisual(radialMenuHoveredIndex, hovered = false)
        radialMenuHoveredIndex = -1
        if (radialMenuBoundToBall) {
            setBallRingHighlight(BALL_RING_ALPHA_STAGE1)
            ballHubContainer?.animate()?.cancel()
            ballHubContainer?.animate()?.translationX(0f)?.translationY(0f)?.setDuration(120L)?.start()
            ballBgView?.animate()?.cancel()
            ballBgView?.animate()?.rotation(0f)?.scaleX(1f)?.scaleY(1f)?.setDuration(120L)?.start()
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
        val pill = radialMenuTitlePill ?: return
        val pillLp = radialMenuTitlePillParams ?: return
        val bounds = radialMenuWindowBounds ?: return
        val icon = radialMenuTitleIcon ?: return
        val text = radialMenuTitleText ?: return
        val action = radialMenuActions.getOrNull(hoveredIndex) ?: return
        icon.setImageResource(action.iconRes)
        icon.setColorFilter(radialMenuTitlePillIconTint)
        text.text = getString(action.labelRes)
        val unspec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        pill.measure(unspec, unspec)
        val pillW = pill.measuredWidth.coerceAtLeast(dp(64))
        val pillH = pill.measuredHeight.coerceAtLeast(dp(32))
        val pos = computeRadialTitlePillPosition(
            menuBounds = bounds,
            pillW = pillW,
            pillH = pillH,
            screenW = screenW,
            screenH = screenH,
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
                        .setInterpolator(transitionInterpolator)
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
                            .setInterpolator(transitionInterpolator)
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

    private fun updateRadialDragHover(rawX: Float, rawY: Float) {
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
            pendingBallHubPullX = ballOffsetOut[0]
            pendingBallHubPullY = ballOffsetOut[1]
            pendingBallHubPull = true
            scheduleLayoutFlush()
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
                hapticEdgeTick(miniBallView ?: overlay)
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
        if (action == PadAction.ROTATION_CONTROL) {
            if (fromDragRelease) hapticLatch(sourceView ?: miniBallView) else haptic(sourceView)
            showRadialQuickTools(dragSession = false, kind = RadialMenuKind.ROTATION_CONTROL)
            return
        }
        if (action == PadAction.SCREENSHOT) {
            if (fromDragRelease) hapticLatch(sourceView ?: miniBallView) else haptic(sourceView)
            dismissRadialQuickTools(immediate = true)
            main.removeCallbacks(radialScreenshotRunnable)
            main.postDelayed(radialScreenshotRunnable, 120L)
            return
        }
        val keepOpen = !fromDragRelease && cachedBallRadialKeepOpenRepeatable && isBallRadialRepeatableAction(action)
        if (keepOpen) {
            haptic(sourceView)
            sourceView?.let { v ->
                if (ValueAnimator.areAnimatorsEnabled()) {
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
            }
            val isPageTurn = action == PadAction.PAGE_UP ||
                action == PadAction.PAGE_DOWN ||
                action == PadAction.PAGE_LEFT ||
                action == PadAction.PAGE_RIGHT
            if (isPageTurn && radialMenuOverlay != null) {
                radialMenuPassThroughActive = true
                pendingRadialPageTurnAction = action
                setRadialMenuOverlayTouchable(false)
                main.removeCallbacks(radialPageTurnDispatchRunnable)
                main.removeCallbacks(radialPageTurnRestoreRunnable)
                main.postDelayed(radialPageTurnDispatchRunnable, OVERLAY_PASS_THROUGH_DELAY_MS)
            } else {
                performAction(action, withHaptic = false)
            }
            return
        }
        if (fromDragRelease) hapticLatch(sourceView ?: miniBallView) else haptic(sourceView)
        dismissRadialQuickTools(
            immediate = action == PadAction.MINIMIZE,
            selectedIndex = actionIndex,
        )
        performAction(action, withHaptic = false)
    }

    /** 实时原地更新已展开环形快捷工具栏的颜色、不透明度与阴影（零闪烁、不重建窗口）。 */
    fun updateRadialMenuAppearance() {
        if (!this::prefs.isInitialized) return
        refreshBallRadialHotPrefs()
        if (radialMenuOverlay == null || radialMenuDismissing) return

        val dark = isDarkTheme()
        val theme = resolveCachedServiceTheme(dark)
        val palette = resolveRadialMenuMaterialPalette(
            context = this,
            customColor = cachedBallRadialColor,
            opacityPercent = cachedBallRadialOpacityPercent,
            isDark = dark,
            theme = theme,
        )
        val strokePx = maxOf(1, dp(1))
        val activeStrokePx = maxOf(strokePx, dp(2))
        val rippleCsl = rippleColorStateList(palette.rippleColor)

        radialMenuNormalIconTint = palette.buttonNormalIconTint
        radialMenuHoverIconTint = palette.buttonHoverIconTint
        radialMenuHubBorderNormal = palette.hubBorderNormal
        radialMenuHubBorderActive = palette.hubBorderActive
        radialMenuAccentColor = palette.accentColor
        radialMenuTitlePillIconTint = palette.titlePillIconTint
        radialMenuElevationScale = palette.elevationScale

        val updatedNormalTints = ArrayList<Int>(radialMenuActions.size)
        for (i in radialMenuActions.indices) {
            val action = radialMenuActions[i]
            val isActiveRotation = rotationLockModeForAction(action)?.let { it == activeRotationLockMode } == true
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
    private fun showRadialQuickTools(dragSession: Boolean, kind: RadialMenuKind = RadialMenuKind.QUICK_TOOLS) {
        if (screenW <= 0 || screenH <= 0) {
            refreshScreenMetrics()
        }
        if (screenW <= 0 || screenH <= 0) return

        dismissActiveDialog()
        hideBallGestureHint(animated = false)
        if (radialMenuOverlay != null) {
            dismissRadialQuickTools(immediate = true)
        }

        val actions = if (kind == RadialMenuKind.ROTATION_CONTROL) {
            BALL_ROTATION_RADIAL_ACTIONS
        } else {
            cachedBallRadialSlotActions
                .filter { it != PadAction.NONE && it != PadAction.QUICK_TOOLS }
                .ifEmpty { BALL_RADIAL_DEFAULT_SLOTS.take(BALL_RADIAL_SLOT_DEFAULT_COUNT) }
        }

        val boundBallDot = miniBallView?.takeIf {
            panel === it && panelParams != null
        }
        val ballFrameSize = currentBallFrameSizePx()
        val originX: Float
        val originY: Float
        if (boundBallDot != null) {
            val safeAnchorX = clampCoordToScreen(ballAnchorX, ballFrameSize, screenW)
            val safeAnchorY = clampCoordToScreen(ballAnchorY, ballFrameSize, screenH)
            ballAnchorX = safeAnchorX
            ballAnchorY = safeAnchorY
            originX = safeAnchorX + ballFrameSize * 0.5f
            originY = safeAnchorY + ballFrameSize * 0.5f
        } else {
            originX = screenW * 0.5f
            originY = screenH * 0.5f
        }

        val btnSizeDp = resolveBallRadialButtonSizeDp(cachedBallRadialRadiusDp)
        val btnSizePx = dp(btnSizeDp)
        val iconSizePx = (btnSizePx * 0.48f).roundToInt().coerceAtLeast(dp(16))
        val minGapPx = dp(resolveBallRadialMinGapDp(cachedBallRadialRadiusDp)).toFloat()
        val layout = computeRadialMenuLayout(
            originX = originX,
            originY = originY,
            itemCount = actions.size,
            radiusPx = dp(cachedBallRadialRadiusDp).toFloat(),
            buttonSizePx = btnSizePx.toFloat(),
            minGapPx = minGapPx,
            screenW = screenW,
            screenH = screenH,
            edgeMarginPx = dp(14).toFloat(),
            topSafeMarginPx = dp(42).toFloat(),
            bottomSafeMarginPx = dp(42).toFloat(),
        )
        if (layout.items.isEmpty()) return

        val dark = isDarkTheme()
        val theme = resolveCachedServiceTheme(dark)
        val palette = resolveRadialMenuMaterialPalette(
            context = this,
            customColor = cachedBallRadialColor,
            opacityPercent = cachedBallRadialOpacityPercent,
            isDark = dark,
            theme = theme,
        )
        val strokePx = maxOf(1, dp(1))
        val activeStrokePx = maxOf(strokePx, dp(2))
        val sansMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val rippleCsl = rippleColorStateList(palette.rippleColor)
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

        val hubSizePx = if (boundBallDot != null) ballFrameSize else dp(52)
        val showLabels = cachedBallRadialShowLabels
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
        val host = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            clipChildren = false
            clipToPadding = false
            isClickable = true
            isFocusable = false
            setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    if (!radialMenuDragSession &&
                        !radialMenuPassThroughActive &&
                        SystemClock.uptimeMillis() - radialMenuOpenedAtMs >= 160L
                    ) {
                        dismissRadialQuickTools(immediate = false)
                    }
                    return@setOnTouchListener true
                }
                false
            }
            setOnClickListener {
                dismissRadialQuickTools(immediate = false)
            }
        }

        // 中心交互热区：悬浮球可见时完全透明镂空（直接透出原地变身 × 的真实悬浮球，零重复遮盖）；触控板展开时回退为独立半透明中心环
        var standaloneHubBg: GradientDrawable? = null
        var standaloneHubRipple: RippleDrawable? = null
        var standaloneHubIcon: ImageView? = null
        var hubDownX = 0f
        var hubDownY = 0f
        var hubDragged = false
        val hubSlop = resolveBallTapSlopPx(cachedScaledTouchSlopPx, dp(10).toFloat())
        val hubView = FrameLayout(this).apply {
            isClickable = true
            contentDescription = getString(R.string.radial_hub_close_desc)
            if (boundBallDot == null) {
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
                val hubIcon = ImageView(this@TouchpadService).apply {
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
                if (cachedBallRadialInteractionMode == BallRadialInteractionMode.TAP_ONLY) {
                    if (boundBallDot != null) {
                        when (e.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                ballBgView?.isPressed = true
                                if (ValueAnimator.areAnimatorsEnabled()) {
                                    ballBgView?.animate()?.cancel()
                                    ballBgView?.animate()?.scaleX(0.94f)?.scaleY(0.94f)?.setDuration(80L)?.start()
                                }
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                ballBgView?.isPressed = false
                                ballBgView?.animate()?.cancel()
                                ballBgView?.scaleX = 1f
                                ballBgView?.scaleY = 1f
                            }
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
                        if (boundBallDot != null) {
                            ballBgView?.isPressed = true
                            if (ValueAnimator.areAnimatorsEnabled()) {
                                ballBgView?.animate()?.cancel()
                                ballBgView?.animate()?.scaleX(0.94f)?.scaleY(0.94f)?.setDuration(80L)?.start()
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val d = kotlin.math.hypot(e.rawX - hubDownX, e.rawY - hubDownY)
                        if (!hubDragged && d > hubSlop) {
                            hubDragged = true
                            if (boundBallDot != null) {
                                setBallRingHighlight(BALL_RING_ALPHA_STAGE2)
                            } else {
                                standaloneHubBg?.setStroke(activeStrokePx, radialMenuHubBorderActive)
                            }
                        }
                        if (hubDragged) {
                            updateRadialDragHover(e.rawX, e.rawY)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (boundBallDot != null) {
                            pendingBallHubPull = false
                            pendingBallHubPullX = 0f
                            pendingBallHubPullY = 0f
                            ballBgView?.isPressed = false
                            if (ValueAnimator.areAnimatorsEnabled()) {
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
                                ballHapticCancel()
                                dismissRadialQuickTools(immediate = false)
                            }
                        } else {
                            haptic(v)
                            v.performClick()
                            dismissRadialQuickTools(immediate = false)
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        if (boundBallDot != null) {
                            pendingBallHubPull = false
                            pendingBallHubPullX = 0f
                            pendingBallHubPullY = 0f
                            ballBgView?.isPressed = false
                            ballBgView?.scaleX = 1f
                            ballBgView?.scaleY = 1f
                            ballHubContainer?.translationX = 0f
                            ballHubContainer?.translationY = 0f
                        }
                        if (hubDragged && radialMenuHoveredIndex >= 0) {
                            setRadialHoverVisual(radialMenuHoveredIndex, hovered = false)
                            radialMenuHoveredIndex = -1
                        }
                        if (hubDragged) {
                            if (boundBallDot != null) {
                                setBallRingHighlight(BALL_RING_ALPHA_STAGE1)
                            } else {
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
                if (cachedBallRadialInteractionMode == BallRadialInteractionMode.TAP_ONLY) {
                    haptic(it)
                    dismissRadialQuickTools(immediate = false)
                }
            }
        }
        host.addView(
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

        actions.forEachIndexed { i, action ->
            val item = layout.items[i]
            val isActiveRotation = rotationLockModeForAction(action)?.let { it == activeRotationLockMode } == true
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

            val iv = ImageView(this).apply {
                setImageResource(action.iconRes)
                setColorFilter(normalTint)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val btn = FrameLayout(this).apply {
                background = normalRipple
                elevation = btnNormalElevPx * palette.elevationScale
                isClickable = true
                contentDescription = getString(action.labelRes)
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
            val itemCol = LinearLayout(this).apply {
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
                TextView(this).apply {
                    text = getString(radialItemLabelRes(action))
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
            host.addView(itemCol, itemLp)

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
        val titleIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_lu_layout_grid)
            setColorFilter(palette.titlePillIconTint)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val titleText = TextView(this).apply {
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
        val titlePill = LinearLayout(this).apply {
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
            wm.addView(host, activeLp)
            true
        }.getOrDefault(false)
        if (!added) return

        radialMenuGeneration++
        radialMenuOverlay = host
        radialMenuOverlayParams = activeLp
        radialMenuActiveKind = kind
        radialMenuBoundToBall = boundBallDot != null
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
            kotlin.math.hypot(it.centerX - layout.originX, it.centerY - layout.originY)
        } ?: dp(cachedBallRadialRadiusDp).toFloat()
        radialMenuOuterCaptureRadiusPx = maxOf(
            dp(cachedBallRadialRadiusDp) + btnSizePx * 2.2f,
            maxItemDist + btnSizePx * 1.5f
        )
        radialMenuMaxHubPullPx = dp(4).toFloat()
        syncTorchCallbackSubscription()
        if (!dragSession) {
            ballTouchDown = false
            ballLongPressTriggered = false
            ballHeavyPressArmed = false
            ballHeavyPressCancelled = false
        }

        if (boundBallDot != null) {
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
        } else if (ValueAnimator.areAnimatorsEnabled()) {
            host.alpha = 1f
            hubView.alpha = 0f
            hubView.scaleX = 0.6f
            hubView.scaleY = 0.6f
            hubView.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150L).start()
        }

        val bloomFactor = if (boundBallDot != null) 0.56f else 1f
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
            pendingCursorLayout = false
            pendingTouchableRegionUpdate = false
            cursorView?.let { runCatching { wm.updateViewLayout(it, p) } }
            flushPanelTouchableRegionNow(force = true)
        } else {
            pendingCursorLayout = true
            pendingTouchableRegionUpdate = true
            scheduleLayoutFlush()
        }
    }

    private fun performHapticConstant(constant: Int, view: View? = null) {
        if (!cachedHaptics) return
        runCatching {
            (view ?: miniBallView ?: padArea ?: panel)?.performHapticFeedback(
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
        if (!cachedHaptics) return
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
