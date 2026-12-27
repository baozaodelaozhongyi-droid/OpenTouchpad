package io.github.opentouchpad

import java.util.Locale
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Test

/**
 * Deterministic open-loop trajectory benchmark for [TargetIntentPredictor] (DEV & HOLDOUT splits).
 *
 * Raw trajectories are generated independently in local `(u, v)` coordinates and stepped purely
 * open-loop; predictor output accumulates only into `(cursorX, cursorY)` and never redirects raw
 * input or receives future samples or target labels. Velocity hints use a causal raw-delta EMA
 * (`tau = 25ms`). All UI rectangles remain axis-aligned AABBs across `+X/-X/+Y/-Y` orientations.
 *
 * Metrics per `LANDING_DEV` / `LANDING_HOLDOUT` row:
 * - `hit`/`raw`: final assisted cursor / raw endpoint strictly inside `intended`.
 * - `help`/`harm`: `!raw && hit` / `raw && !hit`.
 * - `brk`: at least one step started in `intended` with `lockedIndex == intended`, `insideLocked`,
 *   and `gainApplied <= brakeMax` (`0.72` for `minDim <= 42dp`, else `0.88`).
 * - `wLock`: non-exempt lock on a wrong rect (exempt: `G05` `initial` while `sMid <= switchS`),
 *   or any lock on negative groups. `wBrk`: any `wLock` step with `gainApplied < 0.96`.
 * - `attr`: negative only, `cumLatDp > 0.25dp` where `cumLatDp = sum(|dot(out, rawNormal)|) / d`.
 */
class TargetIntentLandingBenchmarkTest {

    companion object {
        private const val DEV_SEED = 0x5EED_D3A1_2026_1226L
        private const val HOLDOUT_SEED = 0x484F_4C44_4F55_5401L
        private const val REPORT_SEED = 0x5245_504F_5254_0003L
        private const val SCREEN_W_DP = 480f
        private const val SCREEN_H_DP = 800f
        private const val SCREEN_AREA_DP = SCREEN_W_DP * SCREEN_H_DP
        private const val MAX_STEPS = 1600
        private const val VEL_HINT_TAU_SEC = 0.025f
        private val FPS_LIST = intArrayOf(60, 90, 120, 240)
        private val DENSITIES = floatArrayOf(1.0f, 1.5f, 2.0f, 2.625f, 3.0f, 3.5f)
        private val GROUPS = listOf(
            Group("G01_slow_small", 140, false),
            Group("G02_mid_pass_to_rear", 200, false),
            Group("G03_diag_curve_avoid", 140, false),
            Group("G04_s_curve_avoid", 120, false),
            Group("G05_turn_switch", 140, false),
            Group("G06_dense_toolbar", 140, false),
            Group("G07_dense_keyboard", 140, false),
            Group("G08_neighbor_miss", 120, false),
            Group("G09_neighbor_overshoot", 120, false),
            Group("G10_front_and_nested", 100, false),
            Group("G11_neg_gap_graze", 120, true),
            Group("G12_neg_steady_pass", 120, true),
        )
    }

    private enum class Orient(val ux: Float, val uy: Float, val px: Float, val py: Float) {
        POS_X(1f, 0f, 0f, 1f),
        NEG_X(-1f, 0f, 0f, -1f),
        POS_Y(0f, 1f, -1f, 0f),
        NEG_Y(0f, -1f, 1f, 0f),
    }

    private enum class Shape { LINE, ARC, S_CURVE, TURN }
    private enum class EndRule { INSIDE, MISS, OVERSHOOT, NEG_CLEAR, NEG_PASS }
    private data class Group(val id: String, val n: Int, val neg: Boolean)
    private data class Rect(val u0: Float, val v0: Float, val u1: Float, val v1: Float) {
        val w get() = u1 - u0
        val h get() = v1 - v0
        fun overlap(o: Rect) = u0 < o.u1 && o.u0 < u1 && v0 < o.v1 && o.v0 < v1
        fun gap(o: Rect) = hypot(maxOf(0f, maxOf(u0 - o.u1, o.u0 - u1)), maxOf(0f, maxOf(v0 - o.v1, o.v0 - v1)))
    }
    private data class PxRect(val l: Float, val t: Float, val r: Float, val b: Float) {
        fun contains(x: Float, y: Float) = x in l..r && y in t..b
        fun dist(x: Float, y: Float) = hypot(x - x.coerceIn(l, r), y - y.coerceIn(t, b))
        fun matches(s: TargetRectSnapshot, i: Int) = i in 0 until s.count &&
            abs(s.left[i] - l) <= 0.5f && abs(s.top[i] - t) <= 0.5f &&
            abs(s.right[i] - r) <= 0.5f && abs(s.bottom[i] - b) <= 0.5f
        fun toSnap(sw: Int, sh: Int) =
            SnapRect(l.roundToInt(), t.roundToInt(), r.roundToInt(), b.roundToInt()).clippedTo(sw, sh)
    }

    private class Case(
        val label: String,
        val rects: List<Rect>,
        val intended: Rect?,
        val initial: Rect? = null,
        val nestedParent: Rect? = null,
        val rule: EndRule,
        val orient: Orient,
        val fps: Int,
        val d: Float,
        val shape: Shape,
        val u0: Float,
        val v0: Float,
        val u1: Float,
        val v1: Float,
        val vStart: Float,
        val vEnd: Float,
        val cruiseEnd: Float = 0f,
        val turnU: Float = 0f,
        val turnV: Float = 0f,
        val switchS: Float = -1f,
        val vTurn: Float = vStart,
        val amp: Float = 0f,
        val clearDp: Float = 0f,
        val lonNoise: Float = 0.04f,
        val latNoise: Float = 0.06f,
    ) {
        val len: Float = computeLength()
        val brakeMax: Float = if (intended != null && minOf(intended.w, intended.h) <= 42f) 0.72f else 0.88f

        fun baseInto(sRaw: Float, outUv: FloatArray) {
            val s = sRaw.coerceIn(0f, 1f)
            if (shape == Shape.TURN) {
                if (s <= switchS) {
                    val f = (s / switchS).coerceIn(0f, 1f)
                    outUv[0] = u0 + (turnU - u0) * f
                    outUv[1] = v0 + (turnV - v0) * f
                } else {
                    val f = ((s - switchS) / (1f - switchS)).coerceIn(0f, 1f)
                    outUv[0] = turnU + (u1 - turnU) * f
                    outUv[1] = turnV + (v1 - turnV) * f
                }
                return
            }
            val dx = u1 - u0
            val dy = v1 - v0
            val chord = hypot(dx, dy).coerceAtLeast(1e-4f)
            val off = when (shape) {
                Shape.ARC -> 4f * s * (1f - s) * amp
                Shape.S_CURVE -> sin(2f * PI.toFloat() * s) * amp
                else -> 0f
            }
            outUv[0] = u0 + dx * s - (dy / chord) * off
            outUv[1] = v0 + dy * s + (dx / chord) * off
        }

        fun speedAt(sRaw: Float): Float {
            val s = sRaw.coerceIn(0f, 1f)
            if (shape == Shape.TURN) {
                return if (s <= switchS) {
                    vStart + (vTurn - vStart) * (s / switchS).coerceIn(0f, 1f)
                } else {
                    vTurn + (vEnd - vTurn) * ((s - switchS) / (1f - switchS)).coerceIn(0f, 1f)
                }
            }
            if (s <= cruiseEnd) return vStart
            val f = ((s - cruiseEnd) / (1f - cruiseEnd).coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
            return vStart + (vEnd - vStart) * f
        }

        private fun computeLength(): Float {
            if (shape == Shape.LINE) return hypot(u1 - u0, v1 - v0)
            if (shape == Shape.TURN) return hypot(turnU - u0, turnV - v0) + hypot(u1 - turnU, v1 - turnV)
            val pt = FloatArray(2)
            var pu = u0
            var pv = v0
            var sum = 0f
            for (i in 1..16) {
                baseInto(i / 16f, pt)
                sum += hypot(pt[0] - pu, pt[1] - pv)
                pu = pt[0]
                pv = pt[1]
            }
            return sum
        }
    }

    private data class Res(
        val hit: Boolean,
        val raw: Boolean,
        val brk: Boolean,
        val wLock: Boolean,
        val wBrk: Boolean,
        val attr: Boolean,
        val lat: Float,
        val minGIn: Float,
        val minGAll: Float,
        val g10Sub: String = "",
        val wBrkParent: Boolean = false,
        val wBrkSibOrRear: Boolean = false,
        val wBrkOther: Boolean = false,
        val g05StraddleWBrk: Boolean = false,
        val g05AfterInitWBrk: Boolean = false,
        val g05AfterOtherWBrk: Boolean = false,
    )

    private data class AutoRes(val hit: Boolean, val raw: Boolean, val wLock: Boolean, val attr: Boolean, val lat: Float)

    private class AutoRun(
        private val state: MutableSnapAssistState,
        private val snap: SnapTargetSnapshot,
        private val intended: SnapRect?,
        private val initial: SnapRect?,
        private val switchS: Float,
        private val d: Float,
        private var x: Float,
        private var y: Float,
    ) {
        private var wLock = false
        private var cumLat = 0f

        init {
            state.reset()
            state.beginTouch()
        }

        fun step(rdx: Float, rdy: Float, dirX: Float, dirY: Float, hvx: Float, hvy: Float, dt: Float, sMid: Float) {
            val (adx, ady) = state.adjustStep(
                x, y, rdx, rdy, hypot(hvx, hvy), 1f, dt, d, snap, false, AssistSnapConfig.AUTOMATIC,
                vxDpPerSec = hvx, vyDpPerSec = hvy, allowCenter = true,
            )
            check(adx.isFinite() && ady.isFinite()) { "auto non-finite output" }
            x += adx
            y += ady
            check(x.isFinite() && y.isFinite()) { "auto non-finite cursor" }
            cumLat += abs(adx * (-dirY) + ady * dirX) / d
            val locked = state.lockedTarget?.rect
            if (locked != null && locked != intended && !(initial != null && sMid <= switchS && locked == initial)) {
                wLock = true
            }
        }

        fun finish(rawX: Float, rawY: Float): AutoRes {
            state.endTouch()
            return AutoRes(
                hit = intended != null && intended.contains(x, y),
                raw = intended != null && intended.contains(rawX, rawY),
                wLock = wLock,
                attr = intended == null && cumLat > 0.25f,
                lat = cumLat,
            )
        }
    }

    @Test fun evaluateDevTrajectories() = runSplit("DEV", DEV_SEED)
    @Test fun evaluateHoldoutTrajectories() = runSplit("HOLDOUT", HOLDOUT_SEED)
    @Test fun evaluateIndependentReportTrajectories() = runSplit("REPORT", REPORT_SEED)

    private fun runSplit(name: String, seed: Long) {
        val tag = "LANDING_$name"
        val rng = Random(seed)
        val predictor = TargetIntentPredictor()
        val autoState = MutableSnapAssistState(predictIntent = true)
        val out = TargetStepResult()
        val buf = FloatArray(2)
        val posAll = ArrayList<Res>(1360)
        val negAll = ArrayList<Res>(240)
        val posAuto = ArrayList<AutoRes>(1360)
        val negAuto = ArrayList<AutoRes>(240)
        val total = GROUPS.sumOf { it.n }
        check(total in 1200..2000) { "Split size $total outside 1200..2000" }
        println("$tag [META] seed=0x${java.lang.Long.toHexString(seed)} total=$total pos=1360 neg=240 area=480x800 fps=60,90,120,240 d=1.0..3.5 dtJitter=+-22% G12=mid(170..220)+hi(250..480)")
        println("$tag [DEFS] help=!raw&hit harm=raw&!hit brk=inIntended&locked&gain<=0.72(0.88) wLock=nonExemptWrongLock wBrk=wLock&gain<0.96 attr=negLat>0.25 G05_exempt=initialWhile_sMid<=switchS")
        println("AUTO_$name [DEFS] hit/raw=SnapRect.contains wLock=nonExemptWrongLock(G05_exempt) attr=negCumLat>0.25dp")
        val byGroup = HashMap<String, List<Res>>(GROUPS.size)
        for (g in GROUPS) {
            val rs = ArrayList<Res>(g.n)
            val ars = ArrayList<AutoRes>(g.n)
            for (i in 0 until g.n) rs.add(eval(buildCase(g.id, i, rng), predictor, out, buf, rng, autoState, ars))
            byGroup[g.id] = rs
            if (g.neg) {
                negAll.addAll(rs)
                negAuto.addAll(ars)
                printNeg(tag, g.id, rs)
                printAuto("AUTO_$name", g.id, ars, neg = true)
            } else {
                posAll.addAll(rs)
                posAuto.addAll(ars)
                printPos(tag, g.id, rs)
                printAuto("AUTO_$name", g.id, ars, neg = false)
            }
        }
        printPos(tag, "POS_TOTAL", posAll)
        printNeg(tag, "NEG_TOTAL", negAll)
        printAuto("AUTO_$name", "POS_TOTAL", posAuto, neg = false)
        printAuto("AUTO_$name", "NEG_TOTAL", negAuto, neg = true)
        val all = posAll + negAll
        println(
            "$tag [ALL_TOTAL] n=${all.size} pos=${posAll.size} neg=${negAll.size} " +
                "wLock=${pct(all.count { it.wLock }, all.size)} wBrk=${pct(all.count { it.wBrk }, all.size)} " +
                "negAttr=${pct(negAll.count { it.attr }, negAll.size)} avgLat=${f2(mean(all) { it.lat })}",
        )
        if (name == "DEV") {
            val g01 = byGroup.getValue("G01_slow_small")
            val g02 = byGroup.getValue("G02_mid_pass_to_rear")
            val g04 = byGroup.getValue("G04_s_curve_avoid")
            val g05 = byGroup.getValue("G05_turn_switch")
            val g07 = byGroup.getValue("G07_dense_keyboard")
            val g08 = byGroup.getValue("G08_neighbor_miss")
            val g09 = byGroup.getValue("G09_neighbor_overshoot")
            val g10 = byGroup.getValue("G10_front_and_nested")
            val g12 = byGroup.getValue("G12_neg_steady_pass")
            printDevDiagnostics(tag, g10, g05)
            val posHit = posAll.count { it.hit }
            val posBrk = posAll.count { it.brk }
            val posHelp = posAll.count { !it.raw && it.hit }
            val posHarm = posAll.count { it.raw && !it.hit }
            val posWLock = posAll.count { it.wLock }
            val posWBrk = posAll.count { it.wBrk }
            val negWBrk = negAll.count { it.wBrk }
            val negAttr = negAll.count { it.attr }
            check(posHit >= 1340) { "DEV posHit $posHit < 1340" }
            check(posBrk >= 1330) { "DEV posBrk $posBrk < 1330" }
            check(posHarm <= 12) { "DEV posHarm $posHarm > 12" }
            check(posHelp >= 230) { "DEV posHelp $posHelp < 230" }
            check(posWLock <= 80) { "DEV posWLock $posWLock > 80" }
            check(posWBrk <= 45) { "DEV posWBrk $posWBrk > 45" }
            check(negWBrk <= 4) { "DEV negWBrk $negWBrk > 4" }
            check(negAttr <= 4) { "DEV negAttr $negAttr > 4" }
            check(g01.count { it.hit } >= 139 && g01.count { it.brk } >= 139) { "DEV G01 regression" }
            check(g02.count { it.hit } >= 196 && g02.count { it.brk } >= 195 && g02.count { it.wBrk } <= 5) { "DEV G02 regression" }
            check(g04.count { it.hit } >= 116 && g04.count { it.wBrk } <= 20) { "DEV G04 regression" }
            check(g05.count { it.hit } >= 131 && g05.count { it.wBrk } <= 30) { "DEV G05 regression" }
            check(g07.count { it.hit } >= 133 && g07.count { it.brk } >= 131 && g07.count { it.wBrk } <= 12) { "DEV G07 regression" }
            check(g08.count { it.hit } >= 112) { "DEV G08 regression" }
            check(g09.count { it.hit } >= 118) { "DEV G09 regression" }
            check(g10.count { it.hit } >= 96) { "DEV G10 regression" }
            check(g12.count { it.wLock } <= 2 && g12.count { it.wBrk } <= 2) { "DEV G12 regression" }
            val autoPosHit = posAuto.count { it.hit }
            val autoPosHarm = posAuto.count { it.raw && !it.hit }
            val autoPosWLock = posAuto.count { it.wLock }
            val autoNegAttr = negAuto.count { it.attr }
            check(autoPosHit >= 1320) { "AUTO DEV posHit $autoPosHit < 1320" }
            check(autoPosHarm <= 10) { "AUTO DEV posHarm $autoPosHarm > 10" }
            check(autoPosWLock <= 35) { "AUTO DEV posWLock $autoPosWLock > 35" }
            check(autoNegAttr <= 5) { "AUTO DEV negAttr $autoNegAttr > 5" }
        }
    }

    private fun printDevDiagnostics(tag: String, g10: List<Res>, g05: List<Res>) {
        fun g10Fmt(sub: String): String {
            val rs = g10.filter { it.g10Sub == sub }
            return "$sub(n=${rs.size} harm=${rs.count { it.raw && !it.hit }} " +
                "wBrk=${rs.count { it.wBrk }}[p=${rs.count { it.wBrkParent }},s=${rs.count { it.wBrkSibOrRear }},o=${rs.count { it.wBrkOther }}])"
        }
        println("$tag [DIAG_G10] ${g10Fmt("front")} ${g10Fmt("nested_solo")} ${g10Fmt("nested_sib")}")
        val straddleOnly = g05.count { it.wBrk && it.g05StraddleWBrk && !it.g05AfterInitWBrk && !it.g05AfterOtherWBrk }
        println(
            "$tag [DIAG_G05] wBrk=${g05.count { it.wBrk }} straddleOnly=$straddleOnly " +
                "afterTurnInit=${g05.count { it.g05AfterInitWBrk }} afterTurnOther=${g05.count { it.g05AfterOtherWBrk }} " +
                "harm=${g05.count { it.raw && !it.hit }}",
        )
    }

    private fun buildCase(id: String, idx: Int, rng: Random): Case {
        val fps = FPS_LIST[rng.nextInt(FPS_LIST.size)]
        val d = DENSITIES[rng.nextInt(DENSITIES.size)]
        val o = Orient.values()[rng.nextInt(4)]
        val lbl = "${id}_$idx"
        val lonN = rng.r(0.015f, 0.055f)
        val latN = rng.r(0.020f, 0.080f)
        return when (id) {
            "G01_slow_small" -> {
                val u0 = rng.r(36f, 105f)
                val w = rng.r(22f, 38f)
                val h = rng.r(22f, 38f)
                val vc = rng.r(-10f, 10f)
                val t = r(u0, vc - h * 0.5f, u0 + w, vc + h * 0.5f)
                val rs = mutableListOf(t)
                if (rng.nextBoolean()) for (s in sides(rng)) addSide(rs, t.u0 + rng.r(-6f, 6f), t, s, rng.r(10f, 26f), rng)
                val slow = rng.nextFloat() < 0.6f
                val v0 = if (slow) rng.r(42f, 110f) else rng.r(105f, 165f)
                val v1 = if (slow) v0 else rng.r(32f, 72f)
                Case(lbl, rs, t, rule = EndRule.INSIDE, orient = o, fps = fps, d = d, shape = Shape.LINE,
                    u0 = 0f, v0 = rng.r(-4f, 4f), u1 = t.u0 + w * rng.r(0.28f, 0.72f), v1 = vc + h * rng.r(-0.28f, 0.28f),
                    vStart = v0, vEnd = v1, lonNoise = lonN, latNoise = latN)
            }
            "G02_mid_pass_to_rear" -> {
                val fs = rng.r(30f, 58f)
                val fw = rng.r(28f, 48f)
                val fh = rng.r(28f, 44f)
                val front = r(fs, -fh * 0.5f, fs + fw, fh * 0.5f)
                val gap = rng.r(6f, 32f)
                val rw = rng.r(22f, 38f)
                val rh = rng.r(22f, 38f)
                val rv = rng.r(-0.2f * rh, 0.2f * rh)
                val rear = r(front.u1 + gap, rv - rh * 0.5f, front.u1 + gap + rw, rv + rh * 0.5f)
                val rs = mutableListOf(front, rear)
                if (rng.nextFloat() < 0.35f) addFlank(rs, if (rng.nextBoolean()) fs else rear.u0, maxOf(fh * 0.5f, abs(rv) + rh * 0.5f), rng.sign(), rng.r(6f, 16f), rng)
                val aimU = rear.u0 + rw * rng.r(0.32f, 0.72f)
                val swU = if (rng.nextFloat() < 0.6f) fs + fw * rng.r(0.55f, 0.95f) else front.u1 + minOf(gap * 0.4f, 8f)
                val vPass = rng.r(140f, 220f)
                Case(lbl, rs, rear, rule = EndRule.INSIDE, orient = o, fps = fps, d = d, shape = Shape.LINE,
                    u0 = 0f, v0 = rng.r(-0.2f * fh, 0.2f * fh), u1 = aimU, v1 = rv + rh * rng.r(-0.24f, 0.24f),
                    vStart = vPass, vEnd = rng.r(28f, 62f), cruiseEnd = (swU / aimU).coerceIn(0.2f, 0.9f), lonNoise = lonN, latNoise = latN)
            }
            "G03_diag_curve_avoid" -> {
                val side = rng.sign()
                val w = rng.r(24f, 42f)
                val h = rng.r(24f, 42f)
                val t = centered(rng.r(98f, 155f), side * rng.r(38f, 92f), w, h)
                val aimU = t.u0 + w * rng.r(0.26f, 0.74f)
                val aimV = t.v0 + h * rng.r(0.26f, 0.74f)
                val chord = hypot(aimU, aimV)
                val bend = rng.sign()
                val bow = rng.r(16f, 30f)
                val dw = rng.r(26f, 36f)
                val dh = rng.r(26f, 36f)
                val du = (0.5f * aimU + rng.r(-6f, 6f)).coerceIn(18f + dw * 0.5f, t.u0 - 10f - dw * 0.5f)
                val sd = (du / aimU).coerceIn(0.15f, 0.85f)
                val cv = aimV * sd + (aimU / chord) * 4f * sd * (1f - sd) * bend * bow
                val rs = mutableListOf(t, centered(du, cv - bend * (dh * 0.5f + rng.r(2.5f, 10f)), dw, dh))
                if (rng.nextFloat() < 0.45f) addSide(rs, t.u0, t, side, rng.r(6f, 16f), rng)
                val cEnd = if (rng.nextBoolean()) 0f else rng.r(0.30f, 0.50f)
                Case(lbl, rs, t, rule = EndRule.INSIDE, orient = o, fps = fps, d = d, shape = Shape.ARC,
                    u0 = 0f, v0 = 0f, u1 = aimU, v1 = aimV, vStart = rng.r(150f, 310f), vEnd = rng.r(32f, 68f),
                    cruiseEnd = cEnd, amp = bend * bow, lonNoise = lonN, latNoise = latN)
            }
            "G04_s_curve_avoid" -> {
                val w = rng.r(24f, 38f)
                val h = rng.r(24f, 38f)
                val t = centered(rng.r(140f, 195f), rng.r(-22f, 22f), w, h)
                val aimU = t.u0 + w * rng.r(0.28f, 0.72f)
                val aimV = t.v0 + h * rng.r(0.28f, 0.72f)
                val bend = rng.sign()
                val amp = rng.r(14f, 26f)
                val dw1 = rng.r(24f, 32f)
                val dh1 = rng.r(24f, 32f)
                val dw2 = rng.r(24f, 32f)
                val dh2 = rng.r(24f, 32f)
                val d1 = centered(0.26f * aimU, 0.26f * aimV - bend * maxOf(0f, dh1 * 0.5f + rng.r(2.5f, 9.5f) - amp), dw1, dh1)
                val d2 = centered(0.64f * aimU, 0.64f * aimV + bend * maxOf(0f, dh2 * 0.5f + rng.r(2.5f, 9.5f) - amp), dw2, dh2)
                val cEnd = if (rng.nextFloat() < 0.6f) rng.r(0.45f, 0.60f) else 0f
                Case(lbl, listOf(t, d1, d2), t, rule = EndRule.INSIDE, orient = o, fps = fps, d = d, shape = Shape.S_CURVE,
                    u0 = 0f, v0 = 0f, u1 = aimU, v1 = aimV, vStart = rng.r(130f, 260f), vEnd = rng.r(30f, 65f),
                    cruiseEnd = cEnd, amp = bend * amp, lonNoise = lonN, latNoise = latN)
            }
            "G05_turn_switch" -> {
                val aw = rng.r(26f, 44f)
                val ah = rng.r(26f, 44f)
                val aU = rng.r(64f, 105f)
                val a = centered(aU, 0f, aw, ah)
                val tu = maxOf(28f, if (rng.nextBoolean()) a.u0 - rng.r(2f, 14f) else aU - rng.r(0f, 0.25f * aw))
                val tv = rng.r(-0.2f * ah, 0.2f * ah)
                val ang = atan2(tv, tu) + rng.sign() * rng.r(45f, 135f) * PI.toFloat() / 180f
                val bw = rng.r(24f, 40f)
                val bh = rng.r(24f, 40f)
                var legB = rng.r(52f, 105f)
                var b = centered(tu + cos(ang) * legB, tv + sin(ang) * legB, bw, bh)
                var guard = 0
                while (a.gap(b) < 10f && guard++ < 12) {
                    legB += 12f
                    b = centered(tu + cos(ang) * legB, tv + sin(ang) * legB, bw, bh)
                }
                val aimU = b.u0 + bw * rng.r(0.28f, 0.72f)
                val aimV = b.v0 + bh * rng.r(0.28f, 0.72f)
                val legA = hypot(tu, tv)
                val swS = legA / (legA + hypot(aimU - tu, aimV - tv))
                val vTurn = rng.r(60f, 145f)
                Case(lbl, listOf(a, b), b, initial = a, rule = EndRule.INSIDE, orient = o, fps = fps, d = d,
                    shape = Shape.TURN, u0 = 0f, v0 = 0f, u1 = aimU, v1 = aimV, vStart = rng.r(160f, 290f),
                    vEnd = rng.r(28f, 62f), turnU = tu, turnV = tv, switchS = swS, vTurn = vTurn, lonNoise = lonN, latNoise = latN)
            }
            "G06_dense_toolbar" -> {
                val n = rng.i(4, 7)
                val bw = rng.r(26f, 42f)
                val bh = rng.r(28f, 42f)
                val gap = rng.r(2f, 6f)
                val along = rng.nextFloat() < 0.55f
                val ti = if (along && rng.nextFloat() < 0.85f) rng.i(1, n - 1) else rng.i(0, n - 1)
                if (along) {
                    val sd = rng.r(35f, 85f)
                    val rs = List(n) { i -> r(sd + i * (bw + gap), -bh * 0.5f, sd + i * (bw + gap) + bw, bh * 0.5f) }
                    val t = rs[ti]
                    val aimU = t.u0 + bw * rng.r(0.30f, 0.72f)
                    val cEnd = if (ti == 0) 0f else ((t.u0 - rng.r(0f, minOf(gap, 4f) + 0.35f * bw)) / aimU).coerceIn(0.2f, 0.9f)
                    Case(lbl, rs, t, rule = EndRule.INSIDE, orient = o, fps = fps, d = d, shape = Shape.LINE,
                        u0 = 0f, v0 = rng.r(-0.3f * bh, 0.3f * bh), u1 = aimU, v1 = rng.r(-0.28f * bh, 0.28f * bh),
                        vStart = if (ti == 0) rng.r(140f, 280f) else rng.r(150f, 300f), vEnd = rng.r(28f, 60f),
                        cruiseEnd = cEnd, lonNoise = lonN, latNoise = latN)
                } else {
                    val ad = rng.r(42f, 92f)
                    val vb = -0.5f * (n * bw + (n - 1) * gap)
                    val rs = List(n) { i -> r(ad - bh * 0.5f, vb + i * (bw + gap), ad + bh * 0.5f, vb + i * (bw + gap) + bw) }
                    val t = rs[ti]
                    val aimV = t.v0 + bw * rng.r(0.28f, 0.72f)
                    Case(lbl, rs, t, rule = EndRule.INSIDE, orient = o, fps = fps, d = d, shape = Shape.LINE,
                        u0 = 0f, v0 = aimV + rng.r(-55f, 55f), u1 = t.u0 + bh * rng.r(0.30f, 0.72f), v1 = aimV,
                        vStart = rng.r(140f, 290f), vEnd = rng.r(28f, 60f), lonNoise = lonN, latNoise = latN)
                }
            }
            "G07_dense_keyboard" -> {
                val rows = rng.i(2, 4)
                val cols = rng.i(5, 8)
                val kw = rng.r(24f, 34f)
                val kh = rng.r(26f, 38f)
                val gx = rng.r(2f, 5f)
                val gy = rng.r(2f, 5f)
                val stag = if (rng.nextFloat() < 0.4f) 0.25f * kw else 0f
                val gs = rng.r(32f, 75f)
                val tvSpan = rows * kh + (rows - 1) * gy
                val rs = ArrayList<Rect>(rows * cols)
                for (ri in 0 until rows) for (ci in 0 until cols) {
                    val u = gs + ri * stag + ci * (kw + gx)
                    val v = -0.5f * tvSpan + ri * (kh + gy)
                    rs.add(r(u, v, u + kw, v + kh))
                }
                val t = rs[rng.nextInt(rs.size)]
                val aimU = t.u0 + kw * rng.r(0.28f, 0.72f)
                val aimV = t.v0 + kh * rng.r(0.28f, 0.72f)
                val sv = rng.r(-0.5f * tvSpan - 18f, 0.5f * tvSpan + 18f)
                val len = hypot(aimU, aimV - sv)
                val cEnd = if (len >= 68f) ((len - rng.r(30f, 52f)) / len).coerceIn(0.2f, 0.85f) else 0f
                Case(lbl, rs, t, rule = EndRule.INSIDE, orient = o, fps = fps, d = d, shape = Shape.LINE,
                    u0 = 0f, v0 = sv, u1 = aimU, v1 = aimV, vStart = if (cEnd > 0f) rng.r(150f, 280f) else rng.r(130f, 250f),
                    vEnd = rng.r(26f, 58f), cruiseEnd = cEnd, lonNoise = lonN, latNoise = latN)
            }
            "G08_neighbor_miss" -> {
                val sd = rng.r(36f, 90f)
                val w = rng.r(24f, 38f)
                val h = rng.r(24f, 38f)
                val t = r(sd, -h * 0.5f, sd + w, h * 0.5f)
                val ms = rng.sign()
                val nGap = rng.r(6f, 18f)
                val rs = mutableListOf(t)
                addSide(rs, sd, t, ms, nGap, rng, maxW = w + 4f)
                if (rng.nextFloat() < 0.6f) addSide(rs, sd, t, -ms, rng.r(6f, 18f), rng, maxW = w + 4f)
                if (rng.nextFloat() < 0.6f) {
                    val rw = rng.r(24f, 38f)
                    val rh = rng.r(24f, 38f)
                    val rg = rng.r(8f, 22f)
                    rs.add(r(t.u1 + rg, -rh * 0.5f, t.u1 + rg + rw, rh * 0.5f))
                }
                val missDp = rng.r(1.5f, minOf(4.8f, nGap * 0.42f))
                val svMag = (h * 0.5f + missDp + rng.r(-1.5f, 2.5f)).coerceIn(h * 0.5f + 0.5f, h * 0.5f + nGap - 0.5f)
                val steady = rng.nextBoolean()
                val v0 = if (steady) rng.r(45f, 105f) else rng.r(130f, 230f)
                Case(lbl, rs, t, rule = EndRule.MISS, orient = o, fps = fps, d = d, shape = Shape.LINE,
                    u0 = 0f, v0 = ms * svMag, u1 = sd + w * rng.r(0.35f, 0.85f), v1 = ms * (h * 0.5f + missDp),
                    vStart = v0, vEnd = if (steady) v0 else rng.r(35f, 75f), lonNoise = lonN, latNoise = latN)
            }
            "G09_neighbor_overshoot" -> {
                val sd = rng.r(42f, 95f)
                val w = rng.r(24f, 38f)
                val h = rng.r(24f, 38f)
                val t = r(sd, -h * 0.5f, sd + w, h * 0.5f)
                val rg = rng.r(6f, 22f)
                val rw = rng.r(26f, 42f)
                val rh = rng.r(26f, 42f)
                val rs = mutableListOf(t, r(t.u1 + rg, -rh * 0.5f, t.u1 + rg + rw, rh * 0.5f))
                if (rng.nextFloat() < 0.6f) for (s in sides(rng)) addFlank(rs, sd, maxOf(h, rh) * 0.5f, s, rng.r(6f, 16f), rng)
                val overDp = rng.r(1.5f, minOf(9.0f, rg * 0.46f))
                Case(lbl, rs, t, rule = EndRule.OVERSHOOT, orient = o, fps = fps, d = d, shape = Shape.LINE,
                    u0 = 0f, v0 = rng.r(-0.25f * h, 0.25f * h), u1 = t.u1 + overDp, v1 = rng.r(-0.25f * h, 0.25f * h),
                    vStart = rng.r(150f, 310f), vEnd = rng.r(38f, 82f), lonNoise = lonN, latNoise = latN)
            }
            "G10_front_and_nested" -> {
                if (idx % 2 == 0) {
                    val sd = rng.r(36f, 90f)
                    val fw = rng.r(24f, 38f)
                    val fh = rng.r(24f, 38f)
                    val front = r(sd, -fh * 0.5f, sd + fw, fh * 0.5f)
                    val rg = rng.r(4f, 16f)
                    val rw = rng.r(26f, 42f)
                    val rh = rng.r(26f, 42f)
                    val rs = mutableListOf(front, r(front.u1 + rg, -rh * 0.5f, front.u1 + rg + rw, rh * 0.5f))
                    if (rng.nextFloat() < 0.6f) addFlank(rs, sd, maxOf(fh, rh) * 0.5f, rng.sign(), rng.r(6f, 16f), rng)
                    Case(lbl, rs, front, rule = EndRule.INSIDE, orient = o, fps = fps, d = d, shape = Shape.LINE,
                        u0 = 0f, v0 = rng.r(-0.28f * fh, 0.28f * fh), u1 = sd + fw * rng.r(0.30f, 0.72f), v1 = rng.r(-0.28f * fh, 0.28f * fh),
                        vStart = rng.r(150f, 290f), vEnd = rng.r(28f, 60f), lonNoise = lonN, latNoise = latN)
                } else {
                    val cw = rng.r(130f, 178f)
                    val ch = rng.r(70f, 120f)
                    val cs = rng.r(18f, 45f)
                    val cv = rng.r(-12f, 12f)
                    val card = r(cs, cv - ch * 0.5f, cs + cw, cv + ch * 0.5f)
                    val mid = cs + cw * 0.5f
                    val lw = rng.r(22f, 36f)
                    val lh = rng.r(22f, 36f)
                    val lu = rng.r(mid + 8f, card.u1 - 10f - lw)
                    val lv = rng.r(card.v0 + 10f, card.v1 - 10f - lh)
                    val leaf = r(lu, lv, lu + lw, lv + lh)
                    val rs = mutableListOf(card, leaf)
                    if (rng.nextFloat() < 0.55f) {
                        val sw = rng.r(22f, 34f)
                        val sh = rng.r(22f, 34f)
                        val su = rng.r(card.u0 + 10f, mid - 8f - sw)
                        val sv = rng.r(card.v0 + 10f, card.v1 - 10f - sh)
                        rs.add(r(su, sv, su + sw, sv + sh))
                    }
                    Case(lbl, rs, leaf, nestedParent = card, rule = EndRule.INSIDE, orient = o, fps = fps, d = d, shape = Shape.LINE,
                        u0 = 0f, v0 = rng.r(cv - 0.35f * ch, cv + 0.35f * ch), u1 = lu + lw * rng.r(0.28f, 0.72f), v1 = lv + lh * rng.r(0.28f, 0.72f),
                        vStart = rng.r(140f, 280f), vEnd = rng.r(28f, 60f), lonNoise = lonN, latNoise = latN)
                }
            }
            "G11_neg_gap_graze" -> {
                val rs = mutableListOf<Rect>()
                val pv: Float
                val endU: Float
                val slim: Boolean
                if (rng.nextFloat() < 0.55f) {
                    slim = false
                    val gap = rng.r(10f, 22f)
                    val lim = gap * 0.5f - 3.6f
                    pv = rng.r(-lim, lim)
                    var cu = rng.r(36f, 52f)
                    val cols = if (rng.nextFloat() < 0.55f) 2 else 1
                    for (c in 0 until cols) {
                        val bw = rng.r(28f, 42f)
                        val bh = rng.r(26f, 38f)
                        rs.add(r(cu, -gap * 0.5f - bh, cu + bw, -gap * 0.5f))
                        rs.add(r(cu, gap * 0.5f, cu + bw, gap * 0.5f + bh))
                        cu += bw + if (c + 1 < cols) rng.r(8f, 22f) else 0f
                    }
                    endU = cu + rng.r(36f, 65f)
                } else {
                    slim = rng.nextFloat() < 0.45f
                    val bw = if (slim) rng.r(90f, 160f) else rng.r(28f, 48f)
                    val bh = if (slim) rng.r(32f, 48f) else rng.r(26f, 44f)
                    val side = rng.sign()
                    val clr = rng.r(3.6f, 9.0f)
                    val u0 = rng.r(36f, 55f)
                    rs.add(r(u0, side * clr, u0 + bw, side * (clr + bh)))
                    pv = 0f
                    endU = u0 + bw + rng.r(36f, 65f)
                }
                val steady = rng.nextFloat() < (if (slim) 0.6f else 0.65f)
                val v0 = if (steady) rng.r(if (slim) 90f else 65f, 210f) else rng.r(170f, 250f)
                val v1 = if (steady) v0 else rng.r(if (slim) 90f else 72f, if (slim) 130f else 120f)
                Case(lbl, rs, null, rule = EndRule.NEG_CLEAR, orient = o, fps = fps, d = d, shape = Shape.LINE,
                    u0 = 0f, v0 = pv, u1 = endU, v1 = pv, vStart = v0, vEnd = v1, clearDp = 3.0f, lonNoise = lonN, latNoise = latN)
            }
            else -> { // G12_neg_steady_pass: ~45% mid 170..220dp/s across a row, ~55% high 250..480dp/s
                val isMid = rng.nextFloat() < 0.45f
                val u0 = rng.r(40f, 60f)
                val m = rng.nextFloat()
                val rs = mutableListOf<Rect>()
                val endU: Float
                val sw: Float
                if (m < (if (isMid) 0.70f else 0.45f)) {
                    val cnt = rng.i(2, 5)
                    val bw = rng.r(26f, 42f)
                    val bh = rng.r(26f, 42f)
                    val gap = rng.r(4f, 12f)
                    var cu = u0
                    for (i in 0 until cnt) {
                        rs.add(r(cu, -bh * 0.5f, cu + bw, bh * 0.5f))
                        cu += bw + if (i + 1 < cnt) gap else 0f
                    }
                    endU = cu + rng.r(42f, 70f)
                    sw = 0.28f * bh
                } else if (m < (if (isMid) 0.90f else 0.80f)) {
                    val bw = rng.r(24f, 44f)
                    val bh = rng.r(24f, 44f)
                    rs.add(r(u0, -bh * 0.5f, u0 + bw, bh * 0.5f))
                    endU = u0 + bw + rng.r(42f, 70f)
                    sw = 0.28f * bh
                } else {
                    val sh = rng.r(28f, 48f)
                    val lg = rng.r(140f, 280f)
                    rs.add(r(u0, -lg * 0.5f, u0 + sh, lg * 0.5f))
                    endU = u0 + sh + rng.r(42f, 70f)
                    sw = 0.32f * lg
                }
                val v = if (isMid) rng.r(170f, 220f) else rng.r(250f, 480f)
                Case(lbl, rs, null, rule = EndRule.NEG_PASS, orient = o, fps = fps, d = d, shape = Shape.LINE,
                    u0 = 0f, v0 = rng.r(-sw, sw), u1 = endU, v1 = rng.r(-sw, sw), vStart = v, vEnd = v,
                    cruiseEnd = 1f, lonNoise = rng.r(0.01f, 0.035f), latNoise = rng.r(0.015f, 0.06f))
            }
        }
    }

    private fun eval(
        c: Case, predictor: TargetIntentPredictor, out: TargetStepResult, uv: FloatArray, rng: Random,
        autoState: MutableSnapAssistState, autoOut: MutableList<AutoRes>,
    ): Res {
        val d = c.d
        val o = c.orient
        // Center scenario inside the 480x800dp screen frame while preserving AABB orientation.
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        fun span(u: Float, v: Float) {
            val sx = u * o.ux + v * o.px
            val sy = u * o.uy + v * o.py
            if (sx < minX) minX = sx
            if (sx > maxX) maxX = sx
            if (sy < minY) minY = sy
            if (sy > maxY) maxY = sy
        }
        for (rc in c.rects) {
            span(rc.u0, rc.v0)
            span(rc.u1, rc.v1)
        }
        span(c.u0, c.v0)
        span(c.u1, c.v1)
        if (c.shape == Shape.TURN) span(c.turnU, c.turnV)
        val ox = SCREEN_W_DP * 0.5f - 0.5f * (minX + maxX)
        val oy = SCREEN_H_DP * 0.5f - 0.5f * (minY + maxY)
        fun pxX(u: Float, v: Float) = (ox + u * o.ux + v * o.px) * d
        fun pxY(u: Float, v: Float) = (oy + u * o.uy + v * o.py) * d
        fun toPx(rc: Rect): PxRect {
            val x1 = pxX(rc.u0, rc.v0)
            val y1 = pxY(rc.u0, rc.v0)
            val x2 = pxX(rc.u1, rc.v1)
            val y2 = pxY(rc.u1, rc.v1)
            return PxRect(minOf(x1, x2), minOf(y1, y2), maxOf(x1, x2), maxOf(y1, y2))
        }

        val rectsPx = c.rects.map { toPx(it) }
        val snap = TargetRectSnapshot().apply {
            beginBuild()
            for (sr in rectsPx) check(addRect(sr.l, sr.t, sr.r, sr.b, d, SCREEN_AREA_DP * d * d)) { "${c.label}: rect rejected" }
            finishBuild()
        }
        check(snap.count == rectsPx.size) { "${c.label}: snapshot count mismatch" }
        if (c.nestedParent == null) {
            for (i in c.rects.indices) for (j in i + 1 until c.rects.size) {
                check(!c.rects[i].overlap(c.rects[j])) { "${c.label}: rect overlap ($i,$j)" }
            }
        } else {
            val pPx = toPx(c.nestedParent)
            val lPx = toPx(c.intended!!)
            val pi = (0 until snap.count).first { pPx.matches(snap, it) }
            val li = (0 until snap.count).first { lPx.matches(snap, it) }
            check(snap.hasSmallerChild[pi] && !snap.hasSmallerChild[li]) { "${c.label}: nested parent flag wrong" }
        }

        val intendedPx = c.intended?.let { toPx(it) }
        val initialPx = c.initial?.let { toPx(it) }
        val nestedParentPx = c.nestedParent?.let { toPx(it) }
        val g10Sub = if (!c.label.startsWith("G10_front_and_nested_")) {
            ""
        } else if (c.nestedParent == null) {
            "front"
        } else if (c.rects.size > 2) {
            "nested_sib"
        } else {
            "nested_solo"
        }
        val g10RearOrSibPx = if (g10Sub == "front") {
            toPx(c.rects[1])
        } else if (g10Sub == "nested_sib") {
            c.rects.firstOrNull { it != c.nestedParent && it != c.intended }?.let { toPx(it) }
        } else {
            null
        }
        val nomDt = 1f / c.fps
        val useAlt = rng.nextFloat() < 0.30f
        val lonPh = if (rng.nextBoolean()) 0 else 1
        val latPh = if (rng.nextBoolean()) 0 else 1

        var s = 0f
        var step = 0
        var bu = c.u0
        var bv = c.v0
        var prevRawX = pxX(bu, bv)
        var prevRawY = pxY(bu, bv)
        val startX = prevRawX
        val startY = prevRawY
        var x = startX
        var y = startY
        val sw = (SCREEN_W_DP * d).roundToInt()
        val sh = (SCREEN_H_DP * d).roundToInt()
        val autoRun = AutoRun(
            autoState, buildSnapTargetSnapshot(rectsPx.map { it.toSnap(sw, sh) }, d, sw, sh),
            intendedPx?.toSnap(sw, sh), initialPx?.toSnap(sw, sh), c.switchS, d, startX, startY,
        )
        var hvx = 0f
        var hvy = 0f
        var hasHint = false
        var wLock = false
        var wBrk = false
        var wBrkParent = false
        var wBrkSibOrRear = false
        var wBrkOther = false
        var g05StraddleWBrk = false
        var g05AfterInitWBrk = false
        var g05AfterOtherWBrk = false
        var minGIn = 1f
        var minGAll = 1f
        var cumLat = 0f
        var rawLen = 0f
        var astLen = 0f
        var rawEntered = false

        predictor.reset()
        predictor.onStrokeStart()
        while (s < 1f && step < MAX_STEPS) {
            step++
            val vCur = c.speedAt(s)
            val remTime = (1f - s) * c.len / vCur
            val candDt = nomDt * rng.r(0.78f, 1.22f)
            val isLast = remTime <= candDt + 0.50f * nomDt
            val dt = if (isLast) remTime.coerceIn(0.0015f, 0.10f) else candDt
            val sPrev = s
            s = if (isLast) 1f else (s + (vCur * dt) / c.len).coerceAtMost(1f)
            c.baseInto(s, uv)
            val bdx = uv[0] - bu
            val bdy = uv[1] - bv
            val bLen = hypot(bdx, bdy).coerceAtLeast(1e-5f)
            var ru = uv[0]
            var rv = uv[1]
            if (!isLast) {
                val env = minOf(1f, s / 0.10f) * minOf(1f, (1f - s) / 0.12f)
                val tu = bdx / bLen
                val tv = bdy / bLen
                val stepNom = vCur * nomDt
                val lonOff = draw(rng, useAlt, step + lonPh) * minOf(c.lonNoise * stepNom, 0.35f) * env
                val latOff = draw(rng, useAlt, step + latPh) * minOf(c.latNoise * stepNom, if (c.clearDp > 0f) 0.18f else 0.45f) * env
                ru += tu * lonOff - tv * latOff
                rv += tv * lonOff + tu * latOff
            }
            bu = uv[0]
            bv = uv[1]
            val rx = pxX(ru, rv)
            val ry = pxY(ru, rv)
            val rdx = rx - prevRawX
            val rdy = ry - prevRawY
            val mag = hypot(rdx, rdy)
            check(mag / d > 1e-3f) { "${c.label} step=$step: degenerate raw step" }
            if (c.clearDp > 0f) {
                val mx = 0.5f * (prevRawX + rx)
                val my = 0.5f * (prevRawY + ry)
                for (sr in rectsPx) {
                    check(sr.dist(rx, ry) / d >= c.clearDp && sr.dist(mx, my) / d >= c.clearDp) {
                        "${c.label} step=$step: clearance violated"
                    }
                }
            }
            if (intendedPx != null && intendedPx.contains(rx, ry)) rawEntered = true

            val ivx = (rdx / d) / dt
            val ivy = (rdy / d) / dt
            if (hasHint) {
                val a = 1f - exp(-dt / VEL_HINT_TAU_SEC)
                hvx += (ivx - hvx) * a
                hvy += (ivy - hvy) * a
            } else {
                hvx = ivx
                hvy = ivy
                hasHint = true
            }
            val dirX = rdx / mag
            val dirY = rdy / mag
            val inBefore = intendedPx != null && intendedPx.contains(x, y)

            predictor.step(x, y, rdx, rdy, hvx, hvy, dt, d, snap, tremorConfidence = 0f, out = out)

            check(out.dx.isFinite() && out.dy.isFinite() && out.gainApplied.isFinite() && out.confidence.isFinite() && predictor.terminalLockBoost.isFinite()) {
                "${c.label} step=$step: non-finite output"
            }
            check(out.lockedIndex in -1 until snap.count && out.gainApplied in 0.379f..1.001f && out.confidence in -0.001f..1.001f) {
                "${c.label} step=$step: output range violation"
            }
            if (out.lockedIndex == -1) {
                check(abs(out.gainApplied - 1f) <= 1e-4f && !out.insideLocked && out.confidence <= 1e-4f) {
                    "${c.label} step=$step: unlocked must pass through"
                }
            }
            val fwd = out.dx * dirX + out.dy * dirY
            val oMag = hypot(out.dx, out.dy)
            check(fwd >= -1e-4f && fwd <= mag + 1e-3f && oMag <= mag + 1e-3f) {
                "${c.label} step=$step: motion bound violation fwd=$fwd oMag=$oMag mag=$mag"
            }

            x += out.dx
            y += out.dy
            check(x.isFinite() && y.isFinite()) { "${c.label} step=$step: non-finite cursor" }
            autoRun.step(rdx, rdy, dirX, dirY, hvx, hvy, dt, 0.5f * (sPrev + s))
            cumLat += abs(out.dx * (-dirY) + out.dy * dirX) / d
            rawLen += mag / d
            astLen += oMag / d
            minGAll = minOf(minGAll, out.gainApplied)
            if (out.lockedIndex >= 0) {
                val ok = intendedPx != null && intendedPx.matches(snap, out.lockedIndex)
                val exempt = initialPx != null && 0.5f * (sPrev + s) <= c.switchS && initialPx.matches(snap, out.lockedIndex)
                if (ok) {
                    if (inBefore && out.insideLocked) minGIn = minOf(minGIn, out.gainApplied)
                } else if (!exempt) {
                    wLock = true
                    if (out.gainApplied < 0.96f) {
                        wBrk = true
                        if (g10Sub.isNotEmpty()) {
                            when {
                                nestedParentPx != null && nestedParentPx.matches(snap, out.lockedIndex) -> wBrkParent = true
                                g10RearOrSibPx != null && g10RearOrSibPx.matches(snap, out.lockedIndex) -> wBrkSibOrRear = true
                                else -> wBrkOther = true
                            }
                        }
                        if (initialPx != null) {
                            val straddle = sPrev <= c.switchS && s > c.switchS
                            if (straddle) {
                                g05StraddleWBrk = true
                            } else if (initialPx.matches(snap, out.lockedIndex)) {
                                g05AfterInitWBrk = true
                            } else {
                                g05AfterOtherWBrk = true
                            }
                        }
                    }
                }
            }
            prevRawX = rx
            prevRawY = ry
        }
        predictor.onStrokeEnd()
        autoOut.add(autoRun.finish(prevRawX, prevRawY))
        check(s >= 1f && astLen <= rawLen + 0.05f) { "${c.label}: incomplete or over-traveled ($s, $astLen > $rawLen)" }

        when (c.rule) {
            EndRule.INSIDE -> check(intendedPx!!.contains(prevRawX, prevRawY)) { "${c.label}: rawEnd missed intended" }
            EndRule.MISS, EndRule.OVERSHOOT -> {
                check(rectsPx.none { it.contains(prevRawX, prevRawY) }) { "${c.label}: rawEnd inside rect" }
                if (c.rule == EndRule.OVERSHOOT) check(rawEntered) { "${c.label}: overshoot never entered intended" }
                val di = intendedPx!!.dist(prevRawX, prevRawY)
                val dn = rectsPx.filter { it != intendedPx }.minOf { it.dist(prevRawX, prevRawY) }
                check(di < dn - 0.1f * d) { "${c.label}: ambiguous endpoint ($di vs $dn)" }
            }
            EndRule.NEG_CLEAR, EndRule.NEG_PASS -> {
                check(rectsPx.minOf { it.dist(startX, startY) } / d >= 25f && rectsPx.minOf { it.dist(prevRawX, prevRawY) } / d >= 25f) {
                    "${c.label}: negative endpoint too close to rect"
                }
            }
        }
        val rawHit = intendedPx != null && intendedPx.contains(prevRawX, prevRawY)
        val hit = intendedPx != null && intendedPx.contains(x, y)
        return Res(
            hit, rawHit, intendedPx != null && minGIn <= c.brakeMax, wLock, wBrk,
            intendedPx == null && cumLat > 0.25f, cumLat, minGIn, minGAll,
            g10Sub, wBrkParent, wBrkSibOrRear, wBrkOther,
            g05StraddleWBrk, g05AfterInitWBrk, g05AfterOtherWBrk,
        )
    }

    private fun printPos(tag: String, id: String, rs: List<Res>) {
        val n = rs.size
        println(
            "$tag [$id] n=$n hit=${pct(rs.count { it.hit }, n)} raw=${pct(rs.count { it.raw }, n)} " +
                "help=${pct(rs.count { !it.raw && it.hit }, n)} harm=${pct(rs.count { it.raw && !it.hit }, n)} " +
                "brk=${pct(rs.count { it.brk }, n)} wLock=${pct(rs.count { it.wLock }, n)} " +
                "wBrk=${pct(rs.count { it.wBrk }, n)} attr=- avgLat=${f2(mean(rs) { it.lat })} avgMinG=${f3(mean(rs) { it.minGIn })}",
        )
    }

    private fun printAuto(tag: String, id: String, rs: List<AutoRes>, neg: Boolean) {
        val n = rs.size
        val pos = if (neg) "hit=- raw=- help=- harm=-" else "hit=${pct(rs.count { it.hit }, n)} " +
            "raw=${pct(rs.count { it.raw }, n)} help=${pct(rs.count { !it.raw && it.hit }, n)} harm=${pct(rs.count { it.raw && !it.hit }, n)}"
        val attr = if (neg) pct(rs.count { it.attr }, n) else "-"
        val avgLat = if (rs.isEmpty()) 0f else (rs.sumOf { it.lat.toDouble() } / n).toFloat()
        println("$tag [$id] n=$n $pos wLock=${pct(rs.count { it.wLock }, n)} attr=$attr avgLat=${f2(avgLat)}")
    }

    private fun printNeg(tag: String, id: String, rs: List<Res>) {
        val n = rs.size
        println(
            "$tag [$id] n=$n hit=- raw=- help=- harm=- brk=- wLock=${pct(rs.count { it.wLock }, n)} " +
                "wBrk=${pct(rs.count { it.wBrk }, n)} attr=${pct(rs.count { it.attr }, n)} " +
                "avgLat=${f2(mean(rs) { it.lat })} worstG=${f3(rs.minOfOrNull { it.minGAll } ?: 1f)}",
        )
    }

    private fun addSide(rs: MutableList<Rect>, u0: Float, t: Rect, side: Float, gap: Float, rng: Random, maxW: Float = 40f) {
        val nw = rng.r(24f, maxOf(24f, maxW))
        val nh = rng.r(24f, 36f)
        val nv = if (side > 0f) t.v1 + gap else t.v0 - gap - nh
        rs.add(r(u0, nv, u0 + nw, nv + nh))
    }

    private fun addFlank(rs: MutableList<Rect>, u0: Float, halfV: Float, side: Float, gap: Float, rng: Random) {
        val nw = rng.r(24f, 40f)
        val nh = rng.r(24f, 36f)
        val nv = if (side > 0f) halfV + gap else -halfV - gap - nh
        rs.add(r(u0, nv, u0 + nw, nv + nh))
    }

    private fun draw(rng: Random, alt: Boolean, k: Int): Float {
        val g = (rng.nextGaussian().toFloat() / 2.5f).coerceIn(-1f, 1f)
        return if (alt) 0.55f * (if (k % 2 == 0) 1f else -1f) + 0.45f * g else g
    }

    private fun sides(rng: Random) = if (rng.nextBoolean()) listOf(rng.sign()) else listOf(1f, -1f)
    private fun r(u0: Float, v0: Float, u1: Float, v1: Float) = Rect(minOf(u0, u1), minOf(v0, v1), maxOf(u0, u1), maxOf(v0, v1))
    private fun centered(cu: Float, cv: Float, w: Float, h: Float) = r(cu - w * 0.5f, cv - h * 0.5f, cu + w * 0.5f, cv + h * 0.5f)
    private fun Random.r(lo: Float, hi: Float) = lo + nextFloat() * (hi - lo)
    private fun Random.i(lo: Int, hi: Int) = lo + nextInt(hi - lo + 1)
    private fun Random.sign() = if (nextBoolean()) 1f else -1f
    private fun mean(rs: List<Res>, f: (Res) -> Float) = if (rs.isEmpty()) 0f else (rs.sumOf { f(it).toDouble() } / rs.size).toFloat()
    private fun pct(num: Int, den: Int) = String.format(Locale.US, "%d/%d(%.1f%%)", num, den, if (den == 0) 0.0 else num * 100.0 / den)
    private fun f2(v: Float) = String.format(Locale.US, "%.2f", v)
    private fun f3(v: Float) = String.format(Locale.US, "%.3f", v)
}
