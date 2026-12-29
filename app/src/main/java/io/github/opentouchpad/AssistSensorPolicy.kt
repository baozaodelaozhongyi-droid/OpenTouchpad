package io.github.opentouchpad

import kotlin.math.abs

internal enum class AssistSensorRate {
    /** High-frequency rate (mapped to `SENSOR_DELAY_GAME`) while actively steering with gyro. */
    HIGH,

    /** Low-frequency rate (mapped to `SENSOR_DELAY_NORMAL`) while adaptive placement monitors idle tilt. */
    LOW,
}

internal data class SensorSubscriptionTransition(
    val unregisterPrevious: Boolean,
    val registerRate: AssistSensorRate?,
    val resetGyroCalibration: Boolean,
)

/**
 * Pure-JVM sensor subscription state machine for gravity/accelerometer features (`gyro` & `adaptive`):
 * - Gyro-only subscribes at [AssistSensorRate.HIGH] strictly while `fingerDown && !blocked` and
 *   unregisters on touch-up, cancel, block, or suspend;
 * - Adaptive monitors idle tilt at [AssistSensorRate.LOW] and switches to [AssistSensorRate.HIGH]
 *   only when gyro is also enabled and actively held;
 * - Tracks the active registration state so redundant `unregister` calls are skipped and every
 *   activation or rate switch resets gyro baseline calibration cleanly.
 */
internal class AssistSensorSubscriptionState {
    var registeredRate: AssistSensorRate? = null
        private set

    fun desiredRate(
        disposed: Boolean,
        active: Boolean,
        unlocked: Boolean,
        gyroEnabled: Boolean,
        adaptiveEnabled: Boolean,
        fingerDown: Boolean,
        blocked: Boolean,
    ): AssistSensorRate? {
        if (disposed || !active || !unlocked) return null
        if (gyroEnabled && fingerDown && !blocked) return AssistSensorRate.HIGH
        if (adaptiveEnabled) return AssistSensorRate.LOW
        return null
    }

    fun planSync(desired: AssistSensorRate?): SensorSubscriptionTransition {
        val current = registeredRate
        if (desired == current) {
            return SensorSubscriptionTransition(
                unregisterPrevious = false,
                registerRate = null,
                resetGyroCalibration = desired != AssistSensorRate.HIGH,
            )
        }
        return SensorSubscriptionTransition(
            unregisterPrevious = current != null,
            registerRate = desired,
            resetGyroCalibration = true,
        )
    }

    fun onUnregistered() {
        registeredRate = null
    }

    fun onRegistered(rate: AssistSensorRate, succeeded: Boolean) {
        registeredRate = if (succeeded) rate else null
    }
}

/**
 * Pure-JVM gyro tilt-to-cursor integrator with baseline calibration:
 * - The first sample after [reset] (or after a display rotation change) captures the resting
 *   gravity baseline and timestamp without emitting any movement, preventing first-sample jumps;
 * - Subsequent samples integrate tilt beyond the deadzone with clamped `dt`.
 */
internal class AssistGyroStepper {
    private var baseX: Float = Float.NaN
    private var baseY: Float = Float.NaN
    private var lastSampleUptimeMs: Long = Long.MIN_VALUE
    private var lastRotation: Int = Int.MIN_VALUE

    val isCalibrated: Boolean
        get() = baseX.isFinite() && baseY.isFinite()

    fun reset() {
        baseX = Float.NaN
        baseY = Float.NaN
        lastSampleUptimeMs = Long.MIN_VALUE
        lastRotation = Int.MIN_VALUE
    }

    fun step(
        gx: Float,
        gy: Float,
        rotation: Int,
        nowUptimeMs: Long,
        density: Float,
    ): Pair<Float, Float>? {
        if (!gx.isFinite() || !gy.isFinite()) return null
        if (!baseX.isFinite() || !baseY.isFinite() || rotation != lastRotation) {
            baseX = gx
            baseY = gy
            lastSampleUptimeMs = nowUptimeMs
            lastRotation = rotation
            return null
        }
        val rawDtSec = if (lastSampleUptimeMs == Long.MIN_VALUE) {
            0f
        } else {
            (nowUptimeMs - lastSampleUptimeMs) / 1000f
        }
        lastSampleUptimeMs = nowUptimeMs
        val dt = rawDtSec.coerceIn(0f, MAX_DT_SEC)
        if (dt <= 0f) return null
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val dx = velocity(gx - baseX, safeDensity, dt)
        val dy = velocity(baseY - gy, safeDensity, dt)
        if (dx == 0f && dy == 0f) return null
        return dx to dy
    }

    private fun velocity(delta: Float, density: Float, dt: Float): Float =
        if (abs(delta) < DEADZONE) 0f else delta.coerceIn(-MAX_TILT, MAX_TILT) * SPEED_SCALE * density * dt

    companion object {
        private const val DEADZONE = 0.2f
        private const val MAX_TILT = 2f
        private const val SPEED_SCALE = 32f
        private const val MAX_DT_SEC = 0.05f
    }
}

/**
 * Pure-JVM posture hold & conflict-retry policy for adaptive panel placement:
 * - Classifies gravity X into left (`0`), center (`1`), or right (`2`) and requires a continuous
 *   hold (`> HOLD_DURATION_MS`) before requesting placement;
 * - Marks [appliedPosture] ONLY after placement actually succeeds;
 * - When placement fails due to conflict (position lock, drag/glide, resize, overlay touch),
 *   defers the posture and suppresses busy retries on subsequent sensor samples while refreshing
 *   confirmation freshness as long as the same posture persists;
 * - On conflict clear ([onConflictCleared]), allows a single retry ONLY if the deferred posture is
 *   still unapplied and fresh (not superseded by a posture change, not older than [STALE_POSTURE_MS],
 *   and not invalidated by suspend/disable).
 */
internal class AdaptivePlacementPolicy(
    private val holdDurationMs: Long = HOLD_DURATION_MS,
    private val stalePostureMs: Long = STALE_POSTURE_MS,
) {
    var appliedPosture: Int = NO_POSTURE
        private set
    var candidatePosture: Int = NO_POSTURE
        private set
    var candidateStartUptimeMs: Long = 0L
        private set
    var deferredPosture: Int = NO_POSTURE
        private set
    private var deferredConfirmedUptimeMs: Long = Long.MIN_VALUE
    private var lastSampleUptimeMs: Long = Long.MIN_VALUE

    fun classifyPosture(gx: Float): Int =
        if (abs(gx) > TILT_THRESHOLD) {
            if (gx > 0f) POSTURE_LEFT else POSTURE_RIGHT
        } else {
            POSTURE_CENTER
        }

    fun onIdleSample(gx: Float, nowUptimeMs: Long): Int? {
        if (!gx.isFinite()) return null
        return onIdlePosture(classifyPosture(gx), nowUptimeMs)
    }

    fun onIdlePosture(posture: Int, nowUptimeMs: Long): Int? {
        val sampleGapExpired = lastSampleUptimeMs != Long.MIN_VALUE &&
            (nowUptimeMs < lastSampleUptimeMs || nowUptimeMs - lastSampleUptimeMs > stalePostureMs)
        if (sampleGapExpired) {
            clearTransientState()
        }
        lastSampleUptimeMs = nowUptimeMs

        if (posture != candidatePosture) {
            candidatePosture = posture
            candidateStartUptimeMs = nowUptimeMs
            if (deferredPosture != NO_POSTURE && deferredPosture != posture) {
                deferredPosture = NO_POSTURE
                deferredConfirmedUptimeMs = Long.MIN_VALUE
            }
            return null
        }

        if (posture == appliedPosture) {
            if (deferredPosture == posture) {
                deferredPosture = NO_POSTURE
                deferredConfirmedUptimeMs = Long.MIN_VALUE
            }
            return null
        }

        if (deferredPosture == posture) {
            deferredConfirmedUptimeMs = nowUptimeMs
            return null
        }

        if (nowUptimeMs - candidateStartUptimeMs > holdDurationMs) {
            return posture
        }
        return null
    }

    fun onPlacementResult(
        posture: Int,
        applied: Boolean,
        nowUptimeMs: Long,
        fromSensorSample: Boolean,
    ) {
        if (applied) {
            appliedPosture = posture
            if (deferredPosture == posture) {
                deferredPosture = NO_POSTURE
                deferredConfirmedUptimeMs = Long.MIN_VALUE
            }
            return
        }
        if (posture != appliedPosture && candidatePosture == posture) {
            if (deferredPosture != posture) {
                deferredPosture = posture
                deferredConfirmedUptimeMs = if (fromSensorSample) nowUptimeMs else lastSampleUptimeMs
            } else if (fromSensorSample) {
                deferredConfirmedUptimeMs = nowUptimeMs
            }
        }
    }

    fun onConflictCleared(nowUptimeMs: Long): Int? {
        val pending = deferredPosture
        if (pending == NO_POSTURE) return null
        if (pending == appliedPosture || pending != candidatePosture) {
            deferredPosture = NO_POSTURE
            deferredConfirmedUptimeMs = Long.MIN_VALUE
            return null
        }
        val confirmedAt = deferredConfirmedUptimeMs
        val isStale = confirmedAt == Long.MIN_VALUE ||
            nowUptimeMs < confirmedAt ||
            nowUptimeMs - confirmedAt > stalePostureMs
        if (isStale) {
            clearTransientState()
            return null
        }
        return pending
    }

    /** Clears pending candidate/deferred posture while keeping [appliedPosture]. */
    fun clearTransientState() {
        candidatePosture = NO_POSTURE
        candidateStartUptimeMs = 0L
        deferredPosture = NO_POSTURE
        deferredConfirmedUptimeMs = Long.MIN_VALUE
        lastSampleUptimeMs = Long.MIN_VALUE
    }

    /** Resets all state including [appliedPosture] (used when adaptive placement is disabled). */
    fun reset() {
        appliedPosture = NO_POSTURE
        clearTransientState()
    }

    companion object {
        const val NO_POSTURE = -1
        const val POSTURE_LEFT = 0
        const val POSTURE_CENTER = 1
        const val POSTURE_RIGHT = 2
        const val TILT_THRESHOLD = 4f
        const val HOLD_DURATION_MS = 1_500L
        const val STALE_POSTURE_MS = 2_000L
    }
}
