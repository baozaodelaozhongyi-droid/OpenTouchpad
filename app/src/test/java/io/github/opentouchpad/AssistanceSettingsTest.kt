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
        assertEquals(AssistSnapConfig.DEFAULT_CAPTURE_RADIUS_DP, prefs.assistSnapCaptureRadiusDp)
        assertEquals(AssistSnapConfig.DEFAULT_CLICK_RADIUS_DP, prefs.assistSnapClickRadiusDp)
        assertFalse(prefs.assistSnapCenter)
        assertTrue(prefs.assistSnapHighlight)

        prefs.assistSnapCenter = true
        assertTrue(prefs.assistSnapCenter)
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

        prefs.assistSnapCaptureRadiusDp = 99
        assertEquals(24, prefs.assistSnapCaptureRadiusDp)
        prefs.assistSnapCaptureRadiusDp = -5
        assertEquals(0, prefs.assistSnapCaptureRadiusDp)
        prefs.assistSnapCaptureRadiusDp = 18

        prefs.assistSnapClickRadiusDp = 99
        assertEquals(24, prefs.assistSnapClickRadiusDp)
        prefs.assistSnapClickRadiusDp = -5
        assertEquals(0, prefs.assistSnapClickRadiusDp)
        prefs.assistSnapClickRadiusDp = 15

        val exported = prefs.exportPortableSnapshot()
        assertEquals(85, exported[AssistSnapConfig.KEY_STRENGTH])
        assertEquals(65, exported[AssistSnapConfig.KEY_BRAKE])
        assertEquals(18, exported[AssistSnapConfig.KEY_CAPTURE_RADIUS])
        assertEquals(15, exported[AssistSnapConfig.KEY_CLICK_RADIUS])
        assertEquals(true, exported[AssistSnapConfig.KEY_SNAP_CENTER])
        assertEquals(false, exported[AssistSnapConfig.KEY_SHOW_HIGHLIGHT])

        assertEquals(
            mapOf(
                AssistSnapConfig.KEY_STRENGTH to 75,
                AssistSnapConfig.KEY_BRAKE to 80,
                AssistSnapConfig.KEY_CAPTURE_RADIUS to 24,
                AssistSnapConfig.KEY_CLICK_RADIUS to 0,
                AssistSnapConfig.KEY_SNAP_CENTER to true,
                AssistSnapConfig.KEY_SHOW_HIGHLIGHT to false,
            ),
            ConfigBackupCodec.sanitizeEntries(
                mapOf(
                    AssistSnapConfig.KEY_STRENGTH to 75,
                    AssistSnapConfig.KEY_BRAKE to 120,
                    AssistSnapConfig.KEY_CAPTURE_RADIUS to 40,
                    AssistSnapConfig.KEY_CLICK_RADIUS to -4,
                    AssistSnapConfig.KEY_SNAP_CENTER to true,
                    AssistSnapConfig.KEY_SHOW_HIGHLIGHT to false,
                ),
            ),
        )
        assertTrue(ConfigBackupCodec.sanitizeEntries(mapOf(AssistSnapConfig.KEY_STRENGTH to "invalid")).isEmpty())
        assertTrue(ConfigBackupCodec.sanitizeEntries(mapOf(AssistSnapConfig.KEY_SNAP_CENTER to "yes")).isEmpty())
        assertTrue(ConfigBackupCodec.sanitizeEntries(mapOf(AssistSnapConfig.KEY_SHOW_HIGHLIGHT to 1)).isEmpty())
        for (key in listOf(
            AssistSnapConfig.KEY_STRENGTH,
            AssistSnapConfig.KEY_BRAKE,
            AssistSnapConfig.KEY_CAPTURE_RADIUS,
            AssistSnapConfig.KEY_CLICK_RADIUS,
        )) {
            assertEquals(PrefValueKind.INT, expectedPrefValueKind(key))
        }
        assertEquals(PrefValueKind.BOOLEAN, expectedPrefValueKind(AssistSnapConfig.KEY_SNAP_CENTER))
        assertEquals(PrefValueKind.BOOLEAN, expectedPrefValueKind(AssistSnapConfig.KEY_SHOW_HIGHLIGHT))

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
    fun retiredAssistSmoothingKeyIsCleanedUpAndExcludedFromBackups() {
        val storage = StrictFakeSharedPreferences(mapOf("assist_smoothing" to true, "assist_snap" to true))
        val prefs = Prefs(storage)
        assertFalse(storage.contains("assist_smoothing"))
        assertFalse(prefs.featureEnabled("smoothing"))
        assertTrue(prefs.featureEnabled("snap"))
        assertFalse("assist_smoothing" in ConfigBackupCodec.PORTABLE_KEYS)
        assertNull(expectedPrefValueKind("assist_smoothing"))
        assertEquals(
            mapOf("assist_snap" to true),
            ConfigBackupCodec.sanitizeEntries(mapOf("assist_smoothing" to true, "assist_snap" to true)),
        )
    }
}
