package io.github.opentouchpad

import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private const val SNAP_CENTERED_BRAKE_SCALE = 0.22f
private const val SNAP_CENTER_ARRIVAL_MAX_DP = 6f
private const val SNAP_AWAY_LATCH_DP = 6f
private const val SNAP_INCOMING_AWAY_LATCH_DP = 10f
private const val SNAP_EXIT_LOOKBACK_DP = 12f
private const val SNAP_MAX_OPPOSING_RADIAL_DRAG = 0.80f
private const val SNAP_RELEASE_DECEL_TAU_SEC = 0.018f
private const val SNAP_RELEASE_DECEL_CONFIRM_FRAMES = 2
private const val SNAP_RELEASE_DECEL_CONFIRM_SEC = 0.024f
private const val SNAP_RELEASE_IDLE_GRACE_MS = 25L
private const val SNAP_RELEASE_IDLE_TAU_MS = 20f
private const val SNAP_RELEASE_PAUSE_MS = 80L
private const val SNAP_SEAM_SILENCE_DP = 6f
private const val SNAP_SEAM_FULL_DP = 22f
private const val SNAP_TRANSIT_GAP_DP = 36f
private const val SNAP_TRANSIT_CLEAR_DIST_DP = 28f
private const val SNAP_TRANSIT_SETTLE_SPEED_DP_PER_SEC = 45f
private const val SNAP_TRANSIT_SETTLE_TAU_SEC = 0.08f
private const val SNAP_TRANSIT_OPEN_DECAY_TAU_SEC = 0.07f
private const val SNAP_TRANSIT_BRAKE_RELIEF = 0.55f
private const val SNAP_GAIN_ENGAGE_TAU_SEC = 0.014f
private const val SNAP_GAIN_RELEASE_TAU_SEC = 0.016f

/**
 * Unified slider-driven pointer target assist engine (zero heap allocation in hot motion path):
 * - Scales smoothly with [AssistSnapConfig] (`0%..100%` strength slider);
 * - Frame-rate-independent velocity gating, unrestricted 360-degree omnidirectional snap & braking,
 *   non-stacking gain guard, large-control anti-hijack, and dense-screen clutter attenuation across every tier.
 */
internal class MutableSnapAssistState {
    var highlightedTarget: SnapTarget? = null
        private set
    var highlightedInside: Boolean = false
        private set
    var lockedTarget: SnapTarget? = null
        private set
    var currentGain: Float = 1f
        private set
    var lastApproachSteerPx: Float = 0f
        private set
    var lastSpeedDpPerSec: Float = 0f
        private set
    var centeredTargetRect: SnapRect? = null
        private set
    var transitSuppression: Float = 0f
        private set
    private var lastEngagedTargetRect: SnapRect? = null
    private var awayTravelPx: Float = 0f
    private var awayTravelTargetRect: SnapRect? = null
    private var trailX = Float.NaN
    private var trailY = Float.NaN
    private var releaseSpeedDpPerSec: Float = 0f
    private var motionSpeedDpPerSec: Float = 0f
    private var motionDecelSec: Float = 0f
    private var releaseDecelFrames: Int = 0
    private var releaseDecelSec: Float = 0f
    private var hasReleaseSpeed: Boolean = false
    private var touchOriginCaptured: Boolean = false
    private var touchOriginInsideRect: SnapRect? = null
    private val aimScratch = SnapAimMetrics()
    private var stepScratchX: Float = 0f
    private var stepScratchY: Float = 0f

    fun beginTouch() {
        clearCursorTrail()
        transitSuppression = 0f
        lastEngagedTargetRect = null
        awayTravelPx = 0f
        awayTravelTargetRect = null
        releaseSpeedDpPerSec = 0f
        motionSpeedDpPerSec = 0f
        motionDecelSec = 0f
        releaseDecelFrames = 0
        releaseDecelSec = 0f
        hasReleaseSpeed = false
        touchOriginCaptured = false
        touchOriginInsideRect = null
    }

    /** Drop stale accessibility bounds without ending a stroke during a rescan. */
    fun clearTargetState() {
        highlightedTarget = null
        highlightedInside = false
        lockedTarget = null
        currentGain = 1f
        lastApproachSteerPx = 0f
        centeredTargetRect = null
        transitSuppression = 0f
        lastEngagedTargetRect = null
        awayTravelPx = 0f
        awayTravelTargetRect = null
        touchOriginCaptured = false
        touchOriginInsideRect = null
    }

    fun reset() {
        clearTargetState()
        clearCursorTrail()
        lastSpeedDpPerSec = 0f
        releaseSpeedDpPerSec = 0f
        motionSpeedDpPerSec = 0f
        motionDecelSec = 0f
        releaseDecelFrames = 0
        releaseDecelSec = 0f
        hasReleaseSpeed = false
    }

    private fun recordTargetEngagement(
        target: SnapTarget,
        dtSec: Float,
        effectiveSpeedDp: Float,
        density: Float,
    ) {
        val prev = lastEngagedTargetRect
        if (prev == null) {
            lastEngagedTargetRect = target.rect
            return
        }
        if (prev != target.rect) {
            val prevGapDp = prev.gapTo(target.rect) / density
            if (prevGapDp <= SNAP_TRANSIT_GAP_DP || target.densityFactor < 0.85f) {
                val bump = when {
                    transitSuppression > 0.10f -> 1f
                    prevGapDp <= SNAP_CLOSE_NEIGHBOR_GAP_DP -> 0.90f
                    else -> 0.75f
                }
                transitSuppression = max(transitSuppression, bump)
            }
            lastEngagedTargetRect = target.rect
        } else if (effectiveSpeedDp < SNAP_TRANSIT_SETTLE_SPEED_DP_PER_SEC && transitSuppression > 0f) {
            transitSuppression *= exp(-dtSec / SNAP_TRANSIT_SETTLE_TAU_SEC)
            if (transitSuppression < 0.02f) transitSuppression = 0f
        }
    }

    private fun decayTransitInWhitespace(x: Float, y: Float, dtSec: Float, density: Float) {
        if (transitSuppression > 0f) {
            transitSuppression *= exp(-dtSec / SNAP_TRANSIT_OPEN_DECAY_TAU_SEC)
            if (transitSuppression < 0.02f) transitSuppression = 0f
        }
        val prev = lastEngagedTargetRect
        if (prev != null && prev.distanceTo(x, y) > SNAP_TRANSIT_CLEAR_DIST_DP * density) {
            lastEngagedTargetRect = null
        }
    }

    private fun pruneCenteredTargetIfExited(
        x: Float,
        y: Float,
        density: Float,
        config: AssistSnapConfig,
        activeRect: SnapRect?,
    ) {
        val latched = centeredTargetRect ?: return
        if (activeRect != null && activeRect != latched) {
            centeredTargetRect = null
            return
        }
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val clearMarginPx = (config.maxOuterRadiusDp.coerceAtLeast(6f) + 2f) * safeDensity
        if (latched.distanceTo(x, y) > clearMarginPx) {
            centeredTargetRect = null
        }
    }

    private fun updateSpeedTrackers(
        speedDp: Float,
        instSpeedDp: Float,
        safeDt: Float,
        config: AssistSnapConfig,
    ) {
        if (!hasReleaseSpeed) {
            motionSpeedDpPerSec = speedDp
            releaseSpeedDpPerSec = speedDp
            motionDecelSec = 0f
            releaseDecelFrames = 0
            releaseDecelSec = 0f
            hasReleaseSpeed = true
            return
        }
        val targetSpeed = min(speedDp, instSpeedDp)
        updateMotionSpeed(speedDp, instSpeedDp, safeDt, config.highlightHideSpeedDpPerSec)
        if (instSpeedDp < releaseSpeedDpPerSec) {
            if (releaseSpeedDpPerSec > config.releaseSpeedCutoffOutsideDpPerSec) {
                if (targetSpeed <= config.releaseSpeedCutoffInsideDpPerSec) {
                    releaseDecelFrames++
                    releaseDecelSec += safeDt
                    if (releaseDecelFrames >= SNAP_RELEASE_DECEL_CONFIRM_FRAMES &&
                        releaseDecelSec >= SNAP_RELEASE_DECEL_CONFIRM_SEC
                    ) {
                        val decayDt = if (releaseDecelSec - safeDt < SNAP_RELEASE_DECEL_CONFIRM_SEC) {
                            releaseDecelSec.coerceAtMost(0.05f)
                        } else {
                            safeDt
                        }
                        val decayAlpha = computeVrrEmaAlpha(decayDt, SNAP_RELEASE_DECEL_TAU_SEC)
                        releaseSpeedDpPerSec += (targetSpeed - releaseSpeedDpPerSec) * decayAlpha
                    }
                } else {
                    releaseDecelFrames = 0
                    releaseDecelSec = 0f
                }
            } else {
                releaseDecelFrames = 0
                releaseDecelSec = 0f
                val decayAlpha = computeVrrEmaAlpha(safeDt, SNAP_RELEASE_DECEL_TAU_SEC)
                releaseSpeedDpPerSec += (targetSpeed - releaseSpeedDpPerSec) * decayAlpha
            }
        } else {
            releaseDecelFrames = 0
            releaseDecelSec = 0f
            releaseSpeedDpPerSec = speedDp
        }
    }

    private fun clearCursorTrail() {
        trailX = Float.NaN
        trailY = Float.NaN
    }

    // Keep a point up to 12 dp behind the cursor, independent of the current accessibility
    // bounds. A pause or an empty scan must not erase the direction of the same stroke.
    private fun trackCursorTravel(x: Float, y: Float, density: Float) {
        if (trailX.isNaN()) {
            trailX = x
            trailY = y
            return
        }
        val dx = x - trailX
        val dy = y - trailY
        val distance = hypot(dx, dy)
        val limit = SNAP_EXIT_LOOKBACK_DP * density
        if (distance > limit) {
            trailX = x - dx * (limit / distance)
            trailY = y - dy * (limit / distance)
        }
    }

    // A child icon and its enclosing button can share a center. On switching targets
    // compare cursor distances to the new anchor before allowing another pull.
    private fun alreadyLeaving(anchorX: Float, anchorY: Float, distance: Float, density: Float): Boolean =
        distance - hypot(anchorX - trailX, anchorY - trailY) >= SNAP_AWAY_LATCH_DP * density

    private fun updateAwayLatch(
        rect: SnapRect,
        stepTowardAnchor: Float,
        anchorX: Float,
        anchorY: Float,
        distance: Float,
        density: Float,
    ) {
        if (awayTravelTargetRect != rect) {
            if (touchOriginInsideRect != rect) touchOriginInsideRect = null
            awayTravelTargetRect = rect
            awayTravelPx = 0f
            if (alreadyLeaving(anchorX, anchorY, distance, density)) centeredTargetRect = rect
        }
        // Measure the unbraked radial input across the entire capture zone. Inward
        // corrections cancel outward travel, so oscillating jitter cannot build up.
        awayTravelPx = (awayTravelPx - stepTowardAnchor).coerceAtLeast(0f)
        // Allow a short overshoot on entry, but let a sustained push leave at any speed.
        val thresholdDp = if (touchOriginInsideRect == rect) SNAP_AWAY_LATCH_DP else SNAP_INCOMING_AWAY_LATCH_DP
        if (awayTravelPx >= thresholdDp * density) centeredTargetRect = rect
    }

    private fun computeInsideDesiredGain(
        target: SnapTarget,
        speedWeight: Float,
        alreadyCentered: Boolean,
        ballisticsMultiplier: Float,
        config: AssistSnapConfig,
    ): Float {
        if (config.maxInsideBrake <= 0f || speedWeight <= 0.001f) return 1f
        val brakeDensityFactor = 0.74f + 0.26f * target.densityFactor
        val transitBrakeScale = 1f - SNAP_TRANSIT_BRAKE_RELIEF * transitSuppression
        val centeredBrakeScale = if (alreadyCentered) SNAP_CENTERED_BRAKE_SCALE else 1f
        val brake = config.maxInsideBrake *
            target.sizeFactor *
            brakeDensityFactor *
            speedWeight *
            centeredBrakeScale *
            transitBrakeScale
        val rawTargetGain = (1f - brake).coerceIn(1f - config.maxInsideBrake, 1f)
        val safeBallistics = if (ballisticsMultiplier.isFinite() && ballisticsMultiplier > 0.05f) {
            ballisticsMultiplier
        } else {
            1f
        }
        if (safeBallistics >= 1f) return rawTargetGain
        val mudFloor = max(0.20f, (1f - config.maxInsideBrake) * 0.55f)
        if (safeBallistics <= mudFloor) return 1f
        val contrastCombined = max(mudFloor, safeBallistics * (1f - brake * 0.45f))
        val floorCombined = min(rawTargetGain, contrastCombined)
        return (floorCombined / safeBallistics).coerceIn(rawTargetGain, 1f)
    }

    private fun applyInsideTargetGuidance(
        target: SnapTarget,
        x: Float,
        y: Float,
        dx: Float,
        dy: Float,
        stepLen: Float,
        ballisticsMultiplier: Float,
        speedWeight: Float,
        safeDt: Float,
        safeDensity: Float,
        effectiveSpeedDp: Float,
        minGainAllowed: Float,
        config: AssistSnapConfig,
    ): Boolean {
        lockedTarget = target
        pruneCenteredTargetIfExited(x, y, safeDensity, config, activeRect = target.rect)
        recordTargetEngagement(target, safeDt, effectiveSpeedDp, safeDensity)
        val (anchorX, anchorY) = target.rect.centerSnapPoint(x, y, safeDensity)
        val toAnchorX = anchorX - x
        val toAnchorY = anchorY - y
        val toAnchorDist = hypot(toAnchorX, toAnchorY)
        val centerArrivalPx = min(
            SNAP_CENTER_ARRIVAL_MAX_DP * safeDensity,
            min(target.rect.width, target.rect.height) * 0.22f,
        )
        val stepTowardAnchor = if (toAnchorDist > 1e-3f) {
            (dx * toAnchorX + dy * toAnchorY) / toAnchorDist
        } else {
            0f
        }
        if (config.snapEnabled && target.edgeCaptureEligible) {
            updateAwayLatch(target.rect, stepTowardAnchor, anchorX, anchorY, toAnchorDist, safeDensity)
        }

        val alreadyCentered = config.snapEnabled && centeredTargetRect == target.rect
        val desiredGain = computeInsideDesiredGain(target, speedWeight, alreadyCentered, ballisticsMultiplier, config)
        stepGain(desiredGain, safeDt, minGainAllowed)
        var stepX = dx * currentGain
        var stepY = dy * currentGain
        var appliedGuidance = false

        val transitPullScale = (1f - transitSuppression).coerceIn(0f, 1f)
        if (config.snapEnabled &&
            !alreadyCentered &&
            target.edgeCaptureEligible &&
            speedWeight > 0.001f &&
            transitPullScale > 0.001f &&
            stepLen > 1e-4f &&
            toAnchorDist > centerArrivalPx
        ) {
            // Center-seeking pull inside compact targets:
            // - Full omnidirectional pull on isolated targets BEFORE first center snap (!alreadyCentered);
            // - Suppresses backward exit tug & multi-target transit tug-of-war in crowded layouts;
            // - Capped by finger stepLen so large targets (e.g. 2x2 folders) never overpower the user.
            val remX = anchorX - (x + stepX)
            val remY = anchorY - (y + stepY)
            val remDist = hypot(remX, remY)
            if (remDist > 1e-3f) {
                val motionDotToAnchor = stepTowardAnchor / stepLen
                val crowdExit = computeCrowdedExitScale(target, safeDensity)
                val dirScale = if (motionDotToAnchor >= 0f) {
                    1f
                } else {
                    1f - (1f - crowdExit) * smoothRamp(-motionDotToAnchor, 0f, 0.25f)
                }
                val strengthFactor = sqrt(config.strengthPercent / 100f)
                val currentBrake = (1f - currentGain).coerceIn(0f, 1f)
                val inwardAlign = motionDotToAnchor.coerceIn(0f, 1f)
                val insideSteerRatio = (0.75f + currentBrake * inwardAlign) * strengthFactor *
                    speedWeight * target.sizeFactor * target.densityFactor * dirScale * transitPullScale
                val pullMag = min(stepLen * insideSteerRatio, remDist * 0.40f)
                if (pullMag > 0f) {
                    stepX += (remX / remDist) * pullMag
                    stepY += (remY / remDist) * pullMag
                    appliedGuidance = true
                }
            }
        }
        stepScratchX = stepX
        stepScratchY = stepY
        return appliedGuidance
    }

    private fun applyExteriorApproachSteer(
        x: Float,
        y: Float,
        dx: Float,
        dy: Float,
        speedWeight: Float,
        safeDt: Float,
        safeDensity: Float,
        effectiveSpeedDp: Float,
        minGainAllowed: Float,
        snapshot: SnapTargetSnapshot,
        config: AssistSnapConfig,
    ): Boolean {
        pruneCenteredTargetIfExited(x, y, safeDensity, config, activeRect = null)
        releaseGain(safeDt, minGainAllowed)
        var stepX = dx * currentGain
        var stepY = dy * currentGain
        var appliedGuidance = false

        // Omnidirectional center-snap magnetic bend + proportional pull across all yaw angles (0..360 deg),
        // smoothly suppressed in narrow seams and during multi-target dense-area transit to prevent tug-of-war.
        val st = config.strengthPercent / 100f
        val effectiveMaxSteer = config.maxApproachSteer
        val effectiveMaxBend = 0.65f * st
        var engagedExteriorTarget = false
        if (effectiveMaxSteer > 0f && config.outerSnapEnabled && speedWeight > 0.001f) {
            val stepLen = hypot(stepX, stepY)
            if (stepLen > 1e-4f) {
                resolveSnapAimInto(
                    x = x,
                    y = y,
                    density = safeDensity,
                    snapshot = snapshot,
                    allowEdgeCapture = true,
                    previous = lockedTarget ?: highlightedTarget,
                    config = config,
                    out = aimScratch,
                )
                val target = aimScratch.target
                if (target != null && !aimScratch.inside) {
                    engagedExteriorTarget = true
                    recordTargetEngagement(target, safeDt, effectiveSpeedDp, safeDensity)
                    val (anchorX, anchorY) = target.rect.centerSnapPoint(x, y, safeDensity)
                    val toAnchorX = anchorX - x
                    val toAnchorY = anchorY - y
                    val toAnchorDist = hypot(toAnchorX, toAnchorY)
                    if (toAnchorDist > 1e-3f) {
                        lockedTarget = target
                        val ux = toAnchorX / toAnchorDist
                        val uy = toAnchorY / toAnchorDist
                        updateAwayLatch(target.rect, dx * ux + dy * uy, anchorX, anchorY, toAnchorDist, safeDensity)
                        if (target.rect == centeredTargetRect) {
                            stepScratchX = stepX
                            stepScratchY = stepY
                            return false
                        }
                        val dist = aimScratch.targetDistancePx
                        val radius = aimScratch.outerRadiusPx.coerceAtLeast(1f)
                        val seamWidthDp = deriveDirectionalSeamWidthDp(
                            dTargetPx = dist,
                            minOtherPx = aimScratch.nearestSiblingDistancePx,
                            safeDensity = safeDensity,
                        )
                        val seamFactor = smoothRamp(seamWidthDp, SNAP_SEAM_SILENCE_DP, SNAP_SEAM_FULL_DP)
                        val prox = (1f - dist / radius).coerceIn(0f, 1f)
                        val proxCurve = smoothRamp(prox, 0f, 0.25f) * (0.65f + 0.35f * prox)
                        val transitPullScale = (1f - transitSuppression).coerceIn(0f, 1f)
                        // Singularity-free radial/tangential decomposition across all 360 deg:
                        // damps tangential fly-by velocity, redirects it toward the center anchor, and
                        // applies omnidirectional magnetic pull without 180 deg flip discontinuities
                        // or >100% radial reversal traps on a target's outer edge.
                        val vPar = stepX * ux + stepY * uy
                        val exitScale = if (vPar < 0f) computeCrowdedExitScale(target, safeDensity) else 1f
                        val commonScale = target.sizeFactor *
                            target.densityFactor *
                            speedWeight *
                            proxCurve *
                            seamFactor *
                            transitPullScale *
                            exitScale
                        val vPerpX = stepX - vPar * ux
                        val vPerpY = stepY - vPar * uy
                        val vPerpLen = hypot(vPerpX, vPerpY)
                        val bendFrac = (effectiveMaxBend * commonScale).coerceIn(0f, 0.75f)
                        val steerRatio = effectiveMaxSteer * commonScale
                        val rawPull = stepLen * steerRatio + vPerpLen * bendFrac
                        val pullCap = if (vPar < 0f) {
                            min(
                                rawPull,
                                (-vPar) * SNAP_MAX_OPPOSING_RADIAL_DRAG +
                                    (stepLen + vPar) * (steerRatio + bendFrac),
                            )
                        } else {
                            rawPull
                        }
                        val pullMag = min(pullCap, toAnchorDist * 0.70f)
                        stepX = (vPar + pullMag) * ux + vPerpX * (1f - bendFrac)
                        stepY = (vPar + pullMag) * uy + vPerpY * (1f - bendFrac)
                        if (pullMag > 0f || bendFrac > 0f) {
                            appliedGuidance = true
                        }
                    }
                } else {
                    lockedTarget = null
                }
            }
        } else {
            lockedTarget = null
        }
        if (!engagedExteriorTarget) {
            awayTravelTargetRect = null
            touchOriginInsideRect = null
            decayTransitInWhitespace(x, y, safeDt, safeDensity)
        }
        stepScratchX = stepX
        stepScratchY = stepY
        return appliedGuidance
    }

    /**
     * Guarantees net displacement along the raw input direction retains at least
     * `(1 - SNAP_MAX_OPPOSING_RADIAL_DRAG)` of the unbraked finger step for both inside
     * and outside guidance, adding back only the parallel deficit while keeping perpendicular pull.
     */
    private fun enforceForwardProgressFloor(dx: Float, dy: Float, stepLenRaw: Float) {
        val baseStepX = dx * currentGain
        val baseStepY = dy * currentGain
        val invStepLen = 1f / stepLenRaw
        val dirX = dx * invStepLen
        val dirY = dy * invStepLen
        val fwdProj = stepScratchX * dirX + stepScratchY * dirY
        val minFwdProj = stepLenRaw * (1f - SNAP_MAX_OPPOSING_RADIAL_DRAG)
        if (fwdProj < minFwdProj) {
            val corr = minFwdProj - fwdProj
            stepScratchX += corr * dirX
            stepScratchY += corr * dirY
        }
        lastApproachSteerPx = hypot(stepScratchX - baseStepX, stepScratchY - baseStepY)
    }

    fun adjustStep(
        x: Float,
        y: Float,
        dx: Float,
        dy: Float,
        cursorSpeedDpPerSec: Float,
        ballisticsMultiplier: Float,
        dtSec: Float,
        density: Float,
        snapshot: SnapTargetSnapshot,
        dragging: Boolean,
        config: AssistSnapConfig = AssistSnapConfig.DEFAULT,
        sensitivity: Float = SNAP_BASELINE_SENSITIVITY,
    ): Pair<Float, Float> {
        lastApproachSteerPx = 0f
        if (!x.isFinite() || !y.isFinite() || !dx.isFinite() || !dy.isFinite()) {
            reset()
            return dx to dy
        }
        if (dragging) {
            reset()
            return dx to dy
        }
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val sensScale = computeSnapSensitivitySpeedScale(sensitivity)
        val speedDp = if (cursorSpeedDpPerSec.isFinite()) {
            (cursorSpeedDpPerSec / sensScale).coerceAtLeast(0f)
        } else {
            0f
        }
        lastSpeedDpPerSec = speedDp
        val stepLenRaw = hypot(dx, dy)
        val safeDt = if (dtSec.isFinite()) dtSec.coerceIn(0.001f, 0.1f) else 0.016f
        val instSpeedDp = (stepLenRaw / (safeDensity * sensScale)) / safeDt
        updateSpeedTrackers(speedDp, instSpeedDp, safeDt, config)
        if (motionSpeedDpPerSec <= config.speedFullDpPerSec) {
            trackCursorTravel(x, y, safeDensity)
        } else {
            // A fast approach can cross the center in one sample before slowing to aim.
            clearCursorTrail()
        }

        if (snapshot.smallTargets.isEmpty()) {
            clearTargetState()
            return dx to dy
        }
        val effectiveSpeedDp = motionSpeedDpPerSec
        val speedWeight = 1f - smoothRamp(effectiveSpeedDp, config.speedFullDpPerSec, config.speedCutoffDpPerSec)
        val minGainAllowed = (1f - config.maxInsideBrake * speedWeight).coerceIn(0f, 1f)

        // 1. Inside a target: velocity-gated full deceleration across all directions + omnidirectional guidance.
        resolveSnapAimInto(
            x = x,
            y = y,
            density = safeDensity,
            snapshot = snapshot,
            allowEdgeCapture = false,
            previous = lockedTarget ?: highlightedTarget,
            config = config,
            out = aimScratch,
        )
        val insideTarget = if (aimScratch.inside) aimScratch.target else null
        val currentInsideRect = insideTarget?.rect
        if (!touchOriginCaptured) {
            touchOriginCaptured = true
            touchOriginInsideRect = currentInsideRect
        }

        if (effectiveSpeedDp > config.highlightHideSpeedDpPerSec) {
            pruneCenteredTargetIfExited(x, y, safeDensity, config, activeRect = currentInsideRect)
            if (currentInsideRect != null) {
                lastEngagedTargetRect = currentInsideRect
            } else {
                decayTransitInWhitespace(x, y, safeDt, safeDensity)
            }
            awayTravelPx = 0f
            awayTravelTargetRect = null
            highlightedTarget = null
            highlightedInside = false
            lockedTarget = null
            releaseGain(safeDt, minGainAllowed)
            return (dx * currentGain) to (dy * currentGain)
        }

        val appliedGuidance = if (insideTarget != null) {
            applyInsideTargetGuidance(
                target = insideTarget,
                x = x,
                y = y,
                dx = dx,
                dy = dy,
                stepLen = stepLenRaw,
                ballisticsMultiplier = ballisticsMultiplier,
                speedWeight = speedWeight,
                safeDt = safeDt,
                safeDensity = safeDensity,
                effectiveSpeedDp = effectiveSpeedDp,
                minGainAllowed = minGainAllowed,
                config = config,
            )
        } else {
            applyExteriorApproachSteer(
                x = x,
                y = y,
                dx = dx,
                dy = dy,
                speedWeight = speedWeight,
                safeDt = safeDt,
                safeDensity = safeDensity,
                effectiveSpeedDp = effectiveSpeedDp,
                minGainAllowed = minGainAllowed,
                snapshot = snapshot,
                config = config,
            )
        }

        if (appliedGuidance && stepLenRaw > 1e-4f) {
            enforceForwardProgressFloor(dx, dy, stepLenRaw)
        }

        if (config.showHighlight) {
            resolveSnapAimInto(
                x = x + stepScratchX,
                y = y + stepScratchY,
                density = safeDensity,
                snapshot = snapshot,
                allowEdgeCapture = config.outerSnapEnabled && effectiveSpeedDp <= config.speedCutoffDpPerSec,
                previous = highlightedTarget ?: lockedTarget,
                config = config,
                out = aimScratch,
            )
            highlightedTarget = aimScratch.target
            highlightedInside = aimScratch.inside
        } else {
            highlightedTarget = null
            highlightedInside = false
        }

        return stepScratchX to stepScratchY
    }

    /** Refreshes the resting/hover highlight (e.g., on finger lift, slider change, or scan update). */
    fun updateHover(
        x: Float,
        y: Float,
        density: Float,
        snapshot: SnapTargetSnapshot,
        active: Boolean,
        config: AssistSnapConfig = AssistSnapConfig.DEFAULT,
    ): SnapAimResult {
        if (!active || snapshot.smallTargets.isEmpty()) {
            highlightedTarget = null
            highlightedInside = false
            return SnapAimResult(null, false)
        }
        resolveSnapAimInto(
            x = x,
            y = y,
            density = density,
            snapshot = snapshot,
            allowEdgeCapture = config.outerSnapEnabled,
            previous = highlightedTarget,
            config = config,
            out = aimScratch,
        )
        val aimTarget = aimScratch.target
        val aimInside = aimScratch.inside
        pruneCenteredTargetIfExited(x, y, density, config, activeRect = aimTarget?.rect)
        if (!config.showHighlight) {
            highlightedTarget = null
            highlightedInside = false
            return SnapAimResult(null, false)
        }
        highlightedTarget = aimTarget
        highlightedInside = aimInside
        return SnapAimResult(aimTarget, aimInside)
    }

    /**
     * Resolves the click dispatch coordinate at tap time:
     * - Already inside a target: preserves exact `(x, y)` and reports target for visual confirmation;
     * - Near-miss in non-clickable whitespace within a target's safe [SnapTarget.outerRadiusPx]:
     *   snaps click point cleanly into the target interior (WYSIWYG with the highlight halo);
     * - When outer assist radius is 0 dp or pointer is outside any safe radius: returns `(x, y)` untouched.
     */
    fun resolveClickPoint(
        x: Float,
        y: Float,
        density: Float,
        snapshot: SnapTargetSnapshot,
        config: AssistSnapConfig = AssistSnapConfig.DEFAULT,
    ): ClickSnapOutcome {
        if (!x.isFinite() || !y.isFinite() || snapshot.smallTargets.isEmpty()) {
            return ClickSnapOutcome(x, y, null, wasEdgeSnapped = false)
        }
        resolveSnapAimInto(
            x = x,
            y = y,
            density = density,
            snapshot = snapshot,
            allowEdgeCapture = config.outerSnapEnabled,
            previous = highlightedTarget,
            config = config,
            out = aimScratch,
        )
        val target = aimScratch.target
        val inside = aimScratch.inside
        if (config.showHighlight) {
            highlightedTarget = target
            highlightedInside = inside
        }
        if (target == null) return ClickSnapOutcome(x, y, null, wasEdgeSnapped = false)
        if (inside) {
            return ClickSnapOutcome(x, y, target, wasEdgeSnapped = false)
        }
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val (sx, sy) = target.rect.insetClickPoint(x, y, SNAP_CLICK_INSET_DP * safeDensity)
        return ClickSnapOutcome(sx, sy, target, wasEdgeSnapped = true)
    }

    /**
     * Resolves the physical cursor settle destination on finger lift when [AssistSnapConfig.snapEnabled]
     * is true (`strengthPercent > 0`), scaling pull distance smoothly with [AssistSnapConfig.releaseCenterPullFraction]:
     * lower strengths gently nudge inward (always landing safely inside the target when lifting from outside),
     * while 80%+ locks straight to geometric center. Returns `null` when strength is 0%, after fast ballistic flicks,
     * when outside any eligible target's outer assist radius, on giant video cards, or when the scaled move is `<= 1.5 dp`.
     *
     * [idleMs] is the pause duration between the last cursor movement step and finger lift so a
     * brisk glide followed by a brief stop-and-aim before lifting decays smoothly to rest.
     */
    fun resolveReleaseSnapPoint(
        x: Float,
        y: Float,
        density: Float,
        snapshot: SnapTargetSnapshot,
        config: AssistSnapConfig = AssistSnapConfig.DEFAULT,
        idleMs: Long = 0L,
        expectedRect: SnapRect? = null,
    ): Pair<Float, Float>? {
        if (!config.snapEnabled ||
            !x.isFinite() ||
            !y.isFinite() ||
            snapshot.smallTargets.isEmpty()
        ) {
            return null
        }
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        resolveSnapAimInto(
            x = x,
            y = y,
            density = safeDensity,
            snapshot = snapshot,
            allowEdgeCapture = config.outerSnapEnabled,
            previous = highlightedTarget ?: lockedTarget,
            config = config,
            out = aimScratch,
        )
        val target = aimScratch.target ?: return null
        val inside = aimScratch.inside
        if (expectedRect != null && target.rect != expectedRect) return null
        val effectiveReleaseSpeed = computeEffectiveReleaseSpeed(releaseSpeedDpPerSec, idleMs)
        val maxReleaseSpeed = if (inside) {
            config.releaseSpeedCutoffInsideDpPerSec
        } else {
            config.releaseSpeedCutoffOutsideDpPerSec
        }
        if (effectiveReleaseSpeed > maxReleaseSpeed) return null
        if (!target.edgeCaptureEligible) return null
        if (target.rect == centeredTargetRect) return null
        val (anchorX, anchorY) = target.rect.centerSnapPoint(x, y, safeDensity)
        // A hold, lift or deferred scan can see the next target before its first MOVE.
        if (target.rect != awayTravelTargetRect &&
            alreadyLeaving(anchorX, anchorY, hypot(anchorX - x, anchorY - y), safeDensity)
        ) return null
        val pullFrac = config.releaseCenterPullFraction
        var tx = x + (anchorX - x) * pullFrac
        var ty = y + (anchorY - y) * pullFrac
        if (!inside) {
            val safeInsetX = min(SNAP_CLICK_INSET_DP * safeDensity, target.rect.width * 0.35f)
            val safeInsetY = min(SNAP_CLICK_INSET_DP * safeDensity, target.rect.height * 0.35f)
            tx = tx.coerceIn(target.rect.left + safeInsetX, target.rect.right - safeInsetX)
            ty = ty.coerceIn(target.rect.top + safeInsetY, target.rect.bottom - safeInsetY)
        }
        val moveDist = hypot(tx - x, ty - y)
        if (moveDist <= 1.5f * safeDensity) {
            centeredTargetRect = target.rect
            return null
        }
        centeredTargetRect = target.rect
        return tx to ty
    }

    /**
     * Revokes the snap-once latch only if it still points to [targetRect], so cancelling an
     * unfinished hold-triggered snap animation never clears completed latches or other targets.
     */
    fun clearCenteredTargetIfMatches(targetRect: SnapRect) {
        if (centeredTargetRect == targetRect) {
            centeredTargetRect = null
        }
    }

    /** Returns false when the most recent fast-flick velocity disqualifies hold-still snap. */
    fun isHoldSnapSpeedAllowed(config: AssistSnapConfig): Boolean =
        !hasReleaseSpeed || releaseSpeedDpPerSec <= config.releaseSpeedCutoffInsideDpPerSec

    private fun computeEffectiveReleaseSpeed(speedDpPerSec: Float, idleMs: Long): Float {
        if (speedDpPerSec <= 0f || !speedDpPerSec.isFinite()) return 0f
        val safeIdle = idleMs.coerceAtLeast(0L)
        if (safeIdle <= SNAP_RELEASE_IDLE_GRACE_MS) return speedDpPerSec
        if (safeIdle >= SNAP_RELEASE_PAUSE_MS) return 0f
        return speedDpPerSec * exp(-(safeIdle - SNAP_RELEASE_IDLE_GRACE_MS).toFloat() / SNAP_RELEASE_IDLE_TAU_MS)
    }

    /**
     * Tracks [motionSpeedDpPerSec] with normal EMA below or within the fast band, and requires
     * a second frame totaling >= [SNAP_RELEASE_DECEL_CONFIRM_SEC] only when dropping from above
     * [hideSpeedDp] to <= [hideSpeedDp] (filtering isolated jitter frames without stalling).
     * [motionDecelSec] encodes state with zero extra fields:
     * `0f` = idle, `> 0f` = pending elapsed duration (s), `< 0f` = already confirmed.
     */
    private fun updateMotionSpeed(
        speedDp: Float,
        instSpeedDp: Float,
        safeDt: Float,
        hideSpeedDp: Float,
    ) {
        val prevSpeed = motionSpeedDpPerSec
        if (instSpeedDp >= prevSpeed) {
            motionDecelSec = 0f
            motionSpeedDpPerSec = speedDp
            return
        }
        val targetSpeed = min(speedDp, instSpeedDp)
        val decayDt = if (prevSpeed <= hideSpeedDp || targetSpeed > hideSpeedDp) {
            motionDecelSec = 0f
            safeDt
        } else if (speedDp > prevSpeed) {
            motionDecelSec = 0f
            motionSpeedDpPerSec = speedDp
            return
        } else {
            val prevSec = motionDecelSec
            if (prevSec < 0f) {
                safeDt
            } else {
                val totalSec = prevSec + safeDt
                if (prevSec > 0f && totalSec >= SNAP_RELEASE_DECEL_CONFIRM_SEC) {
                    motionDecelSec = -1f
                    totalSec.coerceAtMost(0.05f)
                } else {
                    motionDecelSec = totalSec
                    return
                }
            }
        }
        motionSpeedDpPerSec = prevSpeed +
            (targetSpeed - prevSpeed) * computeVrrEmaAlpha(decayDt, SNAP_RELEASE_DECEL_TAU_SEC)
    }

    private fun releaseGain(dtSec: Float, minGain: Float) {
        stepGain(1f, dtSec, minGain)
        if (currentGain > 0.995f) currentGain = 1f
    }

    private fun stepGain(desiredGain: Float, dtSec: Float, minGain: Float) {
        if (minGain >= 1f) {
            currentGain = 1f
            return
        }
        val tau = if (desiredGain >= currentGain) SNAP_GAIN_RELEASE_TAU_SEC else SNAP_GAIN_ENGAGE_TAU_SEC
        val alpha = computeVrrEmaAlpha(dtSec, tau)
        currentGain += (desiredGain - currentGain) * alpha
        if (currentGain < minGain) currentGain = minGain
    }
}
