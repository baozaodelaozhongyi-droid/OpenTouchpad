package io.github.opentouchpad

// ───────────────────────── 光标动态增益、物理微动效与边缘触感状态机 ─────────────────────────

/** Single source of truth for slider positions, persisted values and portable snapshots. */
internal object CursorTuning {
    class Slider(val key: String, val range: IntRange, val step: Int, val default: Int) {
        // Clamp before rounding so even extreme imported values cannot overflow.
        fun normalize(value: Int): Int {
            val offset = value.coerceIn(range) - range.first
            return range.first + (offset + step / 2) / step * step
        }
    }

    val startDeadzone = Slider("cursorStartDeadzoneDp", 0..6, 1, 0)
    val smoothing = Slider("pointerSmoothingMs", 0..30, 2, 14)
    const val DRAG_ONLY_KEY = "pointerSmoothingDragOnly"
    const val DRAG_ONLY_DEFAULT = true
    val precision = Slider("dragPrecisionPercent", 25..100, 5, 35)
    val endSettle = Slider("dragEndSettleMs", 0..160, 8, DRAG_END_SETTLE_MS.toInt())
    val dropGuard = Slider("dragLockDropGuardMs", 0..200, 10, 140)
    val sliders = listOf(startDeadzone, smoothing, precision, endSettle, dropGuard).associateBy { it.key }
    val defaultFloor = precision.default / 100f
}

internal const val POINTER_ACCEL_MIN_PERCENT_MIN = 25
internal const val POINTER_ACCEL_MIN_PERCENT_MAX = 100
internal const val POINTER_ACCEL_MIN_PERCENT_DEFAULT = 100
internal val pointerMinPercentRange = POINTER_ACCEL_MIN_PERCENT_MIN..POINTER_ACCEL_MIN_PERCENT_MAX
internal const val POINTER_ACCEL_MAX_PERCENT_MIN = 100
internal const val POINTER_ACCEL_MAX_PERCENT_MAX = 250
internal const val POINTER_ACCEL_MAX_PERCENT_DEFAULT = 145
internal const val POINTER_ACCEL_THRESHOLD_MIN_DP_PER_SEC = 60
internal const val POINTER_ACCEL_THRESHOLD_MAX_DP_PER_SEC = 400
internal const val POINTER_ACCEL_THRESHOLD_DEFAULT_DP_PER_SEC = 160

internal const val POINTER_ACCEL_DEFAULT_MIN_MULTIPLIER = POINTER_ACCEL_MIN_PERCENT_DEFAULT / 100f
internal const val POINTER_ACCEL_DEFAULT_MAX_MULTIPLIER = POINTER_ACCEL_MAX_PERCENT_DEFAULT / 100f
internal const val POINTER_ACCEL_DEFAULT_THRESHOLD_DP_PER_SEC = POINTER_ACCEL_THRESHOLD_DEFAULT_DP_PER_SEC.toFloat()

private fun pointerFloor(value: Float): Float =
    if (value.isFinite()) value.coerceIn(POINTER_ACCEL_MIN_PERCENT_MIN / 100f, 1f)
    else POINTER_ACCEL_DEFAULT_MIN_MULTIPLIER

private fun pointerCeiling(value: Float): Float =
    if (value.isFinite()) value.coerceIn(1f, POINTER_ACCEL_MAX_PERCENT_MAX / 100f)
    else POINTER_ACCEL_DEFAULT_MAX_MULTIPLIER

private fun pointerThreshold(value: Float): Float =
    if (value.isFinite()) {
        value.coerceIn(POINTER_ACCEL_THRESHOLD_MIN_DP_PER_SEC.toFloat(), POINTER_ACCEL_THRESHOLD_MAX_DP_PER_SEC.toFloat())
    } else POINTER_ACCEL_DEFAULT_THRESHOLD_DP_PER_SEC

/**
 * Both modes use `F(r) = 1 - 1/sqrt(1 + r²)`. Each output term `x * F(x/k)`
 * has slope `1 - (1 + (x/k)²)^(-3/2)`, rising monotonically from zero to one.
 * Use Double internally so squaring even the largest finite Float stays finite.
 */
private fun gainRise(ratio: Double): Double = 1.0 - 1.0 / kotlin.math.sqrt(1.0 + ratio * ratio)

/**
 * With threshold T and excess speed x = max(v - T, 0), output speed is
 * `min * v + (1 - min) * v * F(v / (3T/8)) + (max - 1) * x * F(x / (T/2))`.
 * The boost acts on excess speed only. It starts cubically, so output is C2
 * at T and marginal sensitivity rises continuously without exceeding max.
 * With min = 1 the entire interval through T is exactly 1:1. A lower minimum
 * recovers gradually toward unity, with the same 60 dp/s scale as precision
 * drag at the default T. Forcing unity at T would require a slope overshoot
 * when max = 1.
 */
internal fun computePointerAccelerationMultiplier(
    fingerSpeedDpPerSec: Float,
    minMultiplier: Float = POINTER_ACCEL_DEFAULT_MIN_MULTIPLIER,
    maxMultiplier: Float = POINTER_ACCEL_DEFAULT_MAX_MULTIPLIER,
    thresholdDpPerSec: Float = POINTER_ACCEL_DEFAULT_THRESHOLD_DP_PER_SEC,
): Float {
    if (!fingerSpeedDpPerSec.isFinite()) return 1f
    val floor = pointerFloor(minMultiplier)
    val threshold = pointerThreshold(thresholdDpPerSec).toDouble()
    val v = fingerSpeedDpPerSec.coerceAtLeast(0f).toDouble()
    val base = if (floor == 1f) 1.0 else floor + (1.0 - floor) * gainRise(v / (0.375 * threshold))
    if (v <= threshold) return base.toFloat()

    val ceiling = pointerCeiling(maxMultiplier)
    if (ceiling == 1f) return base.toFloat()
    val excess = v - threshold
    val boost = (ceiling - 1.0) * (excess / v) * gainRise(excess / (0.5 * threshold))
    return (base + boost).toFloat()
}

private const val POINTER_PAUSE_NS = 80_000_000L

internal fun smoothRamp(value: Float, lower: Float, upper: Float): Float {
    val t = ((value - lower) / (upper - lower)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * A velocity-adaptive position filter in relative coordinates. Estimate speed from
 * signed displacement over time so alternating sensor noise cannot open the filter.
 * Keep the unreported fraction in finger pixels, never round or animate it on UP.
 */
internal class MutablePointerFilter {
    private var residualX = 0f
    private var residualY = 0f
    private var quietSample = false
    private var vx = 0f
    private var vy = 0f
    var dx = 0f
        private set
    var dy = 0f
        private set
    private var responseSpeed = 0f
    var speed = 0f
        private set

    fun clearSmoothing() {
        quietSample = false
        residualX = 0f
        residualY = 0f
        responseSpeed = 0f
    }

    fun reset() {
        clearSmoothing()
        vx = 0f
        vy = 0f
        dx = 0f
        dy = 0f
        speed = 0f
    }

    fun step(
        rawDx: Float,
        rawDy: Float,
        elapsedNs: Long,
        density: Float,
        strengthMs: Int = CursorTuning.smoothing.default,
    ) {
        val dt = (elapsedNs / 1_000_000_000f).coerceIn(0.0015f, 0.5f)
        val scale = density.coerceAtLeast(1f)
        if (elapsedNs >= POINTER_PAUSE_NS) {
            // A new correction after a pause must not inherit the last sweep.
            vx = 0f
            vy = 0f
            responseSpeed = 0f
        }
        // Signed velocity is also used to recognize a coherent flick on UP.
        // Keep that evidence current even when positioning is unsmoothed.
        val previousSpeed = speed
        val a = computeVrrEmaAlpha(dt, 0.045f)
        vx += (rawDx / (scale * dt) - vx) * a
        vy += (rawDy / (scale * dt) - vy) * a
        speed = kotlin.math.hypot(vx, vy)
        if (strengthMs <= 0) {
            clearSmoothing()
            dx = rawDx
            dy = rawDy
            return
        }
        val travel = kotlin.math.hypot(rawDx, rawDy)
        // Some drivers send the peel as one last MOVE. Keep an isolated jump
        // in the residual for one report. A confirming sample recovers it, UP
        // discards it, and a return to the previous position cancels it.
        val suspect = quietSample && previousSpeed < 24f && dt <= 0.030f &&
            travel > 3f && travel <= 6f && travel > 80f * scale * dt
        quietSample = travel <= 3f || elapsedNs >= POINTER_PAUSE_NS

        if (suspect) {
            residualX += rawDx
            residualY += rawDy
            dx = 0f
            dy = 0f
            return
        }

        // Open early and continuously. Hold the envelope over a direction change
        // so crossing zero in the signed estimator doesn't close the filter.
        responseSpeed = maxOf(speed, responseSpeed * (1f - 0.5f * a))
        val ratio = responseSpeed / 45f
        val squared = ratio * ratio
        val baseTau = strengthMs.coerceAtMost(CursorTuning.smoothing.range.last) / 1000f
        val tau = baseTau / (1f + squared * squared)
        val alpha = computeVrrEmaAlpha(dt, tau)
        // A fast packet may pass straight through, but old tracking error still
        // drains over time. It never contributes to the gain speed estimate.
        val releaseFloor = minOf(baseTau, 0.012f)
        val release = if (tau < releaseFloor) computeVrrEmaAlpha(dt, releaseFloor) else alpha
        dx = rawDx * alpha + residualX * release
        dy = rawDy * alpha + residualY * release
        residualX += rawDx - dx
        residualY += rawDy - dy
    }
}

/**
 * Precision drag uses the same convex output terms as ordinary motion, but
 * blends both from rest. Its slow scale stays fixed across threshold settings.
 * A unit precision floor delegates to ordinary motion.
 */
internal fun dragPrecisionMultiplier(
    speedDpPerSec: Float,
    accelerationEnabled: Boolean = false,
    minMultiplier: Float = POINTER_ACCEL_DEFAULT_MIN_MULTIPLIER,
    maxMultiplier: Float = POINTER_ACCEL_DEFAULT_MAX_MULTIPLIER,
    thresholdDpPerSec: Float = POINTER_ACCEL_DEFAULT_THRESHOLD_DP_PER_SEC,
    precisionFloor: Float = CursorTuning.defaultFloor,
): Float {
    if (precisionFloor >= 1f) {
        return if (accelerationEnabled) {
            computePointerAccelerationMultiplier(speedDpPerSec, minMultiplier, maxMultiplier, thresholdDpPerSec)
        } else 1f
    }
    val v = if (speedDpPerSec.isFinite()) speedDpPerSec.coerceAtLeast(0f).toDouble() else 0.0
    val requested = if (precisionFloor.isFinite()) precisionFloor else CursorTuning.defaultFloor
    val userMin = if (accelerationEnabled) pointerFloor(minMultiplier) else 1f
    val floor = minOf(pointerFloor(requested), userMin)
    val base = floor + (1.0 - floor) * gainRise(v / 60.0)
    if (!accelerationEnabled) return base.toFloat()
    val boost = (pointerCeiling(maxMultiplier) - 1.0) * gainRise(v / (1.75 * pointerThreshold(thresholdDpPerSec)))
    return (base + boost).toFloat()
}

/**
 * Allocation-free raw path estimator. Seed at the configured floor and accumulate
 * path length before coalescing packets under 1.5 ms, so even a reversal inside
 * one sample counts. Signed velocities drive cursor banking independently.
 * A pause discards both histories before measuring the next correction.
 */
internal class MutablePointerBallisticsState {
    private var seeded = false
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
    private var pendingTravelPx = 0f
    private var windowSpeed = 0f
    var multiplier: Float = 1f
        private set

    fun reset() {
        seeded = false
        lastEventTimeNs = 0L
        multiplier = 1f
        clearVelocity()
    }

    private fun clearVelocity() {
        pendingDxPx = 0f
        pendingDyPx = 0f
        pendingTravelPx = 0f
        smoothedVxDpPerSec = 0f
        smoothedVyDpPerSec = 0f
        smoothedSpeedDpPerSec = 0f
        windowSpeed = 0f
    }

    fun onMove(
        dxPx: Float,
        dyPx: Float,
        eventTimeNs: Long,
        density: Float,
        minMultiplier: Float = POINTER_ACCEL_DEFAULT_MIN_MULTIPLIER,
        maxMultiplier: Float = POINTER_ACCEL_DEFAULT_MAX_MULTIPLIER,
        thresholdDpPerSec: Float = POINTER_ACCEL_DEFAULT_THRESHOLD_DP_PER_SEC,
        accelerationEnabled: Boolean = true,
        precision: Boolean = false,
        precisionFloor: Float = CursorTuning.defaultFloor,
    ): Float {
        // At 1x use the ordinary pointer's estimator, including its startup
        // and fast response. Position filtering remains independently tunable.
        val usePrecision = precision && (precisionFloor < 1f || precisionFloor.isNaN())
        val trackSpeed = accelerationEnabled || usePrecision
        if (!trackSpeed) {
            pendingTravelPx = 0f
            multiplier = 1f
            windowSpeed = 0f
            smoothedSpeedDpPerSec = 0f
        }
        if (!dxPx.isFinite() || !dyPx.isFinite() || (seeded && eventTimeNs < lastEventTimeNs)) return multiplier
        if (!seeded) {
            seeded = true
            lastEventTimeNs = eventTimeNs
            multiplier = when {
                usePrecision -> dragPrecisionMultiplier(0f, accelerationEnabled, minMultiplier, precisionFloor = precisionFloor)
                accelerationEnabled -> pointerFloor(minMultiplier)
                else -> 1f
            }
            return multiplier
        }
        val rawDtNs = eventTimeNs - lastEventTimeNs
        if (rawDtNs >= POINTER_PAUSE_NS) clearVelocity()
        if (trackSpeed) pendingTravelPx += kotlin.math.hypot(dxPx, dyPx)
        pendingDxPx += dxPx
        pendingDyPx += dyPx
        if (rawDtNs < 1_500_000L) {
            return multiplier
        }
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val dtSec = (rawDtNs / 1_000_000_000f).coerceAtLeast(0.0015f)
        val rawVxDp = (pendingDxPx / safeDensity) / dtSec
        val rawVyDp = (pendingDyPx / safeDensity) / dtSec
        val rawScalarSpeedDp = pendingTravelPx / safeDensity / dtSec
        pendingTravelPx = 0f
        pendingDxPx = 0f
        pendingDyPx = 0f
        lastEventTimeNs = eventTimeNs
        if (!rawVxDp.isFinite() || !rawVyDp.isFinite() || !rawScalarSpeedDp.isFinite()) return multiplier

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

        if (!trackSpeed) return 1f

        multiplier = if (usePrecision) {
            updatePrecisionSpeed(rawScalarSpeedDp, clampedDtSec)
            dragPrecisionMultiplier(
                smoothedSpeedDpPerSec, accelerationEnabled, minMultiplier, maxMultiplier, thresholdDpPerSec, precisionFloor,
            )
        } else {
            updatePointerSpeed(rawScalarSpeedDp, clampedDtSec)
            computePointerAccelerationMultiplier(smoothedSpeedDpPerSec, minMultiplier, maxMultiplier, thresholdDpPerSec)
        }
        return multiplier
    }

    /**
     * Exact cascade for a constant speed over one report. The second pole
     * integrates the first pole's decay from its OLD value. Using the final
     * window speed throughout the interval overweights longer reports.
     */
    private fun updatePrecisionSpeed(speed: Float, dtSec: Float) {
        val windowTau = 0.020
        val outputTau = 0.016
        val windowDecay = kotlin.math.exp(-dtSec / windowTau)
        val outputDecay = kotlin.math.exp(-dtSec / outputTau)
        val transfer = windowTau / (windowTau - outputTau) * (windowDecay - outputDecay)
        val input = speed.toDouble()
        smoothedSpeedDpPerSec = (input + (smoothedSpeedDpPerSec - input) * outputDecay +
            (windowSpeed - input) * transfer).toFloat()
        windowSpeed = (input + (windowSpeed - input) * windowDecay).toFloat()
    }

    /**
     * Exact step for two cascaded 11 ms low-pass filters at constant input.
     * Over dt, the second stage sees the first stage's exponential trajectory.
     * Weighting its old value by r * exp(-r) makes subdividing a report
     * equivalent to one longer step. Both poles stay fixed at every speed.
     */
    private fun updatePointerSpeed(speed: Float, dtSec: Float) {
        val r = dtSec / 0.011f
        val decay = kotlin.math.exp(-r)
        val alpha = 1f - decay
        smoothedSpeedDpPerSec += (speed - smoothedSpeedDpPerSec) * alpha + (windowSpeed - speed) * (r * decay)
        windowSpeed += (speed - windowSpeed) * alpha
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

    /** 非零的运动目标还要等输入过期，长按/拖拽的静态缩放则允许停帧。 */
    fun canStopFrames(scaleTarget: Float, bank: Float, pushX: Float, pushY: Float): Boolean =
        bank == 0f && pushX == 0f && pushY == 0f && isSettled(scaleTarget, 0f, 0f, 0f)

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
