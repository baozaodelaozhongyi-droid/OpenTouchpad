package io.github.opentouchpad.service

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class LiveStrokeLatencyTest {
    @Test fun timingsFollowThePanelAndBoundInvalidOrExtremeRates() {
        for (hz in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, 30f, 59.94f, 60f)) {
            assertEquals(8L, liveMotionDurationMs(hz))
        }
        assertEquals(6L, liveMotionDurationMs(90f))
        for (hz in listOf(120f, 144f, 240f)) assertEquals(4L, liveMotionDurationMs(hz))
    }

    // A deterministic model, not a device measurement. Report a new point
    // every 4 ms. Track position error during the drag and time to drain UP.
    private fun follow(segmentMs: Long, callbackMs: Int): Pair<Int, Int> {
        var now = 0
        var displayed = 0
        var displayAt = -1
        var destination = 0
        var completion: ((Boolean) -> Unit)? = null
        var lifts = 0
        val sink = object : LiveStrokeSink<Int> {
            override fun send(from: Int, to: Int, lift: Boolean, done: (Boolean) -> Unit): Boolean {
                assertTrue(completion == null)
                assertEquals(displayed, from)
                if (lift) lifts++
                destination = to
                displayAt = now + if (from == to) 1 else segmentMs.toInt()
                completion = done
                return true
            }
            override fun stop() = Unit
        }
        val scheduler = object : GestureDispatchScheduler {
            override fun post(r: Runnable) = error("unexpected post")
            override fun postDelayed(r: Runnable, delayMs: Long) { check(delayMs >= 6_000) }
            override fun removeCallbacks(r: Runnable) = Unit
        }
        val stream = LiveStrokeStream(scheduler, sink, { true }, {}, { error(it.name) })
        stream.begin(0)
        var errorSum = 0
        var requested = 0
        val end = 988
        for (t in 0..end + 200) {
            now = t
            if (t == displayAt) displayed = destination
            if (displayAt >= 0 && t == displayAt + callbackMs) {
                val callback = requireNotNull(completion)
                completion = null
                callback(true)
            }
            if (t <= end) {
                if (t % 4 == 0) {
                    requested = 160 - abs(t % 320 - 160)
                    if (t == end) assertTrue(stream.finish(requested)) else stream.move(requested)
                }
                errorSum += abs(displayed - requested)
            }
            if (t >= end && !stream.busy) break
        }
        assertFalse(stream.busy)
        assertEquals(1, lifts)
        assertEquals(requested, displayed)
        return errorSum to now - end
    }

    @Test fun fastReversalsTrackMoreCloselyAndFinishSoonerUnderCallbackLoad() {
        for (callback in listOf(1, 5, 12)) {
            val baseline = follow(32, callback)
            for (hz in listOf(60f, 90f, 120f)) {
                val result = follow(liveMotionDurationMs(hz), callback)
                assertTrue("hz=$hz callback=$callback error=$result baseline=$baseline", result.first < baseline.first)
                assertTrue("hz=$hz callback=$callback drain=$result baseline=$baseline", result.second < baseline.second)
            }
        }
    }
}
