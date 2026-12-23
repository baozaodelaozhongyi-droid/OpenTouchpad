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
    fun snapModeIdsRoundTripAndFallBackToBalanced() {
        assertEquals(AssistSnapMode.BALANCED, AssistSnapMode.DEFAULT)
        assertEquals(AssistSnapMode.BALANCED, AssistSnapMode.fromId(null))
        assertEquals(AssistSnapMode.BALANCED, AssistSnapMode.fromId("unknown"))
        for (mode in AssistSnapMode.entries) {
            assertEquals(mode, AssistSnapMode.fromId(mode.id))
        }
        assertFalse(AssistSnapMode.LIGHT.showHighlight)
        assertFalse(AssistSnapMode.LIGHT.clickEdgeSnap)
        assertTrue(AssistSnapMode.LIGHT.maxApproachSteer > 0f)

        assertTrue(AssistSnapMode.BALANCED.showHighlight)
        assertTrue(AssistSnapMode.BALANCED.clickEdgeSnap)
        assertEquals(0f, AssistSnapMode.BALANCED.maxApproachSteer, 0f)

        assertTrue(AssistSnapMode.STRONG.showHighlight)
        assertTrue(AssistSnapMode.STRONG.clickEdgeSnap)
        assertTrue(AssistSnapMode.STRONG.maxApproachSteer > AssistSnapMode.LIGHT.maxApproachSteer)
        assertTrue(AssistSnapMode.STRONG.maxInsideBrake > AssistSnapMode.BALANCED.maxInsideBrake)
        assertTrue(AssistSnapMode.BALANCED.maxInsideBrake > AssistSnapMode.LIGHT.maxInsideBrake)
    }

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

        val (sx, sy) = a.insetClickPoint(46f, 20f, insetPx = 8f)
        assertTrue("Snapped X must be strictly inside rect: $sx", sx > a.left && sx < a.right)
        assertEquals(20f, sy, 0.01f)
        val tiny = SnapRect(10, 10, 16, 16)
        val (tx, ty) = tiny.insetClickPoint(25f, 25f, insetPx = 20f)
        assertTrue(tiny.contains(tx, ty))
    }

    @Test
    fun buildSnapshotFiltersBackdropsPanelsContainersDuplicatesAndComputesModeRadii() {
        val d = 2f
        val screenW = 800
        val screenH = 1600
        val panel = dpRect(60, 620, 280, 160, d)

        val raw = listOf(
            SnapRect(0, 0, 800, 1500),
            dpRect(10, 10, 2, 2, d),
            dpRect(100, 650, 36, 36, d),
            dpRect(40, 60, 36, 36, d),
            dpRect(41, 60, 36, 36, d),
            dpRect(20, 40, 120, 72, d),
            dpRect(20, 200, 260, 48, d),
            dpRect(286, 206, 36, 36, d),
        )

        val snap = buildSnapTargetSnapshot(raw, d, screenW, screenH, panel)
        assertEquals(2, snap.smallTargets.size)
        val leafA = snap.smallTargets.first { it.rect == dpRect(40, 60, 36, 36, d) }
        val iconX = snap.smallTargets.first { it.rect == dpRect(286, 206, 36, 36, d) }
        assertTrue(snap.allClickables.any { it == dpRect(20, 200, 260, 48, d) })
        assertEquals(6f * d * AssistSnapMode.BALANCED.gapRadiusRatio, iconX.outerRadiusPx(AssistSnapMode.BALANCED, d), 0.25f)
        assertEquals(6f * d * AssistSnapMode.STRONG.gapRadiusRatio, iconX.outerRadiusPx(AssistSnapMode.STRONG, d), 0.25f)
        assertEquals(AssistSnapMode.BALANCED.maxOuterRadiusDp * d, leafA.outerRadiusPx(AssistSnapMode.BALANCED, d), 0.25f)
        assertEquals(AssistSnapMode.STRONG.maxOuterRadiusDp * d, leafA.outerRadiusPx(AssistSnapMode.STRONG, d), 0.25f)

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
    fun denseGridShrinksOuterRadiusAndAttenuatesDecelerationAcrossAllTiers() {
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
        for (mode in AssistSnapMode.entries) {
            val r = centerTile.outerRadiusPx(mode, d)
            assertTrue("Adjacent outer radii must never overlap in $mode (r=$r)", r * 2f < 8f * d)
        }

        val touching = buildSnapTargetSnapshot(
            listOf(dpRect(20, 20, 36, 36, d), dpRect(56, 20, 36, 36, d)),
            d, 1000, 2000,
        )
        for (mode in AssistSnapMode.entries) {
            assertTrue(touching.smallTargets.all { it.outerRadiusPx(mode, d) == 0f })
        }
    }

    @Test
    fun fastSweepsPassThroughAtOneToOneAcrossAllThreeTiers() {
        val d = 2f
        val target = dpRect(100, 100, 36, 36, d)
        val snapshot = buildSnapTargetSnapshot(listOf(target), d, 1000, 2000)

        for (mode in AssistSnapMode.entries) {
            val state = MutableSnapAssistState()
            val fastInside = state.adjustStep(
                x = target.centerX,
                y = target.centerY,
                dx = 4f,
                dy = 0f,
                cursorSpeedDpPerSec = 260f,
                ballisticsMultiplier = 1f,
                dtSec = 1f / 120f,
                density = d,
                snapshot = snapshot,
                dragging = false,
                mode = mode,
            )
            assertEquals("Fast sweep inside must pass 1:1 in $mode", 4f, fastInside.first, 0.001f)
            assertEquals(0f, fastInside.second, 0.001f)
            assertNull("Fast sweep must suppress highlight in $mode", state.highlightedTarget)
            assertEquals(0f, state.lastApproachSteerPx, 0.001f)

            val fastOutside = state.adjustStep(
                x = target.left - 5f * d,
                y = target.centerY,
                dx = 6f,
                dy = 0f,
                cursorSpeedDpPerSec = 200f,
                ballisticsMultiplier = 1f,
                dtSec = 0.016f,
                density = d,
                snapshot = snapshot,
                dragging = false,
                mode = mode,
            )
            assertEquals("Fast outside sweep must not steer in $mode", 6f, fastOutside.first, 0.001f)
            assertEquals(0f, fastOutside.second, 0.001f)
            assertEquals(0f, state.lastApproachSteerPx, 0.001f)
        }
    }

    @Test
    fun lightBalancedAndStrongTiersDeliverDistinctOrderedBehavior() {
        val d = 2f
        val target = dpRect(100, 100, 36, 36, d)
        val snapshot = buildSnapTargetSnapshot(listOf(target), d, 1000, 2000)

        // 1. Inside steady-state deceleration strictly orders: LIGHT (gentlest) > BALANCED > STRONG (firmest).
        fun steadyInsideGain(mode: AssistSnapMode): Float {
            val s = MutableSnapAssistState()
            repeat(24) {
                val step = s.adjustStep(
                    x = target.centerX,
                    y = target.centerY,
                    dx = 2f,
                    dy = 0f,
                    cursorSpeedDpPerSec = 25f,
                    ballisticsMultiplier = 1f,
                    dtSec = 0.016f,
                    density = d,
                    snapshot = snapshot,
                    dragging = false,
                    mode = mode,
                )
                assertEquals(0f, step.second, 0.0001f)
            }
            return s.currentGain
        }
        val gainLight = steadyInsideGain(AssistSnapMode.LIGHT)
        val gainBalanced = steadyInsideGain(AssistSnapMode.BALANCED)
        val gainStrong = steadyInsideGain(AssistSnapMode.STRONG)
        assertTrue("Expected gain ordering LIGHT ($gainLight) > BALANCED ($gainBalanced) > STRONG ($gainStrong)", gainLight > gainBalanced && gainBalanced > gainStrong)
        assertTrue(gainLight in 0.70f..0.75f)
        assertTrue(gainBalanced in 0.62f..0.67f)
        assertTrue(gainStrong in 0.52f..0.57f)

        // 2. Exterior slow approach behavior:
        //    - BALANCED: zero pull + highlight ON
        //    - LIGHT: subtle approach steer + highlight OFF
        //    - STRONG: stronger approach steer + highlight ON
        fun approachOnce(mode: AssistSnapMode): Triple<Pair<Float, Float>, Float, SnapTarget?> {
            val s = MutableSnapAssistState()
            val step = s.adjustStep(
                x = target.left - 5f * d,
                y = target.centerY - 3f * d,
                dx = 2f,
                dy = 0f,
                cursorSpeedDpPerSec = 25f,
                ballisticsMultiplier = 1f,
                dtSec = 0.016f,
                density = d,
                snapshot = snapshot,
                dragging = false,
                mode = mode,
            )
            return Triple(step, s.lastApproachSteerPx, s.highlightedTarget)
        }
        val (stepBal, steerBal, hlBal) = approachOnce(AssistSnapMode.BALANCED)
        val (stepLight, steerLight, hlLight) = approachOnce(AssistSnapMode.LIGHT)
        val (stepStrong, steerStrong, hlStrong) = approachOnce(AssistSnapMode.STRONG)

        assertEquals(2f, stepBal.first, 0.0001f)
        assertEquals(0f, stepBal.second, 0.0001f)
        assertEquals(0f, steerBal, 0.0001f)
        assertEquals(target, hlBal?.rect)

        assertTrue("LIGHT should apply subtle approach steer ($steerLight)", steerLight > 0f)
        assertTrue(stepLight.first > 2f && stepLight.second > 0f)
        assertNull("LIGHT must not show visual highlight", hlLight)

        assertTrue("STRONG steer ($steerStrong) must exceed LIGHT steer ($steerLight)", steerStrong > steerLight)
        assertEquals(target, hlStrong?.rect)

        // 3. Moving AWAY or PARALLEL never pulls back in ANY tier (including STRONG!).
        for (mode in AssistSnapMode.entries) {
            val s = MutableSnapAssistState()
            val leave = s.adjustStep(
                x = target.right + 3f * d,
                y = target.centerY,
                dx = 2f,
                dy = 0f,
                cursorSpeedDpPerSec = 25f,
                ballisticsMultiplier = 1f,
                dtSec = 0.016f,
                density = d,
                snapshot = snapshot,
                dragging = false,
                mode = mode,
            )
            assertEquals("Zero pullback on exit in $mode", 2f, leave.first, 0.0001f)
            assertEquals(0f, leave.second, 0.0001f)
            assertEquals(0f, s.lastApproachSteerPx, 0.0001f)

            val parallel = s.adjustStep(
                x = target.centerX,
                y = target.bottom + 4f * d,
                dx = 2f,
                dy = 0f,
                cursorSpeedDpPerSec = 25f,
                ballisticsMultiplier = 1f,
                dtSec = 0.016f,
                density = d,
                snapshot = snapshot,
                dragging = false,
                mode = mode,
            )
            assertEquals("Zero parallel deflection in $mode", 2f, parallel.first, 0.0001f)
            assertEquals(0f, parallel.second, 0.0001f)
            assertEquals(0f, s.lastApproachSteerPx, 0.0001f)
        }
    }

    @Test
    fun exitReleaseNonStackingAndClickRescueRespectTierRulesAndAntiHijack() {
        val d = 2f
        val searchBar = dpRect(20, 100, 220, 44, d)
        val clearIcon = dpRect(246, 105, 34, 34, d)
        val isolatedPlus = dpRect(320, 105, 34, 34, d)
        val snapshot = buildSnapTargetSnapshot(listOf(searchBar, clearIcon, isolatedPlus), d, 1000, 2000)

        // Exit release near rim in STRONG tier still glides out smoothly.
        val exitState = MutableSnapAssistState()
        repeat(8) {
            exitState.adjustStep(isolatedPlus.centerX, isolatedPlus.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, AssistSnapMode.STRONG)
        }
        var exitDx = 0f
        repeat(8) {
            exitDx = exitState.adjustStep(isolatedPlus.right - 3f, isolatedPlus.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, AssistSnapMode.STRONG).first
        }
        assertTrue("Exit intent near rim must release STRONG braking (got ${exitDx / 2f}x)", exitDx / 2f > 0.88f)

        // Non-stacking with slow pointer ballistics (0.50x stays 1.0x extra; 0.85x floors at mode target).
        val lowState = MutableSnapAssistState()
        repeat(8) {
            val step = lowState.adjustStep(isolatedPlus.centerX, isolatedPlus.centerY, 2f, 0f, 20f, 0.50f, 0.016f, d, snapshot, false, AssistSnapMode.STRONG)
            assertEquals(2f, step.first, 0.001f)
        }
        val midState = MutableSnapAssistState()
        repeat(20) {
            midState.adjustStep(isolatedPlus.centerX, isolatedPlus.centerY, 2f, 0f, 20f, 0.85f, 0.016f, d, snapshot, false, AssistSnapMode.BALANCED)
        }
        assertTrue(0.85f * midState.currentGain in 0.62f..0.67f)

        // Click rescue behavior per tier:
        val clickState = MutableSnapAssistState()
        val miss6dpX = isolatedPlus.left - 6f * d
        val miss10dpX = isolatedPlus.left - 10f * d
        val y = isolatedPlus.centerY

        // LIGHT: never warps near-miss clicks
        val lightClick = clickState.resolveClickPoint(miss6dpX, y, d, snapshot, AssistSnapMode.LIGHT)
        assertFalse(lightClick.wasEdgeSnapped)
        assertNull(lightClick.snappedTarget)
        assertEquals(miss6dpX, lightClick.x, 0.001f)

        // BALANCED: rescues 6dp (<= 8.5dp), leaves 10dp (> 8.5dp) untouched
        val bal6 = clickState.resolveClickPoint(miss6dpX, y, d, snapshot, AssistSnapMode.BALANCED)
        assertTrue(bal6.wasEdgeSnapped)
        assertTrue(isolatedPlus.contains(bal6.x, bal6.y))
        val bal10 = clickState.resolveClickPoint(miss10dpX, y, d, snapshot, AssistSnapMode.BALANCED)
        assertFalse(bal10.wasEdgeSnapped)

        // STRONG: rescues wider 10dp (<= 12dp) on isolated target
        val strong10 = clickState.resolveClickPoint(miss10dpX, y, d, snapshot, AssistSnapMode.STRONG)
        assertTrue(strong10.wasEdgeSnapped)
        assertTrue(isolatedPlus.contains(strong10.x, strong10.y))

        // Inside target preserves exact coordinates
        val direct = clickState.resolveClickPoint(isolatedPlus.left + 6f, isolatedPlus.top + 8f, d, snapshot, AssistSnapMode.STRONG)
        assertFalse(direct.wasEdgeSnapped)
        assertEquals(isolatedPlus, direct.snappedTarget?.rect)

        // Inside large Search Bar near `X` MUST NOT hijack highlight, steer, or click in ANY tier!
        val inBarX = searchBar.right - 2f * d
        for (mode in AssistSnapMode.entries) {
            val s = MutableSnapAssistState()
            val step = s.adjustStep(inBarX, searchBar.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, mode)
            assertEquals(2f, step.first, 0.0001f)
            assertEquals(0f, s.lastApproachSteerPx, 0.0001f)
            assertNull(s.highlightedTarget)
            val click = s.resolveClickPoint(inBarX, searchBar.centerY, d, snapshot, mode)
            assertFalse(click.wasEdgeSnapped)
            assertNull(click.snappedTarget)
        }
    }

    @Test
    fun hoverUpdateDraggingWindowBoundsAndNonFiniteInputsAreSafe() {
        val d = 2f
        val a = dpRect(100, 100, 36, 36, d)
        val b = dpRect(150, 100, 36, 36, d)
        val snapshot = buildSnapTargetSnapshot(listOf(a, b), d, 1000, 2000)
        val state = MutableSnapAssistState()

        val hoverBal = state.updateHover(a.right + 4f * d, a.centerY, d, snapshot, active = true, mode = AssistSnapMode.BALANCED)
        assertEquals(a, hoverBal.target?.rect)
        assertFalse(hoverBal.inside)

        // Switching to LIGHT immediately clears hover highlight.
        val hoverLight = state.updateHover(a.centerX, a.centerY, d, snapshot, active = true, mode = AssistSnapMode.LIGHT)
        assertNull(hoverLight.target)
        assertNull(state.highlightedTarget)

        val sticky = resolveSnapAim(a.right + 4.5f * d, a.centerY, d, snapshot, allowEdgeCapture = true, previous = hoverBal.target, mode = AssistSnapMode.BALANCED)
        assertEquals(a, sticky.target?.rect)

        val dragged = state.adjustStep(a.centerX, a.centerY, 5f, -3f, 20f, 1f, 0.016f, d, snapshot, dragging = true, mode = AssistSnapMode.STRONG)
        assertEquals(5f to -3f, dragged)
        assertNull(state.highlightedTarget)

        val nanStep = state.adjustStep(Float.NaN, 0f, 1f, 2f, Float.NaN, Float.NaN, Float.NaN, Float.NaN, snapshot, false, AssistSnapMode.STRONG)
        assertEquals(1f to 2f, nanStep)
        val nanClick = state.resolveClickPoint(Float.NaN, 10f, d, snapshot, AssistSnapMode.STRONG)
        assertFalse(nanClick.wasEdgeSnapped)
        assertNull(nanClick.snappedTarget)

        assertEquals(SnapRect(88, 188, 192, 272), computeSnapHighlightWindowBounds(SnapRect(100, 200, 180, 260), paddingPx = 12))
        assertEquals(SnapRect(100, 200, 180, 260), computeSnapHighlightWindowBounds(SnapRect(100, 200, 180, 260), paddingPx = -5))
        assertTrue(abs(a.centerX - 118f * d) < 1f)
    }
}
