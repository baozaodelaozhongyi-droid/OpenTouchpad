package io.github.opentouchpad.service

import io.github.opentouchpad.GesturePaths
import kotlin.math.hypot

internal enum class ShortcutTouchAction {
    DOWN,
    POINTER_DOWN,
    MOVE,
    POINTER_UP,
    UP,
    CANCEL,
    OTHER,
}

internal enum class ShortcutFeedback {
    DRAW_PROMPT,
    NO_TEMPLATES,
    NO_MATCH,
    GESTURES_DISABLED,
}

internal interface ShortcutMotionEvent {
    val action: ShortcutTouchAction
    val actionIndex: Int
    val pointerCount: Int
    val isPointerUpCanceled: Boolean
    val historySize: Int

    fun pointerIdAt(pointerIndex: Int): Int
    fun findPointerIndex(pointerId: Int): Int
    fun xAt(pointerIndex: Int): Float
    fun yAt(pointerIndex: Int): Float
    fun historicalXAt(pointerIndex: Int, historyPos: Int): Float
    fun historicalYAt(pointerIndex: Int, historyPos: Int): Float
}

internal interface ShortcutDrawingHost {
    val isGesturesEnabled: Boolean
    val canDrawNow: Boolean
    val isTwoFingerEntryEnabled: Boolean
    val isPadFingerDown: Boolean
    val padActivePointerId: Int
    val pickSlopPx: Float
    val minStrokePx: Float

    fun hasTemplates(): Boolean
    fun matchShortcut(points: List<Pair<Float, Float>>): Any?
    fun executeShortcut(matched: Any)
    fun cancelPadTouchState()
    fun setShortcutArmed(armed: Boolean)
    fun beginShortcutTrail(x: Float, y: Float)
    fun appendShortcutTrail(x: Float, y: Float)
    fun clearShortcutOverlay()
    fun hapticLatch()
    fun hapticReject()
    fun showFeedback(feedback: ShortcutFeedback)
    fun flushPendingBoundsRebuild()
}

/**
 * Pure-JVM state engine for gesture-shortcut stroke capture and touch-stream handling:
 * - Guards against disabled/blocked mid-stroke transitions, out-of-range pointer indices, and non-finite coordinates;
 * - Consumes the remainder of a canceled multi-pointer stream (`FLAG_CANCELED`) until UP/CANCEL/DOWN;
 * - Disambiguates two-finger entry by pointer lift or slop movement and re-arms on short two-finger strokes;
 * - Resets drawing state strictly before executing a matched action (and in exception paths) to avoid re-entrancy corruption.
 */
internal class ShortcutDrawingEngine(
    private val host: ShortcutDrawingHost,
) {
    companion object {
        const val INVALID_POINTER_ID = TouchpadGestureEngine.INVALID_POINTER_ID
        const val MAX_POINTS = 2048
    }

    var isDrawing: Boolean = false
        private set

    var isConsumingCanceledStream: Boolean = false
        private set

    var isFromTwoFinger: Boolean = false
        private set

    var activePointerId: Int = INVALID_POINTER_ID
        private set

    private var candidatePointerId: Int = INVALID_POINTER_ID
    private var secondPointerId: Int = INVALID_POINTER_ID
    private var firstStartX: Float = 0f
    private var firstStartY: Float = 0f
    private var secondStartX: Float = 0f
    private var secondStartY: Float = 0f
    private val points = ArrayList<Pair<Float, Float>>()

    val pointCount: Int
        get() = points.size

    val isStrokeActive: Boolean
        get() = isConsumingCanceledStream ||
            (isDrawing && (activePointerId != INVALID_POINTER_ID || isFromTwoFinger))

    fun arm(): Boolean {
        if (!host.isGesturesEnabled) {
            host.showFeedback(ShortcutFeedback.GESTURES_DISABLED)
            return false
        }
        if (!host.canDrawNow) return false
        host.cancelPadTouchState()
        reset()
        isDrawing = true
        host.setShortcutArmed(true)
        host.showFeedback(ShortcutFeedback.DRAW_PROMPT)
        return true
    }

    fun reset() {
        isDrawing = false
        isConsumingCanceledStream = false
        isFromTwoFinger = false
        activePointerId = INVALID_POINTER_ID
        candidatePointerId = INVALID_POINTER_ID
        secondPointerId = INVALID_POINTER_ID
        points.clear()
        host.clearShortcutOverlay()
    }

    private fun abortAndConsumeStream(pointerCount: Int) {
        reset()
        if (pointerCount > 1) {
            isConsumingCanceledStream = true
        } else {
            host.flushPendingBoundsRebuild()
        }
    }

    private fun appendPoint(x: Float, y: Float) {
        if (points.size >= MAX_POINTS || !x.isFinite() || !y.isFinite()) return
        points.add(x to y)
        host.appendShortcutTrail(x, y)
    }

    private fun appendHistoricalAndCurrent(event: ShortcutMotionEvent, pointerIndex: Int) {
        if (event.action == ShortcutTouchAction.MOVE) {
            val historySize = event.historySize
            for (h in 0 until historySize) {
                if (points.size >= MAX_POINTS) break
                appendPoint(
                    event.historicalXAt(pointerIndex, h),
                    event.historicalYAt(pointerIndex, h),
                )
            }
        }
        appendPoint(event.xAt(pointerIndex), event.yAt(pointerIndex))
    }

    private fun beginTrailIfFinite(x: Float, y: Float) {
        if (x.isFinite() && y.isFinite()) {
            points.add(x to y)
            host.beginShortcutTrail(x, y)
        }
    }

    fun onTouch(event: ShortcutMotionEvent): Boolean {
        val action = event.action
        if (isConsumingCanceledStream) {
            if (action == ShortcutTouchAction.DOWN) {
                isConsumingCanceledStream = false
            } else {
                if (action == ShortcutTouchAction.UP || action == ShortcutTouchAction.CANCEL) {
                    isConsumingCanceledStream = false
                    host.flushPendingBoundsRebuild()
                }
                return true
            }
        }
        if (!host.canDrawNow) {
            if (isDrawing) reset()
            return false
        }
        val pointerCount = event.pointerCount
        if (!isDrawing) {
            if (!host.isTwoFingerEntryEnabled ||
                action != ShortcutTouchAction.POINTER_DOWN ||
                pointerCount != 2 ||
                !host.isPadFingerDown
            ) {
                return false
            }
            val actionIndex = event.actionIndex
            if (actionIndex !in 0 until pointerCount) return false
            val firstId = host.padActivePointerId
            val secondId = event.pointerIdAt(actionIndex)
            val firstIdx = event.findPointerIndex(firstId)
            val secondIdx = event.findPointerIndex(secondId)
            if (firstIdx !in 0 until pointerCount || secondIdx !in 0 until pointerCount) return false
            host.cancelPadTouchState()
            isDrawing = true
            isFromTwoFinger = true
            activePointerId = INVALID_POINTER_ID
            candidatePointerId = firstId
            secondPointerId = secondId
            firstStartX = event.xAt(firstIdx)
            firstStartY = event.yAt(firstIdx)
            secondStartX = event.xAt(secondIdx)
            secondStartY = event.yAt(secondIdx)
            points.clear()
            host.setShortcutArmed(true)
            host.hapticLatch()
            return true
        }

        if (action == ShortcutTouchAction.DOWN) {
            isFromTwoFinger = false
            activePointerId = if (pointerCount > 0) event.pointerIdAt(0) else INVALID_POINTER_ID
            candidatePointerId = INVALID_POINTER_ID
            secondPointerId = INVALID_POINTER_ID
            points.clear()
            if (pointerCount > 0) {
                beginTrailIfFinite(event.xAt(0), event.yAt(0))
            }
            return true
        }

        if (action == ShortcutTouchAction.CANCEL) {
            reset()
            host.flushPendingBoundsRebuild()
            return true
        }

        if (isFromTwoFinger && activePointerId == INVALID_POINTER_ID) {
            val pickSlop = host.pickSlopPx
            if (action == ShortcutTouchAction.POINTER_UP) {
                val actionIndex = event.actionIndex
                if (actionIndex in 0 until pointerCount) {
                    val liftedId = event.pointerIdAt(actionIndex)
                    if (liftedId == candidatePointerId || liftedId == secondPointerId) {
                        if (event.isPointerUpCanceled) {
                            abortAndConsumeStream(pointerCount)
                            return true
                        }
                        val liftedFirst = liftedId == candidatePointerId
                        val remainingId = if (liftedFirst) secondPointerId else candidatePointerId
                        val startX = if (liftedFirst) secondStartX else firstStartX
                        val startY = if (liftedFirst) secondStartY else firstStartY
                        if (liftedFirst) {
                            candidatePointerId = INVALID_POINTER_ID
                        } else {
                            secondPointerId = INVALID_POINTER_ID
                        }
                        val remIdx = event.findPointerIndex(remainingId)
                        if (remIdx in 0 until pointerCount) {
                            activePointerId = remainingId
                            beginTrailIfFinite(startX, startY)
                            appendPoint(event.xAt(remIdx), event.yAt(remIdx))
                        }
                    }
                }
            } else if (action == ShortcutTouchAction.MOVE) {
                val i1 = event.findPointerIndex(candidatePointerId)
                val i2 = event.findPointerIndex(secondPointerId)
                val d1 = if (i1 in 0 until pointerCount && firstStartX.isFinite() && firstStartY.isFinite()) {
                    val x = event.xAt(i1)
                    val y = event.yAt(i1)
                    if (x.isFinite() && y.isFinite()) hypot(x - firstStartX, y - firstStartY) else 0f
                } else {
                    0f
                }
                val d2 = if (i2 in 0 until pointerCount && secondStartX.isFinite() && secondStartY.isFinite()) {
                    val x = event.xAt(i2)
                    val y = event.yAt(i2)
                    if (x.isFinite() && y.isFinite()) hypot(x - secondStartX, y - secondStartY) else 0f
                } else {
                    0f
                }
                if (maxOf(d1, d2) >= pickSlop) {
                    val chooseSecond = i2 in 0 until pointerCount && (i1 !in 0 until pointerCount || d2 > d1)
                    val chosenId = if (chooseSecond) secondPointerId else candidatePointerId
                    val chosenIdx = if (chooseSecond) i2 else i1
                    val startX = if (chooseSecond) secondStartX else firstStartX
                    val startY = if (chooseSecond) secondStartY else firstStartY
                    if (chosenIdx in 0 until pointerCount) {
                        activePointerId = chosenId
                        beginTrailIfFinite(startX, startY)
                        appendHistoricalAndCurrent(event, chosenIdx)
                    }
                }
            }
        } else {
            if (action == ShortcutTouchAction.POINTER_UP) {
                val actionIndex = event.actionIndex
                if (actionIndex in 0 until pointerCount) {
                    val liftedId = event.pointerIdAt(actionIndex)
                    val isTwoFingerEntryPointer = isFromTwoFinger &&
                        (liftedId == candidatePointerId || liftedId == secondPointerId)
                    if (event.isPointerUpCanceled && (liftedId == activePointerId || isTwoFingerEntryPointer)) {
                        abortAndConsumeStream(pointerCount)
                        return true
                    }
                    if (liftedId == candidatePointerId) {
                        candidatePointerId = INVALID_POINTER_ID
                    } else if (liftedId == secondPointerId) {
                        secondPointerId = INVALID_POINTER_ID
                    }
                }
            }
            val index = event.findPointerIndex(activePointerId)
            if (index in 0 until pointerCount) {
                appendHistoricalAndCurrent(event, index)
            }
        }

        if (action == ShortcutTouchAction.UP) {
            if (event.isPointerUpCanceled) {
                reset()
                host.flushPendingBoundsRebuild()
                return true
            }
            val minStrokePx = host.minStrokePx
            val lengthPx = GesturePaths.pathLength(points)
            if (isFromTwoFinger && lengthPx < minStrokePx) {
                isFromTwoFinger = false
                activePointerId = INVALID_POINTER_ID
                candidatePointerId = INVALID_POINTER_ID
                secondPointerId = INVALID_POINTER_ID
                points.clear()
                host.clearShortcutOverlay()
                host.setShortcutArmed(true)
                host.showFeedback(ShortcutFeedback.DRAW_PROMPT)
                host.flushPendingBoundsRebuild()
                return true
            }
            val hasTemplates: Boolean
            val matched: Any?
            try {
                hasTemplates = host.hasTemplates()
                matched = if (lengthPx >= minStrokePx && hasTemplates) {
                    host.matchShortcut(points)
                } else {
                    null
                }
            } catch (e: RuntimeException) {
                reset()
                host.flushPendingBoundsRebuild()
                throw e
            }
            reset()
            when {
                matched != null -> host.executeShortcut(matched)
                lengthPx < minStrokePx -> Unit
                !hasTemplates -> {
                    host.hapticReject()
                    host.showFeedback(ShortcutFeedback.NO_TEMPLATES)
                }
                else -> {
                    host.hapticReject()
                    host.showFeedback(ShortcutFeedback.NO_MATCH)
                }
            }
            host.flushPendingBoundsRebuild()
        }
        return true
    }
}
