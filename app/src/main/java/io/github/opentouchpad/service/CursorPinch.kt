package io.github.opentouchpad.service

import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import io.github.opentouchpad.PinchPlan
import io.github.opentouchpad.ScreenStroke

private const val PINCH_MS = 260L
private const val LIFT_MS = 16L
private const val NEXT_PAIR_MS = LIFT_MS + 16L
// 防止设备丢失真实抬手事件时无限注入。
private const val MAX_HELD_PINCHES = 30

private fun ScreenStroke.path() = Path().apply {
    moveTo(startX, startY)
    lineTo(endX, endY)
}

/**
 * dispatchGesture 会取消面板的真实触摸流。不能靠按钮每隔几百毫秒重新按下两指：
 * 每段必须续上前一段的两根手指，再抬起并开始下一对。真实触摸打断注入后，
 * 即使抬手刚好发生在两次回调之间，系统也会拒绝续接，不会开始新的缩放。
 */
internal fun GestureQueueEngine<GestureDescription>.pinch(
    plan: PinchPlan,
    canContinue: (() -> Boolean)? = null,
) {
    val fingers = listOf(plan.first, plan.second)
    if (canContinue == null) {
        val builder = GestureDescription.Builder()
        fingers.forEach { builder.addStroke(StrokeDescription(it.path(), 0L, PINCH_MS)) }
        dispatch(builder.build(), plan.checkPoints, plan.startPoints, expectedMs = PINCH_MS)
        return
    }
    // 长按不排队，避免松手后才开始连续注入。
    if (isBusy) return

    fun step(previous: List<StrokeDescription>, remaining: Int) {
        val builder = GestureDescription.Builder()
        previous.forEachIndexed { i, stroke ->
            val finger = fingers[i]
            val lift = Path().apply { moveTo(finger.endX, finger.endY) }
            builder.addStroke(stroke.continueStroke(lift, 0L, LIFT_MS, false))
        }
        val repeat = remaining > 0 && queueSize == 0 && canContinue()
        val start = if (previous.isEmpty()) 0L else NEXT_PAIR_MS
        val strokes = if (repeat) {
            fingers.map { StrokeDescription(it.path(), start, PINCH_MS, true).also { s -> builder.addStroke(s) } }
        } else {
            if (previous.isEmpty()) return
            emptyList()
        }
        dispatchFront(
            builder.build(),
            checkPoints = plan.checkPoints,
            startPoints = plan.startPoints,
            expectedMs = if (repeat) start + PINCH_MS else LIFT_MS,
            keepPassThroughAfterComplete = repeat,
            cancelOnUserInput = true,
            onComplete = if (repeat) ({ step(strokes, remaining - 1) }) else null,
        )
    }
    step(emptyList(), MAX_HELD_PINCHES)
}
