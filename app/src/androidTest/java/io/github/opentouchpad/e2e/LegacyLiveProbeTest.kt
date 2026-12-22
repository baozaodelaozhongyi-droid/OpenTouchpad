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
@SdkSuppress(maxSdkVersion = 35)
class LegacyLiveProbeTest : LiveTrialTestBase() {
    private val positions = CopyOnWriteArrayList<Float>()
    @Volatile private var longClicks = 0

    override fun recordTarget(event: MotionEvent) {
        // A rotation changes the vertical separation. A swipe changes screen X.
        if (event.actionMasked == MotionEvent.ACTION_MOVE) {
            positions += if (event.pointerCount == 2) event.getY(1) - event.y else event.rawX
        }
    }

    @Test fun rotate() = observe(rotation = true)
    @Test fun swipe() = observe()
    @Test fun press() = observe(longPress = true)

    private fun observe(rotation: Boolean = false, longPress: Boolean = false) {
        val action = if (rotation) PadAction.TWO_FINGER_ROTATE else null
        val bind: ((View) -> Unit)? = if (longPress) {
            { view -> view.setOnLongClickListener { longClicks++; true } }
        } else null
        trial(action, bind) { service ->
            assertTrue("Missing legacy debug override", LIVE_GESTURE_MIN_API == 26)
            val start = service.lastGestureDispatchNsForTest
            val down = if (rotation) listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN)
                else listOf(MotionEvent.ACTION_DOWN)
            val up = if (rotation) listOf(MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP)
                else listOf(MotionEvent.ACTION_UP)
            fun transitions() = actions.filter { it != MotionEvent.ACTION_MOVE }
            val followed = try {
                status(touchRequest(service))
                assertTrue("Service did not attempt live dispatch", waitUntil(8_000, 20) {
                    service.lastGestureDispatchNsForTest > start
                })
                if (!rotation) {
                    waitUntil(2_000, 20) { if (longPress) longClicks > 0 else actions.isNotEmpty() }
                    status("move")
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
                status("beforeLift sourceDown=${state.padFingerDown} busy=${state.gestureBusy} " +
                    "actions=${transitions()} moves=${path.size} reversed=$reversed longClicks=$longClicks")
                state.padFingerDown && state.gestureBusy && transitions() == down &&
                    reversed && (!longPress || longClicks == 1)
            } finally {
                status("lift")
            }
            val idle = waitUntil(5_000, 30) {
                val state = snapshotOnMain(service)
                !state.padFingerDown && !state.gestureBusy
            }
            instrumentation.waitForIdleSync()
            val clean = idle && transitions() == down + up
            status("afterLift idle=$idle actions=${transitions()} clean=$clean")
            status("result=" + if (followed && clean) "live-observed" else "live-not-demonstrated")
        }
    }
}
