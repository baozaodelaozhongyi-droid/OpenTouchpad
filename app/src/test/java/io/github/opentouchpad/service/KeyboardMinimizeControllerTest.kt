package io.github.opentouchpad.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardMinimizeControllerTest {

    private class FakeScheduler : GestureDispatchScheduler {
        private data class ScheduledTask(val runAtMs: Long, val seq: Long, val runnable: Runnable)

        var nowMs: Long = 0L
        private var nextSeq = 0L
        private val tasks = mutableListOf<ScheduledTask>()

        override fun post(r: Runnable) {
            tasks += ScheduledTask(nowMs, nextSeq++, r)
        }

        override fun postDelayed(r: Runnable, delayMs: Long) {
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
                if (next.runAtMs > nowMs) nowMs = next.runAtMs
                next.runnable.run()
            }
            if (targetMs > nowMs) nowMs = targetMs
        }
    }

    private class FakeHost : KeyboardMinimizeHost {
        override var isReady: Boolean = true
        override var isScreenOff: Boolean = false
        override var isMinimizeOnKeyboardEnabled: Boolean = true
        override var isMinimized: Boolean = false
        override var isMinimizedByKeyboard: Boolean = false
        override var isAutoHiddenInLandscape: Boolean = false
        override var shouldDeferRebuildNow: Boolean = false
        override var imeVisible: Boolean = false

        var imeQueryCount = 0
        var syncA11yCount = 0
        var rebuildCount = 0
        var lastRebuildAnimate: Boolean? = null
        var tileUpdateCount = 0
        val invalidatedTargets = mutableListOf<Boolean>()
        val minimizedStates = mutableListOf<Pair<Boolean, Boolean>>()

        override fun isImeVisible(): Boolean {
            imeQueryCount++
            return imeVisible
        }

        override fun setMinimizedState(minimized: Boolean, minimizedByKeyboard: Boolean) {
            isMinimized = minimized
            isMinimizedByKeyboard = minimizedByKeyboard
            minimizedStates += minimized to minimizedByKeyboard
        }

        override fun syncAccessibilityEventSubscription() {
            syncA11yCount++
        }

        override fun rebuildPanel(animate: Boolean) {
            rebuildCount++
            lastRebuildAnimate = animate
        }

        override fun requestTileUpdate() {
            tileUpdateCount++
        }

        override fun invalidateAssistTargets(clearHighlight: Boolean) {
            invalidatedTargets += clearHighlight
        }
    }

    @Test
    fun disablesMinimizeFeatureRestoresIfMinimizedByKeyboardOrSyncsSubscription() {
        val scheduler = FakeScheduler()
        val host = FakeHost().apply {
            isMinimizeOnKeyboardEnabled = false
            isMinimized = true
            isMinimizedByKeyboard = true
            shouldDeferRebuildNow = true
        }
        val controller = KeyboardMinimizeController(host, scheduler)

        // Deferred while user interacting
        controller.sync(animate = true)
        assertTrue(controller.pendingSync)
        assertEquals(0, host.rebuildCount)

        // Flush restores cleanly
        host.shouldDeferRebuildNow = false
        controller.flushPendingSyncFromDisplaySync()
        assertFalse(controller.pendingSync)
        assertFalse(host.isMinimized)
        assertFalse(host.isMinimizedByKeyboard)
        assertEquals(1, host.syncA11yCount)
        assertEquals(1, host.rebuildCount)
        assertEquals(1, host.tileUpdateCount)

        // Already normal with feature off just syncs subscription and skips IME IPC
        controller.sync(animate = false)
        assertEquals(2, host.syncA11yCount)
        assertEquals(0, host.imeQueryCount)
    }

    @Test
    fun manualMinimizeSkipsImeIpcAndClearsPendingFlags() {
        val scheduler = FakeScheduler()
        val host = FakeHost().apply {
            isMinimized = true
            isMinimizedByKeyboard = false
            imeVisible = true
        }
        val controller = KeyboardMinimizeController(host, scheduler)
        controller.sync()
        assertEquals(0, host.imeQueryCount)
        assertFalse(controller.pendingSync)
        assertFalse(controller.awaitImeBaselineOnNextSync)
    }

    @Test
    fun risingAndFallingImeEdgesMinimizeAndRestoreWithDeferSupport() {
        val scheduler = FakeScheduler()
        val host = FakeHost().apply { imeVisible = true }
        val controller = KeyboardMinimizeController(host, scheduler)

        // Deferred on rising edge
        host.shouldDeferRebuildNow = true
        controller.sync(animate = true)
        assertTrue(controller.pendingSync)
        assertFalse(host.isMinimized)

        // Retry after interaction ends minimizes panel
        host.shouldDeferRebuildNow = false
        controller.sync(animate = false)
        assertFalse(controller.pendingSync)
        assertTrue(host.isMinimized)
        assertTrue(host.isMinimizedByKeyboard)
        assertTrue(controller.lastObservedImeVisible)
        assertEquals(false, host.lastRebuildAnimate)

        // Same IME state is a no-op
        controller.sync()
        assertEquals(1, host.rebuildCount)

        // Falling edge deferred then restored
        host.imeVisible = false
        host.shouldDeferRebuildNow = true
        controller.sync()
        assertTrue(controller.pendingSync)
        assertTrue(host.isMinimized)

        host.shouldDeferRebuildNow = false
        controller.sync(animate = true)
        assertFalse(controller.pendingSync)
        assertFalse(host.isMinimized)
        assertFalse(host.isMinimizedByKeyboard)
        assertFalse(controller.lastObservedImeVisible)
        assertEquals(2, host.rebuildCount)
        assertEquals(2, host.tileUpdateCount)
    }

    @Test
    fun toggleMinimizeHandlesManualExpandBaselineAndKeyboardRestoreDebounce() {
        val scheduler = FakeScheduler()
        val host = FakeHost()
        val controller = KeyboardMinimizeController(host, scheduler)

        // Expand while previously minimized by keyboard -> marks IME visible and debounces sync
        controller.onToggleMinimize(expanding = true, wasMinimizedByKeyboard = true)
        assertTrue(controller.lastObservedImeVisible)
        assertFalse(controller.awaitImeBaselineOnNextSync)
        assertEquals(1, scheduler.pendingCount())

        // Expand manually when IME is currently visible -> marks visible with no baseline wait
        host.imeVisible = true
        controller.onToggleMinimize(expanding = true, wasMinimizedByKeyboard = false)
        assertTrue(controller.lastObservedImeVisible)
        assertFalse(controller.awaitImeBaselineOnNextSync)
        assertEquals(0, scheduler.pendingCount())

        // Expand manually when IME is currently closed -> awaits baseline before auto-minimizing
        host.imeVisible = false
        controller.onToggleMinimize(expanding = true, wasMinimizedByKeyboard = false)
        assertFalse(controller.lastObservedImeVisible)
        assertTrue(controller.awaitImeBaselineOnNextSync)
        assertEquals(1, scheduler.pendingCount())

        // First debounced sync sees IME visible right after baseline -> suppresses immediate re-minimize
        host.imeVisible = true
        scheduler.advanceBy(KeyboardMinimizeController.IME_WINDOW_EVENT_DEBOUNCE_MS)
        assertFalse(host.isMinimized)
        assertTrue(controller.lastObservedImeVisible)
        assertFalse(controller.awaitImeBaselineOnNextSync)

        // Auto-hidden in landscape does not schedule debounce
        controller.onToggleMinimize(expanding = true, wasMinimizedByKeyboard = true)
        host.isAutoHiddenInLandscape = true
        controller.onToggleMinimize(expanding = true, wasMinimizedByKeyboard = false)
        assertFalse(controller.lastObservedImeVisible)
        assertFalse(controller.awaitImeBaselineOnNextSync)
        assertEquals(0, scheduler.pendingCount())

        // Collapsing clears flags
        controller.onToggleMinimize(expanding = false, wasMinimizedByKeyboard = false)
        assertFalse(controller.lastObservedImeVisible)
        assertFalse(controller.awaitImeBaselineOnNextSync)
    }

    @Test
    fun accessibilityEventRoutingDebouncesWindowsChangedAndRespectsOwnOverlaySuppression() {
        val scheduler = FakeScheduler()
        val host = FakeHost()
        val controller = KeyboardMinimizeController(host, scheduler)

        // Screen off or null event are ignored completely
        controller.onAccessibilityEvent(
            AccessibilityEventRoutingInput(
                isScreenOff = true,
                isNullEvent = false,
                isWindowsChanged = true,
                isWindowStateChanged = false,
                isViewScrolled = false,
                shouldScanAssistTargets = true,
                hasWindowChangesApi = true,
                hasLifecycleWindowChange = true,
                shouldReactToWindowChanges = true,
                msSinceOwnWindowMutation = 5000L,
                msSinceOwnBoundsMutation = 5000L,
            ),
        )
        assertTrue(host.invalidatedTargets.isEmpty())
        assertEquals(0, scheduler.pendingCount())

        controller.onAccessibilityEvent(
            AccessibilityEventRoutingInput(
                isScreenOff = false,
                isNullEvent = true,
                isWindowsChanged = false,
                isWindowStateChanged = false,
                isViewScrolled = false,
                shouldScanAssistTargets = false,
                hasWindowChangesApi = false,
                hasLifecycleWindowChange = false,
                shouldReactToWindowChanges = false,
                msSinceOwnWindowMutation = 5000L,
                msSinceOwnBoundsMutation = 5000L,
            ),
        )
        assertEquals(0, scheduler.pendingCount())

        // Non-windows-changed event invalidates targets with clearHighlight for state change / scroll
        controller.onAccessibilityEvent(
            AccessibilityEventRoutingInput(
                isScreenOff = false,
                isNullEvent = false,
                isWindowsChanged = false,
                isWindowStateChanged = true,
                isViewScrolled = false,
                shouldScanAssistTargets = true,
                hasWindowChangesApi = true,
                hasLifecycleWindowChange = false,
                shouldReactToWindowChanges = false,
                msSinceOwnWindowMutation = 5000L,
                msSinceOwnBoundsMutation = 5000L,
            ),
        )
        assertEquals(listOf(true), host.invalidatedTargets)
        assertEquals(0, scheduler.pendingCount())

        // Own bounds mutation suppresses target invalidation on pre-P API and skips IME debounce when windowChanges says ignore
        controller.onAccessibilityEvent(
            AccessibilityEventRoutingInput(
                isScreenOff = false,
                isNullEvent = false,
                isWindowsChanged = true,
                isWindowStateChanged = false,
                isViewScrolled = false,
                shouldScanAssistTargets = true,
                hasWindowChangesApi = false,
                hasLifecycleWindowChange = false,
                shouldReactToWindowChanges = false,
                msSinceOwnWindowMutation = 5000L,
                msSinceOwnBoundsMutation = 5L,
            ),
        )
        assertEquals(listOf(true), host.invalidatedTargets)
        assertEquals(1, scheduler.pendingCount())

        // Foreign lifecycle windows changed keeps cache if own structural mutation recent, debounces IME
        controller.onAccessibilityEvent(
            AccessibilityEventRoutingInput(
                isScreenOff = false,
                isNullEvent = false,
                isWindowsChanged = true,
                isWindowStateChanged = false,
                isViewScrolled = false,
                shouldScanAssistTargets = true,
                hasWindowChangesApi = true,
                hasLifecycleWindowChange = true,
                shouldReactToWindowChanges = false,
                msSinceOwnWindowMutation = 5L,
                msSinceOwnBoundsMutation = 5000L,
            ),
        )
        assertEquals(listOf(true, false), host.invalidatedTargets)
        // shouldReactToWindowChanges=false on API 28+ does not re-schedule
        assertEquals(1, scheduler.pendingCount())

        // Foreign window event with shouldReact=true triggers debounced IME sync
        host.imeVisible = true
        controller.onAccessibilityEvent(
            AccessibilityEventRoutingInput(
                isScreenOff = false,
                isNullEvent = false,
                isWindowsChanged = true,
                isWindowStateChanged = false,
                isViewScrolled = false,
                shouldScanAssistTargets = true,
                hasWindowChangesApi = true,
                hasLifecycleWindowChange = true,
                shouldReactToWindowChanges = true,
                msSinceOwnWindowMutation = 5000L,
                msSinceOwnBoundsMutation = 5000L,
            ),
        )
        assertEquals(listOf(true, false, true), host.invalidatedTargets)
        assertEquals(1, scheduler.pendingCount())
        scheduler.advanceBy(KeyboardMinimizeController.IME_WINDOW_EVENT_DEBOUNCE_MS)
        assertTrue(host.isMinimized)
    }

    @Test
    fun screenOnScheduleDestroyAndGuardsWorkCorrectly() {
        val scheduler = FakeScheduler()
        val host = FakeHost().apply { isReady = false }
        val controller = KeyboardMinimizeController(host, scheduler)

        controller.scheduleScreenOnSync()
        assertEquals(0, scheduler.pendingCount())
        controller.sync()
        assertEquals(0, host.imeQueryCount)

        host.isReady = true
        controller.scheduleScreenOnSync()
        assertEquals(1, scheduler.pendingCount())

        controller.onScreenOff()
        assertEquals(0, scheduler.pendingCount())
        assertFalse(controller.pendingSync)
        assertFalse(controller.awaitImeBaselineOnNextSync)

        host.isScreenOff = true
        controller.sync()
        assertEquals(0, host.imeQueryCount)

        host.isScreenOff = false
        controller.scheduleScreenOnSync()
        controller.destroy()
        assertEquals(0, scheduler.pendingCount())
        assertFalse(controller.lastObservedImeVisible)
        assertFalse(controller.pendingSync)
        assertFalse(controller.awaitImeBaselineOnNextSync)

        controller.clearPendingSyncFlag()
        assertFalse(controller.pendingSync)

        // Scroll event without windows changed clears highlight
        controller.onAccessibilityEvent(
            AccessibilityEventRoutingInput(
                isScreenOff = false,
                isNullEvent = false,
                isWindowsChanged = false,
                isWindowStateChanged = false,
                isViewScrolled = true,
                shouldScanAssistTargets = true,
                hasWindowChangesApi = true,
                hasLifecycleWindowChange = false,
                shouldReactToWindowChanges = false,
                msSinceOwnWindowMutation = 5000L,
                msSinceOwnBoundsMutation = 5000L,
            ),
        )
        assertEquals(listOf(true), host.invalidatedTargets)

        // Disabled minimize feature skips screen-on IME sync scheduling
        host.isMinimizeOnKeyboardEnabled = false
        host.isMinimizedByKeyboard = false
        controller.scheduleScreenOnSync()
        assertEquals(0, scheduler.pendingCount())
    }
}
