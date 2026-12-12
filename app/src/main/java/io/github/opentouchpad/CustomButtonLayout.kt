package io.github.opentouchpad

import kotlin.math.floor
import kotlin.math.roundToInt

/*
 * 自定义弹性胶囊布局：纯 Kotlin、无 Android 依赖，100% 可在 JVM 上单测。
 *
 * - 四边独立键数（0..5），空边自动回收；
 * - 四角归属（上下贯通 / 左右贯通 / 四角留白）；
 * - 同边胶囊长度权重（0.25..6.0），被挤到极限时仍是饱满正圆；
 * - 预设模板与一键左右镜像。
 *
 * 槽位顺序固定：Top(0..topCount-1) → Bottom → Left → Right。
 */

internal const val CUSTOM_EDGE_MAX_COUNT = 5
internal const val CUSTOM_WEIGHT_MIN = 0.25f
internal const val CUSTOM_WEIGHT_MAX = 6.0f
internal const val CUSTOM_WEIGHT_DEFAULT = 1.0f

/** 设置页「加宽 / 缩窄」免拖拽步进的权重增量。 */
internal const val CUSTOM_WEIGHT_NUDGE_STEP = 0.3f

enum class CustomEdge {
    TOP,
    BOTTOM,
    LEFT,
    RIGHT,
    ;

    val isHorizontal: Boolean get() = this == TOP || this == BOTTOM

    companion object {
        val ALL: List<CustomEdge> = entries.toList()
    }
}

/** 四个角由哪两条边“吃掉”。 */
enum class CornerOwnership(val id: String) {
    /** 顶/底边贯通吃掉四角（默认）。 */
    HORIZONTAL_FULL("hfull"),

    /** 左/右边贯通吃掉四角。 */
    VERTICAL_FULL("vfull"),

    /** 四角留白，保留经典十字透气感。 */
    OPEN_CORNERS("open"),
    ;

    companion object {
        fun fromId(id: String?): CornerOwnership = entries.firstOrNull { it.id == id } ?: HORIZONTAL_FULL
    }
}

private fun roundWeight(w: Float): Float = (w * 100f).roundToInt() / 100f

internal fun normalizeEdgeWeights(raw: List<Float>, count: Int): List<Float> =
    List(count.coerceIn(0, CUSTOM_EDGE_MAX_COUNT)) { i ->
        val v = raw.getOrNull(i)
        if (v == null || !v.isFinite()) {
            CUSTOM_WEIGHT_DEFAULT
        } else {
            roundWeight(v.coerceIn(CUSTOM_WEIGHT_MIN, CUSTOM_WEIGHT_MAX))
        }
    }

/**
 * 自定义布局配置。所有读取入口都会对键数 / 权重做归一化，
 * 即便由 [copy] 构造出越界值也不会产生非法几何。
 */
data class CustomLayoutConfig(
    val topCount: Int,
    val bottomCount: Int,
    val leftCount: Int,
    val rightCount: Int,
    val corners: CornerOwnership = CornerOwnership.HORIZONTAL_FULL,
    val topWeights: List<Float> = emptyList(),
    val bottomWeights: List<Float> = emptyList(),
    val leftWeights: List<Float> = emptyList(),
    val rightWeights: List<Float> = emptyList(),
) {
    fun countOf(edge: CustomEdge): Int = when (edge) {
        CustomEdge.TOP -> topCount
        CustomEdge.BOTTOM -> bottomCount
        CustomEdge.LEFT -> leftCount
        CustomEdge.RIGHT -> rightCount
    }.coerceIn(0, CUSTOM_EDGE_MAX_COUNT)

    fun weightsOf(edge: CustomEdge): List<Float> {
        val raw = when (edge) {
            CustomEdge.TOP -> topWeights
            CustomEdge.BOTTOM -> bottomWeights
            CustomEdge.LEFT -> leftWeights
            CustomEdge.RIGHT -> rightWeights
        }
        return normalizeEdgeWeights(raw, countOf(edge))
    }

    val totalSlots: Int get() = CustomEdge.ALL.sumOf { countOf(it) }

    /** 某条边第一个槽位在整体槽位序列里的下标。 */
    fun edgeStart(edge: CustomEdge): Int {
        var start = 0
        for (e in CustomEdge.ALL) {
            if (e == edge) return start
            start += countOf(e)
        }
        return start
    }

    fun slotOf(edge: CustomEdge, index: Int): Int = edgeStart(edge) + index

    /** 槽位下标 → (所在边, 边内序号)；越界返回 null。 */
    fun locate(slot: Int): Pair<CustomEdge, Int>? {
        if (slot < 0) return null
        var rest = slot
        for (e in CustomEdge.ALL) {
            val c = countOf(e)
            if (rest < c) return e to rest
            rest -= c
        }
        return null
    }

    fun normalized(): CustomLayoutConfig = CustomLayoutConfig(
        topCount = countOf(CustomEdge.TOP),
        bottomCount = countOf(CustomEdge.BOTTOM),
        leftCount = countOf(CustomEdge.LEFT),
        rightCount = countOf(CustomEdge.RIGHT),
        corners = corners,
        topWeights = weightsOf(CustomEdge.TOP),
        bottomWeights = weightsOf(CustomEdge.BOTTOM),
        leftWeights = weightsOf(CustomEdge.LEFT),
        rightWeights = weightsOf(CustomEdge.RIGHT),
    )

    fun withCount(edge: CustomEdge, count: Int): CustomLayoutConfig {
        val c = count.coerceIn(0, CUSTOM_EDGE_MAX_COUNT)
        val w = normalizeEdgeWeights(weightsOf(edge), c)
        return normalized().withEdge(edge, c, w)
    }

    fun withWeights(edge: CustomEdge, weights: List<Float>): CustomLayoutConfig =
        normalized().withEdge(edge, countOf(edge), normalizeEdgeWeights(weights, countOf(edge)))

    fun withCorners(value: CornerOwnership): CustomLayoutConfig = normalized().copy(corners = value)

    private fun withEdge(edge: CustomEdge, count: Int, weights: List<Float>): CustomLayoutConfig = when (edge) {
        CustomEdge.TOP -> copy(topCount = count, topWeights = weights)
        CustomEdge.BOTTOM -> copy(bottomCount = count, bottomWeights = weights)
        CustomEdge.LEFT -> copy(leftCount = count, leftWeights = weights)
        CustomEdge.RIGHT -> copy(rightCount = count, rightWeights = weights)
    }

    /** `角落|上,下,左,右|权重;权重;权重;权重`，权重以空格分隔。 */
    fun encode(): String {
        val n = normalized()
        val counts = CustomEdge.ALL.joinToString(",") { n.countOf(it).toString() }
        val weights = CustomEdge.ALL.joinToString(";") { edge ->
            n.weightsOf(edge).joinToString(" ") { it.toString() }
        }
        return "${n.corners.id}|$counts|$weights"
    }

    companion object {
        fun decode(raw: String?): CustomLayoutConfig? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split('|')
            if (parts.size != 3) return null
            val counts = parts[1].split(',').map { it.trim().toIntOrNull() ?: return null }
            if (counts.size != 4) return null
            val weightGroups = parts[2].split(';')
            fun weightsAt(i: Int): List<Float> =
                weightGroups.getOrNull(i).orEmpty().split(' ').mapNotNull { it.trim().toFloatOrNull() }
            val decoded = CustomLayoutConfig(
                topCount = counts[0],
                bottomCount = counts[1],
                leftCount = counts[2],
                rightCount = counts[3],
                corners = CornerOwnership.fromId(parts[0]),
                topWeights = weightsAt(0),
                bottomWeights = weightsAt(1),
                leftWeights = weightsAt(2),
                rightWeights = weightsAt(3),
            ).normalized()
            return if (decoded.totalSlots > 0) decoded else null
        }
    }
}

// ───────────────────────── 同边弹性长度求解 ─────────────────────────

private class EdgeSolve(val avail: Int, val sizes: DoubleArray, val degraded: Boolean)

/** 水位线算法：按权重分配，低于 [minItemSize] 的胶囊钉在下限，其余按权重重新分摊。 */
private fun solveEdge(totalSpan: Int, weights: List<Float>, gap: Int, minItemSize: Int): EdgeSolve {
    val n = weights.size
    val g = gap.coerceAtLeast(0)
    val span = totalSpan.coerceAtLeast(0)
    if (n == 1) return EdgeSolve(span, doubleArrayOf(span.toDouble()), degraded = false)
    val avail = (span - (n - 1) * g).coerceAtLeast(0)
    val minSz = minItemSize.coerceAtLeast(1)
    if (n * minSz > avail) {
        return EdgeSolve(avail, DoubleArray(n) { avail.toDouble() / n }, degraded = true)
    }
    val w = DoubleArray(n) { weights[it].toDouble().coerceAtLeast(1e-3) }
    val fixed = BooleanArray(n)
    val s = DoubleArray(n)
    var changed = true
    while (changed) {
        changed = false
        var freeW = 0.0
        var fixedTotal = 0.0
        for (i in 0 until n) if (fixed[i]) fixedTotal += minSz else freeW += w[i]
        val remaining = avail - fixedTotal
        for (i in 0 until n) if (!fixed[i]) s[i] = remaining * w[i] / freeW
        for (i in 0 until n) {
            if (!fixed[i] && s[i] < minSz - 1e-9) {
                fixed[i] = true
                changed = true
            }
        }
    }
    for (i in 0 until n) if (fixed[i]) s[i] = minSz.toDouble()
    return EdgeSolve(avail, s, degraded = false)
}

/** 最大余数法把浮点尺寸落成整数像素，保证总和精确等于 [avail] 且每颗不低于 [minSz]。 */
private fun roundSizesToPixels(sizes: DoubleArray, avail: Int, minSz: Int): IntArray {
    val n = sizes.size
    val base = IntArray(n) { floor(sizes[it] + 1e-9).toInt().coerceAtLeast(minOf(minSz, avail / n)) }
    var leftover = avail - base.sum()
    if (leftover > 0) {
        val order = (0 until n).sortedWith(
            compareByDescending<Int> { sizes[it] - floor(sizes[it] + 1e-9) }.thenBy { it },
        )
        var k = 0
        while (leftover > 0) {
            base[order[k % n]]++
            leftover--
            k++
        }
    } else if (leftover < 0) {
        while (leftover < 0) {
            var idx = -1
            for (i in 0 until n) {
                if (base[i] > 0 && (idx < 0 || base[i] > base[idx])) idx = i
            }
            if (idx < 0) break
            base[idx]--
            leftover++
        }
    }
    return base
}

/**
 * 把一条边按权重切成 `(偏移, 长度)` 序列。
 *
 * - 长度保底 [minItemSize]（通常等于轨道厚度，故被挤到极限也是饱满正圆，不会压扁）；
 * - 若 `count * minItemSize + (count - 1) * gap > totalSpan` 则平滑降级为均匀安全值；
 * - 相邻胶囊间距严格等于 [gap]，首尾严丝合缝铺满 [totalSpan]，整数余数用最大余数法分配。
 */
internal fun computeWeightedEdgeSegments(
    totalSpan: Int,
    weights: List<Float>,
    gap: Int,
    minItemSize: Int,
): List<Pair<Int, Int>> {
    val n = weights.size
    if (n == 0) return emptyList()
    val g = gap.coerceAtLeast(0)
    val solve = solveEdge(totalSpan, weights, g, minItemSize)
    if (n == 1) return listOf(0 to solve.sizes[0].roundToInt())
    val px = roundSizesToPixels(solve.sizes, solve.avail, minItemSize.coerceAtLeast(1))
    val out = ArrayList<Pair<Int, Int>>(n)
    var offset = 0
    for (i in 0 until n) {
        out.add(offset to px[i])
        offset += px[i] + g
    }
    return out
}

private fun sizesToWeights(sizes: DoubleArray, avail: Int, weights: List<Float>): List<Float> {
    val total = weights.sumOf { it.toDouble() }
    return List(sizes.size) { i ->
        roundWeight((sizes[i] / avail * total).toFloat().coerceIn(CUSTOM_WEIGHT_MIN, CUSTOM_WEIGHT_MAX))
    }
}

/**
 * 拖动第 [dividerIndex] 与 [dividerIndex] + 1 颗胶囊之间的分隔点 [deltaPx]（正向 = 沿边的正方向）：
 * 一侧放大、另一侧等量挤小；紧邻侧触底后顺延借用同侧更远处尚未触底的兄弟，全部触底则停住。
 */
internal fun dragEdgeDivider(
    weights: List<Float>,
    dividerIndex: Int,
    deltaPx: Float,
    totalSpan: Int,
    gap: Int,
    minItemSize: Int,
): List<Float> {
    val n = weights.size
    if (n < 2 || dividerIndex !in 0..n - 2 || !deltaPx.isFinite()) return weights
    val solve = solveEdge(totalSpan, weights, gap, minItemSize)
    if (solve.degraded || solve.avail <= 0) return weights
    val minSz = minItemSize.coerceAtLeast(1).toDouble()
    val sizes = solve.sizes.copyOf()
    if (deltaPx > 0f) {
        var capacity = 0.0
        for (j in dividerIndex + 1 until n) capacity += (sizes[j] - minSz).coerceAtLeast(0.0)
        val take = minOf(deltaPx.toDouble(), capacity)
        sizes[dividerIndex] += take
        var rest = take
        for (j in dividerIndex + 1 until n) {
            val t = minOf((sizes[j] - minSz).coerceAtLeast(0.0), rest)
            sizes[j] -= t
            rest -= t
        }
    } else if (deltaPx < 0f) {
        var capacity = 0.0
        for (j in 0..dividerIndex) capacity += (sizes[j] - minSz).coerceAtLeast(0.0)
        val take = minOf(-deltaPx.toDouble(), capacity)
        sizes[dividerIndex + 1] += take
        var rest = take
        for (j in dividerIndex downTo 0) {
            val t = minOf((sizes[j] - minSz).coerceAtLeast(0.0), rest)
            sizes[j] -= t
            rest -= t
        }
    } else {
        return weights
    }
    return sizesToWeights(sizes, solve.avail, weights)
}

/**
 * 免拖拽的无障碍步进：[stepDelta] 为权重增量（正 = 加宽，负 = 缩窄）。
 * 加宽时按各兄弟的剩余空间比例借用，缩窄时把空出的长度还给兄弟；该边总权重守恒。
 */
internal fun nudgeEdgeItemWeight(
    weights: List<Float>,
    itemIndex: Int,
    stepDelta: Float,
    totalSpan: Int,
    gap: Int,
    minItemSize: Int,
): List<Float> {
    val n = weights.size
    if (n < 2 || itemIndex !in 0 until n || !stepDelta.isFinite() || stepDelta == 0f) return weights
    val solve = solveEdge(totalSpan, weights, gap, minItemSize)
    if (solve.degraded || solve.avail <= 0) return weights
    val minSz = minItemSize.coerceAtLeast(1).toDouble()
    val total = weights.sumOf { it.toDouble() }
    val deltaPx = stepDelta.toDouble() * solve.avail / total
    val sizes = solve.sizes.copyOf()
    if (deltaPx > 0.0) {
        var slackSum = 0.0
        for (j in 0 until n) if (j != itemIndex) slackSum += (sizes[j] - minSz).coerceAtLeast(0.0)
        val take = minOf(deltaPx, slackSum)
        if (take <= 0.0) return weights
        sizes[itemIndex] += take
        for (j in 0 until n) {
            if (j == itemIndex) continue
            sizes[j] -= take * (sizes[j] - minSz).coerceAtLeast(0.0) / slackSum
        }
    } else {
        val give = minOf(-deltaPx, (sizes[itemIndex] - minSz).coerceAtLeast(0.0))
        if (give <= 0.0) return weights
        var sibSum = 0.0
        for (j in 0 until n) if (j != itemIndex) sibSum += sizes[j]
        sizes[itemIndex] -= give
        for (j in 0 until n) {
            if (j == itemIndex) continue
            sizes[j] += give * sizes[j] / sibSum
        }
    }
    return sizesToWeights(sizes, solve.avail, weights)
}

/** 均分一条边：所有权重回到 1.0。 */
internal fun equalizeEdgeWeights(count: Int): List<Float> = List(count.coerceIn(0, CUSTOM_EDGE_MAX_COUNT)) { CUSTOM_WEIGHT_DEFAULT }

// ───────────────────────── 几何 ─────────────────────────

private fun edgeNeed(count: Int, b: Int, gap: Int): Int = if (count <= 0) 0 else count * b + (count - 1) * gap

/**
 * 自定义布局下最紧凑的网格高度：上下非空轨道 + 间距 + 保证左右边所有胶囊都不拥挤的最低触控板高度。
 * 空边不占任何厚度与间距。
 */
internal fun customControlGridHeight(width: Int, density: Float, gapPx: Int, config: CustomLayoutConfig): Int {
    val m = resolveControlGridMetrics(width, density, gapPx)
    return customGridHeightFor(m, config)
}

private fun customGridHeightFor(m: ControlGridMetrics, config: CustomLayoutConfig): Int {
    val b = m.button
    val gap = m.gap
    val hasTop = config.countOf(CustomEdge.TOP) > 0
    val hasBottom = config.countOf(CustomEdge.BOTTOM) > 0
    val tracks = (if (hasTop) b + gap else 0) + (if (hasBottom) b + gap else 0)
    val sideNeed = maxOf(
        edgeNeed(config.countOf(CustomEdge.LEFT), b, gap),
        edgeNeed(config.countOf(CustomEdge.RIGHT), b, gap),
    )
    val basePad = 2 * b + gap
    return if (config.corners == CornerOwnership.VERTICAL_FULL) {
        maxOf(2 * m.edge + tracks + basePad, 2 * m.edge + sideNeed)
    } else {
        2 * m.edge + tracks + maxOf(basePad, sideNeed)
    }
}

/** 自定义布局的最低触控板高度（用于设置页缩略图）。 */
internal fun customMinPadHeight(b: Int, gap: Int, config: CustomLayoutConfig): Int {
    val sideNeed = maxOf(
        edgeNeed(config.countOf(CustomEdge.LEFT), b, gap),
        edgeNeed(config.countOf(CustomEdge.RIGHT), b, gap),
    )
    return maxOf(2 * b + gap, sideNeed)
}

/**
 * 计算自定义布局的全部槽位与触控板矩形。槽位顺序 Top → Bottom → Left → Right。
 * 空边不占厚度，触控板自动延展到该侧面板边缘；各边按权重弹性分配长度。
 */
internal fun computeCustomControlLayout(
    width: Int,
    height: Int,
    density: Float,
    spacingPx: Int,
    config: CustomLayoutConfig,
): ControlLayout {
    val cfg = config.normalized()
    val m = resolveControlGridMetrics(width, density, spacingPx)
    val b = m.button
    val gap = m.gap
    val gridW = 6 * b + 5 * gap
    val x0 = ((width - gridW) / 2).coerceAtLeast(0)
    val effectiveH = maxOf(height, customGridHeightFor(m, cfg))
    return layoutCustomRects(cfg, b, gap, x0, x0 + gridW, m.edge, effectiveH - m.edge)
}

/**
 * 在给定网格范围 `[x0, x1] × [y0, y1]` 内按轨道厚度 [b] / 间距 [gap] 排布自定义布局，
 * 供真实面板与设置页缩略图共用，保证两者几何一致。
 */
internal fun layoutCustomRects(
    cfg: CustomLayoutConfig,
    b: Int,
    gap: Int,
    x0: Int,
    x1: Int,
    y0: Int,
    y1: Int,
): ControlLayout {
    val topN = cfg.countOf(CustomEdge.TOP)
    val bottomN = cfg.countOf(CustomEdge.BOTTOM)
    val leftN = cfg.countOf(CustomEdge.LEFT)
    val rightN = cfg.countOf(CustomEdge.RIGHT)

    val padLeft = x0 + if (leftN > 0) b + gap else 0
    val padRight = x1 - if (rightN > 0) b + gap else 0
    val padTop = y0 + if (topN > 0) b + gap else 0
    val padBottom = y1 - if (bottomN > 0) b + gap else 0
    val pad = ControlRect(padLeft, padTop, (padRight - padLeft).coerceAtLeast(1), (padBottom - padTop).coerceAtLeast(1))

    val hStart: Int
    val hEnd: Int
    val vStart: Int
    val vEnd: Int
    when (cfg.corners) {
        CornerOwnership.HORIZONTAL_FULL -> {
            hStart = x0; hEnd = x1; vStart = padTop; vEnd = padBottom
        }
        CornerOwnership.VERTICAL_FULL -> {
            hStart = padLeft; hEnd = padRight; vStart = y0; vEnd = y1
        }
        CornerOwnership.OPEN_CORNERS -> {
            hStart = padLeft; hEnd = padRight; vStart = padTop; vEnd = padBottom
        }
    }

    val slots = ArrayList<ControlRect>(cfg.totalSlots)
    for (seg in computeWeightedEdgeSegments(hEnd - hStart, cfg.weightsOf(CustomEdge.TOP), gap, b)) {
        slots.add(ControlRect(hStart + seg.first, y0, seg.second, b))
    }
    for (seg in computeWeightedEdgeSegments(hEnd - hStart, cfg.weightsOf(CustomEdge.BOTTOM), gap, b)) {
        slots.add(ControlRect(hStart + seg.first, y1 - b, seg.second, b))
    }
    for (seg in computeWeightedEdgeSegments(vEnd - vStart, cfg.weightsOf(CustomEdge.LEFT), gap, b)) {
        slots.add(ControlRect(x0, vStart + seg.first, b, seg.second))
    }
    for (seg in computeWeightedEdgeSegments(vEnd - vStart, cfg.weightsOf(CustomEdge.RIGHT), gap, b)) {
        slots.add(ControlRect(x1 - b, vStart + seg.first, b, seg.second))
    }
    return ControlLayout(button = b, pad = pad, slots = slots, buttonCount = slots.size)
}

/** 预设（4/8/12/16/18）与自定义布局的统一入口：[custom] 非空时走自定义引擎。 */
internal fun computeControlLayoutFor(
    width: Int,
    height: Int,
    density: Float,
    spacingPx: Int,
    buttonCount: Int,
    custom: CustomLayoutConfig?,
): ControlLayout = if (custom != null) {
    computeCustomControlLayout(width, height, density, spacingPx, custom)
} else {
    computeControlLayout(width, height, density, spacingPx, buttonCount)
}

internal fun controlGridHeightFor(
    width: Int,
    density: Float,
    gapPx: Int,
    buttonCount: Int,
    custom: CustomLayoutConfig?,
): Int = if (custom != null) {
    customControlGridHeight(width, density, gapPx, custom)
} else {
    controlGridHeight(width, density, gapPx, buttonCount)
}

// ───────────────────────── 模板 / 镜像 / 槽位重映射 ─────────────────────────

/** 内置自定义模板：[singlePage] 为单页时的第 1 页（含移动键）；[multiPages] 为多页时的推荐第 1/2 页。 */
internal class CustomLayoutTemplate(
    val id: String,
    val config: CustomLayoutConfig,
    val singlePage: List<PadAction>,
    val multiPages: List<List<PadAction>>,
)



internal val CUSTOM_TEMPLATE_BALANCED = CustomLayoutTemplate(
    id = "balanced",
    config = CustomLayoutConfig(
        topCount = 3, bottomCount = 3, leftCount = 2, rightCount = 2,
        corners = CornerOwnership.HORIZONTAL_FULL,
        topWeights = listOf(1.8f, 1.1f, 0.7f),
        bottomWeights = listOf(2.0f, 1.2f, 0.8f),
        leftWeights = listOf(1.3f, 0.9f),
        rightWeights = listOf(1.2f, 1.2f),
    ).normalized(),
    singlePage = listOf(
        PadAction.BACK, PadAction.HOME, PadAction.MOVE_PANEL,
        PadAction.CLICK, PadAction.SCROLL_DOWN, PadAction.SCROLL_UP,
        PadAction.RECENTS, PadAction.NOTIFICATIONS,
        PadAction.VOLUME_UP, PadAction.VOLUME_DOWN,
    ),
    multiPages = listOf(
        listOf(
            PadAction.BACK, PadAction.HOME, PadAction.NEXT_PAGE,
            PadAction.CLICK, PadAction.SCROLL_DOWN, PadAction.SCROLL_UP,
            PadAction.RECENTS, PadAction.NOTIFICATIONS,
            PadAction.VOLUME_UP, PadAction.VOLUME_DOWN,
        ),
        listOf(
            PadAction.MOVE_PANEL, PadAction.SCREENSHOT, PadAction.NEXT_PAGE,
            PadAction.KEYBOARD, PadAction.LONG_PRESS, PadAction.DRAG_LOCK,
            PadAction.QUICK_SETTINGS, PadAction.MINIMIZE,
            PadAction.RESIZE_PANEL, PadAction.POWER,
        ),
    ),
)

internal val CUSTOM_TEMPLATE_RIGHT_L = CustomLayoutTemplate(
    id = "right_l",
    config = CustomLayoutConfig(
        topCount = 0, bottomCount = 3, leftCount = 3, rightCount = 0,
        corners = CornerOwnership.HORIZONTAL_FULL,
        bottomWeights = listOf(0.8f, 1.2f, 1.8f),
        leftWeights = listOf(0.8f, 1.0f, 1.4f),
    ).normalized(),
    singlePage = listOf(
        PadAction.BACK, PadAction.HOME, PadAction.RECENTS,
        PadAction.MOVE_PANEL, PadAction.SCROLL_UP, PadAction.SCROLL_DOWN,
    ),
    multiPages = listOf(
        listOf(
            PadAction.BACK, PadAction.HOME, PadAction.RECENTS,
            PadAction.NEXT_PAGE, PadAction.SCROLL_UP, PadAction.SCROLL_DOWN,
        ),
        listOf(
            PadAction.MOVE_PANEL, PadAction.NOTIFICATIONS, PadAction.SCREENSHOT,
            PadAction.NEXT_PAGE, PadAction.VOLUME_UP, PadAction.VOLUME_DOWN,
        ),
    ),
)

internal val CUSTOM_TEMPLATE_BOTTOM_BAR = CustomLayoutTemplate(
    id = "bottom_bar",
    config = CustomLayoutConfig(
        topCount = 0, bottomCount = 3, leftCount = 0, rightCount = 0,
        corners = CornerOwnership.HORIZONTAL_FULL,
        bottomWeights = listOf(2.0f, 1.2f, 0.8f),
    ).normalized(),
    singlePage = listOf(PadAction.HOME, PadAction.BACK, PadAction.MOVE_PANEL),
    multiPages = listOf(
        listOf(PadAction.HOME, PadAction.BACK, PadAction.NEXT_PAGE),
        listOf(PadAction.RECENTS, PadAction.MOVE_PANEL, PadAction.NEXT_PAGE),
    ),
)

internal val CUSTOM_TEMPLATES: List<CustomLayoutTemplate> = listOf(
    CUSTOM_TEMPLATE_BALANCED,
    CUSTOM_TEMPLATE_RIGHT_L,
    CUSTOM_TEMPLATE_BOTTOM_BAR,
)

internal val CUSTOM_DEFAULT_CONFIG: CustomLayoutConfig = CUSTOM_TEMPLATE_BALANCED.config

/** 单页变体的备用动作池：模板之外的自定义结构新建槽位时依次取用。 */
private val GENERIC_PRIMARY_POOL = listOf(
    PadAction.BACK, PadAction.HOME, PadAction.RECENTS, PadAction.CLICK,
    PadAction.SCROLL_UP, PadAction.SCROLL_DOWN, PadAction.NOTIFICATIONS, PadAction.SCREENSHOT,
    PadAction.VOLUME_UP, PadAction.VOLUME_DOWN, PadAction.KEYBOARD, PadAction.MINIMIZE,
    PadAction.LONG_PRESS, PadAction.DRAG_LOCK, PadAction.SCROLL_LEFT, PadAction.SCROLL_RIGHT,
    PadAction.QUICK_SETTINGS, PadAction.POWER, PadAction.RESIZE_PANEL, PadAction.SETTINGS,
)

/** 副页（第 2..4 页）默认按键池：第一颗必为翻页键，其余为低频扩展功能。 */
internal val SECONDARY_PAGE_ACTION_POOL: List<PadAction> = listOf(
    PadAction.NEXT_PAGE,
    PadAction.VOLUME_UP, PadAction.VOLUME_DOWN, PadAction.VOLUME_MUTE,
    PadAction.MEDIA_PLAY_PAUSE, PadAction.MEDIA_PREVIOUS, PadAction.MEDIA_NEXT,
    PadAction.SCREENSHOT, PadAction.QUICK_SETTINGS, PadAction.LOCK_SCREEN,
    PadAction.POWER, PadAction.FLASHLIGHT, PadAction.KEYBOARD,
    PadAction.SWIPE_LEFT, PadAction.SWIPE_RIGHT, PadAction.SCROLL_LEFT, PadAction.SCROLL_RIGHT,
    PadAction.SETTINGS,
)

internal fun secondaryPageDefaults(slotCount: Int): List<PadAction> =
    List(slotCount.coerceAtLeast(0)) { SECONDARY_PAGE_ACTION_POOL.getOrElse(it) { PadAction.NONE } }

/** 与 [config] 结构完全相同的内置模板（用于默认键位），没有则 null。 */
internal fun templateMatching(config: CustomLayoutConfig): CustomLayoutTemplate? {
    val n = config.normalized()
    return CUSTOM_TEMPLATES.firstOrNull { it.config == n }
}

/**
 * 自定义布局某页的默认按键：命中内置模板时使用模板推荐动作，
 * 否则第 1 页以移动键 + 常用动作铺满，副页以翻页键 + 低频扩展铺满。
 */
internal fun customDefaultPageButtons(config: CustomLayoutConfig, page: Int, pageCount: Int): List<PadAction> {
    val total = config.totalSlots
    val tpl = templateMatching(config)
    if (tpl != null) {
        return when {
            page == 0 && pageCount <= 1 -> tpl.singlePage
            page == 0 -> tpl.multiPages[0]
            page == 1 -> tpl.multiPages[1]
            else -> secondaryPageDefaults(total)
        }
    }
    if (page > 0) return secondaryPageDefaults(total)
    return List(total) { i ->
        when {
            i == 0 -> PadAction.MOVE_PANEL
            else -> GENERIC_PRIMARY_POOL.getOrElse(i - 1) { PadAction.NONE }
        }
    }.let { list ->
        // 多页时第 1 页也要留一颗翻页键。
        if (pageCount > 1 && PadAction.NEXT_PAGE !in list && list.isNotEmpty()) {
            list.toMutableList().also { it[list.lastIndex] = PadAction.NEXT_PAGE }
        } else {
            list
        }
    }
}

/**
 * 套用模板：返回（配置, 4 页按键）。第 1 页按 [pageCount] 选用单页/多页变体，
 * 第 2 页为模板推荐，其余页为副页默认。
 */
internal fun templatePages(template: CustomLayoutTemplate, pageCount: Int): List<List<PadAction>> {
    val total = template.config.totalSlots
    return List(BUTTON_PAGE_MAX) { p ->
        when (p) {
            0 -> if (pageCount > 1) template.multiPages[0] else template.singlePage
            1 -> template.multiPages[1]
            else -> secondaryPageDefaults(total)
        }
    }
}

/**
 * 一键左右手镜像：交换左/右边的键数、权重与动作，反转顶/底边的权重与槽位顺序。
 * 执行两次严格还原。
 */
internal fun mirrorCustomLayoutHorizontally(
    config: CustomLayoutConfig,
    pages: List<List<PadAction>>,
): Pair<CustomLayoutConfig, List<List<PadAction>>> {
    val c = config.normalized()
    val mirrored = CustomLayoutConfig(
        topCount = c.topCount,
        bottomCount = c.bottomCount,
        leftCount = c.rightCount,
        rightCount = c.leftCount,
        corners = c.corners,
        topWeights = c.topWeights.reversed(),
        bottomWeights = c.bottomWeights.reversed(),
        leftWeights = c.rightWeights,
        rightWeights = c.leftWeights,
    )
    val newPages = pages.map { page ->
        val slots = page.toMutableList()
        while (slots.size < c.totalSlots) slots.add(PadAction.NONE)
        val top = slots.subList(c.edgeStart(CustomEdge.TOP), c.edgeStart(CustomEdge.TOP) + c.topCount)
        val bottom = slots.subList(c.edgeStart(CustomEdge.BOTTOM), c.edgeStart(CustomEdge.BOTTOM) + c.bottomCount)
        val left = slots.subList(c.edgeStart(CustomEdge.LEFT), c.edgeStart(CustomEdge.LEFT) + c.leftCount)
        val right = slots.subList(c.edgeStart(CustomEdge.RIGHT), c.edgeStart(CustomEdge.RIGHT) + c.rightCount)
        top.reversed() + bottom.reversed() + right + left
    }
    return mirrored to newPages
}

/**
 * 键数变化时按 (边, 边内序号) 保留原有动作；新增槽位为「无」，被删除的槽位随之丢弃。
 */
internal fun remapPagesForConfigChange(
    old: CustomLayoutConfig,
    new: CustomLayoutConfig,
    pages: List<List<PadAction>>,
): List<List<PadAction>> {
    val o = old.normalized()
    val n = new.normalized()
    return pages.map { page ->
        val out = MutableList(n.totalSlots) { PadAction.NONE }
        for (edge in CustomEdge.ALL) {
            val keep = minOf(o.countOf(edge), n.countOf(edge))
            for (i in 0 until keep) {
                out[n.slotOf(edge, i)] = page.getOrElse(o.slotOf(edge, i)) { PadAction.NONE }
            }
        }
        out
    }
}

/** 设置页 / 无障碍用的槽位描述所需的（边, 序号, 该边键数）。 */
internal fun customSlotEdgeInfo(config: CustomLayoutConfig, slot: Int): Triple<CustomEdge, Int, Int>? {
    val loc = config.locate(slot) ?: return null
    return Triple(loc.first, loc.second, config.countOf(loc.first))
}
