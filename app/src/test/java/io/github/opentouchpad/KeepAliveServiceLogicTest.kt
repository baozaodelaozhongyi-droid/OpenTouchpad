package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepAliveServiceLogicTest {

    @Test
    fun foregroundPromotionFailureFallsBackToNotifyAndAlreadyPromotedSkipsStartForeground() {
        // Initial promotion succeeds -> notify not called
        var fgCalls = 0
        var notifyCalls = 0
        assertTrue(
            resolveForegroundPromotion(
                alreadyPromoted = false,
                startForegroundAction = { fgCalls++ },
                notifyAction = { notifyCalls++ },
            ),
        )
        assertEquals(1, fgCalls)
        assertEquals(0, notifyCalls)

        // Already promoted -> refreshes via notify without re-invoking startForeground
        assertTrue(
            resolveForegroundPromotion(
                alreadyPromoted = true,
                startForegroundAction = { fgCalls++ },
                notifyAction = { notifyCalls++ },
            ),
        )
        assertEquals(1, fgCalls)
        assertEquals(1, notifyCalls)

        // Initial promotion throws (e.g. ForegroundServiceStartNotAllowedException / SecurityException)
        // -> falls back to notify and returns false so service stops cleanly
        assertFalse(
            resolveForegroundPromotion(
                alreadyPromoted = false,
                startForegroundAction = { throw SecurityException("FGS blocked") },
                notifyAction = { notifyCalls++ },
            ),
        )
        assertEquals(2, notifyCalls)
    }

    @Test
    fun partialObserverRegistrationRollsBackFirstUriAndRetriesMissingComponentOnNextSync() {
        var nextObsId = 1
        var nextRcvId = 1
        val unregisteredObservers = mutableListOf<String>()
        val unregisteredReceivers = mutableListOf<String>()
        var failFirstUri = false
        var failSecondUri = true
        var failReceiver = false
        var obsRegisterCount = 0
        var rcvRegisterCount = 0

        val registrar = KeepAliveWatchdogRegistrar<String, String>(
            createObserver = { "obs-${nextObsId++}" },
            registerEnabledServicesObserver = {
                obsRegisterCount++
                if (failFirstUri) throw SecurityException("uri1 denied")
            },
            registerAccessibilityEnabledObserver = {
                if (failSecondUri) throw SecurityException("uri2 denied")
            },
            unregisterObserver = { unregisteredObservers += it },
            createReceiver = { "rcv-${nextRcvId++}" },
            registerReceiver = {
                rcvRegisterCount++
                if (failReceiver) throw IllegalStateException("receiver denied")
            },
            unregisterReceiver = { unregisteredReceivers += it },
        )

        // 1. First URI succeeds, second URI fails -> observer MUST be rolled back immediately!
        registrar.sync(shouldWatch = true)
        assertNull("Partial observer registration must not be retained", registrar.settingsObserver)
        assertEquals(listOf("obs-1"), unregisteredObservers)
        assertEquals("rcv-1", registrar.userPresentReceiver)
        assertFalse(registrar.isFullyRegistered)
        assertEquals(1, rcvRegisterCount)

        // 2. First URI fails immediately -> no rollback unregister call needed
        failFirstUri = true
        failSecondUri = false
        registrar.sync(shouldWatch = true)
        assertNull(registrar.settingsObserver)
        assertEquals(listOf("obs-1"), unregisteredObservers)
        assertEquals("Receiver must not be double-registered on retry", 1, rcvRegisterCount)

        // 3. Observer succeeds on next sync -> now fully registered without duplicating receiver
        failFirstUri = false
        registrar.sync(shouldWatch = true)
        assertNotNull(registrar.settingsObserver)
        assertEquals("obs-3", registrar.settingsObserver)
        assertEquals("rcv-1", registrar.userPresentReceiver)
        assertTrue(registrar.isFullyRegistered)
        assertEquals(1, rcvRegisterCount)

        // 4. Subsequent sync when already registered is a no-op
        val obsCountBefore = obsRegisterCount
        registrar.sync(shouldWatch = true)
        assertEquals(obsCountBefore, obsRegisterCount)
        assertEquals(1, rcvRegisterCount)

        // 5. sync(false) unregisters both observer and receiver cleanly
        registrar.sync(shouldWatch = false)
        assertNull(registrar.settingsObserver)
        assertNull(registrar.userPresentReceiver)
        assertFalse(registrar.isFullyRegistered)
        assertEquals(listOf("obs-1", "obs-3"), unregisteredObservers)
        assertEquals(listOf("rcv-1"), unregisteredReceivers)
    }

    @Test
    fun delayedHealNotificationRefreshGuardBlocksDestroyedStaleUnpromotedAndDisabledStates() {
        // Only active, non-destroyed, already foreground-promoted service with guard enabled may refresh
        assertTrue(
            shouldRefreshKeepAliveNotificationAfterHeal(
                isCurrentInstance = true,
                isServiceDestroyed = false,
                isForegroundPromoted = true,
                forceKeepAccessibility = true,
            ),
        )
        // Destroyed service must never call promoteOrNotify
        assertFalse(
            shouldRefreshKeepAliveNotificationAfterHeal(
                isCurrentInstance = true,
                isServiceDestroyed = true,
                isForegroundPromoted = true,
                forceKeepAccessibility = true,
            ),
        )
        // Stale service instance (instance !== this) must never call promoteOrNotify
        assertFalse(
            shouldRefreshKeepAliveNotificationAfterHeal(
                isCurrentInstance = false,
                isServiceDestroyed = false,
                isForegroundPromoted = true,
                forceKeepAccessibility = true,
            ),
        )
        // Unpromoted service must never re-promote from delayed heal callback
        assertFalse(
            shouldRefreshKeepAliveNotificationAfterHeal(
                isCurrentInstance = true,
                isServiceDestroyed = false,
                isForegroundPromoted = false,
                forceKeepAccessibility = true,
            ),
        )
        // Disabled guard must never refresh or re-promote from delayed heal callback
        assertFalse(
            shouldRefreshKeepAliveNotificationAfterHeal(
                isCurrentInstance = true,
                isServiceDestroyed = false,
                isForegroundPromoted = true,
                forceKeepAccessibility = false,
            ),
        )
    }

    @Test
    fun asyncBroadcastFinishGuardFinishesAtMostOnceOnCallbackOrTimeout() {
        // Case 1: Callback completes before timeout -> finishes once and cancels timeout
        run {
            var finishCalls = 0
            var scheduled: Runnable? = null
            var cancelled = 0
            val guard = AsyncBroadcastFinishGuard(
                finishAction = { finishCalls++ },
                scheduleTimeout = { r, _ -> scheduled = r },
                cancelTimeout = { r -> if (scheduled === r) { cancelled++; scheduled = null } },
                timeoutMs = 1_500L,
            )
            guard.arm()
            assertNotNull(scheduled)
            assertFalse(guard.isFinished)

            guard.finishOnce()
            guard.finishOnce()
            assertTrue(guard.isFinished)
            assertEquals(1, finishCalls)
            assertEquals(1, cancelled)
            assertNull(scheduled)
        }

        // Case 2: Timeout fires before callback -> finishes once and late callback is ignored
        run {
            var finishCalls = 0
            var scheduled: Runnable? = null
            val guard = AsyncBroadcastFinishGuard(
                finishAction = { finishCalls++ },
                scheduleTimeout = { r, _ -> scheduled = r },
                cancelTimeout = { scheduled = null },
                timeoutMs = 1_500L,
            )
            guard.arm()
            scheduled!!.run()
            assertTrue(guard.isFinished)
            assertEquals(1, finishCalls)

            // Late heal callback must not call finish() a second time
            guard.finishOnce()
            assertEquals(1, finishCalls)
        }
    }

    @Test
    fun rapidStopDefersStopServiceOnlyWhileForegroundStartIsUnpromoted() {
        assertTrue(
            shouldDeferStopServiceUntilForegroundPromoted(
                pendingForegroundStart = true,
                isInstanceForegroundPromoted = false,
            ),
        )
        assertFalse(
            shouldDeferStopServiceUntilForegroundPromoted(
                pendingForegroundStart = true,
                isInstanceForegroundPromoted = true,
            ),
        )
        assertFalse(
            shouldDeferStopServiceUntilForegroundPromoted(
                pendingForegroundStart = false,
                isInstanceForegroundPromoted = false,
            ),
        )
        assertFalse(
            shouldDeferStopServiceUntilForegroundPromoted(
                pendingForegroundStart = false,
                isInstanceForegroundPromoted = true,
            ),
        )
    }

    @Test
    fun touchpadTilePresentationAndClickRoutingCoverAllStates() {
        val runningExpanded = resolveTouchpadTilePresentation(AccessibilityRunState.RUNNING, minimized = false)
        assertTrue(runningExpanded.active)
        assertEquals(R.string.tile_state_running, runningExpanded.subtitleRes)

        val runningMin = resolveTouchpadTilePresentation(AccessibilityRunState.RUNNING, minimized = true)
        assertFalse(runningMin.active)
        assertEquals(R.string.tile_state_minimized, runningMin.subtitleRes)

        val zombie = resolveTouchpadTilePresentation(AccessibilityRunState.ZOMBIE, minimized = false)
        assertFalse(zombie.active)
        assertEquals(R.string.tile_state_disconnected, zombie.subtitleRes)

        val unknown = resolveTouchpadTilePresentation(AccessibilityRunState.UNKNOWN, minimized = false)
        assertFalse(unknown.active)
        assertEquals(R.string.accessibility_state_unknown, unknown.subtitleRes)

        val disabled = resolveTouchpadTilePresentation(AccessibilityRunState.DISABLED, minimized = false)
        assertFalse(disabled.active)
        assertEquals(R.string.tile_state_disabled, disabled.subtitleRes)

        var toggles = 0
        var reconnects = 0
        var settingsOpens = 0
        var refreshes = 0

        executeTouchpadTileClick(
            action = AccessibilityAction.CONNECTED,
            onToggleMinimize = { toggles++ },
            onReconnect = { reconnects++ },
            onOpenSettings = { settingsOpens++ },
            onRefreshTile = { refreshes++ },
        )
        assertEquals(1, toggles)
        assertEquals(1, refreshes)

        executeTouchpadTileClick(
            action = AccessibilityAction.RECONNECT,
            onToggleMinimize = { toggles++ },
            onReconnect = { reconnects++ },
            onOpenSettings = { settingsOpens++ },
            onRefreshTile = { refreshes++ },
        )
        assertEquals(1, reconnects)
        assertEquals(2, refreshes)

        executeTouchpadTileClick(
            action = AccessibilityAction.OPEN_SETTINGS,
            onToggleMinimize = { toggles++ },
            onReconnect = { reconnects++ },
            onOpenSettings = { settingsOpens++ },
            onRefreshTile = { refreshes++ },
        )
        assertEquals(1, settingsOpens)
        assertEquals(2, refreshes)
    }
}
