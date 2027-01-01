package io.github.opentouchpad

import java.util.AbstractList
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt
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
    fun snapThreeSlidersClampAndScaleIndependently() {
        val zero = AssistSnapConfig.fromSettings(strengthPercent = -10, brakePercent = -5, radiusDp = -2)
        val low = AssistSnapConfig.fromSettings(strengthPercent = 20, brakePercent = 45, radiusDp = 12)
        val def = AssistSnapConfig.DEFAULT
        val high = AssistSnapConfig.fromSettings(strengthPercent = 80, brakePercent = 45, radiusDp = 12)
        val max = AssistSnapConfig.fromSettings(strengthPercent = 150, brakePercent = 120, radiusDp = 50)

        assertEquals(0, zero.strengthPercent)
        assertEquals(0, zero.brakePercent)
        assertEquals(0, zero.radiusDp)
        assertFalse(zero.snapEnabled)
        assertFalse(zero.outerSnapEnabled)
        assertEquals(0f, zero.maxInsideBrake, 0f)
        assertEquals(0f, zero.maxApproachSteer, 0f)
        assertEquals(0f, zero.releaseCenterPullFraction, 0f)

        assertEquals(0.40f, low.releaseCenterPullFraction, 0.0001f)

        assertEquals(60, def.strengthPercent)
        assertEquals(45, def.brakePercent)
        assertEquals(12, def.radiusDp)
        assertTrue(def.snapEnabled)
        assertTrue(def.outerSnapEnabled)
        assertEquals(0.80f, def.releaseCenterPullFraction, 0.0001f)

        assertEquals(1f, high.releaseCenterPullFraction, 0.0001f)

        assertEquals(100, max.strengthPercent)
        assertEquals(80, max.brakePercent)
        assertEquals(24, max.radiusDp)
        assertTrue(max.snapEnabled)
        assertEquals(0.80f, max.maxInsideBrake, 0.0001f)
        assertEquals(1f, max.releaseCenterPullFraction, 0.0001f)
        assertTrue(max.maxApproachSteer > def.maxApproachSteer)
        assertTrue(max.gapRadiusRatio < 0.50f)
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
    fun buildSnapshotFiltersBackdropsPanelsContainersDuplicatesAndComputesUnifiedOuterRadius() {
        val d = 2f
        val screenW = 800
        val screenH = 1600
        val panel = dpRect(60, 620, 280, 160, d)
        val cfgWide = AssistSnapConfig.fromSettings(strengthPercent = 80, brakePercent = 50, radiusDp = 18)
        val cfgZero = AssistSnapConfig.fromSettings(strengthPercent = 80, brakePercent = 50, radiusDp = 0)

        val raw = listOf(
            SnapRect(0, 0, 800, 1500),
            dpRect(10, 10, 2, 2, d),
            dpRect(100, 650, 36, 36, d),
            dpRect(40, 60, 36, 36, d),
            dpRect(41, 60, 36, 36, d),
            dpRect(36, 56, 44, 44, d),
            dpRect(10, 180, 350, 480, d),
            dpRect(366, 206, 30, 30, d),
        )

        val snap = buildSnapTargetSnapshot(raw, d, screenW, screenH, panel)
        assertEquals(2, snap.smallTargets.size)
        val leafA = snap.smallTargets.first { it.rect == dpRect(40, 60, 36, 36, d) }
        val iconX = snap.smallTargets.first { it.rect == dpRect(366, 206, 30, 30, d) }
        assertTrue(snap.allClickables.any { it == dpRect(10, 180, 350, 480, d) })
        assertEquals(6f * d * cfgWide.gapRadiusRatio, iconX.outerRadiusPx(cfgWide, d), 0.25f)
        assertEquals(18f * d, leafA.outerRadiusPx(cfgWide, d), 0.25f)
        assertEquals(18f, leafA.outerRadiusPx(cfgWide, Float.NaN), 0.25f)
        assertEquals(0f, leafA.outerRadiusPx(cfgZero, d), 0f)
        assertEquals(0f, leafA.copy(edgeCaptureEligible = false).outerRadiusPx(cfgWide, d), 0f)

        assertEquals(SnapTargetSnapshot.EMPTY, buildSnapTargetSnapshot(emptyList(), d, screenW, screenH))
        val onlyLarge = buildSnapTargetSnapshot(listOf(dpRect(10, 10, 350, 480, d)), d, screenW, screenH)
        assertTrue(onlyLarge.smallTargets.isEmpty())
        assertEquals(1, onlyLarge.allClickables.size)
        assertEquals(SnapTargetSnapshot.EMPTY, buildSnapTargetSnapshot(listOf(SnapRect(0, 0, 800, 1600)), d, screenW, screenH))

        val mdpi = buildSnapTargetSnapshot(listOf(SnapRect(100, 100, 200, 200)), density = 1f, screenW = 480, screenH = 800)
        assertEquals(1, mdpi.smallTargets.size)
        assertTrue(mdpi.smallTargets.single().sizeFactor in 0.78f..0.92f)
    }

    @Test
    fun multiWindowOcclusionListRowsLargeSquareFoldersPopupMenusAndImeKeysAreSupported() {
        val d = 2f
        val screenW = 820
        val screenH = 1800

        assertTrue(isSnapInteractiveNode(true, false, false, false, false, false, false, true, "android.widget.Button", false))
        assertTrue(isSnapInteractiveNode(false, true, false, false, false, false, false, false, "android.view.View", false))
        assertTrue(isSnapInteractiveNode(false, false, true, false, false, false, false, true, "android.widget.CheckBox", false))
        assertTrue(isSnapInteractiveNode(false, false, false, false, false, false, true, true, "android.view.View", true))
        assertFalse(isSnapInteractiveNode(false, false, false, false, false, false, true, false, "android.widget.FrameLayout", true))
        assertTrue(isSnapInteractiveNode(false, false, false, false, false, false, false, false, "com.android.launcher3.folder.OplusFolderIcon", false))
        assertTrue(isSnapInteractiveNode(false, false, false, false, false, false, true, false, "android.widget.FrameLayout", false, isFocusable = true, inLauncherWindow = true))
        assertFalse(isSnapInteractiveNode(false, false, false, false, false, false, true, false, "android.widget.FrameLayout", false, isFocusable = true, inLauncherWindow = false))
        assertTrue(isSnapInteractiveNode(false, false, false, true, false, false, false, false, "android.widget.FrameLayout", false))
        assertFalse(isSnapInteractiveNode(false, false, false, true, false, false, true, true, "android.widget.TextView", false))
        assertTrue(isSnapInteractiveNode(false, false, false, true, true, false, true, true, "android.widget.EditText", false))
        assertFalse(isSnapInteractiveNode(false, false, false, true, false, true, false, false, "androidx.recyclerview.widget.RecyclerView", false))
        assertTrue(isLauncherPackageName("com.android.launcher"))
        assertTrue(isLauncherPackageName("com.miui.home"))
        assertTrue(isLauncherPackageName("app.lawnchair"))
        assertTrue(isLauncherPackageName("com.android.trebuchet"))
        assertTrue(isLauncherPackageName("ginlemon.flowerpro", defaultLauncherPackage = "ginlemon.flowerpro"))
        assertFalse(isLauncherPackageName("com.example.chat", defaultLauncherPackage = "ginlemon.flowerpro"))
        assertFalse(isLauncherPackageName("com.example.chat"))
        assertFalse(isLauncherPackageName(null))
        assertFalse(isFolderLikeClassName(null))
        assertFalse(isPlainTextClassName(null))

        val wide2x1 = dpRect(10, 20, 176, 74, d)
        val squareFolder2x2 = dpRect(200, 20, 176, 176, d)
        val fullWidthListRow = dpRect(5, 205, 400, 54, d)
        val settingsRow2 = dpRect(5, 260, 400, 54, d)
        val settingsGroupWrapper = dpRect(2, 202, 406, 115, d)
        val biliCard = dpRect(6, 330, 195, 220, d)
        val biliMoreDot = dpRect(172, 520, 24, 24, d)
        val ytVideoCard = dpRect(0, 565, 410, 230, d)
        val ytMuteIcon = dpRect(362, 575, 38, 38, d)
        val halfScreenBackdrop = dpRect(0, 0, 410, 520, d)
        val sizeSnap = buildSnapTargetSnapshot(
            listOf(wide2x1, squareFolder2x2, fullWidthListRow, settingsRow2, settingsGroupWrapper, biliCard, biliMoreDot, ytVideoCard, ytMuteIcon, halfScreenBackdrop),
            d,
            screenW,
            screenH,
        )
        val keptRects = sizeSnap.smallTargets.map { it.rect }.toSet()
        assertTrue(wide2x1 in keptRects)
        assertTrue(squareFolder2x2 in keptRects)
        assertTrue(fullWidthListRow in keptRects)
        assertFalse(settingsGroupWrapper in keptRects)
        assertTrue(biliCard in keptRects)
        assertTrue(biliMoreDot in keptRects)
        assertTrue(ytVideoCard in keptRects)
        assertTrue(ytMuteIcon in keptRects)
        assertFalse(halfScreenBackdrop in keptRects)

        assertEquals(biliMoreDot, resolveSnapAim(biliMoreDot.centerX, biliMoreDot.centerY, d, sizeSnap, false).target?.rect)
        assertEquals(biliCard, resolveSnapAim(biliCard.left + 40f * d, biliCard.top + 60f * d, d, sizeSnap, false).target?.rect)
        val ytTarget = sizeSnap.smallTargets.first { it.rect == ytVideoCard }
        assertFalse(ytTarget.edgeCaptureEligible)
        val cfgMax = AssistSnapConfig.fromSettings(100, 80, 24)
        assertEquals(0f, ytTarget.outerRadiusPx(cfgMax, d), 0f)
        assertTrue(ytTarget.sizeFactor <= 0.20f)

        val popupMenuBounds = dpRect(20, 100, 232, 160, d)
        val popupPhotos = dpRect(24, 108, 224, 46, d)
        val imeBounds = dpRect(0, 560, 410, 300, d)
        val imeKeyQ = dpRect(8, 580, 36, 48, d)
        val appHiddenByPopup = dpRect(40, 120, 40, 40, d)
        val appUncoveredTopRight = dpRect(320, 40, 44, 44, d)
        val appHiddenByIme = dpRect(80, 620, 44, 44, d)

        val merged = buildSnapTargetSnapshotFromWindows(
            windowsTopToBottom = listOf(
                SnapWindowLayer(SnapRect(0, 0, screenW, screenH), emptyList(), occludesLowerWindows = false),
                SnapWindowLayer(popupMenuBounds, listOf(popupPhotos), occludesLowerWindows = true),
                SnapWindowLayer(imeBounds, listOf(imeKeyQ), occludesLowerWindows = true),
                SnapWindowLayer(
                    SnapRect(0, 0, screenW, screenH),
                    listOf(appHiddenByPopup, appUncoveredTopRight, appHiddenByIme),
                    occludesLowerWindows = true,
                ),
            ),
            density = d,
            screenW = screenW,
            screenH = screenH,
        )
        val mergedRects = merged.smallTargets.map { it.rect }.toSet()
        assertTrue(popupPhotos in mergedRects)
        assertTrue(imeKeyQ in mergedRects)
        assertTrue(appUncoveredTopRight in mergedRects)
        assertFalse(appHiddenByPopup in mergedRects)
        assertFalse(appHiddenByIme in mergedRects)
        assertEquals(SnapTargetSnapshot.EMPTY, buildSnapTargetSnapshotFromWindows(emptyList(), d, screenW, screenH))
    }

    @Test
    fun denseGridShrinksOuterRadiiAndFastSweepsPassThroughAtOneToOne() {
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

        val configs = listOf(
            AssistSnapConfig.fromSettings(0, 0, 0),
            AssistSnapConfig.DEFAULT,
            AssistSnapConfig.fromSettings(100, 80, 24),
        )
        for (cfg in configs) {
            assertTrue(centerTile.outerRadiusPx(cfg, d) * 2f < 8f * d)
        }

        val touching = buildSnapTargetSnapshot(listOf(dpRect(20, 20, 36, 36, d), dpRect(56, 20, 36, 36, d)), d, 1000, 2000)
        assertTrue(touching.smallTargets.all { it.outerRadiusPx(configs.last(), d) == 0f })

        val target = dpRect(100, 100, 36, 36, d)
        val snapshot = buildSnapTargetSnapshot(listOf(target), d, 1000, 2000)
        for (cfg in configs) {
            val state = MutableSnapAssistState()
            val fastInside = state.adjustStep(target.centerX, target.centerY, 4f, 0f, 620f, 1f, 1f / 120f, d, snapshot, false, cfg)
            assertEquals(4f, fastInside.first, 0.001f)
            assertEquals(0f, fastInside.second, 0.001f)
            assertNull(state.highlightedTarget)
            assertEquals(0f, state.lastApproachSteerPx, 0.001f)

            val fastOutside = state.adjustStep(target.left - 5f * d, target.centerY, 18f, 0f, 520f, 1f, 0.016f, d, snapshot, false, cfg)
            assertEquals(18f, fastOutside.first, 0.001f)
            assertEquals(0f, fastOutside.second, 0.001f)
            assertEquals(0f, state.lastApproachSteerPx, 0.001f)
        }
    }

    @Test
    fun separateBrakeStrengthAndUnifiedOuterRadiusSlidersActIndependently() {
        val d = 2f
        val target = dpRect(100, 100, 36, 36, d)
        val snapshot = buildSnapTargetSnapshot(listOf(target), d, 1000, 2000)

        // 1. Brake slider controls inside deceleration independently (0%, 45%, 80%).
        fun steadyInsideGain(brake: Int): Float {
            val s = MutableSnapAssistState()
            val cfg = AssistSnapConfig.fromSettings(strengthPercent = 60, brakePercent = brake, radiusDp = 12)
            repeat(24) {
                val step = s.adjustStep(target.centerX, target.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfg)
                assertEquals(0f, step.second, 0.0001f)
            }
            return s.currentGain
        }
        val g0 = steadyInsideGain(0)
        val g45 = steadyInsideGain(45)
        val g80 = steadyInsideGain(80)
        assertEquals(1f, g0, 0.001f)
        assertTrue(g45 in 0.53f..0.57f)
        assertTrue(g80 in 0.18f..0.23f)

        // 2. Unified outer assist radius controls exterior magnetic steer, edge halo, release snap, and click rescue together.
        val wideRadius = AssistSnapConfig.fromSettings(strengthPercent = 80, brakePercent = 45, radiusDp = 18)
        val shortRadius = AssistSnapConfig.fromSettings(strengthPercent = 80, brakePercent = 45, radiusDp = 6)
        val stateWide = MutableSnapAssistState()
        val step12 = stateWide.adjustStep(target.left - 12f * d, target.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, wideRadius)
        assertTrue("12dp is within 18dp outer radius -> must steer", stateWide.lastApproachSteerPx > 0f && step12.first > 2f)
        assertEquals("12dp is within 18dp outer radius -> edge halo lights up", target, stateWide.highlightedTarget?.rect)
        assertTrue("12dp is within 18dp outer radius -> click rescues", stateWide.resolveClickPoint(target.left - 12f * d, target.centerY, d, snapshot, wideRadius).wasEdgeSnapped)

        val stateShort = MutableSnapAssistState()
        val step12Short = stateShort.adjustStep(target.left - 12f * d, target.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, shortRadius)
        assertEquals("12dp is outside 6dp outer radius -> zero steer", 2f, step12Short.first, 0.0001f)
        assertNull("12dp is outside 6dp outer radius -> edge halo off", stateShort.highlightedTarget)
        assertFalse("12dp is outside 6dp outer radius -> click untouched", stateShort.resolveClickPoint(target.left - 12f * d, target.centerY, d, snapshot, shortRadius).wasEdgeSnapped)
        assertTrue("5dp is inside 6dp outer radius -> click rescues", stateShort.resolveClickPoint(target.left - 5f * d, target.centerY, d, snapshot, shortRadius).wasEdgeSnapped)

        // 3. Zero outer radius: disables exterior steer, exterior highlight, exterior release snap, and near-miss click warp,
        //    while keeping inside highlight and inside release snap working.
        val zeroRadius = AssistSnapConfig.fromSettings(strengthPercent = 80, brakePercent = 45, radiusDp = 0)
        val stateZero = MutableSnapAssistState()
        val stepNoCap = stateZero.adjustStep(target.left - 3f * d, target.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, zeroRadius)
        assertEquals("0dp outer radius disables exterior steer", 2f, stepNoCap.first, 0.0001f)
        assertEquals(0f, stateZero.lastApproachSteerPx, 0.0001f)
        assertFalse(stateZero.resolveClickPoint(target.left - 3f * d, target.centerY, d, snapshot, zeroRadius).wasEdgeSnapped)
        assertNull(stateZero.updateHover(target.left - 3f * d, target.centerY, d, snapshot, active = true, config = zeroRadius).target)
        assertNull(stateZero.resolveReleaseSnapPoint(target.left - 3f * d, target.centerY, d, snapshot, zeroRadius))
        assertEquals(target, stateZero.updateHover(target.centerX, target.centerY, d, snapshot, active = true, config = zeroRadius).target?.rect)
        assertNotNull(stateZero.resolveReleaseSnapPoint(target.left + 4f * d, target.centerY, d, snapshot, zeroRadius))

        // 4. Unrestricted 360-degree yaw angle: moving AWAY (180 deg) or PARALLEL (90 deg) inside outer radius
        //    engages smooth omnidirectional magnetic pull & bend, while 0% strength stays strictly zero.
        val cfgMax = AssistSnapConfig.fromSettings(100, 80, 24)
        val sLeave = MutableSnapAssistState()
        val leave = sLeave.adjustStep(target.right + 3f * d, target.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgMax)
        assertTrue("Moving away inside outer radius must pull toward target (dx=${leave.first})", leave.first < 2f)
        assertEquals("Pure 180 deg radial motion must not drift sideways", 0f, leave.second, 0.0001f)
        assertTrue(sLeave.lastApproachSteerPx > 0f)
        val parallel = sLeave.adjustStep(target.centerX, target.bottom + 4f * d, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgMax)
        assertTrue("Parallel pass inside outer radius must pull upward toward target (dy=${parallel.second})", parallel.second < 0f)
        assertTrue("Parallel pass must damp tangential fly-by speed (dx=${parallel.first})", parallel.first < 2f)
        assertTrue(sLeave.lastApproachSteerPx > 0f)
        val cfgZeroStr = AssistSnapConfig.fromSettings(0, 0, 24)
        val sZero = MutableSnapAssistState()
        assertEquals(2f to 0f, sZero.adjustStep(target.right + 3f * d, target.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgZeroStr))
        assertEquals(0f, sZero.lastApproachSteerPx, 0.0001f)
    }

    @Test
    fun exitReleaseNonStackingAndLargeSheetAntiHijackHoldEvenAtMaxSliders() {
        val d = 2f
        val largeSheet = dpRect(10, 100, 380, 650, d)
        val clearIcon = dpRect(396, 105, 34, 34, d)
        val isolatedPlus = dpRect(450, 790, 34, 34, d)
        val snapshot = buildSnapTargetSnapshot(listOf(largeSheet, clearIcon, isolatedPlus), d, 1000, 2000)
        val cfgMax = AssistSnapConfig.fromSettings(100, 80, 24)
        val cfgDef = AssistSnapConfig.DEFAULT

        // Even near the rim moving outward, inside deceleration stays fully engaged without exit release (80% brake -> ~0.20x speed):
        // verified both for deceleration-only (strength=0) and for an incoming stroke at max strength (100%).
        val cfgBrakeOnly = AssistSnapConfig.fromSettings(0, 80, 24)
        val exitState = MutableSnapAssistState()
        repeat(8) {
            exitState.adjustStep(isolatedPlus.centerX, isolatedPlus.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgBrakeOnly)
        }
        var exitDx = 0f
        repeat(8) {
            exitDx = exitState.adjustStep(isolatedPlus.right - 3f, isolatedPlus.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgBrakeOnly).first
        }
        assertTrue("Outward motion near rim must retain full 80% braking without exit release (got ${exitDx / 2f}x)", exitDx / 2f in 0.18f..0.24f)

        val incomingExitState = MutableSnapAssistState()
        incomingExitState.beginTouch()
        incomingExitState.adjustStep(isolatedPlus.left - 8f * d, isolatedPlus.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgMax)
        repeat(8) {
            incomingExitState.adjustStep(isolatedPlus.right - 3f, isolatedPlus.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgMax)
        }
        assertTrue("Incoming stroke near rim must retain full 80% braking without exit release (gain=${incomingExitState.currentGain})", incomingExitState.currentGain in 0.18f..0.24f)

        // Non-stacking with slow pointer ballistics (0.18x stays 1.0x extra; 0.85x floors at 45% brake = 0.55x).
        val lowState = MutableSnapAssistState()
        repeat(8) {
            val step = lowState.adjustStep(isolatedPlus.centerX, isolatedPlus.centerY, 2f, 0f, 20f, 0.18f, 0.016f, d, snapshot, false, cfgMax)
            assertEquals(2f, step.first, 0.001f)
        }
        val midState = MutableSnapAssistState()
        repeat(20) {
            midState.adjustStep(isolatedPlus.centerX, isolatedPlus.centerY, 2f, 0f, 20f, 0.85f, 0.016f, d, snapshot, false, cfgDef)
        }
        assertTrue(0.85f * midState.currentGain in 0.53f..0.57f)

        // Direct interior tap preserves exact coords
        val clickState = MutableSnapAssistState()
        val direct = clickState.resolveClickPoint(isolatedPlus.left + 6f, isolatedPlus.top + 8f, d, snapshot, cfgMax)
        assertFalse(direct.wasEdgeSnapped)
        assertEquals(isolatedPlus, direct.snappedTarget?.rect)

        // Inside large sheet near `X` MUST NOT hijack highlight, steer, or click even at max sliders!
        val inCardX = largeSheet.right - 2f * d
        val s = MutableSnapAssistState()
        val step = s.adjustStep(inCardX, clearIcon.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgMax)
        assertEquals(2f, step.first, 0.0001f)
        assertEquals(0f, s.lastApproachSteerPx, 0.0001f)
        assertNull(s.highlightedTarget)
        val click = s.resolveClickPoint(inCardX, clearIcon.centerY, d, snapshot, cfgMax)
        assertFalse(click.wasEdgeSnapped)
        assertNull(click.snappedTarget)
    }

    @Test
    fun hoverUpdateDraggingWindowBoundsAndNonFiniteInputsAreSafe() {
        val d = 2f
        val a = dpRect(100, 100, 36, 36, d)
        val b = dpRect(150, 100, 36, 36, d)
        val snapshot = buildSnapTargetSnapshot(listOf(a, b), d, 1000, 2000)
        val state = MutableSnapAssistState()
        val cfgDef = AssistSnapConfig.DEFAULT
        val cfgNoHl = AssistSnapConfig.fromSettings(showHighlight = false)
        val cfgMax = AssistSnapConfig.fromSettings(100, 80, 24)

        val hoverA = state.updateHover(a.right + 4f * d, a.centerY, d, snapshot, active = true, config = cfgDef)
        assertEquals(a, hoverA.target?.rect)
        assertFalse(hoverA.inside)

        val hoverHidden = state.updateHover(a.centerX, a.centerY, d, snapshot, active = true, config = cfgNoHl)
        assertNull(hoverHidden.target)
        assertNull(state.highlightedTarget)

        val sticky = resolveSnapAim(a.right + 4.5f * d, a.centerY, d, snapshot, allowEdgeCapture = true, previous = hoverA.target, config = cfgDef)
        assertEquals(a, sticky.target?.rect)

        val dragged = state.adjustStep(a.centerX, a.centerY, 5f, -3f, 20f, 1f, 0.016f, d, snapshot, dragging = true, config = cfgMax)
        assertEquals(5f to -3f, dragged)
        assertNull(state.highlightedTarget)

        val nanStep = state.adjustStep(Float.NaN, 0f, 1f, 2f, Float.NaN, Float.NaN, Float.NaN, Float.NaN, snapshot, false, cfgMax)
        assertEquals(1f to 2f, nanStep)
        val nanClick = state.resolveClickPoint(Float.NaN, 10f, d, snapshot, cfgMax)
        assertFalse(nanClick.wasEdgeSnapped)
        assertNull(nanClick.snappedTarget)

        assertEquals(SnapRect(88, 188, 192, 272), computeSnapHighlightWindowBounds(SnapRect(100, 200, 180, 260), paddingPx = 12))
        assertEquals(SnapRect(100, 200, 180, 260), computeSnapHighlightWindowBounds(SnapRect(100, 200, 180, 260), paddingPx = -5))
        assertTrue(abs(a.centerX - 118f * d) < 1f)
    }

    @Test
    fun snapToCenterGeometryPullAndReleaseSettleRespectShapeAndDirection() {
        val d = 2f
        val empty = SnapRect(10, 10, 10, 10)
        assertEquals(15f to 25f, empty.centerSnapPoint(15f, 25f, d))

        val compact = dpRect(100, 100, 44, 44, d)
        assertEquals(compact.centerX to compact.centerY, compact.centerSnapPoint(compact.left + 4f, compact.top + 4f, d))
        assertEquals(compact.centerX to compact.centerY, compact.centerSnapPoint(compact.left + 4f, compact.top + 4f, Float.NaN))

        val wideRow = dpRect(10, 260, 340, 52, d)
        val (wideX, wideY) = wideRow.centerSnapPoint(wideRow.left + 3f * d, wideRow.top + 4f * d, d)
        assertEquals(wideRow.left + 12f * d, wideX, 0.01f)
        assertEquals(wideRow.centerY, wideY, 0.01f)
        val (wideMidX, _) = wideRow.centerSnapPoint(wideRow.left + 80f * d, wideRow.top + 4f * d, d)
        assertEquals(wideRow.left + 80f * d, wideMidX, 0.01f)

        val tallRail = dpRect(360, 40, 48, 220, d)
        val (railX, railY) = tallRail.centerSnapPoint(tallRail.left + 2f * d, tallRail.top + 2f * d, d)
        assertEquals(tallRail.centerX, railX, 0.01f)
        assertEquals(tallRail.top + 12f * d, railY, 0.01f)

        val largeCard = dpRect(10, 360, 260, 240, d)
        assertEquals(largeCard.centerX to largeCard.centerY, largeCard.centerSnapPoint(largeCard.left + 10f, largeCard.top + 10f, d))

        val snapshot = buildSnapTargetSnapshot(
            listOf(compact, wideRow, largeCard),
            density = d,
            screenW = (412 * d).toInt(),
            screenH = (915 * d).toInt(),
        )
        val cfgOff = AssistSnapConfig.fromSettings(strengthPercent = 0)
        val cfgOn = AssistSnapConfig.DEFAULT
        val cfgDeadCenter = AssistSnapConfig.fromSettings(strengthPercent = 80, brakePercent = 45, radiusDp = 12)
        val cfgLowStrengthCenter = AssistSnapConfig.fromSettings(
            strengthPercent = 25,
            brakePercent = 0,
            radiusDp = 12,
        )
        val cfgVeryLowStrength = AssistSnapConfig.fromSettings(
            strengthPercent = 10,
            brakePercent = 0,
            radiusDp = 14,
        )

        // Inside compact button moving gently inward: default center-snap actively pulls toward center while 0% strength does not.
        val stateOff = MutableSnapAssistState()
        val stateOn = MutableSnapAssistState()
        val insideX = compact.left + 6f * d
        val insideY = compact.top + 6f * d
        val (offDx, offDy) = stateOff.adjustStep(insideX, insideY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgOff)
        val (onDx, onDy) = stateOn.adjustStep(insideX, insideY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgOn)
        assertEquals(0f, stateOff.lastApproachSteerPx, 0.0001f)
        assertTrue(stateOn.lastApproachSteerPx > 0f)
        assertTrue(
            hypot(compact.centerX - (insideX + onDx), compact.centerY - (insideY + onDy)) <
                hypot(compact.centerX - (insideX + offDx), compact.centerY - (insideY + offDy)),
        )

        // Inside compact button near rim: a tiny 1-frame lift-jitter (< 6dp) pulls omnidirectionally without
        // prematurely latching snap-once, while deliberate outward travel (>= 6dp) latches snap-once and stops center pull.
        val rimX = compact.right - 2f * d
        stateOn.adjustStep(rimX, compact.centerY, 1.5f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgOn)
        assertTrue("Unlatched center-snap must pull toward center regardless of yaw angle", stateOn.lastApproachSteerPx > 0f)
        assertNull(stateOn.centeredTargetRect)
        repeat(4) {
            stateOn.adjustStep(rimX, compact.centerY, 4f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgOn)
        }
        assertEquals(compact, stateOn.centeredTargetRect)
        stateOn.adjustStep(rimX, compact.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgOn)
        assertEquals("After snap-once latch, inside center pull stops", 0f, stateOn.lastApproachSteerPx, 0.0001f)

        // Fresh approach outside compact button: center-snap steers even at low strength (25%) & 0% brake,
        // and survives a tiny noisy thumb-lift frame right before release.
        stateOn.reset()
        stateOn.beginTouch()
        val approachX = compact.left - 6f * d
        repeat(4) {
            stateOn.adjustStep(approachX, compact.centerY, 3f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgLowStrengthCenter)
        }
        assertTrue(stateOn.lastApproachSteerPx > 0f)
        stateOn.adjustStep(approachX, compact.centerY, -0.5f, 0.4f, 20f, 1f, 0.016f, d, snapshot, false, cfgLowStrengthCenter)

        // Release snap after slow approach outside compact button scales pull with strength:
        // 25% gently nudges safely inside (45% of distance, preserving finger side) and latches once;
        // 10% from 12dp outside clamps cleanly to the 4dp interior safety margin so it never stops outside!
        val releaseFromApproach = stateOn.resolveReleaseSnapPoint(approachX, compact.centerY, d, snapshot, cfgLowStrengthCenter)
        assertNotNull(releaseFromApproach)
        assertEquals(approachX + (compact.centerX - approachX) * cfgLowStrengthCenter.releaseCenterPullFraction, releaseFromApproach!!.first, 0.01f)
        assertTrue("25% gentle release nudge must land strictly inside target while preserving side bias", compact.contains(releaseFromApproach.first, releaseFromApproach.second) && releaseFromApproach.first < compact.centerX - 8f * d)
        assertEquals(compact.centerY, releaseFromApproach.second, 0.01f)
        assertEquals(compact, stateOn.centeredTargetRect)

        val farOutsideState = MutableSnapAssistState()
        val farRelease = farOutsideState.resolveReleaseSnapPoint(compact.left - 12f * d, compact.centerY, d, snapshot, cfgVeryLowStrength)
        assertNotNull(farRelease)
        assertEquals("10% exterior release must clamp safely inside by 4dp margin", compact.left + 4f * d, farRelease!!.first, 0.01f)
        assertEquals(compact.centerY, farRelease.second, 0.01f)

        // Second release on the same target while still latched must NOT pull back to center.
        assertNull(stateOn.resolveReleaseSnapPoint(insideX, insideY, d, snapshot, cfgOn))
        // Exterior approach steer toward an already-centered target is sharply reduced.
        val beforeReducedSteer = MutableSnapAssistState()
        beforeReducedSteer.adjustStep(approachX, compact.centerY, 3f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgOn)
        val freshOuterSteer = beforeReducedSteer.lastApproachSteerPx
        stateOn.adjustStep(approachX, compact.centerY, 3f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgOn)
        assertTrue(stateOn.lastApproachSteerPx < freshOuterSteer * 0.35f)

        // Moving completely outside the target clears the snap-once latch so returning re-arms it.
        stateOn.adjustStep(compact.left - 30f * d, compact.centerY, -4f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgOn)
        assertNull(stateOn.centeredTargetRect)

        // Unrestricted 360-degree release snap: even moving slowly away outside the compact button's edge
        // still pulls cleanly inside on finger lift (80% of distance at default 60%, 100% dead-center at 80%+).
        stateOn.adjustStep(approachX, compact.centerY, -3f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgOn)
        val releaseAfterAway = stateOn.resolveReleaseSnapPoint(approachX, compact.centerY, d, snapshot, cfgOn)
        assertNotNull(releaseAfterAway)
        assertEquals(approachX + (compact.centerX - approachX) * cfgOn.releaseCenterPullFraction, releaseAfterAway!!.first, 0.01f)
        assertEquals(compact.centerY, releaseAfterAway.second, 0.01f)

        // Fresh visit inside compact button off-center: default 60% pulls 80%, 80%+ locks dead-center; near center (<= 1.5dp move): returns null.
        val freshInside = MutableSnapAssistState()
        val releaseInside = freshInside.resolveReleaseSnapPoint(insideX, insideY, d, snapshot, cfgOn)
        assertNotNull(releaseInside)
        assertEquals(insideX + (compact.centerX - insideX) * cfgOn.releaseCenterPullFraction, releaseInside!!.first, 0.01f)
        assertEquals(insideY + (compact.centerY - insideY) * cfgOn.releaseCenterPullFraction, releaseInside.second, 0.01f)
        val deadCenterState = MutableSnapAssistState()
        val releaseDeadCenter = deadCenterState.resolveReleaseSnapPoint(insideX, insideY, d, snapshot, cfgDeadCenter)
        assertNotNull(releaseDeadCenter)
        assertEquals(compact.centerX, releaseDeadCenter!!.first, 0.01f)
        assertEquals(compact.centerY, releaseDeadCenter.second, 0.01f)
        val nearCenterState = MutableSnapAssistState()
        assertNull(nearCenterState.resolveReleaseSnapPoint(compact.centerX + 0.5f * d, compact.centerY, d, snapshot, cfgOn))
        assertEquals(compact, nearCenterState.centeredTargetRect)

        // Inside wide horizontal row: release snap pulls vertically only (80% at default 60%, 100% at 80%+).
        val rowStartY = wideRow.top + 4f * d
        val releaseRow = freshInside.resolveReleaseSnapPoint(wideRow.left + 80f * d, rowStartY, d, snapshot, cfgOn)
        assertNotNull(releaseRow)
        assertEquals(wideRow.left + 80f * d, releaseRow!!.first, 0.01f)
        assertEquals(rowStartY + (wideRow.centerY - rowStartY) * cfgOn.releaseCenterPullFraction, releaseRow.second, 0.01f)
        val releaseRowDead = MutableSnapAssistState().resolveReleaseSnapPoint(wideRow.left + 80f * d, rowStartY, d, snapshot, cfgDeadCenter)
        assertEquals(wideRow.centerY, releaseRowDead!!.second, 0.01f)

        // Giant video card (!edgeCaptureEligible), 0% strength, fast flick, and zero-radius outside return null.
        assertNull(freshInside.resolveReleaseSnapPoint(largeCard.left + 20f * d, largeCard.top + 20f * d, d, snapshot, cfgOn))
        assertNull(freshInside.resolveReleaseSnapPoint(insideX, insideY, d, snapshot, cfgOff))
        assertNull(freshInside.resolveReleaseSnapPoint(Float.NaN, insideY, d, snapshot, cfgOn))
        assertNull(freshInside.resolveReleaseSnapPoint(insideX, insideY, d, SnapTargetSnapshot.EMPTY, cfgOn))
        val zeroRadii = AssistSnapConfig.fromSettings(radiusDp = 0)
        assertNull(freshInside.resolveReleaseSnapPoint(approachX, compact.centerY, d, snapshot, zeroRadii))

        val briskInside = MutableSnapAssistState()
        briskInside.adjustStep(insideX, insideY, 8f, 0f, 280f, 1f, 0.016f, d, snapshot, false, cfgOn)
        assertNotNull(briskInside.resolveReleaseSnapPoint(insideX, insideY, d, snapshot, cfgOn))

        val fastState = MutableSnapAssistState()
        fastState.adjustStep(insideX, insideY, 20f, 0f, 400f, 1f, 0.016f, d, snapshot, false, cfgOn)
        assertNull(fastState.resolveReleaseSnapPoint(insideX, insideY, d, snapshot, cfgOn))

        // Highlight toggle OFF hides highlightedTarget while keeping click rescue, snap-to-center, and exit pruning working.
        val cfgNoHighlight = AssistSnapConfig.fromSettings(showHighlight = false)
        val hiddenState = MutableSnapAssistState()
        hiddenState.adjustStep(insideX, insideY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfgNoHighlight)
        assertNull(hiddenState.highlightedTarget)
        assertNotNull(hiddenState.resolveReleaseSnapPoint(insideX, insideY, d, snapshot, cfgNoHighlight))
        assertEquals(compact, hiddenState.centeredTargetRect)
        val hiddenClick = hiddenState.resolveClickPoint(approachX, compact.centerY, d, snapshot, cfgNoHighlight)
        assertTrue(hiddenClick.wasEdgeSnapped)
        assertNull(hiddenState.highlightedTarget)
        val hiddenHoverExit = hiddenState.updateHover(compact.left - 40f * d, compact.centerY, d, snapshot, active = true, config = cfgNoHighlight)
        assertNull(hiddenHoverExit.target)
        assertNull(hiddenState.centeredTargetRect)
    }

    @Test
    fun largeSquareFolderSnapOnceDropsDragAndAllowsCornerAimWithoutPullback() {
        val d = 2f
        val squareFolder = dpRect(40, 120, 160, 160, d)
        val otherIcon = dpRect(260, 120, 48, 48, d)
        val snapshot = buildSnapTargetSnapshot(
            listOf(squareFolder, otherIcon),
            density = d,
            screenW = (412 * d).toInt(),
            screenH = (915 * d).toInt(),
        )
        val cfg = AssistSnapConfig.fromSettings(
            strengthPercent = 100,
            brakePercent = 75,
            radiusDp = 16,
        )

        // Even before snapping once, moving slowly inward on a 160x160 folder never overpowers finger step length.
        val preSnap = MutableSnapAssistState()
        val entryX = squareFolder.left + 12f * d
        val entryY = squareFolder.bottom - 12f * d
        val (inDx, inDy) = preSnap.adjustStep(entryX, entryY, 2f, -2f, 25f, 1f, 0.016f, d, snapshot, false, cfg)
        assertTrue(preSnap.lastApproachSteerPx <= hypot(2f, -2f))
        assertTrue(inDx > 0f && inDy < 0f)

        // First lift snaps once to folder center and latches centeredTargetRect.
        val firstLift = preSnap.resolveReleaseSnapPoint(entryX, entryY, d, snapshot, cfg)
        assertNotNull(firstLift)
        assertEquals(squareFolder.centerX, firstLift!!.first, 0.01f)
        assertEquals(squareFolder.centerY, firstLift.second, 0.01f)
        assertEquals(squareFolder, preSnap.centeredTargetRect)

        // Compare drag force before vs. after snapping once while sliding toward the bottom-left app icon.
        val uncentered = MutableSnapAssistState()
        repeat(8) {
            uncentered.adjustStep(squareFolder.centerX - 10f * d, squareFolder.centerY + 10f * d, 2f, -2f, 25f, 1f, 0.016f, d, snapshot, false, cfg)
        }
        val uncenteredGain = uncentered.currentGain

        var cx = squareFolder.centerX
        var cy = squareFolder.centerY
        repeat(8) {
            val (sx, sy) = preSnap.adjustStep(cx, cy, -3f, 3f, 25f, 1f, 0.016f, d, snapshot, false, cfg)
            assertEquals("No center pullback after snap-once", 0f, preSnap.lastApproachSteerPx, 0.0001f)
            assertTrue("Must advance freely toward bottom-left corner", sx < -2.2f && sy > 2.2f)
            cx += sx
            cy += sy
        }
        assertTrue(
            "Drag must drop sharply after snapping once (centeredGain=${preSnap.currentGain}, uncenteredGain=$uncenteredGain)",
            preSnap.currentGain > uncenteredGain + 0.12f,
        )

        // Lifting finger over the bottom-left corner icon inside the folder must NOT yank cursor back to center!
        assertNull(preSnap.resolveReleaseSnapPoint(cx, cy, d, snapshot, cfg))

        // Hovering onto another icon clears the folder latch cleanly.
        preSnap.updateHover(otherIcon.centerX, otherIcon.centerY, d, snapshot, active = true, config = cfg)
        assertNull(preSnap.centeredTargetRect)
    }

    @Test
    fun slowStrokeThroughIconEscapesWithoutHoldOrLiftPullback() {
        for ((d, hz) in listOf(1f to 60, 2.75f to 120)) {
            val icon = dpRect(100, 120, 34, 34, d)
            val snap = buildSnapTargetSnapshot(listOf(icon), d, (412 * d).toInt(), (915 * d).toInt())
            val dt = 1f / hz
            val dx = 32f * d * dt
            for (cfg in listOf(AssistSnapConfig.DEFAULT, AssistSnapConfig.fromSettings(100, 80, 24, false))) {
                val state = MutableSnapAssistState()
                state.beginTouch()
                var x = icon.left - 6f * d
                val y = icon.centerY
                // Use the actual assisted position. Only measure exit time from the midline,
                // since the configured brake also slows the initial approach.
                for (frame in 0 until 2 * hz) {
                    x += state.adjustStep(x, y, dx, 0f, 32f, 1f, dt, d, snap, false, cfg).first
                    if (x >= icon.centerX) break
                }
                assertTrue(x >= icon.centerX)
                assertNull(state.centeredTargetRect)
                repeat(hz) {
                    x += state.adjustStep(x, y, dx, 0f, 32f, 1f, dt, d, snap, false, cfg).first
                }
                assertTrue("Slow stroke stuck at ${(x - icon.right) / d}dp from rim ($hz Hz, ${cfg.strengthPercent}%)", x >= icon.right + 2f * d)
                assertEquals(0f, state.lastApproachSteerPx, 0.0001f)
                assertNull(state.resolveReleaseSnapPoint(x, y, d, snap, cfg, expectedRect = icon))
                assertNull(state.resolveReleaseSnapPoint(x, y, d, snap, cfg, idleMs = 100L))

                state.adjustStep(icon.right + 32f * d, y, dx, 0f, 32f, 1f, dt, d, snap, false, cfg)
                assertNotNull(state.resolveReleaseSnapPoint(icon.right - 2f * d, y, d, snap, cfg))
            }
        }
    }

    @Test
    fun diagonalExitDoesNotSnapBackWhenIconGivesWayToLargerButton() {
        val icon = SnapRect(609, 788, 673, 852)
        val button = SnapRect(593, 772, 689, 868)
        val d = 2f
        val snap = buildSnapTargetSnapshot(listOf(icon, button), d, 720, 1570)
        val buttonOnly = buildSnapTargetSnapshot(listOf(button), d, 720, 1570)
        for (highlight in listOf(true, false)) {
            val cfg = AssistSnapConfig.fromSettings(100, 45, 12, highlight)
            val state = MutableSnapAssistState()
            var x = icon.centerX
            var y = icon.centerY
            state.resolveReleaseSnapPoint(x, y, d, snap, cfg)
            state.beginTouch()
            repeat(85) {
                val (sx, sy) = state.adjustStep(x, y, -0.44f, -0.34f, 25f, 1f, 1f / 90, d, snap, false, cfg)
                x += sx
                y += sy
                if (!icon.contains(x, y)) {
                    // The first pause can precede the next MOVE that would notice the new target.
                    state.updateHover(x, y, d, buttonOnly, active = true, config = cfg)
                    assertNull("Hold pulled back at ($x, $y)", state.resolveReleaseSnapPoint(x, y, d, buttonOnly, cfg, expectedRect = button))
                    assertEquals(0f, state.lastApproachSteerPx, 0.0001f)
                }
            }
            assertTrue(!icon.contains(x, y) && button.contains(x, y))
            assertNull(state.resolveReleaseSnapPoint(x, y, d, snap, cfg, idleMs = 150L))
        }
    }

    @Test
    fun rescanDuringSlowExitCannotUndoTravelButStillAllowsAimingAhead() {
        val d = 2f
        val button = dpRect(100, 100, 48, 48, d)
        val ahead = dpRect(44, 100, 48, 48, d)
        val snap = buildSnapTargetSnapshot(listOf(button, ahead), d, 720, 1570)
        val state = MutableSnapAssistState()
        val y = button.centerY
        var x = button.centerX
        state.beginTouch()
        repeat(40) {
            val targets = if (it < 30) snap else SnapTargetSnapshot.EMPTY
            x += state.adjustStep(x, y, -1f, 0f, 30f, 1f, 1f / 60, d, targets, false).first
        }
        assertTrue(button.contains(x, y))
        assertNull(state.resolveReleaseSnapPoint(x, y, d, snap, idleMs = 100L))
        x += state.adjustStep(x, y, -1f, 0f, 30f, 1f, 1f / 60, d, snap, false).first
        assertNull(state.resolveReleaseSnapPoint(x, y, d, snap, expectedRect = button))
        val closer = state.resolveReleaseSnapPoint(ahead.right - 2f * d, y, d, snap, expectedRect = ahead)
        assertNotNull(closer)
        assertTrue(closer!!.first < ahead.right - 2f * d)
    }

    @Test
    fun slowPushAcrossRimKeepsOutwardTravelButIgnoresJitter() {
        val d = 2f
        val icon = dpRect(100, 120, 34, 34, d)
        val snap = buildSnapTargetSnapshot(listOf(icon), d, 1000, 2000)
        val cfg = AssistSnapConfig.fromSettings(100, 0, 24)
        val state = MutableSnapAssistState()
        val y = icon.centerY
        var x = icon.right - 0.5f * d
        fun move(dx: Float) {
            x += state.adjustStep(x, y, dx * d, 0f, 25f, 1f, 0.02f, d, snap, false, cfg).first
        }
        state.beginTouch()
        repeat(5) { move(0.5f) }
        assertTrue(x >= icon.right)
        assertNull(state.centeredTargetRect)
        repeat(8) { move(0.5f) }
        assertEquals(icon, state.centeredTargetRect)
        assertNull(state.resolveReleaseSnapPoint(x, y, d, snap, cfg))

        state.reset()
        x = icon.right + 5f * d
        repeat(20) {
            move(0.25f)
            move(-0.25f)
        }
        assertNull(state.centeredTargetRect)
        assertNotNull(state.resolveReleaseSnapPoint(x, y, d, snap, cfg))
    }

    @Test
    fun snapToCenterHandlesOvershootPauseDecelTangentialHaloFastExitAndWrapperRims() {
        val d = 2f
        val compact = dpRect(100, 120, 48, 48, d)
        val compactWrapper = dpRect(94, 114, 60, 60, d)
        val wideRow = dpRect(16, 240, 360, 48, d)
        val snapshot = buildSnapTargetSnapshot(
            listOf(compact, compactWrapper, wideRow),
            density = d,
            screenW = (412 * d).toInt(),
            screenH = (915 * d).toInt(),
        )
        val cfgOn = AssistSnapConfig.DEFAULT
        val cfgNoHighlight = AssistSnapConfig.fromSettings(showHighlight = false)

        // 1. Entering a compact icon from outside, crossing through center, and overshooting 12dp past
        //    center inside the right half must STILL snap to center on first finger lift.
        val overshootState = MutableSnapAssistState()
        overshootState.beginTouch()
        overshootState.adjustStep(compact.left - 8f * d, compact.centerY, 4f * d, 0f, 90f, 1f, 0.016f, d, snapshot, false, cfgOn)
        overshootState.adjustStep(compact.left + 8f * d, compact.centerY, 4f * d, 0f, 90f, 1f, 0.016f, d, snapshot, false, cfgOn)
        overshootState.adjustStep(compact.centerX, compact.centerY, 4f * d, 0f, 90f, 1f, 0.016f, d, snapshot, false, cfgOn)
        overshootState.adjustStep(compact.centerX + 6f * d, compact.centerY, 4f * d, 0f, 90f, 1f, 0.016f, d, snapshot, false, cfgOn)
        overshootState.adjustStep(compact.centerX + 12f * d, compact.centerY, 4f * d, 0f, 90f, 1f, 0.016f, d, snapshot, false, cfgOn)
        assertNull("First-visit overshoot across midline must not prematurely latch", overshootState.centeredTargetRect)
        val overshootX = compact.centerX + 12f * d
        val overshootSnap = overshootState.resolveReleaseSnapPoint(overshootX, compact.centerY, d, snapshot, cfgOn)
        assertNotNull(overshootSnap)
        assertEquals(overshootX + (compact.centerX - overshootX) * cfgOn.releaseCenterPullFraction, overshootSnap!!.first, 0.01f)
        assertEquals(compact.centerY, overshootSnap.second, 0.01f)
        assertEquals(compact, overshootState.centeredTargetRect)

        // 2. Wide horizontal row: entering from above, crossing vertical center, and stopping near bottom
        //    must STILL pull vertically toward midline on first finger lift.
        val rowState = MutableSnapAssistState()
        rowState.beginTouch()
        val rowX = wideRow.left + 120f * d
        val rowBottomY = wideRow.bottom - 6f * d
        rowState.adjustStep(rowX, wideRow.top - 8f * d, 0f, 4f * d, 80f, 1f, 0.016f, d, snapshot, false, cfgOn)
        rowState.adjustStep(rowX, wideRow.centerY, 0f, 4f * d, 80f, 1f, 0.016f, d, snapshot, false, cfgOn)
        rowState.adjustStep(rowX, rowBottomY, 0f, 4f * d, 80f, 1f, 0.016f, d, snapshot, false, cfgOn)
        val rowSnap = rowState.resolveReleaseSnapPoint(rowX, rowBottomY, d, snapshot, cfgOn)
        assertNotNull(rowSnap)
        assertEquals(rowX, rowSnap!!.first, 0.01f)
        assertEquals(rowBottomY + (wideRow.centerY - rowBottomY) * cfgOn.releaseCenterPullFraction, rowSnap.second, 0.01f)

        // 3. Brisk swipe followed by either brief pause (idleMs) or final deceleration frames snaps toward center,
        //    while an immediate mid-flight ballistic flick (idleMs = 0) still passes through un-snapped.
        val pauseState = MutableSnapAssistState()
        pauseState.beginTouch()
        val pauseX = compact.left + 6f * d
        pauseState.adjustStep(pauseX, compact.centerY, 20f, 0f, 480f, 1f, 0.016f, d, snapshot, false, cfgOn)
        assertNull(pauseState.resolveReleaseSnapPoint(pauseX, compact.centerY, d, snapshot, cfgOn, idleMs = 0L))
        val afterPause = pauseState.resolveReleaseSnapPoint(pauseX, compact.centerY, d, snapshot, cfgOn, idleMs = 50L)
        assertNotNull("Brief pause before lift must decay speed and allow center snap", afterPause)
        assertEquals(pauseX + (compact.centerX - pauseX) * cfgOn.releaseCenterPullFraction, afterPause!!.first, 0.01f)

        val decelState = MutableSnapAssistState()
        decelState.beginTouch()
        val decelX = compact.left + 8f * d
        decelState.adjustStep(compact.left - 16f * d, compact.centerY, 16f * d, 0f, 500f, 1f, 0.016f, d, snapshot, false, cfgOn)
        decelState.adjustStep(compact.left + 4f * d, compact.centerY, 2f * d, 0f, 380f, 1f, 0.016f, d, snapshot, false, cfgOn)
        decelState.adjustStep(decelX, compact.centerY, 0.8f * d, 0f, 355f, 1f, 0.016f, d, snapshot, false, cfgOn)
        val afterDecel = decelState.resolveReleaseSnapPoint(decelX, compact.centerY, d, snapshot, cfgOn, idleMs = 0L)
        assertNotNull("Natural deceleration over final frames must allow center snap despite lagging EMA speed", afterDecel)
        assertEquals(decelX + (compact.centerX - decelX) * cfgOn.releaseCenterPullFraction, afterDecel!!.first, 0.01f)

        // 4. Tangential stop inside the glowing exterior halo (and diagonal glide near wide row) pulls safely toward center.
        val tangential = MutableSnapAssistState()
        tangential.beginTouch()
        val tanX = compact.centerX + 2f * d
        val tanY = compact.bottom + 6f * d
        repeat(4) {
            tangential.adjustStep(tanX, tanY, 3f * d, 0f, 40f, 1f, 0.016f, d, snapshot, false, cfgOn)
        }
        val tangentSnap = tangential.resolveReleaseSnapPoint(tanX, tanY, d, snapshot, cfgOn)
        assertNotNull("Tangential stop inside outer halo must pull into target", tangentSnap)
        assertEquals(tanX + (compact.centerX - tanX) * cfgOn.releaseCenterPullFraction, tangentSnap!!.first, 0.01f)
        assertEquals(tanY + (compact.centerY - tanY) * cfgOn.releaseCenterPullFraction, tangentSnap.second, 0.01f)

        val rowDiag = MutableSnapAssistState()
        rowDiag.beginTouch()
        val rowDiagY = wideRow.top - 5f * d
        repeat(4) {
            rowDiag.adjustStep(rowX, rowDiagY, 5f * d, 0.5f * d, 40f, 1f, 0.016f, d, snapshot, false, cfgOn)
        }
        val rowDiagSnap = rowDiag.resolveReleaseSnapPoint(rowX, rowDiagY, d, snapshot, cfgOn)
        assertNotNull("Diagonal glide just outside wide row must pull vertically into row", rowDiagSnap)
        assertEquals(rowDiagY + (wideRow.centerY - rowDiagY) * cfgOn.releaseCenterPullFraction, rowDiagSnap!!.second, 0.01f)

        // 5. Fast sweep past clear margin prunes centeredTargetRect, and starting fast outside then
        //    decelerating inside behaves identically whether highlight border is ON or OFF.
        for (cfg in listOf(cfgOn, cfgNoHighlight)) {
            val fastExit = MutableSnapAssistState()
            assertNotNull(fastExit.resolveReleaseSnapPoint(compact.left + 6f * d, compact.centerY, d, snapshot, cfg))
            assertEquals(compact, fastExit.centeredTargetRect)
            fastExit.adjustStep(compact.right + 30f * d, compact.centerY, 16f * d, 0f, 520f, 1f, 0.016f, d, snapshot, false, cfg)
            assertNull("Fast sweep past exit margin must prune snap-once latch", fastExit.centeredTargetRect)

            fastExit.beginTouch()
            fastExit.adjustStep(compact.left - 24f * d, compact.centerY, 14f * d, 0f, 420f, 1f, 0.016f, d, snapshot, false, cfg)
            fastExit.adjustStep(compact.centerX + 10f * d, compact.centerY, 2f * d, 0f, 100f, 1f, 0.016f, d, snapshot, false, cfg)
            fastExit.adjustStep(compact.centerX + 16f * d, compact.centerY, 2f * d, 0f, 80f, 1f, 0.016f, d, snapshot, false, cfg)
            assertNotNull(
                "Fast approach from outside decelerating into overshoot must snap cleanly (showHighlight=${cfg.showHighlight})",
                fastExit.resolveReleaseSnapPoint(compact.centerX + 16f * d, compact.centerY, d, snapshot, cfg),
            )
        }

        // 6. Pruned tight clickable wrapper rim (compactWrapper around compact) must NOT block exterior
        //    highlight capture or release snap.
        val wrapperRimX = compact.left - 3f * d
        val rimAim = resolveSnapAim(wrapperRimX, compact.centerY, d, snapshot, allowEdgeCapture = true, config = cfgOn)
        assertEquals(compact, rimAim.target?.rect)
        val rimState = MutableSnapAssistState()
        rimState.beginTouch()
        rimState.adjustStep(wrapperRimX, compact.centerY, 2f * d, 0f, 30f, 1f, 0.016f, d, snapshot, false, cfgOn)
        val rimSnap = rimState.resolveReleaseSnapPoint(wrapperRimX, compact.centerY, d, snapshot, cfgOn)
        assertNotNull("Pruned clickable wrapper rim must allow release snap into wrapped leaf", rimSnap)
        assertEquals(wrapperRimX + (compact.centerX - wrapperRimX) * cfgOn.releaseCenterPullFraction, rimSnap!!.first, 0.01f)
    }

    @Test
    fun expandedInteractiveNodeTypesSlidersTabsLinksCompoundImeAndLaunchersAreCovered() {
        // Sliders / SeekBars / RatingBars match even when isScrollable = true, while read-only ProgressBar does not.
        assertTrue(isSliderLikeClassName("android.widget.SeekBar"))
        assertTrue(isSliderLikeClassName("androidx.appcompat.widget.AppCompatSeekBar"))
        assertTrue(isSliderLikeClassName("android.widget.RatingBar"))
        assertTrue(isSliderLikeClassName("com.google.android.material.slider.Slider"))
        assertTrue(isSliderLikeClassName("com.google.android.material.slider.RangeSlider"))
        assertTrue(isSliderLikeClassName("com.example.MaterialSlider"))
        assertFalse(isSliderLikeClassName("android.widget.ProgressBar"))
        assertFalse(isSliderLikeClassName(null))
        assertFalse(isSliderLikeClassName("  "))
        assertTrue(
            isSnapInteractiveNode(
                isClickable = false,
                hasClickAction = false,
                isCheckable = false,
                isLongClickable = false,
                isEditable = false,
                isScrollable = true,
                hasLabel = false,
                isLeaf = true,
                className = "android.widget.SeekBar",
                inImeWindow = false,
                hasSetProgressAction = true,
            ),
        )
        assertTrue(
            isSnapInteractiveNode(
                isClickable = false,
                hasClickAction = false,
                isCheckable = false,
                isLongClickable = false,
                isEditable = false,
                isScrollable = true,
                hasLabel = false,
                isLeaf = true,
                className = "com.google.android.material.slider.Slider",
                inImeWindow = false,
            ),
        )
        assertFalse(
            isSnapInteractiveNode(
                isClickable = false,
                hasClickAction = false,
                isCheckable = false,
                isLongClickable = false,
                isEditable = false,
                isScrollable = false,
                hasLabel = false,
                isLeaf = true,
                className = "android.widget.ProgressBar",
                inImeWindow = false,
            ),
        )

        // Expand/collapse, press-and-hold, editable inputs, ClickableSpan links, and selected Material tabs.
        assertTrue(isSnapInteractiveNode(false, false, false, false, false, false, false, false, "android.view.View", false, hasExpandOrCollapseAction = true))
        assertTrue(isSnapInteractiveNode(false, false, false, false, false, false, false, false, "android.view.View", false, hasPressAndHoldAction = true))
        assertTrue(isSnapInteractiveNode(false, false, false, false, true, true, false, true, "android.view.View", false))
        assertTrue(isSnapInteractiveNode(false, false, false, false, false, false, true, true, "android.widget.TextView", false, hasClickableSpan = true))
        assertTrue(isSnapInteractiveNode(false, false, false, false, false, false, true, false, "android.widget.LinearLayout", false, isSelectedTabOrNavItem = true))

        // OnTouchListener-driven standard widget classes match when enabled and non-scrollable.
        val interactiveClasses = listOf(
            "android.widget.Button",
            "android.widget.ImageButton",
            "com.google.android.material.floatingactionbutton.FloatingActionButton",
            "androidx.appcompat.widget.AppCompatCheckBox",
            "android.widget.Spinner",
            "android.widget.Switch",
            "androidx.appcompat.widget.SwitchCompat",
            "com.google.android.material.switchmaterial.SwitchMaterial",
            "com.google.android.material.materialswitch.MaterialSwitch",
            "android.widget.CheckedTextView",
            "androidx.appcompat.view.menu.ActionMenuItemView",
            "com.android.systemui.navigationbar.buttons.KeyButtonView",
            "com.google.android.inputmethod.latin.SoftKeyView",
            "com.google.android.material.tabs.TabLayout\$TabView",
            "com.google.android.material.navigation.NavigationBarItemView",
            "com.google.android.material.bottomnavigation.BottomNavigationItemView",
            "com.google.android.material.navigationrail.NavigationRailItemView",
        )
        for (cls in interactiveClasses) {
            assertTrue("Expected interactive widget class: $cls", isInteractiveWidgetClassName(cls))
            assertTrue(isSnapInteractiveNode(false, false, false, false, false, false, false, false, cls, false))
        }
        assertFalse(isInteractiveWidgetClassName(null))
        assertFalse(isInteractiveWidgetClassName("android.widget.LinearLayout"))
        assertFalse(isInteractiveWidgetClassName("android.widget.ButtonBarLayout"))

        // IME compound/icon keys (hasImeContentDesc) match when non-leaf, while decorative sub-labels inside
        // an already-matched compact key are suppressed without blocking explicitly clickable children.
        assertTrue(
            isSnapInteractiveNode(
                isClickable = false,
                hasClickAction = false,
                isCheckable = false,
                isLongClickable = false,
                isEditable = false,
                isScrollable = false,
                hasLabel = true,
                isLeaf = false,
                className = "android.widget.FrameLayout",
                inImeWindow = true,
                hasImeContentDesc = true,
            ),
        )
        assertFalse(
            isSnapInteractiveNode(
                isClickable = false,
                hasClickAction = false,
                isCheckable = false,
                isLongClickable = false,
                isEditable = false,
                isScrollable = false,
                hasLabel = true,
                isLeaf = true,
                className = "android.widget.TextView",
                inImeWindow = true,
                insideInteractiveImeKey = true,
            ),
        )
        assertTrue(
            isSnapInteractiveNode(
                isClickable = true,
                hasClickAction = false,
                isCheckable = false,
                isLongClickable = false,
                isEditable = false,
                isScrollable = false,
                hasLabel = true,
                isLeaf = true,
                className = "android.widget.TextView",
                inImeWindow = true,
                insideInteractiveImeKey = true,
            ),
        )

        // Compact IME key bounds guard: single keys & wide Space bar pass, full key rows & keyboard panels do not.
        val d = 2f
        assertFalse(isCompactImeKeyRect(SnapRect(0, 0, 0, 0), d))
        assertTrue(isCompactImeKeyRect(dpRect(0, 0, 40, 52, d), d))
        assertTrue(isCompactImeKeyRect(dpRect(0, 0, 200, 52, d), d))
        assertTrue(isCompactImeKeyRect(SnapRect(0, 0, 120, 48), Float.NaN))
        assertFalse(isCompactImeKeyRect(dpRect(0, 0, 400, 52, d), d))
        assertFalse(isCompactImeKeyRect(dpRect(0, 0, 400, 280, d), d))
    }

    @Test
    fun unionAreaMultiWindowRegionOcclusionAndNestedCardPreservationWorkAccurately() {
        val d = 2f
        val screenW = 820
        val screenH = 1800
        val fullScreen = SnapRect(0, 0, screenW, screenH)

        // 1. Exact 2D rectangle union area handles empty, single, disjoint, nested, and overlapping rectangles.
        assertEquals(0L, computeRectsUnionArea(emptyList()))
        assertEquals(0L, computeRectsUnionArea(listOf(SnapRect(0, 0, 0, 10), SnapRect(5, 5, 5, 5))))
        assertEquals(200L, computeRectsUnionArea(listOf(SnapRect(0, 0, 10, 20))))
        assertEquals(200L, computeRectsUnionArea(listOf(SnapRect(0, 0, 10, 10), SnapRect(20, 0, 30, 10))))
        assertEquals(200L, computeRectsUnionArea(listOf(SnapRect(0, 20, 10, 30), SnapRect(0, 0, 10, 10))))
        assertEquals(10_000L, computeRectsUnionArea(listOf(SnapRect(0, 0, 100, 100), SnapRect(10, 10, 50, 50))))
        assertEquals(700L, computeRectsUnionArea(listOf(SnapRect(0, 0, 20, 20), SnapRect(10, 10, 30, 30), SnapRect(0, 0, 0, 0))))

        // 2. Clickable feed card with nested media box + overlapping corner icon + avatar + action buttons
        //    must NOT be pruned by double-counting (true union ~39% < 58%), while tight 64% wrapper IS pruned.
        val feedCard = dpRect(10, 100, 380, 180, d) // 68,400 dp^2
        val mediaThumb = dpRect(16, 106, 200, 120, d) // 24,000 dp^2 (35%)
        val nestedMute = dpRect(178, 188, 32, 32, d) // inside mediaThumb
        val nestedPlay = dpRect(92, 142, 48, 48, d) // inside mediaThumb
        val authorAvatar = dpRect(224, 110, 40, 40, d) // 1,600 dp^2
        val likeBtn = dpRect(224, 236, 36, 36, d) // 1,296 dp^2
        val shareBtn = dpRect(272, 236, 36, 36, d) // 1,296 dp^2
        val tightCard = dpRect(10, 320, 48, 48, d)
        val tightWrapper = dpRect(4, 314, 60, 60, d) // 64% child coverage -> pruned
        val cardSnap = buildSnapTargetSnapshot(
            listOf(feedCard, mediaThumb, nestedMute, nestedPlay, authorAvatar, likeBtn, shareBtn, tightCard, tightWrapper),
            d,
            screenW,
            screenH,
        )
        val cardRects = cardSnap.smallTargets.map { it.rect }.toSet()
        assertTrue("Feed card with nested clickable media & actions must remain targetable", feedCard in cardRects)
        assertTrue(mediaThumb in cardRects)
        assertTrue(nestedMute in cardRects)
        assertTrue(tightCard in cardRects)
        assertFalse("Tight 64% wrapper must still be pruned", tightWrapper in cardRects)

        // 3. Window occlusion resolver:
        //    (a) Full-screen IME window clamps occlusion to tight union of its keys, rescuing app controls above keyboard!
        val imeKeyQ = dpRect(10, 580, 36, 48, d)
        val imeKeyEnter = dpRect(340, 740, 60, 48, d)
        val imeFullBackdrop = SnapRect(0, 0, screenW, screenH)
        val imeOcc = resolveWindowOcclusionRects(
            windowBounds = fullScreen,
            regionRects = emptyList(),
            rawClickables = listOf(imeFullBackdrop, imeKeyQ, imeKeyEnter),
            isIme = true,
            isSystem = false,
            isFocusedOrActive = false,
            screenW = screenW,
            screenH = screenH,
        )
        assertEquals(1, imeOcc.size)
        assertEquals(imeKeyQ.top, imeOcc.single().top)
        assertEquals(imeKeyEnter.bottom, imeOcc.single().bottom)

        //    (b) Empty full-screen IME does not blindly wipe out the entire app; normal bottom IME always occludes its box.
        assertTrue(resolveWindowOcclusionRects(fullScreen, emptyList(), emptyList(), isIme = true, isSystem = false, isFocusedOrActive = false, screenW = screenW, screenH = screenH).isEmpty())
        assertTrue(resolveWindowOcclusionRects(fullScreen, emptyList(), listOf(imeFullBackdrop), isIme = true, isSystem = false, isFocusedOrActive = false, screenW = screenW, screenH = screenH).isEmpty())
        val normalImeBounds = dpRect(0, 560, 410, 340, d)
        assertEquals(listOf(normalImeBounds), resolveWindowOcclusionRects(normalImeBounds, emptyList(), emptyList(), isIme = true, isSystem = false, isFocusedOrActive = false, screenW = screenW, screenH = screenH))
        val fullKeysIme = resolveWindowOcclusionRects(fullScreen, emptyList(), listOf(dpRect(0, 10, 400, 100, d), dpRect(0, 800, 400, 90, d)), isIme = true, isSystem = false, isFocusedOrActive = false, screenW = screenW, screenH = screenH)
        assertEquals(listOf(fullScreen), fullKeysIme)

        //    (c) API 33+ non-rectangular SystemUI status+nav Region only occludes the top and bottom strips.
        val statusStrip = dpRect(0, 0, 410, 32, d)
        val navStrip = dpRect(0, 856, 410, 44, d)
        val navBack = dpRect(60, 862, 48, 36, d)
        val sysRegionOcc = resolveWindowOcclusionRects(
            windowBounds = fullScreen,
            regionRects = listOf(statusStrip, navStrip),
            rawClickables = listOf(navBack),
            isIme = false,
            isSystem = true,
            isFocusedOrActive = false,
            screenW = screenW,
            screenH = screenH,
        )
        assertEquals(listOf(statusStrip, navStrip), sysRegionOcc)

        //    (d) Unfocused full-screen SystemUI floating HUD (2 pills) only occludes its 2 pills,
        //        while focused Notification Shade (or >=8 controls) occludes the full screen.
        val hudPause = dpRect(320, 120, 36, 36, d)
        val hudStop = dpRect(364, 120, 36, 36, d)
        assertEquals(
            listOf(hudPause, hudStop),
            resolveWindowOcclusionRects(fullScreen, emptyList(), listOf(hudPause, hudStop), isIme = false, isSystem = true, isFocusedOrActive = false, screenW = screenW, screenH = screenH),
        )
        assertEquals(
            listOf(fullScreen),
            resolveWindowOcclusionRects(fullScreen, emptyList(), listOf(hudPause, hudStop), isIme = false, isSystem = true, isFocusedOrActive = true, screenW = screenW, screenH = screenH),
        )
        val eightTiles = (0 until 8).map { i -> dpRect(10 + i * 44, 100, 36, 36, d) }
        assertEquals(
            listOf(fullScreen),
            resolveWindowOcclusionRects(fullScreen, emptyList(), eightTiles, isIme = false, isSystem = true, isFocusedOrActive = false, screenW = screenW, screenH = screenH),
        )
        assertTrue(resolveWindowOcclusionRects(SnapRect(0, 0, 0, 0), emptyList(), listOf(hudPause), isIme = false, isSystem = false, isFocusedOrActive = true, screenW = screenW, screenH = screenH).isEmpty())
        assertTrue(resolveWindowOcclusionRects(fullScreen, emptyList(), emptyList(), isIme = false, isSystem = false, isFocusedOrActive = true, screenW = screenW, screenH = screenH).isEmpty())

        // 4. End-to-end multi-window merge with occlusionRects: app Send button above full-screen IME & behind
        //    non-rectangular SystemUI survives, while app button behind keyboard and behind nav bar are occluded.
        val appSendAboveIme = dpRect(340, 480, 48, 40, d)
        val appBehindIme = dpRect(120, 640, 48, 40, d)
        val appBehindNav = dpRect(60, 862, 48, 36, d)
        val mergedMulti = buildSnapTargetSnapshotFromWindows(
            windowsTopToBottom = listOf(
                SnapWindowLayer(fullScreen, listOf(navBack), occludesLowerWindows = true, occlusionRects = sysRegionOcc),
                SnapWindowLayer(fullScreen, listOf(imeKeyQ, imeKeyEnter), occludesLowerWindows = true, occlusionRects = imeOcc),
                SnapWindowLayer(fullScreen, listOf(appSendAboveIme, appBehindIme, appBehindNav), occludesLowerWindows = true),
            ),
            density = d,
            screenW = screenW,
            screenH = screenH,
        )
        val mergedSet = mergedMulti.smallTargets.map { it.rect }.toSet()
        assertTrue("Nav bar button must survive", navBack in mergedSet)
        assertTrue("IME keys must survive", imeKeyQ in mergedSet && imeKeyEnter in mergedSet)
        assertTrue("App Send button above full-screen IME must NOT be occluded", appSendAboveIme in mergedSet)
        assertFalse("App button hidden under IME keys must still be occluded", appBehindIme in mergedSet)
    }

    @Test
    fun realisticAimSpeedsFittsDecelDirectionalClearancePillApproachLateralGuideAndWindowEventsWork() {
        val d = 2f
        val cfgDef = AssistSnapConfig.DEFAULT

        // 1. Realistic aiming speed (180 dp/s) and Fitts deceleration (420 -> 110 dp/s) engage full brake & steer,
        //    rather than stalling behind a 45ms lagging filter EMA or low 206 dp/s cutoff.
        val icon = dpRect(100, 120, 48, 48, d)
        val iconSnap = buildSnapTargetSnapshot(listOf(icon), d, 1000, 2000)

        val steadyState = MutableSnapAssistState()
        steadyState.beginTouch()
        val extStep = steadyState.adjustStep(icon.left - 6f * d, icon.centerY, 3f * d, 0f, 180f, 1f, 0.016f, d, iconSnap, false, cfgDef)
        assertTrue("180 dp/s approach must engage clear exterior magnetic pull (steer=${steadyState.lastApproachSteerPx})", steadyState.lastApproachSteerPx > 1.5f * d && extStep.first > 4.5f * d)
        repeat(8) {
            steadyState.adjustStep(icon.centerX, icon.centerY, 2.8f * d, 0f, 180f, 1f, 0.016f, d, iconSnap, false, cfgDef)
        }
        assertTrue("180 dp/s inside aiming must engage full configured brake (gain=${steadyState.currentGain})", steadyState.currentGain < 0.60f)

        val fittsState = MutableSnapAssistState()
        fittsState.beginTouch()
        fittsState.adjustStep(icon.left - 30f * d, icon.centerY, 10f * d, 0f, 460f, 1f, 0.016f, d, iconSnap, false, cfgDef)
        // User decelerates sharply (instSpeed ~ 110 dp/s) while lagging upstream EMA still reports 360 -> 280 dp/s.
        var fittsSteer = 0f
        repeat(3) {
            fittsState.adjustStep(icon.left - 6f * d, icon.centerY, 1.75f * d, 0f, 340f, 1f, 0.016f, d, iconSnap, false, cfgDef)
            if (fittsState.lastApproachSteerPx > fittsSteer) fittsSteer = fittsState.lastApproachSteerPx
        }
        assertTrue("Fitts deceleration must rapidly wake exterior magnetism despite lagging EMA (steer=$fittsSteer)", fittsSteer > 0.6f * d)
        repeat(5) {
            fittsState.adjustStep(icon.centerX, icon.centerY, 1.75f * d, 0f, 290f, 1f, 0.016f, d, iconSnap, false, cfgDef)
        }
        assertTrue("Fitts deceleration inside target must engage crisp braking (gain=${fittsState.currentGain})", fittsState.currentGain < 0.65f)

        // 2. Touching siblings (e.g., bottom nav tabs with gap=0 horizontally): open top side retains
        //    full directional capture, magnetic pull & click rescue, while shared seam stays neutral.
        val tabLeft = dpRect(20, 700, 90, 48, d)
        val tabRight = dpRect(110, 700, 90, 48, d)
        val tabSnap = buildSnapTargetSnapshot(listOf(tabLeft, tabRight), d, 1000, 2000)
        val tabLeftTarget = tabSnap.smallTargets.first { it.rect == tabLeft }

        assertEquals(0f, computeDirectionalOuterRadiusPx(tabLeftTarget, tabLeft.centerX, tabLeft.top - 6f * d, 0f, cfgDef.gapRadiusRatio, d, tabSnap.allClickables), 0f)
        assertEquals(0f, computeDirectionalOuterRadiusPx(tabLeftTarget.copy(edgeCaptureEligible = false), tabLeft.centerX, tabLeft.top - 6f * d, 12f, cfgDef.gapRadiusRatio, d, tabSnap.allClickables), 0f)
        assertTrue(computeDirectionalOuterRadiusPx(tabLeftTarget, tabLeft.centerX, tabLeft.top - 30f * d, 12f, cfgDef.gapRadiusRatio, Float.NaN, tabSnap.allClickables) > 0f)

        val aboveLeftAim = resolveSnapAim(tabLeft.centerX, tabLeft.top - 7f * d, d, tabSnap, allowEdgeCapture = true, config = cfgDef)
        assertEquals("Open top above touching tab must capture", tabLeft, aboveLeftAim.target?.rect)
        assertFalse(aboveLeftAim.inside)
        val seamAim = resolveSnapAim(tabLeft.right.toFloat(), tabLeft.top - 7f * d, d, tabSnap, allowEdgeCapture = true, config = cfgDef)
        assertNull("Shared seam above touching tabs must stay strictly neutral", seamAim.target)
        val tabClick = MutableSnapAssistState().resolveClickPoint(tabLeft.centerX, tabLeft.top - 7f * d, d, tabSnap, cfgDef)
        assertTrue("Click near open top of touching tab must rescue", tabClick.wasEdgeSnapped)
        assertEquals(tabLeft, tabClick.snappedTarget?.rect)
        val tabApproach = MutableSnapAssistState()
        tabApproach.adjustStep(tabLeft.centerX, tabLeft.top - 7f * d, 0f, 3f * d, 150f, 1f, 0.016f, d, tabSnap, false, cfgDef)
        assertTrue("Approaching touching tab from open top must apply exterior magnetism", tabApproach.lastApproachSteerPx > 0.5f * d)

        // 3. Wide horizontal row (> 180dp) vertical approach pulls straight upward without sideways drift,
        //    while compact 2x1 pill (<= 180dp) pulls directly toward its exact center.
        val wideRow = dpRect(20, 260, 340, 52, d)
        val wideRowSnap = buildSnapTargetSnapshot(listOf(wideRow), d, 1000, 2000)
        val wideRowState = MutableSnapAssistState()
        val wideRowStep = wideRowState.adjustStep(wideRow.left + 80f * d, wideRow.bottom + 6f * d, 0f, -3f * d, 140f, 1f, 0.016f, d, wideRowSnap, false, cfgDef)
        assertTrue("Vertical approach to wide row must pull straight upward (step=$wideRowStep)", wideRowState.lastApproachSteerPx > 1f * d && wideRowStep.second < -4f * d)
        assertEquals("Vertical approach to wide row must not drift sideways", 0f, wideRowStep.first, 0.01f)

        val pill = dpRect(40, 220, 160, 48, d)
        val pillSnap = buildSnapTargetSnapshot(listOf(pill), d, 1000, 2000)
        val pillState = MutableSnapAssistState()
        val pillStep = pillState.adjustStep(pill.left + 20f * d, pill.bottom + 6f * d, 0f, -3f * d, 140f, 1f, 0.016f, d, pillSnap, false, cfgDef)
        assertTrue("Vertical approach near left end of compact 2x1 pill pulls inward toward pill center (step=$pillStep)", pillState.lastApproachSteerPx > 1f * d && pillStep.second < -3f * d && pillStep.first > 0f)

        // 4. Inside-target center-seeking pull (default behavior):
        //    pulls off-center motion toward target center both entering AND past midline near rim,
        //    and stays strictly 0 when strength=0.
        val latState = MutableSnapAssistState()
        val offY = icon.top + 6f * d
        val (latDx, latDy) = latState.adjustStep(icon.left + 8f * d, offY, 3f * d, 0f, 120f, 1f, 0.016f, d, iconSnap, false, cfgDef)
        assertTrue("Off-center horizontal entry must pull toward target center (dx=$latDx, dy=$latDy)", latDy > 0.5f * d && latState.lastApproachSteerPx > 0.5f * d)
        val zeroStrengthState = MutableSnapAssistState()
        val (_, zeroLatDy) = zeroStrengthState.adjustStep(icon.left + 8f * d, offY, 3f * d, 0f, 120f, 1f, 0.016f, d, iconSnap, false, cfgDef.copy(strengthPercent = 0))
        assertEquals(0f, zeroLatDy, 0.0001f)
        assertEquals(0f, zeroStrengthState.lastApproachSteerPx, 0.0001f)
        val exitLatState = MutableSnapAssistState()
        val (_, exitLatDy) = exitLatState.adjustStep(icon.right - 4f * d, offY, 3f * d, 0f, 120f, 1f, 0.016f, d, iconSnap, false, cfgDef)
        assertTrue("Unlatched off-center motion past midline near rim must still pull toward center (dy=$exitLatDy)", exitLatDy > 0.5f * d && exitLatState.lastApproachSteerPx > 0.5f * d)

        // 4b. Exterior rotational direction bend turns a grazing near-miss (7dp above top edge) into a clean hit
        //     at default 60% strength, while 0% strength stays unbent and misses.
        fun runGrazingApproach(cfg: AssistSnapConfig): Boolean {
            val s = MutableSnapAssistState()
            s.beginTouch()
            var gx = icon.left - 16f * d
            var gy = icon.top - 7f * d
            repeat(30) {
                if (icon.contains(gx, gy)) return true
                val (sx, sy) = s.adjustStep(gx, gy, 1.5f * d, 0f, 150f, 1f, 1f / 120f, d, iconSnap, false, cfg)
                gx += sx
                gy += sy
            }
            return icon.contains(gx, gy)
        }
        assertTrue("Default 60% directional bend must rescue grazing near-miss 7dp above icon", runGrazingApproach(cfgDef))
        assertFalse("0% strength must stay unbent and miss grazing path", runGrazingApproach(AssistSnapConfig.fromSettings(strengthPercent = 0)))

        // 5. Dense grid retains strong inside deceleration (brakeDensityFactor floor) while damping exterior steer,
        //    and moderate slow-pointer ballistics (0.50x) preserves noticeable target contrast without collapsing into mud.
        val denseRects = ArrayList<SnapRect>(20)
        for (row in 0 until 4) {
            for (col in 0 until 5) {
                denseRects.add(dpRect(20 + col * 44, 100 + row * 44, 36, 36, d))
            }
        }
        val denseSnap = buildSnapTargetSnapshot(denseRects, d, 1000, 2000)
        val denseCenter = denseSnap.smallTargets.first { it.rect == dpRect(20 + 2 * 44, 100 + 1 * 44, 36, 36, d) }.rect
        val denseBrakeState = MutableSnapAssistState()
        repeat(10) {
            denseBrakeState.adjustStep(denseCenter.centerX, denseCenter.centerY, 2f * d, 0f, 140f, 1f, 0.016f, d, denseSnap, false, cfgDef)
        }
        assertTrue("Dense grid center tile must still retain clear inside deceleration (gain=${denseBrakeState.currentGain})", denseBrakeState.currentGain < 0.68f)

        val slowAccelState = MutableSnapAssistState()
        repeat(12) {
            slowAccelState.adjustStep(icon.centerX, icon.centerY, 2f * d, 0f, 100f, 0.50f, 0.016f, d, iconSnap, false, cfgDef)
        }
        assertTrue("Moderate slow pointer accel (0.50x) must still get distinct target slowdown contrast (gain=${slowAccelState.currentGain})", slowAccelState.currentGain in 0.72f..0.88f)
        val extremeSlowState = MutableSnapAssistState()
        repeat(8) {
            val step = extremeSlowState.adjustStep(icon.centerX, icon.centerY, 2f * d, 0f, 80f, 0.25f, 0.016f, d, iconSnap, false, cfgDef)
            assertEquals("Ultra-slow ballistics below mud floor must not stack further", 2f * d, step.first, 0.001f)
        }

        // 6. TYPE_WINDOWS_CHANGED classifier suppresses own cursor/highlight bounds storms on both API 28+ and API < 28
        //    while preserving immediate clear on genuine foreign window lifecycle changes.
        assertEquals(SnapWindowEventReaction.IGNORE, classifySnapWindowsChangedEvent(hasWindowChangesApi = true, hasLifecycleChange = false, msSinceOwnWindowMutation = 900L, msSinceOwnBoundsMutation = 40L))
        assertEquals(SnapWindowEventReaction.INVALIDATE_KEEP_CACHE, classifySnapWindowsChangedEvent(hasWindowChangesApi = true, hasLifecycleChange = false, msSinceOwnWindowMutation = 900L, msSinceOwnBoundsMutation = 500L))
        assertEquals(SnapWindowEventReaction.INVALIDATE_KEEP_CACHE, classifySnapWindowsChangedEvent(hasWindowChangesApi = true, hasLifecycleChange = true, msSinceOwnWindowMutation = 100L, msSinceOwnBoundsMutation = 900L))
        assertEquals(SnapWindowEventReaction.INVALIDATE_AND_CLEAR, classifySnapWindowsChangedEvent(hasWindowChangesApi = true, hasLifecycleChange = true, msSinceOwnWindowMutation = 900L, msSinceOwnBoundsMutation = 40L))
        assertEquals(SnapWindowEventReaction.IGNORE, classifySnapWindowsChangedEvent(hasWindowChangesApi = false, hasLifecycleChange = false, msSinceOwnWindowMutation = 900L, msSinceOwnBoundsMutation = 40L))
        assertEquals(SnapWindowEventReaction.INVALIDATE_KEEP_CACHE, classifySnapWindowsChangedEvent(hasWindowChangesApi = false, hasLifecycleChange = false, msSinceOwnWindowMutation = 100L, msSinceOwnBoundsMutation = 900L))
        assertEquals(SnapWindowEventReaction.INVALIDATE_AND_CLEAR, classifySnapWindowsChangedEvent(hasWindowChangesApi = false, hasLifecycleChange = false, msSinceOwnWindowMutation = 900L, msSinceOwnBoundsMutation = 900L))

        // 7. Sensitivity-adaptive speed scaling preserves full aiming feel at 2.8x (and up to 4.0x)
        //    while keeping genuine fast flicks 1:1 and never shrinking thresholds below 1.4x.
        assertEquals(1f, computeSnapSensitivitySpeedScale(Float.NaN), 0.0001f)
        assertEquals(1f, computeSnapSensitivitySpeedScale(0.8f), 0.0001f)
        assertEquals(1f, computeSnapSensitivitySpeedScale(1.4f), 0.0001f)
        assertEquals(2f, computeSnapSensitivitySpeedScale(2.8f), 0.0001f)
        assertEquals(SNAP_MAX_SENSITIVITY_SPEED_SCALE, computeSnapSensitivitySpeedScale(4.0f), 0.0001f)

        // At 2.8x sensitivity, 120 dp/s finger speed = 336 dp/s cursor speed (previously nearly dead!):
        // must still get full inside braking and grazing directional bend, while 380 dp/s finger flick (1064 dp/s cursor) passes 1:1.
        val hiSensBrake = MutableSnapAssistState()
        hiSensBrake.beginTouch()
        repeat(8) {
            hiSensBrake.adjustStep(icon.centerX, icon.centerY, 5.4f * d, 0f, 336f, 1f, 0.016f, d, iconSnap, false, cfgDef, sensitivity = 2.8f)
        }
        assertTrue("2.8x normal aiming (336 dp/s cursor = 120 dp/s finger) must engage full braking (gain=${hiSensBrake.currentGain})", hiSensBrake.currentGain < 0.60f)

        val hiSensFlick = MutableSnapAssistState()
        val flickStep = hiSensFlick.adjustStep(icon.centerX, icon.centerY, 17f * d, 0f, 1064f, 1f, 0.016f, d, iconSnap, false, cfgDef, sensitivity = 2.8f)
        assertEquals("2.8x fast finger flick (1064 dp/s cursor) must stay 1:1", 17f * d, flickStep.first, 0.001f)
        assertNull(hiSensFlick.highlightedTarget)

        val hiSensGraze = MutableSnapAssistState()
        hiSensGraze.beginTouch()
        var hx = icon.left - 16f * d
        var hy = icon.top - 7f * d
        var hitAt28x = false
        repeat(20) {
            if (icon.contains(hx, hy)) {
                hitAt28x = true
                return@repeat
            }
            val (sx, sy) = hiSensGraze.adjustStep(hx, hy, 2.8f * d, 0f, 336f, 1f, 1f / 120f, d, iconSnap, false, cfgDef, sensitivity = 2.8f)
            hx += sx
            hy += sy
        }
        assertTrue("2.8x normal aiming grazing 7dp above icon must bend into target", hitAt28x || icon.contains(hx, hy))

        // 8. Fully unrestricted 360-degree yaw angle engages smooth magnetic bend & pull across all angles:
        //    wide 80 deg glancing, exact 90 deg parallel, 135 deg diagonal away, near-180 deg (no sideways kink),
        //    and exact 180 deg radial away (no flip singularity), while parallel passes along elongated pills also pull in.
        val wideAngleState = MutableSnapAssistState()
        val wideDx = 0.52f * d // cos(~80 deg) ≈ 0.174 toward icon center from left
        val wideDy = 2.95f * d
        val (wideStepX, _) = wideAngleState.adjustStep(icon.left - 6f * d, icon.centerY, wideDx, wideDy, 150f, 1f, 0.016f, d, iconSnap, false, cfgDef)
        assertTrue("Wide ~80 deg glancing approach must engage bend & pull (steer=${wideAngleState.lastApproachSteerPx})", wideAngleState.lastApproachSteerPx > 0.5f * d && wideStepX > wideDx)

        val exactParallelState = MutableSnapAssistState()
        val (parStepX, parStepY) = exactParallelState.adjustStep(icon.left - 6f * d, icon.centerY, 0f, 3f * d, 150f, 1f, 0.016f, d, iconSnap, false, cfgDef)
        assertTrue("Exact 90 deg parallel pass must engage bend & pull toward icon (step=$parStepX,$parStepY)", exactParallelState.lastApproachSteerPx > 1f * d && parStepX > 1.5f * d && parStepY < 3f * d)

        val awayDiagState = MutableSnapAssistState()
        val (diagStepX, diagStepY) = awayDiagState.adjustStep(icon.left - 6f * d, icon.centerY, -2.12f * d, 2.12f * d, 150f, 1f, 0.016f, d, iconSnap, false, cfgDef)
        assertTrue("135 deg diagonal-away pass must engage omnidirectional pull & tangential damping", awayDiagState.lastApproachSteerPx > 1f * d && diagStepX > -2.12f * d && diagStepY < 2.12f * d)

        val near180State = MutableSnapAssistState()
        val near180Dy = 0.26f * d // ~175 deg away from icon center
        val (n180StepX, n180StepY) = near180State.adjustStep(icon.left - 6f * d, icon.centerY, -2.99f * d, near180Dy, 150f, 1f, 0.016f, d, iconSnap, false, AssistSnapConfig.fromSettings(100, 80, 12))
        assertTrue("Near-180 deg at 100% strength must stay smooth with damped sideways component (step=$n180StepX,$n180StepY)", n180StepX > -2.99f * d && n180StepY in 0f..near180Dy)

        val exact180State = MutableSnapAssistState()
        val (awayStepX, awayStepY) = exact180State.adjustStep(icon.left - 6f * d, icon.centerY, -3f * d, 0f, 150f, 1f, 0.016f, d, iconSnap, false, cfgDef)
        assertTrue("Exact 180 deg motion away must apply smooth radial pull toward icon", exact180State.lastApproachSteerPx > 1f * d && awayStepX > -3f * d)
        assertEquals("Exact 180 deg motion must have zero sideways deflection", 0f, awayStepY, 0.0001f)

        val wideRowParallelState = MutableSnapAssistState()
        val (rowParX, rowParY) = wideRowParallelState.adjustStep(wideRow.left + 80f * d, wideRow.bottom + 6f * d, 3f * d, 0f, 140f, 1f, 0.016f, d, wideRowSnap, false, cfgDef)
        assertTrue("Horizontal 90 deg parallel glide below wide row must pull upward into row (step=$rowParX,$rowParY)", wideRowParallelState.lastApproachSteerPx > 1f * d && rowParY < -1.5f * d && rowParX < 3f * d)

        // 9. Even at 100% strength & 20dp capture radius, steadily pushing outward (165..180 deg) from 1dp outside
        //    an elongated pill exerts strong magnetic resistance without reversing controls or trapping on the edge.
        val cfgFull = AssistSnapConfig.fromSettings(100, 75, 20)
        val escapeState = MutableSnapAssistState()
        escapeState.beginTouch()
        var ex = pill.centerX
        var ey = pill.top - 1f * d
        repeat(24) {
            val (sx, sy) = escapeState.adjustStep(ex, ey, 1.5f * d, -6f * d, 140f, 1f, 0.040f, d, pillSnap, false, cfgFull)
            assertTrue("Steep outward exit (~166 deg) at 100% must keep advancing upward instead of reversing into pill (sy=$sy)", sy < 0f)
            ex += sx
            ey += sy
        }
        assertTrue("Sustained outward push at 100% must escape capture zone cleanly (dist=${(pill.top - ey) / d}dp)", pill.top - ey > 20f * d)
    }

    @Test
    fun denseZoneTransitSeamClearanceAndCrowdedExitPreventMutualTugOfWar() {
        val d = 2f
        val cfgDef = AssistSnapConfig.DEFAULT
        val cfgMax = AssistSnapConfig.fromSettings(100, 75, 20)

        // 1. Directional seam width returns infinity for isolated controls (ignoring wrapping ancestors),
        //    full open clearance above touching tabs, and exact tight seam width inside dense gaps (also safe on NaN density).
        val solo = dpRect(100, 100, 40, 40, d)
        val soloParent = dpRect(90, 90, 60, 60, d)
        val soloSnap = buildSnapTargetSnapshot(listOf(soloParent, solo), d, 1000, 2000)
        val soloTarget = soloSnap.smallTargets.first { it.rect == solo }
        assertEquals(
            Float.POSITIVE_INFINITY,
            computeDirectionalSeamWidthDp(soloTarget, solo.left - 6f * d, solo.centerY, d, soloSnap.allClickables),
            0f,
        )
        assertEquals(
            Float.POSITIVE_INFINITY,
            computeDirectionalSeamWidthDp(soloTarget, solo.left - 6f * d, solo.centerY, Float.NaN, soloSnap.allClickables),
            0f,
        )
        val soloParentTarget = soloSnap.smallTargets.first { it.rect == soloParent }
        assertEquals(
            Float.POSITIVE_INFINITY,
            computeDirectionalSeamWidthDp(soloParentTarget, soloParent.left - 6f * d, soloParent.centerY, d, soloSnap.allClickables),
            0f,
        )
        val gridRects = ArrayList<SnapRect>(20)
        for (row in 0 until 4) {
            for (col in 0 until 5) {
                gridRects.add(dpRect(20 + col * 36, 100 + row * 36, 32, 32, d))
            }
        }
        val gridSnap = buildSnapTargetSnapshot(gridRects, d, 1000, 2000)
        val tile0 = gridSnap.smallTargets.first { it.rect == dpRect(20, 100, 32, 32, d) }
        val seamDp = computeDirectionalSeamWidthDp(tile0, tile0.rect.right + 1.5f * d, tile0.rect.centerY, d, gridSnap.allClickables)
        assertEquals("4dp dense grid gap must report 4dp directional seam width", 4f, seamDp, 0.25f)

        // 2. Gliding horizontally and shallow-diagonally across a dense 5x4 grid (both 60% and 100% strength):
        //    zero backward tug/reversal, minimal lateral zigzag drift, transitSuppression engages, and release still centers.
        for (cfg in listOf(cfgDef, cfgMax)) {
            val s = MutableSnapAssistState()
            s.beginTouch()
            var x = tile0.rect.left + 2f * d
            var y = tile0.rect.bottom - 4f * d
            val dx = 2.2f * d
            val dy = 0.45f * d
            val stepLen = hypot(dx, dy)
            val ux = dx / stepLen
            val uy = dy / stepLen
            val startX = x
            val startY = y
            var minForwardRatio = Float.POSITIVE_INFINITY
            var maxDriftDp = 0f
            repeat(60) {
                val (sx, sy) = s.adjustStep(x, y, dx, dy, 140f, 1f, 0.016f, d, gridSnap, false, cfg)
                val forwardRatio = (sx * ux + sy * uy) / stepLen
                if (forwardRatio < minForwardRatio) minForwardRatio = forwardRatio
                x += sx
                y += sy
                val driftDp = abs(-(x - startX) * uy + (y - startY) * ux) / d
                if (driftDp > maxDriftDp) maxDriftDp = driftDp
            }
            assertTrue("Dense 5x4 glide must never reverse or stall (minRatio=$minForwardRatio, cfg=${cfg.strengthPercent}%)", minForwardRatio > 0.35f)
            assertTrue("Dense 5x4 shallow diagonal must not zigzag/drift strongly (drift=${maxDriftDp}dp)", maxDriftDp < 4f)
            assertTrue("Multi-target crossing must activate transitSuppression (${s.transitSuppression})", s.transitSuppression >= 0.9f)
            // Even after transit, lifting finger off-center inside a dense destination tile still pulls toward center!
            val destTile = dpRect(20 + 3 * 36, 100 + 1 * 36, 32, 32, d)
            val destStartX = destTile.left + 4f * d
            val destStartY = destTile.top + 4f * d
            val settle = s.resolveReleaseSnapPoint(destStartX, destStartY, d, gridSnap, cfg)
            assertNotNull("Release snap must still settle destination tile after dense transit", settle)
            assertEquals(destStartX + (destTile.centerX - destStartX) * cfg.releaseCenterPullFraction, settle!!.first, 0.01f)
            assertEquals(destStartY + (destTile.centerY - destStartY) * cfg.releaseCenterPullFraction, settle.second, 0.01f)
        }

        // 3. Home-screen icon grid corridor (60dp icons, 16dp gaps): gliding along the whitespace corridor
        //    must stay straight instead of getting yanked into rows by competing icon centers.
        val homeRects = ArrayList<SnapRect>(16)
        for (row in 0 until 4) {
            for (col in 0 until 4) {
                homeRects.add(dpRect(20 + col * 76, 100 + row * 76, 60, 60, d))
            }
        }
        val homeSnap = buildSnapTargetSnapshot(homeRects, d, 1000, 2000)
        val homeState = MutableSnapAssistState()
        homeState.beginTouch()
        var hx = 20f * d
        var hy = 167f * d // 7dp below row 0, 9dp above row 1
        val startHy = hy
        repeat(80) {
            val (sx, sy) = homeState.adjustStep(hx, hy, 2.2f * d, 0.05f * d, 140f, 1f, 0.016f, d, homeSnap, false, cfgDef)
            assertTrue("Corridor glide must never stall/reverse (sx=$sx)", sx > 1.0f * d)
            hx += sx
            hy += sy
        }
        assertTrue("Home-screen corridor glide must not be hijacked into icon rows (drift=${abs(hy - (startHy + 80 * 0.05f * d)) / d}dp)", abs(hy - (startHy + 80 * 0.05f * d)) / d < 4f)

        // 4. Tight 4-icon toolbar (40dp icons, 4dp gap): exiting Icon 0 toward Icon 1 has zero backward tug,
        //    and gliding out into wide open space decays transitSuppression back to 0 so a distant isolated button
        //    retains full magnetism within the same stroke.
        val toolbar = (0 until 4).map { c -> dpRect(20 + c * 44, 100, 40, 40, d) }
        val isolatedFar = dpRect(320, 100, 40, 40, d)
        val mixedSnap = buildSnapTargetSnapshot(toolbar + isolatedFar, d, 1000, 2000)
        val mixedState = MutableSnapAssistState()
        mixedState.beginTouch()
        // Exit right half of toolbar[0] toward toolbar[1]
        val (exitStepX, _) = mixedState.adjustStep(toolbar[0].right - 4f * d, toolbar[0].centerY, 2.2f * d, 0f, 120f, 1f, 0.016f, d, mixedSnap, false, cfgMax)
        assertTrue("Leaving tight toolbar icon toward neighbor must not reverse (stepX=$exitStepX)", exitStepX > 0.5f * d)
        // Cross toolbar[1] and toolbar[2] to trigger full transitSuppression
        mixedState.adjustStep(toolbar[1].centerX, toolbar[1].centerY, 2.2f * d, 0f, 120f, 1f, 0.016f, d, mixedSnap, false, cfgMax)
        mixedState.adjustStep(toolbar[2].centerX, toolbar[2].centerY, 2.2f * d, 0f, 120f, 1f, 0.016f, d, mixedSnap, false, cfgMax)
        assertTrue(mixedState.transitSuppression >= 0.9f)
        // Slow fine-aim dwell inside toolbar[2] decays transitSuppression smoothly down to zero
        val beforeSettle = mixedState.transitSuppression
        repeat(10) {
            mixedState.adjustStep(toolbar[2].centerX, toolbar[2].centerY, 0.5f * d, 0f, 20f, 1f, 0.016f, d, mixedSnap, false, cfgDef)
        }
        assertTrue("Slow settling inside a single target must decay transitSuppression", mixedState.transitSuppression < beforeSettle * 0.4f)
        repeat(20) {
            mixedState.adjustStep(toolbar[2].centerX, toolbar[2].centerY, 0.5f * d, 0f, 20f, 1f, 0.016f, d, mixedSnap, false, cfgDef)
        }
        assertEquals("Extended slow settling must clear transitSuppression to 0", 0f, mixedState.transitSuppression, 0.001f)
        // Medium-gap (30dp) sibling hop bumps transitSuppression to 0.75; distant isolated hop (> 36dp) keeps it at 0
        val medA = dpRect(20, 400, 40, 40, d)
        val medB = dpRect(90, 400, 40, 40, d) // 30dp gap (between 24dp close & 36dp transit thresholds)
        val farC = dpRect(260, 400, 40, 40, d) // 130dp gap
        val pairSnap = buildSnapTargetSnapshot(listOf(medA, medB, farC), d, 1000, 2000)
        val pairState = MutableSnapAssistState()
        pairState.beginTouch()
        pairState.adjustStep(medA.centerX, medA.centerY, 2f * d, 0f, 120f, 1f, 0.016f, d, pairSnap, false, cfgDef)
        pairState.adjustStep(medB.centerX, medB.centerY, 2f * d, 0f, 120f, 1f, 0.016f, d, pairSnap, false, cfgDef)
        assertEquals("30dp sibling hop should bump transitSuppression to 0.75", 0.75f, pairState.transitSuppression, 0.001f)
        pairState.beginTouch()
        pairState.adjustStep(medA.centerX, medA.centerY, 2f * d, 0f, 120f, 1f, 0.016f, d, pairSnap, false, cfgDef)
        pairState.adjustStep(farC.centerX, farC.centerY, 2f * d, 0f, 120f, 1f, 0.016f, d, pairSnap, false, cfgDef)
        assertEquals("Hop to distant isolated button must not engage transitSuppression", 0f, pairState.transitSuppression, 0.001f)
        // Re-engage transit, then glide across wide empty whitespace toward isolatedFar
        mixedState.adjustStep(toolbar[3].centerX, toolbar[3].centerY, 2.2f * d, 0f, 120f, 1f, 0.016f, d, mixedSnap, false, cfgDef)
        assertTrue(mixedState.transitSuppression >= 0.75f)
        repeat(25) { idx ->
            mixedState.adjustStep((210f + idx * 3.5f) * d, toolbar[0].centerY, 3.5f * d, 0f, 160f, 1f, 0.016f, d, mixedSnap, false, cfgDef)
        }
        assertEquals("Open whitespace travel must fully decay transitSuppression", 0f, mixedState.transitSuppression, 0.001f)
        // Approaching distant isolated button after open space restores full exterior pull
        mixedState.adjustStep(isolatedFar.left - 6f * d, isolatedFar.centerY, 2.5f * d, 0f, 140f, 1f, 0.016f, d, mixedSnap, false, cfgDef)
        assertTrue("Isolated button after open whitespace must regain full magnetic pull (steer=${mixedState.lastApproachSteerPx})", mixedState.lastApproachSteerPx > 1f * d)
    }

    private fun prewarmBrakedInside(
        state: MutableSnapAssistState, target: SnapRect, snapshot: SnapTargetSnapshot,
        d: Float, dt: Float, cfg: AssistSnapConfig,
    ): Float {
        state.reset()
        state.beginTouch()
        val dx = 25f * d * dt
        // Repeated samples exactly on the anchor have no outward component.
        state.adjustStep(target.left - 30f * d, target.centerY, dx, 0f, 25f, 1f, dt, d, snapshot, false, cfg)
        repeat((0.25f / dt).toInt() + 10) {
            state.adjustStep(target.centerX, target.centerY, dx, 0f, 25f, 1f, dt, d, snapshot, false, cfg)
        }
        assertEquals(1f - cfg.maxInsideBrake, state.currentGain, 0.02f)
        assertNull(state.centeredTargetRect)
        return state.currentGain
    }

    @Test
    fun heavyBrakeInsideAndObliqueOutsideKeepRawProjectionFloorAndGuidance() {
        val configs = listOf(AssistSnapConfig.DEFAULT, AssistSnapConfig.fromSettings(100, 80, 24))
        val envs = listOf(2f to (1f / 60f), 2.75f to (1f / 120f))
        val minFwdFraction = 0.20f
        val invSqrt2 = sqrt(0.5f)
        val (cos135, sin135) = -invSqrt2 to invSqrt2

        for ((d, dt) in envs) {
            val icon = dpRect(100, 120, 48, 48, d)
            val snap = buildSnapTargetSnapshot(listOf(icon), d, (412 * d).toInt(), (915 * d).toInt())
            val stepLen = 3f * d
            for (cfg in configs) {
                // Multi-frame inside-to-outside exit with accumulated positions.
                for ((dirX, dirY) in listOf(cos135 to sin135, -1f to 0f)) {
                    val (dx, dy) = stepLen * dirX to stepLen * dirY
                    val s = MutableSnapAssistState()
                    prewarmBrakedInside(s, icon, snap, d, dt, cfg)
                    var x = icon.left + 8f * d
                    var y = icon.centerY
                    var exited = false
                    var escaped = false
                    for (frame in 0 until 180) {
                        val (sx, sy) = s.adjustStep(x, y, dx, dy, 25f, 1f, dt, d, snap, false, cfg)
                        val fwdProj = sx * dirX + sy * dirY
                        assertTrue("fwdProj=$fwdProj below 20% raw (d=$d, dt=$dt, s=${cfg.strengthPercent}, f=$frame)", fwdProj >= minFwdFraction * stepLen - 1e-4f)
                        assertEquals(hypot(sx - dx * s.currentGain, sy - dy * s.currentGain), s.lastApproachSteerPx, 1e-4f)
                        if (frame == 0 && dirY != 0f) {
                            assertTrue("Inside oblique exit must keep inward lateral pull", (sx + sy) * invSqrt2 > 0.5f * d)
                        } else if (frame == 0) {
                            assertEquals(0f, sy, 1e-4f)
                        }
                        x += sx
                        y += sy
                        if (!icon.contains(x, y)) exited = true
                        if (icon.distanceTo(x, y) > cfg.maxOuterRadiusDp * d) {
                            escaped = true
                            break
                        }
                    }
                    assertTrue("Must exit target and escape outer radius (d=$d, dt=$dt, s=${cfg.strengthPercent})", exited && escaped)
                }

                // Pure tangential (90 deg) inside pull stays active while meeting raw 20% floor.
                val sTan = MutableSnapAssistState()
                prewarmBrakedInside(sTan, icon, snap, d, dt, cfg)
                val (tanX, tanY) = sTan.adjustStep(icon.left + 8f * d, icon.centerY, 0f, stepLen, 25f, 1f, dt, d, snap, false, cfg)
                assertTrue(tanX > 0.5f * d && tanY >= minFwdFraction * stepLen - 1e-4f && tanY <= stepLen * sTan.currentGain + 1e-4f)
                assertEquals(hypot(tanX, tanY - stepLen * sTan.currentGain), sTan.lastApproachSteerPx, 1e-4f)

                // Outside oblique (135 deg) exit from pre-braked state keeps raw 20% floor, lateral guidance & exact steer.
                val sOut = MutableSnapAssistState()
                prewarmBrakedInside(sOut, icon, snap, d, dt, cfg)
                val (dx135, dy135) = stepLen * cos135 to stepLen * sin135
                val (outX, outY) = sOut.adjustStep(icon.left - 2f * d, icon.centerY, dx135, dy135, 40f, 1f, dt, d, snap, false, cfg)
                assertTrue(outX * cos135 + outY * sin135 >= minFwdFraction * stepLen - 1e-4f)
                assertTrue("Outside oblique exit must keep inward lateral pull", (outX + outY) * invSqrt2 > 0.5f * d)
                assertEquals(hypot(outX - dx135 * sOut.currentGain, outY - dy135 * sOut.currentGain), sOut.lastApproachSteerPx, 1e-4f)
            }
        }
    }

    @Test
    fun cutoffHideBrakeOffAndSlowRecoveryBehaveCleanly() {
        val configs = listOf(
            AssistSnapConfig.DEFAULT,
            AssistSnapConfig.fromSettings(100, 80, 24),
            AssistSnapConfig.fromSettings(0, 80, 12),
        )
        val envs = listOf(2f to (1f / 60f), 2.75f to (1f / 120f))

        for ((d, dt) in envs) {
            val icon = dpRect(100, 120, 48, 48, d)
            val snap = buildSnapTargetSnapshot(listOf(icon), d, (412 * d).toInt(), (915 * d).toInt())
            val (inX, outX, dxSlow) = Triple(icon.left + 4f * d, icon.right + 1f * d, 25f * d * dt)

            for (cfg in configs) {
                fun checkOneToOne(x: Float, speed: Float, expectTarget: SnapRect?) {
                    val s = MutableSnapAssistState()
                    prewarmBrakedInside(s, icon, snap, d, dt, cfg)
                    val dx = speed * d * dt
                    val (sx, sy) = s.adjustStep(x, icon.centerY, dx, 0f, speed, 1f, dt, d, snap, false, cfg)
                    assertEquals(dx, sx, 0f)
                    assertEquals(0f, sy, 0f)
                    assertEquals(1f, s.currentGain, 0f)
                    assertEquals(0f, s.lastApproachSteerPx, 0f)
                    assertEquals(expectTarget, s.highlightedTarget?.rect)
                }

                val midBand = (cfg.speedCutoffDpPerSec + cfg.highlightHideSpeedDpPerSec) * 0.5f
                val hideSpeed = cfg.highlightHideSpeedDpPerSec + 60f
                checkOneToOne(inX, cfg.speedCutoffDpPerSec, icon)
                checkOneToOne(outX, cfg.speedCutoffDpPerSec, icon)
                checkOneToOne(inX, midBand, icon)
                checkOneToOne(outX, midBand, null)
                checkOneToOne(inX, hideSpeed, null)
                checkOneToOne(outX, hideSpeed, null)

                // Turning brake OFF clears residual gain immediately inside and outside.
                val cfgBrakeOff = AssistSnapConfig.fromSettings(cfg.strengthPercent, 0, cfg.radiusDp, cfg.showHighlight)
                val sOff = MutableSnapAssistState()
                prewarmBrakedInside(sOff, icon, snap, d, dt, cfg)
                val offIn = sOff.adjustStep(icon.left + 8f * d, icon.centerY, dxSlow, 0f, 25f, 1f, dt, d, snap, false, cfgBrakeOff)
                assertEquals(1f, sOff.currentGain, 0f)
                if (cfgBrakeOff.snapEnabled) assertTrue(offIn.first > dxSlow) else assertEquals(dxSlow, offIn.first, 0f)
                prewarmBrakedInside(sOff, icon, snap, d, dt, cfg)
                val offOut = sOff.adjustStep(icon.right + 30f * d, icon.centerY, dxSlow, 0f, 25f, 1f, dt, d, snap, false, cfgBrakeOff)
                assertEquals(1f, sOff.currentGain, 0f)
                assertEquals(dxSlow, offOut.first, 0f)
                assertEquals(0f, offOut.second, 0f)

                // Slowing back down after fast sweep smoothly re-engages brake and preserves release-snap rules.
                val sRec = MutableSnapAssistState()
                val preFastGain = prewarmBrakedInside(sRec, icon, snap, d, dt, cfg)
                val dxCut = cfg.speedCutoffDpPerSec * d * dt
                sRec.adjustStep(inX, icon.centerY, dxCut, 0f, cfg.speedCutoffDpPerSec, 1f, dt, d, snap, false, cfg)
                assertEquals(1f, sRec.currentGain, 0f)
                if (cfg.snapEnabled) assertNull(sRec.resolveReleaseSnapPoint(icon.left + 8f * d, icon.centerY, d, snap, cfg, 0L))
                sRec.adjustStep(icon.centerX, icon.centerY, dxSlow, 0f, 25f, 1f, dt, d, snap, false, cfg)
                assertTrue("gain=${sRec.currentGain}, pre=$preFastGain", sRec.currentGain > preFastGain + 0.10f && sRec.currentGain < 0.99f)
                repeat((0.35f / dt).toInt() + 10) {
                    sRec.adjustStep(icon.centerX, icon.centerY, dxSlow, 0f, 25f, 1f, dt, d, snap, false, cfg)
                }
                assertEquals(1f - cfg.maxInsideBrake, sRec.currentGain, 0.02f)
                if (cfg.snapEnabled) {
                    sRec.adjustStep(inX, icon.centerY, dxCut, 0f, cfg.speedCutoffDpPerSec, 1f, dt, d, snap, false, cfg)
                    assertNotNull(sRec.resolveReleaseSnapPoint(icon.left + 8f * d, icon.centerY, d, snap, cfg, 80L))
                }
            }
        }
    }

    @Test
    fun insideBrakeCompensationDeliversClearInwardPullAndPreservesSlowVsFastWithRealAccumulation() {
        val d = 2f
        val dt = 1f / 120f
        val icon = dpRect(100, 120, 48, 48, d)
        val snap = buildSnapTargetSnapshot(listOf(icon), d, (412 * d).toInt(), (915 * d).toInt())

        // Consistent timestep + real position accumulation: slow inward motion inside compact target
        // must overcome braking and show unmistakable net inward pull for both default and max configs.
        fun runInwardAccumulated(cfg: AssistSnapConfig, stepSpeedDp: Float, totalDp: Float): Float {
            val s = MutableSnapAssistState()
            s.beginTouch()
            val startX = icon.left + 4f * d
            var x = startX
            var y = icon.centerY
            val dx = stepSpeedDp * d * dt
            val frames = (totalDp / (stepSpeedDp * dt) + 0.5f).toInt().coerceAtLeast(1)
            repeat(frames) {
                val (sx, sy) = s.adjustStep(x, y, dx, 0f, stepSpeedDp, 1f, dt, d, snap, false, cfg)
                x += sx
                y += sy
            }
            return x - startX
        }

        val totalDp = 8f
        val slowSpeed = 120f
        val fastSpeed = 480f
        val brakeOnlyTravel = runInwardAccumulated(AssistSnapConfig.fromSettings(0, 45, 12), slowSpeed, totalDp)
        val defaultSlowTravel = runInwardAccumulated(AssistSnapConfig.DEFAULT, slowSpeed, totalDp)
        val defaultFastTravel = runInwardAccumulated(AssistSnapConfig.DEFAULT, fastSpeed, totalDp)
        val maxSlowTravel = runInwardAccumulated(AssistSnapConfig.fromSettings(100, 80, 24), slowSpeed, totalDp)
        val maxFastTravel = runInwardAccumulated(AssistSnapConfig.fromSettings(100, 80, 24), fastSpeed, totalDp)

        assertTrue("Default slow inward pull must clearly exceed unassisted 1.0x (got ${defaultSlowTravel / (totalDp * d)}x)", defaultSlowTravel >= totalDp * d * 1.30f)
        assertTrue("Default slow inward pull must clearly beat brake-only", defaultSlowTravel > brakeOnlyTravel * 1.8f)
        assertTrue("Max slow inward pull must clearly exceed unassisted 1.0x (got ${maxSlowTravel / (totalDp * d)}x)", maxSlowTravel >= totalDp * d * 1.50f)
        assertEquals("Default fast sweep must stay 1:1", totalDp * d, defaultFastTravel, 0.5f)
        assertEquals("Max fast sweep must stay 1:1", totalDp * d, maxFastTravel, 0.5f)
        assertTrue("Slow inward travel must clearly exceed fast sweep of same raw distance", defaultSlowTravel > defaultFastTravel * 1.25f)

        // Empty snapshot must clear stale target state while retaining fast velocity so a late-arriving scan cannot snap back.
        val emptyState = MutableSnapAssistState()
        emptyState.beginTouch()
        emptyState.adjustStep(icon.left + 6f * d, icon.centerY, 1f * d, 0f, 120f, 1f, dt, d, snap, false, AssistSnapConfig.DEFAULT)
        assertNotNull(emptyState.highlightedTarget)
        emptyState.adjustStep(icon.left + 6f * d, icon.centerY, 10f * d, 0f, 600f, 1f, dt, d, SnapTargetSnapshot.EMPTY, false, AssistSnapConfig.DEFAULT)
        assertNull("Empty snapshot must clear highlightedTarget", emptyState.highlightedTarget)
        assertNull("Empty snapshot must clear lockedTarget", emptyState.lockedTarget)
        assertNull("Empty snapshot must clear centeredTargetRect", emptyState.centeredTargetRect)
        assertEquals("Empty snapshot must reset currentGain", 1f, emptyState.currentGain, 0f)
        assertEquals("Empty snapshot must reset transitSuppression", 0f, emptyState.transitSuppression, 0f)
        assertFalse(emptyState.isHoldSnapSpeedAllowed(AssistSnapConfig.DEFAULT))
        assertNull(emptyState.resolveReleaseSnapPoint(icon.left + 6f * d, icon.centerY, d, snap, AssistSnapConfig.DEFAULT, idleMs = 16L))
    }

    @Test
    fun fastFlickSingleFrameJitterAndShortLiftGapStayOneToOneWhileRealDecelAndPauseSnap() {
        val d = 2f
        val icon = dpRect(100, 120, 48, 48, d)
        val snap = buildSnapTargetSnapshot(listOf(icon), d, (412 * d).toInt(), (915 * d).toInt())
        val cfg = AssistSnapConfig.DEFAULT

        // 1. Fast flick + single noisy jitter frame + 0..25ms release gap must stay 1:1 (no snapback or hold-snap).
        for (idleMs in listOf(0L, 16L, 25L)) {
            val s = MutableSnapAssistState()
            s.beginTouch()
            var x = icon.left - 24f * d
            val dt = 1f / 60f
            repeat(3) {
                val dx = 10f * d
                val (sx, _) = s.adjustStep(x, icon.centerY, dx, 0f, 600f, 1f, dt, d, snap, false, cfg)
                x += sx
            }
            val (jx, _) = s.adjustStep(x, icon.centerY, 0.5f * d, 0f, 420f, 1f, dt, d, snap, false, cfg)
            x += jx
            assertFalse("Single jitter frame after fast flick must not enable hold-snap", s.isHoldSnapSpeedAllowed(cfg))
            assertNull("Single jitter frame + ${idleMs}ms gap must not snap back", s.resolveReleaseSnapPoint(icon.left + 8f * d, icon.centerY, d, snap, cfg, idleMs = idleMs))
        }

        // 2. Pure fast flick with 20ms lift gap stays 1:1; explicit 50ms pause still snaps cleanly.
        val noJitter = MutableSnapAssistState()
        noJitter.beginTouch()
        noJitter.adjustStep(icon.left + 6f * d, icon.centerY, 10f * d, 0f, 600f, 1f, 1f / 60f, d, snap, false, cfg)
        assertNull("20ms release gap after fast flick must not snap back", noJitter.resolveReleaseSnapPoint(icon.left + 8f * d, icon.centerY, d, snap, cfg, idleMs = 20L))
        assertNotNull("Explicit 50ms pause after fast flick must still allow release snap", noJitter.resolveReleaseSnapPoint(icon.left + 8f * d, icon.centerY, d, snap, cfg, idleMs = 50L))

        // 3. Real multi-frame deceleration (2 frames at 60Hz, 3 frames at 120Hz) allows hold & release snap.
        for ((dt, decelFrames) in listOf((1f / 60f) to 2, (1f / 120f) to 3)) {
            val decel = MutableSnapAssistState()
            decel.beginTouch()
            var x = icon.left - 24f * d
            repeat(3) {
                val (sx, _) = decel.adjustStep(x, icon.centerY, 600f * d * dt, 0f, 600f, 1f, dt, d, snap, false, cfg)
                x += sx
            }
            repeat(decelFrames) { idx ->
                val ema = 360f - idx * 80f
                val (sx, _) = decel.adjustStep(icon.left + (4f + idx * 2f) * d, icon.centerY, 1f * d, 0f, ema, 1f, dt, d, snap, false, cfg)
                x += sx
            }
            assertTrue("Real deceleration (${decelFrames}f @ dt=$dt) must enable hold-snap", decel.isHoldSnapSpeedAllowed(cfg))
            assertNotNull("Real deceleration (${decelFrames}f @ dt=$dt) must allow release snap", decel.resolveReleaseSnapPoint(icon.left + 8f * d, icon.centerY, d, snap, cfg, idleMs = 0L))
        }

        // 4. Slight high-speed drift (650 -> 620 -> 600, all still above cutoff) must NOT pre-accumulate
        //    deceleration counters; a single subsequent low-speed frame must still stay 1:1.
        val drift = MutableSnapAssistState()
        drift.beginTouch()
        val driftDt = 1f / 60f
        var driftX = icon.left - 24f * d
        for (spd in listOf(650f, 620f, 600f)) {
            val (sx, _) = drift.adjustStep(driftX, icon.centerY, spd * d * driftDt, 0f, spd, 1f, driftDt, d, snap, false, cfg)
            driftX += sx
        }
        drift.adjustStep(icon.left + 6f * d, icon.centerY, 0.5f * d, 0f, 200f, 1f, driftDt, d, snap, false, cfg)
        assertFalse("650->620->600->single low frame must not enable hold-snap", drift.isHoldSnapSpeedAllowed(cfg))
        assertNull("650->620->600->single low frame must not release-snap", drift.resolveReleaseSnapPoint(icon.left + 8f * d, icon.centerY, d, snap, cfg, idleMs = 16L))
        // A second consecutive low-speed frame confirms real deceleration and allows snap.
        drift.adjustStep(icon.left + 7f * d, icon.centerY, 0.5f * d, 0f, 160f, 1f, driftDt, d, snap, false, cfg)
        assertTrue("Sustained low speed after high-speed drift must enable hold-snap", drift.isHoldSnapSpeedAllowed(cfg))
        assertNotNull("Sustained low speed after high-speed drift must allow release-snap", drift.resolveReleaseSnapPoint(icon.left + 8f * d, icon.centerY, d, snap, cfg, idleMs = 0L))

        // 5. 600 -> sustained 300 dp/s must unlock inside snap while keeping outside disallowed.
        val midSpeed = MutableSnapAssistState()
        midSpeed.beginTouch()
        var midX = icon.left - 100f * d
        repeat(3) {
            val (sx, _) = midSpeed.adjustStep(midX, icon.centerY, 600f * d * driftDt, 0f, 600f, 1f, driftDt, d, snap, false, cfg)
            midX += sx
        }
        repeat(6) {
            val (sx, _) = midSpeed.adjustStep(midX, icon.centerY, 300f * d * driftDt, 0f, 300f, 1f, driftDt, d, snap, false, cfg)
            midX += sx
        }
        assertTrue("Sustained 300 dp/s after 600 dp/s must enable hold-snap", midSpeed.isHoldSnapSpeedAllowed(cfg))
        assertNull("Sustained 300 dp/s must still disallow outside release-snap", midSpeed.resolveReleaseSnapPoint(icon.left - 6f * d, icon.centerY, d, snap, cfg, idleMs = 0L))
        assertNotNull("Sustained 300 dp/s must allow inside release-snap", midSpeed.resolveReleaseSnapPoint(icon.left + 8f * d, icon.centerY, d, snap, cfg, idleMs = 0L))
    }

    @Test
    fun cancellingHoldSnapLatchRestoresSlowPullAndReleaseWithoutClearingOtherOrCompletedLatches() {
        val d = 2f
        val dt = 1f / 60f
        val plus = dpRect(100, 120, 48, 48, d)
        val other = dpRect(260, 120, 48, 48, d)
        val snap = buildSnapTargetSnapshot(listOf(plus, other), d, (412 * d).toInt(), (915 * d).toInt())
        val cfg = AssistSnapConfig.DEFAULT
        val state = MutableSnapAssistState()
        val startX = plus.left - 6f * d

        state.beginTouch()
        val firstStep = state.adjustStep(startX, plus.centerY, 1f * d, 0f, 60f, 1f, dt, d, snap, false, cfg)
        val firstSteer = state.lastApproachSteerPx
        val curX = startX + firstStep.first
        assertTrue("Initial slow approach must engage magnetic pull", firstSteer > 0f)

        // Mismatched expectedRect must return null without latching.
        assertNull(state.resolveReleaseSnapPoint(curX, plus.centerY, d, snap, cfg, idleMs = 0L, expectedRect = other))
        assertNull(state.centeredTargetRect)

        // Hold snap resolves a candidate and latches `plus` before the animation arrives.
        val holdSettle = state.resolveReleaseSnapPoint(curX, plus.centerY, d, snap, cfg, idleMs = 0L)
        assertNotNull(holdSettle)
        assertEquals(plus, state.centeredTargetRect)

        // Cancelling a different target must never clear the active latch.
        state.clearCenteredTargetIfMatches(other)
        assertEquals(plus, state.centeredTargetRect)

        // Cancelling the unfinished hold snap clears only its matching latch so slow motion and UP still snap.
        state.clearCenteredTargetIfMatches(plus)
        assertNull(state.centeredTargetRect)

        val afterCancelStep = state.adjustStep(curX, plus.centerY, 1f * d, 0f, 60f, 1f, dt, d, snap, false, cfg)
        val nextX = curX + afterCancelStep.first
        assertTrue("Slow motion after cancelling hold snap must keep full magnetic pull", state.lastApproachSteerPx > firstSteer * 0.9f)
        val releaseSettle = state.resolveReleaseSnapPoint(nextX, plus.centerY, d, snap, cfg, idleMs = 0L)
        assertNotNull("Finger lift after cancelled hold snap must still settle toward target", releaseSettle)
        assertEquals(plus, state.centeredTargetRect)

        // Completed latch on the same target suppresses both re-pull and un-cancelled exterior steer.
        state.clearCenteredTargetIfMatches(other)
        assertEquals(plus, state.centeredTargetRect)
        assertNull(state.resolveReleaseSnapPoint(plus.left + 6f * d, plus.centerY, d, snap, cfg, idleMs = 0L))
        state.adjustStep(nextX, plus.centerY, 1f * d, 0f, 60f, 1f, dt, d, snap, false, cfg)
        assertTrue("Completed latch must keep exterior steer attenuated", state.lastApproachSteerPx < firstSteer * 0.35f)

        // Safe no-op on empty latch, and user-initiated outward-travel latch stays intact against mismatched cancel.
        val away = MutableSnapAssistState()
        away.clearCenteredTargetIfMatches(plus)
        assertNull(away.centeredTargetRect)
        away.beginTouch()
        repeat(4) {
            away.adjustStep(plus.right - 2f * d, plus.centerY, 4f, 0f, 25f, 1f, 0.016f, d, snap, false, cfg)
        }
        assertEquals(plus, away.centeredTargetRect)
        away.clearCenteredTargetIfMatches(other)
        assertEquals(plus, away.centeredTargetRect)
        assertNull(away.resolveReleaseSnapPoint(plus.right - 2f * d, plus.centerY, d, snap, cfg, idleMs = 0L))
    }

    private fun assertExactOneToOne(
        s: MutableSnapAssistState,
        dx: Float,
        dy: Float,
        step: Pair<Float, Float>,
        msg: String,
    ) {
        assertEquals("$msg (dx)", dx, step.first, 0f)
        assertEquals("$msg (dy)", dy, step.second, 0f)
        assertEquals("$msg (gain)", 1f, s.currentGain, 0f)
        assertEquals("$msg (steer)", 0f, s.lastApproachSteerPx, 0f)
        assertNull("$msg (highlight)", s.highlightedTarget)
        assertNull("$msg (locked)", s.lockedTarget)
    }

    @Test
    fun fastSweepJitterStaysOneToOneAndRealDecelRecovers() {
        val d = 2f
        val dt60 = 1f / 60f
        val icon = dpRect(100, 120, 48, 48, d)
        val snap = buildSnapTargetSnapshot(listOf(icon), d, (412 * d).toInt(), (915 * d).toInt())
        val cfgDef = AssistSnapConfig.DEFAULT
        val cfgMax = AssistSnapConfig.fromSettings(100, 80, 24)
        val cfgBrake = AssistSnapConfig.fromSettings(0, 80, 12)
        val inPos = (icon.left + 6f * d) to (icon.top + 6f * d)
        val outPos = (icon.left - 6f * d) to icon.centerY

        fun MutableSnapAssistState.step(
            pos: Pair<Float, Float>,
            dx: Float,
            dy: Float,
            spd: Float,
            dt: Float = dt60,
            cfg: AssistSnapConfig = cfgDef,
            sens: Float = SNAP_BASELINE_SENSITIVITY,
        ) = adjustStep(pos.first, pos.second, dx, dy, spd, 1f, dt, d, snap, false, cfg, sens)

        // (config, dt, maxSub24msFrames): 30/60Hz hold 1 frame; 90/120Hz hold 2; 240Hz holds 5.
        val jitterCases = listOf(
            Triple(cfgDef, 1f / 30f, 1),
            Triple(cfgDef, dt60, 1),
            Triple(cfgDef, 1f / 90f, 2),
            Triple(cfgDef, 1f / 120f, 2),
            Triple(cfgDef, 1f / 240f, 5),
            Triple(cfgMax, dt60, 1),
            Triple(cfgMax, 1f / 120f, 2),
            Triple(cfgBrake, dt60, 1),
        )
        for ((cfg, dt, hold) in jitterCases) {
            val fastDx = 600f * d * dt
            for ((label, pos) in listOf("in" to inPos, "out" to outPos)) {
                val s = MutableSnapAssistState()
                s.beginTouch()
                repeat(2) {
                    val fastStep = s.step(pos, fastDx, 0f, 600f, dt, cfg)
                    assertExactOneToOne(s, fastDx, 0f, fastStep, "fast $label")
                }
                repeat(hold) { f ->
                    val jSpd = if (f == 0) 420f else 200f
                    val jitterStep = s.step(pos, 0.5f * d, 0.1f * d, jSpd, dt, cfg)
                    assertExactOneToOne(s, 0.5f * d, 0.1f * d, jitterStep, "jitter $label dt=$dt f=$f")
                }
                val resumeStep = s.step(pos, fastDx, 0f, 600f, dt, cfg)
                assertExactOneToOne(s, fastDx, 0f, resumeStep, "resume $label dt=$dt")
            }
        }

        // Pre-braked inside -> fast -> jitter, and 2.8x sensitivity (2x scale) stay exact 1:1.
        val pre = MutableSnapAssistState()
        prewarmBrakedInside(pre, icon, snap, d, dt60, cfgDef)
        assertExactOneToOne(pre, 10f * d, 0f, pre.step(inPos, 10f * d, 0f, 600f), "pre fast")
        assertExactOneToOne(pre, 0.5f * d, 0.1f * d, pre.step(inPos, 0.5f * d, 0.1f * d, 200f), "pre jitter")

        val hi = MutableSnapAssistState()
        hi.beginTouch()
        hi.step(inPos, 20f * d, 0f, 1200f, sens = 2.8f)
        val hiJitter = hi.step(inPos, 1f * d, 0.2f * d, 840f, sens = 2.8f)
        assertExactOneToOne(hi, 1f * d, 0.2f * d, hiJitter, "hiSens jitter")

        // Real slowdown (600 -> 200) inside and outside recovers right after hold frames at 30/60/120 Hz.
        for ((dt, hold) in listOf((1f / 30f) to 1, dt60 to 1, (1f / 120f) to 2)) {
            val slowDx = 200f * d * dt
            val sIn = MutableSnapAssistState()
            sIn.beginTouch()
            sIn.step(inPos, 600f * d * dt, 0f, 600f, dt)
            val sOut = MutableSnapAssistState()
            sOut.beginTouch()
            sOut.step(outPos, 600f * d * dt, 0f, 600f, dt)
            repeat(hold) { f ->
                assertExactOneToOne(sIn, slowDx, 0f, sIn.step(inPos, slowDx, 0f, 200f, dt), "in hold dt=$dt f=$f")
                assertExactOneToOne(sOut, slowDx, 0f, sOut.step(outPos, slowDx, 0f, 200f, dt), "out hold dt=$dt f=$f")
            }
            val (_, recSy) = sIn.step(inPos, slowDx, 0f, 200f, dt)
            assertEquals(icon, sIn.highlightedTarget?.rect)
            assertTrue(
                "in confirm dt=$dt gain=${sIn.currentGain}",
                sIn.currentGain < 0.95f && sIn.lastApproachSteerPx > 0f && recSy > 0f,
            )
            repeat(4) {
                sIn.step(inPos, slowDx, 0f, 200f, dt)
            }
            assertTrue("in converge dt=$dt gain=${sIn.currentGain}", sIn.currentGain < 0.68f)

            val (outSx, outSy) = sOut.step(outPos, slowDx, 0f, 200f, dt)
            assertEquals(icon, sOut.highlightedTarget?.rect)
            assertEquals(0f, outSy, 0f)
            assertTrue("out confirm dt=$dt sx=$outSx", sOut.lastApproachSteerPx > 0f && outSx > slowDx)
        }

        // Variable interval (33ms -> 4ms): first slow frame stays 1:1; second uses cumulative 37ms to recover.
        val vrr = MutableSnapAssistState()
        vrr.beginTouch()
        vrr.step(inPos, 600f * d * dt60, 0f, 600f, dt60)
        val firstSlowDx = 60f * d * 0.033f
        val firstSlow = vrr.step(inPos, firstSlowDx, 0f, 60f, 0.033f)
        assertExactOneToOne(vrr, firstSlowDx, 0f, firstSlow, "vrr 33ms hold")
        val secondSlowDx = 60f * d * 0.004f
        val (_, vrrSy) = vrr.step(inPos, secondSlowDx, 0f, 60f, 0.004f)
        assertEquals(icon, vrr.highlightedTarget?.rect)
        assertTrue(
            "vrr 33ms->4ms confirm gain=${vrr.currentGain} steer=${vrr.lastApproachSteerPx} sy=$vrrSy",
            vrr.currentGain < 1f && vrr.lastApproachSteerPx > 0f && vrrSy > 0f,
        )
    }

    @Test
    fun fastSweepLaggingEmaHighSpeedTrackingMidSpeedsJitterAndResetsWork() {
        val d = 2f
        val dt = 1f / 60f
        val icon = dpRect(100, 120, 48, 48, d)
        val snap = buildSnapTargetSnapshot(listOf(icon), d, (412 * d).toInt(), (915 * d).toInt())
        val cfgDef = AssistSnapConfig.DEFAULT
        val cfgMax = AssistSnapConfig.fromSettings(100, 80, 24)
        val inX = icon.left + 6f * d
        val inY = icon.top + 6f * d

        fun MutableSnapAssistState.step(
            dx: Float,
            dy: Float,
            spd: Float,
            targetSnap: SnapTargetSnapshot = snap,
            dragging: Boolean = false,
            cfg: AssistSnapConfig = cfgDef,
        ) = adjustStep(inX, inY, dx, dy, spd, 1f, dt, d, targetSnap, dragging, cfg)

        // 1. Sustained slow motion (1dp = 60 dp/s) with lagging upstream EMA (420->400->390->350->300):
        //    must stay continuously assisted with monotonic gain and no rebound at 390.
        val lag = MutableSnapAssistState()
        lag.beginTouch()
        lag.step(10f * d, 0f, 600f)
        assertExactOneToOne(lag, 1f * d, 0f, lag.step(1f * d, 0f, 420f), "lag f1")
        var prevGain = 1f
        for (ema in listOf(400f, 390f, 350f, 300f)) {
            val (_, sy) = lag.step(1f * d, 0f, ema)
            assertEquals("lag ema=$ema hl", icon, lag.highlightedTarget?.rect)
            assertTrue(
                "lag ema=$ema g=${lag.currentGain} prev=$prevGain",
                lag.currentGain < prevGain && lag.lastApproachSteerPx > 0f && sy > 0f,
            )
            prevGain = lag.currentGain
        }

        // 2. Sustained high speed (1200 -> 600 x8) tracks down via EMA instead of freezing at peak 1200.
        val base = MutableSnapAssistState()
        base.beginTouch()
        base.step(10f * d, 0f, 600f)
        val high = MutableSnapAssistState()
        high.beginTouch()
        high.step(20f * d, 0f, 1200f)
        repeat(8) {
            assertExactOneToOne(high, 10f * d, 0f, high.step(10f * d, 0f, 600f), "high cruise")
        }
        repeat(2) {
            base.step(200f * d * dt, 0f, 200f)
            high.step(200f * d * dt, 0f, 200f)
        }
        assertEquals("high cruise must match 600->200 recovery", base.currentGain, high.currentGain, 0.02f)

        // 3. Sustained mid-speeds never get stuck (DEFAULT 380 / max 420 unlock brake+steer; DEFAULT 450 unlocks hl at 1:1).
        for ((cfg, spd, maxG) in listOf(Triple(cfgDef, 380f, 0.9999f), Triple(cfgMax, 420f, 0.99f))) {
            val mid = MutableSnapAssistState()
            mid.beginTouch()
            mid.step(10f * d, 0f, 600f, cfg = cfg)
            repeat(6) {
                mid.step(spd * d * dt, 0f, spd, cfg = cfg)
            }
            assertEquals(icon, mid.highlightedTarget?.rect)
            assertTrue(
                "mid $spd g=${mid.currentGain}",
                mid.currentGain < maxG && mid.lastApproachSteerPx > 0f,
            )
        }
        val midHl = MutableSnapAssistState()
        midHl.beginTouch()
        midHl.step(10f * d, 0f, 600f)
        repeat(2) {
            val (sx, sy) = midHl.step(450f * d * dt, 0f, 450f)
            assertEquals(450f * d * dt, sx, 0f)
            assertEquals(0f, sy, 0f)
            assertEquals(1f, midHl.currentGain, 0f)
            assertEquals(0f, midHl.lastApproachSteerPx, 0f)
        }
        assertEquals(icon, midHl.highlightedTarget?.rect)

        // 4. Alternating jitter, re-acceleration (8dp, 650), and exact highlightHideSpeed boundary (== vs >).
        val rep = MutableSnapAssistState()
        rep.beginTouch()
        val repSeq = listOf(
            Triple(10f * d, 0f, 600f),
            Triple(0.5f * d, 0.1f * d, 420f),
            Triple(10f * d, 0f, 600f),
            Triple(0.5f * d, 0.1f * d, 200f),
            Triple(550f * d * dt, 0f, 550f),
            Triple(0.5f * d, 0.1f * d, 200f),
            Triple(8f * d, 0f, 650f),
            Triple(0.5f * d, 0.1f * d, 200f),
        )
        for ((dx, dy, spd) in repSeq) {
            assertExactOneToOne(rep, dx, dy, rep.step(dx, dy, spd), "rep spd=$spd")
        }
        val (_, repSy) = rep.step(0.5f * d, 0.1f * d, 200f)
        assertEquals(icon, rep.highlightedTarget?.rect)
        assertTrue(repSy > 0.1f * d && rep.currentGain < 1f)

        val hl = cfgDef.highlightHideSpeedDpPerSec
        val atHl = MutableSnapAssistState()
        atHl.beginTouch()
        atHl.step(hl * d * dt, 0f, hl)
        atHl.step(0.5f * d, 0.1f * d, 25f)
        assertEquals(icon, atHl.highlightedTarget?.rect)
        assertTrue(atHl.currentGain < 1f && atHl.lastApproachSteerPx > 0f)

        val overHl = MutableSnapAssistState()
        overHl.beginTouch()
        overHl.step((hl + 1f) * d * dt, 0f, hl + 1f)
        assertExactOneToOne(overHl, 0.5f * d, 0.1f * d, overHl.step(0.5f * d, 0.1f * d, 25f), "over hl")

        // 5. Empty snapshot preserves fast speed & pending decel; fast EMPTY resets timer; beginTouch/reset/drag clear.
        val eKeep = MutableSnapAssistState()
        eKeep.beginTouch()
        eKeep.step(10f * d, 0f, 600f)
        eKeep.step(10f * d, 0f, 600f, SnapTargetSnapshot.EMPTY)
        assertExactOneToOne(eKeep, 0.5f * d, 0.1f * d, eKeep.step(0.5f * d, 0.1f * d, 200f), "empty keep")

        val eAccum = MutableSnapAssistState()
        eAccum.beginTouch()
        eAccum.step(10f * d, 0f, 600f)
        eAccum.step(0.5f * d, 0.1f * d, 200f, SnapTargetSnapshot.EMPTY)
        eAccum.step(0.5f * d, 0.1f * d, 200f)
        assertEquals(icon, eAccum.highlightedTarget?.rect)
        assertTrue(eAccum.currentGain < 1f && eAccum.lastApproachSteerPx > 0f)

        val eReset = MutableSnapAssistState()
        eReset.beginTouch()
        eReset.step(10f * d, 0f, 600f)
        eReset.step(0.5f * d, 0.1f * d, 200f)
        eReset.step(10f * d, 0f, 600f, SnapTargetSnapshot.EMPTY)
        assertExactOneToOne(eReset, 0.5f * d, 0.1f * d, eReset.step(0.5f * d, 0.1f * d, 200f), "empty fast reset")

        val clearActions = listOf<(MutableSnapAssistState) -> Unit>(
            { it.beginTouch() },
            { it.reset() },
            { it.step(0.5f * d, 0.1f * d, 200f, dragging = true) },
        )
        for (clear in clearActions) {
            val s = MutableSnapAssistState()
            s.beginTouch()
            s.step(10f * d, 0f, 600f)
            s.step(0.5f * d, 0.1f * d, 200f)
            clear(s)
            s.step(0.5f * d, 0.1f * d, 25f)
            assertEquals(icon, s.highlightedTarget?.rect)
            assertTrue(s.currentGain < 1f && s.lastApproachSteerPx > 0f)
        }
    }

    private class CountingSnapRectList(
        private val delegate: List<SnapRect>,
    ) : AbstractList<SnapRect>() {
        var elementReads: Long = 0L
            private set

        override val size: Int
            get() = delegate.size

        override fun get(index: Int): SnapRect {
            elementReads++
            return delegate[index]
        }

        fun resetReads() {
            elementReads = 0L
        }
    }

    @Test
    fun resolveSnapAimIntoDerivedRadiusAndSeamMatchStandaloneHelpersAcrossGeometries() {
        val d = 2f
        val cfg = AssistSnapConfig.DEFAULT
        val metrics = SnapAimMetrics()

        fun assertEquivalent(
            label: String,
            snapshot: SnapTargetSnapshot,
            points: List<Pair<Float, Float>>,
            previousCandidates: List<SnapTarget?>,
        ) {
            for (prev in previousCandidates) {
                for ((x, y) in points) {
                    val expectedAim = resolveSnapAim(
                        x = x,
                        y = y,
                        density = d,
                        snapshot = snapshot,
                        allowEdgeCapture = true,
                        previous = prev,
                        config = cfg,
                    )
                    resolveSnapAimInto(
                        x = x,
                        y = y,
                        density = d,
                        snapshot = snapshot,
                        allowEdgeCapture = true,
                        previous = prev,
                        config = cfg,
                        out = metrics,
                    )
                    assertEquals("$label target mismatch at ($x,$y)", expectedAim.target, metrics.target)
                    assertEquals("$label inside mismatch at ($x,$y)", expectedAim.inside, metrics.inside)
                    val target = metrics.target
                    if (target != null && !metrics.inside) {
                        val expectedDist = target.rect.distanceTo(x, y)
                        val expectedRadius = computeDirectionalOuterRadiusPx(
                            target = target,
                            x = x,
                            y = y,
                            maxRadiusDp = cfg.maxOuterRadiusDp,
                            gapRadiusRatio = cfg.gapRadiusRatio,
                            density = d,
                            allClickables = snapshot.allClickables,
                        )
                        val expectedSeam = computeDirectionalSeamWidthDp(
                            target = target,
                            x = x,
                            y = y,
                            density = d,
                            allClickables = snapshot.allClickables,
                        )
                        val derivedSeam = deriveDirectionalSeamWidthDp(
                            dTargetPx = metrics.targetDistancePx,
                            minOtherPx = metrics.nearestSiblingDistancePx,
                            safeDensity = d,
                        )
                        assertEquals("$label dist mismatch at ($x,$y)", expectedDist, metrics.targetDistancePx, 0f)
                        assertEquals("$label radius mismatch at ($x,$y)", expectedRadius, metrics.outerRadiusPx, 0f)
                        assertEquals("$label seam mismatch at ($x,$y)", expectedSeam, derivedSeam, 0f)
                    }
                }
            }
        }

        // 1. Empty neighbors (solo target): all 8 cardinal + diagonal directions must yield infinite seam.
        val solo = dpRect(120, 120, 32, 32, d)
        val soloSnap = buildSnapTargetSnapshot(listOf(solo), d)
        val soloTarget = soloSnap.smallTargets.single()
        val soloPoints = listOf(
            solo.left - 6f * d to solo.centerY,
            solo.right + 6f * d to solo.centerY,
            solo.centerX to solo.top - 6f * d,
            solo.centerX to solo.bottom + 6f * d,
            solo.left - 5f * d to solo.top - 5f * d,
            solo.right + 5f * d to solo.top - 5f * d,
            solo.left - 5f * d to solo.bottom + 5f * d,
            solo.right + 5f * d to solo.bottom + 5f * d,
        )
        assertEquivalent("solo", soloSnap, soloPoints, listOf(null, soloTarget))
        resolveSnapAimInto(solo.left - 6f * d, solo.centerY, d, soloSnap, allowEdgeCapture = true, config = cfg, out = metrics)
        assertEquals(Float.POSITIVE_INFINITY, metrics.nearestSiblingDistancePx, 0f)
        assertEquals(
            Float.POSITIVE_INFINITY,
            deriveDirectionalSeamWidthDp(metrics.targetDistancePx, metrics.nearestSiblingDistancePx, d),
            0f,
        )

        // 2. Nested ancestor & descendant clickables (must be ignored by both radius and seam).
        val nestedTargetRect = dpRect(100, 100, 36, 36, d)
        val nestedWrapper = dpRect(99, 99, 38, 38, d) // ancestor within contain tolerance
        val nestedChild = dpRect(108, 108, 16, 16, d) // descendant inside target
        val farSibling = dpRect(156, 100, 36, 36, d) // competing non-ancestor 20dp to the right
        val nestedBuilt = buildSnapTargetSnapshot(listOf(nestedTargetRect, farSibling), d)
        val nestedSnap = SnapTargetSnapshot(
            smallTargets = nestedBuilt.smallTargets,
            allClickables = listOf(nestedWrapper, nestedTargetRect, nestedChild, farSibling),
        )
        val nestedPoints = listOf(
            nestedWrapper.left - 5f * d to nestedTargetRect.centerY,
            nestedWrapper.right + 5f * d to nestedTargetRect.centerY,
            nestedTargetRect.centerX to nestedWrapper.top - 5f * d,
            nestedTargetRect.centerX to nestedWrapper.bottom + 5f * d,
            nestedWrapper.right + 4f * d to nestedWrapper.top - 4f * d,
        )
        assertEquivalent("nested", nestedSnap, nestedPoints, listOf(null, nestedSnap.smallTargets[0], nestedSnap.smallTargets[1]))

        // 3. Touching / abutting siblings (0px seam between tabs, open sides unobstructed).
        val tabA = dpRect(100, 200, 48, 36, d)
        val tabB = dpRect(148, 200, 48, 36, d)
        val tabC = dpRect(196, 200, 48, 36, d)
        val tabSnap = buildSnapTargetSnapshot(listOf(tabA, tabB, tabC), d)
        val tabPoints = listOf(
            tabA.left - 6f * d to tabA.centerY, // open left side
            tabA.centerX to tabA.top - 6f * d, // open top of tabA
            tabA.right - 3f * d to tabA.top - 4f * d, // tight seam side above tabA/tabB border
            tabA.right.toFloat() to tabA.top - 4f * d, // directly above seam
            tabB.centerX to tabB.bottom + 6f * d, // bottom of middle tab
            tabC.right + 6f * d to tabC.centerY, // open right side
            tabC.right + 4f * d to tabC.bottom + 4f * d, // diagonal outer corner
        )
        assertEquivalent("touching", tabSnap, tabPoints, listOf(null, tabSnap.smallTargets[0], tabSnap.smallTargets[1]))

        // 4. Multi-directional 2x2 grid with asymmetric gaps and multiple offset radii.
        val g00 = dpRect(100, 100, 32, 32, d)
        val g10 = dpRect(142, 100, 32, 32, d) // 10dp horizontal gap
        val g01 = dpRect(100, 148, 32, 32, d) // 16dp vertical gap
        val g11 = dpRect(142, 148, 32, 32, d)
        val gridSnap = buildSnapTargetSnapshot(listOf(g00, g10, g01, g11), d)
        val dirOffsets = listOf(
            -1f to 0f, 1f to 0f, 0f to -1f, 0f to 1f,
            -0.7f to -0.7f, 0.7f to -0.7f, -0.7f to 0.7f, 0.7f to 0.7f,
        )
        val gridPoints = mutableListOf<Pair<Float, Float>>()
        for (distDp in listOf(2f, 5f, 9f, 11.5f)) {
            for ((ox, oy) in dirOffsets) {
                val px = when {
                    ox < 0f -> g00.left + ox * distDp * d
                    ox > 0f -> g00.right + ox * distDp * d
                    else -> g00.centerX
                }
                val py = when {
                    oy < 0f -> g00.top + oy * distDp * d
                    oy > 0f -> g00.bottom + oy * distDp * d
                    else -> g00.centerY
                }
                gridPoints.add(px to py)
            }
        }
        assertEquivalent("grid", gridSnap, gridPoints, listOf(null, gridSnap.smallTargets[0]))
    }

    @Test
    fun outerApproachReusesResolveSnapAimMetricsToReduceAllClickablesScansDeterministically() {
        val d = 2f
        val cfgNoHighlight = AssistSnapConfig.DEFAULT.copy(showHighlight = false)
        val cfgWithHighlight = AssistSnapConfig.DEFAULT.copy(showHighlight = true)

        for (n in listOf(50, 200, 500)) {
            // Grid of n non-overlapping 28dp targets spaced 60dp apart (32dp gap => K=1 nearby target).
            val cols = 25
            val rects = ArrayList<SnapRect>(n)
            for (i in 0 until n) {
                val col = i % cols
                val row = i / cols
                rects.add(dpRect(60 + col * 60, 60 + row * 60, 28, 28, d))
            }
            val base = buildSnapTargetSnapshot(rects, d)
            assertEquals(n, base.allClickables.size)
            assertEquals(n, base.smallTargets.size)

            val target0 = base.smallTargets.first { it.rect == rects[0] }
            val counting = CountingSnapRectList(base.allClickables)
            val snap = SnapTargetSnapshot(base.smallTargets, counting)

            val startX = target0.rect.left - 7f * d
            val startY = target0.rect.centerY
            val dx = 1.0f * d
            val dy = 0.25f * d

            // Baseline scan count for the pre-optimization outer approach path (without highlight):
            // resolveSnapAim + redundant computeDirectionalOuterRadiusPx + redundant computeDirectionalSeamWidthDp.
            counting.resetReads()
            val aimRef = resolveSnapAim(startX, startY, d, snap, allowEdgeCapture = true, config = cfgNoHighlight)
            assertEquals(target0.rect, aimRef.target?.rect)
            assertFalse(aimRef.inside)
            computeDirectionalOuterRadiusPx(
                target = aimRef.target!!,
                x = startX,
                y = startY,
                maxRadiusDp = cfgNoHighlight.maxOuterRadiusDp,
                gapRadiusRatio = cfgNoHighlight.gapRadiusRatio,
                density = d,
                allClickables = counting,
            )
            computeDirectionalSeamWidthDp(
                target = aimRef.target!!,
                x = startX,
                y = startY,
                density = d,
                allClickables = counting,
            )
            val baselineNoHighlightReads = counting.elementReads
            assertEquals(4L * n, baselineNoHighlightReads)

            // Optimized adjustStep (showHighlight = false): saves exact 2*n reads (50% reduction for K=1).
            val stateNoHl = MutableSnapAssistState()
            stateNoHl.beginTouch()
            counting.resetReads()
            val (stepXNoHl, stepYNoHl) = stateNoHl.adjustStep(
                x = startX,
                y = startY,
                dx = dx,
                dy = dy,
                cursorSpeedDpPerSec = 30f,
                ballisticsMultiplier = 1f,
                dtSec = 0.016f,
                density = d,
                snapshot = snap,
                dragging = false,
                config = cfgNoHighlight,
            )
            val optimizedNoHighlightReads = counting.elementReads
            assertTrue("Exterior approach must steer for n=$n", stateNoHl.lastApproachSteerPx > 0f)
            assertFalse("Post-step must remain in whitespace for n=$n", target0.rect.contains(startX + stepXNoHl, startY + stepYNoHl))
            assertEquals(2L * n, optimizedNoHighlightReads)
            assertEquals(2L * n, baselineNoHighlightReads - optimizedNoHighlightReads)

            // Optimized adjustStep (showHighlight = true): postAim scans at (x+stepX, y+stepY), still saves exact 2*n reads.
            val stateHl = MutableSnapAssistState()
            stateHl.beginTouch()
            counting.resetReads()
            val (stepXHl, stepYHl) = stateHl.adjustStep(
                x = startX,
                y = startY,
                dx = dx,
                dy = dy,
                cursorSpeedDpPerSec = 30f,
                ballisticsMultiplier = 1f,
                dtSec = 0.016f,
                density = d,
                snapshot = snap,
                dragging = false,
                config = cfgWithHighlight,
            )
            val optimizedWithHighlightReads = counting.elementReads
            assertEquals(stepXNoHl, stepXHl, 0f)
            assertEquals(stepYNoHl, stepYHl, 0f)
            assertEquals(target0.rect, stateHl.highlightedTarget?.rect)
            assertEquals(4L * n, optimizedWithHighlightReads)
            val baselineWithHighlightReads = baselineNoHighlightReads + 2L * n
            assertEquals(2L * n, baselineWithHighlightReads - optimizedWithHighlightReads)

            // Multi-candidate vicinity (K=2 targets within maxOuterRadiusDp): still saves exact 2*n reads.
            val denseRects = ArrayList<SnapRect>(n)
            denseRects.add(dpRect(60, 60, 28, 28, d))
            denseRects.add(dpRect(60 + 28 + 18, 60, 28, 28, d)) // 18dp gap from target 0
            for (i in 2 until n) {
                val col = i % cols
                val row = 1 + i / cols
                denseRects.add(dpRect(60 + col * 60, 60 + row * 60, 28, 28, d))
            }
            val denseBase = buildSnapTargetSnapshot(denseRects, d)
            assertEquals(n, denseBase.allClickables.size)
            val denseCounting = CountingSnapRectList(denseBase.allClickables)
            val denseSnap = SnapTargetSnapshot(denseBase.smallTargets, denseCounting)
            val probeX = denseRects[0].right + 7f * d // 7dp from #0, 11dp from #1 -> K=2 within 12dp
            val probeY = denseRects[0].centerY

            val denseState = MutableSnapAssistState()
            denseState.beginTouch()
            denseCounting.resetReads()
            denseState.adjustStep(
                x = probeX,
                y = probeY,
                dx = -1.0f * d,
                dy = 0.2f * d,
                cursorSpeedDpPerSec = 30f,
                ballisticsMultiplier = 1f,
                dtSec = 0.016f,
                density = d,
                snapshot = denseSnap,
                dragging = false,
                config = cfgNoHighlight,
            )
            assertTrue("Dense exterior approach must steer for n=$n", denseState.lastApproachSteerPx > 0f)
            assertEquals(3L * n, denseCounting.elementReads) // vs 5*n before optimization (2*n saved)
        }
    }
}
