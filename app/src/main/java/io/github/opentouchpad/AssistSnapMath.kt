package io.github.opentouchpad

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-JVM screen-space integer rectangle for accessibility target snapping.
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

    /**
     * Resolves an interior tap coordinate for a near-miss click outside this control:
     * clamps cleanly inside with [insetPx] margin and blends slightly toward center.
     */
    fun insetClickPoint(x: Float, y: Float, insetPx: Float): Pair<Float, Float> {
        if (isEmpty) return x to y
        val safeInsetX = min(insetPx.coerceAtLeast(0f), width * 0.35f)
        val safeInsetY = min(insetPx.coerceAtLeast(0f), height * 0.35f)
        val clampedX = x.coerceIn(left + safeInsetX, right - safeInsetX)
        val clampedY = y.coerceIn(top + safeInsetY, bottom - safeInsetY)
        val px = clampedX + (centerX - clampedX) * SNAP_CLICK_CENTER_BLEND
        val py = clampedY + (centerY - clampedY) * SNAP_CLICK_CENTER_BLEND
        return px to py
    }
}

/**
 * Processed small/medium clickable control with precomputed size weight,
 * local clutter damping, and non-overlapping edge-capture radius.
 */
internal data class SnapTarget(
    val rect: SnapRect,
    val sizeFactor: Float,
    val densityFactor: Float,
    val captureRadiusPx: Float,
    val neighborCount: Int,
)

/**
 * Immutable snapshot built off the main thread and read lock-free on every touch step.
 * [smallTargets] is sorted deterministically by area ascending (leaf controls only).
 * [allClickables] retains non-backdrop clickable controls so edge capture never steals
 * clicks intended for an adjacent large clickable control (e.g., search bar or card).
 */
internal data class SnapTargetSnapshot(
    val smallTargets: List<SnapTarget>,
    val allClickables: List<SnapRect>,
) {
    companion object {
        val EMPTY = SnapTargetSnapshot(emptyList(), emptyList())
    }
}

internal data class SnapAimResult(
    val target: SnapTarget?,
    val inside: Boolean,
)

internal data class ClickSnapOutcome(
    val x: Float,
    val y: Float,
    val snappedTarget: SnapTarget?,
    val wasEdgeSnapped: Boolean,
)

internal const val SNAP_MIN_TARGET_DIM_DP = 4f
internal const val SNAP_MAX_SMALL_MIN_DIM_DP = 104f
internal const val SNAP_MAX_SMALL_MAX_DIM_DP = 168f
internal const val SNAP_MAX_SMALL_AREA_DP2 = 10_800f
internal const val SNAP_MAX_CAPTURE_RADIUS_DP = 7f
internal const val SNAP_GAP_CAPTURE_RATIO = 0.42f
internal const val SNAP_NEIGHBOR_GAP_DP = 56f
internal const val SNAP_MAX_INSIDE_BRAKE = 0.28f
internal const val SNAP_SPEED_FULL_DP_PER_SEC = 55f
internal const val SNAP_SPEED_CUTOFF_DP_PER_SEC = 145f
internal const val SNAP_HIGHLIGHT_HIDE_SPEED_DP_PER_SEC = 220f
internal const val SNAP_CLICK_INSET_DP = 4f
private const val SNAP_CLICK_CENTER_BLEND = 0.30f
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
 * 3. Clamps each target's outside capture radius to `< 42%` of its gap to the nearest sibling
 *    or neighboring large control so adjacent capture halos never overlap or fight;
 * 4. Computes [SnapTarget.densityFactor] so dense grids/toolbars gently attenuate braking.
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

    val maxCapturePx = SNAP_MAX_CAPTURE_RADIUS_DP * safeDensity
    val neighborGapPx = SNAP_NEIGHBOR_GAP_DP * safeDensity
    val targets = ArrayList<SnapTarget>(leafSmallRects.size)

    for (i in leafSmallRects.indices) {
        val rect = leafSmallRects[i]
        var nearestGap = Float.POSITIVE_INFINITY
        for (other in uniqueClickables) {
            if (other == rect) continue
            // Ancestor containers wrapping this leaf (e.g. clickable card around a star icon)
            // are not sibling competitors for its gap calculation.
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
        val captureRadiusPx = if (nearestGap.isFinite()) {
            min(maxCapturePx, nearestGap * SNAP_GAP_CAPTURE_RATIO)
        } else {
            maxCapturePx
        }
        targets.add(
            SnapTarget(
                rect = rect,
                sizeFactor = sizeFactor,
                densityFactor = densityFactor,
                captureRadiusPx = captureRadiusPx,
                neighborCount = neighbors,
            ),
        )
    }

    return SnapTargetSnapshot(targets, uniqueClickables)
}

/**
 * Resolves the highlighted / active target at screen coordinate `(x, y)` without pulling the cursor:
 * - Always prefers the smallest leaf [SnapTarget] strictly containing `(x, y)`;
 * - If `(x, y)` lies inside any other clickable control (e.g., a large search bar or clickable card),
 *   never steals focus/clicks to a neighboring small icon;
 * - In non-clickable whitespace (when [allowEdgeCapture] is true), selects the closest [SnapTarget]
 *   within its non-overlapping [SnapTarget.captureRadiusPx], with mild hysteresis for [previous].
 */
internal fun resolveSnapAim(
    x: Float,
    y: Float,
    density: Float,
    snapshot: SnapTargetSnapshot,
    allowEdgeCapture: Boolean,
    previous: SnapTarget? = null,
): SnapAimResult {
    if (!x.isFinite() || !y.isFinite() || snapshot.smallTargets.isEmpty()) {
        return SnapAimResult(null, false)
    }
    for (target in snapshot.smallTargets) {
        if (target.rect.contains(x, y)) {
            return SnapAimResult(target, inside = true)
        }
    }
    if (!allowEdgeCapture) return SnapAimResult(null, false)

    for (clickable in snapshot.allClickables) {
        if (clickable.contains(x, y)) {
            return SnapAimResult(null, inside = false)
        }
    }

    val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
    val hysteresisBiasPx = SNAP_HYSTERESIS_BIAS_DP * safeDensity
    var bestTarget: SnapTarget? = null
    var bestScore = Float.POSITIVE_INFINITY

    for (target in snapshot.smallTargets) {
        val radius = target.captureRadiusPx
        if (radius <= 0f) continue
        val distance = target.rect.distanceTo(x, y)
        if (distance <= radius) {
            val score = if (previous != null && target.rect == previous.rect) {
                (distance - hysteresisBiasPx).coerceAtLeast(0f)
            } else {
                distance
            }
            if (score < bestScore) {
                bestScore = score
                bestTarget = target
            }
        }
    }
    return SnapAimResult(bestTarget, inside = false)
}

/**
 * Computes tightly-sized overlay window bounds around [target] plus symmetric [paddingPx] glow margin.
 */
internal fun computeSnapHighlightWindowBounds(
    target: SnapRect,
    paddingPx: Int,
): SnapRect {
    val pad = paddingPx.coerceAtLeast(0)
    return SnapRect(
        left = target.left - pad,
        top = target.top - pad,
        right = target.right + pad,
        bottom = target.bottom + pad,
    )
}

/**
 * Stateful iPadOS-style pointer assist engine (zero heap allocation in hot motion path):
 * - Zero exterior magnetic pulling: physical cursor direction always stays 100% faithful to finger motion;
 * - Velocity-gated gentle inside deceleration (frame-rate independent dp/s) with outward exit release;
 * - Non-stacking gain guard against user-configured slow pointer ballistics;
 * - WYSIWYG target highlight state + click-time near-miss edge rescue.
 */
internal class MutableSnapAssistState {
    var highlightedTarget: SnapTarget? = null
        private set
    var highlightedInside: Boolean = false
        private set
    var currentGain: Float = 1f
        private set

    fun reset() {
        highlightedTarget = null
        highlightedInside = false
        currentGain = 1f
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

        if (speedDp > SNAP_HIGHLIGHT_HIDE_SPEED_DP_PER_SEC) {
            highlightedTarget = null
            highlightedInside = false
            val alpha = computeVrrEmaAlpha(safeDt, SNAP_GAIN_RELEASE_TAU_SEC)
            currentGain += (1f - currentGain) * alpha
            if (currentGain > 0.995f) currentGain = 1f
            return (dx * currentGain) to (dy * currentGain)
        }

        val speedWeight = 1f - smoothRamp(speedDp, SNAP_SPEED_FULL_DP_PER_SEC, SNAP_SPEED_CUTOFF_DP_PER_SEC)
        val preAim = resolveSnapAim(
            x = x,
            y = y,
            density = density,
            snapshot = snapshot,
            allowEdgeCapture = false,
            previous = highlightedTarget,
        )

        val desiredGain = if (preAim.target != null && preAim.inside && speedWeight > 0.001f) {
            val rect = preAim.target.rect
            val exitFactor = computeExitReleaseFactor(x, y, dx, dy, rect)
            val brake = SNAP_MAX_INSIDE_BRAKE *
                preAim.target.sizeFactor *
                preAim.target.densityFactor *
                speedWeight *
                exitFactor
            val rawTargetGain = (1f - brake).coerceIn(1f - SNAP_MAX_INSIDE_BRAKE, 1f)
            val safeBallistics = if (ballisticsMultiplier.isFinite() && ballisticsMultiplier > 0.05f) {
                ballisticsMultiplier
            } else {
                1f
            }
            if (safeBallistics < 1f) {
                val floorCombined = min(rawTargetGain, safeBallistics)
                (floorCombined / safeBallistics).coerceIn(rawTargetGain, 1f)
            } else {
                rawTargetGain
            }
        } else {
            1f
        }

        val tau = if (desiredGain >= currentGain) SNAP_GAIN_RELEASE_TAU_SEC else SNAP_GAIN_ENGAGE_TAU_SEC
        val alpha = computeVrrEmaAlpha(safeDt, tau)
        currentGain += (desiredGain - currentGain) * alpha
        if (desiredGain == 1f && currentGain > 0.995f) currentGain = 1f

        val stepX = dx * currentGain
        val stepY = dy * currentGain

        val postAim = resolveSnapAim(
            x = x + stepX,
            y = y + stepY,
            density = density,
            snapshot = snapshot,
            allowEdgeCapture = speedDp <= SNAP_SPEED_CUTOFF_DP_PER_SEC,
            previous = highlightedTarget,
        )
        highlightedTarget = postAim.target
        highlightedInside = postAim.inside

        return stepX to stepY
    }

    /** Refreshes the resting/hover highlight (e.g., on finger lift or after background target scan). */
    fun updateHover(
        x: Float,
        y: Float,
        density: Float,
        snapshot: SnapTargetSnapshot,
        active: Boolean,
    ): SnapAimResult {
        if (!active || snapshot.smallTargets.isEmpty()) {
            highlightedTarget = null
            highlightedInside = false
            return SnapAimResult(null, false)
        }
        val aim = resolveSnapAim(
            x = x,
            y = y,
            density = density,
            snapshot = snapshot,
            allowEdgeCapture = true,
            previous = highlightedTarget,
        )
        highlightedTarget = aim.target
        highlightedInside = aim.inside
        return aim
    }

    /**
     * Resolves the click dispatch coordinate at tap time:
     * - Already inside a target: preserves exact `(x, y)` and reports target for visual confirmation;
     * - Near-miss in non-clickable whitespace within a target's safe [SnapTarget.captureRadiusPx]:
     *   snaps click point cleanly into the target interior (WYSIWYG with the highlight halo);
     * - Otherwise (empty space or inside another clickable control): returns `(x, y)` untouched.
     */
    fun resolveClickPoint(
        x: Float,
        y: Float,
        density: Float,
        snapshot: SnapTargetSnapshot,
    ): ClickSnapOutcome {
        if (!x.isFinite() || !y.isFinite() || snapshot.smallTargets.isEmpty()) {
            return ClickSnapOutcome(x, y, null, wasEdgeSnapped = false)
        }
        val aim = resolveSnapAim(
            x = x,
            y = y,
            density = density,
            snapshot = snapshot,
            allowEdgeCapture = true,
            previous = highlightedTarget,
        )
        highlightedTarget = aim.target
        highlightedInside = aim.inside
        val target = aim.target ?: return ClickSnapOutcome(x, y, null, wasEdgeSnapped = false)
        if (aim.inside) {
            return ClickSnapOutcome(x, y, target, wasEdgeSnapped = false)
        }
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val (sx, sy) = target.rect.insetClickPoint(x, y, SNAP_CLICK_INSET_DP * safeDensity)
        return ClickSnapOutcome(sx, sy, target, wasEdgeSnapped = true)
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
