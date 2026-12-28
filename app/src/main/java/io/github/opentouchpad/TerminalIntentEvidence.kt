package io.github.opentouchpad

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure-Kotlin, zero-allocation terminal stopping-intent evaluator operating strictly on
 * raw unassisted pointer displacement.
 *
 * Complements the conservative [TargetIntentPredictor] base path by evaluating full 360-degree,
 * arbitrary-speed decelerating landings whose predicted stopping point lies inside an unambiguous
 * eligible leaf target. Steady pass-throughs, edge grazes, curves, sudden turns, far approaches,
 * and post-centering micro-adjustments yield zero evidence.
 */
internal class TerminalIntentTracker {
    var lockedIndex: Int = -1
        private set
    var evidence: Float = 0f
        private set
    var confidence: Float = 0f
        private set
    var homing: Float = 0f
        private set
    var retention: Float = 1f
        private set
    var stability: Float = 1f
        private set
    var insideLocked: Boolean = false
        private set
    var rawInsideLocked: Boolean = false
        private set
    var stopInsideWithMargin: Boolean = false
        private set
    var requiresDualAgreement: Boolean = false
        private set
    var isUnambiguous: Boolean = false
        private set
    var stopDistDp: Float = 0f
        private set
    var turnInstability: Float = 0f
        private set
    var hadSharpTurn: Boolean = false
        private set
    val recentlyTurned: Boolean
        get() = postTurnSec > 0f || turnInstability > 0.12f
    val approachDirX: Float
        get() = rawSlowDirX
    val approachDirY: Float
        get() = rawSlowDirY
    val rawSpeedDp: Float
        get() = rawFastSpeedDp
    val rawHeadingVol: Float
        get() = headingVol
    val rawHasDirection: Boolean
        get() = hasPrevDir
    val rawSteadyCruiseDistDp: Float
        get() = steadyCruiseDistDp
    val rawSteadyCruiseSec: Float
        get() = steadyCruiseSec
    val rawHasRecentDecel: Boolean
        get() = hasRecentDecel
    var rawX: Float = 0f
        private set
    var rawY: Float = 0f
        private set
    var rawTravelDp: Float = 0f
        private set
    var rawRecentSpeedDp: Float = 0f
        private set
    var rawRecentDecelDpPerSec2: Float = 0f
        private set
    var rawLastMoveElapsedMs: Long = -1L
        private set
    var hasRawAnchor: Boolean = false
        private set

    val terminalLockBoost: Float
        get() = if (lockedIndex >= 0 && insideLocked && evidence >= 0.35f) {
            smoothRamp(evidence, 0.35f, 0.85f) * homing * retention
        } else {
            0f
        }

    private var seenSnapshot: TargetRectSnapshot? = null
    private var seenGeneration: Int = -1
    private var lastAssistedX: Float = 0f
    private var lastAssistedY: Float = 0f
    private var hasPrevAssisted: Boolean = false

    private var rawFastSpeedDp: Float = 0f
    private var rawSlowSpeedDp: Float = 0f
    private var rawLongSpeedDp: Float = 0f
    private var rawPeakSpeedDp: Float = 0f
    private var rawSmoothedAccelDpPerSec2: Float = 0f
    private var hasPrevSpeed: Boolean = false
    private var decelDurationSec: Float = 0f

    private var rawFastDirX: Float = 0f
    private var rawFastDirY: Float = 0f
    private var rawSlowDirX: Float = 0f
    private var rawSlowDirY: Float = 0f
    private var rawLongDirX: Float = 0f
    private var rawLongDirY: Float = 0f
    private var headingVol: Float = 0f
    private var hasPrevDir: Boolean = false
    private var postTurnSec: Float = 0f
    private var steadyCruiseDistDp: Float = 0f
    private var steadyCruiseSec: Float = 0f
    private var decelEvidenceSec: Float = 0f
    private var hasRecentDecel: Boolean = false
    private var decelRefSpeedDp: Float = 0f
    private var steadyAfterDecelDistDp: Float = 0f
    private var steadyAfterDecelSec: Float = 0f

    private var lockDirX: Float = 0f
    private var lockDirY: Float = 0f
    private var hasLockDir: Boolean = false
    private var escapeTargetIdx: Int = -1
    private var escapeDirX: Float = 0f
    private var escapeDirY: Float = 0f
    private var escapeActive: Boolean = false
    private var escapeByTurn: Boolean = false
    private var escapeOutsideSec: Float = 0f
    private var outwardDurationSec: Float = 0f
    private var rayExitS: Float = 0f

    fun reset() {
        clearOutput()
        resetKinematics()
        clearEscape()
        hasRawAnchor = false
        hasPrevAssisted = false
        rawTravelDp = 0f
        rawRecentSpeedDp = 0f
        rawRecentDecelDpPerSec2 = 0f
        rawLastMoveElapsedMs = -1L
        postTurnSec = 0f
        hadSharpTurn = false
        seenSnapshot = null
        seenGeneration = -1
    }

    fun onStrokeStart() {
        clearOutput()
        resetKinematics()
        clearEscape()
        hasRawAnchor = false
        hasPrevAssisted = false
        rawTravelDp = 0f
        rawRecentSpeedDp = 0f
        rawRecentDecelDpPerSec2 = 0f
        rawLastMoveElapsedMs = -1L
        postTurnSec = 0f
        hadSharpTurn = false
    }

    fun onStrokeEnd() {
        clearOutput()
        resetKinematics()
        clearEscape()
        hasRawAnchor = false
        hasPrevAssisted = false
        postTurnSec = 0f
        hadSharpTurn = false
    }

    fun onStationary() {
        clearOutput()
    }

    fun notifyAssistedStepEnd(nextAssistedX: Float, nextAssistedY: Float) {
        if (nextAssistedX.isFinite() && nextAssistedY.isFinite()) {
            lastAssistedX = nextAssistedX
            lastAssistedY = nextAssistedY
            hasPrevAssisted = true
        } else {
            hasPrevAssisted = false
        }
    }

    private fun clearOutput() {
        lockedIndex = -1
        evidence = 0f
        confidence = 0f
        homing = 0f
        retention = 1f
        stability = 1f
        insideLocked = false
        rawInsideLocked = false
        stopInsideWithMargin = false
        requiresDualAgreement = false
        isUnambiguous = false
        stopDistDp = 0f
        turnInstability = 0f
        hasLockDir = false
    }

    private fun clearEscape() {
        escapeTargetIdx = -1
        escapeDirX = 0f
        escapeDirY = 0f
        escapeActive = false
        escapeByTurn = false
        escapeOutsideSec = 0f
        outwardDurationSec = 0f
    }

    private fun resetKinematics() {
        rawFastSpeedDp = 0f
        rawSlowSpeedDp = 0f
        rawLongSpeedDp = 0f
        rawPeakSpeedDp = 0f
        rawSmoothedAccelDpPerSec2 = 0f
        hasPrevSpeed = false
        decelDurationSec = 0f
        rawFastDirX = 0f
        rawFastDirY = 0f
        rawSlowDirX = 0f
        rawSlowDirY = 0f
        rawLongDirX = 0f
        rawLongDirY = 0f
        headingVol = 0f
        hasPrevDir = false
        turnInstability = 0f
        steadyCruiseDistDp = 0f
        steadyCruiseSec = 0f
        decelEvidenceSec = 0f
        hasRecentDecel = false
        decelRefSpeedDp = 0f
        steadyAfterDecelDistDp = 0f
        steadyAfterDecelSec = 0f
    }

    fun step(
        cursorX: Float,
        cursorY: Float,
        rawDxPx: Float,
        rawDyPx: Float,
        dtSec: Float,
        density: Float,
        sensScale: Float,
        snapshot: TargetRectSnapshot,
        snapTargets: List<SnapTarget>,
        basePredictor: TargetIntentPredictor,
        centeredTargetRect: SnapRect?,
        transitSuppression: Float,
        habit: SnapHabitModifiers,
        tremorConfidence: Float,
        elapsedMs: Long,
        enabled: Boolean,
    ) {
        if (!cursorX.isFinite() || !cursorY.isFinite() ||
            !rawDxPx.isFinite() || !rawDyPx.isFinite() ||
            snapshot.count <= 0 || snapTargets.isEmpty()
        ) {
            clearOutput()
            return
        }
        if (seenSnapshot !== snapshot || seenGeneration != snapshot.generation) {
            seenSnapshot = snapshot
            seenGeneration = snapshot.generation
            clearOutput()
            resetKinematics()
            clearEscape()
            hasRawAnchor = false
            hasPrevAssisted = false
            rawTravelDp = 0f
            rawRecentSpeedDp = 0f
            rawRecentDecelDpPerSec2 = 0f
            rawLastMoveElapsedMs = -1L
            postTurnSec = 0f
            hadSharpTurn = false
        }

        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val safeDt = if (dtSec.isFinite()) dtSec.coerceIn(0.0015f, 0.10f) else 0.016f
        val safeSens = if (sensScale.isFinite()) sensScale.coerceIn(1f, SNAP_MAX_SENSITIVITY_SPEED_SCALE) else 1f
        val safeTremor = if (tremorConfidence.isFinite()) tremorConfidence.coerceIn(0f, 1f) else 0f

        val stepMagPx = hypot(rawDxPx, rawDyPx)
        val rawStepDp = stepMagPx / safeDensity
        val instSpeedDp = rawStepDp / safeDt
        if (stepMagPx <= 1e-5f || instSpeedDp <= 0.5f) {
            clearOutput()
            return
        }

        // Resync unassisted virtual cursor on first sample or after external teleport/clamp.
        if (!hasRawAnchor ||
            (hasPrevAssisted && hypot(cursorX - lastAssistedX, cursorY - lastAssistedY) > RESYNC_THRESHOLD_DP * safeDensity)
        ) {
            rawX = cursorX
            rawY = cursorY
            hasRawAnchor = true
            resetKinematics()
            clearEscape()
            rawTravelDp = 0f
            rawRecentSpeedDp = instSpeedDp
            rawRecentDecelDpPerSec2 = 0f
            postTurnSec = 0f
            hadSharpTurn = false
        }
        rawX += rawDxPx
        rawY += rawDyPx
        rawTravelDp += rawStepDp
        if (elapsedMs >= 0L) rawLastMoveElapsedMs = elapsedMs

        val dirX = rawDxPx / stepMagPx
        val dirY = rawDyPx / stepMagPx

        updateSpeedKinematics(instSpeedDp, safeDt)
        updateEscapeLocation(safeDt, safeDensity, snapshot)

        postTurnSec = (postTurnSec - safeDt).coerceAtLeast(0f)
        // Sharp direction reversal immediately clears terminal evidence and latches turn-escape.
        if (checkSharpTurnOrEscape(dirX, dirY, instSpeedDp, safeTremor, safeDensity, snapshot)) {
            postTurnSec = POST_TURN_HOLD_SEC
            hadSharpTurn = true
            clearOutput()
            reseedKinematics(dirX, dirY, instSpeedDp)
            return
        }

        turnInstability = updateHeading(dirX, dirY, rawFastSpeedDp, safeDt)
        if (turnInstability >= POST_TURN_TRIGGER_VOL) {
            postTurnSec = maxOf(postTurnSec, CURVE_SETTLE_HOLD_SEC)
        }
        if (!enabled) {
            clearOutput()
            return
        }
        updateCruiseAndDecelMemory(rawStepDp, safeDt, turnInstability)

        val decelDpPerSec2 = (-rawSmoothedAccelDpPerSec2).coerceAtLeast(0f)
        val minDecel = maxOf(MIN_BASE_DECEL_DP_PER_SEC2 * safeSens, rawLongSpeedDp * 0.90f) *
            habit.decelThresholdScale
        val dropFromPeak = ((rawPeakSpeedDp - rawFastSpeedDp) / rawPeakSpeedDp.coerceAtLeast(1f)).coerceIn(0f, 1f)

        if (decelDpPerSec2 >= minDecel && rawFastSpeedDp < rawLongSpeedDp * 0.97f) {
            decelDurationSec = (decelDurationSec + safeDt).coerceAtMost(0.60f)
            if (decelDurationSec >= HABIT_MIN_DECEL_SEC && decelDpPerSec2 > rawRecentDecelDpPerSec2) {
                rawRecentDecelDpPerSec2 = decelDpPerSec2
            }
        } else if (rawSmoothedAccelDpPerSec2 > -minDecel * 0.35f || rawFastSpeedDp > rawSlowSpeedDp * 1.03f) {
            decelDurationSec = (decelDurationSec - safeDt * 4f).coerceAtLeast(0f)
        } else {
            decelDurationSec = (decelDurationSec - safeDt * 1.5f).coerceAtLeast(0f)
        }
        rawRecentDecelDpPerSec2 *= 1f - computeVrrEmaAlpha(safeDt, RECENT_DECEL_DECAY_TAU_SEC)

        updateEscapeProgress(dirX, dirY, rawFastSpeedDp, safeTremor, safeDt, snapshot)

        val confirmBaseSec = (if (rawFastSpeedDp > 260f) HIGH_SPEED_DECEL_CONFIRM_SEC else BASE_DECEL_CONFIRM_SEC) *
            habit.confirmTimeScale
        val decelConfirm = smoothRamp(decelDurationSec, confirmBaseSec * 0.45f, confirmBaseSec)
        val dropFactor = smoothRamp(dropFromPeak, DROP_FROM_PEAK_LOW, DROP_FROM_PEAK_HIGH)
        val decelRate = decelDpPerSec2 / rawFastSpeedDp.coerceAtLeast(40f)
        val rateFactor = smoothRamp(decelRate, DECEL_RATE_LOW, DECEL_RATE_HIGH)
        val straightness = 1f - smoothRamp(turnInstability, STRAIGHT_TURN_LOW, STRAIGHT_TURN_HIGH)
        val activeBrakeGate = if (rawFastSpeedDp > rawSlowSpeedDp * 1.05f) 0f else 1f
        val stopStrength = (decelConfirm * dropFactor * rateFactor * straightness * activeBrakeGate).coerceIn(0f, 1f)

        if (stopStrength < 0.08f || decelDpPerSec2 < 1f) {
            clearOutput()
            return
        }

        val vStop = (rawFastSpeedDp - minOf(decelDpPerSec2 * RAW_FAST_SPEED_TAU_SEC, rawFastSpeedDp * 0.25f))
            .coerceAtLeast(0f)
        val predStopDistDp = if (vStop <= TERMINAL_SPEED_DP) {
            0f
        } else {
            ((vStop * vStop - TERMINAL_SPEED_DP * TERMINAL_SPEED_DP) / (2f * decelDpPerSec2))
                .coerceIn(0f, MAX_STOP_DIST_DP)
        }
        val tStopSec = (vStop - TERMINAL_SPEED_DP).coerceAtLeast(0f) / decelDpPerSec2
        val timeFactor = 1f - smoothRamp(tStopSec, STOP_TIME_FULL_SEC, STOP_TIME_MAX_SEC)
        if (timeFactor < 0.05f) {
            clearOutput()
            return
        }

        stopDistDp = predStopDistDp
        val stopDistPx = predStopDistDp * safeDensity
        val stopX = rawX + rawSlowDirX * stopDistPx
        val stopY = rawY + rawSlowDirY * stopDistPx
        val rayLenPx = MAX_RAY_REACH_DP * safeDensity
        val neighborRayLenPx = maxOf(rayLenPx, stopDistPx + RAY_NEIGHBOR_EXTRA_DP * safeDensity)
        val count = snapshot.count.coerceAtMost(snapTargets.size)

        var bestIdx = -1
        var bestScore = 0f
        var secondScore = 0f
        var bestStopInside = false
        var bestStopInsideMargin = false
        var bestRawInside = false
        var bestDistDp = 0f
        var bestRetention = 1f
        for (i in 0 until count) {
            if (snapshot.hasSmallerChild[i]) continue
            if (i == escapeTargetIdx && escapeActive) continue
            if (basePredictor.isEscapedTarget(i)) continue
            val target = snapTargets[i]
            if (!target.edgeCaptureEligible) continue
            if (centeredTargetRect != null && target.rect == centeredTargetRect) continue

            val l = snapshot.left[i]
            val t = snapshot.top[i]
            val r = snapshot.right[i]
            val b = snapshot.bottom[i]
            val nearX = rawX.coerceIn(l, r)
            val nearY = rawY.coerceIn(t, b)
            val distPx = hypot(nearX - rawX, nearY - rawY)
            val distDp = distPx / safeDensity
            if (distDp > MAX_RAY_REACH_DP) continue
            val insideRaw = distPx <= 0.001f

            val entryS = intersectRayRect(rawX, rawY, rawSlowDirX, rawSlowDirY, rayLenPx, l, t, r, b)
            if (entryS < 0f) continue
            val exitS = rayExitS

            val cx = (l + r) * 0.5f
            val cy = (t + b) * 0.5f
            if (!insideRaw) {
                if (intersectRayRect(rawX, rawY, rawFastDirX, rawFastDirY, rayLenPx, l, t, r, b) < 0f) continue
                val toCx = cx - rawX
                val toCy = cy - rawY
                val toCDist = hypot(toCx, toCy)
                if (toCDist <= 1e-3f || (dirX * toCx + dirY * toCy) / toCDist < MIN_APPROACH_CENTER_COS) continue
            }

            val rectW = r - l
            val rectH = b - t
            val minDimDp = minOf(rectW, rectH) / safeDensity
            val chordDp = (exitS - entryS) / safeDensity
            val midS = 0.5f * (entryS + exitS)
            val midX = rawX + rawSlowDirX * midS
            val midY = rawY + rawSlowDirY * midS
            val edgeMarginPx = minOf(minOf(midX - l, r - midX), minOf(midY - t, b - midY)).coerceAtLeast(0f)
            val halfMinDimPx = (0.5f * minOf(rectW, rectH)).coerceAtLeast(1f)
            val interiorDepth = (edgeMarginPx / halfMinDimPx).coerceIn(0f, 1f)

            // Reject shallow corner skims while preserving deep diagonal off-center entries.
            if (!insideRaw && (chordDp < minOf(6f, 0.28f * minDimDp) || interiorDepth < MIN_INTERIOR_DEPTH)) {
                continue
            }

            val entryDp = entryS / safeDensity
            val exitDp = exitS / safeDensity
            val overshootDp = predStopDistDp - exitDp
            val undershootDp = entryDp - predStopDistDp
            val hardOvershootDp = maxOf(6f, 0.25f * chordDp)
            if (overshootDp > hardOvershootDp || undershootDp > MAX_UNDERSHOOT_DP) continue

            val stopInside = predStopDistDp in entryDp..exitDp
            val stopEdgeDistDp = minOf(minOf(stopX - l, r - stopX), minOf(stopY - t, b - stopY)) / safeDensity
            val minEdgeMargin = minOf(STOP_INTERIOR_MARGIN_MAX_DP, STOP_INTERIOR_MARGIN_FRAC * minDimDp)
            val stopInsideMargin = stopInside && stopEdgeDistDp >= minEdgeMargin
            val cheapCrowded = snapshot.parentIndex[i] >= 0 ||
                target.intentOpenness(safeDensity) < OPEN_SPACE_MIN_OPENNESS
            if (cheapCrowded && (!stopInsideMargin || distDp > CROWDED_MAX_DIST_DP)) continue

            val wDp = rectW / safeDensity
            val hDp = rectH / safeDensity
            val insetPx = 12f * safeDensity
            val anchorX: Float
            val anchorY: Float
            if (wDp > SNAP_CENTER_FULL_MAX_DIM_DP && hDp <= SNAP_CENTER_FULL_MAX_DIM_DP) {
                val safeInset = minOf(insetPx, rectW * 0.30f)
                anchorX = stopX.coerceIn(l + safeInset, r - safeInset)
                anchorY = cy
            } else if (hDp > SNAP_CENTER_FULL_MAX_DIM_DP && wDp <= SNAP_CENTER_FULL_MAX_DIM_DP) {
                val safeInset = minOf(insetPx, rectH * 0.30f)
                anchorX = cx
                anchorY = stopY.coerceIn(t + safeInset, b - safeInset)
            } else {
                anchorX = cx
                anchorY = cy
            }
            val stopToAnchorDp = hypot(stopX - anchorX, stopY - anchorY) / safeDensity
            val halfDiagDp = (0.5f * hypot(rectW, rectH) / safeDensity).coerceAtLeast(10f)
            val stopFit = when {
                stopInside -> 0.72f + 0.28f * (1f - (stopToAnchorDp / halfDiagDp).coerceIn(0f, 1f))
                overshootDp > 0f -> (1f - smoothRamp(overshootDp, 0f, hardOvershootDp)) * 0.55f
                else -> (1f - smoothRamp(undershootDp, 0f, MAX_UNDERSHOOT_DP)) * 0.55f
            }
            val ret = if (insideRaw) {
                computeInsideRetention(
                    rawX, rawY, cx, cy, rectW, rectH, dirX, dirY, rawFastSpeedDp, safeTremor,
                    if (i == escapeTargetIdx) outwardDurationSec else 0f,
                )
            } else {
                val align = (dirX * (nearX - rawX) + dirY * (nearY - rawY)) / distPx.coerceAtLeast(1f)
                smoothRamp(align, 0.15f, 0.72f)
            }
            val score = stopFit * ret * (0.65f + 0.35f * interiorDepth)
            if (score > bestScore) {
                secondScore = bestScore
                bestScore = score
                bestIdx = i
                bestStopInside = stopInside
                bestStopInsideMargin = stopInsideMargin
                bestRawInside = insideRaw
                bestDistDp = distDp
                bestRetention = ret
            } else if (score > secondScore) {
                secondScore = score
            }
        }

        if (bestIdx < 0 || bestScore <= 0.05f || transitSuppression >= 0.65f) {
            clearOutput()
            return
        }

        val competition = (secondScore / bestScore).coerceIn(0f, 1f)
        val bestRequiresDual = competition >= DUAL_COMPETITION_THRESHOLD || isCrowdedOrNeighborContext(
            bestIdx, neighborRayLenPx, safeDensity, snapshot, snapTargets, count,
        )
        if (bestRequiresDual && (!bestStopInsideMargin || bestDistDp > CROWDED_MAX_DIST_DP)) {
            clearOutput()
            return
        }
        val unambiguous = competition < if (bestRequiresDual) 0.45f else 0.60f
        if (!unambiguous) {
            clearOutput()
            return
        }

        val exclusivity = 1f - smoothRamp(competition, 0.25f, 0.60f)
        val stopInsideBonus = if (bestStopInside) 1f else 0.50f
        val targetEvidence = (
            stopStrength * timeFactor * bestScore * exclusivity * stopInsideBonus *
                (1f - transitSuppression * 0.70f)
            ).coerceIn(0f, 1f)

        val prevLocked = lockedIndex
        evidence = if (targetEvidence >= evidence && prevLocked == bestIdx) {
            evidence + (targetEvidence - evidence) * computeVrrEmaAlpha(safeDt, EVIDENCE_ATTACK_TAU_SEC)
        } else if (prevLocked != bestIdx) {
            targetEvidence * 0.75f
        } else {
            targetEvidence
        }

        if (evidence < 0.22f) {
            clearOutput()
            return
        }

        lockedIndex = bestIdx
        isUnambiguous = true
        confidence = (0.48f + 0.50f * evidence).coerceIn(0f, 0.98f)
        homing = stopStrength
        retention = bestRetention
        stability = (straightness * exclusivity).coerceIn(0f, 1f)
        insideLocked = snapshot.containsPoint(bestIdx, cursorX, cursorY)
        rawInsideLocked = bestRawInside
        stopInsideWithMargin = bestStopInsideMargin
        requiresDualAgreement = bestRequiresDual
        if (lockedIndex != prevLocked || !hasLockDir) {
            lockDirX = rawSlowDirX
            lockDirY = rawSlowDirY
            hasLockDir = true
        }
        if (insideLocked && escapeTargetIdx != bestIdx) {
            val l = snapshot.left[bestIdx]
            val t = snapshot.top[bestIdx]
            val r = snapshot.right[bestIdx]
            val b = snapshot.bottom[bestIdx]
            val outwardDot = (cursorX - (l + r) * 0.5f) * dirX + (cursorY - (t + b) * 0.5f) * dirY
            if (outwardDot > 0f && rawFastSpeedDp > 55f && safeTremor < 0.35f) {
                escapeTargetIdx = bestIdx
                escapeDirX = dirX
                escapeDirY = dirY
                escapeActive = false
                escapeByTurn = false
                escapeOutsideSec = 0f
                outwardDurationSec = safeDt.coerceAtMost(0.5f)
            }
        }
    }

    private fun updateSpeedKinematics(instSpeedDp: Float, dt: Float) {
        if (!hasPrevSpeed) {
            rawFastSpeedDp = instSpeedDp
            rawSlowSpeedDp = instSpeedDp
            rawLongSpeedDp = instSpeedDp
            rawPeakSpeedDp = instSpeedDp
            rawRecentSpeedDp = instSpeedDp
            rawSmoothedAccelDpPerSec2 = 0f
            hasPrevSpeed = true
            return
        }
        rawFastSpeedDp += (instSpeedDp - rawFastSpeedDp) * computeVrrEmaAlpha(dt, RAW_FAST_SPEED_TAU_SEC)
        rawSlowSpeedDp += (instSpeedDp - rawSlowSpeedDp) * computeVrrEmaAlpha(dt, RAW_SLOW_SPEED_TAU_SEC)
        rawLongSpeedDp += (instSpeedDp - rawLongSpeedDp) * computeVrrEmaAlpha(dt, RAW_LONG_SPEED_TAU_SEC)
        rawRecentSpeedDp += (rawSlowSpeedDp - rawRecentSpeedDp) * computeVrrEmaAlpha(dt, RECENT_SPEED_TAU_SEC)
        val decayedPeak = rawPeakSpeedDp * (1f - computeVrrEmaAlpha(dt, RAW_PEAK_DECAY_TAU_SEC))
        rawPeakSpeedDp = maxOf(decayedPeak, rawFastSpeedDp)
        val rawInstAccel = ((rawFastSpeedDp - rawSlowSpeedDp) / (RAW_SLOW_SPEED_TAU_SEC - RAW_FAST_SPEED_TAU_SEC))
            .coerceIn(-RAW_ACCEL_CLAMP_DP_PER_SEC2, RAW_ACCEL_CLAMP_DP_PER_SEC2)
        rawSmoothedAccelDpPerSec2 += (rawInstAccel - rawSmoothedAccelDpPerSec2) * computeVrrEmaAlpha(dt, RAW_ACCEL_TAU_SEC)
    }

    private fun reseedKinematics(dirX: Float, dirY: Float, speedDp: Float) {
        resetKinematics()
        rawFastSpeedDp = speedDp
        rawSlowSpeedDp = speedDp
        rawLongSpeedDp = speedDp
        rawPeakSpeedDp = speedDp
        rawRecentSpeedDp = speedDp
        hasPrevSpeed = true
        rawFastDirX = dirX
        rawFastDirY = dirY
        rawSlowDirX = dirX
        rawSlowDirY = dirY
        rawLongDirX = dirX
        rawLongDirY = dirY
        hasPrevDir = true
    }

    private fun updateHeading(dirX: Float, dirY: Float, speedDp: Float, dt: Float): Float {
        if (!hasPrevDir) {
            rawFastDirX = dirX
            rawFastDirY = dirY
            rawSlowDirX = dirX
            rawSlowDirY = dirY
            rawLongDirX = dirX
            rawLongDirY = dirY
            headingVol = 0f
            hasPrevDir = true
            return 0f
        }
        val clampedSpeed = maxOf(speedDp, 75f)
        val slowTau = (RAW_DIR_SLOW_REF_ARC_DP / clampedSpeed).coerceIn(0.050f, 0.140f)
        val longTau = (RAW_DIR_LONG_REF_ARC_DP / clampedSpeed).coerceIn(0.130f, 0.340f)
        val aFast = computeVrrEmaAlpha(dt, RAW_DIR_FAST_TAU_SEC)
        val aSlow = computeVrrEmaAlpha(dt, slowTau)
        val aLong = computeVrrEmaAlpha(dt, longTau)
        val fbx = rawFastDirX + (dirX - rawFastDirX) * aFast
        val fby = rawFastDirY + (dirY - rawFastDirY) * aFast
        val fMag = hypot(fbx, fby)
        if (fMag > 1e-4f) {
            rawFastDirX = fbx / fMag
            rawFastDirY = fby / fMag
        }
        val sbx = rawSlowDirX + (dirX - rawSlowDirX) * aSlow
        val sby = rawSlowDirY + (dirY - rawSlowDirY) * aSlow
        val sMag = hypot(sbx, sby)
        if (sMag > 1e-4f) {
            rawSlowDirX = sbx / sMag
            rawSlowDirY = sby / sMag
        }
        val lbx = rawLongDirX + (dirX - rawLongDirX) * aLong
        val lby = rawLongDirY + (dirY - rawLongDirY) * aLong
        val lMag = hypot(lbx, lby)
        if (lMag > 1e-4f) {
            rawLongDirX = lbx / lMag
            rawLongDirY = lby / lMag
        }
        val shortChord = hypot(rawFastDirX - rawSlowDirX, rawFastDirY - rawSlowDirY)
        val longChord = hypot(rawFastDirX - rawLongDirX, rawFastDirY - rawLongDirY)
        val turnVol = maxOf(
            smoothRamp(shortChord, 0.065f, 0.19f),
            smoothRamp(longChord, 0.17f, 0.34f),
        )
        val volTau = if (turnVol >= headingVol) 0.020f else 0.140f
        headingVol += (turnVol - headingVol) * computeVrrEmaAlpha(dt, volTau)
        return maxOf(turnVol, headingVol).coerceIn(0f, 1f)
    }

    private fun updateCruiseAndDecelMemory(rawStepDp: Float, dt: Float, turnVol: Float) {
        val rawDecel = (-rawSmoothedAccelDpPerSec2).coerceAtLeast(0f)
        val rawRelDecel = rawDecel / rawFastSpeedDp.coerceAtLeast(1f)
        val rawDrop = ((rawPeakSpeedDp - rawFastSpeedDp) / rawPeakSpeedDp.coerceAtLeast(1f)).coerceIn(0f, 1f)
        val isStraight = turnVol < STEADY_MAX_TURN_VOL

        // Track sustained scale-free deceleration on raw unassisted speed so slow off-center aims
        // remain distinguishable from steady cruises even on long targets where peak decay catches up.
        val activeDecelSample = rawRelDecel >= RECENT_DECEL_MIN_REL_RATE &&
            rawFastSpeedDp < rawLongSpeedDp * RECENT_DECEL_FAST_LONG_RATIO
        if (activeDecelSample) {
            decelEvidenceSec = (decelEvidenceSec + dt).coerceAtMost(0.50f)
            if (decelEvidenceSec >= RECENT_DECEL_CONFIRM_SEC) {
                hasRecentDecel = true
                decelRefSpeedDp = rawSlowSpeedDp
                steadyAfterDecelDistDp = 0f
                steadyAfterDecelSec = 0f
            }
        } else {
            decelEvidenceSec = (decelEvidenceSec - dt * 3f).coerceAtLeast(0f)
        }

        if (hasRecentDecel) {
            if (!isStraight || rawFastSpeedDp > decelRefSpeedDp * 1.15f) {
                hasRecentDecel = false
                decelRefSpeedDp = 0f
                steadyAfterDecelDistDp = 0f
                steadyAfterDecelSec = 0f
            } else if (rawFastSpeedDp >= decelRefSpeedDp * 0.94f && rawRelDecel < STEADY_MAX_REL_DECEL) {
                steadyAfterDecelDistDp = (steadyAfterDecelDistDp + rawStepDp).coerceAtMost(120f)
                steadyAfterDecelSec = (steadyAfterDecelSec + dt).coerceAtMost(2f)
                if (steadyAfterDecelDistDp >= DECEL_CLEAR_CRUISE_DP &&
                    steadyAfterDecelSec >= DECEL_CLEAR_CRUISE_SEC
                ) {
                    hasRecentDecel = false
                    decelRefSpeedDp = 0f
                    steadyAfterDecelDistDp = 0f
                    steadyAfterDecelSec = 0f
                }
            } else {
                decelRefSpeedDp = minOf(decelRefSpeedDp, rawSlowSpeedDp)
                steadyAfterDecelDistDp = 0f
                steadyAfterDecelSec = 0f
            }
        }

        val isSteadySample = isStraight &&
            !hasRecentDecel &&
            !activeDecelSample &&
            rawRelDecel < STEADY_MAX_REL_DECEL &&
            rawDrop < STEADY_MAX_PEAK_DROP &&
            rawFastSpeedDp >= rawSlowSpeedDp * STEADY_FAST_SLOW_RATIO &&
            rawFastSpeedDp >= rawLongSpeedDp * STEADY_FAST_LONG_RATIO
        if (isSteadySample) {
            steadyCruiseDistDp = (steadyCruiseDistDp + rawStepDp).coerceAtMost(120f)
            steadyCruiseSec = (steadyCruiseSec + dt).coerceAtMost(2f)
        } else if (!isStraight || hasRecentDecel || activeDecelSample || rawDrop >= STEADY_MAX_PEAK_DROP + 0.05f) {
            steadyCruiseDistDp = 0f
            steadyCruiseSec = 0f
        } else {
            steadyCruiseDistDp = (steadyCruiseDistDp - rawStepDp).coerceAtLeast(0f)
            steadyCruiseSec = (steadyCruiseSec - dt * 2f).coerceAtLeast(0f)
        }
    }

    private fun checkSharpTurnOrEscape(
        dirX: Float,
        dirY: Float,
        speedDp: Float,
        safeTremor: Float,
        safeDensity: Float,
        snapshot: TargetRectSnapshot,
    ): Boolean {
        if (!hasPrevDir || speedDp < 20f || safeTremor >= 0.30f) return false
        val dotSlow = dirX * rawSlowDirX + dirY * rawSlowDirY
        val dotLock = if (lockedIndex >= 0 && hasLockDir) dirX * lockDirX + dirY * lockDirY else 1f
        val turned = dotSlow < SHARP_TURN_DOT || (lockedIndex >= 0 && dotLock < LOCK_TURN_ESCAPE_DOT)
        if (!turned) return false
        val prevLocked = lockedIndex
        if (prevLocked in 0 until snapshot.count) {
            if (snapshot.containsPoint(prevLocked, rawX, rawY) ||
                snapshot.distanceToRect(prevLocked, rawX, rawY) <= ESCAPE_OUTSIDE_MAX_DP * safeDensity
            ) {
                escapeTargetIdx = prevLocked
                escapeDirX = dirX
                escapeDirY = dirY
                escapeActive = true
                escapeByTurn = true
                escapeOutsideSec = if (snapshot.containsPoint(prevLocked, rawX, rawY)) 0f else ESCAPE_OUTSIDE_MAX_SEC
                outwardDurationSec = 0f
            } else {
                clearEscape()
            }
        }
        return true
    }

    private fun updateEscapeLocation(dt: Float, safeDensity: Float, snapshot: TargetRectSnapshot) {
        if (escapeTargetIdx < 0) return
        if (escapeTargetIdx >= snapshot.count) {
            clearEscape()
            return
        }
        if (snapshot.containsPoint(escapeTargetIdx, rawX, rawY)) {
            escapeOutsideSec = 0f
            return
        }
        if (escapeOutsideSec <= 0f) {
            clearEscape()
            return
        }
        escapeOutsideSec = (escapeOutsideSec - dt).coerceAtLeast(0f)
        if (escapeOutsideSec <= 0f ||
            snapshot.distanceToRect(escapeTargetIdx, rawX, rawY) > ESCAPE_OUTSIDE_MAX_DP * safeDensity
        ) {
            clearEscape()
        }
    }

    private fun updateEscapeProgress(
        dirX: Float,
        dirY: Float,
        speedDp: Float,
        safeTremor: Float,
        dt: Float,
        snapshot: TargetRectSnapshot,
    ) {
        if (escapeTargetIdx !in 0 until snapshot.count) return
        val cx = (snapshot.left[escapeTargetIdx] + snapshot.right[escapeTargetIdx]) * 0.5f
        val cy = (snapshot.top[escapeTargetIdx] + snapshot.bottom[escapeTargetIdx]) * 0.5f
        val outwardDot = (rawX - cx) * dirX + (rawY - cy) * dirY
        val alignEscape = dirX * escapeDirX + dirY * escapeDirY
        if (escapeByTurn) {
            if (alignEscape < 0.35f || speedDp <= 18f || safeTremor >= 0.35f) clearEscape()
        } else if (outwardDot <= 0f || alignEscape < 0.25f || safeTremor >= 0.35f) {
            clearEscape()
        } else if (!escapeActive) {
            if (speedDp > 55f) {
                outwardDurationSec = (outwardDurationSec + dt).coerceAtMost(0.5f)
                if (outwardDurationSec >= 0.24f) escapeActive = true
            } else {
                outwardDurationSec = (outwardDurationSec - dt * 2f).coerceAtLeast(0f)
            }
        }
    }

    private fun computeInsideRetention(
        px: Float,
        py: Float,
        cx: Float,
        cy: Float,
        rectW: Float,
        rectH: Float,
        dirX: Float,
        dirY: Float,
        speedDp: Float,
        tremorConfidence: Float,
        outwardSec: Float,
    ): Float {
        val outwardDot = (px - cx) * dirX + (py - cy) * dirY
        if (outwardDot <= 0f) return 1f
        val halfExtent = (0.5f * (rectW * abs(dirX) + rectH * abs(dirY))).coerceAtLeast(1f)
        val outwardFrac = (outwardDot / halfExtent).coerceIn(0f, 1.5f)
        val speedEscape = smoothRamp(speedDp, 75f + 85f * tremorConfidence, 185f + 110f * tremorConfidence)
        val posEscape = smoothRamp(outwardFrac, 0.25f, 0.90f)
        val sustainedEscape = if (tremorConfidence < 0.35f) {
            smoothRamp(outwardSec, 0.08f, 0.24f) * (1f - tremorConfidence / 0.35f)
        } else {
            0f
        }
        return ((1f - posEscape * (0.35f + 0.65f * speedEscape)) * (1f - sustainedEscape)).coerceIn(0f, 1f)
    }

    private fun isCrowdedOrNeighborContext(
        idx: Int,
        neighborRayLenPx: Float,
        safeDensity: Float,
        snapshot: TargetRectSnapshot,
        snapTargets: List<SnapTarget>,
        count: Int,
    ): Boolean {
        if (snapshot.parentIndex[idx] >= 0) return true
        val target = snapTargets[idx]
        if (target.intentOpenness(safeDensity) < OPEN_SPACE_MIN_OPENNESS) return true
        // Scan both ahead and behind along the smoothed approach trajectory to catch recently crossed controls.
        val backLenPx = minOf(rawTravelDp * safeDensity, RAY_NEIGHBOR_BACK_LEN_DP * safeDensity)
        val startX = rawX - rawSlowDirX * backLenPx
        val startY = rawY - rawSlowDirY * backLenPx
        val totalLenPx = backLenPx + neighborRayLenPx
        val bl = snapshot.left[idx]
        val bt = snapshot.top[idx]
        val br = snapshot.right[idx]
        val bb = snapshot.bottom[idx]
        val bestSMin = ((if (rawSlowDirX >= 0f) bl else br) - rawX) * rawSlowDirX +
            ((if (rawSlowDirY >= 0f) bt else bb) - rawY) * rawSlowDirY
        val padPx = RAY_NEIGHBOR_PAD_DP * safeDensity
        val behindGapPx = INLINE_NEIGHBOR_BEHIND_GAP_DP * safeDensity
        for (j in 0 until count) {
            if (j == idx || snapshot.hasSmallerChild[j]) continue
            if (!snapTargets[j].edgeCaptureEligible) continue
            val hitS = intersectRayRect(
                startX, startY, rawSlowDirX, rawSlowDirY, totalLenPx,
                snapshot.left[j] - padPx, snapshot.top[j] - padPx,
                snapshot.right[j] + padPx, snapshot.bottom[j] + padPx,
            )
            if (hitS >= 0f && rayExitS - backLenPx >= bestSMin - behindGapPx) {
                return true
            }
        }
        return false
    }

    private fun intersectRayRect(
        ox: Float,
        oy: Float,
        dx: Float,
        dy: Float,
        maxLen: Float,
        l: Float,
        t: Float,
        r: Float,
        b: Float,
    ): Float {
        var tMin = 0f
        var tMax = maxLen
        if (abs(dx) < 1e-6f) {
            if (ox < l || ox > r) return -1f
        } else {
            val inv = 1f / dx
            val t1 = (l - ox) * inv
            val t2 = (r - ox) * inv
            tMin = maxOf(tMin, minOf(t1, t2))
            tMax = minOf(tMax, maxOf(t1, t2))
            if (tMin > tMax) return -1f
        }
        if (abs(dy) < 1e-6f) {
            if (oy < t || oy > b) return -1f
        } else {
            val inv = 1f / dy
            val t1 = (t - oy) * inv
            val t2 = (b - oy) * inv
            tMin = maxOf(tMin, minOf(t1, t2))
            tMax = minOf(tMax, maxOf(t1, t2))
            if (tMin > tMax) return -1f
        }
        rayExitS = tMax
        return tMin
    }

    private companion object {
        private const val RESYNC_THRESHOLD_DP = 3f
        private const val RAW_FAST_SPEED_TAU_SEC = 0.014f
        private const val RAW_SLOW_SPEED_TAU_SEC = 0.036f
        private const val RAW_LONG_SPEED_TAU_SEC = 0.110f
        private const val RAW_PEAK_DECAY_TAU_SEC = 3.0f
        private const val RAW_ACCEL_TAU_SEC = 0.038f
        private const val RAW_ACCEL_CLAMP_DP_PER_SEC2 = 8000f
        private const val RECENT_SPEED_TAU_SEC = 0.16f
        private const val RECENT_DECEL_DECAY_TAU_SEC = 0.35f
        private const val RAW_DIR_FAST_TAU_SEC = 0.016f
        private const val RAW_DIR_SLOW_REF_ARC_DP = 12f
        private const val RAW_DIR_LONG_REF_ARC_DP = 44f
        private const val SHARP_TURN_DOT = 0.55f
        private const val LOCK_TURN_ESCAPE_DOT = 0.80f
        private const val ESCAPE_OUTSIDE_MAX_DP = 18f
        private const val ESCAPE_OUTSIDE_MAX_SEC = 0.25f
        private const val MIN_BASE_DECEL_DP_PER_SEC2 = 85f
        private const val HABIT_MIN_DECEL_SEC = 0.032f
        private const val BASE_DECEL_CONFIRM_SEC = 0.044f
        private const val HIGH_SPEED_DECEL_CONFIRM_SEC = 0.056f
        private const val DROP_FROM_PEAK_LOW = 0.14f
        private const val DROP_FROM_PEAK_HIGH = 0.34f
        private const val DECEL_RATE_LOW = 0.95f
        private const val DECEL_RATE_HIGH = 2.60f
        private const val STRAIGHT_TURN_LOW = 0.12f
        private const val STRAIGHT_TURN_HIGH = 0.32f
        private const val TERMINAL_SPEED_DP = 30f
        private const val MAX_STOP_DIST_DP = 120f
        private const val MAX_RAY_REACH_DP = 128f
        private const val STOP_TIME_FULL_SEC = 0.50f
        private const val STOP_TIME_MAX_SEC = 0.72f
        private const val MIN_APPROACH_CENTER_COS = 0.25f
        private const val MIN_INTERIOR_DEPTH = 0.14f
        private const val MAX_UNDERSHOOT_DP = 8f
        private const val CROWDED_MAX_DIST_DP = 18f
        private const val DUAL_COMPETITION_THRESHOLD = 0.35f
        private const val OPEN_SPACE_MIN_OPENNESS = 0.70f
        private const val POST_TURN_HOLD_SEC = 0.26f
        private const val POST_TURN_TRIGGER_VOL = 0.22f
        private const val CURVE_SETTLE_HOLD_SEC = 0.18f
        private const val RAY_NEIGHBOR_PAD_DP = 6f
        private const val RAY_NEIGHBOR_BACK_LEN_DP = 110f
        private const val INLINE_NEIGHBOR_BEHIND_GAP_DP = 40f
        private const val RAY_NEIGHBOR_EXTRA_DP = 80f
        private const val STOP_INTERIOR_MARGIN_MAX_DP = 4f
        private const val STOP_INTERIOR_MARGIN_FRAC = 0.16f
        private const val EVIDENCE_ATTACK_TAU_SEC = 0.020f
        private const val RECENT_DECEL_MIN_REL_RATE = 0.45f
        private const val RECENT_DECEL_FAST_LONG_RATIO = 0.94f
        private const val RECENT_DECEL_CONFIRM_SEC = 0.032f
        private const val STEADY_MAX_TURN_VOL = 0.20f
        private const val STEADY_MAX_REL_DECEL = 0.25f
        private const val STEADY_MAX_PEAK_DROP = 0.16f
        private const val STEADY_FAST_SLOW_RATIO = 0.96f
        private const val STEADY_FAST_LONG_RATIO = 0.94f
        private const val DECEL_CLEAR_CRUISE_DP = 20f
        private const val DECEL_CLEAR_CRUISE_SEC = 0.30f
    }
}
