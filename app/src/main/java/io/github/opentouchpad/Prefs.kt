package io.github.opentouchpad

import android.content.Context
import android.content.SharedPreferences
import android.os.Build

internal const val LIVE_PAD_HOLD_MS = 250

internal fun SharedPreferences.safeGetBoolean(key: String, defValue: Boolean): Boolean = try {
    getBoolean(key, defValue)
} catch (_: ClassCastException) {
    edit().remove(key).apply()
    defValue
}

internal fun SharedPreferences.safeGetInt(key: String, defValue: Int): Int = try {
    getInt(key, defValue)
} catch (_: ClassCastException) {
    edit().remove(key).apply()
    defValue
}

internal fun SharedPreferences.safeGetLong(key: String, defValue: Long): Long = try {
    getLong(key, defValue)
} catch (_: ClassCastException) {
    edit().remove(key).apply()
    defValue
}

internal fun SharedPreferences.safeGetFloat(key: String, defValue: Float): Float = try {
    getFloat(key, defValue)
} catch (_: ClassCastException) {
    edit().remove(key).apply()
    defValue
}

internal fun SharedPreferences.safeGetString(key: String, defValue: String?): String? = try {
    getString(key, defValue)
} catch (_: ClassCastException) {
    edit().remove(key).apply()
    defValue
}

/**
 * 全部设置都存在本地 SharedPreferences，不联网、不上传、无遥测。
 * 通过接口委托组合分组存储（按钮页 / 无障碍辅助 / 悬浮球手势 / 位置），并由独立模块负责历史迁移与配置快照。
 */
class Prefs internal constructor(
    private val sp: SharedPreferences,
    private val pageStore: ButtonPageStore = ButtonPageStore(sp),
    private val assistStore: AssistPrefsStore = AssistPrefsStore(sp),
    private val ballStore: FloatingBallPrefsStore = FloatingBallPrefsStore(sp),
    private val positionStore: OverlayPositionStore = OverlayPositionStore(sp),
) : ButtonPageSettings by pageStore,
    AssistSettings by assistStore,
    FloatingBallSettings by ballStore,
    OverlayPositionSettings by positionStore {
    constructor(ctx: Context) : this(ctx.getSharedPreferences("opentouchpad", Context.MODE_PRIVATE))

    private val snapshotStore = PrefsSnapshotStore(sp, pageStore::clearCaches)

    init {
        PrefsMigration.runStartupRepairAndMigrations(sp)
    }

    // ── 无障碍辅助内部桥接（保持内部类型不暴露为公开接口） ──
    internal var assistSnapStrength: Int
        get() = assistStore.assistSnapStrength
        set(value) { assistStore.assistSnapStrength = value }

    internal var assistSnapBrake: Int
        get() = assistStore.assistSnapBrake
        set(value) { assistStore.assistSnapBrake = value }

    internal var assistSnapRadiusDp: Int
        get() = assistStore.assistSnapRadiusDp
        set(value) { assistStore.assistSnapRadiusDp = value }

    internal var assistSnapHighlight: Boolean
        get() = assistStore.assistSnapHighlight
        set(value) { assistStore.assistSnapHighlight = value }

    internal fun findDuplicateSwitchSlot(slot: Int, code: Int): Int? =
        assistStore.findDuplicateSwitchSlot(slot, code)

    internal fun setSwitchBinding(
        slot: Int,
        code: Int,
        action: String,
        maxKeyCode: Int = AssistActions.MAX_SWITCH_KEY_CODE,
    ): SwitchBindingSaveResult = assistStore.setSwitchBinding(slot, code, action, maxKeyCode)

    // ── 位置解析内部桥接 ──
    internal fun resolvePadPosition(landscape: Boolean, panelW: Int, panelH: Int, screenW: Int, screenH: Int): PanelPosition? =
        positionStore.resolvePadPosition(landscape, panelW, panelH, screenW, screenH)

    internal fun resolveBallPosition(landscape: Boolean, ballSize: Int, screenW: Int, screenH: Int): PanelPosition? =
        positionStore.resolveBallPosition(landscape, ballSize, screenW, screenH)

    // ── 外观与实时预览 ──
    var themeMode: ThemeMode
        get() = sp.safeGetString("themeMode", null)?.let { ThemeMode.fromId(it) } ?: ThemeMode.LIGHT
        set(v) = sp.edit().putString("themeMode", v.id).apply()

    /** 设置界面强调色（按钮与滑动条）；0 表示跟随主题默认色。 */
    var uiAccentColor: Int
        get() = sp.safeGetInt("uiAccentColor", 0)
        set(v) = sp.edit().putInt("uiAccentColor", v).apply()

    /** 是否启用跟随系统动态配色 (Material You)。默认关闭。 */
    var dynamicColor: Boolean
        get() = sp.safeGetBoolean("dynamicColor", false)
        set(v) = sp.edit().putBoolean("dynamicColor", v).apply()

    /** 设置页自定义背景遮罩浓度 (10% ~ 95%)，默认 70% */
    var settingsBgScrimPercent: Int
        get() = sp.safeGetInt("settingsBgScrimPercent", 70)
        set(v) = sp.edit().putInt("settingsBgScrimPercent", v.coerceIn(10, 95)).apply()

    private fun getLiveInt(key: String, defaultValue: Int): Int =
        LiveIntPreviewStore.get(sp, key, defaultValue)

    private fun putLiveInt(key: String, value: Int) =
        LiveIntPreviewStore.put(sp, key, value)

    /** 触控板自定义背景横向焦点位置 (0% ~ 100%)，默认 50% (居中) */
    var touchpadBgFocusXPercent: Int
        get() = getLiveInt("touchpadBgFocusXPercent", 50).coerceIn(0, 100)
        set(v) = putLiveInt("touchpadBgFocusXPercent", v.coerceIn(0, 100))

    /** 触控板自定义背景纵向焦点位置 (0% ~ 100%)，0% 为顶部(脸部)，50% 为居中，100% 为底部，默认 50% */
    var touchpadBgFocusYPercent: Int
        get() = getLiveInt("touchpadBgFocusYPercent", 50).coerceIn(0, 100)
        set(v) = putLiveInt("touchpadBgFocusYPercent", v.coerceIn(0, 100))

    fun previewPanelWidthDp(v: Int) = LiveIntPreviewStore.set("panelWidthDp", v)
    fun previewExtraHeightDp(v: Int) = LiveIntPreviewStore.set("extraHeightDp", v)
    fun previewTouchpadBgFocusXPercent(v: Int) = LiveIntPreviewStore.set("touchpadBgFocusXPercent", v.coerceIn(0, 100))
    fun previewTouchpadBgFocusYPercent(v: Int) = LiveIntPreviewStore.set("touchpadBgFocusYPercent", v.coerceIn(0, 100))
    fun previewOpacityPercent(v: Int) =
        LiveIntPreviewStore.set("opacity", v.coerceIn(BUTTON_OPACITY_MIN_PERCENT, BUTTON_OPACITY_MAX_PERCENT))
    fun previewTouchpadOpacityPercent(v: Int) =
        LiveIntPreviewStore.set("touchpadOpacity", v.coerceIn(TOUCHPAD_OPACITY_MIN_PERCENT, TOUCHPAD_OPACITY_MAX_PERCENT))
    fun previewButtonSpacingDp(v: Int) = LiveIntPreviewStore.set("buttonSpacing", v)
    fun previewFloatingBallSizeDp(v: Int) = LiveIntPreviewStore.set("floatingBallSize", v)
    fun previewFloatingBallOpacityPercent(v: Int) = LiveIntPreviewStore.set("floatingBallOpacity", v)
    fun previewCursorSizeDp(v: Int) = LiveIntPreviewStore.set("cursorSize", v)
    fun previewCursorOpacityPercent(v: Int) = LiveIntPreviewStore.set("cursorOpacity", v)
    fun previewDragHandSizeDp(v: Int) =
        LiveIntPreviewStore.set("dragHandSize", v.coerceIn(DRAG_HAND_MIN_DP, DRAG_HAND_MAX_DP))
    fun previewDragHandOpacityPercent(v: Int) =
        LiveIntPreviewStore.set("dragHandOpacity", v.coerceIn(DRAG_HAND_OPACITY_MIN_PERCENT, DRAG_HAND_OPACITY_MAX_PERCENT))

    // ── 光标 ──
    var sensitivity: Float
        get() = sp.safeGetFloat("sensitivity", 1.4f)
        set(v) = sp.edit().putFloat("sensitivity", v).apply()

    /** 动态指针倍率开关；默认关闭。拖动微调独立生效。 */
    var pointerAccelEnabled: Boolean
        get() = sp.safeGetBoolean("pointerAccelEnabled", false)
        set(v) = sp.edit().putBoolean("pointerAccelEnabled", v).apply()

    /** 慢移最低倍率（百分比，25..100 对应 0.25×..1.00×）；默认 100（1.00×，关闭慢移减速区）。 */
    var pointerAccelMinPercent: Int
        get() = sp.safeGetInt("pointerAccelMinPercent", POINTER_ACCEL_MIN_PERCENT_DEFAULT)
            .coerceIn(pointerMinPercentRange)
        set(v) = sp.edit()
            .putInt("pointerAccelMinPercent", v.coerceIn(pointerMinPercentRange))
            .apply()

    /** 快滑最高倍率（百分比，100..250 对应 1.00×..2.50×）；默认 145（1.45×）。 */
    var pointerAccelMaxPercent: Int
        get() = sp.safeGetInt("pointerAccelMaxPercent", POINTER_ACCEL_MAX_PERCENT_DEFAULT)
            .coerceIn(POINTER_ACCEL_MAX_PERCENT_MIN, POINTER_ACCEL_MAX_PERCENT_MAX)
        set(v) = sp.edit()
            .putInt("pointerAccelMaxPercent", v.coerceIn(POINTER_ACCEL_MAX_PERCENT_MIN, POINTER_ACCEL_MAX_PERCENT_MAX))
            .apply()

    /** 提速触发速度（dp/s，60..400）；默认 160 dp/s。 */
    var pointerAccelThresholdDpPerSec: Int
        get() = sp.safeGetInt("pointerAccelThresholdDpPerSec", POINTER_ACCEL_THRESHOLD_DEFAULT_DP_PER_SEC)
            .coerceIn(POINTER_ACCEL_THRESHOLD_MIN_DP_PER_SEC, POINTER_ACCEL_THRESHOLD_MAX_DP_PER_SEC)
        set(v) = sp.edit()
            .putInt(
                "pointerAccelThresholdDpPerSec",
                v.coerceIn(POINTER_ACCEL_THRESHOLD_MIN_DP_PER_SEC, POINTER_ACCEL_THRESHOLD_MAX_DP_PER_SEC),
            )
            .apply()

    private fun readTuning(slider: CursorTuning.Slider): Int =
        slider.normalize(sp.safeGetInt(slider.key, slider.default))

    private fun writeTuning(slider: CursorTuning.Slider, value: Int) {
        sp.edit().putInt(slider.key, slider.normalize(value)).apply()
    }

    var cursorStartDeadzoneDp: Int
        get() = readTuning(CursorTuning.startDeadzone)
        set(v) = writeTuning(CursorTuning.startDeadzone, v)

    var pointerSmoothingMs: Int
        get() = readTuning(CursorTuning.smoothing)
        set(v) = writeTuning(CursorTuning.smoothing, v)

    var pointerSmoothingDragOnly: Boolean
        get() = sp.safeGetBoolean(CursorTuning.DRAG_ONLY_KEY, CursorTuning.DRAG_ONLY_DEFAULT)
        set(v) = sp.edit().putBoolean(CursorTuning.DRAG_ONLY_KEY, v).apply()

    var dragPrecisionPercent: Int
        get() = readTuning(CursorTuning.precision)
        set(v) = writeTuning(CursorTuning.precision, v)

    var dragEndSettleMs: Int
        get() = readTuning(CursorTuning.endSettle)
        set(v) = writeTuning(CursorTuning.endSettle, v)

    var dragLockDropGuardMs: Int
        get() = readTuning(CursorTuning.dropGuard)
        set(v) = writeTuning(CursorTuning.dropGuard, v)

    var cursorSizeDp: Int
        get() = getLiveInt("cursorSize", CURSOR_DEFAULT_DP).coerceIn(CURSOR_MIN_DP, CURSOR_MAX_DP)
        set(v) {
            LiveIntPreviewStore.clear("cursorSize")
            val clamped = v.coerceIn(CURSOR_MIN_DP, CURSOR_MAX_DP)
            val editor = sp.edit()
            if (!sp.contains("dragHandSize")) {
                val prevHand = sp.safeGetInt("cursorSize", DRAG_HAND_DEFAULT_DP)
                    .coerceIn(DRAG_HAND_MIN_DP, DRAG_HAND_MAX_DP)
                editor.putInt("dragHandSize", prevHand)
            }
            editor.putInt("cursorSize", clamped).apply()
        }

    var cursorOpacityPercent: Int
        get() = getLiveInt("cursorOpacity", 100).coerceIn(10, 100)
        set(v) {
            LiveIntPreviewStore.clear("cursorOpacity")
            val clamped = v.coerceIn(10, 100)
            val editor = sp.edit()
            if (!sp.contains("dragHandOpacity")) {
                val prevHandOpacity = sp.safeGetInt("cursorOpacity", DRAG_HAND_OPACITY_DEFAULT_PERCENT)
                    .coerceIn(DRAG_HAND_OPACITY_MIN_PERCENT, DRAG_HAND_OPACITY_MAX_PERCENT)
                editor.putInt("dragHandOpacity", prevHandOpacity)
            }
            editor.putInt("cursorOpacity", clamped).apply()
        }

    /** 拖动抓手尺寸（8..160 dp），未单独设置时沿用旧版光标尺寸。 */
    var dragHandSizeDp: Int
        get() = getLiveInt("dragHandSize", sp.safeGetInt("cursorSize", DRAG_HAND_DEFAULT_DP))
            .coerceIn(DRAG_HAND_MIN_DP, DRAG_HAND_MAX_DP)
        set(v) = putLiveInt("dragHandSize", v.coerceIn(DRAG_HAND_MIN_DP, DRAG_HAND_MAX_DP))

    /** 拖动抓手不透明度（0%..100%），未单独设置时沿用旧版光标不透明度。 */
    var dragHandOpacityPercent: Int
        get() = getLiveInt("dragHandOpacity", sp.safeGetInt("cursorOpacity", DRAG_HAND_OPACITY_DEFAULT_PERCENT))
            .coerceIn(DRAG_HAND_OPACITY_MIN_PERCENT, DRAG_HAND_OPACITY_MAX_PERCENT)
        set(v) = putLiveInt("dragHandOpacity", v.coerceIn(DRAG_HAND_OPACITY_MIN_PERCENT, DRAG_HAND_OPACITY_MAX_PERCENT))

    var cursorColor: Int
        get() = sp.safeGetInt("cursorColor", 0xFF141413.toInt())
        set(v) = sp.edit().putInt("cursorColor", v).apply()

    /** 点击光圈视觉反馈开关。默认开启。 */
    var touchRingEnabled: Boolean
        get() = sp.safeGetBoolean("touchRingEnabled", true)
        set(v) = sp.edit().putBoolean("touchRingEnabled", v).apply()

    /** 点击光圈颜色；0 表示跟随主题默认陶土色。 */
    var touchRingColor: Int
        get() = sp.safeGetInt("touchRingColor", 0)
        set(v) = sp.edit().putInt("touchRingColor", v).apply()

    // ── 触控板与悬浮球外观 ──
    /** 触控板颜色；0 表示跟随主题默认色。 */
    var touchpadColor: Int
        get() = sp.safeGetInt("touchpadColor", 0)
        set(v) = sp.edit().putInt("touchpadColor", v).apply()

    /** Legacy pad height retained for preference compatibility. */
    var padHeightDp: Int
        get() = sp.safeGetInt("padHeight", 240)
        set(v) = sp.edit().putInt("padHeight", v).apply()

    var padWidthPercent: Int
        get() = sp.safeGetInt("padWidthPercent", 96)
        set(v) = sp.edit().putInt("padWidthPercent", v).apply()

    /** Absolute panel width in dp. 0 keeps the legacy percentage-based width. */
    var panelWidthDp: Int
        get() = getLiveInt("panelWidthDp", DEFAULT_PANEL_WIDTH_DP)
        set(v) = putLiveInt("panelWidthDp", v)

    /** Overall overlay height in dp. 0 keeps the legacy pad-height preference. */
    var controlHeightDp: Int
        get() = sp.safeGetInt("controlHeightDp", 0).takeIf { it > 0 }
            ?: if (sp.contains("padHeight")) {
                (padHeightDp + 168).coerceIn(CONTROL_MIN_SIZE_DP, CONTROL_MAX_SIZE_DP)
            } else {
                248
            }
        set(v) = sp.edit().putInt("controlHeightDp", v).apply()

    /** 面板高度超出最紧凑网格的部分（dp），只加高触控板。0 = 最紧凑。 */
    var extraHeightDp: Int
        get() = getLiveInt("extraHeightDp", 0)
        set(v) = putLiveInt("extraHeightDp", v)

    /** 按键不透明度（20%–100%），默认 75%。首次调整前若尚未独立保存触控板不透明度，先保留旧值避免联动变化。 */
    var opacityPercent: Int
        get() = getLiveInt("opacity", 75).coerceIn(BUTTON_OPACITY_MIN_PERCENT, BUTTON_OPACITY_MAX_PERCENT)
        set(v) {
            LiveIntPreviewStore.clear("opacity")
            val clamped = v.coerceIn(BUTTON_OPACITY_MIN_PERCENT, BUTTON_OPACITY_MAX_PERCENT)
            val editor = sp.edit()
            if (!sp.contains("touchpadOpacity")) {
                val prevTouchpadOpacity = sp.safeGetInt("opacity", 75)
                    .coerceIn(TOUCHPAD_OPACITY_MIN_PERCENT, TOUCHPAD_OPACITY_MAX_PERCENT)
                editor.putInt("touchpadOpacity", prevTouchpadOpacity)
            }
            editor.putInt("opacity", clamped).apply()
        }

    /** 触控板不透明度（0%–100%），升级用户未单独设置时沿用旧版 "opacity" 值。 */
    var touchpadOpacityPercent: Int
        get() = getLiveInt("touchpadOpacity", sp.safeGetInt("opacity", 75))
            .coerceIn(TOUCHPAD_OPACITY_MIN_PERCENT, TOUCHPAD_OPACITY_MAX_PERCENT)
        set(v) = putLiveInt("touchpadOpacity", v.coerceIn(TOUCHPAD_OPACITY_MIN_PERCENT, TOUCHPAD_OPACITY_MAX_PERCENT))

    var floatingBallSizeDp: Int
        get() = getLiveInt("floatingBallSize", 64)
        set(v) = putLiveInt("floatingBallSize", v)

    /** 收起时完全不显示悬浮球；从设置页「显示／隐藏触控板」展开。 */
    var hideFloatingBall: Boolean
        get() = sp.safeGetBoolean("hideFloatingBall", false)
        set(v) = sp.edit().putBoolean("hideFloatingBall", v).apply()

    /** 悬浮球颜色；0 表示跟随主题的默认陶土色。 */
    var floatingBallColor: Int
        get() = sp.safeGetInt("floatingBallColor", 0)
        set(v) = sp.edit().putInt("floatingBallColor", v).apply()

    var floatingBallOpacityPercent: Int
        get() = getLiveInt("floatingBallOpacity", 90)
        set(v) = putLiveInt("floatingBallOpacity", v)

    fun setPanelSize(widthDp: Int, widthPercent: Int, extraHeightDp: Int) {
        LiveIntPreviewStore.clear("panelWidthDp")
        LiveIntPreviewStore.clear("extraHeightDp")
        sp.edit()
            .putInt("panelWidthDp", widthDp)
            .putInt("padWidthPercent", widthPercent)
            .putInt("extraHeightDp", extraHeightDp)
            .apply()
    }

    // ── 窗口状态与保活 ──
    var minimized: Boolean
        get() = sp.safeGetBoolean("minimized", false)
        set(v) = sp.edit().putBoolean("minimized", v).apply()

    fun setMinimizedState(minimized: Boolean, minimizedByKeyboard: Boolean) {
        sp.edit()
            .putBoolean("minimized", minimized)
            .putBoolean("minimizedByKeyboard", minimizedByKeyboard)
            .apply()
    }

    var autoHideLandscape: Boolean
        get() = sp.safeGetBoolean("autoHideLandscape", true)
        set(v) = sp.edit().putBoolean("autoHideLandscape", v).apply()

    var minimizeOnKeyboard: Boolean
        get() = sp.safeGetBoolean("minimizeOnKeyboard", true)
        set(v) = sp.edit().putBoolean("minimizeOnKeyboard", v).apply()

    var excludeFromRecents: Boolean
        get() = sp.safeGetBoolean("excludeFromRecents", false)
        set(v) = sp.edit().putBoolean("excludeFromRecents", v).apply()

    /** 是否开启常驻通知栏保活。开启后在系统状态栏显示一条静音通知，防止系统一键清理杀死服务。 */
    var keepAliveNotification: Boolean
        get() = sp.safeGetBoolean("keepAliveNotification", false)
        set(v) = sp.edit().putBoolean("keepAliveNotification", v).apply()

    /** 是否开启强制保持无障碍运行（需通过 ADB 或 Root 授予 WRITE_SECURE_SETTINGS 权限）。 */
    var forceKeepAccessibility: Boolean
        get() = sp.safeGetBoolean("forceKeepAccessibility", false)
        set(v) = sp.edit().putBoolean("forceKeepAccessibility", v).apply()

    /** 僵尸重绑第一阶段主动移除自身组件的时间戳（wall-clock ms），0 表示无待完成恢复意图。 */
    var pendingZombieRebindRecoveryMs: Long
        get() = sp.safeGetLong("pendingZombieRebindRecoveryMs", 0L)
        set(v) = sp.edit().putLong("pendingZombieRebindRecoveryMs", v).apply()

    /** 同步落盘僵尸重绑自移除意图，确保进程在第一阶段移除后若意外退出仍可在下次启动感知恢复。 */
    internal fun commitPendingZombieRebindRecoveryMs(value: Long): Boolean =
        runCatching { sp.edit().putLong("pendingZombieRebindRecoveryMs", value).commit() }.getOrDefault(false)

    /** 当前的收起是不是「键盘弹出自动收起」造成的（键盘收起时据此自动还原；存下来，服务重启后也有效）。 */
    var minimizedByKeyboard: Boolean
        get() = sp.safeGetBoolean("minimizedByKeyboard", false)
        set(v) = sp.edit().putBoolean("minimizedByKeyboard", v).apply()

    // ── 按钮与手感 ──
    var buttonRadiusDp: Int
        get() = sp.safeGetInt("buttonRadius", 14)
        set(v) = sp.edit().putInt("buttonRadius", v).apply()

    var buttonSpacingDp: Int
        get() = getLiveInt("buttonSpacing", DEFAULT_BUTTON_SPACING_DP)
        set(v) = putLiveInt("buttonSpacing", v)

    var longPressButtonToCustomize: Boolean
        get() = sp.safeGetBoolean("longPressButtonToCustomize", true)
        set(v) = sp.edit().putBoolean("longPressButtonToCustomize", v).apply()

    /** 长按按钮弹出自定义动作选择器的判定时长（300–3000 ms）。默认 1000 ms（1 秒）。最长 3 秒。 */
    var buttonCustomizeHoldMs: Int
        get() = resolveButtonCustomizeHoldMs(sp.safeGetInt("buttonCustomizeHoldMs", BUTTON_CUSTOMIZE_HOLD_DEFAULT_MS))
        set(v) = sp.edit().putInt("buttonCustomizeHoldMs", resolveButtonCustomizeHoldMs(v)).apply()

    var pinchDurationMs: Int
        get() = sp.safeGetInt("pinchDurationMs", DEFAULT_PINCH_DURATION_MS).coerceIn(PINCH_DURATION_MS)
        set(v) = sp.edit().putInt("pinchDurationMs", v.coerceIn(PINCH_DURATION_MS)).apply()

    var pinchGapMs: Int
        get() = sp.safeGetInt("pinchGapMs", DEFAULT_PINCH_GAP_MS).coerceIn(PINCH_GAP_MS)
        set(v) = sp.edit().putInt("pinchGapMs", v.coerceIn(PINCH_GAP_MS)).apply()

    // Use the faster default only while live input is available. An explicit
    // slider value (including an imported one) always takes precedence.
    var longPressMs: Int
        get() = sp.safeGetInt(
            "longPressMs", if (Build.VERSION.SDK_INT >= LIVE_GESTURE_MIN_API && realtimeSingleSwipe) LIVE_PAD_HOLD_MS else 600,
        )
        set(v) = sp.edit().putInt("longPressMs", v).apply()

    var realtimeSingleSwipe: Boolean
        get() = sp.safeGetBoolean("realtimeSingleSwipe", false)
        set(v) = sp.edit().putBoolean("realtimeSingleSwipe", v).apply()

    /** 「光标处长按」（LONG_PRESS）在屏幕上保持按压的时长（300–3000 ms）。 */
    var cursorHoldMs: Int
        get() = sp.safeGetInt("cursorHoldMs", CURSOR_HOLD_DEFAULT_MS).coerceIn(CURSOR_HOLD_MIN_MS, CURSOR_HOLD_MAX_MS)
        set(v) = sp.edit().putInt("cursorHoldMs", v.coerceIn(CURSOR_HOLD_MIN_MS, CURSOR_HOLD_MAX_MS)).apply()

    /** 「拖拽锁定」执行前在起点长按的时长（0–3000 ms）；0 表示不长按直接拖动。默认 600 ms。 */
    var dragLockHoldMs: Int
        get() = resolveDragLockHoldMs(sp.safeGetInt("dragLockHoldMs", DRAG_LOCK_HOLD_DEFAULT_MS))
        set(v) = sp.edit().putInt("dragLockHoldMs", resolveDragLockHoldMs(v)).apply()

    /** 是否开启触控板二阶长按触发拖拽锁定（以及原地轻点触控板落位）。默认开启。 */
    var padDragLockGestureEnabled: Boolean
        get() = sp.safeGetBoolean("padDragLockGestureEnabled", true)
        set(v) = sp.edit().putBoolean("padDragLockGestureEnabled", v).apply()

    /** 触控板二阶长按在触发一阶长按后额外按住的时长（200–1500 ms）。默认 400 ms。 */
    var padDragLockExtraHoldMs: Int
        get() = resolvePadDragLockExtraHoldMs(sp.safeGetInt("padDragLockExtraHoldMs", PAD_DRAG_LOCK_EXTRA_HOLD_DEFAULT_MS))
        set(v) = sp.edit().putInt("padDragLockExtraHoldMs", resolvePadDragLockExtraHoldMs(v)).apply()

    var twoFingerHandSizeDp: Int
        get() = TwoFingerLayout.handSize.run { normalize(getLiveInt(key, default)) }
        set(v) = TwoFingerLayout.handSize.run { putLiveInt(key, normalize(v)) }

    fun previewTwoFingerHandSizeDp(v: Int) =
        TwoFingerLayout.handSize.run { LiveIntPreviewStore.set(key, normalize(v)) }

    var twoFingerOrientation: TwoFingerOrientation
        get() = TwoFingerOrientation.fromId(sp.safeGetString(TwoFingerOrientation.KEY, null))
        set(v) = sp.edit().putString(TwoFingerOrientation.KEY, v.id).apply()

    var twoFingerSpacingDp: Int
        get() = readTuning(TwoFingerLayout.spacing)
        set(v) = writeTuning(TwoFingerLayout.spacing, v)

    var twoFingerLongPressMs: Int
        get() = TwoFingerTiming.longPress.run {
            val live = Build.VERSION.SDK_INT >= LIVE_GESTURE_MIN_API && realtimeTwoFinger
            normalize(sp.safeGetInt(key, if (live) LIVE_PAD_HOLD_MS else default))
        }
        set(v) = writeTuning(TwoFingerTiming.longPress, v)

    var realtimeTwoFinger: Boolean
        get() = sp.safeGetBoolean("realtimeTwoFinger", false)
        set(v) = sp.edit().putBoolean("realtimeTwoFinger", v).apply()

    /** 拖拽锁定无操作自动取消超时时长（0–30000 ms）；0 表示关闭。默认 5000 ms。 */
    var dragLockTimeoutMs: Int
        get() = resolveDragLockTimeoutMs(sp.safeGetInt("dragLockTimeoutMs", DRAG_LOCK_TIMEOUT_DEFAULT_MS))
        set(v) = sp.edit().putInt("dragLockTimeoutMs", resolveDragLockTimeoutMs(v)).apply()

    /** 边缘触发宽度（dp）：从触控板边缘这一圈（含圆角外侧）开始的触摸整段忽略。0 = 关闭。 */
    var padEdgeDeadZoneDp: Int
        get() = sp.safeGetInt("padEdgeDeadZone", PAD_EDGE_DEAD_ZONE_DEFAULT_DP).coerceIn(0, PAD_EDGE_DEAD_ZONE_MAX_DP)
        set(v) = sp.edit().putInt("padEdgeDeadZone", v.coerceIn(0, PAD_EDGE_DEAD_ZONE_MAX_DP)).apply()

    var scrollDistanceDp: Int
        get() = sp.safeGetInt("scrollDistance", 180)
        set(v) = sp.edit().putInt("scrollDistance", v).apply()

    var haptics: Boolean
        get() = sp.safeGetBoolean("haptics", true)
        set(v) = sp.edit().putBoolean("haptics", v).apply()

    var edgeHaptics: Boolean
        get() = sp.safeGetBoolean("edgeHaptics", true)
        set(v) = sp.edit().putBoolean("edgeHaptics", v).apply()

    var pressFeedback: Boolean
        get() = sp.safeGetBoolean("pressFeedback", true)
        set(v) = sp.edit().putBoolean("pressFeedback", v).apply()

    fun registerChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        sp.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        sp.unregisterOnSharedPreferenceChangeListener(listener)
    }

    // ── 配置快照与重置 ──
    internal fun preparePortableExport(appVersion: String): () -> String =
        snapshotStore.preparePortableExport(appVersion)

    fun exportPortableSnapshot(): Map<String, Any> =
        snapshotStore.exportPortableSnapshot()

    fun applyPortableSnapshot(
        entries: Map<String, Any>,
        allowEmptySnapshot: Boolean = false,
    ): Boolean = snapshotStore.applyPortableSnapshot(entries, allowEmptySnapshot)

    fun resetAll() = snapshotStore.resetAll()

    companion object {
        internal fun setLivePreviewInt(key: String, value: Int) = LiveIntPreviewStore.set(key, value)
        internal fun clearLivePreviewInt(key: String) = LiveIntPreviewStore.clear(key)
        fun clearAllLivePreviews() = LiveIntPreviewStore.clearAll()
    }
}
