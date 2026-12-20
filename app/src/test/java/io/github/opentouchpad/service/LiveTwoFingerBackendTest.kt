package io.github.opentouchpad.service

import io.github.opentouchpad.TwoFingerBackend
import io.github.opentouchpad.TwoFingerFrame
import io.github.opentouchpad.TwoFingerPlan
import io.github.opentouchpad.TwoFingerState
import org.junit.Assert.*
import org.junit.Test

internal class LiveTwoFingerBackendTest {
    private data class Part(val from: FingerPair, val to: FingerPair, val lift: Boolean, val done: (Boolean) -> Unit)
    private class Rig(val mode: TwoFingerState) : LiveStrokeSink, GestureDispatchScheduler, TwoFingerBackend {
        var allowed = true
        var accepted = true
        var timeout: Runnable? = null
        var stops = 0
        var failures = 0
        var released = 0
        var frame: TwoFingerFrame? = null
        val parts = mutableListOf<Part>()
        val live = LiveTwoFingerBackend(this, this, this, { allowed }, {}, { failures++ })
        val session = TwoFingerSession(1080, 2400, 2f, live, mode, 540f, 600f)
        fun begin() = session.begin(540f, 600f, HotPrefsCache())
        fun move(dx: Float, held: Boolean = false) = session.move(dx, 0f, 540f + dx, 600f, held)
        fun up(moved: Boolean = true) = session.finish(moved, !mode.adjusting && moved, 0f, 0f, 500, 0, 240L)
        override fun preview(frame: TwoFingerFrame) { this.frame = frame }
        override fun clear() { frame = null }
        override fun release(plan: TwoFingerPlan) { released++ }
        override fun post(r: Runnable) = error("Unexpected post")
        override fun postDelayed(r: Runnable, delayMs: Long) { timeout = r }
        override fun removeCallbacks(r: Runnable) { if (timeout === r) timeout = null }
        override fun send(from: FingerPair, to: FingerPair, lift: Boolean, done: (Boolean) -> Unit): Boolean {
            parts += Part(from, to, lift, done)
            return accepted
        }
        override fun stop() { stops++ }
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
            assertEquals(FingerPair(expected.first.last(), expected.second.last()), last.to)
            assertTrue(last.lift)
            first.done(false)
            assertTrue(live.busy)
            last.done(true)
            assertFalse(live.busy)
            assertNull(timeout)
            assertEquals(0, released + failures)
        }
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
            assertEquals(if (reason <= 2) 1 else 0, failures)
            move(90f)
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
