package io.github.opentouchpad.service

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class LiveStrokeLatencyTest {
    @Test fun endpointTimingAndContinuationPacingAreIndependent() {
        for (hz in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, 30f, 59.94f, 60f, 90f, 120f, 240f)) {
            assertEquals(1L, liveMotionDurationMs(hz))
        }
        assertEquals(4L, liveMotionDurationMs(Float.NaN, legacy = true))
        assertEquals(4L, liveMotionDurationMs(60f, legacy = true))
        assertEquals(3L, liveMotionDurationMs(90f, legacy = true))
        assertEquals(2L, liveMotionDurationMs(120f, legacy = true))
        assertEquals(null, liveContinuationDelayMs(3, false, legacy = true))
        assertEquals(0L, liveContinuationDelayMs(4, false, legacy = true))
        assertEquals(3L, liveContinuationDelayMs(0, false))
        assertEquals(1L, liveContinuationDelayMs(2, false))
        assertEquals(0L, liveContinuationDelayMs(3, false))
        assertEquals(0L, liveContinuationDelayMs(0, true))
    }

    private class Timeline : GestureDispatchScheduler {
        var now = 0
        var wakeAt = -1
        var wake: Runnable? = null
        override fun post(r: Runnable) = error("unexpected post")
        override fun postDelayed(r: Runnable, delayMs: Long) {
            if (delayMs >= 6_000) return
            check(wake == null && delayMs in 1L..3L)
            wakeAt = now + delayMs.toInt()
            wake = r
        }
        override fun removeCallbacks(r: Runnable) {
            if (r === wake) wake = null
        }
        fun tick() {
            if (wakeAt == now) wake?.also { wake = null }?.run()
        }
    }

    @Test fun lastReportWakesOnceAndEarlierAckLiftOrCancellationRemovesTheWakeup() {
        for (exit in listOf("wake", "ack", "lift", "cancel", "return", "new")) {
            val clock = Timeline()
            val targets = mutableListOf<Int>()
            val acks = mutableListOf<(Boolean) -> Unit>()
            val sink = object : LiveStrokeSink<Int> {
                private var sentAt = 0
                override fun continuationDelayMs(lift: Boolean) =
                    liveContinuationDelayMs((clock.now - sentAt).toLong(), lift)
                override fun send(from: Int, to: Int, lift: Boolean, done: (Boolean) -> Unit): Boolean {
                    targets += to
                    acks += done
                    sentAt = clock.now
                    return true
                }
                override fun stop() = Unit
            }
            val stream = LiveStrokeStream(clock, sink, { true }, {}, { error(it.name) })
            stream.begin(0)
            clock.now = 1
            stream.move(20)
            val wake = requireNotNull(clock.wake)
            clock.now = 2
            stream.move(-7)
            assertTrue(wake === clock.wake)
            assertEquals(3, clock.wakeAt)
            when (exit) {
                "ack" -> acks.first()(true)
                "lift" -> assertTrue(stream.finish(99))
                "cancel" -> stream.cancel()
                "new" -> stream.begin(42)
                "return" -> stream.move(0)
            }
            if (exit != "wake") assertEquals(null, clock.wake)
            clock.now = 3
            clock.tick()
            wake.run()
            val expected = when (exit) {
                "lift" -> listOf(0, 99)
                "new" -> listOf(0, 42)
                "cancel", "return" -> listOf(0)
                else -> listOf(0, -7)
            }
            assertEquals(exit, expected, targets)
            stream.cancel()
        }
    }

    private data class Segment(val at: Int, val to: Int, val done: (Boolean) -> Unit)
    private data class Result(val errorSum: Int, val drainMs: Int)

    // Model ordered delivery separately from delayed completion callbacks.
    // A continued stroke starts at the previous scheduled endpoint at the earliest.
    private fun follow(segmentMs: Int, callbackMs: Int, reportMs: Int, legacy: Boolean): Result {
        val clock = Timeline()
        var displayed = 0
        var sentAt = 0
        val outstanding = ArrayDeque<Segment>()
        var lifts = 0
        val sink = object : LiveStrokeSink<Int> {
            override val maxPendingMoves = if (legacy) 2 else LIVE_MOVE_LIMIT
            override fun continuationDelayMs(lift: Boolean) =
                liveContinuationDelayMs((clock.now - sentAt).toLong(), lift, legacy)

            override fun send(from: Int, to: Int, lift: Boolean, done: (Boolean) -> Unit): Boolean {
                assertEquals(0, lifts)
                assertEquals(outstanding.lastOrNull()?.to ?: displayed, from)
                assertTrue(outstanding.size < maxPendingMoves || (lift && outstanding.size == maxPendingMoves))
                if (lift) lifts++
                val start = maxOf(clock.now, outstanding.lastOrNull()?.at ?: clock.now)
                sentAt = clock.now
                outstanding.addLast(Segment(start + if (from == to) 1 else segmentMs, to, done))
                return true
            }
            override fun stop() = Unit
        }
        val stream = LiveStrokeStream(clock, sink, { true }, {}, { error(it.name) })
        stream.begin(0)
        var errorSum = 0
        var requested = 0
        val end = 988
        for (t in 0..end + 200) {
            clock.now = t
            for (segment in outstanding) if (t == segment.at) displayed = segment.to
            if (outstanding.isNotEmpty() && t == outstanding.first().at + callbackMs) {
                outstanding.removeFirst().done(true)
            }
            clock.tick()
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
        return Result(errorSum, clock.now - end)
    }

    @Test fun fastReversalsTrackMoreCloselyAndFinishSoonerUnderCallbackLoad() {
        for (hz in listOf(60f, 90f, 120f)) {
            for (report in listOf(1, 2, 3, 4, 8, 16)) for (callback in listOf(1, 5, 12, 30)) {
                val oldMs = liveMotionDurationMs(hz, legacy = true).toInt()
                val newMs = liveMotionDurationMs(hz).toInt()
                val baseline = follow(oldMs, callback, report, legacy = true)
                val result = follow(newMs, callback, report, legacy = false)
                val trace = "hz=$hz report=$report callback=$callback new=$result old=$baseline"
                assertTrue(trace, result.errorSum < baseline.errorSum)
                assertTrue(trace, result.drainMs <= baseline.drainMs)
            }
        }
    }
}
