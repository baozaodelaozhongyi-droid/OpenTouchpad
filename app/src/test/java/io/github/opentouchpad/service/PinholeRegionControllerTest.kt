package io.github.opentouchpad.service

import io.github.opentouchpad.CURSOR_PINHOLE_MOVE_INTERVAL_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinholeRegionControllerTest {

    private class FakeClock(var nowMs: Long = 2_000L) : GestureClock {
        override fun uptimeMillis(): Long = nowMs
    }

    private class FakeScheduler(private val clock: FakeClock) : GestureDispatchScheduler {
        private data class ScheduledTask(
            val runAtMs: Long,
            val seq: Long,
            val runnable: Runnable,
        )

        private var nextSeq = 0L
        private val tasks = mutableListOf<ScheduledTask>()

        override fun post(r: Runnable) {
            tasks += ScheduledTask(clock.nowMs, nextSeq++, r)
        }

        override fun postDelayed(r: Runnable, delayMs: Long) {
            tasks += ScheduledTask(clock.nowMs + delayMs.coerceAtLeast(0L), nextSeq++, r)
        }

        override fun removeCallbacks(r: Runnable) {
            tasks.removeAll { it.runnable === r }
        }

        fun postCount(): Long = nextSeq

        fun pendingCount(): Int = tasks.size

        fun advanceBy(deltaMs: Long) {
            val targetMs = clock.nowMs + deltaMs.coerceAtLeast(0L)
            while (true) {
                val next = tasks
                    .filter { it.runAtMs <= targetMs }
                    .minWithOrNull(compareBy<ScheduledTask> { it.runAtMs }.thenBy { it.seq })
                    ?: break
                tasks.remove(next)
                if (next.runAtMs > clock.nowMs) {
                    clock.nowMs = next.runAtMs
                }
                next.runnable.run()
            }
            if (targetMs > clock.nowMs) {
                clock.nowMs = targetMs
            }
        }
    }

    private data class AppliedSnapshot(
        val panelW: Int,
        val panelH: Int,
        val contentCount: Int,
        val pinholeCount: Int,
        val pinholeRects: List<Int>,
    )

    private class Harness : PinholeRegionApplier {
        val clock = FakeClock(2_000L)
        val scheduler = FakeScheduler(clock)
        val panelLoc = intArrayOf(100, 200)
        var candidatePoints: FloatArray = floatArrayOf()
        var contentRects: IntArray = intArrayOf()
            set(value) {
                field = value
                state.updateContentRects(value, value.size / 4)
            }
        var collectCount = 0
        var insidePanelPredicate: (FloatArray) -> Boolean = { true }
        var clearPendingCount = 0
        var trailingCommitCount = 0
        var refreshLocCount = 0
        var clearRegionCount = 0
        var applySucceeds = true
        val applied = mutableListOf<AppliedSnapshot>()

        lateinit var state: PinholeRegionState

        init {
            state = PinholeRegionState(
                scheduler = scheduler,
                clock = clock,
                onClearPendingRegionUpdate = { clearPendingCount++ },
                onTrailingCommit = { trailingCommitCount++ },
                refreshPanelScreenLocation = { refreshLocCount++ },
                collectCandidatePoints = {
                    collectCount++
                    state.appendPoints(0, candidatePoints)
                },
                isAnyPointInsidePanel = { insidePanelPredicate(it) },
            )
        }

        override fun clearRegion(): Boolean {
            clearRegionCount++
            return applySucceeds
        }

        override fun applyRegion(
            panelW: Int,
            panelH: Int,
            contentCount: Int,
            pinholeRects: IntArray,
            pinholeCount: Int,
        ): Boolean {
            if (applySucceeds) {
                applied += AppliedSnapshot(
                    panelW = panelW,
                    panelH = panelH,
                    contentCount = contentCount,
                    pinholeCount = pinholeCount,
                    pinholeRects = (0 until pinholeCount * 4).map { pinholeRects[it] },
                )
            }
            return applySucceeds
        }

        fun flush(
            force: Boolean = false,
            panelW: Int = 600,
            panelH: Int = 500,
            paramX: Int = 100,
            paramY: Int = 200,
            padFingerDown: Boolean = false,
            panelAtRest: Boolean = true,
        ) {
            state.flushGeometryNow(
                force = force,
                panelW = panelW,
                panelH = panelH,
                paramX = paramX,
                paramY = paramY,
                padFingerDown = padFingerDown,
                cursorX = candidatePoints.getOrNull(0) ?: Float.NaN,
                cursorY = candidatePoints.getOrNull(1) ?: Float.NaN,
                hasExtraPoints = candidatePoints.size > 2,
                panelLocationOnScreen = panelLoc,
                panelAtRest = panelAtRest,
                applier = this,
            )
        }
    }

    @Test
    fun pointScratchBufferAppendsAndClampsAtCapacity() {
        val h = Harness()

        assertFalse(h.state.isPointScratchFull(0))
        var count = 0
        count = h.state.appendPoint(count, 10f, 20f)
        assertEquals(1, count)

        // Append more than remaining capacity (MAX_POINT_CAPACITY = 12)
        val batch = FloatArray(30) { it.toFloat() }
        count = h.state.appendPoints(count, batch)
        assertEquals(PinholeRegionState.MAX_POINT_CAPACITY, count)
        assertTrue(h.state.isPointScratchFull(count))

        // Further appendPoint / appendPoints clamp cleanly without throwing
        assertEquals(PinholeRegionState.MAX_POINT_CAPACITY, h.state.appendPoint(count, 99f, 99f))
        assertEquals(PinholeRegionState.MAX_POINT_CAPACITY, h.state.appendPoints(count, floatArrayOf(1f, 2f)))
    }

    @Test
    fun identicalGeometryAndPinholeRectsDeduplicateRedundantIpc() {
        val h = Harness()
        // Panel at (100, 200), size 600x500 -> point (250, 350) is inside panel
        h.candidatePoints = floatArrayOf(250f, 350f)

        h.flush()
        assertEquals(1, h.applied.size)
        assertTrue(h.state.hasCustomTouchableRegionApplied)
        assertEquals(2_000L, h.state.lastCommitUptimeMs)

        // Identical flush skips IPC completely
        h.clock.nowMs += 100L
        h.flush()
        assertEquals(1, h.applied.size)

        // Changing content rects triggers a fresh IPC
        h.contentRects = intArrayOf(0, 0, 500, 400)
        h.flush()
        assertEquals(2, h.applied.size)
        assertEquals(1, h.applied.last().contentCount)

        // Identical content + pinhole rects again skips IPC
        h.flush()
        assertEquals(2, h.applied.size)

        // Clearing both candidate points and content rects calls clearRegion once and resets applied flag
        h.candidatePoints = floatArrayOf()
        h.contentRects = intArrayOf()
        h.flush()
        assertEquals(1, h.clearRegionCount)
        assertFalse(h.state.hasCustomTouchableRegionApplied)
        assertEquals(0L, h.state.lastCommitUptimeMs)

        // Repeated empty flush does NOT invoke clearRegion again
        h.flush()
        assertEquals(1, h.clearRegionCount)
    }

    @Test
    fun ipcRateLimitingDefersRapidDragUpdatesAndForceBypassesThrottle() {
        val h = Harness()
        h.candidatePoints = floatArrayOf(250f, 350f)

        // First commit succeeds immediately
        h.flush(padFingerDown = true)
        assertEquals(1, h.applied.size)
        assertFalse(h.state.isTrailingCommitScheduled)

        // Move cursor 5ms later while finger down -> throttled, trailing commit scheduled
        h.clock.nowMs += 5L
        h.candidatePoints = floatArrayOf(320f, 350f)
        h.flush(force = false, padFingerDown = true)
        assertEquals(1, h.applied.size)
        assertTrue(h.state.isTrailingCommitScheduled)
        assertEquals(1, h.scheduler.pendingCount())

        // Trailing commit fires once CURSOR_PINHOLE_MOVE_INTERVAL_MS elapses
        h.scheduler.advanceBy(CURSOR_PINHOLE_MOVE_INTERVAL_MS)
        assertFalse(h.state.isTrailingCommitScheduled)
        assertEquals(1, h.trailingCommitCount)

        // Force=true bypasses throttle immediately even 1ms after last IPC
        h.flush(force = true, padFingerDown = true)
        assertEquals(2, h.applied.size)
        h.clock.nowMs += 1L
        h.candidatePoints = floatArrayOf(400f, 350f)
        h.flush(force = true, padFingerDown = true)
        assertEquals(3, h.applied.size)
        assertFalse(h.state.isTrailingCommitScheduled)
    }

    @Test
    fun throttlingSkipsLocationAndPointCollectionAndKeepsOriginalDeadline() {
        val h = Harness()
        h.candidatePoints = floatArrayOf(200f, 350f, 400f, 450f)
        h.flush(padFingerDown = true)
        for (ms in 1 until CURSOR_PINHOLE_MOVE_INTERVAL_MS.toInt()) {
            h.scheduler.advanceBy(1L)
            h.candidatePoints[0] += 1f
            h.flush(padFingerDown = true)
        }
        assertEquals(1, h.refreshLocCount)
        assertEquals(1, h.collectCount)
        assertEquals(1L, h.scheduler.postCount())
        assertEquals(0, h.trailingCommitCount)
        h.scheduler.advanceBy(1L)
        assertEquals(1, h.trailingCommitCount)
        h.flush(force = true, padFingerDown = true)
        assertEquals(2, h.applied.size)
        assertEquals(144, h.applied.last().pinholeRects.first())
    }

    @Test
    fun exitRestoresStaticPanelOnceAndCancelsTrailingWorkEvenDuringThrottle() {
        val h = Harness()
        h.contentRects = intArrayOf(0, 0, 500, 400)
        h.candidatePoints = floatArrayOf(20f, 20f)
        h.flush(padFingerDown = true)
        assertEquals(0, h.applied.single().pinholeCount)
        h.candidatePoints = floatArrayOf(200f, 350f)
        h.flush(padFingerDown = true)
        assertEquals(1, h.applied.last().pinholeCount)
        h.candidatePoints[0] += 10f
        h.flush(padFingerDown = true)
        assertTrue(h.state.isTrailingCommitScheduled)
        h.candidatePoints[0] = 20f
        h.flush(padFingerDown = true)
        val readsAfterExit = h.refreshLocCount
        repeat(120) { h.flush(padFingerDown = true) }
        assertEquals(readsAfterExit, h.refreshLocCount)
        h.flush(padFingerDown = true, panelAtRest = false)
        h.flush(padFingerDown = true, force = true)
        assertEquals(readsAfterExit + 2, h.refreshLocCount)
        assertEquals(0, h.collectCount)
        assertEquals(0, h.scheduler.pendingCount())
        assertEquals(3, h.applied.size)
        assertEquals(0, h.applied.last().pinholeCount)
        assertEquals(1, h.applied.last().contentCount)
        h.contentRects = intArrayOf()
        h.flush(padFingerDown = true)
        assertEquals(1, h.clearRegionCount)
    }

    @Test
    fun outsideCursorStillHonorsActualOriginMarginAndQueuedStarts() {
        val h = Harness()
        h.panelLoc[0] = 50
        h.candidatePoints = floatArrayOf(48f, 300f)
        h.flush(padFingerDown = true)
        assertEquals(1, h.applied.single().pinholeCount)
        h.candidatePoints = floatArrayOf(10f, 300f, 200f, 300f)
        h.flush(padFingerDown = true)
        assertEquals(2, h.applied.last().pinholeCount)
        h.candidatePoints = floatArrayOf(10f, 300f)
        h.flush(padFingerDown = true)
        assertEquals(1, h.clearRegionCount)
        assertFalse(h.state.isTrailingCommitScheduled)
    }

    @Test
    fun layoutChangesBypassThrottleAndRetryFailureAndReattachment() {
        val h = Harness()
        h.candidatePoints = floatArrayOf(250f, 350f)
        h.flush(padFingerDown = true)
        h.contentRects = intArrayOf(0, 0, 500, 400)
        h.applySucceeds = false
        h.flush(padFingerDown = true)
        assertFalse(h.state.isTrailingCommitScheduled)
        h.applySucceeds = true
        h.flush(padFingerDown = true)
        assertEquals(2, h.applied.size)
        assertFalse(h.state.updateContentRects(h.contentRects, 1))
        h.flush(panelW = 700, padFingerDown = true)
        assertEquals(700, h.applied.last().panelW)
        h.state.reset()
        h.candidatePoints = floatArrayOf(10f, 10f)
        h.flush()
        assertEquals(1, h.applied.last().contentCount)
        assertEquals(0, h.applied.last().pinholeCount)
    }

    @Test
    fun areStartPointsCoveredAccuratelyChecksCommittedPinholeRects() {
        val h = Harness()
        // Panel at (100, 200), size 600x500; cursor point inside panel at (250, 350)
        h.candidatePoints = floatArrayOf(250f, 350f)

        // Before any commit: inside-panel point is NOT covered
        h.insidePanelPredicate = { true }
        assertFalse(
            h.state.areStartPointsCovered(
                panelW = 600,
                panelH = 500,
                paramX = 100,
                paramY = 200,
                panelLocationOnScreen = h.panelLoc,
                startPoints = floatArrayOf(250f, 350f),
            ),
        )

        // Commit pinhole around (250, 350)
        h.flush()
        assertTrue(h.state.hasCustomTouchableRegionApplied)

        // Point inside committed pinhole is covered
        assertTrue(
            h.state.areStartPointsCovered(
                panelW = 600,
                panelH = 500,
                paramX = 100,
                paramY = 200,
                panelLocationOnScreen = h.panelLoc,
                startPoints = floatArrayOf(250f, 350f),
            ),
        )

        // Faraway point inside panel (not punched) is NOT covered
        assertFalse(
            h.state.areStartPointsCovered(
                panelW = 600,
                panelH = 500,
                paramX = 100,
                paramY = 200,
                panelLocationOnScreen = h.panelLoc,
                startPoints = floatArrayOf(550f, 550f),
            ),
        )

        // Point completely outside panel returns true even when no pinhole covers it
        h.insidePanelPredicate = { false }
        assertTrue(
            h.state.areStartPointsCovered(
                panelW = 600,
                panelH = 500,
                paramX = 100,
                paramY = 200,
                panelLocationOnScreen = h.panelLoc,
                startPoints = floatArrayOf(20f, 20f),
            ),
        )

        // Invalid dimensions always return false
        assertFalse(
            h.state.areStartPointsCovered(
                panelW = 0,
                panelH = 500,
                paramX = 100,
                paramY = 200,
                panelLocationOnScreen = h.panelLoc,
                startPoints = floatArrayOf(250f, 350f),
            ),
        )
    }

    @Test
    fun resetAndCancelTrailingCommitCancelPendingTimerAndClearCommittedState() {
        val h = Harness()
        h.candidatePoints = floatArrayOf(250f, 350f)
        h.flush(padFingerDown = true)
        assertTrue(h.state.hasCustomTouchableRegionApplied)
        assertEquals(1, h.state.applyCount)

        // Trigger a deferred trailing commit
        h.clock.nowMs += 4L
        h.candidatePoints = floatArrayOf(360f, 350f)
        h.flush(force = false, padFingerDown = true)
        assertTrue(h.state.isTrailingCommitScheduled)
        assertEquals(1, h.scheduler.pendingCount())

        // cancelTrailingCommit cancels scheduled runnable without wiping committed region
        h.state.cancelTrailingCommit()
        assertFalse(h.state.isTrailingCommitScheduled)
        assertEquals(0, h.scheduler.pendingCount())
        assertTrue(h.state.hasCustomTouchableRegionApplied)

        // Schedule again then reset(): cancels timer AND clears committed state
        h.flush(force = false, padFingerDown = true)
        assertTrue(h.state.isTrailingCommitScheduled)
        h.state.reset()
        assertFalse(h.state.isTrailingCommitScheduled)
        assertEquals(0, h.scheduler.pendingCount())
        assertFalse(h.state.hasCustomTouchableRegionApplied)
        assertEquals(0L, h.state.lastCommitUptimeMs)

        // Advancing time fires zero trailing commits
        h.scheduler.advanceBy(1_000L)
        assertEquals(0, h.trailingCommitCount)
    }

    @Test
    fun resolveOverlayDimensionPrefersTargetWindowParamsOverStaleViewSize() {
        // During frame-coalesced resize, WindowManager.LayoutParams holds the new size before View layout runs
        assertEquals(920, resolveOverlayDimensionPx(paramSize = 920, viewSize = 720))
        // Non-positive params (WRAP_CONTENT / MATCH_PARENT / unset) fall back to measured view size
        assertEquals(720, resolveOverlayDimensionPx(paramSize = -2, viewSize = 720))
        assertEquals(720, resolveOverlayDimensionPx(paramSize = 0, viewSize = 720))
        assertEquals(0, resolveOverlayDimensionPx(paramSize = 0, viewSize = 0))
    }
}
