package io.github.opentouchpad

import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchpadMathTest {
    @Test
    fun extendedHandCornersFitThroughMaximumTiltWithoutChangingContactPixel() {
        for (density in listOf(1f, 2.625f, 4f)) for (dp in listOf(8, 40, 60, 120, 160)) {
            val size = (density * dp).roundToInt()
            val spec = computeCursorWindowSpec(8, 8, density, size)
            val h = spec.hotspotPx
            assertEquals(500, cursorWindowOriginForHotspot(499.6f, h) + h)
            for (tip in listOf(14.0, 17.5)) for (deg in listOf(-3.5, 0.0, 3.5)) {
                val radians = Math.toRadians(deg)
                val c = kotlin.math.cos(radians)
                val s = kotlin.math.sin(radians)
                for (x in listOf(-tip, 40 - tip)) for (y in listOf(-6.0, 34.0)) {
                    val k = size * CURSOR_DYNAMICS_MAX_SCALE / 40
                    assertTrue(h + (x * c - y * s) * k in 0.0..spec.windowSizePx.toDouble())
                    assertTrue(h + (y * c + x * s) * k in 0.0..spec.windowSizePx.toDouble())
                }
            }
        }
    }

    @Test
    fun arrowCursorUsesTopLeftAsThePointerHotspot() {
        assertEquals(100, cursorViewOrigin(100f, 100f, 0f).x)
        assertEquals(100, cursorViewOrigin(100f, 100f, 0f).y)
        val offset = cursorHotspotOffset(100f)
        assertEquals(9f, offset, 0.001f)
        assertEquals(91, cursorViewOrigin(100f, 100f, 100f).x)
        assertEquals(91, cursorViewOrigin(100f, 100f, 100f).y)
    }

    @Test
    fun grabbingHandClearsAllEdgesAtMaximumTiltAndSharesTheArrowInjectionPixel() {
        val angle = Math.toRadians(CURSOR_DYNAMICS_MAX_ANGLE_DEG.toDouble())
        val span = CURSOR_DYNAMICS_MAX_SCALE * (kotlin.math.cos(angle) + kotlin.math.sin(angle))
        val coordinates = floatArrayOf(-0.5f, 0f, 0.49f, 0.5f, 21.75f, 1079f, 2399.5f)
        for (dpi in 120..640) {
            val density = dpi / 160f
            for (dp in CURSOR_MIN_DP..CURSOR_MAX_DP) {
                val arrow = (dp * density).roundToInt()
                val inset = cursorWindowInsetPx(arrow, density)
                val size = cursorWindowSizePx(arrow, inset)
                val hotspot = cursorWindowHotspotPx(size, inset)
                assertTrue(inset >= 0)
                assertEquals(arrow, size - inset)
                assertEquals(cursorHotspotOffset(arrow.toFloat()).toInt() + inset, hotspot)
                // Check the entire bitmap, including its transparent shadow margin.
                val hand = cursorHandSizePx(size, inset)
                assertEquals(arrow, hand)
                val reach = hand * span / 2.0
                assertTrue(hotspot >= reach && size - hotspot >= reach)
                for (x in coordinates) {
                    val origin = cursorWindowOriginCoord(x, size, inset)
                    assertEquals(x.roundToInt(), origin + hotspot)
                    assertEquals(cursorViewOriginCoord(x, arrow.toFloat()), origin + inset)
                }
            }
        }
        assertEquals(51, cursorWindowInsetPx(108, 3f))
        assertEquals(159, cursorWindowSizePx(108, 51))
        assertEquals(61, cursorWindowHotspotPx(159, 51))
    }

    @Test
    fun standaloneHandFitsAroundTheOriginalHotspotWithoutWindowPadding() {
        assertEquals(0, cursorHandSizePx(0, 0))
        for (size in 6..640) {
            val hotspot = cursorHotspotOffset(size.toFloat()).toInt()
            val hand = cursorHandSizePx(size, 0)
            assertTrue(hand in 1..size)
            assertTrue(hand * 0.55 <= minOf(hotspot, size - hotspot) + 0.0001)
            assertEquals(cursorViewOriginCoord(73.5f, size.toFloat()), cursorWindowOriginCoord(73.5f, size, 0))
        }
    }

    @Test
    fun independentArrowAndHandSizesPreserveHotspotAndClearanceAtEveryCombination() {
        val angle = Math.toRadians(CURSOR_DYNAMICS_MAX_ANGLE_DEG.toDouble())
        val span = CURSOR_DYNAMICS_MAX_SCALE * (kotlin.math.cos(angle) + kotlin.math.sin(angle))
        val sampleDps = listOf(CURSOR_MIN_DP, 16, 24, 36, 48, 72, 120, CURSOR_MAX_DP)
        val coordinates = floatArrayOf(-0.5f, 0f, 0.49f, 0.5f, 321.6f, 1079f)
        for (density in listOf(1f, 2f, 2.75f, 3f, 4f)) {
            for (arrowDp in sampleDps) {
                val arrow = (arrowDp * density).roundToInt()
                val arrowHotspot = cursorHotspotOffset(arrow.toFloat()).toInt()
                for (handDp in sampleDps) {
                    val hand = (handDp * density).roundToInt()
                    val spec = computeCursorWindowSpec(arrow, hand, density)
                    assertTrue(spec.insetPx >= 0)
                    assertEquals(arrow, spec.arrowSizePx)
                    assertEquals(hand, spec.handSizePx)
                    assertEquals(spec.insetPx + arrowHotspot, spec.hotspotPx)
                    assertTrue(spec.insetPx + arrow <= spec.windowSizePx)
                    assertEquals(hand, cursorFittedHandSizePx(spec.windowSizePx, spec.hotspotPx, hand))
                    val reach = hand * span / 2.0
                    assertTrue(spec.hotspotPx >= reach && spec.windowSizePx - spec.hotspotPx >= reach)
                    for (x in coordinates) {
                        val origin = cursorWindowOriginForHotspot(x, spec.hotspotPx)
                        assertEquals(x.roundToInt(), origin + spec.hotspotPx)
                        assertEquals(cursorViewOriginCoord(x, arrow.toFloat()), origin + spec.insetPx)
                    }
                }
            }
        }
        // Extreme asymmetric specs: small arrow with giant hand, and giant arrow with small hand.
        val hugeHand = computeCursorWindowSpec(arrowSizePx = 24, handSizePx = 480, density = 3f)
        assertEquals(264, hugeHand.insetPx)
        assertEquals(266, hugeHand.hotspotPx)
        assertEquals(532, hugeHand.windowSizePx)
        val tinyHand = computeCursorWindowSpec(arrowSizePx = 480, handSizePx = 24, density = 3f)
        assertEquals(0, tinyHand.insetPx)
        assertEquals(43, tinyHand.hotspotPx)
        assertEquals(480, tinyHand.windowSizePx)
    }

    @Test
    fun customSwipeNeedsARealPath() {
        assertEquals(null, customSwipeFrom(10f, 20f, 15f, 23f, minDistancePx = 8f))
        assertEquals(
            CustomSwipe(10f, 20f, 40f, 60f),
            customSwipeFrom(10f, 20f, 40f, 60f, minDistancePx = 8f),
        )
    }

    @Test
    fun customSwipeInertiaPlanCalculatesFlingExtensionAndDuration() {
        // 距离小于最小阈值：返回 null
        val belowMin = planCustomSwipe(
            startX = 100f, startY = 100f, endX = 102f, endY = 102f,
            velocityX = 0f, velocityY = 0f, minDistancePx = 6f, density = 2f,
            screenWidth = 1080, screenHeight = 1920,
        )
        assertEquals(null, belowMin)

        // 慢速移动（无惯性）：终点不变，耗时随距离变化
        val slowDrag = planCustomSwipe(
            startX = 100f, startY = 500f, endX = 100f, endY = 400f,
            velocityX = 0f, velocityY = -100f, minDistancePx = 6f, density = 2f,
            screenWidth = 1080, screenHeight = 1920,
        )
        assertNotNull(slowDrag)
        assertFalse(slowDrag!!.isInertial)
        assertEquals(100f, slowDrag.targetX, 0.01f)
        assertEquals(400f, slowDrag.targetY, 0.01f)
        assertTrue(slowDrag.durationMs in 100L..250L)

        // 微操：仅位移 5px (2.5dp)
        val microDrag = planCustomSwipe(
            startX = 100f, startY = 200f, endX = 104f, endY = 203f,
            velocityX = 0f, velocityY = 0f, minDistancePx = 4f, density = 2f,
            screenWidth = 1080, screenHeight = 1920,
        )
        assertNotNull(microDrag)
        assertFalse(microDrag!!.isInertial)
        assertEquals(104f, microDrag.targetX, 0.01f)
        assertEquals(203f, microDrag.targetY, 0.01f)
        assertTrue(microDrag.durationMs in 100L..120L)

        // 快速上滑（初速度高）：沿滑动方向延伸 targetY，并且缩短手势耗时赋予飞滑动量
        val fastFlick = planCustomSwipe(
            startX = 200f, startY = 800f, endX = 200f, endY = 500f,
            velocityX = 0f, velocityY = -1800f, minDistancePx = 6f, density = 2f,
            screenWidth = 1080, screenHeight = 1920,
        )
        assertNotNull(fastFlick)
        assertTrue(fastFlick!!.isInertial)
        assertEquals(200f, fastFlick.targetX, 0.01f)
        // targetY 应比 endY (500f) 更小（向上延伸）
        assertTrue(fastFlick.targetY < 500f)
        assertTrue(fastFlick.durationMs in 140L..220L)

        // 反向速度（与位移方向相反）：不触发向前惯性延伸
        val reverseVel = planCustomSwipe(
            startX = 200f, startY = 800f, endX = 200f, endY = 500f,
            velocityX = 0f, velocityY = 1200f, minDistancePx = 6f, density = 2f,
            screenWidth = 1080, screenHeight = 1920,
        )
        assertNotNull(reverseVel)
        assertFalse(reverseVel!!.isInertial)
        assertEquals(500f, reverseVel.targetY, 0.01f)
    }

    @Test
    fun swipeVelocityTrackerComputesVelocityAndHandlesPause() {
        val tracker = SwipeVelocityTracker()
        tracker.addMovement(1000L, 100f, 200f)
        tracker.addMovement(1050L, 120f, 300f)
        tracker.addMovement(1100L, 150f, 450f)

        // 快速移动并在 1110ms 立即抬手：速度计算正常
        val (vx, vy) = tracker.computeVelocity(1110L)
        assertTrue(vx > 0f)
        assertTrue(vy > 1000f)

        // 停顿 150ms 后才抬手（抬手时手指已停顿）：速度归零
        val (pausedVx, pausedVy) = tracker.computeVelocity(1260L)
        assertEquals(0f, pausedVx, 0.001f)
        assertEquals(0f, pausedVy, 0.001f)
    }

    @Test
    fun customSwipeUsesIndependentControlSizeBounds() {
        assertEquals(216..1080, controlWidthRange(screenWidth = 1080, density = 3f))
        assertEquals(216..1920, controlHeightRange(screenHeight = 1920, density = 3f))
        assertEquals(72..240, controlWidthRange(screenWidth = 240, density = 1f))
    }

    @Test
    fun padReleaseDistinguishesClickLongPressAndCustomSwipe() {
        assertEquals(PadTouchOutcome.CLICK, resolvePadTouchOutcome(false, false, 0f, 12f))
        assertEquals(PadTouchOutcome.MOVE_ONLY, resolvePadTouchOutcome(false, true, 80f, 12f))
        assertEquals(PadTouchOutcome.LONG_PRESS, resolvePadTouchOutcome(true, false, 0f, 12f))
        assertEquals(PadTouchOutcome.CUSTOM_SWIPE, resolvePadTouchOutcome(true, true, 80f, 12f))
        assertEquals(PadTouchOutcome.MOVE_ONLY, resolvePadTouchOutcome(true, true, 4f, 12f))
    }

    @Test
    fun controlHeightResizeGrowsDownwardAndClamps() {
        assertEquals(620, resizeControlHeight(startPx = 420, deltaY = 200, minPx = 180, maxPx = 900))
        assertEquals(180, resizeControlHeight(startPx = 420, deltaY = -500, minPx = 180, maxPx = 900))
    }

    @Test
    fun panelPositionIsKeptInsideScreen() {
        assertEquals(
            PanelPosition(0, 1200),
            clampPanelPosition(-40, 1400, 380, 720, 1080, 1920),
        )
    }

    @Test
    fun pixelsToDpUsesFractionalDensity() {
        assertEquals(36, pixelsToDp(100, 2.75f))
    }

    @Test
    fun longPressSchedulingIsDisabledOnlyDuringDragLock() {
        assertTrue(shouldScheduleLongPress(dragging = false))
        assertFalse(shouldScheduleLongPress(dragging = true))
    }

    @Test
    fun resizeDeltaIsClampedWithoutRebuildingThePanel() {
        assertEquals(300, resizePanelHeight(startPx = 240, deltaY = -60, minPx = 80, maxPx = 960))
        assertEquals(80, resizePanelHeight(startPx = 240, deltaY = 500, minPx = 80, maxPx = 960))
    }

    @Test
    fun panelWidthCanShrinkToCompactAccessibilityLayout() {
        assertEquals(72, PANEL_MIN_WIDTH_DP)
        assertEquals(72, CONTROL_MIN_SIZE_DP)
        assertEquals(120, resizePanelWidth(startPx = 420, deltaX = -300, minPx = PANEL_MIN_WIDTH_DP, maxPx = 720))
        assertEquals(72, resizePanelWidth(startPx = 420, deltaX = -400, minPx = PANEL_MIN_WIDTH_DP, maxPx = 720))
        assertEquals(720, resizePanelWidth(startPx = 420, deltaX = 500, minPx = PANEL_MIN_WIDTH_DP, maxPx = 720))
    }

    @Test
    fun themeModeIdsRoundTripAndUnknownValuesFollowSystem() {
        assertEquals(ThemeMode.LIGHT, ThemeMode.fromId("light"))
        assertEquals(ThemeMode.DARK, ThemeMode.fromId("dark"))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromId("system"))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromId("removed"))
        assertFalse(ThemeMode.LIGHT.resolvesToDark(systemIsDark = true))
        assertTrue(ThemeMode.DARK.resolvesToDark(systemIsDark = false))
        assertTrue(ThemeMode.SYSTEM.resolvesToDark(systemIsDark = true))
        assertFalse(ThemeMode.SYSTEM.resolvesToDark(systemIsDark = false))
    }

    @Test
    fun themeTransitionResolvesReversibleActionsCorrectly() {
        // 初始暗色，无进行中的扩散波
        assertEquals(ThemeTransitionAction.NO_OP, resolveThemeTransitionAction(baseDark = true, currentRevealDark = null, targetDark = true))
        assertEquals(ThemeTransitionAction.START_REVEAL, resolveThemeTransitionAction(baseDark = true, currentRevealDark = null, targetDark = false))

        // 初始暗色，亮色波正在扩散中
        // 用户再次点击亮色：继续扩散
        assertEquals(ThemeTransitionAction.EXPAND_REVEAL, resolveThemeTransitionAction(baseDark = true, currentRevealDark = false, targetDark = false))
        // 用户点击暗色（系统或深色）：反转收缩回底层
        assertEquals(ThemeTransitionAction.REVERSE_TO_BASE, resolveThemeTransitionAction(baseDark = true, currentRevealDark = false, targetDark = true))

        // 初始亮色，暗色波正在扩散中
        assertEquals(ThemeTransitionAction.EXPAND_REVEAL, resolveThemeTransitionAction(baseDark = false, currentRevealDark = true, targetDark = true))
        assertEquals(ThemeTransitionAction.REVERSE_TO_BASE, resolveThemeTransitionAction(baseDark = false, currentRevealDark = true, targetDark = false))
    }

    @Test
    fun revealDurationScalesWithDistanceAndClamps() {
        assertEquals(380L, computeRevealDuration(fromRadius = 0f, toRadius = 1000f, maxRadius = 1000f))
        assertEquals(114L, computeRevealDuration(fromRadius = 300f, toRadius = 0f, maxRadius = 1000f))
        assertEquals(100L, computeRevealDuration(fromRadius = 50f, toRadius = 0f, maxRadius = 1000f))
        assertEquals(380L, computeRevealDuration(fromRadius = 0f, toRadius = 2000f, maxRadius = 1000f))
    }

    @Test
    fun settingsBgScrimColorPreservesRgbAndClampsAlpha() {
        val pageLight = 0xFFF5F4ED.toInt()
        val pageDark = 0xFF1F1E1D.toInt()
        assertEquals(0x00F5F4ED, computeSettingsBgScrimColor(pageLight, 0))
        assertEquals(0x7FF5F4ED, computeSettingsBgScrimColor(pageLight, 50))
        assertEquals(0xFFF5F4ED.toInt(), computeSettingsBgScrimColor(pageLight, 100))
        assertEquals(0x001F1E1D, computeSettingsBgScrimColor(pageDark, -20))
        assertEquals(0xFF1F1E1D.toInt(), computeSettingsBgScrimColor(pageDark, 150))
    }

    @Test
    fun revealSystemBarDarkSwitchesWhenWaveCrossesTargetAndRevertsWhenShrinking() {
        // 圆心 (300, 400)，顶部状态栏采样点 (300, 50)，距离 = 350
        assertFalse(
            resolveRevealSystemBarDark(
                baseDark = false,
                revealDark = true,
                radius = 0f,
                cx = 300f,
                cy = 400f,
                targetX = 300f,
                targetY = 50f,
            )
        )
        assertFalse(
            resolveRevealSystemBarDark(
                baseDark = false,
                revealDark = true,
                radius = 349f,
                cx = 300f,
                cy = 400f,
                targetX = 300f,
                targetY = 50f,
            )
        )
        assertTrue(
            resolveRevealSystemBarDark(
                baseDark = false,
                revealDark = true,
                radius = 350f,
                cx = 300f,
                cy = 400f,
                targetX = 300f,
                targetY = 50f,
            )
        )
        // 斜向距离：dx=300, dy=400 -> dist=500，切暗到亮时跨过阈值后变亮，收缩回阈值下恢复暗色
        assertTrue(
            resolveRevealSystemBarDark(
                baseDark = true,
                revealDark = false,
                radius = 499f,
                cx = 600f,
                cy = 450f,
                targetX = 300f,
                targetY = 50f,
            )
        )
        assertFalse(
            resolveRevealSystemBarDark(
                baseDark = true,
                revealDark = false,
                radius = 500f,
                cx = 600f,
                cy = 450f,
                targetX = 300f,
                targetY = 50f,
            )
        )
    }

    @Test
    fun floatingBallPositionIsKeptInsideScreen() {
        assertEquals(
            PanelPosition(900, 1740),
            clampFloatingBallPosition(1200, 2100, 180, 1080, 1920),
        )
    }

    private fun gridOf(width: Int, gap: Int, extra: Int = 0, density: Float = 1f, buttonCount: Int = 16): ControlLayout {
        val h = controlGridHeight(width, density, gap, buttonCount) + extra
        return computeControlLayout(width, h, density, gap, buttonCount)
    }

    private fun assertNoOverlap(l: ControlLayout) {
        val all = l.slots + l.pad
        for (i in all.indices) for (j in i + 1 until all.size) {
            val p = all[i]; val q = all[j]
            val overlap = p.x < q.x + q.w && q.x < p.x + p.w && p.y < q.y + q.h && q.y < p.y + p.h
            assertFalse("$p overlaps $q", overlap)
        }
    }

    @Test
    fun tabletPanelUsesAvailableSpaceInBothOrientations() {
        assertEquals(400, panelExtraHeightLimitDp(1080, 2400, 3f))
        for ((width, height) in listOf(2560 to 1600, 1600 to 2560)) {
            val maxExtra = panelExtraHeightLimitDp(width, height, 2f)
            assertEquals(height / 2, maxExtra)
            for (count in listOf(4, 8, 12, 16, 18)) {
                val grid = controlGridHeight(width, 2f, 6, count)
                assertTrue(grid + maxExtra * 2 >= height)
                val layout = computeControlLayout(width, height, 2f, 6, count)
                assertEquals(92, layout.button)
                assertEquals(ControlRect(100, 100, width - 200, height - 200), layout.pad)
                assertEquals(count, layout.slots.size)
                assertNoOverlap(layout)
                if (count == 18) {
                    assertEquals(2, layout.slots[16].x)
                    assertEquals(width - 2, layout.slots[17].x + layout.slots[17].w)
                    assertEquals(width - 100, layout.slots[3].x + layout.slots[3].w)
                }
            }
            val custom = computeCustomControlLayout(width, height, 2f, 6, CUSTOM_TEMPLATE_BALANCED.config)
            assertEquals(ControlRect(100, 100, width - 200, height - 200), custom.pad)
            assertNoOverlap(custom)
        }
    }

    @Test
    fun selectableButtonModesGenerateCorrectSlotCountsAndShapes() {
        for (count in listOf(4, 8, 12, 16)) {
            val l = gridOf(168, 3, buttonCount = count)
            assertEquals(count, l.slots.size)
            val edgeCount = count / 4
            val topSlots = l.slots.subList(0, edgeCount)
            val bottomSlots = l.slots.subList(edgeCount, 2 * edgeCount)
            val leftSlots = l.slots.subList(2 * edgeCount, 3 * edgeCount)
            val rightSlots = l.slots.subList(3 * edgeCount, 4 * edgeCount)

            for (slot in topSlots + bottomSlots) {
                assertEquals(l.button, slot.h)
                if (count == 16) {
                    assertEquals("Mode 16 buttons should be circular (square rect)", l.button, slot.w)
                } else {
                    assertTrue("Mode $count top/bottom buttons should be capsules (w > h)", slot.w > slot.h)
                }
            }

            for (slot in leftSlots + rightSlots) {
                assertEquals(l.button, slot.w)
                when (count) {
                    4 -> assertTrue("Mode 4 side button should be a vertical capsule (h > w)", slot.h > slot.w)
                    8, 12 -> assertEquals("Mode $count side buttons should be circular (h == w) at minimum height", l.button, slot.h)
                    16 -> assertTrue("Mode 16 side buttons should be compact valid buttons", slot.h > 0 && slot.h <= l.button)
                }
            }

            assertNoOverlap(l)
        }
    }

    @Test
    fun eighteenButtonModeGeneratesCircularSlotsAndMatchesGrid() {
        val l = gridOf(168, 3, buttonCount = 18)
        assertEquals(18, l.slots.size)
        for (slot in l.slots) {
            assertEquals("Mode 18 buttons should be circular (b x b)", l.button, slot.w)
            assertEquals("Mode 18 buttons should be circular (b x b)", l.button, slot.h)
        }
        assertNoOverlap(l)
    }

    @Test
    fun controlMinPadHeightIsCompactForLowerMinimumHeight() {
        val density = 3f
        val gap = 9
        val width = (168 * density).toInt()
        val b = controlButtonSize(width, density, gap)

        // 4 and 8 keys: minimum pad height is 2 buttons + 1 gap (~53 dp)
        assertEquals(2 * b + gap, controlMinPadHeight(b, gap, 4))
        assertEquals(2 * b + gap, controlMinPadHeight(b, gap, 8))

        // 12, 16 and 18 keys: minimum pad height is 3 buttons + 2 gap (~81 dp)
        assertEquals(3 * b + 2 * gap, controlMinPadHeight(b, gap, 12))
        assertEquals(3 * b + 2 * gap, controlMinPadHeight(b, gap, 16))
        assertEquals(3 * b + 2 * gap, controlMinPadHeight(b, gap, 18))

        // Grid height is 2 * edge + 2 * b + 2 * gap + minPadH
        for (count in listOf(4, 8, 12, 16, 18)) {
            val minPadH = controlMinPadHeight(b, gap, count)
            val expectedGridH = 2 * (CONTROL_EDGE_DP * density).roundToInt() + 2 * b + 2 * gap + minPadH
            assertEquals(expectedGridH, controlGridHeight(width, density, gap, count))
        }
    }

    @Test
    fun everyGapIsTheSameAroundTouchpadAndAdjacentButtons() {
        for (count in listOf(4, 8, 12, 16)) {
            val edgeCount = count / 4
            for (gap in listOf(0, 3, 8)) {
                val l = gridOf(168, gap, buttonCount = count)
                val topSlots = l.slots.subList(0, edgeCount)
                val bottomSlots = l.slots.subList(edgeCount, 2 * edgeCount)
                val leftSlots = l.slots.subList(2 * edgeCount, 3 * edgeCount)
                val rightSlots = l.slots.subList(3 * edgeCount, 4 * edgeCount)

                // 检查触控板与四周按键的间距
                assertEquals("gap to top slots", gap, l.pad.y - (topSlots[0].y + topSlots[0].h))
                assertEquals("gap to bottom slots", gap, bottomSlots[0].y - (l.pad.y + l.pad.h))
                assertEquals("gap to left slots", gap, l.pad.x - (leftSlots[0].x + leftSlots[0].w))
                assertEquals("gap to right slots", gap, rightSlots[0].x - (l.pad.x + l.pad.w))

                // 检查同一边相邻按钮之间的间距
                for (row in listOf(topSlots, bottomSlots)) {
                    for (i in 1 until row.size) {
                        assertEquals("horizontal adjacent button gap", gap, row[i].x - (row[i - 1].x + row[i - 1].w))
                        assertEquals(row[0].y, row[i].y)
                    }
                }
                for (col in listOf(leftSlots, rightSlots)) {
                    for (i in 1 until col.size) {
                        assertEquals("vertical adjacent button gap", gap, col[i].y - (col[i - 1].y + col[i - 1].h))
                        assertEquals(col[0].x, col[i].x)
                    }
                }

                assertNoOverlap(l)
            }
        }
    }

    @Test
    fun extraHeightStretchesSideButtonsWithTouchpad() {
        for (count in listOf(4, 8, 12, 16)) {
            val a = gridOf(168, 3, buttonCount = count)
            val b = gridOf(168, 3, extra = 60, buttonCount = count)
            assertEquals(a.button, b.button)
            assertEquals(a.pad.w, b.pad.w)
            assertEquals(a.pad.h + 60, b.pad.h)

            val edgeCount = count / 4
            val leftIndex = 2 * edgeCount
            // 侧边按键顶部与触控板对齐
            assertEquals(a.pad.y, a.slots[leftIndex].y)
            assertEquals(b.pad.y, b.slots[leftIndex].y)

            // 侧边按键高度跟着触控板高度拉伸
            val totalSideHA = (0 until edgeCount).sumOf { a.slots[leftIndex + it].h } + (edgeCount - 1) * 3
            val totalSideHB = (0 until edgeCount).sumOf { b.slots[leftIndex + it].h } + (edgeCount - 1) * 3
            assertEquals(a.pad.h, totalSideHA)
            assertEquals(b.pad.h, totalSideHB)
            assertEquals(totalSideHA + 60, totalSideHB)

            assertNoOverlap(b)
        }
    }

    @Test
    fun extraHeightStretchesSideButtonsInEighteenMode() {
        val a = gridOf(168, 3, buttonCount = 18)
        val b = gridOf(168, 3, extra = 60, buttonCount = 18)
        assertEquals(a.button, b.button)
        assertEquals(a.pad.w, b.pad.w)
        assertEquals(a.pad.h + 60, b.pad.h)

        // 侧边 3 个按钮高度总和严格填满触控板高度，并跟着拉伸
        val left18A = listOf(a.slots[16], a.slots[8], a.slots[9])
        val left18B = listOf(b.slots[16], b.slots[8], b.slots[9])
        assertEquals(a.pad.y, left18A[0].y)
        assertEquals(b.pad.y, left18B[0].y)
        val totalSideA = left18A.sumOf { it.h } + 2 * 3
        val totalSideB = left18B.sumOf { it.h } + 2 * 3
        assertEquals(a.pad.h, totalSideA)
        assertEquals(b.pad.h, totalSideB)
        assertEquals(totalSideA + 60, totalSideB)
        assertNoOverlap(b)
    }

    @Test
    fun widthControlsButtonSizeAndSmallPanelsStayValid() {
        assertTrue(gridOf(240, 3).button > gridOf(168, 3).button)
        val tiny = gridOf(PANEL_MIN_WIDTH_DP, 3)
        assertTrue(tiny.button >= CONTROL_BUTTON_MIN_DP)
        assertNoOverlap(tiny)
        // densities other than 1 also keep equal gaps
        val hi = gridOf(168 * 3, 9, density = 3f)
        val edgeCount = 16 / 4
        assertEquals(9, hi.slots[1].x - (hi.slots[0].x + hi.slots[0].w))
        assertEquals(9, hi.slots[2 * edgeCount + 1].y - (hi.slots[2 * edgeCount].y + hi.slots[2 * edgeCount].h))
    }

    @Test
    fun largeButtonSpacingNeverClipsOrOverlapsAtAnyWidthAndLayoutMode() {
        val widthsDp = listOf(PANEL_MIN_WIDTH_DP, 84, 110, 130, 168, 220)
        val spacingsDp = listOf(0, 3, 8, 11, 16, BUTTON_SPACING_MAX_DP)
        val densities = listOf(1f, 2f, 3f)
        val modes = listOf(4, 8, 12, 16, 18)

        for (density in densities) {
            for (widthDp in widthsDp) {
                val widthPx = (widthDp * density).toInt()
                for (spacingDp in spacingsDp) {
                    val spacingPx = (spacingDp * density).toInt()
                    for (count in modes) {
                        val heightPx = controlGridHeight(widthPx, density, spacingPx, count)
                        val layout = computeControlLayout(widthPx, heightPx, density, spacingPx, count)
                        val allRects = layout.slots + layout.pad

                        assertEquals(count, layout.slots.size)
                        assertTrue("pad must be positive for w=$widthDp gap=$spacingDp mode=$count", layout.pad.w > 0 && layout.pad.h > 0)
                        for (rect in allRects) {
                            assertTrue("rect $rect must have positive size (w=$widthDp gap=$spacingDp mode=$count)", rect.w > 0 && rect.h > 0)
                            assertTrue("rect $rect left out of bounds [0, $widthPx]", rect.x >= 0)
                            assertTrue("rect $rect right ${rect.x + rect.w} clipped past $widthPx (w=$widthDp gap=$spacingDp mode=$count)", rect.x + rect.w <= widthPx)
                            assertTrue("rect $rect top out of bounds [0, $heightPx]", rect.y >= 0)
                            assertTrue("rect $rect bottom ${rect.y + rect.h} clipped past $heightPx (w=$widthDp gap=$spacingDp mode=$count)", rect.y + rect.h <= heightPx)
                        }

                        // 左右对称（居中误差不超过 1px）
                        val minX = allRects.minOf { it.x }
                        val maxRight = allRects.maxOf { it.x + it.w }
                        val leftMargin = minX
                        val rightMargin = widthPx - maxRight
                        assertTrue(
                            "Horizontal margins should stay symmetric: left=$leftMargin right=$rightMargin (w=$widthDp gap=$spacingDp mode=$count)",
                            kotlin.math.abs(leftMargin - rightMargin) <= 1,
                        )

                        assertNoOverlap(layout)
                    }
                }
            }
        }
    }

    @Test
    fun actionPickerDimensionsMatchCardProportionsAcrossOrientations() {
        // 常规竖屏手机（360dp 宽 / 800dp 高 @ 3x）
        assertEquals(972, computeActionPickerDialogWidth(screenWidthPx = 1080, density = 3f))
        val portraitListH = computeActionPickerMaxListHeight(screenHeightPx = 2400, density = 3f)
        assertTrue("Portrait list max height should stay spacious (actual $portraitListH)", portraitListH in 1480..1600)

        // 大屏/横屏宽度封顶 420dp，列表高度自适应矮屏保证顶底栏不溢出
        assertEquals(1260, computeActionPickerDialogWidth(screenWidthPx = 2400, density = 3f))
        val landscapeListH = computeActionPickerMaxListHeight(screenHeightPx = 1080, density = 3f)
        assertTrue("Landscape list max height should stay usable (actual $landscapeListH)", landscapeListH in 360..480)

        // 零尺寸安全兜底
        assertEquals(0, computeActionPickerDialogWidth(screenWidthPx = 0, density = 3f))
        assertEquals(0, computeActionPickerMaxListHeight(screenHeightPx = 0, density = 3f))
    }

    @Test
    fun dragTrailSkipsTinyStepsAndStaysBounded() {
        val trail = mutableListOf<TrailPoint>()
        appendTrailPoint(trail, 0f, 0f, 4f)
        appendTrailPoint(trail, 1f, 1f, 4f)
        assertEquals(1, trail.size)
        for (i in 1..1000) appendTrailPoint(trail, i * 5f, 0f, 4f)
        assertTrue(trail.size <= DRAG_TRAIL_MAX_POINTS)
        assertEquals(TrailPoint(0f, 0f), trail.first())
        assertEquals(TrailPoint(5000f, 0f), trail.last())
    }

    @Test
    fun dragMoveDurationIsClamped() {
        assertEquals(110L, dragMoveDurationMs(10f))
        assertEquals(250L, dragMoveDurationMs(150f))
        assertEquals(250L, dragMoveDurationMs(300f))
        assertEquals(500L, dragMoveDurationMs(600f))
        assertEquals(1500L, dragMoveDurationMs(100000f))
        assertEquals(10f, trailLength(listOf(TrailPoint(0f, 0f), TrailPoint(6f, 8f))), 0.001f)
    }

    @Test
    fun touchAreaIgnoresEdgeBandAndRoundedCorners() {
        // 100x60 pad, corner radius 20, edge 8 → valid area (8,8)-(92,52), inner radius 12
        assertTrue(insideTouchArea(50f, 30f, 100f, 60f, 20f, 8f))   // centre
        assertFalse(insideTouchArea(4f, 30f, 100f, 60f, 20f, 8f))   // left band
        assertFalse(insideTouchArea(96f, 30f, 100f, 60f, 20f, 8f))  // right band
        assertFalse(insideTouchArea(50f, 3f, 100f, 60f, 20f, 8f))   // top band
        assertFalse(insideTouchArea(50f, 56f, 100f, 60f, 20f, 8f))  // bottom band
        assertTrue(insideTouchArea(8f, 30f, 100f, 60f, 20f, 8f))    // exactly on the inner edge counts
        assertFalse(insideTouchArea(10f, 10f, 100f, 60f, 20f, 8f))  // past the edge band but outside the rounded corner
        assertFalse(insideTouchArea(90f, 50f, 100f, 60f, 20f, 8f))  // same, bottom-right corner
        assertTrue(insideTouchArea(20f, 20f, 100f, 60f, 20f, 8f))   // inside the inner rounded corner
        // outside the outer rounded corner (the old tappable square corner) is ignored too
        assertFalse(insideTouchArea(1f, 1f, 100f, 60f, 20f, 8f))
    }

    @Test
    fun touchAreaEdgeZeroMeansOff() {
        assertTrue(insideTouchArea(0f, 0f, 100f, 60f, 20f, 0f))
        assertTrue(insideTouchArea(100f, 60f, 100f, 60f, 20f, 0f))
        assertTrue(insideTouchArea(1f, 30f, 100f, 60f, 0f, 0f))
    }

    @Test
    fun touchAreaEdgeBandIsCappedOnSmallPads() {
        // 32dp band on a 60px-tall pad would swallow it; the band is capped at a third of the short side
        assertTrue(insideTouchArea(50f, 30f, 100f, 60f, 20f, 32f))
        assertFalse(insideTouchArea(50f, 15f, 100f, 60f, 20f, 32f))
        // square-corner pad (radius smaller than the band): corners are plain rectangles
        assertTrue(insideTouchArea(10f, 10f, 100f, 60f, 4f, 10f))
        assertFalse(insideTouchArea(9f, 30f, 100f, 60f, 4f, 10f))
    }

    @Test
    fun edgeWidthSettingRange() {
        assertEquals(0 to 32, 0 to PAD_EDGE_DEAD_ZONE_MAX_DP)
        assertEquals(10, PAD_EDGE_DEAD_ZONE_DEFAULT_DP)
    }

    @Test
    fun isPointInsideRectMatchesBounds() {
        assertTrue(isPointInsideRect(100f, 200f, 50, 100, 200, 300))
        assertTrue(isPointInsideRect(50f, 100f, 50, 100, 200, 300))
        assertTrue(isPointInsideRect(250f, 400f, 50, 100, 200, 300))
        assertFalse(isPointInsideRect(49f, 200f, 50, 100, 200, 300))
        assertFalse(isPointInsideRect(251f, 200f, 50, 100, 200, 300))
        assertFalse(isPointInsideRect(100f, 99f, 50, 100, 200, 300))
        assertFalse(isPointInsideRect(100f, 401f, 50, 100, 200, 300))
        assertFalse(isPointInsideRect(100f, 200f, 50, 100, 0, 300))
        assertFalse(isPointInsideRect(100f, 200f, 50, 100, 200, -10))
    }

    @Test
    fun sliderControllerClampsValuesProperly() {
        var recordedValue = -1
        val controller = io.github.opentouchpad.settings.SliderController { newValue ->
            recordedValue = newValue.coerceIn(10, 100)
        }
        controller.setValue(5)
        assertEquals(10, recordedValue)
        controller.setValue(50)
        assertEquals(50, recordedValue)
        controller.setValue(150)
        assertEquals(100, recordedValue)
    }

    @Test
    fun panelSizeSubscriptionSurvivesPublisherReplacementAndOldScreenStop() {
        val events = PanelSizeEvents()
        val sizes = mutableListOf<Pair<Int, Int>>()
        val stopOld = events.subscribe { w, h -> sizes += w to h }
        events.publish(320, 45)
        val stopNew = events.subscribe { w, h -> sizes += w to h }
        stopOld()
        events.publish(260, 10)
        stopNew()
        events.publish(350, 20)
        assertEquals(listOf(320 to 45, 260 to 10), sizes)
    }

    @Test
    fun resolveButtonCustomizeHoldMsClampsWithinRange() {
        assertEquals(1000, resolveButtonCustomizeHoldMs(1000))
        assertEquals(300, resolveButtonCustomizeHoldMs(100))
        assertEquals(3000, resolveButtonCustomizeHoldMs(4000))
        assertEquals(2500, resolveButtonCustomizeHoldMs(2500))
    }

    @Test
    fun resolvePadNormalizedCoordsCalculatesNormalizedCenterAndBounds() {
        // Panel at (100, 200), pad at rect (20, 30, 200, 100)
        // Center of pad is screen X: 100 + 20 + 100 = 220, screen Y: 200 + 30 + 50 = 280
        val center = resolvePadNormalizedCoords(
            rawX = 220f,
            rawY = 280f,
            panelX = 100,
            panelY = 200,
            padRectX = 20,
            padRectY = 30,
            padRectW = 200,
            padRectH = 100,
        )
        assertEquals(0f, center.first, 0.001f)
        assertEquals(0f, center.second, 0.001f)

        // Top-left corner of pad: rawX = 120, rawY = 230
        val topLeft = resolvePadNormalizedCoords(
            rawX = 120f,
            rawY = 230f,
            panelX = 100,
            panelY = 200,
            padRectX = 20,
            padRectY = 30,
            padRectW = 200,
            padRectH = 100,
        )
        assertEquals(-1f, topLeft.first, 0.001f)
        assertEquals(-1f, topLeft.second, 0.001f)

        // Bottom-right corner of pad: rawX = 320, rawY = 330
        val bottomRight = resolvePadNormalizedCoords(
            rawX = 320f,
            rawY = 330f,
            panelX = 100,
            panelY = 200,
            padRectX = 20,
            padRectY = 30,
            padRectW = 200,
            padRectH = 100,
        )
        assertEquals(1f, bottomRight.first, 0.001f)
        assertEquals(1f, bottomRight.second, 0.001f)

        // Beyond bounds: clamped to [-1, 1]
        val clamped = resolvePadNormalizedCoords(
            rawX = 1000f,
            rawY = -500f,
            panelX = 100,
            panelY = 200,
            padRectX = 20,
            padRectY = 30,
            padRectW = 200,
            padRectH = 100,
        )
        assertEquals(1f, clamped.first, 0.001f)
        assertEquals(-1f, clamped.second, 0.001f)

        // Zero width / height doesn't divide by zero
        val zeroPad = resolvePadNormalizedCoords(
            rawX = 100f,
            rawY = 200f,
            panelX = 100,
            panelY = 200,
            padRectX = 0,
            padRectY = 0,
            padRectW = 0,
            padRectH = 0,
        )
        assertEquals(0f, zeroPad.first, 0.001f)
        assertEquals(0f, zeroPad.second, 0.001f)
    }

    @Test
    fun orientationPrefKeysAreDistinctForPortraitAndLandscape() {
        assertEquals("ballX_portrait", floatingBallPrefKey(isLandscape = false, isY = false))
        assertEquals("ballY_portrait", floatingBallPrefKey(isLandscape = false, isY = true))
        assertEquals("ballX_landscape", floatingBallPrefKey(isLandscape = true, isY = false))
        assertEquals("ballY_landscape", floatingBallPrefKey(isLandscape = true, isY = true))

        assertEquals("padX_portrait", panelPrefKey(isLandscape = false, isY = false))
        assertEquals("padY_portrait", panelPrefKey(isLandscape = false, isY = true))
        assertEquals("padX_landscape", panelPrefKey(isLandscape = true, isY = false))
        assertEquals("padY_landscape", panelPrefKey(isLandscape = true, isY = true))
    }

    @Test
    fun planCustomSwipeInertialTargetNeverReachesScreenEdge() {
        val screenW = 1080
        val screenH = 2400
        val planBottomRight = planCustomSwipe(
            startX = 900f,
            startY = 2200f,
            endX = 1050f,
            endY = 2380f,
            velocityX = 8000f,
            velocityY = 8000f,
            minDistancePx = 24f,
            density = 3f,
            screenWidth = screenW,
            screenHeight = screenH,
        )
        assertNotNull(planBottomRight)
        assertTrue(planBottomRight!!.isInertial)
        assertTrue("targetX must be <= screenW - 1, got ${planBottomRight.targetX}", planBottomRight.targetX <= screenW - 1f)
        assertTrue("targetY must be <= screenH - 1, got ${planBottomRight.targetY}", planBottomRight.targetY <= screenH - 1f)
        assertEquals(1079f, planBottomRight.targetX, 0.0001f)
        assertEquals(2399f, planBottomRight.targetY, 0.0001f)

        val planTopLeft = planCustomSwipe(
            startX = 200f,
            startY = 200f,
            endX = 20f,
            endY = 20f,
            velocityX = -8000f,
            velocityY = -8000f,
            minDistancePx = 24f,
            density = 3f,
            screenWidth = screenW,
            screenHeight = screenH,
        )
        assertNotNull(planTopLeft)
        assertEquals(0f, planTopLeft!!.targetX, 0.0001f)
        assertEquals(0f, planTopLeft.targetY, 0.0001f)
    }

    @Test
    fun swipeVelocityTrackerCoalescesDuplicatesAndWrapsCleanly() {
        val tracker = SwipeVelocityTracker(maxAgeMs = 100L)
        // Duplicate samples share the same timestamp.
        for (i in 0 until 200) {
            val t = i / 2L // 0..99ms
            tracker.addMovement(t, t * 0.6f, -t * 0.4f) // 600 px/s, -400 px/s
        }
        val (vx1, vy1) = tracker.computeVelocity(nowMs = 99L)
        assertEquals(600f, vx1, 15f)
        assertEquals(-400f, vy1, 15f)

        // 800 samples in 80ms exercise repeated circular overwrite.
        tracker.reset()
        for (i in 0 until 800) {
            val t = i / 10L // 0..79ms
            tracker.addMovement(t, i * 0.1f, i * 0.05f) // 1000 px/s, 500 px/s
        }
        val (vx2, vy2) = tracker.computeVelocity(nowMs = 79L)
        assertEquals(1000f, vx2, 25f)
        assertEquals(500f, vy2, 25f)

        // Advance past window to exercise head wrap-around pruning
        for (i in 0 until 80) {
            val t = 500L + i
            tracker.addMovement(t, i * -0.5f, i * 0.25f) // -500 px/s, +250 px/s
        }
        val (vx3, vy3) = tracker.computeVelocity(nowMs = 579L)
        assertEquals(-500f, vx3, 15f)
        assertEquals(250f, vy3, 15f)

        tracker.reset()
        assertEquals(0f to 0f, tracker.computeVelocity(nowMs = 579L))
    }

    @Test
    fun cursorSupersampleScaleUses2xAndCapsExtremeDimensions() {
        // Default 36dp at 440dpi (~99px) and 2K 4x (~144px) -> full 2x
        assertEquals(2f, cursorSupersampleScale(99, 99), 0.0001f)
        assertEquals(2f, cursorSupersampleScale(144, 144), 0.0001f)
        // Exact boundary 512px -> still full 2x (1024px)
        assertEquals(2f, cursorSupersampleScale(512, 512), 0.0001f)
        // Large cursor 160dp @ 4x (640px) -> capped at 1024 / 640 = 1.6x
        assertEquals(1.6f, cursorSupersampleScale(640, 640), 0.0001f)
        // Never downscales below 1x even if view exceeds max cap
        assertEquals(1f, cursorSupersampleScale(1280, 1280), 0.0001f)
        // Non-positive dimensions safely return 1x
        assertEquals(1f, cursorSupersampleScale(0, 0), 0.0001f)
        assertEquals(1f, cursorSupersampleScale(-10, -10), 0.0001f)
    }

    @Test
    fun cursorSupersampledHotspotMatchesViewHotspotAtAllSizes() {
        for (viewSize in listOf(16, 20, 72, 99, 144, 640)) {
            val scale = cursorSupersampleScale(viewSize, viewSize)
            val viewHotspot = cursorHotspotOffset(viewSize.toFloat())
            val supersampledRing = viewHotspot * scale
            assertEquals(viewHotspot, supersampledRing / scale, 0.0001f)
        }
    }

    @Test
    fun resolveDragLockHoldMsClampsBoundsAndAllowsZero() {
        assertEquals(0, resolveDragLockHoldMs(-500))
        assertEquals(0, resolveDragLockHoldMs(0))
        assertEquals(DRAG_LOCK_HOLD_DEFAULT_MS, resolveDragLockHoldMs(DRAG_LOCK_HOLD_DEFAULT_MS))
        assertEquals(1250, resolveDragLockHoldMs(1250))
        assertEquals(DRAG_LOCK_HOLD_MAX_MS, resolveDragLockHoldMs(3000))
        assertEquals(DRAG_LOCK_HOLD_MAX_MS, resolveDragLockHoldMs(9999))
    }

    @Test
    fun settleCanBeDisabledOrExtendedWithoutChangingMovementHoldOrFlick() {
        val trail = listOf(TrailPoint(50f, 20f), TrailPoint(52f, 20f))
        for (settle in listOf(-10, 0, 8, 48, 96, 160, 1000)) {
            val expected = settle.coerceIn(0, 160).toLong()
            val swipe = planCustomSwipe(50f, 20f, 52f, 20f, 0f, 0f, 1f, 2f, 800, 900, settle)!!
            assertEquals(expected, swipe.settleDurationMs)
            assertEquals(52f, swipe.targetX, 0f)
            assertEquals(100L, swipe.durationMs)
            val flick = planCustomSwipe(50f, 20f, 200f, 20f, 2000f, 0f, 1f, 2f, 800, 900, settle)!!
            assertTrue(flick.isInertial)
            assertEquals(0L, flick.settleDurationMs)
            for (hold in listOf(0, 600)) {
                val drag = planDragLockGesture(trail, hold, 1f, 800, 900, settleMs = settle)!!
                assertEquals(expected, drag.settleDurationMs)
                assertEquals(hold.toLong(), drag.holdDurationMs)
                assertEquals(dragMoveDurationMs(2f), drag.moveDurationMs)
                assertEquals(trail, drag.movePoints)
            }
        }
    }

    @Test
    fun microDragsUseTheVisiblePixelAtEveryDensityAndNeverFling() {
        for (density in listOf(1f, 2.75f, 4f)) {
            for (pixels in 1..5) {
                val swipe = planCustomSwipe(
                    20f, 15f, 20f - pixels, 15f, -5000f, 0f,
                    MIN_DRAG_DISTANCE_PX, density, 1080, 2400,
                )!!
                assertFalse(swipe.isInertial)
                assertEquals(20f - pixels, swipe.targetX, 0f)
                assertEquals(15f, swipe.targetY, 0f)
                assertEquals(DRAG_END_SETTLE_MS, swipe.settleDurationMs)
            }
            val fast = planCustomSwipe(0f, 0f, 100f, 0f, 5000f, 0f, 1f, density, 1080, 2400)!!
            assertTrue(fast.isInertial)
            assertEquals(0L, fast.settleDurationMs)
        }
        assertNull(planCustomSwipe(0f, 0f, 0f, 0f, 1f, 1f, 0f, 1f, 2, 2))
        val badSpeed = planCustomSwipe(0f, 0f, 60f, 0f, Float.NaN, 0f, 1f, 1f, 200, 200)!!
        assertFalse(badSpeed.isInertial)
    }

    @Test
    fun dragLockUsesExactAnchorsWithAndWithoutHold() {
        for (hold in listOf(-100, 0, 600, 1200, 5000)) {
            for (pixels in 1..5) {
                val start = TrailPoint(0f, 0f)
                val end = TrailPoint(pixels.toFloat(), 0f)
                val plan = planDragLockGesture(
                    listOf(start, end), hold, MIN_DRAG_DISTANCE_PX, pixels + 1, 1,
                )!!
                assertEquals(hold.coerceIn(0, 3000).toLong(), plan.holdDurationMs)
                assertEquals(DRAG_END_SETTLE_MS, plan.settleDurationMs)
                assertEquals(listOf(start, end), plan.movePoints)
                assertTrue(plan.checkPoints.contentEquals(floatArrayOf(0f, 0f, end.x, 0f)))
                assertTrue(plan.startPoints.contentEquals(floatArrayOf(0f, 0f)))
                assertEquals(dragMoveDurationMs(end.x), plan.moveDurationMs)
            }
        }
    }

    @Test
    fun dragLockCleansLocalHuntingButKeepsRealCornersAndReturnTrips() {
        val start = TrailPoint(100f, 100f)
        val corner = TrailPoint(400f, 100f)
        val end = TrailPoint(400f, 200f)
        fun plan(vararg points: TrailPoint) = planDragLockGesture(points.toList(), 600, 1f, 600, 800, 12f)
        val hunt = listOf(TrailPoint(405f, 209f), TrailPoint(397f, 194f))
        assertEquals(listOf(start, corner, end), plan(start, corner, hunt[0], hunt[1], end)!!.movePoints)
        assertEquals(listOf(start, corner, start), plan(start, corner, start)!!.movePoints)
        assertNull(plan(start, TrailPoint(103f, 100f), start))
        assertNull(plan(start, TrailPoint(Float.NaN, 100f)))
        assertNull(plan(start, TrailPoint(100.4f, 100f)))
        val boundary = plan(TrailPoint(100.49f, 100f), TrailPoint(100.51f, 100f))!!
        assertEquals(listOf(start, TrailPoint(101f, 100f)), boundary.movePoints)
    }

    @Test
    fun cursorOriginAndInjectionRoundTheSamePixelAtFractionalSizes() {
        for (size in listOf(8f, 32f, 72f, 96f, 159f)) {
            for (x in listOf(0f, 0.49f, 0.5f, 95.51f, 1079f)) {
                val center = cursorViewOriginCoord(x, size) + cursorHotspotOffset(size)
                assertEquals(x.roundToInt().toFloat(), center, 0f)
            }
        }
    }

    @Test
    fun planDragLockGestureClampsDeduplicatesFiltersInteriorJitterAndRejectsInvalidTrails() {
        val w = 1080
        val h = 2400
        val minDist = 24f

        // Invalid inputs
        assertNull(planDragLockGesture(emptyList(), 600, minDist, w, h))
        assertNull(planDragLockGesture(listOf(TrailPoint(100f, 100f)), 600, minDist, w, h))
        assertNull(planDragLockGesture(listOf(TrailPoint(100f, 100f), TrailPoint(500f, 500f)), 600, minDist, 0, h))
        assertNull(planDragLockGesture(listOf(TrailPoint(100f, 100f), TrailPoint(500f, 500f)), 600, minDist, w, 0))
        // Duplicate points collapsing to < 2 distinct points
        assertNull(planDragLockGesture(listOf(TrailPoint(-50f, -20f), TrailPoint(-10f, -5f)), 600, minDist, w, h))
        // Below minDistancePx
        assertNull(planDragLockGesture(listOf(TrailPoint(100f, 100f), TrailPoint(110f, 110f)), 600, minDist, w, h))

        // Trail with out-of-bounds endpoints, duplicates, and interior points near the anchor
        val messyTrail = listOf(
            TrailPoint(-20f, 500f),
            TrailPoint(-5f, 500f), // clamps to identical (0, 500) -> deduplicated
            TrailPoint(1.2f, 500f), // within <= 2px of start (0, 500) -> filtered out (no backward jump!)
            TrailPoint(2.0f, 500f), // exactly 2px from start -> filtered out
            TrailPoint(250f, 500f),
            TrailPoint(250.2f, 500.1f), // < 0.5px from previous -> filtered out
            TrailPoint(1200f, 500f), // clamps to (1079, 500)
        )
        val plan = planDragLockGesture(messyTrail, holdMs = 600, minDistancePx = minDist, screenWidth = w, screenHeight = h)
        assertNotNull(plan)
        plan!!
        assertEquals(TrailPoint(0f, 500f), plan.movePoints.first())
        assertEquals(TrailPoint(1079f, 500f), plan.movePoints.last())
        assertEquals(3, plan.movePoints.size)
        // Monotonic forward X progression (no backward jump past the start)
        for (i in 1 until plan.movePoints.size) {
            assertTrue(plan.movePoints[i].x > plan.movePoints[i - 1].x)
        }
        assertTrue(plan.checkPoints.all { it.isFinite() })

        // Trailing micro-jitter point (< 0.5px from penultimate) rounds to the same endpoint
        val trailingJitter = listOf(
            TrailPoint(100f, 500f),
            TrailPoint(500f, 500f),
            TrailPoint(500.4f, 500f),
        )
        val jitterPlan = planDragLockGesture(trailingJitter, holdMs = 600, minDistancePx = minDist, screenWidth = w, screenHeight = h)
        assertNotNull(jitterPlan)
        jitterPlan!!
        val moveEnd = jitterPlan.movePoints.last()
        assertEquals(TrailPoint(500f, 500f), moveEnd)
        assertEquals(2, jitterPlan.movePoints.size)
    }

    @Test
    fun resolvePadDragLockExtraHoldMsAndTimeoutMsClampBounds() {
        assertEquals(PAD_DRAG_LOCK_EXTRA_HOLD_MIN_MS, resolvePadDragLockExtraHoldMs(-100))
        assertEquals(PAD_DRAG_LOCK_EXTRA_HOLD_MIN_MS, resolvePadDragLockExtraHoldMs(199))
        assertEquals(PAD_DRAG_LOCK_EXTRA_HOLD_DEFAULT_MS, resolvePadDragLockExtraHoldMs(PAD_DRAG_LOCK_EXTRA_HOLD_DEFAULT_MS))
        assertEquals(750, resolvePadDragLockExtraHoldMs(750))
        assertEquals(PAD_DRAG_LOCK_EXTRA_HOLD_MAX_MS, resolvePadDragLockExtraHoldMs(1500))
        assertEquals(PAD_DRAG_LOCK_EXTRA_HOLD_MAX_MS, resolvePadDragLockExtraHoldMs(5000))

        assertEquals(DRAG_LOCK_TIMEOUT_MIN_MS, resolveDragLockTimeoutMs(-1000))
        assertEquals(0, resolveDragLockTimeoutMs(0))
        assertEquals(DRAG_LOCK_TIMEOUT_DEFAULT_MS, resolveDragLockTimeoutMs(DRAG_LOCK_TIMEOUT_DEFAULT_MS))
        assertEquals(12_000, resolveDragLockTimeoutMs(12_000))
        assertEquals(DRAG_LOCK_TIMEOUT_MAX_MS, resolveDragLockTimeoutMs(30_000))
        assertEquals(DRAG_LOCK_TIMEOUT_MAX_MS, resolveDragLockTimeoutMs(99_999))
    }

    @Test
    fun dragLockPadHelpersCoverAllBooleanCombinations() {
        for (triggeredByCurrentTouch in listOf(false, true)) {
            for (moved in listOf(false, true)) {
                for (padDragLockGestureEnabled in listOf(false, true)) {
                    val expected = if (padDragLockGestureEnabled && !triggeredByCurrentTouch && !moved) {
                        DragLockPadUpOutcome.COMMIT_DROP
                    } else {
                        DragLockPadUpOutcome.KEEP_LOCKED
                    }
                    assertEquals(
                        "triggered=$triggeredByCurrentTouch, moved=$moved, enabled=$padDragLockGestureEnabled",
                        expected,
                        resolveDragLockPadUpOutcome(triggeredByCurrentTouch, moved, padDragLockGestureEnabled),
                    )
                }
            }
        }

        assertFalse(canFinishDragLock(hasDragLockButton = false, padDragLockGestureEnabled = false))
        assertTrue(canFinishDragLock(hasDragLockButton = true, padDragLockGestureEnabled = false))
        assertTrue(canFinishDragLock(hasDragLockButton = false, padDragLockGestureEnabled = true))
        assertTrue(canFinishDragLock(hasDragLockButton = true, padDragLockGestureEnabled = true))

        assertFalse(shouldSchedulePadDragLockStage2(padDragLockGestureEnabled = false, dragging = false))
        assertFalse(shouldSchedulePadDragLockStage2(padDragLockGestureEnabled = false, dragging = true))
        assertTrue(shouldSchedulePadDragLockStage2(padDragLockGestureEnabled = true, dragging = false))
        assertFalse(shouldSchedulePadDragLockStage2(padDragLockGestureEnabled = true, dragging = true))
    }

    @Test
    fun seekBarHorizontalPaddingPreventsThumbClippingAtBounds() {
        // Standard Material 32dp thumb @ 3x (96px width, 48px thumbOffset & 16dp=48px minPadding)
        assertEquals(
            48,
            computeSeekBarHorizontalPaddingPx(
                minPaddingPx = 48,
                defaultPaddingStartPx = 48,
                defaultPaddingEndPx = 48,
                thumbOffsetPx = 48,
                thumbIntrinsicWidthPx = 96,
            ),
        )

        // Larger OEM thumb (120px width -> half=60px) overrides smaller defaults
        assertEquals(
            60,
            computeSeekBarHorizontalPaddingPx(
                minPaddingPx = 48,
                defaultPaddingStartPx = 32,
                defaultPaddingEndPx = 32,
                thumbOffsetPx = 54,
                thumbIntrinsicWidthPx = 120,
            ),
        )

        // Odd intrinsic width rounds up ((97 + 1) / 2 = 49)
        assertEquals(
            49,
            computeSeekBarHorizontalPaddingPx(
                minPaddingPx = 48,
                defaultPaddingStartPx = 12,
                defaultPaddingEndPx = 12,
                thumbOffsetPx = 48,
                thumbIntrinsicWidthPx = 97,
            ),
        )

        // Small defaults and missing thumb fall back to minPaddingPx
        assertEquals(
            48,
            computeSeekBarHorizontalPaddingPx(
                minPaddingPx = 48,
                defaultPaddingStartPx = 12,
                defaultPaddingEndPx = 12,
                thumbOffsetPx = 16,
                thumbIntrinsicWidthPx = 0,
            ),
        )

        // Negative inputs are clamped safely to 0
        assertEquals(
            0,
            computeSeekBarHorizontalPaddingPx(
                minPaddingPx = -10,
                defaultPaddingStartPx = -5,
                defaultPaddingEndPx = -8,
                thumbOffsetPx = -12,
                thumbIntrinsicWidthPx = -20,
            ),
        )
    }

    @Test
    fun controlLayoutDispatchersPreservePresetsAndDelegateCustom() {
        val width = 600
        val density = 3f
        val gap = 18
        for (count in listOf(4, 8, 12, 16, 18)) {
            val hPreset = controlGridHeight(width, density, gap, count)
            assertEquals(hPreset, controlGridHeightFor(width, density, gap, count, null))
            val expected = computeControlLayout(width, hPreset + 24, density, gap, count)
            assertEquals(expected, computeControlLayoutFor(width, hPreset + 24, density, gap, count, null))
        }

        val custom = CUSTOM_TEMPLATE_RIGHT_L.config
        val hCustom = customControlGridHeight(width, density, gap, custom)
        assertEquals(hCustom, controlGridHeightFor(width, density, gap, 18, custom))
        val expectedCustom = computeCustomControlLayout(width, hCustom + 24, density, gap, custom)
        assertEquals(expectedCustom, computeControlLayoutFor(width, hCustom + 24, density, gap, 18, custom))
    }

    @Test
    fun normalizedPositionPreservesRelativePlacementAcrossFoldableAndDpiChanges() {
        // Cover screen (1080x2400, panel 480x600) placed at right-bottom corner (75% X, 90% Y)
        val coverMaxX = 1080 - 480 // 600
        val coverMaxY = 2400 - 600 // 1800
        val fracX = encodeNormalizedPosition(450, coverMaxX)
        val fracY = encodeNormalizedPosition(1620, coverMaxY)
        assertEquals(0.75f, fracX, 0.0001f)
        assertEquals(0.90f, fracY, 0.0001f)

        // Unfolded inner screen (2208x1840, panel 528x640) preserves relative 75% X, 90% Y
        val innerMaxX = 2208 - 528 // 1680
        val innerMaxY = 1840 - 640 // 1200
        assertEquals(1260, decodeNormalizedPosition(fracX, innerMaxX))
        assertEquals(1080, decodeNormalizedPosition(fracY, innerMaxY))

        // DPI change (3x -> 2x): panel shrinks proportionally, floating ball pinned to right edge (1.0f) stays right-aligned
        val rightEdgeFrac = encodeNormalizedPosition(1080 - 192, 1080 - 192)
        assertEquals(1f, rightEdgeFrac, 0.0001f)
        val newScreenMaxX = 1080 - 128
        assertEquals(newScreenMaxX, decodeNormalizedPosition(rightEdgeFrac, newScreenMaxX))

        // Center (0.5f) stays centered across foldable cover <-> inner screens
        val centerFrac = encodeNormalizedPosition(300, 600)
        assertEquals(0.5f, centerFrac, 0.0001f)
        assertEquals(840, decodeNormalizedPosition(centerFrac, 1680))
    }

    @Test
    fun normalizedPositionHandlesEdgeCasesAndInvalidInputs() {
        // Zero or negative maxTravelPx encodes to 0f and decodes to 0
        assertEquals(0f, encodeNormalizedPosition(100, 0), 0.0001f)
        assertEquals(0f, encodeNormalizedPosition(100, -50), 0.0001f)
        assertEquals(0, decodeNormalizedPosition(0.5f, 0))
        assertEquals(0, decodeNormalizedPosition(0.5f, -50))

        // Out-of-range pixel positions clamp cleanly to [0f, 1f]
        assertEquals(0f, encodeNormalizedPosition(-40, 500), 0.0001f)
        assertEquals(1f, encodeNormalizedPosition(800, 500), 0.0001f)

        // Non-finite or negative fractions return -1 sentinel
        assertEquals(-1, decodeNormalizedPosition(-1f, 1000))
        assertEquals(-1, decodeNormalizedPosition(-0.001f, 1000))
        assertEquals(-1, decodeNormalizedPosition(Float.NaN, 1000))
        assertEquals(-1, decodeNormalizedPosition(Float.POSITIVE_INFINITY, 1000))
        assertEquals(-1, decodeNormalizedPosition(Float.NEGATIVE_INFINITY, 1000))

        // Fractions > 1f clamp to maxTravelPx
        assertEquals(1000, decodeNormalizedPosition(1.5f, 1000))

        // Key helpers match exact persisted schema
        assertEquals("padXFrac_portrait", panelFracPrefKey(isLandscape = false, isY = false))
        assertEquals("padXFrac_landscape", panelFracPrefKey(isLandscape = true, isY = false))
        assertEquals("padYFrac_portrait", panelFracPrefKey(isLandscape = false, isY = true))
        assertEquals("padYFrac_landscape", panelFracPrefKey(isLandscape = true, isY = true))
        assertEquals("ballXFrac_portrait", floatingBallFracPrefKey(isLandscape = false, isY = false))
        assertEquals("ballXFrac_landscape", floatingBallFracPrefKey(isLandscape = true, isY = false))
        assertEquals("ballYFrac_portrait", floatingBallFracPrefKey(isLandscape = false, isY = true))
        assertEquals("ballYFrac_landscape", floatingBallFracPrefKey(isLandscape = true, isY = true))
    }

    @Test
    fun swipeVelocityTracksTheLastDirectionAcrossSamplingRatesAndPauses() {
        val tracker = SwipeVelocityTracker()
        listOf(100, 130, 160, 190, 220, 210, 200).forEachIndexed { i, x ->
            tracker.addMovement(i * 20L, x.toFloat(), 100f)
        }
        val (vx, vy) = tracker.computeVelocity(120L)
        assertEquals(-500f, vx, 0.1f)
        val plan = planCustomSwipe(100f, 100f, 200f, 100f, vx, vy, 2f, 1f, 1080, 1920)
        assertFalse(plan!!.isInertial)
        for (step in listOf(4L, 8L, 16L)) {
            tracker.reset()
            for (i in 0L..96L step step) tracker.addMovement(i, 100f + i.toFloat(), 10f)
            assertEquals(1000f, tracker.computeVelocity(96L).first, 0.1f)
            tracker.addMovement(210L, 260f, 10f)
            assertEquals(0f, tracker.computeVelocity(210L).first, 0f)
            tracker.addMovement(226L, 284f, 10f)
            assertEquals(1500f, tracker.computeVelocity(226L).first, 0.1f)
            assertEquals(0f, tracker.computeVelocity(307L).first, 0f)
        }
        tracker.reset()
        for (i in 0..4) tracker.addMovement(i * 10L, 10f * i, 0f)
        tracker.addMovement(50L, 25f, 0f)
        assertTrue(tracker.computeVelocity(50L).first <= 0f)
    }

    @Test
    fun longDragPreservesCornersAndReversalsWithinBudget() {
        val trail = mutableListOf<TrailPoint>()
        for (i in 0..420) {
            appendTrailPoint(trail, 100f + 4 * minOf(i, 32), 100f + 4 * maxOf(i - 32, 0), 4f)
        }
        assertTrue(TrailPoint(228f, 100f) in trail)
        assertEquals(1680f, trailLength(trail), 0.01f)
        for (i in 1..200) appendTrailPoint(trail, 228f, 1652f - 4 * i, 4f)
        assertTrue(TrailPoint(228f, 1652f) in trail)
        assertEquals(2480f, trailLength(trail), 0.01f)
        assertTrue(trail.size <= DRAG_TRAIL_MAX_POINTS)
        assertEquals(TrailPoint(100f, 100f), trail.first())
        assertEquals(TrailPoint(228f, 852f), trail.last())
    }
}
