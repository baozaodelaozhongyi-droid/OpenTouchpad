package io.github.opentouchpad

import android.content.SharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PrefsModulesTest {

    @Before
    fun setUp() {
        LiveIntPreviewStore.clearAll()
    }

    @After
    fun tearDown() {
        LiveIntPreviewStore.clearAll()
    }

    @Test
    fun migrationMergesLegacySnapRadiiAndCleansRetiredKeys() {
        val spBoth = StrictFakeSharedPreferences(
            mapOf(
                "assist_smoothing" to true,
                "assistSnapCenter" to false,
                "assistSnapCaptureRadiusDp" to 9,
                "assistSnapClickRadiusDp" to 18,
            ),
        )
        val prefsBoth = Prefs(spBoth)
        assertFalse(spBoth.contains("assist_smoothing"))
        assertFalse(spBoth.contains("assistSnapCenter"))
        assertFalse(spBoth.contains("assistSnapCaptureRadiusDp"))
        assertFalse(spBoth.contains("assistSnapClickRadiusDp"))
        assertEquals(18, prefsBoth.assistSnapRadiusDp)

        val spCapOnly = StrictFakeSharedPreferences(mapOf("assistSnapCaptureRadiusDp" to 99))
        assertEquals(AssistSnapConfig.MAX_RADIUS_DP, Prefs(spCapOnly).assistSnapRadiusDp)

        val spClickOnly = StrictFakeSharedPreferences(mapOf("assistSnapClickRadiusDp" to -4))
        assertEquals(AssistSnapConfig.MIN_RADIUS_DP, Prefs(spClickOnly).assistSnapRadiusDp)

        val spExplicitRadius = StrictFakeSharedPreferences(
            mapOf(
                AssistSnapConfig.KEY_RADIUS to 6,
                "assistSnapCaptureRadiusDp" to 20,
                "assistSnapClickRadiusDp" to 22,
            ),
        )
        assertEquals(6, Prefs(spExplicitRadius).assistSnapRadiusDp)
        assertFalse(spExplicitRadius.contains("assistSnapCaptureRadiusDp"))
        assertFalse(spExplicitRadius.contains("assistSnapClickRadiusDp"))
    }

    @Test
    fun migrationSurvivesThrowingGetAllDuringStartupRepair() {
        val backing = StrictFakeSharedPreferences()
        val throwingSp = object : SharedPreferences by backing {
            override fun getAll(): MutableMap<String, *> {
                throw IllegalStateException("corrupt xml")
            }
        }
        val prefs = Prefs(throwingSp)
        assertEquals(ThemeMode.LIGHT, prefs.themeMode)
        assertTrue(backing.getBoolean("darkCursorV053", false))
    }

    @Test
    fun liveIntPreviewStoreHandlesClearAndEmptyFastPaths() {
        val sp = StrictFakeSharedPreferences(mapOf("k1" to 10, "k2" to 20))
        // Empty clear fast paths do nothing safely
        LiveIntPreviewStore.clear("k1")
        LiveIntPreviewStore.clearAll()
        assertEquals(10, LiveIntPreviewStore.get(sp, "k1", 0))

        LiveIntPreviewStore.set("k1", 99)
        LiveIntPreviewStore.set("k2", 88)
        assertEquals(99, LiveIntPreviewStore.get(sp, "k1", 0))
        assertEquals(88, LiveIntPreviewStore.get(sp, "k2", 0))

        // Clearing one key keeps remaining overrides active
        LiveIntPreviewStore.clear("k1")
        assertEquals(10, LiveIntPreviewStore.get(sp, "k1", 0))
        assertEquals(88, LiveIntPreviewStore.get(sp, "k2", 0))

        // put clears override and persists value
        LiveIntPreviewStore.put(sp, "k2", 55)
        assertEquals(55, LiveIntPreviewStore.get(sp, "k2", 0))
        assertEquals(55, sp.getInt("k2", -1))

        // Re-clearing after last key is already gone hits fast path
        LiveIntPreviewStore.clear("k2")
        LiveIntPreviewStore.clearAll()
    }

    @Test
    fun assistPrefsStoreValidatesSnapDwellSwitchesAndGestures() {
        val sp = StrictFakeSharedPreferences()
        val store = AssistPrefsStore(sp)

        assertFalse(store.featureEnabled("snap"))
        store.setFeatureEnabled("snap", true)
        assertTrue(store.featureEnabled("snap"))

        store.assistSnapStrength = 250
        assertEquals(AssistSnapConfig.MAX_STRENGTH, store.assistSnapStrength)
        store.assistSnapStrength = -5
        assertEquals(AssistSnapConfig.MIN_STRENGTH, store.assistSnapStrength)
        store.assistSnapBrake = 999
        assertEquals(AssistSnapConfig.MAX_BRAKE, store.assistSnapBrake)
        store.assistSnapRadiusDp = 999
        assertEquals(AssistSnapConfig.MAX_RADIUS_DP, store.assistSnapRadiusDp)
        store.assistSnapHighlight = false
        assertFalse(store.assistSnapHighlight)

        store.dwellDelayMs = 100
        assertEquals(500, store.dwellDelayMs)
        store.dwellDelayMs = 9999
        assertEquals(4000, store.dwellDelayMs)

        // Switch keys & actions validation
        val defaultKey0 = AssistActions.defaultSwitchKey(0)
        assertEquals(defaultKey0, store.switchKey(0))
        assertEquals(AssistActions.defaultSwitchAction(0), store.switchAction(0))
        store.setSwitchKey(0, 0) // invalid, ignored
        assertEquals(defaultKey0, store.switchKey(0))
        store.setSwitchKey(0, 88)
        assertEquals(88, store.switchKey(0))
        store.setSwitchAction(0, "not_a_real_action") // invalid, ignored
        assertEquals(AssistActions.defaultSwitchAction(0), store.switchAction(0))
        store.setSwitchAction(0, "  home  ")
        assertEquals("home", store.switchAction(0))

        // Corrupt out-of-range stored switch key / invalid action fall back to defaults
        sp.rawPut("assistKey_1", -9)
        sp.rawPut("assistKeyAction_1", "bogus")
        assertEquals(AssistActions.defaultSwitchKey(1), store.switchKey(1))
        assertEquals(AssistActions.defaultSwitchAction(1), store.switchAction(1))

        // setSwitchBinding results
        assertEquals(SwitchBindingSaveResult.INVALID_KEY, store.setSwitchBinding(1, 0, "back"))
        assertEquals(SwitchBindingSaveResult.INVALID_KEY, store.setSwitchBinding(1, 200, "back", maxKeyCode = 150))
        assertEquals(SwitchBindingSaveResult.INVALID_ACTION, store.setSwitchBinding(1, 90, "invalid"))
        assertEquals(SwitchBindingSaveResult.DUPLICATE_KEY, store.setSwitchBinding(1, 88, "back"))
        assertEquals(0, store.findDuplicateSwitchSlot(1, 88))
        assertNull(store.findDuplicateSwitchSlot(0, 88))
        assertEquals(SwitchBindingSaveResult.SAVED, store.setSwitchBinding(1, 90, " back "))
        assertEquals(90, store.switchKey(1))
        assertEquals("back", store.switchAction(1))

        // Gesture actions & two-finger entry toggle
        assertNull(store.gestureAction("circle"))
        store.setGestureAction("circle", "  recents ")
        assertEquals("recents", store.gestureAction("circle"))
        store.setGestureAction("circle", "bogus") // clears invalid action
        assertNull(store.gestureAction("circle"))
        store.setGestureAction("circle", "click")
        store.clearGestureAction("circle")
        assertNull(store.gestureAction("circle"))
        store.gestureTwoFingerEntryEnabled = true
        assertTrue(store.gestureTwoFingerEntryEnabled)
    }

    @Test
    fun overlayPositionStoreHandlesLandscapeFallbackAndNonFiniteFractions() {
        val sp = StrictFakeSharedPreferences()
        val store = OverlayPositionStore(sp)

        // Legacy pixel fallback when no orientation-specific keys exist
        store.padX = 120
        store.padY = 240
        assertEquals(120, store.getPadX(false))
        assertEquals(120, store.getPadX(true))
        assertEquals(240, store.getPadY(false))
        assertEquals(240, store.getPadY(true))

        // Landscape-specific pixel blocks portrait fraction fallback
        store.setPadPosition(landscape = false, x = 0, y = 0, screenW = 1080, screenH = 2400, panelW = 300, panelH = 300)
        store.setPadX(landscape = true, v = 1600)
        store.setPadY(landscape = true, v = 500)
        val resolvedLand = store.resolvePadPosition(landscape = true, panelW = 300, panelH = 300, screenW = 2400, screenH = 1080)
        assertEquals(PanelPosition(1600, 500), resolvedLand)

        // NaN stored fraction falls back cleanly to pixel coordinate
        sp.rawPut("padXFrac_portrait", Float.NaN)
        val resolvedPort = store.resolvePadPosition(landscape = false, panelW = 300, panelH = 300, screenW = 1080, screenH = 2400)
        assertNotNull(resolvedPort)
        assertEquals(0, resolvedPort!!.x)

        // Ball legacy pixel fallback + negative coordinate returns null
        store.resetPositions()
        assertNull(store.resolveBallPosition(landscape = false, ballSize = 180, screenW = 1080, screenH = 2400))
        store.setBallX(landscape = false, v = 100)
        assertNull(store.resolveBallPosition(landscape = false, ballSize = 180, screenW = 1080, screenH = 2400))
        store.setBallY(landscape = false, v = 200)
        assertEquals(PanelPosition(100, 200), store.resolveBallPosition(landscape = false, ballSize = 180, screenW = 1080, screenH = 2400))
    }

    @Test
    fun prefsAssistForwardersAndSnapshotStoreStayInSync() {
        val sp = StrictFakeSharedPreferences()
        val prefs = Prefs(sp)

        prefs.assistSnapStrength = 75
        prefs.assistSnapBrake = 50
        prefs.assistSnapRadiusDp = 14
        prefs.assistSnapHighlight = false
        assertEquals(75, prefs.assistSnapStrength)
        assertEquals(50, prefs.assistSnapBrake)
        assertEquals(14, prefs.assistSnapRadiusDp)
        assertFalse(prefs.assistSnapHighlight)

        assertEquals(SwitchBindingSaveResult.SAVED, prefs.setSwitchBinding(2, 101, "click"))
        assertEquals(2, prefs.findDuplicateSwitchSlot(3, 101))

        prefs.previewBallRadialOpacityPercent(999)
        assertEquals(BALL_RADIAL_OPACITY_MAX_PERCENT, prefs.ballRadialOpacityPercent)
        prefs.resetBallRadialMenu()
        assertEquals(BALL_RADIAL_OPACITY_DEFAULT_PERCENT, prefs.ballRadialOpacityPercent)

        // Portable snapshot preserves mixed types cleanly
        val snapshot = prefs.exportPortableSnapshot()
        assertEquals(75, snapshot[AssistSnapConfig.KEY_STRENGTH])
        assertEquals(false, snapshot[AssistSnapConfig.KEY_SHOW_HIGHLIGHT])
    }
}
