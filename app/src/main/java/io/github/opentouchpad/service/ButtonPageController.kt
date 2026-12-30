package io.github.opentouchpad.service

import io.github.opentouchpad.ButtonPageLayoutSnapshot
import io.github.opentouchpad.ButtonSlotCommitStatus
import io.github.opentouchpad.ButtonSlotEditSession
import io.github.opentouchpad.ButtonSlotEditTarget
import io.github.opentouchpad.CustomLayoutConfig
import io.github.opentouchpad.PAGE_AUTO_RETURN_DEBOUNCE_MS
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.PageReturnPolicy
import io.github.opentouchpad.canExitPadMode
import io.github.opentouchpad.canFinishDragLock
import io.github.opentouchpad.nextButtonPage
import io.github.opentouchpad.resolvePageAutoReturn

internal enum class ActionPickerFeedback {
    TARGET_STALE,
    NEED_MOVE_KEY,
    NEED_MOVE_KEY_PAGES,
}

internal interface ActionPickerDialogHandle {
    val isShowing: Boolean
    fun show()
    fun dismiss()
    fun clearWatchOutsideTouchFlag()
}

internal interface ButtonPageHost {
    val isReady: Boolean
    val isDestroyed: Boolean
    val isScreenOff: Boolean
    val isFullPanelVisible: Boolean
    val isPanelMovingOrResizing: Boolean
    val isUserBusyForPageReturn: Boolean
    val buttonPageCount: Int
    val buttonPageAutoReturn: Boolean
    val customLayoutEnabled: Boolean
    val presetButtonCount: Int
    val panelPositionLocked: Boolean
    val padDragLockGestureEnabled: Boolean
    val isDragging: Boolean
    val isPadFingerDown: Boolean
    val activeMode: PadAction?

    fun buttonPages(): List<List<PadAction>>
    fun activeCustomLayoutForPage(page: Int): CustomLayoutConfig?
    fun saveButtonPage(page: Int, buttons: List<PadAction>)
    fun refreshPageButtons(animate: Boolean)
    fun syncTorchCallbackSubscription()
    fun cancelPadTouchState()
    fun exitTwoFinger()
    fun cancelDrag()
    fun hapticReject()
    fun showDragExitUnreachable()
    fun showPickerFeedback(feedback: ActionPickerFeedback)
    fun createActionPickerDialog(
        current: PadAction,
        onPick: (PadAction) -> Unit,
        onDismiss: () -> Unit,
    ): ActionPickerDialogHandle
    fun onActionPickerShown()
}

/**
 * Pure-JVM coordinator for button page switching, auto-return timer, and action-picker edit sessions:
 * - Guards page switches against unreachable drag-lock and shrinking page counts;
 * - Defers or resumes auto-return cleanly across user touch interactions and picker open/dismiss lifecycles;
 * - Protects against dialog `show()` / `dismiss()` / `isShowing` exceptions, stale targets, and cross-page commits.
 */
internal class ButtonPageController(
    private val host: ButtonPageHost,
    private val scheduler: GestureDispatchScheduler,
) {
    var activePage: Int = 0
        private set

    var lastAppliedPageConfig: CustomLayoutConfig? = null

    var isPageReturnScheduled: Boolean = false
        private set

    var activeDialog: ActionPickerDialogHandle? = null
        private set

    private val editSession = ButtonSlotEditSession()

    private val pageReturnRunnable: Runnable = Runnable {
        isPageReturnScheduled = false
        if (host.activeMode == null) {
            returnToFirstPage(deferIfTouching = true)
        }
    }

    val isActiveDialogShowing: Boolean
        get() = activeDialog?.let { runCatching { it.isShowing }.getOrDefault(false) } == true

    fun currentPageButtons(): List<PadAction> {
        val pages = host.buttonPages()
        if (pages.isEmpty()) return emptyList()
        return pages[activePage.coerceIn(0, pages.lastIndex)]
    }

    fun clampActivePage(pages: List<List<PadAction>>): Int {
        if (pages.isEmpty()) {
            activePage = 0
            return 0
        }
        val clamped = activePage.coerceIn(0, pages.lastIndex)
        activePage = clamped
        return clamped
    }

    fun cancelPageAutoReturn() {
        isPageReturnScheduled = false
        scheduler.removeCallbacks(pageReturnRunnable)
    }

    fun schedulePageAutoReturn() {
        if (host.isDestroyed || host.isScreenOff || !host.isReady) {
            cancelPageAutoReturn()
            return
        }
        if (!host.isFullPanelVisible || activePage <= 0 || host.buttonPageCount <= 1) {
            cancelPageAutoReturn()
            return
        }
        isPageReturnScheduled = true
        scheduler.removeCallbacks(pageReturnRunnable)
        scheduler.postDelayed(pageReturnRunnable, PAGE_AUTO_RETURN_DEBOUNCE_MS)
    }

    fun resumeAutoReturnAfterPicker() {
        if (host.isDestroyed || host.isScreenOff || !host.isReady) return
        if (!host.isFullPanelVisible || activePage <= 0) return
        if (host.buttonPageCount <= 1 || host.activeMode != null) return
        if (host.buttonPageAutoReturn || PadAction.NEXT_PAGE !in currentPageButtons()) {
            schedulePageAutoReturn()
        }
    }

    fun capturePageLayoutSnapshot(page: Int): ButtonPageLayoutSnapshot? {
        if (!host.isReady) return null
        if (page !in 0 until host.buttonPageCount) return null
        val customEnabled = host.customLayoutEnabled
        return ButtonPageLayoutSnapshot(
            customLayoutEnabled = customEnabled,
            presetButtonCount = host.presetButtonCount,
            customLayout = if (customEnabled) host.activeCustomLayoutForPage(page) else null,
        )
    }

    fun resetButtonPageState() {
        activePage = 0
        cancelPageAutoReturn()
    }

    fun onScreenOff(): Boolean {
        val wasSubPage = activePage != 0
        resetButtonPageState()
        return wasSubPage
    }

    fun resetEditSession() {
        editSession.reset()
    }

    fun returnToFirstPage(deferIfTouching: Boolean = false) {
        cancelPageAutoReturn()
        if (activePage == 0 || !host.isFullPanelVisible) {
            activePage = 0
            return
        }
        if (deferIfTouching && editSession.shouldDeferScheduledPageReturn()) {
            return
        }
        if (deferIfTouching && host.isUserBusyForPageReturn) {
            schedulePageAutoReturn()
            return
        }
        if (!canSwitchToPage(0)) return
        activePage = 0
        host.refreshPageButtons(animate = true)
    }

    fun checkTwoFingerExit(pages: List<List<PadAction>>) {
        val mode = host.activeMode?.takeIf { it.isTwoFinger } ?: return
        if (!canExitPadMode(pages, activePage, mode)) {
            if (host.isPadFingerDown) host.cancelPadTouchState()
            host.exitTwoFinger()
        }
    }

    fun canSwitchToPage(target: Int): Boolean {
        if (!host.isDragging || canFinishDragLock(host.buttonPages(), host.padDragLockGestureEnabled, target)) {
            return true
        }
        host.hapticReject()
        host.showDragExitUnreachable()
        return false
    }

    fun switchToNextPage(): Boolean {
        if (!host.isFullPanelVisible || host.isPanelMovingOrResizing) return false
        cancelPageAutoReturn()
        val pageCount = host.buttonPageCount
        if (pageCount <= 1) return false
        val target = nextButtonPage(activePage, pageCount)
        if (!canSwitchToPage(target)) return false
        activePage = target
        host.refreshPageButtons(animate = true)
        return true
    }

    fun previewPage(page: Int, animate: Boolean = true): Boolean {
        if (!host.isReady || !host.isFullPanelVisible || host.isPanelMovingOrResizing) return false
        val pageCount = host.buttonPageCount
        if (pageCount <= 1) return false
        val target = page.coerceIn(0, pageCount - 1)
        cancelPageAutoReturn()
        if (activePage == target || !canSwitchToPage(target)) return false
        activePage = target
        host.refreshPageButtons(animate = animate)
        return true
    }

    fun onButtonActionPerformed(action: PadAction) {
        if (action == PadAction.NEXT_PAGE) {
            switchToNextPage()
            return
        }
        val pageCount = host.buttonPageCount
        if (pageCount <= 1 || activePage <= 0) return
        val policy = resolvePageAutoReturn(
            action = action,
            pageCount = pageCount,
            activePage = activePage,
            autoReturnEnabled = host.buttonPageAutoReturn,
            pageHasNextKey = PadAction.NEXT_PAGE in currentPageButtons(),
            dragLockActive = host.isDragging,
            twoFingerActive = host.activeMode?.isTwoFinger == true,
        )
        if (editSession.interceptAutoReturn(policy)) {
            cancelPageAutoReturn()
            return
        }
        when (policy) {
            PageReturnPolicy.NONE -> Unit
            PageReturnPolicy.IMMEDIATE -> returnToFirstPage(deferIfTouching = true)
            PageReturnPolicy.DEBOUNCED -> schedulePageAutoReturn()
        }
    }

    fun dismissActiveDialog(allowResumeAutoReturn: Boolean = false) {
        val dialog = activeDialog
        activeDialog = null
        val shouldResume = editSession.end(allowResumeAutoReturn = allowResumeAutoReturn)
        dialog?.let { runCatching { if (it.isShowing) it.dismiss() } }
        if (shouldResume) {
            resumeAutoReturnAfterPicker()
        }
    }

    fun showActionPicker(slot: Int, current: PadAction): Boolean {
        if (host.isDestroyed || !host.isReady) return false
        val hadPendingReturn = isPageReturnScheduled || editSession.hasDeferredAutoReturn
        dismissActiveDialog(allowResumeAutoReturn = false)
        cancelPageAutoReturn()

        val pages = host.buttonPages()
        if (pages.isEmpty()) {
            host.showPickerFeedback(ActionPickerFeedback.TARGET_STALE)
            if (hadPendingReturn) resumeAutoReturnAfterPicker()
            return false
        }
        val targetPage = activePage.coerceIn(0, pages.lastIndex)
        val layoutSnapshot = capturePageLayoutSnapshot(targetPage)
        if (layoutSnapshot == null ||
            slot !in pages[targetPage].indices ||
            pages[targetPage][slot] != current
        ) {
            host.showPickerFeedback(ActionPickerFeedback.TARGET_STALE)
            if (hadPendingReturn) {
                resumeAutoReturnAfterPicker()
            }
            return false
        }

        val target = ButtonSlotEditTarget(
            page = targetPage,
            layout = layoutSnapshot,
            slot = slot,
            originalAction = current,
        )
        val sessionId = editSession.begin(target = target, hadPendingAutoReturn = hadPendingReturn)
        lateinit var dialog: ActionPickerDialogHandle
        dialog = try {
            host.createActionPickerDialog(
                current = current,
                onPick = { picked ->
                    val currentPages = host.buttonPages()
                    val result = editSession.validateAndCommit(
                        sessionId = sessionId,
                        picked = picked,
                        currentPages = currentPages,
                        currentLayoutForTargetPage = capturePageLayoutSnapshot(target.page),
                        positionLocked = host.panelPositionLocked,
                    )
                    when (result.status) {
                        ButtonSlotCommitStatus.INACTIVE_SESSION -> return@createActionPickerDialog
                        ButtonSlotCommitStatus.STALE_TARGET -> {
                            host.showPickerFeedback(ActionPickerFeedback.TARGET_STALE)
                            return@createActionPickerDialog
                        }
                        ButtonSlotCommitStatus.MOVE_KEY_GUARD_VIOLATED -> {
                            host.showPickerFeedback(
                                if (currentPages.size > 1) {
                                    ActionPickerFeedback.NEED_MOVE_KEY_PAGES
                                } else {
                                    ActionPickerFeedback.NEED_MOVE_KEY
                                },
                            )
                            return@createActionPickerDialog
                        }
                        ButtonSlotCommitStatus.APPLIED -> {
                            val updatedPages = result.updatedPages ?: return@createActionPickerDialog
                            val commitPage = result.targetPage
                            host.saveButtonPage(commitPage, updatedPages[commitPage])
                            checkTwoFingerExit(updatedPages)
                            if (host.isDragging && !canFinishDragLock(updatedPages, host.padDragLockGestureEnabled, activePage)) {
                                host.cancelDrag()
                            }
                            if (activePage == commitPage) {
                                if (host.isFullPanelVisible) {
                                    host.refreshPageButtons(animate = true)
                                }
                            } else {
                                host.syncTorchCallbackSubscription()
                            }
                        }
                    }
                },
                onDismiss = {
                    if (activeDialog === dialog) {
                        activeDialog = null
                    }
                    if (editSession.end(sessionId = sessionId, allowResumeAutoReturn = true)) {
                        resumeAutoReturnAfterPicker()
                    }
                },
            )
        } catch (e: RuntimeException) {
            if (editSession.end(sessionId = sessionId, allowResumeAutoReturn = true)) {
                resumeAutoReturnAfterPicker()
            }
            throw e
        }
        activeDialog = dialog
        val shown = runCatching { dialog.show() }.isSuccess
        if (shown) {
            dialog.clearWatchOutsideTouchFlag()
            host.onActionPickerShown()
            return true
        }
        if (activeDialog === dialog) {
            activeDialog = null
        }
        if (editSession.end(sessionId = sessionId, allowResumeAutoReturn = true)) {
            resumeAutoReturnAfterPicker()
        }
        return false
    }
}
