package io.github.opentouchpad

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Screen-space measurements for one pointer step. Reused by the gesture engine.
 */
internal class SnapMotion(
    var vxDpPerSec: Float = Float.NaN,
    var vyDpPerSec: Float = Float.NaN,
    var dtSec: Float = 0.016f,
    var tremorConfidence: Float = 0f,
    var cursorSpeedDpPerSec: Float = 0f,
    var ballisticsMultiplier: Float = 1f,
    var sensitivity: Float = SNAP_BASELINE_SENSITIVITY,
    var allowCenter: Boolean = true,
)

/**
 * Limits for motion and geometric tap rescue. Production always uses [AUTOMATIC].
 * Per-sample weights and caps are computed by [TargetStepResult.updateSnapResponse].
 */
internal data class AssistSnapConfig(
    val strengthPercent: Int,
    val brakePercent: Int,
    val radiusDp: Int,
    val showHighlight: Boolean = true,
    val maxInsideBrake: Float,
    val maxApproachSteer: Float,
    val maxOuterRadiusDp: Float,
    val centerPullFraction: Float,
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
        // Full headroom for motion. Tap rescue uses a separate, conservative 12 dp limit.
        val AUTOMATIC: AssistSnapConfig = fromSettings(MAX_STRENGTH, MAX_BRAKE, DEFAULT_RADIUS_DP)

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
            val centerPull = if (s <= 0) 0f else (0.20f + 0.80f * (s / 80f)).coerceIn(0.20f, 1f)
            return AssistSnapConfig(
                strengthPercent = s,
                brakePercent = b,
                radiusDp = rad,
                showHighlight = showHighlight,
                maxInsideBrake = b / 100f,
                maxApproachSteer = 1.8225f * st,
                maxOuterRadiusDp = rad.toFloat(),
                centerPullFraction = centerPull,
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
    val intentIndex: Int = -1,
) {
    // Density counts clusters. The gap also catches a single close neighbor.
    // Never use the gap to decide *which* target wins a predictive lock.
    fun intentOpenness(density: Float): Float {
        val space = smoothRamp(nearestGapPx / density, 0f, SNAP_CLOSE_NEIGHBOR_GAP_DP)
        return densityFactor * (0.6f + 0.4f * space)
    }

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
    val intentRects: TargetRectSnapshot = TargetRectSnapshot(0),
) {
    // The predictor skips oversized targets. Its indices address the accepted subset only.
    val intentTargets = smallTargets.filter { it.intentIndex >= 0 }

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
private const val SNAP_WRAPPER_CHILD_COVERAGE_PERCENT = 58L
private const val SNAP_IME_KEY_MAX_MIN_DIM_DP = 96f
private const val SNAP_IME_KEY_MAX_MAX_DIM_DP = 260f
internal const val SNAP_CENTER_FULL_MAX_DIM_DP = 180f
private const val SNAP_CENTERED_BRAKE_SCALE = 0.22f
private const val SNAP_CENTERED_STEER_SCALE = 0.20f
private const val INTENT_CONFIRM_SEC = 0.032f
private const val INTENT_CENTER_SEC = 0.112f
private const val TERMINAL_OUTSIDE_CENTER_SCALE = 0.55f
private const val TERMINAL_OVERRIDE_MIN_EVIDENCE = 0.40f
private const val TERMINAL_ACTIVE_MIN_EVIDENCE = 0.35f
private const val TERMINAL_BLEND_MIN_EVIDENCE = 0.20f
private const val OFF_CENTER_PERP_LOW = 0.16f
private const val OFF_CENTER_PERP_HIGH = 0.36f
private const val STEADY_STRAIGHT_TURN_LOW = 0.14f
private const val STEADY_STRAIGHT_TURN_HIGH = 0.30f
private const val STEADY_CRUISE_DIST_LOW_DP = 8f
private const val STEADY_CRUISE_DIST_HIGH_DP = 18f
private const val STEADY_CRUISE_SEC_LOW = 0.10f
private const val STEADY_CRUISE_SEC_HIGH = 0.20f
private const val WEAK_STOP_SPEED_MAX_DP = 110f
private const val LEAD_GUARD_RELEASE_LOW = 0.08f
private const val LEAD_GUARD_RELEASE_HIGH = 0.55f
private const val SNAP_CENTER_ARRIVAL_MAX_DP = 6f
private const val SNAP_AWAY_LATCH_DP = 6f
private const val SNAP_MAX_OPPOSING_RADIAL_DRAG = 0.80f
private const val SNAP_RELEASE_DECEL_TAU_SEC = 0.018f
private const val SNAP_RELEASE_IDLE_TAU_MS = 35f
private const val SNAP_RELEASE_PAUSE_MS = 80L
internal const val SNAP_NEIGHBOR_GAP_DP = 32f
private const val SNAP_CLOSE_NEIGHBOR_GAP_DP = 24f
private const val SNAP_SEAM_SILENCE_DP = 6f
private const val SNAP_SEAM_FULL_DP = 22f
private const val SNAP_TRANSIT_GAP_DP = 36f
private const val SNAP_TRANSIT_CLEAR_DIST_DP = 28f
private const val SNAP_TRANSIT_SETTLE_SPEED_DP_PER_SEC = 45f
private const val SNAP_TRANSIT_SETTLE_TAU_SEC = 0.08f
private const val SNAP_TRANSIT_OPEN_DECAY_TAU_SEC = 0.07f
private const val SNAP_TRANSIT_BRAKE_RELIEF = 0.55f
internal const val SNAP_CLICK_INSET_DP = 4f
internal const val SNAP_BASELINE_SENSITIVITY = 1.4f
internal const val SNAP_MAX_SENSITIVITY_SPEED_SCALE = 2.5f
private const val SNAP_CLICK_CENTER_BLEND = 0.30f
private const val SNAP_DEDUP_TOLERANCE_DP = 2f
private const val SNAP_CONTAIN_TOLERANCE_DP = 2f
private const val SNAP_HYSTERESIS_BIAS_DP = 1.2f
private const val SNAP_GAIN_ENGAGE_TAU_SEC = 0.014f
private const val SNAP_GAIN_RELEASE_TAU_SEC = 0.016f
private const val SNAP_OWN_WINDOW_SUPPRESS_MS = 350L

/**
 * Scales velocity gates upward for high touchpad sensitivity (`> 1.4x`, capped at `2.5x`)
 * so aiming vs. fast-flick thresholds track human finger velocity rather than penalizing
 * high-sensitivity one-handed setups (`2.0x..4.0x`). Low sensitivities (`<= 1.4x`) keep `1.0x`.
 */
internal fun computeSnapSensitivitySpeedScale(sensitivity: Float): Float {
    if (!sensitivity.isFinite()) return 1f
    return (sensitivity / SNAP_BASELINE_SENSITIVITY).coerceIn(1f, SNAP_MAX_SENSITIVITY_SPEED_SCALE)
}

internal enum class SnapWindowEventReaction {
    IGNORE,
    INVALIDATE_KEEP_CACHE,
    INVALIDATE_AND_CLEAR,
}

/**
 * Classifies a `TYPE_WINDOWS_CHANGED` event for accessibility target scanning:
 * - Suppresses bounds-only storms emitted by our own cursor/highlight `updateViewLayout` calls;
 * - On API < 28 (where fine-grained `windowChanges` bits are unavailable), prevents our own
 *   recent overlay layout/bounds updates from wiping the target snapshot mid-stroke;
 * - Preserves immediate cache invalidation & highlight clear for genuine foreign window lifecycle changes.
 */
internal fun classifySnapWindowsChangedEvent(
    hasWindowChangesApi: Boolean,
    hasLifecycleChange: Boolean,
    msSinceOwnWindowMutation: Long,
    msSinceOwnBoundsMutation: Long,
): SnapWindowEventReaction {
    val ownStructuralRecent = msSinceOwnWindowMutation in 0L..SNAP_OWN_WINDOW_SUPPRESS_MS
    val ownBoundsRecent = msSinceOwnBoundsMutation in 0L..SNAP_OWN_WINDOW_SUPPRESS_MS
    if (!hasWindowChangesApi) {
        if (ownBoundsRecent) return SnapWindowEventReaction.IGNORE
        return if (ownStructuralRecent) {
            SnapWindowEventReaction.INVALIDATE_KEEP_CACHE
        } else {
            SnapWindowEventReaction.INVALIDATE_AND_CLEAR
        }
    }
    if (hasLifecycleChange) {
        return if (ownStructuralRecent) {
            SnapWindowEventReaction.INVALIDATE_KEEP_CACHE
        } else {
            SnapWindowEventReaction.INVALIDATE_AND_CLEAR
        }
    }
    return if (ownBoundsRecent) {
        SnapWindowEventReaction.IGNORE
    } else {
        SnapWindowEventReaction.INVALIDATE_KEEP_CACHE
    }
}

internal fun isFolderLikeClassName(className: String?): Boolean =
    !className.isNullOrBlank() && className.contains("folder", ignoreCase = true)

internal fun isLauncherPackageName(
    packageName: String?,
    defaultLauncherPackage: String? = null,
): Boolean {
    if (packageName.isNullOrBlank()) return false
    if (!defaultLauncherPackage.isNullOrBlank() && packageName == defaultLauncherPackage) return true
    return packageName.contains("launcher", ignoreCase = true) ||
        packageName.contains(".home", ignoreCase = true) ||
        packageName.contains("lawnchair", ignoreCase = true) ||
        packageName.contains("trebuchet", ignoreCase = true)
}

internal fun isPlainTextClassName(className: String?): Boolean {
    if (className.isNullOrBlank()) return false
    val simple = className.substringAfterLast('.')
    return simple == "TextView" ||
        simple == "EditText" ||
        simple == "AppCompatTextView" ||
        simple == "AppCompatEditText" ||
        simple == "MaterialTextView"
}

internal fun isSliderLikeClassName(className: String?): Boolean {
    if (className.isNullOrBlank()) return false
    val simple = className.substringAfterLast('.').substringAfterLast('$')
    return simple.endsWith("SeekBar") ||
        simple.endsWith("RatingBar") ||
        simple == "Slider" ||
        simple == "RangeSlider" ||
        simple == "MaterialSlider"
}

internal fun isInteractiveWidgetClassName(className: String?): Boolean {
    if (className.isNullOrBlank()) return false
    val simple = className.substringAfterLast('.').substringAfterLast('$')
    return simple.endsWith("Button") ||
        simple.endsWith("CheckBox") ||
        simple.endsWith("Spinner") ||
        simple == "Switch" ||
        simple == "SwitchCompat" ||
        simple == "SwitchMaterial" ||
        simple == "MaterialSwitch" ||
        simple == "CheckedTextView" ||
        simple == "ActionMenuItemView" ||
        simple == "KeyButtonView" ||
        simple == "SoftKeyView" ||
        simple == "TabView" ||
        simple == "NavigationBarItemView" ||
        simple == "BottomNavigationItemView" ||
        simple == "NavigationRailItemView"
}

internal fun isCompactImeKeyRect(rect: SnapRect, density: Float): Boolean {
    if (rect.isEmpty) return false
    val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
    val wDp = rect.width / safeDensity
    val hDp = rect.height / safeDensity
    return min(wDp, hDp) <= SNAP_IME_KEY_MAX_MIN_DIM_DP &&
        max(wDp, hDp) <= SNAP_IME_KEY_MAX_MAX_DIM_DP
}

/**
 * Pure-JVM predicate determining whether an accessibility node represents an interactive target:
 * - Standard clickable / `ACTION_CLICK` / checkable controls;
 * - Interactive sliders/seekbars/rating bars (`ACTION_SET_PROGRESS` or slider className);
 * - Expand/collapse disclosures, selectable items, press-and-hold controls, editable text inputs,
 *   inline `ClickableSpan` text links, and active (selected) Material tab/bottom-nav items;
 * - Touch-driven standard widget classes (`Button`, `Switch`, `Spinner`, `KeyButtonView`, etc.);
 * - Leaf or content-described compound keys inside an IME window (suppressing non-clickable
 *   decorative sub-labels nested inside an already-matched key);
 * - OEM launcher folder containers (`FolderIcon` / `OplusFolderIcon`), labeled focusable launcher
 *   tiles/large folders, and non-text long-clickable interactive tiles.
 */
internal fun isSnapInteractiveNode(
    isClickable: Boolean,
    hasClickAction: Boolean,
    isCheckable: Boolean,
    isLongClickable: Boolean,
    isEditable: Boolean,
    isScrollable: Boolean,
    hasLabel: Boolean,
    isLeaf: Boolean,
    className: String?,
    inImeWindow: Boolean,
    isFocusable: Boolean = false,
    inLauncherWindow: Boolean = false,
    hasSetProgressAction: Boolean = false,
    hasExpandOrCollapseAction: Boolean = false,
    hasPressAndHoldAction: Boolean = false,
    isSelectedTabOrNavItem: Boolean = false,
    hasClickableSpan: Boolean = false,
    hasImeContentDesc: Boolean = false,
    insideInteractiveImeKey: Boolean = false,
): Boolean {
    if (isClickable || hasClickAction || isCheckable) return true
    if (hasSetProgressAction || isSliderLikeClassName(className)) return true
    if (hasExpandOrCollapseAction || hasPressAndHoldAction) return true
    if (isEditable || hasClickableSpan || isSelectedTabOrNavItem) return true
    if (isScrollable) return false
    if (isInteractiveWidgetClassName(className)) return true
    if (isFolderLikeClassName(className)) return true
    if (inImeWindow) {
        if (insideInteractiveImeKey) return false
        if (hasLabel && (isLeaf || hasImeContentDesc)) return true
    }
    if (inLauncherWindow && isFocusable && hasLabel && !isPlainTextClassName(className)) return true
    if (isLongClickable && !isPlainTextClassName(className)) return true
    return false
}

/**
 * Exact 2D union area of axis-aligned rectangles via vertical strip sweep.
 * Prevents double-counting overlapping or nested descendants in wrapper coverage checks
 * and multi-piece window occlusion regions.
 */
internal fun computeRectsUnionArea(rects: List<SnapRect>): Long {
    if (rects.isEmpty()) return 0L
    if (rects.size == 1) return rects[0].area
    val xs = IntArray(rects.size * 2)
    var xi = 0
    for (r in rects) {
        if (r.isEmpty) continue
        xs[xi++] = r.left
        xs[xi++] = r.right
    }
    if (xi < 2) return 0L
    java.util.Arrays.sort(xs, 0, xi)
    val yIntervals = ArrayList<SnapRect>(rects.size)
    var total = 0L
    for (i in 0 until xi - 1) {
        val x0 = xs[i]
        val x1 = xs[i + 1]
        if (x1 <= x0) continue
        yIntervals.clear()
        for (r in rects) {
            if (!r.isEmpty && r.left <= x0 && r.right >= x1) {
                yIntervals.add(r)
            }
        }
        if (yIntervals.isEmpty()) continue
        if (yIntervals.size > 1) {
            yIntervals.sortBy { it.top }
        }
        var coveredY = 0L
        var curTop = yIntervals[0].top
        var curBottom = yIntervals[0].bottom
        for (j in 1 until yIntervals.size) {
            val next = yIntervals[j]
            if (next.top <= curBottom) {
                if (next.bottom > curBottom) curBottom = next.bottom
            } else {
                coveredY += (curBottom - curTop).toLong()
                curTop = next.top
                curBottom = next.bottom
            }
        }
        coveredY += (curBottom - curTop).toLong()
        total += (x1 - x0).toLong() * coveredY
    }
    return total
}

private fun boundingRectOfInteractive(rects: List<SnapRect>, screenW: Int, screenH: Int): SnapRect? {
    val screenArea = if (screenW > 0 && screenH > 0) screenW.toLong() * screenH.toLong() else 0L
    var minL = Int.MAX_VALUE
    var minT = Int.MAX_VALUE
    var maxR = Int.MIN_VALUE
    var maxB = Int.MIN_VALUE
    for (raw in rects) {
        val r = raw.clippedTo(screenW, screenH)
        if (r.isEmpty) continue
        if (screenArea > 0L && r.area * 100L >= screenArea * 70L) continue
        if (r.left < minL) minL = r.left
        if (r.top < minT) minT = r.top
        if (r.right > maxR) maxR = r.right
        if (r.bottom > maxB) maxB = r.bottom
    }
    if (minL >= maxR || minT >= maxB) return null
    return SnapRect(minL, minT, maxR, maxB)
}

/**
 * Computes the exact occlusion rectangles a higher window casts onto lower windows:
 * - Prefers API 33+ exact touchable [regionRects] over outer [windowBounds] when available;
 * - Clamps full-screen IME windows (`>= 85%` screen) down to the tight union of their actual keys
 *   so underlying app controls above the keyboard remain fully targetable;
 * - Prevents unfocused full-screen transparent `TYPE_SYSTEM` HUD overlays (e.g., screen-record pills
 *   or sidebar handles with `< 8` controls) from wiping out the entire app behind them.
 */
internal fun resolveWindowOcclusionRects(
    windowBounds: SnapRect,
    regionRects: List<SnapRect>,
    rawClickables: List<SnapRect>,
    isIme: Boolean,
    isSystem: Boolean,
    isFocusedOrActive: Boolean,
    screenW: Int,
    screenH: Int,
): List<SnapRect> {
    val baseRects = if (regionRects.isNotEmpty()) {
        regionRects.mapNotNull { it.clippedTo(screenW, screenH).takeIf { r -> !r.isEmpty } }
    } else {
        val clipped = windowBounds.clippedTo(screenW, screenH)
        if (clipped.isEmpty) emptyList() else listOf(clipped)
    }
    if (baseRects.isEmpty()) return emptyList()

    val screenArea = if (screenW > 0 && screenH > 0) screenW.toLong() * screenH.toLong() else 0L
    val baseArea = computeRectsUnionArea(baseRects)
    val coversAlmostScreen = screenArea > 0L && baseArea * 100L >= screenArea * 85L

    if (isIme) {
        if (!coversAlmostScreen) return baseRects
        if (rawClickables.isEmpty()) return emptyList()
        val union = boundingRectOfInteractive(rawClickables, screenW, screenH) ?: return emptyList()
        return if (union.area * 100L < screenArea * 80L) listOf(union) else baseRects
    }

    if (rawClickables.isEmpty()) return emptyList()
    if (!isSystem || !coversAlmostScreen || isFocusedOrActive || rawClickables.size >= 8) {
        return baseRects
    }
    return rawClickables.mapNotNull { it.clippedTo(screenW, screenH).takeIf { r -> !r.isEmpty } }
}

/**
 * Merges multi-window scan layers ordered from highest z-layer (topmost) to lowest,
 * occluding lower-window controls covered by higher interactive windows (popups, dialogs, IME).
 */
internal fun buildSnapTargetSnapshotFromWindows(
    windowsTopToBottom: List<SnapWindowLayer>,
    density: Float,
    screenW: Int = 0,
    screenH: Int = 0,
    panelRect: SnapRect? = null,
): SnapTargetSnapshot {
    if (windowsTopToBottom.isEmpty()) return SnapTargetSnapshot.EMPTY
    val merged = ArrayList<SnapRect>(64)
    val occluders = ArrayList<SnapRect>(windowsTopToBottom.size)
    for (layer in windowsTopToBottom) {
        val clippedWin = layer.windowBounds.clippedTo(screenW, screenH)
        for (raw in layer.rawClickables) {
            val rect = raw.clippedTo(screenW, screenH)
            if (rect.isEmpty) continue
            if (isOccludedByHigherWindow(rect, occluders)) continue
            merged.add(rect)
        }
        if (layer.occludesLowerWindows) {
            if (layer.occlusionRects.isNotEmpty()) {
                for (occ in layer.occlusionRects) {
                    val clippedOcc = occ.clippedTo(screenW, screenH)
                    if (!clippedOcc.isEmpty) occluders.add(clippedOcc)
                }
            } else if (!clippedWin.isEmpty) {
                occluders.add(clippedWin)
            }
        }
    }
    return buildSnapTargetSnapshot(
        rawClickables = merged,
        density = density,
        screenW = screenW,
        screenH = screenH,
        panelRect = panelRect,
    )
}

private fun isOccludedByHigherWindow(rect: SnapRect, occluders: List<SnapRect>): Boolean {
    if (occluders.isEmpty() || rect.isEmpty) return false
    val cx = rect.centerX
    val cy = rect.centerY
    for (occ in occluders) {
        if (occ.contains(cx, cy) || rect.overlapArea(occ) * 100L >= rect.area * 50L) {
            return true
        }
    }
    return false
}

/**
 * Filters raw clickable node rectangles into a deterministic, leaf-only, density-aware snapshot:
 * 1. Clips to screen bounds and drops degenerate (< 4 dp), full-screen backdrop (>= 70% area),
 *    and touchpad-panel-occluded controls;
 * 2. Keeps only small/medium leaf clickable targets (pruning clickable parent containers that
 *    wrap smaller clickable controls);
 * 3. Precomputes each target's nearest gap to sibling/neighboring clickables and local clutter count
 *    so adjusting the [AssistSnapConfig] strength slider takes effect instantaneously without rescanning.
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

    val keptRects = ArrayList<SnapRect>(uniqueClickables.size)
    val blockingClickables = ArrayList<SnapRect>(uniqueClickables.size)
    for (rect in uniqueClickables) {
        val wDp = rect.width / safeDensity
        val hDp = rect.height / safeDensity
        val areaDp2 = wDp * hDp
        val tooLargeForHighlight = areaDp2 > SNAP_MAX_HIGHLIGHT_AREA_DP2 || (
            screenArea > 0L && (
                rect.area * 100L >= screenArea * SNAP_MAX_HIGHLIGHT_SCREEN_PERCENT ||
                    (rect.width * 100L >= screenW * 85L && rect.height * 100L >= screenH * 55L)
                )
            )
        // Prune tight layout wrappers / group containers whose exact 2D child union area covers
        // >= 58% of the wrapper, while KEEPING real content cards (e.g., Bilibili / YouTube /
        // X / shopping cards) even when they contain nested thumbnails + avatar + corner actions.
        // Pruned wrappers are also excluded from blockingClickables so rims/padding inside a
        // clickable button wrapper or toolbar container never become edge-capture dead zones.
        var containedChildren: ArrayList<SnapRect>? = null
        for (kept in keptRects) {
            if (rect.containsRect(kept, containTolPx)) {
                val clippedChild = SnapRect(
                    left = max(rect.left, kept.left),
                    top = max(rect.top, kept.top),
                    right = min(rect.right, kept.right),
                    bottom = min(rect.bottom, kept.bottom),
                )
                if (!clippedChild.isEmpty) {
                    if (containedChildren == null) containedChildren = ArrayList(4)
                    containedChildren.add(clippedChild)
                }
            }
        }
        val containedChildArea = if (containedChildren == null) 0L else computeRectsUnionArea(containedChildren)
        if (containedChildArea * 100L >= rect.area * SNAP_WRAPPER_CHILD_COVERAGE_PERCENT) {
            continue
        }
        blockingClickables.add(rect)
        if (!tooLargeForHighlight) {
            keptRects.add(rect)
        }
    }

    if (keptRects.isEmpty()) {
        return SnapTargetSnapshot(emptyList(), blockingClickables)
    }

    val neighborGapPx = SNAP_NEIGHBOR_GAP_DP * safeDensity
    val closeNeighborGapPx = SNAP_CLOSE_NEIGHBOR_GAP_DP * safeDensity
    val targets = ArrayList<SnapTarget>(keptRects.size)
    // Both engines see the same clipped, de-duplicated, visible bounds. The predictor
    // accepts a subset and its stable area sort preserves this ascending order.
    val intentRects = TargetRectSnapshot(min(keptRects.size, TARGET_SNAPSHOT_MAX_COUNT))

    for (i in keptRects.indices) {
        val rect = keptRects[i]
        var nearestGap = Float.POSITIVE_INFINITY
        for (other in blockingClickables) {
            if (other == rect) continue
            if (other.containsRect(rect, containTolPx) || rect.containsRect(other, containTolPx)) continue
            val gap = rect.gapTo(other)
            if (gap < nearestGap) nearestGap = gap
        }

        var neighbors = 0
        var closeNeighbors = 0
        for (j in keptRects.indices) {
            if (i == j) continue
            val other = keptRects[j]
            if (other.containsRect(rect, containTolPx) || rect.containsRect(other, containTolPx)) continue
            val gap = rect.gapTo(other)
            if (gap <= neighborGapPx) {
                neighbors++
                if (gap <= closeNeighborGapPx) closeNeighbors++
            }
        }

        val wDp = rect.width / safeDensity
        val hDp = rect.height / safeDensity
        val minDimDp = min(wDp, hDp)
        val areaDp2 = wDp * hDp
        val dimRamp = smoothRamp(minDimDp, 56f, 200f)
        val areaRamp = smoothRamp(areaDp2, 4_000f, 75_000f)
        val sizeFactor = (1f - 0.85f * max(dimRamp * 0.85f, areaRamp)).coerceIn(0.15f, 1f)
        val neighborClutter = smoothRamp(neighbors.toFloat(), 2f, 7f)
        val tightClutter = smoothRamp(closeNeighbors.toFloat(), 1f, 3f)
        val densityFactor = 1f - 0.90f * max(neighborClutter, tightClutter)
        val edgeCaptureEligible = areaDp2 <= SNAP_MAX_EDGE_CAPTURE_AREA_DP2
        val accepted = intentRects.addRect(
            rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat(),
            safeDensity, screenArea.toFloat(),
        )
        targets.add(
            SnapTarget(
                rect = rect,
                sizeFactor = sizeFactor,
                densityFactor = densityFactor,
                nearestGapPx = nearestGap,
                neighborCount = neighbors,
                edgeCaptureEligible = edgeCaptureEligible,
                intentIndex = if (accepted) intentRects.count - 1 else -1,
            ),
        )
    }

    intentRects.finishBuild()
    return SnapTargetSnapshot(targets, blockingClickables, intentRects)
}

/**
 * Computes the non-overlapping outer capture/click radius for [target] at whitespace point `(x, y)`:
 * bounded by [maxRadiusDp] and strictly `< gapRadiusRatio * (d_target + d_other)` against every
 * non-ancestor clickable control in [allClickables].
 *
 * Unlike a single scalar `nearestGapPx`, touching a sibling on one side (e.g., bottom nav tabs,
 * toolbar icons, or list rows) only guards the shared seam while preserving full capture & click
 * rescue on unobstructed open sides.
 */
internal fun computeDirectionalOuterRadiusPx(
    target: SnapTarget,
    x: Float,
    y: Float,
    maxRadiusDp: Float,
    gapRadiusRatio: Float,
    density: Float,
    allClickables: List<SnapRect>,
): Float {
    if (!target.edgeCaptureEligible || maxRadiusDp <= 0f) return 0f
    val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
    var radius = maxRadiusDp * safeDensity
    val dTarget = target.rect.distanceTo(x, y)
    if (dTarget > radius) return radius
    val containTolPx = (SNAP_CONTAIN_TOLERANCE_DP * safeDensity).toInt().coerceAtLeast(1)
    for (other in allClickables) {
        if (other == target.rect) continue
        if (other.containsRect(target.rect, containTolPx) || target.rect.containsRect(other, containTolPx)) continue
        val dOther = other.distanceTo(x, y)
        val limit = (dTarget + dOther) * gapRadiusRatio
        if (limit < radius) radius = limit
    }
    return radius.coerceAtLeast(0f)
}

/**
 * Computes the local whitespace seam width (in dp) between [target] and the nearest competing
 * non-ancestor clickable control in [allClickables] through point `(x, y)`.
 * Returns `Float.POSITIVE_INFINITY` when no competing sibling exists, so unobstructed open sides
 * of touching tabs retain full pull while tight seams (`<= 6..22 dp`) suppress mutual tug-of-war.
 */
internal fun computeDirectionalSeamWidthDp(
    target: SnapTarget,
    x: Float,
    y: Float,
    density: Float,
    allClickables: List<SnapRect>,
): Float {
    val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
    val dTarget = target.rect.distanceTo(x, y)
    val containTolPx = (SNAP_CONTAIN_TOLERANCE_DP * safeDensity).toInt().coerceAtLeast(1)
    var minOther = Float.POSITIVE_INFINITY
    for (other in allClickables) {
        if (other == target.rect) continue
        if (other.containsRect(target.rect, containTolPx) || target.rect.containsRect(other, containTolPx)) continue
        val dOther = other.distanceTo(x, y)
        if (dOther < minOther) minOther = dOther
    }
    return if (minOther.isFinite()) (dTarget + minOther) / safeDensity else Float.POSITIVE_INFINITY
}

private fun computeCrowdedExitScale(target: SnapTarget, density: Float): Float {
    val gapDp = if (target.nearestGapPx.isFinite()) target.nearestGapPx / density else Float.POSITIVE_INFINITY
    return min(
        smoothRamp(target.densityFactor, 0.35f, 0.90f),
        smoothRamp(gapDp, 4f, 14f),
    )
}

/**
 * Resolves the active/highlighted target at screen coordinate `(x, y)` for [config]:
 * - Always prefers the smallest leaf [SnapTarget] strictly containing `(x, y)`;
 * - If `(x, y)` lies inside any other clickable control (e.g., a large search bar or clickable card),
 *   never steals focus/clicks to a neighboring small icon;
 * - In non-clickable whitespace (when [allowEdgeCapture] is true), selects the closest [SnapTarget]
 *   within its non-overlapping directional outer radius, with mild hysteresis for [previous].
 */
internal fun resolveSnapAim(
    x: Float,
    y: Float,
    density: Float,
    snapshot: SnapTargetSnapshot,
    allowEdgeCapture: Boolean,
    previous: SnapTarget? = null,
    config: AssistSnapConfig = AssistSnapConfig.DEFAULT,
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
    val maxRadiusDp = config.maxOuterRadiusDp
    var bestTarget: SnapTarget? = null
    var bestScore = Float.POSITIVE_INFINITY

    for (target in snapshot.smallTargets) {
        val radius = computeDirectionalOuterRadiusPx(
            target = target,
            x = x,
            y = y,
            maxRadiusDp = maxRadiusDp,
            gapRadiusRatio = config.gapRadiusRatio,
            density = safeDensity,
            allClickables = snapshot.allClickables,
        )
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
 * Predictive mode follows the intent lock during motion. Omnidirectional mode uses
 * geometric capture and can settle on lift. Both use geometry for tap rescue.
 */
internal class MutableSnapAssistState(val predictIntent: Boolean = false) {
    private val predictor = if (predictIntent) TargetIntentPredictor() else null
    private val terminalTracker = if (predictIntent) TerminalIntentTracker() else null
    private val habitLearner = if (predictIntent) SnapHabitLearner() else null
    private val prediction = TargetStepResult()
    private var centeringRect: SnapRect? = null
    private var centeringSec = 0f
    private var appliedCenterFraction = 0f
    private var strokeTravelDp = 0f
    private var strokeId = 0L
    private var hasStrokeMotion = false
    private var lastSnapshot: SnapTargetSnapshot? = null
    private var lastUsedDensity = 1f
    private var lastSensScale = 1f
    private var lastStrokeCursorX = 0f
    private var lastStrokeCursorY = 0f
    private var lastTermEvidence = 0f
    private var lastTermOverride = false
    private var lastTermUsedOutside = false
    private var termOverrideActiveRect: SnapRect? = null
    private var termOverrideStrokeId = -1L
    private var appliedCenterPar = 0f
    private var appliedCenterPerp = 0f
    private var stepOffCenterWeight = 0f
    private var stepSteadyCenterSuppress = 0f
    private var stepSteadyBrakeRelief = 0f
    private var stepRawProjPar = 0f
    private var stepHalfExtentPx = 1f
    private var stepUseLeadGuard = false
    val targetLockBoost: Float
        get() {
            val lockedIdx = lockedTarget?.intentIndex ?: -1
            if (lockedIdx < 0) return 0f
            val pred = predictor
            val predBoost = if (pred != null && pred.lockedIndex == lockedIdx) pred.terminalLockBoost else 0f
            val term = terminalTracker
            val termBoost = if (term != null && term.lockedIndex == lockedIdx && lastTermEvidence > 0f) {
                term.terminalLockBoost
            } else {
                0f
            }
            return max(predBoost, termBoost)
        }
    val insideIntentLock: Boolean
        get() {
            val lockedIdx = lockedTarget?.intentIndex ?: -1
            if (lockedIdx < 0) return false
            val pred = predictor
            val predInside = pred != null && pred.lockedIndex == lockedIdx &&
                pred.insideLockedTarget && pred.lockConfidence >= 0.45f
            val term = terminalTracker
            val termInside = term != null && term.lockedIndex == lockedIdx && lastTermEvidence > 0f &&
                term.insideLocked && term.confidence >= 0.45f
            return predInside || termInside
        }

    var highlightedTarget: SnapTarget? = null
        private set
    var highlightedInside: Boolean = false
        private set
    var lockedTarget: SnapTarget? = null
        private set
    var currentGain: Float = 1f
        private set
    var lastApproachSteerPx: Float = 0f
        private set
    var lastSpeedDpPerSec: Float = 0f
        private set
    var centeredTargetRect: SnapRect? = null
        private set
    var transitSuppression: Float = 0f
        private set
    private var lastEngagedTargetRect: SnapRect? = null
    private var awayTravelPx: Float = 0f
    private var awayTravelTargetRect: SnapRect? = null
    private var releaseSpeedDpPerSec: Float = 0f
    private var hasReleaseSpeed: Boolean = false
    private var touchOriginCaptured: Boolean = false
    private var touchOriginInsideRect: SnapRect? = null

    private fun clearRawRayContext() {
        stepOffCenterWeight = 0f
        stepSteadyCenterSuppress = 0f
        stepSteadyBrakeRelief = 0f
        stepRawProjPar = 0f
        stepHalfExtentPx = 1f
        stepUseLeadGuard = false
    }

    private fun resetCentering() {
        centeringRect = null
        centeringSec = 0f
        appliedCenterFraction = 0f
    }

    fun invalidatePrediction() {
        predictor?.reset()
        terminalTracker?.reset()
        habitLearner?.clearPending()
        strokeTravelDp = 0f
        hasStrokeMotion = false
        lastSnapshot = null
        lastTermEvidence = 0f
        lastTermOverride = false
        lastTermUsedOutside = false
        clearRawRayContext()
        if (predictIntent) {
            resetCentering()
            lockedTarget = null
            centeredTargetRect = null
        }
    }

    fun endTouch(elapsedMs: Long = -1L, canRecordHabit: Boolean = true) {
        val tracker = terminalTracker
        val learner = habitLearner
        if (predictIntent && tracker != null && learner != null) {
            val snap = lastSnapshot
            if (!canRecordHabit) {
                learner.clearPending()
            } else if (hasStrokeMotion && tracker.rawTravelDp > SnapHabitLearner.TAP_DRIFT_DP && snap != null) {
                val endAim = resolveSnapAim(
                    lastStrokeCursorX, lastStrokeCursorY, lastUsedDensity, snap, allowEdgeCapture = false,
                )
                val rawEndedInside = endAim.target != null &&
                    tracker.hasRawAnchor &&
                    endAim.target.rect.contains(tracker.rawX, tracker.rawY)
                learner.onMoveStrokeEnded(
                    strokeId = strokeId,
                    snapshot = snap,
                    target = endAim.target,
                    liftCursorX = lastStrokeCursorX,
                    liftCursorY = lastStrokeCursorY,
                    rawEndedInside = rawEndedInside,
                    travelDp = tracker.rawTravelDp,
                    finishSpeedDp = tracker.rawRecentSpeedDp,
                    finishDecelDpPerSec2 = tracker.rawRecentDecelDpPerSec2,
                    sensScale = lastSensScale,
                    elapsedMs = elapsedMs,
                    lastMoveElapsedMs = tracker.rawLastMoveElapsedMs,
                    canRecord = true,
                )
            }
        }
        predictor?.onStrokeEnd()
        terminalTracker?.onStrokeEnd()
        strokeTravelDp = 0f
        hasStrokeMotion = false
        lastSnapshot = null
        lastTermEvidence = 0f
        lastTermOverride = false
        lastTermUsedOutside = false
        clearRawRayContext()
        if (predictIntent) {
            resetCentering()
            lockedTarget = null
        }
    }

    fun beginTouch() {
        strokeId++
        predictor?.onStrokeStart()
        terminalTracker?.onStrokeStart()
        resetCentering()
        strokeTravelDp = 0f
        hasStrokeMotion = false
        lastSnapshot = null
        lastTermEvidence = 0f
        lastTermOverride = false
        lastTermUsedOutside = false
        clearRawRayContext()
        transitSuppression = 0f
        lastEngagedTargetRect = null
        awayTravelPx = 0f
        awayTravelTargetRect = null
        releaseSpeedDpPerSec = 0f
        hasReleaseSpeed = false
        touchOriginCaptured = false
        touchOriginInsideRect = null
    }

    /** Clears only transient move-to-tap feedback while keeping learned habits (temporary suspend/block). */
    fun clearPendingHabit() {
        habitLearner?.clearPending()
    }

    /** Clears all learned personal habit stats (called when Smart target snap is disabled). */
    fun clearSnapHabit() {
        habitLearner?.resetAll()
    }

    fun loadSnapHabit(snapshot: SnapHabitSnapshot, nowWallMs: Long = 0L) {
        habitLearner?.load(snapshot, nowWallMs)
    }

    fun habitSnapshot(): SnapHabitSnapshot =
        habitLearner?.snapshot() ?: SnapHabitSnapshot.EMPTY

    fun consumeHabitDirty(): Boolean =
        habitLearner?.consumeDirty() ?: false

    fun reset() {
        invalidatePrediction()
        highlightedTarget = null
        highlightedInside = false
        lockedTarget = null
        currentGain = 1f
        lastApproachSteerPx = 0f
        lastSpeedDpPerSec = 0f
        centeredTargetRect = null
        transitSuppression = 0f
        lastEngagedTargetRect = null
        awayTravelPx = 0f
        awayTravelTargetRect = null
        releaseSpeedDpPerSec = 0f
        hasReleaseSpeed = false
        touchOriginCaptured = false
        touchOriginInsideRect = null
    }

    private fun recordTargetEngagement(
        target: SnapTarget,
        dtSec: Float,
        effectiveSpeedDp: Float,
        density: Float,
    ) {
        val prev = lastEngagedTargetRect
        if (prev == null) {
            lastEngagedTargetRect = target.rect
            return
        }
        if (prev != target.rect) {
            val prevGapDp = prev.gapTo(target.rect) / density
            if (prevGapDp <= SNAP_TRANSIT_GAP_DP || target.densityFactor < 0.85f) {
                val bump = when {
                    transitSuppression > 0.10f -> 1f
                    prevGapDp <= SNAP_CLOSE_NEIGHBOR_GAP_DP -> 0.90f
                    else -> 0.75f
                }
                transitSuppression = max(transitSuppression, bump)
            }
            lastEngagedTargetRect = target.rect
        } else if (effectiveSpeedDp < SNAP_TRANSIT_SETTLE_SPEED_DP_PER_SEC && transitSuppression > 0f) {
            transitSuppression *= exp(-dtSec / SNAP_TRANSIT_SETTLE_TAU_SEC)
            if (transitSuppression < 0.02f) transitSuppression = 0f
        }
    }

    private fun decayTransitInWhitespace(x: Float, y: Float, dtSec: Float, density: Float) {
        if (transitSuppression > 0f) {
            transitSuppression *= exp(-dtSec / SNAP_TRANSIT_OPEN_DECAY_TAU_SEC)
            if (transitSuppression < 0.02f) transitSuppression = 0f
        }
        val prev = lastEngagedTargetRect
        if (prev != null && prev.distanceTo(x, y) > SNAP_TRANSIT_CLEAR_DIST_DP * density) {
            lastEngagedTargetRect = null
        }
    }

    private fun pruneCenteredTargetIfExited(
        x: Float,
        y: Float,
        density: Float,
        config: AssistSnapConfig,
        activeRect: SnapRect?,
    ) {
        val latched = centeredTargetRect ?: return
        if (activeRect != null && activeRect != latched) {
            centeredTargetRect = null
            return
        }
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val clearMarginPx = (config.maxOuterRadiusDp.coerceAtLeast(6f) + 2f) * safeDensity
        if (latched.distanceTo(x, y) > clearMarginPx) {
            centeredTargetRect = null
        }
    }

    fun adjustMotion(
        x: Float, y: Float, dx: Float, dy: Float,
        motion: SnapMotion, density: Float, snapshot: SnapTargetSnapshot, config: AssistSnapConfig,
        elapsedMs: Long = -1L,
    ): Pair<Float, Float> = adjustStep(
        x, y, dx, dy, motion.cursorSpeedDpPerSec, motion.ballisticsMultiplier, motion.dtSec,
        density, snapshot, dragging = false, config = config, sensitivity = motion.sensitivity,
        vxDpPerSec = motion.vxDpPerSec, vyDpPerSec = motion.vyDpPerSec, tremorConfidence = motion.tremorConfidence,
        allowCenter = motion.allowCenter, elapsedMs = elapsedMs,
    )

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
        config: AssistSnapConfig = AssistSnapConfig.DEFAULT,
        sensitivity: Float = SNAP_BASELINE_SENSITIVITY,
        vxDpPerSec: Float = Float.NaN,
        vyDpPerSec: Float = Float.NaN,
        tremorConfidence: Float = 0f,
        allowCenter: Boolean = true,
        elapsedMs: Long = -1L,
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
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val sensScale = computeSnapSensitivitySpeedScale(sensitivity)
        val speedDp = if (cursorSpeedDpPerSec.isFinite()) {
            (cursorSpeedDpPerSec / sensScale).coerceAtLeast(0f)
        } else {
            0f
        }
        lastSpeedDpPerSec = speedDp
        val stepLenRaw = hypot(dx, dy)
        // Normalize stroke travel by sensScale to match instSpeedDp so high-sensitivity micro-moves aren't classified as long strokes.
        val rawStepNormDp = stepLenRaw / (safeDensity * sensScale)
        if (predictIntent) strokeTravelDp += rawStepNormDp
        val safeDt = if (dtSec.isFinite()) dtSec.coerceIn(0.001f, 0.1f) else 0.016f
        val instSpeedDp = rawStepNormDp / safeDt
        if (!hasReleaseSpeed) {
            releaseSpeedDpPerSec = speedDp
            hasReleaseSpeed = true
        } else if (instSpeedDp < releaseSpeedDpPerSec) {
            val targetSpeed = min(speedDp, instSpeedDp)
            val decayAlpha = computeVrrEmaAlpha(safeDt, SNAP_RELEASE_DECEL_TAU_SEC)
            releaseSpeedDpPerSec += (targetSpeed - releaseSpeedDpPerSec) * decayAlpha
        } else {
            releaseSpeedDpPerSec = speedDp
        }
        val effectiveSpeedDp = releaseSpeedDpPerSec
        val speedWeight = 1f - smoothRamp(effectiveSpeedDp, config.speedFullDpPerSec, config.speedCutoffDpPerSec)
        val minGainAllowed = (1f - config.maxInsideBrake * speedWeight).coerceIn(0f, 1f)
        if (termOverrideStrokeId != strokeId || lastSnapshot == null) {
            termOverrideActiveRect = null
            termOverrideStrokeId = strokeId
        }
        lastTermEvidence = 0f
        lastTermOverride = false
        lastTermUsedOutside = false
        clearRawRayContext()

        val tracker = terminalTracker
        val basePredictor = predictor
        val habit = habitLearner?.modifiers
        if (predictIntent && tracker != null && basePredictor != null && habit != null) {
            if (strokeId == 0L) strokeId = 1L
            lastSnapshot = snapshot
            lastUsedDensity = safeDensity
            lastSensScale = sensScale
            if (stepLenRaw > 1e-5f) {
                hasStrokeMotion = true
                habitLearner?.onCursorMoved(x, y, safeDensity)
                tracker.step(
                    cursorX = x,
                    cursorY = y,
                    rawDxPx = dx,
                    rawDyPx = dy,
                    dtSec = safeDt,
                    density = safeDensity,
                    sensScale = sensScale,
                    snapshot = snapshot.intentRects,
                    snapTargets = snapshot.intentTargets,
                    basePredictor = basePredictor,
                    centeredTargetRect = centeredTargetRect,
                    transitSuppression = transitSuppression,
                    habit = habit,
                    tremorConfidence = tremorConfidence,
                    elapsedMs = elapsedMs,
                    enabled = config.snapEnabled,
                )
            } else {
                tracker.onStationary()
            }
        }
        val termEvidence = if (config.snapEnabled && tracker != null) tracker.evidence else 0f
        val termIdx = if (tracker != null) tracker.lockedIndex else -1

        val motionAim = if (predictor != null) {
            // Apply one adaptive range to all motion effects, including lateral steering
            // inside the predictor. Hover and tap rescue retain their geometric limits.
            val baseRadius = if (config.snapEnabled && speedWeight > 0f) config.maxOuterRadiusDp else 0f
            predictor.step(
                x, y, dx, dy, vxDpPerSec, vyDpPerSec, safeDt, safeDensity, snapshot.intentRects,
                tremorConfidence, prediction, snapTargets = snapshot.intentTargets, baseRadiusDp = baseRadius,
                steerScale = (config.strengthPercent / AssistSnapConfig.DEFAULT_STRENGTH.toFloat()) *
                    (1f - transitSuppression) * speedWeight,
                outsideBrake = 0.20f * config.maxInsideBrake * speedWeight,
            )
            // A zero step can briefly preserve an inside lock during a tremor reversal.
            val selected = snapshot.intentTargets.getOrNull(predictor.lockedIndex)
            val inside = selected?.rect?.contains(x, y) == true
            val inRange = selected != null && (inside || (prediction.radiusDp > 0f &&
                selected.rect.distanceTo(x, y) <= prediction.radiusDp * safeDensity))
            val baseAccepted = inRange && speedWeight > 0f && (config.snapEnabled || config.maxInsideBrake > 0f)
            if (baseAccepted && selected != null) {
                termOverrideActiveRect = null
                if (tracker != null && habit != null && config.snapEnabled &&
                    termIdx == predictor.lockedIndex
                ) {
                    val canBoostEvidence = inside &&
                        tracker.rawInsideLocked &&
                        tracker.stopInsideWithMargin &&
                        !tracker.requiresDualAgreement &&
                        !tracker.recentlyTurned &&
                        !tracker.hadSharpTurn &&
                        transitSuppression < 0.05f &&
                        predictor.lockConfidence >= 0.6f &&
                        termEvidence >= TERMINAL_BLEND_MIN_EVIDENCE
                    val effectiveEvidence = if (canBoostEvidence) {
                        min(1f, termEvidence + 0.15f * (1f - smoothRamp(effectiveSpeedDp, 80f, 135f)))
                    } else {
                        termEvidence
                    }
                    val dualOk = predictor.lockConfidence >= 0.45f &&
                        tracker.stopInsideWithMargin && (
                            !tracker.requiresDualAgreement ||
                                (inside && tracker.rawInsideLocked)
                            )
                    if (effectiveEvidence >= TERMINAL_ACTIVE_MIN_EVIDENCE && dualOk) {
                        prediction.blendTerminalBoost(selected, safeDensity, effectiveEvidence, habit)
                        lastTermEvidence = effectiveEvidence
                        lastTermUsedOutside = !inside
                    }
                }
                SnapAimResult(selected, inside)
            } else if (tracker != null && habit != null && config.snapEnabled &&
                termIdx >= 0 && termEvidence >= TERMINAL_OVERRIDE_MIN_EVIDENCE &&
                tracker.isUnambiguous &&
                !tracker.requiresDualAgreement &&
                !tracker.recentlyTurned &&
                tracker.stopInsideWithMargin &&
                (predictor.lockedIndex < 0 || predictor.lockedIndex == termIdx)
            ) {
                val termTarget = snapshot.intentTargets.getOrNull(termIdx)
                val speedAllowsOverride = effectiveSpeedDp >= 265f ||
                    (termTarget != null && termOverrideActiveRect == termTarget.rect)
                if (speedAllowsOverride && termTarget != null &&
                    termTarget.edgeCaptureEligible && termTarget.rect != centeredTargetRect
                ) {
                    prediction.applyTerminalResponse(
                        target = termTarget,
                        baseRadiusDp = config.maxOuterRadiusDp,
                        density = safeDensity,
                        termConfidence = tracker.confidence,
                        termHoming = tracker.homing,
                        termRetention = tracker.retention,
                        termStability = tracker.stability,
                        speedDpPerSec = effectiveSpeedDp,
                        habit = habit,
                    )
                    val termInside = termTarget.rect.contains(x, y)
                    val termDistPx = termTarget.rect.distanceTo(x, y)
                    val termInRange = termInside || (prediction.radiusDp > 0f &&
                        termDistPx <= prediction.radiusDp * safeDensity)
                    if (termInRange) {
                        val termGain = if (!termInside) {
                            val halfDimDp = 0.5f * min(termTarget.rect.width, termTarget.rect.height) / safeDensity
                            val distDp = termDistPx / safeDensity
                            val predOverCenter = (tracker.stopDistDp - (distDp + halfDimDp)).coerceAtLeast(0f)
                            val overScale = smoothRamp(predOverCenter, 2f, 20f)
                            val nearScale = 1f - smoothRamp(distDp, 8f, 22f)
                            (1f - 0.12f * config.maxInsideBrake * termEvidence * overScale * nearScale *
                                prediction.brakeWeight).coerceIn(0.88f, 1f)
                        } else {
                            1f
                        }
                        prediction.dx = dx * termGain
                        prediction.dy = dy * termGain
                        prediction.gainApplied = termGain
                        prediction.lockedIndex = termIdx
                        prediction.insideLocked = termInside
                        lastTermEvidence = termEvidence
                        lastTermOverride = true
                        lastTermUsedOutside = !termInside
                        termOverrideActiveRect = termTarget.rect
                        SnapAimResult(termTarget, termInside)
                    } else {
                        termOverrideActiveRect = null
                        prediction.setPassthrough(dx, dy)
                        SnapAimResult(null, false)
                    }
                } else {
                    termOverrideActiveRect = null
                    prediction.setPassthrough(dx, dy)
                    SnapAimResult(null, false)
                }
            } else {
                termOverrideActiveRect = null
                prediction.setPassthrough(dx, dy)
                SnapAimResult(null, false)
            }
        } else {
            resolveSnapAim(x, y, safeDensity, snapshot, allowEdgeCapture = false,
                previous = lockedTarget ?: highlightedTarget, config = config)
        }
        val termSpeedFloor = if (config.snapEnabled && lastTermEvidence >= TERMINAL_ACTIVE_MIN_EVIDENCE) {
            lastTermEvidence * (0.45f + 0.55f * (1f - smoothRamp(effectiveSpeedDp, 220f, 520f)))
        } else {
            0f
        }
        val effSpeedWeight = max(speedWeight, termSpeedFloor)
        val effMinGainAllowed = (1f - config.maxInsideBrake * effSpeedWeight).coerceIn(0f, 1f)
        val candidate = motionAim.target
        val currentInsideRect = if (motionAim.inside) candidate?.rect else null
        if (!touchOriginCaptured) {
            touchOriginCaptured = true
            touchOriginInsideRect = currentInsideRect
        } else if (touchOriginInsideRect != null && currentInsideRect != touchOriginInsideRect) {
            touchOriginInsideRect = null
        }

        val bypassHighSpeedHide = predictIntent && config.snapEnabled && lastTermOverride
        if (!bypassHighSpeedHide && effectiveSpeedDp > config.highlightHideSpeedDpPerSec) {
            resetCentering()
            pruneCenteredTargetIfExited(x, y, safeDensity, config, activeRect = currentInsideRect)
            if (currentInsideRect != null) {
                lastEngagedTargetRect = currentInsideRect
            } else {
                decayTransitInWhitespace(x, y, safeDt, safeDensity)
            }
            awayTravelPx = 0f
            awayTravelTargetRect = null
            highlightedTarget = null
            highlightedInside = false
            lockedTarget = null
            releaseGain(safeDt, minGainAllowed)
            val outX = dx * currentGain
            val outY = dy * currentGain
            lastStrokeCursorX = x + outX
            lastStrokeCursorY = y + outY
            terminalTracker?.notifyAssistedStepEnd(lastStrokeCursorX, lastStrokeCursorY)
            return outX to outY
        }

        var stepX: Float
        var stepY: Float
        var appliedGuidance = false
        if (predictIntent && config.snapEnabled && candidate != null && tracker != null) {
            evaluateRawRayContext(
                target = candidate,
                rawDx = dx,
                rawDy = dy,
                stepLenRaw = stepLenRaw,
                density = safeDensity,
                tracker = tracker,
                termActive = lastTermEvidence >= TERMINAL_ACTIVE_MIN_EVIDENCE,
            )
        }
        if (candidate != null && motionAim.inside) {
            val target = candidate
            val aimWeight = if (predictIntent) prediction.assistance else 1f
            // A tremor reversal can have a zero-length step while the predictor briefly holds its lock.
            val holding = stepLenRaw <= 1e-5f && predictor?.insideLockedTarget == true &&
                predictor.lockedIndex == target.intentIndex && (config.snapEnabled || config.maxInsideBrake > 0f)
            lockedTarget = if (aimWeight > 0f || holding) target else null
            pruneCenteredTargetIfExited(x, y, safeDensity, config, activeRect = target.rect)
            recordTargetEngagement(target, safeDt, effectiveSpeedDp, safeDensity)
            val stepLen = stepLenRaw
            val (anchorX, anchorY) = target.rect.centerSnapPoint(x, y, safeDensity)
            val toAnchorX = anchorX - x
            val toAnchorY = anchorY - y
            val toAnchorDist = hypot(toAnchorX, toAnchorY)
            val centerArrivalPx = min(
                SNAP_CENTER_ARRIVAL_MAX_DP * safeDensity,
                min(target.rect.width, target.rect.height) * 0.22f,
            )
            if (config.snapEnabled && target.edgeCaptureEligible) {
                if (awayTravelTargetRect != target.rect) {
                    awayTravelTargetRect = target.rect
                    awayTravelPx = 0f
                }
                // Only latch snap-once during motion when this touch STARTED already inside this target
                // and the user deliberately pushes away from center (e.g., corner re-aim inside a large
                // folder or pushing outward toward the rim). Never latch merely because an incoming
                // stroke grazed near center or slightly overshot the midline of a button/row.
                if (touchOriginInsideRect == target.rect) {
                    val motionDotToAnchor = if (stepLen > 1e-4f && toAnchorDist > 1e-3f) {
                        (dx * toAnchorX + dy * toAnchorY) / (stepLen * toAnchorDist)
                    } else {
                        0f
                    }
                    if (motionDotToAnchor < -0.20f) {
                        awayTravelPx += stepLen
                        if (awayTravelPx >= SNAP_AWAY_LATCH_DP * safeDensity) {
                            centeredTargetRect = target.rect
                        }
                    } else if (motionDotToAnchor > 0.25f) {
                        awayTravelPx = 0f
                    }
                } else {
                    awayTravelPx = 0f
                }
            }
            val alreadyCentered = config.snapEnabled && centeredTargetRect == target.rect
            val brakeDensityFactor = 0.74f + 0.26f * target.densityFactor
            val transitBrakeScale = 1f - SNAP_TRANSIT_BRAKE_RELIEF * transitSuppression
            val desiredGain = if (config.maxInsideBrake > 0f && effSpeedWeight > 0.001f) {
                val centeredBrakeScale = if (alreadyCentered) SNAP_CENTERED_BRAKE_SCALE else 1f
                val brakeWeight = if (predictIntent) prediction.brakeWeight else 1f
                val brake = config.maxInsideBrake * brakeWeight * aimWeight *
                    target.sizeFactor *
                    brakeDensityFactor *
                    effSpeedWeight *
                    centeredBrakeScale *
                    transitBrakeScale *
                    (1f - stepSteadyBrakeRelief)
                val rawTargetGain = (1f - brake).coerceIn(1f - config.maxInsideBrake, 1f)
                val safeBallistics = if (ballisticsMultiplier.isFinite() && ballisticsMultiplier > 0.05f) {
                    ballisticsMultiplier
                } else {
                    1f
                }
                if (safeBallistics < 1f) {
                    val mudFloor = max(0.20f, (1f - config.maxInsideBrake) * 0.55f)
                    if (safeBallistics <= mudFloor) {
                        1f
                    } else {
                        val contrastCombined = max(mudFloor, safeBallistics * (1f - brake * 0.45f))
                        val floorCombined = min(rawTargetGain, contrastCombined)
                        (floorCombined / safeBallistics).coerceIn(rawTargetGain, 1f)
                    }
                } else {
                    rawTargetGain
                }
            } else {
                1f
            }
            // The predictor already smooths confidence. Drop braking immediately on an escape.
            if (predictIntent) currentGain = desiredGain else stepGain(desiredGain, safeDt, effMinGainAllowed)
            stepX = dx * currentGain
            stepY = dy * currentGain

            val transitPullScale = (1f - transitSuppression).coerceIn(0f, 1f)
            if (config.snapEnabled &&
                (!predictIntent || dx * toAnchorX + dy * toAnchorY > 0f) &&
                aimWeight > 0f &&
                !alreadyCentered &&
                target.edgeCaptureEligible &&
                effSpeedWeight > 0.001f &&
                transitPullScale > 0.001f &&
                stepLen > 1e-4f &&
                toAnchorDist > centerArrivalPx
            ) {
                // Center-seeking pull inside compact targets:
                // - Full omnidirectional pull on isolated targets BEFORE first center snap (!alreadyCentered);
                // - Suppresses backward exit tug & multi-target transit tug-of-war in crowded layouts;
                // - Capped by finger stepLen so large targets (e.g. 2x2 folders) never overpower the user.
                val remX = anchorX - (x + stepX)
                val remY = anchorY - (y + stepY)
                val remDist = hypot(remX, remY)
                if (remDist > 1e-3f) {
                    val motionDotToAnchor = (dx * toAnchorX + dy * toAnchorY) / (stepLen * toAnchorDist)
                    val crowdExit = computeCrowdedExitScale(target, safeDensity)
                    val dirScale = if (motionDotToAnchor >= 0f) {
                        1f
                    } else {
                        1f - (1f - crowdExit) * smoothRamp(-motionDotToAnchor, 0f, 0.25f)
                    }
                    val strengthFactor = sqrt(config.strengthPercent / 100f)
                    val pullWeight = if (predictIntent) prediction.pullWeight else 1f
                    // Only fully suppress ordinary inside steering after brief steady-cruise evidence accrues.
                    val insideSteerRatio = 0.75f * strengthFactor * effSpeedWeight * aimWeight * pullWeight *
                        target.sizeFactor * target.densityFactor * dirScale * transitPullScale *
                        (1f - stepSteadyCenterSuppress * smoothRamp(tracker?.rawSteadyCruiseSec ?: 0f, 0.016f, 0.048f))
                    val pullMag = min(stepLen * insideSteerRatio, remDist * 0.40f)
                    if (pullMag > 0f) {
                        stepX += (remX / remDist) * pullMag
                        stepY += (remY / remDist) * pullMag
                        if (predictIntent) {
                            // Steer without adding speed back along the approach direction.
                            val limit = stepLen * currentGain
                            val length = hypot(stepX, stepY)
                            if (length > limit) {
                                stepX *= limit / length
                                stepY *= limit / length
                            }
                        }
                        appliedGuidance = true
                    }
                }
            }
        } else if (predictIntent) {
            // Keep the predictor's small lateral correction while acquiring the target.
            awayTravelPx = 0f
            awayTravelTargetRect = null
            pruneCenteredTargetIfExited(x, y, safeDensity, config, activeRect = null)
            val engaged = candidate != null && prediction.assistance > 0f && config.snapEnabled
            lockedTarget = if (engaged) candidate else null
            if (engaged) {
                recordTargetEngagement(candidate, safeDt, effectiveSpeedDp, safeDensity)
            } else {
                decayTransitInWhitespace(x, y, safeDt, safeDensity)
            }
            currentGain = prediction.gainApplied
            stepX = prediction.dx
            stepY = prediction.dy
            lastApproachSteerPx = hypot(stepX - dx * currentGain, stepY - dy * currentGain)
        } else {
            // 2. Outside targets: release any inside braking immediately.
            awayTravelPx = 0f
            awayTravelTargetRect = null
            pruneCenteredTargetIfExited(x, y, safeDensity, config, activeRect = null)
            releaseGain(safeDt, minGainAllowed)
            stepX = dx * currentGain
            stepY = dy * currentGain

            // Omnidirectional center-snap magnetic bend + proportional pull across all yaw angles (0..360 deg),
            // smoothly suppressed in narrow seams and during multi-target dense-area transit to prevent tug-of-war.
            val st = config.strengthPercent / 100f
            val effectiveMaxSteer = config.maxApproachSteer
            val effectiveMaxBend = 0.65f * st
            var engagedExteriorTarget = false
            if (effectiveMaxSteer > 0f && config.outerSnapEnabled && speedWeight > 0.001f) {
                val stepLen = hypot(stepX, stepY)
                if (stepLen > 1e-4f) {
                    val approachAim = resolveSnapAim(
                        x = x,
                        y = y,
                        density = safeDensity,
                        snapshot = snapshot,
                        allowEdgeCapture = true,
                        previous = lockedTarget ?: highlightedTarget,
                        config = config,
                    )
                    val target = approachAim.target
                    if (target != null && !approachAim.inside) {
                        engagedExteriorTarget = true
                        recordTargetEngagement(target, safeDt, effectiveSpeedDp, safeDensity)
                        val (anchorX, anchorY) = target.rect.centerSnapPoint(x, y, safeDensity)
                        val toAnchorX = anchorX - x
                        val toAnchorY = anchorY - y
                        val toAnchorDist = hypot(toAnchorX, toAnchorY)
                        if (toAnchorDist > 1e-3f) {
                            lockedTarget = target
                            val ux = toAnchorX / toAnchorDist
                            val uy = toAnchorY / toAnchorDist
                            val radius = computeDirectionalOuterRadiusPx(
                                target = target,
                                x = x,
                                y = y,
                                maxRadiusDp = config.maxOuterRadiusDp,
                                gapRadiusRatio = config.gapRadiusRatio,
                                density = safeDensity,
                                allClickables = snapshot.allClickables,
                            ).coerceAtLeast(1f)
                            val seamWidthDp = computeDirectionalSeamWidthDp(
                                target = target,
                                x = x,
                                y = y,
                                density = safeDensity,
                                allClickables = snapshot.allClickables,
                            )
                            val seamFactor = smoothRamp(seamWidthDp, SNAP_SEAM_SILENCE_DP, SNAP_SEAM_FULL_DP)
                            val dist = target.rect.distanceTo(x, y)
                            val prox = (1f - dist / radius).coerceIn(0f, 1f)
                            val proxCurve = smoothRamp(prox, 0f, 0.25f) * (0.65f + 0.35f * prox)
                            val centeredSteerScale = if (target.rect == centeredTargetRect) {
                                SNAP_CENTERED_STEER_SCALE
                            } else {
                                1f
                            }
                            val transitPullScale = (1f - transitSuppression).coerceIn(0f, 1f)
                            // Singularity-free radial/tangential decomposition across all 360 deg:
                            // damps tangential fly-by velocity, redirects it toward the center anchor, and
                            // applies omnidirectional magnetic pull without 180 deg flip discontinuities
                            // or >100% radial reversal traps on a target's outer edge.
                            val vPar = stepX * ux + stepY * uy
                            val exitScale = if (vPar < 0f) computeCrowdedExitScale(target, safeDensity) else 1f
                            val commonScale = target.sizeFactor *
                                target.densityFactor *
                                speedWeight *
                                proxCurve *
                                seamFactor *
                                centeredSteerScale *
                                transitPullScale *
                                exitScale
                            val vPerpX = stepX - vPar * ux
                            val vPerpY = stepY - vPar * uy
                            val vPerpLen = hypot(vPerpX, vPerpY)
                            val bendFrac = (effectiveMaxBend * commonScale).coerceIn(0f, 0.75f)
                            val steerRatio = effectiveMaxSteer * commonScale
                            val rawPull = stepLen * steerRatio + vPerpLen * bendFrac
                            val pullCap = if (vPar < 0f) {
                                min(
                                    rawPull,
                                    (-vPar) * SNAP_MAX_OPPOSING_RADIAL_DRAG +
                                        (stepLen + vPar) * (steerRatio + bendFrac),
                                )
                            } else {
                                rawPull
                            }
                            val pullMag = min(pullCap, toAnchorDist * 0.70f)
                            stepX = (vPar + pullMag) * ux + vPerpX * (1f - bendFrac)
                            stepY = (vPar + pullMag) * uy + vPerpY * (1f - bendFrac)
                            if (pullMag > 0f || bendFrac > 0f) {
                                appliedGuidance = true
                            }
                        }
                    } else {
                        lockedTarget = null
                    }
                }
            } else {
                lockedTarget = null
            }
            if (!engagedExteriorTarget) {
                decayTransitInWhitespace(x, y, safeDt, safeDensity)
            }
        }

        // Guarantee net displacement along the raw input direction retains at least
        // (1 - SNAP_MAX_OPPOSING_RADIAL_DRAG) of the unbraked finger step for both inside
        // and outside guidance, adding back only the parallel deficit while keeping perpendicular pull.
        if (appliedGuidance && stepLenRaw > 1e-4f) {
            val baseStepX = dx * currentGain
            val baseStepY = dy * currentGain
            val invStepLen = 1f / stepLenRaw
            val dirX = dx * invStepLen
            val dirY = dy * invStepLen
            val fwdProj = stepX * dirX + stepY * dirY
            val minFwdProj = stepLenRaw * (1f - SNAP_MAX_OPPOSING_RADIAL_DRAG)
            if (fwdProj < minFwdProj) {
                val corr = minFwdProj - fwdProj
                stepX += corr * dirX
                stepY += corr * dirY
            }
            lastApproachSteerPx = hypot(stepX - baseStepX, stepY - baseStepY)
        }

        // Center only on MOVE, so the pull cannot outlive the stroke or race a rescan.
        if (predictIntent) {
            val target = lockedTarget
            val moveSpeedDp = max(effectiveSpeedDp, instSpeedDp)
            val habitMods = habitLearner?.modifiers
            val baseCenterScale = if (target != null) computeCenterMotionScale(target, moveSpeedDp, safeDensity) else 0f
            val termActive = lastTermEvidence >= TERMINAL_ACTIVE_MIN_EVIDENCE
            val termCenterScale = if (termActive) {
                val zoneScale = if (lastTermUsedOutside) TERMINAL_OUTSIDE_CENTER_SCALE else 1f
                smoothRamp(lastTermEvidence, TERMINAL_BLEND_MIN_EVIDENCE, 0.72f) * zoneScale
            } else {
                0f
            }
            val rawCenterScale = max(baseCenterScale, termCenterScale).coerceIn(0f, 1.0f)
            val centerScale = (rawCenterScale * (1f - stepSteadyCenterSuppress)).coerceIn(0f, 1.0f)
            val minCenterFraction = if (termActive) 0.16f else 0.20f
            val speedGateOk = moveSpeedDp <= config.speedFullDpPerSec || termActive
            if (allowCenter && target != null && config.snapEnabled && target.edgeCaptureEligible &&
                target.rect != centeredTargetRect && prediction.confidence >= 0.45f &&
                prediction.assistance > 0.05f && prediction.centerFraction > minCenterFraction &&
                transitSuppression < 0.60f && centerScale > 0.02f &&
                speedGateOk
            ) {
                val (ax, ay) = target.rect.centerSnapPoint(x + stepX, y + stepY, safeDensity)
                val remX = ax - (x + stepX)
                val remY = ay - (y + stepY)
                val termTracker = terminalTracker
                val useLeadAware = stepLenRaw > 1e-4f && termTracker != null && termTracker.hasRawAnchor &&
                    (termActive || stepUseLeadGuard)
                val confirmScale = (if (termActive) 1f - smoothRamp(lastTermEvidence, 0.25f, 0.70f) else 1f) *
                    (habitMods?.confirmTimeScale ?: 1f)
                val centerSpeedScale = habitMods?.centerSpeedScale ?: 1f
                if (useLeadAware && termTracker != null) {
                    val invStep = 1f / stepLenRaw
                    val rdx = dx * invStep
                    val rdy = dy * invStep
                    val sdx = termTracker.approachDirX
                    val sdy = termTracker.approachDirY
                    val sMag = hypot(sdx, sdy)
                    val ux = if (sMag > 1e-4f) sdx / sMag else rdx
                    val uy = if (sMag > 1e-4f) sdy / sMag else rdy
                    val px = -uy
                    val py = ux
                    val rawRemPar = remX * ux + remY * uy
                    val rawRemPerp = remX * px + remY * py
                    val stopDistPx = if (termActive) termTracker.stopDistDp * safeDensity else 0f
                    val insideNow = target.rect.contains(x, y)
                    val conservativeTerm = termTracker.requiresDualAgreement ||
                        termTracker.recentlyTurned ||
                        termTracker.hadSharpTurn ||
                        transitSuppression > 0.05f
                    val estRemainPx = if (insideNow) {
                        stopDistPx * currentGain
                    } else {
                        val edgeDistPx = target.rect.distanceTo(x, y)
                        edgeDistPx * currentGain + max(0f, stopDistPx - edgeDistPx) * 0.30f
                    }
                    // Converge longitudinal margin and lateral offset independently so early
                    // lateral centering never consumes the longitudinal budget; in crowded,
                    // neighbor, transit, or turning contexts center laterally without extra forward push.
                    // For slow off-center approaches with weak stop estimates, fix lateral offset first
                    // and hold back longitudinal lead until the unassisted projection nears center.
                    val adjPar = if (conservativeTerm) {
                        0f
                    } else if (stepUseLeadGuard) {
                        val rawLeadRatio = (stepRawProjPar / stepHalfExtentPx).coerceIn(0f, 1f)
                        val parHold = smoothRamp(rawLeadRatio, LEAD_GUARD_RELEASE_LOW, LEAD_GUARD_RELEASE_HIGH) *
                            stepOffCenterWeight
                        val allowedRemPar = max(
                            max(0f, stepRawProjPar),
                            max(0f, rawRemPar) * parHold,
                        )
                        max(0f, rawRemPar - allowedRemPar)
                    } else {
                        max(0f, rawRemPar - estRemainPx)
                    }
                    val maxLatPar = 0.35f * min(target.rect.width, target.rect.height)
                    val approaching = dx * (ax - x) + dy * (ay - y) > 0f ||
                        (insideNow && rawRemPar > -maxLatPar && abs(rawRemPerp) > 0.2f * safeDensity)
                    if (approaching) {
                        val arriveDistPx = hypot(remX, remY)
                        val goal = prepareCenterPull(
                            target.rect, safeDt, config, centerScale, confirmScale, centerSpeedScale,
                        )
                        val dtSafe = min(safeDt, INTENT_CONFIRM_SEC)
                        val maxStep = prediction.centerSpeedDpPerSec * safeDensity * dtSafe
                        var perpFrac = computeCenterAxisFraction(abs(rawRemPerp), goal, maxStep, appliedCenterPerp)
                        var perpStep = rawRemPerp * perpFrac
                        var parFrac: Float
                        var parStep: Float
                        if (stepUseLeadGuard) {
                            // Spend longitudinal progress only in proportion to the actual distance closed
                            // so lead-limited early frames never exhaust appliedCenterPar prematurely.
                            val parRoom = 1f - appliedCenterPar
                            val parMaxByGoal = if (goal > appliedCenterPar && parRoom > 0f && rawRemPar > 1e-4f) {
                                rawRemPar * ((goal - appliedCenterPar) / parRoom)
                            } else {
                                0f
                            }
                            parStep = min(min(adjPar, parMaxByGoal), maxStep)
                            parFrac = if (rawRemPar > 1e-4f) parStep / rawRemPar else 0f
                        } else {
                            parFrac = computeCenterAxisFraction(adjPar, goal, maxStep, appliedCenterPar)
                            parStep = adjPar * parFrac
                        }
                        val totalMove = hypot(parStep, perpStep)
                        if (totalMove > maxStep && totalMove > 1e-4f) {
                            val budgetScale = maxStep / totalMove
                            parStep *= budgetScale
                            perpStep *= budgetScale
                            parFrac *= budgetScale
                            perpFrac *= budgetScale
                        }
                        if (parFrac > 0f) appliedCenterPar += (1f - appliedCenterPar) * parFrac
                        if (perpFrac > 0f) appliedCenterPerp += (1f - appliedCenterPerp) * perpFrac
                        appliedCenterFraction = min(appliedCenterPar, appliedCenterPerp)
                        val parDone = adjPar <= 1e-4f || appliedCenterPar >= goal - 1e-4f
                        val perpDone = abs(rawRemPerp) <= 1e-4f || appliedCenterPerp >= goal - 1e-4f
                        // Allow faster users to release braking earlier only while forward distance to center remains.
                        val baseReleasePx = SNAP_CENTER_ARRIVAL_MAX_DP * 0.45f * safeDensity
                        val forwardRoomPx = rawRemPar.coerceIn(0f, baseReleasePx)
                        val releaseTravelPx = baseReleasePx + forwardRoomPx * smoothRamp(centerSpeedScale, 1f, 1.4f)
                        val stopOrRawNearCenter = if (stepUseLeadGuard) {
                            insideNow && stepRawProjPar <= releaseTravelPx
                        } else {
                            stopDistPx <= releaseTravelPx
                        }
                        if (!conservativeTerm &&
                            stopOrRawNearCenter &&
                            arriveDistPx <= SNAP_CENTER_ARRIVAL_MAX_DP * safeDensity &&
                            !lastTermUsedOutside &&
                            centerScale >= 0.75f &&
                            centeringSec >= goalEndSec(confirmScale, centerSpeedScale) &&
                            parDone && perpDone
                        ) {
                            centeredTargetRect = target.rect
                        }
                        var pStepX = px * perpStep
                        var pStepY = py * perpStep
                        // Remove any forward projection of lateral centering along the noisy/curving raw step.
                        val pFwdRaw = pStepX * rdx + pStepY * rdy
                        if (pFwdRaw > 0f && rdx * ux + rdy * uy > 0f) {
                            pStepX -= pFwdRaw * rdx
                            pStepY -= pFwdRaw * rdy
                        }
                        stepX += ux * parStep + pStepX
                        stepY += uy * parStep + pStepY
                        lastApproachSteerPx = hypot(stepX - dx * currentGain, stepY - dy * currentGain)
                    } else {
                        resetCentering()
                    }
                } else if (!termActive && !stepUseLeadGuard && dx * (ax - x) + dy * (ay - y) > 0f) {
                    val fraction = advanceCenterPull(
                        target.rect, hypot(remX, remY), safeDt, safeDensity, config, centerScale,
                        confirmScale, centerSpeedScale,
                    )
                    stepX += remX * fraction
                    stepY += remY * fraction
                    lastApproachSteerPx = hypot(stepX - dx * currentGain, stepY - dy * currentGain)
                } else {
                    resetCentering()
                }
            } else {
                resetCentering()
            }
        }

        if (config.showHighlight) {
            val postAim = liveAim(x + stepX, y + stepY) ?: resolveSnapAim(
                x = x + stepX,
                y = y + stepY,
                density = safeDensity,
                snapshot = snapshot,
                allowEdgeCapture = config.outerSnapEnabled &&
                    (effectiveSpeedDp <= config.speedCutoffDpPerSec || lastTermOverride),
                previous = highlightedTarget ?: lockedTarget,
                config = config,
            )
            highlightedTarget = postAim.target
            highlightedInside = postAim.inside
        } else {
            highlightedTarget = null
            highlightedInside = false
        }

        lastStrokeCursorX = x + stepX
        lastStrokeCursorY = y + stepY
        terminalTracker?.notifyAssistedStepEnd(lastStrokeCursorX, lastStrokeCursorY)
        return stepX to stepY
    }

    // Classify straight unassisted rays through the target relative to its center anchor without
    // allocating; shared by braking (regardless of allowCenter) and centering.
    private fun evaluateRawRayContext(
        target: SnapTarget,
        rawDx: Float,
        rawDy: Float,
        stepLenRaw: Float,
        density: Float,
        tracker: TerminalIntentTracker,
        termActive: Boolean,
    ) {
        if (!target.edgeCaptureEligible || !tracker.hasRawAnchor || stepLenRaw <= 1e-4f) return
        val rect = target.rect
        if (rect.isEmpty) return
        val invStep = 1f / stepLenRaw
        val sdx = tracker.approachDirX
        val sdy = tracker.approachDirY
        val sMag = hypot(sdx, sdy)
        val ux = if (tracker.rawHasDirection && sMag > 1e-4f) sdx / sMag else rawDx * invStep
        val uy = if (tracker.rawHasDirection && sMag > 1e-4f) sdy / sMag else rawDy * invStep
        val px = -uy
        val py = ux

        val rectW = rect.width.toFloat()
        val rectH = rect.height.toFloat()
        val wDp = rectW / density
        val hDp = rectH / density
        val isWideRow = wDp > SNAP_CENTER_FULL_MAX_DIM_DP && hDp <= SNAP_CENTER_FULL_MAX_DIM_DP
        val isTallRail = hDp > SNAP_CENTER_FULL_MAX_DIM_DP && wDp <= SNAP_CENTER_FULL_MAX_DIM_DP
        val rawToAx = if (isWideRow) 0f else rect.centerX - tracker.rawX
        val rawToAy = if (isTallRail) 0f else rect.centerY - tracker.rawY
        val rawProjPar = rawToAx * ux + rawToAy * uy
        val rawProjPerp = rawToAx * px + rawToAy * py

        val halfExtentPx = (0.5f * (rectW * abs(ux) + rectH * abs(uy))).coerceAtLeast(1f)
        val perpHalfExtentPx = (0.5f * (rectW * abs(px) + rectH * abs(py))).coerceAtLeast(1f)
        val rawToCx = rect.centerX - tracker.rawX
        val rawToCy = rect.centerY - tracker.rawY
        val rawCenterPerp = abs(rawToCx * px + rawToCy * py)
        val rawCenterPar = rawToCx * ux + rawToCy * uy
        if (rawCenterPerp > perpHalfExtentPx + 0.5f * density) return

        val minHalfDimPx = (0.5f * min(rectW, rectH)).coerceAtLeast(1f)
        val rawPerpFrac = abs(rawProjPerp) / minHalfDimPx
        val straight = 1f - smoothRamp(tracker.rawHeadingVol, STEADY_STRAIGHT_TURN_LOW, STEADY_STRAIGHT_TURN_HIGH)
        val offCenter = smoothRamp(rawPerpFrac, OFF_CENTER_PERP_LOW, OFF_CENTER_PERP_HIGH) * straight
        if (offCenter <= 0.01f) return

        stepOffCenterWeight = offCenter
        stepRawProjPar = rawProjPar
        stepHalfExtentPx = halfExtentPx

        val hasDecel = tracker.rawHasRecentDecel
        val noDecelEvidence = !hasDecel && !termActive
        if (noDecelEvidence) {
            stepSteadyCenterSuppress = offCenter
            val cruiseDistWeight = smoothRamp(
                tracker.rawSteadyCruiseDistDp, STEADY_CRUISE_DIST_LOW_DP, STEADY_CRUISE_DIST_HIGH_DP,
            )
            val cruiseSecWeight = smoothRamp(
                tracker.rawSteadyCruiseSec, STEADY_CRUISE_SEC_LOW, STEADY_CRUISE_SEC_HIGH,
            )
            val pastCenterBoost = if (rawProjPar < 0f) {
                smoothRamp(-rawProjPar / halfExtentPx, 0f, 0.50f)
            } else {
                0f
            }
            val opennessScale = 0.5f + 0.5f * target.intentOpenness(density)
            stepSteadyBrakeRelief = (
                offCenter * max(cruiseDistWeight * cruiseSecWeight, pastCenterBoost * cruiseDistWeight) *
                    opennessScale
                ).coerceIn(0f, 1f)
        } else if (hasDecel && rawCenterPar > -halfExtentPx) {
            val stopDistPx = if (termActive) tracker.stopDistDp * density else 0f
            val isWeakStop = !termActive || (
                tracker.rawSpeedDp <= WEAK_STOP_SPEED_MAX_DP &&
                    rawProjPar > max(4f * density, stopDistPx * 2.2f + 3f * density)
                )
            stepUseLeadGuard = isWeakStop && offCenter > 0.15f
        }
    }

    // Attenuate forward in-motion centering as raw stroke travel grows so long aiming strokes do not jump
    // ahead and overshoot with remaining finger travel (nor prematurely drop inside braking).
    private fun computeCenterMotionScale(target: SnapTarget, speedDp: Float, density: Float): Float {
        val minDimDp = min(target.rect.width, target.rect.height) / density
        val nearDp = (minDimDp * 0.45f).coerceIn(10f, 16f)
        val farDp = (minDimDp * 0.85f).coerceIn(22f, 26f)
        val travelWeight = 1f - smoothRamp(strokeTravelDp, nearDp, farDp)
        val shortSpeedScale = 1f - smoothRamp(speedDp, 65f, 110f)
        val fineTuneScale = 1f - smoothRamp(speedDp, 12f, 24f)
        return max(travelWeight * shortSpeedScale, fineTuneScale)
    }

    private fun goalEndSec(confirmScale: Float, centerSpeedScale: Float): Float {
        val effConfirmSec = (INTENT_CONFIRM_SEC * confirmScale).coerceIn(0f, INTENT_CONFIRM_SEC * 1.30f)
        val effCenterSec = INTENT_CENTER_SEC / centerSpeedScale.coerceIn(0.70f, 1.45f)
        return effConfirmSec + effCenterSec
    }

    private fun prepareCenterPull(
        rect: SnapRect,
        dt: Float,
        config: AssistSnapConfig,
        centerScale: Float,
        confirmScale: Float,
        centerSpeedScale: Float,
    ): Float {
        if (rect != centeringRect) {
            resetCentering()
            centeringRect = rect
            appliedCenterPar = 0f
            appliedCenterPerp = 0f
        } else if (appliedCenterFraction > 0f && appliedCenterPar == 0f && appliedCenterPerp == 0f) {
            appliedCenterPar = appliedCenterFraction
            appliedCenterPerp = appliedCenterFraction
        }
        // Integrate only confirmed MOVE samples. Never unwind an earlier correction
        // if certainty drops, nor spend more than the adaptive speed budget.
        val dtSafe = min(dt, INTENT_CONFIRM_SEC)
        centeringSec += dtSafe * prediction.pullWeight
        val effConfirmSec = (INTENT_CONFIRM_SEC * confirmScale).coerceIn(0f, INTENT_CONFIRM_SEC * 1.30f)
        val end = goalEndSec(confirmScale, centerSpeedScale)
        val progress = smoothRamp(centeringSec, effConfirmSec, end)
        return progress * config.centerPullFraction * prediction.centerFraction * centerScale
    }

    private fun computeCenterAxisFraction(
        remainingAbs: Float,
        goal: Float,
        maxStep: Float,
        applied: Float,
    ): Float {
        val room = 1f - applied
        if (goal <= applied || room <= 0f || remainingAbs <= 1e-4f) return 0f
        val requested = (goal - applied) / room
        return if (remainingAbs <= maxStep) requested else min(requested, maxStep / remainingAbs)
    }

    // Convert cumulative progress into a fraction of the remaining distance so
    // the same stroke has the same strength at different input sampling rates.
    private fun advanceCenterPull(
        rect: SnapRect,
        remaining: Float,
        dt: Float,
        density: Float,
        config: AssistSnapConfig,
        centerScale: Float,
        confirmScale: Float = 1f,
        centerSpeedScale: Float = 1f,
    ): Float {
        val goal = prepareCenterPull(rect, dt, config, centerScale, confirmScale, centerSpeedScale)
        val dtSafe = min(dt, INTENT_CONFIRM_SEC)
        val maxStep = prediction.centerSpeedDpPerSec * density * dtSafe
        val fraction = computeCenterAxisFraction(remaining, goal, maxStep, appliedCenterFraction)
        if (fraction <= 0f) return 0f
        val requested = (goal - appliedCenterFraction) / (1f - appliedCenterFraction)
        appliedCenterFraction += (1f - appliedCenterFraction) * fraction
        if (!lastTermUsedOutside &&
            centerScale >= 0.85f &&
            centeringSec >= goalEndSec(confirmScale, centerSpeedScale) &&
            fraction >= requested
        ) {
            centeredTargetRect = rect
        }
        return fraction
    }

    private fun liveAim(x: Float, y: Float): SnapAimResult? {
        if (!predictIntent) return null
        val target = lockedTarget ?: return null
        return SnapAimResult(target, target.rect.contains(x, y))
    }

    /** Refreshes the resting/hover highlight (e.g., on finger lift, slider change, or scan update). */
    fun updateHover(
        x: Float,
        y: Float,
        density: Float,
        snapshot: SnapTargetSnapshot,
        active: Boolean,
        config: AssistSnapConfig = AssistSnapConfig.DEFAULT,
    ): SnapAimResult {
        if (!active || snapshot.smallTargets.isEmpty()) {
            highlightedTarget = null
            highlightedInside = false
            return SnapAimResult(null, false)
        }
        val aim = liveAim(x, y) ?: resolveSnapAim(
            x = x,
            y = y,
            density = density,
            snapshot = snapshot,
            allowEdgeCapture = config.outerSnapEnabled,
            previous = highlightedTarget,
            config = config,
        )
        pruneCenteredTargetIfExited(x, y, density, config, activeRect = aim.target?.rect)
        if (!config.showHighlight) {
            highlightedTarget = null
            highlightedInside = false
            return SnapAimResult(null, false)
        }
        highlightedTarget = aim.target
        highlightedInside = aim.inside
        return aim
    }

    /**
     * Resolves the click dispatch coordinate at tap time:
     * - Already inside a target: preserves exact `(x, y)` and reports target for visual confirmation;
     * - Near-miss in non-clickable whitespace within a target's safe [SnapTarget.outerRadiusPx]:
     *   snaps click point cleanly into the target interior (WYSIWYG with the highlight halo);
     * - When outer assist radius is 0 dp or pointer is outside any safe radius: returns `(x, y)` untouched.
     */
    fun resolveClickPoint(
        x: Float,
        y: Float,
        density: Float,
        snapshot: SnapTargetSnapshot,
        config: AssistSnapConfig = AssistSnapConfig.DEFAULT,
        elapsedMs: Long = -1L,
        wallClockMs: Long = 0L,
        learnHabit: Boolean = false,
    ): ClickSnapOutcome {
        if (!x.isFinite() || !y.isFinite() || snapshot.smallTargets.isEmpty()) {
            habitLearner?.clearPending()
            return ClickSnapOutcome(x, y, null, wasEdgeSnapped = false)
        }
        val aim = resolveSnapAim(
            x = x,
            y = y,
            density = density,
            snapshot = snapshot,
            allowEdgeCapture = config.outerSnapEnabled,
            previous = highlightedTarget,
            config = config,
        )
        if (config.showHighlight) {
            highlightedTarget = aim.target
            highlightedInside = aim.inside
        }
        val target = aim.target ?: run {
            habitLearner?.clearPending()
            return ClickSnapOutcome(x, y, null, wasEdgeSnapped = false)
        }
        val learner = habitLearner
        if (learnHabit && predictIntent && config.snapEnabled && learner != null) {
            learner.confirmExplicitClick(
                snapshot = snapshot,
                target = target,
                wasEdgeSnapped = !aim.inside,
                clickX = x,
                clickY = y,
                density = density,
                elapsedMs = elapsedMs,
                wallClockMs = wallClockMs,
            )
        } else {
            learner?.clearPending()
        }
        if (aim.inside) {
            return ClickSnapOutcome(x, y, target, wasEdgeSnapped = false)
        }
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val (sx, sy) = target.rect.insetClickPoint(x, y, SNAP_CLICK_INSET_DP * safeDensity)
        return ClickSnapOutcome(sx, sy, target, wasEdgeSnapped = true)
    }

    /**
     * Resolves the physical cursor settle destination on finger lift when [AssistSnapConfig.snapEnabled]
     * is true (`strengthPercent > 0`), scaling pull distance smoothly with [AssistSnapConfig.centerPullFraction]:
     * lower strengths gently nudge inward (always landing safely inside the target when lifting from outside),
     * while 80%+ locks straight to geometric center. Returns `null` when strength is 0%, after fast ballistic flicks,
     * when outside any eligible target's outer assist radius, on giant video cards, or when the scaled move is `<= 1.5 dp`.
     *
     * [idleMs] is the pause duration between the last cursor movement step and finger lift so a
     * brisk glide followed by a brief stop-and-aim before lifting decays smoothly to rest.
     */
    fun resolveReleaseSnapPoint(
        x: Float,
        y: Float,
        density: Float,
        snapshot: SnapTargetSnapshot,
        config: AssistSnapConfig = AssistSnapConfig.DEFAULT,
        idleMs: Long = 0L,
    ): Pair<Float, Float>? {
        if (predictIntent || !config.snapEnabled ||
            !x.isFinite() ||
            !y.isFinite() ||
            snapshot.smallTargets.isEmpty()
        ) {
            return null
        }
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val aim = resolveSnapAim(
            x = x,
            y = y,
            density = safeDensity,
            snapshot = snapshot,
            allowEdgeCapture = config.outerSnapEnabled,
            previous = highlightedTarget ?: lockedTarget,
            config = config,
        )
        val target = aim.target ?: return null
        val effectiveReleaseSpeed = computeEffectiveReleaseSpeed(releaseSpeedDpPerSec, idleMs)
        val maxReleaseSpeed = if (aim.inside) {
            config.releaseSpeedCutoffInsideDpPerSec
        } else {
            config.releaseSpeedCutoffOutsideDpPerSec
        }
        if (effectiveReleaseSpeed > maxReleaseSpeed) return null
        if (!target.edgeCaptureEligible) return null
        if (target.rect == centeredTargetRect) return null
        val (anchorX, anchorY) = target.rect.centerSnapPoint(x, y, safeDensity)
        val pullFrac = config.centerPullFraction
        var tx = x + (anchorX - x) * pullFrac
        var ty = y + (anchorY - y) * pullFrac
        if (!aim.inside) {
            val safeInsetX = min(SNAP_CLICK_INSET_DP * safeDensity, target.rect.width * 0.35f)
            val safeInsetY = min(SNAP_CLICK_INSET_DP * safeDensity, target.rect.height * 0.35f)
            tx = tx.coerceIn(target.rect.left + safeInsetX, target.rect.right - safeInsetX)
            ty = ty.coerceIn(target.rect.top + safeInsetY, target.rect.bottom - safeInsetY)
        }
        val moveDist = hypot(tx - x, ty - y)
        if (moveDist <= 1.5f * safeDensity) {
            centeredTargetRect = target.rect
            return null
        }
        centeredTargetRect = target.rect
        return tx to ty
    }

    private fun computeEffectiveReleaseSpeed(speedDpPerSec: Float, idleMs: Long): Float {
        if (speedDpPerSec <= 0f || !speedDpPerSec.isFinite()) return 0f
        val safeIdle = idleMs.coerceAtLeast(0L)
        if (safeIdle == 0L) return speedDpPerSec
        if (safeIdle >= SNAP_RELEASE_PAUSE_MS) return 0f
        return speedDpPerSec * exp(-safeIdle.toFloat() / SNAP_RELEASE_IDLE_TAU_MS)
    }

    private fun releaseGain(dtSec: Float, minGain: Float) {
        stepGain(1f, dtSec, minGain)
        if (currentGain > 0.995f) currentGain = 1f
    }

    private fun stepGain(desiredGain: Float, dtSec: Float, minGain: Float) {
        if (minGain >= 1f) {
            currentGain = 1f
            return
        }
        val tau = if (desiredGain >= currentGain) SNAP_GAIN_RELEASE_TAU_SEC else SNAP_GAIN_ENGAGE_TAU_SEC
        val alpha = computeVrrEmaAlpha(dtSec, tau)
        currentGain += (desiredGain - currentGain) * alpha
        if (currentGain < minGain) currentGain = minGain
    }
}
