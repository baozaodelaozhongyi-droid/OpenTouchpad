package io.github.opentouchpad.e2e

import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.github.opentouchpad.MainActivity
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.TouchpadService
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumentation-only experiment. The host drives the emulator's virtual touchscreen
 * independently of Android's accessibility injector. Never select a production backend here.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 36)
class TwoFingerStreamProbeTest : ServiceE2ETestBase() {
    private data class Sample(val action: Int, val ids: List<Int>, val span: Float)
    private val samples = CopyOnWriteArrayList<Sample>()

    private fun status(message: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("dualProbe", message) })
    }

    private fun dispatch(service: TouchpadService, strokes: List<StrokeDescription>): String {
        val gesture = GestureDescription.Builder().apply { strokes.forEach { addStroke(it) } }.build()
        val done = CountDownLatch(1)
        var result = "timeout"
        val accepted = service.dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                result = "completed"
                done.countDown()
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                result = "cancelled"
                done.countDown()
            }
        }, null)
        if (!accepted) return "rejected"
        assertTrue("Missing gesture callback", done.await(4, TimeUnit.SECONDS))
        return result
    }

    private fun angle(service: TouchpadService): Float? {
        var value: Float? = null
        instrumentation.runOnMainSync {
            if (service.snapshotOverlayStateForTest().padFingerDown) {
                value = service.twoFingerGuideForTest?.frame?.degrees
            }
        }
        return value
    }

    private fun exercise(service: TouchpadService, phase: String, concurrent: Boolean): Boolean {
        samples.clear()
        val state = snapshotOnMain(service)
        val center = state.screenW * 0.5f
        val y = state.screenH * 0.28f
        val halfSpan = state.screenW * 0.09f
        fun segment(sign: Int, expanding: Boolean) = Path().apply {
            val start = center + sign * halfSpan
            val end = center + sign * halfSpan * 1.7f
            moveTo(if (expanding) start else end, y)
            lineTo(if (expanding) end else start, y)
        }
        val signs = listOf(-1, 1)
        val first = signs.map { StrokeDescription(segment(it, true), 0, 175, true) }
        val initial = angle(service)
        val firstResult = dispatch(service, first)
        val middle = angle(service)
        val secondResult = if (firstResult == "completed") {
            dispatch(service, first.mapIndexed { i, stroke ->
                stroke.continueStroke(segment(signs[i], false), 0, 175, false)
            })
        } else "skipped"
        val last = angle(service)
        // Delivery to the Activity and the service callbacks are separate queues.
        waitUntil(timeoutMs = 650, stepMs = 20) {
            val action = samples.lastOrNull()?.action
            action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
        }
        instrumentation.waitForIdleSync()
        val trace = samples.toList()
        val transitions = trace.map { it.action }.filter { it != MotionEvent.ACTION_MOVE }
        val moves = trace.filter { it.action == MotionEvent.ACTION_MOVE }
        val ids = trace.firstOrNull { it.action == MotionEvent.ACTION_POINTER_DOWN }?.ids
        val uninterrupted = transitions == listOf(
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP,
        ) && ids?.distinct()?.size == 2 && moves.all { it.ids == ids }
        val followedPath = moves.any { it.span > 3f * halfSpan } &&
            (moves.lastOrNull()?.span ?: Float.MAX_VALUE) < 2.5f * halfSpan
        val sourceMoved = initial != null && middle != null && last != null && initial != middle && middle != last
        status("$phase callbacks=$firstResult/$secondResult actions=$transitions moves=${moves.size} " +
            "ids=$ids continuous=$uninterrupted path=$followedPath sourceAngles=$initial/$middle/$last")
        return firstResult == "completed" && secondResult == "completed" && uninterrupted && followedPath &&
            (!concurrent || sourceMoved)
    }

    @Test
    fun continuedContactsWithAndWithoutCompetingTouchscreenInput() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("virtualTouch") == "true")
        val service = enableAccessibilityService()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.findViewById<ViewGroup>(android.R.id.content).addView(object : View(activity) {
                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        val ids = (0 until event.pointerCount).map { event.getPointerId(it) }
                        val span = if (ids.size == 2) kotlin.math.abs(event.getX(1) - event.getX(0)) else 0f
                        samples.add(Sample(event.actionMasked, ids, span))
                        return true
                    }
                }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            assertTrue(waitForPadReady(service))
            instrumentation.waitForIdleSync()
            assertTrue("No valid two-contact control", exercise(service, "control", false))

            var command = ""
            instrumentation.runOnMainSync {
                val state = service.snapshotOverlayStateForTest()
                service.moveCursorForTest(state.screenW * 0.5f, state.screenH * 0.28f)
                service.performAction(PadAction.TWO_FINGER_ROTATE, false)
                val pad = requireNotNull(service.padAreaForTest())
                val loc = IntArray(2)
                pad.getLocationOnScreen(loc)
                command = "touch ${loc[0] + pad.width / 2} ${loc[1] + pad.height / 2} ${pad.width / 4}"
            }
            val coexist = try {
                status(command)
                assertTrue("No live input from the emulator touchscreen", waitUntil(8000, 30) {
                    (angle(service) ?: 0f) != 0f
                })
                exercise(service, "concurrent", true)
            } finally {
                // Disarm before the host lifts its finger to prevent a normal on-release gesture.
                instrumentation.runOnMainSync { service.onInterrupt() }
                status("lift")
            }
            SystemClock.sleep(300)
            assertNull(snapshotOnMain(service).activeMode)
            assertTrue("Injector did not recover", exercise(service, "recovery", false))
            status("result=" + if (coexist) "observed-on-emulator" else "coexistence-not-demonstrated")
        }
    }
}
