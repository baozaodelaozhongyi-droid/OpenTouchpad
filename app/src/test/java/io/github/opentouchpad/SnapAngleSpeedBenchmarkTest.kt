package io.github.opentouchpad

import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end angle x entry-speed x target-size benchmark on real [MutableSnapAssistState]
 * (`predictIntent = true`, [AssistSnapConfig.AUTOMATIC], cold start).
 * Outputs `build/reports/snap-sweep/angle-speed.csv` (JUnit cwd = `app/`).
 */
class SnapAngleSpeedBenchmarkTest {

    private companion object {
        const val DENSITY = 2f
        const val DENSITY_D = 2.0
        const val SCREEN_PX = 2800
        const val CENTER_DP = 700.0
        const val CENTER_THRESH_DP = 0.005f
        const val MAX_PRE_SPEED_DP = 6000.0
        const val MAX_PRE_DIST_DP = 400.0
        const val PRE_DUR_SEC = 0.10
        const val PASS_EXIT_DP = 12.0
        const val BASE_MS = 1000L
        const val RAD_TO_DEG = 180.0 / PI
        const val DEG_TO_RAD = PI / 180.0
        // Only the two duplicate coverage workers set this env var to sample every 30 deg; default runs the full sweep.
        const val COVERAGE_SAMPLE_ENV = "SNAP_SWEEP_COVERAGE_SAMPLE"
        const val EXPECTED_TOTAL_FULL = 41_472
        const val EXPECTED_TOTAL_COVERAGE_SAMPLE = 6_048
        const val CSV_HEADER =
            "width_dp,height_dp,angle_deg,speed_dp_s,offset_dp,mode,fps," +
                "actual_entry_speed,actual_angle,hit,control_hit,centered," +
                "first_center_speed,err_dp,control_err_dp,raw_err_dp,max_lateral_dp,locked,exit"
        val SPEEDS = intArrayOf(5, 12, 24, 45, 65, 90, 110, 130, 160, 220, 300, 440, 560, 720, 1200, 1800, 2400, 3000)
    }

    private class TargetSpec(val w: Int, val h: Int, val stepDeg: Int)

    private class RunState {
        var rawX = 0f; var rawY = 0f; var xC = 0f; var yC = 0f; var xN = 0f; var yN = 0f
        var frame = 0; var firstRawEntryFrame = -1
        var enteredRaw = false; var enteredCenter = false; var exitedCenter = false
        var centered = false; var locked = false
        var actualEntrySpeed = 0.0; var actualAngle = 0.0
        var firstCenterSpeed = 0f; var maxLatDp = 0f

        fun init(sxDp: Double, syDp: Double) {
            rawX = (sxDp * DENSITY_D).toFloat(); rawY = (syDp * DENSITY_D).toFloat()
            xC = rawX; yC = rawY; xN = rawX; yN = rawY
            frame = 0; firstRawEntryFrame = -1
            enteredRaw = false; enteredCenter = false; exitedCenter = false
            centered = false; locked = false
            actualEntrySpeed = 0.0; actualAngle = 0.0
            firstCenterSpeed = 0f; maxLatDp = 0f
        }
    }

    private class Agg(size: Int) {
        val total = IntArray(size); val centered = IntArray(size); val hit = IntArray(size)
        val ctrlHit = IntArray(size); val locked = IntArray(size); val exited = IntArray(size)
        val errSum = DoubleArray(size); val ctrlErrSum = DoubleArray(size); val latSum = DoubleArray(size)

        fun add(i: Int, rs: RunState, hitC: Boolean, hitN: Boolean, err: Double, ctrlErr: Double) {
            total[i]++
            if (rs.centered) centered[i]++
            if (hitC) hit[i]++
            if (hitN) ctrlHit[i]++
            if (rs.locked) locked[i]++
            if (rs.exitedCenter) exited[i]++
            errSum[i] += err; ctrlErrSum[i] += ctrlErr; latSum[i] += rs.maxLatDp
        }
    }

    @Test
    fun benchmarkAngleSpeedSweep() {
        val coverageSample = System.getenv(COVERAGE_SAMPLE_ENV) == "true"
        val specs = arrayOf(
            TargetSpec(32, 32, if (coverageSample) 30 else 1),
            TargetSpec(16, 16, if (coverageSample) 30 else 10),
            TargetSpec(24, 24, if (coverageSample) 30 else 10),
            TargetSpec(48, 48, if (coverageSample) 30 else 10),
            TargetSpec(80, 80, if (coverageSample) 30 else 10),
            TargetSpec(96, 40, if (coverageSample) 30 else 10),
            TargetSpec(40, 96, if (coverageSample) 30 else 10),
        )
        val expectedTotal = if (coverageSample) EXPECTED_TOTAL_COVERAGE_SAMPLE else EXPECTED_TOTAL_FULL
        val auto = AssistSnapConfig.AUTOMATIC
        val stateC = MutableSnapAssistState(predictIntent = true)
        val stateN = MutableSnapAssistState(predictIntent = true)
        val rs = RunState()
        val sb = StringBuilder(192)
        val coverage = BooleanArray(expectedTotal)
        val aimBySpeed = Agg(SPEEDS.size)
        val passBySpeed = Agg(SPEEDS.size)
        val aimBySize = Agg(specs.size)

        var totalRows = 0; var fastPassTotal = 0; var fastPassCentered = 0
        var lowAimTotal = 0; var lowAimOvershootC = 0; var lowAimMissC = 0; var lowAimMissN = 0
        var slowAimN = 0; var slowAimErrSum = 0.0; var slowAimCtrlErrSum = 0.0; var slowAimRawErrSum = 0.0
        var slowPassN = 0; var slowPassCentered = 0
        var pass90_110N = 0; var pass90_110StillInsideC = 0
        var midLowN = 0; var midLowCtr = 0; var midLowGainSum = 0.0; var midLowMaxGain = Double.NEGATIVE_INFINITY

        val csvFile = File("build/reports/snap-sweep/angle-speed.csv")
        csvFile.parentFile?.mkdirs()

        BufferedWriter(OutputStreamWriter(FileOutputStream(csvFile), StandardCharsets.UTF_8), 64 * 1024).use { writer ->
            writer.write(CSV_HEADER)
            writer.newLine()

            var sizeBase = 0
            for (sizeIdx in specs.indices) {
                val spec = specs[sizeIdx]
                val rect = SnapRect(
                    left = ((CENTER_DP - spec.w * 0.5) * DENSITY_D).toInt(),
                    top = ((CENTER_DP - spec.h * 0.5) * DENSITY_D).toInt(),
                    right = ((CENTER_DP + spec.w * 0.5) * DENSITY_D).toInt(),
                    bottom = ((CENTER_DP + spec.h * 0.5) * DENSITY_D).toInt(),
                )
                val snap = buildSnapTargetSnapshot(listOf(rect), DENSITY, SCREEN_PX, SCREEN_PX)
                assertTrue("Snapshot missing small target ${spec.w}x${spec.h}", snap.smallTargets.isNotEmpty())
                val lDp = rect.left / DENSITY_D; val tDp = rect.top / DENSITY_D
                val rDp = rect.right / DENSITY_D; val bDp = rect.bottom / DENSITY_D
                val rcxDp = (lDp + rDp) * 0.5; val rcyDp = (tDp + bDp) * 0.5
                val rcxPx = rect.centerX; val rcyPx = rect.centerY
                val absOffDp = min(spec.w, spec.h) * 0.25
                val angleCount = 360 / spec.stepDeg

                for (angleIdx in 0 until angleCount) {
                    val angleDeg = angleIdx * spec.stepDeg
                    val rad = angleDeg * DEG_TO_RAD
                    val ux = cos(rad); val uy = sin(rad)
                    val px = -uy; val py = ux
                    val pxF = px.toFloat(); val pyF = py.toFloat()

                    for (speedIdx in SPEEDS.indices) {
                        val speedInt = SPEEDS[speedIdx]
                        val v = speedInt.toDouble()
                        val fps = if (speedInt <= 12) 60 else 120
                        val dt = 1.0 / fps; val dtF = dt.toFloat(); val s = v * dt
                        val invScale = 1f / (DENSITY * dtF)

                        for (sideIdx in 0..1) {
                            val offDp = if (sideIdx == 0) absOffDp else -absOffDp
                            val endX = rcxDp + px * offDp; val endY = rcyDp + py * offDp
                            val distL = rayDist(endX, endY, -ux, -uy, lDp, tDp, rDp, bDp)
                            val distM = rayDist(endX, endY, ux, uy, lDp, tDp, rDp, bDp)
                            val entryX = endX - ux * distL; val entryY = endY - uy * distL
                            val into = min(0.25 * s, 0.1 * distL)
                            val qCrossStart = into - s

                            for (modeIdx in 0..1) {
                                val isAim = modeIdx == 0
                                val covIdx = sizeBase + ((angleIdx * SPEEDS.size + speedIdx) * 2 + sideIdx) * 2 + modeIdx
                                assertFalse("Duplicate grid slot $covIdx", coverage[covIdx])
                                coverage[covIdx] = true

                                stateC.reset(); stateN.reset()
                                stateC.beginTouch(); stateN.beginTouch()

                                val nPre: Int
                                if (isAim) {
                                    nPre = (PRE_DUR_SEC * fps).roundToInt().coerceAtLeast(1)
                                    val tPre = nPre * dt
                                    val maxStart = 2.0 * MAX_PRE_DIST_DP / tPre - v
                                    val vStart = max(v, min(min(3.0 * v, MAX_PRE_SPEED_DP), maxStart))
                                    val aPre = (vStart - v) / tPre
                                    val q0 = qCrossStart - (v * tPre + 0.5 * aPre * tPre * tPre)
                                    rs.init(entryX + ux * q0, entryY + uy * q0)
                                    for (k in nPre - 1 downTo 0) {
                                        val tau = k * dt
                                        val q = qCrossStart - (v * tau + 0.5 * aPre * tau * tau)
                                        stepPair(rs, stateC, stateN, snap, rect, auto, entryX + ux * q, entryY + uy * q, dt, dtF, invScale, pxF, pyF)
                                    }
                                    stepPair(rs, stateC, stateN, snap, rect, auto, entryX + ux * into, entryY + uy * into, dt, dtF, invScale, pxF, pyF)
                                    val rem = distL - into
                                    val nPost = ceil(2.0 * rem / s).toInt().coerceAtLeast(1)
                                    for (j in 1..nPost) {
                                        val u = j.toDouble() / nPost
                                        val q = into + rem * (1.0 - (1.0 - u) * (1.0 - u))
                                        stepPair(rs, stateC, stateN, snap, rect, auto, entryX + ux * q, entryY + uy * q, dt, dtF, invScale, pxF, pyF)
                                    }
                                } else {
                                    val minPre = if (fps == 60) 6 else 12
                                    nPre = max(minPre, ceil((0.15 * v).coerceIn(6.0, 60.0) / s).toInt())
                                    val q0 = qCrossStart - nPre * s
                                    rs.init(entryX + ux * q0, entryY + uy * q0)
                                    for (k in nPre - 1 downTo 0) {
                                        val q = qCrossStart - k * s
                                        stepPair(rs, stateC, stateN, snap, rect, auto, entryX + ux * q, entryY + uy * q, dt, dtF, invScale, pxF, pyF)
                                    }
                                    stepPair(rs, stateC, stateN, snap, rect, auto, entryX + ux * into, entryY + uy * into, dt, dtF, invScale, pxF, pyF)
                                    val nPost = ceil((distL + distM + PASS_EXIT_DP - into) / s).toInt().coerceAtLeast(1)
                                    for (j in 1..nPost) {
                                        val q = into + j * s
                                        stepPair(rs, stateC, stateN, snap, rect, auto, entryX + ux * q, entryY + uy * q, dt, dtF, invScale, pxF, pyF)
                                    }
                                }

                                val endMs = BASE_MS + (rs.frame * dt * 1000.0).toLong()
                                stateC.endTouch(elapsedMs = endMs, canRecordHabit = false)
                                stateN.endTouch(elapsedMs = endMs, canRecordHabit = false)

                                val tag = "${spec.w}x${spec.h} a=$angleDeg v=$speedInt m=$modeIdx"
                                assertTrue("Non-finite final $tag", rs.xC.isFinite() && rs.yC.isFinite() && rs.xN.isFinite() && rs.yN.isFinite())
                                assertTrue("Raw never entered $tag", rs.enteredRaw)
                                assertEquals("First entry frame $tag", nPre + 1, rs.firstRawEntryFrame)
                                assertTrue("Entry speed $tag got=${rs.actualEntrySpeed}", abs(rs.actualEntrySpeed - v) <= max(0.02, 0.005 * v))
                                assertTrue("Angle $tag got=${rs.actualAngle}", angleDiffDeg(rs.actualAngle, angleDeg.toDouble()) <= 0.25)

                                val err = hypot((rs.xC - rcxPx).toDouble(), (rs.yC - rcyPx).toDouble()) / DENSITY_D
                                val ctrlErr = hypot((rs.xN - rcxPx).toDouble(), (rs.yN - rcyPx).toDouble()) / DENSITY_D
                                val rawErr = hypot((rs.rawX - rcxPx).toDouble(), (rs.rawY - rcyPx).toDouble()) / DENSITY_D
                                assertTrue("Non-finite err $tag", err.isFinite() && ctrlErr.isFinite() && rawErr.isFinite())
                                if (isAim) {
                                    assertTrue("Aim raw end outside $tag", rect.contains(rs.rawX, rs.rawY))
                                    assertTrue("Aim raw end err $tag got=$rawErr exp=$absOffDp", abs(rawErr - absOffDp) <= 0.05)
                                } else {
                                    assertFalse("Pass raw end inside $tag", rect.contains(rs.rawX, rs.rawY))
                                    val pastFar = (rs.rawX / DENSITY_D - entryX) * ux + (rs.rawY / DENSITY_D - entryY) * uy - (distL + distM)
                                    assertTrue("Pass exit margin $tag got=$pastFar", pastFar >= PASS_EXIT_DP - 0.05)
                                }

                                val hitC = rect.contains(rs.xC, rs.yC)
                                val hitN = rect.contains(rs.xN, rs.yN)
                                if (isAim) {
                                    aimBySpeed.add(speedIdx, rs, hitC, hitN, err, ctrlErr)
                                    aimBySize.add(sizeIdx, rs, hitC, hitN, err, ctrlErr)
                                    if (speedInt in 5..45) {
                                        lowAimTotal++
                                        if (!hitC) lowAimMissC++
                                        if (!hitN) lowAimMissN++
                                        if (hitN && !hitC) lowAimOvershootC++
                                    }
                                    if (speedInt in 5..24) {
                                        slowAimN++
                                        slowAimErrSum += err
                                        slowAimCtrlErrSum += ctrlErr
                                        slowAimRawErrSum += rawErr
                                    }
                                    if (sizeIdx == 0 && speedInt in 45..220) {
                                        midLowN++
                                        if (rs.centered) midLowCtr++
                                        val gain = ctrlErr - err
                                        midLowGainSum += gain
                                        if (gain > midLowMaxGain) midLowMaxGain = gain
                                    }
                                } else {
                                    passBySpeed.add(speedIdx, rs, hitC, hitN, err, ctrlErr)
                                    if (speedInt in 5..90) {
                                        slowPassN++
                                        if (rs.centered) slowPassCentered++
                                    }
                                    if (speedInt == 90 || speedInt == 110) {
                                        pass90_110N++
                                        if (hitC) pass90_110StillInsideC++
                                    }
                                    if (speedInt >= 440) {
                                        fastPassTotal++
                                        if (rs.centered) fastPassCentered++
                                    }
                                }

                                sb.setLength(0)
                                sb.append(spec.w).append(',').append(spec.h).append(',').append(angleDeg).append(',').append(speedInt).append(',')
                                appendFixed(sb, offDp, 2).append(',').append(if (isAim) "aim" else "pass").append(',').append(fps).append(',')
                                appendFixed(sb, rs.actualEntrySpeed, 3).append(',')
                                appendFixed(sb, rs.actualAngle, 3).append(',')
                                sb.append(if (hitC) '1' else '0').append(',').append(if (hitN) '1' else '0').append(',').append(if (rs.centered) '1' else '0').append(',')
                                appendFixed(sb, rs.firstCenterSpeed.toDouble(), 3).append(',')
                                appendFixed(sb, err, 4).append(',')
                                appendFixed(sb, ctrlErr, 4).append(',')
                                appendFixed(sb, rawErr, 4).append(',')
                                appendFixed(sb, rs.maxLatDp.toDouble(), 4).append(',')
                                sb.append(if (rs.locked) '1' else '0').append(',').append(if (rs.exitedCenter) '1' else '0')
                                writer.append(sb)
                                writer.newLine()
                                totalRows++
                            }
                        }
                    }
                }
                sizeBase += angleCount * SPEEDS.size * 4
            }
        }

        assertEquals("Total trajectory count mismatch", expectedTotal, totalRows)
        for (i in coverage.indices) assertTrue("Missing grid slot $i", coverage[i])
        printSummary(aimBySpeed, passBySpeed, specs, aimBySize, totalRows, csvFile)

        assertTrue("Expected fast pass rows", fastPassTotal > 0)
        assertEquals("Fast steady pass (>=440 dp/s) must not center", 0, fastPassCentered)
        val midLowMeanGain = if (midLowN > 0) midLowGainSum / midLowN else 0.0
        assertTrue(
            "Expected centering gain on 32x32 mid-low aim (45..220): ctr=$midLowCtr/$midLowN meanGain=$midLowMeanGain maxGain=$midLowMaxGain",
            midLowCtr > 0 && midLowMeanGain > 0.1 && midLowMaxGain > 0.5,
        )

        assertTrue("Expected low-speed aim rows (5..45 dp/s)", lowAimTotal > 0)
        assertEquals(
            "Low-speed aim (5..45 dp/s) centering must not overshoot outside target (missC=$lowAimMissC missN=$lowAimMissN/$lowAimTotal)",
            0,
            lowAimOvershootC,
        )
        assertEquals("Low-speed aim (5..45 dp/s) must keep all hits inside target", 0, lowAimMissC)

        assertTrue("Expected slow aim rows (5..24 dp/s)", slowAimN > 0)
        val slowAimMeanErr = slowAimErrSum / slowAimN
        val slowAimCtrlMeanErr = slowAimCtrlErrSum / slowAimN
        val slowAimRawMeanErr = slowAimRawErrSum / slowAimN
        assertTrue(
            "Slow aim (5..24 dp/s) mean center error must beat baseline (15.47dp), control ($slowAimCtrlMeanErr), and raw ($slowAimRawMeanErr): got=$slowAimMeanErr",
            slowAimMeanErr < slowAimRawMeanErr && slowAimMeanErr < slowAimCtrlMeanErr && slowAimMeanErr < 6.0,
        )

        assertTrue("Expected slow steady pass rows (5..90 dp/s)", slowPassN > 0)
        assertEquals("Slow steady off-center pass (5..90 dp/s) must not trigger active centering", 0, slowPassCentered)
        assertTrue("Expected 90/110 dp/s steady pass rows", pass90_110N > 0)
        assertEquals("Steady off-center pass at 90/110 dp/s must exit target cleanly", 0, pass90_110StillInsideC)
    }

    private fun stepPair(
        rs: RunState, stateC: MutableSnapAssistState, stateN: MutableSnapAssistState,
        snap: SnapTargetSnapshot, rect: SnapRect, cfg: AssistSnapConfig,
        nextXDp: Double, nextYDp: Double, dt: Double, dtF: Float, invScale: Float, pxF: Float, pyF: Float,
    ) {
        rs.frame++
        val nextRawX = (nextXDp * DENSITY_D).toFloat()
        val nextRawY = (nextYDp * DENSITY_D).toFloat()
        val rdx = nextRawX - rs.rawX; val rdy = nextRawY - rs.rawY
        val speedDp = hypot(rdx, rdy) * invScale
        val vxDp = rdx * invScale; val vyDp = rdy * invScale
        val ms = BASE_MS + (rs.frame * dt * 1000.0).toLong()

        val (adxC, adyC) = stateC.adjustStep(
            x = rs.xC, y = rs.yC, dx = rdx, dy = rdy, cursorSpeedDpPerSec = speedDp, ballisticsMultiplier = 1f,
            dtSec = dtF, density = DENSITY, snapshot = snap, dragging = false, config = cfg,
            sensitivity = SNAP_BASELINE_SENSITIVITY, vxDpPerSec = vxDp, vyDpPerSec = vyDp, allowCenter = true, elapsedMs = ms,
        )
        val (adxN, adyN) = stateN.adjustStep(
            x = rs.xN, y = rs.yN, dx = rdx, dy = rdy, cursorSpeedDpPerSec = speedDp, ballisticsMultiplier = 1f,
            dtSec = dtF, density = DENSITY, snapshot = snap, dragging = false, config = cfg,
            sensitivity = SNAP_BASELINE_SENSITIVITY, vxDpPerSec = vxDp, vyDpPerSec = vyDp, allowCenter = false, elapsedMs = ms,
        )
        assertTrue("Non-finite step frame=${rs.frame}", adxC.isFinite() && adyC.isFinite() && adxN.isFinite() && adyN.isFinite())

        val wasIn = rect.contains(rs.rawX, rs.rawY)
        rs.rawX = nextRawX; rs.rawY = nextRawY
        if (!rs.enteredRaw && !wasIn && rect.contains(rs.rawX, rs.rawY)) {
            rs.enteredRaw = true
            rs.firstRawEntryFrame = rs.frame
            rs.actualEntrySpeed = speedDp.toDouble()
            rs.actualAngle = normalizeDeg(atan2(rdy.toDouble(), rdx.toDouble()) * RAD_TO_DEG)
        }
        val stepDeltaDp = hypot(adxC - adxN, adyC - adyN) / DENSITY
        if (!rs.centered && stepDeltaDp > CENTER_THRESH_DP) {
            rs.centered = true
            rs.firstCenterSpeed = speedDp
        }
        rs.xC += adxC; rs.yC += adyC; rs.xN += adxN; rs.yN += adyN
        if (rect.contains(rs.xC, rs.yC)) rs.enteredCenter = true else if (rs.enteredCenter) rs.exitedCenter = true
        if (stateC.lockedTarget != null) rs.locked = true
        val latDp = abs((rs.xC - rs.rawX) * pxF + (rs.yC - rs.rawY) * pyF) / DENSITY
        if (latDp > rs.maxLatDp) rs.maxLatDp = latDp
    }

    private fun rayDist(x: Double, y: Double, dx: Double, dy: Double, l: Double, t: Double, r: Double, b: Double): Double {
        val tx = if (dx > 1e-12) (r - x) / dx else if (dx < -1e-12) (l - x) / dx else Double.POSITIVE_INFINITY
        val ty = if (dy > 1e-12) (b - y) / dy else if (dy < -1e-12) (t - y) / dy else Double.POSITIVE_INFINITY
        return min(tx, ty)
    }

    private fun normalizeDeg(deg: Double): Double {
        val m = deg % 360.0
        val r = if (m < 0.0) m + 360.0 else m
        return if (r >= 360.0 || r == 0.0) 0.0 else r
    }

    private fun angleDiffDeg(a: Double, b: Double): Double {
        val d = abs(normalizeDeg(a) - normalizeDeg(b))
        return min(d, 360.0 - d)
    }

    private fun appendFixed(sb: StringBuilder, value: Double, decimals: Int): StringBuilder {
        var scale = 1L
        repeat(decimals) { scale *= 10L }
        val scaled = (value * scale).roundToLong()
        val absScaled = if (scaled < 0L) { sb.append('-'); -scaled } else scaled
        sb.append(absScaled / scale)
        if (decimals > 0) {
            var frac = absScaled % scale
            sb.append('.')
            var div = scale / 10L
            while (div > 0L) {
                sb.append(('0'.code + (frac / div).toInt()).toChar())
                frac %= div
                div /= 10L
            }
        }
        return sb
    }

    private fun printSummary(aim: Agg, pass: Agg, specs: Array<TargetSpec>, bySize: Agg, total: Int, csv: File) {
        val out = StringBuilder(2048)
        out.append("[SNAP-SWEEP] rows=").append(total).append(" csv=").append(csv.path).append('\n')
        for (m in 0..1) {
            val label = if (m == 0) "aim" else "pass"
            val agg = if (m == 0) aim else pass
            for (i in SPEEDS.indices) {
                val n = agg.total[i]
                if (n == 0) continue
                out.append("  ").append(label).append(" v=").append(SPEEDS[i]).append(" n=").append(n)
                    .append(" ctr=").append(agg.centered[i]).append('/').append(n)
                    .append(" hit=").append(agg.hit[i]).append('/').append(agg.ctrlHit[i])
                appendFixed(out.append(" err="), agg.errSum[i] / n, 2)
                appendFixed(out.append(" ctrl="), agg.ctrlErrSum[i] / n, 2)
                appendFixed(out.append(" gain="), (agg.ctrlErrSum[i] - agg.errSum[i]) / n, 2)
                appendFixed(out.append(" lat="), agg.latSum[i] / n, 2)
                out.append(" lock=").append(agg.locked[i]).append(" exit=").append(agg.exited[i]).append('\n')
            }
        }
        for (i in specs.indices) {
            val n = bySize.total[i]
            if (n == 0) continue
            out.append("  size ").append(specs[i].w).append('x').append(specs[i].h)
                .append(" aim n=").append(n).append(" ctr=").append(bySize.centered[i])
                .append(" hit=").append(bySize.hit[i]).append('/').append(bySize.ctrlHit[i])
            appendFixed(out.append(" gain="), (bySize.ctrlErrSum[i] - bySize.errSum[i]) / n, 2)
            out.append(" lock=").append(bySize.locked[i]).append('\n')
        }
        print(out.toString())
    }
}
