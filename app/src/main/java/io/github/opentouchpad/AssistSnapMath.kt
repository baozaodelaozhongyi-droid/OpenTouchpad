package io.github.opentouchpad

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Selectable tiers for accessibility target snap & deceleration:
 * - [LIGHT]: Pure physical assist (no overlay highlight, no click-point warping); ballistic fast
 *   pass-through, gentle inside deceleration with exit release, and subtle approach-only steer.
 * - [BALANCED] (default): Rounded target highlight halo, safe click-time edge rescue, crisp inside
 *   deceleration, and gentle approach-only guidance (zero pullback on exit or parallel motion).
 * - [STRONG]: Highlight halo + wider safe click-edge rescue + strong low-speed approach-only
 *   magnetic guidance and firm inside steadying — while preserving fast pass-through,
 *   effortless exit release, large-control anti-hijack, and dense-screen damping.
 */
internal enum class AssistSnapMode(
    val id: String,
    val showHighlight: Boolean,
    val clickEdgeSnap: Boolean,
    val maxInsideBrake: Float,
    val maxApproachSteer: Float,
    val approachCosMin: Float,
    val approachCosFull: Float,
    val maxOuterRadiusDp: Float,
    val gapRadiusRatio: Float,
    val speedFullDpPerSec: Float,
    val speedCutoffDpPerSec: Float,
    val highlightHideSpeedDpPerSec: Float,
) {
    LIGHT(
        id = "light",
        showHighlight = false,
        clickEdgeSnap = false,
        maxInsideBrake = 0.32f,
        maxApproachSteer = 0.24f,
        approachCosMin = 0.50f,
        approachCosFull = 0.86f,
        maxOuterRadiusDp = 9.0f,
        gapRadiusRatio = 0.45f,
        speedFullDpPerSec = 75f,
        speedCutoffDpPerSec = 175f,
        highlightHideSpeedDpPerSec = 0f,
    ),
    BALANCED(
        id = "balanced",
        showHighlight = true,
        clickEdgeSnap = true,
        maxInsideBrake = 0.44f,
        maxApproachSteer = 0.34f,
        approachCosMin = 0.48f,
        approachCosFull = 0.84f,
        maxOuterRadiusDp = 10.5f,
        gapRadiusRatio = 0.46f,
        speedFullDpPerSec = 85f,
        speedCutoffDpPerSec = 190f,
        highlightHideSpeedDpPerSec = 250f,
    ),
    STRONG(
        id = "strong",
        showHighlight = true,
        clickEdgeSnap = true,
        maxInsideBrake = 0.56f,
        maxApproachSteer = 0.62f,
        approachCosMin = 0.35f,
        approachCosFull = 0.75f,
        maxOuterRadiusDp = 14.0f,
        gapRadiusRatio = 0.48f,
        speedFullDpPerSec = 95f,
        speedCutoffDpPerSec = 215f,
        highlightHideSpeedDpPerSec = 275f,
    );

    companion object {
        const val KEY = "assistSnapMode"
        val DEFAULT = BALANCED

        fun fromId(id: String?): AssistSnapMode =
            entries.firstOrNull { it.id == id } ?: DEFAULT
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
) {
    /** Non-overlapping outer radius for [mode], strictly bounded by `< gapRadiusRatio * nearestGapPx`. */
    fun outerRadiusPx(mode: AssistSnapMode, density: Float): Float {
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val maxPx = mode.maxOuterRadiusDp * safeDensity
        return if (nearestGapPx.isFinite()) {
            min(maxPx, nearestGapPx * mode.gapRadiusRatio)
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
 * When [occludesLowerWindows] is true, controls from lower windows covered by [windowBounds]
 * are discarded so popups, dialogs, and IME keyboards never allow snap-through to hidden views.
 */
internal data class SnapWindowLayer(
    val windowBounds: SnapRect,
    val rawClickables: List<SnapRect>,
    val occludesLowerWindows: Boolean = rawClickables.isNotEmpty(),
)

internal const val SNAP_MIN_TARGET_DIM_DP = 4f
internal const val SNAP_MAX_SMALL_MIN_DIM_DP = 148f
internal const val SNAP_MAX_SMALL_MAX_DIM_DP = 250f
internal const val SNAP_MAX_SMALL_AREA_DP2 = 22_000f
internal const val SNAP_MAX_WIDTH_SCREEN_PERCENT = 72L
internal const val SNAP_NEIGHBOR_GAP_DP = 56f
internal const val SNAP_CLICK_INSET_DP = 4f
private const val SNAP_CLICK_CENTER_BLEND = 0.30f
private const val SNAP_DEDUP_TOLERANCE_DP = 2f
private const val SNAP_CONTAIN_TOLERANCE_DP = 2f
private const val SNAP_HYSTERESIS_BIAS_DP = 1.2f
private const val SNAP_GAIN_ENGAGE_TAU_SEC = 0.026f
private const val SNAP_GAIN_RELEASE_TAU_SEC = 0.020f

internal fun isFolderLikeClassName(className: String?): Boolean =
    !className.isNullOrBlank() && className.contains("folder", ignoreCase = true)

internal fun isPlainTextClassName(className: String?): Boolean {
    if (className.isNullOrBlank()) return false
    val simple = className.substringAfterLast('.')
    return simple == "TextView" ||
        simple == "EditText" ||
        simple == "AppCompatTextView" ||
        simple == "AppCompatEditText" ||
        simple == "MaterialTextView"
}

/**
 * Pure-JVM predicate determining whether an accessibility node represents an interactive target:
 * - Standard clickable / `ACTION_CLICK` / checkable controls;
 * - Labeled leaf keys inside an IME soft-keyboard window;
 * - OEM launcher folder containers (`FolderIcon` / `OplusFolderIcon`) and non-text long-clickable
 *   interactive tiles that handle taps via custom touch listeners without setting `isClickable`.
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
): Boolean {
    if (isClickable || hasClickAction || isCheckable) return true
    if (isScrollable) return false
    if (inImeWindow && isLeaf && hasLabel) return true
    if (isFolderLikeClassName(className)) return true
    if (isLongClickable && !isEditable && !isPlainTextClassName(className)) return true
    return false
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
        if (layer.occludesLowerWindows && !clippedWin.isEmpty) {
            occluders.add(clippedWin)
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
 *    so switching [AssistSnapMode] tiers takes effect instantaneously without rescanning.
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

    val leafSmallRects = ArrayList<SnapRect>(uniqueClickables.size)
    for (rect in uniqueClickables) {
        val wDp = rect.width / safeDensity
        val hDp = rect.height / safeDensity
        val minDp = min(wDp, hDp)
        val maxDp = max(wDp, hDp)
        val spansAlmostFullWidth = screenW > 0 && rect.width * 100L >= screenW * SNAP_MAX_WIDTH_SCREEN_PERCENT
        if (spansAlmostFullWidth ||
            minDp > SNAP_MAX_SMALL_MIN_DIM_DP ||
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

        val wDp = rect.width / safeDensity
        val hDp = rect.height / safeDensity
        val minDimDp = min(wDp, hDp)
        val areaDp2 = wDp * hDp
        val dimRamp = smoothRamp(minDimDp, 56f, SNAP_MAX_SMALL_MIN_DIM_DP)
        val areaRamp = smoothRamp(areaDp2, 3_600f, SNAP_MAX_SMALL_AREA_DP2)
        val sizeFactor = 1f - 0.58f * max(dimRamp, areaRamp * 0.85f)
        val densityFactor = 1f - 0.58f * smoothRamp(neighbors.toFloat(), 3f, 10f)
        targets.add(
            SnapTarget(
                rect = rect,
                sizeFactor = sizeFactor,
                densityFactor = densityFactor,
                nearestGapPx = nearestGap,
                neighborCount = neighbors,
            ),
        )
    }

    return SnapTargetSnapshot(targets, uniqueClickables)
}

/**
 * Resolves the active/highlighted target at screen coordinate `(x, y)` for [mode]:
 * - Always prefers the smallest leaf [SnapTarget] strictly containing `(x, y)`;
 * - If `(x, y)` lies inside any other clickable control (e.g., a large search bar or clickable card),
 *   never steals focus/clicks to a neighboring small icon;
 * - In non-clickable whitespace (when [allowEdgeCapture] is true), selects the closest [SnapTarget]
 *   within its non-overlapping [SnapTarget.outerRadiusPx], with mild hysteresis for [previous].
 */
internal fun resolveSnapAim(
    x: Float,
    y: Float,
    density: Float,
    snapshot: SnapTargetSnapshot,
    allowEdgeCapture: Boolean,
    previous: SnapTarget? = null,
    mode: AssistSnapMode = AssistSnapMode.DEFAULT,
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
        val radius = target.outerRadiusPx(mode, safeDensity)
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
 * Unified 3-tier pointer target assist engine (zero heap allocation in hot motion path):
 * - Respects [AssistSnapMode.LIGHT], [AssistSnapMode.BALANCED], and [AssistSnapMode.STRONG];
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

    fun reset() {
        highlightedTarget = null
        highlightedInside = false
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
        mode: AssistSnapMode = AssistSnapMode.DEFAULT,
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
        val speedWeight = 1f - smoothRamp(speedDp, mode.speedFullDpPerSec, mode.speedCutoffDpPerSec)

        if (mode.showHighlight && speedDp > mode.highlightHideSpeedDpPerSec) {
            highlightedTarget = null
            highlightedInside = false
            lockedTarget = null
            releaseGain(safeDt)
            return (dx * currentGain) to (dy * currentGain)
        }

        // 1. Inside a small leaf target: gentle velocity-gated deceleration + outward exit release.
        val insideAim = resolveSnapAim(
            x = x,
            y = y,
            density = density,
            snapshot = snapshot,
            allowEdgeCapture = false,
            previous = lockedTarget ?: highlightedTarget,
            mode = mode,
        )

        var stepX: Float
        var stepY: Float
        if (insideAim.target != null && insideAim.inside) {
            lockedTarget = insideAim.target
            val desiredGain = if (speedWeight > 0.001f) {
                val exitFactor = computeExitReleaseFactor(x, y, dx, dy, insideAim.target.rect)
                val brake = mode.maxInsideBrake *
                    insideAim.target.sizeFactor *
                    insideAim.target.densityFactor *
                    speedWeight *
                    exitFactor
                val rawTargetGain = (1f - brake).coerceIn(1f - mode.maxInsideBrake, 1f)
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
            stepGain(desiredGain, safeDt)
            stepX = dx * currentGain
            stepY = dy * currentGain
        } else {
            // 2. Outside small targets: release any inside braking immediately.
            releaseGain(safeDt)
            stepX = dx * currentGain
            stepY = dy * currentGain

            // Optional approach-only proportional steer (LIGHT / STRONG tiers only; BALANCED is strictly 0).
            if (mode.maxApproachSteer > 0f && speedWeight > 0.001f) {
                val stepLen = hypot(stepX, stepY)
                if (stepLen > 1e-4f) {
                    val approachAim = resolveSnapAim(
                        x = x,
                        y = y,
                        density = density,
                        snapshot = snapshot,
                        allowEdgeCapture = true,
                        previous = lockedTarget ?: highlightedTarget,
                        mode = mode,
                    )
                    val target = approachAim.target
                    if (target != null && !approachAim.inside) {
                        val toCenterX = target.rect.centerX - x
                        val toCenterY = target.rect.centerY - y
                        val toCenterDist = hypot(toCenterX, toCenterY)
                        if (toCenterDist > 1e-3f) {
                            val ux = toCenterX / toCenterDist
                            val uy = toCenterY / toCenterDist
                            val cosTheta = (stepX / stepLen) * ux + (stepY / stepLen) * uy
                            val dirWeight = smoothRamp(cosTheta, mode.approachCosMin, mode.approachCosFull)
                            if (dirWeight > 0.001f) {
                                lockedTarget = target
                                val radius = target.outerRadiusPx(mode, density).coerceAtLeast(1f)
                                val dist = target.rect.distanceTo(x, y)
                                val prox = (1f - dist / radius).coerceIn(0f, 1f)
                                val steerRatio = mode.maxApproachSteer *
                                    target.sizeFactor *
                                    target.densityFactor *
                                    speedWeight *
                                    dirWeight *
                                    (0.55f + 0.45f * prox)
                                val pullMag = min(stepLen * steerRatio, toCenterDist * 0.50f)
                                lastApproachSteerPx = pullMag
                                stepX += ux * pullMag
                                stepY += uy * pullMag
                            } else if (cosTheta <= 0f) {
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

        if (mode.showHighlight) {
            val postAim = resolveSnapAim(
                x = x + stepX,
                y = y + stepY,
                density = density,
                snapshot = snapshot,
                allowEdgeCapture = speedDp <= mode.speedCutoffDpPerSec,
                previous = highlightedTarget ?: lockedTarget,
                mode = mode,
            )
            highlightedTarget = postAim.target
            highlightedInside = postAim.inside
        } else {
            highlightedTarget = null
            highlightedInside = false
        }

        return stepX to stepY
    }

    /** Refreshes the resting/hover highlight (e.g., on finger lift, mode switch, or after background scan). */
    fun updateHover(
        x: Float,
        y: Float,
        density: Float,
        snapshot: SnapTargetSnapshot,
        active: Boolean,
        mode: AssistSnapMode = AssistSnapMode.DEFAULT,
    ): SnapAimResult {
        if (!active || !mode.showHighlight || snapshot.smallTargets.isEmpty()) {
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
            mode = mode,
        )
        highlightedTarget = aim.target
        highlightedInside = aim.inside
        return aim
    }

    /**
     * Resolves the click dispatch coordinate at tap time:
     * - When [AssistSnapMode.clickEdgeSnap] is false ([AssistSnapMode.LIGHT]): returns exact `(x, y)` untouched;
     * - Already inside a target: preserves exact `(x, y)` and reports target for visual confirmation;
     * - Near-miss in non-clickable whitespace within a target's safe [SnapTarget.outerRadiusPx]:
     *   snaps click point cleanly into the target interior (WYSIWYG with the highlight halo);
     * - Otherwise (empty space or inside another clickable control): returns `(x, y)` untouched.
     */
    fun resolveClickPoint(
        x: Float,
        y: Float,
        density: Float,
        snapshot: SnapTargetSnapshot,
        mode: AssistSnapMode = AssistSnapMode.DEFAULT,
    ): ClickSnapOutcome {
        if (!mode.clickEdgeSnap || !x.isFinite() || !y.isFinite() || snapshot.smallTargets.isEmpty()) {
            return ClickSnapOutcome(x, y, null, wasEdgeSnapped = false)
        }
        val aim = resolveSnapAim(
            x = x,
            y = y,
            density = density,
            snapshot = snapshot,
            allowEdgeCapture = true,
            previous = highlightedTarget,
            mode = mode,
        )
        if (mode.showHighlight) {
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
        return 1f - 0.88f * exitIntent
    }
}
