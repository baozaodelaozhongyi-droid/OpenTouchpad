package io.github.opentouchpad

import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow

/**
 * Compact, non-sensitive aggregate finishing-habit stats persisted in a separate
 * backup-excluded private preferences file. Zero coordinates, trajectories, text, or package names.
 */
internal data class SnapHabitSnapshot(
    val version: Int = SCHEMA_VERSION,
    val sampleCount: Float = 0f,
    val speedHabit: Float = 0f,
    val brakeHabit: Float = 0f,
    val lastUpdatedMs: Long = 0L,
) {
    val isEmpty: Boolean
        get() = sampleCount <= MIN_KEEP_SAMPLES && speedHabit == 0f && brakeHabit == 0f

    companion object {
        const val SCHEMA_VERSION = 1
        internal const val MIN_KEEP_SAMPLES = 0.05f
        val EMPTY = SnapHabitSnapshot()
    }
}

/** Reusable bounded modifiers derived from learned personal finishing habits (zero hot-path alloc). */
internal class SnapHabitModifiers {
    var centerPullScale: Float = 1f
    var centerSpeedScale: Float = 1f
    var brakeWeightScale: Float = 1f
    var confirmTimeScale: Float = 1f
    var decelThresholdScale: Float = 1f

    fun resetToNeutral() {
        centerPullScale = 1f
        centerSpeedScale = 1f
        brakeWeightScale = 1f
        confirmTimeScale = 1f
        decelThresholdScale = 1f
    }
}

/**
 * Pure-Kotlin online habit learner driven strictly by explicit same-target click feedback
 * (supporting both move -> lift -> tap and direct dwell clicks). Zero android.* imports.
 */
internal class SnapHabitLearner {
    val modifiers: SnapHabitModifiers = SnapHabitModifiers()

    var sampleCount: Float = 0f
        private set
    var speedHabit: Float = 0f
        private set
    var brakeHabit: Float = 0f
        private set
    var lastUpdatedMs: Long = 0L
        private set

    private var dirty: Boolean = false
    private var lastLearnedStrokeId: Long = -1L

    // Transient in-memory move-to-tap confirmation slot (never persisted).
    private var pendingActive: Boolean = false
    private var pendingConsumed: Boolean = false
    private var pendingStrokeId: Long = -1L
    private var pendingSnapshot: SnapTargetSnapshot? = null
    private var pendingTargetRect: SnapRect? = null
    private var pendingLiftX: Float = 0f
    private var pendingLiftY: Float = 0f
    private var pendingLiftElapsedMs: Long = -1L
    private var pendingFinishSpeedDp: Float = 0f
    private var pendingFinishDecelDpPerSec2: Float = 0f
    private var pendingSensScale: Float = 1f
    private var pendingRawEndedInside: Boolean = false
    private var pendingTravelDp: Float = 0f

    val hasPendingConfirmation: Boolean
        get() = pendingActive && !pendingConsumed

    fun load(snapshot: SnapHabitSnapshot, nowWallMs: Long = 0L) {
        clearPending()
        lastLearnedStrokeId = -1L
        dirty = false
        if (snapshot.version != SnapHabitSnapshot.SCHEMA_VERSION ||
            !snapshot.sampleCount.isFinite() ||
            !snapshot.speedHabit.isFinite() ||
            !snapshot.brakeHabit.isFinite()
        ) {
            sampleCount = 0f
            speedHabit = 0f
            brakeHabit = 0f
            lastUpdatedMs = 0L
            modifiers.resetToNeutral()
            return
        }
        sampleCount = snapshot.sampleCount.coerceIn(0f, MAX_EFFECTIVE_SAMPLES)
        speedHabit = snapshot.speedHabit.coerceIn(-1f, 1f)
        brakeHabit = snapshot.brakeHabit.coerceIn(-1f, 1f)
        lastUpdatedMs = snapshot.lastUpdatedMs.coerceAtLeast(0L)
        if (sampleCount <= SnapHabitSnapshot.MIN_KEEP_SAMPLES) {
            sampleCount = 0f
            speedHabit = 0f
            brakeHabit = 0f
            lastUpdatedMs = 0L
        } else if (nowWallMs > 0L) {
            applyTimeDecay(nowWallMs)
        }
        recomputeModifiers()
    }

    fun snapshot(): SnapHabitSnapshot = SnapHabitSnapshot(
        version = SnapHabitSnapshot.SCHEMA_VERSION,
        sampleCount = sampleCount,
        speedHabit = speedHabit,
        brakeHabit = brakeHabit,
        lastUpdatedMs = lastUpdatedMs,
    )

    fun consumeDirty(): Boolean {
        val wasDirty = dirty
        dirty = false
        return wasDirty
    }

    fun clearPending() {
        pendingActive = false
        pendingConsumed = false
        pendingStrokeId = -1L
        pendingSnapshot = null
        pendingTargetRect = null
        pendingLiftX = 0f
        pendingLiftY = 0f
        pendingLiftElapsedMs = -1L
        pendingFinishSpeedDp = 0f
        pendingFinishDecelDpPerSec2 = 0f
        pendingSensScale = 1f
        pendingRawEndedInside = false
        pendingTravelDp = 0f
    }

    fun resetAll() {
        clearPending()
        lastLearnedStrokeId = -1L
        sampleCount = 0f
        speedHabit = 0f
        brakeHabit = 0f
        lastUpdatedMs = 0L
        dirty = false
        modifiers.resetToNeutral()
    }

    fun onCursorMoved(cursorX: Float, cursorY: Float, safeDensity: Float) {
        if (!pendingActive || pendingConsumed) return
        val rect = pendingTargetRect ?: run {
            clearPending()
            return
        }
        val driftPx = hypot(cursorX - pendingLiftX, cursorY - pendingLiftY)
        if (!rect.contains(cursorX, cursorY) || driftPx > TAP_DRIFT_DP * safeDensity) {
            clearPending()
        }
    }

    fun onMoveStrokeEnded(
        strokeId: Long,
        snapshot: SnapTargetSnapshot,
        target: SnapTarget?,
        liftCursorX: Float,
        liftCursorY: Float,
        rawEndedInside: Boolean,
        travelDp: Float,
        finishSpeedDp: Float,
        finishDecelDpPerSec2: Float,
        sensScale: Float,
        elapsedMs: Long,
        lastMoveElapsedMs: Long,
        canRecord: Boolean,
    ) {
        if (!canRecord || target == null || !target.edgeCaptureEligible || !rawEndedInside ||
            !travelDp.isFinite() || travelDp < MIN_LEARN_TRAVEL_DP ||
            !finishSpeedDp.isFinite() || finishSpeedDp < MIN_VALID_SPEED_DP ||
            finishSpeedDp > MAX_VALID_SPEED_DP ||
            !finishDecelDpPerSec2.isFinite() || finishDecelDpPerSec2 < 0f ||
            !liftCursorX.isFinite() || !liftCursorY.isFinite()
        ) {
            clearPending()
            return
        }
        if (elapsedMs >= 0L && lastMoveElapsedMs >= 0L) {
            val pauseMs = elapsedMs - lastMoveElapsedMs
            if (pauseMs < 0L || pauseMs > PRE_LIFT_PAUSE_MAX_MS) {
                clearPending()
                return
            }
        }
        pendingActive = true
        pendingConsumed = false
        pendingStrokeId = strokeId
        pendingSnapshot = snapshot
        pendingTargetRect = target.rect
        pendingLiftX = liftCursorX
        pendingLiftY = liftCursorY
        pendingLiftElapsedMs = elapsedMs
        pendingFinishSpeedDp = finishSpeedDp
        pendingFinishDecelDpPerSec2 = finishDecelDpPerSec2
        pendingSensScale = if (sensScale.isFinite()) sensScale.coerceIn(1f, SNAP_MAX_SENSITIVITY_SPEED_SCALE) else 1f
        pendingRawEndedInside = true
        pendingTravelDp = travelDp
    }

    fun confirmExplicitClick(
        snapshot: SnapTargetSnapshot,
        target: SnapTarget?,
        wasEdgeSnapped: Boolean,
        clickX: Float,
        clickY: Float,
        density: Float,
        elapsedMs: Long,
        wallClockMs: Long,
        activeStrokeId: Long,
        inStrokeRawInside: Boolean,
        inStrokeTravelDp: Float,
        inStrokeFinishSpeedDp: Float,
        inStrokeFinishDecelDpPerSec2: Float,
        inStrokeSensScale: Float,
        inStrokeLastMoveElapsedMs: Long,
    ): Boolean {
        if (wasEdgeSnapped || target == null || !target.edgeCaptureEligible ||
            !clickX.isFinite() || !clickY.isFinite()
        ) {
            if (pendingActive) clearPending()
            return false
        }
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f

        // 1. Primary path: move -> lift -> tap confirmation of the immediately preceding stroke.
        if (pendingActive) {
            val match = !pendingConsumed &&
                pendingStrokeId > 0L &&
                pendingStrokeId != lastLearnedStrokeId &&
                pendingSnapshot === snapshot &&
                pendingTargetRect == target.rect &&
                pendingRawEndedInside &&
                pendingTravelDp >= MIN_LEARN_TRAVEL_DP &&
                hypot(clickX - pendingLiftX, clickY - pendingLiftY) <= TAP_DRIFT_DP * safeDensity
            val timeOk = if (pendingLiftElapsedMs >= 0L && elapsedMs >= 0L) {
                (elapsedMs - pendingLiftElapsedMs) in 0L..CONFIRM_WINDOW_MS
            } else {
                true
            }
            val usedStrokeId = pendingStrokeId
            val speed = pendingFinishSpeedDp
            val decel = pendingFinishDecelDpPerSec2
            val sens = pendingSensScale
            pendingConsumed = true
            clearPending()
            if (!match || !timeOk) return false
            lastLearnedStrokeId = usedStrokeId
            return updateAggregates(speed, decel, sens, wallClockMs)
        }

        // 2. Direct in-stroke click (e.g. dwell click firing right after settling inside a target).
        if (activeStrokeId <= 0L || activeStrokeId == lastLearnedStrokeId ||
            !inStrokeRawInside || !inStrokeTravelDp.isFinite() || inStrokeTravelDp < MIN_LEARN_TRAVEL_DP ||
            !inStrokeFinishSpeedDp.isFinite() || inStrokeFinishSpeedDp < MIN_VALID_SPEED_DP ||
            inStrokeFinishSpeedDp > MAX_VALID_SPEED_DP ||
            !inStrokeFinishDecelDpPerSec2.isFinite() || inStrokeFinishDecelDpPerSec2 < 0f
        ) {
            return false
        }
        if (inStrokeLastMoveElapsedMs >= 0L && elapsedMs >= 0L) {
            val pauseMs = elapsedMs - inStrokeLastMoveElapsedMs
            if (pauseMs < 0L || pauseMs > PRE_LIFT_PAUSE_MAX_MS) return false
        }
        lastLearnedStrokeId = activeStrokeId
        return updateAggregates(inStrokeFinishSpeedDp, inStrokeFinishDecelDpPerSec2, inStrokeSensScale, wallClockMs)
    }

    private fun updateAggregates(
        finishSpeedDp: Float,
        finishDecelDpPerSec2: Float,
        sensScale: Float,
        wallClockMs: Long,
    ): Boolean {
        if (wallClockMs > 0L) applyTimeDecay(wallClockMs)
        val safeSens = if (sensScale.isFinite()) sensScale.coerceIn(1f, SNAP_MAX_SENSITIVITY_SPEED_SCALE) else 1f
        val normSpeed = (finishSpeedDp / safeSens).coerceIn(25f, 600f)
        val normDecel = (finishDecelDpPerSec2 / safeSens).coerceIn(60f, 2400f)
        val speedSample = (ln(normSpeed / BASELINE_FINISH_SPEED_DP) / SPEED_LOG_RANGE).coerceIn(-1f, 1f)
        val brakeSample = (ln(normDecel / BASELINE_FINISH_DECEL_DP_PER_SEC2) / DECEL_LOG_RANGE).coerceIn(-1f, 1f)
        val nextCount = (sampleCount + 1f).coerceAtMost(MAX_EFFECTIVE_SAMPLES)
        val alpha = maxOf(MIN_EMA_ALPHA, 1f / nextCount)
        sampleCount = nextCount
        speedHabit = (speedHabit + (speedSample - speedHabit) * alpha).coerceIn(-1f, 1f)
        brakeHabit = (brakeHabit + (brakeSample - brakeHabit) * alpha).coerceIn(-1f, 1f)
        if (wallClockMs > 0L) {
            // Round to the nearest minute to avoid storing fine-grained click timing.
            lastUpdatedMs = (wallClockMs / MS_PER_MINUTE) * MS_PER_MINUTE
        }
        recomputeModifiers()
        dirty = true
        return true
    }

    private fun applyTimeDecay(nowWallMs: Long) {
        val prev = lastUpdatedMs
        if (prev <= 0L || nowWallMs <= prev) return
        val elapsedDays = (nowWallMs - prev) / MS_PER_DAY
        if (elapsedDays > MAX_AGE_DAYS) {
            sampleCount = 0f
            speedHabit = 0f
            brakeHabit = 0f
            lastUpdatedMs = 0L
            return
        }
        val decay = 0.5.pow(elapsedDays / HALF_LIFE_DAYS).toFloat()
        sampleCount *= decay
        speedHabit *= decay
        brakeHabit *= decay
        if (sampleCount <= SnapHabitSnapshot.MIN_KEEP_SAMPLES) {
            sampleCount = 0f
            speedHabit = 0f
            brakeHabit = 0f
            lastUpdatedMs = 0L
        }
    }

    private fun recomputeModifiers() {
        val maturity = (sampleCount / MATURITY_SAMPLES).coerceIn(0f, 1f)
        val effSpeed = speedHabit * maturity
        val effBrake = brakeHabit * maturity
        modifiers.centerPullScale = (1f + 0.18f * effSpeed + 0.14f * effBrake).coerceIn(0.75f, 1.28f)
        modifiers.centerSpeedScale = (1f + 0.30f * effSpeed + 0.15f * effBrake).coerceIn(0.72f, 1.45f)
        modifiers.brakeWeightScale = (1f - 0.12f * effSpeed + 0.22f * effBrake).coerceIn(0.78f, 1.25f)
        modifiers.confirmTimeScale = (1f - 0.25f * effSpeed - 0.15f * effBrake).coerceIn(0.65f, 1.30f)
        modifiers.decelThresholdScale = (1f + 0.16f * effBrake).coerceIn(0.80f, 1.16f)
    }

    companion object {
        internal const val TAP_DRIFT_DP = 6f
        internal const val MIN_LEARN_TRAVEL_DP = 10f
        internal const val CONFIRM_WINDOW_MS = 2500L
        internal const val PRE_LIFT_PAUSE_MAX_MS = 1500L
        private const val MIN_VALID_SPEED_DP = 12f
        private const val MAX_VALID_SPEED_DP = 2500f
        private const val HALF_LIFE_DAYS = 14.0
        private const val MAX_AGE_DAYS = 60.0
        private const val MS_PER_DAY = 86_400_000.0
        private const val MS_PER_MINUTE = 60_000L
        private const val MATURITY_SAMPLES = 8f
        private const val MAX_EFFECTIVE_SAMPLES = 20f
        private const val MIN_EMA_ALPHA = 0.14f
        private const val BASELINE_FINISH_SPEED_DP = 110f
        private const val BASELINE_FINISH_DECEL_DP_PER_SEC2 = 380f
        private val SPEED_LOG_RANGE = ln(2.5f)
        private val DECEL_LOG_RANGE = ln(2.8f)
    }
}
