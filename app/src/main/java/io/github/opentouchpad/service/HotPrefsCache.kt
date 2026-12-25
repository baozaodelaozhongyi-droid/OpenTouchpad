package io.github.opentouchpad.service

import io.github.opentouchpad.BALL_CARDINAL_DIR_MASK
import io.github.opentouchpad.BALL_CARDINAL_SECTOR_DEFAULT_DEG
import io.github.opentouchpad.BALL_HEAVY_PRESS_DEFAULT_MS
import io.github.opentouchpad.BALL_LONG_PRESS_DEFAULT_MS
import io.github.opentouchpad.BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
import io.github.opentouchpad.BALL_LONG_SWIPE_HOLD_DEFAULT_MS
import io.github.opentouchpad.BALL_LONG_SWIPE_REPEAT_INTERVAL_DEFAULT_MS
import io.github.opentouchpad.BALL_RADIAL_DEFAULT_SLOTS
import io.github.opentouchpad.BALL_RADIAL_OPACITY_DEFAULT_PERCENT
import io.github.opentouchpad.BALL_RADIAL_RADIUS_DEFAULT_DP
import io.github.opentouchpad.BALL_RADIAL_SLOT_DEFAULT_COUNT
import io.github.opentouchpad.BallLongSwipeMode
import io.github.opentouchpad.BallRadialInteractionMode
import io.github.opentouchpad.BallSwipeTrackMode
import io.github.opentouchpad.CursorTuning
import io.github.opentouchpad.TwoFingerTiming
import io.github.opentouchpad.twoFingerSliders
import io.github.opentouchpad.TwoFingerLayout
import io.github.opentouchpad.TwoFingerOrientation
import io.github.opentouchpad.DRAG_LOCK_TIMEOUT_DEFAULT_MS
import io.github.opentouchpad.FLOATING_BALL_MAX_DP
import io.github.opentouchpad.FLOATING_BALL_MIN_DP
import io.github.opentouchpad.PAD_DRAG_LOCK_EXTRA_HOLD_DEFAULT_MS
import io.github.opentouchpad.PAD_EDGE_DEAD_ZONE_DEFAULT_DP
import io.github.opentouchpad.POINTER_ACCEL_DEFAULT_MAX_MULTIPLIER
import io.github.opentouchpad.POINTER_ACCEL_DEFAULT_MIN_MULTIPLIER
import io.github.opentouchpad.POINTER_ACCEL_DEFAULT_THRESHOLD_DP_PER_SEC
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.SwipeDirection
import io.github.opentouchpad.TREMOR_STRENGTH_DEFAULT_PERCENT
import io.github.opentouchpad.isBallLongSwipeRepeatEffective as isActionLongSwipeRepeatEffective
import io.github.opentouchpad.resolveBallLongSwipeAction as resolveBallLongSwipeActionForDir
import io.github.opentouchpad.pointerMinPercentRange
import io.github.opentouchpad.resolveBallPressSchedule
import io.github.opentouchpad.resolveBallSwipeAction
import io.github.opentouchpad.swipeDirectionBit

internal fun pointerMinMultiplier(percent: Int): Float = percent.coerceIn(pointerMinPercentRange) / 100f

internal enum class HotPrefKeyGroup {
    ALL,
    POINTER,
    PAD_FEEDBACK,
    FLOATING_BALL_SIZE,
    BALL_RADIAL,
    BALL_GESTURE,
    IGNORE,
}

internal fun classifyHotPrefKey(key: String?): HotPrefKeyGroup = when {
    key == null -> HotPrefKeyGroup.ALL
    key == "sensitivity" ||
        key == CursorTuning.DRAG_ONLY_KEY || key in CursorTuning.sliders ||
        key == "pointerAccelEnabled" ||
        key == "pointerAccelMinPercent" ||
        key == "pointerAccelMaxPercent" ||
        key == "pointerAccelThresholdDpPerSec" ||
        key == "assist_tremor" ||
        key == "assistTremorStrength" -> HotPrefKeyGroup.POINTER
    key == "pressFeedback" ||
        key == "touchRingEnabled" ||
        key == "padEdgeDeadZone" ||
        key == "longPressMs" ||
        key == "realtimeSingleSwipe" ||
        key == "padDragLockGestureEnabled" ||
        key == "padDragLockExtraHoldMs" ||
        key in twoFingerSliders || key == TwoFingerOrientation.KEY ||
        key == "realtimeTwoFinger" ||
        key == "dragLockTimeoutMs" ||
        key == "haptics" ||
        key == "edgeHaptics" -> HotPrefKeyGroup.PAD_FEEDBACK
    key == "floatingBallSize" -> HotPrefKeyGroup.FLOATING_BALL_SIZE
    key.startsWith("ballX") || key.startsWith("ballY") -> HotPrefKeyGroup.IGNORE
    key.startsWith("ballRadial") -> HotPrefKeyGroup.BALL_RADIAL
    key.startsWith("ball") -> HotPrefKeyGroup.BALL_GESTURE
    else -> HotPrefKeyGroup.IGNORE
}

/**
 * 热路径偏好内存缓存：消除 120–360Hz ACTION_MOVE 中对 SharedPreferences 的重复读写。
 * 所有高频字段均为直接基本类型/枚举属性，热路径读取零堆分配。
 */
internal class HotPrefsCache(
    private val onPointerAccelDisabled: () -> Unit = {},
    private val onSmoothingChanged: () -> Unit = {},
    private val onTremorChanged: () -> Unit = {},
    private val onEdgeHapticsDisabled: () -> Unit = {},
    private val onPressFeedbackChanged: (Boolean) -> Unit = {},
    private val onBallGestureHintDisabled: () -> Unit = {},
    private val onPadDragLockPrefsChanged: () -> Unit = {},
) : BallGestureBindings, TouchpadGesturePrefs {
    override var sensitivity: Float = 1.4f
        private set
    override var pointerAccelEnabled: Boolean = false
        private set
    override var pointerAccelMinMul: Float = POINTER_ACCEL_DEFAULT_MIN_MULTIPLIER
        private set
    override var pointerAccelMaxMul: Float = POINTER_ACCEL_DEFAULT_MAX_MULTIPLIER
        private set
    override var pointerAccelThresholdDpPerSec: Float = POINTER_ACCEL_DEFAULT_THRESHOLD_DP_PER_SEC
        private set

    override var cursorStartDeadzoneDp: Int = CursorTuning.startDeadzone.default
        private set
    override var pointerSmoothingMs: Int = CursorTuning.smoothing.default
        private set
    override var pointerSmoothingDragOnly: Boolean = CursorTuning.DRAG_ONLY_DEFAULT
        private set
    override var dragPrecisionFloor: Float = CursorTuning.defaultFloor
        private set
    override var dragLockDropGuardMs: Int = CursorTuning.dropGuard.default
        private set
    var dragEndSettleMs: Int = CursorTuning.endSettle.default
        private set

    override var pressFeedback: Boolean = true
        private set
    override var touchRingEnabled: Boolean = true
        private set
    override var padEdgeDeadZoneDp: Int = PAD_EDGE_DEAD_ZONE_DEFAULT_DP
        private set
    override var longPressMs: Int = 600
        private set
    override var padDragLockGestureEnabled: Boolean = true
        private set
    override var padDragLockExtraHoldMs: Int = PAD_DRAG_LOCK_EXTRA_HOLD_DEFAULT_MS
        private set
    var twoFingerHandSizeDp = TwoFingerLayout.handSize.default
        private set
    override var twoFingerOrientation = TwoFingerOrientation.HORIZONTAL
        private set
    override var twoFingerSpacingDp = TwoFingerLayout.spacing.default
        private set
    override var twoFingerLongPressMs: Int = TwoFingerTiming.longPress.default
        private set
    var realtimeTwoFinger: Boolean = false
        private set
    var dragLockTimeoutMs: Int = DRAG_LOCK_TIMEOUT_DEFAULT_MS
        private set
    override var haptics: Boolean = true
        private set
    override var edgeHaptics: Boolean = true
        private set
    override var tremorEnabled: Boolean = false
        private set
    override var tremorStrengthPercent: Int = TREMOR_STRENGTH_DEFAULT_PERCENT
        private set

    var floatingBallSizeDp: Int = 64
        private set
    override var ballGesturesEnabled: Boolean = true
        private set
    override var ballDiagonalSwipesEnabled: Boolean = false
        private set
    override var ballSwipeTrackMode: BallSwipeTrackMode = BallSwipeTrackMode.MAGNETIC
        private set
    override var ballSwipeCancelOnReturn: Boolean = true
        private set
    override var ballSwipeCancelOnOtherDirection: Boolean = true
        private set
    override var ballSwipeSmartSectors: Boolean = true
        private set
    override var ballSwipeCardinalSectorDeg: Int = BALL_CARDINAL_SECTOR_DEFAULT_DEG
        private set
    var ballGestureHintEnabled: Boolean = true
        private set
    override var ballActiveDirectionMask: Int = BALL_CARDINAL_DIR_MASK
        private set

    override var ballActionSingleTap: PadAction = PadAction.BACK
        private set
    override var ballActionDoubleTap: PadAction = PadAction.MINIMIZE
        private set
    override var ballActionHeavyPress: PadAction = PadAction.NONE
        private set
    var ballHeavyPressMs: Int = BALL_HEAVY_PRESS_DEFAULT_MS
        private set
    override var ballActionLongPress: PadAction = PadAction.MOVE_BALL
        private set
    var ballLongPressMs: Int = BALL_LONG_PRESS_DEFAULT_MS
        private set
    override var ballScheduledHeavyPressMs: Long = 0L
        private set
    override var ballScheduledLongPressMs: Long = BALL_LONG_PRESS_DEFAULT_MS.toLong()
        private set

    var ballActionSwipeUp: PadAction = PadAction.HOME
        private set
    var ballActionSwipeDown: PadAction = PadAction.NOTIFICATIONS
        private set
    var ballActionSwipeLeft: PadAction = PadAction.RECENTS
        private set
    var ballActionSwipeRight: PadAction = PadAction.RECENTS
        private set
    var ballActionSwipeUpLeft: PadAction = PadAction.NONE
        private set
    var ballActionSwipeUpRight: PadAction = PadAction.NONE
        private set
    var ballActionSwipeDownLeft: PadAction = PadAction.NONE
        private set
    var ballActionSwipeDownRight: PadAction = PadAction.NONE
        private set

    var ballActionLongSwipeUp: PadAction = PadAction.NONE
        private set
    var ballActionLongSwipeDown: PadAction = PadAction.NONE
        private set
    var ballActionLongSwipeLeft: PadAction = PadAction.NONE
        private set
    var ballActionLongSwipeRight: PadAction = PadAction.NONE
        private set
    var ballActionLongSwipeUpLeft: PadAction = PadAction.NONE
        private set
    var ballActionLongSwipeUpRight: PadAction = PadAction.NONE
        private set
    var ballActionLongSwipeDownLeft: PadAction = PadAction.NONE
        private set
    var ballActionLongSwipeDownRight: PadAction = PadAction.NONE
        private set

    override var ballLongSwipeMode: BallLongSwipeMode = BallLongSwipeMode.HYBRID
        private set
    var ballLongSwipeHoldMsUp: Int = BALL_LONG_SWIPE_HOLD_DEFAULT_MS
        private set
    var ballLongSwipeHoldMsDown: Int = BALL_LONG_SWIPE_HOLD_DEFAULT_MS
        private set
    var ballLongSwipeHoldMsLeft: Int = BALL_LONG_SWIPE_HOLD_DEFAULT_MS
        private set
    var ballLongSwipeHoldMsRight: Int = BALL_LONG_SWIPE_HOLD_DEFAULT_MS
        private set
    var ballLongSwipeHoldMsUpLeft: Int = BALL_LONG_SWIPE_HOLD_DEFAULT_MS
        private set
    var ballLongSwipeHoldMsUpRight: Int = BALL_LONG_SWIPE_HOLD_DEFAULT_MS
        private set
    var ballLongSwipeHoldMsDownLeft: Int = BALL_LONG_SWIPE_HOLD_DEFAULT_MS
        private set
    var ballLongSwipeHoldMsDownRight: Int = BALL_LONG_SWIPE_HOLD_DEFAULT_MS
        private set

    var ballLongSwipeDistanceDpUp: Int = BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
        private set
    var ballLongSwipeDistanceDpDown: Int = BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
        private set
    var ballLongSwipeDistanceDpLeft: Int = BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
        private set
    var ballLongSwipeDistanceDpRight: Int = BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
        private set
    var ballLongSwipeDistanceDpUpLeft: Int = BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
        private set
    var ballLongSwipeDistanceDpUpRight: Int = BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
        private set
    var ballLongSwipeDistanceDpDownLeft: Int = BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
        private set
    var ballLongSwipeDistanceDpDownRight: Int = BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
        private set

    var ballLongSwipeRepeatUp: Boolean = false
        private set
    var ballLongSwipeRepeatDown: Boolean = false
        private set
    var ballLongSwipeRepeatLeft: Boolean = false
        private set
    var ballLongSwipeRepeatRight: Boolean = false
        private set
    var ballLongSwipeRepeatUpLeft: Boolean = false
        private set
    var ballLongSwipeRepeatUpRight: Boolean = false
        private set
    var ballLongSwipeRepeatDownLeft: Boolean = false
        private set
    var ballLongSwipeRepeatDownRight: Boolean = false
        private set
    override var ballLongSwipeRepeatIntervalMs: Int = BALL_LONG_SWIPE_REPEAT_INTERVAL_DEFAULT_MS
        private set

    override var ballRadialInteractionMode: BallRadialInteractionMode = BallRadialInteractionMode.HYBRID
        private set
    var ballRadialRadiusDp: Int = BALL_RADIAL_RADIUS_DEFAULT_DP
        private set
    var ballRadialColor: Int = 0
        private set
    var ballRadialOpacityPercent: Int = BALL_RADIAL_OPACITY_DEFAULT_PERCENT
        private set
    var ballRadialShowLabels: Boolean = true
        private set
    var ballRadialKeepOpenRepeatable: Boolean = true
        private set
    var ballRadialSlotActions: List<PadAction> =
        BALL_RADIAL_DEFAULT_SLOTS.take(BALL_RADIAL_SLOT_DEFAULT_COUNT)
        private set

    fun refreshPointer(prefs: Prefs) {
        val wasAccelerated = pointerAccelEnabled
        sensitivity = prefs.sensitivity
        cursorStartDeadzoneDp = prefs.cursorStartDeadzoneDp
        val strength = prefs.pointerSmoothingMs
        val dragOnly = prefs.pointerSmoothingDragOnly
        if (pointerSmoothingMs != strength || pointerSmoothingDragOnly != dragOnly) {
            pointerSmoothingMs = strength
            pointerSmoothingDragOnly = dragOnly
            onSmoothingChanged()
        }
        dragPrecisionFloor = prefs.dragPrecisionPercent / 100f
        dragLockDropGuardMs = prefs.dragLockDropGuardMs
        dragEndSettleMs = prefs.dragEndSettleMs
        pointerAccelEnabled = prefs.pointerAccelEnabled
        pointerAccelMinMul = pointerMinMultiplier(prefs.pointerAccelMinPercent)
        pointerAccelMaxMul = prefs.pointerAccelMaxPercent / 100f
        pointerAccelThresholdDpPerSec = prefs.pointerAccelThresholdDpPerSec.toFloat()
        val nextTremor = prefs.featureEnabled("tremor")
        val nextTremorStrength = prefs.tremorStrengthPercent
        if (tremorEnabled != nextTremor || tremorStrengthPercent != nextTremorStrength) {
            tremorEnabled = nextTremor
            tremorStrengthPercent = nextTremorStrength
            onTremorChanged()
        }
        if (wasAccelerated && !pointerAccelEnabled) {
            onPointerAccelDisabled()
        }
    }

    fun refreshTwoFingerSize(prefs: Prefs) {
        twoFingerHandSizeDp = prefs.twoFingerHandSizeDp
    }

    fun refreshPadFeedback(prefs: Prefs) {
        pressFeedback = prefs.pressFeedback
        touchRingEnabled = prefs.touchRingEnabled
        padEdgeDeadZoneDp = prefs.padEdgeDeadZoneDp
        longPressMs = prefs.longPressMs
        padDragLockGestureEnabled = prefs.padDragLockGestureEnabled
        padDragLockExtraHoldMs = prefs.padDragLockExtraHoldMs
        refreshTwoFingerSize(prefs)
        twoFingerOrientation = prefs.twoFingerOrientation
        twoFingerSpacingDp = prefs.twoFingerSpacingDp
        twoFingerLongPressMs = prefs.twoFingerLongPressMs
        realtimeTwoFinger = prefs.realtimeTwoFinger
        dragLockTimeoutMs = prefs.dragLockTimeoutMs
        haptics = prefs.haptics
        edgeHaptics = prefs.edgeHaptics
        if (!haptics || !edgeHaptics) {
            onEdgeHapticsDisabled()
        }
        onPressFeedbackChanged(pressFeedback)
        onPadDragLockPrefsChanged()
    }

    fun refreshBallGesture(prefs: Prefs) {
        floatingBallSizeDp = prefs.floatingBallSizeDp.coerceIn(FLOATING_BALL_MIN_DP, FLOATING_BALL_MAX_DP)
        ballGesturesEnabled = prefs.ballGesturesEnabled
        ballDiagonalSwipesEnabled = prefs.ballDiagonalSwipesEnabled
        ballSwipeTrackMode = prefs.ballSwipeTrackMode
        ballSwipeCancelOnReturn = prefs.ballSwipeCancelOnReturn
        ballSwipeCancelOnOtherDirection = prefs.ballSwipeCancelOnOtherDirection
        ballSwipeSmartSectors = prefs.ballSwipeSmartSectors
        ballSwipeCardinalSectorDeg = prefs.ballSwipeCardinalSectorDeg
        ballGestureHintEnabled = prefs.ballGestureHintEnabled
        if (!ballGestureHintEnabled) {
            onBallGestureHintDisabled()
        }
        ballActionSingleTap = prefs.ballActionSingleTap
        ballActionDoubleTap = prefs.ballActionDoubleTap
        ballActionHeavyPress = prefs.ballActionHeavyPress
        ballHeavyPressMs = prefs.ballHeavyPressMs
        ballActionLongPress = prefs.ballActionLongPress
        ballLongPressMs = prefs.ballLongPressMs
        val pressSchedule = resolveBallPressSchedule(
            heavyAction = ballActionHeavyPress,
            longHeavyAction = ballActionLongPress,
            configuredHeavyPressMs = ballHeavyPressMs,
            configuredLongPressMs = ballLongPressMs,
        )
        ballScheduledHeavyPressMs = pressSchedule.heavyPressMs
        ballScheduledLongPressMs = pressSchedule.longHeavyPressMs
        ballActionSwipeUp = prefs.ballActionSwipeUp
        ballActionSwipeDown = prefs.ballActionSwipeDown
        ballActionSwipeLeft = prefs.ballActionSwipeLeft
        ballActionSwipeRight = prefs.ballActionSwipeRight
        ballActionSwipeUpLeft = prefs.ballActionSwipeUpLeft
        ballActionSwipeUpRight = prefs.ballActionSwipeUpRight
        ballActionSwipeDownLeft = prefs.ballActionSwipeDownLeft
        ballActionSwipeDownRight = prefs.ballActionSwipeDownRight
        ballActionLongSwipeUp = prefs.ballActionLongSwipeUp
        ballActionLongSwipeDown = prefs.ballActionLongSwipeDown
        ballActionLongSwipeLeft = prefs.ballActionLongSwipeLeft
        ballActionLongSwipeRight = prefs.ballActionLongSwipeRight
        ballActionLongSwipeUpLeft = prefs.ballActionLongSwipeUpLeft
        ballActionLongSwipeUpRight = prefs.ballActionLongSwipeUpRight
        ballActionLongSwipeDownLeft = prefs.ballActionLongSwipeDownLeft
        ballActionLongSwipeDownRight = prefs.ballActionLongSwipeDownRight
        var activeDirMask = 0
        for (dir in SwipeDirection.entries) {
            if (resolveBallShortSwipeAction(dir) != PadAction.NONE ||
                resolveBallLongSwipeAction(dir) != PadAction.NONE
            ) {
                activeDirMask = activeDirMask or swipeDirectionBit(dir)
            }
        }
        ballActiveDirectionMask = activeDirMask
        ballLongSwipeMode = prefs.ballLongSwipeMode
        ballLongSwipeHoldMsUp = prefs.ballLongSwipeHoldMsUp
        ballLongSwipeHoldMsDown = prefs.ballLongSwipeHoldMsDown
        ballLongSwipeHoldMsLeft = prefs.ballLongSwipeHoldMsLeft
        ballLongSwipeHoldMsRight = prefs.ballLongSwipeHoldMsRight
        ballLongSwipeHoldMsUpLeft = prefs.ballLongSwipeHoldMsUpLeft
        ballLongSwipeHoldMsUpRight = prefs.ballLongSwipeHoldMsUpRight
        ballLongSwipeHoldMsDownLeft = prefs.ballLongSwipeHoldMsDownLeft
        ballLongSwipeHoldMsDownRight = prefs.ballLongSwipeHoldMsDownRight
        ballLongSwipeDistanceDpUp = prefs.ballLongSwipeDistanceDpUp
        ballLongSwipeDistanceDpDown = prefs.ballLongSwipeDistanceDpDown
        ballLongSwipeDistanceDpLeft = prefs.ballLongSwipeDistanceDpLeft
        ballLongSwipeDistanceDpRight = prefs.ballLongSwipeDistanceDpRight
        ballLongSwipeDistanceDpUpLeft = prefs.ballLongSwipeDistanceDpUpLeft
        ballLongSwipeDistanceDpUpRight = prefs.ballLongSwipeDistanceDpUpRight
        ballLongSwipeDistanceDpDownLeft = prefs.ballLongSwipeDistanceDpDownLeft
        ballLongSwipeDistanceDpDownRight = prefs.ballLongSwipeDistanceDpDownRight
        ballLongSwipeRepeatUp = prefs.ballLongSwipeRepeatUp
        ballLongSwipeRepeatDown = prefs.ballLongSwipeRepeatDown
        ballLongSwipeRepeatLeft = prefs.ballLongSwipeRepeatLeft
        ballLongSwipeRepeatRight = prefs.ballLongSwipeRepeatRight
        ballLongSwipeRepeatUpLeft = prefs.ballLongSwipeRepeatUpLeft
        ballLongSwipeRepeatUpRight = prefs.ballLongSwipeRepeatUpRight
        ballLongSwipeRepeatDownLeft = prefs.ballLongSwipeRepeatDownLeft
        ballLongSwipeRepeatDownRight = prefs.ballLongSwipeRepeatDownRight
        ballLongSwipeRepeatIntervalMs = prefs.ballLongSwipeRepeatIntervalMs
    }

    fun refreshBallRadial(prefs: Prefs) {
        ballRadialInteractionMode = prefs.ballRadialInteractionMode
        ballRadialRadiusDp = prefs.ballRadialRadiusDp
        ballRadialColor = prefs.ballRadialColor
        ballRadialOpacityPercent = prefs.ballRadialOpacityPercent
        ballRadialShowLabels = prefs.ballRadialShowLabels
        ballRadialKeepOpenRepeatable = prefs.ballRadialKeepOpenRepeatable
        ballRadialSlotActions = prefs.ballRadialSlotActions
    }

    fun refreshFloatingBallSize(prefs: Prefs) {
        floatingBallSizeDp = prefs.floatingBallSizeDp.coerceIn(FLOATING_BALL_MIN_DP, FLOATING_BALL_MAX_DP)
    }

    fun refreshAll(prefs: Prefs) {
        refreshPointer(prefs)
        refreshPadFeedback(prefs)
        refreshBallGesture(prefs)
        refreshBallRadial(prefs)
    }

    fun refreshForKey(prefs: Prefs, key: String?) {
        when (classifyHotPrefKey(key)) {
            HotPrefKeyGroup.ALL -> refreshAll(prefs)
            HotPrefKeyGroup.POINTER -> refreshPointer(prefs)
            HotPrefKeyGroup.PAD_FEEDBACK -> refreshPadFeedback(prefs)
            HotPrefKeyGroup.FLOATING_BALL_SIZE -> refreshFloatingBallSize(prefs)
            HotPrefKeyGroup.BALL_RADIAL -> refreshBallRadial(prefs)
            HotPrefKeyGroup.BALL_GESTURE -> refreshBallGesture(prefs)
            HotPrefKeyGroup.IGNORE -> Unit
        }
    }

    override fun resolveBallShortSwipeAction(dir: SwipeDirection): PadAction =
        resolveBallSwipeAction(
            direction = dir,
            upAction = ballActionSwipeUp,
            downAction = ballActionSwipeDown,
            leftAction = ballActionSwipeLeft,
            rightAction = ballActionSwipeRight,
            upLeftAction = ballActionSwipeUpLeft,
            upRightAction = ballActionSwipeUpRight,
            downLeftAction = ballActionSwipeDownLeft,
            downRightAction = ballActionSwipeDownRight,
        )

    override fun resolveBallLongSwipeAction(dir: SwipeDirection): PadAction =
        resolveBallLongSwipeActionForDir(
            direction = dir,
            upAction = ballActionLongSwipeUp,
            downAction = ballActionLongSwipeDown,
            leftAction = ballActionLongSwipeLeft,
            rightAction = ballActionLongSwipeRight,
            upLeftAction = ballActionLongSwipeUpLeft,
            upRightAction = ballActionLongSwipeUpRight,
            downLeftAction = ballActionLongSwipeDownLeft,
            downRightAction = ballActionLongSwipeDownRight,
        )

    override fun resolveBallLongSwipeHoldMs(dir: SwipeDirection): Int = when (dir) {
        SwipeDirection.UP -> ballLongSwipeHoldMsUp
        SwipeDirection.DOWN -> ballLongSwipeHoldMsDown
        SwipeDirection.LEFT -> ballLongSwipeHoldMsLeft
        SwipeDirection.RIGHT -> ballLongSwipeHoldMsRight
        SwipeDirection.UP_LEFT -> ballLongSwipeHoldMsUpLeft
        SwipeDirection.UP_RIGHT -> ballLongSwipeHoldMsUpRight
        SwipeDirection.DOWN_LEFT -> ballLongSwipeHoldMsDownLeft
        SwipeDirection.DOWN_RIGHT -> ballLongSwipeHoldMsDownRight
    }

    override fun resolveBallLongSwipeDistanceDp(dir: SwipeDirection): Int = when (dir) {
        SwipeDirection.UP -> ballLongSwipeDistanceDpUp
        SwipeDirection.DOWN -> ballLongSwipeDistanceDpDown
        SwipeDirection.LEFT -> ballLongSwipeDistanceDpLeft
        SwipeDirection.RIGHT -> ballLongSwipeDistanceDpRight
        SwipeDirection.UP_LEFT -> ballLongSwipeDistanceDpUpLeft
        SwipeDirection.UP_RIGHT -> ballLongSwipeDistanceDpUpRight
        SwipeDirection.DOWN_LEFT -> ballLongSwipeDistanceDpDownLeft
        SwipeDirection.DOWN_RIGHT -> ballLongSwipeDistanceDpDownRight
    }

    override fun isBallLongSwipeRepeatEffective(dir: SwipeDirection, action: PadAction): Boolean {
        val enabled = when (dir) {
            SwipeDirection.UP -> ballLongSwipeRepeatUp
            SwipeDirection.DOWN -> ballLongSwipeRepeatDown
            SwipeDirection.LEFT -> ballLongSwipeRepeatLeft
            SwipeDirection.RIGHT -> ballLongSwipeRepeatRight
            SwipeDirection.UP_LEFT -> ballLongSwipeRepeatUpLeft
            SwipeDirection.UP_RIGHT -> ballLongSwipeRepeatUpRight
            SwipeDirection.DOWN_LEFT -> ballLongSwipeRepeatDownLeft
            SwipeDirection.DOWN_RIGHT -> ballLongSwipeRepeatDownRight
        }
        return isActionLongSwipeRepeatEffective(action, enabled)
    }

    fun collectBallDirectActions(): List<PadAction> = buildList(20) {
        add(ballActionSingleTap)
        add(ballActionDoubleTap)
        add(ballActionHeavyPress)
        add(ballActionLongPress)
        add(ballActionSwipeUp)
        add(ballActionSwipeDown)
        add(ballActionSwipeLeft)
        add(ballActionSwipeRight)
        add(ballActionLongSwipeUp)
        add(ballActionLongSwipeDown)
        add(ballActionLongSwipeLeft)
        add(ballActionLongSwipeRight)
        if (ballDiagonalSwipesEnabled) {
            add(ballActionSwipeUpLeft)
            add(ballActionSwipeUpRight)
            add(ballActionSwipeDownLeft)
            add(ballActionSwipeDownRight)
            add(ballActionLongSwipeUpLeft)
            add(ballActionLongSwipeUpRight)
            add(ballActionLongSwipeDownLeft)
            add(ballActionLongSwipeDownRight)
        }
    }
}

internal object PrefRefreshMask {
    const val HOT_ALL = 1 shl 0
    const val HOT_POINTER = 1 shl 1
    const val HOT_PAD_FEEDBACK = 1 shl 2
    const val HOT_FLOATING_BALL_SIZE = 1 shl 3
    const val HOT_BALL_RADIAL = 1 shl 4
    const val HOT_BALL_GESTURE = 1 shl 5
    const val THEME_CACHE = 1 shl 6
    const val A11Y_EVENTS = 1 shl 7
    const val TORCH_CALLBACK = 1 shl 8
    const val ASSIST_REFRESH = 1 shl 9
}

internal fun classifyPrefRefreshMask(key: String?): Int {
    var mask = when (classifyHotPrefKey(key)) {
        HotPrefKeyGroup.ALL -> PrefRefreshMask.HOT_ALL
        HotPrefKeyGroup.POINTER -> PrefRefreshMask.HOT_POINTER
        HotPrefKeyGroup.PAD_FEEDBACK -> PrefRefreshMask.HOT_PAD_FEEDBACK
        HotPrefKeyGroup.FLOATING_BALL_SIZE -> PrefRefreshMask.HOT_FLOATING_BALL_SIZE
        HotPrefKeyGroup.BALL_RADIAL -> PrefRefreshMask.HOT_BALL_RADIAL
        HotPrefKeyGroup.BALL_GESTURE -> PrefRefreshMask.HOT_BALL_GESTURE
        HotPrefKeyGroup.IGNORE -> 0
    }
    if (key == null || key == "dynamicColor" || key == "uiAccentColor" || key == "themeMode") {
        mask = mask or PrefRefreshMask.THEME_CACHE
    }
    if (key == null ||
        key == "minimizeOnKeyboard" ||
        key == "minimizedByKeyboard" ||
        key == "minimized" ||
        key == "autoHideLandscape" ||
        key.startsWith("assist")
    ) {
        mask = mask or PrefRefreshMask.A11Y_EVENTS
    }
    if (key == null || key.startsWith("assist") || key == "minimized") {
        mask = mask or PrefRefreshMask.ASSIST_REFRESH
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
        mask = mask or PrefRefreshMask.TORCH_CALLBACK
    }
    return mask
}

/**
 * Pure-JVM batch preference refresh coalescer:
 * merges dozens of synchronous OnSharedPreferenceChangeListener callbacks from a single
 * SharedPreferences.Editor.apply() (such as config import or reset) into one deduplicated
 * refresh per affected subsystem on the next Looper turn.
 */
internal class PrefRefreshCoalescer(
    private val scheduler: GestureDispatchScheduler,
    private val onRefreshHotAll: () -> Unit,
    private val onRefreshPointer: () -> Unit,
    private val onRefreshPadFeedback: () -> Unit,
    private val onRefreshFloatingBallSize: () -> Unit,
    private val onRefreshBallRadial: () -> Unit,
    private val onRefreshBallGesture: () -> Unit,
    private val onInvalidateThemeCache: () -> Unit,
    private val onSyncA11yEvents: () -> Unit,
    private val onSyncTorchCallback: () -> Unit,
    private val onRefreshAssist: () -> Unit = {},
) {
    private var pendingMask: Int = 0
    private var flushScheduled: Boolean = false

    private val flushRunnable = Runnable { flushNow() }

    val hasPending: Boolean
        get() = pendingMask != 0

    fun onKeyChanged(key: String?) {
        val bits = classifyPrefRefreshMask(key)
        if (bits == 0) return
        pendingMask = pendingMask or bits
        if (!flushScheduled) {
            flushScheduled = true
            scheduler.post(flushRunnable)
        }
    }

    fun flushNow() {
        if (flushScheduled) {
            flushScheduled = false
            scheduler.removeCallbacks(flushRunnable)
        }
        val mask = pendingMask
        if (mask == 0) return
        pendingMask = 0

        if ((mask and PrefRefreshMask.HOT_ALL) != 0) {
            onRefreshHotAll()
        } else {
            if ((mask and PrefRefreshMask.HOT_POINTER) != 0) onRefreshPointer()
            if ((mask and PrefRefreshMask.HOT_PAD_FEEDBACK) != 0) onRefreshPadFeedback()
            val refreshedBallGesture = (mask and PrefRefreshMask.HOT_BALL_GESTURE) != 0
            if (refreshedBallGesture) {
                onRefreshBallGesture()
            } else if ((mask and PrefRefreshMask.HOT_FLOATING_BALL_SIZE) != 0) {
                onRefreshFloatingBallSize()
            }
            if ((mask and PrefRefreshMask.HOT_BALL_RADIAL) != 0) onRefreshBallRadial()
        }
        if ((mask and PrefRefreshMask.THEME_CACHE) != 0) onInvalidateThemeCache()
        if ((mask and PrefRefreshMask.A11Y_EVENTS) != 0) onSyncA11yEvents()
        if ((mask and PrefRefreshMask.TORCH_CALLBACK) != 0) onSyncTorchCallback()
        if ((mask and PrefRefreshMask.ASSIST_REFRESH) != 0) onRefreshAssist()
    }

    fun clearPending() {
        if (flushScheduled) {
            flushScheduled = false
            scheduler.removeCallbacks(flushRunnable)
        }
        pendingMask = 0
    }
}
