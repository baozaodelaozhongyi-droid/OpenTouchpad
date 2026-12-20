package io.github.opentouchpad.service

import io.github.opentouchpad.MAX_COALESCED_TAPS
import io.github.opentouchpad.PINHOLE_SYNC_SETTLE_MS
import io.github.opentouchpad.SwipeDirection
import io.github.opentouchpad.computePageTurnStroke
import io.github.opentouchpad.resolveGestureWatchdogTimeoutMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureQueueEngineTest {

    private class FakeClock(var nowMs: Long = 1_000L) : GestureClock {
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

        fun pendingCount(): Int = tasks.size

        fun runPosted() {
            advanceBy(0L)
        }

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

    private data class DispatchedCall(
        val gesture: String,
        val onCompleted: () -> Unit,
        val onCancelled: () -> Unit,
    )

    private class FakeExecutor(
        var dispatchResult: (String) -> Boolean = { true },
    ) : GestureExecutor<String> {
        val dispatched = mutableListOf<DispatchedCall>()

        override fun dispatch(
            gesture: String,
            onCompleted: () -> Unit,
            onCancelled: () -> Unit,
        ): Boolean {
            dispatched += DispatchedCall(gesture, onCompleted, onCancelled)
            return dispatchResult(gesture)
        }

        fun completeLast() {
            dispatched.last().onCompleted()
        }

        fun cancelLast() {
            dispatched.last().onCancelled()
        }
    }

    private class FakeQueueHost : GestureQueueHost {
        override var isCleanedUp: Boolean = false
        override var isApi33FullPanelVisible: Boolean = false
        override var isBallSnappingBack: Boolean = false
        override var hasPanelWindow: Boolean = true
        override var isPanelFlagNotTouchable: Boolean = false
        override var pinholeLastCommitUptimeMs: Long = 0L

        var userTouchingOverlay: Boolean = false
        var insidePanelPredicate: (FloatArray) -> Boolean = { false }
        var coveredByPinholePredicate: (FloatArray) -> Boolean = { false }

        val events = mutableListOf<String>()
        var enterPassThroughCount = 0
        var flushPinholeCount = 0
        var scheduleTouchableRegionCount = 0
        var flushPendingBoundsCount = 0
        var blockedCount = 0
        var onEnterPassThroughInspector: (() -> Unit)? = null

        override fun isUserTouchingOverlay(): Boolean = userTouchingOverlay

        override fun isAnyPointInsidePanel(points: FloatArray): Boolean = insidePanelPredicate(points)

        override fun flushPinholeRegionNow(force: Boolean) {
            flushPinholeCount++
            events += "flushPinhole($force)"
        }

        override fun scheduleTouchableRegionUpdate() {
            scheduleTouchableRegionCount++
        }

        override fun areStartPointsCoveredByPinhole(startPoints: FloatArray): Boolean =
            coveredByPinholePredicate(startPoints)

        override fun onEnterPassThrough() {
            enterPassThroughCount++
            events += "onEnterPassThrough"
            onEnterPassThroughInspector?.invoke()
        }

        override fun setOverlayTouchable(touchable: Boolean) {
            events += "setOverlayTouchable($touchable)"
            if (hasPanelWindow) {
                isPanelFlagNotTouchable = !touchable
            }
        }

        override fun flushPendingBoundsRebuild() {
            flushPendingBoundsCount++
            events += "flushPendingBoundsRebuild"
        }

        override fun onGestureCancelledWhileNotTouching() {
            blockedCount++
            events += "onGestureCancelledWhileNotTouching"
        }
    }

    private fun newHarness(): Quadruple {
        val clock = FakeClock(1_000L)
        val scheduler = FakeScheduler(clock)
        val executor = FakeExecutor()
        val host = FakeQueueHost()
        val engine = GestureQueueEngine(host, executor, scheduler, clock)
        return Quadruple(clock, scheduler, executor, host, engine)
    }

    private class Quadruple(
        val clock: FakeClock,
        val scheduler: FakeScheduler,
        val executor: FakeExecutor,
        val host: FakeQueueHost,
        val engine: GestureQueueEngine<String>,
    )

    @Test
    fun pointSinkReceivesActiveThenQueuedStartsUpToCapacity() {
        val h = newHarness()
        for (x in 1..3) {
            h.engine.dispatch("g$x", floatArrayOf(0f, 0f), floatArrayOf(x.toFloat(), 0f))
        }
        val received = mutableListOf<Float>()
        val sink = object : GesturePointSink {
            override fun isPointScratchFull(pointCount: Int) = pointCount >= 3
            override fun appendPoints(startIndex: Int, points: FloatArray): Int {
                received.add(points.first())
                return startIndex + 1
            }
        }
        assertEquals(3, h.engine.appendQueuedStartPointsInto(sink, 1))
        assertEquals(listOf(1f, 2f), received)
    }

    @Test
    fun directDispatchOutsidePanelCompletesCleanlyAndDrainsNextWithoutPassThrough() {
        val h = newHarness()
        val completed = mutableListOf<String>()
        val outside = floatArrayOf(10f, 10f)

        h.engine.dispatch("g1", outside, outside, onComplete = { completed += "g1" })
        h.engine.dispatch("g2", outside, outside, onComplete = { completed += "g2" })

        assertTrue(h.engine.isDispatching)
        assertFalse(h.engine.isPassThroughActive)
        assertEquals(0, h.host.enterPassThroughCount)
        assertEquals(listOf("g1"), h.executor.dispatched.map { it.gesture })
        assertEquals(1, h.engine.queueSize)

        h.executor.completeLast()
        assertEquals(listOf("g1"), completed)
        assertTrue(h.engine.isDispatching)
        assertEquals(listOf("g1", "g2"), h.executor.dispatched.map { it.gesture })
        assertEquals(0, h.engine.queueSize)

        h.executor.completeLast()
        assertEquals(listOf("g1", "g2"), completed)
        assertFalse(h.engine.isDispatching)
        assertFalse(h.engine.isPassThroughActive)
        assertNull(h.engine.activeGestureStartPoints)
        assertEquals(0, h.host.enterPassThroughCount)
        assertEquals(1, h.host.flushPendingBoundsCount)
        assertEquals(0, h.scheduler.pendingCount())
    }

    @Test
    fun allPageTurnDirectionsDuringBallReturnWaitForPassThroughEvenWhenPointsMissCurrentWindow() {
        for (dir in SwipeDirection.CARDINAL_DIRECTIONS) {
            val stroke = requireNotNull(computePageTurnStroke(dir, screenWidth = 1080, screenHeight = 2400))
            val midX = (stroke.startX + stroke.endX) * 0.5f
            val midY = (stroke.startY + stroke.endY) * 0.5f
            val checkPoints = floatArrayOf(stroke.startX, stroke.startY, midX, midY, stroke.endX, stroke.endY)
            val startPoints = floatArrayOf(stroke.startX, stroke.startY)
            val label = "page-${dir.name.lowercase()}"

            val h = newHarness()
            h.host.isBallSnappingBack = true
            h.host.insidePanelPredicate = { false }
            h.engine.dispatch(label, checkPoints, startPoints, expectedMs = 220L)
            assertTrue("Expected FLAG_NOT_TOUCHABLE during snap-back for $dir", h.host.isPanelFlagNotTouchable)
            assertTrue("Expected pass-through active during snap-back for $dir", h.engine.isPassThroughActive)
            assertTrue("Expected delayed dispatch before settle for $dir", h.executor.dispatched.isEmpty())

            h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
            assertEquals(listOf(label), h.executor.dispatched.map { it.gesture })
            h.host.isBallSnappingBack = false
            h.executor.completeLast()
            h.scheduler.advanceBy(100L)
            assertFalse("Expected touchability restored after completion for $dir", h.host.isPanelFlagNotTouchable)
            assertFalse("Expected pass-through cleared after completion for $dir", h.engine.isPassThroughActive)
        }
    }

    @Test
    fun legacyPassThroughWaits50msNotifiesBeforeFlagUpdateAndRestoresAfter20ms() {
        val h = newHarness()
        val inside = floatArrayOf(500f, 900f)
        h.host.insidePanelPredicate = { true }

        var isPassThroughActiveDuringEnterHook: Boolean? = null
        var panelFlagDuringEnterHook: Boolean? = null
        h.host.onEnterPassThroughInspector = {
            isPassThroughActiveDuringEnterHook = h.engine.isPassThroughActive
            panelFlagDuringEnterHook = h.host.isPanelFlagNotTouchable
        }

        h.engine.dispatch("tap-inside", inside, inside, expectedMs = 22L)

        // Exact ordering: onEnterPassThrough fires BEFORE isPassThroughActive=true & WindowManager flag update
        assertEquals(1, h.host.enterPassThroughCount)
        assertEquals(false, isPassThroughActiveDuringEnterHook)
        assertEquals(false, panelFlagDuringEnterHook)
        assertTrue(h.engine.isPassThroughActive)
        assertTrue(h.host.isPanelFlagNotTouchable)
        assertFalse(h.engine.passThroughSynced)
        assertTrue(h.engine.isDispatching)
        assertTrue(h.engine.hasPendingPassThrough)
        assertEquals(0, h.executor.dispatched.size)
        assertEquals(listOf("onEnterPassThrough", "setOverlayTouchable(false)"), h.host.events)

        // Still waiting at 49ms
        h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS - 1L)
        assertEquals(0, h.executor.dispatched.size)
        assertTrue(h.engine.hasPendingPassThrough)

        // Fires at 50ms
        h.scheduler.advanceBy(1L)
        assertEquals(1, h.executor.dispatched.size)
        assertFalse(h.engine.hasPendingPassThrough)
        assertTrue(h.engine.passThroughSynced)

        // Complete gesture -> waits 20ms before restoring touchability
        h.executor.completeLast()
        assertFalse(h.engine.isDispatching)
        assertTrue(h.engine.isPassThroughActive)
        assertTrue(h.host.isPanelFlagNotTouchable)

        h.scheduler.advanceBy(GestureQueueEngine.RESTORE_TOUCH_DELAY_MS - 1L)
        assertTrue(h.engine.isPassThroughActive)
        assertEquals(0, h.host.flushPendingBoundsCount)

        h.scheduler.advanceBy(1L)
        assertFalse(h.engine.isPassThroughActive)
        assertFalse(h.engine.passThroughSynced)
        assertFalse(h.host.isPanelFlagNotTouchable)
        assertEquals(1, h.host.flushPendingBoundsCount)
        assertEquals(0, h.scheduler.pendingCount())
    }

    @Test
    fun consecutivePassThroughCancels20msRestoreAndSkips50msDelayWhenSynced() {
        val h = newHarness()
        val inside = floatArrayOf(500f, 900f)
        h.host.insidePanelPredicate = { true }

        h.engine.dispatch("tap-1", inside, inside, expectedMs = 22L)
        h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
        assertEquals(listOf("tap-1"), h.executor.dispatched.map { it.gesture })
        h.executor.completeLast()

        // 10ms into the 20ms restore window, dispatch a second pass-through gesture
        h.scheduler.advanceBy(10L)
        assertTrue(h.engine.isPassThroughActive)
        assertTrue(h.engine.passThroughSynced)

        h.engine.dispatch("tap-2", inside, inside, expectedMs = 22L)
        // Must skip 50ms delay and dispatch immediately, without re-entering pass-through hook
        assertEquals(listOf("tap-1", "tap-2"), h.executor.dispatched.map { it.gesture })
        assertFalse(h.engine.hasPendingPassThrough)
        assertEquals(1, h.host.enterPassThroughCount)

        // Advance past original 20ms restore deadline -> must NOT prematurely restore while tap-2 is active
        h.scheduler.advanceBy(15L)
        assertTrue(h.engine.isPassThroughActive)
        assertTrue(h.host.isPanelFlagNotTouchable)

        // Complete tap-2 -> restores after its own 20ms timer
        h.executor.completeLast()
        h.scheduler.advanceBy(GestureQueueEngine.RESTORE_TOUCH_DELAY_MS)
        assertFalse(h.engine.isPassThroughActive)
        assertFalse(h.engine.passThroughSynced)

        // Detach clears passThroughSynced even if panel still non-touchable
        h.engine.dispatch("tap-3", inside, inside, expectedMs = 22L)
        h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
        h.executor.completeLast()
        assertTrue(h.engine.passThroughSynced)
        h.engine.onPanelDetachedForTransition()
        assertFalse(h.engine.passThroughSynced)
        h.engine.dispatch("tap-4", inside, inside, expectedMs = 22L)
        assertTrue(h.engine.hasPendingPassThrough)
    }

    @Test
    fun keepPassThroughAfterCompleteSupportsZeroGapContinuationAndRestoresImmediatelyOnNoContinuation() {
        val h = newHarness()
        val inside = floatArrayOf(500f, 900f)
        h.host.insidePanelPredicate = { true }

        // Part A: keepPassThroughAfterComplete = true + dispatchFront continuation preempts queued gesture
        h.engine.dispatch(
            gesture = "drag-hold",
            checkPoints = inside,
            startPoints = inside,
            expectedMs = 300L,
            keepPassThroughAfterComplete = true,
            onComplete = {
                h.engine.dispatchFront(
                    gesture = "drag-move",
                    checkPoints = inside,
                    startPoints = inside,
                    expectedMs = 200L,
                    keepPassThroughAfterComplete = false,
                )
            },
        )
        // Enqueue a regular tap behind drag-hold
        h.engine.dispatch("regular-after", inside, inside, expectedMs = 22L)

        h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
        assertEquals(listOf("drag-hold"), h.executor.dispatched.map { it.gesture })

        // Complete hold -> drag-move must jump ahead of regular-after with ZERO delay and ZERO touchable flicker
        h.host.events.clear()
        h.executor.completeLast()
        assertEquals(listOf("drag-hold", "drag-move"), h.executor.dispatched.map { it.gesture })
        assertTrue(h.engine.isPassThroughActive)
        assertFalse(h.engine.hasPendingPassThrough)
        assertFalse(h.host.events.contains("setOverlayTouchable(true)"))

        // Complete drag-move -> regular-after drains immediately next
        h.executor.completeLast()
        assertEquals(listOf("drag-hold", "drag-move", "regular-after"), h.executor.dispatched.map { it.gesture })
        h.executor.completeLast()
        h.scheduler.advanceBy(GestureQueueEngine.RESTORE_TOUCH_DELAY_MS)
        assertFalse(h.engine.isPassThroughActive)

        // Part B: keepPassThroughAfterComplete = true, but onComplete fails to enqueue continuation -> immediate restore (no leak!)
        h.host.flushPendingBoundsCount = 0
        h.engine.dispatch(
            gesture = "drag-hold-orphan",
            checkPoints = inside,
            startPoints = inside,
            expectedMs = 200L,
            keepPassThroughAfterComplete = true,
            onComplete = { /* intentionally no continuation */ },
        )
        h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
        h.executor.completeLast()
        assertFalse(h.engine.isPassThroughActive)
        assertFalse(h.host.isPanelFlagNotTouchable)
        assertEquals(1, h.host.flushPendingBoundsCount)
        assertEquals(0, h.scheduler.pendingCount())
    }

    @Test
    fun watchdogTimeoutUnlocksDeadlockRestoresTouchabilityAndRejectsStaleCallbacks() {
        val h = newHarness()
        val inside = floatArrayOf(500f, 900f)
        val outside = floatArrayOf(10f, 10f)
        h.host.insidePanelPredicate = { pts -> pts[0] >= 400f }

        var staleCompletedCalled = false
        var secondCompletedCalled = false
        h.engine.dispatch("stuck-1", inside, inside, expectedMs = 500L, onComplete = { staleCompletedCalled = true })
        h.engine.dispatch("next-2", outside, outside, expectedMs = 100L, onComplete = { secondCompletedCalled = true })

        val timeoutMs = resolveGestureWatchdogTimeoutMs(
            expectedMs = 500L,
            needsPassThrough = true,
            passThroughDelayMs = GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS,
        )
        h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
        assertEquals(listOf("stuck-1"), h.executor.dispatched.map { it.gesture })
        val stuckCall = h.executor.dispatched[0]

        // Just before watchdog timeout: still stuck
        h.scheduler.advanceBy(timeoutMs - GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS - 1L)
        assertEquals(1, h.executor.dispatched.size)
        assertTrue(h.engine.isPassThroughActive)

        // Watchdog fires: restores touchability and drains next-2
        h.scheduler.advanceBy(1L)
        assertFalse(h.engine.isPassThroughActive)
        assertFalse(h.host.isPanelFlagNotTouchable)
        assertEquals(listOf("stuck-1", "next-2"), h.executor.dispatched.map { it.gesture })

        // Late callbacks from old generation must be completely ignored
        stuckCall.onCompleted()
        stuckCall.onCancelled()
        assertFalse(staleCompletedCalled)
        assertTrue(h.engine.isDispatching)
        assertEquals(0, h.host.blockedCount)

        // New gesture completes normally
        h.executor.completeLast()
        assertTrue(secondCompletedCalled)
        assertFalse(h.engine.isDispatching)
        assertEquals(0, h.scheduler.pendingCount())
    }

    @Test
    fun resetStateClearQueueCancelsAllTimersUnlocksAndIgnoresLateCallbacks() {
        val h = newHarness()
        val inside = floatArrayOf(500f, 900f)
        h.host.insidePanelPredicate = { true }

        var lateCompleteCalled = false
        var lateCancelCalled = false
        h.engine.dispatch(
            "g1",
            inside,
            inside,
            expectedMs = 100L,
            isShortTap = true,
            tapX = 500f,
            tapY = 900f,
            onComplete = { lateCompleteCalled = true },
            onCancel = { lateCancelCalled = true },
        )
        h.engine.dispatch("g2", inside, inside, expectedMs = 100L)

        // Dispatch g1 into executor
        h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
        val g1Call = h.executor.dispatched.single()

        // Also record a cancelled tap scenario before resetting? Check clean reset directly:
        h.engine.resetState(clearQueue = true)

        assertFalse(h.engine.isDispatching)
        assertFalse(h.engine.hasPendingPassThrough)
        assertFalse(h.engine.isPassThroughActive)
        assertFalse(h.engine.passThroughSynced)
        assertFalse(h.host.isPanelFlagNotTouchable)
        assertEquals(0, h.engine.queueSize)
        assertEquals(0, h.engine.cancelledTapCount)
        assertEquals(0, h.scheduler.pendingCount())

        // Late callbacks after reset must be ignored
        g1Call.onCompleted()
        g1Call.onCancelled()
        assertFalse(lateCompleteCalled)
        assertFalse(lateCancelCalled)
        assertEquals(0, h.host.blockedCount)
        assertEquals(1, h.executor.dispatched.size)
    }

    @Test
    fun onPanelRemovedDuring50msPassThroughWaitUnlocksAndRedrainsQueuedGestures() {
        val h = newHarness()
        val inside = floatArrayOf(500f, 900f)
        val outside = floatArrayOf(10f, 10f)
        h.host.insidePanelPredicate = { pts -> pts[0] >= 400f }

        h.engine.dispatch("pending-inside", inside, inside, expectedMs = 22L)
        h.engine.dispatch("queued-outside", outside, outside, expectedMs = 22L)

        assertTrue(h.engine.isDispatching)
        assertTrue(h.engine.hasPendingPassThrough)
        assertTrue(h.engine.isPassThroughActive)
        assertEquals(0, h.executor.dispatched.size)

        // Panel is removed mid-way through 50ms wait
        h.scheduler.advanceBy(20L)
        h.host.hasPanelWindow = false
        h.engine.onPanelRemoved()

        // Must immediately unlock isDispatching and clear pass-through state
        assertFalse(h.engine.isDispatching)
        assertFalse(h.engine.hasPendingPassThrough)
        assertFalse(h.engine.isPassThroughActive)
        assertFalse(h.engine.passThroughSynced)
        assertNull(h.engine.activeGestureStartPoints)

        // Advance past original 50ms: cancelled pending-inside must NEVER run, while posted drain runs queued-outside
        h.scheduler.runPosted()
        assertEquals(listOf("queued-outside"), h.executor.dispatched.map { it.gesture })
        assertTrue(h.engine.isDispatching)

        h.executor.completeLast()
        assertFalse(h.engine.isDispatching)
        assertEquals(0, h.scheduler.pendingCount())
    }

    @Test
    fun api33PinholeFastPathUsesZeroDelayWhenSettledAndRemainingSettleDelayWhenFresh() {
        val h = newHarness()
        val inside = floatArrayOf(500f, 900f)
        h.host.isApi33FullPanelVisible = true
        h.host.insidePanelPredicate = { true }
        h.host.coveredByPinholePredicate = { true }

        // Case 1: pinhole already settled (committed 100ms ago) -> immediate zero-delay dispatch, NO FLAG_NOT_TOUCHABLE
        h.host.pinholeLastCommitUptimeMs = h.clock.nowMs - 100L
        h.engine.dispatch("pinhole-settled", inside, inside, expectedMs = 22L)

        assertEquals(listOf("pinhole-settled"), h.executor.dispatched.map { it.gesture })
        assertFalse(h.engine.isPassThroughActive)
        assertFalse(h.host.isPanelFlagNotTouchable)
        assertEquals(0, h.host.enterPassThroughCount)
        assertTrue(h.host.flushPinholeCount >= 1)
        h.executor.completeLast()

        // Case 2: pinhole committed 12ms ago -> waits exactly PINHOLE_SYNC_SETTLE_MS - 12ms (20ms), still NO FLAG_NOT_TOUCHABLE
        val elapsedMs = 12L
        val expectedSettleMs = PINHOLE_SYNC_SETTLE_MS - elapsedMs
        h.host.pinholeLastCommitUptimeMs = h.clock.nowMs - elapsedMs
        h.engine.dispatch("pinhole-fresh", inside, inside, expectedMs = 22L)

        assertEquals(1, h.executor.dispatched.size)
        assertTrue(h.engine.hasPendingPassThrough)
        assertFalse(h.engine.isPassThroughActive)
        assertFalse(h.host.isPanelFlagNotTouchable)

        h.scheduler.advanceBy(expectedSettleMs - 1L)
        assertEquals(1, h.executor.dispatched.size)

        h.scheduler.advanceBy(1L)
        assertEquals(listOf("pinhole-settled", "pinhole-fresh"), h.executor.dispatched.map { it.gesture })
        assertFalse(h.engine.hasPendingPassThrough)
        assertFalse(h.engine.isPassThroughActive)
        h.executor.completeLast()
        assertEquals(0, h.scheduler.pendingCount())
    }

    @Test
    fun queueOverflowEvictsOldestNonContinuationWhilePreservingContinuations() {
        val h = newHarness()
        val outside = floatArrayOf(10f, 10f)

        // Start active gesture g0
        h.engine.dispatch("g0", outside, outside)
        assertEquals(listOf("g0"), h.executor.dispatched.map { it.gesture })

        // Queue 7 regular gestures + 1 continuation at front (queue size == MAX_GESTURE_QUEUE_SIZE == 8)
        for (i in 1..7) {
            h.engine.dispatch("g$i", outside, outside)
        }
        h.engine.dispatchFront("cont-1", outside, outside)
        assertEquals(GestureQueueEngine.MAX_GESTURE_QUEUE_SIZE, h.engine.queueSize)

        // Enqueuing g8 must evict oldest non-continuation (g1), NOT cont-1
        h.engine.dispatch("g8", outside, outside)
        assertEquals(GestureQueueEngine.MAX_GESTURE_QUEUE_SIZE, h.engine.queueSize)

        // Drain everything and verify exact execution order
        repeat(GestureQueueEngine.MAX_GESTURE_QUEUE_SIZE + 1) {
            h.executor.completeLast()
        }
        assertEquals(
            listOf("g0", "cont-1", "g2", "g3", "g4", "g5", "g6", "g7", "g8"),
            h.executor.dispatched.map { it.gesture },
        )
    }

    @Test
    fun cancelledShortTapWhileTouchingOverlayRecordsForCoalescingWithoutBlockedFeedback() {
        val h = newHarness()
        val outside = floatArrayOf(10f, 10f)

        // Case 1: User is touching overlay -> cancelled short tap is recorded for coalescing, NO blocked shake/haptic
        h.host.userTouchingOverlay = true
        h.engine.dispatch(
            gesture = "short-tap",
            checkPoints = outside,
            startPoints = outside,
            expectedMs = 22L,
            isShortTap = true,
            isCoalescedReplay = false,
            tapX = 123f,
            tapY = 456f,
        )
        h.executor.cancelLast()
        assertEquals(1, h.engine.cancelledTapCount)
        assertEquals(0, h.host.blockedCount)

        // Case 2: Coalesced replay cancelled while touching -> NOT re-recorded (avoids replay loop)
        h.engine.dispatch(
            gesture = "coalesced-replay",
            checkPoints = outside,
            startPoints = outside,
            expectedMs = 89L,
            isShortTap = true,
            isCoalescedReplay = true,
            tapX = 123f,
            tapY = 456f,
        )
        h.executor.cancelLast()
        assertEquals(1, h.engine.cancelledTapCount)
        assertEquals(0, h.host.blockedCount)

        // Draining while still touching returns 0
        val outCoords = FloatArray(MAX_COALESCED_TAPS * 2)
        assertEquals(0, h.engine.drainCancelledTapsInto(outCoords, includeNewTap = true, newX = 200f, newY = 300f))
        assertEquals(1, h.engine.cancelledTapCount)

        // Once user lifts finger, draining coalesces cancelled tap + new tap
        h.host.userTouchingOverlay = false
        val drained = h.engine.drainCancelledTapsInto(outCoords, includeNewTap = true, newX = 200f, newY = 300f)
        assertEquals(2, drained)
        assertEquals(123f, outCoords[0], 0.001f)
        assertEquals(456f, outCoords[1], 0.001f)
        assertEquals(200f, outCoords[2], 0.001f)
        assertEquals(300f, outCoords[3], 0.001f)
        assertEquals(0, h.engine.cancelledTapCount)

        // Case 3: Cancelled while NOT touching overlay -> triggers blocked feedback and does NOT record tap
        h.engine.dispatch(
            gesture = "blocked-tap",
            checkPoints = outside,
            startPoints = outside,
            expectedMs = 22L,
            isShortTap = true,
            tapX = 300f,
            tapY = 400f,
        )
        h.executor.cancelLast()
        assertEquals(0, h.engine.cancelledTapCount)
        assertEquals(1, h.host.blockedCount)
    }

    @Test
    fun executorFailureRecoversImmediatelyAndPanelReattachClearsPassThroughState() {
        val h = newHarness()
        val inside = floatArrayOf(500f, 900f)
        val outside = floatArrayOf(10f, 10f)
        h.host.insidePanelPredicate = { pts -> pts[0] >= 400f }

        var failedCancelCount = 0
        h.executor.dispatchResult = { it != "fail-inside" }
        h.engine.dispatch("fail-inside", inside, inside, onCancel = { failedCancelCount++ })
        h.engine.dispatch("after-fail", outside, outside)

        h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
        assertEquals(1, failedCancelCount)
        assertFalse(h.engine.isPassThroughActive)
        assertEquals(listOf("fail-inside", "after-fail"), h.executor.dispatched.map { it.gesture })
        h.executor.completeLast()
        assertFalse(h.engine.isDispatching)

        // Verify onPanelReattached clears passThroughSynced & isPassThroughActive
        h.engine.setOverlayTouchable(false)
        assertTrue(h.engine.isPassThroughActive)
        h.engine.onPanelReattached()
        assertFalse(h.engine.isPassThroughActive)
        assertFalse(h.engine.passThroughSynced)
    }

    @Test
    fun emptyQueueWatchdogTimeoutInvalidatesLateCompletionAndCancelAcrossDirectPassThroughAndPinhole() {
        val outside = floatArrayOf(10f, 10f)
        val inside = floatArrayOf(500f, 900f)

        // 1. Direct dispatch path (outside panel)
        run {
            val h = newHarness()
            var continuationDispatched = false
            var cancelCallbackCount = 0
            h.engine.dispatch(
                gesture = "direct-hold",
                checkPoints = outside,
                startPoints = outside,
                expectedMs = 300L,
                isShortTap = true,
                tapX = 10f,
                tapY = 10f,
                onCancel = { cancelCallbackCount++ },
                onComplete = {
                    continuationDispatched = true
                    h.engine.dispatchFront("direct-cont", outside, outside)
                },
            )
            assertEquals(1, h.executor.dispatched.size)
            val call = h.executor.dispatched.single()

            val timeoutMs = resolveGestureWatchdogTimeoutMs(
                expectedMs = 300L,
                needsPassThrough = false,
                passThroughDelayMs = GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS,
            )
            h.scheduler.advanceBy(timeoutMs)
            assertFalse(h.engine.isDispatching)
            assertEquals(0, h.engine.queueSize)

            // Late completion on empty queue must NOT run continuation
            call.onCompleted()
            assertFalse("Direct watchdog timeout must invalidate late onCompleted", continuationDispatched)
            assertEquals(listOf("direct-hold"), h.executor.dispatched.map { it.gesture })

            // Late cancellation on empty queue must NOT record cancelled tap for replay or trigger blocked feedback
            h.host.userTouchingOverlay = true
            call.onCancelled()
            h.host.userTouchingOverlay = false
            call.onCancelled()
            assertEquals(0, cancelCallbackCount)
            assertEquals(0, h.engine.cancelledTapCount)
            assertEquals(0, h.host.blockedCount)
            val coords = FloatArray(MAX_COALESCED_TAPS * 2)
            assertEquals(0, h.engine.drainCancelledTapsInto(coords, includeNewTap = false))
        }

        // 2. Pass-through dispatch path (inside panel, legacy FLAG_NOT_TOUCHABLE)
        run {
            val h = newHarness()
            h.host.insidePanelPredicate = { true }
            var continuationDispatched = false
            var cancelCallbackCount = 0
            h.engine.dispatch(
                gesture = "pt-hold",
                checkPoints = inside,
                startPoints = inside,
                expectedMs = 300L,
                keepPassThroughAfterComplete = true,
                isShortTap = true,
                tapX = 500f,
                tapY = 900f,
                onCancel = { cancelCallbackCount++ },
                onComplete = {
                    continuationDispatched = true
                    h.engine.dispatchFront("pt-cont", inside, inside)
                },
            )
            h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
            assertEquals(1, h.executor.dispatched.size)
            val call = h.executor.dispatched.single()

            val timeoutMs = resolveGestureWatchdogTimeoutMs(
                expectedMs = 300L,
                needsPassThrough = true,
                passThroughDelayMs = GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS,
            )
            h.scheduler.advanceBy(timeoutMs - GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
            assertFalse(h.engine.isDispatching)
            assertFalse(h.engine.isPassThroughActive)
            assertFalse(h.host.isPanelFlagNotTouchable)

            // Late completion must NOT continue or re-enter pass-through
            call.onCompleted()
            assertFalse("Pass-through watchdog timeout must invalidate late onCompleted", continuationDispatched)
            assertEquals(listOf("pt-hold"), h.executor.dispatched.map { it.gesture })
            assertFalse(h.engine.isPassThroughActive)

            // Late cancellation must NOT record replay tap or trigger blocked feedback
            h.host.userTouchingOverlay = true
            call.onCancelled()
            h.host.userTouchingOverlay = false
            call.onCancelled()
            assertEquals(0, cancelCallbackCount)
            assertEquals(0, h.engine.cancelledTapCount)
            assertEquals(0, h.host.blockedCount)
        }

        // 3. Pinhole fast path (API 33+ full panel)
        run {
            val h = newHarness()
            h.host.isApi33FullPanelVisible = true
            h.host.insidePanelPredicate = { true }
            h.host.coveredByPinholePredicate = { true }
            h.host.pinholeLastCommitUptimeMs = h.clock.nowMs - 100L
            var continuationDispatched = false
            var cancelCallbackCount = 0
            h.engine.dispatch(
                gesture = "pinhole-hold",
                checkPoints = inside,
                startPoints = inside,
                expectedMs = 300L,
                isShortTap = true,
                tapX = 500f,
                tapY = 900f,
                onCancel = { cancelCallbackCount++ },
                onComplete = {
                    continuationDispatched = true
                    h.engine.dispatchFront("pinhole-cont", inside, inside)
                },
            )
            assertEquals(1, h.executor.dispatched.size)
            val call = h.executor.dispatched.single()

            val timeoutMs = resolveGestureWatchdogTimeoutMs(
                expectedMs = 300L,
                needsPassThrough = false,
                passThroughDelayMs = 0L,
            )
            h.scheduler.advanceBy(timeoutMs)
            assertFalse(h.engine.isDispatching)
            assertFalse(h.engine.isPassThroughActive)

            // Late completion must NOT continue
            call.onCompleted()
            assertFalse("Pinhole watchdog timeout must invalidate late onCompleted", continuationDispatched)
            assertEquals(listOf("pinhole-hold"), h.executor.dispatched.map { it.gesture })

            // Late cancellation must NOT record replay tap or trigger blocked feedback
            h.host.userTouchingOverlay = true
            call.onCancelled()
            h.host.userTouchingOverlay = false
            call.onCancelled()
            assertEquals(0, cancelCallbackCount)
            assertEquals(0, h.engine.cancelledTapCount)
            assertEquals(0, h.host.blockedCount)
        }
    }

    @Test
    fun duplicateLateCallbacksAfterTerminalEventOnEmptyQueueAreIgnored() {
        val h = newHarness()
        val outside = floatArrayOf(10f, 10f)
        var completeCount = 0
        var cancelCount = 0

        h.engine.dispatch(
            gesture = "tap-once",
            checkPoints = outside,
            startPoints = outside,
            isShortTap = true,
            tapX = 10f,
            tapY = 10f,
            onComplete = { completeCount++ },
            onCancel = { cancelCount++ },
        )
        val call = h.executor.dispatched.single()

        call.onCompleted()
        // Duplicate completion and late cancel after completion must be ignored
        call.onCompleted()
        h.host.userTouchingOverlay = true
        call.onCancelled()
        h.host.userTouchingOverlay = false
        call.onCancelled()

        assertEquals(1, completeCount)
        assertEquals(0, cancelCount)
        assertEquals(0, h.engine.cancelledTapCount)
        assertEquals(0, h.host.blockedCount)
    }

    @Test
    fun passThroughAbortsInjectionWhenFlagFailedAndRequestsRebuildWhenTouchRestoreExhausted() {
        val clock = FakeClock(2_000L)
        val scheduler = FakeScheduler(clock)
        val executor = FakeExecutor()
        val flagMask = 0x10
        var windowFlags = 0
        var remainingWmFailures = 0
        var rebuildRequests = 0
        var flushBoundsCount = 0

        val flagController = OverlayTouchableFlagController(
            scheduler = scheduler,
            flagNotTouchableMask = flagMask,
            maxRetries = 3,
            hasWindow = { true },
            isAttached = { true },
            readFlags = { windowFlags },
            writeFlags = { windowFlags = it },
            updateWindowLayout = {
                if (remainingWmFailures > 0) {
                    remainingWmFailures--
                    false
                } else {
                    true
                }
            },
            onUpdateSucceeded = {},
            onRequestPanelRebuild = { rebuildRequests++ },
        )

        val host = object : GestureQueueHost {
            override val isCleanedUp: Boolean = false
            override val isApi33FullPanelVisible: Boolean = false
            override val hasPanelWindow: Boolean = true
            override val isPanelFlagNotTouchable: Boolean
                get() = (windowFlags and flagMask) != 0
            override val pinholeLastCommitUptimeMs: Long = 0L

            override fun isUserTouchingOverlay(): Boolean = false
            override fun isAnyPointInsidePanel(points: FloatArray): Boolean = points[0] >= 400f
            override fun flushPinholeRegionNow(force: Boolean) {}
            override fun scheduleTouchableRegionUpdate() {}
            override fun areStartPointsCoveredByPinhole(startPoints: FloatArray): Boolean = false
            override fun onEnterPassThrough() {}
            override fun setOverlayTouchable(touchable: Boolean) {
                flagController.apply(touchable)
            }
            override fun flushPendingBoundsRebuild() {
                flushBoundsCount++
            }
            override fun onGestureCancelledWhileNotTouching() {}
        }

        val engine = GestureQueueEngine(host, executor, scheduler, clock)
        val inside = floatArrayOf(500f, 900f)
        val outside = floatArrayOf(10f, 10f)

        // 1. All WindowManager retries fail when entering pass-through:
        //    FLAG_NOT_TOUCHABLE is rolled back, so at 50ms runDispatch MUST abort injection,
        //    run onCancel, clean up pass-through, and drain the next gesture without rebuilding.
        remainingWmFailures = 10
        var insideCancelCount = 0
        var insideCompleteCount = 0
        var outsideCompleteCount = 0
        engine.dispatch(
            gesture = "inside-wm-fail",
            checkPoints = inside,
            startPoints = inside,
            onCancel = { insideCancelCount++ },
            onComplete = { insideCompleteCount++ },
        )
        engine.dispatch(
            gesture = "outside-next",
            checkPoints = outside,
            startPoints = outside,
            onComplete = { outsideCompleteCount++ },
        )

        scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
        assertEquals(listOf("outside-next"), executor.dispatched.map { it.gesture })
        assertEquals(1, insideCancelCount)
        assertEquals(0, insideCompleteCount)
        assertFalse(engine.isPassThroughActive)
        assertFalse(engine.passThroughSynced)
        assertEquals(0, windowFlags and flagMask)
        assertEquals(0, rebuildRequests)

        executor.completeLast()
        assertEquals(1, outsideCompleteCount)
        assertFalse(engine.isDispatching)
        assertEquals(1, flushBoundsCount)

        // 2. Entering pass-through succeeds, gesture completes, then restoring touchable exhausts all retries:
        //    must request a single panel rebuild to prevent permanent pass-through lockup.
        remainingWmFailures = 0
        engine.dispatch("inside-ok", inside, inside, expectedMs = 22L)
        scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
        assertEquals(listOf("outside-next", "inside-ok"), executor.dispatched.map { it.gesture })
        assertEquals(flagMask, windowFlags and flagMask)

        remainingWmFailures = 10
        executor.completeLast()
        scheduler.advanceBy(GestureQueueEngine.RESTORE_TOUCH_DELAY_MS)
        assertFalse(engine.isPassThroughActive)
        assertFalse(flagController.isRetryScheduled)
        assertEquals(flagMask, windowFlags and flagMask)
        assertEquals("Exhausted touchable restore must request a single panel rebuild", 1, rebuildRequests)
    }

    @Test
    fun releaseContinuationStaysAheadOfQueuedTapAndCannotRestartAfterCancel() {
        for (cancelMove in listOf(true, false)) {
            val h = newHarness()
            val start = floatArrayOf(500f, 900f)
            h.host.insidePanelPredicate = { true }
            h.engine.dispatch("down", start, start, expectedMs = 1L, keepPassThroughAfterComplete = true) {
                h.engine.dispatchFront("move", start, start, expectedMs = 3250L, keepPassThroughAfterComplete = true) {
                    h.engine.dispatchFront("settle", start, start, expectedMs = 96L)
                }
            }
            h.engine.dispatch("tap", start, start)
            h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
            h.executor.completeLast()
            val move = h.executor.dispatched.last()
            assertEquals("move", move.gesture)
            h.scheduler.advanceBy(3000L)
            assertTrue(h.engine.isDispatching)
            if (cancelMove) {
                move.onCancelled()
                move.onCompleted()
                h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
                assertEquals(listOf("down", "move", "tap"), h.executor.dispatched.map { it.gesture })
            } else {
                move.onCompleted()
                assertTrue(h.engine.isPassThroughActive)
                assertEquals("settle", h.executor.dispatched.last().gesture)
                h.executor.completeLast()
                assertEquals(listOf("down", "move", "settle", "tap"), h.executor.dispatched.map { it.gesture })
            }
            h.executor.completeLast()
            h.scheduler.advanceBy(GestureQueueEngine.RESTORE_TOUCH_DELAY_MS)
            assertFalse(h.engine.isBusy)
            assertFalse(h.engine.isPassThroughActive)
        }
    }

    @Test
    fun lateDualCallbacksAfterRebuildCannotAdvanceOrCancelANewGesture() {
        val points = floatArrayOf(320f, 500f, 680f, 500f)
        for (passThrough in listOf(false, true)) {
            val h = newHarness()
            h.host.insidePanelPredicate = { passThrough }
            h.engine.dispatch(
                "two-down", points, points, expectedMs = 100L,
                keepPassThroughAfterComplete = true, terminationGesture = { "two-up" },
            ) {
                h.engine.dispatchFront("stale-move", points, points, expectedMs = 200L)
            }
            h.engine.dispatch("queued", points, points)
            h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
            val old = h.executor.dispatched.single()
            h.engine.resetState(clearQueue = true)
            h.engine.onPanelDetachedForTransition()
            h.engine.onPanelRemoved()
            h.engine.resetState(clearQueue = true)
            h.engine.onPanelReattached()
            val lift = h.executor.dispatched.last()
            h.engine.dispatch("fresh", points, points)
            h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
            old.onCancelled()
            old.onCompleted()
            lift.onCompleted()
            lift.onCancelled()
            assertTrue(h.engine.isDispatching)
            assertEquals(passThrough, h.engine.isPassThroughActive)
            assertEquals(listOf("two-down", "two-up", "fresh"), h.executor.dispatched.map { it.gesture })
            h.executor.completeLast()
            h.scheduler.advanceBy(5000)
            assertFalse(h.engine.isBusy)
            assertFalse(h.engine.isPassThroughActive)
            assertEquals(0, h.host.blockedCount)
            assertEquals(0, h.scheduler.pendingCount())
        }
    }

    @Test
    fun interruptedOrTimedOutContinuationDispatchesTerminalLiftWithoutBusinessCallbacks() {
        val inside = floatArrayOf(500f, 900f)
        val outside = floatArrayOf(10f, 10f)

        // Case 1: Reset after dispatched willContinue stroke emits terminal lift and suppresses business onComplete
        run {
            val h = newHarness()
            var nextStageStarted = false
            h.engine.dispatch(
                gesture = "drag-hold",
                checkPoints = outside,
                startPoints = outside,
                expectedMs = 1L,
                keepPassThroughAfterComplete = true,
                terminationGesture = { "drag-hold-lift" },
                onComplete = { nextStageStarted = true },
            )
            assertEquals(listOf("drag-hold"), h.executor.dispatched.map { it.gesture })
            val holdCall = h.executor.dispatched.single()

            h.engine.resetState(clearQueue = true)
            assertEquals(listOf("drag-hold", "drag-hold-lift"), h.executor.dispatched.map { it.gesture })
            assertFalse(h.engine.isDispatching)
            assertFalse(h.engine.isPassThroughActive)

            // Late completion from interrupted hold must NOT trigger business nextStageStarted
            holdCall.onCompleted()
            assertFalse(nextStageStarted)
            assertEquals(2, h.executor.dispatched.size)
        }

        // Case 2: Reset BEFORE initial stroke reaches executor (still waiting in 50ms pass-through) must NOT lift
        run {
            val h = newHarness()
            h.host.insidePanelPredicate = { true }
            h.engine.dispatch(
                gesture = "pending-hold",
                checkPoints = inside,
                startPoints = inside,
                expectedMs = 1L,
                keepPassThroughAfterComplete = true,
                terminationGesture = { "pending-hold-lift" },
            )
            assertEquals(0, h.executor.dispatched.size)
            h.engine.resetState(clearQueue = true)
            assertEquals("Never-dispatched stroke must not emit a continuation lift", 0, h.executor.dispatched.size)
        }

        // Case 3: Watchdog timeout on dispatched willContinue stroke enters completion barrier:
        // next-tap MUST wait until stuck-move-lift completes (or barrier watchdog expires) before dispatching!
        run {
            val h = newHarness()
            h.engine.dispatch(
                gesture = "stuck-move",
                checkPoints = outside,
                startPoints = outside,
                expectedMs = 200L,
                keepPassThroughAfterComplete = true,
                terminationGesture = { "stuck-move-lift" },
            )
            h.engine.dispatch("next-tap", outside, outside, expectedMs = 22L)
            val timeoutMs = resolveGestureWatchdogTimeoutMs(
                expectedMs = 200L,
                needsPassThrough = false,
                passThroughDelayMs = GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS,
            )
            h.scheduler.advanceBy(timeoutMs)
            assertEquals(
                "next-tap must wait behind completion barrier while terminal lift runs",
                listOf("stuck-move", "stuck-move-lift"),
                h.executor.dispatched.map { it.gesture },
            )
            assertTrue(h.engine.isDispatching)
            // Once lift completes, next-tap drains cleanly
            h.executor.completeLast()
            assertEquals(
                listOf("stuck-move", "stuck-move-lift", "next-tap"),
                h.executor.dispatched.map { it.gesture },
            )
            h.executor.completeLast()
            assertFalse(h.engine.isBusy)
        }

        // Case 3b: Termination barrier watchdog releases next-tap even if lift callback is lost
        run {
            val h = newHarness()
            h.engine.dispatch(
                gesture = "stuck-move-2",
                checkPoints = outside,
                startPoints = outside,
                expectedMs = 200L,
                keepPassThroughAfterComplete = true,
                terminationGesture = { "stuck-move-2-lift" },
            )
            h.engine.dispatch("next-tap-2", outside, outside, expectedMs = 22L)
            val timeoutMs = resolveGestureWatchdogTimeoutMs(
                expectedMs = 200L,
                needsPassThrough = false,
                passThroughDelayMs = GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS,
            )
            h.scheduler.advanceBy(timeoutMs)
            assertEquals(listOf("stuck-move-2", "stuck-move-2-lift"), h.executor.dispatched.map { it.gesture })
            h.scheduler.advanceBy(GestureQueueEngine.TERMINATION_WATCHDOG_MS)
            assertEquals(
                listOf("stuck-move-2", "stuck-move-2-lift", "next-tap-2"),
                h.executor.dispatched.map { it.gesture },
            )
            h.executor.completeLast()
            assertFalse(h.engine.isBusy)
        }

        // Case 7: Continuation stage 2 failing synchronously (returning false or throwing) preserves stage 1 lift!
        for (throwInstead in listOf(false, true)) {
            val h = newHarness()
            var stage2Cancelled = false
            h.executor.dispatchResult = { g ->
                when (g) {
                    "stage-2-final" -> if (throwInstead) throw IllegalStateException("binder dead") else false
                    else -> true
                }
            }
            h.engine.dispatch(
                gesture = "stage-1-hold",
                checkPoints = outside,
                startPoints = outside,
                expectedMs = 1L,
                keepPassThroughAfterComplete = true,
                terminationGesture = { "stage-1-lift" },
                onComplete = {
                    h.engine.dispatchFront(
                        gesture = "stage-2-final",
                        checkPoints = outside,
                        startPoints = outside,
                        expectedMs = 96L,
                        keepPassThroughAfterComplete = false,
                        terminationGesture = null,
                        onCancel = { stage2Cancelled = true },
                    )
                },
            )
            h.engine.dispatch("after-tap", outside, outside, expectedMs = 22L)
            h.executor.completeLast()
            assertTrue(stage2Cancelled)
            assertEquals(
                "Failed stage-2 continuation must still restore and dispatch stage-1-lift before after-tap",
                listOf("stage-1-hold", "stage-2-final", "stage-1-lift"),
                h.executor.dispatched.map { it.gesture },
            )
            h.executor.completeLast()
            assertEquals(
                listOf("stage-1-hold", "stage-2-final", "stage-1-lift", "after-tap"),
                h.executor.dispatched.map { it.gesture },
            )
            h.executor.completeLast()
            assertFalse(h.engine.isBusy)
        }

        // Case 4: Panel removed while continuation stage 2 waits for pass-through after stage 1 completed -> lifts stage 1
        run {
            val h = newHarness()
            h.host.insidePanelPredicate = { true }
            h.engine.dispatch(
                gesture = "stage-1-hold",
                checkPoints = inside,
                startPoints = inside,
                expectedMs = 1L,
                keepPassThroughAfterComplete = true,
                terminationGesture = { "stage-1-lift" },
                onComplete = {
                    h.engine.onPanelDetachedForTransition()
                    h.engine.dispatchFront(
                        gesture = "stage-2-move",
                        checkPoints = inside,
                        startPoints = inside,
                        expectedMs = 200L,
                        keepPassThroughAfterComplete = false,
                    )
                },
            )
            h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
            h.executor.completeLast()
            // stage-2-move is now waiting in 50ms pass-through delay while stage-1-hold is still DOWN in OS
            assertTrue(h.engine.hasPendingPassThrough)
            h.host.hasPanelWindow = false
            h.engine.onPanelRemoved()
            assertEquals(listOf("stage-1-hold", "stage-1-lift"), h.executor.dispatched.map { it.gesture })
        }

        // Case 5: Cleanup (isCleanedUp == true) skips dispatching termination lift
        run {
            val h = newHarness()
            h.engine.dispatch(
                gesture = "hold",
                checkPoints = outside,
                startPoints = outside,
                expectedMs = 1L,
                keepPassThroughAfterComplete = true,
                terminationGesture = { "hold-lift" },
            )
            h.host.isCleanedUp = true
            h.engine.resetState(clearQueue = true)
            assertEquals(listOf("hold"), h.executor.dispatched.map { it.gesture })
        }

        // Case 6: Normal drag sequence finishing cleanly emits ZERO extra termination lifts
        run {
            val h = newHarness()
            h.engine.dispatch(
                gesture = "hold",
                checkPoints = outside,
                startPoints = outside,
                expectedMs = 1L,
                keepPassThroughAfterComplete = true,
                terminationGesture = { "hold-lift" },
                onComplete = {
                    h.engine.dispatchFront(
                        gesture = "move",
                        checkPoints = outside,
                        startPoints = outside,
                        expectedMs = 120L,
                        keepPassThroughAfterComplete = true,
                        terminationGesture = { "move-lift" },
                        onComplete = {
                            h.engine.dispatchFront(
                                gesture = "final-lift",
                                checkPoints = outside,
                                startPoints = outside,
                                expectedMs = 96L,
                                keepPassThroughAfterComplete = false,
                                terminationGesture = null,
                            )
                        },
                    )
                },
            )
            h.executor.completeLast()
            h.executor.completeLast()
            h.executor.completeLast()
            assertEquals(listOf("hold", "move", "final-lift"), h.executor.dispatched.map { it.gesture })
            assertFalse(h.engine.isBusy)
        }
    }

    @Test
    fun pinholePathHandlesCancellationDispatchFailureAndBarrierFailureCleanly() {
        val inside = floatArrayOf(500f, 900f)

        // 1. Pinhole dispatch cancelled while another gesture is queued -> handles cancel and drains next
        run {
            val h = newHarness()
            h.host.isApi33FullPanelVisible = true
            h.host.insidePanelPredicate = { true }
            h.host.coveredByPinholePredicate = { true }
            h.host.pinholeLastCommitUptimeMs = h.clock.nowMs - 100L
            var firstCancelled = 0
            h.engine.dispatch("p1", inside, inside, onCancel = { firstCancelled++ })
            h.engine.dispatch("p2", inside, inside)
            h.executor.cancelLast()
            assertEquals(1, firstCancelled)
            assertEquals(listOf("p1", "p2"), h.executor.dispatched.map { it.gesture })
            // Cancel p2 with empty queue -> schedules touchable region update and flushes bounds
            h.executor.cancelLast()
            assertFalse(h.engine.isBusy)
            assertTrue(h.host.scheduleTouchableRegionCount >= 1)
        }

        // 2. Pinhole dispatch fails synchronously (executor returns false) -> invokes onCancel and drains next
        run {
            val h = newHarness()
            h.host.isApi33FullPanelVisible = true
            h.host.insidePanelPredicate = { true }
            h.host.coveredByPinholePredicate = { true }
            h.host.pinholeLastCommitUptimeMs = h.clock.nowMs - 100L
            var failCancelCount = 0
            h.executor.dispatchResult = { false }
            h.engine.dispatch("p-fail", inside, inside, onCancel = { failCancelCount++ })
            assertEquals(1, failCancelCount)
            assertFalse(h.engine.isBusy)

            // Also cover failure when a follow-up gesture is queued behind a failing pinhole continuation
            h.executor.dispatchResult = { true }
            h.engine.dispatch(
                gesture = "p-hold",
                checkPoints = inside,
                startPoints = inside,
                keepPassThroughAfterComplete = true,
                terminationGesture = { "p-lift" },
            )
            h.engine.dispatchFront("p-cont-fail", inside, inside, onCancel = { failCancelCount++ })
            h.engine.dispatch("p-after", inside, inside)
            // Complete p-hold so drain starts p-cont-fail which synchronously fails -> triggers barrier p-lift -> p-after
            h.executor.dispatchResult = { g -> g != "p-cont-fail" }
            h.executor.completeLast()
            assertEquals(2, failCancelCount)
            while (h.engine.isDispatching) {
                h.executor.completeLast()
            }
            assertFalse(h.engine.isBusy)
        }

        // 3. Continuation termination barrier cancelled AND barrier dispatch failure both unlock cleanly
        run {
            val h = newHarness()
            val outside = floatArrayOf(10f, 10f)
            h.engine.dispatch(
                gesture = "hold-cancel-barrier",
                checkPoints = outside,
                startPoints = outside,
                keepPassThroughAfterComplete = true,
                terminationGesture = { "barrier-1" },
            )
            h.executor.completeLast()
            assertEquals(listOf("hold-cancel-barrier", "barrier-1"), h.executor.dispatched.map { it.gesture })
            // Cancel barrier-1 -> unlocks and schedules touchable region + bounds flush
            h.executor.cancelLast()
            assertFalse(h.engine.isBusy)
            assertTrue(h.host.scheduleTouchableRegionCount >= 1)

            // Barrier dispatch returns false -> unlocks synchronously without wedging queue
            h.engine.dispatch(
                gesture = "hold-fail-barrier",
                checkPoints = outside,
                startPoints = outside,
                keepPassThroughAfterComplete = true,
                terminationGesture = { "barrier-fail" },
            )
            h.executor.dispatchResult = { g -> g != "barrier-fail" }
            h.executor.completeLast()
            assertFalse(h.engine.isBusy)
        }
    }
}
