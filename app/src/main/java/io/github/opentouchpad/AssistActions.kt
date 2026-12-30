package io.github.opentouchpad

/**
 * Pure-Kotlin assist action catalog, switch key bounds, and import-risk review
 * shared by UI pickers, [Prefs], and [ConfigBackupCodec] with zero Android imports.
 */
internal object AssistActions {
    const val MIN_SWITCH_KEY_CODE = 1
    // Covers Android KeyEvent codes through Android 15/16+ (including F13..F24) without Android imports.
    const val MAX_SWITCH_KEY_CODE = 512
    val SWITCH_KEY_CODE_RANGE: IntRange = MIN_SWITCH_KEY_CODE..MAX_SWITCH_KEY_CODE

    /** Selectable assist actions in the exact display order shown in picker dialogs. */
    val SELECTABLE_ACTIONS: List<String> = listOf(
        "click", "longpress", "back", "home", "recents",
        "scrollup", "scrolldown", "focus_next", "dwell_toggle", "camera", "wechat",
    )

    val DEFAULT_SWITCH_ACTIONS: List<String> = listOf("click", "focus_next", "scrolldown", "dwell_toggle")
    private val SELECTABLE_ACTION_SET: Set<String> = SELECTABLE_ACTIONS.toSet()

    fun defaultSwitchKey(slot: Int): Int = 138 + slot.coerceIn(0, 3)
    fun defaultSwitchAction(slot: Int): String = DEFAULT_SWITCH_ACTIONS[slot.coerceIn(0, 3)]
    fun isValidAction(action: String): Boolean = action in SELECTABLE_ACTION_SET
    fun isValidSwitchKeyCode(code: Int): Boolean = code in SWITCH_KEY_CODE_RANGE
}

internal enum class SwitchBindingSaveResult { SAVED, INVALID_KEY, INVALID_ACTION, DUPLICATE_KEY }

internal fun isLayoutOrButtonSettingKey(key: String): Boolean =
    key == "buttonCount" ||
        key == "buttonPageCount" ||
        key == "buttonPageAutoReturn" ||
        key == "customLayoutEnabled" ||
        key == "panelPositionLocked" ||
        key == "customLayout" ||
        key.startsWith("customLayout_p") ||
        key.startsWith("buttons_") ||
        key.startsWith("buttonsCustom_p")

internal data class ConfigImportReview(
    val baseConfirmation: ConfigImportConfirmation,
    val enablesOfflineVoice: Boolean,
    val reboundExistingGestures: List<String>,
    val clearedGestureBindings: List<String> = emptyList(),
    val clearedLayoutKeys: List<String> = emptyList(),
) {
    val requiresConfirmation: Boolean
        get() = baseConfirmation != ConfigImportConfirmation.NONE ||
            enablesOfflineVoice ||
            reboundExistingGestures.isNotEmpty() ||
            clearedGestureBindings.isNotEmpty() ||
            clearedLayoutKeys.isNotEmpty()
}

internal fun reviewConfigImport(
    result: ConfigImportResult.Success,
    currentVoiceEnabled: Boolean,
    existingGestureNames: Collection<String>,
    currentGestureAction: (String) -> String?,
    currentPortableSettings: Map<String, Any> = emptyMap(),
): ConfigImportReview {
    val gestureNames = LinkedHashSet<String>()
    for (name in existingGestureNames) gestureNames += name
    for ((key, value) in currentPortableSettings) {
        if (key.startsWith("assistGesture_") && value is String && AssistActions.isValidAction(value.trim())) {
            gestureNames += key.removePrefix("assistGesture_")
        }
    }
    val sortedNames = gestureNames.sorted()
    val rebound = sortedNames.filter { name ->
        val imported = (result.settings["assistGesture_$name"] as? String)?.trim()?.takeIf(AssistActions::isValidAction)
        imported != null && imported != currentGestureAction(name)
    }
    val clearedGestures = sortedNames.filter { name ->
        val key = "assistGesture_$name"
        val hadValidBinding = currentGestureAction(name) != null ||
            (currentPortableSettings[key] as? String)?.trim()?.let(AssistActions::isValidAction) == true
        hadValidBinding && key !in result.settings
    }
    val clearedLayouts = currentPortableSettings.keys
        .filter { key -> isLayoutOrButtonSettingKey(key) && key !in result.settings }
        .sorted()
    return ConfigImportReview(
        baseConfirmation = result.confirmationKind,
        enablesOfflineVoice = !currentVoiceEnabled && result.settings["assist_voice"] == true,
        reboundExistingGestures = rebound,
        clearedGestureBindings = clearedGestures,
        clearedLayoutKeys = clearedLayouts,
    )
}
