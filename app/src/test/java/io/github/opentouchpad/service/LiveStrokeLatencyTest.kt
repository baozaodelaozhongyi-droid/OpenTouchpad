package io.github.opentouchpad.service

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class LiveStrokeLatencyTest {
    @Test fun timingsFollowThePanelAndBoundInvalidOrExtremeRates() {
        for (hz in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, 30f, 59.94f, 60f)) {
            assertEquals(4L, liveMotionDurationMs(hz))
            assertEquals(8L, liveMotionDurationMs(hz, legacy = true))
        }
        assertEquals(3L, liveMotionDurationMs(90f))
        assertEquals(6L, liveMotionDurationMs(90f, legacy = true))
        for (hz in listOf(120f, 144f, 240f)) {
            assertEquals(2L, liveMotionDurationMs(hz))
            assertEquals(4L, liveMotionDurationMs(hz, legacy = true))
        }
        assertFalse(canChainLiveStroke(3, false))
        assertTrue(canChainLiveStroke(4, false))
        assertTrue(canChainLiveStroke(0, true))
    }

    private data class Segment(val at: Int, val to: Int, val done: (Boolean) -> Unit)
    private data class Result(val errorSum: Int, val drainMs: Int)

    // Model ordered delivery separately from delayed completion callbacks.
    // A continued stroke starts at the previous scheduled endpoint at the earliest.
    private fun follow(segmentMs: Int, callbackMs: Int, reportMs: Int, pipeline: Boolean): Result {
        var now = 0
        var displayed = 0
        var sentAt = 0
        val outstanding = ArrayDeque<Segment>()
        var lifts = 0
        val sink = object : LiveStrokeSink<Int> {
            override fun canContinueEarly(lift: Boolean) =
                pipeline && canChainLiveStroke((now - sentAt).toLong(), lift)

            override fun send(from: Int, to: Int, lift: Boolean, done: (Boolean) -> Unit): Boolean {
                assertEquals(0, lifts)
                assertEquals(outstanding.lastOrNull()?.to ?: displayed, from)
                if (!pipeline) assertTrue(outstanding.isEmpty())
                assertTrue(outstanding.size < (if (lift) 3 else 2))
                if (lift) lifts++
                val start = maxOf(now, outstanding.lastOrNull()?.at ?: now)
                sentAt = now
                outstanding.addLast(Segment(start + if (from == to) 1 else segmentMs, to, done))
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
            for (segment in outstanding) if (t == segment.at) displayed = segment.to
            if (outstanding.isNotEmpty() && t == outstanding.first().at + callbackMs) {
                outstanding.removeFirst().done(true)
            }
            if (t <= end) {
                if (t % reportMs == 0 || t == end) {
                    requested = 160 - abs(t % 320 - 160)
                    if (t == end) assertTrue(stream.finish(requested)) else stream.move(requested)
                }
                errorSum += abs(displayed - requested)
            }
            if (t >= end && !stream.busy) break
        }
        assertFalse(stream.busy)
        assertTrue(outstanding.isEmpty())
        assertEquals(1, lifts)
        assertEquals(requested, displayed)
        return Result(errorSum, now - end)
    }

    @Test fun fastReversalsTrackMoreCloselyAndFinishSoonerUnderCallbackLoad() {
        for (hz in listOf(60f, 90f, 120f)) {
            for (report in listOf(4, 8, 16)) for (callback in listOf(1, 5, 12, 30)) {
                val oldMs = liveMotionDurationMs(hz, legacy = true).toInt()
                val newMs = liveMotionDurationMs(hz).toInt()
                val baseline = follow(oldMs, callback, report, pipeline = false)
                val result = follow(newMs, callback, report, pipeline = true)
                val trace = "hz=$hz report=$report callback=$callback new=$result old=$baseline"
                assertTrue(trace, result.errorSum < baseline.errorSum)
                assertTrue(trace, result.drainMs <= baseline.drainMs)
                // Isolate the effect of accepting a second segment at the same duration.
                val serial = follow(newMs, callback, report, pipeline = false)
                assertTrue(trace, result.errorSum <= serial.errorSum)
                if (callback >= report) assertTrue(trace, result.errorSum < serial.errorSum)
            }
        }
    }
}
