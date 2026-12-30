package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureReliabilityMathTest {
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
    fun onlyStillHoldsSlowDownAndMovementRestartsTheDelay() {
        val start = 1_000_000_000L
        for (normal in listOf(0L, DECORATIVE_FRAME_INTERVAL_CONSERVE_NS)) {
            assertEquals(normal, ringFrameIntervalNs(normal, true, start, start + 399_999_999L))
            assertEquals(STILL_HOLD_INTERVAL_NS, ringFrameIntervalNs(normal, true, start, start + 400_000_000L))
            assertEquals(normal, ringFrameIntervalNs(normal, false, start, start + 500_000_000L))
            assertEquals(normal, ringFrameIntervalNs(normal, true, start + 450_000_000L, start + 500_000_000L))
        }
    }

    @Test
    fun delayedPostsSkipIntermediateVsyncsAndAccountForLateFrames() {
        val start = 1_000_000_000L
        assertEquals(0L, decorativeFrameDelayMs(0L, start, STILL_HOLD_INTERVAL_NS))
        assertEquals(0L, decorativeFrameDelayMs(start, start, 0L))
        assertEquals(0L, decorativeFrameDelayMs(start, start + 40_000_000L, STILL_HOLD_INTERVAL_NS))
        assertEquals(8L, decorativeFrameDelayMs(start, start + 4_000_000L, DECORATIVE_FRAME_INTERVAL_CONSERVE_NS))

        // Simulate one second, counting every callback including those too early to step.
        fun callbacks(hz: Int, interval: Long): Int {
            var lastStep = start
            var due = start + decorativeFrameDelayMs(start, start, interval) * 1_000_000L
            var count = 0
            for (i in 1..hz) {
                val now = start + i * 1_000_000_000L / hz
                if (now < due) continue
                count++
                if (shouldStepPacedFrame(now, lastStep, interval)) lastStep = now
                due = now + decorativeFrameDelayMs(lastStep, now, interval) * 1_000_000L
            }
            return count
        }
        assertEquals(120, callbacks(120, 0L))
        assertEquals(60, callbacks(120, DECORATIVE_FRAME_INTERVAL_CONSERVE_NS))
        for (hz in listOf(60, 90, 120, 144)) {
            assertTrue("refresh=$hz", callbacks(hz, STILL_HOLD_INTERVAL_NS) in 24..30)
        }
    }

    @Test
    fun decorativePacingKeepsUniformIntervalsAcrossRefreshRates() {
        for ((hz, stride) in listOf(60 to 1, 90 to 2, 120 to 2, 144 to 3, 165 to 3)) {
            var last = 1_000_000_000L
            for (i in 1..hz) {
                val time = 1_000_000_000L + i * 1_000_000_000L / hz
                val step = shouldStepPacedFrame(time, last, DECORATIVE_FRAME_INTERVAL_CONSERVE_NS)
                assertEquals("refresh=$hz frame=$i", i % stride == 0, step)
                if (step) last = time
            }
        }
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
    fun keyboardMinimizeDecisionIsEdgeTriggeredAndRespectsManualExpand() {
        // 1. First IME popup (false -> true) triggers minimize
        assertEquals(
            KeyboardMinimizeDecision(
                action = KeyboardMinimizeAction.MINIMIZE_FOR_KEYBOARD,
                nextImeVisible = true,
                nextAwaitImeBaseline = false,
            ),
            resolveKeyboardMinimizeDecision(
                minimizeOnKeyboard = true,
                minimized = false,
                minimizedByKeyboard = false,
                imeVisible = true,
                wasImeVisible = false,
                awaitImeBaseline = false,
            ),
        )

        // Already minimized by keyboard while IME stays visible -> NONE, stays armed on IME visible
        assertEquals(
            KeyboardMinimizeDecision(
                action = KeyboardMinimizeAction.NONE,
                nextImeVisible = true,
                nextAwaitImeBaseline = false,
            ),
            resolveKeyboardMinimizeDecision(
                minimizeOnKeyboard = true,
                minimized = true,
                minimizedByKeyboard = true,
                imeVisible = true,
                wasImeVisible = true,
                awaitImeBaseline = false,
            ),
        )

        // 2. Manual expand while IME stays open (wasImeVisible = true, imeVisible = true) returns NONE repeatedly
        val firstStayOpen = resolveKeyboardMinimizeDecision(
            minimizeOnKeyboard = true,
            minimized = false,
            minimizedByKeyboard = false,
            imeVisible = true,
            wasImeVisible = true,
            awaitImeBaseline = false,
        )
        assertEquals(
            KeyboardMinimizeDecision(
                action = KeyboardMinimizeAction.NONE,
                nextImeVisible = true,
                nextAwaitImeBaseline = false,
            ),
            firstStayOpen,
        )
        val secondStayOpen = resolveKeyboardMinimizeDecision(
            minimizeOnKeyboard = true,
            minimized = false,
            minimizedByKeyboard = false,
            imeVisible = true,
            wasImeVisible = firstStayOpen.nextImeVisible,
            awaitImeBaseline = firstStayOpen.nextAwaitImeBaseline,
        )
        assertEquals(firstStayOpen, secondStayOpen)

        // 3. IME hides (true -> false) while manually expanded resets nextImeVisible = false so next popup minimizes again
        val imeHidWhileExpanded = resolveKeyboardMinimizeDecision(
            minimizeOnKeyboard = true,
            minimized = false,
            minimizedByKeyboard = false,
            imeVisible = false,
            wasImeVisible = true,
            awaitImeBaseline = false,
        )
        assertEquals(
            KeyboardMinimizeDecision(
                action = KeyboardMinimizeAction.NONE,
                nextImeVisible = false,
                nextAwaitImeBaseline = false,
            ),
            imeHidWhileExpanded,
        )
        assertEquals(
            KeyboardMinimizeDecision(
                action = KeyboardMinimizeAction.MINIMIZE_FOR_KEYBOARD,
                nextImeVisible = true,
                nextAwaitImeBaseline = false,
            ),
            resolveKeyboardMinimizeDecision(
                minimizeOnKeyboard = true,
                minimized = false,
                minimizedByKeyboard = false,
                imeVisible = true,
                wasImeVisible = imeHidWhileExpanded.nextImeVisible,
                awaitImeBaseline = imeHidWhileExpanded.nextAwaitImeBaseline,
            ),
        )

        // 4. IME hides while minimizedByKeyboard = true restores panel
        assertEquals(
            KeyboardMinimizeDecision(
                action = KeyboardMinimizeAction.RESTORE_FROM_KEYBOARD,
                nextImeVisible = false,
                nextAwaitImeBaseline = false,
            ),
            resolveKeyboardMinimizeDecision(
                minimizeOnKeyboard = true,
                minimized = true,
                minimizedByKeyboard = true,
                imeVisible = false,
                wasImeVisible = true,
                awaitImeBaseline = false,
            ),
        )

        // 5. Manual expand from manually-minimized state (awaitImeBaseline = true)
        val baselineImeOpen = resolveKeyboardMinimizeDecision(
            minimizeOnKeyboard = true,
            minimized = false,
            minimizedByKeyboard = false,
            imeVisible = true,
            wasImeVisible = false,
            awaitImeBaseline = true,
        )
        assertEquals(
            KeyboardMinimizeDecision(
                action = KeyboardMinimizeAction.NONE,
                nextImeVisible = true,
                nextAwaitImeBaseline = false,
            ),
            baselineImeOpen,
        )
        val baselineImeClosed = resolveKeyboardMinimizeDecision(
            minimizeOnKeyboard = true,
            minimized = false,
            minimizedByKeyboard = false,
            imeVisible = false,
            wasImeVisible = false,
            awaitImeBaseline = true,
        )
        assertEquals(
            KeyboardMinimizeDecision(
                action = KeyboardMinimizeAction.NONE,
                nextImeVisible = false,
                nextAwaitImeBaseline = false,
            ),
            baselineImeClosed,
        )
        assertEquals(
            KeyboardMinimizeAction.MINIMIZE_FOR_KEYBOARD,
            resolveKeyboardMinimizeDecision(
                minimizeOnKeyboard = true,
                minimized = false,
                minimizedByKeyboard = false,
                imeVisible = true,
                wasImeVisible = baselineImeClosed.nextImeVisible,
                awaitImeBaseline = baselineImeClosed.nextAwaitImeBaseline,
            ).action,
        )

        // 6. Disabling minimizeOnKeyboard restores if minimizedByKeyboard = true and resets flags
        assertEquals(
            KeyboardMinimizeDecision(
                action = KeyboardMinimizeAction.RESTORE_FROM_KEYBOARD,
                nextImeVisible = false,
                nextAwaitImeBaseline = false,
            ),
            resolveKeyboardMinimizeDecision(
                minimizeOnKeyboard = false,
                minimized = true,
                minimizedByKeyboard = true,
                imeVisible = true,
                wasImeVisible = true,
                awaitImeBaseline = true,
            ),
        )
        assertEquals(
            KeyboardMinimizeDecision(
                action = KeyboardMinimizeAction.NONE,
                nextImeVisible = false,
                nextAwaitImeBaseline = false,
            ),
            resolveKeyboardMinimizeDecision(
                minimizeOnKeyboard = false,
                minimized = false,
                minimizedByKeyboard = false,
                imeVisible = true,
                wasImeVisible = true,
                awaitImeBaseline = true,
            ),
        )

        // 7. Manually minimized state (minimized = true, minimizedByKeyboard = false) always returns NONE
        assertEquals(
            KeyboardMinimizeDecision(
                action = KeyboardMinimizeAction.NONE,
                nextImeVisible = true,
                nextAwaitImeBaseline = false,
            ),
            resolveKeyboardMinimizeDecision(
                minimizeOnKeyboard = true,
                minimized = true,
                minimizedByKeyboard = false,
                imeVisible = true,
                wasImeVisible = false,
                awaitImeBaseline = true,
            ),
        )
        assertEquals(
            KeyboardMinimizeDecision(
                action = KeyboardMinimizeAction.NONE,
                nextImeVisible = false,
                nextAwaitImeBaseline = false,
            ),
            resolveKeyboardMinimizeDecision(
                minimizeOnKeyboard = true,
                minimized = true,
                minimizedByKeyboard = false,
                imeVisible = false,
                wasImeVisible = true,
                awaitImeBaseline = true,
            ),
        )
    }

    @Test
    fun shouldShowCursorOverlayHidesWhenMinimizedOrAutoHiddenInLandscape() {
        assertTrue(shouldShowCursorOverlay(minimized = false, autoHiddenInLandscape = false))
        assertFalse(shouldShowCursorOverlay(minimized = true, autoHiddenInLandscape = false))
        assertFalse(shouldShowCursorOverlay(minimized = false, autoHiddenInLandscape = true))
        assertFalse(shouldShowCursorOverlay(minimized = true, autoHiddenInLandscape = true))
    }

    @Test
    fun resolveDisplayMetricsPrefersLiveDisplayOverStaleServiceConfigAfterScreenOff() {
        // 1. Stale landscape WindowMetrics + stale landscape Configuration after wake while live Display is portrait
        assertEquals(
            ResolvedDisplayMetrics(width = 1080, height = 2400, isLandscape = false),
            resolveDisplayMetrics(
                metricsWidth = 2400,
                metricsHeight = 1080,
                displayWidth = 1080,
                displayHeight = 2400,
                configOrientation = ORIENTATION_LANDSCAPE_VALUE,
                fromConfigChange = false,
                trustWindowMetrics = true,
            ),
        )

        // 2. Both WindowMetrics and Display already portrait, only service Configuration.orientation is stale landscape
        assertEquals(
            ResolvedDisplayMetrics(width = 1080, height = 2400, isLandscape = false),
            resolveDisplayMetrics(
                metricsWidth = 1080,
                metricsHeight = 2400,
                displayWidth = 1080,
                displayHeight = 2400,
                configOrientation = ORIENTATION_LANDSCAPE_VALUE,
                fromConfigChange = false,
                trustWindowMetrics = true,
            ),
        )

        // 3. Normal landscape phone
        assertEquals(
            ResolvedDisplayMetrics(width = 2400, height = 1080, isLandscape = true),
            resolveDisplayMetrics(
                metricsWidth = 2400,
                metricsHeight = 1080,
                displayWidth = 2400,
                displayHeight = 1080,
                configOrientation = ORIENTATION_LANDSCAPE_VALUE,
                fromConfigChange = false,
                trustWindowMetrics = true,
            ),
        )

        // 4. Config change where WindowMetrics already updated to portrait while Display lags 1 frame
        assertEquals(
            ResolvedDisplayMetrics(width = 1080, height = 2400, isLandscape = false),
            resolveDisplayMetrics(
                metricsWidth = 1080,
                metricsHeight = 2400,
                displayWidth = 2400,
                displayHeight = 1080,
                configOrientation = ORIENTATION_PORTRAIT_VALUE,
                fromConfigChange = true,
                trustWindowMetrics = true,
            ),
        )

        // 5. Config change where both WindowMetrics and Display lag 1 frame behind portrait config on non-square phone
        assertEquals(
            ResolvedDisplayMetrics(width = 1080, height = 2400, isLandscape = false),
            resolveDisplayMetrics(
                metricsWidth = 2400,
                metricsHeight = 1080,
                displayWidth = 2400,
                displayHeight = 1080,
                configOrientation = ORIENTATION_PORTRAIT_VALUE,
                fromConfigChange = true,
                trustWindowMetrics = true,
            ),
        )

        // 6. Unfolded foldable / near-square inner screen preserves exact dimensions and OEM config orientation
        assertEquals(
            ResolvedDisplayMetrics(width = 2208, height = 1768, isLandscape = false),
            resolveDisplayMetrics(
                metricsWidth = 2208,
                metricsHeight = 1768,
                displayWidth = 2208,
                displayHeight = 1768,
                configOrientation = ORIENTATION_PORTRAIT_VALUE,
                fromConfigChange = false,
                trustWindowMetrics = true,
            ),
        )
        assertEquals(
            ResolvedDisplayMetrics(width = 2208, height = 1768, isLandscape = false),
            resolveDisplayMetrics(
                metricsWidth = 2208,
                metricsHeight = 1768,
                displayWidth = 2208,
                displayHeight = 1768,
                configOrientation = ORIENTATION_PORTRAIT_VALUE,
                fromConfigChange = true,
                trustWindowMetrics = true,
            ),
        )
        assertEquals(
            ResolvedDisplayMetrics(width = 2208, height = 1768, isLandscape = true),
            resolveDisplayMetrics(
                metricsWidth = 2208,
                metricsHeight = 1768,
                displayWidth = 2208,
                displayHeight = 1768,
                configOrientation = ORIENTATION_UNDEFINED_VALUE,
                fromConfigChange = false,
                trustWindowMetrics = true,
            ),
        )

        // 7. Fallbacks when only one source is available or screen is square
        assertEquals(
            ResolvedDisplayMetrics(width = 1080, height = 2400, isLandscape = false),
            resolveDisplayMetrics(
                metricsWidth = 0,
                metricsHeight = 0,
                displayWidth = 1080,
                displayHeight = 2400,
                configOrientation = ORIENTATION_LANDSCAPE_VALUE,
                fromConfigChange = false,
                trustWindowMetrics = true,
            ),
        )
        assertEquals(
            ResolvedDisplayMetrics(width = 1080, height = 2400, isLandscape = false),
            resolveDisplayMetrics(
                metricsWidth = 1080,
                metricsHeight = 2400,
                displayWidth = 0,
                displayHeight = 0,
                configOrientation = ORIENTATION_PORTRAIT_VALUE,
                fromConfigChange = false,
                trustWindowMetrics = true,
            ),
        )
        assertEquals(
            ResolvedDisplayMetrics(width = 1800, height = 1800, isLandscape = true),
            resolveDisplayMetrics(
                metricsWidth = 1800,
                metricsHeight = 1800,
                displayWidth = 1800,
                displayHeight = 1800,
                configOrientation = ORIENTATION_LANDSCAPE_VALUE,
                fromConfigChange = false,
                trustWindowMetrics = true,
            ),
        )

        // 8. Legacy API 26-29 path swaps on config change lag but trusts live Display outside config change
        assertEquals(
            ResolvedDisplayMetrics(width = 2400, height = 1080, isLandscape = true),
            resolveDisplayMetrics(
                metricsWidth = 1080,
                metricsHeight = 2400,
                displayWidth = 1080,
                displayHeight = 2400,
                configOrientation = ORIENTATION_LANDSCAPE_VALUE,
                fromConfigChange = true,
                trustWindowMetrics = false,
            ),
        )
        assertEquals(
            ResolvedDisplayMetrics(width = 1080, height = 2400, isLandscape = false),
            resolveDisplayMetrics(
                metricsWidth = 1080,
                metricsHeight = 2400,
                displayWidth = 1080,
                displayHeight = 2400,
                configOrientation = ORIENTATION_LANDSCAPE_VALUE,
                fromConfigChange = false,
                trustWindowMetrics = false,
            ),
        )
        assertEquals(
            ResolvedDisplayMetrics(width = 1080, height = 2400, isLandscape = false),
            resolveDisplayMetrics(
                metricsWidth = 1080,
                metricsHeight = 2400,
                displayWidth = 0,
                displayHeight = 0,
                configOrientation = ORIENTATION_PORTRAIT_VALUE,
                fromConfigChange = false,
                trustWindowMetrics = false,
            ),
        )
    }

    @Test
    fun shouldRebuildPanelForDisplayStateDetectsRotationBoundsAndOrientationDesync() {
        // Perfectly synchronized portrait state -> no rebuild
        assertFalse(
            shouldRebuildPanelForDisplayState(
                screenW = 1080,
                screenH = 2400,
                isLandscape = false,
                displayRotation = 0,
                lastPanelScreenW = 1080,
                lastPanelScreenH = 2400,
                lastPanelLandscape = false,
                lastPanelDisplayRotation = 0,
                landscapeAutoHidden = false,
                expectedAutoHidden = false,
                attachedWindowRotation = 0,
                isBallWindowOutOfBounds = false,
            ),
        )
        // Screen size mismatch
        assertTrue(
            shouldRebuildPanelForDisplayState(
                screenW = 1080,
                screenH = 2400,
                isLandscape = false,
                displayRotation = 0,
                lastPanelScreenW = 2400,
                lastPanelScreenH = 1080,
                lastPanelLandscape = false,
                lastPanelDisplayRotation = 0,
                landscapeAutoHidden = false,
                expectedAutoHidden = false,
            ),
        )
        // Orientation flag mismatch alone
        assertTrue(
            shouldRebuildPanelForDisplayState(
                screenW = 1800,
                screenH = 1800,
                isLandscape = false,
                displayRotation = 0,
                lastPanelScreenW = 1800,
                lastPanelScreenH = 1800,
                lastPanelLandscape = true,
                lastPanelDisplayRotation = 0,
                landscapeAutoHidden = false,
                expectedAutoHidden = false,
            ),
        )
        // Display rotation changed (e.g., 0 <-> 2 or 1 -> 0)
        assertTrue(
            shouldRebuildPanelForDisplayState(
                screenW = 1080,
                screenH = 2400,
                isLandscape = false,
                displayRotation = 0,
                lastPanelScreenW = 1080,
                lastPanelScreenH = 2400,
                lastPanelLandscape = false,
                lastPanelDisplayRotation = 1,
                landscapeAutoHidden = false,
                expectedAutoHidden = false,
            ),
        )
        // Attached window's display rotation disagrees with live display rotation
        assertTrue(
            shouldRebuildPanelForDisplayState(
                screenW = 1080,
                screenH = 2400,
                isLandscape = false,
                displayRotation = 0,
                lastPanelScreenW = 1080,
                lastPanelScreenH = 2400,
                lastPanelLandscape = false,
                lastPanelDisplayRotation = 0,
                landscapeAutoHidden = false,
                expectedAutoHidden = false,
                attachedWindowRotation = 1,
            ),
        )
        // Auto-hide state mismatch
        assertTrue(
            shouldRebuildPanelForDisplayState(
                screenW = 1080,
                screenH = 2400,
                isLandscape = false,
                displayRotation = 0,
                lastPanelScreenW = 1080,
                lastPanelScreenH = 2400,
                lastPanelLandscape = false,
                lastPanelDisplayRotation = 0,
                landscapeAutoHidden = true,
                expectedAutoHidden = false,
            ),
        )
        // Ball window out of portrait bounds (e.g. stale landscape X=2100 on 1080-wide screen)
        assertTrue(isOverlayBallOutOfBounds(x = 2100, y = 400, ballSize = 180, screenW = 1080, screenH = 2400))
        assertFalse(isOverlayBallOutOfBounds(x = 900, y = 1800, ballSize = 180, screenW = 1080, screenH = 2400))
        assertFalse(isOverlayBallOutOfBounds(x = 900, y = 1800, ballSize = 0, screenW = 1080, screenH = 2400))
        assertFalse(isOverlayBallOutOfBounds(x = 900, y = 1800, ballSize = 180, screenW = 0, screenH = 2400))
        assertTrue(
            shouldRebuildPanelForDisplayState(
                screenW = 1080,
                screenH = 2400,
                isLandscape = false,
                displayRotation = 0,
                lastPanelScreenW = 1080,
                lastPanelScreenH = 2400,
                lastPanelLandscape = false,
                lastPanelDisplayRotation = 0,
                landscapeAutoHidden = false,
                expectedAutoHidden = false,
                isBallWindowOutOfBounds = true,
            ),
        )
        // Wake settle schedule is non-empty and monotonically increasing
        assertTrue(WAKE_BOUNDS_SETTLE_DELAYS_MS.size >= 2)
        assertTrue(WAKE_BOUNDS_SETTLE_DELAYS_MS[0] > 0L)
        assertTrue(WAKE_BOUNDS_SETTLE_DELAYS_MS[1] > WAKE_BOUNDS_SETTLE_DELAYS_MS[0])
    }

    @Test
    fun resolveClampedSwipeSegmentShiftsInwardAtScreenEdgesAndNeverEmitsStationaryTap() {
        // 1. Cursor at top edge y=0 scrolling UP (dy=-400) shifts start inward to (500, 400) -> (500, 0)
        val topEdgeUp = resolveClampedSwipeSegment(
            cursorX = 500f,
            cursorY = 0f,
            dx = 0f,
            dy = -400f,
            screenW = 1080,
            screenH = 2400,
            minDistancePx = 72f,
        )!!
        assertEquals(500f, topEdgeUp.startX, 0.01f)
        assertEquals(400f, topEdgeUp.startY, 0.01f)
        assertEquals(500f, topEdgeUp.endX, 0.01f)
        assertEquals(0f, topEdgeUp.endY, 0.01f)

        // 2. Cursor near top edge y=10px (< minDistancePx=72px) also shifts inward to preserve scroll distance
        val nearTopEdge = resolveClampedSwipeSegment(
            cursorX = 500f,
            cursorY = 10f,
            dx = 0f,
            dy = -400f,
            screenW = 1080,
            screenH = 2400,
            minDistancePx = 72f,
        )!!
        assertEquals(400f, nearTopEdge.startY, 0.01f)
        assertEquals(0f, nearTopEdge.endY, 0.01f)

        // 3. Bottom, left, and right edges preserve direction and span
        val bottomDown = resolveClampedSwipeSegment(500f, 2399f, 0f, 400f, 1080, 2400, 72f)!!
        assertEquals(1999f, bottomDown.startY, 0.01f)
        assertEquals(2399f, bottomDown.endY, 0.01f)

        val leftEdge = resolveClampedSwipeSegment(0f, 800f, -500f, 0f, 1080, 2400, 72f)!!
        assertEquals(500f, leftEdge.startX, 0.01f)
        assertEquals(0f, leftEdge.endX, 0.01f)

        val rightEdge = resolveClampedSwipeSegment(1079f, 800f, 500f, 0f, 1080, 2400, 72f)!!
        assertEquals(579f, rightEdge.startX, 0.01f)
        assertEquals(1079f, rightEdge.endX, 0.01f)

        // 4. Mid-screen swipe starts directly at cursor without shifting
        val midScreen = resolveClampedSwipeSegment(500f, 1200f, 0f, -400f, 1080, 2400, 72f)!!
        assertEquals(1200f, midScreen.startY, 0.01f)
        assertEquals(800f, midScreen.endY, 0.01f)

        // 5. Degenerate screen, too-small request (< minDistancePx), or non-finite inputs return null
        assertEquals(null, resolveClampedSwipeSegment(0f, 0f, 0f, -400f, 1080, 1, 72f))
        assertEquals(null, resolveClampedSwipeSegment(0f, 0f, 0f, -400f, 1080, 40, 72f))
        assertEquals(null, resolveClampedSwipeSegment(500f, 0f, 0f, -20f, 1080, 2400, 72f))
        assertEquals(null, resolveClampedSwipeSegment(500f, 500f, 0f, 0f, 1080, 2400, 72f))
        assertEquals(null, resolveClampedSwipeSegment(500f, 500f, Float.NaN, -400f, 1080, 2400, 72f))
        assertEquals(null, resolveClampedSwipeSegment(500f, 500f, 0f, -400f, 1080, 2400, Float.NaN))
    }

    @Test
    fun shouldCancelDragForDisplayChangeDetectsRotationAndResizeOnlyAfterInit() {
        // Initial uninitialized metrics must never trigger cancellation
        assertFalse(shouldCancelDragForDisplayChange(0, 0, 0, 1080, 2400, 0))
        assertFalse(shouldCancelDragForDisplayChange(0, 0, 0, 2400, 1080, 1))
        // Pure appearance / identical coordinate system preserves DRAG_LOCK
        assertFalse(shouldCancelDragForDisplayChange(1080, 2400, 0, 1080, 2400, 0))
        // 90-degree rotation, 180-degree half-turn, or foldable resize cancels stale pixel drag trail
        assertTrue(shouldCancelDragForDisplayChange(1080, 2400, 0, 2400, 1080, 1))
        assertTrue(shouldCancelDragForDisplayChange(1080, 2400, 0, 1080, 2400, 2))
        assertTrue(shouldCancelDragForDisplayChange(1080, 2400, 0, 1800, 2200, 0))
    }
}
