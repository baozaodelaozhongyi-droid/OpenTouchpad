package io.github.opentouchpad

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumentation coverage for BroadcastReceivers ([TouchpadActionReceiver], [KeepAliveBootReceiver])
 * and [KeepAliveService] notification & foreground lifecycle on API 28 and API 35.
 */
@RunWith(AndroidJUnit4::class)
class ReceiversAndKeepAliveTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val targetContext: Context get() = instrumentation.targetContext

    @Before
    fun setUp() {
        resetState()
    }

    @After
    fun tearDown() {
        resetState()
    }

    private fun resetState() {
        targetContext.getSharedPreferences("opentouchpad", Context.MODE_PRIVATE).edit().clear().commit()
        KeepAliveService.sync(targetContext)
        AccessibilityKeepAlive.clearPersistedSelfRemoveIntent(targetContext)
    }

    @Test
    fun touchpadActionReceiverDisablesForceKeepAliveAndIgnoresUnknownIntents() {
        val prefs = Prefs(targetContext)
        prefs.forceKeepAccessibility = true
        prefs.commitPendingZombieRebindRecoveryMs(System.currentTimeMillis())

        val receiver = TouchpadActionReceiver()
        instrumentation.runOnMainSync {
            // Null & unknown actions are safe no-ops
            receiver.onReceive(targetContext, null)
            receiver.onReceive(targetContext, Intent("io.github.opentouchpad.UNKNOWN_ACTION"))
            assertTrue(prefs.forceKeepAccessibility)

            // ACTION_DISABLE_FORCE_KEEP_ALIVE clears flag and pending self-remove intent
            receiver.onReceive(targetContext, Intent(TouchpadActionReceiver.ACTION_DISABLE_FORCE_KEEP_ALIVE))
        }
        instrumentation.waitForIdleSync()

        assertFalse("forceKeepAccessibility must be cleared", Prefs(targetContext).forceKeepAccessibility)
        assertFalse(
            "persisted self-remove intent must be cleared",
            AccessibilityKeepAlive.hasActivePersistedSelfRemoveIntent(targetContext),
        )

        // ACTION_ENSURE_KEEP_ALIVE stays a no-op when keep-alive features are disabled
        instrumentation.runOnMainSync {
            receiver.onReceive(targetContext, Intent(TouchpadActionReceiver.ACTION_ENSURE_KEEP_ALIVE))
        }
    }

    @Test
    fun keepAliveBootReceiverIgnoresUnrelatedActionsAndHandlesBootWhenDisabled() {
        val receiver = KeepAliveBootReceiver()
        instrumentation.runOnMainSync {
            receiver.onReceive(targetContext, null)
            receiver.onReceive(targetContext, Intent(Intent.ACTION_SCREEN_ON))
            receiver.onReceive(targetContext, Intent(Intent.ACTION_BOOT_COMPLETED))
            receiver.onReceive(targetContext, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        }
        instrumentation.waitForIdleSync()
        assertFalse(Prefs(targetContext).keepAliveNotification)
    }

    @Test
    fun keepAliveServiceNotificationAndForegroundLifecycleRunCleanly() {
        val prefs = Prefs(targetContext)
        prefs.keepAliveNotification = true
        prefs.forceKeepAccessibility = false

        val notifNormal = KeepAliveService.buildKeepAliveNotification(targetContext, prefs)
        assertNotNull(notifNormal)
        assertTrue("Expected at least one notification action", notifNormal.actions.isNotEmpty())

        prefs.forceKeepAccessibility = true
        val notifWithForce = KeepAliveService.buildKeepAliveNotification(targetContext, prefs)
        assertTrue(
            "Force keep-alive should add stop-guard action button",
            notifWithForce.actions.size >= 2,
        )

        // Launch MainActivity so the process is foreground-eligible on API 35 for specialUse FGS
        ActivityScenario.launch(MainActivity::class.java).use {
            instrumentation.waitForIdleSync()
            prefs.forceKeepAccessibility = false
            prefs.keepAliveNotification = true
            instrumentation.runOnMainSync {
                KeepAliveService.sync(targetContext)
            }
            instrumentation.waitForIdleSync()

            // Turn off keepAliveNotification and stop cleanly
            prefs.keepAliveNotification = false
            instrumentation.runOnMainSync {
                KeepAliveService.sync(targetContext)
            }
            instrumentation.waitForIdleSync()
            assertEquals(false, Prefs(targetContext).keepAliveNotification)
        }
    }
}
