package io.github.opentouchpad

import android.content.SharedPreferences

/** Public accessibility-assist settings shared by UI and service layers. */
interface AssistSettings {
    fun featureEnabled(key: String): Boolean
    fun setFeatureEnabled(key: String, enabled: Boolean)
    var dwellDelayMs: Int
    fun switchKey(slot: Int): Int
    fun setSwitchKey(slot: Int, code: Int)
    fun switchAction(slot: Int): String
    fun setSwitchAction(slot: Int, action: String)
    fun gestureAction(name: String): String?
    fun setGestureAction(name: String, action: String)
    var gestureTwoFingerEntryEnabled: Boolean
    fun clearGestureAction(name: String)
}

/** Grouped store for accessibility assist feature toggles, snap tuning, dwell, switches, and gestures. */
internal class AssistPrefsStore(private val sp: SharedPreferences) : AssistSettings {
    override fun featureEnabled(key: String): Boolean = sp.safeGetBoolean("assist_$key", false)

    override fun setFeatureEnabled(key: String, enabled: Boolean) {
        sp.edit().putBoolean("assist_$key", enabled).apply()
    }

    var assistSnapStrength: Int
        get() = sp.safeGetInt(AssistSnapConfig.KEY_STRENGTH, AssistSnapConfig.DEFAULT_STRENGTH)
            .coerceIn(AssistSnapConfig.MIN_STRENGTH, AssistSnapConfig.MAX_STRENGTH)
        set(value) = sp.edit()
            .putInt(AssistSnapConfig.KEY_STRENGTH, value.coerceIn(AssistSnapConfig.MIN_STRENGTH, AssistSnapConfig.MAX_STRENGTH))
            .apply()

    var assistSnapBrake: Int
        get() = sp.safeGetInt(AssistSnapConfig.KEY_BRAKE, AssistSnapConfig.DEFAULT_BRAKE)
            .coerceIn(AssistSnapConfig.MIN_BRAKE, AssistSnapConfig.MAX_BRAKE)
        set(value) = sp.edit()
            .putInt(AssistSnapConfig.KEY_BRAKE, value.coerceIn(AssistSnapConfig.MIN_BRAKE, AssistSnapConfig.MAX_BRAKE))
            .apply()

    var assistSnapRadiusDp: Int
        get() = sp.safeGetInt(AssistSnapConfig.KEY_RADIUS, AssistSnapConfig.DEFAULT_RADIUS_DP)
            .coerceIn(AssistSnapConfig.MIN_RADIUS_DP, AssistSnapConfig.MAX_RADIUS_DP)
        set(value) = sp.edit()
            .putInt(AssistSnapConfig.KEY_RADIUS, value.coerceIn(AssistSnapConfig.MIN_RADIUS_DP, AssistSnapConfig.MAX_RADIUS_DP))
            .apply()

    var assistSnapHighlight: Boolean
        get() = sp.safeGetBoolean(AssistSnapConfig.KEY_SHOW_HIGHLIGHT, AssistSnapConfig.DEFAULT_SHOW_HIGHLIGHT)
        set(value) = sp.edit().putBoolean(AssistSnapConfig.KEY_SHOW_HIGHLIGHT, value).apply()

    override var dwellDelayMs: Int
        get() = sp.safeGetInt("assistDwellDelay", 1200).coerceIn(500, 4000)
        set(value) = sp.edit().putInt("assistDwellDelay", value.coerceIn(500, 4000)).apply()

    override fun switchKey(slot: Int): Int {
        val safeSlot = slot.coerceIn(0, 3)
        val defaultCode = AssistActions.defaultSwitchKey(safeSlot)
        return sp.safeGetInt("assistKey_$safeSlot", defaultCode)
            .takeIf(AssistActions::isValidSwitchKeyCode)
            ?: defaultCode
    }

    override fun setSwitchKey(slot: Int, code: Int) {
        if (!AssistActions.isValidSwitchKeyCode(code)) return
        sp.edit().putInt("assistKey_${slot.coerceIn(0, 3)}", code).apply()
    }

    override fun switchAction(slot: Int): String {
        val safeSlot = slot.coerceIn(0, 3)
        return sp.safeGetString("assistKeyAction_$safeSlot", null)
            ?.trim()
            ?.takeIf(AssistActions::isValidAction)
            ?: AssistActions.defaultSwitchAction(safeSlot)
    }

    override fun setSwitchAction(slot: Int, action: String) {
        val normalized = action.trim()
        if (!AssistActions.isValidAction(normalized)) return
        sp.edit().putString("assistKeyAction_${slot.coerceIn(0, 3)}", normalized).apply()
    }

    fun findDuplicateSwitchSlot(slot: Int, code: Int): Int? {
        val safeSlot = slot.coerceIn(0, 3)
        return (0..3).firstOrNull { other -> other != safeSlot && switchKey(other) == code }
    }

    fun setSwitchBinding(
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

    override fun gestureAction(name: String): String? =
        sp.safeGetString("assistGesture_$name", null)?.trim()?.takeIf(AssistActions::isValidAction)

    override fun setGestureAction(name: String, action: String) {
        val normalized = action.trim()
        if (AssistActions.isValidAction(normalized)) {
            sp.edit().putString("assistGesture_$name", normalized).apply()
        } else {
            clearGestureAction(name)
        }
    }

    override var gestureTwoFingerEntryEnabled: Boolean
        get() = sp.safeGetBoolean("assist_gesture_two_finger", false)
        set(value) = sp.edit().putBoolean("assist_gesture_two_finger", value).apply()

    override fun clearGestureAction(name: String) {
        sp.edit().remove("assistGesture_$name").apply()
    }
}
