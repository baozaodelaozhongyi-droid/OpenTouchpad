package io.github.opentouchpad.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayWindowRecoveryEngineTest {

    private class FakeScheduler(var nowMs: Long = 1_000L) : GestureDispatchScheduler {
        private data class ScheduledTask(
            val runAtMs: Long,
            val seq: Long,
            val runnable: Runnable,
        )

        private var nextSeq = 0L
        private val tasks = mutableListOf<ScheduledTask>()
        val postedRunnables = mutableListOf<Runnable>()

        override fun post(r: Runnable) {
            postedRunnables += r
            tasks += ScheduledTask(nowMs, nextSeq++, r)
        }

        override fun postDelayed(r: Runnable, delayMs: Long) {
            postedRunnables += r
            tasks += ScheduledTask(nowMs + delayMs.coerceAtLeast(0L), nextSeq++, r)
        }

        override fun removeCallbacks(r: Runnable) {
            tasks.removeAll { it.runnable === r }
        }

        fun pendingCount(): Int = tasks.size

        fun advanceBy(deltaMs: Long) {
            val targetMs = nowMs + deltaMs.coerceAtLeast(0L)
            while (true) {
                val next = tasks
                    .filter { it.runAtMs <= targetMs }
                    .minWithOrNull(compareBy<ScheduledTask> { it.runAtMs }.thenBy { it.seq })
                    ?: break
                tasks.remove(next)
                if (next.runAtMs > nowMs) {
                    nowMs = next.runAtMs
                }
                next.runnable.run()
            }
            if (targetMs > nowMs) {
                nowMs = targetMs
            }
        }
    }

    private class MutableEnv(
        var destroyed: Boolean = false,
        var screenOff: Boolean = false,
        var landscapeAutoHidden: Boolean = false,
        var minimized: Boolean = false,
        var hideFloatingBall: Boolean = false,
        var interacting: Boolean = false,
        var hasPanelWindow: Boolean = false,
        var isFullPanelVisible: Boolean = false,
        var hasCursorWindow: Boolean = false,
    ) {
        fun snapshot() = OverlayRecoveryEnvironment(
            destroyed = destroyed,
            screenOff = screenOff,
            landscapeAutoHidden = landscapeAutoHidden,
            minimized = minimized,
            hideFloatingBall = hideFloatingBall,
            interacting = interacting,
            hasPanelWindow = hasPanelWindow,
            isFullPanelVisible = isFullPanelVisible,
            hasCursorWindow = hasCursorWindow,
        )
    }

    @Test
    fun fullPanelInitialFailureHidesOrphanCursorAndRecoversWithBoundedBackoff() {
        val scheduler = FakeScheduler()
        val env = MutableEnv(hasPanelWindow = false, isFullPanelVisible = false, hasCursorWindow = true)
        var hideOrphanCalls = 0
        var panelAttempts = 0

        val engine = OverlayWindowRecoveryEngine(
            scheduler = scheduler,
            readEnvironment = { env.snapshot() },
            onRecoverPanel = {
                panelAttempts++
                if (panelAttempts >= 2) {
                    env.hasPanelWindow = true
                    env.isFullPanelVisible = true
                    true
                } else {
                    false
                }
            },
            onRecoverCursor = { false },
            onHideOrphanCursor = { hideOrphanCalls++ },
        )

        // Initial full-panel failure hides orphan cursor and schedules retry #1 at +150ms
        engine.onFailure(OverlayRecoveryTarget.PANEL)
        assertEquals(1, hideOrphanCalls)
        assertTrue(engine.isScheduled(OverlayRecoveryTarget.PANEL))
        assertEquals(1, scheduler.pendingCount())

        // Duplicate onFailure while already scheduled does NOT schedule duplicate timers
        engine.onFailure(OverlayRecoveryTarget.PANEL)
        assertEquals(1, scheduler.pendingCount())

        // Retry #1 at +150ms fails -> hides orphan cursor again and schedules retry #2 at +350ms
        scheduler.advanceBy(149L)
        assertEquals(0, panelAttempts)
        scheduler.advanceBy(1L)
        assertEquals(1, panelAttempts)
        assertEquals(1, engine.attemptsUsed(OverlayRecoveryTarget.PANEL))
        assertTrue(engine.isScheduled(OverlayRecoveryTarget.PANEL))

        // Retry #2 at +350ms succeeds -> resets attempt budget and clears timers
        scheduler.advanceBy(349L)
        assertEquals(1, panelAttempts)
        scheduler.advanceBy(1L)
        assertEquals(2, panelAttempts)
        assertEquals(0, engine.attemptsUsed(OverlayRecoveryTarget.PANEL))
        assertFalse(engine.isPending(OverlayRecoveryTarget.PANEL))
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun persistentFailuresStopAtMaxRetryBudgetWithNoInfiniteRetries() {
        val scheduler = FakeScheduler()
        val env = MutableEnv(hasPanelWindow = false, isFullPanelVisible = false)
        var panelAttempts = 0

        val engine = OverlayWindowRecoveryEngine(
            scheduler = scheduler,
            readEnvironment = { env.snapshot() },
            onRecoverPanel = {
                panelAttempts++
                false
            },
            onRecoverCursor = { false },
        )

        engine.onFailure(OverlayRecoveryTarget.PANEL)
        scheduler.advanceBy(10_000L)
        assertEquals(engine.maxRetryAttempts, panelAttempts)
        assertEquals(engine.maxRetryAttempts, engine.attemptsUsed(OverlayRecoveryTarget.PANEL))
        assertFalse(engine.isPending(OverlayRecoveryTarget.PANEL))
        assertEquals(0, scheduler.pendingCount())

        // Further failure without a new explicit lifecycle attempt does NOT restart infinite loop
        engine.onFailure(OverlayRecoveryTarget.PANEL)
        assertEquals(0, scheduler.pendingCount())

        // A fresh non-recovery attempt resets the retry budget
        engine.onBeginAttempt(OverlayRecoveryTarget.PANEL, fromRecovery = false)
        assertEquals(0, engine.attemptsUsed(OverlayRecoveryTarget.PANEL))
    }

    @Test
    fun floatingBallAndCursorRaiseReattachFailuresRecoverWithoutDuplicateWindowsOrOrphanCursor() {
        val scheduler = FakeScheduler()
        val env = MutableEnv(minimized = true, hideFloatingBall = false, hasPanelWindow = false)
        var ballAttempts = 0
        var cursorAttempts = 0

        val engine = OverlayWindowRecoveryEngine(
            scheduler = scheduler,
            readEnvironment = { env.snapshot() },
            onRecoverPanel = {
                ballAttempts++
                env.hasPanelWindow = true
                true
            },
            onRecoverCursor = {
                cursorAttempts++
                env.hasCursorWindow = true
                true
            },
        )

        // 1. Floating ball attach failure recovers after backoff
        engine.onFailure(OverlayRecoveryTarget.PANEL)
        scheduler.advanceBy(150L)
        assertEquals(1, ballAttempts)
        assertTrue(env.hasPanelWindow)

        // 2. Cursor recovery is rejected while minimized (no orphan cursor!)
        env.hasCursorWindow = false
        engine.onFailure(OverlayRecoveryTarget.CURSOR)
        assertFalse(engine.isPending(OverlayRecoveryTarget.CURSOR))
        assertEquals(0, scheduler.pendingCount())

        // 3. Full panel visible -> cursor raise/reattach failure recovers cleanly
        env.minimized = false
        env.isFullPanelVisible = true
        env.hasCursorWindow = false
        engine.onFailure(OverlayRecoveryTarget.CURSOR)
        assertTrue(engine.isScheduled(OverlayRecoveryTarget.CURSOR))
        scheduler.advanceBy(150L)
        assertEquals(1, cursorAttempts)
        assertTrue(env.hasCursorWindow)

        // 4. If cursor is already attached before timer fires, NO duplicate window is created
        env.hasCursorWindow = false
        engine.onFailure(OverlayRecoveryTarget.CURSOR)
        assertTrue(engine.isScheduled(OverlayRecoveryTarget.CURSOR))
        env.hasCursorWindow = true // externally attached before timer runs
        scheduler.advanceBy(150L)
        assertEquals("Must not recreate cursor when already attached", 1, cursorAttempts)
        assertFalse(engine.isPending(OverlayRecoveryTarget.CURSOR))
    }

    @Test
    fun respectsLandscapeHideHideBallScreenOffDestroyActiveInteractionAndIgnoresStaleCallbacks() {
        val scheduler = FakeScheduler()
        val env = MutableEnv(hasPanelWindow = false, isFullPanelVisible = false)
        var panelAttempts = 0
        var cursorAttempts = 0

        val engine = OverlayWindowRecoveryEngine(
            scheduler = scheduler,
            readEnvironment = { env.snapshot() },
            onRecoverPanel = {
                panelAttempts++
                env.hasPanelWindow = true
                env.isFullPanelVisible = !env.minimized
                true
            },
            onRecoverCursor = {
                cursorAttempts++
                env.hasCursorWindow = true
                true
            },
        )

        // 1. Landscape auto-hidden -> refuses scheduling
        env.landscapeAutoHidden = true
        engine.onFailure(OverlayRecoveryTarget.PANEL)
        assertFalse(engine.isPending(OverlayRecoveryTarget.PANEL))
        env.landscapeAutoHidden = false

        // 2. Minimized + hideFloatingBall -> refuses scheduling
        env.minimized = true
        env.hideFloatingBall = true
        engine.onFailure(OverlayRecoveryTarget.PANEL)
        assertFalse(engine.isPending(OverlayRecoveryTarget.PANEL))
        env.minimized = false
        env.hideFloatingBall = false

        // 3. Screen off -> refuses scheduling; recoverMissingOnResume on screen-on recovers panel & cursor
        env.screenOff = true
        engine.onFailure(OverlayRecoveryTarget.PANEL)
        assertFalse(engine.isPending(OverlayRecoveryTarget.PANEL))
        env.screenOff = false
        engine.recoverMissingOnResume()
        assertEquals(1, panelAttempts)
        assertEquals(1, cursorAttempts)
        assertTrue(env.hasPanelWindow)
        assertTrue(env.hasCursorWindow)

        // 4. Active interaction -> defers cleanly without spinning timers; onInteractionIdle resumes
        env.hasCursorWindow = false
        env.interacting = true
        engine.onFailure(OverlayRecoveryTarget.CURSOR)
        assertFalse(engine.isScheduled(OverlayRecoveryTarget.CURSOR))
        assertTrue(engine.isDeferredUntilIdle(OverlayRecoveryTarget.CURSOR))
        assertEquals(0, scheduler.pendingCount())

        // Still interacting -> onInteractionIdle does nothing
        engine.onInteractionIdle()
        assertTrue(engine.isDeferredUntilIdle(OverlayRecoveryTarget.CURSOR))
        assertEquals(0, scheduler.pendingCount())

        // Interaction ends -> resumes delayed recovery
        env.interacting = false
        engine.onInteractionIdle()
        assertFalse(engine.isDeferredUntilIdle(OverlayRecoveryTarget.CURSOR))
        assertTrue(engine.isScheduled(OverlayRecoveryTarget.CURSOR))
        val scheduledTask = scheduler.postedRunnables.last()
        scheduler.advanceBy(150L)
        assertEquals(2, cursorAttempts)

        // 5. Stale runnable invoked late after recovery succeeded -> completely ignored
        env.hasCursorWindow = false
        scheduledTask.run()
        assertEquals("Stale callback must be ignored", 2, cursorAttempts)

        // 6. Timer fires while user started interacting mid-delay -> defers without consuming attempt
        engine.onFailure(OverlayRecoveryTarget.CURSOR)
        env.interacting = true
        scheduler.advanceBy(150L)
        assertEquals(2, cursorAttempts)
        assertEquals(0, engine.attemptsUsed(OverlayRecoveryTarget.CURSOR))
        assertTrue(engine.isDeferredUntilIdle(OverlayRecoveryTarget.CURSOR))

        // 7. Destroy cancels everything and permanently blocks future recovery & stale callbacks
        env.interacting = false
        engine.onInteractionIdle()
        val preDestroyTask = scheduler.postedRunnables.last()
        engine.destroy()
        assertEquals(0, scheduler.pendingCount())
        assertFalse(engine.isPending(OverlayRecoveryTarget.CURSOR))
        preDestroyTask.run()
        engine.onFailure(OverlayRecoveryTarget.CURSOR)
        engine.onInteractionIdle()
        engine.recoverMissingOnResume()
        scheduler.advanceBy(5_000L)
        assertEquals(2, cursorAttempts)
    }

    @Test
    fun recoveryTimerCoversResumeFailureScreenOffAlreadyAttachedIneligibleAndPostFailureDeferral() {
        val scheduler = FakeScheduler()
        val env = MutableEnv(
            hasPanelWindow = false,
            hasCursorWindow = false,
            isFullPanelVisible = true,
        )
        var panelResult = false
        var cursorResult = false
        var panelCalls = 0
        var cursorCalls = 0
        val engine = OverlayWindowRecoveryEngine(
            scheduler = scheduler,
            readEnvironment = { env.snapshot() },
            onRecoverPanel = {
                panelCalls++
                if (panelResult) env.hasPanelWindow = true
                panelResult
            },
            onRecoverCursor = {
                cursorCalls++
                if (cursorResult) env.hasCursorWindow = true
                cursorResult
            },
            onHideOrphanCursor = {},
            retryDelaysMs = longArrayOf(100L, 100L),
        )

        // 1. recoverMissingOnResume failure schedules retries for both panel and cursor
        engine.recoverMissingOnResume()
        assertEquals(1, panelCalls)
        assertEquals(1, cursorCalls)
        assertTrue(engine.isScheduled(OverlayRecoveryTarget.PANEL))
        assertTrue(engine.isScheduled(OverlayRecoveryTarget.CURSOR))

        // 2. Screen turns off before timer fires -> timer cancels cleanly
        env.screenOff = true
        scheduler.advanceBy(100L)
        assertFalse(engine.isPending(OverlayRecoveryTarget.PANEL))
        assertFalse(engine.isPending(OverlayRecoveryTarget.CURSOR))
        env.screenOff = false

        // 3. Panel attaches before scheduled timer runs -> timer calls onSucceeded cleanly
        engine.onFailure(OverlayRecoveryTarget.PANEL)
        env.hasPanelWindow = true
        scheduler.advanceBy(100L)
        assertFalse(engine.isPending(OverlayRecoveryTarget.PANEL))

        // 4. Cursor becomes ineligible (minimized=true) while deferred or scheduled -> cancels cleanly
        env.hasCursorWindow = false
        env.interacting = true
        engine.onFailure(OverlayRecoveryTarget.CURSOR)
        assertTrue(engine.isDeferredUntilIdle(OverlayRecoveryTarget.CURSOR))
        env.minimized = true
        env.interacting = false
        engine.onInteractionIdle()
        assertFalse(engine.isPending(OverlayRecoveryTarget.CURSOR))

        env.minimized = false
        engine.onFailure(OverlayRecoveryTarget.CURSOR)
        env.minimized = true
        scheduler.advanceBy(100L)
        assertFalse(engine.isPending(OverlayRecoveryTarget.CURSOR))

        // 5. Post-failure interaction starts during onRecoverCursor -> sets deferredUntilIdle cleanly
        env.minimized = false
        val deferEngine = OverlayWindowRecoveryEngine(
            scheduler = scheduler,
            readEnvironment = { env.snapshot() },
            onRecoverPanel = { true },
            onRecoverCursor = {
                env.interacting = true
                false
            },
            onHideOrphanCursor = {},
            retryDelaysMs = longArrayOf(100L, 100L),
        )
        deferEngine.onFailure(OverlayRecoveryTarget.CURSOR)
        scheduler.advanceBy(100L)
        assertTrue(deferEngine.isDeferredUntilIdle(OverlayRecoveryTarget.CURSOR))
    }
}
