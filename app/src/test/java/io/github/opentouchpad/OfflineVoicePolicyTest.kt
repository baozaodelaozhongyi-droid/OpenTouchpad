package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineVoicePolicyTest {
    @Test
    fun sessionTokensRejectNoSessionAndStaleRecognizers() {
        val policy = OfflineVoicePolicy()
        assertFalse(policy.hasActiveSession)
        assertFalse(policy.isCurrentSession(OfflineVoicePolicy.NO_SESSION))
        assertFalse(policy.isCurrentSession(1))
        assertTrue(policy.canAttemptStart(VoiceStartTrigger.REFRESH, 1_000L))
        assertTrue(policy.canAttemptStart(VoiceStartTrigger.TOUCH_DOWN, 1_000L))

        val s1 = policy.beginSession()
        assertTrue(policy.hasActiveSession)
        assertTrue(policy.isCurrentSession(s1))
        assertFalse(policy.canAttemptStart(VoiceStartTrigger.REFRESH, 1_000L))
        assertFalse(policy.canAttemptStart(VoiceStartTrigger.TOUCH_DOWN, 1_000L))

        policy.endSession()
        assertFalse(policy.hasActiveSession)
        assertFalse(policy.isCurrentSession(s1))

        val s2 = policy.beginSession()
        assertTrue(s2 > s1)
        assertFalse(policy.isCurrentSession(s1))
        assertTrue(policy.isCurrentSession(s2))
    }

    @Test
    fun unavailableDeduplicatesToastAppliesShortTouchBackoffAndRecovers() {
        val policy = OfflineVoicePolicy()
        assertTrue(policy.onUnavailable(10_000L))
        assertEquals(VoiceFailureKind.UNAVAILABLE, policy.lastFailure)
        assertEquals(10_000L + OfflineVoicePolicy.UNAVAILABLE_BACKOFF_MS, policy.nextTouchRetryUptimeMs)
        assertFalse(policy.canAttemptStart(VoiceStartTrigger.TOUCH_DOWN, 24_999L))
        assertTrue(policy.canAttemptStart(VoiceStartTrigger.TOUCH_DOWN, 25_000L))
        // Explicit REFRESH bypasses touchDown backoff so returning from settings recovers immediately.
        assertTrue(policy.canAttemptStart(VoiceStartTrigger.REFRESH, 10_500L))

        // Repeated unavailability suppresses duplicate toast.
        assertFalse(policy.onUnavailable(25_000L))
        assertFalse(policy.canAttemptStart(VoiceStartTrigger.TOUCH_DOWN, 39_999L))
        assertTrue(policy.canAttemptStart(VoiceStartTrigger.TOUCH_DOWN, 40_000L))

        // Becoming available clears unavailable notification flag and backoff.
        policy.onAvailable()
        assertEquals(VoiceFailureKind.NONE, policy.lastFailure)
        assertTrue(policy.canAttemptStart(VoiceStartTrigger.TOUCH_DOWN, 40_000L))
        assertTrue(policy.onUnavailable(50_000L))
    }

    @Test
    fun missingPermissionAppliesShortBackoffChecksPermissionFirstAndRecovers() {
        val policy = OfflineVoicePolicy()
        assertFalse(policy.onPermissionDenied(1_000L, notifyActiveFailure = false))
        assertEquals(VoiceFailureKind.NO_PERMISSION, policy.lastFailure)
        assertTrue(policy.shouldCheckPermissionBeforeAvailability(VoiceStartTrigger.TOUCH_DOWN))
        assertFalse(policy.shouldCheckPermissionBeforeAvailability(VoiceStartTrigger.REFRESH))
        assertFalse(policy.canAttemptStart(VoiceStartTrigger.TOUCH_DOWN, 5_999L))
        assertTrue(policy.canAttemptStart(VoiceStartTrigger.TOUCH_DOWN, 6_000L))
        assertTrue(policy.canAttemptStart(VoiceStartTrigger.REFRESH, 1_500L))

        // Active failure (e.g. ERROR_INSUFFICIENT_PERMISSIONS) notifies once within toast cooldown.
        assertTrue(policy.onPermissionDenied(6_000L, notifyActiveFailure = true))
        assertFalse(policy.onPermissionDenied(10_000L, notifyActiveFailure = true))
        assertTrue(policy.onPermissionDenied(21_000L, notifyActiveFailure = true))

        policy.onPermissionGranted()
        assertEquals(VoiceFailureKind.NONE, policy.lastFailure)
        assertFalse(policy.shouldCheckPermissionBeforeAvailability(VoiceStartTrigger.TOUCH_DOWN))
        assertTrue(policy.canAttemptStart(VoiceStartTrigger.TOUCH_DOWN, 21_000L))
    }

    @Test
    fun hardErrorEscalatesBackoffRateLimitsToastAndResetsOnHealthyOrDisable() {
        val policy = OfflineVoicePolicy()

        // Streak 1 -> 3s backoff, toast allowed.
        assertTrue(policy.onHardError(1_000L))
        assertEquals(1, policy.hardErrorStreak)
        assertEquals(4_000L, policy.nextTouchRetryUptimeMs)
        assertFalse(policy.canAttemptStart(VoiceStartTrigger.TOUCH_DOWN, 3_999L))
        assertTrue(policy.canAttemptStart(VoiceStartTrigger.TOUCH_DOWN, 4_000L))
        assertTrue(policy.canAttemptStart(VoiceStartTrigger.REFRESH, 1_500L))

        // Streak 2 -> 6s backoff, toast suppressed within 15s cooldown.
        assertFalse(policy.onHardError(4_000L))
        assertEquals(2, policy.hardErrorStreak)
        assertEquals(10_000L, policy.nextTouchRetryUptimeMs)

        // Streak 3 -> 12s backoff, toast still suppressed (10_000 - 1_000 < 15_000).
        assertFalse(policy.onHardError(10_000L))
        assertEquals(3, policy.hardErrorStreak)
        assertEquals(22_000L, policy.nextTouchRetryUptimeMs)

        // Streak 4 -> 24s backoff, toast allowed again (22_000 - 1_000 >= 15_000).
        assertTrue(policy.onHardError(22_000L))
        assertEquals(4, policy.hardErrorStreak)
        assertEquals(46_000L, policy.nextTouchRetryUptimeMs)

        // Streak 5 -> capped at 30s backoff.
        assertTrue(policy.onHardError(46_000L))
        assertEquals(5, policy.hardErrorStreak)
        assertEquals(76_000L, policy.nextTouchRetryUptimeMs)

        // Healthy session resets streak, backoff, and toast cooldown.
        policy.onSessionHealthy()
        assertEquals(0, policy.hardErrorStreak)
        assertEquals(VoiceFailureKind.NONE, policy.lastFailure)
        assertTrue(policy.canAttemptStart(VoiceStartTrigger.TOUCH_DOWN, 46_001L))
        assertTrue(policy.onHardError(46_001L))
        assertEquals(1, policy.hardErrorStreak)

        // Feature disable clears active session, backoff, toast cooldown, and unavailable notification.
        policy.onUnavailable(50_000L)
        policy.beginSession()
        policy.onFeatureDisabled()
        assertFalse(policy.hasActiveSession)
        assertEquals(VoiceFailureKind.NONE, policy.lastFailure)
        assertEquals(0, policy.hardErrorStreak)
        assertTrue(policy.canAttemptStart(VoiceStartTrigger.TOUCH_DOWN, 50_001L))
        assertTrue(policy.onUnavailable(50_001L))
    }
}
