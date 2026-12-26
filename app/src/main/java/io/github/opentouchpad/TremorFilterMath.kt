package io.github.opentouchpad

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin

// ───────────────────────── 自适应震颤滤波纯数学状态机（零 android.* / 热路径零分配） ─────────────────────────

internal const val TREMOR_STRENGTH_MIN_PERCENT = 20
internal const val TREMOR_STRENGTH_MAX_PERCENT = 100
internal const val TREMOR_STRENGTH_STEP_PERCENT = 10
internal const val TREMOR_STRENGTH_DEFAULT_PERCENT = 60

private const val TWO_PI_F = (2.0 * PI).toFloat()
private const val TREMOR_MIN_FREQ_HZ = 3.0f
private const val TREMOR_MAX_FREQ_HZ = 12.0f
private const val TREMOR_INIT_FREQ_HZ = 5.5f
private const val TREMOR_MIN_OMEGA = TWO_PI_F * TREMOR_MIN_FREQ_HZ
private const val TREMOR_MAX_OMEGA = TWO_PI_F * TREMOR_MAX_FREQ_HZ
private const val TREMOR_INIT_OMEGA = TWO_PI_F * TREMOR_INIT_FREQ_HZ

private const val TREMOR_PAUSE_NS = 120_000_000L
private const val TREMOR_PAUSE_SEC = 0.120f
private const val TREMOR_STILL_DECAY_DELAY_SEC = 0.025f
private const val TREMOR_ANCHOR_CAPACITY = 16
private const val TREMOR_ANCHOR_MIN_AGE_NS = 25_000_000L
private const val TREMOR_ANCHOR_MAX_AGE_NS = 100_000_000L
private const val TREMOR_ANCHOR_MAX_SHIFT_DP = 18f

/** 将震颤防抖强度规范化到 [20, 100] 且按 10% 步进对齐。 */
internal fun normalizeTremorStrengthPercent(raw: Int): Int {
    val clamped = raw.coerceIn(TREMOR_STRENGTH_MIN_PERCENT, TREMOR_STRENGTH_MAX_PERCENT)
    val offset = clamped - TREMOR_STRENGTH_MIN_PERCENT
    return TREMOR_STRENGTH_MIN_PERCENT +
        ((offset + TREMOR_STRENGTH_STEP_PERCENT / 2) / TREMOR_STRENGTH_STEP_PERCENT) *
        TREMOR_STRENGTH_STEP_PERCENT
}

/**
 * 垂直手抖引起的触控弹跳判定：在抬手后极短窗口内、紧贴抬手点再次触碰时判定为误触弹跳。
 */
internal fun isTremorTouchBounce(
    elapsedSinceUpNs: Long,
    distFromLastUpPx: Float,
    density: Float,
    strengthPercent: Int,
): Boolean {
    if (elapsedSinceUpNs <= 0L || !distFromLastUpPx.isFinite()) return false
    val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
    val strength = normalizeTremorStrengthPercent(strengthPercent) / 100f
    val windowNs = ((30f + 35f * strength) * 1_000_000f).toLong()
    val maxDistPx = (10f + 6f * strength) * safeDensity
    return elapsedSinceUpNs <= windowNs && distFromLastUpPx <= maxDistPx
}

/**
 * 面向帕金森（3–7 Hz）及特发性震颤（4–12 Hz）的零分配自适应震颤抑制引擎：
 * 1. 非周期尖峰限幅：抑制突发肌阵挛/方向反转剧烈跳变，保留平滑同向快甩；
 * 2. 双极点低频趋势估计 + 双谐波 WFLC（Weighted-Frequency Fourier Linear Combiner）：
 *    在线追踪主震颤频率 f0 与 2*f0，按真实帧间隔 dt 递推相位（60–240Hz 刷新率无关）；
 * 3. 路径直度（Efficiency Ratio）与能量比自适应门控：稳定移动时接近零延迟透传，抖动时平滑介入；
 * 4. 接收目标预测引擎的终端锁定反馈 [terminalLockBoost]，在进入小按钮瞄准区时吸收终端意图震颤；
 * 5. 内置定长抬手锚点环缓冲，防止抬手瞬间意向抖动把轻点拉出目标外。
 */
internal class MutablePointerTremorFilter {
    private var omega0 = TREMOR_INIT_OMEGA
    private var phase = 0f

    // 1st and 2nd harmonic NLMS weights for X and Y velocity residuals (dp/s)
    private var wx1s = 0f
    private var wx1c = 0f
    private var wx2s = 0f
    private var wx2c = 0f
    private var wy1s = 0f
    private var wy1c = 0f
    private var wy2s = 0f
    private var wy2c = 0f

    // Two-pole low-pass voluntary velocity estimate (dp/s)
    private var lp1Vx = 0f
    private var lp1Vy = 0f
    private var lowVx = 0f
    private var lowVy = 0f

    // Sliding efficiency-ratio and energy accumulators
    private var speedEnvDp = 0f
    private var netVx = 0f
    private var netVy = 0f
    private var totalSpeed = 0f
    private var netResVx = 0f
    private var netResVy = 0f
    private var totalResSpeed = 0f
    private var resEfficiencyRatio = 1f
    private var stillTimeSec = 0f
    private var prevRawVx = 0f
    private var prevRawVy = 0f
    private var hasPrevRawVel = false
    private var calmMoveSec = 0f
    private var lowEnergy = 0f
    private var tremorEnergy = 0f

    // Net filtered displacement since touch down (dp)
    private var cumDxDp = 0f
    private var cumDyDp = 0f

    // Fixed primitive ring buffer for pre-lift release-anchor rollback
    private val anchorTimeNs = LongArray(TREMOR_ANCHOR_CAPACITY)
    private val anchorX = FloatArray(TREMOR_ANCHOR_CAPACITY)
    private val anchorY = FloatArray(TREMOR_ANCHOR_CAPACITY)
    private var anchorHead = 0
    private var anchorCount = 0

    var dx: Float = 0f
        private set
    var dy: Float = 0f
        private set
    var voluntaryVxDpPerSec: Float = 0f
        private set
    var voluntaryVyDpPerSec: Float = 0f
        private set
    var voluntarySpeedDpPerSec: Float = 0f
        private set
    var efficiencyRatio: Float = 1f
        private set
    var tremorConfidence: Float = 0f
        private set
    var netTravelDp: Float = 0f
        private set

    val estimatedFreqHz: Float
        get() = omega0 / TWO_PI_F

    /** 震颤激活期间压缩动态加速倍率，防止原地高频往复抖动被指针加速放大。 */
    fun accelCapMultiplier(strengthPercent: Int): Float {
        val strength = normalizeTremorStrengthPercent(strengthPercent) / 100f
        return (1f - tremorConfidence * strength * 0.90f).coerceIn(0.10f, 1f)
    }

    /** 震颤期间为轻点判定提供基础防抖缓冲与活跃震颤附加缓冲（dp），覆盖首半周期手抖。 */
    fun extraTapSlopDp(strengthPercent: Int): Float {
        val strength = normalizeTremorStrengthPercent(strengthPercent) / 100f
        return (2.5f + 3.5f * smoothRamp(tremorConfidence, 0.20f, 0.70f)) * strength
    }

    fun reset() {
        omega0 = TREMOR_INIT_OMEGA
        clearPauseState()
        cumDxDp = 0f
        cumDyDp = 0f
        anchorHead = 0
        anchorCount = 0
        clearOutput()
        netTravelDp = 0f
    }

    private fun clearOutput() {
        dx = 0f
        dy = 0f
        voluntaryVxDpPerSec = 0f
        voluntaryVyDpPerSec = 0f
        voluntarySpeedDpPerSec = 0f
    }

    private fun clearPauseState() {
        clearKinematics()
        clearHarmonicWeights()
        phase = 0f
        tremorConfidence = 0f
        efficiencyRatio = 1f
    }

    private fun clearHarmonicWeights() {
        wx1s = 0f
        wx1c = 0f
        wx2s = 0f
        wx2c = 0f
        wy1s = 0f
        wy1c = 0f
        wy2s = 0f
        wy2c = 0f
    }

    private fun clearKinematics() {
        lp1Vx = 0f
        lp1Vy = 0f
        lowVx = 0f
        lowVy = 0f
        speedEnvDp = 0f
        netVx = 0f
        netVy = 0f
        totalSpeed = 0f
        netResVx = 0f
        netResVy = 0f
        totalResSpeed = 0f
        resEfficiencyRatio = 1f
        stillTimeSec = 0f
        prevRawVx = 0f
        prevRawVy = 0f
        hasPrevRawVel = false
        calmMoveSec = 0f
        lowEnergy = 0f
        tremorEnergy = 0f
    }

    fun step(
        rawDxPx: Float,
        rawDyPx: Float,
        elapsedNs: Long,
        density: Float,
        strengthPercent: Int = TREMOR_STRENGTH_DEFAULT_PERCENT,
        terminalLockBoost: Float = 0f,
    ) {
        if (!rawDxPx.isFinite() || !rawDyPx.isFinite()) {
            clearOutput()
            return
        }
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val strength = normalizeTremorStrengthPercent(strengthPercent) / 100f
        val lockBoost = if (terminalLockBoost.isFinite()) terminalLockBoost.coerceIn(0f, 1f) else 0f

        if (elapsedNs >= TREMOR_PAUSE_NS) {
            clearPauseState()
        }
        val dt = (elapsedNs / 1_000_000_000f).coerceIn(0.0015f, 0.25f)

        // 零输入立即归零，杜绝 WFLC/低通在停手后自发漂移、振铃或惯性拖尾
        if (rawDxPx == 0f && rawDyPx == 0f) {
            stillTimeSec += dt
            if (stillTimeSec >= TREMOR_PAUSE_SEC) {
                clearPauseState()
            } else {
                phase += omega0 * dt
                if (phase >= TWO_PI_F) {
                    phase %= TWO_PI_F
                }
                val leakTau = if (stillTimeSec > TREMOR_STILL_DECAY_DELAY_SEC) 0.018f else 0.45f
                val wDecay = exp(-dt / leakTau)
                wx1s *= wDecay
                wx1c *= wDecay
                wx2s *= wDecay
                wx2c *= wDecay
                wy1s *= wDecay
                wy1c *= wDecay
                wy2s *= wDecay
                wy2c *= wDecay
                if (stillTimeSec > TREMOR_STILL_DECAY_DELAY_SEC) {
                    val kinDecay = exp(-dt / 0.018f)
                    lp1Vx *= kinDecay
                    lp1Vy *= kinDecay
                    lowVx *= kinDecay
                    lowVy *= kinDecay
                    speedEnvDp *= kinDecay
                    netVx *= kinDecay
                    netVy *= kinDecay
                    totalSpeed *= kinDecay
                    netResVx *= kinDecay
                    netResVy *= kinDecay
                    totalResSpeed *= kinDecay
                    val eDecay = kinDecay * kinDecay
                    lowEnergy *= eDecay
                    tremorEnergy *= eDecay
                    tremorConfidence *= exp(-dt / 0.040f)
                }
            }
            clearOutput()
            return
        }
        stillTimeSec = 0f

        var vx = (rawDxPx / safeDensity) / dt
        var vy = (rawDyPx / safeDensity) / dt
        val instSpeed = hypot(vx, vy)
        if (!instSpeed.isFinite()) {
            clearOutput()
            return
        }

        // 1. 非周期尖峰限幅：仅抑制反向剧烈抽搐、活跃震颤期尖峰或极端异常跳变，保留直线起步与同向快移
        val envAlpha = computeVrrEmaAlpha(dt, 0.080f)
        val prevEnv = speedEnvDp
        val spikeCap = maxOf(prevEnv * 3.2f, 280f - 100f * strength)
        val opposesTrend = vx * lowVx + vy * lowVy < 0f
        if (instSpeed > spikeCap && (opposesTrend || tremorConfidence > 0.35f || instSpeed > 1400f)) {
            val dampCoeff = if (opposesTrend && instSpeed > spikeCap * 1.5f) 0.96f else 0.72f
            val dampedSpeed = spikeCap + (instSpeed - spikeCap) * (1f - dampCoeff * strength)
            val ratio = dampedSpeed / instSpeed
            vx *= ratio
            vy *= ratio
        }
        val clampedSpeed = hypot(vx, vy)
        speedEnvDp += (clampedSpeed - speedEnvDp) * envAlpha

        // 连续低速稳定速度矢量检测：同时约束相对速度变化率（转向与变速），避免低幅圆周或往复震颤被误判为主动微调
        val prevRawSpeed = if (hasPrevRawVel) hypot(prevRawVx, prevRawVy) else 0f
        if (hasPrevRawVel && clampedSpeed in 0.5f..55f) {
            val refSpeed = maxOf(clampedSpeed, prevRawSpeed)
            val relVelChangeRate = hypot(vx - prevRawVx, vy - prevRawVy) / (dt * refSpeed)
            if (prevRawSpeed in 0.5f..55f && vx * prevRawVx + vy * prevRawVy > 0f && relVelChangeRate <= 3.0f) {
                calmMoveSec = (calmMoveSec + dt).coerceAtMost(0.5f)
            } else {
                calmMoveSec = 0f
            }
        } else {
            calmMoveSec = 0f
        }
        prevRawVx = vx
        prevRawVy = vy
        hasPrevRawVel = true
        val calmFactor = smoothRamp(calmMoveSec, 0.020f, 0.065f)

        // 2. 路径直度（Efficiency Ratio）与双极点低频趋势分离（~2.9 Hz 拐点）
        val winAlpha = computeVrrEmaAlpha(dt, 0.160f)
        netVx += (vx - netVx) * winAlpha
        netVy += (vy - netVy) * winAlpha
        totalSpeed += (clampedSpeed - totalSpeed) * winAlpha
        val netSpeed = hypot(netVx, netVy)
        efficiencyRatio = if (totalSpeed > 8f) (netSpeed / totalSpeed).coerceIn(0f, 1f) else 1f

        val lpAlpha = computeVrrEmaAlpha(dt, 0.055f)
        lp1Vx += (vx - lp1Vx) * lpAlpha
        lp1Vy += (vy - lp1Vy) * lpAlpha
        lowVx += (lp1Vx - lowVx) * lpAlpha
        lowVy += (lp1Vy - lowVy) * lpAlpha

        val resVx = vx - lowVx
        val resVy = vy - lowVy
        val resSpeed = hypot(resVx, resVy)

        // 残差直度（振荡判别）：稳定直线起步与短程同向加速的残差同向不反转，而叠加震颤时反复换向
        val resAlpha = computeVrrEmaAlpha(dt, 0.190f)
        netResVx += (resVx - netResVx) * resAlpha
        netResVy += (resVy - netResVy) * resAlpha
        totalResSpeed += (resSpeed - totalResSpeed) * resAlpha
        resEfficiencyRatio = if (totalResSpeed > 6f) {
            (hypot(netResVx, netResVy) / totalResSpeed).coerceIn(0f, 1f)
        } else {
            1f
        }
        val oscScore = 1f - smoothRamp(resEfficiencyRatio, 0.38f, 0.86f)

        // 3. 双谐波 WFLC 自适应陷波（仅追踪 3–12 Hz 周期残差）
        phase += omega0 * dt
        if (phase >= TWO_PI_F) {
            phase %= TWO_PI_F
        }
        val s1 = sin(phase)
        val c1 = cos(phase)
        val s2 = 2f * s1 * c1
        val c2 = c1 * c1 - s1 * s1

        val pred1Vx = wx1s * s1 + wx1c * c1
        val pred2Vx = wx2s * s2 + wx2c * c2
        val predVx = pred1Vx + pred2Vx
        val pred1Vy = wy1s * s1 + wy1c * c1
        val pred2Vy = wy2s * s2 + wy2c * c2
        val predVy = pred1Vy + pred2Vy
        val errVx = resVx - predVx
        val errVy = resVy - predVy
        val err1Vx = resVx - pred1Vx
        val err1Vy = resVy - pred1Vy

        val leak1 = exp(-dt / 0.45f)
        val leak2 = exp(-dt / 0.25f)
        val learnGate = if (oscScore > 0.05f || tremorConfidence > 0.08f) 1f else 0.15f
        val mu1 = (dt * 18f).coerceIn(0.02f, 0.32f) * learnGate
        val mu2 = mu1 * 0.25f
        val maxW1 = 600f
        val maxW2 = 250f
        wx1s = (wx1s * leak1 + mu1 * errVx * s1).coerceIn(-maxW1, maxW1)
        wx1c = (wx1c * leak1 + mu1 * errVx * c1).coerceIn(-maxW1, maxW1)
        wx2s = (wx2s * leak2 + mu2 * errVx * s2).coerceIn(-maxW2, maxW2)
        wx2c = (wx2c * leak2 + mu2 * errVx * c2).coerceIn(-maxW2, maxW2)
        wy1s = (wy1s * leak1 + mu1 * errVy * s1).coerceIn(-maxW1, maxW1)
        wy1c = (wy1c * leak1 + mu1 * errVy * c1).coerceIn(-maxW1, maxW1)
        wy2s = (wy2s * leak2 + mu2 * errVy * s2).coerceIn(-maxW2, maxW2)
        wy2c = (wy2c * leak2 + mu2 * errVy * c2).coerceIn(-maxW2, maxW2)

        // 频率梯度仅跟踪基频 1 次谐波，防止 2 次谐波将基频错误混叠锁定到 f0 / 2
        val dPred1VxDPhi = wx1s * c1 - wx1c * s1
        val dPred1VyDPhi = wy1s * c1 - wy1c * s1
        val wEnergy1 = wx1s * wx1s + wx1c * wx1c + wy1s * wy1s + wy1c * wy1c + 120f
        val grad = err1Vx * dPred1VxDPhi + err1Vy * dPred1VyDPhi
        val maxOmegaStep = 24f * dt
        omega0 = (omega0 + (dt * 90f * grad * learnGate / wEnergy1).coerceIn(-maxOmegaStep, maxOmegaStep))
            .coerceIn(TREMOR_MIN_OMEGA, TREMOR_MAX_OMEGA)

        // 4. 在线震颤置信度与混合输出
        val energyAlpha = computeVrrEmaAlpha(dt, 0.140f)
        lowEnergy += (lowVx * lowVx + lowVy * lowVy - lowEnergy) * energyAlpha
        tremorEnergy += (resVx * resVx + resVy * resVy - tremorEnergy) * energyAlpha

        val ter = tremorEnergy / (lowEnergy + tremorEnergy + 120f)
        val erDrop = 1f - smoothRamp(efficiencyRatio, 0.35f, 0.92f)
        val oscBonus = smoothRamp(oscScore, 0.68f, 0.96f) * 0.28f * ter
        val rawConf = (oscScore * (0.35f * erDrop + 0.65f * ter) + oscBonus).coerceIn(0f, 1f)
        val confAlpha = computeVrrEmaAlpha(dt, if (rawConf > tremorConfidence) 0.080f else 0.180f)
        tremorConfidence = (tremorConfidence + (rawConf - tremorConfidence) * confAlpha).coerceIn(0f, 1f)

        // 同相残差限幅抵消：仅移除与实际残差同向且不超过残差幅值的预测分量，杜绝反相振铃
        val calmAtten = 1f - calmFactor
        val cancelGain = (0.55f + 0.45f * strength).coerceIn(0f, 1f) *
            smoothRamp(tremorConfidence, 0.12f, 0.50f) * calmAtten
        val cancelX = if (resVx * predVx > 0f) {
            val mag = minOf(abs(cancelGain * predVx), abs(resVx))
            if (resVx > 0f) mag else -mag
        } else {
            0f
        }
        val cancelY = if (resVy * predVy > 0f) {
            val mag = minOf(abs(cancelGain * predVy), abs(resVy))
            if (resVy > 0f) mag else -mag
        } else {
            0f
        }
        val notchVx = vx - cancelX
        val notchVy = vy - cancelY

        // 残余低通融合：纯净主动移动零低通透传，活跃震颤时加深以吸收宽带残余抖动
        val confGate = smoothRamp(tremorConfidence, 0.10f, 0.45f)
        val lowBlend = (strength * confGate * calmAtten * (0.04f + 0.72f * tremorConfidence)).coerceIn(0f, 0.85f)
        var outVx = notchVx + (lowVx - notchVx) * lowBlend
        var outVy = notchVy + (lowVy - notchVy) * lowBlend

        // 震颤后低速微调防护：仅在从较快运动骤降到低速的首帧或确认持续稳定慢移时启用，
        // 避免对稳态低幅周期运动（圆周/单轴）逐轴硬截断引入离散半波整流漂移
        val lowSpeed = hypot(lowVx, lowVy)
        val abruptDropToLow = hasPrevRawVel && prevRawSpeed > maxOf(55f, clampedSpeed * 2.0f) && clampedSpeed <= 45f
        val protectSlowTransition = calmMoveSec > 0f ||
            (abruptDropToLow && lowSpeed <= 55f && efficiencyRatio < 0.50f)
        if (protectSlowTransition) {
            if (outVx * vx < 0f) outVx = 0f
            if (outVy * vy < 0f) outVy = 0f
            if (calmMoveSec > 0f) {
                if (vx == 0f) outVx = 0f
                if (vy == 0f) outVy = 0f
            }
        }

        // 5. 与目标预测引擎双向耦合：进入高置信度目标内吸收终端意图震颤，但保留明确单向脱离通道
        if (lockBoost > 0f) {
            val clearDeparture = efficiencyRatio > 0.78f && netSpeed > 70f && resEfficiencyRatio > 0.45f
            if (!clearDeparture) {
                val damp = 1f - 0.68f * lockBoost * strength * (0.35f + 0.65f * tremorConfidence)
                outVx *= damp
                outVy *= damp
            }
        }

        voluntaryVxDpPerSec = outVx
        voluntaryVyDpPerSec = outVy
        voluntarySpeedDpPerSec = hypot(outVx, outVy)

        val outDxDp = outVx * dt
        val outDyDp = outVy * dt
        dx = outDxDp * safeDensity
        dy = outDyDp * safeDensity

        cumDxDp += outDxDp
        cumDyDp += outDyDp
        netTravelDp = hypot(cumDxDp, cumDyDp)
    }

    fun recordCursorAnchor(timeNs: Long, x: Float, y: Float) {
        if (!x.isFinite() || !y.isFinite()) return
        anchorTimeNs[anchorHead] = timeNs
        anchorX[anchorHead] = x
        anchorY[anchorHead] = y
        anchorHead = (anchorHead + 1) % TREMOR_ANCHOR_CAPACITY
        if (anchorCount < TREMOR_ANCHOR_CAPACITY) anchorCount++
    }

    /**
     * 抬手瞬间意向震颤回溯：在震颤置信度较高时，回看抬手前 [25ms..100ms] 的稳定光标均值，
     * 防止最后几帧手抖把轻点拽出小按钮外；超出安全位移上限时不强行跳变。
     */
    fun resolveReleaseAnchor(
        nowNs: Long,
        currentX: Float,
        currentY: Float,
        density: Float,
        strengthPercent: Int,
    ): Pair<Float, Float>? {
        if (anchorCount == 0 || tremorConfidence < 0.35f) return null
        if (efficiencyRatio > 0.72f || resEfficiencyRatio > 0.72f) return null
        if (!currentX.isFinite() || !currentY.isFinite()) return null
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val strength = normalizeTremorStrengthPercent(strengthPercent) / 100f
        var sumX = 0f
        var sumY = 0f
        var matched = 0
        var newX = 0f
        var newY = 0f
        var oldX = 0f
        var oldY = 0f
        for (i in 0 until anchorCount) {
            val idx = (anchorHead - 1 - i + TREMOR_ANCHOR_CAPACITY) % TREMOR_ANCHOR_CAPACITY
            val age = nowNs - anchorTimeNs[idx]
            if (age in TREMOR_ANCHOR_MIN_AGE_NS..TREMOR_ANCHOR_MAX_AGE_NS) {
                val ax = anchorX[idx]
                val ay = anchorY[idx]
                if (matched == 0) {
                    newX = ax
                    newY = ay
                }
                oldX = ax
                oldY = ay
                sumX += ax
                sumY += ay
                matched++
            }
        }
        if (matched == 0) return null
        // 若回溯窗口内的锚点与抬手点呈明显同向递增位移，说明是有意直线移动而非原地抬手抖动
        if (matched >= 2) {
            val spanX = newX - oldX
            val spanY = newY - oldY
            val span = hypot(spanX, spanY)
            val tailX = currentX - newX
            val tailY = currentY - newY
            val tail = hypot(tailX, tailY)
            if (span >= 2f * safeDensity && tail >= 1f) {
                val align = (spanX * tailX + spanY * tailY) / (span * tail)
                if (align > 0.65f) return null
            }
        }
        val avgX = sumX / matched
        val avgY = sumY / matched
        val maxShiftPx = TREMOR_ANCHOR_MAX_SHIFT_DP * strength * safeDensity
        val shift = hypot(avgX - currentX, avgY - currentY)
        if (!shift.isFinite() || shift < 1.5f || shift > maxShiftPx) return null
        return avgX to avgY
    }
}
