package io.github.opentouchpad

import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal const val PANEL_MIN_WIDTH_DP = 72
internal const val CONTROL_MIN_SIZE_DP = 72
internal const val CONTROL_MAX_SIZE_DP = 2400
internal const val FLOATING_BALL_MIN_DP = 16
internal const val FLOATING_BALL_MAX_DP = 140
internal const val CURSOR_MIN_DP = 8
internal const val CURSOR_MAX_DP = 160
internal const val CURSOR_SUPERSAMPLE_FACTOR = 2
internal const val CURSOR_MAX_BITMAP_DIM_PX = 1024
internal const val BUTTON_SPACING_MAX_DP = 24
internal const val DEFAULT_PANEL_WIDTH_DP = 168
internal const val CONTROL_EXTRA_HEIGHT_MAX_DP = 400
internal const val DEFAULT_BUTTON_SPACING_DP = 3
internal const val CURSOR_HOLD_MIN_MS = 300
internal const val CURSOR_HOLD_MAX_MS = 3000
internal const val CURSOR_HOLD_DEFAULT_MS = 800
internal const val DRAG_LOCK_HOLD_MIN_MS = 0
internal const val DRAG_LOCK_HOLD_MAX_MS = 3000
internal const val DRAG_LOCK_HOLD_DEFAULT_MS = 600
internal const val DRAG_LOCK_HOLD_STEP_MS = 50
internal const val DRAG_LOCK_END_SETTLE_MS = 160L
internal const val DRAG_LOCK_MICRO_SHIFT_PX = 2f
internal const val DRAG_LOCK_SETTLE_SHIFT_PX = 0.5f
internal const val DRAG_TRAIL_MAX_POINTS = 120
internal const val PAD_EDGE_DEAD_ZONE_DEFAULT_DP = 10
internal const val PAD_EDGE_DEAD_ZONE_MAX_DP = 32

internal const val CUSTOM_SWIPE_MIN_DISTANCE_DP = 2

internal data class PanelPosition(val x: Int, val y: Int)

internal data class CustomSwipe(val startX: Float, val startY: Float, val endX: Float, val endY: Float) {
    val distance: Float
        get() = kotlin.math.hypot(endX - startX, endY - startY)
}

internal data class SwipeSample(val timeMs: Long, val x: Float, val y: Float)

internal class SwipeVelocityTracker(
    private val maxAgeMs: Long = 140L,
) {
    private var times = LongArray(INITIAL_CAPACITY)
    private var xs = FloatArray(INITIAL_CAPACITY)
    private var ys = FloatArray(INITIAL_CAPACITY)
    private var head = 0
    private var count = 0

    fun reset() {
        head = 0
        count = 0
    }

    fun addMovement(timeMs: Long, x: Float, y: Float) {
        val cap = times.size
        if (count == cap) {
            if (cap < MAX_CAPACITY) {
                grow()
            } else {
                // 极端高采样爆发达到上限时丢弃最旧样本
                head = (head + 1) % cap
                count--
            }
        }
        val idx = (head + count) % times.size
        times[idx] = timeMs
        xs[idx] = x
        ys[idx] = y
        count++
        prune(timeMs)
    }

    private fun grow() {
        val oldCap = times.size
        val newCap = minOf(oldCap * 2, MAX_CAPACITY)
        val newTimes = LongArray(newCap)
        val newXs = FloatArray(newCap)
        val newYs = FloatArray(newCap)
        val firstPart = minOf(count, oldCap - head)
        System.arraycopy(times, head, newTimes, 0, firstPart)
        System.arraycopy(xs, head, newXs, 0, firstPart)
        System.arraycopy(ys, head, newYs, 0, firstPart)
        val remaining = count - firstPart
        if (remaining > 0) {
            System.arraycopy(times, 0, newTimes, firstPart, remaining)
            System.arraycopy(xs, 0, newXs, firstPart, remaining)
            System.arraycopy(ys, 0, newYs, firstPart, remaining)
        }
        times = newTimes
        xs = newXs
        ys = newYs
        head = 0
    }

    private fun prune(nowMs: Long) {
        val cap = times.size
        while (count > 2 && (nowMs - times[head]) > maxAgeMs) {
            head = (head + 1) % cap
            count--
        }
    }

    /**
     * 计算当前的释放速度（像素 / 秒）。
     * 若最后一次采样距离抬手时间已超过静止门限（80ms），判定用户已停顿，速度归零。
     */
    fun computeVelocity(nowMs: Long, stopThresholdMs: Long = 80L): Pair<Float, Float> {
        prune(nowMs)
        if (count < 2) return 0f to 0f
        val lastIdx = (head + count - 1) % times.size
        val lastTime = times[lastIdx]
        if (nowMs - lastTime > stopThresholdMs) {
            return 0f to 0f
        }
        val firstTime = times[head]
        val dt = (lastTime - firstTime).coerceAtLeast(12L)
        val vx = (xs[lastIdx] - xs[head]) / dt * 1000f
        val vy = (ys[lastIdx] - ys[head]) / dt * 1000f
        return vx to vy
    }

    companion object {
        private const val INITIAL_CAPACITY = 64
        private const val MAX_CAPACITY = 512
    }
}

internal data class CustomSwipePlan(
    val startX: Float,
    val startY: Float,
    val endX: Float,
    val endY: Float,
    val targetX: Float,
    val targetY: Float,
    val durationMs: Long,
    val isInertial: Boolean,
)

internal fun planCustomSwipe(
    startX: Float,
    startY: Float,
    endX: Float,
    endY: Float,
    velocityX: Float,
    velocityY: Float,
    minDistancePx: Float,
    density: Float,
    screenWidth: Int,
    screenHeight: Int,
): CustomSwipePlan? {
    val dx = endX - startX
    val dy = endY - startY
    val distance = kotlin.math.hypot(dx, dy)
    if (distance < minDistancePx) return null

    val dirX = dx / distance
    val dirY = dy / distance

    // 沿拖动方向投影的释放速度
    val projSpeed = velocityX * dirX + velocityY * dirY
    val minFlingVelocity = 180f * density // 相当于 180 dp/s 轻扫初速度

    if (projSpeed < minFlingVelocity) {
        // 微操与慢速拖动：手势耗时根据移动距离动态计算，微操（几像素）可在 ~100ms 内干脆执行完毕，
        // 避免固定 300ms 匀速拖拽导致底层微调控件因瞬时位移过慢而无法灵敏响应。
        val nonInertialDuration = (100L + (distance / (1.5f * density)).coerceIn(0f, 150f).toLong()).coerceIn(100L, 250L)
        return CustomSwipePlan(
            startX = startX,
            startY = startY,
            endX = endX,
            endY = endY,
            targetX = endX,
            targetY = endY,
            durationMs = nonInertialDuration,
            isInertial = false,
        )
    }

    // 惯性滑动延伸距离（基于超出初速度的平滑动量，上限不超过 450 dp）
    val extraPx = ((projSpeed - minFlingVelocity) * 0.16f).coerceIn(0f, 450f * density)
    val targetX = clampGestureCoord(endX + dirX * extraPx, screenWidth)
    val targetY = clampGestureCoord(endY + dirY * extraPx, screenHeight)

    // 惯性滑动手势耗时缩短，赋予注入手势高初速度以触发底层系统的原生惯性飞滑
    val speedRatio = ((projSpeed - minFlingVelocity) / (2500f * density)).coerceIn(0f, 1f)
    val durationMs = (220L - (speedRatio * 80L).toLong()).coerceIn(140L, 220L)

    return CustomSwipePlan(
        startX = startX,
        startY = startY,
        endX = endX,
        endY = endY,
        targetX = targetX,
        targetY = targetY,
        durationMs = durationMs,
        isInertial = true,
    )
}

internal fun customSwipeFrom(
    startX: Float,
    startY: Float,
    endX: Float,
    endY: Float,
    minDistancePx: Float,
): CustomSwipe? {
    val swipe = CustomSwipe(startX, startY, endX, endY)
    return swipe.takeIf { it.distance >= minDistancePx }
}

internal fun cursorHotspotOffset(sizePx: Float): Float =
    if (sizePx > 0f) (sizePx * 0.09f).coerceAtLeast(2f) else 0f

/** 计算光标离屏缓存的超采样倍率：常规尺寸固定 2×，极端超大尺寸按上限封顶防止显存暴涨，且永不低于 1×。 */
internal fun cursorSupersampleScale(
    viewWidthPx: Int,
    viewHeightPx: Int,
    targetFactor: Int = CURSOR_SUPERSAMPLE_FACTOR,
    maxBitmapDimPx: Int = CURSOR_MAX_BITMAP_DIM_PX,
): Float {
    val maxDim = maxOf(viewWidthPx, viewHeightPx)
    if (maxDim <= 0) return 1f
    val target = targetFactor.coerceAtLeast(1).toFloat()
    if (maxBitmapDimPx <= 0) return target
    return minOf(target, (maxBitmapDimPx.toFloat() / maxDim).coerceAtLeast(1f))
}

internal fun cursorViewOrigin(cursorX: Float, cursorY: Float, sizePx: Float = 0f): PanelPosition {
    val o = cursorHotspotOffset(sizePx)
    return PanelPosition((cursorX - o).roundToInt(), (cursorY - o).roundToInt())
}

internal fun clampPanelPosition(
    x: Int,
    y: Int,
    panelWidth: Int,
    panelHeight: Int,
    screenWidth: Int,
    screenHeight: Int,
): PanelPosition {
    val maxX = (screenWidth - panelWidth.coerceAtLeast(0)).coerceAtLeast(0)
    val maxY = (screenHeight - panelHeight.coerceAtLeast(0)).coerceAtLeast(0)
    return PanelPosition(x.coerceIn(0, maxX), y.coerceIn(0, maxY))
}

internal fun pixelsToDp(pixels: Int, density: Float): Int =
    if (density > 0f) (pixels / density).roundToInt().coerceAtLeast(1) else pixels

internal fun shouldScheduleLongPress(dragging: Boolean): Boolean =
    !dragging

internal fun resizePanelHeight(startPx: Int, deltaY: Int, minPx: Int, maxPx: Int): Int =
    (startPx - deltaY).coerceIn(minPx, maxPx)

internal fun resizePanelWidth(startPx: Int, deltaX: Int, minPx: Int, maxPx: Int): Int =
    (startPx + deltaX).coerceIn(minPx, maxPx)

internal fun clampFloatingBallPosition(
    x: Int,
    y: Int,
    ballSize: Int,
    screenWidth: Int,
    screenHeight: Int,
): PanelPosition {
    val maxX = (screenWidth - ballSize.coerceAtLeast(0)).coerceAtLeast(0)
    val maxY = (screenHeight - ballSize.coerceAtLeast(0)).coerceAtLeast(0)
    return PanelPosition(x.coerceIn(0, maxX), y.coerceIn(0, maxY))
}

internal fun controlWidthRange(screenWidth: Int, density: Float): IntRange {
    val minPx = (CONTROL_MIN_SIZE_DP * density).roundToInt()
    val maxPx = minOf((CONTROL_MAX_SIZE_DP * density).roundToInt(), screenWidth)
    return minPx.coerceAtMost(maxPx)..maxPx
}

internal fun resizeControlHeight(startPx: Int, deltaY: Int, minPx: Int, maxPx: Int): Int =
    (startPx + deltaY).coerceIn(minPx, maxPx)

internal data class ControlRect(val x: Int, val y: Int, val w: Int, val h: Int) {
    fun contains(px: Float, py: Float): Boolean = px >= x && px < x + w && py >= y && py < y + h
}

/**
 * Geometry of the full control surface.
 * [slots] has [buttonCount] entries for Top, Bottom, Left, and Right edges.
 * Button size and the touchpad rectangle depend only on the panel size; [spacingPx]
 * only changes the distance between neighbouring buttons inside each row/column.
 */
internal data class ControlLayout(
    val button: Int,
    val pad: ControlRect,
    val slots: List<ControlRect>,
    val buttonCount: Int = slots.size,
)

internal const val CONTROL_EDGE_DP = 1
internal const val CONTROL_BUTTON_MAX_DP = 46
internal const val CONTROL_BUTTON_MIN_DP = 9

internal data class ControlGridMetrics(
    val edge: Int,
    val button: Int,
    val gap: Int,
)

/**
 * 统一解析 6 列等比例网格的边留白、按键尺寸与实际间距：
 * 在面板较窄或用户调大按键间距时，严格保证 `6 * button + 5 * gap <= width - 2 * edge`，
 * 避免右侧按键或触控板被窗口裁切。
 */
internal fun resolveControlGridMetrics(width: Int, density: Float, spacingPx: Int): ControlGridMetrics {
    val edge = (CONTROL_EDGE_DP * density).roundToInt().coerceAtLeast(0)
    val availableW = (width - 2 * edge).coerceAtLeast(6)
    val minB = (CONTROL_BUTTON_MIN_DP * density).roundToInt().coerceAtLeast(1).coerceAtMost(availableW / 6)
    val maxB = (CONTROL_BUTTON_MAX_DP * density).roundToInt().coerceAtLeast(minB)
    val requestedGap = spacingPx.coerceAtLeast(0)
    val maxGap = ((availableW - 6 * minB) / 5).coerceAtLeast(0)
    val gap = requestedGap.coerceAtMost(maxGap)
    val button = ((availableW - 5 * gap) / 6).coerceIn(minB, maxB)
    return ControlGridMetrics(edge = edge, button = button, gap = gap)
}

/** 6 列等比例基础单元：按键厚度/基准直径由面板宽度和间距决定。 */
internal fun controlButtonSize(width: Int, density: Float, gapPx: Int): Int =
    resolveControlGridMetrics(width, density, gapPx).button

/** 触控板区域在最紧凑网格下的最低高度。4/8 键位为 2 单元，12/16/18 键位为紧凑 3 单元（16 键大间距时保底侧键高度）。 */
internal fun controlMinPadHeight(b: Int, gap: Int, buttonCount: Int = 16): Int = when (buttonCount) {
    4, 8 -> 2 * b + gap
    16 -> {
        val minSideButton = ((b * 3) / 5).coerceAtLeast(1)
        maxOf(3 * b + 2 * gap, 4 * minSideButton + 3 * gap)
    }
    12, 18 -> 3 * b + 2 * gap
    else -> 3 * b + 2 * gap
}

/** 网格最紧凑时的面板高度（上下按键 + 间距 + 最低触控板高度）。 */
internal fun controlGridHeight(width: Int, density: Float, gapPx: Int, buttonCount: Int = 16): Int {
    val metrics = resolveControlGridMetrics(width, density, gapPx)
    val minPadH = controlMinPadHeight(metrics.button, metrics.gap, buttonCount)
    return 2 * metrics.edge + 2 * metrics.button + 2 * metrics.gap + minPadH
}

internal fun edgeItemOffsetAndSize(index: Int, totalSpan: Int, count: Int, gap: Int): Pair<Int, Int> {
    if (count <= 1) return 0 to totalSpan
    val available = totalSpan - (count - 1) * gap
    val start = index * available / count + index * gap
    val end = (index + 1) * available / count + index * gap
    return start to (end - start)
}

/**
 * 自选键位布局计算：
 * 支持 4 / 8 / 12 / 16 / 18 键位。
 * 4 / 8 / 12 / 16 键位分布在触控板的 上、下、左、右 四条边上（每条边 count / 4 个按键）。
 * 4 / 8 / 12 键位为胶囊型/气泡型按钮，16 键位压缩为圆形按钮。
 * 18 键位为经典 6 列 × 5 行网格环形按键布局（含四角、移动键与缩放键）。
 */
internal fun computeControlLayout(
    width: Int,
    height: Int,
    density: Float,
    spacingPx: Int,
    buttonCount: Int = 16,
): ControlLayout {
    val metrics = resolveControlGridMetrics(width, density, spacingPx)
    val edge = metrics.edge
    val gap = metrics.gap
    val b = metrics.button

    if (buttonCount == 18) {
        val step = b + gap
        val gridW = 6 * b + 5 * gap
        val x0 = ((width - gridW) / 2).coerceAtLeast(0)
        val colX = List(6) { x0 + it * step }
        val topY = edge
        val minPadH = controlMinPadHeight(b, gap, 18)
        val minBottomY = topY + b + gap + minPadH + gap
        val bottomY = (height - edge - b).coerceAtLeast(minBottomY)
        val padTop = topY + step
        val padH = bottomY - gap - padTop
        val pad = ControlRect(colX[1], padTop, 4 * b + 3 * gap, padH)

        val sideRects = (0..2).map { i ->
            val (off, size) = edgeItemOffsetAndSize(i, padH, 3, gap)
            (padTop + off) to size
        }
        val leftX = colX[0]
        val rightX = colX[5]
        fun at(x: Int, y: Int) = ControlRect(x, y, b, b)
        fun sideAt(x: Int, index: Int) = ControlRect(x, sideRects[index].first, b, sideRects[index].second)

        val slots = (1..4).map { at(colX[it], topY) } +
            (1..4).map { at(colX[it], bottomY) } +
            listOf(sideAt(leftX, 1), sideAt(leftX, 2)) +
            listOf(sideAt(rightX, 0), sideAt(rightX, 1)) +
            listOf(at(leftX, topY), at(rightX, topY), at(leftX, bottomY), at(rightX, bottomY)) +
            listOf(sideAt(leftX, 0), sideAt(rightX, 2))
        return ControlLayout(button = b, pad = pad, slots = slots, buttonCount = 18)
    }

    val span = 4 * b + 3 * gap
    val gridW = 6 * b + 5 * gap
    val x0 = ((width - gridW) / 2).coerceAtLeast(0)

    val leftX = x0
    val padX = x0 + b + gap
    val rightX = padX + span + gap

    val minPadH = controlMinPadHeight(b, gap, buttonCount)
    val topY = edge
    val minBottomY = topY + b + gap + minPadH + gap
    val bottomY = (height - edge - b).coerceAtLeast(minBottomY)
    val padTop = topY + b + gap
    val padH = bottomY - gap - padTop
    val pad = ControlRect(padX, padTop, span, padH)

    val edgeCount = (buttonCount / 4).coerceIn(1, 4)

    val topSlots = (0 until edgeCount).map { i ->
        val (off, size) = edgeItemOffsetAndSize(i, span, edgeCount, gap)
        ControlRect(padX + off, topY, size, b)
    }

    val bottomSlots = (0 until edgeCount).map { i ->
        val (off, size) = edgeItemOffsetAndSize(i, span, edgeCount, gap)
        ControlRect(padX + off, bottomY, size, b)
    }

    val leftSlots = (0 until edgeCount).map { i ->
        val (off, size) = edgeItemOffsetAndSize(i, padH, edgeCount, gap)
        ControlRect(leftX, padTop + off, b, size)
    }

    val rightSlots = (0 until edgeCount).map { i ->
        val (off, size) = edgeItemOffsetAndSize(i, padH, edgeCount, gap)
        ControlRect(rightX, padTop + off, b, size)
    }

    val slots = topSlots + bottomSlots + leftSlots + rightSlots
    return ControlLayout(button = b, pad = pad, slots = slots, buttonCount = buttonCount)
}

internal fun controlHeightRange(screenHeight: Int, density: Float): IntRange {
    val minPx = (CONTROL_MIN_SIZE_DP * density).roundToInt()
    val maxPx = minOf((CONTROL_MAX_SIZE_DP * density).roundToInt(), screenHeight)
    return minPx.coerceAtMost(maxPx)..maxPx
}

/**
 * 动作选择弹窗宽度：竖屏约占 90% 屏宽，大屏/横屏封顶 420dp，与设置页卡片比例统一。
 */
internal fun computeActionPickerDialogWidth(screenWidthPx: Int, density: Float): Int {
    if (screenWidthPx <= 0) return 0
    val safeDensity = density.coerceAtLeast(1f)
    val maxW = (420f * safeDensity).roundToInt()
    return minOf((screenWidthPx * 0.90f).roundToInt(), maxW).coerceAtLeast(1)
}

/**
 * 动作选择弹窗列表区最大高度：在保留顶部标题栏与底部取消栏的前提下维持充裕浏览高度，
 * 列表较短时自动包裹收缩。
 */
internal fun computeActionPickerMaxListHeight(screenHeightPx: Int, density: Float): Int {
    if (screenHeightPx <= 0) return 0
    val safeDensity = density.coerceAtLeast(1f)
    val chromePx = (160f * safeDensity).roundToInt()
    val available = (screenHeightPx * 0.84f).roundToInt() - chromePx
    val minList = (120f * safeDensity).roundToInt()
    val hardMax = (screenHeightPx * 0.72f).roundToInt().coerceAtLeast(1)
    return available.coerceIn(minOf(minList, hardMax), hardMax)
}

internal data class TrailPoint(val x: Float, val y: Float)

/** 记录拖拽轨迹：离上一个点超过 [minStepPx] 才追加，点数超过上限时隔一个删一个（保留首尾）。 */
internal fun appendTrailPoint(trail: MutableList<TrailPoint>, x: Float, y: Float, minStepPx: Float) {
    val last = trail.lastOrNull()
    if (last != null && kotlin.math.hypot(x - last.x, y - last.y) < minStepPx) return
    trail += TrailPoint(x, y)
    if (trail.size > DRAG_TRAIL_MAX_POINTS) {
        val kept = trail.filterIndexed { i, _ -> i == 0 || i == trail.lastIndex || i % 2 == 0 }
        trail.clear()
        trail += kept
    }
}

internal fun trailLength(trail: List<TrailPoint>): Float =
    trail.zipWithNext { a, b -> kotlin.math.hypot(b.x - a.x, b.y - a.y) }.sum()

/** 拖拽移动段时长：按路径长度 ≈ 1.2 px/ms，限制在 250–1500 ms。 */
internal fun dragMoveDurationMs(lengthPx: Float): Long =
    (lengthPx * 5f / 6f).roundToLong().coerceIn(250L, 1500L)

internal fun resolveDragLockHoldMs(rawMs: Int): Int =
    rawMs.coerceIn(DRAG_LOCK_HOLD_MIN_MS, DRAG_LOCK_HOLD_MAX_MS)

internal fun computeMicroHoldEndpoint(
    anchorX: Float,
    anchorY: Float,
    towardX: Float,
    towardY: Float,
    shiftPx: Float,
    screenWidth: Int,
    screenHeight: Int,
): TrailPoint {
    val ax = clampGestureCoord(anchorX, screenWidth)
    val ay = clampGestureCoord(anchorY, screenHeight)
    if (!shiftPx.isFinite() || shiftPx <= 0f || (screenWidth <= 1 && screenHeight <= 1)) {
        return TrailPoint(ax, ay)
    }
    val minShift = minOf(0.25f, shiftPx * 0.5f)
    val candidates = ArrayList<TrailPoint>(5)
    if (towardX.isFinite() && towardY.isFinite()) {
        val dx = towardX - ax
        val dy = towardY - ay
        val dist = kotlin.math.hypot(dx, dy)
        if (dist > 1e-4f) {
            val ux = dx / dist
            val uy = dy / dist
            candidates += TrailPoint(
                clampGestureCoord(ax + ux * shiftPx, screenWidth),
                clampGestureCoord(ay + uy * shiftPx, screenHeight),
            )
        }
    }
    candidates += TrailPoint(clampGestureCoord(ax + shiftPx, screenWidth), ay)
    candidates += TrailPoint(clampGestureCoord(ax - shiftPx, screenWidth), ay)
    candidates += TrailPoint(ax, clampGestureCoord(ay + shiftPx, screenHeight))
    candidates += TrailPoint(ax, clampGestureCoord(ay - shiftPx, screenHeight))

    var best = TrailPoint(ax, ay)
    var bestDist = 0f
    for (candidate in candidates) {
        val dist = kotlin.math.hypot(candidate.x - ax, candidate.y - ay)
        if (dist >= minShift) return candidate
        if (dist > bestDist) {
            bestDist = dist
            best = candidate
        }
    }
    return best
}

internal data class DragLockGesturePlan(
    val startX: Float,
    val startY: Float,
    val holdEndX: Float,
    val holdEndY: Float,
    val holdDurationMs: Long,
    val movePoints: List<TrailPoint>,
    val moveDurationMs: Long,
    val settleEndX: Float,
    val settleEndY: Float,
    val settleDurationMs: Long,
    val checkPoints: FloatArray,
    val startPoints: FloatArray,
) {
    val hasHold: Boolean get() = holdDurationMs > 0L
    val hasSettle: Boolean get() = settleDurationMs > 0L

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DragLockGesturePlan) return false
        return startX == other.startX &&
            startY == other.startY &&
            holdEndX == other.holdEndX &&
            holdEndY == other.holdEndY &&
            holdDurationMs == other.holdDurationMs &&
            movePoints == other.movePoints &&
            moveDurationMs == other.moveDurationMs &&
            settleEndX == other.settleEndX &&
            settleEndY == other.settleEndY &&
            settleDurationMs == other.settleDurationMs &&
            checkPoints.contentEquals(other.checkPoints) &&
            startPoints.contentEquals(other.startPoints)
    }

    override fun hashCode(): Int {
        var result = startX.hashCode()
        result = 31 * result + startY.hashCode()
        result = 31 * result + holdEndX.hashCode()
        result = 31 * result + holdEndY.hashCode()
        result = 31 * result + holdDurationMs.hashCode()
        result = 31 * result + movePoints.hashCode()
        result = 31 * result + moveDurationMs.hashCode()
        result = 31 * result + settleEndX.hashCode()
        result = 31 * result + settleEndY.hashCode()
        result = 31 * result + settleDurationMs.hashCode()
        result = 31 * result + checkPoints.contentHashCode()
        result = 31 * result + startPoints.contentHashCode()
        return result
    }
}

internal fun planDragLockGesture(
    rawTrail: List<TrailPoint>,
    holdMs: Int,
    minDistancePx: Float,
    screenWidth: Int,
    screenHeight: Int,
): DragLockGesturePlan? {
    if (rawTrail.size < 2 || screenWidth <= 0 || screenHeight <= 0) return null

    val clamped = ArrayList<TrailPoint>(rawTrail.size)
    for (pt in rawTrail) {
        val cx = clampGestureCoord(pt.x, screenWidth)
        val cy = clampGestureCoord(pt.y, screenHeight)
        val prev = clamped.lastOrNull()
        if (prev == null || cx != prev.x || cy != prev.y) {
            clamped += TrailPoint(cx, cy)
        }
    }
    if (clamped.size < 2 || trailLength(clamped) < minDistancePx) return null

    val resolvedHoldMs = resolveDragLockHoldMs(holdMs)
    val start = clamped.first()
    val end = clamped.last()
    val startPoints = floatArrayOf(start.x, start.y)

    if (resolvedHoldMs == 0) {
        val checkPoints = FloatArray(clamped.size * 2)
        clamped.forEachIndexed { idx, pt ->
            checkPoints[idx * 2] = pt.x
            checkPoints[idx * 2 + 1] = pt.y
        }
        return DragLockGesturePlan(
            startX = start.x,
            startY = start.y,
            holdEndX = start.x,
            holdEndY = start.y,
            holdDurationMs = 0L,
            movePoints = clamped,
            moveDurationMs = dragMoveDurationMs(trailLength(clamped)),
            settleEndX = end.x,
            settleEndY = end.y,
            settleDurationMs = 0L,
            checkPoints = checkPoints,
            startPoints = startPoints,
        )
    }

    val holdEnd = computeMicroHoldEndpoint(
        anchorX = start.x,
        anchorY = start.y,
        towardX = clamped[1].x,
        towardY = clamped[1].y,
        shiftPx = DRAG_LOCK_MICRO_SHIFT_PX,
        screenWidth = screenWidth,
        screenHeight = screenHeight,
    )

    val movePoints = ArrayList<TrailPoint>(clamped.size)
    movePoints += holdEnd
    for (idx in 1..clamped.lastIndex) {
        val pt = clamped[idx]
        val distFromLast = kotlin.math.hypot(pt.x - movePoints.last().x, pt.y - movePoints.last().y)
        if (idx < clamped.lastIndex) {
            val distFromStart = kotlin.math.hypot(pt.x - start.x, pt.y - start.y)
            if (distFromStart <= DRAG_LOCK_MICRO_SHIFT_PX || distFromLast < 0.5f) {
                continue
            }
            movePoints += pt
        } else {
            if (distFromLast >= 0.5f) {
                movePoints += pt
            } else if (movePoints.size == 1) {
                return null
            }
        }
    }
    if (movePoints.size < 2) return null

    val moveDurationMs = dragMoveDurationMs(trailLength(movePoints))
    val moveEnd = movePoints.last()
    val prevBeforeEnd = movePoints[movePoints.lastIndex - 1]
    val settleEnd = computeMicroHoldEndpoint(
        anchorX = moveEnd.x,
        anchorY = moveEnd.y,
        towardX = prevBeforeEnd.x,
        towardY = prevBeforeEnd.y,
        shiftPx = DRAG_LOCK_SETTLE_SHIFT_PX,
        screenWidth = screenWidth,
        screenHeight = screenHeight,
    )

    val checkPoints = FloatArray((1 + movePoints.size + 1) * 2)
    var ci = 0
    checkPoints[ci++] = start.x
    checkPoints[ci++] = start.y
    for (pt in movePoints) {
        checkPoints[ci++] = pt.x
        checkPoints[ci++] = pt.y
    }
    checkPoints[ci++] = settleEnd.x
    checkPoints[ci] = settleEnd.y

    return DragLockGesturePlan(
        startX = start.x,
        startY = start.y,
        holdEndX = holdEnd.x,
        holdEndY = holdEnd.y,
        holdDurationMs = resolvedHoldMs.toLong(),
        movePoints = movePoints,
        moveDurationMs = moveDurationMs,
        settleEndX = settleEnd.x,
        settleEndY = settleEnd.y,
        settleDurationMs = DRAG_LOCK_END_SETTLE_MS,
        checkPoints = checkPoints,
        startPoints = startPoints,
    )
}

/**
 * 触控板边缘防误触。坐标相对触控板自身：触控板是 (0,0)-(w,h)、圆角半径 [radius] 的圆角矩形。
 * 把它整体向内缩 [edge] 得到「有效区」（圆角半径同步缩成 radius - edge）。
 * 按下点不在有效区里——落在宽 [edge] 的边缘带里，或者在圆角外侧——返回 false，这一整次触摸都忽略。
 *
 * - [edge] <= 0：关闭，整个矩形都响应（和 v0.5.3 及以前一样，连圆角外侧的小角也算）。
 * - 触控板很小时，边缘带每边最多占短边的 1/3，中间至少留 1/3，不会整块失灵。
 */
internal fun insideTouchArea(x: Float, y: Float, w: Float, h: Float, radius: Float, edge: Float): Boolean {
    if (edge <= 0f) return true
    val d = minOf(edge, minOf(w, h) / 3f)
    val l = d
    val t = d
    val r = w - d
    val b = h - d
    if (x < l || x > r || y < t || y > b) return false
    val rr = (radius - d).coerceIn(0f, minOf(r - l, b - t) / 2f)
    val cx = x.coerceIn(l + rr, r - rr)
    val cy = y.coerceIn(t + rr, b - rr)
    return kotlin.math.hypot(x - cx, y - cy) <= rr
}

internal fun isPointInsideRect(px: Float, py: Float, x: Int, y: Int, w: Int, h: Int): Boolean =
    w > 0 && h > 0 && px >= x && px <= x + w && py >= y && py <= y + h

internal enum class ThemeTransitionAction {
    NO_OP,
    START_REVEAL,
    REVERSE_TO_BASE,
    EXPAND_REVEAL,
}

internal fun resolveThemeTransitionAction(
    baseDark: Boolean,
    currentRevealDark: Boolean?,
    targetDark: Boolean,
): ThemeTransitionAction = when {
    currentRevealDark != null -> {
        if (targetDark == currentRevealDark) ThemeTransitionAction.EXPAND_REVEAL
        else ThemeTransitionAction.REVERSE_TO_BASE
    }
    targetDark == baseDark -> ThemeTransitionAction.NO_OP
    else -> ThemeTransitionAction.START_REVEAL
}

internal fun computeRevealDuration(
    fromRadius: Float,
    toRadius: Float,
    maxRadius: Float,
    baseDurationMs: Long = 380L,
): Long {
    val distance = kotlin.math.abs(toRadius - fromRadius)
    val maxDist = maxRadius.coerceAtLeast(1f)
    return (baseDurationMs * (distance / maxDist)).roundToLong().coerceIn(100L, baseDurationMs)
}

/**
 * 计算设置页自定义壁纸的半透明主题遮罩颜色（保留 [pageColor] 的 RGB，按 [scrimPercent] 映射 Alpha）。
 */
internal fun computeSettingsBgScrimColor(pageColor: Int, scrimPercent: Int): Int {
    val alpha = (255 * scrimPercent.coerceIn(0, 100) / 100).coerceIn(0, 255)
    return (alpha shl 24) or (pageColor and 0x00FFFFFF)
}

/**
 * 圆形主题扩散动效进行中，判断位于 ([targetX], [targetY]) 的系统栏（状态栏 / 导航栏）
 * 是否已被扩散圆波覆盖，从而在圆波抵达系统栏瞬间同步切换图标深浅，回退时亦随之还原。
 */
internal fun resolveRevealSystemBarDark(
    baseDark: Boolean,
    revealDark: Boolean,
    radius: Float,
    cx: Float,
    cy: Float,
    targetX: Float,
    targetY: Float,
): Boolean {
    if (radius <= 0f) return baseDark
    val dist = kotlin.math.hypot((targetX - cx).toDouble(), (targetY - cy).toDouble()).toFloat()
    return if (radius >= dist) revealDark else baseDark
}

enum class BallLongSwipeMode(val id: String) {
    HYBRID("hybrid"),
    DISTANCE("distance"),
    HOLD("hold"),
    ;

    companion object {
        fun fromId(id: String?): BallLongSwipeMode = entries.firstOrNull { it.id == id } ?: HYBRID
    }
}

enum class BallSwipeTrackMode(val id: String) {
    MAGNETIC("magnetic"),
    LOCKED("locked"),
    FREE("free"),
    ;

    companion object {
        fun fromId(id: String?): BallSwipeTrackMode = entries.firstOrNull { it.id == id } ?: MAGNETIC
    }
}

enum class ScreenRotationLockMode(val id: String) {
    SYSTEM("system"),
    PORTRAIT("portrait"),
    LANDSCAPE("landscape"),
    REVERSE_PORTRAIT("reverse_portrait"),
    REVERSE_LANDSCAPE("reverse_landscape"),
    FULL_SENSOR("full_sensor"),
    ;

    companion object {
        fun fromId(id: String?): ScreenRotationLockMode =
            entries.firstOrNull { it.id == id } ?: SYSTEM
    }
}

/**
 * 沿标准 4 方向 90° 循环（竖屏 0° → 左横 90° → 倒竖 180° → 右横 270° → 竖屏 0°）步进至下一方向。
 * 若当前处于系统默认或四向自由传感器模式，则以 [currentSurfaceRotation]（0=0°, 1=90°, 2=180°, 3=270°）作为起点。
 */
internal fun nextClockwiseRotationMode(
    currentLockMode: ScreenRotationLockMode,
    currentSurfaceRotation: Int,
): ScreenRotationLockMode {
    val current = when (currentLockMode) {
        ScreenRotationLockMode.PORTRAIT,
        ScreenRotationLockMode.LANDSCAPE,
        ScreenRotationLockMode.REVERSE_PORTRAIT,
        ScreenRotationLockMode.REVERSE_LANDSCAPE,
        -> currentLockMode
        ScreenRotationLockMode.SYSTEM,
        ScreenRotationLockMode.FULL_SENSOR,
        -> when (currentSurfaceRotation) {
            1 -> ScreenRotationLockMode.LANDSCAPE
            2 -> ScreenRotationLockMode.REVERSE_PORTRAIT
            3 -> ScreenRotationLockMode.REVERSE_LANDSCAPE
            else -> ScreenRotationLockMode.PORTRAIT
        }
    }
    return when (current) {
        ScreenRotationLockMode.PORTRAIT -> ScreenRotationLockMode.LANDSCAPE
        ScreenRotationLockMode.LANDSCAPE -> ScreenRotationLockMode.REVERSE_PORTRAIT
        ScreenRotationLockMode.REVERSE_PORTRAIT -> ScreenRotationLockMode.REVERSE_LANDSCAPE
        ScreenRotationLockMode.REVERSE_LANDSCAPE -> ScreenRotationLockMode.PORTRAIT
        else -> ScreenRotationLockMode.LANDSCAPE
    }
}

/** 横屏自动隐藏判断：用户主动锁定屏幕方向时豁免自动隐藏，避免锁横屏后悬浮球随之消失。 */
internal fun shouldAutoHideInLandscape(
    isLandscape: Boolean,
    autoHideLandscape: Boolean,
    forcedRotationActive: Boolean,
): Boolean = isLandscape && autoHideLandscape && !forcedRotationActive

internal enum class SwipeDirection {
    UP,
    DOWN,
    LEFT,
    RIGHT,
    UP_LEFT,
    UP_RIGHT,
    DOWN_LEFT,
    DOWN_RIGHT,
    ;

    val isDiagonal: Boolean get() = ordinal >= 4

    companion object {
        val CARDINAL_DIRECTIONS: List<SwipeDirection> = listOf(UP, DOWN, LEFT, RIGHT)
        val DIAGONAL_DIRECTIONS: List<SwipeDirection> = listOf(UP_LEFT, UP_RIGHT, DOWN_LEFT, DOWN_RIGHT)
    }
}

internal data class ScreenStroke(val startX: Float, val startY: Float, val endX: Float, val endY: Float)

/**
 * 计算屏幕居中四向翻页手势起止坐标（无需展开触控板即可直接翻页）：
 * - UP（上一屏）：手指向下划（0.26H → 0.74H）
 * - DOWN（下一屏）：手指向上划（0.74H → 0.26H）
 * - LEFT（左一屏）：手指向右划（0.20W → 0.80W）
 * - RIGHT（右一屏）：手指向左划（0.80W → 0.20W）
 */
internal fun computePageTurnStroke(
    direction: SwipeDirection,
    screenWidth: Int,
    screenHeight: Int,
): ScreenStroke? {
    if (screenWidth <= 0 || screenHeight <= 0) return null
    val w = screenWidth.toFloat()
    val h = screenHeight.toFloat()
    val sx: Float
    val sy: Float
    val ex: Float
    val ey: Float
    when (direction) {
        SwipeDirection.UP -> {
            sx = 0.5f * w
            sy = 0.26f * h
            ex = 0.5f * w
            ey = 0.74f * h
        }
        SwipeDirection.DOWN -> {
            sx = 0.5f * w
            sy = 0.74f * h
            ex = 0.5f * w
            ey = 0.26f * h
        }
        SwipeDirection.LEFT -> {
            sx = 0.20f * w
            sy = 0.5f * h
            ex = 0.80f * w
            ey = 0.5f * h
        }
        SwipeDirection.RIGHT -> {
            sx = 0.80f * w
            sy = 0.5f * h
            ex = 0.20f * w
            ey = 0.5f * h
        }
        else -> return null
    }
    return ScreenStroke(
        startX = clampGestureCoord(sx, screenWidth),
        startY = clampGestureCoord(sy, screenHeight),
        endX = clampGestureCoord(ex, screenWidth),
        endY = clampGestureCoord(ey, screenHeight),
    )
}

internal enum class BallSwipeStage { IDLE, SHORT, LONG, CANCELLED }

internal enum class BallSwipeTransition {
    NONE,
    ENTERED_SHORT,
    DIRECTION_CHANGED_IN_SHORT,
    ENTERED_LONG_BY_DISTANCE,
    DIRECTION_CHANGED_IN_LONG,
    RETRACTED_TO_SHORT,
    CANCELLED_BY_RETURN,
}

internal const val BALL_LONG_SWIPE_HOLD_MIN_MS = 200
internal const val BALL_LONG_SWIPE_HOLD_MAX_MS = 2000
internal const val BALL_LONG_SWIPE_HOLD_DEFAULT_MS = 340
internal const val BALL_LONG_SWIPE_DISTANCE_MIN_DP = 56
internal const val BALL_LONG_SWIPE_DISTANCE_MAX_DP = 160
internal const val BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP = 92
internal const val BALL_LONG_SWIPE_MIN_GAP_DP = 28
internal const val BALL_LONG_SWIPE_EDGE_MARGIN_DP = 24
private const val SQRT2 = 1.4142135f

internal const val BALL_LONG_SWIPE_REPEAT_INTERVAL_MIN_MS = 80
internal const val BALL_LONG_SWIPE_REPEAT_INTERVAL_MAX_MS = 500
internal const val BALL_LONG_SWIPE_REPEAT_INTERVAL_DEFAULT_MS = 180

/** 仅允许音量加减与返回在长滑不松手时连续触发，避免最小化/截图/电源/翻页等动作失控重复或被触控打断。 */
internal fun isBallLongSwipeRepeatableAction(action: PadAction): Boolean = when (action) {
    PadAction.VOLUME_UP, PadAction.VOLUME_DOWN, PadAction.BACK -> true
    else -> false
}

/** 音量加减默认开启持续触发（开箱即用）；返回键需用户手动开启。 */
internal fun defaultBallLongSwipeRepeatEnabled(action: PadAction): Boolean = when (action) {
    PadAction.VOLUME_UP, PadAction.VOLUME_DOWN -> true
    else -> false
}

internal fun isBallLongSwipeRepeatEffective(action: PadAction, enabled: Boolean): Boolean =
    enabled && isBallLongSwipeRepeatableAction(action)

internal fun resolveBallLongSwipeRepeatIntervalMs(configuredMs: Int): Long =
    configuredMs.coerceIn(BALL_LONG_SWIPE_REPEAT_INTERVAL_MIN_MS, BALL_LONG_SWIPE_REPEAT_INTERVAL_MAX_MS).toLong()

/** 进入 LONG 立即触发第 1 次后，给第 2 次触发留出缓冲，避免单步快速抬手时误连发。 */
internal fun resolveBallLongSwipeRepeatInitialDelayMs(intervalMs: Long): Long =
    maxOf(intervalMs + 80L, 240L)

/** 持续触发会话已至少触发一次时，抬手不得再补发长滑/短滑动作。 */
internal fun shouldSuppressBallReleaseActionAfterRepeat(repeatFired: Boolean): Boolean = repeatFired

internal const val BALL_HEAVY_PRESS_MIN_MS = 150L
internal const val BALL_HEAVY_PRESS_MAX_MS = 700L
internal const val BALL_HEAVY_PRESS_DEFAULT_MS = 260
internal const val BALL_HEAVY_TO_LONG_MIN_GAP_MS = 240L
internal const val BALL_LONG_PRESS_MIN_MS = 200
internal const val BALL_LONG_PRESS_MAX_MS = 1500
internal const val BALL_LONG_PRESS_DEFAULT_MS = 450

internal fun resolveSwipeDirection(dx: Float, dy: Float): SwipeDirection {
    return if (kotlin.math.abs(dx) >= kotlin.math.abs(dy)) {
        if (dx < 0) SwipeDirection.LEFT else SwipeDirection.RIGHT
    } else {
        if (dy < 0) SwipeDirection.UP else SwipeDirection.DOWN
    }
}

/**
 * 解析悬浮球滑动方向：
 * - [diagonalEnabled] == false：4 方向（上下左右，更高防误触容差）；
 * - [diagonalEnabled] == true：将 360° 均分为 8 个 45° 扇区（±22.5° 归属对应主方向或斜方向）。
 */
internal fun resolveSwipeDirection(dx: Float, dy: Float, diagonalEnabled: Boolean): SwipeDirection {
    if (!diagonalEnabled) return resolveSwipeDirection(dx, dy)
    if (dx == 0f && dy == 0f) return SwipeDirection.RIGHT
    val deg = Math.toDegrees(kotlin.math.atan2(dy.toDouble(), dx.toDouble()))
    return when {
        deg >= -22.5 && deg < 22.5 -> SwipeDirection.RIGHT
        deg >= 22.5 && deg < 67.5 -> SwipeDirection.DOWN_RIGHT
        deg >= 67.5 && deg < 112.5 -> SwipeDirection.DOWN
        deg >= 112.5 && deg < 157.5 -> SwipeDirection.DOWN_LEFT
        deg >= 157.5 || deg < -157.5 -> SwipeDirection.LEFT
        deg >= -157.5 && deg < -112.5 -> SwipeDirection.UP_LEFT
        deg >= -112.5 && deg < -67.5 -> SwipeDirection.UP
        else -> SwipeDirection.UP_RIGHT
    }
}

internal const val BALL_CARDINAL_SECTOR_MIN_DEG = 45
internal const val BALL_CARDINAL_SECTOR_MAX_DEG = 70
internal const val BALL_CARDINAL_SECTOR_DEFAULT_DEG = 56
internal const val BALL_SWIPE_HYSTERESIS_MAX_DEG = 7.5f
internal const val INV_SQRT2 = 0.70710677f

internal const val BALL_CARDINAL_DIR_MASK: Int = (1 shl 0) or (1 shl 1) or (1 shl 2) or (1 shl 3)
internal const val BALL_ALL_DIR_MASK: Int = 0xFF

internal fun swipeDirectionAngleDeg(direction: SwipeDirection): Float = when (direction) {
    SwipeDirection.RIGHT -> 0f
    SwipeDirection.DOWN_RIGHT -> 45f
    SwipeDirection.DOWN -> 90f
    SwipeDirection.DOWN_LEFT -> 135f
    SwipeDirection.LEFT -> 180f
    SwipeDirection.UP_LEFT -> -135f
    SwipeDirection.UP -> -90f
    SwipeDirection.UP_RIGHT -> -45f
}

internal fun swipeDirectionUnitX(direction: SwipeDirection): Float = when (direction) {
    SwipeDirection.RIGHT -> 1f
    SwipeDirection.LEFT -> -1f
    SwipeDirection.UP, SwipeDirection.DOWN -> 0f
    SwipeDirection.UP_RIGHT, SwipeDirection.DOWN_RIGHT -> INV_SQRT2
    SwipeDirection.UP_LEFT, SwipeDirection.DOWN_LEFT -> -INV_SQRT2
}

internal fun swipeDirectionUnitY(direction: SwipeDirection): Float = when (direction) {
    SwipeDirection.DOWN -> 1f
    SwipeDirection.UP -> -1f
    SwipeDirection.LEFT, SwipeDirection.RIGHT -> 0f
    SwipeDirection.DOWN_LEFT, SwipeDirection.DOWN_RIGHT -> INV_SQRT2
    SwipeDirection.UP_LEFT, SwipeDirection.UP_RIGHT -> -INV_SQRT2
}

internal fun swipeDirectionBit(direction: SwipeDirection): Int = 1 shl direction.ordinal

internal fun swipeDirectionGlyph(direction: SwipeDirection): String = when (direction) {
    SwipeDirection.UP -> "↑"
    SwipeDirection.DOWN -> "↓"
    SwipeDirection.LEFT -> "←"
    SwipeDirection.RIGHT -> "→"
    SwipeDirection.UP_LEFT -> "↖"
    SwipeDirection.UP_RIGHT -> "↗"
    SwipeDirection.DOWN_LEFT -> "↙"
    SwipeDirection.DOWN_RIGHT -> "↘"
}

/** 计算两个角度（度）在圆周上的最短无符号角距，返回值严格落在 [0f, 180f]。 */
internal fun angularDistanceDeg(aDeg: Float, bDeg: Float): Float {
    var diff = (aDeg - bDeg) % 360f
    if (diff > 180f) diff -= 360f
    if (diff < -180f) diff += 360f
    return kotlin.math.abs(diff)
}

/**
 * 悬浮球智能扇区 + 加权主方向偏置 + 角度迟滞方向解析器（热路径零分配）：
 * - [BallSwipeTrackMode.LOCKED] 且已有 [currentLockedOrActiveDir] 时严格锁轨返回当前方向；
 * - [smartSectorsEnabled] 开启时仅让已绑定动作的方向参与扇区划分（若全未绑定则回落至全启用方向）；
 * - 8 方向模式下使用 [cardinalSectorDeg]（45°..70°）加权保护正方向，剩余扇区由斜向平分；
 * - 已有激活方向时施加真实度数级角度迟滞死区，避免拇指微抖在扇区边界反复横跳。
 */
internal fun resolveBallSwipeDirection(
    dx: Float,
    dy: Float,
    diagonalEnabled: Boolean,
    trackMode: BallSwipeTrackMode,
    smartSectorsEnabled: Boolean,
    activeDirectionMask: Int,
    cardinalSectorDeg: Int,
    currentLockedOrActiveDir: SwipeDirection?,
): SwipeDirection {
    if (trackMode == BallSwipeTrackMode.LOCKED && currentLockedOrActiveDir != null) {
        return currentLockedOrActiveDir
    }
    val enabledMask = if (diagonalEnabled) BALL_ALL_DIR_MASK else BALL_CARDINAL_DIR_MASK
    val masked = if (smartSectorsEnabled) (activeDirectionMask and enabledMask) else enabledMask
    val candidateMask = if (masked != 0) masked else enabledMask

    if (dx == 0f && dy == 0f &&
        currentLockedOrActiveDir != null &&
        (candidateMask and swipeDirectionBit(currentLockedOrActiveDir)) != 0
    ) {
        return currentLockedOrActiveDir
    }

    val angleDeg = Math.toDegrees(kotlin.math.atan2(dy.toDouble(), dx.toDouble())).toFloat()
    val clampedCardinalDeg = cardinalSectorDeg.coerceIn(BALL_CARDINAL_SECTOR_MIN_DEG, BALL_CARDINAL_SECTOR_MAX_DEG).toFloat()
    val cardinalHalf = if (diagonalEnabled) clampedCardinalDeg * 0.5f else 45f
    val diagonalHalf = (45f - cardinalHalf).coerceAtLeast(10f)
    val hysteresisBonusDeg = if (diagonalEnabled) {
        minOf(BALL_SWIPE_HYSTERESIS_MAX_DEG, diagonalHalf * 0.55f)
    } else {
        BALL_SWIPE_HYSTERESIS_MAX_DEG
    }

    var bestDir = SwipeDirection.RIGHT
    var bestScore = Float.POSITIVE_INFINITY
    val entries = SwipeDirection.entries
    for (i in 0 until entries.size) {
        val dir = entries[i]
        if ((candidateMask and swipeDirectionBit(dir)) == 0) continue
        val halfW = if (dir.isDiagonal) diagonalHalf else cardinalHalf
        val rawDist = angularDistanceDeg(angleDeg, swipeDirectionAngleDeg(dir))
        val score = rawDist / halfW
        if (score < bestScore - 1e-5f ||
            (kotlin.math.abs(score - bestScore) <= 1e-5f && dir == currentLockedOrActiveDir)
        ) {
            bestScore = score
            bestDir = dir
        }
    }

    if (currentLockedOrActiveDir != null &&
        bestDir != currentLockedOrActiveDir &&
        (candidateMask and swipeDirectionBit(currentLockedOrActiveDir)) != 0
    ) {
        val curAngle = swipeDirectionAngleDeg(currentLockedOrActiveDir)
        val bestAngle = swipeDirectionAngleDeg(bestDir)
        val curDist = angularDistanceDeg(angleDeg, curAngle)
        val sep = angularDistanceDeg(curAngle, bestAngle)
        val curHalf = if (currentLockedOrActiveDir.isDiagonal) diagonalHalf else cardinalHalf
        val bestHalf = if (bestDir.isDiagonal) diagonalHalf else cardinalHalf
        val boundaryFromCur = sep * (curHalf / (curHalf + bestHalf))
        if (curDist < boundaryFromCur + hysteresisBonusDeg && curDist < sep - 2f) {
            return currentLockedOrActiveDir
        }
    }
    return bestDir
}

/**
 * 将原始位移向量 ([dx], [dy]) 投影至对应方向轨道（零分配写入 [out]）：
 * - [BallSwipeTrackMode.FREE] 保持原始 360° 向量；
 * - [BallSwipeTrackMode.MAGNETIC] / [BallSwipeTrackMode.LOCKED] 投影到方向单位向量并截断负向回拉至 0。
 */
internal fun projectBallSwipeVectorInto(
    out: FloatArray,
    dx: Float,
    dy: Float,
    direction: SwipeDirection,
    trackMode: BallSwipeTrackMode,
) {
    if (trackMode == BallSwipeTrackMode.FREE) {
        out[0] = dx
        out[1] = dy
        return
    }
    val ux = swipeDirectionUnitX(direction)
    val uy = swipeDirectionUnitY(direction)
    val proj = (dx * ux + dy * uy).coerceAtLeast(0f)
    out[0] = ux * proj
    out[1] = uy * proj
}

/**
 * 计算悬浮球滑动有效距离：
 * - [BallSwipeTrackMode.LOCKED] 且已有锁定方向时取沿锁定轴的正向投影（侧偏不增距，拉回过中心清零取消）；
 * - 其余模式使用欧氏距离。
 */
internal fun resolveBallEffectiveSwipeDistPx(
    dx: Float,
    dy: Float,
    lockedDirection: SwipeDirection?,
    trackMode: BallSwipeTrackMode,
): Float {
    if (trackMode == BallSwipeTrackMode.LOCKED && lockedDirection != null) {
        val ux = swipeDirectionUnitX(lockedDirection)
        val uy = swipeDirectionUnitY(lockedDirection)
        return (dx * ux + dy * uy).coerceAtLeast(0f)
    }
    return kotlin.math.hypot(dx, dy)
}

/**
 * 计算防遮挡手势提示胶囊的屏幕左上角坐标：
 * - 跟随 [direction]（上/下/左/右及四斜向）紧贴悬浮球对应方位弹出；
 * - 无方向（原地重按 / 取消）时默认悬停于悬浮球上方；
 * - 自动在贴顶 / 贴底 / 贴左 / 贴右边缘空间不足时安全翻转，确保永不压在悬浮球上或越出屏幕。
 */
internal fun computeBallHintPillPosition(
    anchorX: Int,
    anchorY: Int,
    ballSizePx: Int,
    pillW: Int,
    pillH: Int,
    screenW: Int,
    screenH: Int,
    gapPx: Int,
    edgeMarginPx: Int,
    topSafeMarginPx: Int,
    direction: SwipeDirection? = null,
): PanelPosition {
    val centerX = anchorX + ballSizePx / 2
    val centerY = anchorY + ballSizePx / 2
    val maxX = (screenW - pillW - edgeMarginPx).coerceAtLeast(edgeMarginPx)
    val maxY = (screenH - pillH - edgeMarginPx).coerceAtLeast(edgeMarginPx)
    val aboveY = anchorY - pillH - gapPx
    val belowY = anchorY + ballSizePx + gapPx

    fun verticalPreferAbove(): Int = if (aboveY >= topSafeMarginPx) {
        aboveY.coerceAtMost(maxY)
    } else {
        belowY.coerceIn(edgeMarginPx, maxY)
    }

    fun verticalPreferBelow(): Int = if (belowY <= maxY) {
        belowY.coerceAtLeast(topSafeMarginPx)
    } else {
        aboveY.coerceIn(topSafeMarginPx, maxY)
    }

    return when (direction) {
        null, SwipeDirection.UP -> {
            val x = (centerX - pillW / 2).coerceIn(edgeMarginPx, maxX)
            PanelPosition(x, verticalPreferAbove())
        }
        SwipeDirection.DOWN -> {
            val x = (centerX - pillW / 2).coerceIn(edgeMarginPx, maxX)
            PanelPosition(x, verticalPreferBelow())
        }
        SwipeDirection.LEFT -> {
            val leftX = anchorX - pillW - gapPx
            if (leftX >= edgeMarginPx) {
                val y = (centerY - pillH / 2).coerceIn(topSafeMarginPx, maxY)
                PanelPosition(leftX, y)
            } else {
                val x = (centerX - pillW / 2).coerceIn(edgeMarginPx, maxX)
                PanelPosition(x, verticalPreferAbove())
            }
        }
        SwipeDirection.RIGHT -> {
            val rightX = anchorX + ballSizePx + gapPx
            if (rightX <= maxX) {
                val y = (centerY - pillH / 2).coerceIn(topSafeMarginPx, maxY)
                PanelPosition(rightX, y)
            } else {
                val x = (centerX - pillW / 2).coerceIn(edgeMarginPx, maxX)
                PanelPosition(x, verticalPreferAbove())
            }
        }
        SwipeDirection.UP_LEFT -> {
            val x = (centerX - pillW).coerceIn(edgeMarginPx, maxX)
            PanelPosition(x, verticalPreferAbove())
        }
        SwipeDirection.UP_RIGHT -> {
            val x = centerX.coerceIn(edgeMarginPx, maxX)
            PanelPosition(x, verticalPreferAbove())
        }
        SwipeDirection.DOWN_LEFT -> {
            val x = (centerX - pillW).coerceIn(edgeMarginPx, maxX)
            PanelPosition(x, verticalPreferBelow())
        }
        SwipeDirection.DOWN_RIGHT -> {
            val x = centerX.coerceIn(edgeMarginPx, maxX)
            PanelPosition(x, verticalPreferBelow())
        }
    }
}

internal fun isSwipeGesture(dx: Float, dy: Float, thresholdPx: Float): Boolean {
    return kotlin.math.hypot(dx, dy) >= thresholdPx
}

internal fun resolveBallSwipeAction(
    direction: SwipeDirection,
    upAction: PadAction,
    downAction: PadAction,
    leftAction: PadAction,
    rightAction: PadAction,
    upLeftAction: PadAction = PadAction.NONE,
    upRightAction: PadAction = PadAction.NONE,
    downLeftAction: PadAction = PadAction.NONE,
    downRightAction: PadAction = PadAction.NONE,
): PadAction = when (direction) {
    SwipeDirection.UP -> upAction
    SwipeDirection.DOWN -> downAction
    SwipeDirection.LEFT -> leftAction
    SwipeDirection.RIGHT -> rightAction
    SwipeDirection.UP_LEFT -> upLeftAction
    SwipeDirection.UP_RIGHT -> upRightAction
    SwipeDirection.DOWN_LEFT -> downLeftAction
    SwipeDirection.DOWN_RIGHT -> downRightAction
}

internal fun resolveBallLongSwipeAction(
    direction: SwipeDirection,
    upAction: PadAction,
    downAction: PadAction,
    leftAction: PadAction,
    rightAction: PadAction,
    upLeftAction: PadAction = PadAction.NONE,
    upRightAction: PadAction = PadAction.NONE,
    downLeftAction: PadAction = PadAction.NONE,
    downRightAction: PadAction = PadAction.NONE,
): PadAction = when (direction) {
    SwipeDirection.UP -> upAction
    SwipeDirection.DOWN -> downAction
    SwipeDirection.LEFT -> leftAction
    SwipeDirection.RIGHT -> rightAction
    SwipeDirection.UP_LEFT -> upLeftAction
    SwipeDirection.UP_RIGHT -> upRightAction
    SwipeDirection.DOWN_LEFT -> downLeftAction
    SwipeDirection.DOWN_RIGHT -> downRightAction
}

internal fun resolveBallLongSwipeThresholdPx(
    shortThresholdPx: Float,
    configuredDistancePx: Float,
    minGapPx: Float,
): Float {
    val safeShort = shortThresholdPx.coerceAtLeast(0f)
    val safeGap = minGapPx.coerceAtLeast(1f)
    return maxOf(configuredDistancePx, safeShort + safeGap)
}

internal fun resolveBallLongSwipeRetractThresholdPx(
    shortThresholdPx: Float,
    longThresholdPx: Float,
): Float {
    val safeShort = shortThresholdPx.coerceAtLeast(0f)
    val span = longThresholdPx - safeShort
    if (span <= 0f) return safeShort
    val minBound = safeShort + span * 0.15f
    val maxBound = longThresholdPx - span * 0.12f
    val preferred = maxOf(safeShort * 1.15f, longThresholdPx * 0.78f)
    return preferred.coerceIn(minBound, maxBound)
}

internal fun isBallLongSwipeEdgeConstrained(
    direction: SwipeDirection,
    anchorCenterX: Float,
    anchorCenterY: Float,
    screenW: Int,
    screenH: Int,
    longThresholdPx: Float,
    marginPx: Float,
): Boolean {
    if (screenW <= 0 || screenH <= 0) return false
    val availableRoom = when (direction) {
        SwipeDirection.LEFT -> anchorCenterX
        SwipeDirection.RIGHT -> screenW - anchorCenterX
        SwipeDirection.UP -> anchorCenterY
        SwipeDirection.DOWN -> screenH - anchorCenterY
        SwipeDirection.UP_LEFT -> minOf(anchorCenterX, anchorCenterY) * SQRT2
        SwipeDirection.UP_RIGHT -> minOf(screenW - anchorCenterX, anchorCenterY) * SQRT2
        SwipeDirection.DOWN_LEFT -> minOf(anchorCenterX, screenH - anchorCenterY) * SQRT2
        SwipeDirection.DOWN_RIGHT -> minOf(screenW - anchorCenterX, screenH - anchorCenterY) * SQRT2
    }
    val requiredRoom = longThresholdPx.coerceAtLeast(0f) + marginPx.coerceAtLeast(0f)
    return availableRoom < requiredRoom
}

internal fun shouldAllowBallLongSwipeHold(
    mode: BallLongSwipeMode,
    isEdgeConstrained: Boolean,
): Boolean = when (mode) {
    BallLongSwipeMode.HYBRID -> true
    BallLongSwipeMode.HOLD -> true
    BallLongSwipeMode.DISTANCE -> isEdgeConstrained
}

internal fun shouldAllowBallLongSwipeDistance(mode: BallLongSwipeMode): Boolean = when (mode) {
    BallLongSwipeMode.HYBRID, BallLongSwipeMode.DISTANCE -> true
    BallLongSwipeMode.HOLD -> false
}

internal fun shouldPromoteBallSwipeToLongOnRelease(
    mode: BallLongSwipeMode,
    hasLongAction: Boolean,
    distPx: Float,
    longThresholdPx: Float,
): Boolean =
    hasLongAction && shouldAllowBallLongSwipeDistance(mode) && distPx >= longThresholdPx

internal fun resolveBallLongPressHoldMs(configuredLongPressMs: Int, minSafeMs: Long = 200L): Long {
    return maxOf(configuredLongPressMs.toLong(), minSafeMs)
}

internal data class BallPressSchedule(
    val heavyPressMs: Long,
    val longHeavyPressMs: Long,
)

internal fun resolveBallPressSchedule(
    heavyAction: PadAction,
    longHeavyAction: PadAction,
    configuredHeavyPressMs: Int,
    configuredLongPressMs: Int,
): BallPressSchedule {
    if (heavyAction == PadAction.NONE) {
        val longMs = if (longHeavyAction != PadAction.NONE) {
            resolveBallLongPressHoldMs(configuredLongPressMs)
        } else {
            0L
        }
        return BallPressSchedule(heavyPressMs = 0L, longHeavyPressMs = longMs)
    }
    val heavyMs = configuredHeavyPressMs.toLong().coerceIn(BALL_HEAVY_PRESS_MIN_MS, BALL_HEAVY_PRESS_MAX_MS)
    val hasDistinctStage2 = longHeavyAction != PadAction.NONE &&
        !(heavyAction == PadAction.MOVE_BALL && longHeavyAction == PadAction.MOVE_BALL)
    val longMs = if (hasDistinctStage2) {
        maxOf(resolveBallLongPressHoldMs(configuredLongPressMs), heavyMs + BALL_HEAVY_TO_LONG_MIN_GAP_MS)
    } else {
        0L
    }
    return BallPressSchedule(heavyPressMs = heavyMs, longHeavyPressMs = longMs)
}

internal fun shouldStartBallDragImmediatelyOnHeavyPress(
    heavyAction: PadAction,
    longHeavyPressMs: Long,
): Boolean = heavyAction == PadAction.MOVE_BALL && longHeavyPressMs <= 0L

internal fun resolveBallArmedPressCancelSlopPx(
    baseSlopPx: Float,
    minArmedSlopPx: Float,
): Float = maxOf(baseSlopPx.coerceAtLeast(0f) * 1.45f, minArmedSlopPx.coerceAtLeast(0f))

internal fun shouldCancelBallLongPress(distPx: Float, slopPx: Float): Boolean {
    return distPx > slopPx
}

internal data class SwipeOffset(val x: Float, val y: Float)

/**
 * 计算悬浮球手势滑动时的弹性阻尼位移。
 * 阻尼采用指数衰减曲线：位移越远阻力越大，平滑渐进逼近 [maxOffsetPx]，
 * 既保证手势跟手直观，又防止悬浮球被过度拉离原始锚点。
 */
internal fun computeDampedSwipeOffset(
    dx: Float,
    dy: Float,
    maxOffsetPx: Float,
    dampingFactor: Float = 1.5f,
): SwipeOffset {
    val dist = kotlin.math.hypot(dx, dy)
    if (dist <= 0.001f || maxOffsetPx <= 0f) return SwipeOffset(0f, 0f)
    val scale = maxOffsetPx * (1f - kotlin.math.exp(-dist / (maxOffsetPx * dampingFactor)))
    val ratio = scale / dist
    return SwipeOffset(dx * ratio, dy * ratio)
}

internal fun resolveBallCancelThreshold(swipeThresholdPx: Float, minCancelPx: Float): Float {
    val preferred = maxOf(minCancelPx, swipeThresholdPx * 0.5f)
    return minOf(preferred, swipeThresholdPx * 0.75f)
}

/**
 * 悬浮球两阶段（短滑 / 长滑）手势追踪与回退打断状态机。
 * - 兼容单阶段短滑与中心迟滞取消（<= cancelThreshold）；
 * - 支持距离触发二阶长滑、回拉迟滞降回短滑（<= longSwipeRetractThresholdPx）、悬停升级锁定与方向切换重评估；
 * - 当目标方向未绑定长滑动作（NONE）时绝不进入 LONG 阶段，对原有短滑零干扰。
 */
internal class BallSwipeTracker(
    swipeThresholdPx: Float,
    cancelThresholdPx: Float,
) {
    var swipeThresholdPx: Float = swipeThresholdPx
        private set
    var cancelThresholdPx: Float = cancelThresholdPx
        private set
    var longSwipeThresholdPx: Float = resolveBallLongSwipeThresholdPx(swipeThresholdPx, swipeThresholdPx + 56f, 28f)
        private set
    var longSwipeRetractThresholdPx: Float = resolveBallLongSwipeRetractThresholdPx(swipeThresholdPx, longSwipeThresholdPx)
        private set
    private val longThresholdsByDir = FloatArray(SwipeDirection.entries.size)
    private val retractThresholdsByDir = FloatArray(SwipeDirection.entries.size)
    var stage: BallSwipeStage = BallSwipeStage.IDLE
        private set
    var activeDirection: SwipeDirection? = null
        private set
    var isLongLatchedByHold: Boolean = false
        private set
    var hasArmedSwipe: Boolean = false
        private set
    var isCancelledByReturn: Boolean = false
        private set

    init {
        longThresholdsByDir.fill(longSwipeThresholdPx)
        retractThresholdsByDir.fill(longSwipeRetractThresholdPx)
    }

    fun longThresholdFor(direction: SwipeDirection): Float = longThresholdsByDir[direction.ordinal]

    fun retractThresholdFor(direction: SwipeDirection): Float = retractThresholdsByDir[direction.ordinal]

    fun configure(swipeThresholdPx: Float, cancelThresholdPx: Float) {
        val defaultLong = resolveBallLongSwipeThresholdPx(swipeThresholdPx, swipeThresholdPx + 56f, 28f)
        val defaultRetract = resolveBallLongSwipeRetractThresholdPx(swipeThresholdPx, defaultLong)
        configure(swipeThresholdPx, cancelThresholdPx, defaultLong, defaultRetract)
    }

    fun configure(
        swipeThresholdPx: Float,
        cancelThresholdPx: Float,
        longSwipeThresholdPx: Float,
        longSwipeRetractThresholdPx: Float,
    ) {
        this.swipeThresholdPx = swipeThresholdPx
        this.cancelThresholdPx = cancelThresholdPx
        this.longSwipeThresholdPx = maxOf(longSwipeThresholdPx, swipeThresholdPx + 1f)
        this.longSwipeRetractThresholdPx = longSwipeRetractThresholdPx.coerceIn(swipeThresholdPx, this.longSwipeThresholdPx)
        longThresholdsByDir.fill(this.longSwipeThresholdPx)
        retractThresholdsByDir.fill(this.longSwipeRetractThresholdPx)
        reset()
    }

    /**
     * 上/下/左/右各自独立的长滑触发距离与回拉迟滞阈值（斜方向默认回退至 UP 阈值以保持向后兼容）。
     */
    fun configurePerDirection(
        swipeThresholdPx: Float,
        cancelThresholdPx: Float,
        longUpPx: Float,
        retractUpPx: Float,
        longDownPx: Float,
        retractDownPx: Float,
        longLeftPx: Float,
        retractLeftPx: Float,
        longRightPx: Float,
        retractRightPx: Float,
    ) {
        configurePerDirection8(
            swipeThresholdPx = swipeThresholdPx,
            cancelThresholdPx = cancelThresholdPx,
            longUpPx = longUpPx,
            retractUpPx = retractUpPx,
            longDownPx = longDownPx,
            retractDownPx = retractDownPx,
            longLeftPx = longLeftPx,
            retractLeftPx = retractLeftPx,
            longRightPx = longRightPx,
            retractRightPx = retractRightPx,
            longUpLeftPx = longUpPx,
            retractUpLeftPx = retractUpPx,
            longUpRightPx = longUpPx,
            retractUpRightPx = retractUpPx,
            longDownLeftPx = longUpPx,
            retractDownLeftPx = retractUpPx,
            longDownRightPx = longUpPx,
            retractDownRightPx = retractUpPx,
        )
    }

    /**
     * 八方向（四正 + 四斜）各自独立的长滑触发距离与回拉迟滞阈值，热路径零分配。
     */
    fun configurePerDirection8(
        swipeThresholdPx: Float,
        cancelThresholdPx: Float,
        longUpPx: Float,
        retractUpPx: Float,
        longDownPx: Float,
        retractDownPx: Float,
        longLeftPx: Float,
        retractLeftPx: Float,
        longRightPx: Float,
        retractRightPx: Float,
        longUpLeftPx: Float,
        retractUpLeftPx: Float,
        longUpRightPx: Float,
        retractUpRightPx: Float,
        longDownLeftPx: Float,
        retractDownLeftPx: Float,
        longDownRightPx: Float,
        retractDownRightPx: Float,
    ) {
        this.swipeThresholdPx = swipeThresholdPx
        this.cancelThresholdPx = cancelThresholdPx
        setDirectionThresholds(SwipeDirection.UP, longUpPx, retractUpPx)
        setDirectionThresholds(SwipeDirection.DOWN, longDownPx, retractDownPx)
        setDirectionThresholds(SwipeDirection.LEFT, longLeftPx, retractLeftPx)
        setDirectionThresholds(SwipeDirection.RIGHT, longRightPx, retractRightPx)
        setDirectionThresholds(SwipeDirection.UP_LEFT, longUpLeftPx, retractUpLeftPx)
        setDirectionThresholds(SwipeDirection.UP_RIGHT, longUpRightPx, retractUpRightPx)
        setDirectionThresholds(SwipeDirection.DOWN_LEFT, longDownLeftPx, retractDownLeftPx)
        setDirectionThresholds(SwipeDirection.DOWN_RIGHT, longDownRightPx, retractDownRightPx)
        this.longSwipeThresholdPx = longThresholdsByDir[SwipeDirection.UP.ordinal]
        this.longSwipeRetractThresholdPx = retractThresholdsByDir[SwipeDirection.UP.ordinal]
        reset()
    }

    private fun setDirectionThresholds(direction: SwipeDirection, rawLongPx: Float, rawRetractPx: Float) {
        val longPx = maxOf(rawLongPx, swipeThresholdPx + 1f)
        longThresholdsByDir[direction.ordinal] = longPx
        retractThresholdsByDir[direction.ordinal] = rawRetractPx.coerceIn(swipeThresholdPx, longPx)
    }

    /**
     * 根据当前与触摸起点的欧氏距离更新单阶段状态（保持向后兼容）。
     * @return true 当且仅当本次移动刚跨入中心打断圈，需要立即派发震动提示手势已打断。
     */
    fun onMove(distPx: Float): Boolean {
        val dir = activeDirection ?: SwipeDirection.RIGHT
        val transition = updateMove(
            distPx = distPx,
            direction = dir,
            hasLongAction = false,
            allowDistanceLong = false,
        )
        return transition == BallSwipeTransition.CANCELLED_BY_RETURN
    }

    /**
     * 两阶段（IDLE / SHORT / LONG / CANCELLED）状态更新，热路径零分配。
     */
    fun updateMove(
        distPx: Float,
        direction: SwipeDirection,
        hasLongAction: Boolean,
        allowDistanceLong: Boolean,
    ): BallSwipeTransition {
        if (stage == BallSwipeStage.IDLE || stage == BallSwipeStage.CANCELLED) {
            if (distPx < swipeThresholdPx) return BallSwipeTransition.NONE
            activeDirection = direction
            isLongLatchedByHold = false
            isCancelledByReturn = false
            hasArmedSwipe = true
            return if (hasLongAction && allowDistanceLong && distPx >= longThresholdsByDir[direction.ordinal]) {
                stage = BallSwipeStage.LONG
                BallSwipeTransition.ENTERED_LONG_BY_DISTANCE
            } else {
                stage = BallSwipeStage.SHORT
                BallSwipeTransition.ENTERED_SHORT
            }
        }

        if (distPx < swipeThresholdPx && distPx <= cancelThresholdPx) {
            stage = BallSwipeStage.CANCELLED
            activeDirection = null
            isLongLatchedByHold = false
            hasArmedSwipe = false
            isCancelledByReturn = true
            return BallSwipeTransition.CANCELLED_BY_RETURN
        }

        val dirChanged = activeDirection != direction
        if (stage == BallSwipeStage.SHORT) {
            activeDirection = direction
            if (hasLongAction && allowDistanceLong && distPx >= longThresholdsByDir[direction.ordinal]) {
                stage = BallSwipeStage.LONG
                isLongLatchedByHold = false
                return BallSwipeTransition.ENTERED_LONG_BY_DISTANCE
            }
            return if (dirChanged) {
                BallSwipeTransition.DIRECTION_CHANGED_IN_SHORT
            } else {
                BallSwipeTransition.NONE
            }
        }

        // stage == BallSwipeStage.LONG
        if (dirChanged) {
            activeDirection = direction
            isLongLatchedByHold = false
            if (hasLongAction && allowDistanceLong && distPx >= longThresholdsByDir[direction.ordinal]) {
                return BallSwipeTransition.DIRECTION_CHANGED_IN_LONG
            }
            stage = BallSwipeStage.SHORT
            return BallSwipeTransition.RETRACTED_TO_SHORT
        }

        if (!hasLongAction) {
            isLongLatchedByHold = false
            stage = BallSwipeStage.SHORT
            return BallSwipeTransition.RETRACTED_TO_SHORT
        }

        if (!isLongLatchedByHold && (!allowDistanceLong || distPx <= retractThresholdsByDir[direction.ordinal])) {
            stage = BallSwipeStage.SHORT
            return BallSwipeTransition.RETRACTED_TO_SHORT
        }

        return BallSwipeTransition.NONE
    }

    /**
     * 悬停计时器到期时将 SHORT 阶段升级锁定为 LONG 阶段。
     */
    fun upgradeToLongByHold(hasLongAction: Boolean): Boolean {
        if (stage != BallSwipeStage.SHORT || !hasLongAction) return false
        stage = BallSwipeStage.LONG
        isLongLatchedByHold = true
        return true
    }

    fun reset() {
        stage = BallSwipeStage.IDLE
        activeDirection = null
        isLongLatchedByHold = false
        hasArmedSwipe = false
        isCancelledByReturn = false
    }
}

/**
 * 悬浮球拖拽形变参数。
 * stretch: 沿拖拽方向的主轴伸长比例（>= 1.0）
 * squash: 垂直于拖拽方向的次轴压扁比例（<= 1.0，保体积保面积）
 * rotationDeg: 形变主轴朝向角度（0..360度）
 * iconTranslationX: 内核图标视差轻微跟手 X 偏移
 * iconTranslationY: 内核图标视差轻微跟手 Y 偏移
 */
internal data class BallDeformation(
    val stretch: Float,
    val squash: Float,
    val rotationDeg: Float,
    val iconTranslationX: Float,
    val iconTranslationY: Float,
)

/**
 * 根据位移向量 (dx, dy) 及参考距离计算悬浮球果冻拉伸形变。
 */
internal fun computeBallDeformation(
    dx: Float,
    dy: Float,
    maxOffsetPx: Float,
    maxStretch: Float = 0.22f,
    maxSquash: Float = 0.16f,
    parallaxRatio: Float = 0.10f,
): BallDeformation {
    val dist = kotlin.math.hypot(dx, dy)
    if (dist < 0.5f || maxOffsetPx <= 0f) {
        return BallDeformation(
            stretch = 1f,
            squash = 1f,
            rotationDeg = 0f,
            iconTranslationX = 0f,
            iconTranslationY = 0f,
        )
    }

    val angleDeg = Math.toDegrees(kotlin.math.atan2(dy.toDouble(), dx.toDouble())).toFloat()

    // 归一化位移并使用平滑饱和曲线，确保大距离拖动时平稳柔和，不发生突变或过度形变
    val normalized = (dist / maxOffsetPx).coerceIn(0f, 2.5f)
    val tension = normalized / (1f + 0.6f * normalized)

    val stretch = 1f + maxStretch * tension
    // 保体积面积约束：squash 随 stretch 缩减，保证视觉面积平衡
    val squash = (1f / (1f + maxStretch * tension * 0.9f)).coerceAtLeast(1f - maxSquash)

    // 内核图标视差跟手偏移（给用户水滴液体内部核心微移的纵深立体感）
    val maxParallax = maxOffsetPx * 0.25f
    val currentParallax = (dist * parallaxRatio).coerceAtMost(maxParallax)
    val dirX = dx / dist
    val dirY = dy / dist
    val iconTx = dirX * currentParallax
    val iconTy = dirY * currentParallax

    return BallDeformation(
        stretch = stretch,
        squash = squash,
        rotationDeg = angleDeg,
        iconTranslationX = iconTx,
        iconTranslationY = iconTy,
    )
}

/**
 * 饱满气泡微凸外弧量计算：
 * - 当长宽比为 1.0（正圆）时，外凸量为 0（保持完美纯正圆）；
 * - 当长宽比拉长时，两端严格保持 100% 圆润平滑的半球形穹顶，长边向外呈现柔和微凸的气泡张力弧度；
 * - 严格杜绝两端收缩变尖（消除橄榄球/柠檬尖角）。
 */
internal fun bubbleBulgeAmount(aspectRatio: Float, baseRadius: Float): Float {
    val rho = aspectRatio.coerceAtLeast(1f)
    return minOf(baseRadius * 0.08f, maxOf(0f, (rho - 1f) * baseRadius * 0.035f))
}

internal data class DragMotionState(
    val stretch: Float,
    val squash: Float,
    val rotationDeg: Float,
    val iconTranslationX: Float,
    val iconTranslationY: Float,
)

/**
 * 悬浮球长按拖拽时的速度感应果冻形变计算。
 *
 * @param speedPxPerSec 当前平滑移动速度（像素/秒）
 * @param dirX 运动方向单位向量 X
 * @param dirY 运动方向单位向量 Y
 * @param baseScale 悬浮球按住浮起时的基础放大系数（默认 1.16f）
 * @param maxExtraStretch 运动时的最大额外拉伸比（默认 0.22f）
 * @param maxSquash 运动时的垂直轴最大保体积压缩比（默认 0.18f）
 * @param maxParallaxPx 图标最大视差惯性滞后距离（默认 14f 像素）
 */
internal fun computeDragMotionState(
    speedPxPerSec: Float,
    dirX: Float,
    dirY: Float,
    baseScale: Float = 1.16f,
    refSpeedPxPerSec: Float = 1200f,
    maxExtraStretch: Float = 0.22f,
    maxSquash: Float = 0.18f,
    maxParallaxPx: Float = 14f,
): DragMotionState {
    if (speedPxPerSec < 10f || refSpeedPxPerSec <= 0f) {
        return DragMotionState(
            stretch = baseScale,
            squash = baseScale,
            rotationDeg = 0f,
            iconTranslationX = 0f,
            iconTranslationY = 0f,
        )
    }

    val normalized = (speedPxPerSec / refSpeedPxPerSec).coerceIn(0f, 3f)
    val tension = normalized / (1f + 0.6f * normalized)

    val stretch = baseScale * (1f + maxExtraStretch * tension)
    val squash = baseScale * (1f / (1f + maxSquash * tension))

    val angleDeg = Math.toDegrees(kotlin.math.atan2(dirY.toDouble(), dirX.toDouble())).toFloat()

    // 惯性视差：内核图标沿反方向产生滞后漂浮感（Lag behind motion）
    val parallaxDist = maxParallaxPx * tension
    val iconTx = -dirX * parallaxDist
    val iconTy = -dirY * parallaxDist

    return DragMotionState(
        stretch = stretch,
        squash = squash,
        rotationDeg = angleDeg,
        iconTranslationX = iconTx,
        iconTranslationY = iconTy,
    )
}

/** 角度平滑插值（处理 0° 与 360° 环绕过渡）。 */
internal fun lerpAngleDeg(from: Float, to: Float, factor: Float): Float {
    var diff = (to - from) % 360f
    if (diff > 180f) diff -= 360f
    if (diff < -180f) diff += 360f
    return (from + diff * factor.coerceIn(0f, 1f)) % 360f
}

/**
 * 解析光圈颜色：0 表示跟随主题默认色（深色模式 0xFFD97757 珊瑚陶土，浅色模式 0xFFC96442 暖陶土）；
 * [COLOR_DYNAMIC] 表示跟随系统壁纸动态强调色 [dynamicAccent]（不可用时回退至 [fallbackAccent] 或主题默认色）。
 * 若配置了界面强调色 [fallbackAccent]，0 时默认跟随界面强调色。
 */
internal fun resolveTouchRingColor(
    customColor: Int,
    isDark: Boolean,
    fallbackAccent: Int = 0,
    dynamicAccent: Int = 0,
): Int {
    fun ensureOpaque(c: Int): Int = if ((c ushr 24) == 0) (c or 0xFF000000.toInt()) else c
    if (customColor == COLOR_DYNAMIC) {
        if (dynamicAccent != 0 && dynamicAccent != COLOR_DYNAMIC) return ensureOpaque(dynamicAccent)
        if (fallbackAccent != 0 && fallbackAccent != COLOR_DYNAMIC) return ensureOpaque(fallbackAccent)
        return if (isDark) 0xFFD97757.toInt() else 0xFFC96442.toInt()
    }
    if (customColor != 0) return customColor
    if (fallbackAccent != 0 && fallbackAccent != COLOR_DYNAMIC) {
        return ensureOpaque(fallbackAccent)
    }
    return if (isDark) 0xFFD97757.toInt() else 0xFFC96442.toInt()
}

/**
 * 解析悬浮球主色：
 * - 0 表示跟随当前主题/界面强调色 [themeAccent]；
 * - [COLOR_DYNAMIC] 表示跟随系统壁纸动态强调色 [dynamicAccent]（杜绝把哨兵值 -2 当作白色 #FFFFFE 渲染）；
 * - 其余值为用户指定的自定义颜色。
 */
internal fun resolveFloatingBallColor(
    customColor: Int,
    isDark: Boolean,
    themeAccent: Int,
    dynamicAccent: Int = 0,
): Int {
    fun ensureOpaque(c: Int): Int = if ((c ushr 24) == 0) (c or 0xFF000000.toInt()) else c
    return when (customColor) {
        0 -> if (themeAccent != 0 && themeAccent != COLOR_DYNAMIC) {
            ensureOpaque(themeAccent)
        } else {
            if (isDark) 0xFFD97757.toInt() else 0xFFC96442.toInt()
        }
        COLOR_DYNAMIC -> when {
            dynamicAccent != 0 && dynamicAccent != COLOR_DYNAMIC -> ensureOpaque(dynamicAccent)
            themeAccent != 0 && themeAccent != COLOR_DYNAMIC -> ensureOpaque(themeAccent)
            else -> if (isDark) 0xFFD97757.toInt() else 0xFFC96442.toInt()
        }
        else -> ensureOpaque(customColor)
    }
}

/** 哨兵值：表示跟随系统壁纸 Material You Monet 动态色彩提取。 */
internal const val COLOR_DYNAMIC = -2

/**
 * 解析设置界面强调色（按钮与滑动条）：0 表示跟随主题默认色（深色模式 0xFFD97757 珊瑚陶土，浅色模式 0xFFC96442 暖陶土）；COLOR_DYNAMIC 表示动态取色（无上下文时回退为默认色）。
 */
internal fun resolveUiAccentColor(customColor: Int, isDark: Boolean): Int {
    return when (customColor) {
        0, COLOR_DYNAMIC -> if (isDark) 0xFFD97757.toInt() else 0xFFC96442.toInt()
        else -> if ((customColor ushr 24) == 0) (customColor or 0xFF000000.toInt()) else customColor
    }
}

/**
 * 根据强调色解析前景文字/图标高对比度颜色（象牙白或暖黑）。
 */
internal fun resolveOnAccentColor(accentColor: Int): Int {
    return if (colorLuminance(accentColor) > 0.55f) 0xFF141413.toInt() else 0xFFFAF9F5.toInt()
}

/**
 * 根据强调色解析半透明柔和色与柔和强调描边色（用于开关轨道、选框高亮背景等）。
 */
internal fun resolveUiAccentSoftColors(accentColor: Int, isDark: Boolean): Pair<Int, Int> {
    val rgb = accentColor and 0x00FFFFFF
    val softAlpha = if (isDark) 0x33 else 0x1F
    val strongAlpha = if (isDark) 0x80 else 0x66
    return Pair((softAlpha shl 24) or rgb, (strongAlpha shl 24) or rgb)
}

/**
 * 解析悬浮球静止与交互状态下的不透明度，始终保持用户设定的透明度（20%–100%），
 * 杜绝在触摸、长按或拖拽时突然跳变至 100% 满透明度导致画面刺眼变亮。
 */
internal fun resolveBallRestingAlpha(opacityPercent: Int): Float =
    opacityPercent.coerceIn(20, 100) / 100f

internal const val BUTTON_CUSTOMIZE_HOLD_MIN_MS = 300
internal const val BUTTON_CUSTOMIZE_HOLD_MAX_MS = 3000
internal const val BUTTON_CUSTOMIZE_HOLD_DEFAULT_MS = 1000

/**
 * 解析长按触控板按钮自定义动作的判定时长，范围 300–3000 ms（最长 3 秒），默认 1000 ms。
 */
internal fun resolveButtonCustomizeHoldMs(configuredMs: Int): Int =
    configuredMs.coerceIn(BUTTON_CUSTOMIZE_HOLD_MIN_MS, BUTTON_CUSTOMIZE_HOLD_MAX_MS)

internal data class TouchpadPalette(
    val buttonBg: Int,
    val buttonStroke: Int,
    val buttonText: Int,
    val padBg: Int,
    val padStroke: Int,
    val ripple: Int,
    val handleBg: Int = buttonBg,
    val handleStroke: Int = buttonStroke,
    val handleText: Int = buttonText,
    val padTint: Int = buttonBg,
    val buttonTint: Int = buttonBg,
    val handleTint: Int = handleBg,
)

internal fun colorLuminance(color: Int): Float {
    fun toLinear(c: Int): Float {
        val s = c / 255f
        return if (s <= 0.04045f) s / 12.92f else Math.pow((s + 0.055) / 1.055, 2.4).toFloat()
    }
    val r = toLinear((color ushr 16) and 0xFF)
    val g = toLinear((color ushr 8) and 0xFF)
    val b = toLinear(color and 0xFF)
    return 0.2126f * r + 0.7152f * g + 0.0722f * b
}

internal fun lightenColor(color: Int, amount: Float): Int {
    val a = (color ushr 24) and 0xFF
    val r = (color ushr 16) and 0xFF
    val g = (color ushr 8) and 0xFF
    val b = color and 0xFF
    fun ch(c: Int) = (c + (255 - c) * amount).roundToInt().coerceIn(0, 255)
    return (a shl 24) or (ch(r) shl 16) or (ch(g) shl 8) or ch(b)
}

internal fun darkenColor(color: Int, amount: Float): Int {
    val a = (color ushr 24) and 0xFF
    val r = (color ushr 16) and 0xFF
    val g = (color ushr 8) and 0xFF
    val b = color and 0xFF
    fun ch(c: Int) = (c * (1f - amount)).roundToInt().coerceIn(0, 255)
    return (a shl 24) or (ch(r) shl 16) or (ch(g) shl 8) or ch(b)
}

/**
 * 解析触控板调色板。
 * 0 表示跟随主题默认配色（暗色采用 M3 暗灰与象牙白字，浅色采用暖灰与暗黑字）。
 * 非 0 则根据自定义颜色自动计算板面凹陷底色、按钮浮起背景、高对比度图标前景及水波纹效果。
 */
internal fun resolveTouchpadPalette(customColor: Int, isDark: Boolean = true): TouchpadPalette {
    if (customColor == 0) {
        return if (isDark) {
            TouchpadPalette(
                buttonBg = 0xFF3A3936.toInt(),
                buttonStroke = 0x33FAF9F5,
                buttonText = 0xFFFAF9F5.toInt(),
                padBg = 0xFF2A2A28.toInt(),
                padStroke = 0x26FAF9F5,
                ripple = 0x33FAF9F5,
            )
        } else {
            TouchpadPalette(
                buttonBg = 0xFFF5F4ED.toInt(),
                buttonStroke = 0x40141413,
                buttonText = 0xFF141413.toInt(),
                padBg = 0xFFE8E6DC.toInt(),
                padStroke = 0x40141413,
                ripple = 0x26141413,
            )
        }
    }

    val opaqueColor = if ((customColor ushr 24) == 0) (customColor or 0xFF000000.toInt()) else customColor
    val isLight = colorLuminance(opaqueColor) > 0.55f
    return if (isLight) {
        TouchpadPalette(
            buttonBg = opaqueColor,
            buttonStroke = 0x33141413,
            buttonText = 0xFF141413.toInt(),
            padBg = darkenColor(opaqueColor, 0.06f),
            padStroke = 0x26141413,
            ripple = 0x26141413,
        )
    } else {
        TouchpadPalette(
            buttonBg = lightenColor(opaqueColor, 0.12f),
            buttonStroke = 0x33FAF9F5,
            buttonText = 0xFFFAF9F5.toInt(),
            padBg = opaqueColor,
            padStroke = 0x26FAF9F5,
            ripple = 0x33FAF9F5,
        )
    }
}

/**
 * 根据原始触摸屏幕绝对坐标 [rawX], [rawY]，以及触控板底座在屏幕上的绝对位置与尺寸，
 * 计算无透视畸变、无反馈回路的归一化按压坐标 [-1f, 1f]。
 */
internal fun resolvePadNormalizedCoords(
    rawX: Float,
    rawY: Float,
    panelX: Int,
    panelY: Int,
    padRectX: Int,
    padRectY: Int,
    padRectW: Int,
    padRectH: Int,
): Pair<Float, Float> {
    val centerX = panelX + padRectX + padRectW / 2f
    val centerY = panelY + padRectY + padRectH / 2f
    val halfW = (padRectW / 2f).coerceAtLeast(1f)
    val halfH = (padRectH / 2f).coerceAtLeast(1f)
    val normX = ((rawX - centerX) / halfW).coerceIn(-1f, 1f)
    val normY = ((rawY - centerY) / halfH).coerceIn(-1f, 1f)
    return Pair(normX, normY)
}

/** 根据横竖屏朝向生成独立的偏好设置存储键名 */
internal fun floatingBallPrefKey(isLandscape: Boolean, isY: Boolean): String {
    val suffix = if (isLandscape) "landscape" else "portrait"
    val axis = if (isY) "Y" else "X"
    return "ball${axis}_$suffix"
}

internal fun panelPrefKey(isLandscape: Boolean, isY: Boolean): String {
    val suffix = if (isLandscape) "landscape" else "portrait"
    val axis = if (isY) "Y" else "X"
    return "pad${axis}_$suffix"
}

/**
 * 光圈动态模糊参数：
 * 展开与缩放过程中计算动态模糊、径向拖尾与边缘羽化参数。
 */
internal data class TouchRingMotionBlur(
    val speed: Float,            // 0f (静止) .. 1f (极速)
    val blurRadius: Float,       // 动态模糊羽化半径 (px)
    val trailLag: Float,         // 径向拖影位移量 (px)，展开时向内落后，收缩时向外落后
    val blurStrokeWidth: Float,  // 模糊环描边宽度 (px)
    val blurAlpha: Float,        // 模糊层不透明度 0f .. 1f
    val isExpanding: Boolean,    // true: 正在展开, false: 正在收缩
)

internal fun calculateTouchRingMotionBlur(
    isExpanding: Boolean,
    isCollapsing: Boolean,
    progress: Float,
    collapseFromProgress: Float = 1f,
    baseAlpha: Float = 1f,
    maxRadius: Float = 0f,
    strokeWidthPx: Float = 0f,
    density: Float = 1f,
): TouchRingMotionBlur {
    if (!isExpanding && !isCollapsing) {
        return TouchRingMotionBlur(
            speed = 0f,
            blurRadius = 0f,
            trailLag = 0f,
            blurStrokeWidth = 0f,
            blurAlpha = 0f,
            isExpanding = false,
        )
    }

    val safeProgress = progress.coerceIn(0f, 1f)
    val speed = if (isExpanding) {
        (1f - safeProgress).pow(0.7f).coerceIn(0f, 1f)
    } else {
        val safeCollapseFrom = collapseFromProgress.coerceIn(0.01f, 1f)
        val shrink = (1f - safeProgress / safeCollapseFrom).coerceIn(0f, 1f)
        (1f - shrink).pow(0.7f).coerceIn(0f, 1f)
    }

    if (speed <= 0.02f) {
        return TouchRingMotionBlur(
            speed = 0f,
            blurRadius = 0f,
            trailLag = 0f,
            blurStrokeWidth = 0f,
            blurAlpha = 0f,
            isExpanding = isExpanding,
        )
    }

    val safeDensity = density.coerceAtLeast(1f)
    // 动态模糊半径：随动速放大，最高可达 ~1.5 倍描边加 2dp 弥散羽化
    val maxBlurRadius = strokeWidthPx * 1.5f + 2f * safeDensity
    val blurRadius = maxBlurRadius * speed

    // 径向拖影位移：展开时向内落后，收缩时向外落后
    val maxTrailLag = strokeWidthPx * 0.8f + maxRadius * 0.12f
    val trailLag = maxTrailLag * speed

    // 模糊描边宽度覆盖径向运动轨迹
    val blurStrokeWidth = strokeWidthPx + trailLag * 1.2f

    // 模糊层透明度随动速动态渐变
    val blurAlpha = (baseAlpha * speed * 0.72f).coerceIn(0f, 1f)

    return TouchRingMotionBlur(
        speed = speed,
        blurRadius = blurRadius,
        trailLag = trailLag,
        blurStrokeWidth = blurStrokeWidth,
        blurAlpha = blurAlpha,
        isExpanding = isExpanding,
    )
}

internal const val SPARK_FILLED_MAX_LIFE = 16f
internal const val SPARK_RING_MAX_LIFE = 23f
internal const val SPARK_ARC_LEN_STOP_ADD = 0.1f
internal const val SPARK_ARC_LEN_START_DIM = 0.4f

/**
 * 计算光弧尾色：将强调色与纯白按 1:2 混合，还原 BASpark / Blue Archive 风格的清透高光感。
 */
internal fun computeSparkRingEndColor(accentColor: Int): Int {
    val r = (((accentColor ushr 16) and 0xFF) + 510) / 3
    val g = (((accentColor ushr 8) and 0xFF) + 510) / 3
    val b = ((accentColor and 0xFF) + 510) / 3
    return (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
}

/**
 * 计算光弧在生命周期 [ringProgress] (0..1) 处的颜色：
 * 从极浅高光白 (250, 252, 252) 平滑过渡至强调色柔光尾色。
 */
internal fun computeSparkRingColorAt(accentColor: Int, ringProgress: Float): Int {
    val t = (1.2f * ringProgress).coerceIn(0f, 1f)
    val end = computeSparkRingEndColor(accentColor)
    val er = (end ushr 16) and 0xFF
    val eg = (end ushr 8) and 0xFF
    val eb = end and 0xFF
    val r = (250f * (1f - t) + er * t).roundToInt().coerceIn(0, 255)
    val g = (252f * (1f - t) + eg * t).roundToInt().coerceIn(0, 255)
    val b = (252f * (1f - t) + eb * t).roundToInt().coerceIn(0, 255)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

/**
 * 计算中心扩散实心圆半径：三次缓出 (1 - (1 - p)^3)。
 */
internal fun computeSparkFilledCircleRadius(maxRadius: Float, waveProgress: Float): Float {
    val rMax = maxRadius.coerceAtLeast(0f)
    val p = waveProgress.coerceIn(0f, 1f)
    val inv = 1f - p
    val ease = 1f - inv * inv * inv
    return rMax * ease
}

/**
 * 计算光弧分段粗细权重：两端尖细 (0)、中段饱满 (1) 的梯形轮廓。
 */
internal fun computeSparkArcTaperWeight(t: Float): Float {
    val clamped = t.coerceIn(0f, 1f)
    return (2f - kotlin.math.abs(4f * (clamped - 0.5f))).coerceIn(0f, 1f)
}

internal data class SparkArcSpan(
    val startRad: Float,
    val sweepRad: Float,
)

/**
 * 计算光弧三段式弧长演变：
 * - [0, 0.1]：从前端快速拉长至满弧长；
 * - (0.1, 0.4]：保持满弧长旋转扫过；
 * - (0.4, 1.0]：从尾部平滑收束至 0。
 */
internal fun computeSparkArcSpan(
    baseRad: Float,
    segLenRad: Float,
    ringProgress: Float,
): SparkArcSpan {
    val p = ringProgress.coerceIn(0f, 1f)
    val full = segLenRad.coerceAtLeast(0f)
    return when {
        p <= SPARK_ARC_LEN_STOP_ADD -> {
            val len = full * (p / SPARK_ARC_LEN_STOP_ADD)
            val end = baseRad + full
            SparkArcSpan(startRad = end - len, sweepRad = len)
        }
        p <= SPARK_ARC_LEN_START_DIM -> {
            SparkArcSpan(startRad = baseRad, sweepRad = full)
        }
        else -> {
            val len = full * (1f - (p - SPARK_ARC_LEN_START_DIM) / (1f - SPARK_ARC_LEN_START_DIM))
            SparkArcSpan(startRad = baseRad, sweepRad = len.coerceAtLeast(0f))
        }
    }
}

/**
 * 光弧生命周期末段的线宽衰减系数（0.8 之后平滑略微收细）。
 */
internal fun computeSparkArcWidthMul(ringProgress: Float): Float {
    val p = ringProgress.coerceIn(0f, 1f)
    return (-0.8f * (p - 0.8f) + 1f).coerceIn(0f, 1f)
}

/**
 * 光弧生命周期不透明度：保持前期高对比通透感，并在最后 12% 平滑淡出至 0 避免残点跳变。
 */
internal fun computeSparkArcAlpha(ringProgress: Float): Float {
    val p = ringProgress.coerceIn(0f, 1f)
    val base = (1.1f - 0.3f * p).coerceIn(0f, 1f)
    if (p <= 0.88f) return base
    val tail = ((1f - p) / 0.12f).coerceIn(0f, 1f)
    return base * tail
}

/**
 * 计算足以容纳旋转光弧外扩光晕与四散三角火花的悬浮窗安全边长（px），确保任何屏幕密度下均不裁切。
 */
internal fun computeSparkWindowSizePx(
    maxRadius: Float,
    strokeWidthPx: Float,
    density: Float,
): Int {
    val r = maxRadius.coerceAtLeast(1f)
    val sw = strokeWidthPx.coerceAtLeast(1f)
    val d = density.coerceAtLeast(1f)
    // 三角粒子最大飞行半径约 1.68 * maxRadius，加上粒子半尺寸 (0.27 * maxRadius) 与外发光描边，半窗预留 2.25 * r + 2 * sw + 4dp
    val halfSize = kotlin.math.ceil(r * 2.25f + sw * 2f + 4f * d).toInt()
    return (halfSize * 2).coerceAtLeast(16)
}

/**
 * 计算 BASpark 中心圆与光弧的径向动态模糊强度（基于三次缓出导数 (1 - p)^2）：
 * 初段极速膨胀时为 1.0，随减速平滑衰减至 0（静止/尾段保持锐利）。
 */
internal fun computeSparkRadialBlurFactor(waveProgress: Float): Float {
    val p = waveProgress.coerceIn(0f, 1f)
    val inv = 1f - p
    val speed = inv * inv
    return if (speed <= 0.02f) 0f else speed
}

/**
 * 计算三角火花粒子的方向性速度动态模糊强度：
 * 当瞬时飞行速度低于参考速度的 12% 时返回 0（完全锐利），高速爆裂初段平滑升至 1.0。
 */
internal fun computeSparkParticleBlurStrength(
    speedPxPerFrame: Float,
    refSpeedPxPerFrame: Float,
): Float {
    if (refSpeedPxPerFrame <= 0f || speedPxPerFrame <= 0f) return 0f
    val norm = (speedPxPerFrame / refSpeedPxPerFrame).coerceIn(0f, 1.35f)
    if (norm <= 0.12f) return 0f
    return ((norm - 0.12f) / 0.88f).coerceIn(0f, 1f)
}


/**
 * 计算背景图片在容器中按 Center-Crop 配合焦点百分比对齐时的平移偏移量。
 * @param containerSize 容器大小 (例如 width 或 height)
 * @param scaledImageSize 缩放后的图片大小 (例如 destW 或 destH)
 * @param focusPercent 焦点百分比 (0 ~ 100)，0 为左/顶对齐，50 为居中，100 为右/底对齐
 */
internal fun calculateCropOffset(
    containerSize: Float,
    scaledImageSize: Float,
    focusPercent: Int,
): Float {
    val clampedFocus = (focusPercent.coerceIn(0, 100)) / 100f
    return (containerSize - scaledImageSize) * clampedFocus
}

/**
 * 根据面板不透明度百分比计算 Apple 液态玻璃混合系数（0 = 纯 Material You，1 = 纯液态玻璃）。
 * - 80%–100%（偏实心）：纯 Material You 材质（0f）
 * - 20%–60%（半透明/高透光）：纯 Apple 液态玻璃材质（1f）
 * - 60%–80%：Smoothstep 三次 Hermite 平滑过渡
 */
internal fun computeLiquidGlassFactor(opacityPercent: Int): Float {
    val clamped = opacityPercent.coerceIn(20, 100)
    if (clamped >= 80) return 0f
    if (clamped <= 60) return 1f
    val t = (80f - clamped) / 20f
    return t * t * (3f - 2f * t)
}

/**
 * 计算外轮廓高光描边的主 Alpha 值（0..255）。
 * 在 Material You 模式下随不透明度柔和缩放；在液态玻璃模式下，
 * 边缘的菲涅尔镜面反光保持克制通透（76..124 之间），在低不透明度下仍清晰勾勒轮廓且不刺眼。
 */
internal fun computeGlassRimAlpha(opacityPercent: Int, glassFactor: Float): Int {
    val clamped = opacityPercent.coerceIn(20, 100)
    val gf = glassFactor.coerceIn(0f, 1f)
    val materialRim = 72f * (clamped / 100f)
    val glassRim = 76f + ((clamped - 20) / 80f) * 48f
    return (materialRim + (glassRim - materialRim) * gf).roundToInt().coerceIn(0, 255)
}

/**
 * 计算液态玻璃内部高光（焦散光斑、表面张力内弧）随不透明度的缩放系数（0.45f..1.0f）。
 * 在低不透明度下进一步收敛高光与反光强度，消除发白雾感与厚重亮边。
 */
internal fun computeGlassHighlightScale(opacityPercent: Int): Float {
    val clamped = opacityPercent.coerceIn(20, 100)
    return 0.45f + ((clamped - 20) / 80f) * 0.55f
}

/** 按压 3D 倾斜时的液态玻璃高光流动偏移与亮度增益。 */
internal data class SpecularShift(val shiftXRatio: Float, val shiftYRatio: Float, val boost: Float)

internal fun computeSpecularShift(normX: Float, normY: Float, maxRatio: Float = 0.28f): SpecularShift {
    val cx = normX.coerceIn(-1f, 1f)
    val cy = normY.coerceIn(-1f, 1f)
    val shiftX = if (cx == 0f) 0f else -cx * maxRatio
    val shiftY = if (cy == 0f) 0f else -cy * maxRatio
    val boost = (kotlin.math.hypot(cx, cy).coerceIn(0f, 1.4f) / 1.4f) * 0.08f
    return SpecularShift(shiftXRatio = shiftX, shiftYRatio = shiftY, boost = boost)
}

/** 替换 ARGB 颜色的 Alpha 通道（纯位运算，兼容本地 JVM 单元测试）。 */
internal fun replaceAlpha(color: Int, alpha: Int): Int {
    val a = alpha.coerceIn(0, 255)
    return (color and 0x00FFFFFF) or (a shl 24)
}

/** 在两个 ARGB 颜色之间进行四通道线性插值（纯位运算，兼容本地 JVM 单元测试）。 */
internal fun lerpArgb(colorA: Int, colorB: Int, fraction: Float): Int {
    val f = fraction.coerceIn(0f, 1f)
    val aA = (colorA ushr 24) and 0xFF
    val rA = (colorA ushr 16) and 0xFF
    val gA = (colorA ushr 8) and 0xFF
    val bA = colorA and 0xFF

    val aB = (colorB ushr 24) and 0xFF
    val rB = (colorB ushr 16) and 0xFF
    val gB = (colorB ushr 8) and 0xFF
    val bB = colorB and 0xFF

    val a = (aA + (aB - aA) * f).roundToInt().coerceIn(0, 255)
    val r = (rA + (rB - rA) * f).roundToInt().coerceIn(0, 255)
    val g = (gA + (gB - gA) * f).roundToInt().coerceIn(0, 255)
    val b = (bA + (bB - bA) * f).roundToInt().coerceIn(0, 255)
    return (a shl 24) or (r shl 16) or (g shl 8) or b
}

// ───────────────────────── 触控板面板拖动整体形变物理模型 ─────────────────────────

/** 面板拖动形变目标矢量（单位圆内，hypot(x, y) <= 1f）。 */
internal data class PanelDragTarget(val x: Float, val y: Float)

/**
 * 将面板拖动瞬时速度（像素/秒）平滑饱和映射到单位圆内的形变目标矢量。
 * - 低于 [deadzoneDpPerSec] 忽略微颤，避免静止抖动；
 * - 常规拖动速度（~420 dp/s）即可呈现清晰饱满的方向形变；
 * - 高速甩动平滑渐进饱和至 1.0，避免过度失真。
 */
internal fun computePanelDragTarget(
    vxPxPerSec: Float,
    vyPxPerSec: Float,
    density: Float,
    deadzoneDpPerSec: Float = 25f,
    refSpeedDpPerSec: Float = 420f,
): PanelDragTarget {
    val safeDensity = density.coerceAtLeast(1f)
    val speed = kotlin.math.hypot(vxPxPerSec, vyPxPerSec)
    val deadzone = deadzoneDpPerSec * safeDensity
    val refSpeed = (refSpeedDpPerSec * safeDensity).coerceAtLeast(1f)
    if (speed <= deadzone) return PanelDragTarget(0f, 0f)

    val effectiveSpeed = speed - deadzone
    val normalized = (effectiveSpeed / refSpeed).coerceIn(0f, 4f)
    val tension = (normalized / (1f + 0.55f * normalized)).coerceIn(0f, 1f)
    val invSpeed = 1f / speed
    return PanelDragTarget(
        x = vxPxPerSec * invSpeed * tension,
        y = vyPxPerSec * invSpeed * tension,
    )
}

/**
 * 计算移动把手中心点相对整个面板中心的归一化锚点坐标 [-1f, 1f]²。
 * 用于根据抓握位置产生物理真实的惯性摆动（力矩 torque = anchor × motion）。
 */
internal fun computePanelHandleAnchor(
    handleLeft: Float,
    handleTop: Float,
    handleWidth: Float,
    handleHeight: Float,
    panelWidth: Float,
    panelHeight: Float,
): Pair<Float, Float> {
    if (panelWidth <= 0f || panelHeight <= 0f) return 0f to 0f
    val halfW = (panelWidth / 2f).coerceAtLeast(1f)
    val halfH = (panelHeight / 2f).coerceAtLeast(1f)
    val hcx = handleLeft + handleWidth / 2f
    val hcy = handleTop + handleHeight / 2f
    val ax = ((hcx - halfW) / halfW).coerceIn(-1f, 1f)
    val ay = ((hcy - halfH) / halfH).coerceIn(-1f, 1f)
    return ax to ay
}

/**
 * 面板拖动窗口速度跟踪器（24 帧定长环形缓冲区，初始化后零分配）：
 * - 基于 45ms 滑动窗口最小二乘斜率估算真实速度，彻底消除帧间隔/触控采样拍频抖动与停顿后低估；
 * - 自动忽略非单调时间戳，并合并 <1ms 爆发重复采样；
 * - 距末次采样超过 35ms 自动判定停顿归零。
 */
internal class PanelDragVelocityTracker {
    private val times = LongArray(CAPACITY)
    private val xs = FloatArray(CAPACITY)
    private val ys = FloatArray(CAPACITY)
    private var head = 0
    private var count = 0

    fun reset() {
        head = 0
        count = 0
    }

    fun addSample(timeNs: Long, x: Float, y: Float) {
        if (!x.isFinite() || !y.isFinite()) return
        if (count > 0) {
            val lastIdx = (head + count - 1) % CAPACITY
            val dt = timeNs - times[lastIdx]
            if (dt < 0L) return
            if (dt < MIN_SAMPLE_INTERVAL_NS) {
                xs[lastIdx] = x
                ys[lastIdx] = y
                return
            }
        }
        if (count == CAPACITY) {
            head = (head + 1) % CAPACITY
            count--
        }
        val idx = (head + count) % CAPACITY
        times[idx] = timeNs
        xs[idx] = x
        ys[idx] = y
        count++
    }

    fun computeVelocityInto(out: FloatArray, nowNs: Long) {
        if (count < 2) {
            out[0] = 0f
            out[1] = 0f
            return
        }
        val lastOffset = count - 1
        val lastIdx = (head + lastOffset) % CAPACITY
        val lastTime = times[lastIdx]
        if (nowNs - lastTime > STOP_TIMEOUT_NS) {
            out[0] = 0f
            out[1] = 0f
            return
        }

        // 回溯 45ms 窗口内的连续有效样本，遇到 >35ms 停顿断层即截断，防止停顿前样本拉低速度
        var startOffset = lastOffset
        var newerTime = lastTime
        var offset = lastOffset - 1
        while (offset >= 0) {
            val idx = (head + offset) % CAPACITY
            val t = times[idx]
            if (lastTime - t > WINDOW_NS || newerTime - t > STOP_TIMEOUT_NS) {
                break
            }
            startOffset = offset
            newerTime = t
            offset--
        }

        val windowCount = lastOffset - startOffset + 1
        if (windowCount < 2) {
            out[0] = 0f
            out[1] = 0f
            return
        }
        val firstIdx = (head + startOffset) % CAPACITY
        val firstTime = times[firstIdx]
        val spanNs = lastTime - firstTime
        if (spanNs < MIN_DT_NS) {
            out[0] = 0f
            out[1] = 0f
            return
        }

        val firstX = xs[firstIdx]
        val firstY = ys[firstIdx]
        if (windowCount == 2) {
            val dtSec = spanNs / 1_000_000_000.0
            out[0] = ((xs[lastIdx] - firstX) / dtSec).toFloat()
            out[1] = ((ys[lastIdx] - firstY) / dtSec).toFloat()
            return
        }

        var sumT = 0.0
        var sumX = 0.0
        var sumY = 0.0
        for (o in startOffset..lastOffset) {
            val idx = (head + o) % CAPACITY
            sumT += (times[idx] - firstTime) * 1e-9
            sumX += (xs[idx] - firstX).toDouble()
            sumY += (ys[idx] - firstY).toDouble()
        }
        val invN = 1.0 / windowCount
        val meanT = sumT * invN
        val meanX = sumX * invN
        val meanY = sumY * invN

        var denom = 0.0
        var numX = 0.0
        var numY = 0.0
        for (o in startOffset..lastOffset) {
            val idx = (head + o) % CAPACITY
            val dt = (times[idx] - firstTime) * 1e-9 - meanT
            denom += dt * dt
            numX += dt * ((xs[idx] - firstX).toDouble() - meanX)
            numY += dt * ((ys[idx] - firstY).toDouble() - meanY)
        }
        if (denom < 1e-12) {
            out[0] = 0f
            out[1] = 0f
            return
        }
        out[0] = (numX / denom).toFloat()
        out[1] = (numY / denom).toFloat()
    }

    companion object {
        private const val CAPACITY = 24
        private const val MIN_SAMPLE_INTERVAL_NS = 1_000_000L
        private const val WINDOW_NS = 45_000_000L
        private const val STOP_TIMEOUT_NS = 35_000_000L
        private const val MIN_DT_NS = 4_000_000L
    }
}

/** 触控板整体形变的弹簧动力学状态（含独立摆角阻尼通道）。 */
internal data class PanelSpringState(
    val x: Float = 0f,
    val y: Float = 0f,
    val vx: Float = 0f,
    val vy: Float = 0f,
    val grab: Float = 0f,
    val grabVel: Float = 0f,
    val swing: Float = 0f,
    val swingVel: Float = 0f,
) {
    val isSettled: Boolean
        get() = kotlin.math.abs(x) < 0.002f &&
            kotlin.math.abs(y) < 0.002f &&
            kotlin.math.abs(vx) < 0.015f &&
            kotlin.math.abs(vy) < 0.015f &&
            kotlin.math.abs(grab) < 0.002f &&
            kotlin.math.abs(grabVel) < 0.015f &&
            kotlin.math.abs(swing) < 0.002f &&
            kotlin.math.abs(swingVel) < 0.015f
}

/**
 * 半隐式欧拉子步弹簧积分：
 * - 拖动中：高响应欠阻尼弹簧紧跟手指方向与速度，独立钟摆通道呈现惯性滞后与急转甩尾；
 * - 停顿或松手时：欠阻尼弹性弹簧自然回弹，呈现出 Q 弹果冻惯性收尾，绝不僵硬卡顿。
 */
internal fun stepPanelDragSpring(
    state: PanelSpringState,
    targetX: Float,
    targetY: Float,
    targetGrab: Float,
    dtSec: Float,
    isDragging: Boolean,
    targetSwing: Float = 0f,
): PanelSpringState {
    val clampedDt = dtSec.coerceIn(0.001f, 0.040f)
    val subSteps = if (clampedDt > 0.012f) 2 else 1
    val stepDt = clampedDt / subSteps

    val motionOmega = if (isDragging) 22f else 25f
    val motionZeta = if (isDragging) 0.62f else 0.50f
    val motionK = motionOmega * motionOmega
    val motionC = 2f * motionZeta * motionOmega

    val grabOmega = if (isDragging) 28f else 26f
    val grabZeta = if (isDragging) 0.82f else 0.80f
    val grabK = grabOmega * grabOmega
    val grabC = 2f * grabZeta * grabOmega

    val swingOmega = if (isDragging) 17.5f else 21f
    val swingZeta = if (isDragging) 0.52f else 0.48f
    val swingK = swingOmega * swingOmega
    val swingC = 2f * swingZeta * swingOmega

    var x = state.x
    var y = state.y
    var vx = state.vx
    var vy = state.vy
    var grab = state.grab
    var grabVel = state.grabVel
    var swing = state.swing
    var swingVel = state.swingVel

    repeat(subSteps) {
        val ax = motionK * (targetX - x) - motionC * vx
        val ay = motionK * (targetY - y) - motionC * vy
        vx += ax * stepDt
        vy += ay * stepDt
        x += vx * stepDt
        y += vy * stepDt

        val aGrab = grabK * (targetGrab - grab) - grabC * grabVel
        grabVel += aGrab * stepDt
        grab = (grab + grabVel * stepDt).coerceIn(0f, 1.15f)

        val aSwing = swingK * (targetSwing - swing) - swingC * swingVel
        swingVel += aSwing * stepDt
        swing = (swing + swingVel * stepDt).coerceIn(-1.45f, 1.45f)
    }

    // 安全限幅，防止极端输入产生数值发散
    val mag = kotlin.math.hypot(x, y)
    if (mag > 1.35f) {
        val s = 1.35f / mag
        x *= s
        y *= s
    }

    return PanelSpringState(
        x = x,
        y = y,
        vx = vx,
        vy = vy,
        grab = grab,
        grabVel = grabVel,
        swing = swing,
        swingVel = swingVel,
    )
}

/** 使用 3×3 齐次矩阵（Android Matrix 行优先顺序）投影二维点 (x, y)。 */
internal fun projectMatrixPoint(m: FloatArray, x: Float, y: Float): Pair<Float, Float> {
    val w = m[6] * x + m[7] * y + m[8]
    val invW = if (kotlin.math.abs(w) > 1e-6f) 1f / w else 1f
    val px = (m[0] * x + m[1] * y + m[2]) * invW
    val py = (m[3] * x + m[4] * y + m[5]) * invW
    return px to py
}

/** 写入 3×3 单位矩阵。 */
internal fun writeIdentityMatrix(out: FloatArray) {
    out[0] = 1f; out[1] = 0f; out[2] = 0f
    out[3] = 0f; out[4] = 1f; out[5] = 0f
    out[6] = 0f; out[7] = 0f; out[8] = 1f
}

/**
 * 在真实各向同性像素空间构建触控板整体拖动形变的 3×3 齐次矩阵（直接写入 [outMatrix]，热路径零分配）：
 * 1. 各向异性果冻拉伸/挤压 + 抓握微收全部在像素居中空间执行，彻底消除非正方形面板的平行四边形错切；
 * 2. 纯欧氏旋转 R(φ) 配合宽高比转动惯量因子 aspectHarmonic，任意宽高比下零偏斜；
 * 3. 各向同性 3D 透视倾斜（camDist 按像素长边等比缩放）；
 * 4. 把手铆钉（Handle Pinning）：将移动把手像素锚点锁回指尖，仅保留极轻弹性牵引与亚像素平滑残差；
 * 5. 四角精确跨度适配（围绕把手等比缩放）+ 最小位移钳制，在零窗口裁切前提下彻底消除反复缩胀与指尖脱节。
 *
 * @return true 表示存在有效形变，需在 Canvas 上应用；false 表示已处于静止恒等态。
 */
internal fun computePanelDragMatrix(
    outMatrix: FloatArray,
    widthPx: Float,
    heightPx: Float,
    springX: Float,
    springY: Float,
    grabProgress: Float,
    anchorX: Float = 0f,
    anchorY: Float = 0f,
    grabShrink: Float = 0.044f,
    maxStretch: Float = 0.056f,
    maxSquash: Float = 0.058f,
    maxSwingDeg: Float = 3.2f,
    maxTiltDeg: Float = 8.0f,
    cameraDistNorm: Float = 3.8f,
    maxLagNorm: Float = 0.009f,
    safeLimit: Float = 0.9995f,
    swing: Float = Float.NaN,
    subPixelX: Float = 0f,
    subPixelY: Float = 0f,
): Boolean {
    if (widthPx <= 0f || heightPx <= 0f) {
        writeIdentityMatrix(outMatrix)
        return false
    }

    val clampedGrab = grabProgress.coerceIn(0f, 1.15f)
    val mag = kotlin.math.hypot(springX, springY).coerceAtMost(1.35f)
    val resolvedSwing = if (swing.isFinite()) {
        swing.coerceIn(-1.4f, 1.4f)
    } else {
        (anchorX * springY - anchorY * springX).coerceIn(-1.2f, 1.2f)
    }
    val clampedSubX = if (subPixelX.isFinite()) subPixelX.coerceIn(-1f, 1f) else 0f
    val clampedSubY = if (subPixelY.isFinite()) subPixelY.coerceIn(-1f, 1f) else 0f

    if (clampedGrab < 0.001f &&
        mag < 0.001f &&
        kotlin.math.abs(resolvedSwing) < 0.001f &&
        kotlin.math.abs(clampedSubX) < 0.001f &&
        kotlin.math.abs(clampedSubY) < 0.001f
    ) {
        writeIdentityMatrix(outMatrix)
        return false
    }

    // 按当前有效形变能量平滑预留柔和内收余量：回弹越过零点时不再撞击窗口边界导致中途倒缩，归零时无缝回归 1.000
    val aspectHarmonic = (2f * minOf(widthPx, heightPx)) / (widthPx + heightPx)
    val swingRad = Math.toRadians((resolvedSwing * maxSwingDeg * aspectHarmonic).toDouble())
    val safeCam = cameraDistNorm.coerceAtLeast(2.0f)
    val tiltRad = Math.toRadians((maxTiltDeg * mag.coerceAtMost(1.25f)).toDouble())
    val perspFlare = kotlin.math.sin(tiltRad).toFloat() / safeCam
    val rotExpand = (maxOf(widthPx, heightPx) / minOf(widthPx, heightPx).coerceAtLeast(1f)) *
        kotlin.math.abs(kotlin.math.sin(swingRad).toFloat())
    val deformHeadroom = (maxStretch * mag + perspFlare + rotExpand * 0.55f).coerceAtMost(0.11f)
    val baseScale = ((1f - grabShrink * clampedGrab) / (1f + 0.65f * deformHeadroom)).coerceIn(0.80f, 1f)

    // 1. 像素居中空间各向异性果冻拉伸/挤压 M_strain * baseScale
    val s00: Float
    val s01: Float
    val s11: Float
    val dirX: Float
    val dirY: Float
    if (mag > 1e-4f) {
        dirX = springX / mag
        dirY = springY / mag
        val stretch = 1f + maxStretch * mag
        val squash = 1f / (1f + maxSquash * mag)
        s00 = (stretch * dirX * dirX + squash * dirY * dirY) * baseScale
        s11 = (stretch * dirY * dirY + squash * dirX * dirX) * baseScale
        s01 = (stretch - squash) * dirX * dirY * baseScale
    } else {
        dirX = 0f
        dirY = 0f
        s00 = baseScale
        s01 = 0f
        s11 = baseScale
    }

    // 2. 像素居中空间纯欧氏旋转 R(phi) * (M_strain * baseScale)，无任何非均匀坐标错切
    val cosPhi = kotlin.math.cos(swingRad).toFloat()
    val sinPhi = kotlin.math.sin(swingRad).toFloat()

    val a00 = cosPhi * s00 - sinPhi * s01
    val a01 = cosPhi * s01 - sinPhi * s11
    val a10 = sinPhi * s00 + cosPhi * s01
    val a11 = sinPhi * s01 + cosPhi * s11

    // 3. 像素居中空间各向同性 3D 透视倾斜 M_persp * A
    val hw = widthPx * 0.5f
    val hh = heightPx * 0.5f
    val p00: Float
    val p01: Float
    val p10: Float
    val p11: Float
    val p20: Float
    val p21: Float
    if (mag > 1e-4f) {
        val cosAlpha = kotlin.math.cos(tiltRad).toFloat()
        val sinAlpha = kotlin.math.sin(tiltRad).toFloat()
        val camDist = maxOf(maxOf(hw, hh) * safeCam, 1f)
        p00 = cosAlpha * dirX * dirX + dirY * dirY
        p01 = (cosAlpha - 1f) * dirX * dirY
        p10 = p01
        p11 = dirX * dirX + cosAlpha * dirY * dirY
        p20 = -(sinAlpha / camDist) * dirX
        p21 = -(sinAlpha / camDist) * dirY
    } else {
        p00 = 1f; p01 = 0f
        p10 = 0f; p11 = 1f
        p20 = 0f; p21 = 0f
    }

    val b00 = p00 * a00 + p01 * a10
    val b01 = p00 * a01 + p01 * a11
    val b10 = p10 * a00 + p11 * a10
    val b11 = p10 * a01 + p11 * a11
    val b20 = p20 * a00 + p21 * a10
    val b21 = p20 * a01 + p21 * a11

    // 4. 共轭回窗口像素坐标 M = T(hw, hh) * B * T(-hw, -hh)
    var m00 = b00 + hw * b20
    var m01 = b01 + hw * b21
    var m02 = hw - m00 * hw - m01 * hh
    var m10 = b10 + hh * b20
    var m11 = b11 + hh * b21
    var m12 = hh - m10 * hw - m11 * hh
    val m20 = b20
    val m21 = b21
    val m22 = 1f - b20 * hw - b21 * hh

    // 5. 把手铆钉：按住时将移动把手锚点锁回指尖；松手后随 grab 平滑释放回质心自由回弹，避免角落拉扯
    val hx = (anchorX.coerceIn(-1f, 1f) + 1f) * hw
    val hy = (anchorY.coerceIn(-1f, 1f) + 1f) * hh
    val hwDenom = m20 * hx + m21 * hy + m22
    val invHwDenom = if (kotlin.math.abs(hwDenom) > 1e-5f) 1f / hwDenom else 1f
    val mhx = (m00 * hx + m01 * hy + m02) * invHwDenom
    val mhy = (m10 * hx + m11 * hy + m12) * invHwDenom
    val pinWeight = if (clampedGrab > 0f) clampedGrab.toDouble().pow(0.7).toFloat().coerceIn(0f, 1f) else 0f
    val tetherPx = minOf(widthPx, heightPx) * maxLagNorm
    val pinTx = (hx - mhx) * pinWeight - springX * tetherPx + clampedSubX
    val pinTy = (hy - mhy) * pinWeight - springY * tetherPx + clampedSubY

    m00 += pinTx * m20
    m01 += pinTx * m21
    m02 += pinTx * m22
    m10 += pinTy * m20
    m11 += pinTy * m21
    m12 += pinTy * m22

    // 6. 四角精确跨度适配（围绕混合枢轴等比微缩）+ 最小位移钳制入安全框
    val clampedSafeLimit = safeLimit.coerceIn(0.5f, 1f)
    val padX = widthPx * (1f - clampedSafeLimit) * 0.5f
    val padY = heightPx * (1f - clampedSafeLimit) * 0.5f
    val minAllowedX = padX
    val maxAllowedX = widthPx - padX
    val minAllowedY = padY
    val maxAllowedY = heightPx - padY
    val allowW = maxAllowedX - minAllowedX
    val allowH = maxAllowedY - minAllowedY

    var minX = Float.POSITIVE_INFINITY
    var maxX = Float.NEGATIVE_INFINITY
    var minY = Float.POSITIVE_INFINITY
    var maxY = Float.NEGATIVE_INFINITY
    for (c in 0 until 4) {
        val cx = if (c == 0 || c == 3) 0f else widthPx
        val cy = if (c < 2) 0f else heightPx
        val cw = m20 * cx + m21 * cy + m22
        val invW = if (kotlin.math.abs(cw) > 1e-5f) 1f / cw else 1f
        val px = (m00 * cx + m01 * cy + m02) * invW
        val py = (m10 * cx + m11 * cy + m12) * invW
        if (px < minX) minX = px
        if (px > maxX) maxX = px
        if (py < minY) minY = py
        if (py > maxY) maxY = py
    }

    val spanX = maxX - minX
    val spanY = maxY - minY
    var fit = 1f
    if (spanX > allowW && spanX > 1e-4f) {
        fit = minOf(fit, allowW / spanX)
    }
    if (spanY > allowH && spanY > 1e-4f) {
        fit = minOf(fit, allowH / spanY)
    }

    if (fit < 1f) {
        val oneMinusFit = 1f - fit
        val pivX = hw + (hx - hw) * pinWeight
        val pivY = hh + (hy - hh) * pinWeight
        val ox = pivX * oneMinusFit
        val oy = pivY * oneMinusFit
        m00 = fit * m00 + ox * m20
        m01 = fit * m01 + ox * m21
        m02 = fit * m02 + ox * m22
        m10 = fit * m10 + oy * m20
        m11 = fit * m11 + oy * m21
        m12 = fit * m12 + oy * m22

        minX = Float.POSITIVE_INFINITY
        maxX = Float.NEGATIVE_INFINITY
        minY = Float.POSITIVE_INFINITY
        maxY = Float.NEGATIVE_INFINITY
        for (c in 0 until 4) {
            val cx = if (c == 0 || c == 3) 0f else widthPx
            val cy = if (c < 2) 0f else heightPx
            val cw = m20 * cx + m21 * cy + m22
            val invW = if (kotlin.math.abs(cw) > 1e-5f) 1f / cw else 1f
            val px = (m00 * cx + m01 * cy + m02) * invW
            val py = (m10 * cx + m11 * cy + m12) * invW
            if (px < minX) minX = px
            if (px > maxX) maxX = px
            if (py < minY) minY = py
            if (py > maxY) maxY = py
        }
    }

    val shiftX = when {
        minX < minAllowedX && maxX > maxAllowedX -> ((minAllowedX - minX) + (maxAllowedX - maxX)) * 0.5f
        minX < minAllowedX -> minAllowedX - minX
        maxX > maxAllowedX -> maxAllowedX - maxX
        else -> 0f
    }
    val shiftY = when {
        minY < minAllowedY && maxY > maxAllowedY -> ((minAllowedY - minY) + (maxAllowedY - maxY)) * 0.5f
        minY < minAllowedY -> minAllowedY - minY
        maxY > maxAllowedY -> maxAllowedY - maxY
        else -> 0f
    }
    if (shiftX != 0f || shiftY != 0f) {
        m00 += shiftX * m20
        m01 += shiftX * m21
        m02 += shiftX * m22
        m10 += shiftY * m20
        m11 += shiftY * m21
        m12 += shiftY * m22
    }

    outMatrix[0] = m00; outMatrix[1] = m01; outMatrix[2] = m02
    outMatrix[3] = m10; outMatrix[4] = m11; outMatrix[5] = m12
    outMatrix[6] = m20; outMatrix[7] = m21; outMatrix[8] = m22
    return true
}

private fun limitProjectiveStep(
    currentMaxT: Float,
    x0: Float,
    y0: Float,
    w0: Float,
    dx: Float,
    dy: Float,
    dw: Float,
    minX: Float,
    maxX: Float,
    minY: Float,
    maxY: Float,
): Float {
    var maxT = currentMaxT
    if (maxT <= 0f) return 0f
    if (w0 <= 0.25f) {
        if (dw <= 0f) return 0f
    } else if (dw < 0f) {
        maxT = minOf(maxT, (w0 - 0.25f) / -dw)
    }
    val remMinX = x0 - minX * w0
    val slopeMinX = dx - minX * dw
    if (remMinX <= 0f) {
        if (slopeMinX <= 0f) return 0f
    } else if (slopeMinX < 0f) {
        maxT = minOf(maxT, remMinX / -slopeMinX)
    }
    val remMaxX = maxX * w0 - x0
    val slopeMaxX = maxX * dw - dx
    if (remMaxX <= 0f) {
        if (slopeMaxX <= 0f) return 0f
    } else if (slopeMaxX < 0f) {
        maxT = minOf(maxT, remMaxX / -slopeMaxX)
    }
    val remMinY = y0 - minY * w0
    val slopeMinY = dy - minY * dw
    if (remMinY <= 0f) {
        if (slopeMinY <= 0f) return 0f
    } else if (slopeMinY < 0f) {
        maxT = minOf(maxT, remMinY / -slopeMinY)
    }
    val remMaxY = maxY * w0 - y0
    val slopeMaxY = maxY * dw - dy
    if (remMaxY <= 0f) {
        if (slopeMaxY <= 0f) return 0f
    } else if (slopeMaxY < 0f) {
        maxT = minOf(maxT, remMaxY / -slopeMaxY)
    }
    return maxT.coerceAtLeast(0f)
}

/** 计算面板拖动时周围子控件允许的最大磁性视差滞后像素。 */
internal fun resolvePanelMaxChildLagPx(density: Float, spacingPx: Int): Float {
    val safeDensity = density.coerceAtLeast(1f)
    return minOf(4.2f * safeDensity, 1.4f * safeDensity + spacingPx.coerceAtLeast(0) * 0.9f)
}

/**
 * 计算移动把手抓握时的触觉微浮放大倍率（1.0 .. 1.044×），
 * 通过精确齐次投影线性不等式钳制四角，确保经 [deformMatrix] 变换后严格留在 [0.5, panelW-0.5] × [0.5, panelH-0.5]。
 */
internal fun computePanelHandleLiftScale(
    childLeft: Float,
    childTop: Float,
    childWidth: Float,
    childHeight: Float,
    panelW: Float,
    panelH: Float,
    grabProgress: Float,
    deformMatrix: FloatArray,
): Float {
    if (childWidth <= 0f || childHeight <= 0f || panelW <= 1f || panelH <= 1f) return 1f
    val targetDelta = 0.044f * grabProgress.coerceIn(0f, 1.15f)
    if (targetDelta <= 0.0005f) return 1f

    val ccx = childLeft + childWidth * 0.5f
    val ccy = childTop + childHeight * 0.5f
    val chw = childWidth * 0.5f
    val chh = childHeight * 0.5f
    val minX = 0.5f
    val maxX = panelW - 0.5f
    val minY = 0.5f
    val maxY = panelH - 0.5f
    val m0 = deformMatrix[0]; val m1 = deformMatrix[1]; val m2 = deformMatrix[2]
    val m3 = deformMatrix[3]; val m4 = deformMatrix[4]; val m5 = deformMatrix[5]
    val m6 = deformMatrix[6]; val m7 = deformMatrix[7]; val m8 = deformMatrix[8]

    var maxT = targetDelta
    for (c in 0 until 4) {
        val dxLocal = if (c == 0 || c == 3) -chw else chw
        val dyLocal = if (c < 2) -chh else chh
        val xLocal = ccx + dxLocal
        val yLocal = ccy + dyLocal
        val x0 = m0 * xLocal + m1 * yLocal + m2
        val y0 = m3 * xLocal + m4 * yLocal + m5
        val w0 = m6 * xLocal + m7 * yLocal + m8
        val dX = m0 * dxLocal + m1 * dyLocal
        val dY = m3 * dxLocal + m4 * dyLocal
        val dW = m6 * dxLocal + m7 * dyLocal
        maxT = limitProjectiveStep(maxT, x0, y0, w0, dX, dY, dW, minX, maxX, minY, maxY)
        if (maxT <= 0f) return 1f
    }
    return 1f + maxT
}

/**
 * 计算非把手子视图相对移动把手的分层磁性表面张力视差位移（写入 [outOffset]，热路径零分配）：
 * 距把手越远滞后略大，并经精确齐次投影线性系数 t ∈ [0, 1] 钳制，保证四角永不越出窗口安全区。
 */
internal fun computePanelChildParallaxInto(
    outOffset: FloatArray,
    childLeft: Float,
    childTop: Float,
    childWidth: Float,
    childHeight: Float,
    handleCx: Float,
    handleCy: Float,
    panelW: Float,
    panelH: Float,
    springX: Float,
    springY: Float,
    maxLagPx: Float,
    weightFactor: Float,
    deformMatrix: FloatArray,
) {
    if (childWidth <= 0f || childHeight <= 0f || panelW <= 1f || panelH <= 1f ||
        maxLagPx <= 0f || weightFactor <= 0f
    ) {
        outOffset[0] = 0f
        outOffset[1] = 0f
        return
    }
    val ccx = childLeft + childWidth * 0.5f
    val ccy = childTop + childHeight * 0.5f
    val diag = kotlin.math.hypot(panelW, panelH).coerceAtLeast(1f)
    val distNorm = (kotlin.math.hypot(ccx - handleCx, ccy - handleCy) / diag).coerceIn(0f, 1f)
    val rawDx = -springX * maxLagPx * distNorm * weightFactor
    val rawDy = -springY * maxLagPx * distNorm * weightFactor
    if (kotlin.math.abs(rawDx) < 1e-4f && kotlin.math.abs(rawDy) < 1e-4f) {
        outOffset[0] = 0f
        outOffset[1] = 0f
        return
    }

    val minX = 0.5f
    val maxX = panelW - 0.5f
    val minY = 0.5f
    val maxY = panelH - 0.5f
    val m0 = deformMatrix[0]; val m1 = deformMatrix[1]; val m2 = deformMatrix[2]
    val m3 = deformMatrix[3]; val m4 = deformMatrix[4]; val m5 = deformMatrix[5]
    val m6 = deformMatrix[6]; val m7 = deformMatrix[7]; val m8 = deformMatrix[8]
    val dX = m0 * rawDx + m1 * rawDy
    val dY = m3 * rawDx + m4 * rawDy
    val dW = m6 * rawDx + m7 * rawDy

    var maxT = 1f
    val right = childLeft + childWidth
    val bottom = childTop + childHeight
    for (c in 0 until 4) {
        val xLocal = if (c == 0 || c == 3) childLeft else right
        val yLocal = if (c < 2) childTop else bottom
        val x0 = m0 * xLocal + m1 * yLocal + m2
        val y0 = m3 * xLocal + m4 * yLocal + m5
        val w0 = m6 * xLocal + m7 * yLocal + m8
        maxT = limitProjectiveStep(maxT, x0, y0, w0, dX, dY, dW, minX, maxX, minY, maxY)
        if (maxT <= 0f) {
            outOffset[0] = 0f
            outOffset[1] = 0f
            return
        }
    }
    outOffset[0] = rawDx * maxT
    outOffset[1] = rawDy * maxT
}

internal const val PANEL_GLIDE_MIN_SPEED_DP_PER_SEC = 110f
internal const val PANEL_GLIDE_RAMP_SPAN_DP_PER_SEC = 80f
internal const val PANEL_GLIDE_MAX_SPEED_DP_PER_SEC = 1350f
internal const val PANEL_GLIDE_VELOCITY_GAIN = 0.88f
internal const val PANEL_GLIDE_TAU_SEC = 0.052f
internal const val PANEL_GLIDE_STOP_SPEED_DP_PER_SEC = 10f
internal const val PANEL_GLIDE_HIT_LEFT = 1
internal const val PANEL_GLIDE_HIT_RIGHT = 2
internal const val PANEL_GLIDE_HIT_TOP = 4
internal const val PANEL_GLIDE_HIT_BOTTOM = 8

/**
 * 面板抬手惯性滑行初速度解析（零分配）：
 * - 低于 [PANEL_GLIDE_MIN_SPEED_DP_PER_SEC]（慢速精准放置）返回 false 零漂移稳停；
 * - 超出死区后经 C¹ smoothstep 快速过渡至 88% 速度衔接，彻底消除抬手瞬间的突兀急刹钝感；
 * - 配合较短衰减时间常数（52ms）将最大滑行距离控制在 ~70dp 内，兼顾顺滑与可控。
 */
internal fun computePanelReleaseGlideVelocityInto(
    out: FloatArray,
    vxPxPerSec: Float,
    vyPxPerSec: Float,
    density: Float,
): Boolean {
    if (!vxPxPerSec.isFinite() || !vyPxPerSec.isFinite()) {
        out[0] = 0f
        out[1] = 0f
        return false
    }
    val safeDensity = density.coerceAtLeast(1f)
    val speed = kotlin.math.hypot(vxPxPerSec, vyPxPerSec)
    val minSpeed = PANEL_GLIDE_MIN_SPEED_DP_PER_SEC * safeDensity
    if (speed <= minSpeed) {
        out[0] = 0f
        out[1] = 0f
        return false
    }
    val maxSpeed = PANEL_GLIDE_MAX_SPEED_DP_PER_SEC * safeDensity
    val t = ((speed - minSpeed) / (PANEL_GLIDE_RAMP_SPAN_DP_PER_SEC * safeDensity)).coerceIn(0f, 1f)
    val smoothRamp = t * t * (3f - 2f * t)
    val glideSpeed = (speed * PANEL_GLIDE_VELOCITY_GAIN * smoothRamp).coerceAtMost(maxSpeed)
    val invSpeed = 1f / speed
    out[0] = vxPxPerSec * invSpeed * glideSpeed
    out[1] = vyPxPerSec * invSpeed * glideSpeed
    return true
}

/**
 * 解析指数衰减单步推进面板滑行状态 [posAndVel] = [x, y, vx, vy]（帧率无关、零分配）。
 * 撞击屏幕边界时将对应轴速度归零，并返回命中的边界掩码（[PANEL_GLIDE_HIT_LEFT] 等）。
 */
internal fun stepPanelGlideInPlace(
    posAndVel: FloatArray,
    dtSec: Float,
    maxX: Float,
    maxY: Float,
    density: Float,
    tauSec: Float = PANEL_GLIDE_TAU_SEC,
): Int {
    val clampedDt = dtSec.coerceIn(0.001f, 0.040f)
    val safeTau = tauSec.coerceAtLeast(0.005f)
    val decay = kotlin.math.exp((-clampedDt / safeTau).toDouble()).toFloat()
    val distFactor = safeTau * (1f - decay)
    val safeMaxX = maxX.coerceAtLeast(0f)
    val safeMaxY = maxY.coerceAtLeast(0f)

    val vx0 = posAndVel[2]
    val vy0 = posAndVel[3]
    var nx = posAndVel[0] + vx0 * distFactor
    var ny = posAndVel[1] + vy0 * distFactor
    var nvx = vx0 * decay
    var nvy = vy0 * decay
    var hits = 0

    if (nx <= 0f) {
        if (vx0 < 0f) {
            hits = hits or PANEL_GLIDE_HIT_LEFT
            nvx = 0f
        }
        nx = 0f
    } else if (nx >= safeMaxX) {
        if (vx0 > 0f) {
            hits = hits or PANEL_GLIDE_HIT_RIGHT
            nvx = 0f
        }
        nx = safeMaxX
    }

    if (ny <= 0f) {
        if (vy0 < 0f) {
            hits = hits or PANEL_GLIDE_HIT_TOP
            nvy = 0f
        }
        ny = 0f
    } else if (ny >= safeMaxY) {
        if (vy0 > 0f) {
            hits = hits or PANEL_GLIDE_HIT_BOTTOM
            nvy = 0f
        }
        ny = safeMaxY
    }

    val stopSpeed = PANEL_GLIDE_STOP_SPEED_DP_PER_SEC * density.coerceAtLeast(1f)
    if (kotlin.math.hypot(nvx, nvy) < stopSpeed) {
        nvx = 0f
        nvy = 0f
    }

    posAndVel[0] = nx
    posAndVel[1] = ny
    posAndVel[2] = nvx
    posAndVel[3] = nvy
    return hits
}

// ───────────────────────── 兼容性与性能热路径纯逻辑 ─────────────────────────

/**
 * 将注入手势坐标严格钳制在系统有效像素区间 [0, screenSize - 1] 内：
 * Android 10–16 部分机型 InputDispatcher 会静默丢弃 x >= screenWidth 或 y >= screenHeight 的手势。
 */
internal fun clampGestureCoord(value: Float, screenSize: Int): Float {
    val maxCoord = (screenSize - 1).coerceAtLeast(0).toFloat()
    if (!value.isFinite()) return 0f
    return value.coerceIn(0f, maxCoord)
}

/**
 * 过滤与输入法显隐无关的 TYPE_WINDOWS_CHANGED 变更位（API 28+）。
 * 仅对窗口新增、移除、边界改变、层级改变或活跃切换响应，跳过标题/焦点/PiP/子窗口等无关变更。
 * [windowChanges] 为 0（API < 28 或系统未填充细粒度位）时默认放行。
 */
internal const val IME_RELEVANT_WINDOW_CHANGES = 1 or 2 or 8 or 16 or 32 // ADDED | REMOVED | BOUNDS | LAYER | ACTIVE

internal fun shouldReactToWindowsChanged(windowChanges: Int): Boolean =
    windowChanges == 0 || (windowChanges and IME_RELEVANT_WINDOW_CHANGES) != 0

/**
 * 判断 TYPE_INPUT_METHOD 窗口在屏幕上的边界是否为真实可见的输入法面板：
 * 过滤部分 ROM（三星、Gboard 悬浮模式、国产输入法）收起后仍残留的空矩形或极窄导航条占位窗口。
 */
internal fun isEffectiveImeBounds(
    left: Int,
    top: Int,
    right: Int,
    bottom: Int,
    minHeightPx: Int,
): Boolean {
    val w = right - left
    val h = bottom - top
    return w > 0 && h >= minHeightPx.coerceAtLeast(1)
}

/**
 * 解析屏幕逻辑宽高：
 * - Android 11+ (API 30+) [trustWindowMetrics] 为 true，直接信任 maximumWindowMetrics.bounds，
 *   不再按横竖屏配置强行互换宽高，避免折叠屏展开态/近似方形内屏被错误颠倒；
 * - Android 8–10 [trustWindowMetrics] 为 false，保留旧版 getRealMetrics 旋转不同步时的兜底互换。
 */
internal fun resolveScreenBounds(
    metricsWidth: Int,
    metricsHeight: Int,
    isLandscapeConfig: Boolean,
    trustWindowMetrics: Boolean,
): PanelPosition {
    var w = metricsWidth.coerceAtLeast(0)
    var h = metricsHeight.coerceAtLeast(0)
    if (!trustWindowMetrics && w != h) {
        if ((isLandscapeConfig && w < h) || (!isLandscapeConfig && w > h)) {
            val tmp = w
            w = h
            h = tmp
        }
    }
    return PanelPosition(w, h)
}

/**
 * 判断当前是否已处于穿透态（FLAG_NOT_TOUCHABLE 已生效），用于续接手势（continueStroke）
 * 或队列连续穿透点击时跳过重复的 50ms 等待。
 */
internal fun shouldSkipPassThroughDelay(alreadyNonTouchable: Boolean): Boolean = alreadyNonTouchable

/**
 * 3D 倾斜流光变化量化过滤：忽略肉眼不可见的微小浮点抖动，回零时必刷新。
 */
internal fun quantizeTiltChanged(
    prevX: Float,
    prevY: Float,
    prevIntensity: Float,
    newX: Float,
    newY: Float,
    newIntensity: Float,
    threshold: Float = 0.008f,
): Boolean {
    val resettingToZero = newX == 0f && newY == 0f && newIntensity == 0f &&
        (prevX != 0f || prevY != 0f || prevIntensity != 0f)
    if (resettingToZero) return true
    return kotlin.math.abs(newX - prevX) >= threshold ||
        kotlin.math.abs(newY - prevY) >= threshold ||
        kotlin.math.abs(newIntensity - prevIntensity) >= threshold
}

/**
 * 判断面板拖动形变弹簧是否已在当前目标值收敛静止（用于按住移动把手停顿时暂停 Choreographer 空转）。
 */
internal fun isPanelSpringAtRestForTarget(
    state: PanelSpringState,
    targetX: Float,
    targetY: Float,
    targetGrab: Float,
    targetSwing: Float = 0f,
): Boolean =
    kotlin.math.abs(state.x - targetX) < 0.002f &&
        kotlin.math.abs(state.y - targetY) < 0.002f &&
        kotlin.math.abs(state.vx) < 0.015f &&
        kotlin.math.abs(state.vy) < 0.015f &&
        kotlin.math.abs(state.grab - targetGrab) < 0.002f &&
        kotlin.math.abs(state.grabVel) < 0.015f &&
        kotlin.math.abs(state.swing - targetSwing) < 0.002f &&
        kotlin.math.abs(state.swingVel) < 0.015f

/**
 * 将 android.media.ExifInterface 方向枚举映射为顺时针旋转角度（0 / 90 / 180 / 270）。
 */
internal fun resolveExifRotationDegrees(exifOrientation: Int): Int = when (exifOrientation) {
    6 -> 90   // ExifInterface.ORIENTATION_ROTATE_90
    3 -> 180  // ExifInterface.ORIENTATION_ROTATE_180
    8 -> 270  // ExifInterface.ORIENTATION_ROTATE_270
    else -> 0
}

/**
 * 液态玻璃 4-Shader 环境流光重建节流（适配 60/90/120/144/165Hz 多档位刷新率）：
 * - 按下首帧（prevIntensity <= 0.01f）与抬手回零（newIntensity <= 0.01f）永不节流；
 * - 默认阈值 13ms：60Hz 屏（16.67ms）抗 ±3ms 抖动稳跑 60Hz，120Hz 稳 60Hz（2:1），144Hz 稳 72Hz（2:1），
 *   彻底避免 16ms 阈值在 60Hz 屏误掉到 30Hz 或 144Hz 退化到 48Hz 的拍频卡顿；
 * - 仅用于节流高开销液态玻璃环境着色器，光标与主 3D 倾斜仍保持满刷原生刷新率。
 */
internal fun shouldUpdateAmbientGlassShaders(
    nowMs: Long,
    lastUpdateMs: Long,
    prevIntensity: Float,
    newIntensity: Float,
    minIntervalMs: Long = 13L,
): Boolean {
    if (minIntervalMs <= 0L) return true
    val isEdgeTransition = (prevIntensity <= 0.01f && newIntensity > 0.01f) ||
        (newIntensity <= 0.01f && prevIntensity > 0.01f)
    if (isEdgeTransition) return true
    val elapsed = nowMs - lastUpdateMs
    return elapsed < 0L || elapsed >= minIntervalMs
}

/**
 * 刷新率 / 触控采样率无关的指数平滑系数：alpha = 1 - exp(-dtSec / tauSec)。
 * 严格满足数学极限：dtSec <= 0 时返回 0（时间未流逝保持旧值），tauSec <= 0 时返回 1（瞬时跟踪）。
 */
internal fun computeVrrEmaAlpha(dtSec: Float, tauSec: Float): Float {
    if (dtSec <= 0f) return 0f
    if (tauSec <= 0f) return 1f
    return (1.0 - kotlin.math.exp((-dtSec / tauSec).toDouble())).toFloat().coerceIn(0f, 1f)
}

/**
 * 整板拖动形变单步速度采样 dt：覆盖 240Hz 超高刷屏（~4.17ms）到 20Hz 低刷帧（~50ms）。
 */
internal fun resolveDeformSampleDt(sampleGapNs: Long, frameDt: Float): Float =
    if (sampleGapNs in 3_500_000L..55_000_000L) {
        sampleGapNs / 1_000_000_000f
    } else {
        frameDt.coerceIn(0.004f, 0.040f)
    }

/**
 * 整板拖动速度自然衰减的静默判定窗口（ms）：
 * 低刷（如 30Hz，帧间隔 33.3ms）下自动拉宽至 1.6×帧间隔，避免相邻两帧间误衰减。
 */
internal fun resolveDeformDecayDelayMs(frameDt: Float): Long =
    maxOf(32L, (frameDt * 1000f * 1.6f).toLong())

// ───────────────────────── 内存优化与零分配热路径纯逻辑 ─────────────────────────

/** 按 Center-Crop 规则计算出的底图解码尺寸及是否已达分辨率上限。 */
internal data class CropDecodePlan(
    val targetWidth: Int,
    val targetHeight: Int,
    val reachedCeiling: Boolean,
)

/**
 * 按 Center-Crop 最小覆盖规则计算运行期解码目标尺寸（只缩不放，长边不超过 [maxLongEdge]）：
 * - 保证任意长宽比（9:20 竖屏立绘、21:9 宽图等）在目标容器内渲染时均保持 >= 1:1 像素清晰度；
 * - 严格保留原图纵横比以保证焦点偏移（bgFocusX/YPercent）与完整原图 100% 一致；
 * - [CropDecodePlan.reachedCeiling] 指示是否已解至源图 1:1 或触及 [maxLongEdge] 上限，避免后续放大反复无效重解。
 */
internal fun computeCenterCropDecodeSize(
    srcW: Int,
    srcH: Int,
    targetW: Int,
    targetH: Int,
    maxLongEdge: Int = 1200,
): CropDecodePlan {
    if (srcW <= 0 || srcH <= 0) return CropDecodePlan(0, 0, reachedCeiling = true)
    val safeTargetW = targetW.coerceAtLeast(1)
    val safeTargetH = targetH.coerceAtLeast(1)
    val safeMaxLong = maxLongEdge.coerceAtLeast(1)
    val maxSrc = maxOf(srcW, srcH)

    val cropScale = maxOf(safeTargetW.toFloat() / srcW, safeTargetH.toFloat() / srcH)
    val capScale = safeMaxLong.toFloat() / maxSrc
    val limitScale = minOf(capScale, 1f)
    val effectiveScale = minOf(cropScale, limitScale)
    val reachedCeiling = cropScale >= limitScale - 1e-4f

    if (effectiveScale >= 1f) {
        return CropDecodePlan(srcW, srcH, reachedCeiling = true)
    }
    val dw = (srcW * effectiveScale).roundToInt().coerceIn(1, srcW)
    val dh = (srcH * effectiveScale).roundToInt().coerceIn(1, srcH)
    return CropDecodePlan(dw, dh, reachedCeiling = reachedCeiling)
}

/** 判断触控板放大后是否需要对已缓存的自定义底图按需升采样。 */
internal fun shouldUpsampleTouchpadBg(
    padW: Int,
    padH: Int,
    loadedTargetW: Int,
    loadedTargetH: Int,
    reachedCeiling: Boolean,
    thresholdRatio: Float = 1.15f,
): Boolean {
    if (reachedCeiling || padW <= 0 || padH <= 0) return false
    if (loadedTargetW <= 0 || loadedTargetH <= 0) return true
    return padW > loadedTargetW * thresholdRatio || padH > loadedTargetH * thresholdRatio
}

/**
 * 写入单位水平渐变 (0,0)->(1,0) 到倾斜渐变 (raisedX, raisedY)->(sinkX, sinkY) 的保角正交相似矩阵：
 * M = [[dx, -dy, ax], [dy, dx, ay], [0, 0, 1]]，在任意非正方形宽高比 w != h 及退化轴下
 * 与 LinearGradient(raisedX, raisedY, sinkX, sinkY) 100% 代数恒等，零三角函数与堆分配。
 */
internal fun writeTiltGradientMatrix(
    outMatrix: FloatArray,
    widthPx: Float,
    heightPx: Float,
    tiltNormX: Float,
    tiltNormY: Float,
): Boolean {
    if (widthPx <= 0f || heightPx <= 0f) return false
    val dx = widthPx * tiltNormX
    val dy = heightPx * tiltNormY
    if (dx * dx + dy * dy <= 1e-6f) return false
    val ax = (widthPx - dx) * 0.5f
    val ay = (heightPx - dy) * 0.5f
    outMatrix[0] = dx; outMatrix[1] = -dy; outMatrix[2] = ax
    outMatrix[3] = dy; outMatrix[4] = dx; outMatrix[5] = ay
    outMatrix[6] = 0f; outMatrix[7] = 0f; outMatrix[8] = 1f
    return true
}

internal fun clampCoordToScreen(coord: Int, viewSize: Int, screenSize: Int): Int {
    val maxCoord = (screenSize - viewSize.coerceAtLeast(0)).coerceAtLeast(0)
    return coord.coerceIn(0, maxCoord)
}

internal fun cursorViewOriginCoord(cursorCoord: Float, sizePx: Float): Int =
    (cursorCoord - cursorHotspotOffset(sizePx)).roundToInt()

/** 热路径零分配版本：[out][0] = normX, [out][1] = normY。 */
internal fun resolvePadNormalizedCoordsInto(
    out: FloatArray,
    rawX: Float,
    rawY: Float,
    panelX: Int,
    panelY: Int,
    padRectX: Int,
    padRectY: Int,
    padRectW: Int,
    padRectH: Int,
) {
    val centerX = panelX + padRectX + padRectW / 2f
    val centerY = panelY + padRectY + padRectH / 2f
    val halfW = (padRectW / 2f).coerceAtLeast(1f)
    val halfH = (padRectH / 2f).coerceAtLeast(1f)
    out[0] = ((rawX - centerX) / halfW).coerceIn(-1f, 1f)
    out[1] = ((rawY - centerY) / halfH).coerceIn(-1f, 1f)
}

/** 热路径零分配版本：[out][0] = shiftXRatio, [out][1] = shiftYRatio, [out][2] = boost。 */
internal fun computeSpecularShiftInto(
    out: FloatArray,
    normX: Float,
    normY: Float,
    maxRatio: Float = 0.28f,
) {
    val cx = normX.coerceIn(-1f, 1f)
    val cy = normY.coerceIn(-1f, 1f)
    out[0] = if (cx == 0f) 0f else -cx * maxRatio
    out[1] = if (cy == 0f) 0f else -cy * maxRatio
    out[2] = (kotlin.math.hypot(cx, cy).coerceIn(0f, 1.4f) / 1.4f) * 0.08f
}

/** 热路径零分配版本：[out][0] = x, [out][1] = y。 */
internal fun computeDampedSwipeOffsetInto(
    out: FloatArray,
    dx: Float,
    dy: Float,
    maxOffsetPx: Float,
    dampingFactor: Float = 1.5f,
) {
    val dist = kotlin.math.hypot(dx, dy)
    if (dist <= 0.001f || maxOffsetPx <= 0f) {
        out[0] = 0f
        out[1] = 0f
        return
    }
    val scale = maxOffsetPx * (1f - kotlin.math.exp(-dist / (maxOffsetPx * dampingFactor)))
    val ratio = scale / dist
    out[0] = dx * ratio
    out[1] = dy * ratio
}

/** 热路径零分配版本：[out] = [stretch, squash, rotationDeg, iconTranslationX, iconTranslationY]。 */
internal fun computeBallDeformationInto(
    out: FloatArray,
    dx: Float,
    dy: Float,
    maxOffsetPx: Float,
    maxStretch: Float = 0.22f,
    maxSquash: Float = 0.16f,
    parallaxRatio: Float = 0.10f,
) {
    val dist = kotlin.math.hypot(dx, dy)
    if (dist < 0.5f || maxOffsetPx <= 0f) {
        out[0] = 1f; out[1] = 1f; out[2] = 0f; out[3] = 0f; out[4] = 0f
        return
    }
    val angleDeg = Math.toDegrees(kotlin.math.atan2(dy.toDouble(), dx.toDouble())).toFloat()
    val normalized = (dist / maxOffsetPx).coerceIn(0f, 2.5f)
    val tension = normalized / (1f + 0.6f * normalized)
    val stretch = 1f + maxStretch * tension
    val squash = (1f / (1f + maxStretch * tension * 0.9f)).coerceAtLeast(1f - maxSquash)
    val maxParallax = maxOffsetPx * 0.25f
    val currentParallax = (dist * parallaxRatio).coerceAtMost(maxParallax)
    val invDist = 1f / dist
    out[0] = stretch
    out[1] = squash
    out[2] = angleDeg
    out[3] = dx * invDist * currentParallax
    out[4] = dy * invDist * currentParallax
}

/** 热路径零分配版本：[out] = [stretch, squash, rotationDeg, iconTranslationX, iconTranslationY]。 */
internal fun computeDragMotionStateInto(
    out: FloatArray,
    speedPxPerSec: Float,
    dirX: Float,
    dirY: Float,
    baseScale: Float = 1.16f,
    refSpeedPxPerSec: Float = 1200f,
    maxExtraStretch: Float = 0.22f,
    maxSquash: Float = 0.18f,
    maxParallaxPx: Float = 14f,
) {
    if (speedPxPerSec < 10f || refSpeedPxPerSec <= 0f) {
        out[0] = baseScale; out[1] = baseScale; out[2] = 0f; out[3] = 0f; out[4] = 0f
        return
    }
    val normalized = (speedPxPerSec / refSpeedPxPerSec).coerceIn(0f, 3f)
    val tension = normalized / (1f + 0.6f * normalized)
    val stretch = baseScale * (1f + maxExtraStretch * tension)
    val squash = baseScale * (1f / (1f + maxSquash * tension))
    val angleDeg = Math.toDegrees(kotlin.math.atan2(dirY.toDouble(), dirX.toDouble())).toFloat()
    val parallaxDist = maxParallaxPx * tension
    out[0] = stretch
    out[1] = squash
    out[2] = angleDeg
    out[3] = -dirX * parallaxDist
    out[4] = -dirY * parallaxDist
}

/** 热路径零分配版本：[out][0] = targetX, [out][1] = targetY。 */
internal fun computePanelDragTargetInto(
    out: FloatArray,
    vxPxPerSec: Float,
    vyPxPerSec: Float,
    density: Float,
    deadzoneDpPerSec: Float = 25f,
    refSpeedDpPerSec: Float = 420f,
) {
    val safeDensity = density.coerceAtLeast(1f)
    val speed = kotlin.math.hypot(vxPxPerSec, vyPxPerSec)
    val deadzone = deadzoneDpPerSec * safeDensity
    val refSpeed = (refSpeedDpPerSec * safeDensity).coerceAtLeast(1f)
    if (speed <= deadzone) {
        out[0] = 0f
        out[1] = 0f
        return
    }
    val effectiveSpeed = speed - deadzone
    val normalized = (effectiveSpeed / refSpeed).coerceIn(0f, 4f)
    val tension = (normalized / (1f + 0.55f * normalized)).coerceIn(0f, 1f)
    val invSpeed = 1f / speed
    out[0] = vxPxPerSec * invSpeed * tension
    out[1] = vyPxPerSec * invSpeed * tension
}

/** 可原地更新的面板弹簧状态，供 Choreographer 60–240Hz 热路径零分配使用。 */
internal class MutablePanelSpringState(
    var x: Float = 0f,
    var y: Float = 0f,
    var vx: Float = 0f,
    var vy: Float = 0f,
    var grab: Float = 0f,
    var grabVel: Float = 0f,
    var swing: Float = 0f,
    var swingVel: Float = 0f,
) {
    val isSettled: Boolean
        get() = kotlin.math.abs(x) < 0.002f &&
            kotlin.math.abs(y) < 0.002f &&
            kotlin.math.abs(vx) < 0.015f &&
            kotlin.math.abs(vy) < 0.015f &&
            kotlin.math.abs(grab) < 0.002f &&
            kotlin.math.abs(grabVel) < 0.015f &&
            kotlin.math.abs(swing) < 0.002f &&
            kotlin.math.abs(swingVel) < 0.015f

    fun reset() {
        x = 0f; y = 0f; vx = 0f; vy = 0f; grab = 0f; grabVel = 0f; swing = 0f; swingVel = 0f
    }

    fun isAtRestForTarget(
        targetX: Float,
        targetY: Float,
        targetGrab: Float,
        targetSwing: Float = 0f,
    ): Boolean =
        kotlin.math.abs(x - targetX) < 0.002f &&
            kotlin.math.abs(y - targetY) < 0.002f &&
            kotlin.math.abs(vx) < 0.015f &&
            kotlin.math.abs(vy) < 0.015f &&
            kotlin.math.abs(grab - targetGrab) < 0.002f &&
            kotlin.math.abs(grabVel) < 0.015f &&
            kotlin.math.abs(swing - targetSwing) < 0.002f &&
            kotlin.math.abs(swingVel) < 0.015f

    /** 抓握按下的瞬间注入轻快初速度，让抓握微收更有实体压感。 */
    fun applyGrabImpulse() {
        grabVel = maxOf(grabVel, 6.0f)
    }

    /** 惯性滑行撞击屏幕边界时向反方向注入限幅回弹压缩冲量，呈现柔和撞墙缓冲且永不发散。 */
    fun applyWallBumpImpulse(hitAxisX: Float, hitAxisY: Float, speedRatio: Float) {
        val ratio = speedRatio.coerceIn(0f, 1f)
        if (ratio <= 0f) return
        val impulse = 2.4f + 7.6f * ratio
        if (hitAxisX != 0f) {
            val dir = if (hitAxisX > 0f) 1f else -1f
            vx = (vx - dir * impulse).coerceIn(-14f, 14f)
        }
        if (hitAxisY != 0f) {
            val dir = if (hitAxisY > 0f) 1f else -1f
            vy = (vy - dir * impulse).coerceIn(-14f, 14f)
        }
    }
}

/** 与 [stepPanelDragSpring] 公式完全一致的原地步进版本（零对象分配）。 */
internal fun stepPanelDragSpringInPlace(
    state: MutablePanelSpringState,
    targetX: Float,
    targetY: Float,
    targetGrab: Float,
    dtSec: Float,
    isDragging: Boolean,
    targetSwing: Float = 0f,
) {
    val clampedDt = dtSec.coerceIn(0.001f, 0.040f)
    val subSteps = if (clampedDt > 0.012f) 2 else 1
    val stepDt = clampedDt / subSteps

    val motionOmega = if (isDragging) 22f else 25f
    val motionZeta = if (isDragging) 0.62f else 0.50f
    val motionK = motionOmega * motionOmega
    val motionC = 2f * motionZeta * motionOmega

    val grabOmega = if (isDragging) 28f else 26f
    val grabZeta = if (isDragging) 0.82f else 0.80f
    val grabK = grabOmega * grabOmega
    val grabC = 2f * grabZeta * grabOmega

    val swingOmega = if (isDragging) 17.5f else 21f
    val swingZeta = if (isDragging) 0.52f else 0.48f
    val swingK = swingOmega * swingOmega
    val swingC = 2f * swingZeta * swingOmega

    var x = state.x
    var y = state.y
    var vx = state.vx
    var vy = state.vy
    var grab = state.grab
    var grabVel = state.grabVel
    var swing = state.swing
    var swingVel = state.swingVel

    repeat(subSteps) {
        val ax = motionK * (targetX - x) - motionC * vx
        val ay = motionK * (targetY - y) - motionC * vy
        vx += ax * stepDt
        vy += ay * stepDt
        x += vx * stepDt
        y += vy * stepDt

        val aGrab = grabK * (targetGrab - grab) - grabC * grabVel
        grabVel += aGrab * stepDt
        grab = (grab + grabVel * stepDt).coerceIn(0f, 1.15f)

        val aSwing = swingK * (targetSwing - swing) - swingC * swingVel
        swingVel += aSwing * stepDt
        swing = (swing + swingVel * stepDt).coerceIn(-1.45f, 1.45f)
    }

    val mag = kotlin.math.hypot(x, y)
    if (mag > 1.35f) {
        val s = 1.35f / mag
        x *= s
        y *= s
    }

    state.x = x
    state.y = y
    state.vx = vx
    state.vy = vy
    state.grab = grab
    state.grabVel = grabVel
    state.swing = swing
    state.swingVel = swingVel
}

// ───────────────────────── 交互响应可靠性与手势派发纯逻辑 ─────────────────────────

/** 悬浮球双击等待时长（ms）：覆盖正常单手拇指双击节奏，同时保持单击响应干脆。 */
internal const val BALL_DOUBLE_TAP_TIMEOUT_MS = 260L

/** 当悬浮球未绑定单击动作（NONE）时使用的宽松双击等待时长（ms）：无单击延迟代价，显著提升双击容错。 */
internal const val BALL_DOUBLE_TAP_NO_SINGLE_TIMEOUT_MS = 340L

/** 主线程短暂抖动时的双击宽限时长（ms）：只要单击回调尚未触发，允许第二次按下平滑衔接为双击。 */
internal const val BALL_DOUBLE_TAP_GRACE_MS = 100L

/** 根据单击动作是否绑定解析悬浮球双击判定窗口时长。 */
internal fun resolveBallDoubleTapTimeoutMs(singleTapAction: PadAction): Long =
    if (singleTapAction == PadAction.NONE) BALL_DOUBLE_TAP_NO_SINGLE_TIMEOUT_MS else BALL_DOUBLE_TAP_TIMEOUT_MS

/**
 * 判断按下时是否应调度一阶重按计时器：
 * 若本次按下已锁定为双击第二次点击（[doubleTapArmed]），则不再调度短时长重按，避免第二次点击略停顿即被重按劫持并吞掉双击。
 */
internal fun shouldScheduleBallHeavyPress(
    scheduledHeavyPressMs: Long,
    doubleTapArmed: Boolean,
): Boolean = scheduledHeavyPressMs > 0L && !doubleTapArmed

/**
 * 判断悬浮球第二次按下（ACTION_DOWN）是否落在双击判定窗口内。
 * 在 ACTION_DOWN（而非 ACTION_UP）就锁定双击资格，避免第二次按住稍久时因抬手总耗时超出上限而误判失效。
 */
internal fun isBallSecondTapDownWithinWindow(
    isWaitingForDoubleTap: Boolean,
    lastTapUpMs: Long,
    secondTapDownMs: Long,
    timeoutMs: Long = BALL_DOUBLE_TAP_TIMEOUT_MS,
    graceMs: Long = BALL_DOUBLE_TAP_GRACE_MS,
): Boolean {
    if (!isWaitingForDoubleTap) return false
    val elapsed = secondTapDownMs - lastTapUpMs
    val maxWindow = timeoutMs.coerceAtLeast(0L) + graceMs.coerceAtLeast(0L)
    return elapsed in 0L..maxWindow
}

/** 悬浮球点击容差（px）：至少不低于系统 scaledTouchSlop 与最小防微抖阈值，减少轻点滚动被静默吞掉。 */
internal fun resolveBallTapSlopPx(scaledTouchSlopPx: Float, minSlopPx: Float): Float =
    maxOf(scaledTouchSlopPx.coerceAtLeast(0f), minSlopPx.coerceAtLeast(0f))

/**
 * 悬浮球首次点击抬手（ACTION_UP）是否应视为有效点击（与 [shouldTreatBallReleaseAsDoubleTap] 对称）：
 * 只要未跨过滑动阈值进入滑动状态、也未触发滑回中心取消，即认定为有效点击并启动双击等待，
 * 彻底消除第一次点击因拇指微滑（slop..swipeThreshold）被静默吞掉而导致双击偶发失效与悬浮球粘滞感。
 */
internal fun shouldTreatBallReleaseAsSingleTap(
    hasArmedSwipe: Boolean,
    isCancelledByReturn: Boolean,
    distPx: Float,
    swipeThresholdPx: Float,
): Boolean =
    !hasArmedSwipe && !isCancelledByReturn && distPx.isFinite() && distPx < swipeThresholdPx

/**
 * 悬浮球第二次抬手（ACTION_UP）是否应触发双击动作：
 * 只要第二次按下已锁定双击资格，且未进入滑动阈值或滑回取消区，即视为有效双击，消除 6dp–25dp 误判死区。
 */
internal fun shouldTreatBallReleaseAsDoubleTap(
    doubleTapArmed: Boolean,
    hasArmedSwipe: Boolean,
    isCancelledByReturn: Boolean,
    distPx: Float,
    swipeThresholdPx: Float,
): Boolean =
    doubleTapArmed && !hasArmedSwipe && !isCancelledByReturn && distPx.isFinite() && distPx < swipeThresholdPx

/**
 * 计算滑动未武装前悬浮球窗口位移与拉伸形变的渐进权重（0f..1f）：
 * - 已进入滑动或处于滑回取消流程时保持 1f（全程完整跟手）；
 * - 未进入滑动前，在轻微拇指滚动区间（<= pullStart）保持 0f，避免第一次轻点微抖就拉偏窗口并触发回弹卡顿；
 * - 越过 pullStart 后平滑爬升至 swipeThreshold 处无缝衔接至 1f。
 */
internal fun resolveBallSwipePullScale(
    distPx: Float,
    slopPx: Float,
    swipeThresholdPx: Float,
    hasArmedSwipe: Boolean,
    isCancelledByReturn: Boolean,
): Float {
    if (hasArmedSwipe || isCancelledByReturn) return 1f
    if (!distPx.isFinite() || !swipeThresholdPx.isFinite() || swipeThresholdPx <= 0f) return 0f
    val safeSlop = slopPx.coerceAtLeast(0f)
    val pullStart = minOf(swipeThresholdPx * 0.70f, maxOf(safeSlop * 1.45f, swipeThresholdPx * 0.55f))
    if (distPx <= pullStart) return 0f
    if (distPx >= swipeThresholdPx) return 1f
    val span = swipeThresholdPx - pullStart
    if (span <= 1e-3f) return 1f
    val t = ((distPx - pullStart) / span).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * 基于按钮未形变屏幕矩形 + 触摸容差 [slopPx] 判定点击落点：
 * 完全免疫 PressFeedback 3D 倾斜、0.92× 缩放与 3dp 下沉造成的 View 局部坐标偏移，杜绝点击按钮边缘无响应。
 */
internal fun isPointInsideButtonHitTarget(
    rawX: Float,
    rawY: Float,
    left: Int,
    top: Int,
    width: Int,
    height: Int,
    slopPx: Float,
): Boolean {
    if (width <= 0 || height <= 0) return false
    val safeSlop = slopPx.coerceAtLeast(0f)
    return rawX >= left - safeSlop &&
        rawX <= left + width + safeSlop &&
        rawY >= top - safeSlop &&
        rawY <= top + height + safeSlop
}

/**
 * 判定按钮点击落点是否有效：
 * 1. 手指相对按下点几乎未滑动（位移 <= [slopPx]），即使面板正处于展开缩放动画或快速连点回弹期也绝不丢点击；
 * 2. 否则回退到按钮未形变屏幕矩形 + 容差 [slopPx] 判定，保留拖离按钮外取消点击的直觉手势。
 */
internal fun isButtonReleaseWithinHitTarget(
    rawX: Float,
    rawY: Float,
    downRawX: Float,
    downRawY: Float,
    left: Int,
    top: Int,
    width: Int,
    height: Int,
    slopPx: Float,
): Boolean {
    val safeSlop = slopPx.coerceAtLeast(0f)
    if (kotlin.math.hypot(rawX - downRawX, rawY - downRawY) <= safeSlop) return true
    return isPointInsideButtonHitTarget(rawX, rawY, left, top, width, height, safeSlop)
}

/**
 * 判定注入手势坐标是否可能命中面板窗口（合并 View.getLocationOnScreen 与 LayoutParams 目标坐标，
 * 并留出 [marginPx] 边界余量），杜绝移动面板后或过渡帧期间误判导致注入手势点到自身悬浮窗。
 */
internal fun isPointInsidePanelBounds(
    px: Float,
    py: Float,
    screenX: Int,
    screenY: Int,
    paramX: Int,
    paramY: Int,
    width: Int,
    height: Int,
    marginPx: Float = 2f,
): Boolean {
    if (width <= 0 || height <= 0) return false
    val m = marginPx.coerceAtLeast(0f)
    val inScreen = px >= screenX - m && px <= screenX + width + m &&
        py >= screenY - m && py <= screenY + height + m
    if (inScreen) return true
    return px >= paramX - m && px <= paramX + width + m &&
        py >= paramY - m && py <= paramY + height + m
}

/**
 * 计算任意注入手势（穿透或直发）的统一看门狗超时时长（ms）：
 * 若系统异常丢弃 GestureResultCallback，到期自动解锁 isDispatching 并恢复可触摸，杜绝手势队列永久死锁。
 */
internal fun resolveGestureWatchdogTimeoutMs(
    expectedMs: Long,
    needsPassThrough: Boolean,
    passThroughDelayMs: Long = 50L,
): Long {
    val base = maxOf(2500L, expectedMs.coerceAtLeast(0L) + 1500L)
    return if (needsPassThrough) base + passThroughDelayMs.coerceAtLeast(0L) else base
}

/**
 * 判断此刻是否应暂缓惰性面板重建：
 * 只要存在任何活跃手指触摸、按钮按压、悬浮球双击等待、或手势派发/穿透过程，均延后至交互彻底结束后再重建。
 */
internal fun shouldDeferPanelRebuild(
    padFingerDown: Boolean,
    movingPanel: Boolean,
    resizingPanel: Boolean,
    isDraggingBall: Boolean,
    ballTouchDown: Boolean,
    isWaitingForBallDoubleTap: Boolean,
    actionButtonDownCount: Int,
    isDispatchingGesture: Boolean,
    isPassThroughActive: Boolean,
): Boolean =
    padFingerDown ||
        movingPanel ||
        resizingPanel ||
        isDraggingBall ||
        ballTouchDown ||
        isWaitingForBallDoubleTap ||
        actionButtonDownCount > 0 ||
        isDispatchingGesture ||
        isPassThroughActive

// ───────────────────────── 零延迟光标穿孔与快速连击恢复纯逻辑 ─────────────────────────

internal const val TAP_STROKE_DURATION_MS = 22L
internal const val TAP_COALESCE_GAP_MS = 45L // >= 40ms ViewConfiguration.DOUBLE_TAP_MIN_TIME
internal const val CANCELLED_TAP_EXPIRE_MS = 300L
internal const val MAX_COALESCED_TAPS = 3
internal const val CURSOR_PINHOLE_RADIUS_PX = 3
internal const val PINHOLE_SYNC_SETTLE_MS = 32L

private fun appendPinholeRect(
    outRects: IntArray,
    currentCount: Int,
    px: Float,
    py: Float,
    ox: Int,
    oy: Int,
    panelW: Int,
    panelH: Int,
    r: Int,
    m: Float,
): Int {
    if (px < ox - m || px > ox + panelW + m || py < oy - m || py > oy + panelH + m) {
        return currentCount
    }
    val cx = (px - ox).roundToInt()
    val cy = (py - oy).roundToInt()
    val left = (cx - r).coerceIn(0, panelW)
    val top = (cy - r).coerceIn(0, panelH)
    val right = (cx + r + 1).coerceIn(0, panelW)
    val bottom = (cy + r + 1).coerceIn(0, panelH)
    if (right <= left || bottom <= top) return currentCount

    for (j in 0 until currentCount) {
        val base = j * 4
        if (outRects[base] == left &&
            outRects[base + 1] == top &&
            outRects[base + 2] == right &&
            outRects[base + 3] == bottom
        ) {
            return currentCount
        }
    }

    val writeBase = currentCount * 4
    if (writeBase + 3 >= outRects.size) return currentCount
    outRects[writeBase] = left
    outRects[writeBase + 1] = top
    outRects[writeBase + 2] = right
    outRects[writeBase + 3] = bottom
    return currentCount + 1
}

/**
 * Computes panel-local cursor pinhole rectangles `[left, top, right, bottom]` into [outRects]
 * for up to [pointCount] `(x, y)` pairs in [screenPoints], deduplicating identical rects with
 * zero heap allocations.
 */
internal fun computePanelPinholeRectsInto(
    outRects: IntArray,
    screenPoints: FloatArray,
    pointCount: Int,
    screenX: Int,
    screenY: Int,
    paramX: Int,
    paramY: Int,
    panelW: Int,
    panelH: Int,
    radiusPx: Int = CURSOR_PINHOLE_RADIUS_PX,
    marginPx: Float = 2f,
): Int {
    if (panelW <= 0 || panelH <= 0 || pointCount <= 0) return 0
    val r = radiusPx.coerceAtLeast(1)
    val m = if (marginPx.isNaN()) 0f else marginPx.coerceAtLeast(0f)
    val maxPoints = minOf(pointCount, screenPoints.size / 2)
    val hasDualOrigin = screenX != paramX || screenY != paramY
    var count = 0
    for (i in 0 until maxPoints) {
        val px = screenPoints[2 * i]
        val py = screenPoints[2 * i + 1]
        if (!px.isFinite() || !py.isFinite()) continue
        count = appendPinholeRect(outRects, count, px, py, paramX, paramY, panelW, panelH, r, m)
        if (hasDualOrigin) {
            count = appendPinholeRect(outRects, count, px, py, screenX, screenY, panelW, panelH, r, m)
        }
    }
    return count
}

/**
 * Compares two packed pinhole rectangle buffers `[left, top, right, bottom, ...]` without
 * allocating.
 */
internal fun arePinholeRectsEqual(
    a: IntArray,
    aCount: Int,
    b: IntArray,
    bCount: Int,
): Boolean {
    if (aCount != bCount || aCount < 0) return false
    if (aCount > a.size / 4 || bCount > b.size / 4) return false
    val totalInts = aCount * 4
    for (idx in 0 until totalInts) {
        if (a[idx] != b[idx]) return false
    }
    return true
}

private fun isPointCoveredForOrigin(
    startX: Float,
    startY: Float,
    committedRects: IntArray,
    committedRectCount: Int,
    ox: Int,
    oy: Int,
    panelW: Int,
    panelH: Int,
    m: Float,
): Boolean {
    if (startX < ox - m || startX > ox + panelW + m || startY < oy - m || startY > oy + panelH + m) {
        return true
    }
    if (committedRectCount <= 0) return false
    val rx = (startX - ox).roundToInt().coerceIn(0, panelW - 1)
    val ry = (startY - oy).roundToInt().coerceIn(0, panelH - 1)
    val fx = kotlin.math.floor((startX - ox).toDouble()).toInt().coerceIn(0, panelW - 1)
    val fy = kotlin.math.floor((startY - oy).toDouble()).toInt().coerceIn(0, panelH - 1)

    val limit = minOf(committedRectCount, committedRects.size / 4)
    var roundCovered = false
    var floorCovered = false
    for (i in 0 until limit) {
        val base = i * 4
        val left = committedRects[base]
        val top = committedRects[base + 1]
        val right = committedRects[base + 2]
        val bottom = committedRects[base + 3]
        if (!roundCovered && rx in left until right && ry in top until bottom) {
            roundCovered = true
        }
        if (!floorCovered && fx in left until right && fy in top until bottom) {
            floorCovered = true
        }
        if (roundCovered && floorCovered) return true
    }
    return false
}

/**
 * Returns true if `(startX, startY)` is safely outside the panel or fully covered (under both
 * round and floor quantization) by [committedRects] for both `(paramX, paramY)` and
 * `(screenX, screenY)`.
 */
internal fun isScreenPointCoveredByPinholeRects(
    startX: Float,
    startY: Float,
    committedRects: IntArray,
    committedRectCount: Int,
    screenX: Int,
    screenY: Int,
    paramX: Int,
    paramY: Int,
    panelW: Int,
    panelH: Int,
    marginPx: Float = 2f,
): Boolean {
    if (!startX.isFinite() || !startY.isFinite()) return false
    if (panelW <= 0 || panelH <= 0) return true
    val m = if (marginPx.isNaN()) 0f else marginPx.coerceAtLeast(0f)
    if (!isPointCoveredForOrigin(startX, startY, committedRects, committedRectCount, paramX, paramY, panelW, panelH, m)) {
        return false
    }
    if ((screenX != paramX || screenY != paramY) &&
        !isPointCoveredForOrigin(startX, startY, committedRects, committedRectCount, screenX, screenY, panelW, panelH, m)
    ) {
        return false
    }
    return true
}

/**
 * Computes remaining settle delay (ms) after the last pinhole region commit before dispatching an
 * injected gesture without full-window pass-through.
 */
internal fun resolvePinholeSettleDelayMs(
    lastPinholeCommitUptimeMs: Long,
    nowUptimeMs: Long,
    settleMs: Long = PINHOLE_SYNC_SETTLE_MS,
): Long {
    val safeSettleMs = settleMs.coerceAtLeast(0L)
    if (lastPinholeCommitUptimeMs <= 0L) return safeSettleMs
    val elapsed = (nowUptimeMs - lastPinholeCommitUptimeMs).coerceAtLeast(0L)
    return (safeSettleMs - elapsed).coerceAtLeast(0L)
}

/**
 * Returns the stroke start offset (ms) for tap [tapIndex] within a coalesced multi-tap gesture.
 */
internal fun computeCoalescedTapStartTimeMs(
    tapIndex: Int,
    strokeDurationMs: Long = TAP_STROKE_DURATION_MS,
    gapMs: Long = TAP_COALESCE_GAP_MS,
): Long {
    if (tapIndex <= 0) return 0L
    val safeStroke = strokeDurationMs.coerceAtLeast(1L)
    val safeGap = gapMs.coerceAtLeast(0L)
    return tapIndex.toLong() * (safeStroke + safeGap)
}

/**
 * Returns the total gesture duration (ms) for [tapCount] coalesced taps separated by [gapMs].
 */
internal fun computeCoalescedTapTotalDurationMs(
    tapCount: Int,
    strokeDurationMs: Long = TAP_STROKE_DURATION_MS,
    gapMs: Long = TAP_COALESCE_GAP_MS,
): Long {
    if (tapCount <= 0) return 0L
    val safeStroke = strokeDurationMs.coerceAtLeast(1L)
    val safeGap = gapMs.coerceAtLeast(0L)
    return (tapCount - 1).toLong() * (safeStroke + safeGap) + safeStroke
}

/**
 * Fixed-capacity FIFO buffer of recently cancelled tap coordinates for rapid-click recovery,
 * using pre-allocated primitive arrays so hot paths perform zero heap allocations.
 */
internal class CancelledTapTracker(
    private val maxTaps: Int = MAX_COALESCED_TAPS - 1,
    private val expireMs: Long = CANCELLED_TAP_EXPIRE_MS,
) {
    private val capacity = maxTaps.coerceAtLeast(1)
    private val safeExpireMs = expireMs.coerceAtLeast(0L)
    private val xs = FloatArray(capacity)
    private val ys = FloatArray(capacity)
    private val times = LongArray(capacity)

    var size: Int = 0
        private set

    fun clear() {
        size = 0
    }

    fun pruneExpired(nowUptimeMs: Long) {
        var writeIdx = 0
        for (i in 0 until size) {
            val t = times[i]
            if (nowUptimeMs >= t && (nowUptimeMs - t) <= safeExpireMs) {
                if (writeIdx != i) {
                    xs[writeIdx] = xs[i]
                    ys[writeIdx] = ys[i]
                    times[writeIdx] = t
                }
                writeIdx++
            }
        }
        size = writeIdx
    }

    fun recordCancelledTap(x: Float, y: Float, nowUptimeMs: Long) {
        pruneExpired(nowUptimeMs)
        if (!x.isFinite() || !y.isFinite()) return
        if (size == capacity) {
            for (i in 1 until capacity) {
                xs[i - 1] = xs[i]
                ys[i - 1] = ys[i]
                times[i - 1] = times[i]
            }
            size = capacity - 1
        }
        xs[size] = x
        ys[size] = y
        times[size] = nowUptimeMs
        size++
    }

    fun drainForCoalescedTapInto(
        outCoords: FloatArray,
        nowUptimeMs: Long,
        includeNewTap: Boolean,
        newX: Float = 0f,
        newY: Float = 0f,
    ): Int {
        pruneExpired(nowUptimeMs)
        var written = 0
        for (i in 0 until size) {
            if (outCoords.size < (written + 1) * 2) break
            outCoords[written * 2] = xs[i]
            outCoords[written * 2 + 1] = ys[i]
            written++
        }
        if (includeNewTap && newX.isFinite() && newY.isFinite() && outCoords.size >= (written + 1) * 2) {
            outCoords[written * 2] = newX
            outCoords[written * 2 + 1] = newY
            written++
        }
        clear()
        return written
    }
}

// ───────────────────────── 光标动态增益、物理微动效与边缘触感状态机 ─────────────────────────

internal const val POINTER_ACCEL_MIN_PERCENT_MIN = 50
internal const val POINTER_ACCEL_MIN_PERCENT_MAX = 100
internal const val POINTER_ACCEL_MIN_PERCENT_DEFAULT = 100
internal const val POINTER_ACCEL_MAX_PERCENT_MIN = 100
internal const val POINTER_ACCEL_MAX_PERCENT_MAX = 250
internal const val POINTER_ACCEL_MAX_PERCENT_DEFAULT = 145
internal const val POINTER_ACCEL_THRESHOLD_MIN_DP_PER_SEC = 60
internal const val POINTER_ACCEL_THRESHOLD_MAX_DP_PER_SEC = 400
internal const val POINTER_ACCEL_THRESHOLD_DEFAULT_DP_PER_SEC = 160

internal const val POINTER_ACCEL_DEFAULT_MIN_MULTIPLIER = POINTER_ACCEL_MIN_PERCENT_DEFAULT / 100f
internal const val POINTER_ACCEL_DEFAULT_MAX_MULTIPLIER = POINTER_ACCEL_MAX_PERCENT_DEFAULT / 100f
internal const val POINTER_ACCEL_DEFAULT_THRESHOLD_DP_PER_SEC = POINTER_ACCEL_THRESHOLD_DEFAULT_DP_PER_SEC.toFloat()

/**
 * 两段式 C1 连续动态指针加速度曲线（纯函数、热路径零分配）：
 * - 第一段（慢移微瞄至常速区 `0 <= v <= thresh`）：
 *   - 若 `minM >= 0.999f`，全区间严格恒等于 `1.0f`（零减速死区、零提前提速）；
 *   - 若 `minM < 0.999f`，在 `slowKnee = min(18, thresh * 0.25)` 以下保持 `minM`，
 *     在 `(slowKnee, thresh)` 内用三次 Hermite `t^2 * (3 - 2t)` 平滑插值至 `1.0f`（两端导数均为 0）。
 * - 第二段（快滑提速区 `v > thresh`）：
 *   - 若 `maxM <= 1.001f`，返回 `1.0f`；
 *   - 否则按 `ratio = u^2 / (1 + u^2)`（`rampScale = max(140, thresh * 1.25)`）从 `1.0f` 平滑递增至 `maxM`，
 *     在 `v = thresh` 处值为 `1.0f` 且右导数为 `0`，全局 C1 连续、单调不减、渐进有界不超调。
 */
internal fun computePointerAccelerationMultiplier(
    fingerSpeedDpPerSec: Float,
    minMultiplier: Float = POINTER_ACCEL_DEFAULT_MIN_MULTIPLIER,
    maxMultiplier: Float = POINTER_ACCEL_DEFAULT_MAX_MULTIPLIER,
    thresholdDpPerSec: Float = POINTER_ACCEL_DEFAULT_THRESHOLD_DP_PER_SEC,
): Float {
    if (!fingerSpeedDpPerSec.isFinite()) return 1f
    val safeMin = if (minMultiplier.isFinite()) minMultiplier else POINTER_ACCEL_DEFAULT_MIN_MULTIPLIER
    val safeMax = if (maxMultiplier.isFinite()) maxMultiplier else POINTER_ACCEL_DEFAULT_MAX_MULTIPLIER
    val safeThresh = if (thresholdDpPerSec.isFinite()) thresholdDpPerSec else POINTER_ACCEL_DEFAULT_THRESHOLD_DP_PER_SEC

    val minM = safeMin.coerceIn(0.50f, 1.00f)
    val maxM = maxOf(minM, safeMax.coerceIn(1.00f, 2.50f))
    val thresh = safeThresh.coerceIn(60f, 400f)
    val v = fingerSpeedDpPerSec.coerceAtLeast(0f)

    if (v <= thresh) {
        if (minM >= 0.999f) return 1f
        val slowKnee = minOf(18f, thresh * 0.25f)
        if (v <= slowKnee) return minM
        val t = ((v - slowKnee) / (thresh - slowKnee)).coerceIn(0f, 1f)
        val smooth = t * t * (3f - 2f * t)
        return (minM + (1f - minM) * smooth).coerceIn(minM, 1f)
    }

    if (maxM <= 1.001f) return 1f
    val rampScale = maxOf(140f, thresh * 1.25f)
    val u = (v - thresh) / rampScale
    if (u >= 1e4f) return maxM
    val u2 = u * u
    val ratio = u2 / (1f + u2)
    return (1f + (maxM - 1f) * ratio).coerceIn(1f, maxM)
}

/**
 * VRR / 高触控采样率自适应指针弹道状态（全基本类型原地更新，热路径零分配）：
 * - 首包播种时间戳并将初始倍率置为 `1.0f`，避免落指首帧跳变或滞后；
 * - `< 1.5ms` 合包/粘包先累积位移，避免极短 dt 放大瞬时速度噪声；
 * - 使用**无符号标量速率**（`hypot(pendingDxPx, pendingDyPx)`）做 VRR 自适应 EMA 滤波驱动动态倍率，
 *   消除折返或画圈时有符号分量正负抵消掉回 0 速引发的急刹缺陷；
 * - 有符号速度向量 `smoothedVxDpPerSec / smoothedVyDpPerSec` 独立维护，仅供光标顺风微摆使用。
 */
internal class MutablePointerBallisticsState {
    var lastEventTimeNs: Long = 0L
        private set
    var pendingDxPx: Float = 0f
        private set
    var pendingDyPx: Float = 0f
        private set
    var smoothedVxDpPerSec: Float = 0f
        private set
    var smoothedVyDpPerSec: Float = 0f
        private set
    var smoothedSpeedDpPerSec: Float = 0f
        private set
    var multiplier: Float = 1f
        private set

    fun reset() {
        lastEventTimeNs = 0L
        pendingDxPx = 0f
        pendingDyPx = 0f
        smoothedVxDpPerSec = 0f
        smoothedVyDpPerSec = 0f
        smoothedSpeedDpPerSec = 0f
        multiplier = 1f
    }

    fun onMove(
        dxPx: Float,
        dyPx: Float,
        eventTimeNs: Long,
        density: Float,
        minMultiplier: Float = POINTER_ACCEL_DEFAULT_MIN_MULTIPLIER,
        maxMultiplier: Float = POINTER_ACCEL_DEFAULT_MAX_MULTIPLIER,
        thresholdDpPerSec: Float = POINTER_ACCEL_DEFAULT_THRESHOLD_DP_PER_SEC,
    ): Float {
        if (!dxPx.isFinite() || !dyPx.isFinite()) return multiplier
        if (lastEventTimeNs == 0L) {
            lastEventTimeNs = eventTimeNs
            pendingDxPx = 0f
            pendingDyPx = 0f
            smoothedVxDpPerSec = 0f
            smoothedVyDpPerSec = 0f
            smoothedSpeedDpPerSec = 0f
            multiplier = 1f
            return multiplier
        }
        val rawDtNs = eventTimeNs - lastEventTimeNs
        if (rawDtNs < 0L) {
            lastEventTimeNs = eventTimeNs
            pendingDxPx = 0f
            pendingDyPx = 0f
            return multiplier
        }
        pendingDxPx += dxPx
        pendingDyPx += dyPx
        if (rawDtNs < 1_500_000L) {
            return multiplier
        }
        val safeDensity = density.coerceAtLeast(1f)
        val dtSec = (rawDtNs / 1_000_000_000f).coerceAtLeast(0.0015f)
        val rawVxDp = (pendingDxPx / safeDensity) / dtSec
        val rawVyDp = (pendingDyPx / safeDensity) / dtSec
        val rawScalarSpeedDp = (kotlin.math.hypot(pendingDxPx, pendingDyPx) / safeDensity) / dtSec
        pendingDxPx = 0f
        pendingDyPx = 0f
        lastEventTimeNs = eventTimeNs

        // 方向反转过零时立即清零残留反向速度，消除光标微摆方向滞后（不影响标量速率）
        if (rawVxDp * smoothedVxDpPerSec < 0f) {
            smoothedVxDpPerSec = 0f
        }
        if (rawVyDp * smoothedVyDpPerSec < 0f) {
            smoothedVyDpPerSec = 0f
        }

        val clampedDtSec = dtSec.coerceAtMost(0.5f)
        val vecAlpha = computeVrrEmaAlpha(clampedDtSec, 0.028f)
        smoothedVxDpPerSec += (rawVxDp - smoothedVxDpPerSec) * vecAlpha
        smoothedVyDpPerSec += (rawVyDp - smoothedVyDpPerSec) * vecAlpha

        // 无符号标量速率恒 >= 0，手指来回折返或画圈时不会正负抵消掉回 0 速造成急刹
        val speedAlpha = computeVrrEmaAlpha(clampedDtSec, 0.022f)
        smoothedSpeedDpPerSec += (rawScalarSpeedDp - smoothedSpeedDpPerSec) * speedAlpha
        multiplier = computePointerAccelerationMultiplier(
            fingerSpeedDpPerSec = smoothedSpeedDpPerSec,
            minMultiplier = minMultiplier,
            maxMultiplier = maxMultiplier,
            thresholdDpPerSec = thresholdDpPerSec,
        )
        return multiplier
    }
}

internal const val PRESS_SPRING_IMPULSE_VEL = 20.0f
internal const val PRESS_SPRING_IMPULSE_CUTOFF = 0.35f
internal const val PRESS_SPRING_OMEGA = 18.0f
internal const val PRESS_SPRING_ZETA = 0.84f
internal const val PRESS_TILT_OMEGA = 22.0f
internal const val PRESS_TILT_ZETA = 0.88f

/**
 * 触控板与面板按键的连续二阶质量-弹簧-阻尼按压状态（全基本类型原地更新，热路径零分配）。
 */
internal class MutablePressSpringState(
    var press: Float = 0f,
    var pressVel: Float = 0f,
    var tiltX: Float = 0f,
    var tiltVelX: Float = 0f,
    var tiltY: Float = 0f,
    var tiltVelY: Float = 0f,
) {
    val isIdentity: Boolean
        get() = kotlin.math.abs(press) < 0.002f &&
            kotlin.math.abs(pressVel) < 0.02f &&
            kotlin.math.abs(tiltX) < 0.003f &&
            kotlin.math.abs(tiltVelX) < 0.02f &&
            kotlin.math.abs(tiltY) < 0.003f &&
            kotlin.math.abs(tiltVelY) < 0.02f

    fun applyDownImpulse(impulseVel: Float = PRESS_SPRING_IMPULSE_VEL) {
        if (press < PRESS_SPRING_IMPULSE_CUTOFF && pressVel < impulseVel) {
            pressVel = impulseVel
        }
    }

    fun isSettled(targetPress: Float, targetTiltX: Float, targetTiltY: Float): Boolean =
        kotlin.math.abs(press - targetPress) < 0.003f &&
            kotlin.math.abs(pressVel) < 0.03f &&
            kotlin.math.abs(tiltX - targetTiltX) < 0.004f &&
            kotlin.math.abs(tiltVelX) < 0.03f &&
            kotlin.math.abs(tiltY - targetTiltY) < 0.004f &&
            kotlin.math.abs(tiltVelY) < 0.03f

    fun snapTo(targetPress: Float, targetTiltX: Float, targetTiltY: Float) {
        press = targetPress.coerceIn(0f, 1f)
        pressVel = 0f
        tiltX = targetTiltX.coerceIn(-1f, 1f)
        tiltVelX = 0f
        tiltY = targetTiltY.coerceIn(-1f, 1f)
        tiltVelY = 0f
    }

    fun reset() {
        press = 0f
        pressVel = 0f
        tiltX = 0f
        tiltVelX = 0f
        tiltY = 0f
        tiltVelY = 0f
    }
}

/**
 * 原地步进按压与 3D 倾斜弹簧（子步欧拉积分，近临界阻尼，VRR 60–240Hz 一致，零堆分配）。
 */
internal fun stepPressSpringInPlace(
    state: MutablePressSpringState,
    targetPress: Float,
    targetTiltX: Float,
    targetTiltY: Float,
    dtSec: Float,
) {
    val safeTargetPress = targetPress.coerceIn(0f, 1f)
    val safeTargetTiltX = targetTiltX.coerceIn(-1f, 1f)
    val safeTargetTiltY = targetTiltY.coerceIn(-1f, 1f)

    val clampedDt = dtSec.coerceIn(0.001f, 0.040f)
    val subSteps = when {
        clampedDt > 0.032f -> 5
        clampedDt > 0.024f -> 4
        clampedDt > 0.016f -> 3
        clampedDt > 0.008f -> 2
        else -> 1
    }
    val stepDt = clampedDt / subSteps

    val pressK = PRESS_SPRING_OMEGA * PRESS_SPRING_OMEGA
    val pressC = 2f * PRESS_SPRING_ZETA * PRESS_SPRING_OMEGA
    val tiltK = PRESS_TILT_OMEGA * PRESS_TILT_OMEGA
    val tiltC = 2f * PRESS_TILT_ZETA * PRESS_TILT_OMEGA

    var press = state.press
    var pressVel = state.pressVel
    var tiltX = state.tiltX
    var tiltVelX = state.tiltVelX
    var tiltY = state.tiltY
    var tiltVelY = state.tiltVelY

    repeat(subSteps) {
        val aPress = pressK * (safeTargetPress - press) - pressC * pressVel
        pressVel += aPress * stepDt
        press += pressVel * stepDt
        if (press < -0.04f) {
            press = -0.04f
            if (pressVel < 0f) pressVel = 0f
        } else if (press > 1.08f) {
            press = 1.08f
            if (pressVel > 0f) pressVel = 0f
        }

        val aTiltX = tiltK * (safeTargetTiltX - tiltX) - tiltC * tiltVelX
        tiltVelX += aTiltX * stepDt
        tiltX += tiltVelX * stepDt
        if (tiltX < -1.1f) {
            tiltX = -1.1f
            if (tiltVelX < 0f) tiltVelX = 0f
        } else if (tiltX > 1.1f) {
            tiltX = 1.1f
            if (tiltVelX > 0f) tiltVelX = 0f
        }

        val aTiltY = tiltK * (safeTargetTiltY - tiltY) - tiltC * tiltVelY
        tiltVelY += aTiltY * stepDt
        tiltY += tiltVelY * stepDt
        if (tiltY < -1.1f) {
            tiltY = -1.1f
            if (tiltVelY < 0f) tiltVelY = 0f
        } else if (tiltY > 1.1f) {
            tiltY = 1.1f
            if (tiltVelY > 0f) tiltVelY = 0f
        }
    }

    state.press = press
    state.pressVel = pressVel
    state.tiltX = tiltX
    state.tiltVelX = tiltVelX
    state.tiltY = tiltY
    state.tiltVelY = tiltVelY
}

internal const val CURSOR_DYNAMICS_MIN_SCALE = 0.85f
internal const val CURSOR_DYNAMICS_MAX_SCALE = 1.03f
internal const val CURSOR_DYNAMICS_MAX_BANK_DEG = 3.5f
internal const val CURSOR_DYNAMICS_MAX_ANGLE_DEG = 3.5f
internal const val CURSOR_PRESENCE_LIFT_SCALE = 1.0f
internal const val CURSOR_CLICK_PECK_MIN_SCALE = 0.90f
internal const val CURSOR_LONG_PRESS_CHARGE_DELAY_MS = 150L
internal const val CURSOR_LONG_PRESS_CHARGE_MIN_SCALE = 0.89f
internal const val CURSOR_ARMED_GRIP_SCALE = 0.94f
internal const val CURSOR_EDGE_SQUISH_MAX = 0.05f
internal const val CURSOR_BANK_DEADZONE_DP_PER_SEC = 55f
internal const val CURSOR_BANK_REF_DP_PER_SEC = 480f
internal const val CURSOR_BLOCKED_SHAKE_DURATION_SEC = 0.22f
internal const val CURSOR_BLOCKED_SHAKE_AMPLITUDE_DEG = 3.2f

/**
 * 计算长按蓄力前馈进度（0f..1f）：
 * 静止按住触控板满 [delayMs] (150ms) 后平滑从 0 升至 1（在 [longPressMs] 时封顶）。
 */
internal fun computeCursorLongPressChargeProgress(
    elapsedMs: Long,
    longPressMs: Long,
    delayMs: Long = CURSOR_LONG_PRESS_CHARGE_DELAY_MS,
): Float {
    if (elapsedMs <= delayMs || longPressMs <= delayMs) return 0f
    val span = (longPressMs - delayMs).toFloat()
    val t = ((elapsedMs - delayMs) / span).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * 根据长按蓄力进度计算目标缩放比例（从 1.0f 平滑内聚至 0.89f）。
 */
internal fun computeCursorLongPressChargeScale(chargeProgress: Float): Float {
    val p = chargeProgress.coerceIn(0f, 1f)
    return (CURSOR_PRESENCE_LIFT_SCALE + (CURSOR_LONG_PRESS_CHARGE_MIN_SCALE - CURSOR_PRESENCE_LIFT_SCALE) * p)
        .coerceIn(CURSOR_DYNAMICS_MIN_SCALE, CURSOR_DYNAMICS_MAX_SCALE)
}

/**
 * 计算高速移动顺风微摆目标角（严格封顶在 ±3.5° 内，慢速微瞄死区内保持 0°）。
 */
internal fun computeCursorVelocityBankDeg(
    vxDpPerSec: Float,
    maxBankDeg: Float = CURSOR_DYNAMICS_MAX_BANK_DEG,
    deadzoneDpPerSec: Float = CURSOR_BANK_DEADZONE_DP_PER_SEC,
    refSpeedDpPerSec: Float = CURSOR_BANK_REF_DP_PER_SEC,
): Float {
    if (!vxDpPerSec.isFinite() || maxBankDeg <= 0f || refSpeedDpPerSec <= 0f) return 0f
    val absV = kotlin.math.abs(vxDpPerSec)
    if (absV <= deadzoneDpPerSec) return 0f
    val effective = (absV - deadzoneDpPerSec) / refSpeedDpPerSec
    val norm = effective / (1f + 0.65f * effective)
    val mag = (maxBankDeg * norm).coerceIn(0f, maxBankDeg)
    return if (vxDpPerSec >= 0f) mag else -mag
}

/**
 * 计算撞边继续外推时的法向挤压量（0f..1f，对应最多 5% 的柔和微挤压）。
 */
internal fun computeCursorEdgePushAmount(
    rawNextCoord: Float,
    maxCoord: Float,
    stepPx: Float,
    density: Float,
    refPushDp: Float = 8f,
): Float {
    if (!rawNextCoord.isFinite() || !stepPx.isFinite() || maxCoord <= 1f) return 0f
    val safeDensity = density.coerceAtLeast(1f)
    val refPx = (refPushDp * safeDensity).coerceAtLeast(1f)
    val pushingMin = rawNextCoord <= 0f && stepPx < 0f
    val pushingMax = rawNextCoord >= maxCoord && stepPx > 0f
    if (!pushingMin && !pushingMax) return 0f
    val overshoot = if (pushingMin) -rawNextCoord else rawNextCoord - maxCoord
    val pushPx = maxOf(overshoot, kotlin.math.abs(stepPx))
    val norm = pushPx / refPx
    return (norm / (1f + 0.5f * norm)).coerceIn(0f, 1f)
}

/**
 * 计算安全界面拦截受阻微抖角（阻尼正弦衰减，严格限幅在 ±3.5° 内）。
 */
internal fun computeCursorBlockedShakeDeg(
    elapsedSec: Float,
    durationSec: Float = CURSOR_BLOCKED_SHAKE_DURATION_SEC,
    amplitudeDeg: Float = CURSOR_BLOCKED_SHAKE_AMPLITUDE_DEG,
): Float {
    if (!elapsedSec.isFinite() || elapsedSec <= 0f || elapsedSec >= durationSec || durationSec <= 0f) {
        return 0f
    }
    val u = (elapsedSec / durationSec).coerceIn(0f, 1f)
    val envelope = (1f - u) * (1f - u)
    val wave = kotlin.math.sin(u * 5.0 * kotlin.math.PI).toFloat()
    return (amplitudeDeg * envelope * wave).coerceIn(-CURSOR_DYNAMICS_MAX_ANGLE_DEG, CURSOR_DYNAMICS_MAX_ANGLE_DEG)
}

/**
 * 可原地更新的光标本体动力学状态（零堆分配，严格满足 0.85f..1.03f 缩放包络与 ±3.5° 角度包络）。
 */
internal class MutableCursorDynamicsState(
    var scale: Float = 1f,
    var scaleVel: Float = 0f,
    var bankDeg: Float = 0f,
    var bankVelDeg: Float = 0f,
    var squishX: Float = 0f,
    var squishVelX: Float = 0f,
    var squishY: Float = 0f,
    var squishVelY: Float = 0f,
    var shakeElapsedSec: Float = -1f,
    var shakeDeg: Float = 0f,
) {
    val renderScaleX: Float
        get() = (scale * (1f - CURSOR_EDGE_SQUISH_MAX * squishX.coerceIn(0f, 1f)))
            .coerceIn(CURSOR_DYNAMICS_MIN_SCALE, CURSOR_DYNAMICS_MAX_SCALE)

    val renderScaleY: Float
        get() = (scale * (1f - CURSOR_EDGE_SQUISH_MAX * squishY.coerceIn(0f, 1f)))
            .coerceIn(CURSOR_DYNAMICS_MIN_SCALE, CURSOR_DYNAMICS_MAX_SCALE)

    val renderAngleDeg: Float
        get() = (bankDeg + shakeDeg).coerceIn(-CURSOR_DYNAMICS_MAX_ANGLE_DEG, CURSOR_DYNAMICS_MAX_ANGLE_DEG)

    val isIdentity: Boolean
        get() = shakeElapsedSec < 0f &&
            kotlin.math.abs(renderScaleX - 1f) < 0.001f &&
            kotlin.math.abs(renderScaleY - 1f) < 0.001f &&
            kotlin.math.abs(renderAngleDeg) < 0.02f

    fun triggerClickPeck() {
        if (scaleVel > -4.9f) {
            scaleVel = -4.9f
        }
    }

    fun triggerLatchPop(fromCharge: Boolean) {
        val targetVel = if (fromCharge) 1.4f else 0.9f
        if (scaleVel < targetVel) {
            scaleVel = targetVel
        }
    }

    fun triggerBlockedShake() {
        shakeElapsedSec = 0f
        shakeDeg = 0f
    }

    fun isSettled(
        targetScale: Float,
        targetBankDeg: Float,
        targetSquishX: Float,
        targetSquishY: Float,
    ): Boolean =
        shakeElapsedSec < 0f &&
            kotlin.math.abs(scale - targetScale) < 0.0015f &&
            kotlin.math.abs(scaleVel) < 0.01f &&
            kotlin.math.abs(bankDeg - targetBankDeg) < 0.04f &&
            kotlin.math.abs(bankVelDeg) < 0.4f &&
            kotlin.math.abs(squishX - targetSquishX) < 0.003f &&
            kotlin.math.abs(squishVelX) < 0.02f &&
            kotlin.math.abs(squishY - targetSquishY) < 0.003f &&
            kotlin.math.abs(squishVelY) < 0.02f

    fun snapTo(
        targetScale: Float,
        targetBankDeg: Float,
        targetSquishX: Float,
        targetSquishY: Float,
    ) {
        scale = targetScale.coerceIn(CURSOR_DYNAMICS_MIN_SCALE, CURSOR_DYNAMICS_MAX_SCALE)
        scaleVel = 0f
        bankDeg = targetBankDeg.coerceIn(-CURSOR_DYNAMICS_MAX_BANK_DEG, CURSOR_DYNAMICS_MAX_BANK_DEG)
        bankVelDeg = 0f
        squishX = targetSquishX.coerceIn(0f, 1f)
        squishVelX = 0f
        squishY = targetSquishY.coerceIn(0f, 1f)
        squishVelY = 0f
        shakeElapsedSec = -1f
        shakeDeg = 0f
    }

    fun reset() {
        snapTo(1f, 0f, 0f, 0f)
    }
}

/**
 * 原地步进光标本体弹簧动力学（子步欧拉积分，近临界阻尼，适应 30–240Hz 任意 VRR 帧间隔，零堆分配）。
 */
internal fun stepCursorDynamicsInPlace(
    state: MutableCursorDynamicsState,
    targetScale: Float,
    targetBankDeg: Float,
    targetSquishX: Float,
    targetSquishY: Float,
    dtSec: Float,
) {
    val safeTargetScale = targetScale.coerceIn(CURSOR_DYNAMICS_MIN_SCALE, CURSOR_DYNAMICS_MAX_SCALE)
    val safeTargetBank = targetBankDeg.coerceIn(-CURSOR_DYNAMICS_MAX_BANK_DEG, CURSOR_DYNAMICS_MAX_BANK_DEG)
    val safeTargetSqX = targetSquishX.coerceIn(0f, 1f)
    val safeTargetSqY = targetSquishY.coerceIn(0f, 1f)

    val clampedDt = dtSec.coerceIn(0.001f, 0.040f)
    val subSteps = when {
        clampedDt > 0.032f -> 5
        clampedDt > 0.024f -> 4
        clampedDt > 0.016f -> 3
        clampedDt > 0.008f -> 2
        else -> 1
    }
    val stepDt = clampedDt / subSteps

    val scaleOmega = 18f
    val scaleZeta = 0.85f
    val scaleK = scaleOmega * scaleOmega
    val scaleC = 2f * scaleZeta * scaleOmega

    val bankOmega = 20f
    val bankZeta = 0.90f
    val bankK = bankOmega * bankOmega
    val bankC = 2f * bankZeta * bankOmega

    val squishOmega = 22f
    val squishZeta = 0.88f
    val squishK = squishOmega * squishOmega
    val squishC = 2f * squishZeta * squishOmega

    var scale = state.scale
    var scaleVel = state.scaleVel
    var bank = state.bankDeg
    var bankVel = state.bankVelDeg
    var sqX = state.squishX
    var sqVelX = state.squishVelX
    var sqY = state.squishY
    var sqVelY = state.squishVelY

    repeat(subSteps) {
        val aScale = scaleK * (safeTargetScale - scale) - scaleC * scaleVel
        scaleVel += aScale * stepDt
        scale += scaleVel * stepDt
        if (scale < CURSOR_DYNAMICS_MIN_SCALE) {
            scale = CURSOR_DYNAMICS_MIN_SCALE
            if (scaleVel < 0f) scaleVel = 0f
        } else if (scale > CURSOR_DYNAMICS_MAX_SCALE) {
            scale = CURSOR_DYNAMICS_MAX_SCALE
            if (scaleVel > 0f) scaleVel = 0f
        }

        val aBank = bankK * (safeTargetBank - bank) - bankC * bankVel
        bankVel += aBank * stepDt
        bank = (bank + bankVel * stepDt).coerceIn(-CURSOR_DYNAMICS_MAX_BANK_DEG, CURSOR_DYNAMICS_MAX_BANK_DEG)

        val aSqX = squishK * (safeTargetSqX - sqX) - squishC * sqVelX
        sqVelX += aSqX * stepDt
        sqX = (sqX + sqVelX * stepDt).coerceIn(0f, 1.1f)

        val aSqY = squishK * (safeTargetSqY - sqY) - squishC * sqVelY
        sqVelY += aSqY * stepDt
        sqY = (sqY + sqVelY * stepDt).coerceIn(0f, 1.1f)
    }

    state.scale = scale
    state.scaleVel = scaleVel
    state.bankDeg = bank
    state.bankVelDeg = bankVel
    state.squishX = sqX.coerceIn(0f, 1f)
    state.squishVelX = sqVelX
    state.squishY = sqY.coerceIn(0f, 1f)
    state.squishVelY = sqVelY

    if (state.shakeElapsedSec >= 0f) {
        val nextElapsed = state.shakeElapsedSec + clampedDt
        if (nextElapsed >= CURSOR_BLOCKED_SHAKE_DURATION_SEC) {
            state.shakeElapsedSec = -1f
            state.shakeDeg = 0f
        } else {
            state.shakeElapsedSec = nextElapsed
            state.shakeDeg = computeCursorBlockedShakeDeg(nextElapsed)
        }
    }
}

internal const val CURSOR_EDGE_NONE = 0
internal const val CURSOR_EDGE_LEFT = 1 shl 0
internal const val CURSOR_EDGE_RIGHT = 1 shl 1
internal const val CURSOR_EDGE_TOP = 1 shl 2
internal const val CURSOR_EDGE_BOTTOM = 1 shl 3
internal const val CURSOR_EDGE_REARM_DISTANCE_DP = 14f
internal const val CURSOR_EDGE_HAPTIC_COOLDOWN_MS = 180L

/**
 * 屏幕四边撞边触觉迟滞冷却状态机（零分配）：
 * - 同一轴首次触碰边界触发一次微刻度（返回非 0 边缘掩码）；
 * - 贴边滑动或微颤绝不连续重复触发；
 * - 同一轴必须离开边界至少 [rearmDistanceDp] (14dp) 且距上次触发 >= [cooldownMs] (180ms) 后才重新武装。
 */
internal class CursorEdgeHapticTracker(
    private val rearmDistanceDp: Float = CURSOR_EDGE_REARM_DISTANCE_DP,
    private val cooldownMs: Long = CURSOR_EDGE_HAPTIC_COOLDOWN_MS,
) {
    var leftArmed: Boolean = true
        private set
    var rightArmed: Boolean = true
        private set
    var topArmed: Boolean = true
        private set
    var bottomArmed: Boolean = true
        private set

    private var lastXTriggerMs: Long = -1L
    private var lastYTriggerMs: Long = -1L

    fun syncInitialPosition(x: Float, y: Float, maxX: Float, maxY: Float) {
        val edgeEps = 0.5f
        leftArmed = maxX > 1f && x > edgeEps
        rightArmed = maxX > 1f && x < maxX - edgeEps
        topArmed = maxY > 1f && y > edgeEps
        bottomArmed = maxY > 1f && y < maxY - edgeEps
    }

    fun reset() {
        leftArmed = true
        rightArmed = true
        topArmed = true
        bottomArmed = true
        lastXTriggerMs = -1L
        lastYTriggerMs = -1L
    }

    fun onCursorMoved(
        x: Float,
        y: Float,
        maxX: Float,
        maxY: Float,
        density: Float,
        nowMs: Long,
    ): Int {
        if (!x.isFinite() || !y.isFinite() || maxX <= 1f || maxY <= 1f) return CURSOR_EDGE_NONE
        val safeDensity = density.coerceAtLeast(1f)
        val rearmPxX = minOf(rearmDistanceDp * safeDensity, maxX * 0.4f)
        val rearmPxY = minOf(rearmDistanceDp * safeDensity, maxY * 0.4f)
        val edgeEps = 0.5f

        var triggered = CURSOR_EDGE_NONE

        if (x >= rearmPxX) leftArmed = true
        if (x <= maxX - rearmPxX) rightArmed = true

        if (x <= edgeEps) {
            if (leftArmed && (lastXTriggerMs < 0L || nowMs - lastXTriggerMs >= cooldownMs)) {
                triggered = triggered or CURSOR_EDGE_LEFT
                lastXTriggerMs = nowMs
            }
            leftArmed = false
        } else if (x >= maxX - edgeEps) {
            if (rightArmed && (lastXTriggerMs < 0L || nowMs - lastXTriggerMs >= cooldownMs)) {
                triggered = triggered or CURSOR_EDGE_RIGHT
                lastXTriggerMs = nowMs
            }
            rightArmed = false
        }

        if (y >= rearmPxY) topArmed = true
        if (y <= maxY - rearmPxY) bottomArmed = true

        if (y <= edgeEps) {
            if (topArmed && (lastYTriggerMs < 0L || nowMs - lastYTriggerMs >= cooldownMs)) {
                triggered = triggered or CURSOR_EDGE_TOP
                lastYTriggerMs = nowMs
            }
            topArmed = false
        } else if (y >= maxY - edgeEps) {
            if (bottomArmed && (lastYTriggerMs < 0L || nowMs - lastYTriggerMs >= cooldownMs)) {
                triggered = triggered or CURSOR_EDGE_BOTTOM
                lastYTriggerMs = nowMs
            }
            bottomArmed = false
        }

        return triggered
    }
}

// ───────────────────────── 悬浮球环形快捷工具栏 ─────────────────────────

enum class BallRadialInteractionMode(val id: String) {
    /** 混合模式（默认）：既支持弹出后点按，也支持重按/长按弹出后直接划选松手触发。 */
    HYBRID("hybrid"),

    /** 纯弹出点按模式：触发后保持展开，等待点按图标执行。 */
    TAP_ONLY("tap_only"),

    /** 纯按住划选（Pie Control）模式：按住弹出后划向图标松手直达，回中心松手取消；非按压手势触发时自动兼容点按。 */
    DRAG_ONLY("drag_only"),
    ;

    companion object {
        fun fromId(id: String?): BallRadialInteractionMode =
            entries.firstOrNull { it.id == id } ?: HYBRID
    }
}

internal const val BALL_RADIAL_SLOT_MIN = 3
internal const val BALL_RADIAL_SLOT_MAX = 8
internal const val BALL_RADIAL_SLOT_DEFAULT_COUNT = 6
internal const val BALL_RADIAL_RADIUS_MIN_DP = 52
internal const val BALL_RADIAL_RADIUS_MAX_DP = 140
internal const val BALL_RADIAL_RADIUS_DEFAULT_DP = 96
internal const val BALL_RADIAL_BUTTON_SIZE_DP = 46
internal const val BALL_RADIAL_BUTTON_MIN_DP = 38
internal const val BALL_RADIAL_OPACITY_MIN_PERCENT = 20
internal const val BALL_RADIAL_OPACITY_MAX_PERCENT = 100
internal const val BALL_RADIAL_OPACITY_DEFAULT_PERCENT = 95
internal const val BALL_RADIAL_DISMISS_DURATION_MS = 210L

/** 当用户调小展开半径（< 76dp）时平滑收紧卫星按钮直径（46dp -> 38dp），保证 6–8 槽位在小半径下仍紧凑且零重叠。 */
internal fun resolveBallRadialButtonSizeDp(radiusDp: Int): Int {
    if (radiusDp >= 76) return BALL_RADIAL_BUTTON_SIZE_DP
    val t = ((radiusDp - BALL_RADIAL_RADIUS_MIN_DP).toFloat() / (76 - BALL_RADIAL_RADIUS_MIN_DP)).coerceIn(0f, 1f)
    return kotlin.math.round(BALL_RADIAL_BUTTON_MIN_DP + (BALL_RADIAL_BUTTON_SIZE_DP - BALL_RADIAL_BUTTON_MIN_DP) * t).toInt()
}

/** 按展开半径自适应按钮最小间距（4dp..8dp），小半径更紧凑、大半径更舒展。 */
internal fun resolveBallRadialMinGapDp(radiusDp: Int): Int {
    if (radiusDp >= 84) return 8
    if (radiusDp <= 56) return 4
    val t = ((radiusDp - 56).toFloat() / (84 - 56)).coerceIn(0f, 1f)
    return kotlin.math.round(4f + 4f * t).toInt()
}

internal val BALL_RADIAL_DEFAULT_SLOTS: List<PadAction> = listOf(
    PadAction.FLASHLIGHT,
    PadAction.SCREENSHOT,
    PadAction.ROTATION_CONTROL,
    PadAction.VOLUME_PANEL,
    PadAction.LOCK_SCREEN,
    PadAction.QUICK_SETTINGS,
    PadAction.MEDIA_PLAY_PAUSE,
    PadAction.MINIMIZE,
)

/**
 * 屏幕方向控制环形菜单的 6 个方位动作（顺时针自 12 点钟方向排布：正竖居上、倒竖居下、左横居左上、右横居右上、四向/默认居下两侧）。
 */
internal val BALL_ROTATION_RADIAL_ACTIONS: List<PadAction> = listOf(
    PadAction.ROTATE_PORTRAIT,
    PadAction.ROTATE_REVERSE_LANDSCAPE,
    PadAction.ROTATE_FULL_SENSOR,
    PadAction.ROTATE_REVERSE_PORTRAIT,
    PadAction.ROTATE_SYSTEM,
    PadAction.ROTATE_LANDSCAPE,
)

internal fun rotationLockModeForAction(action: PadAction): ScreenRotationLockMode? = when (action) {
    PadAction.ROTATE_PORTRAIT -> ScreenRotationLockMode.PORTRAIT
    PadAction.ROTATE_LANDSCAPE -> ScreenRotationLockMode.LANDSCAPE
    PadAction.ROTATE_REVERSE_LANDSCAPE -> ScreenRotationLockMode.REVERSE_LANDSCAPE
    PadAction.ROTATE_REVERSE_PORTRAIT -> ScreenRotationLockMode.REVERSE_PORTRAIT
    PadAction.ROTATE_FULL_SENSOR -> ScreenRotationLockMode.FULL_SENSOR
    PadAction.ROTATE_SYSTEM -> ScreenRotationLockMode.SYSTEM
    else -> null
}

internal fun isBallRadialMenuAction(action: PadAction): Boolean =
    action == PadAction.QUICK_TOOLS || action == PadAction.ROTATION_CONTROL

internal fun isBallRadialRepeatableAction(action: PadAction): Boolean = when (action) {
    PadAction.VOLUME_UP,
    PadAction.VOLUME_DOWN,
    PadAction.VOLUME_MUTE,
    PadAction.MEDIA_PREVIOUS,
    PadAction.MEDIA_PLAY_PAUSE,
    PadAction.MEDIA_NEXT,
    PadAction.PAGE_UP,
    PadAction.PAGE_DOWN,
    PadAction.PAGE_LEFT,
    PadAction.PAGE_RIGHT,
    PadAction.ROTATE_CLOCKWISE -> true
    else -> false
}

internal data class RadialMenuItemLayout(
    val index: Int,
    val centerX: Float,
    val centerY: Float,
    val angleDeg: Float,
    val ringIndex: Int,
)

internal data class RadialMenuLayout(
    val originX: Float,
    val originY: Float,
    val items: List<RadialMenuItemLayout>,
    val isFullCircle: Boolean,
    val spanDeg: Float,
)

private data class RadialValidArc(
    val hasValid: Boolean,
    val isFullCircle: Boolean,
    val startDeg: Float,
    val endDeg: Float,
) {
    val spanDeg: Float
        get() = if (!hasValid) 0f else (endDeg - startDeg).coerceAtLeast(0f)
}

private fun normalizeRadialAngleDeg(deg: Float): Float {
    var a = deg % 360f
    if (a > 180f) a -= 360f
    if (a <= -180f) a += 360f
    return if (a == -0f) 0f else a
}

private fun radialAngularDistanceDeg(a: Float, b: Float): Float {
    var diff = (a - b) % 360f
    if (diff > 180f) diff -= 360f
    if (diff <= -180f) diff += 360f
    return kotlin.math.abs(diff)
}

private fun findLongestValidRadialArc(
    ox: Float,
    oy: Float,
    radius: Float,
    minX: Float,
    maxX: Float,
    minY: Float,
    maxY: Float,
): RadialValidArc {
    if (!radius.isFinite() || radius <= 0f) {
        return RadialValidArc(hasValid = false, isFullCircle = false, startDeg = 0f, endDeg = 0f)
    }
    val valid = BooleanArray(360)
    var validCount = 0
    for (deg in 0 until 360) {
        val rad = Math.toRadians(deg.toDouble())
        val x = ox + radius * kotlin.math.cos(rad).toFloat()
        val y = oy + radius * kotlin.math.sin(rad).toFloat()
        if (x >= minX && x <= maxX && y >= minY && y <= maxY) {
            valid[deg] = true
            validCount++
        }
    }
    if (validCount == 360) {
        return RadialValidArc(hasValid = true, isFullCircle = true, startDeg = 0f, endDeg = 360f)
    }
    if (validCount == 0) {
        return RadialValidArc(hasValid = false, isFullCircle = false, startDeg = 0f, endDeg = 0f)
    }
    var firstFalse = 0
    while (firstFalse < 360 && valid[firstFalse]) {
        firstFalse++
    }
    var bestStart = 0
    var bestLen = 0
    var curStart = -1
    var curLen = 0
    for (step in 1..360) {
        val deg = (firstFalse + step) % 360
        if (valid[deg]) {
            if (curLen == 0) curStart = deg
            curLen++
            if (curLen > bestLen) {
                bestLen = curLen
                bestStart = curStart
            }
        } else {
            curLen = 0
        }
    }
    return RadialValidArc(
        hasValid = bestLen > 0,
        isFullCircle = false,
        startDeg = bestStart.toFloat(),
        endDeg = (bestStart + bestLen - 1).toFloat(),
    )
}

/**
 * 自适应无重叠环形快捷工具栏布局求解器：
 * - 屏幕中央展开为完整 360° 圆环（从 12 点钟方向顺时针排列）；
 * - 贴近四边时自动收敛为向内张开的舒适扇弧，且槽位 1 始终靠近上方；
 * - 贴近四角或槽位密集时自动升级为同心双环/多环错层，保证所有图标严格留在安全区内且零重叠。
 */
internal fun computeRadialMenuLayout(
    originX: Float,
    originY: Float,
    itemCount: Int,
    radiusPx: Float,
    buttonSizePx: Float,
    minGapPx: Float,
    screenW: Int,
    screenH: Int,
    edgeMarginPx: Float,
    topSafeMarginPx: Float,
    bottomSafeMarginPx: Float,
): RadialMenuLayout {
    if (itemCount <= 0 || screenW <= 0 || screenH <= 0) {
        return RadialMenuLayout(originX, originY, emptyList(), isFullCircle = false, spanDeg = 0f)
    }

    val safeButton = buttonSizePx.coerceAtLeast(1f)
    val safeGap = minGapPx.coerceAtLeast(0f)
    val halfBtn = safeButton * 0.5f
    val minX = edgeMarginPx + halfBtn
    val maxX = (screenW - edgeMarginPx - halfBtn).coerceAtLeast(minX)
    val minY = topSafeMarginPx + halfBtn
    val maxY = (screenH - bottomSafeMarginPx - halfBtn).coerceAtLeast(minY)

    val safeOriginX = originX.coerceIn(edgeMarginPx, (screenW - edgeMarginPx).coerceAtLeast(edgeMarginPx))
    val safeOriginY = originY.coerceIn(topSafeMarginPx, (screenH - bottomSafeMarginPx).coerceAtLeast(topSafeMarginPx))
    val minCenterDist = safeButton + safeGap
    val baseRadius = radiusPx.coerceAtLeast(safeButton * 0.6f)

    fun minStepDegForRadius(r: Float): Float {
        val ratio = (minCenterDist / (2f * r)).coerceIn(0f, 1f)
        return if (ratio >= 1f) {
            180f
        } else {
            Math.toDegrees(2.0 * kotlin.math.asin(ratio.toDouble())).toFloat()
        }
    }

    val arc0 = findLongestValidRadialArc(safeOriginX, safeOriginY, baseRadius, minX, maxX, minY, maxY)
    if (arc0.isFullCircle) {
        val neededFullR = if (itemCount <= 1) {
            baseRadius
        } else {
            (minCenterDist / (2.0 * kotlin.math.sin(kotlin.math.PI / itemCount))).toFloat()
        }
        val maxFullR = minOf(
            safeOriginX - minX,
            maxX - safeOriginX,
            safeOriginY - minY,
            maxY - safeOriginY,
        ).coerceAtLeast(0f)
        if (neededFullR <= maxFullR + 0.5f) {
            val effR = maxOf(baseRadius, neededFullR).coerceAtMost(maxFullR)
            val step = 360f / itemCount
            val items = List(itemCount) { i ->
                val rawDeg = -90f + i * step
                val rad = Math.toRadians(rawDeg.toDouble())
                val cx = (safeOriginX + effR * kotlin.math.cos(rad).toFloat()).coerceIn(minX, maxX)
                val cy = (safeOriginY + effR * kotlin.math.sin(rad).toFloat()).coerceIn(minY, maxY)
                RadialMenuItemLayout(
                    index = i,
                    centerX = cx,
                    centerY = cy,
                    angleDeg = normalizeRadialAngleDeg(rawDeg),
                    ringIndex = 0,
                )
            }
            return RadialMenuLayout(
                originX = safeOriginX,
                originY = safeOriginY,
                items = items,
                isFullCircle = true,
                spanDeg = 360f,
            )
        }
    }

    val placed = ArrayList<RadialMenuItemLayout>(itemCount)
    var remaining = itemCount
    var ringIdx = 0
    var firstRingSpan = arc0.spanDeg
    var startRadius = baseRadius

    if (!arc0.hasValid) {
        val minReachR = kotlin.math.hypot(halfBtn, halfBtn) + safeGap + 2f
        if (minReachR > startRadius) {
            startRadius = minReachR
        }
    }

    while (remaining > 0 && ringIdx <= 6) {
        val r = startRadius + ringIdx * minCenterDist
        val arc = if (ringIdx == 0 && r == baseRadius) {
            arc0
        } else {
            findLongestValidRadialArc(safeOriginX, safeOriginY, r, minX, maxX, minY, maxY)
        }
        if (!arc.hasValid) {
            break
        }
        if (ringIdx == 0) {
            firstRingSpan = arc.spanDeg
        }
        val stepDeg = minStepDegForRadius(r).coerceAtLeast(1f)
        val capacity = if (arc.isFullCircle) {
            kotlin.math.floor(360.0 / stepDeg).toInt().coerceAtLeast(1)
        } else if (arc.spanDeg <= 0f) {
            1
        } else {
            (kotlin.math.floor((arc.spanDeg / stepDeg).toDouble()).toInt() + 1).coerceAtLeast(1)
        }
        val countOnRing = minOf(remaining, capacity)
        if (arc.isFullCircle) {
            val step = 360f / countOnRing
            for (k in 0 until countOnRing) {
                val rawDeg = -90f + k * step
                val rad = Math.toRadians(rawDeg.toDouble())
                val cx = (safeOriginX + r * kotlin.math.cos(rad).toFloat()).coerceIn(minX, maxX)
                val cy = (safeOriginY + r * kotlin.math.sin(rad).toFloat()).coerceIn(minY, maxY)
                placed += RadialMenuItemLayout(
                    index = placed.size,
                    centerX = cx,
                    centerY = cy,
                    angleDeg = normalizeRadialAngleDeg(rawDeg),
                    ringIndex = ringIdx,
                )
            }
        } else {
            val arcMid = (arc.startDeg + arc.endDeg) * 0.5f
            val midRad = Math.toRadians(arcMid.toDouble())
            val reverseOrder = kotlin.math.cos(midRad).toFloat() < 0f
            val desiredStep = maxOf(stepDeg * 1.28f, 44f)
            val effectiveSpan = if (countOnRing <= 1) {
                0f
            } else {
                minOf(arc.spanDeg, (countOnRing - 1) * desiredStep)
            }
            val lowDeg = arcMid - effectiveSpan * 0.5f
            val highDeg = arcMid + effectiveSpan * 0.5f
            for (k in 0 until countOnRing) {
                val rawDeg = if (countOnRing == 1) {
                    arcMid
                } else {
                    val t = k.toFloat() / (countOnRing - 1)
                    if (reverseOrder) highDeg - t * effectiveSpan else lowDeg + t * effectiveSpan
                }
                val rad = Math.toRadians(rawDeg.toDouble())
                val cx = (safeOriginX + r * kotlin.math.cos(rad).toFloat()).coerceIn(minX, maxX)
                val cy = (safeOriginY + r * kotlin.math.sin(rad).toFloat()).coerceIn(minY, maxY)
                placed += RadialMenuItemLayout(
                    index = placed.size,
                    centerX = cx,
                    centerY = cy,
                    angleDeg = normalizeRadialAngleDeg(rawDeg),
                    ringIndex = ringIdx,
                )
            }
        }
        remaining -= countOnRing
        ringIdx++
    }

    if (remaining > 0) {
        // 极端小屏兜底：在安全区内网格排布剩余槽位并执行确定性两两排斥，保证不越界不重叠
        val xs = FloatArray(itemCount)
        val ys = FloatArray(itemCount)
        val rings = IntArray(itemCount)
        for (i in placed.indices) {
            xs[i] = placed[i].centerX
            ys[i] = placed[i].centerY
            rings[i] = placed[i].ringIndex
        }
        val fallbackRing = maxOf(1, ringIdx)
        val availW = (maxX - minX).coerceAtLeast(1f)
        val availH = (maxY - minY).coerceAtLeast(1f)
        for (k in 0 until remaining) {
            val idx = placed.size + k
            val frac = (k + 1).toFloat() / (remaining + 1)
            xs[idx] = (minX + availW * frac).coerceIn(minX, maxX)
            ys[idx] = (minY + availH * (0.35f + 0.3f * (k % 2))).coerceIn(minY, maxY)
            rings[idx] = fallbackRing
        }
        repeat(40) {
            var moved = false
            for (i in 0 until itemCount) {
                for (j in i + 1 until itemCount) {
                    val dx = xs[j] - xs[i]
                    val dy = ys[j] - ys[i]
                    val d = kotlin.math.hypot(dx, dy)
                    if (d < minCenterDist) {
                        val push = (minCenterDist - d) * 0.52f
                        val ux = if (d > 1e-3f) dx / d else 1f
                        val uy = if (d > 1e-3f) dy / d else 0f
                        xs[i] = (xs[i] - ux * push).coerceIn(minX, maxX)
                        ys[i] = (ys[i] - uy * push).coerceIn(minY, maxY)
                        xs[j] = (xs[j] + ux * push).coerceIn(minX, maxX)
                        ys[j] = (ys[j] + uy * push).coerceIn(minY, maxY)
                        moved = true
                    }
                }
            }
            if (!moved) return@repeat
        }
        placed.clear()
        for (i in 0 until itemCount) {
            val ang = Math.toDegrees(kotlin.math.atan2((ys[i] - safeOriginY).toDouble(), (xs[i] - safeOriginX).toDouble())).toFloat()
            placed += RadialMenuItemLayout(
                index = i,
                centerX = xs[i],
                centerY = ys[i],
                angleDeg = normalizeRadialAngleDeg(ang),
                ringIndex = rings[i],
            )
        }
    }

    return RadialMenuLayout(
        originX = safeOriginX,
        originY = safeOriginY,
        items = placed,
        isFullCircle = false,
        spanDeg = firstRingSpan.coerceIn(0f, 360f),
    )
}

/**
 * 环形快捷工具栏划选（Pie Control）命中检测：
 * 1. 中心死区内返回 -1（松手取消 / 混合模式转点按）；
 * 2. 优先直接命中圆形按钮本体（确保同心双环下直指命中零歧义）；
 * 3. 在外沿捕获半径内支持沿射线方向外滑盲选，角度接近（<= 8°）时按距图标中心距离优选内外环。
 */
internal fun hitTestRadialMenuItem(
    touchX: Float,
    touchY: Float,
    layout: RadialMenuLayout,
    cancelDeadzonePx: Float,
    buttonHitRadiusPx: Float,
    outerCaptureRadiusPx: Float,
): Int {
    if (layout.items.isEmpty() || !touchX.isFinite() || !touchY.isFinite()) return -1
    val dx = touchX - layout.originX
    val dy = touchY - layout.originY
    val distFromOrigin = kotlin.math.hypot(dx, dy)
    if (!distFromOrigin.isFinite() || distFromOrigin < cancelDeadzonePx) return -1

    // Step 1: 优先直接圆形按钮命中
    var directIdx = -1
    var minDirectDist = Float.MAX_VALUE
    for (item in layout.items) {
        val d = kotlin.math.hypot(touchX - item.centerX, touchY - item.centerY)
        if (d < minDirectDist) {
            minDirectDist = d
            directIdx = item.index
        }
    }
    if (directIdx >= 0 && minDirectDist <= buttonHitRadiusPx) {
        return directIdx
    }

    // Step 2: 外沿射线扇区捕获
    if (distFromOrigin > outerCaptureRadiusPx) return -1
    val touchAngleDeg = Math.toDegrees(kotlin.math.atan2(dy.toDouble(), dx.toDouble())).toFloat()
    val maxSectorHalfDeg = (
        if (layout.isFullCircle) {
            180f / layout.items.size
        } else {
            maxOf(26f, layout.spanDeg / (2f * layout.items.size) + 12f)
        }
        ).coerceAtMost(48f)

    var bestAngleDiff = Float.MAX_VALUE
    for (item in layout.items) {
        val diff = radialAngularDistanceDeg(touchAngleDeg, item.angleDeg)
        if (diff <= maxSectorHalfDeg && diff < bestAngleDiff) {
            bestAngleDiff = diff
        }
    }
    if (bestAngleDiff > maxSectorHalfDeg) return -1

    var bestIdx = -1
    var bestEuclid = Float.MAX_VALUE
    var bestTieAng = Float.MAX_VALUE
    val tieWindowDeg = bestAngleDiff + 8f
    for (item in layout.items) {
        val diff = radialAngularDistanceDeg(touchAngleDeg, item.angleDeg)
        if (diff <= maxSectorHalfDeg && diff <= tieWindowDeg) {
            val euclid = kotlin.math.hypot(touchX - item.centerX, touchY - item.centerY)
            if (euclid < bestEuclid - 0.5f || (kotlin.math.abs(euclid - bestEuclid) <= 0.5f && diff < bestTieAng)) {
                bestEuclid = euclid
                bestTieAng = diff
                bestIdx = item.index
            }
        }
    }
    return bestIdx
}

internal data class RadialMenuWindowBounds(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
)

/**
 * 计算环形快捷工具栏紧凑局部悬浮窗的屏幕包围盒：
 * 仅包裹中心环与各环形按钮（含可选微标签及阴影/悬停放大余量），不覆盖全屏、不拦截屏幕其余区域的交互。
 */
internal fun computeRadialMenuWindowBounds(
    layout: RadialMenuLayout,
    hubSizePx: Int,
    buttonSizePx: Int,
    itemContainerWidthPx: Int,
    showLabels: Boolean,
    labelHeightPx: Int,
    labelGapPx: Int,
    bottomLabelFlipMarginPx: Int,
    shadowPadPx: Int,
    screenW: Int,
    screenH: Int,
): RadialMenuWindowBounds {
    val halfHub = hubSizePx * 0.5f
    var minX = layout.originX - halfHub
    var maxX = layout.originX + halfHub
    var minY = layout.originY - halfHub
    var maxY = layout.originY + halfHub

    val halfContainerW = maxOf(buttonSizePx, itemContainerWidthPx) * 0.5f
    val halfBtn = buttonSizePx * 0.5f
    val labelExtra = if (showLabels) (labelGapPx + labelHeightPx).toFloat() else 0f

    for (item in layout.items) {
        val labelAbove = showLabels && (item.centerY + halfBtn + labelExtra > screenH - bottomLabelFlipMarginPx)
        val itemLeft = item.centerX - halfContainerW
        val itemRight = item.centerX + halfContainerW
        val itemTop = item.centerY - halfBtn - if (labelAbove) labelExtra else 0f
        val itemBottom = item.centerY + halfBtn + if (labelAbove) 0f else labelExtra
        if (itemLeft < minX) minX = itemLeft
        if (itemRight > maxX) maxX = itemRight
        if (itemTop < minY) minY = itemTop
        if (itemBottom > maxY) maxY = itemBottom
    }

    val safeScreenW = screenW.coerceAtLeast(1)
    val safeScreenH = screenH.coerceAtLeast(1)
    val left = kotlin.math.floor((minX - shadowPadPx).toDouble()).toInt().coerceIn(0, safeScreenW - 1)
    val top = kotlin.math.floor((minY - shadowPadPx).toDouble()).toInt().coerceIn(0, safeScreenH - 1)
    val right = kotlin.math.ceil((maxX + shadowPadPx).toDouble()).toInt().coerceIn(left + 1, safeScreenW)
    val bottom = kotlin.math.ceil((maxY + shadowPadPx).toDouble()).toInt().coerceIn(top + 1, safeScreenH)
    return RadialMenuWindowBounds(
        left = left,
        top = top,
        width = right - left,
        height = bottom - top,
    )
}

/**
 * 计算环形工具栏划选状态提示胶囊的屏幕左上角坐标（独立不可触控浮窗）：
 * 优先紧贴环形包围盒正上方 [gapPx] 处，空间不足时翻转至包围盒正下方，水平居中于包围盒并钳制在屏幕安全边距内。
 */
internal fun computeRadialTitlePillPosition(
    menuBounds: RadialMenuWindowBounds,
    pillW: Int,
    pillH: Int,
    screenW: Int,
    screenH: Int,
    gapPx: Int,
    edgeMarginPx: Int,
    topSafeMarginPx: Int,
): PanelPosition {
    val maxX = (screenW - pillW - edgeMarginPx).coerceAtLeast(edgeMarginPx)
    val maxY = (screenH - pillH - edgeMarginPx).coerceAtLeast(edgeMarginPx)
    val centerX = menuBounds.left + menuBounds.width / 2
    val x = (centerX - pillW / 2).coerceIn(edgeMarginPx, maxX)
    val aboveY = menuBounds.top - pillH - gapPx
    val belowY = menuBounds.top + menuBounds.height + gapPx
    val y = if (aboveY >= topSafeMarginPx) {
        aboveY.coerceAtMost(maxY)
    } else if (belowY <= maxY) {
        belowY.coerceAtLeast(topSafeMarginPx)
    } else {
        aboveY.coerceIn(topSafeMarginPx, maxY)
    }
    return PanelPosition(x, y)
}

/**
 * 仅在划选态且手指正悬停/滑向某个有效环形动作按钮时显示顶部动作标题浮窗；
 * 展开初始态、回到中心死区或滑出捕获区（hoveredIndex == -1）时一律不显示，避免「回中心取消」冗余弹窗干扰视觉。
 */
internal fun shouldShowRadialTitlePill(
    dragPrompt: Boolean,
    hoveredIndex: Int,
    actionCount: Int,
): Boolean = dragPrompt && hoveredIndex in 0 until actionCount

internal data class RadialSlotPreviewItem(
    val index: Int,
    val centerX: Float,
    val centerY: Float,
    val angleDeg: Float,
    val buttonLeft: Int,
    val buttonTop: Int,
    val labelLeft: Int,
    val labelTop: Int,
)

internal data class RadialSlotPreviewLayout(
    val widthPx: Int,
    val heightPx: Int,
    val centerX: Float,
    val centerY: Float,
    val orbitRadiusPx: Float,
    val hubSizePx: Int,
    val buttonSizePx: Int,
    val labelWidthPx: Int,
    val labelHeightPx: Int,
    val labelGapPx: Int,
    val items: List<RadialSlotPreviewItem>,
)

/**
 * 设置页环形菜单槽位可视化缩略图的确定性几何布局求解器：
 * - 槽位严格从 12 点钟方向（-90°）起顺时针均匀排布，与真实环形快捷工具栏 [computeRadialMenuLayout] 一致；
 * - 按可用宽度与字号自适应缩放按钮直径、中心悬浮球圆盘及轨道半径，确保 3..8 槽位在窄屏与大字号下均零重叠、不裁切。
 */
internal fun computeRadialSlotPreviewLayout(
    slotCount: Int,
    availableWidthPx: Int,
    density: Float,
    labelHeightPx: Int,
): RadialSlotPreviewLayout {
    val count = slotCount.coerceIn(BALL_RADIAL_SLOT_MIN, BALL_RADIAL_SLOT_MAX)
    val d = if (density.isFinite() && density > 0f) density else 1f
    val minAvailW = (180f * d).roundToInt()
    val availW = availableWidthPx.coerceAtLeast(minAvailW)
    val sidePad = (4f * d).roundToInt().coerceAtLeast(2)
    val vertPad = (6f * d).roundToInt().coerceAtLeast(4)

    val widthScale = (availW / (296f * d)).coerceIn(0.78f, 1f)
    val buttonSizePx = (44f * d * widthScale).roundToInt().coerceIn((36f * d).roundToInt(), (46f * d).roundToInt())
    val labelWidthPx = maxOf(
        buttonSizePx,
        (68f * d * widthScale).roundToInt().coerceIn((54f * d).roundToInt(), (72f * d).roundToInt()),
    )
    val labelGapPx = (3f * d).roundToInt().coerceAtLeast(2)
    val safeLabelH = labelHeightPx.coerceAtLeast((14f * d).roundToInt())
    val hubSizePx = (52f * d * widthScale).roundToInt().coerceIn((42f * d).roundToInt(), (54f * d).roundToInt())

    val halfBtn = buttonSizePx * 0.5f
    val halfHub = hubSizePx * 0.5f
    val halfItemW = maxOf(buttonSizePx, labelWidthPx) * 0.5f
    val maxOrbitR = (availW * 0.5f - halfItemW - sidePad).coerceAtLeast(buttonSizePx * 1.1f)

    val desiredR = when (count) {
        3, 4 -> 86f * d
        5, 6 -> 96f * d
        else -> 104f * d
    }
    val minButtonChordR = ((buttonSizePx + 10f * d) / (2.0 * kotlin.math.sin(kotlin.math.PI / count))).toFloat()
    val minHubClearR = halfHub + 8f * d + halfBtn + labelGapPx + safeLabelH
    val minLabelClearR = if (count >= 7) {
        (buttonSizePx + labelGapPx + safeLabelH + 3f * d) / 0.678f
    } else {
        0f
    }
    val orbitRadiusPx = maxOf(desiredR, minButtonChordR, minHubClearR, minLabelClearR).coerceAtMost(maxOrbitR)

    val stepDeg = 360f / count
    var minRelX = minOf(-orbitRadiusPx, -halfHub)
    var maxRelX = maxOf(orbitRadiusPx, halfHub)
    var minRelY = minOf(-orbitRadiusPx, -halfHub)
    var maxRelY = maxOf(orbitRadiusPx, halfHub)

    val rawCentersX = FloatArray(count)
    val rawCentersY = FloatArray(count)
    val rawAngles = FloatArray(count)
    for (i in 0 until count) {
        val deg = -90f + i * stepDeg
        val rad = Math.toRadians(deg.toDouble())
        val rx = orbitRadiusPx * kotlin.math.cos(rad).toFloat()
        val ry = orbitRadiusPx * kotlin.math.sin(rad).toFloat()
        rawCentersX[i] = rx
        rawCentersY[i] = ry
        rawAngles[i] = normalizeRadialAngleDeg(deg)
        minRelX = minOf(minRelX, rx - halfItemW)
        maxRelX = maxOf(maxRelX, rx + halfItemW)
        minRelY = minOf(minRelY, ry - halfBtn)
        maxRelY = maxOf(maxRelY, ry + halfBtn + labelGapPx + safeLabelH)
    }

    val halfSpanX = maxOf(-minRelX, maxRelX)
    val widthPx = kotlin.math.ceil((halfSpanX * 2f + sidePad * 2).toDouble()).toInt().coerceAtMost(availW)
    val centerX = widthPx * 0.5f
    val centerY = -minRelY + vertPad
    val baseHeightPx = kotlin.math.ceil((maxRelY - minRelY + vertPad * 2).toDouble()).toInt()

    val maxBtnLeft = (widthPx - buttonSizePx).coerceAtLeast(0)
    val maxLabelLeft = (widthPx - labelWidthPx).coerceAtLeast(0)
    val items = List(count) { i ->
        val cx = centerX + rawCentersX[i]
        val cy = centerY + rawCentersY[i]
        val btnLeft = (cx - halfBtn).roundToInt().coerceIn(0, maxBtnLeft)
        val btnTop = (cy - halfBtn).roundToInt().coerceAtLeast(0)
        val lblLeft = (cx - labelWidthPx * 0.5f).roundToInt().coerceIn(0, maxLabelLeft)
        val lblTop = btnTop + buttonSizePx + labelGapPx
        RadialSlotPreviewItem(
            index = i,
            centerX = cx,
            centerY = cy,
            angleDeg = rawAngles[i],
            buttonLeft = btnLeft,
            buttonTop = btnTop,
            labelLeft = lblLeft,
            labelTop = lblTop,
        )
    }
    val heightPx = maxOf(baseHeightPx, items.maxOf { it.labelTop + safeLabelH } + vertPad)

    return RadialSlotPreviewLayout(
        widthPx = widthPx,
        heightPx = heightPx,
        centerX = centerX,
        centerY = centerY,
        orbitRadiusPx = orbitRadiusPx,
        hubSizePx = hubSizePx,
        buttonSizePx = buttonSizePx,
        labelWidthPx = labelWidthPx,
        labelHeightPx = safeLabelH,
        labelGapPx = labelGapPx,
        items = items,
    )
}

/** 环形菜单收起动画单帧采样（位置收敛比例、缩放倍率与透明度倍率）。 */
internal data class RadialDismissFrame(
    val moveFraction: Float,
    val scaleFactor: Float,
    val alpha: Float,
)

/**
 * 零分配计算环形菜单单个按钮的收起动画帧，写入 [out] = `[moveFraction, scaleFactor, alpha]`：
 * - 未选中/取消项：带 24% 逆向错峰（末位先收、首位后收），使用强调缓入曲线向圆心加速收敛（scale 1 -> 0.34），
 *   前 32% 行程维持高不透明度，随后在贴近中心悬浮球前平滑消隐，彻底消除「瞬间消失」割裂感；
 * - 已选中触发项：立即在前 28% 做一次轻快的确认回弹（scale 1 -> 1.10、高不透明度定格），随后轻度向内收拢（0.32）并优雅缩隐（-> 0.52）。
 */
internal fun computeRadialDismissItemFrameInto(
    out: FloatArray,
    globalProgress: Float,
    index: Int,
    itemCount: Int,
    isSelected: Boolean,
) {
    val p = if (globalProgress.isFinite()) globalProgress.coerceIn(0f, 1f) else 1f
    if (isSelected) {
        if (p <= 0.28f) {
            val t = p / 0.28f
            val easeOut = 1f - (1f - t) * (1f - t)
            out[0] = 0f
            out[1] = 1f + 0.10f * easeOut
            out[2] = 1f
        } else {
            val t = ((p - 0.28f) / 0.72f).coerceIn(0f, 1f)
            val easeIn = t * t * (0.4f + 0.6f * t)
            val smooth = t * t * (3f - 2f * t)
            out[0] = 0.32f * easeIn
            out[1] = 1.10f + (0.52f - 1.10f) * smooth
            out[2] = (1f - smooth).coerceIn(0f, 1f)
        }
        return
    }

    val safeCount = itemCount.coerceAtLeast(1)
    val safeIdx = index.coerceIn(0, safeCount - 1)
    val maxStagger = 0.24f
    val local = if (safeCount <= 1) {
        p
    } else {
        val reverseRank = (safeCount - 1 - safeIdx).toFloat() / (safeCount - 1).toFloat()
        val start = reverseRank * maxStagger
        ((p - start) / (1f - maxStagger)).coerceIn(0f, 1f)
    }

    val easeIn = local * local * (0.4f + 0.6f * local)
    val move = easeIn
    val scale = 1f - 0.66f * easeIn
    val alpha = if (local <= 0.32f) {
        1f
    } else {
        val fadeT = ((local - 0.32f) / 0.68f).coerceIn(0f, 1f)
        (1f - fadeT * fadeT).coerceIn(0f, 1f)
    }
    out[0] = move
    out[1] = scale
    out[2] = alpha
}

internal fun computeRadialDismissItemFrame(
    globalProgress: Float,
    index: Int,
    itemCount: Int,
    isSelected: Boolean,
): RadialDismissFrame {
    val out = FloatArray(3)
    computeRadialDismissItemFrameInto(out, globalProgress, index, itemCount, isSelected)
    return RadialDismissFrame(moveFraction = out[0], scaleFactor = out[1], alpha = out[2])
}

/**
 * 零分配计算无悬浮球绑定时独立中心环的收起动画帧，写入 [out] = `[moveFraction, scaleFactor, alpha]`：
 * 前 35% 保持可见承接外围卫星收拢，后 65% 平滑收缩至 0.55× 并淡出至 0（`moveFraction` 同时驱动中心 `×` 由 45° 回旋至 0°）。
 */
internal fun computeRadialDismissHubFrameInto(
    out: FloatArray,
    globalProgress: Float,
) {
    val p = if (globalProgress.isFinite()) globalProgress.coerceIn(0f, 1f) else 1f
    if (p <= 0.35f) {
        out[0] = 0f
        out[1] = 1f
        out[2] = 1f
        return
    }
    val t = ((p - 0.35f) / 0.65f).coerceIn(0f, 1f)
    val smooth = t * t * (3f - 2f * t)
    out[0] = smooth
    out[1] = 1f - 0.45f * smooth
    out[2] = (1f - smooth).coerceIn(0f, 1f)
}

internal fun computeRadialDismissHubFrame(globalProgress: Float): RadialDismissFrame {
    val out = FloatArray(3)
    computeRadialDismissHubFrameInto(out, globalProgress)
    return RadialDismissFrame(moveFraction = out[0], scaleFactor = out[1], alpha = out[2])
}

/** 环形快捷工具栏完整配色与阴影衰减方案（纯 ARGB 与浮点比例，兼容 JVM 单元测试与运行时原地刷新）。 */
internal data class RadialMenuPalette(
    val buttonNormalFill: Int,
    val buttonNormalBorder: Int,
    val buttonNormalIconTint: Int,
    val buttonActiveFill: Int,
    val buttonActiveBorder: Int,
    val buttonActiveIconTint: Int,
    val buttonHoverFill: Int,
    val buttonHoverBorder: Int,
    val buttonHoverIconTint: Int,
    val rippleColor: Int,
    val labelFill: Int,
    val labelBorder: Int,
    val labelTextColor: Int,
    val labelActiveBorder: Int,
    val labelActiveTextColor: Int,
    val hubFill: Int,
    val hubBorderNormal: Int,
    val hubBorderActive: Int,
    val hubIconTint: Int,
    val titlePillFill: Int,
    val titlePillBorder: Int,
    val titlePillIconTint: Int,
    val titlePillTextColor: Int,
    val accentColor: Int,
    val elevationScale: Float,
)

/** 感知加权 RGB 视觉距离（0..1），用于判断自定义底色与主题强调色是否过于接近。 */
internal fun colorVisualDistance(colorA: Int, colorB: Int): Float {
    val dr = (((colorA ushr 16) and 0xFF) - ((colorB ushr 16) and 0xFF)) / 255f
    val dg = (((colorA ushr 8) and 0xFF) - ((colorB ushr 8) and 0xFF)) / 255f
    val db = ((colorA and 0xFF) - (colorB and 0xFF)) / 255f
    return kotlin.math.sqrt((2.0 * dr * dr + 4.0 * dg * dg + 3.0 * db * db) / 9.0).toFloat()
}

/**
 * 纯函数解析环形快捷工具栏配色板：
 * - [customColor] == 0 或 [COLOR_DYNAMIC]：跟随传入的 [theme] 语义色阶，默认 95% 不透明度下保持原有质感；
 * - 自定义实色（预设或 HEX）：自动计算高对比度图标/文字前景色、细腻描边、水波纹及智能悬停对比色
 *   （当主题强调色与自定义底色视觉过近时，自动按明暗反转推导高辨识度悬停色），并按不透明度同步缩放阴影避免半透明灰底透底。
 */
internal fun resolveRadialMenuPalette(
    customColor: Int,
    opacityPercent: Int,
    isDark: Boolean,
    theme: SettingsTheme,
): RadialMenuPalette {
    val safeOpacityPct = opacityPercent.coerceIn(BALL_RADIAL_OPACITY_MIN_PERCENT, BALL_RADIAL_OPACITY_MAX_PERCENT)
    val opacity = safeOpacityPct / 100f

    fun alphaByte(fraction: Float): Int = (fraction.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
    fun scaleAlpha(color: Int, scale: Float): Int {
        val baseA = (color ushr 24) and 0xFF
        return replaceAlpha(color, (baseA * scale.coerceIn(0f, 1f)).roundToInt())
    }

    val normalFillAlpha = alphaByte(opacity)
    val hubFillAlpha = alphaByte(opacity * 0.84f)
    val labelFillAlpha = alphaByte(opacity * 0.90f)
    val titlePillFillAlpha = alphaByte(minOf(1f, maxOf(opacity, 0.28f) + 0.04f))
    val hoverFillOpacity = minOf(1f, opacity + 0.22f)
    val hoverFillAlpha = alphaByte(hoverFillOpacity)

    val contentAlphaFactor = (0.55f + 0.45f * opacity).coerceIn(0.55f, 1f)
    val contentAlpha = alphaByte(contentAlphaFactor)
    val hoverContentAlpha = alphaByte((contentAlphaFactor + 0.08f).coerceAtMost(1f))
    val borderScale = (0.35f + 0.65f * opacity).coerceIn(0.35f, 1f)
    val activeBorderScale = (0.60f + 0.40f * opacity).coerceIn(0.60f, 1f)
    val elevationScale = ((opacity - 0.55f) / 0.45f).coerceIn(0f, 1f)

    if (customColor == 0 || customColor == COLOR_DYNAMIC) {
        val labelBaseRgb = if (isDark) 0xFF1C1B1A.toInt() else 0xFFFAF9F5.toInt()
        return RadialMenuPalette(
            buttonNormalFill = replaceAlpha(theme.surfaceColor, normalFillAlpha),
            buttonNormalBorder = scaleAlpha(theme.borderColor, borderScale),
            buttonNormalIconTint = replaceAlpha(theme.textColor, contentAlpha),
            buttonActiveFill = replaceAlpha(theme.accentSoftColor, normalFillAlpha),
            buttonActiveBorder = scaleAlpha(theme.accentColor, activeBorderScale),
            buttonActiveIconTint = replaceAlpha(theme.accentColor, contentAlpha),
            buttonHoverFill = replaceAlpha(theme.accentColor, hoverFillAlpha),
            buttonHoverBorder = replaceAlpha(theme.onAccentColor, alphaByte(0.40f * hoverFillOpacity)),
            buttonHoverIconTint = replaceAlpha(theme.onAccentColor, hoverContentAlpha),
            rippleColor = theme.rippleColor,
            labelFill = replaceAlpha(labelBaseRgb, labelFillAlpha),
            labelBorder = scaleAlpha(theme.borderColor, borderScale),
            labelTextColor = replaceAlpha(theme.textColor, contentAlpha),
            labelActiveBorder = scaleAlpha(theme.accentColor, activeBorderScale),
            labelActiveTextColor = replaceAlpha(theme.accentColor, contentAlpha),
            hubFill = replaceAlpha(theme.surfaceColor, hubFillAlpha),
            hubBorderNormal = scaleAlpha(theme.borderColor, borderScale),
            hubBorderActive = replaceAlpha(theme.accentColor, alphaByte(0.72f * contentAlphaFactor)),
            hubIconTint = replaceAlpha(theme.secondaryTextColor, contentAlpha),
            titlePillFill = replaceAlpha(theme.surfaceColor, titlePillFillAlpha),
            titlePillBorder = scaleAlpha(theme.accentColor, activeBorderScale),
            titlePillIconTint = replaceAlpha(theme.accentColor, contentAlpha),
            titlePillTextColor = replaceAlpha(theme.textColor, contentAlpha),
            accentColor = theme.accentColor,
            elevationScale = elevationScale,
        )
    }

    val darkInk = 0xFF141413.toInt()
    val lightInk = 0xFFFAF9F5.toInt()
    val baseColor = replaceAlpha(customColor, 0xFF)
    val baseLum = colorLuminance(baseColor)
    val isLightBase = baseLum > 0.55f
    val fgRgb = if (isLightBase) darkInk else lightInk
    val subtleBorderRgb = if (isLightBase) darkInk else lightInk
    val subtleBorderBaseAlpha = if (isLightBase) 0.22f else 0.26f
    val normalBorder = replaceAlpha(subtleBorderRgb, alphaByte(subtleBorderBaseAlpha * borderScale))
    val ripple = if (isLightBase) 0x26141413 else 0x33FAF9F5

    val themeAccentOpaque = replaceAlpha(theme.accentColor, 0xFF)
    val hoverBaseRgb = if (colorVisualDistance(baseColor, themeAccentOpaque) < 0.24f) {
        if (isLightBase) {
            lerpArgb(baseColor, darkInk, 0.72f)
        } else {
            lerpArgb(baseColor, lightInk, 0.80f)
        }
    } else {
        themeAccentOpaque
    }
    val hoverIconRgb = if (colorLuminance(hoverBaseRgb) > 0.55f) darkInk else lightInk

    val activeFillRgb = lerpArgb(baseColor, hoverBaseRgb, 0.34f)
    val activeIconRgb = if (colorLuminance(activeFillRgb) > 0.55f) darkInk else lightInk

    val labelFillRgb = if (isLightBase) darkenColor(baseColor, 0.06f) else darkenColor(baseColor, 0.14f)
    val labelFillLum = colorLuminance(labelFillRgb)
    val labelTextRgb = if (labelFillLum > 0.55f) darkInk else lightInk
    val hoverLum = colorLuminance(hoverBaseRgb)
    val labelActiveTextRgb = if (
        colorVisualDistance(hoverBaseRgb, labelFillRgb) >= 0.28f &&
        kotlin.math.abs(hoverLum - labelFillLum) >= 0.20f
    ) {
        hoverBaseRgb
    } else {
        labelTextRgb
    }
    val titlePillIconRgb = if (kotlin.math.abs(hoverLum - baseLum) >= 0.20f) hoverBaseRgb else fgRgb

    return RadialMenuPalette(
        buttonNormalFill = replaceAlpha(baseColor, normalFillAlpha),
        buttonNormalBorder = normalBorder,
        buttonNormalIconTint = replaceAlpha(fgRgb, contentAlpha),
        buttonActiveFill = replaceAlpha(activeFillRgb, normalFillAlpha),
        buttonActiveBorder = scaleAlpha(hoverBaseRgb, activeBorderScale),
        buttonActiveIconTint = replaceAlpha(activeIconRgb, contentAlpha),
        buttonHoverFill = replaceAlpha(hoverBaseRgb, hoverFillAlpha),
        buttonHoverBorder = replaceAlpha(hoverIconRgb, alphaByte(0.40f * hoverFillOpacity)),
        buttonHoverIconTint = replaceAlpha(hoverIconRgb, hoverContentAlpha),
        rippleColor = ripple,
        labelFill = replaceAlpha(labelFillRgb, labelFillAlpha),
        labelBorder = normalBorder,
        labelTextColor = replaceAlpha(labelTextRgb, contentAlpha),
        labelActiveBorder = scaleAlpha(hoverBaseRgb, activeBorderScale),
        labelActiveTextColor = replaceAlpha(labelActiveTextRgb, contentAlpha),
        hubFill = replaceAlpha(baseColor, hubFillAlpha),
        hubBorderNormal = normalBorder,
        hubBorderActive = replaceAlpha(hoverBaseRgb, alphaByte(0.76f * contentAlphaFactor)),
        hubIconTint = replaceAlpha(fgRgb, alphaByte(contentAlphaFactor * 0.85f)),
        titlePillFill = replaceAlpha(baseColor, titlePillFillAlpha),
        titlePillBorder = scaleAlpha(hoverBaseRgb, activeBorderScale),
        titlePillIconTint = replaceAlpha(titlePillIconRgb, contentAlpha),
        titlePillTextColor = replaceAlpha(fgRgb, contentAlpha),
        accentColor = hoverBaseRgb,
        elevationScale = elevationScale,
    )
}

// ───────────────────────── P0 功耗与系统唤醒收敛纯逻辑 ─────────────────────────

/**
 * 判定当前是否需要向系统订阅无障碍窗口变更事件（TYPE_WINDOWS_CHANGED）及交互窗口列表
 * （FLAG_RETRIEVE_INTERACTIVE_WINDOWS）：
 * - 息屏时一律退订（零待机/锁屏/AOD 唤醒）；
 * - 处于键盘自动收起态时必须保留订阅，以便键盘收起后自动还原面板；
 * - 其余场景仅当「键盘弹出自动收起」开启、且完整触控板面板当前处于可见状态（未手动收起为悬浮球、未横屏自动隐藏）时才订阅。
 */
internal fun shouldSubscribeAccessibilityWindowEvents(
    screenOff: Boolean,
    minimizeOnKeyboard: Boolean,
    minimized: Boolean,
    minimizedByKeyboard: Boolean,
    autoHiddenInLandscape: Boolean,
): Boolean {
    if (screenOff) return false
    if (minimizedByKeyboard) return true
    return minimizeOnKeyboard && !minimized && !autoHiddenInLandscape
}

/**
 * 按当前是否需要窗口事件动态置位或清除 [retrieveInteractiveWindowsFlag]，
 * 确保不需要监听输入法时彻底释放 system_server 侧的交互窗口树同步开销，同时完整保留其余标志位。
 */
internal fun resolveAccessibilityWindowSubscriptionFlags(
    currentFlags: Int,
    retrieveInteractiveWindowsFlag: Int,
    subscribeWindowEvents: Boolean,
): Int = if (subscribeWindowEvents) {
    currentFlags or retrieveInteractiveWindowsFlag
} else {
    currentFlags and retrieveInteractiveWindowsFlag.inv()
}

internal enum class TorchMonitoringMode {
    NONE,
    RADIAL_ONLY,
    ALWAYS_WHILE_SCREEN_ON,
}

/**
 * 根据当前所有可达动作绑定，判定手电筒状态监听（CameraManager.TorchCallback）的最小必要策略：
 * - 直接绑定在触控板按键或悬浮球手势上：仅亮屏时监听；
 * - 仅存在于环形快捷工具栏且环形菜单可达：仅环形菜单打开瞬间监听、关闭即注销；
 * - 完全未绑定：永不连接 cameraserver。
 */
internal fun resolveTorchMonitoringMode(
    touchpadButtons: List<PadAction>,
    ballGesturesEnabled: Boolean,
    ballDirectActions: List<PadAction>,
    radialSlotActions: List<PadAction>,
    radialMenuReachable: Boolean,
): TorchMonitoringMode {
    if (PadAction.FLASHLIGHT in touchpadButtons) {
        return TorchMonitoringMode.ALWAYS_WHILE_SCREEN_ON
    }
    if (ballGesturesEnabled && PadAction.FLASHLIGHT in ballDirectActions) {
        return TorchMonitoringMode.ALWAYS_WHILE_SCREEN_ON
    }
    if (radialMenuReachable && PadAction.FLASHLIGHT in radialSlotActions) {
        return TorchMonitoringMode.RADIAL_ONLY
    }
    return TorchMonitoringMode.NONE
}

internal fun shouldMonitorTorchNow(
    mode: TorchMonitoringMode,
    screenOff: Boolean,
    radialQuickToolsOpen: Boolean,
): Boolean {
    if (screenOff) return false
    return when (mode) {
        TorchMonitoringMode.NONE -> false
        TorchMonitoringMode.RADIAL_ONLY -> radialQuickToolsOpen
        TorchMonitoringMode.ALWAYS_WHILE_SCREEN_ON -> true
    }
}

/**
 * 计算光标长按蓄力前馈动画启动前的剩余延迟（ms）：
 * 在前 [delayMs] (150ms) 内光标不发生任何视觉缩放，推迟启动 Choreographer 可避免常规轻点与立即滑动时的 120Hz 空转。
 */
internal fun resolveCursorChargeDelayRemainingMs(
    elapsedMs: Long,
    longPressMs: Long,
    delayMs: Long = CURSOR_LONG_PRESS_CHARGE_DELAY_MS,
): Long {
    if (delayMs <= 0L || longPressMs <= delayMs) return 0L
    val safeElapsed = elapsedMs.coerceAtLeast(0L)
    return if (safeElapsed < delayMs) delayMs - safeElapsed else 0L
}

// ───────────────────────── P1 热路径渲染与 IPC 收敛纯逻辑 ─────────────────────────

internal const val SPECULAR_MAX_BOOST = 0.08f
internal const val GLASS_CAUSTIC_MAX_BOOST_MUL = 1f + SPECULAR_MAX_BOOST * 1.5f
internal const val GLASS_BEVEL_MAX_BOOST_MUL = 1f + SPECULAR_MAX_BOOST * 1.15f
internal const val GLASS_RIM_MAX_BOOST_MUL = 1f + SPECULAR_MAX_BOOST

/**
 * 写入单位水平渐变 (0,0)->(1,0) 到任意线性渐变 (x0,y0)->(x1,y1) 的保角正交相似矩阵：
 * M = [[dx, -dy, x0], [dy, dx, y0], [0, 0, 1]]，与 LinearGradient(x0, y0, x1, y1) 100% 代数恒等。
 */
internal fun writeLinearGradientMatrix(
    outMatrix: FloatArray,
    x0: Float,
    y0: Float,
    x1: Float,
    y1: Float,
): Boolean {
    if (outMatrix.size < 9 || !x0.isFinite() || !y0.isFinite()) return false
    val dx = x1 - x0
    val dy = y1 - y0
    if (!dx.isFinite() || !dy.isFinite() || dx * dx + dy * dy <= 1e-6f) return false
    outMatrix[0] = dx; outMatrix[1] = -dy; outMatrix[2] = x0
    outMatrix[3] = dy; outMatrix[4] = dx; outMatrix[5] = y0
    outMatrix[6] = 0f; outMatrix[7] = 0f; outMatrix[8] = 1f
    return true
}

/**
 * 写入单位径向渐变 (0,0,r=1) 到 (cx,cy,radius) 的等比缩放平移矩阵：
 * M = [[radius, 0, cx], [0, radius, cy], [0, 0, 1]]，零三角函数与堆分配。
 */
internal fun writeRadialGradientMatrix(
    outMatrix: FloatArray,
    cx: Float,
    cy: Float,
    radius: Float,
): Boolean {
    if (outMatrix.size < 9 || !cx.isFinite() || !cy.isFinite() || !radius.isFinite() || radius <= 1e-4f) {
        return false
    }
    outMatrix[0] = radius; outMatrix[1] = 0f; outMatrix[2] = cx
    outMatrix[3] = 0f; outMatrix[4] = radius; outMatrix[5] = cy
    outMatrix[6] = 0f; outMatrix[7] = 0f; outMatrix[8] = 1f
    return true
}

/**
 * 将按压倾斜增益 [boost]（相对最大预留余量 [maxBoost]）与整体透明度缩放 [alphaScale] 映射为 Paint.alpha (0..255)。
 */
internal fun computeBoostedPaintAlpha(
    boost: Float,
    maxBoost: Float,
    alphaScale: Float = 1f,
): Int {
    if (!maxBoost.isFinite() || maxBoost <= 0f || boost.isNaN() || alphaScale.isNaN()) return 0
    return (255f * (boost / maxBoost).coerceIn(0f, 1f) * alphaScale.coerceIn(0f, 1f))
        .roundToInt().coerceIn(0, 255)
}

/**
 * 计算渐变新月光弧在归一化弧长位置 [t] (0..1) 处的宽度权重：两端尖细 (0)、中段饱满平台 (1)。
 */
internal fun computeTaperedArcWidthFactor(t: Float): Float =
    (2f - kotlin.math.abs(4f * (t.coerceIn(0f, 1f) - 0.5f))).coerceIn(0f, 1f)

internal const val CURSOR_PINHOLE_MOVE_INTERVAL_MS = 48L

/**
 * 主动移动光标期间的 API 33+ Pinhole 可触摸区域节流判定：
 * 距离上次提交不足 [minIntervalMs]（默认 48ms）时延后合并，抬手或停顿再立即落盘。
 */
internal fun shouldDeferCursorPinholeCommit(
    isActivelyMovingCursor: Boolean,
    nowMs: Long,
    lastCommitMs: Long,
    minIntervalMs: Long = CURSOR_PINHOLE_MOVE_INTERVAL_MS,
): Boolean {
    if (!isActivelyMovingCursor || minIntervalMs <= 0L || lastCommitMs <= 0L) return false
    val elapsed = nowMs - lastCommitMs
    return elapsed in 0L until minIntervalMs
}

// ───────────────────────── P2 热节流 / 省电自适应帧率步进纯逻辑 ─────────────────────────

internal enum class PowerThermalMode {
    NORMAL,
    CONSERVE,
}

internal const val AMBIENT_GLASS_UPDATE_INTERVAL_NORMAL_MS = 13L
internal const val AMBIENT_GLASS_UPDATE_INTERVAL_CONSERVE_MS = 33L
internal const val DECORATIVE_FRAME_INTERVAL_NORMAL_NS = 0L
/** 15ms 门限在 90/120/144Hz 屏幕下将装饰动画稳步降至 ~60Hz，同时在 60Hz 屏幕（16.67ms）上零跳帧。 */
internal const val DECORATIVE_FRAME_INTERVAL_CONSERVE_NS = 15_000_000L

internal fun resolvePowerThermalMode(
    isPowerSaveMode: Boolean,
    thermalStatus: Int,
    moderateThreshold: Int,
): PowerThermalMode = if (isPowerSaveMode || thermalStatus >= moderateThreshold) {
    PowerThermalMode.CONSERVE
} else {
    PowerThermalMode.NORMAL
}

internal fun resolveAmbientGlassIntervalMs(mode: PowerThermalMode): Long = when (mode) {
    PowerThermalMode.NORMAL -> AMBIENT_GLASS_UPDATE_INTERVAL_NORMAL_MS
    PowerThermalMode.CONSERVE -> AMBIENT_GLASS_UPDATE_INTERVAL_CONSERVE_MS
}

internal fun resolveDecorativeFrameIntervalNs(mode: PowerThermalMode): Long = when (mode) {
    PowerThermalMode.NORMAL -> DECORATIVE_FRAME_INTERVAL_NORMAL_NS
    PowerThermalMode.CONSERVE -> DECORATIVE_FRAME_INTERVAL_CONSERVE_NS
}

internal fun shouldStepPacedFrame(
    nowNs: Long,
    lastStepNs: Long,
    minIntervalNs: Long,
): Boolean {
    if (minIntervalNs <= 0L || lastStepNs <= 0L || nowNs < lastStepNs) return true
    return (nowNs - lastStepNs) >= minIntervalNs
}

