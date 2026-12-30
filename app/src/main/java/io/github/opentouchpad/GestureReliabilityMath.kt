package io.github.opentouchpad

import kotlin.math.hypot
import kotlin.math.roundToInt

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

internal data class ClampedSwipeSegment(
    val startX: Float,
    val startY: Float,
    val endX: Float,
    val endY: Float,
)

/**
 * Resolves an edge-safe swipe/scroll stroke inside `[0, screenW - 1] x [0, screenH - 1]`.
 * When the cursor is on or near a screen boundary and clamping `(start + d)` collapses the
 * travel below [minDistancePx] (turning a scroll/swipe into a stationary tap), shifts the
 * starting point inward along the opposite direction to preserve scroll direction and span.
 * Returns `null` if the requested delta or screen dimensions cannot produce a valid swipe.
 */
internal fun resolveClampedSwipeSegment(
    cursorX: Float,
    cursorY: Float,
    dx: Float,
    dy: Float,
    screenW: Int,
    screenH: Int,
    minDistancePx: Float = MIN_DRAG_DISTANCE_PX,
): ClampedSwipeSegment? {
    if (!dx.isFinite() || !dy.isFinite() || !minDistancePx.isFinite() || screenW <= 0 || screenH <= 0) {
        return null
    }
    val effectiveMin = minDistancePx.coerceAtLeast(MIN_DRAG_DISTANCE_PX)
    if (hypot(dx, dy) < effectiveMin) return null

    var x0 = clampGestureCoord(cursorX, screenW)
    var y0 = clampGestureCoord(cursorY, screenH)
    var x1 = clampGestureCoord(x0 + dx, screenW)
    var y1 = clampGestureCoord(y0 + dy, screenH)

    if (hypot(x1 - x0, y1 - y0) < effectiveMin) {
        x0 = clampGestureCoord(x1 - dx, screenW)
        y0 = clampGestureCoord(y1 - dy, screenH)
        x1 = clampGestureCoord(x0 + dx, screenW)
        y1 = clampGestureCoord(y0 + dy, screenH)
    }

    if (hypot(x1 - x0, y1 - y0) < effectiveMin) return null
    return ClampedSwipeSegment(x0, y0, x1, y1)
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

internal const val ORIENTATION_UNDEFINED_VALUE = 0
internal const val ORIENTATION_PORTRAIT_VALUE = 1
internal const val ORIENTATION_LANDSCAPE_VALUE = 2

internal const val CONFIG_BOUNDS_SETTLE_DELAY_MS = 120L
internal const val UNLOCK_BOUNDS_SETTLE_DELAY_MS = 160L
internal val WAKE_BOUNDS_SETTLE_DELAYS_MS: LongArray = longArrayOf(160L, 480L)

internal data class ResolvedDisplayMetrics(
    val width: Int,
    val height: Int,
    val isLandscape: Boolean,
)

/**
 * 综合窗口指标与实时逻辑 Display 尺寸解析当前屏幕宽高与横竖屏状态：
 * - 非配置变更回调期间（息屏唤醒、解锁、触摸按下）若实时 Display 与窗口指标不一致，优先采信实时 Display，
 *   防止 Android 11+ 无障碍服务 Context 缓存旧的横屏 Configuration / maximumWindowMetrics；
 * - 配置变更回调期间优先采信与新 Configuration 方向一致的一方；若两者同步滞后 1 帧且非近似方形屏，
 *   立即按新方向修正宽高，避免首帧以旧横屏坐标构建悬浮球；
 * - 对非近似方形屏幕（长短边比 > 1.3），横竖屏严格与最终宽高比保持一致，消除旧 Configuration.orientation 脱节；
 * - 对折叠屏展开态/近似方形内屏（长短边比 <= 1.3），保留原始宽高与配置方向不被误翻转。
 */
internal fun resolveDisplayMetrics(
    metricsWidth: Int,
    metricsHeight: Int,
    displayWidth: Int,
    displayHeight: Int,
    configOrientation: Int,
    fromConfigChange: Boolean,
    trustWindowMetrics: Boolean,
): ResolvedDisplayMetrics {
    val mw = metricsWidth.coerceAtLeast(0)
    val mh = metricsHeight.coerceAtLeast(0)
    val dw = displayWidth.coerceAtLeast(0)
    val dh = displayHeight.coerceAtLeast(0)
    val hasMetrics = mw > 0 && mh > 0
    val hasDisplay = dw > 0 && dh > 0
    val hasExplicitOrient = configOrientation == ORIENTATION_LANDSCAPE_VALUE ||
        configOrientation == ORIENTATION_PORTRAIT_VALUE
    val configIsLand = configOrientation == ORIENTATION_LANDSCAPE_VALUE

    var w: Int
    var h: Int
    var displayOverrodeMetrics = false

    if (trustWindowMetrics) {
        if (hasDisplay && hasMetrics) {
            if (dw != mw || dh != mh) {
                val metricsMatchesConfig = hasExplicitOrient && mw != mh && (mw > mh) == configIsLand
                val displayMatchesConfig = hasExplicitOrient && dw != dh && (dw > dh) == configIsLand
                if (fromConfigChange && metricsMatchesConfig && !displayMatchesConfig) {
                    w = mw
                    h = mh
                } else {
                    w = dw
                    h = dh
                    displayOverrodeMetrics = true
                }
            } else {
                w = dw
                h = dh
            }
        } else if (hasDisplay) {
            w = dw
            h = dh
        } else {
            w = mw
            h = mh
        }

        if (fromConfigChange && hasExplicitOrient && w > 0 && h > 0 && w != h) {
            val longSide = maxOf(w, h)
            val shortSide = minOf(w, h)
            if (longSide * 10 > shortSide * 13 && (w > h) != configIsLand) {
                val tmp = w
                w = h
                h = tmp
            }
        }
    } else {
        val baseW = if (hasDisplay) dw else mw
        val baseH = if (hasDisplay) dh else mh
        if (fromConfigChange && hasExplicitOrient) {
            val resolved = resolveScreenBounds(baseW, baseH, configIsLand, trustWindowMetrics = false)
            w = resolved.x
            h = resolved.y
        } else {
            w = baseW
            h = baseH
        }
    }

    val isLandscape = if (w > 0 && h > 0 && w != h) {
        val longSide = maxOf(w, h)
        val shortSide = minOf(w, h)
        val clearlyDirectional = longSide * 10 > shortSide * 13
        when {
            displayOverrodeMetrics || clearlyDirectional -> w > h
            hasExplicitOrient -> configIsLand
            else -> w > h
        }
    } else {
        configIsLand
    }

    return ResolvedDisplayMetrics(width = w, height = h, isLandscape = isLandscape)
}

internal fun isOverlayBallOutOfBounds(
    x: Int,
    y: Int,
    ballSize: Int,
    screenW: Int,
    screenH: Int,
): Boolean {
    if (screenW <= 0 || screenH <= 0 || ballSize <= 0) return false
    val clamped = clampFloatingBallPosition(x, y, ballSize, screenW, screenH)
    return clamped.x != x || clamped.y != y
}

internal fun shouldCancelDragForDisplayChange(
    prevWidth: Int,
    prevHeight: Int,
    prevRotation: Int,
    newWidth: Int,
    newHeight: Int,
    newRotation: Int,
): Boolean = prevWidth > 0 && prevHeight > 0 &&
    (prevRotation != newRotation || prevWidth != newWidth || prevHeight != newHeight)

internal fun shouldRebuildPanelForDisplayState(
    screenW: Int,
    screenH: Int,
    isLandscape: Boolean,
    displayRotation: Int,
    lastPanelScreenW: Int,
    lastPanelScreenH: Int,
    lastPanelLandscape: Boolean,
    lastPanelDisplayRotation: Int,
    landscapeAutoHidden: Boolean,
    expectedAutoHidden: Boolean,
    attachedWindowRotation: Int = displayRotation,
    isBallWindowOutOfBounds: Boolean = false,
): Boolean =
    screenW != lastPanelScreenW ||
        screenH != lastPanelScreenH ||
        isLandscape != lastPanelLandscape ||
        (lastPanelDisplayRotation >= 0 && displayRotation != lastPanelDisplayRotation) ||
        (attachedWindowRotation >= 0 && attachedWindowRotation != displayRotation) ||
        landscapeAutoHidden != expectedAutoHidden ||
        isBallWindowOutOfBounds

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
    cursorCoord.roundToInt() - cursorHotspotOffset(sizePx).toInt()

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
/** 省电时优先保持均匀整帧间隔。60/90/120/144Hz 分别步进 60/45/60/48 次每秒，仅影响装饰。 */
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

private const val HOLD_STILL_DELAY_NS = 400_000_000L
// 预留 VSync 抖动余量，60/90/120/144 Hz 下分别每 2/3/4/5 帧旋转一次。
internal const val STILL_HOLD_INTERVAL_NS = 31_000_000L

internal fun ringFrameIntervalNs(
    normalIntervalNs: Long,
    holding: Boolean,
    lastActivityNs: Long,
    frameTimeNs: Long,
): Long = if (holding && frameTimeNs - lastActivityNs >= HOLD_STILL_DELAY_NS) {
    maxOf(normalIntervalNs, STILL_HOLD_INTERVAL_NS)
} else {
    normalIntervalNs
}

/** Choreographer 在延时到期后的 VSync 才回调，提前少许挂帧，并扣除本帧已耗时间。 */
internal fun decorativeFrameDelayMs(lastStepNs: Long, nowNs: Long, intervalNs: Long): Long {
    if (intervalNs <= 0L || lastStepNs <= 0L) return 0L
    val elapsedNs = (nowNs - lastStepNs).coerceAtLeast(0L)
    return ((intervalNs - elapsedNs - 3_000_000L) / 1_000_000L).coerceAtLeast(0L)
}

internal fun shouldStepPacedFrame(
    nowNs: Long,
    lastStepNs: Long,
    minIntervalNs: Long,
): Boolean {
    if (minIntervalNs <= 0L || lastStepNs <= 0L || nowNs < lastStepNs) return true
    return (nowNs - lastStepNs) >= minIntervalNs
}

// ───────────────────────── 键盘弹出自动收起边沿触发决策纯逻辑 ─────────────────────────

internal enum class KeyboardMinimizeAction {
    NONE,
    MINIMIZE_FOR_KEYBOARD,
    RESTORE_FROM_KEYBOARD,
}

internal data class KeyboardMinimizeDecision(
    val action: KeyboardMinimizeAction,
    val nextImeVisible: Boolean,
    val nextAwaitImeBaseline: Boolean,
)

/**
 * 边沿触发式键盘自动收起决策：
 * - 仅在键盘从不可见变为可见（上升沿）且未处于手动展开抑制态时自动收起面板；
 * - 若用户在键盘保持打开期间手动展开面板，则保持展开不再重复收起，直到键盘真正关闭后再重新武装；
 * - 键盘关闭时若当前由键盘触发收起则自动还原，同时清除抑制态。
 */
internal fun resolveKeyboardMinimizeDecision(
    minimizeOnKeyboard: Boolean,
    minimized: Boolean,
    minimizedByKeyboard: Boolean,
    imeVisible: Boolean,
    wasImeVisible: Boolean,
    awaitImeBaseline: Boolean,
): KeyboardMinimizeDecision {
    if (!minimizeOnKeyboard) {
        return KeyboardMinimizeDecision(
            action = if (minimizedByKeyboard) KeyboardMinimizeAction.RESTORE_FROM_KEYBOARD else KeyboardMinimizeAction.NONE,
            nextImeVisible = false,
            nextAwaitImeBaseline = false,
        )
    }
    if (minimized && !minimizedByKeyboard) {
        return KeyboardMinimizeDecision(
            action = KeyboardMinimizeAction.NONE,
            nextImeVisible = imeVisible,
            nextAwaitImeBaseline = false,
        )
    }
    if (!imeVisible) {
        return KeyboardMinimizeDecision(
            action = if (minimizedByKeyboard) KeyboardMinimizeAction.RESTORE_FROM_KEYBOARD else KeyboardMinimizeAction.NONE,
            nextImeVisible = false,
            nextAwaitImeBaseline = false,
        )
    }
    if (minimized) {
        return KeyboardMinimizeDecision(
            action = KeyboardMinimizeAction.NONE,
            nextImeVisible = true,
            nextAwaitImeBaseline = false,
        )
    }
    return KeyboardMinimizeDecision(
        action = if (!wasImeVisible && !awaitImeBaseline) {
            KeyboardMinimizeAction.MINIMIZE_FOR_KEYBOARD
        } else {
            KeyboardMinimizeAction.NONE
        },
        nextImeVisible = true,
        nextAwaitImeBaseline = false,
    )
}

/**
 * 判断光标悬浮窗是否应当可见：
 * 仅在未最小化且未处于横屏自动隐藏态时显示，防止横屏自动隐藏残留冻结光标及冷启/重载首帧闪现。
 */
internal fun shouldShowCursorOverlay(
    minimized: Boolean,
    autoHiddenInLandscape: Boolean,
): Boolean = !minimized && !autoHiddenInLandscape
