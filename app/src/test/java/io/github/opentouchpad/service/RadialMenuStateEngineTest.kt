package io.github.opentouchpad.service

import io.github.opentouchpad.BallRadialInteractionMode
import io.github.opentouchpad.PadAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadialMenuStateEngineTest {

    private class FakeClock(var nowMs: Long = 5_000L) : GestureClock {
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
        val postedRunnables = mutableListOf<Runnable>()

        override fun post(r: Runnable) {
            postedRunnables += r
            tasks += ScheduledTask(clock.nowMs, nextSeq++, r)
        }

        override fun postDelayed(r: Runnable, delayMs: Long) {
            postedRunnables += r
            tasks += ScheduledTask(clock.nowMs + delayMs.coerceAtLeast(0L), nextSeq++, r)
        }

        override fun removeCallbacks(r: Runnable) {
            tasks.removeAll { it.runnable === r }
        }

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

    private class FakeRadialHost : RadialMenuStateHost {
        override var interactionMode: BallRadialInteractionMode = BallRadialInteractionMode.HYBRID
        override var keepOpenRepeatable: Boolean = true
        var animatorsEnabled: Boolean = true
        var autoAttachOnRequestShow: Boolean = true
        var boundToBallOnShow: Boolean = true
        var setOverlayTouchableResult: (Boolean) -> Boolean = { true }
        var onPerformActionHook: ((PadAction) -> Unit)? = null
        var showActions: List<PadAction> = listOf(
            PadAction.HOME,
            PadAction.VOLUME_UP,
            PadAction.PAGE_DOWN,
            PadAction.SCREENSHOT,
            PadAction.ROTATION_CONTROL,
            PadAction.MINIMIZE,
        )

        lateinit var engine: RadialMenuStateEngine

        val events = mutableListOf<String>()
        val performedActions = mutableListOf<PadAction>()
        val showRequests = mutableListOf<Pair<Boolean, RadialMenuKind>>()
        val hoverVisualCalls = mutableListOf<Pair<Int, Boolean>>()
        val dismissAnimationsStarted = mutableListOf<Triple<Int, Boolean, Int>>()
        val titlePillHideGenerations = mutableListOf<Triple<Boolean, Int, Boolean>>()
        var touchableState = true
        var clearOverlayAfterAnimCount = 0
        var dismissImmediateCount = 0
        var hapticCount = 0
        var hapticLatchCount = 0
        var hapticEdgeTickCount = 0
        var hapticCancelCount = 0
        var hapticHubCount = 0
        var bounceCount = 0

        override fun areAnimatorsEnabled(): Boolean = animatorsEnabled

        override fun requestShow(dragSession: Boolean, kind: RadialMenuKind) {
            showRequests += dragSession to kind
            events += "requestShow($dragSession,$kind)"
            if (autoAttachOnRequestShow) {
                engine.onBeforeShowNewSession()
                touchableState = true
                engine.onSessionAttached(
                    kind = kind,
                    boundToBall = boundToBallOnShow,
                    dragSession = dragSession,
                    actions = showActions,
                )
            }
        }

        override fun setOverlayTouchable(touchable: Boolean): Boolean {
            val ok = setOverlayTouchableResult(touchable)
            events += "setOverlayTouchable($touchable)=$ok"
            if (ok) {
                touchableState = touchable
            }
            return ok
        }

        override fun setHoverVisual(index: Int, hovered: Boolean) {
            hoverVisualCalls += index to hovered
        }

        override fun showOrUpdateTitlePill(action: PadAction, alreadyAttached: Boolean): Boolean {
            events += "showTitlePill($action,attached=$alreadyAttached)"
            return true
        }

        override fun hideTitlePill(immediate: Boolean, expectedGeneration: Int, wasAttached: Boolean) {
            titlePillHideGenerations += Triple(immediate, expectedGeneration, wasAttached)
            events += "hideTitlePill(immediate=$immediate,gen=$expectedGeneration,wasAttached=$wasAttached)"
        }

        override fun animateRepeatablePressBounce(actionIndex: Int) {
            bounceCount++
            events += "bounce($actionIndex)"
        }

        override fun startDismissAnimation(generation: Int, wasBoundToBall: Boolean, selectedIndex: Int) {
            dismissAnimationsStarted += Triple(generation, wasBoundToBall, selectedIndex)
            events += "startDismissAnim(gen=$generation,bound=$wasBoundToBall,sel=$selectedIndex)"
        }

        override fun onDismissImmediate(wasBoundToBall: Boolean) {
            dismissImmediateCount++
            events += "dismissImmediate(bound=$wasBoundToBall)"
        }

        override fun onClearOverlayAfterAnimatedDismiss() {
            clearOverlayAfterAnimCount++
            events += "clearOverlayAfterAnim"
        }

        override fun onBallBoundOpen(dragSession: Boolean) {
            events += "ballBoundOpen($dragSession)"
        }

        override fun onBallBoundRestore(animated: Boolean) {
            events += "ballBoundRestore($animated)"
        }

        override fun onBallBoundTransitionToTapMode() {
            events += "ballBoundTransitionToTapMode"
        }

        override fun onStandaloneHubBorderNormal() {
            events += "standaloneHubBorderNormal"
        }

        override fun onNonDragSessionOpened() {
            events += "nonDragSessionOpened"
        }

        override fun clearBallHubPull() {}
        override fun syncTorchCallbackSubscription() {}

        override fun performAction(action: PadAction, withHaptic: Boolean) {
            performedActions += action
            events += "action($action)"
            onPerformActionHook?.invoke(action)
        }

        override fun haptic(actionIndex: Int) { hapticCount++ }
        override fun hapticLatch(actionIndex: Int) { hapticLatchCount++ }
        override fun hapticEdgeTick() { hapticEdgeTickCount++ }
        override fun hapticCancel() { hapticCancelCount++ }
        override fun hapticHub() { hapticHubCount++ }
    }

    private class Harness {
        val clock = FakeClock(5_000L)
        val scheduler = FakeScheduler(clock)
        val host = FakeRadialHost()
        val engine = RadialMenuStateEngine(host, scheduler, clock).also { host.engine = it }
    }

    @Test
    fun toggleOpenDismissSwitchKindsAndDismissRotationControl() {
        val h = Harness()

        // Closed -> OPEN QUICK_TOOLS
        h.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        assertTrue(h.engine.isOpen)
        assertTrue(h.engine.isQuickToolsOpen)
        assertEquals(RadialMenuKind.QUICK_TOOLS, h.engine.activeKind)
        assertTrue("nonDragSessionOpened" in h.host.events)
        assertTrue("ballBoundOpen(false)" in h.host.events)

        // dismissRotationControl does nothing while QUICK_TOOLS is active
        h.engine.dismissRotationControl(immediate = true)
        assertTrue(h.engine.isOpen)

        // Toggle to ROTATION_CONTROL switches seamlessly
        h.engine.toggle(dragSession = false, kind = RadialMenuKind.ROTATION_CONTROL)
        assertTrue(h.engine.isOpen)
        assertFalse(h.engine.isQuickToolsOpen)
        assertEquals(RadialMenuKind.ROTATION_CONTROL, h.engine.activeKind)
        assertEquals(1, h.host.dismissImmediateCount) // previous session cleared immediately

        // dismissRotationControl now dismisses
        h.engine.dismissRotationControl(immediate = true)
        assertFalse(h.engine.isOpen)
        assertNull(h.engine.activeKind)

        // Re-open QUICK_TOOLS and toggle same kind -> animated dismiss
        h.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        h.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        assertTrue(h.engine.isDismissing)
        assertEquals(1, h.host.dismissAnimationsStarted.size)
        val gen = h.host.dismissAnimationsStarted.single().first
        assertTrue(h.engine.onDismissAnimationFinished(expectedGeneration = gen, cancelled = false))
        assertFalse(h.engine.isOpen)
        assertFalse(h.engine.isDismissing)
        assertEquals(1, h.host.clearOverlayAfterAnimCount)
    }

    @Test
    fun rapidReopenDuringAnimatedDismissIgnoresStaleDismissCompletionAndTitlePillEnd() {
        val h = Harness()

        // Open menu & start animated dismiss
        h.engine.toggle(dragSession = true, kind = RadialMenuKind.QUICK_TOOLS)
        h.engine.dismiss(immediate = false)
        assertTrue(h.engine.isDismissing)
        val staleGen = h.host.dismissAnimationsStarted.last().first

        // Rapidly re-open before old dismiss animation finishes
        h.engine.toggle(dragSession = true, kind = RadialMenuKind.QUICK_TOOLS)
        assertTrue(h.engine.isOpen)
        assertFalse(h.engine.isDismissing)
        assertTrue(h.engine.boundToBall)
        assertTrue(h.engine.generation > staleGen)

        // Stale animator callback arrives later: MUST be ignored!
        assertFalse(h.engine.onDismissAnimationFinished(expectedGeneration = staleGen, cancelled = false))
        assertTrue(h.engine.isOpen)
        assertTrue(h.engine.boundToBall)
        assertEquals(0, h.host.clearOverlayAfterAnimCount)

        // Title pill generation guard: hover 0 -> leave (hide gen G1) -> quickly hover 1 (G2)
        h.engine.updateDragHoverIndex(0)
        assertTrue(h.engine.titlePillAttached)
        h.engine.updateDragHoverIndex(-1)
        assertFalse(h.engine.titlePillAttached)
        val stalePillGen = h.host.titlePillHideGenerations.last().second

        h.engine.updateDragHoverIndex(1)
        assertTrue(h.engine.titlePillAttached)
        assertFalse(h.engine.shouldRemoveTitlePillOnHideAnimationEnd(stalePillGen))

        // Leaving again produces a new pill generation that DOES match until re-hovered
        h.engine.updateDragHoverIndex(-1)
        val latestPillGen = h.host.titlePillHideGenerations.last().second
        assertTrue(h.engine.shouldRemoveTitlePillOnHideAnimationEnd(latestPillGen))
    }

    @Test
    fun dragSessionHoverAndReleaseOutcomesCoverHybridDragOnlyAndTapOnly() {
        val h = Harness()

        // 1. HYBRID: release without ever hovering an item -> transitions to tap mode
        h.host.interactionMode = BallRadialInteractionMode.HYBRID
        h.host.boundToBallOnShow = true
        h.engine.toggle(dragSession = true, kind = RadialMenuKind.QUICK_TOOLS)
        var consumed = false
        var unboundReset = false
        assertTrue(
            h.engine.finishDragSessionOnRelease(
                onSessionConsumed = { consumed = true },
                onResetUnboundBall = { unboundReset = true },
            ),
        )
        assertTrue(consumed)
        assertFalse(unboundReset) // bound to ball -> does not reset unbound ball
        assertTrue(h.engine.isOpen)
        assertFalse(h.engine.dragSession)
        assertFalse(h.engine.isDismissing)
        assertTrue("ballBoundTransitionToTapMode" in h.host.events)

        // Calling finishDragSessionOnRelease again when not in drag session returns false
        assertFalse(h.engine.finishDragSessionOnRelease())

        // 2. HYBRID: enter item 0, switch to item 1, return to deadzone (-1), release -> CANCEL_AND_DISMISS
        h.engine.dismiss(immediate = true)
        h.engine.toggle(dragSession = true, kind = RadialMenuKind.QUICK_TOOLS)
        h.engine.updateDragHoverIndex(0)
        h.engine.updateDragHoverIndex(1)
        h.engine.updateDragHoverIndex(-1)
        assertEquals(2, h.host.hapticEdgeTickCount)
        assertTrue(h.engine.dragEnteredItem)

        assertTrue(h.engine.finishDragSessionOnRelease())
        assertEquals(1, h.host.hapticCancelCount)
        assertTrue(h.engine.isDismissing)

        // 3. DRAG_ONLY: release without hovering -> CANCEL_AND_DISMISS (never tap mode)
        h.engine.dismiss(immediate = true)
        h.host.interactionMode = BallRadialInteractionMode.DRAG_ONLY
        h.host.boundToBallOnShow = false
        h.engine.toggle(dragSession = true, kind = RadialMenuKind.QUICK_TOOLS)
        unboundReset = false
        assertTrue(h.engine.finishDragSessionOnRelease(onResetUnboundBall = { unboundReset = true }))
        assertTrue(unboundReset)
        assertEquals(2, h.host.hapticCancelCount)
        assertTrue(h.engine.isDismissing)

        // 4. TAP_ONLY with hovered item -> EXECUTE_HOVERED (index 0 = HOME)
        h.engine.dismiss(immediate = true)
        h.host.interactionMode = BallRadialInteractionMode.TAP_ONLY
        h.engine.toggle(dragSession = true, kind = RadialMenuKind.QUICK_TOOLS)
        h.engine.updateDragHoverIndex(0)
        assertTrue(h.engine.finishDragSessionOnRelease())
        assertEquals(listOf(PadAction.HOME), h.host.performedActions)
        assertEquals(1, h.host.hapticLatchCount)
        assertTrue(h.engine.isDismissing)
    }

    @Test
    fun actionExecutionPlansHandleRotationScreenshotPageTurnRepeatableAndDismiss() {
        val h = Harness()

        // 1. ROTATION_CONTROL opens rotation control sub-menu
        h.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        h.engine.executeAction(PadAction.ROTATION_CONTROL, fromDragRelease = false, actionIndex = 4)
        assertEquals(RadialMenuKind.ROTATION_CONTROL, h.engine.activeKind)
        assertFalse(h.engine.dragSession)

        // 2. SCREENSHOT dismisses immediately and executes after SCREENSHOT_DISMISS_DELAY_MS
        h.engine.executeAction(PadAction.SCREENSHOT, fromDragRelease = false, actionIndex = 3)
        assertFalse(h.engine.isOpen)
        assertTrue(h.host.performedActions.isEmpty())
        h.scheduler.advanceBy(RadialMenuStateEngine.SCREENSHOT_DISMISS_DELAY_MS - 1L)
        assertTrue(h.host.performedActions.isEmpty())
        h.scheduler.advanceBy(1L)
        assertEquals(listOf(PadAction.SCREENSHOT), h.host.performedActions)

        // SCREENSHOT can be cancelled via cancelPendingScreenshot()
        h.host.performedActions.clear()
        h.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        h.engine.executeAction(PadAction.SCREENSHOT, fromDragRelease = true, actionIndex = 3)
        h.engine.cancelPendingScreenshot()
        h.scheduler.advanceBy(500L)
        assertTrue(h.host.performedActions.isEmpty())

        // 3. PAGE_DOWN in tap mode with keepOpenRepeatable keeps menu open with pass-through + delayed dispatch + restore
        h.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        h.engine.executeAction(PadAction.PAGE_DOWN, fromDragRelease = false, actionIndex = 2)
        assertTrue(h.engine.isOpen)
        assertTrue(h.engine.passThroughActive)
        assertEquals(PadAction.PAGE_DOWN, h.engine.pendingPageTurnAction)
        assertFalse(h.host.touchableState)
        assertEquals(1, h.host.bounceCount)

        // Before 50ms pass-through delay: not dispatched yet
        h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS - 1L)
        assertTrue(h.host.performedActions.isEmpty())

        // At 50ms: action dispatched, still pass-through until PAGE_TURN_RESTORE_DELAY_MS
        h.scheduler.advanceBy(1L)
        assertEquals(listOf(PadAction.PAGE_DOWN), h.host.performedActions)
        assertNull(h.engine.pendingPageTurnAction)
        assertTrue(h.engine.passThroughActive)

        // At +280ms: touchable restored
        h.scheduler.advanceBy(RadialMenuStateEngine.PAGE_TURN_RESTORE_DELAY_MS)
        assertFalse(h.engine.passThroughActive)
        assertTrue(h.host.touchableState)
        assertTrue(h.engine.isOpen)

        // 4. Direct repeatable (VOLUME_UP) stays open and performs immediately
        h.engine.executeAction(PadAction.VOLUME_UP, fromDragRelease = false, actionIndex = 1)
        assertEquals(listOf(PadAction.PAGE_DOWN, PadAction.VOLUME_UP), h.host.performedActions)
        assertTrue(h.engine.isOpen)
        assertFalse(h.engine.isDismissing)

        // 5. MINIMIZE dismisses immediately and performs action
        h.engine.executeAction(PadAction.MINIMIZE, fromDragRelease = false, actionIndex = 5)
        assertFalse(h.engine.isOpen)
        assertEquals(PadAction.MINIMIZE, h.host.performedActions.last())

        // 6. Normal action (HOME) dismisses animated and performs action
        h.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        h.engine.executeAction(PadAction.HOME, fromDragRelease = false, actionIndex = 0)
        assertTrue(h.engine.isDismissing)
        assertEquals(PadAction.HOME, h.host.performedActions.last())
    }

    @Test
    fun outsideTouchGuardAndHubDragLifecycleWorkAccurately() {
        val h = Harness()
        h.host.boundToBallOnShow = false
        h.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)

        // Outside touch before OUTSIDE_TOUCH_GUARD_MS is ignored
        h.clock.nowMs += RadialMenuStateEngine.OUTSIDE_TOUCH_GUARD_MS - 1L
        assertFalse(h.engine.onOutsideTouch())
        assertFalse(h.engine.isDismissing)

        // Outside touch at OUTSIDE_TOUCH_GUARD_MS dismisses
        h.clock.nowMs += 1L
        assertTrue(h.engine.onOutsideTouch())
        assertTrue(h.engine.isDismissing)

        // Re-open and test hub re-touch drag cancel & release
        h.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        h.engine.onHubDragDown()
        h.engine.updateDragHoverIndex(0)
        h.engine.onHubDragCancel(wasDragged = true)
        assertEquals(-1, h.engine.hoveredIndex)
        assertTrue("standaloneHubBorderNormal" in h.host.events)

        // Hub tap (not dragged) dismisses with hub haptic
        h.engine.onHubDragRelease(wasDragged = false)
        assertEquals(1, h.host.hapticHubCount)
        assertTrue(h.engine.isDismissing)

        // Hub drag release on valid item executes hovered item
        h.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        h.engine.onHubDragDown()
        h.engine.updateDragHoverIndex(0)
        h.engine.onHubDragRelease(wasDragged = true)
        assertEquals(listOf(PadAction.HOME), h.host.performedActions)
    }

    @Test
    fun hubDragReleasedOutsideItemsCancelsWithoutExecutingAnAction() {
        val h = Harness()
        h.engine.toggle(dragSession = false)
        h.engine.onHubDragDown()

        h.engine.onHubDragRelease(wasDragged = true)

        assertEquals(1, h.host.hapticCancelCount)
        assertTrue(h.engine.isDismissing)
        assertTrue(h.host.performedActions.isEmpty())
    }

    @Test
    fun destroyCancelsAllTimersInvalidatesGenerationsAndCleansState() {
        val h = Harness()
        h.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        val genBefore = h.engine.generation
        val pillGenBefore = h.engine.titlePillGeneration

        // Schedule page-turn timer + screenshot timer
        h.engine.executeAction(PadAction.PAGE_UP, fromDragRelease = false, actionIndex = 2)
        assertTrue(h.scheduler.pendingCount() > 0)
        h.engine.executeAction(PadAction.SCREENSHOT, fromDragRelease = false, actionIndex = 3)
        assertTrue(h.scheduler.pendingCount() > 0)

        h.engine.destroy()
        assertEquals(0, h.scheduler.pendingCount())
        assertFalse(h.engine.isOpen)
        assertFalse(h.engine.isDismissing)
        assertFalse(h.engine.passThroughActive)
        assertNull(h.engine.pendingPageTurnAction)
        assertNull(h.engine.activeKind)
        assertTrue(h.engine.generation > genBefore)
        assertTrue(h.engine.titlePillGeneration > pillGenBefore)

        // Advancing time fires zero callbacks
        h.scheduler.advanceBy(2_000L)
        assertTrue(h.host.performedActions.isEmpty())
    }

    @Test
    fun pageTurnPassThroughAbortsOnEnterFailureAndDismissesReliablyOnRestoreFailure() {
        // 1. Entering pass-through fails -> MUST NOT dispatch page turn or leave passThroughActive
        val h1 = Harness()
        h1.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        h1.host.setOverlayTouchableResult = { touchable -> touchable } // false fails, true succeeds
        h1.engine.executeAction(PadAction.PAGE_DOWN, fromDragRelease = false, actionIndex = 2)
        assertTrue("Menu remains open and touchable when entering pass-through fails", h1.engine.isOpen)
        assertFalse(h1.engine.passThroughActive)
        assertNull(h1.engine.pendingPageTurnAction)
        assertEquals(0, h1.scheduler.pendingCount())
        assertEquals(0, h1.host.bounceCount)
        h1.scheduler.advanceBy(1_000L)
        assertTrue("Page turn must NEVER be dispatched if entering pass-through failed", h1.host.performedActions.isEmpty())

        // 2. Entering pass-through succeeds, page turn dispatches, restoring touchability fails -> reliably dismisses menu
        val h2 = Harness()
        h2.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        h2.host.setOverlayTouchableResult = { touchable -> !touchable } // false succeeds, true fails
        h2.engine.executeAction(PadAction.PAGE_UP, fromDragRelease = false, actionIndex = 2)
        assertTrue(h2.engine.passThroughActive)
        h2.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
        assertEquals(listOf(PadAction.PAGE_UP), h2.host.performedActions)
        assertTrue(h2.engine.isOpen)

        h2.scheduler.advanceBy(RadialMenuStateEngine.PAGE_TURN_RESTORE_DELAY_MS)
        assertFalse("Restore failure must reliably close menu so it cannot stay stuck non-touchable", h2.engine.isOpen)
        assertFalse(h2.engine.passThroughActive)
        assertEquals(1, h2.host.dismissImmediateCount)
        assertEquals(0, h2.scheduler.pendingCount())

        // 3. Animated dismiss falls back to immediate dismiss if setOverlayTouchable(false) fails,
        // while preserving normal dismiss animation when setOverlayTouchable(false) succeeds.
        val h3 = Harness()
        h3.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        h3.host.setOverlayTouchableResult = { false }
        h3.engine.dismiss(immediate = false)
        assertFalse(h3.engine.isOpen)
        assertFalse(h3.engine.isDismissing)
        assertEquals(1, h3.host.dismissImmediateCount)
        assertTrue(h3.host.dismissAnimationsStarted.isEmpty())

        h3.host.setOverlayTouchableResult = { true }
        h3.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        h3.engine.dismiss(immediate = false)
        assertTrue(h3.engine.isDismissing)
        assertEquals(1, h3.host.dismissAnimationsStarted.size)
        val gen = h3.host.dismissAnimationsStarted.single().first
        assertTrue(h3.engine.onDismissAnimationFinished(expectedGeneration = gen, cancelled = false))
        assertFalse(h3.engine.isOpen)
        assertEquals(1, h3.host.clearOverlayAfterAnimCount)
    }

    @Test
    fun stalePageTurnScreenshotAndDismissCallbacksAreSafelyIgnored() {
        val h = Harness()
        h.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)

        // Capture page-turn dispatch runnable from session 1, then reopen into session 2
        h.engine.executeAction(PadAction.PAGE_DOWN, fromDragRelease = false, actionIndex = 2)
        val staleDispatch = h.scheduler.postedRunnables.last()
        h.engine.dismiss(immediate = true)
        h.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)

        // Late dispatch runnable from session 1 MUST NOT fire in session 2
        staleDispatch.run()
        assertTrue(h.host.performedActions.isEmpty())
        assertEquals(0, h.scheduler.pendingCount())

        // Capture restore runnable, close & reopen, then invoke late restore runnable -> ignored
        h.engine.executeAction(PadAction.PAGE_DOWN, fromDragRelease = false, actionIndex = 2)
        h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
        assertEquals(listOf(PadAction.PAGE_DOWN), h.host.performedActions)
        val staleRestore = h.scheduler.postedRunnables.last()
        h.engine.dismiss(immediate = true)
        h.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        h.host.setOverlayTouchableResult = { false } // would dismiss if stale restore ran!
        staleRestore.run()
        assertTrue("Stale restore callback must not dismiss newly reopened session", h.engine.isOpen)

        // Re-entrant dismiss inside performAction must NOT schedule a restore timer afterwards
        h.host.setOverlayTouchableResult = { true }
        h.host.onPerformActionHook = { h.engine.dismiss(immediate = true) }
        h.engine.executeAction(PadAction.PAGE_UP, fromDragRelease = false, actionIndex = 2)
        h.scheduler.advanceBy(GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS)
        assertFalse(h.engine.isOpen)
        assertEquals(0, h.scheduler.pendingCount())
        h.host.onPerformActionHook = null

        // Late screenshot runnable after cancelPendingScreenshot is ignored
        h.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        h.engine.executeAction(PadAction.SCREENSHOT, fromDragRelease = false, actionIndex = 3)
        val staleScreenshot = h.scheduler.postedRunnables.last()
        h.engine.cancelPendingScreenshot()
        val countBefore = h.host.performedActions.size
        staleScreenshot.run()
        assertEquals(countBefore, h.host.performedActions.size)

        // Late executeAction / onOutsideTouch while dismissing is ignored
        h.engine.toggle(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        h.clock.nowMs += RadialMenuStateEngine.OUTSIDE_TOUCH_GUARD_MS
        h.engine.dismiss(immediate = false)
        assertTrue(h.engine.isDismissing)
        assertFalse(h.engine.onOutsideTouch())
        h.engine.executeAction(PadAction.HOME, fromDragRelease = false, actionIndex = 0)
        assertEquals(countBefore, h.host.performedActions.size)
    }
}
