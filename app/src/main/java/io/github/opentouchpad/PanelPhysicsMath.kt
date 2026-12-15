package io.github.opentouchpad

import kotlin.math.pow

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

    fun computeVelocityInto(
        out: FloatArray,
        nowNs: Long,
        windowNs: Long = WINDOW_NS,
        stopTimeoutNs: Long = STOP_TIMEOUT_NS,
        minDtNs: Long = MIN_DT_NS,
        suppressReversedTail: Boolean = false,
    ) {
        if (count < 2) {
            out[0] = 0f
            out[1] = 0f
            return
        }
        val lastOffset = count - 1
        val lastIdx = (head + lastOffset) % CAPACITY
        val lastTime = times[lastIdx]
        if (nowNs - lastTime > stopTimeoutNs) {
            out[0] = 0f
            out[1] = 0f
            return
        }

        // Only fit a continuous run of samples ending at the last movement.
        var tailStart = lastIdx
        var startOffset = lastOffset
        var newerTime = lastTime
        var offset = lastOffset - 1
        while (offset >= 0) {
            val idx = (head + offset) % CAPACITY
            val t = times[idx]
            if (lastTime - t > windowNs || newerTime - t > stopTimeoutNs) {
                break
            }
            if (suppressReversedTail && lastTime - times[tailStart] < minDtNs) tailStart = idx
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
        if (spanNs < minDtNs) {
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
        // A recent stop or reversal must not fling in the previous direction.
        if (denom < 1e-12 || (suppressReversedTail &&
                numX * (xs[lastIdx] - xs[tailStart]) + numY * (ys[lastIdx] - ys[tailStart]) <= 0.0)
        ) {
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
