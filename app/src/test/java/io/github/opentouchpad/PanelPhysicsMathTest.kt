package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelPhysicsMathTest {

    @Test
    fun springImplementationsLimitExtremeDragWithoutChangingItsDirection() {
        val initial = PanelSpringState(x = 3f, y = -4f)
        val mutable = MutablePanelSpringState(x = initial.x, y = initial.y)
        val next = stepPanelDragSpring(initial, 3f, -4f, 0f, 0.016f, isDragging = true)
        stepPanelDragSpringInPlace(mutable, 3f, -4f, 0f, 0.016f, isDragging = true)

        assertEquals(0.81f, next.x, 0.0001f)
        assertEquals(-1.08f, next.y, 0.0001f)
        assertEquals(next.x, mutable.x, 0.0001f)
        assertEquals(next.y, mutable.y, 0.0001f)
        assertTrue(mutable.isAtRestForTarget(next.x, next.y, targetGrab = 0f))
    }

    @Test
    fun emptyPanelDimensionsClearThePreviousDragTransform() {
        val matrix = FloatArray(9) { 2f }

        assertFalse(computePanelDragMatrix(matrix, 120f, 0f, 0.5f, 0.5f, 1f))
        assertEquals(listOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), matrix.toList())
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
    fun releaseRejectsAStoppedOrReversedTailWithoutChangingTheLiveFit() {
        val out = FloatArray(2)
        for (end in listOf(25f, 30f, 40f)) {
            val tracker = PanelDragVelocityTracker()
            for (i in 0..3) tracker.addSample(i * 10_000_000L, i * 10f, 15f)
            tracker.addSample(40_000_000L, end, 15f)
            tracker.computeVelocityInto(out, 40_000_000L)
            assertTrue(out[0] > 600f)
            assertEquals(end > 30f, tracker.computeReleaseGlideInto(out, 42_000_000L, 1f))
            assertEquals(if (end > 30f) 880f else 0f, out[0], 0.001f)
            assertEquals(0f, out[1], 0f)
        }
        // Just above the input deadzone the ramp still produces a sub-threshold glide.
        assertFalse(computePanelReleaseGlideVelocityInto(out, 111f, 0f, 1f))
        assertEquals(0f, out[0], 0f)
    }

    @Test
    fun glideStopsAtTheSameDistanceAcrossRatesAndDensities() {
        for (density in listOf(1f, 2.625f, 4f)) {
            for (hz in listOf(30, 60, 90, 120, 240)) {
                val state = floatArrayOf(0f, 0f, 600f * density, 800f * density)
                repeat(hz / 2) {
                    assertEquals(0, stepPanelGlideInPlace(state, 1f / hz, 1000f, 1000f, density))
                }
                // Integral of exponential velocity until it reaches 10 dp/s.
                val distance = (1000f - 10f) * PANEL_GLIDE_TAU_SEC
                assertEquals(distance * 0.6f, state[0] / density, 0.0001f)
                assertEquals(distance * 0.8f, state[1] / density, 0.0001f)
                assertEquals(0f, state[2], 0f)
                assertEquals(0f, state[3], 0f)
            }
        }
        val almostStopped = floatArrayOf(0f, 0f, 11f, 0f)
        // The right edge is beyond the physical stopping point but inside a full 40 ms step.
        assertEquals(0, stepPanelGlideInPlace(almostStopped, 0.040f, 0.1f, 1f, 1f))
        assertEquals(0.052f, almostStopped[0], 0.000001f)
        assertEquals(0f, almostStopped[2], 0f)
    }

    @Test
    fun wallImpactAndTangentStopAreIndependentOfFramePartition() {
        val impact = FloatArray(2)
        for (steps in listOf(1, 2, 5, 10)) {
            // At x = 0, |vx| has dropped by 13 / 0.052 = 250 px/s.
            val state = floatArrayOf(13f, 3f, -1000f, 15f)
            var hitCount = 0
            repeat(steps) {
                val hits = stepPanelGlideInPlace(state, 0.040f / steps, 100f, 100f, 1f, impactOut = impact)
                if (hits != 0) {
                    hitCount++
                    assertEquals(PANEL_GLIDE_HIT_LEFT, hits)
                    assertEquals(-750f, impact[0], 0.001f)
                } else {
                    assertEquals(0f, impact[0], 0f)
                }
                assertEquals(0f, impact[1], 0f)
            }
            assertEquals(1, hitCount)
            assertEquals(0f, state[0], 0f)
            assertEquals(3f + 5f * PANEL_GLIDE_TAU_SEC, state[1], 0.00001f)
            assertEquals(0f, state[2], 0f)
            assertEquals(0f, state[3], 0f)
        }
        // If the tangent is already below threshold on contact it stops immediately.
        val slow = floatArrayOf(13f, 3f, -1000f, 9f)
        assertEquals(PANEL_GLIDE_HIT_LEFT, stepPanelGlideInPlace(slow, 0.04f, 100f, 100f, 1f))
        assertEquals(3f + 9f * 0.013f, slow[1], 0.00001f)
        assertEquals(0f, slow[3], 0f)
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
    fun panelPhysicsEdgeGuardsBottomWallAndSpringRestHelpersBehaveDeterministically() {
        val out = FloatArray(2)
        val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

        // 1. Invalid child / zero lag returns zero parallax cleanly
        computePanelChildParallaxInto(out, 10f, 10f, 0f, 40f, 50f, 50f, 300f, 300f, 0.5f, 0.5f, 12f, 1f, identity)
        assertEquals(0f, out[0], 0f)
        assertEquals(0f, out[1], 0f)

        // Child flush against left panel edge pushed further left -> maxT == 0 returns zero offset
        computePanelChildParallaxInto(out, 0f, 10f, 40f, 40f, 200f, 200f, 300f, 300f, 1f, 0f, 18f, 1f, identity)
        assertEquals(0f, out[0], 0f)
        assertEquals(0f, out[1], 0f)

        // 2. Non-finite release velocity rejected safely
        assertFalse(computePanelReleaseGlideVelocityInto(out, Float.NaN, 500f, 2f))
        assertFalse(computePanelReleaseGlideVelocityInto(out, 500f, Float.POSITIVE_INFINITY, 2f))

        // 3. Bottom wall hit during glide sets PANEL_GLIDE_HIT_BOTTOM and zeroes vy
        val bottomState = floatArrayOf(200f, 995f, 600f, 1500f)
        val bottomHits = stepPanelGlideInPlace(bottomState, dtSec = 1f / 60f, maxX = 1000f, maxY = 1000f, density = 2f)
        assertEquals(PANEL_GLIDE_HIT_BOTTOM, bottomHits)
        assertEquals(1000f, bottomState[1], 1e-4f)
        assertEquals(0f, bottomState[3], 1e-4f)

        // 4. Drag target below deadzone zeroes output
        computePanelDragTargetInto(out, 10f, 10f, density = 3f)
        assertEquals(0f, out[0], 0f)
        assertEquals(0f, out[1], 0f)

        // 5. MutablePanelSpringState isAtRestForTarget, applyGrabImpulse, applyWallBumpImpulse
        val mut = MutablePanelSpringState()
        assertTrue(mut.isAtRestForTarget(0f, 0f, 0f, 0f))
        mut.vy = 0.5f
        assertFalse(mut.isAtRestForTarget(0f, 0f, 0f, 0f))
        mut.reset()
        mut.applyGrabImpulse()
        assertTrue(mut.grabVel >= 6.0f)
        assertFalse(mut.isAtRestForTarget(0f, 0f, 0f, 0f))
        mut.reset()
        mut.applyWallBumpImpulse(hitAxisX = 1f, hitAxisY = -1f, speedRatio = 0f)
        assertEquals(0f, mut.vx, 0f)
        mut.applyWallBumpImpulse(hitAxisX = 1f, hitAxisY = -1f, speedRatio = 0.8f)
        assertTrue(mut.vx < 0f && mut.vy > 0f)
    }
}
