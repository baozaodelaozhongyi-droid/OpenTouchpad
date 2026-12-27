package io.github.opentouchpad

import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Quantitative end-to-end pure-Kotlin regression tests for:
 * 1. Full 360-degree, arbitrary-speed terminal intent centering on the live `predictIntent` path
 *    (including diagonal off-center entries, >110 / >220 / >400 / >440 / >560 dp/s tiers, and
 *    strict negative rejection for steady passes, grazes, fly-outs, turns, competition, far range,
 *    post-centering micro-adjustments, stationary input, lift-no-jump, highlight-off, drag, disabled,
 *    and sensitivity scaling).
 * 2. Real personal habit learning (cold-start safety, measurable before/after centering difference,
 *    move -> lift -> tap workflow, bounded forgetting/decay, explicit clear vs temporary suspend,
 *    isolated backup-excluded prefs, zero MOVE disk writes, and anti-pollution guards).
 */
class TerminalIntentAndHabitTest {

    private val density = 2f
    private val auto = AssistSnapConfig.AUTOMATIC
    private val screenW = 1080
    private val screenH = 1920

    private fun dpRect(cxDp: Float, cyDp: Float, wDp: Float = 32f, hDp: Float = 32f, d: Float = density): SnapRect =
        SnapRect(
            left = ((cxDp - wDp * 0.5f) * d).toInt(),
            top = ((cyDp - hDp * 0.5f) * d).toInt(),
            right = ((cxDp + wDp * 0.5f) * d).toInt(),
            bottom = ((cyDp + hDp * 0.5f) * d).toInt(),
        )

    private data class StrokeResult(
        val finalX: Float,
        val finalY: Float,
        val rawEndX: Float,
        val rawEndY: Float,
        val finalDistCenterDp: Float,
        val rawDistCenterDp: Float,
        val lockedAny: Boolean,
        val minGain: Float,
        val maxLatDriftDp: Float,
        val firstPullFrame: Int,
        val centeredLatched: Boolean,
    )

    private fun runLinearDecelStroke(
        state: MutableSnapAssistState,
        snap: SnapTargetSnapshot,
        targetCenterXDp: Float,
        targetCenterYDp: Float,
        angleDeg: Double,
        travelDp: Float,
        vStartDp: Float,
        vEndDp: Float,
        perpOffsetDp: Float = 0f,
        fps: Int = 120,
        d: Float = density,
        config: AssistSnapConfig = auto,
        sensitivity: Float = SNAP_BASELINE_SENSITIVITY,
        startElapsedMs: Long = 1000L,
        endTouchAfter: Boolean = false,
        cruiseFraction: Float = 0f,
        extraStopAtCenter: Boolean = false,
        beginTouchFirst: Boolean = true,
    ): StrokeResult {
        val rad = angleDeg * PI / 180.0
        val ux = cos(rad).toFloat()
        val uy = sin(rad).toFloat()
        val px = -uy
        val py = ux
        val endRawXDp = targetCenterXDp + px * perpOffsetDp + if (extraStopAtCenter) 0f else 0f
        val endRawYDp = targetCenterYDp + py * perpOffsetDp
        val startRawXDp = endRawXDp - ux * travelDp
        val startRawYDp = endRawYDp - uy * travelDp
        var rawX = startRawXDp * d
        var rawY = startRawYDp * d
        var x = rawX
        var y = rawY
        val dt = 1f / fps
        val cruiseLen = travelDp * cruiseFraction.coerceIn(0f, 0.9f)
        val decelLen = (travelDp - cruiseLen).coerceAtLeast(0.01f)
        val cruiseDur = if (vStartDp > 0f) cruiseLen / vStartDp else 0f
        val decelDur = (2f * decelLen / (vStartDp + vEndDp).coerceAtLeast(1f)).coerceAtLeast(dt)
        val totalDur = cruiseDur + decelDur
        val decelAccel = (vStartDp - vEndDp) / decelDur

        if (beginTouchFirst) state.beginTouch()
        var t = 0f
        var frame = 0
        var lockedAny = false
        var minGain = 1f
        var maxLatDriftDp = 0f
        var firstPullFrame = -1
        var elapsed = startElapsedMs
        val maxFrames = ((totalDur / dt).toInt() + 2).coerceAtLeast(2)

        while (t < totalDur - 1e-5f && frame < maxFrames) {
            frame++
            val stepDt = minOf(dt, totalDur - t).coerceAtLeast(0.0015f)
            val tNext = t + stepDt
            fun distAt(time: Float): Float {
                if (time <= cruiseDur) return vStartDp * time
                val bt = time - cruiseDur
                return cruiseLen + vStartDp * bt - 0.5f * decelAccel * bt * bt
            }
            val s0 = distAt(t)
            val s1 = minOf(travelDp, distAt(tNext))
            val stepDp = (s1 - s0).coerceAtLeast(0f)
            val rdx = ux * stepDp * d
            val rdy = uy * stepDp * d
            val speedDp = stepDp / stepDt
            val prevX = x
            val prevY = y
            elapsed = startElapsedMs + (tNext * 1000f).toLong()
            val (adx, ady) = state.adjustStep(
                x = x,
                y = y,
                dx = rdx,
                dy = rdy,
                cursorSpeedDpPerSec = speedDp,
                ballisticsMultiplier = 1f,
                dtSec = stepDt,
                density = d,
                snapshot = snap,
                dragging = false,
                config = config,
                sensitivity = sensitivity,
                vxDpPerSec = ux * speedDp,
                vyDpPerSec = uy * speedDp,
                allowCenter = true,
                elapsedMs = elapsed,
            )
            assertTrue("Non-finite output at frame=$frame", adx.isFinite() && ady.isFinite())
            x = prevX + adx
            y = prevY + ady
            rawX += rdx
            rawY += rdy
            if (state.lockedTarget != null) lockedAny = true
            minGain = minOf(minGain, state.currentGain)
            val latDriftDp = abs((x - rawX) * px + (y - rawY) * py) / d
            maxLatDriftDp = maxOf(maxLatDriftDp, latDriftDp)
            if (firstPullFrame < 0 && hypot(adx - rdx * state.currentGain, ady - rdy * state.currentGain) > 0.01f * d) {
                firstPullFrame = frame
            }
            t = tNext
        }
        val centeredLatched = state.centeredTargetRect != null
        if (endTouchAfter) {
            state.endTouch(elapsedMs = elapsed)
        }
        val cxPx = targetCenterXDp * d
        val cyPx = targetCenterYDp * d
        return StrokeResult(
            finalX = x,
            finalY = y,
            rawEndX = rawX,
            rawEndY = rawY,
            finalDistCenterDp = hypot(x - cxPx, y - cyPx) / d,
            rawDistCenterDp = hypot(rawX - cxPx, rawY - cyPx) / d,
            lockedAny = lockedAny,
            minGain = minGain,
            maxLatDriftDp = maxLatDriftDp,
            firstPullFrame = firstPullFrame,
            centeredLatched = centeredLatched,
        )
    }

    private fun trainHabit(
        state: MutableSnapAssistState,
        snap: SnapTargetSnapshot,
        targetCenterXDp: Float,
        targetCenterYDp: Float,
        vStartDp: Float,
        vEndDp: Float,
        travelDp: Float,
        trials: Int,
        wallStartMs: Long = 1_700_000_000_000L,
    ) {
        var elapsed = 5_000L
        repeat(trials) { idx ->
            val res = runLinearDecelStroke(
                state = state,
                snap = snap,
                targetCenterXDp = targetCenterXDp,
                targetCenterYDp = targetCenterYDp,
                angleDeg = 35.0 + (idx % 4) * 90.0,
                travelDp = travelDp,
                vStartDp = vStartDp,
                vEndDp = vEndDp,
                perpOffsetDp = 0f,
                startElapsedMs = elapsed,
                endTouchAfter = true,
            )
            elapsed += 1200L
            // Simulate separate tap stroke after lift (move -> lift -> tap)
            state.beginTouch()
            state.endTouch(elapsedMs = elapsed)
            val click = state.resolveClickPoint(
                x = res.finalX,
                y = res.finalY,
                density = density,
                snapshot = snap,
                config = auto,
                elapsedMs = elapsed,
                wallClockMs = wallStartMs + idx * 60_000L,
            )
            assertFalse("Training click must land inside target without edge rescue", click.wasEdgeSnapped)
            elapsed += 800L
        }
    }

    @Test
    fun full360DegreeDiagonalOffCenterApproachesAchieveRealExtraCentering() {
        val cx = 240f
        val cy = 360f
        val btn = dpRect(cx, cy, 32f, 32f)
        val snap = buildSnapTargetSnapshot(listOf(btn), density, screenW, screenH)
        val angles = List(16) { it * 22.5 } // full 360 degrees incl. cardinals + diagonals + obliques

        var improvedCount = 0
        var maxFinalErr = 0f
        for (angle in angles) {
            for (side in listOf(-1f, 1f)) {
                val state = MutableSnapAssistState(predictIntent = true)
                val res = runLinearDecelStroke(
                    state = state,
                    snap = snap,
                    targetCenterXDp = cx,
                    targetCenterYDp = cy,
                    angleDeg = angle,
                    travelDp = 140f,
                    vStartDp = 500f,
                    vEndDp = 30f,
                    perpOffsetDp = side * 8f,
                )
                assertTrue(
                    "Angle=$angle side=$side must lock and center (finalErr=${res.finalDistCenterDp} rawErr=${res.rawDistCenterDp})",
                    res.lockedAny && res.finalDistCenterDp < res.rawDistCenterDp - 2.0f,
                )
                assertTrue(
                    "Angle=$angle side=$side must stay strictly inside target",
                    btn.contains(res.finalX, res.finalY),
                )
                assertTrue(
                    "Angle=$angle side=$side must visibly beat raw endpoint (${res.finalDistCenterDp} vs ${res.rawDistCenterDp})",
                    res.finalDistCenterDp < 4.5f,
                )
                improvedCount++
                maxFinalErr = maxOf(maxFinalErr, res.finalDistCenterDp)
            }
        }
        assertEquals(32, improvedCount)
        assertTrue("All 32 full-circle diagonal runs must finish close to center, worst=$maxFinalErr", maxFinalErr < 4.5f)
    }

    @Test
    fun speedTiersAbove110_220_400_440_560CenterOnStrongEvidenceAndRejectSteadyCruise() {
        val cx = 240f
        val cy = 360f
        val btn = dpRect(cx, cy, 32f, 32f)
        val snap = buildSnapTargetSnapshot(listOf(btn), density, screenW, screenH)

        // Positive strong-evidence tiers spanning old 110, 220, 400, 440, 560 dp/s barriers.
        data class PosTier(val label: String, val travelDp: Float, val v0: Float, val v1: Float, val angle: Double)
        val tiers = listOf(
            PosTier("mid_160_to_30", 85f, 160f, 30f, 30.0),
            PosTier("brisk_280_to_30", 110f, 280f, 30f, 135.0),
            PosTier("fast_430_to_30", 130f, 430f, 30f, 225.0),
            PosTier("very_fast_520_to_30", 140f, 520f, 30f, 315.0),
            PosTier("ultra_fast_720_to_30", 165f, 720f, 30f, 45.0),
        )
        for (tier in tiers) {
            val state = MutableSnapAssistState(predictIntent = true)
            val res = runLinearDecelStroke(
                state = state,
                snap = snap,
                targetCenterXDp = cx,
                targetCenterYDp = cy,
                angleDeg = tier.angle,
                travelDp = tier.travelDp,
                vStartDp = tier.v0,
                vEndDp = tier.v1,
                perpOffsetDp = 7.5f,
            )
            assertTrue(
                "${tier.label} must produce real extra centering beyond raw (raw=${res.rawDistCenterDp} final=${res.finalDistCenterDp})",
                res.finalDistCenterDp < res.rawDistCenterDp - 2.0f && res.finalDistCenterDp < 4.5f,
            )
            assertTrue("${tier.label} must land inside target", btn.contains(res.finalX, res.finalY))
        }

        // Control: identical speeds as steady constant-velocity pass-throughs must NOT lock, brake, or pull.
        for (speed in listOf(130f, 240f, 420f, 480f, 650f)) {
            val state = MutableSnapAssistState(predictIntent = true)
            val res = runLinearDecelStroke(
                state = state,
                snap = snap,
                targetCenterXDp = cx,
                targetCenterYDp = cy,
                angleDeg = 45.0,
                travelDp = 160f,
                vStartDp = speed,
                vEndDp = speed,
                perpOffsetDp = 6f,
            )
            assertFalse("Steady pass at $speed dp/s must not lock", res.lockedAny)
            assertEquals("Steady pass at $speed dp/s must keep gain 1.0", 1f, res.minGain, 0.0001f)
            assertTrue("Steady pass at $speed dp/s must have near-zero lateral drift (${res.maxLatDriftDp})", res.maxLatDriftDp < 0.05f)
        }
    }

    @Test
    fun strongEvidenceStartsEarlyBoundedPullWithoutWaiting32msAfterEntry() {
        val cx = 240f
        val cy = 360f
        val btn = dpRect(cx, cy, 32f, 32f)
        val snap = buildSnapTargetSnapshot(listOf(btn), density, screenW, screenH)
        val state = MutableSnapAssistState(predictIntent = true)
        val dt = 1f / 120f
        val ux = cos(45.0 * PI / 180.0).toFloat()
        val uy = sin(45.0 * PI / 180.0).toFloat()
        val px = -uy
        val py = ux

        // Cruise 100dp at 460 dp/s, then brake rapidly inside target for only 20ms (< 32ms old confirm wait)
        var rawX = (cx + px * 8f - ux * 130f) * density
        var rawY = (cy + py * 8f - uy * 130f) * density
        var x = rawX
        var y = rawY
        val totalTravel = 130f
        val v0 = 560f
        val v1 = 60f
        val decelDur = 2f * totalTravel / (v0 + v1)
        val decelA = (v0 - v1) / decelDur
        var t = 0f
        var framesInside = 0
        var pulledWithin20msInside = false
        state.beginTouch()
        while (t < decelDur) {
            val stepDt = minOf(dt, decelDur - t).coerceAtLeast(0.0015f)
            val tNext = t + stepDt
            val s0 = v0 * t - 0.5f * decelA * t * t
            val s1 = v0 * tNext - 0.5f * decelA * tNext * tNext
            val stepDp = (s1 - s0).coerceAtLeast(0f)
            val rdx = ux * stepDp * density
            val rdy = uy * stepDp * density
            val speedDp = stepDp / stepDt
            val wasInside = btn.contains(x, y)
            val (adx, ady) = state.adjustStep(
                x, y, rdx, rdy, speedDp, 1f, stepDt, density, snap, false, auto,
                vxDpPerSec = ux * speedDp, vyDpPerSec = uy * speedDp, allowCenter = true,
            )
            val latDelta = abs((adx - rdx * state.currentGain) * px + (ady - rdy * state.currentGain) * py) / density
            if (wasInside) {
                framesInside++
                if (framesInside <= 2 && latDelta > 0.02f) {
                    pulledWithin20msInside = true
                }
            }
            x += adx
            y += ady
            rawX += rdx
            rawY += rdy
            t = tNext
        }
        assertTrue(
            "Strong terminal evidence must begin bounded pull within first 2 frames (< 20ms) of entry",
            pulledWithin20msInside,
        )
    }

    @Test
    fun negativesRejectGrazeFlyOutSharpTurnCompetitionFarRangePostCenterAndStationary() {
        val cx = 240f
        val cy = 360f
        val btn = dpRect(cx, cy, 32f, 32f)
        val snap = buildSnapTargetSnapshot(listOf(btn), density, screenW, screenH)

        // 1. Parallel diagonal graze 5dp outside target while decelerating.
        run {
            val state = MutableSnapAssistState(predictIntent = true)
            val res = runLinearDecelStroke(
                state, snap, cx, cy, angleDeg = 45.0, travelDp = 130f,
                vStartDp = 420f, vEndDp = 40f, perpOffsetDp = 28f,
            )
            assertFalse("Decelerating parallel graze must not lock", res.lockedAny)
            assertTrue("Decelerating parallel graze must have zero drift (${res.maxLatDriftDp})", res.maxLatDriftDp < 0.05f)
        }

        // 2. High-speed fly-out / braking past target to stop 80dp downstream.
        run {
            val state = MutableSnapAssistState(predictIntent = true)
            val res = runLinearDecelStroke(
                state, snap, targetCenterXDp = cx + 80f, targetCenterYDp = cy,
                angleDeg = 0.0, travelDp = 200f, vStartDp = 560f, vEndDp = 40f, perpOffsetDp = 6f,
            )
            assertTrue("Braking past target to stop 80dp downstream must not get pulled onto button", res.rawEndX > btn.right)
            assertTrue("Cursor must finish well past the crossed button", res.finalX > btn.right + 40f * density)
        }

        // 3. Sudden orthogonal turn during deceleration releases lock immediately.
        run {
            val state = MutableSnapAssistState(predictIntent = true)
            val dt = 1f / 120f
            var x = (cx - 100f) * density
            var y = cy * density
            state.beginTouch()
            for (i in 0 until 24) {
                val speed = 420f - i * 10f
                val (dx, dy) = state.adjustStep(x, y, speed * dt * density, 0f, speed, 1f, dt, density, snap, false, auto, vxDpPerSec = speed, vyDpPerSec = 0f)
                x += dx
                y += dy
            }
            val turnStep = -200f * dt * density
            val (tdx, tdy) = state.adjustStep(x, y, 0f, turnStep, 200f, 1f, dt, density, snap, false, auto, vxDpPerSec = 0f, vyDpPerSec = -200f)
            assertNull("Sudden orthogonal turn must clear lock", state.lockedTarget)
            assertEquals("Sudden orthogonal turn must pass freely X", 0f, tdx, 0.0001f)
            assertEquals("Sudden orthogonal turn must pass freely Y", turnStep, tdy, 0.0001f)
        }

        // 4. Competing tight twin buttons straddled along the stopping midline abstain from wrong pull.
        run {
            val topBtn = dpRect(cx, cy - 20f, 32f, 32f)
            val botBtn = dpRect(cx, cy + 20f, 32f, 32f)
            val pairSnap = buildSnapTargetSnapshot(listOf(topBtn, botBtn), density, screenW, screenH)
            val state = MutableSnapAssistState(predictIntent = true)
            val res = runLinearDecelStroke(
                state, pairSnap, cx, cy, angleDeg = 0.0, travelDp = 120f,
                vStartDp = 360f, vEndDp = 40f, perpOffsetDp = 0f,
            )
            assertFalse("Straddling gap between competing targets must not lock", res.lockedAny)
            assertTrue("Straddling competing targets must not pull sideways (${res.maxLatDriftDp})", res.maxLatDriftDp < 0.1f)
        }

        // 5. Post-centering micro-adjustment stays free, stationary never pulls, lift never jumps,
        //    disabled/drag stay 1:1, and showHighlight=false produces identical motion.
        run {
            val state = MutableSnapAssistState(predictIntent = true)
            val first = runLinearDecelStroke(
                state, snap, cx, cy, angleDeg = 45.0, travelDp = 130f,
                vStartDp = 460f, vEndDp = 30f, perpOffsetDp = 7f,
            )
            assertTrue("Precondition: strong run centers near target", first.finalDistCenterDp < 4f)
            val stationary = state.adjustStep(first.finalX, first.finalY, 0f, 0f, 0f, 1f, 0.016f, density, snap, false, auto)
            assertEquals(0f to 0f, stationary)
            state.endTouch()
            assertNull("Lift must never trigger release jump", state.resolveReleaseSnapPoint(first.finalX, first.finalY, density, snap, auto))

            // Post-centering nudge inside same target when centeredTargetRect is latched must not re-center.
            if (state.centeredTargetRect == btn) {
                val nudge = state.adjustStep(btn.centerX, btn.centerY, 1.5f * density, 0f, 60f, 1f, 0.016f, density, snap, false, auto, vxDpPerSec = 60f, vyDpPerSec = 0f)
                assertTrue("Micro-adjustment after centering must move forward freely", nudge.first > 0.5f * density)
            }

            // Disabled & dragging pass through 1:1.
            val off = AssistSnapConfig.fromSettings(0, 0, 0)
            val offState = MutableSnapAssistState(predictIntent = true)
            val offRes = runLinearDecelStroke(offState, snap, cx, cy, 45.0, 140f, 500f, 30f, perpOffsetDp = 8f, config = off)
            assertEquals(offRes.rawEndX, offRes.finalX, 0.001f)
            assertEquals(offRes.rawEndY, offRes.finalY, 0.001f)
            assertFalse(offRes.lockedAny)

            val dragState = MutableSnapAssistState(predictIntent = true)
            val dStep = dragState.adjustStep(btn.left + 4f, btn.centerY, 5f * density, 0f, 200f, 1f, 0.016f, density, snap, dragging = true, config = auto)
            assertEquals(5f * density to 0f, dStep)

            // Hidden highlight matches visible highlight identically.
            val visState = MutableSnapAssistState(predictIntent = true)
            val hidState = MutableSnapAssistState(predictIntent = true)
            val visRes = runLinearDecelStroke(visState, snap, cx, cy, 37.0, 140f, 500f, 30f, perpOffsetDp = 7f, config = auto)
            val hidRes = runLinearDecelStroke(hidState, snap, cx, cy, 37.0, 140f, 500f, 30f, perpOffsetDp = 7f, config = auto.copy(showHighlight = false))
            assertEquals(visRes.finalX, hidRes.finalX, 0.0001f)
            assertEquals(visRes.finalY, hidRes.finalY, 0.0001f)
            assertNull(hidState.highlightedTarget)
        }
    }

    @Test
    fun personalHabitLearningChangesActualCenteringSupportsMoveLiftTapAndResetsCleanly() {
        val cx = 240f
        val cy = 360f
        val btn = dpRect(cx, cy, 32f, 32f)
        val snap = buildSnapTargetSnapshot(listOf(btn), density, screenW, screenH)

        // 1. Cold start must be strictly neutral.
        val cold = MutableSnapAssistState(predictIntent = true)
        assertTrue(cold.habitSnapshot().isEmpty)

        // 2. Train fast/hard-braking user vs slow/gentle user via real move -> lift -> tap feedback.
        val fastUser = MutableSnapAssistState(predictIntent = true)
        trainHabit(fastUser, snap, cx, cy, vStartDp = 580f, vEndDp = 40f, travelDp = 140f, trials = 10)
        val slowUser = MutableSnapAssistState(predictIntent = true)
        trainHabit(slowUser, snap, cx, cy, vStartDp = 90f, vEndDp = 25f, travelDp = 40f, trials = 10)

        assertTrue("Fast training must learn positive speed habit (${fastUser.habitSnapshot()})", fastUser.habitSnapshot().speedHabit > 0.25f)
        assertTrue("Fast training must learn positive brake habit (${fastUser.habitSnapshot()})", fastUser.habitSnapshot().brakeHabit > 0.25f)
        assertTrue("Slow training must learn negative speed habit (${slowUser.habitSnapshot()})", slowUser.habitSnapshot().speedHabit < -0.25f)
        assertTrue("Slow training must learn negative brake habit (${slowUser.habitSnapshot()})", slowUser.habitSnapshot().brakeHabit < -0.25f)

        // 3. Compare identical test landing across fast-learned, cold-start, and slow-learned states.
        val evalFast = runLinearDecelStroke(fastUser, snap, cx, cy, 45.0, 120f, 440f, 60f, perpOffsetDp = 9f)
        val evalCold = runLinearDecelStroke(cold, snap, cx, cy, 45.0, 120f, 440f, 60f, perpOffsetDp = 9f)
        val evalSlow = runLinearDecelStroke(slowUser, snap, cx, cy, 45.0, 120f, 440f, 60f, perpOffsetDp = 9f)

        assertTrue(
            "Fast-learned user must center more strongly than slow-learned user (fast=${evalFast.finalDistCenterDp} cold=${evalCold.finalDistCenterDp} slow=${evalSlow.finalDistCenterDp})",
            evalFast.finalDistCenterDp < evalCold.finalDistCenterDp &&
                evalCold.finalDistCenterDp < evalSlow.finalDistCenterDp,
        )

        // 4. Persistence round-trip via isolated SharedPreferences double + temporary suspend preserves habits.
        val fakeSp = StrictFakeSharedPreferences()
        val prefsStore = SnapHabitPrefs(fakeSp)
        assertTrue(fastUser.consumeHabitDirty())
        assertFalse(fastUser.consumeHabitDirty())
        prefsStore.save(fastUser.habitSnapshot())
        assertEquals(setOf("v", "n", "s", "d", "t"), fakeSp.snapshot().keys)

        // Temporary reset (screen off / suspend / invalidation) must NOT wipe learned habits.
        fastUser.reset()
        fastUser.clearPendingHabit()
        assertTrue("Temporary reset must keep learned habit count", fastUser.habitSnapshot().sampleCount > 5f)

        // Reload into a fresh state and verify identical learned values.
        val reloaded = MutableSnapAssistState(predictIntent = true)
        reloaded.loadSnapHabit(prefsStore.load(), nowWallMs = 1_700_000_000_000L + 10 * 60_000L)
        assertEquals(fastUser.habitSnapshot().speedHabit, reloaded.habitSnapshot().speedHabit, 0.001f)
        assertEquals(fastUser.habitSnapshot().brakeHabit, reloaded.habitSnapshot().brakeHabit, 0.001f)

        // 5. Explicit snap-disable clear wipes both memory and prefs.
        reloaded.clearSnapHabit()
        prefsStore.clearIfNotEmpty()
        assertTrue(reloaded.habitSnapshot().isEmpty)
        assertTrue(fakeSp.snapshot().isEmpty())
    }

    @Test
    fun habitLearnerForgetsOverTimeAndRejectsAllPollutionVectors() {
        val cx = 240f
        val cy = 360f
        val btn = dpRect(cx, cy, 32f, 32f)
        val snap = buildSnapTargetSnapshot(listOf(btn), density, screenW, screenH)
        val learner = SnapHabitLearner()
        val baseWall = 1_700_000_000_000L

        // Helper for move -> lift -> tap
        fun feedMove(strokeId: Long, targetSnap: SnapTargetSnapshot = snap, rawInside: Boolean = true, liftMs: Long = 1000L, lastMoveMs: Long = 900L, travelDp: Float = 90f, speed: Float = 260f, decel: Float = 900f) {
            learner.onMoveStrokeEnded(
                strokeId = strokeId,
                snapshot = targetSnap,
                target = targetSnap.smallTargets.first(),
                liftCursorX = btn.centerX,
                liftCursorY = btn.centerY,
                rawEndedInside = rawInside,
                travelDp = travelDp,
                finishSpeedDp = speed,
                finishDecelDpPerSec2 = decel,
                sensScale = 1f,
                elapsedMs = liftMs,
                lastMoveElapsedMs = lastMoveMs,
                canRecord = true,
            )
        }

        // Duplicate click on the same stroke learns at most once.
        feedMove(strokeId = 1L)
        assertTrue(learner.confirmExplicitClick(snap, snap.smallTargets.first(), false, btn.centerX, btn.centerY, density, 1200L, baseWall, 2L, false, 0f, 0f, 0f, 1f, -1L))
        assertEquals(1f, learner.sampleCount, 0.001f)
        assertFalse("Duplicate click must not learn twice", learner.confirmExplicitClick(snap, snap.smallTargets.first(), false, btn.centerX, btn.centerY, density, 1250L, baseWall, 3L, false, 0f, 0f, 0f, 1f, -1L))
        assertEquals(1f, learner.sampleCount, 0.001f)

        // Stale click past 2500ms window rejected.
        feedMove(strokeId = 4L, liftMs = 2000L, lastMoveMs = 1900L)
        assertFalse("Stale click must be rejected", learner.confirmExplicitClick(snap, snap.smallTargets.first(), false, btn.centerX, btn.centerY, density, 5000L, baseWall, 5L, false, 0f, 0f, 0f, 1f, -1L))
        assertEquals(1f, learner.sampleCount, 0.001f)

        // Edge-rescued click rejected.
        feedMove(strokeId = 6L, liftMs = 6000L, lastMoveMs = 5900L)
        assertFalse("Mis-rescued edge click must be rejected", learner.confirmExplicitClick(snap, snap.smallTargets.first(), true, btn.left - 2f, btn.centerY, density, 6200L, baseWall, 7L, false, 0f, 0f, 0f, 1f, -1L))
        assertEquals(1f, learner.sampleCount, 0.001f)

        // Self-suctioned click (raw missed target) rejected.
        feedMove(strokeId = 8L, rawInside = false, liftMs = 7000L, lastMoveMs = 6900L)
        assertFalse("Self-suctioned click must be rejected", learner.confirmExplicitClick(snap, snap.smallTargets.first(), false, btn.centerX, btn.centerY, density, 7200L, baseWall, 9L, false, 0f, 0f, 0f, 1f, -1L))
        assertEquals(1f, learner.sampleCount, 0.001f)

        // Target / snapshot change rejected.
        val otherSnap = buildSnapTargetSnapshot(listOf(dpRect(cx + 80f, cy, 32f, 32f)), density, screenW, screenH)
        feedMove(strokeId = 10L, targetSnap = snap, liftMs = 8000L, lastMoveMs = 7900L)
        assertFalse("Snapshot change must reject pending feedback", learner.confirmExplicitClick(otherSnap, otherSnap.smallTargets.first(), false, btn.centerX, btn.centerY, density, 8200L, baseWall, 11L, false, 0f, 0f, 0f, 1f, -1L))
        assertEquals(1f, learner.sampleCount, 0.001f)

        // Tiny move (< 10dp) rejected.
        feedMove(strokeId = 12L, travelDp = 4f, liftMs = 9000L, lastMoveMs = 8900L)
        assertFalse("Short nudge must not pollute finishing habit", learner.confirmExplicitClick(snap, snap.smallTargets.first(), false, btn.centerX, btn.centerY, density, 9200L, baseWall, 13L, false, 0f, 0f, 0f, 1f, -1L))
        assertEquals(1f, learner.sampleCount, 0.001f)

        // Forgetting: 14 days half-life halves count and habits; >60 days resets to cold start.
        val saved = learner.snapshot()
        val halfLifeReload = SnapHabitLearner().apply { load(saved, nowWallMs = baseWall + 14L * 86_400_000L) }
        assertEquals(saved.sampleCount * 0.5f, halfLifeReload.sampleCount, 0.05f)
        assertEquals(saved.speedHabit * 0.5f, halfLifeReload.speedHabit, 0.05f)

        val expiredReload = SnapHabitLearner().apply { load(saved, nowWallMs = baseWall + 65L * 86_400_000L) }
        assertTrue("Expired stats must decay back to safe cold start", expiredReload.snapshot().isEmpty)
        assertEquals(1f, expiredReload.modifiers.centerPullScale, 0f)
    }

    @Test
    fun habitPrefsAreExcludedFromBackupAndExportConfig() {
        assertFalse(
            "Habit prefs keys must never be in portable config export",
            ConfigBackupCodec.isPortableKey(SnapHabitPrefs.PREFS_NAME),
        )
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (dir != null && !File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile
        val root = checkNotNull(dir)
        val backupXml = File(root, "app/src/main/res/xml/backup_rules.xml").readText()
        val extractXml = File(root, "app/src/main/res/xml/data_extraction_rules.xml").readText()
        assertTrue(backupXml.contains("""<exclude domain="sharedpref" path="${SnapHabitPrefs.PREFS_FILE}" />"""))
        assertEquals(
            2,
            Regex("""<exclude\s+domain="sharedpref"\s+path="${Regex.escape(SnapHabitPrefs.PREFS_FILE)}"\s*/>""")
                .findAll(extractXml).count(),
        )
    }
}
