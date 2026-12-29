package io.github.opentouchpad.e2e

import android.app.UiAutomation
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.github.opentouchpad.LIVE_GESTURE_MIN_API
import io.github.opentouchpad.MainActivity
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.TouchpadService
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TwoFingerLifecycleE2ETest : ServiceE2ETestBase() {
    private inner class Contact(val pad: View) {
        private val start = SystemClock.uptimeMillis()
        private val location = IntArray(2).also { pad.getLocationOnScreen(it) }
        private val x = location[0] + pad.width * 0.4f
        private val y = location[1] + pad.height * 0.5f

        fun send(action: Int, dx: Float = 0f) {
            dispatchScreenTouch(pad, location, action, start, SystemClock.uptimeMillis(), x + dx, y)
        }
    }

    private fun begin(service: TouchpadService, action: PadAction): Contact {
        val state = service.snapshotOverlayStateForTest()
        service.moveCursorForTest(state.screenW * 0.5f, state.screenH * 0.3f)
        service.performAction(action, false)
        assertEquals(action, service.snapshotOverlayStateForTest().activeMode)
        return Contact(requireNotNull(service.padAreaForTest())).also {
            it.send(MotionEvent.ACTION_DOWN)
            assertTrue(service.snapshotOverlayStateForTest().padFingerDown)
            it.send(MotionEvent.ACTION_MOVE, 90f)
            assertTrue(service.twoFingerGuideForTest != null)
        }
    }

    private fun assertIdle(service: TouchpadService) {
        val state = service.snapshotOverlayStateForTest()
        assertNull(state.activeMode)
        assertNull(state.twoFingerState)
        assertFalse(state.padFingerDown || state.gestureBusy || state.passThroughActive)
        assertNull(service.twoFingerGuideForTest)
        assertNull(service.anchorPinForTest)
    }

    private fun freezeRotation(rotation: Int) {
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        assertTrue("Window manager rejected rotation=$rotation", automation.setRotation(rotation))
    }

    private fun awaitRotation(service: TouchpadService, expected: Int, awake: Boolean) {
        val displays = requireNotNull(targetContext.getSystemService(DisplayManager::class.java))
        var display: Int? = null
        var panel: Int? = null
        var landscape = false
        val retryAt = SystemClock.uptimeMillis() + 2_000L
        var retried = false
        val ready = waitUntil(timeoutMs = 10_000L) {
            var aligned = false
            var screenOff = false
            instrumentation.runOnMainSync {
                display = displays.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
                panel = service.panelViewForTest()?.display?.rotation
                landscape = service.resources.configuration.orientation ==
                    android.content.res.Configuration.ORIENTATION_LANDSCAPE
                val state = service.snapshotOverlayStateForTest()
                screenOff = state.screenOff
                aligned = display == expected && if (awake) {
                    !state.screenOff && panel == expected && state.rotation == expected && state.isLandscape == landscape &&
                        state.panelAttached && state.cursorAttached && state.cursorVisible
                } else {
                    // Only the system display should have moved. The sleeping service keeps old bounds.
                    state.screenOff && landscape != state.isLandscape
                }
            }
            if (!awake && screenOff && display != null && display != expected &&
                !retried && SystemClock.uptimeMillis() >= retryAt
            ) {
                // Re-issue once if the API 31 display rotation still lags while sleeping.
                retried = true
                setUserRotation(expected)
            }
            aligned
        }
        if (!ready) throw AssertionError(
            "Expected rotation=$expected awake=$awake, display=$display panel=$panel landscape=$landscape " +
                "retried=$retried state=${snapshotOnMain(service)}",
        )
    }

    @Test
    fun screenOffDuringPreviewDefersRotationAndSurvivesInterruptAndWake() {
        // Restoring automatic rotation in the preceding test may still be asynchronous.
        setUserRotation(Surface.ROTATION_0)
        freezeRotation(UiAutomation.ROTATION_FREEZE_0)
        val service = enableAccessibilityService()
        ActivityScenario.launch(MainActivity::class.java).use {
            instrumentation.waitForIdleSync()
            awaitRotation(service, Surface.ROTATION_0, awake = true)
            assertTrue(waitForPadReady(service))
            val initial = snapshotOnMain(service)
            val next = Surface.ROTATION_90
            lateinit var old: Contact
            try {
                instrumentation.runOnMainSync {
                    old = begin(service, PadAction.TWO_FINGER_ANCHOR)
                    val pin = requireNotNull(service.anchorPinForTest)
                    service.simulateScreenPowerForTest(true)
                    assertFalse(pin.isAttachedToWindow)
                    assertIdle(service)
                    service.onInterrupt()
                    old.send(MotionEvent.ACTION_UP, 120f)
                    old.send(MotionEvent.ACTION_DOWN)
                    assertTrue(service.snapshotOverlayStateForTest().screenOff)
                    assertIdle(service)
                }
                freezeRotation(UiAutomation.ROTATION_FREEZE_90)
                awaitRotation(service, next, awake = false)
                instrumentation.runOnMainSync {
                    assertTrue(old.pad === service.padAreaForTest())
                    assertEquals(initial.rotation, service.snapshotOverlayStateForTest().rotation)
                    assertIdle(service)
                    service.simulateScreenPowerForTest(false)
                }
                awaitRotation(service, next, awake = true)
                assertTrue(snapshotOnMain(service).isLandscape != initial.isLandscape)
                assertTrue(waitForPadReady(service))
                instrumentation.runOnMainSync {
                    assertNotSame(old.pad, service.padAreaForTest())
                    assertIdle(service)
                    begin(service, PadAction.TWO_FINGER_ZOOM)
                }
                freezeRotation(UiAutomation.ROTATION_FREEZE_0)
                awaitRotation(service, initial.rotation, awake = true)
                assertTrue("Live rotation failed to retire zoom", waitUntil(timeoutMs = 8000) {
                    val state = snapshotOnMain(service)
                    state.rotation == initial.rotation && state.panelAttached && !state.padFingerDown &&
                        state.twoFingerState == null
                })
                assertTrue(waitForPadReady(service))
                instrumentation.runOnMainSync { assertIdle(service) }
            } finally {
                instrumentation.runOnMainSync {
                    if (service.snapshotOverlayStateForTest().screenOff) service.simulateScreenPowerForTest(false)
                }
                freezeRotation(UiAutomation.ROTATION_UNFREEZE)
            }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 36)
    fun systemSleepAndHalfTurnDiscardBothContactsWithoutChangingBounds() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("virtualTouch") == "true")
        val service = enableAccessibilityService()
        ActivityScenario.launch(MainActivity::class.java).use {
            assertTrue(waitForPadReady(service))
            instrumentation.runOnMainSync { begin(service, PadAction.TWO_FINGER_ROTATE) }
            instrumentation.sendStatus(2, Bundle().apply { putString("dualProbe", "sleep") })
            assertTrue("Missing screen-off broadcast", waitUntil(15_000, 50) { snapshotOnMain(service).screenOff })
            instrumentation.runOnMainSync {
                assertIdle(service)
                service.onInterrupt()
                assertIdle(service)
            }
            instrumentation.sendStatus(2, Bundle().apply { putString("dualProbe", "screenOff idle=true") })
            assertTrue("Missing screen-on broadcast after system sleep", waitUntil(25_000) {
                !snapshotOnMain(service).screenOff
            })
            assertTrue(waitForPadReady(service))
            instrumentation.runOnMainSync { assertIdle(service) }
            instrumentation.sendStatus(2, Bundle().apply { putString("dualProbe", "screenOn idle=true") })
            val initial = snapshotOnMain(service)
            val opposite = (initial.rotation + 2) % 4
            lateinit var original: Contact
            instrumentation.runOnMainSync { original = begin(service, PadAction.TWO_FINGER_ZOOM) }
            try {
                setUserRotation(opposite)
                assertTrue("Display did not make a half turn", waitUntil(timeoutMs = 8000) {
                    var turned = false
                    instrumentation.runOnMainSync { turned = service.panelViewForTest()?.display?.rotation == opposite }
                    turned
                })
                instrumentation.runOnMainSync {
                    original.send(MotionEvent.ACTION_UP, 90f)
                    assertIdle(service)
                }
                assertTrue(waitUntil { snapshotOnMain(service).rotation == opposite })
                val after = snapshotOnMain(service)
                assertEquals(initial.screenW, after.screenW)
                assertEquals(initial.screenH, after.screenH)
            } finally {
                setUserRotation(initial.rotation)
            }
        }
    }

    @Test
    fun retiredWindowCannotFinishNewContactAndPreferenceAloneCannotInjectEarly() {
        Prefs(targetContext).apply {
            // Below Android 16 the preference must still execute on release; on Android 16+
            // opt-in live input stays off by default.
            realtimeTwoFinger = Build.VERSION.SDK_INT < LIVE_GESTURE_MIN_API
            setFeatureEnabled("gestures", true)
        }
        val service = enableAccessibilityService()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            // Record DOWN as it happens. A recorder publishing only on UP would miss a held injection.
            val actions = CopyOnWriteArrayList<Int>()
            scenario.onActivity { activity ->
                activity.findViewById<ViewGroup>(android.R.id.content).addView(object : View(activity) {
                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        actions += event.actionMasked
                        return true
                    }
                }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            assertTrue(waitForPadReady(service))
            lateinit var old: Contact
            instrumentation.runOnMainSync {
                old = begin(service, PadAction.TWO_FINGER_ZOOM)
                service.reload()
                assertIdle(service)
            }
            assertTrue(waitForPadReady(service))
            lateinit var fresh: Contact
            instrumentation.runOnMainSync {
                fresh = begin(service, PadAction.TWO_FINGER_ROTATE)
                service.performAction(PadAction.GESTURE_SHORTCUT, false)
                assertNotSame(old.pad, fresh.pad)
                old.send(MotionEvent.ACTION_MOVE, 180f)
                old.send(MotionEvent.ACTION_UP, 180f)
                old.send(MotionEvent.ACTION_CANCEL)
                assertTrue(service.snapshotOverlayStateForTest().padFingerDown)
                assertFalse(service.snapshotOverlayStateForTest().gestureBusy)
            }
            instrumentation.waitForIdleSync()
            assertTrue(waitUntil {
                var rotated = false
                instrumentation.runOnMainSync {
                    rotated = (service.twoFingerGuideForTest?.frame?.degrees ?: 0f) > 0f
                }
                rotated
            })
            assertTrue("Early target input $actions", actions.isEmpty())
            instrumentation.runOnMainSync { fresh.send(MotionEvent.ACTION_UP, 90f) }
            assertTrue("Missing final UP", waitUntil { actions.lastOrNull() == MotionEvent.ACTION_UP })
            assertTrue(waitUntil { !snapshotOnMain(service).gestureBusy })
            assertEquals(
                listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP),
                actions.filter { it != MotionEvent.ACTION_MOVE },
            )
            instrumentation.runOnMainSync {
                service.onInterrupt()
                assertIdle(service)
            }
        }
    }
}
