package io.github.opentouchpad

import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PathMeasure
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.opentouchpad.service.AndroidLiveStrokeSink
import io.github.opentouchpad.service.FingerPair
import io.github.opentouchpad.service.LiveStrokeHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise Android path construction on the device matrix without injecting into another window. */
@RunWith(AndroidJUnit4::class)
class AndroidLiveStrokeSinkTest : LiveStrokeHost {
    private data class Request(
        val gesture: GestureDescription,
        val callback: GestureResultCallback,
        val handler: Handler?,
    ) {
        fun complete() = callback.onCompleted(gesture)
        fun cancel() = callback.onCancelled(gesture)
    }

    override val panel: View? = null
    override var legacyLiveTimingForTest = false
    private val main = Handler(Looper.getMainLooper())
    private val requests = mutableListOf<Request>()
    private val results = mutableListOf<Boolean>()
    private var accept = true

    override fun dispatchAccessibilityGesture(
        gesture: GestureDescription,
        callback: GestureResultCallback,
        handler: Handler?,
    ): Boolean {
        requests += Request(gesture, callback, handler)
        return accept
    }

    private fun assertStroke(
        request: Request, index: Int, from: TrailPoint, to: TrailPoint, duration: Long, continuing: Boolean,
    ) {
        val stroke = request.gesture.getStroke(index)
        assertEquals(0L, stroke.startTime)
        assertEquals(duration, stroke.duration)
        assertEquals(continuing, stroke.willContinue())
        val path = Path(stroke.path)
        val stationary = from == to
        if (stationary) {
            assertEquals(0f, PathMeasure(path, false).length, 0f)
            // Give a moveTo-only path a measurable first point on older SDKs.
            path.lineTo(-1f, -1f)
        }
        val measure = PathMeasure(path, false)
        val point = FloatArray(2)
        assertTrue(measure.getPosTan(0f, point, null))
        assertEquals(from.x, point[0], 0.01f)
        assertEquals(from.y, point[1], 0.01f)
        if (stationary) return
        assertTrue(measure.getPosTan(measure.length, point, null))
        assertEquals(to.x, point[0], 0.01f)
        assertEquals(to.y, point[1], 0.01f)
    }

    @Test fun pendingReversalAndLiftKeepBothPointersOnTheirOwnPaths() {
        val sink = AndroidLiveStrokeSink<FingerPair>(this, main, 2) { p, i -> if (i == 0) p.a else p.b }
        val a = TrailPoint(100f, 200f)
        val start = FingerPair(a, TrailPoint(200f, 400f))
        val turn = FingerPair(a, TrailPoint(350f, 600f))
        val end = FingerPair(a, TrailPoint(150f, 300f))
        assertTrue(sink.send(start, turn, false) { results += it })
        assertTrue(sink.send(turn, end, false) { results += it })
        assertTrue(sink.canContinueEarly(lift = true))
        assertTrue(sink.send(end, end, true) { results += it })
        sink.stop()
        assertEquals(3, requests.size)
        for ((i, request) in requests.withIndex()) {
            assertNull(request.handler)
            assertEquals(2, request.gesture.strokeCount)
            assertStroke(request, 0, a, a, if (i == 2) 1L else 4L, i != 2)
        }
        assertStroke(requests[0], 1, start.b, turn.b, 4, true)
        assertStroke(requests[1], 1, turn.b, end.b, 4, true)
        assertStroke(requests[2], 1, end.b, end.b, 1, false)
        requests.forEach { it.complete() }
        assertEquals(listOf(true, true, true), results)
    }

    @Test fun rejectedMoveCleansUpAtLastAcceptedPixelAndLateCancellationCannotCloseANewPress() {
        val sink = AndroidLiveStrokeSink<TrailPoint>(this, main, 1) { p, _ -> p }
        val start = TrailPoint(50f, 100f)
        val tip = TrailPoint(80f, 150f)
        legacyLiveTimingForTest = true
        assertTrue(sink.send(start, start, false) { results += it })
        assertFalse(sink.canContinueEarly(lift = true))
        assertStroke(requests[0], 0, start, start, 1, true)
        requests[0].complete()
        assertTrue(sink.send(start, tip, false) { results += it })
        assertSame(main, requests[1].handler)
        assertStroke(requests[1], 0, start, tip, 8, true)
        accept = false
        assertFalse(sink.send(tip, start, false) { results += it })
        accept = true
        sink.stop()
        sink.stop()
        assertEquals(4, requests.size)
        assertStroke(requests[3], 0, tip, tip, 1, false)
        legacyLiveTimingForTest = false
        assertTrue(sink.send(tip, start, false) { results += it })
        requests[1].cancel()
        sink.stop()
        assertStroke(requests[5], 0, start, start, 1, false)
        assertTrue(sink.send(start, tip, false) { results += it })
        requests.last().cancel()
        sink.stop()
        assertEquals(7, requests.size)
        assertEquals(listOf(true, false, false), results)
    }
}
