package io.github.opentouchpad.service

import io.github.opentouchpad.ButtonPageLayoutSnapshot
import io.github.opentouchpad.PAGE_AUTO_RETURN_DEBOUNCE_MS
import io.github.opentouchpad.PadAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ButtonPageControllerTest {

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

    private class FakeDialogHandle(
        private val onDismissCallback: () -> Unit,
    ) : ActionPickerDialogHandle {
        var showingState: Boolean = false
        var throwOnShow: RuntimeException? = null
        var throwOnDismiss: RuntimeException? = null
        var throwOnIsShowing: RuntimeException? = null
        var showCount = 0
        var dismissCount = 0
        var clearWatchOutsideTouchCount = 0
        var invokeDismissOnDismiss = true

        override val isShowing: Boolean
            get() {
                throwOnIsShowing?.let { throw it }
                return showingState
            }

        override fun show() {
            showCount++
            throwOnShow?.let { throw it }
            showingState = true
        }

        override fun dismiss() {
            dismissCount++
            throwOnDismiss?.let { throw it }
            showingState = false
            if (invokeDismissOnDismiss) {
                onDismissCallback()
            }
        }

        override fun clearWatchOutsideTouchFlag() {
            clearWatchOutsideTouchCount++
        }

        fun simulateExternalDismiss() {
            showingState = false
            onDismissCallback()
        }
    }

    private class FakeHost : ButtonPageHost {
        override var isReady: Boolean = true
        override var isDestroyed: Boolean = false
        override var isScreenOff: Boolean = false
        override var isFullPanelVisible: Boolean = true
        override var isPanelMovingOrResizing: Boolean = false
        override var isUserBusyForPageReturn: Boolean = false
        override var buttonPageAutoReturn: Boolean = true
        override var customLayoutEnabled: Boolean = false
        override var presetButtonCount: Int = 4
        override var panelPositionLocked: Boolean = false
        override var padDragLockGestureEnabled: Boolean = false
        override var isDragging: Boolean = false
        override var isPadFingerDown: Boolean = false
        override var activeMode: PadAction? = null

        var pages: MutableList<MutableList<PadAction>> = mutableListOf(
            mutableListOf(PadAction.MOVE_PANEL, PadAction.NEXT_PAGE, PadAction.CLICK, PadAction.BACK),
            mutableListOf(PadAction.NEXT_PAGE, PadAction.VOLUME_UP, PadAction.HOME, PadAction.TWO_FINGER_PAN),
        )

        override val buttonPageCount: Int get() = pages.size

        var lastCreatedDialog: FakeDialogHandle? = null
        var lastOnPick: ((PadAction) -> Unit)? = null
        var nextDialogThrowOnShow: RuntimeException? = null
        var nextDialogThrowOnDismiss: RuntimeException? = null
        var nextDialogThrowOnIsShowing: RuntimeException? = null
        var dialogShownCount = 0
        var refreshCount = 0
        var lastRefreshAnimate: Boolean? = null
        var hapticRejectCount = 0
        var dragExitUnreachableCount = 0
        var cancelPadTouchCount = 0
        var exitTwoFingerCount = 0
        var cancelDragCount = 0
        var syncTorchCount = 0
        val savedPages = mutableListOf<Pair<Int, List<PadAction>>>()
        val pickerFeedbacks = mutableListOf<ActionPickerFeedback>()

        override fun buttonPages(): List<List<PadAction>> = pages.map { it.toList() }

        override fun activeCustomLayoutForPage(page: Int) = null

        override fun saveButtonPage(page: Int, buttons: List<PadAction>) {
            pages[page] = buttons.toMutableList()
            savedPages += page to buttons.toList()
        }

        override fun refreshPageButtons(animate: Boolean) {
            refreshCount++
            lastRefreshAnimate = animate
        }

        override fun syncTorchCallbackSubscription() {
            syncTorchCount++
        }

        override fun cancelPadTouchState() {
            cancelPadTouchCount++
        }

        override fun exitTwoFinger() {
            exitTwoFingerCount++
            activeMode = null
        }

        override fun cancelDrag() {
            cancelDragCount++
            isDragging = false
        }

        override fun hapticReject() {
            hapticRejectCount++
        }

        override fun showDragExitUnreachable() {
            dragExitUnreachableCount++
        }

        override fun showPickerFeedback(feedback: ActionPickerFeedback) {
            pickerFeedbacks += feedback
        }

        override fun createActionPickerDialog(
            current: PadAction,
            onPick: (PadAction) -> Unit,
            onDismiss: () -> Unit,
        ): ActionPickerDialogHandle {
            lastOnPick = onPick
            return FakeDialogHandle(onDismiss).also {
                it.throwOnShow = nextDialogThrowOnShow
                it.throwOnDismiss = nextDialogThrowOnDismiss
                it.throwOnIsShowing = nextDialogThrowOnIsShowing
                nextDialogThrowOnShow = null
                nextDialogThrowOnDismiss = null
                nextDialogThrowOnIsShowing = null
                lastCreatedDialog = it
            }
        }

        override fun onActionPickerShown() {
            dialogShownCount++
        }
    }

    @Test
    fun switchNextAndPreviewRespectGuardsAndShrinkBounds() {
        val scheduler = FakeScheduler()
        val host = FakeHost()
        val controller = ButtonPageController(host, scheduler)

        assertTrue(controller.switchToNextPage())
        assertEquals(1, controller.activePage)
        assertEquals(1, host.refreshCount)

        // Wrap around
        assertTrue(controller.switchToNextPage())
        assertEquals(0, controller.activePage)

        // Blocked while moving/resizing
        host.isPanelMovingOrResizing = true
        assertFalse(controller.switchToNextPage())
        assertFalse(controller.previewPage(1))
        host.isPanelMovingOrResizing = false

        // Drag lock without reachable exit blocks switching
        host.pages = mutableListOf(
            mutableListOf(PadAction.MOVE_PANEL, PadAction.NEXT_PAGE, PadAction.DRAG_LOCK),
            mutableListOf(PadAction.VOLUME_UP, PadAction.HOME, PadAction.BACK),
        )
        host.isDragging = true
        assertFalse(controller.switchToNextPage())
        assertEquals(0, controller.activePage)
        assertEquals(1, host.hapticRejectCount)
        assertEquals(1, host.dragExitUnreachableCount)

        // Preview clamps out-of-range page and skips no-op same page
        host.isDragging = false
        assertTrue(controller.previewPage(99, animate = false))
        assertEquals(1, controller.activePage)
        assertEquals(false, host.lastRefreshAnimate)
        assertFalse(controller.previewPage(1))

        // Shrinking page list clamps active page safely
        host.pages = mutableListOf(mutableListOf(PadAction.MOVE_PANEL))
        assertEquals(0, controller.clampActivePage(host.buttonPages()))
        assertEquals(listOf(PadAction.MOVE_PANEL), controller.currentPageButtons())
    }

    @Test
    fun autoReturnDefersWhileUserBusyAndResumesAfterPicker() {
        val scheduler = FakeScheduler()
        val host = FakeHost()
        val controller = ButtonPageController(host, scheduler)
        assertTrue(controller.switchToNextPage())

        // Continuous action schedules debounced return
        controller.onButtonActionPerformed(PadAction.VOLUME_UP)
        assertTrue(controller.isPageReturnScheduled)

        // User busy when timer fires -> reschedule instead of returning
        host.isUserBusyForPageReturn = true
        scheduler.advanceBy(PAGE_AUTO_RETURN_DEBOUNCE_MS)
        assertEquals(1, controller.activePage)
        assertTrue(controller.isPageReturnScheduled)

        // Opening picker pauses pending return; dismissing resumes it
        assertTrue(controller.showActionPicker(slot = 2, current = PadAction.HOME))
        assertFalse(controller.isPageReturnScheduled)
        assertNotNull(controller.activeDialog)
        assertTrue(controller.isActiveDialogShowing)

        // Immediate action during open picker is deferred
        controller.onButtonActionPerformed(PadAction.HOME)
        assertEquals(1, controller.activePage)

        // External dismiss resumes auto-return timer
        host.lastCreatedDialog!!.simulateExternalDismiss()
        assertNull(controller.activeDialog)
        assertTrue(controller.isPageReturnScheduled)

        // Timer now returns to page 0 because user is idle
        host.isUserBusyForPageReturn = false
        scheduler.advanceBy(PAGE_AUTO_RETURN_DEBOUNCE_MS)
        assertEquals(0, controller.activePage)
    }

    @Test
    fun dialogShowFailureAndDismissExceptionRollbackCleanly() {
        val scheduler = FakeScheduler()
        val host = FakeHost()
        val controller = ButtonPageController(host, scheduler)
        assertTrue(controller.switchToNextPage())
        controller.schedulePageAutoReturn()
        assertTrue(controller.isPageReturnScheduled)

        // show() throws -> clears active dialog, ends session, resumes auto-return
        host.nextDialogThrowOnShow = IllegalStateException("window token invalid")
        assertFalse(controller.showActionPicker(slot = 2, current = PadAction.HOME))
        assertNull(controller.activeDialog)
        assertFalse(controller.isActiveDialogShowing)
        assertEquals(0, host.dialogShownCount)
        assertTrue(controller.isPageReturnScheduled)

        // Successful open, then dismiss() throws and isShowing throws
        assertTrue(controller.showActionPicker(slot = 2, current = PadAction.HOME))
        val dialog = host.lastCreatedDialog!!
        dialog.throwOnDismiss = IllegalStateException("not attached")
        controller.dismissActiveDialog(allowResumeAutoReturn = false)
        assertNull(controller.activeDialog)
        assertFalse(controller.isPageReturnScheduled)

        // isShowing throws in isActiveDialogShowing -> safely returns false
        assertTrue(controller.showActionPicker(slot = 2, current = PadAction.HOME))
        host.lastCreatedDialog!!.throwOnIsShowing = RuntimeException("dead object")
        assertFalse(controller.isActiveDialogShowing)
        controller.dismissActiveDialog(allowResumeAutoReturn = true)
        assertNull(controller.activeDialog)
    }

    @Test
    fun staleTargetBeforeOpenAndOnCommitAndMoveKeyGuardAreHandled() {
        val scheduler = FakeScheduler()
        val host = FakeHost()
        val controller = ButtonPageController(host, scheduler)
        assertTrue(controller.switchToNextPage())
        controller.schedulePageAutoReturn()

        // Stale before open -> feedback + resume auto-return
        assertFalse(controller.showActionPicker(slot = 2, current = PadAction.BACK))
        assertEquals(listOf(ActionPickerFeedback.TARGET_STALE), host.pickerFeedbacks)
        assertTrue(controller.isPageReturnScheduled)

        // Valid open, then mutate underlying slot before pick -> STALE_TARGET
        assertTrue(controller.showActionPicker(slot = 2, current = PadAction.HOME))
        val pickStale = host.lastOnPick!!
        host.pages[1][2] = PadAction.BACK
        pickStale(PadAction.SCREENSHOT)
        assertEquals(ActionPickerFeedback.TARGET_STALE, host.pickerFeedbacks.last())
        assertTrue(host.savedPages.isEmpty())
        controller.dismissActiveDialog(allowResumeAutoReturn = false)

        // Move key guard violation on multi-page
        assertTrue(controller.previewPage(0))
        assertTrue(controller.showActionPicker(slot = 0, current = PadAction.MOVE_PANEL))
        host.lastOnPick!!(PadAction.SCREENSHOT)
        assertEquals(ActionPickerFeedback.NEED_MOVE_KEY_PAGES, host.pickerFeedbacks.last())
        assertTrue(host.savedPages.isEmpty())
        controller.dismissActiveDialog(allowResumeAutoReturn = false)

        // Move key guard violation on single page
        host.pages = mutableListOf(mutableListOf(PadAction.MOVE_PANEL, PadAction.CLICK))
        assertTrue(controller.showActionPicker(slot = 0, current = PadAction.MOVE_PANEL))
        host.lastOnPick!!(PadAction.SCREENSHOT)
        assertEquals(ActionPickerFeedback.NEED_MOVE_KEY, host.pickerFeedbacks.last())
        controller.dismissActiveDialog(allowResumeAutoReturn = false)
    }

    @Test
    fun commitToNonActivePageDoesNotOverwriteActivePageViewsAndExitsTwoFingerAndDrag() {
        val scheduler = FakeScheduler()
        val host = FakeHost()
        val controller = ButtonPageController(host, scheduler)
        assertTrue(controller.switchToNextPage())

        // Open picker on page 1 where TWO_FINGER_PAN lives
        assertTrue(controller.showActionPicker(slot = 3, current = PadAction.TWO_FINGER_PAN))
        val onPick = host.lastOnPick!!

        // Switch active page to 0 while picker stays open on page 1
        assertTrue(controller.previewPage(0))
        val refreshesBeforeCommit = host.refreshCount
        host.activeMode = PadAction.TWO_FINGER_PAN
        host.isPadFingerDown = true
        host.isDragging = true
        host.padDragLockGestureEnabled = false

        // Commit replaces TWO_FINGER_PAN on page 1 with SCREENSHOT
        onPick(PadAction.SCREENSHOT)
        assertEquals(listOf(1 to listOf(PadAction.NEXT_PAGE, PadAction.VOLUME_UP, PadAction.HOME, PadAction.SCREENSHOT)), host.savedPages)
        // Must NOT refresh active page 0 views, instead syncs torch subscription
        assertEquals(refreshesBeforeCommit, host.refreshCount)
        assertEquals(1, host.syncTorchCount)
        // Unreachable two-finger & drag lock are canceled
        assertEquals(1, host.cancelPadTouchCount)
        assertEquals(1, host.exitTwoFingerCount)
        assertEquals(1, host.cancelDragCount)

        // Late pick on already-committed session is ignored
        onPick(PadAction.SETTINGS)
        assertEquals(1, host.savedPages.size)
    }

    @Test
    fun onScreenOffResetsSubPageAndReportsWasSubPage() {
        val scheduler = FakeScheduler()
        val host = FakeHost()
        val controller = ButtonPageController(host, scheduler)

        assertFalse(controller.onScreenOff())
        assertTrue(controller.switchToNextPage())
        controller.schedulePageAutoReturn()
        assertTrue(controller.onScreenOff())
        assertEquals(0, controller.activePage)
        assertFalse(controller.isPageReturnScheduled)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun captureSnapshotHandlesNotReadyAndOutOfBounds() {
        val scheduler = FakeScheduler()
        val host = FakeHost().apply { isReady = false }
        val controller = ButtonPageController(host, scheduler)
        assertNull(controller.capturePageLayoutSnapshot(0))

        host.isReady = true
        assertNull(controller.capturePageLayoutSnapshot(-1))
        assertNull(controller.capturePageLayoutSnapshot(2))
        assertEquals(
            ButtonPageLayoutSnapshot(customLayoutEnabled = false, presetButtonCount = 4, customLayout = null),
            controller.capturePageLayoutSnapshot(0),
        )
    }

    @Test
    fun extraEdgePathsCoverEmptyPagesDestroyedHostAndTrappedSubPage() {
        val scheduler = FakeScheduler()
        val host = FakeHost()
        val controller = ButtonPageController(host, scheduler)

        // Destroyed host blocks showActionPicker and schedulePageAutoReturn
        host.isDestroyed = true
        assertFalse(controller.showActionPicker(0, PadAction.MOVE_PANEL))
        controller.schedulePageAutoReturn()
        assertFalse(controller.isPageReturnScheduled)

        // Empty pages handled safely
        host.isDestroyed = false
        host.pages = mutableListOf()
        assertEquals(0, controller.clampActivePage(emptyList()))
        assertTrue(controller.currentPageButtons().isEmpty())
        assertFalse(controller.showActionPicker(0, PadAction.MOVE_PANEL))

        // Trapped sub-page (no NEXT_PAGE) resumes auto-return even when setting disabled
        host.pages = mutableListOf(
            mutableListOf(PadAction.MOVE_PANEL, PadAction.NEXT_PAGE),
            mutableListOf(PadAction.VOLUME_UP, PadAction.HOME),
        )
        host.buttonPageAutoReturn = false
        assertTrue(controller.switchToNextPage())
        controller.resumeAutoReturnAfterPicker()
        assertTrue(controller.isPageReturnScheduled)

        // Commit on active page refreshes buttons
        assertTrue(controller.showActionPicker(slot = 1, current = PadAction.HOME))
        val refreshesBefore = host.refreshCount
        host.lastOnPick!!(PadAction.BACK)
        assertEquals(refreshesBefore + 1, host.refreshCount)

        // Dismiss dialog + resetEditSession clears dialog and session cleanly
        controller.dismissActiveDialog(allowResumeAutoReturn = false)
        controller.resetEditSession()
        assertNull(controller.activeDialog)

        // Return to first page when panel hidden silently resets activePage
        host.isFullPanelVisible = false
        controller.returnToFirstPage(deferIfTouching = false)
        assertEquals(0, controller.activePage)

        // Dialog creation throwing rolls back session and resumes auto-return
        host.isFullPanelVisible = true
        host.buttonPageAutoReturn = true
        assertTrue(controller.switchToNextPage())
        controller.schedulePageAutoReturn()
        val throwingHost = object : ButtonPageHost by host {
            override fun createActionPickerDialog(
                current: PadAction,
                onPick: (PadAction) -> Unit,
                onDismiss: () -> Unit,
            ): ActionPickerDialogHandle {
                throw IllegalStateException("dialog inflate failed")
            }
        }
        val throwingController = ButtonPageController(throwingHost, scheduler)
        assertTrue(throwingController.switchToNextPage())
        throwingController.schedulePageAutoReturn()
        var thrown: Throwable? = null
        try {
            throwingController.showActionPicker(slot = 1, current = PadAction.BACK)
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue(thrown is IllegalStateException)
        assertTrue(throwingController.isPageReturnScheduled)
    }
}
