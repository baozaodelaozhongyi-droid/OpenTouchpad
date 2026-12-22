package io.github.opentouchpad.e2e

import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.github.opentouchpad.LIVE_GESTURE_MIN_API
import io.github.opentouchpad.MainActivity
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.TouchpadService
import io.github.opentouchpad.TwoFingerFrame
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
@SdkSuppress(minSdkVersion = LIVE_GESTURE_MIN_API)
class TwoFingerStreamProbeTest : ServiceE2ETestBase() {
    private data class Sample(
        val action: Int,
        val ids: List<Int>,
        val dx: Float,
        val dy: Float,
        val eventMs: Long,
        val receivedMs: Long,
        val historical: Boolean = false,
    ) {
        fun matches(frame: TwoFingerFrame): Boolean {
            val a = frame.first.last()
            val b = frame.second.last()
            return ids.size == 2 && kotlin.math.hypot(dx - (b.x - a.x), dy - (b.y - a.y)) <= 4f
        }
    }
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

    private fun preview(service: TouchpadService): TwoFingerFrame? {
        var value: TwoFingerFrame? = null
        instrumentation.runOnMainSync {
            if (service.snapshotOverlayStateForTest().padFingerDown) {
                value = service.twoFingerGuideForTest?.frame
            }
        }
        return value
    }

    /** Isolate platform rounding from app smoothing and competing physical input. */
    private fun probeSamePixelContinuation(service: TouchpadService) {
        val state = snapshotOnMain(service)
        val y = (state.screenH / 4).toFloat()
        val xs = listOf(state.screenW / 3f, 2 * state.screenW / 3f).map { it.toInt().toFloat() }
        val first = xs.map { x ->
            StrokeDescription(Path().apply { moveTo(x - 10f, y); lineTo(x, y) }, 0, 32, true)
        }
        val opened = dispatch(service, first)
        assertTrue("Failed to start rounding control: $opened", opened == "completed")
        val small = first.mapIndexed { i, stroke ->
            val path = Path().apply { moveTo(xs[i], y); lineTo(xs[i] + 0.125f, y) }
            stroke.continueStroke(path, 0, 32, true)
        }
        val result = dispatch(service, small)
        // Android 16 updates the continued stroke IDs even for an empty event list.
        val lift = dispatch(service, small.mapIndexed { i, stroke ->
            stroke.continueStroke(Path().apply { moveTo(xs[i] + 0.125f, y) }, 0, 1, false)
        })
        status("samePixel dx=0.125 callbacks=$opened/$result/$lift")
        delivered()
    }

    private fun control(service: TouchpadService, phase: String): Boolean {
        // Older injectors may defer CANCEL for an interrupted gesture until the
        // next dispatch. Only attribute it to a contact still open before DOWN.
        val previousOpen = phase == "recovery" && Build.VERSION.SDK_INT < 36 &&
            samples.lastOrNull()?.action in listOf(
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE,
            )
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
        val firstResult = dispatch(service, first)
        val secondResult = if (firstResult == "completed") {
            dispatch(service, first.mapIndexed { i, stroke ->
                stroke.continueStroke(segment(signs[i], false), 0, 175, false)
            })
        } else "skipped"
        val events = delivered()
        val trace = if (previousOpen && events.firstOrNull()?.action == MotionEvent.ACTION_CANCEL) {
            status("previousContact=cancelled-before-recovery-down")
            events.drop(1)
        } else events
        val moves = trace.filter { it.action == MotionEvent.ACTION_MOVE }
        val followedPath = moves.any { kotlin.math.abs(it.dx) > 3f * halfSpan } &&
            moves.lastOrNull()?.let { kotlin.math.abs(it.dx) < 2.5f * halfSpan } == true
        val continuous = continuous(trace)
        status("$phase callbacks=$firstResult/$secondResult continuous=$continuous path=$followedPath")
        return firstResult == "completed" && secondResult == "completed" && continuous && followedPath
    }

    private fun delivered(): List<Sample> {
        // Do not wait for the entire UI queue to idle while a virtual finger is moving.
        waitUntil(timeoutMs = 1000, stepMs = 20) {
            val action = samples.lastOrNull()?.action
            action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
        }
        return samples.toList()
    }

    private fun continuous(trace: List<Sample>): Boolean {
        val transitions = trace.map { it.action }.filter { it != MotionEvent.ACTION_MOVE }
        val moves = trace.filter { it.action == MotionEvent.ACTION_MOVE }
        val ids = trace.firstOrNull { it.action == MotionEvent.ACTION_POINTER_DOWN }?.ids
        status("target actions=$transitions moves=${moves.size} ids=$ids historical=${moves.count { it.historical }}")
        return transitions == listOf(
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP,
        ) && ids?.distinct()?.size == 2 && moves.isNotEmpty() && moves.all { it.ids == ids } &&
            trace.single { it.action == MotionEvent.ACTION_POINTER_UP }.ids == ids
    }

    /** Each pair continues from the exact endpoint acknowledged by the previous callback. */
    private fun followRotation(service: TouchpadService): Boolean {
        samples.clear()
        var from = requireNotNull(preview(service))
        val targets = mutableListOf<TwoFingerFrame>()
        val sentMs = mutableListOf<Long>()
        val callbacks = mutableListOf<String>()
        val elapsed = mutableListOf<Long>()
        var open: List<StrokeDescription>? = null
        fun segment(to: TwoFingerFrame, more: Boolean, duration: Long): List<StrokeDescription> {
            val starts = listOf(from.first.last(), from.second.last())
            val ends = listOf(to.first.last(), to.second.last())
            return starts.mapIndexed { i, start ->
                val path = Path().apply {
                    moveTo(start.x, start.y)
                    if (start != ends[i]) lineTo(ends[i].x, ends[i].y)
                }
                open?.get(i)?.continueStroke(path, 0, duration, more) ?: StrokeDescription(path, 0, duration, more)
            }
        }
        try {
            for (index in 1..6) {
                // Android can acknowledge a stationary continued stroke immediately.
                // Wait for a fresh preview before consuming another segment.
                var fresh: TwoFingerFrame? = null
                val updated = waitUntil(700, 15) {
                    fresh = preview(service)
                    val degrees = fresh?.degrees
                    degrees == null || kotlin.math.abs(degrees - requireNotNull(from.degrees)) >= 6f
                }
                if (!updated) break
                val next = fresh ?: break
                val more = index < 6
                val pair = segment(next, more, 64)
                val start = SystemClock.uptimeMillis()
                val result = dispatch(service, pair)
                elapsed += SystemClock.uptimeMillis() - start
                callbacks += result
                if (result != "completed") break
                open = if (more) pair else null
                from = next
                sentMs += start
                targets += next
                status("rotationSegment=$index")
            }
        } finally {
            if (open != null) status("cleanup=" + dispatch(service, segment(from, false, 1)))
        }
        val sourceStillDown = preview(service) != null
        val trace = delivered()
        val continuous = continuous(trace)
        // Match relative positions so activity insets cannot masquerade as tracking error.
        // Require different target angles in the same order on the receiving surface.
        fun matches(includeHistory: Boolean): Map<Int, Sample> {
            val hits = linkedMapOf<Int, Sample>()
            var cursor = 0
            for ((index, target) in targets.withIndex()) {
                val degrees = requireNotNull(target.degrees)
                if (hits.keys.any { kotlin.math.abs(degrees - requireNotNull(targets[it].degrees)) < 6f }) continue
                val hit = (cursor until trace.size).firstOrNull {
                    val sample = trace[it]
                    (includeHistory || !sample.historical) &&
                        sample.eventMs >= sentMs[index] && sample.receivedMs >= sentMs[index] &&
                        sample.matches(target)
                } ?: continue
                cursor = hit + 1
                hits[index] = trace[hit]
            }
            return hits
        }
        val hits = matches(includeHistory = true)
        val matchedAngles = hits.keys.map { targets[it].degrees }
        val deliveryMs = hits.map { (index, sample) -> sample.receivedMs - sentMs[index] }
        status("tracking currentOnly=${matches(includeHistory = false).size} " +
            "withHistory=${hits.size} segments=${hits.keys.map { it + 1 }} " +
            "vectors=${hits.values.map { it.dx to it.dy }}")
        status("live callbacks=$callbacks callbackMs=$elapsed sourceDown=$sourceStillDown " +
            "angles=${targets.map { it.degrees }} matched=${matchedAngles.size} continuous=$continuous " +
            "matchedAngles=$matchedAngles deliveryMs=$deliveryMs")
        return sourceStillDown && targets.size == 6 && matchedAngles.size >= 3 && continuous
    }

    @Test
    fun continuedContactsWithAndWithoutCompetingTouchscreenInput() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("virtualTouch") == "true")
        val service = enableAccessibilityService()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.findViewById<ViewGroup>(android.R.id.content).addView(object : View(activity) {
                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        val receivedMs = SystemClock.uptimeMillis()
                        val ids = (0 until event.pointerCount).map { event.getPointerId(it) }
                        // A busy display can deliver several moves in one MotionEvent.
                        // Preserve sample time for ordering and receipt time for latency.
                        if (event.actionMasked == MotionEvent.ACTION_MOVE && ids.size == 2) {
                            for (h in 0 until event.historySize) {
                                samples.add(Sample(
                                    event.actionMasked, ids,
                                    event.getHistoricalX(1, h) - event.getHistoricalX(0, h),
                                    event.getHistoricalY(1, h) - event.getHistoricalY(0, h),
                                    event.getHistoricalEventTime(h), receivedMs, historical = true,
                                ))
                            }
                        }
                        val dx = if (ids.size == 2) event.getX(1) - event.getX(0) else 0f
                        val dy = if (ids.size == 2) event.getY(1) - event.getY(0) else 0f
                        samples.add(Sample(event.actionMasked, ids, dx, dy, event.eventTime, receivedMs))
                        return true
                    }
                }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            assertTrue(waitForPadReady(service))
            instrumentation.waitForIdleSync()
            if (Build.VERSION.SDK_INT >= 36) probeSamePixelContinuation(service)
            assertTrue("No valid two-contact control", control(service, "control"))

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
                    (preview(service)?.degrees ?: 0f) != 0f
                })
                followRotation(service)
            } finally {
                // Disarm before the host lifts its finger to prevent a normal on-release gesture.
                instrumentation.runOnMainSync { service.onInterrupt() }
                status("lift")
            }
            SystemClock.sleep(300)
            assertNull(snapshotOnMain(service).activeMode)
            assertTrue("Injector did not recover", control(service, "recovery"))
            status("result=" + if (coexist) "observed-on-emulator" else "coexistence-not-demonstrated")
        }
    }
}
