package io.github.opentouchpad.e2e

import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.github.opentouchpad.BuildConfig
import io.github.opentouchpad.MainActivity
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.TouchpadService
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Drive the installed trial through the service, without calling dispatchGesture from the test. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 36)
class LiveTrialE2ETest : ServiceE2ETestBase() {
    private val actions = CopyOnWriteArrayList<Int>()
    private data class PairSample(val dx: Float, val dy: Float, val cx: Float, val cy: Float)
    private val pinch = CopyOnWriteArrayList<PairSample>()
    private fun status(message: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("dualProbe", message) })
    }

    private fun trial(action: PadAction, exercise: (TouchpadService) -> Unit) {
        assumeTrue(BuildConfig.LIVE_TRIAL && InstrumentationRegistry.getArguments().getString("virtualTouch") == "true")
        assertEquals("io.github.opentouchpad.trial", targetContext.packageName)
        val prefs = Prefs(targetContext)
        assertFalse(prefs.realtimeTwoFinger)
        assertEquals(4, prefs.buttons.count { it.isTwoFinger })
        prefs.realtimeTwoFinger = true
        val service = enableAccessibilityService()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.findViewById<ViewGroup>(android.R.id.content).addView(object : View(activity) {
                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        if (action == PadAction.TWO_FINGER_ZOOM && event.pointerCount == 2) {
                            pinch += PairSample(
                                event.getX(1) - event.x, event.getY(1) - event.y,
                                (event.getX(1) + event.x) / 2f, (event.getY(1) + event.y) / 2f,
                            )
                        }
                        actions.add(event.actionMasked)
                        return true
                    }
                }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            assertTrue(waitForPadReady(service))
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val state = service.snapshotOverlayStateForTest()
                service.moveCursorForTest(state.screenW * 0.5f, state.screenH * 0.3f)
                service.performAction(action, false)
            }
            exercise(service)
        }
    }

    @Test fun physicalDragMovesTargetBeforeLiftAndReleasesOnlyOnce() = trial(PadAction.TWO_FINGER_ROTATE) { service ->
        var request = ""
        instrumentation.runOnMainSync {
            val pad = requireNotNull(service.padAreaForTest())
            val loc = IntArray(2).also { pad.getLocationOnScreen(it) }
            request = "touch ${loc[0] + pad.width / 2} ${loc[1] + pad.height / 2} ${pad.width / 4}"
        }
        try {
            status(request)
            assertTrue("No live target movement: $actions", waitUntil(9_000, 25) {
                actions.count { it == MotionEvent.ACTION_MOVE } >= 2
            })
            assertTrue(snapshotOnMain(service).padFingerDown)
            assertFalse(actions.contains(MotionEvent.ACTION_UP))
            status("trial rotation sourceDown=true moves=${actions.count { it == MotionEvent.ACTION_MOVE }}")
        } finally {
            status("lift")
        }
        assertTrue("No clean lift", waitUntil(12_000) {
            val state = snapshotOnMain(service)
            actions.lastOrNull() == MotionEvent.ACTION_UP && !state.gestureBusy && !state.padFingerDown
        })
        assertEquals(listOf(0, 5, 6, 1), actions.filter { it != MotionEvent.ACTION_MOVE })
        status("result=trial-live-rotation-single-lift")
    }

    @Test fun fineMotionThenRestAndReversalKeepOneContact() = trial(PadAction.TWO_FINGER_ROTATE) { service ->
        val start = SystemClock.uptimeMillis()
        fun send(action: Int, dx: Float) = instrumentation.runOnMainSync {
            val pad = requireNotNull(service.padAreaForTest())
            val loc = IntArray(2).also { pad.getLocationOnScreen(it) }
            val x = loc[0] + pad.width * 0.5f + dx
            val y = loc[1] + pad.height * 0.5f
            dispatchScreenTouch(pad, loc, action, start, SystemClock.uptimeMillis(), x, y)
        }
        fun angle(): Float? {
            var value: Float? = null
            instrumentation.runOnMainSync { value = service.twoFingerGuideForTest?.frame?.degrees }
            return value
        }
        send(MotionEvent.ACTION_DOWN, 0f)
        send(MotionEvent.ACTION_MOVE, 50f)
        assertTrue("No initial rotation", waitUntil { actions.contains(MotionEvent.ACTION_MOVE) })
        // Wait for distinct preview frames so coalescing cannot hide the fine steps.
        for (step in 1..5) {
            val previous = requireNotNull(angle())
            send(MotionEvent.ACTION_MOVE, 50f + step * 0.005f)
            assertTrue("No preview after micro-move $step", waitUntil(2_000, 20) {
                angle()?.let { it > previous } == true
            })
        }
        SystemClock.sleep(6_500)
        val state = snapshotOnMain(service)
        assertTrue("Contact lost during rest: $actions", state.padFingerDown && state.gestureBusy)
        val before = actions.size
        send(MotionEvent.ACTION_MOVE, -40f)
        assertTrue("No reversal after rest", waitUntil {
            actions.drop(before).contains(MotionEvent.ACTION_MOVE)
        })
        assertEquals(listOf(0, 5), actions.filter { it != MotionEvent.ACTION_MOVE })
        send(MotionEvent.ACTION_UP, -40f)
        assertTrue(waitUntil { actions.lastOrNull() == MotionEvent.ACTION_UP && !snapshotOnMain(service).gestureBusy })
        assertEquals(listOf(0, 5, 6, 1), actions.filter { it != MotionEvent.ACTION_MOVE })
        status("trial microMoves=5 restMs=6500 resumed=true singleLift=true")
    }

    @Test fun diagonalPinchReversesOnTheSameLineBeforeLift() = trial(PadAction.TWO_FINGER_ZOOM) { service ->
        val start = SystemClock.uptimeMillis()
        fun send(action: Int, dx: Float, dy: Float) = instrumentation.runOnMainSync {
            val pad = requireNotNull(service.padAreaForTest())
            val loc = IntArray(2).also { pad.getLocationOnScreen(it) }
            dispatchScreenTouch(
                pad, loc, action, start, SystemClock.uptimeMillis(),
                loc[0] + pad.width * 0.5f + dx, loc[1] + pad.height * 0.5f + dy,
            )
        }
        send(MotionEvent.ACTION_DOWN, 0f, 0f)
        send(MotionEvent.ACTION_MOVE, 48f, 48f)
        assertTrue("No expansion: $pinch", waitUntil {
            pinch.size >= 2 && pinch.last().dx > pinch.first().dx + 10f
        })
        val initial = pinch.first()
        // Change the physical direction while reversing. The injected axis must not follow it.
        send(MotionEvent.ACTION_MOVE, -60f, -10f)
        assertTrue("No contraction: $pinch", waitUntil { pinch.last().dx < initial.dx - 10f })
        assertTrue(snapshotOnMain(service).padFingerDown)
        assertEquals(listOf(0, 5), actions.filter { it != MotionEvent.ACTION_MOVE })
        send(MotionEvent.ACTION_UP, -60f, -10f)
        assertTrue(waitUntil { actions.lastOrNull() == MotionEvent.ACTION_UP && !snapshotOnMain(service).gestureBusy })
        assertEquals(listOf(0, 5, 6, 1), actions.filter { it != MotionEvent.ACTION_MOVE })
        for (sample in pinch) {
            assertTrue("Lost 45-degree line: $sample", sample.dx > 0f && abs(sample.dx - sample.dy) <= 3f)
            assertEquals(initial.cx, sample.cx, 1.5f)
            assertEquals(initial.cy, sample.cy, 1.5f)
        }
        status("trial diagonalZoom=45 centerStable=true reversal=true samples=${pinch.size}")
    }

    @Test fun switchingOffDuringLiveZoomEndsBothPointersAndClearsMode() = trial(PadAction.TWO_FINGER_ZOOM) { service ->
        instrumentation.runOnMainSync {
            val pad = requireNotNull(service.padAreaForTest())
            val loc = IntArray(2).also { pad.getLocationOnScreen(it) }
            val x = loc[0] + pad.width * 0.4f
            val y = loc[1] + pad.height * 0.5f
            val start = SystemClock.uptimeMillis()
            dispatchScreenTouch(pad, loc, MotionEvent.ACTION_DOWN, start, start, x, y)
            dispatchScreenTouch(pad, loc, MotionEvent.ACTION_MOVE, start, SystemClock.uptimeMillis(), x + 80f, y)
        }
        assertTrue("No live pinch", waitUntil(8_000) { actions.contains(MotionEvent.ACTION_MOVE) })
        assertTrue(snapshotOnMain(service).padFingerDown)
        instrumentation.runOnMainSync { Prefs(targetContext).realtimeTwoFinger = false }
        assertTrue("No termination after opt-out", waitUntil(8_000) {
            val state = snapshotOnMain(service)
            state.activeMode == null && !state.gestureBusy && !state.padFingerDown &&
                actions.lastOrNull() == MotionEvent.ACTION_UP
        })
        assertEquals(listOf(0, 5, 6, 1), actions.filter { it != MotionEvent.ACTION_MOVE })
        status("trial zoom optOut=clean")
    }
}
