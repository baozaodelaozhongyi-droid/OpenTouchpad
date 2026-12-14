package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityKeepAliveTest {

    private val pkg = "io.github.opentouchpad"
    private val cls = "io.github.opentouchpad.TouchpadService"
    private val fullName = "$pkg/$cls"
    private val shortName = "$pkg/.TouchpadService"
    private val otherA = "com.example.a/.ServiceA"
    private val otherB = "com.example.b/com.example.b.ServiceB"

    @Test
    fun canonicalComponentNameFormatsFullAndShortInputs() {
        assertEquals(fullName, AccessibilityKeepAlive.canonicalComponentName(pkg, cls))
        assertEquals(fullName, AccessibilityKeepAlive.canonicalComponentName(pkg, ".TouchpadService"))
    }

    @Test
    fun containsServiceHandlesAllFormsAndEdgeCases() {
        assertFalse(AccessibilityKeepAlive.containsService(null, pkg, cls))
        assertFalse(AccessibilityKeepAlive.containsService("", pkg, cls))
        assertFalse(AccessibilityKeepAlive.containsService("   :::  ", pkg, cls))
        assertFalse(AccessibilityKeepAlive.containsService("$otherA:$otherB", pkg, cls))

        assertTrue(AccessibilityKeepAlive.containsService(shortName, pkg, cls))
        assertTrue(AccessibilityKeepAlive.containsService(fullName, pkg, cls))
        assertTrue(AccessibilityKeepAlive.containsService("$otherA:$shortName:$otherB", pkg, cls))
        assertTrue(AccessibilityKeepAlive.containsService(":$otherA::$fullName:", pkg, cls))
        assertTrue(AccessibilityKeepAlive.containsService(" $shortName ", pkg, cls))
    }

    @Test
    fun addServicePreservesOtherServicesAndAvoidsDuplicates() {
        assertEquals(fullName, AccessibilityKeepAlive.addService(null, pkg, cls))
        assertEquals(fullName, AccessibilityKeepAlive.addService("", pkg, cls))
        assertEquals(fullName, AccessibilityKeepAlive.addService(":::", pkg, cls))

        val appended = AccessibilityKeepAlive.addService("$otherA:$otherB", pkg, cls)
        assertEquals("$otherA:$otherB:$fullName", appended)

        // Idempotent when canonical form is already present
        assertEquals("$otherA:$otherB:$fullName", AccessibilityKeepAlive.addService(appended, pkg, cls))

        // Does not duplicate when short form is already present
        val withShort = "$otherA:$shortName:$otherB"
        assertEquals(withShort, AccessibilityKeepAlive.addService(withShort, pkg, cls))
    }

    @Test
    fun removeServiceRemovesShortAndFullFormsAndPreservesOrder() {
        assertEquals("", AccessibilityKeepAlive.removeService(null, pkg, cls))
        assertEquals("", AccessibilityKeepAlive.removeService("", pkg, cls))
        assertEquals("", AccessibilityKeepAlive.removeService(shortName, pkg, cls))
        assertEquals("", AccessibilityKeepAlive.removeService(fullName, pkg, cls))

        assertEquals(
            "$otherA:$otherB",
            AccessibilityKeepAlive.removeService("$otherA:$shortName:$otherB", pkg, cls),
        )
        assertEquals(
            "$otherA:$otherB",
            AccessibilityKeepAlive.removeService("$otherA:$fullName:$otherB", pkg, cls),
        )
        // Removes both short and full forms if both appear
        assertEquals(
            "$otherA:$otherB",
            AccessibilityKeepAlive.removeService(":$shortName:$otherA:$fullName:$otherB:", pkg, cls),
        )
    }

    @Test
    fun classifyStateDistinguishesRunningZombieAndDisabled() {
        assertEquals(
            AccessibilityRunState.RUNNING,
            AccessibilityKeepAlive.classifyState(fullName, pkg, cls, isServiceRunning = true),
        )
        assertEquals(
            AccessibilityRunState.RUNNING,
            AccessibilityKeepAlive.classifyState(null, pkg, cls, isServiceRunning = true),
        )
        assertEquals(
            AccessibilityRunState.ZOMBIE,
            AccessibilityKeepAlive.classifyState(shortName, pkg, cls, isServiceRunning = false),
        )
        assertEquals(
            AccessibilityRunState.ZOMBIE,
            AccessibilityKeepAlive.classifyState("$otherA:$fullName", pkg, cls, isServiceRunning = false),
        )
        assertEquals(
            AccessibilityRunState.DISABLED,
            AccessibilityKeepAlive.classifyState(null, pkg, cls, isServiceRunning = false),
        )
        assertEquals(
            AccessibilityRunState.DISABLED,
            AccessibilityKeepAlive.classifyState("$otherA:$otherB", pkg, cls, isServiceRunning = false),
        )
    }

    @Test
    fun circuitBreakerEnforcesCooldownWindowTrippingAndResets() {
        val cb = SelfHealCircuitBreaker(
            minCooldownMs = 2_500L,
            windowMs = 60_000L,
            maxAttemptsInWindow = 3,
        )
        assertFalse(cb.isTripped)

        // Attempt 1 allowed at t = 0
        assertEquals(SelfHealCircuitBreaker.Decision.ALLOW, cb.tryAcquire(0L))
        // Within cooldown -> COOLDOWN (does not consume an attempt or trip)
        assertEquals(SelfHealCircuitBreaker.Decision.COOLDOWN, cb.tryAcquire(1_000L))
        assertEquals(SelfHealCircuitBreaker.Decision.COOLDOWN, cb.tryAcquire(2_499L))
        assertFalse(cb.isTripped)

        // Attempt 2 allowed at t = 2_500
        assertEquals(SelfHealCircuitBreaker.Decision.ALLOW, cb.tryAcquire(2_500L))
        // Attempt 3 allowed at t = 5_000
        assertEquals(SelfHealCircuitBreaker.Decision.ALLOW, cb.tryAcquire(5_000L))
        assertFalse(cb.isTripped)

        // Still inside cooldown right after attempt 3 -> COOLDOWN
        assertEquals(SelfHealCircuitBreaker.Decision.COOLDOWN, cb.tryAcquire(6_000L))
        assertFalse(cb.isTripped)

        // 4th attempt inside 60s window after cooldown -> TRIPPED
        assertEquals(SelfHealCircuitBreaker.Decision.TRIPPED, cb.tryAcquire(8_000L))
        assertTrue(cb.isTripped)

        // Remains tripped even far in the future until reset/recordHealthy
        assertEquals(SelfHealCircuitBreaker.Decision.TRIPPED, cb.tryAcquire(1_000_000L))
        assertTrue(cb.isTripped)

        // recordHealthy clears tripped state and history
        cb.recordHealthy()
        assertFalse(cb.isTripped)
        assertEquals(SelfHealCircuitBreaker.Decision.ALLOW, cb.tryAcquire(10_000L))

        // reset clears history as well
        cb.reset()
        assertFalse(cb.isTripped)
    }

    @Test
    fun circuitBreakerExpiresOldAttemptsAfterWindow() {
        val cb = SelfHealCircuitBreaker(
            minCooldownMs = 2_500L,
            windowMs = 60_000L,
            maxAttemptsInWindow = 3,
        )
        assertEquals(SelfHealCircuitBreaker.Decision.ALLOW, cb.tryAcquire(1_000L))
        assertEquals(SelfHealCircuitBreaker.Decision.ALLOW, cb.tryAcquire(4_000L))
        assertEquals(SelfHealCircuitBreaker.Decision.ALLOW, cb.tryAcquire(7_000L))

        // At t = 61_000, the first attempt at t = 1_000 has aged out (>= 60_000ms), so allow succeeds
        assertEquals(SelfHealCircuitBreaker.Decision.ALLOW, cb.tryAcquire(61_000L))
        assertFalse(cb.isTripped)

        // Next attempt at t = 63_500 still has 3 active attempts (4_000, 7_000, 61_000) -> trips
        assertEquals(SelfHealCircuitBreaker.Decision.TRIPPED, cb.tryAcquire(63_500L))
        assertTrue(cb.isTripped)
    }

    @Test
    fun adbGrantCommandMatchesExpectedFormat() {
        assertEquals(
            "adb shell pm grant io.github.opentouchpad android.permission.WRITE_SECURE_SETTINGS",
            AccessibilityKeepAlive.adbGrantCommand(pkg),
        )
    }

    @Test
    fun connectedServiceSkipsSettingsAndPermissionReads() {
        val state = AccessibilityKeepAlive.queryRunState(true, pkg, cls) { error("Unexpected read") }
        assertEquals(AccessibilityRunState.RUNNING, state)
        assertEquals(AccessibilityAction.CONNECTED, resolveAccessibilityAction(state) { error("Unexpected check") })
    }

    @Test
    fun failedReadIsDistinctFromDisabledAndAlwaysOpensSettings() {
        val unknown = AccessibilityKeepAlive.queryRunState(false, pkg, cls) {
            SecureSettingsReadResult.Failure(IllegalStateException())
        }
        assertEquals(AccessibilityRunState.UNKNOWN, unknown)
        assertEquals(AccessibilityAction.OPEN_SETTINGS, resolveAccessibilityAction(unknown) { true })
        for ((value, expected) in listOf(null to AccessibilityRunState.DISABLED, shortName to AccessibilityRunState.ZOMBIE)) {
            val state = AccessibilityKeepAlive.queryRunState(false, pkg, cls) {
                SecureSettingsReadResult.Success(value)
            }
            assertEquals(expected, state)
            assertEquals(AccessibilityAction.OPEN_SETTINGS, resolveAccessibilityAction(state) { false })
            assertEquals(AccessibilityAction.RECONNECT, resolveAccessibilityAction(state) { true })
        }
    }

    private class FakeKeepAliveScheduler(var nowMs: Long = 10_000L) : KeepAliveTaskScheduler {
        private data class Task(val runAtMs: Long, val seq: Long, val runnable: Runnable)

        private var nextSeq = 0L
        private val tasks = mutableListOf<Task>()

        override fun postDelayed(r: Runnable, delayMs: Long) {
            tasks += Task(nowMs + delayMs.coerceAtLeast(0L), nextSeq++, r)
        }

        override fun removeCallbacks(r: Runnable) {
            tasks.removeAll { it.runnable === r }
        }

        fun pendingCount(): Int = tasks.size

        fun clearAll() {
            tasks.clear()
        }

        fun advanceBy(deltaMs: Long) {
            val targetMs = nowMs + deltaMs.coerceAtLeast(0L)
            while (true) {
                val next = tasks
                    .filter { it.runAtMs <= targetMs }
                    .minWithOrNull(compareBy<Task> { it.runAtMs }.thenBy { it.seq })
                    ?: break
                tasks.remove(next)
                if (next.runAtMs > nowMs) nowMs = next.runAtMs
                next.runnable.run()
            }
            if (targetMs > nowMs) nowMs = targetMs
        }
    }

    private class FakeKeepAliveStore(
        var hasPerm: Boolean = true,
        var running: Boolean = false,
        var guardEnabled: Boolean = true,
        var currentServices: String? = null,
    ) : KeepAliveSettingsStore {
        var readResultProvider: (() -> SecureSettingsReadResult)? = null
        var putServicesHandler: (String) -> Boolean = { value ->
            currentServices = value
            true
        }
        var putEnabledHandler: (Int) -> Boolean = { true }

        val putServicesCalls = mutableListOf<String>()
        val putEnabledCalls = mutableListOf<Int>()
        var trippedNotifications = 0

        override fun hasWriteSecureSettings(): Boolean = hasPerm
        override fun isServiceRunning(): Boolean = running
        override fun isGuardEnabled(): Boolean = guardEnabled

        override fun readEnabledServices(): SecureSettingsReadResult =
            readResultProvider?.invoke() ?: SecureSettingsReadResult.Success(currentServices)

        override fun putEnabledServices(value: String): Boolean {
            putServicesCalls += value
            return putServicesHandler(value)
        }

        override fun putAccessibilityEnabled(enabled: Int): Boolean {
            putEnabledCalls += enabled
            return putEnabledHandler(enabled)
        }

        override fun onCircuitBreakerTripped() {
            trippedNotifications++
            guardEnabled = false
        }
    }

    @Test
    fun unifiedTaskOwnershipPreventsServiceDestroyFromStuckIsSelfUpdating() {
        val ownScheduler = FakeKeepAliveScheduler()
        val callerServiceScheduler = FakeKeepAliveScheduler()
        val coordinator = AccessibilityKeepAliveCoordinator(
            scheduler = ownScheduler,
            clock = { ownScheduler.nowMs },
        )
        val store = FakeKeepAliveStore(currentServices = "$otherA:$fullName")
        val results = mutableListOf<Boolean>()

        assertTrue(coordinator.healNow(pkg, cls, store, bypassCircuitBreaker = false) { results += it })
        assertTrue(coordinator.isSelfUpdating)
        assertEquals(listOf(otherA), store.putServicesCalls)

        // Simulate KeepAliveService.onDestroy() clearing all callbacks on the service's own Handler
        callerServiceScheduler.clearAll()

        // Coordinator's own scheduled zombie re-enable and clearSelfUpdating tasks still execute cleanly
        ownScheduler.advanceBy(AccessibilityKeepAlive.ZOMBIE_REBIND_DELAY_MS)
        assertEquals(listOf(true), results)
        assertEquals(listOf(otherA, "$otherA:$fullName"), store.putServicesCalls)
        assertEquals(listOf(1), store.putEnabledCalls)
        assertTrue(coordinator.isSelfUpdating)

        ownScheduler.advanceBy(AccessibilityKeepAlive.SELF_UPDATE_GUARD_MS)
        assertFalse("isSelfUpdating must clear on coordinator's own scheduler", coordinator.isSelfUpdating)
        assertEquals(0, ownScheduler.pendingCount())
    }

    @Test
    fun pauseCancelsPendingGuardZombieReenableAndClearsSelfUpdating() {
        // Case 1: explicit pauseGuardHeal() during 180ms zombie window
        val scheduler = FakeKeepAliveScheduler()
        val coordinator = AccessibilityKeepAliveCoordinator(
            scheduler = scheduler,
            clock = { scheduler.nowMs },
        )
        val store = FakeKeepAliveStore(currentServices = "$otherA:$fullName")
        val results = mutableListOf<Boolean>()

        assertTrue(coordinator.healNow(pkg, cls, store, bypassCircuitBreaker = false) { results += it })
        assertTrue(coordinator.isSelfUpdating)
        assertEquals(1, store.putServicesCalls.size)

        scheduler.advanceBy(50L)
        store.guardEnabled = false
        coordinator.pauseGuardHeal()

        // Pending caller notified false immediately; re-enable must never run
        assertEquals(listOf(false), results)
        scheduler.advanceBy(AccessibilityKeepAlive.ZOMBIE_REBIND_DELAY_MS)
        assertEquals(1, store.putServicesCalls.size)
        assertTrue(store.putEnabledCalls.isEmpty())

        // Self-updating guard still expires cleanly
        scheduler.advanceBy(AccessibilityKeepAlive.SELF_UPDATE_GUARD_MS)
        assertFalse(coordinator.isSelfUpdating)

        // Case 2: guard disabled right before runnable fires (without pauseGuardHeal called)
        scheduler.advanceBy(5_000L)
        store.guardEnabled = true
        store.currentServices = "$otherA:$fullName"
        store.putServicesCalls.clear()
        store.putEnabledCalls.clear()
        results.clear()

        assertTrue(coordinator.healNow(pkg, cls, store, bypassCircuitBreaker = false) { results += it })
        store.guardEnabled = false
        scheduler.advanceBy(AccessibilityKeepAlive.ZOMBIE_REBIND_DELAY_MS)
        assertEquals(listOf(false), results)
        assertEquals(1, store.putServicesCalls.size) // Only phase 1 remove; phase 2 aborted
        assertTrue(store.putEnabledCalls.isEmpty())
        scheduler.advanceBy(AccessibilityKeepAlive.SELF_UPDATE_GUARD_MS)
        assertFalse(coordinator.isSelfUpdating)

        // Case 3: pauseGuardHeal(cancelManual = false) does NOT cancel explicit manual bypass heal
        store.currentServices = "$otherA:$fullName"
        store.putServicesCalls.clear()
        results.clear()
        assertTrue(coordinator.healNow(pkg, cls, store, bypassCircuitBreaker = true) { results += it })
        coordinator.pauseGuardHeal(cancelManual = false)
        assertTrue(results.isEmpty())
        scheduler.advanceBy(AccessibilityKeepAlive.ZOMBIE_REBIND_DELAY_MS)
        assertEquals(listOf(true), results)
        assertEquals(2, store.putServicesCalls.size)
    }

    @Test
    fun interleavedRequestsRejectDuplicateGuardAndSupersedeOnManualBypass() {
        val scheduler = FakeKeepAliveScheduler()
        val coordinator = AccessibilityKeepAliveCoordinator(
            scheduler = scheduler,
            clock = { scheduler.nowMs },
        )
        val store = FakeKeepAliveStore(currentServices = "$otherA:$fullName")
        val r1 = mutableListOf<Boolean>()
        val r2 = mutableListOf<Boolean>()
        val r3 = mutableListOf<Boolean>()

        // Request 1 (guard zombie heal) starts phase 1
        assertTrue(coordinator.healNow(pkg, cls, store, bypassCircuitBreaker = false) { r1 += it })
        assertTrue(coordinator.isSelfUpdating)
        assertEquals(otherA, store.currentServices)

        // Request 2 (non-bypass guard heal) arrives while isSelfUpdating -> rejected without disturbing r1
        scheduler.advanceBy(40L)
        assertFalse(coordinator.healNow(pkg, cls, store, bypassCircuitBreaker = false) { r2 += it })
        assertEquals(listOf(false), r2)
        assertTrue(r1.isEmpty())

        // Request 3 (manual bypass heal) supersedes r1 during 180ms window
        scheduler.advanceBy(40L)
        assertTrue(coordinator.healNow(pkg, cls, store, bypassCircuitBreaker = true) { r3 += it })
        assertEquals("Superseded request must be notified false", listOf(false), r1)
        assertEquals("Bypass request immediately re-adds service", listOf(true), r3)
        assertEquals("$otherA:$fullName", store.currentServices)

        // Advancing past original r1 180ms deadline must NOT re-run old runnable or clear r3's guard early
        scheduler.advanceBy(200L)
        assertEquals(listOf(false), r1)
        assertEquals(listOf(true), r3)
        assertTrue(coordinator.isSelfUpdating)
        assertEquals(2, store.putServicesCalls.size) // phase1 remove + r3 re-add only

        // Guard expires at r3's full 750ms window
        scheduler.advanceBy(AccessibilityKeepAlive.SELF_UPDATE_GUARD_MS)
        assertFalse(coordinator.isSelfUpdating)
    }

    @Test
    fun settingsReadExceptionsNeverTreatAsEmptyOrOverwriteOtherServices() {
        val scheduler = FakeKeepAliveScheduler()
        val coordinator = AccessibilityKeepAliveCoordinator(
            scheduler = scheduler,
            clock = { scheduler.nowMs },
        )

        // Case 1: Initial read throws exception -> abort without writing anything
        val storeInitialFail = FakeKeepAliveStore(currentServices = "$otherA:$otherB")
        storeInitialFail.readResultProvider = {
            SecureSettingsReadResult.Failure(SecurityException("provider died"))
        }
        val r1 = mutableListOf<Boolean>()
        assertFalse(coordinator.healNow(pkg, cls, storeInitialFail, bypassCircuitBreaker = true) { r1 += it })
        assertEquals(listOf(false), r1)
        assertTrue("Must not write ENABLED_ACCESSIBILITY_SERVICES on read failure", storeInitialFail.putServicesCalls.isEmpty())
        assertTrue("Must not write ACCESSIBILITY_ENABLED on read failure", storeInitialFail.putEnabledCalls.isEmpty())
        assertFalse(coordinator.isSelfUpdating)

        // Case 2: Phase 2 fresh read during zombie rebind throws exception -> must NOT wipe other services!
        val storePhase2Fail = FakeKeepAliveStore(currentServices = "$otherA:$fullName")
        var reads = 0
        storePhase2Fail.readResultProvider = {
            reads++
            if (reads == 1) {
                SecureSettingsReadResult.Success(storePhase2Fail.currentServices)
            } else {
                SecureSettingsReadResult.Failure(RuntimeException("Settings provider crashed"))
            }
        }
        val r2 = mutableListOf<Boolean>()
        assertTrue(coordinator.healNow(pkg, cls, storePhase2Fail, bypassCircuitBreaker = true) { r2 += it })
        assertEquals(listOf(otherA), storePhase2Fail.putServicesCalls)

        scheduler.advanceBy(AccessibilityKeepAlive.ZOMBIE_REBIND_DELAY_MS)
        assertEquals(listOf(false), r2)
        assertEquals("Phase 2 read error must not write empty-based service list", 1, storePhase2Fail.putServicesCalls.size)
        assertTrue(storePhase2Fail.putEnabledCalls.isEmpty())

        scheduler.advanceBy(AccessibilityKeepAlive.SELF_UPDATE_GUARD_MS)
        assertFalse(coordinator.isSelfUpdating)
    }

    @Test
    fun putStringAndPutIntBooleanFailuresAndExceptionsNeverReportFalseSuccess() {
        val scheduler = FakeKeepAliveScheduler()
        val coordinator = AccessibilityKeepAliveCoordinator(
            scheduler = scheduler,
            clock = { scheduler.nowMs },
        )

        // Case 1: DISABLED path where putString returns false
        run {
            val store = FakeKeepAliveStore(currentServices = otherA)
            store.putServicesHandler = { false }
            val results = mutableListOf<Boolean>()
            assertFalse(coordinator.healNow(pkg, cls, store, bypassCircuitBreaker = true) { results += it })
            assertEquals(listOf(false), results)
            assertTrue("Must not call putInt when putString returned false", store.putEnabledCalls.isEmpty())
            scheduler.advanceBy(AccessibilityKeepAlive.SELF_UPDATE_GUARD_MS)
            assertFalse(coordinator.isSelfUpdating)
        }

        // Case 2: DISABLED path where putString returns true, putInt returns false
        run {
            val store = FakeKeepAliveStore(currentServices = otherA)
            store.putEnabledHandler = { false }
            val results = mutableListOf<Boolean>()
            assertFalse(coordinator.healNow(pkg, cls, store, bypassCircuitBreaker = true) { results += it })
            assertEquals(listOf(false), results)
            assertEquals(1, store.putServicesCalls.size)
            assertEquals(1, store.putEnabledCalls.size)
            scheduler.advanceBy(AccessibilityKeepAlive.SELF_UPDATE_GUARD_MS)
            assertFalse(coordinator.isSelfUpdating)
        }

        // Case 3: DISABLED path where putString throws
        run {
            val store = FakeKeepAliveStore(currentServices = otherA)
            store.putServicesHandler = { throw SecurityException("revoked") }
            val results = mutableListOf<Boolean>()
            assertFalse(coordinator.healNow(pkg, cls, store, bypassCircuitBreaker = true) { results += it })
            assertEquals(listOf(false), results)
            scheduler.advanceBy(AccessibilityKeepAlive.SELF_UPDATE_GUARD_MS)
            assertFalse(coordinator.isSelfUpdating)
        }

        // Case 4: ZOMBIE phase 1 putString returns false -> aborts immediately without scheduling phase 2
        run {
            val store = FakeKeepAliveStore(currentServices = "$otherA:$fullName")
            store.putServicesHandler = { false }
            val results = mutableListOf<Boolean>()
            assertFalse(coordinator.healNow(pkg, cls, store, bypassCircuitBreaker = true) { results += it })
            assertEquals(listOf(false), results)
            scheduler.advanceBy(AccessibilityKeepAlive.ZOMBIE_REBIND_DELAY_MS)
            assertEquals(1, store.putServicesCalls.size)
            scheduler.advanceBy(AccessibilityKeepAlive.SELF_UPDATE_GUARD_MS)
            assertFalse(coordinator.isSelfUpdating)
        }

        // Case 5: ZOMBIE phase 2 putString returns false -> reports false
        run {
            val store = FakeKeepAliveStore(currentServices = "$otherA:$fullName")
            var writes = 0
            store.putServicesHandler = { v ->
                writes++
                if (writes == 1) {
                    store.currentServices = v
                    true
                } else {
                    false
                }
            }
            val results = mutableListOf<Boolean>()
            assertTrue(coordinator.healNow(pkg, cls, store, bypassCircuitBreaker = true) { results += it })
            scheduler.advanceBy(AccessibilityKeepAlive.ZOMBIE_REBIND_DELAY_MS)
            assertEquals(listOf(false), results)
            assertTrue(store.putEnabledCalls.isEmpty())
            scheduler.advanceBy(AccessibilityKeepAlive.SELF_UPDATE_GUARD_MS)
            assertFalse(coordinator.isSelfUpdating)
        }

        // Case 6: ZOMBIE phase 2 putInt returns false -> reports false
        run {
            val store = FakeKeepAliveStore(currentServices = "$otherA:$fullName")
            store.putEnabledHandler = { false }
            val results = mutableListOf<Boolean>()
            assertTrue(coordinator.healNow(pkg, cls, store, bypassCircuitBreaker = true) { results += it })
            scheduler.advanceBy(AccessibilityKeepAlive.ZOMBIE_REBIND_DELAY_MS)
            assertEquals(listOf(false), results)
            assertEquals(2, store.putServicesCalls.size)
            assertEquals(1, store.putEnabledCalls.size)
            scheduler.advanceBy(AccessibilityKeepAlive.SELF_UPDATE_GUARD_MS)
            assertFalse(coordinator.isSelfUpdating)
        }
    }

    @Test
    fun coordinatorHandlesRunningServiceCooldownAndCircuitBreakerTrip() {
        val scheduler = FakeKeepAliveScheduler()
        val coordinator = AccessibilityKeepAliveCoordinator(
            scheduler = scheduler,
            clock = { scheduler.nowMs },
        )

        // Running service immediately records healthy and returns true
        val runningStore = FakeKeepAliveStore(running = true)
        val runningResults = mutableListOf<Boolean>()
        assertTrue(coordinator.healNow(pkg, cls, runningStore) { runningResults += it })
        assertEquals(listOf(true), runningResults)
        assertTrue(runningStore.putServicesCalls.isEmpty())

        // Service becomes RUNNING during 180ms zombie delay -> skips phase 2 write and reports true
        val recoverStore = FakeKeepAliveStore(currentServices = fullName)
        val recoverResults = mutableListOf<Boolean>()
        assertTrue(coordinator.healNow(pkg, cls, recoverStore, bypassCircuitBreaker = true) { recoverResults += it })
        recoverStore.running = true
        scheduler.advanceBy(AccessibilityKeepAlive.ZOMBIE_REBIND_DELAY_MS)
        assertEquals(listOf(true), recoverResults)
        assertEquals(1, recoverStore.putServicesCalls.size)
        scheduler.advanceBy(AccessibilityKeepAlive.SELF_UPDATE_GUARD_MS)
        assertFalse(coordinator.isSelfUpdating)

        // Circuit breaker trips after 3 attempts in window
        val failStore = FakeKeepAliveStore(currentServices = "")
        for (i in 0 until 3) {
            assertTrue(coordinator.healNow(pkg, cls, failStore, bypassCircuitBreaker = false))
            scheduler.advanceBy(3_000L)
            failStore.currentServices = ""
        }
        assertFalse(coordinator.isCircuitBreakerTripped())
        val trippedResults = mutableListOf<Boolean>()
        assertFalse(coordinator.healNow(pkg, cls, failStore, bypassCircuitBreaker = false) { trippedResults += it })
        assertEquals(listOf(false), trippedResults)
        assertTrue(coordinator.isCircuitBreakerTripped())
        assertEquals(1, failStore.trippedNotifications)
        assertFalse(failStore.guardEnabled)

        coordinator.resetAll()
        assertFalse(coordinator.isCircuitBreakerTripped())
        assertFalse(coordinator.isSelfUpdating)
    }
}
