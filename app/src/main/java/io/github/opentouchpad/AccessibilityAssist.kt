package io.github.opentouchpad

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.KeyEvent
import android.view.Surface
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.widget.Toast
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.hypot

internal interface VoiceRecognizerSession {
    fun setListener(listener: RecognitionListener)
    fun startListening(intent: Intent)
    fun destroy()
}

internal interface VoiceRecognizerBackend {
    fun isOnDeviceAvailable(): Boolean
    fun hasRecordAudioPermission(): Boolean
    fun createRecognizer(): VoiceRecognizerSession?
}

internal interface AssistSensorBackend {
    fun register(rate: AssistSensorRate, listener: SensorEventListener): Boolean
    fun unregister(listener: SensorEventListener)
}

/** Optional assistance. All callbacks and node ownership are confined to the main thread. */
internal class AccessibilityAssist(
    private val service: AccessibilityService,
    private val prefs: Prefs,
    private val active: () -> Boolean,
    private val position: () -> Pair<Float, Float>,
    private val move: (Float, Float) -> Unit,
    private val click: () -> Unit,
    private val action: (PadAction) -> Unit,
    private val placePanel: (Int) -> Boolean,
    private val rotation: () -> Int,
    private val busy: () -> Boolean = { false },
    private val panelBounds: () -> SnapRect? = { null },
    private val onSnapHighlightChanged: (SnapTarget?, Boolean) -> Unit = { _, _ -> },
    private val allowOwnPackageScan: () -> Boolean = { false },
    private val asyncScanning: Boolean = false,
    private val screenBounds: () -> Pair<Int, Int> = { 0 to 0 },
    private val canHoldSnap: () -> Boolean = { true },
    private var scanExecutor: ThreadPoolExecutor? = null,
    private val uptimeMs: () -> Long = SystemClock::uptimeMillis,
    private val isUnlocked: (() -> Boolean)? = null,
    private val voiceBackendOverride: VoiceRecognizerBackend? = null,
    private val onMessage: ((Int) -> Unit)? = null,
    private val windowLayersOverrideForTest: (() -> List<SnapWindowLayer>)? = null,
    private val sensorBackendOverride: AssistSensorBackend? = null,
    private val onVibrateForTest: ((LongArray, IntArray) -> Unit)? = null,
    private val isExternalSwitchEvent: (KeyEvent) -> Boolean = { it.isExternalSwitchKey() },
) : SensorEventListener {
    private val handler = Handler(Looper.getMainLooper())
    private val sensors = service.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val vibrator = service.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    private val targets = ArrayList<AccessibilityNodeInfo>()
    private val targetRects = java.util.IdentityHashMap<AccessibilityNodeInfo, Rect>()
    private val targetScanner = AccessibilityTargetScanner(
        service = service,
        screenBounds = screenBounds,
        windowLayersOverrideForTest = windowLayersOverrideForTest,
    )
    private val snapState = MutableSnapAssistState()
    private var snapConfig: AssistSnapConfig = AssistSnapConfig.DEFAULT
    private var lastNotifiedHighlightRect: SnapRect? = null
    private var lastNotifiedEdgeCapture: Boolean = false
    private var movedPxSinceTouchDown: Float = 0f
    private var lastAdjustUptimeMs: Long = 0L
    private var pendingReleaseSnapDeadlineMs: Long = 0L
    private var pendingReleaseSnapIdleMs: Long = 0L
    private var pendingReleaseSnapX: Float = Float.NaN
    private var pendingReleaseSnapY: Float = Float.NaN
    private var holdSnapArmed = false
    private var holdSnapWaitingScan = false
    private var holdSnapDeadlineMs: Long = 0L
    private var holdSnapFallbackDeadlineMs: Long = 0L
    private var holdSnapAnchorX: Float = Float.NaN
    private var holdSnapAnchorY: Float = Float.NaN
    private var holdSnapTargetRect: SnapRect? = null
    private val holdSnapJitter = HoldSnapJitterGuard()
    private var activeSnapTargetRect: SnapRect? = null
    private var activeSnapFromHold = false
    private var applyingCenterSnapMove = false
    private var centerSnapExpectedX: Float = Float.NaN
    private var centerSnapExpectedY: Float = Float.NaN
    private var centerSnapAnim: ValueAnimator? = null
    private val pendingFocusNext = PendingFocusNextTracker()
    private val pendingFocusNextTimeoutRunnable = Runnable { clearPendingFocusNext() }
    private var lastFocusNextRect: SnapRect? = null
    private var lastFocusNextX: Float = Float.NaN
    private var lastFocusNextY: Float = Float.NaN
    private var focusedBounds: Rect? = null
    private var lastFocusTime = 0L
    private var targetBounds: Rect? = null
    private var fingerDown = false
    private var blocked = false
    private var motionHapticTime = 0L
    private val sensorSubState = AssistSensorSubscriptionState()
    private val gyroStepper = AssistGyroStepper()
    private val adaptivePolicy = AdaptivePlacementPolicy()
    private val sensorBackend: AssistSensorBackend by lazy { sensorBackendOverride ?: defaultSensorBackend() }
    private val voiceBackend: VoiceRecognizerBackend by lazy { voiceBackendOverride ?: defaultVoiceBackend() }
    private val voiceController = OfflineVoiceController(
        policy = OfflineVoicePolicy(),
        backend = object : VoiceEngineBackend {
            override fun isOnDeviceAvailable(): Boolean = voiceBackend.isOnDeviceAvailable()
            override fun hasRecordAudioPermission(): Boolean = voiceBackend.hasRecordAudioPermission()
            override fun createSession(): VoiceEngineSession? =
                voiceBackend.createRecognizer()?.let(::adaptVoiceSession)
        },
        scheduler = object : VoiceEngineScheduler {
            override fun postDelayed(task: Runnable, delayMs: Long) {
                handler.postDelayed(task, delayMs)
            }

            override fun removeCallbacks(task: Runnable) {
                handler.removeCallbacks(task)
            }
        },
        uptimeMs = uptimeMs,
        canRun = { !disposed && enabled("voice") && active() && unlocked() },
        onMessage = { kind ->
            message(
                when (kind) {
                    VoiceEngineMessage.UNAVAILABLE -> R.string.assist_voice_unavailable
                    VoiceEngineMessage.ERROR -> R.string.assist_voice_error
                },
            )
        },
        onWordsRecognized = { words ->
            val actions = service.resources.getStringArray(R.array.assist_voice_actions)
            val phrases = service.resources.getStringArray(R.array.assist_voice_phrases)
            words.firstNotNullOfOrNull { VoiceCommands.action(it, actions, phrases) }?.let(::execute)
        },
    )
    private val scanAsyncExecutor = object : TargetScanAsyncExecutor {
        override fun execute(task: Runnable) {
            ensureScanExecutor().execute(task)
        }

        override fun clearPending() {
            scanExecutor?.queue?.clear()
        }

        override fun shutdownNow() {
            scanExecutor?.shutdownNow()
            scanExecutor = null
        }
    }
    private val targetScanCoordinator = TargetScanCoordinator(
        host = object : TargetScanHost {
            override val isDisposed: Boolean get() = disposed
            override val isActive: Boolean get() = active()
            override val isAsyncMode: Boolean get() = asyncScanning && !enabled("talkback")
            override val needsTargetScan: Boolean get() = needsTargetScan()
            override val canUseTargetCache: Boolean get() = canUseTargetCache()
            override val hasActivePendingFocusNext: Boolean get() = pendingFocusNext.isActive

            override fun isPendingFocusNextNeedsRescan(completedScanId: Int, nowUptimeMs: Long): Boolean =
                pendingFocusNext.needsRescan(completedScanId) && !pendingFocusNext.isExpired(nowUptimeMs)

            override fun isPendingFocusNextStillValid(nowUptimeMs: Long): Boolean =
                pendingFocusNext.isActive && !pendingFocusNext.isExpired(nowUptimeMs)

            override fun clearPendingFocusNext() = this@AccessibilityAssist.clearPendingFocusNext()

            @Suppress("DEPRECATION")
            override fun runSyncScan(buildFocusNextEagerly: Boolean): TargetScanResult {
                targets.forEach { it.recycle() }
                targets.clear()
                targetRects.clear()
                focusedBounds = null
                val snapDensity = service.resources.displayMetrics.density
                val (screenW, screenH) = targetScanner.resolveRealScreenSize()
                val includeTalkback = enabled("talkback")
                return targetScanner.collectTargetsSync(
                    ownPkg = service.packageName,
                    allowOwnPackage = allowOwnPackageScan(),
                    density = snapDensity,
                    screenW = screenW,
                    screenH = screenH,
                    panelRect = panelBounds(),
                    includeTalkback = includeTalkback,
                    retainTargets = if (includeTalkback) targets else null,
                    retainTargetRects = if (includeTalkback) targetRects else null,
                    includeSnap = enabled("snap"),
                    buildFocusNextEagerly = buildFocusNextEagerly,
                )
            }

            override fun prepareAsyncScan(buildFocusNextEagerly: Boolean): () -> TargetScanResult {
                val snapDensity = service.resources.displayMetrics.density
                val (screenW, screenH) = targetScanner.resolveRealScreenSize()
                val panelSnapRect = panelBounds()
                val allowOwn = allowOwnPackageScan()
                val ownPkg = service.packageName
                val includeSnap = enabled("snap")
                return {
                    targetScanner.collectTargetsOffThread(
                        ownPkg = ownPkg,
                        allowOwnPackage = allowOwn,
                        density = snapDensity,
                        screenW = screenW,
                        screenH = screenH,
                        panelRect = panelSnapRect,
                        includeSnap = includeSnap,
                        buildFocusNextEagerly = buildFocusNextEagerly,
                    )
                }
            }

            override fun onAsyncResultApplied(result: TargetScanResult, scanId: Int, willRescan: Boolean) {
                val animRect = activeSnapTargetRect
                if (animRect != null && result.snapSnapshot.smallTargets.none { it.rect == animRect }) {
                    cancelCenterSnap()
                }
                val holdRect = holdSnapTargetRect
                if (holdRect != null && result.snapSnapshot.smallTargets.none { it.rect == holdRect }) {
                    clearHoldSnap()
                }
                val movedByFocusNext = tryConsumePendingFocusNext(
                    scanId = scanId,
                    keepIfRescanPending = willRescan,
                )
                if (enabled("snap") && active() && !blocked) {
                    if (movedByFocusNext) {
                        updateSnapHover()
                    } else if (!tryConsumePendingReleaseSnap(keepIfRescanPending = willRescan) &&
                        !tryConsumePendingHoldSnap(keepIfRescanPending = willRescan)
                    ) {
                        updateSnapHover()
                    }
                }
            }
        },
        scheduler = object : TargetScanScheduler {
            override fun post(task: Runnable) {
                handler.post(task)
            }

            override fun postDelayed(task: Runnable, delayMs: Long) {
                handler.postDelayed(task, delayMs)
            }

            override fun postAtTime(task: Runnable, uptimeMs: Long) {
                handler.postAtTime(task, uptimeMs)
            }

            override fun removeCallbacks(task: Runnable) {
                handler.removeCallbacks(task)
            }
        },
        executor = scanAsyncExecutor,
        uptimeMs = uptimeMs,
        debounceClockMs = SystemClock::uptimeMillis,
    )
    private val dwellEdgeController = DwellEdgeController(
        host = object : DwellEdgeHost {
            override val isDisposed: Boolean get() = disposed
            override val isActive: Boolean get() = active()
            override val isBlocked: Boolean get() = blocked
            override val isFingerDown: Boolean get() = fingerDown
            override val isDwellEnabled: Boolean get() = enabled("dwell")
            override val isRelayEnabled: Boolean get() = enabled("relay")
            override val isAdvancedHapticsEnabled: Boolean get() = enabled("advanced_haptics")
            override val dwellDelayMs: Long get() = prefs.dwellDelayMs.toLong()
            override val density: Float get() = this@AccessibilityAssist.density
            override fun position(): Pair<Float, Float> = this@AccessibilityAssist.position()
            override fun targetBounds(): SnapRect? = targetBounds?.toSnapRect()
            override fun onDwellMotionCheck() = onMotion()
            override fun onDwellClick() = click()
            override fun onDwellHapticPulse() = vibrate(longArrayOf(0, 10), intArrayOf(0, 55))
            override fun onEdgeMove(dx: Float, dy: Float) = move(dx, dy)
        },
        scheduler = object : DwellEdgeScheduler {
            override fun postDelayed(task: Runnable, delayMs: Long) {
                handler.postDelayed(task, delayMs)
            }

            override fun removeCallbacks(task: Runnable) {
                handler.removeCallbacks(task)
            }
        },
        uptimeMs = uptimeMs,
    )
    private val consumedKeys = HashSet<Long>()
    private var disposed = false
    private var featureKeys = emptySet<String>()
    private var receiverRegistered = false
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_PRESENT) refresh()
        }
    }
    private val holdSnapRunnable = Runnable {
        if (holdSnapWaitingScan) {
            clearHoldSnap()
            return@Runnable
        }
        if (!holdSnapArmed) return@Runnable
        holdSnapArmed = false
        tryRunHoldSnap(fromScanCallback = false, keepIfRescanPending = false)
    }
    private val density get() = service.resources.displayMetrics.density

    private fun Rect.toSnapRect(): SnapRect = SnapRect(left, top, right, bottom)

    fun enabled(key: String) = key in featureKeys

    internal fun snapTargetCountForTest(): Int = targetScanCoordinator.scanResult.snapSnapshot.smallTargets.size
    internal fun lastSnapSteerForTest(): Float = snapState.lastApproachSteerPx
    internal fun currentSnapConfigForTest(): AssistSnapConfig = snapConfig
    internal fun hasBuiltFocusNextCandidatesForTest(): Boolean = targetScanCoordinator.scanResult.hasBuiltFocusNextForTest()
    internal var motionTargetHitTestCountForTest: Int = 0
        private set
    internal var dwellMaintenanceCountForTest: Int = 0
        private set
    internal fun hasTargetBoundsForTest(): Boolean = targetBounds != null
    internal fun hasDwellBoundsForTest(): Boolean = dwellEdgeController.hasDwellBounds
    internal fun dwellFiredForTest(): Boolean = dwellEdgeController.dwellFired
    internal fun dwellStartForTest(): Long = dwellEdgeController.dwellStart
    internal fun currentSensorRateForTest(): AssistSensorRate? = sensorSubState.registeredRate
    internal fun appliedAdaptivePostureForTest(): Int = adaptivePolicy.appliedPosture

    private fun needsTargetScan(): Boolean =
        enabled("snap") || enabled("talkback") || enabled("advanced_haptics") || enabled("dwell")

    private fun canUseTargetCache(): Boolean =
        needsTargetScan() || enabled("switch") || enabled("gestures")

    private fun clearPendingFocusNext() {
        handler.removeCallbacks(pendingFocusNextTimeoutRunnable)
        pendingFocusNext.clear()
    }

    private fun clearLastFocusNext() {
        lastFocusNextRect = null
        lastFocusNextX = Float.NaN
        lastFocusNextY = Float.NaN
    }

    fun refresh() {
        if (disposed) return
        val prevTalkback = enabled("talkback")
        targetScanner.invalidateLauncherCache()
        featureKeys = listOf("snap", "dwell", "relay", "gyro", "voice", "switch", "adaptive", "advanced_haptics", "gestures", "talkback")
            .filter { prefs.featureEnabled(it) }.toSet()
        snapConfig = AssistSnapConfig.fromSettings(
            strengthPercent = prefs.assistSnapStrength,
            brakePercent = prefs.assistSnapBrake,
            radiusDp = prefs.assistSnapRadiusDp,
            showHighlight = prefs.assistSnapHighlight,
        )
        cancelPendingSnap()
        clearPendingFocusNext()
        clearLastFocusNext()
        if (!receiverRegistered && (enabled("voice") || enabled("gyro") || enabled("adaptive"))) {
            val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
            if (Build.VERSION.SDK_INT >= 33) service.registerReceiver(unlockReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else service.registerReceiver(unlockReceiver, filter)
            receiverRegistered = true
        }
        if (receiverRegistered && !enabled("voice") && !enabled("gyro") && !enabled("adaptive")) {
            runCatching { service.unregisterReceiver(unlockReceiver) }
            receiverRegistered = false
        }
        if (!enabled("relay")) {
            dwellEdgeController.clearEdgeVelocity()
        }
        if (!enabled("switch")) {
            consumedKeys.clear()
        }
        dwellEdgeController.cancelDwellTick()
        targetScanCoordinator.markDirtyForRefresh()
        targetBounds = null
        dwellEdgeController.resetDwell()
        if (!enabled("snap") || !snapConfig.showHighlight) {
            clearSnapHighlight()
        } else if (active() && !blocked) {
            updateSnapHover()
        }
        if (!needsTargetScan() || enabled("talkback") != prevTalkback) {
            clearTargets()
        }
        if (needsTargetScan() && active()) {
            targetScanCoordinator.trigger(force = true)
        }
        if (!enabled("adaptive")) {
            adaptivePolicy.reset()
        } else if (!active() || !unlocked()) {
            adaptivePolicy.clearTransientState()
        }
        syncSensors()
        if (!enabled("voice")) {
            voiceController.onFeatureDisabled()
        } else {
            voiceController.onRefresh()
        }
        if (fingerDown && enabled("dwell")) dwellEdgeController.scheduleDwellTick()
    }

    fun invalidateTargets(immediate: Boolean = false, clearHighlight: Boolean = false) {
        targetBounds = null
        targetScanCoordinator.invalidate(
            immediate = immediate,
            clearHighlight = clearHighlight,
            onClearHighlight = {
                clearPendingFocusNext()
                clearLastFocusNext()
                cancelPendingSnap()
                clearSnapHighlight(keepMotion = fingerDown)
                dwellEdgeController.resetDwellForContentChange()
            },
        )
    }

    internal fun cancelPendingSnap() {
        cancelCenterSnap()
        clearPendingReleaseSnap()
        clearHoldSnap()
    }

    private fun clearHoldSnap(resetJitter: Boolean = true) {
        if (holdSnapArmed || holdSnapWaitingScan) {
            handler.removeCallbacks(holdSnapRunnable)
        }
        holdSnapArmed = false
        holdSnapWaitingScan = false
        holdSnapDeadlineMs = 0L
        holdSnapFallbackDeadlineMs = 0L
        holdSnapAnchorX = Float.NaN
        holdSnapAnchorY = Float.NaN
        holdSnapTargetRect = null
        if (resetJitter) holdSnapJitter.reset()
    }

    private fun armHoldSnap(targetRect: SnapRect?, delayMs: Long) {
        val safeDelayMs = delayMs.coerceIn(HoldSnapTiming.FAST_PAUSE_MS, HoldSnapTiming.BASE_PAUSE_MS)
        holdSnapArmed = true
        holdSnapFallbackDeadlineMs = if (safeDelayMs < HoldSnapTiming.BASE_PAUSE_MS) {
            SystemClock.uptimeMillis() + HoldSnapTiming.BASE_PAUSE_MS
        } else {
            0L
        }
        holdSnapAnchorX = Float.NaN
        holdSnapAnchorY = Float.NaN
        holdSnapTargetRect = targetRect
        holdSnapJitter.begin(targetRect)
        handler.postDelayed(holdSnapRunnable, safeDelayMs)
    }

    private fun canSnapNow(): Boolean =
        !disposed && enabled("snap") && active() && !blocked && snapConfig.snapEnabled && !busy()

    private fun canRunHoldSnapNow(): Boolean =
        fingerDown && canSnapNow() && canHoldSnap() && movedPxSinceTouchDown >= 0.5f * density

    private fun isWithinHoldDist(x: Float, y: Float, refX: Float, refY: Float): Boolean =
        !refX.isFinite() || !refY.isFinite() ||
            hypot(x - refX, y - refY) <= HOLD_SNAP_CANCEL_DIST_DP * density

    private fun tryRunHoldSnap(fromScanCallback: Boolean, keepIfRescanPending: Boolean): Boolean {
        if (!canRunHoldSnapNow()) {
            clearHoldSnap()
            return false
        }
        val (x, y) = position()
        if (!isWithinHoldDist(x, y, holdSnapAnchorX, holdSnapAnchorY)) {
            clearHoldSnap()
            return false
        }
        if (!snapState.isHoldSnapSpeedAllowed(snapConfig)) {
            clearHoldSnap()
            return false
        }
        val snapshot = targetScanCoordinator.scanResult.snapSnapshot
        val expectedHoldRect = holdSnapTargetRect
        if (expectedHoldRect != null && snapshot.smallTargets.none { it.rect == expectedHoldRect }) {
            clearHoldSnap()
            return false
        }
        val fallbackDeadlineMs = holdSnapFallbackDeadlineMs
        val lowSpeedInsideEligible = expectedHoldRect != null &&
            expectedHoldRect != snapState.centeredTargetRect &&
            x.isFinite() &&
            y.isFinite() &&
            expectedHoldRect.contains(x, y)
        val action = HoldSnapTiming.resolveCallbackDecision(
            fromScanCallback = fromScanCallback,
            fallbackDeadlineMs = fallbackDeadlineMs,
            nowMs = SystemClock.uptimeMillis(),
            lowSpeedInsideEligible = lowSpeedInsideEligible,
            scanSettled = !targetScanCoordinator.targetsDirty && !targetScanCoordinator.scanInFlight,
        )
        if (action == HoldSnapTiming.CallbackAction.DEFER) {
            // Keep holdSnapFallbackDeadlineMs so a confirmed low-speed inside snap at the 75ms cutoff
            // can still use the bounded first frame; resolveCallbackDecision never defers past it.
            holdSnapArmed = true
            handler.postAtTime(holdSnapRunnable, fallbackDeadlineMs)
            return false
        }
        holdSnapFallbackDeadlineMs = 0L
        if (snapshot.smallTargets.isNotEmpty()) {
            val settle = snapState.resolveReleaseSnapPoint(
                x = x,
                y = y,
                density = density,
                snapshot = snapshot,
                config = snapConfig,
                idleMs = 0L,
                expectedRect = expectedHoldRect,
            )
            if (settle != null) {
                val targetRect = snapState.centeredTargetRect
                if (expectedHoldRect != null && targetRect != expectedHoldRect) {
                    clearHoldSnap()
                    return false
                }
                val keepJitter = expectedHoldRect != null && holdSnapJitter.matchesTarget(expectedHoldRect)
                clearHoldSnap(resetJitter = !keepJitter)
                animateCursorToCenter(
                    settle.first,
                    settle.second,
                    targetRect = targetRect,
                    fromHold = true,
                    fastHoldStart = action == HoldSnapTiming.CallbackAction.FAST,
                )
                return true
            }
        }
        val canWait = asyncScanning && !enabled("talkback") &&
            (targetScanCoordinator.scanInFlight || targetScanCoordinator.targetsDirty)
        if (!fromScanCallback && canWait) {
            holdSnapWaitingScan = true
            holdSnapDeadlineMs = SystemClock.uptimeMillis() + PENDING_HOLD_SNAP_SCAN_WINDOW_MS
            if (!holdSnapAnchorX.isFinite() || !holdSnapAnchorY.isFinite()) {
                holdSnapAnchorX = x
                holdSnapAnchorY = y
            }
            handler.postDelayed(holdSnapRunnable, PENDING_HOLD_SNAP_SCAN_WINDOW_MS)
            if (targetScanCoordinator.targetsDirty && !targetScanCoordinator.scanInFlight) {
                targetScanCoordinator.trigger(force = false)
            }
            return false
        }
        if (fromScanCallback && keepIfRescanPending && SystemClock.uptimeMillis() <= holdSnapDeadlineMs) {
            return false
        }
        clearHoldSnap()
        return false
    }

    private fun tryConsumePendingHoldSnap(keepIfRescanPending: Boolean): Boolean {
        if (!holdSnapWaitingScan) return false
        if (SystemClock.uptimeMillis() > holdSnapDeadlineMs) {
            clearHoldSnap()
            return false
        }
        return tryRunHoldSnap(fromScanCallback = true, keepIfRescanPending = keepIfRescanPending)
    }

    private fun clearPendingReleaseSnap() {
        pendingReleaseSnapDeadlineMs = 0L
        pendingReleaseSnapIdleMs = 0L
        pendingReleaseSnapX = Float.NaN
        pendingReleaseSnapY = Float.NaN
    }

    private fun tryConsumePendingReleaseSnap(keepIfRescanPending: Boolean): Boolean {
        val deadline = pendingReleaseSnapDeadlineMs
        if (deadline <= 0L) return false
        val (x, y) = position()
        val movedAway = pendingReleaseSnapX.isFinite() && pendingReleaseSnapY.isFinite() &&
            hypot(x - pendingReleaseSnapX, y - pendingReleaseSnapY) > 2f * density
        if (fingerDown || blocked || !active() || !snapConfig.snapEnabled || busy() ||
            SystemClock.uptimeMillis() > deadline || movedAway
        ) {
            clearPendingReleaseSnap()
            return false
        }
        val settle = snapState.resolveReleaseSnapPoint(
            x = x,
            y = y,
            density = density,
            snapshot = targetScanCoordinator.scanResult.snapSnapshot,
            config = snapConfig,
            idleMs = pendingReleaseSnapIdleMs,
        )
        if (settle != null) {
            val targetRect = snapState.centeredTargetRect
            clearPendingReleaseSnap()
            animateCursorToCenter(settle.first, settle.second, targetRect = targetRect, fromHold = false)
            return true
        }
        if (!keepIfRescanPending) {
            clearPendingReleaseSnap()
        }
        return false
    }

    private fun clearSnapHighlight(keepMotion: Boolean = false) {
        if (keepMotion) snapState.clearTargetState() else snapState.reset()
        notifySnapHighlight(null, edgeCapture = false)
    }

    private fun notifySnapHighlight(target: SnapTarget?, edgeCapture: Boolean) {
        val nextRect = target?.rect
        if (nextRect == lastNotifiedHighlightRect && edgeCapture == lastNotifiedEdgeCapture) return
        lastNotifiedHighlightRect = nextRect
        lastNotifiedEdgeCapture = edgeCapture
        onSnapHighlightChanged(target, edgeCapture)
    }

    private fun updateSnapHover() {
        if (!enabled("snap") || blocked || !active()) {
            clearSnapHighlight()
            return
        }
        val (x, y) = position()
        val aim = snapState.updateHover(x, y, density, targetScanCoordinator.scanResult.snapSnapshot, active = true, config = snapConfig)
        if (snapConfig.showHighlight) {
            notifySnapHighlight(aim.target, edgeCapture = aim.target != null && !aim.inside)
        } else {
            notifySnapHighlight(null, edgeCapture = false)
        }
    }

    @Suppress("DEPRECATION")
    private fun clearTargets() {
        targetScanCoordinator.clearForReset()
        clearPendingFocusNext()
        clearLastFocusNext()
        cancelPendingSnap()
        targets.forEach { it.recycle() }
        targets.clear()
        targetRects.clear()
        focusedBounds = null
        clearSnapHighlight()
    }

    private fun ensureScanExecutor(): ThreadPoolExecutor {
        scanExecutor?.let { return it }
        return ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue<Runnable>(1),
        ) { runnable ->
            Thread(runnable, "OpenTouchpad-A11yScan").apply { isDaemon = true }
        }.also { scanExecutor = it }
    }

    private fun nodeBounds(node: AccessibilityNodeInfo): Rect = targetRects.getValue(node)

    private fun clearCenterSnapState(resetJitter: Boolean = true) {
        centerSnapAnim = null
        activeSnapTargetRect = null
        activeSnapFromHold = false
        centerSnapExpectedX = Float.NaN
        centerSnapExpectedY = Float.NaN
        applyingCenterSnapMove = false
        if (resetJitter) holdSnapJitter.reset()
    }

    private fun cancelCenterSnap(resetJitter: Boolean = true) {
        val anim = centerSnapAnim
        val undoHoldRect = if (activeSnapFromHold) activeSnapTargetRect else null
        clearCenterSnapState(resetJitter = resetJitter)
        if (undoHoldRect != null) {
            snapState.clearCenteredTargetIfMatches(undoHoldRect)
        }
        anim?.cancel()
    }

    private fun animateCursorToCenter(
        targetX: Float,
        targetY: Float,
        targetRect: SnapRect? = null,
        fromHold: Boolean = false,
        fastHoldStart: Boolean = false,
    ) {
        val keepJitter = fromHold && targetRect != null && holdSnapJitter.matchesTarget(targetRect)
        cancelCenterSnap(resetJitter = !keepJitter)
        val (startX, startY) = position()
        val totalDx = targetX - startX
        val totalDy = targetY - startY
        val totalDist = hypot(totalDx, totalDy)
        if (totalDist <= 1f) {
            if (keepJitter) holdSnapJitter.reset()
            return
        }
        if (!ValueAnimator.areAnimatorsEnabled()) {
            if (keepJitter) holdSnapJitter.reset()
            applyingCenterSnapMove = true
            try {
                move(totalDx, totalDy)
            } finally {
                applyingCenterSnapMove = false
            }
            if (fromHold && !disposed && enabled("snap") && active() && !blocked && snapConfig.showHighlight) {
                updateSnapHover()
            }
            return
        }
        val initialFraction = HoldSnapTiming.resolveInitialAnimFraction(
            totalDistancePx = totalDist,
            density = density,
            fastPath = fromHold && fastHoldStart,
        )
        val useFastAnim = fromHold && fastHoldStart && initialFraction > 0f
        activeSnapTargetRect = targetRect
        activeSnapFromHold = fromHold
        centerSnapExpectedX = startX
        centerSnapExpectedY = startY
        var appliedX = 0f
        var appliedY = 0f
        var cancelled = false
        val anim = ValueAnimator.ofFloat(initialFraction, 1f).apply {
            duration = HoldSnapTiming.resolveAnimDurationMs(useFastAnim)
            interpolator = DecelerateInterpolator()
            addUpdateListener { animation ->
                if (centerSnapAnim !== animation) return@addUpdateListener
                val allowedNow = if (activeSnapFromHold) {
                    fingerDown && canHoldSnap()
                } else {
                    !fingerDown
                }
                val (curX, curY) = position()
                if (!canSnapNow() || !allowedNow ||
                    !isWithinHoldDist(curX, curY, centerSnapExpectedX, centerSnapExpectedY)
                ) {
                    cancelCenterSnap()
                    return@addUpdateListener
                }
                val frac = animation.animatedValue as Float
                val nextX = totalDx * frac
                val nextY = totalDy * frac
                val stepDx = nextX - appliedX
                val stepDy = nextY - appliedY
                appliedX = nextX
                appliedY = nextY
                if (stepDx != 0f || stepDy != 0f) {
                    applyingCenterSnapMove = true
                    try {
                        move(stepDx, stepDy)
                        if (centerSnapAnim === animation) {
                            val (postX, postY) = position()
                            centerSnapExpectedX = postX
                            centerSnapExpectedY = postY
                        }
                    } finally {
                        applyingCenterSnapMove = false
                    }
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (centerSnapAnim === animation) {
                        val wasFromHold = activeSnapFromHold
                        val undoHoldRect = if (cancelled && wasFromHold) activeSnapTargetRect else null
                        clearCenterSnapState()
                        if (undoHoldRect != null) {
                            snapState.clearCenteredTargetIfMatches(undoHoldRect)
                        } else if (!cancelled && wasFromHold && !disposed && enabled("snap") && active() && !blocked && snapConfig.showHighlight) {
                            updateSnapHover()
                        }
                    }
                }
            })
        }
        centerSnapAnim = anim
        anim.start()
    }

    fun adjust(
        dx: Float,
        dy: Float,
        dragging: Boolean,
        cursorSpeedDpPerSec: Float = 0f,
        ballisticsMultiplier: Float = 1f,
        dtSec: Float = 0.016f,
        sensitivity: Float = SNAP_BASELINE_SENSITIVITY,
    ): Pair<Float, Float> {
        if (dx != 0f || dy != 0f) {
            clearPendingFocusNext()
        }
        if (!enabled("snap") || dragging || blocked) {
            cancelPendingSnap()
            if (dragging || blocked) clearSnapHighlight()
            return dx to dy
        }
        if (dx == 0f && dy == 0f) return dx to dy
        val hasActiveHoldAnim = activeSnapFromHold && centerSnapAnim != null && activeSnapTargetRect != null
        val hasPendingTarget = (holdSnapArmed || holdSnapWaitingScan) && holdSnapTargetRect != null
        val expectedTargetRect = when {
            hasActiveHoldAnim -> activeSnapTargetRect
            hasPendingTarget -> holdSnapTargetRect
            else -> null
        }
        // A slow, steady slide can stay within the jitter budget for the entire hold
        // timeout. Restart the timer on directional drift so it cannot pull mid-slide.
        val preservePendingSnap = expectedTargetRect != null &&
            canRunHoldSnapNow() &&
            snapState.isHoldSnapSpeedAllowed(snapConfig) &&
            holdSnapJitter.tryAccept(
                target = expectedTargetRect,
                dx = dx,
                dy = dy,
                density = density,
                cursorSpeedDpPerSec = cursorSpeedDpPerSec,
                sensitivity = sensitivity,
                maxSpeedDpPerSec = snapConfig.releaseSpeedCutoffInsideDpPerSec,
            ) && !holdSnapJitter.sawSameDirectionDrift
        if (!preservePendingSnap) {
            cancelPendingSnap()
            lastAdjustUptimeMs = SystemClock.uptimeMillis()
        }
        movedPxSinceTouchDown += hypot(dx, dy)
        targetScanCoordinator.trigger(force = false)
        val (x, y) = position()
        val adjusted = snapState.adjustStep(
            x = x,
            y = y,
            dx = dx,
            dy = dy,
            cursorSpeedDpPerSec = cursorSpeedDpPerSec,
            ballisticsMultiplier = ballisticsMultiplier,
            dtSec = dtSec,
            density = density,
            snapshot = targetScanCoordinator.scanResult.snapSnapshot,
            dragging = false,
            config = snapConfig,
            sensitivity = sensitivity,
        )
        notifySnapHighlight(
            snapState.highlightedTarget,
            edgeCapture = snapState.highlightedTarget != null && !snapState.highlightedInside,
        )
        val postTarget = snapState.highlightedTarget ?: snapState.lockedTarget
        val postTargetRect = postTarget?.rect
        if (preservePendingSnap &&
            postTargetRect == expectedTargetRect &&
            snapState.isHoldSnapSpeedAllowed(snapConfig)
        ) {
            if (adjusted.first.isFinite() && adjusted.second.isFinite()) {
                // Compensate only for the snap delta so user micro-jitter still counts against the hold distance.
                val driftX = adjusted.first - dx
                val driftY = adjusted.second - dy
                if (!hasActiveHoldAnim && holdSnapAnchorX.isFinite() && holdSnapAnchorY.isFinite()) {
                    holdSnapAnchorX += driftX
                    holdSnapAnchorY += driftY
                } else if (hasActiveHoldAnim && centerSnapExpectedX.isFinite() && centerSnapExpectedY.isFinite()) {
                    centerSnapExpectedX += driftX
                    centerSnapExpectedY += driftY
                }
            }
            return adjusted
        }
        if (preservePendingSnap) {
            cancelPendingSnap()
            lastAdjustUptimeMs = SystemClock.uptimeMillis()
        }
        if (canRunHoldSnapNow()) {
            val postX = x + adjusted.first
            val postY = y + adjusted.second
            val eligibleFastTarget = postTarget != null &&
                postTarget.edgeCaptureEligible &&
                postTarget.rect != snapState.centeredTargetRect &&
                targetScanCoordinator.scanResult.snapSnapshot.smallTargets.isNotEmpty() &&
                adjusted.first.isFinite() &&
                adjusted.second.isFinite() &&
                postX.isFinite() &&
                postY.isFinite() &&
                postTarget.rect.contains(postX, postY) &&
                (snapState.highlightedTarget == null || snapState.highlightedInside) &&
                snapState.isHoldSnapSpeedAllowed(snapConfig)
            val delayMs = if (eligibleFastTarget) {
                HoldSnapTiming.resolveLowSpeedDelayMs(
                    cursorSpeedDpPerSec = cursorSpeedDpPerSec,
                    dx = dx,
                    dy = dy,
                    density = density,
                    dtSec = dtSec,
                    sensitivity = sensitivity,
                    speedFullDpPerSec = snapConfig.speedFullDpPerSec,
                )
            } else {
                HoldSnapTiming.BASE_PAUSE_MS
            }
            armHoldSnap(postTargetRect, delayMs)
        }
        return adjusted
    }

    /** Resolves click-time near-miss edge snap (WYSIWYG with the active target highlight). */
    fun resolveClickPoint(x: Float, y: Float): ClickSnapOutcome {
        clearPendingFocusNext()
        cancelPendingSnap()
        if (!enabled("snap") || blocked || !active()) {
            return ClickSnapOutcome(x, y, null, wasEdgeSnapped = false)
        }
        val outcome = snapState.resolveClickPoint(x, y, density, targetScanCoordinator.scanResult.snapSnapshot, config = snapConfig)
        notifySnapHighlight(
            if (snapConfig.showHighlight) outcome.snappedTarget else null,
            edgeCapture = snapConfig.showHighlight && outcome.snappedTarget != null && outcome.wasEdgeSnapped,
        )
        return outcome
    }

    fun onMotion() {
        if (pendingFocusNext.isActive) {
            val (cx, cy) = position()
            if (blocked || !active() || pendingFocusNext.hasCursorMoved(cx, cy, density)) {
                clearPendingFocusNext()
            }
        }
        if (blocked || featureKeys.isEmpty() || !active()) return
        val (x, y) = position()
        if (!applyingCenterSnapMove && (holdSnapArmed || holdSnapWaitingScan || centerSnapAnim != null)) {
            if (holdSnapArmed && (!holdSnapAnchorX.isFinite() || !holdSnapAnchorY.isFinite())) {
                holdSnapAnchorX = x
                holdSnapAnchorY = y
            } else {
                val refX = if (centerSnapAnim != null) centerSnapExpectedX else holdSnapAnchorX
                val refY = if (centerSnapAnim != null) centerSnapExpectedY else holdSnapAnchorY
                if (!isWithinHoldDist(x, y, refX, refY)) {
                    cancelPendingSnap()
                }
            }
        }
        val talkbackEnabled = enabled("talkback")
        val advancedHapticsEnabled = enabled("advanced_haptics")
        val dwellEnabled = enabled("dwell")
        if (needsTargetScan()) {
            targetScanCoordinator.trigger(force = false)
            if (talkbackEnabled || advancedHapticsEnabled || dwellEnabled) {
                motionTargetHitTestCountForTest++
                var matchedRect: Rect? = null
                var talkbackNode: AccessibilityNodeInfo? = null
                var smallestArea = Long.MAX_VALUE
                if (talkbackEnabled) {
                    for (candidate in targets) {
                        val rect = nodeBounds(candidate)
                        val area = rect.width().toLong() * rect.height()
                        if (rect.contains(x.toInt(), y.toInt()) && area < smallestArea) {
                            talkbackNode = candidate
                            matchedRect = rect
                            smallestArea = area
                        }
                    }
                } else {
                    var matchedSnapRect: SnapRect? = null
                    for (candidate in targetScanCoordinator.scanResult.targetRects) {
                        if (candidate.contains(x, y) && candidate.area < smallestArea) {
                            matchedSnapRect = candidate
                            smallestArea = candidate.area
                        }
                    }
                    if (matchedSnapRect != null) {
                        val prev = targetBounds
                        matchedRect = if (prev != null &&
                            prev.left == matchedSnapRect.left &&
                            prev.top == matchedSnapRect.top &&
                            prev.right == matchedSnapRect.right &&
                            prev.bottom == matchedSnapRect.bottom
                        ) {
                            prev
                        } else {
                            Rect(
                                matchedSnapRect.left,
                                matchedSnapRect.top,
                                matchedSnapRect.right,
                                matchedSnapRect.bottom,
                            )
                        }
                    }
                }
                if (matchedRect != targetBounds) {
                    targetBounds = matchedRect
                    if (advancedHapticsEnabled && matchedRect != null) vibrate(longArrayOf(0, 25), intArrayOf(0, 100))
                }
                if (talkbackEnabled && talkbackNode != null && matchedRect != focusedBounds) {
                    val now = uptimeMs()
                    if (now - lastFocusTime > 300 &&
                        runCatching { talkbackNode.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS) }.getOrDefault(false)
                    ) {
                        focusedBounds = matchedRect
                        lastFocusTime = now
                    }
                }
            }
        }
        if (advancedHapticsEnabled && targetBounds == null && fingerDown) {
            val now = uptimeMs()
            if (now - motionHapticTime > 180) {
                motionHapticTime = now
                vibrate(longArrayOf(0, 6), intArrayOf(0, 30))
            }
        }
        if (dwellEnabled) {
            dwellMaintenanceCountForTest++
            dwellEdgeController.onMotion(x, y, density, targetBounds?.toSnapRect())
        }
        if (enabled("snap") && !fingerDown) updateSnapHover()
    }

    fun touchDown() {
        clearPendingFocusNext()
        cancelPendingSnap()
        movedPxSinceTouchDown = 0f
        lastAdjustUptimeMs = 0L
        snapState.beginTouch()
        if (!enabled("switch")) {
            consumedKeys.clear()
        }
        dwellEdgeController.cancelDwellTick()
        fingerDown = true
        gyroStepper.reset()
        syncSensors()
        dwellEdgeController.resetDwell()
        if (enabled("snap") && active() &&
            (targetScanCoordinator.targetsDirty || targetScanCoordinator.scanResult.snapSnapshot.smallTargets.isEmpty())
        ) {
            targetScanCoordinator.trigger(force = false)
        }
        if (enabled("voice")) {
            voiceController.onTouchDown()
        }
        if (enabled("dwell")) dwellEdgeController.scheduleDwellTick()
    }

    fun touchUp(allowReleaseSnap: Boolean = true) {
        finishTouchUp(allowReleaseSnap = allowReleaseSnap, syncSensorsAfter = true)
    }

    private fun finishTouchUp(allowReleaseSnap: Boolean, syncSensorsAfter: Boolean) {
        val movedPx = movedPxSinceTouchDown
        val lastMoveMs = lastAdjustUptimeMs
        val wasWaitingHoldScan = holdSnapWaitingScan
        movedPxSinceTouchDown = 0f
        lastAdjustUptimeMs = 0L
        clearPendingReleaseSnap()
        clearHoldSnap()
        fingerDown = false
        gyroStepper.reset()
        if (syncSensorsAfter) syncSensors()
        dwellEdgeController.stopEdge()
        if (!enabled("switch")) {
            consumedKeys.clear()
        }
        dwellEdgeController.cancelDwellTick()
        dwellEdgeController.resetDwell()
        if (activeSnapFromHold && centerSnapAnim != null) {
            val (curX, curY) = position()
            val animRect = activeSnapTargetRect
            val targetStillValid = animRect == null || targetScanCoordinator.scanResult.snapSnapshot.smallTargets.any { it.rect == animRect }
            if (allowReleaseSnap && canSnapNow() && targetStillValid &&
                isWithinHoldDist(curX, curY, centerSnapExpectedX, centerSnapExpectedY)
            ) {
                activeSnapFromHold = false
                return
            }
            cancelCenterSnap()
        }
        if (enabled("snap") && active() && !blocked) {
            if (allowReleaseSnap && snapConfig.snapEnabled && !busy() && movedPx >= 0.5f * density) {
                val now = SystemClock.uptimeMillis()
                val idleMs = if (lastMoveMs > 0L) (now - lastMoveMs).coerceAtLeast(0L) else 0L
                val (x, y) = position()
                val snapshot = targetScanCoordinator.scanResult.snapSnapshot
                val settle = snapState.resolveReleaseSnapPoint(
                    x = x,
                    y = y,
                    density = density,
                    snapshot = snapshot,
                    config = snapConfig,
                    idleMs = idleMs,
                )
                if (settle != null) {
                    val targetRect = snapState.centeredTargetRect
                    animateCursorToCenter(settle.first, settle.second, targetRect = targetRect, fromHold = false)
                    return
                }
                if (asyncScanning && !enabled("talkback") &&
                    (wasWaitingHoldScan || targetScanCoordinator.scanInFlight || targetScanCoordinator.targetsDirty)
                ) {
                    pendingReleaseSnapDeadlineMs = now + PENDING_RELEASE_SNAP_WINDOW_MS
                    pendingReleaseSnapIdleMs = idleMs
                    pendingReleaseSnapX = x
                    pendingReleaseSnapY = y
                    if (targetScanCoordinator.targetsDirty && !targetScanCoordinator.scanInFlight) {
                        targetScanCoordinator.trigger(force = false)
                    }
                }
            }
            updateSnapHover()
        }
    }

    fun setBlocked(value: Boolean) {
        val changed = blocked != value
        blocked = value
        if (changed) {
            gyroStepper.reset()
            syncSensors()
        }
        if (value) {
            clearPendingFocusNext()
            cancelPendingSnap()
            dwellEdgeController.resetDwell()
            clearSnapHighlight()
        } else if (enabled("snap") && active()) {
            updateSnapHover()
        }
    }

    fun onAdaptivePlacementConflictCleared() {
        if (disposed || !enabled("adaptive") || !active() || !unlocked() || fingerDown) return
        val now = uptimeMs()
        val posture = adaptivePolicy.onConflictCleared(now) ?: return
        val applied = placePanel(posture)
        adaptivePolicy.onPlacementResult(
            posture = posture,
            applied = applied,
            nowUptimeMs = now,
            fromSensorSample = false,
        )
    }

    fun edge(nx: Float, ny: Float, dragging: Boolean) {
        dwellEdgeController.edge(nx, ny, dragging)
    }

    private fun defaultSensorBackend(): AssistSensorBackend = object : AssistSensorBackend {
        override fun register(rate: AssistSensorRate, listener: SensorEventListener): Boolean {
            val mgr = sensors ?: return false
            val sensor = mgr.getDefaultSensor(Sensor.TYPE_GRAVITY)
                ?: mgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                ?: return false
            val samplingPeriodUs = when (rate) {
                AssistSensorRate.HIGH -> SensorManager.SENSOR_DELAY_GAME
                AssistSensorRate.LOW -> SensorManager.SENSOR_DELAY_NORMAL
            }
            return mgr.registerListener(listener, sensor, samplingPeriodUs)
        }

        override fun unregister(listener: SensorEventListener) {
            sensors?.unregisterListener(listener)
        }
    }

    private fun unregisterSensorIfNeeded() {
        if (sensorSubState.registeredRate != null) {
            sensorBackend.unregister(this)
            sensorSubState.onUnregistered()
        }
        gyroStepper.reset()
    }

    private fun syncSensors() {
        val desired = sensorSubState.desiredRate(
            disposed = disposed,
            active = active(),
            unlocked = unlocked(),
            gyroEnabled = enabled("gyro"),
            adaptiveEnabled = enabled("adaptive"),
            fingerDown = fingerDown,
            blocked = blocked,
        )
        val transition = sensorSubState.planSync(desired)
        if (transition.unregisterPrevious) {
            sensorBackend.unregister(this)
            sensorSubState.onUnregistered()
        }
        if (transition.resetGyroCalibration) {
            gyroStepper.reset()
        }
        val nextRate = transition.registerRate
        if (nextRate != null) {
            val registered = sensorBackend.register(nextRate, this)
            sensorSubState.onRegistered(nextRate, registered)
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (disposed || !active() || !unlocked()) {
            adaptivePolicy.clearTransientState()
            syncSensors()
            return
        }
        val rot = rotation()
        val rawX = event.values[0]
        val rawY = event.values[1]
        val (gx, gy) = when (rot) {
            Surface.ROTATION_90 -> -rawY to rawX
            Surface.ROTATION_180 -> -rawX to -rawY
            Surface.ROTATION_270 -> rawY to -rawX
            else -> rawX to rawY
        }
        val now = uptimeMs()
        if (enabled("gyro") && fingerDown && !blocked) {
            gyroStepper.step(gx, gy, rot, now, density)?.let { (dx, dy) ->
                move(dx, dy)
            }
        }
        if (enabled("adaptive") && !fingerDown) {
            val posture = adaptivePolicy.onIdleSample(gx, now)
            if (posture != null) {
                val applied = placePanel(posture)
                adaptivePolicy.onPlacementResult(
                    posture = posture,
                    applied = applied,
                    nowUptimeMs = now,
                    fromSensorSample = true,
                )
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    fun suspend() {
        clearPendingFocusNext()
        clearLastFocusNext()
        cancelPendingSnap()
        finishTouchUp(allowReleaseSnap = false, syncSensorsAfter = false)
        dwellEdgeController.clearDwellState()
        voiceController.stop()
        unregisterSensorIfNeeded()
        adaptivePolicy.clearTransientState()
        handler.removeCallbacksAndMessages(null)
        clearTargets()
        consumedKeys.clear()
        targetScanCoordinator.markSuspended()
    }

    fun dispose() {
        disposed = true
        suspend()
        voiceController.onFeatureDisabled()
        targetScanCoordinator.dispose()
        if (receiverRegistered) {
            runCatching { service.unregisterReceiver(unlockReceiver) }
            receiverRegistered = false
        }
    }

    private fun vibrate(timings: LongArray, amplitudes: IntArray) {
        if (!prefs.haptics) return
        if (onVibrateForTest != null) {
            onVibrateForTest.invoke(timings, amplitudes)
            return
        }
        if (vibrator?.hasVibrator() == true) {
            runCatching { vibrator?.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1)) }
        }
    }

    private fun unlocked(): Boolean =
        isUnlocked?.invoke()
            ?: ((service.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked != true)

    fun key(event: KeyEvent): Boolean {
        val keyPair = packSwitchKeyId(event.deviceId, event.keyCode)
        if (event.action == KeyEvent.ACTION_UP) {
            return consumedKeys.remove(keyPair)
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (!enabled("switch") || !active() || !unlocked() || !isExternalSwitchEvent(event)) return false
        val slot = (0..3).firstOrNull { prefs.switchKey(it) == event.keyCode } ?: return false
        // Query active window only after matching a bound external switch key to avoid per-key Binder IPC.
        @Suppress("DEPRECATION")
        val ownSettings = service.rootInActiveWindow?.let { root ->
            val own = root.packageName?.toString() == service.packageName
            root.recycle()
            own
        } == true
        if (ownSettings) return false
        consumedKeys.add(keyPair)
        if (event.repeatCount == 0) execute(prefs.switchAction(slot))
        return true
    }

    private fun canConsumeFocusNextNow(): Boolean =
        !disposed && !blocked && !busy() && active() && unlocked() && canUseTargetCache()

    private fun performFocusNextMove(x: Float, y: Float): Boolean {
        val candidates = targetScanCoordinator.scanResult.focusNextRects()
        if (candidates.isEmpty()) return false
        val target = FocusNextSelector.selectNext(
            candidates = candidates,
            x = x,
            y = y,
            density = density,
            lastFocusedRect = lastFocusNextRect,
            lastFocusedX = lastFocusNextX,
            lastFocusedY = lastFocusNextY,
        ) ?: return false
        cancelPendingSnap()
        move(target.centerX - x, target.centerY - y)
        val (postX, postY) = position()
        lastFocusNextRect = target
        lastFocusNextX = postX
        lastFocusNextY = postY
        return true
    }

    private fun executeFocusNext() {
        if (!canConsumeFocusNextNow()) {
            clearPendingFocusNext()
            return
        }
        val now = uptimeMs()
        val (x, y) = position()
        if (targetScanCoordinator.isCacheUsableForFocusNext(now)) {
            clearPendingFocusNext()
            performFocusNextMove(x, y)
            if (needsTargetScan()) {
                targetScanCoordinator.trigger(force = false)
            }
            return
        }
        if (!asyncScanning || enabled("talkback")) {
            clearPendingFocusNext()
            targetScanCoordinator.scanSync(nowUptimeMs = now, force = true, buildFocusNextEagerly = true)
            performFocusNextMove(x, y)
            return
        }
        val minScanId = if (targetScanCoordinator.scanInFlight) {
            if (targetScanCoordinator.targetsDirty || targetScanCoordinator.rescanPending) {
                targetScanCoordinator.requestRescanForPendingFocusNext()
            } else {
                targetScanCoordinator.activeScanId
            }
        } else {
            val started = targetScanCoordinator.trigger(force = true, allowOnDemand = true)
            if (!started) {
                clearPendingFocusNext()
                return
            }
            targetScanCoordinator.activeScanId
        }
        pendingFocusNext.arm(
            nowUptimeMs = now,
            generation = targetScanCoordinator.scanGeneration,
            minScanId = minScanId,
            x = x,
            y = y,
        )
        handler.removeCallbacks(pendingFocusNextTimeoutRunnable)
        handler.postDelayed(pendingFocusNextTimeoutRunnable, FocusNextSelector.PENDING_SCAN_TIMEOUT_MS)
    }

    private fun tryConsumePendingFocusNext(scanId: Int, keepIfRescanPending: Boolean): Boolean {
        if (!pendingFocusNext.isActive) return false
        val (x, y) = position()
        val decision = pendingFocusNext.evaluateOnScanComplete(
            nowUptimeMs = uptimeMs(),
            currentGeneration = targetScanCoordinator.scanGeneration,
            completedScanId = scanId,
            keepIfRescanPending = keepIfRescanPending,
            eligibleNow = canConsumeFocusNextNow(),
            x = x,
            y = y,
            density = density,
        )
        if (decision == PendingFocusNextTracker.ConsumeDecision.WAIT_FOR_RESCAN) {
            return false
        }
        handler.removeCallbacks(pendingFocusNextTimeoutRunnable)
        if (decision != PendingFocusNextTracker.ConsumeDecision.CONSUME) {
            return false
        }
        return performFocusNextMove(x, y)
    }

    fun execute(id: String) {
        if (disposed || blocked || busy() || !active() || !unlocked()) {
            clearPendingFocusNext()
            return
        }
        if (id != "focus_next") {
            clearPendingFocusNext()
        }
        when (id) {
            "focus_next" -> executeFocusNext()
            "dwell_toggle" -> prefs.setFeatureEnabled("dwell", !enabled("dwell"))
            "camera" -> runCatching { service.startActivity(Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            "wechat" -> {
                val intent = Intent(Intent.ACTION_MAIN).setClassName("com.tencent.mm", "com.tencent.mm.ui.LauncherUI").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { service.startActivity(intent) }.onFailure { message(R.string.assist_app_unavailable) }
            }
            else -> PadAction.fromId(id)?.let(action)
        }
    }

    private fun message(res: Int) {
        onMessage?.invoke(res) ?: Toast.makeText(service, res, Toast.LENGTH_LONG).show()
    }

    private fun defaultVoiceBackend(): VoiceRecognizerBackend = object : VoiceRecognizerBackend {
        override fun isOnDeviceAvailable(): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(service)

        override fun hasRecordAudioPermission(): Boolean =
            service.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        override fun createRecognizer(): VoiceRecognizerSession? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
            val sr = SpeechRecognizer.createOnDeviceSpeechRecognizer(service)
            return object : VoiceRecognizerSession {
                override fun setListener(listener: RecognitionListener) = sr.setRecognitionListener(listener)
                override fun startListening(intent: Intent) = sr.startListening(intent)
                override fun destroy() = sr.destroy()
            }
        }
    }

    private fun adaptVoiceSession(session: VoiceRecognizerSession): VoiceEngineSession = object : VoiceEngineSession {
        override fun setCallbacks(callbacks: VoiceEngineCallbacks) {
            session.setListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = callbacks.onReadyForSpeech()
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onError(error: Int) {
                    val kind = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> VoiceErrorKind.SOFT
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> VoiceErrorKind.NO_PERMISSION
                        else -> VoiceErrorKind.HARD
                    }
                    callbacks.onError(kind)
                }

                override fun onResults(results: Bundle?) {
                    val words = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    callbacks.onResults(words)
                }
            })
        }

        override fun startListening() {
            session.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, java.util.Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            })
        }

        override fun destroy() = session.destroy()
    }

    private companion object {
        private const val PENDING_RELEASE_SNAP_WINDOW_MS = 260L
        private const val PENDING_HOLD_SNAP_SCAN_WINDOW_MS = 260L
        private const val HOLD_SNAP_CANCEL_DIST_DP = 2f
    }
}

/**
 * Pure timing and initial-frame rules for hold-still snap:
 * - For eligible inside-target stops, shortens the pause from [BASE_PAUSE_MS] down to `max(50ms, 2 * dtMs)`
 *   (capped at 75ms) when normalized speed and sample interval are within low-speed/normal-cadence bounds;
 * - Defers an invalidated fast-path callback once to its original [BASE_PAUSE_MS] deadline;
 * - Gives the fast path a bounded first-frame animation offset (`<= 15%` and `<= 4dp`) over [FAST_ANIM_DURATION_MS]
 *   while leaving fallback/scan-delayed hold snaps and release snaps on the 0 -> 1 / [CENTER_SNAP_ANIM_MS] curve.
 */
internal object HoldSnapTiming {
    const val BASE_PAUSE_MS = 75L
    const val FAST_PAUSE_MS = 50L
    const val MIN_FAST_DT_SEC = 0.001f
    const val MAX_FAST_DT_SEC = 0.030f
    const val FAST_ANIM_INITIAL_FRACTION = 0.15f
    const val FAST_ANIM_MAX_INITIAL_DP = 4f
    const val FAST_ANIM_DURATION_MS = 60L
    const val CENTER_SNAP_ANIM_MS = 80L

    fun resolveLowSpeedDelayMs(
        cursorSpeedDpPerSec: Float,
        dx: Float,
        dy: Float,
        density: Float,
        dtSec: Float,
        sensitivity: Float,
        speedFullDpPerSec: Float,
    ): Long {
        if (!dtSec.isFinite() || dtSec < MIN_FAST_DT_SEC || dtSec > MAX_FAST_DT_SEC) {
            return BASE_PAUSE_MS
        }
        if (!cursorSpeedDpPerSec.isFinite() || cursorSpeedDpPerSec < 0f ||
            !dx.isFinite() || !dy.isFinite() ||
            !density.isFinite() || density <= 0f ||
            !speedFullDpPerSec.isFinite() || speedFullDpPerSec <= 0f
        ) {
            return BASE_PAUSE_MS
        }
        val sensScale = computeSnapSensitivitySpeedScale(sensitivity)
        val normalizedSpeedDp = cursorSpeedDpPerSec / sensScale
        val instSpeedDp = (hypot(dx, dy) / (density * sensScale)) / dtSec
        if (!normalizedSpeedDp.isFinite() || !instSpeedDp.isFinite() ||
            maxOf(normalizedSpeedDp, instSpeedDp) > speedFullDpPerSec
        ) {
            return BASE_PAUSE_MS
        }
        val twoSamplesMs = ceil(dtSec.toDouble() * 2000.0 - 1e-4).toLong()
        return maxOf(FAST_PAUSE_MS, twoSamplesMs).coerceAtMost(BASE_PAUSE_MS)
    }

    enum class CallbackAction {
        DEFER,
        FAST,
        NORMAL,
    }

    /** Returns [fallbackDeadlineMs] to defer once when fast mode becomes invalid before that deadline, else `0L`. */
    fun deferDeadlineMs(
        fallbackDeadlineMs: Long,
        nowMs: Long,
        fastStillValid: Boolean,
    ): Long = if (fallbackDeadlineMs > 0L && !fastStillValid && nowMs < fallbackDeadlineMs) {
        fallbackDeadlineMs
    } else {
        0L
    }

    /**
     * Separates early check execution from confirmed first-frame feedback:
     * - Early firing requires both [lowSpeedInsideEligible] and [scanSettled]; otherwise defer once to [fallbackDeadlineMs].
     * - Once at/past [fallbackDeadlineMs], never defer again and still allow bounded first-frame feedback if
     *   [lowSpeedInsideEligible] holds and the caller confirms the target with `resolveReleaseSnapPoint(expectedRect)`.
     */
    fun resolveCallbackDecision(
        fromScanCallback: Boolean,
        fallbackDeadlineMs: Long,
        nowMs: Long,
        lowSpeedInsideEligible: Boolean,
        scanSettled: Boolean,
    ): CallbackAction {
        if (fromScanCallback || fallbackDeadlineMs <= 0L) return CallbackAction.NORMAL
        if (deferDeadlineMs(fallbackDeadlineMs, nowMs, fastStillValid = lowSpeedInsideEligible && scanSettled) > 0L) {
            return CallbackAction.DEFER
        }
        return if (lowSpeedInsideEligible) CallbackAction.FAST else CallbackAction.NORMAL
    }

    fun resolveInitialAnimFraction(
        totalDistancePx: Float,
        density: Float,
        fastPath: Boolean,
    ): Float {
        if (!fastPath ||
            !totalDistancePx.isFinite() || totalDistancePx <= 0f ||
            !density.isFinite() || density <= 0f
        ) {
            return 0f
        }
        val maxInitialPx = FAST_ANIM_MAX_INITIAL_DP * density
        if (!maxInitialPx.isFinite() || maxInitialPx <= 0f) return 0f
        return minOf(FAST_ANIM_INITIAL_FRACTION, maxInitialPx / totalDistancePx)
            .coerceIn(0f, FAST_ANIM_INITIAL_FRACTION)
    }

    fun resolveAnimDurationMs(fastPath: Boolean): Long =
        if (fastPath) FAST_ANIM_DURATION_MS else CENTER_SNAP_ANIM_MS
}

/**
 * Accumulates net sensitivity-scaled, pre-snap cursor displacement for the pending hold-snap target.
 * Oscillating micro-jitter cancels out within [MAX_NET_DP], while steady same-direction nudges
 * flag [sawSameDirectionDrift] past [DRIFT_FALLBACK_NET_DP] and cancel past [MAX_NET_DP].
 */
internal class HoldSnapJitterGuard {
    private var trackedTarget: SnapRect? = null
    private var netDx: Float = 0f
    private var netDy: Float = 0f
    var sawSameDirectionDrift: Boolean = false
        private set

    fun begin(target: SnapRect?) {
        trackedTarget = target
        netDx = 0f
        netDy = 0f
        sawSameDirectionDrift = false
    }

    fun reset() = begin(null)

    fun matchesTarget(target: SnapRect?): Boolean = target != null && trackedTarget == target

    fun tryAccept(
        target: SnapRect?,
        dx: Float,
        dy: Float,
        density: Float,
        cursorSpeedDpPerSec: Float,
        sensitivity: Float,
        maxSpeedDpPerSec: Float,
    ): Boolean {
        if (target == null || trackedTarget != target) return false
        if (!dx.isFinite() || !dy.isFinite() || !density.isFinite() || density <= 0f) return false
        if (!cursorSpeedDpPerSec.isFinite() || !maxSpeedDpPerSec.isFinite() || maxSpeedDpPerSec < 0f) return false
        val sensScale = computeSnapSensitivitySpeedScale(sensitivity)
        if ((cursorSpeedDpPerSec / sensScale).coerceAtLeast(0f) > maxSpeedDpPerSec) return false
        val maxNetPx = MAX_NET_DP * density
        if (!maxNetPx.isFinite() || maxNetPx <= 0f) return false
        val nextX = netDx + dx
        val nextY = netDy + dy
        val nextNetLen = hypot(nextX, nextY)
        if (!nextX.isFinite() || !nextY.isFinite() || !nextNetLen.isFinite() || nextNetLen > maxNetPx) return false
        val prevNetLen = hypot(netDx, netDy)
        val stepLen = hypot(dx, dy)
        val sameDirection = prevNetLen > 1e-4f &&
            stepLen > 1e-4f &&
            (netDx * dx + netDy * dy) > SAME_DIR_COS_MIN * prevNetLen * stepLen &&
            nextNetLen > prevNetLen
        if (sameDirection && nextNetLen >= DRIFT_FALLBACK_NET_DP * density) {
            sawSameDirectionDrift = true
        }
        netDx = nextX
        netDy = nextY
        return true
    }

    companion object {
        const val MAX_NET_DP = 0.75f
        const val DRIFT_FALLBACK_NET_DP = 0.40f
        private const val SAME_DIR_COS_MIN = 0.5f
    }
}

internal inline fun scanChildrenWithinBudget(
    rawChildCount: Int,
    winVisited: Int,
    totalVisited: Int,
    winRawInspected: Int,
    totalRawInspected: Int,
    maxChildrenPerNode: Int = 500,
    maxScanNodesPerWindow: Int = 1200,
    maxScanNodesTotal: Int = 2000,
    maxRawChildrenPerWindow: Int = 3000,
    maxRawChildrenTotal: Int = 4500,
    currentQueueSize: () -> Int,
    onRawAttempt: () -> Unit,
    visitChild: (Int) -> Unit,
) {
    var winRaw = winRawInspected
    var totalRaw = totalRawInspected
    val maxChildren = rawChildCount.coerceAtMost(maxChildrenPerNode)
    for (i in 0 until maxChildren) {
        val queueSize = currentQueueSize()
        if (queueSize + winVisited >= maxScanNodesPerWindow ||
            queueSize + totalVisited >= maxScanNodesTotal ||
            winRaw >= maxRawChildrenPerWindow ||
            totalRaw >= maxRawChildrenTotal
        ) {
            break
        }
        // Count every getChild attempt (including null or throwing calls) toward the raw budget.
        winRaw++
        totalRaw++
        onRawAttempt()
        visitChild(i)
    }
}

internal fun packSwitchKeyId(deviceId: Int, keyCode: Int): Long =
    (deviceId.toLong() shl 32) or (keyCode.toLong() and 0xFFFFFFFFL)

internal fun KeyEvent.isExternalSwitchKey(): Boolean {
    val input = device ?: return false
    return if (Build.VERSION.SDK_INT >= 29) input.isExternal else !input.isVirtual
}

internal object VoiceCommands {
    private fun normalized(text: String) = text.lowercase(java.util.Locale.ROOT).filter { it.isLetterOrDigit() }

    fun action(text: String, actions: Array<String>, phrases: Array<String>): String? {
        val command = normalized(text)
        if (command.isEmpty()) return null
        val index = phrases.indexOfFirst { group -> group.split('|').any { normalized(it) == command } }
        return actions.getOrNull(index)
    }
}
