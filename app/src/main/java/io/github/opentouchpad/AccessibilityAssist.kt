package io.github.opentouchpad

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.content.BroadcastReceiver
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
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.hypot

/** Optional assistance. All callbacks and node ownership are confined to the main thread. */
internal class AccessibilityAssist(
    private val service: AccessibilityService,
    private val prefs: Prefs,
    private val active: () -> Boolean,
    private val position: () -> Pair<Float, Float>,
    private val move: (Float, Float) -> Unit,
    private val click: () -> Unit,
    private val action: (PadAction) -> Unit,
    private val placePanel: (Int) -> Unit,
    private val rotation: () -> Int,
    private val busy: () -> Boolean = { false },
) : SensorEventListener {
    private val handler = Handler(Looper.getMainLooper())
    private val sensors = service.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val vibrator = service.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    private val targets = ArrayList<AccessibilityNodeInfo>()
    private val targetRects = java.util.IdentityHashMap<AccessibilityNodeInfo, Rect>()
    private val clickableTargets = HashSet<AccessibilityNodeInfo>()
    private val targetSnapshot = TargetRectSnapshot()
    private val targetPredictor = TargetIntentPredictor()
    private val targetStepResult = TargetStepResult()
    private val higherWindowRects = FloatArray(32)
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
    private var gravityBase: Pair<Float, Float>? = null
    private var lastSensorTime = 0L
    private var postureCandidate = -1
    private var postureStart = 0L
    private var appliedPosture = -1
    private var sensorRegistered = false
    private var recognizer: SpeechRecognizer? = null
    private var voiceWanted = false
    private var voiceUnavailableNotified = false
    private val consumedKeys = HashSet<Int>()
    private var disposed = false
    private var featureKeys = emptySet<String>()
    private var receiverRegistered = false
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_PRESENT) refresh()
        }
    }
    private val density get() = service.resources.displayMetrics.density
    private val screenAreaPx: Float
        get() = service.resources.displayMetrics.let { it.widthPixels.toFloat() * it.heightPixels.toFloat() }

    val targetLockBoost: Float
        get() = if (enabled("snap")) targetPredictor.terminalLockBoost else 0f

    fun enabled(key: String) = key in featureKeys

    fun refresh() {
        if (disposed) return
        featureKeys = listOf("snap", "dwell", "relay", "gyro", "voice", "switch", "adaptive", "advanced_haptics", "gestures", "talkback")
            .filter { prefs.featureEnabled(it) }.toSet()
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
        handler.removeCallbacks(dwellTick)
        resetDwell()
        invalidateTargets()
        if (!enabled("snap") && !enabled("talkback") && !enabled("advanced_haptics") && !enabled("dwell")) clearTargets()
        syncSensors()
        if (!enabled("voice") || !active() || !unlocked()) stopVoice()
        else if (recognizer == null && !voiceWanted && active() && unlocked()) startVoice()
        if (fingerDown && enabled("dwell")) handler.postDelayed(dwellTick, 80)
    }

    fun invalidateTargets() {
        targetsDirty = true
        targetBounds = null
        targetPredictor.onTargetsInvalidated()
    }

    @Suppress("DEPRECATION")
    private fun clearTargets() {
        targets.forEach { it.recycle() }
        targets.clear()
        targetRects.clear()
        clickableTargets.clear()
        targetSnapshot.clear()
        targetPredictor.clearLock()
        focusedBounds = null
    }

    @Suppress("DEPRECATION")
    private fun isInteractiveNode(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable || node.isCheckable || node.isEditable || node.isLongClickable) return true
        val actions = node.actionList
        for (i in 0 until actions.size) {
            val id = actions[i].id
            if (id == AccessibilityNodeInfo.ACTION_CLICK ||
                id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id
            ) return true
        }
        return false
    }

    @Suppress("DEPRECATION")
    private fun scanTargets() {
        val now = SystemClock.uptimeMillis()
        if (!targetsDirty && now - lastScan < 1000) return
        if (now - lastScan < 150) return
        clearTargets()
        targetsDirty = false
        lastScan = now

        val roots = ArrayList<Triple<AccessibilityNodeInfo, Rect, Boolean>>(4)
        val windows = runCatching { service.windows }.getOrNull().orEmpty()
        for (win in windows.sortedByDescending { it.layer }) {
            val isApp = win.type == AccessibilityWindowInfo.TYPE_APPLICATION
            if (!isApp && win.type != AccessibilityWindowInfo.TYPE_SYSTEM) continue
            val winRoot = runCatching { win.root }.getOrNull() ?: continue
            if (winRoot.packageName?.toString() == service.packageName) {
                winRoot.recycle()
                continue
            }
            roots.add(Triple(winRoot, Rect().also { win.getBoundsInScreen(it) }, isApp))
        }
        if (roots.isEmpty()) {
            val root = service.rootInActiveWindow ?: return
            if (root.packageName?.toString() == service.packageName) {
                root.recycle()
                return
            }
            roots.add(Triple(root, Rect(), false))
        }

        targetSnapshot.beginBuild()
        val areaPx = screenAreaPx
        val d = density
        val maxVisit = 1000
        var visited = 0
        var higherWinCount = 0
        val queue = ArrayDeque<AccessibilityNodeInfo>()

        for ((root, winBounds, occludesLower) in roots) {
            if (visited >= maxVisit) {
                root.recycle()
                continue
            }
            var addedInWindow = 0
            queue.add(root)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                if (++visited <= maxVisit) {
                    for (i in 0 until node.childCount.coerceAtMost(120)) {
                        if (queue.size + visited < maxVisit) node.getChild(i)?.let { queue.add(it) }
                    }
                }
                val interactive = visited <= maxVisit && node.isVisibleToUser && node.isEnabled && isInteractiveNode(node)
                val talkbackRelevant = visited <= maxVisit && node.isVisibleToUser && node.isEnabled &&
                    enabled("talkback") && (node.isFocusable || !node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank())
                if (interactive || talkbackRelevant) {
                    val rect = Rect().also { node.getBoundsInScreen(it) }
                    val occluded = higherWinCount > 0 && isRectOccludedByWindowBounds(
                        rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat(),
                        higherWindowRects, higherWinCount,
                    )
                    if (occluded) {
                        node.recycle()
                    } else {
                        addedInWindow++
                        targets.add(node)
                        targetRects[node] = rect
                        if (interactive) {
                            clickableTargets.add(node)
                            targetSnapshot.addRect(
                                rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat(),
                                d, areaPx,
                            )
                        }
                    }
                } else {
                    node.recycle()
                }
            }
            if (occludesLower && addedInWindow > 0 && !winBounds.isEmpty && higherWinCount * 4 + 3 < higherWindowRects.size) {
                val base = higherWinCount * 4
                higherWindowRects[base] = winBounds.left.toFloat()
                higherWindowRects[base + 1] = winBounds.top.toFloat()
                higherWindowRects[base + 2] = winBounds.right.toFloat()
                higherWindowRects[base + 3] = winBounds.bottom.toFloat()
                higherWinCount++
            }
        }
        targetSnapshot.finishBuild()
    }

    private fun nodeBounds(node: AccessibilityNodeInfo): Rect = targetRects.getValue(node)

    fun adjust(
        dx: Float,
        dy: Float,
        dragging: Boolean,
        vxDpPerSec: Float = Float.NaN,
        vyDpPerSec: Float = Float.NaN,
        dtSec: Float = 0.016f,
        tremorConfidence: Float = 0f,
    ): Pair<Float, Float> {
        if (!enabled("snap")) return dx to dy
        if (dragging) {
            if (targetPredictor.lockedIndex >= 0 || targetPredictor.lockConfidence > 0f) {
                targetPredictor.clearLock()
            }
            return dx to dy
        }
        scanTargets()
        if (targetsDirty || targetSnapshot.count <= 0) {
            if (targetPredictor.lockedIndex >= 0 || targetPredictor.lockConfidence > 0f) {
                targetPredictor.onTargetsInvalidated()
            }
            return dx to dy
        }
        val (x, y) = position()
        targetPredictor.step(
            cursorX = x,
            cursorY = y,
            stepDxPx = dx,
            stepDyPx = dy,
            velXDpPerSec = vxDpPerSec,
            velYDpPerSec = vyDpPerSec,
            dtSec = dtSec,
            density = density,
            snapshot = targetSnapshot,
            tremorConfidence = tremorConfidence,
            out = targetStepResult,
        )
        return targetStepResult.dx to targetStepResult.dy
    }

    fun onMotion() {
        if (blocked || featureKeys.isEmpty() || !active()) return
        val (x, y) = position()
        if (enabled("snap") || enabled("talkback") || enabled("advanced_haptics") || enabled("dwell")) {
            scanTargets()
            var node: AccessibilityNodeInfo? = null
            var smallestArea = Long.MAX_VALUE
            for (candidate in targets) {
                val rect = nodeBounds(candidate)
                val area = rect.width().toLong() * rect.height()
                if (rect.contains(x.toInt(), y.toInt()) && area < smallestArea) {
                    node = candidate
                    smallestArea = area
                }
            }
            val bounds = node?.let(::nodeBounds)
            if (bounds != targetBounds) {
                targetBounds = bounds
                if (enabled("advanced_haptics") && bounds != null) vibrate(longArrayOf(0, 25), intArrayOf(0, 100))
            }
            val now = SystemClock.uptimeMillis()
            if (enabled("talkback") && node != null && bounds != focusedBounds && now - lastFocusTime > 300) {
                val focusedNode = node
                if (runCatching { focusedNode.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS) }.getOrDefault(false)) {
                    focusedBounds = bounds
                    lastFocusTime = now
                }
            }
        }
        val now = SystemClock.uptimeMillis()
        if (enabled("advanced_haptics") && targetBounds == null && fingerDown && now - motionHapticTime > 180) {
            motionHapticTime = now
            vibrate(longArrayOf(0, 6), intArrayOf(0, 30))
        }
        if (dwellBounds == null && targetBounds != null && !dwellFired) dwellBounds = targetBounds?.let(::Rect)
        val stillInTarget = dwellBounds?.contains(x.toInt(), y.toInt()) == true ||
            (enabled("snap") && targetPredictor.insideLockedTarget && targetPredictor.lockConfidence >= 0.45f)
        if (!stillInTarget && hypot(x - dwellAnchor.first, y - dwellAnchor.second) > 12 * density) resetDwell()
    }

    fun touchDown() {
        handler.removeCallbacks(dwellTick)
        fingerDown = true
        targetPredictor.onStrokeStart()
        syncSensors()
        gravityBase = null
        resetDwell()
        if (enabled("voice") && !voiceWanted && recognizer == null) startVoice()
        if (enabled("dwell")) handler.postDelayed(dwellTick, 80)
    }

    fun touchUp() {
        fingerDown = false
        targetPredictor.onStrokeEnd()
        edgeX = 0f
        edgeY = 0f
        handler.removeCallbacks(edgeTick)
        edgeRunning = false
        handler.removeCallbacks(dwellTick)
        resetDwell()
    }

    fun setBlocked(value: Boolean) {
        blocked = value
        if (value) resetDwell()
    }

    private fun resetDwell() {
        dwellStart = SystemClock.uptimeMillis()
        dwellAnchor = position()
        dwellBounds = targetBounds?.let(::Rect)
        dwellFired = false
        dwellPulse = 0L
    }

    private val dwellTick = object : Runnable {
        override fun run() {
            if (disposed || !fingerDown || !enabled("dwell")) return
            if (blocked) resetDwell()
            else if (active()) {
                onMotion()
                val elapsed = SystemClock.uptimeMillis() - dwellStart
                if (!dwellFired && elapsed >= prefs.dwellDelayMs) {
                    dwellFired = true
                    click()
                } else if (!dwellFired && enabled("advanced_haptics") && elapsed > 250) {
                    val interval = (500L - 380L * elapsed / prefs.dwellDelayMs).coerceAtLeast(100)
                    if (SystemClock.uptimeMillis() - dwellPulse >= interval) {
                        dwellPulse = SystemClock.uptimeMillis()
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

    private fun syncSensors() {
        val wanted = active() && unlocked() && (enabled("gyro") || enabled("adaptive"))
        if (!wanted) {
            sensors?.unregisterListener(this)
            sensorRegistered = false
            gravityBase = null
            return
        }
        if (!sensorRegistered) {
            val sensor = sensors?.getDefaultSensor(Sensor.TYPE_GRAVITY)
                ?: sensors?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            sensorRegistered = sensor != null && sensors?.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME) == true
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!active() || !unlocked()) {
            syncSensors()
            return
        }
        val rawX = event.values[0]
        val rawY = event.values[1]
        val (gx, gy) = when (rotation()) {
            Surface.ROTATION_90 -> -rawY to rawX
            Surface.ROTATION_180 -> -rawX to -rawY
            Surface.ROTATION_270 -> rawY to -rawX
            else -> rawX to rawY
        }
        val now = SystemClock.uptimeMillis()
        if (enabled("gyro") && fingerDown && !blocked) {
            val base = gravityBase ?: (gx to gy).also { gravityBase = it }
            val dt = ((now - lastSensorTime) / 1000f).coerceIn(0f, 0.05f)
            fun velocity(value: Float): Float = if (abs(value) < 0.2f) 0f else value.coerceIn(-2f, 2f) * 32f * density * dt
            move(velocity(gx - base.first), velocity(base.second - gy))
        }
        lastSensorTime = now
        if (enabled("adaptive") && !fingerDown) {
            val posture = if (abs(gx) > 4f) { if (gx > 0f) 0 else 2 } else 1
            if (posture != postureCandidate) {
                postureCandidate = posture
                postureStart = now
            }
            if (posture != appliedPosture && now - postureStart > 1500) {
                appliedPosture = posture
                placePanel(posture)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    fun suspend() {
        touchUp()
        stopVoice()
        sensors?.unregisterListener(this)
        sensorRegistered = false
        gravityBase = null
        clearTargets()
        targetPredictor.reset()
        targetsDirty = true
        handler.removeCallbacksAndMessages(null)
    }

    fun dispose() {
        disposed = true
        suspend()
        if (receiverRegistered) {
            runCatching { service.unregisterReceiver(unlockReceiver) }
            receiverRegistered = false
        }
    }

    private fun vibrate(timings: LongArray, amplitudes: IntArray) {
        if (prefs.haptics && vibrator?.hasVibrator() == true) {
            runCatching { vibrator?.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1)) }
        }
    }

    private fun unlocked(): Boolean = (service.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked != true

    fun key(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_UP && consumedKeys.remove(event.keyCode)) return true
        if (!enabled("switch") || !active() || !unlocked() || !event.isExternalSwitchKey()) return false
        @Suppress("DEPRECATION")
        val ownSettings = service.rootInActiveWindow?.let { root ->
            val own = root.packageName?.toString() == service.packageName
            root.recycle()
            own
        } == true
        if (ownSettings) return false
        val slot = (0..3).firstOrNull { prefs.switchKey(it) == event.keyCode } ?: return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            consumedKeys.add(event.keyCode)
            if (event.repeatCount == 0) execute(prefs.switchAction(slot))
            return true
        }
        return false
    }

    fun execute(id: String) {
        if (blocked || busy() || !active() || !unlocked()) return
        when (id) {
            "focus_next" -> {
                scanTargets()
                val candidates = clickableTargets.sortedWith(compareBy({ nodeBounds(it).top }, { nodeBounds(it).left }))
                if (candidates.isEmpty()) return
                val (x, y) = position()
                val current = candidates.indexOfFirst { nodeBounds(it).contains(x.toInt(), y.toInt()) }
                val bounds = nodeBounds(candidates[(current + 1) % candidates.size])
                move(bounds.exactCenterX() - x, bounds.exactCenterY() - y)
            }
            "dwell_toggle" -> prefs.setFeatureEnabled("dwell", !enabled("dwell"))
            "camera" -> runCatching { service.startActivity(Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            "wechat" -> {
                val intent = Intent(Intent.ACTION_MAIN).setClassName("com.tencent.mm", "com.tencent.mm.ui.LauncherUI").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { service.startActivity(intent) }.onFailure { message(R.string.assist_app_unavailable) }
            }
            else -> PadAction.fromId(id)?.let(action)
        }
    }

    private fun message(res: Int) = Toast.makeText(service, res, Toast.LENGTH_LONG).show()

    private val restartVoice = Runnable {
        if (voiceWanted && enabled("voice") && active() && unlocked()) listen()
        else stopVoice()
    }

    private fun startVoice() {
        if (Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(service)) {
            if (!voiceUnavailableNotified) {
                voiceUnavailableNotified = true
                message(R.string.assist_voice_unavailable)
            }
            return
        }
        voiceUnavailableNotified = false
        if (service.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        recognizer = runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(service) }.getOrNull() ?: return
        voiceWanted = true
        recognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onError(error: Int) {
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    handler.postDelayed(restartVoice, 1200)
                } else {
                    stopVoice()
                    message(R.string.assist_voice_error)
                }
            }
            override fun onResults(results: Bundle?) {
                val words = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val actions = service.resources.getStringArray(R.array.assist_voice_actions)
                val phrases = service.resources.getStringArray(R.array.assist_voice_phrases)
                words.firstNotNullOfOrNull { VoiceCommands.action(it, actions, phrases) }?.let(::execute)
                if (voiceWanted) handler.postDelayed(restartVoice, 800)
            }
        })
        listen()
    }

    private fun listen() {
        runCatching {
            recognizer?.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, java.util.Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            })
        }.onFailure { stopVoice(); message(R.string.assist_voice_error) }
    }

    private fun stopVoice() {
        voiceWanted = false
        handler.removeCallbacks(restartVoice)
        recognizer?.destroy()
        recognizer = null
    }
}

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
