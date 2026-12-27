package io.github.opentouchpad

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sqrt

// ───────────────────────── 贝叶斯运动学目标意图预测 + 运动空间命中区扩大（零 android.* / 热路径零分配） ─────────────────────────

internal const val TARGET_SNAPSHOT_MAX_COUNT = 384
internal const val TARGET_SNAP_MAX_WIDTH_DP = 280f
internal const val TARGET_SNAP_MAX_HEIGHT_DP = 180f
internal const val TARGET_SNAP_SLIM_MAX_SHORT_DP = 88f
internal const val TARGET_SNAP_SLIM_MAX_LONG_DP = 560f
internal const val TARGET_SNAP_MAX_SCREEN_AREA_FRACTION = 0.30f

/** 判断低层级窗口中的控件中心是否被更高层级的交互窗口遮挡。 */
internal fun isRectOccludedByWindowBounds(
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    higherWindowRects: FloatArray,
    higherWindowCount: Int,
): Boolean {
    if (higherWindowCount <= 0) return false
    val cx = (left + right) * 0.5f
    val cy = (top + bottom) * 0.5f
    for (i in 0 until higherWindowCount) {
        val base = i * 4
        if (cx >= higherWindowRects[base] && cx <= higherWindowRects[base + 2] &&
            cy >= higherWindowRects[base + 1] && cy <= higherWindowRects[base + 3]
        ) {
            return true
        }
    }
    return false
}

private const val TERMINAL_BASE_CENTER_FRACTION = 0.85f
private const val CRUISE_PEAK_DECAY_TAU_SEC = 4.0f
private const val CRUISE_DECEL_DP_PER_SEC2 = 60f
private const val CRUISE_SPEED_DROP_RATIO = 0.88f
private const val CRUISE_TRACK_RESET_SPEED_DP = 102f
private const val CRUISE_TRACK_START_SPEED_DP = 108f
private const val CRUISE_SUPPRESS_SPEED_LOW_DP = 112f
private const val CRUISE_SUPPRESS_SPEED_HIGH_DP = 126f
private const val CRUISE_SUPPRESS_DIST_LOW_DP = 40f
private const val CRUISE_SUPPRESS_DIST_HIGH_DP = 56f
private const val CRUISE_DIST_CAP_DP = 120f
private const val CRUISE_TURN_RAMP_LOW = 0.20f
private const val CRUISE_TURN_MAX = 0.30f
private const val CRUISE_TURN_RESET = 0.35f
private const val TARGET_LOCK_ACQUIRE_THRESHOLD = 0.48f
private const val TARGET_LOCK_RELEASE_THRESHOLD = 0.24f
private const val TARGET_LOCK_SWITCH_MARGIN = 0.16f
private const val TARGET_BACKGROUND_PRIOR = 0.22f
private const val OFF_RAY_MAX_MISS_DP = 5.4f
private const val NOISE_GRAZE_SLOW_DOT_THRESHOLD = 0.955f
private const val NOISE_GRAZE_DEPTH_THRESHOLD = 0.35f
private const val GAP_FLANK_MAX_MISS_DP = 6.2f
private const val GAP_FLANK_LON_SLACK_DP = 6.0f
private const val GAP_AMBIGUITY_DIFF_LOW_DP = 0.9f
private const val GAP_AMBIGUITY_DIFF_HIGH_DP = 1.65f
private const val RAW_STEER_SHIFT_MAX_DP = 10f
private const val RAW_STEER_DECAY_UNLOCKED_TAU_SEC = 0.09f
private const val RAW_STEER_DECAY_IDLE_TAU_SEC = 0.14f
private const val RAW_STEER_SHIFT_EPS_SQ = 0.0025f
private const val STEER_OPPOSE_MIN_SHIFT_DP = 0.8f
private const val STEER_OPPOSE_FAST_DOT = -0.08f
private const val STEER_OPPOSE_SLOW_DOT = -0.03f
private const val STEER_OPPOSE_CONFIRM_SEC = 0.035f
private const val STEER_VETO_HOLD_SEC = 0.25f
private const val PARENT_BASE_LEAF_WEIGHT = 0.30f
private const val PARENT_RELAXED_LEAF_WEIGHT = 0.78f
private const val SLOW_HOMING_SPEED_LOW_DP = 108f
private const val SLOW_HOMING_SPEED_HIGH_DP = 144f
private const val DECEL_HOMING_LOW = 120f
private const val DECEL_HOMING_HIGH = 240f
private const val DECEL_SPEED_CUTOFF_LOW_DP = 265f
private const val DECEL_SPEED_CUTOFF_HIGH_DP = 400f
private const val PRED_DECEL_CLAMP_DP_PER_SEC2 = 900f
private const val PRED_DECEL_TAU_SEC = 0.032f
private const val PRED_KIN_DECEL_LOW = 50f
private const val PRED_KIN_DECEL_HIGH = 105f
private const val HEADING_FAST_TAU_SEC = 0.018f
private const val HEADING_SLOW_REF_ARC_DP = 12f
private const val HEADING_SLOW_TAU_MIN_SEC = 0.055f
private const val HEADING_SLOW_TAU_MAX_SEC = 0.140f
private const val HEADING_LONG_REF_ARC_DP = 44f
private const val HEADING_LONG_TAU_MIN_SEC = 0.140f
private const val HEADING_LONG_TAU_MAX_SEC = 0.340f
private const val HEADING_VOL_ATTACK_TAU_SEC = 0.020f
private const val HEADING_VOL_DECAY_TAU_SEC = 0.140f
private const val TURN_CHORD_LOW = 0.065f
private const val TURN_CHORD_HIGH = 0.19f
private const val LONG_TURN_CHORD_LOW = 0.17f
private const val LONG_TURN_CHORD_HIGH = 0.34f
private const val SHARP_TURN_DOT_THRESHOLD = 0.30f
private const val MODERATE_SHARP_TURN_DOT = 0.55f
private const val DIR_DIVERGE_DOT_LOW = 0.72f
private const val DIR_DIVERGE_DOT_HIGH = 0.90f
private const val CURVE_SPEED_GATE_LOW_DP = 58f
private const val CURVE_SPEED_GATE_HIGH_DP = 102f
private const val GLANCE_CURVE_SPEED_LOW_DP = 40f
private const val GLANCE_CURVE_SPEED_HIGH_DP = 70f
private const val CURVE_VETO_SCALE_THRESHOLD = 0.18f
private const val GLANCE_EXIT_TIME_LOW_SEC = 0.04f
private const val GLANCE_EXIT_TIME_HIGH_SEC = 0.14f
private const val EDGE_GLANCE_DEPTH_LOW = 0.15f
private const val EDGE_GLANCE_DEPTH_HIGH = 0.50f
private const val LOCK_TURN_ESCAPE_DOT = 0.80f
private const val LOCK_TURN_MIN_SPEED_DP = 45f
private const val TURN_ESCAPE_MIN_SPEED_DP = 18f
private const val TURN_ESCAPE_OUTSIDE_MAX_DP = 18f
private const val TURN_ESCAPE_OUTSIDE_MAX_SEC = 0.25f
private const val PRED_KIN_HORIZON_MAX_SEC = 0.62f
private const val PRED_PASS_HORIZON_SEC = 0.45f
private const val MAX_RAY_REACH_DP = 140f
private const val PRED_MAX_DIST_DP = 96f
private const val PRED_TERMINAL_SPEED_DP = 45f
private const val OUTSIDE_BRAKE_MIN_DIST_DP = 8f
private const val OUTSIDE_BRAKE_MAX_DIST_DP = 22f
private const val DOWNSTREAM_LEAD_MIN_DP = 10f
private const val DOWNSTREAM_MIN_LEAF_SCORE = 0.22f
private const val PASS_MIN_SPEED_DP = 80f
private const val PASS_MAX_TURN_INSTABILITY = 0.35f
private const val PASS_MIN_APPROACH_COS = 0.70f
private const val PASS_MIN_CHILD_CHORD_DP = 4f
private const val PASS_FRONT_MARGIN_DP = 12f
private const val PASS_EXIT_OVERSHOOT_DP = 14f
private const val CHILD_CORRIDOR_LOW_DP = 2.5f
private const val CHILD_CORRIDOR_HIGH_DP = 8.5f
private const val CHILD_MOTION_NEAR_LOW_DP = 28f
private const val CHILD_MOTION_NEAR_HIGH_DP = 52f
private const val CHILD_MOTION_SPEED_LOW_DP = 58f
private const val CHILD_MOTION_SPEED_HIGH_DP = 88f
private const val CHILD_TIME_REACH_LOW_SEC = 0.85f
private const val CHILD_TIME_REACH_HIGH_SEC = 1.50f
private const val CHILD_MIN_APPROACH_COS = 0.50f

/**
 * 屏幕可点击控件的平坦几何快照（无文本、无 Android 对象引用、热路径零分配）。
 * 构建完成后按面积升序排列并标记包含更小子控件的父容器，确保嵌套卡片中的小按钮优先胜出。
 */
internal class TargetRectSnapshot(
    val capacity: Int = TARGET_SNAPSHOT_MAX_COUNT,
) {
    val left = FloatArray(capacity)
    val top = FloatArray(capacity)
    val right = FloatArray(capacity)
    val bottom = FloatArray(capacity)
    val area = FloatArray(capacity)
    val minDim = FloatArray(capacity)
    val hasSmallerChild = BooleanArray(capacity)
    val parentIndex = IntArray(capacity) { -1 }

    var count: Int = 0
        private set
    var generation: Int = 0
        private set

    fun clear() {
        count = 0
        generation++
    }

    fun beginBuild() {
        count = 0
    }

    fun addRect(
        l: Float,
        t: Float,
        r: Float,
        b: Float,
        density: Float,
        screenAreaPx: Float = 0f,
    ): Boolean {
        if (!l.isFinite() || !t.isFinite() || !r.isFinite() || !b.isFinite()) return false
        val w = r - l
        val h = b - t
        if (w <= 1f || h <= 1f) return false
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val wDp = w / safeDensity
        val hDp = h / safeDensity
        val shortDp = minOf(wDp, hDp)
        val longDp = maxOf(wDp, hDp)
        val fitsCompact = wDp <= TARGET_SNAP_MAX_WIDTH_DP && hDp <= TARGET_SNAP_MAX_HEIGHT_DP
        val fitsSlimBar = shortDp <= TARGET_SNAP_SLIM_MAX_SHORT_DP && longDp <= TARGET_SNAP_SLIM_MAX_LONG_DP
        if (!fitsCompact && !fitsSlimBar) {
            return false
        }
        val rectArea = w * h
        if (screenAreaPx > 1f && rectArea > screenAreaPx * TARGET_SNAP_MAX_SCREEN_AREA_FRACTION) {
            return false
        }
        // Deduplicate exact identical bounds before consuming capacity so duplicate accessibility nodes cannot dilute posteriors.
        for (i in 0 until count) {
            if (left[i] == l && top[i] == t && right[i] == r && bottom[i] == b) {
                return true
            }
        }
        if (count >= capacity) return false
        val idx = count++
        left[idx] = l
        top[idx] = t
        right[idx] = r
        bottom[idx] = b
        area[idx] = rectArea
        minDim[idx] = minOf(w, h)
        hasSmallerChild[idx] = false
        return true
    }

    /**
     * 按面积升序原地插入排序，并标记严格包裹更小子节点的父容器。
     */
    fun finishBuild() {
        for (i in 1 until count) {
            val l = left[i]
            val t = top[i]
            val r = right[i]
            val b = bottom[i]
            val a = area[i]
            val m = minDim[i]
            var j = i - 1
            while (j >= 0 && area[j] > a) {
                left[j + 1] = left[j]
                top[j + 1] = top[j]
                right[j + 1] = right[j]
                bottom[j + 1] = bottom[j]
                area[j + 1] = area[j]
                minDim[j + 1] = minDim[j]
                j--
            }
            left[j + 1] = l
            top[j + 1] = t
            right[j + 1] = r
            bottom[j + 1] = b
            area[j + 1] = a
            minDim[j + 1] = m
        }

        for (i in 0 until count) {
            hasSmallerChild[i] = false
            parentIndex[i] = -1
        }
        for (i in 0 until count) {
            val li = left[i]
            val ti = top[i]
            val ri = right[i]
            val bi = bottom[i]
            val ai = area[i]
            for (j in 0 until i) {
                if (area[j] >= ai * 0.90f) break
                val interW = minOf(ri, right[j]) - maxOf(li, left[j])
                if (interW <= 0f) continue
                val interH = minOf(bi, bottom[j]) - maxOf(ti, top[j])
                if (interH <= 0f) continue
                if (interW * interH >= area[j] * 0.85f) {
                    hasSmallerChild[i] = true
                    if (parentIndex[j] < 0) {
                        parentIndex[j] = i
                    }
                }
            }
        }
        generation++
    }

    fun containsPoint(index: Int, x: Float, y: Float): Boolean =
        index in 0 until count &&
            x >= left[index] && x <= right[index] &&
            y >= top[index] && y <= bottom[index]

    fun distanceToRect(index: Int, x: Float, y: Float): Float {
        val cx = x.coerceIn(left[index], right[index])
        val cy = y.coerceIn(top[index], bottom[index])
        return hypot(x - cx, y - cy)
    }
}

/** 可复用的目标预测单步输出（热路径零分配）。 */
internal class TargetStepResult {
    var dx: Float = 0f
    var dy: Float = 0f
    var lockedIndex: Int = -1
    var confidence: Float = 0f
    var insideLocked: Boolean = false
    var gainApplied: Float = 1f
    var assistance: Float = 0f
    var radiusDp: Float = 0f
        private set
    var pullWeight: Float = 0f
        private set

    var brakeWeight: Float = 0f
        private set
    var centerFraction: Float = 0f
        private set
    var centerSpeedDpPerSec: Float = 0f
        private set

    // Apply policy only after scoring. A target outside the current reach can
    // accumulate evidence without moving the cursor or changing its own score.
    fun updateSnapResponse(
        target: SnapTarget?, baseRadiusDp: Float, density: Float,
        confidence: Float, homing: Float, retention: Float,
        stability: Float = 1f, speedDpPerSec: Float = 0f,
    ) {
        if (target == null) {
            // Standalone predictor with no snap policy.
            radiusDp = baseRadiusDp
            pullWeight = 1f
            brakeWeight = 1f
            centerFraction = 0f
            centerSpeedDpPerSec = 0f
            return
        }
        val certainty = smoothRamp(confidence, 0.42f, 0.72f) * homing * retention * stability
        val openness = target.intentOpenness(density)
        // Compact controls benefit from precise centering. Keep the user's aim
        // on larger surfaces, even after a long, steady approach.
        val precision = 1f - smoothRamp(minOf(target.rect.width, target.rect.height) / density, 48f, 116f)
        val deliberate = 1f - smoothRamp(speedDpPerSec, 65f, 160f)
        val sizeScale = 0.45f + 0.55f * precision
        centerFraction = (0.12f + 0.88f * certainty) * sizeScale
        centerSpeedDpPerSec = 120f + 280f * certainty * (0.6f + 0.4f * deliberate)
        brakeWeight = (0.25f + 0.75f * certainty) * (0.55f + 0.45f * precision) *
            (0.65f + 0.35f * deliberate)
        // 12 dp becomes 5.4..21 dp in open space. Apply crowding after the cap
        // so even the maximum slider position backs off in a tightly packed grid.
        val reach = minOf(AssistSnapConfig.MAX_RADIUS_DP.toFloat(), baseRadiusDp * (0.45f + 1.30f * certainty))
        radiusDp = if (target.edgeCaptureEligible) reach * (0.45f + 0.55f * openness) * sizeScale else 0f
        pullWeight = (0.25f + 0.75f * certainty) * (0.70f + 0.30f * openness) * sizeScale
    }

    fun widenRadiusDp(newRadiusDp: Float) {
        if (newRadiusDp > radiusDp) radiusDp = newRadiusDp
    }

    /**
     * Populates response fields when strong unassisted terminal stopping evidence takes over
     * above conservative base-path speed cutoffs.
     */
    fun applyTerminalResponse(
        target: SnapTarget,
        baseRadiusDp: Float,
        density: Float,
        termConfidence: Float,
        termHoming: Float,
        termRetention: Float,
        termStability: Float,
        speedDpPerSec: Float,
        habit: SnapHabitModifiers,
    ) {
        updateSnapResponse(
            target = target,
            baseRadiusDp = baseRadiusDp,
            density = density,
            confidence = termConfidence,
            homing = termHoming,
            retention = termRetention,
            stability = termStability,
            speedDpPerSec = speedDpPerSec,
        )
        val precision = 1f - smoothRamp(minOf(target.rect.width, target.rect.height) / density, 48f, 116f)
        val sizeScale = 0.45f + 0.55f * precision
        val certainty = smoothRamp(termConfidence, 0.42f, 0.72f) * termHoming * termRetention * termStability
        val boostedCenter = maxOf(centerFraction, (0.28f + 0.72f * certainty) * sizeScale) * TERMINAL_BASE_CENTER_FRACTION
        centerFraction = (boostedCenter * moderateHabitCenterPull(habit.centerPullScale)).coerceIn(0f, sizeScale)
        centerSpeedDpPerSec = (maxOf(centerSpeedDpPerSec, 180f + 220f * certainty) * habit.centerSpeedScale)
            .coerceIn(90f, 540f)
        pullWeight = (maxOf(pullWeight, (0.45f + 0.55f * certainty) * sizeScale) *
            (0.85f + 0.15f * habit.centerPullScale)).coerceIn(0f, 1f)
        confidence = termConfidence.coerceIn(0f, 1f)
        assistance = (termConfidence * termHoming * termRetention).coerceIn(0f, 1f)
    }

    /**
     * Smoothly adjusts centering bounds and speed for an already-locked base-path prediction
     * corroborated by raw terminal stopping evidence without rewriting target selection or braking.
     */
    fun blendTerminalBoost(
        target: SnapTarget,
        density: Float,
        termEvidence: Float,
        @Suppress("UNUSED_PARAMETER") termConfidence: Float,
        habit: SnapHabitModifiers,
    ) {
        if (termEvidence <= 0.15f) return
        val blend = smoothRamp(termEvidence, 0.15f, 0.70f)
        val precision = 1f - smoothRamp(minOf(target.rect.width, target.rect.height) / density, 48f, 116f)
        val sizeScale = 0.45f + 0.55f * precision
        val pullScale = moderateHabitCenterPull(habit.centerPullScale)
        val termCenter = (maxOf(centerFraction, (0.35f + 0.65f * blend) * sizeScale * TERMINAL_BASE_CENTER_FRACTION) *
            pullScale).coerceIn(0f, sizeScale)
        centerFraction = (centerFraction + (termCenter - centerFraction) * blend).coerceIn(0f, sizeScale)
        val targetSpeed = (maxOf(centerSpeedDpPerSec, 220f + 180f * blend) * habit.centerSpeedScale)
            .coerceIn(90f, 540f)
        centerSpeedDpPerSec = (centerSpeedDpPerSec + (targetSpeed - centerSpeedDpPerSec) * blend).coerceIn(90f, 540f)
    }

    private fun moderateHabitCenterPull(scale: Float): Float =
        if (scale < 1f) (1f - (1f - scale) * 1.35f).coerceAtLeast(0.65f) else scale

    fun setPassthrough(stepDx: Float, stepDy: Float) {
        dx = stepDx
        dy = stepDy
        lockedIndex = -1
        confidence = 0f
        insideLocked = false
        gainApplied = 1f
        assistance = 0f
        radiusDp = 0f
        pullWeight = 0f
        brakeWeight = 0f
        centerFraction = 0f
        centerSpeedDpPerSec = 0f
    }
}

/**
 * 贝叶斯运动学目标意图预测器 + 运动空间命中区扩大器（Motor-Space Target Expansion）：
 * - 改进 Fitts 两阶段运动识别：高速未减速路过时增益维持 1.0× 不发黏；接近减速或慢速微瞄时平滑扩宽有效宽度 W_e；
 * - 前向锥角与离开检测：背离目标或主动移出按钮时阻力瞬间归零；
 * - 叶子小目标优先 + Fitts 难度加权：大卡片不吞小图标，微型控件获得更强稳态助力；
 * - 贝叶斯后验累积与迟滞防抖：相邻密集图标间不来回横跳；
 * - dt 归一化纯前向引导：60/120/240Hz 手感一致，且绝不反向拉扯光标。
 */
internal class TargetIntentPredictor(
    maxTargets: Int = TARGET_SNAPSHOT_MAX_COUNT,
) {
    private val beliefs = FloatArray(maxTargets)
    private val posteriors = FloatArray(maxTargets)
    // Single-source curve/edge-skim pass factor recorded during candidate evaluation and reused for lock output.
    private val candidateCurveScale = FloatArray(maxTargets)
    private val childNearestDistSq = FloatArray(maxTargets)
    private val parentYieldUrgency = FloatArray(maxTargets)
    private val parentFarChildIdx = IntArray(maxTargets)
    private val parentFarChildEntryDp = FloatArray(maxTargets)
    // Per-leaf steady unsteered ray cache: -1f = uncomputed, -2f = intersects/inside, >=0f = miss in dp.
    private val leafSteadyMissDp = FloatArray(maxTargets)
    private var seenGeneration = -1
    private var seenSnapshot: TargetRectSnapshot? = null
    private var fastSpeedDp = 0f
    private var slowSpeedDp = 0f
    private var hasPrevSpeed = false
    private var smoothedAccelDpPerSec2 = 0f
    private var smoothedWideAccelDpPerSec2 = 0f
    private var straightCruiseDistDp = 0f
    private var cruisePeakSpeedDp = 0f
    private var fastDirX = 0f
    private var fastDirY = 0f
    private var slowDirX = 0f
    private var slowDirY = 0f
    private var longDirX = 0f
    private var longDirY = 0f
    private var hasPrevDir = false
    private var hasPrevCursor = false
    private var prevCursorX = 0f
    private var prevCursorY = 0f
    private var headingVol = 0f
    private var lockDirX = 0f
    private var lockDirY = 0f
    private var hasLockDir = false
    // Survives transient lock clears (e.g. brief high-speed frame or curve veto) while still inside the same rect,
    // so a multi-frame active turn can still latch turn-escape and avoid re-locking the old target.
    private var lastInsideIdx = -1
    private var lastInsideDirX = 0f
    private var lastInsideDirY = 0f
    private var predDistDp = 0f
    private var predReliability = 0f
    private var predSigmaLonDp = 16f
    private var predSigmaLatDp = 5f
    // Bounded cumulative lateral displacement (dp) injected by our own steering during the active homing episode.
    private var rawSteerShiftDpX = 0f
    private var rawSteerShiftDpY = 0f
    private var steerTargetIdx = -1
    private var steerAxisX = 0f
    private var steerAxisY = 0f
    private var steerOpposeSec = 0f
    private var steerVetoActive = false
    private var steerVetoHoldSec = 0f
    private var lastHomingFactor = 0f
    private var lastLockRetention = 0f
    private var outwardDurationSec = 0f
    private var escapeTargetIndex = -1
    private var escapeDirX = 0f
    private var escapeDirY = 0f
    private var escapeActive = false
    private var escapeByTurn = false
    private var escapeOutsideSec = 0f
    private var stopDurationSec = 0f
    private var rayIntersects = false
    private var rayClosestS = 0f
    private var rayExitS = 0f
    private var rayMissPx = 0f
    private var rayBestDistSq = 0f
    // Reused per-step pre-pass summary fields (zero allocation, keeps helper parameter lists concise).
    private var nearestDirectLeafDistPx = Float.POSITIVE_INFINITY
    private var nearestDirectLeafIdx = -1
    private var bestPredLeafIdx = -1
    private var bestPredLeafScore = 0f
    private var bestPredLeafEntryDp = 0f
    private var bestPredLeafCenterDp = 0f
    private var flankPosMissDp = Float.POSITIVE_INFINITY
    private var flankPosSMin = 0f
    private var flankPosSMax = 0f
    private var flankPosIdx = -1
    private var flankNegMissDp = Float.POSITIVE_INFINITY
    private var flankNegSMin = 0f
    private var flankNegSMax = 0f
    private var flankNegIdx = -1

    var lockedIndex: Int = -1
        private set
    var lockConfidence: Float = 0f
        private set
    var insideLockedTarget: Boolean = false
        private set

    /** 提供给震颤滤波器的反向耦合强度：光标高置信度停留在锁定目标内时增强终端稳态阻尼。 */
    val terminalLockBoost: Float
        get() = if (lockedIndex >= 0 && insideLockedTarget && lockConfidence >= 0.45f) {
            smoothRamp(lockConfidence, 0.45f, 0.85f) * lastHomingFactor * lastLockRetention
        } else {
            0f
        }

    internal fun isEscapedTarget(index: Int): Boolean =
        escapeActive && escapeTargetIndex == index

    private fun clearLastInside() {
        lastInsideIdx = -1
        lastInsideDirX = 0f
        lastInsideDirY = 0f
    }

    fun reset() {
        clearLock()
        resetKinematics()
        seenGeneration = -1
        seenSnapshot = null
    }

    fun onStrokeStart() {
        clearLock()
        resetKinematics()
    }

    fun onStrokeEnd() {
        clearLock()
        resetKinematics()
    }

    private fun resetSpeedEnvelope() {
        fastSpeedDp = 0f
        slowSpeedDp = 0f
        hasPrevSpeed = false
        smoothedAccelDpPerSec2 = 0f
        smoothedWideAccelDpPerSec2 = 0f
        straightCruiseDistDp = 0f
        cruisePeakSpeedDp = 0f
    }

    private fun clearSteerVeto() {
        steerTargetIdx = -1
        steerAxisX = 0f
        steerAxisY = 0f
        steerOpposeSec = 0f
        steerVetoActive = false
        steerVetoHoldSec = 0f
    }

    private fun clearRawSteerShift() {
        rawSteerShiftDpX = 0f
        rawSteerShiftDpY = 0f
        clearSteerVeto()
    }

    private fun decayRawSteerShift(dt: Float, tauSec: Float) {
        if (rawSteerShiftDpX * rawSteerShiftDpX + rawSteerShiftDpY * rawSteerShiftDpY <= RAW_STEER_SHIFT_EPS_SQ) {
            clearRawSteerShift()
            return
        }
        val keep = 1f - computeVrrEmaAlpha(dt, tauSec)
        rawSteerShiftDpX *= keep
        rawSteerShiftDpY *= keep
        if (rawSteerShiftDpX * rawSteerShiftDpX + rawSteerShiftDpY * rawSteerShiftDpY <= RAW_STEER_SHIFT_EPS_SQ) {
            clearRawSteerShift()
        }
    }

    private fun resetKinematics() {
        resetSpeedEnvelope()
        fastDirX = 0f
        fastDirY = 0f
        slowDirX = 0f
        slowDirY = 0f
        longDirX = 0f
        longDirY = 0f
        hasPrevDir = false
        hasPrevCursor = false
        headingVol = 0f
        predDistDp = 0f
        predReliability = 0f
        predSigmaLonDp = 16f
        predSigmaLatDp = 5f
        clearRawSteerShift()
    }

    fun onTargetsInvalidated() {
        clearLock()
        resetKinematics()
    }

    fun clearLock() {
        clearActiveLock()
        clearLastInside()
        clearEscapeLatch()
        stopDurationSec = 0f
        clearRawSteerShift()
    }

    /** Clears only active confidence/lock state while preserving valid escape and last-inside turn context. */
    private fun clearActiveLock() {
        beliefs.fill(0f)
        posteriors.fill(0f)
        lockedIndex = -1
        lockConfidence = 0f
        insideLockedTarget = false
        hasLockDir = false
        lastHomingFactor = 0f
        lastLockRetention = 0f
    }

    private fun clearEscapeLatch() {
        escapeTargetIndex = -1
        escapeDirX = 0f
        escapeDirY = 0f
        escapeActive = false
        escapeByTurn = false
        escapeOutsideSec = 0f
        outwardDurationSec = 0f
    }

    fun step(
        cursorX: Float,
        cursorY: Float,
        stepDxPx: Float,
        stepDyPx: Float,
        velXDpPerSec: Float,
        velYDpPerSec: Float,
        dtSec: Float,
        density: Float,
        snapshot: TargetRectSnapshot,
        tremorConfidence: Float = 0f,
        out: TargetStepResult,
        // Apply limits before accumulating lateral displacement for the unsteered reference.
        snapTargets: List<SnapTarget>? = null,
        baseRadiusDp: Float = Float.POSITIVE_INFINITY,
        steerScale: Float = 1f,
        outsideBrake: Float = 0.20f,
    ) {
        if (!cursorX.isFinite() || !cursorY.isFinite() ||
            !stepDxPx.isFinite() || !stepDyPx.isFinite() ||
            snapshot.count <= 0
        ) {
            clearLock()
            resetKinematics()
            out.setPassthrough(
                if (stepDxPx.isFinite()) stepDxPx else 0f,
                if (stepDyPx.isFinite()) stepDyPx else 0f,
            )
            return
        }

        // Worker scans publish new immutable objects, each initially at generation one.
        if (seenSnapshot !== snapshot || seenGeneration != snapshot.generation) {
            seenSnapshot = snapshot
            clearLock()
            resetKinematics()
            seenGeneration = snapshot.generation
        }

        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val dt = if (dtSec.isFinite()) dtSec.coerceIn(0.0015f, 0.10f) else 0.016f
        val safeTremor = if (tremorConfidence.isFinite()) tremorConfidence.coerceIn(0f, 1f) else 0f
        val stepMag = hypot(stepDxPx, stepDyPx)
        val rawStepVx = (stepDxPx / safeDensity) / dt
        val rawStepVy = (stepDyPx / safeDensity) / dt
        val stepSpeed = hypot(rawStepVx, rawStepVy)
        val hasHintVel = velXDpPerSec.isFinite() && velYDpPerSec.isFinite()
        val hintVx = if (hasHintVel) velXDpPerSec else rawStepVx
        val hintVy = if (hasHintVel) velYDpPerSec else rawStepVy
        val hintSpeed = hypot(hintVx, hintVy)

        // 密度/采样率无关停步保护：避免陈旧平滑速度在无真实位移时继续锁定、刹车或输出终端增强
        if (stepMag <= 1e-5f || stepSpeed <= 0.5f) {
            stopDurationSec += dt
            val insideCur = lockedIndex in 0 until snapshot.count &&
                snapshot.containsPoint(lockedIndex, cursorX, cursorY)
            // 仅在目标内伴随震颤且处于极短换向波峰帧时暂留锁定，防止终端耦合逐帧闪烁
            val keepTremorHold = insideCur && safeTremor >= 0.15f &&
                stopDurationSec <= 0.025f && hintSpeed <= 80f
            if (!keepTremorHold) {
                clearLock()
                resetKinematics()
            }
            out.setPassthrough(stepDxPx, stepDyPx)
            return
        }
        stopDurationSec = 0f
        val hadPrevCursor = hasPrevCursor
        val prevX = prevCursorX
        val prevY = prevCursorY
        prevCursorX = cursorX
        prevCursorY = cursorY
        hasPrevCursor = true
        if (lastInsideIdx >= 0 && (lastInsideIdx >= snapshot.count || !snapshot.containsPoint(lastInsideIdx, cursorX, cursorY))) {
            clearLastInside()
        }

        // 始终以真实步向作为几何与正交纠偏基准；低速真实反向同样丢弃陈旧提示速度
        val dirX = stepDxPx / stepMag
        val dirY = stepDyPx / stepMag
        val speed: Float
        if (hasHintVel && hintSpeed > 12f) {
            val dirDot = (rawStepVx * hintVx + rawStepVy * hintVy) / (stepSpeed * hintSpeed)
            if (dirDot < 0.30f) {
                speed = stepSpeed
                // Discard only the speed envelope on opposing stale hint velocity so direction history
                // remains intact for checkSharpTurn() and turn-escape latching.
                if (dirDot < 0f) {
                    resetSpeedEnvelope()
                }
            } else if (stepSpeed >= hintSpeed) {
                speed = stepSpeed
            } else {
                speed = stepSpeed * 0.65f + hintSpeed * 0.35f
            }
        } else {
            speed = stepSpeed
        }

        updateSpeedEnvelope(speed, dt)
        keepOrClearEscapeLocation(cursorX, cursorY, dt, safeDensity, snapshot, snapshot.count.coerceAtMost(beliefs.size))

        if (checkSharpTurn(dirX, dirY, speed, safeTremor, safeDensity, snapshot, cursorX, cursorY, hadPrevCursor, prevX, prevY)) {
            out.setPassthrough(stepDxPx, stepDyPx)
            return
        }

        val turnInstability = updateHeadingState(dirX, dirY, speed, dt)
        val rayDirX = fastDirX
        val rayDirY = fastDirY
        val decelDpPerSec2 = -smoothedAccelDpPerSec2
        val decelRel = smoothRamp(decelDpPerSec2, DECEL_HOMING_LOW, DECEL_HOMING_HIGH)
        val kinWeight = smoothRamp(decelDpPerSec2, PRED_KIN_DECEL_LOW, PRED_KIN_DECEL_HIGH)
        updateEndpointPrediction(speed, decelDpPerSec2, decelRel, kinWeight, turnInstability)

        val slowFactor = 1f - smoothRamp(speed, SLOW_HOMING_SPEED_LOW_DP, SLOW_HOMING_SPEED_HIGH_DP)
        val decelFactor = decelRel * (1f - smoothRamp(speed, DECEL_SPEED_CUTOFF_LOW_DP, DECEL_SPEED_CUTOFF_HIGH_DP))
        val decayedCruisePeak = cruisePeakSpeedDp * (1f - computeVrrEmaAlpha(dt, CRUISE_PEAK_DECAY_TAU_SEC))
        cruisePeakSpeedDp = maxOf(decayedCruisePeak, slowSpeedDp)
        val isCruiseDecel = decelRel > 0.08f ||
            -smoothedWideAccelDpPerSec2 > CRUISE_DECEL_DP_PER_SEC2 ||
            (cruisePeakSpeedDp > 1f && slowSpeedDp < cruisePeakSpeedDp * CRUISE_SPEED_DROP_RATIO)
        if (isCruiseDecel || slowSpeedDp < CRUISE_TRACK_RESET_SPEED_DP || turnInstability >= CRUISE_TURN_RESET) {
            straightCruiseDistDp = 0f
        } else if (slowSpeedDp >= CRUISE_TRACK_START_SPEED_DP && turnInstability < CRUISE_TURN_MAX) {
            straightCruiseDistDp = (straightCruiseDistDp + stepMag / safeDensity).coerceAtMost(CRUISE_DIST_CAP_DP)
        }
        val cruiseFactor = if (snapTargets != null && !isCruiseDecel) {
            smoothRamp(slowSpeedDp, CRUISE_SUPPRESS_SPEED_LOW_DP, CRUISE_SUPPRESS_SPEED_HIGH_DP) *
                smoothRamp(straightCruiseDistDp, CRUISE_SUPPRESS_DIST_LOW_DP, CRUISE_SUPPRESS_DIST_HIGH_DP) *
                (1f - smoothRamp(turnInstability, CRUISE_TURN_RAMP_LOW, CRUISE_TURN_RESET))
        } else {
            0f
        }
        val homingFactor = maxOf(slowFactor * (1f - cruiseFactor), decelFactor).coerceIn(0f, 1f)
        if (homingFactor < 0.05f) {
            clearActiveLock()
            clearRawSteerShift()
            out.setPassthrough(stepDxPx, stepDyPx)
            return
        }

        if (tryLatchTurnEscape(dirX, dirY, rayDirX, rayDirY, speed, safeTremor, safeDensity, snapshot, cursorX, cursorY, hadPrevCursor, prevX, prevY)) {
            clearRawSteerShift()
            out.setPassthrough(stepDxPx, stepDyPx)
            return
        }

        val lookaheadPx = (36f + (speed * 0.075f).coerceAtMost(64f)) * safeDensity
        val maxRayLenPx = MAX_RAY_REACH_DP * safeDensity
        val directRayLenPx = maxOf(
            lookaheadPx + (speed * 0.12f).coerceAtMost(28f) * safeDensity,
            (predDistDp + predSigmaLonDp) * safeDensity,
        ).coerceAtMost(maxRayLenPx)
        val offRayAimFactor = (maxOf(
            1f - smoothRamp(speed, 85f, 130f),
            decelFactor * (1f - smoothRamp(speed, 110f, 175f)),
        ) * (1f - turnInstability)).coerceIn(0f, 1f)
        val curveEffect = turnInstability * smoothRamp(speed, CURVE_SPEED_GATE_LOW_DP, CURVE_SPEED_GATE_HIGH_DP)
        val glanceCurve = turnInstability * smoothRamp(speed, GLANCE_CURVE_SPEED_LOW_DP, GLANCE_CURVE_SPEED_HIGH_DP)
        val checkCurveRay = curveEffect > 0.15f || glanceCurve > 0.15f
        val alphaUp = computeVrrEmaAlpha(dt, 0.045f)
        val alphaDown = computeVrrEmaAlpha(dt, 0.028f)
        val count = snapshot.count.coerceAtMost(beliefs.size)

        updateEscapeLatch(cursorX, cursorY, dirX, dirY, speed, safeTremor, dt, snapshot, count)

        // Steady off-ray reference: evaluate flanking clearance and shallow noise grazes with slowDir from the
        // unsteered cursor position, while letting clearly dominant/converging locks score off actual cursor progress.
        val hasRawSteerShift =
            rawSteerShiftDpX * rawSteerShiftDpX + rawSteerShiftDpY * rawSteerShiftDpY > RAW_STEER_SHIFT_EPS_SQ
        val steadyRefX = if (hasRawSteerShift) cursorX - rawSteerShiftDpX * safeDensity else cursorX
        val steadyRefY = if (hasRawSteerShift) cursorY - rawSteerShiftDpY * safeDensity else cursorY
        val fastSlowDot = rayDirX * slowDirX + rayDirY * slowDirY
        val avoidAwayBlend = maxOf(
            smoothRamp(turnInstability, 0.20f, 0.35f),
            smoothRamp(1f - fastSlowDot, 0.025f, 0.045f),
        )
        val steadyFastShrink = (1f - decelRel) * smoothRamp(speed, 90f, 130f)
        val unstableShrink = smoothRamp(turnInstability, 0.15f, 0.45f)
        val effOffRayMaxMissDp = (OFF_RAY_MAX_MISS_DP - 1.4f * maxOf(steadyFastShrink, unstableShrink))
            .coerceIn(3.8f, OFF_RAY_MAX_MISS_DP)

        val passReachDp = computePassReachDp(speed, decelDpPerSec2, kinWeight)
        val allowPassScan = turnInstability < PASS_MAX_TURN_INSTABILITY && speed > PASS_MIN_SPEED_DP
        val invSigmaLonSq = 1f / (predSigmaLonDp * predSigmaLonDp)
        runSubtreePrePass(
            cursorX, cursorY, steadyRefX, steadyRefY, dirX, dirY, rayDirX, rayDirY, slowDirX, slowDirY,
            speed, safeDensity, lookaheadPx, directRayLenPx, maxRayLenPx, passReachDp, allowPassScan,
            invSigmaLonSq, snapshot, count,
        )
        val holdShiftDecay = updateSteerOpposition(
            cursorX, cursorY, rayDirX, rayDirY, slowDirX, slowDirY, dirX, dirY, dt, snapshot, count,
        )
        val downstreamGateActive = (
            speed > 130f || decelRel > 0.25f || (speed > 95f && kinWeight > 0.25f)
            ) && bestPredLeafIdx >= 0 && bestPredLeafScore > DOWNSTREAM_MIN_LEAF_SCORE && predReliability > 0.30f

        candidateCurveScale.fill(1f, 0, count)
        var sumBelief = 0f
        for (i in 0 until count) {
            val l = snapshot.left[i]
            val t = snapshot.top[i]
            val r = snapshot.right[i]
            val b = snapshot.bottom[i]
            val nearX = cursorX.coerceIn(l, r)
            val nearY = cursorY.coerceIn(t, b)
            val toNx = nearX - cursorX
            val toNy = nearY - cursorY
            val distPx = hypot(toNx, toNy)
            val outside = distPx > 0.001f
            val approachCos = if (outside) {
                minOf(
                    (dirX * toNx + dirY * toNy) / distPx,
                    (rayDirX * toNx + rayDirY * toNy) / distPx,
                )
            } else {
                1f
            }

            var forceZeroBelief = false
            var predDownstreamSuppress = 1f
            val likelihood: Float
            if (distPx > lookaheadPx || (outside && approachCos < 0.15f)) {
                likelihood = 0f
                forceZeroBelief = true
            } else if (i == escapeTargetIndex && escapeActive && (!outside || escapeOutsideSec > 0f)) {
                likelihood = 0f
                forceZeroBelief = true
            } else if (steerVetoActive && i == steerTargetIdx) {
                likelihood = 0f
                forceZeroBelief = true
            } else {
                val cx = (l + r) * 0.5f
                val cy = (t + b) * 0.5f
                val rectW = r - l
                val rectH = b - t
                // 方向感知有效宽度（椭圆投影，45° 旋转不变）：沿细长条垂直接近按窄边计难，沿长边横向滑过减轻干扰
                val effectiveDimDp = hypot(rectW * dirX, rectH * dirY) / safeDensity
                val fittsWeight = (44f / effectiveDimDp.coerceIn(18f, 160f)).coerceIn(0.42f, 1.85f)
                val leafWeight = if (snapshot.hasSmallerChild[i]) {
                    computeParentLeafWeight(i, outside, speed, homingFactor, safeDensity)
                } else {
                    1.0f
                }

                if (leafWeight <= 0.05f) {
                    likelihood = 0f
                    forceZeroBelief = true
                } else if (!outside) {
                    val parent = snapshot.parentIndex[i]
                    val needPassExit = allowPassScan && !snapshot.hasSmallerChild[i] && parent in 0 until count
                    val needRayExit = needPassExit ||
                        (downstreamGateActive && !snapshot.hasSmallerChild[i] && i != bestPredLeafIdx && speed > 95f) ||
                        checkCurveRay
                    var iExitS = 0f
                    if (needRayExit) {
                        val exitRayLen = if (needPassExit) maxRayLenPx else directRayLenPx
                        val hitS = intersectRayRect(cursorX, cursorY, rayDirX, rayDirY, exitRayLen, l, t, r, b)
                        iExitS = if (hitS >= 0f) rayExitS else 0f
                    }
                    val iExitDp = iExitS / safeDensity
                    if (needPassExit && isSameParentPassThrough(i, parent, iExitDp, passReachDp, count)) {
                        likelihood = 0f
                        forceZeroBelief = true
                    } else {
                        if (downstreamGateActive && !snapshot.hasSmallerChild[i] && i != bestPredLeafIdx && speed > 95f) {
                            predDownstreamSuppress = computeDownstreamSuppress(
                                iExitDp, iExitDp * 0.5f, bestPredLeafEntryDp, bestPredLeafCenterDp, invSigmaLonSq,
                            )
                        }
                        val insideCurveScale = computeCurveSuppress(
                            curveEffect, glanceCurve, speed, decelRel, outside = false, iExitDp, 0f,
                            if (checkCurveRay && iExitS > 0f) {
                                computeRayInteriorDepth(cursorX, cursorY, rayDirX, rayDirY, 0f, iExitS, l, t, r, b)
                            } else {
                                0f
                            },
                        )
                        candidateCurveScale[i] = insideCurveScale
                        // Veto definitively curve-glanced candidates before belief summation so they cannot pollute the denominator.
                        if (checkCurveRay && insideCurveScale <= CURVE_VETO_SCALE_THRESHOLD) {
                            likelihood = 0f
                            forceZeroBelief = true
                        } else {
                            val holdOutwardSec = if (i == escapeTargetIndex) outwardDurationSec else 0f
                            val leaveFactor = computeInsideRetention(
                                cursorX, cursorY, cx, cy, rectW, rectH,
                                dirX, dirY, speed, safeTremor, holdOutwardSec,
                            )
                            likelihood = leaveFactor * fittsWeight * leafWeight * homingFactor * insideCurveScale * predDownstreamSuppress
                        }
                    }
                } else {
                    computeRayToRect(cursorX, cursorY, rayDirX, rayDirY, lookaheadPx, l, t, r, b)
                    val fastIntersects = rayIntersects
                    val fastClosestS = rayClosestS
                    val fastExitS = rayExitS
                    val fastMissPx = rayMissPx
                    var fastInteriorDepth = -1f
                    var steadyCached = leafSteadyMissDp[i]
                    if (steadyCached == -1f && (!fastIntersects || fastSlowDot >= NOISE_GRAZE_SLOW_DOT_THRESHOLD)) {
                        computeRayToRect(steadyRefX, steadyRefY, slowDirX, slowDirY, lookaheadPx, l, t, r, b)
                        steadyCached = if (rayIntersects) -2f else rayMissPx / safeDensity
                    }
                    val steadyIntersects = steadyCached == -2f
                    val steadyMissDp = if (steadyCached >= 0f) steadyCached else 0f
                    var effIntersects = fastIntersects
                    var missDp = fastMissPx / safeDensity
                    if (fastIntersects) {
                        if (!steadyIntersects && steadyCached >= 0f && fastSlowDot >= NOISE_GRAZE_SLOW_DOT_THRESHOLD) {
                            fastInteriorDepth = computeRayInteriorDepth(
                                cursorX, cursorY, rayDirX, rayDirY, fastClosestS, fastExitS, l, t, r, b,
                            )
                            if (fastInteriorDepth < NOISE_GRAZE_DEPTH_THRESHOLD) {
                                effIntersects = false
                                missDp = steadyMissDp
                            }
                        }
                    } else if (!steadyIntersects && steadyCached >= 0f) {
                        if (i == lockedIndex && steadyMissDp <= effOffRayMaxMissDp) {
                            // Keep converging cursor progress on a stable locked target unless actively turning away.
                            missDp = if (avoidAwayBlend > 0f) maxOf(missDp, steadyMissDp) else minOf(missDp, steadyMissDp)
                        } else {
                            // Favor steady unsteered clearance on ordinary off-ray candidates; blend toward max only when turning away.
                            missDp = steadyMissDp + (maxOf(missDp, steadyMissDp) - steadyMissDp) * avoidAwayBlend
                        }
                    }
                    val parent = snapshot.parentIndex[i]
                    val needPassExit = allowPassScan && !snapshot.hasSmallerChild[i] && parent in 0 until count && fastIntersects
                    if (!effIntersects && (missDp > effOffRayMaxMissDp || approachCos < 0.25f || offRayAimFactor < 0.02f)) {
                        candidateCurveScale[i] = if (checkCurveRay) {
                            (1f - 1.15f * maxOf(curveEffect, glanceCurve)).coerceIn(0f, 1f)
                        } else {
                            1f
                        }
                        likelihood = 0f
                        if (missDp > effOffRayMaxMissDp || offRayAimFactor < 0.02f || candidateCurveScale[i] <= CURVE_VETO_SCALE_THRESHOLD) {
                            forceZeroBelief = true
                        }
                    } else {
                        val flankScale = if (!effIntersects && !steadyIntersects && steadyCached >= 0f &&
                            !snapshot.hasSmallerChild[i] && steadyMissDp <= GAP_FLANK_MAX_MISS_DP
                        ) {
                            computeBilateralFlankScale(
                                i, l, t, r, b, steadyRefX, steadyRefY, slowDirX, slowDirY,
                                -slowDirY, slowDirX, steadyMissDp, safeDensity,
                            )
                        } else {
                            1f
                        }
                        if (!effIntersects && flankScale <= 0.01f) {
                            likelihood = 0f
                            forceZeroBelief = true
                        } else {
                            val entryDp = if (fastIntersects) fastClosestS / safeDensity else 0f
                            var exitS = if (fastIntersects) fastExitS else 0f
                            val clippedExitS = exitS
                            if (needPassExit && exitS >= lookaheadPx - 1e-2f) {
                                // Use the true rectangle exit rather than the short lookahead clip when testing sibling pass-through.
                                val fullHit = intersectRayRect(cursorX, cursorY, rayDirX, rayDirY, maxRayLenPx, l, t, r, b)
                                if (fullHit >= 0f) exitS = rayExitS
                            }
                            val exitDp = exitS / safeDensity
                            if (needPassExit && isSameParentPassThrough(i, parent, exitDp, passReachDp, count)) {
                                likelihood = 0f
                                forceZeroBelief = true
                            } else {
                                val interiorDepth = if (checkCurveRay && fastIntersects) {
                                    if (fastInteriorDepth >= 0f && exitS == clippedExitS) {
                                        fastInteriorDepth
                                    } else {
                                        computeRayInteriorDepth(cursorX, cursorY, rayDirX, rayDirY, fastClosestS, exitS, l, t, r, b)
                                    }
                                } else {
                                    0f
                                }
                                val outsideCurveScale = computeCurveSuppress(
                                    curveEffect, glanceCurve, speed, decelRel, outside = true, exitDp, entryDp, interiorDepth,
                                )
                                candidateCurveScale[i] = outsideCurveScale
                                if (checkCurveRay && outsideCurveScale <= CURVE_VETO_SCALE_THRESHOLD) {
                                    likelihood = 0f
                                    forceZeroBelief = true
                                } else {
                                    val effDistSigmaDp = if (fastIntersects && i == bestPredLeafIdx && predReliability > 0.25f) {
                                        32f + 24f * predReliability * smoothRamp(predDistDp, 18f, 42f)
                                    } else {
                                        32f
                                    }
                                    val distNorm = distPx / (effDistSigmaDp * safeDensity)
                                    val distScore = exp(-distNorm * distNorm)
                                    val lateralScore = if (effIntersects) {
                                        1f
                                    } else {
                                        val margin = missDp / predSigmaLatDp
                                        exp(-margin * margin) * offRayAimFactor
                                    }
                                    val approachReduction = if (fastIntersects) {
                                        1f
                                    } else {
                                        ((distPx - fastMissPx) / distPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
                                    }
                                    val alignScore = if (fastIntersects) {
                                        smoothRamp(approachCos, 0.25f, 0.80f)
                                    } else {
                                        val cosFloor = 0.45f - 0.20f * smoothRamp(approachReduction, 0.50f, 0.80f)
                                        smoothRamp(approachCos, cosFloor, 0.88f) * smoothRamp(approachReduction, 0.45f, 0.85f)
                                    }
                                    // Never let a shallow-downgraded leaf self-suppress through nearestDirectLeafIdx.
                                    val directSuppress = if (!effIntersects &&
                                        nearestDirectLeafIdx >= 0 &&
                                        nearestDirectLeafIdx != i &&
                                        nearestDirectLeafDistPx < Float.POSITIVE_INFINITY
                                    ) {
                                        val extraTimeSec = (nearestDirectLeafDistPx - distPx) / (maxOf(20f, speed) * safeDensity)
                                        smoothRamp(extraTimeSec, 0.08f, 0.28f)
                                    } else {
                                        1f
                                    }
                                    if (fastIntersects && downstreamGateActive && !snapshot.hasSmallerChild[i] && i != bestPredLeafIdx && speed > 95f) {
                                        predDownstreamSuppress = computeDownstreamSuppress(
                                            exitDp, 0.5f * (entryDp + exitDp), bestPredLeafEntryDp, bestPredLeafCenterDp, invSigmaLonSq,
                                        )
                                    }
                                    val effSuppress = minOf(directSuppress, predDownstreamSuppress)
                                    val grazeDamp = computeOffRayGrazeDamp(
                                        snapTargets != null, effIntersects, steadyMissDp, speed, decelRel, kinWeight,
                                        l, t, r, b, steadyRefX, steadyRefY,
                                    )
                                    likelihood = distScore * lateralScore * alignScore * fittsWeight * leafWeight *
                                        effSuppress * outsideCurveScale * flankScale * grazeDamp
                                }
                            }
                        }
                    }
                }
            }

            // 仅在低速稳态微瞄叶子目标且无更优下游竞争时首帧建立置信度，防止父卡片与路过中间键抢锁
            val cur = beliefs[i]
            val allowInstantLock = !outside && !snapshot.hasSmallerChild[i] &&
                speed <= 125f && turnInstability < 0.25f && predDownstreamSuppress > 0.85f
            val next = if (forceZeroBelief) {
                0f
            } else if (allowInstantLock && likelihood > 0.35f && homingFactor > 0.5f && cur < likelihood) {
                maxOf(cur + (likelihood - cur) * alphaUp, likelihood * 0.78f)
            } else {
                val a = if (likelihood >= cur) alphaUp else alphaDown
                cur + (likelihood - cur) * a
            }
            beliefs[i] = if (next < 0.001f) 0f else next
            sumBelief += beliefs[i]
        }

        // 归一化为贝叶斯后验（加入背景先验，防止远距弱候选被放大为 1.0）
        val denom = sumBelief + TARGET_BACKGROUND_PRIOR
        var bestIdx = -1
        var bestPost = 0f
        var secondPost = 0f
        for (i in 0 until count) {
            val p = beliefs[i] / denom
            posteriors[i] = p
            if (p > bestPost) {
                secondPost = bestPost
                bestPost = p
                bestIdx = i
            } else if (p > secondPost) {
                secondPost = p
            }
        }

        // A clear, steady approach can engage sooner. Require more evidence
        // before acquiring or switching when nearby controls compete.
        val competition = smoothRamp(secondPost, 0.08f, 0.36f)
        val uncertainty = maxOf(competition, turnInstability, 1f - homingFactor)
        val crowding = if (snapTargets != null && bestIdx >= 0) {
            1f - snapTargets[bestIdx].intentOpenness(safeDensity)
        } else 0f
        val acquire = if (snapTargets == null) TARGET_LOCK_ACQUIRE_THRESHOLD else
            0.45f + 0.12f * uncertainty + 0.06f * crowding
        val release = if (snapTargets == null) TARGET_LOCK_RELEASE_THRESHOLD else
            TARGET_LOCK_RELEASE_THRESHOLD + 0.10f * uncertainty
        val switchMargin = if (snapTargets == null) TARGET_LOCK_SWITCH_MARGIN else
            0.12f + 0.08f * competition + 0.04f * crowding

        // 迟滞锁定更新
        val prevLockedIndex = lockedIndex
        if (lockedIndex >= count) {
            lockedIndex = -1
        }
        if (lockedIndex >= 0) {
            val curPost = posteriors[lockedIndex]
            if (curPost < release) {
                lockedIndex = if (bestPost >= acquire) bestIdx else -1
            } else if (bestIdx >= 0 && bestIdx != lockedIndex &&
                bestPost >= acquire &&
                bestPost >= curPost + switchMargin
            ) {
                lockedIndex = bestIdx
            }
        } else if (bestIdx >= 0 && bestPost >= acquire) {
            lockedIndex = bestIdx
        }

        if (lockedIndex < 0) {
            lockConfidence = 0f
            insideLockedTarget = false
            hasLockDir = false
            lastHomingFactor = 0f
            lastLockRetention = 0f
            if (!holdShiftDecay) {
                decayRawSteerShift(dt, RAW_STEER_DECAY_UNLOCKED_TAU_SEC)
            }
            out.setPassthrough(stepDxPx, stepDyPx)
            return
        }
        if (lockedIndex != prevLockedIndex || !hasLockDir) {
            lockDirX = rayDirX
            lockDirY = rayDirY
            hasLockDir = true
        }

        val li = lockedIndex
        lockConfidence = posteriors[li].coerceIn(0f, 1f)
        val l = snapshot.left[li]
        val t = snapshot.top[li]
        val r = snapshot.right[li]
        val b = snapshot.bottom[li]
        val cx = (l + r) * 0.5f
        val cy = (t + b) * 0.5f
        val rectW = r - l
        val rectH = b - t
        val nearX = cursorX.coerceIn(l, r)
        val nearY = cursorY.coerceIn(t, b)
        val distPx = hypot(nearX - cursorX, nearY - cursorY)
        val inside = distPx <= 0.001f
        // Reuse the exact curve/skim pass factor computed during candidate scoring (zero duplicate raycast).
        val lockCurveScale = if (checkCurveRay) candidateCurveScale[li] else 1f
        insideLockedTarget = inside
        if (inside && (li != lastInsideIdx || li != prevLockedIndex)) {
            lastInsideIdx = li
            lastInsideDirX = lockDirX
            lastInsideDirY = lockDirY
        }

        // 首次从目标内持续外推时绑定脱离门闩（即使后续锁被释放也不重置，直至离开或转向）
        if (inside && escapeTargetIndex != li) {
            val outwardDot = (cursorX - cx) * dirX + (cursorY - cy) * dirY
            if (outwardDot > 0f && speed > 55f && safeTremor < 0.35f) {
                escapeTargetIndex = li
                escapeDirX = dirX
                escapeDirY = dirY
                escapeActive = false
                escapeByTurn = false
                escapeOutsideSec = 0f
                outwardDurationSec = dt.coerceAtMost(0.5f)
            }
        }

        // 离开判断：目标外背离立即放行；目标内主动外推平滑放行
        val retention = if (inside) {
            computeInsideRetention(
                cursorX, cursorY, cx, cy, rectW, rectH,
                dirX, dirY, speed, safeTremor,
                if (li == escapeTargetIndex) outwardDurationSec else 0f,
            )
        } else {
            val toNx = nearX - cursorX
            val toNy = nearY - cursorY
            // Outside implies distPx > 0.001. Clamping to one pixel turns a
            // head-on approach into a false exit just before crossing the edge.
            val align = (dirX * toNx + dirY * toNy) / distPx
            smoothRamp(align, 0.15f, 0.70f)
        }
        val curveBrakeScale = (1f - 0.92f * curveEffect).coerceIn(0.08f, 1f)
        val curveGate = minOf(curveBrakeScale, lockCurveScale)
        val turnBrakeScale = computeImmediateTurnBrakeScale(dirX, dirY, speed, safeTremor)
        val effectiveRetention = (retention * curveGate * turnBrakeScale).coerceIn(0f, 1f)
        lastHomingFactor = homingFactor
        lastLockRetention = effectiveRetention
        // If a reliable projected endpoint is already beyond the far side,
        // this is likely a pass through the target. Ignore unreliable forecasts.
        val farEdgeDp = ((cx - cursorX) * dirX + (cy - cursorY) * dirY +
            0.5f * (rectW * abs(dirX) + rectH * abs(dirY))) / safeDensity
        val overshoot = predReliability * smoothRamp(predDistDp - farEdgeDp, 2f, 24f)
        val stability = (1f - turnInstability) * (1f - overshoot) * (1f - 0.75f * competition)
        out.updateSnapResponse(
            snapTargets?.get(li), baseRadiusDp, safeDensity, lockConfidence, homingFactor, effectiveRetention,
            stability, speed,
        )

        val prox = if (inside) 1f else (1f - distPx / (32f * safeDensity)).coerceIn(0f, 1f)
        val effectiveDimDp = hypot(rectW * dirX, rectH * dirY) / safeDensity
        val fittsGainFactor = (44f / effectiveDimDp.coerceIn(22f, 160f)).coerceIn(0.35f, 1.25f)
        val assist = (lockConfidence * homingFactor * prox * effectiveRetention * fittsGainFactor).coerceIn(0f, 1f)

        // 目标外按距目标与预测剩余距离减轻纵向阻力，避免过早耗掉位移；目标内保持完整运动空间扩大
        val distDp = distPx / safeDensity
        val gain = if (inside) {
            (1f - 0.58f * assist).coerceIn(0.38f, 1f)
        } else {
            val nearGate = 1f - smoothRamp(distDp, OUTSIDE_BRAKE_MIN_DIST_DP, OUTSIDE_BRAKE_MAX_DIST_DP)
            val predOvershoot = maxOf(0f, predDistDp - distDp)
            val predGate = 1f - smoothRamp(predOvershoot, 20f, 48f) * predReliability
            val outsideBrakeScale = (nearGate * predGate).coerceIn(0f, 1f)
            (1f - outsideBrake * assist * outsideBrakeScale * out.brakeWeight).coerceIn(0.80f, 1f)
        }

        // 目标外纯正交有界纠偏：保留微偏纠偏能力，由前向投影吸收总步长约束，零额外前推、零反向拉扯
        var latSteer = 0f
        val steadyMissDp = leafSteadyMissDp[li]
        val targetSnap = snapTargets?.get(li)
        val clearSteer = if (targetSnap != null && out.radiusDp > 0f && baseRadiusDp > 0f &&
            steadyMissDp in 0f..OFF_RAY_MAX_MISS_DP && offRayAimFactor > 0.05f
        ) {
            smoothRamp(lockConfidence, acquire, 0.72f) * homingFactor * retention * stability * offRayAimFactor
        } else {
            0f
        }
        val steerRadiusDp = computeOffRaySteerRadiusDp(
            targetSnap, baseRadiusDp, out.radiusDp, steadyMissDp, clearSteer, steerScale, safeDensity,
        )
        if (!inside && steerScale > 0f && distDp <= steerRadiusDp &&
            lockConfidence >= acquire &&
            homingFactor > 0.08f && speed < 260f
        ) {
            val latProx = (1f - distPx / (42f * safeDensity)).coerceIn(0f, 1f)
            val stableAim = 1f - turnInstability
            val latAssist = (
                lockConfidence * homingFactor * latProx * retention * fittsGainFactor *
                    stableAim * curveGate * turnBrakeScale
                ).coerceIn(0f, 1f)
            if (latAssist > 0.05f) {
                val insetX = minOf(rectW * 0.25f, 8f * safeDensity)
                val insetY = minOf(rectH * 0.25f, 8f * safeDensity)
                computeRayToRect(
                    cursorX, cursorY, slowDirX, slowDirY, lookaheadPx,
                    l + insetX, t + insetY, r - insetX, b - insetY,
                )
                if (!rayIntersects) {
                    val predX = cursorX + slowDirX * rayClosestS
                    val predY = cursorY + slowDirY * rayClosestS
                    val safeX = predX.coerceIn(l + insetX, r - insetX)
                    val safeY = predY.coerceIn(t + insetY, b - insetY)
                    val perpX = -dirY
                    val perpY = dirX
                    val latErr = (safeX - predX) * perpX + (safeY - predY) * perpY
                    val guidanceScale = computeVrrEmaAlpha(dt, 0.10f) * latAssist *
                        (1f - smoothRamp(speed, 130f, 260f)) * offRayAimFactor
                    val rawLatSteer = latErr * steerScale * guidanceScale * out.pullWeight
                    val steerCap = if (steadyMissDp in 0f..OFF_RAY_MAX_MISS_DP) {
                        0.32f + 0.10f * smoothRamp(clearSteer, 0.20f, 0.55f)
                    } else {
                        0.32f
                    }
                    val maxSteer = minOf(stepMag * steerCap, abs(latErr))
                    latSteer = rawLatSteer.coerceIn(-maxSteer, maxSteer)
                    if (latSteer != 0f && steerRadiusDp > out.radiusDp) out.widenRadiusDp(steerRadiusDp)
                }
            }
        }
        val adjDx: Float
        val adjDy: Float
        val appliedGain: Float
        if (latSteer == 0f) {
            adjDx = stepDxPx * gain
            adjDy = stepDyPx * gain
            appliedGain = gain
            // Keep rawSteerShift intact while locked outside (including the [0.24, 0.48) hysteresis band)
            // so outward drift release never loses its unsteered reference.
            if (inside) {
                decayRawSteerShift(dt, RAW_STEER_DECAY_IDLE_TAU_SEC)
            }
        } else {
            val latRatio = latSteer / stepMag
            val availGain = sqrt(maxOf(0f, 1f - latRatio * latRatio))
            appliedGain = minOf(gain, availGain)
            val fwd = stepMag * appliedGain
            adjDx = dirX * fwd + (-dirY) * latSteer
            adjDy = dirY * fwd + dirX * latSteer
            rawSteerShiftDpX += (-dirY) * (latSteer / safeDensity)
            rawSteerShiftDpY += dirX * (latSteer / safeDensity)
            val shiftMag = hypot(rawSteerShiftDpX, rawSteerShiftDpY)
            if (shiftMag > RAW_STEER_SHIFT_MAX_DP) {
                val scale = RAW_STEER_SHIFT_MAX_DP / shiftMag
                rawSteerShiftDpX *= scale
                rawSteerShiftDpY *= scale
            }
            val pushSign = if (latSteer > 0f) 1f else -1f
            val pushX = (-slowDirY) * pushSign
            val pushY = slowDirX * pushSign
            // Latch the pushed target and steady lateral axis on substantive steering; only update on target switch or axis flip.
            if (li != steerTargetIdx ||
                (steerAxisX == 0f && steerAxisY == 0f) ||
                pushX * steerAxisX + pushY * steerAxisY < -0.5f
            ) {
                steerTargetIdx = li
                steerAxisX = pushX
                steerAxisY = pushY
                steerOpposeSec = 0f
                steerVetoActive = false
                steerVetoHoldSec = 0f
            }
        }

        out.dx = adjDx
        out.dy = adjDy
        out.lockedIndex = li
        out.confidence = lockConfidence
        out.insideLocked = inside
        out.gainApplied = appliedGain
        out.assistance = assist
    }

    private fun checkSharpTurn(
        dirX: Float,
        dirY: Float,
        speed: Float,
        safeTremor: Float,
        safeDensity: Float,
        snapshot: TargetRectSnapshot,
        cursorX: Float,
        cursorY: Float,
        hadPrevCursor: Boolean,
        prevX: Float,
        prevY: Float,
    ): Boolean {
        if (!hasPrevDir || speed < 20f || safeTremor >= 0.35f) return false
        val dirDotSlow = dirX * slowDirX + dirY * slowDirY
        val sharpThreshold = if (speed >= LOCK_TURN_MIN_SPEED_DP && safeTremor < 0.30f) {
            MODERATE_SHARP_TURN_DOT
        } else {
            SHARP_TURN_DOT_THRESHOLD
        }
        if (dirDotSlow >= sharpThreshold) return false
        val prevLocked = lockedIndex
        val canTurnEscape = speed >= LOCK_TURN_MIN_SPEED_DP && safeTremor < 0.30f
        val inEscapeRect = escapeTargetIndex in 0 until snapshot.count &&
            snapshot.containsPoint(escapeTargetIndex, cursorX, cursorY)
        val nearOutsideEscape = !inEscapeRect && escapeOutsideSec > 0f &&
            escapeTargetIndex in 0 until snapshot.count
        // Keep and redirect an active turn-escape latch during multi-frame turns (e.g. 45 -> 90 deg)
        // when still inside the escaped target (or within its bounded outside grace) along the escape sector.
        val keepingTurnEscape = prevLocked < 0 && escapeByTurn &&
            (inEscapeRect || nearOutsideEscape) &&
            (dirX * escapeDirX + dirY * escapeDirY) >= 0.35f
        val latchTarget = when {
            prevLocked >= 0 -> prevLocked
            keepingTurnEscape -> escapeTargetIndex
            lastInsideIdx >= 0 -> lastInsideIdx
            canTurnEscape && hadPrevCursor -> findTurnEscapeLeaf(cursorX, cursorY, prevX, prevY, dirX, dirY, snapshot)
            else -> -1
        }
        val inTargetNow = latchTarget in 0 until snapshot.count &&
            snapshot.containsPoint(latchTarget, cursorX, cursorY)
        val keepOutsideGrace = !inTargetNow && keepingTurnEscape && nearOutsideEscape
        val allowOutsideLatch = !inTargetNow && !keepOutsideGrace && prevLocked >= 0 && canTurnEscape &&
            canLatchOutsideEscape(prevLocked, cursorX, cursorY, dirX, dirY, safeDensity, snapshot)
        clearActiveLock()
        clearLastInside()
        if (inTargetNow) {
            latchTurnEscape(latchTarget, dirX, dirY)
        } else if (keepOutsideGrace) {
            latchTurnEscape(escapeTargetIndex, dirX, dirY, escapeOutsideSec)
        } else if (allowOutsideLatch) {
            latchTurnEscape(prevLocked, dirX, dirY, TURN_ESCAPE_OUTSIDE_MAX_SEC)
        } else {
            clearEscapeLatch()
        }
        resetKinematics()
        fastSpeedDp = speed
        slowSpeedDp = speed
        hasPrevSpeed = true
        fastDirX = dirX
        fastDirY = dirY
        slowDirX = dirX
        slowDirY = dirY
        longDirX = dirX
        longDirY = dirY
        hasPrevDir = true
        prevCursorX = cursorX
        prevCursorY = cursorY
        hasPrevCursor = true
        return prevLocked >= 0 || inTargetNow || keepOutsideGrace
    }

    private fun tryLatchTurnEscape(
        dirX: Float,
        dirY: Float,
        rayDirX: Float,
        rayDirY: Float,
        speed: Float,
        safeTremor: Float,
        safeDensity: Float,
        snapshot: TargetRectSnapshot,
        cursorX: Float,
        cursorY: Float,
        hadPrevCursor: Boolean,
        prevX: Float,
        prevY: Float,
    ): Boolean {
        if (speed < LOCK_TURN_MIN_SPEED_DP || safeTremor >= 0.30f) return false
        if (lockedIndex >= 0 && hasLockDir) {
            val fastDotLock = rayDirX * lockDirX + rayDirY * lockDirY
            val rawDotLock = dirX * lockDirX + dirY * lockDirY
            val dotSlow = if (hasPrevDir) dirX * slowDirX + dirY * slowDirY else 1f
            val turned = rawDotLock < LOCK_TURN_ESCAPE_DOT ||
                (fastDotLock < LOCK_TURN_ESCAPE_DOT && rawDotLock < 0.85f) ||
                dotSlow < LOCK_TURN_ESCAPE_DOT
            if (!turned) return false
            val prevLocked = lockedIndex
            val inPrevNow = prevLocked in 0 until snapshot.count &&
                snapshot.containsPoint(prevLocked, cursorX, cursorY)
            clearActiveLock()
            clearLastInside()
            if (inPrevNow) {
                latchTurnEscape(prevLocked, dirX, dirY)
            } else if (canLatchOutsideEscape(prevLocked, cursorX, cursorY, dirX, dirY, safeDensity, snapshot)) {
                latchTurnEscape(prevLocked, dirX, dirY, TURN_ESCAPE_OUTSIDE_MAX_SEC)
            } else {
                clearEscapeLatch()
            }
            return true
        }
        // Catch active turns immediately after a transient lock drop (curve veto or brief high-speed frame).
        if (lastInsideIdx in 0 until snapshot.count && snapshot.containsPoint(lastInsideIdx, cursorX, cursorY)) {
            val rawDotPrev = dirX * lastInsideDirX + dirY * lastInsideDirY
            if (rawDotPrev < LOCK_TURN_ESCAPE_DOT) {
                val targetIdx = lastInsideIdx
                clearLastInside()
                latchTurnEscape(targetIdx, dirX, dirY)
                return true
            }
        }
        if (hasPrevDir && hadPrevCursor && (dirX * slowDirX + dirY * slowDirY) < LOCK_TURN_ESCAPE_DOT) {
            val leafIdx = findTurnEscapeLeaf(cursorX, cursorY, prevX, prevY, dirX, dirY, snapshot)
            if (leafIdx >= 0) {
                latchTurnEscape(leafIdx, dirX, dirY)
                return true
            }
        }
        return false
    }

    private fun updateEscapeLatch(
        cursorX: Float,
        cursorY: Float,
        dirX: Float,
        dirY: Float,
        speed: Float,
        safeTremor: Float,
        dt: Float,
        snapshot: TargetRectSnapshot,
        count: Int,
    ) {
        if (escapeTargetIndex !in 0 until count) return
        val ecx = (snapshot.left[escapeTargetIndex] + snapshot.right[escapeTargetIndex]) * 0.5f
        val ecy = (snapshot.top[escapeTargetIndex] + snapshot.bottom[escapeTargetIndex]) * 0.5f
        val outwardDot = (cursorX - ecx) * dirX + (cursorY - ecy) * dirY
        val alignEscape = dirX * escapeDirX + dirY * escapeDirY
        if (escapeByTurn) {
            if (alignEscape < 0.35f || speed <= TURN_ESCAPE_MIN_SPEED_DP || safeTremor >= 0.35f) clearEscapeLatch()
        } else if (outwardDot <= 0f || alignEscape < 0.25f || safeTremor >= 0.35f) {
            clearEscapeLatch()
        } else if (!escapeActive) {
            if (speed > 55f) {
                outwardDurationSec = (outwardDurationSec + dt).coerceAtMost(0.5f)
                if (outwardDurationSec >= 0.24f) escapeActive = true
            } else {
                outwardDurationSec = (outwardDurationSec - dt * 2f).coerceAtLeast(0f)
            }
        }
    }

    private fun computeRayInteriorDepth(
        cursorX: Float,
        cursorY: Float,
        rayDirX: Float,
        rayDirY: Float,
        entryS: Float,
        exitS: Float,
        l: Float,
        t: Float,
        r: Float,
        b: Float,
    ): Float {
        val midS = 0.5f * (entryS + exitS)
        val midX = cursorX + rayDirX * midS
        val midY = cursorY + rayDirY * midS
        val edgeMarginPx = minOf(minOf(midX - l, r - midX), minOf(midY - t, b - midY)).coerceAtLeast(0f)
        val halfMinDimPx = (0.5f * minOf(r - l, b - t)).coerceAtLeast(1f)
        return (edgeMarginPx / halfMinDimPx).coerceIn(0f, 1f)
    }

    private fun updateSteerOpposition(
        cursorX: Float,
        cursorY: Float,
        fastDirX: Float,
        fastDirY: Float,
        slowDirX: Float,
        slowDirY: Float,
        rawDirX: Float,
        rawDirY: Float,
        dt: Float,
        snapshot: TargetRectSnapshot,
        count: Int,
    ): Boolean {
        val ti = steerTargetIdx
        if (ti < 0) return false
        val shiftSq = rawSteerShiftDpX * rawSteerShiftDpX + rawSteerShiftDpY * rawSteerShiftDpY
        if (ti >= count || shiftSq < STEER_OPPOSE_MIN_SHIFT_DP * STEER_OPPOSE_MIN_SHIFT_DP ||
            snapshot.containsPoint(ti, cursorX, cursorY)
        ) {
            clearSteerVeto()
            return false
        }
        val fastDotA = fastDirX * steerAxisX + fastDirY * steerAxisY
        val slowDotA = slowDirX * steerAxisX + slowDirY * steerAxisY
        val rawDotA = rawDirX * steerAxisX + rawDirY * steerAxisY
        if (fastDotA > 0.06f && slowDotA > 0.02f) {
            steerVetoActive = false
            steerVetoHoldSec = 0f
            steerOpposeSec = 0f
            return false
        }
        val opposing = fastDotA < STEER_OPPOSE_FAST_DOT && slowDotA < STEER_OPPOSE_SLOW_DOT
        // Keep reference alive across a brief unlock when raw and fast directions already oppose the push.
        val rawOpposing = opposing || (lockedIndex < 0 && rawDotA < STEER_OPPOSE_FAST_DOT && fastDotA < STEER_OPPOSE_FAST_DOT)
        if (steerVetoActive) {
            if (rawOpposing) {
                steerVetoHoldSec = STEER_VETO_HOLD_SEC
            } else {
                steerVetoHoldSec = (steerVetoHoldSec - dt).coerceAtLeast(0f)
                if (steerVetoHoldSec <= 0f) {
                    steerVetoActive = false
                    steerOpposeSec = 0f
                    return false
                }
            }
            return rawOpposing
        }
        val steadyOutward = leafSteadyMissDp[ti] >= 0f
        if (opposing && steadyOutward) {
            steerOpposeSec += dt
            if (steerOpposeSec >= STEER_OPPOSE_CONFIRM_SEC) {
                steerVetoActive = true
                steerVetoHoldSec = STEER_VETO_HOLD_SEC
                steerOpposeSec = 0f
            }
        } else {
            steerOpposeSec = (steerOpposeSec - dt * 2f).coerceAtLeast(0f)
        }
        return rawOpposing && steadyOutward
    }

    private fun computeBilateralFlankScale(
        idx: Int,
        l: Float,
        t: Float,
        r: Float,
        b: Float,
        steadyRefX: Float,
        steadyRefY: Float,
        slowDirX: Float,
        slowDirY: Float,
        sPerpX: Float,
        sPerpY: Float,
        steadyMissDp: Float,
        safeDensity: Float,
    ): Float {
        val side = ((l + r) * 0.5f - steadyRefX) * sPerpX + ((t + b) * 0.5f - steadyRefY) * sPerpY
        val oppIdx = if (side >= 0f) flankNegIdx else flankPosIdx
        if (oppIdx < 0 || oppIdx == idx) return 1f
        val oppMissDp = if (side >= 0f) flankNegMissDp else flankPosMissDp
        if (oppMissDp > GAP_FLANK_MAX_MISS_DP) return 1f
        val oppSMin = if (side >= 0f) flankNegSMin else flankPosSMin
        val oppSMax = if (side >= 0f) flankNegSMax else flankPosSMax
        val dxMin = (if (slowDirX >= 0f) l else r) - steadyRefX
        val dxMax = (if (slowDirX >= 0f) r else l) - steadyRefX
        val dyMin = (if (slowDirY >= 0f) t else b) - steadyRefY
        val dyMax = (if (slowDirY >= 0f) b else t) - steadyRefY
        val sMin = dxMin * slowDirX + dyMin * slowDirY
        val sMax = dxMax * slowDirX + dyMax * slowDirY
        val lonSlackPx = GAP_FLANK_LON_SLACK_DP * safeDensity
        if (minOf(sMax, oppSMax) + lonSlackPx < maxOf(sMin, oppSMin)) return 1f
        // Symmetric attenuation across both flanking sides prevents either side from monopolizing the posterior
        // on a centered noisy gap pass while preserving clearly biased slight-miss aims (e.g., 2.5dp vs 5.5dp).
        return smoothRamp(abs(oppMissDp - steadyMissDp), GAP_AMBIGUITY_DIFF_LOW_DP, GAP_AMBIGUITY_DIFF_HIGH_DP)
    }

    private fun runSubtreePrePass(
        cursorX: Float,
        cursorY: Float,
        steadyRefX: Float,
        steadyRefY: Float,
        dirX: Float,
        dirY: Float,
        rayDirX: Float,
        rayDirY: Float,
        slowDirX: Float,
        slowDirY: Float,
        speed: Float,
        safeDensity: Float,
        lookaheadPx: Float,
        directRayLenPx: Float,
        maxRayLenPx: Float,
        passReachDp: Float,
        allowPassScan: Boolean,
        invSigmaLonSq: Float,
        snapshot: TargetRectSnapshot,
        count: Int,
    ) {
        // Single ascending-area O(n) pre-pass: since parentIndex[i] > i, merging child -> parent
        // propagates subtree distance, forward-child yield, and farthest reachable child to all ancestors.
        childNearestDistSq.fill(Float.POSITIVE_INFINITY, 0, count)
        parentYieldUrgency.fill(0f, 0, count)
        parentFarChildIdx.fill(-1, 0, count)
        parentFarChildEntryDp.fill(-1f, 0, count)
        leafSteadyMissDp.fill(-1f, 0, count)
        nearestDirectLeafDistPx = Float.POSITIVE_INFINITY
        nearestDirectLeafIdx = -1
        bestPredLeafIdx = -1
        bestPredLeafScore = 0f
        bestPredLeafEntryDp = 0f
        bestPredLeafCenterDp = 0f
        flankPosMissDp = Float.POSITIVE_INFINITY
        flankPosSMin = 0f
        flankPosSMax = 0f
        flankPosIdx = -1
        flankNegMissDp = Float.POSITIVE_INFINITY
        flankNegSMin = 0f
        flankNegSMax = 0f
        flankNegIdx = -1
        val sPerpX = -slowDirY
        val sPerpY = slowDirX
        val lookaheadSq = lookaheadPx * lookaheadPx
        val directRayLenSq = directRayLenPx * directRayLenPx
        val maxRayLenSq = maxRayLenPx * maxRayLenPx

        for (i in 0 until count) {
            val parent = snapshot.parentIndex[i]
            if (snapshot.hasSmallerChild[i]) {
                if (parent in 0 until count) {
                    if (childNearestDistSq[i] < childNearestDistSq[parent]) {
                        childNearestDistSq[parent] = childNearestDistSq[i]
                    }
                    if (parentYieldUrgency[i] > parentYieldUrgency[parent]) {
                        parentYieldUrgency[parent] = parentYieldUrgency[i]
                    }
                    if (parentFarChildEntryDp[i] > parentFarChildEntryDp[parent]) {
                        parentFarChildEntryDp[parent] = parentFarChildEntryDp[i]
                        parentFarChildIdx[parent] = parentFarChildIdx[i]
                    }
                }
                continue
            }
            val l = snapshot.left[i]
            val t = snapshot.top[i]
            val r = snapshot.right[i]
            val b = snapshot.bottom[i]
            val nearX = cursorX.coerceIn(l, r)
            val nearY = cursorY.coerceIn(t, b)
            val toNx = nearX - cursorX
            val toNy = nearY - cursorY
            val distSq = toNx * toNx + toNy * toNy
            val hasParent = parent in 0 until count
            // Cast once per leaf: nested leaves use full maxRayLenPx so chord penetration is never clipped
            // by directRayLenPx, while short-range scoring clips entry/exit to directRayLenPx.
            val rayLimitPx = if (hasParent) maxRayLenPx else directRayLenPx
            val rayLimitSq = if (hasParent) maxRayLenSq else directRayLenSq
            val fullHitS = if (distSq <= rayLimitSq) {
                intersectRayRect(cursorX, cursorY, rayDirX, rayDirY, rayLimitPx, l, t, r, b)
            } else {
                -1f
            }
            val fullExitS = if (fullHitS >= 0f) rayExitS else -1f
            val hitDirect = fullHitS >= 0f && fullHitS <= directRayLenPx
            if (distSq <= 1e-6f) {
                nearestDirectLeafDistPx = 0f
                nearestDirectLeafIdx = i
            } else if (hitDirect && fullHitS < nearestDirectLeafDistPx) {
                nearestDirectLeafDistPx = fullHitS
                nearestDirectLeafIdx = i
            }
            if (hitDirect) {
                val entryDp = fullHitS / safeDensity
                val exitDp = minOf(fullExitS, directRayLenPx) / safeDensity
                val centerDp = 0.5f * (entryDp + exitDp)
                val errDp = predDistDp - centerDp
                val score = exp(-errDp * errDp * invSigmaLonSq)
                if (score > bestPredLeafScore) {
                    bestPredLeafScore = score
                    bestPredLeafIdx = i
                    bestPredLeafEntryDp = entryDp
                    bestPredLeafCenterDp = centerDp
                }
            }
            val steadyToNx = steadyRefX.coerceIn(l, r) - steadyRefX
            val steadyToNy = steadyRefY.coerceIn(t, b) - steadyRefY
            val steadyDistSq = steadyToNx * steadyToNx + steadyToNy * steadyToNy
            if (steadyDistSq <= 1e-6f) {
                leafSteadyMissDp[i] = -2f
            } else if (steadyDistSq <= lookaheadSq) {
                computeRayToRect(steadyRefX, steadyRefY, slowDirX, slowDirY, lookaheadPx, l, t, r, b)
                if (rayIntersects) {
                    leafSteadyMissDp[i] = -2f
                } else {
                    val sMissDp = rayMissPx / safeDensity
                    leafSteadyMissDp[i] = sMissDp
                    if (sMissDp <= GAP_FLANK_MAX_MISS_DP) {
                        val dxMin = (if (slowDirX >= 0f) l else r) - steadyRefX
                        val dxMax = (if (slowDirX >= 0f) r else l) - steadyRefX
                        val dyMin = (if (slowDirY >= 0f) t else b) - steadyRefY
                        val dyMax = (if (slowDirY >= 0f) b else t) - steadyRefY
                        val sMin = dxMin * slowDirX + dyMin * slowDirY
                        val sMax = dxMax * slowDirX + dyMax * slowDirY
                        if (sMax > 0f && sMin <= lookaheadPx) {
                            val side = ((l + r) * 0.5f - steadyRefX) * sPerpX + ((t + b) * 0.5f - steadyRefY) * sPerpY
                            if (side >= 0f) {
                                if (sMissDp < flankPosMissDp || (sMissDp == flankPosMissDp && sMin < flankPosSMin)) {
                                    flankPosMissDp = sMissDp
                                    flankPosSMin = sMin
                                    flankPosSMax = sMax
                                    flankPosIdx = i
                                }
                            } else if (sMissDp < flankNegMissDp || (sMissDp == flankNegMissDp && sMin < flankNegSMin)) {
                                flankNegMissDp = sMissDp
                                flankNegSMin = sMin
                                flankNegSMax = sMax
                                flankNegIdx = i
                            }
                        }
                    }
                }
            }
            if (!hasParent) continue
            if (distSq < childNearestDistSq[parent]) {
                childNearestDistSq[parent] = distSq
            }
            val distPx = if (distSq > 1e-6f && distSq <= maxRayLenSq) sqrt(distSq) else -1f
            if (allowPassScan && fullHitS > 0f && distPx > 0f) {
                val chordDp = (fullExitS - fullHitS) / safeDensity
                val rawCos = (dirX * toNx + dirY * toNy) / distPx
                val passEntryDp = fullHitS / safeDensity
                // Require meaningful unclipped chord penetration so grazing only a distant corner cannot suppress a near sibling.
                if (chordDp >= PASS_MIN_CHILD_CHORD_DP &&
                    rawCos >= PASS_MIN_APPROACH_COS &&
                    passEntryDp <= passReachDp + PASS_FRONT_MARGIN_DP &&
                    passEntryDp > parentFarChildEntryDp[parent]
                ) {
                    parentFarChildEntryDp[parent] = passEntryDp
                    parentFarChildIdx[parent] = i
                }
            }
            val urgency = if (distSq <= 1e-6f) {
                // Always keep enclosing parents yielded while inside a child (including during child escape).
                1f
            } else if (distPx > 0f) {
                if (fullHitS >= 0f) {
                    computeForwardChildUrgency(fullHitS / safeDensity, 0f, 1f, speed)
                } else {
                    val approachCos = minOf(
                        (dirX * toNx + dirY * toNy) / distPx,
                        (rayDirX * toNx + rayDirY * toNy) / distPx,
                    )
                    if (approachCos >= CHILD_MIN_APPROACH_COS) {
                        computeRayToRect(cursorX, cursorY, rayDirX, rayDirY, maxRayLenPx, l, t, r, b)
                        val missDp = rayMissPx / safeDensity
                        if (missDp <= CHILD_CORRIDOR_HIGH_DP) {
                            computeForwardChildUrgency(distPx / safeDensity, missDp, approachCos, speed)
                        } else {
                            0f
                        }
                    } else {
                        0f
                    }
                }
            } else {
                0f
            }
            if (urgency > parentYieldUrgency[parent]) {
                parentYieldUrgency[parent] = urgency
            }
        }
    }

    private fun computePassReachDp(speed: Float, decelDpPerSec2: Float, kinWeight: Float): Float {
        val cruiseReach = (speed * PRED_PASS_HORIZON_SEC).coerceAtMost(MAX_RAY_REACH_DP)
        if (kinWeight <= 0.01f) return cruiseReach
        val wideDecelDpPerSec2 = (-smoothedWideAccelDpPerSec2).coerceAtLeast(0f)
        val effDecel = maxOf(decelDpPerSec2, wideDecelDpPerSec2 * kinWeight)
        // Use v*(v - v_term)/a to match gradually tapering deceleration while keeping hard stops short.
        val kinReach = if (effDecel > 40f && speed > PRED_TERMINAL_SPEED_DP) {
            (speed * (speed - PRED_TERMINAL_SPEED_DP) / effDecel).coerceIn(0f, MAX_RAY_REACH_DP)
        } else {
            cruiseReach
        }
        return (kinReach * kinWeight + cruiseReach * (1f - kinWeight)).coerceIn(0f, MAX_RAY_REACH_DP)
    }

    private fun isSameParentPassThrough(
        idx: Int,
        parent: Int,
        iExitDp: Float,
        passReachDp: Float,
        count: Int,
    ): Boolean {
        if (parent !in 0 until count) return false
        val downstreamIdx = parentFarChildIdx[parent]
        val downstreamEntryDp = parentFarChildEntryDp[parent]
        return downstreamIdx >= 0 &&
            downstreamIdx != idx &&
            downstreamEntryDp > iExitDp - 1f &&
            passReachDp >= downstreamEntryDp - PASS_FRONT_MARGIN_DP &&
            passReachDp > iExitDp + PASS_EXIT_OVERSHOOT_DP
    }

    private fun computeCurveSuppress(
        curveEffect: Float,
        glanceCurve: Float,
        speed: Float,
        decelRel: Float,
        outside: Boolean,
        rayExitDp: Float,
        rayEntryDp: Float,
        interiorDepth: Float,
    ): Float {
        if (curveEffect <= 0.001f && glanceCurve <= 0.001f) return 1f
        val base = if (outside) {
            (1f - 1.15f * curveEffect).coerceIn(0f, 1f)
        } else {
            (1f - 1.05f * curveEffect).coerceIn(0f, 1f)
        }
        val chordDp = maxOf(0f, rayExitDp - rayEntryDp)
        val exitTimeSec = chordDp / maxOf(20f, speed)
        val interiorAim = smoothRamp(interiorDepth, EDGE_GLANCE_DEPTH_LOW, EDGE_GLANCE_DEPTH_HIGH)
        // Gate shallow edge-skim rejection by glanceCurve (lower speed floor than full curve braking)
        // so low-speed curving corner grazes release cleanly without weakening straight/terminal landings.
        val glanceScale = 1f - smoothRamp(glanceCurve, 0.15f, 0.45f) *
            (1f - smoothRamp(exitTimeSec, GLANCE_EXIT_TIME_LOW_SEC, GLANCE_EXIT_TIME_HIGH_SEC) * interiorAim)
        val combined = (base * glanceScale).coerceIn(0f, 1f)
        if (outside || decelRel <= 0.15f) return combined
        // Preserve terminal braking when decelerating cleanly into a target's interior near the end of a curve.
        val terminalDeep = smoothRamp(interiorDepth, 0.28f, 0.48f) *
            smoothRamp(exitTimeSec, 0.08f, 0.14f) *
            (1f - smoothRamp(speed, 62f, 76f))
        return (combined + (1f - combined) * terminalDeep).coerceIn(0f, 1f)
    }

    private fun computeImmediateTurnBrakeScale(
        dirX: Float,
        dirY: Float,
        speed: Float,
        safeTremor: Float,
    ): Float {
        if (speed < LOCK_TURN_MIN_SPEED_DP || safeTremor >= 0.30f) return 1f
        val dotSlow = dirX * slowDirX + dirY * slowDirY
        val stableDot = if (hasLockDir) minOf(dotSlow, dirX * lockDirX + dirY * lockDirY) else dotSlow
        return smoothRamp(stableDot, DIR_DIVERGE_DOT_LOW, DIR_DIVERGE_DOT_HIGH)
    }

    private fun updateSpeedEnvelope(speed: Float, dt: Float) {
        // Smooth speed into fast/slow envelopes before differentiating so small alternating speed noise
        // cannot saturate per-frame acceleration clamps and cancel out sustained deceleration.
        if (hasPrevSpeed) {
            fastSpeedDp += (speed - fastSpeedDp) * computeVrrEmaAlpha(dt, 0.010f)
            slowSpeedDp += (speed - slowSpeedDp) * computeVrrEmaAlpha(dt, 0.028f)
            val rawInstAccel = (fastSpeedDp - slowSpeedDp) / 0.018f
            val instAccel = rawInstAccel.coerceIn(-340f, 340f)
            smoothedAccelDpPerSec2 += (instAccel - smoothedAccelDpPerSec2) * computeVrrEmaAlpha(dt, 0.045f)
            // Symmetrically clamp and filter signed acceleration so zero-mean speed noise cannot rectify into fake deceleration.
            val wideInstAccel = rawInstAccel.coerceIn(-PRED_DECEL_CLAMP_DP_PER_SEC2, PRED_DECEL_CLAMP_DP_PER_SEC2)
            smoothedWideAccelDpPerSec2 += (wideInstAccel - smoothedWideAccelDpPerSec2) * computeVrrEmaAlpha(dt, PRED_DECEL_TAU_SEC)
        } else {
            fastSpeedDp = speed
            slowSpeedDp = speed
            smoothedAccelDpPerSec2 = 0f
            smoothedWideAccelDpPerSec2 = 0f
            hasPrevSpeed = true
        }
    }

    private fun computeForwardChildUrgency(
        entryDp: Float,
        missDp: Float,
        approachCos: Float,
        speed: Float,
    ): Float {
        val corridor = 1f - smoothRamp(missDp, CHILD_CORRIDOR_LOW_DP, CHILD_CORRIDOR_HIGH_DP)
        if (corridor <= 0.01f) return 0f
        val align = smoothRamp(approachCos, CHILD_MIN_APPROACH_COS, 0.85f)
        val nearChild = 1f - smoothRamp(entryDp, CHILD_MOTION_NEAR_LOW_DP, CHILD_MOTION_NEAR_HIGH_DP)
        val briskSpeed = smoothRamp(speed, CHILD_MOTION_SPEED_LOW_DP, CHILD_MOTION_SPEED_HIGH_DP)
        val timeReach = 1f - smoothRamp(entryDp / maxOf(20f, speed), CHILD_TIME_REACH_LOW_SEC, CHILD_TIME_REACH_HIGH_SEC)
        return (corridor * align * maxOf(nearChild, briskSpeed * timeReach)).coerceIn(0f, 1f)
    }

    private fun computeParentLeafWeight(
        idx: Int,
        outside: Boolean,
        speed: Float,
        homingFactor: Float,
        safeDensity: Float,
    ): Float {
        val childYield = parentYieldUrgency[idx]
        if (outside) return PARENT_BASE_LEAF_WEIGHT * (1f - childYield)
        val nearestChildDistSq = childNearestDistSq[idx]
        val nearestChildDistDp = if (nearestChildDistSq.isFinite()) {
            sqrt(nearestChildDistSq) / safeDensity
        } else {
            Float.POSITIVE_INFINITY
        }
        val relaxGate = smoothRamp(nearestChildDistDp, 18f, 36f) *
            (1f - smoothRamp(speed, 70f, 110f)) *
            homingFactor *
            (1f - childYield)
        val baseWeight = PARENT_BASE_LEAF_WEIGHT + (PARENT_RELAXED_LEAF_WEIGHT - PARENT_BASE_LEAF_WEIGHT) * relaxGate
        return baseWeight * (1f - childYield)
    }

    private var blendDirX = 0f
    private var blendDirY = 0f

    private fun blendNormalizedDir(curX: Float, curY: Float, targetX: Float, targetY: Float, alpha: Float) {
        val bx = curX + (targetX - curX) * alpha
        val by = curY + (targetY - curY) * alpha
        val mag = hypot(bx, by)
        if (mag > 1e-4f) {
            blendDirX = bx / mag
            blendDirY = by / mag
        } else {
            blendDirX = targetX
            blendDirY = targetY
        }
    }

    private fun updateHeadingState(dirX: Float, dirY: Float, speed: Float, dt: Float): Float {
        if (!hasPrevDir) {
            fastDirX = dirX
            fastDirY = dirY
            slowDirX = dirX
            slowDirY = dirY
            longDirX = dirX
            longDirY = dirY
            headingVol = 0f
            hasPrevDir = true
            return 0f
        }
        val clampedSpeed = maxOf(speed, 75f)
        // Scale slow and long heading windows by speed so arc-length deflection stays consistent across speeds.
        val slowTauSec = (HEADING_SLOW_REF_ARC_DP / clampedSpeed)
            .coerceIn(HEADING_SLOW_TAU_MIN_SEC, HEADING_SLOW_TAU_MAX_SEC)
        val longTauSec = (HEADING_LONG_REF_ARC_DP / clampedSpeed)
            .coerceIn(HEADING_LONG_TAU_MIN_SEC, HEADING_LONG_TAU_MAX_SEC)
        blendNormalizedDir(fastDirX, fastDirY, dirX, dirY, computeVrrEmaAlpha(dt, HEADING_FAST_TAU_SEC))
        fastDirX = blendDirX
        fastDirY = blendDirY
        blendNormalizedDir(slowDirX, slowDirY, dirX, dirY, computeVrrEmaAlpha(dt, slowTauSec))
        slowDirX = blendDirX
        slowDirY = blendDirY
        blendNormalizedDir(longDirX, longDirY, dirX, dirY, computeVrrEmaAlpha(dt, longTauSec))
        longDirX = blendDirX
        longDirY = blendDirY
        val shortChord = hypot(fastDirX - slowDirX, fastDirY - slowDirY)
        val longChord = hypot(fastDirX - longDirX, fastDirY - longDirY)
        // Combine short-window turn rate with long-window arc deflection so low/mid-speed S-curve inflections stay suppressed.
        val turnVol = maxOf(
            smoothRamp(shortChord, TURN_CHORD_LOW, TURN_CHORD_HIGH),
            smoothRamp(longChord, LONG_TURN_CHORD_LOW, LONG_TURN_CHORD_HIGH),
        )
        val volTau = if (turnVol >= headingVol) HEADING_VOL_ATTACK_TAU_SEC else HEADING_VOL_DECAY_TAU_SEC
        headingVol += (turnVol - headingVol) * computeVrrEmaAlpha(dt, volTau)
        return maxOf(turnVol, headingVol).coerceIn(0f, 1f)
    }

    private fun updateEndpointPrediction(
        speed: Float,
        decelDpPerSec2: Float,
        decelRel: Float,
        kinWeight: Float,
        turnInstability: Float,
    ) {
        val kinHorizon = (speed * PRED_KIN_HORIZON_MAX_SEC).coerceAtMost(PRED_MAX_DIST_DP)
        val wideDecelDpPerSec2 = (-smoothedWideAccelDpPerSec2).coerceAtLeast(0f)
        val effDecel = maxOf(decelDpPerSec2, wideDecelDpPerSec2 * kinWeight)
        val kinDist = if (effDecel > 40f && speed > PRED_TERMINAL_SPEED_DP) {
            val excessV2 = speed * speed - PRED_TERMINAL_SPEED_DP * PRED_TERMINAL_SPEED_DP
            (excessV2 / (2f * effDecel)).coerceIn(0f, kinHorizon)
        } else {
            0f
        }
        val cruiseReach = (speed * 0.24f).coerceAtMost(PRED_MAX_DIST_DP)
        predDistDp = (kinDist * kinWeight + cruiseReach * (1f - kinWeight)).coerceIn(0f, PRED_MAX_DIST_DP)
        val straightPassRel = smoothRamp(speed, 100f, 130f)
        predReliability = (1f - 0.80f * turnInstability) *
            (0.35f + 0.65f * maxOf(decelRel, 0.5f * kinWeight, straightPassRel))
        predSigmaLonDp = 16f + 0.22f * predDistDp + 18f * turnInstability
        predSigmaLatDp = 5.0f + 7.5f * turnInstability
    }

    private fun computeDownstreamSuppress(
        iExitDp: Float,
        iCenterDp: Float,
        bestEntryDp: Float,
        bestCenterDp: Float,
        invSigmaLonSq: Float,
    ): Float {
        val iErrDp = predDistDp - iCenterDp
        val bErrDp = predDistDp - bestCenterDp
        if (bestEntryDp > iExitDp - 1f &&
            predDistDp > iExitDp + DOWNSTREAM_LEAD_MIN_DP &&
            abs(iErrDp) > abs(bErrDp) + DOWNSTREAM_LEAD_MIN_DP
        ) {
            // Bayesian longitudinal likelihood ratio: suppresses an earlier target smoothly as prediction favors downstream.
            val ratio = exp(-(iErrDp * iErrDp - bErrDp * bErrDp) * invSigmaLonSq).coerceIn(0f, 1f)
            val margin = smoothRamp(predDistDp - iExitDp, DOWNSTREAM_LEAD_MIN_DP, 26f)
            val strength = (predReliability * margin).coerceIn(0f, 1f)
            return (1f - strength * (1f - ratio)).coerceIn(0.10f, 1f)
        }
        return 1f
    }

    // Suppresses steady parallel grazes without muting credible gentle deceleration, smoothed slow fine-aim,
    // or longDir-confirmed lateral closing; standalone predictor retains only the fast far-graze guard.
    private fun computeOffRayGrazeDamp(
        autoMode: Boolean,
        effIntersects: Boolean,
        steadyMissDp: Float,
        speed: Float,
        decelRel: Float,
        kinWeight: Float,
        l: Float,
        t: Float,
        r: Float,
        b: Float,
        steadyRefX: Float,
        steadyRefY: Float,
    ): Float {
        if (effIntersects) return 1f
        val farGrazeDamp = if (steadyMissDp > 4.2f && speed > 90f && decelRel < 0.25f) {
            1f - 0.55f * smoothRamp(steadyMissDp, 4.2f, 5.2f) *
                smoothRamp(speed, 90f, 125f) * (1f - smoothRamp(decelRel, 0.05f, 0.25f))
        } else {
            1f
        }
        if (!autoMode || steadyMissDp <= 2.9f) return farGrazeDamp
        val closeSin = computeOffRayApproachSin(l, t, r, b, steadyRefX, steadyRefY)
        // Use minOf instead of multiplying correlated decel estimates so gentle decel isn't squared down.
        val gentleDecelEv = maxOf(
            smoothRamp(decelRel, 0.10f, 0.35f),
            minOf(kinWeight, smoothRamp(-smoothedWideAccelDpPerSec2, 45f, 110f)),
        )
        // Use EMA-smoothed slowSpeedDp (not single-frame dips) to allow calm slow aiming without weakening >=70dp/s grazes.
        val slowAimEv = 1f - smoothRamp(slowSpeedDp, 40f, 70f)
        val evidence = maxOf(smoothRamp(closeSin, 0.010f, 0.035f), gentleDecelEv, slowAimEv)
        val parallelMissDamp = 1f - 0.85f * smoothRamp(steadyMissDp, 2.9f, 4.0f) * (1f - evidence)
        return farGrazeDamp * parallelMissDamp
    }

    // Normal closing sine on the unsteered separating axis of an AABB, requiring positive longDir confirmation.
    private fun computeOffRayApproachSin(
        l: Float, t: Float, r: Float, b: Float, refX: Float, refY: Float,
    ): Float {
        val latX = if (refX < l) 1f else if (refX > r) -1f else 0f
        val latY = if (refY < t) 1f else if (refY > b) -1f else 0f
        val sx = if (latX != 0f) slowDirX * latX else Float.POSITIVE_INFINITY
        val sy = if (latY != 0f) slowDirY * latY else Float.POSITIVE_INFINITY
        val lx = if (latX != 0f) longDirX * latX else Float.POSITIVE_INFINITY
        val ly = if (latY != 0f) longDirY * latY else Float.POSITIVE_INFINITY
        val slowClose = minOf(sx, sy)
        val longClose = minOf(lx, ly)
        if (!slowClose.isFinite() || !longClose.isFinite() || longClose <= 0.003f) return 0f
        return 0.55f * slowClose + 0.45f * longClose
    }

    // Extends orthogonal steer lead only for clear, unsteered slight misses, capped at min(2*baseRadiusDp, MAX_RADIUS_DP).
    private fun computeOffRaySteerRadiusDp(
        targetSnap: SnapTarget?,
        baseRadiusDp: Float,
        baseOutRadiusDp: Float,
        steadyMissDp: Float,
        clearSteer: Float,
        steerScale: Float,
        safeDensity: Float,
    ): Float {
        if (targetSnap == null || clearSteer <= 0.15f || baseRadiusDp <= 0f || baseOutRadiusDp <= 0f) {
            return baseOutRadiusDp
        }
        val openScale = 0.60f + 0.40f * targetSnap.intentOpenness(safeDensity)
        val neededLeadDp = (steadyMissDp / 0.20f + 6f) * openScale * (0.55f + 0.45f * clearSteer) *
            steerScale.coerceAtMost(1f)
        val maxAllowed = minOf(AssistSnapConfig.MAX_RADIUS_DP.toFloat(), baseRadiusDp * 2f)
        return minOf(maxAllowed, maxOf(baseOutRadiusDp, neededLeadDp))
    }

    private fun keepOrClearEscapeLocation(
        cursorX: Float, cursorY: Float, dt: Float, safeDensity: Float, snapshot: TargetRectSnapshot, count: Int,
    ) {
        if (escapeTargetIndex < 0) return
        if (escapeTargetIndex >= count) {
            clearEscapeLatch()
            return
        }
        if (snapshot.containsPoint(escapeTargetIndex, cursorX, cursorY)) {
            escapeOutsideSec = 0f
            return
        }
        if (escapeOutsideSec <= 0f) {
            clearEscapeLatch()
            return
        }
        escapeOutsideSec = (escapeOutsideSec - dt).coerceAtLeast(0f)
        if (escapeOutsideSec <= 0f ||
            snapshot.distanceToRect(escapeTargetIndex, cursorX, cursorY) > TURN_ESCAPE_OUTSIDE_MAX_DP * safeDensity
        ) {
            clearEscapeLatch()
        }
    }

    private fun canLatchOutsideEscape(
        idx: Int, cursorX: Float, cursorY: Float, dirX: Float, dirY: Float, safeDensity: Float, snapshot: TargetRectSnapshot,
    ): Boolean = idx in 0 until snapshot.count &&
        snapshot.distanceToRect(idx, cursorX, cursorY) <= TURN_ESCAPE_OUTSIDE_MAX_DP * safeDensity &&
        isTurnAwayFromCenter(idx, cursorX, cursorY, dirX, dirY, snapshot)

    private fun isTurnAwayFromCenter(
        idx: Int, cursorX: Float, cursorY: Float, dirX: Float, dirY: Float, snapshot: TargetRectSnapshot,
    ): Boolean {
        val toCx = (snapshot.left[idx] + snapshot.right[idx]) * 0.5f - cursorX
        val toCy = (snapshot.top[idx] + snapshot.bottom[idx]) * 0.5f - cursorY
        val dist = hypot(toCx, toCy)
        if (dist <= 1e-3f) return true
        val dirAlign = (dirX * toCx + dirY * toCy) / dist
        val slowAlign = (slowDirX * toCx + slowDirY * toCy) / dist
        return dirAlign <= slowAlign + 0.05f || dirAlign < 0.35f
    }

    private fun findTurnEscapeLeaf(
        cursorX: Float, cursorY: Float, prevX: Float, prevY: Float, dirX: Float, dirY: Float, snapshot: TargetRectSnapshot,
    ): Int {
        for (i in 0 until snapshot.count.coerceAtMost(beliefs.size)) {
            if (snapshot.hasSmallerChild[i] || !snapshot.containsPoint(i, cursorX, cursorY)) continue
            return if (snapshot.containsPoint(i, prevX, prevY) &&
                isTurnAwayFromCenter(i, cursorX, cursorY, dirX, dirY, snapshot)
            ) i else -1
        }
        return -1
    }

    private fun latchTurnEscape(targetIdx: Int, dirX: Float, dirY: Float, outsideGraceSec: Float = 0f) {
        escapeTargetIndex = targetIdx
        escapeDirX = dirX
        escapeDirY = dirY
        escapeActive = true
        escapeByTurn = true
        escapeOutsideSec = outsideGraceSec
        outwardDurationSec = 0f
    }

    /** Zero-alloc 2D ray-segment vs AABB slab intersection; returns entry distance in [0, maxLen], or -1f on miss. */
    private fun intersectRayRect(
        ox: Float,
        oy: Float,
        dx: Float,
        dy: Float,
        maxLen: Float,
        l: Float,
        t: Float,
        r: Float,
        b: Float,
    ): Float {
        var tMin = 0f
        var tMax = maxLen
        if (abs(dx) < 1e-6f) {
            if (ox < l || ox > r) return -1f
        } else {
            val inv = 1f / dx
            val t1 = (l - ox) * inv
            val t2 = (r - ox) * inv
            tMin = maxOf(tMin, minOf(t1, t2))
            tMax = minOf(tMax, maxOf(t1, t2))
            if (tMin > tMax) return -1f
        }
        if (abs(dy) < 1e-6f) {
            if (oy < t || oy > b) return -1f
        } else {
            val inv = 1f / dy
            val t1 = (t - oy) * inv
            val t2 = (b - oy) * inv
            tMin = maxOf(tMin, minOf(t1, t2))
            tMax = minOf(tMax, maxOf(t1, t2))
            if (tMin > tMax) return -1f
        }
        rayExitS = tMax
        return tMin
    }

    /** 零分配 2D 射线线段到 AABB 的精确相交与最近距离计算（结果写入私有复用字段）。 */
    private fun computeRayToRect(
        ox: Float,
        oy: Float,
        dx: Float,
        dy: Float,
        maxLen: Float,
        l: Float,
        t: Float,
        r: Float,
        b: Float,
    ) {
        val hitS = intersectRayRect(ox, oy, dx, dy, maxLen, l, t, r, b)
        if (hitS >= 0f) {
            rayIntersects = true
            rayClosestS = hitS
            rayMissPx = 0f
            return
        }

        rayIntersects = false
        rayClosestS = 0f
        rayBestDistSq = Float.POSITIVE_INFINITY
        considerRayS(0f, maxLen, ox, oy, dx, dy, l, t, r, b)
        considerRayS(maxLen, maxLen, ox, oy, dx, dy, l, t, r, b)
        if (abs(dx) >= 1e-6f) {
            considerRayS((l - ox) / dx, maxLen, ox, oy, dx, dy, l, t, r, b)
            considerRayS((r - ox) / dx, maxLen, ox, oy, dx, dy, l, t, r, b)
        }
        if (abs(dy) >= 1e-6f) {
            considerRayS((t - oy) / dy, maxLen, ox, oy, dx, dy, l, t, r, b)
            considerRayS((b - oy) / dy, maxLen, ox, oy, dx, dy, l, t, r, b)
        }
        considerRayS((l - ox) * dx + (t - oy) * dy, maxLen, ox, oy, dx, dy, l, t, r, b)
        considerRayS((r - ox) * dx + (t - oy) * dy, maxLen, ox, oy, dx, dy, l, t, r, b)
        considerRayS((l - ox) * dx + (b - oy) * dy, maxLen, ox, oy, dx, dy, l, t, r, b)
        considerRayS((r - ox) * dx + (b - oy) * dy, maxLen, ox, oy, dx, dy, l, t, r, b)
        rayMissPx = sqrt(rayBestDistSq)
    }

    private fun considerRayS(
        sRaw: Float,
        maxLen: Float,
        ox: Float,
        oy: Float,
        dx: Float,
        dy: Float,
        l: Float,
        t: Float,
        r: Float,
        b: Float,
    ) {
        val s = sRaw.coerceIn(0f, maxLen)
        val px = ox + dx * s
        val py = oy + dy * s
        val ex = px - px.coerceIn(l, r)
        val ey = py - py.coerceIn(t, b)
        val dSq = ex * ex + ey * ey
        if (dSq < rayBestDistSq) {
            rayBestDistSq = dSq
            rayClosestS = s
        }
    }

    /**
     * 目标内部保持因子：
     * - 向中心收拢或极慢速微瞄 → 接近 1.0（稳定留在按钮内）；
     * - 越过中心并持续向外滑出 → 平滑降回 0.0（离开不粘手）；
     * - 存在震颤置信度时适度提高逃逸速度门槛，吸收终端意图震颤。
     */
    private fun computeInsideRetention(
        cursorX: Float,
        cursorY: Float,
        cx: Float,
        cy: Float,
        rectW: Float,
        rectH: Float,
        dirX: Float,
        dirY: Float,
        speedDpPerSec: Float,
        tremorConfidence: Float,
        outwardSec: Float,
    ): Float {
        val fromCx = cursorX - cx
        val fromCy = cursorY - cy
        val outwardDot = fromCx * dirX + fromCy * dirY
        // 正在朝中心或刚进入按钮前半区：保持完整助力
        if (outwardDot <= 0f) return 1f
        val halfExtent = (0.5f * (rectW * abs(dirX) + rectH * abs(dirY))).coerceAtLeast(1f)
        val outwardFrac = (outwardDot / halfExtent).coerceIn(0f, 1.5f)
        val escapeSpeedLow = 75f + 85f * tremorConfidence
        val escapeSpeedHigh = 185f + 110f * tremorConfidence
        val speedEscape = smoothRamp(speedDpPerSec, escapeSpeedLow, escapeSpeedHigh)
        val posEscape = smoothRamp(outwardFrac, 0.25f, 0.90f)
        val sustainedEscape = if (tremorConfidence < 0.35f) {
            smoothRamp(outwardSec, 0.08f, 0.24f) * (1f - tremorConfidence / 0.35f)
        } else {
            0f
        }
        val baseRetention = 1f - posEscape * (0.35f + 0.65f * speedEscape)
        return (baseRetention * (1f - sustainedEscape)).coerceIn(0f, 1f)
    }
}
