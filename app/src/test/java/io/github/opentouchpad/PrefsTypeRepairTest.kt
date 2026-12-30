package io.github.opentouchpad

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrefsTypeRepairTest {
    @Test
    fun assistPreferenceKeysHaveStrictExpectedTypes() {
        assertEquals(PrefValueKind.BOOLEAN, expectedPrefValueKind("assist_dwell"))
        assertEquals(PrefValueKind.INT, expectedPrefValueKind("assistKey_2"))
        assertEquals(PrefValueKind.STRING, expectedPrefValueKind("assistKeyAction_2"))
        assertEquals(PrefValueKind.STRING, expectedPrefValueKind("assistGesture_home"))
        assertNull(expectedPrefValueKind("assistKeyAction_4"))
    }


    /**
     * Minimal Android-faithful SharedPreferences double that throws [ClassCastException]
     * whenever a stored key's runtime type does not match the typed getter.
     */
    private class StrictFakeSharedPreferences(
        initial: Map<String, Any> = emptyMap(),
    ) : SharedPreferences {
        private val map = LinkedHashMap<String, Any>(initial)
        var getAllCallCount: Int = 0
            private set

        override fun getAll(): MutableMap<String, *> {
            getAllCallCount++
            return LinkedHashMap(map)
        }

        override fun getString(key: String, defValue: String?): String? {
            if (!map.containsKey(key)) return defValue
            return map[key] as String
        }

        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? {
            if (!map.containsKey(key)) return defValues
            @Suppress("UNCHECKED_CAST")
            return map[key] as MutableSet<String>
        }

        override fun getInt(key: String, defValue: Int): Int {
            if (!map.containsKey(key)) return defValue
            return map[key] as Int
        }

        override fun getLong(key: String, defValue: Long): Long {
            if (!map.containsKey(key)) return defValue
            return map[key] as Long
        }

        override fun getFloat(key: String, defValue: Float): Float {
            if (!map.containsKey(key)) return defValue
            return map[key] as Float
        }

        override fun getBoolean(key: String, defValue: Boolean): Boolean {
            if (!map.containsKey(key)) return defValue
            return map[key] as Boolean
        }

        override fun contains(key: String): Boolean = map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private var clearRequested = false
            private val removals = mutableSetOf<String>()
            private val puts = LinkedHashMap<String, Any?>()

            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { puts[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = apply { puts[key] = values }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { puts[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { puts[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { puts[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { puts[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply {
                removals.add(key)
                puts.remove(key)
            }
            override fun clear(): SharedPreferences.Editor = apply {
                clearRequested = true
                removals.clear()
                puts.clear()
            }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearRequested) map.clear()
                for (k in removals) map.remove(k)
                for ((k, v) in puts) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        fun rawPut(key: String, value: Any) {
            map[key] = value
        }
    }

    @Test
    fun startupSanitizerRepairsOnlyCorruptKeysAndPreservesHealthyPreferences() {
        val fakeSp = StrictFakeSharedPreferences(
            mapOf(
                // Corrupt types that previously crashed MainActivity.onCreate & TouchpadService.onServiceConnected
                "themeMode" to 1,
                "darkCursorV053" to "true",
                "warmColorsV051" to 1,
                "uniformGridV044" to "yes",
                "compactLayoutV043" to 0L,
                "cursorColor" to "#141413",
                "sensitivity" to true,
                "panelWidthDp" to "320",
                "longPressMs" to 600f,
                "buttonCount" to "16",
                "buttons_16" to 12345,
                "customLayout" to true,
                "ballRadialSlot0" to 99,
                // Valid user keys that MUST survive untouched
                "cursorSize" to 42,
                "forceKeepAccessibility" to true,
                "uiAccentColor" to 0xFFD97757.toInt(),
                "scrollDistance" to 220,
                "buttons_8" to "movepanel,home,back,recents,click,longpress,scrollup,scrolldown",
                "unknownFutureKey" to 777L,
            ),
        )

        val prefs = Prefs(fakeSp)

        // Corrupt keys were removed or replaced by safe defaults without throwing ClassCastException
        assertEquals(ThemeMode.LIGHT, prefs.themeMode)
        assertEquals(1.4f, prefs.sensitivity, 0.0001f)
        assertEquals(DEFAULT_PANEL_WIDTH_DP, prefs.panelWidthDp)
        assertEquals(600, prefs.longPressMs)
        assertEquals(16, prefs.buttonCount)
        assertTrue(prefs.buttonPages().first().isNotEmpty())
        assertEquals(CUSTOM_DEFAULT_CONFIG, prefs.customLayout)
        assertEquals(BALL_RADIAL_DEFAULT_SLOTS[0], prefs.getBallRadialSlotAction(0))

        // Healthy keys and unknown keys remain intact (never cleared the whole preference file)
        assertEquals(42, prefs.cursorSizeDp)
        assertTrue(prefs.forceKeepAccessibility)
        assertEquals(0xFFD97757.toInt(), prefs.uiAccentColor)
        assertEquals(220, prefs.scrollDistanceDp)
        assertEquals(777L, fakeSp.getLong("unknownFutureKey", -1L))
        assertFalse(fakeSp.contains("themeMode"))
        assertFalse(fakeSp.contains("sensitivity"))
        assertFalse(fakeSp.contains("buttons_16"))
    }

    @Test
    fun runtimeSafeGettersRecoverIfKeyCorruptsAfterInitialization() {
        val fakeSp = StrictFakeSharedPreferences()
        val prefs = Prefs(fakeSp)

        fakeSp.rawPut("themeMode", 99)
        fakeSp.rawPut("cursorSize", "huge")
        fakeSp.rawPut("haptics", 1)
        fakeSp.rawPut("sensitivity", "fast")
        fakeSp.rawPut("pendingZombieRebindRecoveryMs", "invalid")
        fakeSp.rawPut("buttons_16", 42)
        fakeSp.rawPut("assist_dwell", "yes")
        fakeSp.rawPut("assistDwellDelay", "slow")

        assertEquals(ThemeMode.LIGHT, prefs.themeMode)
        assertEquals(CURSOR_DEFAULT_DP, prefs.cursorSizeDp)
        assertTrue(prefs.haptics)
        assertEquals(1.4f, prefs.sensitivity, 0.0001f)
        assertEquals(0L, prefs.pendingZombieRebindRecoveryMs)
        assertEquals(16, prefs.buttonsFor(16).size)
        assertFalse(prefs.featureEnabled("dwell"))
        assertEquals(1200, prefs.dwellDelayMs)

        // Only the corrupt keys were removed
        assertFalse(fakeSp.contains("themeMode"))
        assertFalse(fakeSp.contains("cursorSize"))
        assertFalse(fakeSp.contains("haptics"))
        assertFalse(fakeSp.contains("sensitivity"))
        assertFalse(fakeSp.contains("pendingZombieRebindRecoveryMs"))
        assertFalse(fakeSp.contains("buttons_16"))
        assertFalse(fakeSp.contains("assist_dwell"))
        assertFalse(fakeSp.contains("assistDwellDelay"))
    }

    @Test
    fun everyPortableBackupKeyHasExplicitExpectedPrefValueKind() {
        for (key in ConfigBackupCodec.PORTABLE_KEYS) {
            assertNotNull(
                "Portable backup key '$key' must be declared in PrefsTypeSanitizer",
                expectedPrefValueKind(key),
            )
        }
        assertEquals(PrefValueKind.INT, expectedPrefValueKind("ballRadialSlotCount"))
        assertEquals(PrefValueKind.STRING, expectedPrefValueKind("ballRadialSlot0"))
        assertEquals(PrefValueKind.STRING, expectedPrefValueKind("buttons_p2_16"))
        assertEquals(PrefValueKind.STRING, expectedPrefValueKind("buttonsCustom_p1"))
        assertEquals(PrefValueKind.STRING, expectedPrefValueKind("customLayout_p2"))
        // Unknown dynamic-looking future keys must NOT be matched or dropped
        assertEquals(null, expectedPrefValueKind("buttons_futureFlag"))
        assertEquals(null, expectedPrefValueKind("buttonsCustom_future"))
        assertEquals(null, expectedPrefValueKind("ballRadialSlot0Color"))
        assertEquals(null, expectedPrefValueKind("customLayout_p99"))
    }

    @Test
    fun corruptMigrationFlagsMarkCompletedWithoutReRunningHistoricalMigrations() {
        val fakeSp = StrictFakeSharedPreferences(
            mapOf(
                // Only migration flags are type-corrupted; all user layout & color prefs are healthy
                "compactLayoutV043" to "done",
                "uniformGridV044" to 1,
                "warmColorsV051" to "yes",
                "darkCursorV053" to 1L,
                "panelWidthDp" to 300,
                "controlHeightDp" to 280,
                "extraHeightDp" to 44,
                "buttonSpacing" to 10,
                "cursorColor" to 0xFFFFFFFF.toInt(),
            ),
        )

        val prefs = Prefs(fakeSp)

        // All migration flags are repaired to true without re-running destructive historical migrations
        assertTrue(fakeSp.getBoolean("compactLayoutV043", false))
        assertTrue(fakeSp.getBoolean("uniformGridV044", false))
        assertTrue(fakeSp.getBoolean("warmColorsV051", false))
        assertTrue(fakeSp.getBoolean("darkCursorV053", false))

        // Healthy user settings must stay 100% untouched
        assertEquals(300, prefs.panelWidthDp)
        assertEquals(280, prefs.controlHeightDp)
        assertEquals(44, prefs.extraHeightDp)
        assertEquals(10, prefs.buttonSpacingDp)
        assertEquals(0xFFFFFFFF.toInt(), prefs.cursorColor)
    }

    @Test
    fun startupTypeRepairScansSharedPreferencesOncePerInstance() {
        val fakeSp = StrictFakeSharedPreferences(mapOf("themeMode" to 1, "cursorSize" to 40))
        Prefs(fakeSp)
        assertEquals(1, fakeSp.getAllCallCount)
        Prefs(fakeSp)
        Prefs(fakeSp)
        assertEquals("Subsequent Prefs(sp) wrappers must not rescan sp.all", 1, fakeSp.getAllCallCount)
    }
}
