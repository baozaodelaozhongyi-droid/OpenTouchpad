package io.github.opentouchpad

internal enum class VoiceStartTrigger {
    REFRESH,
    TOUCH_DOWN,
}

internal enum class VoiceFailureKind {
    NONE,
    UNAVAILABLE,
    NO_PERMISSION,
    HARD_ERROR,
}

internal enum class VoiceErrorKind {
    SOFT,
    NO_PERMISSION,
    HARD,
}

/**
 * Pure-JVM session ownership and retry-backoff policy for offline voice commands:
 * - Assigns monotonic session tokens so callbacks from destroyed/stale recognizers cannot
 *   execute commands, stop a newer session, or mutate retry state;
 * - Applies short backoff on `TOUCH_DOWN` retries after unavailable, missing-permission, or
 *   hard-error outcomes to avoid expensive per-touch checks and toast/recognizer thrash;
 * - Preserves immediate recovery on explicit `REFRESH` (expand/unlock/re-enable) and post-backoff
 *   touches, resetting backoff cleanly once a session becomes healthy or is disabled.
 */
internal class OfflineVoicePolicy(
    private val noPermissionBackoffMs: Long = NO_PERMISSION_BACKOFF_MS,
    private val unavailableBackoffMs: Long = UNAVAILABLE_BACKOFF_MS,
    private val hardErrorInitialBackoffMs: Long = HARD_ERROR_INITIAL_BACKOFF_MS,
    private val hardErrorMaxBackoffMs: Long = HARD_ERROR_MAX_BACKOFF_MS,
    private val errorToastCooldownMs: Long = ERROR_TOAST_COOLDOWN_MS,
) {
    private var nextSessionId: Int = 1
    var activeSessionId: Int = NO_SESSION
        private set
    val hasActiveSession: Boolean
        get() = activeSessionId != NO_SESSION

    var lastFailure: VoiceFailureKind = VoiceFailureKind.NONE
        private set
    var nextTouchRetryUptimeMs: Long = 0L
        private set
    var hardErrorStreak: Int = 0
        private set
    private var unavailableNotified: Boolean = false
    private var lastErrorToastUptimeMs: Long = Long.MIN_VALUE

    fun beginSession(): Int {
        val id = nextSessionId++
        activeSessionId = id
        return id
    }

    fun endSession() {
        activeSessionId = NO_SESSION
    }

    fun isCurrentSession(sessionId: Int): Boolean =
        sessionId != NO_SESSION && sessionId == activeSessionId

    fun canAttemptStart(trigger: VoiceStartTrigger, nowUptimeMs: Long): Boolean {
        if (hasActiveSession) return false
        if (trigger == VoiceStartTrigger.REFRESH) return true
        return lastFailure == VoiceFailureKind.NONE || nowUptimeMs >= nextTouchRetryUptimeMs
    }

    fun shouldCheckPermissionBeforeAvailability(trigger: VoiceStartTrigger): Boolean =
        trigger == VoiceStartTrigger.TOUCH_DOWN && lastFailure == VoiceFailureKind.NO_PERMISSION

    fun onAvailable() {
        unavailableNotified = false
        if (lastFailure == VoiceFailureKind.UNAVAILABLE) {
            lastFailure = VoiceFailureKind.NONE
            nextTouchRetryUptimeMs = 0L
        }
    }

    fun onPermissionGranted() {
        if (lastFailure == VoiceFailureKind.NO_PERMISSION) {
            lastFailure = VoiceFailureKind.NONE
            nextTouchRetryUptimeMs = 0L
        }
    }

    /** Records on-device speech unavailability. Returns true when the user should be notified once. */
    fun onUnavailable(nowUptimeMs: Long): Boolean {
        lastFailure = VoiceFailureKind.UNAVAILABLE
        hardErrorStreak = 0
        nextTouchRetryUptimeMs = nowUptimeMs + unavailableBackoffMs
        if (unavailableNotified) return false
        unavailableNotified = true
        return true
    }

    /**
     * Records missing `RECORD_AUDIO` permission with short retry backoff.
     * Returns true when an active listening failure should show the error toast (rate-limited).
     */
    fun onPermissionDenied(nowUptimeMs: Long, notifyActiveFailure: Boolean = false): Boolean {
        lastFailure = VoiceFailureKind.NO_PERMISSION
        hardErrorStreak = 0
        nextTouchRetryUptimeMs = nowUptimeMs + noPermissionBackoffMs
        return notifyActiveFailure && consumeErrorToastAllowance(nowUptimeMs)
    }

    /**
     * Records a hard recognizer failure with escalating `TOUCH_DOWN` retry backoff.
     * Returns true when the error toast should be shown (rate-limited).
     */
    fun onHardError(nowUptimeMs: Long): Boolean {
        lastFailure = VoiceFailureKind.HARD_ERROR
        hardErrorStreak = (hardErrorStreak + 1).coerceAtMost(MAX_HARD_ERROR_STREAK)
        val shift = (hardErrorStreak - 1).coerceAtMost(4)
        val backoff = (hardErrorInitialBackoffMs shl shift).coerceAtMost(hardErrorMaxBackoffMs)
        nextTouchRetryUptimeMs = nowUptimeMs + backoff
        return consumeErrorToastAllowance(nowUptimeMs)
    }

    /** Clears failure/backoff state once a session is ready or recognizes speech normally. */
    fun onSessionHealthy() {
        lastFailure = VoiceFailureKind.NONE
        hardErrorStreak = 0
        nextTouchRetryUptimeMs = 0L
        lastErrorToastUptimeMs = Long.MIN_VALUE
    }

    /** Resets all session, backoff, and notification state when the voice feature is turned off. */
    fun onFeatureDisabled() {
        endSession()
        lastFailure = VoiceFailureKind.NONE
        hardErrorStreak = 0
        nextTouchRetryUptimeMs = 0L
        unavailableNotified = false
        lastErrorToastUptimeMs = Long.MIN_VALUE
    }

    private fun consumeErrorToastAllowance(nowUptimeMs: Long): Boolean {
        if (lastErrorToastUptimeMs != Long.MIN_VALUE &&
            nowUptimeMs >= lastErrorToastUptimeMs &&
            nowUptimeMs - lastErrorToastUptimeMs < errorToastCooldownMs
        ) {
            return false
        }
        lastErrorToastUptimeMs = nowUptimeMs
        return true
    }

    companion object {
        const val NO_SESSION = 0
        const val NO_PERMISSION_BACKOFF_MS = 5_000L
        const val UNAVAILABLE_BACKOFF_MS = 15_000L
        const val HARD_ERROR_INITIAL_BACKOFF_MS = 3_000L
        const val HARD_ERROR_MAX_BACKOFF_MS = 30_000L
        const val ERROR_TOAST_COOLDOWN_MS = 15_000L
        private const val MAX_HARD_ERROR_STREAK = 8
    }
}
