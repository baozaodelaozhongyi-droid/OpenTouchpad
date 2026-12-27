package io.github.opentouchpad

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.hardware.SensorEvent
import android.gesture.Gesture
import android.gesture.GestureLibraries
import android.gesture.GesturePoint
import android.gesture.GestureStroke
import android.os.SystemClock
import android.view.KeyEvent
import android.view.Surface
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AssistanceRuntimeTest {
    @Test
    fun gestureShortcutCacheAndEmptyStorePathsAreCovered() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = java.io.File(context.filesDir, "assist-gestures")
        val original = file.takeIf { it.exists() }?.readBytes()
        try {
            file.delete()
            GestureShortcuts.names(context)
            GestureShortcuts.match(emptyList())
            val store = GestureLibraries.fromFile(file)
            val gesture = Gesture().apply {
                addStroke(GestureStroke(arrayListOf(
                    GesturePoint(0f, 0f, 0L),
                    GesturePoint(100f, 0f, 30L),
                    GesturePoint(100f, 100f, 60L),
                )))
            }
            store.addGesture("cache-shape", gesture)
            store.save()
            GestureShortcuts.preload(context)
            GestureShortcuts.names(context)
            GestureShortcuts.match(listOf(0f to 0f, 100f to 0f, 100f to 100f))
            GestureShortcuts.match(listOf(1f to 1f))
            GestureShortcuts.remove(context, "cache-shape", Prefs(context))
            GestureShortcuts.names(context)
            GestureShortcuts.remove(context, "missing", Prefs(context))
        } finally {
            if (original == null) file.delete() else file.writeBytes(original)
            GestureShortcuts.preload(context)
        }
    }

    @Test
    fun savingGestureRefreshesMatchCacheAndRemovalClearsItsAction() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val name = "runtime-${SystemClock.uptimeMillis()}"
        val points = listOf(0f to 0f, 100f to 0f, 100f to 100f)
        val gesture = Gesture().apply {
            addStroke(GestureStroke(arrayListOf(
                GesturePoint(0f, 0f, 0L),
                GesturePoint(100f, 0f, 30L),
                GesturePoint(100f, 100f, 60L),
            )))
        }
        try {
            assertTrue(GestureShortcuts.save(context, name, gesture))
            assertTrue(GestureShortcuts.hasTemplates(context))
            assertTrue(GestureShortcuts.names(context).contains(name))
            assertEquals(name, GestureShortcuts.match(points))
            assertEquals(name, GestureShortcuts.match(context, listOf(20f to 10f, 220f to 25f, 210f to 110f)))
            prefs.setGestureAction(name, "click")

            GestureShortcuts.remove(context, name, prefs)

            assertFalse(GestureShortcuts.names(context).contains(name))
            assertEquals("home", prefs.gestureAction(name))
        } finally {
            GestureShortcuts.remove(context, name, prefs)
        }
    }

    private class AssistService(
        context: Context,
        private val missingHardware: Boolean,
        private val ownRoot: Boolean = false,
        private val configureRoot: (AccessibilityNodeInfo.() -> Unit)? = null,
    ) : AccessibilityService() {
        init { attachBaseContext(context) }
        override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
        override fun onInterrupt() = Unit
        override fun getSystemService(name: String): Any? =
            if (missingHardware && name in setOf(Context.SENSOR_SERVICE, Context.VIBRATOR_SERVICE, Context.KEYGUARD_SERVICE)) null
            else super.getSystemService(name)

        @Suppress("DEPRECATION")
        override fun getRootInActiveWindow(): AccessibilityNodeInfo = AccessibilityNodeInfo.obtain().apply {
            packageName = if (ownRoot) this@AssistService.packageName else "test.target"
            isVisibleToUser = true
            isEnabled = true
            if (configureRoot != null) {
                configureRoot.invoke(this)
            } else {
                isClickable = true
                setBoundsInScreen(Rect(100, 100, 200, 200))
            }
        }
    }

    @Test
    fun cachedTargetsDwellRelaySensorsAndSuspension() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val saved = prefs.exportPortableSnapshot()
        var assist: AccessibilityAssist? = null
        var active = true
        var gestureBusy = false
        var pos = 150f to 150f
        var expectedSnapX = 150f
        var expectedSnapY = 150f
        var clicks = 0
        var moves = 0
        var sensorRotation = Surface.ROTATION_0
        val actions = mutableListOf<PadAction>()
        try {
            instrumentation.runOnMainSync {
                for (key in listOf("snap", "dwell", "relay", "gyro", "adaptive", "advanced_haptics", "talkback", "switch")) prefs.setFeatureEnabled(key, true)
                prefs.haptics = true
                prefs.dwellDelayMs = 500
                assist = AccessibilityAssist(
                    AssistService(context, false), prefs, { active }, { pos },
                    { dx, dy -> pos = pos.first + dx to pos.second + dy; moves++ },
                    { clicks++ }, { actions.add(it) }, { assertTrue(it in 0..2) }, { sensorRotation },
                    busy = { gestureBusy },
                )
                val controller = requireNotNull(assist)
                controller.refresh()
                assertTrue(controller.enabled("snap"))
                assertTrue(controller.adjust(1f, 1f, false).first < 1f)
                assertEquals(30f to -20f, controller.adjust(30f, -20f, true))
                controller.onMotion()
                controller.touchDown()
            }
            SystemClock.sleep(700)
            instrumentation.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(1, clicks)
                controller.onMotion()
                assertEquals(1, clicks)
                pos = 400f to 400f
                controller.onMotion()
                controller.setBlocked(true)
                controller.setBlocked(false)
                controller.edge(1f, -1f, true)
            }
            SystemClock.sleep(100)
            instrumentation.runOnMainSync {
                val controller = requireNotNull(assist)
                assertTrue(moves > 0)
                controller.edge(0f, 0f, false)
                controller.touchUp()
                controller.setBlocked(true)
                controller.execute("click")
                controller.execute("focus_next")
                assertTrue(actions.isEmpty())
                controller.setBlocked(false)
                gestureBusy = true
                controller.execute("click")
                controller.execute("focus_next")
                assertTrue(actions.isEmpty())
                gestureBusy = false
                controller.execute("focus_next")
                assertEquals(150f, pos.first, 0.1f)
                controller.execute("back")
                controller.execute("unknown")
                controller.execute("camera")
                controller.execute("wechat")
                assertEquals(listOf(PadAction.BACK), actions)
                controller.execute("dwell_toggle")
                assertFalse(prefs.featureEnabled("dwell"))
                controller.refresh()
                val event = SensorEvent::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType).apply { isAccessible = true }.newInstance(3)
                controller.touchDown()
                for (rotation in listOf(Surface.ROTATION_0, Surface.ROTATION_90, Surface.ROTATION_180, Surface.ROTATION_270)) {
                    sensorRotation = rotation
                    event.values[0] = 5f
                    event.values[1] = 2f
                    controller.onSensorChanged(event)
                }
                controller.touchUp()
                controller.onSensorChanged(event)
                controller.onAccuracyChanged(null, 0)
                val postureStart = AccessibilityAssist::class.java.getDeclaredField("postureStart").apply { isAccessible = true }
                postureStart.setLong(controller, SystemClock.uptimeMillis() - 2000L)
                AccessibilityAssist::class.java.getDeclaredField("postureCandidate").apply { isAccessible = true }.setInt(controller, 0)
                controller.onSensorChanged(event)
                assertTrue(pos.first.isFinite() && pos.second.isFinite())
                controller.invalidateTargets()
                controller.onMotion()
                controller.key(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F8))
                controller.key(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_F8))
                active = false
                controller.onMotion()
                controller.execute("back")
                controller.onSensorChanged(event)
                controller.suspend()
                active = true
                prefs.assistSnapPrediction = false
                // Exercise default 60% strength-scaled release snap (80% pull toward center) once,
                // then verify corner re-aim inside same target does not yank back.
                controller.refresh()
                pos = 102f to 104f
                controller.touchDown()
                val (adjX, adjY) = controller.adjust(16f, 12f, false, SnapMotion(cursorSpeedDpPerSec = 20f))
                pos = pos.first + adjX to pos.second + adjY
                val frac = AssistSnapConfig.fromSettings(
                    strengthPercent = prefs.assistSnapStrength,
                    brakePercent = prefs.assistSnapBrake,
                    radiusDp = prefs.assistSnapRadiusDp,
                ).releaseCenterPullFraction
                expectedSnapX = pos.first + (150f - pos.first) * frac
                expectedSnapY = pos.second + (150f - pos.second) * frac
                controller.touchUp()
            }
            val settleDeadline = SystemClock.uptimeMillis() + 1_200L
            while (SystemClock.uptimeMillis() < settleDeadline) {
                var settled = false
                instrumentation.runOnMainSync {
                    settled = kotlin.math.abs(pos.first - expectedSnapX) <= 2f && kotlin.math.abs(pos.second - expectedSnapY) <= 2f
                }
                if (settled) break
                SystemClock.sleep(30)
            }
            instrumentation.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(expectedSnapX, pos.first, 2f)
                assertEquals(expectedSnapY, pos.second, 2f)
                // Re-aim toward bottom-left corner inside the same target and lift: must stay at corner!
                controller.touchDown()
                val (outX, outY) = controller.adjust(-28f, 34f, false, SnapMotion(cursorSpeedDpPerSec = 20f))
                pos = pos.first + outX to pos.second + outY
                controller.touchUp()
            }
            SystemClock.sleep(160)
            instrumentation.runOnMainSync {
                val controller = requireNotNull(assist)
                assertTrue("Cursor must stay near bottom-left corner (pos=$pos)", pos.first < 132f && pos.second > 168f)
                for (key in listOf("snap", "dwell", "relay", "gyro", "adaptive", "advanced_haptics", "talkback", "switch")) prefs.setFeatureEnabled(key, false)
                controller.refresh()
                assertEquals(1f to 1f, controller.adjust(1f, 1f, false))
                controller.refresh()
                controller.dispose()
                controller.refresh()
            }
        } finally {
            instrumentation.runOnMainSync {
                assist?.dispose()
                prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
            }
        }
    }

    @Test
    fun missingHardwareAndUnavailableVoiceAreSafe() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val saved = prefs.exportPortableSnapshot()
        instrumentation.runOnMainSync {
            val controller = AccessibilityAssist(
                AssistService(context, true), prefs, { true }, { 0f to 0f },
                { _, _ -> }, {}, {}, {}, { Surface.ROTATION_0 },
            )
            try {
                for (key in listOf("gyro", "adaptive", "voice", "advanced_haptics")) prefs.setFeatureEnabled(key, true)
                prefs.setFeatureEnabled("recovery", false)
                ServiceRecovery.remindIfDisconnected(context)
                prefs.setFeatureEnabled("recovery", true)
                controller.refresh()
                repeat(3) { controller.touchDown(); controller.touchUp() }
                controller.onMotion()
                controller.dispose()
                ServiceRecovery.connected(context)
                ServiceRecoveryReceiver().onReceive(context, null)
                ServiceRecoveryReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            } finally {
                controller.dispose()
                prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
            }
        }
    }

    @Test
    fun ownWindowTargetsAreIgnoredAndIdleEdgePathIsSafe() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val saved = prefs.exportPortableSnapshot()
        instrumentation.runOnMainSync {
            prefs.setFeatureEnabled("snap", true)
            val controller = AccessibilityAssist(
                AssistService(context, false, ownRoot = true), prefs, { true }, { 0f to 0f },
                { _, _ -> }, {}, {}, {}, { Surface.ROTATION_0 },
            )
            try {
                controller.refresh()
                assertEquals(1f to 1f, controller.adjust(1f, 1f, false))
                controller.edge(0f, 0f, false)
                controller.touchUp()
            } finally {
                controller.dispose()
                prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
            }
        }
    }

    @Test
    fun slimEditableAndSliderActionNodesAreCapturedForTargetPrediction() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val saved = prefs.exportPortableSnapshot()
        instrumentation.runOnMainSync {
            prefs.setFeatureEnabled("snap", true)
            val d = context.resources.displayMetrics.density
            val left = (10f * d).toInt()
            val top = (100f * d).toInt()
            val right = (270f * d).toInt()
            val bottom = (140f * d).toInt()
            val sliderService = AssistService(context, false) {
                isClickable = false
                addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
                setBoundsInScreen(Rect(left, top, right, bottom))
            }
            val controller = AccessibilityAssist(
                sliderService, prefs, { true }, { (left + right) * 0.5f to (top + bottom) * 0.5f },
                { _, _ -> }, {}, {}, {}, { Surface.ROTATION_0 },
            )
            try {
                controller.refresh()
                val verticalStep = controller.adjust(0f, 1f, false, SnapMotion(vxDpPerSec = 0f, vyDpPerSec = 30f))
                assertTrue("Slim ACTION_SET_PROGRESS bar should trigger vertical braking: $verticalStep", verticalStep.second < 1f)
            } finally {
                controller.dispose()
                prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
            }
        }
    }

    @Test
    fun dirtySnapshotDoesNotRelockDuringScanThrottleAndRefreshesAfterThrottle() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val saved = prefs.exportPortableSnapshot()
        var currentBounds = Rect(100, 100, 200, 200)
        var pos = 150f to 150f
        instrumentation.runOnMainSync {
            prefs.setFeatureEnabled("snap", true)
            val service = AssistService(context, false) {
                isClickable = true
                setBoundsInScreen(Rect(currentBounds))
            }
            val controller = AccessibilityAssist(
                service, prefs, { true }, { pos },
                { _, _ -> }, {}, {}, {}, { Surface.ROTATION_0 },
            )
            try {
                val lastScanField = AccessibilityAssist::class.java.getDeclaredField("lastScan").apply { isAccessible = true }
                controller.refresh()
                assertTrue("Initial valid snapshot should lock and brake inside target", controller.adjust(1f, 1f, false).first < 1f)
                assertTrue("Initial lock should expose terminal boost", controller.targetLockBoost > 0.1f)

                // Content notifications alone must not break a stroke while a scan is pending.
                lastScanField.setLong(controller, SystemClock.uptimeMillis())
                controller.requestTargetRescan()
                assertTrue("Retain the lock until new geometry arrives", controller.targetLockBoost > 0.1f)
                assertTrue("A content refresh should keep aiming active", controller.adjust(1f, 1f, false).first < 1f)
                lastScanField.setLong(controller, SystemClock.uptimeMillis() - 200L)
                controller.onMotion()
                assertTrue("Identical bounds should preserve prediction history", controller.targetLockBoost > 0.1f)

                // Pin lastScan inside the 150ms throttle window deterministically and invalidate targets
                lastScanField.setLong(controller, SystemClock.uptimeMillis())
                // Both positions must fit the 320px-wide mdpi emulator. Off-screen nodes are filtered.
                currentBounds = Rect(100, 260, 200, 360)
                controller.invalidateTargets()
                assertEquals(0f, controller.targetLockBoost, 0.0001f)
                assertEquals("Throttled dirty snapshot must pass through without re-locking", 1f to 1f, controller.adjust(1f, 1f, false))
                assertEquals(0f, controller.targetLockBoost, 0.0001f)

                // Move past throttle deterministically; old rect is gone and new rect locks after cursor moves there
                lastScanField.setLong(controller, SystemClock.uptimeMillis() - 200L)
                assertEquals("Old position should stay unbraked after target moved", 1f to 1f, controller.adjust(1f, 1f, false))
                pos = currentBounds.exactCenterX() to currentBounds.exactCenterY()
                assertTrue("Refreshed target should brake normally at new position", controller.adjust(1f, 1f, false).first < 1f)
                currentBounds = Rect(100, 100, 200, 200)
                controller.requestTargetRescan()
                lastScanField.setLong(controller, SystemClock.uptimeMillis() - 200L)
                controller.onMotion()
                assertEquals("A rescan with changed bounds must drop the old boost", 0f, controller.targetLockBoost, 0.0001f)
                assertEquals(1f to 1f, controller.adjust(1f, 1f, false))
            } finally {
                controller.dispose()
                prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
            }
        }
    }

    @Test
    fun tileLifecycleHandlesMissingQuickSettingsTileAndClickFallbacks() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tile = TestTileService(context)
        tile.onStartListening()
        tile.onClick()
        tile.onStartListening()
    }

    private class TestTileService(context: Context) : TouchpadTileService() {
        init { attachBaseContext(context) }
    }
}
