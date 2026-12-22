package io.github.opentouchpad.e2e

import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.Prefs
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Drive the installed trial through the service, without calling dispatchGesture from the test. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 36)
class LiveTrialE2ETest : LiveTrialTestBase() {
    private data class PairSample(val dx: Float, val dy: Float, val cx: Float, val cy: Float)
    private val pinch = CopyOnWriteArrayList<PairSample>()
    override fun recordTarget(event: MotionEvent) {
        if (event.pointerCount == 2) {
            pinch += PairSample(
                event.getX(1) - event.x, event.getY(1) - event.y,
                (event.getX(1) + event.x) / 2f, (event.getY(1) + event.y) / 2f,
            )
        }
    }

    @Test fun physicalDragMovesTargetBeforeLiftAndReleasesOnlyOnce() = trial(PadAction.TWO_FINGER_ROTATE) { service ->
        val request = touchRequest(service)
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
        fun angle(): Float? {
            var value: Float? = null
            instrumentation.runOnMainSync { value = service.twoFingerGuideForTest?.frame?.degrees }
            return value
        }
        val contact = press(service)
        contact.send(MotionEvent.ACTION_MOVE, 50f)
        assertTrue("No initial rotation", waitUntil { actions.contains(MotionEvent.ACTION_MOVE) && angle() != null })
        // Wait for distinct preview frames so coalescing cannot hide the fine steps.
        for (step in 1..5) {
            val previous = requireNotNull(angle())
            contact.send(MotionEvent.ACTION_MOVE, 50f + step * 0.005f)
            assertTrue("No preview after micro-move $step", waitUntil(2_000, 20) {
                angle()?.let { it > previous } == true
            })
        }
        SystemClock.sleep(6_500)
        val state = snapshotOnMain(service)
        assertTrue("Contact lost during rest: $actions", state.padFingerDown && state.gestureBusy)
        val before = actions.size
        contact.send(MotionEvent.ACTION_MOVE, -40f)
        assertTrue("No reversal after rest", waitUntil {
            actions.drop(before).contains(MotionEvent.ACTION_MOVE)
        })
        assertEquals(listOf(0, 5), actions.filter { it != MotionEvent.ACTION_MOVE })
        contact.send(MotionEvent.ACTION_UP, -40f)
        assertTrue(waitUntil { actions.lastOrNull() == MotionEvent.ACTION_UP && !snapshotOnMain(service).gestureBusy })
        assertEquals(listOf(0, 5, 6, 1), actions.filter { it != MotionEvent.ACTION_MOVE })
        status("trial microMoves=5 restMs=6500 resumed=true singleLift=true")
    }

    @Test fun diagonalPinchReversesOnTheSameLineBeforeLift() = trial(PadAction.TWO_FINGER_ZOOM) { service ->
        val contact = press(service, 48f, 48f)
        assertTrue("No expansion: $pinch", waitUntil {
            pinch.size >= 2 && pinch.last().dx > pinch.first().dx + 10f
        })
        val initial = pinch.first()
        // Change the physical direction while reversing. The injected axis must not follow it.
        contact.send(MotionEvent.ACTION_MOVE, -60f, -10f)
        assertTrue("No contraction: $pinch", waitUntil { pinch.last().dx < initial.dx - 10f })
        assertTrue(snapshotOnMain(service).padFingerDown)
        assertEquals(listOf(0, 5), actions.filter { it != MotionEvent.ACTION_MOVE })
        contact.send(MotionEvent.ACTION_UP, -60f, -10f)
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
        // A deliberate hold should only reposition the center. The next
        // contact must be able to pinch immediately without a stale preview.
        val start = snapshotOnMain(service).cursorX
        val hold = press(service)
        SystemClock.sleep(Prefs(targetContext).twoFingerLongPressMs + 100L)
        hold.send(MotionEvent.ACTION_MOVE, 50f)
        assertTrue("Held zoom did not move center", snapshotOnMain(service).cursorX > start + 5f)
        hold.send(MotionEvent.ACTION_UP, 50f)
        assertTrue(actions.isEmpty())
        status("trial heldZoomReposition=true noInjectedTap=true")
        press(service, 80f)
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
