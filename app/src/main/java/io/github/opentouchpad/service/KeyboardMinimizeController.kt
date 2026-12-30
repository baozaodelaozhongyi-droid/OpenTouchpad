package io.github.opentouchpad.service

import io.github.opentouchpad.KeyboardMinimizeAction
import io.github.opentouchpad.SnapWindowEventReaction
import io.github.opentouchpad.classifySnapWindowsChangedEvent
import io.github.opentouchpad.resolveKeyboardMinimizeDecision
import io.github.opentouchpad.shouldSubscribeAccessibilityWindowEvents

internal data class AccessibilityEventRoutingInput(
    val isScreenOff: Boolean,
    val isNullEvent: Boolean,
    val isWindowsChanged: Boolean,
    val isWindowStateChanged: Boolean,
    val isViewScrolled: Boolean,
    val shouldScanAssistTargets: Boolean,
    val hasWindowChangesApi: Boolean,
    val hasLifecycleWindowChange: Boolean,
    val shouldReactToWindowChanges: Boolean,
    val msSinceOwnWindowMutation: Long,
    val msSinceOwnBoundsMutation: Long,
)

internal interface KeyboardMinimizeHost {
    val isReady: Boolean
    val isScreenOff: Boolean
    val isMinimizeOnKeyboardEnabled: Boolean
    val isMinimized: Boolean
    val isMinimizedByKeyboard: Boolean
    val isAutoHiddenInLandscape: Boolean
    val shouldDeferRebuildNow: Boolean

    fun isImeVisible(): Boolean
    fun setMinimizedState(minimized: Boolean, minimizedByKeyboard: Boolean)
    fun syncAccessibilityEventSubscription()
    fun rebuildPanel(animate: Boolean)
    fun requestTileUpdate()
    fun invalidateAssistTargets(clearHighlight: Boolean)
}

/**
 * Pure-JVM coordinator for keyboard auto-minimize state and accessibility event routing:
 * - Debounces bursts of window-change events before querying IME visibility;
 * - Defers minimize/restore rebuilds while user is interacting and skips IME IPC on manual minimize;
 * - Suppresses own-overlay window/bounds mutation storms during target invalidation routing.
 */
internal class KeyboardMinimizeController(
    private val host: KeyboardMinimizeHost,
    private val scheduler: GestureDispatchScheduler,
) {
    companion object {
        const val IME_WINDOW_EVENT_DEBOUNCE_MS = 50L
        const val SCREEN_ON_IME_SYNC_DELAY_MS = 80L
    }

    var pendingSync: Boolean = false
        private set

    var lastObservedImeVisible: Boolean = false
        private set

    var awaitImeBaselineOnNextSync: Boolean = false
        private set

    private val debouncedRunnable: Runnable = Runnable {
        sync(animate = true)
    }

    fun cancelPendingDebounce() {
        scheduler.removeCallbacks(debouncedRunnable)
    }

    fun clearPendingSyncFlag() {
        pendingSync = false
    }

    fun scheduleSync(delayMs: Long = IME_WINDOW_EVENT_DEBOUNCE_MS) {
        cancelPendingDebounce()
        scheduler.postDelayed(debouncedRunnable, delayMs)
    }

    fun scheduleScreenOnSync() {
        if (!host.isReady) return
        if (shouldSubscribeAccessibilityWindowEvents(
                screenOff = false,
                minimizeOnKeyboard = host.isMinimizeOnKeyboardEnabled,
                minimized = host.isMinimized,
                minimizedByKeyboard = host.isMinimizedByKeyboard,
                autoHiddenInLandscape = host.isAutoHiddenInLandscape,
            )
        ) {
            scheduleSync(SCREEN_ON_IME_SYNC_DELAY_MS)
        }
    }

    fun onScreenOff() {
        cancelPendingDebounce()
        pendingSync = false
        awaitImeBaselineOnNextSync = false
    }

    fun destroy() {
        cancelPendingDebounce()
        pendingSync = false
        lastObservedImeVisible = false
        awaitImeBaselineOnNextSync = false
    }

    fun flushPendingSyncFromDisplaySync() {
        pendingSync = false
        sync(animate = true)
    }

    fun onAccessibilityEvent(input: AccessibilityEventRoutingInput) {
        if (input.isScreenOff || input.isNullEvent) return
        if (input.shouldScanAssistTargets) {
            if (input.isWindowsChanged) {
                when (
                    classifySnapWindowsChangedEvent(
                        hasWindowChangesApi = input.hasWindowChangesApi,
                        hasLifecycleChange = input.hasLifecycleWindowChange,
                        msSinceOwnWindowMutation = input.msSinceOwnWindowMutation,
                        msSinceOwnBoundsMutation = input.msSinceOwnBoundsMutation,
                    )
                ) {
                    SnapWindowEventReaction.IGNORE -> Unit
                    SnapWindowEventReaction.INVALIDATE_KEEP_CACHE -> host.invalidateAssistTargets(clearHighlight = false)
                    SnapWindowEventReaction.INVALIDATE_AND_CLEAR -> host.invalidateAssistTargets(clearHighlight = true)
                }
            } else {
                host.invalidateAssistTargets(clearHighlight = input.isWindowStateChanged || input.isViewScrolled)
            }
        }
        if (!input.isWindowsChanged) return
        if (input.hasWindowChangesApi && !input.shouldReactToWindowChanges) return
        scheduleSync(IME_WINDOW_EVENT_DEBOUNCE_MS)
    }

    fun onToggleMinimize(expanding: Boolean, wasMinimizedByKeyboard: Boolean) {
        pendingSync = false
        cancelPendingDebounce()
        if (expanding && host.isMinimizeOnKeyboardEnabled) {
            if (wasMinimizedByKeyboard) {
                lastObservedImeVisible = true
                awaitImeBaselineOnNextSync = false
                if (!host.isAutoHiddenInLandscape) {
                    scheduleSync(IME_WINDOW_EVENT_DEBOUNCE_MS)
                }
            } else if (!host.isAutoHiddenInLandscape) {
                if (host.isImeVisible()) {
                    lastObservedImeVisible = true
                    awaitImeBaselineOnNextSync = false
                } else {
                    lastObservedImeVisible = false
                    awaitImeBaselineOnNextSync = true
                    scheduleSync(IME_WINDOW_EVENT_DEBOUNCE_MS)
                }
            } else {
                lastObservedImeVisible = false
                awaitImeBaselineOnNextSync = false
            }
        } else {
            lastObservedImeVisible = false
            awaitImeBaselineOnNextSync = false
        }
    }

    fun sync(animate: Boolean = true) {
        cancelPendingDebounce()
        if (!host.isReady || host.isScreenOff) return
        if (!host.isMinimizeOnKeyboardEnabled) {
            if (host.isMinimizedByKeyboard) {
                if (host.shouldDeferRebuildNow) {
                    pendingSync = true
                    return
                }
                pendingSync = false
                lastObservedImeVisible = false
                awaitImeBaselineOnNextSync = false
                host.setMinimizedState(minimized = false, minimizedByKeyboard = false)
                host.syncAccessibilityEventSubscription()
                host.rebuildPanel(animate = animate)
                host.requestTileUpdate()
            } else {
                pendingSync = false
                lastObservedImeVisible = false
                awaitImeBaselineOnNextSync = false
                host.syncAccessibilityEventSubscription()
            }
            return
        }
        if (host.isMinimized && !host.isMinimizedByKeyboard) {
            pendingSync = false
            awaitImeBaselineOnNextSync = false
            return
        }
        val ime = host.isImeVisible()
        val decision = resolveKeyboardMinimizeDecision(
            minimizeOnKeyboard = true,
            minimized = host.isMinimized,
            minimizedByKeyboard = host.isMinimizedByKeyboard,
            imeVisible = ime,
            wasImeVisible = lastObservedImeVisible,
            awaitImeBaseline = awaitImeBaselineOnNextSync,
        )
        when (decision.action) {
            KeyboardMinimizeAction.MINIMIZE_FOR_KEYBOARD -> {
                if (host.shouldDeferRebuildNow) {
                    pendingSync = true
                    return
                }
                pendingSync = false
                lastObservedImeVisible = decision.nextImeVisible
                awaitImeBaselineOnNextSync = decision.nextAwaitImeBaseline
                host.setMinimizedState(minimized = true, minimizedByKeyboard = true)
                host.rebuildPanel(animate = animate)
                host.requestTileUpdate()
            }
            KeyboardMinimizeAction.RESTORE_FROM_KEYBOARD -> {
                if (host.shouldDeferRebuildNow) {
                    pendingSync = true
                    return
                }
                pendingSync = false
                lastObservedImeVisible = decision.nextImeVisible
                awaitImeBaselineOnNextSync = decision.nextAwaitImeBaseline
                host.setMinimizedState(minimized = false, minimizedByKeyboard = false)
                host.rebuildPanel(animate = animate)
                host.requestTileUpdate()
            }
            KeyboardMinimizeAction.NONE -> {
                pendingSync = false
                lastObservedImeVisible = decision.nextImeVisible
                awaitImeBaselineOnNextSync = decision.nextAwaitImeBaseline
            }
        }
    }
}
