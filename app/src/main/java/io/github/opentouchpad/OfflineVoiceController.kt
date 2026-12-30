package io.github.opentouchpad

internal interface VoiceEngineCallbacks {
    fun onReadyForSpeech()
    fun onError(kind: VoiceErrorKind)
    fun onResults(words: List<String>)
}

internal interface VoiceEngineSession {
    fun setCallbacks(callbacks: VoiceEngineCallbacks)
    fun startListening()
    fun destroy()
}

internal interface VoiceEngineBackend {
    fun isOnDeviceAvailable(): Boolean
    fun hasRecordAudioPermission(): Boolean
    fun createSession(): VoiceEngineSession?
}

internal interface VoiceEngineScheduler {
    fun postDelayed(task: Runnable, delayMs: Long)
    fun removeCallbacks(task: Runnable)
}

internal enum class VoiceEngineMessage {
    UNAVAILABLE,
    ERROR,
}

/**
 * Pure-JVM session lifecycle orchestrator for offline voice recognition built atop [OfflineVoicePolicy].
 * Guards against stale session callbacks, re-entrant stop/replacement during listener binding or
 * command execution, permission revocation mid-session, and throwing backend/destroy calls.
 */
internal class OfflineVoiceController(
    private val policy: OfflineVoicePolicy = OfflineVoicePolicy(),
    private val backend: VoiceEngineBackend,
    private val scheduler: VoiceEngineScheduler,
    private val uptimeMs: () -> Long,
    private val canRun: () -> Boolean,
    private val onMessage: (VoiceEngineMessage) -> Unit,
    private val onWordsRecognized: (List<String>) -> Unit,
) {
    private var session: VoiceEngineSession? = null
    private var scheduledRestartSessionId: Int = OfflineVoicePolicy.NO_SESSION

    val hasActiveSession: Boolean
        get() = policy.hasActiveSession && session != null

    private val restartRunnable = Runnable {
        val expectedSessionId = scheduledRestartSessionId
        scheduledRestartSessionId = OfflineVoicePolicy.NO_SESSION
        if (!policy.isCurrentSession(expectedSessionId)) return@Runnable
        listen(expectedSessionId)
    }

    fun onRefresh() {
        if (!canRun()) {
            stop()
        } else if (policy.hasActiveSession && session != null) {
            if (!backend.hasRecordAudioPermission()) {
                stop()
                policy.onPermissionDenied(uptimeMs())
            }
        } else {
            start(VoiceStartTrigger.REFRESH)
        }
    }

    fun onTouchDown() {
        if (!canRun()) {
            if (policy.hasActiveSession || session != null) stop()
        } else if (!policy.hasActiveSession || session == null) {
            start(VoiceStartTrigger.TOUCH_DOWN)
        }
    }

    fun start(trigger: VoiceStartTrigger) {
        if (!canRun()) {
            if (policy.hasActiveSession || session != null) stop()
            return
        }
        if (policy.hasActiveSession && session != null) return
        val now = uptimeMs()
        if (!policy.canAttemptStart(trigger, now)) return

        if (policy.shouldCheckPermissionBeforeAvailability(trigger) &&
            !backend.hasRecordAudioPermission()
        ) {
            policy.onPermissionDenied(now)
            return
        }

        if (!backend.isOnDeviceAvailable()) {
            if (policy.onUnavailable(now)) {
                onMessage(VoiceEngineMessage.UNAVAILABLE)
            }
            return
        }
        policy.onAvailable()

        if (!backend.hasRecordAudioPermission()) {
            policy.onPermissionDenied(now)
            return
        }
        policy.onPermissionGranted()

        val created = runCatching { backend.createSession() }.getOrNull()
        if (created == null) {
            if (policy.onHardError(now)) {
                onMessage(VoiceEngineMessage.ERROR)
            }
            return
        }

        val sessionId = policy.beginSession()
        session = created
        val listenerBound = runCatching {
            created.setCallbacks(object : VoiceEngineCallbacks {
                override fun onReadyForSpeech() {
                    if (!isCurrentSession(sessionId, created)) return
                    if (!canRun()) {
                        stop()
                        return
                    }
                    policy.onSessionHealthy()
                }

                override fun onError(kind: VoiceErrorKind) {
                    if (!isCurrentSession(sessionId, created)) return
                    when (kind) {
                        VoiceErrorKind.SOFT -> {
                            if (!canRun()) {
                                stop()
                            } else if (!backend.hasRecordAudioPermission()) {
                                stop()
                                policy.onPermissionDenied(uptimeMs())
                            } else {
                                policy.onSessionHealthy()
                                scheduleRestart(sessionId, SOFT_ERROR_RESTART_DELAY_MS)
                            }
                        }
                        VoiceErrorKind.NO_PERMISSION -> {
                            val shouldNotify = canRun()
                            stop()
                            if (policy.onPermissionDenied(uptimeMs(), notifyActiveFailure = shouldNotify)) {
                                onMessage(VoiceEngineMessage.ERROR)
                            }
                        }
                        VoiceErrorKind.HARD -> {
                            val shouldNotify = canRun()
                            stop()
                            if (shouldNotify && policy.onHardError(uptimeMs())) {
                                onMessage(VoiceEngineMessage.ERROR)
                            }
                        }
                    }
                }

                override fun onResults(words: List<String>) {
                    if (!isCurrentSession(sessionId, created)) return
                    if (!canRun()) {
                        stop()
                        return
                    }
                    if (!backend.hasRecordAudioPermission()) {
                        stop()
                        policy.onPermissionDenied(uptimeMs())
                        return
                    }
                    policy.onSessionHealthy()
                    onWordsRecognized(words)
                    if (!isCurrentSession(sessionId, created)) return
                    if (canRun()) {
                        scheduleRestart(sessionId, RESULT_RESTART_DELAY_MS)
                    } else {
                        stop()
                    }
                }
            })
        }.isSuccess
        if (!listenerBound) {
            if (isCurrentSession(sessionId, created)) {
                stop()
                if (policy.onHardError(now)) {
                    onMessage(VoiceEngineMessage.ERROR)
                }
            } else {
                runCatching { created.destroy() }
            }
            return
        }
        listen(sessionId)
    }

    fun stop() {
        policy.endSession()
        scheduledRestartSessionId = OfflineVoicePolicy.NO_SESSION
        scheduler.removeCallbacks(restartRunnable)
        val old = session
        session = null
        runCatching { old?.destroy() }
    }

    fun onFeatureDisabled() {
        stop()
        policy.onFeatureDisabled()
    }

    private fun isCurrentSession(sessionId: Int, instance: VoiceEngineSession): Boolean =
        policy.isCurrentSession(sessionId) && session === instance

    private fun scheduleRestart(sessionId: Int, delayMs: Long) {
        scheduler.removeCallbacks(restartRunnable)
        scheduledRestartSessionId = sessionId
        scheduler.postDelayed(restartRunnable, delayMs)
    }

    private fun listen(expectedSessionId: Int) {
        if (!policy.isCurrentSession(expectedSessionId)) return
        val current = session ?: run {
            stop()
            return
        }
        if (!canRun()) {
            stop()
            return
        }
        if (!backend.hasRecordAudioPermission()) {
            stop()
            policy.onPermissionDenied(uptimeMs())
            return
        }
        runCatching {
            current.startListening()
        }.onFailure {
            if (isCurrentSession(expectedSessionId, current)) {
                val shouldNotify = canRun()
                stop()
                if (shouldNotify && policy.onHardError(uptimeMs())) {
                    onMessage(VoiceEngineMessage.ERROR)
                }
            }
        }
    }

    companion object {
        const val SOFT_ERROR_RESTART_DELAY_MS = 1_200L
        const val RESULT_RESTART_DELAY_MS = 800L
    }
}
