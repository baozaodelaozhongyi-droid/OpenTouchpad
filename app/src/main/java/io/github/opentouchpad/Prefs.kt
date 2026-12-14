package io.github.opentouchpad

import android.content.Context

/** 全部设置都存在本地 SharedPreferences，不联网、不上传、无遥测。 */
class Prefs(ctx: Context) {

    private val sp = ctx.getSharedPreferences("opentouchpad", Context.MODE_PRIVATE)

    init {
        migrateCompactLayout()
        migrateUniformGrid()
        migrateWarmColors()
        migrateDarkCursor()
    }

    /** v0.5.3：光标默认改成暖黑实心箭头 + 白色描边。还在用旧默认（象牙白）的用户一起换掉，只执行一次。 */
    private fun migrateDarkCursor() {
        if (sp.getBoolean("darkCursorV053", false)) return
        val e = sp.edit().putBoolean("darkCursorV053", true)
        val c = sp.getInt("cursorColor", 0xFFFAF9F5.toInt())
        if (c == 0xFFFAF9F5.toInt() || c == 0xFFFFFFFF.toInt()) e.putInt("cursorColor", 0xFF141413.toInt())
        e.apply()
    }

    /** v0.5.1：光标颜色换成暖色系，旧的高饱和色映射到最接近的新颜色。只执行一次。 */
    private fun migrateWarmColors() {
        if (sp.getBoolean("warmColorsV051", false)) return
        val map = mapOf(
            0xFFFFFFFF.toInt() to 0xFFFAF9F5.toInt(),
            0xFF000000.toInt() to 0xFF141413.toInt(),
            0xFFFFEB3B.toInt() to 0xFFD4A27F.toInt(),
            0xFF00E5FF.toInt() to 0xFF6A9BCC.toInt(),
            0xFFFF4081.toInt() to 0xFFD97757.toInt(),
            0xFF76FF03.toInt() to 0xFF7A9A5B.toInt(),
        )
        val e = sp.edit().putBoolean("warmColorsV051", true)
        if (sp.contains("cursorColor")) map[sp.getInt("cursorColor", 0)]?.let { e.putInt("cursorColor", it) }
        e.apply()
    }

    /**
     * v0.4.4：改成等间距网格。高度改为「网格最小高度 + 额外高度」，额外高度归零；
     * 宽度再缩到 85%，按钮间距最多 3dp。只执行一次。
     */
    private fun migrateUniformGrid() {
        if (sp.getBoolean("uniformGridV044", false)) return
        val e = sp.edit().putBoolean("uniformGridV044", true).putInt("extraHeightDp", 0)
        sp.getInt("panelWidthDp", 0).takeIf { it > 0 }?.let {
            e.putInt("panelWidthDp", (it * 0.85f).toInt().coerceIn(PANEL_MIN_WIDTH_DP, DEFAULT_PANEL_WIDTH_DP))
        }
        if (sp.getInt("buttonSpacing", DEFAULT_BUTTON_SPACING_DP) > DEFAULT_BUTTON_SPACING_DP) {
            e.putInt("buttonSpacing", DEFAULT_BUTTON_SPACING_DP)
        }
        e.apply()
    }

    /**
     * v0.4.3：整体缩小。已经手动调过尺寸的用户，宽高各缩到 80%，只执行一次。
     * 之后用户再调的尺寸原样保留。
     */
    private fun migrateCompactLayout() {
        if (sp.getBoolean("compactLayoutV043", false)) return
        val e = sp.edit().putBoolean("compactLayoutV043", true)
        sp.getInt("panelWidthDp", 0).takeIf { it > 0 }?.let {
            e.putInt("panelWidthDp", (it * 0.8f).toInt().coerceAtLeast(PANEL_MIN_WIDTH_DP))
        }
        sp.getInt("controlHeightDp", 0).takeIf { it > 0 }?.let {
            e.putInt("controlHeightDp", (it * 0.8f).toInt().coerceAtLeast(CONTROL_MIN_SIZE_DP))
        }
        e.apply()
    }

    var themeMode: ThemeMode
        get() = if (sp.contains("themeMode")) {
            ThemeMode.fromId(sp.getString("themeMode", null))
        } else {
            ThemeMode.LIGHT
        }
        set(v) = sp.edit().putString("themeMode", v.id).apply()

    /** 设置界面强调色（按钮与滑动条）；0 表示跟随主题默认色。 */
    var uiAccentColor: Int
        get() = sp.getInt("uiAccentColor", 0)
        set(v) = sp.edit().putInt("uiAccentColor", v).apply()

    /** 是否启用跟随系统动态配色 (Material You)。默认关闭。 */
    var dynamicColor: Boolean
        get() = sp.getBoolean("dynamicColor", false)
        set(v) = sp.edit().putBoolean("dynamicColor", v).apply()

    /** 设置页自定义背景遮罩浓度 (10% ~ 95%)，默认 70% */
    var settingsBgScrimPercent: Int
        get() = sp.getInt("settingsBgScrimPercent", 70)
        set(v) = sp.edit().putInt("settingsBgScrimPercent", v.coerceIn(10, 95)).apply()

    private fun getLiveInt(key: String, defaultValue: Int): Int {
        if (hasLiveIntOverrides) {
            liveIntOverrides[key]?.let { return it }
        }
        return sp.getInt(key, defaultValue)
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

    // ── 光标 ──
    var sensitivity: Float
        get() = sp.getFloat("sensitivity", 1.4f)
        set(v) = sp.edit().putFloat("sensitivity", v).apply()

    /** 动态指针倍率开关；默认关闭以保持纯粹 1:1 线性跟手。 */
    var pointerAccelEnabled: Boolean
        get() = sp.getBoolean("pointerAccelEnabled", false)
        set(v) = sp.edit().putBoolean("pointerAccelEnabled", v).apply()

    /** 慢移最低倍率（百分比，50..100 对应 0.50×..1.00×）；默认 100（1.00×，关闭慢移减速区）。 */
    var pointerAccelMinPercent: Int
        get() = sp.getInt("pointerAccelMinPercent", POINTER_ACCEL_MIN_PERCENT_DEFAULT)
            .coerceIn(POINTER_ACCEL_MIN_PERCENT_MIN, POINTER_ACCEL_MIN_PERCENT_MAX)
        set(v) = sp.edit()
            .putInt("pointerAccelMinPercent", v.coerceIn(POINTER_ACCEL_MIN_PERCENT_MIN, POINTER_ACCEL_MIN_PERCENT_MAX))
            .apply()

    /** 快滑最高倍率（百分比，100..250 对应 1.00×..2.50×）；默认 145（1.45×）。 */
    var pointerAccelMaxPercent: Int
        get() = sp.getInt("pointerAccelMaxPercent", POINTER_ACCEL_MAX_PERCENT_DEFAULT)
            .coerceIn(POINTER_ACCEL_MAX_PERCENT_MIN, POINTER_ACCEL_MAX_PERCENT_MAX)
        set(v) = sp.edit()
            .putInt("pointerAccelMaxPercent", v.coerceIn(POINTER_ACCEL_MAX_PERCENT_MIN, POINTER_ACCEL_MAX_PERCENT_MAX))
            .apply()

    /** 提速触发速度（dp/s，60..400）；默认 160 dp/s。 */
    var pointerAccelThresholdDpPerSec: Int
        get() = sp.getInt("pointerAccelThresholdDpPerSec", POINTER_ACCEL_THRESHOLD_DEFAULT_DP_PER_SEC)
            .coerceIn(POINTER_ACCEL_THRESHOLD_MIN_DP_PER_SEC, POINTER_ACCEL_THRESHOLD_MAX_DP_PER_SEC)
        set(v) = sp.edit()
            .putInt(
                "pointerAccelThresholdDpPerSec",
                v.coerceIn(POINTER_ACCEL_THRESHOLD_MIN_DP_PER_SEC, POINTER_ACCEL_THRESHOLD_MAX_DP_PER_SEC),
            )
            .apply()

    var cursorSizeDp: Int
        get() = getLiveInt("cursorSize", 36)
        set(v) = putLiveInt("cursorSize", v)

    var cursorOpacityPercent: Int
        get() = getLiveInt("cursorOpacity", 100)
        set(v) = putLiveInt("cursorOpacity", v)

    var cursorColor: Int
        get() = sp.getInt("cursorColor", 0xFF141413.toInt())
        set(v) = sp.edit().putInt("cursorColor", v).apply()

    /** 点击光圈视觉反馈开关。默认开启。 */
    var touchRingEnabled: Boolean
        get() = sp.getBoolean("touchRingEnabled", true)
        set(v) = sp.edit().putBoolean("touchRingEnabled", v).apply()

    /** 点击光圈颜色；0 表示跟随主题默认陶土色。 */
    var touchRingColor: Int
        get() = sp.getInt("touchRingColor", 0)
        set(v) = sp.edit().putInt("touchRingColor", v).apply()

    // ── 触控板 ──
    /** 触控板颜色；0 表示跟随主题默认色。 */
    var touchpadColor: Int
        get() = sp.getInt("touchpadColor", 0)
        set(v) = sp.edit().putInt("touchpadColor", v).apply()

    /** Legacy pad height retained for preference compatibility. */
    var padHeightDp: Int
        get() = sp.getInt("padHeight", 240)
        set(v) = sp.edit().putInt("padHeight", v).apply()

    var padWidthPercent: Int
        get() = sp.getInt("padWidthPercent", 96)
        set(v) = sp.edit().putInt("padWidthPercent", v).apply()

    /** Absolute panel width in dp. 0 keeps the legacy percentage-based width. */
    var panelWidthDp: Int
        get() = getLiveInt("panelWidthDp", DEFAULT_PANEL_WIDTH_DP)
        set(v) = putLiveInt("panelWidthDp", v)

    /** Overall overlay height in dp. 0 keeps the legacy pad-height preference. */
    var controlHeightDp: Int
        get() = sp.getInt("controlHeightDp", 0).takeIf { it > 0 }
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
                val prevTouchpadOpacity = sp.getInt("opacity", 75)
                    .coerceIn(TOUCHPAD_OPACITY_MIN_PERCENT, TOUCHPAD_OPACITY_MAX_PERCENT)
                editor.putInt("touchpadOpacity", prevTouchpadOpacity)
            }
            editor.putInt("opacity", clamped).apply()
        }

    /** 触控板不透明度（0%–100%），升级用户未单独设置时沿用旧版 "opacity" 值。 */
    var touchpadOpacityPercent: Int
        get() = getLiveInt("touchpadOpacity", sp.getInt("opacity", 75))
            .coerceIn(TOUCHPAD_OPACITY_MIN_PERCENT, TOUCHPAD_OPACITY_MAX_PERCENT)
        set(v) = putLiveInt("touchpadOpacity", v.coerceIn(TOUCHPAD_OPACITY_MIN_PERCENT, TOUCHPAD_OPACITY_MAX_PERCENT))

    var floatingBallSizeDp: Int
        get() = getLiveInt("floatingBallSize", 64)
        set(v) = putLiveInt("floatingBallSize", v)

    /** 收起时完全不显示悬浮球；从设置页「显示／隐藏触控板」展开。 */
    var hideFloatingBall: Boolean
        get() = sp.getBoolean("hideFloatingBall", false)
        set(v) = sp.edit().putBoolean("hideFloatingBall", v).apply()

    /** 悬浮球颜色；0 表示跟随主题的默认陶土色。 */
    var floatingBallColor: Int
        get() = sp.getInt("floatingBallColor", 0)
        set(v) = sp.edit().putInt("floatingBallColor", v).apply()

    var floatingBallOpacityPercent: Int
        get() = getLiveInt("floatingBallOpacity", 90)
        set(v) = putLiveInt("floatingBallOpacity", v)

    /** 面板左上角坐标；-1 表示"自动贴在底部居中"。 */
    var padX: Int
        get() = sp.getInt("padX", -1)
        set(v) = sp.edit().putInt("padX", v).apply()

    var padY: Int
        get() = sp.getInt("padY", -1)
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
        val v = sp.getFloat(key, -1f)
        if (v.isFinite() && v >= 0f) return v
        val hasLandscapeSpecificPixel = landscape && sp.getInt(panelPrefKey(true, isY = isY), -1) >= 0
        if (landscape && !hasLandscapeSpecificPixel) {
            val portraitFrac = sp.getFloat(panelFracPrefKey(false, isY = isY), -1f)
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
        val v = sp.getInt(key, -1)
        if (v >= 0) return v
        return if (landscape) sp.getInt("padX_portrait", sp.getInt("padX", -1)) else sp.getInt("padX", -1)
    }

    fun setPadX(landscape: Boolean, v: Int) {
        val key = panelPrefKey(landscape, isY = false)
        sp.edit().putInt(key, v).putInt("padX", v).apply()
    }

    fun getPadY(landscape: Boolean): Int {
        val key = panelPrefKey(landscape, isY = true)
        val v = sp.getInt(key, -1)
        if (v >= 0) return v
        return if (landscape) sp.getInt("padY_portrait", sp.getInt("padY", -1)) else sp.getInt("padY", -1)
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
        get() = sp.getInt("ballX", -1)
        set(v) = sp.edit().putInt("ballX", v).apply()

    var ballY: Int
        get() = sp.getInt("ballY", -1)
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
        val v = sp.getFloat(key, -1f)
        if (v.isFinite() && v >= 0f) return v
        val hasLandscapeSpecificPixel = landscape && sp.getInt(floatingBallPrefKey(true, isY = isY), -1) >= 0
        if (landscape && !hasLandscapeSpecificPixel) {
            val portraitFrac = sp.getFloat(floatingBallFracPrefKey(false, isY = isY), -1f)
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
        val v = sp.getInt(key, -1)
        if (v >= 0) return v
        return if (landscape) sp.getInt("ballX_portrait", sp.getInt("ballX", -1)) else sp.getInt("ballX", -1)
    }

    fun setBallX(landscape: Boolean, v: Int) {
        val key = floatingBallPrefKey(landscape, isY = false)
        sp.edit().putInt(key, v).putInt("ballX", v).apply()
    }

    fun getBallY(landscape: Boolean): Int {
        val key = floatingBallPrefKey(landscape, isY = true)
        val v = sp.getInt(key, -1)
        if (v >= 0) return v
        return if (landscape) sp.getInt("ballY_portrait", sp.getInt("ballY", -1)) else sp.getInt("ballY", -1)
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
        get() = sp.getBoolean("minimized", false)
        set(v) = sp.edit().putBoolean("minimized", v).apply()

    fun setMinimizedState(minimized: Boolean, minimizedByKeyboard: Boolean) {
        sp.edit()
            .putBoolean("minimized", minimized)
            .putBoolean("minimizedByKeyboard", minimizedByKeyboard)
            .apply()
    }

    var autoHideLandscape: Boolean
        get() = sp.getBoolean("autoHideLandscape", true)
        set(v) = sp.edit().putBoolean("autoHideLandscape", v).apply()

    var minimizeOnKeyboard: Boolean
        get() = sp.getBoolean("minimizeOnKeyboard", true)
        set(v) = sp.edit().putBoolean("minimizeOnKeyboard", v).apply()

    var excludeFromRecents: Boolean
        get() = sp.getBoolean("excludeFromRecents", false)
        set(v) = sp.edit().putBoolean("excludeFromRecents", v).apply()

    /** 是否开启常驻通知栏保活。开启后在系统状态栏显示一条静音通知，防止系统一键清理杀死服务。 */
    var keepAliveNotification: Boolean
        get() = sp.getBoolean("keepAliveNotification", false)
        set(v) = sp.edit().putBoolean("keepAliveNotification", v).apply()

    /** 是否开启强制保持无障碍运行（需通过 ADB 或 Root 授予 WRITE_SECURE_SETTINGS 权限）。 */
    var forceKeepAccessibility: Boolean
        get() = sp.getBoolean("forceKeepAccessibility", false)
        set(v) = sp.edit().putBoolean("forceKeepAccessibility", v).apply()

    /** 当前的收起是不是「键盘弹出自动收起」造成的（键盘收起时据此自动还原；存下来，服务重启后也有效）。 */
    var minimizedByKeyboard: Boolean
        get() = sp.getBoolean("minimizedByKeyboard", false)
        set(v) = sp.edit().putBoolean("minimizedByKeyboard", v).apply()

    // ── 悬浮球手势动作 ──
    /** 是否开启悬浮球手势动作。默认开启。关闭后点击直接展开触控板，拖动直接移动悬浮球。 */
    var ballGesturesEnabled: Boolean
        get() = sp.getBoolean("ballGesturesEnabled", true)
        set(v) = sp.edit().putBoolean("ballGesturesEnabled", v).apply()

    /** 是否开启悬浮球 8 方向斜向滑动（左上 / 右上 / 左下 / 右下）。默认关闭，仅保留四向以提高防误触容差。 */
    var ballDiagonalSwipesEnabled: Boolean
        get() = sp.getBoolean("ballDiagonalSwipesEnabled", false)
        set(v) = sp.edit().putBoolean("ballDiagonalSwipesEnabled", v).apply()

    /** 悬浮球滑动轨道吸附模式（磁吸轨道 / 严格锁轨 / 自由跟随）。默认磁吸轨道。 */
    var ballSwipeTrackMode: BallSwipeTrackMode
        get() = BallSwipeTrackMode.fromId(sp.getString("ballSwipeTrackMode", null))
        set(v) = sp.edit().putString("ballSwipeTrackMode", v.id).apply()

    /** 悬浮球滑出触发方向后，拉回中心区域是否打断取消。默认开启。 */
    var ballSwipeCancelOnReturn: Boolean
        get() = sp.getBoolean("ballSwipeCancelOnReturn", true)
        set(v) = sp.edit().putBoolean("ballSwipeCancelOnReturn", v).apply()

    /** 悬浮球滑出触发方向后，滑向其他方向（跨扇区或侧向折转）是否立即打断取消。默认开启。 */
    var ballSwipeCancelOnOtherDirection: Boolean
        get() = sp.getBoolean("ballSwipeCancelOnOtherDirection", true)
        set(v) = sp.edit().putBoolean("ballSwipeCancelOnOtherDirection", v).apply()

    /** 是否开启智能扇区分配（仅已绑定动作的方向参与扇区划分）。默认开启。 */
    var ballSwipeSmartSectors: Boolean
        get() = sp.getBoolean("ballSwipeSmartSectors", true)
        set(v) = sp.edit().putBoolean("ballSwipeSmartSectors", v).apply()

    /** 8 方向模式下正方向（上/下/左/右）扇区角度宽度（45..70°），默认 56°。 */
    var ballSwipeCardinalSectorDeg: Int
        get() = sp.getInt("ballSwipeCardinalSectorDeg", BALL_CARDINAL_SECTOR_DEFAULT_DEG)
            .coerceIn(BALL_CARDINAL_SECTOR_MIN_DEG, BALL_CARDINAL_SECTOR_MAX_DEG)
        set(v) = sp.edit()
            .putInt(
                "ballSwipeCardinalSectorDeg",
                v.coerceIn(BALL_CARDINAL_SECTOR_MIN_DEG, BALL_CARDINAL_SECTOR_MAX_DEG),
            )
            .apply()

    /** 是否开启悬浮球防遮挡动作提示胶囊。默认开启。 */
    var ballGestureHintEnabled: Boolean
        get() = sp.getBoolean("ballGestureHintEnabled", true)
        set(v) = sp.edit().putBoolean("ballGestureHintEnabled", v).apply()

    var ballActionSingleTap: PadAction
        get() = PadAction.fromId(sp.getString("ballActionSingleTap", null)) ?: PadAction.BACK
        set(v) = sp.edit().putString("ballActionSingleTap", v.id).apply()

    var ballActionDoubleTap: PadAction
        get() = PadAction.fromId(sp.getString("ballActionDoubleTap", null)) ?: PadAction.MINIMIZE
        set(v) = sp.edit().putString("ballActionDoubleTap", v.id).apply()

    var ballActionHeavyPress: PadAction
        get() = PadAction.fromId(sp.getString("ballActionHeavyPress", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionHeavyPress", v.id).apply()

    /** 悬浮球重按（一阶按压）识别时长，单位 ms。默认 260ms（150..700ms）。 */
    var ballHeavyPressMs: Int
        get() = sp.getInt("ballHeavyPressMs", BALL_HEAVY_PRESS_DEFAULT_MS)
            .coerceIn(BALL_HEAVY_PRESS_MIN_MS.toInt(), BALL_HEAVY_PRESS_MAX_MS.toInt())
        set(v) = sp.edit()
            .putInt("ballHeavyPressMs", v.coerceIn(BALL_HEAVY_PRESS_MIN_MS.toInt(), BALL_HEAVY_PRESS_MAX_MS.toInt()))
            .apply()

    var ballActionLongPress: PadAction
        get() = PadAction.fromId(sp.getString("ballActionLongPress", null)) ?: PadAction.MOVE_BALL
        set(v) = sp.edit().putString("ballActionLongPress", v.id).apply()

    var ballActionSwipeUp: PadAction
        get() = PadAction.fromId(sp.getString("ballActionSwipeUp", null)) ?: PadAction.HOME
        set(v) = sp.edit().putString("ballActionSwipeUp", v.id).apply()

    var ballActionSwipeDown: PadAction
        get() = PadAction.fromId(sp.getString("ballActionSwipeDown", null)) ?: PadAction.NOTIFICATIONS
        set(v) = sp.edit().putString("ballActionSwipeDown", v.id).apply()

    var ballActionSwipeLeft: PadAction
        get() = PadAction.fromId(sp.getString("ballActionSwipeLeft", null)) ?: PadAction.RECENTS
        set(v) = sp.edit().putString("ballActionSwipeLeft", v.id).apply()

    var ballActionSwipeRight: PadAction
        get() = PadAction.fromId(sp.getString("ballActionSwipeRight", null)) ?: PadAction.RECENTS
        set(v) = sp.edit().putString("ballActionSwipeRight", v.id).apply()

    var ballActionSwipeUpLeft: PadAction
        get() = PadAction.fromId(sp.getString("ballActionSwipeUpLeft", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionSwipeUpLeft", v.id).apply()

    var ballActionSwipeUpRight: PadAction
        get() = PadAction.fromId(sp.getString("ballActionSwipeUpRight", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionSwipeUpRight", v.id).apply()

    var ballActionSwipeDownLeft: PadAction
        get() = PadAction.fromId(sp.getString("ballActionSwipeDownLeft", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionSwipeDownLeft", v.id).apply()

    var ballActionSwipeDownRight: PadAction
        get() = PadAction.fromId(sp.getString("ballActionSwipeDownRight", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionSwipeDownRight", v.id).apply()

    var ballActionLongSwipeUp: PadAction
        get() = PadAction.fromId(sp.getString("ballActionLongSwipeUp", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionLongSwipeUp", v.id).apply()

    var ballActionLongSwipeDown: PadAction
        get() = PadAction.fromId(sp.getString("ballActionLongSwipeDown", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionLongSwipeDown", v.id).apply()

    var ballActionLongSwipeLeft: PadAction
        get() = PadAction.fromId(sp.getString("ballActionLongSwipeLeft", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionLongSwipeLeft", v.id).apply()

    var ballActionLongSwipeRight: PadAction
        get() = PadAction.fromId(sp.getString("ballActionLongSwipeRight", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionLongSwipeRight", v.id).apply()

    var ballActionLongSwipeUpLeft: PadAction
        get() = PadAction.fromId(sp.getString("ballActionLongSwipeUpLeft", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionLongSwipeUpLeft", v.id).apply()

    var ballActionLongSwipeUpRight: PadAction
        get() = PadAction.fromId(sp.getString("ballActionLongSwipeUpRight", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionLongSwipeUpRight", v.id).apply()

    var ballActionLongSwipeDownLeft: PadAction
        get() = PadAction.fromId(sp.getString("ballActionLongSwipeDownLeft", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionLongSwipeDownLeft", v.id).apply()

    var ballActionLongSwipeDownRight: PadAction
        get() = PadAction.fromId(sp.getString("ballActionLongSwipeDownRight", null)) ?: PadAction.NONE
        set(v) = sp.edit().putString("ballActionLongSwipeDownRight", v.id).apply()

    var ballLongSwipeMode: BallLongSwipeMode
        get() = BallLongSwipeMode.fromId(sp.getString("ballLongSwipeMode", null))
        set(v) = sp.edit().putString("ballLongSwipeMode", v.id).apply()

    /** 悬浮球长滑悬停升级时长，单位 ms。默认 340ms（200..2000ms）。 */
    var ballLongSwipeHoldMs: Int
        get() = sp.getInt("ballLongSwipeHoldMs", BALL_LONG_SWIPE_HOLD_DEFAULT_MS)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMs", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** 悬浮球长滑距离阈值，单位 dp。默认 92dp（56..160dp）。 */
    var ballLongSwipeDistanceDp: Int
        get() = sp.getInt("ballLongSwipeDistanceDp", BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDp", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Up 方向长滑悬停升级时长（200..2000ms），未单独设置时回落到全局值。 */
    var ballLongSwipeHoldMsUp: Int
        get() = sp.getInt("ballLongSwipeHoldMsUp", ballLongSwipeHoldMs)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMsUp", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** Down 方向长滑悬停升级时长（200..2000ms），未单独设置时回落到全局值。 */
    var ballLongSwipeHoldMsDown: Int
        get() = sp.getInt("ballLongSwipeHoldMsDown", ballLongSwipeHoldMs)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMsDown", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** Left 方向长滑悬停升级时长（200..2000ms），未单独设置时回落到全局值。 */
    var ballLongSwipeHoldMsLeft: Int
        get() = sp.getInt("ballLongSwipeHoldMsLeft", ballLongSwipeHoldMs)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMsLeft", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** Right 方向长滑悬停升级时长（200..2000ms），未单独设置时回落到全局值。 */
    var ballLongSwipeHoldMsRight: Int
        get() = sp.getInt("ballLongSwipeHoldMsRight", ballLongSwipeHoldMs)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMsRight", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** Up-Left 方向长滑悬停升级时长（200..2000ms），未单独设置时回落到全局值。 */
    var ballLongSwipeHoldMsUpLeft: Int
        get() = sp.getInt("ballLongSwipeHoldMsUpLeft", ballLongSwipeHoldMs)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMsUpLeft", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** Up-Right 方向长滑悬停升级时长（200..2000ms），未单独设置时回落到全局值。 */
    var ballLongSwipeHoldMsUpRight: Int
        get() = sp.getInt("ballLongSwipeHoldMsUpRight", ballLongSwipeHoldMs)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMsUpRight", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** Down-Left 方向长滑悬停升级时长（200..2000ms），未单独设置时回落到全局值。 */
    var ballLongSwipeHoldMsDownLeft: Int
        get() = sp.getInt("ballLongSwipeHoldMsDownLeft", ballLongSwipeHoldMs)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMsDownLeft", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** Down-Right 方向长滑悬停升级时长（200..2000ms），未单独设置时回落到全局值。 */
    var ballLongSwipeHoldMsDownRight: Int
        get() = sp.getInt("ballLongSwipeHoldMsDownRight", ballLongSwipeHoldMs)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMsDownRight", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** Up 方向长滑触发距离（56..160dp），未单独设置时回落到全局值。 */
    var ballLongSwipeDistanceDpUp: Int
        get() = sp.getInt("ballLongSwipeDistanceDpUp", ballLongSwipeDistanceDp)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDpUp", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Down 方向长滑触发距离（56..160dp），未单独设置时回落到全局值。 */
    var ballLongSwipeDistanceDpDown: Int
        get() = sp.getInt("ballLongSwipeDistanceDpDown", ballLongSwipeDistanceDp)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDpDown", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Left 方向长滑触发距离（56..160dp），未单独设置时回落到全局值。 */
    var ballLongSwipeDistanceDpLeft: Int
        get() = sp.getInt("ballLongSwipeDistanceDpLeft", ballLongSwipeDistanceDp)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDpLeft", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Right 方向长滑触发距离（56..160dp），未单独设置时回落到全局值。 */
    var ballLongSwipeDistanceDpRight: Int
        get() = sp.getInt("ballLongSwipeDistanceDpRight", ballLongSwipeDistanceDp)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDpRight", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Up-Left 方向长滑触发距离（56..160dp），未单独设置时回落到全局值。 */
    var ballLongSwipeDistanceDpUpLeft: Int
        get() = sp.getInt("ballLongSwipeDistanceDpUpLeft", ballLongSwipeDistanceDp)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDpUpLeft", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Up-Right 方向长滑触发距离（56..160dp），未单独设置时回落到全局值。 */
    var ballLongSwipeDistanceDpUpRight: Int
        get() = sp.getInt("ballLongSwipeDistanceDpUpRight", ballLongSwipeDistanceDp)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDpUpRight", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Down-Left 方向长滑触发距离（56..160dp），未单独设置时回落到全局值。 */
    var ballLongSwipeDistanceDpDownLeft: Int
        get() = sp.getInt("ballLongSwipeDistanceDpDownLeft", ballLongSwipeDistanceDp)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDpDownLeft", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Down-Right 方向长滑触发距离（56..160dp），未单独设置时回落到全局值。 */
    var ballLongSwipeDistanceDpDownRight: Int
        get() = sp.getInt("ballLongSwipeDistanceDpDownRight", ballLongSwipeDistanceDp)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDpDownRight", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    /** Up 方向长滑不松手持续触发开关；未设置时按动作默认（音量加减开启）。 */
    var ballLongSwipeRepeatUp: Boolean
        get() = if (sp.contains("ballLongSwipeRepeatUp")) {
            sp.getBoolean("ballLongSwipeRepeatUp", false)
        } else {
            defaultBallLongSwipeRepeatEnabled(ballActionLongSwipeUp)
        }
        set(v) = sp.edit().putBoolean("ballLongSwipeRepeatUp", v).apply()

    /** Down 方向长滑不松手持续触发开关；未设置时按动作默认（音量加减开启）。 */
    var ballLongSwipeRepeatDown: Boolean
        get() = if (sp.contains("ballLongSwipeRepeatDown")) {
            sp.getBoolean("ballLongSwipeRepeatDown", false)
        } else {
            defaultBallLongSwipeRepeatEnabled(ballActionLongSwipeDown)
        }
        set(v) = sp.edit().putBoolean("ballLongSwipeRepeatDown", v).apply()

    /** Left 方向长滑不松手持续触发开关；未设置时按动作默认（音量加减开启）。 */
    var ballLongSwipeRepeatLeft: Boolean
        get() = if (sp.contains("ballLongSwipeRepeatLeft")) {
            sp.getBoolean("ballLongSwipeRepeatLeft", false)
        } else {
            defaultBallLongSwipeRepeatEnabled(ballActionLongSwipeLeft)
        }
        set(v) = sp.edit().putBoolean("ballLongSwipeRepeatLeft", v).apply()

    /** Right 方向长滑不松手持续触发开关；未设置时按动作默认（音量加减开启）。 */
    var ballLongSwipeRepeatRight: Boolean
        get() = if (sp.contains("ballLongSwipeRepeatRight")) {
            sp.getBoolean("ballLongSwipeRepeatRight", false)
        } else {
            defaultBallLongSwipeRepeatEnabled(ballActionLongSwipeRight)
        }
        set(v) = sp.edit().putBoolean("ballLongSwipeRepeatRight", v).apply()

    /** Up-Left 方向长滑不松手持续触发开关；未设置时按动作默认（音量加减开启）。 */
    var ballLongSwipeRepeatUpLeft: Boolean
        get() = if (sp.contains("ballLongSwipeRepeatUpLeft")) {
            sp.getBoolean("ballLongSwipeRepeatUpLeft", false)
        } else {
            defaultBallLongSwipeRepeatEnabled(ballActionLongSwipeUpLeft)
        }
        set(v) = sp.edit().putBoolean("ballLongSwipeRepeatUpLeft", v).apply()

    /** Up-Right 方向长滑不松手持续触发开关；未设置时按动作默认（音量加减开启）。 */
    var ballLongSwipeRepeatUpRight: Boolean
        get() = if (sp.contains("ballLongSwipeRepeatUpRight")) {
            sp.getBoolean("ballLongSwipeRepeatUpRight", false)
        } else {
            defaultBallLongSwipeRepeatEnabled(ballActionLongSwipeUpRight)
        }
        set(v) = sp.edit().putBoolean("ballLongSwipeRepeatUpRight", v).apply()

    /** Down-Left 方向长滑不松手持续触发开关；未设置时按动作默认（音量加减开启）。 */
    var ballLongSwipeRepeatDownLeft: Boolean
        get() = if (sp.contains("ballLongSwipeRepeatDownLeft")) {
            sp.getBoolean("ballLongSwipeRepeatDownLeft", false)
        } else {
            defaultBallLongSwipeRepeatEnabled(ballActionLongSwipeDownLeft)
        }
        set(v) = sp.edit().putBoolean("ballLongSwipeRepeatDownLeft", v).apply()

    /** Down-Right 方向长滑不松手持续触发开关；未设置时按动作默认（音量加减开启）。 */
    var ballLongSwipeRepeatDownRight: Boolean
        get() = if (sp.contains("ballLongSwipeRepeatDownRight")) {
            sp.getBoolean("ballLongSwipeRepeatDownRight", false)
        } else {
            defaultBallLongSwipeRepeatEnabled(ballActionLongSwipeDownRight)
        }
        set(v) = sp.edit().putBoolean("ballLongSwipeRepeatDownRight", v).apply()

    /** 长滑持续触发间隔，单位 ms。默认 180ms（80..500ms）。 */
    var ballLongSwipeRepeatIntervalMs: Int
        get() = sp.getInt("ballLongSwipeRepeatIntervalMs", BALL_LONG_SWIPE_REPEAT_INTERVAL_DEFAULT_MS)
            .coerceIn(BALL_LONG_SWIPE_REPEAT_INTERVAL_MIN_MS, BALL_LONG_SWIPE_REPEAT_INTERVAL_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeRepeatIntervalMs", v.coerceIn(BALL_LONG_SWIPE_REPEAT_INTERVAL_MIN_MS, BALL_LONG_SWIPE_REPEAT_INTERVAL_MAX_MS))
            .apply()

    /** 悬浮球长重按（二阶长按 / 移动悬浮球）识别时长，单位 ms。默认 450ms（200..1500ms）。 */
    var ballLongPressMs: Int
        get() = sp.getInt("ballLongPressMs", BALL_LONG_PRESS_DEFAULT_MS)
            .coerceIn(BALL_LONG_PRESS_MIN_MS, BALL_LONG_PRESS_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongPressMs", v.coerceIn(BALL_LONG_PRESS_MIN_MS, BALL_LONG_PRESS_MAX_MS))
            .apply()

    // ── 悬浮球环形快捷工具栏 ──
    /** 环形快捷工具栏交互模式（混合 / 弹出点按 / 按住划选）。默认混合。 */
    var ballRadialInteractionMode: BallRadialInteractionMode
        get() = BallRadialInteractionMode.fromId(sp.getString("ballRadialInteractionMode", null))
        set(v) = sp.edit().putString("ballRadialInteractionMode", v.id).apply()

    /** 环形快捷工具栏展开半径（52..140dp），默认 96dp。 */
    var ballRadialRadiusDp: Int
        get() = sp.getInt("ballRadialRadiusDp", BALL_RADIAL_RADIUS_DEFAULT_DP)
            .coerceIn(BALL_RADIAL_RADIUS_MIN_DP, BALL_RADIAL_RADIUS_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballRadialRadiusDp", v.coerceIn(BALL_RADIAL_RADIUS_MIN_DP, BALL_RADIAL_RADIUS_MAX_DP))
            .apply()

    /** 环形快捷工具栏按钮颜色；0 表示跟随主题默认色，COLOR_DYNAMIC 表示跟随壁纸动态取色。 */
    var ballRadialColor: Int
        get() = sp.getInt("ballRadialColor", 0)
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
        get() = sp.getBoolean("ballRadialShowLabels", true)
        set(v) = sp.edit().putBoolean("ballRadialShowLabels", v).apply()

    /** 点按连点类动作（音量/媒体/翻页/顺时针旋转）后是否保持环形工具栏展开。默认开启。 */
    var ballRadialKeepOpenRepeatable: Boolean
        get() = sp.getBoolean("ballRadialKeepOpenRepeatable", true)
        set(v) = sp.edit().putBoolean("ballRadialKeepOpenRepeatable", v).apply()

    /** 环形快捷工具栏槽位数量（3..8），默认 6。 */
    var ballRadialSlotCount: Int
        get() = sp.getInt("ballRadialSlotCount", BALL_RADIAL_SLOT_DEFAULT_COUNT)
            .coerceIn(BALL_RADIAL_SLOT_MIN, BALL_RADIAL_SLOT_MAX)
        set(v) = sp.edit()
            .putInt("ballRadialSlotCount", v.coerceIn(BALL_RADIAL_SLOT_MIN, BALL_RADIAL_SLOT_MAX))
            .apply()

    fun getBallRadialSlotAction(index: Int): PadAction {
        val idx = index.coerceIn(0, BALL_RADIAL_SLOT_MAX - 1)
        val fallback = BALL_RADIAL_DEFAULT_SLOTS[idx]
        val saved = PadAction.fromId(sp.getString("ballRadialSlot$idx", null)) ?: return fallback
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
        get() = sp.getInt("buttonRadius", 14)
        set(v) = sp.edit().putInt("buttonRadius", v).apply()

    var buttonSpacingDp: Int
        get() = getLiveInt("buttonSpacing", DEFAULT_BUTTON_SPACING_DP)
        set(v) = putLiveInt("buttonSpacing", v)

    var longPressButtonToCustomize: Boolean
        get() = sp.getBoolean("longPressButtonToCustomize", true)
        set(v) = sp.edit().putBoolean("longPressButtonToCustomize", v).apply()

    /** 长按按钮弹出自定义动作选择器的判定时长（300–3000 ms）。默认 1000 ms（1 秒）。最长 3 秒。 */
    var buttonCustomizeHoldMs: Int
        get() = resolveButtonCustomizeHoldMs(sp.getInt("buttonCustomizeHoldMs", BUTTON_CUSTOMIZE_HOLD_DEFAULT_MS))
        set(v) = sp.edit().putInt("buttonCustomizeHoldMs", resolveButtonCustomizeHoldMs(v)).apply()

    /** 自选键位模式：4, 8, 12, 16, 18 键位。默认 16 键。 */
    var buttonCount: Int
        get() = when (val c = sp.getInt("buttonCount", 16)) {
            4, 8, 12, 16, 18 -> c
            else -> 16
        }
        set(v) {
            val valid = when (v) {
                4, 8, 12, 16, 18 -> v
                else -> 16
            }
            sp.edit().putInt("buttonCount", valid).apply()
        }

    var buttonLayoutMode: ButtonLayoutMode
        get() = ButtonLayoutMode.fromCount(buttonCount)
        set(v) { buttonCount = v.count }

    private var cachedButtonsCount: Int = -1
    private var cachedButtonsRaw: String? = null
    private var cachedButtonsList: List<PadAction>? = null

    fun buttonsFor(count: Int): List<PadAction> {
        val key = "buttons_$count"
        val raw = if (sp.contains(key)) {
            sp.getString(key, null)
        } else if (sp.contains("buttons")) {
            sp.getString("buttons", null)
        } else {
            null
        }
        val cached = cachedButtonsList
        if (cached != null && cachedButtonsCount == count && cachedButtonsRaw == raw) {
            return cached
        }
        val decoded = decodeButtonSlots(raw, count)
        cachedButtonsCount = count
        cachedButtonsRaw = raw
        cachedButtonsList = decoded
        return decoded
    }

    fun setButtonsFor(count: Int, list: List<PadAction>) {
        val encoded = list.take(count).joinToString(",") { it.id }
        cachedButtonsCount = count
        cachedButtonsRaw = encoded
        cachedButtonsList = decodeButtonSlots(encoded, count)
        sp.edit().putString("buttons_$count", encoded).apply()
    }

    /** 当前键位模式下第 1 页的按键列表（多页时请用 [buttonPages]）。 */
    var buttons: List<PadAction>
        get() = buttonPages().firstOrNull() ?: buttonsFor(buttonCount)
        set(v) = setButtonPage(0, v)

    // ── 自定义弹性胶囊布局 / 多页翻页 / 位置锁定 ──

    /** 是否启用自定义弹性胶囊布局（与 4/8/12/16/18 并列的第 6 个选项）。默认关闭，老用户零影响。 */
    var customLayoutEnabled: Boolean
        get() = sp.getBoolean("customLayoutEnabled", false)
        set(v) = sp.edit().putBoolean("customLayoutEnabled", v).apply()

    private fun customLayoutKey(page: Int): String = if (page <= 0) "customLayout" else "customLayout_p$page"

    private val cachedCustomLayoutRaws = arrayOfNulls<String>(BUTTON_PAGE_MAX)
    private val cachedCustomLayouts = arrayOfNulls<CustomLayoutConfig>(BUTTON_PAGE_MAX)

    /** 获取第 [page] 页的自定义布局配置；未独立保存的副页默认继承第 1 页。 */
    fun customLayoutForPage(page: Int): CustomLayoutConfig {
        val p = page.coerceIn(0, BUTTON_PAGE_MAX - 1)
        val raw = sp.getString(customLayoutKey(p), null)
        if (p > 0) {
            if (raw == null) return customLayoutForPage(0)
            val cached = cachedCustomLayouts[p]
            if (cached != null && cachedCustomLayoutRaws[p] == raw) return cached
            val decoded = CustomLayoutConfig.decode(raw) ?: return customLayoutForPage(0)
            cachedCustomLayoutRaws[p] = raw
            cachedCustomLayouts[p] = decoded
            return decoded
        }
        val cached = cachedCustomLayouts[0]
        if (cached != null && cachedCustomLayoutRaws[0] == raw) return cached
        val decoded = CustomLayoutConfig.decode(raw) ?: CUSTOM_DEFAULT_CONFIG
        cachedCustomLayoutRaws[0] = raw
        cachedCustomLayouts[0] = decoded
        return decoded
    }

    /**
     * 写入第 [page] 页的自定义布局配置。
     * 防串改保护（Materialize-before-Mutate）：多页模式下修改任意一页之前，
     * 先把其他已启用但尚未独立落盘的页面当前解析出的配置显式落盘，确保修改第 1 页绝不连带改变副页。
     */
    fun setCustomLayoutForPage(
        page: Int,
        config: CustomLayoutConfig,
        changedPages: Map<Int, List<PadAction>> = emptyMap(),
    ) {
        if (page !in 0 until BUTTON_PAGE_MAX) return
        val normalized = config.normalized()
        val encoded = normalized.encode()
        val pageCount = buttonPageCount
        val editor = sp.edit()
        if (pageCount > 1) {
            for (q in 0 until pageCount) {
                if (q == page) continue
                val qKey = customLayoutKey(q)
                val qRaw = sp.getString(qKey, null)
                if (qRaw == null || CustomLayoutConfig.decode(qRaw) == null) {
                    val inherited = customLayoutForPage(q)
                    val inhEncoded = inherited.encode()
                    cachedCustomLayoutRaws[q] = inhEncoded
                    cachedCustomLayouts[q] = inherited
                    editor.putString(qKey, inhEncoded)
                }
            }
        }
        cachedCustomLayoutRaws[page] = encoded
        cachedCustomLayouts[page] = normalized
        editor.putString(customLayoutKey(page), encoded)
        // Use the new slot count even though the editor has not yet published the layout.
        for ((index, actions) in changedPages) {
            require(index in 0 until pageCount)
            val count = if (index == page) normalized.totalSlots else customLayoutForPage(index).totalSlots
            editor.putString(pageKey(index, true, count), actions.take(count).joinToString(",") { it.id })
        }
        editor.apply()
        pagesSignature = null
        cachedPages = null
    }

    /** 第 1 页自定义布局配置（键数 / 四角归属 / 同边权重）；未保存或损坏时回落到「均衡弹性 10 键」。 */
    var customLayout: CustomLayoutConfig
        get() = customLayoutForPage(0)
        set(v) = setCustomLayoutForPage(0, v)

    /** 指定页当前生效的自定义布局；预设模式下为 null。 */
    fun activeCustomLayoutForPage(page: Int): CustomLayoutConfig? =
        if (customLayoutEnabled) customLayoutForPage(page) else null

    /** 当前已启用全部页的自定义布局列表；预设模式下为空列表。 */
    fun activeCustomLayouts(): List<CustomLayoutConfig> =
        if (customLayoutEnabled) List(buttonPageCount) { customLayoutForPage(it) } else emptyList()

    /** 当前生效的第 1 页自定义布局；预设模式下为 null。 */
    val activeCustomLayout: CustomLayoutConfig?
        get() = activeCustomLayoutForPage(0)

    /** 当前布局的槽位总数（自定义布局取第 1 页四边键数之和，否则取预设键数）。 */
    val activeSlotCount: Int
        get() = activeCustomLayoutForPage(0)?.totalSlots ?: buttonCount

    /** 键位页数 1..4。默认 1 页，对老用户零侵入。 */
    var buttonPageCount: Int
        get() = coerceButtonPageCount(sp.getInt("buttonPageCount", 1))
        set(v) = sp.edit().putInt("buttonPageCount", coerceButtonPageCount(v)).apply()

    /** 副页点击功能键后是否自动回到第 1 页。默认开启。 */
    var buttonPageAutoReturn: Boolean
        get() = sp.getBoolean("buttonPageAutoReturn", true)
        set(v) = sp.edit().putBoolean("buttonPageAutoReturn", v).apply()

    /** 锁定面板位置：开启后允许不放移动键，并拒绝拖动面板（设置页「重置位置」仍可归位）。 */
    var panelPositionLocked: Boolean
        get() = sp.getBoolean("panelPositionLocked", false)
        set(v) = sp.edit().putBoolean("panelPositionLocked", v).apply()

    /**
     * 第 [page] 页的存储键。第 1 页沿用旧版 `buttons_<count>`（向后兼容）；
     * 副页与自定义布局使用独立键，且都以 `buttons` 开头以触发服务端订阅刷新。
     */
    private fun pageKey(page: Int, custom: Boolean, count: Int): String = when {
        custom -> "buttonsCustom_p$page"
        page == 0 -> "buttons_$count"
        else -> "buttons_p${page}_$count"
    }

    private fun rawPage(page: Int, custom: Boolean, count: Int): String? {
        val key = pageKey(page, custom, count)
        return when {
            sp.contains(key) -> sp.getString(key, null)
            !custom && page == 0 && sp.contains("buttons") -> sp.getString("buttons", null)
            else -> null
        }
    }

    private data class PagesSignature(
        val layouts: List<CustomLayoutConfig>,
        val presetCount: Int,
        val locked: Boolean,
        val rawPages: List<String?>,
    )
    private var pagesSignature: PagesSignature? = null
    private var cachedPages: List<List<PadAction>>? = null

    /** 当前布局下全部已启用页的按键（含移动键 / 翻页键守卫修复），按 [buttonPageCount] 页返回。 */
    fun buttonPages(): List<List<PadAction>> {
        val isCustom = customLayoutEnabled
        val pageCount = buttonPageCount
        val locked = panelPositionLocked
        val customConfigs = if (isCustom) List(pageCount) { customLayoutForPage(it) } else emptyList()
        val presetCount = buttonCount
        // List lengths capture page count. Empty layouts identify preset mode.
        val rawPages = List(pageCount) { p ->
            rawPage(p, isCustom, if (isCustom) customConfigs[p].totalSlots else presetCount)
        }
        val signature = PagesSignature(customConfigs, presetCount, locked, rawPages)
        val cached = cachedPages
        if (cached != null && pagesSignature == signature) return cached

        val raw = List(pageCount) { p ->
            if (isCustom) {
                val cfg = customConfigs[p]
                decodePageSlots(
                    rawPages[p],
                    cfg.totalSlots,
                    customDefaultPageButtons(cfg, p, pageCount),
                )
            } else if (p == 0) {
                decodeButtonSlotsUnguarded(rawPages[0], presetCount)
            } else {
                decodePageSlots(rawPages[p], presetCount, secondaryPageDefaults(presetCount))
            }
        }
        val repaired = repairButtonPages(raw, locked)
        pagesSignature = signature
        cachedPages = repaired
        return repaired
    }

    /** 写入第 [page] 页（0 起）。越界页被忽略。 */
    fun setButtonPage(page: Int, list: List<PadAction>) {
        if (page !in 0 until BUTTON_PAGE_MAX) return
        val custom = activeCustomLayoutForPage(page)
        val count = custom?.totalSlots ?: buttonCount
        val encoded = list.take(count).joinToString(",") { it.id }
        sp.edit().putString(pageKey(page, custom != null, count), encoded).apply()
        pagesSignature = null
        cachedPages = null
        if (custom == null && page == 0) {
            cachedButtonsCount = -1
            cachedButtonsRaw = null
            cachedButtonsList = null
        }
    }

    /** 一次写入多页（用于模板 / 镜像 / 修复后的整体落盘）。 */
    fun setButtonPages(pages: List<List<PadAction>>) = writeButtonPages(pages, sp.edit())

    /** Publish the lock change together with any move-key repairs. Returns whether pages changed. */
    fun applyPanelPositionLock(locked: Boolean): Boolean {
        val editor = sp.edit().putBoolean("panelPositionLocked", locked)
        if (!locked && panelPositionLocked) {
            val current = buttonPages()
            val repaired = repairButtonPages(current, positionLocked = false)
            if (current != repaired) {
                writeButtonPages(repaired, editor)
                return true
            }
        }
        editor.apply()
        return false
    }

    private fun writeButtonPages(pages: List<List<PadAction>>, editor: android.content.SharedPreferences.Editor) {
        val isCustom = customLayoutEnabled
        val presetCount = buttonCount
        pages.take(BUTTON_PAGE_MAX).forEachIndexed { p, list ->
            val count = if (isCustom) customLayoutForPage(p).totalSlots else presetCount
            editor.putString(pageKey(p, isCustom, count), list.take(count).joinToString(",") { it.id })
        }
        editor.apply()
        pagesSignature = null
        cachedPages = null
        cachedButtonsCount = -1
        cachedButtonsRaw = null
        cachedButtonsList = null
    }

    /** 读出全部 [BUTTON_PAGE_MAX] 页（含未启用页）的按键，供模板 / 镜像 / 键数变更整体变换。 */
    fun allStoredButtonPages(): List<List<PadAction>> {
        val isCustom = customLayoutEnabled
        val presetCount = buttonCount
        val pageCount = buttonPageCount
        val enabled = buttonPages()
        return List(BUTTON_PAGE_MAX) { p ->
            if (p < pageCount) {
                enabled[p]
            } else {
                val cfg = if (isCustom) customLayoutForPage(p) else null
                val count = cfg?.totalSlots ?: presetCount
                val raw = rawPage(p, isCustom, count)
                decodePageSlots(
                    raw,
                    count,
                    if (cfg != null) customDefaultPageButtons(cfg, p, pageCount) else secondaryPageDefaults(count),
                )
            }
        }
    }

    /**
     * 修改页数并立即把守卫修复后的结果落盘（例如 1→2 页时在第 1 页补一颗翻页键）。
     */
    fun applyButtonPageCount(newCount: Int) {
        val oldCount = buttonPageCount
        val target = coerceButtonPageCount(newCount)
        if (target == oldCount) return
        val isCustom = customLayoutEnabled
        val presetCount = buttonCount
        val locked = panelPositionLocked
        val raw = List(target) { p ->
            if (isCustom) {
                val cfg = customLayoutForPage(p)
                val count = cfg.totalSlots
                decodePageSlots(
                    rawPage(p, true, count), count, customDefaultPageButtons(cfg, p, target),
                )
            } else if (p == 0) {
                decodeButtonSlotsUnguarded(rawPage(0, false, presetCount), presetCount)
            } else {
                decodePageSlots(rawPage(p, false, presetCount), presetCount, secondaryPageDefaults(presetCount))
            }
        }
        val withNext = if (oldCount <= 1 && target > 1) {
            ensureFirstPageHasNextKey(raw, locked)
        } else {
            raw
        }
        val repaired = repairButtonPages(withNext, locked)
        val editor = sp.edit().putInt("buttonPageCount", target)
        repaired.forEachIndexed { p, list ->
            if (list != raw[p]) {
                editor.putString(pageKey(p, isCustom, presetCount), list.joinToString(",") { it.id })
            }
        }
        editor.apply()
        pagesSignature = null
        cachedPages = null
    }

    // ── 手感 ──
    var longPressMs: Int
        get() = sp.getInt("longPressMs", 600)
        set(v) = sp.edit().putInt("longPressMs", v).apply()

    /** 「光标处长按」（LONG_PRESS）在屏幕上保持按压的时长（300–3000 ms）。 */
    var cursorHoldMs: Int
        get() = sp.getInt("cursorHoldMs", CURSOR_HOLD_DEFAULT_MS).coerceIn(CURSOR_HOLD_MIN_MS, CURSOR_HOLD_MAX_MS)
        set(v) = sp.edit().putInt("cursorHoldMs", v.coerceIn(CURSOR_HOLD_MIN_MS, CURSOR_HOLD_MAX_MS)).apply()

    /** 「拖拽锁定」执行前在起点长按的时长（0–3000 ms）；0 表示不长按直接拖动。默认 600 ms。 */
    var dragLockHoldMs: Int
        get() = resolveDragLockHoldMs(sp.getInt("dragLockHoldMs", DRAG_LOCK_HOLD_DEFAULT_MS))
        set(v) = sp.edit().putInt("dragLockHoldMs", resolveDragLockHoldMs(v)).apply()

    /** 是否开启触控板二阶长按触发拖拽锁定（以及原地轻点触控板落位）。默认开启。 */
    var padDragLockGestureEnabled: Boolean
        get() = sp.getBoolean("padDragLockGestureEnabled", true)
        set(v) = sp.edit().putBoolean("padDragLockGestureEnabled", v).apply()

    /** 触控板二阶长按在触发一阶长按后额外按住的时长（200–1500 ms）。默认 400 ms。 */
    var padDragLockExtraHoldMs: Int
        get() = resolvePadDragLockExtraHoldMs(sp.getInt("padDragLockExtraHoldMs", PAD_DRAG_LOCK_EXTRA_HOLD_DEFAULT_MS))
        set(v) = sp.edit().putInt("padDragLockExtraHoldMs", resolvePadDragLockExtraHoldMs(v)).apply()

    /** 拖拽锁定无操作自动取消超时时长（0–30000 ms）；0 表示关闭。默认 5000 ms。 */
    var dragLockTimeoutMs: Int
        get() = resolveDragLockTimeoutMs(sp.getInt("dragLockTimeoutMs", DRAG_LOCK_TIMEOUT_DEFAULT_MS))
        set(v) = sp.edit().putInt("dragLockTimeoutMs", resolveDragLockTimeoutMs(v)).apply()

    /** 边缘触发宽度（dp）：从触控板边缘这一圈（含圆角外侧）开始的触摸整段忽略。0 = 关闭。 */
    var padEdgeDeadZoneDp: Int
        get() = sp.getInt("padEdgeDeadZone", PAD_EDGE_DEAD_ZONE_DEFAULT_DP).coerceIn(0, PAD_EDGE_DEAD_ZONE_MAX_DP)
        set(v) = sp.edit().putInt("padEdgeDeadZone", v.coerceIn(0, PAD_EDGE_DEAD_ZONE_MAX_DP)).apply()

    var scrollDistanceDp: Int
        get() = sp.getInt("scrollDistance", 180)
        set(v) = sp.edit().putInt("scrollDistance", v).apply()

    var swipeDistanceDp: Int
        get() = sp.getInt("swipeDistance", 420)
        set(v) = sp.edit().putInt("swipeDistance", v).apply()

    var haptics: Boolean
        get() = sp.getBoolean("haptics", true)
        set(v) = sp.edit().putBoolean("haptics", v).apply()

    var edgeHaptics: Boolean
        get() = sp.getBoolean("edgeHaptics", true)
        set(v) = sp.edit().putBoolean("edgeHaptics", v).apply()

    var pressFeedback: Boolean
        get() = sp.getBoolean("pressFeedback", true)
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
        cachedButtonsCount = -1
        cachedButtonsRaw = null
        cachedButtonsList = null
        pagesSignature = null
        cachedPages = null
        cachedCustomLayoutRaws.fill(null)
        cachedCustomLayouts.fill(null)

        val editor = sp.edit()
        for (key in ConfigBackupCodec.PORTABLE_KEYS) {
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
        cachedButtonsCount = -1
        cachedButtonsRaw = null
        cachedButtonsList = null
        pagesSignature = null
        cachedPages = null
        cachedCustomLayoutRaws.fill(null)
        cachedCustomLayouts.fill(null)
        sp.edit()
            .clear()
            .putBoolean("darkCursorV053", true)
            .putBoolean("warmColorsV051", true)
            .putBoolean("uniformGridV044", true)
            .putBoolean("compactLayoutV043", true)
            .apply()
    }

    companion object {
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

