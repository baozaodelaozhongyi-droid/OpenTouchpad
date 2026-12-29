package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistSensorPolicyTest {

    @Test
    fun gyroOnlySubscribesAtHighRateStrictlyWhileHeldAndAvoidsRedundantUnregister() {
        val state = AssistSensorSubscriptionState()

        // Idle with gyro-only -> stays unregistered without triggering redundant unregister.
        val idleDesired = state.desiredRate(
            disposed = false,
            active = true,
            unlocked = true,
            gyroEnabled = true,
            adaptiveEnabled = false,
            fingerDown = false,
            blocked = false,
        )
        assertNull(idleDesired)
        val idlePlan = state.planSync(idleDesired)
        assertFalse(idlePlan.unregisterPrevious)
        assertNull(idlePlan.registerRate)
        assertTrue(idlePlan.resetGyroCalibration)

        // Finger down -> subscribe at HIGH and reset calibration.
        val downDesired = state.desiredRate(
            disposed = false,
            active = true,
            unlocked = true,
            gyroEnabled = true,
            adaptiveEnabled = false,
            fingerDown = true,
            blocked = false,
        )
        assertEquals(AssistSensorRate.HIGH, downDesired)
        val downPlan = state.planSync(downDesired)
        assertFalse(downPlan.unregisterPrevious)
        assertEquals(AssistSensorRate.HIGH, downPlan.registerRate)
        assertTrue(downPlan.resetGyroCalibration)
        state.onRegistered(AssistSensorRate.HIGH, succeeded = true)
        assertEquals(AssistSensorRate.HIGH, state.registeredRate)

        // Repeated sync while still held -> no-op, keeps calibration intact.
        val steadyPlan = state.planSync(downDesired)
        assertFalse(steadyPlan.unregisterPrevious)
        assertNull(steadyPlan.registerRate)
        assertFalse(steadyPlan.resetGyroCalibration)

        // Blocked while held -> unregisters HIGH and resets calibration.
        val blockedDesired = state.desiredRate(
            disposed = false,
            active = true,
            unlocked = true,
            gyroEnabled = true,
            adaptiveEnabled = false,
            fingerDown = true,
            blocked = true,
        )
        assertNull(blockedDesired)
        val blockPlan = state.planSync(blockedDesired)
        assertTrue(blockPlan.unregisterPrevious)
        assertNull(blockPlan.registerRate)
        assertTrue(blockPlan.resetGyroCalibration)
        state.onUnregistered()

        // Re-unblocked while still held -> re-subscribes HIGH with fresh calibration.
        val unblockPlan = state.planSync(downDesired)
        assertFalse(unblockPlan.unregisterPrevious)
        assertEquals(AssistSensorRate.HIGH, unblockPlan.registerRate)
        assertTrue(unblockPlan.resetGyroCalibration)
        state.onRegistered(AssistSensorRate.HIGH, succeeded = true)

        // Release -> unregisters once; second release/suspend does NOT unregister again.
        val upPlan = state.planSync(null)
        assertTrue(upPlan.unregisterPrevious)
        assertNull(upPlan.registerRate)
        assertTrue(upPlan.resetGyroCalibration)
        state.onUnregistered()

        val redundantUpPlan = state.planSync(null)
        assertFalse(redundantUpPlan.unregisterPrevious)
        assertNull(redundantUpPlan.registerRate)

        // Failed registration leaves registeredRate null so release never calls unregister.
        state.onRegistered(AssistSensorRate.HIGH, succeeded = false)
        assertNull(state.registeredRate)
        assertFalse(state.planSync(null).unregisterPrevious)
    }

    @Test
    fun adaptiveIdlesAtLowRateSwitchesOnGyroPressAndNeverReregistersWhenInactive() {
        val state = AssistSensorSubscriptionState()

        // Adaptive-only uses LOW rate in idle and keeps LOW during touch without churn.
        val adaptiveIdle = state.desiredRate(
            disposed = false,
            active = true,
            unlocked = true,
            gyroEnabled = false,
            adaptiveEnabled = true,
            fingerDown = false,
            blocked = false,
        )
        assertEquals(AssistSensorRate.LOW, adaptiveIdle)
        val initPlan = state.planSync(adaptiveIdle)
        assertFalse(initPlan.unregisterPrevious)
        assertEquals(AssistSensorRate.LOW, initPlan.registerRate)
        state.onRegistered(AssistSensorRate.LOW, succeeded = true)

        val adaptiveTouchDown = state.desiredRate(
            disposed = false,
            active = true,
            unlocked = true,
            gyroEnabled = false,
            adaptiveEnabled = true,
            fingerDown = true,
            blocked = false,
        )
        assertEquals(AssistSensorRate.LOW, adaptiveTouchDown)
        val touchPlanAdaptiveOnly = state.planSync(adaptiveTouchDown)
        assertFalse(touchPlanAdaptiveOnly.unregisterPrevious)
        assertNull(touchPlanAdaptiveOnly.registerRate)

        // Adaptive + gyro: finger down switches LOW -> HIGH with fresh gyro calibration.
        val bothDown = state.desiredRate(
            disposed = false,
            active = true,
            unlocked = true,
            gyroEnabled = true,
            adaptiveEnabled = true,
            fingerDown = true,
            blocked = false,
        )
        assertEquals(AssistSensorRate.HIGH, bothDown)
        val upSwitchPlan = state.planSync(bothDown)
        assertTrue(upSwitchPlan.unregisterPrevious)
        assertEquals(AssistSensorRate.HIGH, upSwitchPlan.registerRate)
        assertTrue(upSwitchPlan.resetGyroCalibration)
        state.onUnregistered()
        state.onRegistered(AssistSensorRate.HIGH, succeeded = true)

        // Finger up drops HIGH -> LOW and resets gyro calibration.
        val bothUp = state.desiredRate(
            disposed = false,
            active = true,
            unlocked = true,
            gyroEnabled = true,
            adaptiveEnabled = true,
            fingerDown = false,
            blocked = false,
        )
        assertEquals(AssistSensorRate.LOW, bothUp)
        val downSwitchPlan = state.planSync(bothUp)
        assertTrue(downSwitchPlan.unregisterPrevious)
        assertEquals(AssistSensorRate.LOW, downSwitchPlan.registerRate)
        assertTrue(downSwitchPlan.resetGyroCalibration)
        state.onUnregistered()
        state.onRegistered(AssistSensorRate.LOW, succeeded = true)

        // Inactive, locked, or disposed drops directly to null.
        assertNull(state.desiredRate(disposed = false, active = false, unlocked = true, gyroEnabled = true, adaptiveEnabled = true, fingerDown = true, blocked = false))
        assertNull(state.desiredRate(disposed = false, active = true, unlocked = false, gyroEnabled = true, adaptiveEnabled = true, fingerDown = true, blocked = false))
        assertNull(state.desiredRate(disposed = true, active = true, unlocked = true, gyroEnabled = true, adaptiveEnabled = true, fingerDown = true, blocked = false))
    }

    @Test
    fun gyroStepperCalibratesWithoutFirstSampleJumpAndResetsAcrossTransitions() {
        val stepper = AssistGyroStepper()

        // First sample calibrates baseline and emits zero movement even at steep tilt.
        assertNull(stepper.step(gx = 6.5f, gy = -4.2f, rotation = 0, nowUptimeMs = 1_000L, density = 2f))
        assertTrue(stepper.isCalibrated)

        // Within deadzone (< 0.2) -> no movement.
        assertNull(stepper.step(gx = 6.65f, gy = -4.05f, rotation = 0, nowUptimeMs = 1_020L, density = 2f))

        // Tilted beyond deadzone -> exact velocity with clamped dt.
        val step = stepper.step(gx = 7.5f, gy = -5.2f, rotation = 0, nowUptimeMs = 1_040L, density = 2f)
        assertNotNull(step)
        val expectedDelta = 1.0f * 32f * 2f * 0.02f
        assertEquals(expectedDelta, step!!.first, 0.0001f)
        assertEquals(expectedDelta, step.second, 0.0001f)

        // Long gap clamps dt to 0.05s and tilt clamps to 2.0.
        val clamped = stepper.step(gx = 15.0f, gy = -4.2f, rotation = 0, nowUptimeMs = 5_000L, density = 2f)
        assertNotNull(clamped)
        assertEquals(2.0f * 32f * 2f * 0.05f, clamped!!.first, 0.0001f)
        assertEquals(0f, clamped.second, 0.0001f)

        // Reset (e.g. touchUp -> touchDown or rate switch) recalibrates without jumping.
        stepper.reset()
        assertFalse(stepper.isCalibrated)
        assertNull(stepper.step(gx = -5.0f, gy = 3.0f, rotation = 0, nowUptimeMs = 6_000L, density = 2f))
        val afterRecal = stepper.step(gx = -4.5f, gy = 3.0f, rotation = 0, nowUptimeMs = 6_025L, density = 2f)
        assertNotNull(afterRecal)
        assertEquals(0.5f * 32f * 2f * 0.025f, afterRecal!!.first, 0.0001f)

        // Rotation change recalibrates cleanly without jumping.
        assertNull(stepper.step(gx = 3.0f, gy = 5.0f, rotation = 1, nowUptimeMs = 6_045L, density = 2f))
        assertNull(stepper.step(gx = Float.NaN, gy = 0f, rotation = 1, nowUptimeMs = 6_065L, density = 2f))
    }

    @Test
    fun adaptivePlacementAppliesOnlyOnSuccessSuppressesBusyRetriesAndRetriesOnceOnConflictClear() {
        val policy = AdaptivePlacementPolicy()

        assertEquals(AdaptivePlacementPolicy.POSTURE_LEFT, policy.classifyPosture(4.01f))
        assertEquals(AdaptivePlacementPolicy.POSTURE_CENTER, policy.classifyPosture(4.0f))
        assertEquals(AdaptivePlacementPolicy.POSTURE_CENTER, policy.classifyPosture(-4.0f))
        assertEquals(AdaptivePlacementPolicy.POSTURE_RIGHT, policy.classifyPosture(-4.01f))

        // Hold posture LEFT for <= 1500ms -> does not fire yet.
        assertNull(policy.onIdleSample(gx = 5f, nowUptimeMs = 1_000L))
        assertNull(policy.onIdleSample(gx = 5f, nowUptimeMs = 2_500L))

        // At 1501ms -> requests placement for LEFT, which fails (e.g. position locked / dragging / resizing).
        assertEquals(AdaptivePlacementPolicy.POSTURE_LEFT, policy.onIdleSample(gx = 5f, nowUptimeMs = 2_501L))
        policy.onPlacementResult(
            posture = AdaptivePlacementPolicy.POSTURE_LEFT,
            applied = false,
            nowUptimeMs = 2_501L,
            fromSensorSample = true,
        )
        assertEquals(AdaptivePlacementPolicy.NO_POSTURE, policy.appliedPosture)
        assertEquals(AdaptivePlacementPolicy.POSTURE_LEFT, policy.deferredPosture)

        // Subsequent sensor ticks in the same posture refresh freshness but do NOT busy-retry.
        for (t in listOf(2_700L, 2_900L, 3_100L, 3_300L, 3_500L)) {
            assertNull("Must not busy-retry while conflict persists at t=$t", policy.onIdleSample(gx = 5f, nowUptimeMs = t))
        }
        assertEquals(AdaptivePlacementPolicy.NO_POSTURE, policy.appliedPosture)

        // Conflict clears while posture is fresh (3_800 - 3_500 = 300ms <= 2_000ms) -> retries ONCE.
        val retry = policy.onConflictCleared(nowUptimeMs = 3_800L)
        assertEquals(AdaptivePlacementPolicy.POSTURE_LEFT, retry)
        policy.onPlacementResult(
            posture = AdaptivePlacementPolicy.POSTURE_LEFT,
            applied = true,
            nowUptimeMs = 3_800L,
            fromSensorSample = false,
        )
        assertEquals(AdaptivePlacementPolicy.POSTURE_LEFT, policy.appliedPosture)
        assertEquals(AdaptivePlacementPolicy.NO_POSTURE, policy.deferredPosture)

        // Repeated conflict clear or continued LEFT samples do not re-apply.
        assertNull(policy.onConflictCleared(nowUptimeMs = 3_900L))
        assertNull(policy.onIdleSample(gx = 5f, nowUptimeMs = 4_100L))
    }

    @Test
    fun adaptivePlacementHandlesOverlappingConflictsWithoutExtendingStaleness() {
        val policy = AdaptivePlacementPolicy()

        assertNull(policy.onIdlePosture(AdaptivePlacementPolicy.POSTURE_RIGHT, nowUptimeMs = 0L))
        assertEquals(
            AdaptivePlacementPolicy.POSTURE_RIGHT,
            policy.onIdlePosture(AdaptivePlacementPolicy.POSTURE_RIGHT, nowUptimeMs = 1_600L),
        )
        // First failure (drag + lock both active).
        policy.onPlacementResult(
            posture = AdaptivePlacementPolicy.POSTURE_RIGHT,
            applied = false,
            nowUptimeMs = 1_600L,
            fromSensorSample = true,
        )

        // Drag ends at t=2_400, still locked -> retry fails, must NOT bump confirmation timestamp.
        assertEquals(AdaptivePlacementPolicy.POSTURE_RIGHT, policy.onConflictCleared(nowUptimeMs = 2_400L))
        policy.onPlacementResult(
            posture = AdaptivePlacementPolicy.POSTURE_RIGHT,
            applied = false,
            nowUptimeMs = 2_400L,
            fromSensorSample = false,
        )
        assertEquals(AdaptivePlacementPolicy.NO_POSTURE, policy.appliedPosture)

        // Without any new sensor confirmation since t=1_600, unlock at t=3_700 (> 2000ms stale) must NOT replay.
        assertNull(policy.onConflictCleared(nowUptimeMs = 3_700L))
        assertEquals(AdaptivePlacementPolicy.NO_POSTURE, policy.deferredPosture)

        // A new RIGHT sample after expiry starts a fresh hold instead of firing immediately.
        assertNull(policy.onIdlePosture(AdaptivePlacementPolicy.POSTURE_RIGHT, nowUptimeMs = 3_800L))
        assertNull(policy.onIdlePosture(AdaptivePlacementPolicy.POSTURE_RIGHT, nowUptimeMs = 5_300L))
        assertEquals(
            AdaptivePlacementPolicy.POSTURE_RIGHT,
            policy.onIdlePosture(AdaptivePlacementPolicy.POSTURE_RIGHT, nowUptimeMs = 5_301L),
        )
    }

    @Test
    fun adaptivePlacementDropsSupersededSuspendedAndDisabledPostures() {
        val policy = AdaptivePlacementPolicy()

        // 1. Superseded by posture change before conflict clears.
        assertNull(policy.onIdlePosture(AdaptivePlacementPolicy.POSTURE_LEFT, nowUptimeMs = 100L))
        assertEquals(
            AdaptivePlacementPolicy.POSTURE_LEFT,
            policy.onIdlePosture(AdaptivePlacementPolicy.POSTURE_LEFT, nowUptimeMs = 1_700L),
        )
        policy.onPlacementResult(AdaptivePlacementPolicy.POSTURE_LEFT, applied = false, nowUptimeMs = 1_700L, fromSensorSample = true)
        // Tilt back to CENTER -> cancels deferred LEFT.
        assertNull(policy.onIdlePosture(AdaptivePlacementPolicy.POSTURE_CENTER, nowUptimeMs = 1_900L))
        assertNull(policy.onConflictCleared(nowUptimeMs = 2_000L))

        // 2. Apply CENTER, then defer RIGHT, then suspend (clearTransientState).
        assertEquals(
            AdaptivePlacementPolicy.POSTURE_CENTER,
            policy.onIdlePosture(AdaptivePlacementPolicy.POSTURE_CENTER, nowUptimeMs = 3_500L),
        )
        policy.onPlacementResult(AdaptivePlacementPolicy.POSTURE_CENTER, applied = true, nowUptimeMs = 3_500L, fromSensorSample = true)
        assertEquals(AdaptivePlacementPolicy.POSTURE_CENTER, policy.appliedPosture)

        assertNull(policy.onIdlePosture(AdaptivePlacementPolicy.POSTURE_RIGHT, nowUptimeMs = 3_700L))
        assertEquals(
            AdaptivePlacementPolicy.POSTURE_RIGHT,
            policy.onIdlePosture(AdaptivePlacementPolicy.POSTURE_RIGHT, nowUptimeMs = 5_300L),
        )
        policy.onPlacementResult(AdaptivePlacementPolicy.POSTURE_RIGHT, applied = false, nowUptimeMs = 5_300L, fromSensorSample = true)

        policy.clearTransientState()
        assertEquals(AdaptivePlacementPolicy.POSTURE_CENTER, policy.appliedPosture)
        assertNull(policy.onConflictCleared(nowUptimeMs = 5_400L))

        // 3. Disabling adaptive resets appliedPosture so re-enabling can place CENTER again.
        policy.reset()
        assertEquals(AdaptivePlacementPolicy.NO_POSTURE, policy.appliedPosture)
        assertNull(policy.onIdlePosture(AdaptivePlacementPolicy.POSTURE_CENTER, nowUptimeMs = 6_000L))
        assertEquals(
            AdaptivePlacementPolicy.POSTURE_CENTER,
            policy.onIdlePosture(AdaptivePlacementPolicy.POSTURE_CENTER, nowUptimeMs = 7_600L),
        )
    }
}
