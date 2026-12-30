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
import android.graphics.Region
import android.graphics.RegionIterator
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
import android.text.Spanned
import android.text.style.ClickableSpan
import android.util.DisplayMetrics
import android.view.KeyEvent
import android.view.Surface
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.animation.DecelerateInterpolator
import android.widget.Toast
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs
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
    private class FocusNextBuildInput(
        val windowLayers: List<SnapWindowLayer>,
        val density: Float,
        val screenW: Int,
        val screenH: Int,
        val panelRect: SnapRect?,
    )

    private class TargetScanResult(
        val snapSnapshot: SnapTargetSnapshot,
        val targetRects: List<SnapRect>,
        precomputedFocusNextRects: List<SnapRect>? = null,
        private var focusNextInput: FocusNextBuildInput? = null,
    ) {
        private var cachedFocusNextRects: List<SnapRect>? = precomputedFocusNextRects

        fun focusNextRects(): List<SnapRect> {
            cachedFocusNextRects?.let { return it }
            val input = focusNextInput ?: return emptyList()
            val built = FocusNextSelector.buildCandidatesFromWindows(
                windowsTopToBottom = input.windowLayers,
                density = input.density,
                screenW = input.screenW,
                screenH = input.screenH,
                panelRect = input.panelRect,
            )
            cachedFocusNextRects = built
            focusNextInput = null
            return built
        }

        fun hasBuiltFocusNextForTest(): Boolean = cachedFocusNextRects != null

        companion object {
            val EMPTY = TargetScanResult(
                snapSnapshot = SnapTargetSnapshot.EMPTY,
                targetRects = emptyList(),
            )
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val sensors = service.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val vibrator = service.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    private val targets = ArrayList<AccessibilityNodeInfo>()
    private val targetRects = java.util.IdentityHashMap<AccessibilityNodeInfo, Rect>()
    @Volatile private var scanResult = TargetScanResult.EMPTY
    @Volatile private var defaultLauncherPkg: String? = null
    @Volatile private var defaultLauncherResolved: Boolean = false
    private val snapState = MutableSnapAssistState()
    private var snapConfig: AssistSnapConfig = AssistSnapConfig.DEFAULT
    private var lastNotifiedHighlightRect: SnapRect? = null
    private var lastNotifiedEdgeCapture: Boolean = false
    private var movedPxSinceTouchDown: Float = 0f
    private var lastAdjustUptimeMs: Long = 0L
    private var firstDirtyUptimeMs: Long = 0L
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
    private var hasFreshScanCache = false
    private var nextScanId = 0
    private var activeScanId = 0
    private var scanInFlight = false
    private var rescanPending = false
    @Volatile private var scanGeneration = 0
    private var targetsDirty = true
    private var lastScan = 0L
    private var focusedBounds: Rect? = null
    private var lastFocusTime = 0L
    private var targetBounds: Rect? = null
    private var fingerDown = false
    private var blocked = false
    private var dwellStart = 0L
    private var dwellAnchor = 0f to 0f
    private var dwellBounds: Rect? = null
    private var dwellFired = false
    private var dwellPulse = 0L
    private var motionHapticTime = 0L
    private var edgeX = 0f
    private var edgeY = 0f
    private var edgeRunning = false
    private val sensorSubState = AssistSensorSubscriptionState()
    private val gyroStepper = AssistGyroStepper()
    private val adaptivePolicy = AdaptivePlacementPolicy()
    private val sensorBackend: AssistSensorBackend by lazy { sensorBackendOverride ?: defaultSensorBackend() }
    private val voicePolicy = OfflineVoicePolicy()
    private val voiceBackend: VoiceRecognizerBackend by lazy { voiceBackendOverride ?: defaultVoiceBackend() }
    private var recognizer: VoiceRecognizerSession? = null
    private var scheduledRestartVoiceSessionId = OfflineVoicePolicy.NO_SESSION
    private val consumedKeys = HashSet<Long>()
    private var disposed = false
    private var featureKeys = emptySet<String>()
    private var receiverRegistered = false
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_PRESENT) refresh()
        }
    }
    private val debouncedScanRunnable = Runnable {
        if (!disposed && active() && needsTargetScan()) {
            triggerTargetScan(force = false)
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

    fun enabled(key: String) = key in featureKeys

    internal fun snapTargetCountForTest(): Int = scanResult.snapSnapshot.smallTargets.size
    internal fun lastSnapSteerForTest(): Float = snapState.lastApproachSteerPx
    internal fun currentSnapConfigForTest(): AssistSnapConfig = snapConfig
    internal fun hasBuiltFocusNextCandidatesForTest(): Boolean = scanResult.hasBuiltFocusNextForTest()
    internal var motionTargetHitTestCountForTest: Int = 0
        private set
    internal var dwellMaintenanceCountForTest: Int = 0
        private set
    internal fun hasTargetBoundsForTest(): Boolean = targetBounds != null
    internal fun hasDwellBoundsForTest(): Boolean = dwellBounds != null
    internal fun dwellFiredForTest(): Boolean = dwellFired
    internal fun dwellStartForTest(): Long = dwellStart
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
        defaultLauncherResolved = false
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
            edgeX = 0f
            edgeY = 0f
        }
        if (!enabled("switch")) {
            consumedKeys.clear()
        }
        handler.removeCallbacks(dwellTick)
        handler.removeCallbacks(debouncedScanRunnable)
        targetsDirty = true
        hasFreshScanCache = false
        targetBounds = null
        resetDwell()
        if (!enabled("snap") || !snapConfig.showHighlight) {
            clearSnapHighlight()
        } else if (active() && !blocked) {
            updateSnapHover()
        }
        if (!needsTargetScan() || enabled("talkback") != prevTalkback) {
            clearTargets()
        }
        if (needsTargetScan() && active()) {
            triggerTargetScan(force = true)
        }
        if (!enabled("adaptive")) {
            adaptivePolicy.reset()
        } else if (!active() || !unlocked()) {
            adaptivePolicy.clearTransientState()
        }
        syncSensors()
        if (!enabled("voice")) {
            stopVoice()
            voicePolicy.onFeatureDisabled()
        } else if (!canRunVoiceCore()) {
            stopVoice()
        } else if (voicePolicy.hasActiveSession && recognizer != null) {
            if (!voiceBackend.hasRecordAudioPermission()) {
                stopVoice()
                voicePolicy.onPermissionDenied(uptimeMs())
            }
        } else {
            startVoice(VoiceStartTrigger.REFRESH)
        }
        if (fingerDown && enabled("dwell")) handler.postDelayed(dwellTick, 80)
    }

    fun invalidateTargets(immediate: Boolean = false, clearHighlight: Boolean = false) {
        targetsDirty = true
        hasFreshScanCache = false
        targetBounds = null
        if (clearHighlight) {
            invalidateAsyncScans()
            clearPendingFocusNext()
            clearLastFocusNext()
            cancelPendingSnap()
            scanResult = TargetScanResult.EMPTY
            clearSnapHighlight()
            resetDwellForContentChange()
        }
        if (disposed || !active() || !needsTargetScan()) return
        if (asyncScanning && !enabled("talkback")) {
            val now = SystemClock.uptimeMillis()
            if (immediate) {
                firstDirtyUptimeMs = 0L
                handler.removeCallbacks(debouncedScanRunnable)
                triggerTargetScan(force = true)
            } else {
                val deadlineMs = TargetScanTiming.resolveDebouncedDeadlineUptimeMs(
                    nowUptimeMs = now,
                    firstDirtyUptimeMs = firstDirtyUptimeMs,
                    resetWindow = clearHighlight,
                )
                if (clearHighlight || firstDirtyUptimeMs == 0L) {
                    firstDirtyUptimeMs = now
                }
                if (deadlineMs > 0L) {
                    handler.removeCallbacks(debouncedScanRunnable)
                    handler.postAtTime(debouncedScanRunnable, deadlineMs)
                }
            }
        }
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
        val snapshot = scanResult.snapSnapshot
        val expectedHoldRect = holdSnapTargetRect
        if (expectedHoldRect != null && snapshot.smallTargets.none { it.rect == expectedHoldRect }) {
            clearHoldSnap()
            return false
        }
        val fallbackDeadlineMs = holdSnapFallbackDeadlineMs
        val lowSpeedInsideEligible = expectedHoldRect != null &&
            expectedHoldRect != snapState.centeredTargetRect &&
            !holdSnapJitter.sawSameDirectionDrift &&
            x.isFinite() &&
            y.isFinite() &&
            expectedHoldRect.contains(x, y)
        val action = HoldSnapTiming.resolveCallbackDecision(
            fromScanCallback = fromScanCallback,
            fallbackDeadlineMs = fallbackDeadlineMs,
            nowMs = SystemClock.uptimeMillis(),
            lowSpeedInsideEligible = lowSpeedInsideEligible,
            scanSettled = !targetsDirty && !scanInFlight,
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
        val canWait = asyncScanning && !enabled("talkback") && (scanInFlight || targetsDirty)
        if (!fromScanCallback && canWait) {
            holdSnapWaitingScan = true
            holdSnapDeadlineMs = SystemClock.uptimeMillis() + PENDING_HOLD_SNAP_SCAN_WINDOW_MS
            if (!holdSnapAnchorX.isFinite() || !holdSnapAnchorY.isFinite()) {
                holdSnapAnchorX = x
                holdSnapAnchorY = y
            }
            handler.postDelayed(holdSnapRunnable, PENDING_HOLD_SNAP_SCAN_WINDOW_MS)
            if (targetsDirty && !scanInFlight) {
                triggerTargetScan(force = false)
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
            snapshot = scanResult.snapSnapshot,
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

    private fun clearSnapHighlight() {
        snapState.reset()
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
        val aim = snapState.updateHover(x, y, density, scanResult.snapSnapshot, active = true, config = snapConfig)
        if (snapConfig.showHighlight) {
            notifySnapHighlight(aim.target, edgeCapture = aim.target != null && !aim.inside)
        } else {
            notifySnapHighlight(null, edgeCapture = false)
        }
    }

    private fun invalidateAsyncScans() {
        scanGeneration++
        // suspend() removes queued handler callbacks, including a posted scan completion;
        // strong invalidations also discard in-flight/posted stale results. Release scanInFlight
        // and drop any queued stale scan here so old-generation callbacks cannot touch new scans.
        scanInFlight = false
        rescanPending = false
        scanExecutor?.queue?.clear()
    }

    @Suppress("DEPRECATION")
    private fun clearTargets() {
        invalidateAsyncScans()
        clearPendingFocusNext()
        clearLastFocusNext()
        hasFreshScanCache = false
        firstDirtyUptimeMs = 0L
        lastScan = 0L
        cancelPendingSnap()
        targets.forEach { it.recycle() }
        targets.clear()
        targetRects.clear()
        scanResult = TargetScanResult.EMPTY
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

    private fun triggerTargetScan(force: Boolean, allowOnDemand: Boolean = false): Boolean {
        if (disposed || !active()) return false
        val now = uptimeMs()
        if (!force && !targetsDirty && lastScan > 0L && now - lastScan < 1000L) return false
        if (!force && lastScan > 0L && now - lastScan < 150L) {
            if (targetsDirty && asyncScanning && !enabled("talkback") && needsTargetScan()) {
                val remainingMs = (150L - (now - lastScan)).coerceAtLeast(16L)
                handler.removeCallbacks(debouncedScanRunnable)
                handler.postDelayed(debouncedScanRunnable, remainingMs)
            }
            return false
        }
        if (!asyncScanning || enabled("talkback")) {
            firstDirtyUptimeMs = 0L
            scanTargetsSync(
                now = now,
                force = force,
                buildFocusNextEagerly = allowOnDemand || pendingFocusNext.isActive,
            )
            return true
        }
        if (scanInFlight) {
            rescanPending = true
            return true
        }
        if (!needsTargetScan() && !allowOnDemand) return false
        scanInFlight = true
        targetsDirty = false
        firstDirtyUptimeMs = 0L
        lastScan = now
        val generation = scanGeneration
        val scanId = ++nextScanId
        activeScanId = scanId
        val snapDensity = service.resources.displayMetrics.density
        val (screenW, screenH) = resolveRealScreenSize()
        val panelSnapRect = panelBounds()
        val allowOwn = allowOwnPackageScan()
        val ownPkg = service.packageName
        val includeSnap = enabled("snap")
        val buildFocusNextEagerly = allowOnDemand || pendingFocusNext.isActive
        try {
            ensureScanExecutor().execute {
                if (generation != scanGeneration) return@execute
                val result = try {
                    collectTargetsOffThread(
                        ownPkg = ownPkg,
                        allowOwnPackage = allowOwn,
                        density = snapDensity,
                        screenW = screenW,
                        screenH = screenH,
                        panelRect = panelSnapRect,
                        includeSnap = includeSnap,
                        buildFocusNextEagerly = buildFocusNextEagerly,
                    )
                } catch (_: Exception) {
                    null
                }
                handler.post {
                    if (disposed || generation != scanGeneration) return@post
                    scanInFlight = false
                    val pendingNeedsRescan = pendingFocusNext.needsRescan(scanId) &&
                        !pendingFocusNext.isExpired(uptimeMs())
                    val willRescan = rescanPending && active() && (needsTargetScan() || pendingNeedsRescan)
                    if (result == null) {
                        targetsDirty = true
                        if (pendingFocusNext.isActive && !willRescan) {
                            clearPendingFocusNext()
                        }
                    } else if (needsTargetScan() || canUseTargetCache() || pendingFocusNext.isActive) {
                        scanResult = result
                        if (!targetsDirty) {
                            hasFreshScanCache = true
                        }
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
                    if (rescanPending) {
                        rescanPending = false
                        val pendingStillNeedsRescan = pendingFocusNext.isActive &&
                            !pendingFocusNext.isExpired(uptimeMs())
                        if (active() && (needsTargetScan() || pendingStillNeedsRescan)) {
                            targetsDirty = true
                            val restarted = triggerTargetScan(
                                force = pendingStillNeedsRescan,
                                allowOnDemand = pendingStillNeedsRescan,
                            )
                            if (pendingStillNeedsRescan && !restarted) {
                                clearPendingFocusNext()
                            }
                        }
                    }
                }
            }
            return true
        } catch (_: Exception) {
            scanInFlight = false
            targetsDirty = true
            return false
        }
    }

    private data class ScannedWindowRoot(
        val root: AccessibilityNodeInfo,
        val bounds: SnapRect,
        val regionRects: List<SnapRect>,
        val isIme: Boolean,
        val isSystem: Boolean,
        val isLauncher: Boolean,
        val isFocusedOrActive: Boolean,
    )

    private data class ScanQueueItem(
        val node: AccessibilityNodeInfo,
        val rect: Rect,
        val insideInteractiveImeKey: Boolean,
    )

    private fun resolveDefaultLauncherPackage(): String? = runCatching {
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            service.packageManager.resolveActivity(
                homeIntent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            service.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
        }
        resolved?.activityInfo?.packageName?.takeIf { it.isNotBlank() && it != "android" }
    }.getOrNull()

    private fun resolveRealScreenSize(): Pair<Int, Int> {
        val (providedW, providedH) = screenBounds()
        if (providedW > 0 && providedH > 0) return providedW to providedH
        val wm = runCatching { service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager }.getOrNull()
        if (wm != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = runCatching { wm.maximumWindowMetrics.bounds }.getOrNull()
                if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                    return bounds.width() to bounds.height()
                }
            } else {
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                runCatching { wm.defaultDisplay?.getRealMetrics(dm) }
                if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                    return dm.widthPixels to dm.heightPixels
                }
            }
        }
        val metrics = service.resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }

    @Suppress("DEPRECATION")
    private fun collectInteractiveWindowRoots(
        ownPkg: String,
        allowOwnPackage: Boolean,
        defaultLauncherPackage: String?,
        density: Float,
        screenW: Int,
        screenH: Int,
    ): List<ScannedWindowRoot> {
        val out = ArrayList<ScannedWindowRoot>(4)
        val minImeHeightPx = (48f * density).toInt().coerceAtLeast(1)
        val rawWindows = runCatching { service.windows }.getOrNull().orEmpty()
        if (rawWindows.isNotEmpty()) {
            val ordered = rawWindows.sortedByDescending { runCatching { it.layer }.getOrDefault(0) }
            val winRect = Rect()
            for (w in ordered) {
                val type = runCatching { w.type }.getOrDefault(-1)
                val supported = type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                    type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                    type == AccessibilityWindowInfo.TYPE_SYSTEM ||
                    type == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
                if (supported) {
                    runCatching { w.getBoundsInScreen(winRect) }
                    val isIme = type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                    val boundsValid = !winRect.isEmpty && (
                        !isIme || isEffectiveImeBounds(
                            winRect.left,
                            winRect.top,
                            winRect.right,
                            winRect.bottom,
                            minImeHeightPx,
                        )
                    )
                    if (boundsValid) {
                        val root = runCatching { w.root }.getOrNull()
                        if (root != null) {
                            val pkg = runCatching { root.packageName?.toString() }.getOrNull()
                            if (!allowOwnPackage && pkg == ownPkg) {
                                runCatching { root.recycle() }
                            } else {
                                val regionRects = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    val pieces = ArrayList<SnapRect>(4)
                                    runCatching {
                                        val region = Region()
                                        w.getRegionInScreen(region)
                                        if (!region.isEmpty) {
                                            val iter = RegionIterator(region)
                                            val piece = Rect()
                                            var overflow = false
                                            while (iter.next(piece)) {
                                                if (pieces.size >= MAX_WINDOW_REGION_RECTS) {
                                                    overflow = true
                                                    break
                                                }
                                                if (!piece.isEmpty) {
                                                    pieces.add(SnapRect(piece.left, piece.top, piece.right, piece.bottom))
                                                }
                                            }
                                            if (overflow) pieces.clear()
                                        }
                                    }
                                    pieces
                                } else {
                                    emptyList()
                                }
                                val isFocusedOrActive = runCatching { w.isFocused || w.isActive }.getOrDefault(false)
                                out.add(
                                    ScannedWindowRoot(
                                        root = root,
                                        bounds = SnapRect(winRect.left, winRect.top, winRect.right, winRect.bottom),
                                        regionRects = regionRects,
                                        isIme = isIme,
                                        isSystem = type == AccessibilityWindowInfo.TYPE_SYSTEM,
                                        isLauncher = isLauncherPackageName(pkg, defaultLauncherPackage),
                                        isFocusedOrActive = isFocusedOrActive,
                                    ),
                                )
                            }
                        }
                    }
                }
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    runCatching { w.recycle() }
                }
            }
        }
        if (out.isEmpty()) {
            val activeRoot = runCatching { service.rootInActiveWindow }.getOrNull()
            if (activeRoot != null) {
                val pkg = runCatching { activeRoot.packageName?.toString() }.getOrNull()
                if (!allowOwnPackage && pkg == ownPkg) {
                    runCatching { activeRoot.recycle() }
                } else {
                    val fallbackBounds = if (screenW > 0 && screenH > 0) {
                        SnapRect(0, 0, screenW, screenH)
                    } else {
                        val r = Rect().also { runCatching { activeRoot.getBoundsInScreen(it) } }
                        SnapRect(r.left, r.top, r.right, r.bottom)
                    }
                    out.add(
                        ScannedWindowRoot(
                            root = activeRoot,
                            bounds = fallbackBounds,
                            regionRects = emptyList(),
                            isIme = false,
                            isSystem = false,
                            isLauncher = isLauncherPackageName(pkg, defaultLauncherPackage),
                            isFocusedOrActive = true,
                        ),
                    )
                }
            }
        }
        return out
    }

    @Suppress("DEPRECATION")
    private fun nodeMatchesSnapInteractive(
        node: AccessibilityNodeInfo,
        inImeWindow: Boolean,
        inLauncherWindow: Boolean,
        childCount: Int,
        insideInteractiveImeKey: Boolean,
    ): Boolean {
        val visibleEnabled = runCatching { node.isVisibleToUser && node.isEnabled }.getOrDefault(false)
        if (!visibleEnabled) return false
        if (runCatching { node.isClickable }.getOrDefault(false)) return true

        var hasClickAction = false
        var hasLongClickAction = false
        var hasSetProgressAction = false
        var hasExpandOrCollapseAction = false
        var hasSetTextAction = false
        var hasPressAndHoldAction = false
        val setProgressId = AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id
        val pressAndHoldId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            AccessibilityNodeInfo.AccessibilityAction.ACTION_PRESS_AND_HOLD.id
        } else {
            -1
        }
        runCatching {
            for (act in node.actionList) {
                when (act.id) {
                    AccessibilityNodeInfo.ACTION_CLICK -> hasClickAction = true
                    AccessibilityNodeInfo.ACTION_LONG_CLICK -> hasLongClickAction = true
                    setProgressId -> hasSetProgressAction = true
                    AccessibilityNodeInfo.ACTION_EXPAND,
                    AccessibilityNodeInfo.ACTION_COLLAPSE -> hasExpandOrCollapseAction = true
                    AccessibilityNodeInfo.ACTION_SET_TEXT -> hasSetTextAction = true
                    pressAndHoldId -> if (pressAndHoldId != -1) hasPressAndHoldAction = true
                }
            }
        }

        val checkable = runCatching { node.isCheckable }.getOrDefault(false)
        val longClickable = hasLongClickAction || runCatching { node.isLongClickable }.getOrDefault(false)
        val editable = hasSetTextAction || runCatching { node.isEditable }.getOrDefault(false)
        val scrollable = runCatching { node.isScrollable }.getOrDefault(false)
        val focusable = runCatching { node.isFocusable }.getOrDefault(false)
        val className = runCatching { node.className?.toString() }.getOrNull()

        val isSelectedTabOrNavItem = runCatching {
            val itemInfo = node.collectionItemInfo
            if (itemInfo != null && (node.isSelected || itemInfo.isSelected)) {
                val hasRoleDesc = !node.extras.getCharSequence(ROLE_DESCRIPTION_KEY).isNullOrBlank()
                focusable || hasRoleDesc
            } else {
                false
            }
        }.getOrDefault(false)

        val hasClickableSpan = if (isPlainTextClassName(className) || className?.endsWith("TextView") == true) {
            runCatching {
                val spanned = node.text as? Spanned
                spanned != null && spanned.getSpans(0, spanned.length, ClickableSpan::class.java).isNotEmpty()
            }.getOrDefault(false)
        } else {
            false
        }

        val hasImeContentDesc = if (inImeWindow) {
            runCatching {
                !node.contentDescription.isNullOrBlank() ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !node.tooltipText.isNullOrBlank())
            }.getOrDefault(false)
        } else {
            false
        }
        val hasLabel = if (inImeWindow || (inLauncherWindow && focusable)) {
            hasImeContentDesc || runCatching {
                !node.text.isNullOrBlank() ||
                    !node.contentDescription.isNullOrBlank() ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !node.tooltipText.isNullOrBlank())
            }.getOrDefault(false)
        } else {
            false
        }

        return isSnapInteractiveNode(
            isClickable = false,
            hasClickAction = hasClickAction,
            isCheckable = checkable,
            isLongClickable = longClickable,
            isEditable = editable,
            isScrollable = scrollable,
            hasLabel = hasLabel,
            isLeaf = childCount == 0,
            className = className,
            inImeWindow = inImeWindow,
            isFocusable = focusable,
            inLauncherWindow = inLauncherWindow,
            hasSetProgressAction = hasSetProgressAction,
            hasExpandOrCollapseAction = hasExpandOrCollapseAction,
            hasPressAndHoldAction = hasPressAndHoldAction,
            isSelectedTabOrNavItem = isSelectedTabOrNavItem,
            hasClickableSpan = hasClickableSpan,
            hasImeContentDesc = hasImeContentDesc,
            insideInteractiveImeKey = insideInteractiveImeKey,
        )
    }

    private fun isCompletelyOffScreen(rect: Rect, screenW: Int, screenH: Int): Boolean {
        if (screenW <= 0 || screenH <= 0 || rect.isEmpty) return false
        return rect.right <= 0 || rect.left >= screenW || rect.bottom <= 0 || rect.top >= screenH
    }

    private fun buildTargetScanResultFromLayers(
        windowLayers: List<SnapWindowLayer>,
        rawAllTargets: List<SnapRect>,
        density: Float,
        screenW: Int,
        screenH: Int,
        panelRect: SnapRect?,
        includeSnap: Boolean,
        buildFocusNextEagerly: Boolean,
    ): TargetScanResult {
        val snapshot = if (includeSnap) {
            buildSnapTargetSnapshotFromWindows(
                windowsTopToBottom = windowLayers,
                density = density,
                screenW = screenW,
                screenH = screenH,
                panelRect = panelRect,
            )
        } else {
            SnapTargetSnapshot.EMPTY
        }
        val precomputedFocusNext = if (buildFocusNextEagerly) {
            FocusNextSelector.buildCandidatesFromWindows(
                windowsTopToBottom = windowLayers,
                density = density,
                screenW = screenW,
                screenH = screenH,
                panelRect = panelRect,
            )
        } else {
            null
        }
        val lazyFocusNextInput = if (!buildFocusNextEagerly && windowLayers.isNotEmpty()) {
            FocusNextBuildInput(
                windowLayers = windowLayers,
                density = density,
                screenW = screenW,
                screenH = screenH,
                panelRect = panelRect,
            )
        } else {
            null
        }
        return TargetScanResult(
            snapSnapshot = snapshot,
            targetRects = rawAllTargets,
            precomputedFocusNextRects = precomputedFocusNext,
            focusNextInput = lazyFocusNextInput,
        )
    }

    @Suppress("DEPRECATION")
    private fun scanWindowNodes(
        windowRoots: List<ScannedWindowRoot>,
        density: Float,
        screenW: Int,
        screenH: Int,
        panelRect: SnapRect?,
        includeTalkback: Boolean,
        retainTalkbackNodes: Boolean,
        includeSnap: Boolean,
        buildFocusNextEagerly: Boolean,
    ): TargetScanResult {
        if (windowRoots.isEmpty()) return TargetScanResult.EMPTY
        val windowLayers = ArrayList<SnapWindowLayer>(windowRoots.size)
        val rawAllTargets = ArrayList<SnapRect>(64)
        val queue = ArrayDeque<ScanQueueItem>()
        var totalVisited = 0
        var totalRawInspected = 0

        for (win in windowRoots) {
            val winClickables = ArrayList<SnapRect>(32)
            queue.clear()
            val rootRect = Rect().also { runCatching { win.root.getBoundsInScreen(it) } }
            queue.add(ScanQueueItem(win.root, rootRect, insideInteractiveImeKey = false))
            var winVisited = 0
            var winRawInspected = 0
            while (queue.isNotEmpty()) {
                val item = queue.removeFirst()
                val node = item.node
                val rect = item.rect
                val withinBudget = winVisited < MAX_SCAN_NODES_PER_WINDOW && totalVisited < MAX_SCAN_NODES_TOTAL
                var keptForTalkback = false
                if (withinBudget) {
                    winVisited++
                    totalVisited++
                    val offScreen = isCompletelyOffScreen(rect, screenW, screenH)
                    val rawChildCount = if (offScreen) {
                        0
                    } else {
                        runCatching { node.childCount }.getOrDefault(0)
                    }
                    val interactive = if (!offScreen && !rect.isEmpty) {
                        nodeMatchesSnapInteractive(
                            node = node,
                            inImeWindow = win.isIme,
                            inLauncherWindow = win.isLauncher,
                            childCount = rawChildCount,
                            insideInteractiveImeKey = item.insideInteractiveImeKey,
                        )
                    } else {
                        false
                    }
                    val childInsideImeKey = item.insideInteractiveImeKey || (
                        win.isIme && interactive && !rect.isEmpty &&
                            isCompactImeKeyRect(SnapRect(rect.left, rect.top, rect.right, rect.bottom), density)
                        )
                    scanChildrenWithinBudget(
                        rawChildCount = rawChildCount,
                        winVisited = winVisited,
                        totalVisited = totalVisited,
                        winRawInspected = winRawInspected,
                        totalRawInspected = totalRawInspected,
                        maxChildrenPerNode = MAX_CHILDREN_PER_NODE,
                        maxScanNodesPerWindow = MAX_SCAN_NODES_PER_WINDOW,
                        maxScanNodesTotal = MAX_SCAN_NODES_TOTAL,
                        maxRawChildrenPerWindow = MAX_RAW_CHILDREN_PER_WINDOW,
                        maxRawChildrenTotal = MAX_RAW_CHILDREN_TOTAL,
                        currentQueueSize = { queue.size },
                        onRawAttempt = {
                            winRawInspected++
                            totalRawInspected++
                        },
                    ) { i ->
                        val child = runCatching { node.getChild(i) }.getOrNull() ?: return@scanChildrenWithinBudget
                        val childRect = Rect().also { runCatching { child.getBoundsInScreen(it) } }
                        val childOffScreen = isCompletelyOffScreen(childRect, screenW, screenH)
                        val skipChild = childOffScreen || runCatching {
                            val visible = child.isVisibleToUser
                            (!visible && (childRect.isEmpty || child.childCount == 0)) ||
                                (childRect.isEmpty && child.childCount == 0)
                        }.getOrDefault(false)
                        if (skipChild) {
                            runCatching { child.recycle() }
                            return@scanChildrenWithinBudget
                        }
                        queue.add(ScanQueueItem(child, childRect, childInsideImeKey))
                    }
                    if (!offScreen && !rect.isEmpty) {
                        val talkbackMatch = includeTalkback &&
                            runCatching {
                                node.isVisibleToUser && node.isEnabled &&
                                    (node.isFocusable || !node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank())
                            }.getOrDefault(false)
                        if (interactive || talkbackMatch) {
                            val sr = SnapRect(rect.left, rect.top, rect.right, rect.bottom)
                            rawAllTargets.add(sr)
                            if (interactive) {
                                winClickables.add(sr)
                            }
                            if (retainTalkbackNodes) {
                                targets.add(node)
                                targetRects[node] = rect
                                keptForTalkback = true
                            }
                        }
                    }
                }
                if (!keptForTalkback) {
                    runCatching { node.recycle() }
                }
            }
            val occlusionRects = resolveWindowOcclusionRects(
                windowBounds = win.bounds,
                regionRects = win.regionRects,
                rawClickables = winClickables,
                isIme = win.isIme,
                isSystem = win.isSystem,
                isFocusedOrActive = win.isFocusedOrActive,
                screenW = screenW,
                screenH = screenH,
            )
            windowLayers.add(
                SnapWindowLayer(
                    windowBounds = win.bounds,
                    rawClickables = winClickables,
                    occludesLowerWindows = occlusionRects.isNotEmpty(),
                    occlusionRects = occlusionRects,
                ),
            )
        }

        return buildTargetScanResultFromLayers(
            windowLayers = windowLayers,
            rawAllTargets = rawAllTargets,
            density = density,
            screenW = screenW,
            screenH = screenH,
            panelRect = panelRect,
            includeSnap = includeSnap,
            buildFocusNextEagerly = buildFocusNextEagerly,
        )
    }

    private fun cachedDefaultLauncherPackage(): String? {
        if (!defaultLauncherResolved) {
            defaultLauncherPkg = resolveDefaultLauncherPackage()
            defaultLauncherResolved = true
        }
        return defaultLauncherPkg
    }

    private fun collectTargetsOffThread(
        ownPkg: String,
        allowOwnPackage: Boolean,
        density: Float,
        screenW: Int,
        screenH: Int,
        panelRect: SnapRect?,
        includeSnap: Boolean,
        buildFocusNextEagerly: Boolean,
    ): TargetScanResult {
        windowLayersOverrideForTest?.invoke()?.let { layers ->
            return buildTargetScanResultFromLayers(
                windowLayers = layers,
                rawAllTargets = layers.flatMap { it.rawClickables },
                density = density,
                screenW = screenW,
                screenH = screenH,
                panelRect = panelRect,
                includeSnap = includeSnap,
                buildFocusNextEagerly = buildFocusNextEagerly,
            )
        }
        val windowRoots = collectInteractiveWindowRoots(
            ownPkg = ownPkg,
            allowOwnPackage = allowOwnPackage,
            defaultLauncherPackage = cachedDefaultLauncherPackage(),
            density = density,
            screenW = screenW,
            screenH = screenH,
        )
        return scanWindowNodes(
            windowRoots = windowRoots,
            density = density,
            screenW = screenW,
            screenH = screenH,
            panelRect = panelRect,
            includeTalkback = false,
            retainTalkbackNodes = false,
            includeSnap = includeSnap,
            buildFocusNextEagerly = buildFocusNextEagerly,
        )
    }

    @Suppress("DEPRECATION")
    private fun scanTargetsSync(
        now: Long = uptimeMs(),
        force: Boolean = false,
        buildFocusNextEagerly: Boolean = false,
    ) {
        if (!force && !targetsDirty && lastScan > 0L && now - lastScan < 1000L) return
        if (!force && lastScan > 0L && now - lastScan < 150L) return
        targets.forEach { it.recycle() }
        targets.clear()
        targetRects.clear()
        focusedBounds = null
        targetsDirty = false
        lastScan = now

        val snapDensity = service.resources.displayMetrics.density
        val (screenW, screenH) = resolveRealScreenSize()
        val includeSnap = enabled("snap")
        val overrideLayers = windowLayersOverrideForTest?.invoke()
        scanResult = if (overrideLayers != null) {
            buildTargetScanResultFromLayers(
                windowLayers = overrideLayers,
                rawAllTargets = overrideLayers.flatMap { it.rawClickables },
                density = snapDensity,
                screenW = screenW,
                screenH = screenH,
                panelRect = panelBounds(),
                includeSnap = includeSnap,
                buildFocusNextEagerly = buildFocusNextEagerly,
            )
        } else {
            val windowRoots = collectInteractiveWindowRoots(
                ownPkg = service.packageName,
                allowOwnPackage = allowOwnPackageScan(),
                defaultLauncherPackage = cachedDefaultLauncherPackage(),
                density = snapDensity,
                screenW = screenW,
                screenH = screenH,
            )
            val includeTalkback = enabled("talkback")
            scanWindowNodes(
                windowRoots = windowRoots,
                density = snapDensity,
                screenW = screenW,
                screenH = screenH,
                panelRect = panelBounds(),
                includeTalkback = includeTalkback,
                retainTalkbackNodes = includeTalkback,
                includeSnap = includeSnap,
                buildFocusNextEagerly = buildFocusNextEagerly,
            )
        }
        hasFreshScanCache = true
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
            )
        if (!preservePendingSnap) {
            cancelPendingSnap()
            lastAdjustUptimeMs = SystemClock.uptimeMillis()
        }
        movedPxSinceTouchDown += hypot(dx, dy)
        triggerTargetScan(force = false)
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
            snapshot = scanResult.snapSnapshot,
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
                scanResult.snapSnapshot.smallTargets.isNotEmpty() &&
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
        val outcome = snapState.resolveClickPoint(x, y, density, scanResult.snapSnapshot, config = snapConfig)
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
            triggerTargetScan(force = false)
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
                    for (candidate in scanResult.targetRects) {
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
            if (dwellBounds == null && targetBounds != null && !dwellFired) dwellBounds = targetBounds?.let(::Rect)
            val stillInTarget = dwellBounds?.contains(x.toInt(), y.toInt()) == true
            if (!stillInTarget && hypot(x - dwellAnchor.first, y - dwellAnchor.second) > 12 * density) resetDwell()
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
        handler.removeCallbacks(dwellTick)
        fingerDown = true
        gyroStepper.reset()
        syncSensors()
        resetDwell()
        if (enabled("snap") && active() && (targetsDirty || scanResult.snapSnapshot.smallTargets.isEmpty())) {
            triggerTargetScan(force = false)
        }
        if (enabled("voice")) {
            if (!canRunVoiceCore()) {
                if (voicePolicy.hasActiveSession || recognizer != null) stopVoice()
            } else if (!voicePolicy.hasActiveSession || recognizer == null) {
                startVoice(VoiceStartTrigger.TOUCH_DOWN)
            }
        }
        if (enabled("dwell")) handler.postDelayed(dwellTick, 80)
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
        edgeX = 0f
        edgeY = 0f
        handler.removeCallbacks(edgeTick)
        edgeRunning = false
        if (!enabled("switch")) {
            consumedKeys.clear()
        }
        handler.removeCallbacks(dwellTick)
        resetDwell()
        if (activeSnapFromHold && centerSnapAnim != null) {
            val (curX, curY) = position()
            val animRect = activeSnapTargetRect
            val targetStillValid = animRect == null || scanResult.snapSnapshot.smallTargets.any { it.rect == animRect }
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
                val snapshot = scanResult.snapSnapshot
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
                if (asyncScanning && !enabled("talkback") && (wasWaitingHoldScan || scanInFlight || targetsDirty)) {
                    pendingReleaseSnapDeadlineMs = now + PENDING_RELEASE_SNAP_WINDOW_MS
                    pendingReleaseSnapIdleMs = idleMs
                    pendingReleaseSnapX = x
                    pendingReleaseSnapY = y
                    if (targetsDirty && !scanInFlight) {
                        triggerTargetScan(force = false)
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
            resetDwell()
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

    private fun clearDwellState() {
        dwellStart = 0L
        dwellAnchor = 0f to 0f
        dwellBounds = null
        dwellFired = false
        dwellPulse = 0L
    }

    private fun resetDwell() {
        if (!enabled("dwell")) {
            clearDwellState()
            return
        }
        dwellStart = uptimeMs()
        dwellAnchor = position()
        dwellBounds = targetBounds?.let(::Rect)
        dwellFired = false
        dwellPulse = 0L
    }

    /**
     * Resets an in-progress dwell countdown after a substantive window change or scroll
     * so the stale timer cannot click a newly appearing target. If a click already fired
     * while the finger stayed still, keeps [dwellFired] latched until the user moves away
     * or lifts and presses again (preventing repeated auto-clicks on popups/dialogs).
     */
    private fun resetDwellForContentChange() {
        if (!enabled("dwell") || !fingerDown) return
        if (dwellFired) {
            dwellBounds = null
            dwellAnchor = position()
            dwellPulse = 0L
        } else {
            resetDwell()
        }
    }

    private val dwellTick = object : Runnable {
        override fun run() {
            if (disposed || !fingerDown || !enabled("dwell")) return
            if (blocked) resetDwell()
            else if (active()) {
                onMotion()
                val now = uptimeMs()
                val elapsed = now - dwellStart
                if (!dwellFired && elapsed >= prefs.dwellDelayMs) {
                    dwellFired = true
                    click()
                } else if (!dwellFired && enabled("advanced_haptics") && elapsed > 250) {
                    val interval = (500L - 380L * elapsed / prefs.dwellDelayMs).coerceAtLeast(100)
                    if (now - dwellPulse >= interval) {
                        dwellPulse = now
                        vibrate(longArrayOf(0, 10), intArrayOf(0, 55))
                    }
                }
            }
            handler.postDelayed(this, 80)
        }
    }

    fun edge(nx: Float, ny: Float, dragging: Boolean) {
        edgeX = if (enabled("relay") && dragging && abs(nx) > 0.82f) nx else 0f
        edgeY = if (enabled("relay") && dragging && abs(ny) > 0.82f) ny else 0f
        if ((edgeX != 0f || edgeY != 0f) && !edgeRunning) {
            edgeRunning = true
            handler.postDelayed(edgeTick, 16)
        }
    }

    private val edgeTick = object : Runnable {
        override fun run() {
            if (!fingerDown || !active() || !enabled("relay") || (edgeX == 0f && edgeY == 0f)) {
                edgeRunning = false
                return
            }
            move(edgeX * 3f * density, edgeY * 3f * density)
            handler.postDelayed(this, 16)
        }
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
        clearDwellState()
        stopVoice()
        unregisterSensorIfNeeded()
        adaptivePolicy.clearTransientState()
        handler.removeCallbacksAndMessages(null)
        clearTargets()
        consumedKeys.clear()
        targetsDirty = true
        hasFreshScanCache = false
    }

    fun dispose() {
        disposed = true
        suspend()
        voicePolicy.onFeatureDisabled()
        scanExecutor?.shutdownNow()
        scanExecutor = null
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
        val candidates = scanResult.focusNextRects()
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
        val cacheUsable = hasFreshScanCache && !targetsDirty &&
            (scanResult.focusNextRects().isNotEmpty() || (lastScan > 0L && now - lastScan < 1000L))
        if (cacheUsable) {
            clearPendingFocusNext()
            performFocusNextMove(x, y)
            if (needsTargetScan()) {
                triggerTargetScan(force = false)
            }
            return
        }
        if (!asyncScanning || enabled("talkback")) {
            clearPendingFocusNext()
            scanTargetsSync(now, force = true, buildFocusNextEagerly = true)
            performFocusNextMove(x, y)
            return
        }
        val minScanId = if (scanInFlight) {
            if (targetsDirty || rescanPending) {
                rescanPending = true
                activeScanId + 1
            } else {
                activeScanId
            }
        } else {
            val started = triggerTargetScan(force = true, allowOnDemand = true)
            if (!started) {
                clearPendingFocusNext()
                return
            }
            activeScanId
        }
        pendingFocusNext.arm(
            nowUptimeMs = now,
            generation = scanGeneration,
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
            currentGeneration = scanGeneration,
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

    private fun canRunVoiceCore(): Boolean =
        !disposed && enabled("voice") && active() && unlocked()

    private fun isCurrentVoiceSession(sessionId: Int, instance: VoiceRecognizerSession): Boolean =
        voicePolicy.isCurrentSession(sessionId) && recognizer === instance

    private fun scheduleVoiceRestart(sessionId: Int, delayMs: Long) {
        if (!voicePolicy.isCurrentSession(sessionId)) return
        handler.removeCallbacks(restartVoice)
        scheduledRestartVoiceSessionId = sessionId
        handler.postDelayed(restartVoice, delayMs)
    }

    private val restartVoice = Runnable {
        val expectedSessionId = scheduledRestartVoiceSessionId
        scheduledRestartVoiceSessionId = OfflineVoicePolicy.NO_SESSION
        if (!voicePolicy.isCurrentSession(expectedSessionId)) return@Runnable
        listen(expectedSessionId)
    }

    private fun startVoice(trigger: VoiceStartTrigger) {
        if (!canRunVoiceCore()) {
            if (voicePolicy.hasActiveSession || recognizer != null) stopVoice()
            return
        }
        if (voicePolicy.hasActiveSession && recognizer != null) return
        val now = uptimeMs()
        if (!voicePolicy.canAttemptStart(trigger, now)) return

        if (voicePolicy.shouldCheckPermissionBeforeAvailability(trigger) &&
            !voiceBackend.hasRecordAudioPermission()
        ) {
            voicePolicy.onPermissionDenied(now)
            return
        }

        if (!voiceBackend.isOnDeviceAvailable()) {
            if (voicePolicy.onUnavailable(now)) {
                message(R.string.assist_voice_unavailable)
            }
            return
        }
        voicePolicy.onAvailable()

        if (!voiceBackend.hasRecordAudioPermission()) {
            voicePolicy.onPermissionDenied(now)
            return
        }
        voicePolicy.onPermissionGranted()

        val created = runCatching { voiceBackend.createRecognizer() }.getOrNull()
        if (created == null) {
            if (voicePolicy.onHardError(now)) {
                message(R.string.assist_voice_error)
            }
            return
        }

        val sessionId = voicePolicy.beginSession()
        recognizer = created
        val listenerBound = runCatching {
            created.setListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (!isCurrentVoiceSession(sessionId, created)) return
                    if (!canRunVoiceCore()) {
                        stopVoice()
                        return
                    }
                    voicePolicy.onSessionHealthy()
                }
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onError(error: Int) {
                    if (!isCurrentVoiceSession(sessionId, created)) return
                    val kind = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> VoiceErrorKind.SOFT
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> VoiceErrorKind.NO_PERMISSION
                        else -> VoiceErrorKind.HARD
                    }
                    when (kind) {
                        VoiceErrorKind.SOFT -> {
                            if (!canRunVoiceCore()) {
                                stopVoice()
                            } else if (!voiceBackend.hasRecordAudioPermission()) {
                                stopVoice()
                                voicePolicy.onPermissionDenied(uptimeMs())
                            } else {
                                voicePolicy.onSessionHealthy()
                                scheduleVoiceRestart(sessionId, VOICE_SOFT_ERROR_RESTART_DELAY_MS)
                            }
                        }
                        VoiceErrorKind.NO_PERMISSION -> {
                            val shouldNotify = canRunVoiceCore()
                            stopVoice()
                            if (voicePolicy.onPermissionDenied(uptimeMs(), notifyActiveFailure = shouldNotify)) {
                                message(R.string.assist_voice_error)
                            }
                        }
                        VoiceErrorKind.HARD -> {
                            val shouldNotify = canRunVoiceCore()
                            stopVoice()
                            if (shouldNotify && voicePolicy.onHardError(uptimeMs())) {
                                message(R.string.assist_voice_error)
                            }
                        }
                    }
                }
                override fun onResults(results: Bundle?) {
                    if (!isCurrentVoiceSession(sessionId, created)) return
                    if (!canRunVoiceCore()) {
                        stopVoice()
                        return
                    }
                    if (!voiceBackend.hasRecordAudioPermission()) {
                        stopVoice()
                        voicePolicy.onPermissionDenied(uptimeMs())
                        return
                    }
                    voicePolicy.onSessionHealthy()
                    val words = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    val actions = service.resources.getStringArray(R.array.assist_voice_actions)
                    val phrases = service.resources.getStringArray(R.array.assist_voice_phrases)
                    words.firstNotNullOfOrNull { VoiceCommands.action(it, actions, phrases) }?.let(::execute)
                    if (!isCurrentVoiceSession(sessionId, created)) return
                    if (canRunVoiceCore()) {
                        scheduleVoiceRestart(sessionId, VOICE_RESULT_RESTART_DELAY_MS)
                    } else {
                        stopVoice()
                    }
                }
            })
        }.isSuccess
        if (!listenerBound) {
            if (isCurrentVoiceSession(sessionId, created)) {
                stopVoice()
                if (voicePolicy.onHardError(now)) {
                    message(R.string.assist_voice_error)
                }
            } else {
                runCatching { created.destroy() }
            }
            return
        }
        listen(sessionId)
    }

    private fun listen(expectedSessionId: Int) {
        if (!voicePolicy.isCurrentSession(expectedSessionId)) return
        val currentRecognizer = recognizer ?: run {
            stopVoice()
            return
        }
        if (!canRunVoiceCore()) {
            stopVoice()
            return
        }
        if (!voiceBackend.hasRecordAudioPermission()) {
            stopVoice()
            voicePolicy.onPermissionDenied(uptimeMs())
            return
        }
        runCatching {
            currentRecognizer.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, java.util.Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            })
        }.onFailure {
            if (isCurrentVoiceSession(expectedSessionId, currentRecognizer)) {
                val shouldNotify = canRunVoiceCore()
                stopVoice()
                if (shouldNotify && voicePolicy.onHardError(uptimeMs())) {
                    message(R.string.assist_voice_error)
                }
            }
        }
    }

    private fun stopVoice() {
        voicePolicy.endSession()
        scheduledRestartVoiceSessionId = OfflineVoicePolicy.NO_SESSION
        handler.removeCallbacks(restartVoice)
        val old = recognizer
        recognizer = null
        runCatching { old?.destroy() }
    }

    private companion object {
        private const val MAX_SCAN_NODES_PER_WINDOW = 1200
        private const val MAX_SCAN_NODES_TOTAL = 2000
        private const val MAX_CHILDREN_PER_NODE = 500
        private const val MAX_RAW_CHILDREN_PER_WINDOW = 3000
        private const val MAX_RAW_CHILDREN_TOTAL = 4500
        private const val MAX_WINDOW_REGION_RECTS = 24
        private const val ROLE_DESCRIPTION_KEY = "AccessibilityNodeInfo.roleDescription"
        private const val PENDING_RELEASE_SNAP_WINDOW_MS = 260L
        private const val PENDING_HOLD_SNAP_SCAN_WINDOW_MS = 260L
        private const val HOLD_SNAP_CANCEL_DIST_DP = 2f
        private const val VOICE_SOFT_ERROR_RESTART_DELAY_MS = 1200L
        private const val VOICE_RESULT_RESTART_DELAY_MS = 800L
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

internal object TargetScanTiming {
    private const val ASYNC_SCAN_DEBOUNCE_MS = 90L
    private const val MAX_CONTENT_SCAN_DEFER_MS = 250L

    // Returns 0L once the max-defer cap is reached so callers keep the already-due task.
    fun resolveDebouncedDeadlineUptimeMs(
        nowUptimeMs: Long,
        firstDirtyUptimeMs: Long,
        resetWindow: Boolean = false,
    ): Long {
        if (resetWindow || firstDirtyUptimeMs <= 0L) return nowUptimeMs + ASYNC_SCAN_DEBOUNCE_MS
        val capUptimeMs = firstDirtyUptimeMs + MAX_CONTENT_SCAN_DEFER_MS
        if (nowUptimeMs >= capUptimeMs) return 0L
        return minOf(nowUptimeMs + ASYNC_SCAN_DEBOUNCE_MS, capUptimeMs)
    }
}
