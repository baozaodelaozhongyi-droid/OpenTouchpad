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
    fun manualSnapSettingsCannotOverrideAutomaticAimingAfterUpgradeOrRestore() {
        val retired = mapOf(
            "assistSnapPrediction" to false, "assistSnapStrength" to 0, "assistSnapBrake" to 0,
            "assistSnapRadiusDp" to 0, "assistSnapClickRadiusDp" to 20, "assistSnapCaptureRadiusDp" to 10,
        )
        val active = mapOf(
            "assist_snap" to true, "assistSnapHighlight" to false,
            "assist_tremor" to true, "assistTremorStrength" to 80,
        )
        val old = retired + active
        val prefs = Prefs(StrictFakeSharedPreferences(old))
        assertTrue(prefs.featureEnabled("snap"))
        assertFalse(prefs.assistSnapHighlight)
        assertEquals(80, prefs.tremorStrengthPercent)
        assertEquals(active, ConfigBackupCodec.sanitizeEntries(old))
        assertTrue(prefs.applyPortableSnapshot(old))
        val exported = prefs.exportPortableSnapshot()
        for (key in retired.keys) {
            assertFalse(key in exported)
            assertNull(expectedPrefValueKind(key))
        }
        for ((key, value) in active) assertEquals(value, exported[key])
    }

    @Test
    fun defaultsMappingsBoundsAndPortableReplacement() {
        val storage = StrictFakeSharedPreferences()
        val prefs = Prefs(storage)
        for (key in listOf("snap", "tremor", "dwell", "relay", "gyro", "voice", "switch", "adaptive", "advanced_haptics", "gestures", "talkback", "recovery")) {
            assertFalse(prefs.featureEnabled(key))
            prefs.setFeatureEnabled(key, true)
            assertTrue(prefs.featureEnabled(key))
        }
        assertTrue(prefs.assistSnapHighlight)
        prefs.assistSnapHighlight = false
        assertFalse(prefs.assistSnapHighlight)
        assertEquals(false, prefs.exportPortableSnapshot()[AssistSnapConfig.KEY_SHOW_HIGHLIGHT])
        assertTrue(ConfigBackupCodec.sanitizeEntries(mapOf(AssistSnapConfig.KEY_SHOW_HIGHLIGHT to 1)).isEmpty())
        assertEquals(PrefValueKind.BOOLEAN, expectedPrefValueKind(AssistSnapConfig.KEY_SHOW_HIGHLIGHT))

        assertFalse(prefs.gestureTwoFingerEntryEnabled)
        prefs.gestureTwoFingerEntryEnabled = true
        assertTrue(prefs.gestureTwoFingerEntryEnabled)
        assertEquals(1200, prefs.dwellDelayMs)
        for ((input, expected) in listOf(-1 to 500, 2500 to 2500, 99999 to 4000)) {
            prefs.dwellDelayMs = input
            assertEquals(expected, prefs.dwellDelayMs)
        }
        assertEquals(60, prefs.tremorStrengthPercent)
        for ((input, expected) in listOf(-10 to 20, 44 to 40, 46 to 50, 999 to 100)) {
            prefs.tremorStrengthPercent = input
            assertEquals(expected, prefs.tremorStrengthPercent)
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
        assertEquals("home", prefs.gestureAction(gesture))
        prefs.setGestureAction(gesture, "click")
        val portable = prefs.exportPortableSnapshot()
        assertEquals("click", portable["assistGesture_$gesture"])
        prefs.clearGestureAction(gesture)
        assertEquals("home", prefs.gestureAction(gesture))
        assertTrue(prefs.applyPortableSnapshot(portable))
        assertEquals("click", prefs.gestureAction(gesture))
        assertTrue(prefs.applyPortableSnapshot(mapOf("assist_dwell" to false)))
        assertFalse(storage.contains("assistGesture_$gesture"))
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
