package io.github.opentouchpad

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

internal val ACCESSIBILITY_NODE_FEATURES = setOf(
    "snap",
    "talkback",
    "dwell",
    "switch",
    "gestures",
    "advanced_haptics",
)

/**
 * Determines whether the accessibility service should subscribe to interactive windows and
 * node/content change events. Includes `switch` and `gestures` so on-demand `focus_next` has
 * fresh window occlusion and invalidation without forcing continuous target scanning.
 */
internal fun shouldSubscribeAccessibilityNodeEvents(
    screenOff: Boolean,
    minimized: Boolean,
    autoHiddenInLandscape: Boolean,
    featureEnabled: (String) -> Boolean,
): Boolean {
    if (screenOff || minimized || autoHiddenInLandscape) return false
    return ACCESSIBILITY_NODE_FEATURES.any(featureEnabled)
}

/**
 * Pure-JVM candidate preparation and cycle-safe target selection for `focus_next`:
 * - Applies higher-window occlusion, screen clipping, and touchpad-panel exclusion;
 * - Deduplicates identical/near-identical bounds and prunes tight layout wrappers and
 *   full-screen clickable backdrops that wrap smaller clickable controls;
 * - Preserves accessible large controls (large cards, editors, media surfaces) that are
 *   not merely tight wrappers around smaller clickables;
 * - Breaks parent/child and overlapping-sibling cycles via remembered last target,
 *   innermost-containing fallback, and same-center skipping.
 */
internal object FocusNextSelector {
    const val PENDING_SCAN_TIMEOUT_MS = 500L
    const val MOVE_CANCEL_DIST_DP = 2f

    private const val DEDUP_TOLERANCE_DP = 2f
    private const val CONTAIN_TOLERANCE_DP = 2f
    private const val WRAPPER_CHILD_COVERAGE_PERCENT = 58L
    private const val PANEL_OCCLUSION_PERCENT = 65L
    private const val HIGHER_WINDOW_OCCLUSION_PERCENT = 50L
    private const val BACKDROP_AREA_PERCENT = 70L
    private const val BACKDROP_EDGE_PERCENT = 85L
    private const val SAME_POINT_EPS_PX = 1f

    fun buildCandidatesFromWindows(
        windowsTopToBottom: List<SnapWindowLayer>,
        density: Float,
        screenW: Int = 0,
        screenH: Int = 0,
        panelRect: SnapRect? = null,
    ): List<SnapRect> {
        if (windowsTopToBottom.isEmpty()) return emptyList()
        val visible = ArrayList<SnapRect>(64)
        val occluders = ArrayList<SnapRect>(windowsTopToBottom.size)
        for (layer in windowsTopToBottom) {
            val clippedWin = layer.windowBounds.clippedTo(screenW, screenH)
            for (raw in layer.rawClickables) {
                val rect = raw.clippedTo(screenW, screenH)
                if (rect.isEmpty) continue
                if (isOccluded(rect, occluders)) continue
                visible.add(rect)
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
        return buildCandidates(
            rawClickables = visible,
            density = density,
            screenW = screenW,
            screenH = screenH,
            panelRect = panelRect,
        )
    }

    fun buildCandidates(
        rawClickables: List<SnapRect>,
        density: Float,
        screenW: Int = 0,
        screenH: Int = 0,
        panelRect: SnapRect? = null,
    ): List<SnapRect> {
        if (rawClickables.isEmpty()) return emptyList()
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val minDimPx = (SNAP_MIN_TARGET_DIM_DP * safeDensity).toInt().coerceAtLeast(1)
        val dedupTolPx = (DEDUP_TOLERANCE_DP * safeDensity).toInt().coerceAtLeast(1)
        val containTolPx = (CONTAIN_TOLERANCE_DP * safeDensity).toInt().coerceAtLeast(1)
        val screenArea = if (screenW > 0 && screenH > 0) screenW.toLong() * screenH.toLong() else 0L
        val validPanel = panelRect?.takeIf { !it.isEmpty }

        val sanitized = ArrayList<SnapRect>(rawClickables.size)
        for (raw in rawClickables) {
            val rect = raw.clippedTo(screenW, screenH)
            if (rect.width < minDimPx || rect.height < minDimPx) continue
            if (validPanel != null && rect.overlapArea(validPanel) * 100L >= rect.area * PANEL_OCCLUSION_PERCENT) {
                continue
            }
            sanitized.add(rect)
        }
        if (sanitized.isEmpty()) return emptyList()

        sanitized.sortWith(compareBy<SnapRect>({ it.area }, { it.top }, { it.left }, { it.right }, { it.bottom }))

        val unique = ArrayList<SnapRect>(sanitized.size)
        for (candidate in sanitized) {
            var duplicate = false
            for (existing in unique) {
                if (abs(existing.left - candidate.left) <= dedupTolPx &&
                    abs(existing.top - candidate.top) <= dedupTolPx &&
                    abs(existing.right - candidate.right) <= dedupTolPx &&
                    abs(existing.bottom - candidate.bottom) <= dedupTolPx
                ) {
                    duplicate = true
                    break
                }
            }
            if (!duplicate) unique.add(candidate)
        }

        val kept = ArrayList<SnapRect>(unique.size)
        for (rect in unique) {
            var containedChildren: ArrayList<SnapRect>? = null
            for (child in kept) {
                if (rect.containsRect(child, containTolPx)) {
                    val clippedChild = SnapRect(
                        left = max(rect.left, child.left),
                        top = max(rect.top, child.top),
                        right = min(rect.right, child.right),
                        bottom = min(rect.bottom, child.bottom),
                    )
                    if (!clippedChild.isEmpty) {
                        if (containedChildren == null) containedChildren = ArrayList(4)
                        containedChildren.add(clippedChild)
                    }
                }
            }
            if (containedChildren != null) {
                val coversMostlyScreen = screenArea > 0L && (
                    rect.area * 100L >= screenArea * BACKDROP_AREA_PERCENT ||
                        (rect.width * 100L >= screenW * BACKDROP_EDGE_PERCENT &&
                            rect.height * 100L >= screenH * BACKDROP_EDGE_PERCENT)
                    )
                if (coversMostlyScreen) continue
                val childUnionArea = computeRectsUnionArea(containedChildren)
                if (childUnionArea * 100L >= rect.area * WRAPPER_CHILD_COVERAGE_PERCENT) continue
            }
            kept.add(rect)
        }

        kept.sortWith(compareBy<SnapRect>({ it.top }, { it.left }, { it.area }, { it.right }, { it.bottom }))
        return kept
    }

    fun selectNext(
        candidates: List<SnapRect>,
        x: Float,
        y: Float,
        density: Float,
        lastFocusedRect: SnapRect? = null,
        lastFocusedX: Float = Float.NaN,
        lastFocusedY: Float = Float.NaN,
    ): SnapRect? {
        if (candidates.isEmpty()) return null
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val samePosTolPx = MOVE_CANCEL_DIST_DP * safeDensity
        val currentIndex = resolveCurrentIndex(
            candidates = candidates,
            x = x,
            y = y,
            samePosTolPx = samePosTolPx,
            lastFocusedRect = lastFocusedRect,
            lastFocusedX = lastFocusedX,
            lastFocusedY = lastFocusedY,
        )
        var nextIndex = (currentIndex + 1) % candidates.size
        if (candidates.size > 1 && x.isFinite() && y.isFinite()) {
            var steps = 0
            while (steps < candidates.size &&
                hypot(candidates[nextIndex].centerX - x, candidates[nextIndex].centerY - y) <= SAME_POINT_EPS_PX
            ) {
                nextIndex = (nextIndex + 1) % candidates.size
                steps++
            }
        }
        return candidates[nextIndex]
    }

    private fun resolveCurrentIndex(
        candidates: List<SnapRect>,
        x: Float,
        y: Float,
        samePosTolPx: Float,
        lastFocusedRect: SnapRect?,
        lastFocusedX: Float,
        lastFocusedY: Float,
    ): Int {
        if (lastFocusedRect != null &&
            x.isFinite() && y.isFinite() &&
            lastFocusedX.isFinite() && lastFocusedY.isFinite() &&
            hypot(x - lastFocusedX, y - lastFocusedY) <= samePosTolPx
        ) {
            val rememberedIndex = candidates.indexOf(lastFocusedRect)
            if (rememberedIndex >= 0) return rememberedIndex
        }
        if (!x.isFinite() || !y.isFinite()) return -1
        var bestIndex = -1
        var bestArea = Long.MAX_VALUE
        var bestCenterDist = Float.POSITIVE_INFINITY
        for (i in candidates.indices) {
            val rect = candidates[i]
            if (!rect.contains(x, y)) continue
            val area = rect.area
            val centerDist = hypot(x - rect.centerX, y - rect.centerY)
            if (area < bestArea || (area == bestArea && centerDist < bestCenterDist)) {
                bestIndex = i
                bestArea = area
                bestCenterDist = centerDist
            }
        }
        return bestIndex
    }

    private fun isOccluded(rect: SnapRect, occluders: List<SnapRect>): Boolean {
        if (occluders.isEmpty() || rect.isEmpty) return false
        val cx = rect.centerX
        val cy = rect.centerY
        for (occ in occluders) {
            if (occ.contains(cx, cy) || rect.overlapArea(occ) * 100L >= rect.area * HIGHER_WINDOW_OCCLUSION_PERCENT) {
                return true
            }
        }
        return false
    }
}

/**
 * Pure-JVM tracker for a single time-bounded, single-use pending on-demand `focus_next` scan.
 */
internal class PendingFocusNextTracker(
    private val timeoutMs: Long = FocusNextSelector.PENDING_SCAN_TIMEOUT_MS,
) {
    var isActive: Boolean = false
        private set
    var minScanId: Int = 0
        private set
    var generation: Int = 0
        private set
    var deadlineUptimeMs: Long = 0L
        private set
    private var anchorX: Float = Float.NaN
    private var anchorY: Float = Float.NaN

    fun arm(
        nowUptimeMs: Long,
        generation: Int,
        minScanId: Int,
        x: Float,
        y: Float,
    ): Long {
        isActive = true
        this.generation = generation
        this.minScanId = minScanId
        deadlineUptimeMs = nowUptimeMs + timeoutMs
        anchorX = x
        anchorY = y
        return deadlineUptimeMs
    }

    fun clear() {
        isActive = false
        minScanId = 0
        generation = 0
        deadlineUptimeMs = 0L
        anchorX = Float.NaN
        anchorY = Float.NaN
    }

    fun isExpired(nowUptimeMs: Long): Boolean =
        !isActive || nowUptimeMs > deadlineUptimeMs

    fun needsRescan(completedScanId: Int): Boolean =
        isActive && completedScanId < minScanId

    fun hasCursorMoved(x: Float, y: Float, density: Float): Boolean {
        if (!isActive) return false
        if (!anchorX.isFinite() || !anchorY.isFinite() || !x.isFinite() || !y.isFinite()) return true
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        return hypot(x - anchorX, y - anchorY) > FocusNextSelector.MOVE_CANCEL_DIST_DP * safeDensity
    }

    enum class ConsumeDecision {
        NONE,
        WAIT_FOR_RESCAN,
        CONSUME,
    }

    fun evaluateOnScanComplete(
        nowUptimeMs: Long,
        currentGeneration: Int,
        completedScanId: Int,
        keepIfRescanPending: Boolean,
        eligibleNow: Boolean,
        x: Float,
        y: Float,
        density: Float,
    ): ConsumeDecision {
        if (!isActive) return ConsumeDecision.NONE
        if (!eligibleNow ||
            generation != currentGeneration ||
            nowUptimeMs > deadlineUptimeMs ||
            hasCursorMoved(x, y, density)
        ) {
            clear()
            return ConsumeDecision.NONE
        }
        if (completedScanId < minScanId) {
            if (keepIfRescanPending) return ConsumeDecision.WAIT_FOR_RESCAN
            clear()
            return ConsumeDecision.NONE
        }
        clear()
        return ConsumeDecision.CONSUME
    }
}
