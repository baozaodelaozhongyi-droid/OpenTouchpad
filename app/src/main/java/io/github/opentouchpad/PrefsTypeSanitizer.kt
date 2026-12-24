package io.github.opentouchpad

/**
 * Pure-Kotlin SharedPreferences key type schema used on startup to repair individual
 * corrupt-type entries (e.g. from backup restoration or disk corruption) without wiping
 * valid user settings or throwing [ClassCastException] in MainActivity / TouchpadService.
 */
internal enum class PrefValueKind {
    BOOLEAN,
    INT,
    LONG,
    FLOAT,
    STRING,
}

internal val MIGRATION_FLAG_KEYS: Set<String> = setOf(
    "darkCursorV053",
    "warmColorsV051",
    "uniformGridV044",
    "compactLayoutV043",
)

private val EXACT_PREF_KEY_KINDS: Map<String, PrefValueKind> = buildMap {
    fun putAll(kind: PrefValueKind, vararg keys: String) {
        for (key in keys) put(key, kind)
    }

    // One-time migration flags
    for (flagKey in MIGRATION_FLAG_KEYS) {
        put(flagKey, PrefValueKind.BOOLEAN)
    }

    // Appearance, cursor, touchpad, behavior, keep-alive, and button toggles
    putAll(
        PrefValueKind.BOOLEAN,
        "assist_snap", "assist_dwell", "assist_relay", "assist_gyro",
        "assist_voice", "assist_switch", "assist_adaptive", "assist_advanced_haptics",
        "assist_gestures", "assist_talkback", "assist_recovery",
        "assist_gesture_two_finger",
        AssistSnapConfig.KEY_SNAP_CENTER,
        AssistSnapConfig.KEY_SHOW_HIGHLIGHT,
        "dynamicColor",
        "pointerAccelEnabled",
        CursorTuning.DRAG_ONLY_KEY,
        "touchRingEnabled",
        "hideFloatingBall",
        "minimized",
        "autoHideLandscape",
        "minimizeOnKeyboard",
        "excludeFromRecents",
        "keepAliveNotification",
        "forceKeepAccessibility",
        "minimizedByKeyboard",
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
        "longPressButtonToCustomize",
        "realtimeTwoFinger",
        "realtimeSingleSwipe",
        "padDragLockGestureEnabled",
        "haptics",
        "edgeHaptics",
        "pressFeedback",
        "customLayoutEnabled",
        "buttonPageAutoReturn",
        "panelPositionLocked",
    )

    // Integer settings: colors, sizes, opacities, positions, durations, counts
    putAll(
        PrefValueKind.INT,
        "assistDwellDelay", "assistKey_0", "assistKey_1", "assistKey_2", "assistKey_3",
        "uiAccentColor",
        "settingsBgScrimPercent",
        "touchpadBgFocusXPercent",
        "touchpadBgFocusYPercent",
        "pointerAccelMinPercent",
        "pointerAccelMaxPercent",
        "pointerAccelThresholdDpPerSec",
        "cursorSize",
        "cursorOpacity",
        "dragHandSize",
        "dragHandOpacity",
        "cursorColor",
        "touchRingColor",
        "touchpadColor",
        "padHeight",
        "padWidthPercent",
        "panelWidthDp",
        "controlHeightDp",
        "extraHeightDp",
        "opacity",
        "touchpadOpacity",
        "floatingBallSize",
        "floatingBallColor",
        "floatingBallOpacity",
        "padX",
        "padY",
        "padX_portrait",
        "padX_landscape",
        "padY_portrait",
        "padY_landscape",
        "ballX",
        "ballY",
        "ballX_portrait",
        "ballX_landscape",
        "ballY_portrait",
        "ballY_landscape",
        "ballSwipeCardinalSectorDeg",
        "ballHeavyPressMs",
        "ballLongSwipeHoldMs",
        "ballLongSwipeDistanceDp",
        "ballLongSwipeHoldMsUp",
        "ballLongSwipeHoldMsDown",
        "ballLongSwipeHoldMsLeft",
        "ballLongSwipeHoldMsRight",
        "ballLongSwipeHoldMsUpLeft",
        "ballLongSwipeHoldMsUpRight",
        "ballLongSwipeHoldMsDownLeft",
        "ballLongSwipeHoldMsDownRight",
        "ballLongSwipeDistanceDpUp",
        "ballLongSwipeDistanceDpDown",
        "ballLongSwipeDistanceDpLeft",
        "ballLongSwipeDistanceDpRight",
        "ballLongSwipeDistanceDpUpLeft",
        "ballLongSwipeDistanceDpUpRight",
        "ballLongSwipeDistanceDpDownLeft",
        "ballLongSwipeDistanceDpDownRight",
        "ballLongSwipeRepeatIntervalMs",
        "ballLongPressMs",
        "ballRadialRadiusDp",
        "ballRadialColor",
        "ballRadialOpacity",
        "ballRadialSlotCount",
        "buttonCount",
        "buttonPageCount",
        "buttonRadius",
        "buttonSpacing",
        "buttonCustomizeHoldMs",
        "pinchDurationMs",
        "pinchGapMs",
        "longPressMs",
        "cursorHoldMs",
        "dragLockHoldMs",
        "padDragLockExtraHoldMs",
        "dragLockTimeoutMs",
        "padEdgeDeadZone",
        "scrollDistance",
        AssistSnapConfig.KEY_STRENGTH,
        AssistSnapConfig.KEY_BRAKE,
        AssistSnapConfig.KEY_CAPTURE_RADIUS,
        AssistSnapConfig.KEY_CLICK_RADIUS,
    )
    for (sliderKey in CursorTuning.sliders.keys + twoFingerSliders.keys) {
        put(sliderKey, PrefValueKind.INT)
    }

    // Long timestamps
    put("pendingZombieRebindRecoveryMs", PrefValueKind.LONG)

    // Float settings: sensitivity & normalized positions
    putAll(
        PrefValueKind.FLOAT,
        "sensitivity",
        "padXFrac_portrait",
        "padXFrac_landscape",
        "padYFrac_portrait",
        "padYFrac_landscape",
        "ballXFrac_portrait",
        "ballXFrac_landscape",
        "ballYFrac_portrait",
        "ballYFrac_landscape",
    )

    // String settings: theme, modes, actions, layouts, legacy buttons
    putAll(
        PrefValueKind.STRING,
        "themeMode",
        TwoFingerOrientation.KEY,
        "ballSwipeTrackMode",
        "ballLongSwipeMode",
        "ballRadialInteractionMode",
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
        "customLayout",
        "buttons",
    )
    // Dynamic string keys with exact schema bounds (never match arbitrary unknown future keys)
    for (mode in ButtonLayoutMode.entries) {
        put("buttons_${mode.count}", PrefValueKind.STRING)
        for (page in 1 until BUTTON_PAGE_MAX) {
            put("buttons_p${page}_${mode.count}", PrefValueKind.STRING)
        }
    }
    for (page in 0 until BUTTON_PAGE_MAX) {
        put("buttonsCustom_p$page", PrefValueKind.STRING)
        if (page > 0) {
            put("customLayout_p$page", PrefValueKind.STRING)
        }
    }
    for (slot in 0 until BALL_RADIAL_SLOT_MAX) {
        put("ballRadialSlot$slot", PrefValueKind.STRING)
    }
}

internal fun expectedPrefValueKind(key: String): PrefValueKind? = EXACT_PREF_KEY_KINDS[key]
    ?: when {
        key.matches(Regex("assistKeyAction_[0-3]")) || key.startsWith("assistGesture_") -> PrefValueKind.STRING
        else -> null
    }

private fun matchesPrefValueKind(value: Any?, expected: PrefValueKind): Boolean = when (expected) {
    PrefValueKind.BOOLEAN -> value is Boolean
    PrefValueKind.INT -> value is Int
    PrefValueKind.LONG -> value is Long
    PrefValueKind.FLOAT -> value is Float
    PrefValueKind.STRING -> value is String
}

/**
 * Inspects a SharedPreferences snapshot and returns only those known keys whose stored runtime
 * type mismatches the expected getter type. Unknown keys and correctly typed keys are left alone.
 */
internal fun findCorruptPreferenceKeys(allEntries: Map<String, *>): List<String> {
    var corrupt: MutableList<String>? = null
    for ((key, value) in allEntries) {
        val expected = expectedPrefValueKind(key) ?: continue
        if (!matchesPrefValueKind(value, expected)) {
            if (corrupt == null) corrupt = ArrayList(4)
            corrupt.add(key)
        }
    }
    return corrupt ?: emptyList()
}
