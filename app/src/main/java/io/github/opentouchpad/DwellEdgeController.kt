package io.github.opentouchpad

import kotlin.math.abs
import kotlin.math.hypot

internal interface DwellEdgeScheduler {
    fun postDelayed(task: Runnable, delayMs: Long)
    fun removeCallbacks(task: Runnable)
}

internal interface DwellEdgeHost {
    val isDisposed: Boolean
    val isActive: Boolean
    val isBlocked: Boolean
    val isFingerDown: Boolean
    val isDwellEnabled: Boolean
    val isRelayEnabled: Boolean
    val isAdvancedHapticsEnabled: Boolean
    val dwellDelayMs: Long
    val density: Float
    fun position(): Pair<Float, Float>
    fun targetBounds(): SnapRect?
    fun onDwellMotionCheck()
    fun onDwellClick()
    fun onDwellHapticPulse()
    fun onEdgeMove(dx: Float, dy: Float)
}

/**
 * Pure-JVM controller for dwell auto-click timing/latching and drag edge-relay ticking.
 */
internal class DwellEdgeController(
    private val host: DwellEdgeHost,
    private val scheduler: DwellEdgeScheduler,
    private val uptimeMs: () -> Long,
) {
    var dwellStart: Long = 0L
        private set
    var dwellAnchor: Pair<Float, Float> = 0f to 0f
        private set
    var dwellBounds: SnapRect? = null
        private set
    var dwellFired: Boolean = false
        private set
    private var dwellPulse: Long = 0L

    var edgeX: Float = 0f
        private set
    var edgeY: Float = 0f
        private set
    var edgeRunning: Boolean = false
        private set

    val hasDwellBounds: Boolean
        get() = dwellBounds != null

    private val dwellTick = object : Runnable {
        override fun run() {
            if (host.isDisposed || !host.isFingerDown || !host.isDwellEnabled) return
            if (host.isBlocked) {
                resetDwell()
            } else if (host.isActive) {
                host.onDwellMotionCheck()
                val now = uptimeMs()
                val elapsed = now - dwellStart
                val delayMs = host.dwellDelayMs
                if (!dwellFired && elapsed >= delayMs) {
                    dwellFired = true
                    host.onDwellClick()
                } else if (!dwellFired && host.isAdvancedHapticsEnabled && elapsed > PULSE_START_MS && delayMs > 0L) {
                    val interval = (500L - 380L * elapsed / delayMs).coerceAtLeast(MIN_PULSE_INTERVAL_MS)
                    if (now - dwellPulse >= interval) {
                        dwellPulse = now
                        host.onDwellHapticPulse()
                    }
                }
            }
            if (!host.isDisposed && host.isFingerDown && host.isDwellEnabled) {
                scheduler.postDelayed(this, DWELL_TICK_MS)
            }
        }
    }

    private val edgeTick = object : Runnable {
        override fun run() {
            if (host.isDisposed || !host.isFingerDown || !host.isActive || !host.isRelayEnabled ||
                (edgeX == 0f && edgeY == 0f)
            ) {
                edgeRunning = false
                return
            }
            val step = EDGE_SPEED_DP_PER_TICK * host.density
            host.onEdgeMove(edgeX * step, edgeY * step)
            if (!host.isDisposed && host.isFingerDown && host.isActive && host.isRelayEnabled &&
                (edgeX != 0f || edgeY != 0f)
            ) {
                scheduler.postDelayed(this, EDGE_TICK_MS)
            } else {
                edgeRunning = false
            }
        }
    }

    fun clearDwellState() {
        dwellStart = 0L
        dwellAnchor = 0f to 0f
        dwellBounds = null
        dwellFired = false
        dwellPulse = 0L
    }

    fun cancelDwellTick() {
        scheduler.removeCallbacks(dwellTick)
    }

    fun scheduleDwellTick() {
        scheduler.postDelayed(dwellTick, DWELL_TICK_MS)
    }

    fun resetDwell() {
        if (!host.isDwellEnabled) {
            clearDwellState()
            return
        }
        dwellStart = uptimeMs()
        dwellAnchor = host.position()
        dwellBounds = host.targetBounds()
        dwellFired = false
        dwellPulse = 0L
    }

    /**
     * Resets an in-progress dwell countdown after a substantive window change or scroll
     * so the stale timer cannot click a newly appearing target. If a click already fired
     * while the finger stayed still, keeps [dwellFired] latched until the user moves away
     * or lifts and presses again (preventing repeated auto-clicks on popups/dialogs).
     */
    fun resetDwellForContentChange() {
        if (!host.isDwellEnabled || !host.isFingerDown) return
        if (dwellFired) {
            dwellBounds = null
            dwellAnchor = host.position()
            dwellPulse = 0L
        } else {
            resetDwell()
        }
    }

    fun onMotion(x: Float, y: Float, density: Float, currentTargetBounds: SnapRect?) {
        if (dwellBounds == null && currentTargetBounds != null && !dwellFired) {
            dwellBounds = currentTargetBounds
        }
        val ix = x.toInt()
        val iy = y.toInt()
        val stillInTarget = dwellBounds?.let {
            !it.isEmpty && ix >= it.left && ix < it.right && iy >= it.top && iy < it.bottom
        } == true
        if (!stillInTarget && hypot(x - dwellAnchor.first, y - dwellAnchor.second) > MOVE_CANCEL_DIST_DP * density) {
            resetDwell()
        }
    }

    fun edge(nx: Float, ny: Float, dragging: Boolean) {
        edgeX = if (host.isRelayEnabled && dragging && abs(nx) > EDGE_THRESHOLD) nx else 0f
        edgeY = if (host.isRelayEnabled && dragging && abs(ny) > EDGE_THRESHOLD) ny else 0f
        if ((edgeX != 0f || edgeY != 0f) && !edgeRunning) {
            edgeRunning = true
            scheduler.postDelayed(edgeTick, EDGE_TICK_MS)
        }
    }

    fun clearEdgeVelocity() {
        edgeX = 0f
        edgeY = 0f
    }

    fun stopEdge() {
        edgeX = 0f
        edgeY = 0f
        scheduler.removeCallbacks(edgeTick)
        edgeRunning = false
    }

    companion object {
        const val DWELL_TICK_MS = 80L
        const val EDGE_TICK_MS = 16L
        const val PULSE_START_MS = 250L
        const val MIN_PULSE_INTERVAL_MS = 100L
        const val MOVE_CANCEL_DIST_DP = 12f
        const val EDGE_THRESHOLD = 0.82f
        const val EDGE_SPEED_DP_PER_TICK = 3f
    }
}
