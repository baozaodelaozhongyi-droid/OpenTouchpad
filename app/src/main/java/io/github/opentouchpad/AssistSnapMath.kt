package io.github.opentouchpad

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Independent slider-driven configuration for accessibility target center-snap & deceleration:
 * - [strengthPercent] (`0..100`, default `60`): omnidirectional magnetic pull during motion and
 *   release-snap pull fraction (`0%` disables snap; `1%..79%` gently nudges inward while preserving
 *   finger bias; `80%..100%` locks straight to geometric center);
 * - [brakePercent] (`0..80`, default `45`): max inside-target deceleration percentage (full braking across all
 *   movement directions, easing after snapping once per visit);
 * - [radiusDp] (`0..24`, default `12`): unified max exterior assist radius (dp) for low-speed magnetic pull,
 *   edge-capture highlight halo, exterior release snap, and click-time near-miss rescue.
 *
 * Every outer radius is strictly clamped below `gapRadiusRatio * nearestGapPx` (`< 0.50 * gap`)
 * so adjacent controls never overlap or hijack each other, while ballistic fast sweeps stay 1:1.
 */
internal data class AssistSnapConfig(
    val strengthPercent: Int,
    val brakePercent: Int,
    val radiusDp: Int,
    val showHighlight: Boolean = true,
    val maxInsideBrake: Float,
    val maxApproachSteer: Float,
    val maxOuterRadiusDp: Float,
    val releaseCenterPullFraction: Float,
    val gapRadiusRatio: Float,
    val speedFullDpPerSec: Float,
    val speedCutoffDpPerSec: Float,
    val highlightHideSpeedDpPerSec: Float,
) {
    val snapEnabled: Boolean get() = strengthPercent > 0
    val outerSnapEnabled: Boolean get() = maxOuterRadiusDp > 0f
    val releaseSpeedCutoffInsideDpPerSec: Float
        get() = 340f + 50f * max(strengthPercent / 100f, brakePercent / MAX_BRAKE.toFloat())
    val releaseSpeedCutoffOutsideDpPerSec: Float
        get() = 240f + 50f * max(strengthPercent / 100f, brakePercent / MAX_BRAKE.toFloat())

    companion object {
        const val KEY_STRENGTH = "assistSnapStrength"
        const val KEY_BRAKE = "assistSnapBrake"
        const val KEY_RADIUS = "assistSnapRadiusDp"
        const val KEY_SHOW_HIGHLIGHT = "assistSnapHighlight"

        const val MIN_STRENGTH = 0
        const val MAX_STRENGTH = 100
        const val DEFAULT_STRENGTH = 60

        const val MIN_BRAKE = 0
        const val MAX_BRAKE = 80
        const val DEFAULT_BRAKE = 45

        const val MIN_RADIUS_DP = 0
        const val MAX_RADIUS_DP = 24
        const val DEFAULT_RADIUS_DP = 12
        const val DEFAULT_SHOW_HIGHLIGHT = true

        val DEFAULT: AssistSnapConfig = fromSettings()

        fun fromSettings(
            strengthPercent: Int = DEFAULT_STRENGTH,
            brakePercent: Int = DEFAULT_BRAKE,
            radiusDp: Int = DEFAULT_RADIUS_DP,
            showHighlight: Boolean = DEFAULT_SHOW_HIGHLIGHT,
        ): AssistSnapConfig {
            val s = strengthPercent.coerceIn(MIN_STRENGTH, MAX_STRENGTH)
            val b = brakePercent.coerceIn(MIN_BRAKE, MAX_BRAKE)
            val rad = radiusDp.coerceIn(MIN_RADIUS_DP, MAX_RADIUS_DP)
            val st = s / 100f
            val bt = b / MAX_BRAKE.toFloat()
            val activityT = max(st, bt)
            val releasePull = if (s <= 0) 0f else (0.20f + 0.80f * (s / 80f)).coerceIn(0.20f, 1f)
            return AssistSnapConfig(
                strengthPercent = s,
                brakePercent = b,
                radiusDp = rad,
                showHighlight = showHighlight,
                maxInsideBrake = b / 100f,
                maxApproachSteer = 1.8225f * st,
                maxOuterRadiusDp = rad.toFloat(),
                releaseCenterPullFraction = releasePull,
                gapRadiusRatio = 0.42f + 0.07f * activityT,
                speedFullDpPerSec = 140f + 80f * activityT,
                speedCutoffDpPerSec = 310f + 130f * activityT,
                highlightHideSpeedDpPerSec = 420f + 140f * activityT,
            )
        }
    }
}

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

    /**
     * Computes the center-snap cursor anchor for this target:
     * - Compact buttons, icons, 2x1 / 2x2 tiles (`<= 180 dp` on both axes): exact `(centerX, centerY)`;
     * - Wide horizontal rows (`width > 180 dp`, e.g., list/settings/menu rows): vertically centers to
     *   `centerY` while clamping `x` cleanly inside the row (avoids jarring 150dp horizontal jumps);
     * - Tall vertical rails (`height > 180 dp`): horizontally centers to `centerX` while clamping `y`.
     */
    fun centerSnapPoint(x: Float, y: Float, density: Float): Pair<Float, Float> {
        if (isEmpty) return x to y
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val wDp = width / safeDensity
        val hDp = height / safeDensity
        val insetPx = 12f * safeDensity
        return when {
            wDp <= SNAP_CENTER_FULL_MAX_DIM_DP && hDp <= SNAP_CENTER_FULL_MAX_DIM_DP -> centerX to centerY
            wDp > SNAP_CENTER_FULL_MAX_DIM_DP && hDp <= SNAP_CENTER_FULL_MAX_DIM_DP -> {
                val safeInset = min(insetPx, width * 0.30f)
                x.coerceIn(left + safeInset, right - safeInset) to centerY
            }
            hDp > SNAP_CENTER_FULL_MAX_DIM_DP && wDp <= SNAP_CENTER_FULL_MAX_DIM_DP -> {
                val safeInset = min(insetPx, height * 0.30f)
                centerX to y.coerceIn(top + safeInset, bottom - safeInset)
            }
            else -> centerX to centerY
        }
    }
}

/**
 * Processed small/medium clickable control with precomputed size weight,
 * local clutter damping, and nearest non-ancestor clickable gap for mode-adaptive outer radii.
 */
internal data class SnapTarget(
    val rect: SnapRect,
    val sizeFactor: Float,
    val densityFactor: Float,
    val nearestGapPx: Float,
    val neighborCount: Int,
    val edgeCaptureEligible: Boolean = true,
) {
    /** Non-overlapping unified exterior assist radius, strictly `< gapRadiusRatio * nearestGapPx`. */
    fun outerRadiusPx(config: AssistSnapConfig, density: Float): Float {
        if (!edgeCaptureEligible || config.maxOuterRadiusDp <= 0f) return 0f
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val maxPx = config.maxOuterRadiusDp * safeDensity
        return if (nearestGapPx.isFinite()) {
            min(maxPx, nearestGapPx * config.gapRadiusRatio)
        } else {
            maxPx
        }
    }
}

/**
 * Immutable mode-agnostic snapshot built off the main thread and read lock-free on every touch step.
 * [smallTargets] is sorted deterministically by area ascending (leaf controls only).
 * [allClickables] retains non-backdrop clickable controls so edge capture / approach steer never
 * steals focus or clicks from an adjacent large clickable control (e.g., search bar or card).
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

/** Reusable scratch buffer populated by [resolveSnapAimInto] to avoid per-frame allocations. */
internal class SnapAimMetrics {
    var target: SnapTarget? = null
    var inside: Boolean = false
    var targetDistancePx: Float = Float.POSITIVE_INFINITY
    var outerRadiusPx: Float = 0f
    var nearestSiblingDistancePx: Float = Float.POSITIVE_INFINITY

    fun reset() {
        target = null
        inside = false
        targetDistancePx = Float.POSITIVE_INFINITY
        outerRadiusPx = 0f
        nearestSiblingDistancePx = Float.POSITIVE_INFINITY
    }
}

internal data class ClickSnapOutcome(
    val x: Float,
    val y: Float,
    val snappedTarget: SnapTarget?,
    val wasEdgeSnapped: Boolean,
)

/**
 * One interactive window's clickable bounds ordered top-to-bottom by window z-layer.
 * When [occludesLowerWindows] is true, controls from lower windows covered by [occlusionRects]
 * (or [windowBounds] when [occlusionRects] is empty) are discarded so popups, dialogs, and IME
 * keyboards never allow snap-through to hidden views while non-rectangular / transparent HUD
 * windows never wipe out uncovered app regions.
 */
internal data class SnapWindowLayer(
    val windowBounds: SnapRect,
    val rawClickables: List<SnapRect>,
    val occludesLowerWindows: Boolean = rawClickables.isNotEmpty(),
    val occlusionRects: List<SnapRect> = emptyList(),
)

internal const val SNAP_MIN_TARGET_DIM_DP = 4f
// Maximum area eligible for exterior edge-capture & approach magnetism (covers icons, rows, 2x2 folders).
// Larger clickable cards (e.g., Bilibili / YouTube video cards) still get crisp hover highlights without outer pull.
internal const val SNAP_MAX_EDGE_CAPTURE_AREA_DP2 = 38_500f
// Hard upper cap so full-screen / half-screen backdrops never highlight while feed cards & video cards do.
internal const val SNAP_MAX_HIGHLIGHT_AREA_DP2 = 145_000f
internal const val SNAP_MAX_HIGHLIGHT_SCREEN_PERCENT = 48L
internal const val SNAP_NEIGHBOR_GAP_DP = 32f
internal const val SNAP_CLOSE_NEIGHBOR_GAP_DP = 24f
internal const val SNAP_CLICK_INSET_DP = 4f
internal const val SNAP_BASELINE_SENSITIVITY = 1.4f
internal const val SNAP_MAX_SENSITIVITY_SPEED_SCALE = 2.5f
internal const val SNAP_CONTAIN_TOLERANCE_DP = 2f
private const val SNAP_CENTER_FULL_MAX_DIM_DP = 180f
private const val SNAP_CLICK_CENTER_BLEND = 0.30f

/**
 * Scales velocity gates upward for high touchpad sensitivity (`> 1.4x`, capped at `2.5x`)
 * so aiming vs. fast-flick thresholds track human finger velocity rather than penalizing
 * high-sensitivity one-handed setups (`2.0x..4.0x`). Low sensitivities (`<= 1.4x`) keep `1.0x`.
 */
internal fun computeSnapSensitivitySpeedScale(sensitivity: Float): Float {
    if (!sensitivity.isFinite()) return 1f
    return (sensitivity / SNAP_BASELINE_SENSITIVITY).coerceIn(1f, SNAP_MAX_SENSITIVITY_SPEED_SCALE)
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
