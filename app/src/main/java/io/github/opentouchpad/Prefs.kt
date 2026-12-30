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

/** 全部设置都存在本地 SharedPreferences，不联网、不上传、无遥测。 */
class Prefs internal constructor(
    private val sp: SharedPreferences,
    private val pageStore: ButtonPageStore = ButtonPageStore(sp),
) : ButtonPageSettings by pageStore {
    constructor(ctx: Context) : this(ctx.getSharedPreferences("opentouchpad", Context.MODE_PRIVATE))

    fun featureEnabled(key: String): Boolean = sp.safeGetBoolean("assist_$key", false)

    fun setFeatureEnabled(key: String, enabled: Boolean) {
        sp.edit().putBoolean("assist_$key", enabled).apply()
    }

    internal var assistSnapStrength: Int
        get() = sp.safeGetInt(AssistSnapConfig.KEY_STRENGTH, AssistSnapConfig.DEFAULT_STRENGTH)
            .coerceIn(AssistSnapConfig.MIN_STRENGTH, AssistSnapConfig.MAX_STRENGTH)
        set(value) = sp.edit()
            .putInt(AssistSnapConfig.KEY_STRENGTH, value.coerceIn(AssistSnapConfig.MIN_STRENGTH, AssistSnapConfig.MAX_STRENGTH))
            .apply()

    internal var assistSnapBrake: Int
        get() = sp.safeGetInt(AssistSnapConfig.KEY_BRAKE, AssistSnapConfig.DEFAULT_BRAKE)
            .coerceIn(AssistSnapConfig.MIN_BRAKE, AssistSnapConfig.MAX_BRAKE)
        set(value) = sp.edit()
            .putInt(AssistSnapConfig.KEY_BRAKE, value.coerceIn(AssistSnapConfig.MIN_BRAKE, AssistSnapConfig.MAX_BRAKE))
            .apply()

    internal var assistSnapRadiusDp: Int
        get() = sp.safeGetInt(AssistSnapConfig.KEY_RADIUS, AssistSnapConfig.DEFAULT_RADIUS_DP)
            .coerceIn(AssistSnapConfig.MIN_RADIUS_DP, AssistSnapConfig.MAX_RADIUS_DP)
        set(value) = sp.edit()
            .putInt(AssistSnapConfig.KEY_RADIUS, value.coerceIn(AssistSnapConfig.MIN_RADIUS_DP, AssistSnapConfig.MAX_RADIUS_DP))
            .apply()

    internal var assistSnapHighlight: Boolean
        get() = sp.safeGetBoolean(AssistSnapConfig.KEY_SHOW_HIGHLIGHT, AssistSnapConfig.DEFAULT_SHOW_HIGHLIGHT)
        set(value) = sp.edit().putBoolean(AssistSnapConfig.KEY_SHOW_HIGHLIGHT, value).apply()

    var dwellDelayMs: Int
        get() = sp.safeGetInt("assistDwellDelay", 1200).coerceIn(500, 4000)
        set(value) = sp.edit().putInt("assistDwellDelay", value.coerceIn(500, 4000)).apply()

    fun switchKey(slot: Int): Int {
        val safeSlot = slot.coerceIn(0, 3)
        val defaultCode = AssistActions.defaultSwitchKey(safeSlot)
        return sp.safeGetInt("assistKey_$safeSlot", defaultCode)
            .takeIf(AssistActions::isValidSwitchKeyCode)
            ?: defaultCode
    }

    fun setSwitchKey(slot: Int, code: Int) {
        if (!AssistActions.isValidSwitchKeyCode(code)) return
        sp.edit().putInt("assistKey_${slot.coerceIn(0, 3)}", code).apply()
    }

    fun switchAction(slot: Int): String {
        val safeSlot = slot.coerceIn(0, 3)
        return sp.safeGetString("assistKeyAction_$safeSlot", null)
            ?.trim()
            ?.takeIf(AssistActions::isValidAction)
            ?: AssistActions.defaultSwitchAction(safeSlot)
    }

    fun setSwitchAction(slot: Int, action: String) {
        val normalized = action.trim()
        if (!AssistActions.isValidAction(normalized)) return
        sp.edit().putString("assistKeyAction_${slot.coerceIn(0, 3)}", normalized).apply()
    }

    internal fun findDuplicateSwitchSlot(slot: Int, code: Int): Int? {
        val safeSlot = slot.coerceIn(0, 3)
        return (0..3).firstOrNull { other -> other != safeSlot && switchKey(other) == code }
    }

    internal fun setSwitchBinding(
        slot: Int,
        code: Int,
        action: String,
        maxKeyCode: Int = AssistActions.MAX_SWITCH_KEY_CODE,
    ): SwitchBindingSaveResult {
        val safeSlot = slot.coerceIn(0, 3)
        val upperBound = maxKeyCode.coerceIn(AssistActions.MIN_SWITCH_KEY_CODE, AssistActions.MAX_SWITCH_KEY_CODE)
        if (code !in AssistActions.MIN_SWITCH_KEY_CODE..upperBound) {
            return SwitchBindingSaveResult.INVALID_KEY
        }
        val normalized = action.trim()
        if (!AssistActions.isValidAction(normalized)) {
            return SwitchBindingSaveResult.INVALID_ACTION
        }
        if (findDuplicateSwitchSlot(safeSlot, code) != null) {
            return SwitchBindingSaveResult.DUPLICATE_KEY
        }
        sp.edit()
            .putInt("assistKey_$safeSlot", code)
            .putString("assistKeyAction_$safeSlot", normalized)
            .apply()
        return SwitchBindingSaveResult.SAVED
    }

    fun gestureAction(name: String): String? =
        sp.safeGetString("assistGesture_$name", null)?.trim()?.takeIf(AssistActions::isValidAction)

    fun setGestureAction(name: String, action: String) {
        val normalized = action.trim()
        if (AssistActions.isValidAction(normalized)) {
            sp.edit().putString("assistGesture_$name", normalized).apply()
        } else {
            clearGestureAction(name)
        }
    }

    var gestureTwoFingerEntryEnabled: Boolean
        get() = sp.safeGetBoolean("assist_gesture_two_finger", false)
        set(value) = sp.edit().putBoolean("assist_gesture_two_finger", value).apply()

    fun clearGestureAction(name: String) {
        sp.edit().remove("assistGesture_$name").apply()
    }

    init {
        repairCorruptPreferences()
        // live.5 stored the child switch even when its parent was off.
        // The original master switch alone controls live single-finger input.
        if (sp.contains("realtimeSinglePress")) sp.edit().remove("realtimeSinglePress").apply()
        // Cursor smoothing is handled solely by MutablePointerFilter under Cursor settings.
        if (sp.contains("assist_smoothing")) sp.edit().remove("assist_smoothing").apply()
        // Target snap now always uses center-snap semantics; remove legacy mode toggle key.
        if (sp.contains("assistSnapCenter")) sp.edit().remove("assistSnapCenter").apply()
        // Capture & click-correction radii were merged into a single outer assist radius setting.
        if (sp.contains("assistSnapCaptureRadiusDp") || sp.contains("assistSnapClickRadiusDp")) {
            val e = sp.edit()
            if (!sp.contains(AssistSnapConfig.KEY_RADIUS)) {
                val cap = if (sp.contains("assistSnapCaptureRadiusDp")) {
                    sp.safeGetInt("assistSnapCaptureRadiusDp", AssistSnapConfig.DEFAULT_RADIUS_DP)
                } else {
                    null
                }
                val clk = if (sp.contains("assistSnapClickRadiusDp")) {
                    sp.safeGetInt("assistSnapClickRadiusDp", AssistSnapConfig.DEFAULT_RADIUS_DP)
                } else {
                    null
                }
                val merged = listOfNotNull(cap, clk).max()
                    .coerceIn(AssistSnapConfig.MIN_RADIUS_DP, AssistSnapConfig.MAX_RADIUS_DP)
                e.putInt(AssistSnapConfig.KEY_RADIUS, merged)
            }
            e.remove("assistSnapCaptureRadiusDp").remove("assistSnapClickRadiusDp").apply()
        }
        migrateCompactLayout()
        migrateUniformGrid()
        migrateWarmColors()
        migrateDarkCursor()
    }

    /** Runs one-time startup type repair per SharedPreferences instance to avoid repeated full scans. */
    private fun repairCorruptPreferences() {
        val shouldScan = synchronized(repairedStores) { repairedStores.add(sp) }
        if (!shouldScan) return
        val snapshot = runCatching { sp.all }.getOrNull() ?: return
        val corruptKeys = findCorruptPreferenceKeys(snapshot)
        if (corruptKeys.isEmpty()) return
        val editor = sp.edit()
        for (key in corruptKeys) {
            if (key in MIGRATION_FLAG_KEYS) {
                editor.putBoolean(key, true)
            } else {
                editor.remove(key)
            }
        }
        editor.apply()
    }

    /** v0.5.3：光标默认改成暖黑实心箭头 + 白色描边。还在用旧默认（象牙白）的用户一起换掉，只执行一次。 */
    private fun migrateDarkCursor() {
        if (sp.safeGetBoolean("darkCursorV053", false)) return
        val e = sp.edit().putBoolean("darkCursorV053", true)
        val c = sp.safeGetInt("cursorColor", 0xFFFAF9F5.toInt())
        if (c == 0xFFFAF9F5.toInt() || c == 0xFFFFFFFF.toInt()) e.putInt("cursorColor", 0xFF141413.toInt())
        e.apply()
    }

    /** v0.5.1：光标颜色换成暖色系，旧的高饱和色映射到最接近的新颜色。只执行一次。 */
    private fun migrateWarmColors() {
        if (sp.safeGetBoolean("warmColorsV051", false)) return
        val map = mapOf(
            0xFFFFFFFF.toInt() to 0xFFFAF9F5.toInt(),
            0xFF000000.toInt() to 0xFF141413.toInt(),
            0xFFFFEB3B.toInt() to 0xFFD4A27F.toInt(),
            0xFF00E5FF.toInt() to 0xFF6A9BCC.toInt(),
            0xFFFF4081.toInt() to 0xFFD97757.toInt(),
            0xFF76FF03.toInt() to 0xFF7A9A5B.toInt(),
        )
        val e = sp.edit().putBoolean("warmColorsV051", true)
        if (sp.contains("cursorColor")) map[sp.safeGetInt("cursorColor", 0)]?.let { e.putInt("cursorColor", it) }
        e.apply()
    }

    /**
     * v0.4.4：改成等间距网格。高度改为「网格最小高度 + 额外高度」，额外高度归零；
     * 宽度再缩到 85%，按钮间距最多 3dp。只执行一次。
     */
    private fun migrateUniformGrid() {
        if (sp.safeGetBoolean("uniformGridV044", false)) return
        val e = sp.edit().putBoolean("uniformGridV044", true).putInt("extraHeightDp", 0)
        sp.safeGetInt("panelWidthDp", 0).takeIf { it > 0 }?.let {
            e.putInt("panelWidthDp", (it * 0.85f).toInt().coerceIn(PANEL_MIN_WIDTH_DP, DEFAULT_PANEL_WIDTH_DP))
        }
        if (sp.safeGetInt("buttonSpacing", DEFAULT_BUTTON_SPACING_DP) > DEFAULT_BUTTON_SPACING_DP) {
            e.putInt("buttonSpacing", DEFAULT_BUTTON_SPACING_DP)
        }
        e.apply()
    }

    /**
     * v0.4.3：整体缩小。已经手动调过尺寸的用户，宽高各缩到 80%，只执行一次。
     * 之后用户再调的尺寸原样保留。
     */
    private fun migrateCompactLayout() {
        if (sp.safeGetBoolean("compactLayoutV043", false)) return
        val e = sp.edit().putBoolean("compactLayoutV043", true)
        sp.safeGetInt("panelWidthDp", 0).takeIf { it > 0 }?.let {
            e.putInt("panelWidthDp", (it * 0.8f).toInt().coerceAtLeast(PANEL_MIN_WIDTH_DP))
        }
        sp.safeGetInt("controlHeightDp", 0).takeIf { it > 0 }?.let {
            e.putInt("controlHeightDp", (it * 0.8f).toInt().coerceAtLeast(CONTROL_MIN_SIZE_DP))
        }
        e.apply()
    }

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

    private fun getLiveInt(key: String, defaultValue: Int): Int {
        if (hasLiveIntOverrides) {
            liveIntOverrides[key]?.let { return it }
        }
        return sp.safeGetInt(key, defaultValue)
    }

    private fun putLiveInt(key: String, value: Int) {
        clearLivePreviewInt(key)
        sp.edit().putInt(key, value).apply()
    }

    /** 触控板自定义背景横向焦点位置 (0% ~ 100%)，默认 50% (居中) */
    var touchpadBgFocusXPercent: Int
        get() = getLiveInt("touchpadBgFocusXPercent", 50).coerceIn(0, 100)
        set(v) = putLiveInt("touchpadBgFocusXPercent", v.coerceIn(0, 100))

    /** 触控板自定义背景纵向焦点位置 (0% ~ 100%)，0% 为顶部(脸部)，50% 为居中，100% 为底部，默认 50% */
    var touchpadBgFocusYPercent: Int
        get() = getLiveInt("touchpadBgFocusYPercent", 50).coerceIn(0, 100)
        set(v) = putLiveInt("touchpadBgFocusYPercent", v.coerceIn(0, 100))

    fun previewPanelWidthDp(v: Int) = setLivePreviewInt("panelWidthDp", v)
    fun previewExtraHeightDp(v: Int) = setLivePreviewInt("extraHeightDp", v)
    fun previewTouchpadBgFocusXPercent(v: Int) = setLivePreviewInt("touchpadBgFocusXPercent", v.coerceIn(0, 100))
    fun previewTouchpadBgFocusYPercent(v: Int) = setLivePreviewInt("touchpadBgFocusYPercent", v.coerceIn(0, 100))
    fun previewOpacityPercent(v: Int) =
        setLivePreviewInt("opacity", v.coerceIn(BUTTON_OPACITY_MIN_PERCENT, BUTTON_OPACITY_MAX_PERCENT))
    fun previewTouchpadOpacityPercent(v: Int) =
        setLivePreviewInt("touchpadOpacity", v.coerceIn(TOUCHPAD_OPACITY_MIN_PERCENT, TOUCHPAD_OPACITY_MAX_PERCENT))
    fun previewButtonSpacingDp(v: Int) = setLivePreviewInt("buttonSpacing", v)
    fun previewFloatingBallSizeDp(v: Int) = setLivePreviewInt("floatingBallSize", v)
    fun previewFloatingBallOpacityPercent(v: Int) = setLivePreviewInt("floatingBallOpacity", v)
    fun previewBallRadialOpacityPercent(v: Int) =
        setLivePreviewInt("ballRadialOpacity", v.coerceIn(BALL_RADIAL_OPACITY_MIN_PERCENT, BALL_RADIAL_OPACITY_MAX_PERCENT))
    fun previewCursorSizeDp(v: Int) = setLivePreviewInt("cursorSize", v)
    fun previewCursorOpacityPercent(v: Int) = setLivePreviewInt("cursorOpacity", v)
    fun previewDragHandSizeDp(v: Int) =
        setLivePreviewInt("dragHandSize", v.coerceIn(DRAG_HAND_MIN_DP, DRAG_HAND_MAX_DP))
    fun previewDragHandOpacityPercent(v: Int) =
        setLivePreviewInt("dragHandOpacity", v.coerceIn(DRAG_HAND_OPACITY_MIN_PERCENT, DRAG_HAND_OPACITY_MAX_PERCENT))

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
            clearLivePreviewInt("cursorSize")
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
            clearLivePreviewInt("cursorOpacity")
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

    // ── 触控板 ──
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
            clearLivePreviewInt("opacity")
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

    /** 面板左上角坐标；-1 表示"自动贴在底部居中"。 */
    var padX: Int
        get() = sp.safeGetInt("padX", -1)
        set(v) = sp.edit().putInt("padX", v).apply()

    var padY: Int
        get() = sp.safeGetInt("padY", -1)
        set(v) = sp.edit().putInt("padY", v).apply()

    fun setPadPosition(
        landscape: Boolean,
        x: Int,
        y: Int,
        screenW: Int = 0,
        screenH: Int = 0,
        panelW: Int = 0,
        panelH: Int = 0,
    ) {
        val keyX = panelPrefKey(landscape, isY = false)
        val keyY = panelPrefKey(landscape, isY = true)
        val editor = sp.edit()
            .putInt(keyX, x).putInt("padX", x)
            .putInt(keyY, y).putInt("padY", y)
        if (screenW > 0 && panelW > 0) {
            editor.putFloat(
                panelFracPrefKey(landscape, isY = false),
                encodeNormalizedPosition(x, screenW - panelW),
            )
        }
        if (screenH > 0 && panelH > 0) {
            editor.putFloat(
                panelFracPrefKey(landscape, isY = true),
                encodeNormalizedPosition(y, screenH - panelH),
            )
        }
        editor.apply()
    }

    private fun getPadFrac(landscape: Boolean, isY: Boolean): Float {
        val key = panelFracPrefKey(landscape, isY = isY)
        val v = sp.safeGetFloat(key, -1f)
        if (v.isFinite() && v >= 0f) return v
        val hasLandscapeSpecificPixel = landscape && sp.safeGetInt(panelPrefKey(true, isY = isY), -1) >= 0
        if (landscape && !hasLandscapeSpecificPixel) {
            val portraitFrac = sp.safeGetFloat(panelFracPrefKey(false, isY = isY), -1f)
            if (portraitFrac.isFinite() && portraitFrac >= 0f) return portraitFrac
        }
        return -1f
    }

    internal fun resolvePadPosition(landscape: Boolean, panelW: Int, panelH: Int, screenW: Int, screenH: Int): PanelPosition? {
        val fracX = getPadFrac(landscape, isY = false)
        val fracY = getPadFrac(landscape, isY = true)
        val maxX = (screenW - panelW.coerceAtLeast(0)).coerceAtLeast(0)
        val maxY = (screenH - panelH.coerceAtLeast(0)).coerceAtLeast(0)
        val x = if (fracX >= 0f) decodeNormalizedPosition(fracX, maxX) else getPadX(landscape)
        val y = if (fracY >= 0f) decodeNormalizedPosition(fracY, maxY) else getPadY(landscape)
        if (x < 0 || y < 0) return null
        return clampPanelPosition(x, y, panelW, panelH, screenW, screenH)
    }

    fun getPadX(landscape: Boolean): Int {
        val key = panelPrefKey(landscape, isY = false)
        val v = sp.safeGetInt(key, -1)
        if (v >= 0) return v
        return if (landscape) sp.safeGetInt("padX_portrait", sp.safeGetInt("padX", -1)) else sp.safeGetInt("padX", -1)
    }

    fun setPadX(landscape: Boolean, v: Int) {
        val key = panelPrefKey(landscape, isY = false)
        sp.edit().putInt(key, v).putInt("padX", v).apply()
    }

    fun getPadY(landscape: Boolean): Int {
        val key = panelPrefKey(landscape, isY = true)
        val v = sp.safeGetInt(key, -1)
        if (v >= 0) return v
        return if (landscape) sp.safeGetInt("padY_portrait", sp.safeGetInt("padY", -1)) else sp.safeGetInt("padY", -1)
    }

    fun setPadY(landscape: Boolean, v: Int) {
        val key = panelPrefKey(landscape, isY = true)
        sp.edit().putInt(key, v).putInt("padY", v).apply()
    }

    fun setPanelSize(widthDp: Int, widthPercent: Int, extraHeightDp: Int) {
        clearLivePreviewInt("panelWidthDp")
        clearLivePreviewInt("extraHeightDp")
        sp.edit()
            .putInt("panelWidthDp", widthDp)
            .putInt("padWidthPercent", widthPercent)
            .putInt("extraHeightDp", extraHeightDp)
            .apply()
    }

    /** Floating ball top-left coordinates; -1 means the default right-center position. */
    var ballX: Int
        get() = sp.safeGetInt("ballX", -1)
        set(v) = sp.edit().putInt("ballX", v).apply()

    var ballY: Int
        get() = sp.safeGetInt("ballY", -1)
        set(v) = sp.edit().putInt("ballY", v).apply()

    fun setBallPosition(
        landscape: Boolean,
        x: Int,
        y: Int,
        screenW: Int = 0,
        screenH: Int = 0,
        ballSize: Int = 0,
    ) {
        val keyX = floatingBallPrefKey(landscape, isY = false)
        val keyY = floatingBallPrefKey(landscape, isY = true)
        val editor = sp.edit()
            .putInt(keyX, x).putInt("ballX", x)
            .putInt(keyY, y).putInt("ballY", y)
        if (screenW > 0 && ballSize > 0) {
            editor.putFloat(
                floatingBallFracPrefKey(landscape, isY = false),
                encodeNormalizedPosition(x, screenW - ballSize),
            )
        }
        if (screenH > 0 && ballSize > 0) {
            editor.putFloat(
                floatingBallFracPrefKey(landscape, isY = true),
                encodeNormalizedPosition(y, screenH - ballSize),
            )
        }
        editor.apply()
    }

    private fun getBallFrac(landscape: Boolean, isY: Boolean): Float {
        val key = floatingBallFracPrefKey(landscape, isY = isY)
        val v = sp.safeGetFloat(key, -1f)
        if (v.isFinite() && v >= 0f) return v
        val hasLandscapeSpecificPixel = landscape && sp.safeGetInt(floatingBallPrefKey(true, isY = isY), -1) >= 0
        if (landscape && !hasLandscapeSpecificPixel) {
            val portraitFrac = sp.safeGetFloat(floatingBallFracPrefKey(false, isY = isY), -1f)
            if (portraitFrac.isFinite() && portraitFrac >= 0f) return portraitFrac
        }
        return -1f
    }

    internal fun resolveBallPosition(landscape: Boolean, ballSize: Int, screenW: Int, screenH: Int): PanelPosition? {
        val fracX = getBallFrac(landscape, isY = false)
        val fracY = getBallFrac(landscape, isY = true)
        val maxX = (screenW - ballSize.coerceAtLeast(0)).coerceAtLeast(0)
        val maxY = (screenH - ballSize.coerceAtLeast(0)).coerceAtLeast(0)
        val x = if (fracX >= 0f) decodeNormalizedPosition(fracX, maxX) else getBallX(landscape)
        val y = if (fracY >= 0f) decodeNormalizedPosition(fracY, maxY) else getBallY(landscape)
        if (x < 0 || y < 0) return null
        return clampFloatingBallPosition(x, y, ballSize, screenW, screenH)
    }

    fun getBallX(landscape: Boolean): Int {
        val key = floatingBallPrefKey(landscape, isY = false)
        val v = sp.safeGetInt(key, -1)
        if (v >= 0) return v
        return if (landscape) sp.safeGetInt("ballX_portrait", sp.safeGetInt("ballX", -1)) else sp.safeGetInt("ballX", -1)
    }

    fun setBallX(landscape: Boolean, v: Int) {
        val key = floatingBallPrefKey(landscape, isY = false)
        sp.edit().putInt(key, v).putInt("ballX", v).apply()
    }

    fun getBallY(landscape: Boolean): Int {
        val key = floatingBallPrefKey(landscape, isY = true)
        val v = sp.safeGetInt(key, -1)
        if (v >= 0) return v
        return if (landscape) sp.safeGetInt("ballY_portrait", sp.safeGetInt("ballY", -1)) else sp.safeGetInt("ballY", -1)
    }

    fun setBallY(landscape: Boolean, v: Int) {
        val key = floatingBallPrefKey(landscape, isY = true)
        sp.edit().putInt(key, v).putInt("ballY", v).apply()
    }

    fun resetPositions() {
        sp.edit()
            .putInt("padX", -1)
            .putInt("padY", -1)
            .putInt("ballX", -1)
            .putInt("ballY", -1)
            .remove("ballX_portrait")
            .remove("ballX_landscape")
            .remove("ballY_portrait")
            .remove("ballY_landscape")
            .remove("ballXFrac_portrait")
            .remove("ballXFrac_landscape")
            .remove("ballYFrac_portrait")
            .remove("ballYFrac_landscape")
            .remove("padX_portrait")
            .remove("padX_landscape")
            .remove("padY_portrait")
            .remove("padY_landscape")
            .remove("padXFrac_portrait")
            .remove("padXFrac_landscape")
            .remove("padYFrac_portrait")
            .remove("padYFrac_landscape")
            .apply()
    }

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

    // ── 悬浮球手势动作 ──
    /** 是否开启悬浮球手势动作。默认开启。关闭后点击直接展开触控板，拖动直接移动悬浮球。 */
    var ballGesturesEnabled: Boolean
        get() = sp.safeGetBoolean("ballGesturesEnabled", true)
        set(v) = sp.edit().putBoolean("ballGesturesEnabled", v).apply()

    /** 是否开启悬浮球 8 方向斜向滑动（左上 / 右上 / 左下 / 右下）。默认关闭，仅保留四向以提高防误触容差。 */
    var ballDiagonalSwipesEnabled: Boolean
        get() = sp.safeGetBoolean("ballDiagonalSwipesEnabled", false)
        set(v) = sp.edit().putBoolean("ballDiagonalSwipesEnabled", v).apply()

    /** 悬浮球滑动轨道吸附模式（磁吸轨道 / 严格锁轨 / 自由跟随）。默认磁吸轨道。 */
    var ballSwipeTrackMode: BallSwipeTrackMode
        get() = BallSwipeTrackMode.fromId(sp.safeGetString("ballSwipeTrackMode", null))
        set(v) = sp.edit().putString("ballSwipeTrackMode", v.id).apply()

    /** 悬浮球滑出触发方向后，拉回中心区域是否打断取消。默认开启。 */
    var ballSwipeCancelOnReturn: Boolean
        get() = sp.safeGetBoolean("ballSwipeCancelOnReturn", true)
        set(v) = sp.edit().putBoolean("ballSwipeCancelOnReturn", v).apply()

    /** 悬浮球滑出触发方向后，滑向其他方向（跨扇区或侧向折转）是否立即打断取消。默认开启。 */
    var ballSwipeCancelOnOtherDirection: Boolean
        get() = sp.safeGetBoolean("ballSwipeCancelOnOtherDirection", true)
        set(v) = sp.edit().putBoolean("ballSwipeCancelOnOtherDirection", v).apply()

    /** 是否开启智能扇区分配（仅已绑定动作的方向参与扇区划分）。默认开启。 */
    var ballSwipeSmartSectors: Boolean
        get() = sp.safeGetBoolean("ballSwipeSmartSectors", true)
        set(v) = sp.edit().putBoolean("ballSwipeSmartSectors", v).apply()

    /** 8 方向模式下正方向（上/下/左/右）扇区角度宽度（45..70°），默认 56°。 */
    var ballSwipeCardinalSectorDeg: Int
        get() = sp.safeGetInt("ballSwipeCardinalSectorDeg", BALL_CARDINAL_SECTOR_DEFAULT_DEG)
            .coerceIn(BALL_CARDINAL_SECTOR_MIN_DEG, BALL_CARDINAL_SECTOR_MAX_DEG)
        set(v) = sp.edit()
            .putInt(
                "ballSwipeCardinalSectorDeg",
                v.coerceIn(BALL_CARDINAL_SECTOR_MIN_DEG, BALL_CARDINAL_SECTOR_MAX_DEG),
            )
            .apply()

    /** 是否开启悬浮球防遮挡动作提示胶囊。默认开启。 */
    var ballGestureHintEnabled: Boolean
        get() = sp.safeGetBoolean("ballGestureHintEnabled", true)
        set(v) = sp.edit().putBoolean("ballGestureHintEnabled", v).apply()

    var ballActionSingleTap: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionSingleTap", null)) ?: PadAction.BACK
        set(v) = sp.edit().putString("ballActionSingleTap", v.id).apply()

    var ballActionDoubleTap: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionDoubleTap", null)) ?: PadAction.MINIMIZE
        set(v) = sp.edit().putString("ballActionDoubleTap", v.id).apply()

    var ballActionHeavyPress: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionHeavyPress", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionHeavyPress", v.id).apply()

    /** 悬浮球重按（一阶按压）识别时长，单位 ms。默认 260ms（150..700ms）。 */
    var ballHeavyPressMs: Int
        get() = sp.safeGetInt("ballHeavyPressMs", BALL_HEAVY_PRESS_DEFAULT_MS)
            .coerceIn(BALL_HEAVY_PRESS_MIN_MS.toInt(), BALL_HEAVY_PRESS_MAX_MS.toInt())
        set(v) = sp.edit()
            .putInt("ballHeavyPressMs", v.coerceIn(BALL_HEAVY_PRESS_MIN_MS.toInt(), BALL_HEAVY_PRESS_MAX_MS.toInt()))
            .apply()

    var ballActionLongPress: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionLongPress", null)) ?: PadAction.MOVE_BALL
        set(v) = sp.edit().putString("ballActionLongPress", v.id).apply()

    var ballActionSwipeUp: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionSwipeUp", null)) ?: PadAction.HOME
        set(v) = sp.edit().putString("ballActionSwipeUp", v.id).apply()

    var ballActionSwipeDown: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionSwipeDown", null)) ?: PadAction.NOTIFICATIONS
        set(v) = sp.edit().putString("ballActionSwipeDown", v.id).apply()

    var ballActionSwipeLeft: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionSwipeLeft", null)) ?: PadAction.RECENTS
        set(v) = sp.edit().putString("ballActionSwipeLeft", v.id).apply()

    var ballActionSwipeRight: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionSwipeRight", null)) ?: PadAction.RECENTS
        set(v) = sp.edit().putString("ballActionSwipeRight", v.id).apply()

    var ballActionSwipeUpLeft: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionSwipeUpLeft", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionSwipeUpLeft", v.id).apply()

    var ballActionSwipeUpRight: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionSwipeUpRight", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionSwipeUpRight", v.id).apply()

    var ballActionSwipeDownLeft: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionSwipeDownLeft", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionSwipeDownLeft", v.id).apply()

    var ballActionSwipeDownRight: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionSwipeDownRight", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionSwipeDownRight", v.id).apply()

    var ballActionLongSwipeUp: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionLongSwipeUp", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionLongSwipeUp", v.id).apply()

    var ballActionLongSwipeDown: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionLongSwipeDown", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionLongSwipeDown", v.id).apply()

    var ballActionLongSwipeLeft: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionLongSwipeLeft", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionLongSwipeLeft", v.id).apply()

    var ballActionLongSwipeRight: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionLongSwipeRight", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionLongSwipeRight", v.id).apply()

    var ballActionLongSwipeUpLeft: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionLongSwipeUpLeft", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionLongSwipeUpLeft", v.id).apply()

    var ballActionLongSwipeUpRight: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionLongSwipeUpRight", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionLongSwipeUpRight", v.id).apply()

    var ballActionLongSwipeDownLeft: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionLongSwipeDownLeft", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionLongSwipeDownLeft", v.id).apply()

    var ballActionLongSwipeDownRight: PadAction
        get() = PadAction.fromId(sp.safeGetString("ballActionLongSwipeDownRight", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionLongSwipeDownRight", v.id).apply()

    var ballLongSwipeMode: BallLongSwipeMode
        get() = BallLongSwipeMode.fromId(sp.safeGetString("ballLongSwipeMode", null))
        set(v) = sp.edit().putString("ballLongSwipeMode", v.id).apply()

    /** 悬浮球长滑悬停升级时长，单位 ms。默认 340ms（200..2000ms）。 */
    var ballLongSwipeHoldMs: Int
        get() = sp.safeGetInt("ballLongSwipeHoldMs", BALL_LONG_SWIPE_HOLD_DEFAULT_MS)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMs", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** 悬浮球长滑距离阈值，单位 dp。默认 92dp（56..160dp）。 */
    var ballLongSwipeDistanceDp: Int
        get() = sp.safeGetInt("ballLongSwipeDistanceDp", BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDp", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Up 方向长滑悬停升级时长（200..2000ms），未单独设置时回落到全局值。 */
    var ballLongSwipeHoldMsUp: Int
        get() = sp.safeGetInt("ballLongSwipeHoldMsUp", ballLongSwipeHoldMs)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMsUp", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** Down 方向长滑悬停升级时长（200..2000ms），未单独设置时回落到全局值。 */
    var ballLongSwipeHoldMsDown: Int
        get() = sp.safeGetInt("ballLongSwipeHoldMsDown", ballLongSwipeHoldMs)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMsDown", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** Left 方向长滑悬停升级时长（200..2000ms），未单独设置时回落到全局值。 */
    var ballLongSwipeHoldMsLeft: Int
        get() = sp.safeGetInt("ballLongSwipeHoldMsLeft", ballLongSwipeHoldMs)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMsLeft", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** Right 方向长滑悬停升级时长（200..2000ms），未单独设置时回落到全局值。 */
    var ballLongSwipeHoldMsRight: Int
        get() = sp.safeGetInt("ballLongSwipeHoldMsRight", ballLongSwipeHoldMs)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMsRight", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** Up-Left 方向长滑悬停升级时长（200..2000ms），未单独设置时回落到全局值。 */
    var ballLongSwipeHoldMsUpLeft: Int
        get() = sp.safeGetInt("ballLongSwipeHoldMsUpLeft", ballLongSwipeHoldMs)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMsUpLeft", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** Up-Right 方向长滑悬停升级时长（200..2000ms），未单独设置时回落到全局值。 */
    var ballLongSwipeHoldMsUpRight: Int
        get() = sp.safeGetInt("ballLongSwipeHoldMsUpRight", ballLongSwipeHoldMs)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMsUpRight", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** Down-Left 方向长滑悬停升级时长（200..2000ms），未单独设置时回落到全局值。 */
    var ballLongSwipeHoldMsDownLeft: Int
        get() = sp.safeGetInt("ballLongSwipeHoldMsDownLeft", ballLongSwipeHoldMs)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMsDownLeft", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** Down-Right 方向长滑悬停升级时长（200..2000ms），未单独设置时回落到全局值。 */
    var ballLongSwipeHoldMsDownRight: Int
        get() = sp.safeGetInt("ballLongSwipeHoldMsDownRight", ballLongSwipeHoldMs)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMsDownRight", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** Up 方向长滑触发距离（56..160dp），未单独设置时回落到全局值。 */
    var ballLongSwipeDistanceDpUp: Int
        get() = sp.safeGetInt("ballLongSwipeDistanceDpUp", ballLongSwipeDistanceDp)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDpUp", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Down 方向长滑触发距离（56..160dp），未单独设置时回落到全局值。 */
    var ballLongSwipeDistanceDpDown: Int
        get() = sp.safeGetInt("ballLongSwipeDistanceDpDown", ballLongSwipeDistanceDp)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDpDown", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Left 方向长滑触发距离（56..160dp），未单独设置时回落到全局值。 */
    var ballLongSwipeDistanceDpLeft: Int
        get() = sp.safeGetInt("ballLongSwipeDistanceDpLeft", ballLongSwipeDistanceDp)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDpLeft", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Right 方向长滑触发距离（56..160dp），未单独设置时回落到全局值。 */
    var ballLongSwipeDistanceDpRight: Int
        get() = sp.safeGetInt("ballLongSwipeDistanceDpRight", ballLongSwipeDistanceDp)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDpRight", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Up-Left 方向长滑触发距离（56..160dp），未单独设置时回落到全局值。 */
    var ballLongSwipeDistanceDpUpLeft: Int
        get() = sp.safeGetInt("ballLongSwipeDistanceDpUpLeft", ballLongSwipeDistanceDp)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDpUpLeft", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Up-Right 方向长滑触发距离（56..160dp），未单独设置时回落到全局值。 */
    var ballLongSwipeDistanceDpUpRight: Int
        get() = sp.safeGetInt("ballLongSwipeDistanceDpUpRight", ballLongSwipeDistanceDp)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDpUpRight", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Down-Left 方向长滑触发距离（56..160dp），未单独设置时回落到全局值。 */
    var ballLongSwipeDistanceDpDownLeft: Int
        get() = sp.safeGetInt("ballLongSwipeDistanceDpDownLeft", ballLongSwipeDistanceDp)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDpDownLeft", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Down-Right 方向长滑触发距离（56..160dp），未单独设置时回落到全局值。 */
    var ballLongSwipeDistanceDpDownRight: Int
        get() = sp.safeGetInt("ballLongSwipeDistanceDpDownRight", ballLongSwipeDistanceDp)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDpDownRight", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Up 方向长滑不松手持续触发开关；未设置时按动作默认（音量加减开启）。 */
    var ballLongSwipeRepeatUp: Boolean
        get() = if (sp.contains("ballLongSwipeRepeatUp")) {
            sp.safeGetBoolean("ballLongSwipeRepeatUp", false)
        } else {
            defaultBallLongSwipeRepeatEnabled(ballActionLongSwipeUp)
        }
        set(v) = sp.edit().putBoolean("ballLongSwipeRepeatUp", v).apply()

    /** Down 方向长滑不松手持续触发开关；未设置时按动作默认（音量加减开启）。 */
    var ballLongSwipeRepeatDown: Boolean
        get() = if (sp.contains("ballLongSwipeRepeatDown")) {
            sp.safeGetBoolean("ballLongSwipeRepeatDown", false)
        } else {
            defaultBallLongSwipeRepeatEnabled(ballActionLongSwipeDown)
        }
        set(v) = sp.edit().putBoolean("ballLongSwipeRepeatDown", v).apply()

    /** Left 方向长滑不松手持续触发开关；未设置时按动作默认（音量加减开启）。 */
    var ballLongSwipeRepeatLeft: Boolean
        get() = if (sp.contains("ballLongSwipeRepeatLeft")) {
            sp.safeGetBoolean("ballLongSwipeRepeatLeft", false)
        } else {
            defaultBallLongSwipeRepeatEnabled(ballActionLongSwipeLeft)
        }
        set(v) = sp.edit().putBoolean("ballLongSwipeRepeatLeft", v).apply()

    /** Right 方向长滑不松手持续触发开关；未设置时按动作默认（音量加减开启）。 */
    var ballLongSwipeRepeatRight: Boolean
        get() = if (sp.contains("ballLongSwipeRepeatRight")) {
            sp.safeGetBoolean("ballLongSwipeRepeatRight", false)
        } else {
            defaultBallLongSwipeRepeatEnabled(ballActionLongSwipeRight)
        }
        set(v) = sp.edit().putBoolean("ballLongSwipeRepeatRight", v).apply()

    /** Up-Left 方向长滑不松手持续触发开关；未设置时按动作默认（音量加减开启）。 */
    var ballLongSwipeRepeatUpLeft: Boolean
        get() = if (sp.contains("ballLongSwipeRepeatUpLeft")) {
            sp.safeGetBoolean("ballLongSwipeRepeatUpLeft", false)
        } else {
            defaultBallLongSwipeRepeatEnabled(ballActionLongSwipeUpLeft)
        }
        set(v) = sp.edit().putBoolean("ballLongSwipeRepeatUpLeft", v).apply()

    /** Up-Right 方向长滑不松手持续触发开关；未设置时按动作默认（音量加减开启）。 */
    var ballLongSwipeRepeatUpRight: Boolean
        get() = if (sp.contains("ballLongSwipeRepeatUpRight")) {
            sp.safeGetBoolean("ballLongSwipeRepeatUpRight", false)
        } else {
            defaultBallLongSwipeRepeatEnabled(ballActionLongSwipeUpRight)
        }
        set(v) = sp.edit().putBoolean("ballLongSwipeRepeatUpRight", v).apply()

    /** Down-Left 方向长滑不松手持续触发开关；未设置时按动作默认（音量加减开启）。 */
    var ballLongSwipeRepeatDownLeft: Boolean
        get() = if (sp.contains("ballLongSwipeRepeatDownLeft")) {
            sp.safeGetBoolean("ballLongSwipeRepeatDownLeft", false)
        } else {
            defaultBallLongSwipeRepeatEnabled(ballActionLongSwipeDownLeft)
        }
        set(v) = sp.edit().putBoolean("ballLongSwipeRepeatDownLeft", v).apply()

    /** Down-Right 方向长滑不松手持续触发开关；未设置时按动作默认（音量加减开启）。 */
    var ballLongSwipeRepeatDownRight: Boolean
        get() = if (sp.contains("ballLongSwipeRepeatDownRight")) {
            sp.safeGetBoolean("ballLongSwipeRepeatDownRight", false)
        } else {
            defaultBallLongSwipeRepeatEnabled(ballActionLongSwipeDownRight)
        }
        set(v) = sp.edit().putBoolean("ballLongSwipeRepeatDownRight", v).apply()

    /** 长滑持续触发间隔，单位 ms。默认 180ms（80..500ms）。 */
    var ballLongSwipeRepeatIntervalMs: Int
        get() = sp.safeGetInt("ballLongSwipeRepeatIntervalMs", BALL_LONG_SWIPE_REPEAT_INTERVAL_DEFAULT_MS)
            .coerceIn(BALL_LONG_SWIPE_REPEAT_INTERVAL_MIN_MS, BALL_LONG_SWIPE_REPEAT_INTERVAL_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeRepeatIntervalMs", v.coerceIn(BALL_LONG_SWIPE_REPEAT_INTERVAL_MIN_MS, BALL_LONG_SWIPE_REPEAT_INTERVAL_MAX_MS))
            .apply()

    /** 悬浮球长重按（二阶长按 / 移动悬浮球）识别时长，单位 ms。默认 450ms（200..1500ms）。 */
    var ballLongPressMs: Int
        get() = sp.safeGetInt("ballLongPressMs", BALL_LONG_PRESS_DEFAULT_MS)
            .coerceIn(BALL_LONG_PRESS_MIN_MS, BALL_LONG_PRESS_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongPressMs", v.coerceIn(BALL_LONG_PRESS_MIN_MS, BALL_LONG_PRESS_MAX_MS))
            .apply()

    // ── 悬浮球环形快捷工具栏 ──
    /** 环形快捷工具栏交互模式（混合 / 弹出点按 / 按住划选）。默认混合。 */
    var ballRadialInteractionMode: BallRadialInteractionMode
        get() = BallRadialInteractionMode.fromId(sp.safeGetString("ballRadialInteractionMode", null))
        set(v) = sp.edit().putString("ballRadialInteractionMode", v.id).apply()

    /** 环形快捷工具栏展开半径（52..140dp），默认 96dp。 */
    var ballRadialRadiusDp: Int
        get() = sp.safeGetInt("ballRadialRadiusDp", BALL_RADIAL_RADIUS_DEFAULT_DP)
            .coerceIn(BALL_RADIAL_RADIUS_MIN_DP, BALL_RADIAL_RADIUS_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballRadialRadiusDp", v.coerceIn(BALL_RADIAL_RADIUS_MIN_DP, BALL_RADIAL_RADIUS_MAX_DP))
            .apply()

    /** 环形快捷工具栏按钮颜色；0 表示跟随主题默认色，COLOR_DYNAMIC 表示跟随壁纸动态取色。 */
    var ballRadialColor: Int
        get() = sp.safeGetInt("ballRadialColor", 0)
        set(v) = sp.edit().putInt("ballRadialColor", v).apply()

    /** 环形快捷工具栏不透明度（20..100%），默认 95%。 */
    var ballRadialOpacityPercent: Int
        get() = getLiveInt("ballRadialOpacity", BALL_RADIAL_OPACITY_DEFAULT_PERCENT)
            .coerceIn(BALL_RADIAL_OPACITY_MIN_PERCENT, BALL_RADIAL_OPACITY_MAX_PERCENT)
        set(v) = putLiveInt(
            "ballRadialOpacity",
            v.coerceIn(BALL_RADIAL_OPACITY_MIN_PERCENT, BALL_RADIAL_OPACITY_MAX_PERCENT),
        )

    /** 是否在环形图标下方显示文字标签。默认开启。 */
    var ballRadialShowLabels: Boolean
        get() = sp.safeGetBoolean("ballRadialShowLabels", true)
        set(v) = sp.edit().putBoolean("ballRadialShowLabels", v).apply()

    /** 点按连点类动作（音量/媒体/翻页/顺时针旋转）后是否保持环形工具栏展开。默认开启。 */
    var ballRadialKeepOpenRepeatable: Boolean
        get() = sp.safeGetBoolean("ballRadialKeepOpenRepeatable", true)
        set(v) = sp.edit().putBoolean("ballRadialKeepOpenRepeatable", v).apply()

    /** 环形快捷工具栏槽位数量（3..8），默认 6。 */
    var ballRadialSlotCount: Int
        get() = sp.safeGetInt("ballRadialSlotCount", BALL_RADIAL_SLOT_DEFAULT_COUNT)
            .coerceIn(BALL_RADIAL_SLOT_MIN, BALL_RADIAL_SLOT_MAX)
        set(v) = sp.edit()
            .putInt("ballRadialSlotCount", v.coerceIn(BALL_RADIAL_SLOT_MIN, BALL_RADIAL_SLOT_MAX))
            .apply()

    fun getBallRadialSlotAction(index: Int): PadAction {
        val idx = index.coerceIn(0, BALL_RADIAL_SLOT_MAX - 1)
        val fallback = BALL_RADIAL_DEFAULT_SLOTS[idx]
        val saved = PadAction.fromId(sp.safeGetString("ballRadialSlot$idx", null)) ?: return fallback
        return if (saved == PadAction.QUICK_TOOLS) fallback else saved
    }

    fun setBallRadialSlotAction(index: Int, action: PadAction) {
        val idx = index.coerceIn(0, BALL_RADIAL_SLOT_MAX - 1)
        val safe = if (action == PadAction.QUICK_TOOLS) BALL_RADIAL_DEFAULT_SLOTS[idx] else action
        sp.edit().putString("ballRadialSlot$idx", safe.id).apply()
    }

    /** 运行时生效的环形快捷工具栏动作列表（过滤 NONE 与 QUICK_TOOLS；全为空时兜底默认配置）。 */
    val ballRadialSlotActions: List<PadAction>
        get() {
            val count = ballRadialSlotCount
            val configured = (0 until count)
                .map { getBallRadialSlotAction(it) }
                .filter { it != PadAction.NONE && it != PadAction.QUICK_TOOLS }
            return configured.ifEmpty { BALL_RADIAL_DEFAULT_SLOTS.take(count) }
        }

    fun resetBallRadialMenu() {
        clearLivePreviewInt("ballRadialOpacity")
        val editor = sp.edit()
            .remove("ballRadialInteractionMode")
            .remove("ballRadialRadiusDp")
            .remove("ballRadialColor")
            .remove("ballRadialOpacity")
            .remove("ballRadialShowLabels")
            .remove("ballRadialKeepOpenRepeatable")
            .remove("ballRadialSlotCount")
        for (i in 0 until BALL_RADIAL_SLOT_MAX) {
            editor.remove("ballRadialSlot$i")
        }
        editor.apply()
    }

    fun resetBallActions() {
        sp.edit()
            .remove("ballDiagonalSwipesEnabled")
            .remove("ballSwipeTrackMode")
            .remove("ballSwipeCancelOnReturn")
            .remove("ballSwipeCancelOnOtherDirection")
            .remove("ballSwipeSmartSectors")
            .remove("ballSwipeCardinalSectorDeg")
            .remove("ballGestureHintEnabled")
            .remove("ballActionSingleTap")
            .remove("ballActionDoubleTap")
            .remove("ballActionHeavyPress")
            .remove("ballHeavyPressMs")
            .remove("ballActionLongPress")
            .remove("ballActionSwipeUp")
            .remove("ballActionSwipeDown")
            .remove("ballActionSwipeLeft")
            .remove("ballActionSwipeRight")
            .remove("ballActionSwipeUpLeft")
            .remove("ballActionSwipeUpRight")
            .remove("ballActionSwipeDownLeft")
            .remove("ballActionSwipeDownRight")
            .remove("ballActionLongSwipeUp")
            .remove("ballActionLongSwipeDown")
            .remove("ballActionLongSwipeLeft")
            .remove("ballActionLongSwipeRight")
            .remove("ballActionLongSwipeUpLeft")
            .remove("ballActionLongSwipeUpRight")
            .remove("ballActionLongSwipeDownLeft")
            .remove("ballActionLongSwipeDownRight")
            .remove("ballLongSwipeMode")
            .remove("ballLongSwipeHoldMs")
            .remove("ballLongSwipeDistanceDp")
            .remove("ballLongSwipeHoldMsUp")
            .remove("ballLongSwipeHoldMsDown")
            .remove("ballLongSwipeHoldMsLeft")
            .remove("ballLongSwipeHoldMsRight")
            .remove("ballLongSwipeHoldMsUpLeft")
            .remove("ballLongSwipeHoldMsUpRight")
            .remove("ballLongSwipeHoldMsDownLeft")
            .remove("ballLongSwipeHoldMsDownRight")
            .remove("ballLongSwipeDistanceDpUp")
            .remove("ballLongSwipeDistanceDpDown")
            .remove("ballLongSwipeDistanceDpLeft")
            .remove("ballLongSwipeDistanceDpRight")
            .remove("ballLongSwipeDistanceDpUpLeft")
            .remove("ballLongSwipeDistanceDpUpRight")
            .remove("ballLongSwipeDistanceDpDownLeft")
            .remove("ballLongSwipeDistanceDpDownRight")
            .remove("ballLongSwipeRepeatUp")
            .remove("ballLongSwipeRepeatDown")
            .remove("ballLongSwipeRepeatLeft")
            .remove("ballLongSwipeRepeatRight")
            .remove("ballLongSwipeRepeatUpLeft")
            .remove("ballLongSwipeRepeatUpRight")
            .remove("ballLongSwipeRepeatDownLeft")
            .remove("ballLongSwipeRepeatDownRight")
            .remove("ballLongSwipeRepeatIntervalMs")
            .remove("ballLongPressMs")
            .apply()
        resetBallRadialMenu()
    }


    // ── 按钮 ──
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

    // ── 手感 ──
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
        TwoFingerLayout.handSize.run { setLivePreviewInt(key, normalize(v)) }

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

    fun registerChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) {
        sp.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) {
        sp.unregisterOnSharedPreferenceChangeListener(listener)
    }

    /** Freeze values at the user's request. The worker sanitizes and encodes this snapshot once. */
    internal fun preparePortableExport(appVersion: String): () -> String {
        val snapshot = sp.all
        return { ConfigBackupCodec.encode(snapshot, appVersion) }
    }

    fun exportPortableSnapshot(): Map<String, Any> {
        val raw = sp.all
        return ConfigBackupCodec.sanitizeEntries(raw)
    }

    fun applyPortableSnapshot(
        entries: Map<String, Any>,
        allowEmptySnapshot: Boolean = false,
    ): Boolean {
        val sanitized = ConfigBackupCodec.sanitizeEntries(entries)
        if (sanitized.isEmpty() && (entries.isNotEmpty() || !allowEmptySnapshot)) {
            return false
        }

        clearAllLivePreviews()
        pageStore.clearCaches()

        val editor = sp.edit()
        for (key in ConfigBackupCodec.PORTABLE_KEYS + sp.all.keys.filter(ConfigBackupCodec::isPortableKey)) {
            editor.remove(key)
        }
        // Clear legacy single-key button storage so imported layouts take precedence cleanly
        editor.remove("buttons")
        for ((key, value) in sanitized) {
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
            }
        }
        editor.apply()
        return true
    }

    fun resetAll() {
        clearAllLivePreviews()
        pageStore.clearCaches()
        sp.edit()
            .clear()
            .putBoolean("darkCursorV053", true)
            .putBoolean("warmColorsV051", true)
            .putBoolean("uniformGridV044", true)
            .putBoolean("compactLayoutV043", true)
            .apply()
    }

    companion object {
        private val repairedStores: MutableSet<SharedPreferences> =
            java.util.Collections.newSetFromMap(java.util.WeakHashMap())
        private val liveIntOverrides = java.util.concurrent.ConcurrentHashMap<String, Int>()

        @Volatile
        private var hasLiveIntOverrides = false

        internal fun setLivePreviewInt(key: String, value: Int) {
            synchronized(liveIntOverrides) {
                liveIntOverrides[key] = value
                hasLiveIntOverrides = true
            }
        }

        internal fun clearLivePreviewInt(key: String) {
            if (!hasLiveIntOverrides) return
            synchronized(liveIntOverrides) {
                liveIntOverrides.remove(key)
                hasLiveIntOverrides = liveIntOverrides.isNotEmpty()
            }
        }

        fun clearAllLivePreviews() {
            if (!hasLiveIntOverrides) return
            synchronized(liveIntOverrides) {
                liveIntOverrides.clear()
                hasLiveIntOverrides = false
            }
        }
    }
}

