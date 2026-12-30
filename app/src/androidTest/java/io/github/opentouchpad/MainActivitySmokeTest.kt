package io.github.opentouchpad

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Insets
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.widget.ImageView
import java.io.File
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.SharedPreferences
import android.view.WindowManager
import android.view.MotionEvent
import android.view.WindowInsets
import io.github.opentouchpad.service.HotPrefsCache
import io.github.opentouchpad.service.eventRawX
import io.github.opentouchpad.service.eventRawY
import io.github.opentouchpad.service.motionEventTimeNs
import io.github.opentouchpad.service.trySetOverlayTouchable
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.opentouchpad.settings.SettingsUiKit
import io.github.opentouchpad.settings.SafeAreaInsets
import io.github.opentouchpad.settings.buttonModeLabel
import io.github.opentouchpad.settings.buttonModePillRes
import io.github.opentouchpad.settings.extractSafeAreaInsets
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 轻量级 GMD（Gradle Managed Devices, Pixel 6 API 35 aosp-atd）端到端冒烟测试：
 * 通过确定性 View Tag 校验核心启动、Edge-to-Edge Insets、惰性卡片展开/折叠、
 * 双树主题快速切换、recreate/onTrimMemory 生命周期恢复、按钮/环形编辑器及保活弹窗。
 */
@RunWith(AndroidJUnit4::class)
class MainActivitySmokeTest {

    @Test
    @Suppress("DEPRECATION")
    fun safeAreaPreservesSystemBarInsetsOnEverySupportedEmulator() {
        val expected = SafeAreaInsets(4, 29, 12, 21)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insets = WindowInsets.Builder()
                .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, 29, 0, 0))
                .setInsets(WindowInsets.Type.navigationBars(), Insets.of(4, 0, 12, 21))
                .setVisible(WindowInsets.Type.systemBars(), true)
                .build()
            assertEquals(expected, extractSafeAreaInsets(insets))
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val insets = WindowInsets.Builder()
                .setSystemWindowInsets(Insets.of(4, 29, 12, 21))
                .build()
            assertEquals(expected, extractSafeAreaInsets(insets))
        } else {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                instrumentation.waitForIdleSync()
                scenario.onActivity { activity ->
                    val rootInsets = requireNotNull(activity.window.decorView.rootWindowInsets)
                    val insets = rootInsets.consumeDisplayCutout().replaceSystemWindowInsets(4, 29, 12, 21)
                    assertEquals(expected, extractSafeAreaInsets(insets))
                }
            }
        }
    }

    @Test
    fun fixedButtonModesResolveTheirOwnLabelsAndPills() {
        val modes = listOf(
            Triple(4, R.string.btn_mode_4, R.string.btn_mode_pill_4),
            Triple(8, R.string.btn_mode_8, R.string.btn_mode_pill_8),
            Triple(12, R.string.btn_mode_12, R.string.btn_mode_pill_12),
            Triple(16, R.string.btn_mode_16, R.string.btn_mode_pill_16),
            Triple(18, R.string.btn_mode_18, R.string.btn_mode_pill_18),
        )
        for ((count, labelRes, pillRes) in modes) {
            assertEquals(targetContext.getString(labelRes), buttonModeLabel(targetContext, count))
            assertEquals(pillRes, buttonModePillRes(count))
        }
    }

    @Test
    fun dynamicSettingsThemePreservesExplicitAccentColors() {
        val rgb = 0x002266AA
        val argb = 0xCC448822.toInt()
        val defaultTheme = resolveSettingsTheme(targetContext, isDark = false, isDynamic = true)

        assertEquals(0xFF2266AA.toInt(), resolveSettingsTheme(targetContext, false, true, rgb).accentColor)
        assertEquals(argb, resolveSettingsTheme(targetContext, true, true, argb).accentColor)
        assertEquals(0xFF, defaultTheme.accentColor ushr 24)
    }

    private val instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    private val targetContext: Context
        get() = instrumentation.targetContext

    @Before
    fun setUp() {
        resetAppState()
    }

    @After
    fun tearDown() {
        resetAppState()
    }

    private fun resetAppState() {
        targetContext.getSharedPreferences("opentouchpad", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        SettingsUiKit.resetCardExpansionState()
    }

    private fun waitForIdle() {
        instrumentation.waitForIdleSync()
    }

    private fun waitForCondition(
        scenario: ActivityScenario<MainActivity>,
        timeoutMs: Long = 3_000L,
        predicate: (MainActivity) -> Boolean,
    ): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            waitForIdle()
            var satisfied = false
            scenario.onActivity { activity ->
                satisfied = predicate(activity)
            }
            if (satisfied) return true
            SystemClock.sleep(50L)
        }
        return false
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : View> Activity.requireTag(tag: String): T {
        val view = window.decorView.findViewWithTag<View>(tag)
        assertNotNull("Expected view with tag '$tag' to exist in view hierarchy", view)
        return view as T
    }

    private fun clickTag(scenario: ActivityScenario<MainActivity>, tag: String) {
        scenario.onActivity { activity ->
            val v = activity.requireTag<View>(tag)
            assertTrue("Expected view with tag '$tag' to be clickable", v.isClickable)
            v.performClick()
        }
        waitForIdle()
    }

    private fun findText(root: View, text: String): TextView? {
        if (root is TextView && root.text.toString() == text) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findText(root.getChildAt(index), text)?.let { return it }
            }
        }
        return null
    }

    private fun clickTextRow(scenario: ActivityScenario<MainActivity>, text: String) {
        scenario.onActivity { activity ->
            var view: View? = findText(activity.window.decorView, text)
            while (view != null && !view.isClickable) view = view.parent as? View
            assertNotNull("Expected a clickable row for '$text'", view)
            view?.performClick()
        }
        waitForIdle()
    }

    private fun findEditText(root: View): android.widget.EditText? {
        if (root is android.widget.EditText) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findEditText(root.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun findGestureOverlay(root: View): android.gesture.GestureOverlayView? {
        if (root is android.gesture.GestureOverlayView) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findGestureOverlay(root.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun dispatchOverlayStroke(
        overlay: android.gesture.GestureOverlayView,
        points: List<Pair<Float, Float>>,
        cancel: Boolean = false,
    ) {
        require(points.size >= 2)
        val downTime = SystemClock.uptimeMillis()
        val first = points.first()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, first.first, first.second, 0)
        try {
            overlay.dispatchTouchEvent(down)
        } finally {
            down.recycle()
        }
        for (i in 1 until points.size) {
            val p = points[i]
            val move = MotionEvent.obtain(
                downTime,
                downTime + i * 16L,
                MotionEvent.ACTION_MOVE,
                p.first,
                p.second,
                0,
            )
            try {
                overlay.dispatchTouchEvent(move)
            } finally {
                move.recycle()
            }
        }
        val last = points.last()
        val endAction = if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP
        val end = MotionEvent.obtain(
            downTime,
            downTime + points.size * 16L,
            endAction,
            last.first,
            last.second,
            0,
        )
        try {
            overlay.dispatchTouchEvent(end)
        } finally {
            end.recycle()
        }
    }

    private fun selectDialogItem(scenario: ActivityScenario<MainActivity>, index: Int) {
        scenario.onActivity { activity ->
            val dialog = requireNotNull(activity.activeDialogForTest)
            val list = dialog.listView
            val item = list.getChildAt(index)
            assertNotNull("Expected dialog item $index to be visible", item)
            list.performItemClick(item, index, list.adapter.getItemId(index))
        }
        waitForIdle()
    }

    @Test
    fun accessibilityAssistanceSettingsDialogsAreTrackedAndConfigurable() {
        val prefs = Prefs(targetContext)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            clickTag(scenario, "card_header_accessibility_assist")
            clickTextRow(scenario, targetContext.getString(R.string.assist_snap))
            assertTrue(prefs.featureEnabled("snap"))
            assertEquals(AssistSnapConfig.DEFAULT_STRENGTH, prefs.assistSnapStrength)
            assertEquals(AssistSnapConfig.DEFAULT_BRAKE, prefs.assistSnapBrake)
            assertEquals(AssistSnapConfig.DEFAULT_RADIUS_DP, prefs.assistSnapRadiusDp)
            assertTrue(prefs.assistSnapHighlight)
            clickTextRow(scenario, targetContext.getString(R.string.set_assist_snap_highlight))
            assertFalse(prefs.assistSnapHighlight)
            clickTextRow(scenario, targetContext.getString(R.string.set_assist_snap_highlight))
            assertTrue(prefs.assistSnapHighlight)
            scenario.onActivity { activity ->
                val card = requireNotNull(activity.window.decorView.findViewWithTag<View>("card_content_accessibility_assist"))
                fun findSeek(titleRes: Int): android.widget.SeekBar {
                    val expected = activity.getString(titleRes)
                    fun walk(v: View): android.widget.SeekBar? {
                        if (v is android.widget.SeekBar && v.contentDescription == expected) return v
                        if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))?.let { return it }
                        return null
                    }
                    return requireNotNull(walk(card)) { "Missing slider for $expected" }
                }
                findSeek(R.string.set_assist_snap_strength).progress = 90
                findSeek(R.string.set_assist_snap_brake).progress = 65
                findSeek(R.string.set_assist_snap_radius).progress = 18
            }
            waitForIdle()
            assertEquals(90, prefs.assistSnapStrength)
            assertEquals(65, prefs.assistSnapBrake)
            assertEquals(18, prefs.assistSnapRadiusDp)
            clickTextRow(scenario, targetContext.getString(R.string.assist_snap))
            assertFalse(prefs.featureEnabled("snap"))

            for (key in listOf("dwell", "relay", "gyro", "adaptive", "advanced_haptics", "gestures", "talkback")) {
                val label = when (key) {
                    "dwell" -> R.string.assist_dwell
                    "relay" -> R.string.assist_relay
                    "gyro" -> R.string.assist_gyro
                    "adaptive" -> R.string.assist_adaptive
                    "advanced_haptics" -> R.string.assist_haptics
                    "gestures" -> R.string.assist_gestures
                    else -> R.string.assist_talkback
                }
                clickTextRow(scenario, targetContext.getString(label))
                assertTrue(prefs.featureEnabled(key))
                clickTextRow(scenario, targetContext.getString(label))
                assertFalse(prefs.featureEnabled(key))
            }

            scenario.onActivity { activity ->
                val seek = activity.window.decorView.findViewWithTag<View>("card_content_accessibility_assist")
                    ?.let { root ->
                        fun find(v: View): android.widget.SeekBar? {
                            if (v is android.widget.SeekBar && v.contentDescription == activity.getString(R.string.assist_dwell_delay)) return v
                            if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
                            return null
                        }
                        find(root)
                    }
                requireNotNull(seek).progress = 700
            }
            waitForIdle()
            assertEquals(1200, prefs.dwellDelayMs)

            clickTextRow(scenario, targetContext.getString(R.string.assist_two_finger_entry))
            assertTrue(prefs.gestureTwoFingerEntryEnabled)
            clickTextRow(scenario, targetContext.getString(R.string.assist_two_finger_entry))
            assertFalse(prefs.gestureTwoFingerEntryEnabled)

            clickTextRow(scenario, targetContext.getString(R.string.assist_switch_config))
            selectDialogItem(scenario, 0)
            scenario.onActivity { activity ->
                val dialog = requireNotNull(activity.activeDialogForTest)
                requireNotNull(findEditText(dialog.window!!.decorView)).setText("0")
                dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            }
            waitForIdle()

            clickTextRow(scenario, targetContext.getString(R.string.assist_switch_config))
            selectDialogItem(scenario, 0)
            scenario.onActivity { activity ->
                val dialog = requireNotNull(activity.activeDialogForTest)
                requireNotNull(findEditText(dialog.window!!.decorView)).setText("200")
                dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            }
            waitForIdle()
            selectDialogItem(scenario, 0)
            assertEquals("click", prefs.switchAction(0))
            assertEquals(200, prefs.switchKey(0))

            // Cancelling action picker must not persist the entered key code.
            clickTextRow(scenario, targetContext.getString(R.string.assist_switch_config))
            selectDialogItem(scenario, 0)
            scenario.onActivity { activity ->
                val dialog = requireNotNull(activity.activeDialogForTest)
                requireNotNull(findEditText(dialog.window!!.decorView)).setText("205")
                dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            }
            waitForIdle()
            scenario.onActivity { activity ->
                val picker = requireNotNull(activity.activeDialogForTest)
                picker.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
            }
            waitForIdle()
            assertEquals(200, prefs.switchKey(0))
            assertEquals("click", prefs.switchAction(0))

            // Duplicate key already assigned to slot 1 is rejected before opening action picker.
            clickTextRow(scenario, targetContext.getString(R.string.assist_switch_config))
            selectDialogItem(scenario, 0)
            scenario.onActivity { activity ->
                val dialog = requireNotNull(activity.activeDialogForTest)
                requireNotNull(findEditText(dialog.window!!.decorView)).setText(prefs.switchKey(1).toString())
                dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            }
            waitForIdle()
            scenario.onActivity { activity -> assertNull(activity.activeDialogForTest) }
            assertEquals(200, prefs.switchKey(0))
            assertEquals("click", prefs.switchAction(0))

            clickTextRow(scenario, targetContext.getString(R.string.assist_record))
            scenario.onActivity { activity ->
                val dialog = requireNotNull(activity.activeDialogForTest)
                dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            }
            waitForIdle()

            val gestureName = "smoke-gesture"
            clickTextRow(scenario, targetContext.getString(R.string.assist_record))
            scenario.onActivity { activity ->
                val dialog = requireNotNull(activity.activeDialogForTest)
                requireNotNull(findEditText(dialog.window!!.decorView)).setText(gestureName)
                dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            }
            waitForIdle()
            selectDialogItem(scenario, 0)
            scenario.onActivity { activity ->
                val dialog = requireNotNull(activity.activeDialogForTest)
                assertTrue(dialog.isShowing)
                dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
            }
            waitForIdle()

            clickTextRow(scenario, targetContext.getString(R.string.assist_manage))
            scenario.onActivity { activity -> assertNull(activity.activeDialogForTest) }

            val storedGestureName = "menu-gesture-${SystemClock.uptimeMillis()}"
            val storedGesture = android.gesture.Gesture().apply {
                addStroke(android.gesture.GestureStroke(arrayListOf(
                    android.gesture.GesturePoint(0f, 0f, 0L),
                    android.gesture.GesturePoint(100f, 0f, 30L),
                    android.gesture.GesturePoint(100f, 100f, 60L),
                )))
            }
            try {
                assertTrue(GestureShortcuts.save(targetContext, storedGestureName, storedGesture))
                val gestureIndex = GestureShortcuts.names(targetContext).indexOf(storedGestureName)
                assertTrue(gestureIndex >= 0)
                clickTextRow(scenario, targetContext.getString(R.string.assist_manage))
                selectDialogItem(scenario, gestureIndex)
                selectDialogItem(scenario, 0)
                selectDialogItem(scenario, 0)
                assertEquals("click", prefs.gestureAction(storedGestureName))

                clickTextRow(scenario, targetContext.getString(R.string.assist_manage))
                selectDialogItem(scenario, gestureIndex)
                selectDialogItem(scenario, 1)
                assertFalse(GestureShortcuts.names(targetContext).contains(storedGestureName))
                assertNull(prefs.gestureAction(storedGestureName))
            } finally {
                GestureShortcuts.remove(targetContext, storedGestureName, prefs)
            }
        }
    }

    @Test
    fun recordingGestureWithRealMotionEventsSavesImmediatelyAndEnforcesThreshold() {
        val prefs = Prefs(targetContext)
        val gestureName = "recorded-l-${SystemClock.uptimeMillis()}"
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                clickTag(scenario, "card_header_accessibility_assist")
                clickTextRow(scenario, targetContext.getString(R.string.assist_record))
                scenario.onActivity { activity ->
                    val dialog = requireNotNull(activity.activeDialogForTest)
                    requireNotNull(findEditText(dialog.window!!.decorView)).setText(gestureName)
                    dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
                }
                waitForIdle()
                // Choose index 2 ("back") in chooseAssistAction.
                selectDialogItem(scenario, 2)

                assertTrue(
                    "Recorder GestureOverlayView should be laid out",
                    waitForCondition(scenario) { activity ->
                        val dialog = activity.activeDialogForTest ?: return@waitForCondition false
                        val overlay = findGestureOverlay(dialog.window!!.decorView) ?: return@waitForCondition false
                        dialog.isShowing && overlay.isShown && overlay.width > 0 && overlay.height > 0
                    },
                )

                scenario.onActivity { activity ->
                    val dialog = requireNotNull(activity.activeDialogForTest)
                    val overlay = requireNotNull(findGestureOverlay(dialog.window!!.decorView))
                    val saveBtn = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
                    val d = activity.resources.displayMetrics.density

                    val validLStroke = listOf(
                        24f * d to 24f * d,
                        24f * d to 74f * d,
                        24f * d to 124f * d,
                        74f * d to 124f * d,
                        124f * d to 124f * d,
                    )
                    // 24dp exceeds gestureStrokeLengthThreshold (20dp) but is below the 40dp recording minimum.
                    val shortStroke = listOf(
                        24f * d to 24f * d,
                        36f * d to 24f * d,
                        48f * d to 24f * d,
                    )

                    // 1. Short stroke (< 40dp) is rejected on Save without dismissing or writing storage/binding.
                    dispatchOverlayStroke(overlay, shortStroke)
                    saveBtn.performClick()
                    assertTrue("Short stroke must keep recorder dialog open", dialog.isShowing)
                    assertFalse(GestureShortcuts.names(targetContext).contains(gestureName))
                    assertNull(prefs.gestureAction(gestureName))

                    // 2. Valid stroke stays visible on lift; starting a canceled redraw clears the old stroke.
                    dispatchOverlayStroke(overlay, validLStroke)
                    assertFalse("Completed stroke must remain visible before Save", overlay.gesturePath.isEmpty)
                    dispatchOverlayStroke(
                        overlay,
                        listOf(30f * d to 30f * d, 80f * d to 30f * d, 80f * d to 80f * d),
                        cancel = true,
                    )
                    assertTrue("Canceled redraw should clear overlay path", overlay.gesturePath.isEmpty)
                    saveBtn.performClick()
                    assertTrue("Canceled redraw must clear old stroke and keep dialog open", dialog.isShowing)
                    assertFalse(GestureShortcuts.names(targetContext).contains(gestureName))
                    assertNull(prefs.gestureAction(gestureName))

                    // 3. Valid stroke followed by a short redraw overwrites old value and fails 40dp check.
                    dispatchOverlayStroke(overlay, validLStroke)
                    assertFalse(overlay.gesturePath.isEmpty)
                    dispatchOverlayStroke(overlay, listOf(30f * d to 30f * d, 38f * d to 30f * d, 44f * d to 30f * d))
                    saveBtn.performClick()
                    assertTrue("Short redraw must overwrite previous valid stroke", dialog.isShowing)
                    assertFalse(GestureShortcuts.names(targetContext).contains(gestureName))
                    assertNull(prefs.gestureAction(gestureName))

                    // 4. Redrawing a valid >= 40dp L-shape and clicking Save immediately succeeds without waiting.
                    dispatchOverlayStroke(overlay, validLStroke)
                    assertFalse("Valid stroke must stay visible while clicking Save", overlay.gesturePath.isEmpty)
                    saveBtn.performClick()
                    assertFalse("Valid stroke should save and dismiss immediately", dialog.isShowing)
                }
                waitForIdle()

                assertTrue(GestureShortcuts.names(targetContext).contains(gestureName))
                assertTrue(GestureShortcuts.hasTemplates(targetContext))
                assertEquals("back", prefs.gestureAction(gestureName))
                val queryPoints = listOf(0f to 0f, 0f to 160f, 160f to 160f)
                assertEquals(gestureName, GestureShortcuts.match(queryPoints))
                assertEquals(gestureName, GestureShortcuts.match(targetContext, queryPoints))
                assertEquals(gestureName, GestureShortcuts.matchBound(targetContext, queryPoints, prefs))
            }
        } finally {
            GestureShortcuts.remove(targetContext, gestureName, prefs)
        }
    }

    @Test
    fun unboundGestureAfterResetAndImportShowsUnassignedAndCanRebindToHome() {
        val prefs = Prefs(targetContext)
        val gestureName = "rebind-gesture-${SystemClock.uptimeMillis()}"
        val shape = android.gesture.Gesture().apply {
            addStroke(android.gesture.GestureStroke(arrayListOf(
                android.gesture.GesturePoint(0f, 0f, 0L),
                android.gesture.GesturePoint(0f, 120f, 30L),
                android.gesture.GesturePoint(120f, 120f, 60L),
            )))
        }
        try {
            assertTrue(GestureShortcuts.save(targetContext, gestureName, shape))
            prefs.setGestureAction(gestureName, "click")
            prefs.resetAll()
            assertTrue(GestureShortcuts.names(targetContext).contains(gestureName))
            assertNull(prefs.gestureAction(gestureName))

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                clickTag(scenario, "card_header_accessibility_assist")
                val gestureIndex = GestureShortcuts.names(targetContext).indexOf(gestureName)
                assertTrue(gestureIndex >= 0)

                // Manage dialog displays Unassigned for unbound shape and allows rebinding explicitly to Home.
                clickTextRow(scenario, targetContext.getString(R.string.assist_manage))
                scenario.onActivity { activity ->
                    val dialog = requireNotNull(activity.activeDialogForTest)
                    val rowText = dialog.listView.adapter.getItem(gestureIndex).toString()
                    assertTrue("Expected gesture name in '$rowText'", rowText.contains(gestureName))
                    assertTrue(
                        "Expected unassigned label in '$rowText'",
                        rowText.contains(targetContext.getString(R.string.act_none)),
                    )
                }
                selectDialogItem(scenario, gestureIndex)
                selectDialogItem(scenario, 0)
                // Choose index 3 ("home") in chooseAssistAction.
                selectDialogItem(scenario, 3)
                assertEquals("home", prefs.gestureAction(gestureName))

                clickTextRow(scenario, targetContext.getString(R.string.assist_manage))
                scenario.onActivity { activity ->
                    val dialog = requireNotNull(activity.activeDialogForTest)
                    val rowText = dialog.listView.adapter.getItem(gestureIndex).toString()
                    assertTrue(
                        "Expected Home label after explicit rebind in '$rowText'",
                        rowText.contains(targetContext.getString(R.string.act_home)),
                    )
                    dialog.dismiss()
                }
                waitForIdle()

                // Missing-binding JSON import clears binding while preserving shape for UI rebinding.
                assertTrue(prefs.applyPortableSnapshot(mapOf("assist_gestures" to true)))
                assertTrue(GestureShortcuts.names(targetContext).contains(gestureName))
                assertNull(prefs.gestureAction(gestureName))

                clickTextRow(scenario, targetContext.getString(R.string.assist_manage))
                selectDialogItem(scenario, gestureIndex)
                selectDialogItem(scenario, 0)
                selectDialogItem(scenario, 0)
                assertEquals("click", prefs.gestureAction(gestureName))
            }
        } finally {
            GestureShortcuts.remove(targetContext, gestureName, prefs)
        }
    }

    @Test
    fun precisionPreferencesClampRefreshRoundTripAndResetAcrossInstances() {
        val writer = Prefs(targetContext)
        val reader = Prefs(targetContext)
        var clears = 0
        val cache = HotPrefsCache(onSmoothingChanged = { clears++ })
        fun assertDefaults() {
            cache.refreshPointer(reader)
            assertEquals(0, cache.cursorStartDeadzoneDp)
            assertEquals(14, cache.pointerSmoothingMs)
            assertTrue(cache.pointerSmoothingDragOnly)
            assertEquals(0.35f, cache.dragPrecisionFloor, 0f)
            assertEquals(96, cache.dragEndSettleMs)
            assertEquals(140, cache.dragLockDropGuardMs)
        }
        assertDefaults()
        assertEquals(0, clears)
        writer.cursorStartDeadzoneDp = 9
        writer.pointerSmoothingMs = -2
        writer.pointerSmoothingDragOnly = false
        writer.dragPrecisionPercent = 107
        writer.dragEndSettleMs = -1
        writer.dragLockDropGuardMs = 222
        cache.refreshPointer(reader)
        assertEquals(6, cache.cursorStartDeadzoneDp)
        assertEquals(0, cache.pointerSmoothingMs)
        assertFalse(cache.pointerSmoothingDragOnly)
        assertEquals(1f, cache.dragPrecisionFloor, 0f)
        assertEquals(0, cache.dragEndSettleMs)
        assertEquals(200, cache.dragLockDropGuardMs)
        assertEquals(1, clears)
        val snapshot = reader.exportPortableSnapshot()
        assertEquals(false, snapshot["pointerSmoothingDragOnly"])
        assertEquals(0, snapshot["dragEndSettleMs"])
        assertTrue(writer.applyPortableSnapshot(mapOf("sensitivity" to 1.5f)))
        assertDefaults()
        assertTrue(writer.applyPortableSnapshot(snapshot))
        cache.refreshPointer(reader)
        assertEquals(0, cache.pointerSmoothingMs)
        assertEquals(0, cache.dragEndSettleMs)
        assertFalse(cache.pointerSmoothingDragOnly)
        writer.resetAll()
        assertDefaults()
        assertEquals(4, clears)
    }

    @Test
    fun twoFingerTimingControlsStayVisibleAndRoundTripIndependently() {
        val prefs = Prefs(targetContext).apply {
            padDragLockGestureEnabled = false
            longPressMs = 900
            padDragLockExtraHoldMs = 650
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForIdle()
            scenario.onActivity { activity ->
                assertTrue(activity.requireTag<View>("two_finger_guide").isShown)
                for (spec in twoFingerSliders.values) {
                    val row = activity.requireTag<ViewGroup>(spec.key)
                    assertTrue(row.isShown)
                    val bar = (0 until row.childCount).map { row.getChildAt(it) }.filterIsInstance<SeekBar>().single()
                    assertEquals((spec.default - spec.range.first) / spec.step, bar.progress)
                    assertEquals((spec.range.last - spec.range.first) / spec.step, bar.max)
                    bar.progress = 1
                }
                assertEquals(9, prefs.twoFingerHandSizeDp)
                assertEquals(28, prefs.twoFingerSpacingDp)
                assertEquals(TwoFingerOrientation.HORIZONTAL, prefs.twoFingerOrientation)
                activity.requireTag<View>("two_vertical").performClick()
                assertEquals(TwoFingerOrientation.VERTICAL, prefs.twoFingerOrientation)
                activity.requireTag<View>("two_horizontal").performClick()
                assertEquals(TwoFingerOrientation.HORIZONTAL, prefs.twoFingerOrientation)
                activity.requireTag<View>("two_vertical").performClick()
                prefs.previewTwoFingerHandSizeDp(120)
                assertEquals(120, Prefs(targetContext).twoFingerHandSizeDp)
                prefs.twoFingerHandSizeDp = 80
                assertEquals(900, prefs.longPressMs)
                assertEquals(650, prefs.padDragLockExtraHoldMs)
                val cache = HotPrefsCache()
                cache.refreshForKey(prefs, "twoFingerLongPressMs")
                assertEquals(80, cache.twoFingerHandSizeDp)
                assertEquals(28, cache.twoFingerSpacingDp)
                assertEquals(TwoFingerOrientation.VERTICAL, cache.twoFingerOrientation)
                assertEquals(200, cache.twoFingerLongPressMs)
            }
        }
        val snapshot = prefs.exportPortableSnapshot()
        assertTrue(prefs.applyPortableSnapshot(mapOf("longPressMs" to 800)))
        assertEquals(40, prefs.twoFingerHandSizeDp)
        assertEquals(64, prefs.twoFingerSpacingDp)
        assertEquals(TwoFingerOrientation.HORIZONTAL, prefs.twoFingerOrientation)
        assertEquals(450, prefs.twoFingerLongPressMs)
        assertTrue(prefs.applyPortableSnapshot(snapshot))
        assertEquals(80, prefs.twoFingerHandSizeDp)
        assertEquals(28, prefs.twoFingerSpacingDp)
        assertEquals(TwoFingerOrientation.VERTICAL, prefs.twoFingerOrientation)
        assertEquals(200, prefs.twoFingerLongPressMs)
    }

    @Test
    fun cursorPrecisionSlidersUseVisibleStepsAndRememberHiddenScope() {
        val prefs = Prefs(targetContext)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForIdle()
            clickTag(scenario, "card_header_cursor")
            scenario.onActivity { activity ->
                fun seek(key: String): SeekBar {
                    val row = activity.requireTag<ViewGroup>(key)
                    return (0 until row.childCount).map { row.getChildAt(it) }.filterIsInstance<SeekBar>().single()
                }
                val scope = activity.requireTag<View>("pointerSmoothingDragOnly")
                val smoothing = seek("pointerSmoothingMs")
                assertEquals(7, smoothing.progress)
                assertEquals(View.VISIBLE, scope.visibility)
                scope.performClick()
                assertFalse(prefs.pointerSmoothingDragOnly)
                smoothing.progress = 0
                assertEquals(0, prefs.pointerSmoothingMs)
                assertEquals(View.GONE, scope.visibility)
                smoothing.progress = 9
                assertEquals(18, prefs.pointerSmoothingMs)
                assertEquals(View.VISIBLE, scope.visibility)
                assertFalse(prefs.pointerSmoothingDragOnly)

                seek("dragHandSize").progress = 40
                seek("dragHandOpacity").progress = 0
                assertEquals(DRAG_HAND_MIN_DP + 40, prefs.dragHandSizeDp)
                assertEquals(0, prefs.dragHandOpacityPercent)
                seek("dragHandOpacity").progress = 65
                assertEquals(65, prefs.dragHandOpacityPercent)

                seek("cursorStartDeadzoneDp").progress = 4
                seek("dragPrecisionPercent").apply { progress = max }
                seek("dragEndSettleMs").progress = 5
                seek("dragLockDropGuardMs").progress = 3
                assertEquals(4, prefs.cursorStartDeadzoneDp)
                assertEquals(100, prefs.dragPrecisionPercent)
                assertEquals(40, prefs.dragEndSettleMs)
                assertEquals(30, prefs.dragLockDropGuardMs)
            }
        }
    }

    @Test
    fun precisionFloorSurvivesPreferencesAndHotRefresh() {
        val prefs = Prefs(targetContext)
        val cache = HotPrefsCache()
        prefs.pointerAccelEnabled = true
        for (value in listOf(10, 25, 35, 50, 100, 110)) {
            prefs.pointerAccelMinPercent = value
            cache.refreshPointer(prefs)
            assertEquals(value.coerceIn(25, 100), prefs.pointerAccelMinPercent)
            assertEquals(value.coerceIn(25, 100) / 100f, cache.pointerAccelMinMul, 0f)
        }
    }

    @Test
    fun pageCachesFollowImportsAndResetAcrossPreferenceInstances() {
        val writer = Prefs(targetContext)
        val observer = Prefs(targetContext)
        val actions = listOf(PadAction.MOVE_PANEL, PadAction.HOME, PadAction.BACK, PadAction.CLICK)
        writer.buttonCount = 4
        writer.setButtonsFor(4, actions)
        val snapshot = writer.exportPortableSnapshot()
        assertEquals(actions, observer.buttonsFor(4))
        writer.customLayoutEnabled = true
        writer.applyButtonPageCount(2)
        val changed = CUSTOM_DEFAULT_CONFIG.withCount(CustomEdge.TOP, CUSTOM_DEFAULT_CONFIG.topCount + 1)
        writer.setCustomLayoutForPage(0, changed)
        assertEquals(changed, observer.activeCustomLayout)
        assertEquals(2, observer.buttonPages().size)
        assertTrue(writer.applyPortableSnapshot(snapshot))
        for (prefs in listOf(writer, observer)) {
            assertNull(prefs.activeCustomLayout)
            assertEquals(listOf(actions), prefs.buttonPages())
            assertEquals(actions, prefs.buttonsFor(4))
        }
        writer.resetAll()
        for (prefs in listOf(writer, observer)) {
            assertEquals(DEFAULT_BUTTONS_16, prefs.buttons)
            assertEquals(DEFAULT_BUTTONS_4, prefs.buttonsFor(4))
            assertEquals(CUSTOM_DEFAULT_CONFIG, prefs.customLayoutForPage(0))
        }
    }

    @Test
    fun pointerCoordinatesStayInScreenSpaceAfterViewOffset() {
        val ids = arrayOf(4, 7)
        val pointers = Array(2) { i -> MotionEvent.PointerProperties().apply { id = ids[i] } }
        val coords = Array(2) { i ->
            MotionEvent.PointerCoords().apply {
                x = 100f + 35f * i
                y = 200f - 20f * i
            }
        }
        val event = MotionEvent.obtain(
            100L, 125L, MotionEvent.ACTION_MOVE, 2, pointers, coords,
            0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        try {
            event.offsetLocation(-60f, -80f)
            val index = event.findPointerIndex(7)
            assertEquals(75f, event.getX(index), 0.001f)
            assertEquals(135f, eventRawX(event, index), 0.001f)
            assertEquals(180f, eventRawY(event, index), 0.001f)
            assertEquals(100f, eventRawX(event, 0), 0.001f)
            assertEquals(200f, eventRawY(event, 0), 0.001f)
            assertEquals(125_000_000L, motionEventTimeNs(event))
        } finally {
            event.recycle()
        }
    }

    @Test
    fun everyActionResolvesItsLabelIconAndRadialLabel() {
        for (action in PadAction.entries) {
            assertTrue(action.id, targetContext.getString(action.labelRes).isNotBlank())
            assertTrue(action.id, targetContext.getString(radialItemLabelRes(action)).isNotBlank())
            assertNotNull(action.id, targetContext.getDrawable(action.iconRes))
        }
    }

    @Test
    fun disconnectedNotificationOpensSettingsDirectlyWithoutPermission() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 31)
        org.junit.Assume.assumeTrue(TouchpadService.instance == null)
        org.junit.Assume.assumeFalse(AccessibilityKeepAlive.hasWriteSecureSettings(targetContext))
        val notification = KeepAliveService.buildKeepAliveNotification(targetContext, Prefs(targetContext))
        val action = notification.actions.first()
        assertEquals(targetContext.getString(R.string.notification_action_settings), action.title.toString())
        if (android.os.Build.VERSION.SDK_INT >= 31) assertTrue(action.actionIntent?.isActivity == true)
    }

    @Test
    fun backgroundSavedAfterRecreationRefreshesVisibleScreen() = verifyLateSave(stopped = false)

    @Test
    fun backgroundSavedWhileStoppedRefreshesOnReturn() = verifyLateSave(stopped = true)

    private fun verifyLateSave(stopped: Boolean) {
        val manager = CustomBackgroundManager
        val source = File.createTempFile("settings", ".png", targetContext.cacheDir)
        try {
            manager.clearSettingsBg(targetContext)
            val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.BLUE)
            source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            bitmap.recycle()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val token = manager.beginSettingsBgSave()
                scenario.recreate()
                scenario.onActivity { assertNull(it.requireTag<ImageView>("settings_background").drawable) }
                if (stopped) scenario.moveToState(Lifecycle.State.CREATED)
                assertTrue(manager.saveBackgroundFromUri(
                    targetContext, Uri.fromFile(source), manager.getSettingsBgSaveFile(targetContext),
                    expectedEpoch = token,
                ))
                waitForIdle()
                if (stopped) scenario.moveToState(Lifecycle.State.RESUMED)
                assertTrue(waitForCondition(scenario) {
                    val view = it.requireTag<ImageView>("settings_background")
                    view.visibility == View.VISIBLE && view.drawable != null
                })
                lateinit var original: Bitmap
                scenario.onActivity {
                    original = (it.requireTag<ImageView>("settings_background").drawable as BitmapDrawable).bitmap
                }
                scenario.recreate()
                scenario.onActivity {
                    val view = it.requireTag<ImageView>("settings_background")
                    assertEquals(View.VISIBLE, view.visibility)
                    assertFalse(original.isRecycled)
                    assertTrue(original === (view.drawable as BitmapDrawable).bitmap)
                }
            }
        } finally {
            manager.clearSettingsBg(targetContext)
            source.delete()
        }
    }

    @Test
    fun coldStartAppliesInsetsAndRendersAllEightCardHeaders() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForIdle()
            scenario.onActivity { activity ->
                assertFalse(activity.isFinishing)
                assertFalse(activity.isDestroyed)

                val decor = activity.window.decorView
                assertTrue("DecorView must have positive width", decor.width > 0)
                assertTrue("DecorView must have positive height", decor.height > 0)

                val scroll = activity.findViewById<ScrollView>(R.id.settings_scroll)
                assertNotNull("Settings ScrollView must exist", scroll)
                assertTrue("ScrollView must have positive width", scroll.width > 0)
                assertTrue("ScrollView must have positive height", scroll.height > 0)

                ALL_CARD_IDS.forEach { cardId ->
                    val header = activity.requireTag<View>("card_header_$cardId")
                    assertEquals("Header '$cardId' should be visible", View.VISIBLE, header.visibility)
                    assertNotNull("Header '$cardId' should carry accessibility contentDescription", header.contentDescription)
                }

                DEFAULT_EXPANDED_CARD_IDS.forEach { cardId ->
                    val content = activity.requireTag<ViewGroup>("card_content_$cardId")
                    assertEquals("Default expanded card '$cardId' should be VISIBLE", View.VISIBLE, content.visibility)
                    assertTrue("Default expanded card '$cardId' should be inflated", content.childCount > 0)
                }

                DEFAULT_COLLAPSED_CARD_IDS.forEach { cardId ->
                    val content = activity.requireTag<ViewGroup>("card_content_$cardId")
                    assertEquals("Default collapsed card '$cardId' should start GONE", View.GONE, content.visibility)
                    assertEquals("Default collapsed card '$cardId' should stay lazy before first expand", 0, content.childCount)
                }
            }
        }
    }

    @Test
    fun expandAllAndCollapseAllInflatesEveryLazyCardWithoutCrash() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForIdle()

            clickTag(scenario, "btn_expand_all")
            val allExpanded = waitForCondition(scenario) { activity ->
                ALL_CARD_IDS.all { cardId ->
                    val content = activity.window.decorView.findViewWithTag<ViewGroup>("card_content_$cardId")
                    content != null && content.visibility == View.VISIBLE && content.childCount > 0
                }
            }
            assertTrue("All 8 lazy cards should expand and inflate after clicking btn_expand_all", allExpanded)

            clickTag(scenario, "btn_expand_all")
            val allCollapsed = waitForCondition(scenario) { activity ->
                ALL_CARD_IDS.all { cardId ->
                    val content = activity.window.decorView.findViewWithTag<ViewGroup>("card_content_$cardId")
                    content != null && content.visibility == View.GONE
                }
            }
            assertTrue("All 8 cards should collapse to GONE after second btn_expand_all click", allCollapsed)
        }
    }

    @Test
    fun cardChangesSurviveThemeCommitAndImmediateReversal() {
        Prefs(targetContext).themeMode = ThemeMode.LIGHT
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForIdle()
            scenario.onActivity { activity ->
                val previous = activity.findViewById<ScrollView>(R.id.settings_scroll)
                val host = previous.parent as ViewGroup
                activity.requireTag<View>("theme_mode_dark").performClick()
                assertEquals(2, host.childCount)
                previous.findViewWithTag<View>("card_header_cursor").performClick()
            }
            assertTrue(waitForCondition(scenario) { activity ->
                val current = activity.findViewById<ScrollView>(R.id.settings_scroll)
                val content = current.findViewWithTag<View>("card_content_cursor")
                (current.parent as ViewGroup).childCount == 1 &&
                    current.parent !is io.github.opentouchpad.settings.ThemeRevealController.RevealLayout &&
                    content.visibility == View.VISIBLE && content.alpha == 1f &&
                    content.layoutParams.height == ViewGroup.LayoutParams.WRAP_CONTENT
            })
            scenario.onActivity { activity ->
                val current = activity.findViewById<ScrollView>(R.id.settings_scroll)
                val host = current.parent as ViewGroup
                activity.requireTag<View>("theme_mode_light").performClick()
                val reveal = host.getChildAt(1)
                reveal.findViewWithTag<View>("card_header_cursor").performClick()
                reveal.findViewWithTag<View>("theme_mode_dark").performClick()
            }
            assertTrue(waitForCondition(scenario) { activity ->
                val current = activity.findViewById<ScrollView>(R.id.settings_scroll)
                (current.parent as ViewGroup).childCount == 1 &&
                    current.findViewWithTag<View>("card_content_cursor").visibility == View.GONE
            })
        }
    }

    @Test
    fun rapidThemeSwitchingWithRevealCompletesCleanly() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForIdle()

            val sequence = listOf(
                ThemeMode.LIGHT,
                ThemeMode.DARK,
                ThemeMode.SYSTEM,
                ThemeMode.DARK,
                ThemeMode.LIGHT,
            )
            scenario.onActivity { activity ->
                sequence.forEach { mode ->
                    activity.requireTag<View>("theme_mode_${mode.id}").performClick()
                }
            }

            val settled = waitForCondition(scenario) { activity ->
                !activity.isFinishing &&
                    !activity.isDestroyed &&
                    Prefs(targetContext).themeMode == ThemeMode.LIGHT &&
                    activity.window.decorView.findViewWithTag<View>("card_header_appearance") != null &&
                    activity.window.decorView.findViewWithTag<View>("theme_mode_light") != null
            }
            assertTrue("Rapid theme reveal sequence should settle cleanly on ThemeMode.LIGHT", settled)
            assertEquals(ThemeMode.LIGHT, Prefs(targetContext).themeMode)
        }
    }

    @Test
    fun recreateAndTrimMemoryRecoverCleanly() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForIdle()
            clickTag(scenario, "btn_expand_all")
            assertTrue(
                "Cards should expand before scroll/recreate",
                waitForCondition(scenario) { activity ->
                    ALL_CARD_IDS.all { id ->
                        activity.window.decorView.findViewWithTag<ViewGroup>("card_content_$id")?.visibility == View.VISIBLE
                    }
                },
            )

            scenario.onActivity { activity ->
                val scroll = activity.findViewById<ScrollView>(R.id.settings_scroll)
                scroll.scrollTo(0, 400)
            }
            waitForIdle()

            scenario.recreate()
            waitForIdle()

            scenario.onActivity { activity ->
                assertFalse(activity.isFinishing)
                assertFalse(activity.isDestroyed)
                ALL_CARD_IDS.forEach { cardId ->
                    activity.requireTag<View>("card_header_$cardId")
                }
            }

            // Simulate backgrounding (onStop -> isActivityStarted = false) followed by TRIM_MEMORY_UI_HIDDEN
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.onActivity { activity ->
                activity.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            }
            scenario.moveToState(Lifecycle.State.RESUMED)
            waitForIdle()

            scenario.onActivity { activity ->
                assertFalse(activity.isFinishing)
                assertFalse(activity.isDestroyed)
                assertNotNull(activity.findViewById<ScrollView>(R.id.settings_scroll))
                activity.requireTag<View>("card_header_appearance")
            }
        }
    }

    @Test
    fun buttonLayoutModeSwitchAndActionPickerDialogSmoke() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForIdle()

            // Switch to custom layout mode and verify custom editor + slot 0 render
            clickTag(scenario, "btn_layout_custom")
            assertTrue("Custom layout preference should be enabled", Prefs(targetContext).customLayoutEnabled)
            scenario.onActivity { activity ->
                val customEditor = activity.requireTag<View>("custom_layout_editor")
                assertEquals(View.VISIBLE, customEditor.visibility)
                activity.requireTag<View>("btn_slot_0")
            }

            // Switch back to preset 16 mode and verify custom editor hides
            clickTag(scenario, "btn_layout_16")
            assertFalse("Custom layout preference should be disabled", Prefs(targetContext).customLayoutEnabled)
            assertEquals(16, Prefs(targetContext).buttonCount)
            scenario.onActivity { activity ->
                val customEditor = activity.requireTag<View>("custom_layout_editor")
                assertEquals(View.GONE, customEditor.visibility)
                activity.requireTag<View>("btn_slot_0")
            }

            // Tap slot 0 to open ActionPicker dialog, assert it shows, then dismiss cleanly
            clickTag(scenario, "btn_slot_0")
            val dialogShown = waitForCondition(scenario) { activity ->
                activity.activeDialogForTest?.isShowing == true
            }
            assertTrue("Tapping btn_slot_0 in preset mode should open ActionPicker dialog", dialogShown)

            scenario.onActivity { activity ->
                activity.activeDialogForTest?.dismiss()
            }
            val dialogDismissed = waitForCondition(scenario) { activity ->
                activity.activeDialogForTest == null
            }
            assertTrue("ActionPicker dialog should dismiss cleanly", dialogDismissed)
        }
    }

    @Test
    fun ballGesturesSegmentedControlsAndRadialEditorSmoke() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForIdle()

            clickTag(scenario, "card_header_ball_gestures")
            val inflated = waitForCondition(scenario) { activity ->
                val content = activity.window.decorView.findViewWithTag<ViewGroup>("card_content_ball_gestures")
                content != null && content.visibility == View.VISIBLE && content.childCount > 0
            }
            assertTrue("ball_gestures card should expand and inflate", inflated)

            scenario.onActivity { activity ->
                activity.requireTag<View>("radial_slot_0")
                activity.requireTag<View>("ball_swipe_track_${BallSwipeTrackMode.LOCKED.id}").performClick()
                activity.requireTag<View>("ball_radial_mode_${BallRadialInteractionMode.TAP_ONLY.id}").performClick()
                activity.requireTag<View>("ball_radial_slot_count_6").performClick()
            }
            waitForIdle()

            val prefs = Prefs(targetContext)
            assertEquals(BallSwipeTrackMode.LOCKED, prefs.ballSwipeTrackMode)
            assertEquals(BallRadialInteractionMode.TAP_ONLY, prefs.ballRadialInteractionMode)
            assertEquals(6, prefs.ballRadialSlotCount)

            // Verify radial slot 0 exists after slot-count rebuild and opens ActionPicker cleanly
            clickTag(scenario, "radial_slot_0")
            val dialogShown = waitForCondition(scenario) { activity ->
                activity.activeDialogForTest?.isShowing == true
            }
            assertTrue("Tapping radial_slot_0 should open radial ActionPicker dialog", dialogShown)

            scenario.onActivity { activity ->
                activity.activeDialogForTest?.dismiss()
            }
            assertTrue(
                "Radial ActionPicker dialog should dismiss cleanly",
                waitForCondition(scenario) { activity -> activity.activeDialogForTest == null },
            )
        }
    }

    @Test
    fun keepAliveCardAndSecureSettingsDialogSmoke() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForIdle()

            clickTag(scenario, "card_header_keep_alive")
            val inflated = waitForCondition(scenario) { activity ->
                val content = activity.window.decorView.findViewWithTag<ViewGroup>("card_content_keep_alive")
                content != null && content.visibility == View.VISIBLE && content.childCount > 0
            }
            assertTrue("keep_alive card should expand and inflate", inflated)

            scenario.onActivity { activity ->
                val statusPill = activity.requireTag<TextView>("hero_status_pill")
                assertTrue("Hero status pill must have non-blank text", statusPill.text.isNotBlank())

                val summaryChip = activity.requireTag<TextView>("keep_alive_summary_chip")
                assertTrue("Keep-alive summary chip must have non-blank text", summaryChip.text.isNotBlank())

                activity.requireTag<View>("keep_alive_secure_settings_row")
                activity.requireTag<View>("keep_alive_battery_row")
            }

            // Open WRITE_SECURE_SETTINGS guidance dialog on a clean emulator without elevated perms
            clickTag(scenario, "keep_alive_secure_settings_row")
            val dialogShown = waitForCondition(scenario) { activity ->
                activity.activeDialogForTest?.isShowing == true
            }
            assertTrue("WRITE_SECURE_SETTINGS guidance dialog should show cleanly", dialogShown)

            scenario.onActivity { activity ->
                activity.activeDialogForTest?.dismiss()
            }
            assertTrue(
                "WRITE_SECURE_SETTINGS dialog should dismiss cleanly",
                waitForCondition(scenario) { activity -> activity.activeDialogForTest == null },
            )
        }
    }

    @Test
    fun resetAllConfirmationDialogPreservesPrefsWhenCancelled() {
        Prefs(targetContext).sensitivity = 2.4f

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForIdle()

            clickTag(scenario, "card_header_about")
            val inflated = waitForCondition(scenario) { activity ->
                val content = activity.window.decorView.findViewWithTag<ViewGroup>("card_content_about")
                content != null && content.visibility == View.VISIBLE && content.childCount > 0
            }
            assertTrue("about card should expand and inflate", inflated)

            scenario.onActivity { activity ->
                val exportRow = activity.requireTag<View>("btn_export_config")
                assertEquals("btn_export_config should be visible", View.VISIBLE, exportRow.visibility)
                assertTrue("btn_export_config should be clickable", exportRow.isClickable)

                val importRow = activity.requireTag<View>("btn_import_config")
                assertEquals("btn_import_config should be visible", View.VISIBLE, importRow.visibility)
                assertTrue("btn_import_config should be clickable", importRow.isClickable)
            }

            clickTag(scenario, "btn_reset_all")
            val dialogShown = waitForCondition(scenario) { activity ->
                activity.activeDialogForTest?.isShowing == true
            }
            assertTrue("Tapping btn_reset_all should show confirmation dialog", dialogShown)

            scenario.onActivity { activity ->
                val cancelBtn = activity.activeDialogForTest?.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)
                if (cancelBtn != null) {
                    cancelBtn.performClick()
                } else {
                    activity.activeDialogForTest?.dismiss()
                }
            }
            assertTrue(
                "Reset confirmation dialog should dismiss cleanly when cancelled",
                waitForCondition(scenario) { activity -> activity.activeDialogForTest == null },
            )
            assertEquals(
                "Cancelling reset confirmation dialog must preserve modified preference",
                2.4f,
                Prefs(targetContext).sensitivity,
                0.001f,
            )
        }
    }

    @Test
    fun configImportSafeguardsAndLegacyButtonsRoundTripWorkOnDevicePrefs() {
        val sp = targetContext.getSharedPreferences("opentouchpad", Context.MODE_PRIVATE)
        sp.edit()
            .clear()
            .putInt("buttonCount", 4)
            .putString("buttons", "movepanel,click,home,back")
            .putFloat("sensitivity", 2.75f)
            .commit()

        val prefs = Prefs(targetContext)
        // 1. Legacy 'buttons' exports as 'buttons_4' and round-trips cleanly
        val exportedSnapshot = prefs.exportPortableSnapshot()
        assertEquals("movepanel,click,home,back", exportedSnapshot["buttons_4"])
        assertNull(exportedSnapshot["buttons"])
        val json = ConfigBackupCodec.encode(exportedSnapshot, appVersion = "0.6.34")
        val encodeSnapshot = prefs.preparePortableExport("0.6.34")
        targetContext.getSharedPreferences("opentouchpad", Context.MODE_PRIVATE)
            .edit().putFloat("sensitivity", 1.5f).commit()
        assertEquals(json, encodeSnapshot())
        targetContext.getSharedPreferences("opentouchpad", Context.MODE_PRIVATE)
            .edit().putFloat("sensitivity", 2.75f).commit()
        val decoded = ConfigBackupCodec.decode(json) as ConfigImportResult.Success
        assertEquals(ConfigImportConfirmation.NONE, decoded.confirmationKind)
        assertEquals("movepanel,click,home,back", decoded.settings["buttons_4"])

        // 2. All-invalid entries and unconfirmed empty snapshot must NOT clear existing prefs
        assertFalse(prefs.applyPortableSnapshot(mapOf("themeMode" to "invalid", "unknown" to 1)))
        assertFalse(prefs.applyPortableSnapshot(emptyMap(), allowEmptySnapshot = false))
        assertEquals(2.75f, prefs.sensitivity, 0.001f)
        assertEquals(4, prefs.buttonCount)

        // 3. Partial & empty imports in MainActivity require confirmation; cancelling preserves prefs
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForIdle()
            val partial = ConfigBackupCodec.decode(
                """{"format":"opentouchpad-config","schemaVersion":1,"settings":{"sensitivity":1.1,"bogus":true}}""",
            ) as ConfigImportResult.Success
            assertEquals(ConfigImportConfirmation.PARTIAL_IGNORED, partial.confirmationKind)

            scenario.onActivity { activity ->
                activity.handleConfigImportResult(partial)
            }
            assertTrue(
                "Partial import must show confirmation dialog",
                waitForCondition(scenario) { it.activeDialogForTest?.isShowing == true },
            )
            scenario.onActivity { activity ->
                activity.activeDialogForTest?.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)?.performClick()
            }
            assertTrue(
                "Partial import confirmation dialog should dismiss on cancel",
                waitForCondition(scenario) { it.activeDialogForTest == null },
            )
            assertEquals(2.75f, Prefs(targetContext).sensitivity, 0.001f)

            val empty = ConfigBackupCodec.decode(
                """{"format":"opentouchpad-config","schemaVersion":1,"settings":{}}""",
            ) as ConfigImportResult.Success
            assertEquals(ConfigImportConfirmation.EMPTY_SNAPSHOT, empty.confirmationKind)

            scenario.onActivity { activity ->
                activity.handleConfigImportResult(empty)
            }
            assertTrue(
                "Empty snapshot import must show confirmation dialog",
                waitForCondition(scenario) { it.activeDialogForTest?.isShowing == true },
            )
            scenario.onActivity { activity ->
                activity.activeDialogForTest?.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)?.performClick()
            }
            assertTrue(
                "Empty import confirmation dialog should dismiss on cancel",
                waitForCondition(scenario) { it.activeDialogForTest == null },
            )
            assertEquals(2.75f, Prefs(targetContext).sensitivity, 0.001f)

            // Both ignored keys AND repaired keys message branch
            val partialAndRepaired = ConfigBackupCodec.decode(
                """{"format":"opentouchpad-config","schemaVersion":1,"settings":{"buttonCount":4,"buttons_4":"click,home,back,recents","bogus":true}}""",
            ) as ConfigImportResult.Success
            assertEquals(ConfigImportConfirmation.PARTIAL_IGNORED, partialAndRepaired.confirmationKind)
            assertTrue(partialAndRepaired.ignoredKeyCount > 0 && partialAndRepaired.repairedKeys.isNotEmpty())
            scenario.onActivity { activity ->
                activity.handleConfigImportResult(partialAndRepaired)
            }
            assertTrue(waitForCondition(scenario) { it.activeDialogForTest?.isShowing == true })
            scenario.onActivity { it.activeDialogForTest?.dismiss() }
            assertTrue(waitForCondition(scenario) { it.activeDialogForTest == null })

            // Clean snapshot turning offline voice OFF -> ON requires explicit confirmation.
            val voiceEnable = ConfigBackupCodec.decode(
                """{"format":"opentouchpad-config","schemaVersion":1,"settings":{"sensitivity":1.25,"assist_voice":true}}""",
            ) as ConfigImportResult.Success
            assertEquals(ConfigImportConfirmation.NONE, voiceEnable.confirmationKind)
            scenario.onActivity { activity -> activity.handleConfigImportResult(voiceEnable) }
            assertTrue(
                "Turning offline voice from off to on must require confirmation",
                waitForCondition(scenario) { it.activeDialogForTest?.isShowing == true },
            )
            scenario.onActivity { activity ->
                val dialog = requireNotNull(activity.activeDialogForTest)
                val msg = dialog.findViewById<android.widget.TextView>(android.R.id.message)?.text?.toString().orEmpty()
                assertTrue(msg.contains(targetContext.getString(R.string.config_import_voice_enable_warning)))
                dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)?.performClick()
            }
            assertTrue(waitForCondition(scenario) { it.activeDialogForTest == null })
            assertFalse(Prefs(targetContext).featureEnabled("voice"))
            assertEquals(2.75f, Prefs(targetContext).sensitivity, 0.001f)

            // Combined partial-ignored + voice-enable keeps original warning alongside voice warning.
            val partialWithVoice = ConfigBackupCodec.decode(
                """{"format":"opentouchpad-config","schemaVersion":1,"settings":{"sensitivity":1.3,"assist_voice":true,"assistKey_0":0}}""",
            ) as ConfigImportResult.Success
            assertEquals(ConfigImportConfirmation.PARTIAL_IGNORED, partialWithVoice.confirmationKind)
            scenario.onActivity { activity -> activity.handleConfigImportResult(partialWithVoice) }
            assertTrue(waitForCondition(scenario) { it.activeDialogForTest?.isShowing == true })
            scenario.onActivity { activity ->
                val dialog = requireNotNull(activity.activeDialogForTest)
                val msg = dialog.findViewById<android.widget.TextView>(android.R.id.message)?.text?.toString().orEmpty()
                assertTrue(msg.contains(targetContext.getString(R.string.config_import_voice_enable_warning)))
                assertTrue(msg.contains(targetContext.getString(R.string.config_import_partial_message, 2, 1)))
                dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)?.performClick()
            }
            assertTrue(waitForCondition(scenario) { it.activeDialogForTest == null })
            assertFalse(Prefs(targetContext).featureEnabled("voice"))
            assertEquals(2.75f, Prefs(targetContext).sensitivity, 0.001f)

            // Clean snapshot binding/rebinding an existing local gesture also requires confirmation.
            val confirmGesture = "import-confirm-${SystemClock.uptimeMillis()}"
            val gestureShape = android.gesture.Gesture().apply {
                addStroke(android.gesture.GestureStroke(arrayListOf(
                    android.gesture.GesturePoint(0f, 0f, 0L),
                    android.gesture.GesturePoint(120f, 0f, 30L),
                    android.gesture.GesturePoint(120f, 120f, 60L),
                )))
            }
            try {
                assertTrue(GestureShortcuts.save(targetContext, confirmGesture, gestureShape))
                val gestureAndVoice = ConfigBackupCodec.decode(
                    """{"format":"opentouchpad-config","schemaVersion":1,"settings":{"sensitivity":1.4,"assist_voice":true,"assistGesture_$confirmGesture":"wechat"}}""",
                ) as ConfigImportResult.Success
                assertEquals(ConfigImportConfirmation.NONE, gestureAndVoice.confirmationKind)
                scenario.onActivity { activity -> activity.handleConfigImportResult(gestureAndVoice) }
                assertTrue(waitForCondition(scenario) { it.activeDialogForTest?.isShowing == true })
                scenario.onActivity { activity ->
                    val dialog = requireNotNull(activity.activeDialogForTest)
                    val msg = dialog.findViewById<android.widget.TextView>(android.R.id.message)?.text?.toString().orEmpty()
                    assertTrue(msg.contains(targetContext.getString(R.string.config_import_voice_enable_warning)))
                    assertTrue(msg.contains(confirmGesture))
                    dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)?.performClick()
                }
                assertTrue(
                    "Confirmed import should apply voice and gesture binding",
                    waitForCondition(scenario, timeoutMs = 5_000L) {
                        val current = Prefs(targetContext)
                        current.featureEnabled("voice") && current.gestureAction(confirmGesture) == "wechat"
                    },
                )
            } finally {
                GestureShortcuts.remove(targetContext, confirmGesture, Prefs(targetContext))
            }
        }

        // 4. Applying decoded round-trip snapshot clears legacy 'buttons' and preserves non-default buttons_4
        assertTrue(prefs.applyPortableSnapshot(decoded.settings))
        assertFalse(sp.contains("buttons"))
        assertEquals("movepanel,click,home,back", sp.getString("buttons_4", null))
        val reloadedPrefs = Prefs(targetContext)
        assertEquals(
            listOf(PadAction.MOVE_PANEL, PadAction.CLICK, PadAction.HOME, PadAction.BACK),
            reloadedPrefs.buttonsFor(4),
        )

        // 5. Clean sparse import omitting existing layouts & gesture bindings must warn concisely and stay cancellable.
        val sparseGesture = "sparse-warn-${SystemClock.uptimeMillis()}"
        val sparseShape = android.gesture.Gesture().apply {
            addStroke(android.gesture.GestureStroke(arrayListOf(
                android.gesture.GesturePoint(0f, 0f, 0L),
                android.gesture.GesturePoint(120f, 0f, 30L),
                android.gesture.GesturePoint(120f, 120f, 60L),
            )))
        }
        try {
            assertTrue(GestureShortcuts.save(targetContext, sparseGesture, sparseShape))
            Prefs(targetContext).setGestureAction(sparseGesture, "home")
            val sparse = ConfigBackupCodec.decode(
                """{"format":"opentouchpad-config","schemaVersion":1,"settings":{"sensitivity":1.8}}""",
            ) as ConfigImportResult.Success
            assertEquals(ConfigImportConfirmation.NONE, sparse.confirmationKind)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitForIdle()
                scenario.onActivity { activity -> activity.handleConfigImportResult(sparse) }
                assertTrue(
                    "Sparse snapshot deleting layouts & gesture bindings must show confirmation dialog",
                    waitForCondition(scenario) { it.activeDialogForTest?.isShowing == true },
                )
                scenario.onActivity { activity ->
                    val dialog = requireNotNull(activity.activeDialogForTest)
                    val msg = dialog.findViewById<android.widget.TextView>(android.R.id.message)?.text?.toString().orEmpty()
                    assertTrue("Expected gesture binding warning mentioning '$sparseGesture': $msg", msg.contains(sparseGesture))
                    assertFalse("Warning must avoid dumping internal field names: $msg", msg.contains("buttons_4"))
                    dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)?.performClick()
                }
                assertTrue(waitForCondition(scenario) { it.activeDialogForTest == null })
                val afterCancel = Prefs(targetContext)
                assertEquals(4, afterCancel.buttonCount)
                assertEquals("home", afterCancel.gestureAction(sparseGesture))
            }
        } finally {
            GestureShortcuts.remove(targetContext, sparseGesture, Prefs(targetContext))
        }
    }

    @Test
    fun assistSnapDividersAndBackgroundDwellToggleStaySyncedAndCorruptLightWallpaperRecoversContrast() {
        val prefs = Prefs(targetContext)
        val saved = prefs.exportPortableSnapshot()
        val bgFile = java.io.File(targetContext.filesDir, "settings_custom_bg.webp")
        val oldBg = bgFile.takeIf { it.exists() }?.readBytes()
        try {
            prefs.themeMode = ThemeMode.LIGHT
            prefs.setFeatureEnabled("snap", false)
            prefs.setFeatureEnabled("dwell", false)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitForIdle()
                // Expand accessibility_assist card so rows inflate.
                scenario.onActivity { activity ->
                    activity.requireTag<View>("card_header_accessibility_assist").performClick()
                }
                assertTrue(
                    waitForCondition(scenario) {
                        it.window.decorView.findViewWithTag<View>("assist_switch_snap") != null
                    },
                )
                // Toggling snap updates both sub-rows AND their preceding hairline dividers.
                scenario.onActivity { activity ->
                    activity.requireTag<View>("assist_switch_snap").performClick()
                }
                assertTrue(waitForCondition(scenario) { Prefs(targetContext).featureEnabled("snap") })
                scenario.onActivity { activity ->
                    val snapRow = activity.requireTag<View>("assist_switch_snap")
                    val parent = snapRow.parent as android.widget.LinearLayout
                    val snapIdx = parent.indexOfChild(snapRow)
                    // Immediately following snap are divider+highlight, divider+strength, divider+brake, divider+radius
                    for (offset in 1..4) {
                        val div = parent.getChildAt(snapIdx + offset * 2 - 1)
                        val row = parent.getChildAt(snapIdx + offset * 2)
                        assertEquals("Divider visibility must match row visibility (offset=$offset)", row.visibility, div.visibility)
                        assertEquals(View.VISIBLE, row.visibility)
                    }
                    // Turn snap off again -> dividers hide in sync with rows.
                    snapRow.performClick()
                }
                assertTrue(waitForCondition(scenario) { !Prefs(targetContext).featureEnabled("snap") })
                scenario.onActivity { activity ->
                    val snapRow = activity.requireTag<View>("assist_switch_snap")
                    val parent = snapRow.parent as android.widget.LinearLayout
                    val snapIdx = parent.indexOfChild(snapRow)
                    for (offset in 1..4) {
                        val div = parent.getChildAt(snapIdx + offset * 2 - 1)
                        val row = parent.getChildAt(snapIdx + offset * 2)
                        assertEquals("Divider visibility must match row visibility (offset=$offset)", View.GONE, div.visibility)
                        assertEquals(View.GONE, row.visibility)
                    }
                    // Background dwell toggle syncs Switch UI without recreating Activity.
                    Prefs(targetContext).setFeatureEnabled("dwell", true)
                }
                assertTrue(
                    "Background dwell_toggle must sync assist_switch_dwell UI",
                    waitForCondition(scenario) {
                        val row = it.window.decorView.findViewWithTag<ViewGroup>("assist_switch_dwell") ?: return@waitForCondition false
                        findFirstSwitch(row)?.isChecked == true
                    },
                )
            }

            // Corrupt settings wallpaper in light theme must fall back to readable light contrast without looping.
            bgFile.writeBytes("corrupt-webp-bytes".toByteArray())
            CustomBackgroundManager.clearSettingsBgDecodeFailedForTest()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue(
                    "Decode failure must mark current settings background revision failed",
                    waitForCondition(scenario, timeoutMs = 5_000L) {
                        CustomBackgroundManager.isSettingsBgDecodeFailed(CustomBackgroundManager.settingsRevision)
                    },
                )
                assertTrue(
                    "Light theme must recover dark readable status pill text after wallpaper decode failure",
                    waitForCondition(scenario, timeoutMs = 5_000L) {
                        val statusPill = it.window.decorView.findViewWithTag<android.widget.TextView>("hero_status_pill")
                        statusPill?.currentTextColor == 0xFF4D4C48.toInt()
                    },
                )
            }
        } finally {
            CustomBackgroundManager.clearSettingsBgDecodeFailedForTest()
            if (oldBg == null) bgFile.delete() else bgFile.writeBytes(oldBg)
            prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
        }
    }

    private fun findFirstSwitch(root: View): android.widget.Switch? {
        if (root is android.widget.Switch) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findFirstSwitch(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private companion object {
        val DEFAULT_EXPANDED_CARD_IDS = listOf("appearance", "pad", "buttons")
        val DEFAULT_COLLAPSED_CARD_IDS = listOf("ball", "ball_gestures", "cursor", "keep_alive", "about")
        val ALL_CARD_IDS = DEFAULT_EXPANDED_CARD_IDS + DEFAULT_COLLAPSED_CARD_IDS
    }

    @Test
    fun layoutAndActionsAreVisibleTogetherAndInheritedPageKeepsOriginalLayout() {
        instrumentation.runOnMainSync {
            val prefs = Prefs(targetContext)
            prefs.customLayoutEnabled = true
            prefs.applyButtonPageCount(2)
            val observer = Prefs(targetContext)
            val old = observer.customLayoutForPage(1)
            val original = observer.buttonPages()
            val layout = old.withCount(CustomEdge.TOP, old.topCount + 1)
            val actions = original[0] + PadAction.HOME
            var notifications = 0
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
                notifications++
                assertEquals(layout, observer.customLayoutForPage(0))
                assertEquals(old, observer.customLayoutForPage(1))
                assertEquals(actions, observer.buttonPages()[0])
                assertEquals(original[1], observer.buttonPages()[1])
            }
            prefs.registerChangeListener(listener)
            try {
                prefs.setCustomLayoutForPage(0, layout, mapOf(0 to actions))
                assertTrue(notifications > 0)
            } finally {
                prefs.unregisterChangeListener(listener)
            }
        }
    }

    @Test
    fun pageCountAndUnlockPublishRepairedKeysTogether() {
        instrumentation.runOnMainSync {
            val prefs = Prefs(targetContext)
            prefs.buttonCount = 4
            prefs.panelPositionLocked = true
            prefs.setButtonPage(0, List(4) { PadAction.HOME })
            val snapshots = mutableListOf<String>()
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { sp, _ ->
                snapshots.add(sp.getString("buttons_4", null).orEmpty())
            }
            prefs.registerChangeListener(listener)
            try {
                prefs.applyButtonPageCount(2)
                assertTrue(snapshots.isNotEmpty())
                assertTrue(snapshots.all { PadAction.NEXT_PAGE.id in it.split(",") })
                snapshots.clear()
                prefs.setButtonPage(1, List(4) { PadAction.HOME })
                snapshots.clear()
                assertTrue(prefs.applyPanelPositionLock(false))
                assertTrue(snapshots.isNotEmpty())
                assertTrue(snapshots.all { PadAction.MOVE_PANEL.id in it.split(",") })
            } finally {
                prefs.unregisterChangeListener(listener)
            }
        }
    }

    @Test
    fun failedOverlayUpdateRollsBackTouchabilityFlags() {
        instrumentation.runOnMainSync {
            val wm = targetContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val view = View(targetContext)
            val params = WindowManager.LayoutParams()
            val original = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            params.flags = original
            assertFalse(wm.trySetOverlayTouchable(view, params, touchable = false))
            assertEquals(original, params.flags)
            params.flags = original or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            assertFalse(wm.trySetOverlayTouchable(view, params, touchable = true))
            assertEquals(original or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, params.flags)
        }
    }

    @Test
    fun customLayoutEditorMutatesEdgesPagesMirrorAndActionPickerSelection() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForIdle()

            // Switch to custom layout & enable 2 pages
            clickTag(scenario, "btn_layout_custom")
            clickTag(scenario, "btn_page_count_2")
            assertTrue(Prefs(targetContext).customLayoutEnabled)
            assertEquals(2, Prefs(targetContext).buttonPageCount)

            val initialTopCount = Prefs(targetContext).customLayoutForPage(0).topCount

            // Switch to editing page 1, add a button to TOP edge, and verify page 0 stays untouched
            clickTag(scenario, "btn_edit_page_1")
            clickTag(scenario, "custom_edge_top_plus")
            assertEquals(
                "Editing page 1 must not mutate page 0 custom layout",
                initialTopCount,
                Prefs(targetContext).customLayoutForPage(0).topCount,
            )
            assertEquals(
                initialTopCount + 1,
                Prefs(targetContext).customLayoutForPage(1).topCount,
            )

            // Mirror page 1 horizontally without crash
            clickTag(scenario, "custom_btn_mirror")
            assertEquals(initialTopCount + 1, Prefs(targetContext).customLayoutForPage(1).topCount)

            // In custom layout mode, first tap selects slot 1; second tap opens ActionPicker
            val originalAction = Prefs(targetContext).buttonPages()[1][1]
            clickTag(scenario, "btn_slot_1")
            clickTag(scenario, "btn_slot_1")
            assertTrue(
                "ActionPicker dialog should open for page 1 slot 1",
                waitForCondition(scenario) { it.activeDialogForTest?.isShowing == true },
            )
            var pickedAction: PadAction? = null
            scenario.onActivity { activity ->
                val dialog = requireNotNull(activity.activeDialogForTest)
                val decor = requireNotNull(dialog.window?.decorView)
                fun findListView(v: View): android.widget.ListView? {
                    if (v is android.widget.ListView) return v
                    if (v is ViewGroup) {
                        for (i in 0 until v.childCount) {
                            findListView(v.getChildAt(i))?.let { return it }
                        }
                    }
                    return null
                }
                val listView = requireNotNull(findListView(decor)) { "Expected ActionPicker ListView" }
                for (i in 0 until listView.childCount) {
                    val row = listView.getChildAt(i) as? ViewGroup ?: continue
                    val card = row.getChildAt(0) ?: continue
                    val tag = card.tag as? String ?: continue
                    if (!tag.startsWith("action_picker_item_")) continue
                    val candidate = PadAction.fromId(tag.removePrefix("action_picker_item_")) ?: continue
                    if (candidate != originalAction &&
                        candidate != PadAction.MOVE_PANEL &&
                        candidate != PadAction.NEXT_PAGE
                    ) {
                        pickedAction = candidate
                        card.performClick()
                        break
                    }
                }
            }
            assertNotNull("Expected a visible alternate ActionPicker row to click", pickedAction)
            assertTrue(
                "ActionPicker dialog should dismiss after picking an action",
                waitForCondition(scenario) { it.activeDialogForTest == null },
            )
            assertEquals(pickedAction, Prefs(targetContext).buttonPages()[1][1])
        }
    }

    @Test
    fun confirmingResetAllAndPartialConfigImportAppliesChanges() {
        Prefs(targetContext).apply {
            sensitivity = 2.6f
            opacityPercent = 45
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForIdle()

            // 1. Confirm Reset All (POSITIVE button) resets modified prefs back to defaults
            clickTag(scenario, "card_header_about")
            assertTrue(
                waitForCondition(scenario) { activity ->
                    val content = activity.window.decorView.findViewWithTag<ViewGroup>("card_content_about")
                    content != null && content.visibility == View.VISIBLE && content.childCount > 0
                },
            )
            clickTag(scenario, "btn_reset_all")
            assertTrue(waitForCondition(scenario) { it.activeDialogForTest?.isShowing == true })
            scenario.onActivity { activity ->
                val okBtn = requireNotNull(
                    activity.activeDialogForTest?.getButton(android.content.DialogInterface.BUTTON_POSITIVE),
                )
                okBtn.performClick()
            }
            assertTrue(waitForCondition(scenario) { it.activeDialogForTest == null })
            assertEquals(1.4f, Prefs(targetContext).sensitivity, 0.001f)
            assertEquals(75, Prefs(targetContext).opacityPercent)

            // 2. Confirm Partial Config Import (POSITIVE button) applies valid settings
            val partial = ConfigBackupCodec.decode(
                """{"format":"opentouchpad-config","schemaVersion":1,"settings":{"sensitivity":1.15,"bogus":true}}""",
            ) as ConfigImportResult.Success
            scenario.onActivity { activity ->
                activity.handleConfigImportResult(partial)
            }
            assertTrue(waitForCondition(scenario) { it.activeDialogForTest?.isShowing == true })
            scenario.onActivity { activity ->
                val okBtn = requireNotNull(
                    activity.activeDialogForTest?.getButton(android.content.DialogInterface.BUTTON_POSITIVE),
                )
                okBtn.performClick()
            }
            assertTrue(waitForCondition(scenario) { it.activeDialogForTest == null })
            assertEquals(1.15f, Prefs(targetContext).sensitivity, 0.001f)
        }
    }

    @Test
    fun customLayoutTemplatesDividerCornerDragAndCustomColorDialogWorkEndToEnd() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForIdle()

            // 1. Switch to custom layout and apply all 3 built-in layout templates
            clickTag(scenario, "btn_layout_custom")
            assertTrue(Prefs(targetContext).customLayoutEnabled)

            fun findViewByText(root: View, target: String): View? {
                if (root is TextView && root.text?.toString() == target) return root
                if (root is ViewGroup) {
                    for (i in 0 until root.childCount) {
                        findViewByText(root.getChildAt(i), target)?.let { return it }
                    }
                }
                return null
            }

            fun findViewByContentDesc(root: View, desc: String): View? {
                if (root.contentDescription?.toString() == desc) return root
                if (root is ViewGroup) {
                    for (i in 0 until root.childCount) {
                        findViewByContentDesc(root.getChildAt(i), desc)?.let { return it }
                    }
                }
                return null
            }

            for (tplRes in listOf(
                R.string.custom_tpl_right_l,
                R.string.custom_tpl_bottom_bar,
                R.string.custom_tpl_balanced,
            )) {
                val label = targetContext.getString(tplRes)
                scenario.onActivity { activity ->
                    val chip = requireNotNull(findViewByText(activity.window.decorView, label)) {
                        "Expected custom template chip '$label'"
                    }
                    chip.performClick()
                }
                waitForIdle()
            }

            // 2. Drag an edge divider handle in the visual button map
            val dividerDesc = targetContext.getString(
                R.string.custom_divider_drag_desc,
                targetContext.getString(R.string.slot_top_indexed, 1),
                targetContext.getString(R.string.slot_top_indexed, 2),
            )
            val prefs = Prefs(targetContext)
            val originalActions = prefs.buttonPages()
            scenario.onActivity { activity ->
                val handle = requireNotNull(findViewByContentDesc(activity.window.decorView, dividerDesc)) {
                    "Expected edge divider drag handle"
                }
                val before = prefs.customLayoutForPage(0).topWeights
                val node = handle.createAccessibilityNodeInfo()
                assertTrue(node.isScrollable)
                assertTrue(node.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD))
                assertTrue(node.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD))
                assertTrue(handle.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                val forward = prefs.customLayoutForPage(0).topWeights
                assertTrue(forward.first() > before.first())
                assertTrue(handle.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
                assertTrue(prefs.customLayoutForPage(0).topWeights.first() < forward.first())
                val loc = IntArray(2)
                handle.getLocationOnScreen(loc)
                val sx = loc[0] + handle.width * 0.5f
                val sy = loc[1] + handle.height * 0.5f
                val down = SystemClock.uptimeMillis()
                fun send(action: Int, rx: Float, ry: Float, t: Long) {
                    val ev = MotionEvent.obtain(down, t, action, rx, ry, 0)
                    try {
                        ev.offsetLocation(-loc[0].toFloat(), -loc[1].toFloat())
                        handle.dispatchTouchEvent(ev)
                    } finally {
                        ev.recycle()
                    }
                }
                send(MotionEvent.ACTION_DOWN, sx, sy, down)
                assertFalse(handle.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                send(MotionEvent.ACTION_MOVE, sx + 28f, sy + 28f, down + 24L)
                send(MotionEvent.ACTION_UP, sx + 28f, sy + 28f, down + 48L)
            }
            waitForIdle()

            // 3. Tap (cycle owner) AND drag a corner seam handle
            fun seamDescription(owner: Int) = targetContext.getString(
                R.string.custom_corner_seam_desc,
                targetContext.getString(R.string.custom_corner_tl),
                targetContext.getString(owner),
            )
            val seamDesc = seamDescription(R.string.custom_edge_top)
            scenario.onActivity { activity ->
                val seam = requireNotNull(findViewByContentDesc(activity.window.decorView, seamDesc)) {
                    "Expected corner seam handle"
                }
                assertTrue(seam.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(CornerOwner.VERTICAL, prefs.customLayoutForPage(0).topLeft)
                assertEquals(seamDescription(R.string.custom_edge_left), seam.contentDescription)
                val loc = IntArray(2)
                seam.getLocationOnScreen(loc)
                val sx = loc[0] + seam.width * 0.5f
                val sy = loc[1] + seam.height * 0.5f
                fun send(action: Int, down: Long, rx: Float, ry: Float, t: Long) {
                    val ev = MotionEvent.obtain(down, t, action, rx, ry, 0)
                    try {
                        ev.offsetLocation(-loc[0].toFloat(), -loc[1].toFloat())
                        seam.dispatchTouchEvent(ev)
                    } finally {
                        ev.recycle()
                    }
                }
                val t1 = SystemClock.uptimeMillis()
                send(MotionEvent.ACTION_DOWN, t1, sx, sy, t1)
                send(MotionEvent.ACTION_UP, t1, sx, sy, t1 + 20L)
                assertEquals(CornerOwner.OPEN, prefs.customLayoutForPage(0).topLeft)
                assertEquals(seamDescription(R.string.custom_corner_open), seam.contentDescription)

                val t2 = SystemClock.uptimeMillis() + 50L
                send(MotionEvent.ACTION_DOWN, t2, sx, sy, t2)
                send(MotionEvent.ACTION_MOVE, t2, sx + 60f, sy + 60f, t2 + 20L)
                send(MotionEvent.ACTION_MOVE, t2, sx - 60f, sy - 60f, t2 + 40L)
                send(MotionEvent.ACTION_UP, t2, sx - 60f, sy - 60f, t2 + 60L)
                assertEquals(originalActions, prefs.buttonPages())
            }
            waitForIdle()

            // 4. Open custom color picker dialog, reject invalid hex, then commit valid hex without '#'
            // Appearance starts expanded. Do not mistake a still-visible collapsing card for an open one.
            clickTag(scenario, "card_header_appearance")
            assertTrue("Appearance should finish collapsing", waitForCondition(scenario) { activity ->
                activity.requireTag<ViewGroup>("card_content_appearance").visibility == View.GONE
            })
            clickTag(scenario, "card_header_appearance")
            assertTrue(
                waitForCondition(scenario) { activity ->
                    val content = activity.window.decorView.findViewWithTag<ViewGroup>("card_content_appearance")
                    content != null && content.visibility == View.VISIBLE && content.childCount > 0
                },
            )
            val customColorDesc = targetContext.getString(R.string.custom_color_title)
            scenario.onActivity { activity ->
                val swatch = requireNotNull(findViewByContentDesc(activity.window.decorView, customColorDesc)) {
                    "Expected custom color swatch button"
                }
                swatch.performClick()
            }
            assertTrue(waitForCondition(scenario) { it.activeDialogForTest?.isShowing == true })
            scenario.onActivity { activity ->
                val dialog = requireNotNull(activity.activeDialogForTest)
                val decor = requireNotNull(dialog.window?.decorView)
                fun findEditText(v: View): android.widget.EditText? {
                    if (v is android.widget.EditText) return v
                    if (v is ViewGroup) {
                        for (i in 0 until v.childCount) {
                            findEditText(v.getChildAt(i))?.let { return it }
                        }
                    }
                    return null
                }
                val edit = requireNotNull(findEditText(decor)) { "Expected hex EditText in custom color dialog" }
                val okBtn = requireNotNull(dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE))
                edit.setText("not-a-color")
                okBtn.performClick()
                assertTrue("Invalid hex should keep custom color dialog open", dialog.isShowing)
                edit.setText("336699")
                okBtn.performClick()
            }
            assertTrue(waitForCondition(scenario) { it.activeDialogForTest == null })
        }
    }

    @Test
    fun activityResultConfigExportImportBackgroundsAndKeepAliveControllerWorkEndToEnd() {
        val exportFile = File(targetContext.cacheDir, "e2e_export_cfg.json")
        val invalidFile = File(targetContext.cacheDir, "e2e_invalid_cfg.json").apply { writeText("{bad json") }
        val repairedFile = File(targetContext.cacheDir, "e2e_repaired_cfg.json").apply {
            writeText("""{"format":"opentouchpad-config","schemaVersion":1,"settings":{"buttonCount":4,"panelPositionLocked":false,"buttons_4":"home,back,click,recents"}}""")
        }
        val pngFile = File(targetContext.cacheDir, "e2e_pick_bg.png")
        val bmp = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(50, 80, 110))
        }
        try {
            java.io.FileOutputStream(pngFile).use { fos -> bmp.compress(Bitmap.CompressFormat.PNG, 90, fos) }
        } finally {
            bmp.recycle()
        }

        try {
            Prefs(targetContext).sensitivity = 2.35f
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitForIdle()

                // 1. Export config via onActivityResult -> verify JSON written to file:// URI
                scenario.onActivity { activity ->
                    val data = android.content.Intent().setData(Uri.fromFile(exportFile))
                    activity.dispatchActivityResultForTest(MainActivity.REQUEST_CODE_EXPORT_CONFIG, Activity.RESULT_OK, data)
                }
                assertTrue(
                    "Config export should write JSON file",
                    waitForCondition(scenario, timeoutMs = 5_000L) { exportFile.exists() && exportFile.length() > 20L },
                )

                // 2. Mutate sensitivity, then re-import exported JSON via onActivityResult
                Prefs(targetContext).sensitivity = 0.8f
                scenario.onActivity { activity ->
                    val data = android.content.Intent().setData(Uri.fromFile(exportFile))
                    activity.dispatchActivityResultForTest(MainActivity.REQUEST_CODE_IMPORT_CONFIG, Activity.RESULT_OK, data)
                }
                assertTrue(
                    "Re-importing exported config should restore sensitivity",
                    waitForCondition(scenario, timeoutMs = 5_000L) {
                        kotlin.math.abs(Prefs(targetContext).sensitivity - 2.35f) < 0.01f
                    },
                )

                // 3. Invalid JSON import shows error cleanly without crash
                scenario.onActivity { activity ->
                    val data = android.content.Intent().setData(Uri.fromFile(invalidFile))
                    activity.dispatchActivityResultForTest(MainActivity.REQUEST_CODE_IMPORT_CONFIG, Activity.RESULT_OK, data)
                }
                waitForIdle()

                // 4. Repaired-only JSON import shows confirmation dialog & cancels cleanly
                scenario.onActivity { activity ->
                    val data = android.content.Intent().setData(Uri.fromFile(repairedFile))
                    activity.dispatchActivityResultForTest(MainActivity.REQUEST_CODE_IMPORT_CONFIG, Activity.RESULT_OK, data)
                }
                assertTrue(waitForCondition(scenario, timeoutMs = 5_000L) { it.activeDialogForTest?.isShowing == true })
                scenario.onActivity { it.activeDialogForTest?.dismiss() }

                // 5. Pick custom settings & touchpad backgrounds via onActivityResult, then clear via host
                scenario.onActivity { activity ->
                    val data = android.content.Intent().setData(Uri.fromFile(pngFile))
                    activity.dispatchActivityResultForTest(MainActivity.REQUEST_CODE_PICK_SETTINGS_BG, Activity.RESULT_OK, data)
                    activity.dispatchActivityResultForTest(MainActivity.REQUEST_CODE_PICK_TOUCHPAD_BG, Activity.RESULT_OK, data)
                }
                assertTrue(
                    "Picked custom backgrounds should save to private storage",
                    waitForCondition(scenario, timeoutMs = 6_000L) {
                        CustomBackgroundManager.hasSettingsBg(targetContext) &&
                            CustomBackgroundManager.hasTouchpadBg(targetContext)
                    },
                )
                scenario.onActivity { activity ->
                    activity.clearSettingsBgForTest()
                }
                assertTrue(
                    "Clearing settings background should remove file",
                    waitForCondition(scenario, timeoutMs = 5_000L) { !CustomBackgroundManager.hasSettingsBg(targetContext) },
                )
                scenario.onActivity { activity ->
                    activity.clearTouchpadBgForTest()
                }
                assertTrue(
                    "Clearing touchpad background should remove file",
                    waitForCondition(scenario, timeoutMs = 5_000L) { !CustomBackgroundManager.hasTouchpadBg(targetContext) },
                )

                // 6. Exercise KeepAliveSettingsController toggle, permission callback, and force-guard paths
                scenario.onActivity { activity ->
                    val ka = activity.keepAliveControllerForTest()
                    ka.checkAndEnableKeepAliveNotification(false) {}
                    ka.onRequestPermissionsResult(
                        io.github.opentouchpad.settings.REQUEST_CODE_POST_NOTIFICATIONS,
                        intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED),
                    )
                    ka.handleForceKeepAliveToggle(false)
                    ka.handleForceKeepAliveToggle(true) // opens WRITE_SECURE_SETTINGS guidance dialog
                    ka.syncNotificationPermissionOnResume()
                    assertTrue(ka.buildKeepAliveSummary().isNotBlank())
                }
                assertTrue(waitForCondition(scenario) { it.activeDialogForTest?.isShowing == true })
                scenario.onActivity { it.activeDialogForTest?.dismiss() }
            }
        } finally {
            exportFile.delete()
            invalidFile.delete()
            repairedFile.delete()
            pngFile.delete()
            CustomBackgroundManager.clearSettingsBg(targetContext)
            CustomBackgroundManager.clearTouchpadBg(targetContext)
        }
    }

    @Test
    fun allSettingsCardsSlidersSwitchesSelectionBarAndDialogsSweepCleanly() {
        // Pre-enable 8-way diagonal swipes and repeatable long-swipe actions so every per-direction
        // distance slider, hold slider, and repeat switch in FloatingBallSettingsSection is inflated and visible.
        Prefs(targetContext).apply {
            ballGesturesEnabled = true
            ballDiagonalSwipesEnabled = true
            ballLongSwipeMode = BallLongSwipeMode.HYBRID
            ballActionLongSwipeUp = PadAction.VOLUME_UP
            ballActionLongSwipeDown = PadAction.VOLUME_UP
            ballActionLongSwipeLeft = PadAction.VOLUME_UP
            ballActionLongSwipeRight = PadAction.VOLUME_UP
            ballActionLongSwipeUpLeft = PadAction.VOLUME_UP
            ballActionLongSwipeUpRight = PadAction.VOLUME_UP
            ballActionLongSwipeDownLeft = PadAction.VOLUME_UP
            ballActionLongSwipeDownRight = PadAction.VOLUME_UP
        }
        // Pre-save custom touchpad & settings backgrounds so scrim/focus sliders and MainActivity.applySettingsBackground run.
        val bgPng = java.io.File(targetContext.cacheDir, "sweep_custom_bg.png")
        val bgBmp = Bitmap.createBitmap(240, 180, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(40, 75, 120))
        }
        try {
            java.io.FileOutputStream(bgPng).use { fos -> bgBmp.compress(Bitmap.CompressFormat.PNG, 90, fos) }
        } finally {
            bgBmp.recycle()
        }
        CustomBackgroundManager.saveBackgroundFromUri(
            targetContext,
            Uri.fromFile(bgPng),
            CustomBackgroundManager.getTouchpadBgSaveFile(targetContext),
            maxDim = 512,
        )
        CustomBackgroundManager.saveBackgroundFromUri(
            targetContext,
            Uri.fromFile(bgPng),
            CustomBackgroundManager.getSettingsBgSaveFile(targetContext),
            maxDim = 512,
        )
        try {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForIdle()

            // Expand all cards so every control in appearance, pad, cursor, ball_gestures, keep_alive, about is inflated
            clickTag(scenario, "btn_expand_all")
            waitForIdle()

            fun findAllSeekBars(root: View, out: MutableList<SeekBar>) {
                if (root is SeekBar && root.visibility == View.VISIBLE) out += root
                if (root is ViewGroup) {
                    for (i in 0 until root.childCount) findAllSeekBars(root.getChildAt(i), out)
                }
            }

            fun findAllSwitches(root: View, out: MutableList<android.widget.Switch>) {
                if (root is android.widget.Switch && root.visibility == View.VISIBLE) out += root
                if (root is ViewGroup) {
                    for (i in 0 until root.childCount) findAllSwitches(root.getChildAt(i), out)
                }
            }

            fun findViewByText(root: View, text: String): View? {
                if (root is TextView && root.text?.toString() == text && root.visibility == View.VISIBLE) return root
                if (root is ViewGroup) {
                    for (i in 0 until root.childCount) {
                        findViewByText(root.getChildAt(i), text)?.let { return it }
                    }
                }
                return null
            }

            // 1. Custom button layout selection bar: select corner slot 0 -> claim/release corner, widen, narrow, equalize, change action
            clickTag(scenario, "btn_layout_custom")
            clickTag(scenario, "btn_slot_0")
            waitForIdle()
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                val cornerSuffixes = listOf(
                    activity.getString(R.string.custom_corner_tl),
                    activity.getString(R.string.custom_corner_tr),
                    activity.getString(R.string.custom_corner_bl),
                    activity.getString(R.string.custom_corner_br),
                )
                fun findCornerPill(v: View): View? {
                    if (v is TextView && v.isClickable && v.visibility == View.VISIBLE) {
                        val t = v.text?.toString().orEmpty()
                        if (cornerSuffixes.any { t.contains(it) }) return v
                    }
                    if (v is ViewGroup) {
                        for (i in 0 until v.childCount) findCornerPill(v.getChildAt(i))?.let { return it }
                    }
                    return null
                }
                findCornerPill(decor)?.performClick()
                findViewByText(decor, activity.getString(R.string.custom_btn_widen))?.performClick()
                findViewByText(decor, activity.getString(R.string.custom_btn_narrow))?.performClick()
                findViewByText(decor, activity.getString(R.string.custom_btn_equalize))?.performClick()
                findViewByText(decor, activity.getString(R.string.custom_btn_change_action))?.performClick()
            }
            assertTrue(waitForCondition(scenario) { it.activeDialogForTest?.isShowing == true })
            scenario.onActivity { activity ->
                val dialog = requireNotNull(activity.activeDialogForTest)
                val decor = requireNotNull(dialog.window?.decorView)
                fun findActionCard(v: View): View? {
                    val tag = v.tag as? String
                    if (tag != null && tag.startsWith("action_picker_item_") && tag != "action_picker_item_movepanel") {
                        return v
                    }
                    if (v is ViewGroup) {
                        for (i in 0 until v.childCount) findActionCard(v.getChildAt(i))?.let { return it }
                    }
                    return null
                }
                findActionCard(decor)?.performClick() ?: dialog.dismiss()
            }
            assertTrue(waitForCondition(scenario) { it.activeDialogForTest == null })

            // 2. Sweep all SeekBars across appearance, pad, buttons, ball, cursor, ball_gestures (real touch drag triggers onPreview + onChange)
            for (cardId in listOf("appearance", "pad", "buttons", "ball", "cursor", "ball_gestures")) {
                scenario.onActivity { activity ->
                    val container = activity.window.decorView.findViewWithTag<View>("card_content_$cardId") ?: return@onActivity
                    val bars = mutableListOf<SeekBar>()
                    findAllSeekBars(container, bars)
                    for (sb in bars) {
                        if (sb.max <= 0) continue
                        val orig = sb.progress
                        val w = sb.width.takeIf { it > 0 } ?: 200
                        val h = sb.height.takeIf { it > 0 } ?: 48
                        val t = SystemClock.uptimeMillis()
                        fun send(action: Int, x: Float, ts: Long) {
                            val ev = MotionEvent.obtain(t, ts, action, x, h * 0.5f, 0)
                            try {
                                sb.dispatchTouchEvent(ev)
                            } finally {
                                ev.recycle()
                            }
                        }
                        send(MotionEvent.ACTION_DOWN, w * 0.3f, t)
                        send(MotionEvent.ACTION_MOVE, w * 0.7f, t + 16L)
                        send(MotionEvent.ACTION_UP, w * 0.7f, t + 32L)
                        sb.progress = if (orig < sb.max) orig + 1 else (orig - 1).coerceAtLeast(0)
                        sb.progress = orig
                    }
                }
                waitForIdle()
            }

            // 3. Sweep Switches in pad, buttons, ball, cursor, ball_gestures (appearance switches run last to avoid delayed recreate mid-test)
            for (cardId in listOf("pad", "buttons", "ball", "cursor", "ball_gestures")) {
                scenario.onActivity { activity ->
                    val container = activity.window.decorView.findViewWithTag<View>("card_content_$cardId") ?: return@onActivity
                    val switches = mutableListOf<android.widget.Switch>()
                    findAllSwitches(container, switches)
                    for (sw in switches) {
                        val parentTag = (sw.parent as? View)?.tag
                        if (parentTag == "row_ball_gestures_switch") continue
                        val wasChecked = sw.isChecked
                        sw.isChecked = !wasChecked
                        sw.isChecked = wasChecked
                    }
                }
                waitForIdle()
            }

            // 4. Open ball gesture action picker rows (all short & long swipe directions) and commit an action from ListView
            val pickerRowTitles = mutableListOf<String>()
            scenario.onActivity { activity ->
                val container = activity.window.decorView.findViewWithTag<View>("card_content_ball_gestures") ?: return@onActivity
                fun collectPickerTitles(v: View) {
                    if (v is android.widget.LinearLayout && v.isClickable && v.visibility == View.VISIBLE &&
                        v.tag != "btn_reset_ball_gestures" && v.tag != "row_ball_gestures_switch" &&
                        v.childCount == 2 && v.getChildAt(0) is TextView && v.getChildAt(1) is android.widget.LinearLayout
                    ) {
                        val title = (v.getChildAt(0) as TextView).text?.toString().orEmpty()
                        if (title.isNotEmpty()) pickerRowTitles += title
                        return
                    }
                    if (v is ViewGroup) {
                        for (i in 0 until v.childCount) collectPickerTitles(v.getChildAt(i))
                    }
                }
                collectPickerTitles(container)
            }
            for (title in pickerRowTitles) {
                var clicked = false
                scenario.onActivity { activity ->
                    val container = activity.window.decorView.findViewWithTag<View>("card_content_ball_gestures") ?: return@onActivity
                    val tv = findViewByText(container, title) ?: return@onActivity
                    val row = tv.parent as? View ?: return@onActivity
                    if (row.isClickable) {
                        row.performClick()
                        clicked = true
                    }
                }
                if (!clicked) continue
                if (waitForCondition(scenario, timeoutMs = 2_000L) { it.activeDialogForTest?.isShowing == true }) {
                    scenario.onActivity { activity ->
                        val dlg = activity.activeDialogForTest ?: return@onActivity
                        val decor = dlg.window?.decorView
                        fun findFirstItem(v: View): View? {
                            val tag = v.tag as? String
                            if (tag != null && tag.startsWith("action_picker_item_") && tag != "action_picker_item_none") {
                                return v
                            }
                            if (v is ViewGroup) {
                                for (i in 0 until v.childCount) findFirstItem(v.getChildAt(i))?.let { return it }
                            }
                            return null
                        }
                        if (decor != null) {
                            findFirstItem(decor)?.performClick() ?: dlg.dismiss()
                        } else {
                            dlg.dismiss()
                        }
                    }
                    waitForCondition(scenario, timeoutMs = 2_000L) { it.activeDialogForTest == null }
                }
            }

            // 5. Reset ball gestures confirmation dialog + confirm POSITIVE
            clickTag(scenario, "btn_reset_ball_gestures")
            assertTrue(waitForCondition(scenario) { it.activeDialogForTest?.isShowing == true })
            scenario.onActivity { activity ->
                activity.activeDialogForTest?.getButton(android.content.DialogInterface.BUTTON_POSITIVE)?.performClick()
            }
            assertTrue(waitForCondition(scenario) { it.activeDialogForTest == null })

            // 6. Toggle master ball gestures switch OFF then ON cleanly
            scenario.onActivity { activity ->
                val masterRow = activity.window.decorView.findViewWithTag<View>("row_ball_gestures_switch")
                masterRow?.performClick()
                masterRow?.performClick()
            }
            waitForIdle()

            // 7. Open usage steps (About) & vendor keep-alive guide (KeepAlive) info dialogs + exclude-from-recents switch
            scenario.onActivity { activity ->
                val keepAliveCard = activity.window.decorView.findViewWithTag<View>("card_content_keep_alive")
                if (keepAliveCard != null) {
                    val exclTitle = findViewByText(keepAliveCard, activity.getString(R.string.switch_exclude_from_recents))
                    val exclRow = exclTitle?.parent?.parent as? ViewGroup
                    val exclSwitches = mutableListOf<android.widget.Switch>()
                    if (exclRow != null) findAllSwitches(exclRow, exclSwitches)
                    exclSwitches.firstOrNull()?.let { sw ->
                        val was = sw.isChecked
                        sw.isChecked = !was
                        sw.isChecked = was
                    }
                }
            }
            for (btnStrRes in listOf(R.string.btn_setup, R.string.btn_vendor_keep_alive_guide)) {
                scenario.onActivity { activity ->
                    val label = activity.getString(btnStrRes)
                    findViewByText(activity.window.decorView, label)?.let { tv ->
                        (tv.parent as? View)?.performClick() ?: tv.performClick()
                    }
                }
                assertTrue(
                    "Info dialog should open for stringRes=$btnStrRes",
                    waitForCondition(scenario, timeoutMs = 2_000L) { it.activeDialogForTest?.isShowing == true },
                )
                scenario.onActivity { it.activeDialogForTest?.dismiss() }
                assertTrue(waitForCondition(scenario, timeoutMs = 2_000L) { it.activeDialogForTest == null })
            }

            // 7b. Exercise SAF export/import & image picker launchers (both success capture & ActivityNotFoundException fallback)
            scenario.onActivity { activity ->
                val capturedRequests = mutableListOf<Int>()
                activity.startActivityForResultOverrideForTest = { _, code -> capturedRequests += code }
                try {
                    activity.requireTag<View>("btn_export_config").performClick()
                    activity.requireTag<View>("btn_import_config").performClick()
                    val pickLabel = activity.getString(R.string.btn_pick_image)
                    for (cardId in listOf("appearance", "pad")) {
                        val card = activity.window.decorView.findViewWithTag<View>("card_content_$cardId")
                        if (card != null) {
                            fun findByDesc(v: View): View? {
                                if (v.contentDescription?.toString() == pickLabel && v.isClickable) return v
                                if (v is ViewGroup) {
                                    for (i in 0 until v.childCount) findByDesc(v.getChildAt(i))?.let { return it }
                                }
                                return null
                            }
                            findByDesc(card)?.performClick()
                        }
                    }
                    assertTrue(MainActivity.REQUEST_CODE_EXPORT_CONFIG in capturedRequests)
                    assertTrue(MainActivity.REQUEST_CODE_IMPORT_CONFIG in capturedRequests)
                    assertTrue(MainActivity.REQUEST_CODE_PICK_SETTINGS_BG in capturedRequests)
                    assertTrue(MainActivity.REQUEST_CODE_PICK_TOUCHPAD_BG in capturedRequests)

                    // Also exercise exception fallback paths (Photo Picker -> SAF -> error toast)
                    activity.startActivityForResultOverrideForTest = { _, _ ->
                        throw android.content.ActivityNotFoundException("test fallback")
                    }
                    activity.requireTag<View>("btn_export_config").performClick()
                    activity.requireTag<View>("btn_import_config").performClick()
                    val padCard = activity.window.decorView.findViewWithTag<View>("card_content_pad")
                    if (padCard != null) {
                        fun findByDesc(v: View): View? {
                            if (v.contentDescription?.toString() == pickLabel && v.isClickable) return v
                            if (v is ViewGroup) {
                                for (i in 0 until v.childCount) findByDesc(v.getChildAt(i))?.let { return it }
                            }
                            return null
                        }
                        findByDesc(padCard)?.performClick()
                    }
                } finally {
                    activity.startActivityForResultOverrideForTest = null
                }
            }

            // 8. Switch theme mode while custom settings bg is active (covers ThemeRevealController.RevealLayout bg+scrim),
            //    then toggle Switches in appearance card last (dynamicColor schedules a delayed recreate)
            clickTag(scenario, "theme_mode_dark")
            waitForIdle()
            scenario.onActivity { activity ->
                val container = activity.window.decorView.findViewWithTag<View>("card_content_appearance") ?: return@onActivity
                val switches = mutableListOf<android.widget.Switch>()
                findAllSwitches(container, switches)
                for (sw in switches) {
                    val wasChecked = sw.isChecked
                    sw.isChecked = !wasChecked
                    sw.isChecked = wasChecked
                }
            }
            waitForIdle()
        }
        } finally {
            bgPng.delete()
            CustomBackgroundManager.clearTouchpadBg(targetContext)
            CustomBackgroundManager.clearSettingsBg(targetContext)
        }
    }
}
