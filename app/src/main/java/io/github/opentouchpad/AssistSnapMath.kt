package io.github.opentouchpad

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Independent slider-driven configuration for accessibility target snap & deceleration:
 * - [strengthPercent] (`0..100`, default `60`): low-speed approach-only magnetic pull strength;
 * - [brakePercent] (`0..80`, default `45`): max inside-target deceleration percentage;
 * - [captureRadiusDp] (`0..24`, default `12`): max exterior approach magnetic capture radius (dp);
 * - [clickRadiusDp] (`0..24`, default `12`): max click-time near-miss edge-rescue & halo radius (dp).
 *
 * Every outer radius is strictly clamped below `gapRadiusRatio * nearestGapPx` (`< 0.50 * gap`)
 * so adjacent controls never overlap or hijack each other, while ballistic fast sweeps stay 1:1
 * and outward exits release `90%` of braking immediately.
 */
internal data class AssistSnapConfig(
    val strengthPercent: Int,
    val brakePercent: Int,
    val captureRadiusDp: Int,
    val clickRadiusDp: Int,
    val snapToCenter: Boolean = false,
    val showHighlight: Boolean = true,
    val maxInsideBrake: Float,
    val maxApproachSteer: Float,
    val approachCosMin: Float,
    val approachCosFull: Float,
    val maxCaptureRadiusDp: Float,
    val maxClickRadiusDp: Float,
    val gapRadiusRatio: Float,
    val speedFullDpPerSec: Float,
    val speedCutoffDpPerSec: Float,
    val highlightHideSpeedDpPerSec: Float,
) {
    val clickEdgeSnap: Boolean get() = maxClickRadiusDp > 0f
    val releaseSpeedCutoffInsideDpPerSec: Float
        get() = 340f + 50f * max(strengthPercent / 100f, brakePercent / MAX_BRAKE.toFloat())
    val releaseSpeedCutoffOutsideDpPerSec: Float
        get() = 240f + 50f * max(strengthPercent / 100f, brakePercent / MAX_BRAKE.toFloat())

    companion object {
        const val KEY_STRENGTH = "assistSnapStrength"
        const val KEY_BRAKE = "assistSnapBrake"
        const val KEY_CAPTURE_RADIUS = "assistSnapCaptureRadiusDp"
        const val KEY_CLICK_RADIUS = "assistSnapClickRadiusDp"
        const val KEY_SNAP_CENTER = "assistSnapCenter"
        const val KEY_SHOW_HIGHLIGHT = "assistSnapHighlight"

        const val MIN_STRENGTH = 0
        const val MAX_STRENGTH = 100
        const val DEFAULT_STRENGTH = 60

        const val MIN_BRAKE = 0
        const val MAX_BRAKE = 80
        const val DEFAULT_BRAKE = 45

        const val MIN_RADIUS_DP = 0
        const val MAX_RADIUS_DP = 24
        const val DEFAULT_CAPTURE_RADIUS_DP = 12
        const val DEFAULT_CLICK_RADIUS_DP = 12
        const val DEFAULT_SNAP_CENTER = false
        const val DEFAULT_SHOW_HIGHLIGHT = true

        val DEFAULT: AssistSnapConfig = fromSettings()

        fun fromSettings(
            strengthPercent: Int = DEFAULT_STRENGTH,
            brakePercent: Int = DEFAULT_BRAKE,
            captureRadiusDp: Int = DEFAULT_CAPTURE_RADIUS_DP,
            clickRadiusDp: Int = DEFAULT_CLICK_RADIUS_DP,
            snapToCenter: Boolean = DEFAULT_SNAP_CENTER,
            showHighlight: Boolean = DEFAULT_SHOW_HIGHLIGHT,
        ): AssistSnapConfig {
            val s = strengthPercent.coerceIn(MIN_STRENGTH, MAX_STRENGTH)
            val b = brakePercent.coerceIn(MIN_BRAKE, MAX_BRAKE)
            val cap = captureRadiusDp.coerceIn(MIN_RADIUS_DP, MAX_RADIUS_DP)
            val clk = clickRadiusDp.coerceIn(MIN_RADIUS_DP, MAX_RADIUS_DP)
            val st = s / 100f
            val bt = b / MAX_BRAKE.toFloat()
            val activityT = max(st, bt)
            return AssistSnapConfig(
                strengthPercent = s,
                brakePercent = b,
                captureRadiusDp = cap,
                clickRadiusDp = clk,
                snapToCenter = snapToCenter,
                showHighlight = showHighlight,
                maxInsideBrake = b / 100f,
                maxApproachSteer = 1.35f * st,
                approachCosMin = 0.50f - 0.30f * st,
                approachCosFull = 0.88f - 0.25f * st,
                maxCaptureRadiusDp = cap.toFloat(),
                maxClickRadiusDp = clk.toFloat(),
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
     * Computes the physical cursor anchor for "Snap cursor to target center":
     * - Compact buttons, icons, 2x1 / 2x2 tiles (`<= 180 dp` on both axes): exact `(centerX, centerY)`;
     * - Wide horizontal rows (`width > 180 dp`, e.g., list/settings/menu rows): vertically centers to
     *   `centerY` while clamping `x` cleanly inside the row (avoids jarring 150dp horizontal jumps).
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

    /**
     * Computes an approach aim point inside this target for magnetic steering:
     * - Elongated horizontal pills/buttons (`width > 180 dp` or aspect `> 1.8`): clamps `x` cleanly
     *   inside the pill while centering `y`, so vertical approaches near either end pull straight in;
     * - Elongated vertical rails (`height > 180 dp` or aspect `> 1.8`): clamps `y` and centers `x`;
     * - Compact buttons/icons: exact `(centerX, centerY)`.
     */
    fun approachAnchorPoint(x: Float, y: Float, density: Float): Pair<Float, Float> {
        if (isEmpty) return x to y
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val wDp = width / safeDensity
        val hDp = height / safeDensity
        val insetPx = 12f * safeDensity
        val wideElongated = (wDp > SNAP_CENTER_FULL_MAX_DIM_DP || width > height * 1.8f) &&
            hDp <= SNAP_CENTER_FULL_MAX_DIM_DP
        val tallElongated = (hDp > SNAP_CENTER_FULL_MAX_DIM_DP || height > width * 1.8f) &&
            wDp <= SNAP_CENTER_FULL_MAX_DIM_DP
        return when {
            wideElongated -> {
                val safeInset = min(insetPx, width * 0.30f)
                x.coerceIn(left + safeInset, right - safeInset) to centerY
            }
            tallElongated -> {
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
    /** Non-overlapping exterior magnetic approach capture radius, strictly `< gapRadiusRatio * nearestGapPx`. */
    fun captureRadiusPx(config: AssistSnapConfig, density: Float): Float =
        boundedOuterRadiusPx(config.maxCaptureRadiusDp, config.gapRadiusRatio, density)

    /** Non-overlapping click-time edge rescue & edge-halo radius, strictly `< gapRadiusRatio * nearestGapPx`. */
    fun clickRadiusPx(config: AssistSnapConfig, density: Float): Float =
        boundedOuterRadiusPx(config.maxClickRadiusDp, config.gapRadiusRatio, density)

    private fun boundedOuterRadiusPx(maxRadiusDp: Float, gapRatio: Float, density: Float): Float {
        if (!edgeCaptureEligible || maxRadiusDp <= 0f) return 0f
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val maxPx = maxRadiusDp * safeDensity
        return if (nearestGapPx.isFinite()) {
            min(maxPx, nearestGapPx * gapRatio)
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
private const val SNAP_CENTER_FULL_MAX_DIM_DP = 180f
private const val SNAP_CENTERED_BRAKE_SCALE = 0.22f
private const val SNAP_CENTERED_STEER_SCALE = 0.20f
private const val SNAP_CENTER_ARRIVAL_MAX_DP = 6f
private const val SNAP_AWAY_LATCH_DP = 6f
private const val SNAP_OUTSIDE_RELEASE_MIN_DOT = -0.20f
private const val SNAP_RELEASE_DECEL_TAU_SEC = 0.018f
private const val SNAP_RELEASE_IDLE_TAU_MS = 35f
private const val SNAP_RELEASE_PAUSE_MS = 80L
internal const val SNAP_NEIGHBOR_GAP_DP = 32f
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
    val targets = ArrayList<SnapTarget>(keptRects.size)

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
        for (j in keptRects.indices) {
            if (i == j) continue
            val other = keptRects[j]
            if (other.containsRect(rect, containTolPx) || rect.containsRect(other, containTolPx)) continue
            if (rect.gapTo(other) <= neighborGapPx) neighbors++
        }

        val wDp = rect.width / safeDensity
        val hDp = rect.height / safeDensity
        val minDimDp = min(wDp, hDp)
        val areaDp2 = wDp * hDp
        val dimRamp = smoothRamp(minDimDp, 56f, 200f)
        val areaRamp = smoothRamp(areaDp2, 4_000f, 75_000f)
        val sizeFactor = (1f - 0.85f * max(dimRamp * 0.85f, areaRamp)).coerceIn(0.15f, 1f)
        val densityFactor = 1f - 0.54f * smoothRamp(neighbors.toFloat(), 3f, 8f)
        val edgeCaptureEligible = areaDp2 <= SNAP_MAX_EDGE_CAPTURE_AREA_DP2
        targets.add(
            SnapTarget(
                rect = rect,
                sizeFactor = sizeFactor,
                densityFactor = densityFactor,
                nearestGapPx = nearestGap,
                neighborCount = neighbors,
                edgeCaptureEligible = edgeCaptureEligible,
            ),
        )
    }

    return SnapTargetSnapshot(targets, blockingClickables)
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
    useClickRadius: Boolean = true,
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
    val maxRadiusDp = if (useClickRadius) config.maxClickRadiusDp else config.maxCaptureRadiusDp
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
 * Unified slider-driven pointer target assist engine (zero heap allocation in hot motion path):
 * - Scales smoothly with [AssistSnapConfig] (`0%..100%` strength slider);
 * - Frame-rate-independent velocity gating, outward exit release, non-stacking gain guard,
 *   large-control anti-hijack, and dense-screen clutter attenuation across every tier.
 */
internal class MutableSnapAssistState {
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
    private var recentDirDx: Float = 0f
    private var recentDirDy: Float = 0f
    private var awayTravelPx: Float = 0f
    private var awayTravelTargetRect: SnapRect? = null
    private var releaseSpeedDpPerSec: Float = 0f
    private var hasReleaseSpeed: Boolean = false
    private var touchOriginCaptured: Boolean = false
    private var touchOriginInsideRect: SnapRect? = null

    fun beginTouch() {
        recentDirDx = 0f
        recentDirDy = 0f
        awayTravelPx = 0f
        awayTravelTargetRect = null
        releaseSpeedDpPerSec = 0f
        hasReleaseSpeed = false
        touchOriginCaptured = false
        touchOriginInsideRect = null
    }

    fun reset() {
        highlightedTarget = null
        highlightedInside = false
        lockedTarget = null
        currentGain = 1f
        lastApproachSteerPx = 0f
        lastSpeedDpPerSec = 0f
        centeredTargetRect = null
        recentDirDx = 0f
        recentDirDy = 0f
        awayTravelPx = 0f
        awayTravelTargetRect = null
        releaseSpeedDpPerSec = 0f
        hasReleaseSpeed = false
        touchOriginCaptured = false
        touchOriginInsideRect = null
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
        val clearMarginPx = (max(config.maxCaptureRadiusDp, config.maxClickRadiusDp).coerceAtLeast(6f) + 2f) * safeDensity
        if (latched.distanceTo(x, y) > clearMarginPx) {
            centeredTargetRect = null
        }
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
        config: AssistSnapConfig = AssistSnapConfig.DEFAULT,
        sensitivity: Float = SNAP_BASELINE_SENSITIVITY,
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
        if (stepLenRaw > 1e-4f) {
            recentDirDx = recentDirDx * 0.65f + dx
            recentDirDy = recentDirDy * 0.65f + dy
        }
        val safeDt = if (dtSec.isFinite()) dtSec.coerceIn(0.001f, 0.1f) else 0.016f
        val instSpeedDp = (stepLenRaw / (safeDensity * sensScale)) / safeDt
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

        // 1. Inside a target: velocity-gated deceleration + outward exit release (+ magnetic guidance).
        val insideAim = resolveSnapAim(
            x = x,
            y = y,
            density = safeDensity,
            snapshot = snapshot,
            allowEdgeCapture = false,
            previous = lockedTarget ?: highlightedTarget,
            config = config,
        )
        val currentInsideRect = if (insideAim.target != null && insideAim.inside) insideAim.target.rect else null
        if (!touchOriginCaptured) {
            touchOriginCaptured = true
            touchOriginInsideRect = currentInsideRect
        } else if (touchOriginInsideRect != null && currentInsideRect != touchOriginInsideRect) {
            touchOriginInsideRect = null
        }

        if (effectiveSpeedDp > config.highlightHideSpeedDpPerSec) {
            pruneCenteredTargetIfExited(x, y, safeDensity, config, activeRect = currentInsideRect)
            awayTravelPx = 0f
            awayTravelTargetRect = null
            highlightedTarget = null
            highlightedInside = false
            lockedTarget = null
            releaseGain(safeDt)
            return (dx * currentGain) to (dy * currentGain)
        }

        var stepX: Float
        var stepY: Float
        if (insideAim.target != null && insideAim.inside) {
            val target = insideAim.target
            lockedTarget = target
            pruneCenteredTargetIfExited(x, y, safeDensity, config, activeRect = target.rect)
            val stepLen = stepLenRaw
            val (anchorX, anchorY) = target.rect.centerSnapPoint(x, y, safeDensity)
            val toAnchorX = anchorX - x
            val toAnchorY = anchorY - y
            val toAnchorDist = hypot(toAnchorX, toAnchorY)
            val centerArrivalPx = min(
                SNAP_CENTER_ARRIVAL_MAX_DP * safeDensity,
                min(target.rect.width, target.rect.height) * 0.22f,
            )
            val motionDotToAnchor = if (stepLen > 1e-4f && toAnchorDist > 1e-3f) {
                (dx * toAnchorX + dy * toAnchorY) / (stepLen * toAnchorDist)
            } else {
                0f
            }
            if (config.snapToCenter && target.edgeCaptureEligible) {
                if (awayTravelTargetRect != target.rect) {
                    awayTravelTargetRect = target.rect
                    awayTravelPx = 0f
                }
                // Only latch snap-once during motion when this touch STARTED already inside this target
                // and the user deliberately pushes away from center (e.g., corner re-aim inside a large
                // folder or pushing outward toward the rim). Never latch merely because an incoming
                // stroke grazed near center or slightly overshot the midline of a button/row.
                if (touchOriginInsideRect == target.rect) {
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
            val alreadyCentered = config.snapToCenter && centeredTargetRect == target.rect
            val exitFactor = computeExitReleaseFactor(x, y, dx, dy, target.rect)
            val brakeDensityFactor = 0.65f + 0.35f * target.densityFactor
            val desiredGain = if (config.maxInsideBrake > 0f && speedWeight > 0.001f) {
                val centeredBrakeScale = if (alreadyCentered) SNAP_CENTERED_BRAKE_SCALE else 1f
                val brake = config.maxInsideBrake *
                    target.sizeFactor *
                    brakeDensityFactor *
                    speedWeight *
                    exitFactor *
                    centeredBrakeScale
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
            stepGain(desiredGain, safeDt)
            stepX = dx * currentGain
            stepY = dy * currentGain

            if (config.snapToCenter &&
                !alreadyCentered &&
                target.edgeCaptureEligible &&
                exitFactor > 0.55f &&
                speedWeight > 0.001f &&
                stepLen > 1e-4f &&
                toAnchorDist > centerArrivalPx &&
                motionDotToAnchor > 0.25f
            ) {
                // Optional center-seeking pull inside compact targets:
                // - Only engages BEFORE the first center snap on this visit (!alreadyCentered);
                // - Strictly direction-gated (only when moving TOWARD the center, never pulling back);
                // - Capped by finger stepLen so large targets (e.g. 2x2 folders) never overpower the user.
                val remX = anchorX - (x + stepX)
                val remY = anchorY - (y + stepY)
                val remDist = hypot(remX, remY)
                if (remDist > 1e-3f) {
                    val strengthFactor = 0.35f + 0.65f * (config.strengthPercent / 100f)
                    val dirWeight = smoothRamp(motionDotToAnchor, 0.25f, 0.80f)
                    val insideSteerRatio = 0.75f * strengthFactor * speedWeight * exitFactor *
                        dirWeight * target.sizeFactor * target.densityFactor
                    val pullMag = min(stepLen * insideSteerRatio, remDist * 0.40f)
                    lastApproachSteerPx = pullMag
                    stepX += (remX / remDist) * pullMag
                    stepY += (remY / remDist) * pullMag
                }
            } else if (!config.snapToCenter &&
                config.strengthPercent > 0 &&
                target.edgeCaptureEligible &&
                exitFactor > 0.55f &&
                speedWeight > 0.001f
            ) {
                // Subtle length-preserving directional bend when entering off-center:
                // rotates off-axis aiming smoothly away from fragile rims toward the safe centerline
                // while preserving exact braked speed (zero forward speed-up, zero pullback on exit).
                val postLen = hypot(stepX, stepY)
                if (postLen > 1e-4f) {
                    val (aimX, aimY) = target.rect.approachAnchorPoint(x, y, safeDensity)
                    val remX = aimX - (x + stepX)
                    val remY = aimY - (y + stepY)
                    val mx = stepX / postLen
                    val my = stepY / postLen
                    val along = remX * mx + remY * my
                    if (along > 0f) {
                        val latX = remX - along * mx
                        val latY = remY - along * my
                        val latDist = hypot(latX, latY)
                        if (latDist > 1.5f * safeDensity) {
                            val remDist = hypot(remX, remY)
                            val dotToAim = (along / remDist).coerceIn(0f, 1f)
                            val dirWeight = smoothRamp(dotToAim, 0.20f, 0.75f)
                            if (dirWeight > 0.001f) {
                                val st = config.strengthPercent / 100f
                                val bendFrac = (
                                    0.45f * st * speedWeight * exitFactor *
                                        dirWeight * target.sizeFactor * target.densityFactor
                                    ).coerceIn(0f, 0.65f)
                                val toAimUx = remX / remDist
                                val toAimUy = remY / remDist
                                val blendedX = mx + (toAimUx - mx) * bendFrac
                                val blendedY = my + (toAimUy - my) * bendFrac
                                val blendedLen = hypot(blendedX, blendedY)
                                if (blendedLen > 1e-4f) {
                                    val bentX = (blendedX / blendedLen) * postLen
                                    val bentY = (blendedY / blendedLen) * postLen
                                    lastApproachSteerPx = hypot(bentX - stepX, bentY - stepY)
                                    stepX = bentX
                                    stepY = bentY
                                }
                            }
                        }
                    }
                }
            }
        } else {
            // 2. Outside targets: release any inside braking immediately.
            awayTravelPx = 0f
            awayTravelTargetRect = null
            pruneCenteredTargetIfExited(x, y, safeDensity, config, activeRect = null)
            releaseGain(safeDt)
            stepX = dx * currentGain
            stepY = dy * currentGain

            // Approach-only directional bend + proportional magnetic pull (boosted when snapToCenter is active).
            val st = config.strengthPercent / 100f
            val effectiveMaxSteer = if (config.snapToCenter) {
                max(config.maxApproachSteer * 1.35f, 0.45f)
            } else {
                config.maxApproachSteer
            }
            val effectiveMaxBend = if (config.snapToCenter) {
                max(0.65f * st, 0.28f)
            } else {
                0.65f * st
            }
            if (effectiveMaxSteer > 0f && config.maxCaptureRadiusDp > 0f && speedWeight > 0.001f) {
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
                        useClickRadius = false,
                    )
                    val target = approachAim.target
                    if (target != null && !approachAim.inside) {
                        val (anchorX, anchorY) = if (config.snapToCenter) {
                            target.rect.centerSnapPoint(x, y, safeDensity)
                        } else {
                            target.rect.approachAnchorPoint(x, y, safeDensity)
                        }
                        val toAnchorX = anchorX - x
                        val toAnchorY = anchorY - y
                        val toAnchorDist = hypot(toAnchorX, toAnchorY)
                        if (toAnchorDist > 1e-3f) {
                            val ux = toAnchorX / toAnchorDist
                            val uy = toAnchorY / toAnchorDist
                            val stepUx = stepX / stepLen
                            val stepUy = stepY / stepLen
                            val cosAnchor = stepUx * ux + stepUy * uy
                            val nearX = x.coerceIn(target.rect.left.toFloat(), target.rect.right.toFloat())
                            val nearY = y.coerceIn(target.rect.top.toFloat(), target.rect.bottom.toFloat())
                            val toNearX = nearX - x
                            val toNearY = nearY - y
                            val toNearDist = hypot(toNearX, toNearY)
                            val cosNear = if (toNearDist > 1e-3f) {
                                (stepUx * toNearX + stepUy * toNearY) / toNearDist
                            } else {
                                cosAnchor
                            }
                            val approachCos = max(cosAnchor, cosNear)
                            val dirWeight = smoothRamp(approachCos, config.approachCosMin, config.approachCosFull)
                            if (dirWeight > 0.001f) {
                                lockedTarget = target
                                val radius = computeDirectionalOuterRadiusPx(
                                    target = target,
                                    x = x,
                                    y = y,
                                    maxRadiusDp = config.maxCaptureRadiusDp,
                                    gapRadiusRatio = config.gapRadiusRatio,
                                    density = safeDensity,
                                    allClickables = snapshot.allClickables,
                                ).coerceAtLeast(1f)
                                val dist = target.rect.distanceTo(x, y)
                                val prox = (1f - dist / radius).coerceIn(0f, 1f)
                                val centeredSteerScale = if (config.snapToCenter && target.rect == centeredTargetRect) {
                                    SNAP_CENTERED_STEER_SCALE
                                } else {
                                    1f
                                }
                                val commonScale = target.sizeFactor *
                                    target.densityFactor *
                                    speedWeight *
                                    dirWeight *
                                    (0.65f + 0.35f * prox) *
                                    centeredSteerScale
                                val origStepX = stepX
                                val origStepY = stepY
                                // 1. Rotational direction bend: smoothly curves grazing/off-axis headings into target.
                                val bendFrac = (effectiveMaxBend * commonScale).coerceIn(0f, 0.75f)
                                val blendedX = stepUx + (ux - stepUx) * bendFrac
                                val blendedY = stepUy + (uy - stepUy) * bendFrac
                                val blendedLen = hypot(blendedX, blendedY)
                                if (blendedLen > 1e-4f) {
                                    stepX = (blendedX / blendedLen) * stepLen
                                    stepY = (blendedY / blendedLen) * stepLen
                                }
                                // 2. Proportional approach pull on top of the steered heading.
                                val steerRatio = effectiveMaxSteer * commonScale
                                val maxPullFrac = if (config.snapToCenter) 0.70f else 0.60f
                                val pullMag = min(stepLen * steerRatio, toAnchorDist * maxPullFrac)
                                stepX += ux * pullMag
                                stepY += uy * pullMag
                                lastApproachSteerPx = hypot(stepX - origStepX, stepY - origStepY)
                            } else if (approachCos <= 0f) {
                                lockedTarget = null
                            }
                        }
                    } else {
                        lockedTarget = null
                    }
                }
            } else {
                lockedTarget = null
            }
        }

        if (config.showHighlight) {
            val postAim = resolveSnapAim(
                x = x + stepX,
                y = y + stepY,
                density = safeDensity,
                snapshot = snapshot,
                allowEdgeCapture = config.clickEdgeSnap && effectiveSpeedDp <= config.speedCutoffDpPerSec,
                previous = highlightedTarget ?: lockedTarget,
                config = config,
                useClickRadius = true,
            )
            highlightedTarget = postAim.target
            highlightedInside = postAim.inside
        } else {
            highlightedTarget = null
            highlightedInside = false
        }

        return stepX to stepY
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
        val aim = resolveSnapAim(
            x = x,
            y = y,
            density = density,
            snapshot = snapshot,
            allowEdgeCapture = config.clickEdgeSnap,
            previous = highlightedTarget,
            config = config,
            useClickRadius = true,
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
     * - Near-miss in non-clickable whitespace within a target's safe [SnapTarget.clickRadiusPx]:
     *   snaps click point cleanly into the target interior (WYSIWYG with the highlight halo);
     * - When click correction radius is 0 dp or pointer is outside any safe radius: returns `(x, y)` untouched.
     */
    fun resolveClickPoint(
        x: Float,
        y: Float,
        density: Float,
        snapshot: SnapTargetSnapshot,
        config: AssistSnapConfig = AssistSnapConfig.DEFAULT,
    ): ClickSnapOutcome {
        if (!x.isFinite() || !y.isFinite() || snapshot.smallTargets.isEmpty()) {
            return ClickSnapOutcome(x, y, null, wasEdgeSnapped = false)
        }
        val aim = resolveSnapAim(
            x = x,
            y = y,
            density = density,
            snapshot = snapshot,
            allowEdgeCapture = config.clickEdgeSnap,
            previous = highlightedTarget,
            config = config,
            useClickRadius = true,
        )
        if (config.showHighlight) {
            highlightedTarget = aim.target
            highlightedInside = aim.inside
        }
        val target = aim.target ?: return ClickSnapOutcome(x, y, null, wasEdgeSnapped = false)
        if (aim.inside) {
            return ClickSnapOutcome(x, y, target, wasEdgeSnapped = false)
        }
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val (sx, sy) = target.rect.insetClickPoint(x, y, SNAP_CLICK_INSET_DP * safeDensity)
        return ClickSnapOutcome(sx, sy, target, wasEdgeSnapped = true)
    }

    /**
     * Resolves the physical cursor settle destination on finger lift when [AssistSnapConfig.snapToCenter]
     * is enabled. Returns `null` after fast ballistic flicks, when outside any eligible target's
     * capture/click radius, on giant video cards, or when already within `1.5 dp` of the anchor.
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
        if (!config.snapToCenter ||
            !x.isFinite() ||
            !y.isFinite() ||
            snapshot.smallTargets.isEmpty()
        ) {
            return null
        }
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val allowOuter = config.maxCaptureRadiusDp > 0f || config.maxClickRadiusDp > 0f
        val useClick = config.maxClickRadiusDp >= config.maxCaptureRadiusDp
        val aim = resolveSnapAim(
            x = x,
            y = y,
            density = safeDensity,
            snapshot = snapshot,
            allowEdgeCapture = allowOuter,
            previous = highlightedTarget ?: lockedTarget,
            config = config,
            useClickRadius = useClick,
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
        val (tx, ty) = target.rect.centerSnapPoint(x, y, safeDensity)
        val distToAnchor = hypot(tx - x, ty - y)
        if (distToAnchor <= 1.5f * safeDensity) {
            centeredTargetRect = target.rect
            return null
        }
        if (!aim.inside) {
            val dirLen = hypot(recentDirDx, recentDirDy)
            if (dirLen > 1e-4f) {
                val approachDot = (recentDirDx * (tx - x) + recentDirDy * (ty - y)) / (dirLen * distToAnchor)
                if (approachDot < SNAP_OUTSIDE_RELEASE_MIN_DOT) return null
            }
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
        if (radial <= 0.48f) return 1f
        val relNorm = hypot(relX, relY).coerceAtLeast(1e-4f)
        val outwardDot = (dx * relX + dy * relY) / (stepLen * relNorm)
        val exitIntent = smoothRamp(outwardDot, 0.10f, 0.65f) * smoothRamp(radial, 0.48f, 0.90f)
        return 1f - 0.90f * exitIntent
    }
}
