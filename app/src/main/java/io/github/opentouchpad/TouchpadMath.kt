package io.github.opentouchpad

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
internal const val PAD_DRAG_LOCK_EXTRA_HOLD_MIN_MS = 200
internal const val PAD_DRAG_LOCK_EXTRA_HOLD_MAX_MS = 1500
internal const val PAD_DRAG_LOCK_EXTRA_HOLD_DEFAULT_MS = 400
internal const val PAD_DRAG_LOCK_EXTRA_HOLD_STEP_MS = 50
internal const val DRAG_LOCK_TIMEOUT_MIN_MS = 0
internal const val DRAG_LOCK_TIMEOUT_MAX_MS = 30_000
internal const val DRAG_LOCK_TIMEOUT_DEFAULT_MS = 5_000
internal const val DRAG_LOCK_TIMEOUT_STEP_MS = 1_000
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

internal fun resolvePadDragLockExtraHoldMs(rawMs: Int): Int =
    rawMs.coerceIn(PAD_DRAG_LOCK_EXTRA_HOLD_MIN_MS, PAD_DRAG_LOCK_EXTRA_HOLD_MAX_MS)

internal fun resolveDragLockTimeoutMs(rawMs: Int): Int =
    rawMs.coerceIn(DRAG_LOCK_TIMEOUT_MIN_MS, DRAG_LOCK_TIMEOUT_MAX_MS)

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

internal const val BUTTON_CUSTOMIZE_HOLD_MIN_MS = 300
internal const val BUTTON_CUSTOMIZE_HOLD_MAX_MS = 3000
internal const val BUTTON_CUSTOMIZE_HOLD_DEFAULT_MS = 1000

/**
 * 解析长按触控板按钮自定义动作的判定时长，范围 300–3000 ms（最长 3 秒），默认 1000 ms。
 */
internal fun resolveButtonCustomizeHoldMs(configuredMs: Int): Int =
    configuredMs.coerceIn(BUTTON_CUSTOMIZE_HOLD_MIN_MS, BUTTON_CUSTOMIZE_HOLD_MAX_MS)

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

internal fun floatingBallFracPrefKey(isLandscape: Boolean, isY: Boolean): String {
    val suffix = if (isLandscape) "landscape" else "portrait"
    val axis = if (isY) "Y" else "X"
    return "ball${axis}Frac_$suffix"
}

internal fun panelFracPrefKey(isLandscape: Boolean, isY: Boolean): String {
    val suffix = if (isLandscape) "landscape" else "portrait"
    val axis = if (isY) "Y" else "X"
    return "pad${axis}Frac_$suffix"
}

/**
 * 将窗口左上角像素坐标归一化为 `[0f, 1f]` 行程比例，便于在折叠屏展开/折叠或 DPI 切换后保持相对位置。
 * 当可移动行程 `maxTravelPx <= 0` 时返回 `0f`。
 */
internal fun encodeNormalizedPosition(posPx: Int, maxTravelPx: Int): Float {
    if (maxTravelPx <= 0) return 0f
    return (posPx.toFloat() / maxTravelPx.toFloat()).coerceIn(0f, 1f)
}

/**
 * 将归一化行程比例解码回当前屏幕可移动行程内的像素坐标。
 * 非有限数或负数（未设置哨兵 `-1f`）返回 `-1`。
 */
internal fun decodeNormalizedPosition(fraction: Float, maxTravelPx: Int): Int {
    if (!fraction.isFinite() || fraction < 0f) return -1
    return (fraction.coerceIn(0f, 1f) * maxTravelPx.coerceAtLeast(0)).roundToInt()
}

internal fun computeSeekBarHorizontalPaddingPx(
    minPaddingPx: Int,
    defaultPaddingStartPx: Int,
    defaultPaddingEndPx: Int,
    thumbOffsetPx: Int,
    thumbIntrinsicWidthPx: Int,
): Int {
    val halfThumbPx = if (thumbIntrinsicWidthPx > 0) (thumbIntrinsicWidthPx + 1) / 2 else 0
    return maxOf(
        minPaddingPx.coerceAtLeast(0),
        defaultPaddingStartPx.coerceAtLeast(0),
        defaultPaddingEndPx.coerceAtLeast(0),
        thumbOffsetPx.coerceAtLeast(0),
        halfThumbPx,
    )
}

