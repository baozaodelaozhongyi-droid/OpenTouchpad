package io.github.opentouchpad

private const val HIGHER_WINDOW_OCCLUSION_PERCENT = 50L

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
 * Returns true when [rect] is occluded by any higher-z-order window rectangle in [occluders]
 * (either its geometric center lies inside an occluder or at least 50% of its area is covered).
 */
internal fun isOccludedByHigherWindow(rect: SnapRect, occluders: List<SnapRect>): Boolean {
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

/**
 * Merges multi-window scan layers ordered from highest z-layer (topmost) to lowest,
 * returning screen-clipped clickable rectangles not occluded by higher interactive windows.
 * Shared by target-snap snapshot building and `focus_next` candidate preparation.
 */
internal fun mergeVisibleClickablesFromWindows(
    windowsTopToBottom: List<SnapWindowLayer>,
    screenW: Int = 0,
    screenH: Int = 0,
): List<SnapRect> {
    if (windowsTopToBottom.isEmpty()) return emptyList()
    val visible = ArrayList<SnapRect>(64)
    val occluders = ArrayList<SnapRect>(windowsTopToBottom.size)
    for (layer in windowsTopToBottom) {
        val clippedWin = layer.windowBounds.clippedTo(screenW, screenH)
        for (raw in layer.rawClickables) {
            val rect = raw.clippedTo(screenW, screenH)
            if (rect.isEmpty) continue
            if (isOccludedByHigherWindow(rect, occluders)) continue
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
    return visible
}
