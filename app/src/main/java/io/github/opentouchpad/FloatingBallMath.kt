package io.github.opentouchpad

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
    CANCELLED_BY_DIRECTION_CHANGE,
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
    adjacentSlopPx: Float = 0f,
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
        val switchAt = boundaryFromCur + hysteresisBonusDeg
        if (curDist < switchAt && curDist < sep - 2f) return currentLockedOrActiveDir

        // A small sideways correction near the hub sweeps a much larger angle.
        // Protect adjacent 8-way sectors only. Keep the last 4° of even a narrow
        // diagonal directly reachable, without a timer or extra MOVE requirement.
        if (diagonalEnabled && sep == 45f && adjacentSlopPx > 0f && curDist < sep - 4f) {
            val extra = Math.toDegrees(kotlin.math.atan2(adjacentSlopPx, kotlin.math.hypot(dx, dy)).toDouble())
            if (curDist < switchAt + extra) return currentLockedOrActiveDir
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

private const val BALL_CANCEL_SECTOR_CROSS_MIN_ANGLE_DEG = 22f
private const val BALL_CANCEL_TURN_MIN_ANGLE_DEG = 50f
private const val BALL_CANCEL_TURN_MAX_ANGLE_DEG = 145f
private const val BALL_CANCEL_TURN_PERP_RATIO = 0.72f

/**
 * 悬浮球两阶段（短滑 / 长滑）手势追踪与回退打断状态机。
 * - 兼容单阶段短滑、中心迟滞取消（<= cancelThreshold）与滑向其他方向锁存取消；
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
    var isCancelledByDirectionChange: Boolean = false
        private set
    val isCancelled: Boolean
        get() = isCancelledByReturn || isCancelledByDirectionChange
    private var armAngleDeg: Float = 0f
    private var railAnchorDx: Float = 0f
    private var railAnchorDy: Float = 0f
    private var hasMotionAnchor: Boolean = false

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
     * 两阶段（IDLE / SHORT / LONG / CANCELLED）状态更新（向后兼容 4 参重载），热路径零分配。
     */
    fun updateMove(
        distPx: Float,
        direction: SwipeDirection,
        hasLongAction: Boolean,
        allowDistanceLong: Boolean,
    ): BallSwipeTransition = updateMove(
        distPx = distPx,
        direction = direction,
        hasLongAction = hasLongAction,
        allowDistanceLong = allowDistanceLong,
        dx = Float.NaN,
        dy = Float.NaN,
        rawDirection = direction,
        cancelOnDirectionChange = false,
        cancelTurnThresholdPx = 0f,
        cancelOnReturn = true,
    )

    /**
     * 两阶段（IDLE / SHORT / LONG / CANCELLED）状态更新，热路径零分配。
     * - 当 [cancelOnReturn] 为 true 时，拉回中心圈（<= cancelThreshold）触发 [BallSwipeTransition.CANCELLED_BY_RETURN]；
     * - 当 [cancelOnDirectionChange] 为 true 时，已触发方向后滑向其他方向（跨方向扇区或远距侧向折转）
     *   将立即进入锁存取消态 [BallSwipeTransition.CANCELLED_BY_DIRECTION_CHANGE]，直至抬手 [reset] 才解锁，
     *   避免误触发其他方向或单击/双击。
     */
    fun updateMove(
        distPx: Float,
        direction: SwipeDirection,
        hasLongAction: Boolean,
        allowDistanceLong: Boolean,
        dx: Float,
        dy: Float,
        rawDirection: SwipeDirection,
        cancelOnDirectionChange: Boolean,
        cancelTurnThresholdPx: Float = 0f,
        cancelOnReturn: Boolean = true,
    ): BallSwipeTransition {
        if (isCancelledByDirectionChange) {
            return BallSwipeTransition.NONE
        }

        val hasCoords = dx.isFinite() && dy.isFinite()

        if (stage == BallSwipeStage.IDLE || stage == BallSwipeStage.CANCELLED) {
            if (distPx < swipeThresholdPx) return BallSwipeTransition.NONE
            activeDirection = direction
            isLongLatchedByHold = false
            isCancelledByReturn = false
            isCancelledByDirectionChange = false
            hasArmedSwipe = true
            seedMotionAnchor(dx, dy, hasCoords)
            return if (hasLongAction && allowDistanceLong && distPx >= longThresholdsByDir[direction.ordinal]) {
                stage = BallSwipeStage.LONG
                BallSwipeTransition.ENTERED_LONG_BY_DISTANCE
            } else {
                stage = BallSwipeStage.SHORT
                BallSwipeTransition.ENTERED_SHORT
            }
        }

        val currentDir = activeDirection
        if (cancelOnDirectionChange && currentDir != null &&
            shouldCancelByDirectionChange(
                currentDir = currentDir,
                rawDirection = rawDirection,
                dx = dx,
                dy = dy,
                hasCoords = hasCoords,
                cancelTurnThresholdPx = cancelTurnThresholdPx,
            )
        ) {
            stage = BallSwipeStage.CANCELLED
            activeDirection = null
            isLongLatchedByHold = false
            hasArmedSwipe = false
            isCancelledByReturn = false
            isCancelledByDirectionChange = true
            hasMotionAnchor = false
            return BallSwipeTransition.CANCELLED_BY_DIRECTION_CHANGE
        }

        val returnedToCenter = cancelOnReturn && if (cancelOnDirectionChange && hasCoords) {
            val rawDist = kotlin.math.hypot(dx, dy)
            rawDist < swipeThresholdPx && rawDist <= cancelThresholdPx
        } else {
            distPx < swipeThresholdPx && distPx <= cancelThresholdPx
        }
        if (returnedToCenter) {
            stage = BallSwipeStage.CANCELLED
            activeDirection = null
            isLongLatchedByHold = false
            hasArmedSwipe = false
            isCancelledByReturn = true
            isCancelledByDirectionChange = false
            hasMotionAnchor = false
            return BallSwipeTransition.CANCELLED_BY_RETURN
        }

        val effectiveDir = if (cancelOnDirectionChange && currentDir != null) currentDir else direction
        val dirChanged = currentDir != effectiveDir
        if (dirChanged) {
            seedMotionAnchor(dx, dy, hasCoords)
        }
        if (stage == BallSwipeStage.SHORT) {
            activeDirection = effectiveDir
            if (hasLongAction && allowDistanceLong && distPx >= longThresholdsByDir[effectiveDir.ordinal]) {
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
            activeDirection = effectiveDir
            isLongLatchedByHold = false
            if (hasLongAction && allowDistanceLong && distPx >= longThresholdsByDir[effectiveDir.ordinal]) {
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

        if (!isLongLatchedByHold && (!allowDistanceLong || distPx <= retractThresholdsByDir[effectiveDir.ordinal])) {
            stage = BallSwipeStage.SHORT
            return BallSwipeTransition.RETRACTED_TO_SHORT
        }

        return BallSwipeTransition.NONE
    }

    private fun seedMotionAnchor(dx: Float, dy: Float, hasCoords: Boolean) {
        if (hasCoords) {
            railAnchorDx = dx
            railAnchorDy = dy
            armAngleDeg = Math.toDegrees(kotlin.math.atan2(dy.toDouble(), dx.toDouble())).toFloat()
            hasMotionAnchor = true
        } else {
            railAnchorDx = 0f
            railAnchorDy = 0f
            armAngleDeg = 0f
            hasMotionAnchor = false
        }
    }

    private fun shouldCancelByDirectionChange(
        currentDir: SwipeDirection,
        rawDirection: SwipeDirection,
        dx: Float,
        dy: Float,
        hasCoords: Boolean,
        cancelTurnThresholdPx: Float,
    ): Boolean {
        if (!hasCoords) {
            return rawDirection != currentDir
        }
        if (!hasMotionAnchor) {
            seedMotionAnchor(dx, dy, true)
            return false
        }
        val rawDist = kotlin.math.hypot(dx, dy)
        val ux = swipeDirectionUnitX(currentDir)
        val uy = swipeDirectionUnitY(currentDir)
        val stepDx = dx - railAnchorDx
        val stepDy = dy - railAnchorDy
        val stepDist = kotlin.math.hypot(stepDx, stepDy)
        val stepAlong = stepDx * ux + stepDy * uy
        val stepPerp = kotlin.math.abs(-stepDx * uy + stepDy * ux)

        // 1. 跨方向扇区取消：已离开中心取消圈，且相对锚点有真实转向位移与角度偏移，切入其他方向扇区即打断
        val minSectorDiversionPx = swipeThresholdPx * 0.55f
        if (rawDirection != currentDir && rawDist > cancelThresholdPx && stepDist >= minSectorDiversionPx) {
            val curAngleDeg = Math.toDegrees(kotlin.math.atan2(dy.toDouble(), dx.toDouble())).toFloat()
            if (angularDistanceDeg(curAngleDeg, armAngleDeg) >= BALL_CANCEL_SECTOR_CROSS_MIN_ANGLE_DEG) {
                return true
            }
        }

        // 2. 远距侧向折转取消（L 型 / 侧甩）：沿当前轨道拉远后向两侧明显折转时，无需跨越原扇区边界即可即时打断
        val effectiveTurnThreshold = if (cancelTurnThresholdPx > 0f) {
            cancelTurnThresholdPx
        } else {
            swipeThresholdPx * 1.25f
        }
        if (stepDist >= effectiveTurnThreshold && stepPerp >= effectiveTurnThreshold * BALL_CANCEL_TURN_PERP_RATIO) {
            val turnAngleOffActive = Math.toDegrees(
                kotlin.math.atan2(stepPerp.toDouble(), stepAlong.toDouble()),
            ).toFloat()
            if (turnAngleOffActive in BALL_CANCEL_TURN_MIN_ANGLE_DEG..BALL_CANCEL_TURN_MAX_ANGLE_DEG) {
                return true
            }
        }

        // 3. 仅当手指明显沿当前轨道正向推进（±36° 内）或笔直回拉（±20° 内且尚未进入中心圈）时同步推进轨道锚点，
        // 既确保自然弧线滑动与二阶回拉降阶零误触发，又杜绝慢速侧移拖走锚点或穿心折返延迟。
        val curAlong = dx * ux + dy * uy
        if ((stepAlong > 0f && stepAlong >= stepPerp * 1.35f) ||
            (stepAlong < 0f && stepPerp <= (-stepAlong) * 0.36f && curAlong >= cancelThresholdPx)
        ) {
            railAnchorDx = dx
            railAnchorDy = dy
        }
        return false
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
        isCancelledByDirectionChange = false
        armAngleDeg = 0f
        railAnchorDx = 0f
        railAnchorDy = 0f
        hasMotionAnchor = false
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

/**
 * 解析悬浮球静止与交互状态下的不透明度，始终保持用户设定的透明度（20%–100%），
 * 杜绝在触摸、长按或拖拽时突然跳变至 100% 满透明度导致画面刺眼变亮。
 */
internal fun resolveBallRestingAlpha(opacityPercent: Int): Float =
    opacityPercent.coerceIn(20, 100) / 100f
