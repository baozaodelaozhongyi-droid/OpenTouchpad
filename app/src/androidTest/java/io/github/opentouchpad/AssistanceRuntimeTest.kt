package io.github.opentouchpad

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.gesture.Gesture
import android.gesture.GestureLibraries
import android.gesture.GesturePoint
import android.gesture.GestureStroke
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import android.view.KeyEvent
import android.view.Surface
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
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
            assertNull(prefs.gestureAction(name))
        } finally {
            GestureShortcuts.remove(context, name, prefs)
        }
    }

    @Test
    fun unboundShapesStayStoredAfterResetOrImportWithoutMatchingUntilRebound() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val saved = prefs.exportPortableSnapshot()
        val orphanName = "orphan-${SystemClock.uptimeMillis()}"
        val boundName = "bound-${SystemClock.uptimeMillis()}"
        val points = listOf(0f to 0f, 0f to 160f, 160f to 160f)
        val lGesture = Gesture().apply {
            addStroke(GestureStroke(arrayListOf(
                GesturePoint(0f, 0f, 0L),
                GesturePoint(0f, 160f, 30L),
                GesturePoint(160f, 160f, 60L),
            )))
        }
        try {
            assertTrue(GestureShortcuts.save(context, orphanName, lGesture))
            prefs.setGestureAction(orphanName, "click")
            assertEquals(orphanName, GestureShortcuts.matchBound(context, points, prefs))

            // resetAll clears preferences while preserving stored shapes; unbound shape must not match.
            prefs.resetAll()
            assertTrue(GestureShortcuts.names(context).contains(orphanName))
            assertTrue(GestureShortcuts.hasTemplates(context))
            assertNull(prefs.gestureAction(orphanName))
            assertNull(GestureShortcuts.matchBound(context, points, prefs))

            // Explicitly binding Home is valid and re-enables matching.
            prefs.setGestureAction(orphanName, "home")
            assertEquals("home", prefs.gestureAction(orphanName))
            assertEquals(orphanName, GestureShortcuts.matchBound(context, points, prefs))

            // Importing a JSON snapshot without assistGesture_* clears the binding without deleting the shape.
            assertTrue(prefs.applyPortableSnapshot(mapOf("assist_gestures" to true)))
            assertTrue(GestureShortcuts.names(context).contains(orphanName))
            assertNull(prefs.gestureAction(orphanName))
            assertNull(GestureShortcuts.matchBound(context, points, prefs))

            // An unbound shape must not shadow a validly bound shape.
            assertTrue(GestureShortcuts.save(context, boundName, lGesture))
            prefs.setGestureAction(boundName, "back")
            assertEquals(boundName, GestureShortcuts.matchBound(context, points, prefs))
        } finally {
            GestureShortcuts.remove(context, orphanName, prefs)
            GestureShortcuts.remove(context, boundName, prefs)
            prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
        }
    }

    private class AssistService(
        context: Context, private val missingHardware: Boolean, private val ownRoot: Boolean = false,
        private val targetBounds: () -> Rect = { Rect(100, 100, 200, 200) },
        private val nullRoot: () -> Boolean = { false },
    ) : AccessibilityService() {
        init { attachBaseContext(context) }
        override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
        override fun onInterrupt() = Unit
        override fun getSystemService(name: String): Any? =
            if (missingHardware && name in setOf(Context.SENSOR_SERVICE, Context.VIBRATOR_SERVICE, Context.KEYGUARD_SERVICE)) null
            else super.getSystemService(name)

        @Suppress("DEPRECATION")
        override fun getRootInActiveWindow(): AccessibilityNodeInfo? {
            if (nullRoot()) return null
            return AccessibilityNodeInfo.obtain().apply {
                packageName = if (ownRoot) this@AssistService.packageName else "test.target"
                isVisibleToUser = true
                isEnabled = true
                isClickable = true
                setBoundsInScreen(Rect(targetBounds()))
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
                    { clicks++ }, { actions.add(it) }, { assertTrue(it in 0..2); true }, { sensorRotation },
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
                sensorRotation = Surface.ROTATION_0
                controller.onSensorChanged(event)
                controller.onAccuracyChanged(null, 0)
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
                // Exercise default 60% strength-scaled release snap (80% pull toward center) once,
                // then verify corner re-aim inside same target does not yank back.
                controller.refresh()
                pos = 102f to 104f
                controller.touchDown()
                val (adjX, adjY) = controller.adjust(16f, 12f, false, cursorSpeedDpPerSec = 20f)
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
                val (outX, outY) = controller.adjust(-28f, 34f, false, cursorSpeedDpPerSec = 20f)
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
                { _, _ -> }, {}, {}, { true }, { Surface.ROTATION_0 },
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
                { _, _ -> }, {}, {}, { true }, { Surface.ROTATION_0 },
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

    private class ManualScanExecutor : ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1),
    ) {
        var executeCount = 0
        var rejectNext = false

        override fun execute(command: Runnable) {
            executeCount++
            if (rejectNext) {
                rejectNext = false
                throw RejectedExecutionException("rejected")
            }
            queue.add(command)
        }
    }

    private fun configureSnapOnlyPrefs(prefs: Prefs) {
        prefs.setFeatureEnabled("snap", true)
        prefs.setFeatureEnabled("talkback", false)
        prefs.setFeatureEnabled("dwell", false)
        prefs.setFeatureEnabled("advanced_haptics", false)
        prefs.assistSnapStrength = AssistSnapConfig.DEFAULT_STRENGTH
        prefs.assistSnapBrake = AssistSnapConfig.DEFAULT_BRAKE
        prefs.assistSnapRadiusDp = AssistSnapConfig.DEFAULT_RADIUS_DP
        prefs.assistSnapHighlight = true
    }

    private fun assertSnapAndBrakeActive(controller: AccessibilityAssist, bounds: Rect = Rect(100, 100, 200, 200)) {
        assertEquals(1, controller.snapTargetCountForTest())
        assertTrue(controller.adjust(1f, 1f, false).first < 1f)
        val click = controller.resolveClickPoint(bounds.left - 1f, bounds.exactCenterY())
        assertTrue(click.wasEdgeSnapped)
        assertTrue("Expected snapped x in [${bounds.left}, ${bounds.right}), got ${click.x}",
            click.x >= bounds.left.toFloat() && click.x < bounds.right.toFloat())
    }

    @Test
    fun suspendClearsPostedAsyncCompletionAndKeepsOneQueued() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val saved = prefs.exportPortableSnapshot()
        val executor = ManualScanExecutor()
        var assist: AccessibilityAssist? = null
        var active = true
        try {
            instrumentation.runOnMainSync {
                configureSnapOnlyPrefs(prefs)
                assist = AccessibilityAssist(
                    AssistService(context, true), prefs, { active }, { 150f to 150f },
                    { _, _ -> }, {}, {}, { true }, { Surface.ROTATION_0 },
                    asyncScanning = true,
                    scanExecutor = executor,
                )
                val controller = requireNotNull(assist)
                controller.refresh()
                assertEquals(1, executor.queue.size)
                // Run inline on main thread so handler.post stays queued when suspend() runs.
                executor.queue.remove().run()
                active = false
                controller.suspend()
            }
            instrumentation.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(0, controller.snapTargetCountForTest())
                repeat(5) {
                    active = false
                    controller.suspend()
                    active = true
                    controller.refresh()
                }
                assertEquals(1, executor.queue.size)
                executor.queue.remove().run()
            }
            instrumentation.runOnMainSync {
                val controller = requireNotNull(assist)
                assertSnapAndBrakeActive(controller)
            }
        } finally {
            instrumentation.runOnMainSync {
                assist?.dispose()
                prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
            }
        }
    }

    @Test
    fun staleCallbackAndRejectedSubmitDoNotBlockNewAsyncScan() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val saved = prefs.exportPortableSnapshot()
        val executor = ManualScanExecutor()
        var assist: AccessibilityAssist? = null
        try {
            instrumentation.runOnMainSync {
                configureSnapOnlyPrefs(prefs)
                assist = AccessibilityAssist(
                    AssistService(context, true), prefs, { true }, { 150f to 150f },
                    { _, _ -> }, {}, {}, { true }, { Surface.ROTATION_0 },
                    asyncScanning = true,
                    scanExecutor = executor,
                )
                val controller = requireNotNull(assist)
                controller.refresh()
                executor.queue.remove().run()
                // Toggle snap off/on so stale completion #1 stays queued while scan #2 waits.
                prefs.setFeatureEnabled("snap", false)
                controller.refresh()
                prefs.setFeatureEnabled("snap", true)
                controller.refresh()
                assertEquals(1, executor.queue.size)
                assertEquals(2, executor.executeCount)
            }
            instrumentation.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(0, controller.snapTargetCountForTest())
                controller.invalidateTargets(immediate = true)
                assertEquals(1, executor.queue.size)
                assertEquals(2, executor.executeCount)
                executor.queue.remove().run()
            }
            instrumentation.runOnMainSync {
                val controller = requireNotNull(assist)
                assertSnapAndBrakeActive(controller)
                prefs.setFeatureEnabled("snap", false)
                controller.refresh()
                prefs.setFeatureEnabled("snap", true)
                executor.rejectNext = true
                val beforeReject = executor.executeCount
                controller.refresh()
                assertEquals(beforeReject + 1, executor.executeCount)
                assertEquals(0, executor.queue.size)
                controller.refresh()
                assertEquals(beforeReject + 2, executor.executeCount)
                assertEquals(1, executor.queue.size)
                executor.queue.remove().run()
            }
            instrumentation.runOnMainSync {
                val controller = requireNotNull(assist)
                assertSnapAndBrakeActive(controller)
            }
        } finally {
            instrumentation.runOnMainSync {
                assist?.dispose()
                prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
            }
        }
    }

    private class AsyncAssistEnv(val executor: ManualScanExecutor, private val runOnMain: (() -> Unit) -> Unit) {
        lateinit var controller: AccessibilityAssist
        var bounds: Rect = Rect(100, 100, 200, 200)
        var pos: Pair<Float, Float> = 150f to 150f
        var highlight: SnapRect? = null
        var assistedMoves = 0
        fun onMain(block: () -> Unit) = runOnMain(block)
    }

    private fun withAsyncAssist(block: (AsyncAssistEnv) -> Unit) {
        val main = InstrumentationRegistry.getInstrumentation()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val saved = prefs.exportPortableSnapshot()
        val env = AsyncAssistEnv(ManualScanExecutor()) { task -> main.runOnMainSync { task() } }
        var initialized = false
        try {
            env.onMain {
                configureSnapOnlyPrefs(prefs)
                env.controller = AccessibilityAssist(
                    AssistService(context, true, targetBounds = { env.bounds }), prefs, { true }, { env.pos },
                    { dx, dy ->
                        env.assistedMoves++
                        env.pos = env.pos.first + dx to env.pos.second + dy
                    }, {}, {}, { true }, { Surface.ROTATION_0 },
                    onSnapHighlightChanged = { target, _ -> env.highlight = target?.rect },
                    // Keep both mock targets within screen bounds regardless of emulator dimensions.
                    screenBounds = { 800 to 800 },
                    asyncScanning = true, scanExecutor = env.executor,
                )
                initialized = true
                env.controller.refresh()
                env.executor.queue.remove().run()
            }
            block(env)
        } finally {
            env.onMain {
                if (initialized) env.controller.dispose()
                prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
            }
        }
    }

    @Test
    fun slowExitSurvivesTargetInvalidationAndHoldBeforeLift() = withAsyncAssist { env ->
        fun moveStep() {
            val (dx, dy) = env.controller.adjust(-0.5f, -0.375f, false, cursorSpeedDpPerSec = 25f, dtSec = 1f / 90)
            env.pos = env.pos.first + dx to env.pos.second + dy
            env.controller.onMotion()
        }
        env.onMain {
            env.controller.touchDown()
            repeat(80) { moveStep() }
            // The last small MOVE lands while the old icon bounds are invalid. The new
            // enclosing button arrives before the hold timer fires, with no further input.
            env.bounds = Rect(84, 84, 216, 216)
            env.controller.invalidateTargets(immediate = true, clearHighlight = true)
            assertNull(env.highlight)
            moveStep()
            env.executor.queue.remove().run()
        }
        SystemClock.sleep(250L)
        env.onMain {
            assertEquals(SnapRect(84, 84, 216, 216), env.highlight)
            assertTrue(env.pos.first < 130f && env.pos.second < 135f)
            assertEquals("Hold must not reverse the slow exit", 0, env.assistedMoves)
            env.controller.touchUp()
        }
        SystemClock.sleep(200L)
        env.onMain {
            assertEquals("Lift must not retry the pull", 0, env.assistedMoves)
        }
    }

    @Test
    fun strongInvalidationDiscardsStaleScansAndKeepsInFlightBounded() = withAsyncAssist { env ->
        val boundsA = Rect(100, 100, 200, 200)
        val boundsB = Rect(300, 300, 400, 400)
        env.onMain {
            assertEquals(SnapRect(100, 100, 200, 200), env.highlight)
            assertSnapAndBrakeActive(env.controller, boundsA)
            // Post an old-screen completion, then strongly invalidate before main drains it.
            env.controller.invalidateTargets(immediate = true)
            env.executor.queue.remove().run()
            env.bounds = boundsB
            env.controller.invalidateTargets(clearHighlight = true)
            assertNull(env.highlight)
            assertEquals(0, env.controller.snapTargetCountForTest())
        }
        env.onMain {
            assertEquals(0, env.controller.snapTargetCountForTest())
            assertNull(env.highlight)
            val staleClick = env.controller.resolveClickPoint(99f, 150f)
            assertFalse(staleClick.wasEdgeSnapped)
            assertEquals(99f, staleClick.x, 0.01f)
            assertEquals(150f, staleClick.y, 0.01f)
            assertEquals(1f to 1f, env.controller.adjust(1f, 1f, false))

            // Fresh scan for the new target restores highlight, braking, and click snap.
            env.pos = 350f to 350f
            env.controller.invalidateTargets(immediate = true, clearHighlight = true)
            env.executor.queue.remove().run()
        }
        env.onMain {
            assertEquals(SnapRect(300, 300, 400, 400), env.highlight)
            assertSnapAndBrakeActive(env.controller, boundsB)
            assertFalse(env.controller.resolveClickPoint(99f, 150f).wasEdgeSnapped)

            // Late off-thread task & posted stale callback must not disrupt a newer in-flight scan,
            // and repeated strong invalidations keep the single-slot executor queue bounded.
            env.controller.invalidateTargets(immediate = true)
            val staleTask = env.executor.queue.remove()
            env.bounds = boundsA
            env.pos = 150f to 150f
            env.controller.invalidateTargets(immediate = true, clearHighlight = true)
            staleTask.run()
            val afterStaleRun = env.executor.executeCount
            env.controller.invalidateTargets(immediate = true)
            assertEquals(afterStaleRun, env.executor.executeCount)
            assertEquals(1, env.executor.queue.size)

            env.executor.queue.remove().run()
            repeat(4) { env.controller.invalidateTargets(immediate = true, clearHighlight = true) }
            assertEquals(1, env.executor.queue.size)
        }
        env.onMain {
            assertEquals(0, env.controller.snapTargetCountForTest())
            assertNull(env.highlight)
            val latestCount = env.executor.executeCount
            env.controller.invalidateTargets(immediate = true)
            assertEquals(latestCount, env.executor.executeCount)
            assertEquals(1, env.executor.queue.size)
            env.executor.queue.remove().run()
        }
        env.onMain {
            assertEquals(SnapRect(100, 100, 200, 200), env.highlight)
            assertSnapAndBrakeActive(env.controller, boundsA)
        }
    }

    @Test
    fun normalInvalidationPreservesCachedTargetsAndInFlightScan() = withAsyncAssist { env ->
        val boundsA = Rect(100, 100, 200, 200)
        val boundsB = Rect(300, 300, 400, 400)
        env.onMain {
            assertEquals(SnapRect(100, 100, 200, 200), env.highlight)
            env.controller.invalidateTargets(clearHighlight = false)
            assertEquals(SnapRect(100, 100, 200, 200), env.highlight)
            assertSnapAndBrakeActive(env.controller, boundsA)

            env.controller.invalidateTargets(immediate = true, clearHighlight = false)
            val inFlightCount = env.executor.executeCount
            env.controller.invalidateTargets(clearHighlight = false)
            env.controller.invalidateTargets(immediate = true, clearHighlight = false)
            assertEquals(inFlightCount, env.executor.executeCount)
            assertEquals(1, env.executor.queue.size)
            assertEquals(SnapRect(100, 100, 200, 200), env.highlight)
            assertSnapAndBrakeActive(env.controller, boundsA)

            env.bounds = boundsB
            env.pos = 350f to 350f
            env.executor.queue.remove().run()
        }
        env.onMain {
            assertEquals(SnapRect(300, 300, 400, 400), env.highlight)
            assertSnapAndBrakeActive(env.controller, boundsB)
        }
    }

    private fun disableAllAssistFeatures(prefs: Prefs) {
        for (key in listOf("snap", "dwell", "relay", "gyro", "voice", "switch", "adaptive", "advanced_haptics", "gestures", "talkback")) {
            prefs.setFeatureEnabled(key, false)
        }
    }

    @Test
    fun asyncFocusNextSwitchOnlyCoversFirstRepeatCycleGuardsAndEmptyTargets() {
        val main = InstrumentationRegistry.getInstrumentation()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val saved = prefs.exportPortableSnapshot()
        val executor = ManualScanExecutor()
        var assist: AccessibilityAssist? = null
        var active = true
        var busy = false
        var unlocked = true
        var nowMs = 10_000L
        var pos = 0f to 0f

        val buttonA = SnapRect(40, 80, 160, 180)
        val buttonADup = SnapRect(41, 80, 160, 181)
        val tightWrapperA = SnapRect(28, 68, 172, 192)
        // Large clickable card (> 145,000 dp^2 at density 1..2, ~49% of 1080x1920) with a corner icon.
        val largeCard = SnapRect(40, 260, 940, 1380)
        val cornerIcon = SnapRect(860, 280, 920, 340)
        val fullBackdrop = SnapRect(0, 0, 1080, 1920)
        var layers = listOf(
            SnapWindowLayer(
                windowBounds = SnapRect(0, 0, 1080, 1920),
                rawClickables = listOf(fullBackdrop, tightWrapperA, buttonA, buttonADup, largeCard, cornerIcon),
                occludesLowerWindows = true,
            ),
        )

        try {
            main.runOnMainSync {
                disableAllAssistFeatures(prefs)
                prefs.setFeatureEnabled("switch", true)
                assist = AccessibilityAssist(
                    AssistService(context, true), prefs, { active }, { pos },
                    { dx, dy -> pos = pos.first + dx to pos.second + dy },
                    {}, {}, { true }, { Surface.ROTATION_0 },
                    busy = { busy },
                    asyncScanning = true,
                    screenBounds = { 1080 to 1920 },
                    scanExecutor = executor,
                    uptimeMs = { nowMs },
                    isUnlocked = { unlocked },
                    windowLayersOverrideForTest = { layers },
                )
                val controller = requireNotNull(assist)
                controller.refresh()
                controller.onMotion()
                controller.invalidateTargets()
                controller.touchDown()
                controller.touchUp()
                // Switch-only mode must NOT continuously scan before focus_next is requested.
                assertEquals(0, executor.executeCount)

                // First press on cold cache triggers one async scan; double-press does not duplicate scan.
                controller.execute("focus_next")
                assertEquals(1, executor.executeCount)
                assertEquals(1, executor.queue.size)
                assertEquals(0f to 0f, pos)
                controller.execute("focus_next")
                assertEquals(1, executor.executeCount)
                assertEquals(1, executor.queue.size)
                executor.queue.remove().run()
            }
            main.runOnMainSync {
                val controller = requireNotNull(assist)
                // Consumed once -> moved to buttonA.
                assertEquals(buttonA.centerX, pos.first, 0.5f)
                assertEquals(buttonA.centerY, pos.second, 0.5f)

                // Repeated presses use valid cache immediately without extra scans and preserve largeCard + cornerIcon without looping.
                controller.execute("focus_next")
                assertEquals(largeCard.centerX, pos.first, 0.5f)
                assertEquals(largeCard.centerY, pos.second, 0.5f)
                controller.execute("focus_next")
                assertEquals(cornerIcon.centerX, pos.first, 0.5f)
                assertEquals(cornerIcon.centerY, pos.second, 0.5f)
                controller.execute("focus_next")
                assertEquals(buttonA.centerX, pos.first, 0.5f)
                assertEquals(buttonA.centerY, pos.second, 0.5f)
                assertEquals(1, executor.executeCount)

                // Window switch invalidates pending focus_next and drops stale posted completion.
                controller.invalidateTargets(clearHighlight = true)
                assertEquals(1, executor.executeCount)
                pos = 10f to 10f
                controller.execute("focus_next")
                assertEquals(2, executor.executeCount)
                executor.queue.remove().run()
                controller.invalidateTargets(clearHighlight = true)
            }
            main.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(10f, pos.first, 0.5f)
                assertEquals(10f, pos.second, 0.5f)

                // Expired pending scan does not move cursor.
                controller.execute("focus_next")
                assertEquals(3, executor.executeCount)
                nowMs += FocusNextSelector.PENDING_SCAN_TIMEOUT_MS + 1L
                executor.queue.remove().run()
            }
            main.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(10f, pos.first, 0.5f)
                assertEquals(10f, pos.second, 0.5f)

                // User moving cursor / touchDown / other execute / suspend while scan is in flight cancels pending focus_next.
                controller.invalidateTargets(clearHighlight = true)
                pos = 20f to 20f
                controller.execute("focus_next")
                assertEquals(4, executor.executeCount)
                pos = 500f to 500f
                controller.onMotion()
                executor.queue.remove().run()
            }
            main.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(500f, pos.first, 0.5f)
                assertEquals(500f, pos.second, 0.5f)

                controller.invalidateTargets(clearHighlight = true)
                controller.execute("focus_next")
                controller.touchDown()
                controller.touchUp()
                executor.queue.remove().run()
            }
            main.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(500f, pos.first, 0.5f)

                controller.invalidateTargets(clearHighlight = true)
                controller.execute("focus_next")
                controller.execute("back")
                executor.queue.remove().run()
            }
            main.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(500f, pos.first, 0.5f)

                controller.invalidateTargets(clearHighlight = true)
                controller.execute("focus_next")
                controller.suspend()
                assertEquals(0, executor.queue.size)
                assertEquals(500f, pos.first, 0.5f)

                // Blocked / busy / locked / inactive / disabled must not move on completion.
                controller.invalidateTargets(clearHighlight = true)
                controller.execute("focus_next")
                controller.setBlocked(true)
                executor.queue.remove().run()
            }
            main.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(500f, pos.first, 0.5f)
                controller.setBlocked(false)

                controller.invalidateTargets(clearHighlight = true)
                controller.execute("focus_next")
                busy = true
                executor.queue.remove().run()
            }
            main.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(500f, pos.first, 0.5f)
                busy = false

                controller.invalidateTargets(clearHighlight = true)
                controller.execute("focus_next")
                unlocked = false
                executor.queue.remove().run()
            }
            main.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(500f, pos.first, 0.5f)
                unlocked = true

                controller.invalidateTargets(clearHighlight = true)
                controller.execute("focus_next")
                active = false
                executor.queue.remove().run()
            }
            main.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(500f, pos.first, 0.5f)
                active = true

                // Empty targets: pending request is consumed once with no movement and will not fire later.
                layers = emptyList()
                controller.invalidateTargets(clearHighlight = true)
                controller.execute("focus_next")
                executor.queue.remove().run()
            }
            main.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(500f, pos.first, 0.5f)
                assertEquals(500f, pos.second, 0.5f)

                // Disabling switch via refresh cancels pending focus_next cleanly.
                layers = listOf(SnapWindowLayer(SnapRect(0, 0, 1080, 1920), listOf(buttonA)))
                controller.invalidateTargets(clearHighlight = true)
                controller.execute("focus_next")
                prefs.setFeatureEnabled("switch", false)
                controller.refresh()
                assertEquals(0, executor.queue.size)
                assertEquals(500f, pos.first, 0.5f)
            }
        } finally {
            main.runOnMainSync {
                assist?.dispose()
                prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
            }
        }
    }

    @Test
    fun asyncFocusNextGesturesOnlyAndColdSnapFirstPressWorkEndToEnd() {
        val main = InstrumentationRegistry.getInstrumentation()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val saved = prefs.exportPortableSnapshot()
        val executor = ManualScanExecutor()
        var assist: AccessibilityAssist? = null
        var bounds = Rect(100, 100, 200, 200)
        var returnNullRoot = false
        var pos = 0f to 0f
        var nowMs = 20_000L

        try {
            // Part A: gestures-only with real AssistService node scanning in async mode.
            main.runOnMainSync {
                disableAllAssistFeatures(prefs)
                prefs.setFeatureEnabled("gestures", true)
                assist = AccessibilityAssist(
                    AssistService(context, true, targetBounds = { bounds }, nullRoot = { returnNullRoot }),
                    prefs, { true }, { pos },
                    { dx, dy -> pos = pos.first + dx to pos.second + dy },
                    {}, {}, { true }, { Surface.ROTATION_0 },
                    asyncScanning = true,
                    screenBounds = { 800 to 800 },
                    scanExecutor = executor,
                    uptimeMs = { nowMs },
                )
                val controller = requireNotNull(assist)
                controller.refresh()
                controller.onMotion()
                controller.invalidateTargets()
                assertEquals(0, executor.executeCount)

                controller.execute("focus_next")
                assertEquals(1, executor.executeCount)
                assertEquals(1, executor.queue.size)
                executor.queue.remove().run()
            }
            main.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(150f, pos.first, 0.5f)
                assertEquals(150f, pos.second, 0.5f)

                // Valid cache serves repeated press with no rescan.
                pos = 10f to 10f
                controller.execute("focus_next")
                assertEquals(150f, pos.first, 0.5f)
                assertEquals(150f, pos.second, 0.5f)
                assertEquals(1, executor.executeCount)

                // Dirty content invalidation does NOT scan continuously, but next focus_next scans on demand.
                bounds = Rect(300, 300, 400, 400)
                controller.invalidateTargets(clearHighlight = false)
                assertEquals(1, executor.executeCount)
                controller.execute("focus_next")
                assertEquals(2, executor.executeCount)
                executor.queue.remove().run()
            }
            main.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(350f, pos.first, 0.5f)
                assertEquals(350f, pos.second, 0.5f)

                // Real null root produces empty targets without moving.
                returnNullRoot = true
                controller.invalidateTargets(clearHighlight = true)
                controller.execute("focus_next")
                assertEquals(3, executor.executeCount)
                executor.queue.remove().run()
            }
            main.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(350f, pos.first, 0.5f)
                assertEquals(350f, pos.second, 0.5f)

                // Part B: snap-only cold-cache first press reuses the in-flight scan without dropping or duplicating.
                returnNullRoot = false
                bounds = Rect(100, 100, 200, 200)
                pos = 0f to 0f
                prefs.setFeatureEnabled("gestures", false)
                prefs.setFeatureEnabled("snap", true)
                controller.refresh()
                val afterRefreshCount = executor.executeCount
                assertEquals(1, executor.queue.size)
                controller.execute("focus_next")
                controller.execute("focus_next")
                assertEquals(afterRefreshCount, executor.executeCount)
                executor.queue.remove().run()
            }
            main.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(150f, pos.first, 0.5f)
                assertEquals(150f, pos.second, 0.5f)

                // Dirty cache while a prior scan is already in-flight waits for the fresh rescan before moving.
                pos = 10f to 10f
                controller.invalidateTargets(immediate = true, clearHighlight = false)
                val staleTask = executor.queue.remove()
                controller.invalidateTargets(clearHighlight = false)
                bounds = Rect(500, 500, 600, 600)
                controller.execute("focus_next")
                staleTask.run()
            }
            main.runOnMainSync {
                // Prior stale scan must NOT move cursor; fresh rescan is now queued.
                assertEquals(10f, pos.first, 0.5f)
                assertEquals(10f, pos.second, 0.5f)
                assertEquals(1, executor.queue.size)
                executor.queue.remove().run()
            }
            main.runOnMainSync {
                assertEquals(550f, pos.first, 0.5f)
                assertEquals(550f, pos.second, 0.5f)
            }
        } finally {
            main.runOnMainSync {
                assist?.dispose()
                prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
            }
        }
    }

    private class FakeVoiceSession : VoiceRecognizerSession {
        var callback: RecognitionListener? = null
        var startListeningCalls = 0
        var destroyed = false
        var failOnStartListening = false

        override fun setListener(listener: RecognitionListener) {
            callback = listener
        }

        override fun startListening(intent: Intent) {
            startListeningCalls++
            if (failOnStartListening) throw IllegalStateException("start failed")
        }

        override fun destroy() {
            destroyed = true
        }
    }

    private class FakeVoiceBackend : VoiceRecognizerBackend {
        var available = false
        var permissionGranted = false
        var availabilityChecks = 0
        var permissionChecks = 0
        var createCalls = 0
        var failNextCreate = false
        var failNextStartListening = false
        val sessions = mutableListOf<FakeVoiceSession>()

        override fun isOnDeviceAvailable(): Boolean {
            availabilityChecks++
            return available
        }

        override fun hasRecordAudioPermission(): Boolean {
            permissionChecks++
            return permissionGranted
        }

        override fun createRecognizer(): VoiceRecognizerSession? {
            createCalls++
            if (failNextCreate) {
                failNextCreate = false
                return null
            }
            return FakeVoiceSession().apply {
                if (failNextStartListening) {
                    failNextStartListening = false
                    failOnStartListening = true
                }
            }.also { sessions += it }
        }
    }

    private fun voiceResultBundle(word: String): Bundle = Bundle().apply {
        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(word))
    }

    @Test
    fun offlineVoiceEnforcesUnifiedGuardsStaleSessionIsolationAndBackoffRecovery() {
        val main = InstrumentationRegistry.getInstrumentation()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val saved = prefs.exportPortableSnapshot()
        var assist: AccessibilityAssist? = null
        var active = false
        var unlocked = false
        var nowMs = 10_000L
        val backend = FakeVoiceBackend()
        val messages = mutableListOf<Int>()
        val actions = mutableListOf<PadAction>()

        try {
            main.runOnMainSync {
                disableAllAssistFeatures(prefs)
                prefs.setFeatureEnabled("voice", true)
                assist = AccessibilityAssist(
                    AssistService(context, true), prefs, { active }, { 0f to 0f },
                    { _, _ -> }, {}, { actions.add(it) }, { true }, { Surface.ROTATION_0 },
                    uptimeMs = { nowMs },
                    isUnlocked = { unlocked },
                    voiceBackendOverride = backend,
                    onMessage = { messages.add(it) },
                )
                val controller = requireNotNull(assist)

                // Inactive or locked: never probes availability/permission or starts listening.
                controller.refresh()
                controller.touchDown()
                controller.touchUp()
                active = true
                controller.refresh()
                controller.touchDown()
                controller.touchUp()
                assertEquals(0, backend.availabilityChecks)
                assertEquals(0, backend.permissionChecks)
                assertEquals(0, backend.createCalls)

                // Expanded + unlocked + unavailable: notifies once, backs off touchDown checks.
                unlocked = true
                controller.refresh()
                assertEquals(1, backend.availabilityChecks)
                assertEquals(listOf(R.string.assist_voice_unavailable), messages)
                repeat(5) {
                    nowMs += 1_000L
                    controller.touchDown()
                    controller.touchUp()
                }
                assertEquals(1, backend.availabilityChecks)
                assertEquals(listOf(R.string.assist_voice_unavailable), messages)

                // After unavailable backoff elapses and recognition becomes available without mic permission:
                // records short no-permission backoff and checks permission before availability on retry.
                backend.available = true
                nowMs += OfflineVoicePolicy.UNAVAILABLE_BACKOFF_MS
                controller.touchDown()
                controller.touchUp()
                assertEquals(2, backend.availabilityChecks)
                assertEquals(1, backend.permissionChecks)
                assertEquals(0, backend.createCalls)
                repeat(4) {
                    nowMs += 500L
                    controller.touchDown()
                    controller.touchUp()
                }
                assertEquals(2, backend.availabilityChecks)
                assertEquals(1, backend.permissionChecks)
                nowMs += OfflineVoicePolicy.NO_PERMISSION_BACKOFF_MS
                controller.touchDown()
                controller.touchUp()
                assertEquals(2, backend.availabilityChecks)
                assertEquals(2, backend.permissionChecks)

                // Grant permission: explicit refresh recovers immediately and starts session #1.
                backend.permissionGranted = true
                controller.refresh()
                assertEquals(1, backend.sessions.size)
                val session1 = backend.sessions[0]
                assertEquals(1, session1.startListeningCalls)
                assertFalse(session1.destroyed)

                // Valid callback executes command.
                session1.callback!!.onResults(voiceResultBundle("back"))
                assertEquals(listOf(PadAction.BACK), actions)

                // Suspend and re-expand -> session #1 destroyed, session #2 active.
                active = false
                controller.suspend()
                assertTrue(session1.destroyed)
                active = true
                controller.refresh()
                assertEquals(2, backend.sessions.size)
                val session2 = backend.sessions[1]
                assertEquals(1, session2.startListeningCalls)

                // Stale callbacks from session #1 cannot execute commands or stop/toast session #2.
                val messagesBeforeStale = messages.size
                session1.callback!!.onResults(voiceResultBundle("home"))
                session1.callback!!.onError(SpeechRecognizer.ERROR_AUDIO)
                session1.callback!!.onError(SpeechRecognizer.ERROR_NO_MATCH)
                assertEquals(listOf(PadAction.BACK), actions)
                assertFalse(session2.destroyed)
                assertEquals(messagesBeforeStale, messages.size)

                // Revoking permission before callback stops session #2 without executing command.
                backend.permissionGranted = false
                session2.callback!!.onResults(voiceResultBundle("home"))
                assertTrue(session2.destroyed)
                assertEquals(listOf(PadAction.BACK), actions)

                // Locking screen before callback stops session #3 without executing command.
                backend.permissionGranted = true
                controller.refresh()
                val session3 = backend.sessions.last()
                unlocked = false
                session3.callback!!.onResults(voiceResultBundle("home"))
                assertTrue(session3.destroyed)
                assertEquals(listOf(PadAction.BACK), actions)

                // Hard error stops session, notifies once, backs off touchDown retries, and recovers cleanly.
                unlocked = true
                controller.refresh()
                val session4 = backend.sessions.last()
                val errorsBefore = messages.count { it == R.string.assist_voice_error }
                session4.callback!!.onError(SpeechRecognizer.ERROR_AUDIO)
                assertTrue(session4.destroyed)
                assertEquals(errorsBefore + 1, messages.count { it == R.string.assist_voice_error })

                val createsBeforeBackoff = backend.createCalls
                nowMs += 1_000L
                controller.touchDown()
                controller.touchUp()
                assertEquals(createsBeforeBackoff, backend.createCalls)

                // After initial 3s backoff elapses, touchDown retries; second hard error suppresses duplicate toast and doubles backoff to 6s.
                nowMs += OfflineVoicePolicy.HARD_ERROR_INITIAL_BACKOFF_MS
                controller.touchDown()
                controller.touchUp()
                assertEquals(createsBeforeBackoff + 1, backend.createCalls)
                val session5 = backend.sessions.last()
                session5.callback!!.onError(SpeechRecognizer.ERROR_AUDIO)
                assertTrue(session5.destroyed)
                assertEquals(errorsBefore + 1, messages.count { it == R.string.assist_voice_error })

                nowMs += OfflineVoicePolicy.HARD_ERROR_INITIAL_BACKOFF_MS
                controller.touchDown()
                controller.touchUp()
                assertEquals(createsBeforeBackoff + 1, backend.createCalls)

                // After 6s backoff elapses, touchDown retries and onReadyForSpeech resets streak & toast cooldown.
                nowMs += OfflineVoicePolicy.HARD_ERROR_INITIAL_BACKOFF_MS
                controller.touchDown()
                controller.touchUp()
                assertEquals(createsBeforeBackoff + 2, backend.createCalls)
                val session6 = backend.sessions.last()
                session6.callback!!.onReadyForSpeech(null)
                session6.callback!!.onError(SpeechRecognizer.ERROR_AUDIO)
                assertTrue(session6.destroyed)
                assertEquals(errorsBefore + 2, messages.count { it == R.string.assist_voice_error })

                // Explicit refresh bypasses backoff and recovers immediately.
                nowMs += 100L
                controller.refresh()
                assertEquals(createsBeforeBackoff + 3, backend.createCalls)
                val session7 = backend.sessions.last()
                assertFalse(session7.destroyed)

                // Soft error on an active session stays alive and schedules restart; insufficient-permissions error stops & backs off.
                session7.callback!!.onError(SpeechRecognizer.ERROR_NO_MATCH)
                assertFalse(session7.destroyed)
                session7.callback!!.onError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
                assertTrue(session7.destroyed)
                assertEquals(errorsBefore + 3, messages.count { it == R.string.assist_voice_error })

                // Null recognizer creation and startListening exceptions both enter hard-error backoff safely.
                nowMs += OfflineVoicePolicy.ERROR_TOAST_COOLDOWN_MS
                backend.failNextCreate = true
                controller.refresh()
                assertEquals(errorsBefore + 4, messages.count { it == R.string.assist_voice_error })

                backend.failNextStartListening = true
                controller.refresh()
                assertTrue(backend.sessions.last().destroyed)

                // Refresh while session is active revokes listening if permission is removed.
                controller.refresh()
                val session9 = backend.sessions.last()
                assertFalse(session9.destroyed)
                backend.permissionGranted = false
                controller.refresh()
                assertTrue(session9.destroyed)

                // Disabling voice destroys any active session cleanly.
                backend.permissionGranted = true
                controller.refresh()
                val session10 = backend.sessions.last()
                assertFalse(session10.destroyed)
                prefs.setFeatureEnabled("voice", false)
                controller.refresh()
                assertTrue(session10.destroyed)
            }
        } finally {
            main.runOnMainSync {
                assist?.dispose()
                prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
            }
        }
    }

    private class FakeSensorBackend : AssistSensorBackend {
        val registerRates = mutableListOf<AssistSensorRate>()
        var unregisterCount = 0
        var failNextRegister = false

        override fun register(rate: AssistSensorRate, listener: SensorEventListener): Boolean {
            registerRates += rate
            if (failNextRegister) {
                failNextRegister = false
                return false
            }
            return true
        }

        override fun unregister(listener: SensorEventListener) {
            unregisterCount++
        }
    }

    private fun fakeGravityEvent(gx: Float, gy: Float): SensorEvent =
        SensorEvent::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .newInstance(3)
            .apply {
                values[0] = gx
                values[1] = gy
                values[2] = 0f
            }

    @Test
    fun gyroAndAdaptiveSensorLifecycleCalibrationAndPlacementRetry() {
        val main = InstrumentationRegistry.getInstrumentation()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val saved = prefs.exportPortableSnapshot()
        var assist: AccessibilityAssist? = null
        var active = true
        var unlocked = true
        var nowMs = 1_000L
        var pos = 200f to 200f
        var moveCalls = 0
        var allowPlace = false
        val placeAttempts = mutableListOf<Int>()
        val placedSides = mutableListOf<Int>()
        val sensorBackend = FakeSensorBackend()
        try {
            main.runOnMainSync {
                for (key in listOf("snap", "dwell", "relay", "gyro", "voice", "switch", "adaptive", "advanced_haptics", "gestures", "talkback")) {
                    prefs.setFeatureEnabled(key, false)
                }
                prefs.setFeatureEnabled("gyro", true)
                assist = AccessibilityAssist(
                    AssistService(context, true), prefs, { active }, { pos },
                    { dx, dy -> pos = pos.first + dx to pos.second + dy; moveCalls++ },
                    {}, {},
                    { side ->
                        placeAttempts += side
                        if (allowPlace) {
                            placedSides += side
                            true
                        } else {
                            false
                        }
                    },
                    { Surface.ROTATION_0 },
                    uptimeMs = { nowMs },
                    isUnlocked = { unlocked },
                    sensorBackendOverride = sensorBackend,
                )
                val controller = requireNotNull(assist)

                // 1. Gyro-only stays unregistered in idle and avoids redundant unregister calls.
                controller.refresh()
                assertTrue(sensorBackend.registerRates.isEmpty())
                assertEquals(0, sensorBackend.unregisterCount)
                assertNull(controller.currentSensorRateForTest())

                // Finger down registers HIGH; first sample calibrates without jumping; second sample moves.
                controller.touchDown()
                assertEquals(listOf(AssistSensorRate.HIGH), sensorBackend.registerRates)
                assertEquals(0, sensorBackend.unregisterCount)
                assertEquals(AssistSensorRate.HIGH, controller.currentSensorRateForTest())

                controller.onSensorChanged(fakeGravityEvent(5.0f, 1.0f))
                assertEquals(0, moveCalls)
                assertEquals(200f to 200f, pos)

                nowMs += 20L
                controller.onSensorChanged(fakeGravityEvent(6.0f, 1.0f))
                assertEquals(1, moveCalls)
                assertTrue(pos.first > 200f)

                // Blocking while held unregisters; unblocking re-registers HIGH and recalibrates without jump.
                val posBeforeBlock = pos
                controller.setBlocked(true)
                assertEquals(1, sensorBackend.unregisterCount)
                assertNull(controller.currentSensorRateForTest())

                controller.setBlocked(false)
                assertEquals(listOf(AssistSensorRate.HIGH, AssistSensorRate.HIGH), sensorBackend.registerRates)
                nowMs += 20L
                controller.onSensorChanged(fakeGravityEvent(-4.0f, 3.0f))
                assertEquals(1, moveCalls)
                assertEquals(posBeforeBlock, pos)

                // Release unregisters once; extra release/suspend does NOT unregister again.
                controller.touchUp()
                assertEquals(2, sensorBackend.unregisterCount)
                assertNull(controller.currentSensorRateForTest())
                controller.touchUp()
                controller.suspend()
                assertEquals(2, sensorBackend.unregisterCount)

                // 2. Adaptive-only idles at LOW, stays LOW during touch, and unregisters cleanly on suspend.
                prefs.setFeatureEnabled("gyro", false)
                prefs.setFeatureEnabled("adaptive", true)
                controller.refresh()
                assertEquals(AssistSensorRate.LOW, sensorBackend.registerRates.last())
                val regAfterAdaptiveRefresh = sensorBackend.registerRates.size
                val unregAfterAdaptiveRefresh = sensorBackend.unregisterCount

                controller.touchDown()
                controller.touchUp()
                assertEquals(regAfterAdaptiveRefresh, sensorBackend.registerRates.size)
                assertEquals(unregAfterAdaptiveRefresh, sensorBackend.unregisterCount)

                // Suspend while active is still true must NOT re-register sensor inside touchUp.
                controller.touchDown()
                controller.suspend()
                assertEquals(regAfterAdaptiveRefresh, sensorBackend.registerRates.size)
                assertEquals(unregAfterAdaptiveRefresh + 1, sensorBackend.unregisterCount)
                assertNull(controller.currentSensorRateForTest())

                // 3. Adaptive + gyro switches LOW -> HIGH on press, recalibrates without jump,
                // switches HIGH -> LOW on release, and never re-registers LOW on suspend.
                prefs.setFeatureEnabled("gyro", true)
                controller.refresh()
                assertEquals(AssistSensorRate.LOW, controller.currentSensorRateForTest())

                val regsBeforePress = sensorBackend.registerRates.size
                val unregsBeforePress = sensorBackend.unregisterCount
                controller.touchDown()
                assertEquals(regsBeforePress + 1, sensorBackend.registerRates.size)
                assertEquals(AssistSensorRate.HIGH, sensorBackend.registerRates.last())
                assertEquals(unregsBeforePress + 1, sensorBackend.unregisterCount)

                val movesBeforePressSample = moveCalls
                nowMs += 20L
                controller.onSensorChanged(fakeGravityEvent(7.0f, -2.0f))
                assertEquals(movesBeforePressSample, moveCalls)

                controller.touchUp()
                assertEquals(AssistSensorRate.LOW, controller.currentSensorRateForTest())

                controller.touchDown()
                assertEquals(AssistSensorRate.HIGH, controller.currentSensorRateForTest())
                val regsBeforeSuspend = sensorBackend.registerRates.size
                val unregsBeforeSuspend = sensorBackend.unregisterCount
                controller.suspend()
                assertEquals(regsBeforeSuspend, sensorBackend.registerRates.size)
                assertEquals(unregsBeforeSuspend + 1, sensorBackend.unregisterCount)
                assertNull(controller.currentSensorRateForTest())

                // 4. Adaptive placement: conflict failure is NOT marked applied, suppresses busy retries,
                // retries ONCE on conflict clear while fresh, and drops stale/superseded postures.
                controller.refresh()
                allowPlace = false
                nowMs += 100L
                controller.onSensorChanged(fakeGravityEvent(5.0f, 0f))
                nowMs += 1_550L
                controller.onSensorChanged(fakeGravityEvent(5.0f, 0f))
                assertEquals(listOf(0), placeAttempts)
                assertTrue(placedSides.isEmpty())
                assertEquals(AdaptivePlacementPolicy.NO_POSTURE, controller.appliedAdaptivePostureForTest())

                // Subsequent ticks in LEFT must not busy-retry while locked/dragging/resizing.
                for (i in 0 until 4) {
                    nowMs += 200L
                    controller.onSensorChanged(fakeGravityEvent(5.0f, 0f))
                }
                assertEquals(1, placeAttempts.size)

                // Conflict clears while fresh -> retries ONCE and marks applied.
                allowPlace = true
                nowMs += 200L
                controller.onAdaptivePlacementConflictCleared()
                assertEquals(listOf(0, 0), placeAttempts)
                assertEquals(listOf(0), placedSides)
                assertEquals(0, controller.appliedAdaptivePostureForTest())

                // Further conflict clears do NOT re-place.
                nowMs += 100L
                controller.onAdaptivePlacementConflictCleared()
                assertEquals(listOf(0, 0), placeAttempts)

                // Expired deferred posture must NOT be replayed when conflict clears late.
                allowPlace = false
                nowMs += 200L
                controller.onSensorChanged(fakeGravityEvent(-5.0f, 0f))
                nowMs += 1_550L
                controller.onSensorChanged(fakeGravityEvent(-5.0f, 0f))
                assertEquals(listOf(0, 0, 2), placeAttempts)
                assertEquals(0, controller.appliedAdaptivePostureForTest())

                allowPlace = true
                nowMs += AdaptivePlacementPolicy.STALE_POSTURE_MS + 100L
                controller.onAdaptivePlacementConflictCleared()
                assertEquals(listOf(0, 0, 2), placeAttempts)
                assertEquals(listOf(0), placedSides)
                assertEquals(0, controller.appliedAdaptivePostureForTest())

                // Posture changed before conflict clear cancels deferred posture.
                allowPlace = false
                nowMs += 200L
                controller.onSensorChanged(fakeGravityEvent(-5.0f, 0f))
                nowMs += 1_550L
                controller.onSensorChanged(fakeGravityEvent(-5.0f, 0f))
                assertEquals(listOf(0, 0, 2, 2), placeAttempts)
                nowMs += 200L
                controller.onSensorChanged(fakeGravityEvent(0f, 0f)) // back to CENTER
                allowPlace = true
                nowMs += 100L
                controller.onAdaptivePlacementConflictCleared()
                assertEquals(listOf(0, 0, 2, 2), placeAttempts)
                assertEquals(listOf(0), placedSides)
            }
        } finally {
            main.runOnMainSync {
                assist?.dispose()
                prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
            }
        }
    }

    @Test
    fun onMotionSkipsTargetHitTestAndDwellWhenSnapOnlyAndPreservesFeatureCombinations() {
        val main = InstrumentationRegistry.getInstrumentation()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val saved = prefs.exportPortableSnapshot()
        var assist: AccessibilityAssist? = null
        var nowMs = 1_000L
        var pos = 150f to 150f
        var highlight: SnapRect? = null
        var clicks = 0
        val vibrations = mutableListOf<Pair<LongArray, IntArray>>()
        val targetRect = SnapRect(100, 100, 200, 200)
        try {
            main.runOnMainSync {
                for (key in listOf("snap", "dwell", "relay", "gyro", "voice", "switch", "adaptive", "advanced_haptics", "gestures", "talkback")) {
                    prefs.setFeatureEnabled(key, false)
                }
                prefs.haptics = true
                prefs.dwellDelayMs = 400
                prefs.setFeatureEnabled("snap", true)
                assist = AccessibilityAssist(
                    AssistService(context, true, targetBounds = { Rect(100, 100, 200, 200) }),
                    prefs,
                    { true },
                    { pos },
                    { dx, dy -> pos = pos.first + dx to pos.second + dy },
                    { clicks++ },
                    {},
                    { true },
                    { Surface.ROTATION_0 },
                    onSnapHighlightChanged = { target, _ -> highlight = target?.rect },
                    screenBounds = { 800 to 800 },
                    uptimeMs = { nowMs },
                    onVibrateForTest = { timings, amplitudes -> vibrations += timings to amplitudes },
                )
                val controller = requireNotNull(assist)

                // 1. Snap-only: scan builds snap snapshot without eagerly building focus_next candidates.
                controller.refresh()
                assertEquals(1, controller.snapTargetCountForTest())
                assertFalse(controller.hasBuiltFocusNextCandidatesForTest())

                // onMotion skips targetRects hit-test and dwell maintenance while keeping snap hover & dirty rescan.
                controller.onMotion()
                assertEquals(0, controller.motionTargetHitTestCountForTest)
                assertEquals(0, controller.dwellMaintenanceCountForTest)
                assertFalse(controller.hasTargetBoundsForTest())
                assertFalse(controller.hasDwellBoundsForTest())
                assertEquals(targetRect, highlight)

                controller.invalidateTargets(clearHighlight = false)
                nowMs += 200L
                controller.onMotion()
                assertEquals(1, controller.snapTargetCountForTest())
                assertFalse(controller.hasBuiltFocusNextCandidatesForTest())
                assertEquals(0, controller.motionTargetHitTestCountForTest)
                assertEquals(0, controller.dwellMaintenanceCountForTest)
                assertEquals(targetRect, highlight)

                // Touch + snap adjust + move-away cancel still skips targetRects hit-test and dwell state.
                controller.touchDown()
                controller.adjust(4f, 4f, dragging = false, cursorSpeedDpPerSec = 20f)
                pos = 400f to 400f
                controller.onMotion()
                controller.touchUp(allowReleaseSnap = false)
                assertEquals(0, controller.motionTargetHitTestCountForTest)
                assertEquals(0, controller.dwellMaintenanceCountForTest)
                assertFalse(controller.hasDwellBoundsForTest())
                assertTrue(vibrations.isEmpty())
                assertNull(highlight)

                // On-demand focus_next still works in snap-only mode and caches candidates lazily.
                pos = 0f to 0f
                controller.execute("focus_next")
                assertTrue(controller.hasBuiltFocusNextCandidatesForTest())
                assertEquals(150f, pos.first, 0.5f)
                assertEquals(150f, pos.second, 0.5f)

                // 2. Snap + advanced_haptics: hit-tests targetRects and vibrates, still skips dwell.
                prefs.setFeatureEnabled("advanced_haptics", true)
                controller.refresh()
                controller.onMotion()
                assertEquals(1, controller.motionTargetHitTestCountForTest)
                assertEquals(0, controller.dwellMaintenanceCountForTest)
                assertTrue(controller.hasTargetBoundsForTest())
                assertFalse(controller.hasDwellBoundsForTest())
                assertEquals(1, vibrations.size)
                assertEquals(targetRect, highlight)

                // Staying inside the same target does not re-trigger entry vibration.
                pos = 160f to 160f
                controller.onMotion()
                assertEquals(1, vibrations.size)

                // Moving outside while fingerDown triggers motion haptic after >180ms cooldown.
                controller.touchDown()
                pos = 400f to 400f
                nowMs += 200L
                controller.onMotion()
                assertFalse(controller.hasTargetBoundsForTest())
                assertEquals(2, vibrations.size)
                controller.touchUp(allowReleaseSnap = false)

                // 3. Snap + dwell + advanced_haptics: maintains dwell bounds alongside snap hover & haptics.
                prefs.setFeatureEnabled("dwell", true)
                controller.refresh()
                pos = 150f to 150f
                controller.onMotion()
                assertEquals(4, controller.motionTargetHitTestCountForTest)
                assertEquals(1, controller.dwellMaintenanceCountForTest)
                assertTrue(controller.hasTargetBoundsForTest())
                assertTrue(controller.hasDwellBoundsForTest())
                assertEquals(targetRect, highlight)

                // Moving far outside target resets dwell bounds cleanly.
                pos = 500f to 500f
                controller.onMotion()
                assertEquals(2, controller.dwellMaintenanceCountForTest)
                assertFalse(controller.hasTargetBoundsForTest())
                assertFalse(controller.hasDwellBoundsForTest())

                // Disabling dwell clears dwell bounds and stops dwell maintenance on motion.
                pos = 150f to 150f
                controller.onMotion()
                assertTrue(controller.hasDwellBoundsForTest())
                prefs.setFeatureEnabled("dwell", false)
                controller.refresh()
                assertFalse(controller.hasDwellBoundsForTest())
                val dwellCountBefore = controller.dwellMaintenanceCountForTest
                controller.onMotion()
                assertEquals(dwellCountBefore, controller.dwellMaintenanceCountForTest)
                assertFalse(controller.hasDwellBoundsForTest())

                // 4. Snap + talkback: hit-tests TalkBack AccessibilityNodeInfo targets without dwell, keeps snap hover.
                prefs.setFeatureEnabled("advanced_haptics", false)
                prefs.setFeatureEnabled("talkback", true)
                controller.refresh()
                val hitCountBeforeTalkback = controller.motionTargetHitTestCountForTest
                controller.onMotion()
                assertEquals(hitCountBeforeTalkback + 1, controller.motionTargetHitTestCountForTest)
                assertEquals(dwellCountBefore, controller.dwellMaintenanceCountForTest)
                assertTrue(controller.hasTargetBoundsForTest())
                assertFalse(controller.hasDwellBoundsForTest())
                assertEquals(targetRect, highlight)

                // 5. Dwell-only (snap off): hit-tests targetRects and maintains dwell without snap highlight.
                prefs.setFeatureEnabled("talkback", false)
                prefs.setFeatureEnabled("snap", false)
                prefs.setFeatureEnabled("dwell", true)
                controller.refresh()
                assertNull(highlight)
                val hitCountBeforeDwellOnly = controller.motionTargetHitTestCountForTest
                controller.onMotion()
                assertEquals(hitCountBeforeDwellOnly + 1, controller.motionTargetHitTestCountForTest)
                assertEquals(dwellCountBefore + 1, controller.dwellMaintenanceCountForTest)
                assertTrue(controller.hasTargetBoundsForTest())
                assertTrue(controller.hasDwellBoundsForTest())
                assertNull(highlight)
                assertEquals(0, clicks)
            }
        } finally {
            main.runOnMainSync {
                assist?.dispose()
                prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
            }
        }
    }

    @Test
    fun tileLifecycleHandlesMissingQuickSettingsTileAndClickFallbacks() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tile = TestTileService(context)
        tile.onTileAdded()
        tile.onStartListening()
        tile.onClick()
        tile.onStartListening()
    }

    @Test
    fun dwellResetsCountdownOnWindowChangeAndLatchesAfterFiringUntilMoved() {
        val main = InstrumentationRegistry.getInstrumentation()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val saved = prefs.exportPortableSnapshot()
        var assist: AccessibilityAssist? = null
        var nowMs = 1_000L
        var pos = 150f to 150f
        var clicks = 0
        try {
            main.runOnMainSync {
                disableAllAssistFeatures(prefs)
                prefs.setFeatureEnabled("dwell", true)
                prefs.dwellDelayMs = 500
                assist = AccessibilityAssist(
                    AssistService(context, true), prefs, { true }, { pos },
                    { dx, dy -> pos = pos.first + dx to pos.second + dy },
                    { clicks++ }, {}, { true }, { Surface.ROTATION_0 },
                    uptimeMs = { nowMs },
                )
                val controller = requireNotNull(assist)
                controller.refresh()
                controller.touchDown()
                val start0 = controller.dwellStartForTest()
                assertFalse(controller.dwellFiredForTest())

                // Window switch or scroll while countdown is running restarts the countdown from nowMs.
                nowMs += 300L
                controller.invalidateTargets(clearHighlight = true)
                assertEquals(start0 + 300L, controller.dwellStartForTest())
                assertFalse(controller.dwellFiredForTest())
                assertFalse(controller.hasDwellBoundsForTest())
                // Advance fake clock past dwellDelayMs and wait for dwellTick (80ms interval) to fire once.
                nowMs += 600L
            }
            SystemClock.sleep(150L)
            main.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals(1, clicks)
                assertTrue(controller.dwellFiredForTest())

                // Popup/window switch right after dwell fired while finger stays still MUST NOT reset dwellFired.
                controller.invalidateTargets(clearHighlight = true)
                assertTrue(controller.dwellFiredForTest())
                assertFalse(controller.hasDwellBoundsForTest())
                nowMs += 600L
            }
            SystemClock.sleep(150L)
            main.runOnMainSync {
                val controller = requireNotNull(assist)
                assertEquals("Stationary finger must not auto-click popup repeatedly", 1, clicks)

                // Moving > 12dp away rearms dwell cleanly.
                pos = 400f to 400f
                controller.onMotion()
                assertFalse(controller.dwellFiredForTest())
            }
        } finally {
            main.runOnMainSync {
                assist?.dispose()
                prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
            }
        }
    }

    @Test
    fun switchKeysMatchBeforeWindowQueryPairByDeviceAndCountFailedChildFetches() {
        val main = InstrumentationRegistry.getInstrumentation()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val saved = prefs.exportPortableSnapshot()
        var rootQueries = 0
        var assist: AccessibilityAssist? = null
        val countingService = object : AccessibilityService() {
            init { attachBaseContext(context) }
            override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
            override fun onInterrupt() = Unit
            @Suppress("DEPRECATION")
            override fun getRootInActiveWindow(): AccessibilityNodeInfo? {
                rootQueries++
                return AccessibilityNodeInfo.obtain().apply {
                    packageName = "test.target"
                    isVisibleToUser = true
                    isEnabled = true
                    isClickable = true
                    setBoundsInScreen(Rect(100, 100, 200, 200))
                }
            }
        }
        try {
            main.runOnMainSync {
                disableAllAssistFeatures(prefs)
                prefs.setFeatureEnabled("switch", true)
                prefs.setSwitchKey(0, KeyEvent.KEYCODE_F8)
                prefs.setSwitchAction(0, "click")
                assist = AccessibilityAssist(
                    countingService,
                    prefs,
                    { true },
                    { 150f to 150f },
                    { _, _ -> },
                    {},
                    {},
                    { true },
                    { Surface.ROTATION_0 },
                    isUnlocked = { true },
                    isExternalSwitchEvent = { it.deviceId > 0 },
                )
                val controller = requireNotNull(assist)
                controller.refresh()

                // 1. Unbound external key must return false with ZERO rootInActiveWindow IPC queries.
                val queriesBefore = rootQueries
                val unboundDown = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 0, 0, 10, 0)
                assertFalse(controller.key(unboundDown))
                assertEquals("Unbound external key must not query rootInActiveWindow", queriesBefore, rootQueries)

                // 2. Bound external key on device 10 consumes DOWN, queries active window once,
                //    does NOT swallow UP from device 20, and consumes paired UP from device 10 only once.
                val boundDownDev10 = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F8, 0, 0, 10, 0)
                assertTrue(controller.key(boundDownDev10))
                assertEquals(queriesBefore + 1, rootQueries)

                val upDev20 = KeyEvent(0L, 0L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_F8, 0, 0, 20, 0)
                assertFalse("Lost UP on device 10 must not swallow UP on device 20", controller.key(upDev20))

                val upDev10 = KeyEvent(0L, 0L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_F8, 0, 0, 10, 0)
                assertTrue(controller.key(upDev10))
                assertFalse("Consumed pair must be removed after matching UP", controller.key(upDev10))

                // 3. scanChildrenWithinBudget updates queue cap dynamically as items are enqueued,
                //    AND still counts null/failed attempts toward MAX_RAW_CHILDREN_PER_WINDOW (3000).
                var queueSize = 0
                var enqueuedAttempts = 0
                scanChildrenWithinBudget(
                    rawChildCount = 500,
                    winVisited = 1195,
                    totalVisited = 1195,
                    winRawInspected = 0,
                    totalRawInspected = 0,
                    currentQueueSize = { queueSize },
                    onRawAttempt = { enqueuedAttempts++ },
                    visitChild = { queueSize++ },
                )
                assertEquals("Dynamic queue limit must stop once queueSize + winVisited hits 1200", 5, queueSize)
                assertEquals(5, enqueuedAttempts)

                var failedAttempts = 0
                var winRaw = 0
                var totalRaw = 0
                repeat(10) {
                    scanChildrenWithinBudget(
                        rawChildCount = 500,
                        winVisited = 1,
                        totalVisited = 1,
                        winRawInspected = winRaw,
                        totalRawInspected = totalRaw,
                        currentQueueSize = { 0 },
                        onRawAttempt = { winRaw++; totalRaw++; failedAttempts++ },
                        visitChild = { /* simulates null/throwing getChild */ },
                    )
                }
                assertEquals(3000, failedAttempts)
                assertEquals(3000, winRaw)
                assertEquals(3000, totalRaw)
            }
        } finally {
            main.runOnMainSync {
                assist?.dispose()
                prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
            }
        }
    }

    @Test
    fun corruptGestureLibraryRefusesOverwriteAndPreservesBindingOnRemove() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(context)
        val file = java.io.File(context.filesDir, "assist-gestures")
        val originalBytes = file.takeIf { it.exists() }?.readBytes()
        val testName = "corrupt-keep-${SystemClock.uptimeMillis()}"
        val shape = Gesture().apply {
            addStroke(GestureStroke(arrayListOf(
                GesturePoint(0f, 0f, 0L),
                GesturePoint(120f, 0f, 30L),
                GesturePoint(120f, 120f, 60L),
            )))
        }
        try {
            val corruptPayload = "not-a-valid-gesture-store".toByteArray()
            file.writeBytes(corruptPayload)
            GestureShortcuts.resetCacheForTest()
            prefs.setGestureAction(testName, "home")

            assertFalse("save() must refuse to overwrite unreadable existing library", GestureShortcuts.save(context, testName, shape))
            assertArrayEquals(corruptPayload, file.readBytes())
            assertFalse("remove() must fail on unreadable existing library", GestureShortcuts.remove(context, testName, prefs))
            assertEquals("remove() failure must keep existing gesture action binding", "home", prefs.gestureAction(testName))
            assertArrayEquals(corruptPayload, file.readBytes())

            // Unknown format version (v2): AOSP GestureLibraries.load() falsely returns true!
            val v2Payload = java.io.ByteArrayOutputStream().also { baos ->
                java.io.DataOutputStream(baos).use { out ->
                    out.writeShort(2)
                    out.writeInt(0)
                }
            }.toByteArray()
            file.writeBytes(v2Payload)
            GestureShortcuts.resetCacheForTest()
            assertFalse("save() must refuse unknown GestureStore version v2", GestureShortcuts.save(context, testName, shape))
            assertArrayEquals(v2Payload, file.readBytes())
            assertFalse("remove() must fail on unknown GestureStore version v2", GestureShortcuts.remove(context, testName, prefs))
            assertEquals("home", prefs.gestureAction(testName))

            // Valid empty v1 store remains usable for save & remove.
            val emptyV1 = java.io.ByteArrayOutputStream().also { baos ->
                java.io.DataOutputStream(baos).use { out ->
                    out.writeShort(1)
                    out.writeInt(0)
                }
            }.toByteArray()
            file.writeBytes(emptyV1)
            GestureShortcuts.resetCacheForTest()
            assertTrue(GestureShortcuts.names(context).isEmpty())
            assertTrue(GestureShortcuts.save(context, testName, shape))
            assertTrue(GestureShortcuts.names(context).contains(testName))
            assertTrue(GestureShortcuts.remove(context, testName, prefs))
            assertNull(prefs.gestureAction(testName))
        } finally {
            prefs.clearGestureAction(testName)
            if (originalBytes == null) file.delete() else file.writeBytes(originalBytes)
            GestureShortcuts.resetCacheForTest()
            GestureShortcuts.preload(context)
        }
    }

    private class TestTileService(context: Context) : TouchpadTileService() {
        init { attachBaseContext(context) }
    }
}
