package io.github.opentouchpad

internal class FocusNextBuildInput(
    val windowLayers: List<SnapWindowLayer>,
    val density: Float,
    val screenW: Int,
    val screenH: Int,
    val panelRect: SnapRect?,
)

internal class TargetScanResult(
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

internal interface TargetScanScheduler {
    fun post(task: Runnable)
    fun postDelayed(task: Runnable, delayMs: Long)
    fun postAtTime(task: Runnable, uptimeMs: Long)
    fun removeCallbacks(task: Runnable)
}

internal interface TargetScanAsyncExecutor {
    fun execute(task: Runnable)
    fun clearPending()
    fun shutdownNow()
}

internal interface TargetScanHost {
    val isDisposed: Boolean
    val isActive: Boolean
    val isAsyncMode: Boolean
    val needsTargetScan: Boolean
    val canUseTargetCache: Boolean
    val hasActivePendingFocusNext: Boolean
    fun isPendingFocusNextNeedsRescan(completedScanId: Int, nowUptimeMs: Long): Boolean
    fun isPendingFocusNextStillValid(nowUptimeMs: Long): Boolean
    fun clearPendingFocusNext()
    fun runSyncScan(buildFocusNextEagerly: Boolean): TargetScanResult
    fun prepareAsyncScan(buildFocusNextEagerly: Boolean): () -> TargetScanResult
    fun onAsyncResultApplied(result: TargetScanResult, scanId: Int, willRescan: Boolean)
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

/**
 * Pure-JVM coordinator for target scan scheduling, generation invalidation, throttle/TTL gating,
 * single-flight async execution with `rescanPending` coalescing, and failure/rejection recovery.
 */
internal class TargetScanCoordinator(
    private val host: TargetScanHost,
    private val scheduler: TargetScanScheduler,
    private val executor: TargetScanAsyncExecutor,
    private val uptimeMs: () -> Long,
    private val debounceClockMs: () -> Long = uptimeMs,
) {
    @Volatile
    var scanResult: TargetScanResult = TargetScanResult.EMPTY
        private set

    var hasFreshScanCache: Boolean = false
        private set

    var targetsDirty: Boolean = true
        private set

    var lastScanUptimeMs: Long = 0L
        private set

    var scanInFlight: Boolean = false
        private set

    var rescanPending: Boolean = false
        private set

    var activeScanId: Int = 0
        private set

    @Volatile
    var scanGeneration: Int = 0
        private set

    private var nextScanId: Int = 0
    private var firstDirtyUptimeMs: Long = 0L

    private val debouncedScanRunnable = Runnable {
        if (!host.isDisposed && host.isActive && host.needsTargetScan) {
            trigger(force = false)
        }
    }

    fun cancelDebouncedScan() {
        scheduler.removeCallbacks(debouncedScanRunnable)
    }

    fun markDirtyForRefresh() {
        cancelDebouncedScan()
        targetsDirty = true
        hasFreshScanCache = false
    }

    fun markSuspended() {
        targetsDirty = true
        hasFreshScanCache = false
    }

    fun invalidateAsyncScans() {
        scanGeneration++
        scanInFlight = false
        rescanPending = false
        executor.clearPending()
    }

    fun clearForReset() {
        invalidateAsyncScans()
        hasFreshScanCache = false
        firstDirtyUptimeMs = 0L
        lastScanUptimeMs = 0L
        scanResult = TargetScanResult.EMPTY
    }

    fun invalidate(
        immediate: Boolean = false,
        clearHighlight: Boolean = false,
        onClearHighlight: () -> Unit = {},
    ) {
        targetsDirty = true
        hasFreshScanCache = false
        if (clearHighlight) {
            invalidateAsyncScans()
            scanResult = TargetScanResult.EMPTY
            onClearHighlight()
        }
        if (host.isDisposed || !host.isActive || !host.needsTargetScan) return
        if (host.isAsyncMode) {
            val now = debounceClockMs()
            if (immediate) {
                firstDirtyUptimeMs = 0L
                cancelDebouncedScan()
                trigger(force = true)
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
                    cancelDebouncedScan()
                    scheduler.postAtTime(debouncedScanRunnable, deadlineMs)
                }
            }
        }
    }

    fun isCacheUsableForFocusNext(nowUptimeMs: Long): Boolean =
        hasFreshScanCache && !targetsDirty &&
            (scanResult.focusNextRects().isNotEmpty() ||
                (lastScanUptimeMs > 0L && nowUptimeMs - lastScanUptimeMs < CACHE_TTL_MS))

    fun requestRescanForPendingFocusNext(): Int {
        rescanPending = true
        return activeScanId + 1
    }

    fun scanSync(
        nowUptimeMs: Long = uptimeMs(),
        force: Boolean = false,
        buildFocusNextEagerly: Boolean = false,
    ): Boolean {
        if (!force && !targetsDirty && lastScanUptimeMs > 0L && nowUptimeMs - lastScanUptimeMs < CACHE_TTL_MS) {
            return false
        }
        if (!force && lastScanUptimeMs > 0L && nowUptimeMs - lastScanUptimeMs < MIN_SCAN_INTERVAL_MS) {
            return false
        }
        targetsDirty = false
        lastScanUptimeMs = nowUptimeMs
        scanResult = host.runSyncScan(buildFocusNextEagerly = buildFocusNextEagerly)
        hasFreshScanCache = true
        return true
    }

    fun trigger(force: Boolean, allowOnDemand: Boolean = false): Boolean {
        if (host.isDisposed || !host.isActive) return false
        val now = uptimeMs()
        if (!force && !targetsDirty && lastScanUptimeMs > 0L && now - lastScanUptimeMs < CACHE_TTL_MS) {
            return false
        }
        if (!force && lastScanUptimeMs > 0L && now - lastScanUptimeMs < MIN_SCAN_INTERVAL_MS) {
            if (targetsDirty && host.isAsyncMode && host.needsTargetScan) {
                val remainingMs = (MIN_SCAN_INTERVAL_MS - (now - lastScanUptimeMs)).coerceAtLeast(16L)
                cancelDebouncedScan()
                scheduler.postDelayed(debouncedScanRunnable, remainingMs)
            }
            return false
        }
        if (!host.isAsyncMode) {
            firstDirtyUptimeMs = 0L
            scanSync(
                nowUptimeMs = now,
                force = force,
                buildFocusNextEagerly = allowOnDemand || host.hasActivePendingFocusNext,
            )
            return true
        }
        if (scanInFlight) {
            rescanPending = true
            return true
        }
        if (!host.needsTargetScan && !allowOnDemand) return false
        scanInFlight = true
        targetsDirty = false
        firstDirtyUptimeMs = 0L
        lastScanUptimeMs = now
        val generation = scanGeneration
        val scanId = ++nextScanId
        activeScanId = scanId
        val buildFocusNextEagerly = allowOnDemand || host.hasActivePendingFocusNext
        val work = host.prepareAsyncScan(buildFocusNextEagerly = buildFocusNextEagerly)
        try {
            executor.execute {
                if (generation != scanGeneration) return@execute
                val result = try {
                    work()
                } catch (_: Exception) {
                    null
                }
                scheduler.post {
                    onAsyncCompleted(generation = generation, scanId = scanId, result = result)
                }
            }
            return true
        } catch (_: Exception) {
            scanInFlight = false
            targetsDirty = true
            return false
        }
    }

    private fun onAsyncCompleted(generation: Int, scanId: Int, result: TargetScanResult?) {
        if (host.isDisposed || generation != scanGeneration) return
        scanInFlight = false
        val pendingNeedsRescan = host.isPendingFocusNextNeedsRescan(scanId, uptimeMs())
        val willRescan = rescanPending && host.isActive && (host.needsTargetScan || pendingNeedsRescan)
        if (result == null) {
            targetsDirty = true
            if (host.hasActivePendingFocusNext && !willRescan) {
                host.clearPendingFocusNext()
            }
        } else if (host.needsTargetScan || host.canUseTargetCache || host.hasActivePendingFocusNext) {
            scanResult = result
            if (!targetsDirty) {
                hasFreshScanCache = true
            }
            host.onAsyncResultApplied(result = result, scanId = scanId, willRescan = willRescan)
        }
        if (rescanPending) {
            rescanPending = false
            val pendingStillNeedsRescan = host.isPendingFocusNextStillValid(uptimeMs())
            if (host.isActive && (host.needsTargetScan || pendingStillNeedsRescan)) {
                targetsDirty = true
                val restarted = trigger(
                    force = pendingStillNeedsRescan,
                    allowOnDemand = pendingStillNeedsRescan,
                )
                if (pendingStillNeedsRescan && !restarted) {
                    host.clearPendingFocusNext()
                }
            }
        }
    }

    fun dispose() {
        executor.shutdownNow()
    }

    companion object {
        const val CACHE_TTL_MS = 1_000L
        const val MIN_SCAN_INTERVAL_MS = 150L
    }
}
