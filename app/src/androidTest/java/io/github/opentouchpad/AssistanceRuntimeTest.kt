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
            isClickable = true
            setBoundsInScreen(Rect(targetBounds()))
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
                    { _, _ -> }, {}, {}, {}, { Surface.ROTATION_0 },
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
                    { _, _ -> }, {}, {}, {}, { Surface.ROTATION_0 },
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
                    { _, _ -> }, {}, {}, {}, { Surface.ROTATION_0 },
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
