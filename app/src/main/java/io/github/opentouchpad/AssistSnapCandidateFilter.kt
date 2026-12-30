package io.github.opentouchpad

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private const val SNAP_WRAPPER_CHILD_COVERAGE_PERCENT = 58L
private const val SNAP_IME_KEY_MAX_MIN_DIM_DP = 96f
private const val SNAP_IME_KEY_MAX_MAX_DIM_DP = 260f
private const val SNAP_DEDUP_TOLERANCE_DP = 2f
private const val SNAP_HYSTERESIS_BIAS_DP = 1.2f
private const val SNAP_OWN_WINDOW_SUPPRESS_MS = 350L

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
    val merged = mergeVisibleClickablesFromWindows(windowsTopToBottom, screenW, screenH)
    return buildSnapTargetSnapshot(
        rawClickables = merged,
        density = density,
        screenW = screenW,
        screenH = screenH,
        panelRect = panelRect,
    )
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
 * Computes the Euclidean distance (px) from `(x, y)` to the nearest competing non-ancestor
 * clickable control in [allClickables], or `Float.POSITIVE_INFINITY` when none exists.
 */
internal fun computeNearestNonAncestorDistancePx(
    targetRect: SnapRect,
    x: Float,
    y: Float,
    containTolPx: Int,
    allClickables: List<SnapRect>,
): Float {
    var minOther = Float.POSITIVE_INFINITY
    for (i in 0 until allClickables.size) {
        val other = allClickables[i]
        if (other == targetRect) continue
        if (other.containsRect(targetRect, containTolPx) || targetRect.containsRect(other, containTolPx)) continue
        val dOther = other.distanceTo(x, y)
        if (dOther < minOther) minOther = dOther
    }
    return minOther
}

/**
 * Derives the non-overlapping outer capture/click radius (px) from precomputed target distance
 * [dTargetPx] and nearest competing non-ancestor distance [minOtherPx].
 */
internal fun deriveDirectionalOuterRadiusPx(
    dTargetPx: Float,
    minOtherPx: Float,
    maxRadiusPx: Float,
    gapRadiusRatio: Float,
): Float {
    var radius = maxRadiusPx
    if (minOtherPx.isFinite()) {
        val limit = (dTargetPx + minOtherPx) * gapRadiusRatio
        if (limit < radius) radius = limit
    }
    return radius.coerceAtLeast(0f)
}

/**
 * Derives the local whitespace seam width (dp) through `(x, y)` from precomputed [dTargetPx]
 * and nearest competing non-ancestor distance [minOtherPx].
 */
internal fun deriveDirectionalSeamWidthDp(
    dTargetPx: Float,
    minOtherPx: Float,
    safeDensity: Float,
): Float = if (minOtherPx.isFinite()) (dTargetPx + minOtherPx) / safeDensity else Float.POSITIVE_INFINITY

/**
 * Computes the non-overlapping outer capture/click radius for [target] at whitespace point `(x, y)`:
 * bounded by [maxRadiusDp] and strictly `< gapRadiusRatio * (d_target + d_other)` against every
 * non-ancestor clickable control in [allClickables].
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
    val maxRadiusPx = maxRadiusDp * safeDensity
    val dTarget = target.rect.distanceTo(x, y)
    if (dTarget > maxRadiusPx) return maxRadiusPx
    val containTolPx = (SNAP_CONTAIN_TOLERANCE_DP * safeDensity).toInt().coerceAtLeast(1)
    val minOther = computeNearestNonAncestorDistancePx(
        targetRect = target.rect,
        x = x,
        y = y,
        containTolPx = containTolPx,
        allClickables = allClickables,
    )
    return deriveDirectionalOuterRadiusPx(
        dTargetPx = dTarget,
        minOtherPx = minOther,
        maxRadiusPx = maxRadiusPx,
        gapRadiusRatio = gapRadiusRatio,
    )
}

/**
 * Computes the local whitespace seam width (in dp) between [target] and the nearest competing
 * non-ancestor clickable control in [allClickables] through point `(x, y)`.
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
    val minOther = computeNearestNonAncestorDistancePx(
        targetRect = target.rect,
        x = x,
        y = y,
        containTolPx = containTolPx,
        allClickables = allClickables,
    )
    return deriveDirectionalSeamWidthDp(dTarget, minOther, safeDensity)
}

internal fun computeCrowdedExitScale(target: SnapTarget, density: Float): Float {
    val gapDp = if (target.nearestGapPx.isFinite()) target.nearestGapPx / density else Float.POSITIVE_INFINITY
    return min(
        smoothRamp(target.densityFactor, 0.35f, 0.90f),
        smoothRamp(gapDp, 4f, 14f),
    )
}

/**
 * Populates [out] with the active/highlighted target at screen coordinate `(x, y)` for [config],
 * along with the winning exterior target's exact distance, directional outer radius, and nearest
 * non-ancestor sibling distance so callers at the same point `(x, y)` can derive seam width without
 * rescanning `snapshot.allClickables`.
 */
internal fun resolveSnapAimInto(
    x: Float,
    y: Float,
    density: Float,
    snapshot: SnapTargetSnapshot,
    allowEdgeCapture: Boolean,
    previous: SnapTarget? = null,
    config: AssistSnapConfig = AssistSnapConfig.DEFAULT,
    out: SnapAimMetrics,
) {
    out.reset()
    val smallTargets = snapshot.smallTargets
    if (!x.isFinite() || !y.isFinite() || smallTargets.isEmpty()) {
        return
    }
    for (i in 0 until smallTargets.size) {
        val target = smallTargets[i]
        if (target.rect.contains(x, y)) {
            out.target = target
            out.inside = true
            out.targetDistancePx = 0f
            return
        }
    }
    if (!allowEdgeCapture) return

    val allClickables = snapshot.allClickables
    for (i in 0 until allClickables.size) {
        if (allClickables[i].contains(x, y)) {
            return
        }
    }

    val maxRadiusDp = config.maxOuterRadiusDp
    if (maxRadiusDp <= 0f) return

    val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
    val maxRadiusPx = maxRadiusDp * safeDensity
    val containTolPx = (SNAP_CONTAIN_TOLERANCE_DP * safeDensity).toInt().coerceAtLeast(1)
    val hysteresisBiasPx = SNAP_HYSTERESIS_BIAS_DP * safeDensity
    val gapRadiusRatio = config.gapRadiusRatio
    var bestTarget: SnapTarget? = null
    var bestScore = Float.POSITIVE_INFINITY
    var bestDistance = Float.POSITIVE_INFINITY
    var bestRadius = 0f
    var bestMinOther = Float.POSITIVE_INFINITY

    for (i in 0 until smallTargets.size) {
        val target = smallTargets[i]
        if (!target.edgeCaptureEligible) continue
        val distance = target.rect.distanceTo(x, y)
        if (distance > maxRadiusPx) continue
        val minOther = computeNearestNonAncestorDistancePx(
            targetRect = target.rect,
            x = x,
            y = y,
            containTolPx = containTolPx,
            allClickables = allClickables,
        )
        val radius = deriveDirectionalOuterRadiusPx(
            dTargetPx = distance,
            minOtherPx = minOther,
            maxRadiusPx = maxRadiusPx,
            gapRadiusRatio = gapRadiusRatio,
        )
        if (radius <= 0f) continue
        if (distance <= radius) {
            val score = if (previous != null && target.rect == previous.rect) {
                (distance - hysteresisBiasPx).coerceAtLeast(0f)
            } else {
                distance
            }
            if (score < bestScore) {
                bestScore = score
                bestTarget = target
                bestDistance = distance
                bestRadius = radius
                bestMinOther = minOther
            }
        }
    }
    if (bestTarget != null) {
        out.target = bestTarget
        out.inside = false
        out.targetDistancePx = bestDistance
        out.outerRadiusPx = bestRadius
        out.nearestSiblingDistancePx = bestMinOther
    }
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
    val metrics = SnapAimMetrics()
    resolveSnapAimInto(
        x = x,
        y = y,
        density = density,
        snapshot = snapshot,
        allowEdgeCapture = allowEdgeCapture,
        previous = previous,
        config = config,
        out = metrics,
    )
    return SnapAimResult(metrics.target, metrics.inside)
}
