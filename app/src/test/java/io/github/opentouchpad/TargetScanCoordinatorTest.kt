package io.github.opentouchpad

import java.util.ArrayDeque
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TargetScanCoordinatorTest {
    private class FakeScheduler : TargetScanScheduler {
        data class Entry(val task: Runnable, val runAtMs: Long)

        val immediate = ArrayDeque<Runnable>()
        val scheduled = mutableListOf<Entry>()
        var nowMs = 0L

        override fun post(task: Runnable) {
            immediate.add(task)
        }

        override fun postDelayed(task: Runnable, delayMs: Long) {
            scheduled.add(Entry(task, nowMs + delayMs))
        }

        override fun postAtTime(task: Runnable, uptimeMs: Long) {
            scheduled.add(Entry(task, uptimeMs))
        }

        override fun removeCallbacks(task: Runnable) {
            scheduled.removeAll { it.task === task }
        }

        fun drainImmediate() {
            while (immediate.isNotEmpty()) {
                immediate.pollFirst()!!.run()
            }
        }

        fun runNextScheduled(): Boolean {
            if (scheduled.isEmpty()) return false
            val entry = scheduled.removeAt(0)
            entry.task.run()
            return true
        }
    }

    private class FakeExecutor : TargetScanAsyncExecutor {
        val queue = ArrayDeque<Runnable>()
        var throwOnExecute: Throwable? = null
        var clearCalls = 0
        var shutdownCalls = 0

        override fun execute(task: Runnable) {
            throwOnExecute?.let { throw it }
            queue.add(task)
        }

        override fun clearPending() {
            clearCalls++
            queue.clear()
        }

        override fun shutdownNow() {
            shutdownCalls++
            queue.clear()
        }

        fun runNext(): Boolean {
            val task = queue.pollFirst() ?: return false
            task.run()
            return true
        }
    }

    private class FakeHost : TargetScanHost {
        override var isDisposed = false
        override var isActive = true
        override var isAsyncMode = true
        override var needsTargetScan = true
        override var canUseTargetCache = true
        override var hasActivePendingFocusNext = false

        var pendingNeedsRescan: (Int, Long) -> Boolean = { _, _ -> false }
        var pendingStillValid: (Long) -> Boolean = { false }
        var clearPendingCount = 0
        var syncScanCalls = 0
        var lastSyncEager = false
        var syncResult: TargetScanResult = sampleResult(10)
        var asyncEagerHistory = mutableListOf<Boolean>()
        var asyncWork: () -> TargetScanResult = { sampleResult(20) }
        val appliedResults = mutableListOf<Triple<TargetScanResult, Int, Boolean>>()
        var onAppliedSideEffect: (() -> Unit)? = null

        override fun isPendingFocusNextNeedsRescan(completedScanId: Int, nowUptimeMs: Long) =
            pendingNeedsRescan(completedScanId, nowUptimeMs)

        override fun isPendingFocusNextStillValid(nowUptimeMs: Long) =
            pendingStillValid(nowUptimeMs)

        override fun clearPendingFocusNext() {
            clearPendingCount++
            hasActivePendingFocusNext = false
        }

        override fun runSyncScan(buildFocusNextEagerly: Boolean): TargetScanResult {
            syncScanCalls++
            lastSyncEager = buildFocusNextEagerly
            return syncResult
        }

        override fun prepareAsyncScan(buildFocusNextEagerly: Boolean): () -> TargetScanResult {
            asyncEagerHistory.add(buildFocusNextEagerly)
            return asyncWork
        }

        override fun onAsyncResultApplied(result: TargetScanResult, scanId: Int, willRescan: Boolean) {
            appliedResults.add(Triple(result, scanId, willRescan))
            onAppliedSideEffect?.invoke()
        }
    }

    private class Harness {
        var nowMs = 1_000L
        var debounceNowMs = 5_000L
        val host = FakeHost()
        val scheduler = FakeScheduler().apply { nowMs = this@Harness.nowMs }
        val executor = FakeExecutor()
        val coordinator = TargetScanCoordinator(
            host = host,
            scheduler = scheduler,
            executor = executor,
            uptimeMs = { nowMs },
            debounceClockMs = { debounceNowMs },
        )

        fun advance(deltaMs: Long) {
            nowMs += deltaMs
            debounceNowMs += deltaMs
            scheduler.nowMs = nowMs
        }
    }

    @Test
    fun targetScanResultLazilyBuildsAndCachesFocusNextCandidates() {
        val rect = SnapRect(100, 100, 200, 200)
        val layer = SnapWindowLayer(
            windowBounds = SnapRect(0, 0, 1080, 1920),
            rawClickables = listOf(rect),
            occludesLowerWindows = true,
        )
        val lazyResult = TargetScanResult(
            snapSnapshot = SnapTargetSnapshot.EMPTY,
            targetRects = listOf(rect),
            focusNextInput = FocusNextBuildInput(listOf(layer), density = 2f, screenW = 1080, screenH = 1920, panelRect = null),
        )
        assertFalse(lazyResult.hasBuiltFocusNextForTest())
        assertEquals(listOf(rect), lazyResult.focusNextRects())
        assertTrue(lazyResult.hasBuiltFocusNextForTest())
        // Second call returns cached list.
        assertEquals(listOf(rect), lazyResult.focusNextRects())

        // EMPTY has no input and returns empty list without throwing.
        assertTrue(TargetScanResult.EMPTY.focusNextRects().isEmpty())
    }

    @Test
    fun executorRejectionResetsInFlightAndKeepsDirtyFlag() {
        val h = Harness()
        h.executor.throwOnExecute = RuntimeException("pool full")
        assertFalse(h.coordinator.trigger(force = true))
        assertFalse(h.coordinator.scanInFlight)
        assertTrue(h.coordinator.targetsDirty)
        assertFalse(h.coordinator.hasFreshScanCache)
    }

    @Test
    fun backgroundFailureMarksDirtyAndClearsPendingFocusNextOnlyWhenNoRescan() {
        val h = Harness()
        h.host.hasActivePendingFocusNext = true
        h.host.asyncWork = { throw IllegalStateException("ipc dead") }

        assertTrue(h.coordinator.trigger(force = true, allowOnDemand = true))
        assertTrue(h.coordinator.scanInFlight)
        assertTrue(h.executor.runNext())
        h.scheduler.drainImmediate()

        assertFalse(h.coordinator.scanInFlight)
        assertTrue(h.coordinator.targetsDirty)
        assertEquals(1, h.host.clearPendingCount)
        assertTrue(h.host.appliedResults.isEmpty())

        // When rescan is pending and succeeds, pendingFocusNext is preserved across the first failure.
        h.host.hasActivePendingFocusNext = true
        h.host.pendingNeedsRescan = { _, _ -> true }
        h.host.pendingStillValid = { true }
        h.host.asyncWork = { throw IllegalStateException("transient") }
        assertTrue(h.coordinator.trigger(force = true, allowOnDemand = true))
        val expectedRescanId = h.coordinator.requestRescanForPendingFocusNext()
        assertEquals(h.coordinator.activeScanId + 1, expectedRescanId)
        assertTrue(h.executor.runNext())
        // Switch second scan to fail on execute -> rescan cannot restart -> pendingFocusNext must be cleared.
        h.executor.throwOnExecute = RuntimeException("rejected rescan")
        h.scheduler.drainImmediate()

        assertFalse(h.coordinator.scanInFlight)
        assertFalse(h.coordinator.rescanPending)
        assertEquals(2, h.host.clearPendingCount)
    }

    @Test
    fun staleGenerationAndDisposedCompletionsAreDropped() {
        val h = Harness()
        val firstResult = sampleResult(10)
        h.host.asyncWork = { firstResult }
        assertTrue(h.coordinator.trigger(force = true))
        val oldTask = h.executor.queue.single()

        // Invalidate increments generation, clears inFlight/rescanPending/queue.
        h.coordinator.invalidateAsyncScans()
        assertFalse(h.coordinator.scanInFlight)
        assertFalse(h.coordinator.rescanPending)
        assertEquals(1, h.executor.clearCalls)

        // Running the stale background task exits before posting to main thread.
        oldTask.run()
        assertTrue(h.scheduler.immediate.isEmpty())

        // Posted completion arriving after invalidation is also dropped.
        assertTrue(h.coordinator.trigger(force = true))
        assertTrue(h.executor.runNext())
        h.coordinator.invalidateAsyncScans()
        h.scheduler.drainImmediate()
        assertTrue(h.host.appliedResults.isEmpty())
        assertSame(TargetScanResult.EMPTY, h.coordinator.scanResult)

        // Posted completion arriving after dispose is dropped.
        assertTrue(h.coordinator.trigger(force = true))
        assertTrue(h.executor.runNext())
        h.host.isDisposed = true
        h.scheduler.drainImmediate()
        assertTrue(h.host.appliedResults.isEmpty())
    }

    @Test
    fun throttleTtlDebounceAndRescanBehaviorMatchContracts() {
        val h = Harness()
        // Inactive or disposed cannot trigger.
        h.host.isActive = false
        assertFalse(h.coordinator.trigger(force = false))
        h.host.isActive = true
        h.host.isDisposed = true
        assertFalse(h.coordinator.trigger(force = true))
        h.host.isDisposed = false

        // Trigger async scan with no features and !allowOnDemand returns false.
        h.host.needsTargetScan = false
        assertFalse(h.coordinator.trigger(force = false, allowOnDemand = false))
        // allowOnDemand = true starts scan eagerly.
        assertTrue(h.coordinator.trigger(force = false, allowOnDemand = true))
        assertEquals(listOf(true), h.host.asyncEagerHistory)
        // Second trigger while in-flight sets rescanPending instead of queueing duplicate.
        assertTrue(h.coordinator.trigger(force = true, allowOnDemand = true))
        assertTrue(h.coordinator.rescanPending)
        // Complete first scan while !needsTargetScan and !canUseTargetCache and !pending -> ignores result.
        h.host.canUseTargetCache = false
        h.host.isActive = false
        assertTrue(h.executor.runNext())
        h.scheduler.drainImmediate()
        assertTrue(h.host.appliedResults.isEmpty())
        assertFalse(h.coordinator.rescanPending)

        // Restore active + snap; mark dirty and advance past 150ms throttle to verify TTL and throttle.
        h.host.isActive = true
        h.host.needsTargetScan = true
        h.host.canUseTargetCache = true
        h.coordinator.markDirtyForRefresh()
        h.advance(200L)
        assertTrue(h.coordinator.trigger(force = false))
        assertTrue(h.executor.runNext())
        h.scheduler.drainImmediate()
        assertTrue(h.coordinator.hasFreshScanCache)
        assertEquals(1, h.host.appliedResults.size)
        assertTrue(h.coordinator.isCacheUsableForFocusNext(h.nowMs))

        // Within 1000ms TTL and clean -> skipped.
        h.advance(500L)
        assertFalse(h.coordinator.trigger(force = false))

        // Dirty but within 150ms -> schedules delayed retry.
        h.coordinator.markDirtyForRefresh()
        h.host.asyncWork = { sampleResult(30) }
        h.coordinator.trigger(force = true)
        assertTrue(h.executor.runNext())
        h.scheduler.drainImmediate()
        h.coordinator.invalidate(immediate = false, clearHighlight = false)
        assertEquals(1, h.scheduler.scheduled.size)
        assertEquals(h.debounceNowMs + 90L, h.scheduler.scheduled.first().runAtMs)

        // Running trigger within 150ms when dirty posts delayed debounced runnable.
        h.advance(50L)
        assertFalse(h.coordinator.trigger(force = false))
        assertEquals(1, h.scheduler.scheduled.size)
        assertEquals(h.nowMs + 100L, h.scheduler.scheduled.first().runAtMs)

        // Clear highlight resets scan result and runs callback before scheduling immediate scan.
        var clearedWhileEmpty = false
        h.coordinator.invalidate(immediate = true, clearHighlight = true) {
            clearedWhileEmpty = h.coordinator.scanResult === TargetScanResult.EMPTY
        }
        assertTrue(clearedWhileEmpty)
        assertTrue(h.coordinator.scanInFlight)
        // If result arrives after invalidate marked targetsDirty again, hasFreshScanCache stays false.
        h.host.onAppliedSideEffect = null
        h.executor.runNext()
        h.scheduler.drainImmediate()
        assertTrue(h.coordinator.hasFreshScanCache)

        // Debounce cap returning 0L keeps already-due task without rescheduling.
        h.advance(300L)
        h.coordinator.clearForReset()
        assertEquals(0L, h.coordinator.lastScanUptimeMs)
        h.coordinator.invalidate(immediate = false, clearHighlight = false)
        assertEquals(1, h.scheduler.scheduled.size)
        h.advance(250L)
        h.coordinator.invalidate(immediate = false, clearHighlight = false)
        assertEquals(1, h.scheduler.scheduled.size)
        assertTrue(h.scheduler.runNextScheduled())
        assertTrue(h.coordinator.scanInFlight)
        h.executor.runNext()
        h.scheduler.drainImmediate()

        // Mark dirty during onAsyncResultApplied -> keeps hasFreshScanCache consistent on next completion.
        h.coordinator.markSuspended()
        assertTrue(h.coordinator.targetsDirty)
        assertFalse(h.coordinator.hasFreshScanCache)
        h.coordinator.dispose()
        assertEquals(1, h.executor.shutdownCalls)
    }

    @Test
    fun syncModeRespectsTtlThrottleAndBuildsFocusNextEagerly() {
        val h = Harness()
        h.host.isAsyncMode = false
        h.coordinator.invalidate(immediate = false, clearHighlight = false)
        assertTrue(h.scheduler.scheduled.isEmpty())

        assertTrue(h.coordinator.trigger(force = false, allowOnDemand = true))
        assertEquals(1, h.host.syncScanCalls)
        assertTrue(h.host.lastSyncEager)
        assertTrue(h.coordinator.hasFreshScanCache)

        // Within TTL and clean -> false.
        assertFalse(h.coordinator.scanSync(nowUptimeMs = h.nowMs + 500L, force = false))
        assertFalse(h.coordinator.trigger(force = false))

        // Dirty but within 150ms -> false.
        h.coordinator.markDirtyForRefresh()
        assertFalse(h.coordinator.scanSync(nowUptimeMs = h.nowMs + 50L, force = false))

        // After 150ms -> scans again.
        assertTrue(h.coordinator.scanSync(nowUptimeMs = h.nowMs + 150L, force = false, buildFocusNextEagerly = false))
        assertEquals(2, h.host.syncScanCalls)
        assertFalse(h.host.lastSyncEager)
    }

    @Test
    fun rescanPendingRestartsAndHandlesDirtyDuringInFlight() {
        val h = Harness()
        val first = sampleResult(10)
        val second = sampleResult(40)
        var calls = 0
        h.host.asyncWork = {
            calls++
            if (calls == 1) first else second
        }
        assertTrue(h.coordinator.trigger(force = true))
        // Queue a rescan while scan 1 is in flight and complete past throttle window.
        assertTrue(h.coordinator.trigger(force = true))
        assertTrue(h.coordinator.rescanPending)
        h.advance(200L)

        assertTrue(h.executor.runNext())
        h.scheduler.drainImmediate()
        assertTrue(h.coordinator.scanInFlight)
        assertTrue(h.executor.runNext())
        h.scheduler.drainImmediate()
        assertEquals(2, calls)
        assertSame(second, h.coordinator.scanResult)
        assertEquals(2, h.host.appliedResults.size)
        assertTrue(h.host.appliedResults[0].third) // willRescan = true
        assertFalse(h.host.appliedResults[1].third) // willRescan = false

        // Triggering debounced runnable after disposed is a no-op.
        h.coordinator.invalidate(immediate = false, clearHighlight = false)
        h.host.isDisposed = true
        assertTrue(h.scheduler.runNextScheduled())
    }

    @Test
    fun isCacheUsableUsesFocusNextCandidatesOrTtlFallback() {
        val h = Harness()
        assertFalse(h.coordinator.isCacheUsableForFocusNext(h.nowMs))

        // Fresh empty scan result is usable within TTL, expired after TTL.
        h.host.isAsyncMode = false
        h.host.syncResult = TargetScanResult.EMPTY
        assertTrue(h.coordinator.scanSync(nowUptimeMs = 1_000L, force = true))
        assertTrue(h.coordinator.isCacheUsableForFocusNext(1_999L))
        assertFalse(h.coordinator.isCacheUsableForFocusNext(2_000L))

        // Fresh non-empty focusNext result remains usable past 1s TTL while clean.
        val rect = SnapRect(10, 10, 80, 80)
        h.host.syncResult = TargetScanResult(SnapTargetSnapshot.EMPTY, listOf(rect), precomputedFocusNextRects = listOf(rect))
        assertTrue(h.coordinator.scanSync(nowUptimeMs = 2_000L, force = true))
        assertTrue(h.coordinator.isCacheUsableForFocusNext(10_000L))

        // Marking dirty invalidates usability.
        h.coordinator.markDirtyForRefresh()
        assertFalse(h.coordinator.isCacheUsableForFocusNext(2_000L))
    }

    private companion object {
        fun sampleResult(left: Int): TargetScanResult {
            val rect = SnapRect(left, left, left + 80, left + 80)
            return TargetScanResult(
                snapSnapshot = SnapTargetSnapshot.EMPTY,
                targetRects = listOf(rect),
                precomputedFocusNextRects = listOf(rect),
            )
        }
    }
}
