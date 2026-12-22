package io.github.opentouchpad

import android.animation.ValueAnimator
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.SeekBar
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Emulator-stable performance and power proxy regression tests for the UI & Render shard:
 * - Zero-allocation Skia shader caching across tilt, resize, alpha, and bounds churn;
 * - Idle Choreographer stop guards and API 35 LTPO frame-rate voting;
 * - Pre-baked TouchRing hold halo reuse;
 * - Opaque RGB_565 downsampled wallpaper decoding vs. transparent alpha preservation;
 * - SharedPreferences write-amplification elimination during continuous slider drags.
 */
@RunWith(AndroidJUnit4::class)
class RenderAndMemoryProxyTest {

    private val instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    private val targetContext: Context
        get() = instrumentation.targetContext

    @Before
    fun setUp() {
        Prefs.clearAllLivePreviews()
        targetContext.getSharedPreferences("opentouchpad", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @After
    fun tearDown() {
        Prefs.clearAllLivePreviews()
        targetContext.getSharedPreferences("opentouchpad", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private fun layoutView(view: View, width: Int, height: Int) {
        val wSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        view.measure(wSpec, hSpec)
        view.layout(0, 0, width, height)
    }

    private fun waitUntil(timeoutMs: Long = 3_000L, stepMs: Long = 25L, predicate: () -> Boolean): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return true
            SystemClock.sleep(stepMs)
        }
        return predicate()
    }

    @Test
    fun touchpadSurfaceViewReusesCachedShadersAcrossTiltResizeAndVotesFrameRate() {
        var bitmap1: Bitmap? = null
        var bitmap2: Bitmap? = null
        try {
            instrumentation.runOnMainSync {
                val view = TouchpadSurfaceView(targetContext).apply {
                    baseColor = Color.rgb(34, 42, 56)
                    strokeColor = Color.WHITE
                    glassTintColor = Color.rgb(90, 140, 210)
                    isDarkTheme = true
                    opacityPercent = 50
                    cornerRadiusPx = 28f
                }
                layoutView(view, 360, 240)
                bitmap1 = Bitmap.createBitmap(360, 240, Bitmap.Config.ARGB_8888)
                val canvas1 = Canvas(bitmap1!!)

                // Idle baseline on API 35+: must vote NO_PREFERENCE so LTPO panels can drop refresh rate.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    assertEquals(
                        View.REQUESTED_FRAME_RATE_CATEGORY_NO_PREFERENCE,
                        view.requestedFrameRate,
                        0f,
                    )
                }

                // Initial tilted draw creates each unit shader once.
                view.setTilt(0.4f, -0.3f, 0.7f)
                view.draw(canvas1)
                val surfaceShader = requireNotNull(view.cachedSurfaceShaderForTest)
                val causticShader = requireNotNull(view.cachedCausticShaderForTest)
                val bevelShader = requireNotNull(view.cachedBevelShaderForTest)
                val strokeShader = requireNotNull(view.cachedStrokeShaderForTest)
                val tiltShader = requireNotNull(view.cachedTiltShaderForTest)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    assertEquals(
                        View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT,
                        view.requestedFrameRate,
                        0f,
                    )
                    view.conservePower = true
                    assertEquals(
                        View.REQUESTED_FRAME_RATE_CATEGORY_NORMAL,
                        view.requestedFrameRate,
                        0f,
                    )
                    view.conservePower = false
                }

                // 60 continuous tilt updates must reuse the exact same Skia Shader objects via setLocalMatrix.
                for (i in 1..60) {
                    val nx = -0.9f + (i % 19) * 0.1f
                    val ny = 0.8f - (i % 17) * 0.1f
                    val intensity = 0.2f + (i % 8) * 0.1f
                    view.setTilt(nx, ny, intensity)
                    view.draw(canvas1)
                    assertSame("Surface shader reallocated on tilt step $i", surfaceShader, view.cachedSurfaceShaderForTest)
                    assertSame("Caustic shader reallocated on tilt step $i", causticShader, view.cachedCausticShaderForTest)
                    assertSame("Bevel shader reallocated on tilt step $i", bevelShader, view.cachedBevelShaderForTest)
                    assertSame("Stroke shader reallocated on tilt step $i", strokeShader, view.cachedStrokeShaderForTest)
                    assertSame("Tilt shader reallocated on tilt step $i", tiltShader, view.cachedTiltShaderForTest)
                }

                // Resizing the view must update local matrices without reallocating cached shaders.
                layoutView(view, 420, 280)
                bitmap2 = Bitmap.createBitmap(420, 280, Bitmap.Config.ARGB_8888)
                val canvas2 = Canvas(bitmap2!!)
                view.draw(canvas2)
                assertSame("Surface shader reallocated on resize", surfaceShader, view.cachedSurfaceShaderForTest)
                assertSame("Caustic shader reallocated on resize", causticShader, view.cachedCausticShaderForTest)
                assertSame("Bevel shader reallocated on resize", bevelShader, view.cachedBevelShaderForTest)
                assertSame("Stroke shader reallocated on resize", strokeShader, view.cachedStrokeShaderForTest)
                assertSame("Tilt shader reallocated on resize", tiltShader, view.cachedTiltShaderForTest)

                // Returning to rest must clear trailing glass timer and restore NO_PREFERENCE on API 35+.
                view.setTilt(0f, 0f, 0f)
                assertFalse("Idle tilt reset must cancel trailing glass flush", view.isTrailingGlassScheduledForTest)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    assertEquals(
                        View.REQUESTED_FRAME_RATE_CATEGORY_NO_PREFERENCE,
                        view.requestedFrameRate,
                        0f,
                    )
                }

                // Material You high-opacity mode must allocate zero liquid-glass shaders.
                view.opacityPercent = 92
                view.draw(canvas2)
                assertNotNull(view.cachedSurfaceShaderForTest)
                assertNull("Material You mode must not allocate caustic shader", view.cachedCausticShaderForTest)
                assertNull("Material You mode must not allocate bevel shader", view.cachedBevelShaderForTest)
                assertNull("Material You mode must not allocate glass rim shader", view.cachedStrokeShaderForTest)

                // 0% opacity must skip all drawing (zero overdraw).
                val drawsBeforeZero = view.drawCountForTest
                view.opacityPercent = 0
                view.draw(canvas2)
                assertEquals("0% opacity must skip onDraw completely", drawsBeforeZero, view.drawCountForTest)
            }
        } finally {
            bitmap1?.recycle()
            bitmap2?.recycle()
        }
    }

    @Test
    fun bubbleDrawableReusesCachedShadersAcrossBoundsAlphaAndTilt() {
        val bmp = Bitmap.createBitmap(260, 180, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        try {
            // Material You mode allocates zero liquid-glass shaders.
            val materialDrawable = BubbleDrawable(
                baseColor = Color.rgb(44, 52, 66),
                strokeColor = Color.WHITE,
                strokeWidthPx = 2f,
                opacityPercent = 92,
                dark = true,
                density = 2f,
            )
            materialDrawable.setBounds(0, 0, 140, 96)
            materialDrawable.draw(canvas)
            assertNotNull(materialDrawable.cachedFillShaderForTest)
            assertNull("Material You BubbleDrawable must not allocate caustic shader", materialDrawable.cachedCausticShaderForTest)
            assertNull("Material You BubbleDrawable must not allocate bevel shader", materialDrawable.cachedBevelShaderForTest)

            // Liquid Glass mode caches all 4 shaders and reuses them across bounds, alpha, and tilt updates.
            val glassDrawable = BubbleDrawable(
                baseColor = Color.rgb(40, 56, 78),
                strokeColor = Color.WHITE,
                strokeWidthPx = 3f,
                opacityPercent = 50,
                dark = true,
                glassTint = Color.rgb(90, 150, 220),
                density = 2f,
            )
            glassDrawable.setBounds(0, 0, 140, 100)
            glassDrawable.draw(canvas)

            val fillShader = requireNotNull(glassDrawable.cachedFillShaderForTest)
            val causticShader = requireNotNull(glassDrawable.cachedCausticShaderForTest)
            val bevelShader = requireNotNull(glassDrawable.cachedBevelShaderForTest)
            val strokeShader = requireNotNull(glassDrawable.cachedStrokeShaderForTest)

            for (i in 1..40) {
                glassDrawable.setBounds(0, 0, 110 + (i % 15) * 4, 84 + (i % 10) * 4)
                glassDrawable.alpha = 180 + (i % 75)
                glassDrawable.setInteractiveTilt(-0.8f + (i % 17) * 0.1f, 0.7f - (i % 15) * 0.1f)
                glassDrawable.draw(canvas)
                assertSame("Fill shader reallocated at step $i", fillShader, glassDrawable.cachedFillShaderForTest)
                assertSame("Caustic shader reallocated at step $i", causticShader, glassDrawable.cachedCausticShaderForTest)
                assertSame("Bevel shader reallocated at step $i", bevelShader, glassDrawable.cachedBevelShaderForTest)
                assertSame("Stroke shader reallocated at step $i", strokeShader, glassDrawable.cachedStrokeShaderForTest)
            }
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun cursorArrowViewAvoidsInitialHoldSpinAndStopsFrameLoopWhenSettled() {
        assumeTrue("Real animators must be enabled", ValueAnimator.areAnimatorsEnabled())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            val cursorRef = AtomicReference<CursorArrowView>()
            scenario.onActivity { activity ->
                val cursor = CursorArrowView(activity).apply {
                    fitArrow(48)
                }
                val content = activity.findViewById<ViewGroup>(android.R.id.content)
                content.addView(cursor, FrameLayout.LayoutParams(96, 96))
                cursorRef.set(cursor)
            }
            val cursor = requireNotNull(cursorRef.get())
            assertTrue(
                "CursorArrowView should attach and become visible",
                waitUntil {
                    var ready = false
                    instrumentation.runOnMainSync {
                        ready = cursor.isAttachedToWindow && cursor.width > 0 && cursor.height > 0
                    }
                    ready
                },
            )

            // 1. Pressing down must defer to the 150ms timer instead of spinning Choreographer immediately.
            instrumentation.runOnMainSync {
                cursor.onPadTouchDown(System.nanoTime(), 600L)
                assertFalse(
                    "CursorArrowView must not start Choreographer during the initial 150ms silent hold delay",
                    cursor.isFrameLoopActiveForTest,
                )
                assertTrue(
                    "CursorArrowView should schedule deferred charge start runnable",
                    cursor.isChargeStartScheduledForTest,
                )
            }

            // 2. Moving past slop before 150ms cancels the deferred charge start without spinning frames.
            instrumentation.runOnMainSync {
                cursor.onPadMovedPastSlop()
                assertFalse(cursor.isChargeStartScheduledForTest)
                assertFalse(cursor.isFrameLoopActiveForTest)
            }

            // 3. Active velocity banking starts the frame loop and votes decorative frame rate on API 35+.
            instrumentation.runOnMainSync {
                cursor.onCursorMotion(950f, 0.4f, 0f, System.nanoTime())
                assertTrue("Active cursor banking should start frame loop", cursor.isFrameLoopActiveForTest)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    assertEquals(
                        View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT,
                        cursor.requestedFrameRate,
                        0f,
                    )
                    cursor.conservePower = true
                    assertEquals(
                        View.REQUESTED_FRAME_RATE_CATEGORY_NORMAL,
                        cursor.requestedFrameRate,
                        0f,
                    )
                    cursor.conservePower = false
                }
                cursor.onPadTouchUp()
            }

            // 4. After touch up, spring dynamics settle and stop Choreographer completely.
            assertTrue(
                "CursorArrowView frame loop must stop automatically once settled",
                waitUntil(timeoutMs = 3_500L) {
                    var active = true
                    instrumentation.runOnMainSync { active = cursor.isFrameLoopActiveForTest }
                    !active
                },
            )
            instrumentation.runOnMainSync {
                assertFalse(cursor.isChargeStartScheduledForTest)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    assertEquals(
                        View.REQUESTED_FRAME_RATE_CATEGORY_NO_PREFERENCE,
                        cursor.requestedFrameRate,
                        0f,
                    )
                }
            }
        }
    }

    @Test
    fun touchRingViewPrebakesHoldHaloOnceAndStopsFrameLoopOnIdle() {
        assumeTrue("Real animators must be enabled", ValueAnimator.areAnimatorsEnabled())
        val bmp = Bitmap.createBitmap(220, 220, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        var ringRef: TouchRingView? = null
        try {
            instrumentation.runOnMainSync {
                val created = TouchRingView(targetContext).apply {
                    maxRadius = 48f
                    strokeWidthPx = 6f
                }
                ringRef = created
                layoutView(created, 220, 220)
                created.press(10_000L)
                assertTrue("Active hold must start Choreographer loop", created.isFrameLoopActiveForTest)
                assertEquals(View.VISIBLE, created.visibility)
            }
            val ring = requireNotNull(ringRef)

            // Advance until hold expansion finishes and steady HOLDING pre-bakes holdHaloBitmap.
            assertTrue(
                "TouchRingView should pre-bake holdHaloBitmap upon reaching steady HOLDING state",
                waitUntil(timeoutMs = 2_500L, stepMs = 30L) {
                    var baked = false
                    instrumentation.runOnMainSync {
                        ring.draw(canvas)
                        baked = ring.holdHaloBitmapForTest != null
                    }
                    baked
                },
            )

            val firstHalo = AtomicReference<Bitmap>()
            instrumentation.runOnMainSync {
                firstHalo.set(requireNotNull(ring.holdHaloBitmapForTest))
            }

            // Repeated draws in steady HOLDING must reuse the exact pre-baked Bitmap instance.
            repeat(12) { step ->
                SystemClock.sleep(16L)
                instrumentation.runOnMainSync {
                    ring.draw(canvas)
                    assertSame(
                        "Steady hold halo bitmap was unexpectedly re-baked on frame $step",
                        firstHalo.get(),
                        ring.holdHaloBitmapForTest,
                    )
                }
            }

            instrumentation.runOnMainSync { ring.release() }
            assertTrue(
                "TouchRingView must stop Choreographer and return to idle after release",
                waitUntil(timeoutMs = 3_500L, stepMs = 30L) {
                    var stopped = false
                    instrumentation.runOnMainSync {
                        stopped = ring.isIdle && !ring.isFrameLoopActiveForTest
                    }
                    stopped
                },
            )

            instrumentation.runOnMainSync {
                assertEquals("Idle TouchRingView must hide to View.GONE", View.GONE, ring.visibility)
                assertNull("Idle TouchRingView must release cached hold halo bitmap", ring.holdHaloBitmapForTest)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    assertEquals(
                        View.REQUESTED_FRAME_RATE_CATEGORY_NO_PREFERENCE,
                        ring.requestedFrameRate,
                        0f,
                    )
                }
            }
        } finally {
            instrumentation.runOnMainSync {
                ringRef?.clear()
            }
            bmp.recycle()
        }
    }

    @Test
    fun customBackgroundDecodeUsesRgb565ForOpaqueDownsamplesAndPreservesAlpha() {
        val opaqueFile = File(targetContext.cacheDir, "perf_proxy_opaque.jpg")
        val alphaFile = File(targetContext.cacheDir, "perf_proxy_alpha.png")
        val bitmapsToRecycle = mutableListOf<Bitmap>()
        try {
            val opaqueSrc = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.rgb(36, 92, 148))
            }
            try {
                FileOutputStream(opaqueFile).use { fos ->
                    assertTrue(opaqueSrc.compress(Bitmap.CompressFormat.JPEG, 90, fos))
                }
            } finally {
                opaqueSrc.recycle()
            }

            val alphaSrc = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.argb(128, 30, 120, 210))
            }
            try {
                FileOutputStream(alphaFile).use { fos ->
                    assertTrue(alphaSrc.compress(Bitmap.CompressFormat.PNG, 100, fos))
                }
            } finally {
                alphaSrc.recycle()
            }

            // 1. Center-crop opaque decode: downsampled to target rect and uses RGB_565 (2 B/px).
            val croppedOpaque = requireNotNull(
                CustomBackgroundManager.loadBackgroundBitmapForCrop(
                    targetFile = opaqueFile,
                    targetW = 400,
                    targetH = 300,
                    maxLongEdge = 1200,
                ),
            )
            bitmapsToRecycle += croppedOpaque.bitmap
            assertTrue(
                "Expected downsampled width <= 450, got ${croppedOpaque.bitmap.width}",
                croppedOpaque.bitmap.width in 350..450,
            )
            assertTrue(
                "Expected downsampled height <= 350, got ${croppedOpaque.bitmap.height}",
                croppedOpaque.bitmap.height in 250..350,
            )
            assertEquals(
                "Opaque wallpaper must decode as RGB_565 (half VRAM/bandwidth)",
                Bitmap.Config.RGB_565,
                croppedOpaque.bitmap.config,
            )

            // 2. BitmapFactory fallback path also decodes opaque wallpaper as RGB_565.
            val factoryOpaque = requireNotNull(
                CustomBackgroundManager.loadBackgroundBitmapForCropViaFactory(
                    targetFile = opaqueFile,
                    targetW = 400,
                    targetH = 300,
                    maxLongEdge = 1200,
                ),
            )
            bitmapsToRecycle += factoryOpaque.bitmap
            assertEquals(Bitmap.Config.RGB_565, factoryOpaque.bitmap.config)

            // 3. Full background loader obeys maxDim and RGB_565 for opaque images.
            val fullOpaque = requireNotNull(CustomBackgroundManager.loadBackgroundBitmap(opaqueFile, maxDim = 600))
            bitmapsToRecycle += fullOpaque
            assertTrue(
                "Expected max dimension <= 600, got ${fullOpaque.width}x${fullOpaque.height}",
                maxOf(fullOpaque.width, fullOpaque.height) <= 600,
            )
            assertEquals(Bitmap.Config.RGB_565, fullOpaque.config)

            // 4. Transparent wallpaper preserves ARGB_8888 and alpha channel.
            val croppedAlpha = requireNotNull(
                CustomBackgroundManager.loadBackgroundBitmapForCrop(
                    targetFile = alphaFile,
                    targetW = 400,
                    targetH = 300,
                    maxLongEdge = 1200,
                ),
            )
            bitmapsToRecycle += croppedAlpha.bitmap
            assertEquals(
                "Transparent wallpaper must retain ARGB_8888",
                Bitmap.Config.ARGB_8888,
                croppedAlpha.bitmap.config,
            )
            assertTrue("Transparent wallpaper must keep hasAlpha=true", croppedAlpha.bitmap.hasAlpha())
        } finally {
            bitmapsToRecycle.forEach { if (!it.isRecycled) it.recycle() }
            opaqueFile.delete()
            alphaFile.delete()
        }
    }

    @Test
    fun livePreviewSliderDragAvoidsSharedPreferencesWriteAmplification() {
        val sp = targetContext.getSharedPreferences("opentouchpad", Context.MODE_PRIVATE)
        val writeCount = AtomicInteger(0)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "panelWidthDp") {
                writeCount.incrementAndGet()
            }
        }
        sp.registerOnSharedPreferenceChangeListener(listener)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                instrumentation.waitForIdleSync()

                // Ensure the Pad card is expanded so the live-preview panel width SeekBar is inflated.
                scenario.onActivity { activity ->
                    val content = activity.window.decorView.findViewWithTag<ViewGroup>("card_content_pad")
                    if (content == null || content.visibility != View.VISIBLE || content.childCount == 0) {
                        activity.window.decorView.findViewWithTag<View>("card_header_pad")?.performClick()
                    }
                }

                val seekBarRef = AtomicReference<SeekBar?>()
                assertTrue(
                    "Pad width SeekBar should inflate and lay out",
                    waitUntil(timeoutMs = 5_000L) {
                        scenario.onActivity { activity ->
                            val title = activity.getString(R.string.set_pad_width)
                            val root = activity.window.decorView.findViewWithTag<ViewGroup>("card_content_pad")
                            fun findSeekBar(v: View): SeekBar? {
                                if (v is SeekBar && v.contentDescription?.toString() == title) return v
                                if (v is ViewGroup) {
                                    for (i in 0 until v.childCount) {
                                        findSeekBar(v.getChildAt(i))?.let { return it }
                                    }
                                }
                                return null
                            }
                            val found = root?.let { findSeekBar(it) }
                            if (found != null && found.width > 100 && found.max > 20) {
                                seekBarRef.set(found)
                            }
                        }
                        seekBarRef.get() != null
                    },
                )

                val seekBar = requireNotNull(seekBarRef.get())
                writeCount.set(0)

                val initialPersisted = sp.getInt("panelWidthDp", -1)
                var previewedDuringDrag = -1
                var finalProgressValue = -1

                scenario.onActivity {
                    val w = seekBar.width.toFloat()
                    val y = seekBar.height * 0.5f
                    val sweepDown = seekBar.progress > seekBar.max / 2
                    val startX = if (sweepDown) w * 0.85f else w * 0.15f
                    val endX = if (sweepDown) w * 0.15f else w * 0.85f
                    val downTime = SystemClock.uptimeMillis()

                    fun send(action: Int, x: Float, t: Long) {
                        val ev = MotionEvent.obtain(downTime, t, action, x, y, 0)
                        try {
                            seekBar.dispatchTouchEvent(ev)
                        } finally {
                            ev.recycle()
                        }
                    }

                    send(MotionEvent.ACTION_DOWN, startX, downTime)
                    val steps = 25
                    for (i in 1..steps) {
                        val x = startX + (endX - startX) * (i.toFloat() / steps)
                        send(MotionEvent.ACTION_MOVE, x, downTime + i * 8L)
                    }

                    // Mid-drag assertions: zero disk writes, live in-memory preview updated.
                    assertEquals(
                        "Continuous live-preview slider drag must perform 0 SharedPreferences writes before release",
                        0,
                        writeCount.get(),
                    )
                    previewedDuringDrag = Prefs(targetContext).panelWidthDp
                    finalProgressValue = seekBar.progress + PANEL_MIN_WIDTH_DP
                    assertEquals(
                        "In-memory live preview must track SeekBar position during drag",
                        finalProgressValue,
                        previewedDuringDrag,
                    )

                    // Release commits once to SharedPreferences.
                    send(MotionEvent.ACTION_UP, endX, downTime + (steps + 1) * 8L)
                }

                assertEquals(
                    "Slider release must commit panelWidthDp to SharedPreferences exactly once",
                    1,
                    writeCount.get(),
                )
                val persistedAfter = sp.getInt("panelWidthDp", -1)
                assertEquals(finalProgressValue, persistedAfter)
                assertTrue(
                    "Sweep should have moved slider away from initial persisted value ($initialPersisted -> $persistedAfter)",
                    persistedAfter != initialPersisted,
                )
            }
        } finally {
            sp.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }
}
