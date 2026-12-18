package io.github.opentouchpad

internal val PINCH_DURATION_MS = 120..500
internal val PINCH_GAP_MS = 16..800
internal const val DEFAULT_PINCH_DURATION_MS = 260
internal const val DEFAULT_PINCH_GAP_MS = 32

internal class PinchTiming(durationMs: Int = DEFAULT_PINCH_DURATION_MS, gapMs: Int = DEFAULT_PINCH_GAP_MS) {
    val duration = durationMs.coerceIn(PINCH_DURATION_MS).toLong()
    val gap = gapMs.coerceIn(PINCH_GAP_MS).toLong()
    val lift = minOf(16L, gap / 2)
    val perSecond = 1000.0 / (duration + gap)
    // 沿用约 9 秒的保护时限，调慢速度也不会让丢失抬手事件的影响延长。
    val maxPairs = ((9000L + gap - lift) / (duration + gap)).toInt()
}

internal data class PinchPlan(val first: ScreenStroke, val second: ScreenStroke) {
    val startPoints = floatArrayOf(first.startX, first.startY, second.startX, second.startY)
    val checkPoints = startPoints + floatArrayOf(first.endX, first.endY, second.endX, second.endY)
}

/** 两指始终关于同一点对称。靠边时沿屏幕边缘缩放，只有角落空间不足时才向内平移中心。 */
internal fun planCursorPinch(
    cursorX: Float,
    cursorY: Float,
    width: Int,
    height: Int,
    density: Float,
    zoomIn: Boolean,
): PinchPlan? {
    if (width < 2 || height < 2 || !cursorX.isFinite() || !cursorY.isFinite() ||
        !density.isFinite() || density <= 0f
    ) return null

    val x = clampGestureCoord(cursorX, width)
    val y = clampGestureCoord(cursorY, height)
    val roomX = minOf(x, width - 1 - x)
    val roomY = minOf(y, height - 1 - y)
    val horizontal = roomX > roomY || (roomX == roomY && width >= height)
    val limit = (if (horizontal) width else height) - 1f
    val room = if (horizontal) roomX else roomY
    // 保留足够的指距与位移，让应用能识别缩放。空间不足时优先缩短行程。
    val outer = minOf(96f * density, maxOf(room, 56f * density), limit / 2f)
    if (outer < 4f) return null
    val inner = outer * 0.625f
    val center = (if (horizontal) x else y).coerceIn(outer, limit - outer)
    val start = if (zoomIn) inner else outer
    val end = if (zoomIn) outer else inner
    fun finger(sign: Float): ScreenStroke {
        val from = (center + sign * start).coerceIn(0f, limit)
        val to = (center + sign * end).coerceIn(0f, limit)
        return if (horizontal) ScreenStroke(from, y, to, y) else ScreenStroke(x, from, x, to)
    }
    return PinchPlan(finger(-1f), finger(1f))
}
