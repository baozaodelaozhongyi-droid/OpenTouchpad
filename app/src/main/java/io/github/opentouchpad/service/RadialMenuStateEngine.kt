package io.github.opentouchpad.service

import io.github.opentouchpad.BallRadialInteractionMode
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.isBallRadialRepeatableAction
import io.github.opentouchpad.shouldShowRadialTitlePill

internal enum class RadialMenuKind {
    QUICK_TOOLS,
    ROTATION_CONTROL,
}

internal enum class RadialToggleDecision {
    DISMISS,
    OPEN,
}

internal enum class RadialDragReleaseOutcome {
    EXECUTE_HOVERED,
    TRANSITION_TO_TAP_MODE,
    CANCEL_AND_DISMISS,
}

internal enum class RadialActionExecutionPlan {
    OPEN_ROTATION_CONTROL,
    DISMISS_IMMEDIATE_AND_DELAY_SCREENSHOT,
    KEEP_OPEN_PAGE_TURN_PASS_THROUGH,
    KEEP_OPEN_PERFORM_DIRECT,
    DISMISS_IMMEDIATE_AND_PERFORM,
    DISMISS_ANIMATED_AND_PERFORM,
}

internal fun radialKindForAction(action: PadAction): RadialMenuKind =
    if (action == PadAction.ROTATION_CONTROL) RadialMenuKind.ROTATION_CONTROL else RadialMenuKind.QUICK_TOOLS

internal fun resolveRadialToggleDecision(
    isOpen: Boolean,
    isDismissing: Boolean,
    activeKind: RadialMenuKind?,
    requestedKind: RadialMenuKind,
): RadialToggleDecision =
    if (isOpen && !isDismissing && activeKind == requestedKind) {
        RadialToggleDecision.DISMISS
    } else {
        RadialToggleDecision.OPEN
    }

internal fun resolveRadialDragReleaseOutcome(
    hoveredIndex: Int,
    actionCount: Int,
    interactionMode: BallRadialInteractionMode,
    enteredItem: Boolean,
): RadialDragReleaseOutcome = when {
    hoveredIndex in 0 until actionCount -> RadialDragReleaseOutcome.EXECUTE_HOVERED
    interactionMode == BallRadialInteractionMode.HYBRID && !enteredItem ->
        RadialDragReleaseOutcome.TRANSITION_TO_TAP_MODE
    else -> RadialDragReleaseOutcome.CANCEL_AND_DISMISS
}

internal fun isRadialPageTurnAction(action: PadAction): Boolean =
    action == PadAction.PAGE_UP ||
        action == PadAction.PAGE_DOWN ||
        action == PadAction.PAGE_LEFT ||
        action == PadAction.PAGE_RIGHT

internal fun resolveRadialActionExecutionPlan(
    action: PadAction,
    fromDragRelease: Boolean,
    keepOpenRepeatable: Boolean,
    hasOverlay: Boolean,
): RadialActionExecutionPlan = when {
    action == PadAction.ROTATION_CONTROL -> RadialActionExecutionPlan.OPEN_ROTATION_CONTROL
    action == PadAction.SCREENSHOT -> RadialActionExecutionPlan.DISMISS_IMMEDIATE_AND_DELAY_SCREENSHOT
    !fromDragRelease && keepOpenRepeatable && isBallRadialRepeatableAction(action) -> {
        if (isRadialPageTurnAction(action) && hasOverlay) {
            RadialActionExecutionPlan.KEEP_OPEN_PAGE_TURN_PASS_THROUGH
        } else {
            RadialActionExecutionPlan.KEEP_OPEN_PERFORM_DIRECT
        }
    }
    action == PadAction.MINIMIZE -> RadialActionExecutionPlan.DISMISS_IMMEDIATE_AND_PERFORM
    else -> RadialActionExecutionPlan.DISMISS_ANIMATED_AND_PERFORM
}

internal interface RadialMenuStateHost {
    val interactionMode: BallRadialInteractionMode
    val keepOpenRepeatable: Boolean

    fun areAnimatorsEnabled(): Boolean
    fun requestShow(dragSession: Boolean, kind: RadialMenuKind)
    fun setOverlayTouchable(touchable: Boolean): Boolean
    fun setHoverVisual(index: Int, hovered: Boolean)
    fun showOrUpdateTitlePill(action: PadAction, alreadyAttached: Boolean): Boolean
    fun hideTitlePill(immediate: Boolean, expectedGeneration: Int, wasAttached: Boolean)
    fun animateRepeatablePressBounce(actionIndex: Int)
    fun startDismissAnimation(generation: Int, wasBoundToBall: Boolean, selectedIndex: Int)
    fun onDismissImmediate(wasBoundToBall: Boolean)
    fun onClearOverlayAfterAnimatedDismiss()
    fun onBallBoundOpen(dragSession: Boolean)
    fun onBallBoundRestore(animated: Boolean)
    fun onBallBoundTransitionToTapMode()
    fun onStandaloneHubBorderNormal()
    fun onNonDragSessionOpened()
    fun clearBallHubPull()
    fun syncTorchCallbackSubscription()
    fun performAction(action: PadAction, withHaptic: Boolean)
    fun haptic(actionIndex: Int)
    fun hapticLatch(actionIndex: Int)
    fun hapticEdgeTick()
    fun hapticCancel()
    fun hapticHub()
}

/**
 * 纯 JVM 可测的环形菜单生命周期、代数防竞态、悬停/拖选、翻页穿透与延迟截屏状态机：
 * 1. 统一持有 `isOpen` / `activeKind` / `boundToBall` / `dragSession` / `hoveredIndex` / `isDismissing` /
 *    `generation` / `titlePillGeneration` / `passThroughActive` / `pendingPageTurnAction` / `openedAtMs`；
 * 2. 3 个定时任务（延迟截屏、翻页穿透派发、翻页可触控恢复）统一通过 [GestureDispatchScheduler] 与单调令牌管理；
 * 3. 零 `android.*` 依赖，所有窗口与视图动画经窄契约 [RadialMenuStateHost] 回调。
 */
internal class RadialMenuStateEngine(
    private val host: RadialMenuStateHost,
    private val scheduler: GestureDispatchScheduler,
    private val clock: GestureClock,
) {
    companion object {
        const val SCREENSHOT_DISMISS_DELAY_MS = 120L
        const val PAGE_TURN_RESTORE_DELAY_MS = 280L
        const val OUTSIDE_TOUCH_GUARD_MS = 160L
    }

    var isOpen: Boolean = false
        private set

    var activeKind: RadialMenuKind? = null
        private set

    var boundToBall: Boolean = false
        private set

    var dragSession: Boolean = false
        private set

    var dragEnteredItem: Boolean = false
        private set

    var hoveredIndex: Int = -1
        private set

    var isDismissing: Boolean = false
        private set

    var generation: Int = 0
        private set

    var titlePillGeneration: Int = 0
        private set

    var titlePillAttached: Boolean = false
        private set

    var passThroughActive: Boolean = false
        private set

    var pendingPageTurnAction: PadAction? = null
        private set

    var openedAtMs: Long = 0L
        private set

    var actions: List<PadAction> = emptyList()
        private set

    val isQuickToolsOpen: Boolean
        get() = isOpen && !isDismissing && activeKind == RadialMenuKind.QUICK_TOOLS

    private var screenshotToken: Int = 0
    private var pendingScreenshotRunnable: Runnable? = null

    private var pageTurnToken: Int = 0
    private var pendingPageTurnDispatchRunnable: Runnable? = null
    private var pendingPageTurnRestoreRunnable: Runnable? = null

    private fun cancelPageTurnPassThrough() {
        pageTurnToken++
        pendingPageTurnDispatchRunnable?.let { scheduler.removeCallbacks(it) }
        pendingPageTurnDispatchRunnable = null
        pendingPageTurnRestoreRunnable?.let { scheduler.removeCallbacks(it) }
        pendingPageTurnRestoreRunnable = null
        passThroughActive = false
        pendingPageTurnAction = null
    }

    fun kindForAction(action: PadAction): RadialMenuKind = radialKindForAction(action)

    fun toggle(dragSession: Boolean, kind: RadialMenuKind = RadialMenuKind.QUICK_TOOLS) {
        when (
            resolveRadialToggleDecision(
                isOpen = isOpen,
                isDismissing = isDismissing,
                activeKind = activeKind,
                requestedKind = kind,
            )
        ) {
            RadialToggleDecision.DISMISS -> dismiss(immediate = false)
            RadialToggleDecision.OPEN -> host.requestShow(dragSession = dragSession, kind = kind)
        }
    }

    fun dismissRotationControl(immediate: Boolean = false) {
        if (activeKind == RadialMenuKind.ROTATION_CONTROL) {
            dismiss(immediate = immediate)
        }
    }

    fun cancelPendingScreenshot() {
        screenshotToken++
        pendingScreenshotRunnable?.let { scheduler.removeCallbacks(it) }
        pendingScreenshotRunnable = null
    }

    fun destroy() {
        dismiss(immediate = true)
        cancelPendingScreenshot()
    }

    fun onBeforeShowNewSession() {
        if (isOpen) {
            dismiss(immediate = true)
        }
    }

    fun onSessionAttached(
        kind: RadialMenuKind,
        boundToBall: Boolean,
        dragSession: Boolean,
        actions: List<PadAction>,
    ) {
        cancelPageTurnPassThrough()
        generation++
        isOpen = true
        activeKind = kind
        this.boundToBall = boundToBall
        openedAtMs = clock.uptimeMillis()
        this.actions = actions
        titlePillAttached = false
        titlePillGeneration++
        this.dragSession = dragSession
        dragEnteredItem = false
        hoveredIndex = -1
        isDismissing = false
        host.syncTorchCallbackSubscription()
        if (!dragSession) {
            host.onNonDragSessionOpened()
        }
        if (boundToBall) {
            host.onBallBoundOpen(dragSession = dragSession)
        }
    }

    private fun clearSessionState() {
        isOpen = false
        activeKind = null
        boundToBall = false
        openedAtMs = 0L
        cancelPageTurnPassThrough()
        actions = emptyList()
        titlePillAttached = false
        titlePillGeneration++
        dragSession = false
        dragEnteredItem = false
        hoveredIndex = -1
        isDismissing = false
        host.clearBallHubPull()
        host.syncTorchCallbackSubscription()
    }

    private fun removeTitlePill(immediate: Boolean) {
        val pillGen = ++titlePillGeneration
        val wasAttached = titlePillAttached
        titlePillAttached = false
        host.hideTitlePill(immediate = immediate, expectedGeneration = pillGen, wasAttached = wasAttached)
    }

    fun shouldRemoveTitlePillOnHideAnimationEnd(expectedGeneration: Int): Boolean =
        !titlePillAttached && titlePillGeneration == expectedGeneration

    fun dismiss(immediate: Boolean = false, selectedIndex: Int = -1) {
        dragSession = false
        dragEnteredItem = false
        hoveredIndex = -1
        cancelPageTurnPassThrough()

        if (!isOpen) {
            removeTitlePill(immediate = true)
            if (boundToBall) {
                boundToBall = false
                host.onBallBoundRestore(animated = false)
            }
            return
        }

        val wasBoundToBall = boundToBall

        if (immediate || !host.areAnimatorsEnabled()) {
            generation++
            removeTitlePill(immediate = true)
            clearSessionState()
            host.onDismissImmediate(wasBoundToBall = wasBoundToBall)
            return
        }

        if (isDismissing) return
        if (!host.setOverlayTouchable(false)) {
            generation++
            removeTitlePill(immediate = true)
            clearSessionState()
            host.onDismissImmediate(wasBoundToBall = wasBoundToBall)
            return
        }
        isDismissing = true
        host.syncTorchCallbackSubscription()
        boundToBall = false
        val gen = ++generation
        removeTitlePill(immediate = false)
        if (wasBoundToBall) {
            host.onBallBoundRestore(animated = true)
        }
        host.startDismissAnimation(
            generation = gen,
            wasBoundToBall = wasBoundToBall,
            selectedIndex = selectedIndex,
        )
    }

    fun onDismissAnimationFinished(expectedGeneration: Int, cancelled: Boolean): Boolean {
        if (cancelled || !isOpen || !isDismissing || generation != expectedGeneration) return false
        clearSessionState()
        host.onClearOverlayAfterAnimatedDismiss()
        return true
    }

    fun onOutsideTouch(): Boolean {
        if (isOpen &&
            !isDismissing &&
            !dragSession &&
            !passThroughActive &&
            clock.uptimeMillis() - openedAtMs >= OUTSIDE_TOUCH_GUARD_MS
        ) {
            dismiss(immediate = false)
            return true
        }
        return false
    }

    fun updateDragHoverIndex(newIdx: Int) {
        if (!isOpen || isDismissing) return
        if (newIdx != hoveredIndex) {
            val prevIdx = hoveredIndex
            hoveredIndex = newIdx
            if (prevIdx >= 0) {
                host.setHoverVisual(prevIdx, hovered = false)
            }
            if (newIdx >= 0) {
                dragEnteredItem = true
                host.setHoverVisual(newIdx, hovered = true)
                host.hapticEdgeTick()
            }
            updateTitlePillForHover(hoveredIndex = newIdx, dragPrompt = true)
        }
    }

    private fun updateTitlePillForHover(hoveredIndex: Int, dragPrompt: Boolean) {
        if (!shouldShowRadialTitlePill(dragPrompt, hoveredIndex, actions.size)) {
            removeTitlePill(immediate = false)
            return
        }
        val action = actions.getOrNull(hoveredIndex) ?: return
        val needsAttach = !titlePillAttached
        if (needsAttach) {
            titlePillGeneration++
        }
        val attached = host.showOrUpdateTitlePill(action = action, alreadyAttached = !needsAttach)
        if (needsAttach && attached) {
            titlePillAttached = true
        }
    }

    fun finishDragSessionOnRelease(
        onSessionConsumed: () -> Unit = {},
        onResetUnboundBall: () -> Unit = {},
    ): Boolean {
        if (!dragSession) return false
        val hoveredIdx = hoveredIndex
        val enteredItem = dragEnteredItem
        dragSession = false
        onSessionConsumed()
        if (!boundToBall) {
            onResetUnboundBall()
        }
        when (
            resolveRadialDragReleaseOutcome(
                hoveredIndex = hoveredIdx,
                actionCount = actions.size,
                interactionMode = host.interactionMode,
                enteredItem = enteredItem,
            )
        ) {
            RadialDragReleaseOutcome.EXECUTE_HOVERED -> {
                executeAction(
                    action = actions[hoveredIdx],
                    fromDragRelease = true,
                    actionIndex = hoveredIdx,
                )
            }
            RadialDragReleaseOutcome.TRANSITION_TO_TAP_MODE -> {
                transitionToTapMode()
            }
            RadialDragReleaseOutcome.CANCEL_AND_DISMISS -> {
                host.hapticCancel()
                dismiss(immediate = false)
            }
        }
        return true
    }

    private fun transitionToTapMode() {
        dragSession = false
        dragEnteredItem = false
        host.clearBallHubPull()
        if (hoveredIndex >= 0) {
            host.setHoverVisual(hoveredIndex, hovered = false)
        }
        hoveredIndex = -1
        if (boundToBall) {
            host.onBallBoundTransitionToTapMode()
        } else {
            host.onStandaloneHubBorderNormal()
        }
        removeTitlePill(immediate = false)
    }

    fun onHubDragDown() {
        dragEnteredItem = false
        hoveredIndex = -1
    }

    fun onHubDragRelease(wasDragged: Boolean) {
        if (!isOpen || isDismissing) return
        if (wasDragged) {
            val idx = hoveredIndex
            if (idx in actions.indices) {
                executeAction(
                    action = actions[idx],
                    fromDragRelease = true,
                    actionIndex = idx,
                )
            } else {
                host.hapticCancel()
                dismiss(immediate = false)
            }
        } else {
            host.hapticHub()
            dismiss(immediate = false)
        }
    }

    fun onHubDragCancel(wasDragged: Boolean) {
        if (wasDragged && hoveredIndex >= 0) {
            host.setHoverVisual(hoveredIndex, hovered = false)
            hoveredIndex = -1
        }
        if (wasDragged) {
            if (!boundToBall) {
                host.onStandaloneHubBorderNormal()
            }
            removeTitlePill(immediate = false)
        }
    }

    fun executeAction(
        action: PadAction,
        fromDragRelease: Boolean,
        actionIndex: Int = -1,
    ) {
        if (!isOpen || isDismissing) return
        when (
            resolveRadialActionExecutionPlan(
                action = action,
                fromDragRelease = fromDragRelease,
                keepOpenRepeatable = host.keepOpenRepeatable,
                hasOverlay = isOpen,
            )
        ) {
            RadialActionExecutionPlan.OPEN_ROTATION_CONTROL -> {
                if (fromDragRelease) host.hapticLatch(actionIndex) else host.haptic(actionIndex)
                host.requestShow(dragSession = false, kind = RadialMenuKind.ROTATION_CONTROL)
            }
            RadialActionExecutionPlan.DISMISS_IMMEDIATE_AND_DELAY_SCREENSHOT -> {
                if (fromDragRelease) host.hapticLatch(actionIndex) else host.haptic(actionIndex)
                dismiss(immediate = true)
                cancelPendingScreenshot()
                val expectedToken = screenshotToken
                val screenshotTask = Runnable {
                    if (screenshotToken != expectedToken) return@Runnable
                    pendingScreenshotRunnable = null
                    host.performAction(PadAction.SCREENSHOT, withHaptic = false)
                }
                pendingScreenshotRunnable = screenshotTask
                scheduler.postDelayed(screenshotTask, SCREENSHOT_DISMISS_DELAY_MS)
            }
            RadialActionExecutionPlan.KEEP_OPEN_PAGE_TURN_PASS_THROUGH -> {
                val wasPassThrough = passThroughActive
                cancelPageTurnPassThrough()
                if (!host.setOverlayTouchable(false)) {
                    if (wasPassThrough) {
                        dismiss(immediate = true)
                    }
                    return
                }
                host.haptic(actionIndex)
                host.animateRepeatablePressBounce(actionIndex)
                passThroughActive = true
                pendingPageTurnAction = action
                val expectedGen = generation
                val expectedToken = pageTurnToken
                val dispatchTask = Runnable {
                    if (!isOpen || isDismissing || !passThroughActive ||
                        generation != expectedGen || pageTurnToken != expectedToken
                    ) {
                        return@Runnable
                    }
                    pendingPageTurnDispatchRunnable = null
                    val act = pendingPageTurnAction ?: return@Runnable
                    pendingPageTurnAction = null
                    host.performAction(act, withHaptic = false)
                    if (!isOpen || isDismissing || !passThroughActive ||
                        generation != expectedGen || pageTurnToken != expectedToken
                    ) {
                        return@Runnable
                    }
                    pendingPageTurnRestoreRunnable?.let { scheduler.removeCallbacks(it) }
                    val restoreTask = Runnable {
                        if (!isOpen || isDismissing || !passThroughActive ||
                            generation != expectedGen || pageTurnToken != expectedToken
                        ) {
                            return@Runnable
                        }
                        pendingPageTurnRestoreRunnable = null
                        if (host.setOverlayTouchable(true)) {
                            passThroughActive = false
                        } else {
                            dismiss(immediate = true)
                        }
                    }
                    pendingPageTurnRestoreRunnable = restoreTask
                    scheduler.postDelayed(restoreTask, PAGE_TURN_RESTORE_DELAY_MS)
                }
                pendingPageTurnDispatchRunnable = dispatchTask
                scheduler.postDelayed(
                    dispatchTask,
                    GestureQueueEngine.OVERLAY_PASS_THROUGH_DELAY_MS,
                )
            }
            RadialActionExecutionPlan.KEEP_OPEN_PERFORM_DIRECT -> {
                host.haptic(actionIndex)
                host.animateRepeatablePressBounce(actionIndex)
                host.performAction(action, withHaptic = false)
            }
            RadialActionExecutionPlan.DISMISS_IMMEDIATE_AND_PERFORM -> {
                if (fromDragRelease) host.hapticLatch(actionIndex) else host.haptic(actionIndex)
                dismiss(immediate = true, selectedIndex = actionIndex)
                host.performAction(action, withHaptic = false)
            }
            RadialActionExecutionPlan.DISMISS_ANIMATED_AND_PERFORM -> {
                if (fromDragRelease) host.hapticLatch(actionIndex) else host.haptic(actionIndex)
                dismiss(immediate = false, selectedIndex = actionIndex)
                host.performAction(action, withHaptic = false)
            }
        }
    }
}
