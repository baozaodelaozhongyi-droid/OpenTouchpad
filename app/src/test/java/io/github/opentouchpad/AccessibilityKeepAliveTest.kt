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
    fun shouldUseDirectSettingsActivityForReconnectAvoidsTrampolineWhenUnprivilegedAndStopped() {
        assertTrue(
            AccessibilityKeepAlive.shouldUseDirectSettingsActivityForReconnect(
                isServiceRunning = false,
                hasWriteSecureSettings = false,
            ),
        )
        assertFalse(
            AccessibilityKeepAlive.shouldUseDirectSettingsActivityForReconnect(
                isServiceRunning = false,
                hasWriteSecureSettings = true,
            ),
        )
        assertFalse(
            AccessibilityKeepAlive.shouldUseDirectSettingsActivityForReconnect(
                isServiceRunning = true,
                hasWriteSecureSettings = false,
            ),
        )
        assertFalse(
            AccessibilityKeepAlive.shouldUseDirectSettingsActivityForReconnect(
                isServiceRunning = true,
                hasWriteSecureSettings = true,
            ),
        )
    }
}
