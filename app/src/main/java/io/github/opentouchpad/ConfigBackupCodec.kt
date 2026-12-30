package io.github.opentouchpad

import kotlin.math.truncate

/**
 * Pure-Kotlin offline JSON configuration backup/restore codec.
 * Zero Android imports and zero third-party dependencies so it executes
 * deterministically on pure JVM JUnit tests and in release builds.
 */
enum class ConfigImportConfirmation {
    NONE,
    PARTIAL_IGNORED,
    EMPTY_SNAPSHOT,
}

sealed class ConfigImportResult {
    data class Success(
        val schemaVersion: Int,
        val appVersion: String?,
        val settings: Map<String, Any>,
        val ignoredKeyCount: Int = 0,
        val rawEntryCount: Int = settings.size + ignoredKeyCount,
        val repairedKeys: List<String> = emptyList(),
    ) : ConfigImportResult() {
        val repairedKeyCount: Int
            get() = repairedKeys.size

        val isEmptySnapshot: Boolean
            get() = settings.isEmpty() && rawEntryCount == 0

        val confirmationKind: ConfigImportConfirmation
            get() = when {
                isEmptySnapshot -> ConfigImportConfirmation.EMPTY_SNAPSHOT
                ignoredKeyCount > 0 || repairedKeys.isNotEmpty() -> ConfigImportConfirmation.PARTIAL_IGNORED
                else -> ConfigImportConfirmation.NONE
            }
    }

    data class Error(val reason: String) : ConfigImportResult()
}

object ConfigBackupCodec {
    const val FORMAT_ID = "opentouchpad-config"
    const val CURRENT_SCHEMA_VERSION = 1
    const val MAX_IMPORT_BYTES = 512 * 1024
    internal const val LEGACY_BUTTONS_KEY = "buttons"
    private const val MAX_JSON_DEPTH = 32

    private const val SENSITIVITY_MIN = 0.5f
    private const val SENSITIVITY_MAX = 4.0f
    private const val LONG_PRESS_MIN_MS = 200
    private const val LONG_PRESS_MAX_MS = 1500
    private const val SCROLL_DISTANCE_MIN_DP = 60
    private const val SCROLL_DISTANCE_MAX_DP = 500
    private const val CURSOR_OPACITY_MIN_PERCENT = 10
    private const val CURSOR_OPACITY_MAX_PERCENT = 100
    private const val FLOATING_BALL_OPACITY_MIN_PERCENT = 20
    private const val FLOATING_BALL_OPACITY_MAX_PERCENT = 100
    private const val SETTINGS_BG_SCRIM_MIN_PERCENT = 10
    private const val SETTINGS_BG_SCRIM_MAX_PERCENT = 95

    private val VALID_BUTTON_COUNTS: Set<Int> = ButtonLayoutMode.entries.map { it.count }.toSet()
    private val VALID_THEME_MODE_IDS: Set<String> = ThemeMode.entries.map { it.id }.toSet()
    private val VALID_BALL_SWIPE_TRACK_MODE_IDS: Set<String> = BallSwipeTrackMode.entries.map { it.id }.toSet()
    private val VALID_BALL_LONG_SWIPE_MODE_IDS: Set<String> = BallLongSwipeMode.entries.map { it.id }.toSet()
    private val VALID_BALL_RADIAL_MODE_IDS: Set<String> = BallRadialInteractionMode.entries.map { it.id }.toSet()

    private val PRESET_BUTTON_KEYS: Map<String, Int> = buildMap {
        for (count in VALID_BUTTON_COUNTS) {
            put("buttons_$count", count)
            for (page in 1 until BUTTON_PAGE_MAX) {
                put("buttons_p${page}_$count", count)
            }
        }
    }

    private val CUSTOM_BUTTON_KEYS: Set<String> =
        (0 until BUTTON_PAGE_MAX).mapTo(LinkedHashSet()) { "buttonsCustom_p$it" }

    private val CUSTOM_LAYOUT_KEYS: Set<String> = buildSet {
        add("customLayout")
        for (page in 1 until BUTTON_PAGE_MAX) {
            add("customLayout_p$page")
        }
    }

    private val BALL_RADIAL_SLOT_KEYS: Set<String> =
        (0 until BALL_RADIAL_SLOT_MAX).mapTo(LinkedHashSet()) { "ballRadialSlot$it" }

    private val BALL_ACTION_KEYS: Set<String> = setOf(
        "ballActionSingleTap",
        "ballActionDoubleTap",
        "ballActionHeavyPress",
        "ballActionLongPress",
        "ballActionSwipeUp",
        "ballActionSwipeDown",
        "ballActionSwipeLeft",
        "ballActionSwipeRight",
        "ballActionSwipeUpLeft",
        "ballActionSwipeUpRight",
        "ballActionSwipeDownLeft",
        "ballActionSwipeDownRight",
        "ballActionLongSwipeUp",
        "ballActionLongSwipeDown",
        "ballActionLongSwipeLeft",
        "ballActionLongSwipeRight",
        "ballActionLongSwipeUpLeft",
        "ballActionLongSwipeUpRight",
        "ballActionLongSwipeDownLeft",
        "ballActionLongSwipeDownRight",
    )

    private val BALL_LONG_SWIPE_HOLD_KEYS: Set<String> = setOf(
        "ballLongSwipeHoldMs",
        "ballLongSwipeHoldMsUp",
        "ballLongSwipeHoldMsDown",
        "ballLongSwipeHoldMsLeft",
        "ballLongSwipeHoldMsRight",
        "ballLongSwipeHoldMsUpLeft",
        "ballLongSwipeHoldMsUpRight",
        "ballLongSwipeHoldMsDownLeft",
        "ballLongSwipeHoldMsDownRight",
    )
    private val ASSIST_SWITCH_KEY_KEYS: Set<String> = (0..3).mapTo(LinkedHashSet()) { "assistKey_$it" }
    private val ASSIST_STRING_KEYS: Set<String> = (0..3).mapTo(LinkedHashSet()) { "assistKeyAction_$it" }

    private val BALL_LONG_SWIPE_DISTANCE_KEYS: Set<String> = setOf(
        "ballLongSwipeDistanceDp",
        "ballLongSwipeDistanceDpUp",
        "ballLongSwipeDistanceDpDown",
        "ballLongSwipeDistanceDpLeft",
        "ballLongSwipeDistanceDpRight",
        "ballLongSwipeDistanceDpUpLeft",
        "ballLongSwipeDistanceDpUpRight",
        "ballLongSwipeDistanceDpDownLeft",
        "ballLongSwipeDistanceDpDownRight",
    )

    private val BOOLEAN_KEYS: Set<String> = setOf(
        "assist_snap", "assist_dwell", "assist_relay", "assist_gyro",
        "assist_voice", "assist_switch", "assist_adaptive", "assist_advanced_haptics",
        "assist_gestures", "assist_talkback", "assist_recovery", "assist_gesture_two_finger",
        AssistSnapConfig.KEY_SHOW_HIGHLIGHT,
        "dynamicColor",
        "pointerAccelEnabled",
        CursorTuning.DRAG_ONLY_KEY,
        "touchRingEnabled",
        "hideFloatingBall",
        "autoHideLandscape",
        "minimizeOnKeyboard",
        "excludeFromRecents",
        "ballGesturesEnabled",
        "ballDiagonalSwipesEnabled",
        "ballSwipeCancelOnReturn",
        "ballSwipeCancelOnOtherDirection",
        "ballSwipeSmartSectors",
        "ballGestureHintEnabled",
        "ballLongSwipeRepeatUp",
        "ballLongSwipeRepeatDown",
        "ballLongSwipeRepeatLeft",
        "ballLongSwipeRepeatRight",
        "ballLongSwipeRepeatUpLeft",
        "ballLongSwipeRepeatUpRight",
        "ballLongSwipeRepeatDownLeft",
        "ballLongSwipeRepeatDownRight",
        "ballRadialShowLabels",
        "ballRadialKeepOpenRepeatable",
        "customLayoutEnabled",
        "buttonPageAutoReturn",
        "panelPositionLocked",
        "realtimeTwoFinger",
        "realtimeSingleSwipe",
        "padDragLockGestureEnabled",
        "haptics",
        "edgeHaptics",
        "pressFeedback",
        "longPressButtonToCustomize",
    )

    private val COLOR_INT_KEYS: Set<String> = setOf(
        "uiAccentColor",
        "cursorColor",
        "touchRingColor",
        "touchpadColor",
        "floatingBallColor",
        "ballRadialColor",
    )

    private val BOUNDED_INT_KEYS: Map<String, IntRange> = buildMap {
        put("assistDwellDelay", 500..4000)
        put(AssistSnapConfig.KEY_STRENGTH, AssistSnapConfig.MIN_STRENGTH..AssistSnapConfig.MAX_STRENGTH)
        put(AssistSnapConfig.KEY_BRAKE, AssistSnapConfig.MIN_BRAKE..AssistSnapConfig.MAX_BRAKE)
        put(AssistSnapConfig.KEY_RADIUS, AssistSnapConfig.MIN_RADIUS_DP..AssistSnapConfig.MAX_RADIUS_DP)
        put("settingsBgScrimPercent", SETTINGS_BG_SCRIM_MIN_PERCENT..SETTINGS_BG_SCRIM_MAX_PERCENT)
        put("touchpadBgFocusXPercent", 0..100)
        put("touchpadBgFocusYPercent", 0..100)
        put("pointerAccelMinPercent", pointerMinPercentRange)
        put("pointerAccelMaxPercent", POINTER_ACCEL_MAX_PERCENT_MIN..POINTER_ACCEL_MAX_PERCENT_MAX)
        put(
            "pointerAccelThresholdDpPerSec",
            POINTER_ACCEL_THRESHOLD_MIN_DP_PER_SEC..POINTER_ACCEL_THRESHOLD_MAX_DP_PER_SEC,
        )
        put("cursorSize", CURSOR_MIN_DP..CURSOR_MAX_DP)
        put("cursorOpacity", CURSOR_OPACITY_MIN_PERCENT..CURSOR_OPACITY_MAX_PERCENT)
        put("dragHandSize", DRAG_HAND_MIN_DP..DRAG_HAND_MAX_DP)
        put("dragHandOpacity", DRAG_HAND_OPACITY_MIN_PERCENT..DRAG_HAND_OPACITY_MAX_PERCENT)
        put("panelWidthDp", PANEL_MIN_WIDTH_DP..CONTROL_MAX_SIZE_DP)
        put("extraHeightDp", 0..CONTROL_EXTRA_HEIGHT_MAX_DP)
        put("opacity", BUTTON_OPACITY_MIN_PERCENT..BUTTON_OPACITY_MAX_PERCENT)
        put("touchpadOpacity", TOUCHPAD_OPACITY_MIN_PERCENT..TOUCHPAD_OPACITY_MAX_PERCENT)
        put("buttonSpacing", 0..BUTTON_SPACING_MAX_DP)
        put("floatingBallSize", FLOATING_BALL_MIN_DP..FLOATING_BALL_MAX_DP)
        put("floatingBallOpacity", FLOATING_BALL_OPACITY_MIN_PERCENT..FLOATING_BALL_OPACITY_MAX_PERCENT)
        put("ballSwipeCardinalSectorDeg", BALL_CARDINAL_SECTOR_MIN_DEG..BALL_CARDINAL_SECTOR_MAX_DEG)
        put("ballHeavyPressMs", BALL_HEAVY_PRESS_MIN_MS.toInt()..BALL_HEAVY_PRESS_MAX_MS.toInt())
        put("ballLongPressMs", BALL_LONG_PRESS_MIN_MS..BALL_LONG_PRESS_MAX_MS)
        for (key in BALL_LONG_SWIPE_HOLD_KEYS) {
            put(key, BALL_LONG_SWIPE_HOLD_MIN_MS..BALL_LONG_SWIPE_HOLD_MAX_MS)
        }
        for (key in BALL_LONG_SWIPE_DISTANCE_KEYS) {
            put(key, BALL_LONG_SWIPE_DISTANCE_MIN_DP..BALL_LONG_SWIPE_DISTANCE_MAX_DP)
        }
        put(
            "ballLongSwipeRepeatIntervalMs",
            BALL_LONG_SWIPE_REPEAT_INTERVAL_MIN_MS..BALL_LONG_SWIPE_REPEAT_INTERVAL_MAX_MS,
        )
        put("ballRadialRadiusDp", BALL_RADIAL_RADIUS_MIN_DP..BALL_RADIAL_RADIUS_MAX_DP)
        put("ballRadialOpacity", BALL_RADIAL_OPACITY_MIN_PERCENT..BALL_RADIAL_OPACITY_MAX_PERCENT)
        put("ballRadialSlotCount", BALL_RADIAL_SLOT_MIN..BALL_RADIAL_SLOT_MAX)
        put("buttonPageCount", BUTTON_PAGE_MIN..BUTTON_PAGE_MAX)
        put("longPressMs", LONG_PRESS_MIN_MS..LONG_PRESS_MAX_MS)
        put("pinchDurationMs", PINCH_DURATION_MS)
        put("pinchGapMs", PINCH_GAP_MS)
        put("cursorHoldMs", CURSOR_HOLD_MIN_MS..CURSOR_HOLD_MAX_MS)
        put("dragLockHoldMs", DRAG_LOCK_HOLD_MIN_MS..DRAG_LOCK_HOLD_MAX_MS)
        put("padDragLockExtraHoldMs", PAD_DRAG_LOCK_EXTRA_HOLD_MIN_MS..PAD_DRAG_LOCK_EXTRA_HOLD_MAX_MS)
        put("dragLockTimeoutMs", DRAG_LOCK_TIMEOUT_MIN_MS..DRAG_LOCK_TIMEOUT_MAX_MS)
        put("padEdgeDeadZone", 0..PAD_EDGE_DEAD_ZONE_MAX_DP)
        put("scrollDistance", SCROLL_DISTANCE_MIN_DP..SCROLL_DISTANCE_MAX_DP)
        put("buttonCustomizeHoldMs", BUTTON_CUSTOMIZE_HOLD_MIN_MS..BUTTON_CUSTOMIZE_HOLD_MAX_MS)
    }

    /** Explicit whitelist of every portable user setting key. */
    val PORTABLE_KEYS: Set<String> = buildSet {
        add("themeMode")
        add("sensitivity")
        add("ballSwipeTrackMode")
        add("ballLongSwipeMode")
        add("ballRadialInteractionMode")
        add("buttonCount")
        addAll(BOOLEAN_KEYS)
        addAll(COLOR_INT_KEYS)
        addAll(BOUNDED_INT_KEYS.keys)
        addAll(CursorTuning.sliders.keys)
        addAll(twoFingerSliders.keys)
        add(TwoFingerOrientation.KEY)
        addAll(BALL_ACTION_KEYS)
        addAll(ASSIST_SWITCH_KEY_KEYS)
        addAll(ASSIST_STRING_KEYS)
        addAll(BALL_RADIAL_SLOT_KEYS)
        addAll(CUSTOM_LAYOUT_KEYS)
        addAll(PRESET_BUTTON_KEYS.keys)
        addAll(CUSTOM_BUTTON_KEYS)
    }

    fun encode(settings: Map<String, Any?>, appVersion: String): String {
        val sanitized = sanitizeEntries(settings)
        val sortedKeys = sanitized.keys.sorted()
        val sb = StringBuilder(2048)
        sb.append("{\n")
        sb.append("  \"format\": ")
        appendJsonString(sb, FORMAT_ID)
        sb.append(",\n")
        sb.append("  \"schemaVersion\": ").append(CURRENT_SCHEMA_VERSION).append(",\n")
        sb.append("  \"appVersion\": ")
        appendJsonString(sb, appVersion)
        sb.append(",\n")
        sb.append("  \"settings\": {")
        if (sortedKeys.isNotEmpty()) {
            sb.append('\n')
            sortedKeys.forEachIndexed { idx, key ->
                sb.append("    ")
                appendJsonString(sb, key)
                sb.append(": ")
                appendJsonValue(sb, sanitized.getValue(key))
                if (idx < sortedKeys.lastIndex) sb.append(',')
                sb.append('\n')
            }
            sb.append("  }")
        } else {
            sb.append('}')
        }
        sb.append("\n}\n")
        return sb.toString()
    }

    fun decode(
        json: String,
        maxSwitchKeyCode: Int = AssistActions.MAX_SWITCH_KEY_CODE,
    ): ConfigImportResult {
        val parsed = try {
            JsonParser(json).parseRoot()
        } catch (e: JsonParseException) {
            return ConfigImportResult.Error(e.message ?: "Malformed JSON")
        }
        val root = parsed as? Map<*, *>
            ?: return ConfigImportResult.Error("Root JSON value must be an object")

        val format = root["format"] as? String
        if (format != FORMAT_ID) {
            return ConfigImportResult.Error("Unsupported config format: ${format ?: "missing"}")
        }

        val rawSchema = root["schemaVersion"]
        val schemaVersion = asExactInt(rawSchema)
            ?: return ConfigImportResult.Error("Missing or invalid schemaVersion")
        if (schemaVersion !in 1..CURRENT_SCHEMA_VERSION) {
            return ConfigImportResult.Error("Unsupported schemaVersion: $schemaVersion")
        }

        val appVersion = root["appVersion"] as? String
        val rawSettings = root["settings"] as? Map<*, *>
            ?: return ConfigImportResult.Error("Missing or invalid settings object")

        val effectiveMaxSwitchKey = maxSwitchKeyCode.coerceIn(
            AssistActions.MIN_SWITCH_KEY_CODE,
            AssistActions.MAX_SWITCH_KEY_CODE,
        )
        val sanitized = LinkedHashMap<String, Any>()
        val repairedKeys = ArrayList<String>()
        val rejectedSwitchSlots = HashSet<Int>(4)
        var rawEntryCount = 0
        var ignoredCount = 0
        var hasLegacyButtons = false
        var legacyButtonsRaw: Any? = null
        for ((k, v) in rawSettings) {
            val key = k as? String ?: continue
            rawEntryCount++
            // The live.5 child switch is redundant when the master is present.
            if (key == "realtimeSinglePress" && v is Boolean && rawSettings["realtimeSingleSwipe"] is Boolean) continue
            if (key == LEGACY_BUTTONS_KEY) {
                hasLegacyButtons = true
                legacyButtonsRaw = v
                continue
            }
            if (!isPortableKey(key)) {
                ignoredCount++
                continue
            }
            val clean = sanitizeValueWithMetadata(key, v, effectiveMaxSwitchKey)
            if (clean != null) {
                sanitized[key] = clean.value
                if (clean.wasLossyRepair) {
                    repairedKeys += key
                }
            } else {
                ignoredCount++
                switchSlotIndex(key)?.let(rejectedSwitchSlots::add)
            }
        }
        ignoredCount += dropSwitchActionsForSlots(sanitized, rejectedSwitchSlots)
        ignoredCount += resolveSwitchKeyConflicts(sanitized, rawSettings.keys)
        var legacyAppliedTargetKey: String? = null
        if (hasLegacyButtons) {
            val targetCount = resolveLegacyButtonsTargetCount(sanitized, rawSettings)
            val targetKey = "buttons_$targetCount"
            val legacyClean = (legacyButtonsRaw as? String)?.let {
                sanitizeButtonActionList(it, maxSlots = targetCount)
            }
            if (targetKey !in sanitized && legacyClean != null) {
                sanitized[targetKey] = legacyClean.value
                legacyAppliedTargetKey = targetKey
                if (legacyClean.wasLossyRepair) {
                    repairedKeys += LEGACY_BUTTONS_KEY
                }
            } else {
                ignoredCount++
            }
        }
        if (rawEntryCount > 0 && sanitized.isEmpty()) {
            return ConfigImportResult.Error("No valid portable settings found in configuration")
        }
        appendRuntimePageRepairWarnings(
            sanitized = sanitized,
            legacyAppliedTargetKey = legacyAppliedTargetKey,
            repairedKeys = repairedKeys,
        )
        return ConfigImportResult.Success(
            schemaVersion = schemaVersion,
            appVersion = appVersion,
            settings = sanitized,
            ignoredKeyCount = ignoredCount,
            rawEntryCount = rawEntryCount,
            repairedKeys = repairedKeys,
        )
    }

    /**
     * Preflight check mirroring [ButtonPageStore] runtime decoding & [repairButtonPages]:
     * detects custom button lists whose token count exceeds the actual resolved custom layout
     * slot count (silent truncation) as well as active button pages that will be mutated by
     * mandatory move-key / next-page guards at runtime.
     */
    private fun appendRuntimePageRepairWarnings(
        sanitized: Map<String, Any>,
        legacyAppliedTargetKey: String?,
        repairedKeys: MutableList<String>,
    ) {
        if (sanitized.isEmpty()) return
        fun recordRepaired(key: String) {
            val reported = if (key == legacyAppliedTargetKey) LEGACY_BUTTONS_KEY else key
            if (reported !in repairedKeys) {
                repairedKeys += reported
            }
        }

        val customEnabled = sanitized["customLayoutEnabled"] as? Boolean ?: false
        val presetCount = (sanitized["buttonCount"] as? Int)?.takeIf { it in VALID_BUTTON_COUNTS }
            ?: ButtonLayoutMode.SIXTEEN.count
        val pageCount = coerceButtonPageCount((sanitized["buttonPageCount"] as? Int) ?: 1)
        val locked = sanitized["panelPositionLocked"] as? Boolean ?: false

        val page0CustomLayout = (sanitized["customLayout"] as? String)?.let(CustomLayoutConfig::decode)
            ?: CUSTOM_DEFAULT_CONFIG
        fun resolvedCustomLayout(page: Int): CustomLayoutConfig =
            if (page <= 0) {
                page0CustomLayout
            } else {
                (sanitized["customLayout_p$page"] as? String)?.let(CustomLayoutConfig::decode)
                    ?: page0CustomLayout
            }

        // 1. Detect custom button lists exceeding their actual resolved custom layout slot count
        for (p in 0 until BUTTON_PAGE_MAX) {
            val key = "buttonsCustom_p$p"
            val raw = sanitized[key] as? String ?: continue
            val slotCount = resolvedCustomLayout(p).totalSlots
            if (raw.split(',').size > slotCount) {
                recordRepaired(key)
            }
        }

        // 2. Detect active pages that will be altered by runtime guard repairButtonPages()
        val pageKeys = ArrayList<String>(pageCount)
        val decodedPages = List(pageCount) { page ->
            val key = when {
                customEnabled -> "buttonsCustom_p$page"
                page == 0 -> "buttons_$presetCount"
                else -> "buttons_p${page}_$presetCount"
            }
            pageKeys += key
            val raw = sanitized[key] as? String
            when {
                customEnabled -> {
                    val layout = resolvedCustomLayout(page)
                    decodePageSlots(raw, layout.totalSlots, customDefaultPageButtons(layout, page, pageCount))
                }
                page == 0 -> decodeButtonSlotsUnguarded(raw, presetCount)
                else -> decodePageSlots(raw, presetCount, secondaryPageDefaults(presetCount))
            }
        }
        val repairedPages = repairButtonPages(decodedPages, locked)
        for (page in 0 until pageCount) {
            val key = pageKeys[page]
            if (repairedPages[page] != decodedPages[page] && key in sanitized) {
                recordRepaired(key)
            }
        }
    }

    internal fun sanitizeEntries(
        raw: Map<String, Any?>,
        maxSwitchKeyCode: Int = AssistActions.MAX_SWITCH_KEY_CODE,
    ): Map<String, Any> {
        val effectiveMaxSwitchKey = maxSwitchKeyCode.coerceIn(
            AssistActions.MIN_SWITCH_KEY_CODE,
            AssistActions.MAX_SWITCH_KEY_CODE,
        )
        val out = LinkedHashMap<String, Any>()
        val rejectedSwitchSlots = HashSet<Int>(4)
        for ((key, value) in raw) {
            if (!isPortableKey(key)) continue
            val clean = sanitizeValue(key, value, effectiveMaxSwitchKey)
            if (clean != null) {
                out[key] = clean
            } else {
                switchSlotIndex(key)?.let(rejectedSwitchSlots::add)
            }
        }
        dropSwitchActionsForSlots(out, rejectedSwitchSlots)
        resolveSwitchKeyConflicts(out, raw.keys)
        if (LEGACY_BUTTONS_KEY in raw) {
            val targetCount = resolveLegacyButtonsTargetCount(out, raw)
            val targetKey = "buttons_$targetCount"
            if (targetKey !in out) {
                val legacyClean = (raw[LEGACY_BUTTONS_KEY] as? String)?.let {
                    sanitizeButtonActionList(it, maxSlots = targetCount)
                }
                if (legacyClean != null) {
                    out[targetKey] = legacyClean.value
                }
            }
        }
        return out
    }

    private fun switchSlotIndex(key: String): Int? =
        if (key in ASSIST_SWITCH_KEY_KEYS) key.removePrefix("assistKey_").toIntOrNull() else null

    /**
     * Drops `assistKeyAction_$slot` when the accompanying `assistKey_$slot` was explicitly
     * provided but rejected/dropped, so the action is never silently reassigned to the slot's
     * default key. Valid action-only entries (where `assistKey_$slot` was absent) are kept.
     */
    private fun dropSwitchActionsForSlots(
        settings: MutableMap<String, Any>,
        slots: Set<Int>,
    ): Int {
        var dropped = 0
        for (slot in slots) {
            if (settings.remove("assistKeyAction_$slot") != null) {
                dropped++
            }
        }
        return dropped
    }

    /**
     * Resolves duplicate external switch key assignments after filling missing slots with
     * [AssistActions.defaultSwitchKey] (e.g. slot 0 set to 139 conflicts with defaulted slot 1).
     * Explicit assignments conflicting with a defaulted slot or an earlier explicit slot are
     * dropped — along with their paired `assistKeyAction_$slot` so actions are never silently
     * moved to another key — until a conflict-free fixed point is reached.
     * Returns the number of dropped entries (keys plus paired actions).
     */
    private fun resolveSwitchKeyConflicts(
        settings: MutableMap<String, Any>,
        rawKeys: Collection<*>,
    ): Int {
        var dropped = 0
        val rawHasKey = BooleanArray(4) { slot -> "assistKey_$slot" in rawKeys }
        while (true) {
            var removedAny = false
            // 1. Any explicit key colliding with a missing slot's default must be dropped.
            // Only treat a slot as holding its default if it was NOT explicitly provided in rawKeys
            // (or was already dropped back to default in an earlier pass).
            for (slot in 0..3) {
                val key = "assistKey_$slot"
                val code = settings[key] as? Int ?: continue
                val collidesWithDefault = (0..3).any { other ->
                    other != slot && "assistKey_$other" !in settings &&
                        AssistActions.defaultSwitchKey(other) == code &&
                        (!rawHasKey[other] || "assistKey_$other" !in settings)
                }
                if (collidesWithDefault) {
                    settings.remove(key)
                    dropped++
                    if (settings.remove("assistKeyAction_$slot") != null) dropped++
                    removedAny = true
                }
            }
            if (removedAny) continue
            // 2. Among remaining explicit slots, earlier slot wins over duplicate later slot.
            val seen = HashSet<Int>(4)
            for (slot in 0..3) {
                val key = "assistKey_$slot"
                val code = settings[key] as? Int ?: continue
                if (!seen.add(code)) {
                    settings.remove(key)
                    dropped++
                    if (settings.remove("assistKeyAction_$slot") != null) dropped++
                    removedAny = true
                }
            }
            if (!removedAny) break
        }
        return dropped
    }

    internal fun isPortableKey(key: String): Boolean = key in PORTABLE_KEYS ||
        (key.startsWith("assistGesture_") && key.removePrefix("assistGesture_").length in 1..40)

    private fun resolveLegacyButtonsTargetCount(
        sanitized: Map<String, Any>,
        raw: Map<*, *>,
    ): Int {
        val fromSanitized = sanitized["buttonCount"] as? Int
        if (fromSanitized != null && fromSanitized in VALID_BUTTON_COUNTS) {
            return fromSanitized
        }
        val fromRaw = raw["buttonCount"]?.let { asExactInt(it) }
        if (fromRaw != null && fromRaw in VALID_BUTTON_COUNTS) {
            return fromRaw
        }
        return ButtonLayoutMode.SIXTEEN.count
    }

    private data class SanitizedValue(
        val value: Any,
        val wasLossyRepair: Boolean = false,
    )

    private data class SanitizedButtonList(
        val value: String,
        val wasLossyRepair: Boolean,
    )

    private fun sanitizeValue(
        key: String,
        raw: Any?,
        maxSwitchKeyCode: Int = AssistActions.MAX_SWITCH_KEY_CODE,
    ): Any? = sanitizeValueWithMetadata(key, raw, maxSwitchKeyCode)?.value

    private fun sanitizeValueWithMetadata(
        key: String,
        raw: Any?,
        maxSwitchKeyCode: Int = AssistActions.MAX_SWITCH_KEY_CODE,
    ): SanitizedValue? {
        if (raw == null) return null
        if (key in ASSIST_SWITCH_KEY_KEYS) {
            val code = asExactInt(raw) ?: return null
            return if (code in AssistActions.MIN_SWITCH_KEY_CODE..maxSwitchKeyCode) SanitizedValue(code) else null
        }
        if (key in ASSIST_STRING_KEYS || key.startsWith("assistGesture_")) {
            val action = (raw as? String)?.trim() ?: return null
            return if (AssistActions.isValidAction(action)) SanitizedValue(action) else null
        }
        if (key in BOOLEAN_KEYS) {
            return (raw as? Boolean)?.let { SanitizedValue(it) }
        }
        if (key in COLOR_INT_KEYS) {
            return asColorInt(raw)?.let { SanitizedValue(it) }
        }
        (CursorTuning.sliders[key] ?: twoFingerSliders[key])?.let { slider ->
            return asClampedInt(raw, slider.range)?.let(slider::normalize)?.let { SanitizedValue(it) }
        }
        BOUNDED_INT_KEYS[key]?.let { range ->
            return asClampedInt(raw, range)?.let { SanitizedValue(it) }
        }
        if (key == "sensitivity") {
            val f = asFiniteFloat(raw) ?: return null
            return SanitizedValue(f.coerceIn(SENSITIVITY_MIN, SENSITIVITY_MAX))
        }
        if (key == "themeMode") {
            val s = raw as? String ?: return null
            return if (s in VALID_THEME_MODE_IDS) SanitizedValue(s) else null
        }
        if (key == TwoFingerOrientation.KEY) {
            val id = raw as? String ?: return null
            return if (TwoFingerOrientation.entries.any { it.id == id }) SanitizedValue(id) else null
        }
        if (key == "ballSwipeTrackMode") {
            val s = raw as? String ?: return null
            return if (s in VALID_BALL_SWIPE_TRACK_MODE_IDS) SanitizedValue(s) else null
        }
        if (key == "ballLongSwipeMode") {
            val s = raw as? String ?: return null
            return if (s in VALID_BALL_LONG_SWIPE_MODE_IDS) SanitizedValue(s) else null
        }
        if (key == "ballRadialInteractionMode") {
            val s = raw as? String ?: return null
            return if (s in VALID_BALL_RADIAL_MODE_IDS) SanitizedValue(s) else null
        }
        if (key == "buttonCount") {
            val v = asExactInt(raw) ?: return null
            return if (v in VALID_BUTTON_COUNTS) SanitizedValue(v) else null
        }
        if (key in BALL_ACTION_KEYS) {
            val s = raw as? String ?: return null
            val action = PadAction.fromId(s) ?: return null
            val allowed = if (key == "ballActionLongPress" || key == "ballActionHeavyPress") {
                action == PadAction.MOVE_BALL || action in PadAction.BALL_ACTIONS
            } else {
                action in PadAction.BALL_ACTIONS
            }
            return if (allowed) SanitizedValue(action.id) else null
        }
        if (key in BALL_RADIAL_SLOT_KEYS) {
            val s = raw as? String ?: return null
            val action = PadAction.fromId(s) ?: return null
            return if (action in PadAction.RADIAL_SLOT_ACTIONS) SanitizedValue(action.id) else null
        }
        if (key in CUSTOM_LAYOUT_KEYS) {
            val s = raw as? String ?: return null
            return CustomLayoutConfig.decode(s)?.normalized()?.encode()?.let { SanitizedValue(it) }
        }
        PRESET_BUTTON_KEYS[key]?.let { count ->
            val s = raw as? String ?: return null
            val list = sanitizeButtonActionList(s, maxSlots = count) ?: return null
            return SanitizedValue(list.value, wasLossyRepair = list.wasLossyRepair)
        }
        if (key in CUSTOM_BUTTON_KEYS) {
            val s = raw as? String ?: return null
            val list = sanitizeButtonActionList(s, maxSlots = CUSTOM_EDGE_MAX_COUNT * 4) ?: return null
            return SanitizedValue(list.value, wasLossyRepair = list.wasLossyRepair)
        }
        return null
    }

    private fun sanitizeButtonActionList(raw: String, maxSlots: Int): SanitizedButtonList? {
        if (raw.isBlank() || maxSlots <= 0) return null
        val allTokens = raw.split(',')
        var lossyRepair = allTokens.size > maxSlots
        val tokens = if (allTokens.size > maxSlots) allTokens.take(maxSlots) else allTokens
        var anyValid = false
        val cleaned = tokens.map { token ->
            val action = PadAction.fromId(token.trim())
            if (action != null && action != PadAction.MOVE_BALL) {
                anyValid = true
                action.id
            } else {
                lossyRepair = true
                PadAction.NONE.id
            }
        }
        return if (anyValid) SanitizedButtonList(cleaned.joinToString(","), lossyRepair) else null
    }

    private fun asExactInt(raw: Any?): Int? = when (raw) {
        is Int -> raw
        is Long -> if (raw in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) raw.toInt() else null
        is Double -> if (raw.isFinite() && raw == truncate(raw) &&
            raw >= Int.MIN_VALUE.toDouble() && raw <= Int.MAX_VALUE.toDouble()
        ) {
            raw.toInt()
        } else {
            null
        }
        is Float -> if (raw.isFinite() && raw == truncate(raw) &&
            raw >= Int.MIN_VALUE.toFloat() && raw <= Int.MAX_VALUE.toFloat()
        ) {
            raw.toInt()
        } else {
            null
        }
        else -> null
    }

    private fun asColorInt(raw: Any?): Int? = when (raw) {
        is Int -> raw
        is Long -> if (raw in Int.MIN_VALUE.toLong()..0xFFFFFFFFL) raw.toInt() else null
        is Double -> if (raw.isFinite() && raw == truncate(raw) &&
            raw >= Int.MIN_VALUE.toDouble() && raw <= 0xFFFFFFFFL.toDouble()
        ) {
            raw.toLong().toInt()
        } else {
            null
        }
        else -> null
    }

    private fun asClampedInt(raw: Any?, range: IntRange): Int? = when (raw) {
        is Int -> raw.coerceIn(range.first, range.last)
        is Long -> raw.coerceIn(range.first.toLong(), range.last.toLong()).toInt()
        is Double -> if (raw.isFinite()) {
            raw.coerceIn(range.first.toDouble(), range.last.toDouble()).toInt()
        } else {
            null
        }
        is Float -> if (raw.isFinite()) {
            raw.coerceIn(range.first.toFloat(), range.last.toFloat()).toInt()
        } else {
            null
        }
        else -> null
    }

    private fun asFiniteFloat(raw: Any?): Float? = when (raw) {
        is Float -> raw.takeIf { it.isFinite() }
        is Double -> raw.toFloat().takeIf { it.isFinite() }
        is Int -> raw.toFloat()
        is Long -> raw.toFloat()
        else -> null
    }

    internal fun encodeJsonValue(value: Any?): String {
        val sb = StringBuilder()
        appendJsonValue(sb, value)
        return sb.toString()
    }

    internal fun parseJsonValue(json: String): Any? = JsonParser(json).parseRoot()

    private fun appendJsonValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Int -> sb.append(value)
            is Long -> sb.append(value)
            is Float -> {
                if (!value.isFinite()) sb.append("null") else sb.append(value)
            }
            is Double -> {
                if (!value.isFinite()) sb.append("null") else sb.append(value)
            }
            is String -> appendJsonString(sb, value)
            is List<*> -> {
                sb.append('[')
                value.forEachIndexed { idx, item ->
                    if (idx > 0) sb.append(',')
                    appendJsonValue(sb, item)
                }
                sb.append(']')
            }
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    appendJsonString(sb, k.toString())
                    sb.append(':')
                    appendJsonValue(sb, v)
                }
                sb.append('}')
            }
            else -> appendJsonString(sb, value.toString())
        }
    }

    private fun appendJsonString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append("\\u")
                    val hex = ch.code.toString(16).padStart(4, '0')
                    sb.append(hex)
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    internal class JsonParseException(message: String) : RuntimeException(message)

    private class JsonParser(private val src: String) {
        private var pos = 0
        private val len = src.length

        fun parseRoot(): Any? {
            skipWhitespace()
            if (pos >= len) throw JsonParseException("Empty JSON input")
            val value = parseValue(depth = 0)
            skipWhitespace()
            if (pos != len) {
                throw JsonParseException("Unexpected trailing character at index $pos")
            }
            return value
        }

        private fun parseValue(depth: Int): Any? {
            if (depth > MAX_JSON_DEPTH) {
                throw JsonParseException("JSON nesting exceeds max depth $MAX_JSON_DEPTH")
            }
            skipWhitespace()
            if (pos >= len) throw JsonParseException("Unexpected end of JSON at index $pos")
            return when (val ch = src[pos]) {
                '{' -> parseObject(depth + 1)
                '[' -> parseArray(depth + 1)
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw JsonParseException("Unexpected character '$ch' at index $pos")
            }
        }

        private fun parseObject(depth: Int): Map<String, Any?> {
            pos++ // consume '{'
            skipWhitespace()
            val map = LinkedHashMap<String, Any?>()
            if (pos < len && src[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (pos >= len || src[pos] != '"') {
                    throw JsonParseException("Expected object key string at index $pos")
                }
                val key = parseString()
                skipWhitespace()
                if (pos >= len || src[pos] != ':') {
                    throw JsonParseException("Expected ':' after object key at index $pos")
                }
                pos++ // consume ':'
                map[key] = parseValue(depth)
                skipWhitespace()
                if (pos >= len) throw JsonParseException("Unterminated object")
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw JsonParseException("Expected ',' or '}' in object at index $pos")
                }
            }
        }

        private fun parseArray(depth: Int): List<Any?> {
            pos++ // consume '['
            skipWhitespace()
            val list = ArrayList<Any?>()
            if (pos < len && src[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list += parseValue(depth)
                skipWhitespace()
                if (pos >= len) throw JsonParseException("Unterminated array")
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw JsonParseException("Expected ',' or ']' in array at index $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // consume opening '"'
            val sb = StringBuilder()
            while (pos < len) {
                val ch = src[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        if (pos >= len) throw JsonParseException("Unterminated escape sequence")
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > len) {
                                    throw JsonParseException("Incomplete \\u escape at index $pos")
                                }
                                val hex = src.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw JsonParseException("Invalid \\u escape '\\u$hex'")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw JsonParseException("Invalid escape '\\$esc' at index ${pos - 1}")
                        }
                    }
                    ch.code < 0x20 -> throw JsonParseException("Unescaped control character in string at index ${pos - 1}")
                    else -> sb.append(ch)
                }
            }
            throw JsonParseException("Unterminated string literal")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (pos < len && src[pos] == '-') pos++
            if (pos >= len) throw JsonParseException("Invalid number at index $start")
            if (src[pos] == '0') {
                pos++
                if (pos < len && src[pos] in '0'..'9') {
                    throw JsonParseException("Leading zero not allowed in JSON number at index $start")
                }
            } else if (src[pos] in '1'..'9') {
                while (pos < len && src[pos] in '0'..'9') pos++
            } else {
                throw JsonParseException("Invalid number at index $start")
            }

            var isFloat = false
            if (pos < len && src[pos] == '.') {
                isFloat = true
                pos++
                if (pos >= len || src[pos] !in '0'..'9') {
                    throw JsonParseException("Expected digit after decimal point at index $pos")
                }
                while (pos < len && src[pos] in '0'..'9') pos++
            }
            if (pos < len && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < len && (src[pos] == '+' || src[pos] == '-')) pos++
                if (pos >= len || src[pos] !in '0'..'9') {
                    throw JsonParseException("Expected digit in exponent at index $pos")
                }
                while (pos < len && src[pos] in '0'..'9') pos++
            }

            val token = src.substring(start, pos)
            return if (!isFloat) {
                token.toLongOrNull() ?: token.toDoubleOrNull()?.takeIf { it.isFinite() }
                    ?: throw JsonParseException("Numeric overflow: $token")
            } else {
                token.toDoubleOrNull()?.takeIf { it.isFinite() }
                    ?: throw JsonParseException("Invalid floating-point number: $token")
            }
        }

        private fun parseLiteral(expected: String, result: Any?): Any? {
            if (!src.startsWith(expected, pos)) {
                throw JsonParseException("Expected '$expected' at index $pos")
            }
            pos += expected.length
            return result
        }

        private fun skipWhitespace() {
            while (pos < len) {
                when (src[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }
    }
}
