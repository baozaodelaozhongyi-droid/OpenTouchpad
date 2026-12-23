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
    fun snapStrengthConfigClampsAndScalesMonotonicallyFromZeroToHundred() {
        val zero = AssistSnapConfig.fromStrength(-15)
        val low = AssistSnapConfig.fromStrength(30)
        val def = AssistSnapConfig.DEFAULT
        val max = AssistSnapConfig.fromStrength(150)

        assertEquals(0, zero.strengthPercent)
        assertEquals(60, def.strengthPercent)
        assertEquals(100, max.strengthPercent)

        assertTrue(zero.showHighlight)
        assertTrue(zero.clickEdgeSnap)
        assertEquals(0f, zero.maxInsideBrake, 0f)
        assertEquals(0f, zero.maxApproachSteer, 0f)

        assertTrue(zero.maxInsideBrake < low.maxInsideBrake)
        assertTrue(low.maxInsideBrake < def.maxInsideBrake)
        assertTrue(def.maxInsideBrake < max.maxInsideBrake)

        assertTrue(zero.maxApproachSteer < low.maxApproachSteer)
        assertTrue(low.maxApproachSteer < def.maxApproachSteer)
        assertTrue(def.maxApproachSteer < max.maxApproachSteer)

        assertTrue(zero.maxOuterRadiusDp < def.maxOuterRadiusDp)
        assertTrue(def.maxOuterRadiusDp < max.maxOuterRadiusDp)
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
    fun buildSnapshotFiltersBackdropsPanelsContainersDuplicatesAndComputesConfigRadii() {
        val d = 2f
        val screenW = 800
        val screenH = 1600
        val panel = dpRect(60, 620, 280, 160, d)
        val cfgDef = AssistSnapConfig.DEFAULT
        val cfgMax = AssistSnapConfig.fromStrength(100)

        val raw = listOf(
            SnapRect(0, 0, 800, 1500),         // backdrop >= 70% area
            dpRect(10, 10, 2, 2, d),           // tiny < 4dp
            dpRect(100, 650, 36, 36, d),       // occluded by touchpad panel
            dpRect(40, 60, 36, 36, d),         // leafA
            dpRect(41, 60, 36, 36, d),         // duplicate of leafA
            dpRect(36, 56, 44, 44, d),         // tight wrapper around leafA (>= 45% child coverage -> pruned)
            dpRect(10, 180, 350, 480, d),      // giant half-screen container (>= 48% screen -> excluded from highlight, kept in allClickables)
            dpRect(366, 206, 30, 30, d),       // iconX 6dp from giant container
        )

        val snap = buildSnapTargetSnapshot(raw, d, screenW, screenH, panel)
        assertEquals(2, snap.smallTargets.size)
        val leafA = snap.smallTargets.first { it.rect == dpRect(40, 60, 36, 36, d) }
        val iconX = snap.smallTargets.first { it.rect == dpRect(366, 206, 30, 30, d) }
        assertTrue(snap.allClickables.any { it == dpRect(10, 180, 350, 480, d) })
        assertEquals(6f * d * cfgDef.gapRadiusRatio, iconX.outerRadiusPx(cfgDef, d), 0.25f)
        assertEquals(6f * d * cfgMax.gapRadiusRatio, iconX.outerRadiusPx(cfgMax, d), 0.25f)
        assertEquals(cfgDef.maxOuterRadiusDp * d, leafA.outerRadiusPx(cfgDef, d), 0.25f)
        assertEquals(cfgMax.maxOuterRadiusDp * d, leafA.outerRadiusPx(cfgMax, d), 0.25f)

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
        val screenW = 820 // 410dp phone width
        val screenH = 1800

        // Node interactivity classifier
        assertTrue(isSnapInteractiveNode(true, false, false, false, false, false, false, true, "android.widget.Button", false))
        assertTrue(isSnapInteractiveNode(false, true, false, false, false, false, false, false, "android.view.View", false))
        assertTrue(isSnapInteractiveNode(false, false, true, false, false, false, false, true, "android.widget.CheckBox", false))
        assertTrue(isSnapInteractiveNode(false, false, false, false, false, false, true, true, "android.view.View", true))
        assertFalse("IME container with children must not match", isSnapInteractiveNode(false, false, false, false, false, false, true, false, "android.widget.FrameLayout", true))
        assertTrue("ColorOS FolderIcon must match", isSnapInteractiveNode(false, false, false, false, false, false, false, false, "com.android.launcher3.folder.OplusFolderIcon", false))
        assertTrue("Launcher focusable labeled square large folder must match", isSnapInteractiveNode(false, false, false, false, false, false, true, false, "android.widget.FrameLayout", false, isFocusable = true, inLauncherWindow = true))
        assertFalse("Non-launcher focusable container must not match", isSnapInteractiveNode(false, false, false, false, false, false, true, false, "android.widget.FrameLayout", false, isFocusable = true, inLauncherWindow = false))
        assertTrue("Non-text long-clickable tile must match", isSnapInteractiveNode(false, false, false, true, false, false, false, false, "android.widget.FrameLayout", false))
        assertFalse("Selectable TextView must NOT match", isSnapInteractiveNode(false, false, false, true, false, false, true, true, "android.widget.TextView", false))
        assertFalse("Editable EditText must NOT match", isSnapInteractiveNode(false, false, false, true, true, false, true, true, "android.widget.EditText", false))
        assertFalse("Scrollable list must NOT match", isSnapInteractiveNode(false, false, false, true, false, true, false, false, "androidx.recyclerview.widget.RecyclerView", false))
        assertTrue(isLauncherPackageName("com.android.launcher"))
        assertTrue(isLauncherPackageName("com.miui.home"))
        assertFalse(isLauncherPackageName("com.example.chat"))
        assertFalse(isLauncherPackageName(null))
        assertFalse(isFolderLikeClassName(null))
        assertFalse(isPlainTextClassName(null))

        // Real-world coverage:
        // KEEP: 2x1 wide icon, 2x2 large square folder, popup row, full-width settings/list row,
        //       Play Store app row, YouTube CTA pill, Bilibili 2-col video card (with corner ⋮),
        //       and YouTube video card (with corner mute/CC).
        // PRUNE: Settings group wrapper covering >= 45% by child rows, and >= 48% half-screen backdrop.
        val wide2x1 = dpRect(10, 20, 176, 74, d)
        val squareFolder2x2 = dpRect(200, 20, 176, 176, d)
        val fullWidthListRow = dpRect(5, 205, 400, 54, d)
        val settingsRow2 = dpRect(5, 260, 400, 54, d)
        val settingsGroupWrapper = dpRect(2, 202, 406, 115, d) // tightly wraps both rows (~93% child area -> pruned)
        val biliCard = dpRect(6, 330, 195, 220, d)
        val biliMoreDot = dpRect(172, 520, 24, 24, d) // corner ⋮ inside Bilibili card (1.3% area)
        val ytVideoCard = dpRect(0, 565, 410, 230, d) // 25.6% screen area
        val ytMuteIcon = dpRect(362, 575, 38, 38, d)
        val halfScreenBackdrop = dpRect(0, 0, 410, 520, d) // 57% screen -> excluded
        val sizeSnap = buildSnapTargetSnapshot(
            listOf(
                wide2x1,
                squareFolder2x2,
                fullWidthListRow,
                settingsRow2,
                settingsGroupWrapper,
                biliCard,
                biliMoreDot,
                ytVideoCard,
                ytMuteIcon,
                halfScreenBackdrop,
            ),
            d,
            screenW,
            screenH,
        )
        val keptRects = sizeSnap.smallTargets.map { it.rect }.toSet()
        assertTrue("2x1 wide icon must highlight", wide2x1 in keptRects)
        assertTrue("2x2 large square folder must highlight", squareFolder2x2 in keptRects)
        assertTrue("Full-width list/settings row must highlight", fullWidthListRow in keptRects)
        assertFalse("Group wrapper tightly wrapping rows must be pruned", settingsGroupWrapper in keptRects)
        assertTrue("Bilibili video card must highlight despite corner ⋮", biliCard in keptRects)
        assertTrue("Bilibili corner ⋮ must keep leaf priority", biliMoreDot in keptRects)
        assertTrue("YouTube video card must highlight despite corner mute", ytVideoCard in keptRects)
        assertTrue("YouTube mute button must keep leaf priority", ytMuteIcon in keptRects)
        assertFalse("Half-screen backdrop must stay excluded", halfScreenBackdrop in keptRects)

        // Nested priority: hovering ⋮ picks ⋮, hovering Bilibili card body picks Bilibili card!
        assertEquals(biliMoreDot, resolveSnapAim(biliMoreDot.centerX, biliMoreDot.centerY, d, sizeSnap, false).target?.rect)
        assertEquals(biliCard, resolveSnapAim(biliCard.left + 40f * d, biliCard.top + 60f * d, d, sizeSnap, false).target?.rect)
        // Giant video cards get crisp hover highlight WITHOUT outer edge-yanking & with very gentle sizeFactor
        val ytTarget = sizeSnap.smallTargets.first { it.rect == ytVideoCard }
        assertFalse(ytTarget.edgeCaptureEligible)
        assertEquals(0f, ytTarget.outerRadiusPx(AssistSnapConfig.fromStrength(100), d), 0f)
        assertTrue(ytTarget.sizeFactor <= 0.20f)

        // Multi-window occlusion:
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
    fun denseGridShrinksOuterRadiusAndAttenuatesDecelerationAcrossSliderRange() {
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
        for (strength in listOf(0, 30, 60, 100)) {
            val cfg = AssistSnapConfig.fromStrength(strength)
            val r = centerTile.outerRadiusPx(cfg, d)
            assertTrue("Adjacent outer radii must never overlap at $strength% (r=$r)", r * 2f < 8f * d)
        }

        val touching = buildSnapTargetSnapshot(
            listOf(dpRect(20, 20, 36, 36, d), dpRect(56, 20, 36, 36, d)),
            d, 1000, 2000,
        )
        assertTrue(touching.smallTargets.all { it.outerRadiusPx(AssistSnapConfig.fromStrength(100), d) == 0f })
    }

    @Test
    fun fastSweepsPassThroughAtOneToOneAcrossFullSliderRange() {
        val d = 2f
        val target = dpRect(100, 100, 36, 36, d)
        val snapshot = buildSnapTargetSnapshot(listOf(target), d, 1000, 2000)

        for (strength in listOf(0, 30, 60, 100)) {
            val cfg = AssistSnapConfig.fromStrength(strength)
            val state = MutableSnapAssistState()
            val fastInside = state.adjustStep(
                x = target.centerX,
                y = target.centerY,
                dx = 4f,
                dy = 0f,
                cursorSpeedDpPerSec = 320f,
                ballisticsMultiplier = 1f,
                dtSec = 1f / 120f,
                density = d,
                snapshot = snapshot,
                dragging = false,
                config = cfg,
            )
            assertEquals("Fast sweep inside must pass 1:1 at $strength%", 4f, fastInside.first, 0.001f)
            assertEquals(0f, fastInside.second, 0.001f)
            assertNull("Fast sweep must suppress highlight at $strength%", state.highlightedTarget)
            assertEquals(0f, state.lastApproachSteerPx, 0.001f)

            val fastOutside = state.adjustStep(
                x = target.left - 5f * d,
                y = target.centerY,
                dx = 6f,
                dy = 0f,
                cursorSpeedDpPerSec = 250f,
                ballisticsMultiplier = 1f,
                dtSec = 0.016f,
                density = d,
                snapshot = snapshot,
                dragging = false,
                config = cfg,
            )
            assertEquals("Fast outside sweep must not steer at $strength%", 6f, fastOutside.first, 0.001f)
            assertEquals(0f, fastOutside.second, 0.001f)
            assertEquals(0f, state.lastApproachSteerPx, 0.001f)
        }
    }

    @Test
    fun sliderStrengthScalesDecelerationAndApproachSteerWithoutPullbackOrParallelDeflection() {
        val d = 2f
        val target = dpRect(100, 100, 36, 36, d)
        val snapshot = buildSnapTargetSnapshot(listOf(target), d, 1000, 2000)
        val cfg0 = AssistSnapConfig.fromStrength(0)
        val cfg30 = AssistSnapConfig.fromStrength(30)
        val cfg60 = AssistSnapConfig.fromStrength(60)
        val cfg100 = AssistSnapConfig.fromStrength(100)

        fun steadyInsideGain(cfg: AssistSnapConfig): Float {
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
                    config = cfg,
                )
                assertEquals(0f, step.second, 0.0001f)
            }
            return s.currentGain
        }
        val g0 = steadyInsideGain(cfg0)
        val g30 = steadyInsideGain(cfg30)
        val g60 = steadyInsideGain(cfg60)
        val g100 = steadyInsideGain(cfg100)
        assertEquals(1f, g0, 0.001f)
        assertTrue("Expected gain ordering 0% ($g0) > 30% ($g30) > 60% ($g60) > 100% ($g100)", g0 > g30 && g30 > g60 && g60 > g100)
        assertTrue(g60 in 0.56f..0.60f)
        assertTrue(g100 in 0.28f..0.33f)

        fun approachOnce(cfg: AssistSnapConfig): Triple<Pair<Float, Float>, Float, SnapTarget?> {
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
                config = cfg,
            )
            return Triple(step, s.lastApproachSteerPx, s.highlightedTarget)
        }
        val (step0, steer0, hl0) = approachOnce(cfg0)
        val (step30, steer30, _) = approachOnce(cfg30)
        val (step60, steer60, hl60) = approachOnce(cfg60)
        val (step100, steer100, hl100) = approachOnce(cfg100)

        assertEquals(2f, step0.first, 0.0001f)
        assertEquals(0f, steer0, 0.0001f)
        assertEquals(target, hl0?.rect)
        assertTrue("30% steer ($steer30) > 0", steer30 > 0f)
        assertTrue("60% steer ($steer60) > 30% ($steer30)", steer60 > steer30)
        assertTrue("100% steer ($steer100) > 60% ($steer60)", steer100 > steer60)
        assertTrue(step100.first > step60.first && step60.first > step30.first)
        assertEquals(target, hl60?.rect)
        assertEquals(target, hl100?.rect)

        // Moving AWAY or PARALLEL never pulls back even at 100% strength!
        for (cfg in listOf(cfg0, cfg60, cfg100)) {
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
                config = cfg,
            )
            assertEquals("Zero pullback on exit at ${cfg.strengthPercent}%", 2f, leave.first, 0.0001f)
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
                config = cfg,
            )
            assertEquals("Zero parallel deflection at ${cfg.strengthPercent}%", 2f, parallel.first, 0.0001f)
            assertEquals(0f, parallel.second, 0.0001f)
            assertEquals(0f, s.lastApproachSteerPx, 0.0001f)
        }
    }

    @Test
    fun exitReleaseNonStackingClickRescueAndLargeCardAntiHijackHoldEvenAtMaxStrength() {
        val d = 2f
        val largeSheet = dpRect(10, 100, 380, 650, d) // 49.4% of 500x1000dp screen -> in allClickables only
        val clearIcon = dpRect(396, 105, 34, 34, d) // 6dp right of largeSheet
        val isolatedPlus = dpRect(450, 790, 34, 34, d) // > 60dp clear of both largeSheet and clearIcon
        val snapshot = buildSnapTargetSnapshot(listOf(largeSheet, clearIcon, isolatedPlus), d, 1000, 2000)
        val cfg0 = AssistSnapConfig.fromStrength(0)
        val cfg60 = AssistSnapConfig.fromStrength(60)
        val cfg100 = AssistSnapConfig.fromStrength(100)

        // Even at 100% strength (70% brake), outward exit near rim releases to > 90% speed!
        val exitState = MutableSnapAssistState()
        repeat(8) {
            exitState.adjustStep(isolatedPlus.centerX, isolatedPlus.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfg100)
        }
        var exitDx = 0f
        repeat(8) {
            exitDx = exitState.adjustStep(isolatedPlus.right - 3f, isolatedPlus.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfg100).first
        }
        assertTrue("Exit intent near rim must release 100% braking (got ${exitDx / 2f}x)", exitDx / 2f > 0.88f)

        // Non-stacking with slow pointer ballistics (0.28x stays 1.0x extra; 0.85x floors at config target).
        val lowState = MutableSnapAssistState()
        repeat(8) {
            val step = lowState.adjustStep(isolatedPlus.centerX, isolatedPlus.centerY, 2f, 0f, 20f, 0.28f, 0.016f, d, snapshot, false, cfg100)
            assertEquals(2f, step.first, 0.001f)
        }
        val midState = MutableSnapAssistState()
        repeat(20) {
            midState.adjustStep(isolatedPlus.centerX, isolatedPlus.centerY, 2f, 0f, 20f, 0.85f, 0.016f, d, snapshot, false, cfg60)
        }
        assertTrue(0.85f * midState.currentGain in 0.56f..0.60f)

        // Click rescue scales smoothly with slider radius (0%: 6dp, 60%: 12dp, 100%: 16dp)
        val clickState = MutableSnapAssistState()
        val miss5dpX = isolatedPlus.left - 5f * d
        val miss9dpX = isolatedPlus.left - 9f * d
        val miss14dpX = isolatedPlus.left - 14f * d
        val y = isolatedPlus.centerY

        assertTrue(clickState.resolveClickPoint(miss5dpX, y, d, snapshot, cfg0).wasEdgeSnapped)
        assertFalse(clickState.resolveClickPoint(miss9dpX, y, d, snapshot, cfg0).wasEdgeSnapped)
        assertTrue(clickState.resolveClickPoint(miss9dpX, y, d, snapshot, cfg60).wasEdgeSnapped)
        assertFalse(clickState.resolveClickPoint(miss14dpX, y, d, snapshot, cfg60).wasEdgeSnapped)
        val strong14 = clickState.resolveClickPoint(miss14dpX, y, d, snapshot, cfg100)
        assertTrue(strong14.wasEdgeSnapped)
        assertTrue(isolatedPlus.contains(strong14.x, strong14.y))

        val direct = clickState.resolveClickPoint(isolatedPlus.left + 6f, isolatedPlus.top + 8f, d, snapshot, cfg100)
        assertFalse(direct.wasEdgeSnapped)
        assertEquals(isolatedPlus, direct.snappedTarget?.rect)

        // Inside large sheet near `X` MUST NOT hijack highlight, steer, or click even at 100%!
        val inCardX = largeSheet.right - 2f * d
        for (cfg in listOf(cfg0, cfg60, cfg100)) {
            val s = MutableSnapAssistState()
            val step = s.adjustStep(inCardX, clearIcon.centerY, 2f, 0f, 25f, 1f, 0.016f, d, snapshot, false, cfg)
            assertEquals(2f, step.first, 0.0001f)
            assertEquals(0f, s.lastApproachSteerPx, 0.0001f)
            assertNull(s.highlightedTarget)
            val click = s.resolveClickPoint(inCardX, clearIcon.centerY, d, snapshot, cfg)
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
        val cfgDef = AssistSnapConfig.DEFAULT
        val cfgNoHl = AssistSnapConfig.fromStrength(60, showHighlight = false)
        val cfgMax = AssistSnapConfig.fromStrength(100)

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
}
