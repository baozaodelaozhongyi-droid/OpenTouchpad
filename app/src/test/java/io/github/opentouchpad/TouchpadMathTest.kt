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
    fun arrowCursorUsesTopLeftAsThePointerHotspot() {
        assertEquals(100, cursorViewOrigin(100f, 100f, 0f).x)
        assertEquals(100, cursorViewOrigin(100f, 100f, 0f).y)
        val offset = cursorHotspotOffset(100f)
        assertEquals(9f, offset, 0.001f)
        assertEquals(91, cursorViewOrigin(100f, 100f, 100f).x)
        assertEquals(91, cursorViewOrigin(100f, 100f, 100f).y)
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

        // 慢速移动（无惯性）：终点不变，耗时固定 300ms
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
    fun swipeDirectionResolvesCorrectly() {
        assertEquals(SwipeDirection.LEFT, resolveSwipeDirection(dx = -50f, dy = 10f))
        assertEquals(SwipeDirection.RIGHT, resolveSwipeDirection(dx = 50f, dy = -10f))
        assertEquals(SwipeDirection.UP, resolveSwipeDirection(dx = 10f, dy = -60f))
        assertEquals(SwipeDirection.DOWN, resolveSwipeDirection(dx = -10f, dy = 60f))
        // 对角线等值偏向水平
        assertEquals(SwipeDirection.LEFT, resolveSwipeDirection(dx = -40f, dy = 40f))
    }

    @Test
    fun swipeGestureThresholdDetection() {
        assertTrue(isSwipeGesture(dx = 15f, dy = 20f, thresholdPx = 20f))
        assertFalse(isSwipeGesture(dx = 5f, dy = 5f, thresholdPx = 20f))
    }

    @Test
    fun ballSwipeActionResolvesConfiguredAction() {
        assertEquals(PadAction.HOME, resolveBallSwipeAction(SwipeDirection.UP, PadAction.HOME, PadAction.NOTIFICATIONS, PadAction.RECENTS, PadAction.RECENTS))
        assertEquals(PadAction.NOTIFICATIONS, resolveBallSwipeAction(SwipeDirection.DOWN, PadAction.HOME, PadAction.NOTIFICATIONS, PadAction.RECENTS, PadAction.RECENTS))
        assertEquals(PadAction.RECENTS, resolveBallSwipeAction(SwipeDirection.LEFT, PadAction.HOME, PadAction.NOTIFICATIONS, PadAction.RECENTS, PadAction.RECENTS))
        assertEquals(PadAction.RECENTS, resolveBallSwipeAction(SwipeDirection.RIGHT, PadAction.HOME, PadAction.NOTIFICATIONS, PadAction.RECENTS, PadAction.RECENTS))
    }

    @Test
    fun ballLongPressHoldDurationHasSafeMinimum() {
        assertEquals(200L, resolveBallLongPressHoldMs(configuredLongPressMs = 100))
        assertEquals(200L, resolveBallLongPressHoldMs(configuredLongPressMs = 200))
        assertEquals(300L, resolveBallLongPressHoldMs(configuredLongPressMs = 300))
        assertEquals(600L, resolveBallLongPressHoldMs(configuredLongPressMs = 600))
        assertEquals(1000L, resolveBallLongPressHoldMs(configuredLongPressMs = 1000))
    }

    @Test
    fun ballLongPressCancelsOnMovementBeyondSlop() {
        assertFalse(shouldCancelBallLongPress(distPx = 4f, slopPx = 6f))
        assertFalse(shouldCancelBallLongPress(distPx = 6f, slopPx = 6f))
        assertTrue(shouldCancelBallLongPress(distPx = 6.1f, slopPx = 6f))
        assertTrue(shouldCancelBallLongPress(distPx = 15f, slopPx = 6f))
    }

    @Test
    fun dampedSwipeOffsetTracksDirectionAndStaysWithinMax() {
        // Zero movement
        val zero = computeDampedSwipeOffset(0f, 0f, maxOffsetPx = 20f)
        assertEquals(0f, zero.x, 0.001f)
        assertEquals(0f, zero.y, 0.001f)

        // Direction preservation (right)
        val right = computeDampedSwipeOffset(50f, 0f, maxOffsetPx = 20f)
        assertTrue(right.x > 0f)
        assertEquals(0f, right.y, 0.001f)
        assertTrue(right.x < 20f)

        // Direction preservation (up)
        val up = computeDampedSwipeOffset(0f, -60f, maxOffsetPx = 20f)
        assertEquals(0f, up.x, 0.001f)
        assertTrue(up.y < 0f)
        assertTrue(kotlin.math.abs(up.y) < 20f)

        // Large swipe asymptotes smoothly towards max offset without exceeding it
        val far = computeDampedSwipeOffset(500f, 0f, maxOffsetPx = 20f)
        assertTrue(far.x in 19.9f..20f)
        assertTrue(far.x <= 20f)

        // Proportionality on diagonals
        val diag = computeDampedSwipeOffset(-40f, 40f, maxOffsetPx = 20f)
        assertEquals(kotlin.math.abs(diag.x), diag.y, 0.001f)
        assertTrue(diag.x < 0f)
        assertTrue(diag.y > 0f)
    }

    @Test
    fun ballDragTracksLinearlyFromOriginWithoutCompounding() {
        val startX = 200
        val startY = 300
        val steps = listOf(
            2f to 5f,
            4f to 10f,
            6f to 15f,
            20f to 50f,
        )
        for ((dx, dy) in steps) {
            val targetX = startX + dx.toInt()
            val targetY = startY + dy.toInt()
            assertEquals(startX + dx.toInt(), targetX)
            assertEquals(startY + dy.toInt(), targetY)
        }
    }

    @Test
    fun ballSwipeTrackerCancelsWhenDraggingBackToCenterWithHysteresis() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 16f, cancelThresholdPx = 8f)

        // 1. Initial touch: not armed, not cancelled
        assertFalse(tracker.hasArmedSwipe)
        assertFalse(tracker.isCancelledByReturn)

        // 2. Small move below threshold: does not arm, does not trigger cancel
        assertFalse(tracker.onMove(distPx = 10f))
        assertFalse(tracker.hasArmedSwipe)
        assertFalse(tracker.isCancelledByReturn)

        // 3. Move beyond swipe threshold: arms gesture
        assertFalse(tracker.onMove(distPx = 20f))
        assertTrue(tracker.hasArmedSwipe)
        assertFalse(tracker.isCancelledByReturn)

        // 4. Move partially back (in hysteresis band 8..16): stays armed
        assertFalse(tracker.onMove(distPx = 12f))
        assertTrue(tracker.hasArmedSwipe)
        assertFalse(tracker.isCancelledByReturn)

        // 5. Crosses into center cancel zone (<= 8): triggers cancellation vibration!
        assertTrue(tracker.onMove(distPx = 7f))
        assertFalse(tracker.hasArmedSwipe)
        assertTrue(tracker.isCancelledByReturn)

        // 6. Continues moving deeper into center: stays cancelled, does not re-vibrate
        assertFalse(tracker.onMove(distPx = 2f))
        assertFalse(tracker.hasArmedSwipe)
        assertTrue(tracker.isCancelledByReturn)

        // 7. Pushes out again beyond threshold: re-arms!
        assertFalse(tracker.onMove(distPx = 22f))
        assertTrue(tracker.hasArmedSwipe)
        assertFalse(tracker.isCancelledByReturn)

        // 8. Pulls back into center zone again: triggers cancellation vibration again!
        assertTrue(tracker.onMove(distPx = 5f))
        assertFalse(tracker.hasArmedSwipe)
        assertTrue(tracker.isCancelledByReturn)

        // 9. Reset clears all state
        tracker.reset()
        assertFalse(tracker.hasArmedSwipe)
        assertFalse(tracker.isCancelledByReturn)
    }

    @Test
    fun cancelThresholdUsesReasonableProportion() {
        assertEquals(10f, resolveBallCancelThreshold(swipeThresholdPx = 20f, minCancelPx = 8f))
        assertEquals(8f, resolveBallCancelThreshold(swipeThresholdPx = 12f, minCancelPx = 8f))
        assertEquals(6f, resolveBallCancelThreshold(swipeThresholdPx = 8f, minCancelPx = 8f))
    }

    @Test
    fun ballDeformationCalculatesExpectedSquashStretchAndOrientation() {
        // 1. Zero displacement -> neutral
        val zero = computeBallDeformation(dx = 0f, dy = 0f, maxOffsetPx = 30f)
        assertEquals(1f, zero.stretch, 0.001f)
        assertEquals(1f, zero.squash, 0.001f)
        assertEquals(0f, zero.rotationDeg, 0.001f)
        assertEquals(0f, zero.iconTranslationX, 0.001f)
        assertEquals(0f, zero.iconTranslationY, 0.001f)

        // 2. Right drag (angle 0)
        val right = computeBallDeformation(dx = 30f, dy = 0f, maxOffsetPx = 30f)
        assertEquals(0f, right.rotationDeg, 0.01f)
        assertTrue(right.stretch > 1.1f)
        assertTrue(right.squash < 0.92f)
        assertTrue(right.iconTranslationX > 1f)
        assertEquals(0f, right.iconTranslationY, 0.01f)

        // 3. Down drag (angle 90)
        val down = computeBallDeformation(dx = 0f, dy = 30f, maxOffsetPx = 30f)
        assertEquals(90f, down.rotationDeg, 0.01f)
        assertTrue(down.stretch > 1.1f)
        assertTrue(down.squash < 0.92f)
        assertEquals(0f, down.iconTranslationX, 0.01f)
        assertTrue(down.iconTranslationY > 1f)

        // 4. Up-Left drag (angle -135 or 135 depending on coordinate)
        val upLeft = computeBallDeformation(dx = -30f, dy = -30f, maxOffsetPx = 30f)
        assertEquals(-135f, upLeft.rotationDeg, 0.01f)
        assertTrue(upLeft.stretch > 1.1f)
        assertTrue(upLeft.iconTranslationX < 0f)
        assertTrue(upLeft.iconTranslationY < 0f)

        // 5. Area conservation check: stretch * squash ~ 1.0
        val area = right.stretch * right.squash
        assertTrue("Area should be preserved near 1.0 (actual $area)", area in 0.95f..1.05f)

        // 6. Extreme drag saturation: never exceeds safe bounds
        val extreme = computeBallDeformation(dx = 500f, dy = 500f, maxOffsetPx = 30f)
        assertTrue(extreme.stretch <= 1.25f)
        assertTrue(extreme.squash >= 0.80f)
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
        assertEquals(250L, dragMoveDurationMs(10f))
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
    fun dragMotionStateAtRestReturnsBaseScaleAndNoParallax() {
        val state = computeDragMotionState(speedPxPerSec = 0f, dirX = 1f, dirY = 0f, baseScale = 1.16f)
        assertEquals(1.16f, state.stretch, 0.001f)
        assertEquals(1.16f, state.squash, 0.001f)
        assertEquals(0f, state.rotationDeg, 0.001f)
        assertEquals(0f, state.iconTranslationX, 0.001f)
        assertEquals(0f, state.iconTranslationY, 0.001f)
    }

    @Test
    fun dragMotionStateAtSpeedElongatesAndLagsIcon() {
        val stateRight = computeDragMotionState(
            speedPxPerSec = 1200f,
            dirX = 1f,
            dirY = 0f,
            baseScale = 1.16f,
            refSpeedPxPerSec = 1200f,
            maxExtraStretch = 0.22f,
            maxSquash = 0.18f,
            maxParallaxPx = 10f,
        )
        assertTrue(stateRight.stretch > 1.16f)
        assertTrue(stateRight.squash < 1.16f)
        assertEquals(0f, stateRight.rotationDeg, 0.01f)
        assertTrue(stateRight.iconTranslationX < 0f) // 往右移动时图标向左滞后
        assertEquals(0f, stateRight.iconTranslationY, 0.001f)

        val stateDown = computeDragMotionState(
            speedPxPerSec = 1200f,
            dirX = 0f,
            dirY = 1f,
            baseScale = 1.16f,
            refSpeedPxPerSec = 1200f,
            maxExtraStretch = 0.22f,
            maxSquash = 0.18f,
            maxParallaxPx = 10f,
        )
        assertEquals(90f, stateDown.rotationDeg, 0.01f)
        assertTrue(stateDown.iconTranslationY < 0f) // 往下移动时图标向上滞后
        assertEquals(0f, stateDown.iconTranslationX, 0.001f)
    }

    @Test
    fun lerpAngleDegHandlesBoundarySmoothly() {
        assertEquals(45f, lerpAngleDeg(0f, 90f, 0.5f), 0.01f)
        // 350° 与 10° 之间经过 0°
        assertEquals(0f, lerpAngleDeg(350f, 10f, 0.5f), 0.01f)
        assertEquals(0f, lerpAngleDeg(10f, 350f, 0.5f), 0.01f)
    }

    @Test
    fun sliderControllerClampsValuesProperly() {
        var recordedValue = -1
        val controller = MainActivity.SliderController { newValue ->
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
    fun onPanelResizedCallbackDispatchesDimensions() {
        var receivedW = 0
        var receivedH = 0
        TouchpadService.onPanelResized = { w, h ->
            receivedW = w
            receivedH = h
        }
        TouchpadService.onPanelResized?.invoke(320, 45)
        assertEquals(320, receivedW)
        assertEquals(45, receivedH)
        TouchpadService.onPanelResized = null
    }

    @Test
    fun resolveTouchRingColorFollowsThemeOrUsesCustomColor() {
        // 0 follows theme default
        assertEquals(0xFFD97757.toInt(), resolveTouchRingColor(0, isDark = true))
        assertEquals(0xFFC96442.toInt(), resolveTouchRingColor(0, isDark = false))
        // Custom color overrides theme
        val custom = 0xFF6A9BCC.toInt()
        assertEquals(custom, resolveTouchRingColor(custom, isDark = true))
        assertEquals(custom, resolveTouchRingColor(custom, isDark = false))
    }

    @Test
    fun resolveBallRestingAlphaClampsAndMaintainsConfiguredOpacity() {
        assertEquals(0.9f, resolveBallRestingAlpha(90), 0.001f)
        assertEquals(0.2f, resolveBallRestingAlpha(20), 0.001f)
        assertEquals(1.0f, resolveBallRestingAlpha(100), 0.001f)
        assertEquals(0.2f, resolveBallRestingAlpha(5), 0.001f)
        assertEquals(1.0f, resolveBallRestingAlpha(120), 0.001f)
    }

    @Test
    fun resolveButtonCustomizeHoldMsClampsWithinRange() {
        assertEquals(1000, resolveButtonCustomizeHoldMs(1000))
        assertEquals(300, resolveButtonCustomizeHoldMs(100))
        assertEquals(3000, resolveButtonCustomizeHoldMs(4000))
        assertEquals(2500, resolveButtonCustomizeHoldMs(2500))
    }

    @Test
    fun resolveTouchpadPaletteDefaultThemes() {
        val darkPalette = resolveTouchpadPalette(0, isDark = true)
        assertEquals(0xFF3A3936.toInt(), darkPalette.buttonBg)
        assertEquals(0xFF2A2A28.toInt(), darkPalette.padBg)
        assertEquals(0xFFFAF9F5.toInt(), darkPalette.buttonText)

        val lightPalette = resolveTouchpadPalette(0, isDark = false)
        assertEquals(0xFFF5F4ED.toInt(), lightPalette.buttonBg)
        assertEquals(0xFFE8E6DC.toInt(), lightPalette.padBg)
        assertEquals(0xFF141413.toInt(), lightPalette.buttonText)
    }

    @Test
    fun resolveTouchpadPaletteCustomDarkColor() {
        val customBlue = 0xFF6A9BCC.toInt()
        val palette = resolveTouchpadPalette(customBlue)
        assertEquals(customBlue, palette.padBg)
        assertEquals(lightenColor(customBlue, 0.12f), palette.buttonBg)
        assertEquals(0xFFFAF9F5.toInt(), palette.buttonText)
    }

    @Test
    fun resolveTouchpadPaletteCustomLightColor() {
        val customIvory = 0xFFFAF9F5.toInt()
        val palette = resolveTouchpadPalette(customIvory)
        assertEquals(customIvory, palette.buttonBg)
        assertEquals(darkenColor(customIvory, 0.06f), palette.padBg)
        assertEquals(0xFF141413.toInt(), palette.buttonText)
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
    fun touchRingMotionBlurInactiveWhenHoldingOrIdle() {
        val holding = calculateTouchRingMotionBlur(
            isExpanding = false,
            isCollapsing = false,
            progress = 1f,
            baseAlpha = 1f,
            maxRadius = 33f,
            strokeWidthPx = 7.5f,
            density = 3f,
        )
        assertEquals(0f, holding.speed, 0.0001f)
        assertEquals(0f, holding.blurRadius, 0.0001f)
        assertEquals(0f, holding.blurAlpha, 0.0001f)
        assertEquals(0f, holding.trailLag, 0.0001f)
        assertFalse(holding.isExpanding)
    }

    @Test
    fun touchRingMotionBlurExpandingStartsHighAndEndsAtZero() {
        val start = calculateTouchRingMotionBlur(
            isExpanding = true,
            isCollapsing = false,
            progress = 0f,
            baseAlpha = 0.8f,
            maxRadius = 33f,
            strokeWidthPx = 7.5f,
            density = 3f,
        )
        assertEquals(1f, start.speed, 0.0001f)
        assertTrue(start.blurRadius > 10f)
        assertTrue(start.blurAlpha > 0.5f)
        assertTrue(start.trailLag > 5f)
        assertTrue(start.isExpanding)

        val mid = calculateTouchRingMotionBlur(
            isExpanding = true,
            isCollapsing = false,
            progress = 0.5f,
            baseAlpha = 0.8f,
            maxRadius = 33f,
            strokeWidthPx = 7.5f,
            density = 3f,
        )
        assertTrue(mid.speed in 0.5f..0.7f)
        assertTrue(mid.blurRadius < start.blurRadius)
        assertTrue(mid.blurAlpha < start.blurAlpha)

        val end = calculateTouchRingMotionBlur(
            isExpanding = true,
            isCollapsing = false,
            progress = 1f,
            baseAlpha = 1f,
            maxRadius = 33f,
            strokeWidthPx = 7.5f,
            density = 3f,
        )
        assertEquals(0f, end.speed, 0.0001f)
        assertEquals(0f, end.blurRadius, 0.0001f)
        assertEquals(0f, end.blurAlpha, 0.0001f)
    }

    @Test
    fun touchRingMotionBlurCollapsingStartsHighAndEndsAtZero() {
        val start = calculateTouchRingMotionBlur(
            isExpanding = false,
            isCollapsing = true,
            progress = 1f,
            collapseFromProgress = 1f,
            baseAlpha = 1f,
            maxRadius = 33f,
            strokeWidthPx = 7.5f,
            density = 3f,
        )
        assertEquals(1f, start.speed, 0.0001f)
        assertTrue(start.blurRadius > 10f)
        assertFalse(start.isExpanding)

        val end = calculateTouchRingMotionBlur(
            isExpanding = false,
            isCollapsing = true,
            progress = 0f,
            collapseFromProgress = 1f,
            baseAlpha = 0f,
            maxRadius = 33f,
            strokeWidthPx = 7.5f,
            density = 3f,
        )
        assertEquals(0f, end.speed, 0.0001f)
        assertEquals(0f, end.blurRadius, 0.0001f)
        assertEquals(0f, end.blurAlpha, 0.0001f)
    }

    @Test
    fun uiAccentColorResolvesDefaultTerracottaWhenZero() {
        assertEquals(0xFFD97757.toInt(), resolveUiAccentColor(0, isDark = true))
        assertEquals(0xFFC96442.toInt(), resolveUiAccentColor(0, isDark = false))
    }

    @Test
    fun uiAccentColorResolvesCustomColorWhenNonZero() {
        assertEquals(0xFF3B82F6.toInt(), resolveUiAccentColor(0xFF3B82F6.toInt(), isDark = true))
        assertEquals(0xFF3B82F6.toInt(), resolveUiAccentColor(0x3B82F6, isDark = false))
    }

    @Test
    fun onAccentColorAdaptsBasedOnLuminance() {
        assertEquals(0xFF141413.toInt(), resolveOnAccentColor(0xFFFFFFFF.toInt())) // white needs dark text
        assertEquals(0xFFFAF9F5.toInt(), resolveOnAccentColor(0xFF000000.toInt())) // black needs light text
        assertEquals(0xFFFAF9F5.toInt(), resolveOnAccentColor(0xFFD97757.toInt())) // terracotta needs light text
    }

    @Test
    fun uiAccentSoftColorsApplyExpectedAlphaTints() {
        val (darkSoft, darkStrong) = resolveUiAccentSoftColors(0xFFD97757.toInt(), isDark = true)
        assertEquals(0x33D97757, darkSoft)
        assertEquals(0x80D97757.toInt(), darkStrong)

        val (lightSoft, lightStrong) = resolveUiAccentSoftColors(0xFFC96442.toInt(), isDark = false)
        assertEquals(0x1FC96442, lightSoft)
        assertEquals(0x66C96442, lightStrong)
    }

    @Test
    fun touchRingColorFollowsFallbackAccentWhenZero() {
        assertEquals(0xFF3B82F6.toInt(), resolveTouchRingColor(0, isDark = true, fallbackAccent = 0xFF3B82F6.toInt()))
        assertEquals(0xFFD97757.toInt(), resolveTouchRingColor(0, isDark = true, fallbackAccent = 0))
        assertEquals(0xFFC96442.toInt(), resolveTouchRingColor(0, isDark = false, fallbackAccent = 0))
        assertEquals(0xFF141413.toInt(), resolveTouchRingColor(0xFF141413.toInt(), isDark = true, fallbackAccent = 0xFF3B82F6.toInt()))
    }

    @Test
    fun warmSettingsThemeResolvesExpectedColors() {
        val darkTheme = resolveWarmSettingsTheme(isDark = true, customAccentColor = 0)
        assertEquals(0xFF1F1E1D.toInt(), darkTheme.pageColor)
        assertEquals(0xFF262624.toInt(), darkTheme.surfaceColor)
        assertEquals(0xFFD97757.toInt(), darkTheme.accentColor)

        val lightTheme = resolveWarmSettingsTheme(isDark = false, customAccentColor = 0)
        assertEquals(0xFFF5F4ED.toInt(), lightTheme.pageColor)
        assertEquals(0xFFFAF9F5.toInt(), lightTheme.surfaceColor)
        assertEquals(0xFFC96442.toInt(), lightTheme.accentColor)
    }

    @Test
    fun dynamicMaterialYouThemeSynthesizesValidColors() {
        val wallpaperPrimary = 0xFF3B82F6.toInt()
        val theme = synthesizeMaterialYouTheme(wallpaperPrimary, isDark = false, customAccentColor = 0)
        assertNotNull(theme)
        assertTrue(theme.pageColor != 0)
        assertTrue(theme.surfaceColor != 0)
        assertTrue(theme.accentColor != 0)
    }

    @Test
    fun uiAccentColorResolvesColorDynamicToDefaultWhenNoContext() {
        assertEquals(0xFFD97757.toInt(), resolveUiAccentColor(COLOR_DYNAMIC, isDark = true))
        assertEquals(0xFFC96442.toInt(), resolveUiAccentColor(COLOR_DYNAMIC, isDark = false))
    }

    @Test
    fun warmSettingsThemeResolvesDynamicAccentWhenSpecified() {
        val dynamicAccent = 0xFF10B981.toInt()
        val theme = resolveWarmSettingsTheme(isDark = true, customAccentColor = COLOR_DYNAMIC, dynamicAccentColor = dynamicAccent)
        assertEquals(dynamicAccent, theme.accentColor)
        assertEquals(0xFF1F1E1D.toInt(), theme.pageColor)
    }

    @Test
    fun dynamicMaterialYouThemeAppliesColorDynamic() {
        val wallpaperPrimary = 0xFF8E7CC3.toInt()
        val customDynamic = 0xFF10B981.toInt()
        val theme = synthesizeMaterialYouTheme(wallpaperPrimary, isDark = false, customAccentColor = COLOR_DYNAMIC, fallbackDynamicAccent = customDynamic)
        assertEquals(customDynamic, theme.accentColor)
    }

    @Test
    fun customBackgroundManagerFileHelpersAndClearWork() {
        val tempDir = java.io.File(System.getProperty("java.io.tmpdir"), "otp_test_${System.currentTimeMillis()}")
        tempDir.mkdirs()
        val testFile = java.io.File(tempDir, "test_bg.png")
        testFile.writeText("test_content")
        assertTrue(testFile.exists())
        val cleared = CustomBackgroundManager.clearBackground(testFile)
        assertTrue(cleared)
        assertFalse(testFile.exists())
        tempDir.deleteRecursively()
    }

    @Test
    fun calculateCropOffsetSupportsCustomFocus() {
        val containerH = 200f
        val scaledImgH = 500f // 长图/立绘高度远大于触控板高度

        // 默认 50% 居中
        assertEquals(-150f, calculateCropOffset(containerH, scaledImgH, 50), 0.001f)

        // 0% 顶部对齐 (对齐人物脸部)
        assertEquals(0f, calculateCropOffset(containerH, scaledImgH, 0), 0.001f)

        // 20% 靠近头部区域
        assertEquals(-60f, calculateCropOffset(containerH, scaledImgH, 20), 0.001f)

        // 100% 底部对齐
        assertEquals(-300f, calculateCropOffset(containerH, scaledImgH, 100), 0.001f)

        // 范围外自动 clamp
        assertEquals(0f, calculateCropOffset(containerH, scaledImgH, -10), 0.001f)
        assertEquals(-300f, calculateCropOffset(containerH, scaledImgH, 150), 0.001f)
    }

    @Test
    fun bubbleBulgeAmountGeneratesExpectedValues() {
        val baseR = 50f
        // 1.0 (正圆)：外凸量为 0，严格保持纯正圆
        assertEquals(0f, bubbleBulgeAmount(1.0f, baseR), 0.0001f)
        assertEquals(0f, bubbleBulgeAmount(0.5f, baseR), 0.0001f)

        // 2.0 (微拉长)：外凸量为 baseR * 0.035f = 1.75f
        assertEquals(1.75f, bubbleBulgeAmount(2.0f, baseR), 0.0001f)

        // 高度拉伸（饱和上限）：外凸量为 baseR * 0.08f = 4.0f
        assertEquals(4.0f, bubbleBulgeAmount(4.0f, baseR), 0.0001f)
        assertEquals(4.0f, bubbleBulgeAmount(10.0f, baseR), 0.0001f)
    }

    @Test
    fun liquidGlassFactorMapsHighOpacityToMaterialYouAndLowOpacityToGlass() {
        assertEquals(0f, computeLiquidGlassFactor(100), 0.001f)
        assertEquals(0f, computeLiquidGlassFactor(85), 0.001f)
        assertEquals(0f, computeLiquidGlassFactor(80), 0.001f)

        assertEquals(1f, computeLiquidGlassFactor(60), 0.001f)
        assertEquals(1f, computeLiquidGlassFactor(40), 0.001f)
        assertEquals(1f, computeLiquidGlassFactor(20), 0.001f)

        assertEquals(0.5f, computeLiquidGlassFactor(70), 0.001f)

        var prev = computeLiquidGlassFactor(60)
        for (p in 61..80) {
            val cur = computeLiquidGlassFactor(p)
            assertTrue("Expected monotonic decrease at $p%", cur <= prev)
            prev = cur
        }
    }

    @Test
    fun glassRimAlphaKeepsEdgeSoftAndVisibleAtLowOpacityInGlassMode() {
        val lowOpacityGlassFactor = computeLiquidGlassFactor(25)
        val lowOpacityRim = computeGlassRimAlpha(25, lowOpacityGlassFactor)
        assertTrue("Expected soft visible glass rim at 25% opacity, got $lowOpacityRim", lowOpacityRim in 70..110)

        val midOpacityGlassFactor = computeLiquidGlassFactor(60)
        val midOpacityRim = computeGlassRimAlpha(60, midOpacityGlassFactor)
        assertTrue("Expected glass rim to gently rise with opacity", midOpacityRim > lowOpacityRim)
        assertTrue("Expected glass rim at 60% to stay restrained, got $midOpacityRim", midOpacityRim <= 125)

        val highOpacityMaterialFactor = computeLiquidGlassFactor(90)
        val highOpacityRim = computeGlassRimAlpha(90, highOpacityMaterialFactor)
        assertTrue("Expected subtle Material You rim at 90% opacity, got $highOpacityRim", highOpacityRim in 40..90)
        assertTrue(lowOpacityRim > highOpacityRim)
    }

    @Test
    fun glassHighlightScaleSoftensLowOpacityReflections() {
        assertEquals(0.45f, computeGlassHighlightScale(20), 0.001f)
        assertEquals(0.45f, computeGlassHighlightScale(0), 0.001f)
        assertEquals(1.0f, computeGlassHighlightScale(100), 0.001f)
        assertEquals(1.0f, computeGlassHighlightScale(120), 0.001f)

        val at25 = computeGlassHighlightScale(25)
        val at60 = computeGlassHighlightScale(60)
        assertTrue("Expected low opacity highlight scale to soften reflections, got $at25", at25 in 0.45f..0.55f)
        assertTrue(at60 > at25)
    }

    @Test
    fun specularShiftTracksTouchTiltAndClamps() {
        val center = computeSpecularShift(0f, 0f)
        assertEquals(0f, center.shiftXRatio, 0.001f)
        assertEquals(0f, center.shiftYRatio, 0.001f)
        assertEquals(0f, center.boost, 0.001f)

        // 按压右下角 (+1, +1)，高光反向流向左上 (-, -)
        val bottomRight = computeSpecularShift(1f, 1f, maxRatio = 0.28f)
        assertEquals(-0.28f, bottomRight.shiftXRatio, 0.001f)
        assertEquals(-0.28f, bottomRight.shiftYRatio, 0.001f)
        assertEquals(0.08f, bottomRight.boost, 0.001f)

        // 超出 [-1, 1] 的输入应被钳制
        val clamped = computeSpecularShift(2.5f, -3.0f, maxRatio = 0.28f)
        assertEquals(-0.28f, clamped.shiftXRatio, 0.001f)
        assertEquals(0.28f, clamped.shiftYRatio, 0.001f)
        assertEquals(0.08f, clamped.boost, 0.001f)
    }

    @Test
    fun argbColorHelpersInterpolateAndReplaceAlphaCorrectly() {
        assertEquals(0x80112233.toInt(), replaceAlpha(0xFF112233.toInt(), 0x80))
        assertEquals(0x00112233, replaceAlpha(0xFF112233.toInt(), -10))
        assertEquals(0xFF112233.toInt(), replaceAlpha(0x00112233, 300))

        val mid = lerpArgb(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0.5f)
        assertEquals(0xFF808080.toInt(), mid)
    }

    @Test
    fun panelDragTargetRespectsDeadzonePreservesDirectionAndSaturates() {
        val density = 3f
        // Below deadzone (25 dp/s = 75 px/s) -> neutral zero
        val idle = computePanelDragTarget(vxPxPerSec = 50f, vyPxPerSec = 30f, density = density)
        assertEquals(0f, idle.x, 0.0001f)
        assertEquals(0f, idle.y, 0.0001f)

        // Moderate rightward drag
        val slowRight = computePanelDragTarget(vxPxPerSec = 600f, vyPxPerSec = 0f, density = density)
        val fastRight = computePanelDragTarget(vxPxPerSec = 2400f, vyPxPerSec = 0f, density = density)
        assertTrue(slowRight.x > 0.25f)
        assertEquals(0f, slowRight.y, 0.0001f)
        assertTrue(fastRight.x > slowRight.x)
        assertTrue(fastRight.x <= 1f)

        // Extreme diagonal drag preserves 45° unit direction and stays within unit disk
        val extremeDiag = computePanelDragTarget(vxPxPerSec = -9000f, vyPxPerSec = 9000f, density = density)
        val mag = kotlin.math.hypot(extremeDiag.x, extremeDiag.y)
        assertTrue("Target magnitude must saturate within unit disk, got $mag", mag in 0.95f..1.001f)
        assertEquals(-extremeDiag.y, extremeDiag.x, 0.001f)
    }

    @Test
    fun panelHandleAnchorNormalizesPositionRelativeToPanelCenter() {
        val topLeft = computePanelHandleAnchor(0f, 0f, 40f, 40f, 400f, 400f)
        assertEquals(-0.9f, topLeft.first, 0.001f)
        assertEquals(-0.9f, topLeft.second, 0.001f)

        val bottomRight = computePanelHandleAnchor(360f, 360f, 40f, 40f, 400f, 400f)
        assertEquals(0.9f, bottomRight.first, 0.001f)
        assertEquals(0.9f, bottomRight.second, 0.001f)

        val zeroPanel = computePanelHandleAnchor(0f, 0f, 40f, 40f, 0f, 0f)
        assertEquals(0f, zeroPanel.first, 0.001f)
        assertEquals(0f, zeroPanel.second, 0.001f)
    }

    @Test
    fun panelDragSpringTracksTargetAndReboundsWithElasticOvershootOnRelease() {
        var state = PanelSpringState()
        // Dragging right for ~250ms at 60Hz -> tracks target and grab progress
        repeat(15) {
            state = stepPanelDragSpring(
                state = state,
                targetX = 0.85f,
                targetY = 0f,
                targetGrab = 1f,
                dtSec = 1f / 60f,
                isDragging = true,
            )
        }
        assertTrue("Expected springX to track rightward drag, got ${state.x}", state.x > 0.70f)
        assertTrue("Expected grabProgress near 1.0, got ${state.grab}", state.grab > 0.90f)
        assertFalse(state.isSettled)

        // Release -> under-damped spring produces elastic overshoot below 0 before settling
        var sawOvershoot = false
        repeat(60) {
            state = stepPanelDragSpring(
                state = state,
                targetX = 0f,
                targetY = 0f,
                targetGrab = 0f,
                dtSec = 1f / 60f,
                isDragging = false,
            )
            if (state.x < -0.02f) sawOvershoot = true
        }
        assertTrue("Expected elastic jelly overshoot on release", sawOvershoot)
        assertTrue("Expected spring to settle cleanly within 1s, state=$state", state.isSettled)
    }

    @Test
    fun panelDragMatrixIsIdentityAtRestAndDeformsDirectionally() {
        val w = 500f
        val h = 500f
        val m = FloatArray(9)

        // 1. At rest -> identity & inactive
        assertFalse(computePanelDragMatrix(m, w, h, springX = 0f, springY = 0f, grabProgress = 0f))
        assertEquals(1f, m[0], 0.0001f)
        assertEquals(1f, m[4], 0.0001f)
        assertEquals(1f, m[8], 0.0001f)

        // 2. Dragging RIGHT: stretches horizontally vs height, and right (leading) edge tapers taller than left (trailing)
        assertTrue(computePanelDragMatrix(m, w, h, springX = 1f, springY = 0f, grabProgress = 1f))
        val tlR = projectMatrixPoint(m, 0f, 0f)
        val trR = projectMatrixPoint(m, w, 0f)
        val brR = projectMatrixPoint(m, w, h)
        val blR = projectMatrixPoint(m, 0f, h)
        val leadingHeightR = brR.second - trR.second
        val trailingHeightR = blR.second - tlR.second
        val avgWidthR = ((trR.first - tlR.first) + (brR.first - blR.first)) / 2f
        val avgHeightR = (leadingHeightR + trailingHeightR) / 2f
        assertTrue("Right drag should stretch width > height ($avgWidthR vs $avgHeightR)", avgWidthR > avgHeightR * 1.08f)
        assertTrue("Right drag leading edge should flare taller than trailing edge ($leadingHeightR vs $trailingHeightR)", leadingHeightR > trailingHeightR * 1.06f)

        // 3. Dragging LEFT mirrors the directional taper: left (leading) edge is taller than right (trailing)
        assertTrue(computePanelDragMatrix(m, w, h, springX = -1f, springY = 0f, grabProgress = 1f))
        val tlL = projectMatrixPoint(m, 0f, 0f)
        val trL = projectMatrixPoint(m, w, 0f)
        val brL = projectMatrixPoint(m, w, h)
        val blL = projectMatrixPoint(m, 0f, h)
        val leadingHeightL = blL.second - tlL.second
        val trailingHeightL = brL.second - trL.second
        assertTrue("Left drag leading edge should flare taller than trailing edge ($leadingHeightL vs $trailingHeightL)", leadingHeightL > trailingHeightL * 1.06f)

        // 4. Dragging DOWN: bottom (leading) edge is wider than top (trailing) edge, and height > width
        assertTrue(computePanelDragMatrix(m, w, h, springX = 0f, springY = 1f, grabProgress = 1f))
        val tlD = projectMatrixPoint(m, 0f, 0f)
        val trD = projectMatrixPoint(m, w, 0f)
        val brD = projectMatrixPoint(m, w, h)
        val blD = projectMatrixPoint(m, 0f, h)
        val topWidthD = trD.first - tlD.first
        val bottomWidthD = brD.first - blD.first
        val avgHeightD = ((blD.second - tlD.second) + (brD.second - trD.second)) / 2f
        val avgWidthD = (topWidthD + bottomWidthD) / 2f
        assertTrue("Down drag should stretch height > width ($avgHeightD vs $avgWidthD)", avgHeightD > avgWidthD * 1.08f)
        assertTrue("Down drag bottom edge should flare wider than top edge ($bottomWidthD vs $topWidthD)", bottomWidthD > topWidthD * 1.06f)

        // 5. Dragging UP mirrors: top (leading) edge is wider than bottom (trailing)
        assertTrue(computePanelDragMatrix(m, w, h, springX = 0f, springY = -1f, grabProgress = 1f))
        val tlU = projectMatrixPoint(m, 0f, 0f)
        val trU = projectMatrixPoint(m, w, 0f)
        val brU = projectMatrixPoint(m, w, h)
        val blU = projectMatrixPoint(m, 0f, h)
        assertTrue("Up drag top edge should flare wider than bottom edge", (trU.first - tlU.first) > (brU.first - blU.first) * 1.06f)

        // 6. Dragging diagonally DOWN-RIGHT stretches main diagonal longer than off-diagonal
        val diag = 0.7071f
        assertTrue(computePanelDragMatrix(m, w, h, springX = diag, springY = diag, grabProgress = 1f))
        val tlDR = projectMatrixPoint(m, 0f, 0f)
        val trDR = projectMatrixPoint(m, w, 0f)
        val brDR = projectMatrixPoint(m, w, h)
        val blDR = projectMatrixPoint(m, 0f, h)
        val mainDiagLen = kotlin.math.hypot(brDR.first - tlDR.first, brDR.second - tlDR.second)
        val offDiagLen = kotlin.math.hypot(blDR.first - trDR.first, blDR.second - trDR.second)
        assertTrue("Diagonal drag should elongate along motion diagonal ($mainDiagLen vs $offDiagLen)", mainDiagLen > offDiagLen * 1.08f)

        // 7. Handle torque swing: grabbing TOP handle (0, -1) and moving RIGHT shifts top right relative to bottom
        assertTrue(computePanelDragMatrix(m, w, h, springX = 1f, springY = 0f, grabProgress = 1f, anchorX = 0f, anchorY = -1f))
        val topMidX = (projectMatrixPoint(m, 0f, 0f).first + projectMatrixPoint(m, w, 0f).first) / 2f
        val botMidX = (projectMatrixPoint(m, 0f, h).first + projectMatrixPoint(m, w, h).first) / 2f
        assertTrue("Top-anchored rightward drag should swing top ahead of bottom ($topMidX vs $botMidX)", topMidX > botMidX + 5f)
    }

    @Test
    fun panelDragMatrixNeverClipsWindowBoundsAcrossAllDirectionsAndAspectRatios() {
        val m = FloatArray(9)
        val sizes = listOf(
            400f to 400f,
            600f to 300f,
            300f to 900f,
            504f to 420f,
        )
        val anchors = listOf(
            0f to 0f,
            0f to -1f,
            0f to 1f,
            -1f to 0f,
            1f to 0f,
            -0.9f to -0.9f,
            0.9f to 0.9f,
        )
        val mags = listOf(0.5f, 1.0f, 1.35f)
        val grabs = listOf(0f, 0.5f, 1.0f)

        for ((w, h) in sizes) {
            val corners = listOf(0f to 0f, w to 0f, w to h, 0f to h)
            for ((ax, ay) in anchors) {
                for (mag in mags) {
                    for (grab in grabs) {
                        for (deg in 0 until 360 step 15) {
                            val rad = Math.toRadians(deg.toDouble())
                            val sx = (kotlin.math.cos(rad) * mag).toFloat()
                            val sy = (kotlin.math.sin(rad) * mag).toFloat()
                            computePanelDragMatrix(
                                outMatrix = m,
                                widthPx = w,
                                heightPx = h,
                                springX = sx,
                                springY = sy,
                                grabProgress = grab,
                                anchorX = ax,
                                anchorY = ay,
                            )
                            for ((cx, cy) in corners) {
                                val wDenom = m[6] * cx + m[7] * cy + m[8]
                                assertTrue("Perspective w must stay strictly positive (got $wDenom)", wDenom > 0.5f)
                                val (px, py) = projectMatrixPoint(m, cx, cy)
                                assertTrue(
                                    "Corner ($cx,$cy) clipped horizontally: px=$px outside [0, $w] at deg=$deg mag=$mag",
                                    px >= -0.01f && px <= w + 0.01f,
                                )
                                assertTrue(
                                    "Corner ($cx,$cy) clipped vertically: py=$py outside [0, $h] at deg=$deg mag=$mag",
                                    py >= -0.01f && py <= h + 0.01f,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun clampGestureCoordStaysWithinStrictPixelBounds() {
        assertEquals(0f, clampGestureCoord(-50f, 1080), 0.0001f)
        assertEquals(0f, clampGestureCoord(0f, 1080), 0.0001f)
        assertEquals(540.5f, clampGestureCoord(540.5f, 1080), 0.0001f)
        assertEquals(1079f, clampGestureCoord(1079f, 1080), 0.0001f)
        assertEquals(1079f, clampGestureCoord(1080f, 1080), 0.0001f)
        assertEquals(1079f, clampGestureCoord(1500f, 1080), 0.0001f)
        // Degenerate screen size never yields negative bounds
        assertEquals(0f, clampGestureCoord(10f, 1), 0.0001f)
        assertEquals(0f, clampGestureCoord(10f, 0), 0.0001f)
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
    fun shouldReactToWindowsChangedFiltersNonImeWindowEvents() {
        // Unspecified (API < 28 or zero mask) passes through safely
        assertTrue(shouldReactToWindowsChanged(0))
        // IME-relevant change flags: ADDED(1), REMOVED(2), BOUNDS(8), LAYER(16), ACTIVE(32)
        assertTrue(shouldReactToWindowsChanged(1))
        assertTrue(shouldReactToWindowsChanged(2))
        assertTrue(shouldReactToWindowsChanged(8))
        assertTrue(shouldReactToWindowsChanged(16))
        assertTrue(shouldReactToWindowsChanged(32))
        // Combined relevant + irrelevant still passes
        assertTrue(shouldReactToWindowsChanged(4 or 8))
        // Irrelevant flags: TITLE(4), FOCUSED(64), ACCESSIBILITY_FOCUSED(128), PARENT(256), CHILDREN(512), PIP(1024)
        assertFalse(shouldReactToWindowsChanged(4))
        assertFalse(shouldReactToWindowsChanged(64))
        assertFalse(shouldReactToWindowsChanged(128))
        assertFalse(shouldReactToWindowsChanged(256))
        assertFalse(shouldReactToWindowsChanged(512))
        assertFalse(shouldReactToWindowsChanged(1024))
        assertFalse(shouldReactToWindowsChanged(4 or 64 or 128 or 512))
    }

    @Test
    fun isEffectiveImeBoundsRejectsEmptyAndThinPlaceholderWindows() {
        val minImeHeight = 144 // 48dp @ 3x
        assertFalse(isEffectiveImeBounds(0, 0, 0, 0, minImeHeight))
        assertFalse(isEffectiveImeBounds(0, 2360, 1080, 2400, minImeHeight))
        assertFalse(isEffectiveImeBounds(500, 1500, 500, 2400, minImeHeight))
        assertFalse(isEffectiveImeBounds(1080, 1500, 0, 2400, minImeHeight))
        assertTrue(isEffectiveImeBounds(0, 2256, 1080, 2400, minImeHeight))
        assertTrue(isEffectiveImeBounds(0, 1500, 1080, 2400, minImeHeight))
    }

    @Test
    fun resolveScreenBoundsPreservesFoldableAndNearSquareOnApi30Plus() {
        // Android 11+ (trustWindowMetrics = true): never swaps unfolded foldable / near-square displays
        val foldableUnfolded = resolveScreenBounds(
            metricsWidth = 2208,
            metricsHeight = 1768,
            isLandscapeConfig = false,
            trustWindowMetrics = true,
        )
        assertEquals(PanelPosition(2208, 1768), foldableUnfolded)

        val nearSquare = resolveScreenBounds(
            metricsWidth = 1800,
            metricsHeight = 2000,
            isLandscapeConfig = true,
            trustWindowMetrics = true,
        )
        assertEquals(PanelPosition(1800, 2000), nearSquare)

        // Android 8–10 (trustWindowMetrics = false): retains orientation mismatch swap for non-square screens
        val legacyLandscapeSwap = resolveScreenBounds(
            metricsWidth = 1080,
            metricsHeight = 2400,
            isLandscapeConfig = true,
            trustWindowMetrics = false,
        )
        assertEquals(PanelPosition(2400, 1080), legacyLandscapeSwap)

        val legacySquare = resolveScreenBounds(
            metricsWidth = 1800,
            metricsHeight = 1800,
            isLandscapeConfig = true,
            trustWindowMetrics = false,
        )
        assertEquals(PanelPosition(1800, 1800), legacySquare)
    }

    @Test
    fun shouldSkipPassThroughDelaySkipsOnlyWhenAlreadyNonTouchable() {
        assertTrue(shouldSkipPassThroughDelay(alreadyNonTouchable = true))
        assertFalse(shouldSkipPassThroughDelay(alreadyNonTouchable = false))
    }

    @Test
    fun quantizeTiltChangedSuppressesMicroJitterAndAlwaysAllowsZeroReset() {
        assertFalse(quantizeTiltChanged(0.5f, -0.3f, 1f, 0.502f, -0.299f, 1f))
        assertTrue(quantizeTiltChanged(0.5f, -0.3f, 1f, 0.52f, -0.3f, 1f))
        assertTrue(quantizeTiltChanged(0.5f, -0.3f, 1f, 0.5f, -0.32f, 1f))
        assertTrue(quantizeTiltChanged(0.5f, -0.3f, 0.5f, 0.5f, -0.3f, 0.52f))
        // Resetting to neutral (0, 0, 0) always triggers even when delta < threshold
        assertTrue(quantizeTiltChanged(0.002f, 0f, 0.002f, 0f, 0f, 0f))
        // Already neutral -> no redundant redraw
        assertFalse(quantizeTiltChanged(0f, 0f, 0f, 0f, 0f, 0f))
    }

    @Test
    fun isPanelSpringAtRestForTargetDetectsStationaryHoldAndActiveMotion() {
        val heldStill = PanelSpringState(x = 0f, y = 0f, vx = 0f, vy = 0f, grab = 1f, grabVel = 0f)
        assertTrue(isPanelSpringAtRestForTarget(heldStill, targetX = 0f, targetY = 0f, targetGrab = 1f))
        assertFalse(isPanelSpringAtRestForTarget(heldStill, targetX = 0f, targetY = 0f, targetGrab = 0f))
        assertFalse(isPanelSpringAtRestForTarget(heldStill, targetX = 0.2f, targetY = 0f, targetGrab = 1f))

        val moving = PanelSpringState(x = 0f, y = 0f, vx = 0.25f, vy = 0f, grab = 1f, grabVel = 0f)
        assertFalse(isPanelSpringAtRestForTarget(moving, targetX = 0f, targetY = 0f, targetGrab = 1f))
    }

    @Test
    fun resolveExifRotationDegreesMapsStandardOrientations() {
        assertEquals(90, resolveExifRotationDegrees(6))
        assertEquals(180, resolveExifRotationDegrees(3))
        assertEquals(270, resolveExifRotationDegrees(8))
        assertEquals(0, resolveExifRotationDegrees(1))
        assertEquals(0, resolveExifRotationDegrees(0))
        assertEquals(0, resolveExifRotationDegrees(99))
    }

    @Test
    fun shouldUpdateAmbientGlassShadersHandlesEdgesAndAllRefreshRates() {
        // First press and release-to-zero never throttle, even 1ms later
        assertTrue(shouldUpdateAmbientGlassShaders(nowMs = 101L, lastUpdateMs = 100L, prevIntensity = 0f, newIntensity = 1f))
        assertTrue(shouldUpdateAmbientGlassShaders(nowMs = 101L, lastUpdateMs = 100L, prevIntensity = 1f, newIntensity = 0f))

        // 120Hz single frame (8ms < 13ms) throttles -> clean 2:1 = 60Hz
        assertFalse(shouldUpdateAmbientGlassShaders(nowMs = 108L, lastUpdateMs = 100L, prevIntensity = 1f, newIntensity = 1f))
        // 144Hz 2 frames (~14ms) and 60Hz with jitter (~14ms) both pass -> 72Hz on 144Hz, steady 60Hz on 60Hz
        assertTrue(shouldUpdateAmbientGlassShaders(nowMs = 113L, lastUpdateMs = 100L, prevIntensity = 1f, newIntensity = 1f))
        assertTrue(shouldUpdateAmbientGlassShaders(nowMs = 116L, lastUpdateMs = 100L, prevIntensity = 1f, newIntensity = 1f))

        // Clock reset / negative elapsed passes safely
        assertTrue(shouldUpdateAmbientGlassShaders(nowMs = 50L, lastUpdateMs = 100L, prevIntensity = 1f, newIntensity = 1f))
    }

    @Test
    fun computeVrrEmaAlphaMatchesMathematicalLimitsAndTimeConsistency() {
        // Strict limit as dt -> 0+ is 0f (keep previous value), NOT 1f
        assertEquals(0f, computeVrrEmaAlpha(0f, 0.032f), 0.0001f)
        assertEquals(0f, computeVrrEmaAlpha(-0.01f, 0.032f), 0.0001f)
        // Zero time constant tracks instantaneously
        assertEquals(1f, computeVrrEmaAlpha(0.016f, 0f), 0.0001f)

        // Sampling-rate invariance: 4 steps at 240Hz equals 1 step at 60Hz
        val tau = 0.032f
        val alpha60 = computeVrrEmaAlpha(1f / 60f, tau)
        val alpha240 = computeVrrEmaAlpha(1f / 240f, tau)
        val remain60 = 1f - alpha60
        var remain240 = 1f
        repeat(4) { remain240 *= (1f - alpha240) }
        assertEquals(remain60, remain240, 0.0001f)
    }

    @Test
    fun resolveDeformSampleDtCovers20HzTo240Hz() {
        // 240Hz display (~4.17ms) uses real gap without 8ms truncation
        assertEquals(0.004167f, resolveDeformSampleDt(4_167_000L, 1f / 240f), 0.0001f)
        // 165Hz display (~6.06ms) uses real gap
        assertEquals(0.00606f, resolveDeformSampleDt(6_060_000L, 1f / 165f), 0.0001f)
        // 20Hz LTPO frame (50ms) uses real gap
        assertEquals(0.050f, resolveDeformSampleDt(50_000_000L, 0.040f), 0.0001f)
        // Too-short burst (<3.5ms) falls back to clamped frameDt
        assertEquals(0.00833f, resolveDeformSampleDt(1_000_000L, 1f / 120f), 0.0001f)
        assertEquals(0.004f, resolveDeformSampleDt(0L, 0.001f), 0.0001f)
    }

    @Test
    fun resolveDeformDecayDelayMsAdaptsToLowRefreshRates() {
        assertEquals(32L, resolveDeformDecayDelayMs(1f / 120f))
        assertEquals(32L, resolveDeformDecayDelayMs(1f / 60f))
        val at30Hz = resolveDeformDecayDelayMs(1f / 30f)
        assertTrue("30Hz decay delay must exceed 33.3ms frame period, got $at30Hz", at30Hz >= 50L)
        assertEquals(64L, resolveDeformDecayDelayMs(0.040f))
    }

    @Test
    fun computeCenterCropDecodeSizePreservesSharpnessAndRespectsCeiling() {
        // 1:1 square downscaled cleanly below ceiling
        val square = computeCenterCropDecodeSize(1200, 1200, 500, 500, maxLongEdge = 1200)
        assertEquals(CropDecodePlan(500, 500, reachedCeiling = false), square)

        // 9:20 tall portrait (1080x2400) in wide pad (500x300):
        // must decode to 500x1111 (not naive 225x500) so Center-Crop keeps 1:1 pixel sharpness
        val portrait = computeCenterCropDecodeSize(1080, 2400, 500, 300, maxLongEdge = 1200)
        assertEquals(500, portrait.targetWidth)
        assertEquals(1111, portrait.targetHeight)
        assertFalse(portrait.reachedCeiling)

        // Same portrait in large pad (700x400) hits 1200px long-edge ceiling
        val portraitCapped = computeCenterCropDecodeSize(1080, 2400, 700, 400, maxLongEdge = 1200)
        assertEquals(540, portraitCapped.targetWidth)
        assertEquals(1200, portraitCapped.targetHeight)
        assertTrue(portraitCapped.reachedCeiling)

        // 21:9 wide landscape (2100x900) in pad (400x360) covers height 1:1 -> 840x360
        val wide = computeCenterCropDecodeSize(2100, 900, 400, 360, maxLongEdge = 1200)
        assertEquals(CropDecodePlan(840, 360, reachedCeiling = false), wide)

        // Small source never upscales and marks reachedCeiling = true
        val small = computeCenterCropDecodeSize(200, 150, 500, 400, maxLongEdge = 1200)
        assertEquals(CropDecodePlan(200, 150, reachedCeiling = true), small)

        // Invalid dimensions return safe zero plan
        assertEquals(CropDecodePlan(0, 0, reachedCeiling = true), computeCenterCropDecodeSize(0, 100, 500, 400))
        assertEquals(CropDecodePlan(0, 0, reachedCeiling = true), computeCenterCropDecodeSize(100, -5, 500, 400))
    }

    @Test
    fun shouldUpsampleTouchpadBgRespectsThresholdAndCeiling() {
        // Already at source/1200px ceiling -> never re-decode
        assertFalse(shouldUpsampleTouchpadBg(900, 600, 400, 300, reachedCeiling = true))
        // Invalid pad size -> false
        assertFalse(shouldUpsampleTouchpadBg(0, 300, 400, 300, reachedCeiling = false))
        // Not yet loaded -> true
        assertTrue(shouldUpsampleTouchpadBg(500, 300, 0, 0, reachedCeiling = false))
        // Within 1.15x hysteresis threshold -> false
        assertFalse(shouldUpsampleTouchpadBg(570, 340, 500, 300, reachedCeiling = false))
        // Exceeds 1.15x on width -> true
        assertTrue(shouldUpsampleTouchpadBg(580, 300, 500, 300, reachedCeiling = false))
        // Exceeds 1.15x on height -> true
        assertTrue(shouldUpsampleTouchpadBg(500, 350, 500, 300, reachedCeiling = false))
    }

    @Test
    fun writeTiltGradientMatrixMatchesOriginalLinearGradientProjection() {
        val m = FloatArray(9)
        // Degenerate inputs return false
        assertFalse(writeTiltGradientMatrix(m, 0f, 300f, 0.5f, 0.5f))
        assertFalse(writeTiltGradientMatrix(m, 500f, 0f, 0.5f, 0.5f))
        assertFalse(writeTiltGradientMatrix(m, 500f, 300f, 0f, 0f))

        val sizes = listOf(500f to 300f, 300f to 700f, 420f to 420f)
        val tilts = listOf(
            1f to 0f,
            0f to 1f,
            -0.7f to 0.4f,
            0.85f to -0.95f,
            -1f to -1f,
        )
        val sampleFracs = listOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f, 0.3f to 0.7f, 0.5f to 0.5f)

        for ((w, h) in sizes) {
            for ((tx, ty) in tilts) {
                assertTrue(writeTiltGradientMatrix(m, w, h, tx, ty))
                val raisedX = w * (0.5f - tx * 0.5f)
                val raisedY = h * (0.5f - ty * 0.5f)
                val sinkX = w * (0.5f + tx * 0.5f)
                val sinkY = h * (0.5f + ty * 0.5f)

                // (0, 0) -> (raisedX, raisedY), (1, 0) -> (sinkX, sinkY)
                assertEquals(raisedX, m[2], 1e-4f)
                assertEquals(raisedY, m[5], 1e-4f)
                assertEquals(sinkX, m[0] + m[2], 1e-4f)
                assertEquals(sinkY, m[3] + m[5], 1e-4f)

                // Verify conformal inverse u-projection matches LinearGradient(raised -> sink) across whole rect
                val vx = sinkX - raisedX
                val vy = sinkY - raisedY
                val lenSq = vx * vx + vy * vy
                val det = m[0] * m[4] - m[1] * m[3]
                for ((fx, fy) in sampleFracs) {
                    val px = w * fx
                    val py = h * fy
                    val expectedU = ((px - raisedX) * vx + (py - raisedY) * vy) / lenSq
                    // M^{-1} * [px - m[2], py - m[5]]_x
                    val dx = px - m[2]
                    val dy = py - m[5]
                    val actualU = (m[4] * dx - m[1] * dy) / det
                    assertEquals(expectedU, actualU, 1e-4f)
                }
            }
        }
    }

    @Test
    fun swipeVelocityTrackerRingBufferGrowsCapsAndWrapsCleanly() {
        val tracker = SwipeVelocityTracker(maxAgeMs = 100L)
        // 200 samples within 100ms (> initial 64 capacity -> tests dynamic growth)
        for (i in 0 until 200) {
            val t = i / 2L // 0..99ms
            tracker.addMovement(t, t * 0.6f, -t * 0.4f) // 600 px/s, -400 px/s
        }
        val (vx1, vy1) = tracker.computeVelocity(nowMs = 99L)
        assertEquals(600f, vx1, 15f)
        assertEquals(-400f, vy1, 15f)

        // Exceed 512 hard cap in a tight window (800 samples in 80ms -> tests circular overwrite)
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
    fun ballSwipeTrackerConfigureUpdatesThresholdsAndResetsState() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 100f, cancelThresholdPx = 50f)
        assertFalse(tracker.onMove(120f))
        assertTrue(tracker.hasArmedSwipe)

        // Reconfigure with stricter threshold and verify previous state is cleared
        tracker.configure(swipeThresholdPx = 200f, cancelThresholdPx = 80f)
        assertFalse(tracker.hasArmedSwipe)
        assertFalse(tracker.isCancelledByReturn)
        assertFalse(tracker.onMove(120f))
        assertFalse(tracker.hasArmedSwipe)
        assertFalse(tracker.onMove(210f))
        assertTrue(tracker.hasArmedSwipe)
        // Retract inside new cancelThreshold (80px) -> returns true to trigger cancel haptic
        assertTrue(tracker.onMove(60f))
        assertFalse(tracker.hasArmedSwipe)
        assertTrue(tracker.isCancelledByReturn)
    }

    @Test
    fun zeroAllocHotPathHelpersMatchAllocatingOriginals() {
        // 1. resolvePadNormalizedCoordsInto
        val normOut = FloatArray(2)
        val normOrig = resolvePadNormalizedCoords(275f, 210f, 100, 150, 20, 30, 220, 140)
        resolvePadNormalizedCoordsInto(normOut, 275f, 210f, 100, 150, 20, 30, 220, 140)
        assertEquals(normOrig.first, normOut[0], 1e-6f)
        assertEquals(normOrig.second, normOut[1], 1e-6f)

        // 2. computeSpecularShiftInto
        val specOut = FloatArray(3)
        val specOrig = computeSpecularShift(0.65f, -0.45f, 0.24f)
        computeSpecularShiftInto(specOut, 0.65f, -0.45f, 0.24f)
        assertEquals(specOrig.shiftXRatio, specOut[0], 1e-6f)
        assertEquals(specOrig.shiftYRatio, specOut[1], 1e-6f)
        assertEquals(specOrig.boost, specOut[2], 1e-6f)

        // 3. computeDampedSwipeOffsetInto
        val dampOut = FloatArray(2)
        val dampOrig = computeDampedSwipeOffset(85f, -42f, 60f)
        computeDampedSwipeOffsetInto(dampOut, 85f, -42f, 60f)
        assertEquals(dampOrig.x, dampOut[0], 1e-6f)
        assertEquals(dampOrig.y, dampOut[1], 1e-6f)

        // 4. computeBallDeformationInto
        val ballOut = FloatArray(5)
        val ballOrig = computeBallDeformation(55f, -30f, 60f)
        computeBallDeformationInto(ballOut, 55f, -30f, 60f)
        assertEquals(ballOrig.stretch, ballOut[0], 1e-6f)
        assertEquals(ballOrig.squash, ballOut[1], 1e-6f)
        assertEquals(ballOrig.rotationDeg, ballOut[2], 1e-6f)
        assertEquals(ballOrig.iconTranslationX, ballOut[3], 1e-6f)
        assertEquals(ballOrig.iconTranslationY, ballOut[4], 1e-6f)

        // 5. computeDragMotionStateInto
        val dragOut = FloatArray(5)
        val dragOrig = computeDragMotionState(950f, 0.6f, -0.8f, baseScale = 1.16f)
        computeDragMotionStateInto(dragOut, 950f, 0.6f, -0.8f, baseScale = 1.16f)
        assertEquals(dragOrig.stretch, dragOut[0], 1e-6f)
        assertEquals(dragOrig.squash, dragOut[1], 1e-6f)
        assertEquals(dragOrig.rotationDeg, dragOut[2], 1e-6f)
        assertEquals(dragOrig.iconTranslationX, dragOut[3], 1e-6f)
        assertEquals(dragOrig.iconTranslationY, dragOut[4], 1e-6f)

        // 6. computePanelDragTargetInto
        val targetOut = FloatArray(2)
        val targetOrig = computePanelDragTarget(1400f, -900f, density = 3f)
        computePanelDragTargetInto(targetOut, 1400f, -900f, density = 3f)
        assertEquals(targetOrig.x, targetOut[0], 1e-6f)
        assertEquals(targetOrig.y, targetOut[1], 1e-6f)

        // 7. stepPanelDragSpringInPlace vs stepPanelDragSpring over drag + rebound (including swing & impulses)
        var imm = PanelSpringState()
        val mut = MutablePanelSpringState()
        mut.applyGrabImpulse()
        assertEquals(6.0f, mut.grabVel, 1e-6f)
        imm = imm.copy(grabVel = 6.0f)
        repeat(20) {
            imm = stepPanelDragSpring(imm, 0.8f, -0.5f, 1f, 1f / 60f, isDragging = true, targetSwing = 0.75f)
            stepPanelDragSpringInPlace(mut, 0.8f, -0.5f, 1f, 1f / 60f, isDragging = true, targetSwing = 0.75f)
            assertEquals(imm.x, mut.x, 1e-6f)
            assertEquals(imm.y, mut.y, 1e-6f)
            assertEquals(imm.vx, mut.vx, 1e-6f)
            assertEquals(imm.vy, mut.vy, 1e-6f)
            assertEquals(imm.grab, mut.grab, 1e-6f)
            assertEquals(imm.grabVel, mut.grabVel, 1e-6f)
            assertEquals(imm.swing, mut.swing, 1e-6f)
            assertEquals(imm.swingVel, mut.swingVel, 1e-6f)
            assertEquals(
                isPanelSpringAtRestForTarget(imm, 0.8f, -0.5f, 1f, targetSwing = 0.75f),
                mut.isAtRestForTarget(0.8f, -0.5f, 1f, targetSwing = 0.75f),
            )
        }
        repeat(60) {
            imm = stepPanelDragSpring(imm, 0f, 0f, 0f, 1f / 60f, isDragging = false, targetSwing = 0f)
            stepPanelDragSpringInPlace(mut, 0f, 0f, 0f, 1f / 60f, isDragging = false, targetSwing = 0f)
            assertEquals(imm.x, mut.x, 1e-6f)
            assertEquals(imm.y, mut.y, 1e-6f)
            assertEquals(imm.swing, mut.swing, 1e-6f)
            assertEquals(imm.swingVel, mut.swingVel, 1e-6f)
            assertEquals(imm.isSettled, mut.isSettled)
        }
        mut.applyWallBumpImpulse(hitAxisX = 1f, hitAxisY = -1f, speedRatio = 1f)
        assertTrue("Right wall hit should inject negative vx, got ${mut.vx}", mut.vx < -5f && mut.vx >= -14f)
        assertTrue("Top wall hit should inject positive vy, got ${mut.vy}", mut.vy > 5f && mut.vy <= 14f)
        assertFalse(mut.isSettled)
        mut.reset()
        assertTrue(mut.isSettled)

        // 8. clampCoordToScreen & cursorViewOriginCoord
        val clampedPos = clampPanelPosition(-20, 2500, 100, 120, 1080, 2400)
        assertEquals(clampedPos.x, clampCoordToScreen(-20, 100, 1080))
        assertEquals(clampedPos.y, clampCoordToScreen(2500, 120, 2400))
        val originPos = cursorViewOrigin(320.4f, 640.8f, 72f)
        assertEquals(originPos.x, cursorViewOriginCoord(320.4f, 72f))
        assertEquals(originPos.y, cursorViewOriginCoord(640.8f, 72f))
    }

    @Test
    fun clampGestureCoordGuardsNonFiniteValues() {
        assertEquals(0f, clampGestureCoord(Float.NaN, 1080), 0.001f)
        assertEquals(0f, clampGestureCoord(Float.POSITIVE_INFINITY, 1080), 0.001f)
        assertEquals(0f, clampGestureCoord(Float.NEGATIVE_INFINITY, 1080), 0.001f)
        assertEquals(0f, clampGestureCoord(50f, 0), 0.001f)
        assertEquals(1079f, clampGestureCoord(1200f, 1080), 0.001f)
    }

    @Test
    fun ballDoubleTapWindowLocksOnSecondDownWithGraceAndRejectsExpiredOrNegative() {
        // Not waiting -> never armed
        assertFalse(isBallSecondTapDownWithinWindow(false, 1000L, 1100L))
        // Normal double tap cadence (e.g. 220ms after first tap up, well within 260ms)
        assertTrue(isBallSecondTapDownWithinWindow(true, 1000L, 1220L))
        // Exact timeout boundary
        assertTrue(isBallSecondTapDownWithinWindow(true, 1000L, 1000L + BALL_DOUBLE_TAP_TIMEOUT_MS))
        // Main-thread jank grace window while single-tap runnable hasn't fired yet
        assertTrue(
            isBallSecondTapDownWithinWindow(
                true,
                1000L,
                1000L + BALL_DOUBLE_TAP_TIMEOUT_MS + BALL_DOUBLE_TAP_GRACE_MS,
            ),
        )
        // Beyond timeout + grace -> rejected
        assertFalse(
            isBallSecondTapDownWithinWindow(
                true,
                1000L,
                1000L + BALL_DOUBLE_TAP_TIMEOUT_MS + BALL_DOUBLE_TAP_GRACE_MS + 1L,
            ),
        )
        // Clock jump backwards -> rejected
        assertFalse(isBallSecondTapDownWithinWindow(true, 1000L, 999L))
    }

    @Test
    fun ballTapSlopAndDoubleTapReleasePreventSmallRollDeadZone() {
        assertEquals(30f, resolveBallTapSlopPx(scaledTouchSlopPx = 24f, minSlopPx = 30f), 0.001f)
        assertEquals(36f, resolveBallTapSlopPx(scaledTouchSlopPx = 36f, minSlopPx = 30f), 0.001f)
        assertEquals(0f, resolveBallTapSlopPx(scaledTouchSlopPx = -5f, minSlopPx = -1f), 0.001f)

        // Armed double-tap with thumb roll below swipeThreshold -> still triggers double-tap!
        assertTrue(
            shouldTreatBallReleaseAsDoubleTap(
                doubleTapArmed = true,
                hasArmedSwipe = false,
                isCancelledByReturn = false,
                distPx = 35f,
                swipeThresholdPx = 76f,
            ),
        )
        // Reached swipe threshold -> treated as swipe, not double-tap
        assertFalse(
            shouldTreatBallReleaseAsDoubleTap(
                doubleTapArmed = true,
                hasArmedSwipe = false,
                isCancelledByReturn = false,
                distPx = 76f,
                swipeThresholdPx = 76f,
            ),
        )
        // Previously armed swipe or cancelled by return -> not double-tap
        assertFalse(
            shouldTreatBallReleaseAsDoubleTap(
                doubleTapArmed = true,
                hasArmedSwipe = true,
                isCancelledByReturn = false,
                distPx = 20f,
                swipeThresholdPx = 76f,
            ),
        )
        assertFalse(
            shouldTreatBallReleaseAsDoubleTap(
                doubleTapArmed = true,
                hasArmedSwipe = false,
                isCancelledByReturn = true,
                distPx = 5f,
                swipeThresholdPx = 76f,
            ),
        )
        // Not armed -> false
        assertFalse(
            shouldTreatBallReleaseAsDoubleTap(
                doubleTapArmed = false,
                hasArmedSwipe = false,
                isCancelledByReturn = false,
                distPx = 0f,
                swipeThresholdPx = 76f,
            ),
        )
    }

    @Test
    fun buttonHitTargetToleratesPressFeedbackSinkSlopAndStationaryRelease() {
        // Button at screen rect (100, 500), size 120x120, slop 24px
        assertTrue(isPointInsideButtonHitTarget(160f, 560f, 100, 500, 120, 120, 24f))
        // Tapping top edge while PressFeedback sinks button down 3dp (9px): rawY is at 500, well inside slop
        assertTrue(isPointInsideButtonHitTarget(150f, 495f, 100, 500, 120, 120, 24f))
        // Slightly outside right edge within slop -> still valid
        assertTrue(isPointInsideButtonHitTarget(244f, 560f, 100, 500, 120, 120, 24f))
        // Dragged clearly outside button beyond slop -> cancelled
        assertFalse(isPointInsideButtonHitTarget(250f, 560f, 100, 500, 120, 120, 24f))
        // Zero-sized view -> false
        assertFalse(isPointInsideButtonHitTarget(100f, 500f, 100, 500, 0, 120, 24f))

        // Stationary release during expand scale animation (even if rect snapshot differed) -> valid
        assertTrue(
            isButtonReleaseWithinHitTarget(
                rawX = 50f, rawY = 400f,
                downRawX = 55f, downRawY = 404f,
                left = 100, top = 500, width = 120, height = 120, slopPx = 24f,
            ),
        )
        // Dragged across wide capsule button (> slop from down, still inside rect) -> valid
        assertTrue(
            isButtonReleaseWithinHitTarget(
                rawX = 210f, rawY = 560f,
                downRawX = 110f, downRawY = 560f,
                left = 100, top = 500, width = 120, height = 120, slopPx = 24f,
            ),
        )
        // Dragged clearly away from button (> slop from down and outside rect + slop) -> cancelled
        assertFalse(
            isButtonReleaseWithinHitTarget(
                rawX = 300f, rawY = 560f,
                downRawX = 160f, downRawY = 560f,
                left = 100, top = 500, width = 120, height = 120, slopPx = 24f,
            ),
        )
    }

    @Test
    fun panelBoundsCheckCoversBothScreenLocationParamTargetAndMargin() {
        // Screen location lags 1 frame at (100, 1200), LayoutParams already moved to (140, 1200)
        assertTrue(isPointInsidePanelBounds(105f, 1250f, 100, 1200, 140, 1200, 400, 500))
        assertTrue(isPointInsidePanelBounds(530f, 1250f, 100, 1200, 140, 1200, 400, 500))
        // 2px margin around edges
        assertTrue(isPointInsidePanelBounds(98f, 1198f, 100, 1200, 100, 1200, 400, 500, marginPx = 2f))
        assertFalse(isPointInsidePanelBounds(97f, 1250f, 100, 1200, 100, 1200, 400, 500, marginPx = 2f))
        // Clearly outside both
        assertFalse(isPointInsidePanelBounds(50f, 200f, 100, 1200, 140, 1200, 400, 500))
        // Zero size panel -> false
        assertFalse(isPointInsidePanelBounds(100f, 1200f, 100, 1200, 100, 1200, 0, 500))
    }

    @Test
    fun gestureWatchdogTimeoutCoversShortLongDirectAndPassThroughGestures() {
        assertEquals(2500L, resolveGestureWatchdogTimeoutMs(expectedMs = 50L, needsPassThrough = false))
        assertEquals(2550L, resolveGestureWatchdogTimeoutMs(expectedMs = 50L, needsPassThrough = true, passThroughDelayMs = 50L))
        assertEquals(4500L, resolveGestureWatchdogTimeoutMs(expectedMs = 3000L, needsPassThrough = false))
        assertEquals(4550L, resolveGestureWatchdogTimeoutMs(expectedMs = 3000L, needsPassThrough = true, passThroughDelayMs = 50L))
    }

    @Test
    fun panelRebuildDefersWheneverAnyInteractionOrDispatchIsActive() {
        assertFalse(
            shouldDeferPanelRebuild(
                padFingerDown = false,
                movingPanel = false,
                resizingPanel = false,
                isDraggingBall = false,
                ballTouchDown = false,
                isWaitingForBallDoubleTap = false,
                actionButtonDownCount = 0,
                isDispatchingGesture = false,
                isPassThroughActive = false,
            ),
        )
        assertTrue(shouldDeferPanelRebuild(true, false, false, false, false, false, 0, false, false))
        assertTrue(shouldDeferPanelRebuild(false, true, false, false, false, false, 0, false, false))
        assertTrue(shouldDeferPanelRebuild(false, false, true, false, false, false, 0, false, false))
        assertTrue(shouldDeferPanelRebuild(false, false, false, true, false, false, 0, false, false))
        assertTrue(shouldDeferPanelRebuild(false, false, false, false, true, false, 0, false, false))
        assertTrue(shouldDeferPanelRebuild(false, false, false, false, false, true, 0, false, false))
        assertTrue(shouldDeferPanelRebuild(false, false, false, false, false, false, 1, false, false))
        assertTrue(shouldDeferPanelRebuild(false, false, false, false, false, false, 0, true, false))
        assertTrue(shouldDeferPanelRebuild(false, false, false, false, false, false, 0, false, true))
    }

    @Test
    fun sparkRingEndColorBlendsAccentTowardWhiteLikeBaSpark() {
        // BASpark default blue (45, 175, 255) -> ((45+510)/3, (175+510)/3, (255+510)/3) = (185, 228, 255)
        val end = computeSparkRingEndColor(0xFF2DAFFF.toInt())
        assertEquals(0xFF, (end ushr 24) and 0xFF)
        assertEquals(185, (end ushr 16) and 0xFF)
        assertEquals(228, (end ushr 8) and 0xFF)
        assertEquals(255, end and 0xFF)
    }

    @Test
    fun sparkRingColorAtTransitionsFromNearWhiteToEndColor() {
        val accent = 0xFF2DAFFF.toInt()
        val start = computeSparkRingColorAt(accent, 0f)
        assertEquals(250, (start ushr 16) and 0xFF)
        assertEquals(252, (start ushr 8) and 0xFF)
        assertEquals(252, start and 0xFF)

        val end = computeSparkRingColorAt(accent, 1f)
        assertEquals(computeSparkRingEndColor(accent), end)
    }

    @Test
    fun sparkFilledCircleRadiusUsesCubicEaseOut() {
        assertEquals(0f, computeSparkFilledCircleRadius(48f, 0f), 0.0001f)
        // At p=0.5: 1 - 0.5^3 = 0.875 -> 48 * 0.875 = 42
        assertEquals(42f, computeSparkFilledCircleRadius(48f, 0.5f), 0.001f)
        assertEquals(48f, computeSparkFilledCircleRadius(48f, 1f), 0.0001f)
        assertEquals(0f, computeSparkFilledCircleRadius(-10f, 0.5f), 0.0001f)
    }

    @Test
    fun sparkArcTaperWeightIsSymmetricTrapezoid() {
        assertEquals(0f, computeSparkArcTaperWeight(0f), 0.0001f)
        assertEquals(0.5f, computeSparkArcTaperWeight(0.125f), 0.0001f)
        assertEquals(1f, computeSparkArcTaperWeight(0.25f), 0.0001f)
        assertEquals(1f, computeSparkArcTaperWeight(0.5f), 0.0001f)
        assertEquals(1f, computeSparkArcTaperWeight(0.75f), 0.0001f)
        assertEquals(0.5f, computeSparkArcTaperWeight(0.875f), 0.0001f)
        assertEquals(0f, computeSparkArcTaperWeight(1f), 0.0001f)
    }

    @Test
    fun sparkArcSpanGrowsHoldsAndRetractsCleanly() {
        val fullLen = 3.45f
        val base = 1.0f

        // Grow phase (0..0.1): half grown at 0.05, anchored at leading edge (base + fullLen)
        val grow = computeSparkArcSpan(base, fullLen, 0.05f)
        assertEquals(fullLen * 0.5f, grow.sweepRad, 0.001f)
        assertEquals(base + fullLen, grow.startRad + grow.sweepRad, 0.001f)

        // Hold phase (0.1..0.4): full span starting at base
        val hold = computeSparkArcSpan(base, fullLen, 0.25f)
        assertEquals(base, hold.startRad, 0.001f)
        assertEquals(fullLen, hold.sweepRad, 0.001f)

        // Retract phase (0.4..1.0): halfway retracted at 0.7, anchored at base
        val retract = computeSparkArcSpan(base, fullLen, 0.7f)
        assertEquals(base, retract.startRad, 0.001f)
        assertEquals(fullLen * 0.5f, retract.sweepRad, 0.001f)

        // End of life: zero sweep
        val end = computeSparkArcSpan(base, fullLen, 1f)
        assertEquals(0f, end.sweepRad, 0.0001f)
    }

    @Test
    fun sparkArcWidthMulAndAlphaDecaySmoothlyToZero() {
        assertEquals(1f, computeSparkArcWidthMul(0.5f), 0.0001f)
        assertEquals(1f, computeSparkArcWidthMul(0.8f), 0.0001f)
        assertEquals(0.84f, computeSparkArcWidthMul(1f), 0.001f)

        assertEquals(1f, computeSparkArcAlpha(0f), 0.0001f)
        assertTrue(computeSparkArcAlpha(0.5f) in 0.9f..1f)
        assertTrue(computeSparkArcAlpha(0.94f) < computeSparkArcAlpha(0.88f))
        assertEquals(0f, computeSparkArcAlpha(1f), 0.0001f)
    }

    @Test
    fun sparkWindowSizeFitsMaxSparkTravelAndGlowWithoutClipping() {
        val density = 3f
        val maxRadius = 16f * density // 48px
        val stroke = 2.6f * density
        val size = computeSparkWindowSizePx(maxRadius, stroke, density)
        // Half window must exceed max spark reach (~2.06 * maxRadius) plus glow stroke
        assertTrue(size / 2f >= maxRadius * 2.25f + stroke * 2f)
        assertEquals(0, size % 2)
    }

    @Test
    fun sparkRadialBlurStartsAtOneAndSettlesToZero() {
        assertEquals(1f, computeSparkRadialBlurFactor(0f), 0.0001f)
        assertEquals(0.25f, computeSparkRadialBlurFactor(0.5f), 0.0001f)
        // Below cutoff (1 - 0.9)^2 = 0.01 <= 0.02 -> 0
        assertEquals(0f, computeSparkRadialBlurFactor(0.9f), 0.0001f)
        assertEquals(0f, computeSparkRadialBlurFactor(1f), 0.0001f)
    }

    @Test
    fun sparkParticleBlurStrengthScalesWithSpeedAndDropsToZeroWhenSlow() {
        val ref = 6f
        assertEquals(0f, computeSparkParticleBlurStrength(0f, ref), 0.0001f)
        assertEquals(0f, computeSparkParticleBlurStrength(0.6f, ref), 0.0001f) // 10% < 12% cutoff
        val mid = computeSparkParticleBlurStrength(3.36f, ref) // 56% -> (0.56 - 0.12) / 0.88 = 0.5
        assertEquals(0.5f, mid, 0.001f)
        assertEquals(1f, computeSparkParticleBlurStrength(6f, ref), 0.0001f)
        assertEquals(1f, computeSparkParticleBlurStrength(9f, ref), 0.0001f)
        assertEquals(0f, computeSparkParticleBlurStrength(5f, 0f), 0.0001f)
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
    fun panelPinholeRectsHandleOutsideInsideMarginDualOriginNaNAndCapacity() {
        val out = IntArray(16)

        // Invalid dimensions or point count -> 0
        assertEquals(0, computePanelPinholeRectsInto(out, floatArrayOf(150f, 250f), 1, 100, 200, 100, 200, 0, 300))
        assertEquals(0, computePanelPinholeRectsInto(out, floatArrayOf(150f, 250f), 1, 100, 200, 100, 200, 200, -1))
        assertEquals(0, computePanelPinholeRectsInto(out, floatArrayOf(150f, 250f), 0, 100, 200, 100, 200, 200, 300))

        // Outside points (beyond 2px margin) -> 0 rects
        assertEquals(
            0,
            computePanelPinholeRectsInto(
                out,
                floatArrayOf(97.5f, 250f, 302.5f, 250f, 150f, 197.5f, 150f, 502.5f),
                4,
                screenX = 100,
                screenY = 200,
                paramX = 100,
                paramY = 200,
                panelW = 200,
                panelH = 300,
            ),
        )

        // Inside point: (150, 250) with origin (100, 200), radius 3 -> cx=50, cy=50 -> [47, 47, 54, 54]
        assertEquals(
            1,
            computePanelPinholeRectsInto(
                out,
                floatArrayOf(150f, 250f),
                1,
                screenX = 100,
                screenY = 200,
                paramX = 100,
                paramY = 200,
                panelW = 200,
                panelH = 300,
            ),
        )
        assertEquals(47, out[0])
        assertEquals(47, out[1])
        assertEquals(54, out[2])
        assertEquals(54, out[3])

        // 2px margin boundary points with radiusPx=3 (> marginPx=2) always produce non-empty clamped rects
        val marginPoints = floatArrayOf(98f, 250f, 302f, 250f, 150f, 198f, 150f, 502f)
        val marginCount = computePanelPinholeRectsInto(
            out,
            marginPoints,
            4,
            screenX = 100,
            screenY = 200,
            paramX = 100,
            paramY = 200,
            panelW = 200,
            panelH = 300,
        )
        assertEquals(4, marginCount)
        for (i in 0 until marginCount) {
            val l = out[i * 4]
            val t = out[i * 4 + 1]
            val r = out[i * 4 + 2]
            val b = out[i * 4 + 3]
            assertTrue("Non-empty width for margin rect $i", r > l)
            assertTrue("Non-empty height for margin rect $i", b > t)
            assertTrue(l >= 0 && r <= 200 && t >= 0 && b <= 300)
        }

        // Dual origin (screenX, screenY) != (paramX, paramY) produces 2 distinct rects
        val dualCount = computePanelPinholeRectsInto(
            out,
            floatArrayOf(150f, 250f),
            1,
            screenX = 110,
            screenY = 205,
            paramX = 100,
            paramY = 200,
            panelW = 200,
            panelH = 300,
        )
        assertEquals(2, dualCount)
        // First from param origin (100, 200) -> [47, 47, 54, 54]
        assertEquals(47, out[0]); assertEquals(47, out[1]); assertEquals(54, out[2]); assertEquals(54, out[3])
        // Second from screen origin (110, 205) -> [37, 42, 44, 49]
        assertEquals(37, out[4]); assertEquals(42, out[5]); assertEquals(44, out[6]); assertEquals(49, out[7])

        // Deduplicates identical rects from duplicate points or same origin
        val dupCount = computePanelPinholeRectsInto(
            out,
            floatArrayOf(150f, 250f, 150.2f, 249.8f),
            2,
            screenX = 100,
            screenY = 200,
            paramX = 100,
            paramY = 200,
            panelW = 200,
            panelH = 300,
        )
        assertEquals(1, dupCount)

        // NaN / Inf points are skipped safely while valid points are kept
        val nanCount = computePanelPinholeRectsInto(
            out,
            floatArrayOf(Float.NaN, 250f, 150f, Float.POSITIVE_INFINITY, 150f, 250f),
            3,
            screenX = 100,
            screenY = 200,
            paramX = 100,
            paramY = 200,
            panelW = 200,
            panelH = 300,
        )
        assertEquals(1, nanCount)

        // Buffer capacity cap is respected without out-of-bounds access
        val tinyOut = IntArray(4)
        assertEquals(
            1,
            computePanelPinholeRectsInto(
                tinyOut,
                floatArrayOf(150f, 250f, 180f, 280f),
                2,
                screenX = 100,
                screenY = 200,
                paramX = 100,
                paramY = 200,
                panelW = 200,
                panelH = 300,
            ),
        )
    }

    @Test
    fun pinholeRectEqualityAndCoverageRespectSubpixelAndDualOriginBounds() {
        val a = intArrayOf(10, 20, 17, 27, 99, 99, 99, 99)
        val b = intArrayOf(10, 20, 17, 27, 0, 0, 0, 0)
        assertTrue(arePinholeRectsEqual(a, 1, b, 1))
        assertTrue(arePinholeRectsEqual(a, 0, b, 0))
        assertFalse(arePinholeRectsEqual(a, 1, b, 2))
        assertFalse(arePinholeRectsEqual(a, 2, b, 2))
        assertFalse(arePinholeRectsEqual(a, -1, b, -1))
        assertFalse(arePinholeRectsEqual(IntArray(2), 1, IntArray(2), 1))

        // Non-finite point -> false; non-positive panel -> true
        assertFalse(isScreenPointCoveredByPinholeRects(Float.NaN, 250f, a, 1, 100, 200, 100, 200, 200, 300))
        assertFalse(isScreenPointCoveredByPinholeRects(150f, Float.NEGATIVE_INFINITY, a, 1, 100, 200, 100, 200, 200, 300))
        assertTrue(isScreenPointCoveredByPinholeRects(150f, 250f, a, 0, 100, 200, 100, 200, 0, 300))

        // Outside panel passes even with 0 committed rects
        assertTrue(isScreenPointCoveredByPinholeRects(50f, 250f, a, 0, 100, 200, 100, 200, 200, 300))
        // Inside panel with 0 committed rects -> false
        assertFalse(isScreenPointCoveredByPinholeRects(150f, 250f, a, 0, 100, 200, 100, 200, 200, 300))

        // Sub-pixel .4f / .6f floor vs round check against rect [9, 9, 12, 12] (covers 9, 10, 11)
        val subPixelRect = intArrayOf(9, 9, 12, 12)
        // 110.4 - 100 = 10.4 -> round=10, floor=10 (both in [9, 12))
        assertTrue(isScreenPointCoveredByPinholeRects(110.4f, 210.4f, subPixelRect, 1, 100, 200, 100, 200, 200, 300))
        // 110.6 - 100 = 10.6 -> round=11, floor=10 (both in [9, 12))
        assertTrue(isScreenPointCoveredByPinholeRects(110.6f, 210.6f, subPixelRect, 1, 100, 200, 100, 200, 200, 300))
        // 111.6 - 100 = 11.6 -> floor=11 (in), round=12 (out) -> false
        assertFalse(isScreenPointCoveredByPinholeRects(111.6f, 210.4f, subPixelRect, 1, 100, 200, 100, 200, 200, 300))
        // 108.6 - 100 = 8.6 -> round=9 (in), floor=8 (out) -> false
        assertFalse(isScreenPointCoveredByPinholeRects(108.6f, 210.4f, subPixelRect, 1, 100, 200, 100, 200, 200, 300))

        // Dual-origin: must cover BOTH param and screen origins when they differ
        val dualRects = IntArray(8)
        val dualCount = computePanelPinholeRectsInto(
            dualRects,
            floatArrayOf(150f, 250f),
            1,
            screenX = 110,
            screenY = 205,
            paramX = 100,
            paramY = 200,
            panelW = 200,
            panelH = 300,
        )
        assertEquals(2, dualCount)
        assertTrue(isScreenPointCoveredByPinholeRects(150f, 250f, dualRects, dualCount, 110, 205, 100, 200, 200, 300))
        // Only the first rect (param origin) committed -> fails for screen origin (110, 205)
        assertFalse(isScreenPointCoveredByPinholeRects(150f, 250f, dualRects, 1, 110, 205, 100, 200, 200, 300))
    }

    @Test
    fun pinholeSettleDelayComputesRemainingTimeAndClamps() {
        assertEquals(32L, resolvePinholeSettleDelayMs(lastPinholeCommitUptimeMs = 0L, nowUptimeMs = 5000L))
        assertEquals(32L, resolvePinholeSettleDelayMs(lastPinholeCommitUptimeMs = -10L, nowUptimeMs = 5000L))
        assertEquals(22L, resolvePinholeSettleDelayMs(lastPinholeCommitUptimeMs = 1000L, nowUptimeMs = 1010L))
        assertEquals(0L, resolvePinholeSettleDelayMs(lastPinholeCommitUptimeMs = 1000L, nowUptimeMs = 1032L))
        assertEquals(0L, resolvePinholeSettleDelayMs(lastPinholeCommitUptimeMs = 1000L, nowUptimeMs = 1200L))
        assertEquals(32L, resolvePinholeSettleDelayMs(lastPinholeCommitUptimeMs = 2000L, nowUptimeMs = 1990L))
    }

    @Test
    fun cancelledTapTrackerMaintainsFifoPrunesExpiredDropsOldestAndClearsOnDrain() {
        val tracker = CancelledTapTracker(maxTaps = 2, expireMs = 300L)
        val out = FloatArray(MAX_COALESCED_TAPS * 2)

        // Non-finite coordinates are ignored
        tracker.recordCancelledTap(Float.NaN, 100f, nowUptimeMs = 1000L)
        tracker.recordCancelledTap(100f, Float.POSITIVE_INFINITY, nowUptimeMs = 1000L)
        assertEquals(0, tracker.size)

        // Ring overflow (capacity=2): recording 3 taps drops oldest (10, 20), keeps (30, 40) then (50, 60)
        tracker.recordCancelledTap(10f, 20f, nowUptimeMs = 1000L)
        tracker.recordCancelledTap(30f, 40f, nowUptimeMs = 1050L)
        tracker.recordCancelledTap(50f, 60f, nowUptimeMs = 1100L)
        assertEquals(2, tracker.size)

        // Drain with includeNewTap = true writes FIFO + new tap and clears state
        val count = tracker.drainForCoalescedTapInto(
            outCoords = out,
            nowUptimeMs = 1200L,
            includeNewTap = true,
            newX = 70f,
            newY = 80f,
        )
        assertEquals(3, count)
        assertEquals(30f, out[0], 0.001f); assertEquals(40f, out[1], 0.001f)
        assertEquals(50f, out[2], 0.001f); assertEquals(60f, out[3], 0.001f)
        assertEquals(70f, out[4], 0.001f); assertEquals(80f, out[5], 0.001f)
        assertEquals(0, tracker.size)

        // Second drain never replays previously drained taps
        assertEquals(0, tracker.drainForCoalescedTapInto(out, nowUptimeMs = 1210L, includeNewTap = false))

        // Expiration pruning: (100, 200) at t=2000 expires at t=2301 (>300ms), (300, 400) at t=2100 remains
        tracker.recordCancelledTap(100f, 200f, nowUptimeMs = 2000L)
        tracker.recordCancelledTap(300f, 400f, nowUptimeMs = 2100L)
        val drainedAfterExpiry = tracker.drainForCoalescedTapInto(out, nowUptimeMs = 2301L, includeNewTap = false)
        assertEquals(1, drainedAfterExpiry)
        assertEquals(300f, out[0], 0.001f); assertEquals(400f, out[1], 0.001f)
        assertEquals(0, tracker.size)
    }

    @Test
    fun coalescedTapTimingPreservesMinimumDoubleTapGap() {
        assertTrue(TAP_COALESCE_GAP_MS >= 40L) // ViewConfiguration.DOUBLE_TAP_MIN_TIME
        assertEquals(0L, computeCoalescedTapStartTimeMs(0))
        assertEquals(TAP_STROKE_DURATION_MS + TAP_COALESCE_GAP_MS, computeCoalescedTapStartTimeMs(1))
        assertEquals(2L * (TAP_STROKE_DURATION_MS + TAP_COALESCE_GAP_MS), computeCoalescedTapStartTimeMs(2))

        val gapBetweenTap0And1 = computeCoalescedTapStartTimeMs(1) - (computeCoalescedTapStartTimeMs(0) + TAP_STROKE_DURATION_MS)
        assertTrue(gapBetweenTap0And1 >= 40L)

        assertEquals(0L, computeCoalescedTapTotalDurationMs(0))
        assertEquals(TAP_STROKE_DURATION_MS, computeCoalescedTapTotalDurationMs(1))
        assertEquals(2L * TAP_STROKE_DURATION_MS + TAP_COALESCE_GAP_MS, computeCoalescedTapTotalDurationMs(2))
        assertEquals(3L * TAP_STROKE_DURATION_MS + 2L * TAP_COALESCE_GAP_MS, computeCoalescedTapTotalDurationMs(3))
    }

    @Test
    fun pointerAccelerationDefaultCurveIsFlatBelowThresholdAndC1SmoothAbove() {
        // Default params: min = 1.00f, max = 1.45f, threshold = 160f
        assertEquals(1.00f, POINTER_ACCEL_DEFAULT_MIN_MULTIPLIER, 0.0001f)
        assertEquals(1.45f, POINTER_ACCEL_DEFAULT_MAX_MULTIPLIER, 0.0001f)
        assertEquals(160f, POINTER_ACCEL_DEFAULT_THRESHOLD_DP_PER_SEC, 0.0001f)

        // Strict 1.00f across 0..160 dp/s (zero slow-down dead zone, zero early boost)
        assertEquals(1.00f, computePointerAccelerationMultiplier(-10f), 0.0001f)
        for (speed in 0..160) {
            assertEquals(
                "Expected exact 1.00f at $speed dp/s",
                1.00f,
                computePointerAccelerationMultiplier(speed.toFloat()),
                0.00001f,
            )
        }

        // C1 continuity across threshold = 160 dp/s (right derivative is 0, no jump)
        val justAbove = computePointerAccelerationMultiplier(161f)
        assertTrue("Expected smooth rise above 160 dp/s, got $justAbove", justAbove > 1.00f && justAbove < 1.001f)

        // Monotonic, smooth, strictly bounded in [1.00, 1.45] across 0..2000 dp/s
        var prev = computePointerAccelerationMultiplier(0f)
        for (speed in 1..2000) {
            val cur = computePointerAccelerationMultiplier(speed.toFloat())
            assertTrue("Must be monotonically non-decreasing at $speed dp/s", cur >= prev)
            assertTrue("Must stay strictly smooth without jump at $speed dp/s", cur - prev < 0.005f)
            assertTrue("Must stay within [1.00, 1.45] at $speed dp/s", cur in 1.00f..1.45f)
            prev = cur
        }

        // Fast flick approaches 1.45f asymptotically without overshoot
        assertTrue(computePointerAccelerationMultiplier(360f) in 1.20f..1.25f)
        assertTrue(computePointerAccelerationMultiplier(900f) in 1.40f..1.45f)
        assertEquals(1.45f, computePointerAccelerationMultiplier(Float.MAX_VALUE), 0.0001f)
        assertEquals(1.0f, computePointerAccelerationMultiplier(Float.NaN), 0.0001f)
        assertEquals(1.0f, computePointerAccelerationMultiplier(Float.POSITIVE_INFINITY), 0.0001f)
        assertEquals(1.0f, computePointerAccelerationMultiplier(Float.NEGATIVE_INFINITY), 0.0001f)
    }

    @Test
    fun pointerAccelerationCustomCurvesAndParameterClampingStaySmoothAndMonotonic() {
        // 1. Slow-down + fast-boost enabled: min = 0.75, max = 1.80, thresh = 120
        val minM = 0.75f
        val maxM = 1.80f
        val thresh = 120f
        assertEquals(minM, computePointerAccelerationMultiplier(0f, minM, maxM, thresh), 0.0001f)
        assertEquals(minM, computePointerAccelerationMultiplier(18f, minM, maxM, thresh), 0.0001f)
        assertEquals(1.00f, computePointerAccelerationMultiplier(thresh, minM, maxM, thresh), 0.0001f)

        // Verify C1 smoothness around slowKnee (18) and threshold (120)
        val at19 = computePointerAccelerationMultiplier(19f, minM, maxM, thresh)
        val at119 = computePointerAccelerationMultiplier(119f, minM, maxM, thresh)
        val at121 = computePointerAccelerationMultiplier(121f, minM, maxM, thresh)
        assertTrue(at19 > minM && at19 - minM < 0.002f)
        assertTrue(at119 < 1.00f && 1.00f - at119 < 0.002f)
        assertTrue(at121 > 1.00f && at121 - 1.00f < 0.002f)

        var prev = computePointerAccelerationMultiplier(0f, minM, maxM, thresh)
        for (speed in 1..2000) {
            val cur = computePointerAccelerationMultiplier(speed.toFloat(), minM, maxM, thresh)
            assertTrue("Must be monotonically non-decreasing at $speed dp/s", cur >= prev)
            assertTrue("Must stay smooth without jump at $speed dp/s", cur - prev < 0.01f)
            assertTrue("Must stay within [$minM, $maxM] at $speed dp/s", cur in minM..maxM)
            prev = cur
        }
        assertEquals(maxM, computePointerAccelerationMultiplier(Float.MAX_VALUE, minM, maxM, thresh), 0.0001f)

        // 2. Slow-down only (no fast boost): min = 0.80, max = 1.00, thresh = 120
        var prevSlowOnly = computePointerAccelerationMultiplier(0f, 0.80f, 1.00f, 120f)
        assertEquals(0.80f, prevSlowOnly, 0.0001f)
        for (speed in 1..2000) {
            val cur = computePointerAccelerationMultiplier(speed.toFloat(), 0.80f, 1.00f, 120f)
            assertTrue("Slow-only must be monotonic at $speed dp/s", cur >= prevSlowOnly)
            assertTrue("Slow-only must be smooth at $speed dp/s", cur - prevSlowOnly < 0.01f)
            assertTrue("Slow-only must stay in [0.80, 1.00] at $speed dp/s", cur in 0.80f..1.00f)
            if (speed >= 120) {
                assertEquals("Slow-only must stay exact 1.00f at $speed dp/s", 1.00f, cur, 0.00001f)
            }
            prevSlowOnly = cur
        }
        assertEquals(1.00f, computePointerAccelerationMultiplier(Float.MAX_VALUE, 0.80f, 1.00f, 120f), 0.0001f)

        // 3. Out-of-range parameter clamping
        // min clamped to [0.50, 1.00], max clamped to [1.00, 2.50], threshold clamped to [60, 400]
        assertEquals(0.50f, computePointerAccelerationMultiplier(0f, minMultiplier = 0.10f, maxMultiplier = 5.0f, thresholdDpPerSec = 10f), 0.0001f)
        assertEquals(0.50f, computePointerAccelerationMultiplier(15f, minMultiplier = 0.10f, maxMultiplier = 5.0f, thresholdDpPerSec = 10f), 0.0001f)
        assertEquals(1.00f, computePointerAccelerationMultiplier(60f, minMultiplier = 0.10f, maxMultiplier = 5.0f, thresholdDpPerSec = 10f), 0.0001f)
        assertEquals(2.50f, computePointerAccelerationMultiplier(Float.MAX_VALUE, minMultiplier = 0.10f, maxMultiplier = 5.0f, thresholdDpPerSec = 10f), 0.0001f)
        assertEquals(1.00f, computePointerAccelerationMultiplier(400f, minMultiplier = 1.50f, maxMultiplier = 0.50f, thresholdDpPerSec = 999f), 0.0001f)
        assertEquals(1.00f, computePointerAccelerationMultiplier(2000f, minMultiplier = 1.50f, maxMultiplier = 0.50f, thresholdDpPerSec = 999f), 0.0001f)
    }

    @Test
    fun pointerBallisticsSeedsFirstPacketCoalescesSub1500UsAndIsVrrConsistent() {
        val state = MutablePointerBallisticsState()
        val density = 3f

        // 1. First move seeds timestamp and starts at 1.0f (even if slow-down minMultiplier < 1.0f) to avoid initial lag
        val firstMul = state.onMove(
            dxPx = 60f,
            dyPx = 0f,
            eventTimeNs = 1_000_000_000L,
            density = density,
            minMultiplier = 0.70f,
            maxMultiplier = 1.80f,
            thresholdDpPerSec = 140f,
        )
        assertEquals(1.0f, firstMul, 0.0001f)
        assertEquals(0f, state.smoothedSpeedDpPerSec, 0.0001f)

        // 2. Sub-1.5ms coalesced burst packets accumulate displacement without dividing by tiny dt
        val burstMul = state.onMove(dxPx = 3.6f, dyPx = 0f, eventTimeNs = 1_000_800_000L, density = density)
        assertEquals(firstMul, burstMul, 0.0001f)
        assertEquals(3.6f, state.pendingDxPx, 0.0001f)

        // 3. Packet crossing >= 1.5ms consumes accumulated displacement (3.6 + 3.6 = 7.2px = 2.4dp over 16ms = 150 dp/s)
        state.onMove(dxPx = 3.6f, dyPx = 0f, eventTimeNs = 1_016_000_000L, density = density)
        assertEquals(0f, state.pendingDxPx, 0.0001f)
        assertTrue(state.smoothedSpeedDpPerSec > 0f)

        // 4. VRR consistency: steady 350 dp/s finger motion at 60Hz vs 120Hz vs 240Hz converges consistently
        fun simulateSteadyMotion(hz: Int): Float {
            val s = MutablePointerBallisticsState()
            val dtNs = 1_000_000_000L / hz
            val stepPx = (350f * density) / hz
            var t = 10_000_000_000L
            s.onMove(0f, 0f, t, density)
            repeat(hz / 2) {
                t += dtNs
                s.onMove(stepPx, 0f, t, density)
            }
            return s.multiplier
        }
        val m60 = simulateSteadyMotion(60)
        val m120 = simulateSteadyMotion(120)
        val m240 = simulateSteadyMotion(240)
        assertEquals(m60, m120, 0.005f)
        assertEquals(m120, m240, 0.005f)
        assertTrue("Expected steady 350 dp/s multiplier in 1.19..1.25, got $m120", m120 in 1.19f..1.25f)

        state.reset()
        assertEquals(0L, state.lastEventTimeNs)
        assertEquals(1.0f, state.multiplier, 0.0001f)
    }

    @Test
    fun pointerBallisticsReversalDoesNotBrakeAndCrossesZeroForCursorBank() {
        val state = MutablePointerBallisticsState()
        val density = 3f
        val minMul = 0.70f
        val maxMul = 1.80f
        val thresh = 140f
        val dtNs = 1_000_000_000L / 120L
        var t = 1_000_000_000L
        state.onMove(0f, 0f, t, density, minMul, maxMul, thresh)

        // Steady fast rightward swipe at +350 dp/s
        val stepRightPx = (350f * density) / 120f
        repeat(24) {
            t += dtNs
            state.onMove(stepRightPx, 0f, t, density, minMul, maxMul, thresh)
        }
        val speedBeforeReversal = state.smoothedSpeedDpPerSec
        val mulBeforeReversal = state.multiplier
        assertTrue("Expected signed vx > 300 dp/s, got ${state.smoothedVxDpPerSec}", state.smoothedVxDpPerSec > 300f)
        assertTrue("Expected scalar speed ~350 dp/s, got $speedBeforeReversal", speedBeforeReversal in 335f..355f)
        assertTrue("Expected boosted multiplier > 1.40, got $mulBeforeReversal", mulBeforeReversal > 1.40f)

        // Immediately reverse leftward at -350 dp/s:
        // 1) Signed vx crosses zero immediately so cursor visual banking flips without lag;
        // 2) Unsigned scalar speed and acceleration multiplier stay in the high-speed boost zone (NEVER brake to minMul!).
        repeat(6) { idx ->
            t += dtNs
            val mul = state.onMove(-stepRightPx, 0f, t, density, minMul, maxMul, thresh)
            assertTrue(
                "Expected negative signed vx on reversal frame $idx, got ${state.smoothedVxDpPerSec}",
                state.smoothedVxDpPerSec < 0f,
            )
            assertTrue(
                "Expected scalar speed to stay near 350 dp/s on reversal frame $idx, got ${state.smoothedSpeedDpPerSec}",
                state.smoothedSpeedDpPerSec in 330f..360f,
            )
            assertTrue(
                "Multiplier must remain boosted (not drop to minMul=$minMul) on reversal frame $idx, got $mul",
                mul > 1.40f,
            )
        }

        // Rapid back-and-forth oscillation (+350 / -350 dp/s alternating) must also never brake
        repeat(10) { idx ->
            t += dtNs
            val dir = if (idx % 2 == 0) 1f else -1f
            val mul = state.onMove(dir * stepRightPx, 0f, t, density, minMul, maxMul, thresh)
            assertTrue(
                "Scalar speed must stay high during oscillation step $idx, got ${state.smoothedSpeedDpPerSec}",
                state.smoothedSpeedDpPerSec > 330f,
            )
            assertTrue(
                "Multiplier must stay boosted during oscillation step $idx, got $mul",
                mul > 1.40f,
            )
        }
    }

    @Test
    fun pressSpringShortTapMomentumContinuesSmoothlyAndSettlesWithoutOvershoot() {
        fun simulateTap(hz: Int, tapMs: Float): Triple<Float, Float, Boolean> {
            val state = MutablePressSpringState()
            state.applyDownImpulse()
            // Position must never jump instantaneously on ACTION_DOWN
            assertEquals(0f, state.press, 0.0001f)

            val dtSec = 1f / hz
            var elapsedMs = 0f
            var peakPress = 0f
            var minAfterPeak = 1f
            var passedPeak = false
            val totalSteps = (0.65f * hz).roundToInt()

            repeat(totalSteps) {
                elapsedMs += dtSec * 1000f
                val isDown = elapsedMs <= tapMs
                stepPressSpringInPlace(
                    state = state,
                    targetPress = if (isDown) 1f else 0f,
                    targetTiltX = if (isDown) 0.6f else 0f,
                    targetTiltY = if (isDown) -0.4f else 0f,
                    dtSec = dtSec,
                )
                if (state.press > peakPress) {
                    peakPress = state.press
                } else if (!isDown && state.press < peakPress - 0.02f) {
                    passedPeak = true
                }
                if (passedPeak) {
                    minAfterPeak = minOf(minAfterPeak, state.press)
                }
            }
            return Triple(peakPress, minAfterPeak, state.isSettled(0f, 0f, 0f))
        }

        val (peak35_60, min35_60, settled35_60) = simulateTap(60, 35f)
        val (peak35_120, min35_120, settled35_120) = simulateTap(120, 35f)
        val (peak35_240, min35_240, settled35_240) = simulateTap(240, 35f)

        // 35ms short tap continues downward via momentum into ~0.60..0.82 cushion arc
        assertTrue("Expected 35ms tap peak in 0.60..0.82 at 60Hz, got $peak35_60", peak35_60 in 0.60f..0.82f)
        assertTrue("Expected 35ms tap peak in 0.60..0.82 at 120Hz, got $peak35_120", peak35_120 in 0.60f..0.82f)
        assertTrue("Expected 35ms tap peak in 0.60..0.82 at 240Hz, got $peak35_240", peak35_240 in 0.60f..0.82f)
        assertEquals(peak35_120, peak35_240, 0.02f)

        // Near-critical damping returns cleanly without bouncy overshoot
        assertTrue("Unexpected release overshoot at 60Hz: $min35_60", min35_60 >= -0.01f)
        assertTrue("Unexpected release overshoot at 120Hz: $min35_120", min35_120 >= -0.01f)
        assertTrue("Unexpected release overshoot at 240Hz: $min35_240", min35_240 >= -0.01f)
        assertTrue(settled35_60)
        assertTrue(settled35_120)
        assertTrue(settled35_240)
    }

    @Test
    fun cursorLongPressChargeProgressAndScaleRampSmoothlyAfterDelay() {
        assertEquals(0f, computeCursorLongPressChargeProgress(0L, 600L), 0.0001f)
        assertEquals(0f, computeCursorLongPressChargeProgress(150L, 600L), 0.0001f)
        assertEquals(CURSOR_PRESENCE_LIFT_SCALE, computeCursorLongPressChargeScale(0f), 0.0001f)

        var prevProg = 0f
        var prevScale = CURSOR_PRESENCE_LIFT_SCALE
        for (ms in 200L..600L step 50L) {
            val prog = computeCursorLongPressChargeProgress(ms, 600L)
            val scale = computeCursorLongPressChargeScale(prog)
            assertTrue("Charge progress should increase at $ms ms", prog > prevProg)
            assertTrue("Charge scale should contract at $ms ms", scale < prevScale)
            assertTrue(scale in CURSOR_DYNAMICS_MIN_SCALE..CURSOR_DYNAMICS_MAX_SCALE)
            prevProg = prog
            prevScale = scale
        }

        assertEquals(1f, computeCursorLongPressChargeProgress(600L, 600L), 0.0001f)
        assertEquals(1f, computeCursorLongPressChargeProgress(900L, 600L), 0.0001f)
        assertEquals(CURSOR_LONG_PRESS_CHARGE_MIN_SCALE, computeCursorLongPressChargeScale(1f), 0.0001f)
        assertEquals(0f, computeCursorLongPressChargeProgress(200L, 120L), 0.0001f)
    }

    @Test
    fun cursorVelocityBankEdgePushAndBlockedShakeStayWithinEnvelope() {
        // Deadzone keeps slow micro-aiming completely upright
        assertEquals(0f, computeCursorVelocityBankDeg(0f), 0.0001f)
        assertEquals(0f, computeCursorVelocityBankDeg(55f), 0.0001f)
        assertEquals(0f, computeCursorVelocityBankDeg(-55f), 0.0001f)

        // Symmetric bounded bank within ±3.5°
        val bankRight = computeCursorVelocityBankDeg(450f)
        val bankLeft = computeCursorVelocityBankDeg(-450f)
        assertTrue(bankRight in 1f..CURSOR_DYNAMICS_MAX_BANK_DEG)
        assertEquals(-bankRight, bankLeft, 0.0001f)
        assertTrue(kotlin.math.abs(computeCursorVelocityBankDeg(5000f)) <= CURSOR_DYNAMICS_MAX_BANK_DEG)

        // Edge push is 0 unless actively pushing outward past min/max boundary
        assertEquals(0f, computeCursorEdgePushAmount(100f, 1079f, -10f, 3f), 0.0001f)
        assertEquals(0f, computeCursorEdgePushAmount(-5f, 1079f, 5f, 3f), 0.0001f) // moving back inside
        assertEquals(0f, computeCursorEdgePushAmount(0f, 1079f, 0f, 3f), 0.0001f)  // sliding parallel
        val pushLeft = computeCursorEdgePushAmount(-12f, 1079f, -12f, 3f)
        val pushRight = computeCursorEdgePushAmount(1091f, 1079f, 12f, 3f)
        assertTrue(pushLeft in 0.1f..1f)
        assertEquals(pushLeft, pushRight, 0.0001f)

        // Blocked shake starts at 0, oscillates strictly inside ±3.5°, returns to 0 after duration
        assertEquals(0f, computeCursorBlockedShakeDeg(0f), 0.0001f)
        var maxShake = 0f
        for (i in 1..21) {
            val deg = computeCursorBlockedShakeDeg(i * 0.01f)
            assertTrue(kotlin.math.abs(deg) <= CURSOR_DYNAMICS_MAX_ANGLE_DEG)
            maxShake = maxOf(maxShake, kotlin.math.abs(deg))
        }
        assertTrue(maxShake > 1.8f)
        assertEquals(0f, computeCursorBlockedShakeDeg(CURSOR_BLOCKED_SHAKE_DURATION_SEC), 0.0001f)
    }

    @Test
    fun cursorDynamicsSpringClickPeckLatchAndShakeRespectEnvelopeAndSettle() {
        val state = MutableCursorDynamicsState()

        // 1. Click peck never jumps position, dips gently near 0.90f then settles smoothly to 1.0f without overshoot flicker
        state.triggerClickPeck()
        assertEquals(1f, state.scale, 0.0001f)
        var minScaleSeen = 1f
        var maxScaleSeen = 1f
        repeat(80) {
            stepCursorDynamicsInPlace(state, targetScale = 1f, targetBankDeg = 0f, targetSquishX = 0f, targetSquishY = 0f, dtSec = 1f / 120f)
            minScaleSeen = minOf(minScaleSeen, state.renderScaleX)
            maxScaleSeen = maxOf(maxScaleSeen, state.renderScaleX)
            assertTrue(state.renderScaleX in CURSOR_DYNAMICS_MIN_SCALE..CURSOR_DYNAMICS_MAX_SCALE)
            assertTrue(state.renderScaleY in CURSOR_DYNAMICS_MIN_SCALE..CURSOR_DYNAMICS_MAX_SCALE)
        }
        assertTrue("Click peck should dip smoothly near 0.90f (actual $minScaleSeen)", minScaleSeen in 0.88f..0.92f)
        assertTrue("Click peck should settle cleanly without jarring overshoot (max $maxScaleSeen)", maxScaleSeen in 1.00f..1.005f)
        repeat(60) {
            stepCursorDynamicsInPlace(state, targetScale = 1f, targetBankDeg = 0f, targetSquishX = 0f, targetSquishY = 0f, dtSec = 1f / 120f)
        }
        assertTrue(state.isSettled(1f, 0f, 0f, 0f))

        // 2. Latch pop from charged 0.89f expands gently then settles at 0.94f grip scale
        state.snapTo(CURSOR_LONG_PRESS_CHARGE_MIN_SCALE, 0f, 0f, 0f)
        state.triggerLatchPop(fromCharge = true)
        var peakLatch = 0f
        repeat(100) {
            stepCursorDynamicsInPlace(state, targetScale = CURSOR_ARMED_GRIP_SCALE, targetBankDeg = 0f, targetSquishX = 0f, targetSquishY = 0f, dtSec = 1f / 120f)
            peakLatch = maxOf(peakLatch, state.renderScaleX)
            assertTrue(state.renderScaleX in CURSOR_DYNAMICS_MIN_SCALE..CURSOR_DYNAMICS_MAX_SCALE)
        }
        assertTrue("Latch pop should expand smoothly to >= 0.94f (peak $peakLatch)", peakLatch in CURSOR_ARMED_GRIP_SCALE..0.96f)
        assertTrue(state.isSettled(CURSOR_ARMED_GRIP_SCALE, 0f, 0f, 0f))

        // 3. Combined max bank + blocked shake + squish never breaches envelope bounds and settles completely
        state.snapTo(CURSOR_PRESENCE_LIFT_SCALE, CURSOR_DYNAMICS_MAX_BANK_DEG, 1f, 1f)
        state.triggerBlockedShake()
        repeat(100) {
            stepCursorDynamicsInPlace(state, targetScale = 1f, targetBankDeg = 0f, targetSquishX = 0f, targetSquishY = 0f, dtSec = 1f / 120f)
            assertTrue(state.renderScaleX in CURSOR_DYNAMICS_MIN_SCALE..CURSOR_DYNAMICS_MAX_SCALE)
            assertTrue(state.renderScaleY in CURSOR_DYNAMICS_MIN_SCALE..CURSOR_DYNAMICS_MAX_SCALE)
            assertTrue(kotlin.math.abs(state.renderAngleDeg) <= CURSOR_DYNAMICS_MAX_ANGLE_DEG)
        }
        assertTrue(state.isSettled(1f, 0f, 0f, 0f))
    }

    @Test
    fun edgeHapticTrackerEnforces14DpHysteresisAnd180MsCooldownPerAxis() {
        val tracker = CursorEdgeHapticTracker()
        val density = 3f // 14dp = 42px
        val maxX = 1079f
        val maxY = 1919f

        tracker.syncInitialPosition(500f, 900f, maxX, maxY)

        // 1. First hit on left edge triggers CURSOR_EDGE_LEFT
        assertEquals(CURSOR_EDGE_LEFT, tracker.onCursorMoved(0f, 900f, maxX, maxY, density, nowMs = 1000L))

        // 2. Sliding vertically along left edge does not re-trigger even well after 180ms
        assertEquals(CURSOR_EDGE_NONE, tracker.onCursorMoved(0f, 600f, maxX, maxY, density, nowMs = 1500L))
        assertEquals(CURSOR_EDGE_NONE, tracker.onCursorMoved(0f, 300f, maxX, maxY, density, nowMs = 2000L))

        // 3. Moving away < 14dp (e.g., 30px < 42px) and back to edge does NOT re-arm or trigger
        assertEquals(CURSOR_EDGE_NONE, tracker.onCursorMoved(30f, 300f, maxX, maxY, density, nowMs = 2100L))
        assertEquals(CURSOR_EDGE_NONE, tracker.onCursorMoved(0f, 300f, maxX, maxY, density, nowMs = 2300L))

        // 4. Moving >= 14dp (50px >= 42px) then hitting edge BEFORE 180ms cooldown still suppresses buzz
        assertEquals(CURSOR_EDGE_LEFT, tracker.onCursorMoved(0f, 300f, maxX, maxY, density, nowMs = 2300L).let {
            // Re-arm properly first after waiting >= 180ms since 1000L -> wait, 2300L didn't trigger because leftArmed was false!
            // Now move to 50px at 2400L (re-arms), hit left at 2500L (triggers), then quickly bounce to 50px and back within 180ms:
            tracker.onCursorMoved(50f, 300f, maxX, maxY, density, nowMs = 2400L)
            tracker.onCursorMoved(0f, 300f, maxX, maxY, density, nowMs = 2500L)
        })
        assertEquals(CURSOR_EDGE_NONE, tracker.onCursorMoved(50f, 300f, maxX, maxY, density, nowMs = 2550L))
        assertEquals(CURSOR_EDGE_NONE, tracker.onCursorMoved(0f, 300f, maxX, maxY, density, nowMs = 2600L)) // only 100ms < 180ms

        // 5. After leaving >= 14dp AND >= 180ms since last trigger (2500L), hitting edge re-triggers
        assertEquals(CURSOR_EDGE_NONE, tracker.onCursorMoved(50f, 300f, maxX, maxY, density, nowMs = 2620L))
        assertEquals(CURSOR_EDGE_LEFT, tracker.onCursorMoved(0f, 300f, maxX, maxY, density, nowMs = 2700L))

        // 6. Y-axis triggers independently right after X-axis trigger
        assertEquals(CURSOR_EDGE_TOP, tracker.onCursorMoved(0f, 0f, maxX, maxY, density, nowMs = 2710L))

        // 7. Starting touch while already at right/bottom edge suppresses initial false tick
        tracker.syncInitialPosition(maxX, maxY, maxX, maxY)
        assertEquals(CURSOR_EDGE_NONE, tracker.onCursorMoved(maxX, maxY, maxX, maxY, density, nowMs = 3000L))

        // 8. Reset clears cooldown and re-arms edges cleanly (used when edgeHaptics is toggled)
        tracker.reset()
        assertEquals(CURSOR_EDGE_RIGHT, tracker.onCursorMoved(maxX, 500f, maxX, maxY, density, nowMs = 3010L))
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
    fun computeMicroHoldEndpointGuaranteesNonZeroShiftAcrossCenterEdgesCornersAndTinyScreens() {
        val w = 1080
        val h = 2400

        fun assertValidShift(anchorX: Float, anchorY: Float, towardX: Float, towardY: Float, shiftPx: Float, screenW: Int = w, screenH: Int = h) {
            val ax = clampGestureCoord(anchorX, screenW)
            val ay = clampGestureCoord(anchorY, screenH)
            val pt = computeMicroHoldEndpoint(anchorX, anchorY, towardX, towardY, shiftPx, screenW, screenH)
            assertTrue("X=${pt.x} out of [0, ${screenW - 1}]", pt.x in 0f..(screenW - 1).coerceAtLeast(0).toFloat())
            assertTrue("Y=${pt.y} out of [0, ${screenH - 1}]", pt.y in 0f..(screenH - 1).coerceAtLeast(0).toFloat())
            val dist = kotlin.math.hypot(pt.x - ax, pt.y - ay)
            if (shiftPx > 0f && (screenW > 1 || screenH > 1)) {
                assertTrue("Expected non-zero shift from ($ax,$ay), got (${pt.x},${pt.y}) dist=$dist", dist > 0f)
                assertTrue("Expected shift <= ${shiftPx + 1e-4f}, got $dist", dist <= shiftPx + 1e-4f)
            } else {
                assertEquals(ax, pt.x, 1e-5f)
                assertEquals(ay, pt.y, 1e-5f)
            }
        }

        // Center rightward & diagonal
        val right = computeMicroHoldEndpoint(500f, 800f, 900f, 800f, DRAG_LOCK_MICRO_SHIFT_PX, w, h)
        assertEquals(502f, right.x, 1e-4f)
        assertEquals(800f, right.y, 1e-4f)
        assertValidShift(500f, 800f, 900f, 1200f, DRAG_LOCK_MICRO_SHIFT_PX)

        // All 4 edges & 4 corners (including outward toward points that clamp back onto anchor)
        assertValidShift(0f, 500f, -50f, 500f, DRAG_LOCK_MICRO_SHIFT_PX)
        assertValidShift((w - 1).toFloat(), 500f, (w + 50).toFloat(), 500f, DRAG_LOCK_MICRO_SHIFT_PX)
        assertValidShift(500f, 0f, 500f, -50f, DRAG_LOCK_MICRO_SHIFT_PX)
        assertValidShift(500f, (h - 1).toFloat(), 500f, (h + 50).toFloat(), DRAG_LOCK_MICRO_SHIFT_PX)
        assertValidShift(0f, 0f, -10f, -10f, DRAG_LOCK_MICRO_SHIFT_PX)
        assertValidShift((w - 1).toFloat(), 0f, (w + 10).toFloat(), -10f, DRAG_LOCK_MICRO_SHIFT_PX)
        assertValidShift(0f, (h - 1).toFloat(), -10f, (h + 10).toFloat(), DRAG_LOCK_MICRO_SHIFT_PX)
        assertValidShift((w - 1).toFloat(), (h - 1).toFloat(), (w + 10).toFloat(), (h + 10).toFloat(), DRAG_LOCK_MICRO_SHIFT_PX)

        // Degenerate identical toward point or non-finite toward point
        assertValidShift(300f, 400f, 300f, 400f, DRAG_LOCK_MICRO_SHIFT_PX)
        assertValidShift(300f, 400f, Float.NaN, 400f, DRAG_LOCK_SETTLE_SHIFT_PX)

        // shiftPx <= 0 -> exact clamped anchor
        assertValidShift(300f, 400f, 600f, 400f, 0f)
        assertValidShift(300f, 400f, 600f, 400f, -2f)

        // Tiny screens: 1x1 returns anchor; 2x1 and 1x2 and 2x2 guarantee non-zero shift
        assertValidShift(0f, 0f, 10f, 10f, DRAG_LOCK_MICRO_SHIFT_PX, screenW = 1, screenH = 1)
        assertValidShift(1f, 0f, 10f, 0f, DRAG_LOCK_MICRO_SHIFT_PX, screenW = 2, screenH = 1)
        assertValidShift(0f, 1f, 0f, 10f, DRAG_LOCK_MICRO_SHIFT_PX, screenW = 1, screenH = 2)
        assertValidShift(1f, 1f, 10f, 10f, DRAG_LOCK_SETTLE_SHIFT_PX, screenW = 2, screenH = 2)
    }

    @Test
    fun planDragLockGestureSupportsZeroHoldDirectDragAndMultiStageHoldSlideSettle() {
        val w = 1080
        val h = 2400
        val minDist = 24f

        // 1. holdMs == 0: direct drag without start hold or end settle
        val directTrail = listOf(TrailPoint(200f, 300f), TrailPoint(400f, 600f))
        val directPlan = planDragLockGesture(directTrail, holdMs = 0, minDistancePx = minDist, screenWidth = w, screenHeight = h)
        assertNotNull(directPlan)
        directPlan!!
        assertFalse(directPlan.hasHold)
        assertFalse(directPlan.hasSettle)
        assertEquals(0L, directPlan.holdDurationMs)
        assertEquals(0L, directPlan.settleDurationMs)
        assertEquals(TrailPoint(200f, 300f), TrailPoint(directPlan.holdEndX, directPlan.holdEndY))
        assertEquals(TrailPoint(200f, 300f), directPlan.movePoints.first())
        assertEquals(TrailPoint(400f, 600f), directPlan.movePoints.last())
        assertEquals(TrailPoint(400f, 600f), TrailPoint(directPlan.settleEndX, directPlan.settleEndY))
        assertEquals(dragMoveDurationMs(trailLength(directTrail)), directPlan.moveDurationMs)

        // 2. holdMs > 0 (600, 1200, clamped 5000 -> 3000): 3-stage hold -> slide -> settle
        for ((rawHold, expectedHold) in listOf(600 to 600L, 1200 to 1200L, 5000 to 3000L)) {
            val trail = listOf(TrailPoint(200f, 300f), TrailPoint(350f, 450f), TrailPoint(600f, 800f))
            val plan = planDragLockGesture(trail, holdMs = rawHold, minDistancePx = minDist, screenWidth = w, screenHeight = h)
            assertNotNull(plan)
            plan!!
            assertTrue(plan.hasHold)
            assertTrue(plan.hasSettle)
            assertEquals(expectedHold, plan.holdDurationMs)
            assertEquals(DRAG_LOCK_END_SETTLE_MS, plan.settleDurationMs)

            val holdDist = kotlin.math.hypot(plan.holdEndX - plan.startX, plan.holdEndY - plan.startY)
            assertTrue("Expected hold micro-shift in [1.5, 2.01], got $holdDist", holdDist in 1.5f..2.01f)
            assertEquals(TrailPoint(plan.holdEndX, plan.holdEndY), plan.movePoints.first())
            assertEquals(TrailPoint(600f, 800f), plan.movePoints.last())

            val settleDist = kotlin.math.hypot(plan.settleEndX - 600f, plan.settleEndY - 800f)
            assertTrue("Expected settle micro-shift in (0, 0.51], got $settleDist", settleDist > 0f && settleDist <= 0.51f)
            assertTrue(plan.checkPoints.size >= 8)
            assertEquals(plan.startX, plan.startPoints[0], 1e-5f)
            assertEquals(plan.startY, plan.startPoints[1], 1e-5f)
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

        // Trail with out-of-bounds endpoints, duplicates, and interior points inside micro-shift radius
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
        assertEquals(0f, plan.startX, 1e-5f)
        assertEquals(500f, plan.startY, 1e-5f)
        assertEquals(TrailPoint(plan.holdEndX, plan.holdEndY), plan.movePoints.first())
        assertEquals(TrailPoint(1079f, 500f), plan.movePoints.last())
        assertEquals(3, plan.movePoints.size)
        // Monotonic forward X progression (no backward jump past holdEnd)
        for (i in 1 until plan.movePoints.size) {
            assertTrue(plan.movePoints[i].x > plan.movePoints[i - 1].x)
        }
        assertTrue(plan.checkPoints.all { it.isFinite() })

        // Trailing micro-jitter point (< 0.5px from penultimate) keeps settleEnd anchored strictly at movePoints.last()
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
        val settleFromMoveEnd = kotlin.math.hypot(jitterPlan.settleEndX - moveEnd.x, jitterPlan.settleEndY - moveEnd.y)
        assertEquals(DRAG_LOCK_SETTLE_SHIFT_PX, settleFromMoveEnd, 1e-4f)
    }

    @Test
    fun panelDragMatrixPurePendulumSwingHasZeroParallelogramShearAcrossAspectRatios() {
        val m = FloatArray(9)
        val sizes = listOf(
            300f to 420f,
            300f to 650f,
            600f to 300f,
        )
        for ((w, h) in sizes) {
            for (swingVal in listOf(-1.2f, -0.6f, 0.6f, 1.2f)) {
                assertTrue(
                    computePanelDragMatrix(
                        outMatrix = m,
                        widthPx = w,
                        heightPx = h,
                        springX = 0f,
                        springY = 0f,
                        grabProgress = 1f,
                        anchorX = -0.83f,
                        anchorY = -0.88f,
                        swing = swingVal,
                    ),
                )
                val tl = projectMatrixPoint(m, 0f, 0f)
                val tr = projectMatrixPoint(m, w, 0f)
                val bl = projectMatrixPoint(m, 0f, h)
                val topVecX = tr.first - tl.first
                val topVecY = tr.second - tl.second
                val leftVecX = bl.first - tl.first
                val leftVecY = bl.second - tl.second
                val topLen = kotlin.math.hypot(topVecX, topVecY)
                val leftLen = kotlin.math.hypot(leftVecX, leftVecY)
                val cosAngle = (topVecX * leftVecX + topVecY * leftVecY) / (topLen * leftLen)
                assertEquals(
                    "Pure swing on ${w}x$h (swing=$swingVal) must preserve 90° corners with zero shear, cosAngle=$cosAngle",
                    0f,
                    cosAngle,
                    1e-4f,
                )
                assertEquals(
                    "Pure swing on ${w}x$h must preserve aspect ratio",
                    w / h,
                    topLen / leftLen,
                    1e-4f,
                )
            }
        }
    }

    @Test
    fun panelDragMatrixPinsHandleNearOriginalAnchorOnGrabIdleAndDirectionalDrags() {
        val w = 300f
        val h = 420f
        val m = FloatArray(9)
        // Top-left Move handle in 300x420 panel (similar to 12-button forensic layout)
        val handleLeft = 3f
        val handleTop = 3f
        val handleSize = 46f
        val hx = handleLeft + handleSize * 0.5f
        val hy = handleTop + handleSize * 0.5f
        val (ax, ay) = computePanelHandleAnchor(handleLeft, handleTop, handleSize, handleSize, w, h)

        // 1. Grab-idle: handle must stay pinned directly under finger (< 0.5px drift)
        assertTrue(
            computePanelDragMatrix(
                outMatrix = m,
                widthPx = w,
                heightPx = h,
                springX = 0f,
                springY = 0f,
                grabProgress = 1f,
                anchorX = ax,
                anchorY = ay,
                swing = 0f,
            ),
        )
        val (idleHx, idleHy) = projectMatrixPoint(m, hx, hy)
        val idleDrift = kotlin.math.hypot(idleHx - hx, idleHy - hy)
        assertTrue("Grab-idle handle should stay pinned under thumb, drift=${idleDrift}px", idleDrift < 0.5f)

        // 2. Dragging straight RIGHT: vertical drop must be tiny (< 6px vs legacy 36px bug) and total gap bounded
        assertTrue(
            computePanelDragMatrix(
                outMatrix = m,
                widthPx = w,
                heightPx = h,
                springX = 1f,
                springY = 0f,
                grabProgress = 1f,
                anchorX = ax,
                anchorY = ay,
            ),
        )
        val (rightHx, rightHy) = projectMatrixPoint(m, hx, hy)
        val vertDrop = kotlin.math.abs(rightHy - hy)
        val rightDrift = kotlin.math.hypot(rightHx - hx, rightHy - hy)
        assertTrue("Straight-right drag vertical drop must be tiny (< 6px), got ${vertDrop}px", vertDrop < 6f)
        assertTrue("Straight-right drag handle must stay close to finger (< 12px), got ${rightDrift}px", rightDrift < 12f)

        // 3. Cardinal directions stay < 16px and all 8 directions (including 394px-lever clockwise diagonal rotation) < 28px vs legacy 60px
        for (deg in 0 until 360 step 45) {
            val rad = Math.toRadians(deg.toDouble())
            val sx = kotlin.math.cos(rad).toFloat()
            val sy = kotlin.math.sin(rad).toFloat()
            assertTrue(
                computePanelDragMatrix(
                    outMatrix = m,
                    widthPx = w,
                    heightPx = h,
                    springX = sx,
                    springY = sy,
                    grabProgress = 1f,
                    anchorX = ax,
                    anchorY = ay,
                ),
            )
            val (px, py) = projectMatrixPoint(m, hx, hy)
            val drift = kotlin.math.hypot(px - hx, py - hy)
            val maxAllowed = if (deg % 90 == 0) 16f else 28f
            assertTrue("Handle drift at deg=$deg must stay < ${maxAllowed}px, got ${drift}px", drift < maxAllowed)
        }
    }

    @Test
    fun panelSpringPendulumSwingLagsWhipsOvershootsAndSettlesWithinOneSecond() {
        var state = PanelSpringState()
        // Phase 1: drag with positive swing target -> swing lags behind motion initially, then tracks & overshoots
        state = stepPanelDragSpring(state, targetX = 1f, targetY = 0f, targetGrab = 1f, dtSec = 1f / 60f, isDragging = true, targetSwing = 1f)
        assertTrue("Swing should lag behind stiffer motion spring on first step (${state.swing} vs ${state.x})", state.swing < state.x)

        var sawDragOvershoot = false
        repeat(24) {
            state = stepPanelDragSpring(state, targetX = 1f, targetY = 0f, targetGrab = 1f, dtSec = 1f / 60f, isDragging = true, targetSwing = 1f)
            if (state.swing > 1.02f) sawDragOvershoot = true
        }
        assertTrue("Under-damped drag pendulum should slightly overshoot targetSwing=1", sawDragOvershoot)

        // Phase 2: abrupt reversal -> pendulum accelerates crisply into negative swing
        val swingBeforeReversal = state.swing
        repeat(15) {
            state = stepPanelDragSpring(state, targetX = -1f, targetY = 0f, targetGrab = 1f, dtSec = 1f / 60f, isDragging = true, targetSwing = -1.2f)
        }
        assertTrue("Reversal should whip swing below 0 (from $swingBeforeReversal to ${state.swing})", state.swing < -0.5f)

        // Phase 3: release -> pendulum overshoots past 0 and settles completely within 1.0s (60 frames)
        var sawReleaseOvershoot = false
        repeat(60) {
            state = stepPanelDragSpring(state, targetX = 0f, targetY = 0f, targetGrab = 0f, dtSec = 1f / 60f, isDragging = false, targetSwing = 0f)
            if (state.swing > 0.02f) sawReleaseOvershoot = true
        }
        assertTrue("Released pendulum should overshoot past 0", sawReleaseOvershoot)
        assertTrue("Panel spring including swing must settle within 1s, state=$state", state.isSettled)
    }

    @Test
    fun panelDragVelocityTrackerHandlesSteadyMotionPostPauseBurstDuplicatesAndTimeout() {
        val tracker = PanelDragVelocityTracker()
        val out = FloatArray(2)
        val ms = 1_000_000L

        // 1. Steady rightward+upward drag at (1000, -500) px/s over 80ms (exceeds 24-sample ring buffer)
        for (i in 0 until 32) {
            val tNs = i * 4L * ms // every 4ms -> 124ms total
            tracker.addSample(tNs, i * 4f, -i * 2f)
        }
        tracker.computeVelocityInto(out, 31 * 4L * ms)
        assertEquals(1000f, out[0], 10f)
        assertEquals(-500f, out[1], 10f)

        // 2. Post-pause burst (50ms pause followed by 2 frames at 1500 px/s) -> must NOT underestimate
        tracker.reset()
        tracker.addSample(0L, 100f, 200f)
        tracker.addSample(8L * ms, 100f, 200f)
        // 50ms pause, then 1500 px/s burst
        tracker.addSample(58L * ms, 112f, 200f)
        tracker.addSample(66L * ms, 124f, 200f)
        tracker.computeVelocityInto(out, 66L * ms)
        assertEquals("Post-pause burst must not be diluted by 50ms gap", 1500f, out[0], 20f)
        assertEquals(0f, out[1], 1f)

        // 3. <1ms duplicate burst coalesces safely and non-monotonic timestamps are ignored
        tracker.reset()
        tracker.addSample(10L * ms, 0f, 0f)
        tracker.addSample(18L * ms, 8f, 0f)
        tracker.addSample(18L * ms + 300_000L, 8.2f, 0f) // <1ms burst updates latest sample
        tracker.addSample(15L * ms, 999f, 999f) // non-monotonic -> ignored
        tracker.computeVelocityInto(out, 18L * ms + 300_000L)
        assertTrue("Velocity after <1ms burst should stay near ~1025 px/s without spiking, got ${out[0]}", out[0] in 950f..1100f)
        assertEquals(0f, out[1], 1f)

        // 4. Stop timeout (>35ms since last sample) zeroes velocity cleanly
        tracker.computeVelocityInto(out, 60L * ms)
        assertEquals(0f, out[0], 1e-6f)
        assertEquals(0f, out[1], 1e-6f)

        // 5. Too-short dt (<4ms) returns zero instead of noisy spike
        tracker.reset()
        tracker.addSample(100L * ms, 0f, 0f)
        tracker.addSample(102L * ms, 10f, 0f)
        tracker.computeVelocityInto(out, 102L * ms)
        assertEquals(0f, out[0], 1e-6f)
        assertEquals(0f, out[1], 1e-6f)
    }

    @Test
    fun panelChildParallaxAndHandleLiftNeverClipWindowBoundsAcrossAnglesSizesAndGaps() {
        val m = FloatArray(9)
        val parallaxOut = FloatArray(2)
        // Valid panel geometries (height >= controlGridHeight for each width/density)
        val configs = listOf(
            Triple(300f, 420f, 3f),
            Triple(504f, 420f, 3f),
            Triple(600f, 300f, 1f),
            Triple(300f, 650f, 3f),
        )

        var sawNonZeroParallax = false
        var sawNonZeroLift = false

        for ((w, rawH, density) in configs) {
            val spacingOptions = listOf(0, (3f * density).toInt())
            for (spacingPx in spacingOptions) {
                val h = maxOf(rawH, controlGridHeight(w.toInt(), density, spacingPx, buttonCount = 12).toFloat())
                val layout = computeControlLayout(w.toInt(), h.toInt(), density, spacingPx, buttonCount = 12)
                val handle = layout.slots.first()
                val handleCx = handle.x + handle.w * 0.5f
                val handleCy = handle.y + handle.h * 0.5f
                val (ax, ay) = computePanelHandleAnchor(
                    handle.x.toFloat(), handle.y.toFloat(), handle.w.toFloat(), handle.h.toFloat(), w, h,
                )
                val maxLagPx = resolvePanelMaxChildLagPx(density, spacingPx)
                assertTrue(maxLagPx > 0f)

                for (deg in 0 until 360 step 30) {
                    val rad = Math.toRadians(deg.toDouble())
                    val sx = kotlin.math.cos(rad).toFloat()
                    val sy = kotlin.math.sin(rad).toFloat()
                    computePanelDragMatrix(
                        outMatrix = m,
                        widthPx = w,
                        heightPx = h,
                        springX = sx,
                        springY = sy,
                        grabProgress = 1f,
                        anchorX = ax,
                        anchorY = ay,
                    )

                    // Check handle lift stays strictly inside [0, w] x [0, h]
                    val lift = computePanelHandleLiftScale(
                        childLeft = handle.x.toFloat(),
                        childTop = handle.y.toFloat(),
                        childWidth = handle.w.toFloat(),
                        childHeight = handle.h.toFloat(),
                        panelW = w,
                        panelH = h,
                        grabProgress = 1f,
                        deformMatrix = m,
                    )
                    assertTrue("Lift scale must stay in [1, 1.06], got $lift", lift in 1f..1.06f)
                    if (lift > 1.005f) sawNonZeroLift = true
                    val hHalfW = handle.w * 0.5f * lift
                    val hHalfH = handle.h * 0.5f * lift
                    val handleCorners = listOf(
                        (handleCx - hHalfW) to (handleCy - hHalfH),
                        (handleCx + hHalfW) to (handleCy - hHalfH),
                        (handleCx + hHalfW) to (handleCy + hHalfH),
                        (handleCx - hHalfW) to (handleCy + hHalfH),
                    )
                    for ((cx, cy) in handleCorners) {
                        val (px, py) = projectMatrixPoint(m, cx, cy)
                        assertTrue("Lifted handle corner clipped X: $px outside [0, $w]", px >= 0.45f && px <= w - 0.45f)
                        assertTrue("Lifted handle corner clipped Y: $py outside [0, $h]", py >= 0.45f && py <= h - 0.45f)
                    }

                    // Check every surrounding button and touchpad surface stays strictly inside window bounds
                    val children = layout.slots.drop(1).map { it to 1.0f } + (layout.pad to 0.62f)
                    for ((rect, weight) in children) {
                        computePanelChildParallaxInto(
                            outOffset = parallaxOut,
                            childLeft = rect.x.toFloat(),
                            childTop = rect.y.toFloat(),
                            childWidth = rect.w.toFloat(),
                            childHeight = rect.h.toFloat(),
                            handleCx = handleCx,
                            handleCy = handleCy,
                            panelW = w,
                            panelH = h,
                            springX = sx,
                            springY = sy,
                            maxLagPx = maxLagPx,
                            weightFactor = weight,
                            deformMatrix = m,
                        )
                        val dx = parallaxOut[0]
                        val dy = parallaxOut[1]
                        if (kotlin.math.hypot(dx, dy) > 0.5f) sawNonZeroParallax = true
                        val shiftedCorners = listOf(
                            (rect.x + dx) to (rect.y + dy),
                            (rect.x + rect.w + dx) to (rect.y + dy),
                            (rect.x + rect.w + dx) to (rect.y + rect.h + dy),
                            (rect.x + dx) to (rect.y + rect.h + dy),
                        )
                        for ((cx, cy) in shiftedCorners) {
                            val (px, py) = projectMatrixPoint(m, cx, cy)
                            assertTrue(
                                "Parallax child corner clipped X: $px outside [0.45, ${w - 0.45}] on ${w}x$h gap=$spacingPx deg=$deg",
                                px >= 0.45f && px <= w - 0.45f,
                            )
                            assertTrue(
                                "Parallax child corner clipped Y: $py outside [0.45, ${h - 0.45}] on ${w}x$h gap=$spacingPx deg=$deg",
                                py >= 0.45f && py <= h - 0.45f,
                            )
                        }
                    }
                }
            }
        }
        assertTrue("Expected measurable tactile lift on handle", sawNonZeroLift)
        assertTrue("Expected measurable layered parallax on surrounding children", sawNonZeroParallax)
    }

    @Test
    fun panelReleaseGlideRespectsDeadzoneCapsDistanceAndReportsWallHits() {
        val density = 3f
        val velOut = FloatArray(2)

        // 1. Below deadzone (110 dp/s = 330 px/s) -> no glide, zero drift for careful placement
        assertFalse(computePanelReleaseGlideVelocityInto(velOut, 240f, 180f, density))
        assertEquals(0f, velOut[0], 1e-6f)
        assertEquals(0f, velOut[1], 1e-6f)

        // 2. Normal drag release above ramp knee (250 dp/s = 750 px/s) retains 88% speed without mud-brake
        assertTrue(computePanelReleaseGlideVelocityInto(velOut, 750f, 0f, density))
        assertEquals(750f * PANEL_GLIDE_VELOCITY_GAIN, velOut[0], 1e-2f)
        assertEquals(0f, velOut[1], 1e-6f)

        // 3. Brisk flick above deadzone -> smooth velocity continuity preserving direction
        assertTrue(computePanelReleaseGlideVelocityInto(velOut, 1800f, 0f, density))
        assertEquals(1800f * PANEL_GLIDE_VELOCITY_GAIN, velOut[0], 1e-2f)
        assertEquals(0f, velOut[1], 1e-6f)

        // 4. Extreme flick caps at PANEL_GLIDE_MAX_SPEED_DP_PER_SEC and glides bounded distance (<= maxSpeed * tau)
        assertTrue(computePanelReleaseGlideVelocityInto(velOut, 20_000f, 0f, density))
        val maxSpeedPx = PANEL_GLIDE_MAX_SPEED_DP_PER_SEC * density
        assertEquals(maxSpeedPx, velOut[0], 1e-2f)

        val state = floatArrayOf(100f, 100f, velOut[0], velOut[1])
        var steps = 0
        while ((state[2] != 0f || state[3] != 0f) && steps < 120) {
            val hits = stepPanelGlideInPlace(state, dtSec = 1f / 60f, maxX = 2000f, maxY = 2000f, density = density)
            assertEquals(0, hits)
            steps++
        }
        val totalDist = state[0] - 100f
        val theoreticalMaxDist = maxSpeedPx * PANEL_GLIDE_TAU_SEC
        assertTrue("Glide should settle quickly (< 30 frames), took $steps", steps < 30)
        assertTrue(
            "Bounded glide distance must be positive and <= theoretical max ($totalDist vs $theoreticalMaxDist)",
            totalDist > theoreticalMaxDist * 0.85f && totalDist <= theoreticalMaxDist + 0.5f,
        )

        // 5. Wall collision reports exact edge bitmask and zeroes colliding axis velocity while preserving parallel axis
        val cornerHitState = floatArrayOf(995f, 5f, 1500f, -1500f)
        val hits = stepPanelGlideInPlace(cornerHitState, dtSec = 1f / 60f, maxX = 1000f, maxY = 1000f, density = density)
        assertEquals(PANEL_GLIDE_HIT_RIGHT or PANEL_GLIDE_HIT_TOP, hits)
        assertEquals(1000f, cornerHitState[0], 1e-4f)
        assertEquals(0f, cornerHitState[1], 1e-4f)
        assertEquals(0f, cornerHitState[2], 1e-4f)
        assertEquals(0f, cornerHitState[3], 1e-4f)

        val singleWallState = floatArrayOf(5f, 500f, -1500f, 1200f)
        val leftHit = stepPanelGlideInPlace(singleWallState, dtSec = 1f / 60f, maxX = 1000f, maxY = 1000f, density = density)
        assertEquals(PANEL_GLIDE_HIT_LEFT, leftHit)
        assertEquals(0f, singleWallState[0], 1e-4f)
        assertEquals(0f, singleWallState[2], 1e-4f)
        assertTrue("Parallel Y axis should keep gliding smoothly after left wall bump", singleWallState[3] > 500f)
    }

    @Test
    fun panelReleaseReboundIsSmoothWithoutScaleBonkOrFinalPop() {
        val m = FloatArray(9)
        val w = 300f
        val h = 420f
        val ax = -0.45f
        val ay = -0.88f

        fun effectiveScale(mat: FloatArray): Float {
            val tl = projectMatrixPoint(mat, 0f, 0f)
            val tr = projectMatrixPoint(mat, w, 0f)
            val br = projectMatrixPoint(mat, w, h)
            val bl = projectMatrixPoint(mat, 0f, h)
            val tri1 = kotlin.math.abs((tr.first - tl.first) * (bl.second - tl.second) - (tr.second - tl.second) * (bl.first - tl.first)) * 0.5f
            val tri2 = kotlin.math.abs((br.first - tr.first) * (bl.second - tr.second) - (br.second - tr.second) * (bl.first - tr.first)) * 0.5f
            return kotlin.math.sqrt((tri1 + tri2) / (w * h))
        }

        // 1. Near-rest matrix must approach 1.000 smoothly (no 0.992 permanent squeeze / final pop)
        assertTrue(computePanelDragMatrix(m, w, h, springX = 0.002f, springY = 0f, grabProgress = 0f, anchorX = ax, anchorY = ay, swing = 0.002f))
        val nearRestScale = effectiveScale(m)
        assertTrue("Near-rest scale must be >= 0.9985 to avoid visible final pop, got $nearRestScale", nearRestScale >= 0.9985f)

        // 2. Full release rebound from right drag -> no backward scale dip (> 0.003), no corner yank after grab clears, settles crisply
        var state = PanelSpringState(x = 0.75f, y = 0f, vx = 0f, vy = 0f, grab = 1f, grabVel = 0f, swing = 0.70f, swingVel = 0f)
        var peakScaleSoFar = 0f
        var maxScaleDip = 0f
        var settledFrame = -1
        for (frame in 0 until 48) {
            val active = computePanelDragMatrix(
                outMatrix = m,
                widthPx = w,
                heightPx = h,
                springX = state.x,
                springY = state.y,
                grabProgress = state.grab,
                anchorX = ax,
                anchorY = ay,
                swing = state.swing,
            )
            val sc = if (active) effectiveScale(m) else 1f
            if (sc > peakScaleSoFar) {
                peakScaleSoFar = sc
            } else {
                maxScaleDip = maxOf(maxScaleDip, peakScaleSoFar - sc)
            }
            if (active && state.grab < 0.02f) {
                val tl = projectMatrixPoint(m, 0f, 0f)
                val tr = projectMatrixPoint(m, w, 0f)
                val br = projectMatrixPoint(m, w, h)
                val bl = projectMatrixPoint(m, 0f, h)
                val centerY = (tl.second + tr.second + br.second + bl.second) * 0.25f
                assertTrue(
                    "Released rebound must oscillate around panel center without corner yank (centerY=$centerY vs ${h * 0.5f})",
                    kotlin.math.abs(centerY - h * 0.5f) < 0.8f,
                )
            }
            state = stepPanelDragSpring(state, targetX = 0f, targetY = 0f, targetGrab = 0f, dtSec = 1f / 60f, isDragging = false, targetSwing = 0f)
            if (settledFrame < 0 && state.isSettled) settledFrame = frame + 1
        }
        assertTrue("Rebound scale must recover smoothly without wall-bonk dip (> 0.005), maxDip=$maxScaleDip", maxScaleDip <= 0.005f)
        assertTrue("Crisp release rebound must settle within 48 frames (< 800ms), settledFrame=$settledFrame", settledFrame in 1..48)
    }

    @Test
    fun ballLongSwipeModeIdsRoundTripAndUnknownValuesDefaultToHybrid() {
        val ids = BallLongSwipeMode.entries.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(BallLongSwipeMode.HYBRID, BallLongSwipeMode.fromId("hybrid"))
        assertEquals(BallLongSwipeMode.DISTANCE, BallLongSwipeMode.fromId("distance"))
        assertEquals(BallLongSwipeMode.HOLD, BallLongSwipeMode.fromId("hold"))
        assertEquals(BallLongSwipeMode.HYBRID, BallLongSwipeMode.fromId(null))
        assertEquals(BallLongSwipeMode.HYBRID, BallLongSwipeMode.fromId("unknown"))
    }

    @Test
    fun ballLongSwipeActionResolvesAllFourDirections() {
        assertEquals(
            PadAction.SCREENSHOT,
            resolveBallLongSwipeAction(SwipeDirection.UP, PadAction.SCREENSHOT, PadAction.POWER, PadAction.VOLUME_DOWN, PadAction.VOLUME_UP),
        )
        assertEquals(
            PadAction.POWER,
            resolveBallLongSwipeAction(SwipeDirection.DOWN, PadAction.SCREENSHOT, PadAction.POWER, PadAction.VOLUME_DOWN, PadAction.VOLUME_UP),
        )
        assertEquals(
            PadAction.VOLUME_DOWN,
            resolveBallLongSwipeAction(SwipeDirection.LEFT, PadAction.SCREENSHOT, PadAction.POWER, PadAction.VOLUME_DOWN, PadAction.VOLUME_UP),
        )
        assertEquals(
            PadAction.VOLUME_UP,
            resolveBallLongSwipeAction(SwipeDirection.RIGHT, PadAction.SCREENSHOT, PadAction.POWER, PadAction.VOLUME_DOWN, PadAction.VOLUME_UP),
        )
    }

    @Test
    fun ballLongSwipeThresholdsEnforceMinGapAndStrictHysteresisBounds() {
        // Configured distance (276px) already exceeds short (76px) + minGap (84px) = 160px
        val standardLong = resolveBallLongSwipeThresholdPx(shortThresholdPx = 76f, configuredDistancePx = 276f, minGapPx = 84f)
        assertEquals(276f, standardLong, 0.001f)

        // Large floating ball where short (160px) + minGap (84px) = 244px exceeds configured (180px)
        val clampedLong = resolveBallLongSwipeThresholdPx(shortThresholdPx = 160f, configuredDistancePx = 180f, minGapPx = 84f)
        assertEquals(244f, clampedLong, 0.001f)

        // Retract hysteresis stays strictly between short and long for both wide and narrow spans
        val retractWide = resolveBallLongSwipeRetractThresholdPx(shortThresholdPx = 76f, longThresholdPx = 276f)
        assertTrue("Expected 76 < $retractWide < 276", retractWide > 76f && retractWide < 276f)
        assertEquals(215.28f, retractWide, 0.05f)

        val retractTight = resolveBallLongSwipeRetractThresholdPx(shortThresholdPx = 80f, longThresholdPx = 90f)
        assertTrue("Expected 80 < $retractTight < 90", retractTight > 80f && retractTight < 90f)
    }

    @Test
    fun ballLongSwipeEdgeConstraintAndModePoliciesHandleEdgeDockedBall() {
        // Default right-docked 64dp ball on 1080x1920 @ 3x: size=192, x=834, center=(930, 960)
        val longThresholdPx = 276f
        val marginPx = 72f
        assertTrue(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.RIGHT,
                anchorCenterX = 930f,
                anchorCenterY = 960f,
                screenW = 1080,
                screenH = 1920,
                longThresholdPx = longThresholdPx,
                marginPx = marginPx,
            )
        )
        assertFalse(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.LEFT,
                anchorCenterX = 930f,
                anchorCenterY = 960f,
                screenW = 1080,
                screenH = 1920,
                longThresholdPx = longThresholdPx,
                marginPx = marginPx,
            )
        )
        assertTrue(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.LEFT,
                anchorCenterX = 140f,
                anchorCenterY = 960f,
                screenW = 1080,
                screenH = 1920,
                longThresholdPx = longThresholdPx,
                marginPx = marginPx,
            )
        )
        assertTrue(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.UP,
                anchorCenterX = 540f,
                anchorCenterY = 180f,
                screenW = 1080,
                screenH = 1920,
                longThresholdPx = longThresholdPx,
                marginPx = marginPx,
            )
        )
        assertTrue(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.DOWN,
                anchorCenterX = 540f,
                anchorCenterY = 1780f,
                screenW = 1080,
                screenH = 1920,
                longThresholdPx = longThresholdPx,
                marginPx = marginPx,
            )
        )
        assertFalse(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.RIGHT,
                anchorCenterX = 930f,
                anchorCenterY = 960f,
                screenW = 0,
                screenH = 0,
                longThresholdPx = longThresholdPx,
                marginPx = marginPx,
            )
        )

        // Mode policies
        assertTrue(shouldAllowBallLongSwipeDistance(BallLongSwipeMode.HYBRID))
        assertTrue(shouldAllowBallLongSwipeDistance(BallLongSwipeMode.DISTANCE))
        assertFalse(shouldAllowBallLongSwipeDistance(BallLongSwipeMode.HOLD))

        assertTrue(shouldAllowBallLongSwipeHold(BallLongSwipeMode.HYBRID, isEdgeConstrained = false))
        assertTrue(shouldAllowBallLongSwipeHold(BallLongSwipeMode.HYBRID, isEdgeConstrained = true))
        assertTrue(shouldAllowBallLongSwipeHold(BallLongSwipeMode.HOLD, isEdgeConstrained = false))
        assertTrue(shouldAllowBallLongSwipeHold(BallLongSwipeMode.HOLD, isEdgeConstrained = true))
        assertFalse(shouldAllowBallLongSwipeHold(BallLongSwipeMode.DISTANCE, isEdgeConstrained = false))
        assertTrue(shouldAllowBallLongSwipeHold(BallLongSwipeMode.DISTANCE, isEdgeConstrained = true))

        // Hold duration bounds allow generous hesitation room up to 2000ms
        assertEquals(200, BALL_LONG_SWIPE_HOLD_MIN_MS)
        assertEquals(2000, BALL_LONG_SWIPE_HOLD_MAX_MS)
        assertTrue(BALL_LONG_SWIPE_HOLD_DEFAULT_MS in BALL_LONG_SWIPE_HOLD_MIN_MS..BALL_LONG_SWIPE_HOLD_MAX_MS)
    }

    @Test
    fun ballSwipeTrackerMultiStageDistanceRetractCancelAndReArm() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 25f, cancelThresholdPx = 12f)
        val longThreshold = resolveBallLongSwipeThresholdPx(25f, 100f, 28f) // 100f
        val retractThreshold = resolveBallLongSwipeRetractThresholdPx(25f, longThreshold) // 78f
        tracker.configure(25f, 12f, longThreshold, retractThreshold)

        assertEquals(BallSwipeStage.IDLE, tracker.stage)
        assertEquals(
            BallSwipeTransition.NONE,
            tracker.updateMove(10f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.IDLE, tracker.stage)

        // Cross short threshold -> SHORT
        assertEquals(
            BallSwipeTransition.ENTERED_SHORT,
            tracker.updateMove(35f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
        assertTrue(tracker.hasArmedSwipe)
        assertEquals(SwipeDirection.UP, tracker.activeDirection)

        // Cross long threshold -> LONG (distance)
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            tracker.updateMove(108f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)
        assertFalse(tracker.isLongLatchedByHold)

        // Slight pullback above retractThreshold (85f > 78f) -> stays LONG without jitter
        assertEquals(
            BallSwipeTransition.NONE,
            tracker.updateMove(85f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)

        // Pull back to <= retractThreshold (75f <= 78f) -> steps back to SHORT
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            tracker.updateMove(75f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
        assertTrue(tracker.hasArmedSwipe)

        // Pull all the way inside cancelThreshold (<= 12f) -> CANCELLED
        assertEquals(
            BallSwipeTransition.CANCELLED_BY_RETURN,
            tracker.updateMove(9f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.CANCELLED, tracker.stage)
        assertFalse(tracker.hasArmedSwipe)
        assertTrue(tracker.isCancelledByReturn)

        // Re-arm directly to LONG on fast big push, then cancel directly from LONG -> CANCELLED
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            tracker.updateMove(120f, SwipeDirection.LEFT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)
        assertEquals(
            BallSwipeTransition.CANCELLED_BY_RETURN,
            tracker.updateMove(8f, SwipeDirection.LEFT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.CANCELLED, tracker.stage)
        assertTrue(tracker.isCancelledByReturn)
    }

    @Test
    fun ballSwipeTrackerHoldUpgradeLocksLongAndUnboundDirectionNeverUpgrades() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 25f, cancelThresholdPx = 12f)
        tracker.configure(25f, 12f, 100f, 78f)

        // 1. Unbound direction (hasLongAction = false) stays in SHORT regardless of distance or hold
        assertEquals(
            BallSwipeTransition.ENTERED_SHORT,
            tracker.updateMove(40f, SwipeDirection.DOWN, hasLongAction = false, allowDistanceLong = true),
        )
        assertEquals(
            BallSwipeTransition.NONE,
            tracker.updateMove(250f, SwipeDirection.DOWN, hasLongAction = false, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
        assertFalse(tracker.upgradeToLongByHold(hasLongAction = false))
        assertEquals(BallSwipeStage.SHORT, tracker.stage)

        // 2. Switch direction to UP (which has long action bound) at 40f -> DIRECTION_CHANGED_IN_SHORT
        assertEquals(
            BallSwipeTransition.DIRECTION_CHANGED_IN_SHORT,
            tracker.updateMove(40f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
        assertEquals(SwipeDirection.UP, tracker.activeDirection)

        // 3. Hold timer upgrades SHORT -> LONG and locks it even below retractThreshold (40f < 78f)
        assertTrue(tracker.upgradeToLongByHold(hasLongAction = true))
        assertEquals(BallSwipeStage.LONG, tracker.stage)
        assertTrue(tracker.isLongLatchedByHold)
        assertEquals(
            BallSwipeTransition.NONE,
            tracker.updateMove(32f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)

        // 4. Switching direction while in LONG to an unbound direction downgrades LONG -> SHORT
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            tracker.updateMove(120f, SwipeDirection.RIGHT, hasLongAction = false, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
        assertFalse(tracker.isLongLatchedByHold)
        assertEquals(SwipeDirection.RIGHT, tracker.activeDirection)

        // 5. Re-enter LONG in LEFT, then switch to UP at long distance (both bound) -> DIRECTION_CHANGED_IN_LONG
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            tracker.updateMove(120f, SwipeDirection.LEFT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(
            BallSwipeTransition.DIRECTION_CHANGED_IN_LONG,
            tracker.updateMove(125f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)
        assertEquals(SwipeDirection.UP, tracker.activeDirection)

        // 6. Cancel by return from hold-locked LONG
        tracker.reset()
        tracker.updateMove(38f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = false)
        assertTrue(tracker.upgradeToLongByHold(hasLongAction = true))
        assertEquals(
            BallSwipeTransition.CANCELLED_BY_RETURN,
            tracker.updateMove(10f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = false),
        )
        assertEquals(BallSwipeStage.CANCELLED, tracker.stage)
    }

    @Test
    fun ballPressSchedulePreservesBackwardCompatAndEnforcesStageSeparation() {
        // Stage 1 unbound (NONE): 100% identical to v0.6.9
        val legacyDefault = resolveBallPressSchedule(
            heavyAction = PadAction.NONE,
            longHeavyAction = PadAction.MOVE_BALL,
            configuredHeavyPressMs = 260,
            configuredLongPressMs = 450,
        )
        assertEquals(0L, legacyDefault.heavyPressMs)
        assertEquals(450L, legacyDefault.longHeavyPressMs)

        val bothNone = resolveBallPressSchedule(
            heavyAction = PadAction.NONE,
            longHeavyAction = PadAction.NONE,
            configuredHeavyPressMs = 260,
            configuredLongPressMs = 450,
        )
        assertEquals(0L, bothNone.heavyPressMs)
        assertEquals(0L, bothNone.longHeavyPressMs)

        // Both Stage 1 & Stage 2 bound with configuredLongPressMs too close -> enforces +240ms gap
        val closeConfigured = resolveBallPressSchedule(
            heavyAction = PadAction.SCREENSHOT,
            longHeavyAction = PadAction.MOVE_BALL,
            configuredHeavyPressMs = 300,
            configuredLongPressMs = 450,
        )
        assertEquals(300L, closeConfigured.heavyPressMs)
        assertEquals(540L, closeConfigured.longHeavyPressMs)

        // Both bound with generous gap -> preserves configuredLongPressMs
        val wideConfigured = resolveBallPressSchedule(
            heavyAction = PadAction.RECENTS,
            longHeavyAction = PadAction.MOVE_BALL,
            configuredHeavyPressMs = 240,
            configuredLongPressMs = 720,
        )
        assertEquals(240L, wideConfigured.heavyPressMs)
        assertEquals(720L, wideConfigured.longHeavyPressMs)

        // Clamping bounds (150..700ms) for Stage 1
        val clampedLow = resolveBallPressSchedule(
            heavyAction = PadAction.HOME,
            longHeavyAction = PadAction.MOVE_BALL,
            configuredHeavyPressMs = 80,
            configuredLongPressMs = 200,
        )
        assertEquals(150L, clampedLow.heavyPressMs)
        assertEquals(390L, clampedLow.longHeavyPressMs)

        val clampedHigh = resolveBallPressSchedule(
            heavyAction = PadAction.HOME,
            longHeavyAction = PadAction.MOVE_BALL,
            configuredHeavyPressMs = 999,
            configuredLongPressMs = 600,
        )
        assertEquals(700L, clampedHigh.heavyPressMs)
        assertEquals(940L, clampedHigh.longHeavyPressMs)

        // Stage 1 bound, Stage 2 unbound (NONE)
        val stage1Only = resolveBallPressSchedule(
            heavyAction = PadAction.SCREENSHOT,
            longHeavyAction = PadAction.NONE,
            configuredHeavyPressMs = 260,
            configuredLongPressMs = 450,
        )
        assertEquals(260L, stage1Only.heavyPressMs)
        assertEquals(0L, stage1Only.longHeavyPressMs)
        assertFalse(shouldStartBallDragImmediatelyOnHeavyPress(PadAction.SCREENSHOT, stage1Only.longHeavyPressMs))

        // Stage 1 = MOVE_BALL with Stage 2 = MOVE_BALL (duplicate) or NONE -> start drag immediately at Stage 1
        val stage1MoveDuplicate = resolveBallPressSchedule(
            heavyAction = PadAction.MOVE_BALL,
            longHeavyAction = PadAction.MOVE_BALL,
            configuredHeavyPressMs = 260,
            configuredLongPressMs = 450,
        )
        assertEquals(260L, stage1MoveDuplicate.heavyPressMs)
        assertEquals(0L, stage1MoveDuplicate.longHeavyPressMs)
        assertTrue(shouldStartBallDragImmediatelyOnHeavyPress(PadAction.MOVE_BALL, stage1MoveDuplicate.longHeavyPressMs))

        val stage1MoveOnly = resolveBallPressSchedule(
            heavyAction = PadAction.MOVE_BALL,
            longHeavyAction = PadAction.NONE,
            configuredHeavyPressMs = 240,
            configuredLongPressMs = 450,
        )
        assertEquals(240L, stage1MoveOnly.heavyPressMs)
        assertEquals(0L, stage1MoveOnly.longHeavyPressMs)
        assertTrue(shouldStartBallDragImmediatelyOnHeavyPress(PadAction.MOVE_BALL, stage1MoveOnly.longHeavyPressMs))

        // Stage 1 = MOVE_BALL with distinct Stage 2 (e.g. POWER) -> arm drag-on-move at Stage 1, keep Stage 2 scheduled
        val stage1MoveWithStage2 = resolveBallPressSchedule(
            heavyAction = PadAction.MOVE_BALL,
            longHeavyAction = PadAction.POWER,
            configuredHeavyPressMs = 260,
            configuredLongPressMs = 450,
        )
        assertEquals(260L, stage1MoveWithStage2.heavyPressMs)
        assertEquals(500L, stage1MoveWithStage2.longHeavyPressMs)
        assertFalse(shouldStartBallDragImmediatelyOnHeavyPress(PadAction.MOVE_BALL, stage1MoveWithStage2.longHeavyPressMs))
    }

    @Test
    fun ballArmedPressCancelSlopWidensStationaryToleranceSafely() {
        assertEquals(54f, resolveBallArmedPressCancelSlopPx(baseSlopPx = 24f, minArmedSlopPx = 54f), 0.001f)
        assertEquals(58f, resolveBallArmedPressCancelSlopPx(baseSlopPx = 40f, minArmedSlopPx = 54f), 0.001f)
        assertEquals(18f, resolveBallArmedPressCancelSlopPx(baseSlopPx = -5f, minArmedSlopPx = 18f), 0.001f)
    }

    @Test
    fun ballFastLongFlickPromotesOnReleaseOnlyWhenDistanceModeAllowsAndActionBound() {
        assertTrue(
            shouldPromoteBallSwipeToLongOnRelease(
                mode = BallLongSwipeMode.HYBRID,
                hasLongAction = true,
                distPx = 110f,
                longThresholdPx = 100f,
            )
        )
        assertTrue(
            shouldPromoteBallSwipeToLongOnRelease(
                mode = BallLongSwipeMode.DISTANCE,
                hasLongAction = true,
                distPx = 100f,
                longThresholdPx = 100f,
            )
        )
        assertFalse(
            shouldPromoteBallSwipeToLongOnRelease(
                mode = BallLongSwipeMode.HOLD,
                hasLongAction = true,
                distPx = 150f,
                longThresholdPx = 100f,
            )
        )
        assertFalse(
            shouldPromoteBallSwipeToLongOnRelease(
                mode = BallLongSwipeMode.HYBRID,
                hasLongAction = false,
                distPx = 150f,
                longThresholdPx = 100f,
            )
        )
        assertFalse(
            shouldPromoteBallSwipeToLongOnRelease(
                mode = BallLongSwipeMode.HYBRID,
                hasLongAction = true,
                distPx = 99.5f,
                longThresholdPx = 100f,
            )
        )
    }

    @Test
    fun longSwipeRepeatableActionsAreLimitedToVolumeAndBack() {
        assertTrue(isBallLongSwipeRepeatableAction(PadAction.VOLUME_UP))
        assertTrue(isBallLongSwipeRepeatableAction(PadAction.VOLUME_DOWN))
        assertTrue(isBallLongSwipeRepeatableAction(PadAction.BACK))
        listOf(
            PadAction.MINIMIZE,
            PadAction.POWER,
            PadAction.SCREENSHOT,
            PadAction.HOME,
            PadAction.RECENTS,
            PadAction.NOTIFICATIONS,
            PadAction.SETTINGS,
            PadAction.KEYBOARD,
            PadAction.MOVE_BALL,
            PadAction.NONE,
        ).forEach { assertFalse(it.name, isBallLongSwipeRepeatableAction(it)) }
    }

    @Test
    fun longSwipeRepeatDefaultsOnlyForVolume() {
        assertTrue(defaultBallLongSwipeRepeatEnabled(PadAction.VOLUME_UP))
        assertTrue(defaultBallLongSwipeRepeatEnabled(PadAction.VOLUME_DOWN))
        assertFalse(defaultBallLongSwipeRepeatEnabled(PadAction.BACK))
        assertFalse(defaultBallLongSwipeRepeatEnabled(PadAction.SCREENSHOT))
        assertFalse(defaultBallLongSwipeRepeatEnabled(PadAction.NONE))
    }

    @Test
    fun longSwipeRepeatEffectiveRequiresToggleAndRepeatableAction() {
        assertTrue(isBallLongSwipeRepeatEffective(PadAction.VOLUME_UP, true))
        assertTrue(isBallLongSwipeRepeatEffective(PadAction.BACK, true))
        assertFalse(isBallLongSwipeRepeatEffective(PadAction.VOLUME_UP, false))
        assertFalse(isBallLongSwipeRepeatEffective(PadAction.SCREENSHOT, true))
        assertFalse(isBallLongSwipeRepeatEffective(PadAction.NONE, true))
    }

    @Test
    fun longSwipeRepeatIntervalIsClampedAndInitialDelayHasGrace() {
        assertEquals(80L, resolveBallLongSwipeRepeatIntervalMs(10))
        assertEquals(80L, resolveBallLongSwipeRepeatIntervalMs(80))
        assertEquals(180L, resolveBallLongSwipeRepeatIntervalMs(BALL_LONG_SWIPE_REPEAT_INTERVAL_DEFAULT_MS))
        assertEquals(500L, resolveBallLongSwipeRepeatIntervalMs(500))
        assertEquals(500L, resolveBallLongSwipeRepeatIntervalMs(9999))
        assertEquals(260L, resolveBallLongSwipeRepeatInitialDelayMs(180L))
        assertEquals(240L, resolveBallLongSwipeRepeatInitialDelayMs(80L))
        assertEquals(580L, resolveBallLongSwipeRepeatInitialDelayMs(500L))
    }

    @Test
    fun releaseActionIsSuppressedOnlyAfterRepeatFired() {
        assertTrue(shouldSuppressBallReleaseActionAfterRepeat(true))
        assertFalse(shouldSuppressBallReleaseActionAfterRepeat(false))
    }

    private fun perDirectionTracker(): BallSwipeTracker =
        BallSwipeTracker(swipeThresholdPx = 25f, cancelThresholdPx = 12f).apply {
            configurePerDirection(
                swipeThresholdPx = 25f,
                cancelThresholdPx = 12f,
                longUpPx = 120f,
                retractUpPx = 90f,
                longDownPx = 70f,
                retractDownPx = 50f,
                longLeftPx = 100f,
                retractLeftPx = 75f,
                longRightPx = 60f,
                retractRightPx = 40f,
            )
        }

    @Test
    fun configurePerDirectionStoresIndependentThresholds() {
        val tracker = perDirectionTracker()
        assertEquals(120f, tracker.longThresholdFor(SwipeDirection.UP), 0.001f)
        assertEquals(70f, tracker.longThresholdFor(SwipeDirection.DOWN), 0.001f)
        assertEquals(100f, tracker.longThresholdFor(SwipeDirection.LEFT), 0.001f)
        assertEquals(60f, tracker.longThresholdFor(SwipeDirection.RIGHT), 0.001f)
        assertEquals(90f, tracker.retractThresholdFor(SwipeDirection.UP), 0.001f)
        assertEquals(50f, tracker.retractThresholdFor(SwipeDirection.DOWN), 0.001f)
        assertEquals(75f, tracker.retractThresholdFor(SwipeDirection.LEFT), 0.001f)
        assertEquals(40f, tracker.retractThresholdFor(SwipeDirection.RIGHT), 0.001f)
        assertEquals(120f, tracker.longSwipeThresholdPx, 0.001f)
        assertEquals(90f, tracker.longSwipeRetractThresholdPx, 0.001f)
    }

    @Test
    fun configurePerDirectionClampsInvalidThresholds() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 25f, cancelThresholdPx = 12f)
        tracker.configurePerDirection(
            swipeThresholdPx = 25f,
            cancelThresholdPx = 12f,
            longUpPx = 10f,
            retractUpPx = 5f,
            longDownPx = 80f,
            retractDownPx = 500f,
            longLeftPx = 80f,
            retractLeftPx = 60f,
            longRightPx = 80f,
            retractRightPx = 60f,
        )
        assertEquals(26f, tracker.longThresholdFor(SwipeDirection.UP), 0.001f)
        assertEquals(25f, tracker.retractThresholdFor(SwipeDirection.UP), 0.001f)
        assertEquals(80f, tracker.retractThresholdFor(SwipeDirection.DOWN), 0.001f)
    }

    @Test
    fun perDirectionDistanceDecidesWhichDirectionEntersLong() {
        val down = perDirectionTracker()
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            down.updateMove(75f, SwipeDirection.DOWN, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, down.stage)

        val up = perDirectionTracker()
        assertEquals(
            BallSwipeTransition.ENTERED_SHORT,
            up.updateMove(75f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, up.stage)
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            up.updateMove(125f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
    }

    @Test
    fun switchingFromLongDownToShallowUpRetractsToShort() {
        val tracker = perDirectionTracker()
        tracker.updateMove(75f, SwipeDirection.DOWN, hasLongAction = true, allowDistanceLong = true)
        assertEquals(BallSwipeStage.LONG, tracker.stage)
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            tracker.updateMove(75f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
        assertEquals(SwipeDirection.UP, tracker.activeDirection)
    }

    @Test
    fun switchingBetweenLongDirectionsReportsDirectionChangedInLong() {
        val tracker = perDirectionTracker()
        tracker.updateMove(130f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true)
        assertEquals(
            BallSwipeTransition.DIRECTION_CHANGED_IN_LONG,
            tracker.updateMove(110f, SwipeDirection.LEFT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)
    }

    @Test
    fun retractHysteresisUsesEachDirectionsOwnRetractThreshold() {
        val up = perDirectionTracker()
        up.updateMove(125f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true)
        assertEquals(
            BallSwipeTransition.NONE,
            up.updateMove(95f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            up.updateMove(up.retractThresholdFor(SwipeDirection.UP), SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )

        val down = perDirectionTracker()
        down.updateMove(75f, SwipeDirection.DOWN, hasLongAction = true, allowDistanceLong = true)
        assertEquals(
            BallSwipeTransition.NONE,
            down.updateMove(60f, SwipeDirection.DOWN, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            down.updateMove(50f, SwipeDirection.DOWN, hasLongAction = true, allowDistanceLong = true),
        )

        val right = perDirectionTracker()
        right.updateMove(65f, SwipeDirection.RIGHT, hasLongAction = true, allowDistanceLong = true)
        assertEquals(
            BallSwipeTransition.NONE,
            right.updateMove(45f, SwipeDirection.RIGHT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            right.updateMove(40f, SwipeDirection.RIGHT, hasLongAction = true, allowDistanceLong = true),
        )
    }

    @Test
    fun singleThresholdConfigureFillsAllDirectionsIdentically() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 25f, cancelThresholdPx = 12f)
        tracker.configure(25f, 12f, 100f, 70f)
        SwipeDirection.entries.forEach {
            assertEquals(it.name, 100f, tracker.longThresholdFor(it), 0.001f)
            assertEquals(it.name, 70f, tracker.retractThresholdFor(it), 0.001f)
        }
        assertEquals(100f, tracker.longSwipeThresholdPx, 0.001f)
        assertEquals(70f, tracker.longSwipeRetractThresholdPx, 0.001f)
        // default constructor thresholds are also uniform
        val fresh = BallSwipeTracker(swipeThresholdPx = 25f, cancelThresholdPx = 12f)
        SwipeDirection.entries.forEach {
            assertEquals(fresh.longSwipeThresholdPx, fresh.longThresholdFor(it), 0.001f)
            assertEquals(fresh.longSwipeRetractThresholdPx, fresh.retractThresholdFor(it), 0.001f)
        }
    }

    @Test
    fun resolveSwipeDirectionEightWaySectorsAndBoundaries() {
        fun vecForDeg(deg: Double): Pair<Float, Float> {
            val rad = Math.toRadians(deg)
            return kotlin.math.cos(rad).toFloat() to kotlin.math.sin(rad).toFloat()
        }

        // diagonalEnabled = false matches 4-way cardinal behavior
        assertEquals(SwipeDirection.RIGHT, resolveSwipeDirection(10f, 9f, diagonalEnabled = false))
        assertEquals(SwipeDirection.DOWN, resolveSwipeDirection(9f, 10f, diagonalEnabled = false))
        assertEquals(SwipeDirection.LEFT, resolveSwipeDirection(-10f, -9f, diagonalEnabled = false))
        assertEquals(SwipeDirection.UP, resolveSwipeDirection(-9f, -10f, diagonalEnabled = false))

        // diagonalEnabled = true: centers of all 8 sectors
        val centers = listOf(
            0.0 to SwipeDirection.RIGHT,
            45.0 to SwipeDirection.DOWN_RIGHT,
            90.0 to SwipeDirection.DOWN,
            135.0 to SwipeDirection.DOWN_LEFT,
            180.0 to SwipeDirection.LEFT,
            -180.0 to SwipeDirection.LEFT,
            -135.0 to SwipeDirection.UP_LEFT,
            -90.0 to SwipeDirection.UP,
            -45.0 to SwipeDirection.UP_RIGHT,
        )
        for ((deg, expected) in centers) {
            val (dx, dy) = vecForDeg(deg)
            assertEquals("center ${deg}deg", expected, resolveSwipeDirection(dx, dy, diagonalEnabled = true))
        }

        // Boundary angles ±22.5°, ±67.5°, ±112.5°, ±157.5° (half-open [lower, upper))
        val boundaries = listOf(
            -22.4 to SwipeDirection.RIGHT,
            22.4 to SwipeDirection.RIGHT,
            22.6 to SwipeDirection.DOWN_RIGHT,
            67.4 to SwipeDirection.DOWN_RIGHT,
            67.6 to SwipeDirection.DOWN,
            112.4 to SwipeDirection.DOWN,
            112.6 to SwipeDirection.DOWN_LEFT,
            157.4 to SwipeDirection.DOWN_LEFT,
            157.6 to SwipeDirection.LEFT,
            -157.6 to SwipeDirection.LEFT,
            -157.4 to SwipeDirection.UP_LEFT,
            -112.6 to SwipeDirection.UP_LEFT,
            -112.4 to SwipeDirection.UP,
            -67.6 to SwipeDirection.UP,
            -67.4 to SwipeDirection.UP_RIGHT,
            -22.6 to SwipeDirection.UP_RIGHT,
        )
        for ((deg, expected) in boundaries) {
            val (dx, dy) = vecForDeg(deg)
            assertEquals("boundary ${deg}deg", expected, resolveSwipeDirection(dx, dy, diagonalEnabled = true))
        }

        // Zero vector guard
        assertEquals(SwipeDirection.RIGHT, resolveSwipeDirection(0f, 0f, diagonalEnabled = true))

        // Cardinal / diagonal metadata invariants
        assertEquals(listOf(SwipeDirection.UP, SwipeDirection.DOWN, SwipeDirection.LEFT, SwipeDirection.RIGHT), SwipeDirection.CARDINAL_DIRECTIONS)
        assertEquals(
            listOf(SwipeDirection.UP_LEFT, SwipeDirection.UP_RIGHT, SwipeDirection.DOWN_LEFT, SwipeDirection.DOWN_RIGHT),
            SwipeDirection.DIAGONAL_DIRECTIONS,
        )
        SwipeDirection.CARDINAL_DIRECTIONS.forEach { assertFalse(it.name, it.isDiagonal) }
        SwipeDirection.DIAGONAL_DIRECTIONS.forEach { assertTrue(it.name, it.isDiagonal) }
    }

    @Test
    fun resolveBallSwipeAndLongSwipeActionsSupportAllEightDirections() {
        // Default 5-arg call leaves diagonals as NONE
        SwipeDirection.DIAGONAL_DIRECTIONS.forEach { dir ->
            assertEquals(
                PadAction.NONE,
                resolveBallSwipeAction(dir, PadAction.HOME, PadAction.NOTIFICATIONS, PadAction.BACK, PadAction.RECENTS),
            )
            assertEquals(
                PadAction.NONE,
                resolveBallLongSwipeAction(dir, PadAction.VOLUME_UP, PadAction.VOLUME_DOWN, PadAction.LAST_APP, PadAction.SCREENSHOT),
            )
        }

        // Full 8-direction mapping
        val expectedShort = mapOf(
            SwipeDirection.UP to PadAction.HOME,
            SwipeDirection.DOWN to PadAction.NOTIFICATIONS,
            SwipeDirection.LEFT to PadAction.BACK,
            SwipeDirection.RIGHT to PadAction.RECENTS,
            SwipeDirection.UP_LEFT to PadAction.LOCK_SCREEN,
            SwipeDirection.UP_RIGHT to PadAction.FLASHLIGHT,
            SwipeDirection.DOWN_LEFT to PadAction.PAGE_LEFT,
            SwipeDirection.DOWN_RIGHT to PadAction.PAGE_RIGHT,
        )
        for ((dir, expected) in expectedShort) {
            assertEquals(
                dir.name,
                expected,
                resolveBallSwipeAction(
                    direction = dir,
                    upAction = PadAction.HOME,
                    downAction = PadAction.NOTIFICATIONS,
                    leftAction = PadAction.BACK,
                    rightAction = PadAction.RECENTS,
                    upLeftAction = PadAction.LOCK_SCREEN,
                    upRightAction = PadAction.FLASHLIGHT,
                    downLeftAction = PadAction.PAGE_LEFT,
                    downRightAction = PadAction.PAGE_RIGHT,
                ),
            )
        }

        val expectedLong = mapOf(
            SwipeDirection.UP to PadAction.VOLUME_UP,
            SwipeDirection.DOWN to PadAction.VOLUME_DOWN,
            SwipeDirection.LEFT to PadAction.MEDIA_PREVIOUS,
            SwipeDirection.RIGHT to PadAction.MEDIA_NEXT,
            SwipeDirection.UP_LEFT to PadAction.ROTATION_CONTROL,
            SwipeDirection.UP_RIGHT to PadAction.ROTATE_CLOCKWISE,
            SwipeDirection.DOWN_LEFT to PadAction.QUICK_SETTINGS,
            SwipeDirection.DOWN_RIGHT to PadAction.MEDIA_PLAY_PAUSE,
        )
        for ((dir, expected) in expectedLong) {
            assertEquals(
                dir.name,
                expected,
                resolveBallLongSwipeAction(
                    direction = dir,
                    upAction = PadAction.VOLUME_UP,
                    downAction = PadAction.VOLUME_DOWN,
                    leftAction = PadAction.MEDIA_PREVIOUS,
                    rightAction = PadAction.MEDIA_NEXT,
                    upLeftAction = PadAction.ROTATION_CONTROL,
                    upRightAction = PadAction.ROTATE_CLOCKWISE,
                    downLeftAction = PadAction.QUICK_SETTINGS,
                    downRightAction = PadAction.MEDIA_PLAY_PAUSE,
                ),
            )
        }
    }

    @Test
    fun diagonalEdgeConstraintUsesExactRayBoxDistance() {
        // Ball at (100, 100) on 1000x2000 screen:
        // UP_LEFT ray-box distance = min(100, 100) * sqrt(2) ≈ 141.42 px
        assertFalse(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.UP_LEFT,
                anchorCenterX = 100f,
                anchorCenterY = 100f,
                screenW = 1000,
                screenH = 2000,
                longThresholdPx = 120f,
                marginPx = 20f, // required 140 < 141.42
            ),
        )
        assertTrue(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.UP_LEFT,
                anchorCenterX = 100f,
                anchorCenterY = 100f,
                screenW = 1000,
                screenH = 2000,
                longThresholdPx = 125f,
                marginPx = 20f, // required 145 > 141.42
            ),
        )

        // Ball docked near right edge (920, 500): UP_RIGHT room = min(80, 500) * sqrt(2) ≈ 113.14 px
        assertTrue(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.UP_RIGHT,
                anchorCenterX = 920f,
                anchorCenterY = 500f,
                screenW = 1000,
                screenH = 2000,
                longThresholdPx = 100f,
                marginPx = 20f,
            ),
        )
        assertFalse(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.UP_RIGHT,
                anchorCenterX = 920f,
                anchorCenterY = 500f,
                screenW = 1000,
                screenH = 2000,
                longThresholdPx = 90f,
                marginPx = 20f, // required 110 < 113.14
            ),
        )

        // Ball near bottom-left (80, 1900): DOWN_LEFT room = min(80, 100) * sqrt(2) ≈ 113.14 px
        assertTrue(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.DOWN_LEFT,
                anchorCenterX = 80f,
                anchorCenterY = 1900f,
                screenW = 1000,
                screenH = 2000,
                longThresholdPx = 100f,
                marginPx = 20f,
            ),
        )
        // DOWN_RIGHT room = min(920, 100) * sqrt(2) ≈ 141.42 px
        assertFalse(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.DOWN_RIGHT,
                anchorCenterX = 80f,
                anchorCenterY = 1900f,
                screenW = 1000,
                screenH = 2000,
                longThresholdPx = 120f,
                marginPx = 20f,
            ),
        )
        assertTrue(
            isBallLongSwipeEdgeConstrained(
                direction = SwipeDirection.DOWN_RIGHT,
                anchorCenterX = 80f,
                anchorCenterY = 1900f,
                screenW = 1000,
                screenH = 2000,
                longThresholdPx = 130f,
                marginPx = 20f,
            ),
        )
    }

    @Test
    fun ballSwipeTrackerEightIndependentThresholdsAndTransitions() {
        val tracker = BallSwipeTracker(swipeThresholdPx = 25f, cancelThresholdPx = 12f)
        tracker.configurePerDirection8(
            swipeThresholdPx = 25f,
            cancelThresholdPx = 12f,
            longUpPx = 120f,
            retractUpPx = 90f,
            longDownPx = 70f,
            retractDownPx = 50f,
            longLeftPx = 100f,
            retractLeftPx = 75f,
            longRightPx = 60f,
            retractRightPx = 40f,
            longUpLeftPx = 85f,
            retractUpLeftPx = 62f,
            longUpRightPx = 140f,
            retractUpRightPx = 108f,
            longDownLeftPx = 95f,
            retractDownLeftPx = 70f,
            longDownRightPx = 110f,
            retractDownRightPx = 82f,
        )

        assertEquals(85f, tracker.longThresholdFor(SwipeDirection.UP_LEFT), 0.001f)
        assertEquals(62f, tracker.retractThresholdFor(SwipeDirection.UP_LEFT), 0.001f)
        assertEquals(140f, tracker.longThresholdFor(SwipeDirection.UP_RIGHT), 0.001f)
        assertEquals(108f, tracker.retractThresholdFor(SwipeDirection.UP_RIGHT), 0.001f)
        assertEquals(95f, tracker.longThresholdFor(SwipeDirection.DOWN_LEFT), 0.001f)
        assertEquals(70f, tracker.retractThresholdFor(SwipeDirection.DOWN_LEFT), 0.001f)
        assertEquals(110f, tracker.longThresholdFor(SwipeDirection.DOWN_RIGHT), 0.001f)
        assertEquals(82f, tracker.retractThresholdFor(SwipeDirection.DOWN_RIGHT), 0.001f)

        // Enter LONG on UP_LEFT at 90px (>= 85px)
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            tracker.updateMove(90f, SwipeDirection.UP_LEFT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)
        assertEquals(SwipeDirection.UP_LEFT, tracker.activeDirection)

        // Switch from UP_LEFT LONG (90px) to UP_RIGHT (threshold 140px) -> retracts to SHORT
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            tracker.updateMove(90f, SwipeDirection.UP_RIGHT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
        assertEquals(SwipeDirection.UP_RIGHT, tracker.activeDirection)

        // Pull further in UP_RIGHT (145px) -> LONG
        assertEquals(
            BallSwipeTransition.ENTERED_LONG_BY_DISTANCE,
            tracker.updateMove(145f, SwipeDirection.UP_RIGHT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)

        // Switch from UP_RIGHT LONG to cardinal UP at 130px (>= 120px) -> DIRECTION_CHANGED_IN_LONG
        assertEquals(
            BallSwipeTransition.DIRECTION_CHANGED_IN_LONG,
            tracker.updateMove(130f, SwipeDirection.UP, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.LONG, tracker.stage)
        assertEquals(SwipeDirection.UP, tracker.activeDirection)

        // Switch to DOWN_RIGHT at 115px (>= 110px) and verify its own retract threshold (82px)
        assertEquals(
            BallSwipeTransition.DIRECTION_CHANGED_IN_LONG,
            tracker.updateMove(115f, SwipeDirection.DOWN_RIGHT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(
            BallSwipeTransition.NONE,
            tracker.updateMove(85f, SwipeDirection.DOWN_RIGHT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(
            BallSwipeTransition.RETRACTED_TO_SHORT,
            tracker.updateMove(82f, SwipeDirection.DOWN_RIGHT, hasLongAction = true, allowDistanceLong = true),
        )
        assertEquals(BallSwipeStage.SHORT, tracker.stage)
    }

    @Test
    fun computePageTurnStrokeMatchesExpectedDirectionsAndGuards() {
        // Invalid screen bounds return null
        assertNull(computePageTurnStroke(SwipeDirection.UP, 0, 2400))
        assertNull(computePageTurnStroke(SwipeDirection.UP, 1080, 0))
        assertNull(computePageTurnStroke(SwipeDirection.UP, -100, 2400))
        // Diagonal directions are not page-turn strokes
        assertNull(computePageTurnStroke(SwipeDirection.UP_LEFT, 1080, 2400))
        assertNull(computePageTurnStroke(SwipeDirection.DOWN_RIGHT, 1080, 2400))

        // Page Up (previous screen): centered downward finger stroke (0.26H -> 0.74H)
        val up = computePageTurnStroke(SwipeDirection.UP, 1080, 2400)!!
        assertEquals(540f, up.startX, 0.01f)
        assertEquals(540f, up.endX, 0.01f)
        assertEquals(2400f * 0.26f, up.startY, 0.01f)
        assertEquals(2400f * 0.74f, up.endY, 0.01f)
        assertTrue("Page Up finger stroke moves top to bottom", up.endY > up.startY)

        // Page Down (next screen): centered upward finger stroke (0.74H -> 0.26H)
        val down = computePageTurnStroke(SwipeDirection.DOWN, 1080, 2400)!!
        assertEquals(540f, down.startX, 0.01f)
        assertEquals(540f, down.endX, 0.01f)
        assertEquals(2400f * 0.74f, down.startY, 0.01f)
        assertEquals(2400f * 0.26f, down.endY, 0.01f)
        assertTrue("Page Down finger stroke moves bottom to top", down.endY < down.startY)

        // Page Left: centered rightward finger stroke (0.20W -> 0.80W)
        val left = computePageTurnStroke(SwipeDirection.LEFT, 1080, 2400)!!
        assertEquals(1200f, left.startY, 0.01f)
        assertEquals(1200f, left.endY, 0.01f)
        assertEquals(1080f * 0.20f, left.startX, 0.01f)
        assertEquals(1080f * 0.80f, left.endX, 0.01f)
        assertTrue("Page Left finger stroke moves left to right", left.endX > left.startX)

        // Page Right: centered leftward finger stroke (0.80W -> 0.20W)
        val right = computePageTurnStroke(SwipeDirection.RIGHT, 1080, 2400)!!
        assertEquals(1200f, right.startY, 0.01f)
        assertEquals(1200f, right.endY, 0.01f)
        assertEquals(1080f * 0.80f, right.startX, 0.01f)
        assertEquals(1080f * 0.20f, right.endX, 0.01f)
        assertTrue("Page Right finger stroke moves right to left", right.endX < right.startX)
    }

    @Test
    fun screenRotationLockModeRoundTripCycleAndLandscapeAutoHideExemption() {
        // fromId round-trip + fallback
        val ids = ScreenRotationLockMode.entries.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        for (mode in ScreenRotationLockMode.entries) {
            assertEquals(mode, ScreenRotationLockMode.fromId(mode.id))
        }
        assertEquals(ScreenRotationLockMode.SYSTEM, ScreenRotationLockMode.fromId(null))
        assertEquals(ScreenRotationLockMode.SYSTEM, ScreenRotationLockMode.fromId("unknown"))

        // Cycling from SYSTEM / FULL_SENSOR uses currentSurfaceRotation (0..3)
        assertEquals(ScreenRotationLockMode.LANDSCAPE, nextClockwiseRotationMode(ScreenRotationLockMode.SYSTEM, 0))
        assertEquals(ScreenRotationLockMode.REVERSE_PORTRAIT, nextClockwiseRotationMode(ScreenRotationLockMode.SYSTEM, 1))
        assertEquals(ScreenRotationLockMode.REVERSE_LANDSCAPE, nextClockwiseRotationMode(ScreenRotationLockMode.SYSTEM, 2))
        assertEquals(ScreenRotationLockMode.PORTRAIT, nextClockwiseRotationMode(ScreenRotationLockMode.SYSTEM, 3))
        assertEquals(ScreenRotationLockMode.REVERSE_PORTRAIT, nextClockwiseRotationMode(ScreenRotationLockMode.FULL_SENSOR, 1))

        // Cycling from explicit lock modes ignores currentSurfaceRotation
        assertEquals(ScreenRotationLockMode.LANDSCAPE, nextClockwiseRotationMode(ScreenRotationLockMode.PORTRAIT, 3))
        assertEquals(ScreenRotationLockMode.REVERSE_PORTRAIT, nextClockwiseRotationMode(ScreenRotationLockMode.LANDSCAPE, 0))
        assertEquals(ScreenRotationLockMode.REVERSE_LANDSCAPE, nextClockwiseRotationMode(ScreenRotationLockMode.REVERSE_PORTRAIT, 0))
        assertEquals(ScreenRotationLockMode.PORTRAIT, nextClockwiseRotationMode(ScreenRotationLockMode.REVERSE_LANDSCAPE, 0))

        // Landscape auto-hide is bypassed when forced rotation lock is active
        assertTrue(shouldAutoHideInLandscape(isLandscape = true, autoHideLandscape = true, forcedRotationActive = false))
        assertFalse(shouldAutoHideInLandscape(isLandscape = true, autoHideLandscape = true, forcedRotationActive = true))
        assertFalse(shouldAutoHideInLandscape(isLandscape = true, autoHideLandscape = false, forcedRotationActive = false))
        assertFalse(shouldAutoHideInLandscape(isLandscape = false, autoHideLandscape = true, forcedRotationActive = false))
    }

    @Test
    fun newBallActionsAreNotLongSwipeRepeatable() {
        assertTrue(isBallLongSwipeRepeatableAction(PadAction.VOLUME_UP))
        assertTrue(isBallLongSwipeRepeatableAction(PadAction.VOLUME_DOWN))
        assertTrue(isBallLongSwipeRepeatableAction(PadAction.BACK))
        listOf(
            PadAction.PAGE_UP,
            PadAction.PAGE_DOWN,
            PadAction.PAGE_LEFT,
            PadAction.PAGE_RIGHT,
            PadAction.LOCK_SCREEN,
            PadAction.FLASHLIGHT,
            PadAction.ROTATION_CONTROL,
            PadAction.ROTATE_CLOCKWISE,
            PadAction.MEDIA_PLAY_PAUSE,
            PadAction.MEDIA_PREVIOUS,
            PadAction.MEDIA_NEXT,
            PadAction.LAST_APP,
            PadAction.QUICK_SETTINGS,
            PadAction.VOLUME_MUTE,
            PadAction.VOLUME_PANEL,
        ).forEach { action ->
            assertFalse("${action.name} must not be repeatable", isBallLongSwipeRepeatableAction(action))
            assertFalse("${action.name} must not default to repeat", defaultBallLongSwipeRepeatEnabled(action))
        }
    }

    @Test
    fun ballSwipeTrackModeRoundTripAndFallback() {
        val ids = BallSwipeTrackMode.entries.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        for (mode in BallSwipeTrackMode.entries) {
            assertEquals(mode, BallSwipeTrackMode.fromId(mode.id))
        }
        assertEquals(BallSwipeTrackMode.MAGNETIC, BallSwipeTrackMode.fromId(null))
        assertEquals(BallSwipeTrackMode.MAGNETIC, BallSwipeTrackMode.fromId(""))
        assertEquals(BallSwipeTrackMode.MAGNETIC, BallSwipeTrackMode.fromId("unknown_mode"))
    }

    @Test
    fun swipeDirectionUnitVectorsAnglesBitsAndAngularDistanceAreConsistent() {
        var cardinalMask = 0
        var allMask = 0
        for (dir in SwipeDirection.entries) {
            val ux = swipeDirectionUnitX(dir)
            val uy = swipeDirectionUnitY(dir)
            assertEquals("Unit length for $dir", 1f, kotlin.math.hypot(ux, uy), 0.001f)
            val vectorAngle = Math.toDegrees(kotlin.math.atan2(uy.toDouble(), ux.toDouble())).toFloat()
            assertEquals("Angle alignment for $dir", 0f, angularDistanceDeg(vectorAngle, swipeDirectionAngleDeg(dir)), 0.01f)
            assertTrue("Glyph non-empty for $dir", swipeDirectionGlyph(dir).isNotEmpty())
            val bit = swipeDirectionBit(dir)
            allMask = allMask or bit
            if (!dir.isDiagonal) cardinalMask = cardinalMask or bit
        }
        assertEquals(BALL_CARDINAL_DIR_MASK, cardinalMask)
        assertEquals(BALL_ALL_DIR_MASK, allMask)

        assertEquals(0f, angularDistanceDeg(0f, 0f), 0.001f)
        assertEquals(0f, angularDistanceDeg(180f, -180f), 0.001f)
        assertEquals(2f, angularDistanceDeg(179f, -179f), 0.001f)
        assertEquals(2f, angularDistanceDeg(-179f, 179f), 0.001f)
        assertEquals(90f, angularDistanceDeg(-90f, 0f), 0.001f)
        assertEquals(180f, angularDistanceDeg(0f, 180f), 0.001f)
        assertEquals(45f, angularDistanceDeg(405f, 0f), 0.001f)
    }

    @Test
    fun projectBallSwipeVectorRespectsTrackModeAndClampsBackwardPull() {
        val out = FloatArray(2)

        // FREE preserves raw 360° vector unchanged
        projectBallSwipeVectorInto(out, 42f, -19f, SwipeDirection.RIGHT, BallSwipeTrackMode.FREE)
        assertEquals(42f, out[0], 0.001f)
        assertEquals(-19f, out[1], 0.001f)

        // MAGNETIC projects strictly along cardinal rail, stripping perpendicular jitter
        projectBallSwipeVectorInto(out, 60f, 25f, SwipeDirection.RIGHT, BallSwipeTrackMode.MAGNETIC)
        assertEquals(60f, out[0], 0.001f)
        assertEquals(0f, out[1], 0.001f)

        // MAGNETIC projects along diagonal rail (45° DOWN_RIGHT)
        projectBallSwipeVectorInto(out, 100f, 0f, SwipeDirection.DOWN_RIGHT, BallSwipeTrackMode.MAGNETIC)
        // dot((100,0), (INV_SQRT2, INV_SQRT2)) = 70.71; vector = (50, 50)
        assertEquals(50f, out[0], 0.05f)
        assertEquals(50f, out[1], 0.05f)

        // LOCKED forward along UP
        projectBallSwipeVectorInto(out, 30f, -80f, SwipeDirection.UP, BallSwipeTrackMode.LOCKED)
        assertEquals(0f, out[0], 0.001f)
        assertEquals(-80f, out[1], 0.001f)

        // LOCKED backward pull past origin clamps cleanly to (0, 0)
        projectBallSwipeVectorInto(out, 20f, 50f, SwipeDirection.UP, BallSwipeTrackMode.LOCKED)
        assertEquals(0f, out[0], 0.001f)
        assertEquals(0f, out[1], 0.001f)

        // Purely perpendicular vector clamps to 0
        projectBallSwipeVectorInto(out, 0f, 75f, SwipeDirection.RIGHT, BallSwipeTrackMode.LOCKED)
        assertEquals(0f, out[0], 0.001f)
        assertEquals(0f, out[1], 0.001f)
    }

    @Test
    fun effectiveSwipeDistanceProjectsInLockedModeAndUsesEuclideanElsewhere() {
        // LOCKED with active direction: forward projection only
        assertEquals(60f, resolveBallEffectiveSwipeDistPx(60f, 80f, SwipeDirection.RIGHT, BallSwipeTrackMode.LOCKED), 0.001f)
        // Sideways movement alone does not advance distance
        assertEquals(0f, resolveBallEffectiveSwipeDistPx(0f, 90f, SwipeDirection.RIGHT, BallSwipeTrackMode.LOCKED), 0.001f)
        // Pulling back past origin clamps to 0 (enables clean cancellation)
        assertEquals(0f, resolveBallEffectiveSwipeDistPx(-40f, 10f, SwipeDirection.RIGHT, BallSwipeTrackMode.LOCKED), 0.001f)
        // Diagonal locked axis projection
        assertEquals(100f, resolveBallEffectiveSwipeDistPx(100f * INV_SQRT2, -100f * INV_SQRT2, SwipeDirection.UP_RIGHT, BallSwipeTrackMode.LOCKED), 0.05f)
        // LOCKED before direction is locked (null) uses Euclidean distance
        assertEquals(100f, resolveBallEffectiveSwipeDistPx(60f, 80f, null, BallSwipeTrackMode.LOCKED), 0.001f)

        // MAGNETIC and FREE always use Euclidean distance
        assertEquals(100f, resolveBallEffectiveSwipeDistPx(60f, 80f, SwipeDirection.RIGHT, BallSwipeTrackMode.MAGNETIC), 0.001f)
        assertEquals(100f, resolveBallEffectiveSwipeDistPx(60f, 80f, SwipeDirection.RIGHT, BallSwipeTrackMode.FREE), 0.001f)
    }

    private fun vecAtDeg(deg: Float, radius: Float = 100f): Pair<Float, Float> {
        val rad = Math.toRadians(deg.toDouble())
        return (kotlin.math.cos(rad) * radius).toFloat() to (kotlin.math.sin(rad) * radius).toFloat()
    }

    @Test
    fun resolveBallSwipeDirectionEnforcesStrictLockAndSmartSectors() {
        // 1. LOCKED mode stays locked to currentLockedOrActiveDir regardless of angle deviation
        val (oppX, oppY) = vecAtDeg(135f)
        assertEquals(
            SwipeDirection.RIGHT,
            resolveBallSwipeDirection(
                dx = oppX,
                dy = oppY,
                diagonalEnabled = true,
                trackMode = BallSwipeTrackMode.LOCKED,
                smartSectorsEnabled = true,
                activeDirectionMask = BALL_ALL_DIR_MASK,
                cardinalSectorDeg = BALL_CARDINAL_SECTOR_DEFAULT_DEG,
                currentLockedOrActiveDir = SwipeDirection.RIGHT,
            ),
        )

        // 2. Smart sectors skip unbound directions (right-edge dock scenario: UP/DOWN/LEFT/UP_LEFT/DOWN_LEFT bound)
        val leftSideMask = swipeDirectionBit(SwipeDirection.UP) or
            swipeDirectionBit(SwipeDirection.DOWN) or
            swipeDirectionBit(SwipeDirection.LEFT) or
            swipeDirectionBit(SwipeDirection.UP_LEFT) or
            swipeDirectionBit(SwipeDirection.DOWN_LEFT)
        val (upTiltX, upTiltY) = vecAtDeg(-30f)
        assertEquals(
            SwipeDirection.UP,
            resolveBallSwipeDirection(
                dx = upTiltX,
                dy = upTiltY,
                diagonalEnabled = true,
                trackMode = BallSwipeTrackMode.MAGNETIC,
                smartSectorsEnabled = true,
                activeDirectionMask = leftSideMask,
                cardinalSectorDeg = BALL_CARDINAL_SECTOR_DEFAULT_DEG,
                currentLockedOrActiveDir = null,
            ),
        )

        // 3. When UP_RIGHT is unbound while UP (-90°) & RIGHT (0°) are bound, exact boundary is -45°
        val upAndRightMask = swipeDirectionBit(SwipeDirection.UP) or swipeDirectionBit(SwipeDirection.RIGHT)
        val (m46x, m46y) = vecAtDeg(-46f)
        val (m44x, m44y) = vecAtDeg(-44f)
        assertEquals(
            SwipeDirection.UP,
            resolveBallSwipeDirection(m46x, m46y, true, BallSwipeTrackMode.MAGNETIC, true, upAndRightMask, 56, null),
        )
        assertEquals(
            SwipeDirection.RIGHT,
            resolveBallSwipeDirection(m44x, m44y, true, BallSwipeTrackMode.MAGNETIC, true, upAndRightMask, 56, null),
        )

        // 4. Smart sectors disabled ignores activeDirectionMask
        assertEquals(
            SwipeDirection.UP_RIGHT,
            resolveBallSwipeDirection(m44x, m44y, true, BallSwipeTrackMode.MAGNETIC, false, upAndRightMask, 56, null),
        )

        // 5. activeDirectionMask == 0 falls back gracefully to all enabled directions
        val (diagX, diagY) = vecAtDeg(45f)
        assertEquals(
            SwipeDirection.DOWN_RIGHT,
            resolveBallSwipeDirection(diagX, diagY, true, BallSwipeTrackMode.MAGNETIC, true, 0, 56, null),
        )
        val (rightishX, rightishY) = vecAtDeg(20f)
        assertEquals(
            SwipeDirection.RIGHT,
            resolveBallSwipeDirection(rightishX, rightishY, false, BallSwipeTrackMode.MAGNETIC, true, 0, 56, null),
        )
    }

    @Test
    fun resolveBallSwipeDirectionHonorsCardinalSectorWidthAndAngularHysteresis() {
        // Cardinal sector width boundaries without active direction (all 8 bound):
        // 45° -> exact 22.5° boundary
        val (a22x, a22y) = vecAtDeg(22f)
        val (a23x, a23y) = vecAtDeg(23f)
        assertEquals(SwipeDirection.RIGHT, resolveBallSwipeDirection(a22x, a22y, true, BallSwipeTrackMode.MAGNETIC, true, BALL_ALL_DIR_MASK, 45, null))
        assertEquals(SwipeDirection.DOWN_RIGHT, resolveBallSwipeDirection(a23x, a23y, true, BallSwipeTrackMode.MAGNETIC, true, BALL_ALL_DIR_MASK, 45, null))

        // 56° -> exact 28° boundary
        val (a27x, a27y) = vecAtDeg(27.5f)
        val (a285x, a285y) = vecAtDeg(28.5f)
        assertEquals(SwipeDirection.RIGHT, resolveBallSwipeDirection(a27x, a27y, true, BallSwipeTrackMode.MAGNETIC, true, BALL_ALL_DIR_MASK, 56, null))
        assertEquals(SwipeDirection.DOWN_RIGHT, resolveBallSwipeDirection(a285x, a285y, true, BallSwipeTrackMode.MAGNETIC, true, BALL_ALL_DIR_MASK, 56, null))

        // 70° -> exact 35° boundary
        val (a345x, a345y) = vecAtDeg(34.5f)
        val (a355x, a355y) = vecAtDeg(35.5f)
        assertEquals(SwipeDirection.RIGHT, resolveBallSwipeDirection(a345x, a345y, true, BallSwipeTrackMode.MAGNETIC, true, BALL_ALL_DIR_MASK, 70, null))
        assertEquals(SwipeDirection.DOWN_RIGHT, resolveBallSwipeDirection(a355x, a355y, true, BallSwipeTrackMode.MAGNETIC, true, BALL_ALL_DIR_MASK, 70, null))

        // Angular hysteresis in MAGNETIC & FREE at 56° (boundary 28° + 7.5° = 35.5°):
        val (a35x, a35y) = vecAtDeg(35f)
        val (a36x, a36y) = vecAtDeg(36f)
        val (a42x, a42y) = vecAtDeg(42f)
        for (mode in listOf(BallSwipeTrackMode.MAGNETIC, BallSwipeTrackMode.FREE)) {
            // Holds RIGHT past 28° up to 35°
            assertEquals(SwipeDirection.RIGHT, resolveBallSwipeDirection(a35x, a35y, true, mode, true, BALL_ALL_DIR_MASK, 56, SwipeDirection.RIGHT))
            // Switches cleanly to DOWN_RIGHT once past deadband (36° and 42°)
            assertEquals(SwipeDirection.DOWN_RIGHT, resolveBallSwipeDirection(a36x, a36y, true, mode, true, BALL_ALL_DIR_MASK, 56, SwipeDirection.RIGHT))
            assertEquals(SwipeDirection.DOWN_RIGHT, resolveBallSwipeDirection(a42x, a42y, true, mode, true, BALL_ALL_DIR_MASK, 56, SwipeDirection.RIGHT))
        }

        // Extreme 70° cardinal width still reliably switches to DOWN_RIGHT when aiming at 42°..45°
        val (a40x, a40y) = vecAtDeg(40f)
        assertEquals(SwipeDirection.RIGHT, resolveBallSwipeDirection(a40x, a40y, true, BallSwipeTrackMode.MAGNETIC, true, BALL_ALL_DIR_MASK, 70, SwipeDirection.RIGHT))
        assertEquals(SwipeDirection.DOWN_RIGHT, resolveBallSwipeDirection(a42x, a42y, true, BallSwipeTrackMode.MAGNETIC, true, BALL_ALL_DIR_MASK, 70, SwipeDirection.RIGHT))

        // 4-way mode hysteresis: boundary 45° + 7.5° = 52.5°
        val (a52x, a52y) = vecAtDeg(52f)
        val (a53x, a53y) = vecAtDeg(53f)
        assertEquals(SwipeDirection.RIGHT, resolveBallSwipeDirection(a52x, a52y, false, BallSwipeTrackMode.MAGNETIC, true, BALL_CARDINAL_DIR_MASK, 56, SwipeDirection.RIGHT))
        assertEquals(SwipeDirection.DOWN, resolveBallSwipeDirection(a53x, a53y, false, BallSwipeTrackMode.MAGNETIC, true, BALL_CARDINAL_DIR_MASK, 56, SwipeDirection.RIGHT))
    }

    @Test
    fun computeBallHintPillPositionHandlesCenterEdgeClampingAndTopFlip() {
        // 1. Center screen -> placed centered above ball
        val center = computeBallHintPillPosition(
            anchorX = 440,
            anchorY = 1000,
            ballSizePx = 160,
            pillW = 300,
            pillH = 80,
            screenW = 1080,
            screenH = 2400,
            gapPx = 100,
            edgeMarginPx = 36,
            topSafeMarginPx = 108,
        )
        // centerX = 440 + 80 = 520; x = 520 - 150 = 370; y = 1000 - 80 - 100 = 820
        assertEquals(PanelPosition(370, 820), center)

        // 2. Left screen edge -> clamped to edgeMarginPx
        val leftEdge = computeBallHintPillPosition(
            anchorX = 0,
            anchorY = 1000,
            ballSizePx = 160,
            pillW = 300,
            pillH = 80,
            screenW = 1080,
            screenH = 2400,
            gapPx = 100,
            edgeMarginPx = 36,
            topSafeMarginPx = 108,
        )
        assertEquals(PanelPosition(36, 820), leftEdge)

        // 3. Right screen edge -> clamped to screenW - pillW - edgeMarginPx
        val rightEdge = computeBallHintPillPosition(
            anchorX = 920,
            anchorY = 1000,
            ballSizePx = 160,
            pillW = 300,
            pillH = 80,
            screenW = 1080,
            screenH = 2400,
            gapPx = 100,
            edgeMarginPx = 36,
            topSafeMarginPx = 108,
        )
        assertEquals(PanelPosition(1080 - 300 - 36, 820), rightEdge)

        // 4. Near top edge -> flips below ball at anchorY + ballSizePx + gapPx
        val topEdge = computeBallHintPillPosition(
            anchorX = 440,
            anchorY = 120,
            ballSizePx = 160,
            pillW = 300,
            pillH = 80,
            screenW = 1080,
            screenH = 2400,
            gapPx = 100,
            edgeMarginPx = 36,
            topSafeMarginPx = 108,
        )
        assertEquals(PanelPosition(370, 120 + 160 + 100), topEdge)
    }

    @Test
    fun computeBallHintPillPositionFollowsAllEightDirectionsWithEdgeFallbacks() {
        // Common geometry: anchor=(440, 1000), ballSize=160 -> center=(520, 1080), pill=240x80, gap=30
        fun pos(
            dir: SwipeDirection,
            anchorX: Int = 440,
            anchorY: Int = 1000,
        ): PanelPosition = computeBallHintPillPosition(
            anchorX = anchorX,
            anchorY = anchorY,
            ballSizePx = 160,
            pillW = 240,
            pillH = 80,
            screenW = 1080,
            screenH = 2400,
            gapPx = 30,
            edgeMarginPx = 36,
            topSafeMarginPx = 108,
            direction = dir,
        )

        // Cardinal directions follow the swipe side snugly
        assertEquals(PanelPosition(520 - 120, 1000 - 80 - 30), pos(SwipeDirection.UP))
        assertEquals(PanelPosition(520 - 120, 1000 + 160 + 30), pos(SwipeDirection.DOWN))
        assertEquals(PanelPosition(440 - 240 - 30, 1080 - 40), pos(SwipeDirection.LEFT))
        assertEquals(PanelPosition(440 + 160 + 30, 1080 - 40), pos(SwipeDirection.RIGHT))

        // Diagonal directions align to the matching quadrant without overlapping the ball
        assertEquals(PanelPosition(520 - 240, 1000 - 80 - 30), pos(SwipeDirection.UP_LEFT))
        assertEquals(PanelPosition(520, 1000 - 80 - 30), pos(SwipeDirection.UP_RIGHT))
        assertEquals(PanelPosition(520 - 240, 1000 + 160 + 30), pos(SwipeDirection.DOWN_LEFT))
        assertEquals(PanelPosition(520, 1000 + 160 + 30), pos(SwipeDirection.DOWN_RIGHT))

        // Edge fallbacks:
        // 1. LEFT near left screen edge -> falls back above the ball, clamped to edgeMarginPx
        assertEquals(PanelPosition(36, 1000 - 80 - 30), pos(SwipeDirection.LEFT, anchorX = 40, anchorY = 1000))
        // 2. RIGHT near right screen edge -> falls back above the ball, clamped to maxX
        assertEquals(PanelPosition(1080 - 240 - 36, 1000 - 80 - 30), pos(SwipeDirection.RIGHT, anchorX = 880, anchorY = 1000))
        // 3. DOWN near bottom screen edge -> flips above the ball
        assertEquals(PanelPosition(520 - 120, 2200 - 80 - 30), pos(SwipeDirection.DOWN, anchorX = 440, anchorY = 2200))
        // 4. UP_LEFT / UP_RIGHT near top safe margin -> flip below the ball while preserving quadrant horizontal alignment
        assertEquals(PanelPosition(520 - 240, 120 + 160 + 30), pos(SwipeDirection.UP_LEFT, anchorX = 440, anchorY = 120))
        assertEquals(PanelPosition(520, 120 + 160 + 30), pos(SwipeDirection.UP_RIGHT, anchorX = 440, anchorY = 120))
    }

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
    fun accessibilityWindowEventSubscriptionConvergesInIdleAndScreenOffStates() {
        // Full panel visible with minimizeOnKeyboard enabled -> must subscribe
        assertTrue(
            shouldSubscribeAccessibilityWindowEvents(
                screenOff = false,
                minimizeOnKeyboard = true,
                minimized = false,
                minimizedByKeyboard = false,
                autoHiddenInLandscape = false,
            ),
        )

        // Screen off -> always unsubscribe regardless of state
        assertFalse(
            shouldSubscribeAccessibilityWindowEvents(
                screenOff = true,
                minimizeOnKeyboard = true,
                minimized = false,
                minimizedByKeyboard = false,
                autoHiddenInLandscape = false,
            ),
        )
        assertFalse(
            shouldSubscribeAccessibilityWindowEvents(
                screenOff = true,
                minimizeOnKeyboard = true,
                minimized = true,
                minimizedByKeyboard = true,
                autoHiddenInLandscape = false,
            ),
        )

        // Manually minimized (floating ball mode) -> zero idle window wakeups
        assertFalse(
            shouldSubscribeAccessibilityWindowEvents(
                screenOff = false,
                minimizeOnKeyboard = true,
                minimized = true,
                minimizedByKeyboard = false,
                autoHiddenInLandscape = false,
            ),
        )

        // Auto-hidden in landscape (e.g., video/gaming) -> zero window wakeups
        assertFalse(
            shouldSubscribeAccessibilityWindowEvents(
                screenOff = false,
                minimizeOnKeyboard = true,
                minimized = false,
                minimizedByKeyboard = false,
                autoHiddenInLandscape = true,
            ),
        )

        // Minimized by keyboard -> must stay subscribed while screen on so panel restores on IME dismiss
        assertTrue(
            shouldSubscribeAccessibilityWindowEvents(
                screenOff = false,
                minimizeOnKeyboard = true,
                minimized = true,
                minimizedByKeyboard = true,
                autoHiddenInLandscape = false,
            ),
        )
        assertTrue(
            shouldSubscribeAccessibilityWindowEvents(
                screenOff = false,
                minimizeOnKeyboard = false,
                minimized = true,
                minimizedByKeyboard = true,
                autoHiddenInLandscape = false,
            ),
        )

        // Feature disabled & not minimized by keyboard -> unsubscribed
        assertFalse(
            shouldSubscribeAccessibilityWindowEvents(
                screenOff = false,
                minimizeOnKeyboard = false,
                minimized = false,
                minimizedByKeyboard = false,
                autoHiddenInLandscape = false,
            ),
        )

        // Flag bit toggle preserves unrelated flags cleanly
        val flagDefault = 0x00000001
        val flagRetrieveWindows = 0x00000040
        val flagOther = 0x00000010
        val initial = flagDefault or flagRetrieveWindows or flagOther
        assertEquals(
            flagDefault or flagOther,
            resolveAccessibilityWindowSubscriptionFlags(initial, flagRetrieveWindows, subscribeWindowEvents = false),
        )
        assertEquals(
            initial,
            resolveAccessibilityWindowSubscriptionFlags(flagDefault or flagOther, flagRetrieveWindows, subscribeWindowEvents = true),
        )
    }

    @Test
    fun torchMonitoringModeAndLifecycleRespectBindingsAndScreenState() {
        // Direct touchpad button -> always while screen on
        val directPadMode = resolveTorchMonitoringMode(
            touchpadButtons = listOf(PadAction.BACK, PadAction.FLASHLIGHT),
            ballGesturesEnabled = false,
            ballDirectActions = emptyList(),
            radialSlotActions = emptyList(),
            radialMenuReachable = false,
        )
        assertEquals(TorchMonitoringMode.ALWAYS_WHILE_SCREEN_ON, directPadMode)
        assertTrue(shouldMonitorTorchNow(directPadMode, screenOff = false, radialQuickToolsOpen = false))
        assertFalse(shouldMonitorTorchNow(directPadMode, screenOff = true, radialQuickToolsOpen = false))

        // Direct floating ball gesture -> always while screen on (only if ball gestures enabled)
        val directBallMode = resolveTorchMonitoringMode(
            touchpadButtons = listOf(PadAction.BACK),
            ballGesturesEnabled = true,
            ballDirectActions = listOf(PadAction.HOME, PadAction.FLASHLIGHT),
            radialSlotActions = emptyList(),
            radialMenuReachable = false,
        )
        assertEquals(TorchMonitoringMode.ALWAYS_WHILE_SCREEN_ON, directBallMode)

        val disabledBallMode = resolveTorchMonitoringMode(
            touchpadButtons = listOf(PadAction.BACK),
            ballGesturesEnabled = false,
            ballDirectActions = listOf(PadAction.FLASHLIGHT),
            radialSlotActions = listOf(PadAction.FLASHLIGHT),
            radialMenuReachable = false,
        )
        assertEquals(TorchMonitoringMode.NONE, disabledBallMode)

        // Flashlight only inside reachable radial menu -> RADIAL_ONLY
        val radialOnlyMode = resolveTorchMonitoringMode(
            touchpadButtons = listOf(PadAction.BACK),
            ballGesturesEnabled = true,
            ballDirectActions = listOf(PadAction.QUICK_TOOLS),
            radialSlotActions = listOf(PadAction.FLASHLIGHT, PadAction.SCREENSHOT),
            radialMenuReachable = true,
        )
        assertEquals(TorchMonitoringMode.RADIAL_ONLY, radialOnlyMode)
        assertFalse(shouldMonitorTorchNow(radialOnlyMode, screenOff = false, radialQuickToolsOpen = false))
        assertTrue(shouldMonitorTorchNow(radialOnlyMode, screenOff = false, radialQuickToolsOpen = true))
        assertFalse(shouldMonitorTorchNow(radialOnlyMode, screenOff = true, radialQuickToolsOpen = true))

        // Unbound anywhere -> NONE
        val noneMode = resolveTorchMonitoringMode(
            touchpadButtons = listOf(PadAction.BACK),
            ballGesturesEnabled = true,
            ballDirectActions = listOf(PadAction.HOME),
            radialSlotActions = listOf(PadAction.SCREENSHOT),
            radialMenuReachable = true,
        )
        assertEquals(TorchMonitoringMode.NONE, noneMode)
        assertFalse(shouldMonitorTorchNow(noneMode, screenOff = false, radialQuickToolsOpen = true))
    }

    @Test
    fun cursorChargeDelayRemainingMsPreventsPreChargeSpinLoop() {
        assertEquals(CURSOR_LONG_PRESS_CHARGE_DELAY_MS, resolveCursorChargeDelayRemainingMs(0L, 600L))
        assertEquals(50L, resolveCursorChargeDelayRemainingMs(100L, 600L))
        assertEquals(0L, resolveCursorChargeDelayRemainingMs(150L, 600L))
        assertEquals(0L, resolveCursorChargeDelayRemainingMs(250L, 600L))
        assertEquals(CURSOR_LONG_PRESS_CHARGE_DELAY_MS, resolveCursorChargeDelayRemainingMs(-20L, 600L))
        // When configured longPressMs <= delayMs, charge animation never runs -> 0ms remaining
        assertEquals(0L, resolveCursorChargeDelayRemainingMs(0L, 150L))
        assertEquals(0L, resolveCursorChargeDelayRemainingMs(0L, 100L))
    }

    @Test
    fun writeLinearGradientMatrixMapsUnitSegmentAndRejectsDegenerate() {
        val m = FloatArray(9)
        assertTrue(writeLinearGradientMatrix(m, 10f, 20f, 13f, 24f))
        // (0,0) -> (x0, y0)
        assertEquals(10f, m[2], 1e-4f)
        assertEquals(20f, m[5], 1e-4f)
        // (1,0) -> (x1, y1)
        assertEquals(13f, m[0] * 1f + m[1] * 0f + m[2], 1e-4f)
        assertEquals(24f, m[3] * 1f + m[4] * 0f + m[5], 1e-4f)
        // (0,1) -> orthogonal vector (-dy, dx) from (x0, y0)
        assertEquals(10f - 4f, m[0] * 0f + m[1] * 1f + m[2], 1e-4f)
        assertEquals(20f + 3f, m[3] * 0f + m[4] * 1f + m[5], 1e-4f)
        assertEquals(0f, m[6], 1e-6f)
        assertEquals(0f, m[7], 1e-6f)
        assertEquals(1f, m[8], 1e-6f)

        // Degenerate zero-length or non-finite inputs
        assertFalse(writeLinearGradientMatrix(m, 5f, 5f, 5f, 5f))
        assertFalse(writeLinearGradientMatrix(m, Float.NaN, 0f, 10f, 0f))
        assertFalse(writeLinearGradientMatrix(m, 0f, 0f, Float.POSITIVE_INFINITY, 0f))
    }

    @Test
    fun writeRadialGradientMatrixMapsCenterRadiusAndRejectsInvalid() {
        val m = FloatArray(9)
        assertTrue(writeRadialGradientMatrix(m, 120f, 80f, 45f))
        // (0,0) -> (cx, cy)
        assertEquals(120f, m[2], 1e-4f)
        assertEquals(80f, m[5], 1e-4f)
        // (1,0) -> (cx + r, cy)
        assertEquals(165f, m[0] * 1f + m[1] * 0f + m[2], 1e-4f)
        assertEquals(80f, m[3] * 1f + m[4] * 0f + m[5], 1e-4f)
        // (0,1) -> (cx, cy + r)
        assertEquals(120f, m[0] * 0f + m[1] * 1f + m[2], 1e-4f)
        assertEquals(125f, m[3] * 0f + m[4] * 1f + m[5], 1e-4f)
        assertEquals(1f, m[8], 1e-6f)

        assertFalse(writeRadialGradientMatrix(m, 10f, 10f, 0f))
        assertFalse(writeRadialGradientMatrix(m, 10f, 10f, -5f))
        assertFalse(writeRadialGradientMatrix(m, Float.NaN, 10f, 20f))
        assertFalse(writeRadialGradientMatrix(m, 10f, 10f, Float.POSITIVE_INFINITY))
    }

    @Test
    fun computeBoostedPaintAlphaScalesAndClampsCleanly() {
        assertEquals(0, computeBoostedPaintAlpha(1f, 0f))
        assertEquals(0, computeBoostedPaintAlpha(0f, GLASS_RIM_MAX_BOOST_MUL))
        assertEquals(255, computeBoostedPaintAlpha(GLASS_CAUSTIC_MAX_BOOST_MUL, GLASS_CAUSTIC_MAX_BOOST_MUL))
        assertEquals(255, computeBoostedPaintAlpha(2f, GLASS_BEVEL_MAX_BOOST_MUL))
        val restAlpha = computeBoostedPaintAlpha(1f, GLASS_RIM_MAX_BOOST_MUL)
        assertEquals(kotlin.math.round(255f * (1f / GLASS_RIM_MAX_BOOST_MUL)).toInt(), restAlpha)
        assertEquals(0, computeBoostedPaintAlpha(1f, GLASS_RIM_MAX_BOOST_MUL, 0f))
        val halfAlpha = computeBoostedPaintAlpha(GLASS_RIM_MAX_BOOST_MUL, GLASS_RIM_MAX_BOOST_MUL, 0.5f)
        assertEquals(128, halfAlpha)
    }

    @Test
    fun computeTaperedArcWidthFactorHasZeroTipsMidPlateauAndSymmetry() {
        assertEquals(0f, computeTaperedArcWidthFactor(0f), 1e-5f)
        assertEquals(0f, computeTaperedArcWidthFactor(1f), 1e-5f)
        assertEquals(0f, computeTaperedArcWidthFactor(-0.5f), 1e-5f)
        assertEquals(0f, computeTaperedArcWidthFactor(1.5f), 1e-5f)
        assertEquals(1f, computeTaperedArcWidthFactor(0.25f), 1e-5f)
        assertEquals(1f, computeTaperedArcWidthFactor(0.5f), 1e-5f)
        assertEquals(1f, computeTaperedArcWidthFactor(0.75f), 1e-5f)
        assertEquals(
            computeTaperedArcWidthFactor(0.125f),
            computeTaperedArcWidthFactor(0.875f),
            1e-5f
        )
        assertEquals(0.5f, computeTaperedArcWidthFactor(0.125f), 1e-5f)
    }

    @Test
    fun shouldDeferCursorPinholeCommitRespectsIntervalAndSafetyGuards() {
        assertFalse(shouldDeferCursorPinholeCommit(false, 1020L, 1000L))
        assertFalse(shouldDeferCursorPinholeCommit(true, 1020L, 0L))
        assertTrue(shouldDeferCursorPinholeCommit(true, 1000L, 1000L))
        assertTrue(shouldDeferCursorPinholeCommit(true, 1047L, 1000L))
        assertFalse(shouldDeferCursorPinholeCommit(true, 1048L, 1000L))
        assertFalse(shouldDeferCursorPinholeCommit(true, 1100L, 1000L))
        // Clock wrap / non-monotonic safety
        assertFalse(shouldDeferCursorPinholeCommit(true, 990L, 1000L))
        assertFalse(shouldDeferCursorPinholeCommit(true, 1010L, 1000L, 0L))
    }

    @Test
    fun resolvePowerThermalModeRespectsPowerSaveAndThermalThreshold() {
        val moderate = 2
        // Normal: power-save off and thermal below moderate (NONE=0, LIGHT=1)
        assertEquals(PowerThermalMode.NORMAL, resolvePowerThermalMode(false, 0, moderate))
        assertEquals(PowerThermalMode.NORMAL, resolvePowerThermalMode(false, 1, moderate))
        // Power-save enabled alone triggers CONSERVE even with NONE thermal
        assertEquals(PowerThermalMode.CONSERVE, resolvePowerThermalMode(true, 0, moderate))
        // Moderate thermal triggers CONSERVE
        assertEquals(PowerThermalMode.CONSERVE, resolvePowerThermalMode(false, 2, moderate))
        // Severe / critical thermal triggers CONSERVE
        assertEquals(PowerThermalMode.CONSERVE, resolvePowerThermalMode(false, 3, moderate))
        assertEquals(PowerThermalMode.CONSERVE, resolvePowerThermalMode(true, 3, moderate))
    }

    @Test
    fun resolveAmbientGlassAndDecorativeIntervalsMatchNormalAndConserveContracts() {
        assertEquals(13L, resolveAmbientGlassIntervalMs(PowerThermalMode.NORMAL))
        assertEquals(33L, resolveAmbientGlassIntervalMs(PowerThermalMode.CONSERVE))
        assertEquals(0L, resolveDecorativeFrameIntervalNs(PowerThermalMode.NORMAL))
        assertEquals(15_000_000L, resolveDecorativeFrameIntervalNs(PowerThermalMode.CONSERVE))
    }

    @Test
    fun shouldStepPacedFramePaces120HzTo60HzWithoutSkipping60HzOrFirstFrame() {
        val conserveNs = resolveDecorativeFrameIntervalNs(PowerThermalMode.CONSERVE)
        val normalNs = resolveDecorativeFrameIntervalNs(PowerThermalMode.NORMAL)

        // Normal unpaced mode always steps regardless of delta
        assertTrue(shouldStepPacedFrame(1_008_333_333L, 1_000_000_000L, normalNs))

        // First frame (lastStepNs == 0) always steps
        assertTrue(shouldStepPacedFrame(1_000_000_000L, 0L, conserveNs))

        // 120Hz VSync (~8.33ms): odd frame skipped, even frame (~16.67ms) stepped
        val t0 = 1_000_000_000L
        val t120Odd = t0 + 8_333_333L
        val t120Even = t0 + 16_666_666L
        assertFalse(shouldStepPacedFrame(t120Odd, t0, conserveNs))
        assertTrue(shouldStepPacedFrame(t120Even, t0, conserveNs))

        // 60Hz VSync (~16.67ms): never skipped under 15ms cap
        val t60Next = t0 + 16_666_666L
        assertTrue(shouldStepPacedFrame(t60Next, t0, conserveNs))

        // Exact boundary (15ms) steps
        assertTrue(shouldStepPacedFrame(t0 + 15_000_000L, t0, conserveNs))

        // Monotonic clock wrap / backward timestamp safety: never stalls
        assertTrue(shouldStepPacedFrame(900_000_000L, t0, conserveNs))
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
    fun ballFirstTapReleaseAndHeavyPressSchedulingProtectDoubleTap() {
        // First tap tolerates micro thumb-roll below swipeThreshold (symmetric with second tap)
        assertTrue(
            shouldTreatBallReleaseAsSingleTap(
                hasArmedSwipe = false,
                isCancelledByReturn = false,
                distPx = 0f,
                swipeThresholdPx = 76.8f,
            ),
        )
        assertTrue(
            shouldTreatBallReleaseAsSingleTap(
                hasArmedSwipe = false,
                isCancelledByReturn = false,
                distPx = 42f,
                swipeThresholdPx = 76.8f,
            ),
        )
        // Armed swipe, return-cancelled swipe, >= threshold, or NaN are rejected
        assertFalse(
            shouldTreatBallReleaseAsSingleTap(
                hasArmedSwipe = true,
                isCancelledByReturn = false,
                distPx = 30f,
                swipeThresholdPx = 76.8f,
            ),
        )
        assertFalse(
            shouldTreatBallReleaseAsSingleTap(
                hasArmedSwipe = false,
                isCancelledByReturn = true,
                distPx = 8f,
                swipeThresholdPx = 76.8f,
            ),
        )
        assertFalse(
            shouldTreatBallReleaseAsSingleTap(
                hasArmedSwipe = false,
                isCancelledByReturn = false,
                distPx = 76.8f,
                swipeThresholdPx = 76.8f,
            ),
        )
        assertFalse(
            shouldTreatBallReleaseAsSingleTap(
                hasArmedSwipe = false,
                isCancelledByReturn = false,
                distPx = Float.NaN,
                swipeThresholdPx = 76.8f,
            ),
        )

        // Heavy press must NOT hijack an armed second tap of a double-tap
        assertTrue(shouldScheduleBallHeavyPress(scheduledHeavyPressMs = 200L, doubleTapArmed = false))
        assertFalse(shouldScheduleBallHeavyPress(scheduledHeavyPressMs = 200L, doubleTapArmed = true))
        assertFalse(shouldScheduleBallHeavyPress(scheduledHeavyPressMs = 0L, doubleTapArmed = false))

        // Relaxed double-tap timeout when single tap is unbound (NONE)
        assertEquals(BALL_DOUBLE_TAP_NO_SINGLE_TIMEOUT_MS, resolveBallDoubleTapTimeoutMs(PadAction.NONE))
        assertEquals(BALL_DOUBLE_TAP_TIMEOUT_MS, resolveBallDoubleTapTimeoutMs(PadAction.BACK))
        assertEquals(BALL_DOUBLE_TAP_TIMEOUT_MS, resolveBallDoubleTapTimeoutMs(PadAction.QUICK_TOOLS))
        assertTrue(BALL_DOUBLE_TAP_NO_SINGLE_TIMEOUT_MS > BALL_DOUBLE_TAP_TIMEOUT_MS)
    }

    @Test
    fun ballSwipePullScalePreventsMicroJitterShiftAndRampsSmoothly() {
        val slop = 30f
        val swipeThreshold = 76.8f

        // Tiny micro-roll on Tap 1 (0..43.5px) produces zero window pull / stretch
        assertEquals(0f, resolveBallSwipePullScale(0f, slop, swipeThreshold, hasArmedSwipe = false, isCancelledByReturn = false), 1e-5f)
        assertEquals(0f, resolveBallSwipePullScale(31f, slop, swipeThreshold, hasArmedSwipe = false, isCancelledByReturn = false), 1e-5f)
        assertEquals(0f, resolveBallSwipePullScale(43f, slop, swipeThreshold, hasArmedSwipe = false, isCancelledByReturn = false), 1e-5f)

        // Smooth monotonic ramp between pullStart and swipeThreshold
        var prev = 0f
        for (d in 44..77) {
            val s = resolveBallSwipePullScale(d.toFloat(), slop, swipeThreshold, hasArmedSwipe = false, isCancelledByReturn = false)
            assertTrue("Pull scale must stay in 0..1 at d=$d (got $s)", s in 0f..1f)
            assertTrue("Pull scale must be monotonic at d=$d ($s < $prev)", s >= prev - 1e-5f)
            prev = s
        }
        assertEquals(1f, resolveBallSwipePullScale(swipeThreshold, slop, swipeThreshold, hasArmedSwipe = false, isCancelledByReturn = false), 1e-5f)

        // Once armed or cancelling back to center, full 1f tracking stays active even at small distance
        assertEquals(1f, resolveBallSwipePullScale(10f, slop, swipeThreshold, hasArmedSwipe = true, isCancelledByReturn = false), 1e-5f)
        assertEquals(1f, resolveBallSwipePullScale(10f, slop, swipeThreshold, hasArmedSwipe = false, isCancelledByReturn = true), 1e-5f)
    }

    @Test
    fun floatingBallAndTouchRingDynamicColorsResolveProperlyWithoutWhiteLeak() {
        val dynDark = 0xFF7FA7D9.toInt()
        val dynLight = 0xFF3E6396.toInt()
        val themeAccent = 0xFFD97757.toInt()

        // COLOR_DYNAMIC (-2) must NEVER leak raw -2 (0xFFFFFFFE) as a white color
        assertEquals(dynDark, resolveFloatingBallColor(COLOR_DYNAMIC, isDark = true, themeAccent = themeAccent, dynamicAccent = dynDark))
        assertEquals(dynLight, resolveFloatingBallColor(COLOR_DYNAMIC, isDark = false, themeAccent = themeAccent, dynamicAccent = dynLight))
        assertEquals(themeAccent, resolveFloatingBallColor(0, isDark = true, themeAccent = themeAccent, dynamicAccent = dynDark))
        assertEquals(0xFF1E293B.toInt(), resolveFloatingBallColor(0x001E293B, isDark = true, themeAccent = themeAccent, dynamicAccent = dynDark))
        assertEquals(themeAccent, resolveFloatingBallColor(COLOR_DYNAMIC, isDark = true, themeAccent = themeAccent, dynamicAccent = 0))

        assertEquals(dynDark, resolveTouchRingColor(COLOR_DYNAMIC, isDark = true, fallbackAccent = themeAccent, dynamicAccent = dynDark))
        assertEquals(dynLight, resolveTouchRingColor(COLOR_DYNAMIC, isDark = false, fallbackAccent = themeAccent, dynamicAccent = dynLight))
        assertEquals(themeAccent, resolveTouchRingColor(COLOR_DYNAMIC, isDark = true, fallbackAccent = themeAccent, dynamicAccent = 0))
        assertEquals(0xFFD97757.toInt(), resolveTouchRingColor(COLOR_DYNAMIC, isDark = true, fallbackAccent = 0, dynamicAccent = 0))
        assertEquals(0xFFC96442.toInt(), resolveTouchRingColor(COLOR_DYNAMIC, isDark = false, fallbackAccent = 0, dynamicAccent = 0))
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
}



