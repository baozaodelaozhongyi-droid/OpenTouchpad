package io.github.opentouchpad

import android.content.SharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PrefsAndButtonPageStoreTest {

    @Before
    fun setUp() {
        Prefs.clearAllLivePreviews()
    }

    @After
    fun tearDown() {
        Prefs.clearAllLivePreviews()
    }

    @Test
    fun singleFingerUpgradeKeepsOnlyTheMasterSwitch() {
        val master = "realtimeSingleSwipe"
        val retired = "realtimeSinglePress"
        for (enabled in listOf(false, true)) {
            for (child in listOf(null, false, true)) {
                val legacy = mutableMapOf<String, Any>(master to enabled, "realtimeTwoFinger" to !enabled)
                if (child != null) legacy[retired] = child
                val sp = StrictFakeSharedPreferences(legacy)
                val prefs = Prefs(sp)
                assertEquals(enabled, prefs.realtimeSingleSwipe)
                assertEquals(!enabled, prefs.realtimeTwoFinger)
                assertFalse(sp.contains(retired))
                assertFalse(prefs.exportPortableSnapshot().containsKey(retired))
                prefs.realtimeSingleSwipe = !enabled
                assertEquals(!enabled, Prefs(sp).realtimeSingleSwipe)
                assertTrue(prefs.applyPortableSnapshot(legacy))
                assertEquals(enabled, prefs.realtimeSingleSwipe)
                assertFalse(sp.contains(retired))
            }
        }
        assertFalse(Prefs(StrictFakeSharedPreferences(mapOf(retired to true))).realtimeSingleSwipe)
    }

    @Test
    fun liveFiveBackupImportsBothSwitchesAsOneRegardlessOfOrder() {
        for (enabled in listOf(true, false)) {
            val child = """"realtimeSinglePress":${!enabled}"""
            val master = """"realtimeSingleSwipe":$enabled"""
            for (entries in listOf("$child,$master", "$master,$child")) {
                val json = """{"format":"opentouchpad-config","schemaVersion":1,"settings":{$entries}}"""
                val result = ConfigBackupCodec.decode(json) as ConfigImportResult.Success
                assertEquals(mapOf("realtimeSingleSwipe" to enabled), result.settings)
                assertEquals(ConfigImportConfirmation.NONE, result.confirmationKind)
            }
        }
    }

    @Test
    fun historicalMigrationsTransformLegacyValuesOnceAndStayIdempotent() {
        val sp = StrictFakeSharedPreferences(
            mapOf(
                "panelWidthDp" to 380,
                "controlHeightDp" to 300,
                "extraHeightDp" to 60,
                "buttonSpacing" to 9,
                "cursorColor" to 0xFFFFFFFF.toInt(),
            ),
        )

        val prefs = Prefs(sp)

        assertTrue(sp.getBoolean("compactLayoutV043", false))
        assertTrue(sp.getBoolean("uniformGridV044", false))
        assertTrue(sp.getBoolean("warmColorsV051", false))
        assertTrue(sp.getBoolean("darkCursorV053", false))

        // v0.4.3: 380 * 0.8 = 304; v0.4.4: 304 * 0.85 = 258 (clamped to [PANEL_MIN_WIDTH_DP, DEFAULT_PANEL_WIDTH_DP])
        val expectedWidth = ((380 * 0.8f).toInt().coerceAtLeast(PANEL_MIN_WIDTH_DP) * 0.85f)
            .toInt()
            .coerceIn(PANEL_MIN_WIDTH_DP, DEFAULT_PANEL_WIDTH_DP)
        assertEquals(expectedWidth, prefs.panelWidthDp)
        assertEquals((300 * 0.8f).toInt().coerceAtLeast(CONTROL_MIN_SIZE_DP), prefs.controlHeightDp)
        assertEquals(0, prefs.extraHeightDp)
        assertEquals(DEFAULT_BUTTON_SPACING_DP, prefs.buttonSpacingDp)
        // 0xFFFFFFFF -> v0.5.1 maps to 0xFFFAF9F5 -> v0.5.3 migrates to warm dark 0xFF141413
        assertEquals(0xFF141413.toInt(), prefs.cursorColor)

        // Mutating values after migration and constructing a new Prefs instance must NOT re-run migrations
        prefs.panelWidthDp = 340
        prefs.extraHeightDp = 42
        prefs.buttonSpacingDp = 8
        prefs.cursorColor = 0xFFFFFFFF.toInt()

        val reopened = Prefs(sp)
        assertEquals(340, reopened.panelWidthDp)
        assertEquals(42, reopened.extraHeightDp)
        assertEquals(8, reopened.buttonSpacingDp)
        assertEquals(0xFFFFFFFF.toInt(), reopened.cursorColor)
    }

    @Test
    fun warmColorsMigrationMapsAllLegacyHighSaturationColors() {
        val cases = listOf(
            0xFF000000.toInt() to 0xFF141413.toInt(),
            0xFFFFEB3B.toInt() to 0xFFD4A27F.toInt(),
            0xFF00E5FF.toInt() to 0xFF6A9BCC.toInt(),
            0xFFFF4081.toInt() to 0xFFD97757.toInt(),
            0xFF76FF03.toInt() to 0xFF7A9A5B.toInt(),
            0xFF123456.toInt() to 0xFF123456.toInt(), // custom color preserved
        )
        for ((oldColor, expected) in cases) {
            val sp = StrictFakeSharedPreferences(mapOf("cursorColor" to oldColor))
            val prefs = Prefs(sp)
            assertEquals("old=0x${Integer.toHexString(oldColor)}", expected, prefs.cursorColor)
        }
    }

    @Test
    fun livePreviewOverridesReadBeforeDiskAndClearOnCommitOrReset() {
        val sp = StrictFakeSharedPreferences()
        val prefs = Prefs(sp)

        prefs.previewPanelWidthDp(333)
        prefs.previewExtraHeightDp(48)
        prefs.previewTouchpadBgFocusXPercent(150)
        prefs.previewTouchpadBgFocusYPercent(-20)
        prefs.previewOpacityPercent(10)
        prefs.previewTouchpadOpacityPercent(120)
        prefs.previewButtonSpacingDp(7)
        prefs.previewFloatingBallSizeDp(84)
        prefs.previewFloatingBallOpacityPercent(55)
        prefs.previewBallRadialOpacityPercent(5)
        prefs.previewCursorSizeDp(44)
        prefs.previewCursorOpacityPercent(60)
        prefs.previewDragHandSizeDp(999)
        prefs.previewDragHandOpacityPercent(-5)

        assertEquals(333, prefs.panelWidthDp)
        assertEquals(48, prefs.extraHeightDp)
        assertEquals(100, prefs.touchpadBgFocusXPercent)
        assertEquals(0, prefs.touchpadBgFocusYPercent)
        assertEquals(BUTTON_OPACITY_MIN_PERCENT, prefs.opacityPercent)
        assertEquals(TOUCHPAD_OPACITY_MAX_PERCENT, prefs.touchpadOpacityPercent)
        assertEquals(7, prefs.buttonSpacingDp)
        assertEquals(84, prefs.floatingBallSizeDp)
        assertEquals(55, prefs.floatingBallOpacityPercent)
        assertEquals(BALL_RADIAL_OPACITY_MIN_PERCENT, prefs.ballRadialOpacityPercent)
        assertEquals(44, prefs.cursorSizeDp)
        assertEquals(60, prefs.cursorOpacityPercent)
        assertEquals(DRAG_HAND_MAX_DP, prefs.dragHandSizeDp)
        assertEquals(DRAG_HAND_OPACITY_MIN_PERCENT, prefs.dragHandOpacityPercent)

        // Persisting a field clears its live preview override and writes to SP
        prefs.panelWidthDp = 290
        assertEquals(290, prefs.panelWidthDp)
        assertEquals(290, sp.getInt("panelWidthDp", -1))

        prefs.setPanelSize(widthDp = 310, widthPercent = 88, extraHeightDp = 24)
        assertEquals(310, prefs.panelWidthDp)
        assertEquals(88, prefs.padWidthPercent)
        assertEquals(24, prefs.extraHeightDp)

        // Clearing all live previews falls back to disk defaults
        Prefs.clearAllLivePreviews()
        assertEquals(50, prefs.touchpadBgFocusXPercent)
        assertEquals(75, prefs.opacityPercent)
    }

    @Test
    fun firstEditOfLinkedCursorAndOpacityPreservesIndependentSiblingDefaults() {
        val sp = StrictFakeSharedPreferences(
            mapOf(
                "cursorSize" to 38,
                "cursorOpacity" to 85,
                "opacity" to 65,
            ),
        )
        val prefs = Prefs(sp)

        // Before independent keys exist, dragHand & touchpadOpacity inherit legacy sibling values
        assertEquals(38, prefs.dragHandSizeDp)
        assertEquals(85, prefs.dragHandOpacityPercent)
        assertEquals(65, prefs.touchpadOpacityPercent)

        // Updating parent key snapshots previous value into sibling key on first edit
        prefs.cursorSizeDp = 24
        assertEquals(24, prefs.cursorSizeDp)
        assertEquals(38, prefs.dragHandSizeDp)

        prefs.cursorOpacityPercent = 40
        assertEquals(40, prefs.cursorOpacityPercent)
        assertEquals(85, prefs.dragHandOpacityPercent)

        prefs.opacityPercent = 95
        assertEquals(95, prefs.opacityPercent)
        assertEquals(65, prefs.touchpadOpacityPercent)

        // Subsequent edits do not overwrite already-decoupled sibling values
        prefs.dragHandSizeDp = 64
        prefs.cursorSizeDp = 50
        assertEquals(64, prefs.dragHandSizeDp)

        prefs.dragHandOpacityPercent = 30
        prefs.cursorOpacityPercent = 100
        assertEquals(30, prefs.dragHandOpacityPercent)

        prefs.touchpadOpacityPercent = 0
        prefs.opacityPercent = 50
        assertEquals(0, prefs.touchpadOpacityPercent)
    }

    @Test
    fun preferencesClampBoundsAndRoundTripAcrossAllSections() {
        val sp = StrictFakeSharedPreferences()
        val prefs = Prefs(sp)

        // Appearance & legacy controlHeight fallback
        prefs.themeMode = ThemeMode.DARK
        assertEquals(ThemeMode.DARK, prefs.themeMode)
        prefs.uiAccentColor = 0xFF336699.toInt()
        assertEquals(0xFF336699.toInt(), prefs.uiAccentColor)
        prefs.dynamicColor = true
        assertTrue(prefs.dynamicColor)
        prefs.settingsBgScrimPercent = 3
        assertEquals(10, prefs.settingsBgScrimPercent)
        prefs.settingsBgScrimPercent = 99
        assertEquals(95, prefs.settingsBgScrimPercent)
        prefs.touchpadBgFocusXPercent = -10
        assertEquals(0, prefs.touchpadBgFocusXPercent)
        prefs.touchpadBgFocusYPercent = 120
        assertEquals(100, prefs.touchpadBgFocusYPercent)
        assertEquals(248, prefs.controlHeightDp)
        prefs.padHeightDp = 200
        assertEquals((200 + 168).coerceIn(CONTROL_MIN_SIZE_DP, CONTROL_MAX_SIZE_DP), prefs.controlHeightDp)
        prefs.controlHeightDp = 290
        assertEquals(290, prefs.controlHeightDp)

        // Pointer & cursor clamps
        prefs.sensitivity = 2.2f
        assertEquals(2.2f, prefs.sensitivity, 0.0001f)
        prefs.pointerAccelEnabled = true
        assertTrue(prefs.pointerAccelEnabled)
        prefs.pointerAccelMinPercent = 5
        assertEquals(pointerMinPercentRange.first, prefs.pointerAccelMinPercent)
        prefs.pointerAccelMaxPercent = 999
        assertEquals(POINTER_ACCEL_MAX_PERCENT_MAX, prefs.pointerAccelMaxPercent)
        prefs.pointerAccelThresholdDpPerSec = 10
        assertEquals(POINTER_ACCEL_THRESHOLD_MIN_DP_PER_SEC, prefs.pointerAccelThresholdDpPerSec)
        prefs.cursorStartDeadzoneDp = 99
        assertEquals(CursorTuning.startDeadzone.range.last, prefs.cursorStartDeadzoneDp)
        prefs.pointerSmoothingMs = -5
        assertEquals(CursorTuning.smoothing.range.first, prefs.pointerSmoothingMs)
        prefs.pointerSmoothingDragOnly = false
        assertFalse(prefs.pointerSmoothingDragOnly)
        prefs.dragPrecisionPercent = 1
        assertEquals(CursorTuning.precision.range.first, prefs.dragPrecisionPercent)
        prefs.dragEndSettleMs = 999
        assertEquals(CursorTuning.endSettle.range.last, prefs.dragEndSettleMs)
        prefs.dragLockDropGuardMs = 999
        assertEquals(CursorTuning.dropGuard.range.last, prefs.dragLockDropGuardMs)
        prefs.cursorSizeDp = 1
        assertEquals(CURSOR_MIN_DP, prefs.cursorSizeDp)
        prefs.cursorOpacityPercent = 1
        assertEquals(10, prefs.cursorOpacityPercent)
        prefs.touchRingEnabled = false
        assertFalse(prefs.touchRingEnabled)
        prefs.touchRingColor = 0xFFAA5522.toInt()
        assertEquals(0xFFAA5522.toInt(), prefs.touchRingColor)
        prefs.touchpadColor = 0xFF224466.toInt()
        assertEquals(0xFF224466.toInt(), prefs.touchpadColor)

        // System, keep-alive, minimized, buttons, haptics
        prefs.hideFloatingBall = true
        assertTrue(prefs.hideFloatingBall)
        prefs.floatingBallColor = 0xFF778899.toInt()
        assertEquals(0xFF778899.toInt(), prefs.floatingBallColor)
        prefs.floatingBallSizeDp = 72
        assertEquals(72, prefs.floatingBallSizeDp)
        prefs.floatingBallOpacityPercent = 66
        assertEquals(66, prefs.floatingBallOpacityPercent)
        prefs.setMinimizedState(minimized = true, minimizedByKeyboard = true)
        assertTrue(prefs.minimized)
        assertTrue(prefs.minimizedByKeyboard)
        prefs.minimized = false
        prefs.minimizedByKeyboard = false
        assertFalse(prefs.minimized)
        assertFalse(prefs.minimizedByKeyboard)
        prefs.autoHideLandscape = false
        assertFalse(prefs.autoHideLandscape)
        prefs.minimizeOnKeyboard = false
        assertFalse(prefs.minimizeOnKeyboard)
        prefs.excludeFromRecents = true
        assertTrue(prefs.excludeFromRecents)
        prefs.keepAliveNotification = true
        assertTrue(prefs.keepAliveNotification)
        prefs.forceKeepAccessibility = true
        assertTrue(prefs.forceKeepAccessibility)
        assertTrue(prefs.commitPendingZombieRebindRecoveryMs(123456L))
        assertEquals(123456L, prefs.pendingZombieRebindRecoveryMs)
        prefs.pendingZombieRebindRecoveryMs = 0L
        assertEquals(0L, prefs.pendingZombieRebindRecoveryMs)

        prefs.buttonRadiusDp = 20
        assertEquals(20, prefs.buttonRadiusDp)
        prefs.buttonSpacingDp = 5
        assertEquals(5, prefs.buttonSpacingDp)
        prefs.longPressButtonToCustomize = false
        assertFalse(prefs.longPressButtonToCustomize)
        prefs.buttonCustomizeHoldMs = 10
        assertEquals(resolveButtonCustomizeHoldMs(10), prefs.buttonCustomizeHoldMs)
        prefs.pinchDurationMs = 9999
        assertEquals(PINCH_DURATION_MS.last, prefs.pinchDurationMs)
        prefs.pinchGapMs = 0
        assertEquals(PINCH_GAP_MS.first, prefs.pinchGapMs)
        prefs.longPressMs = 450
        assertEquals(450, prefs.longPressMs)
        prefs.cursorHoldMs = 10
        assertEquals(CURSOR_HOLD_MIN_MS, prefs.cursorHoldMs)
        prefs.dragLockHoldMs = 99999
        assertEquals(resolveDragLockHoldMs(99999), prefs.dragLockHoldMs)
        prefs.padDragLockGestureEnabled = false
        assertFalse(prefs.padDragLockGestureEnabled)
        prefs.padDragLockExtraHoldMs = 10
        assertEquals(resolvePadDragLockExtraHoldMs(10), prefs.padDragLockExtraHoldMs)
        prefs.dragLockTimeoutMs = -10
        assertEquals(resolveDragLockTimeoutMs(-10), prefs.dragLockTimeoutMs)
        prefs.padEdgeDeadZoneDp = 99
        assertEquals(PAD_EDGE_DEAD_ZONE_MAX_DP, prefs.padEdgeDeadZoneDp)
        prefs.scrollDistanceDp = 240
        assertEquals(240, prefs.scrollDistanceDp)
        prefs.swipeDistanceDp = 520
        assertEquals(520, prefs.swipeDistanceDp)
        prefs.haptics = false
        assertFalse(prefs.haptics)
        prefs.edgeHaptics = false
        assertFalse(prefs.edgeHaptics)
        prefs.pressFeedback = false
        assertFalse(prefs.pressFeedback)
    }

    @Test
    fun padAndBallPositionsTrackOrientationsFractionsFallbacksAndReset() {
        val sp = StrictFakeSharedPreferences()
        val prefs = Prefs(sp)

        // Initially unset
        assertNull(prefs.resolvePadPosition(landscape = false, panelW = 300, panelH = 300, screenW = 1080, screenH = 2400))
        assertNull(prefs.resolveBallPosition(landscape = false, ballSize = 180, screenW = 1080, screenH = 2400))

        // Save portrait with screen dimensions -> writes pixel + fraction; landscape falls back to portrait frac
        prefs.setPadPosition(landscape = false, x = 390, y = 1050, screenW = 1080, screenH = 2400, panelW = 300, panelH = 300)
        val portPad = prefs.resolvePadPosition(landscape = false, panelW = 300, panelH = 300, screenW = 1080, screenH = 2400)
        assertEquals(PanelPosition(390, 1050), portPad)

        val landPadFallback = prefs.resolvePadPosition(landscape = true, panelW = 300, panelH = 300, screenW = 2400, screenH = 1080)
        assertNotNull(landPadFallback)
        // Portrait x=390 is 50% of (1080-300)=780 -> on landscape (2400-300)=2100 -> ~1050
        assertEquals(1050, landPadFallback!!.x)

        // Saving explicit landscape pixel overrides fallback cleanly
        prefs.setPadPosition(landscape = true, x = 1800, y = 400, screenW = 2400, screenH = 1080, panelW = 300, panelH = 300)
        assertEquals(
            PanelPosition(1800, 400),
            prefs.resolvePadPosition(landscape = true, panelW = 300, panelH = 300, screenW = 2400, screenH = 1080),
        )
        assertEquals(PanelPosition(390, 1050), prefs.resolvePadPosition(landscape = false, panelW = 300, panelH = 300, screenW = 1080, screenH = 2400))

        // Ball portrait & landscape positions + fallback
        prefs.setBallPosition(landscape = false, x = 900, y = 1110, screenW = 1080, screenH = 2400, ballSize = 180)
        assertEquals(PanelPosition(900, 1110), prefs.resolveBallPosition(landscape = false, ballSize = 180, screenW = 1080, screenH = 2400))
        val landBallFallback = prefs.resolveBallPosition(landscape = true, ballSize = 180, screenW = 2400, screenH = 1080)
        assertEquals(2220, landBallFallback!!.x) // 100% right edge

        prefs.setBallX(landscape = true, v = 120)
        prefs.setBallY(landscape = true, v = 220)
        assertEquals(120, prefs.getBallX(true))
        assertEquals(220, prefs.getBallY(true))
        prefs.setPadX(landscape = false, v = 50)
        prefs.setPadY(landscape = false, v = 80)
        assertEquals(50, prefs.getPadX(false))
        assertEquals(80, prefs.getPadY(false))
        prefs.padX = 11
        prefs.padY = 22
        prefs.ballX = 33
        prefs.ballY = 44
        assertEquals(11, prefs.padX)
        assertEquals(22, prefs.padY)
        assertEquals(33, prefs.ballX)
        assertEquals(44, prefs.ballY)

        // resetPositions clears all pixel & fraction keys
        prefs.resetPositions()
        assertEquals(-1, prefs.padX)
        assertEquals(-1, prefs.padY)
        assertEquals(-1, prefs.ballX)
        assertEquals(-1, prefs.ballY)
        assertNull(prefs.resolvePadPosition(landscape = false, panelW = 300, panelH = 300, screenW = 1080, screenH = 2400))
        assertNull(prefs.resolveBallPosition(landscape = true, ballSize = 180, screenW = 2400, screenH = 1080))
    }

    @Test
    fun ballGesturesLongSwipesRadialSlotsAndResetHelpersWorkCorrectly() {
        val sp = StrictFakeSharedPreferences()
        val prefs = Prefs(sp)

        prefs.ballGesturesEnabled = false
        assertFalse(prefs.ballGesturesEnabled)
        prefs.ballDiagonalSwipesEnabled = true
        assertTrue(prefs.ballDiagonalSwipesEnabled)
        prefs.ballSwipeTrackMode = BallSwipeTrackMode.LOCKED
        assertEquals(BallSwipeTrackMode.LOCKED, prefs.ballSwipeTrackMode)
        prefs.ballSwipeCancelOnReturn = false
        assertFalse(prefs.ballSwipeCancelOnReturn)
        prefs.ballSwipeCancelOnOtherDirection = false
        assertFalse(prefs.ballSwipeCancelOnOtherDirection)
        prefs.ballSwipeSmartSectors = false
        assertFalse(prefs.ballSwipeSmartSectors)
        prefs.ballSwipeCardinalSectorDeg = 999
        assertEquals(BALL_CARDINAL_SECTOR_MAX_DEG, prefs.ballSwipeCardinalSectorDeg)
        prefs.ballGestureHintEnabled = false
        assertFalse(prefs.ballGestureHintEnabled)

        prefs.ballActionSingleTap = PadAction.HOME
        prefs.ballActionDoubleTap = PadAction.RECENTS
        prefs.ballActionHeavyPress = PadAction.QUICK_TOOLS
        prefs.ballHeavyPressMs = 50
        prefs.ballActionLongPress = PadAction.LOCK_SCREEN
        prefs.ballLongPressMs = 9999
        assertEquals(PadAction.HOME, prefs.ballActionSingleTap)
        assertEquals(PadAction.RECENTS, prefs.ballActionDoubleTap)
        assertEquals(PadAction.QUICK_TOOLS, prefs.ballActionHeavyPress)
        assertEquals(BALL_HEAVY_PRESS_MIN_MS.toInt(), prefs.ballHeavyPressMs)
        assertEquals(PadAction.LOCK_SCREEN, prefs.ballActionLongPress)
        assertEquals(BALL_LONG_PRESS_MAX_MS, prefs.ballLongPressMs)

        // Short & long swipe actions + repeat defaults + per-direction overrides
        prefs.ballActionSwipeUp = PadAction.VOLUME_UP
        prefs.ballActionSwipeDown = PadAction.VOLUME_DOWN
        prefs.ballActionSwipeLeft = PadAction.BACK
        prefs.ballActionSwipeRight = PadAction.HOME
        prefs.ballActionSwipeUpLeft = PadAction.SCREENSHOT
        prefs.ballActionSwipeUpRight = PadAction.FLASHLIGHT
        prefs.ballActionSwipeDownLeft = PadAction.POWER
        prefs.ballActionSwipeDownRight = PadAction.SETTINGS
        assertEquals(PadAction.VOLUME_UP, prefs.ballActionSwipeUp)
        assertEquals(PadAction.VOLUME_DOWN, prefs.ballActionSwipeDown)
        assertEquals(PadAction.BACK, prefs.ballActionSwipeLeft)
        assertEquals(PadAction.HOME, prefs.ballActionSwipeRight)
        assertEquals(PadAction.SCREENSHOT, prefs.ballActionSwipeUpLeft)
        assertEquals(PadAction.FLASHLIGHT, prefs.ballActionSwipeUpRight)
        assertEquals(PadAction.POWER, prefs.ballActionSwipeDownLeft)
        assertEquals(PadAction.SETTINGS, prefs.ballActionSwipeDownRight)

        prefs.ballActionLongSwipeUp = PadAction.VOLUME_UP
        prefs.ballActionLongSwipeDown = PadAction.HOME
        prefs.ballActionLongSwipeLeft = PadAction.VOLUME_DOWN
        prefs.ballActionLongSwipeRight = PadAction.RECENTS
        prefs.ballActionLongSwipeUpLeft = PadAction.BACK
        prefs.ballActionLongSwipeUpRight = PadAction.LOCK_SCREEN
        prefs.ballActionLongSwipeDownLeft = PadAction.QUICK_SETTINGS
        prefs.ballActionLongSwipeDownRight = PadAction.NOTIFICATIONS

        // Before explicit override, repeat follows action default (VOLUME_UP/DOWN = true, HOME = false)
        assertTrue(prefs.ballLongSwipeRepeatUp)
        assertFalse(prefs.ballLongSwipeRepeatDown)
        assertTrue(prefs.ballLongSwipeRepeatLeft)
        assertFalse(prefs.ballLongSwipeRepeatRight)
        assertFalse(prefs.ballLongSwipeRepeatUpLeft)
        assertFalse(prefs.ballLongSwipeRepeatUpRight)
        assertFalse(prefs.ballLongSwipeRepeatDownLeft)
        assertFalse(prefs.ballLongSwipeRepeatDownRight)

        // Explicit repeat overrides
        prefs.ballLongSwipeRepeatUp = false
        prefs.ballLongSwipeRepeatDown = true
        prefs.ballLongSwipeRepeatLeft = false
        prefs.ballLongSwipeRepeatRight = true
        prefs.ballLongSwipeRepeatUpLeft = true
        prefs.ballLongSwipeRepeatUpRight = true
        prefs.ballLongSwipeRepeatDownLeft = true
        prefs.ballLongSwipeRepeatDownRight = true
        assertFalse(prefs.ballLongSwipeRepeatUp)
        assertTrue(prefs.ballLongSwipeRepeatDown)
        assertFalse(prefs.ballLongSwipeRepeatLeft)
        assertTrue(prefs.ballLongSwipeRepeatRight)
        assertTrue(prefs.ballLongSwipeRepeatUpLeft)
        assertTrue(prefs.ballLongSwipeRepeatUpRight)
        assertTrue(prefs.ballLongSwipeRepeatDownLeft)
        assertTrue(prefs.ballLongSwipeRepeatDownRight)

        // Global long swipe mode/hold/distance/interval + per-direction inheritance & overrides
        prefs.ballLongSwipeMode = BallLongSwipeMode.DISTANCE
        assertEquals(BallLongSwipeMode.DISTANCE, prefs.ballLongSwipeMode)
        prefs.ballLongSwipeHoldMs = 500
        prefs.ballLongSwipeDistanceDp = 110
        prefs.ballLongSwipeRepeatIntervalMs = 20
        assertEquals(BALL_LONG_SWIPE_REPEAT_INTERVAL_MIN_MS, prefs.ballLongSwipeRepeatIntervalMs)
        assertEquals(500, prefs.ballLongSwipeHoldMsUp)
        assertEquals(110, prefs.ballLongSwipeDistanceDpDownRight)

        prefs.ballLongSwipeHoldMsUp = 600
        prefs.ballLongSwipeHoldMsDown = 610
        prefs.ballLongSwipeHoldMsLeft = 620
        prefs.ballLongSwipeHoldMsRight = 630
        prefs.ballLongSwipeHoldMsUpLeft = 640
        prefs.ballLongSwipeHoldMsUpRight = 650
        prefs.ballLongSwipeHoldMsDownLeft = 660
        prefs.ballLongSwipeHoldMsDownRight = 670
        assertEquals(600, prefs.ballLongSwipeHoldMsUp)
        assertEquals(670, prefs.ballLongSwipeHoldMsDownRight)

        prefs.ballLongSwipeDistanceDpUp = 80
        prefs.ballLongSwipeDistanceDpDown = 85
        prefs.ballLongSwipeDistanceDpLeft = 90
        prefs.ballLongSwipeDistanceDpRight = 95
        prefs.ballLongSwipeDistanceDpUpLeft = 100
        prefs.ballLongSwipeDistanceDpUpRight = 105
        prefs.ballLongSwipeDistanceDpDownLeft = 115
        prefs.ballLongSwipeDistanceDpDownRight = 120
        assertEquals(80, prefs.ballLongSwipeDistanceDpUp)
        assertEquals(120, prefs.ballLongSwipeDistanceDpDownRight)

        // Radial menu settings, QUICK_TOOLS guard, and all-NONE fallback
        prefs.ballRadialInteractionMode = BallRadialInteractionMode.DRAG_ONLY
        prefs.ballRadialRadiusDp = 999
        prefs.ballRadialColor = COLOR_DYNAMIC
        prefs.ballRadialOpacityPercent = 40
        prefs.ballRadialShowLabels = false
        prefs.ballRadialKeepOpenRepeatable = false
        prefs.ballRadialSlotCount = 4
        assertEquals(BallRadialInteractionMode.DRAG_ONLY, prefs.ballRadialInteractionMode)
        assertEquals(BALL_RADIAL_RADIUS_MAX_DP, prefs.ballRadialRadiusDp)
        assertEquals(COLOR_DYNAMIC, prefs.ballRadialColor)
        assertEquals(40, prefs.ballRadialOpacityPercent)
        assertFalse(prefs.ballRadialShowLabels)
        assertFalse(prefs.ballRadialKeepOpenRepeatable)
        assertEquals(4, prefs.ballRadialSlotCount)

        // Trying to assign QUICK_TOOLS to a radial slot falls back to default slot action
        prefs.setBallRadialSlotAction(0, PadAction.QUICK_TOOLS)
        assertEquals(BALL_RADIAL_DEFAULT_SLOTS[0], prefs.getBallRadialSlotAction(0))
        // Corrupt/manual raw QUICK_TOOLS in SP also falls back safely
        sp.rawPut("ballRadialSlot1", PadAction.QUICK_TOOLS.id)
        assertEquals(BALL_RADIAL_DEFAULT_SLOTS[1], prefs.getBallRadialSlotAction(1))

        // Setting all active slots to NONE triggers default fallback in ballRadialSlotActions
        for (i in 0 until 4) prefs.setBallRadialSlotAction(i, PadAction.NONE)
        assertEquals(BALL_RADIAL_DEFAULT_SLOTS.take(4), prefs.ballRadialSlotActions)

        prefs.setBallRadialSlotAction(0, PadAction.HOME)
        assertEquals(listOf(PadAction.HOME), prefs.ballRadialSlotActions)

        // resetBallActions resets both ball gestures AND radial menu
        prefs.resetBallActions()
        assertEquals(PadAction.BACK, prefs.ballActionSingleTap)
        assertEquals(BALL_RADIAL_SLOT_DEFAULT_COUNT, prefs.ballRadialSlotCount)
        assertEquals(BallRadialInteractionMode.HYBRID, prefs.ballRadialInteractionMode)
        assertTrue(prefs.ballRadialShowLabels)
    }

    @Test
    fun buttonPageStoreHandlesLegacyFallbackMaterializeBeforeMutateLocksAndCaches() {
        val sp = StrictFakeSharedPreferences(
            mapOf(
                "buttonCount" to 4,
                "buttons" to "movepanel,home,back,click",
            ),
        )
        val prefs = Prefs(sp)
        val observer = Prefs(sp)

        // Legacy 'buttons' key fallback + decoded cache hit
        val firstRead = prefs.buttonsFor(4)
        assertEquals(listOf(PadAction.MOVE_PANEL, PadAction.HOME, PadAction.BACK, PadAction.CLICK), firstRead)
        assertSame(firstRead, prefs.buttonsFor(4))
        assertEquals(ButtonLayoutMode.FOUR, prefs.buttonLayoutMode)
        assertEquals(4, prefs.activeSlotCount)
        assertNull(prefs.activeCustomLayout)
        assertTrue(prefs.activeCustomLayouts().isEmpty())

        // applyButtonPageCount 1 -> 2 injects NEXT_PAGE on page 0 atomically
        val observedNotifications = mutableListOf<String?>()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> observedNotifications += key }
        prefs.registerChangeListener(listener)
        try {
            prefs.applyButtonPageCount(2)
            assertTrue("buttonPageCount" in observedNotifications)
        } finally {
            prefs.unregisterChangeListener(listener)
        }
        assertEquals(2, prefs.buttonPageCount)
        assertTrue(PadAction.NEXT_PAGE in prefs.buttonPages()[0])
        assertEquals(2, observer.buttonPages().size)
        // Repeating same page count is a no-op
        prefs.applyButtonPageCount(2)
        assertEquals(2, prefs.buttonPageCount)

        // Locking position allows removing MOVE_PANEL; unlocking atomically repairs MOVE_PANEL
        assertFalse(prefs.applyPanelPositionLock(true))
        prefs.setButtonPage(0, listOf(PadAction.HOME, PadAction.BACK, PadAction.CLICK, PadAction.NEXT_PAGE))
        assertFalse(PadAction.MOVE_PANEL in prefs.buttonPages()[0])
        assertTrue(prefs.applyPanelPositionLock(false))
        assertTrue(PadAction.MOVE_PANEL in prefs.buttonPages()[0])
        // Unlocking again when already unlocked returns false
        assertFalse(prefs.applyPanelPositionLock(false))

        // Out-of-range page writes are safely ignored
        prefs.setButtonPage(-1, listOf(PadAction.HOME))
        prefs.setButtonPage(BUTTON_PAGE_MAX + 5, listOf(PadAction.HOME))

        // Custom layout mode + Materialize-before-Mutate protects inherited secondary page
        prefs.customLayoutEnabled = true
        val initialCustom = prefs.customLayoutForPage(0)
        assertEquals(initialCustom, prefs.customLayoutForPage(1))
        assertEquals(listOf(initialCustom, initialCustom), prefs.activeCustomLayouts())

        val mutatedP0 = initialCustom.withCount(CustomEdge.TOP, initialCustom.topCount + 1)
        val mutatedP0Actions = List(mutatedP0.totalSlots) { if (it == 0) PadAction.MOVE_PANEL else PadAction.HOME }
        prefs.setCustomLayoutForPage(0, mutatedP0, changedPages = mapOf(0 to mutatedP0Actions))

        // Page 0 updated with new layout & actions; Page 1 kept materialized original layout!
        assertEquals(mutatedP0, prefs.customLayoutForPage(0))
        assertEquals(initialCustom, prefs.customLayoutForPage(1))
        assertEquals(mutatedP0.totalSlots, prefs.activeSlotCount)
        assertEquals(mutatedP0.totalSlots, observer.buttonPages()[0].size)
        assertEquals(initialCustom.totalSlots, observer.buttonPages()[1].size)

        // allStoredButtonPages always returns BUTTON_PAGE_MAX pages including disabled ones
        val allPages = prefs.allStoredButtonPages()
        assertEquals(BUTTON_PAGE_MAX, allPages.size)
        assertEquals(prefs.buttonPages()[0], allPages[0])
        assertEquals(prefs.buttonPages()[1], allPages[1])

        // setButtonPages batch writes and invalidates caches
        prefs.buttonPageAutoReturn = false
        assertFalse(prefs.buttonPageAutoReturn)
        prefs.buttonLayoutMode = ButtonLayoutMode.EIGHT
        prefs.customLayoutEnabled = false
        val p0 = defaultButtonsFor(8)
        val p1 = List(8) { if (it == 0) PadAction.NEXT_PAGE else PadAction.VOLUME_UP }
        prefs.setButtonPages(listOf(p0, p1))
        assertEquals(p0, prefs.buttons)
        prefs.buttons = p0
        assertEquals(p0, prefs.buttonsFor(8))
    }

    @Test
    fun portableExportImportAndResetAllPreserveInvariants() {
        val sp = StrictFakeSharedPreferences(
            mapOf(
                "buttonCount" to 4,
                "buttons" to "movepanel,home,back,click",
                "sensitivity" to 2.5f,
            ),
        )
        val prefs = Prefs(sp)

        // preparePortableExport freezes snapshot at call time
        val frozenEncode = prefs.preparePortableExport("0.6.34")
        prefs.sensitivity = 1.1f
        val json = frozenEncode()
        val decoded = ConfigBackupCodec.decode(json) as ConfigImportResult.Success
        assertEquals(2.5f, decoded.settings["sensitivity"])
        assertEquals("movepanel,home,back,click", decoded.settings["buttons_4"])

        // Rejected imports leave existing state untouched
        assertFalse(prefs.applyPortableSnapshot(emptyMap(), allowEmptySnapshot = false))
        assertFalse(prefs.applyPortableSnapshot(mapOf("unknownKey" to 123)))
        assertEquals(1.1f, prefs.sensitivity, 0.0001f)

        // Confirmed empty snapshot resets portable keys cleanly
        assertTrue(prefs.applyPortableSnapshot(emptyMap(), allowEmptySnapshot = true))
        assertEquals(1.4f, prefs.sensitivity, 0.0001f)
        assertFalse(sp.contains("buttons"))

        // Applying decoded snapshot restores values
        assertTrue(prefs.applyPortableSnapshot(decoded.settings))
        assertEquals(2.5f, prefs.sensitivity, 0.0001f)
        assertEquals(listOf(PadAction.MOVE_PANEL, PadAction.HOME, PadAction.BACK, PadAction.CLICK), prefs.buttonsFor(4))

        // resetAll clears preferences while marking historical migration flags completed
        prefs.resetAll()
        assertEquals(1.4f, prefs.sensitivity, 0.0001f)
        assertEquals(16, prefs.buttonCount)
        assertTrue(sp.getBoolean("darkCursorV053", false))
        assertTrue(sp.getBoolean("warmColorsV051", false))
        assertTrue(sp.getBoolean("uniformGridV044", false))
        assertTrue(sp.getBoolean("compactLayoutV043", false))

        // Default-argument pixel-only position writes work cleanly without screen dimensions
        prefs.setPadPosition(false, 120, 240)
        assertEquals(120, prefs.getPadX(false))
        assertEquals(240, prefs.getPadY(false))
        prefs.setBallPosition(false, 64, 128)
        assertEquals(64, prefs.getBallX(false))
        assertEquals(128, prefs.getBallY(false))
    }
}
