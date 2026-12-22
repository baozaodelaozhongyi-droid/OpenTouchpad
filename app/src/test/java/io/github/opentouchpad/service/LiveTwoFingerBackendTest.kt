package io.github.opentouchpad.service

import io.github.opentouchpad.FingerPair
import io.github.opentouchpad.TrailPoint
import io.github.opentouchpad.TwoFingerBackend
import io.github.opentouchpad.TwoFingerFrame
import io.github.opentouchpad.TwoFingerPlan
import io.github.opentouchpad.TwoFingerState
import io.github.opentouchpad.pixel
import org.junit.Assert.*
import org.junit.Test

internal class LiveTwoFingerBackendTest {
    private data class Part(val from: FingerPair, val to: FingerPair, val lift: Boolean, val done: (Boolean) -> Unit)
    private class Frames : OverlayFrameScheduler {
        var pending: Runnable? = null
        override fun postFrame(callback: Runnable) {
            check(pending == null)
            pending = callback
        }
        override fun removeFrame(callback: Runnable) { if (pending === callback) pending = null }
        fun draw() = requireNotNull(pending).also { pending = null }.run()
    }

    private class Rig(val mode: TwoFingerState, frames: OverlayFrameScheduler? = null) :
        LiveStrokeSink<FingerPair>, GestureDispatchScheduler, TwoFingerBackend {
        var allowed = true
        var accepted = true
        var pipeline = false
        override var maxPendingMoves = LIVE_MOVE_LIMIT
        override fun continuationDelayMs(pending: Long, lift: Boolean) = if (pipeline) 0L else null
        var timeout: Runnable? = null
        var delay = 0L
        var stops = 0
        val failures = mutableListOf<LiveGestureFailure>()
        var released = 0
        var releasePlan: TwoFingerPlan? = null
        var frame: TwoFingerFrame? = null
        val parts = mutableListOf<Part>()
        val live = LiveTwoFingerBackend(this, this, this, { allowed }, {}, { failures += it })
        val session = TwoFingerSession(1080, 2400, 2f, live, mode, 540f, 600f, frames)
        fun begin() = session.begin(540f, 600f, HotPrefsCache())
        fun move(dx: Float, held: Boolean = false) = session.move(dx, 0f, 540f + dx, 600f, held)
        fun up(moved: Boolean = true) = session.finish(moved, !mode.adjusting && moved, 0f, 0f, 500, 0, 240L)
        override fun preview(frame: TwoFingerFrame) { this.frame = frame }
        override fun clear() { frame = null }
        override fun release(plan: TwoFingerPlan) {
            releasePlan = plan
            released++
        }
        override fun post(r: Runnable) = error("Unexpected post")
        override fun postDelayed(r: Runnable, delayMs: Long) {
            check(timeout == null)
            timeout = r
            delay = delayMs
        }
        override fun removeCallbacks(r: Runnable) { if (timeout === r) timeout = null }
        override fun send(from: FingerPair, to: FingerPair, lift: Boolean, done: (Boolean) -> Unit): Boolean {
            parts += Part(from, to, lift, done)
            return accepted
        }
        override fun stop() { stops++ }
    }

    @Test fun liveZoomAndRotationNeverAttachTheGuideDuringDown() {
        for (mode in listOf(TwoFingerState.ZOOM, TwoFingerState.ROTATE)) {
            val frames = Frames()
            with(Rig(mode, frames)) {
                begin()
                assertNull(frame)
                assertTrue(parts.isEmpty())
                frames.draw()
                assertNotNull(frame)
                assertTrue(parts.isEmpty())
                session.cancelContact()
                begin()
                val stale = requireNotNull(frames.pending)
                session.cancelContact()
                stale.run()
                assertNull(frame)
                assertNull(frames.pending)
                assertTrue(parts.isEmpty())
            }
        }
    }

    @Test fun liveUpdatesPrecedeThePreviewEvenWhenTheDisplaySkipsFrames() {
        for (mode in TwoFingerState.entries) {
            val frames = Frames()
            with(Rig(mode, frames)) {
                begin()
                if (!mode.adjusting) {
                    move(48f)
                    session.hold()
                }
                assertTrue(parts.isEmpty())
                val initial = frame
                move(85f, held = !mode.adjusting)
                val first = parts.single()
                assertSame(initial, frame)
                move(100f, held = !mode.adjusting)
                move(-95f, held = !mode.adjusting)
                first.done(true)
                assertEquals(2, parts.size)
                val reversed = parts.last()
                assertEquals(first.to, reversed.from)
                reversed.done(true)
                assertSame(initial, frame)
                frames.draw()
                val visible = requireNotNull(frame)
                assertEquals(visible.first.last().pixel(), reversed.to.a)
                assertEquals(visible.second.last().pixel(), reversed.to.b)
                if (mode == TwoFingerState.ROTATE) assertTrue(visible.first.size > 2)
                assertEquals(2, parts.size)
                move(20f, held = !mode.adjusting)
                val stale = requireNotNull(frames.pending)
                up()
                assertNull(frames.pending)
                stale.run()
                parts.last().done(true)
                assertTrue(parts.last().lift)
                parts.last().done(true)
                assertFalse(live.busy)
                assertEquals(4, parts.size)
                assertEquals(0, released)
            }
        }
    }

    @Test fun releaseOnlyDeltaNeverStartsALivePair() {
        with(Rig(TwoFingerState.ROTATE, Frames())) {
            begin()
            session.move(100f, 0f, 540f, 600f, held = false, release = true)
            up()
            assertTrue(parts.isEmpty())
            assertEquals(1, released)
        }
    }

    @Test fun delayedCallbacksKeepThreeMovesAndTheNewestReversalThenLiftImmediately() {
        for (mode in TwoFingerState.entries) with(Rig(mode, Frames())) {
            pipeline = true
            begin()
            val held = !mode.adjusting
            if (held) {
                move(15f) // Separate the moving finger from the fixed anchor.
                session.hold()
            }
            move(30f, held)
            move(55f, held)
            assertFalse(live.needsReleasePath)
            move(60f, held)
            val (first, second, third) = parts
            assertEquals(first.to, second.from)
            assertEquals(second.to, third.from)
            move(70f, held)
            move(-40f, held)
            assertEquals(3, parts.size)
            first.done(true)
            val reversed = parts[3]
            assertEquals(third.to, reversed.from)
            assertTrue(reversed.to.b.x < second.to.b.x || reversed.to.b.y < second.to.b.y)
            first.done(false)
            move(-70f, held)
            session.move(-90f, 0f, 450f, 600f, held, release = true)
            up()
            val lift = parts[4]
            assertEquals(reversed.to, lift.from)
            assertNotEquals(lift.from, lift.to)
            assertTrue(lift.lift)
            third.done(true)
            second.done(false)
            reversed.done(true)
            assertTrue(live.busy)
            assertEquals(6_000L, delay)
            lift.done(true)
            assertEquals(5, parts.size)
            assertFalse(live.busy)
            assertNull(timeout)
            assertTrue(failures.isEmpty())
            assertEquals(0, released)
        }
    }

    @Test fun declinedPanRetainsEveryCornerForRelease() = with(Rig(TwoFingerState.DEFAULT, Frames())) {
        allowed = false
        begin()
        session.hold()
        move(80f, held = true)
        assertTrue(live.needsReleasePath)
        session.move(80f, 90f, 0f, 0f, held = true)
        session.move(-40f, 90f, 0f, 0f, held = true)
        up()
        val path = requireNotNull(releasePlan).frame.second
        assertEquals(listOf(600f, 600f, 690f, 690f), path.map { it.y })
        assertTrue(parts.isEmpty())
    }

    @Test fun ackOfNewerStrokeRetiresOlderCallbacksWithoutRollingBackTheTip() = with(Rig(TwoFingerState.ROTATE)) {
        maxPendingMoves = 2
        pipeline = true
        begin()
        move(25f)
        move(60f)
        move(80f)
        move(60f) // Return to the submitted pixel while backlogged.
        val (one, two) = parts
        two.done(true)
        assertEquals(2, parts.size)
        assertEquals(60_000L, delay)
        move(-45f)
        one.done(false)
        two.done(false)
        assertEquals(two.to, parts[2].from)
        up()
        assertEquals(4, parts.size)
        val lift = parts.last()
        assertTrue(lift.lift)
        assertEquals(lift.from, lift.to)
        lift.done(true)
        assertFalse(live.busy)
        begin()
        move(90f)
        parts[2].done(false)
        assertTrue(live.busy)
        assertTrue(failures.isEmpty())
        session.close()
    }

    @Test fun eitherPendingSegmentCanFailWithoutReplayingOrAffectingTheNextContact() {
        for (failure in 0..3) with(Rig(TwoFingerState.ROTATE)) {
            pipeline = true
            begin()
            move(30f)
            accepted = failure != 0
            move(50f)
            when (failure) {
                1 -> parts.first().done(false)
                2 -> parts.last().done(false)
                3 -> requireNotNull(timeout).run()
            }
            up()
            assertEquals(0, released)
            assertFalse(live.busy)
            assertNull(timeout)
            assertEquals(1, stops)
            val expected = when (failure) {
                0 -> LiveGestureFailure.REJECTED
                3 -> LiveGestureFailure.CALLBACK_TIMEOUT
                else -> LiveGestureFailure.CANCELLED
            }
            assertEquals(expected, failures.single())
            accepted = true
            begin()
            move(80f)
            parts[0].done(true)
            parts[1].done(false)
            assertTrue(live.busy)
            assertEquals(3, parts.size)
            session.cancelContact()
        }
    }

    @Test fun eachModeWaitsForMotionAndCoalescesUntilLift() {
        for (mode in TwoFingerState.entries) with(Rig(mode)) {
            begin()
            if (!mode.adjusting) {
                move(48f)
                session.hold()
            }
            assertTrue(parts.isEmpty())
            move(75f, held = !mode.adjusting)
            val first = parts.single()
            assertFalse(first.lift)
            assertTrue(live.busy)
            if (mode == TwoFingerState.ANCHOR) assertEquals(first.from.a, first.to.a)
            move(90f, held = !mode.adjusting)
            move(120f, held = !mode.adjusting)
            assertEquals(1, parts.size)
            val expected = requireNotNull(frame)
            up()
            first.done(true)
            assertEquals(2, parts.size)
            val last = parts.last()
            assertEquals(first.to, last.from)
            for ((point, sent) in listOf(expected.first.last() to last.to.a, expected.second.last() to last.to.b)) {
                assertEquals(point.x, sent.x, 0.5f)
                assertEquals(point.y, sent.y, 0.5f)
            }
            assertTrue(last.lift)
            first.done(false)
            assertTrue(live.busy)
            last.done(true)
            assertFalse(live.busy)
            assertNull(timeout)
            assertEquals(0, released + failures.size)
        }
    }

    @Test fun subpixelMovesKeepPrecisionWithoutSendingEmptyContinuations() = with(Rig(TwoFingerState.DEFAULT)) {
        fun sample(dx: Float) {
            live.preview(TwoFingerFrame(
                listOf(TrailPoint(100.1f, 20.4f), TrailPoint(100f + dx, 20.4f)),
                listOf(TrailPoint(200.1f, 20.4f), TrailPoint(200f + dx, 20.4f)),
            ))
        }
        live.begin()
        sample(0.49f)
        assertTrue(parts.isEmpty())
        sample(0.5f)
        val first = parts.single()
        assertEquals(TrailPoint(100f, 20f), first.from.a)
        assertEquals(TrailPoint(101f, 20f), first.to.a)
        sample(0.8f)
        first.done(true)
        sample(1.4f)
        assertEquals(1, parts.size)
        assertEquals(101.4f, requireNotNull(frame).first.last().x, 0.0001f)
        sample(1.6f)
        val second = parts.last()
        assertEquals(2, parts.size)
        assertEquals(first.to, second.from)
        assertEquals(TrailPoint(202f, 20f), second.to.b)
        sample(1.7f)
        assertTrue(live.finish(requireNotNull(frame).endPixels()))
        second.done(true)
        val lift = parts.last()
        assertEquals(3, parts.size)
        assertTrue(lift.lift)
        assertEquals(second.to, lift.from)
        assertEquals(lift.from, lift.to)
        lift.done(true)
        assertNull(timeout)
        assertTrue(failures.isEmpty())
    }

    @Test fun restingContactCanResumeButMissingUpStillHasABound() = with(Rig(TwoFingerState.ROTATE)) {
        begin()
        move(40f)
        assertEquals(6_000L, delay)
        parts.single().done(true)
        assertEquals(60_000L, delay)
        move(40f)
        assertEquals(60_000L, delay)
        move(-40f)
        assertEquals(6_000L, delay)
        assertEquals(parts.first().to, parts.last().from)
        parts.last().done(true)
        assertEquals(60_000L, delay)
        requireNotNull(timeout).run()
        assertFalse(live.busy)
        assertNull(timeout)
        assertEquals(listOf(LiveGestureFailure.IDLE_TIMEOUT), failures)
        up()
        assertEquals(0, released)
    }

    @Test fun shrinkAndDirectionReversalUseOneFixedZoomCenter() = with(Rig(TwoFingerState.ZOOM)) {
        begin()
        move(-35f)
        val start = parts.single().from
        val shrink = parts.single().to
        assertTrue(shrink.a.x > start.a.x && shrink.b.x < start.b.x)
        parts.single().done(true)
        move(-35f)
        assertEquals(1, parts.size)
        move(55f)
        val expand = parts.last()
        assertEquals(shrink, expand.from)
        assertTrue(expand.to.a.x < start.a.x && expand.to.b.x > start.b.x)
        assertEquals(start.a.x + start.b.x, expand.to.a.x + expand.to.b.x, 0.01f)
        expand.done(true)
        up()
        assertTrue(parts.last().lift)
        parts.last().done(true)
        assertFalse(live.busy)
    }

    @Test fun cancelledRejectedAndTimedOutContactsNeverReplayOrCorruptTheNextContact() {
        for (reason in 0..4) with(Rig(TwoFingerState.ROTATE)) {
            begin()
            accepted = reason != 0
            move(80f)
            val first = parts.single()
            when (reason) {
                1 -> first.done(false)
                2 -> requireNotNull(timeout).run()
                3 -> session.cancelContact()
                4 -> session.close()
            }
            assertFalse(live.busy)
            assertNull(timeout)
            assertEquals(1, stops)
            val expected = when (reason) {
                0 -> LiveGestureFailure.REJECTED
                1 -> LiveGestureFailure.CANCELLED
                2 -> LiveGestureFailure.CALLBACK_TIMEOUT
                else -> null
            }
            assertEquals(listOfNotNull(expected), failures)
            val before = frame
            move(90f)
            assertSame(before, frame)
            up()
            assertEquals(0, released)
            accepted = true
            begin()
            move(40f)
            first.done(true)
            assertTrue(live.busy)
            assertEquals(2, parts.size)
            session.cancelContact()
            assertFalse(live.busy)
        }
    }

    @Test fun unsafeStartAndStationaryTapRetainReleaseOnlyBehavior() {
        with(Rig(TwoFingerState.ROTATE)) {
            allowed = false
            begin()
            move(50f)
            allowed = true
            move(60f)
            up()
            assertTrue(parts.isEmpty())
            assertEquals(1, released)
        }
        with(Rig(TwoFingerState.DEFAULT)) {
            begin()
            up(moved = false)
            assertEquals(1, released)
            assertTrue(parts.isEmpty())
        }
    }
}
