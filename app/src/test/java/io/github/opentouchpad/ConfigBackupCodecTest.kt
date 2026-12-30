package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigBackupCodecTest {
    @Test
    fun accessibilityAssistanceSettingsArePortableAndTypeSanitized() {
        val settings = mapOf(
            "assist_dwell" to true,
            "assist_gyro" to false,
            "assistDwellDelay" to 2400,
            "assistKey_2" to 201,
            "assistKeyAction_2" to "focus_next",
            "assistGesture_home" to "home",
        )

        val decoded = ConfigBackupCodec.decode(ConfigBackupCodec.encode(settings, "test")) as ConfigImportResult.Success

        assertEquals(settings, decoded.settings)
        assertFalse("assistDwellDelay" in ConfigBackupCodec.sanitizeEntries(mapOf("assistDwellDelay" to true)))
        assertFalse("assistKey_2" in ConfigBackupCodec.sanitizeEntries(mapOf("assistKey_2" to "bad")))
    }


    @Test
    fun slowGainRoundTripsNewAndLegacyValuesInSchemaOne() {
        for (percent in listOf(-1, 25, 30, 49, 50, 75, 100, 101)) {
            val key = "pointerAccelMinPercent"
            val json = ConfigBackupCodec.encode(mapOf(key to percent), appVersion = "test")
            val snapshot = ConfigBackupCodec.decode(json) as ConfigImportResult.Success
            assertEquals(1, snapshot.schemaVersion)
            assertEquals(percent.coerceIn(25, 100), snapshot.settings[key])
        }
        assertFalse(ConfigBackupCodec.sanitizeEntries(emptyMap()).containsKey("pointerAccelMinPercent"))
    }

    @Test
    fun precisionSettingsClampAndSnapToVisibleStepsWhileOldSnapshotsStaySparse() {
        val ranges = mapOf(
            "cursorStartDeadzoneDp" to (0..6),
            "pointerSmoothingMs" to (0..30 step 2),
            "dragPrecisionPercent" to (25..100 step 5),
            "dragEndSettleMs" to (0..160 step 8),
            "dragLockDropGuardMs" to (0..200 step 10),
        )
        for ((key, values) in ranges) {
            assertTrue(key in ConfigBackupCodec.PORTABLE_KEYS)
            for (value in values) {
                val json = ConfigBackupCodec.encode(mapOf(key to value), appVersion = "test")
                val decoded = ConfigBackupCodec.decode(json) as ConfigImportResult.Success
                assertEquals(1, decoded.schemaVersion)
                assertEquals(value, decoded.settings[key])
            }
            for (raw in listOf(Long.MIN_VALUE, Long.MAX_VALUE)) {
                val json = """{"format":"opentouchpad-config","schemaVersion":1,"settings":{"$key":$raw}}"""
                val decoded = ConfigBackupCodec.decode(json) as ConfigImportResult.Success
                assertEquals(if (raw < 0) values.first else values.last, decoded.settings[key])
            }
            assertTrue(ConfigBackupCodec.sanitizeEntries(mapOf(key to false)).isEmpty())
        }
        val normalized = ConfigBackupCodec.sanitizeEntries(mapOf(
            "dragEndSettleMs" to 95, "dragPrecisionPercent" to 32, "pointerSmoothingMs" to 15,
            "dragLockDropGuardMs" to 114, "pointerSmoothingDragOnly" to 1,
        ))
        assertEquals(mapOf(
            "dragEndSettleMs" to 96, "dragPrecisionPercent" to 30,
            "pointerSmoothingMs" to 16, "dragLockDropGuardMs" to 110,
        ), normalized)
        val old = ConfigBackupCodec.decode(
            """{"format":"opentouchpad-config","schemaVersion":1,"settings":{"sensitivity":1.5}}""",
        ) as ConfigImportResult.Success
        assertEquals(mapOf("sensitivity" to 1.5f), old.settings)
        assertEquals(0, old.ignoredKeyCount)
    }

    @Test
    fun roundTripPreservesAllPortableValueTypesAndComplexLayouts() {
        val customP0 = CustomLayoutConfig(
            topCount = 2,
            bottomCount = 3,
            leftCount = 1,
            rightCount = 2,
            topLeft = CornerOwner.HORIZONTAL,
            topRight = CornerOwner.VERTICAL,
            bottomLeft = CornerOwner.OPEN,
            bottomRight = CornerOwner.HORIZONTAL,
            topWeights = listOf(1.5f, 2.25f),
            bottomWeights = listOf(1.0f, 1.0f, 1.0f),
            leftWeights = listOf(2.0f),
            rightWeights = listOf(0.8f, 1.2f),
        ).encode()

        val input: Map<String, Any> = linkedMapOf(
            "themeMode" to ThemeMode.DARK.id,
            "dynamicColor" to true,
            "uiAccentColor" to 0xFFD97757.toInt(),
            "settingsBgScrimPercent" to 65,
            "touchpadBgFocusXPercent" to 30,
            "touchpadBgFocusYPercent" to 70,
            "sensitivity" to 2.25f,
            "pointerAccelEnabled" to true,
            "cursorStartDeadzoneDp" to 3,
            "pointerSmoothingMs" to 12,
            "pointerSmoothingDragOnly" to false,
            "dragPrecisionPercent" to 55,
            "dragEndSettleMs" to 104,
            "dragLockDropGuardMs" to 20,
            "pointerAccelMinPercent" to 75,
            "pointerAccelMaxPercent" to 190,
            "pointerAccelThresholdDpPerSec" to 220,
            "cursorSize" to 48,
            "cursorOpacity" to 85,
            "dragHandSize" to 60,
            "dragHandOpacity" to 55,
            "cursorColor" to 0xFF141413.toInt(),
            "touchRingEnabled" to false,
            "touchRingColor" to COLOR_DYNAMIC,
            "touchpadColor" to 0xFF2B2A27.toInt(),
            "panelWidthDp" to 210,
            "extraHeightDp" to 64,
            "opacity" to 80,
            "touchpadOpacity" to 45,
            "buttonSpacing" to 6,
            "floatingBallSize" to 72,
            "floatingBallOpacity" to 92,
            "floatingBallColor" to 0xFF6A9BCC.toInt(),
            "hideFloatingBall" to true,
            "autoHideLandscape" to false,
            "minimizeOnKeyboard" to false,
            "excludeFromRecents" to true,
            "ballGesturesEnabled" to true,
            "ballDiagonalSwipesEnabled" to true,
            "ballSwipeTrackMode" to BallSwipeTrackMode.LOCKED.id,
            "ballSwipeCancelOnReturn" to false,
            "ballSwipeCancelOnOtherDirection" to false,
            "ballSwipeSmartSectors" to false,
            "ballSwipeCardinalSectorDeg" to 62,
            "ballGestureHintEnabled" to false,
            "ballActionSingleTap" to PadAction.HOME.id,
            "ballActionDoubleTap" to PadAction.QUICK_TOOLS.id,
            "ballActionHeavyPress" to PadAction.MOVE_BALL.id,
            "ballHeavyPressMs" to 320,
            "ballActionLongPress" to PadAction.MOVE_BALL.id,
            "ballLongPressMs" to 620,
            "ballActionSwipeUp" to PadAction.BACK.id,
            "ballActionSwipeDown" to PadAction.NOTIFICATIONS.id,
            "ballActionSwipeLeft" to PadAction.RECENTS.id,
            "ballActionSwipeRight" to PadAction.LAST_APP.id,
            "ballActionSwipeUpLeft" to PadAction.SCREENSHOT.id,
            "ballActionSwipeUpRight" to PadAction.FLASHLIGHT.id,
            "ballActionSwipeDownLeft" to PadAction.VOLUME_DOWN.id,
            "ballActionSwipeDownRight" to PadAction.VOLUME_UP.id,
            "ballActionLongSwipeUp" to PadAction.LOCK_SCREEN.id,
            "ballActionLongSwipeDown" to PadAction.QUICK_SETTINGS.id,
            "ballActionLongSwipeLeft" to PadAction.MEDIA_PREVIOUS.id,
            "ballActionLongSwipeRight" to PadAction.MEDIA_NEXT.id,
            "ballActionLongSwipeUpLeft" to PadAction.PAGE_UP.id,
            "ballActionLongSwipeUpRight" to PadAction.PAGE_DOWN.id,
            "ballActionLongSwipeDownLeft" to PadAction.PAGE_LEFT.id,
            "ballActionLongSwipeDownRight" to PadAction.PAGE_RIGHT.id,
            "ballLongSwipeMode" to BallLongSwipeMode.DISTANCE.id,
            "ballLongSwipeHoldMs" to 480,
            "ballLongSwipeDistanceDp" to 110,
            "ballLongSwipeHoldMsUp" to 520,
            "ballLongSwipeHoldMsDownRight" to 600,
            "ballLongSwipeDistanceDpLeft" to 88,
            "ballLongSwipeDistanceDpUpLeft" to 124,
            "ballLongSwipeRepeatUp" to true,
            "ballLongSwipeRepeatDownRight" to true,
            "ballLongSwipeRepeatIntervalMs" to 140,
            "ballRadialInteractionMode" to BallRadialInteractionMode.DRAG_ONLY.id,
            "ballRadialRadiusDp" to 108,
            "ballRadialColor" to COLOR_DYNAMIC,
            "ballRadialOpacity" to 88,
            "ballRadialShowLabels" to false,
            "ballRadialKeepOpenRepeatable" to false,
            "ballRadialSlotCount" to 7,
            "ballRadialSlot0" to PadAction.FLASHLIGHT.id,
            "ballRadialSlot6" to PadAction.SCREENSHOT.id,
            "buttonCount" to 12,
            "customLayoutEnabled" to true,
            "customLayout" to customP0,
            "customLayout_p1" to customP0,
            "buttonPageCount" to 3,
            "buttonPageAutoReturn" to false,
            "panelPositionLocked" to true,
            "buttons_4" to "movepanel,home,back,recents",
            "buttons_p1_12" to "click,longpress,back,home,recents,volup,voldown,screenshot,none,none,none,nextpage",
            "buttonsCustom_p0" to "movepanel,click,back,home,recents,volup,voldown,nextpage",
            "longPressMs" to 750,
            "pinchDurationMs" to 180,
            "pinchGapMs" to 72,
            "cursorHoldMs" to 1100,
            "dragLockHoldMs" to 450,
            "padDragLockGestureEnabled" to false,
            "padDragLockExtraHoldMs" to 650,
            "dragLockTimeoutMs" to 12000,
            "padEdgeDeadZone" to 14,
            "scrollDistance" to 260,
            "haptics" to false,
            "edgeHaptics" to false,
            "pressFeedback" to false,
            "longPressButtonToCustomize" to false,
            "buttonCustomizeHoldMs" to 1500,
        )

        val json = ConfigBackupCodec.encode(input, appVersion = "0.6.34")
        assertTrue(json.contains("\"format\": \"opentouchpad-config\""))
        assertTrue(json.contains("\"schemaVersion\": 1"))
        assertTrue(json.contains("\"appVersion\": \"0.6.34\""))

        val decoded = ConfigBackupCodec.decode(json)
        assertTrue("Expected Success, got $decoded", decoded is ConfigImportResult.Success)
        val success = decoded as ConfigImportResult.Success
        assertEquals(1, success.schemaVersion)
        assertEquals("0.6.34", success.appVersion)
        assertEquals(0, success.ignoredKeyCount)
        assertEquals(input.keys, success.settings.keys)
        for ((k, expected) in input) {
            val actual = success.settings[k]
            if (expected is Float) {
                assertEquals("Key $k", expected, actual as Float, 0.0001f)
            } else {
                assertEquals("Key $k", expected, actual)
            }
        }
    }

    @Test
    fun excludedNonPortableKeysAreStrippedOnExportAndIgnoredOnImport() {
        val excludedKeys = listOf(
            "forceKeepAccessibility" to true,
            "keepAliveNotification" to true,
            "minimized" to true,
            "minimizedByKeyboard" to true,
            "padX" to 120,
            "padY" to 450,
            "padX_portrait" to 120,
            "padX_landscape" to 300,
            "padY_portrait" to 450,
            "padY_landscape" to 200,
            "padXFrac_portrait" to 0.5f,
            "padXFrac_landscape" to 0.2f,
            "padYFrac_portrait" to 0.8f,
            "padYFrac_landscape" to 0.7f,
            "ballX" to 900,
            "ballY" to 600,
            "ballX_portrait" to 900,
            "ballX_landscape" to 1500,
            "ballY_portrait" to 600,
            "ballY_landscape" to 400,
            "ballXFrac_portrait" to 1.0f,
            "ballXFrac_landscape" to 1.0f,
            "ballYFrac_portrait" to 0.5f,
            "ballYFrac_landscape" to 0.5f,
            "darkCursorV053" to true,
            "warmColorsV051" to true,
            "uniformGridV044" to true,
            "compactLayoutV043" to true,
        )

        val mixed = LinkedHashMap<String, Any>()
        mixed["themeMode"] = ThemeMode.DARK.id
        for ((k, v) in excludedKeys) {
            mixed[k] = v
        }

        val exported = ConfigBackupCodec.encode(mixed, appVersion = "0.6.34")
        for ((k, _) in excludedKeys) {
            assertFalse("Excluded key '$k' must not appear in export JSON", exported.contains("\"$k\""))
            assertFalse("Excluded key '$k' must not be in PORTABLE_KEYS", k in ConfigBackupCodec.PORTABLE_KEYS)
        }

        // Craft JSON manually containing all excluded keys + an unknown future key
        val rawJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "appVersion": "0.6.34",
              "settings": {
                "themeMode": "light",
                "forceKeepAccessibility": true,
                "keepAliveNotification": true,
                "minimized": true,
                "minimizedByKeyboard": true,
                "padX": 500,
                "padXFrac_portrait": 0.4,
                "ballY": 300,
                "ballYFrac_landscape": 0.9,
                "darkCursorV053": false,
                "futureFeatureFlagV2": "enabled"
              }
            }
        """.trimIndent()

        val result = ConfigBackupCodec.decode(rawJson) as ConfigImportResult.Success
        assertEquals(mapOf("themeMode" to "light"), result.settings)
        assertEquals(10, result.ignoredKeyCount)
    }

    @Test
    fun malformedJsonWrongFormatAndUnsupportedSchemaAreRejected() {
        val badInputs = listOf(
            "",
            "   ",
            "not json",
            "[]",
            "\"hello\"",
            "{",
            "{\"format\":\"opentouchpad-config\",\"schemaVersion\":1,\"settings\":{}} trailing",
            "{\"format\":\"other-app\",\"schemaVersion\":1,\"settings\":{}}",
            "{\"schemaVersion\":1,\"settings\":{}}",
            "{\"format\":\"opentouchpad-config\",\"schemaVersion\":0,\"settings\":{}}",
            "{\"format\":\"opentouchpad-config\",\"schemaVersion\":99,\"settings\":{}}",
            "{\"format\":\"opentouchpad-config\",\"schemaVersion\":\"1\",\"settings\":{}}",
            "{\"format\":\"opentouchpad-config\",\"schemaVersion\":1,\"settings\":[]}",
            "{\"format\":\"opentouchpad-config\",\"schemaVersion\":1}",
            "{\"format\":\"opentouchpad-config\",\"schemaVersion\":1,\"settings\":{\"a\":01}}",
            "{\"format\":\"opentouchpad-config\",\"schemaVersion\":1,\"settings\":{\"a\":1.}}",
            "{\"format\":\"opentouchpad-config\",\"schemaVersion\":1,\"settings\":{\"a\":1e}}",
            "{\"format\":\"opentouchpad-config\",\"schemaVersion\":1,\"settings\":{\"a\":\"unterminated}}",
            "{\"format\":\"opentouchpad-config\",\"schemaVersion\":1,\"settings\":{\"a\":\"\\x\"}}",
            "{\"format\":\"opentouchpad-config\",\"schemaVersion\":1,\"settings\":{\"a\":\"\\u12Z4\"}}",
            "{\"format\":\"opentouchpad-config\",\"schemaVersion\":1,\"settings\":{\"a\":tru}}",
        )
        for (bad in badInputs) {
            val res = ConfigBackupCodec.decode(bad)
            assertTrue("Expected Error for input: $bad, got $res", res is ConfigImportResult.Error)
        }
    }

    @Test
    fun invalidEnumsOutOfRangeNumbersAndMalformedLayoutsAreClampedOrSanitized() {
        val rawJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "appVersion": "0.6.34",
              "settings": {
                "themeMode": "neon_purple",
                "ballSwipeTrackMode": "teleport",
                "ballLongSwipeMode": "instant",
                "ballRadialInteractionMode": "mind_control",
                "buttonCount": 7,
                "sensitivity": 99.5,
                "panelWidthDp": 12,
                "extraHeightDp": 999999,
                "opacity": 5,
                "touchpadOpacity": -20,
                "buttonSpacing": 100,
                "floatingBallSize": 500,
                "floatingBallOpacity": 1,
                "cursorSize": 1,
                "cursorOpacity": 200,
                "dragHandSize": 500,
                "dragHandOpacity": -15,
                "settingsBgScrimPercent": 2,
                "ballSwipeCardinalSectorDeg": 999,
                "ballRadialSlotCount": 1,
                "ballRadialSlot0": "quicktools",
                "ballRadialSlot1": "nonexistent_action",
                "ballRadialSlot2": "flashlight",
                "ballActionSingleTap": "moveball",
                "ballActionLongPress": "moveball",
                "ballActionSwipeUp": "invalid_act",
                "buttonPageCount": 99,
                "longPressMs": 50,
                "dragLockTimeoutMs": -100,
                "padEdgeDeadZone": 999,
                "scrollDistance": 10,
                "swipeDistance": 5000,
                "customLayout": "corrupted_garbage",
                "buttons_4": "movepanel,bogus_id,home,moveball,extra_slot",
                "buttons_8": "bogus1,bogus2",
                "dynamicColor": "not_a_boolean",
                "uiAccentColor": "not_a_color"
              }
            }
        """.trimIndent()

        val result = ConfigBackupCodec.decode(rawJson) as ConfigImportResult.Success
        val s = result.settings

        // Invalid enum IDs and wrong types are safely omitted (fall back to defaults)
        assertNull(s["themeMode"])
        assertNull(s["ballSwipeTrackMode"])
        assertNull(s["ballLongSwipeMode"])
        assertNull(s["ballRadialInteractionMode"])
        assertNull(s["buttonCount"])
        assertNull(s["ballRadialSlot0"]) // QUICK_TOOLS forbidden in radial slots
        assertNull(s["ballRadialSlot1"])
        assertEquals(PadAction.FLASHLIGHT.id, s["ballRadialSlot2"])
        assertNull(s["ballActionSingleTap"]) // MOVE_BALL only allowed on heavy/long press
        assertEquals(PadAction.MOVE_BALL.id, s["ballActionLongPress"])
        assertNull(s["ballActionSwipeUp"])
        assertNull(s["customLayout"])
        assertNull(s["buttons_8"]) // all tokens invalid -> dropped
        assertNull(s["dynamicColor"])
        assertNull(s["uiAccentColor"])

        // Numeric values are clamped to safe domain bounds
        assertEquals(4.0f, s["sensitivity"] as Float, 0.0001f)
        assertEquals(PANEL_MIN_WIDTH_DP, s["panelWidthDp"])
        assertEquals(CONTROL_EXTRA_HEIGHT_MAX_DP, s["extraHeightDp"])
        assertEquals(BUTTON_OPACITY_MIN_PERCENT, s["opacity"])
        assertEquals(TOUCHPAD_OPACITY_MIN_PERCENT, s["touchpadOpacity"])
        assertEquals(BUTTON_SPACING_MAX_DP, s["buttonSpacing"])
        assertEquals(FLOATING_BALL_MAX_DP, s["floatingBallSize"])
        assertEquals(20, s["floatingBallOpacity"])
        assertEquals(CURSOR_MIN_DP, s["cursorSize"])
        assertEquals(100, s["cursorOpacity"])
        assertEquals(DRAG_HAND_MAX_DP, s["dragHandSize"])
        assertEquals(DRAG_HAND_OPACITY_MIN_PERCENT, s["dragHandOpacity"])
        assertEquals(10, s["settingsBgScrimPercent"])
        assertEquals(BALL_CARDINAL_SECTOR_MAX_DEG, s["ballSwipeCardinalSectorDeg"])
        assertEquals(BALL_RADIAL_SLOT_MIN, s["ballRadialSlotCount"])
        assertEquals(BUTTON_PAGE_MAX, s["buttonPageCount"])
        assertEquals(200, s["longPressMs"])
        assertEquals(0, s["dragLockTimeoutMs"])
        assertEquals(PAD_EDGE_DEAD_ZONE_MAX_DP, s["padEdgeDeadZone"])
        assertEquals(60, s["scrollDistance"])
        assertNull(s["swipeDistance"]) // retired key ignored safely

        // Button list sanitized: unknown & MOVE_BALL replaced with NONE, truncated to maxSlots=4
        assertEquals("movepanel,none,home,none", s["buttons_4"])
        assertEquals(listOf("buttons_4"), result.repairedKeys)
        assertEquals(ConfigImportConfirmation.PARTIAL_IGNORED, result.confirmationKind)

        // Legacy swipe action IDs migrate cleanly to scroll actions without lossy repair
        val migratedJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "appVersion": "0.6.34",
              "settings": {
                "buttonCount": 8,
                "buttons_8": "movepanel,swipeup,swipedown,swipeleft,swiperight,back,home,recents"
              }
            }
        """.trimIndent()
        val migrated = ConfigBackupCodec.decode(migratedJson) as ConfigImportResult.Success
        assertEquals(
            "movepanel,scrollup,scrolldown,scrollleft,scrollright,back,home,recents",
            migrated.settings["buttons_8"],
        )
        assertTrue(migrated.repairedKeys.isEmpty())
        assertEquals(0, migrated.ignoredKeyCount)
    }

    @Test
    fun pureJsonParserAndEncoderHandleEscapesUnicodeArraysNumbersAndNulls() {
        val specialString = "line1\nline2\r\ttab\"quote\\slash\b\u000C\u0001\u4E2D\u6587"
        val encodedStr = ConfigBackupCodec.encodeJsonValue(specialString)
        assertEquals(specialString, ConfigBackupCodec.parseJsonValue(encodedStr))

        val complex = linkedMapOf<String, Any?>(
            "str" to specialString,
            "arr" to listOf(1, -2.5, 1.5e2, true, false, null, emptyList<Any>(), emptyMap<String, Any>()),
            "nested" to mapOf("k" to "v"),
        )
        val encoded = ConfigBackupCodec.encodeJsonValue(complex)
        val parsed = ConfigBackupCodec.parseJsonValue(encoded) as Map<*, *>
        assertEquals(specialString, parsed["str"])
        val arr = parsed["arr"] as List<*>
        assertEquals(1L, arr[0])
        assertEquals(-2.5, arr[1] as Double, 0.0001)
        assertEquals(150.0, arr[2] as Double, 0.0001)
        assertEquals(true, arr[3])
        assertEquals(false, arr[4])
        assertNull(arr[5])
        assertEquals(emptyList<Any>(), arr[6])
        assertEquals(emptyMap<String, Any>(), arr[7])

        // Verify \uXXXX and \/ decoding explicitly
        assertEquals("A/B", ConfigBackupCodec.parseJsonValue("\"\\u0041\\/\\u0042\""))
        assertNotNull(ConfigBackupCodec.parseJsonValue("{\"a\": 0, \"b\": -0.25e-1}"))
    }

    @Test
    fun excessiveJsonNestingDepthIsRejectedSafely() {
        val deep = "[".repeat(40) + "]".repeat(40)
        val res = ConfigBackupCodec.decode(deep)
        assertTrue(res is ConfigImportResult.Error)
    }

    @Test
    fun allInvalidNonEmptySettingsAreRejectedInsteadOfClearingExistingPrefs() {
        val allUnknownJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "appVersion": "0.6.34",
              "settings": {
                "futureKeyA": "abc",
                "forceKeepAccessibility": true,
                "padX": 120
              }
            }
        """.trimIndent()
        val resUnknown = ConfigBackupCodec.decode(allUnknownJson)
        assertTrue("All-unknown non-empty settings must return Error, got $resUnknown", resUnknown is ConfigImportResult.Error)

        val allInvalidValuesJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "themeMode": "invalid_theme",
                "buttonCount": 7,
                "dynamicColor": "not_bool",
                "buttons_8": "bogus1,bogus2"
              }
            }
        """.trimIndent()
        val resInvalid = ConfigBackupCodec.decode(allInvalidValuesJson)
        assertTrue("All-invalid portable values must return Error, got $resInvalid", resInvalid is ConfigImportResult.Error)
    }

    @Test
    fun emptyAndPartialSnapshotsRequireExplicitConfirmationWhileCleanSnapshotDoesNot() {
        val cleanJson = ConfigBackupCodec.encode(mapOf("themeMode" to ThemeMode.DARK.id, "sensitivity" to 2.0f), "0.6.34")
        val cleanRes = ConfigBackupCodec.decode(cleanJson) as ConfigImportResult.Success
        assertEquals(ConfigImportConfirmation.NONE, cleanRes.confirmationKind)
        assertFalse(cleanRes.isEmptySnapshot)
        assertEquals(0, cleanRes.ignoredKeyCount)

        val emptyJson = ConfigBackupCodec.encode(emptyMap(), "0.6.34")
        val emptyRes = ConfigBackupCodec.decode(emptyJson) as ConfigImportResult.Success
        assertTrue(emptyRes.isEmptySnapshot)
        assertEquals(0, emptyRes.rawEntryCount)
        assertEquals(0, emptyRes.ignoredKeyCount)
        assertEquals(ConfigImportConfirmation.EMPTY_SNAPSHOT, emptyRes.confirmationKind)

        val partialJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "themeMode": "dark",
                "buttonCount": 999,
                "unknownExtra": true
              }
            }
        """.trimIndent()
        val partialRes = ConfigBackupCodec.decode(partialJson) as ConfigImportResult.Success
        assertFalse(partialRes.isEmptySnapshot)
        assertEquals(1, partialRes.settings.size)
        assertEquals(2, partialRes.ignoredKeyCount)
        assertEquals(3, partialRes.rawEntryCount)
        assertEquals(ConfigImportConfirmation.PARTIAL_IGNORED, partialRes.confirmationKind)
    }

    @Test
    fun legacyButtonsExportsAsButtonsNAndRoundTripsCleanly() {
        // Case 1: Legacy buttons with explicit buttonCount=4 -> exported as buttons_4
        val legacyWithCount: Map<String, Any> = linkedMapOf(
            "buttonCount" to 4,
            "buttons" to "movepanel,home,back,recents,extra_ignored",
        )
        val exported4 = ConfigBackupCodec.encode(legacyWithCount, appVersion = "0.6.34")
        assertTrue("Expected buttons_4 in export:\n$exported4", exported4.contains("\"buttons_4\""))
        assertFalse("Legacy 'buttons' key must not be emitted in export:\n$exported4", exported4.contains("\"buttons\":"))

        val decoded4 = ConfigBackupCodec.decode(exported4) as ConfigImportResult.Success
        assertEquals(ConfigImportConfirmation.NONE, decoded4.confirmationKind)
        assertEquals(4, decoded4.settings["buttonCount"])
        assertEquals("movepanel,home,back,recents", decoded4.settings["buttons_4"])

        // Round-trip re-encode produces identical JSON
        assertEquals(exported4, ConfigBackupCodec.encode(decoded4.settings, appVersion = "0.6.34"))

        // Case 2: Legacy buttons without explicit buttonCount defaults to 16 -> buttons_16
        val legacyDefault16: Map<String, Any> = linkedMapOf(
            "buttons" to "movepanel,click,back,home",
        )
        val exported16 = ConfigBackupCodec.encode(legacyDefault16, appVersion = "0.6.34")
        assertTrue("Expected buttons_16 in export:\n$exported16", exported16.contains("\"buttons_16\""))
        val decoded16 = ConfigBackupCodec.decode(exported16) as ConfigImportResult.Success
        assertEquals(ConfigImportConfirmation.NONE, decoded16.confirmationKind)
        assertEquals("movepanel,click,back,home", decoded16.settings["buttons_16"])

        // Case 3: Decoding JSON with legacy 'buttons' before 'buttonCount' still targets buttons_8
        val legacyJsonReversed = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "buttons": "movepanel,home,back,recents,volup,voldown,click,longpress",
                "buttonCount": 8
              }
            }
        """.trimIndent()
        val decodedLegacyJson = ConfigBackupCodec.decode(legacyJsonReversed) as ConfigImportResult.Success
        assertEquals(ConfigImportConfirmation.NONE, decodedLegacyJson.confirmationKind)
        assertEquals(8, decodedLegacyJson.settings["buttonCount"])
        assertEquals(
            "movepanel,home,back,recents,volup,voldown,click,longpress",
            decodedLegacyJson.settings["buttons_8"],
        )

        // Case 4: Explicit buttons_4 takes precedence over legacy buttons
        val bothPresent: Map<String, Any> = linkedMapOf(
            "buttonCount" to 4,
            "buttons_4" to "movepanel,click,back,home",
            "buttons" to "movepanel,volup,voldown,recents",
        )
        val sanitizedBoth = ConfigBackupCodec.sanitizeEntries(bothPresent)
        assertEquals("movepanel,click,back,home", sanitizedBoth["buttons_4"])
        assertNull(sanitizedBoth["buttons"])
    }

    @Test
    fun lossyButtonListRepairOrTruncationTriggersPartialConfirmationAndReportsRepairedKeys() {
        // Case 1: Invalid token inside buttons_4 -> repairedKeys=["buttons_4"], PARTIAL_IGNORED even when ignoredKeyCount==0
        val bogusTokenJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "buttonCount": 4,
                "buttons_4": "movepanel,bogus_id,home,back"
              }
            }
        """.trimIndent()
        val bogusRes = ConfigBackupCodec.decode(bogusTokenJson) as ConfigImportResult.Success
        assertEquals(0, bogusRes.ignoredKeyCount)
        assertEquals(listOf("buttons_4"), bogusRes.repairedKeys)
        assertEquals(1, bogusRes.repairedKeyCount)
        assertEquals("movepanel,none,home,back", bogusRes.settings["buttons_4"])
        assertEquals(ConfigImportConfirmation.PARTIAL_IGNORED, bogusRes.confirmationKind)

        // Case 2: Truncated excess slots -> PARTIAL_IGNORED
        val truncatedJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "buttonCount": 4,
                "buttons_4": "movepanel,home,back,click,recents"
              }
            }
        """.trimIndent()
        val truncatedRes = ConfigBackupCodec.decode(truncatedJson) as ConfigImportResult.Success
        assertEquals(listOf("buttons_4"), truncatedRes.repairedKeys)
        assertEquals("movepanel,home,back,click", truncatedRes.settings["buttons_4"])
        assertEquals(ConfigImportConfirmation.PARTIAL_IGNORED, truncatedRes.confirmationKind)

        // Case 3: Legacy "buttons" key with disallowed MOVE_BALL token -> repairedKeys=["buttons"], PARTIAL_IGNORED
        val legacyBogusJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "buttonCount": 4,
                "buttons": "movepanel,moveball,home,back"
              }
            }
        """.trimIndent()
        val legacyRes = ConfigBackupCodec.decode(legacyBogusJson) as ConfigImportResult.Success
        assertEquals(listOf("buttons"), legacyRes.repairedKeys)
        assertEquals("movepanel,none,home,back", legacyRes.settings["buttons_4"])
        assertEquals(ConfigImportConfirmation.PARTIAL_IGNORED, legacyRes.confirmationKind)

        // Case 4: Valid explicit "none" slot without lossy repair -> NONE confirmation
        val cleanWithNoneJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "buttonCount": 4,
                "buttons_4": "movepanel,none,home,back"
              }
            }
        """.trimIndent()
        val cleanRes = ConfigBackupCodec.decode(cleanWithNoneJson) as ConfigImportResult.Success
        assertTrue(cleanRes.repairedKeys.isEmpty())
        assertEquals(0, cleanRes.ignoredKeyCount)
        assertEquals(ConfigImportConfirmation.NONE, cleanRes.confirmationKind)

        // Case 5: Custom button list exceeding actual resolved custom layout slot count (11 > 10 default) -> PARTIAL_IGNORED
        val customTruncatedJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "customLayoutEnabled": true,
                "buttonsCustom_p0": "movepanel,home,back,click,recents,home,back,click,recents,home,back"
              }
            }
        """.trimIndent()
        val customTruncRes = ConfigBackupCodec.decode(customTruncatedJson) as ConfigImportResult.Success
        assertEquals(listOf("buttonsCustom_p0"), customTruncRes.repairedKeys)
        assertEquals(ConfigImportConfirmation.PARTIAL_IGNORED, customTruncRes.confirmationKind)

        // Case 6: Unlocked preset layout missing mandatory MOVE_PANEL -> runtime repairButtonPages mutates it -> PARTIAL_IGNORED
        val missingMoveJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "buttonCount": 4,
                "buttons_4": "home,back,click,recents"
              }
            }
        """.trimIndent()
        val missingMoveRes = ConfigBackupCodec.decode(missingMoveJson) as ConfigImportResult.Success
        assertEquals(listOf("buttons_4"), missingMoveRes.repairedKeys)
        assertEquals(ConfigImportConfirmation.PARTIAL_IGNORED, missingMoveRes.confirmationKind)

        // Same layout WITH panelPositionLocked=true needs NO runtime move-key repair -> NONE
        val lockedNoMoveJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "panelPositionLocked": true,
                "buttonCount": 4,
                "buttons_4": "home,back,click,recents"
              }
            }
        """.trimIndent()
        val lockedNoMoveRes = ConfigBackupCodec.decode(lockedNoMoveJson) as ConfigImportResult.Success
        assertTrue(lockedNoMoveRes.repairedKeys.isEmpty())
        assertEquals(ConfigImportConfirmation.NONE, lockedNoMoveRes.confirmationKind)

        // Case 7: Multi-page where page 0 lacks NEXT_PAGE before page 1 MOVE_PANEL -> repairButtonPages mutates page 0 -> PARTIAL_IGNORED
        val missingNextJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "buttonPageCount": 2,
                "buttonCount": 4,
                "buttons_4": "home,back,click,recents",
                "buttons_p1_4": "movepanel,volup,voldown,home"
              }
            }
        """.trimIndent()
        val missingNextRes = ConfigBackupCodec.decode(missingNextJson) as ConfigImportResult.Success
        assertEquals(listOf("buttons_4"), missingNextRes.repairedKeys)
        assertEquals(ConfigImportConfirmation.PARTIAL_IGNORED, missingNextRes.confirmationKind)
    }

    @Test
    fun sanitizeEntriesHandlesFloatDoubleLongAndNonFiniteNumericTypesCleanly() {
        val raw = mapOf<String, Any>(
            "buttonCount" to 8.0,
            "buttonPageCount" to 2.0f,
            "opacity" to 80.5,
            "touchpadOpacity" to 70.5f,
            "uiAccentColor" to 4294967295.0, // 0xFFFFFFFFL as Double
            "sensitivity" to 2, // Int -> Float
            "cursorSize" to Double.NaN,
            "floatingBallSize" to Float.POSITIVE_INFINITY,
            "panelWidthDp" to Double.POSITIVE_INFINITY,
            "touchpadColor" to 1e20, // out-of-range Double color
            "floatingBallColor" to 0xFF112233L, // Long color
            "dragHandSize" to 36.2f,
        )
        val sanitized = ConfigBackupCodec.sanitizeEntries(raw)
        assertEquals(8, sanitized["buttonCount"])
        assertEquals(2, sanitized["buttonPageCount"])
        assertEquals(80, sanitized["opacity"])
        assertEquals(70, sanitized["touchpadOpacity"])
        assertEquals(0xFFFFFFFF.toInt(), sanitized["uiAccentColor"])
        assertEquals(2.0f, sanitized["sensitivity"] as Float, 0.001f)
        assertEquals(2.0f, ConfigBackupCodec.sanitizeEntries(mapOf("sensitivity" to 2L))["sensitivity"] as Float, 0.001f)
        assertNull(sanitized["cursorSize"])
        assertNull(sanitized["floatingBallSize"])
        assertNull(sanitized["panelWidthDp"])
        assertNull(sanitized["touchpadColor"])
        assertEquals(0xFF112233.toInt(), sanitized["floatingBallColor"])

        // Also reject fractional/non-finite exact ints & non-finite clamped ints/colors
        val badExact = ConfigBackupCodec.sanitizeEntries(
            mapOf(
                "buttonCount" to 4.5,
                "buttonPageCount" to Float.NaN,
                "uiAccentColor" to Double.NaN,
            ),
        )
        assertNull(badExact["buttonCount"])
        assertNull(badExact["buttonPageCount"])
        assertNull(badExact["uiAccentColor"])
        assertNull(ConfigBackupCodec.sanitizeEntries(mapOf("buttonCount" to 4.5f))["buttonCount"])
        assertEquals(4, ConfigBackupCodec.sanitizeEntries(mapOf("buttonCount" to 4.0f))["buttonCount"])
    }

    @Test
    fun assistSwitchKeysAndActionsValidateBoundsAndCatalogWithoutClampingUnknownValues() {
        // Round-trip all valid selectable actions and boundary switch key codes cleanly.
        val validSettings = buildMap<String, Any> {
            put("assistKey_0", AssistActions.MIN_SWITCH_KEY_CODE)
            put("assistKey_1", 139)
            put("assistKey_2", 303)
            put("assistKey_3", AssistActions.MAX_SWITCH_KEY_CODE)
            put("assistKeyAction_0", "click")
            put("assistKeyAction_1", "focus_next")
            put("assistKeyAction_2", "dwell_toggle")
            put("assistKeyAction_3", "wechat")
            for ((idx, action) in AssistActions.SELECTABLE_ACTIONS.withIndex()) {
                put("assistGesture_g$idx", action)
            }
        }
        val encoded = ConfigBackupCodec.encode(validSettings, "test")
        val decoded = ConfigBackupCodec.decode(encoded) as ConfigImportResult.Success
        assertEquals(ConfigImportConfirmation.NONE, decoded.confirmationKind)
        assertEquals(0, decoded.ignoredKeyCount)
        assertEquals(validSettings, decoded.settings)

        // Out-of-range key codes and invalid/non-selectable actions must be ignored (never clamped to valid values).
        val mixedJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "sensitivity": 1.5,
                "assistKey_0": 0,
                "assistKey_1": -5,
                "assistKey_2": 999,
                "assistKey_3": 140.5,
                "assistKeyAction_0": "unknown_action",
                "assistKeyAction_1": "none",
                "assistKeyAction_2": "movepanel",
                "assistKeyAction_3": "   ",
                "assistGesture_bad1": "unknown_action",
                "assistGesture_bad2": "none",
                "assistGesture_bad3": "notifications"
              }
            }
        """.trimIndent()
        val mixed = ConfigBackupCodec.decode(mixedJson) as ConfigImportResult.Success
        assertEquals(ConfigImportConfirmation.PARTIAL_IGNORED, mixed.confirmationKind)
        assertEquals(mapOf("sensitivity" to 1.5f), mixed.settings)
        assertEquals(11, mixed.ignoredKeyCount)

        // Snapshot with ONLY invalid assist keys/actions is rejected completely.
        val allBadJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "assistKey_0": 0,
                "assistKeyAction_0": "bogus",
                "assistGesture_x": "movepanel"
              }
            }
        """.trimIndent()
        assertTrue(ConfigBackupCodec.decode(allBadJson) is ConfigImportResult.Error)
    }

    @Test
    fun switchImportDropsPairedActionOnConflictOrDeviceCapWhileKeepingActionOnlyAndSwaps() {
        // 1. Explicit slot 0 = 139 conflicts with defaulted slot 1 (139); drop BOTH assistKey_0 and assistKeyAction_0
        //    so "home" is never silently reassigned to default key 138.
        val conflictWithDefaultJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "sensitivity": 1.6,
                "assistKey_0": 139,
                "assistKeyAction_0": "home"
              }
            }
        """.trimIndent()
        val conflictRes = ConfigBackupCodec.decode(conflictWithDefaultJson) as ConfigImportResult.Success
        assertEquals(ConfigImportConfirmation.PARTIAL_IGNORED, conflictRes.confirmationKind)
        assertEquals(mapOf("sensitivity" to 1.6f), conflictRes.settings)
        assertEquals(2, conflictRes.ignoredKeyCount)
        assertNull(conflictRes.settings["assistKey_0"])
        assertNull(conflictRes.settings["assistKeyAction_0"])

        // Only conflicting key + action in snapshot -> rejected cleanly without clearing prefs.
        val onlyConflictJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "assistKey_0": 139,
                "assistKeyAction_0": "home"
              }
            }
        """.trimIndent()
        assertTrue(ConfigBackupCodec.decode(onlyConflictJson) is ConfigImportResult.Error)

        // 2. Exceeding device maxSwitchKeyCode drops BOTH key and paired action.
        val overDeviceCapJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "sensitivity": 1.5,
                "assistKey_0": 350,
                "assistKeyAction_0": "home"
              }
            }
        """.trimIndent()
        val overCapRes = ConfigBackupCodec.decode(overDeviceCapJson, maxSwitchKeyCode = 318) as ConfigImportResult.Success
        assertEquals(ConfigImportConfirmation.PARTIAL_IGNORED, overCapRes.confirmationKind)
        assertEquals(mapOf("sensitivity" to 1.5f), overCapRes.settings)
        assertEquals(2, overCapRes.ignoredKeyCount)

        // 3. Invalid key type/value also drops its paired valid action.
        val badKeyWithValidActionJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "sensitivity": 1.5,
                "assistKey_0": 0,
                "assistKeyAction_0": "home"
              }
            }
        """.trimIndent()
        val badKeyRes = ConfigBackupCodec.decode(badKeyWithValidActionJson) as ConfigImportResult.Success
        assertEquals(mapOf("sensitivity" to 1.5f), badKeyRes.settings)
        assertEquals(2, badKeyRes.ignoredKeyCount)

        // 4. Explicit duplicate between two slots keeps earlier slot + action and drops later slot + action.
        val explicitDupJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "assistKey_0": 200,
                "assistKeyAction_0": "back",
                "assistKey_2": 200,
                "assistKeyAction_2": "home"
              }
            }
        """.trimIndent()
        val dupRes = ConfigBackupCodec.decode(explicitDupJson) as ConfigImportResult.Success
        assertEquals(ConfigImportConfirmation.PARTIAL_IGNORED, dupRes.confirmationKind)
        assertEquals(mapOf("assistKey_0" to 200, "assistKeyAction_0" to "back"), dupRes.settings)
        assertEquals(2, dupRes.ignoredKeyCount)

        // 5. Three-way cascade on default key 139 drops all conflicting slots and paired actions.
        val cascadeJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "sensitivity": 1.8,
                "assistKey_0": 139,
                "assistKeyAction_0": "back",
                "assistKey_1": 139,
                "assistKeyAction_1": "home",
                "assistKey_2": 139,
                "assistKeyAction_2": "wechat"
              }
            }
        """.trimIndent()
        val cascadeRes = ConfigBackupCodec.decode(cascadeJson) as ConfigImportResult.Success
        assertEquals(mapOf("sensitivity" to 1.8f), cascadeRes.settings)
        assertEquals(6, cascadeRes.ignoredKeyCount)

        // 6. Valid action-only backup (no assistKey_0 present) is preserved cleanly.
        val actionOnlyJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "assistKeyAction_0": "home"
              }
            }
        """.trimIndent()
        val actionOnlyRes = ConfigBackupCodec.decode(actionOnlyJson) as ConfigImportResult.Success
        assertEquals(ConfigImportConfirmation.NONE, actionOnlyRes.confirmationKind)
        assertEquals(mapOf("assistKeyAction_0" to "home"), actionOnlyRes.settings)

        // 7. Valid swapped keys (slot 0 <-> slot 1) are preserved cleanly with zero warnings.
        val swapJson = """
            {
              "format": "opentouchpad-config",
              "schemaVersion": 1,
              "settings": {
                "assistKey_0": 139,
                "assistKey_1": 138,
                "assistKeyAction_0": "home",
                "assistKeyAction_1": "click"
              }
            }
        """.trimIndent()
        val swapRes = ConfigBackupCodec.decode(swapJson) as ConfigImportResult.Success
        assertEquals(ConfigImportConfirmation.NONE, swapRes.confirmationKind)
        assertEquals(0, swapRes.ignoredKeyCount)
        assertEquals(139, swapRes.settings["assistKey_0"])
        assertEquals(138, swapRes.settings["assistKey_1"])
        assertEquals("home", swapRes.settings["assistKeyAction_0"])
        assertEquals("click", swapRes.settings["assistKeyAction_1"])

        // 8. sanitizeEntries enforces the same pairing rule directly (for applyPortableSnapshot callers).
        val directSanitized = ConfigBackupCodec.sanitizeEntries(
            mapOf("sensitivity" to 1.5f, "assistKey_0" to 139, "assistKeyAction_0" to "home"),
        )
        assertEquals(mapOf("sensitivity" to 1.5f), directSanitized)
    }
}
