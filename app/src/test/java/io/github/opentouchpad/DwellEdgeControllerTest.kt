package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DwellEdgeControllerTest {
    private class FakeScheduler : DwellEdgeScheduler {
        data class Entry(val task: Runnable, val runAtMs: Long)

        var nowMs = 0L
        val entries = mutableListOf<Entry>()

        override fun postDelayed(task: Runnable, delayMs: Long) {
            entries.add(Entry(task, nowMs + delayMs))
        }

        override fun removeCallbacks(task: Runnable) {
            entries.removeAll { it.task === task }
        }

        fun runNext(): Boolean {
            if (entries.isEmpty()) return false
            val entry = entries.removeAt(0)
            entry.task.run()
            return true
        }
    }

    private class FakeHost : DwellEdgeHost {
        override var isDisposed = false
        override var isActive = true
        override var isBlocked = false
        override var isFingerDown = true
        override var isDwellEnabled = true
        override var isRelayEnabled = true
        override var isAdvancedHapticsEnabled = false
        override var dwellDelayMs = 1_000L
        override var density = 2f

        var curPos = 100f to 100f
        var curBounds: SnapRect? = null
        var motionChecks = 0
        var clicks = 0
        var pulses = 0
        val edgeMoves = mutableListOf<Pair<Float, Float>>()
        var onClickSideEffect: (() -> Unit)? = null
        var onEdgeMoveSideEffect: (() -> Unit)? = null

        override fun position() = curPos
        override fun targetBounds() = curBounds
        override fun onDwellMotionCheck() {
            motionChecks++
        }

        override fun onDwellClick() {
            clicks++
            onClickSideEffect?.invoke()
        }

        override fun onDwellHapticPulse() {
            pulses++
        }

        override fun onEdgeMove(dx: Float, dy: Float) {
            edgeMoves.add(dx to dy)
            onEdgeMoveSideEffect?.invoke()
        }
    }

    private class Harness {
        var nowMs = 1_000L
        val host = FakeHost()
        val scheduler = FakeScheduler().apply { nowMs = this@Harness.nowMs }
        val controller = DwellEdgeController(
            host = host,
            scheduler = scheduler,
            uptimeMs = { nowMs },
        )

        fun advance(deltaMs: Long) {
            nowMs += deltaMs
            scheduler.nowMs = nowMs
        }
    }

    @Test
    fun dwellResetClearAndContentChangeLatchFiredState() {
        val h = Harness()
        h.host.curBounds = SnapRect(80, 80, 120, 120)
        h.controller.resetDwell()
        assertEquals(1_000L, h.controller.dwellStart)
        assertEquals(100f to 100f, h.controller.dwellAnchor)
        assertTrue(h.controller.hasDwellBounds)
        assertFalse(h.controller.dwellFired)

        // Content change before firing resets timer and anchor.
        h.host.curPos = 110f to 110f
        h.advance(300L)
        h.controller.resetDwellForContentChange()
        assertEquals(1_300L, h.controller.dwellStart)
        assertEquals(110f to 110f, h.controller.dwellAnchor)
        assertFalse(h.controller.dwellFired)

        // Fire dwell click via tick.
        h.controller.scheduleDwellTick()
        h.advance(1_000L)
        assertTrue(h.scheduler.runNext())
        assertTrue(h.controller.dwellFired)
        assertEquals(1, h.host.clicks)
        assertEquals(1, h.host.motionChecks)

        // Content change AFTER firing keeps dwellFired latched and clears dwellBounds.
        h.host.curPos = 120f to 120f
        h.controller.resetDwellForContentChange()
        assertTrue(h.controller.dwellFired)
        assertFalse(h.controller.hasDwellBounds)
        assertEquals(120f to 120f, h.controller.dwellAnchor)

        // Content change when finger lifted or dwell disabled is a no-op.
        h.host.isFingerDown = false
        h.controller.resetDwellForContentChange()
        assertTrue(h.controller.dwellFired)
        h.host.isFingerDown = true
        h.host.isDwellEnabled = false
        h.controller.resetDwellForContentChange()
        h.controller.resetDwell()
        assertEquals(0L, h.controller.dwellStart)
        assertFalse(h.controller.hasDwellBounds)
        assertFalse(h.controller.dwellFired)
    }

    @Test
    fun dwellTickHandlesHapticPulsesBlockingInactiveAndReentrantStop() {
        val h = Harness()
        h.host.isAdvancedHapticsEnabled = true
        h.controller.resetDwell()
        h.controller.scheduleDwellTick()

        // Below 250ms: no pulse, reschedules.
        h.advance(250L)
        assertTrue(h.scheduler.runNext())
        assertEquals(0, h.host.pulses)
        assertEquals(1, h.scheduler.entries.size)

        // Past 250ms: fires pulse and throttles next pulse.
        h.advance(100L)
        assertTrue(h.scheduler.runNext())
        assertEquals(1, h.host.pulses)
        h.advance(50L)
        assertTrue(h.scheduler.runNext())
        assertEquals(1, h.host.pulses)

        // Blocked resets dwell timer and keeps scheduling.
        h.host.isBlocked = true
        h.advance(100L)
        assertTrue(h.scheduler.runNext())
        assertEquals(h.nowMs, h.controller.dwellStart)
        assertEquals(1, h.scheduler.entries.size)

        // Inactive skips motion check and click, keeps scheduling.
        h.host.isBlocked = false
        h.host.isActive = false
        val checksBefore = h.host.motionChecks
        h.advance(2_000L)
        assertTrue(h.scheduler.runNext())
        assertEquals(checksBefore, h.host.motionChecks)
        assertEquals(0, h.host.clicks)

        // Guard against divide-by-zero when dwellDelayMs == 0 and elapsed < 0 (clock jump).
        h.host.isActive = true
        h.host.dwellDelayMs = 0L
        h.controller.resetDwell()
        h.advance(-100L)
        assertTrue(h.scheduler.runNext())
        assertEquals(0, h.host.clicks)

        // Re-entrant lift inside click stops rescheduling immediately.
        h.host.dwellDelayMs = 100L
        h.controller.resetDwell()
        h.host.onClickSideEffect = { h.host.isFingerDown = false }
        h.advance(200L)
        assertTrue(h.scheduler.runNext())
        assertEquals(1, h.host.clicks)
        assertTrue(h.scheduler.entries.isEmpty())

        // Tick arriving when disposed/disabled/fingerUp exits immediately without scheduling.
        h.controller.scheduleDwellTick()
        h.host.isDisposed = true
        assertTrue(h.scheduler.runNext())
        assertTrue(h.scheduler.entries.isEmpty())

        h.host.isDisposed = false
        h.host.isFingerDown = true
        h.controller.scheduleDwellTick()
        h.controller.cancelDwellTick()
        assertTrue(h.scheduler.entries.isEmpty())
    }

    @Test
    fun dwellOnMotionAdoptsTargetBoundsAndResetsWhenMovedOutside() {
        val h = Harness()
        val box = SnapRect(80, 80, 120, 120)
        h.controller.resetDwell()
        assertFalse(h.controller.hasDwellBounds)

        // Adopts target bounds while unfired.
        h.controller.onMotion(x = 100f, y = 100f, density = 2f, currentTargetBounds = box)
        assertEquals(box, h.controller.dwellBounds)

        // Moving far inside target bounds does NOT reset dwell.
        h.advance(400L)
        h.controller.onMotion(x = 119f, y = 119f, density = 2f, currentTargetBounds = box)
        assertEquals(1_000L, h.controller.dwellStart)

        // Moving outside bounds within 12dp (24px) does NOT reset dwell.
        h.controller.onMotion(x = 122f, y = 100f, density = 2f, currentTargetBounds = box)
        assertEquals(1_000L, h.controller.dwellStart)

        // Moving outside bounds beyond 12dp (24px) resets dwell.
        h.controller.onMotion(x = 125f, y = 100f, density = 2f, currentTargetBounds = box)
        assertEquals(1_400L, h.controller.dwellStart)

        // Empty bounds are treated as not-in-target.
        h.controller.clearDwellState()
        h.controller.resetDwell()
        h.advance(200L)
        h.controller.onMotion(x = 130f, y = 100f, density = 2f, currentTargetBounds = SnapRect(100, 100, 100, 100))
        assertEquals(1_600L, h.controller.dwellStart)
    }

    @Test
    fun edgeRelayThresholdsStepsAndLifecycleStopCleanly() {
        val h = Harness()
        // Not dragging or inside threshold -> zero velocity, does not schedule.
        h.controller.edge(0.95f, 0.95f, dragging = false)
        assertEquals(0f, h.controller.edgeX, 0f)
        assertEquals(0f, h.controller.edgeY, 0f)
        assertFalse(h.controller.edgeRunning)

        h.controller.edge(0.82f, -0.82f, dragging = true)
        assertEquals(0f, h.controller.edgeX, 0f)
        assertEquals(0f, h.controller.edgeY, 0f)
        assertFalse(h.controller.edgeRunning)

        // Beyond threshold starts single tick loop.
        h.controller.edge(0.9f, -0.85f, dragging = true)
        assertTrue(h.controller.edgeRunning)
        assertEquals(1, h.scheduler.entries.size)
        // Updating velocity while running does not schedule duplicate tick.
        h.controller.edge(1f, 0f, dragging = true)
        assertEquals(1, h.scheduler.entries.size)

        // Tick moves cursor and reschedules.
        assertTrue(h.scheduler.runNext())
        assertEquals(listOf(6f to 0f), h.host.edgeMoves)
        assertEquals(1, h.scheduler.entries.size)

        // Re-entrant lift inside move stops rescheduling immediately.
        h.host.onEdgeMoveSideEffect = { h.host.isFingerDown = false }
        assertTrue(h.scheduler.runNext())
        assertFalse(h.controller.edgeRunning)
        assertTrue(h.scheduler.entries.isEmpty())

        // Clearing velocity stops next scheduled tick.
        h.host.isFingerDown = true
        h.host.onEdgeMoveSideEffect = null
        h.controller.edge(-1f, 0f, dragging = true)
        h.controller.clearEdgeVelocity()
        assertTrue(h.scheduler.runNext())
        assertFalse(h.controller.edgeRunning)

        // Explicit stopEdge cancels pending tick and resets flags.
        h.controller.edge(1f, 1f, dragging = true)
        assertTrue(h.controller.edgeRunning)
        h.controller.stopEdge()
        assertFalse(h.controller.edgeRunning)
        assertEquals(0f, h.controller.edgeX, 0f)
        assertEquals(0f, h.controller.edgeY, 0f)
        assertTrue(h.scheduler.entries.isEmpty())

        // Disabled relay clears velocity even when dragging beyond threshold.
        h.host.isRelayEnabled = false
        h.controller.edge(1f, 1f, dragging = true)
        assertEquals(0f, h.controller.edgeX, 0f)
        assertEquals(0f, h.controller.edgeY, 0f)
        assertFalse(h.controller.edgeRunning)
    }
}
