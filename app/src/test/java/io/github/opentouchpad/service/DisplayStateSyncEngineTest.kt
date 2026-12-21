package io.github.opentouchpad.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayStateSyncEngineTest {

    private class FakeScheduler : GestureDispatchScheduler {
        private data class ScheduledTask(
            val runAtMs: Long,
            val seq: Long,
            val runnable: Runnable,
        )

        var nowMs: Long = 0L
        private var nextSeq = 0L
        private val tasks = mutableListOf<ScheduledTask>()

        override fun post(r: Runnable) {
            tasks += ScheduledTask(nowMs, nextSeq++, r)
        }

        override fun postDelayed(r: Runnable, delayMs: Long) {
            tasks += ScheduledTask(nowMs + delayMs.coerceAtLeast(0L), nextSeq++, r)
        }

        override fun removeCallbacks(r: Runnable) {
            tasks.removeAll { it.runnable === r }
        }

        fun pendingCount(): Int = tasks.size

        fun runImmediate() {
            advanceBy(0L)
        }

        fun advanceBy(deltaMs: Long) {
            val targetMs = nowMs + deltaMs.coerceAtLeast(0L)
            while (true) {
                val next = tasks
                    .filter { it.runAtMs <= targetMs }
                    .minWithOrNull(compareBy<ScheduledTask> { it.runAtMs }.thenBy { it.seq })
                    ?: break
                tasks.remove(next)
                if (next.runAtMs > nowMs) {
                    nowMs = next.runAtMs
                }
                next.runnable.run()
            }
            if (targetMs > nowMs) {
                nowMs = targetMs
            }
        }
    }

    private class FakeDisplaySyncHost : DisplayStateSyncHost {
        override var isReady: Boolean = true
        override var isDestroyed: Boolean = false
        override var isScreenOff: Boolean = false
        override var isInteracting: Boolean = false
        override var hasPendingKeyboardMinimizeSync: Boolean = false

        // Live display state simulated by test
        var liveScreenW: Int = 1080
        var liveScreenH: Int = 2400
        var liveIsLandscape: Boolean = false
        var liveRotation: Int = 0
        var liveAttachedWindowRotation: Int = 0
        var liveBallOutOfBounds: Boolean = false
        var expectedAutoHidden: Boolean = false

        // Last observed & last built panel state (mirrors TouchpadService fields)
        var observedW: Int = 1080
        var observedH: Int = 2400
        var observedLand: Boolean = false
        var observedRot: Int = 0

        var lastPanelW: Int = 1080
        var lastPanelH: Int = 2400
        var lastPanelLand: Boolean = false
        var lastPanelRot: Int = 0
        var landscapeAutoHidden: Boolean = false

        val events = mutableListOf<String>()
        var rebuildCount: Int = 0
        var relayoutCount: Int = 0
        var metricsChangedCount: Int = 0
        var deferVisibilityCount: Int = 0
        var flushKeyboardCount: Int = 0
        var idleNotifications: Int = 0

        lateinit var engine: DisplayStateSyncEngine

        fun setLiveDisplay(
            w: Int,
            h: Int,
            landscape: Boolean,
            rotation: Int,
            attachedWindowRotation: Int = rotation,
            ballOutOfBounds: Boolean = false,
        ) {
            liveScreenW = w
            liveScreenH = h
            liveIsLandscape = landscape
            liveRotation = rotation
            liveAttachedWindowRotation = attachedWindowRotation
            liveBallOutOfBounds = ballOutOfBounds
        }

        fun buildSnapshotFrom(
            w: Int = liveScreenW,
            h: Int = liveScreenH,
            landscape: Boolean = liveIsLandscape,
            rotation: Int = liveRotation,
            attachedWindowRotation: Int = liveAttachedWindowRotation,
            ballOutOfBounds: Boolean = liveBallOutOfBounds,
        ): DisplaySyncSnapshot {
            val changed = w != observedW || h != observedH || landscape != observedLand || rotation != observedRot
            observedW = w
            observedH = h
            observedLand = landscape
            observedRot = rotation
            return DisplaySyncSnapshot(
                screenW = w,
                screenH = h,
                isLandscape = landscape,
                displayRotation = rotation,
                metricsChanged = changed,
                lastPanelScreenW = lastPanelW,
                lastPanelScreenH = lastPanelH,
                lastPanelLandscape = lastPanelLand,
                lastPanelDisplayRotation = lastPanelRot,
                landscapeAutoHidden = landscapeAutoHidden,
                expectedAutoHidden = expectedAutoHidden,
                attachedWindowRotation = attachedWindowRotation,
                isBallWindowOutOfBounds = ballOutOfBounds,
            )
        }

        override fun refreshDisplayMetrics(): DisplaySyncSnapshot = buildSnapshotFrom()

        override fun onMetricsChanged(screenW: Int, screenH: Int) {
            metricsChangedCount++
            events += "metrics(${screenW}x$screenH)"
        }

        override fun onRebuildPanelForSync(landscape: Boolean, syncKeyboardAfter: Boolean) {
            engine.onPanelRebuildStarted()
            rebuildCount++
            lastPanelW = observedW
            lastPanelH = observedH
            lastPanelLand = landscape
            lastPanelRot = observedRot
            landscapeAutoHidden = expectedAutoHidden
            liveAttachedWindowRotation = observedRot
            liveBallOutOfBounds = false
            events += "rebuild(land=$landscape,kb=$syncKeyboardAfter,${lastPanelW}x$lastPanelH)"
        }

        override fun onDeferRotationVisibility(landscape: Boolean) {
            deferVisibilityCount++
            landscapeAutoHidden = expectedAutoHidden
            events += "deferVisibility(land=$landscape)"
        }

        override fun onRelayoutAttachedBallOnWake() {
            relayoutCount++
            events += "relayout"
        }

        override fun onFlushKeyboardMinimizeSync() {
            flushKeyboardCount++
            hasPendingKeyboardMinimizeSync = false
            events += "flushKeyboard"
        }

        override fun onInteractionIdle() {
            idleNotifications++
        }
    }

    private fun createHarness(): Pair<FakeDisplaySyncHost, FakeScheduler> {
        val host = FakeDisplaySyncHost()
        val scheduler = FakeScheduler()
        host.engine = DisplayStateSyncEngine(host = host, scheduler = scheduler)
        return host to scheduler
    }

    @Test
    fun interruptedRotationWhileAsleepCommitsOnlyLatestDisplayWhenIdle() {
        for (interruptBeforeSleep in listOf(true, false)) {
            val (host, scheduler) = createHarness()
            val engine = host.engine
            host.isInteracting = true
            host.setLiveDisplay(2400, 1080, landscape = true, rotation = 1)
            engine.onOverlayWindowConfigurationChanged()
            assertTrue(engine.pendingBoundsRebuild)
            host.isInteracting = false
            engine.flushPendingRebuild()
            if (interruptBeforeSleep) engine.onInterrupt()
            host.isScreenOff = true
            engine.onScreenOff()
            if (!interruptBeforeSleep) engine.onInterrupt()
            host.setLiveDisplay(1080, 2400, landscape = false, rotation = 2)
            engine.requestPanelRebuild()
            engine.onOverlayWindowConfigurationChanged()
            assertFalse(engine.syncBoundsIfChanged(rebuildNow = true))
            assertEquals(1, host.observedRot)
            assertEquals(0, scheduler.pendingCount())
            assertEquals(0, host.rebuildCount)

            host.isScreenOff = false
            host.isInteracting = true
            engine.onScreenOn()
            engine.onUserPresent()
            scheduler.advanceBy(1000)
            assertEquals(0, host.rebuildCount)
            host.setLiveDisplay(2400, 1080, landscape = true, rotation = 3)
            host.isInteracting = false
            repeat(3) { engine.flushPendingRebuild() }
            scheduler.runImmediate()
            assertEquals(1, host.rebuildCount)
            assertEquals(3, host.lastPanelRot)
            assertFalse(engine.pendingBoundsRebuild)
            assertEquals(0, scheduler.pendingCount())
        }
    }

    @Test
    fun configChangeDuringScreenOffDoesNotRebuildUntilScreenTurnsOnWithLivePortraitMetrics() {
        val (host, scheduler) = createHarness()

        // Screen turns off while portrait
        host.isScreenOff = true
        host.engine.onScreenOff()

        // Transient landscape configuration arrives while screen is off (e.g. AOD / lockscreen / sensor)
        host.setLiveDisplay(2400, 1080, landscape = true, rotation = 1)
        host.engine.onConfigurationChanged(
            refreshWithNewConfig = { host.buildSnapshotFrom() },
            extraVisualChanged = { false },
        )
        host.engine.onOverlayWindowConfigurationChanged()

        // Must never rebuild, never relayout, and never leave timers running while screen is off
        assertEquals(0, host.rebuildCount)
        assertEquals(0, host.relayoutCount)
        assertEquals(0, scheduler.pendingCount())
        assertTrue(host.engine.pendingBoundsRebuild)

        // Screen wakes up back in portrait -> rebuilds cleanly once with portrait metrics
        host.setLiveDisplay(1080, 2400, landscape = false, rotation = 0)
        host.isScreenOff = false
        host.engine.onScreenOn()
        scheduler.runImmediate()

        assertEquals(1, host.rebuildCount)
        assertEquals(0, host.relayoutCount)
        assertEquals(1080, host.lastPanelW)
        assertEquals(2400, host.lastPanelH)
        assertFalse(host.lastPanelLand)
        assertFalse(host.engine.pendingBoundsRebuild)

        // Wake settle checks run at 160ms & 480ms as no-ops and then stop cleanly
        scheduler.advanceBy(1_000L)
        assertEquals(1, host.rebuildCount)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun screenOffCuttingShortDeferredConfigSettlePreservesPendingRebuildForWake() {
        val (host, scheduler) = createHarness()

        // Previously built in landscape
        host.setLiveDisplay(2400, 1080, landscape = true, rotation = 1)
        host.engine.syncBoundsIfChanged(rebuildNow = true)
        assertEquals(1, host.rebuildCount)
        assertTrue(host.lastPanelLand)

        // Config change to portrait arrives with 1-frame lagging metrics right before screen-off
        host.engine.onConfigurationChanged(
            refreshWithNewConfig = { host.buildSnapshotFrom(w = 2400, h = 1080, landscape = false, rotation = 1) },
            extraVisualChanged = { false },
        )
        assertEquals(2, host.rebuildCount)
        assertEquals(2400, host.lastPanelW)
        assertTrue(host.engine.isDeferredCheckPending)

        // 15ms later screen turns off before the 120ms deferred settle fires
        scheduler.advanceBy(15L)
        host.isScreenOff = true
        host.engine.onScreenOff()

        assertFalse(host.engine.isDeferredCheckPending)
        assertTrue(host.engine.pendingBoundsRebuild)
        assertEquals(0, scheduler.pendingCount())

        // Advancing time while screen is off triggers zero wakeups
        scheduler.advanceBy(5_000L)
        assertEquals(2, host.rebuildCount)

        // Screen wakes up in portrait -> rebuilds to 1080x2400 portrait immediately
        host.setLiveDisplay(1080, 2400, landscape = false, rotation = 0)
        host.isScreenOff = false
        host.engine.onScreenOn()
        scheduler.runImmediate()

        assertEquals(3, host.rebuildCount)
        assertEquals(1080, host.lastPanelW)
        assertEquals(2400, host.lastPanelH)
        assertFalse(host.lastPanelLand)
        assertEquals(0, host.lastPanelRot)
    }

    @Test
    fun delayedDisplayRotationAfterScreenOnIsCaughtByBoundedWakeSettleWithoutPolling() {
        val (host, scheduler) = createHarness()

        // Ball was left in landscape when screen turned off
        host.setLiveDisplay(2400, 1080, landscape = true, rotation = 1)
        host.engine.syncBoundsIfChanged(rebuildNow = true)
        assertEquals(1, host.rebuildCount)

        host.isScreenOff = true
        host.engine.onScreenOff()

        // Screen turns on, but display is STILL landscape at t=0ms and t=160ms
        host.isScreenOff = false
        host.engine.onScreenOn()
        assertEquals(1, host.rebuildCount)
        assertEquals(1, host.relayoutCount)

        scheduler.advanceBy(160L)
        assertEquals(1, host.rebuildCount)

        // At t=300ms Keyguard/WMS finishes rotating display back to portrait
        scheduler.advanceBy(140L)
        host.setLiveDisplay(1080, 2400, landscape = false, rotation = 0)

        // At t=480ms second wake settle fires and fixes portrait state automatically
        scheduler.advanceBy(180L)
        assertEquals(2, host.rebuildCount)
        assertEquals(1080, host.lastPanelW)
        assertEquals(2400, host.lastPanelH)
        assertFalse(host.lastPanelLand)
        assertEquals(0, scheduler.pendingCount())

        // No ongoing polling after bounded schedule finishes
        scheduler.advanceBy(60_000L)
        assertEquals(2, host.rebuildCount)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun quickScreenOffCancelsRemainingWakeSettleTimers() {
        val (host, scheduler) = createHarness()

        host.isScreenOff = false
        host.engine.onScreenOn()
        assertTrue(scheduler.pendingCount() > 0)

        scheduler.advanceBy(50L)
        host.isScreenOff = true
        host.engine.onScreenOff()
        assertEquals(0, scheduler.pendingCount())

        scheduler.advanceBy(10_000L)
        assertEquals(0, host.rebuildCount)
    }

    @Test
    fun userPresentReconcilesDelayedUnlockRotationAndRelayoutsWhenClean() {
        val (host, scheduler) = createHarness()

        // Clean unlock with unchanged portrait metrics triggers lightweight relayout + single unlock settle
        host.engine.onUserPresent()
        assertEquals(0, host.rebuildCount)
        assertEquals(1, host.relayoutCount)
        assertTrue(host.engine.isDeferredCheckPending)

        // Keyguard dismissal triggers late transition from stale landscape to portrait before +160ms
        host.setLiveDisplay(2400, 1080, landscape = true, rotation = 1)
        scheduler.advanceBy(160L)
        assertEquals(1, host.rebuildCount)
        assertTrue(host.lastPanelLand)
        assertEquals(0, scheduler.pendingCount())

        // Unlock when screen is off is ignored
        host.isScreenOff = true
        assertFalse(host.engine.onUserPresent())
        assertEquals(1, host.rebuildCount)
    }

    @Test
    fun activeGestureDefersRebuildUntilInteractionEndsAndDetectsWindowRotationOrOob() {
        val (host, scheduler) = createHarness()

        // User starts touching ball while attached window still carries stale rotation & OOB landscape pos
        host.isInteracting = true
        host.setLiveDisplay(
            w = 1080,
            h = 2400,
            landscape = false,
            rotation = 0,
            attachedWindowRotation = 1,
            ballOutOfBounds = true,
        )
        assertFalse(host.engine.syncBoundsIfChanged(rebuildNow = false))
        assertTrue(host.engine.pendingBoundsRebuild)
        assertEquals(0, host.rebuildCount)

        // Config change while interacting also defers and updates visibility only
        host.engine.onConfigurationChanged(
            refreshWithNewConfig = { host.buildSnapshotFrom() },
            extraVisualChanged = { false },
        )
        assertEquals(0, host.rebuildCount)
        assertEquals(1, host.deferVisibilityCount)

        // Flush while still interacting is a no-op
        host.engine.flushPendingRebuild()
        scheduler.runImmediate()
        assertEquals(0, host.rebuildCount)

        // Finger lifts -> flush rebuilds asynchronously on next loop with keyboard sync
        host.isInteracting = false
        host.engine.flushPendingRebuild()
        assertEquals(0, host.rebuildCount)
        scheduler.runImmediate()
        assertEquals(1, host.rebuildCount)
        assertTrue(host.events.any { it.startsWith("rebuild(land=false,kb=true") })
    }

    @Test
    fun interruptRequestKeyboardFlushAndDestroyLifecycleBehaveCleanly() {
        val (host, scheduler) = createHarness()

        // Keyboard-only pending sync flushes when no bounds rebuild is pending
        host.hasPendingKeyboardMinimizeSync = true
        host.engine.flushPendingRebuild()
        scheduler.runImmediate()
        assertEquals(1, host.flushKeyboardCount)
        assertEquals(0, host.rebuildCount)

        // Overlay window config change while awake syncs and schedules settle
        host.setLiveDisplay(2400, 1080, landscape = true, rotation = 1)
        host.engine.onOverlayWindowConfigurationChanged()
        assertEquals(1, host.rebuildCount)
        assertTrue(host.engine.isDeferredCheckPending)

        // Interrupt cancels deferred check and preserves pendingBoundsRebuild
        host.engine.onInterrupt()
        assertFalse(host.engine.isDeferredCheckPending)
        assertTrue(host.engine.pendingBoundsRebuild)
        assertEquals(0, scheduler.pendingCount())

        // Explicit recovery rebuild request posts and clears pending flag
        host.engine.requestPanelRebuild()
        scheduler.runImmediate()
        assertEquals(2, host.rebuildCount)
        assertFalse(host.engine.pendingBoundsRebuild)

        // Manual markPendingBoundsRebuild & destroy cleanup
        host.engine.markPendingBoundsRebuild()
        assertTrue(host.engine.pendingBoundsRebuild)
        host.isDestroyed = true
        host.engine.destroy()
        assertFalse(host.engine.pendingBoundsRebuild)
        assertEquals(0, scheduler.pendingCount())
        assertFalse(host.engine.syncBoundsIfChanged(rebuildNow = true))
        assertFalse(host.engine.onScreenOn())
    }
}
