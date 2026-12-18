package io.github.opentouchpad.service

import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path

/**
 * One pointer from DOWN to UP. MotionEventInjector skips identical MOVE samples
 * and can complete a stationary, continued DOWN immediately. Put the actual
 * dwell on the next stroke's start time. The stationary final stroke emits UP
 * at its end time, so no backward nudge or application-specific slop is needed.
 */
internal fun GestureQueueEngine<GestureDescription>.dispatchDragPath(
    path: Path,
    checkPoints: FloatArray,
    startPoints: FloatArray,
    endX: Float,
    endY: Float,
    holdMs: Long,
    moveMs: Long,
    settleMs: Long,
    onCancel: (() -> Unit)? = null,
    onComplete: (() -> Unit)? = null,
) {
    // Build every continuation before injecting DOWN. Never retry a cancelled
    // continuation as a new gesture (the user may already be touching the pad).
    val strokes = ArrayList<StrokeDescription>(3)
    if (holdMs > 0L) {
        val down = Path().apply { moveTo(startPoints[0], startPoints[1]) }
        strokes += StrokeDescription(down, 0L, 1L, true)
    }
    val move = if (strokes.isEmpty()) {
        StrokeDescription(path, 0L, moveMs, settleMs > 0L)
    } else {
        strokes.first().continueStroke(path, holdMs, moveMs, settleMs > 0L)
    }
    strokes += move
    if (settleMs > 0L) {
        val lift = Path().apply { moveTo(endX, endY) }
        strokes += move.continueStroke(lift, 0L, settleMs, false)
    }

    fun send(index: Int) {
        val stroke = strokes[index]
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val more = index < strokes.lastIndex
        val done: (() -> Unit)? = if (more) ({ send(index + 1) }) else onComplete
        val expected = stroke.startTime + stroke.duration
        val term: (() -> GestureDescription)? = if (more) {
            val isHoldStroke = holdMs > 0L && index == 0
            val liftX = if (isHoldStroke) startPoints[0] else endX
            val liftY = if (isHoldStroke) startPoints[1] else endY
            {
                val lift = Path().apply { moveTo(liftX, liftY) }
                GestureDescription.Builder()
                    .addStroke(stroke.continueStroke(lift, 0L, 1L, false))
                    .build()
            }
        } else {
            null
        }
        if (index == 0) {
            dispatch(
                gesture, checkPoints, startPoints, expected, more,
                terminationGesture = term, onCancel = onCancel, onComplete = done,
            )
        } else {
            dispatchFront(
                gesture, checkPoints, startPoints, expected, more,
                terminationGesture = term, onCancel = onCancel, onComplete = done,
            )
        }
    }
    send(0)
}
