package io.github.opentouchpad

enum class PadTouchOutcome {
    CLICK,
    LONG_PRESS,
    CUSTOM_SWIPE,
    MOVE_ONLY,
}

internal fun resolvePadTouchOutcome(
    longPressFired: Boolean,
    moved: Boolean,
    distancePx: Float,
    minSwipeDistancePx: Float,
): PadTouchOutcome = when {
    longPressFired && distancePx >= minSwipeDistancePx -> PadTouchOutcome.CUSTOM_SWIPE
    moved -> PadTouchOutcome.MOVE_ONLY
    longPressFired -> PadTouchOutcome.LONG_PRESS
    else -> PadTouchOutcome.CLICK
}

internal enum class DragLockPadUpOutcome {
    KEEP_LOCKED,
    COMMIT_DROP,
}

internal fun resolveDragLockPadUpOutcome(
    triggeredByCurrentTouch: Boolean,
    moved: Boolean,
    padDragLockGestureEnabled: Boolean,
): DragLockPadUpOutcome =
    if (padDragLockGestureEnabled && !triggeredByCurrentTouch && !moved) {
        DragLockPadUpOutcome.COMMIT_DROP
    } else {
        DragLockPadUpOutcome.KEEP_LOCKED
    }

internal fun canFinishDragLock(
    hasDragLockButton: Boolean,
    padDragLockGestureEnabled: Boolean,
): Boolean = hasDragLockButton || padDragLockGestureEnabled

internal fun shouldSchedulePadDragLockStage2(
    padDragLockGestureEnabled: Boolean,
    dragging: Boolean,
): Boolean = padDragLockGestureEnabled && !dragging
