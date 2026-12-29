package io.github.opentouchpad

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.media.ExifInterface
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileOutputStream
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

            // 1. Rapid ON -> OFF toggle before onCreate must NOT trigger ForegroundServiceDidNotStartInTimeException
            prefs.forceKeepAccessibility = false
            prefs.keepAliveNotification = true
            instrumentation.runOnMainSync {
                KeepAliveService.sync(targetContext)
                prefs.keepAliveNotification = false
                KeepAliveService.sync(targetContext)
            }
            val rapidSettled = waitUntil(timeoutMs = 5_000L) { !KeepAliveService.isRunningForTest }
            assertTrue("Rapid ON->OFF toggle must settle cleanly without FGS crash", rapidSettled)
            android.os.SystemClock.sleep(300L)

            // 2. Normal foreground start, verify promoted, then clean stop
            prefs.keepAliveNotification = true
            instrumentation.runOnMainSync {
                KeepAliveService.sync(targetContext)
            }
            assertTrue(
                "KeepAliveService should promote to foreground cleanly",
                waitUntil(timeoutMs = 5_000L) { KeepAliveService.isRunningForTest },
            )

            prefs.keepAliveNotification = false
            instrumentation.runOnMainSync {
                KeepAliveService.sync(targetContext)
            }
            assertTrue(
                "KeepAliveService should stop cleanly when disabled",
                waitUntil(timeoutMs = 5_000L) { !KeepAliveService.isRunningForTest },
            )
            assertEquals(false, Prefs(targetContext).keepAliveNotification)
        }
    }

    @Test
    fun actionReceiverBranchesAndKeepAliveHelpersRunCleanly() {
        val receiver = TouchpadActionReceiver()
        ActivityScenario.launch(MainActivity::class.java).use {
            instrumentation.waitForIdleSync()

            // Circuit breaker notification post & cancel
            KeepAliveService.postCircuitBreakerTrippedNotification(targetContext)
            KeepAliveService.cancelCircuitBreakerNotification(targetContext)

            // startAndCheckWatchdog when disabled -> clean sync no-op
            KeepAliveService.startAndCheckWatchdog(targetContext)

            // Fallback heal helper with null receiver & no permission -> completes cleanly with false
            val done = java.util.concurrent.atomic.AtomicBoolean(false)
            KeepAliveService.runFallbackHealForReceiver(
                appCtx = targetContext,
                receiver = null,
                bypassCircuitBreaker = true,
                onComplete = { done.set(true) },
            )
            assertTrue("Fallback heal callback should complete", waitUntil(timeoutMs = 3_000L) { done.get() })

            // ACTION_ENSURE_KEEP_ALIVE when keepAliveNotification=true starts watchdog cleanly
            Prefs(targetContext).keepAliveNotification = true
            instrumentation.runOnMainSync {
                receiver.onReceive(targetContext, Intent(TouchpadActionReceiver.ACTION_ENSURE_KEEP_ALIVE))
            }
            assertTrue(
                "ACTION_ENSURE_KEEP_ALIVE should promote KeepAliveService",
                waitUntil(timeoutMs = 5_000L) { KeepAliveService.isRunningForTest },
            )

            // Lifecycle notifications while service is active
            instrumentation.runOnMainSync {
                KeepAliveService.onAccessibilityConnected(targetContext)
                KeepAliveService.onAccessibilityDisconnected(targetContext)
            }
            android.os.SystemClock.sleep(150L)

            // Stop cleanly
            Prefs(targetContext).keepAliveNotification = false
            instrumentation.runOnMainSync { KeepAliveService.sync(targetContext) }
            assertTrue(waitUntil(timeoutMs = 5_000L) { !KeepAliveService.isRunningForTest })
        }
    }

    @Test
    fun customBackgroundManagerSavesLoadsCropsAndHandlesInvalidSourcesCleanly() {
        val jpgFile = File(targetContext.cacheDir, "test_exif_bg.jpg")
        val targetSave = CustomBackgroundManager.getTouchpadBgSaveFile(targetContext)
        val bmp = Bitmap.createBitmap(1600, 900, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(30, 120, 200))
        }
        try {
            FileOutputStream(jpgFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 92, fos)
            }
        } finally {
            bmp.recycle()
        }
        ExifInterface(jpgFile.absolutePath).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }

        try {
            // Save large rotated JPEG with downscale ceiling (maxDim = 800)
            assertTrue(
                "saveBackgroundFromUri should succeed on rotated JPEG",
                CustomBackgroundManager.saveBackgroundFromUri(
                    targetContext,
                    Uri.fromFile(jpgFile),
                    targetSave,
                    maxDim = 800,
                ),
            )
            assertTrue(CustomBackgroundManager.hasTouchpadBg(targetContext))

            // Load full bitmap with maxDim downscale
            val loaded = CustomBackgroundManager.loadBackgroundBitmap(
                CustomBackgroundManager.getTouchpadBgFile(targetContext),
                maxDim = 400,
            )
            assertNotNull(loaded)
            try {
                assertTrue(maxOf(loaded!!.width, loaded.height) <= 400)
            } finally {
                loaded?.recycle()
            }

            // Load center-crop bitmap for small pad rect
            val cropped = CustomBackgroundManager.loadBackgroundBitmapForCrop(
                CustomBackgroundManager.getTouchpadBgFile(targetContext),
                targetW = 240,
                targetH = 180,
                maxLongEdge = 600,
            )
            assertNotNull(cropped)
            try {
                assertTrue(cropped!!.bitmap.width > 0 && cropped.bitmap.height > 0)
            } finally {
                cropped?.bitmap?.recycle()
            }

            // Directly exercise BitmapFactory fallback decoders (used on pre-API-28 & ImageDecoder failure)
            val factoryFull = CustomBackgroundManager.loadBackgroundBitmapViaFactory(
                CustomBackgroundManager.getTouchpadBgFile(targetContext),
                safeMaxDim = 200,
            )
            assertNotNull(factoryFull)
            factoryFull?.recycle()

            val factoryCropSmall = CustomBackgroundManager.loadBackgroundBitmapForCropViaFactory(
                CustomBackgroundManager.getTouchpadBgFile(targetContext),
                targetW = 140,
                targetH = 100,
                maxLongEdge = 240,
            )
            assertNotNull(factoryCropSmall)
            factoryCropSmall?.bitmap?.recycle()

            val factoryCropLarge = CustomBackgroundManager.loadBackgroundBitmapForCropViaFactory(
                CustomBackgroundManager.getTouchpadBgFile(targetContext),
                targetW = 1200,
                targetH = 900,
                maxLongEdge = 1200,
            )
            assertNotNull(factoryCropLarge)
            factoryCropLarge?.bitmap?.recycle()

            // Missing / corrupted files return null/false cleanly
            val missing = File(targetContext.cacheDir, "nonexistent_bg.webp")
            assertEquals(null, CustomBackgroundManager.loadBackgroundBitmap(missing))
            assertEquals(null, CustomBackgroundManager.loadBackgroundBitmapForCrop(missing, 200, 200))
            val saved = targetSave.readBytes()
            assertFalse(CustomBackgroundManager.saveBackgroundFromUri(targetContext, Uri.fromFile(missing), targetSave))
            assertTrue(saved.contentEquals(targetSave.readBytes()))

            val corrupt = File(targetContext.cacheDir, "corrupt_bg.bin").apply { writeText("not-an-image") }
            try {
                assertFalse(
                    CustomBackgroundManager.saveBackgroundFromUri(
                        targetContext,
                        Uri.fromFile(corrupt),
                        File(targetContext.cacheDir, "corrupt_out.webp"),
                        maxDim = 512,
                    ),
                )
            } finally {
                corrupt.delete()
            }

            // Direct EXIF orientation & downscale helper checks (used on pre-API-28 / ImageDecoder fallback)
            val streamDecoded = CustomBackgroundManager.decodeFromTempStreamViaBitmapFactory(
                targetContext.contentResolver,
                Uri.fromFile(jpgFile),
                targetContext.cacheDir,
                maxDim = 400,
            )
            assertNotNull("Temp-stream BitmapFactory fallback should decode rotated JPEG", streamDecoded)
            try {
                assertTrue(maxOf(streamDecoded!!.width, streamDecoded.height) <= 400)
            } finally {
                streamDecoded?.recycle()
            }
            // Tight byte budget, pixel budget, and pre-cancellation reject cleanly and leave no temp files.
            assertEquals(
                null,
                CustomBackgroundManager.decodeFromTempStreamViaBitmapFactory(
                    targetContext.contentResolver,
                    Uri.fromFile(jpgFile),
                    targetContext.cacheDir,
                    maxDim = 400,
                    maxBytes = 16L,
                ),
            )
            assertEquals(
                null,
                CustomBackgroundManager.decodeFromTempStreamViaBitmapFactory(
                    targetContext.contentResolver,
                    Uri.fromFile(jpgFile),
                    targetContext.cacheDir,
                    maxDim = 400,
                    maxSourcePixels = 100L,
                ),
            )
            assertEquals(
                null,
                CustomBackgroundManager.decodeFromTempStreamViaBitmapFactory(
                    targetContext.contentResolver,
                    Uri.fromFile(jpgFile),
                    targetContext.cacheDir,
                    maxDim = 400,
                    isCancelled = { true },
                ),
            )
            assertTrue(
                targetContext.cacheDir.listFiles().orEmpty().none { it.name.startsWith("bg_decode_") },
            )
            // Stale slot epoch is intercepted before decoding and preserves existing saved background.
            val staleEpoch = CustomBackgroundManager.beginTouchpadBgSave()
            CustomBackgroundManager.beginTouchpadBgSave()
            assertFalse(
                CustomBackgroundManager.saveBackgroundFromUri(
                    targetContext,
                    Uri.fromFile(jpgFile),
                    targetSave,
                    maxDim = 400,
                    expectedEpoch = staleEpoch,
                ),
            )
            assertTrue(saved.contentEquals(targetSave.readBytes()))
            val wide = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
            val rotated = CustomBackgroundManager.applyExifOrientationIfNeeded(wide, jpgFile.absolutePath)
            assertEquals("90-degree EXIF rotation must swap width and height", 200, rotated.width)
            assertEquals(400, rotated.height)
            val scaled = CustomBackgroundManager.downscaleIfExceedsMaxDim(rotated, 200)
            assertEquals(100, scaled.width)
            assertEquals(200, scaled.height)
            val unchanged = CustomBackgroundManager.downscaleIfExceedsMaxDim(scaled, 400)
            assertTrue(unchanged === scaled)
            scaled.recycle()

            // Non-rotated file leaves bitmap unchanged
            val plain = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
            val unrotated = CustomBackgroundManager.applyExifOrientationIfNeeded(plain, missing.absolutePath)
            assertTrue(unrotated === plain)
            plain.recycle()

            // Quick Settings tile update request runs safely
            TouchpadTileService.requestTileUpdate(targetContext)
        } finally {
            jpgFile.delete()
            CustomBackgroundManager.clearTouchpadBg(targetContext)
        }
    }

    private fun waitUntil(timeoutMs: Long = 4_000L, stepMs: Long = 50L, predicate: () -> Boolean): Boolean {
        val deadline = android.os.SystemClock.uptimeMillis() + timeoutMs
        while (android.os.SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return true
            android.os.SystemClock.sleep(stepMs)
        }
        return predicate()
    }
}
