package io.github.opentouchpad

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun snapRectGeometryHandlesEmptyClippingGapsAndOverlap() {
        val empty = SnapRect(10, 10, 10, 20)
        assertTrue(empty.isEmpty)
        assertEquals(0, empty.width)
        assertEquals(0L, empty.area)
        assertFalse(empty.contains(10f, 15f))
        assertEquals(Float.POSITIVE_INFINITY, empty.distanceTo(10f, 15f), 0f)
        assertEquals(Float.POSITIVE_INFINITY, empty.gapTo(SnapRect(0, 0, 5, 5)), 0f)
        assertEquals(0L, empty.overlapArea(SnapRect(0, 0, 20, 20)))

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
    }

    @Test
    fun buildSnapshotFiltersBackdropsPanelsContainersDuplicatesAndMdpiTiles() {
        val d = 2f
        val screenW = 800
        val screenH = 1600
        val panel = dpRect(60, 620, 280, 160, d)

        val raw = listOf(
            SnapRect(0, 0, 800, 1500), // Full-screen backdrop -> dropped
            dpRect(10, 10, 2, 2, d), // Degenerate < 4dp -> dropped
            dpRect(100, 650, 36, 36, d), // Panel-occluded -> dropped
            dpRect(40, 60, 36, 36, d), // Leaf A
            dpRect(41, 60, 36, 36, d), // Near-duplicate -> deduped
            dpRect(20, 40, 120, 72, d), // Clickable parent card wrapping A -> pruned
            dpRect(20, 200, 260, 48, d), // Wide search bar -> excluded from smallTargets, kept in allClickables
            dpRect(286, 206, 36, 36, d), // Small X icon 6dp right of search bar -> kept
        )

        val snap = buildSnapTargetSnapshot(raw, d, screenW, screenH, panel)
        assertEquals(2, snap.smallTargets.size)
        val leafA = snap.smallTargets.first { it.rect == dpRect(40, 60, 36, 36, d) }
        val iconX = snap.smallTargets.first { it.rect == dpRect(286, 206, 36, 36, d) }
        assertTrue(snap.allClickables.any { it == dpRect(20, 200, 260, 48, d) })
        assertEquals(6f * d * SNAP_GAP_APPROACH_RATIO, iconX.approachRadiusPx, 0.25f)
        assertEquals(SNAP_MAX_APPROACH_RADIUS_DP * d, leafA.approachRadiusPx, 0.25f)

        assertEquals(SnapTargetSnapshot.EMPTY, buildSnapTargetSnapshot(emptyList(), d, screenW, screenH))
        val onlyLarge = buildSnapTargetSnapshot(listOf(dpRect(10, 10, 300, 80, d)), d, screenW, screenH)
        assertTrue(onlyLarge.smallTargets.isEmpty())
        assertEquals(1, onlyLarge.allClickables.size)
        assertEquals(SnapTargetSnapshot.EMPTY, buildSnapTargetSnapshot(listOf(SnapRect(0, 0, 800, 1600)), d, screenW, screenH))

        val mdpi = buildSnapTargetSnapshot(listOf(SnapRect(100, 100, 200, 200)), density = 1f, screenW = 480, screenH = 800)
        assertEquals(1, mdpi.smallTargets.size)
        assertTrue(mdpi.smallTargets.single().sizeFactor in 0.25f..0.40f)
    }

    @Test
    fun denseGridShrinksApproachRadiusAndAttenuatesBraking() {
        val d = 2f
        val isolated = buildSnapTargetSnapshot(listOf(dpRect(100, 100, 36, 36, d)), d, 1000, 2000).smallTargets.single()

        val gridRects = ArrayList<SnapRect>(20)
        for (row in 0 until 4) {
            for (col in 0 until 5) {
                gridRects.add(dpRect(20 + col * 44, 100 + row * 44, 36, 36, d))
            }
        }
        val denseSnap = buildSnapTargetSnapshot(gridRects, d, 1000, 2000)
        assertEquals(20, denseSnap.smallTargets.size)
        val centerTile = denseSnap.smallTargets.first { it.rect == dpRect(20 + 2 * 44, 100 + 1 * 44, 36, 36, d) }

        assertTrue(centerTile.neighborCount >= 8)
        assertTrue(centerTile.densityFactor < isolated.densityFactor * 0.5f)
        assertEquals(8f * d * SNAP_GAP_APPROACH_RATIO, centerTile.approachRadiusPx, 0.2f)
        assertTrue(centerTile.approachRadiusPx * 2f < 8f * d)

        val touching = buildSnapTargetSnapshot(
            listOf(dpRect(20, 20, 36, 36, d), dpRect(56, 20, 36, 36, d)),
            d, 1000, 2000,
        )
        assertTrue(touching.smallTargets.all { it.approachRadiusPx == 0f })
    }

    @Test
    fun fastSweepsPassThroughAtOneToOneEvenAtHighRefreshRate() {
        val d = 2f
        val target = dpRect(100, 100, 36, 36, d)
        val snapshot = buildSnapTargetSnapshot(listOf(target), d, 1000, 2000)
        val state = MutableSnapAssistState()

        // 120Hz fast sweep inside target (small 4px frame delta, 240 dp/s real speed)
        val insideFast = state.adjustStep(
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
        assertEquals(4f, insideFast.first, 0.001f)
        assertEquals(0f, insideFast.second, 0.001f)
        assertEquals(0f, state.lastApproachSteerPx, 0.001f)
        assertNull(state.lockedTarget)

        // Fast approach just outside target -> zero pull
        val approachFast = state.adjustStep(
            x = target.left - 5f * d,
            y = target.centerY,
            dx = 6f,
            dy = 0f,
            cursorSpeedDpPerSec = 180f,
            ballisticsMultiplier = 1f,
            dtSec = 0.016f,
            density = d,
            snapshot = snapshot,
            dragging = false,
        )
        assertEquals(6f, approachFast.first, 0.001f)
        assertEquals(0f, approachFast.second, 0.001f)
        assertEquals(0f, state.lastApproachSteerPx, 0.001f)
    }

    @Test
    fun approachOnlyGuidanceSteersTowardTargetNeverPullsBackwardOrParallelOrStationary() {
        val d = 2f
        val target = dpRect(100, 100, 36, 36, d)
        val snapshot = buildSnapTargetSnapshot(listOf(target), d, 1000, 2000)
        val state = MutableSnapAssistState()

        // 1. Slow direct approach from left (slightly above center): gentle proportional steer toward center.
        val approach = state.adjustStep(
            x = target.left - 5f * d,
            y = target.centerY - 3f * d,
            dx = 2f,
            dy = 0f,
            cursorSpeedDpPerSec = 30f,
            ballisticsMultiplier = 1f,
            dtSec = 0.016f,
            density = d,
            snapshot = snapshot,
            dragging = false,
        )
        assertTrue("Approach steer should gently assist forward motion (got ${approach.first})", approach.first > 2.05f && approach.first < 2.55f)
        assertTrue("Approach steer should gently center Y toward target (got ${approach.second})", approach.second > 0f)
        assertTrue(state.lastApproachSteerPx > 0f)
        assertEquals(target, state.lockedTarget?.rect)

        // 2. Stationary finger (dx=0, dy=0) in approach zone: strictly ZERO drift!
        val still = state.adjustStep(
            x = target.left - 4f * d,
            y = target.centerY,
            dx = 0f,
            dy = 0f,
            cursorSpeedDpPerSec = 0f,
            ballisticsMultiplier = 1f,
            dtSec = 0.016f,
            density = d,
            snapshot = snapshot,
            dragging = false,
        )
        assertEquals(0f to 0f, still)
        assertEquals(0f, state.lastApproachSteerPx, 0.0001f)

        // 3. Moving AWAY (leaving rightward from right edge): strictly ZERO backward pullback!
        val leaving = state.adjustStep(
            x = target.right + 3f * d,
            y = target.centerY,
            dx = 2f,
            dy = 0f,
            cursorSpeedDpPerSec = 30f,
            ballisticsMultiplier = 1f,
            dtSec = 0.016f,
            density = d,
            snapshot = snapshot,
            dragging = false,
        )
        assertEquals(2f, leaving.first, 0.0001f)
        assertEquals(0f, leaving.second, 0.0001f)
        assertEquals(0f, state.lastApproachSteerPx, 0.0001f)
        assertNull(state.lockedTarget)

        // 4. Moving PARALLEL past bottom edge (cosTheta == 0): strictly ZERO sideways deflection!
        val parallel = state.adjustStep(
            x = target.centerX,
            y = target.bottom + 4f * d,
            dx = 2f,
            dy = 0f,
            cursorSpeedDpPerSec = 30f,
            ballisticsMultiplier = 1f,
            dtSec = 0.016f,
            density = d,
            snapshot = snapshot,
            dragging = false,
        )
        assertEquals(2f, parallel.first, 0.0001f)
        assertEquals(0f, parallel.second, 0.0001f)
        assertEquals(0f, state.lastApproachSteerPx, 0.0001f)
    }

    @Test
    fun insideHomingDeceleratesGentlyReleasesOnExitNeverStacksAndRespectsLargeNeighbor() {
        val d = 2f
        val searchBar = dpRect(20, 100, 220, 44, d)
        val iconX = dpRect(246, 105, 34, 34, d) // 6dp gap from searchBar
        val snapshot = buildSnapTargetSnapshot(listOf(searchBar, iconX), d, 1000, 2000)
        val state = MutableSnapAssistState()

        // 1. Inside iconX moving slowly horizontally: gentle deceleration, zero vertical drift.
        var slowDx = 2f
        repeat(10) {
            val res = state.adjustStep(
                x = iconX.centerX,
                y = iconX.centerY - 3f,
                dx = 2f,
                dy = 0f,
                cursorSpeedDpPerSec = 25f,
                ballisticsMultiplier = 1f,
                dtSec = 0.016f,
                density = d,
                snapshot = snapshot,
                dragging = false,
            )
            slowDx = res.first
            assertEquals(0f, res.second, 0.0001f)
        }
        assertTrue("Expected gentle inside deceleration (0.73..0.90x), got ${slowDx / 2f}", slowDx / 2f in 0.73f..0.90f)

        // 2. Pushing outward near right rim releases braking smoothly.
        var exitDx = 0f
        repeat(6) {
            exitDx = state.adjustStep(
                x = iconX.right - 3f,
                y = iconX.centerY,
                dx = 2f,
                dy = 0f,
                cursorSpeedDpPerSec = 25f,
                ballisticsMultiplier = 1f,
                dtSec = 0.016f,
                density = d,
                snapshot = snapshot,
                dragging = false,
            ).first
        }
        assertTrue("Exit intent near rim should release braking (got ${exitDx / 2f}x)", exitDx / 2f > 0.90f)

        // 3. Moving right inside large Search Bar near iconX MUST NOT steer toward iconX!
        state.reset()
        val inBar = state.adjustStep(
            x = searchBar.right - 2f * d,
            y = searchBar.centerY,
            dx = 2f,
            dy = 0f,
            cursorSpeedDpPerSec = 25f,
            ballisticsMultiplier = 1f,
            dtSec = 0.016f,
            density = d,
            snapshot = snapshot,
            dragging = false,
        )
        assertEquals(2f, inBar.first, 0.0001f)
        assertEquals(0f, inBar.second, 0.0001f)
        assertEquals(0f, state.lastApproachSteerPx, 0.0001f)

        // 4. Non-stacking with slow pointer ballistics (0.50x stays 1.0x extra; 0.85x floors near 0.74x).
        val lowState = MutableSnapAssistState()
        repeat(8) {
            val step = lowState.adjustStep(
                x = iconX.centerX,
                y = iconX.centerY,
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
        val midState = MutableSnapAssistState()
        repeat(20) {
            midState.adjustStep(
                x = iconX.centerX,
                y = iconX.centerY,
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
        val combined = 0.85f * midState.currentGain
        assertTrue("Combined gain must not double-stack (got $combined)", combined in 0.73f..0.79f)

        // 5. Dragging & non-finite inputs safely reset and pass through.
        assertEquals(3f to -2f, state.adjustStep(iconX.centerX, iconX.centerY, 3f, -2f, 20f, 1f, 0.016f, d, snapshot, dragging = true))
        assertEquals(1f to 2f, state.adjustStep(Float.NaN, 0f, 1f, 2f, Float.NaN, Float.NaN, Float.NaN, Float.NaN, snapshot, false))
        assertTrue(abs(iconX.centerX - 263f * d) < 1f)
    }
}
