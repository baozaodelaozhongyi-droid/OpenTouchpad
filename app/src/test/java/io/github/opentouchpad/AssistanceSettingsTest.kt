package io.github.opentouchpad

import java.util.Properties
import org.junit.Assert.*
import org.junit.Test

class AssistanceSettingsTest {
    private val zh = Properties().apply {
        requireNotNull(AssistanceSettingsTest::class.java.getResourceAsStream("/assist-zh.properties"))
            .bufferedReader(Charsets.UTF_8).use { load(it) }
    }

    @Test
    fun defaultsMappingsBoundsAndPortableReplacement() {
        val storage = StrictFakeSharedPreferences()
        val prefs = Prefs(storage)
        for (key in listOf("snap", "dwell", "relay", "gyro", "voice", "switch", "adaptive", "advanced_haptics", "gestures", "talkback", "recovery")) {
            assertFalse(prefs.featureEnabled(key))
            prefs.setFeatureEnabled(key, true)
            assertTrue(prefs.featureEnabled(key))
        }
        assertEquals(AssistSnapConfig.DEFAULT_STRENGTH, prefs.assistSnapStrength)
        assertEquals(AssistSnapConfig.DEFAULT_BRAKE, prefs.assistSnapBrake)
        assertEquals(AssistSnapConfig.DEFAULT_RADIUS_DP, prefs.assistSnapRadiusDp)
        assertTrue(prefs.assistSnapHighlight)

        prefs.assistSnapHighlight = false
        assertFalse(prefs.assistSnapHighlight)

        prefs.assistSnapStrength = 140
        assertEquals(100, prefs.assistSnapStrength)
        prefs.assistSnapStrength = -25
        assertEquals(0, prefs.assistSnapStrength)
        prefs.assistSnapStrength = 85

        prefs.assistSnapBrake = 120
        assertEquals(80, prefs.assistSnapBrake)
        prefs.assistSnapBrake = -10
        assertEquals(0, prefs.assistSnapBrake)
        prefs.assistSnapBrake = 65

        prefs.assistSnapRadiusDp = 99
        assertEquals(24, prefs.assistSnapRadiusDp)
        prefs.assistSnapRadiusDp = -5
        assertEquals(0, prefs.assistSnapRadiusDp)
        prefs.assistSnapRadiusDp = 18

        val exported = prefs.exportPortableSnapshot()
        assertEquals(85, exported[AssistSnapConfig.KEY_STRENGTH])
        assertEquals(65, exported[AssistSnapConfig.KEY_BRAKE])
        assertEquals(18, exported[AssistSnapConfig.KEY_RADIUS])
        assertEquals(false, exported[AssistSnapConfig.KEY_SHOW_HIGHLIGHT])

        assertEquals(
            mapOf(
                AssistSnapConfig.KEY_STRENGTH to 75,
                AssistSnapConfig.KEY_BRAKE to 80,
                AssistSnapConfig.KEY_RADIUS to 24,
                AssistSnapConfig.KEY_SHOW_HIGHLIGHT to false,
            ),
            ConfigBackupCodec.sanitizeEntries(
                mapOf(
                    AssistSnapConfig.KEY_STRENGTH to 75,
                    AssistSnapConfig.KEY_BRAKE to 120,
                    AssistSnapConfig.KEY_RADIUS to 40,
                    AssistSnapConfig.KEY_SHOW_HIGHLIGHT to false,
                ),
            ),
        )
        assertTrue(ConfigBackupCodec.sanitizeEntries(mapOf(AssistSnapConfig.KEY_STRENGTH to "invalid")).isEmpty())
        assertTrue(ConfigBackupCodec.sanitizeEntries(mapOf(AssistSnapConfig.KEY_SHOW_HIGHLIGHT to 1)).isEmpty())
        for (key in listOf(
            AssistSnapConfig.KEY_STRENGTH,
            AssistSnapConfig.KEY_BRAKE,
            AssistSnapConfig.KEY_RADIUS,
        )) {
            assertEquals(PrefValueKind.INT, expectedPrefValueKind(key))
        }
        assertEquals(PrefValueKind.BOOLEAN, expectedPrefValueKind(AssistSnapConfig.KEY_SHOW_HIGHLIGHT))

        // Legacy split capture/click radius preferences migrate cleanly into unified assistSnapRadiusDp.
        val legacyBoth = StrictFakeSharedPreferences().apply {
            edit().putInt("assistSnapCaptureRadiusDp", 18).putInt("assistSnapClickRadiusDp", 14).apply()
        }
        assertEquals(18, Prefs(legacyBoth).assistSnapRadiusDp)
        assertFalse(legacyBoth.contains("assistSnapCaptureRadiusDp"))
        assertFalse(legacyBoth.contains("assistSnapClickRadiusDp"))

        val legacyClickOnly = StrictFakeSharedPreferences().apply {
            edit().putInt("assistSnapClickRadiusDp", 20).apply()
        }
        assertEquals(20, Prefs(legacyClickOnly).assistSnapRadiusDp)
        assertFalse(legacyClickOnly.contains("assistSnapClickRadiusDp"))

        val legacyCaptureOnly = StrictFakeSharedPreferences().apply {
            edit().putInt("assistSnapCaptureRadiusDp", 16).apply()
        }
        assertEquals(16, Prefs(legacyCaptureOnly).assistSnapRadiusDp)
        assertFalse(legacyCaptureOnly.contains("assistSnapCaptureRadiusDp"))

        val legacyWithNew = StrictFakeSharedPreferences().apply {
            edit()
                .putInt(AssistSnapConfig.KEY_RADIUS, 9)
                .putInt("assistSnapCaptureRadiusDp", 22)
                .apply()
        }
        assertEquals(9, Prefs(legacyWithNew).assistSnapRadiusDp)
        assertFalse(legacyWithNew.contains("assistSnapCaptureRadiusDp"))

        assertFalse(prefs.gestureTwoFingerEntryEnabled)
        prefs.gestureTwoFingerEntryEnabled = true
        assertTrue(prefs.gestureTwoFingerEntryEnabled)
        assertEquals(1200, prefs.dwellDelayMs)
        for ((input, expected) in listOf(-1 to 500, 2500 to 2500, 99999 to 4000)) {
            prefs.dwellDelayMs = input
            assertEquals(expected, prefs.dwellDelayMs)
        }
        val defaults = listOf("click", "focus_next", "scrolldown", "dwell_toggle")
        for (slot in 0..3) {
            assertEquals(138 + slot, prefs.switchKey(slot))
            assertEquals(defaults[slot], prefs.switchAction(slot))
            prefs.setSwitchKey(slot, slot + 300)
            prefs.setSwitchAction(slot, "back")
            assertEquals(slot + 300, prefs.switchKey(slot))
            assertEquals("back", prefs.switchAction(slot))
        }
        assertEquals("back", prefs.switchAction(-1))
        assertEquals("back", prefs.switchAction(999))
        val gesture = requireNotNull(zh.getProperty("gesture"))
        assertNull(prefs.gestureAction(gesture))
        prefs.setGestureAction(gesture, "click")
        val portable = prefs.exportPortableSnapshot()
        assertEquals("click", portable["assistGesture_$gesture"])
        prefs.clearGestureAction(gesture)
        assertNull(prefs.gestureAction(gesture))
        assertTrue(prefs.applyPortableSnapshot(portable))
        assertEquals("click", prefs.gestureAction(gesture))
        assertTrue(prefs.applyPortableSnapshot(mapOf("assist_dwell" to false)))
        assertFalse(storage.contains("assistGesture_$gesture"))
        assertNull(prefs.gestureAction(gesture))
    }

    @Test
    fun gestureBindingsRequireExplicitValidActionAcrossResetAndJsonImport() {
        val storage = StrictFakeSharedPreferences()
        val prefs = Prefs(storage)
        val homeGesture = "shape-home"
        val clickGesture = "shape-click"

        assertNull(prefs.gestureAction(homeGesture))

        // Explicit bindings (including Home and non-PadAction assist actions) are valid.
        for (action in listOf("home", "click", "focus_next", "dwell_toggle", "camera", "wechat")) {
            prefs.setGestureAction(homeGesture, action)
            assertEquals(action, prefs.gestureAction(homeGesture))
        }
        prefs.setGestureAction(homeGesture, " home ")
        assertEquals("home", prefs.gestureAction(homeGesture))
        prefs.setGestureAction(clickGesture, "click")
        assertEquals("click", prefs.gestureAction(clickGesture))

        // Invalid or NONE bindings clear/resolve to null instead of falling back to home.
        for (invalid in listOf("", "   ", "none", "unknown_action")) {
            prefs.setGestureAction(clickGesture, invalid)
            assertNull(prefs.gestureAction(clickGesture))
            assertFalse(storage.contains("assistGesture_$clickGesture"))
        }
        storage.edit()
            .putString("assistGesture_corrupt_none", "none")
            .putString("assistGesture_corrupt_unknown", "not_real")
            .putString("assistGesture_corrupt_blank", "   ")
            .apply()
        assertNull(prefs.gestureAction("corrupt_none"))
        assertNull(prefs.gestureAction("corrupt_unknown"))
        assertNull(prefs.gestureAction("corrupt_blank"))

        // Export with explicit home binding round-trips cleanly.
        prefs.setGestureAction(homeGesture, "home")
        prefs.setGestureAction(clickGesture, "click")
        val exportedJson = ConfigBackupCodec.encode(prefs.exportPortableSnapshot(), "test")
        val decodedFull = ConfigBackupCodec.decode(exportedJson) as ConfigImportResult.Success
        assertEquals("home", decodedFull.settings["assistGesture_$homeGesture"])
        assertEquals("click", decodedFull.settings["assistGesture_$clickGesture"])

        // resetAll clears bindings and never defaults back to home.
        prefs.resetAll()
        assertNull(prefs.gestureAction(homeGesture))
        assertNull(prefs.gestureAction(clickGesture))

        // Re-importing the full JSON restores explicit home and click bindings.
        assertTrue(prefs.applyPortableSnapshot(decodedFull.settings))
        assertEquals("home", prefs.gestureAction(homeGesture))
        assertEquals("click", prefs.gestureAction(clickGesture))

        // Importing a JSON snapshot without assistGesture_* entries leaves bindings null (not home).
        val partialJson = ConfigBackupCodec.encode(mapOf("assist_gestures" to true), "test")
        val decodedPartial = ConfigBackupCodec.decode(partialJson) as ConfigImportResult.Success
        assertTrue(prefs.applyPortableSnapshot(decodedPartial.settings))
        assertTrue(prefs.featureEnabled("gestures"))
        assertNull(prefs.gestureAction(homeGesture))
        assertNull(prefs.gestureAction(clickGesture))
    }

    @Test
    fun voicePhrasesNormalizePunctuationCaseAndChinese() {
        val actions = arrayOf("back", "home", "click")
        val home = requireNotNull(zh.getProperty("home"))
        val click = requireNotNull(zh.getProperty("click"))
        val phrases = arrayOf("go back|back", "home|$home", "click|$click")
        assertEquals("back", VoiceCommands.action("Go, BACK!", actions, phrases))
        assertEquals("home", VoiceCommands.action("$home。", actions, phrases))
        assertEquals("click", VoiceCommands.action(click, actions, phrases))
        assertNull(VoiceCommands.action("!", actions, phrases))
        assertNull(VoiceCommands.action("unknown", actions, phrases))
        assertNull(VoiceCommands.action("click", emptyArray(), phrases))
    }

    @Test
    fun retiredAssistKeysAreCleanedUpAndExcludedFromBackups() {
        val storage = StrictFakeSharedPreferences(
            mapOf("assist_smoothing" to true, "assistSnapCenter" to true, "assist_snap" to true),
        )
        val prefs = Prefs(storage)
        assertFalse(storage.contains("assist_smoothing"))
        assertFalse(storage.contains("assistSnapCenter"))
        assertFalse(prefs.featureEnabled("smoothing"))
        assertTrue(prefs.featureEnabled("snap"))
        assertFalse("assist_smoothing" in ConfigBackupCodec.PORTABLE_KEYS)
        assertFalse("assistSnapCenter" in ConfigBackupCodec.PORTABLE_KEYS)
        assertNull(expectedPrefValueKind("assist_smoothing"))
        assertNull(expectedPrefValueKind("assistSnapCenter"))
        assertEquals(
            mapOf("assist_snap" to true),
            ConfigBackupCodec.sanitizeEntries(
                mapOf("assist_smoothing" to true, "assistSnapCenter" to true, "assist_snap" to true),
            ),
        )
    }
}
