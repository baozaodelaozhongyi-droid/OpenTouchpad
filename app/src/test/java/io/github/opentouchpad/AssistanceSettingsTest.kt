package io.github.opentouchpad

import org.junit.Assert.*
import org.junit.Test

class AssistanceSettingsTest {
    @Test
    fun defaultsMappingsBoundsAndPortableReplacement() {
        val storage = StrictFakeSharedPreferences()
        val prefs = Prefs(storage)
        for (key in listOf("snap", "smoothing", "dwell", "relay", "gyro", "voice", "switch", "adaptive", "advanced_haptics", "gestures", "talkback", "recovery")) {
            assertFalse(prefs.featureEnabled(key))
            prefs.setFeatureEnabled(key, true)
            assertTrue(prefs.featureEnabled(key))
        }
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
        assertEquals("home", prefs.gestureAction("画圆"))
        prefs.setGestureAction("画圆", "click")
        val portable = prefs.exportPortableSnapshot()
        assertEquals("click", portable["assistGesture_画圆"])
        prefs.clearGestureAction("画圆")
        assertEquals("home", prefs.gestureAction("画圆"))
        assertTrue(prefs.applyPortableSnapshot(portable))
        assertEquals("click", prefs.gestureAction("画圆"))
        assertTrue(prefs.applyPortableSnapshot(mapOf("assist_dwell" to false)))
        assertFalse(storage.contains("assistGesture_画圆"))
    }

    @Test
    fun voicePhrasesNormalizePunctuationCaseAndChinese() {
        val actions = arrayOf("back", "home", "click")
        val phrases = arrayOf("go back|back", "home|回到主页", "click|点击")
        assertEquals("back", VoiceCommands.action("Go, BACK!", actions, phrases))
        assertEquals("home", VoiceCommands.action("回到主页。", actions, phrases))
        assertEquals("click", VoiceCommands.action("点击", actions, phrases))
        assertNull(VoiceCommands.action("!", actions, phrases))
        assertNull(VoiceCommands.action("unknown", actions, phrases))
        assertNull(VoiceCommands.action("click", emptyArray(), phrases))
    }
}
