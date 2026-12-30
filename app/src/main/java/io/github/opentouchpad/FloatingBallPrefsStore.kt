package io.github.opentouchpad

import android.content.SharedPreferences

/** Public floating-ball gesture and radial-menu settings shared by settings UI and service engines. */
interface FloatingBallSettings {
    var ballGesturesEnabled: Boolean
    var ballDiagonalSwipesEnabled: Boolean
    var ballSwipeTrackMode: BallSwipeTrackMode
    var ballSwipeCancelOnReturn: Boolean
    var ballSwipeCancelOnOtherDirection: Boolean
    var ballSwipeSmartSectors: Boolean
    var ballSwipeCardinalSectorDeg: Int
    var ballGestureHintEnabled: Boolean

    var ballActionSingleTap: PadAction
    var ballActionDoubleTap: PadAction
    var ballActionHeavyPress: PadAction
    var ballHeavyPressMs: Int
    var ballActionLongPress: PadAction
    var ballLongPressMs: Int

    var ballActionSwipeUp: PadAction
    var ballActionSwipeDown: PadAction
    var ballActionSwipeLeft: PadAction
    var ballActionSwipeRight: PadAction
    var ballActionSwipeUpLeft: PadAction
    var ballActionSwipeUpRight: PadAction
    var ballActionSwipeDownLeft: PadAction
    var ballActionSwipeDownRight: PadAction

    var ballActionLongSwipeUp: PadAction
    var ballActionLongSwipeDown: PadAction
    var ballActionLongSwipeLeft: PadAction
    var ballActionLongSwipeRight: PadAction
    var ballActionLongSwipeUpLeft: PadAction
    var ballActionLongSwipeUpRight: PadAction
    var ballActionLongSwipeDownLeft: PadAction
    var ballActionLongSwipeDownRight: PadAction

    var ballLongSwipeMode: BallLongSwipeMode
    var ballLongSwipeHoldMs: Int
    var ballLongSwipeDistanceDp: Int

    var ballLongSwipeHoldMsUp: Int
    var ballLongSwipeHoldMsDown: Int
    var ballLongSwipeHoldMsLeft: Int
    var ballLongSwipeHoldMsRight: Int
    var ballLongSwipeHoldMsUpLeft: Int
    var ballLongSwipeHoldMsUpRight: Int
    var ballLongSwipeHoldMsDownLeft: Int
    var ballLongSwipeHoldMsDownRight: Int

    var ballLongSwipeDistanceDpUp: Int
    var ballLongSwipeDistanceDpDown: Int
    var ballLongSwipeDistanceDpLeft: Int
    var ballLongSwipeDistanceDpRight: Int
    var ballLongSwipeDistanceDpUpLeft: Int
    var ballLongSwipeDistanceDpUpRight: Int
    var ballLongSwipeDistanceDpDownLeft: Int
    var ballLongSwipeDistanceDpDownRight: Int

    var ballLongSwipeRepeatUp: Boolean
    var ballLongSwipeRepeatDown: Boolean
    var ballLongSwipeRepeatLeft: Boolean
    var ballLongSwipeRepeatRight: Boolean
    var ballLongSwipeRepeatUpLeft: Boolean
    var ballLongSwipeRepeatUpRight: Boolean
    var ballLongSwipeRepeatDownLeft: Boolean
    var ballLongSwipeRepeatDownRight: Boolean
    var ballLongSwipeRepeatIntervalMs: Int

    var ballRadialInteractionMode: BallRadialInteractionMode
    var ballRadialRadiusDp: Int
    var ballRadialColor: Int
    var ballRadialOpacityPercent: Int
    fun previewBallRadialOpacityPercent(v: Int)
    var ballRadialShowLabels: Boolean
    var ballRadialKeepOpenRepeatable: Boolean
    var ballRadialSlotCount: Int
    fun getBallRadialSlotAction(index: Int): PadAction
    fun setBallRadialSlotAction(index: Int, action: PadAction)
    val ballRadialSlotActions: List<PadAction>
    fun resetBallRadialMenu()
    fun resetBallActions()
}

/** Grouped store for floating ball gesture actions, per-direction long-swipe tuning, and radial menu slots. */
internal class FloatingBallPrefsStore(private val sp: SharedPreferences) : FloatingBallSettings {
    private fun getAction(key: String, default: PadAction): PadAction =
        PadAction.fromId(sp.safeGetString(key, null)) ?: default

    private fun setAction(key: String, action: PadAction) {
        sp.edit().putString(key, action.id).apply()
    }

    private fun getDirHoldMs(key: String): Int =
        sp.safeGetInt(key, ballLongSwipeHoldMs).coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)

    private fun setDirHoldMs(key: String, v: Int) {
        sp.edit().putInt(key, v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)).apply()
    }

    private fun getDirDistanceDp(key: String): Int =
        sp.safeGetInt(key, ballLongSwipeDistanceDp)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)

    private fun setDirDistanceDp(key: String, v: Int) {
        sp.edit().putInt(key, v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)).apply()
    }

    private fun getDirRepeat(key: String, action: PadAction): Boolean =
        if (sp.contains(key)) sp.safeGetBoolean(key, false) else defaultBallLongSwipeRepeatEnabled(action)

    private fun setDirRepeat(key: String, v: Boolean) {
        sp.edit().putBoolean(key, v).apply()
    }

    /** 是否开启悬浮球手势动作。默认开启。关闭后点击直接展开触控板，拖动直接移动悬浮球。 */
    override var ballGesturesEnabled: Boolean
        get() = sp.safeGetBoolean("ballGesturesEnabled", true)
        set(v) = sp.edit().putBoolean("ballGesturesEnabled", v).apply()

    /** 是否开启悬浮球 8 方向斜向滑动（左上 / 右上 / 左下 / 右下）。默认关闭，仅保留四向以提高防误触容差。 */
    override var ballDiagonalSwipesEnabled: Boolean
        get() = sp.safeGetBoolean("ballDiagonalSwipesEnabled", false)
        set(v) = sp.edit().putBoolean("ballDiagonalSwipesEnabled", v).apply()

    /** 悬浮球滑动轨道吸附模式（磁吸轨道 / 严格锁轨 / 自由跟随）。默认磁吸轨道。 */
    override var ballSwipeTrackMode: BallSwipeTrackMode
        get() = BallSwipeTrackMode.fromId(sp.safeGetString("ballSwipeTrackMode", null))
        set(v) = sp.edit().putString("ballSwipeTrackMode", v.id).apply()

    /** 悬浮球滑出触发方向后，拉回中心区域是否打断取消。默认开启。 */
    override var ballSwipeCancelOnReturn: Boolean
        get() = sp.safeGetBoolean("ballSwipeCancelOnReturn", true)
        set(v) = sp.edit().putBoolean("ballSwipeCancelOnReturn", v).apply()

    /** 悬浮球滑出触发方向后，滑向其他方向（跨扇区或侧向折转）是否立即打断取消。默认开启。 */
    override var ballSwipeCancelOnOtherDirection: Boolean
        get() = sp.safeGetBoolean("ballSwipeCancelOnOtherDirection", true)
        set(v) = sp.edit().putBoolean("ballSwipeCancelOnOtherDirection", v).apply()

    /** 是否开启智能扇区分配（仅已绑定动作的方向参与扇区划分）。默认开启。 */
    override var ballSwipeSmartSectors: Boolean
        get() = sp.safeGetBoolean("ballSwipeSmartSectors", true)
        set(v) = sp.edit().putBoolean("ballSwipeSmartSectors", v).apply()

    /** 8 方向模式下正方向（上/下/左/右）扇区角度宽度（45..70°），默认 56°。 */
    override var ballSwipeCardinalSectorDeg: Int
        get() = sp.safeGetInt("ballSwipeCardinalSectorDeg", BALL_CARDINAL_SECTOR_DEFAULT_DEG)
            .coerceIn(BALL_CARDINAL_SECTOR_MIN_DEG, BALL_CARDINAL_SECTOR_MAX_DEG)
        set(v) = sp.edit()
            .putInt(
                "ballSwipeCardinalSectorDeg",
                v.coerceIn(BALL_CARDINAL_SECTOR_MIN_DEG, BALL_CARDINAL_SECTOR_MAX_DEG),
            )
            .apply()

    /** 是否开启悬浮球防遮挡动作提示胶囊。默认开启。 */
    override var ballGestureHintEnabled: Boolean
        get() = sp.safeGetBoolean("ballGestureHintEnabled", true)
        set(v) = sp.edit().putBoolean("ballGestureHintEnabled", v).apply()

    override var ballActionSingleTap: PadAction
        get() = getAction("ballActionSingleTap", PadAction.BACK)
        set(v) = setAction("ballActionSingleTap", v)

    override var ballActionDoubleTap: PadAction
        get() = getAction("ballActionDoubleTap", PadAction.MINIMIZE)
        set(v) = setAction("ballActionDoubleTap", v)

    override var ballActionHeavyPress: PadAction
        get() = getAction("ballActionHeavyPress", PadAction.NONE)
        set(v) = setAction("ballActionHeavyPress", v)

    /** 悬浮球重按（一阶按压）识别时长，单位 ms。默认 260ms（150..700ms）。 */
    override var ballHeavyPressMs: Int
        get() = sp.safeGetInt("ballHeavyPressMs", BALL_HEAVY_PRESS_DEFAULT_MS)
            .coerceIn(BALL_HEAVY_PRESS_MIN_MS.toInt(), BALL_HEAVY_PRESS_MAX_MS.toInt())
        set(v) = sp.edit()
            .putInt("ballHeavyPressMs", v.coerceIn(BALL_HEAVY_PRESS_MIN_MS.toInt(), BALL_HEAVY_PRESS_MAX_MS.toInt()))
            .apply()

    override var ballActionLongPress: PadAction
        get() = getAction("ballActionLongPress", PadAction.MOVE_BALL)
        set(v) = setAction("ballActionLongPress", v)

    /** 悬浮球长重按（二阶长按 / 移动悬浮球）识别时长，单位 ms。默认 450ms（200..1500ms）。 */
    override var ballLongPressMs: Int
        get() = sp.safeGetInt("ballLongPressMs", BALL_LONG_PRESS_DEFAULT_MS)
            .coerceIn(BALL_LONG_PRESS_MIN_MS, BALL_LONG_PRESS_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongPressMs", v.coerceIn(BALL_LONG_PRESS_MIN_MS, BALL_LONG_PRESS_MAX_MS))
            .apply()

    override var ballActionSwipeUp: PadAction
        get() = getAction("ballActionSwipeUp", PadAction.HOME)
        set(v) = setAction("ballActionSwipeUp", v)

    override var ballActionSwipeDown: PadAction
        get() = getAction("ballActionSwipeDown", PadAction.NOTIFICATIONS)
        set(v) = setAction("ballActionSwipeDown", v)

    override var ballActionSwipeLeft: PadAction
        get() = getAction("ballActionSwipeLeft", PadAction.RECENTS)
        set(v) = setAction("ballActionSwipeLeft", v)

    override var ballActionSwipeRight: PadAction
        get() = getAction("ballActionSwipeRight", PadAction.RECENTS)
        set(v) = setAction("ballActionSwipeRight", v)

    override var ballActionSwipeUpLeft: PadAction
        get() = getAction("ballActionSwipeUpLeft", PadAction.NONE)
        set(v) = setAction("ballActionSwipeUpLeft", v)

    override var ballActionSwipeUpRight: PadAction
        get() = getAction("ballActionSwipeUpRight", PadAction.NONE)
        set(v) = setAction("ballActionSwipeUpRight", v)

    override var ballActionSwipeDownLeft: PadAction
        get() = getAction("ballActionSwipeDownLeft", PadAction.NONE)
        set(v) = setAction("ballActionSwipeDownLeft", v)

    override var ballActionSwipeDownRight: PadAction
        get() = getAction("ballActionSwipeDownRight", PadAction.NONE)
        set(v) = setAction("ballActionSwipeDownRight", v)

    override var ballActionLongSwipeUp: PadAction
        get() = getAction("ballActionLongSwipeUp", PadAction.NONE)
        set(v) = setAction("ballActionLongSwipeUp", v)

    override var ballActionLongSwipeDown: PadAction
        get() = getAction("ballActionLongSwipeDown", PadAction.NONE)
        set(v) = setAction("ballActionLongSwipeDown", v)

    override var ballActionLongSwipeLeft: PadAction
        get() = getAction("ballActionLongSwipeLeft", PadAction.NONE)
        set(v) = setAction("ballActionLongSwipeLeft", v)

    override var ballActionLongSwipeRight: PadAction
        get() = getAction("ballActionLongSwipeRight", PadAction.NONE)
        set(v) = setAction("ballActionLongSwipeRight", v)

    override var ballActionLongSwipeUpLeft: PadAction
        get() = getAction("ballActionLongSwipeUpLeft", PadAction.NONE)
        set(v) = setAction("ballActionLongSwipeUpLeft", v)

    override var ballActionLongSwipeUpRight: PadAction
        get() = getAction("ballActionLongSwipeUpRight", PadAction.NONE)
        set(v) = setAction("ballActionLongSwipeUpRight", v)

    override var ballActionLongSwipeDownLeft: PadAction
        get() = getAction("ballActionLongSwipeDownLeft", PadAction.NONE)
        set(v) = setAction("ballActionLongSwipeDownLeft", v)

    override var ballActionLongSwipeDownRight: PadAction
        get() = getAction("ballActionLongSwipeDownRight", PadAction.NONE)
        set(v) = setAction("ballActionLongSwipeDownRight", v)

    override var ballLongSwipeMode: BallLongSwipeMode
        get() = BallLongSwipeMode.fromId(sp.safeGetString("ballLongSwipeMode", null))
        set(v) = sp.edit().putString("ballLongSwipeMode", v.id).apply()

    /** 悬浮球长滑悬停升级时长，单位 ms。默认 340ms（200..2000ms）。 */
    override var ballLongSwipeHoldMs: Int
        get() = sp.safeGetInt("ballLongSwipeHoldMs", BALL_LONG_SWIPE_HOLD_DEFAULT_MS)
            .coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS)
        set(v) = sp.edit()
            .putInt("ballLongSwipeHoldMs", v.coerceIn(BALL_LONG_SWIPE_HOLD_MIN_MS, BALL_LONG_SWIPE_HOLD_MAX_MS))
            .apply()

    /** 悬浮球长滑距离阈值，单位 dp。默认 92dp（56..160dp）。 */
    override var ballLongSwipeDistanceDp: Int
        get() = sp.safeGetInt("ballLongSwipeDistanceDp", BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP)
            .coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballLongSwipeDistanceDp", v.coerceIn(BALL_LONG_SWIPE_DISTANCE_MIN_DP, BALL_LONG_SWIPE_DISTANCE_MAX_DP))
            .apply()

    override var ballLongSwipeHoldMsUp: Int
        get() = getDirHoldMs("ballLongSwipeHoldMsUp")
        set(v) = setDirHoldMs("ballLongSwipeHoldMsUp", v)

    override var ballLongSwipeHoldMsDown: Int
        get() = getDirHoldMs("ballLongSwipeHoldMsDown")
        set(v) = setDirHoldMs("ballLongSwipeHoldMsDown", v)

    override var ballLongSwipeHoldMsLeft: Int
        get() = getDirHoldMs("ballLongSwipeHoldMsLeft")
        set(v) = setDirHoldMs("ballLongSwipeHoldMsLeft", v)

    override var ballLongSwipeHoldMsRight: Int
        get() = getDirHoldMs("ballLongSwipeHoldMsRight")
        set(v) = setDirHoldMs("ballLongSwipeHoldMsRight", v)

    override var ballLongSwipeHoldMsUpLeft: Int
        get() = getDirHoldMs("ballLongSwipeHoldMsUpLeft")
        set(v) = setDirHoldMs("ballLongSwipeHoldMsUpLeft", v)

    override var ballLongSwipeHoldMsUpRight: Int
        get() = getDirHoldMs("ballLongSwipeHoldMsUpRight")
        set(v) = setDirHoldMs("ballLongSwipeHoldMsUpRight", v)

    override var ballLongSwipeHoldMsDownLeft: Int
        get() = getDirHoldMs("ballLongSwipeHoldMsDownLeft")
        set(v) = setDirHoldMs("ballLongSwipeHoldMsDownLeft", v)

    override var ballLongSwipeHoldMsDownRight: Int
        get() = getDirHoldMs("ballLongSwipeHoldMsDownRight")
        set(v) = setDirHoldMs("ballLongSwipeHoldMsDownRight", v)

    override var ballLongSwipeDistanceDpUp: Int
        get() = getDirDistanceDp("ballLongSwipeDistanceDpUp")
        set(v) = setDirDistanceDp("ballLongSwipeDistanceDpUp", v)

    override var ballLongSwipeDistanceDpDown: Int
        get() = getDirDistanceDp("ballLongSwipeDistanceDpDown")
        set(v) = setDirDistanceDp("ballLongSwipeDistanceDpDown", v)

    override var ballLongSwipeDistanceDpLeft: Int
        get() = getDirDistanceDp("ballLongSwipeDistanceDpLeft")
        set(v) = setDirDistanceDp("ballLongSwipeDistanceDpLeft", v)

    override var ballLongSwipeDistanceDpRight: Int
        get() = getDirDistanceDp("ballLongSwipeDistanceDpRight")
        set(v) = setDirDistanceDp("ballLongSwipeDistanceDpRight", v)

    override var ballLongSwipeDistanceDpUpLeft: Int
        get() = getDirDistanceDp("ballLongSwipeDistanceDpUpLeft")
        set(v) = setDirDistanceDp("ballLongSwipeDistanceDpUpLeft", v)

    override var ballLongSwipeDistanceDpUpRight: Int
        get() = getDirDistanceDp("ballLongSwipeDistanceDpUpRight")
        set(v) = setDirDistanceDp("ballLongSwipeDistanceDpUpRight", v)

    override var ballLongSwipeDistanceDpDownLeft: Int
        get() = getDirDistanceDp("ballLongSwipeDistanceDpDownLeft")
        set(v) = setDirDistanceDp("ballLongSwipeDistanceDpDownLeft", v)

    override var ballLongSwipeDistanceDpDownRight: Int
        get() = getDirDistanceDp("ballLongSwipeDistanceDpDownRight")
        set(v) = setDirDistanceDp("ballLongSwipeDistanceDpDownRight", v)

    override var ballLongSwipeRepeatUp: Boolean
        get() = getDirRepeat("ballLongSwipeRepeatUp", ballActionLongSwipeUp)
        set(v) = setDirRepeat("ballLongSwipeRepeatUp", v)

    override var ballLongSwipeRepeatDown: Boolean
        get() = getDirRepeat("ballLongSwipeRepeatDown", ballActionLongSwipeDown)
        set(v) = setDirRepeat("ballLongSwipeRepeatDown", v)

    override var ballLongSwipeRepeatLeft: Boolean
        get() = getDirRepeat("ballLongSwipeRepeatLeft", ballActionLongSwipeLeft)
        set(v) = setDirRepeat("ballLongSwipeRepeatLeft", v)

    override var ballLongSwipeRepeatRight: Boolean
        get() = getDirRepeat("ballLongSwipeRepeatRight", ballActionLongSwipeRight)
        set(v) = setDirRepeat("ballLongSwipeRepeatRight", v)

    override var ballLongSwipeRepeatUpLeft: Boolean
        get() = getDirRepeat("ballLongSwipeRepeatUpLeft", ballActionLongSwipeUpLeft)
        set(v) = setDirRepeat("ballLongSwipeRepeatUpLeft", v)

    override var ballLongSwipeRepeatUpRight: Boolean
        get() = getDirRepeat("ballLongSwipeRepeatUpRight", ballActionLongSwipeUpRight)
        set(v) = setDirRepeat("ballLongSwipeRepeatUpRight", v)

    override var ballLongSwipeRepeatDownLeft: Boolean
        get() = getDirRepeat("ballLongSwipeRepeatDownLeft", ballActionLongSwipeDownLeft)
        set(v) = setDirRepeat("ballLongSwipeRepeatDownLeft", v)

    override var ballLongSwipeRepeatDownRight: Boolean
        get() = getDirRepeat("ballLongSwipeRepeatDownRight", ballActionLongSwipeDownRight)
        set(v) = setDirRepeat("ballLongSwipeRepeatDownRight", v)

    /** 长滑持续触发间隔，单位 ms。默认 180ms（80..500ms）。 */
    override var ballLongSwipeRepeatIntervalMs: Int
        get() = sp.safeGetInt("ballLongSwipeRepeatIntervalMs", BALL_LONG_SWIPE_REPEAT_INTERVAL_DEFAULT_MS)
            .coerceIn(BALL_LONG_SWIPE_REPEAT_INTERVAL_MIN_MS, BALL_LONG_SWIPE_REPEAT_INTERVAL_MAX_MS)
        set(v) = sp.edit()
            .putInt(
                "ballLongSwipeRepeatIntervalMs",
                v.coerceIn(BALL_LONG_SWIPE_REPEAT_INTERVAL_MIN_MS, BALL_LONG_SWIPE_REPEAT_INTERVAL_MAX_MS),
            )
            .apply()

    // ── 悬浮球环形快捷工具栏 ──
    override var ballRadialInteractionMode: BallRadialInteractionMode
        get() = BallRadialInteractionMode.fromId(sp.safeGetString("ballRadialInteractionMode", null))
        set(v) = sp.edit().putString("ballRadialInteractionMode", v.id).apply()

    override var ballRadialRadiusDp: Int
        get() = sp.safeGetInt("ballRadialRadiusDp", BALL_RADIAL_RADIUS_DEFAULT_DP)
            .coerceIn(BALL_RADIAL_RADIUS_MIN_DP, BALL_RADIAL_RADIUS_MAX_DP)
        set(v) = sp.edit()
            .putInt("ballRadialRadiusDp", v.coerceIn(BALL_RADIAL_RADIUS_MIN_DP, BALL_RADIAL_RADIUS_MAX_DP))
            .apply()

    override var ballRadialColor: Int
        get() = sp.safeGetInt("ballRadialColor", 0)
        set(v) = sp.edit().putInt("ballRadialColor", v).apply()

    override var ballRadialOpacityPercent: Int
        get() = LiveIntPreviewStore.get(sp, "ballRadialOpacity", BALL_RADIAL_OPACITY_DEFAULT_PERCENT)
            .coerceIn(BALL_RADIAL_OPACITY_MIN_PERCENT, BALL_RADIAL_OPACITY_MAX_PERCENT)
        set(v) = LiveIntPreviewStore.put(
            sp,
            "ballRadialOpacity",
            v.coerceIn(BALL_RADIAL_OPACITY_MIN_PERCENT, BALL_RADIAL_OPACITY_MAX_PERCENT),
        )

    override fun previewBallRadialOpacityPercent(v: Int) =
        LiveIntPreviewStore.set(
            "ballRadialOpacity",
            v.coerceIn(BALL_RADIAL_OPACITY_MIN_PERCENT, BALL_RADIAL_OPACITY_MAX_PERCENT),
        )

    override var ballRadialShowLabels: Boolean
        get() = sp.safeGetBoolean("ballRadialShowLabels", true)
        set(v) = sp.edit().putBoolean("ballRadialShowLabels", v).apply()

    override var ballRadialKeepOpenRepeatable: Boolean
        get() = sp.safeGetBoolean("ballRadialKeepOpenRepeatable", true)
        set(v) = sp.edit().putBoolean("ballRadialKeepOpenRepeatable", v).apply()

    override var ballRadialSlotCount: Int
        get() = sp.safeGetInt("ballRadialSlotCount", BALL_RADIAL_SLOT_DEFAULT_COUNT)
            .coerceIn(BALL_RADIAL_SLOT_MIN, BALL_RADIAL_SLOT_MAX)
        set(v) = sp.edit()
            .putInt("ballRadialSlotCount", v.coerceIn(BALL_RADIAL_SLOT_MIN, BALL_RADIAL_SLOT_MAX))
            .apply()

    override fun getBallRadialSlotAction(index: Int): PadAction {
        val idx = index.coerceIn(0, BALL_RADIAL_SLOT_MAX - 1)
        val fallback = BALL_RADIAL_DEFAULT_SLOTS[idx]
        val saved = PadAction.fromId(sp.safeGetString("ballRadialSlot$idx", null)) ?: return fallback
        return if (saved == PadAction.QUICK_TOOLS) fallback else saved
    }

    override fun setBallRadialSlotAction(index: Int, action: PadAction) {
        val idx = index.coerceIn(0, BALL_RADIAL_SLOT_MAX - 1)
        val safe = if (action == PadAction.QUICK_TOOLS) BALL_RADIAL_DEFAULT_SLOTS[idx] else action
        sp.edit().putString("ballRadialSlot$idx", safe.id).apply()
    }

    /** 运行时生效的环形快捷工具栏动作列表（过滤 NONE 与 QUICK_TOOLS；全为空时兜底默认配置）。 */
    override val ballRadialSlotActions: List<PadAction>
        get() {
            val count = ballRadialSlotCount
            val configured = (0 until count)
                .map { getBallRadialSlotAction(it) }
                .filter { it != PadAction.NONE && it != PadAction.QUICK_TOOLS }
            return configured.ifEmpty { BALL_RADIAL_DEFAULT_SLOTS.take(count) }
        }

    override fun resetBallRadialMenu() {
        LiveIntPreviewStore.clear("ballRadialOpacity")
        val editor = sp.edit()
        for (key in RADIAL_RESET_KEYS) {
            editor.remove(key)
        }
        for (i in 0 until BALL_RADIAL_SLOT_MAX) {
            editor.remove("ballRadialSlot$i")
        }
        editor.apply()
    }

    override fun resetBallActions() {
        val editor = sp.edit()
        for (key in BALL_ACTION_RESET_KEYS) {
            editor.remove(key)
        }
        editor.apply()
        resetBallRadialMenu()
    }

    private companion object {
        val DIRECTION_SUFFIXES = listOf("Up", "Down", "Left", "Right", "UpLeft", "UpRight", "DownLeft", "DownRight")

        val RADIAL_RESET_KEYS = listOf(
            "ballRadialInteractionMode",
            "ballRadialRadiusDp",
            "ballRadialColor",
            "ballRadialOpacity",
            "ballRadialShowLabels",
            "ballRadialKeepOpenRepeatable",
            "ballRadialSlotCount",
        )

        val BALL_ACTION_RESET_KEYS = buildList {
            add("ballDiagonalSwipesEnabled")
            add("ballSwipeTrackMode")
            add("ballSwipeCancelOnReturn")
            add("ballSwipeCancelOnOtherDirection")
            add("ballSwipeSmartSectors")
            add("ballSwipeCardinalSectorDeg")
            add("ballGestureHintEnabled")
            add("ballActionSingleTap")
            add("ballActionDoubleTap")
            add("ballActionHeavyPress")
            add("ballHeavyPressMs")
            add("ballActionLongPress")
            for (dir in DIRECTION_SUFFIXES) add("ballActionSwipe$dir")
            for (dir in DIRECTION_SUFFIXES) add("ballActionLongSwipe$dir")
            add("ballLongSwipeMode")
            add("ballLongSwipeHoldMs")
            add("ballLongSwipeDistanceDp")
            for (dir in DIRECTION_SUFFIXES) add("ballLongSwipeHoldMs$dir")
            for (dir in DIRECTION_SUFFIXES) add("ballLongSwipeDistanceDp$dir")
            for (dir in DIRECTION_SUFFIXES) add("ballLongSwipeRepeat$dir")
            add("ballLongSwipeRepeatIntervalMs")
            add("ballLongPressMs")
        }
    }
}
