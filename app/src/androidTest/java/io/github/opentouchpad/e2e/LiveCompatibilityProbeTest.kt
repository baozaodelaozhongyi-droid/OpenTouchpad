package io.github.opentouchpad.e2e

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import io.github.opentouchpad.LIVE_GESTURE_MIN_API
import io.github.opentouchpad.PadAction
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Measure interruption separately from a missing input source or an inactive service. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = LIVE_GESTURE_MIN_API)
class LiveCompatibilityProbeTest : LiveTrialTestBase() {
    private var mode: PadAction? = null
    private val positions = CopyOnWriteArrayList<Float>()
    @Volatile private var longClicks = 0

    override fun recordTarget(event: MotionEvent) {
        if (event.actionMasked != MotionEvent.ACTION_MOVE) return
        if (event.pointerCount != (if (mode == null) 1 else 2)) return
        positions += when (mode) {
            PadAction.TWO_FINGER_ROTATE -> event.getY(1) - event.y
            PadAction.TWO_FINGER_ZOOM -> event.getX(1) - event.x
            PadAction.TWO_FINGER_ANCHOR -> event.getX(1)
            else -> event.rawX
        }
    }

    @Test fun rotate() = observe(PadAction.TWO_FINGER_ROTATE)
    @Test fun zoom() = observe(PadAction.TWO_FINGER_ZOOM)
    @Test fun pan() = observe(PadAction.TWO_FINGER_PAN)
    @Test fun anchor() = observe(PadAction.TWO_FINGER_ANCHOR)
    @Test fun swipe() = observe()
    @Test fun press() = observe(longPress = true)

    @Test fun stationary() = observe(longPress = true, stationary = true)

    private fun observe(action: PadAction? = null, longPress: Boolean = false, stationary: Boolean = false) {
        mode = action
        val bind: ((View) -> Unit)? = if (longPress) {
            { view -> view.setOnLongClickListener { longClicks++; true } }
        } else null
        trial(action, bind) { service ->
            if (action == PadAction.TWO_FINGER_ANCHOR) {
                // Leave the fixed contact at the original cursor, start the moving one to its right.
                instrumentation.runOnMainSync {
                    val state = service.snapshotOverlayStateForTest()
                    service.moveCursorForTest(state.screenW * 0.68f, state.screenH * 0.3f)
                }
            }
            val start = service.lastGestureDispatchNsForTest
            val down = if (action != null) listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN)
                else listOf(MotionEvent.ACTION_DOWN)
            val up = if (action != null) listOf(MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP)
                else listOf(MotionEvent.ACTION_UP)
            fun transitions() = actions.filter { it != MotionEvent.ACTION_MOVE }
            val followed = try {
                status(touchRequest(service))
                if (action == PadAction.TWO_FINGER_PAN || action == PadAction.TWO_FINGER_ANCHOR) {
                    assertTrue("No pad contact", waitUntil(5_000, 20) { snapshotOnMain(service).padFingerDown })
                    SystemClock.sleep(750)
                    status("move")
                }
                assertTrue("Service did not attempt live dispatch", waitUntil(8_000, 20) {
                    service.lastGestureDispatchNsForTest > start
                })
                if (action == null) {
                    waitUntil(2_000, 20) { if (longPress) longClicks > 0 else actions.isNotEmpty() }
                    if (!stationary) status("move")
                }
                // Keep the independent source moving for at least one complete reversal.
                SystemClock.sleep(1_600)
                val state = snapshotOnMain(service)
                val path = positions.toList()
                var high = path.firstOrNull() ?: 0f
                var low = high
                val reversed = path.any { x ->
                    high = maxOf(high, x)
                    low = minOf(low, x)
                    (high > path.first() + 10f && x < high - 10f) ||
                        (low < path.first() - 10f && x > low + 10f)
                }
                val label = action?.name ?: when {
                    stationary -> "stationary"
                    longPress -> "press"
                    else -> "swipe"
                }
                status("beforeLift mode=$label sourceDown=${state.padFingerDown} busy=${state.gestureBusy} " +
                    "actions=${transitions()} moves=${path.size} reversed=$reversed longClicks=$longClicks")
                state.padFingerDown && state.gestureBusy && transitions() == down &&
                    (stationary || reversed) && (!longPress || longClicks == 1)
            } finally {
                status("lift")
            }
            val idle = waitUntil(5_000, 30) {
                val state = snapshotOnMain(service)
                !state.padFingerDown && !state.gestureBusy
            }
            instrumentation.waitForIdleSync()
            val clean = idle && transitions() == down + up && (!longPress || longClicks == 1)
            status("afterLift idle=$idle actions=${transitions()} clean=$clean")
            status("result=" + if (followed && clean) "live-observed" else "live-not-demonstrated")
        }
    }
}
