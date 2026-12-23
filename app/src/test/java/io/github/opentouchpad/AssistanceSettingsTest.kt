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
        prefs.assistSnapStrength = 0
        assertEquals(0, prefs.assistSnapStrength)
        prefs.assistSnapStrength = 100
        assertEquals(100, prefs.assistSnapStrength)
        prefs.assistSnapStrength = 140
        assertEquals(100, prefs.assistSnapStrength)
        prefs.assistSnapStrength = -25
        assertEquals(0, prefs.assistSnapStrength)
        prefs.assistSnapStrength = 85
        assertEquals(85, prefs.exportPortableSnapshot()[AssistSnapConfig.KEY])
        assertEquals(
            mapOf(AssistSnapConfig.KEY to 75),
            ConfigBackupCodec.sanitizeEntries(mapOf(AssistSnapConfig.KEY to 75)),
        )
        assertEquals(
            mapOf(AssistSnapConfig.KEY to 100),
            ConfigBackupCodec.sanitizeEntries(mapOf(AssistSnapConfig.KEY to 250)),
        )
        assertTrue(ConfigBackupCodec.sanitizeEntries(mapOf(AssistSnapConfig.KEY to "invalid")).isEmpty())
        assertEquals(PrefValueKind.INT, expectedPrefValueKind(AssistSnapConfig.KEY))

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
