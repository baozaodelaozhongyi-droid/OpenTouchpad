package io.github.opentouchpad

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-JVM screen-space integer rectangle for accessibility target assist.
 * Decouples geometry and snap math from `android.graphics.Rect`.
 */
internal data class SnapRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val isEmpty: Boolean get() = right <= left || bottom <= top
    val area: Long get() = width.toLong() * height.toLong()
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f

    fun contains(x: Float, y: Float): Boolean =
        !isEmpty && x >= left && x < right && y >= top && y < bottom

    fun distanceTo(x: Float, y: Float): Float {
        if (isEmpty) return Float.POSITIVE_INFINITY
        val cx = x.coerceIn(left.toFloat(), right.toFloat())
        val cy = y.coerceIn(top.toFloat(), bottom.toFloat())
        return hypot(x - cx, y - cy)
    }

    fun gapTo(other: SnapRect): Float {
        if (isEmpty || other.isEmpty) return Float.POSITIVE_INFINITY
        val gx = max(0, max(left - other.right, other.left - right)).toFloat()
        val gy = max(0, max(top - other.bottom, other.top - bottom)).toFloat()
        return hypot(gx, gy)
    }

    fun containsRect(inner: SnapRect, tolerancePx: Int = 0): Boolean =
        !isEmpty && !inner.isEmpty &&
            inner.left >= left - tolerancePx &&
            inner.top >= top - tolerancePx &&
            inner.right <= right + tolerancePx &&
            inner.bottom <= bottom + tolerancePx

    fun overlapArea(other: SnapRect): Long {
        if (isEmpty || other.isEmpty) return 0L
        val iw = min(right, other.right) - max(left, other.left)
        val ih = min(bottom, other.bottom) - max(top, other.top)
        return if (iw > 0 && ih > 0) iw.toLong() * ih.toLong() else 0L
    }

    fun clippedTo(screenW: Int, screenH: Int): SnapRect {
        if (screenW <= 0 || screenH <= 0) return this
        return SnapRect(
            left = left.coerceIn(0, screenW),
            top = top.coerceIn(0, screenH),
            right = right.coerceIn(0, screenW),
            bottom = bottom.coerceIn(0, screenH),
        )
    }
}

/**
 * Processed small/medium clickable control with precomputed size weight,
 * local clutter damping, and non-overlapping approach-guidance radius.
 */
internal data class SnapTarget(
    val rect: SnapRect,
    val sizeFactor: Float,
    val densityFactor: Float,
    val approachRadiusPx: Float,
    val neighborCount: Int,
)

/**
 * Immutable snapshot built off the main thread and read lock-free on every touch step.
 * [smallTargets] is sorted deterministically by area ascending (leaf controls only).
 * [allClickables] retains non-backdrop clickable controls so approach guidance never pulls
 * away from an adjacent large clickable control (e.g., search bar or card).
 */
internal data class SnapTargetSnapshot(
    val smallTargets: List<SnapTarget>,
    val allClickables: List<SnapRect>,
) {
    companion object {
        val EMPTY = SnapTargetSnapshot(emptyList(), emptyList())
    }
}

internal const val SNAP_MIN_TARGET_DIM_DP = 4f
internal const val SNAP_MAX_SMALL_MIN_DIM_DP = 104f
internal const val SNAP_MAX_SMALL_MAX_DIM_DP = 168f
internal const val SNAP_MAX_SMALL_AREA_DP2 = 10_800f
internal const val SNAP_MAX_APPROACH_RADIUS_DP = 8f
internal const val SNAP_GAP_APPROACH_RATIO = 0.42f
internal const val SNAP_NEIGHBOR_GAP_DP = 56f
internal const val SNAP_MAX_INSIDE_BRAKE = 0.26f
internal const val SNAP_MAX_APPROACH_STEER = 0.22f
internal const val SNAP_SPEED_FULL_DP_PER_SEC = 55f
internal const val SNAP_SPEED_CUTOFF_DP_PER_SEC = 145f
internal const val SNAP_APPROACH_COS_MIN = 0.55f
internal const val SNAP_APPROACH_COS_FULL = 0.90f
private const val SNAP_DEDUP_TOLERANCE_DP = 2f
private const val SNAP_CONTAIN_TOLERANCE_DP = 2f
private const val SNAP_HYSTERESIS_BIAS_DP = 1.2f
private const val SNAP_GAIN_ENGAGE_TAU_SEC = 0.045f
private const val SNAP_GAIN_RELEASE_TAU_SEC = 0.022f

/**
 * Filters raw clickable node rectangles into a deterministic, leaf-only, density-aware snapshot:
 * 1. Clips to screen bounds and drops degenerate (< 4 dp), full-screen backdrop (>= 70% area),
 *    and touchpad-panel-occluded controls;
 * 2. Keeps only small/medium leaf clickable targets (pruning clickable parent containers that
 *    wrap smaller clickable controls);
 * 3. Clamps each target's outside approach radius to `< 42%` of its gap to the nearest sibling
 *    or neighboring large control so adjacent zones never overlap or fight;
 * 4. Computes [SnapTarget.densityFactor] so dense grids/toolbars gently attenuate braking and steer.
 */
internal fun buildSnapTargetSnapshot(
    rawClickables: List<SnapRect>,
    density: Float,
    screenW: Int = 0,
    screenH: Int = 0,
    panelRect: SnapRect? = null,
): SnapTargetSnapshot {
    if (rawClickables.isEmpty()) return SnapTargetSnapshot.EMPTY
    val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
    val minDimPx = (SNAP_MIN_TARGET_DIM_DP * safeDensity).toInt().coerceAtLeast(1)
    val dedupTolPx = (SNAP_DEDUP_TOLERANCE_DP * safeDensity).toInt().coerceAtLeast(1)
    val containTolPx = (SNAP_CONTAIN_TOLERANCE_DP * safeDensity).toInt().coerceAtLeast(1)
    val screenArea = if (screenW > 0 && screenH > 0) screenW.toLong() * screenH.toLong() else 0L
    val validPanel = panelRect?.takeIf { !it.isEmpty }

    val sanitized = ArrayList<SnapRect>(rawClickables.size)
    for (raw in rawClickables) {
        val rect = raw.clippedTo(screenW, screenH)
        if (rect.width < minDimPx || rect.height < minDimPx) continue
        if (screenArea > 0L) {
            val coversMostlyScreen = rect.area * 100L >= screenArea * 70L ||
                (rect.width * 100L >= screenW * 85L && rect.height * 100L >= screenH * 85L)
            if (coversMostlyScreen) continue
        }
        if (validPanel != null && rect.overlapArea(validPanel) * 100L >= rect.area * 65L) continue
        sanitized.add(rect)
    }
    if (sanitized.isEmpty()) return SnapTargetSnapshot.EMPTY

    sanitized.sortWith(compareBy<SnapRect>({ it.area }, { it.top }, { it.left }, { it.right }, { it.bottom }))

    val uniqueClickables = ArrayList<SnapRect>(sanitized.size)
    for (candidate in sanitized) {
        var duplicate = false
        for (existing in uniqueClickables) {
            if (abs(existing.left - candidate.left) <= dedupTolPx &&
                abs(existing.top - candidate.top) <= dedupTolPx &&
                abs(existing.right - candidate.right) <= dedupTolPx &&
                abs(existing.bottom - candidate.bottom) <= dedupTolPx
            ) {
                duplicate = true
                break
            }
        }
        if (!duplicate) uniqueClickables.add(candidate)
    }

    // Keep only leaf small/medium clickable targets (area ascending ensures inner leaves are added first).
    val leafSmallRects = ArrayList<SnapRect>(uniqueClickables.size)
    for (rect in uniqueClickables) {
        val wDp = rect.width / safeDensity
        val hDp = rect.height / safeDensity
        val minDp = min(wDp, hDp)
        val maxDp = max(wDp, hDp)
        if (minDp > SNAP_MAX_SMALL_MIN_DIM_DP ||
            maxDp > SNAP_MAX_SMALL_MAX_DIM_DP ||
            wDp * hDp > SNAP_MAX_SMALL_AREA_DP2
        ) {
            continue
        }
        var wrapsSmallerLeaf = false
        for (kept in leafSmallRects) {
            if (rect.containsRect(kept, containTolPx)) {
                wrapsSmallerLeaf = true
                break
            }
        }
        if (!wrapsSmallerLeaf) leafSmallRects.add(rect)
    }

    if (leafSmallRects.isEmpty()) {
        return SnapTargetSnapshot(emptyList(), uniqueClickables)
    }

    val maxApproachPx = SNAP_MAX_APPROACH_RADIUS_DP * safeDensity
    val neighborGapPx = SNAP_NEIGHBOR_GAP_DP * safeDensity
    val targets = ArrayList<SnapTarget>(leafSmallRects.size)

    for (i in leafSmallRects.indices) {
        val rect = leafSmallRects[i]
        var nearestGap = Float.POSITIVE_INFINITY
        for (other in uniqueClickables) {
            if (other == rect) continue
            if (other.containsRect(rect, containTolPx)) continue
            val gap = rect.gapTo(other)
            if (gap < nearestGap) nearestGap = gap
        }

        var neighbors = 0
        for (j in leafSmallRects.indices) {
            if (i == j) continue
            if (rect.gapTo(leafSmallRects[j]) <= neighborGapPx) neighbors++
        }

        val minDimDp = min(rect.width, rect.height) / safeDensity
        val sizeFactor = 1f - 0.72f * smoothRamp(minDimDp, 40f, SNAP_MAX_SMALL_MIN_DIM_DP)
        val densityFactor = 1f - 0.72f * smoothRamp(neighbors.toFloat(), 2f, 9f)
        val approachRadiusPx = if (nearestGap.isFinite()) {
            min(maxApproachPx, nearestGap * SNAP_GAP_APPROACH_RATIO)
        } else {
            maxApproachPx
        }
        targets.add(
            SnapTarget(
                rect = rect,
                sizeFactor = sizeFactor,
                densityFactor = densityFactor,
                approachRadiusPx = approachRadiusPx,
                neighborCount = neighbors,
            ),
        )
    }

    return SnapTargetSnapshot(targets, uniqueClickables)
}

/**
 * Conservative Option-1 pointer assist state machine (zero overlay windows, zero click-point warping):
 * - Ballistic fast sweeps (>= 145 dp/s) pass through cleanly at 1:1 with zero slowdown or pull;
 * - Slow homing inside a small leaf control applies gentle deceleration (<= 26%, attenuated in dense grids)
 *   with outward exit release and non-stacking protection against slow pointer ballistics;
 * - In non-clickable whitespace within a target's non-overlapping approach radius, applies a subtle,
 *   displacement-proportional steer ONLY when moving clearly toward that target (cosTheta > 0.55),
 *   guaranteeing zero backward pullback, zero parallel deflection, and zero stationary drift.
 */
internal class MutableSnapAssistState {
    var lockedTarget: SnapTarget? = null
        private set
    var currentGain: Float = 1f
        private set
    var lastApproachSteerPx: Float = 0f
        private set

    fun reset() {
        lockedTarget = null
        currentGain = 1f
        lastApproachSteerPx = 0f
    }

    fun adjustStep(
        x: Float,
        y: Float,
        dx: Float,
        dy: Float,
        cursorSpeedDpPerSec: Float,
        ballisticsMultiplier: Float,
        dtSec: Float,
        density: Float,
        snapshot: SnapTargetSnapshot,
        dragging: Boolean,
    ): Pair<Float, Float> {
        lastApproachSteerPx = 0f
        if (!x.isFinite() || !y.isFinite() || !dx.isFinite() || !dy.isFinite()) {
            reset()
            return dx to dy
        }
        if (dragging || snapshot.smallTargets.isEmpty()) {
            reset()
            return dx to dy
        }

        val speedDp = if (cursorSpeedDpPerSec.isFinite()) cursorSpeedDpPerSec.coerceAtLeast(0f) else 0f
        val safeDt = if (dtSec.isFinite()) dtSec.coerceIn(0.001f, 0.1f) else 0.016f
        val speedWeight = 1f - smoothRamp(speedDp, SNAP_SPEED_FULL_DP_PER_SEC, SNAP_SPEED_CUTOFF_DP_PER_SEC)

        if (speedWeight <= 0.001f) {
            lockedTarget = null
            releaseGain(safeDt)
            return (dx * currentGain) to (dy * currentGain)
        }

        // 1. Check if cursor is strictly inside a small leaf target (sorted by area ascending).
        var insideTarget: SnapTarget? = null
        for (target in snapshot.smallTargets) {
            if (target.rect.contains(x, y)) {
                insideTarget = target
                break
            }
        }
        if (insideTarget != null) {
            lockedTarget = insideTarget
            val exitFactor = computeExitReleaseFactor(x, y, dx, dy, insideTarget.rect)
            val brake = SNAP_MAX_INSIDE_BRAKE *
                insideTarget.sizeFactor *
                insideTarget.densityFactor *
                speedWeight *
                exitFactor
            val rawTargetGain = (1f - brake).coerceIn(1f - SNAP_MAX_INSIDE_BRAKE, 1f)
            val safeBallistics = if (ballisticsMultiplier.isFinite() && ballisticsMultiplier > 0.05f) {
                ballisticsMultiplier
            } else {
                1f
            }
            val desiredGain = if (safeBallistics < 1f) {
                val floorCombined = min(rawTargetGain, safeBallistics)
                (floorCombined / safeBallistics).coerceIn(rawTargetGain, 1f)
            } else {
                rawTargetGain
            }
            stepGain(desiredGain, safeDt)
            return (dx * currentGain) to (dy * currentGain)
        }

        // 2. Outside small targets: release any inside braking immediately.
        releaseGain(safeDt)
        val baseX = dx * currentGain
        val baseY = dy * currentGain

        // Never steal or steer cursor when it is already inside another clickable control (e.g., Search Bar / Card).
        for (clickable in snapshot.allClickables) {
            if (clickable.contains(x, y)) {
                lockedTarget = null
                return baseX to baseY
            }
        }

        val stepLen = hypot(baseX, baseY)
        if (stepLen <= 1e-4f) {
            return baseX to baseY
        }

        // 3. In non-clickable whitespace: find closest small target within its non-overlapping approach radius.
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val hysteresisBiasPx = SNAP_HYSTERESIS_BIAS_DP * safeDensity
        var approachTarget: SnapTarget? = null
        var approachDist = Float.POSITIVE_INFINITY
        var bestScore = Float.POSITIVE_INFINITY

        for (target in snapshot.smallTargets) {
            val radius = target.approachRadiusPx
            if (radius <= 0f) continue
            val dist = target.rect.distanceTo(x, y)
            if (dist <= radius) {
                val score = if (lockedTarget != null && target.rect == lockedTarget!!.rect) {
                    (dist - hysteresisBiasPx).coerceAtLeast(0f)
                } else {
                    dist
                }
                if (score < bestScore) {
                    bestScore = score
                    approachTarget = target
                    approachDist = dist
                }
            }
        }

        if (approachTarget == null) {
            lockedTarget = null
            return baseX to baseY
        }

        // 4. Approach-only directional gate: steer ONLY when moving clearly toward target center.
        val toCenterX = approachTarget.rect.centerX - x
        val toCenterY = approachTarget.rect.centerY - y
        val toCenterDist = hypot(toCenterX, toCenterY)
        if (toCenterDist <= 1e-3f) {
            return baseX to baseY
        }
        val ux = toCenterX / toCenterDist
        val uy = toCenterY / toCenterDist
        val vx = baseX / stepLen
        val vy = baseY / stepLen
        val cosTheta = vx * ux + vy * uy
        val dirWeight = smoothRamp(cosTheta, SNAP_APPROACH_COS_MIN, SNAP_APPROACH_COS_FULL)
        if (dirWeight <= 0.001f) {
            if (cosTheta <= 0f) lockedTarget = null
            return baseX to baseY
        }

        lockedTarget = approachTarget
        val prox = (1f - approachDist / approachTarget.approachRadiusPx).coerceIn(0f, 1f)
        val steerRatio = SNAP_MAX_APPROACH_STEER *
            approachTarget.sizeFactor *
            approachTarget.densityFactor *
            speedWeight *
            dirWeight *
            (0.40f + 0.60f * prox)
        val pullMag = min(stepLen * steerRatio, toCenterDist * 0.35f)
        lastApproachSteerPx = pullMag
        return (baseX + ux * pullMag) to (baseY + uy * pullMag)
    }

    private fun releaseGain(dtSec: Float) {
        stepGain(1f, dtSec)
        if (currentGain > 0.995f) currentGain = 1f
    }

    private fun stepGain(desiredGain: Float, dtSec: Float) {
        val tau = if (desiredGain >= currentGain) SNAP_GAIN_RELEASE_TAU_SEC else SNAP_GAIN_ENGAGE_TAU_SEC
        val alpha = computeVrrEmaAlpha(dtSec, tau)
        currentGain += (desiredGain - currentGain) * alpha
    }

    private fun computeExitReleaseFactor(
        x: Float,
        y: Float,
        dx: Float,
        dy: Float,
        rect: SnapRect,
    ): Float {
        val stepLen = hypot(dx, dy)
        if (stepLen <= 1e-4f) return 1f
        val halfW = (rect.width * 0.5f).coerceAtLeast(1f)
        val halfH = (rect.height * 0.5f).coerceAtLeast(1f)
        val relX = ((x - rect.centerX) / halfW).coerceIn(-1f, 1f)
        val relY = ((y - rect.centerY) / halfH).coerceIn(-1f, 1f)
        val radial = max(abs(relX), abs(relY))
        if (radial <= 0.35f) return 1f
        val relNorm = hypot(relX, relY).coerceAtLeast(1e-4f)
        val outwardDot = (dx * relX + dy * relY) / (stepLen * relNorm)
        val exitIntent = smoothRamp(outwardDot, 0.10f, 0.65f) * smoothRamp(radial, 0.35f, 0.85f)
        return 1f - 0.85f * exitIntent
    }
}
