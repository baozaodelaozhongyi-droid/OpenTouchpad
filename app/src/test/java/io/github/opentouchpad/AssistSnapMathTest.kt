package io.github.opentouchpad

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistSnapMathTest {

    private fun dpRect(xDp: Int, yDp: Int, wDp: Int, hDp: Int, density: Float = 2f): SnapRect =
        SnapRect(
            left = (xDp * density).toInt(),
            top = (yDp * density).toInt(),
            right = ((xDp + wDp) * density).toInt(),
            bottom = ((yDp + hDp) * density).toInt(),
        )

    @Test
    fun snapRectGeometryHandlesEmptyClippingGapsAndClickInset() {
        val empty = SnapRect(10, 10, 10, 20)
        assertTrue(empty.isEmpty)
        assertEquals(0, empty.width)
        assertEquals(0L, empty.area)
        assertFalse(empty.contains(10f, 15f))
        assertEquals(Float.POSITIVE_INFINITY, empty.distanceTo(10f, 15f), 0f)
        assertEquals(Float.POSITIVE_INFINITY, empty.gapTo(SnapRect(0, 0, 5, 5)), 0f)
        assertEquals(0L, empty.overlapArea(SnapRect(0, 0, 20, 20)))
        assertEquals(5f to 6f, empty.insetClickPoint(5f, 6f, 4f))

        val r = SnapRect(-10, -20, 110, 120)
        val clipped = r.clippedTo(100, 100)
        assertEquals(SnapRect(0, 0, 100, 100), clipped)
        assertEquals(r, r.clippedTo(0, 0))
        assertTrue(clipped.contains(0f, 0f))
        assertFalse(clipped.contains(100f, 50f))
        assertEquals(0f, clipped.distanceTo(50f, 50f), 0.001f)
        assertEquals(5f, clipped.distanceTo(103f, 104f), 0.001f)

        val a = SnapRect(0, 0, 40, 40)
        val b = SnapRect(50, 0, 90, 40)
        val diag = SnapRect(43, 44, 80, 80)
        assertEquals(10f, a.gapTo(b), 0.001f)
        assertEquals(5f, a.gapTo(diag), 0.001f)
        assertEquals(0f, a.gapTo(SnapRect(30, 30, 60, 60)), 0.001f)
        assertEquals(100L, a.overlapArea(SnapRect(30, 30, 60, 60)))
        assertEquals(0L, a.overlapArea(b))
        assertTrue(SnapRect(0, 0, 100, 100).containsRect(SnapRect(10, 10, 50, 50)))
        assertFalse(SnapRect(0, 0, 40, 40).containsRect(b))

        // Near-miss outside right edge snaps cleanly inside the rect and blends toward center.
        val (sx, sy) = a.insetClickPoint(46f, 20f, insetPx = 8f)
        assertTrue("Snapped X must be strictly inside rect: $sx", sx > a.left && sx < a.right)
        assertEquals(20f, sy, 0.01f)
        // Tiny rect clamps inset to 35% of dimension without inverting bounds.
        val tiny = SnapRect(10, 10, 16, 16)
        val (tx, ty) = tiny.insetClickPoint(25f, 25f, insetPx = 20f)
        assertTrue(tiny.contains(tx, ty))
    }

    @Test
    fun buildSnapshotFiltersBackdropsPanelsContainersAndDuplicates() {
        val d = 2f
        val screenW = 800
        val screenH = 1600
        val panel = dpRect(60, 620, 280, 160, d)

        val raw = listOf(
            SnapRect(0, 0, 800, 1500), // Full-screen clickable backdrop -> dropped
            dpRect(10, 10, 2, 2, d), // Degenerate < 4dp -> dropped
            dpRect(100, 650, 36, 36, d), // Inside panel -> dropped
            dpRect(40, 60, 36, 36, d), // Small leaf A
            dpRect(41, 60, 36, 36, d), // Near-duplicate of A (within 2dp) -> deduped
            dpRect(20, 40, 120, 72, d), // Clickable parent card wrapping leaf A -> pruned from smallTargets
            dpRect(20, 200, 260, 48, d), // Wide search bar -> excluded from smallTargets, kept in allClickables
            dpRect(286, 206, 36, 36, d), // Small X icon 6dp right of search bar -> kept
        )

        val snap = buildSnapTargetSnapshot(raw, d, screenW, screenH, panel)
        assertEquals(2, snap.smallTargets.size)
        // Deterministically ordered and leaf-only
        val leafA = snap.smallTargets.first { it.rect == dpRect(40, 60, 36, 36, d) }
        val iconX = snap.smallTargets.first { it.rect == dpRect(286, 206, 36, 36, d) }
        // Search bar is in allClickables so X's capture radius respects its 6dp gap (6 * 0.42 = 2.52dp)
        assertTrue(snap.allClickables.any { it == dpRect(20, 200, 260, 48, d) })
        assertEquals(6f * d * SNAP_GAP_CAPTURE_RATIO, iconX.captureRadiusPx, 0.25f)
        // Leaf A's ancestor card does not collapse leaf A's capture radius; nearest sibling is far away -> full 7dp
        assertEquals(SNAP_MAX_CAPTURE_RADIUS_DP * d, leafA.captureRadiusPx, 0.25f)

        // Empty or all-large snapshots stay safe
        assertEquals(SnapTargetSnapshot.EMPTY, buildSnapTargetSnapshot(emptyList(), d, screenW, screenH))
        val onlyLarge = buildSnapTargetSnapshot(listOf(dpRect(10, 10, 300, 80, d)), d, screenW, screenH)
        assertTrue(onlyLarge.smallTargets.isEmpty())
        assertEquals(1, onlyLarge.allClickables.size)
        assertEquals(SnapTargetSnapshot.EMPTY, buildSnapTargetSnapshot(listOf(SnapRect(0, 0, 800, 1600)), d, screenW, screenH))

        // MDPI (density = 1.0) 100x100px tile (100dp square) stays eligible with light sizeFactor.
        val mdpi = buildSnapTargetSnapshot(listOf(SnapRect(100, 100, 200, 200)), density = 1f, screenW = 480, screenH = 800)
        assertEquals(1, mdpi.smallTargets.size)
        assertTrue(mdpi.smallTargets.single().sizeFactor in 0.25f..0.40f)
    }

    @Test
    fun denseGridShrinksCaptureRadiusAndAttenuatesDeceleration() {
        val d = 2f
        val isolatedSnap = buildSnapTargetSnapshot(listOf(dpRect(100, 100, 36, 36, d)), d, 1000, 2000)
        val isolated = isolatedSnap.smallTargets.single()

        // 5x4 dense grid of 36dp buttons with 8dp gap
        val gridRects = ArrayList<SnapRect>(20)
        for (row in 0 until 4) {
            for (col in 0 until 5) {
                gridRects.add(dpRect(20 + col * 44, 100 + row * 44, 36, 36, d))
            }
        }
        val denseSnap = buildSnapTargetSnapshot(gridRects, d, 1000, 2000)
        assertEquals(20, denseSnap.smallTargets.size)
        val centerTile = denseSnap.smallTargets.first { it.rect == dpRect(20 + 2 * 44, 100 + 1 * 44, 36, 36, d) }

        assertTrue("Center dense tile should detect many neighbors (${centerTile.neighborCount})", centerTile.neighborCount >= 8)
        assertTrue("Dense grid densityFactor (${centerTile.densityFactor}) must be far below isolated (${isolated.densityFactor})", centerTile.densityFactor < isolated.densityFactor * 0.5f)
        assertEquals(8f * d * SNAP_GAP_CAPTURE_RATIO, centerTile.captureRadiusPx, 0.2f)
        assertTrue("Capture radii of adjacent buttons must never overlap", centerTile.captureRadiusPx * 2f < 8f * d)

        // Touching buttons (gap == 0) must produce zero outside capture radius
        val touching = buildSnapTargetSnapshot(
            listOf(dpRect(20, 20, 36, 36, d), dpRect(56, 20, 36, 36, d)),
            d, 1000, 2000,
        )
        assertTrue(touching.smallTargets.all { it.captureRadiusPx == 0f })
    }

    @Test
    fun fastSweepsPassThroughFreelyEvenAtHighRefreshRatesWithSmallFrameDeltas() {
        val d = 2f
        val target = dpRect(100, 100, 36, 36, d)
        val snapshot = buildSnapTargetSnapshot(listOf(target), d, 1000, 2000)
        val state = MutableSnapAssistState()

        // Simulate 120Hz fast sweep (small 4px per-frame delta, but real speed is 240 dp/s!).
        // Old implementation trapped this because hypot(dx, dy) < 8dp; new engine passes 1:1.
        val step = state.adjustStep(
            x = target.centerX,
            y = target.centerY,
            dx = 4f,
            dy = 0f,
            cursorSpeedDpPerSec = 240f,
            ballisticsMultiplier = 1f,
            dtSec = 1f / 120f,
            density = d,
            snapshot = snapshot,
            dragging = false,
        )
        assertEquals(4f, step.first, 0.001f)
        assertEquals(0f, step.second, 0.001f)
        assertNull("Fast flick above hide threshold must suppress highlight strobing", state.highlightedTarget)

        // Moderate crossing speed (160 dp/s > 145 cutoff): still 1.0x gain (zero slowdown), no lateral pull.
        val cross = state.adjustStep(
            x = target.centerX,
            y = target.centerY,
            dx = 6f,
            dy = 0f,
            cursorSpeedDpPerSec = 160f,
            ballisticsMultiplier = 1f,
            dtSec = 0.016f,
            density = d,
            snapshot = snapshot,
            dragging = false,
        )
        assertEquals(6f, cross.first, 0.001f)
        assertEquals(0f, cross.second, 0.001f)
    }

    @Test
    fun slowInsideHomingDeceleratesGentlyNeverPullsLaterallyAndReleasesOnExit() {
        val d = 2f
        val target = dpRect(100, 100, 36, 36, d)
        val snapshot = buildSnapTargetSnapshot(listOf(target), d, 1000, 2000)
        val state = MutableSnapAssistState()

        // Outside the rect moving slowly: ZERO magnetic pull and ZERO exterior deceleration.
        val outside = state.adjustStep(
            x = target.left - 8f,
            y = target.top - 4f,
            dx = 2f,
            dy = 0f,
            cursorSpeedDpPerSec = 25f,
            ballisticsMultiplier = 1f,
            dtSec = 0.016f,
            density = d,
            snapshot = snapshot,
            dragging = false,
        )
        assertEquals(2f, outside.first, 0.001f)
        assertEquals(0f, outside.second, 0.001f)
        assertEquals(target, state.highlightedTarget?.rect)
        assertFalse(state.highlightedInside)

        // Inside the center moving slowly horizontally: gentle deceleration, strictly ZERO Y deflection.
        var lastDx = 2f
        repeat(8) {
            val res = state.adjustStep(
                x = target.centerX,
                y = target.centerY - 4f,
                dx = 2f,
                dy = 0f,
                cursorSpeedDpPerSec = 25f,
                ballisticsMultiplier = 1f,
                dtSec = 0.016f,
                density = d,
                snapshot = snapshot,
                dragging = false,
            )
            lastDx = res.first
            assertEquals("Must never pull cursor vertically off-axis", 0f, res.second, 0.0001f)
        }
        assertTrue("Expected gentle deceleration (0.72..0.90x), got ${lastDx / 2f}", lastDx / 2f in 0.71f..0.90f)
        assertTrue(state.highlightedInside)

        // Pushing outward near the right rim releases braking rapidly.
        var exitDx = 0f
        repeat(6) {
            val res = state.adjustStep(
                x = target.right - 4f,
                y = target.centerY,
                dx = 2f,
                dy = 0f,
                cursorSpeedDpPerSec = 25f,
                ballisticsMultiplier = 1f,
                dtSec = 0.016f,
                density = d,
                snapshot = snapshot,
                dragging = false,
            )
            exitDx = res.first
        }
        assertTrue("Outward exit near rim must release braking (got ${exitDx / 2f}x)", exitDx / 2f > 0.90f)

        // Dragging immediately resets highlight and passes through untouched.
        val dragged = state.adjustStep(
            x = target.centerX,
            y = target.centerY,
            dx = 5f,
            dy = -3f,
            cursorSpeedDpPerSec = 20f,
            ballisticsMultiplier = 1f,
            dtSec = 0.016f,
            density = d,
            snapshot = snapshot,
            dragging = true,
        )
        assertEquals(5f to -3f, dragged)
        assertNull(state.highlightedTarget)
        assertEquals(1f, state.currentGain, 0.001f)
    }

    @Test
    fun decelerationNeverDoubleStacksWithSlowPointerBallistics() {
        val d = 2f
        val target = dpRect(100, 100, 32, 32, d)
        val snapshot = buildSnapTargetSnapshot(listOf(target), d, 1000, 2000)

        // User already has slow pointer multiplier 0.50x (< 0.72x): snap must apply 1.0x extra gain.
        val stateLow = MutableSnapAssistState()
        repeat(10) {
            val step = stateLow.adjustStep(
                x = target.centerX,
                y = target.centerY,
                dx = 2f,
                dy = 0f,
                cursorSpeedDpPerSec = 20f,
                ballisticsMultiplier = 0.50f,
                dtSec = 0.016f,
                density = d,
                snapshot = snapshot,
                dragging = false,
            )
            assertEquals(2f, step.first, 0.001f)
        }

        // User has moderate slow multiplier 0.85x: combined gain floors at ~0.72x, never 0.85 * 0.72 = 0.61x.
        val stateMid = MutableSnapAssistState()
        repeat(20) {
            stateMid.adjustStep(
                x = target.centerX,
                y = target.centerY,
                dx = 2f,
                dy = 0f,
                cursorSpeedDpPerSec = 20f,
                ballisticsMultiplier = 0.85f,
                dtSec = 0.016f,
                density = d,
                snapshot = snapshot,
                dragging = false,
            )
        }
        val combined = 0.85f * stateMid.currentGain
        assertTrue("Combined gain should stay near 0.72x without double-stacking (got $combined)", combined >= 0.71f && combined <= 0.76f)
    }

    @Test
    fun clickEdgeSnapRescuesWhitespaceNearMissWithoutHijackingLargeNeighbor() {
        val d = 2f
        val searchBar = dpRect(20, 100, 220, 44, d)
        val clearIcon = dpRect(246, 105, 34, 34, d) // 6dp gap from search bar
        val isolatedPlus = dpRect(320, 105, 34, 34, d)
        val snapshot = buildSnapTargetSnapshot(listOf(searchBar, clearIcon, isolatedPlus), d, 1000, 2000)
        val state = MutableSnapAssistState()

        // 1. Hovering 5dp outside isolated `+` in whitespace rescues click into `+`.
        val missX = isolatedPlus.left - 5f * d
        val missY = isolatedPlus.centerY
        val rescued = state.resolveClickPoint(missX, missY, d, snapshot)
        assertTrue(rescued.wasEdgeSnapped)
        assertEquals(isolatedPlus, rescued.snappedTarget?.rect)
        assertTrue("Rescued click must land strictly inside `+`", isolatedPlus.contains(rescued.x, rescued.y))

        // 2. Clicking inside `+` preserves exact click coordinates while reporting target.
        val direct = state.resolveClickPoint(isolatedPlus.left + 6f, isolatedPlus.top + 8f, d, snapshot)
        assertFalse(direct.wasEdgeSnapped)
        assertEquals(isolatedPlus, direct.snappedTarget?.rect)
        assertEquals(isolatedPlus.left + 6f, direct.x, 0.001f)
        assertEquals(isolatedPlus.top + 8f, direct.y, 0.001f)

        // 3. Cursor inside large Search Bar right near its right edge MUST NOT be hijacked by `X`.
        val inBarX = searchBar.right - 2f * d
        val inBarY = searchBar.centerY
        val barClick = state.resolveClickPoint(inBarX, inBarY, d, snapshot)
        assertFalse(barClick.wasEdgeSnapped)
        assertNull(barClick.snappedTarget)
        assertEquals(inBarX, barClick.x, 0.001f)
        assertEquals(inBarY, barClick.y, 0.001f)

        // 4. Cursor far in open space stays untouched.
        val far = state.resolveClickPoint(10f, 10f, d, snapshot)
        assertFalse(far.wasEdgeSnapped)
        assertNull(far.snappedTarget)
        assertEquals(10f, far.x, 0.001f)
    }

    @Test
    fun hoverUpdateHysteresisWindowBoundsAndNonFiniteInputsAreSafe() {
        val d = 2f
        val a = dpRect(100, 100, 36, 36, d)
        val b = dpRect(150, 100, 36, 36, d) // 14dp gap -> captureRadius = 14 * 0.42 = 5.88dp
        val snapshot = buildSnapTargetSnapshot(listOf(a, b), d, 1000, 2000)
        val state = MutableSnapAssistState()

        val hoverA = state.updateHover(a.right + 4f * d, a.centerY, d, snapshot, active = true)
        assertEquals(a, hoverA.target?.rect)
        assertFalse(hoverA.inside)

        // Previous highlight retains tie-break preference within its capture radius.
        val sticky = resolveSnapAim(a.right + 4.5f * d, a.centerY, d, snapshot, allowEdgeCapture = true, previous = hoverA.target)
        assertEquals(a, sticky.target?.rect)

        val inactive = state.updateHover(a.centerX, a.centerY, d, snapshot, active = false)
        assertNull(inactive.target)
        assertNull(state.highlightedTarget)

        // Non-finite inputs safely no-op.
        val nanStep = state.adjustStep(Float.NaN, 0f, 1f, 2f, Float.NaN, Float.NaN, Float.NaN, Float.NaN, snapshot, false)
        assertEquals(1f to 2f, nanStep)
        val nanClick = state.resolveClickPoint(Float.NaN, 10f, d, snapshot)
        assertFalse(nanClick.wasEdgeSnapped)
        assertNull(nanClick.snappedTarget)

        val win = computeSnapHighlightWindowBounds(SnapRect(100, 200, 180, 260), paddingPx = 12)
        assertEquals(SnapRect(88, 188, 192, 272), win)
        assertEquals(SnapRect(100, 200, 180, 260), computeSnapHighlightWindowBounds(SnapRect(100, 200, 180, 260), paddingPx = -5))
        assertTrue(abs(a.centerX - 118f * d) < 1f)
    }
}
