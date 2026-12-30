package io.github.opentouchpad

import java.util.ArrayDeque
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineVoiceControllerTest {
    private class FakeScheduler : VoiceEngineScheduler {
        data class Scheduled(val task: Runnable, val runAtMs: Long)

        private var nowMs: Long = 0L
        val pending = ArrayDeque<Scheduled>()

        fun setNow(ms: Long) {
            nowMs = ms
        }

        override fun postDelayed(task: Runnable, delayMs: Long) {
            pending.add(Scheduled(task, nowMs + delayMs))
        }

        override fun removeCallbacks(task: Runnable) {
            pending.removeIf { it.task === task }
        }

        fun runNext(): Boolean {
            val next = pending.pollFirst() ?: return false
            next.task.run()
            return true
        }

        fun pendingDelayCount(): Int = pending.size
    }

    private class FakeSession : VoiceEngineSession {
        private var boundCallbacks: VoiceEngineCallbacks? = null
        val callbacks: VoiceEngineCallbacks? get() = boundCallbacks
        var startListeningCalls = 0
        var destroyCalls = 0
        var throwOnSetCallbacks: Throwable? = null
        var onSetCallbacksSideEffect: (() -> Unit)? = null
        var throwOnStartListening: Throwable? = null
        var onStartListeningSideEffect: (() -> Unit)? = null
        var throwOnDestroy: Throwable? = null

        override fun setCallbacks(callbacks: VoiceEngineCallbacks) {
            boundCallbacks = callbacks
            onSetCallbacksSideEffect?.invoke()
            throwOnSetCallbacks?.let { throw it }
        }

        override fun startListening() {
            startListeningCalls++
            onStartListeningSideEffect?.invoke()
            throwOnStartListening?.let { throw it }
        }

        override fun destroy() {
            destroyCalls++
            throwOnDestroy?.let { throw it }
        }
    }

    private class FakeBackend : VoiceEngineBackend {
        var available = true
        var permissionGranted = true
        var availabilityChecks = 0
        var permissionChecks = 0
        var createCalls = 0
        var nextSession: VoiceEngineSession? = null
        var throwOnCreate: Throwable? = null
        val createdSessions = mutableListOf<FakeSession>()

        override fun isOnDeviceAvailable(): Boolean {
            availabilityChecks++
            return available
        }

        override fun hasRecordAudioPermission(): Boolean {
            permissionChecks++
            return permissionGranted
        }

        override fun createSession(): VoiceEngineSession? {
            createCalls++
            throwOnCreate?.let { throw it }
            val session = nextSession ?: FakeSession()
            nextSession = null
            if (session is FakeSession) createdSessions.add(session)
            return session
        }
    }

    private class Harness {
        var nowMs = 1_000L
        var canRun = true
        val policy = OfflineVoicePolicy()
        val backend = FakeBackend()
        val scheduler = FakeScheduler().apply { setNow(nowMs) }
        val messages = mutableListOf<VoiceEngineMessage>()
        val recognized = mutableListOf<List<String>>()
        var onWordsSideEffect: (() -> Unit)? = null

        val controller = OfflineVoiceController(
            policy = policy,
            backend = backend,
            scheduler = scheduler,
            uptimeMs = { nowMs },
            canRun = { canRun },
            onMessage = { messages.add(it) },
            onWordsRecognized = {
                recognized.add(it)
                onWordsSideEffect?.invoke()
            },
        )

        fun advance(deltaMs: Long) {
            nowMs += deltaMs
            scheduler.setNow(nowMs)
        }
    }

    @Test
    fun createNullAndCreateThrowingNotifyOnceAndApplyHardErrorBackoff() {
        val h = Harness()
        // createSession() returns null -> hard error + toast + backoff.
        h.backend.nextSession = null
        val nullBackend = object : VoiceEngineBackend {
            override fun isOnDeviceAvailable() = true
            override fun hasRecordAudioPermission() = true
            override fun createSession(): VoiceEngineSession? = null
        }
        val nullController = OfflineVoiceController(
            policy = h.policy,
            backend = nullBackend,
            scheduler = h.scheduler,
            uptimeMs = { h.nowMs },
            canRun = { h.canRun },
            onMessage = { h.messages.add(it) },
            onWordsRecognized = {},
        )
        nullController.onRefresh()
        assertFalse(nullController.hasActiveSession)
        assertEquals(VoiceFailureKind.HARD_ERROR, h.policy.lastFailure)
        assertEquals(listOf(VoiceEngineMessage.ERROR), h.messages)

        // Within backoff window, TOUCH_DOWN skips createSession.
        val h2 = Harness()
        h2.backend.throwOnCreate = IllegalStateException("binder dead")
        h2.controller.onRefresh()
        assertFalse(h2.controller.hasActiveSession)
        assertEquals(1, h2.backend.createCalls)
        assertEquals(VoiceFailureKind.HARD_ERROR, h2.policy.lastFailure)
        assertEquals(listOf(VoiceEngineMessage.ERROR), h2.messages)

        h2.advance(500L)
        h2.controller.onTouchDown()
        assertEquals(1, h2.backend.createCalls)

        // REFRESH bypasses backoff; second hard error within toast cooldown suppresses duplicate toast.
        h2.controller.onRefresh()
        assertEquals(2, h2.backend.createCalls)
        assertEquals(listOf(VoiceEngineMessage.ERROR), h2.messages)
    }

    @Test
    fun setCallbacksThrowingCleansUpActiveOrReplacedSessionWithoutLeaking() {
        // Case A: session is still current when setCallbacks throws.
        val h = Harness()
        val failingSession = FakeSession().apply {
            throwOnSetCallbacks = RuntimeException("listener bind failed")
        }
        h.backend.nextSession = failingSession
        h.controller.onRefresh()
        assertFalse(h.controller.hasActiveSession)
        assertEquals(1, failingSession.destroyCalls)
        assertEquals(0, failingSession.startListeningCalls)
        assertEquals(VoiceFailureKind.HARD_ERROR, h.policy.lastFailure)
        assertEquals(listOf(VoiceEngineMessage.ERROR), h.messages)

        // Case B: session was replaced re-entrantly before setCallbacks threw; must destroy orphan only.
        val h2 = Harness()
        lateinit var orphan: FakeSession
        lateinit var replacement: FakeSession
        orphan = FakeSession().apply {
            throwOnSetCallbacks = RuntimeException("late fail")
            throwOnDestroy = RuntimeException("destroy failed")
            onSetCallbacksSideEffect = {
                h2.controller.stop()
                replacement = FakeSession()
                h2.backend.nextSession = replacement
                h2.controller.start(VoiceStartTrigger.REFRESH)
            }
        }
        h2.backend.nextSession = orphan
        h2.controller.onRefresh()
        // stop() destroys orphan once; the !listenerBound orphan fallback destroys again (both swallow throwOnDestroy).
        assertEquals(2, orphan.destroyCalls)
        assertEquals(0, orphan.startListeningCalls)
        assertTrue(h2.controller.hasActiveSession)
        assertEquals(1, replacement.startListeningCalls)
        assertEquals(0, replacement.destroyCalls)
        assertEquals(VoiceFailureKind.NONE, h2.policy.lastFailure)
        assertTrue(h2.messages.isEmpty())
    }

    @Test
    fun startListeningThrowingAndDestroyThrowingRollbackSafely() {
        val h = Harness()
        val s1 = FakeSession().apply {
            throwOnStartListening = SecurityException("mic busy")
            throwOnDestroy = IllegalStateException("already gone")
        }
        h.backend.nextSession = s1
        h.controller.onRefresh()
        assertFalse(h.controller.hasActiveSession)
        assertEquals(1, s1.startListeningCalls)
        assertEquals(1, s1.destroyCalls)
        assertEquals(VoiceFailureKind.HARD_ERROR, h.policy.lastFailure)
        assertEquals(listOf(VoiceEngineMessage.ERROR), h.messages)

        // If canRun flips false before startListening throws, no error toast or hard error is recorded.
        val h2 = Harness()
        val s2 = FakeSession().apply {
            onStartListeningSideEffect = { h2.canRun = false }
            throwOnStartListening = IllegalStateException("inactive")
        }
        h2.backend.nextSession = s2
        h2.controller.onRefresh()
        assertFalse(h2.controller.hasActiveSession)
        assertEquals(1, s2.destroyCalls)
        assertEquals(VoiceFailureKind.NONE, h2.policy.lastFailure)
        assertTrue(h2.messages.isEmpty())

        // If session is replaced re-entrantly before startListening throws, new session survives.
        val h3 = Harness()
        lateinit var s3: FakeSession
        lateinit var s4: FakeSession
        s3 = FakeSession().apply {
            onStartListeningSideEffect = {
                h3.controller.stop()
                s4 = FakeSession()
                h3.backend.nextSession = s4
                h3.controller.start(VoiceStartTrigger.REFRESH)
            }
            throwOnStartListening = IllegalStateException("stale failure")
        }
        h3.backend.nextSession = s3
        h3.controller.onRefresh()
        assertTrue(h3.controller.hasActiveSession)
        assertEquals(1, s3.destroyCalls)
        assertEquals(0, s4.destroyCalls)
        assertEquals(1, s4.startListeningCalls)
        assertEquals(VoiceFailureKind.NONE, h3.policy.lastFailure)
        assertTrue(h3.messages.isEmpty())
    }

    @Test
    fun unavailableAndMissingPermissionPathsSkipExpensiveChecksAndRecover() {
        val h = Harness()
        h.backend.available = false
        h.controller.onRefresh()
        assertEquals(listOf(VoiceEngineMessage.UNAVAILABLE), h.messages)
        assertEquals(VoiceFailureKind.UNAVAILABLE, h.policy.lastFailure)

        // Repeat unavailable suppresses duplicate toast.
        h.controller.onRefresh()
        assertEquals(listOf(VoiceEngineMessage.UNAVAILABLE), h.messages)
        assertEquals(2, h.backend.availabilityChecks)

        // TOUCH_DOWN respects unavailable backoff.
        h.advance(1_000L)
        h.controller.onTouchDown()
        assertEquals(2, h.backend.availabilityChecks)

        // Available but missing permission records NO_PERMISSION.
        h.backend.available = true
        h.backend.permissionGranted = false
        h.controller.onRefresh()
        assertEquals(VoiceFailureKind.NO_PERMISSION, h.policy.lastFailure)

        // After permission backoff, TOUCH_DOWN checks permission BEFORE availability.
        val availBefore = h.backend.availabilityChecks
        val permBefore = h.backend.permissionChecks
        h.advance(OfflineVoicePolicy.NO_PERMISSION_BACKOFF_MS)
        h.controller.onTouchDown()
        assertEquals(availBefore, h.backend.availabilityChecks)
        assertEquals(permBefore + 1, h.backend.permissionChecks)

        // Granting permission allows recovery on REFRESH.
        h.backend.permissionGranted = true
        h.controller.onRefresh()
        assertTrue(h.controller.hasActiveSession)
        assertEquals(VoiceFailureKind.NONE, h.policy.lastFailure)

        // Revoking permission before a subsequent REFRESH stops active session cleanly.
        h.backend.permissionGranted = false
        h.controller.onRefresh()
        assertFalse(h.controller.hasActiveSession)
        assertEquals(VoiceFailureKind.NO_PERMISSION, h.policy.lastFailure)
    }

    @Test
    fun staleCallbacksAfterStopAndReplacementAreIgnored() {
        val h = Harness()
        h.controller.onRefresh()
        val s1 = h.backend.createdSessions.single()
        val cb1 = requireNotNull(s1.callbacks)

        // Stop and start replacement session s2.
        h.controller.stop()
        assertFalse(h.controller.hasActiveSession)
        assertEquals(1, s1.destroyCalls)

        h.controller.onRefresh()
        val s2 = h.backend.createdSessions[1]
        assertTrue(h.controller.hasActiveSession)

        // All stale callbacks from s1 must be ignored without touching s2 or policy.
        h.policy.onHardError(h.nowMs)
        val prevStreak = h.policy.hardErrorStreak
        cb1.onReadyForSpeech()
        assertEquals(prevStreak, h.policy.hardErrorStreak)
        cb1.onError(VoiceErrorKind.SOFT)
        cb1.onError(VoiceErrorKind.NO_PERMISSION)
        cb1.onError(VoiceErrorKind.HARD)
        cb1.onResults(listOf("click"))
        assertTrue(h.controller.hasActiveSession)
        assertEquals(0, s2.destroyCalls)
        assertTrue(h.recognized.isEmpty())
        assertEquals(0, h.scheduler.pendingDelayCount())
    }

    @Test
    fun errorAndResultCallbacksHandlePermissionRevocationCanRunDropAndRestart() {
        val h = Harness()
        h.controller.onRefresh()
        val s1 = h.backend.createdSessions.single()
        val cb1 = requireNotNull(s1.callbacks)

        // onReadyForSpeech clears prior failure state.
        h.policy.onHardError(h.nowMs)
        cb1.onReadyForSpeech()
        assertEquals(VoiceFailureKind.NONE, h.policy.lastFailure)

        // SOFT error restarts after SOFT_ERROR_RESTART_DELAY_MS.
        cb1.onError(VoiceErrorKind.SOFT)
        assertEquals(1, h.scheduler.pendingDelayCount())
        assertEquals(h.nowMs + OfflineVoiceController.SOFT_ERROR_RESTART_DELAY_MS, h.scheduler.pending.first().runAtMs)
        h.advance(OfflineVoiceController.SOFT_ERROR_RESTART_DELAY_MS)
        assertTrue(h.scheduler.runNext())
        assertEquals(2, s1.startListeningCalls)

        // SOFT error when permission revoked stops without restart.
        h.backend.permissionGranted = false
        cb1.onError(VoiceErrorKind.SOFT)
        assertFalse(h.controller.hasActiveSession)
        assertEquals(VoiceFailureKind.NO_PERMISSION, h.policy.lastFailure)
        assertEquals(0, h.scheduler.pendingDelayCount())

        // Restore session; SOFT error when canRun is false stops cleanly.
        h.backend.permissionGranted = true
        h.controller.onRefresh()
        val s2 = h.backend.createdSessions.last()
        val cb2 = requireNotNull(s2.callbacks)
        h.canRun = false
        cb2.onError(VoiceErrorKind.SOFT)
        assertFalse(h.controller.hasActiveSession)

        // NO_PERMISSION error when active notifies once; when inactive still records backoff without toast.
        h.canRun = true
        h.controller.onRefresh()
        val s3 = h.backend.createdSessions.last()
        s3.callbacks!!.onError(VoiceErrorKind.NO_PERMISSION)
        assertFalse(h.controller.hasActiveSession)
        assertEquals(VoiceFailureKind.NO_PERMISSION, h.policy.lastFailure)
        assertEquals(listOf(VoiceEngineMessage.ERROR), h.messages)

        h.controller.onRefresh()
        val s4 = h.backend.createdSessions.last()
        h.canRun = false
        s4.callbacks!!.onError(VoiceErrorKind.NO_PERMISSION)
        assertEquals(listOf(VoiceEngineMessage.ERROR), h.messages)
        assertEquals(VoiceFailureKind.NO_PERMISSION, h.policy.lastFailure)

        // HARD error when active notifies; when inactive does not record hard error or toast.
        h.canRun = true
        h.controller.onRefresh()
        val s5 = h.backend.createdSessions.last()
        h.canRun = false
        s5.callbacks!!.onError(VoiceErrorKind.HARD)
        assertEquals(VoiceFailureKind.NONE, h.policy.lastFailure)

        h.canRun = true
        h.controller.onRefresh()
        val s6 = h.backend.createdSessions.last()
        h.advance(OfflineVoicePolicy.ERROR_TOAST_COOLDOWN_MS)
        s6.callbacks!!.onError(VoiceErrorKind.HARD)
        assertEquals(VoiceFailureKind.HARD_ERROR, h.policy.lastFailure)
        assertEquals(2, h.messages.size)
    }

    @Test
    fun onResultsGuardsAndReentrantDisableAndScheduledRestartEdgeCases() {
        val h = Harness()
        h.controller.onRefresh()
        val s1 = h.backend.createdSessions.single()
        val cb1 = requireNotNull(s1.callbacks)

        // Normal result invokes callback and schedules restart.
        cb1.onResults(listOf("back"))
        assertEquals(listOf(listOf("back")), h.recognized)
        assertEquals(h.nowMs + OfflineVoiceController.RESULT_RESTART_DELAY_MS, h.scheduler.pending.first().runAtMs)
        h.advance(OfflineVoiceController.RESULT_RESTART_DELAY_MS)
        assertTrue(h.scheduler.runNext())
        assertEquals(2, s1.startListeningCalls)

        // Re-entrant disable during onWordsRecognized prevents restart and does not double-stop.
        h.onWordsSideEffect = {
            h.canRun = false
            h.controller.onFeatureDisabled()
        }
        cb1.onResults(listOf("home"))
        assertFalse(h.controller.hasActiveSession)
        assertEquals(0, h.scheduler.pendingDelayCount())

        // onResults when canRun turns false inside onWordsRecognized (without explicit stop) calls stop().
        h.canRun = true
        h.onWordsSideEffect = null
        h.controller.onRefresh()
        val s2 = h.backend.createdSessions.last()
        h.onWordsSideEffect = { h.canRun = false }
        s2.callbacks!!.onResults(listOf("click"))
        assertFalse(h.controller.hasActiveSession)
        assertEquals(1, s2.destroyCalls)

        // onResults when canRun is false before processing stops immediately.
        h.canRun = true
        h.onWordsSideEffect = null
        h.controller.onRefresh()
        val s3 = h.backend.createdSessions.last()
        h.canRun = false
        s3.callbacks!!.onResults(listOf("scroll"))
        assertEquals(3, h.recognized.size)
        assertFalse(h.controller.hasActiveSession)

        // onResults when permission revoked stops without running words.
        h.canRun = true
        h.controller.onRefresh()
        val s4 = h.backend.createdSessions.last()
        h.backend.permissionGranted = false
        s4.callbacks!!.onResults(listOf("scroll"))
        assertEquals(3, h.recognized.size)
        assertFalse(h.controller.hasActiveSession)
        assertEquals(VoiceFailureKind.NO_PERMISSION, h.policy.lastFailure)

        // onReadyForSpeech when canRun is false stops immediately.
        h.backend.permissionGranted = true
        h.controller.onRefresh()
        val s5 = h.backend.createdSessions.last()
        h.canRun = false
        s5.callbacks!!.onReadyForSpeech()
        assertFalse(h.controller.hasActiveSession)

        // Scheduled restart cancelled when permission revoked before restart runs.
        h.canRun = true
        h.controller.onRefresh()
        val s6 = h.backend.createdSessions.last()
        s6.callbacks!!.onError(VoiceErrorKind.SOFT)
        h.backend.permissionGranted = false
        assertTrue(h.scheduler.runNext())
        assertFalse(h.controller.hasActiveSession)
        assertEquals(VoiceFailureKind.NO_PERMISSION, h.policy.lastFailure)

        // Scheduled restart when canRun becomes false stops cleanly.
        h.backend.permissionGranted = true
        h.controller.onRefresh()
        val s7 = h.backend.createdSessions.last()
        s7.callbacks!!.onError(VoiceErrorKind.SOFT)
        h.canRun = false
        assertTrue(h.scheduler.runNext())
        assertFalse(h.controller.hasActiveSession)

        // Restart runnable firing after policy session cleared is a no-op.
        h.canRun = true
        h.controller.onRefresh()
        val s8 = h.backend.createdSessions.last()
        s8.callbacks!!.onError(VoiceErrorKind.SOFT)
        h.policy.endSession()
        assertTrue(h.scheduler.runNext())
        assertEquals(1, s8.startListeningCalls)

        // Defensive: policy has session id but controller session is null -> onTouchDown/onRefresh/start recover cleanly.
        h.controller.stop()
        h.policy.beginSession()
        h.canRun = false
        h.controller.onTouchDown()
        assertFalse(h.policy.hasActiveSession)
    }

    @Test
    fun startAndRefreshGuardsStopActiveSessionWhenCanRunBecomesFalse() {
        val h = Harness()
        h.controller.onRefresh()
        assertTrue(h.controller.hasActiveSession)
        // Calling start or onRefresh while already active is a no-op.
        h.controller.start(VoiceStartTrigger.REFRESH)
        h.controller.onRefresh()
        h.controller.onTouchDown()
        assertEquals(1, h.backend.createCalls)

        // onRefresh while !canRun stops session.
        h.canRun = false
        h.controller.onRefresh()
        assertFalse(h.controller.hasActiveSession)

        // start while !canRun with active session stops it.
        h.canRun = true
        h.controller.onRefresh()
        h.canRun = false
        h.controller.start(VoiceStartTrigger.TOUCH_DOWN)
        assertFalse(h.controller.hasActiveSession)

        // onTouchDown while !canRun with no session is a no-op.
        h.controller.onTouchDown()
        assertFalse(h.controller.hasActiveSession)

        // Defensive: orphaned policy session during start() when !canRun.
        h.policy.beginSession()
        h.controller.start(VoiceStartTrigger.REFRESH)
        assertFalse(h.policy.hasActiveSession)
    }
}
