package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadialMenuMathTest {
    @Test
    fun ballRadialInteractionModeRoundTripsAndFallsBackToHybrid() {
        for (mode in BallRadialInteractionMode.entries) {
            assertEquals(mode, BallRadialInteractionMode.fromId(mode.id))
        }
        assertEquals(BallRadialInteractionMode.HYBRID, BallRadialInteractionMode.fromId(null))
        assertEquals(BallRadialInteractionMode.HYBRID, BallRadialInteractionMode.fromId("unknown_mode"))
        assertTrue(PadAction.QUICK_TOOLS in PadAction.BALL_ACTIONS)
        assertFalse(PadAction.QUICK_TOOLS in PadAction.RADIAL_SLOT_ACTIONS)
    }

    @Test
    fun ballRadialRepeatableActionsMatchExpectedSet() {
        val repeatable = listOf(
            PadAction.VOLUME_UP,
            PadAction.VOLUME_DOWN,
            PadAction.VOLUME_MUTE,
            PadAction.MEDIA_PREVIOUS,
            PadAction.MEDIA_PLAY_PAUSE,
            PadAction.MEDIA_NEXT,
            PadAction.PAGE_UP,
            PadAction.PAGE_DOWN,
            PadAction.PAGE_LEFT,
            PadAction.PAGE_RIGHT,
            PadAction.ROTATE_CLOCKWISE,
        )
        for (act in repeatable) {
            assertTrue("Expected $act to be repeatable", isBallRadialRepeatableAction(act))
        }
        val oneShot = listOf(
            PadAction.SCREENSHOT,
            PadAction.LOCK_SCREEN,
            PadAction.FLASHLIGHT,
            PadAction.HOME,
            PadAction.QUICK_TOOLS,
            PadAction.MINIMIZE,
            PadAction.NONE,
        )
        for (act in oneShot) {
            assertFalse("Expected $act NOT to be repeatable", isBallRadialRepeatableAction(act))
        }
    }

    private fun assertRadialLayoutSafeAndNonOverlapping(
        label: String,
        layout: RadialMenuLayout,
        expectedCount: Int,
        buttonSizePx: Float,
        minGapPx: Float,
        screenW: Int,
        screenH: Int,
        edgeMarginPx: Float,
        topSafeMarginPx: Float,
        bottomSafeMarginPx: Float,
        minPairDistFactor: Float = 1f,
    ) {
        assertEquals("$label item count", expectedCount, layout.items.size)
        val halfBtn = buttonSizePx * 0.5f
        val minX = edgeMarginPx + halfBtn
        val maxX = screenW - edgeMarginPx - halfBtn
        val minY = topSafeMarginPx + halfBtn
        val maxY = screenH - bottomSafeMarginPx - halfBtn

        for ((idx, item) in layout.items.withIndex()) {
            assertEquals("$label item index", idx, item.index)
            assertTrue(
                "$label item[$idx].centerX=${item.centerX} out of [$minX, $maxX]",
                item.centerX in (minX - 0.5f)..(maxX + 0.5f),
            )
            assertTrue(
                "$label item[$idx].centerY=${item.centerY} out of [$minY, $maxY]",
                item.centerY in (minY - 0.5f)..(maxY + 0.5f),
            )
            assertTrue(
                "$label item[$idx].angleDeg=${item.angleDeg} out of (-180, 180]",
                item.angleDeg > -180f && item.angleDeg <= 180f,
            )
        }

        val requiredDist = buttonSizePx + minGapPx * minPairDistFactor - 1f
        for (i in layout.items.indices) {
            for (j in i + 1 until layout.items.size) {
                val a = layout.items[i]
                val b = layout.items[j]
                val dist = kotlin.math.hypot(a.centerX - b.centerX, a.centerY - b.centerY)
                assertTrue(
                    "$label overlap between item[$i] and item[$j]: dist=$dist < $requiredDist",
                    dist >= requiredDist,
                )
            }
        }
    }

    @Test
    fun computeRadialMenuLayoutCenterProducesFullCircleWithoutOverlap() {
        val screenW = 1080
        val screenH = 2400
        val btn = 138f // 46dp @ 3x
        val gap = 30f  // 10dp @ 3x
        val edge = 42f
        val topSafe = 126f
        val bottomSafe = 126f

        for (count in listOf(6, 8)) {
            val radius = if (count == 8) 216f else 288f // also tests 72dp tight radius auto-expansion for 8 items
            val layout = computeRadialMenuLayout(
                originX = 540f,
                originY = 1200f,
                itemCount = count,
                radiusPx = radius,
                buttonSizePx = btn,
                minGapPx = gap,
                screenW = screenW,
                screenH = screenH,
                edgeMarginPx = edge,
                topSafeMarginPx = topSafe,
                bottomSafeMarginPx = bottomSafe,
            )
            assertTrue("Center $count items should form full circle", layout.isFullCircle)
            assertEquals(360f, layout.spanDeg, 0.01f)
            assertTrue(layout.items.all { it.ringIndex == 0 })
            assertRadialLayoutSafeAndNonOverlapping(
                label = "center-$count",
                layout = layout,
                expectedCount = count,
                buttonSizePx = btn,
                minGapPx = gap,
                screenW = screenW,
                screenH = screenH,
                edgeMarginPx = edge,
                topSafeMarginPx = topSafe,
                bottomSafeMarginPx = bottomSafe,
            )
        }

        // Zero count returns empty layout safely
        val empty = computeRadialMenuLayout(540f, 1200f, 0, 288f, btn, gap, screenW, screenH, edge, topSafe, bottomSafe)
        assertTrue(empty.items.isEmpty())
        assertFalse(empty.isFullCircle)
    }

    @Test
    fun computeRadialMenuLayoutEdgesOpenInwardWithoutClippingOrOverlap() {
        val screenW = 1080
        val screenH = 2400
        val radius = 288f
        val btn = 138f
        val gap = 30f
        val edge = 42f
        val topSafe = 126f
        val bottomSafe = 126f

        // Right edge: opens leftward (centerX < originX)
        val rightEdge = computeRadialMenuLayout(1040f, 1200f, 6, radius, btn, gap, screenW, screenH, edge, topSafe, bottomSafe)
        assertFalse(rightEdge.isFullCircle)
        assertTrue("Right edge must open leftward", rightEdge.items.all { it.centerX < 1040f })
        assertRadialLayoutSafeAndNonOverlapping("right-edge", rightEdge, 6, btn, gap, screenW, screenH, edge, topSafe, bottomSafe)

        // Left edge: opens rightward (centerX > originX)
        val leftEdge = computeRadialMenuLayout(40f, 1200f, 6, radius, btn, gap, screenW, screenH, edge, topSafe, bottomSafe)
        assertFalse(leftEdge.isFullCircle)
        assertTrue("Left edge must open rightward", leftEdge.items.all { it.centerX > 40f })
        assertRadialLayoutSafeAndNonOverlapping("left-edge", leftEdge, 6, btn, gap, screenW, screenH, edge, topSafe, bottomSafe)

        // Top edge: opens downward (centerY > originY)
        val topEdge = computeRadialMenuLayout(540f, 80f, 6, radius, btn, gap, screenW, screenH, edge, topSafe, bottomSafe)
        assertFalse(topEdge.isFullCircle)
        assertTrue("Top edge must open downward", topEdge.items.all { it.centerY > 80f })
        assertRadialLayoutSafeAndNonOverlapping("top-edge", topEdge, 6, btn, gap, screenW, screenH, edge, topSafe, bottomSafe)

        // Bottom edge: opens upward (centerY < originY)
        val bottomEdge = computeRadialMenuLayout(540f, 2320f, 6, radius, btn, gap, screenW, screenH, edge, topSafe, bottomSafe)
        assertFalse(bottomEdge.isFullCircle)
        assertTrue("Bottom edge must open upward", bottomEdge.items.all { it.centerY < 2320f })
        assertRadialLayoutSafeAndNonOverlapping("bottom-edge", bottomEdge, 6, btn, gap, screenW, screenH, edge, topSafe, bottomSafe)
    }

    @Test
    fun computeRadialMenuLayoutAllFourCornersUseConcentricMultiRingWithoutOverlap() {
        val screenW = 1080
        val screenH = 2400
        val radius = 288f
        val btn = 138f
        val gap = 30f
        val edge = 42f
        val topSafe = 126f
        val bottomSafe = 126f

        val corners = listOf(
            "top-left" to (40f to 80f),
            "top-right" to (1040f to 80f),
            "bottom-left" to (40f to 2320f),
            "bottom-right" to (1040f to 2320f),
        )
        for ((name, coords) in corners) {
            val layout = computeRadialMenuLayout(
                originX = coords.first,
                originY = coords.second,
                itemCount = 8,
                radiusPx = radius,
                buttonSizePx = btn,
                minGapPx = gap,
                screenW = screenW,
                screenH = screenH,
                edgeMarginPx = edge,
                topSafeMarginPx = topSafe,
                bottomSafeMarginPx = bottomSafe,
            )
            assertFalse("$name corner must not be full circle", layout.isFullCircle)
            assertTrue("$name corner 8 items should use concentric ringIndex == 1", layout.items.any { it.ringIndex == 1 })
            assertRadialLayoutSafeAndNonOverlapping(
                label = name,
                layout = layout,
                expectedCount = 8,
                buttonSizePx = btn,
                minGapPx = gap,
                screenW = screenW,
                screenH = screenH,
                edgeMarginPx = edge,
                topSafeMarginPx = topSafe,
                bottomSafeMarginPx = bottomSafe,
                minPairDistFactor = 0.8f,
            )
        }
    }

    @Test
    fun hitTestRadialMenuItemHandlesDeadzoneDirectHitOutwardRayAndOutsideBounds() {
        val screenW = 1080
        val screenH = 2400
        val radius = 288f
        val btn = 138f
        val gap = 30f
        val edge = 42f
        val topSafe = 126f
        val bottomSafe = 126f
        val deadzone = 72f
        val hitRadius = btn * 0.72f
        val outerCapture = radius + btn * 2.2f

        // 1. Center full-circle layout (6 items)
        val centerLayout = computeRadialMenuLayout(540f, 1200f, 6, radius, btn, gap, screenW, screenH, edge, topSafe, bottomSafe)
        // Inside deadzone -> -1
        assertEquals(-1, hitTestRadialMenuItem(540f, 1200f, centerLayout, deadzone, hitRadius, outerCapture))
        assertEquals(-1, hitTestRadialMenuItem(540f + 40f, 1200f - 40f, centerLayout, deadzone, hitRadius, outerCapture))

        // Direct hit & outward overshoot along each item's ray
        for (item in centerLayout.items) {
            assertEquals(
                "Direct center hit for item ${item.index}",
                item.index,
                hitTestRadialMenuItem(item.centerX, item.centerY, centerLayout, deadzone, hitRadius, outerCapture),
            )
            val rad = Math.toRadians(item.angleDeg.toDouble())
            val overshootR = radius + btn * 1.4f // past button radius, inside outerCapture
            val ox = centerLayout.originX + overshootR * kotlin.math.cos(rad).toFloat()
            val oy = centerLayout.originY + overshootR * kotlin.math.sin(rad).toFloat()
            assertEquals(
                "Outward ray overshoot hit for item ${item.index}",
                item.index,
                hitTestRadialMenuItem(ox, oy, centerLayout, deadzone, hitRadius, outerCapture),
            )
        }

        // Far outside outer capture radius -> -1
        assertEquals(-1, hitTestRadialMenuItem(540f, 1200f - outerCapture - 120f, centerLayout, deadzone, hitRadius, outerCapture))

        // 2. Dual-ring corner layout (8 items): direct hit on every inner and outer ring item
        val cornerLayout = computeRadialMenuLayout(40f, 80f, 8, radius, btn, gap, screenW, screenH, edge, topSafe, bottomSafe)
        for (item in cornerLayout.items) {
            assertEquals(
                "Direct hit on corner item ${item.index} (ring ${item.ringIndex})",
                item.index,
                hitTestRadialMenuItem(item.centerX, item.centerY, cornerLayout, deadzone, hitRadius, outerCapture + 300f),
            )
        }

        // 3. Empty backside of right-edge arc -> -1
        val rightEdgeLayout = computeRadialMenuLayout(1040f, 1200f, 6, radius, btn, gap, screenW, screenH, edge, topSafe, bottomSafe)
        assertEquals(
            -1,
            hitTestRadialMenuItem(
                touchX = rightEdgeLayout.originX + 180f,
                touchY = rightEdgeLayout.originY,
                layout = rightEdgeLayout,
                cancelDeadzonePx = deadzone,
                buttonHitRadiusPx = hitRadius,
                outerCaptureRadiusPx = outerCapture,
            ),
        )
    }

    @Test
    fun computeRadialMenuWindowBoundsStaysCompactAndContainsAllElements() {
        val screenW = 1080
        val screenH = 2400
        val btn = 138
        val containerW = 228
        val hub = 156
        val labelH = 60
        val labelGap = 12
        val shadowPad = 42

        // 1. Right-edge semicircle occupies only a small fraction of screen area
        val rightLayout = computeRadialMenuLayout(
            originX = 1040f,
            originY = 1200f,
            itemCount = 6,
            radiusPx = 288f,
            buttonSizePx = btn.toFloat(),
            minGapPx = 30f,
            screenW = screenW,
            screenH = screenH,
            edgeMarginPx = 42f,
            topSafeMarginPx = 126f,
            bottomSafeMarginPx = 126f,
        )
        val rightBounds = computeRadialMenuWindowBounds(
            layout = rightLayout,
            hubSizePx = hub,
            buttonSizePx = btn,
            itemContainerWidthPx = containerW,
            showLabels = true,
            labelHeightPx = labelH,
            labelGapPx = labelGap,
            bottomLabelFlipMarginPx = 30,
            shadowPadPx = shadowPad,
            screenW = screenW,
            screenH = screenH,
        )
        assertTrue("Compact right-edge menu should stay on right half, left=${rightBounds.left}", rightBounds.left > 400)
        assertTrue("Compact right-edge menu should stay vertically compact, height=${rightBounds.height}", rightBounds.height < 1100)
        assertTrue("Menu area must be far smaller than full screen", rightBounds.width.toLong() * rightBounds.height < screenW.toLong() * screenH / 3)
        // Every item center & hub center strictly inside bounds
        assertTrue(rightLayout.originX >= rightBounds.left && rightLayout.originX <= rightBounds.left + rightBounds.width)
        assertTrue(rightLayout.originY >= rightBounds.top && rightLayout.originY <= rightBounds.top + rightBounds.height)
        for (item in rightLayout.items) {
            assertTrue(item.centerX - btn * 0.5f >= rightBounds.left)
            assertTrue(item.centerX + btn * 0.5f <= rightBounds.left + rightBounds.width)
            assertTrue(item.centerY - btn * 0.5f >= rightBounds.top)
            assertTrue(item.centerY + btn * 0.5f <= rightBounds.top + rightBounds.height)
        }

        // 2. Title pill sits snugly above the compact menu bounds, and flips below near top edge
        val pillAbove = computeRadialTitlePillPosition(
            menuBounds = rightBounds,
            pillW = 360,
            pillH = 96,
            screenW = screenW,
            screenH = screenH,
            gapPx = 24,
            edgeMarginPx = 36,
            topSafeMarginPx = 108,
        )
        assertEquals(rightBounds.top - 96 - 24, pillAbove.y)
        assertTrue(pillAbove.x in 36..(screenW - 360 - 36))

        val topBounds = RadialMenuWindowBounds(left = 500, top = 40, width = 500, height = 600)
        val pillBelow = computeRadialTitlePillPosition(
            menuBounds = topBounds,
            pillW = 360,
            pillH = 96,
            screenW = screenW,
            screenH = screenH,
            gapPx = 24,
            edgeMarginPx = 36,
            topSafeMarginPx = 108,
        )
        assertEquals(topBounds.top + topBounds.height + 24, pillBelow.y)
    }

    @Test
    fun ballRadialCompactRadiusScalesButtonsSmoothlyWithoutOverlap() {
        assertEquals(52, BALL_RADIAL_RADIUS_MIN_DP)
        assertEquals(38, resolveBallRadialButtonSizeDp(52))
        assertEquals(42, resolveBallRadialButtonSizeDp(64))
        assertEquals(46, resolveBallRadialButtonSizeDp(76))
        assertEquals(46, resolveBallRadialButtonSizeDp(120))
        assertEquals(4, resolveBallRadialMinGapDp(52))
        assertEquals(8, resolveBallRadialMinGapDp(96))

        // At minimum radius (52dp @ 3x = 156px), 8 items stay tight (~165px) with zero overlap
        val btnPx = resolveBallRadialButtonSizeDp(52) * 3f
        val gapPx = resolveBallRadialMinGapDp(52) * 3f
        val layout8 = computeRadialMenuLayout(
            originX = 540f,
            originY = 1200f,
            itemCount = 8,
            radiusPx = 52 * 3f,
            buttonSizePx = btnPx,
            minGapPx = gapPx,
            screenW = 1080,
            screenH = 2400,
            edgeMarginPx = 42f,
            topSafeMarginPx = 126f,
            bottomSafeMarginPx = 126f,
        )
        assertTrue(layout8.isFullCircle)
        assertEquals(8, layout8.items.size)
        for (item in layout8.items) {
            val r = kotlin.math.hypot(item.centerX - 540f, item.centerY - 1200f)
            assertTrue("8-item compact radius should stay <= 170px (~57dp), got $r", r <= 170f)
        }
        for (i in layout8.items.indices) {
            for (j in i + 1 until layout8.items.size) {
                val a = layout8.items[i]
                val b = layout8.items[j]
                val d = kotlin.math.hypot(a.centerX - b.centerX, a.centerY - b.centerY)
                assertTrue("No overlap at compact 52dp radius: d=$d vs min=${btnPx + gapPx}", d >= btnPx + gapPx - 1f)
            }
        }
    }

    @Test
    fun standaloneRotationActionsAndRadialRotationRingMappingAreComplete() {
        assertEquals(6, BALL_ROTATION_RADIAL_ACTIONS.size)
        val mappedModes = BALL_ROTATION_RADIAL_ACTIONS.mapNotNull { rotationLockModeForAction(it) }.toSet()
        assertEquals(ScreenRotationLockMode.entries.toSet(), mappedModes)
        assertNull(rotationLockModeForAction(PadAction.ROTATION_CONTROL))
        assertNull(rotationLockModeForAction(PadAction.ROTATE_CLOCKWISE))
        assertNull(rotationLockModeForAction(PadAction.BACK))

        for (act in BALL_ROTATION_RADIAL_ACTIONS) {
            assertTrue("$act must be in BALL_ACTIONS", act in PadAction.BALL_ACTIONS)
            assertTrue("$act must be in RADIAL_SLOT_ACTIONS", act in PadAction.RADIAL_SLOT_ACTIONS)
            assertTrue("$act must be in BALL_LONG_PRESS_ACTIONS", act in PadAction.BALL_LONG_PRESS_ACTIONS)
            assertTrue("$act must be in TOUCHPAD_ACTIONS", act in PadAction.TOUCHPAD_ACTIONS)
        }

        assertTrue(isBallRadialMenuAction(PadAction.QUICK_TOOLS))
        assertTrue(isBallRadialMenuAction(PadAction.ROTATION_CONTROL))
        assertFalse(isBallRadialMenuAction(PadAction.ROTATE_PORTRAIT))
        assertFalse(isBallRadialMenuAction(PadAction.BACK))
    }

    @Test
    fun shouldShowRadialTitlePillOnlyWhenHoveringValidActionInDragMode() {
        // Never show in tap mode (dragPrompt == false)
        assertFalse(shouldShowRadialTitlePill(dragPrompt = false, hoveredIndex = -1, actionCount = 6))
        assertFalse(shouldShowRadialTitlePill(dragPrompt = false, hoveredIndex = 0, actionCount = 6))
        assertFalse(shouldShowRadialTitlePill(dragPrompt = false, hoveredIndex = 5, actionCount = 6))

        // Never show at center cancel / deadzone (-1) or out-of-range indices
        assertFalse(shouldShowRadialTitlePill(dragPrompt = true, hoveredIndex = -1, actionCount = 6))
        assertFalse(shouldShowRadialTitlePill(dragPrompt = true, hoveredIndex = -2, actionCount = 6))
        assertFalse(shouldShowRadialTitlePill(dragPrompt = true, hoveredIndex = 6, actionCount = 6))
        assertFalse(shouldShowRadialTitlePill(dragPrompt = true, hoveredIndex = 0, actionCount = 0))
        assertFalse(shouldShowRadialTitlePill(dragPrompt = true, hoveredIndex = 0, actionCount = -3))

        // Show strictly for valid hovered indices during drag mode
        for (i in 0 until 6) {
            assertTrue(
                "Expected title pill visible for valid index $i",
                shouldShowRadialTitlePill(dragPrompt = true, hoveredIndex = i, actionCount = 6),
            )
        }
    }

    @Test
    fun computeRadialDismissItemFramePreservesContinuityReverseStaggerAndConfirmationPulse() {
        assertEquals(210L, BALL_RADIAL_DISMISS_DURATION_MS)
        val count = 6

        // Unselected items: endpoints, reverse stagger, midpoint visibility, monotonicity
        for (idx in 0 until count) {
            val start = computeRadialDismissItemFrame(0f, idx, count, isSelected = false)
            assertEquals(0f, start.moveFraction, 1e-5f)
            assertEquals(1f, start.scaleFactor, 1e-5f)
            assertEquals(1f, start.alpha, 1e-5f)

            val end = computeRadialDismissItemFrame(1f, idx, count, isSelected = false)
            assertEquals(1f, end.moveFraction, 1e-5f)
            assertEquals(0.34f, end.scaleFactor, 1e-4f)
            assertEquals(0f, end.alpha, 1e-5f)

            val mid = computeRadialDismissItemFrame(0.5f, idx, count, isSelected = false)
            assertTrue("Item $idx should be visibly retracting at p=0.5", mid.moveFraction > 0.05f)
            assertTrue("Item $idx should hold alpha >= 0.45 at p=0.5 (got ${mid.alpha})", mid.alpha >= 0.45f)

            var prev = start
            for (step in 1..40) {
                val p = step / 40f
                val cur = computeRadialDismissItemFrame(p, idx, count, isSelected = false)
                assertTrue(cur.moveFraction >= prev.moveFraction - 1e-5f)
                assertTrue(cur.scaleFactor <= prev.scaleFactor + 1e-5f)
                assertTrue(cur.alpha <= prev.alpha + 1e-5f)
                assertTrue(cur.moveFraction in 0f..1f)
                assertTrue(cur.alpha in 0f..1f)
                prev = cur
            }
        }

        // Reverse stagger: last item starts retracting before first item
        val firstAtQuarter = computeRadialDismissItemFrame(0.25f, 0, count, isSelected = false)
        val lastAtQuarter = computeRadialDismissItemFrame(0.25f, count - 1, count, isSelected = false)
        assertTrue(
            "Last item should advance ahead of first item in reverse stagger",
            lastAtQuarter.moveFraction > firstAtQuarter.moveFraction,
        )
        val firstAtHalf = computeRadialDismissItemFrame(0.5f, 0, count, isSelected = false)
        val lastAtHalf = computeRadialDismissItemFrame(0.5f, count - 1, count, isSelected = false)
        assertTrue(lastAtHalf.moveFraction > firstAtHalf.moveFraction)

        // Selected item: immediate confirmation pulse (~1.10x in first 28%) then gentle shrink & fade
        val selStart = computeRadialDismissItemFrame(0f, 2, count, isSelected = true)
        assertEquals(0f, selStart.moveFraction, 1e-5f)
        assertEquals(1f, selStart.scaleFactor, 1e-5f)
        assertEquals(1f, selStart.alpha, 1e-5f)

        val selPeak = computeRadialDismissItemFrame(0.28f, 2, count, isSelected = true)
        assertEquals(0f, selPeak.moveFraction, 1e-5f)
        assertEquals(1.10f, selPeak.scaleFactor, 1e-4f)
        assertEquals(1f, selPeak.alpha, 1e-5f)

        // Continuity right across 0.28f junction
        val selJustAfter = computeRadialDismissItemFrame(0.281f, 2, count, isSelected = true)
        assertEquals(selPeak.scaleFactor, selJustAfter.scaleFactor, 0.01f)
        assertEquals(selPeak.alpha, selJustAfter.alpha, 0.01f)
        assertEquals(selPeak.moveFraction, selJustAfter.moveFraction, 0.01f)

        val selEnd = computeRadialDismissItemFrame(1f, 2, count, isSelected = true)
        assertEquals(0.32f, selEnd.moveFraction, 1e-4f)
        assertEquals(0.52f, selEnd.scaleFactor, 1e-4f)
        assertEquals(0f, selEnd.alpha, 1e-5f)

        // Clamping & NaN safety + zero-alloc *Into parity
        val clampedNeg = computeRadialDismissItemFrame(-0.5f, 0, count, isSelected = false)
        assertEquals(0f, clampedNeg.moveFraction, 1e-5f)
        assertEquals(1f, clampedNeg.alpha, 1e-5f)
        val clampedNan = computeRadialDismissItemFrame(Float.NaN, 0, count, isSelected = false)
        assertEquals(1f, clampedNan.moveFraction, 1e-5f)
        assertEquals(0f, clampedNan.alpha, 1e-5f)

        val buf = FloatArray(3)
        computeRadialDismissItemFrameInto(buf, 0.6f, 3, count, isSelected = false)
        val boxed = computeRadialDismissItemFrame(0.6f, 3, count, isSelected = false)
        assertEquals(boxed.moveFraction, buf[0], 1e-6f)
        assertEquals(boxed.scaleFactor, buf[1], 1e-6f)
        assertEquals(boxed.alpha, buf[2], 1e-6f)
    }

    @Test
    fun computeRadialDismissHubFrameHoldsWhileSatellitesTuckThenDissolvesSmoothly() {
        val h0 = computeRadialDismissHubFrame(0f)
        val hHold = computeRadialDismissHubFrame(0.35f)
        assertEquals(0f, h0.moveFraction, 1e-5f)
        assertEquals(1f, h0.scaleFactor, 1e-5f)
        assertEquals(1f, h0.alpha, 1e-5f)
        assertEquals(h0, hHold)

        val hMid = computeRadialDismissHubFrame(0.675f)
        assertTrue(hMid.moveFraction in 0.45f..0.55f)
        assertTrue(hMid.scaleFactor in 0.70f..0.85f)
        assertTrue(hMid.alpha in 0.45f..0.55f)

        val hEnd = computeRadialDismissHubFrame(1f)
        assertEquals(1f, hEnd.moveFraction, 1e-5f)
        assertEquals(0.55f, hEnd.scaleFactor, 1e-4f)
        assertEquals(0f, hEnd.alpha, 1e-5f)

        val buf = FloatArray(3)
        computeRadialDismissHubFrameInto(buf, 0.72f)
        val boxed = computeRadialDismissHubFrame(0.72f)
        assertEquals(boxed.moveFraction, buf[0], 1e-6f)
        assertEquals(boxed.scaleFactor, buf[1], 1e-6f)
        assertEquals(boxed.alpha, buf[2], 1e-6f)
    }

    @Test
    fun resolveRadialMenuPalettePreservesThemeDerivesSmartContrastAndScalesOpacity() {
        val darkTheme = resolveWarmSettingsTheme(isDark = true, customAccentColor = 0)
        val lightTheme = resolveWarmSettingsTheme(isDark = false, customAccentColor = 0)

        // 1. Default theme preservation at 95% opacity
        val defDark = resolveRadialMenuPalette(0, BALL_RADIAL_OPACITY_DEFAULT_PERCENT, isDark = true, theme = darkTheme)
        assertEquals(darkTheme.surfaceColor and 0x00FFFFFF, defDark.buttonNormalFill and 0x00FFFFFF)
        assertEquals(242, (defDark.buttonNormalFill ushr 24) and 0xFF)
        assertEquals(darkTheme.textColor and 0x00FFFFFF, defDark.buttonNormalIconTint and 0x00FFFFFF)
        assertEquals(darkTheme.accentColor and 0x00FFFFFF, defDark.buttonHoverFill and 0x00FFFFFF)
        assertEquals(255, (defDark.buttonHoverFill ushr 24) and 0xFF)
        assertEquals(darkTheme.onAccentColor and 0x00FFFFFF, defDark.buttonHoverIconTint and 0x00FFFFFF)
        assertEquals(darkTheme.accentSoftColor and 0x00FFFFFF, defDark.buttonActiveFill and 0x00FFFFFF)
        assertEquals(darkTheme.accentColor, defDark.accentColor)
        assertEquals(darkTheme.rippleColor, defDark.rippleColor)
        assertTrue(defDark.elevationScale > 0.85f)

        val defLight = resolveRadialMenuPalette(0, BALL_RADIAL_OPACITY_DEFAULT_PERCENT, isDark = false, theme = lightTheme)
        assertEquals(lightTheme.surfaceColor and 0x00FFFFFF, defLight.buttonNormalFill and 0x00FFFFFF)
        assertEquals(lightTheme.textColor and 0x00FFFFFF, defLight.buttonNormalIconTint and 0x00FFFFFF)
        assertEquals(lightTheme.accentColor and 0x00FFFFFF, defLight.buttonHoverFill and 0x00FFFFFF)

        // 2. Custom dark & light solid colors auto-pick high-contrast foregrounds
        val customDark = resolveRadialMenuPalette(0xFF1E293B.toInt(), 95, isDark = false, theme = lightTheme)
        assertEquals(0x00FAF9F5, customDark.buttonNormalIconTint and 0x00FFFFFF)
        assertTrue(colorVisualDistance(customDark.buttonNormalFill, customDark.buttonHoverFill) >= 0.24f)

        val customLight = resolveRadialMenuPalette(0xFFFAF9F5.toInt(), 95, isDark = true, theme = darkTheme)
        assertEquals(0x00141413, customLight.buttonNormalIconTint and 0x00FFFFFF)
        assertTrue(colorVisualDistance(customLight.buttonNormalFill, customLight.buttonHoverFill) >= 0.24f)

        // Alpha stripped from custom color input is forced opaque before opacity scaling
        val customNoAlpha = resolveRadialMenuPalette(0x001E293B, 100, isDark = true, theme = darkTheme)
        assertEquals(255, (customNoAlpha.buttonNormalFill ushr 24) and 0xFF)

        // 3. Same-as-accent custom color triggers smart hover differentiation (both dark and light bases)
        val sameAsDarkAccent = resolveRadialMenuPalette(darkTheme.accentColor, 95, isDark = true, theme = darkTheme)
        assertTrue(
            "Hover fill must stand out when custom base matches theme accent",
            colorVisualDistance(sameAsDarkAccent.buttonNormalFill, sameAsDarkAccent.buttonHoverFill) >= 0.24f,
        )
        // Hover icon contrasts with derived hover fill
        val derivedHoverLum = colorLuminance(sameAsDarkAccent.buttonHoverFill)
        val expectedHoverIconRgb = if (derivedHoverLum > 0.55f) 0x00141413 else 0x00FAF9F5
        assertEquals(expectedHoverIconRgb, sameAsDarkAccent.buttonHoverIconTint and 0x00FFFFFF)

        val lightAccentTheme = resolveWarmSettingsTheme(isDark = false, customAccentColor = 0xFFFAF9F5.toInt())
        val sameAsLightAccent = resolveRadialMenuPalette(0xFFFAF9F5.toInt(), 95, isDark = false, theme = lightAccentTheme)
        assertTrue(
            "Light custom base matching light accent must derive dark hover fill",
            colorVisualDistance(sameAsLightAccent.buttonNormalFill, sameAsLightAccent.buttonHoverFill) >= 0.24f,
        )
        assertTrue(colorLuminance(sameAsLightAccent.buttonHoverFill) < 0.35f)
        assertEquals(0x00FAF9F5, sameAsLightAccent.buttonHoverIconTint and 0x00FFFFFF)

        // 4. Opacity clamping, readable icon alpha, and elevation scale zeroing at <= 55%
        val clampedLow = resolveRadialMenuPalette(0, 5, isDark = true, theme = darkTheme)
        val exactMin = resolveRadialMenuPalette(0, BALL_RADIAL_OPACITY_MIN_PERCENT, isDark = true, theme = darkTheme)
        assertEquals(exactMin, clampedLow)
        assertEquals(51, (exactMin.buttonNormalFill ushr 24) and 0xFF)
        assertTrue("Icons remain legible at 20% opacity", ((exactMin.buttonNormalIconTint ushr 24) and 0xFF) >= 160)
        assertTrue("Hover fill stays punchier than normal fill at low opacity",
            ((exactMin.buttonHoverFill ushr 24) and 0xFF) > ((exactMin.buttonNormalFill ushr 24) and 0xFF))
        assertEquals(0f, exactMin.elevationScale, 1e-5f)

        val at55 = resolveRadialMenuPalette(0, 55, isDark = true, theme = darkTheme)
        assertEquals(0f, at55.elevationScale, 1e-5f)

        val at75 = resolveRadialMenuPalette(0, 75, isDark = true, theme = darkTheme)
        assertTrue(at75.elevationScale in 0.40f..0.50f)

        val clampedHigh = resolveRadialMenuPalette(0, 150, isDark = true, theme = darkTheme)
        val exactMax = resolveRadialMenuPalette(0, BALL_RADIAL_OPACITY_MAX_PERCENT, isDark = true, theme = darkTheme)
        assertEquals(exactMax, clampedHigh)
        assertEquals(255, (exactMax.buttonNormalFill ushr 24) and 0xFF)
        assertEquals(1f, exactMax.elevationScale, 1e-5f)
    }

    @Test
    fun computeRadialSlotPreviewLayoutMatchesClockwiseOrderAndStaysOverlapFree() {
        fun rectsOverlap(l1: Int, t1: Int, r1: Int, b1: Int, l2: Int, t2: Int, r2: Int, b2: Int): Boolean =
            l1 < r2 && r1 > l2 && t1 < b2 && b1 > t2

        fun circleRectOverlap(cx: Float, cy: Float, radius: Float, left: Int, top: Int, right: Int, bottom: Int): Boolean {
            val nx = cx.coerceIn(left.toFloat(), right.toFloat())
            val ny = cy.coerceIn(top.toFloat(), bottom.toFloat())
            return kotlin.math.hypot(cx - nx, cy - ny) < radius
        }

        // Clamping out-of-range slot counts and invalid density/width
        val clampedLow = computeRadialSlotPreviewLayout(slotCount = 1, availableWidthPx = 900, density = 3f, labelHeightPx = 48)
        assertEquals(BALL_RADIAL_SLOT_MIN, clampedLow.items.size)
        val clampedHigh = computeRadialSlotPreviewLayout(slotCount = 12, availableWidthPx = 900, density = 3f, labelHeightPx = 48)
        assertEquals(BALL_RADIAL_SLOT_MAX, clampedHigh.items.size)
        val invalidEnv = computeRadialSlotPreviewLayout(slotCount = 6, availableWidthPx = -10, density = Float.NaN, labelHeightPx = 0)
        assertEquals(6, invalidEnv.items.size)
        assertTrue(invalidEnv.widthPx > 0 && invalidEnv.heightPx > 0 && invalidEnv.orbitRadiusPx.isFinite())

        for (screenDp in listOf(320, 360, 412)) {
            for (density in listOf(2f, 3f)) {
                val availW = kotlin.math.round((screenDp - 64) * density).toInt()
                for (labelDp in listOf(16, 19)) {
                    val labelH = kotlin.math.round(labelDp * density).toInt()
                    for (count in BALL_RADIAL_SLOT_MIN..BALL_RADIAL_SLOT_MAX) {
                        val preview = computeRadialSlotPreviewLayout(
                            slotCount = count,
                            availableWidthPx = availW,
                            density = density,
                            labelHeightPx = labelH,
                        )
                        assertEquals(count, preview.items.size)
                        assertTrue("widthPx=${preview.widthPx} must fit availW=$availW", preview.widthPx <= availW)
                        assertTrue("orbit left inside canvas", preview.centerX - preview.orbitRadiusPx >= 0f)
                        assertTrue("orbit right inside canvas", preview.centerX + preview.orbitRadiusPx <= preview.widthPx)
                        assertTrue("orbit top inside canvas", preview.centerY - preview.orbitRadiusPx >= 0f)
                        assertTrue("orbit bottom inside canvas", preview.centerY + preview.orbitRadiusPx <= preview.heightPx)

                        // Exact angle alignment with full-circle live radial menu (starting at 12 o'clock clockwise)
                        val liveFull = computeRadialMenuLayout(
                            originX = 540f,
                            originY = 1000f,
                            itemCount = count,
                            radiusPx = 96f * density,
                            buttonSizePx = 46f * density,
                            minGapPx = 8f * density,
                            screenW = 1080,
                            screenH = 2400,
                            edgeMarginPx = 14f * density,
                            topSafeMarginPx = 42f * density,
                            bottomSafeMarginPx = 42f * density,
                        )
                        assertTrue(liveFull.isFullCircle)
                        assertEquals(-90f, preview.items[0].angleDeg, 1e-3f)
                        for (i in 0 until count) {
                            assertEquals(i, preview.items[i].index)
                            assertEquals(liveFull.items[i].angleDeg, preview.items[i].angleDeg, 1e-3f)
                        }

                        // Bounds & zero-overlap invariants
                        val hubR = preview.hubSizePx * 0.5f
                        val btnR = preview.buttonSizePx * 0.5f
                        for (i in 0 until count) {
                            val a = preview.items[i]
                            assertTrue(a.buttonLeft >= 0 && a.buttonLeft + preview.buttonSizePx <= preview.widthPx)
                            assertTrue(a.buttonTop >= 0 && a.buttonTop + preview.buttonSizePx <= preview.heightPx)
                            assertTrue(a.labelLeft >= 0 && a.labelLeft + preview.labelWidthPx <= preview.widthPx)
                            assertTrue(a.labelTop >= a.buttonTop + preview.buttonSizePx)
                            assertTrue(a.labelTop + preview.labelHeightPx <= preview.heightPx)

                            assertTrue(
                                "Button $i must clear hub (screen=$screenDp, n=$count)",
                                kotlin.math.hypot(a.centerX - preview.centerX, a.centerY - preview.centerY) > btnR + hubR,
                            )
                            assertFalse(
                                "Label $i must clear hub (screen=$screenDp, n=$count)",
                                circleRectOverlap(
                                    preview.centerX,
                                    preview.centerY,
                                    hubR,
                                    a.labelLeft,
                                    a.labelTop,
                                    a.labelLeft + preview.labelWidthPx,
                                    a.labelTop + preview.labelHeightPx,
                                ),
                            )

                            for (j in i + 1 until count) {
                                val b = preview.items[j]
                                assertTrue(
                                    "Buttons $i & $j must not overlap (screen=$screenDp, n=$count)",
                                    kotlin.math.hypot(a.centerX - b.centerX, a.centerY - b.centerY) > preview.buttonSizePx,
                                )
                                assertFalse(
                                    "Labels $i & $j must not overlap (screen=$screenDp, n=$count)",
                                    rectsOverlap(
                                        a.labelLeft,
                                        a.labelTop,
                                        a.labelLeft + preview.labelWidthPx,
                                        a.labelTop + preview.labelHeightPx,
                                        b.labelLeft,
                                        b.labelTop,
                                        b.labelLeft + preview.labelWidthPx,
                                        b.labelTop + preview.labelHeightPx,
                                    ),
                                )
                                assertFalse(
                                    "Label $i must not overlap button $j (screen=$screenDp, n=$count)",
                                    circleRectOverlap(
                                        b.centerX,
                                        b.centerY,
                                        btnR,
                                        a.labelLeft,
                                        a.labelTop,
                                        a.labelLeft + preview.labelWidthPx,
                                        a.labelTop + preview.labelHeightPx,
                                    ),
                                )
                                assertFalse(
                                    "Label $j must not overlap button $i (screen=$screenDp, n=$count)",
                                    circleRectOverlap(
                                        a.centerX,
                                        a.centerY,
                                        btnR,
                                        b.labelLeft,
                                        b.labelTop,
                                        b.labelLeft + preview.labelWidthPx,
                                        b.labelTop + preview.labelHeightPx,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun compactRingClearsLargeHubAndAllButtonCentersRemainSelectable() {
        for (count in 3..8) {
            for (x in listOf(70f, 180f, 290f)) for (y in listOf(70f, 400f, 730f)) {
                val layout = computeRadialMenuLayout(
                    x, y, count, 52f, 38f, 4f, 360, 800, 14f, 42f, 42f, hubRadiusPx = 70f,
                )
                val deadzone = resolveRadialCancelDeadzone(layout, 56f, 19f)
                assertEquals(-1, hitTestRadialMenuItem(x, y, layout, deadzone, 27f, 400f))
                assertEquals(count, layout.items.size)
                for (item in layout.items) {
                    val distance = kotlin.math.hypot(item.centerX - x, item.centerY - y)
                    assertTrue(distance >= 93f - 0.01f)
                    assertEquals(item.index, hitTestRadialMenuItem(
                        item.centerX, item.centerY, layout, deadzone, 27f, 400f,
                    ))
                }
            }
        }
        val constrained = computeRadialMenuLayout(
            180f, 400f, 6, 52f, 38f, 4f, 360, 800, 14f, 42f, 42f,
        )
        assertEquals(33f, resolveRadialCancelDeadzone(constrained, 56f, 19f), 0.01f)
    }

    @Test
    fun radialMenuMultiRingFullCircleTinyScreenFallbackAndGapInterpolationCoverEdgeGeometries() {
        // Intermediate radius interpolation for resolveBallRadialMinGapDp (56..84dp)
        assertEquals(4, resolveBallRadialMinGapDp(56))
        assertEquals(6, resolveBallRadialMinGapDp(70))
        assertEquals(8, resolveBallRadialMinGapDp(84))

        // Centered screen where single-ring neededFullR exceeds maxFullR spills into multi-ring full circles (ringIndex >= 1)
        val multiRing = computeRadialMenuLayout(
            originX = 450f,
            originY = 450f,
            itemCount = 24,
            radiusPx = 150f,
            buttonSizePx = 140f,
            minGapPx = 20f,
            screenW = 900,
            screenH = 900,
            edgeMarginPx = 20f,
            topSafeMarginPx = 20f,
            bottomSafeMarginPx = 20f,
            hubRadiusPx = 10f,
        )
        assertEquals(24, multiRing.items.size)
        assertTrue(
            "Expected multi-ring placement on centered screen when single-ring overflows maxFullR",
            multiRing.items.any { it.ringIndex >= 1 },
        )

        // Tiny screen where concentric rings cannot fit all items triggers deterministic grid + repulsion fallback
        val tinyFallback = computeRadialMenuLayout(
            originX = 120f,
            originY = 120f,
            itemCount = 12,
            radiusPx = 90f,
            buttonSizePx = 90f,
            minGapPx = 16f,
            screenW = 240,
            screenH = 240,
            edgeMarginPx = 10f,
            topSafeMarginPx = 10f,
            bottomSafeMarginPx = 10f,
            hubRadiusPx = 0f,
        )
        assertEquals(12, tinyFallback.items.size)
        assertFalse(tinyFallback.isFullCircle)
        for (item in tinyFallback.items) {
            assertTrue("Fallback X must stay finite and bounded: ${item.centerX}", item.centerX.isFinite())
            assertTrue("Fallback Y must stay finite and bounded: ${item.centerY}", item.centerY.isFinite())
            assertTrue(item.centerX in 0f..240f)
            assertTrue(item.centerY in 0f..240f)
        }

        // Degenerate zero/tiny radius exercises zero-radius arc fallback cleanly
        val zeroRadius = computeRadialMenuLayout(
            originX = 180f,
            originY = 400f,
            itemCount = 4,
            radiusPx = 0f,
            buttonSizePx = 40f,
            minGapPx = 8f,
            screenW = 360,
            screenH = 800,
            edgeMarginPx = 12f,
            topSafeMarginPx = 12f,
            bottomSafeMarginPx = 12f,
            hubRadiusPx = 0f,
        )
        assertEquals(4, zeroRadius.items.size)

        // Corner/edge layout with large buttonSize vs small radius exercises minReachR bump
        val cornerHugeBtn = computeRadialMenuLayout(
            originX = 40f,
            originY = 40f,
            itemCount = 6,
            radiusPx = 30f,
            buttonSizePx = 120f,
            minGapPx = 20f,
            screenW = 1080,
            screenH = 2400,
            edgeMarginPx = 20f,
            topSafeMarginPx = 20f,
            bottomSafeMarginPx = 20f,
            hubRadiusPx = 0f,
        )
        assertEquals(6, cornerHugeBtn.items.size)
    }
}
