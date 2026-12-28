package io.github.opentouchpad

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Focused regression tests for slow off-center straight aims and steady off-center pass-throughs,
 * verifying lead-guarded lateral-first centering, no premature centered latch, shared braking
 * regardless of allowCenter, wide-row behavior, and cruise-after-flick decel memory expiry.
 */
class SlowOffCenterSnapRegressionTest {

    private val density = 2f
    private val auto = AssistSnapConfig.AUTOMATIC
    private val screenPx = 2800

    private data class SimResult(
        val hitC: Boolean,
        val hitN: Boolean,
        val errCDp: Float,
        val rawErrDp: Float,
        val earlyLatch: Boolean,
        val maxGainDiff: Float,
    )

    private fun runAim(wDp: Int, hDp: Int, angleDeg: Double, speedDp: Int, side: Int): SimResult {
        val centerDp = 700.0
        val rect = SnapRect(
            left = ((centerDp - wDp * 0.5) * density).toInt(),
            top = ((centerDp - hDp * 0.5) * density).toInt(),
            right = ((centerDp + wDp * 0.5) * density).toInt(),
            bottom = ((centerDp + hDp * 0.5) * density).toInt(),
        )
        val snap = buildSnapTargetSnapshot(listOf(rect), density, screenPx, screenPx)
        val stateC = MutableSnapAssistState(predictIntent = true)
        val stateN = MutableSnapAssistState(predictIntent = true)
        stateC.beginTouch()
        stateN.beginTouch()

        val rad = angleDeg * PI / 180.0
        val ux = cos(rad)
        val uy = sin(rad)
        val px = -uy
        val py = ux
        val offDp = side * min(wDp, hDp) * 0.25
        val endX = centerDp + px * offDp
        val endY = centerDp + py * offDp
        val lDp = rect.left.toDouble() / density
        val tDp = rect.top.toDouble() / density
        val rDp = rect.right.toDouble() / density
        val bDp = rect.bottom.toDouble() / density
        val tx = if (-ux > 1e-12) (rDp - endX) / -ux else if (-ux < -1e-12) (lDp - endX) / -ux else Double.POSITIVE_INFINITY
        val ty = if (-uy > 1e-12) (bDp - endY) / -uy else if (-uy < -1e-12) (tDp - endY) / -uy else Double.POSITIVE_INFINITY
        val distL = min(tx, ty)

        val v = speedDp.toDouble()
        val fps = if (speedDp <= 12) 60 else 120
        val dt = 1.0 / fps
        val dtF = dt.toFloat()
        val s = v * dt
        val into = min(0.25 * s, 0.1 * distL)
        val qCrossStart = into - s
        val nPre = (0.10 * fps).roundToInt().coerceAtLeast(1)
        val tPre = nPre * dt
        val vStart = 3.0 * v
        val aPre = (vStart - v) / tPre
        val q0 = qCrossStart - (v * tPre + 0.5 * aPre * tPre * tPre)
        val invScale = 1f / (density * dtF)

        var rawX = ((endX - ux * distL + ux * q0) * density).toFloat()
        var rawY = ((endY - uy * distL + uy * q0) * density).toFloat()
        var xC = rawX
        var yC = rawY
        var xN = rawX
        var yN = rawY
        var centered = false
        var earlyLatch = false
        var maxGainDiff = 0f
        var ms = 1000L

        fun stepTo(nxDp: Double, nyDp: Double) {
            val nextRawX = (nxDp * density).toFloat()
            val nextRawY = (nyDp * density).toFloat()
            val rdx = nextRawX - rawX
            val rdy = nextRawY - rawY
            val spd = hypot(rdx, rdy) * invScale
            ms += (dt * 1000.0).toLong()
            // Compare braking gain only while both states still receive identical inputs (including the first trigger frame).
            val sameInput = !centered && xC == xN && yC == yN
            val (adxC, adyC) = stateC.adjustStep(
                xC, yC, rdx, rdy, spd, 1f, dtF, density, snap, false, auto,
                vxDpPerSec = rdx * invScale, vyDpPerSec = rdy * invScale, allowCenter = true, elapsedMs = ms,
            )
            val (adxN, adyN) = stateN.adjustStep(
                xN, yN, rdx, rdy, spd, 1f, dtF, density, snap, false, auto,
                vxDpPerSec = rdx * invScale, vyDpPerSec = rdy * invScale, allowCenter = false, elapsedMs = ms,
            )
            if (sameInput) {
                maxGainDiff = max(maxGainDiff, kotlin.math.abs(stateC.currentGain - stateN.currentGain))
            }
            if (!centered && hypot(adxC - adxN, adyC - adyN) / density > 0.005f) centered = true
            rawX = nextRawX
            rawY = nextRawY
            xC += adxC
            yC += adyC
            xN += adxN
            yN += adyN
            val rawProjPar = ((rect.centerX - rawX) * ux + (rect.centerY - rawY) * uy) / density
            if (stateC.centeredTargetRect == rect && rawProjPar > 4.0) {
                earlyLatch = true
            }
        }

        val entryX = endX - ux * distL
        val entryY = endY - uy * distL
        for (k in nPre - 1 downTo 0) {
            val tau = k * dt
            val q = qCrossStart - (v * tau + 0.5 * aPre * tau * tau)
            stepTo(entryX + ux * q, entryY + uy * q)
        }
        stepTo(entryX + ux * into, entryY + uy * into)
        val rem = distL - into
        val nPost = ceil(2.0 * rem / s).toInt().coerceAtLeast(1)
        for (j in 1..nPost) {
            val u = j.toDouble() / nPost
            val q = into + rem * (1.0 - (1.0 - u) * (1.0 - u))
            stepTo(entryX + ux * q, entryY + uy * q)
        }
        return SimResult(
            hitC = rect.contains(xC, yC), hitN = rect.contains(xN, yN),
            errCDp = hypot(xC - rect.centerX, yC - rect.centerY) / density,
            rawErrDp = hypot(rawX - rect.centerX, rawY - rect.centerY) / density,
            earlyLatch = earlyLatch, maxGainDiff = maxGainDiff,
        )
    }

    @Test
    fun slowOffCenterAimsDoNotOvershootOrLatchEarlyOnWorstBenchmarkShapes() {
        val cases = listOf(
            Triple(96, 40, 30.0),
            Triple(40, 96, 120.0),
            Triple(32, 32, 23.0),
            Triple(96, 40, 0.0),
        )
        for ((w, h, angle) in cases) {
            for (speed in listOf(5, 12, 24, 45)) {
                for (side in listOf(-1, 1)) {
                    val res = runAim(w, h, angle, speed, side)
                    assertTrue("${w}x$h a=$angle v=$speed s=$side control must hit", res.hitN)
                    assertTrue("${w}x$h a=$angle v=$speed s=$side must not overshoot", res.hitC)
                    assertFalse("${w}x$h a=$angle v=$speed s=$side must not latch centeredTargetRect early", res.earlyLatch)
                    assertTrue(
                        "${w}x$h a=$angle v=$speed s=$side must improve over raw (err=${res.errCDp} raw=${res.rawErrDp})",
                        res.errCDp < res.rawErrDp * 0.5f,
                    )
                    assertEquals(
                        "${w}x$h a=$angle v=$speed s=$side must share braking while inputs match before centering",
                        0f,
                        res.maxGainDiff,
                        0.0001f,
                    )
                }
            }
        }
    }

    @Test
    fun steadyOffCenterPassSuppressesCenteringAndSharesBrakingToExitCleanly() {
        val rect = SnapRect(100 * 2, 100 * 2, 196 * 2, 140 * 2) // 96x40 dp
        val snap = buildSnapTargetSnapshot(listOf(rect), density, screenPx, screenPx)
        for (speed in listOf(5f, 12f, 24f, 45f, 65f, 90f, 110f)) {
            val stateC = MutableSnapAssistState(predictIntent = true)
            val stateN = MutableSnapAssistState(predictIntent = true)
            stateC.beginTouch()
            stateN.beginTouch()
            val fps = if (speed <= 12f) 60 else 120
            val dt = 1f / fps
            val stepDp = speed * dt
            val preDp = max(6f, (0.15f * speed).coerceIn(6f, 60f))
            val steps = ceil((preDp + 96f + 12f) / stepDp).toInt()
            var xC = (100f - preDp) * density
            var xN = xC
            val yStart = (120f + 10f) * density // +10dp off center (minDim/4)
            var yC = yStart
            var yN = yStart
            var centered = false
            var ms = 1000L

            repeat(steps) {
                ms += (dt * 1000f).toLong()
                val rdx = stepDp * density
                val (dxC, dyC) = stateC.adjustStep(
                    xC, yC, rdx, 0f, speed, 1f, dt, density, snap, false, auto,
                    vxDpPerSec = speed, vyDpPerSec = 0f, allowCenter = true, elapsedMs = ms,
                )
                val (dxN, dyN) = stateN.adjustStep(
                    xN, yN, rdx, 0f, speed, 1f, dt, density, snap, false, auto,
                    vxDpPerSec = speed, vyDpPerSec = 0f, allowCenter = false, elapsedMs = ms,
                )
                if (hypot(dxC - dxN, dyC - dyN) / density > 0.005f) centered = true
                assertEquals("Braking must match regardless of allowCenter at v=$speed", stateN.currentGain, stateC.currentGain, 0.0001f)
                xC += dxC; yC += dyC; xN += dxN; yN += dyN
            }
            assertFalse("Steady pass at v=$speed must not trigger active centering", centered)
            assertTrue(
                "Steady pass at v=$speed must exit far edge (xC=${xC / density} right=${rect.right / density})",
                !rect.contains(xC, yC) && xC > rect.right,
            )
            assertNull("Steady pass at v=$speed must never latch centeredTargetRect", stateC.centeredTargetRect)
        }
    }

    @Test
    fun steadyCruiseAfterFlickExpiresDecelMemoryAndAllowsOffCenterPassThrough() {
        val rect = SnapRect(200 * 2, 100 * 2, 232 * 2, 132 * 2) // 32x32 dp
        val snap = buildSnapTargetSnapshot(listOf(rect), density, screenPx, screenPx)
        val state = MutableSnapAssistState(predictIntent = true)
        state.beginTouch()
        val dt = 1f / 120f
        var rawX = 60f * density
        var x = rawX
        var y = 124f * density // +8dp off center
        var earlyLatch = false
        var ms = 1000L

        // Initial brief deceleration (240 -> 90 dp/s over 0.12s) well before reaching target.
        for (i in 1..14) {
            val speed = 240f - (150f * i / 14f)
            val rdx = speed * dt * density
            ms += 8L
            rawX += rdx
            val (dx, dy) = state.adjustStep(x, y, rdx, 0f, speed, 1f, dt, density, snap, false, auto, vxDpPerSec = speed, vyDpPerSec = 0f, elapsedMs = ms)
            x += dx
            y += dy
            if (state.centeredTargetRect != null) earlyLatch = true
        }
        // Sustained flat 90 dp/s cruise driven by fixed raw distance past the prior flick through target + 12dp.
        val cruiseRdx = 90f * dt * density
        val rawEndX = (232f + 12f) * density
        val cruiseSteps = ceil((rawEndX - rawX) / cruiseRdx).toInt()
        repeat(cruiseSteps) {
            ms += 8L
            rawX += cruiseRdx
            val (dx, dy) = state.adjustStep(x, y, cruiseRdx, 0f, 90f, 1f, dt, density, snap, false, auto, vxDpPerSec = 90f, vyDpPerSec = 0f, elapsedMs = ms)
            x += dx
            y += dy
            if (state.centeredTargetRect != null) earlyLatch = true
            if (x > 240f * density) assertEquals(0f, dy, 0.05f)
        }
        assertEquals("Fixed cruise raw endpoint must land near far edge + 12dp", rawEndX, rawX, cruiseRdx)
        assertTrue(
            "Sustained cruise after an old flick must exit far edge (x=${x / density} right=${rect.right / density})",
            x > rect.right,
        )
        assertFalse("Sustained cruise after an old flick must exit target cleanly", rect.contains(x, y))
        assertFalse("Sustained cruise after an old flick must not latch centeredTargetRect early", earlyLatch)
        assertNull(state.centeredTargetRect)
    }

    @Test
    fun wideRowOffCenterSteadyPassStaysFreeWhileDecelAimCentersVertically() {
        val row = SnapRect(20 * 2, 200 * 2, 360 * 2, 252 * 2) // 340x52 dp
        val snap = buildSnapTargetSnapshot(listOf(row), density, screenPx, screenPx)

        // Steady horizontal pass 13dp below row center must not pull vertically.
        val passState = MutableSnapAssistState(predictIntent = true)
        passState.beginTouch()
        val dt = 1f / 120f
        var px = 40f * density
        val py0 = 239f * density
        var py = py0
        var ms = 1000L
        repeat(120) {
            val rdx = 60f * dt * density
            ms += 8L
            val (dx, dy) = passState.adjustStep(px, py, rdx, 0f, 60f, 1f, dt, density, snap, false, auto, vxDpPerSec = 60f, vyDpPerSec = 0f, elapsedMs = ms)
            px += dx
            py += dy
        }
        assertEquals("Wide row off-center steady pass must keep Y steady", py0, py, 0.5f * density)

        // Slow decelerating horizontal aim 13dp below row center must converge toward centerY without latching early.
        val aimState = MutableSnapAssistState(predictIntent = true)
        aimState.beginTouch()
        var ax = 120f * density
        var ay = py0
        ms = 1000L
        for (i in 0 until 120) {
            val t = i / 119f
            val speed = 45f * (1f - t).coerceAtLeast(0.02f)
            val rdx = speed * dt * density
            ms += 8L
            val (dx, dy) = aimState.adjustStep(ax, ay, rdx, 0f, speed, 1f, dt, density, snap, false, auto, vxDpPerSec = speed, vyDpPerSec = 0f, elapsedMs = ms)
            ax += dx
            ay += dy
        }
        assertTrue(
            "Wide row decelerating off-center aim must move vertically toward centerY (y=${ay / density} center=${row.centerY / density})",
            kotlin.math.abs(ay - row.centerY) < kotlin.math.abs(py0 - row.centerY) * 0.4f,
        )
    }
}
