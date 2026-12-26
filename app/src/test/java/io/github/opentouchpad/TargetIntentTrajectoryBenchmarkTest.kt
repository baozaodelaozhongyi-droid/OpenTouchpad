package io.github.opentouchpad

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Data-driven deterministic trajectory benchmark for [TargetIntentPredictor].
 * Asserts universal physics/safety invariants and prints compact `TARGET_BENCH` summaries.
 */
class TargetIntentTrajectoryBenchmarkTest {
    private val screenAreaDp = 480f * 800f
    private val originXDp = 240f
    private val originYDp = 360f

    private enum class Orient(val ux: Float, val uy: Float, val px: Float, val py: Float) {
        POS_X(1f, 0f, 0f, 1f),
        NEG_X(-1f, 0f, 0f, -1f),
        POS_Y(0f, 1f, -1f, 0f),
    }

    private data class Profile(val fps: Int, val density: Float, val orient: Orient) {
        val tag get() = "${fps}_${density.toInt()}x_$orient"
    }

    private data class LocalRect(val uMin: Float, val vMin: Float, val uMax: Float, val vMax: Float)

    private data class ScreenRectPx(val l: Float, val t: Float, val r: Float, val b: Float) {
        fun contains(x: Float, y: Float) = x in l..r && y in t..b
        fun matches(snap: TargetRectSnapshot, idx: Int) = idx in 0 until snap.count &&
            abs(snap.left[idx] - l) <= 0.5f && abs(snap.top[idx] - t) <= 0.5f &&
            abs(snap.right[idx] - r) <= 0.5f && abs(snap.bottom[idx] - b) <= 0.5f
    }

    private data class Spec(
        val name: String,
        val rects: List<LocalRect>,
        val startU: Float,
        val startV: Float,
        val travel: Float,
        val v0: Float,
        val v1: Float = v0,
        val cruise: Float = 0f,
        val angleDeg: Float = 0f,
        val intended: LocalRect? = null,
        val excluded: LocalRect? = null,
        val brakeMax: Float = 0.72f,
        val tremor: Float = 0f,
    ) {
        fun speedAt(progress: Float): Float {
            val p = progress.coerceIn(0f, 1f)
            if (p <= cruise) return v0
            return v0 + (v1 - v0) * ((p - cruise) / (1f - cruise).coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
        }
    }

    private data class CaseResult(
        val name: String,
        val hit: Boolean,
        val brake: Boolean,
        val anyLock: Boolean,
        val wrongLock: Boolean,
        val wrongBrake: Boolean,
        val wrongEnd: Boolean,
        val minGainAll: Float,
        val minGainIn: Float,
        val maxDriftDp: Float,
        val maxWrongDriftDp: Float,
    )

    @Test
    fun runDeterministicTrajectoryBenchmark() {
        val predictor = TargetIntentPredictor()
        val out = TargetStepResult()
        val p4 = listOf(Profile(120, 2f, Orient.POS_X), Profile(60, 2f, Orient.NEG_X), Profile(240, 3f, Orient.POS_Y), Profile(120, 1f, Orient.POS_X))
        val p3 = listOf(Profile(120, 2f, Orient.POS_X), Profile(60, 1f, Orient.NEG_X), Profile(240, 3f, Orient.POS_Y))

        val s1 = expand(s1Specs(), p4, predictor, out)
        val s2 = expand(s2Specs(), p4, predictor, out)
        val s3 = expand(s3Specs(), p4, predictor, out)
        val s4 = expand(s4Specs(), p3, predictor, out)
        val s5 = expand(s5Specs(), p3, predictor, out)
        val pos = s1 + s2 + s3 + s5

        println("TARGET_BENCH header: cases=${pos.size + s4.size} area=480x800 densities=1,2,3 fps=60,120,240 orients=+X,-X,+Y")
        printPos("S1_dense_large", s1, "maxWrongDriftDp=${fmt(s1.maxOf { it.maxWrongDriftDp })}")
        printPos("S2_inline_nested", s2, "wrongBrake=${s2.count { it.wrongBrake }}/${s2.size} wrongEnd=${s2.count { it.wrongEnd }}/${s2.size}")
        printPos("S3_duplicate_nodes", s3)
        println(
            "TARGET_BENCH [S4_negative_guard] falseAttract=${s4.count { it.maxDriftDp > 0.25f }}/${s4.size} " +
                "falseBrake=${s4.count { it.minGainAll < 0.96f }}/${s4.size} falseLock=${s4.count { it.anyLock }}/${s4.size} " +
                "worstMinGain=${fmt(s4.minOf { it.minGainAll })} maxDriftDp=${fmt(s4.maxOf { it.maxDriftDp })}",
        )
        printPos("S5_positive_recall", s5)
        println("TARGET_BENCH [POS_TOTAL] hit=${pos.count { it.hit }}/${pos.size} brake=${pos.count { it.brake }}/${pos.size} wrongLock=${pos.count { it.wrongLock }}/${pos.size}")
        printCases("MISS", pos.filter { !it.hit })
        printCases("NO_BRAKE", pos.filter { !it.brake })
        printCases("WRONG_LOCK", pos.filter { it.wrongLock })
        printCases("WRONG_BRAKE", s2.filter { it.wrongBrake })
        printCases("NEG_LOCK", s4.filter { it.anyLock })
        printCases("NEG_ATTRACT", s4.filter { it.maxDriftDp > 0.25f })
        printCases("NEG_BRAKE", s4.filter { it.minGainAll < 0.96f })

        // Conservative per-group regression guards (evaluated after printing full diagnostics).
        assertTrue("S1 hit regressed: ${s1.count { it.hit }}/${s1.size}", s1.count { it.hit } >= 28)
        assertTrue("S1 brake regressed: ${s1.count { it.brake }}/${s1.size}", s1.count { it.brake } >= 28)
        assertTrue("S1 wrongLock regressed: ${s1.count { it.wrongLock }}/${s1.size}", s1.count { it.wrongLock } <= 4)
        assertTrue("S1 wrongDrift regressed: ${s1.maxOf { it.maxWrongDriftDp }}", s1.maxOf { it.maxWrongDriftDp } <= 2.0f)

        assertTrue("S2 hit regressed: ${s2.count { it.hit }}/${s2.size}", s2.count { it.hit } == s2.size)
        assertTrue("S2 brake regressed: ${s2.count { it.brake }}/${s2.size}", s2.count { it.brake } >= 22)
        assertTrue("S2 wrongBrake regressed: ${s2.count { it.wrongBrake }}/${s2.size}", s2.count { it.wrongBrake } <= 2)
        assertTrue("S2 wrongEnd regressed: ${s2.count { it.wrongEnd }}/${s2.size}", s2.count { it.wrongEnd } == 0)

        assertTrue("S3 hit regressed: ${s3.count { it.hit }}/${s3.size}", s3.count { it.hit } == s3.size)
        assertTrue("S3 brake regressed: ${s3.count { it.brake }}/${s3.size}", s3.count { it.brake } >= 22)
        assertTrue("S3 wrongLock regressed: ${s3.count { it.wrongLock }}/${s3.size}", s3.count { it.wrongLock } == 0)

        assertTrue("S4 falseAttract regressed: ${s4.count { it.maxDriftDp > 0.25f }}/${s4.size}", s4.count { it.maxDriftDp > 0.25f } == 0)
        assertTrue("S4 falseBrake regressed: ${s4.count { it.minGainAll < 0.96f }}/${s4.size}", s4.count { it.minGainAll < 0.96f } == 0)
        assertTrue("S4 falseLock regressed: ${s4.count { it.anyLock }}/${s4.size}", s4.count { it.anyLock } == 0)

        assertTrue("S5 hit regressed: ${s5.count { it.hit }}/${s5.size}", s5.count { it.hit } == s5.size)
        assertTrue("S5 brake regressed: ${s5.count { it.brake }}/${s5.size}", s5.count { it.brake } == s5.size)
        assertTrue("S5 wrongLock regressed: ${s5.count { it.wrongLock }}/${s5.size}", s5.count { it.wrongLock } == 0)
    }

    private fun s1Specs(): List<Spec> {
        val large = r(104f, -24f, 216f, 24f)
        val flushIcon = r(104f, 26f, 132f, 54f) // flush with large front edge, 2dp gap
        return listOf(3.5f, 5.5f, 7.5f).map { m ->
            Spec("s1_int_m$m", listOf(large, r(66f, m, 94f, m + 28f), r(32f, m + 2f, 60f, m + 30f)), 0f, 0f, 152f, 260f, 65f, intended = large, brakeMax = 0.88f)
        } + listOf(3.5f, 5.5f).map { m ->
            Spec("s1_edge_m$m", listOf(large, r(66f, 14f + m, 94f, 42f + m), r(32f, 16f + m, 60f, 44f + m)), 0f, 14f, 132f, 250f, 65f, intended = large, brakeMax = 0.88f)
        } + listOf(
            Spec("s1_flank_g4_m8", listOf(large, r(104f, 28f, 132f, 56f)), 0f, 20f, 134f, 240f, 65f, intended = large, brakeMax = 0.88f),
            Spec("s1_flush_in1.5_m3.5", listOf(large, flushIcon), 0f, 22.5f, 136f, 240f, 65f, intended = large, brakeMax = 0.88f),
            Spec("s1_flush_in1_m3", listOf(large, flushIcon), 0f, 23f, 136f, 240f, 65f, intended = large, brakeMax = 0.88f),
        )
    }

    private fun s2Specs(): List<Spec> {
        val front = r(56f, -16f, 88f, 16f)
        val rear8 = r(96f, -16f, 128f, 16f)
        val rear14 = r(102f, -16f, 134f, 16f)
        val card = r(40f, -44f, 200f, 44f)
        val innerDeep = r(116f, -16f, 148f, 16f)
        val innerFront = r(58f, -16f, 90f, 16f)
        val cCard = r(44f, -36f, 196f, 36f)
        val cFront = r(64f, -16f, 96f, 16f)
        val cRear = r(116f, -16f, 148f, 16f)
        return listOf(
            Spec("s2_inline_front_g8", listOf(front, rear8), 0f, 0f, 72f, 240f, 50f, intended = front),
            Spec("s2_inline_rear_g14", listOf(front, rear14), 0f, 0f, 122f, 280f, 50f, cruise = 0.72f, intended = rear14),
            Spec("s2_card_to_inner", listOf(card, innerDeep), 0f, 0f, 132f, 240f, 50f, intended = innerDeep),
            Spec("s2_inner_to_card_rear", listOf(card, innerFront), 0f, 0f, 156f, 260f, 55f, cruise = 0.62f, intended = card, excluded = innerFront, brakeMax = 0.90f),
            Spec("s2_combo_front", listOf(cCard, cFront, cRear), 0f, 0f, 80f, 220f, 50f, intended = cFront),
            Spec("s2_combo_rear", listOf(cCard, cFront, cRear), 0f, 0f, 136f, 270f, 50f, cruise = 0.72f, intended = cRear),
        )
    }

    private fun s3Specs(): List<Spec> {
        val small = r(64f, -16f, 96f, 16f)
        val neighbor = r(64f, 22f, 96f, 54f)
        val card = r(20f, -44f, 160f, 44f)
        val large = r(64f, -24f, 172f, 24f)
        return listOf(
            Spec("s3_dup2_small", listOf(small, small), 0f, 0f, 80f, 260f, 50f, intended = small),
            Spec("s3_dup3_small", listOf(small, small, small), 0f, 0f, 80f, 260f, 50f, intended = small),
            Spec("s3_dup2_slight_miss", listOf(small, small), 34f, -20f, 46f, 80f, intended = small),
            Spec("s3_dup2_nested_in_dup2_card", listOf(card, card, small, small), 0f, 0f, 80f, 240f, 50f, intended = small),
            Spec("s3_dup2_with_neighbor", listOf(small, small, neighbor), 0f, 0f, 80f, 240f, 50f, intended = small),
            Spec("s3_dup2_large", listOf(large, large), 0f, 0f, 108f, 240f, 60f, intended = large, brakeMax = 0.88f),
        )
    }

    private fun s4Specs(): List<Spec> {
        val btn = listOf(r(40f, -16f, 72f, 16f))
        val slim = listOf(r(40f, -120f, 80f, 120f))
        val bar = listOf(r(32f, -18f, 68f, 18f), r(78f, -18f, 114f, 18f), r(124f, -18f, 160f, 18f))
        val gap12 = listOf(r(36f, -38f, 68f, -6f), r(36f, 6f, 68f, 38f), r(80f, -38f, 112f, -6f), r(80f, 6f, 112f, 38f))
        val gap10 = listOf(r(36f, -37f, 68f, -5f), r(36f, 5f, 68f, 37f))
        val gap16 = listOf(r(36f, -40f, 68f, -8f), r(36f, 8f, 68f, 40f))
        return listOf(
            Spec("s4_gap12_110", gap12, 0f, 0f, 150f, 110f),
            Spec("s4_gap12_180", gap12, 0f, 0f, 150f, 180f),
            Spec("s4_gap10_120", gap10, 0f, 0f, 120f, 120f),
            Spec("s4_gap10_asym4_6_130", gap10, 0f, -1f, 120f, 130f),
            Spec("s4_gap16_100", gap16, 0f, 0f, 120f, 100f),
            Spec("s4_graze6_100", btn, 0f, -22f, 120f, 100f),
            Spec("s4_graze6_180", btn, 0f, -22f, 120f, 180f),
            Spec("s4_graze8_90", btn, 0f, 24f, 120f, 90f),
            Spec("s4_slim_graze5.5", slim, 34.5f, -100f, 200f, 100f, angleDeg = 90f),
            Spec("s4_cruise270_toolbar", bar, 0f, 0f, 190f, 270f),
            Spec("s4_cruise310_toolbar", bar, 0f, 0f, 190f, 310f),
            Spec("s4_fast420_toolbar", bar, 0f, 0f, 190f, 420f),
        )
    }

    private fun s5Specs(): List<Spec> {
        val btn = r(64f, -16f, 96f, 16f)
        val micro = r(68f, -14f, 96f, 14f)
        val slim = r(36f, -180f, 76f, 180f)
        val diag = r(52f, 36f, 84f, 68f) // corner (84,36) is ~3.2dp off 30-deg ray from (28,0)
        return listOf(
            Spec("s5_miss_p3.5", listOf(btn), 34f, 19.5f, 46f, 75f, intended = btn),
            Spec("s5_miss_n4.0", listOf(btn), 34f, -20f, 46f, 55f, intended = btn),
            Spec("s5_diag45_center", listOf(diag), 16f, 0f, 73.5f, 260f, 50f, angleDeg = 45f, intended = diag),
            Spec("s5_diag30_corner_miss3.2", listOf(diag), 28f, 0f, 66f, 70f, angleDeg = 30f, intended = diag),
            Spec("s5_overshoot_landing", listOf(btn), 0f, 0f, 100f, 280f, 60f, intended = btn),
            Spec("s5_slim_rim_miss3.5", listOf(slim), 0f, 183.5f, 56f, 75f, intended = slim),
            Spec("s5_micro28_decel", listOf(micro), 0f, 0f, 82f, 240f, 48f, intended = micro),
            Spec("s5_inside_tremor_micro", listOf(btn), 78f, 0f, 8f, 45f, intended = btn, tremor = 0.5f),
        )
    }

    private fun expand(specs: List<Spec>, profiles: List<Profile>, predictor: TargetIntentPredictor, out: TargetStepResult) =
        profiles.flatMap { p -> specs.map { runSpec(it, p, predictor, out) } }

    private fun runSpec(s: Spec, p: Profile, predictor: TargetIntentPredictor, out: TargetStepResult): CaseResult {
        val d = p.density
        val dt = 1f / p.fps
        val o = p.orient
        val name = "${s.name}_${p.tag}"
        val snap = TargetRectSnapshot().apply {
            beginBuild()
            for (lr in s.rects) {
                val sr = toPx(lr, o, d)
                assertTrue("$name: rect rejected", addRect(sr.l, sr.t, sr.r, sr.b, d, screenAreaDp * d * d))
            }
            finishBuild()
        }
        for (sr in s.rects.map { toPx(it, o, d) }) {
            assertTrue("$name: expected rect missing", (0 until snap.count).any { sr.matches(snap, it) })
        }
        val intendedPx = s.intended?.let { toPx(it, o, d) }
        val excludedPx = s.excluded?.let { toPx(it, o, d) }
        val rad = s.angleDeg * PI / 180.0
        val dirX = cos(rad).toFloat() * o.ux + sin(rad).toFloat() * o.px
        val dirY = cos(rad).toFloat() * o.uy + sin(rad).toFloat() * o.py
        val startX = sx(s.startU, s.startV, o) * d
        val startY = sy(s.startU, s.startV, o) * d
        var x = startX
        var y = startY
        var traveled = 0f
        var steps = 0
        var lastLock = -1
        var anyLock = false
        var wrongLock = false
        var wrongBrake = false
        var minGainAll = 1f
        var minGainIn = 1f
        var maxDriftDp = 0f
        var maxWrongDriftDp = 0f

        predictor.reset()
        predictor.onStrokeStart()
        while (traveled < s.travel - 1e-4f && steps < 1000) {
            steps++
            val speed = s.speedAt(traveled / s.travel)
            val remain = s.travel - traveled
            val rawStepDp = speed * dt
            val stepDp = if (remain <= rawStepDp + speed * 0.002f) remain else rawStepDp
            val stepDt = stepDp / speed
            val stepPx = stepDp * d
            val inIntendedBefore = intendedPx != null && intendedPx.contains(x, y) && (excludedPx == null || !excludedPx.contains(x, y))

            predictor.step(x, y, dirX * stepPx, dirY * stepPx, dirX * speed, dirY * speed, stepDt, d, snap, s.tremor, out)

            val label = "$name step=$steps"
            assertTrue("$label: non-finite", out.dx.isFinite() && out.dy.isFinite() && out.confidence.isFinite() && out.gainApplied.isFinite() && predictor.terminalLockBoost.isFinite())
            val fwd = out.dx * dirX + out.dy * dirY
            assertTrue("$label: backward push ($fwd)", fwd >= -1e-4f)
            assertTrue("$label: forward propulsion ($fwd > $stepPx)", fwd <= stepPx + 1e-3f)
            assertTrue("$label: magnitude exceeded", hypot(out.dx, out.dy) <= stepPx + 1e-3f)
            assertTrue("$label: gain range (${out.gainApplied})", out.gainApplied in 0.379f..1.001f)
            assertTrue("$label: conf range (${out.confidence})", out.confidence in -0.001f..1.001f)

            x += out.dx
            y += out.dy
            traveled += stepDp
            assertTrue("$label: non-finite cursor", x.isFinite() && y.isFinite())

            val driftDp = abs((x - startX) * -dirY + (y - startY) * dirX) / d
            maxDriftDp = maxOf(maxDriftDp, driftDp)
            minGainAll = minOf(minGainAll, out.gainApplied)
            lastLock = out.lockedIndex
            if (lastLock >= 0) {
                anyLock = true
                if (intendedPx != null) {
                    if (intendedPx.matches(snap, lastLock)) {
                        if (inIntendedBefore && out.insideLocked) minGainIn = minOf(minGainIn, out.gainApplied)
                    } else {
                        wrongLock = true
                        if (out.insideLocked && out.gainApplied < 0.85f) wrongBrake = true
                        maxWrongDriftDp = maxOf(maxWrongDriftDp, driftDp)
                    }
                }
            }
        }
        assertTrue("$name: incomplete travel ($traveled < ${s.travel})", traveled >= s.travel - 1e-3f)
        predictor.onStrokeEnd()

        val hit = intendedPx != null && intendedPx.contains(x, y) && (excludedPx == null || !excludedPx.contains(x, y))
        val brake = intendedPx != null && minGainIn <= s.brakeMax
        val wrongEnd = intendedPx != null && lastLock >= 0 && !intendedPx.matches(snap, lastLock)
        return CaseResult(name, hit, brake, anyLock, wrongLock, wrongBrake, wrongEnd, minGainAll, minGainIn, maxDriftDp, maxWrongDriftDp)
    }

    private fun printPos(id: String, rs: List<CaseResult>, extra: String = "") {
        val avg = if (rs.isEmpty()) 1f else rs.sumOf { it.minGainIn.toDouble() }.toFloat() / rs.size
        println("TARGET_BENCH [$id] hit=${rs.count { it.hit }}/${rs.size} brake=${rs.count { it.brake }}/${rs.size} wrongLock=${rs.count { it.wrongLock }}/${rs.size} avgMinGain=${fmt(avg)}${if (extra.isEmpty()) "" else " $extra"}")
    }

    private fun printCases(tag: String, rs: List<CaseResult>) {
        if (rs.isNotEmpty()) println("TARGET_BENCH [$tag] (${rs.size}): ${rs.joinToString(",") { it.name }}")
    }

    private fun r(u0: Float, v0: Float, u1: Float, v1: Float) = LocalRect(u0, v0, u1, v1)
    private fun sx(u: Float, v: Float, o: Orient) = originXDp + u * o.ux + v * o.px
    private fun sy(u: Float, v: Float, o: Orient) = originYDp + u * o.uy + v * o.py
    private fun toPx(lr: LocalRect, o: Orient, d: Float): ScreenRectPx {
        val x1 = sx(lr.uMin, lr.vMin, o) * d
        val y1 = sy(lr.uMin, lr.vMin, o) * d
        val x2 = sx(lr.uMax, lr.vMax, o) * d
        val y2 = sy(lr.uMax, lr.vMax, o) * d
        return ScreenRectPx(minOf(x1, x2), minOf(y1, y2), maxOf(x1, x2), maxOf(y1, y2))
    }
    private fun fmt(v: Float) = String.format(java.util.Locale.US, "%.3f", v)
}
