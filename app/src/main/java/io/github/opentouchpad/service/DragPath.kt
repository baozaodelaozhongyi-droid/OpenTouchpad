package io.github.opentouchpad.service

import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import io.github.opentouchpad.TwoFingerPlan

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
) = dispatchPaths(
    listOf(path), checkPoints, startPoints, floatArrayOf(endX, endY),
    holdMs, moveMs, settleMs, onCancel, onComplete,
)

internal fun GestureQueueEngine<GestureDescription>.dispatchTwoFinger(plan: TwoFingerPlan) {
    val fingers = listOf(plan.frame.first, plan.frame.second)
    val starts = FloatArray(4)
    val ends = FloatArray(4)
    val checks = FloatArray(fingers.sumOf { it.size } * 2)
    var index = 0
    val paths = fingers.mapIndexed { i, points ->
        starts[i * 2] = points.first().x
        starts[i * 2 + 1] = points.first().y
        ends[i * 2] = points.last().x
        ends[i * 2 + 1] = points.last().y
        Path().apply {
            points.forEachIndexed { j, p ->
                if (j == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y)
                checks[index++] = p.x
                checks[index++] = p.y
            }
        }
    }
    dispatchPaths(paths, checks, starts, ends, plan.holdMs, plan.durationMs, plan.settleMs, null, null)
}

// Each phase continues ALL contacts. In particular a stationary anchor shares
// the moving stroke's time interval and only ends in the final phase.
private fun GestureQueueEngine<GestureDescription>.dispatchPaths(
    paths: List<Path>,
    checkPoints: FloatArray,
    startPoints: FloatArray,
    ends: FloatArray,
    holdMs: Long,
    moveMs: Long,
    settleMs: Long,
    onCancel: (() -> Unit)?,
    onComplete: (() -> Unit)?,
) {
    fun stationary(coords: FloatArray, i: Int) = Path().apply { moveTo(coords[2 * i], coords[2 * i + 1]) }
    fun gesture(strokes: List<StrokeDescription>) = GestureDescription.Builder().apply {
        strokes.forEach { addStroke(it) }
    }.build()
    fun lift(strokes: List<StrokeDescription>, coords: FloatArray, ms: Long) =
        strokes.mapIndexed { i, s -> s.continueStroke(stationary(coords, i), 0L, ms, false) }

    val phases = mutableListOf<List<StrokeDescription>>()
    if (holdMs > 0L) {
        phases += paths.indices.map { StrokeDescription(stationary(startPoints, it), 0L, 1L, true) }
    }
    val moves = paths.mapIndexed { i, path ->
        if (holdMs > 0L) phases.first()[i].continueStroke(path, holdMs, moveMs, settleMs > 0L)
        else StrokeDescription(path, 0L, moveMs, settleMs > 0L)
    }
    phases += moves
    if (settleMs > 0L) phases += lift(moves, ends, settleMs)

    fun send(index: Int) {
        val strokes = phases[index]
        val phase = gesture(strokes)
        val more = index < phases.lastIndex
        val done: (() -> Unit)? = if (more) ({ send(index + 1) }) else onComplete
        val expected = strokes.first().startTime + strokes.first().duration
        val coords = if (holdMs > 0L && index == 0) startPoints else ends
        val term: (() -> GestureDescription)? = if (more) {
            { gesture(lift(strokes, coords, 1L)) }
        } else null
        if (index == 0) {
            dispatch(
                phase, checkPoints, startPoints, expected, more,
                terminationGesture = term, onCancel = onCancel, onComplete = done,
            )
        } else {
            dispatchFront(
                phase, checkPoints, startPoints, expected, more,
                terminationGesture = term, onCancel = onCancel, onComplete = done,
            )
        }
    }
    send(0)
}
