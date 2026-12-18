package io.github.opentouchpad

import kotlin.math.roundToInt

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
    if (ox - radius >= minX && ox + radius <= maxX && oy - radius >= minY && oy + radius <= maxY) {
        return RadialValidArc(hasValid = true, isFullCircle = true, startDeg = 0f, endDeg = 360f)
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
    hubRadiusPx: Float = 0f,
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
    val hubClearance = if (hubRadiusPx > 0f) hubRadiusPx + halfBtn + safeGap else 0f
    val baseRadius = maxOf(radiusPx, safeButton * 0.6f, hubClearance)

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
        for (iteration in 0 until 40) {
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
            if (!moved) break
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

/** Keep the cancellation area inside the inner edge of the nearest button, including fallback layouts. */
internal fun resolveRadialCancelDeadzone(
    layout: RadialMenuLayout,
    requestedPx: Float,
    buttonRadiusPx: Float,
): Float {
    val nearest = layout.items.minOfOrNull {
        kotlin.math.hypot(it.centerX - layout.originX, it.centerY - layout.originY)
    } ?: return requestedPx
    return minOf(requestedPx, maxOf(nearest * 0.5f, nearest - buttonRadiusPx))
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
