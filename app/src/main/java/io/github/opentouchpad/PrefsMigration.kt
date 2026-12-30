package io.github.opentouchpad

import android.content.SharedPreferences
import java.util.Collections
import java.util.WeakHashMap

/**
 * One-time startup type repair, retired-key cleanup, and versioned preference migrations.
 * Kept isolated from [Prefs] so migration history stays auditable and independently testable.
 */
internal object PrefsMigration {
    private const val KEY_COMPACT_LAYOUT_V043 = "compactLayoutV043"
    private const val KEY_UNIFORM_GRID_V044 = "uniformGridV044"
    private const val KEY_WARM_COLORS_V051 = "warmColorsV051"
    private const val KEY_DARK_CURSOR_V053 = "darkCursorV053"

    private const val LEGACY_CAPTURE_RADIUS_KEY = "assistSnapCaptureRadiusDp"
    private const val LEGACY_CLICK_RADIUS_KEY = "assistSnapClickRadiusDp"

    private val WARM_CURSOR_COLOR_MAP = mapOf(
        0xFFFFFFFF.toInt() to 0xFFFAF9F5.toInt(),
        0xFF000000.toInt() to 0xFF141413.toInt(),
        0xFFFFEB3B.toInt() to 0xFFD4A27F.toInt(),
        0xFF00E5FF.toInt() to 0xFF6A9BCC.toInt(),
        0xFFFF4081.toInt() to 0xFFD97757.toInt(),
        0xFF76FF03.toInt() to 0xFF7A9A5B.toInt(),
    )

    private val repairedStores: MutableSet<SharedPreferences> =
        Collections.newSetFromMap(WeakHashMap())

    fun runStartupRepairAndMigrations(sp: SharedPreferences) {
        repairCorruptPreferences(sp)
        cleanRetiredAndMergedKeys(sp)
        migrateCompactLayout(sp)
        migrateUniformGrid(sp)
        migrateWarmColors(sp)
        migrateDarkCursor(sp)
    }

    /** Marks every historical version migration complete (used after a clean reset). */
    fun markAllCompleted(editor: SharedPreferences.Editor): SharedPreferences.Editor {
        for (flagKey in MIGRATION_FLAG_KEYS) {
            editor.putBoolean(flagKey, true)
        }
        return editor
    }

    /** Runs one-time startup type repair per SharedPreferences instance to avoid repeated full scans. */
    private fun repairCorruptPreferences(sp: SharedPreferences) {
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

    private fun cleanRetiredAndMergedKeys(sp: SharedPreferences) {
        // live.5 stored the child switch even when its parent was off.
        // The original master switch alone controls live single-finger input.
        if (sp.contains("realtimeSinglePress")) sp.edit().remove("realtimeSinglePress").apply()
        // Cursor smoothing is handled solely by MutablePointerFilter under Cursor settings.
        if (sp.contains("assist_smoothing")) sp.edit().remove("assist_smoothing").apply()
        // Target snap now always uses center-snap semantics; remove legacy mode toggle key.
        if (sp.contains("assistSnapCenter")) sp.edit().remove("assistSnapCenter").apply()
        // Capture & click-correction radii were merged into a single outer assist radius setting.
        if (sp.contains(LEGACY_CAPTURE_RADIUS_KEY) || sp.contains(LEGACY_CLICK_RADIUS_KEY)) {
            val e = sp.edit()
            if (!sp.contains(AssistSnapConfig.KEY_RADIUS)) {
                val cap = if (sp.contains(LEGACY_CAPTURE_RADIUS_KEY)) {
                    sp.safeGetInt(LEGACY_CAPTURE_RADIUS_KEY, AssistSnapConfig.DEFAULT_RADIUS_DP)
                } else {
                    null
                }
                val clk = if (sp.contains(LEGACY_CLICK_RADIUS_KEY)) {
                    sp.safeGetInt(LEGACY_CLICK_RADIUS_KEY, AssistSnapConfig.DEFAULT_RADIUS_DP)
                } else {
                    null
                }
                val merged = listOfNotNull(cap, clk).max()
                    .coerceIn(AssistSnapConfig.MIN_RADIUS_DP, AssistSnapConfig.MAX_RADIUS_DP)
                e.putInt(AssistSnapConfig.KEY_RADIUS, merged)
            }
            e.remove(LEGACY_CAPTURE_RADIUS_KEY).remove(LEGACY_CLICK_RADIUS_KEY).apply()
        }
    }

    /**
     * v0.4.3：整体缩小。已经手动调过尺寸的用户，宽高各缩到 80%，只执行一次。
     * 之后用户再调的尺寸原样保留。
     */
    private fun migrateCompactLayout(sp: SharedPreferences) {
        if (sp.safeGetBoolean(KEY_COMPACT_LAYOUT_V043, false)) return
        val e = sp.edit().putBoolean(KEY_COMPACT_LAYOUT_V043, true)
        sp.safeGetInt("panelWidthDp", 0).takeIf { it > 0 }?.let {
            e.putInt("panelWidthDp", (it * 0.8f).toInt().coerceAtLeast(PANEL_MIN_WIDTH_DP))
        }
        sp.safeGetInt("controlHeightDp", 0).takeIf { it > 0 }?.let {
            e.putInt("controlHeightDp", (it * 0.8f).toInt().coerceAtLeast(CONTROL_MIN_SIZE_DP))
        }
        e.apply()
    }

    /**
     * v0.4.4：改成等间距网格。高度改为「网格最小高度 + 额外高度」，额外高度归零；
     * 宽度再缩到 85%，按钮间距最多 3dp。只执行一次。
     */
    private fun migrateUniformGrid(sp: SharedPreferences) {
        if (sp.safeGetBoolean(KEY_UNIFORM_GRID_V044, false)) return
        val e = sp.edit().putBoolean(KEY_UNIFORM_GRID_V044, true).putInt("extraHeightDp", 0)
        sp.safeGetInt("panelWidthDp", 0).takeIf { it > 0 }?.let {
            e.putInt("panelWidthDp", (it * 0.85f).toInt().coerceIn(PANEL_MIN_WIDTH_DP, DEFAULT_PANEL_WIDTH_DP))
        }
        if (sp.safeGetInt("buttonSpacing", DEFAULT_BUTTON_SPACING_DP) > DEFAULT_BUTTON_SPACING_DP) {
            e.putInt("buttonSpacing", DEFAULT_BUTTON_SPACING_DP)
        }
        e.apply()
    }

    /** v0.5.1：光标颜色换成暖色系，旧的高饱和色映射到最接近的新颜色。只执行一次。 */
    private fun migrateWarmColors(sp: SharedPreferences) {
        if (sp.safeGetBoolean(KEY_WARM_COLORS_V051, false)) return
        val e = sp.edit().putBoolean(KEY_WARM_COLORS_V051, true)
        if (sp.contains("cursorColor")) {
            WARM_CURSOR_COLOR_MAP[sp.safeGetInt("cursorColor", 0)]?.let { e.putInt("cursorColor", it) }
        }
        e.apply()
    }

    /** v0.5.3：光标默认改成暖黑实心箭头 + 白色描边。还在用旧默认（象牙白）的用户一起换掉，只执行一次。 */
    private fun migrateDarkCursor(sp: SharedPreferences) {
        if (sp.safeGetBoolean(KEY_DARK_CURSOR_V053, false)) return
        val e = sp.edit().putBoolean(KEY_DARK_CURSOR_V053, true)
        val c = sp.safeGetInt("cursorColor", 0xFFFAF9F5.toInt())
        if (c == 0xFFFAF9F5.toInt() || c == 0xFFFFFFFF.toInt()) e.putInt("cursorColor", 0xFF141413.toInt())
        e.apply()
    }
}
