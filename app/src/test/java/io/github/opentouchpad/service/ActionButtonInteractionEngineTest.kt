package io.github.opentouchpad.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionButtonInteractionEngineTest {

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

    private class FakeButtonHost(override val presses: ActiveButtonPresses = ActiveButtonPresses()) : ActionButtonInteractionHost {
        override var isPassThroughActive: Boolean = false
        override var isLongPressCustomizeEnabled: Boolean = true
        override var longPressCustomizeHoldMs: Long = 500L
        override var isButtonActive: Boolean = true

        lateinit var engine: ActionButtonInteractionEngine
        var onClickListenerAttached: Boolean = true

        val downCount: Int get() = presses.size
        var pressedVisual: Boolean = false
        var releaseVisualCount: Int = 0
        var performClickCount: Int = 0
        var longPressCount: Int = 0
        var executeActionCount: Int = 0
        var afterTouchEndedCount: Int = 0

        override fun onPressedVisualChanged(pressed: Boolean) {
            pressedVisual = pressed
        }

        override fun onApplyPressReleaseVisual() {
            releaseVisualCount++
        }

        /** Mirrors Android View.performClick() invoking standard OnClickListener synchronously. */
        override fun onPerformClick() {
            performClickCount++
            if (onClickListenerAttached) {
                engine.onClick()
            }
        }

        override fun onLongPressTriggered() {
            longPressCount++
        }

        override fun onExecuteClickAction() {
            executeActionCount++
        }

        override fun onAfterTouchEnded() {
            afterTouchEndedCount++
        }
    }

    private class Harness(onZoomHold: ((() -> Boolean) -> Unit)? = null) {
        val scheduler = FakeScheduler()
        val host = FakeButtonHost()
        val engine = ActionButtonInteractionEngine(host, scheduler, slopPx = 12f, onZoomHold = onZoomHold).also { host.engine = it }
    }

    @Test
    fun singleTapCallsPerformClickOnceAndExecutesBusinessActionAndPageTurnOnce() {
        val h = Harness()

        assertTrue(h.engine.onTouchDown(0, 120f, 120f, 100, 100, 60, 60))
        assertEquals(1, h.host.downCount)
        assertTrue(h.host.pressedVisual)
        assertEquals(1, h.scheduler.pendingCount())

        // Small jitter inside slop stays pressed
        assertTrue(h.engine.onTouchMove(124f, 123f))
        assertTrue(h.host.pressedVisual)

        // Release inside hit target -> ONLY performClick -> standard OnClickListener -> executes ONCE
        h.engine.onTouchUp(124f, 123f)
        assertEquals(1, h.host.performClickCount)
        assertEquals(1, h.host.executeActionCount)
        assertEquals(0, h.host.longPressCount)
        assertEquals(0, h.host.downCount)
        assertFalse(h.host.pressedVisual)
        assertEquals(0, h.scheduler.pendingCount())

        // Subsequent idle ACTION_UP (e.g. after ACTION_POINTER_UP already finished tap) must NOT double-execute
        h.engine.onUnhandledUpWhenIdle()
        assertEquals(1, h.host.performClickCount)
        assertEquals(1, h.host.executeActionCount)

        // Direct standard OnClickListener / accessibility click executes once
        assertTrue(h.engine.onClick())
        assertEquals(2, h.host.executeActionCount)
    }

    @Test
    fun longPressCancelAndDragOutNeverTriggerClickExecution() {
        val h = Harness()

        // 1. Long press fires -> release does NOT call performClick or execute action
        assertTrue(h.engine.onTouchDown(0, 120f, 120f, 100, 100, 60, 60))
        h.scheduler.advanceBy(500L)
        assertEquals(1, h.host.longPressCount)
        assertTrue(h.engine.longPressFired)
        assertFalse(h.engine.isDown)
        assertEquals(0, h.host.downCount)

        // Spurious direct onClick before finger lifts must also be blocked while longPressFired
        assertFalse(h.engine.onClick())
        assertEquals(0, h.host.executeActionCount)

        h.engine.onTouchUp(120f, 120f)
        assertEquals(0, h.host.performClickCount)
        assertEquals(0, h.host.executeActionCount)
        assertFalse(h.engine.longPressFired)

        // 2. ACTION_CANCEL -> no click, no long press
        assertTrue(h.engine.onTouchDown(0, 120f, 120f, 100, 100, 60, 60))
        h.engine.onTouchCancel()
        h.scheduler.advanceBy(600L)
        assertEquals(1, h.host.longPressCount)
        assertEquals(0, h.host.performClickCount)
        assertEquals(0, h.host.executeActionCount)
        assertEquals(0, h.host.downCount)

        // 3. Drag outside hit target -> cancels long press and UP does NOT trigger click
        assertTrue(h.engine.onTouchDown(0, 120f, 120f, 100, 100, 60, 60))
        assertFalse(h.engine.onTouchMove(260f, 260f))
        assertFalse(h.host.pressedVisual)
        assertEquals(0, h.scheduler.pendingCount())
        h.engine.onTouchUp(260f, 260f)
        assertEquals(0, h.host.performClickCount)
        assertEquals(0, h.host.executeActionCount)
    }

    @Test
    fun passThroughAndRetiredOldButtonsCanNeverMisfireClickOrLongPress() {
        val h = Harness()

        // 1. Pass-through active blocks DOWN and direct onClick
        h.host.isPassThroughActive = true
        assertFalse(h.engine.onTouchDown(0, 120f, 120f, 100, 100, 60, 60))
        assertFalse(h.engine.onClick())
        assertEquals(0, h.host.executeActionCount)

        // 2. Press starts normally, then pass-through activates mid-press
        h.host.isPassThroughActive = false
        assertTrue(h.engine.onTouchDown(0, 120f, 120f, 100, 100, 60, 60))
        val staleLongPress = h.scheduler.postedRunnables.last()
        h.host.isPassThroughActive = true
        assertTrue(h.engine.onPassThroughTouchEvent(isUpOrCancel = false, isMove = true, isPressed = true))
        h.host.presses.cancelAll()
        assertEquals(0, h.host.downCount)
        assertFalse(h.engine.isDown)
        // Late pass-through UP and late long-press runnable both blocked
        assertFalse(h.engine.onPassThroughTouchEvent(isUpOrCancel = true, isMove = false, isPressed = false))
        staleLongPress.run()
        assertFalse(h.engine.onClick())
        assertEquals(0, h.host.performClickCount)
        assertEquals(0, h.host.executeActionCount)
        assertEquals(0, h.host.longPressCount)

        // 3. Retired / old button (e.g. fading out after page switch or panel rebuild)
        h.host.isPassThroughActive = false
        assertTrue(h.engine.onTouchDown(0, 120f, 120f, 100, 100, 60, 60))
        val preRetireLongPress = h.scheduler.postedRunnables.last()
        h.engine.retire()
        assertTrue(h.engine.retired)
        assertEquals(0, h.host.downCount)
        assertEquals(0, h.scheduler.pendingCount())
        // Stale UP, stale long-press runnable, new DOWN, and direct onClick all fail silently
        h.engine.onTouchUp(120f, 120f)
        preRetireLongPress.run()
        assertFalse(h.engine.onTouchDown(0, 120f, 120f, 100, 100, 60, 60))
        assertFalse(h.engine.onClick())
        assertEquals(0, h.host.performClickCount)
        assertEquals(0, h.host.executeActionCount)
        assertEquals(0, h.host.longPressCount)

        // 4. Detached / inactive button cannot fire either
        val h2 = Harness()
        assertTrue(h2.engine.onTouchDown(0, 120f, 120f, 100, 100, 60, 60))
        h2.engine.onDetached()
        assertEquals(0, h2.host.downCount)
        h2.host.isButtonActive = false
        assertFalse(h2.engine.onClick())
        assertEquals(0, h2.host.executeActionCount)
    }

    @Test
    fun interruptCancelsBothButtonTimersWithoutDroppingThePageDeadline() {
        val scheduler = FakeScheduler()
        val presses = ActiveButtonPresses()
        val hosts = List(2) { FakeButtonHost(presses) }
        var returns = 0
        scheduler.postDelayed(Runnable { returns++ }, 1500L)
        hosts.forEachIndexed { index, host ->
            host.engine = ActionButtonInteractionEngine(host, scheduler, 12f)
            assertTrue(host.engine.onTouchDown(index, 120f, 120f, 100, 100, 60, 60))
        }
        assertEquals(2, presses.size)
        scheduler.advanceBy(200)
        presses.cancelAll()
        presses.cancelAll()
        assertEquals(0, presses.size)
        assertEquals(1, scheduler.pendingCount())
        scheduler.advanceBy(1300)
        assertEquals(1, returns)
        for (host in hosts) {
            assertEquals(1, host.releaseVisualCount)
            host.engine.onTouchUp(120f, 120f)
            assertFalse(host.pressedVisual)
            assertEquals(0, host.longPressCount)
            assertEquals(0, host.executeActionCount)
        }
    }

    @Test
    fun zoomTapClicksOnceAndHoldTakesPriorityOverCustomization() {
        val holds = mutableListOf<() -> Boolean>()
        val h = Harness { holds += it }
        h.host.longPressCustomizeHoldMs = 200L
        fun down() = h.engine.onTouchDown(0, 120f, 120f, 100, 100, 60, 60)
        down()
        h.scheduler.advanceBy(ActionButtonInteractionEngine.ZOOM_HOLD_MS - 1)
        h.engine.onTouchUp(120f, 120f)
        assertEquals(1, h.host.executeActionCount)
        assertTrue(holds.isEmpty())

        down()
        h.scheduler.advanceBy(1000)
        assertEquals(1, holds.size)
        assertTrue(holds.single()())
        assertEquals(0, h.host.longPressCount)
        assertEquals(0, h.host.downCount)
        h.engine.onTouchUp(120f, 120f)
        assertFalse(holds.single()())
        assertEquals(1, h.host.executeActionCount)

        h.host.isLongPressCustomizeEnabled = false
        down()
        h.scheduler.advanceBy(500)
        h.engine.onZoomInjectionCancel()
        assertTrue(holds.last()())
        assertFalse(holds.first()())
        h.engine.retire()
        assertFalse(holds.last()())
    }

    @Test
    fun zoomCancelsOnExitBeforeHoldAndReleaseDuringPassThrough() {
        val holds = mutableListOf<() -> Boolean>()
        val h = Harness { holds += it }
        h.engine.onTouchDown(0, 120f, 120f, 100, 100, 60, 60)
        h.engine.onTouchMove(240f, 240f)
        h.scheduler.advanceBy(1000)
        assertTrue(holds.isEmpty())
        h.engine.onTouchCancel()
        h.engine.onTouchDown(1, 120f, 120f, 100, 100, 60, 60)
        h.scheduler.advanceBy(500)
        h.host.isPassThroughActive = true
        assertTrue(h.engine.onPassThroughTouchEvent(true, false, false))
        assertFalse(holds.single()())
        assertEquals(0, h.host.executeActionCount)
    }
}
