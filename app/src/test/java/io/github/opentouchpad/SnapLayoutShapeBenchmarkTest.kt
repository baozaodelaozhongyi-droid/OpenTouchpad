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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end layout x visual-shape benchmark on real [buildSnapTargetSnapshot] and
 * [MutableSnapAssistState] (`predictIntent = true`, [AssistSnapConfig.AUTOMATIC], cold start).
 * Visual contours are test-side geometry predicates strictly bounded by the clickable [SnapRect];
 * only rectangles are passed to production.
 * Outputs `build/reports/snap-sweep/layout-shape.csv` (JUnit cwd = `app/`).
 */
class SnapLayoutShapeBenchmarkTest {

    private companion object {
        const val DENSITY = 2f
        const val DENSITY_D = 2.0
        const val DENSITY_I = 2
        const val SCREEN_DP = 1400
        const val SCREEN_PX = SCREEN_DP * DENSITY_I
        const val MAX_SCREEN_PX_F = (SCREEN_PX - 1).toFloat()
        const val CENTER_DP = 700.0
        const val NESTED_PAD_DP = 24
        const val CENTER_THRESH_DP = 0.005f
        const val MAX_PRE_SPEED_DP = 6000.0
        const val MAX_PRE_DIST_DP = 400.0
        const val PRE_DUR_SEC = 0.10
        const val PASS_EXIT_DP = 12.0
        const val BASE_MS = 1000L
        const val RAD_TO_DEG = 180.0 / PI
        const val DEG_TO_RAD = PI / 180.0
        const val COVERAGE_SAMPLE_ENV = "SNAP_SWEEP_COVERAGE_SAMPLE"
        const val DENSE_MAX_GAP_DP = 64

        /**
         * Corner probe offset as a fraction of half-width/half-height.
         * Kept at 0.90 so edge/corner bar probes stay within the last valid pixel (2799f, e.g. 2798.8f
         * instead of 2799.4f at 0.95) while curved shapes remain outside and bars remain inside.
         */
        const val PROBE_CORNER_FACTOR = 0.90

        const val GROUP_MAIN = "main"
        const val GROUP_DENSE_EXTRA = "dense_extra"
        const val GROUP_EDGE_CORNER = "edge_corner"
        const val GROUP_PROBE = "probe"

        const val MODE_AIM = 0
        const val MODE_PASS = 1
        const val MODE_PROBE = 2

        const val EXPECTED_MAIN_FULL = 27_648
        const val EXPECTED_EXTRA_FULL = 8_784
        const val EXPECTED_EDGE_FULL = 5_184
        const val EXPECTED_PROBE_FULL = 768
        const val EXPECTED_TOTAL_FULL = 42_384

        const val EXPECTED_MAIN_SAMPLE = 2_304
        const val EXPECTED_EXTRA_SAMPLE = 2_928
        const val EXPECTED_EDGE_SAMPLE = 864
        const val EXPECTED_PROBE_SAMPLE = 384
        const val EXPECTED_TOTAL_SAMPLE = 6_480

        const val CSV_HEADER =
            "group,layout,position,shape,width_dp,height_dp,gap_dp,overlap_dp," +
                "angle_deg,speed_dp_s,fps,offset_dp,corner_id,mode," +
                "actual_entry_speed,actual_angle,raw_visual_hit," +
                "box_hit,visual_hit,selected_hit," +
                "control_box_hit,control_visual_hit,control_selected_hit," +
                "other_selected,wrong_lock,centered,locked," +
                "err_dp,control_err_dp,raw_err_dp," +
                "final_dx_dp,final_dy_dp,control_dx_dp,control_dy_dp,raw_end_dx_dp,raw_end_dy_dp," +
                "exit,clamped,control_clamped," +
                "raw_selected_hit,raw_other_selected"

        val ALL_SPEEDS = intArrayOf(
            5, 12, 24, 45, 65, 90, 110, 130, 160, 220, 300, 440, 560, 720, 1200, 1800, 2400, 3000,
        )
        val SAMPLE_MAIN_SPEEDS = intArrayOf(45, 300, 1200)
        val EXTRA_GAP_SPEEDS = intArrayOf(90, 300, 1200)
        val SAMPLE_EXTRA_SPEEDS = intArrayOf(300)
        val PROBE_SPEEDS = intArrayOf(90, 440)
        val SAMPLE_PROBE_SPEEDS = intArrayOf(440)

        val MAIN_ANGLES = intArrayOf(0, 45, 90, 135, 180, 225, 270, 315)
        val SAMPLE_MAIN_ANGLES = intArrayOf(0, 45, 90, 135)
        val EXTRA_GAP_ANGLES = intArrayOf(0, 90)
        val MAIN_DENSE_GAPS = intArrayOf(0, 8, 32, 64)
        val AIM_AND_PASS = intArrayOf(MODE_AIM, MODE_PASS)
        val AIM_ONLY = intArrayOf(MODE_AIM)

        val CORNER_IDS = arrayOf("tl", "tr", "br", "bl")
        val CORNER_SX = intArrayOf(-1, 1, 1, -1)
        val CORNER_SY = intArrayOf(-1, -1, 1, 1)
    }

    private enum class ShapeKind(
        val id: String,
        val widthDp: Int,
        val heightDp: Int,
        val cornerRadiusDp: Double,
        val isPureRect: Boolean,
    ) {
        CIRCLE("circle", 32, 32, 16.0, false),
        ELLIPSE("ellipse", 56, 32, 0.0, false),
        ROUND_RECT("round_rect", 48, 40, 10.0, false),
        CAPSULE("capsule", 80, 32, 16.0, false),
        BAR_H("bar_h", 96, 12, 0.0, true),
        BAR_V("bar_v", 12, 96, 0.0, true),
    }

    private enum class LayoutKind(val id: String) {
        ISOLATED("isolated"),
        NESTED("nested"),
        OVERLAP_LEFT("overlap-left"),
        OVERLAP_RIGHT("overlap-right"),
        DENSE("dense"),
        EDGE("edge"),
        CORNER("corner"),
    }

    private enum class PositionKind(
        val id: String,
        val primaryAngleDeg: Int,
        val anglesDeg: IntArray,
    ) {
        CENTER("center", 0, MAIN_ANGLES),
        EDGE_TOP("edge_top", 270, intArrayOf(250, 270, 290)),
        EDGE_BOTTOM("edge_bottom", 90, intArrayOf(70, 90, 110)),
        EDGE_LEFT("edge_left", 180, intArrayOf(160, 180, 200)),
        EDGE_RIGHT("edge_right", 0, intArrayOf(340, 0, 20)),
        CORNER_TL("corner_tl", 225, intArrayOf(205, 225, 245)),
        CORNER_TR("corner_tr", 315, intArrayOf(295, 315, 335)),
        CORNER_BR("corner_br", 45, intArrayOf(25, 45, 65)),
        CORNER_BL("corner_bl", 135, intArrayOf(115, 135, 155)),
    }

    private class ScenarioDef(val layout: LayoutKind, val position: PositionKind, val gapDp: Int = -1)

    private class ScenarioContext(
        val def: ScenarioDef, val shape: ShapeKind, val primary: SnapRect, val snapshot: SnapTargetSnapshot,
        val overlapDp: Double, val lDp: Double, val tDp: Double, val rDp: Double, val bDp: Double,
        val rcxDp: Double, val rcyDp: Double, val rcxPx: Float, val rcyPx: Float,
    )

    private class GroupSpec(
        val group: String, val scenarios: Array<ScenarioDef>, val fixedAngles: IntArray?,
        val speeds: IntArray, val modes: IntArray, val expectedRows: Int,
    )

    private class RunState {
        var rawX = 0f
        var rawY = 0f
        var xC = 0f
        var yC = 0f
        var xN = 0f
        var yN = 0f
        var frame = 0
        var firstRawEntryFrame = -1
        var enteredRaw = false
        var enteredCenter = false
        var exitedCenter = false
        var centered = false
        var lockedPrimary = false
        var wrongLock = false
        var clampedC = false
        var clampedN = false
        var actualEntrySpeed = 0.0
        var actualAngle = 0.0

        fun init(sxDp: Double, syDp: Double) {
            rawX = (sxDp * DENSITY_D).toFloat()
            rawY = (syDp * DENSITY_D).toFloat()
            xC = rawX.coerceIn(0f, MAX_SCREEN_PX_F)
            yC = rawY.coerceIn(0f, MAX_SCREEN_PX_F)
            xN = xC
            yN = yC
            frame = 0
            firstRawEntryFrame = -1
            enteredRaw = false
            enteredCenter = false
            exitedCenter = false
            centered = false
            lockedPrimary = false
            wrongLock = false
            clampedC = false
            clampedN = false
            actualEntrySpeed = 0.0
            actualAngle = 0.0
        }
    }

    private class StepOutcome(
        val rawBoxHit: Boolean, val rawVisHit: Boolean,
        val boxHit: Boolean, val visHit: Boolean, val selHit: Boolean,
        val ctrlBoxHit: Boolean, val ctrlVisHit: Boolean, val ctrlSelHit: Boolean,
        val otherSel: Boolean, val err: Double, val ctrlErr: Double,
    )

    private class Agg(size: Int) {
        val total = IntArray(size)
        val centered = IntArray(size)
        val boxHit = IntArray(size)
        val ctrlBoxHit = IntArray(size)
        val visHit = IntArray(size)
        val ctrlVisHit = IntArray(size)
        val selHit = IntArray(size)
        val ctrlSelHit = IntArray(size)
        val otherSel = IntArray(size)
        val wrongLock = IntArray(size)
        val clamped = IntArray(size)
        val rawBoxOnly = IntArray(size)
        val finalBoxOnly = IntArray(size)
        val errSum = DoubleArray(size)
        val ctrlErrSum = DoubleArray(size)

        fun add(idx: Int, rs: RunState, o: StepOutcome) {
            total[idx]++
            if (rs.centered) centered[idx]++
            if (o.boxHit) boxHit[idx]++
            if (o.ctrlBoxHit) ctrlBoxHit[idx]++
            if (o.visHit) visHit[idx]++
            if (o.ctrlVisHit) ctrlVisHit[idx]++
            if (o.selHit) selHit[idx]++
            if (o.ctrlSelHit) ctrlSelHit[idx]++
            if (o.otherSel) otherSel[idx]++
            if (rs.wrongLock) wrongLock[idx]++
            if (rs.clampedC) clamped[idx]++
            if (o.rawBoxHit && !o.rawVisHit) rawBoxOnly[idx]++
            if (o.boxHit && !o.visHit) finalBoxOnly[idx]++
            errSum[idx] += o.err
            ctrlErrSum[idx] += o.ctrlErr
        }
    }

    private val auto = AssistSnapConfig.AUTOMATIC
    private val stateC = MutableSnapAssistState(predictIntent = true)
    private val stateN = MutableSnapAssistState(predictIntent = true)
    private val rs = RunState()
    private val sb = StringBuilder(352)
    private val scenarioCache = HashMap<Long, ScenarioContext>(640)

    private var curGroup = ""
    private var curCtx: ScenarioContext? = null
    private var curAngleDeg = 0
    private var curSpeedInt = 0
    private var curMode = 0
    private var curCornerIdx = -1

    private val mainScenarios = arrayOf(
        ScenarioDef(LayoutKind.ISOLATED, PositionKind.CENTER),
        ScenarioDef(LayoutKind.NESTED, PositionKind.CENTER),
        ScenarioDef(LayoutKind.OVERLAP_LEFT, PositionKind.CENTER),
        ScenarioDef(LayoutKind.OVERLAP_RIGHT, PositionKind.CENTER),
        ScenarioDef(LayoutKind.DENSE, PositionKind.CENTER, 0),
        ScenarioDef(LayoutKind.DENSE, PositionKind.CENTER, 8),
        ScenarioDef(LayoutKind.DENSE, PositionKind.CENTER, 32),
        ScenarioDef(LayoutKind.DENSE, PositionKind.CENTER, 64),
    )

    private val edgeCornerScenarios = arrayOf(
        ScenarioDef(LayoutKind.EDGE, PositionKind.EDGE_TOP),
        ScenarioDef(LayoutKind.EDGE, PositionKind.EDGE_BOTTOM),
        ScenarioDef(LayoutKind.EDGE, PositionKind.EDGE_LEFT),
        ScenarioDef(LayoutKind.EDGE, PositionKind.EDGE_RIGHT),
        ScenarioDef(LayoutKind.CORNER, PositionKind.CORNER_TL),
        ScenarioDef(LayoutKind.CORNER, PositionKind.CORNER_TR),
        ScenarioDef(LayoutKind.CORNER, PositionKind.CORNER_BR),
        ScenarioDef(LayoutKind.CORNER, PositionKind.CORNER_BL),
    )

    private val extraGaps: IntArray = (0..DENSE_MAX_GAP_DP).filter { it !in MAIN_DENSE_GAPS }.toIntArray()
    private val extraScenarios = Array(extraGaps.size) { i ->
        ScenarioDef(LayoutKind.DENSE, PositionKind.CENTER, extraGaps[i])
    }

    @Test
    fun verifyVisualShapeGeometry() {
        for (shape in ShapeKind.values()) {
            val rect = buildPrimaryRect(shape, PositionKind.CENTER)
            val cx = rect.centerX
            val cy = rect.centerY
            val hx = shape.widthDp * 0.5
            val hy = shape.heightDp * 0.5

            assertTrue("${shape.id} center", containsVisual(shape, rect, cx, cy))
            assertFalse("${shape.id} NaN", containsVisual(shape, rect, Float.NaN, cy))
            assertFalse("${shape.id} Inf", containsVisual(shape, rect, Float.POSITIVE_INFINITY, cy))

            assertTrue("${shape.id} left inner", containsVisual(shape, rect, rect.left + 0.5f, cy))
            assertTrue("${shape.id} right inner", containsVisual(shape, rect, rect.right - 0.5f, cy))
            assertTrue("${shape.id} top inner", containsVisual(shape, rect, cx, rect.top + 0.5f))
            assertTrue("${shape.id} bottom inner", containsVisual(shape, rect, cx, rect.bottom - 0.5f))

            assertFalse("${shape.id} exact right edge", containsVisual(shape, rect, rect.right.toFloat(), cy))
            assertFalse("${shape.id} exact bottom edge", containsVisual(shape, rect, cx, rect.bottom.toFloat()))
            assertFalse("${shape.id} outside left", containsVisual(shape, rect, rect.left - 0.2f, cy))
            assertFalse("${shape.id} outside top", containsVisual(shape, rect, cx, rect.top - 0.2f))

            // Probe corner points (±0.90 half-extents): box-inside, shape-outside for curved shapes.
            for (c in 0..3) {
                val px = (cx + CORNER_SX[c] * PROBE_CORNER_FACTOR * hx * DENSITY_D).toFloat()
                val py = (cy + CORNER_SY[c] * PROBE_CORNER_FACTOR * hy * DENSITY_D).toFloat()
                assertTrue("${shape.id} corner ${CORNER_IDS[c]} in box", rect.contains(px, py))
                assertEquals(
                    "${shape.id} corner ${CORNER_IDS[c]} visual",
                    shape.isPureRect,
                    containsVisual(shape, rect, px, py),
                )
            }

            // Corner probes placed at extreme screen corners must stay within 0..MAX_SCREEN_PX_F.
            for (pos in arrayOf(PositionKind.CORNER_TL, PositionKind.CORNER_BR)) {
                val cornerRect = buildPrimaryRect(shape, pos)
                for (c in 0..3) {
                    val px = (cornerRect.centerX + CORNER_SX[c] * PROBE_CORNER_FACTOR * hx * DENSITY_D).toFloat()
                    val py = (cornerRect.centerY + CORNER_SY[c] * PROBE_CORNER_FACTOR * hy * DENSITY_D).toFloat()
                    assertTrue(
                        "${shape.id} ${pos.id} ${CORNER_IDS[c]} in screen ($px,$py)",
                        px in 0f..MAX_SCREEN_PX_F && py in 0f..MAX_SCREEN_PX_F,
                    )
                }
            }

            // Aim normal offsets (±short/4) at all 8 sweep angles must lie inside both box and contour.
            val absOff = min(shape.widthDp, shape.heightDp) * 0.25
            for (angleDeg in MAIN_ANGLES) {
                val rad = angleDeg * DEG_TO_RAD
                val px = -sin(rad)
                val py = cos(rad)
                for (sign in -1..1 step 2) {
                    val ax = (cx + px * sign * absOff * DENSITY_D).toFloat()
                    val ay = (cy + py * sign * absOff * DENSITY_D).toFloat()
                    assertTrue("${shape.id} aim a=$angleDeg s=$sign box", rect.contains(ax, ay))
                    assertTrue("${shape.id} aim a=$angleDeg s=$sign visual", containsVisual(shape, rect, ax, ay))
                }
            }
        }

        // Arc inside/outside checks strictly within each curved shape's bounding box.
        assertInsideBoxVisual(ShapeKind.CIRCLE, 11.0, 11.0, true)
        assertInsideBoxVisual(ShapeKind.CIRCLE, 12.0, 12.0, false)
        assertInsideBoxVisual(ShapeKind.ELLIPSE, 19.0, 11.0, true)
        assertInsideBoxVisual(ShapeKind.ELLIPSE, 21.0, 11.0, false)
        assertInsideBoxVisual(ShapeKind.ROUND_RECT, 21.0, 17.0, true)
        assertInsideBoxVisual(ShapeKind.ROUND_RECT, 21.2, 17.2, false)
        assertInsideBoxVisual(ShapeKind.ROUND_RECT, 23.5, 0.0, true)
        assertInsideBoxVisual(ShapeKind.ROUND_RECT, 0.0, 19.5, true)
        assertInsideBoxVisual(ShapeKind.CAPSULE, 35.0, 11.0, true)
        assertInsideBoxVisual(ShapeKind.CAPSULE, 35.5, 11.5, false)
        assertInsideBoxVisual(ShapeKind.CAPSULE, 0.0, 15.5, true)

        val barH = buildPrimaryRect(ShapeKind.BAR_H, PositionKind.CENTER)
        assertTrue(containsVisual(ShapeKind.BAR_H, barH, barH.left + 0.2f, barH.top + 0.2f))
        assertTrue(containsVisual(ShapeKind.BAR_H, barH, barH.right - 0.2f, barH.bottom - 0.2f))
        assertFalse(containsVisual(ShapeKind.BAR_H, barH, barH.centerX, barH.top - 0.2f))
        val barV = buildPrimaryRect(ShapeKind.BAR_V, PositionKind.CENTER)
        assertTrue(containsVisual(ShapeKind.BAR_V, barV, barV.left + 0.2f, barV.top + 0.2f))
        assertTrue(containsVisual(ShapeKind.BAR_V, barV, barV.right - 0.2f, barV.bottom - 0.2f))
        assertFalse(containsVisual(ShapeKind.BAR_V, barV, barV.left - 0.2f, barV.centerY))
    }

    @Test
    fun benchmarkLayoutShapeSweep() {
        val coverageSample = System.getenv(COVERAGE_SAMPLE_ENV) == "true"
        val shapes = ShapeKind.values()
        val layouts = LayoutKind.values()
        val positions = PositionKind.values()
        scenarioCache.clear()

        val mainAngles = if (coverageSample) SAMPLE_MAIN_ANGLES else MAIN_ANGLES
        val mainSpeeds = if (coverageSample) SAMPLE_MAIN_SPEEDS else ALL_SPEEDS
        val extraSpeeds = if (coverageSample) SAMPLE_EXTRA_SPEEDS else EXTRA_GAP_SPEEDS
        val edgeSpeeds = if (coverageSample) SAMPLE_MAIN_SPEEDS else ALL_SPEEDS
        val probeSpeeds = if (coverageSample) SAMPLE_PROBE_SPEEDS else PROBE_SPEEDS

        val expMain = if (coverageSample) EXPECTED_MAIN_SAMPLE else EXPECTED_MAIN_FULL
        val expExtra = if (coverageSample) EXPECTED_EXTRA_SAMPLE else EXPECTED_EXTRA_FULL
        val expEdge = if (coverageSample) EXPECTED_EDGE_SAMPLE else EXPECTED_EDGE_FULL
        val expProbe = if (coverageSample) EXPECTED_PROBE_SAMPLE else EXPECTED_PROBE_FULL
        val expTotal = if (coverageSample) EXPECTED_TOTAL_SAMPLE else EXPECTED_TOTAL_FULL

        val groups = arrayOf(
            GroupSpec(GROUP_MAIN, mainScenarios, mainAngles, mainSpeeds, AIM_AND_PASS, expMain),
            GroupSpec(GROUP_DENSE_EXTRA, extraScenarios, EXTRA_GAP_ANGLES, extraSpeeds, AIM_AND_PASS, expExtra),
            GroupSpec(GROUP_EDGE_CORNER, edgeCornerScenarios, null, edgeSpeeds, AIM_ONLY, expEdge),
        )

        val gapVisited = BooleanArray(DENSE_MAX_GAP_DP + 1)
        val shapeVisited = BooleanArray(shapes.size)
        val layoutVisited = BooleanArray(layouts.size)
        val posVisited = BooleanArray(positions.size)

        val aimByLayout = Agg(layouts.size)
        val aimByShape = Agg(shapes.size)
        val passByLayout = Agg(layouts.size)
        val passByShape = Agg(shapes.size)
        val probeByShape = Agg(shapes.size)

        val groupRows = IntArray(groups.size)
        var probeRows = 0
        var totalRows = 0

        var aimCenteredCount = 0
        var aimVisualHitCount = 0
        var fastPassTotal = 0
        var fastPassCentered = 0
        var probeRawBoxOnly = 0
        var probeRawVisual = 0
        var probeFinalBoxOnly = 0
        var probeFinalVisual = 0

        val csvFile = File("build/reports/snap-sweep/layout-shape.csv")
        csvFile.parentFile?.mkdirs()

        BufferedWriter(OutputStreamWriter(FileOutputStream(csvFile), StandardCharsets.UTF_8), 64 * 1024).use { writer ->
            writer.write(CSV_HEADER)
            writer.newLine()

            // 1-3. Unified sweep for main, dense_extra, and edge_corner groups.
            for (gIdx in groups.indices) {
                val spec = groups[gIdx]
                val seen = HashSet<Long>(spec.expectedRows * 2)
                for (def in spec.scenarios) {
                    val angles = spec.fixedAngles ?: def.position.anglesDeg
                    for (shape in shapes) {
                        val ctx = getScenario(def, shape)
                        markVisited(def, shape, gapVisited, shapeVisited, layoutVisited, posVisited)
                        val absOffDp = min(shape.widthDp, shape.heightDp) * 0.25

                        for (angleDeg in angles) {
                            val rad = angleDeg * DEG_TO_RAD
                            val ux = cos(rad)
                            val uy = sin(rad)
                            val px = -uy
                            val py = ux

                            for (speedInt in spec.speeds) {
                                for (sideIdx in 0..1) {
                                    val offDp = if (sideIdx == 0) absOffDp else -absOffDp
                                    val endX = ctx.rcxDp + px * offDp
                                    val endY = ctx.rcyDp + py * offDp

                                    for (mode in spec.modes) {
                                        setCursor(spec.group, ctx, angleDeg, speedInt, mode, -1)
                                        val key = packTrajectoryKey(ctx, angleDeg, speedInt, mode, offDp, -1)
                                        recordUniqueKey(seen, key, spec.expectedRows)

                                        val outcome = runTrajectory(ctx, angleDeg, ux, uy, speedInt, mode, endX, endY, offDp, writer)
                                        if (mode == MODE_AIM) {
                                            aimByLayout.add(def.layout.ordinal, rs, outcome)
                                            aimByShape.add(shape.ordinal, rs, outcome)
                                            if (rs.centered) aimCenteredCount++
                                            if (outcome.visHit) aimVisualHitCount++
                                        } else {
                                            passByLayout.add(def.layout.ordinal, rs, outcome)
                                            passByShape.add(shape.ordinal, rs, outcome)
                                            if (speedInt >= 1200) {
                                                fastPassTotal++
                                                if (rs.centered) fastPassCentered++
                                            }
                                        }
                                        groupRows[gIdx]++
                                        totalRows++
                                    }
                                }
                            }
                        }
                    }
                }
                assertEquals("${spec.group} unique key count", spec.expectedRows, seen.size)
                assertEquals("${spec.group} row count mismatch", spec.expectedRows, groupRows[gIdx])
            }

            // 4. Contour-corner probe group reusing validated scenarios from groups 1 & 3.
            val probeSeen = HashSet<Long>(expProbe * 2)
            for (pass in 0..1) {
                val defs = if (pass == 0) mainScenarios else edgeCornerScenarios
                for (def in defs) {
                    val angleDeg = def.position.primaryAngleDeg
                    val rad = angleDeg * DEG_TO_RAD
                    val ux = cos(rad)
                    val uy = sin(rad)
                    for (shape in shapes) {
                        val ctx = getScenario(def, shape)
                        val hx = shape.widthDp * 0.5
                        val hy = shape.heightDp * 0.5
                        for (c in 0..3) {
                            val endX = ctx.rcxDp + CORNER_SX[c] * PROBE_CORNER_FACTOR * hx
                            val endY = ctx.rcyDp + CORNER_SY[c] * PROBE_CORNER_FACTOR * hy
                            for (speedInt in probeSpeeds) {
                                setCursor(GROUP_PROBE, ctx, angleDeg, speedInt, MODE_PROBE, c)
                                val key = packTrajectoryKey(ctx, angleDeg, speedInt, MODE_PROBE, 0.0, c)
                                recordUniqueKey(probeSeen, key, expProbe)

                                val outcome = runTrajectory(ctx, angleDeg, ux, uy, speedInt, MODE_PROBE, endX, endY, 0.0, writer)
                                probeByShape.add(shape.ordinal, rs, outcome)
                                if (outcome.rawBoxHit && !outcome.rawVisHit) probeRawBoxOnly++
                                if (outcome.rawVisHit) probeRawVisual++
                                if (outcome.boxHit && !outcome.visHit) probeFinalBoxOnly++
                                if (outcome.visHit) probeFinalVisual++
                                probeRows++
                                totalRows++
                            }
                        }
                    }
                }
            }
            assertEquals("probe unique key count", expProbe, probeSeen.size)
            assertEquals("Probe row count mismatch", expProbe, probeRows)
        }

        assertEquals("Total row count mismatch", expTotal, totalRows)
        assertAllTrue("gapVisited(0..64)", gapVisited)
        assertAllTrue("shapeVisited", shapeVisited)
        assertAllTrue("layoutVisited", layoutVisited)
        assertAllTrue("posVisited", posVisited)

        printSummary(
            csvFile, groupRows[0], groupRows[1], groupRows[2], probeRows, totalRows,
            aimByLayout, aimByShape, passByLayout, passByShape, probeByShape, fastPassTotal, fastPassCentered,
        )

        assertTrue("Expected active centering on aim trajectories", aimCenteredCount > 0)
        assertTrue("Expected visual contour hits on aim trajectories", aimVisualHitCount > 0)
        assertTrue("Expected distinguishable raw box-only and visual probe endpoints", probeRawBoxOnly > 0 && probeRawVisual > 0)
        assertTrue("Expected distinguishable final box-only and visual probe endpoints", probeFinalBoxOnly > 0 && probeFinalVisual > 0)
        assertTrue("Expected fast pass rows (>=1200 dp/s)", fastPassTotal > 0)
        assertEquals("Fast steady pass (>=1200 dp/s) must not trigger active centering", 0, fastPassCentered)
    }

    /** Caller must invoke [setCursor] immediately beforehand for matching CSV labels and failure tags. */
    private fun runTrajectory(
        ctx: ScenarioContext, angleDeg: Int, ux: Double, uy: Double, speedInt: Int,
        mode: Int, endX: Double, endY: Double, offDp: Double, writer: BufferedWriter,
    ): StepOutcome {
        val isAimCurve = mode != MODE_PASS
        val v = speedInt.toDouble()
        val fps = if (speedInt <= 12) 60 else 120
        val dt = 1.0 / fps
        val dtF = dt.toFloat()
        val s = v * dt
        val invScale = 1f / (DENSITY * dtF)

        val distL = rayDist(endX, endY, -ux, -uy, ctx.lDp, ctx.tDp, ctx.rDp, ctx.bDp)
        val distM = rayDist(endX, endY, ux, uy, ctx.lDp, ctx.tDp, ctx.rDp, ctx.bDp)
        val entryX = endX - ux * distL
        val entryY = endY - uy * distL
        val into = min(0.25 * s, 0.1 * distL)
        val qCrossStart = into - s

        stateC.reset()
        stateN.reset()
        stateC.beginTouch()
        stateN.beginTouch()

        val nPre: Int
        if (isAimCurve) {
            nPre = (PRE_DUR_SEC * fps).roundToInt().coerceAtLeast(1)
            val tPre = nPre * dt
            val maxStart = 2.0 * MAX_PRE_DIST_DP / tPre - v
            val vStart = max(v, min(min(3.0 * v, MAX_PRE_SPEED_DP), maxStart))
            val aPre = (vStart - v) / tPre
            val q0 = qCrossStart - (v * tPre + 0.5 * aPre * tPre * tPre)
            rs.init(entryX + ux * q0, entryY + uy * q0)
            assertInScreenRaw(rs.rawX, rs.rawY)

            for (k in nPre - 1 downTo 0) {
                val tau = k * dt
                val q = qCrossStart - (v * tau + 0.5 * aPre * tau * tau)
                stepPair(ctx.snapshot, ctx.primary, entryX + ux * q, entryY + uy * q, dt, dtF, invScale)
            }
            stepPair(ctx.snapshot, ctx.primary, entryX + ux * into, entryY + uy * into, dt, dtF, invScale)
            val rem = distL - into
            val nPost = ceil(2.0 * rem / s).toInt().coerceAtLeast(1)
            for (j in 1..nPost) {
                val u = j.toDouble() / nPost
                val q = into + rem * (1.0 - (1.0 - u) * (1.0 - u))
                stepPair(ctx.snapshot, ctx.primary, entryX + ux * q, entryY + uy * q, dt, dtF, invScale)
            }
        } else {
            val minPre = if (fps == 60) 6 else 12
            nPre = max(minPre, ceil((0.15 * v).coerceIn(6.0, 60.0) / s).toInt())
            val q0 = qCrossStart - nPre * s
            rs.init(entryX + ux * q0, entryY + uy * q0)
            assertInScreenRaw(rs.rawX, rs.rawY)

            for (k in nPre - 1 downTo 0) {
                val q = qCrossStart - k * s
                stepPair(ctx.snapshot, ctx.primary, entryX + ux * q, entryY + uy * q, dt, dtF, invScale)
            }
            stepPair(ctx.snapshot, ctx.primary, entryX + ux * into, entryY + uy * into, dt, dtF, invScale)
            val nPost = ceil((distL + distM + PASS_EXIT_DP - into) / s).toInt().coerceAtLeast(1)
            for (j in 1..nPost) {
                val q = into + j * s
                stepPair(ctx.snapshot, ctx.primary, entryX + ux * q, entryY + uy * q, dt, dtF, invScale)
            }
        }

        val endMs = BASE_MS + (rs.frame * dt * 1000.0).toLong()
        stateC.endTouch(elapsedMs = endMs, canRecordHabit = false)
        stateN.endTouch(elapsedMs = endMs, canRecordHabit = false)

        if (!rs.xC.isFinite() || !rs.yC.isFinite() || !rs.xN.isFinite() || !rs.yN.isFinite()) {
            throw AssertionError("Non-finite final ${curTag()}")
        }
        if (rs.xC !in 0f..MAX_SCREEN_PX_F || rs.yC !in 0f..MAX_SCREEN_PX_F ||
            rs.xN !in 0f..MAX_SCREEN_PX_F || rs.yN !in 0f..MAX_SCREEN_PX_F
        ) throw AssertionError("Assisted out of screen ${curTag()}")
        if (!rs.enteredRaw) throw AssertionError("Raw never entered primary ${curTag()}")
        if (rs.firstRawEntryFrame != nPre + 1) {
            throw AssertionError("First entry frame ${curTag()} got=${rs.firstRawEntryFrame} exp=${nPre + 1}")
        }
        if (abs(rs.actualEntrySpeed - v) > max(0.02, 0.005 * v)) {
            throw AssertionError("Entry speed ${curTag()} got=${rs.actualEntrySpeed} exp=$v")
        }
        if (angleDiffDeg(rs.actualAngle, angleDeg.toDouble()) > 0.25) {
            throw AssertionError("Angle ${curTag()} got=${rs.actualAngle} exp=$angleDeg")
        }

        val finalDxDp = (rs.xC - ctx.rcxPx) / DENSITY_D
        val finalDyDp = (rs.yC - ctx.rcyPx) / DENSITY_D
        val ctrlDxDp = (rs.xN - ctx.rcxPx) / DENSITY_D
        val ctrlDyDp = (rs.yN - ctx.rcyPx) / DENSITY_D
        val rawEndDxDp = (rs.rawX - ctx.rcxPx) / DENSITY_D
        val rawEndDyDp = (rs.rawY - ctx.rcyPx) / DENSITY_D

        val err = hypot(finalDxDp, finalDyDp)
        val ctrlErr = hypot(ctrlDxDp, ctrlDyDp)
        val rawErr = hypot(rawEndDxDp, rawEndDyDp)
        if (!err.isFinite() || !ctrlErr.isFinite() || !rawErr.isFinite()) throw AssertionError("Non-finite err ${curTag()}")

        val rawBoxHit = ctx.primary.contains(rs.rawX, rs.rawY)
        val rawVisHit = containsVisual(ctx.shape, ctx.primary, rs.rawX, rs.rawY)
        if (rawVisHit && !rawBoxHit) throw AssertionError("Raw visual hit outside box ${curTag()}")

        when (mode) {
            MODE_AIM -> {
                val absOffDp = abs(offDp)
                if (!rawBoxHit) throw AssertionError("Aim raw end outside box ${curTag()}")
                if (!rawVisHit) throw AssertionError("Aim raw end outside visual contour ${curTag()}")
                if (abs(rawErr - absOffDp) > 0.05) throw AssertionError("Aim raw end err ${curTag()} got=$rawErr exp=$absOffDp")
            }
            MODE_PROBE -> {
                val expDx = CORNER_SX[curCornerIdx] * PROBE_CORNER_FACTOR * ctx.shape.widthDp * 0.5
                val expDy = CORNER_SY[curCornerIdx] * PROBE_CORNER_FACTOR * ctx.shape.heightDp * 0.5
                if (!rawBoxHit) throw AssertionError("Probe raw end outside box ${curTag()}")
                if (rawVisHit != ctx.shape.isPureRect) {
                    throw AssertionError("Probe raw visual expectation ${curTag()} got=$rawVisHit exp=${ctx.shape.isPureRect}")
                }
                if (abs(rawEndDxDp - expDx) > 0.05 || abs(rawEndDyDp - expDy) > 0.05) {
                    throw AssertionError("Probe raw end offset ${curTag()} got=($rawEndDxDp,$rawEndDyDp) exp=($expDx,$expDy)")
                }
            }
            else -> {
                if (rawBoxHit) throw AssertionError("Pass raw end inside primary ${curTag()}")
                if (rawVisHit) throw AssertionError("Pass raw end visually inside primary ${curTag()}")
                val pastFar = (rs.rawX / DENSITY_D - entryX) * ux + (rs.rawY / DENSITY_D - entryY) * uy - (distL + distM)
                if (pastFar < PASS_EXIT_DP - 0.05) throw AssertionError("Pass exit margin ${curTag()} got=$pastFar")
            }
        }

        val boxHit = ctx.primary.contains(rs.xC, rs.yC)
        val visHit = containsVisual(ctx.shape, ctx.primary, rs.xC, rs.yC)
        if (visHit && !boxHit) throw AssertionError("Visual hit outside box ${curTag()}")

        val ctrlBoxHit = ctx.primary.contains(rs.xN, rs.yN)
        val ctrlVisHit = containsVisual(ctx.shape, ctx.primary, rs.xN, rs.yN)
        if (ctrlVisHit && !ctrlBoxHit) throw AssertionError("Control visual hit outside box ${curTag()}")

        // Bind nullable cross-module aim.target to local vals before comparing rect.
        val aimCTarget = resolveSnapAim(rs.xC, rs.yC, DENSITY, ctx.snapshot, allowEdgeCapture = false).target
        val aimNTarget = resolveSnapAim(rs.xN, rs.yN, DENSITY, ctx.snapshot, allowEdgeCapture = false).target
        val aimRawTarget = resolveSnapAim(rs.rawX, rs.rawY, DENSITY, ctx.snapshot, allowEdgeCapture = false).target
        val selHit = aimCTarget?.rect == ctx.primary
        val ctrlSelHit = aimNTarget?.rect == ctx.primary
        val otherSel = aimCTarget != null && aimCTarget.rect != ctx.primary
        val rawSelHit = aimRawTarget?.rect == ctx.primary
        val rawOtherSel = aimRawTarget != null && aimRawTarget.rect != ctx.primary
        val modeLabel = if (mode == MODE_AIM) "aim" else if (mode == MODE_PASS) "pass" else "probe"

        sb.setLength(0)
        sb.append(curGroup).append(',').append(ctx.def.layout.id).append(',').append(ctx.def.position.id).append(',')
            .append(ctx.shape.id).append(',').append(ctx.shape.widthDp).append(',').append(ctx.shape.heightDp).append(',')
            .append(ctx.def.gapDp).append(',')
        appendFixed(sb, ctx.overlapDp, 2).append(',').append(angleDeg).append(',').append(speedInt).append(',').append(fps).append(',')
        appendFixed(sb, offDp, 2).append(',').append(cornerIdOf(curCornerIdx)).append(',').append(modeLabel).append(',')
        appendFixed(sb, rs.actualEntrySpeed, 3).append(',')
        appendFixed(sb, rs.actualAngle, 3).append(',')
        sb.append(bit(rawVisHit)).append(',')
            .append(bit(boxHit)).append(',').append(bit(visHit)).append(',').append(bit(selHit)).append(',')
            .append(bit(ctrlBoxHit)).append(',').append(bit(ctrlVisHit)).append(',').append(bit(ctrlSelHit)).append(',')
            .append(bit(otherSel)).append(',').append(bit(rs.wrongLock)).append(',')
            .append(bit(rs.centered)).append(',').append(bit(rs.lockedPrimary)).append(',')
        appendFixed(sb, err, 4).append(',')
        appendFixed(sb, ctrlErr, 4).append(',')
        appendFixed(sb, rawErr, 4).append(',')
        appendFixed(sb, finalDxDp, 4).append(',')
        appendFixed(sb, finalDyDp, 4).append(',')
        appendFixed(sb, ctrlDxDp, 4).append(',')
        appendFixed(sb, ctrlDyDp, 4).append(',')
        appendFixed(sb, rawEndDxDp, 4).append(',')
        appendFixed(sb, rawEndDyDp, 4).append(',')
        sb.append(bit(rs.exitedCenter)).append(',')
            .append(bit(rs.clampedC)).append(',').append(bit(rs.clampedN)).append(',')
            .append(bit(rawSelHit)).append(',').append(bit(rawOtherSel))
        writer.append(sb)
        writer.newLine()

        return StepOutcome(rawBoxHit, rawVisHit, boxHit, visHit, selHit, ctrlBoxHit, ctrlVisHit, ctrlSelHit, otherSel, err, ctrlErr)
    }

    private fun stepPair(
        snap: SnapTargetSnapshot, primary: SnapRect, nextXDp: Double, nextYDp: Double,
        dt: Double, dtF: Float, invScale: Float,
    ) {
        rs.frame++
        val nextRawX = (nextXDp * DENSITY_D).toFloat()
        val nextRawY = (nextYDp * DENSITY_D).toFloat()
        assertInScreenRaw(nextRawX, nextRawY)
        val rdx = nextRawX - rs.rawX
        val rdy = nextRawY - rs.rawY
        val speedDp = hypot(rdx, rdy) * invScale
        val vxDp = rdx * invScale
        val vyDp = rdy * invScale
        val ms = BASE_MS + (rs.frame * dt * 1000.0).toLong()

        val (adxC, adyC) = stateC.adjustStep(
            x = rs.xC, y = rs.yC, dx = rdx, dy = rdy,
            cursorSpeedDpPerSec = speedDp, ballisticsMultiplier = 1f,
            dtSec = dtF, density = DENSITY, snapshot = snap, dragging = false, config = auto,
            sensitivity = SNAP_BASELINE_SENSITIVITY, vxDpPerSec = vxDp, vyDpPerSec = vyDp,
            allowCenter = true, elapsedMs = ms,
        )
        val (adxN, adyN) = stateN.adjustStep(
            x = rs.xN, y = rs.yN, dx = rdx, dy = rdy,
            cursorSpeedDpPerSec = speedDp, ballisticsMultiplier = 1f,
            dtSec = dtF, density = DENSITY, snapshot = snap, dragging = false, config = auto,
            sensitivity = SNAP_BASELINE_SENSITIVITY, vxDpPerSec = vxDp, vyDpPerSec = vyDp,
            allowCenter = false, elapsedMs = ms,
        )
        if (!adxC.isFinite() || !adyC.isFinite() || !adxN.isFinite() || !adyN.isFinite()) {
            throw AssertionError("Non-finite step ${curTag()} frame=${rs.frame}")
        }

        val wasIn = primary.contains(rs.rawX, rs.rawY)
        rs.rawX = nextRawX
        rs.rawY = nextRawY
        if (!rs.enteredRaw && !wasIn && primary.contains(rs.rawX, rs.rawY)) {
            rs.enteredRaw = true
            rs.firstRawEntryFrame = rs.frame
            rs.actualEntrySpeed = speedDp.toDouble()
            rs.actualAngle = normalizeDeg(atan2(rdy.toDouble(), rdx.toDouble()) * RAD_TO_DEG)
        }
        val stepDeltaDp = hypot(adxC - adxN, adyC - adyN) / DENSITY
        if (!rs.centered && stepDeltaDp > CENTER_THRESH_DP) {
            rs.centered = true
        }

        val nextXC = rs.xC + adxC
        val nextYC = rs.yC + adyC
        val clampedXC = nextXC.coerceIn(0f, MAX_SCREEN_PX_F)
        val clampedYC = nextYC.coerceIn(0f, MAX_SCREEN_PX_F)
        if (clampedXC != nextXC || clampedYC != nextYC) rs.clampedC = true
        rs.xC = clampedXC
        rs.yC = clampedYC

        val nextXN = rs.xN + adxN
        val nextYN = rs.yN + adyN
        val clampedXN = nextXN.coerceIn(0f, MAX_SCREEN_PX_F)
        val clampedYN = nextYN.coerceIn(0f, MAX_SCREEN_PX_F)
        if (clampedXN != nextXN || clampedYN != nextYN) rs.clampedN = true
        rs.xN = clampedXN
        rs.yN = clampedYN

        if (primary.contains(rs.xC, rs.yC)) rs.enteredCenter = true else if (rs.enteredCenter) rs.exitedCenter = true
        val locked = stateC.lockedTarget
        if (locked != null) {
            if (locked.rect == primary) rs.lockedPrimary = true else rs.wrongLock = true
        }
    }

    private fun getScenario(def: ScenarioDef, shape: ShapeKind): ScenarioContext {
        val key = (def.layout.ordinal.toLong() shl 24) or
            (def.position.ordinal.toLong() shl 16) or
            ((def.gapDp + 1).toLong() shl 8) or
            shape.ordinal.toLong()
        return scenarioCache.getOrPut(key) { buildAndValidateScenario(def, shape) }
    }

    private fun buildPrimaryRect(shape: ShapeKind, pos: PositionKind): SnapRect {
        val wPx = shape.widthDp * DENSITY_I
        val hPx = shape.heightDp * DENSITY_I
        val cxPx = (CENTER_DP * DENSITY_D).toInt()
        val cyPx = (CENTER_DP * DENSITY_D).toInt()
        val left = when (pos) {
            PositionKind.EDGE_LEFT, PositionKind.CORNER_TL, PositionKind.CORNER_BL -> 0
            PositionKind.EDGE_RIGHT, PositionKind.CORNER_TR, PositionKind.CORNER_BR -> SCREEN_PX - wPx
            else -> cxPx - wPx / 2
        }
        val top = when (pos) {
            PositionKind.EDGE_TOP, PositionKind.CORNER_TL, PositionKind.CORNER_TR -> 0
            PositionKind.EDGE_BOTTOM, PositionKind.CORNER_BL, PositionKind.CORNER_BR -> SCREEN_PX - hPx
            else -> cyPx - hPx / 2
        }
        return SnapRect(left, top, left + wPx, top + hPx)
    }

    private fun buildAndValidateScenario(def: ScenarioDef, shape: ShapeKind): ScenarioContext {
        val primary = buildPrimaryRect(shape, def.position)
        val wPx = primary.width
        val hPx = primary.height
        val raw = ArrayList<SnapRect>(9)
        var overlapDp = 0.0
        var expectedCount = 1

        when (def.layout) {
            LayoutKind.ISOLATED, LayoutKind.EDGE, LayoutKind.CORNER -> raw.add(primary)
            LayoutKind.NESTED -> {
                val padPx = NESTED_PAD_DP * DENSITY_I
                raw.add(SnapRect(primary.left - padPx, primary.top - padPx, primary.right + padPx, primary.bottom + padPx))
                raw.add(primary)
                expectedCount = 2
            }
            LayoutKind.OVERLAP_LEFT, LayoutKind.OVERLAP_RIGHT -> {
                val shiftPx = ((shape.widthDp * 2.0 / 3.0) * DENSITY_D).roundToInt()
                val neighbor = if (def.layout == LayoutKind.OVERLAP_LEFT) {
                    SnapRect(primary.left - shiftPx, primary.top, primary.right - shiftPx, primary.bottom)
                } else {
                    SnapRect(primary.left + shiftPx, primary.top, primary.right + shiftPx, primary.bottom)
                }
                val overlapPx = min(primary.right, neighbor.right) - max(primary.left, neighbor.left)
                assertTrue("Overlap width must be positive", overlapPx > 0)
                assertTrue("Overlap must intersect", primary.overlapArea(neighbor) > 0L)
                assertFalse("Primary must not contain neighbor", primary.containsRect(neighbor))
                assertFalse("Neighbor must not contain primary", neighbor.containsRect(primary))
                if (def.layout == LayoutKind.OVERLAP_LEFT) {
                    assertTrue("Left overlap order", neighbor.left < primary.left)
                } else {
                    assertTrue("Right overlap order", primary.left < neighbor.left)
                }
                overlapDp = overlapPx / DENSITY_D
                raw.add(primary)
                raw.add(neighbor)
                expectedCount = 2
            }
            LayoutKind.DENSE -> {
                assertTrue("Dense gap out of range: ${def.gapDp}", def.gapDp in 0..DENSE_MAX_GAP_DP)
                val gapPx = def.gapDp * DENSITY_I
                val strideX = wPx + gapPx
                val strideY = hPx + gapPx
                for (row in -1..1) {
                    for (col in -1..1) {
                        val l = primary.left + col * strideX
                        val t = primary.top + row * strideY
                        raw.add(SnapRect(l, t, l + wPx, t + hPx))
                    }
                }
                expectedCount = 9
            }
        }

        val tag = "${def.layout.id}/${def.position.id}/g=${def.gapDp}/${shape.id}"
        for (r in raw) {
            assertTrue("Raw rect out of screen $tag: $r", r.left >= 0 && r.top >= 0 && r.right <= SCREEN_PX && r.bottom <= SCREEN_PX)
        }
        val snap = buildSnapTargetSnapshot(raw, DENSITY, SCREEN_PX, SCREEN_PX)
        assertEquals("Unexpected smallTargets count $tag", expectedCount, snap.smallTargets.size)
        assertEquals("Unexpected intentTargets count $tag", expectedCount, snap.intentTargets.size)
        assertEquals("Unexpected intentRects count $tag", expectedCount, snap.intentRects.count)

        val primaryTarget = snap.smallTargets.firstOrNull { it.rect == primary }
        assertNotNull("Primary target missing $tag", primaryTarget)
        assertTrue("Primary not predictable $tag", primaryTarget!!.intentIndex >= 0)

        when (def.layout) {
            LayoutKind.NESTED -> {
                val parentTarget = snap.smallTargets.firstOrNull { it.rect != primary }
                assertNotNull("Nested parent missing $tag", parentTarget)
                assertTrue("Nested parent not predictable $tag", parentTarget!!.intentIndex >= 0)
                assertTrue("Nested parent must contain primary $tag", parentTarget.rect.containsRect(primary))
                assertEquals("Nested parent width $tag", primary.width + NESTED_PAD_DP * 2 * DENSITY_I, parentTarget.rect.width)
                assertEquals("Nested parent height $tag", primary.height + NESTED_PAD_DP * 2 * DENSITY_I, parentTarget.rect.height)
                assertTrue("Nested parent must record smaller child $tag", snap.intentRects.hasSmallerChild[parentTarget.intentIndex])
            }
            LayoutKind.OVERLAP_LEFT, LayoutKind.OVERLAP_RIGHT -> {
                val neighborTarget = snap.smallTargets.firstOrNull { it.rect != primary }
                assertNotNull("Overlap neighbor missing $tag", neighborTarget)
                assertTrue("Overlap neighbor not predictable $tag", neighborTarget!!.intentIndex >= 0)
                assertEquals("Overlap neighbor width $tag", wPx, neighborTarget.rect.width)
                assertEquals("Overlap neighbor height $tag", hPx, neighborTarget.rect.height)
                assertTrue("Overlap preserved $tag", primary.overlapArea(neighborTarget.rect) > 0L)
            }
            LayoutKind.DENSE -> {
                val gapPx = def.gapDp * DENSITY_I
                for (i in raw.indices) {
                    for (j in i + 1 until raw.size) {
                        assertEquals("Dense cells must not overlap $tag", 0L, raw[i].overlapArea(raw[j]))
                    }
                }
                val leftCell = SnapRect(primary.left - wPx - gapPx, primary.top, primary.left - gapPx, primary.bottom)
                val rightCell = SnapRect(primary.right + gapPx, primary.top, primary.right + wPx + gapPx, primary.bottom)
                val topCell = SnapRect(primary.left, primary.top - hPx - gapPx, primary.right, primary.top - gapPx)
                val bottomCell = SnapRect(primary.left, primary.bottom + gapPx, primary.right, primary.bottom + hPx + gapPx)
                assertEquals("Dense left gap $tag", gapPx, primary.left - leftCell.right)
                assertEquals("Dense right gap $tag", gapPx, rightCell.left - primary.right)
                assertEquals("Dense top gap $tag", gapPx, primary.top - topCell.bottom)
                assertEquals("Dense bottom gap $tag", gapPx, bottomCell.top - primary.bottom)
                assertTrue("Dense left cell kept $tag", snap.smallTargets.any { it.rect == leftCell })
                assertTrue("Dense right cell kept $tag", snap.smallTargets.any { it.rect == rightCell })
                assertTrue("Dense top cell kept $tag", snap.smallTargets.any { it.rect == topCell })
                assertTrue("Dense bottom cell kept $tag", snap.smallTargets.any { it.rect == bottomCell })
            }
            LayoutKind.EDGE -> when (def.position) {
                PositionKind.EDGE_TOP -> {
                    assertEquals("Top edge $tag", 0, primary.top)
                    assertEquals("Top centerX $tag", (CENTER_DP * DENSITY_D).toFloat(), primary.centerX, 0.5f)
                }
                PositionKind.EDGE_BOTTOM -> {
                    assertEquals("Bottom edge $tag", SCREEN_PX, primary.bottom)
                    assertEquals("Bottom centerX $tag", (CENTER_DP * DENSITY_D).toFloat(), primary.centerX, 0.5f)
                }
                PositionKind.EDGE_LEFT -> {
                    assertEquals("Left edge $tag", 0, primary.left)
                    assertEquals("Left centerY $tag", (CENTER_DP * DENSITY_D).toFloat(), primary.centerY, 0.5f)
                }
                PositionKind.EDGE_RIGHT -> {
                    assertEquals("Right edge $tag", SCREEN_PX, primary.right)
                    assertEquals("Right centerY $tag", (CENTER_DP * DENSITY_D).toFloat(), primary.centerY, 0.5f)
                }
                else -> error("Unexpected edge position: ${def.position}")
            }
            LayoutKind.CORNER -> when (def.position) {
                PositionKind.CORNER_TL -> assertTrue("Corner TL $tag", primary.left == 0 && primary.top == 0)
                PositionKind.CORNER_TR -> assertTrue("Corner TR $tag", primary.right == SCREEN_PX && primary.top == 0)
                PositionKind.CORNER_BR -> assertTrue("Corner BR $tag", primary.right == SCREEN_PX && primary.bottom == SCREEN_PX)
                PositionKind.CORNER_BL -> assertTrue("Corner BL $tag", primary.left == 0 && primary.bottom == SCREEN_PX)
                else -> error("Unexpected corner position: ${def.position}")
            }
            LayoutKind.ISOLATED -> Unit
        }

        val lDp = primary.left / DENSITY_D
        val tDp = primary.top / DENSITY_D
        val rDp = primary.right / DENSITY_D
        val bDp = primary.bottom / DENSITY_D
        return ScenarioContext(
            def = def, shape = shape, primary = primary, snapshot = snap, overlapDp = overlapDp,
            lDp = lDp, tDp = tDp, rDp = rDp, bDp = bDp,
            rcxDp = (lDp + rDp) * 0.5, rcyDp = (tDp + bDp) * 0.5,
            rcxPx = primary.centerX, rcyPx = primary.centerY,
        )
    }

    private fun containsVisual(shape: ShapeKind, rect: SnapRect, xPx: Float, yPx: Float): Boolean {
        if (!xPx.isFinite() || !yPx.isFinite() || !rect.contains(xPx, yPx)) return false
        if (shape.isPureRect) return true
        val dx = (xPx - rect.centerX) / DENSITY_D
        val dy = (yPx - rect.centerY) / DENSITY_D
        val hx = shape.widthDp * 0.5
        val hy = shape.heightDp * 0.5
        return when (shape) {
            ShapeKind.CIRCLE, ShapeKind.ELLIPSE -> {
                val nx = dx / hx
                val ny = dy / hy
                nx * nx + ny * ny <= 1.0
            }
            ShapeKind.ROUND_RECT, ShapeKind.CAPSULE -> {
                val r = shape.cornerRadiusDp
                val qx = max(0.0, abs(dx) - (hx - r))
                val qy = max(0.0, abs(dy) - (hy - r))
                qx * qx + qy * qy <= r * r
            }
            ShapeKind.BAR_H, ShapeKind.BAR_V -> true
        }
    }

    private fun assertInsideBoxVisual(shape: ShapeKind, relXDp: Double, relYDp: Double, expected: Boolean) {
        val rect = buildPrimaryRect(shape, PositionKind.CENTER)
        val xPx = (rect.centerX + relXDp * DENSITY_D).toFloat()
        val yPx = (rect.centerY + relYDp * DENSITY_D).toFloat()
        assertTrue("${shape.id} ($relXDp,$relYDp) must be inside box", rect.contains(xPx, yPx))
        assertEquals("${shape.id} ($relXDp,$relYDp) visual", expected, containsVisual(shape, rect, xPx, yPx))
    }

    private fun assertInScreenRaw(xPx: Float, yPx: Float) {
        if (!xPx.isFinite() || !yPx.isFinite()) {
            throw AssertionError("Non-finite raw ${curTag()} x=$xPx y=$yPx")
        }
        if (xPx < 0f || xPx > MAX_SCREEN_PX_F || yPx < 0f || yPx > MAX_SCREEN_PX_F) {
            throw AssertionError("Raw out of screen ${curTag()} x=$xPx y=$yPx max=$MAX_SCREEN_PX_F")
        }
    }

    private fun setCursor(group: String, ctx: ScenarioContext, angleDeg: Int, speedInt: Int, mode: Int, cornerIdx: Int) {
        curGroup = group
        curCtx = ctx
        curAngleDeg = angleDeg
        curSpeedInt = speedInt
        curMode = mode
        curCornerIdx = cornerIdx
    }

    private fun cornerIdOf(cornerIdx: Int): String = if (cornerIdx >= 0) CORNER_IDS[cornerIdx] else "na"

    private fun curTag(): String {
        val ctx = curCtx ?: return "$curGroup/none"
        return "$curGroup/${ctx.def.layout.id}/${ctx.def.position.id}/g=${ctx.def.gapDp}/${ctx.shape.id} " +
            "a=$curAngleDeg v=$curSpeedInt m=$curMode c=${cornerIdOf(curCornerIdx)}"
    }

    private fun packTrajectoryKey(
        ctx: ScenarioContext, angleDeg: Int, speedInt: Int, mode: Int, offDp: Double, cornerIdx: Int,
    ): Long {
        val layoutOrd = ctx.def.layout.ordinal
        val posOrd = ctx.def.position.ordinal
        val gapKey = ctx.def.gapDp + 1
        val shapeOrd = ctx.shape.ordinal
        val slot = if (mode == MODE_PROBE) {
            if (cornerIdx !in 0..3) throw AssertionError("Invalid cornerIdx=$cornerIdx ${curTag()}")
            3 + cornerIdx
        } else {
            if (offDp > 0.0) 1 else if (offDp < 0.0) 2 else 0
        }
        if (layoutOrd !in 0..7 || posOrd !in 0..15 || gapKey !in 0..127 || shapeOrd !in 0..7 ||
            angleDeg !in 0..511 || speedInt !in 0..4095 || mode !in 0..3 || slot !in 0..7
        ) throw AssertionError("Key field out of bounds ${curTag()}")
        return (layoutOrd.toLong() shl 40) or (posOrd.toLong() shl 36) or (gapKey.toLong() shl 29) or
            (shapeOrd.toLong() shl 26) or (angleDeg.toLong() shl 17) or (speedInt.toLong() shl 5) or
            (mode.toLong() shl 3) or slot.toLong()
    }

    private fun recordUniqueKey(seen: HashSet<Long>, key: Long, bound: Int) {
        if (seen.contains(key)) throw AssertionError("Duplicate trajectory key ${curTag()}")
        if (seen.size >= bound) throw AssertionError("Trajectory key set exceeded $bound at ${curTag()}")
        seen.add(key)
    }

    private fun markVisited(
        def: ScenarioDef,
        shape: ShapeKind,
        gapVisited: BooleanArray,
        shapeVisited: BooleanArray,
        layoutVisited: BooleanArray,
        posVisited: BooleanArray,
    ) {
        shapeVisited[shape.ordinal] = true
        layoutVisited[def.layout.ordinal] = true
        posVisited[def.position.ordinal] = true
        if (def.layout == LayoutKind.DENSE) gapVisited[def.gapDp] = true
    }

    private fun assertAllTrue(name: String, arr: BooleanArray) {
        for (i in arr.indices) {
            if (!arr[i]) throw AssertionError("Missing $name slot $i")
        }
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

    private fun bit(value: Boolean): Char = if (value) '1' else '0'

    private fun appendFixed(sb: StringBuilder, value: Double, decimals: Int): StringBuilder {
        var scale = 1L
        repeat(decimals) { scale *= 10L }
        val scaled = (value * scale).roundToLong()
        val absScaled = if (scaled < 0L) {
            sb.append('-')
            -scaled
        } else {
            scaled
        }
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

    private fun appendAggLine(out: StringBuilder, label: String, agg: Agg, idx: Int, isProbe: Boolean) {
        val n = agg.total[idx]
        if (n == 0) return
        out.append("  ").append(label).append(" n=").append(n)
        if (isProbe) {
            out.append(" rawBoxOnly=").append(agg.rawBoxOnly[idx])
                .append(" box=").append(agg.boxHit[idx])
                .append(" vis=").append(agg.visHit[idx])
                .append(" boxOnly=").append(agg.finalBoxOnly[idx])
                .append(" sel=").append(agg.selHit[idx])
                .append(" oth=").append(agg.otherSel[idx])
                .append(" wlk=").append(agg.wrongLock[idx])
        } else {
            out.append(" ctr=").append(agg.centered[idx])
                .append(" box=").append(agg.boxHit[idx]).append('/').append(agg.ctrlBoxHit[idx])
                .append(" vis=").append(agg.visHit[idx]).append('/').append(agg.ctrlVisHit[idx])
                .append(" sel=").append(agg.selHit[idx]).append('/').append(agg.ctrlSelHit[idx])
                .append(" oth=").append(agg.otherSel[idx])
                .append(" wlk=").append(agg.wrongLock[idx])
                .append(" clp=").append(agg.clamped[idx])
            appendFixed(out.append(" err="), agg.errSum[idx] / n, 2)
            appendFixed(out.append(" ctrl="), agg.ctrlErrSum[idx] / n, 2)
        }
        out.append('\n')
    }

    private fun printSummary(
        csvFile: File, mainRows: Int, extraRows: Int, edgeRows: Int, probeRows: Int, totalRows: Int,
        aimByLayout: Agg, aimByShape: Agg, passByLayout: Agg, passByShape: Agg, probeByShape: Agg,
        fastPassTotal: Int, fastPassCentered: Int,
    ) {
        val out = StringBuilder(4096)
        out.append("[SNAP-LAYOUT-SHAPE] rows=").append(totalRows)
            .append(" (main=").append(mainRows)
            .append(", extra=").append(extraRows)
            .append(", edge=").append(edgeRows)
            .append(", probe=").append(probeRows)
            .append(") fastPassCtr=").append(fastPassCentered).append('/').append(fastPassTotal)
            .append(" csv=").append(csvFile.path).append('\n')
        for (layout in LayoutKind.values()) appendAggLine(out, "aim layout=${layout.id}", aimByLayout, layout.ordinal, false)
        for (shape in ShapeKind.values()) appendAggLine(out, "aim shape=${shape.id}", aimByShape, shape.ordinal, false)
        for (layout in LayoutKind.values()) appendAggLine(out, "pass layout=${layout.id}", passByLayout, layout.ordinal, false)
        for (shape in ShapeKind.values()) appendAggLine(out, "pass shape=${shape.id}", passByShape, shape.ordinal, false)
        for (shape in ShapeKind.values()) appendAggLine(out, "probe shape=${shape.id}", probeByShape, shape.ordinal, true)
        print(out.toString())
    }
}
